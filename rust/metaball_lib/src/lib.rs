//! 元球体素化(线段源 + 空间桶化):
//! - Source 统一为"线段"(端点 + 半径);球 = 两端点相同的退化线段 —— 两点远时
//!   线段场自动覆盖(点到线段距离),管线连续无空隙(元柱/胶囊)。
//! - field_at 空间桶化:源按 cell=2×最大半径 入桶(线段按 bbox 跨桶入条目),
//!   采样点只查 27 邻域桶并对源 id 去重 —— 场采样从 O(源数) → O(邻域源数)。
//! - 球路径数学与旧实现逐位一致(退化线段距离 = 点到点),#[cfg(test)] 保留
//!   reference 实现对拍。

use rayon::prelude::*;
use std::collections::HashMap;
use std::sync::atomic::{AtomicI32, Ordering};

use variant_core::TYPE_FULL;
const THRESHOLD_DEFAULT: f64 = 0.5;

/// 线段源(球 = 两端点相同)。
#[derive(Clone, Copy)]
struct Source { x0: f64, y0: f64, z0: f64, x1: f64, y1: f64, z1: f64, radius: f64 }

impl Source {
    fn sphere(x: f64, y: f64, z: f64, r: f64) -> Source {
        Source { x0: x, y0: y, z0: z, x1: x, y1: y, z1: z, radius: r }
    }
    fn segment(x0: f64, y0: f64, z0: f64, x1: f64, y1: f64, z1: f64, r: f64) -> Source {
        Source { x0, y0, z0, x1, y1, z1, radius: r }
    }
    /// 点到源的距离平方(线段:点到线段距离,端点 clamp)。
    fn dist2(&self, px: f64, py: f64, pz: f64) -> f64 {
        let vx = self.x1 - self.x0;
        let vy = self.y1 - self.y0;
        let vz = self.z1 - self.z0;
        let l2 = vx * vx + vy * vy + vz * vz;
        let wx = px - self.x0;
        let wy = py - self.y0;
        let wz = pz - self.z0;
        let t = if l2 < 1e-12 { 0.0 } else {
            let tt = (wx * vx + wy * vy + wz * vz) / l2;
            if tt < 0.0 { 0.0 } else if tt > 1.0 { 1.0 } else { tt }
        };
        let ex = wx - t * vx;
        let ey = wy - t * vy;
        let ez = wz - t * vz;
        ex * ex + ey * ey + ez * ez
    }
    /// 源对采样点的场贡献(与球场公式逐位一致: t=1−(d/r)², 贡献 t²)。
    fn contrib(&self, px: f64, py: f64, pz: f64) -> f64 {
        let d2 = self.dist2(px, py, pz);
        let r2 = self.radius * self.radius;
        if d2 < r2 {
            let t = 1.0 - d2 / r2;
            t * t
        } else {
            0.0
        }
    }
}

/// 空间桶索引(cell = 2×最大半径;27 邻域完整覆盖采样点 2r 内的源)。
struct FieldGrid {
    sources: Vec<Source>,
    cell: f64,
    buckets: HashMap<i64, Vec<usize>>,
}

impl FieldGrid {
    fn new(sources: Vec<Source>) -> FieldGrid {
        let max_r = sources.iter().map(|s| s.radius).fold(0.0, f64::max).max(0.001);
        let cell = max_r * 2.0;
        let mut buckets: HashMap<i64, Vec<usize>> = HashMap::new();
        for (id, s) in sources.iter().enumerate() {
            // 线段源: 沿线段步进 cell 采样入桶(覆盖线段经过的全部桶)
            let vx = s.x1 - s.x0;
            let vy = s.y1 - s.y0;
            let vz = s.z1 - s.z0;
            let len = (vx * vx + vy * vy + vz * vz).sqrt();
            let steps = if len < 1e-9 { 1 } else { (len / cell).ceil() as i32 };
            for i in 0..=steps {
                let t = if steps == 0 { 0.0 } else { i as f64 / steps as f64 };
                let px = s.x0 + vx * t;
                let py = s.y0 + vy * t;
                let pz = s.z0 + vz * t;
                buckets.entry(key(px / cell, py / cell, pz / cell)).or_default().push(id);
            }
        }
        FieldGrid { sources, cell, buckets }
    }

    /// 场值:27 邻域桶内源贡献(源 id 去重) − 基准阈值。
    fn field_at(&self, px: f64, py: f64, pz: f64) -> f64 {
        let inv = 1.0 / self.cell;
        let bx = (px * inv).floor() as i64;
        let by = (py * inv).floor() as i64;
        let bz = (pz * inv).floor() as i64;
        let mut seen = [usize::MAX; 128];
        let mut nseen = 0usize;
        let mut sum = 0.0;
        for dz in -1..=1i64 {
            for dy in -1..=1i64 {
                for dx in -1..=1i64 {
                    let Some(bucket) = self.buckets.get(&key_i64(bx + dx, by + dy, bz + dz)) else { continue };
                    for &id in bucket {
                        let mut dup = false;
                        for &s in &seen[..nseen] {
                            if s == id { dup = true; break; }
                        }
                        if dup { continue; }
                        if nseen < seen.len() {
                            seen[nseen] = id;
                            nseen += 1;
                        }
                        sum += self.sources[id].contrib(px, py, pz);
                    }
                }
            }
        }
        sum - THRESHOLD_DEFAULT
    }
}

fn key(bx: f64, by: f64, bz: f64) -> i64 {
    key_i64(bx as i64, by as i64, bz as i64)
}

fn key_i64(bx: i64, by: i64, bz: i64) -> i64 {
    let lx = bx & 0x1FFFFF;
    let ly = by & 0x1FFFFF;
    let lz = bz & 0x1FFFFF;
    (lz << 42) | (ly << 21) | lx
}

fn gradient(grid: &FieldGrid, px: f64, py: f64, pz: f64) -> (f64, f64, f64) {
    let eps = 0.05;
    let f0 = grid.field_at(px, py, pz);
    (grid.field_at(px + eps, py, pz) - f0,
     grid.field_at(px, py + eps, pz) - f0,
     grid.field_at(px, py, pz + eps) - f0)
}

fn classify_block(grid: &FieldGrid, threshold: f64, bx: i32, by: i32, bz: i32) -> (u8, f64) {
    let mut inside = 0; let mut total = 0u32;
    for ix in 0..4 { let px = bx as f64 + (ix as f64 + 0.5) / 4.0;
    for iy in 0..4 { let py = by as f64 + (iy as f64 + 0.5) / 4.0;
    for iz in 0..4 { let pz = bz as f64 + (iz as f64 + 0.5) / 4.0;
        total += 1;
        if grid.field_at(px, py, pz) >= threshold { inside += 1; }
    }}}
    let grad = gradient(grid, bx as f64 + 0.5, by as f64 + 0.5, bz as f64 + 0.5);
    let len = (grad.0 * grad.0 + grad.1 * grad.1 + grad.2 * grad.2).sqrt();
    let ny_ratio = if len > 1e-10 { grad.1.abs() / len } else { 0.0 };
    let cos45: f64 = 0.7071067811865476;
    let penalty = if ny_ratio >= cos45 { 1.0 } else { 1.0 + (cos45 - ny_ratio) / cos45 };
    let cls = if inside == total { 2 } else if inside == 0 { 0 } else { 1 };
    (cls, penalty.clamp(1.0, 2.0))
}

/// 变体匹配委托 variant_core(统一几何: trapdoor/piston 以 voxel 定义为准)。
/// 返回 (ty, fill);内部块返回 (TYPE_FULL, 100)。
fn pick_variant(grid: &FieldGrid, threshold: f64, totals: &[[i32; 70]; 3],
                bx: i32, by: i32, bz: i32, slab_penalty: f64,
                variant_mask: i32,
                voxel_eps: f32) -> Option<(i32, i32)> {
    let wall_allowed = slab_penalty > 1.01;
    let mut active = variant_core::active_variants_mask(variant_mask, wall_allowed);

    for (ri, &r) in [16i32, 32i32, 64i32].iter().enumerate() {
        let ps = variant_core::PrefSum3D::build_with(r, &mut |i, j, k| {
            grid.field_at(
                bx as f64 + (i as f64 + 0.5) / r as f64,
                by as f64 + (j as f64 + 0.5) / r as f64,
                bz as f64 + (k as f64 + 0.5) / r as f64) >= threshold
        });
        let h = r / 2;
        let full = ps.query(0, r, 0, r, 0, r);
        let fill_pct = (full as i64 * 100 / totals[ri][0] as i64) as i32;

        let mut query = |qx0: i32, qx1: i32, qy0: i32, qy1: i32, qz0: i32, qz1: i32| -> i32 {
            ps.query(qx0, qx1, qy0, qy1, qz0, qz1)
        };

        match variant_core::pick_variant_round(r, h, full, fill_pct,
            slab_penalty as f32, &mut active, &totals[ri], voxel_eps, &mut query) {
            variant_core::RoundResult::Finish(v) => return v,
            variant_core::RoundResult::Next => {}
        }
    }
    None
}

/// 球源入口(4 元组 x,y,z,r;数学与旧实现逐位一致 —— 球 = 退化线段)。
pub fn metaball_voxelize(
    sources_raw: &[f64],
    threshold: f32,
    min_x: i32, max_x: i32, min_y: i32, max_y: i32, min_z: i32, max_z: i32,
    variant_mask: i32,
    voxel_eps: f32,
) -> Vec<i32> {
    let count = sources_raw.len() / 4;
    let mut sources: Vec<Source> = Vec::with_capacity(count);
    for i in 0..count {
        let off = i * 4;
        sources.push(Source::sphere(sources_raw[off], sources_raw[off + 1], sources_raw[off + 2], sources_raw[off + 3]));
    }
    run(&sources, threshold,
        min_x, max_x, min_y, max_y, min_z, max_z,
        variant_mask, voxel_eps)
}

/// 线段源入口(7 元组 x0,y0,z0,x1,y1,z1,r)。
pub fn metaball_voxelize_segments(
    sources_raw: &[f64],
    threshold: f32,
    min_x: i32, max_x: i32, min_y: i32, max_y: i32, min_z: i32, max_z: i32,
    variant_mask: i32,
    voxel_eps: f32,
) -> Vec<i32> {
    let count = sources_raw.len() / 7;
    let mut sources: Vec<Source> = Vec::with_capacity(count);
    for i in 0..count {
        let off = i * 7;
        sources.push(Source::segment(
            sources_raw[off], sources_raw[off + 1], sources_raw[off + 2],
            sources_raw[off + 3], sources_raw[off + 4], sources_raw[off + 5],
            sources_raw[off + 6]));
    }
    run(&sources, threshold,
        min_x, max_x, min_y, max_y, min_z, max_z,
        variant_mask, voxel_eps)
}

fn run(sources: &[Source], threshold: f32,
       min_x: i32, max_x: i32, min_y: i32, max_y: i32, min_z: i32, max_z: i32,
    variant_mask: i32,
       voxel_eps: f32) -> Vec<i32> {
    let threshold = threshold as f64;

    let (bx_min, bx_max, by_min, by_max, bz_min, bz_max) = if min_x == max_x {
        let mut mi = (f64::MAX, f64::MAX, f64::MAX); let mut ma = (f64::MIN, f64::MIN, f64::MIN);
        for s in sources {
            let rx = s.x0.min(s.x1); let ry = s.y0.min(s.y1); let rz = s.z0.min(s.z1);
            let rx2 = s.x0.max(s.x1); let ry2 = s.y0.max(s.y1); let rz2 = s.z0.max(s.z1);
            if rx - s.radius < mi.0 { mi.0 = rx - s.radius; } if rx2 + s.radius > ma.0 { ma.0 = rx2 + s.radius; }
            if ry - s.radius < mi.1 { mi.1 = ry - s.radius; } if ry2 + s.radius > ma.1 { ma.1 = ry2 + s.radius; }
            if rz - s.radius < mi.2 { mi.2 = rz - s.radius; } if rz2 + s.radius > ma.2 { ma.2 = rz2 + s.radius; }
        }
        (mi.0.floor() as i32, ma.0.ceil() as i32,
         mi.1.floor() as i32, ma.1.ceil() as i32,
         mi.2.floor() as i32, ma.2.ceil() as i32)
    } else { (min_x, max_x, min_y, max_y, min_z, max_z) };

    let grid = FieldGrid::new(sources.to_vec());
    let totals = variant_core::precompute_totals();

    let xs: Vec<i32> = (bx_min..=bx_max).collect();
    let ys: Vec<i32> = (by_min..=by_max).collect();
    let zs: Vec<i32> = (bz_min..=bz_max).collect();

    let candidate = AtomicI32::new(0);
    let interior_c = AtomicI32::new(0);
    let edge_c = AtomicI32::new(0);
    let air_c = AtomicI32::new(0);
    let cand16 = AtomicI32::new(0);
    let cand32 = AtomicI32::new(0);
    let cand64 = AtomicI32::new(0);

    let mut flats: Vec<(i32, i32, i32)> = Vec::new();
    for &x in &xs { for &y in &ys { for &z in &zs { flats.push((x, y, z)); } } }

    let t_pass = std::time::Instant::now();
    let results: Vec<Option<(i32, i32, i32, i32, i32)>> = flats.par_iter().map(|&(x, y, z)| {
        candidate.fetch_add(1, Ordering::Relaxed);
        let (cls, penalty) = classify_block(&grid, threshold, x, y, z);
        match cls {
            2 => { interior_c.fetch_add(1, Ordering::Relaxed); Some((x, y, z, TYPE_FULL, -1)) }
            0 => { air_c.fetch_add(1, Ordering::Relaxed); None }
            _ => {
                edge_c.fetch_add(1, Ordering::Relaxed);
                let matched = pick_variant(&grid, threshold, &totals,
                    x, y, z, penalty,
                    variant_mask,
                    voxel_eps);
                if let Some((ty, fill)) = matched {
                    match ty {
                        0..=2 => { cand16.fetch_add(1, Ordering::Relaxed); }
                        3..=38 => { cand32.fetch_add(1, Ordering::Relaxed); }
                        _ => { cand64.fetch_add(1, Ordering::Relaxed); }
                    }
                    Some((x, y, z, ty, fill))
                } else {
                    None
                }
            }
        }
    }).collect();

    let hit = interior_c.load(Ordering::Relaxed) + edge_c.load(Ordering::Relaxed);
    // ---- 统计头（12 项，与 voxel_lib::voxelize 及 Java VoxelizationHelper.Header 对齐）----
    //
    // Phase 5 修正：[1] 此前误填线程数（与 [0] 重复），现改为真实核数，
    // 与 voxel_lib 的 core_count 语义一致；[3] 此前恒 0，现填整个并行段耗时。
    // [2] preclass_ms 保持 0 —— 本实现把「分类」与「变体匹配」融合在同一个
    // par_iter 中（见上方 flats.par_iter()），无法分离两阶段耗时；
    // 匹配为主导成本，故整段计入 [3] match_ms，使 Java 侧「总计 = [2]+[3]」正确。
    let tc = rayon::current_num_threads() as i32;
    let core_count = std::thread::available_parallelism()
        .map(|n| n.get() as i32)
        .unwrap_or(-1);
    let pass_ms = t_pass.elapsed().as_millis() as i32;

    let mut out: Vec<i32> = vec![tc, core_count, 0, pass_ms,
        candidate.load(Ordering::Relaxed), interior_c.load(Ordering::Relaxed),
        edge_c.load(Ordering::Relaxed), air_c.load(Ordering::Relaxed), hit,
        cand16.load(Ordering::Relaxed), cand32.load(Ordering::Relaxed), cand64.load(Ordering::Relaxed)];

    for r in results { if let Some((x, y, z, ty, fill)) = r { out.push(x); out.push(y); out.push(z); out.push(ty); out.push(fill); } }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    /// reference 场(旧实现:遍历所有源,球公式) —— 对拍 field_at 逐位一致。
    fn reference_field(sources: &[Source], px: f64, py: f64, pz: f64) -> f64 {
        let mut sum = 0.0;
        for s in sources {
            let dx = px - s.x0; let dy = py - s.y0; let dz = pz - s.z0;
            let d2 = dx * dx + dy * dy + dz * dz;
            let r2 = s.radius * s.radius;
            if d2 < r2 {
                let t = 1.0 - d2 / r2;
                sum += t * t;
            }
        }
        sum - 0.5
    }

    #[test]
    fn sphere_field_matches_reference() {
        let sources: Vec<Source> = vec![
            Source::sphere(0.0, 0.0, 0.0, 2.0),
            Source::sphere(3.0, 1.0, -2.0, 1.5),
            Source::sphere(-4.0, 2.0, 5.0, 3.0),
        ];
        let grid = FieldGrid::new(sources.clone());
        let mut rng = 12345u64;
        for _ in 0..2000 {
            rng = rng.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            let px = ((rng >> 16) as i64 % 2000 - 1000) as f64 / 100.0;
            rng = rng.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            let py = ((rng >> 16) as i64 % 2000 - 1000) as f64 / 100.0;
            rng = rng.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            let pz = ((rng >> 16) as i64 % 2000 - 1000) as f64 / 100.0;
            let a = grid.field_at(px, py, pz);
            let b = reference_field(&sources, px, py, pz);
            assert!((a - b).abs() < 1e-9, "sphere field mismatch: {} vs {} at ({},{},{})", a, b, px, py, pz);
        }
    }

    #[test]
    fn segment_field_continuous() {
        // 两端点相距 6 格(大于半径 2 的球覆盖范围):线段场在中点处必须非空
        let sources: Vec<Source> = vec![Source::segment(0.0, 0.0, 0.0, 6.0, 0.0, 0.0, 2.0)];
        let grid = FieldGrid::new(sources.clone());
        for t in 0..=60 {
            let px = t as f64 / 10.0;
            let f = grid.field_at(px, 0.0, 0.0);
            assert!(f > 0.0, "segment field gap at x={}", px);
        }
    }
}
