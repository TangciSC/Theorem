//! 边缘方块的变体选择：按 16/32/64 三级分辨率逐轮匹配，
//! 命中即返回 (类型码, 填充百分比)。
//!
//! 深轮（32/64）是**冷路径**：只有 r16 平票的格子才会进入，但单格代价极高
//! （r64 单格 80~240ms 量级，随网格规模增长；在变体开启的常规场景可占一次调用 60%+），
//! 因此这里做了三件事：
//! - `deep_map` **懒构建**：只有 r16 确实返回 Next 才构建。它只被深轮使用，
//!   而绝大多数格子 r16 即收敛 —— 之前每格无条件构建，NONE 掩码下是纯浪费；
//! - r64 用 r32 轮刚建好的 32³ 前缀和再建一张**更细的加速表**（16→32→64 两级推断），
//!   把 r64 的「需逐点实测」样本数减半以上；细表为 0 时回退旧 16³ 表，保证旧有推断值逐位不变；
//! - 前缀和缓冲由 `variant_core::take_buf` / `PrefSum3D::drop` 成对管理，
//!   每轮结束即归还线程局部池（升级轮直接复用更大的缓冲）。

use crate::geom::{find_slab_penalty, find_slab_penalty_fast, Bvh, ConvexData, FaceIdx, FaceNorm, Vertex};
use crate::mesh_voxel::DeepRoundMode;
use crate::prefsum::{prefsum_from_inside, prefsum_from_inside_deep};
use crate::protocol::{TYPE_COUNT, TYPE_FULL};
use std::sync::atomic::{AtomicI32, Ordering};

/// 由 `res³` 前缀和构建同分辨率 `deep_map`（1=全内/2=全外/0=需实测）。
///
/// 逐子格检查 26 邻域是否同值，仅对内部子格（`i/j/k ∈ 1..res-1`）打标记 ——
/// 边界一圈保守留 0（缺邻居，宁可实测）。深轮据此推断采样值、减少 BVH 实测点。
///
/// **只被深轮使用**：调用点已保证「上一轮返回 Next」后才构造。
fn build_deep_map(ps: &variant_core::PrefSum3D, res: usize) -> Vec<u8> {
    let n = res;
    let mut raw = vec![false; n * n * n];
    for i in 0..n {
        for j in 0..n {
            for k in 0..n {
                raw[(i * n + j) * n + k] =
                    ps.query(i as i32, i as i32 + 1, j as i32, j as i32 + 1, k as i32, k as i32 + 1) == 1;
            }
        }
    }
    let mut deep = vec![0u8; n * n * n];
    for i in 0..n {
        for j in 0..n {
            for k in 0..n {
                let idx = (i * n + j) * n + k;
                let is_inside = raw[idx];
                if i > 0 && i + 1 < n && j > 0 && j + 1 < n && k > 0 && k + 1 < n {
                    let mut all_same = true;
                    'nb: for di in -1isize..=1 {
                        for dj in -1isize..=1 {
                            for dk in -1isize..=1 {
                                if di == 0 && dj == 0 && dk == 0 { continue; }
                                let ni = ((i as isize) + di) as usize;
                                let nj = ((j as isize) + dj) as usize;
                                let nk = ((k as isize) + dk) as usize;
                                if raw[(ni * n + nj) * n + nk] != is_inside {
                                    all_same = false;
                                    break 'nb;
                                }
                            }
                        }
                    }
                    if all_same {
                        deep[idx] = if is_inside { 1 } else { 2 };
                    }
                }
            }
        }
    }
    deep
}

/// 单轮打分：`r` 分辨率的前缀和已建好，做体积查询并调用收敛判定。
///
/// 返回（详细信息版判定结果, 本轮 fill_pct）—— `Next` 时调用方按深轮策略决定是否升级。
fn score_round(
    r: i32,
    ps: &variant_core::PrefSum3D,
    slab_penalty: f32,
    active: &mut Vec<i32>,
    totals_at_res: &[i32; TYPE_COUNT],
    voxel_eps: f32,
) -> (variant_core::RoundResultEx, i32) {
    let h = r / 2;
    let full = ps.query(0, r, 0, r, 0, r);
    let fill_pct = (full as i64 * 100 / totals_at_res[TYPE_FULL as usize] as i64) as i32;
    let mut query = |qx0: i32, qx1: i32, qy0: i32, qy1: i32, qz0: i32, qz1: i32| -> i32 {
        ps.query(qx0, qx1, qy0, qy1, qz0, qz1)
    };
    let res = variant_core::pick_variant_round_ex(
        r, h, full, fill_pct, slab_penalty, active, totals_at_res, voxel_eps, &mut query,
    );
    (res, fill_pct)
}

pub(crate) fn pick_variant(
    vertices: &[Vertex], face_indices: &[FaceIdx], norms: &[FaceNorm],
    x: i32, y: i32, z: i32,
    cd: Option<&ConvexData>, bvh: Option<&Bvh>,
    precomputed_totals: &[[i32; TYPE_COUNT]; 3],
    voxel_eps: f32,
    active_allow: &[i32],
    active_deny: &[i32],
    cand: Option<&[AtomicI32; 3]>,
    // 实体分类模式（影响 EDGE 格填充率计算的单轴判据：winding vs 奇偶）。
    solid: bool,
    // 深轮策略（见 `DeepRoundMode`）。
    mode: DeepRoundMode,
    // GPU 深轮采样器（None = 纯 CPU；GPU 失败会自动回退）。
    gpu: Option<&dyn crate::gpu::GpuDeepSampler>,
) -> Option<(i32, i32)> {
    let cx = x as f64 + 0.5; let cy = y as f64 + 0.5; let cz = z as f64 + 0.5;
    let slab_penalty = if let Some(cd) = cd {
        find_slab_penalty_fast(cd, cx, cy, cz)
    } else {
        find_slab_penalty(vertices, norms, cx, cy, cz)
    };
    let wall_allowed = slab_penalty > 1.01;

    let mut active = if wall_allowed { active_allow.to_vec() } else { active_deny.to_vec() };

    // ---- 第 1 轮：16³ ----
    if let Some(c) = cand { c[0].fetch_add(active.len() as i32, Ordering::Relaxed); }
    let ps16 = prefsum_from_inside(vertices, face_indices, x, y, z, 16, cd, bvh, solid);
    // 显式作用域：`ps16` 必须在进入深轮前释放（缓冲归还 TLS，深轮复用同一块）。
    let (round16, fill16) =
        score_round(16, &ps16, slab_penalty, &mut active, &precomputed_totals[0], voxel_eps);
    match round16 {
        variant_core::RoundResultEx::Finish(v) => return v,
        variant_core::RoundResultEx::Next { best_ty, .. } => {
            // 模式 D：关闭全部深轮，r16 平票就地取最高分（fill 用 r16 的）
            if mode == DeepRoundMode::Off {
                return Some((best_ty, fill16));
            }
        }
    }

    // ---- 第 2 轮：32³（仅平票升级时进入）----
    // 懒构建：到这里才确认需要深轮，才支付 16³ 加速表的构造成本。
    let deep_map = build_deep_map(&ps16, 16);
    drop(ps16);

    if let Some(c) = cand { c[1].fetch_add(active.len() as i32, Ordering::Relaxed); }
    let ps32 = prefsum_from_inside_deep(
        vertices, face_indices, x, y, z, 32, (&deep_map, 16), None, cd, bvh, solid, gpu,
    );
    let (round32, fill32) =
        score_round(32, &ps32, slab_penalty, &mut active, &precomputed_totals[1], voxel_eps);
    match round32 {
        variant_core::RoundResultEx::Finish(v) => return v,
        variant_core::RoundResultEx::Next { best_ty, cross_family } => {
            // 模式 C：跑完 r32 但永不升级 r64 —— r32 平票直接取最高分。
            if mode == DeepRoundMode::NoR64 {
                return Some((best_ty, fill32));
            }
            // 模式 B（默认）：仅跨变体族的平票才值得升级 r64；
            // 同族平票（例如楼梯朝向）就地取最高分，视觉族不变。
            if mode == DeepRoundMode::CrossFamily && !cross_family {
                return Some((best_ty, fill32));
            }
        }
    }

    // ---- 第 3 轮：64³ ----
    // A2：用刚建好的 32³ 前缀和再建一张**更细**的 32³ 加速表给 r64 用。
    // 细表为 0（需实测）时回退到旧的 16³ 表，保证旧实现已有的「推断值」逐位不变；
    // 新增的推断只发生在「16 级非均匀、32 级均匀」的子格上（由审计统计错配率）。
    let deep_map32 = build_deep_map(&ps32, 32);
    drop(ps32);

    if let Some(c) = cand { c[2].fetch_add(active.len() as i32, Ordering::Relaxed); }
    let ps64 = prefsum_from_inside_deep(
        vertices, face_indices, x, y, z, 64, (&deep_map32, 32), Some((&deep_map, 16)), cd, bvh, solid, gpu,
    );
    let (round64, _fill64) =
        score_round(64, &ps64, slab_penalty, &mut active, &precomputed_totals[2], voxel_eps);
    match round64 {
        variant_core::RoundResultEx::Finish(v) => v,
        // 理论不可达：r == 64 时 variant_core 必返回 Finish。保守回退为不放方块。
        variant_core::RoundResultEx::Next { .. } => None,
    }
}
