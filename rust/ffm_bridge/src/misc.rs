//! 其它模块 FFM 导出：Patina 曲度 / Aetherflow 羊毛网络 / Magnet 磁场线 /
//! VoxelShader 可见性与光照 / 协议指纹（7 个入口 + 6 个长度辅助）。
//!
//! 逐条对应 JNI 壳：
//!
//! | 本模块符号 | JNI 入口 | crate |
//! |---|---|---|
//! | [`morescript_patina_curvatures`] | `NativePatina.curvatures` | `patina_jni` |
//! | [`morescript_aetherflow_simulate`] | `NativeAetherflow.simulate` | `aetherflow_jni` |
//! | [`morescript_magnet_field_lines`] | `NativeMagnet.fieldLines` | `magnet_jni` |
//! | [`morescript_voxelshader_face_visibility`] | `NativeVoxelShader.faceVisibility` | `voxelshader_jni` |
//! | [`morescript_voxelshader_shade_faces`] | `NativeVoxelShader.shadeFaces` | `voxelshader_jni` |
//! | [`morescript_voxelshader_ray_shadow`] | `NativeVoxelShader.rayShadow` | `voxelshader_jni` |
//! | [`morescript_protocol_signature`] | `NativeProtocol.signature`（**JNI 侧从未实现**） | `voxel_jni` |
//!
//! ## 共同的失败契约
//!
//! JNI 版一律「失败返回 `null` → Java 回退参考实现」，本层改为返回 `ERR_*` 负数，
//! Java 侧用 `FfmStatus.isOk` 判定后同样回退 —— 端到端行为不变，但失败原因可区分。
//!
//! ## 负数入参
//!
//! JNI 里 `jint` 直接 `as usize`，负值会回绕成天文数字（`magnet_jni` 为此专门加了
//! `max(1)` 钳制，`aetherflow_jni` 漏了，负 `segments` 会触发巨分配 abort）。
//! 本层对这类参数统一先钳制再转 `usize`，并在各函数文档里注明钳制值。

use aetherflow_lib::simulate;
use magnet_lib::field_lines;
use patina_lib::curvatures;
use voxelshader_lib::grid::{Dims, Grid};
use voxelshader_lib::lighting::{shade_faces, Light, ShadeParams, Sun};
use voxelshader_lib::shadow::ray_shadow;
use voxelshader_lib::visibility::{face_visibility, Frustum};

use crate::{ffi_guard, in_slice, truthy, write_out, ERR_INVALID, ERR_NULL, ERR_PANIC};

/// `i8` → `u8` 位级重解释（Java `byte` 有符号，语义上按无符号用）。
#[inline]
fn as_u8(s: &[i8]) -> Vec<u8> {
    s.iter().map(|&b| b as u8).collect()
}

/// 输入数组的空指针判定：**只有「声明了长度却给空指针」才算错**。
///
/// `len == 0` 允许空指针（与 `lib.rs` 的 `in_slice`、`noise.rs` 的 `params` 一致）——
/// 这既拦住了「忘了传数组」这类真错误，又不至于让 Java 侧对空数组
/// （如「没有点光源」的 `light_rgb`）被迫造一个非空指针。
#[inline]
fn null_in<T>(ptr: *const T, len: usize) -> bool {
    ptr.is_null() && len > 0
}

/// 由尺寸/原点参数构造网格维度（与 JNI 一致：负尺寸钳为 0）。
#[inline]
fn dims_of(
    size_x: i32, size_y: i32, size_z: i32,
    pad: i32,
    min_x: i32, min_y: i32, min_z: i32,
) -> Dims {
    Dims::new(
        size_x.max(0) as usize,
        size_y.max(0) as usize,
        size_z.max(0) as usize,
        pad,
        min_x,
        min_y,
        min_z,
    )
}

// ==================================================================
// Patina 曲度
// ==================================================================

/// [`morescript_patina_curvatures`] 的输出元素个数 = `coords_len / 3`。
///
/// (`curvatures` 按 `par_chunks(3)` 逐方块计算，每方块一个 f32。)
#[no_mangle]
pub extern "C" fn morescript_patina_curvatures_out_len(coords_len: usize) -> i64 {
    (coords_len / 3) as i64
}

/// 批量曲度计算（`NativePatina.curvatures`）。
///
/// * `solid`：平铺字节网格，索引 `x*size_y*size_z + y*size_z + z`（含 `pad`），长度须 ≥ 体积；
/// * `coords`：`3*k` 交错的世界坐标 `(x,y,z)`，**长度必须是 3 的倍数**；
/// * `radius`：采样半径（1..8），邻域 `(2r+1)³`；
/// * `pad` / `min_*`：网格填充与原点，网格坐标 `bx = x - min_x + pad`；
/// * `w_layer` / `w_flat` / `w_corner`：曼哈顿层权重、各半径平面基准、凸角基准
///   （Java 标定后传入，三者的**语义不可在此重算**）。
///
/// 返回写入 `out` 的 f32 个数（= `k`）；失败：`ERR_NULL` / `ERR_INVALID` /
/// `ERR_CAPACITY` / `ERR_PANIC`。
///
/// 与 JNI 的差异：
/// 1. `coords_len % 3 != 0` 时 JNI 会在 `par_chunks` 的残块上索引越界 panic（被 catch
///    成 `null` 回退）；这里直接判 `ERR_INVALID`，语义相同但更早、更省事；
/// 2. `solid` 短于体积时 JNI 同样靠 panic 兜底，这里判 `ERR_INVALID`；
/// 3. `radius` / `pad` 照抄 JNI 的 `as usize`（`i32` 往返截断后数值不变，
///    负 `radius` 在库内表现为「空邻域」，与 JNI 逐位一致）。
#[no_mangle]
pub extern "C" fn morescript_patina_curvatures(
    solid: *const i8, solid_len: usize,
    size_x: i32, size_y: i32, size_z: i32,
    coords: *const i32, coords_len: usize,
    radius: i32,
    pad: i32,
    min_x: i32, min_y: i32, min_z: i32,
    w_layer: *const f32, w_layer_len: usize,
    w_flat: *const f32, w_flat_len: usize,
    w_corner: *const f32, w_corner_len: usize,
    out: *mut f32, out_cap: usize,
) -> i64 {
    if null_in(solid, solid_len)
        || null_in(coords, coords_len)
        || null_in(w_layer, w_layer_len)
        || null_in(w_flat, w_flat_len)
        || null_in(w_corner, w_corner_len)
        || out.is_null()
    {
        return ERR_NULL;
    }
    if coords_len % 3 != 0 {
        return ERR_INVALID;
    }
    let sx = size_x.max(0) as usize;
    let sy = size_y.max(0) as usize;
    let sz = size_z.max(0) as usize;
    if solid_len < sx * sy * sz {
        return ERR_INVALID;
    }

    // SAFETY: 调用方保证各指针在调用期间有效且长度正确
    let solid_s = unsafe { in_slice(solid, solid_len) };
    let coords_s = unsafe { in_slice(coords, coords_len) };
    let wl = unsafe { in_slice(w_layer, w_layer_len) };
    let wf = unsafe { in_slice(w_flat, w_flat_len) };
    let wc = unsafe { in_slice(w_corner, w_corner_len) };

    // rayon 并行：单点 panic 不能跨 FFI
    let result = ffi_guard!(
        ERR_PANIC,
        curvatures(solid_s, sx, sy, sz, coords_s, radius as usize, pad as usize, min_x, min_y, min_z, wl, wf, wc)
    );
    // SAFETY: 调用方保证 out 至少 out_cap 个 f32
    unsafe { write_out(&result, out, out_cap) }
}

// ==================================================================
// Aetherflow 羊毛网络
// ==================================================================

/// [`morescript_aetherflow_simulate`] 的输出元素个数。
///
/// 输出为 `m × n` 条线、每条 `(out_seg+1)` 个点、每点 3 个 f64，其中
/// `m = top_len/3`、`n = bottom_len/3`、`out_seg = max(segments, 2)`
/// （物理迭代段数被库内压到 ≤16，但**输出**仍细分到用户精度，见 `aetherflow_lib`）。
#[no_mangle]
pub extern "C" fn morescript_aetherflow_simulate_out_len(
    top_len: usize,
    bottom_len: usize,
    segments: i32,
) -> i64 {
    let m = (top_len / 3) as i64;
    let n = (bottom_len / 3) as i64;
    let seg = segments.max(2) as i64;
    m.saturating_mul(n).saturating_mul(seg + 1).saturating_mul(3)
}

/// 羊毛收缩网络模拟（`NativeAetherflow.simulate`）。
///
/// * `top_pts` / `bottom_pts`：`3*m` / `3*n` 交错锚点，做全连接；
/// * `segments`：输出细分段数，库内取 `max(segments, 2)`；
/// * `max_frames`：物理迭代帧数上限（**负数钳为 0**，即不做迭代、输出直线插值）；
/// * `repel_pts`：`4*k` 交错 `(x,y,z,r)` 排斥球，**可为空**（空指针 + 长度 0）。
///
/// 输出为扁平化的 `Vec<Vec<f64>>`（与 JNI 的 `.flatten()` 逐位一致），
/// 返回写入的 f64 个数（= [`morescript_aetherflow_simulate_out_len`]）。
/// 失败：`ERR_NULL` / `ERR_INVALID` / `ERR_CAPACITY` / `ERR_PANIC`。
///
/// 与 JNI 的差异：
/// 1. 长度先按公式校验（`top_len % 3` / `bottom_len % 3` 必须为 0）——
///    JNI 用 `len/3` 向下取整，尾部残元素被静默忽略，这里显式拒绝；
/// 2. 负 `segments` 在 JNI 会回绕成巨值并触发巨分配 abort，这里钳为 2；
/// 3. `top_pts` / `bottom_pts` 是必需数组：**长度 > 0 却给空指针**报 `ERR_NULL`
///    （JNI 把空指针当空数组、静默输出空结果；这里把「指针传错」和「真的没有输入」
///    区分开 —— 空输入请传非空指针 + 长度 0）。
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "C" fn morescript_aetherflow_simulate(
    top_pts: *const f64, top_len: usize,
    bottom_pts: *const f64, bottom_len: usize,
    segments: i32,
    max_frames: i32,
    spring: f64,
    bend: f64,
    attraction: f64,
    attraction_radius: f64,
    repulsion: f64,
    repulsion_radius: f64,
    repel_pts: *const f64, repel_len: usize,
    repel_strength: f64,
    out: *mut f64, out_cap: usize,
) -> i64 {
    if null_in(top_pts, top_len) || null_in(bottom_pts, bottom_len) || out.is_null() {
        return ERR_NULL;
    }
    if top_len % 3 != 0 || bottom_len % 3 != 0 || repel_len % 4 != 0 {
        return ERR_INVALID;
    }

    // SAFETY: 调用方保证指针在调用期间有效且长度正确；repel 允许空指针（长度 0）
    let top = unsafe { in_slice(top_pts, top_len) };
    let bottom = unsafe { in_slice(bottom_pts, bottom_len) };
    let repel = unsafe { in_slice(repel_pts, repel_len) };

    let seg_in = segments.max(2) as usize;
    let frames = max_frames.max(0) as usize;

    let flat = ffi_guard!(ERR_PANIC, {
        simulate(
            top,
            bottom,
            seg_in,
            frames,
            spring,
            bend,
            attraction,
            attraction_radius,
            repulsion,
            repulsion_radius,
            repel,
            repel_strength,
        )
        .into_iter()
        .flatten()
        .collect::<Vec<f64>>()
    });
    // SAFETY: 调用方保证 out 至少 out_cap 个 f64
    unsafe { write_out(&flat, out, out_cap) }
}

// ==================================================================
// Magnet 磁场线
// ==================================================================

/// [`morescript_magnet_field_lines`] 的输出缓冲**上界**。
///
/// 每条场线的点数取决于提前终止（出界 / 被捕获 / 进入排斥球），是数据相关的，
/// 故只能给上界：`1（头部 lineCount）+ seeds + seeds × max_steps × 3`，
/// 其中 `seeds = 正强度磁极数 × max(density, 1)`（与 `magnet_lib` 的种子逻辑一致：
/// 只有 `strength > 0` 的 N 极发射）。
///
/// 头部布局决定了**无法事后补齐**：`[lineCount, len0..lenN-1, pts...]` 的前半段
/// 与后半段长度互相牵制，所以调用方必须一次给足缓冲（不足时返回 `ERR_CAPACITY`）。
/// `poles` 为空指针 / 长度非 4 的倍数返回 `ERR_NULL` / `ERR_INVALID`。
#[no_mangle]
pub extern "C" fn morescript_magnet_field_lines_max_out(
    poles: *const f64,
    poles_len: usize,
    density: i32,
    max_steps: i32,
) -> i64 {
    if null_in(poles, poles_len) {
        return ERR_NULL;
    }
    if poles_len % 4 != 0 {
        return ERR_INVALID;
    }
    // SAFETY: 调用方保证 poles 至少 poles_len 个 f64
    let p = unsafe { in_slice(poles, poles_len) };
    let emitters = p.chunks_exact(4).filter(|c| c[3] > 0.0).count() as i64;
    let seeds = emitters.saturating_mul(density.max(1) as i64);
    // 头部 1 项 + 每条线 1 项长度 + 每条线最多 max_steps 个点 × 3 分量
    1 + seeds + seeds.saturating_mul(max_steps.max(1) as i64).saturating_mul(3)
}

/// 磁场线追踪（`NativeMagnet.fieldLines`）。
///
/// * `poles`：`4*k` 交错 `(x,y,z,strength)`，正 = N 极（发射种子）；
/// * `repel_pts`：`4*k` 交错 `(x,y,z,r)`，**可为空**（空指针 + 长度 0）；
/// * `domain`：6 元组 `minX,minY,minZ,maxX,maxY,maxZ`，长度须 ≥ 6；
/// * `decay` / `density` / `max_steps`：负数分别钳为 1（与 JNI 的 `max(1)` 一致）。
///
/// 输出布局与 JNI 逐位一致：`[lineCount, len0..lenN-1, pts...]`，
/// 其中 `len_i` 是第 i 条线的**点数**（非分量数），`pts` 为各线 `3*n` 交错 `(x,y,z)`。
/// 返回写入的 f64 个数；失败：`ERR_NULL` / `ERR_INVALID` / `ERR_CAPACITY` / `ERR_PANIC`。
///
/// 与 JNI 的差异：JNI 对空指针数组按「空数组」处理（`poles` 为空指针时输出
/// `[0.0]`），本层要求 `poles` / `domain` 必需（空指针 → `ERR_NULL`），
/// `repel_pts` 仍可缺省 —— 判据是「空指针几乎总是编程错误，而非有意义的空输入」。
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "C" fn morescript_magnet_field_lines(
    poles: *const f64, poles_len: usize,
    repel_pts: *const f64, repel_len: usize,
    domain: *const f64, domain_len: usize,
    decay: i32,
    density: i32,
    step: f64,
    max_steps: i32,
    out: *mut f64, out_cap: usize,
) -> i64 {
    if null_in(poles, poles_len) || null_in(domain, domain_len) || out.is_null() {
        return ERR_NULL;
    }
    if poles_len % 4 != 0 || repel_len % 4 != 0 || domain_len < 6 {
        return ERR_INVALID;
    }

    // SAFETY: 调用方保证指针有效、长度正确；repel 允许空指针
    let poles_s = unsafe { in_slice(poles, poles_len) };
    let repel_s = unsafe { in_slice(repel_pts, repel_len) };
    let domain_s = unsafe { in_slice(domain, domain_len) };

    let decay = decay.max(1) as usize;
    let density = density.max(1) as usize;
    let steps = max_steps.max(1) as usize;

    let flat = ffi_guard!(ERR_PANIC, {
        let lines = field_lines(poles_s, repel_s, domain_s, decay, density, step, steps);
        let mut flat: Vec<f64> =
            Vec::with_capacity(1 + lines.len() + lines.iter().map(|l| l.len()).sum::<usize>());
        flat.push(lines.len() as f64);
        for l in &lines {
            flat.push((l.len() / 3) as f64);
        }
        for l in &lines {
            flat.extend_from_slice(l);
        }
        flat
    });
    // SAFETY: 调用方保证 out 至少 out_cap 个 f64（不足则返回 ERR_CAPACITY，不半写）
    unsafe { write_out(&flat, out, out_cap) }
}

// ==================================================================
// VoxelShader：可见性
// ==================================================================

/// [`morescript_voxelshader_face_visibility`] 的输出元素个数 = 网格体积
/// （负尺寸按 0 计，与 JNI 的 `max(0)` 一致）。
#[no_mangle]
pub extern "C" fn morescript_voxelshader_face_visibility_out_len(
    size_x: i32,
    size_y: i32,
    size_z: i32,
) -> i64 {
    (size_x.max(0) as i64) * (size_y.max(0) as i64) * (size_z.max(0) as i64)
}

/// 逐面可见性掩码（`NativeVoxelShader.faceVisibility`）。
///
/// * `solid`：`size_x*size_y*size_z` 的占据场（含 `pad`），长度须**恰好**等于体积；
/// * `view_projection`：16 个 f32 的**列主序**矩阵（JOML `Matrix4f.get(float[])`）；
/// * `exposed_only`：非 0 = 只算暴露面（不叠视锥）。
///
/// 输出每格一个 `i8`（Java `byte`，取值 0..=63），位 0..5 对应
/// `+X, −X, +Y, −Y, +Z, −Z`（ADR-003 §4.2）；返回写入的字节数。
/// 失败：`ERR_NULL` / `ERR_INVALID` / `ERR_CAPACITY` / `ERR_PANIC`。
///
/// 与 JNI 的差异：**无**（连「视锥算了但用不上」这一点也原样保留）。
/// 注意 JNI 两条分支传给 `face_visibility` 的 `camera` 都是 `None`，
/// 而库在 `camera == None` 时直接返回暴露面掩码 —— 也就是说当前
/// `view_projection` 实际不参与结果。本层照抄以保持两侧逐位一致；
/// 若将来要真正启用视锥剔除，须**同时**改 JNI 与本层（属行为变更，不在本次范围）。
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "C" fn morescript_voxelshader_face_visibility(
    solid: *const i8, solid_len: usize,
    size_x: i32, size_y: i32, size_z: i32,
    pad: i32,
    min_x: i32, min_y: i32, min_z: i32,
    view_projection: *const f32, view_projection_len: usize,
    exposed_only: i32,
    out: *mut i8, out_cap: usize,
) -> i64 {
    if null_in(solid, solid_len) || null_in(view_projection, view_projection_len) || out.is_null() {
        return ERR_NULL;
    }
    if view_projection_len != 16 {
        return ERR_INVALID;
    }
    let dims = dims_of(size_x, size_y, size_z, pad, min_x, min_y, min_z);
    if solid_len != dims.len() {
        return ERR_INVALID;
    }

    // SAFETY: 调用方保证指针有效、长度正确
    let solid_s = unsafe { in_slice(solid, solid_len) };
    let vp_s = unsafe { in_slice(view_projection, 16) };
    let mut vp = [0f32; 16];
    vp.copy_from_slice(vp_s);

    // rayon 并行：单点 panic 不能跨 FFI
    let mask = ffi_guard!(ERR_PANIC, {
        let grid = Grid::from_solid(dims, solid_s);
        let frustum = Frustum::from_view_projection(&vp);
        if truthy(exposed_only) {
            face_visibility(&grid, None, None, true)
        } else {
            face_visibility(&grid, Some(&frustum), None, false)
        }
    });

    let signed: Vec<i8> = mask.iter().map(|&b| b as i8).collect();
    // SAFETY: 调用方保证 out 至少 out_cap 个 i8
    unsafe { write_out(&signed, out, out_cap) }
}

// ==================================================================
// VoxelShader：光照
// ==================================================================

/// [`morescript_voxelshader_shade_faces`] 的输出元素个数 = `2 × 网格体积`
/// （前一半阴影系数，后一半选定面索引；负尺寸按 0 计）。
#[no_mangle]
pub extern "C" fn morescript_voxelshader_shade_faces_out_len(
    size_x: i32,
    size_y: i32,
    size_z: i32,
) -> i64 {
    2 * (size_x.max(0) as i64) * (size_y.max(0) as i64) * (size_z.max(0) as i64)
}

/// 逐面光照求值（`NativeVoxelShader.shadeFaces`）。
///
/// 输入布局与 JNI 完全一致：
/// * `solid` / `fill` / `face_mask`：各 `体积` 个 `i8`（`fill`、`face_mask` 按无符号位级重解释）；
/// * `light_pos`：`3n` 交错 `(x,y,z)`；`light_rgb`：`n` 个 `0xRRGGBB`；
/// * `light_scalar`：`4n` 交错 `(intensity, decay, radius, alpha)`；
/// * `settings`：7 个 f32 =
///   `(ambient, ambient_horizon, ao_strength, shadow_softness, wrap, sun_intensity, sun_softness)`；
/// * `shadow_samples`：软阴影采样数（1 = 硬阴影；负数钳为 1）；
/// * `sun_dir`：3 个 f32 的光传播方向；`sun_rgb`：`0xRRGGBB`；`sun_enabled`：非 0 为开。
///
/// 输出 `2 × 体积` 个 f32：前一半 `shade`（`-1.0` = 未着色，见 `lighting::NO_SHADE`），
/// 后一半为选定面索引（未着色为 0）。返回写入个数；失败：`ERR_NULL` / `ERR_INVALID` /
/// `ERR_CAPACITY` / `ERR_PANIC`。
///
/// 与 JNI 的差异：无行为差异（`cast_shadows` 恒为 `true`、长度校验规则逐条照抄）。
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "C" fn morescript_voxelshader_shade_faces(
    solid: *const i8, solid_len: usize,
    fill: *const i8, fill_len: usize,
    size_x: i32, size_y: i32, size_z: i32,
    pad: i32,
    min_x: i32, min_y: i32, min_z: i32,
    face_mask: *const i8, face_mask_len: usize,
    light_pos: *const f32, light_pos_len: usize,
    light_rgb: *const i32, light_rgb_len: usize,
    light_scalar: *const f32, light_scalar_len: usize,
    settings: *const f32, settings_len: usize,
    shadow_samples: i32,
    sun_dir: *const f32, sun_dir_len: usize,
    sun_rgb: i32,
    sun_enabled: i32,
    out: *mut f32, out_cap: usize,
) -> i64 {
    if null_in(solid, solid_len)
        || null_in(fill, fill_len)
        || null_in(face_mask, face_mask_len)
        || null_in(light_pos, light_pos_len)
        || null_in(light_rgb, light_rgb_len)
        || null_in(light_scalar, light_scalar_len)
        || null_in(settings, settings_len)
        || null_in(sun_dir, sun_dir_len)
        || out.is_null()
    {
        return ERR_NULL;
    }
    let dims = dims_of(size_x, size_y, size_z, pad, min_x, min_y, min_z);
    let len = dims.len();
    let light_count = light_rgb_len;
    if solid_len != len
        || fill_len != len
        || face_mask_len != len
        || light_pos_len != light_count.saturating_mul(3)
        || light_scalar_len != light_count.saturating_mul(4)
        || settings_len != 7
        || sun_dir_len != 3
    {
        return ERR_INVALID;
    }

    // SAFETY: 调用方保证各指针有效且长度正确
    let solid_s = unsafe { in_slice(solid, solid_len) };
    let fill_s = unsafe { as_u8(in_slice(fill, fill_len)) };
    let mask_u8 = unsafe { as_u8(in_slice(face_mask, face_mask_len)) };
    let pos = unsafe { in_slice(light_pos, light_pos_len) };
    let rgb = unsafe { in_slice(light_rgb, light_rgb_len) };
    let scalar = unsafe { in_slice(light_scalar, light_scalar_len) };
    let set = unsafe { in_slice(settings, settings_len) };
    let sdir = unsafe { in_slice(sun_dir, sun_dir_len) };

    let mut lights = Vec::with_capacity(light_count);
    for i in 0..light_count {
        lights.push(Light {
            x: pos[i * 3],
            y: pos[i * 3 + 1],
            z: pos[i * 3 + 2],
            rgb: rgb[i] as u32,
            intensity: scalar[i * 4],
            decay: scalar[i * 4 + 1],
            radius: scalar[i * 4 + 2],
        });
    }
    let alpha: Vec<f32> = (0..light_count).map(|i| scalar[i * 4 + 3]).collect();

    let params = ShadeParams {
        ambient: set[0],
        ambient_horizon: set[1],
        ao_strength: set[2],
        cast_shadows: true,
        shadow_samples: shadow_samples.max(1) as u32,
        shadow_softness: set[3],
        wrap: set[4],
        sun: Sun {
            dir: [sdir[0], sdir[1], sdir[2]],
            rgb: sun_rgb as u32,
            intensity: set[5],
            softness: set[6],
            enabled: truthy(sun_enabled),
        },
    };

    // rayon 并行：单点 panic 不能跨 FFI
    let result = ffi_guard!(ERR_PANIC, {
        let grid = Grid::new(dims, solid_s, &fill_s);
        let (shade, face_sel) = shade_faces(&grid, &mask_u8, &lights, &alpha, params);
        let mut out_v: Vec<f32> = Vec::with_capacity(len * 2);
        out_v.extend_from_slice(&shade);
        out_v.extend(face_sel.iter().map(|f| *f as f32));
        out_v
    });
    // SAFETY: 调用方保证 out 至少 out_cap 个 f32
    unsafe { write_out(&result, out, out_cap) }
}

// ==================================================================
// VoxelShader：单条硬阴影射线
// ==================================================================

/// 单条硬阴影射线（`NativeVoxelShader.rayShadow`，调试面板 / 单元核对用）。
///
/// 返回 `1` = 被遮挡、`0` = 未遮挡**或参数非法**（与 JNI 的 `boolean` 语义一致：
/// JNI 同样把所有失败折叠成 `false`）。`origin` / `dir` 各 3 个 f32。
///
/// 与 JNI 的差异：无。失败原因不可区分是**刻意保留**的 —— 该入口是布尔语义的
/// 调试通路，Java 侧已有回退逻辑依赖 `false`。
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "C" fn morescript_voxelshader_ray_shadow(
    solid: *const i8, solid_len: usize,
    fill: *const i8, fill_len: usize,
    size_x: i32, size_y: i32, size_z: i32,
    pad: i32,
    min_x: i32, min_y: i32, min_z: i32,
    origin: *const f32, origin_len: usize,
    dir: *const f32, dir_len: usize,
    max_distance: f32,
) -> i32 {
    if null_in(solid, solid_len)
        || null_in(fill, fill_len)
        || null_in(origin, origin_len)
        || null_in(dir, dir_len)
    {
        return 0;
    }
    let dims = dims_of(size_x, size_y, size_z, pad, min_x, min_y, min_z);
    let len = dims.len();
    if solid_len != len || fill_len != len || origin_len != 3 || dir_len != 3 {
        return 0;
    }

    // SAFETY: 调用方保证各指针有效且长度正确
    let solid_s = unsafe { in_slice(solid, solid_len) };
    let fill_s = unsafe { as_u8(in_slice(fill, fill_len)) };
    let o = unsafe { in_slice(origin, 3) };
    let d = unsafe { in_slice(dir, 3) };

    let hit = ffi_guard!(0, {
        let grid = Grid::new(dims, solid_s, &fill_s);
        ray_shadow(&grid, [o[0], o[1], o[2]], [d[0], d[1], d[2]], max_distance)
    });
    if hit {
        1
    } else {
        0
    }
}

// ==================================================================
// 协议指纹
// ==================================================================

/// 类型码协议指纹（`NativeProtocol.signature`）。
///
/// 直接返回 `variant_core::protocol_signature()` —— 与 `voxel_lib::protocol_signature`
/// 是同一个函数（后者只是重导出）。算法：13 个协议常量按固定顺序做 FNV-1a 64 位哈希。
///
/// **JNI 侧从未实现该符号**：`voxel_jni` 里没有对应入口，Java 调
/// `NativeProtocol.signature()` 会 `UnsatisfiedLinkError` 后走优雅降级
/// （协议校验被跳过）。本层是该函数的**首个真实实现**，Java 侧改用 FFM 后
/// 启动握手才真正生效。
///
/// 返回值的**符号位是哈希的一部分，合法指纹可以为负**，不要用 `>= 0` 当成功判据；
/// 唯一失败路径（不可能发生的内存错误导致 panic）返回 `0`。
#[no_mangle]
pub extern "C" fn morescript_protocol_signature() -> i64 {
    ffi_guard!(0, variant_core::protocol_signature())
}
