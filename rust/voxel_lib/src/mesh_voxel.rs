//! 三角网格体素化驱动：分类（interior/edge/air）→ 边缘变体匹配 → 打包输出。
//!
//! 输出布局：`variant_core::HEADER_SIZE` 项统计头 + 每方块
//! `variant_core::BLOCK_STRIDE` 项 `[x, y, z, type, fillPct]`。
//!
//! 分类阶段先做**盒级粗筛**（`classify_region`）：不含三角形的体素块/体素格
//! 只需一次射线判定，其余回退到原有的 56 点外壳采样。粗筛只覆盖能证明
//! 「整盒同侧」的盒子，因此除已知的轴对齐退化格（见 `geom::classify_box_bvh` 注释）
//! 外输出不变。

use crate::geom::{
    build_convex_data, build_face_norms, classify_box_bvh, classify_box_convex, Bvh, ConvexData,
    FaceIdx, Vertex,
};
use crate::grid::GridIndex;
use crate::solid::classify_solid;
use crate::protocol::{CLASS_AIR, CLASS_EDGE, CLASS_INTERIOR, TYPE_FULL};
use crate::shell::{build_near_edge, shell_count};
use crate::thin::{build_thin_cells, FILL_THIN_DEBUG};
use crate::variant_pick::pick_variant;
use rayon::prelude::*;
use std::sync::atomic::{AtomicI32, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Instant;

/// 薄区域实验开关：`variant_mask` 的 **bit 30**（Java 侧 `VoxelizationHelper.THIN_DEBUG_BIT`）。
///
/// <p>置位时，被 [`crate::thin`] 判为「细部位」的格子一律输出
/// `[x, y, z, TYPE_FULL, FILL_THIN_DEBUG]`，由 Java 侧染成羊毛以便肉眼验证分区。
/// 该位不在 `VARIANT_*` 位序里，`active_variants_mask` 不会把它当变体类别。
pub(crate) const THIN_DEBUG_BIT: i32 = 1 << 30;

/// 半空间凸包快路径的最大面数。
///
/// `classify_box_convex` 对每个 4³ 块/格盒都遍历全部面（O(面数 × 盒数)）：
/// 实测 1536 面球比同参数 BVH 路径慢 56×、384 面慢 15×（见 OnlySt 基准）。
/// 面数超过该阈值时回退到 BVH 分类（`convex` 标志不再启用半空间快路径），
/// 避免高面数凸网格的性能悬崖；低面数（盒子/四面体/八面体等）保留快路径。
///
/// **语义影响**：半空间快路径与 solid 参数无关；回退后的通用分类器按 `solid`
/// 选择实体/奇偶语义（高面数凸体两种语义的体积相同，边界格 INTERIOR/EDGE
/// 归类可能不同）。该行为由 `golden_solid.rs` 的
/// `high_poly_convex_falls_back_to_general_classifier` 与黄金值锁定。
const CONVEX_FAST_MAX_FACES: usize = 16;

/// 校验原生入参，非法输入返回 `true`（调用方返回空 Vec → Java 记 NATIVE_FAILED）。
/// 这些检查把越界面索引、NaN/Inf 顶点、非有限 eps、空/反向包围盒等从 panic
/// 变成可区分的失败结果；正常路径开销是一次线性扫描（远小于体素化本身）。
fn invalid_input(
    verts: &[f64], faces_raw: &[i32],
    min_x: i32, min_y: i32, min_z: i32,
    max_x: i32, max_y: i32, max_z: i32,
    voxel_eps: f32,
) -> bool {
    if verts.len() % 3 != 0 || faces_raw.len() % 3 != 0 {
        return true;
    }
    let vc = verts.len() / 3;
    if !voxel_eps.is_finite() || voxel_eps < 0.0 {
        return true;
    }
    if verts.iter().any(|v| !v.is_finite()) {
        return true;
    }
    if faces_raw.iter().any(|&i| i < 0 || (i as usize) >= vc) {
        return true;
    }
    let nx = max_x as i64 - min_x as i64 + 1;
    let ny = max_y as i64 - min_y as i64 + 1;
    let nz = max_z as i64 - min_z as i64 + 1;
    if nx <= 0 || ny <= 0 || nz <= 0 {
        return true;
    }
    match nx.checked_mul(ny).and_then(|n| n.checked_mul(nz)) {
        Some(total) => total > i32::MAX as i64,
        None => true,
    }
}

/// BVH（含惰性构建的 2D 投影加速结构）的跨调用缓存。
///
/// `Bvh::build` 对大网格可达 ~10ms；2D 投影 BVH 首次构建 55k 三角形约 20ms。
/// 两者都只依赖网格内容：工具重复执行、geonodes 每帧用同一网格烘焙时，
/// 每次 voxelize 重建属于纯浪费。按网格内容哈希复用后，重复调用只剩哈希开销
/// （55k 三角形约 0.2ms），且 2D 投影结构只建一次。
///
/// 正确性：缓存命中只跳过“构建”，不改变任何数值（树形状不影响命中集合）。
/// 健壮性：哈希碰撞概率 2^-64，且同时校验顶点/面数量；万一碰撞只会复用错误 BVH
/// → 输出错误，因此保留长度校验作为第二道防线。
struct CachedBvh {
    hash: u64,
    verts_len: usize,
    faces_len: usize,
    bvh: Arc<Bvh>,
}

/// 缓存条数上限。原先 2 条在多网格轮转时每次都会 miss（基准 cache 套件 5 网格
/// 轮转 thrash/warm 达 1.67×）；提高到 8 条覆盖常见多网格场景。
const BVH_CACHE_CAP: usize = 8;
/// 超大网格不进缓存：`Bvh` 热数据（每三角形约 120B）会长期驻留内存，
/// 1M 三角形 ×2 条缓存 ≈ 数百 MB。超过该阈值直接构建、不缓存。
const BVH_CACHE_MAX_TRIS: usize = 200_000;
/// 缓存内三角形总数上限（约等于 2 个最大可缓存网格）：条数提高后仍把最坏
/// 内存约束在原来的量级，避免 8 个 20 万面网格同时常驻。
const BVH_CACHE_MAX_TRIS_TOTAL: usize = 2 * BVH_CACHE_MAX_TRIS;
static BVH_CACHE: OnceLock<Mutex<Vec<CachedBvh>>> = OnceLock::new();

#[inline]
fn mix_hash(h: &mut u64, w: u64) {
    *h ^= w;
    *h = h.wrapping_mul(0x100_0000_01b3);
}

/// 网格内容哈希（FNV-1a 64，按 f64/u32 值混合，避免逐字节循环的开销）。
fn mesh_content_hash(verts: &[f64], faces: &[i32]) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    mix_hash(&mut h, verts.len() as u64);
    mix_hash(&mut h, faces.len() as u64);
    for &v in verts {
        mix_hash(&mut h, v.to_bits());
    }
    let mut it = faces.chunks_exact(2);
    for c in &mut it {
        mix_hash(&mut h, (c[0] as u32 as u64) | ((c[1] as u32 as u64) << 32));
    }
    if let [last] = it.remainder() {
        mix_hash(&mut h, *last as u32 as u64);
    }
    h
}

/// 取自缓存或构建并缓存 BVH。
fn cached_bvh(
    verts_raw: &[f64], faces_raw: &[i32],
    vertices: &[Vertex], face_indices: &[FaceIdx],
) -> Arc<Bvh> {
    let tri_count = faces_raw.len() / 3;
    if tri_count > BVH_CACHE_MAX_TRIS {
        return Arc::new(Bvh::build(vertices, face_indices));
    }
    let hash = mesh_content_hash(verts_raw, faces_raw);
    let cache = BVH_CACHE.get_or_init(|| Mutex::new(Vec::new()));
    if let Ok(mut list) = cache.lock() {
        if let Some(i) = list.iter().position(|e| {
            e.hash == hash && e.verts_len == verts_raw.len() && e.faces_len == faces_raw.len()
        }) {
            let entry = list.remove(i);
            let bvh = entry.bvh.clone();
            list.push(entry); // LRU：命中移到末尾
            return bvh;
        }
    }
    let bvh = Arc::new(Bvh::build(vertices, face_indices));
    if let Ok(mut list) = cache.lock() {
        list.push(CachedBvh {
            hash,
            verts_len: verts_raw.len(),
            faces_len: faces_raw.len(),
            bvh: bvh.clone(),
        });
        // LRU 淘汰：同时满足条数上限与总三角形预算。
        while list.len() > BVH_CACHE_CAP
            || list.iter().map(|e| e.faces_len / 3).sum::<usize>() > BVH_CACHE_MAX_TRIS_TOTAL
        {
            list.remove(0);
        }
    }
    bvh
}

/// 粗筛体素块边长（体素格数）。
///
/// 4³ 在「块级盒测试次数」与「混合块内逐格回退的格数」之间折中：
/// 块越大，块级测试越省，但贴着表面的混合块内要逐格处理的空气/实心格越多。
/// 实测（`OnlySt\lead-duel` 夹具）4³ 在 32³~128³ 场景均优于 2³ 与 8³。
const TILE: usize = 4;

/// 块级粗筛结果中的「混合」标记（仅用于 `tile_class`，不会写进 `classes`）。
const TILE_MIXED: u8 = 2;

/// 盒级三态分类：`Some(class)` 表示可无损判定整盒；`None` 表示盒内可能有三角形，
/// 必须回退到原有的逐点外壳采样。
#[inline]
fn classify_box(
    vertices: &[Vertex],
    face_indices: &[FaceIdx],
    cd: Option<&ConvexData>,
    bvh: Option<&Bvh>,
    min: (f64, f64, f64),
    max: (f64, f64, f64),
) -> Option<u8> {
    if let Some(cd) = cd {
        classify_box_convex(cd, min, max)
            .map(|inside| if inside { CLASS_INTERIOR } else { CLASS_AIR })
    } else if let Some(bvh) = bvh {
        classify_box_bvh(bvh, vertices, face_indices, min, max)
            .map(|inside| if inside { CLASS_INTERIOR } else { CLASS_AIR })
    } else {
        None
    }
}

/// 单格分类：先用 1 次盒级测试尝试无损判定，失败才走原来的 56 点外壳采样。
#[inline]
fn classify_cell(
    vertices: &[Vertex],
    face_indices: &[FaceIdx],
    x: i32, y: i32, z: i32,
    cd: Option<&ConvexData>,
    bvh: Option<&Bvh>,
) -> u8 {
    let (fx, fy, fz) = (x as f64, y as f64, z as f64);
    if let Some(c) = classify_box(
        vertices, face_indices, cd, bvh,
        (fx, fy, fz), (fx + 1.0, fy + 1.0, fz + 1.0),
    ) {
        return c;
    }
    let inside = shell_count(vertices, face_indices, x, y, z, cd, bvh);
    if inside == 56 {
        CLASS_INTERIOR
    } else if inside == 0 {
        CLASS_AIR
    } else {
        CLASS_EDGE
    }
}

/// 分类整个候选区域（两阶段粗筛 + 逐格回退）。
///
/// 阶段 1：按 [`TILE`]³ 体素块做盒级三态判定（并行，只读）；
/// 阶段 2：整块可判定的直接填类，混合块内逐格判定（格级三态 → 56 点采样）。
///
/// 输出与「对每格无条件调用 `shell_count`」的旧实现一致：
/// 粗筛只覆盖能**证明**整盒内外一致的盒子。
fn classify_region(
    vertices: &[Vertex],
    face_indices: &[FaceIdx],
    gi: GridIndex,
    nx: usize, ny: usize, nz: usize,
    cd: Option<&ConvexData>,
    bvh: Option<&Bvh>,
) -> Vec<u8> {
    let tx = nx.div_ceil(TILE);
    let ty = ny.div_ceil(TILE);
    let tz = nz.div_ceil(TILE);

    let tile_class: Vec<u8> = (0..tx * ty * tz)
        .into_par_iter()
        .map(|ti| {
            let iz = ti % tz;
            let iy = (ti / tz) % ty;
            let ix = ti / (tz * ty);
            let ix0 = ix * TILE;
            let iy0 = iy * TILE;
            let iz0 = iz * TILE;
            let ix1 = (ix0 + TILE).min(nx);
            let iy1 = (iy0 + TILE).min(ny);
            let iz1 = (iz0 + TILE).min(nz);
            let min = (
                gi.min_x as f64 + ix0 as f64,
                gi.min_y as f64 + iy0 as f64,
                gi.min_z as f64 + iz0 as f64,
            );
            let max = (
                gi.min_x as f64 + ix1 as f64,
                gi.min_y as f64 + iy1 as f64,
                gi.min_z as f64 + iz1 as f64,
            );
            classify_box(vertices, face_indices, cd, bvh, min, max).unwrap_or(TILE_MIXED)
        })
        .collect();

    (0..nx * ny * nz)
        .into_par_iter()
        .map(|i| {
            let (x, y, z) = gi.decode(i);
            let ix = (x - gi.min_x) as usize;
            let iy = (y - gi.min_y) as usize;
            let iz = (z - gi.min_z) as usize;
            let ti = (ix / TILE) * ty * tz + (iy / TILE) * tz + (iz / TILE);
            match tile_class[ti] {
                CLASS_AIR => CLASS_AIR,
                CLASS_INTERIOR => CLASS_INTERIOR,
                _ => classify_cell(vertices, face_indices, x, y, z, cd, bvh),
            }
        })
        .collect()
}

/// 统计各类格数（并行分块累加，和与顺序无关）。
///
/// 取代原先「分类时逐格 `AtomicI32::fetch_add`」：大区域下那是 2M 次同缓存行原子加，
/// 会成为串行瓶颈；分块局部计数再归约没有共享写。
fn count_classes(classes: &[u8]) -> (i32, i32, i32) {
    let (interior, edge, air) = classes
        .par_chunks(16 * 1024)
        .map(|chunk| {
            let mut interior = 0i64;
            let mut edge = 0i64;
            let mut air = 0i64;
            for &c in chunk {
                match c {
                    CLASS_INTERIOR => interior += 1,
                    CLASS_EDGE => edge += 1,
                    _ => air += 1,
                }
            }
            (interior, edge, air)
        })
        .reduce(|| (0, 0, 0), |a, b| (a.0 + b.0, a.1 + b.1, a.2 + b.2));
    (interior as i32, edge as i32, air as i32)
}

/// 把 JNI 传入的扁平数组解包为几何结构体。
///
/// 顶点步长 3（x,y,z），面索引步长 3（三角形三个顶点下标）——
/// 该布局与 Java 侧 `VoxelizationHelper.flattenPoints`/`flattenFaces` 对应。
pub(crate) fn unpack_mesh(verts: &[f64], face_indices_raw: &[i32]) -> (Vec<Vertex>, Vec<FaceIdx>) {
    let vc = verts.len() / 3;
    let mut vertices = Vec::with_capacity(vc);
    for v in 0..vc {
    vertices.push(Vertex { x: verts[v * 3], y: verts[v * 3 + 1], z: verts[v * 3 + 2] });
    }
    let fc = face_indices_raw.len() / 3;
    let mut face_indices = Vec::with_capacity(fc);
    for f in 0..fc {
    face_indices.push(FaceIdx {
    v0: face_indices_raw[f * 3] as usize,
    v1: face_indices_raw[f * 3 + 1] as usize,
    v2: face_indices_raw[f * 3 + 2] as usize,
    });
    }
    (vertices, face_indices)
}

/// 打包 12 项统计头（布局须与 `variant_core::HEADER_SIZE` 及 Java 侧
/// `VoxelizationHelper.Header` 的具名访问器严格一致）。
#[allow(clippy::too_many_arguments)]
fn pack_header(
    blocks_len: usize,
    thread_count: i32, core_count: i32, preclass_ms: i32, match_ms: i32,
    candidate_count: i32, interior_count: i32, edge_count: i32, air_count: i32,
    hit_count: i32, cand: [i32; 3],
) -> Vec<i32> {
    let mut result = Vec::with_capacity(variant_core::HEADER_SIZE + blocks_len);
    result.push(thread_count);
    result.push(core_count);
    result.push(preclass_ms);
    result.push(match_ms);
    result.push(candidate_count);
    result.push(interior_count);
    result.push(edge_count);
    result.push(air_count);
    result.push(hit_count);
    result.push(cand[0]);
    result.push(cand[1]);
    result.push(cand[2]);
    result
}

/// 深轮（r32/r64）升级策略。
///
/// 背景：r16 平票时升级 r32 重打分，仍平票再升级 r64。r64 单格代价 80~240ms，
/// 在曲面场景可占一次体素化 40~78% 时间，但审计显示它只改变约 0.005% 的方块。
/// 由此提供四档由用户选择的策略（配置项 `voxelR64Mode`）：
#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum DeepRoundMode {
    /// A（值 0）：完整升级 r16→r32→r64，最高保真（旧行为）。
    Full,
    /// B（值 1，默认）：仅当 r32 平票集合**跨变体族**时才升级 r64；
    /// 同族平票（如楼梯朝向）就地取最高分 —— 视觉族不变，约省 40% 时间。
    CrossFamily,
    /// C（值 3）：正常跑 r16→r32，但**永不升级 r64**；r32 平票取最高分。
    /// 约省 60% 时间；粗模/自交网格上可能出现跨族变体差异（审计 0.005%）。
    NoR64,
    /// D（值 2）：关闭 r32/r64，r16 平票就地取最高分 —— 最快，但变体细节会变。
    Off,
}

impl DeepRoundMode {
    /// 由 FFM/配置传来的整数构造。未知值回退到默认 B（向后兼容旧 dll/调用方）。
    pub(crate) fn from_i32(v: i32) -> Self {
        match v {
            0 => Self::Full,
            2 => Self::Off,
            3 => Self::NoR64,
            _ => Self::CrossFamily,
        }
    }
}

pub fn voxelize(
    verts: &[f64], face_indices_raw: &[i32],
    min_x: i32, min_y: i32, min_z: i32,
    max_x: i32, max_y: i32, max_z: i32,
    convex: bool,
    // 实体分类模式：true = 并集语义（AABB 光栅化 + 泛洪 + 有符号 winding），
    // false = 旧射线奇偶语义。低面数凸包快路径忽略该参数（单个凸体无重叠问题）；
    // 超过 CONVEX_FAST_MAX_FACES 面的凸网格回退通用分类器，该参数随之生效。
    solid: bool,
    // 深轮策略：0 = A 完整 / 1 = B 跨族才升级（默认）/ 2 = D 关闭深轮。
    r64_mode: i32,
    // GPU 深轮采样器（None = 纯 CPU）。失败时自动回退 CPU，不改变输出语义。
    gpu: Option<&dyn crate::gpu::GpuDeepSampler>,
    // 变体类别位掩码,见 `variant_core::VARIANT_*`。
    variant_mask: i32,
    voxel_eps: f32,
    collect_stats: bool,
) -> Vec<i32> {
    if invalid_input(verts, face_indices_raw, min_x, min_y, min_z, max_x, max_y, max_z, voxel_eps) {
        return Vec::new();
    }
    let (vertices, face_indices) = unpack_mesh(verts, face_indices_raw);

    let convex_fast = convex && face_indices.len() <= CONVEX_FAST_MAX_FACES;
    let convex_data = if convex_fast { Some(build_convex_data(&vertices, &face_indices)) } else { None };
    let norms = if convex_fast { Vec::new() } else { build_face_norms(&vertices, &face_indices) };

    let nx = (max_x - min_x + 1) as usize;
    let ny = (max_y - min_y + 1) as usize;
    let nz = (max_z - min_z + 1) as usize;
    let total = nx * ny * nz;

    // 溢出防护：candidate_count / 各计数器均为 i32，超过 i32::MAX 会静默回绕，
    // 使统计头出现负数、Java 侧显示错乱。返回空 Vec（长度 < HEADER_SIZE），
    // 由 Java 的 consumeHeader 识别为 Status::NATIVE_FAILED 并明确报出。
    if total > i32::MAX as usize {
        return Vec::new();
    }

    let gi = GridIndex::new(min_x, min_y, min_z, ny, nz);

    let candidate_count = total as i32;
    let thread_count = rayon::current_num_threads() as i32;
    let core_count = std::thread::available_parallelism().map(|n| n.get() as i32).unwrap_or(-1);

    let deep_mode = DeepRoundMode::from_i32(r64_mode);
    let precomputed_totals = variant_core::precompute_totals();
    let active_allow = variant_core::active_variants_mask(variant_mask, true);
    let active_deny = variant_core::active_variants_mask(variant_mask, false);

    let bvh_holder: Option<Arc<Bvh>> = if convex_fast {
        None
    } else {
        Some(cached_bvh(verts, face_indices_raw, &vertices, &face_indices))
    };
    let bvh_ref: Option<&Bvh> = bvh_holder.as_deref();
    let cd_ref: Option<&ConvexData> = convex_data.as_ref();

    let cand_atomics = collect_stats.then(|| [AtomicI32::new(0), AtomicI32::new(0), AtomicI32::new(0)]);
    let cand_ref: Option<&[AtomicI32; 3]> = cand_atomics.as_ref();

    let t0 = Instant::now();
    let classes = if solid && !convex_fast {
        // 并集语义：光栅化 + 泛洪 + 有符号 winding（重叠/自交/hollow 正确）
        classify_solid(bvh_ref.expect("非凸路径必然构建了 BVH"), gi, nx, ny, nz)
    } else {
        // 旧路径：56 点外壳采样 + 射线奇偶（兼容旧行为；凸包走半空间判据）
        classify_region(&vertices, &face_indices, gi, nx, ny, nz, cd_ref, bvh_ref)
    };
    let (mut interior_count, mut edge_count, mut air_count) = count_classes(&classes);
    let preclass_ms = t0.elapsed().as_millis() as i32;

    let t1 = Instant::now();
    let near_edge = build_near_edge(&classes, gi, max_x, max_y, max_z, interior_count);

    // ---- 薄区域实验（临时）----
    // 只验证分区：薄三角形覆盖的格子直接输出哨兵，不参与变体打分。
    // 生产版会在这里改走独立的薄族候选集（见 `_thin-voxel/DESIGN.md` §3）。
    let thin_owned: Option<Vec<u8>> = if (variant_mask & THIN_DEBUG_BIT) != 0 {
        // 凸包路径没有共享 BVH：给分区临时建一个（开关关闭时零开销）。
        let local_bvh = if bvh_ref.is_none() {
            Some(Bvh::build(&vertices, &face_indices))
        } else {
            None
        };
        bvh_ref
            .or(local_bvh.as_ref())
            .map(|b| build_thin_cells(b, gi, nx, ny, nz))
    } else {
        None
    };
    let thin_cells: Option<&[u8]> = thin_owned.as_deref();
    // thin 调试哨兵格会覆盖原分类（见下方 filter_map）：原类别计数若保持不变，
    // 会出现 `hit > interior + edge` 的头部不自洽（wall / single_triangle）。
    // 把 thin 格统一计为 edge，并从原类别扣回，保持
    // `candidate = interior + edge + air` 且 `hit <= interior + edge`。
    if let Some(tc) = thin_cells {
        let (mut thin_i, mut thin_a) = (0i32, 0i32);
        for (&t, &c) in tc.iter().zip(classes.iter()) {
            if t == 0 { continue; }
            match c {
                CLASS_INTERIOR => thin_i += 1,
                CLASS_EDGE => {}
                _ => thin_a += 1,
            }
        }
        interior_count -= thin_i;
        // 原本就是 EDGE 的 thin 格仍在 edge 内；只把原 INTERIOR/AIR 的 thin 格补进来。
        edge_count += thin_i + thin_a;
        air_count -= thin_a;
    }

    let mut blocks: Vec<i32> = (0..total).into_par_iter()
        .zip(classes.par_iter())
        .filter_map(|(i, &class)| {
            let (x, y, z) = gi.decode(i);
            // 薄区域：不看原分类（1/16 薄片可能被判成 AIR），一律输出哨兵。
            if let Some(tc) = thin_cells {
                if tc[i] != 0 {
                    return Some([x, y, z, TYPE_FULL, FILL_THIN_DEBUG]);
                }
            }
            match class {
                CLASS_INTERIOR => {
                    let fill = if near_edge.as_ref().map_or(false, |b| {
                        b[gi.encode(x, y, z)] == 1
                    }) { -2 } else { -1 };
                    Some([x, y, z, TYPE_FULL, fill])
                },
                CLASS_EDGE => pick_variant(&vertices, &face_indices, &norms, x, y, z, cd_ref, bvh_ref, &precomputed_totals, voxel_eps, &active_allow, &active_deny, cand_ref, solid, deep_mode, gpu)
                    .map(|(ty, fill)| [x, y, z, ty, fill]),
                _ => None,
            }
        })
        .flat_map_iter(|arr| arr.into_iter())
        .collect();
    let match_ms = t1.elapsed().as_millis() as i32;

    let hit_count = (blocks.len() / 5) as i32;

    let cand = [
        cand_atomics.as_ref().map_or(0, |a| a[0].load(Ordering::Relaxed)),
        cand_atomics.as_ref().map_or(0, |a| a[1].load(Ordering::Relaxed)),
        cand_atomics.as_ref().map_or(0, |a| a[2].load(Ordering::Relaxed)),
    ];
    let mut result = pack_header(blocks.len(),
        thread_count, core_count, preclass_ms, match_ms,
        candidate_count, interior_count, edge_count, air_count, hit_count, cand);
    result.append(&mut blocks);
    result
}

#[cfg(test)]
mod cull_tests {
    use super::*;

    /// 旧实现：对每格无条件做外壳采样 —— 作为粗筛的黄金参照。
    fn reference_classify(
        vertices: &[Vertex],
        face_indices: &[FaceIdx],
        gi: GridIndex,
        nx: usize, ny: usize, nz: usize,
        cd: Option<&ConvexData>,
        bvh: Option<&Bvh>,
    ) -> Vec<u8> {
        (0..nx * ny * nz)
            .map(|i| {
                let (x, y, z) = gi.decode(i);
                let inside = shell_count(vertices, face_indices, x, y, z, cd, bvh);
                if inside == 56 {
                    CLASS_INTERIOR
                } else if inside == 0 {
                    CLASS_AIR
                } else {
                    CLASS_EDGE
                }
            })
            .collect()
    }

    fn box_mesh(x0: f64, y0: f64, z0: f64, x1: f64, y1: f64, z1: f64) -> (Vec<Vertex>, Vec<FaceIdx>) {
        let v = vec![
            Vertex { x: x0, y: y0, z: z0 },
            Vertex { x: x1, y: y0, z: z0 },
            Vertex { x: x1, y: y0, z: z1 },
            Vertex { x: x0, y: y0, z: z1 },
            Vertex { x: x0, y: y1, z: z0 },
            Vertex { x: x1, y: y1, z: z0 },
            Vertex { x: x1, y: y1, z: z1 },
            Vertex { x: x0, y: y1, z: z1 },
        ];
        let idx = [
            (0, 1, 2), (0, 2, 3), (4, 6, 5), (4, 7, 6),
            (0, 5, 1), (0, 4, 5), (3, 6, 7), (3, 2, 6),
            (0, 7, 4), (0, 3, 7), (1, 6, 2), (1, 5, 6),
        ];
        let f = idx.iter().map(|&(a, b, c)| FaceIdx { v0: a, v1: b, v2: c }).collect();
        (v, f)
    }

    fn uv_sphere(cx: f64, cy: f64, cz: f64, r: f64, seg: usize, ring: usize) -> (Vec<Vertex>, Vec<FaceIdx>) {
        let mut verts = Vec::new();
        for i in 0..=ring {
            let theta = std::f64::consts::PI * i as f64 / ring as f64;
            let (st, ct) = theta.sin_cos();
            for j in 0..seg {
                let phi = 2.0 * std::f64::consts::PI * j as f64 / seg as f64;
                let (sp, cp) = phi.sin_cos();
                verts.push(Vertex { x: cx + r * st * cp, y: cy + r * ct, z: cz + r * st * sp });
            }
        }
        let idx = |i: usize, j: usize| -> usize { i * seg + (j % seg) };
        let mut faces = Vec::new();
        for i in 0..ring {
            for j in 0..seg {
                let a = idx(i, j);
                let b = idx(i + 1, j);
                let c = idx(i + 1, j + 1);
                let d = idx(i, j + 1);
                faces.push(FaceIdx { v0: a, v1: c, v2: b });
                faces.push(FaceIdx { v0: a, v1: d, v2: c });
            }
        }
        (verts, faces)
    }

    /// 随机三角形汤（开放、非闭合），用于覆盖「无三角形盒」与混合盒的边界。
    fn soup(seed: u64, tris: usize) -> (Vec<Vertex>, Vec<FaceIdx>) {
        let mut s = seed;
        let mut next = || {
            s = s.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            ((s >> 11) as f64) / ((1u64 << 53) as f64)
        };
        let mut verts = Vec::new();
        let mut faces = Vec::new();
        for i in 0..tris {
            for _ in 0..3 {
                verts.push(Vertex { x: next() * 6.0 - 1.0, y: next() * 6.0 - 1.0, z: next() * 6.0 - 1.0 });
            }
            faces.push(FaceIdx { v0: i * 3, v1: i * 3 + 1, v2: i * 3 + 2 });
        }
        (verts, faces)
    }

    /// 计算参照分类与粗筛分类的差异（坐标, 粗筛, 参照）。
    fn diff_classes(
        vertices: &[Vertex],
        faces: &[FaceIdx],
        bounds: (i32, i32, i32, i32, i32, i32),
        convex: bool,
    ) -> Vec<((i32, i32, i32), u8, u8)> {
        let (min_x, min_y, min_z, max_x, max_y, max_z) = bounds;
        let nx = (max_x - min_x + 1) as usize;
        let ny = (max_y - min_y + 1) as usize;
        let nz = (max_z - min_z + 1) as usize;
        let gi = GridIndex::new(min_x, min_y, min_z, ny, nz);
        let cd = convex.then(|| build_convex_data(vertices, faces));
        let bvh = (!convex).then(|| Bvh::build(vertices, faces));
        let cd_ref = cd.as_ref();
        let bvh_ref = bvh.as_ref();

        let want = reference_classify(vertices, faces, gi, nx, ny, nz, cd_ref, bvh_ref);
        let got = classify_region(vertices, faces, gi, nx, ny, nz, cd_ref, bvh_ref);
        assert_eq!(want.len(), got.len());
        // 计数与分类逐格等价性同义（classes 逐格相同 ⇒ 计数相同），
        // 因此不在本 helper 里断言计数 —— 轴对齐退化用例允许 EDGE→INTERIOR 差异。
        let mut diffs = Vec::new();
        for (i, (w, g)) in want.iter().zip(got.iter()).enumerate() {
            if w != g {
                diffs.push((gi.decode(i), *g, *w));
            }
        }
        diffs
    }

    /// 沿 +X 的圆柱面（模拟 LineTool 的扫掠管；坐标含 sin/cos，非轴对齐退化网格）。
    fn cylinder_x(cx: f64, cy: f64, cz: f64, r: f64, len: f64, sides: usize, segs: usize) -> (Vec<Vertex>, Vec<FaceIdx>) {
        let mut verts = Vec::new();
        for s in 0..=segs {
            let x = cx + len * (s as f64 / segs as f64);
            for j in 0..sides {
                let a = 2.0 * std::f64::consts::PI * (j as f64) / (sides as f64);
                let (sa, ca) = a.sin_cos();
                verts.push(Vertex { x, y: cy + r * ca, z: cz + r * sa });
            }
        }
        let idx = |s: usize, j: usize| -> usize { s * sides + (j % sides) };
        let mut faces = Vec::new();
        for s in 0..segs {
            for j in 0..sides {
                let a = idx(s, j);
                let b = idx(s + 1, j);
                let c = idx(s + 1, j + 1);
                let d = idx(s, j + 1);
                faces.push(FaceIdx { v0: a, v1: c, v2: b });
                faces.push(FaceIdx { v0: a, v1: d, v2: c });
            }
        }
        // 两端封盖（三角扇）
        let cap0 = verts.len();
        verts.push(Vertex { x: cx, y: cy, z: cz });
        let cap1 = verts.len();
        verts.push(Vertex { x: cx + len, y: cy, z: cz });
        for j in 0..sides {
            let a = idx(0, j);
            let b = idx(0, j + 1);
            faces.push(FaceIdx { v0: cap0, v1: a, v2: b });
            let a = idx(segs, j);
            let b = idx(segs, j + 1);
            faces.push(FaceIdx { v0: cap1, v1: b, v2: a });
        }
        (verts, faces)
    }

    /// 任意旋转的长方体（模拟用户旋转后的模型；绕三轴各转一个非特殊角）。
    fn rotated_box(sx: f64, sy: f64, sz: f64, ax: f64, ay: f64, az: f64) -> (Vec<Vertex>, Vec<FaceIdx>) {
        let (mut v, f) = box_mesh(-sx * 0.5, -sy * 0.5, -sz * 0.5, sx * 0.5, sy * 0.5, sz * 0.5);
        let (sx_, cx_) = ax.sin_cos();
        let (sy_, cy_) = ay.sin_cos();
        let (sz_, cz_) = az.sin_cos();
        for p in v.iter_mut() {
            // 依次绕 X / Y / Z 旋转
            let (y1, z1) = (p.y * cx_ - p.z * sx_, p.y * sx_ + p.z * cx_);
            p.y = y1; p.z = z1;
            let (x2, z2) = (p.x * cy_ + p.z * sy_, -p.x * sy_ + p.z * cy_);
            p.x = x2; p.z = z2;
            let (x3, y3) = (p.x * cz_ - p.y * sz_, p.x * sz_ + p.y * cz_);
            p.x = x3; p.y = y3;
            p.x += 16.0; p.y += 16.0; p.z += 16.0;
        }
        (v, f)
    }

    /// 非退化网格上：粗筛与「逐格外壳采样」**逐格完全一致**。
    ///
    /// 覆盖：曲面（球）、非凸多枝（两盒）、开放随机三角形汤、空网格、padding 包围盒，
    /// 以及 LineTool 类扫掠管（圆柱）与任意旋转实体（用户旋转模型）。
    /// 这些输入都不存在「三条轴射线同时命中公共边」的退化，因此等价是严格的。
    #[test]
    fn cull_matches_bruteforce_on_non_degenerate_meshes() {
        let (v, f) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
        assert!(diff_classes(&v, &f, (-4, -4, -4, 36, 36, 36), false).is_empty(), "球体");

        let (mut v, mut f) = box_mesh(0.0, 0.0, 0.0, 2.0, 2.0, 2.0);
        let (v2, f2) = box_mesh(4.0, 0.0, 0.0, 6.0, 2.0, 2.0);
        let base = v.len();
        v.extend(v2);
        f.extend(f2.iter().map(|x| FaceIdx { v0: x.v0 + base, v1: x.v1 + base, v2: x.v2 + base }));
        assert!(diff_classes(&v, &f, (-1, -1, -1, 7, 3, 3), false).is_empty(), "非凸多枝");

        // LineTool 类扫掠管（非对称端盖，端点圆心在轴线上）
        let (v, f) = cylinder_x(16.0, 16.0, 16.0, 6.0, 12.0, 7, 5);
        assert!(diff_classes(&v, &f, (2, 2, 2, 30, 30, 30), false).is_empty(), "圆柱管");

        // 任意旋转的长方体（避开 90° 倍数即可远离轴对齐退化）
        for (i, (ax, ay, az)) in [(0.31, 0.47, 0.61), (0.12, 0.83, 0.27), (1.03, 0.21, 0.77)]
            .iter()
            .enumerate()
        {
            let (v, f) = rotated_box(9.0, 5.0, 7.0, *ax, *ay, *az);
            assert!(
                diff_classes(&v, &f, (-4, -4, -4, 36, 36, 36), false).is_empty(),
                "旋转长方体 #{i}"
            );
        }

        for seed in [7u64, 42, 1337] {
            let (v, f) = soup(seed, 40);
            assert!(diff_classes(&v, &f, (-2, -2, -2, 6, 6, 6), false).is_empty(), "三角形汤 seed={seed}");
        }

        let v: Vec<Vertex> = Vec::new();
        let f: Vec<FaceIdx> = Vec::new();
        assert!(diff_classes(&v, &f, (0, 0, 0, 8, 8, 8), false).is_empty(), "空网格");
    }

    /// 凸包路径：粗筛与参照**逐格完全一致**（含 cube/sphere/空凸包）。
    ///
    /// 凸包判据只有半空间线性比较，没有射线退化，因此等价是严格的。
    #[test]
    fn cull_matches_bruteforce_on_convex_path() {
        let (v, f) = box_mesh(0.0, 0.0, 0.0, 4.0, 4.0, 4.0);
        assert!(diff_classes(&v, &f, (-3, -3, -3, 7, 7, 7), true).is_empty(), "cube_convex");
        assert!(diff_classes(&v, &f, (0, 0, 0, 4, 4, 4), true).is_empty(), "cube_convex_tight");

        let (v, f) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
        assert!(diff_classes(&v, &f, (-4, -4, -4, 36, 36, 36), true).is_empty(), "sphere_convex");

        // 空凸包：既有实现把整区判为 INTERIOR，粗筛必须保持
        let v: Vec<Vertex> = Vec::new();
        let f: Vec<FaceIdx> = Vec::new();
        assert!(diff_classes(&v, &f, (0, 0, 0, 8, 8, 8), true).is_empty(), "empty_convex");
    }

    /// 轴对齐实体的**已知唯一差异**：主对角内部格 EDGE→INTERIOR。
    ///
    /// 这些格子被旧实现的三射线退化误判为 EDGE；粗筛给出数学正确的 INTERIOR。
    /// 本测试锁定「差异只发生在 EDGE→INTERIOR 方向、且数量受包围盒边长约束」，
    /// 防止将来粗筛误伤其它分类。
    #[test]
    fn cull_only_upgrades_axis_aligned_diagonal_cells() {
        for (label, bounds, diag_len) in [
            ("cube_tight", (0, 0, 0, 4, 4, 4), 4i32),
            ("cube_padded", (-3, -3, -3, 7, 7, 7), 4i32),
            ("frac_box", (-1, -1, -1, 5, 5, 5), 4i32),
        ] {
            let (v, f) = if label == "frac_box" {
                box_mesh(0.3, 0.3, 0.3, 3.7, 3.7, 3.7)
            } else {
                box_mesh(0.0, 0.0, 0.0, 4.0, 4.0, 4.0)
            };
            let diffs = diff_classes(&v, &f, bounds, false);
            for (pos, got, want) in &diffs {
                assert_eq!(
                    (*want, *got),
                    (CLASS_EDGE, CLASS_INTERIOR),
                    "{label}: 出现非预期差异 {pos:?} 参照={want} 粗筛={got}"
                );
            }
            assert!(
                diffs.len() as i32 <= diag_len,
                "{label}: 差异格数 {} 超过对角线上限 {diag_len}，粗筛可能误伤其它格",
                diffs.len()
            );
        }
    }
}
