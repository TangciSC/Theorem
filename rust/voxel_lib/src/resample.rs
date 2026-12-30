//! 无差笔刷重采样（MimicBrush）：2D 二值图案 → 分层方块类型码。
//!
//! **注意：本模块走 80 码协议**（函数内 `const TYPES = 80`），与
//! `crate::protocol` 的 70 码形状变体协议**互不兼容** —— 同一个码 27 在两套里
//! 分别是「活板门关闭下半」与「活塞」。两者共用裸 `i32`，编译器无法区分。
//!
//! 本模块不依赖 geom / prefsum / variant_pick，完全自包含。

use rayon::prelude::*;

/// 无差笔刷重采样(与 MimicResampler.java 位集评分逐位一致):
/// 绘制画布二值图案经最近邻映射到匹配层(每体素格 32x32 子像素),
/// 逐层贪心组合候选 mask(score = 命中剩余 - 误置图案外),互补扣除,
/// 相邻相同类型码合并,最终按 mask 面积升序(稳定)。rayon 按行并行。
///
/// grid 为 drawGrid 子区域(行主序,局部坐标,1=实心),gx0/gy0 为其全局偏移;
/// 体素格范围 [vx0..=vx1] x [vy0..=vy1] 的结果写入 out(平铺 [y][layer][x],
/// 每行 layers*voxel_size 连续,0=空);范围外 out 保持原值(增量复用)。
/// 越界采样点按空处理(Java 侧已含 1 格 margin)。
pub fn resample(
    grid: &[u8],
    grid_w: usize,
    grid_h: usize,
    gx0: usize,
    gy0: usize,
    draw_size: usize,
    voxel_size: usize,
    layers: usize,
    complementary: bool,
    enabled: &[u8],
    masks: &[u64],
    areas: &[i32],
    vx0: usize,
    vy0: usize,
    vx1: usize,
    vy1: usize,
    out: &mut [i32],
) {
    const MATCH_SCALE: usize = 32;
    const WORDS: usize = 16;
    const TYPES: usize = 80;

    if vx1 < vx0 || vy1 < vy0 {
        return;
    }
    let match_size = voxel_size * MATCH_SCALE;
    let row_len = layers * voxel_size;
    let start = vy0 * row_len;
    let end = (vy1 + 1) * row_len;
    let rows_slice = &mut out[start..end];

    rows_slice.par_chunks_mut(row_len).enumerate().for_each(|(i, row)| {
        let py = vy0 + i;
        let y0 = py * MATCH_SCALE;
        for px in vx0..=vx1 {
            let x0 = px * MATCH_SCALE;

            // 采样该格 MATCH_SCALE^2 覆盖图案为位集
            let mut pat = [0u64; WORDS];
            let mut covered = 0usize;
            for sy in 0..MATCH_SCALE {
                let dgy = (y0 + sy) * draw_size / match_size;
                let ly = dgy.saturating_sub(gy0);
                if ly >= grid_h {
                    continue;
                }
                let row_base = ly * grid_w;
                for sx in 0..MATCH_SCALE {
                    let dgx = (x0 + sx) * draw_size / match_size;
                    let lx = dgx.saturating_sub(gx0);
                    if lx < grid_w && grid[row_base + lx] != 0 {
                        let idx = sy * MATCH_SCALE + sx;
                        pat[idx >> 6] |= 1u64 << (idx & 63);
                        covered += 1;
                    }
                }
            }
            if covered == 0 {
                continue;
            }

            // 逐层贪心:score = 命中剩余覆盖 - 误置图案外
            let mut rem = pat;
            let mut stack = [0i32; 6];
            let mut stack_len = 0usize;
            for _ in 0..layers.min(6) {
                let mut best_score: i64 = 0;
                let mut best_type = 0usize;
                for t in 1..TYPES {
                    if enabled[t] == 0 {
                        continue;
                    }
                    let mb = &masks[t * WORDS..(t + 1) * WORDS];
                    let mut hits: i64 = 0;
                    let mut misses: i64 = 0;
                    for w in 0..WORDS {
                        hits += (mb[w] & rem[w]).count_ones() as i64;
                        misses += (mb[w] & !(rem[w] | pat[w])).count_ones() as i64;
                    }
                    let score = hits - misses;
                    if score > best_score {
                        best_score = score;
                        best_type = t;
                    }
                }
                if best_score <= 0 {
                    break;
                }
                stack[stack_len] = best_type as i32;
                stack_len += 1;
                if complementary {
                    let mb = &masks[best_type * WORDS..(best_type + 1) * WORDS];
                    for w in 0..WORDS {
                        rem[w] &= !mb[w];
                    }
                }
                if rem.iter().all(|&w| w == 0) {
                    break;
                }
            }

            // 相邻相同合并
            let mut mlen = 0usize;
            for i in 0..stack_len {
                if mlen == 0 || stack[mlen - 1] != stack[i] {
                    stack[mlen] = stack[i];
                    mlen += 1;
                }
            }
            // 稳定插入排序(mask 面积升序,长度 <= 3)
            for i in 1..mlen {
                let key = stack[i];
                let mut j = i;
                while j > 0 && areas[stack[j - 1] as usize] > areas[key as usize] {
                    stack[j] = stack[j - 1];
                    j -= 1;
                }
                stack[j] = key;
            }

            for l in 0..mlen {
                row[l * voxel_size + px] = stack[l];
            }
        }
    });
}

#[cfg(test)]
mod resample_symmetry_tests {
    use super::*;

    const MATCH_SCALE: usize = 32;
    const WORDS: usize = 16;

    /// 垂直条带(左右对称):x in [c-w, c+w),全高。
    fn vertical_bar(draw_size: usize, half_w: usize) -> Vec<u8> {
        let c = draw_size / 2;
        let mut g = vec![0u8; draw_size * draw_size];
        for y in 0..draw_size {
            for x in (c - half_w)..(c + half_w) {
                g[y * draw_size + x] = 1;
            }
        }
        g
    }

    /// 中心方块(左右+上下对称)。
    fn center_square(draw_size: usize, half: usize) -> Vec<u8> {
        let c = draw_size / 2;
        let mut g = vec![0u8; draw_size * draw_size];
        for y in (c - half)..(c + half) {
            for x in (c - half)..(c + half) {
                g[y * draw_size + x] = 1;
            }
        }
        g
    }

    fn simple_masks() -> (Vec<u64>, Vec<i32>) {
        // 类型 1 全块;2 上半;3 下半(与 MimicShapeEngine 的 32x32 mask 布局一致:bit = y*32+x)
        let mut masks = vec![0u64; 80 * WORDS];
        for w in 0..WORDS { masks[1 * WORDS + w] = u64::MAX; }
        for bit in 0..(MATCH_SCALE * MATCH_SCALE / 2) {
            masks[2 * WORDS + bit / 64] |= 1u64 << (bit % 64);
        }
        for bit in (MATCH_SCALE * MATCH_SCALE / 2)..(MATCH_SCALE * MATCH_SCALE) {
            masks[3 * WORDS + bit / 64] |= 1u64 << (bit % 64);
        }
        let mut areas = vec![0i32; 80];
        areas[1] = (MATCH_SCALE * MATCH_SCALE) as i32;
        areas[2] = (MATCH_SCALE * MATCH_SCALE / 2) as i32;
        areas[3] = (MATCH_SCALE * MATCH_SCALE / 2) as i32;
        (masks, areas)
    }

    fn run(grid: &[u8], draw_size: usize, voxel_size: usize, layers: usize) -> Vec<i32> {
        let (masks, areas) = simple_masks();
        let mut enabled = vec![0u8; 80];
        enabled[1] = 1; enabled[2] = 1; enabled[3] = 1;
        let mut out = vec![0i32; voxel_size * voxel_size * layers];
        resample(grid, draw_size, draw_size, 0, 0,
            draw_size, voxel_size, layers, false,
            &enabled, &masks, &areas,
            0, 0, voxel_size - 1, voxel_size - 1, &mut out);
        out
    }

    fn assert_h_sym_center(out: &[i32], voxel: usize, layers: usize, center2: usize, label: &str) {
        let mut diffs = 0;
        for l in 0..layers {
            for y in 0..voxel {
                for x in 0..voxel / 2 {
                    let mx = center2.wrapping_sub(1).wrapping_sub(x);
                    if mx >= voxel { continue; }
                    let a = out[y * (layers * voxel) + l * voxel + x];
                    let b = out[y * (layers * voxel) + l * voxel + mx];
                    if a != b { diffs += 1; }
                }
            }
        }
        if diffs > 0 {
            let mut shown = 0;
            for l in 0..layers {
                for y in 0..voxel {
                    for x in 0..voxel / 2 {
                        let mx = center2.wrapping_sub(1).wrapping_sub(x);
                        if mx >= voxel { continue; }
                        let a = out[y * (layers * voxel) + l * voxel + x];
                        let b = out[y * (layers * voxel) + l * voxel + mx];
                        if a != b && shown < 12 {
                            eprintln!("  L{} y={} x={}(m{}) -> {} vs {}", l, y, x, mx, a, b);
                            shown += 1;
                        }
                    }
                }
            }
            eprintln!("{}: 左右不对称差异 {}", label, diffs);
        }
        assert_eq!(diffs, 0, "{}: 左右不对称差异 {}", label, diffs);
    }

    fn assert_h_sym(out: &[i32], voxel: usize, layers: usize, label: &str) {
        let mut diffs = 0;
        for l in 0..layers {
            for y in 0..voxel {
                for x in 0..voxel / 2 {
                    let a = out[y * (layers * voxel) + l * voxel + x];
                    let b = out[y * (layers * voxel) + l * voxel + (voxel - 1 - x)];
                    if a != b { diffs += 1; }
                }
            }
        }
        if diffs > 0 {
            let mut shown = 0;
            for l in 0..layers {
                for y in 0..voxel {
                    for x in 0..voxel / 2 {
                        let a = out[y * (layers * voxel) + l * voxel + x];
                        let b = out[y * (layers * voxel) + l * voxel + (voxel - 1 - x)];
                        if a != b && shown < 12 {
                            eprintln!("  L{} y={} x={} -> {} vs {}", l, y, x, a, b);
                            shown += 1;
                        }
                    }
                }
            }
            eprintln!("{}: 左右不对称差异 {} (voxel={} layers={})", label, diffs, voxel, layers);
        }
        assert_eq!(diffs, 0, "{}: 左右不对称差异 {}", label, diffs);
    }

    fn assert_v_sym(out: &[i32], voxel: usize, layers: usize, label: &str) {
        let mut diffs = 0;
        for l in 0..layers {
            for x in 0..voxel {
                for y in 0..voxel / 2 {
                    let a = out[y * (layers * voxel) + l * voxel + x];
                    let b = out[(voxel - 1 - y) * (layers * voxel) + l * voxel + x];
                    if a != b { diffs += 1; }
                }
            }
        }
        if diffs > 0 {
            let mut shown = 0;
            for l in 0..layers {
                for x in 0..voxel {
                    for y in 0..voxel / 2 {
                        let a = out[y * (layers * voxel) + l * voxel + x];
                        let b = out[(voxel - 1 - y) * (layers * voxel) + l * voxel + x];
                        if a != b && shown < 12 {
                            eprintln!("  L{} x={} y={} -> {} vs {}", l, x, y, a, b);
                            shown += 1;
                        }
                    }
                }
            }
            eprintln!("{}: 上下不对称差异 {}", label, diffs);
        }
        assert_eq!(diffs, 0, "{}: 上下不对称差异 {}", label, diffs);
    }

    #[test]
    fn vertical_bar_h_symmetry_all_ratios() {
        for (draw, voxel) in [(32usize, 32usize), (32, 64), (64, 32), (48, 32), (96, 64), (32, 16), (16, 32)] {
            let grid = vertical_bar(draw, draw / 4);
            let out = run(&grid, draw, voxel, 1);
            assert_h_sym(&out, voxel, 1, &format!("draw={} voxel={}", draw, voxel));
        }
    }

    #[test]
    fn center_square_both_symmetry() {
        for (draw, voxel) in [(32usize, 32usize), (32, 64), (64, 32), (48, 32), (96, 64)] {
            let grid = center_square(draw, draw / 4);
            let out = run(&grid, draw, voxel, 1);
            assert_h_sym(&out, voxel, 1, &format!("H draw={} voxel={}", draw, voxel));
            assert_v_sym(&out, voxel, 1, &format!("V draw={} voxel={}", draw, voxel));
        }
    }

    /// 偏移的垂直条带:图案中心在 off + c,模拟画布上不居中的对称图案。
    fn vertical_bar_at(draw_size: usize, center: usize, half_w: usize) -> Vec<u8> {
        let mut g = vec![0u8; draw_size * draw_size];
        for y in 0..draw_size {
            for x in (center.saturating_sub(half_w))..(center + half_w).min(draw_size) {
                g[y * draw_size + x] = 1;
            }
        }
        g
    }

    #[test]
    fn offset_pattern_h_symmetry() {
        // 图案偏移(不同相位)时,左右镜像应保持对称。
        // 注:非均匀比例(如 48:32,步长 3/64)下采样点绕非对齐中心的镜像非采样点,
        // 属已知采样网格边界,不在对称性断言范围内(用户场景 4096:256 为均匀比例)。
        for (draw, voxel) in [(32usize, 32usize), (32, 64), (64, 32)] {
            for off in [0usize, 3, 7, 8, 9, 13, 16] {
                let grid = vertical_bar_at(draw, draw / 2 + off, draw / 4);
                let out = run(&grid, draw, voxel, 1);
                let center2 = (draw + 2 * off) * voxel / draw;
                assert_h_sym_center(&out, voxel, 1, center2, &format!("draw={} voxel={} off={}", draw, voxel, off));
            }
        }
    }

    #[test]
    fn multi_layer_symmetry() {
        for (draw, voxel) in [(32usize, 32usize), (48, 32)] {
            let grid = center_square(draw, draw / 4);
            let out = run(&grid, draw, voxel, 2);
            assert_h_sym(&out, voxel, 2, &format!("H layers=2 draw={} voxel={}", draw, voxel));
            assert_v_sym(&out, voxel, 2, &format!("V layers=2 draw={} voxel={}", draw, voxel));
        }
    }
}
