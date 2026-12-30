//! 外壳采样与边缘邻域预标记：
//! - `shell_count`：对单个方块做 4×4×4 外壳采样，返回落在网格内的采样点数
//!   （56 = 全内部，0 = 全外部，其余 = 边缘）。
//! - `build_near_edge`：预标记 EDGE 方块的 26 邻域位图（fill=-2 语义）。

use crate::geom::{convex_corners_all_inside, test_inside, Bvh, ConvexData, FaceIdx, Vertex};
use crate::grid::GridIndex;
use crate::protocol::CLASS_EDGE;

/// 预标记 EDGE 方块的 26 邻域位图（fill=-2 语义：内部方块紧邻边缘）。
/// 无 INTERIOR 方块时返回 None（无需查询）。
pub(crate) fn build_near_edge(
    classes: &[u8],
    gi: GridIndex,
    max_x: i32, max_y: i32, max_z: i32,
    interior_count: i32,
) -> Option<Vec<u8>> {
    if interior_count <= 0 { return None; }
    let mut b = vec![0u8; classes.len()];
    for (i, &c) in classes.iter().enumerate() {
        if c != CLASS_EDGE { continue; }
        let (x, y, z) = gi.decode(i);
        for dx in -1i32..=1 {
            for dy in -1i32..=1 {
                for dz in -1i32..=1 {
                    if dx == 0 && dy == 0 && dz == 0 { continue; }
                    let px = x + dx; let py = y + dy; let pz = z + dz;
                    if px < gi.min_x || px > max_x || py < gi.min_y || py > max_y || pz < gi.min_z || pz > max_z { continue; }
                    b[gi.encode(px, py, pz)] = 1;
                }
            }
        }
    }
    Some(b)
}


pub(crate) fn shell_count(vertices: &[Vertex], face_indices: &[FaceIdx], bx: i32, by: i32, bz: i32, cd: Option<&ConvexData>, bvh: Option<&Bvh>) -> i32 {
    if let Some(cd) = cd {
        let x0 = bx as f64;
        let y0 = by as f64;
        let z0 = bz as f64;
        if convex_corners_all_inside(cd, [x0, x0 + 1.0], [y0, y0 + 1.0], [z0, z0 + 1.0]) {
            return 56;
        }
    }

    let mut first: Option<bool> = None;
    let mut inside: i32 = 0;
    for i in 0i32..4 {
        let vx = bx as f64 + (i as f64 + 0.5) / 4.0;
        for j in 0i32..4 {
            let vy = by as f64 + (j as f64 + 0.5) / 4.0;
            for k in 0i32..4 {
                if i >= 1 && i < 3 && j >= 1 && j < 3 && k >= 1 && k < 3 { continue; }
                let vz = bz as f64 + (k as f64 + 0.5) / 4.0;
                let ins = test_inside(vertices, face_indices, vx, vy, vz, cd, bvh);
                if ins { inside += 1; }
                match first {
                    None => first = Some(ins),
                    Some(v) if v != ins => return 1,
                    _ => {}
                }
            }
        }
    }
    inside
}
