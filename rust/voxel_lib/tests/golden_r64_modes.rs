//! 深轮（r64）策略配置 A/B/D 的回归测试。
//!
//! 三档（配置项 `voxelR64Mode`，默认 B）：
//! - A = 0：完整 r16→r32→r64（旧行为，最高保真）
//! - B = 1：仅 r32 平票集合**跨变体族**时才升级 r64（同族就地决胜）—— 默认
//! - D = 2：关闭 r32/r64，r16 平票就地决胜（最快）
//!
//! 语义断言（基于 1c 审计的实测结论）：
//! - 所有档位的分类结果（interior/edge/air）与放置位置集合完全一致；
//! - 本文件用例里 B 与 A 逐位一致（同族平票在这些网格上不改变取舍）；
//! - D 在曲面球上会改变变体类型，但不会增删方块；
//! - 未知档位值（如 99）回退到默认 B。
//!
//! 重新生成黄金值：
//! ```text
//! cargo test -p voxel_lib --locked --test golden_r64_modes emit_golden -- --nocapture --ignored
//! ```

use std::collections::HashSet;
use voxel_lib::voxelize;

const HEADER_SIZE: usize = 12;
const EPS: f32 = 0.001;
const ALL: i32 = voxel_lib::VARIANT_ALL;
const TRAP: i32 = 1 << 2;
const MODE_A: i32 = 0;
const MODE_B: i32 = 1;
const MODE_C: i32 = 3;
const MODE_D: i32 = 2;

type B = (i32, i32, i32, i32, i32, i32);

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

#[derive(Debug, PartialEq, Eq, Clone, Copy)]
struct Fingerprint {
    candidate: i32,
    interior: i32,
    edge: i32,
    air: i32,
    hit: i32,
    body_len: usize,
    body_hash: u64,
}

fn run(verts: &[f64], faces: &[i32], b: B, convex: bool, solid: bool, mask: i32, mode: i32) -> Vec<i32> {
    let (min_x, min_y, min_z, max_x, max_y, max_z) = b;
    let out = voxelize(
        verts, faces,
        min_x, min_y, min_z, max_x, max_y, max_z,
        convex, solid, mode, None, mask, EPS, true,
    );
    assert!(out.len() >= HEADER_SIZE, "输出短于 header：{}", out.len());
    out
}

fn fp(out: &[i32]) -> Fingerprint {
    Fingerprint {
        candidate: out[4],
        interior: out[5],
        edge: out[6],
        air: out[7],
        hit: out[8],
        body_len: out.len() - HEADER_SIZE,
        body_hash: fnv1a(&out[HEADER_SIZE..]),
    }
}

fn block_set(out: &[i32]) -> HashSet<(i32, i32, i32)> {
    out[HEADER_SIZE..].chunks_exact(5).map(|c| (c[0], c[1], c[2])).collect()
}

fn block_map(out: &[i32]) -> std::collections::HashMap<(i32, i32, i32), (i32, i32)> {
    out[HEADER_SIZE..].chunks_exact(5).map(|c| ((c[0], c[1], c[2]), (c[3], c[4]))).collect()
}

fn family(ty: i32) -> u8 {
    match ty {
        0 => 0,
        1..=2 => 1,
        3..=26 => 2,
        27..=32 => 3,
        33..=38 => 4,
        39..=53 => 5,
        54..=68 => 6,
        69 => 7,
        _ => 9,
    }
}

/// 统计「换块」：位置相同但类型族不同。
fn family_changes(a: &[i32], other: &[i32]) -> usize {
    let ma = block_map(a);
    let mb = block_map(other);
    ma.iter()
        .filter(|(pos, &(ty, _))| mb.get(pos).map_or(false, |&(ty2, _)| family(ty) != family(ty2)))
        .count()
}

// ==================== 网格生成 ====================

fn uv_sphere(cx: f64, cy: f64, cz: f64, r: f64, seg: usize, ring: usize) -> (Vec<f64>, Vec<i32>) {
    let mut verts: Vec<f64> = Vec::new();
    for i in 0..=ring {
        let theta = std::f64::consts::PI * i as f64 / ring as f64;
        let (st, ct) = theta.sin_cos();
        for j in 0..seg {
            let phi = 2.0 * std::f64::consts::PI * j as f64 / seg as f64;
            let (sp, cp) = phi.sin_cos();
            verts.push(cx + r * st * cp);
            verts.push(cy + r * ct);
            verts.push(cz + r * st * sp);
        }
    }
    let idx = |i: usize, j: usize| -> i32 { (i * seg + (j % seg)) as i32 };
    let mut faces: Vec<i32> = Vec::new();
    for i in 0..ring {
        for j in 0..seg {
            let a = idx(i, j);
            let b = idx(i + 1, j);
            let c = idx(i + 1, j + 1);
            let d = idx(i, j + 1);
            faces.extend_from_slice(&[a, c, b]);
            faces.extend_from_slice(&[a, d, c]);
        }
    }
    (verts, faces)
}

fn figure8_tube(a: f64, b: f64, r_tube: f64, n: usize, sides: usize) -> (Vec<f64>, Vec<i32>) {
    let mut verts = Vec::new();
    for i in 0..n {
        let t = 2.0 * std::f64::consts::PI * i as f64 / n as f64;
        let (st, ct) = t.sin_cos();
        let px = a * st;
        let py = b * (2.0 * t).sin();
        let dx = a * ct;
        let dy = 2.0 * b * (2.0 * t).cos();
        let dl = (dx * dx + dy * dy).sqrt();
        let (tx, ty) = (dx / dl, dy / dl);
        let (nx, ny) = (-ty, tx);
        for j in 0..sides {
            let v = 2.0 * std::f64::consts::PI * j as f64 / sides as f64;
            let (sv, cv) = v.sin_cos();
            verts.push(px + r_tube * cv * nx);
            verts.push(py + r_tube * cv * ny);
            verts.push(r_tube * sv);
        }
    }
    let idx = |i: usize, j: usize| -> i32 { ((i % n) * sides + (j % sides)) as i32 };
    let mut faces = Vec::new();
    for i in 0..n {
        for j in 0..sides {
            let a0 = idx(i, j);
            let b0 = idx(i + 1, j);
            let c0 = idx(i + 1, j + 1);
            let d0 = idx(i, j + 1);
            faces.extend_from_slice(&[a0, b0, c0]);
            faces.extend_from_slice(&[a0, c0, d0]);
        }
    }
    (verts, faces)
}

// ==================== 用例表 ====================

struct Case {
    name: &'static str,
    verts: Vec<f64>,
    faces: Vec<i32>,
    bounds: B,
    convex: bool,
    solid: bool,
    mask: i32,
    /// B 与 A 是否应逐位一致（基于 1c 审计：这些网格上同族平票不改变取舍）。
    b_equals_a: bool,
    /// C（只到 r32）与 A 是否应逐位一致（1c 审计：P0 在多数网格上不改变输出，figure8 会变）。
    c_equals_a: bool,
    /// D 是否应改变输出（基于 1c 审计：球面上 cap32 会改变变体类型）。
    d_differs_from_a: bool,
}

fn cases() -> Vec<Case> {
    let mut v = Vec::new();
    {
        let (verts, faces) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
        v.push(Case {
            name: "sphere32_solid_all",
            verts, faces,
            bounds: (0, 0, 0, 32, 32, 32),
            convex: false, solid: true, mask: ALL,
            b_equals_a: true, c_equals_a: true,
            d_differs_from_a: true,
        });
    }
    {
        let (verts, faces) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
        v.push(Case {
            name: "sphere32_solid_trap",
            verts, faces,
            bounds: (0, 0, 0, 32, 32, 32),
            convex: false, solid: true, mask: TRAP,
            b_equals_a: true, c_equals_a: true,
            d_differs_from_a: false,
        });
    }
    {
        let (verts, faces) = figure8_tube(8.0, 6.0, 3.0, 96, 12);
        v.push(Case {
            name: "figure8_solid_all",
            verts, faces,
            bounds: (-12, -10, -4, 12, 10, 4),
            convex: false, solid: true, mask: ALL,
            b_equals_a: true, c_equals_a: false,
            d_differs_from_a: true,
        });
    }
    {
        let (verts, faces) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
        v.push(Case {
            name: "sphere32_parity_all",
            verts, faces,
            bounds: (0, 0, 0, 32, 32, 32),
            convex: false, solid: false, mask: ALL,
            b_equals_a: true, c_equals_a: true,
            d_differs_from_a: true,
        });
    }
    {
        let (verts, faces) = uv_sphere(16.0, 16.0, 16.0, 15.0, 96, 72);
        v.push(Case {
            name: "sphere96x72_solid_all",
            verts, faces,
            bounds: (0, 0, 0, 32, 32, 32),
            convex: false, solid: true, mask: ALL,
            b_equals_a: true, c_equals_a: true,
            d_differs_from_a: false,
        });
    }
    v
}

/// 只比较确定性字段：header[0..4] 是线程数/耗时，天然不同。
fn det_eq(a: &[i32], b: &[i32]) -> bool {
    // header[0..4]=线程/耗时、header[9..12]=候选打分计数（B/D 会少做深轮，自然不同），
    // 只比较分类统计 + 方块体。
    a.len() == b.len() && a.len() >= 12 && a[4..9] == b[4..9] && a[12..] == b[12..]
}

fn run_case(c: &Case, mode: i32) -> Vec<i32> {
    run(&c.verts, &c.faces, c.bounds, c.convex, c.solid, c.mask, mode)
}

// ==================== 语义断言 ====================

#[test]
fn modes_share_classification_and_positions() {
    for c in cases() {
        let a = run_case(&c, MODE_A);
        let b = run_case(&c, MODE_B);
        let cc = run_case(&c, MODE_C);
        let d = run_case(&c, MODE_D);
        // 分类统计与命中数必须完全一致
        assert_eq!(a[4..9], b[4..9], "{}: B 与 A 的分类/命中不一致", c.name);
        assert_eq!(a[4..9], cc[4..9], "{}: C 与 A 的分类/命中不一致", c.name);
        assert_eq!(a[4..9], d[4..9], "{}: D 与 A 的分类/命中不一致", c.name);
        // 放置位置集合必须一致（不增删方块）
        let sa = block_set(&a);
        assert_eq!(sa, block_set(&b), "{}: B 增删了方块", c.name);
        assert_eq!(sa, block_set(&cc), "{}: C 增删了方块", c.name);
        assert_eq!(sa, block_set(&d), "{}: D 增删了方块", c.name);
    }
}

#[test]
fn mode_b_matches_a_on_these_meshes() {
    for c in cases() {
        let a = run_case(&c, MODE_A);
        let b = run_case(&c, MODE_B);
        if c.b_equals_a {
            assert!(det_eq(&a, &b), "{}: B 应与 A 逐位一致（同族平票不改变取舍）", c.name);
        }
    }
}

#[test]
fn mode_c_runs_r32_but_skips_r64() {
    for c in cases() {
        let a = run_case(&c, MODE_A);
        let cc = run_case(&c, MODE_C);
        if c.c_equals_a {
            assert!(det_eq(&a, &cc), "{}: C 应与 A 逐位一致（r32 已收敛，r64 未改变取舍）", c.name);
        } else {
            assert_ne!(fp(&a), fp(&cc), "{}: C 应改变变体细节（跳过了 r64）", c.name);
            assert!(
                family_changes(&a, &cc) > 0,
                "{}: C 的差异应包含变体族变化（与 1c 审计一致）",
                c.name
            );
        }
        // 结构校验：C 永不进入 r64 ⇒ cand64 计数为 0
        assert_eq!(cc[11], 0, "{}: C 档 cand64 应为 0（未跑 r64）", c.name);
    }
}

#[test]
fn mode_d_changes_variant_types_only() {
    for c in cases() {
        let a = run_case(&c, MODE_A);
        let d = run_case(&c, MODE_D);
        if c.d_differs_from_a {
            assert_ne!(fp(&a), fp(&d), "{}: D 应改变变体细节（r16 就地决胜）", c.name);
            assert!(
                family_changes(&a, &d) > 0,
                "{}: D 的差异应包含变体族变化（与 1c 审计一致）",
                c.name
            );
        }
    }
}

#[test]
fn unknown_mode_falls_back_to_default_b() {
    let c = &cases()[0];
    let b = run_case(c, MODE_B);
    let unknown = run_case(c, 99);
    assert!(det_eq(&b, &unknown), "未知档位值应回退到默认 B");
    let neg = run_case(c, -1);
    assert!(det_eq(&b, &neg), "负值档位应回退到默认 B");
}

#[test]
fn modes_are_deterministic() {
    for c in cases() {
        for mode in [MODE_A, MODE_B, MODE_C, MODE_D] {
            let first = run_case(&c, mode);
            let again = run_case(&c, mode);
            assert!(det_eq(&first, &again), "{} mode={mode}: 跨运行输出不一致", c.name);
        }
    }
}

// ==================== 逐位黄金值 ====================

#[test]
#[ignore]
fn emit_golden() {
    println!("\n===== R64 MODES GOLDEN BEGIN =====");
    for c in cases() {
        for (label, mode) in [("A", MODE_A), ("B", MODE_B), ("C", MODE_C), ("D", MODE_D)] {
            let out = run_case(&c, mode);
            let f = fp(&out);
            println!(
                "{}\t{}\tcandidate={} interior={} edge={} air={} hit={} body_len={} body_hash=0x{:016x}",
                c.name, label, f.candidate, f.interior, f.edge, f.air, f.hit, f.body_len, f.body_hash
            );
        }
    }
    println!("===== R64 MODES GOLDEN END =====\n");
}

/// 黄金值（2026-11-01 采集；A/B/C/D 四档；来源：1c 审计 + 本文件实现）。
///
/// 关键预期（与 1c 审计一致）：
/// - 本组用例上 A/B/C 逐位一致（同族平票与 r32 收敛都不改变取舍）；仅 figure8 的 C 不同；
/// - C 永不跑 r64（`cand64 == 0`），figure8 上出现跨族变体差异（与审计 P0 的 8 个变化一致）；
/// - D 在球面/自交管上改变变体类型（哈希不同），但位置集合与命中数不变；
/// - 96×72 细球、trapdoor 掩码上 D 与 A 也一致（r16 已足够收敛）。
const GOLDEN: &[(&str, &str, i32, i32, i32, i32, i32, usize, u64)] = &[
    ("sphere32_solid_all", "A", 35937, 11592, 4184, 20161, 14240, 71200, 0x7b0c_09ef_e623_b5b1),
    ("sphere32_solid_all", "B", 35937, 11592, 4184, 20161, 14240, 71200, 0x7b0c_09ef_e623_b5b1),
    ("sphere32_solid_all", "C", 35937, 11592, 4184, 20161, 14240, 71200, 0x7b0c_09ef_e623_b5b1),
    ("sphere32_solid_all", "D", 35937, 11592, 4184, 20161, 14240, 71200, 0xebcb_8ac7_1cdf_2401),
    ("sphere32_solid_trap", "A", 35937, 11592, 4184, 20161, 14232, 71160, 0xed2c_aed3_61e5_1be5),
    ("sphere32_solid_trap", "B", 35937, 11592, 4184, 20161, 14232, 71160, 0xed2c_aed3_61e5_1be5),
    ("sphere32_solid_trap", "C", 35937, 11592, 4184, 20161, 14232, 71160, 0xed2c_aed3_61e5_1be5),
    ("sphere32_solid_trap", "D", 35937, 11592, 4184, 20161, 14232, 71160, 0xed2c_aed3_61e5_1be5),
    ("figure8_solid_all", "A", 4725, 664, 1400, 2661, 1728, 8640, 0xccd9_5f18_79af_7549),
    ("figure8_solid_all", "B", 4725, 664, 1400, 2661, 1728, 8640, 0xccd9_5f18_79af_7549),
    ("figure8_solid_all", "C", 4725, 664, 1400, 2661, 1728, 8640, 0x3529_5c41_91ff_83d9),
    ("figure8_solid_all", "D", 4725, 664, 1400, 2661, 1728, 8640, 0x3529_5c41_91ff_83d9),
    ("sphere32_parity_all", "A", 35937, 12016, 3128, 20793, 14240, 71200, 0x7b04_68ac_6c69_9641),
    ("sphere32_parity_all", "B", 35937, 12016, 3128, 20793, 14240, 71200, 0x7b04_68ac_6c69_9641),
    ("sphere32_parity_all", "C", 35937, 12016, 3128, 20793, 14240, 71200, 0x7b04_68ac_6c69_9641),
    ("sphere32_parity_all", "D", 35937, 12016, 3128, 20793, 14240, 71200, 0xc69b_8de7_f369_c1a1),
    ("sphere96x72_solid_all", "A", 35937, 11992, 4184, 19761, 14920, 74600, 0x5361_7893_cfec_1dad),
    ("sphere96x72_solid_all", "B", 35937, 11992, 4184, 19761, 14920, 74600, 0x5361_7893_cfec_1dad),
    ("sphere96x72_solid_all", "C", 35937, 11992, 4184, 19761, 14920, 74600, 0x5361_7893_cfec_1dad),
    ("sphere96x72_solid_all", "D", 35937, 11992, 4184, 19761, 14920, 74600, 0x5361_7893_cfec_1dad),];

#[test]
fn r64_modes_golden_values_unchanged() {
    if GOLDEN.is_empty() {
        println!("[r64 modes golden] GOLDEN 为空：跳过断言，先运行 emit_golden 采集基线");
        return;
    }
    let mut idx = 0usize;
    for c in cases() {
        for (label, mode) in [("A", MODE_A), ("B", MODE_B), ("C", MODE_C), ("D", MODE_D)] {
            let (gname, glabel, candidate, interior, edge, air, hit, body_len, body_hash) = GOLDEN[idx];
            assert_eq!(c.name, gname, "用例顺序变化");
            assert_eq!(label, glabel, "档位顺序变化");
            let expected = Fingerprint {
                candidate, interior, edge, air, hit, body_len, body_hash,
            };
            let actual = fp(&run_case(&c, mode));
            assert_eq!(
                actual, expected,
                "\n用例 {} 档位 {label} 偏离黄金值。\n实际: {actual:?}\n期望: {expected:?}\n\
                 如为有意变更，请用 emit_golden 重新生成并说明原因。", c.name
            );
            idx += 1;
        }
    }
    assert_eq!(idx, GOLDEN.len(), "黄金值条目数量不匹配");
}
