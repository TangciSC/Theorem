//! 实体分类模式（`solid = true`：AABB 光栅化 + 泛洪 + 有符号 winding）回归测试。
//!
//! 该模式解决「重叠/自交网格的射线奇偶 XOR 缺口」，并保持 hollow 空腔为空气。
//! 本文件锁定：
//! - 语义断言：重叠盒并集、三盒链、hollow 空腔、自交「8 字」管、多部件重叠、
//!   低面数凸包快路径不受 solid 影响、高面数凸网格回退通用分类器；
//! - 逐位黄金值：模式输出的 header 确定项 + body FNV 哈希。
//!
//! 与 `golden_voxelize.rs` / `golden_deep_rounds.rs` 的分工：那两个文件走 `solid = false`
//! （旧奇偶语义），本文件只覆盖新模式。重新生成：
//! ```text
//! cargo test -p voxel_lib --locked --test golden_solid emit_golden -- --nocapture --ignored
//! ```

use voxel_lib::voxelize;

const HEADER_SIZE: usize = 12;
const EPS: f32 = 0.001;
const ALL_VARIANTS: i32 = voxel_lib::VARIANT_ALL;
const TRAPDOORS: i32 = 1 << 2;
type B = (i32, i32, i32, i32, i32, i32);

fn box_mesh(x0: f64, y0: f64, z0: f64, x1: f64, y1: f64, z1: f64) -> (Vec<f64>, Vec<i32>) {
    let verts = vec![
        x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1,
        x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1,
    ];
    let faces = vec![
        0, 1, 2, 0, 2, 3, 4, 6, 5, 4, 7, 6,
        0, 5, 1, 0, 4, 5, 3, 6, 7, 3, 2, 6,
        0, 7, 4, 0, 3, 7, 1, 6, 2, 1, 5, 6,
    ];
    (verts, faces)
}

/// 反向绕序的长方体（hollow 内壳）。
fn box_mesh_inverted(x0: f64, y0: f64, z0: f64, x1: f64, y1: f64, z1: f64) -> (Vec<f64>, Vec<i32>) {
    let (v, f) = box_mesh(x0, y0, z0, x1, y1, z1);
    let mut fi = Vec::with_capacity(f.len());
    for t in f.chunks_exact(3) {
        fi.extend_from_slice(&[t[0], t[2], t[1]]);
    }
    (v, fi)
}

fn merge(meshes: &[(Vec<f64>, Vec<i32>)]) -> (Vec<f64>, Vec<i32>) {
    let mut v: Vec<f64> = Vec::new();
    let mut f: Vec<i32> = Vec::new();
    for (mv, mf) in meshes {
        let base = (v.len() / 3) as i32;
        v.extend_from_slice(mv);
        f.extend(mf.iter().map(|&i| i + base));
    }
    (v, f)
}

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

/// 平面「8 字」曲线的扫掠管：单个闭合、自交（曲线交叉处两段管重叠）的网格。
fn figure_eight_tube(a: f64, b: f64, r_tube: f64, n: usize, sides: usize) -> (Vec<f64>, Vec<i32>) {
    let mut verts: Vec<f64> = Vec::new();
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
    let mut faces: Vec<i32> = Vec::new();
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
    cand: [i32; 3],
    body_len: usize,
    body_hash: u64,
}

/// 跑一次体素化，返回（完整输出, 指纹）。
fn run_raw(
    verts: &[f64], faces: &[i32], b: B, convex: bool, solid: bool, variants: i32,
) -> (Vec<i32>, Fingerprint) {
    let (min_x, min_y, min_z, max_x, max_y, max_z) = b;
    let out = voxelize(
        verts, faces,
        min_x, min_y, min_z, max_x, max_y, max_z,
        convex, solid, 0, None, variants, EPS, true,
    );
    assert!(out.len() >= HEADER_SIZE, "输出短于 header：{}", out.len());
    let fp = Fingerprint {
        candidate: out[4],
        interior: out[5],
        edge: out[6],
        air: out[7],
        hit: out[8],
        cand: [out[9], out[10], out[11]],
        body_len: out.len() - HEADER_SIZE,
        body_hash: fnv1a(&out[HEADER_SIZE..]),
    };
    (out, fp)
}

fn fingerprint(verts: &[f64], faces: &[i32], b: B, convex: bool, solid: bool, variants: i32) -> Fingerprint {
    run_raw(verts, faces, b, convex, solid, variants).1
}

fn cases() -> Vec<(&'static str, Fingerprint)> {
    let mut cases = Vec::new();

    // 1) 轴对齐立方体：实体模式不应再有对角 EDGE 伪影
    {
        let (v, f) = box_mesh(0.0, 0.0, 0.0, 4.0, 4.0, 4.0);
        cases.push(("cube_solid", fingerprint(&v, &f, (0, 0, 0, 4, 4, 4), false, true, ALL_VARIANTS)));
    }
    // 2) 球体（ALL / trapdoors）
    {
        let (v, f) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
        cases.push(("sphere_solid", fingerprint(&v, &f, (0, 0, 0, 32, 32, 32), false, true, ALL_VARIANTS)));
        cases.push(("sphere_trap_solid", fingerprint(&v, &f, (0, 0, 0, 32, 32, 32), false, true, TRAPDOORS)));
    }
    // 3) 重叠两盒：并集语义（交集不再是空气）
    {
        let (v, f) = merge(&[
            box_mesh(2.0, 2.0, 2.0, 10.0, 10.0, 10.0),
            box_mesh(6.0, 2.0, 2.0, 14.0, 10.0, 10.0),
        ]);
        cases.push(("overlap_boxes_solid", fingerprint(&v, &f, (0, 0, 0, 16, 12, 12), false, true, ALL_VARIANTS)));
    }
    // 4) 三盒链式重叠
    {
        let (v, f) = merge(&[
            box_mesh(2.0, 2.0, 2.0, 10.0, 10.0, 10.0),
            box_mesh(6.0, 2.0, 2.0, 14.0, 10.0, 10.0),
            box_mesh(10.0, 2.0, 2.0, 18.0, 10.0, 10.0),
        ]);
        cases.push(("three_chain_solid", fingerprint(&v, &f, (0, 0, 0, 20, 12, 12), false, true, ALL_VARIANTS)));
    }
    // 5) hollow：外壳 + 反向内壳，空腔保持空气
    {
        let (v, f) = merge(&[
            box_mesh(0.0, 0.0, 0.0, 8.0, 8.0, 8.0),
            box_mesh_inverted(2.0, 2.0, 2.0, 6.0, 6.0, 6.0),
        ]);
        cases.push(("hollow_solid", fingerprint(&v, &f, (0, 0, 0, 8, 8, 8), false, true, ALL_VARIANTS)));
    }
    // 6) 自交单网格：「8 字」管（交叉处应为并集）
    {
        let (v, f) = figure_eight_tube(8.0, 6.0, 3.0, 96, 12);
        cases.push(("figure8_solid", fingerprint(&v, &f, (-12, -10, -4, 12, 10, 4), false, true, ALL_VARIANTS)));
    }
    // 7) 多部件重叠（5 个相交球）
    {
        let (v, f) = merge(&[
            uv_sphere(14.0, 16.0, 16.0, 7.0, 20, 14),
            uv_sphere(22.0, 16.0, 16.0, 7.0, 20, 14),
            uv_sphere(18.0, 12.0, 16.0, 7.0, 20, 14),
            uv_sphere(18.0, 20.0, 16.0, 7.0, 20, 14),
            uv_sphere(18.0, 16.0, 22.0, 7.0, 20, 14),
        ]);
        cases.push(("multi5_solid", fingerprint(&v, &f, (0, 0, 0, 32, 32, 32), false, true, ALL_VARIANTS)));
    }
    // 8) 高面数（384 面）凸网格：超过凸包快路径阈值，回退通用分类器，
    //    此时 solid 参数生效（结果与 sphere_solid 相同）。低面数凸网格的快路径
    //    语义见 `convex_fast_path_ignores_solid_mode` / `high_poly_convex_falls_back_to_general_classifier`。
    {
        let (v, f) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
        cases.push(("sphere_highpoly_convex_solid", fingerprint(&v, &f, (0, 0, 0, 32, 32, 32), true, true, ALL_VARIANTS)));
    }
    cases
}

// ==================== 语义断言 ====================

fn has_block(out: &[i32], x: i32, y: i32, z: i32) -> bool {
    out[HEADER_SIZE..]
        .chunks_exact(5)
        .any(|c| c[0] == x && c[1] == y && c[2] == z)
}

#[test]
fn overlap_boxes_use_union_semantics() {
    let (v, f) = merge(&[
        box_mesh(2.0, 2.0, 2.0, 10.0, 10.0, 10.0),
        box_mesh(6.0, 2.0, 2.0, 14.0, 10.0, 10.0),
    ]);
    let b = (0, 0, 0, 16, 12, 12);
    let (_, parity) = run_raw(&v, &f, b, false, false, ALL_VARIANTS);
    let (solid_out, solid) = run_raw(&v, &f, b, false, true, ALL_VARIANTS);
    // 交集 4×8×8 = 256 格：奇偶模式全为空气，实体模式必须全部实心
    for x in 6..10 {
        for y in 2..10 {
            for z in 2..10 {
                assert!(
                    has_block(&solid_out, x, y, z),
                    "实体模式交集格 ({x},{y},{z}) 缺失（并集语义要求实心）"
                );
            }
        }
    }
    // 并集体积 = 512 + 512 - 256 = 768
    assert_eq!(solid.hit, 768, "重叠两盒并集命中数应为 768");
    assert_eq!(parity.hit, 512, "奇偶模式命中数应为 XOR 的 512（用于对照）");
}

#[test]
fn hollow_keeps_cavity_air() {
    let (v, f) = merge(&[
        box_mesh(0.0, 0.0, 0.0, 8.0, 8.0, 8.0),
        box_mesh_inverted(2.0, 2.0, 2.0, 6.0, 6.0, 6.0),
    ]);
    let b = (0, 0, 0, 8, 8, 8);
    let (out, fp) = run_raw(&v, &f, b, false, true, ALL_VARIANTS);
    // 空腔中心与内部若干格必须是空气
    for p in [(4, 4, 4), (3, 4, 4), (4, 3, 5), (5, 5, 3)] {
        assert!(!has_block(&out, p.0, p.1, p.2), "hollow 空腔格 {p:?} 不应有方块");
    }
    // 壳体内应有方块
    for p in [(1, 4, 4), (4, 1, 1), (7, 4, 4)] {
        assert!(has_block(&out, p.0, p.1, p.2), "hollow 壳体格 {p:?} 应有方块");
    }
    assert!(fp.hit > 0);
}

#[test]
fn self_intersecting_mesh_uses_union() {
    let (v, f) = figure_eight_tube(8.0, 6.0, 3.0, 96, 12);
    let b = (-12, -10, -4, 12, 10, 4);
    let (solid_out, solid) = run_raw(&v, &f, b, false, true, ALL_VARIANTS);
    let (parity_out, parity) = run_raw(&v, &f, b, false, false, ALL_VARIANTS);
    // 交叉点附近格：实体模式实心、奇偶模式空气
    assert!(has_block(&solid_out, 0, 0, 0), "8 字管交叉处应实心（并集）");
    assert!(!has_block(&parity_out, 0, 0, 0), "奇偶模式交叉处为空气（XOR 缺口）");
    assert!(solid.hit > parity.hit, "并集命中数应大于奇的 XOR 命中数");
}

#[test]
fn convex_fast_path_ignores_solid_mode() {
    // 12 面盒子走半空间凸包快路径（阈值 16 面）：该路径与 solid 无关，结果逐位相同。
    let (v, f) = box_mesh(0.0, 0.0, 0.0, 4.0, 4.0, 4.0);
    let b = (0, 0, 0, 4, 4, 4);
    let (a, _) = run_raw(&v, &f, b, true, false, ALL_VARIANTS);
    let (c, _) = run_raw(&v, &f, b, true, true, ALL_VARIANTS);
    // 只比较确定性字段：header[0..4] 是线程数/耗时，天然不同
    assert_eq!(a.len(), c.len(), "凸包路径 solid 参数不应改变输出长度");
    assert_eq!(a[4..], c[4..], "低面数凸包快路径（convex=true）必须忽略 solid 参数，确定性输出逐位相同");
}

#[test]
fn high_poly_convex_falls_back_to_general_classifier() {
    // 384 面 > 16 面阈值：不再走 O(面数×盒数) 的半空间快路径，改为通用 BVH 分类。
    // 此时 solid 参数按通用语义生效；两种 solid 取值都必须与 convex=false 逐位一致。
    let (v, f) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
    assert!(f.len() / 3 > 16, "测试前提：面数超过凸包快路径阈值");
    let b = (0, 0, 0, 32, 32, 32);
    for solid in [false, true] {
        let (with_flag, _) = run_raw(&v, &f, b, true, solid, ALL_VARIANTS);
        let (without_flag, _) = run_raw(&v, &f, b, false, solid, ALL_VARIANTS);
        assert_eq!(
            with_flag[4..], without_flag[4..],
            "高面数凸网格应回退通用分类器：convex={solid} 时与 convex=false 逐位一致"
        );
    }
}

#[test]
fn disjoint_boxes_agree_with_parity() {
    let (v, f) = merge(&[
        box_mesh(2.0, 2.0, 2.0, 10.0, 10.0, 10.0),
        box_mesh(14.0, 2.0, 2.0, 22.0, 10.0, 10.0),
    ]);
    let b = (0, 0, 0, 24, 12, 12);
    let (_, p) = run_raw(&v, &f, b, false, false, ALL_VARIANTS);
    let (_, s) = run_raw(&v, &f, b, false, true, ALL_VARIANTS);
    assert_eq!(p.hit, s.hit, "不相交部件两种模式命中数应一致");
    assert_eq!(s.hit, 1024);
}

#[test]
fn empty_mesh_solid_is_empty() {
    let v: Vec<f64> = Vec::new();
    let f: Vec<i32> = Vec::new();
    let (out, fp) = run_raw(&v, &f, (0, 0, 0, 8, 8, 8), false, true, ALL_VARIANTS);
    assert_eq!(out.len(), HEADER_SIZE);
    assert_eq!(fp.hit, 0);
}

// ==================== 逐位黄金值 ====================

#[test]
#[ignore]
fn emit_golden() {
    println!("\n===== SOLID GOLDEN BEGIN =====");
    for (name, fp) in cases() {
        println!(
            "{name}\tcandidate={} interior={} edge={} air={} hit={} cand={:?} body_len={} body_hash=0x{:016x}",
            fp.candidate, fp.interior, fp.edge, fp.air, fp.hit, fp.cand, fp.body_len, fp.body_hash
        );
    }
    println!("===== SOLID GOLDEN END =====\n");
}

/// 实体模式黄金值（2026-11-01 首次采集；2026-12-30 更新凸包回退语义后重采集）。
///
/// 语义要点：`cube_solid` edge=0（无奇偶伪影）；`overlap_boxes_solid` /
/// `three_chain_solid` interior 分别为 768/1024（并集而非 XOR 的 512）；
/// `hollow_solid` interior=448（空腔保持空气）；`figure8_solid` 交叉区为实心；
/// `sphere_highpoly_convex_solid`（384 面 > 16 面阈值，回退通用分类器）与
/// `sphere_solid` 逐位相同。
const GOLDEN: &[(&str, i32, i32, i32, i32, i32, [i32; 3], usize, u64)] = &[
    ("cube_solid",           125,   64,    0,    61,   64, [0, 0, 0],           320, 0x6ac2_eab9_608b_8225),
    ("sphere_solid",         35937, 11592, 4184, 20161, 14240, [292880, 192, 128], 71200, 0x7b0c_09ef_e623_b5b1),
    ("sphere_trap_solid",    35937, 11592, 4184, 20161, 14232, [29288, 48, 48],    71160, 0xed2c_aed3_61e5_1be5),
    ("overlap_boxes_solid",  2873,  768,   0,    2105,  768,  [0, 0, 0],          3840,  0x819b_c6f9_37c5_c3a5),
    ("three_chain_solid",    3549,  1024,  0,    2525,  1024, [0, 0, 0],          5120,  0x7c0d_7233_923c_5fa5),
    ("hollow_solid",         729,   448,   0,    281,   448,  [0, 0, 0],          2240,  0x35f1_8ae5_092f_8ca5),
    ("figure8_solid",        4725,  664,   1400, 2661,  1728, [95180, 16, 16],    8640,  0xccd9_5f18_79af_7549),
    ("multi5_solid",         35937, 1524,  3480, 30933, 4416, [243600, 0, 0],     22080, 0x39ae_14e1_d22c_35c5),
    ("sphere_highpoly_convex_solid", 35937, 11592, 4184, 20161, 14240, [292880, 192, 128], 71200, 0x7b0c_09ef_e623_b5b1),
];

#[test]
fn solid_golden_values_unchanged() {
    let actual = cases();
    if GOLDEN.is_empty() {
        println!("[solid golden] GOLDEN 为空：跳过断言，先运行 emit_golden 采集基线");
        return;
    }
    assert_eq!(actual.len(), GOLDEN.len(), "用例数量变化");
    for ((name, fp), g) in actual.iter().zip(GOLDEN.iter()) {
        let (gname, candidate, interior, edge, air, hit, cand, body_len, body_hash) = *g;
        assert_eq!(*name, gname, "用例顺序与黄金值表不匹配");
        let expected = Fingerprint {
            candidate, interior, edge, air, hit, cand, body_len, body_hash,
        };
        assert_eq!(
            *fp, expected,
            "\n用例 {gname} 实体模式输出偏离黄金值。\n实际:   {fp:?}\n期望:   {expected:?}\n\
             如为有意的行为变更，请说明原因后用 emit_golden 重新生成基线。"
        );
    }
}

/// 并行确定性：实体模式（光栅化 + 泛洪 + winding）必须跨运行逐位一致。
#[test]
fn solid_deterministic_across_runs() {
    let first = cases();
    for _ in 0..2 {
        let again = cases();
        for ((n1, f1), (n2, f2)) in first.iter().zip(again.iter()) {
            assert_eq!(f1, f2, "用例 {n1}/{n2} 在重复运行间输出不一致");
        }
    }
}
