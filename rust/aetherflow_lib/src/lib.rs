//! 羊毛收缩网络算法(与 WoolNetwork.computeJava 逐位一致,确定性参考)。
//!
//! PBD(位置动力学):上端 × 下端二分全连接 → 细分 → 约束求解迭代至均衡。
//! 帧循环串行(帧间依赖);帧内并行:
//! - 跨线吸引 / Verlet 积分:按粒子 rayon 并行(每粒子独立累加,邻域序确定 → 逐位一致)
//! - 距离 / 弯曲约束:按线 rayon 并行(线内 k 序保留)
//! - 碰撞 / 排斥场 / moved:串行保序(位置即时写,顺序敏感)
//!
//! 确定性关键:桶只查询(HashMap::get)不迭代 entrySet;吸引为"每粒子遍历自身 27 邻域、
//! 力 ×2 等效原每对双写"——与 Java 参考同构,累加序列逐位可复现。

use rayon::prelude::*;
use std::collections::HashMap;

/// Verlet 阻尼系数(与 Java DAMPING 一致)。
const DAMPING: f64 = 0.7;
/// 单粒子单帧最大外力加速度(格)。
const MAX_ACCEL: f64 = 0.2;
/// 单粒子单帧最大位移(格)。
const MAX_STEP: f64 = 0.3;
/// 收敛判据:帧内平均每粒子位移小于该值(方块单位)。
const CONVERGE_EPS: f64 = 0.02;
/// 约束求解轮数(高斯-赛德尔,每帧)。
const SOLVER_ITERATIONS: usize = 4;

/// 3D 桶键(分辨率 20bit/轴,与 Java bucketKey 一致)。
#[inline]
fn bucket_key(bx: f64, by: f64, bz: f64) -> i64 {
    let lx = (bx.floor() as i64) & 0xFFFFF;
    let ly = (by.floor() as i64) & 0xFFFFF;
    let lz = (bz.floor() as i64) & 0xFFFFF;
    (lz << 40) | (ly << 20) | lx
}

/// 计算羊毛收缩网络。
/// 返回每条线平铺 pts(3*(segments+1) 交错 x,y,z),共 m*n 条。
#[allow(clippy::too_many_arguments)]
pub fn simulate(
    top_pts: &[f64],
    bottom_pts: &[f64],
    segments: usize,
    max_frames: usize,
    spring: f64,
    bend: f64,
    attraction: f64,
    attraction_radius: f64,
    repulsion: f64,
    repulsion_radius: f64,
    repel_pts: &[f64],
    repel_strength: f64,
) -> Vec<Vec<f64>> {
    let m = top_pts.len() / 3;
    let n = bottom_pts.len() / 3;
    let mut seg = segments.max(2);
    let max_out_seg = seg;
    // 物理迭代段数与输出解耦(与 Java 一致):物理固定 ≤16 段
    let phys_seg = seg.min(16);
    seg = phys_seg;

    // 1. 全连接 + 细分(线性插值初始化)
    let line_count = m * n;
    let mut pos: Vec<Vec<[f64; 3]>> = vec![vec![[0.0; 3]; seg + 1]; line_count];
    let mut prev = pos.clone();
    let mut rest_len: Vec<Vec<f64>> = vec![vec![0.0; seg]; line_count];
    let mut lines: Vec<Vec<f64>> = Vec::with_capacity(line_count);
    let mut idx = 0usize;
    for i in 0..m {
        let (ax, ay, az) = (top_pts[i * 3], top_pts[i * 3 + 1], top_pts[i * 3 + 2]);
        for j in 0..n {
            let (bx, by, bz) = (bottom_pts[j * 3], bottom_pts[j * 3 + 1], bottom_pts[j * 3 + 2]);
            let mut pts = vec![0.0; (seg + 1) * 3];
            for k in 0..=seg {
                let t = k as f64 / seg as f64;
                pts[k * 3] = ax + (bx - ax) * t;
                pts[k * 3 + 1] = ay + (by - ay) * t;
                pts[k * 3 + 2] = az + (bz - az) * t;
                pos[idx][k] = [pts[k * 3], pts[k * 3 + 1], pts[k * 3 + 2]];
                prev[idx][k] = pos[idx][k];
            }
            let (dx, dy, dz) = (bx - ax, by - ay, bz - az);
            let mut len = (dx * dx + dy * dy + dz * dz).sqrt() / seg as f64;
            if len < 1e-9 {
                len = 1e-9;
            }
            for k in 0..seg {
                rest_len[idx][k] = len;
            }
            lines.push(pts);
            idx += 1;
        }
    }

    let total = line_count * (seg + 1);
    if total == 0 {
        return lines;
    }
    let r_att = attraction_radius.max(0.5);
    let r_collide = repulsion_radius.max(0.25);
    let mut force: Vec<Vec<[f64; 3]>> = vec![vec![[0.0; 3]; seg + 1]; line_count];
    // 内部粒子列表(端点不参与)
    let particles: Vec<(usize, usize)> = (0..line_count)
        .flat_map(|li| (1..seg).map(move |k| (li, k)))
        .collect();

    // 2. 帧循环(Verlet + 约束投影)
    for _frame in 0..max_frames {
        // ① 跨线吸引外力(每粒子遍历自身 27 邻域,力 ×2 等效原每对双写;rayon 按粒子并行)
        if attraction > 0.0 {
            let min_d = r_collide * 2.0;
            let min_d2 = min_d * min_d;
            let inv_r = 1.0 / r_att;
            let mut buckets: HashMap<i64, Vec<(usize, usize)>> = HashMap::new();
            for &(li, k) in &particles {
                let key = bucket_key(pos[li][k][0] * inv_r, pos[li][k][1] * inv_r, pos[li][k][2] * inv_r);
                buckets.entry(key).or_default().push((li, k));
            }
            let f2 = -2.0 * attraction;
            let mut forces = vec![[0.0f64; 3]; particles.len()];
            forces.par_iter_mut().enumerate().for_each(|(i, f)| {
                let (li, k) = particles[i];
                let pa = pos[li][k];
                let key = bucket_key(pa[0] * inv_r, pa[1] * inv_r, pa[2] * inv_r);
                let (bx, by, bz) = (key & 0xFFFFF, (key >> 20) & 0xFFFFF, key >> 40);
                let mut fx = 0.0;
                let mut fy = 0.0;
                let mut fz = 0.0;
                for dz in -1..=1 {
                    for dy in -1..=1 {
                        for dx in -1..=1 {
                            let nk = ((bz + dz) << 40) | ((by + dy) << 20) | (bx + dx);
                            if let Some(near) = buckets.get(&nk) {
                                for &(bli, bk) in near {
                                    if li == bli {
                                        continue; // 同线零作用
                                    }
                                    let pb = pos[bli][bk];
                                    let ddx = pa[0] - pb[0];
                                    let ddy = pa[1] - pb[1];
                                    let ddz = pa[2] - pb[2];
                                    let d2 = ddx * ddx + ddy * ddy + ddz * ddz;
                                    if d2 >= r_att * r_att || d2 <= min_d2 || d2 < 1e-12 {
                                        continue;
                                    }
                                    let d = d2.sqrt();
                                    let f = f2 * (r_att - d) / d; // 负值=吸引
                                    fx += ddx * f;
                                    fy += ddy * f;
                                    fz += ddz * f;
                                }
                            }
                        }
                    }
                }
                *f = [fx, fy, fz];
            });
            for (i, &(li, k)) in particles.iter().enumerate() {
                force[li][k] = forces[i];
            }
        }

        // ② Verlet 积分(每粒子独立,rayon 并行;与 Java 串行同序)
        {
            let mut new_pos = vec![[0.0f64; 3]; particles.len()];
            new_pos.par_iter_mut().enumerate().for_each(|(i, np)| {
                let (li, k) = particles[i];
                let p = pos[li][k];
                let pv = prev[li][k];
                let f = force[li][k];
                let (mut fx, mut fy, mut fz) = (f[0], f[1], f[2]);
                let fl = (fx * fx + fy * fy + fz * fz).sqrt();
                if fl > MAX_ACCEL {
                    let s = MAX_ACCEL / fl;
                    fx *= s;
                    fy *= s;
                    fz *= s;
                }
                let mut nx = p[0] + (p[0] - pv[0]) * DAMPING + fx;
                let mut ny = p[1] + (p[1] - pv[1]) * DAMPING + fy;
                let mut nz = p[2] + (p[2] - pv[2]) * DAMPING + fz;
                let (dx, dy, dz) = (nx - p[0], ny - p[1], nz - p[2]);
                let spd = (dx * dx + dy * dy + dz * dz).sqrt();
                if spd > MAX_STEP {
                    let s = MAX_STEP / spd;
                    nx = p[0] + dx * s;
                    ny = p[1] + dy * s;
                    nz = p[2] + dz * s;
                }
                *np = [nx, ny, nz];
            });
            for (i, &(li, k)) in particles.iter().enumerate() {
                prev[li][k] = pos[li][k];
                pos[li][k] = new_pos[i];
                force[li][k] = [0.0; 3];
            }
        }

        // ③ 约束投影(高斯-赛德尔轮)
        for _s in 0..SOLVER_ITERATIONS {
            // 距离约束:同线相邻粒子对保持段长(端点固定;按线并行,线内 k 序保留)
            pos.par_iter_mut().enumerate().for_each(|(li, p)| {
                let r = &rest_len[li];
                for k in 0..seg {
                    let p1 = p[k];
                    let p2 = p[k + 1];
                    let (ddx, ddy, ddz) = (p2[0] - p1[0], p2[1] - p1[1], p2[2] - p1[2]);
                    let d = (ddx * ddx + ddy * ddy + ddz * ddz).sqrt() + 1e-9;
                    let corr = (d - r[k]) / d * spring;
                    if k == 0 {
                        // p1 = 上端锚点,固定
                        p[k + 1][0] -= ddx * corr;
                        p[k + 1][1] -= ddy * corr;
                        p[k + 1][2] -= ddz * corr;
                    } else if k == seg - 1 {
                        // p2 = 下端锚点,固定
                        p[k][0] += ddx * corr;
                        p[k][1] += ddy * corr;
                        p[k][2] += ddz * corr;
                    } else {
                        p[k][0] += ddx * corr * 0.5;
                        p[k][1] += ddy * corr * 0.5;
                        p[k][2] += ddz * corr * 0.5;
                        p[k + 1][0] -= ddx * corr * 0.5;
                        p[k + 1][1] -= ddy * corr * 0.5;
                        p[k + 1][2] -= ddz * corr * 0.5;
                    }
                }
            });

            // 弯曲约束:三连点垂足投影(按线并行)
            if bend > 0.0 {
                pos.par_iter_mut().for_each(|p| {
                    for k in 1..seg {
                        let a = p[k - 1];
                        let b = p[k];
                        let c = p[k + 1];
                        let (ax, ay, az) = (c[0] - a[0], c[1] - a[1], c[2] - a[2]);
                        let al2 = ax * ax + ay * ay + az * az;
                        if al2 < 1e-12 {
                            continue;
                        }
                        let mut t = ((b[0] - a[0]) * ax + (b[1] - a[1]) * ay + (b[2] - a[2]) * az) / al2;
                        if t < 0.0 {
                            t = 0.0;
                        } else if t > 1.0 {
                            t = 1.0;
                        }
                        let (px, py, pz) = (a[0] + ax * t, a[1] + ay * t, a[2] + az * t);
                        p[k][0] += (px - b[0]) * bend;
                        p[k][1] += (py - b[1]) * bend;
                        p[k][2] += (pz - b[2]) * bend;
                    }
                });
            }

            // 碰撞约束:不同线粒子对距离 < 2r 各推开一半(串行保序,桶 key 排序确定性遍历)
            if repulsion > 0.0 && repulsion_radius > 0.0 {
                let min_d = r_collide * 2.0;
                let inv_c = 1.0 / min_d;
                let mut buckets: HashMap<i64, Vec<(usize, usize)>> = HashMap::new();
                for &(li, k) in &particles {
                    let key = bucket_key(pos[li][k][0] * inv_c, pos[li][k][1] * inv_c, pos[li][k][2] * inv_c);
                    buckets.entry(key).or_default().push((li, k));
                }
                let mut keys: Vec<i64> = buckets.keys().copied().collect();
                keys.sort_unstable();
                for key in keys {
                    let cell = &buckets[&key];
                    let (bx, by, bz) = (key & 0xFFFFF, (key >> 20) & 0xFFFFF, key >> 40);
                    for dz in -1..=1 {
                        for dy in -1..=1 {
                            for dx in -1..=1 {
                                let nk = ((bz + dz) << 40) | ((by + dy) << 20) | (bx + dx);
                                if let Some(near) = buckets.get(&nk) {
                                    for &(al, ak) in cell {
                                        for &(bl, bk) in near {
                                            if al == bl {
                                                continue; // 同线零作用
                                            }
                                            if al > bl {
                                                continue; // 每对一次
                                            }
                                            let pa = pos[al][ak];
                                            let pb = pos[bl][bk];
                                            let ddx = pa[0] - pb[0];
                                            let ddy = pa[1] - pb[1];
                                            let ddz = pa[2] - pb[2];
                                            let d2 = ddx * ddx + ddy * ddy + ddz * ddz;
                                            if d2 >= min_d * min_d || d2 < 1e-12 {
                                                continue;
                                            }
                                            let d = d2.sqrt();
                                            let push = (min_d - d) / d * 0.5 * repulsion;
                                            pos[al][ak][0] += ddx * push;
                                            pos[al][ak][1] += ddy * push;
                                            pos[al][ak][2] += ddz * push;
                                            pos[bl][bk][0] -= ddx * push;
                                            pos[bl][bk][1] -= ddy * push;
                                            pos[bl][bk][2] -= ddz * push;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 排斥场约束:粒子在排斥球内 → 沿径向推出(串行即时写,与 Java 同序)
            if !repel_pts.is_empty() && repel_strength > 0.0 {
                for &(li, k) in &particles {
                    let p = &mut pos[li][k];
                    for ri in (0..repel_pts.len()).step_by(4) {
                        let (rx, ry, rz) = (repel_pts[ri], repel_pts[ri + 1], repel_pts[ri + 2]);
                        let rr = repel_pts[ri + 3];
                        let (ddx, ddy, ddz) = (p[0] - rx, p[1] - ry, p[2] - rz);
                        let d2 = ddx * ddx + ddy * ddy + ddz * ddz;
                        if d2 >= rr * rr {
                            continue;
                        }
                        let d = d2.sqrt();
                        let (push, pdx, pdy, pdz) = if d < 1e-6 {
                            (rr * repel_strength, 1.0, 0.0, 0.0)
                        } else {
                            ((rr - d) * repel_strength / d, ddx / d, ddy / d, ddz / d)
                        };
                        p[0] += pdx * push;
                        p[1] += pdy * push;
                        p[2] += pdz * push;
                    }
                }
            }
        }

        // ④ 位移统计 + 收敛判据(串行保序)
        let mut moved = 0.0;
        for li in 0..line_count {
            for k in 1..seg {
                let p = pos[li][k];
                let pv = prev[li][k];
                let (dx, dy, dz) = (p[0] - pv[0], p[1] - pv[1], p[2] - pv[2]);
                moved += (dx * dx + dy * dy + dz * dz).sqrt();
            }
        }
        if moved < CONVERGE_EPS * total as f64 {
            break; // 全部线不再变化 = 均衡
        }
    }

    // 物理结果写回
    for (li, line) in lines.iter_mut().enumerate() {
        for k in 0..=seg {
            line[k * 3] = pos[li][k][0];
            line[k * 3 + 1] = pos[li][k][1];
            line[k * 3 + 2] = pos[li][k][2];
        }
    }

    // 细分到用户精度(线性插值,物理段 → 输出段)
    let out_seg = max_out_seg;
    if out_seg > phys_seg {
        for line in lines.iter_mut() {
            let src = line.clone();
            let mut dst = vec![0.0; (out_seg + 1) * 3];
            for k in 0..=out_seg {
                let u = k as f64 * phys_seg as f64 / out_seg as f64;
                let mut i0 = u as usize;
                if i0 >= phys_seg {
                    i0 = phys_seg - 1;
                }
                let f = u - i0 as f64;
                dst[k * 3] = src[i0 * 3] + (src[(i0 + 1) * 3] - src[i0 * 3]) * f;
                dst[k * 3 + 1] = src[i0 * 3 + 1] + (src[(i0 + 1) * 3 + 1] - src[i0 * 3 + 1]) * f;
                dst[k * 3 + 2] = src[i0 * 3 + 2] + (src[(i0 + 1) * 3 + 2] - src[i0 * 3 + 2]) * f;
            }
            *line = dst;
        }
    }

    // 尖刺后处理:迭代冲突遗留"反向段"折叠点,直接拉直消除
    fix_spikes(&mut lines, out_seg);

    lines
}

/// 尖刺修复:相邻段夹角 > 90°(cos<0)的折点,向两侧中点投影拉直,多轮收敛。
fn fix_spikes(lines: &mut [Vec<f64>], segments: usize) {
    for _pass in 0..6 {
        let mut fixed = false;
        for line in lines.iter_mut() {
            let p = line;
            for k in 1..segments {
                let (ax, ay, az) = (
                    p[k * 3] - p[(k - 1) * 3],
                    p[k * 3 + 1] - p[(k - 1) * 3 + 1],
                    p[k * 3 + 2] - p[(k - 1) * 3 + 2],
                );
                let (bx, by, bz) = (
                    p[(k + 1) * 3] - p[k * 3],
                    p[(k + 1) * 3 + 1] - p[k * 3 + 1],
                    p[(k + 1) * 3 + 2] - p[k * 3 + 2],
                );
                let la = (ax * ax + ay * ay + az * az).sqrt() + 1e-9;
                let lb = (bx * bx + by * by + bz * bz).sqrt() + 1e-9;
                let cos = (ax * bx + ay * by + az * bz) / (la * lb);
                if cos < 0.0 {
                    p[k * 3] = (p[(k - 1) * 3] + p[(k + 1) * 3]) * 0.5;
                    p[k * 3 + 1] = (p[(k - 1) * 3 + 1] + p[(k + 1) * 3 + 1]) * 0.5;
                    p[k * 3 + 2] = (p[(k - 1) * 3 + 2] + p[(k + 1) * 3 + 2]) * 0.5;
                    fixed = true;
                }
            }
        }
        if !fixed {
            break;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 确定性自检:同输入两次运行逐位相同(防顺序漂移)。
    #[test]
    fn deterministic() {
        let top = [0.0, 0.0, 0.0, 4.0, 0.0, 0.0];
        let bottom = [2.0, 8.0, 0.0, -2.0, 8.0, 2.0];
        let repel = [2.0, 4.0, 1.0, 2.0];
        let a = simulate(&top, &bottom, 8, 60, 0.7, 0.1, 0.1, 6.0, 0.05, 0.5, &repel, 0.3);
        let b = simulate(&top, &bottom, 8, 60, 0.7, 0.1, 0.1, 6.0, 0.05, 0.5, &repel, 0.3);
        assert_eq!(a.len(), b.len());
        for (la, lb) in a.iter().zip(b.iter()) {
            assert_eq!(la, lb, "deterministic run mismatch");
        }
    }

    /// 冒烟:端点固定、输出尺寸正确。
    #[test]
    fn smoke() {
        let top = [0.0, 0.0, 0.0, 4.0, 0.0, 0.0];
        let bottom = [2.0, 8.0, 0.0];
        let out = simulate(&top, &bottom, 8, 30, 0.7, 0.1, 0.1, 6.0, 0.05, 0.5, &[], 0.3);
        assert_eq!(out.len(), 2);
        assert_eq!(out[0].len(), (8 + 1) * 3);
        // 端点 = 锚点
        assert_eq!(out[0][0], 0.0);
        assert_eq!(out[0][1], 0.0);
        assert_eq!(out[0][2], 0.0);
        assert!((out[0][out[0].len() - 3] - 2.0).abs() < 1e-9);
        assert!((out[0][out[0].len() - 2] - 8.0).abs() < 1e-9);
    }
}
