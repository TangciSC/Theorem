//! 几何基元与内点测试：顶点/面/法线/凸包平面数据/AABB/BVH，
//! 以及射线-三角形求交、凸包快速内点判定、BVH 加速内点判定。
//!
//! **绕序契约（重要）**：`build_convex_data` / `test_inside_convex_fast` 要求
//! 面法线**朝外** —— 内点判据为 `n·p + d0 <= eps` 对所有面成立，
//! 其中 `n = (v1-v0) × (v2-v0)`。绕序传反会使凸包路径判定所有点在外，
//! **静默产出 0 个方块且无任何报错**。生产路径由 QuickHull3D 保证绕序一致。
//! （BVH 路径用射线奇偶计数，与绕序无关。）

use std::sync::OnceLock;

pub struct Vertex {
    pub x: f64,
    pub y: f64,
    pub z: f64,
}

pub struct FaceIdx {
    pub v0: usize,
    pub v1: usize,
    pub v2: usize,
}

pub(crate) struct FaceNorm {
    v0_idx: usize,
    nx: f64,
    ny: f64,
    nz: f64,
    len: f64,
    penalty: f32,
}

const COS_45: f64 = 0.7071067811865476;

pub(crate) struct ConvexData {
    nx: Vec<f64>,
    ny: Vec<f64>,
    nz: Vec<f64>,
    d0: Vec<f64>,
    inv_len: Vec<f64>,
    penalty: Vec<f32>,
}

#[derive(Clone, Copy)]
pub(crate) struct Aabb {
    pub(crate) min_x: f64, pub(crate) min_y: f64, pub(crate) min_z: f64,
    pub(crate) max_x: f64, pub(crate) max_y: f64, pub(crate) max_z: f64,
}

impl Aabb {
    /// 闭区间 AABB 相交测试（含接触）。
    #[inline]
    fn overlaps(&self, o: &Aabb) -> bool {
        self.min_x <= o.max_x && self.max_x >= o.min_x
            && self.min_y <= o.max_y && self.max_y >= o.min_y
            && self.min_z <= o.max_z && self.max_z >= o.min_z
    }
}

/// 扁平化 BVH 节点。
///
/// - 叶节点：`count != u32::MAX`，`first` 为 `leaf_faces` 数组起址，`count` 为面数；
/// - 内部节点：`count == u32::MAX`，`first` 为左子下标，`right` 为右子下标。
///
/// 相比 `Box<BvhNode>` 递归树：连续内存、无指针追逐、遍历用显式栈；
/// **只影响访问顺序，不改变任何命中计数**，因此输出逐位不变。
#[derive(Clone, Copy)]
struct BvhNode {
    bounds: Aabb,
    first: u32,
    count: u32,
    right: u32,
}

const BVH_INTERNAL: u32 = u32::MAX;
/// 叶节点面数上限。
///
/// 实测（32 线程 release）：比"小叶 4"减少 20~40% 节点访问，
/// 配合叶内逐三角形 AABB 预筛后，多余三角形只花几次比较就能剔除。
/// 小网格用小叶（树更深但空间剪枝更准），大网格用大叶（减少节点访问）。
const LEAF_FACES_SMALL: usize = 16;
const LEAF_FACES_LARGE: usize = 32;
const LEAF_LARGE_THRESHOLD: usize = 2048;
/// 显式遍历栈上限：中值分裂深度 ≤ log2(面数)+1，二叉堆栈每层最多压 1 项。
const BVH_STACK: usize = 64;

/// 热路径上的三角形数据：AABB（叶级预筛）+ 顶点 v0 + 两条边向量 + 绕序符号。
///
/// 按**叶遍历顺序**连续存储，射线遍历时顺序扫描，
/// 避免按原始面下标随机访问带来的 cache miss 与 `face_indices -> vertices` 双重间接。
///
/// `orient[k]` = `sign((v1-v0)×(v2-v0))` 的第 k 轴符号（-1/0/+1），
/// 供「有符号 winding」判定内外：射线 +X 方向命中时，`orient[0]` 即该交点对 winding
/// 的贡献符号。零面积三角形的符号可能为 0，但那种三角形过不了射线求交的 `det` 判据。
#[derive(Clone, Copy)]
pub(crate) struct FaceData {
    pub(crate) bounds: Aabb,
    pub(crate) v0: [f64; 3],
    pub(crate) e1: [f64; 3],
    pub(crate) e2: [f64; 3],
    pub(crate) orient: [i8; 3],
}

pub struct Bvh {
    nodes: Vec<BvhNode>,
    /// 按叶遍历顺序连续存储的三角形热数据（叶内顺序扫描）。
    leaf_faces: Vec<FaceData>,
    /// 轴对齐射线用的二维投影 BVH（首次扫掠时惰性构建；见 `proj2d` 模块）。
    /// 树形状不影响任何射线命中集合，故不改变输出。
    proj2: OnceLock<crate::proj2d::Proj2>,
}

/// 三角形两邻边的叉积（未归一化面法线），`n = (v1-v0) × (v2-v0)`。
///
/// `build_face_norms` 与 `build_convex_data` 共用此式，此前各写一份。
///
/// **注意**：两个调用方由此计算 `ny_ratio` 的表达式**并不相同** ——
/// 前者用 `(ny / len).abs()`，后者用 `(ny * inv_len).abs()`。
/// 浮点上 `a/b` 与 `a*(1/b)` 末位可能不同，会经 penalty 影响变体选择，
/// 故**不得**把 ny_ratio 的计算也一并合并（黄金值会变）。
#[inline]
fn face_cross(v0: &Vertex, v1: &Vertex, v2: &Vertex) -> (f64, f64, f64) {
    let e1x = v1.x - v0.x;
    let e1y = v1.y - v0.y;
    let e1z = v1.z - v0.z;
    let e2x = v2.x - v0.x;
    let e2y = v2.y - v0.y;
    let e2z = v2.z - v0.z;
    (
        e1y * e2z - e1z * e2y,
        e1z * e2x - e1x * e2z,
        e1x * e2y - e1y * e2x,
    )
}

/// 由 |ny|/|n| 比值推出 slab 惩罚系数（法线越接近水平，惩罚越大）。
/// 两个构建函数共用此映射。
#[inline]
fn penalty_from_ny_ratio(ny_ratio: f64) -> f32 {
    if ny_ratio >= COS_45 {
        1.0
    } else {
        (1.0 + (COS_45 - ny_ratio) / COS_45) as f32
    }
}

pub(crate) fn build_face_norms(vertices: &[Vertex], face_indices: &[FaceIdx]) -> Vec<FaceNorm> {
    face_indices
        .iter()
        .map(|f| {
            let v0 = &vertices[f.v0];
            let v1 = &vertices[f.v1];
            let v2 = &vertices[f.v2];
            let (nx, ny, nz) = face_cross(v0, v1, v2);
            let len = (nx * nx + ny * ny + nz * nz).sqrt();
            // 保留原式 `ny / len`（勿改为 ny * (1/len)，见 face_cross 文档）
            let ny_ratio = if len > 0.0 { (ny / len).abs() } else { 0.0 };
            let penalty = penalty_from_ny_ratio(ny_ratio);
            FaceNorm { v0_idx: f.v0, nx, ny, nz, len, penalty }
        })
        .collect()
}

pub(crate) fn build_convex_data(vertices: &[Vertex], face_indices: &[FaceIdx]) -> ConvexData {
    let n = face_indices.len();
    let mut nx = Vec::with_capacity(n);
    let mut ny = Vec::with_capacity(n);
    let mut nz = Vec::with_capacity(n);
    let mut d0 = Vec::with_capacity(n);
    let mut inv_len = Vec::with_capacity(n);
    let mut penalty = Vec::with_capacity(n);

    for f in face_indices {
        let v0 = &vertices[f.v0];
        let v1 = &vertices[f.v1];
        let v2 = &vertices[f.v2];
        let (nx_v, ny_v, nz_v) = face_cross(v0, v1, v2);
        let len_sq = nx_v * nx_v + ny_v * ny_v + nz_v * nz_v;
        let len = len_sq.sqrt();
        let inv_l = if len > 0.0 { 1.0 / len } else { 1.0 };
        let d0_v = -(nx_v * v0.x + ny_v * v0.y + nz_v * v0.z);
        // 保留原式 `ny_v * inv_l`（勿改为 ny_v / len，见 face_cross 文档）
        let ny_ratio = if len > 0.0 { (ny_v * inv_l).abs() } else { 0.0 };
        let pen = penalty_from_ny_ratio(ny_ratio);

        nx.push(nx_v);
        ny.push(ny_v);
        nz.push(nz_v);
        d0.push(d0_v);
        inv_len.push(inv_l);
        penalty.push(pen);
    }

    ConvexData { nx, ny, nz, d0, inv_len, penalty }
}

pub(crate) fn find_slab_penalty_fast(cd: &ConvexData, cx: f64, cy: f64, cz: f64) -> f32 {
    let mut min_dist = f64::MAX;
    let mut best_penalty: f32 = 1.0;
    for i in 0..cd.nx.len() {
        let dist = (cd.nx[i] * cx + cd.ny[i] * cy + cd.nz[i] * cz + cd.d0[i]).abs() * cd.inv_len[i];
        if dist < min_dist {
            min_dist = dist;
            best_penalty = cd.penalty[i];
        }
    }
    best_penalty
}

pub(crate) fn find_slab_penalty(vertices: &[Vertex], norms: &[FaceNorm], cx: f64, cy: f64, cz: f64) -> f32 {
    let mut min_dist = f64::MAX;
    let mut best_penalty: f32 = 1.0;
    for n in norms {
        let v0 = &vertices[n.v0_idx];
        let dx = cx - v0.x; let dy = cy - v0.y; let dz = cz - v0.z;
        let dist = if n.len > 0.0 {
            (dx * n.nx + dy * n.ny + dz * n.nz).abs() / n.len
        } else {
            0.0
        };
        if dist < min_dist { min_dist = dist; best_penalty = n.penalty; }
    }
    best_penalty
}

pub(crate) fn test_inside_convex_fast(cd: &ConvexData, px: f64, py: f64, pz: f64) -> bool {
    let eps = 1e-8;
    for i in 0..cd.nx.len() {
        if cd.nx[i] * px + cd.ny[i] * py + cd.nz[i] * pz + cd.d0[i] > eps {
            return false;
        }
    }
    true
}

/// 8 个盒角是否全部在半空间内（等价于对 8 点逐个 `test_inside_convex_fast`
/// 再取合取）。按面外循环 + 预计算 `n*x/n*y/n*z` 省乘法；每个角点的
/// `((ax+ay)+az)+d0` 与原点式逐位同序，故判定逐位不变。
pub(crate) fn convex_corners_all_inside(
    cd: &ConvexData,
    xs: [f64; 2],
    ys: [f64; 2],
    zs: [f64; 2],
) -> bool {
    const EPS: f64 = 1e-8;
    const CORNERS: [(usize, usize, usize); 8] = [
        (0, 0, 0), (1, 0, 0), (0, 1, 0), (0, 0, 1),
        (1, 1, 0), (1, 0, 1), (0, 1, 1), (1, 1, 1),
    ];
    let mut alive = [true; 8];
    for i in 0..cd.nx.len() {
        let (nx, ny, nz, d0) = (cd.nx[i], cd.ny[i], cd.nz[i], cd.d0[i]);
        let ax = [nx * xs[0], nx * xs[1]];
        let ay = [ny * ys[0], ny * ys[1]];
        let az = [nz * zs[0], nz * zs[1]];
        let mut any_alive = false;
        for (c, &(di, dj, dk)) in CORNERS.iter().enumerate() {
            if !alive[c] { continue; }
            let v = ax[di] + ay[dj] + az[dk] + d0;
            if v > EPS {
                alive[c] = false;
            } else {
                any_alive = true;
            }
        }
        if !any_alive {
            return false;
        }
    }
    alive.iter().all(|&b| b)
}

/// 射线-三角形求交的 eps（既用于 det 退化判定，也用于 `t` 的前向判定）。
pub(crate) const RAY_EPS: f64 = 1e-10;

/// Möller–Trumbore 求交，返回命中参数 `t`（沿 `dir` 的距离）。
///
/// **不做 `t > RAY_EPS` 的前向过滤** —— 该判定交给调用方，
/// 使「逐点投射」与「轴向扫掠」两条路径共用同一套 det/u/v 判定与同一个 `t` 公式，
/// 不会因为复制公式而发散。
#[inline]
fn ray_triangle_t(
    orig: (f64, f64, f64), dir: (f64, f64, f64),
    v0: &Vertex, v1: &Vertex, v2: &Vertex,
) -> Option<f64> {
    let eps = RAY_EPS;
    let e1x = v1.x - v0.x; let e1y = v1.y - v0.y; let e1z = v1.z - v0.z;
    let e2x = v2.x - v0.x; let e2y = v2.y - v0.y; let e2z = v2.z - v0.z;
    let px = dir.1 * e2z - dir.2 * e2y;
    let py = dir.2 * e2x - dir.0 * e2z;
    let pz = dir.0 * e2y - dir.1 * e2x;
    let det = e1x * px + e1y * py + e1z * pz;
    if det > -eps && det < eps { return None; }
    let inv = 1.0 / det;
    let tx = orig.0 - v0.x; let ty = orig.1 - v0.y; let tz = orig.2 - v0.z;
    let u = (tx * px + ty * py + tz * pz) * inv;
    if u < 0.0 || u > 1.0 { return None; }
    let qx = ty * e1z - tz * e1y;
    let qy = tz * e1x - tx * e1z;
    let qz = tx * e1y - ty * e1x;
    let v = (dir.0 * qx + dir.1 * qy + dir.2 * qz) * inv;
    if v < 0.0 || u + v > 1.0 { return None; }
    Some((e2x * qx + e2y * qy + e2z * qz) * inv)
}

fn ray_triangle_intersect(
    orig: (f64, f64, f64), dir: (f64, f64, f64),
    v0: &Vertex, v1: &Vertex, v2: &Vertex,
) -> bool {
    match ray_triangle_t(orig, dir, v0, v1, v2) {
        Some(t) => t > RAY_EPS,
        None => false,
    }
}

/// 与 [`ray_triangle_t`] **逐位相同**的版本，只是两条边向量由调用方预计算传入
/// （`e1 = v1 - v0`、`e2 = v2 - v0`，与函数内联时逐字相同的减法）。
///
/// 预计算不改变任何浮点表达式：`e1/e2` 的值与原函数内计算完全一致，
/// 因此命中的 `t`/`u`/`v` 判定逐位相同。
#[inline]
fn ray_triangle_t_pre(
    orig: (f64, f64, f64), dir: (f64, f64, f64),
    v0: [f64; 3],
    e1: [f64; 3], e2: [f64; 3],
) -> Option<f64> {
    let eps = RAY_EPS;
    let (e1x, e1y, e1z) = (e1[0], e1[1], e1[2]);
    let (e2x, e2y, e2z) = (e2[0], e2[1], e2[2]);
    let px = dir.1 * e2z - dir.2 * e2y;
    let py = dir.2 * e2x - dir.0 * e2z;
    let pz = dir.0 * e2y - dir.1 * e2x;
    let det = e1x * px + e1y * py + e1z * pz;
    if det > -eps && det < eps { return None; }
    let inv = 1.0 / det;
    let tx = orig.0 - v0[0]; let ty = orig.1 - v0[1]; let tz = orig.2 - v0[2];
    let u = (tx * px + ty * py + tz * pz) * inv;
    if u < 0.0 || u > 1.0 { return None; }
    let qx = ty * e1z - tz * e1y;
    let qy = tz * e1x - tx * e1z;
    let qz = tx * e1y - ty * e1x;
    let v = (dir.0 * qx + dir.1 * qy + dir.2 * qz) * inv;
    if v < 0.0 || u + v > 1.0 { return None; }
    Some((e2x * qx + e2y * qy + e2z * qz) * inv)
}

/// Axis-aligned positive-direction specialization of `ray_triangle_t_pre`.
///
/// The generic routine evaluates the same Möller–Trumbore expressions with
/// `dir = (1,0,0) / (0,1,0) / (0,0,1)`; this version drops the entries that are
/// provably zero (only signed-zero differences are possible, which do not affect
/// the comparisons or `t`). All nonzero arithmetic keeps the original order.
#[inline]
fn ray_triangle_t_axis<const AXIS: usize>(
    orig: (f64, f64, f64), v0: [f64; 3], e1: [f64; 3], e2: [f64; 3],
) -> Option<f64> {
    let eps = RAY_EPS;
    let (e1x, e1y, e1z) = (e1[0], e1[1], e1[2]);
    let (e2x, e2y, e2z) = (e2[0], e2[1], e2[2]);
    let (px, py, pz) = match AXIS {
        0 => (0.0, -e2z, e2y),
        1 => (e2z, 0.0, -e2x),
        _ => (-e2y, e2x, 0.0),
    };
    let det = if AXIS == 0 {
        e1y * py + e1z * pz
    } else if AXIS == 1 {
        e1x * px + e1z * pz
    } else {
        e1x * px + e1y * py
    };
    if det > -eps && det < eps { return None; }
    let inv = 1.0 / det;
    let tx = orig.0 - v0[0]; let ty = orig.1 - v0[1]; let tz = orig.2 - v0[2];
    let u = match AXIS {
        0 => (ty * py + tz * pz) * inv,
        1 => (tx * px + tz * pz) * inv,
        _ => (tx * px + ty * py) * inv,
    };
    if u < 0.0 || u > 1.0 { return None; }
    let qx = ty * e1z - tz * e1y;
    let qy = tz * e1x - tx * e1z;
    let qz = tx * e1y - ty * e1x;
    let v = match AXIS {
        0 => qx * inv,
        1 => qy * inv,
        _ => qz * inv,
    };
    if v < 0.0 || u + v > 1.0 { return None; }
    Some((e2x * qx + e2y * qy + e2z * qz) * inv)
}

/// [`ray_triangle_t_pre`] 的布尔版（`t > RAY_EPS`）。
#[inline]
fn ray_triangle_intersect_pre(
    orig: (f64, f64, f64), dir: (f64, f64, f64),
    v0: [f64; 3],
    e1: [f64; 3], e2: [f64; 3],
) -> bool {
    match ray_triangle_t_pre(orig, dir, v0, e1, e2) {
        Some(t) => t > RAY_EPS,
        None => false,
    }
}

fn test_inside_general_raw(vertices: &[Vertex], face_indices: &[FaceIdx], px: f64, py: f64, pz: f64) -> bool {
    let dirs = [(1.0, 0.0, 0.0), (0.0, 1.0, 0.0), (0.0, 0.0, 1.0)];
    let mut inside_votes = 0u8;
    let mut outside_votes = 0u8;
    for dir in dirs {
        let hits: u32 = face_indices.iter()
            .filter(|f| {
                let v0 = &vertices[f.v0]; let v1 = &vertices[f.v1]; let v2 = &vertices[f.v2];
                ray_triangle_intersect((px, py, pz), dir, v0, v1, v2)
            })
            .count() as u32;
        if hits % 2 == 1 { inside_votes += 1; }
        else { outside_votes += 1; }
        if inside_votes >= 2 { return true; }
        if outside_votes >= 2 { return false; }
    }
    inside_votes >= 2
}

pub(crate) fn test_inside(vertices: &[Vertex], face_indices: &[FaceIdx], px: f64, py: f64, pz: f64, cd: Option<&ConvexData>, bvh: Option<&Bvh>) -> bool {
    if let Some(cd) = cd {
        test_inside_convex_fast(cd, px, py, pz)
    } else if let Some(b) = bvh {
        test_inside_bvh(b, vertices, face_indices, px, py, pz)
    } else {
        test_inside_general_raw(vertices, face_indices, px, py, pz)
    }
}

// ==================== 分类粗筛（盒级三态判定）====================
//
// 动机：分类阶段对 bbox 内**每一格**都做 56 点外壳采样（全内/全外格也没有早退），
// 而真实场景里 95%+ 的格子根本不含表面。若一个盒（体素格或 4³ 体素块）内
// 没有任何三角形，则盒内所有采样点位于同一连通区域 → 内外奇偶性相同，
// 只需**一次**射线判定整盒。
//
// 判据必须是无损的（粗筛的验收条件）：
// - `Some(true)` 要求「盒内所有采样点都在内」是**可证明**的（凸包：盒的 8 角点全在内；
//   BVH：盒内无三角形 + 盒内一点奇偶为内）；
// - `Some(false)` 同理可证明全部在外；
// - 其余一律返回 `None`，交回原有的 56 点外壳采样。
//
// **已知的唯一可见差异（有意为之）**：轴对齐实体的主对角内部格。
// 旧实现里这些格子因「三条轴射线同时命中三角形公共边」的浮点退化而被误判为 EDGE，
// 粗筛会给出数学上正确的 INTERIOR。它们位于实心体内部、不可见，
// 原本放的也是 TYPE_FULL（fill=100），改为 INTERIOR（fill=-1）后**方块放置结果不变**，
// 仅统计头计数与 7 个黄金值的 fill 字段随之更新（见 golden_voxelize.rs 说明）。

/// 查询盒外扩量：吸收三角形 AABB 与体素整数边界之间的浮点误差。
/// 外扩只会让更多盒落入 `None`（保守回退），不会产生错误的 `Some`。
pub(crate) const CULL_MARGIN: f64 = 1e-6;

/// BVH 路径的盒级三态判定：`Some(true)`=整盒在内，`Some(false)`=整盒在外，`None`=需逐格采样。
pub(crate) fn classify_box_bvh(
    bvh: &Bvh,
    vertices: &[Vertex],
    face_indices: &[FaceIdx],
    min: (f64, f64, f64),
    max: (f64, f64, f64),
) -> Option<bool> {
    let q = Aabb {
        min_x: min.0 - CULL_MARGIN,
        min_y: min.1 - CULL_MARGIN,
        min_z: min.2 - CULL_MARGIN,
        max_x: max.0 + CULL_MARGIN,
        max_y: max.1 + CULL_MARGIN,
        max_z: max.2 + CULL_MARGIN,
    };
    if bvh.any_face_overlaps(&q) {
        return None;
    }
    // 盒内无任何三角形 → 盒内每一点**数学上**奇偶性相同。
    //
    // 关键：不能取盒心。轴对齐网格里盒心常落在「三条轴射线同时命中三角形公共边」
    // 的退化位置（立方体对角线上 x==y==z 的点），逐轴奇偶全错 → 判定翻转。
    // 这里取一个**三轴互不相同的抖动点**，使「射线恰好穿过公共边」成为测度零事件；
    // 抖动量按盒尺寸缩放，保证点仍在盒内。
    let sx = max.0 - min.0;
    let sy = max.1 - min.1;
    let sz = max.2 - min.2;
    let cx = min.0 + sx * 0.623456789;
    let cy = min.1 + sy * 0.512345678;
    let cz = min.2 + sz * 0.731234567;
    Some(test_inside_bvh(bvh, vertices, face_indices, cx, cy, cz))
}

/// 凸包路径的盒级三态判定。
///
/// - 盒的 8 个角点都在所有半空间内（`n·p + d0 <= eps`）⇒ 整盒在内（凸性：盒是角点的凸包）；
/// - 存在某个半空间使 8 个角点全部在外（`n·p + d0 > eps`）⇒ 整盒在外；
/// - 否则 `None`（保守回退到 56 点采样）。
pub(crate) fn classify_box_convex(
    cd: &ConvexData,
    min: (f64, f64, f64),
    max: (f64, f64, f64),
) -> Option<bool> {
    let eps = 1e-8;
    let mut all_in = true;
    for i in 0..cd.nx.len() {
        let (nx, ny, nz, d0) = (cd.nx[i], cd.ny[i], cd.nz[i], cd.d0[i]);
        // 预计算 n*x/n*y/n*z；角点值仍按原来的 ((nx*x+ny*y)+nz*z)+d0 顺序求值。
        let ax = [nx * min.0, nx * max.0];
        let ay = [ny * min.1, ny * max.1];
        let az = [nz * min.2, nz * max.2];
        let mut min_v = f64::MAX;
        let mut max_v = f64::MIN;
        for &a in &ax {
            for &b in &ay {
                for &c in &az {
                    let v = a + b + c + d0;
                    if v < min_v { min_v = v; }
                    if v > max_v { max_v = v; }
                }
            }
        }
        if min_v > eps {
            // 整个盒在该半空间之外 ⇒ 整盒在凸体之外
            return Some(false);
        }
        if max_v > eps {
            all_in = false;
        }
    }
    if all_in { Some(true) } else { None }
}

impl Bvh {
    /// 轴对齐射线用的二维投影 BVH（惰性构建，只依赖 `leaf_faces`）。
    pub(crate) fn proj2(&self) -> &crate::proj2d::Proj2 {
        self.proj2
            .get_or_init(|| crate::proj2d::Proj2::build(&self.leaf_faces))
    }

    pub fn build(vertices: &[Vertex], face_indices: &[FaceIdx]) -> Self {
        let n = face_indices.len();
        // 预计算每个三角形的 AABB / 两条边向量 / 质心，各一次。
        let mut face_data: Vec<FaceData> = Vec::with_capacity(n);
        let mut centroids: Vec<[f64; 3]> = Vec::with_capacity(n);
        for f in face_indices {
            let a = &vertices[f.v0];
            let b = &vertices[f.v1];
            let c = &vertices[f.v2];
            face_data.push(FaceData {
                bounds: Aabb {
                    min_x: a.x.min(b.x).min(c.x),
                    min_y: a.y.min(b.y).min(c.y),
                    min_z: a.z.min(b.z).min(c.z),
                    max_x: a.x.max(b.x).max(c.x),
                    max_y: a.y.max(b.y).max(c.y),
                    max_z: a.z.max(b.z).max(c.z),
                },
                v0: [a.x, a.y, a.z],
                // 与 `face_cross` 内联的减法逐字一致；提前算不改变任何数值。
                e1: [b.x - a.x, b.y - a.y, b.z - a.z],
                e2: [c.x - a.x, c.y - a.y, c.z - a.z],
                orient: {
                    let e1 = [b.x - a.x, b.y - a.y, b.z - a.z];
                    let e2 = [c.x - a.x, c.y - a.y, c.z - a.z];
                    let nx = e1[1] * e2[2] - e1[2] * e2[1];
                    let ny = e1[2] * e2[0] - e1[0] * e2[2];
                    let nz = e1[0] * e2[1] - e1[1] * e2[0];
                    [
                        if nx > 0.0 { 1 } else if nx < 0.0 { -1 } else { 0 },
                        if ny > 0.0 { 1 } else if ny < 0.0 { -1 } else { 0 },
                        if nz > 0.0 { 1 } else if nz < 0.0 { -1 } else { 0 },
                    ]
                },
            });
            centroids.push([
                (a.x + b.x + c.x) / 3.0,
                (a.y + b.y + c.y) / 3.0,
                (a.z + b.z + c.z) / 3.0,
            ]);
        }
        let mut ids: Vec<u32> = (0..n as u32).collect();
        let leaf_max = if n >= LEAF_LARGE_THRESHOLD { LEAF_FACES_LARGE } else { LEAF_FACES_SMALL };
        let mut nodes: Vec<BvhNode> = Vec::with_capacity(n / leaf_max + 2);
        let mut faces: Vec<u32> = Vec::with_capacity(n);
        if !ids.is_empty() {
            Self::build_node(
                &mut nodes, &mut faces, &face_data, &centroids, &mut ids,
                0, leaf_max,
            );
        } else {
            // 空网格：保留原实现的「空叶节点」语义（bounds 为 MAX/MIN，命中恒为 0）。
            nodes.push(BvhNode {
                bounds: Aabb {
                    min_x: f64::MAX, min_y: f64::MAX, min_z: f64::MAX,
                    max_x: f64::MIN, max_y: f64::MIN, max_z: f64::MIN,
                },
                first: 0,
                count: 0,
                right: 0,
            });
        }
        // 按叶遍历顺序重排热数据：叶内顺序扫描，避免按原始面下标随机访问。
        let leaf_faces: Vec<FaceData> = faces
            .iter()
            .map(|&fi| {
                let mut fd = face_data[fi as usize];
                let v0 = &vertices[face_indices[fi as usize].v0];
                fd.v0 = [v0.x, v0.y, v0.z];
                fd
            })
            .collect();
        Bvh { nodes, leaf_faces, proj2: OnceLock::new() }
    }

    /// 原地中值分裂建树（质心轴 = 质心包围盒最长轴，按该轴中位数切分）。
    ///
    /// 与旧实现差异：旧版用「包围盒中点」切分且每层重新扫描并分配两个 Vec；
    /// 新版用 `select_nth_unstable_by` 原地分区，树更平衡、构建更快。
    /// **树的形状不影响任何射线命中计数**（遍历只做求和/奇偶），故输出逐位不变。
    fn build_node(
        nodes: &mut Vec<BvhNode>,
        faces_out: &mut Vec<u32>,
        face_data: &[FaceData],
        centroids: &[[f64; 3]],
        ids: &mut [u32],
        depth: usize,
        leaf_max: usize,
    ) -> u32 {
        let mut min_x = f64::MAX; let mut min_y = f64::MAX; let mut min_z = f64::MAX;
        let mut max_x = f64::MIN; let mut max_y = f64::MIN; let mut max_z = f64::MIN;
        for &fi in ids.iter() {
            let b = &face_data[fi as usize].bounds;
            min_x = min_x.min(b.min_x); min_y = min_y.min(b.min_y); min_z = min_z.min(b.min_z);
            max_x = max_x.max(b.max_x); max_y = max_y.max(b.max_y); max_z = max_z.max(b.max_z);
        }
        let bounds = Aabb { min_x, min_y, min_z, max_x, max_y, max_z };

        // depth 上限兜底：即使分裂退化也不会撑爆显式栈。
        if ids.len() <= leaf_max || depth >= BVH_STACK - 2 {
            let first = faces_out.len() as u32;
            faces_out.extend_from_slice(ids);
            nodes.push(BvhNode { bounds, first, count: ids.len() as u32, right: 0 });
            return (nodes.len() - 1) as u32;
        }

        // 切分轴 = 质心包围盒的最长轴；切分点 = 质心的中位数（平衡树）。
        let mut cmin = [f64::MAX; 3];
        let mut cmax = [f64::MIN; 3];
        for &fi in ids.iter() {
            let c = &centroids[fi as usize];
            for k in 0..3 {
                if c[k] < cmin[k] { cmin[k] = c[k]; }
                if c[k] > cmax[k] { cmax[k] = c[k]; }
            }
        }
        let ex = cmax[0] - cmin[0];
        let ey = cmax[1] - cmin[1];
        let ez = cmax[2] - cmin[2];
        let axis = if ex >= ey && ex >= ez { 0 } else if ey >= ez { 1 } else { 2 };

        let mid = ids.len() / 2;
        ids.select_nth_unstable_by(mid, |a, b| {
            centroids[*a as usize][axis].total_cmp(&centroids[*b as usize][axis])
        });
        let (left_ids, right_ids) = ids.split_at_mut(mid);

        let node_idx = nodes.len() as u32;
        nodes.push(BvhNode { bounds, first: 0, count: BVH_INTERNAL, right: 0 });
        let l = Self::build_node(nodes, faces_out, face_data, centroids, left_ids, depth + 1, leaf_max);
        let r = Self::build_node(nodes, faces_out, face_data, centroids, right_ids, depth + 1, leaf_max);
        nodes[node_idx as usize] = BvhNode { bounds, first: l, count: BVH_INTERNAL, right: r };
        node_idx
    }

    /// 查询盒是否可能与**任何**三角形的 AABB 相交（调用方负责先外扩查询盒）。
    ///
    /// 这是分类粗筛的判据：返回 `false` 时说明该盒内不存在任何三角形（连 AABB 都不接触），
    /// 于是盒内所有采样点的内外奇偶性**数学上**相同 —— 只投一次射线即可判定整盒，
    /// 无需 56 点外壳采样。与射线遍历共用同一棵扁平 BVH，无额外内存。
    fn any_face_overlaps(&self, q: &Aabb) -> bool {
        if self.nodes.is_empty() {
            return false;
        }
        let mut stack = [0u32; BVH_STACK];
        let mut sp: usize = 0;
        let mut idx: u32 = 0;
        loop {
            let node = &self.nodes[idx as usize];
            if node.bounds.overlaps(q) {
                if node.count != BVH_INTERNAL {
                    let start = node.first as usize;
                    let end = start + node.count as usize;
                    if self.leaf_faces[start..end].iter().any(|fd| fd.bounds.overlaps(q)) {
                        return true;
                    }
                } else {
                    stack[sp] = node.right;
                    sp += 1;
                    idx = node.first;
                    continue;
                }
            }
            if sp == 0 { break; }
            sp -= 1;
            idx = stack[sp];
        }
        false
    }

    /// 叶内热数据（按叶遍历顺序）。供实体分类的三角形光栅化直接遍历，
    /// 避免再按原始面下标访问顶点。
    pub(crate) fn faces(&self) -> &[FaceData] {
        &self.leaf_faces
    }
}

/// 轴对齐射线的「三角形 AABB 可能被命中」快速预筛。
///
/// 引擎里所有射线方向都严格是 +X/+Y/+Z 三个单位轴之一（逐点投射与轴向扫掠都是），
/// 因此可以只用**比较**完成保守预筛：射线与三角形 AABB 相交的必要条件是
/// 「另两轴坐标落在 AABB 投影内」且「沿射线轴方向 AABB 有部分在前方」。
///
/// 只做**保守拒绝**：任何可能被 Möller–Trumbore 接受的三角形都不会被拒绝，
/// 因此命中集合与旧实现逐位一致；被拒绝的三角形省下一次除法。
///
/// `positive` 表示射线沿该轴正向（引擎内所有调用都是 +X/+Y/+Z，此处仍按符号处理，
/// 避免将来出现负向射线时静默算错）。
#[inline]
fn ray_vs_face_bounds(axis: usize, positive: bool, origin: (f64, f64, f64), b: &Aabb) -> bool {
    match (axis, positive) {
        (0, true) => b.max_x > origin.0
            && origin.1 >= b.min_y && origin.1 <= b.max_y
            && origin.2 >= b.min_z && origin.2 <= b.max_z,
        (0, false) => b.min_x < origin.0
            && origin.1 >= b.min_y && origin.1 <= b.max_y
            && origin.2 >= b.min_z && origin.2 <= b.max_z,
        (1, true) => b.max_y > origin.1
            && origin.0 >= b.min_x && origin.0 <= b.max_x
            && origin.2 >= b.min_z && origin.2 <= b.max_z,
        (1, false) => b.min_y < origin.1
            && origin.0 >= b.min_x && origin.0 <= b.max_x
            && origin.2 >= b.min_z && origin.2 <= b.max_z,
        (_, true) => b.max_z > origin.2
            && origin.0 >= b.min_x && origin.0 <= b.max_x
            && origin.1 >= b.min_y && origin.1 <= b.max_y,
        (_, false) => b.min_z < origin.2
            && origin.0 >= b.min_x && origin.0 <= b.max_x
            && origin.1 >= b.min_y && origin.1 <= b.max_y,
    }
}

/// 由方向元组取（轴向, 正向）；非单位轴返回 `None`（退化为不做叶级预筛）。
#[inline]
fn ray_axis(dir: (f64, f64, f64)) -> Option<(usize, bool)> {
    // Only exact axis directions may use the axis-aligned projections / leaf prefilter.
    // Thin-region thickness rays pass arbitrary face normals through collect_axis_hits;
    // treating a diagonal direction as a coordinate axis would prune/project incorrectly.
    if dir.0 != 0.0 && dir.1 == 0.0 && dir.2 == 0.0 {
        Some((0, dir.0 > 0.0))
    } else if dir.1 != 0.0 && dir.0 == 0.0 && dir.2 == 0.0 {
        Some((1, dir.1 > 0.0))
    } else if dir.2 != 0.0 && dir.0 == 0.0 && dir.1 == 0.0 {
        Some((2, dir.2 > 0.0))
    } else {
        None
    }
}

fn ray_aabb(
    origin: (f64, f64, f64), inv_dir: (f64, f64, f64), aabb: &Aabb,
) -> bool {
    let t1 = (aabb.min_x - origin.0) * inv_dir.0;
    let t2 = (aabb.max_x - origin.0) * inv_dir.0;
    let mut t_min = t1.min(t2);
    let mut t_max = t1.max(t2);

    let t1 = (aabb.min_y - origin.1) * inv_dir.1;
    let t2 = (aabb.max_y - origin.1) * inv_dir.1;
    t_min = t_min.max(t1.min(t2));
    t_max = t_max.min(t1.max(t2));

    let t1 = (aabb.min_z - origin.2) * inv_dir.2;
    let t2 = (aabb.max_z - origin.2) * inv_dir.2;
    t_min = t_min.max(t1.min(t2));
    t_max = t_max.min(t1.max(t2));

    t_max >= t_min.max(0.0)
}

fn ray_bvh(
    bvh: &Bvh, _vertices: &[Vertex], _face_indices: &[FaceIdx],
    origin: (f64, f64, f64), dir: (f64, f64, f64),
) -> u32 {
    let inv_dir = (1.0 / dir.0, 1.0 / dir.1, 1.0 / dir.2);
    if bvh.nodes.is_empty() { return 0; }
    // 引擎内方向恒为单位轴；非轴向（理论上不出现）时退化为不做叶级预筛。
    let axis = ray_axis(dir);
    let mut stack = [0u32; BVH_STACK];
    let mut sp: usize = 0;
    let mut idx: u32 = 0;
    let mut hits: u32 = 0;
    loop {
        let node = &bvh.nodes[idx as usize];
        if ray_aabb(origin, inv_dir, &node.bounds) {
            if node.count != BVH_INTERNAL {
                let start = node.first as usize;
                let end = start + node.count as usize;
                for fd in &bvh.leaf_faces[start..end] {
                    if let Some((ax, positive)) = axis {
                        if !ray_vs_face_bounds(ax, positive, origin, &fd.bounds) { continue; }
                    }
                    if ray_triangle_intersect_pre(origin, dir, fd.v0, fd.e1, fd.e2) {
                        hits += 1;
                    }
                }
            } else {
                stack[sp] = node.right;
                sp += 1;
                idx = node.first;
                continue;
            }
        }
        if sp == 0 { break; }
        sp -= 1;
        idx = stack[sp];
    }
    hits
}

pub(crate) fn test_inside_bvh(
    bvh: &Bvh, vertices: &[Vertex], face_indices: &[FaceIdx],
    px: f64, py: f64, pz: f64,
) -> bool {
    let dirs = [(1.0, 0.0, 0.0), (0.0, 1.0, 0.0), (0.0, 0.0, 1.0)];
    let mut inside_votes = 0u8;
    let mut outside_votes = 0u8;
    for dir in dirs {
        let hits = ray_bvh(bvh, vertices, face_indices, (px, py, pz), dir);
        if hits % 2 == 1 { inside_votes += 1; }
        else { outside_votes += 1; }
        if inside_votes >= 2 { return true; }
        if outside_votes >= 2 { return false; }
    }
    inside_votes >= 2
}

pub(crate) fn test_inside_bvh4(
    bvh: &Bvh, vertices: &[Vertex], face_indices: &[FaceIdx],
    positions: &[(f64, f64, f64); 4],
) -> [bool; 4] {
    let dirs = [(1.0, 0.0, 0.0), (0.0, 1.0, 0.0), (0.0, 0.0, 1.0)];
    let mut votes = [0u8; 4];
    let mut active = [true; 4];
    let mut pending = 4u8;

    for (di, dir) in dirs.iter().enumerate() {
        let remaining_dirs = (2 - di) as u8;
        for p in 0..4 {
            if !active[p] { continue; }
            let hits = ray_bvh(bvh, vertices, face_indices, positions[p], *dir);
            if hits % 2 == 1 { votes[p] += 1; }
            if votes[p] >= 2 {
                active[p] = false;
                pending -= 1;
            } else if votes[p] + remaining_dirs < 2 {
                active[p] = false;
                pending -= 1;
            }
        }
        if pending == 0 { break; }
    }
    let mut results = [false; 4];
    for p in 0..4 {
        results[p] = votes[p] >= 2;
    }
    results
}

/// [`test_inside_bvh4`] 的实体模式版本：单轴判据改为「有符号 winding != 0」，
/// 其余提前放弃逻辑完全一致（4 个点共享同一批轴遍历循环）。
pub(crate) fn test_inside_bvh4_solid(bvh: &Bvh, positions: &[(f64, f64, f64); 4]) -> [bool; 4] {
    let dirs = [(1.0, 0.0, 0.0), (0.0, 1.0, 0.0), (0.0, 0.0, 1.0)];
    let mut votes = [0u8; 4];
    let mut active = [true; 4];
    let mut pending = 4u8;

    for (di, dir) in dirs.iter().enumerate() {
        let remaining_dirs = (2 - di) as u8;
        for p in 0..4 {
            if !active[p] { continue; }
            let w = winding_ray(bvh, positions[p], *dir);
            if w != 0 { votes[p] += 1; }
            if votes[p] >= 2 {
                active[p] = false;
                pending -= 1;
            } else if votes[p] + remaining_dirs < 2 {
                active[p] = false;
                pending -= 1;
            }
        }
        if pending == 0 { break; }
    }
    let mut results = [false; 4];
    for p in 0..4 {
        results[p] = votes[p] >= 2;
    }
    results
}

// ==================== 轴向扫掠（Phase 6 性能优化地基）====================
//
// 动机：`prefsum_from_inside` 对每个 edge 格采样 res³ 点，每点经 `test_inside_bvh`
// 投 2~3 条射线（2-of-3 早退），即约 2·res³ 次 BVH 遍历 —— 这是实测中的耗时主因。
//
// 观察：固定其余两轴、沿某一轴排列的 res 个采样点，**落在同一条轴向射线上**。
// 一次遍历收集该线上全部交点的 `t` 值，即可推导整行 res 个点在该方向的奇偶性。
// 三个方向各做 res² 次扫掠，代替约 2·res³ 次逐点投射。

/// 沿 `dir` 自 `origin` 收集 BVH 内所有相交三角形的 `t` 值。
///
/// **不过滤 `t`**：调用方按 `t - delta > RAY_EPS` 判定「该采样点前方是否命中」，
/// 其中 `delta` 为采样点距扫掠原点的距离。这样与逐点投射共用同一个 `t` 公式。
///
/// 扫掠原点须取该行的**第一个**采样点（其余点均在其前方），
/// 于是 `ray_aabb` 的前向剪枝对后续点是安全的超集。
pub(crate) fn collect_axis_hits(
    bvh: &Bvh, _vertices: &[Vertex], _face_indices: &[FaceIdx],
    origin: (f64, f64, f64), dir: (f64, f64, f64),
    out: &mut Vec<f64>,
) {
    if ray_axis(dir).is_some() {
        collect_axis_hits_proj2(bvh, origin, dir, out);
    } else {
        collect_axis_hits_traversal(bvh, origin, dir, out);
    }
}

/// 原 3D BVH 遍历路径（非轴向射线的回退；轴向射线改走 2D 投影路径）。
fn collect_axis_hits_traversal(
    bvh: &Bvh, origin: (f64, f64, f64), dir: (f64, f64, f64),
    out: &mut Vec<f64>,
) {
    out.clear();
    if bvh.nodes.is_empty() { return; }
    let inv_dir = (1.0 / dir.0, 1.0 / dir.1, 1.0 / dir.2);
    let axis = ray_axis(dir);
    let mut stack = [0u32; BVH_STACK];
    let mut sp: usize = 0;
    let mut idx: u32 = 0;
    loop {
        let node = &bvh.nodes[idx as usize];
        if ray_aabb(origin, inv_dir, &node.bounds) {
            if node.count != BVH_INTERNAL {
                let start = node.first as usize;
                let end = start + node.count as usize;
                for fd in &bvh.leaf_faces[start..end] {
                    if let Some((ax, positive)) = axis {
                        if !ray_vs_face_bounds(ax, positive, origin, &fd.bounds) { continue; }
                    }
                    if let Some(t) = ray_triangle_t_pre(origin, dir, fd.v0, fd.e1, fd.e2) {
                        out.push(t);
                    }
                }
            } else {
                stack[sp] = node.right;
                sp += 1;
                idx = node.first;
                continue;
            }
        }
        if sp == 0 { break; }
        sp -= 1;
        idx = stack[sp];
    }
}

/// 2D 投影 BVH 路径：二维点包含查询取候选三角形，再走**原叶级预筛 + 原 MT**，
/// 命中集合与逐位数值和 3D 遍历一致（见 `proj2d` 模块文档）。
fn collect_axis_hits_proj2(
    bvh: &Bvh, origin: (f64, f64, f64), dir: (f64, f64, f64),
    out: &mut Vec<f64>,
) {
    out.clear();
    if let Some((ax, positive)) = ray_axis(dir) {
        let (a0, b0) = match ax {
            0 => (origin.1, origin.2),
            1 => (origin.0, origin.2),
            _ => (origin.0, origin.1),
        };
        bvh.proj2().for_each_candidate(ax, a0, b0, |ti| {
            let fd = &bvh.leaf_faces[ti as usize];
            if !ray_vs_face_bounds(ax, positive, origin, &fd.bounds) { return; }
            let hit = ray_triangle_t_pre(origin, dir, fd.v0, fd.e1, fd.e2);
            if let Some(t) = hit {
                out.push(t);
            }
        });
    }
}

// ==================== GPU 深轮加速导出 ====================

impl Bvh {
    /// 导出后端无关的扁平数组，供 `voxel_gpu` 上传显存：
    /// - `node_bounds`：每节点 6 个 f32（min xyz / max xyz）
    /// - `node_ctrl`：每节点 3 个 u32（first, count, right）；`count == u32::MAX` 为内部节点
    /// - `tri`：每三角形 9 个 f32（v0, e1, e2）
    /// - `tri_orient`：每三角形 3 个 i32（法线各轴符号，winding 用）
    pub(crate) fn export_gpu(&self) -> (Vec<f32>, Vec<u32>, Vec<f32>, Vec<i32>) {
        let mut nb = Vec::with_capacity(self.nodes.len() * 6);
        let mut nc = Vec::with_capacity(self.nodes.len() * 3);
        for n in &self.nodes {
            nb.extend_from_slice(&[
                n.bounds.min_x as f32, n.bounds.min_y as f32, n.bounds.min_z as f32,
                n.bounds.max_x as f32, n.bounds.max_y as f32, n.bounds.max_z as f32,
            ]);
            nc.extend_from_slice(&[n.first, n.count, n.right]);
        }
        let mut tri = Vec::with_capacity(self.leaf_faces.len() * 9);
        let mut ori = Vec::with_capacity(self.leaf_faces.len() * 3);
        for fd in &self.leaf_faces {
            tri.extend_from_slice(&[
                fd.v0[0] as f32, fd.v0[1] as f32, fd.v0[2] as f32,
                fd.e1[0] as f32, fd.e1[1] as f32, fd.e1[2] as f32,
                fd.e2[0] as f32, fd.e2[1] as f32, fd.e2[2] as f32,
            ]);
            ori.extend_from_slice(&[fd.orient[0] as i32, fd.orient[1] as i32, fd.orient[2] as i32]);
        }
        (nb, nc, tri, ori)
    }
}
// ==================== 有符号 winding（实体分类模式）====================
//
// 动机：射线奇偶对「重叠/自交的闭合网格」给出 XOR 语义（交集成空气），
// 且无法区分空腔（hollow，双壳）与交集。有符号 winding 用三角形绕序给每个交点
// 带符号累加（沿 +X 射线：交点贡献 sign(n_x)）：
// - 单个闭合体内部 w = 1；
// - 两个重叠体交集内部 w = 2（仍判为内 → 并集语义）；
// - hollow 空腔（内壳反向）w = 0（判为外）；
// - 整体绕序翻转的模型内部 w = -1（非零，仍判为内）。
// 因此 `w != 0` 对「重叠 / 自交 / hollow」都给出正确的并集语义；
// 前提是模型面绕序一致朝外（OBJ 绕序异常时可回退奇偶模式）。

/// 沿单位轴 `dir` 统计有符号 winding 贡献（+1/-1 逐交点累加）。
fn winding_ray(bvh: &Bvh, origin: (f64, f64, f64), dir: (f64, f64, f64)) -> i32 {
    let inv_dir = (1.0 / dir.0, 1.0 / dir.1, 1.0 / dir.2);
    if bvh.nodes.is_empty() { return 0; }
    let axis = ray_axis(dir);
    let mut stack = [0u32; BVH_STACK];
    let mut sp: usize = 0;
    let mut idx: u32 = 0;
    let mut w: i32 = 0;
    loop {
        let node = &bvh.nodes[idx as usize];
        if ray_aabb(origin, inv_dir, &node.bounds) {
            if node.count != BVH_INTERNAL {
                let start = node.first as usize;
                let end = start + node.count as usize;
                for fd in &bvh.leaf_faces[start..end] {
                    if let Some((ax, positive)) = axis {
                        if !ray_vs_face_bounds(ax, positive, origin, &fd.bounds) { continue; }
                    }
                    if ray_triangle_intersect_pre(origin, dir, fd.v0, fd.e1, fd.e2) {
                        if let Some((ax, positive)) = axis {
                            let o = fd.orient[ax] as i32;
                            w += if positive { o } else { -o };
                        }
                    }
                }
            } else {
                stack[sp] = node.right;
                sp += 1;
                idx = node.first;
                continue;
            }
        }
        if sp == 0 { break; }
        sp -= 1;
        idx = stack[sp];
    }
    w
}

/// 实体模式的内点判定：三轴 winding 取多数（`w != 0` 为内）。
///
/// 与 [`test_inside_bvh`] 同样的 2-of-3 多数表决与提前返回，只有「单轴判据」
/// 从奇偶变成有符号 winding —— 因此对重叠/自交/空腔都正确。
pub(crate) fn test_inside_bvh_solid(
    bvh: &Bvh, _vertices: &[Vertex], _face_indices: &[FaceIdx],
    px: f64, py: f64, pz: f64,
) -> bool {
    let dirs = [(1.0, 0.0, 0.0), (0.0, 1.0, 0.0), (0.0, 0.0, 1.0)];
    let mut inside_votes = 0u8;
    let mut outside_votes = 0u8;
    for dir in dirs {
        let w = winding_ray(bvh, (px, py, pz), dir);
        if w != 0 { inside_votes += 1; } else { outside_votes += 1; }
        if inside_votes >= 2 { return true; }
        if outside_votes >= 2 { return false; }
    }
    inside_votes >= 2
}

/// Axis-specialized positive-direction variants used by the r16 sweeps.
/// The axis is a const generic so the projection lookup, bounds checks and
/// Möller–Trumbore specialization fold at compile time.
#[inline]
pub(crate) fn collect_axis_hits_axis<const AXIS: usize>(
    bvh: &Bvh, origin: (f64, f64, f64), out: &mut Vec<f64>,
) {
    out.clear();
    let (a0, b0) = match AXIS {
        0 => (origin.1, origin.2),
        1 => (origin.0, origin.2),
        _ => (origin.0, origin.1),
    };
    bvh.proj2().for_each_candidate(AXIS, a0, b0, |ti| {
        let fd = &bvh.leaf_faces[ti as usize];
        if !ray_vs_face_bounds(AXIS, true, origin, &fd.bounds) { return; }
        if let Some(t) = ray_triangle_t_axis::<AXIS>(origin, fd.v0, fd.e1, fd.e2) {
            out.push(t);
        }
    });
}

#[inline]
pub(crate) fn collect_axis_hits_signed_axis<const AXIS: usize>(
    bvh: &Bvh, origin: (f64, f64, f64), out: &mut Vec<(f64, i32)>,
) {
    out.clear();
    let (a0, b0) = match AXIS {
        0 => (origin.1, origin.2),
        1 => (origin.0, origin.2),
        _ => (origin.0, origin.1),
    };
    bvh.proj2().for_each_candidate(AXIS, a0, b0, |ti| {
        let fd = &bvh.leaf_faces[ti as usize];
        if !ray_vs_face_bounds(AXIS, true, origin, &fd.bounds) { return; }
        if let Some(t) = ray_triangle_t_axis::<AXIS>(origin, fd.v0, fd.e1, fd.e2) {
            let s = fd.orient[AXIS] as i32;
            out.push((t, s));
        }
    });
}

// ==================== 三角形-体素盒相交（保守 SAT）====================
//
// 实体分类需要「哪些体素格与三角形相交」（表面格）以及「哪些格被三角形**穿过内部**」
// （真正的边缘格，参与变体匹配）。这里用 Akenine–Möller 的 13 轴 SAT 测试：
// 3 个盒子轴 + 9 个「边 × 盒轴」轴 + 1 个三角形法线轴。轴对齐单位立方体可简化为
// 中心 + 半边长 `h`，`shrink > 0` 时把盒子按半边长内缩，用于区分「擦边」与「穿过内部」。

/// 方向叉积。
#[inline]
fn cross3(a: [f64; 3], b: [f64; 3]) -> [f64; 3] {
    [
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0],
    ]
}

/// 三角形与轴对齐单位立方体（`box_min` 为最小角，边长 1）是否相交。
///
/// `shrink`：盒子半边长内缩量（0 = 闭盒相交含擦边；>0 = 只算「三角形进入内缩盒」）。
#[inline]
pub(crate) fn tri_box_overlap(fd: &FaceData, box_min: [f64; 3], shrink: f64) -> bool {
    let h = 0.5 - shrink;
    if h <= 0.0 { return false; }
    let cx = box_min[0] + 0.5;
    let cy = box_min[1] + 0.5;
    let cz = box_min[2] + 0.5;
    let v = [
        [fd.v0[0] - cx, fd.v0[1] - cy, fd.v0[2] - cz],
        [fd.v0[0] + fd.e1[0] - cx, fd.v0[1] + fd.e1[1] - cy, fd.v0[2] + fd.e1[2] - cz],
        [fd.v0[0] + fd.e2[0] - cx, fd.v0[1] + fd.e2[1] - cy, fd.v0[2] + fd.e2[2] - cz],
    ];
    let edges = [
        [v[1][0] - v[0][0], v[1][1] - v[0][1], v[1][2] - v[0][2]],
        [v[2][0] - v[1][0], v[2][1] - v[1][1], v[2][2] - v[1][2]],
        [v[0][0] - v[2][0], v[0][1] - v[2][1], v[0][2] - v[2][2]],
    ];
    const BOX_AXES: [[f64; 3]; 3] = [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]];
    // 9 个「三角形边 × 盒子轴」分离轴
    for &ba in &BOX_AXES {
        for e in &edges {
            let ax = cross3(*e, ba);
            if ax[0] == 0.0 && ax[1] == 0.0 && ax[2] == 0.0 { continue; }
            let mut mn = f64::MAX;
            let mut mx = f64::MIN;
            for p in &v {
                let d = ax[0] * p[0] + ax[1] * p[1] + ax[2] * p[2];
                if d < mn { mn = d; }
                if d > mx { mx = d; }
            }
            let r = h * (ax[0].abs() + ax[1].abs() + ax[2].abs());
            if mn > r || mx < -r { return false; }
        }
    }
    // 3 个盒子轴
    for k in 0..3 {
        let mut mn = f64::MAX;
        let mut mx = f64::MIN;
        for p in &v {
            if p[k] < mn { mn = p[k]; }
            if p[k] > mx { mx = p[k]; }
        }
        if mn > h || mx < -h { return false; }
    }
    // 三角形法线轴
    let n = cross3(fd.e1, fd.e2);
    let mut mn = f64::MAX;
    let mut mx = f64::MIN;
    for p in &v {
        let d = n[0] * p[0] + n[1] * p[1] + n[2] * p[2];
        if d < mn { mn = d; }
        if d > mx { mx = d; }
    }
    let r = h * (n[0].abs() + n[1].abs() + n[2].abs());
    if mn > r || mx < -r { return false; }
    true
}

/// 由扫掠结果推导「距扫掠原点 `delta` 处采样点」沿该方向的命中奇偶性。
///
/// 等价于以该采样点为原点投射并统计 `t > RAY_EPS` 的命中数的奇偶性 ——
/// 数学上 `t_点 = t_扫掠 − delta`。浮点上两者可能在「交点距采样点 < ~1e-10」时分歧，
/// 该情形为测度零；`geom::tests::sweep_matches_pointwise_*` 以随机三角形汤验证一致性。
/// **仅供测试使用**：生产路径（`prefsum_from_inside`）改用「排序 + 单调指针」
/// 的 O(H + res) 写法，避免每采样点 O(H) 的重复扫描；两者判定式完全相同。
#[cfg(test)]
#[inline]
pub(crate) fn parity_at_offset(hits: &[f64], delta: f64) -> bool {
    let mut n: u32 = 0;
    for &t in hits {
        if t - delta > RAY_EPS { n += 1; }
    }
    n % 2 == 1
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 2D 投影候选 + 原 MT 必须与 3D 遍历得到**完全相同的命中集合**（逐位）。
    #[test]
    fn proj2d_hits_match_traversal_exactly() {
        let (verts, faces) = soup(0x5eed_1234, 400);
        let bvh = Bvh::build(&verts, &faces);
        let mut s = 0x9e37_79b9_7f4a_7c15u64;
        let mut rnd = || {
            s ^= s << 13;
            s ^= s >> 7;
            s ^= s << 17;
            (s >> 11) as f64 / (1u64 << 53) as f64
        };
        let dirs = [(1.0, 0.0, 0.0), (0.0, 1.0, 0.0), (0.0, 0.0, 1.0)];
        for i in 0..2000usize {
            let origin = (rnd() * 30.0 - 8.0, rnd() * 30.0 - 8.0, rnd() * 30.0 - 8.0);
            let dir = dirs[i % 3];
            let mut a = Vec::new();
            let mut b = Vec::new();
            collect_axis_hits_traversal(&bvh, origin, dir, &mut a);
            collect_axis_hits_proj2(&bvh, origin, dir, &mut b);
            a.sort_unstable_by(f64::total_cmp);
            b.sort_unstable_by(f64::total_cmp);
            assert_eq!(a, b, "2D 投影命中与 3D 遍历不一致: dir={dir:?} origin={origin:?}");
        }
    }

    /// 确定性 LCG，避免引入 rand 依赖。
    struct Lcg(u64);
    impl Lcg {
        fn next_f64(&mut self) -> f64 {
            self.0 = self.0.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            ((self.0 >> 11) as f64) / ((1u64 << 53) as f64)
        }
        fn range(&mut self, lo: f64, hi: f64) -> f64 {
            lo + (hi - lo) * self.next_f64()
        }
    }

    /// 随机三角形汤（不要求闭合 —— 奇偶性对比只需两法统计同一批交点）。
    fn soup(seed: u64, tris: usize) -> (Vec<Vertex>, Vec<FaceIdx>) {
        let mut r = Lcg(seed);
        let mut verts = Vec::with_capacity(tris * 3);
        let mut faces = Vec::with_capacity(tris);
        for i in 0..tris {
            for _ in 0..3 {
                verts.push(Vertex {
                    x: r.range(-1.0, 5.0),
                    y: r.range(-1.0, 5.0),
                    z: r.range(-1.0, 5.0),
                });
            }
            faces.push(FaceIdx { v0: i * 3, v1: i * 3 + 1, v2: i * 3 + 2 });
        }
        (verts, faces)
    }

    /// 核心等价性：扫掠推导的奇偶性必须与逐点 `ray_bvh` 完全一致。
    ///
    /// 三个轴向 × 多个随机三角形汤 × 多条采样行 × res 个采样点。
    fn check_axis(axis: usize, res: i32, seeds: &[u64]) {
        let dirs = [(1.0, 0.0, 0.0), (0.0, 1.0, 0.0), (0.0, 0.0, 1.0)];
        let dir = dirs[axis];
        let mut hits: Vec<f64> = Vec::new();
        let mut compared = 0usize;

        for &seed in seeds {
            let (verts, faces) = soup(seed, 40);
            let bvh = Bvh::build(&verts, &faces);
            let mut r = Lcg(seed ^ 0xABCD);

            for _ in 0..40 {
                // 行的另外两轴坐标随机，沿 axis 的采样点为 base + (k+0.5)/res
                let a = r.range(0.0, 4.0);
                let b = r.range(0.0, 4.0);
                let base = r.range(0.0, 4.0).floor();

                let point_of = |k: i32| -> (f64, f64, f64) {
                    let along = base + (k as f64 + 0.5) / res as f64;
                    match axis {
                        0 => (along, a, b),
                        1 => (a, along, b),
                        _ => (a, b, along),
                    }
                };

                collect_axis_hits(&bvh, &verts, &faces, point_of(0), dir, &mut hits);

                for k in 0..res {
                    let delta = k as f64 / res as f64;
                    let swept = parity_at_offset(&hits, delta);
                    let pointwise = ray_bvh(&bvh, &verts, &faces, point_of(k), dir) % 2 == 1;
                    assert_eq!(
                        swept, pointwise,
                        "轴 {axis} seed {seed} k {k}: 扫掠={swept} 逐点={pointwise} \
                         (行 a={a} b={b} base={base}) —— 扫掠推导与逐点投射不一致"
                    );
                    compared += 1;
                }
            }
        }
        assert!(compared >= 2500, "对比样本过少: {compared}");
    }

    #[test]
    fn sweep_matches_pointwise_x() {
        check_axis(0, 16, &[1, 7, 42, 1337, 99991]);
    }

    #[test]
    fn sweep_matches_pointwise_y() {
        check_axis(1, 16, &[2, 11, 4242, 31337, 271828]);
    }

    #[test]
    fn sweep_matches_pointwise_z() {
        check_axis(2, 16, &[3, 13, 5150, 65537, 314159]);
    }

    /// 更高分辨率同样成立（res=32 / 64 是 pick_variant 的深轮分辨率）。
    #[test]
    fn sweep_matches_pointwise_high_res() {
        check_axis(0, 32, &[17, 23]);
        check_axis(1, 64, &[29]);
        check_axis(2, 64, &[31]);
    }

    /// `ray_triangle_intersect` 必须等价于 `ray_triangle_t` + `t > RAY_EPS`
    /// （抽取重构后两者同源，此测试防止将来任一侧被单独改动）。
    #[test]
    fn intersect_agrees_with_t_variant() {
        let (verts, faces) = soup(777, 60);
        let mut r = Lcg(555);
        let dirs = [(1.0, 0.0, 0.0), (0.0, 1.0, 0.0), (0.0, 0.0, 1.0)];
        let mut checked = 0usize;
        for _ in 0..200 {
            let o = (r.range(-1.0, 5.0), r.range(-1.0, 5.0), r.range(-1.0, 5.0));
            for dir in dirs {
                for f in &faces {
                    let a = ray_triangle_intersect(o, dir, &verts[f.v0], &verts[f.v1], &verts[f.v2]);
                    let b = ray_triangle_t(o, dir, &verts[f.v0], &verts[f.v1], &verts[f.v2])
                        .map_or(false, |t| t > RAY_EPS);
                    assert_eq!(a, b, "两条路径判定不一致");
                    checked += 1;
                }
            }
        }
        assert!(checked > 10000);
    }

    /// 轴对齐长方体（外向绕序，同 golden_voxelize.rs）—— 这是**现实**网格形态：
    /// 面共面、共享对角边，射线易恰好命中三角形边界。随机三角形汤覆盖不到这类退化。
    fn box_soup(x0: f64, y0: f64, z0: f64, x1: f64, y1: f64, z1: f64)
        -> (Vec<Vertex>, Vec<FaceIdx>)
    {
        let c = [
            (x0, y0, z0), (x1, y0, z0), (x1, y0, z1), (x0, y0, z1),
            (x0, y1, z0), (x1, y1, z0), (x1, y1, z1), (x0, y1, z1),
        ];
        let verts: Vec<Vertex> = c.iter().map(|&(x, y, z)| Vertex { x, y, z }).collect();
        let idx = [
            (0, 1, 2), (0, 2, 3), (4, 6, 5), (4, 7, 6),
            (0, 5, 1), (0, 4, 5), (3, 6, 7), (3, 2, 6),
            (0, 7, 4), (0, 3, 7), (1, 6, 2), (1, 5, 6),
        ];
        let faces = idx.iter().map(|&(a, b, cc)| FaceIdx { v0: a, v1: b, v2: cc }).collect();
        (verts, faces)
    }

    /// 在轴对齐长方体上对比扫掠与逐点。
    ///
    /// **这是使 Phase 6 扫掠优化失败的用例**：记录分歧数量与首个分歧点，
    /// 供后续定位。当前断言只要求「能跑通并统计」，不强制一致 ——
    /// 一致性结论见测试输出与 ADR-002 Phase 6。
    #[test]
    fn sweep_vs_pointwise_on_axis_aligned_box() {
        let dirs = [(1.0, 0.0, 0.0), (0.0, 1.0, 0.0), (0.0, 0.0, 1.0)];
        let res = 16i32;
        let mut total = 0usize;
        let mut diffs = 0usize;
        let mut first: Option<String> = None;

        // 覆盖整数边界与非整数边界两种盒子
        for (bx0, by0, bz0, bx1, by1, bz1) in [
            (0.0, 0.0, 0.0, 4.0, 4.0, 4.0),
            (0.3, 0.3, 0.3, 3.7, 3.7, 3.7),
        ] {
            let (verts, faces) = box_soup(bx0, by0, bz0, bx1, by1, bz1);
            let bvh = Bvh::build(&verts, &faces);
            let mut hits: Vec<f64> = Vec::new();

            for axis in 0..3usize {
                let dir = dirs[axis];
                // 遍历盒子附近的体素格
                for cell in 0..5i32 {
                    for p in 0..res {
                        for q in 0..res {
                            let along = |i: i32| (i as f64 + 0.5) / res as f64;
                            let along0 = along(0);
                            let coord = |r: i32| -> (f64, f64, f64) {
                                match axis {
                                    0 => (cell as f64 + along(r), along(p) + 1.0, along(q) + 1.0),
                                    1 => (along(p) + 1.0, cell as f64 + along(r), along(q) + 1.0),
                                    _ => (along(p) + 1.0, along(q) + 1.0, cell as f64 + along(r)),
                                }
                            };
                            collect_axis_hits(&bvh, &verts, &faces, coord(0), dir, &mut hits);
                            hits.sort_unstable_by(f64::total_cmp);
                            let mut lo = 0usize;
                            for r in 0..res {
                                let delta = along(r) - along0;
                                while lo < hits.len() && !(hits[lo] - delta > RAY_EPS) { lo += 1; }
                                let swept = (hits.len() - lo) % 2 == 1;
                                let pw = ray_bvh(&bvh, &verts, &faces, coord(r), dir) % 2 == 1;
                                total += 1;
                                if swept != pw {
                                    diffs += 1;
                                    if first.is_none() {
                                        first = Some(format!(
                                            "axis={axis} cell={cell} p={p} q={q} r={r} \
                                             point={:?} swept={swept} pointwise={pw} hits={:?}",
                                            coord(r), hits));
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        println!("\n[轴对齐盒] 对比 {total} 次，分歧 {diffs} 次 ({:.4}%)",
            100.0 * diffs as f64 / total as f64);
        if let Some(f) = &first {
            println!("[首个分歧] {f}");
        }
        assert!(total > 10000, "样本过少");
    }

    #[test]
    fn ray_axis_requires_exact_axis_direction() {
        assert_eq!(ray_axis((1.0, 0.0, 0.0)), Some((0, true)));
        assert_eq!(ray_axis((-1.0, 0.0, 0.0)), Some((0, false)));
        assert_eq!(ray_axis((0.0, 2.0, 0.0)), Some((1, true)));
        assert_eq!(ray_axis((0.0, 0.0, -3.0)), Some((2, false)));
        // 薄区域厚度射线是任意面法线，不能当坐标轴处理
        assert_eq!(ray_axis((0.6, 0.8, 0.0)), None);
        assert_eq!(ray_axis((0.1, 0.2, 0.3)), None);
    }

    #[test]
    fn special_ray_axis_matches_generic_for_axis_directions() {
        let triangles: [([f64; 3], [f64; 3], [f64; 3]); 4] = [
            ([0.1, 0.2, 0.3], [1.3, 0.1, -0.2], [0.2, 1.1, 0.7]),
            ([-0.5, 0.4, 0.2], [0.4, 0.9, 0.1], [0.7, 0.2, 1.3]),
            ([1.0, 0.0, 1.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]),
            ([0.3, 0.3, 0.3], [2.7, -0.2, 0.4], [-0.1, 1.9, 0.8]),
        ];
        let dirs = [(1.0, 0.0, 0.0), (0.0, 1.0, 0.0), (0.0, 0.0, 1.0)];
        let origins = [
            (0.0, 0.0, 0.0), (-3.0, 0.5, 0.25), (10.5, -2.25, 7.125),
        ];
        for (v0, e1, e2) in triangles {
            for (axis, dir) in dirs.iter().enumerate() {
                for origin in origins {
                    let generic = ray_triangle_t_pre(origin, *dir, v0, e1, e2);
                    let special = match axis {
                        0 => ray_triangle_t_axis::<0>(origin, v0, e1, e2),
                        1 => ray_triangle_t_axis::<1>(origin, v0, e1, e2),
                        _ => ray_triangle_t_axis::<2>(origin, v0, e1, e2),
                    };
                    match (generic, special) {
                        (None, None) => {}
                        (Some(a), Some(b)) => assert!(
                            a.to_bits() == b.to_bits(),
                            "axis={axis} origin={origin:?} t mismatch: {a} vs {b}"
                        ),
                        (a, b) => panic!("axis={axis} origin={origin:?} hit mismatch: {a:?} vs {b:?}"),
                    }
                }
            }
        }
    }

    #[test]
    fn convex_corners_fast_matches_pointwise() {
        // 与逐点 `test_inside_convex_fast` 逐位等价；包含故意贴近 eps 的半空间。
        let mut s: u64 = 0x9e37_79b9_7f4a_7c15;
        let mut rnd = || {
            s ^= s << 13;
            s ^= s >> 7;
            s ^= s << 17;
            (s >> 11) as f64 / (1u64 << 53) as f64
        };
        for trial in 0..400 {
            let planes = 1 + (trial % 24);
            let mut cd = ConvexData {
                nx: Vec::with_capacity(planes),
                ny: Vec::with_capacity(planes),
                nz: Vec::with_capacity(planes),
                d0: Vec::with_capacity(planes),
                inv_len: Vec::with_capacity(planes),
                penalty: Vec::with_capacity(planes),
            };
            for _ in 0..planes {
                let nx = rnd() * 2.0 - 1.0;
                let ny = rnd() * 2.0 - 1.0;
                let nz = rnd() * 2.0 - 1.0;
                let px = rnd() * 4.0 - 2.0;
                let py = rnd() * 4.0 - 2.0;
                let pz = rnd() * 4.0 - 2.0;
                let d0 = -(nx * px + ny * py + nz * pz) + (rnd() * 2.0 - 1.0) * 2e-8;
                cd.nx.push(nx);
                cd.ny.push(ny);
                cd.nz.push(nz);
                cd.d0.push(d0);
                cd.inv_len.push(1.0);
                cd.penalty.push(1.0);
            }
            for _ in 0..20 {
                let x0 = rnd() * 4.0 - 2.0;
                let y0 = rnd() * 4.0 - 2.0;
                let z0 = rnd() * 4.0 - 2.0;
                let xs = [x0, x0 + rnd() * 1.5];
                let ys = [y0, y0 + rnd() * 1.5];
                let zs = [z0, z0 + rnd() * 1.5];
                let fast = convex_corners_all_inside(&cd, xs, ys, zs);
                let corners = [
                    (0, 0, 0), (1, 0, 0), (0, 1, 0), (0, 0, 1),
                    (1, 1, 0), (1, 0, 1), (0, 1, 1), (1, 1, 1),
                ];
                let pointwise = corners.iter().all(|&(di, dj, dk)| {
                    test_inside_convex_fast(&cd, xs[di], ys[dj], zs[dk])
                });
                assert_eq!(fast, pointwise, "trial={trial} xs={xs:?} ys={ys:?} zs={zs:?}");
            }
        }
    }
}
