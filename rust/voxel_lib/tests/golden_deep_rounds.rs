//! 深轮（r32/r64）变体匹配黄金值回归测试。
//!
//! 背景：常规黄金值（`golden_voxelize.rs` 的 7 个用例）**不会触发深轮**——
//! 它们的 header `cand32/cand64` 全为 0。而深轮是性能与正确性风险都最高的路径：
//! - 只有 r16 平票的格子才升级，单格 r64 前缀和代价极高；
//! - 深轮用「16³/32³ 加速表推断 + 逐点实测」混合计算 64³ 采样值。
//!
//! 本文件补上**会触发深轮**的用例（球体 ALL/trapdoors、旋转长方体、凸包路径），
//! 锁定这些路径的逐位输出：
//! - header 确定项 `[4..12]`（candidate/interior/edge/air/hit/cand16/32/64）；
//! - body 长度 + FNV-1a 哈希。
//!
//! 基线采集：2026-11-01，在「分类粗筛 + BVH 提速 + 懒建加速表」落地之后、
//! 「r32→r64 细表」落地之前采集。r64 细表落地后本测试**保持全绿**，
//! 即证明细表在这些深轮用例上输出逐位不变；另做过一次专项审计：
//! 2.02 亿个细表推断采样与逐点实测对比，0 错配（28 个用例输出全等）。
//!
//! 重新生成：
//! ```text
//! cargo test -p voxel_lib --locked --test golden_deep_rounds emit_golden -- --nocapture --ignored
//! ```

use voxel_lib::voxelize;

const HEADER_SIZE: usize = 12;
/// 与 `MoreScriptConfig.voxelEps` 默认值一致。
const EPS: f32 = 0.001;
const ALL_VARIANTS: i32 = voxel_lib::VARIANT_ALL;
/// 只开活板门：平票结构与 ALL 不同（实测能触发不同数量的深轮格）。
const TRAPDOORS: i32 = 1 << 2;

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

/// 任意旋转的长方体（含非特殊角，避开轴对齐退化与对称平票）。
fn rotated_box(sx: f64, sy: f64, sz: f64, ax: f64, ay: f64, az: f64, cx: f64, cy: f64, cz: f64) -> (Vec<f64>, Vec<i32>) {
    let (x0, y0, z0) = (-sx * 0.5, -sy * 0.5, -sz * 0.5);
    let (x1, y1, z1) = (sx * 0.5, sy * 0.5, sz * 0.5);
    let mut verts = vec![
        x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1,
        x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1,
    ];
    let faces = vec![
        0, 1, 2, 0, 2, 3, 4, 6, 5, 4, 7, 6,
        0, 5, 1, 0, 4, 5, 3, 6, 7, 3, 2, 6,
        0, 7, 4, 0, 3, 7, 1, 6, 2, 1, 5, 6,
    ];
    let (sa, ca) = ax.sin_cos();
    let (sb, cb) = ay.sin_cos();
    let (sc, cc) = az.sin_cos();
    for k in 0..(verts.len() / 3) {
        let (mut x, mut y, mut z) = (verts[k * 3], verts[k * 3 + 1], verts[k * 3 + 2]);
        let (y1, z1) = (y * ca - z * sa, y * sa + z * ca);
        y = y1; z = z1;
        let (x2, z2) = (x * cb + z * sb, -x * sb + z * cb);
        x = x2; z = z2;
        let (x3, y3) = (x * cc - y * sc, x * sc + y * cc);
        x = x3; y = y3;
        verts[k * 3] = x + cx;
        verts[k * 3 + 1] = y + cy;
        verts[k * 3 + 2] = z + cz;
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

fn fingerprint(
    verts: &[f64], faces: &[i32],
    bounds: (i32, i32, i32, i32, i32, i32),
    convex: bool,
    variants: i32,
) -> Fingerprint {
    let (min_x, min_y, min_z, max_x, max_y, max_z) = bounds;
    let out = voxelize(
        verts, faces,
        min_x, min_y, min_z, max_x, max_y, max_z,
        convex, false, 0, None, variants, EPS, true,
    );
    assert!(out.len() >= HEADER_SIZE, "输出短于 header：{}", out.len());
    Fingerprint {
        candidate: out[4],
        interior: out[5],
        edge: out[6],
        air: out[7],
        hit: out[8],
        cand: [out[9], out[10], out[11]],
        body_len: out.len() - HEADER_SIZE,
        body_hash: fnv1a(&out[HEADER_SIZE..]),
    }
}

fn cases() -> Vec<(&'static str, Fingerprint)> {
    let (sphere_v, sphere_f) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
    let (rot_v, rot_f) = rotated_box(14.0, 9.0, 11.0, 0.31, 0.47, 0.61, 16.0, 16.0, 16.0);
    let (csph_v, csph_f) = uv_sphere(16.0, 16.0, 16.0, 9.0, 20, 14);
    vec![
        (
            "sphere16x12_all",
            fingerprint(&sphere_v, &sphere_f, (0, 0, 0, 32, 32, 32), false, ALL_VARIANTS),
        ),
        (
            "sphere16x12_trapdoors",
            fingerprint(&sphere_v, &sphere_f, (0, 0, 0, 32, 32, 32), false, TRAPDOORS),
        ),
        (
            "rotated_box_all",
            fingerprint(&rot_v, &rot_f, (0, 0, 0, 32, 32, 32), false, ALL_VARIANTS),
        ),
        (
            // 凸包路径同样会进入深轮：prefsum 走逐点平面测试分支
            "sphere_convex_all",
            fingerprint(&csph_v, &csph_f, (0, 0, 0, 32, 32, 32), true, ALL_VARIANTS),
        ),
    ]
}

/// 发射当前实现的黄金值（首次生成或有意更新基线时使用）。
#[test]
#[ignore]
fn emit_golden() {
    println!("\n===== DEEP GOLDEN BEGIN =====");
    for (name, fp) in cases() {
        println!(
            "{name}\tcandidate={} interior={} edge={} air={} hit={} cand={:?} body_len={} body_hash=0x{:016x}",
            fp.candidate, fp.interior, fp.edge, fp.air, fp.hit, fp.cand, fp.body_len, fp.body_hash
        );
    }
    println!("===== DEEP GOLDEN END =====\n");
}

/// 深轮用例逐位回归。
///
/// 基线：2026-11-01（分类粗筛/BVH 提速/懒建加速表之后、r64 细表之前）采集；
/// r64 细表落地后必须保持全绿。
const GOLDEN: &[(&str, i32, i32, i32, i32, i32, [i32; 3], usize, u64)] = &[
    ("sphere16x12_all",       35937, 12016, 3128, 20793, 14240, [218960, 192, 128], 71200, 0x7b04_68ac_6c69_9641),
    ("sphere16x12_trapdoors", 35937, 12016, 3128, 20793, 14232, [21896, 48, 48],    71160, 0x43f6_267c_6ce8_6135),
    ("rotated_box_all",       35937, 986, 872, 34079, 1552,   [55550, 58, 8],        7760,  0x612e_debb_6aa2_7819),
    ("sphere_convex_all",     35937, 2424, 1160, 32353, 3232, [81200, 16, 16],       16160, 0xbd70_c739_9cbe_7a35),
];

#[test]
fn deep_round_golden_values_unchanged() {
    let actual = cases();
    if GOLDEN.is_empty() {
        println!("[deep golden] GOLDEN 为空：跳过断言，先运行 emit_golden 采集基线");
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
            "\n用例 {gname} 深轮输出偏离黄金值基线。\n实际:   {fp:?}\n期望:   {expected:?}\n\
             深轮是高风险路径：若为有意的行为变更，请说明原因后用 emit_golden 重新生成基线。"
        );
    }
}

/// 并行确定性：深轮路径同样必须跨运行逐位一致。
#[test]
fn deep_round_deterministic_across_runs() {
    let first = cases();
    for _ in 0..2 {
        let again = cases();
        for ((n1, f1), (n2, f2)) in first.iter().zip(again.iter()) {
            assert_eq!(f1, f2, "用例 {n1}/{n2} 在重复运行间输出不一致");
        }
    }
}

/// 深轮用例必须真的触发过深轮（否则本文件的保护是空的）。
#[test]
fn deep_round_cases_actually_trigger_deep_rounds() {
    for (name, fp) in cases() {
        assert!(
            fp.cand[1] > 0 || fp.cand[2] > 0,
            "用例 {name} 未触发深轮（cand32={} cand64={}）—— 测试覆盖失效",
            fp.cand[1], fp.cand[2]
        );
    }
}
