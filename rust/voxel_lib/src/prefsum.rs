//! 体素内 3D 前缀和构建（供变体体积查询）。
//!
//! 两条路径：`prefsum_from_inside` 直接逐格采样（BVH 路径用轴向扫掠）；
//! `prefsum_from_inside_deep` 复用低分辨率采样结果做细分：
//! - 16³ 加速表（r32 轮使用，懒构建）；
//! - r64 轮优先用 32³ 加速表，为 0 时回退 16³ 表，仍无定论才逐点实测（见 `deep_lookup`）。
//!
//! 缓冲由 `variant_core::take_buf` / `PrefSum3D::drop` 成对管理（线程局部复用），
//! 拆分/改动时不得破坏该配对语义。

use crate::geom::{
    collect_axis_hits_axis, collect_axis_hits_signed_axis, test_inside, test_inside_bvh4,
    test_inside_bvh4_solid, test_inside_bvh_solid, Bvh, ConvexData,
    FaceIdx, Vertex, RAY_EPS,
};

/// 3D 前缀和的单点递推(容斥 8 项)。
///
/// `s[idx] = base + Σ(三个面) − Σ(三条棱) + 顶点`,其中 `base` 为该格采样值
/// (细分路径复用已写入的 `s[idx]`)。z 向 stride 恒为 1,故直接用字面量 1。
///
/// 此前该 8 项公式在本文件手写 5 遍,任一处笔误都会让前缀和静默失真;
/// 现收敛为单一实现。`#[inline(always)]` 保证热内层循环无调用开销。
#[inline(always)]
fn accumulate(s: &mut [i32], idx: usize, base: i32, stride_x: usize, stride_y: usize) {
    let da = s[idx - stride_x];
    let db = s[idx - stride_y];
    let dc = s[idx - 1];
    let dab = s[idx - stride_x - stride_y];
    let dac = s[idx - stride_x - 1];
    let dbc = s[idx - stride_y - 1];
    let dabc = s[idx - stride_x - stride_y - 1];
    s[idx] = base + da + db + dc - dab - dac - dbc + dabc;
}

/// 用**轴向扫掠**把 0/1 内点标记填入前缀和缓冲的有效格
/// （下标 `(i+1)*stride_x + (j+1)*stride_y + (k+1)`）。
///
/// 原实现逐点调用 `test_inside_bvh`（每点沿 +X/+Y/+Z 投 3 条射线做 2-of-3 多数表决，
/// 带提前判定 → 实际约 2 条），即约 2·res³ 次 BVH 遍历。
/// 现改为沿每个轴向做 res² 次扫掠：一次遍历收集整行交点的 `t` 值，由 `t` 推导
/// 整行 res 个采样点在该方向的奇偶性 → 共 3·res² 次遍历（res=16 时 768 vs 约 8192）。
///
/// **1a 优化（两轴投票 + 条件第三轴）**：2-of-3 多数表决存在代数冗余 ——
/// X、Y 两票一致时（同为 0 或同为 1），第三票不可能改变「≥2 票」的结果。
/// 因此先只做 X、Y 两个轴向的扫掠，然后仅对「X+Y 恰为 1 票」的歧义行补 Z 轴扫掠。
/// 每格的票数加法顺序与全 3 轴版本完全相同，故**逐位等价**，却省掉约 1/3 的扫掠。
///
/// 等价性：提前判定的多数表决与「算全 3 票再取多数」结果相同（2 票一致时第 3 票
/// 不影响多数）；单方向奇偶性由 `geom::tests::sweep_matches_pointwise_*`
/// 与 `sweep_vs_pointwise_on_axis_aligned_box` 共约 14 万次对比验证一致。
///
/// 坐标表达式**逐字复用**逐点路径的 `(idx as f64 + 0.5) / res as f64`
/// （不可改写为乘 1/res，浮点不等价）；`delta` 亦由同一表达式相减得出。
fn fill_by_axis_sweeps(
    s: &mut [i32],
    b: &Bvh, vertices: &[Vertex], face_indices: &[FaceIdx],
    bx: i32, by: i32, bz: i32, res: i32, n: usize,
    stride_x: usize, stride_y: usize,
) {
                // X、Y 轴全量投票；Z 轴只补「X+Y==1」的歧义行
                sweep_axis_unsigned::<0>(s, b, vertices, face_indices,
                    bx, by, bz, res, n, stride_x, stride_y, false);
                sweep_axis_unsigned::<1>(s, b, vertices, face_indices,
                    bx, by, bz, res, n, stride_x, stride_y, false);
                sweep_axis_unsigned::<2>(s, b, vertices, face_indices,
                    bx, by, bz, res, n, stride_x, stride_y, true);

                // 票数 → 0/1（2-of-3 多数表决）
                for i in 0..n {
                    let ioff = (i + 1) * stride_x;
                    for j in 0..n {
                        let joff = ioff + (j + 1) * stride_y;
                        for k in 0..n {
                            let idx = joff + k + 1;
                            s[idx] = (s[idx] >= 2) as i32;
                        }
                    }
                }
}

/// 单个轴向的扫掠投票（奇偶版）。
///
/// `only_ambiguous = true` 时只处理「X+Y 恰为 1 票」的采样行；
/// 与全 3 轴版本逐位等价（见 [`fill_by_axis_sweeps`] 文档）。
#[allow(clippy::too_many_arguments)]
fn sweep_axis_unsigned<const AXIS: usize>(
    s: &mut [i32],
    b: &Bvh, vertices: &[Vertex], face_indices: &[FaceIdx],
    bx: i32, by: i32, bz: i32, res: i32, n: usize,
    stride_x: usize, stride_y: usize,
    only_ambiguous: bool,
) {
                let mut hits: Vec<f64> = Vec::new();
                let along = |idx: usize| -> f64 { (idx as f64 + 0.5) / res as f64 };
                let along0 = along(0);
                let mut deltas = [0.0f64; 16];
                for r in 0..n { deltas[r] = along(r) - along0; }

                for p in 0..n {
                    for q in 0..n {
                        // (p, q) 为另外两轴的下标；orig 取该行第 0 号采样点。
                        let (orig, base_off, step_off) = match AXIS {
                            // X 行：p=j, q=k
                            0 => (
                                (bx as f64 + along0,
                                 by as f64 + along(p),
                                 bz as f64 + along(q)),
                                (p + 1) * stride_y + (q + 1),
                                stride_x,
                            ),
                            // Y 行：p=i, q=k
                            1 => (
                                (bx as f64 + along(p),
                                 by as f64 + along0,
                                 bz as f64 + along(q)),
                                (p + 1) * stride_x + (q + 1),
                                stride_y,
                            ),
                            // Z 行：p=i, q=j
                            _ => (
                                (bx as f64 + along(p),
                                 by as f64 + along(q),
                                 bz as f64 + along0),
                                (p + 1) * stride_x + (q + 1) * stride_y,
                                1usize,
                            ),
                        };

                        if only_ambiguous {
                            let mut needed = false;
                            for r in 0..n {
                                if s[base_off + (r + 1) * step_off] == 1 {
                                    needed = true;
                                    break;
                                }
                            }
                            if !needed { continue; }
                        }

                        let _ = (vertices, face_indices);
                        collect_axis_hits_axis::<AXIS>(b, orig, &mut hits);
                        if hits.is_empty() { continue; }
                        if hits.len() <= 2 {
                            if hits.len() == 2 && hits[0] > hits[1] { hits.swap(0, 1); }
                            let lo = deltas[..n].partition_point(|&d| hits[0] - d > RAY_EPS);
                            if hits.len() == 1 {
                                for r in 0..lo {
                                    s[base_off + (r + 1) * step_off] += 1;
                                }
                            } else {
                                let hi = deltas[..n].partition_point(|&d| hits[1] - d > RAY_EPS);
                                for r in lo..hi {
                                    s[base_off + (r + 1) * step_off] += 1;
                                }
                            }
                            continue;
                        }
                        // 升序排序后用单调指针推进：delta 递增 ⇒ 满足
                        // `t - delta > RAY_EPS` 的集合只会收缩，故指针不回退。
                        if hits.len() > 2 {
                            hits.sort_unstable_by(f64::total_cmp);
                        } else if hits.len() == 2 && hits[0] > hits[1] {
                            hits.swap(0, 1);
                        }

                        let mut lo = 0usize;
                        for r in 0..n {
                            let delta = deltas[r];
                            while lo < hits.len() && !(hits[lo] - delta > RAY_EPS) {
                                lo += 1;
                            }
                            if (hits.len() - lo) % 2 == 1 {
                                // 该方向投「在内」一票
                                // 有效格索引在被扫掠轴上也要 +1（base_off 不含该轴的 +1）
                                s[base_off + (r + 1) * step_off] += 1;
                            }
                        }
                    }
                }
}

/// 有符号 winding 版的轴向扫掠：把交点 `(t, 符号)` 按 `t` 排序后，
/// 用「后方交点和」单调推进，得到整行每个采样点的 winding，`w != 0` 记一票。
///
/// 判定式与逐点有符号投射一致（`t - delta > RAY_EPS`），只是复用一次遍历。
/// 与奇偶版相同，采用「X、Y 全量 + Z 仅歧义行」的两轴优化（逐位等价）。
fn fill_by_axis_sweeps_signed(
    s: &mut [i32],
    b: &Bvh,
    bx: i32, by: i32, bz: i32, res: i32, n: usize,
    stride_x: usize, stride_y: usize,
) {
                sweep_axis_signed::<0>(s, b, bx, by, bz, res, n, stride_x, stride_y, false);
                sweep_axis_signed::<1>(s, b, bx, by, bz, res, n, stride_x, stride_y, false);
                sweep_axis_signed::<2>(s, b, bx, by, bz, res, n, stride_x, stride_y, true);

                for i in 0..n {
                    let ioff = (i + 1) * stride_x;
                    for j in 0..n {
                        let joff = ioff + (j + 1) * stride_y;
                        for k in 0..n {
                            let idx = joff + k + 1;
                            s[idx] = (s[idx] >= 2) as i32;
                        }
                    }
                }
}

/// 单个轴向的扫掠投票（有符号 winding 版），`only_ambiguous` 语义同上。
#[allow(clippy::too_many_arguments)]
fn sweep_axis_signed<const AXIS: usize>(
    s: &mut [i32],
    b: &Bvh,
    bx: i32, by: i32, bz: i32, res: i32, n: usize,
    stride_x: usize, stride_y: usize,
    only_ambiguous: bool,
) {
                let mut hits: Vec<(f64, i32)> = Vec::new();
                let along = |idx: usize| -> f64 { (idx as f64 + 0.5) / res as f64 };
                let along0 = along(0);
                let mut deltas = [0.0f64; 16];
                for r in 0..n { deltas[r] = along(r) - along0; }

                for p in 0..n {
                    for q in 0..n {
                        let (orig, base_off, step_off) = match AXIS {
                            0 => (
                                (bx as f64 + along0,
                                 by as f64 + along(p),
                                 bz as f64 + along(q)),
                                (p + 1) * stride_y + (q + 1),
                                stride_x,
                            ),
                            1 => (
                                (bx as f64 + along(p),
                                 by as f64 + along0,
                                 bz as f64 + along(q)),
                                (p + 1) * stride_x + (q + 1),
                                stride_y,
                            ),
                            _ => (
                                (bx as f64 + along(p),
                                 by as f64 + along(q),
                                 bz as f64 + along0),
                                (p + 1) * stride_x + (q + 1) * stride_y,
                                1usize,
                            ),
                        };

                        if only_ambiguous {
                            let mut needed = false;
                            for r in 0..n {
                                if s[base_off + (r + 1) * step_off] == 1 {
                                    needed = true;
                                    break;
                                }
                            }
                            if !needed { continue; }
                        }

                        collect_axis_hits_signed_axis::<AXIS>(b, orig, &mut hits);
                        if hits.is_empty() { continue; }
                        if hits.len() <= 2 {
                            if hits.len() == 2 && hits[0].0 > hits[1].0 { hits.swap(0, 1); }
                            let lo0 = deltas[..n].partition_point(|&d| hits[0].0 - d > RAY_EPS);
                            if hits.len() == 1 {
                                let s0 = hits[0].1;
                                if s0 != 0 {
                                    for r in 0..lo0 {
                                        s[base_off + (r + 1) * step_off] += 1;
                                    }
                                }
                            } else {
                                let lo1 = deltas[..n].partition_point(|&d| hits[1].0 - d > RAY_EPS);
                                let (s0, s1) = (hits[0].1, hits[1].1);
                                if s0 + s1 != 0 {
                                    for r in 0..lo0 {
                                        s[base_off + (r + 1) * step_off] += 1;
                                    }
                                }
                                if s1 != 0 {
                                    for r in lo0..lo1 {
                                        s[base_off + (r + 1) * step_off] += 1;
                                    }
                                }
                            }
                            continue;
                        }
                        if hits.len() > 2 {
                            hits.sort_unstable_by(|a, b| f64::total_cmp(&a.0, &b.0));
                        } else if hits.len() == 2 && hits[0].0 > hits[1].0 {
                            hits.swap(0, 1);
                        }

                        // `w_rest` = 仍在采样点前方的交点符号和；delta 递增 ⇒ 只减不增。
                        let mut w_rest: i32 = hits.iter().map(|h| h.1).sum();
                        let mut lo = 0usize;
                        for r in 0..n {
                            let delta = deltas[r];
                            while lo < hits.len() && !(hits[lo].0 - delta > RAY_EPS) {
                                w_rest -= hits[lo].1;
                                lo += 1;
                            }
                            if w_rest != 0 {
                                s[base_off + (r + 1) * step_off] += 1;
                            }
                        }
                    }
                }
}

pub(crate) fn prefsum_from_inside(
        vertices: &[Vertex], face_indices: &[FaceIdx],
        bx: i32, by: i32, bz: i32, res: i32,
        cd: Option<&ConvexData>, bvh: Option<&Bvh>,
        solid: bool,
    ) -> variant_core::PrefSum3D {
        let n = res as usize;
        let stride_y = n + 1;
        let stride_x = (n + 1) * (n + 1);
        let total = (n + 1) * (n + 1) * (n + 1);

        let mut s = variant_core::take_buf(total);

        if cd.is_some() || bvh.is_none() {
            for i in 0..res {
                let vx = bx as f64 + (i as f64 + 0.5) / res as f64;
                let ix = (i as usize + 1) * stride_x;
                for j in 0..res {
                    let vy = by as f64 + (j as f64 + 0.5) / res as f64;
                    let ixy = ix + (j as usize + 1) * stride_y;
                    for k in 0..res {
                        let vz = bz as f64 + (k as f64 + 0.5) / res as f64;
                        let val = if solid && cd.is_none() {
                            // 实体模式：逐点有符号 winding（重叠区填充率也正确）
                            if test_inside_bvh_solid(bvh.unwrap(), vertices, face_indices, vx, vy, vz) { 1 } else { 0 }
                        } else if test_inside(vertices, face_indices, vx, vy, vz, cd, bvh) { 1 } else { 0 };
                        let idx = ixy + (k as usize + 1);
                        accumulate(&mut s, idx, val, stride_x, stride_y);
                    }
                }
            }
        } else {
            let b = bvh.unwrap();
            // 轴向扫掠填 0/1（详见 fill_by_axis_sweeps 文档）；
            // 实体模式用有符号版（winding != 0），保证重叠区/空腔的填充率与分类一致。
            if solid {
                fill_by_axis_sweeps_signed(&mut s, b, bx, by, bz, res, n, stride_x, stride_y);
            } else {
                fill_by_axis_sweeps(&mut s, b, vertices, face_indices,
                    bx, by, bz, res, n, stride_x, stride_y);
            }
            // 第二遍：前缀和（升序遍历，左侧/下侧已计算）。
            for i in 0..res {
                let ix = (i as usize + 1) * stride_x;
                for j in 0..res {
                    let ixy = ix + (j as usize + 1) * stride_y;
                    for k in 0..res {
                        let idx = ixy + (k as usize + 1);
                        let base = s[idx];
                        accumulate(&mut s, idx, base, stride_x, stride_y);
                    }
                }
            }
        }
        variant_core::PrefSum3D::from_buf(s, res)
    }

/// 深轮采样的两级加速表查找。
///
/// `fine`：细一级的加速表（例如 r32 轮得到的 32³ 表）——优先使用；
/// `coarse`：旧行为使用的 16³ 表（可选）——当细表为 0（需实测区）时回退，
/// 保证旧实现所有「推断」样本在未新增推断的层次上**取值逐位不变**。
///
/// 返回 0 = 需实测；1 = 全内；2 = 全外。
#[inline]
fn deep_lookup(
    fine: (&[u8], i32),
    coarse: Option<(&[u8], i32)>,
    i: i32, j: i32, k: i32,
    target_res: i32,
) -> u8 {
    let (fmap, fres) = fine;
    let fs = target_res / fres;
    let fi = (i / fs) as usize;
    let fj = (j / fs) as usize;
    let fk = (k / fs) as usize;
    let d = fmap[(fi * fres as usize + fj) * fres as usize + fk];
    if d != 0 {
        return d;
    }
    if let Some((cmap, cres)) = coarse {
        let cs = target_res / cres;
        let ci = (i / cs) as usize;
        let cj = (j / cs) as usize;
        let ck = (k / cs) as usize;
        return cmap[(ci * cres as usize + cj) * cres as usize + ck];
    }
    0
}

/// 计算单个采样点的最终值：优先查细表/粗表，仍需实测时逐点投射。
#[inline]
#[allow(clippy::too_many_arguments)]
fn deep_sample(
    vertices: &[Vertex], face_indices: &[FaceIdx],
    bvh: Option<&Bvh>, cd: Option<&ConvexData>,
    vx: f64, vy: f64, vz: f64,
    fine: (&[u8], i32), coarse: Option<(&[u8], i32)>,
    i: i32, j: i32, k: i32, target_res: i32,
    solid: bool,
) -> i32 {
    // `deep_lookup` 已包含「细表为 0 时回退粗表」的语义，返回 0 即两级都无定论。
    match deep_lookup(fine, coarse, i, j, k, target_res) {
        1 => 1,
        2 => 0,
        _ => {
            let inside = if solid && cd.is_none() {
                test_inside_bvh_solid(bvh.expect("实体模式必然有 BVH"), vertices, face_indices, vx, vy, vz)
            } else {
                test_inside(vertices, face_indices, vx, vy, vz, cd, bvh)
            };
            if inside { 1 } else { 0 }
        }
    }
}

/// 深轮（32³/64³）前缀和构建。
///
/// `fine`/`coarse` 见 [`deep_lookup`]。BVH 路径对连续 4 个 k 采样点用
/// `test_inside_bvh4` 批处理（2-of-3 多数表决 + 提前放弃）。
#[allow(clippy::too_many_arguments)]
pub(crate) fn prefsum_from_inside_deep(
        vertices: &[Vertex], face_indices: &[FaceIdx],
        bx: i32, by: i32, bz: i32,
        target_res: i32,
        fine: (&[u8], i32), coarse: Option<(&[u8], i32)>,
        cd: Option<&ConvexData>, bvh: Option<&Bvh>,
        solid: bool,
            // GPU 稀疏批量采样器（None = 纯 CPU；失败自动回退，不改变输出语义）。
            gpu: Option<&dyn crate::gpu::GpuDeepSampler>,
    ) -> variant_core::PrefSum3D {
        let n = target_res as usize;
        let stride_y = n + 1;
        let stride_x = (n + 1) * (n + 1);
        let total = (n + 1) * (n + 1) * (n + 1);
        let mut s = variant_core::take_buf(total);        // ---- GPU 深轮稀疏快路径 ----
        // 只把「deep_lookup == 0（无法推断、必须实测）」的样本索引交给 GPU；
        // 推断样本仍走原 deep_map 推断。GPU 失败/守卫样本回退 CPU f64。
        // 输出等价性：实测样本要么取 GPU 位（未守卫，已验证与 f64 一致），
        // 要么由 CPU f64 复核（守卫样本）——与纯 CPU 路径逐位一致。
        if cd.is_none() {
            if let (Some(sampler), Some(b)) = (gpu, bvh) {
                if target_res == 32 || target_res == 64 {
                    let nn = target_res as u32;
                    let mut need: Vec<u32> = Vec::new();
                    for i in 0..target_res {
                        for j in 0..target_res {
                            for k in 0..target_res {
                                if deep_lookup(fine, coarse, i, j, k, target_res) == 0 {
                                    need.push((i as u32 * nn + j as u32) * nn + k as u32);
                                }
                            }
                        }
                    }
                    let mut outcome: Option<crate::gpu::SparseOutcome> = None;
                    let mut gpu_ok = true;
                    if !need.is_empty() {
                        match sampler.sample_sparse([bx, by, bz], nn, solid, &need) {
                            Some(o) => outcome = Some(o),
                            None => gpu_ok = false,
                        }
                    }
                    if gpu_ok {
                        let mut m: usize = 0;
                        for i in 0..target_res {
                            let vx = bx as f64 + (i as f64 + 0.5) / target_res as f64;
                            let ix = (i as usize + 1) * stride_x;
                            for j in 0..target_res {
                                let vy = by as f64 + (j as f64 + 0.5) / target_res as f64;
                                let ixy = ix + (j as usize + 1) * stride_y;
                                for k in 0..target_res {
                                    let val = match deep_lookup(fine, coarse, i, j, k, target_res) {
                                        1 => 1,
                                        2 => 0,
                                        _ => {
                                            let (inside, guarded) = match &outcome {
                                                Some(o) => (o.inside_at(m), o.guarded_at(m)),
                                                None => (false, true),
                                            };
                                            let v = if guarded {
                                                let vz = bz as f64 + (k as f64 + 0.5) / target_res as f64;
                                                if solid {
                                                    test_inside_bvh_solid(b, vertices, face_indices, vx, vy, vz)
                                                } else {
                                                    test_inside(vertices, face_indices, vx, vy, vz, cd, bvh)
                                                }
                                            } else {
                                                inside
                                            };
                                            m += 1;
                                            if v { 1 } else { 0 }
                                        }
                                    };
                                    let idx = ixy + (k as usize + 1);
                                    accumulate(&mut s, idx, val, stride_x, stride_y);
                                }
                            }
                        }
                        return variant_core::PrefSum3D::from_buf(s, target_res);
                    }
                }
            }
        }


        if cd.is_some() || bvh.is_none() {
            for i in 0..target_res {
                let vx = bx as f64 + (i as f64 + 0.5) / target_res as f64;
                let ix = (i as usize + 1) * stride_x;
                for j in 0..target_res {
                    let vy = by as f64 + (j as f64 + 0.5) / target_res as f64;
                    let ixy = ix + (j as usize + 1) * stride_y;
                    for k in 0..target_res {
                        let vz = bz as f64 + (k as f64 + 0.5) / target_res as f64;
                        let val = deep_sample(
                            vertices, face_indices, bvh, cd, vx, vy, vz,
                            fine, coarse, i, j, k, target_res, solid,
                        );
                        let idx = ixy + (k as usize + 1);
                        accumulate(&mut s, idx, val, stride_x, stride_y);
                    }
                }
            }
        } else {
            let b = bvh.unwrap();
            for i in 0..target_res {
                let vx = bx as f64 + (i as f64 + 0.5) / target_res as f64;
                let ix = (i as usize + 1) * stride_x;
                for j in 0..target_res {
                    let vy = by as f64 + (j as f64 + 0.5) / target_res as f64;
                    let ixy = ix + (j as usize + 1) * stride_y;
                    let mut k = 0i32;
                    while k + 3 < target_res {
                        let ds = [
                            deep_lookup(fine, coarse, i, j, k, target_res),
                            deep_lookup(fine, coarse, i, j, k + 1, target_res),
                            deep_lookup(fine, coarse, i, j, k + 2, target_res),
                            deep_lookup(fine, coarse, i, j, k + 3, target_res),
                        ];
                        let any_need = ds.iter().any(|&d| d == 0);
                        let results = if any_need {
                            if solid {
                                test_inside_bvh4_solid(b, &[
                                (vx, vy, bz as f64 + (k as f64 + 0.5) / target_res as f64),
                                (vx, vy, bz as f64 + ((k + 1) as f64 + 0.5) / target_res as f64),
                                (vx, vy, bz as f64 + ((k + 2) as f64 + 0.5) / target_res as f64),
                                (vx, vy, bz as f64 + ((k + 3) as f64 + 0.5) / target_res as f64),
                                ])
                            } else {
                                test_inside_bvh4(b, vertices, face_indices, &[
                                    (vx, vy, bz as f64 + (k as f64 + 0.5) / target_res as f64),
                                    (vx, vy, bz as f64 + ((k + 1) as f64 + 0.5) / target_res as f64),
                                    (vx, vy, bz as f64 + ((k + 2) as f64 + 0.5) / target_res as f64),
                                    (vx, vy, bz as f64 + ((k + 3) as f64 + 0.5) / target_res as f64),
                                ])
                            }
                        } else { [false; 4] };
                        for q in 0i32..4 {
                            let val = match ds[q as usize] {
                                1 => 1,
                                2 => 0,
                                _ => if results[q as usize] { 1 } else { 0 },
                            };
                            let idx = ixy + ((k + q) as usize + 1);
                            accumulate(&mut s, idx, val, stride_x, stride_y);
                        }
                        k += 4;
                    }
                    for k2 in k..target_res {
                        let vz = bz as f64 + (k2 as f64 + 0.5) / target_res as f64;
                        let val = deep_sample(
                            vertices, face_indices, bvh, cd, vx, vy, vz,
                            fine, coarse, i, j, k2, target_res, solid,
                        );
                        let idx = ixy + (k2 as usize + 1);
                        accumulate(&mut s, idx, val, stride_x, stride_y);
                    }
                }
            }
        }
        variant_core::PrefSum3D::from_buf(s, target_res)
    }
