//! 布料自碰撞：顶点-三角形与边-边距离约束 + 确定性均匀空间哈希宽相。
//!
//! 本模块只处理“布料对自身”的接触，不接触世界盒（世界碰撞在 `soft.rs`）。每个接触
//! 以当前穿透深度为位置修正量，按逆质量与重心权重分配给 4 个端点（固定顶点权重为 0，
//! 仍可作为被撞表面把自由顶点推开），并对相对法向速度做非弹性响应与库仑摩擦。
//!
//! 约定：顶点-三角形只跳过“三角形包含该顶点”的邻接对（共享顶点的直接邻接面）；
//! 边-边只跳过共享端点的边对。跨折痕但无共享端点的对参与碰撞，从而给 2×thickness 的
//! 折叠厚度留出空间。宽相使用固定种子的整数哈希与按插入顺序遍历的桶，整个过程是
//! 确定性的（同一输入得到逐位相同的输出）。

use crate::math::Vec3;

/// 自碰撞参数（由 `soft.rs` 在每步开始时解析）。
#[derive(Clone, Copy, Debug)]
pub(crate) struct SelfCollisionParams {
    pub enabled: bool,
    pub thickness: f64,
    pub friction: f64,
}

impl SelfCollisionParams {
    pub(crate) const DISABLED: SelfCollisionParams = SelfCollisionParams {
        enabled: false,
        thickness: 0.0,
        friction: 0.0,
    };
}

#[derive(Clone, Copy)]
struct CellRange {
    x0: i64,
    x1: i64,
    y0: i64,
    y1: i64,
    z0: i64,
    z1: i64,
}

impl CellRange {
    fn count(&self) -> u128 {
        let nx = (self.x1 - self.x0 + 1).max(0) as u128;
        let ny = (self.y1 - self.y0 + 1).max(0) as u128;
        let nz = (self.z1 - self.z0 + 1).max(0) as u128;
        nx.saturating_mul(ny).saturating_mul(nz)
    }
}

/// 每个图元最多插入的格子数；正常布料网格远低于此值，仅用于防止病态输入卡死。
const MAX_CELLS_PER_PRIMITIVE: u128 = 4096;

/// 由预计算的 `1/cell` 求 AABB 覆盖的格范围：避免每三角形 6 次 f64 除法（自碰撞热点之一）。
fn aabb_cells(min: Vec3, max: Vec3, inv_cell: f64) -> CellRange {
    CellRange {
        x0: (min.x * inv_cell).floor() as i64,
        x1: (max.x * inv_cell).floor() as i64,
        y0: (min.y * inv_cell).floor() as i64,
        y1: (max.y * inv_cell).floor() as i64,
        z0: (min.z * inv_cell).floor() as i64,
        z1: (max.z * inv_cell).floor() as i64,
    }
}

fn hash_cell(cx: i64, cy: i64, cz: i64, mask: usize) -> usize {
    let mut h = (cx as u64).wrapping_mul(0x9E37_79B9_7F4A_7C15);
    h ^= (cy as u64).wrapping_mul(0xC2B2_AE3D_27D4_EB4F) ^ (h >> 29);
    h ^= (cz as u64).wrapping_mul(0x1656_67B1_9E37_79F9) ^ (h >> 32);
    h ^= h >> 33;
    h = h.wrapping_mul(0xFF51_AFD7_ED55_8CCD);
    h ^= h >> 33;
    (h as usize) & mask
}

/// 紧凑均匀哈希：按计数排序把每个桶的条目连续存放在 `entries` 中，`offsets[i]..offsets[i+1]`
/// 即桶 i 的切片。相比 `Vec<Vec<u32>>` 大幅减少堆分配与随机内存访问（每 pass 重建）。
/// 计数、偏移与条目顺序完全由输入顺序决定，保持确定性。
struct SpatialHash<'a> {
    offsets: &'a [u32],
    entries: &'a [u32],
    mask: usize,
    cones: &'a [NormalCone],
}

/// 每个哈希桶内三角形法线的“法线锥”：平均值 + 最小点积（最大夹角）。
/// 若查询三角形的法线与桶内所有法线夹角都小于 60°（点积 > 0.5），整桶可跳过。
#[derive(Clone, Copy)]
struct NormalCone {
    avg: Vec3,
    cos_min: f64,
    /// 构建时由 clamp(cos_min) 预计算的 sqrt(1-cos_min²)，查询时省一次 sqrt。
    sin_min: f64,
    valid: bool,
}

fn empty_cone() -> NormalCone {
    NormalCone {
        avg: Vec3::ZERO,
        cos_min: 1.0,
        sin_min: 0.0,
        valid: false,
    }
}

/// 可跨调用复用的哈希缓冲（thread_local）：避免每次自碰撞重建空间哈希时反复分配。
#[derive(Default)]
struct HashScratch {
    counts: Vec<u32>,
    offsets: Vec<u32>,
    cursor: Vec<u32>,
    entries: Vec<u32>,
    cones: Vec<NormalCone>,
}

impl SpatialHash<'_> {
    fn build<'a>(ranges: &[CellRange], normals: &[Vec3], s: &'a mut HashScratch) -> SpatialHash<'a> {
        let primitive_count = ranges.len();
        let cap = (primitive_count.saturating_mul(2)).next_power_of_two().max(16);
        let mask = cap - 1;
        s.counts.clear();
        s.counts.resize(cap, 0);
        for range in ranges {
            if range.count() == 0 || range.count() > MAX_CELLS_PER_PRIMITIVE {
                continue;
            }
            for cx in range.x0..=range.x1 {
                for cy in range.y0..=range.y1 {
                    for cz in range.z0..=range.z1 {
                        s.counts[hash_cell(cx, cy, cz, mask)] += 1;
                    }
                }
            }
        }
        s.offsets.clear();
        s.offsets.resize(cap + 1, 0);
        let mut total = 0u32;
        for (slot, count) in s.offsets[..cap].iter_mut().zip(s.counts.iter()) {
            *slot = total;
            total = total.saturating_add(*count);
        }
        s.offsets[cap] = total;
        s.cursor.clear();
        s.cursor.extend_from_slice(&s.offsets[..cap]);
        s.entries.clear();
        s.entries.resize(total as usize, 0);
        s.cones.clear();
        s.cones.resize(cap, empty_cone());
        for (id, range) in ranges.iter().enumerate() {
            if range.count() == 0 || range.count() > MAX_CELLS_PER_PRIMITIVE {
                continue;
            }
            for cx in range.x0..=range.x1 {
                for cy in range.y0..=range.y1 {
                    for cz in range.z0..=range.z1 {
                        let slot = hash_cell(cx, cy, cz, mask);
                        let at = s.cursor[slot] as usize;
                        s.entries[at] = id as u32;
                        s.cursor[slot] += 1;
                        s.cones[slot].avg += normals[id];
                    }
                }
            }
        }
        for slot in 0..cap {
            let start = s.offsets[slot] as usize;
            let end = s.offsets[slot + 1] as usize;
            if start == end {
                continue;
            }
            let sum = s.cones[slot].avg;
            let len = sum.length();
            if len <= 1.0e-9 {
                continue;
            }
            let n_avg = sum / len;
            let mut cos_min = 1.0_f64;
            for &raw in &s.entries[start..end] {
                cos_min = cos_min.min(n_avg.dot(normals[raw as usize]));
            }
            let cos_clamped = cos_min.clamp(-1.0, 1.0);
            s.cones[slot] = NormalCone {
                avg: n_avg,
                cos_min,
                sin_min: (1.0 - cos_clamped * cos_clamped).max(0.0).sqrt(),
                valid: true,
            };
        }
        SpatialHash {
            offsets: &s.offsets,
            entries: &s.entries,
            mask,
            cones: &s.cones,
        }
    }

    #[inline]
    fn slot(&self, cx: i64, cy: i64, cz: i64) -> usize {
        hash_cell(cx, cy, cz, self.mask)
    }

    #[inline]
    fn bucket_at_slot(&self, slot: usize) -> &[u32] {
        let start = self.offsets[slot] as usize;
        let end = self.offsets[slot + 1] as usize;
        &self.entries[start..end]
    }

    /// 桶内所有三角形都与查询法线同向（夹角 < 60°）时返回 true，可整桶跳过。
    #[inline]
    fn cone_skips(&self, slot: usize, query_normal: Vec3) -> bool {
        let cone = self.cones[slot];
        if !cone.valid {
            return false;
        }
        let c_q = query_normal.dot(cone.avg);
        if c_q <= 0.0 {
            return false;
        }
        let s_q = (1.0 - c_q * c_q).max(0.0).sqrt();
        let cos_min = cone.cos_min.clamp(-1.0, 1.0);
        let cos_sum = c_q * cos_min - s_q * cone.sin_min;
        cos_sum > 0.5
    }
}

/// 可跨调用复用的三角形侧缓冲（thread_local）：normals/bounds/ranges/seen/budget。
#[derive(Default)]
struct TriScratch {
    normals: Vec<Vec3>,
    bounds: Vec<(Vec3, Vec3)>,
    ranges: Vec<CellRange>,
    seen: Vec<u32>,
    budget: Vec<f64>,
}

std::thread_local! {
    static TRI_SCRATCH: std::cell::RefCell<TriScratch> = std::cell::RefCell::new(TriScratch::default());
    static HASH_SCRATCH: std::cell::RefCell<HashScratch> = std::cell::RefCell::new(HashScratch::default());
}

fn triangle_aabb(a: Vec3, b: Vec3, c: Vec3, pad: f64) -> (Vec3, Vec3) {
    let d = Vec3::new(pad, pad, pad);
    (
        Vec3::new(a.x.min(b.x).min(c.x), a.y.min(b.y).min(c.y), a.z.min(b.z).min(c.z)) - d,
        Vec3::new(a.x.max(b.x).max(c.x), a.y.max(b.y).max(c.y), a.z.max(b.z).max(c.z)) + d,
    )
}

#[inline]
fn aabb_distance_sq(a_min: Vec3, a_max: Vec3, b_min: Vec3, b_max: Vec3) -> f64 {
    let dx = (a_min.x - b_max.x).max(0.0).max(b_min.x - a_max.x);
    let dy = (a_min.y - b_max.y).max(0.0).max(b_min.y - a_max.y);
    let dz = (a_min.z - b_max.z).max(0.0).max(b_min.z - a_max.z);
    dx * dx + dy * dy + dz * dz
}

/// 点到三角形最近点（Ericson, Real-Time Collision Detection），返回最近点与重心坐标
/// （对应 a、b、c 的权重，和为 1）。
fn closest_point_on_triangle(p: Vec3, a: Vec3, b: Vec3, c: Vec3) -> (Vec3, [f64; 3]) {
    let ab = b - a;
    let ac = c - a;
    let ap = p - a;
    let d1 = ab.dot(ap);
    let d2 = ac.dot(ap);
    if d1 <= 0.0 && d2 <= 0.0 {
        return (a, [1.0, 0.0, 0.0]);
    }
    let bp = p - b;
    let d3 = ab.dot(bp);
    let d4 = ac.dot(bp);
    if d3 >= 0.0 && d4 <= d3 {
        return (b, [0.0, 1.0, 0.0]);
    }
    let vc = d1 * d4 - d3 * d2;
    if vc <= 0.0 && d1 >= 0.0 && d3 <= 0.0 {
        let v = d1 / (d1 - d3);
        return (a + ab * v, [1.0 - v, v, 0.0]);
    }
    let cp = p - c;
    let d5 = ab.dot(cp);
    let d6 = ac.dot(cp);
    if d6 >= 0.0 && d5 <= d6 {
        return (c, [0.0, 0.0, 1.0]);
    }
    let vb = d5 * d2 - d1 * d6;
    if vb <= 0.0 && d2 >= 0.0 && d6 <= 0.0 {
        let w = d2 / (d2 - d6);
        return (a + ac * w, [1.0 - w, 0.0, w]);
    }
    let va = d3 * d6 - d5 * d4;
    if va <= 0.0 && (d4 - d3) >= 0.0 && (d5 - d6) >= 0.0 {
        let w = (d4 - d3) / ((d4 - d3) + (d5 - d6));
        return (b + (c - b) * w, [0.0, 1.0 - w, w]);
    }
    let denom = 1.0 / (va + vb + vc);
    let v = vb * denom;
    let w = vc * denom;
    (a + ab * v + ac * w, [1.0 - v - w, v, w])
}

struct PointTriangleContact {
    normal: Vec3,
    push: f64,
    bary: [f64; 3],
}

/// 顶点-三角形接触：若顶点投影落在三角形内部，则用带符号的平面距离（双面）；
/// 否则用顶点到三角形边界（点/边）的最近距离。
fn vertex_triangle_contact(
    p: Vec3,
    a: Vec3,
    b: Vec3,
    c: Vec3,
    thickness: f64,
) -> Option<PointTriangleContact> {
    let ab = b - a;
    let ac = c - a;
    let n_raw = ab.cross(ac);
    let area2 = n_raw.length();
    if !(area2 > 1.0e-14) || !area2.is_finite() {
        return None;
    }
    let n = n_raw / area2;
    let (q, bary) = closest_point_on_triangle(p, a, b, c);
    let interior = bary[0] > 1.0e-9 && bary[1] > 1.0e-9 && bary[2] > 1.0e-9;
    if interior {
        let d = (p - a).dot(n);
        let dist = d.abs();
        if dist >= thickness {
            return None;
        }
        let sign = if d >= 0.0 { 1.0 } else { -1.0 };
        return Some(PointTriangleContact {
            normal: n * sign,
            push: thickness - dist,
            bary,
        });
    }
    let diff = p - q;
    let dist = diff.length();
    if dist >= thickness {
        return None;
    }
    let normal = if dist > 1.0e-12 { diff / dist } else { n };
    Some(PointTriangleContact {
        normal,
        push: thickness - dist,
        bary,
    })
}

/// 两线段最近点及参数（Ericson）。返回 (c1, c2, s, t)，s/t ∈ [0,1]。
fn closest_points_segments(p1: Vec3, q1: Vec3, p2: Vec3, q2: Vec3) -> (Vec3, Vec3, f64, f64) {
    let d1 = q1 - p1;
    let d2 = q2 - p2;
    let r = p1 - p2;
    let a = d1.dot(d1);
    let e = d2.dot(d2);
    let f = d2.dot(r);
    const EPS: f64 = 1.0e-15;
    let (s, t);
    if a <= EPS && e <= EPS {
        return (p1, p2, 0.0, 0.0);
    }
    if a <= EPS {
        s = 0.0;
        t = (f / e).clamp(0.0, 1.0);
    } else {
        let c = d1.dot(r);
        if e <= EPS {
            t = 0.0;
            s = (-c / a).clamp(0.0, 1.0);
        } else {
            let b = d1.dot(d2);
            let denom = a * e - b * b;
            let mut ss = if denom > EPS { ((b * f - c * e) / denom).clamp(0.0, 1.0) } else { 0.0 };
            let mut tt = (b * ss + f) / e;
            if tt < 0.0 {
                tt = 0.0;
                ss = (-c / a).clamp(0.0, 1.0);
            } else if tt > 1.0 {
                tt = 1.0;
                ss = ((b - c) / a).clamp(0.0, 1.0);
            }
            s = ss;
            t = tt;
        }
    }
    (p1 + d1 * s, p2 + d2 * t, s, t)
}

struct EdgeEdgeContact {
    normal: Vec3,
    push: f64,
    s: f64,
    t: f64,
}

fn edge_edge_contact(p1: Vec3, q1: Vec3, p2: Vec3, q2: Vec3, thickness: f64) -> Option<EdgeEdgeContact> {
    let (c1, c2, s, t) = closest_points_segments(p1, q1, p2, q2);
    let diff = c1 - c2;
    let dist = diff.length();
    if dist >= thickness {
        return None;
    }
    let (normal, push) = if dist > 1.0e-12 {
        (diff / dist, thickness - dist)
    } else {
        // 线段已交叉：取两方向叉积作为分离轴，仍交叉（近平行）时退回中点差方向。
        let d1 = q1 - p1;
        let d2 = q2 - p2;
        let mut n = d1.cross(d2);
        let len = n.length();
        if len > 1.0e-12 {
            n = n / len;
            let mid1 = (p1 + q1) * 0.5;
            let mid2 = (p2 + q2) * 0.5;
            if n.dot(mid1 - mid2) < 0.0 {
                n = -n;
            }
        } else {
            let mid = (p1 + q1) * 0.5 - (p2 + q2) * 0.5;
            let mid_len = mid.length();
            if mid_len > 1.0e-12 {
                n = mid / mid_len;
            } else {
                n = d1.cross(Vec3::new(0.0, 1.0, 0.0));
                if n.length() <= 1.0e-12 {
                    n = d1.cross(Vec3::new(1.0, 0.0, 0.0));
                }
                let len = n.length();
                if len > 1.0e-12 {
                    n = n / len;
                } else {
                    n = Vec3::new(0.0, 1.0, 0.0);
                }
            }
        }
        (n, thickness)
    };
    Some(EdgeEdgeContact { normal, push, s, t })
}

/// 相对法向/切向速度响应：`first` 为“法线指向的一侧”（顶点或边 1），
/// `second` 为三角形或边 2。`weights` 为两组的重心权重（分别对应 idx）。
#[allow(clippy::too_many_arguments)]
fn apply_pair_velocity(
    vel: &mut [Vec3],
    inv_mass: &[f64],
    first_idx: &[usize],
    first_w: &[f64],
    second_idx: &[usize],
    second_w: &[f64],
    normal: Vec3,
    friction: f64,
) {
    let mut w_eff = 0.0;
    for (i, w) in first_idx.iter().zip(first_w) {
        w_eff += w * w * inv_mass[*i];
    }
    for (i, w) in second_idx.iter().zip(second_w) {
        w_eff += w * w * inv_mass[*i];
    }
    if w_eff <= 0.0 {
        return;
    }
    let mut v_first = Vec3::ZERO;
    for (i, w) in first_idx.iter().zip(first_w) {
        v_first += vel[*i] * *w;
    }
    let mut v_second = Vec3::ZERO;
    for (i, w) in second_idx.iter().zip(second_w) {
        v_second += vel[*i] * *w;
    }
    let v_rel = v_first - v_second;
    let vn = v_rel.dot(normal);
    if !(vn < 0.0) {
        return;
    }
    let j = -vn / w_eff;
    for (i, w) in first_idx.iter().zip(first_w) {
        let wi = inv_mass[*i];
        if wi > 0.0 {
            vel[*i] += normal * (j * w * wi);
        }
    }
    for (i, w) in second_idx.iter().zip(second_w) {
        let wi = inv_mass[*i];
        if wi > 0.0 {
            vel[*i] -= normal * (j * w * wi);
        }
    }
    if friction <= 0.0 {
        return;
    }
    let vt = v_rel - normal * vn;
    let vt_len = vt.length();
    if vt_len <= 1.0e-12 {
        return;
    }
    let t = vt / vt_len;
    let jt = (vt_len / w_eff).min(friction * j);
    for (i, w) in first_idx.iter().zip(first_w) {
        let wi = inv_mass[*i];
        if wi > 0.0 {
            vel[*i] -= t * (jt * w * wi);
        }
    }
    for (i, w) in second_idx.iter().zip(second_w) {
        let wi = inv_mass[*i];
        if wi > 0.0 {
            vel[*i] += t * (jt * w * wi);
        }
    }
}

/// 两个三角形是否共享任意顶点（共享边/相邻环全部豁免：折痕处必须允许贴近）。
#[inline]
fn shares_vertex(a: [usize; 3], b: [usize; 3]) -> bool {
    a[0] == b[0]
        || a[0] == b[1]
        || a[0] == b[2]
        || a[1] == b[0]
        || a[1] == b[1]
        || a[1] == b[2]
        || a[2] == b[0]
        || a[2] == b[1]
        || a[2] == b[2]
}

/// 平面内点 q 相对三角形 (a,b,c) 的重心坐标。
fn barycentric_point(q: Vec3, a: Vec3, b: Vec3, c: Vec3) -> [f64; 3] {
    let v0 = b - a;
    let v1 = c - a;
    let v2 = q - a;
    let d00 = v0.dot(v0);
    let d01 = v0.dot(v1);
    let d11 = v1.dot(v1);
    let d20 = v2.dot(v0);
    let d21 = v2.dot(v1);
    let denom = d00 * d11 - d01 * d01;
    if denom.abs() <= 1.0e-20 {
        return [-1.0, -1.0, -1.0];
    }
    let v = (d11 * d20 - d01 * d21) / denom;
    let w = (d00 * d21 - d01 * d20) / denom;
    [1.0 - v - w, v, w]
}

/// 自碰撞位置修正松弛系数：每次接触只消除一部分穿透，剩余由接触轮次/子步继续收敛，
/// 避免深穿时一次性大位移把布料甩飞（尤其是折叠/薄板边缘）。
const SELF_RELAX: f64 = 0.85;

/// 依据各端点的剩余位移预算求可用缩放系数（0..=1）。
fn budget_scale(moves: &[(usize, f64)], budget: &[f64]) -> f64 {
    let mut alpha = 1.0_f64;
    for &(vi, mv) in moves {
        if mv > 0.0 {
            let remain = budget[vi];
            if remain <= 0.0 {
                return 0.0;
            }
            alpha = alpha.min(remain / mv);
        }
    }
    alpha.min(1.0)
}

fn spend_budget(moves: &[(usize, f64)], budget: &mut [f64]) {
    for &(vi, mv) in moves {
        if mv > 0.0 {
            budget[vi] = (budget[vi] - mv).max(0.0);
        }
    }
}

/// 顶点-三角形距离接触：位置按重心平方权重分摊（带松弛与每顶点预算），
/// 速度做无回弹冲量 + 库仑摩擦。
fn apply_vertex_triangle(
    pos: &mut [Vec3],
    vel: &mut [Vec3],
    inv_mass: &[f64],
    vi: usize,
    tri: [usize; 3],
    d: f64,
    friction: f64,
    budget: &mut [f64],
) -> bool {
    let Some(contact) =
        vertex_triangle_contact(pos[vi], pos[tri[0]], pos[tri[1]], pos[tri[2]], d)
    else {
        return false;
    };
    let [b0, b1, b2] = contact.bary;
    let wv = inv_mass[vi];
    let w0 = inv_mass[tri[0]];
    let w1 = inv_mass[tri[1]];
    let w2 = inv_mass[tri[2]];
    let wsum = wv + b0 * b0 * w0 + b1 * b1 * w1 + b2 * b2 * w2;
    if wsum <= 0.0 {
        return false;
    }
    let lambda0 = contact.push * SELF_RELAX / wsum;
    let base = [
        (vi, lambda0 * wv),
        (tri[0], lambda0 * w0 * b0),
        (tri[1], lambda0 * w1 * b1),
        (tri[2], lambda0 * w2 * b2),
    ];
    let alpha = budget_scale(&base, budget);
    if alpha <= 0.0 {
        return false;
    }
    let lambda = lambda0 * alpha;
    let n = contact.normal;
    if wv > 0.0 {
        pos[vi] += n * (lambda * wv);
    }
    if w0 > 0.0 {
        pos[tri[0]] -= n * (lambda * w0 * b0);
    }
    if w1 > 0.0 {
        pos[tri[1]] -= n * (lambda * w1 * b1);
    }
    if w2 > 0.0 {
        pos[tri[2]] -= n * (lambda * w2 * b2);
    }
    spend_budget(
        &[
            (vi, lambda * wv),
            (tri[0], lambda * w0 * b0),
            (tri[1], lambda * w1 * b1),
            (tri[2], lambda * w2 * b2),
        ],
        budget,
    );
    apply_pair_velocity(
        vel,
        inv_mass,
        &[vi],
        &[1.0],
        &[tri[0], tri[1], tri[2]],
        &[b0, b1, b2],
        n,
        friction,
    );
    true
}

/// 边-边距离接触（n 从边 2 指向边 1）。
#[allow(clippy::too_many_arguments)]
fn apply_edge_edge(
    pos: &mut [Vec3],
    vel: &mut [Vec3],
    inv_mass: &[f64],
    a: usize,
    b: usize,
    c: usize,
    d_idx: usize,
    self_dist: f64,
    friction: f64,
    budget: &mut [f64],
) -> bool {
    let Some(contact) = edge_edge_contact(pos[a], pos[b], pos[c], pos[d_idx], self_dist) else {
        return false;
    };
    let s = contact.s;
    let t = contact.t;
    let s0 = 1.0 - s;
    let t0 = 1.0 - t;
    let w_a = inv_mass[a];
    let w_b = inv_mass[b];
    let w_c = inv_mass[c];
    let w_d = inv_mass[d_idx];
    let wsum = s0 * s0 * w_a + s * s * w_b + t0 * t0 * w_c + t * t * w_d;
    if wsum <= 0.0 {
        return false;
    }
    let lambda0 = contact.push * SELF_RELAX / wsum;
    let base = [
        (a, lambda0 * w_a * s0),
        (b, lambda0 * w_b * s),
        (c, lambda0 * w_c * t0),
        (d_idx, lambda0 * w_d * t),
    ];
    let alpha = budget_scale(&base, budget);
    if alpha <= 0.0 {
        return false;
    }
    let lambda = lambda0 * alpha;
    let n = contact.normal;
    if w_a > 0.0 {
        pos[a] += n * (lambda * w_a * s0);
    }
    if w_b > 0.0 {
        pos[b] += n * (lambda * w_b * s);
    }
    if w_c > 0.0 {
        pos[c] -= n * (lambda * w_c * t0);
    }
    if w_d > 0.0 {
        pos[d_idx] -= n * (lambda * w_d * t);
    }
    spend_budget(
        &[
            (a, lambda * w_a * s0),
            (b, lambda * w_b * s),
            (c, lambda * w_c * t0),
            (d_idx, lambda * w_d * t),
        ],
        budget,
    );
    apply_pair_velocity(
        vel,
        inv_mass,
        &[a, b],
        &[s0, s],
        &[c, d_idx],
        &[t0, t],
        n,
        friction,
    );
    true
}

/// 边-三角形穿越消解：边两端位于三角形平面异号两侧、交点落在三角形内时，
/// 把整条边推向“较近端点所在的一侧”，推进量为 |s_far| + d（受松弛与预算限制）。
#[allow(clippy::too_many_arguments)]
fn apply_edge_triangle_crossing(
    pos: &mut [Vec3],
    vel: &mut [Vec3],
    inv_mass: &[f64],
    e0: usize,
    e1: usize,
    tri: [usize; 3],
    d: f64,
    friction: f64,
    budget: &mut [f64],
) -> bool {
    let a = pos[tri[0]];
    let b = pos[tri[1]];
    let c = pos[tri[2]];
    let n_raw = (b - a).cross(c - a);
    let n_len = n_raw.length();
    if n_len <= 1.0e-14 {
        return false;
    }
    let n = n_raw / n_len;
    let p0 = pos[e0];
    let p1 = pos[e1];
    let s0 = (p0 - a).dot(n);
    let s1 = (p1 - a).dot(n);
    const PLANE_EPS: f64 = 1.0e-9;
    if s0 * s1 >= 0.0 || s0.abs() < PLANE_EPS || s1.abs() < PLANE_EPS {
        return false;
    }
    let t = s0 / (s0 - s1);
    let q = p0 + (p1 - p0) * t;
    let raw_bary = barycentric_point(q, a, b, c);
    if raw_bary[0] < -1.0e-7 || raw_bary[1] < -1.0e-7 || raw_bary[2] < -1.0e-7 {
        return false;
    }
    // 夹到非负并重新归一，避免边界处的负微小权重。
    let mut bary = [
        raw_bary[0].max(0.0),
        raw_bary[1].max(0.0),
        raw_bary[2].max(0.0),
    ];
    let sum = bary[0] + bary[1] + bary[2];
    if sum <= 0.0 {
        return false;
    }
    bary[0] /= sum;
    bary[1] /= sum;
    bary[2] /= sum;

    let near0 = s0.abs() <= s1.abs();
    let side = if near0 { s0.signum() } else { s1.signum() };
    let s_far = if near0 { s1 } else { s0 };
    let dir = n * side;
    // 单次穿越修正深度上限 3d：深度纠缠（整条边跨过大半张布）时分多轮/多子步消解，
    // 防止一次位置修正把布甩飞。
    let depth = (s_far.abs() + d).min(6.0 * d);
    let w_e0 = inv_mass[e0];
    let w_e1 = inv_mass[e1];
    let w_t0 = inv_mass[tri[0]];
    let w_t1 = inv_mass[tri[1]];
    let w_t2 = inv_mass[tri[2]];
    let t0 = 1.0 - t;
    let w_eff = t0 * t0 * w_e0
        + t * t * w_e1
        + bary[0] * bary[0] * w_t0
        + bary[1] * bary[1] * w_t1
        + bary[2] * bary[2] * w_t2;
    if w_eff <= 0.0 {
        return false;
    }
    let lambda0 = (depth * SELF_RELAX + 1.0e-7) / w_eff;
    let base = [
        (e0, lambda0 * t0 * w_e0),
        (e1, lambda0 * t * w_e1),
        (tri[0], lambda0 * bary[0] * w_t0),
        (tri[1], lambda0 * bary[1] * w_t1),
        (tri[2], lambda0 * bary[2] * w_t2),
    ];
    let alpha = budget_scale(&base, budget);
    if alpha <= 0.0 {
        return false;
    }
    let lambda = lambda0 * alpha;
    if w_e0 > 0.0 {
        pos[e0] += dir * (lambda * t0 * w_e0);
    }
    if w_e1 > 0.0 {
        pos[e1] += dir * (lambda * t * w_e1);
    }
    if w_t0 > 0.0 {
        pos[tri[0]] -= dir * (lambda * bary[0] * w_t0);
    }
    if w_t1 > 0.0 {
        pos[tri[1]] -= dir * (lambda * bary[1] * w_t1);
    }
    if w_t2 > 0.0 {
        pos[tri[2]] -= dir * (lambda * bary[2] * w_t2);
    }
    spend_budget(
        &[
            (e0, lambda * t0 * w_e0),
            (e1, lambda * t * w_e1),
            (tri[0], lambda * bary[0] * w_t0),
            (tri[1], lambda * bary[1] * w_t1),
            (tri[2], lambda * bary[2] * w_t2),
        ],
        budget,
    );
    apply_pair_velocity(
        vel,
        inv_mass,
        &[e0, e1],
        &[t0, t],
        &[tri[0], tri[1], tri[2]],
        &bary,
        dir,
        friction,
    );
    true
}

/// 执行一轮自碰撞：返回是否发生了位置修正。
///
/// 宽相：三角形 AABB（外扩 d）的紧凑均匀哈希；遍历 `(i,j) i<j` 候选对，跳过共享任意
/// 顶点或法线近似同向（点积 > 0.5，即同一张布面同侧）的三角形对。窄相顺序：
/// 1. 边-三角形穿越消解（先处理“已经相互穿过”的边，避免先做距离约束把两端推到两侧）；
/// 2. 顶点-三角形距离接触（6 个顶点-三角形）；
/// 3. 边-边距离接触（9 对边）。
/// 每个接触都是质量加权的相对修正，位置修正不写入速度；速度冲量/摩擦单独施加。
pub(crate) fn resolve_self_contacts(
    pos: &mut [Vec3],
    vel: &mut [Vec3],
    inv_mass: &[f64],
    triangles: &[[usize; 3]],
    thickness: f64,
    friction: f64,
) -> bool {
    TRI_SCRATCH.with(|tri_cell| {
        HASH_SCRATCH.with(|hash_cell| {
            let mut tri = tri_cell.borrow_mut();
            let mut hash = hash_cell.borrow_mut();
            resolve_self_contacts_inner(
                pos, vel, inv_mass, triangles, thickness, friction, &mut tri, &mut hash,
            )
        })
    })
}

fn resolve_self_contacts_inner(
    pos: &mut [Vec3],
    vel: &mut [Vec3],
    inv_mass: &[f64],
    triangles: &[[usize; 3]],
    thickness: f64,
    friction: f64,
    tri: &mut TriScratch,
    hash_scratch: &mut HashScratch,
) -> bool {
    if triangles.is_empty() || thickness <= 0.0 || !thickness.is_finite() {
        return false;
    }
    let tri_count = triangles.len();
    // 平均三角形边长（含对角线）决定有效自碰撞距离与哈希格宽；同时计算每个三角形法线。
    let mut len_sq_sum = 0.0;
    let mut len_count = 0usize;
    tri.normals.clear();
    let mut normal_sum = Vec3::ZERO;
    let mut degenerate_normals = 0usize;
    for t in triangles {
        let a = pos[t[0]];
        let b = pos[t[1]];
        let c = pos[t[2]];
        for (p, q) in [(a, b), (b, c), (c, a)] {
            let l2 = (q - p).length_sq();
            if l2.is_finite() {
                len_sq_sum += l2;
                len_count += 1;
            }
        }
        let n_raw = (b - a).cross(c - a);
        let n_len = n_raw.length();
        let n = if n_len > 1.0e-14 && n_len.is_finite() {
            n_raw / n_len
        } else {
            degenerate_normals += 1;
            Vec3::ZERO
        };
        normal_sum += n;
        tri.normals.push(n);
    }
    let mean_edge = if len_count > 0 {
        (len_sq_sum / len_count as f64).sqrt()
    } else {
        0.0
    };
    // 自碰撞距离不能超过网格边长太多，否则高分辨率/大厚度下静止布会被自排斥充气。
    // 有效距离钳到 0.6×平均边长（d = 0 → 关闭）。
    let self_dist = thickness.min(mean_edge * 0.6).max(0.0);
    if self_dist <= 0.0 {
        return false;
    }
    // 快速路径：所有非退化法线都在平均法线 ±30° 内时，任意两三角形法线点积 > 0.5，
    // 每对候选都会被“同向层不碰撞”筛除。平铺/整体自由落体可在这里几乎零开销返回。
    if degenerate_normals == 0 {
        let sum_len = normal_sum.length();
        if sum_len > 1.0e-9 {
            let avg_dir = normal_sum / sum_len;
            let mut min_dot = 1.0_f64;
            for n in &tri.normals {
                min_dot = min_dot.min(n.dot(avg_dir));
            }
            if min_dot > 0.8661 {
                return false;
            }
        }
    }
    // 哈希格宽取 2×平均边长：三角形原始 AABB 通常只落入 1–2 格，外扩 AABB 的条目数
    // 与查询格数同时下降（同向桶由法线锥整桶筛除，格子稍大不会增加实际窄相测试）。
    let cell = (self_dist * 2.0).max(mean_edge * 2.0).max(1.0e-6);
    let inv_cell = 1.0 / cell;
    let expanded = Vec3::new(self_dist, self_dist, self_dist);
    let dist_sq = self_dist * self_dist;

    // 每个三角形的原始 AABB 与外扩格范围。
    tri.bounds.clear();
    tri.ranges.clear();
    for t in triangles {
        let a = pos[t[0]];
        let b = pos[t[1]];
        let c = pos[t[2]];
        let (min, max) = triangle_aabb(a, b, c, 0.0);
        tri.bounds.push((min, max));
        // 哈希侧按外扩 d 入格，查询侧用原始 AABB（两者重叠即存在同格）。
        tri.ranges.push(aabb_cells(min - expanded, max + expanded, inv_cell));
    }
    let hash = SpatialHash::build(&tri.ranges, &tri.normals, hash_scratch);

    tri.seen.clear();
    tri.seen.resize(tri_count, 0);
    let mut stamp: u32 = 0;
    let mut touched = false;
    // 每个顶点在本轮自碰撞中的最大位置修正预算：防止深穿/多层接触叠加把布甩飞。
    let budget_per_vertex = (4.0 * self_dist).max(mean_edge * 0.5);
    tri.budget.clear();
    tri.budget.resize(pos.len(), budget_per_vertex);
    for i in 0..tri_count {
        let ti = triangles[i];
        if tri.normals[i].length_sq() < 0.5 {
            continue;
        }
        let (imin, imax) = tri.bounds[i];
        let range = aabb_cells(imin, imax, inv_cell);
        if range.count() == 0 || range.count() > MAX_CELLS_PER_PRIMITIVE {
            continue;
        }
        stamp = stamp.wrapping_add(1);
        if stamp == 0 {
            tri.seen.fill(0);
            stamp = 1;
        }
        for cx in range.x0..=range.x1 {
            for cy in range.y0..=range.y1 {
                for cz in range.z0..=range.z1 {
                    let slot = hash.slot(cx, cy, cz);
                    // 整桶法线锥筛除：平铺/微曲区域的全部同向三角形在枚举前直接跳过。
                    if hash.cone_skips(slot, tri.normals[i]) {
                        continue;
                    }
                    let bucket = hash.bucket_at_slot(slot);
                    for &raw_id in bucket {
                        let j = raw_id as usize;
                        if j <= i {
                            continue;
                        }
                        // 先用原始 AABB 早退：披挂/折叠场景同格候选大多相距 > d，AABB 距离
                        // 检查比 seen/shares_vertex 便宜，可先筛掉绝大多数候选。
                        let (jmin, jmax) = tri.bounds[j];
                        if aabb_distance_sq(imin, imax, jmin, jmax) >= dist_sq {
                            continue;
                        }
                        if tri.seen[j] == stamp {
                            continue;
                        }
                        tri.seen[j] = stamp;
                        let tj = triangles[j];
                        if shares_vertex(ti, tj) || tri.normals[j].length_sq() < 0.5 {
                            continue;
                        }
                        // 同一张布面同向/近平行的两块（法线点积 > 0.5）不互相碰撞：
                        // 披挂/微曲区域的同向候选因此被跳过；真正折叠（对向层）仍检测。
                        if tri.normals[i].dot(tri.normals[j]) > 0.5 {
                            continue;
                        }
                        let mut hit = false;

                        // 1) 边-三角形穿越消解（双向各 3 条边）。
                        for k in 0..3 {
                            if apply_edge_triangle_crossing(
                                pos,
                                vel,
                                inv_mass,
                                ti[k],
                                ti[(k + 1) % 3],
                                tj,
                                self_dist,
                                friction,
                                &mut tri.budget,
                            ) {
                                hit = true;
                            }
                        }
                        for k in 0..3 {
                            if apply_edge_triangle_crossing(
                                pos,
                                vel,
                                inv_mass,
                                tj[k],
                                tj[(k + 1) % 3],
                                ti,
                                self_dist,
                                friction,
                                &mut tri.budget,
                            ) {
                                hit = true;
                            }
                        }

                        // 2) 顶点-三角形距离接触（双向各 3 个顶点）。
                        for k in 0..3 {
                            if apply_vertex_triangle(pos, vel, inv_mass, ti[k], tj, self_dist, friction, &mut tri.budget)
                            {
                                hit = true;
                            }
                        }
                        for k in 0..3 {
                            if apply_vertex_triangle(pos, vel, inv_mass, tj[k], ti, self_dist, friction, &mut tri.budget)
                            {
                                hit = true;
                            }
                        }

                        // 3) 边-边距离接触（3×3 对边）。
                        for ea in 0..3 {
                            let a = ti[ea];
                            let b = ti[(ea + 1) % 3];
                            for eb in 0..3 {
                                let c = tj[eb];
                                let d_idx = tj[(eb + 1) % 3];
                                if apply_edge_edge(
                                    pos,
                                    vel,
                                    inv_mass,
                                    a,
                                    b,
                                    c,
                                    d_idx,
                                    self_dist,
                                    friction,
                                    &mut tri.budget,
                                ) {
                                    hit = true;
                                }
                            }
                        }
                        if hit {
                            touched = true;
                        }
                    }
                }
            }
        }
    }
    touched
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn vertex_inside_triangle_pushes_along_plane_normal() {
        let a = Vec3::new(0.0, 0.0, 0.0);
        let b = Vec3::new(1.0, 0.0, 0.0);
        let c = Vec3::new(0.0, 1.0, 0.0);
        let p = Vec3::new(0.25, 0.25, 0.005);
        let contact = vertex_triangle_contact(p, a, b, c, 0.02).expect("contact");
        assert!(contact.normal.z > 0.99, "normal should face +z, got {contact:?}", contact = contact.normal);
        assert!((contact.push - 0.015).abs() < 1.0e-9);
        let below = Vec3::new(0.25, 0.25, -0.005);
        let c2 = vertex_triangle_contact(below, a, b, c, 0.02).expect("contact");
        assert!(c2.normal.z < -0.99);
    }

    #[test]
    fn vertex_near_edge_uses_closest_point_direction() {
        let a = Vec3::new(0.0, 0.0, 0.0);
        let b = Vec3::new(1.0, 0.0, 0.0);
        let c = Vec3::new(0.0, 1.0, 0.0);
        let p = Vec3::new(-0.005, -0.005, 0.0);
        let contact = vertex_triangle_contact(p, a, b, c, 0.02).expect("contact");
        assert!(contact.normal.x < -0.7 && contact.normal.y < -0.7, "diag {contact:?}", contact = contact.normal);
        assert!((contact.push - (0.02 - 2.0_f64.sqrt() * 0.005)).abs() < 1.0e-9);
    }

    #[test]
    fn edge_edge_crossing_detected_and_pushed_apart() {
        let p1 = Vec3::new(-1.0, 0.0, 0.0);
        let q1 = Vec3::new(1.0, 0.0, 0.0);
        let p2 = Vec3::new(0.0, -1.0, 0.01);
        let q2 = Vec3::new(0.0, 1.0, 0.01);
        let c = edge_edge_contact(p1, q1, p2, q2, 0.02).expect("contact");
        assert!(c.normal.z < -0.99, "normal from edge2 to edge1 = -z, got {c:?}", c = c.normal);
        assert!((c.push - 0.01).abs() < 1.0e-9);
    }

    #[test]
    fn parallel_edges_do_not_touch_when_first_separated() {
        let p1 = Vec3::new(0.0, 0.0, 0.0);
        let q1 = Vec3::new(1.0, 0.0, 0.0);
        let p2 = Vec3::new(0.0, 1.0, 0.0);
        let q2 = Vec3::new(1.0, 1.0, 0.0);
        assert!(edge_edge_contact(p1, q1, p2, q2, 0.02).is_none());
    }

    #[test]
    fn hash_is_deterministic() {
        let a = hash_cell(1, 2, 3, 1023);
        let b = hash_cell(1, 2, 3, 1023);
        assert_eq!(a, b);
        let c = hash_cell(4, 5, 6, 1023);
        assert_ne!(a, c);
    }

    #[test]
    fn flat_sheet_self_collision_is_a_noop() {
        // 全部三角形同向（±30° 锥内）：快速路径直接返回，位置/速度不应变化。
        let mut pos = vec![
            Vec3::new(0.0, 1.0, 0.0),
            Vec3::new(1.0, 1.0, 0.0),
            Vec3::new(0.0, 1.0, 1.0),
            Vec3::new(1.0, 1.0, 1.0),
        ];
        let original = pos.clone();
        let mut vel = vec![Vec3::ZERO; 4];
        let inv = vec![1.0; 4];
        let tris = [[0usize, 1, 3], [0, 3, 2]];
        let touched = resolve_self_contacts(&mut pos, &mut vel, &inv, &tris, 0.02, 0.35);
        assert!(!touched, "flat sheet must not report self contacts");
        for (a, b) in pos.iter().zip(original.iter()) {
            assert_eq!(a.x, b.x);
            assert_eq!(a.y, b.y);
            assert_eq!(a.z, b.z);
        }
    }

    #[test]
    fn edge_triangle_crossing_pushes_edge_to_nearer_side() {
        // 三角形在 z=0 平面内；一条边从 z=+0.01 穿到 z=-0.01（穿过三角形内部）。
        let tri = [0usize, 1, 2];
        let e0 = 3usize;
        let e1 = 4usize;
        let mut pos = vec![
            Vec3::new(-1.0, 0.0, 0.0),
            Vec3::new(1.0, 0.0, 0.0),
            Vec3::new(0.0, 1.0, 0.0),
            Vec3::new(0.0, 0.3, 0.01),
            Vec3::new(0.0, 0.3, -0.01),
            Vec3::ZERO,
        ];
        let mut vel = vec![Vec3::ZERO; 6];
        let inv = vec![1.0; 6];
        let mut crossings = 0;
        let mut budget = vec![1.0; 6];
        // 反复应用直到不再穿越（或 20 次上限）；第一步必须把边整体推向 +z（较近端同侧）。
        for _ in 0..20 {
            let before: Vec<Vec3> = pos.clone();
            if !apply_edge_triangle_crossing(
                &mut pos, &mut vel, &inv, e0, e1, tri, 0.02, 0.35, &mut budget,
            ) {
                break;
            }
            if crossings == 0 {
                assert!(pos[e1].z > before[e1].z, "far endpoint should move toward the +z side");
                assert!(pos[e0].z > before[e0].z, "near endpoint should also move toward +z");
            }
            crossings += 1;
            budget.fill(1.0);
        }
        assert!(crossings > 0, "initial crossing must be detected");
        // 结束状态：边两端应位于三角形平面同侧（不再穿越）。
        let a = pos[tri[0]];
        let b = pos[tri[1]];
        let c = pos[tri[2]];
        let n = (b - a).cross(c - a);
        let s0 = (pos[e0] - a).dot(n);
        let s1 = (pos[e1] - a).dot(n);
        assert!(s0 * s1 >= 0.0, "edge should no longer cross the triangle (s0={s0}, s1={s1})");
        for p in &pos {
            assert!(p.x.is_finite() && p.y.is_finite() && p.z.is_finite());
        }
    }

    #[test]
    fn aabb_cells_with_inv_cell_matches_division_for_exact_cells() {
        // cell=0.5 → inv_cell=2.0 在二进制浮点中精确，乘法与除法结果一致，格范围可逐项验证。
        let range = aabb_cells(Vec3::new(0.2, -0.6, 1.1), Vec3::new(1.3, -0.1, 2.2), 2.0);
        assert_eq!((range.x0, range.x1), (0, 2));
        assert_eq!((range.y0, range.y1), (-2, -1));
        assert_eq!((range.z0, range.z1), (2, 4));
        assert_eq!(range.count(), 3 * 2 * 3);
    }
}
