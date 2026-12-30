//! 体素化与重采样 FFM 导出。
//!
//! 对应 JNI 的 `NativeMesh.voxelize` 与 `NativeMimic.resample`。
//!
//! ## 输出布局（重要）
//!
//! `voxelize` / `metaball_voxelize` 的结果是**紧凑块数组**：
//! `HEADER_SIZE(12)` 个统计字段，其后每 **`BLOCK_STRIDE(5)`** 个 i32 描述一个方块
//! （`x, y, z, type, fill`）。因此容量上界是
//! `HEADER_SIZE + nx*ny*nz*BLOCK_STRIDE`，而不是「区域体积 + 12」——
//! 后者曾导致中等规模场景缓冲不足（实测区域 24389 却输出 37880 个 i32）。

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use variant_core::{BLOCK_STRIDE, HEADER_SIZE};
use voxel_lib::{resample, voxelize};

use crate::{ffi_guard, in_slice, in_slice_mut, write_out, ERR_CAPACITY, ERR_INVALID, ERR_NULL, ERR_PANIC};

/// GPU 会话缓存条目：同一网格（哈希一致）跨调用复用场景缓冲与批处理线程。
///
/// 为什么不每次新建：`Session::new` 会重新构建 BVH、上传场景缓冲（~1-3MB）并创建
/// 批处理线程；对 geonodes 连续 bake（同一网格连续几十~几百帧）这些是纯浪费。
/// 缓存容量 2，覆盖「工具 + geonodes」同时使用两种网格的场景。
struct GpuCacheEntry {
    hash: u64,
    mode: i32,
    session: Arc<voxel_gpu::Session>,
}

const GPU_CACHE_CAP: usize = 2;
static GPU_CACHE: OnceLock<Mutex<Vec<GpuCacheEntry>>> = OnceLock::new();

/// 网格内容哈希（FNV-1a 64，覆盖顶点与面索引原始字节）。
///
/// 必须覆盖全部数据：哈希碰撞会复用错误网格的会话 → 输出错误，不能只采样部分。
fn mesh_hash(vs: &[f64], fs: &[i32]) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for &v in vs {
        for b in v.to_le_bytes() {
            h ^= b as u64;
            h = h.wrapping_mul(0x100_0000_01b3);
        }
    }
    for &v in fs {
        for b in v.to_le_bytes() {
            h ^= b as u64;
            h = h.wrapping_mul(0x100_0000_01b3);
        }
    }
    h
}

/// 缓存查找（命中返回会话并刷新 LRU）。
fn cache_get(hash: u64, mode: i32) -> Option<Arc<voxel_gpu::Session>> {
    let cache = GPU_CACHE.get_or_init(|| Mutex::new(Vec::new()));
    let mut list = cache.lock().ok()?;
    let pos = list.iter().position(|e| e.hash == hash && e.mode == mode)?;
    let entry = list.remove(pos);
    let session = entry.session.clone();
    list.push(entry); // LRU：命中移到末尾
    Some(session)
}

/// 缓存写入（容量上限内淘汰最旧）。
fn cache_put(hash: u64, mode: i32, session: Arc<voxel_gpu::Session>) {
    let cache = GPU_CACHE.get_or_init(|| Mutex::new(Vec::new()));
    if let Ok(mut list) = cache.lock() {
        list.push(GpuCacheEntry { hash, mode, session });
        if list.len() > GPU_CACHE_CAP {
            list.remove(0);
        }
    }
}

/// **惰性** GPU 采样器：只有真正需要深轮采样时才构建场景/会话。
///
/// 背景（游戏内实测）：默认配置 r64=D（仅 r16）时完全不需要 GPU 深轮采样，
/// 但早期实现每次 voxelize 都无条件 `GpuSceneData::build`（重建 BVH）+ 创建会话
/// （上传场景 + 批处理线程），在小区域/大网格场景造成几十~几百 ms 的纯浪费。
/// 改为惰性后：r64=D 的调用**零 GPU 开销**；只有 A/B/C 档第一次真正提交稀疏采样时
/// 才构建场景并创建会话（之后由 LRU 缓存复用）。
struct LazyGpuSampler<'a> {
    verts: &'a [f64],
    faces: &'a [i32],
    mode: i32,
    session: Mutex<Option<Arc<voxel_gpu::Session>>>,
    /// 本次 voxelize 内 GPU 会话创建/采样一旦失败，后续格不再重复尝试。
    failed: AtomicBool,
}

impl<'a> LazyGpuSampler<'a> {
    fn get(&self) -> Option<Arc<voxel_gpu::Session>> {
        if self.failed.load(Ordering::Relaxed) {
            return None;
        }
        let mut guard = self.session.lock().ok()?;
        if let Some(s) = guard.as_ref() {
            return Some(s.clone());
        }
        let hash = mesh_hash(self.verts, self.faces);
        let session = if let Some(s) = cache_get(hash, self.mode) {
            s
        } else {
            let scene = voxel_lib::gpu::GpuSceneData::build(self.verts, self.faces);
            let s = match voxel_gpu::Session::new(&scene, self.mode) {
                Ok(s) => Arc::new(s),
                Err(_) => {
                    self.failed.store(true, Ordering::Relaxed);
                    return None;
                }
            };
            cache_put(hash, self.mode, s.clone());
            s
        };
        *guard = Some(session.clone());
        Some(session)
    }
}

impl voxel_lib::gpu::GpuDeepSampler for LazyGpuSampler<'_> {
    fn sample_sparse(
        &self,
        cell: [i32; 3],
        res: u32,
        solid: bool,
        samples: &[u32],
    ) -> Option<voxel_lib::gpu::SparseOutcome> {
        let session = self.get()?;
        let out = session.sample_sparse(cell, res, solid, samples);
        if out.is_none() {
            // 会话已被后端标记失败 / 采样失败：本 voxelize 剩余格直接走 CPU。
            self.failed.store(true, Ordering::Relaxed);
        }
        out
    }

    fn backend_name(&self) -> &'static str {
        "vulkan+"
    }
}

/// 区域 → 输出缓冲上界（体素化/元球共用）。
#[inline]
pub(crate) fn max_out_for_region(
    min_x: i32, min_y: i32, min_z: i32,
    max_x: i32, max_y: i32, max_z: i32,
) -> i64 {
    let nx = (max_x - min_x + 1) as i64;
    let ny = (max_y - min_y + 1) as i64;
    let nz = (max_z - min_z + 1) as i64;
    if nx <= 0 || ny <= 0 || nz <= 0 {
        return HEADER_SIZE as i64;
    }
    HEADER_SIZE as i64 + nx * ny * nz * BLOCK_STRIDE as i64
}

/// [`morescript_mesh_voxelize`] 的输出缓冲上界。
#[no_mangle]
pub extern "C" fn morescript_mesh_voxelize_max_out(
    min_x: i32, min_y: i32, min_z: i32,
    max_x: i32, max_y: i32, max_z: i32,
) -> i64 {
    max_out_for_region(min_x, min_y, min_z, max_x, max_y, max_z)
}

/// 三角网格体素化。
///
/// 输入借用调用方内存（零拷贝），输出写进预分配缓冲，返回写入的 i32 个数。
#[no_mangle]
pub extern "C" fn morescript_mesh_voxelize(
    verts: *const f64, verts_len: usize,
    faces: *const i32, faces_len: usize,
    min_x: i32, min_y: i32, min_z: i32,
    max_x: i32, max_y: i32, max_z: i32,
    convex: i32,
    // 实体分类模式：1 = AABB 光栅化 + 泛洪 + 有符号 winding（并集语义），0 = 旧射线奇偶。
    solid_mode: i32,
    // 深轮策略：0 = A 完整 / 1 = B 跨族才升级（默认）/ 2 = D 关闭深轮（由配置传入）。
    r64_mode: i32,
    // GPU 深轮加速模式：0 = 关闭（默认）；1 = 自动；2 = Vulkan；3 = DX12；4 = GL。
    // 初始化失败/不可用时自动回退纯 CPU（不报错，保证功能可用）。
    gpu_mode: i32,
    variant_mask: i32,
    voxel_eps: f32,
    collect_stats: i32,
    out: *mut i32, out_cap: usize,
) -> i64 {
    if verts.is_null() || faces.is_null() || out.is_null() {
        return ERR_NULL;
    }
    // SAFETY: 调用方保证指针在调用期间有效且长度正确
    let vs = unsafe { in_slice(verts, verts_len) };
    let fs = unsafe { in_slice(faces, faces_len) };

    // 参数校验：非法输入返回 ERR_INVALID（而不是让内核 panic 成 ERR_PANIC）。
    // 正常路径只做一次线性扫描，开销远小于体素化本身。
    if vs.len() % 3 != 0 || fs.len() % 3 != 0
        || !voxel_eps.is_finite() || voxel_eps < 0.0
    {
        return ERR_INVALID;
    }
    let vc = vs.len() / 3;
    if vs.iter().any(|v| !v.is_finite())
        || fs.iter().any(|&i| i < 0 || (i as usize) >= vc)
    {
        return ERR_INVALID;
    }
    let nx = max_x as i64 - min_x as i64 + 1;
    let ny = max_y as i64 - min_y as i64 + 1;
    let nz = max_z as i64 - min_z as i64 + 1;
    if nx <= 0 || ny <= 0 || nz <= 0 {
        return ERR_INVALID;
    }
    match nx.checked_mul(ny).and_then(|n| n.checked_mul(nz)) {
        Some(total) if total <= i32::MAX as i64 => {}
        _ => return ERR_INVALID,
    }

    // GPU 采样器：惰性创建（r64=D 时零开销；真正需要深轮采样时才构建场景/会话）。
    let lazy_gpu = LazyGpuSampler {
        verts: vs,
        faces: fs,
        mode: gpu_mode,
        session: Mutex::new(None),
        failed: AtomicBool::new(false),
    };
    let gpu_ref: Option<&dyn voxel_lib::gpu::GpuDeepSampler> = if gpu_mode != 0 {
        Some(&lazy_gpu as &dyn voxel_lib::gpu::GpuDeepSampler)
    } else {
        None
    };
    let result = ffi_guard!(
        ERR_PANIC,
        voxelize(
            vs, fs,
            min_x, min_y, min_z, max_x, max_y, max_z,
            convex != 0, solid_mode != 0, r64_mode, gpu_ref, variant_mask, voxel_eps, collect_stats != 0,
        )
    );
    // SAFETY: 调用方保证 out 至少 out_cap 个 i32
    unsafe { write_out(&result, out, out_cap) }
}

/// [`morescript_mesh_resample`] 的 `out` 长度（调用方需按此分配）。
#[no_mangle]
pub extern "C" fn morescript_mesh_resample_out_len(draw_size: i32) -> i64 {
    // resample 的 out 是 draw_size×draw_size 的索引缓冲
    let s = draw_size.max(0) as i64;
    s * s
}

/// 蓝图重采样（`NativeMimic.resample`）。
///
/// 与 JNI 版的关键差异：**out 由调用方预分配**且本函数只在成功时写入。
/// JNI 版用 `CopyBack` 模式取数组，panic 时会留下半写入的脏数据；
/// 这里改为「先算完、长度够再一次性写出」，从结构上消除该风险。
///
/// 返回 `1` 成功 / `0` 失败（与 JNI 的 `boolean` 语义一致）。
#[no_mangle]
pub extern "C" fn morescript_mesh_resample(
    grid: *const i8, grid_len: usize,
    grid_w: i32, grid_h: i32,
    gx0: i32, gy0: i32,
    draw_size: i32, voxel_size: i32, layers: i32,
    complementary: i32,
    enabled: *const i8, enabled_len: usize,
    masks: *const i64, masks_len: usize,
    areas: *const i32, areas_len: usize,
    vx0: i32, vy0: i32, vx1: i32, vy1: i32,
    out: *mut i32, out_len: usize,
) -> i32 {
    if grid.is_null() || out.is_null() {
        return 0;
    }
    if grid_w < 0 || grid_h < 0 || draw_size < 0 || voxel_size < 0 {
        return 0;
    }

    // SAFETY: 调用方保证各指针有效、长度正确
    let grid_s = unsafe { in_slice(grid, grid_len) };
    let enabled_s = unsafe { in_slice(enabled, enabled_len) };
    let masks_s = unsafe { in_slice(masks, masks_len) };
    let areas_s = unsafe { in_slice(areas, areas_len) };

    // i8 → u8 位级重解释（Java byte 有符号，语义上按无符号用）
    let grid_u8: Vec<u8> = grid_s.iter().map(|&b| b as u8).collect();
    let enabled_u8: Vec<u8> = enabled_s.iter().map(|&b| b as u8).collect();
    // i64 → u64 位级重解释
    let masks_u64: Vec<u64> = masks_s.iter().map(|&b| b as u64).collect();

    // 先在 Rust 侧算完（out 用临时缓冲），成功再写出 —— 避免半写入
    let computed = ffi_guard!(0, {
        let mut tmp = vec![0i32; out_len];
        resample(
            &grid_u8,
            grid_w as usize, grid_h as usize,
            gx0 as usize, gy0 as usize,
            draw_size as usize, voxel_size as usize, layers as usize,
            complementary != 0,
            &enabled_u8, &masks_u64, &areas_s,
            vx0 as usize, vy0 as usize, vx1 as usize, vy1 as usize,
            &mut tmp,
        );
        tmp
    });

    if computed.len() > out_len {
        return 0;
    }
    // SAFETY: 调用方保证 out 至少 out_len 个 i32
    let n = unsafe { write_out(&computed, out, out_len) };
    if n < 0 { 0 } else { 1 }
}

/// 保留：`ERR_CAPACITY` 在本模块被 `write_out` 间接使用，显式引用避免 unused 警告。
#[allow(dead_code)]
const _ERR_CAPACITY_USED: i64 = ERR_CAPACITY;

/// 设置薄区域阈值（方块，严格小于它算「细」）。
///
/// <p>契约：`threshold` 必须是有限正数；返回 `1` = 已接受，`0` = 参数非法（保持原值）。
/// 该接口只影响 `variant_mask` 打开薄分区调试位（bit 30）时的分区判定，
/// 不改变 `morescript_mesh_voxelize` 的签名与既有输出。
#[no_mangle]
pub extern "C" fn morescript_thin_set_threshold(threshold: f32) -> i32 {
    ffi_guard!(0, voxel_lib::set_threshold(threshold))
}

/// 保留：`in_slice_mut` 供后续 in-place 接口使用。
#[allow(dead_code)]
fn _unused_in_slice_mut<'a>(p: *mut i32, n: usize) -> &'a mut [i32] {
    unsafe { in_slice_mut(p, n) }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{ERR_CAPACITY, ERR_INVALID, ERR_NULL};

    fn box_mesh() -> (Vec<f64>, Vec<i32>) {
        let v = vec![
            4.0, 4.0, 4.0, 12.0, 4.0, 4.0, 12.0, 4.0, 12.0, 4.0, 4.0, 12.0,
            4.0, 12.0, 4.0, 12.0, 12.0, 4.0, 12.0, 12.0, 12.0, 4.0, 12.0, 12.0,
        ];
        let f = vec![
            0, 1, 2, 0, 2, 3, 4, 6, 5, 4, 7, 6, 0, 5, 1, 0, 4, 5,
            3, 6, 7, 3, 2, 6, 0, 7, 4, 0, 3, 7, 1, 6, 2, 1, 5, 6,
        ];
        (v, f)
    }

    fn call(
        v: &[f64], f: &[i32], bounds: [i32; 6], eps: f32, cap: usize,
    ) -> (i64, Vec<i32>) {
        let mut out = vec![0i32; cap];
        let n = morescript_mesh_voxelize(
            v.as_ptr(), v.len(), f.as_ptr(), f.len(),
            bounds[0], bounds[1], bounds[2], bounds[3], bounds[4], bounds[5],
            0, 1, 2, 0, 0x7F, eps, 1,
            out.as_mut_ptr(), out.len(),
        );
        (n, out)
    }

    #[test]
    fn valid_mesh_and_capacity_contract() {
        let (v, f) = box_mesh();
        let bounds = [0, 0, 0, 16, 16, 16];
        let cap = max_out_for_region(0, 0, 0, 16, 16, 16) as usize;
        let (n, out) = call(&v, &f, bounds, 0.001, cap);
        assert!(n > 12, "valid FFM call failed: {n}");
        assert!(out.len() >= n as usize);
        assert_eq!(out[8], 512, "8x8x8 box should yield 512 blocks");

        let (n, _) = call(&v, &f, bounds, 0.001, 1);
        assert_eq!(n, ERR_CAPACITY, "undersized output buffer must report ERR_CAPACITY");
    }

    #[test]
    fn malformed_inputs_return_err_invalid() {
        let (v, f) = box_mesh();
        let bounds = [0, 0, 0, 16, 16, 16];
        let cap = 64;

        let mut odd_v = v.clone();
        odd_v.push(0.0);
        assert_eq!(call(&odd_v, &f, bounds, 0.001, cap).0, ERR_INVALID);

        let mut odd_f = f.clone();
        odd_f.push(0);
        assert_eq!(call(&v, &odd_f, bounds, 0.001, cap).0, ERR_INVALID);

        let mut oob = f.clone();
        oob[0] = 99_999;
        assert_eq!(call(&v, &oob, bounds, 0.001, cap).0, ERR_INVALID);

        let mut neg = f.clone();
        neg[1] = -1;
        assert_eq!(call(&v, &neg, bounds, 0.001, cap).0, ERR_INVALID);

        let mut nan_v = v.clone();
        nan_v[0] = f64::NAN;
        assert_eq!(call(&nan_v, &f, bounds, 0.001, cap).0, ERR_INVALID);

        let mut inf_v = v.clone();
        inf_v[1] = f64::INFINITY;
        assert_eq!(call(&inf_v, &f, bounds, 0.001, cap).0, ERR_INVALID);

        assert_eq!(call(&v, &f, bounds, f32::NAN, cap).0, ERR_INVALID);
        assert_eq!(call(&v, &f, bounds, -0.001, cap).0, ERR_INVALID);
        assert_eq!(call(&v, &f, [16, 16, 16, 0, 0, 0], 0.001, cap).0, ERR_INVALID);
        assert_eq!(
            call(&v, &f, [-1_000_000_000, 0, 0, 1_000_000_000, 1, 1], 0.001, cap).0,
            ERR_INVALID
        );

        // 空指针：优先返回 ERR_NULL。
        let mut out = vec![0i32; cap];
        let n = morescript_mesh_voxelize(
            std::ptr::null(), 0, f.as_ptr(), f.len(),
            0, 0, 0, 16, 16, 16,
            0, 1, 2, 0, 0x7F, 0.001, 1,
            out.as_mut_ptr(), out.len(),
        );
        assert_eq!(n, ERR_NULL);
    }

    #[test]
    fn valid_empty_mesh_is_empty_header_not_error() {
        let (n, out) = call(&[], &[], [0, 0, 0, 8, 8, 8], 0.001, 32);
        assert_eq!(n, 12, "empty mesh must return a valid 12-int header");
        assert_eq!(out[8], 0);
    }
}
