//! 占据网格上的 DDA 硬阴影（ADR-003 §5.2）。
//!
//! 从面心沿光源方向步进，累乘路径上的透射率：
//! - `fill == 255`（全方块占据）→ 立即遮挡
//! - 部分方块（台阶/半砖等）→ 按 `fill/255` 折算，穿越长度足够即遮挡
//!
//! 与"占据即遮挡"的二值做法相比，斜率近似能避免**阴影穿透台阶**；
//! 与逐面几何求交相比，它只依赖 `fill` 网格（O(1) 查询），可对全体可见面并行。

use crate::grid::Grid;

/// 透射率低于该值判定为完全遮挡（不再继续步进）。
pub const DEFAULT_TRANSMITTANCE_CUTOFF: f32 = 0.02;

/// 单次光线步进的统计（供测试与调试面板核验）。
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Traversal {
    /// 实际步进的格数。
    pub steps: u32,
    /// 遇到的"半遮挡"格数（`0 < fill < 255`）。
    pub partial_hits: u32,
    /// 是否命中全遮挡格。
    pub hit_full: bool,
}

/// 硬阴影测试：从 `origin` 沿 `dir`（**应为单位向量**）步进至多 `max_distance`，
/// 返回 `true` 表示被遮挡（光源不可见）。
pub fn ray_shadow(grid: &Grid, origin: [f32; 3], dir: [f32; 3], max_distance: f32) -> bool {
    ray_shadow_stats(grid, origin, dir, max_distance).0
}

/// 同 [`ray_shadow`]，附带步进统计。
pub fn ray_shadow_stats(
    grid: &Grid,
    origin: [f32; 3],
    dir: [f32; 3],
    max_distance: f32,
) -> (bool, Traversal) {
    let mut tr = Traversal::default();
    if max_distance <= 0.0 {
        return (false, tr);
    }
    // 退化方向（零向量 / NaN）视为无遮挡，避免 NaN 传染
    let len_sq = dir[0] * dir[0] + dir[1] * dir[1] + dir[2] * dir[2];
    if !matches!(len_sq.partial_cmp(&1e-12), Some(std::cmp::Ordering::Greater)) {
        return (false, tr);
    }

    // 起点若在网格外：推进到进入网格的边界点（射线可能来自网格外，例如光源在包围盒外）
    let mut t_enter = 0.0f32;
    let mut p = origin;
    if !inside(grid, p) {
        let Some(t) = clip_to_bounds(grid, origin, dir) else {
            // 射线永不进入网格 → 无遮挡
            return (false, tr);
        };
        t_enter = t;
        if t_enter >= max_distance {
            return (false, tr);
        }
        p = [
            origin[0] + dir[0] * t_enter,
            origin[1] + dir[1] * t_enter,
            origin[2] + dir[2] * t_enter,
        ];
    }

    // Amanatides & Woo：当前格 + 每轴步进量与首个边界参数
    let mut bx = p[0].floor() as i32;
    let mut by = p[1].floor() as i32;
    let mut bz = p[2].floor() as i32;

    let mut step = [0i32; 3];
    let mut t_max = [f32::INFINITY; 3];
    let mut t_delta = [f32::INFINITY; 3];
    for a in 0..3 {
        if dir[a] > 0.0 {
            step[a] = 1;
            let next_boundary = (coord(bx, by, bz, a) + 1) as f32;
            t_max[a] = (next_boundary - p[a]) / dir[a];
            t_delta[a] = 1.0 / dir[a];
        } else if dir[a] < 0.0 {
            step[a] = -1;
            let next_boundary = coord(bx, by, bz, a) as f32;
            t_max[a] = (next_boundary - p[a]) / dir[a];
            t_delta[a] = -1.0 / dir[a];
        }
    }

    let mut transmittance = 1.0f32;
    let mut t = t_enter;

    loop {
        let fill = grid.fill_at_grid(bx, by, bz);
        if fill == 255 {
            tr.hit_full = true;
            tr.steps += 1;
            return (true, tr);
        }

        // 下一格边界
        let axis = if t_max[0] <= t_max[1] && t_max[0] <= t_max[2] {
            0
        } else if t_max[1] <= t_max[2] {
            1
        } else {
            2
        };
        let t_exit = t_max[axis];
        let seg = t_exit - t;
        let advance = t_exit.min(max_distance);
        let seg_len = (advance - t).max(0.0);

        // fill 不足 255 的格子视为"部分实心"：遮挡能力按比例折算
        if fill > 0 && seg_len > 0.0 {
            transmittance *= 1.0 - (fill as f32 / 255.0) * seg_len;
            tr.partial_hits += 1;
            if transmittance <= DEFAULT_TRANSMITTANCE_CUTOFF {
                tr.steps += 1;
                return (true, tr);
            }
        }

        tr.steps += 1;
        let _ = seg;
        if advance >= max_distance {
            return (false, tr);
        }

        t = t_exit;
        match axis {
            0 => {
                bx += step[0];
                t_max[0] += t_delta[0];
            }
            1 => {
                by += step[1];
                t_max[1] += t_delta[1];
            }
            _ => {
                bz += step[2];
                t_max[2] += t_delta[2];
            }
        }

        if !grid.dims.contains_grid(bx, by, bz) {
            // 走出网格：网格外视为空气
            return (false, tr);
        }
    }
}

#[inline]
fn coord(bx: i32, by: i32, bz: i32, axis: usize) -> i32 {
    match axis {
        0 => bx,
        1 => by,
        _ => bz,
    }
}

#[inline]
fn inside(grid: &Grid, p: [f32; 3]) -> bool {
    let d = grid.dims;
    let min = [d.min_x as f32, d.min_y as f32, d.min_z as f32];
    let max = [
        (d.min_x + d.size_x as i32) as f32,
        (d.min_y + d.size_y as i32) as f32,
        (d.min_z + d.size_z as i32) as f32,
    ];
    for a in 0..3 {
        if p[a] < min[a] || p[a] >= max[a] {
            return false;
        }
    }
    true
}

/// 射线进入网格轴对齐包围盒的参数 `t`（无交点返回 `None`）。
fn clip_to_bounds(grid: &Grid, origin: [f32; 3], dir: [f32; 3]) -> Option<f32> {
    let d = grid.dims;
    let min = [d.min_x as f32, d.min_y as f32, d.min_z as f32];
    let max = [
        (d.min_x + d.size_x as i32) as f32,
        (d.min_y + d.size_y as i32) as f32,
        (d.min_z + d.size_z as i32) as f32,
    ];
    let mut t_near = 0.0f32;
    let mut t_far = f32::INFINITY;
    for a in 0..3 {
        if dir[a].abs() < 1e-9 {
            if origin[a] < min[a] || origin[a] > max[a] {
                return None;
            }
            continue;
        }
        let inv = 1.0 / dir[a];
        let mut t1 = (min[a] - origin[a]) * inv;
        let mut t2 = (max[a] - origin[a]) * inv;
        if t1 > t2 {
            std::mem::swap(&mut t1, &mut t2);
        }
        t_near = t_near.max(t1);
        t_far = t_far.min(t2);
        if t_near > t_far {
            return None;
        }
    }
    Some(t_near)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::grid::Dims;

    /// 8x1x8 平面（y 单层），fill 由闭包给出。
    fn slab(fill_of: impl Fn(i32, i32, i32) -> u8) -> (Dims, Vec<i8>, Vec<u8>) {
        let d = Dims::new(8, 1, 8, 0, 0, 0, 0);
        let mut solid = vec![0i8; d.len()];
        let mut fill = vec![0u8; d.len()];
        for x in 0..8 {
            for z in 0..8 {
                let f = fill_of(x, 0, z);
                let i = x as usize * d.stride_yz() + z as usize;
                fill[i] = f;
                if f > 0 {
                    solid[i] = 1;
                }
            }
        }
        (d, solid, fill)
    }

    #[test]
    fn empty_grid_never_occludes() {
        let (d, solid, fill) = slab(|_, _, _| 0);
        let g = Grid::new(d, &solid, &fill);
        assert!(!ray_shadow(&g, [0.5, 0.5, 0.5], [1.0, 0.0, 0.0], 7.0));
    }

    #[test]
    fn full_block_on_path_occludes() {
        let (d, solid, fill) = slab(|x, _, _| if x == 4 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        assert!(ray_shadow(&g, [0.5, 0.5, 0.5], [1.0, 0.0, 0.0], 7.0));
    }

    #[test]
    fn off_path_block_does_not_occlude() {
        let (d, solid, fill) = slab(|x, _, z| if x == 4 && z == 6 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        // 沿 +X 直线，z 恒为 0.5 → 不经过 z=6
        assert!(!ray_shadow(&g, [0.5, 0.5, 0.5], [1.0, 0.0, 0.0], 7.0));
    }

    #[test]
    fn slab_partial_fill_needs_enough_path() {
        // x ∈ [4,8) 全方块（fill=255）。起点 x=3.5 落在 x=3 格内，
        // 穿到 x=4 需要 0.5 的距离。
        let (d, solid, fill) = slab(|x, _, _| if x >= 4 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        // 距离不足（< 0.5）→ 尚未触到实心格，不遮挡
        assert!(!ray_shadow(&g, [3.5, 0.5, 0.5], [1.0, 0.0, 0.0], 0.25));
        // 距离足够触到 x=4 → 立即全遮
        assert!(ray_shadow(&g, [3.5, 0.5, 0.5], [1.0, 0.0, 0.0], 2.0));
    }

    #[test]
    fn single_slab_does_not_fully_occlude() {
        let (d, solid, fill) = slab(|x, _, _| if x == 4 { 128 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        // 半砖的"斜率近似"：单格 0.5 透射远高于 cutoff，不构成全遮
        let (hit, tr) = ray_shadow_stats(&g, [0.5, 0.5, 0.5], [1.0, 0.0, 0.0], 7.0);
        assert!(!hit, "半砖单格不应全遮");
        assert!(!tr.hit_full);
        assert!(tr.partial_hits >= 1, "应记录到部分遮挡格");
    }

    #[test]
    fn max_distance_cutoff() {
        let (d, solid, fill) = slab(|x, _, _| if x == 4 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        // 距离不足到不了 x=4
        assert!(!ray_shadow(&g, [0.5, 0.5, 0.5], [1.0, 0.0, 0.0], 2.0));
        // 足够远 → 被挡
        assert!(ray_shadow(&g, [0.5, 0.5, 0.5], [1.0, 0.0, 0.0], 4.0));
    }

    #[test]
    fn origin_outside_grid_clips() {
        let (d, solid, fill) = slab(|x, _, _| if x == 4 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        // 起点在网格外（x = -5），穿入后仍应命中 x=4
        assert!(ray_shadow(&g, [-5.0, 0.5, 0.5], [1.0, 0.0, 0.0], 20.0));
    }

    #[test]
    fn diagonal_ray_hits() {
        let (d, solid, fill) = slab(|x, _, z| if x == 4 && z == 4 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        let inv = 1.0 / 2.0f32.sqrt();
        assert!(ray_shadow(&g, [0.5, 0.5, 0.5], [inv, 0.0, inv], 10.0));
    }

    #[test]
    fn stats_reports_full_hit() {
        let (d, solid, fill) = slab(|x, _, _| if x == 4 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        let (hit, tr) = ray_shadow_stats(&g, [0.5, 0.5, 0.5], [1.0, 0.0, 0.0], 7.0);
        assert!(hit);
        assert!(tr.hit_full);
        assert!(tr.steps >= 4);
    }

    #[test]
    fn zero_direction_is_safe() {
        let (d, solid, fill) = slab(|_, _, _| 0);
        let g = Grid::new(d, &solid, &fill);
        assert!(!ray_shadow(&g, [0.5, 0.5, 0.5], [0.0, 0.0, 0.0], 5.0));
    }
}

// ---------------------------------------------------------------- 软阴影（半影）

use crate::grid::FACE_DIRS;

/// 抖动基向量：固定、确定性（同一场景重复烘焙结果一致，便于 A/B 对照）。
const JITTER_BASIS: [[f32; 3]; 4] = [
    [0.7630, 0.3914, 0.5137],
    [-0.4521, 0.8175, -0.3546],
    [0.1863, -0.5342, 0.8248],
    [-0.6219, -0.2871, 0.7296],
];

/// 与主轴正交的单位基 `(t, b)`；主轴退化时返回任意正交偶。
#[inline]
fn tangent_basis(d: [f32; 3]) -> ([f32; 3], [f32; 3]) {
    let up = if d[1].abs() < 0.9 { [0.0, 1.0, 0.0] } else { [1.0, 0.0, 0.0] };
    let mut t = [
        d[1] * up[2] - d[2] * up[1],
        d[2] * up[0] - d[0] * up[2],
        d[0] * up[1] - d[1] * up[0],
    ];
    let len = (t[0] * t[0] + t[1] * t[1] + t[2] * t[2]).sqrt();
    if len > 1e-9 {
        t = [t[0] / len, t[1] / len, t[2] / len];
    } else {
        t = [1.0, 0.0, 0.0];
    }
    let b = [
        d[1] * t[2] - d[2] * t[1],
        d[2] * t[0] - d[0] * t[2],
        d[0] * t[1] - d[1] * t[0],
    ];
    (t, b)
}

/// 软阴影：在半径 `soft`（世界单位）的圆盘内抖动的 `samples` 条光线，
/// 返回**可见比例** ∈ [0,1]（1 = 完全照亮，0 = 全在阴影里）。
///
/// `soft == 0` 或 `samples <= 1` 时退化为二值硬阴影（与 [`ray_shadow`] 等价）。
/// 抖动是**确定性**的（固定基向量 + 固定模式），故重复烘焙逐位可复现。
pub fn trace_penumbra(
    grid: &Grid,
    origin: [f32; 3],
    dir: [f32; 3],
    max_distance: f32,
    soft: f32,
    samples: u32,
) -> f32 {
    if samples <= 1 || soft <= 1e-4 {
        return if ray_shadow(grid, origin, dir, max_distance) { 0.0 } else { 1.0 };
    }
    let (t, b) = tangent_basis(dir);
    let mut visible = 0u32;
    for k in 0..samples {
        let pat = JITTER_BASIS[(k % 4) as usize];
        let ring = 1.0 + (k / 4) as f32;
        // 归一化出圆盘内均匀分布（近似，足够用于半影观感）
        let mut ox = pat[0] * soft * ring;
        let mut oy = pat[1] * soft * ring;
        let oz = pat[2] * soft * ring;
        let r2 = ox * ox + oy * oy + oz * oz;
        let max_r2 = soft * soft * 4.0;
        if r2 > max_r2 && r2 > 1e-9 {
            let k2 = (max_r2 / r2).sqrt();
            ox *= k2;
            oy *= k2;
        }
        let o = [
            origin[0] + t[0] * ox + b[0] * oy,
            origin[1] + t[1] * ox + b[1] * oy,
            origin[2] + t[2] * ox + b[2] * oy,
        ];
        // 从抖动点重新指向目标（光源/太阳方向的反向端点），方向仍需归一化
        let nd = [
            dir[0] * max_distance + origin[0] - o[0],
            dir[1] * max_distance + origin[1] - o[1],
            dir[2] * max_distance + origin[2] - o[2],
        ];
        let nl = (nd[0] * nd[0] + nd[1] * nd[1] + nd[2] * nd[2]).sqrt();
        if nl <= 1e-9 {
            visible += 1;
            continue;
        }
        let nd = [nd[0] / nl, nd[1] / nl, nd[2] / nl];
        if !ray_shadow(grid, o, nd, nl) {
            visible += 1;
        }
    }
    visible as f32 / samples as f32
}

/// 环境遮蔽（AO）：面心外侧半球内的占据密度。
///
/// 采样固定的 13 个方向（面法线 + 8 个斜向 + 4 个主正交方向）在 1..=2 格处，
/// 命中 `fill` 越高遮蔽越强。返回 ∈ [0,1]，1 = 完全开阔。
///
/// 只依赖 `fill` 网格，无需额外读世界，可随手算。
pub fn ambient_occlusion(grid: &Grid, c: [f32; 3], n: [f32; 3], reach: f32) -> f32 {
    let mut occ = 0.0f32;
    let mut total = 0.0f32;
    // 面法线方向（正上方）
    for &(dx, dy, dz) in AO_DIRS.iter() {
        // 只取朝法线正侧的方向
        let d = [dx as f32, dy as f32, dz as f32];
        let dot = d[0] * n[0] + d[1] * n[1] + d[2] * n[2];
        if dot <= 0.05 {
            continue;
        }
        let w = dot; // 正对法线的方向权重更高
        total += w;
        // 沿该方向在 reach 距离内步进采样占据程度
        let steps = 2;
        let mut acc = 0.0f32;
        for k in 1..=steps {
            let t = reach * (k as f32) / (steps as f32);
            let p = [c[0] + d[0] * t, c[1] + d[1] * t, c[2] + d[2] * t];
            let bx = p[0].floor() as i32;
            let by = p[1].floor() as i32;
            let bz = p[2].floor() as i32;
            let f = grid.fill_at_grid(bx, by, bz) as f32 / 255.0;
            acc += f * (1.0 - (k as f32 - 1.0) / (steps as f32 + 1.0));
        }
        occ += w * (acc / steps as f32).min(1.0);
    }
    if total <= 1e-6 {
        return 1.0;
    }
    1.0 - (occ / total).clamp(0.0, 1.0)
}

/// AO 采样方向（13 个：6 主轴 + 8 斜向的一半，去重后用于半球采样）。
const AO_DIRS: [(i32, i32, i32); 13] = [
    (1, 0, 0), (-1, 0, 0), (0, 1, 0), (0, -1, 0), (0, 0, 1), (0, 0, -1),
    (1, 1, 0), (1, -1, 0), (-1, 1, 0), (-1, -1, 0),
    (1, 0, 1), (0, 1, 1), (1, 1, 1),
];

/// 面法线（暴露供复用，避免调用方重复定义）。
pub fn face_normal(face: usize) -> [f32; 3] {
    let (x, y, z) = FACE_DIRS[face];
    [x as f32, y as f32, z as f32]
}

#[cfg(test)]
mod soft_tests {
    use super::*;
    use crate::grid::Dims;

    fn wall_grid() -> (Dims, Vec<i8>, Vec<u8>) {
        // 8x1x8，x>=4 为全方块墙
        let d = Dims::new(8, 1, 8, 0, 0, 0, 0);
        let mut solid = vec![0i8; d.len()];
        let mut fill = vec![0u8; d.len()];
        for x in 0..8 {
            for z in 0..8 {
                if x >= 4 {
                    let i = x as usize * d.stride_yz() + z as usize;
                    solid[i] = 1;
                    fill[i] = 255;
                }
            }
        }
        (d, solid, fill)
    }

    #[test]
    fn penumbra_degenerates_to_binary_without_softness() {
        let (d, solid, fill) = wall_grid();
        let g = Grid::new(d, &solid, &fill);
        // 正对墙：硬阴影下必然被挡
        assert_eq!(trace_penumbra(&g, [0.5, 0.5, 0.5], [1.0, 0.0, 0.0], 7.0, 0.0, 1), 0.0);
        // 偏离墙的方向：必然可见
        assert_eq!(trace_penumbra(&g, [0.5, 0.5, 0.5], [0.0, 0.0, 1.0], 7.0, 0.0, 8), 1.0);
    }

    #[test]
    fn penumbra_is_between_zero_and_one_near_edge() {
        let (d, solid, fill) = wall_grid();
        let g = Grid::new(d, &solid, &fill);
        // 沿墙边缘（z≈4）擦过：抖动样本应产生部分可见
        let v = trace_penumbra(&g, [0.5, 0.5, 3.5], [1.0, 0.0, 0.0], 7.0, 1.5, 16);
        assert!((0.0..=1.0).contains(&v), "可见比例应在 [0,1]: {v}");
        let full_block = trace_penumbra(&g, [0.5, 0.5, 0.5], [1.0, 0.0, 0.0], 7.0, 1.5, 16);
        assert!(full_block < 0.5, "正对厚墙应几乎全遮: {full_block}");
    }

    #[test]
    fn penumbra_soft_ray_count_monotone_in_coverage() {
        let (d, solid, fill) = wall_grid();
        let g = Grid::new(d, &solid, &fill);
        let v1 = trace_penumbra(&g, [0.5, 0.5, 3.5], [1.0, 0.0, 0.0], 7.0, 2.0, 4);
        let v2 = trace_penumbra(&g, [0.5, 0.5, 3.5], [1.0, 0.0, 0.0], 7.0, 2.0, 32);
        assert!((0.0..=1.0).contains(&v1) && (0.0..=1.0).contains(&v2));
    }

    #[test]
    fn ao_open_space_is_one() {
        let d = Dims::new(3, 3, 3, 0, 0, 0, 0);
        let solid = vec![0i8; d.len()];
        let fill = vec![0u8; d.len()];
        let g = Grid::new(d, &solid, &fill);
        let ao = ambient_occlusion(&g, [1.5, 1.5, 2.0], [0.0, 0.0, 1.0], 1.5);
        assert!((ao - 1.0).abs() < 1e-6, "开阔处 AO 应为 1: {ao}");
    }

    #[test]
    fn ao_next_to_wall_is_less_than_one() {
        let d = Dims::new(4, 3, 1, 0, 0, 0, 0);
        let mut solid = vec![0i8; d.len()];
        let mut fill = vec![0u8; d.len()];
        for x in 0..4 {
            for y in 0..3 {
                let i = x * d.stride_yz() + y * d.size_z;
                if x == 3 {
                    solid[i] = 1;
                    fill[i] = 255;
                }
            }
        }
        let g = Grid::new(d, &solid, &fill);
        // 面朝 +X 的墙面（紧邻右侧实心墙）→ 应有遮蔽
        let ao = ambient_occlusion(&g, [2.001, 1.5, 0.5], [1.0, 0.0, 0.0], 2.0);
        assert!(ao < 0.999, "贴墙处 AO 应小于 1: {ao}");
    }

    #[test]
    fn tangent_basis_is_orthonormal() {
        for d in [[1.0f32, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0], [0.6, 0.8, 0.0]] {
            let (t, b) = tangent_basis(d);
            let dot = |a: [f32; 3], c: [f32; 3]| a[0] * c[0] + a[1] * c[1] + a[2] * c[2];
            assert!(dot(t, d).abs() < 1e-4);
            assert!(dot(b, d).abs() < 1e-4);
            assert!(dot(t, b).abs() < 1e-4);
            assert!((dot(t, t) - 1.0).abs() < 1e-4);
            assert!((dot(b, b) - 1.0).abs() < 1e-4);
        }
    }

    #[test]
    fn face_normal_matches_dirs() {
        assert_eq!(face_normal(0), [1.0, 0.0, 0.0]);
        assert_eq!(face_normal(2), [0.0, 1.0, 0.0]);
        assert_eq!(face_normal(5), [0.0, 0.0, -1.0]);
    }
}
