//! 曲度着色算法库(与 CurvatureEngine.java 逐位一致):
//! 固定半径邻域加权实心密度 → 归一化曲度 [-1,1]。
//! 权重按曼哈顿层 w(m)=1/m;平面/凸角基准由 Java 标定后传入(单一来源,避免双份分叉)。
//! rayon 多核并行:每方块独立计算,无共享写。

use rayon::prelude::*;

/// 批量曲度计算。
///
/// `solid`: 平铺字节网格,索引 = x*strideYZ + y*sizeZ + z(0/1 实心)。
/// `radius`: 采样半径(1..8),邻域 (2r+1)^3。
/// `w_layer[w_flat][w_corner]`: 曼哈顿层权重 / 各半径平面基准 / 凸角基准。
///
/// 返回 N 个曲度值;越界防御返回 0(网格已含 pad 填充,正常不应发生)。
pub fn curvatures(
    solid: &[i8],
    size_x: usize,
    size_y: usize,
    size_z: usize,
    coords: &[i32],
    radius: usize,
    pad: usize,
    min_x: i32,
    min_y: i32,
    min_z: i32,
    w_layer: &[f32],
    w_flat: &[f32],
    w_corner: &[f32],
) -> Vec<f32> {
    let stride_yz = size_y * size_z;
    let total = size_x * stride_yz;
    let r = radius as i32;
    let wf = w_flat.get(radius).copied().unwrap_or(1.0);
    let wc = w_corner.get(radius).copied().unwrap_or(0.0);

    coords
        .par_chunks(3)
        .map(|c| {
            let cx = c[0] - min_x + pad as i32;
            let cy = c[1] - min_y + pad as i32;
            let cz = c[2] - min_z + pad as i32;
            if cx < 0 || cy < 0 || cz < 0 {
                return 0.0;
            }
            let mut w = 0.0f32;
            for dz in -r..=r {
                for dy in -r..=r {
                    for dx in -r..=r {
                        if dx == 0 && dy == 0 && dz == 0 {
                            continue;
                        }
                        let bx = cx + dx;
                        let by = cy + dy;
                        let bz = cz + dz;
                        if bx < 0 || by < 0 || bz < 0 {
                            continue;
                        }
                        let idx = bx as usize * stride_yz + by as usize * size_z + bz as usize;
                        if idx >= total {
                            continue;
                        }
                        if solid[idx] != 0 {
                            let m = (dx.unsigned_abs() + dy.unsigned_abs() + dz.unsigned_abs()) as usize;
                            if m < w_layer.len() {
                                w += w_layer[m];
                            }
                        }
                    }
                }
            }
            let c = (wf - w) / (wf - wc);
            c.max(-1.0).min(1.0)
        })
        .collect()
}
