//! 实体分类（并集语义）：三角形 AABB 光栅化 + 泛洪区域 + 有符号 winding。
//!
//! # 为什么需要它
//!
//! 原来的分类用「射线命中次数奇偶」判内外。对**重叠/自交的闭合网格**，奇偶给出
//! XOR 语义：交集体积被两条表面各穿一次 → 偶数 → 判成空气，于是模型重叠处出现缺口。
//! 它也无法区分「空腔（hollow，双壳反向）」与「交集」——两者都是被表面围住、
//! 从外部不可达的区域，但一个应为空气、一个应为实心。
//!
//! 本模块用「光栅化 + 泛洪 + 有符号 winding」解决：
//! 1. **光栅化**：对每个三角形，取其 AABB 覆盖的体素范围，用 13 轴 SAT 精确判断
//!    「三角形是否与体素盒相交」（参考 Akenine–Möller triangle-box 测试）；
//!    - 相交 → 屏障格（surface）；
//!    - 且与**内缩**盒相交 → 真正的边缘格（EDGE，表面穿过格子内部，参与变体匹配）；
//! 2. **泛洪**：屏障格之外的格子按 6 邻接划分连通区域（区域内部无表面穿过，
//!    winding 必然恒定）；
//! 3. **winding**：每个区域取一个代表格中心，做三轴有符号射线（交点按三角形绕序
//!    带符号累加），`w != 0` ⇒ INTERIOR，否则 AIR。空腔 w=0、交集 w≥2、
//!    整体翻面 w<0，自交单网格也按并集处理；
//! 4. **屏障但非边缘**的格子（表面只擦到格子边界，例如整数坐标的轴对齐面）
//!    逐格做一次 winding 判定，避免把整整一层位于内部的格子误判成 EDGE
//!    （那样会让变体匹配开销暴涨）。
//!
//! 正确性前提：模型面绕序一致朝外（工具有保证；ImportTool 的 OBJ 不保证，
//! 此时可切回 `InsideMode::Parity`）。GPU 化时本流程的三步（光栅化 / 区域标记 /
//! winding）都能并行，见 `docs`/提交说明。
//!
//! # 与旧分类的关系
//!
//! 旧路径（`mesh_voxel::classify_region`）保留为 `InsideMode::Parity`，用于兼容
//! 旧行为与绕序异常的模型；本模块只在 `InsideMode::Solid` 且非凸包路径时启用。

use crate::geom::{test_inside_bvh_solid, tri_box_overlap, Bvh};
use crate::grid::GridIndex;
use crate::protocol::{CLASS_AIR, CLASS_EDGE, CLASS_INTERIOR};
use rayon::prelude::*;

/// 判「穿过格子内部」时盒子半边长的内缩量。
///
/// 取 1e-4：远大于浮点误差（体素坐标量级 ~1e2 时误差 ~1e-14），又远小于体素尺寸。
/// 只用它区分「表面擦到格边界」与「表面穿过格子内部」，不影响输出几何。
const EDGE_SHRINK: f64 = 1e-4;

/// 实体分类（并集语义）。返回 `nx*ny*nz` 的 classes（x-major，与 [`GridIndex`] 一致）。
///
/// 复杂度：光栅化 O(Σ 三角形 AABB 覆盖格数 × 13 轴 SAT)；
/// 泛洪 O(格数)；winding 每区域一次 + 每个屏障非边缘格一次。
pub(crate) fn classify_solid(
    bvh: &Bvh,
    gi: GridIndex,
    nx: usize, ny: usize, nz: usize,
) -> Vec<u8> {
    let total = nx * ny * nz;
    if total == 0 {
        return Vec::new();
    }
    let stride_x = ny * nz;
    let stride_y = nz;
    let stride_z = 1usize;

    let mut surface = vec![false; total];
    let mut edge = vec![false; total];

    // ---------- 1) 三角形光栅化 ----------
    //
    // 闭盒与轴对齐 AABB 相交的格范围（盒为 [i, i+1] 闭区间）：
    //   i 满足 i+1 >= min 且 i <= max  ⇒  i ∈ [ceil(min)-1, floor(max)]
    // 该范围对「擦边」也成立；精确性交给 SAT。
    let x_lo_lim = gi.min_x;
    let x_hi_lim = gi.min_x + nx as i32 - 1;
    let y_lo_lim = gi.min_y;
    let y_hi_lim = gi.min_y + ny as i32 - 1;
    let z_lo_lim = gi.min_z;
    let z_hi_lim = gi.min_z + nz as i32 - 1;

    for fd in bvh.faces() {
        let b = &fd.bounds;
        let x0 = ((b.min_x.ceil() as i32) - 1).max(x_lo_lim);
        let x1 = (b.max_x.floor() as i32).min(x_hi_lim);
        let y0 = ((b.min_y.ceil() as i32) - 1).max(y_lo_lim);
        let y1 = (b.max_y.floor() as i32).min(y_hi_lim);
        let z0 = ((b.min_z.ceil() as i32) - 1).max(z_lo_lim);
        let z1 = (b.max_z.floor() as i32).min(z_hi_lim);
        if x0 > x1 || y0 > y1 || z0 > z1 { continue; }

        for ix in x0..=x1 {
            let bx = ix as f64;
            for iy in y0..=y1 {
                let by = iy as f64;
                let base = ((ix - gi.min_x) as usize) * stride_x
                    + ((iy - gi.min_y) as usize) * stride_y;
                for iz in z0..=z1 {
                    let idx = base + ((iz - gi.min_z) as usize) * stride_z;
                    if edge[idx] { continue; }
                    let box_min = [bx, by, iz as f64];
                    // 先测内缩盒：穿过格子内部 ⇒ 边缘格，同时必然是屏障格
                    if tri_box_overlap(fd, box_min, EDGE_SHRINK) {
                        edge[idx] = true;
                        surface[idx] = true;
                    } else if !surface[idx] && tri_box_overlap(fd, box_min, 0.0) {
                        surface[idx] = true;
                    }
                }
            }
        }
    }

    // ---------- 2) 泛洪：屏障格之外的连通区域 ----------
    //
    // `region[i]` = 区域号（u32::MAX = 屏障格/未访问）；`reps[r]` = 该区域代表格。
    let mut region = vec![u32::MAX; total];
    let mut reps: Vec<u32> = Vec::new();
    let mut queue: Vec<u32> = Vec::with_capacity(1024);
    for start in 0..total {
        if surface[start] || region[start] != u32::MAX { continue; }
        let rid = reps.len() as u32;
        reps.push(start as u32);
        region[start] = rid;
        queue.clear();
        queue.push(start as u32);
        while let Some(c) = queue.pop() {
            let ci = c as usize;
            let x = ci / stride_x;
            let rem = ci - x * stride_x;
            let y = rem / stride_y;
            let z = rem - y * stride_y;
            // 6 邻接；越界跳过
            if z + 1 < nz { push_if_open(ci + stride_z, surface.as_slice(), region.as_mut_slice(), rid, &mut queue); }
            if z > 0 { push_if_open(ci - stride_z, surface.as_slice(), region.as_mut_slice(), rid, &mut queue); }
            if y + 1 < ny { push_if_open(ci + stride_y, surface.as_slice(), region.as_mut_slice(), rid, &mut queue); }
            if y > 0 { push_if_open(ci - stride_y, surface.as_slice(), region.as_mut_slice(), rid, &mut queue); }
            if x + 1 < nx { push_if_open(ci + stride_x, surface.as_slice(), region.as_mut_slice(), rid, &mut queue); }
            if x > 0 { push_if_open(ci - stride_x, surface.as_slice(), region.as_mut_slice(), rid, &mut queue); }
        }
    }

    // ---------- 3) 每个区域一次 winding ----------
    let region_inside: Vec<bool> = reps
        .par_iter()
        .map(|&rep| {
            let (cx, cy, cz) = cell_center(gi, rep as usize, stride_x, stride_y);
            test_inside_bvh_solid(bvh, &[], &[], cx, cy, cz)
        })
        .collect();

    // ---------- 4) 屏障但非边缘的格子：逐格 winding ----------
    let barrier_cells: Vec<u32> = (0..total)
        .filter(|&i| surface[i] && !edge[i])
        .map(|i| i as u32)
        .collect();
    let barrier_inside: Vec<bool> = barrier_cells
        .par_iter()
        .map(|&c| {
            let (cx, cy, cz) = cell_center(gi, c as usize, stride_x, stride_y);
            test_inside_bvh_solid(bvh, &[], &[], cx, cy, cz)
        })
        .collect();

    // ---------- 5) 组装 classes ----------
    let mut classes = vec![CLASS_AIR; total];
    for (i, class) in classes.iter_mut().enumerate() {
        if !surface[i] {
            if region_inside[region[i] as usize] {
                *class = CLASS_INTERIOR;
            }
        }
    }
    for (&c, &inside) in barrier_cells.iter().zip(barrier_inside.iter()) {
        classes[c as usize] = if inside { CLASS_INTERIOR } else { CLASS_AIR };
    }
    for (i, class) in classes.iter_mut().enumerate() {
        if edge[i] {
            *class = CLASS_EDGE;
        }
    }
    classes
}

/// BFS 邻居入队：只接受「非屏障且未访问」的格子。
#[inline]
fn push_if_open(idx: usize, surface: &[bool], region: &mut [u32], rid: u32, queue: &mut Vec<u32>) {
    if !surface[idx] && region[idx] == u32::MAX {
        region[idx] = rid;
        queue.push(idx as u32);
    }
}

/// 线性索引 → 世界坐标格中心。
#[inline]
fn cell_center(gi: GridIndex, idx: usize, stride_x: usize, stride_y: usize) -> (f64, f64, f64) {
    let x = idx / stride_x;
    let rem = idx - x * stride_x;
    let y = rem / stride_y;
    let z = rem - y * stride_y;
    (
        gi.min_x as f64 + x as f64 + 0.5,
        gi.min_y as f64 + y as f64 + 0.5,
        gi.min_z as f64 + z as f64 + 0.5,
    )
}
