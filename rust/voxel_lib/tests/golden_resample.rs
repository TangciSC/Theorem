//! Phase 0 安全网（Phase 4 前置条件）：`resample` 黄金值回归测试。
//!
//! 现有 `resample_symmetry_tests`（lib.rs 内）只验证**对称性**，不锁定具体输出 ——
//! 意味着重排贪心顺序、改动面积排序、调整互补扣除都可能在对称性测试全绿的情况下
//! 悄悄改变实际产出的方块。本文件锁定**逐位输出**。
//!
//! `resample` 走的是 **80 码协议**（lib.rs 内 `const TYPES: usize = 80`），
//! 与 `voxelize` 的 70 码协议（`TYPE_COUNT = 70`）**互不兼容** —— 见 ADR-002 §1.2。
//! 本文件的 mask 布局遵循 80 码侧语义：bit = y*32 + x。
//!
//! 重新生成黄金值：
//! ```text
//! cargo test -p voxel_lib --locked --test golden_resample emit_golden -- --nocapture --ignored
//! ```

use voxel_lib::resample;

/// 匹配层每体素格的子像素边长（lib.rs `MATCH_SCALE`）。
const MATCH_SCALE: usize = 32;
/// 每个 mask 的 u64 字数（32×32 bit = 1024 bit = 16 字）。
const WORDS: usize = 16;
/// 80 码协议的类型槽数（lib.rs `resample` 内 `const TYPES`）。
const TYPES: usize = 80;

// ---------------------------------------------------------------- 图案 fixture

/// 垂直条带：x ∈ [c-half_w, c+half_w)，全高。左右对称。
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

/// 中心方块：左右 + 上下对称。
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

/// L 形：非对称，考察贪心组合在无对称性可依时的稳定性。
fn l_shape(draw_size: usize) -> Vec<u8> {
    let mut g = vec![0u8; draw_size * draw_size];
    let t = draw_size / 4; // 竖臂宽 / 横臂高
    for y in 0..draw_size {
        for x in 0..t {
            g[y * draw_size + x] = 1; // 左竖臂
        }
    }
    for y in (draw_size - t)..draw_size {
        for x in 0..draw_size {
            g[y * draw_size + x] = 1; // 底横臂
        }
    }
    g
}

/// 对角线：每个体素格内的填充比例各不相同，最大化变体匹配的分支覆盖。
fn diagonal(draw_size: usize) -> Vec<u8> {
    let mut g = vec![0u8; draw_size * draw_size];
    for y in 0..draw_size {
        for x in 0..draw_size {
            if x + y >= draw_size {
                g[y * draw_size + x] = 1;
            }
        }
    }
    g
}

/// 全实心：应退化为「全块单层」。
fn solid(draw_size: usize) -> Vec<u8> {
    vec![1u8; draw_size * draw_size]
}

/// 实心圆：格子边界处出现各种朝向的部分填充，最大化半块/中心块的匹配覆盖。
fn circle(draw_size: usize) -> Vec<u8> {
    let mut g = vec![0u8; draw_size * draw_size];
    let c = draw_size as f64 / 2.0;
    let r = draw_size as f64 * 3.0 / 8.0;
    for y in 0..draw_size {
        for x in 0..draw_size {
            let dx = x as f64 + 0.5 - c;
            let dy = y as f64 + 0.5 - c;
            if dx * dx + dy * dy <= r * r {
                g[y * draw_size + x] = 1;
            }
        }
    }
    g
}

/// 水平条带，故意偏移半个体素格 —— 使整行格子上下各半填充，应命中上半/下半 mask。
fn hbar_half_cell(draw_size: usize, voxel_size: usize) -> Vec<u8> {
    let cell = draw_size / voxel_size;
    let mut g = vec![0u8; draw_size * draw_size];
    // 从第 1 个格子的中线开始，覆盖一整格高度
    let y0 = cell / 2;
    let y1 = (y0 + cell).min(draw_size);
    for y in y0..y1 {
        for x in 0..draw_size {
            g[y * draw_size + x] = 1;
        }
    }
    g
}

/// 垂直条带，故意偏移半个体素格 —— 应命中左半/右半 mask。
fn vbar_half_cell(draw_size: usize, voxel_size: usize) -> Vec<u8> {
    let cell = draw_size / voxel_size;
    let mut g = vec![0u8; draw_size * draw_size];
    let x0 = cell / 2;
    let x1 = (x0 + cell).min(draw_size);
    for y in 0..draw_size {
        for x in x0..x1 {
            g[y * draw_size + x] = 1;
        }
    }
    g
}

// ---------------------------------------------------------------- mask fixture

/// 6 个候选类型的 mask 集合（布局同 `MimicShapeEngine` 的 32×32 mask：bit = y*32 + x）。
///
/// 1 = 全块、2 = 上半、3 = 下半、4 = 左半、5 = 右半、6 = 中心 16×16。
/// 面积互不相同，用于考察「按 mask 面积升序」的稳定排序。
fn masks_six() -> (Vec<u64>, Vec<i32>, Vec<u8>) {
    let mut masks = vec![0u64; TYPES * WORDS];
    let mut areas = vec![0i32; TYPES];
    let mut enabled = vec![0u8; TYPES];

    let mut set = |ty: usize, pred: &dyn Fn(usize, usize) -> bool| {
        let mut area = 0i32;
        for y in 0..MATCH_SCALE {
            for x in 0..MATCH_SCALE {
                if pred(x, y) {
                    let bit = y * MATCH_SCALE + x;
                    masks[ty * WORDS + bit / 64] |= 1u64 << (bit % 64);
                    area += 1;
                }
            }
        }
        areas[ty] = area;
        enabled[ty] = 1;
    };

    let h = MATCH_SCALE / 2;
    let q = MATCH_SCALE / 4;
    set(1, &|_x, _y| true);                                  // 全块 1024
    set(2, &|_x, y| y < h);                                  // 上半 512
    set(3, &|_x, y| y >= h);                                 // 下半 512
    set(4, &|x, _y| x < h);                                  // 左半 512
    set(5, &|x, _y| x >= h);                                 // 右半 512
    set(6, &|x, y| x >= q && x < q + h && y >= q && y < q + h); // 中心 256

    (masks, areas, enabled)
}

// ---------------------------------------------------------------- 执行与指纹

fn fnv1a(data: &[i32]) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for &v in data {
        for b in v.to_le_bytes() {
            h ^= b as u64;
            h = h.wrapping_mul(0x100_0000_01b3);
        }
    }
    h
}

#[derive(Debug, PartialEq, Eq)]
struct Fingerprint {
    /// out 数组长度
    out_len: usize,
    /// 非零槽位数（实际产出的方块数）
    nonzero: usize,
    /// 出现过的类型码去重升序列表
    types_used: Vec<i32>,
    /// out 全量 FNV-1a 哈希
    hash: u64,
}

fn run(
    grid: &[u8],
    draw_size: usize,
    voxel_size: usize,
    layers: usize,
    complementary: bool,
) -> Fingerprint {
    let (masks, areas, enabled) = masks_six();
    let mut out = vec![0i32; voxel_size * voxel_size * layers];
    resample(
        grid, draw_size, draw_size,
        0, 0,
        draw_size, voxel_size, layers,
        complementary,
        &enabled, &masks, &areas,
        0, 0, voxel_size - 1, voxel_size - 1,
        &mut out,
    );
    let mut types_used: Vec<i32> = out.iter().copied().filter(|&v| v != 0).collect();
    types_used.sort_unstable();
    types_used.dedup();
    Fingerprint {
        out_len: out.len(),
        nonzero: out.iter().filter(|&&v| v != 0).count(),
        types_used,
        hash: fnv1a(&out),
    }
}

/// 全部用例的统一定义，供断言与黄金值发射共用。
fn cases() -> Vec<(&'static str, Fingerprint)> {
    vec![
        ("solid_1layer",        run(&solid(64), 64, 4, 1, false)),
        ("solid_3layer_compl",  run(&solid(64), 64, 4, 3, true)),
        ("vbar_1layer",         run(&vertical_bar(64, 12), 64, 4, 1, false)),
        ("vbar_2layer_compl",   run(&vertical_bar(64, 12), 64, 4, 2, true)),
        ("center_sq_1layer",    run(&center_square(64, 16), 64, 4, 1, false)),
        ("center_sq_3layer",    run(&center_square(64, 16), 64, 4, 3, false)),
        ("l_shape_1layer",      run(&l_shape(64), 64, 4, 1, false)),
        ("l_shape_2layer_compl",run(&l_shape(64), 64, 4, 2, true)),
        ("diagonal_1layer",     run(&diagonal(64), 64, 4, 1, false)),
        ("diagonal_3layer_compl", run(&diagonal(64), 64, 4, 3, true)),
        // 更细的体素网格：voxel_size 8，考察子像素映射比例变化
        ("diagonal_v8_2layer",  run(&diagonal(64), 64, 8, 2, false)),
        // draw_size 与 match_size 相等（比例 1:1）
        ("diagonal_ratio1",     run(&diagonal(128), 128, 4, 1, false)),
        // ---- 以下用例产生「半填充格」，覆盖贪心变体匹配（上/下/左/右/中心 mask）----
        ("circle_1layer",       run(&circle(64), 64, 4, 1, false)),
        ("circle_v8_1layer",    run(&circle(64), 64, 8, 1, false)),
        ("circle_v8_3layer_compl", run(&circle(64), 64, 8, 3, true)),
        ("hbar_half_cell",      run(&hbar_half_cell(64, 4), 64, 4, 1, false)),
        ("vbar_half_cell",      run(&vbar_half_cell(64, 4), 64, 4, 1, false)),
        ("hbar_half_cell_v8_2layer", run(&hbar_half_cell(64, 8), 64, 8, 2, false)),
    ]
}

/// 发射当前实现的黄金值（首次生成或有意更新基线时使用）。
#[test]
#[ignore]
fn emit_golden() {
    println!("\n===== GOLDEN BEGIN =====");
    for (name, fp) in cases() {
        println!(
            "{name}\tout_len={} nonzero={} types={:?} hash=0x{:016x}",
            fp.out_len, fp.nonzero, fp.types_used, fp.hash
        );
    }
    println!("===== GOLDEN END =====\n");
}

/// 并行确定性：`resample` 用 `par_chunks_mut` 按行并行，重复运行必须逐位一致。
#[test]
fn deterministic_across_runs() {
    let first = cases();
    for _ in 0..4 {
        for ((n1, f1), (n2, f2)) in first.iter().zip(cases().iter()) {
            assert_eq!(n1, n2, "用例顺序不稳定");
            assert_eq!(f1, f2, "用例 {n1} 在重复运行间输出不一致（并行不确定性）");
        }
    }
}

/// 产出的类型码必须落在 80 码协议范围内且已启用。
#[test]
fn types_within_enabled_set() {
    let (_, _, enabled) = masks_six();
    for (name, fp) in cases() {
        for ty in &fp.types_used {
            assert!(
                *ty > 0 && (*ty as usize) < TYPES,
                "用例 {name}：类型码 {ty} 越出 80 码协议范围"
            );
            assert_eq!(
                enabled[*ty as usize], 1,
                "用例 {name}：产出了未启用的类型码 {ty}"
            );
        }
    }
}

/// 全实心图案应只用「全块」(类型 1)，不应拆成半块组合。
#[test]
fn solid_pattern_uses_full_block_only() {
    let fp = run(&solid(64), 64, 4, 1, false);
    assert_eq!(
        fp.types_used,
        vec![1],
        "全实心图案应仅产出全块(类型 1)，实际用了 {:?}",
        fp.types_used
    );
    assert_eq!(fp.nonzero, 4 * 4, "全实心 4×4 体素格应全部填满");
}

/// 空图案不应产出任何方块。
#[test]
fn empty_pattern_yields_nothing() {
    let grid = vec![0u8; 64 * 64];
    let fp = run(&grid, 64, 4, 1, false);
    assert_eq!(fp.nonzero, 0, "空图案不应产出方块");
    assert!(fp.types_used.is_empty());
}

/// 范围外的 out 槽位必须保持原值（增量复用语义，见 `resample` 文档注释）。
#[test]
fn out_of_range_slots_preserved() {
    let (masks, areas, enabled) = masks_six();
    let voxel_size = 4;
    let layers = 1;
    let grid = solid(64);
    const SENTINEL: i32 = -12345;
    let mut out = vec![SENTINEL; voxel_size * voxel_size * layers];
    // 只重采样 y ∈ [0,1] 的行，其余应保持 SENTINEL
    resample(
        &grid, 64, 64,
        0, 0,
        64, voxel_size, layers,
        false,
        &enabled, &masks, &areas,
        0, 0, voxel_size - 1, 1,
        &mut out,
    );
    let row_len = layers * voxel_size;
    for y in 2..voxel_size {
        for i in 0..row_len {
            assert_eq!(
                out[y * row_len + i], SENTINEL,
                "y={y} 超出重采样范围 [0,1]，槽位应保持原值"
            );
        }
    }
    for y in 0..2 {
        assert!(
            (0..row_len).any(|i| out[y * row_len + i] != SENTINEL),
            "y={y} 在重采样范围内，应被写入"
        );
    }
}

/// 黄金值基线：2026-08-20 于 Phase 1 完成后的实现上采集。
///
/// 字段顺序：out_len, nonzero, types_used, hash
///
/// 覆盖说明：`circle_*` 触发全块 + 四个半块 mask（类型 1,2,3,4,5）；
/// `hbar_half_cell` 精确触发上/下半（2,3）；`vbar_half_cell` 精确触发左/右半（4,5）——
/// 证明贪心变体匹配路径确实被锁定，而非只走「全块」快路径。
const GOLDEN: &[(&str, usize, usize, &[i32], u64)] = &[
    ("solid_1layer",              16, 16, &[1],             0xbec6_bbcc_296d_a3a5),
    ("solid_3layer_compl",        48, 16, &[1],             0xea25_776d_0500_cda5),
    ("vbar_1layer",               16,  8, &[1],             0x02f1_8483_df26_75e5),
    ("vbar_2layer_compl",         32,  8, &[1],             0xfd32_6859_fe7c_f2e5),
    ("center_sq_1layer",          16,  4, &[1],             0xd02f_bf0c_7dda_bf05),
    ("center_sq_3layer",          48,  4, &[1],             0x4da5_79e0_e777_2105),
    ("l_shape_1layer",            16,  7, &[1],             0xc772_01c8_1901_ec84),
    ("l_shape_2layer_compl",      32,  7, &[1],             0x5d9b_6562_552f_e0c4),
    ("diagonal_1layer",           16, 10, &[1, 3],          0x2e00_77d2_dad3_3165),
    ("diagonal_3layer_compl",     48, 10, &[1, 3],          0x8ff4_993d_7736_c465),
    ("diagonal_v8_2layer",       128, 36, &[1, 3],          0xfcd5_c470_ad1c_48a5),
    ("diagonal_ratio1",           16, 10, &[1, 3],          0x2e00_77d2_dad3_3165),
    ("circle_1layer",             16, 12, &[1, 2, 3, 4, 5], 0x4ed0_ed7e_8891_3e15),
    ("circle_v8_1layer",          64, 32, &[1, 2, 3, 4, 5], 0x5e37_913d_faef_ef95),
    ("circle_v8_3layer_compl",   192, 32, &[1, 2, 3, 4, 5], 0xe27f_e7b7_21e8_b495),
    ("hbar_half_cell",            16,  8, &[2, 3],          0x2141_24b8_11d4_4785),
    ("vbar_half_cell",            16,  8, &[4, 5],          0x6421_f9e7_1257_3ea5),
    ("hbar_half_cell_v8_2layer", 128, 16, &[2, 3],          0xeadb_80d5_d688_d1e5),
];

/// 半块 mask 确实被使用 —— 防止黄金值退化成只覆盖「全块」快路径。
#[test]
fn golden_suite_exercises_partial_masks() {
    let all = cases();
    let uses_half: Vec<&str> = all
        .iter()
        .filter(|(_, fp)| fp.types_used.iter().any(|&t| (2..=6).contains(&t)))
        .map(|(n, _)| *n)
        .collect();
    assert!(
        uses_half.len() >= 6,
        "至少需 6 个用例触发半块/中心 mask，实际只有 {}: {:?}",
        uses_half.len(),
        uses_half
    );
    // 四个方向的半块都必须至少被某个用例命中
    for ty in [2, 3, 4, 5] {
        assert!(
            all.iter().any(|(_, fp)| fp.types_used.contains(&ty)),
            "类型码 {ty} 未被任何用例命中，贪心匹配该分支无黄金值保护"
        );
    }
}

/// 逐位回归：当前输出必须与基线完全一致。
#[test]
fn golden_values_unchanged() {
    if GOLDEN.is_empty() {
        eprintln!("警告：GOLDEN 表为空，跳过逐位回归。请运行 emit_golden 生成基线。");
        return;
    }
    let actual = cases();
    assert_eq!(actual.len(), GOLDEN.len(), "用例数量与黄金值表不匹配");
    for ((name, fp), g) in actual.iter().zip(GOLDEN.iter()) {
        let (gname, out_len, nonzero, types_used, hash) = *g;
        assert_eq!(*name, gname, "用例顺序与黄金值表不匹配");
        let expected = Fingerprint {
            out_len,
            nonzero,
            types_used: types_used.to_vec(),
            hash,
        };
        assert_eq!(
            *fp, expected,
            "\n用例 {gname} 输出偏离黄金值基线。\n实际:   {fp:?}\n期望:   {expected:?}\n\
             如为有意的行为变更，请说明原因后用 emit_golden 重新生成基线。"
        );
    }
}
