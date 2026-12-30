//! Phase 0 安全网：voxelize 黄金值回归测试。
//!
//! 目的：在重构前锁定 mesh 体素化路径的**逐位输出**，使后续删除孤儿代码、
//! 拆分模块、调优性能时能立即发现行为漂移。
//!
//! 断言范围：
//! - header 的**确定项** `[4..12]`（候选/interior/edge/air/hit/cand16/32/64）
//! - body 的长度 + FNV-1a 哈希 + 首尾采样
//!
//! **不断言** `[0..4]`：`[0]`线程数、`[1]`核数为机器相关，`[2]`preclass_ms、
//! `[3]`match_ms 为耗时。
//!
//! 输出顺序确定性依据：`voxelize` 用 `(0..total).into_par_iter().zip(...)`
//! 索引并行迭代器 + `collect()`，rayon 保证按索引序归约（lib.rs:816-835）。
//!
//! 重新生成黄金值：
//! ```text
//! cargo test -p voxel_lib --locked --test golden_voxelize emit_golden -- --nocapture --ignored
//! ```

use voxel_lib::voxelize;

/// 全部变体类别开启（位掩码）。
const ALL_VARIANTS: i32 = voxel_lib::VARIANT_ALL;
/// 全部关闭（仅 TYPE_FULL）。
const NO_VARIANTS: i32 = 0;

/// 与 `MoreScriptConfig.voxelEps` 默认值一致（MoreScriptConfig.java:29 = 0.001f）。
const EPS: f32 = 0.001;

/// 生成一个轴对齐长方体网格（12 三角形）。
///
/// **绕序契约（重要）**：`test_inside_convex_fast`（lib.rs:201-209）要求面法线
/// **朝外** —— 内点判据是 `n·p + d0 <= eps` 对所有面成立，其中
/// `n = (v1-v0) × (v2-v0)`（lib.rs:145-149）。绕序反了会让凸包路径判定
/// 全部点在外，**静默产出 0 个方块且无任何报错**。
/// 下方 6 个面的法线方向已逐面验算。
/// （BVH 非凸路径用射线奇偶计数，与绕序无关。）
///
/// 返回 (顶点扁平数组, 面索引扁平数组)，面索引按 `base` 偏移。
fn box_mesh(
    x0: f64, y0: f64, z0: f64,
    x1: f64, y1: f64, z1: f64,
    base: i32,
) -> (Vec<f64>, Vec<i32>) {
    let verts = vec![
        x0, y0, z0, // 0
        x1, y0, z0, // 1
        x1, y0, z1, // 2
        x0, y0, z1, // 3
        x0, y1, z0, // 4
        x1, y1, z0, // 5
        x1, y1, z1, // 6
        x0, y1, z1, // 7
    ];
    let f = |a: i32, b: i32, c: i32| [a + base, b + base, c + base];
    let mut faces = Vec::with_capacity(36);
    for tri in [
        f(0, 1, 2), f(0, 2, 3), // 底 -Y
        f(4, 6, 5), f(4, 7, 6), // 顶 +Y
        f(0, 5, 1), f(0, 4, 5), // 前 -Z
        f(3, 6, 7), f(3, 2, 6), // 后 +Z
        f(0, 7, 4), f(0, 3, 7), // 左 -X
        f(1, 6, 2), f(1, 5, 6), // 右 +X
    ] {
        faces.extend_from_slice(&tri);
    }
    (verts, faces)
}

/// 四面体（4 顶点 4 面）。
fn tetra_mesh(s: f64) -> (Vec<f64>, Vec<i32>) {
    let verts = vec![
        0.0, 0.0, 0.0, // 0
        s, 0.0, 0.0,   // 1
        0.0, 0.0, s,   // 2
        0.0, s, 0.0,   // 3
    ];
    // 绕序同 box_mesh：法线朝外，已逐面验算。
    let faces = vec![
        0, 1, 2, // 底 -Y
        0, 3, 1, // 前 -Z
        0, 2, 3, // 左 -X
        1, 3, 2, // 斜 (+,+,+)
    ];
    (verts, faces)
}

/// 两个不相交长方体的并集（非凸，考察 BVH 多枝路径）。
fn two_boxes() -> (Vec<f64>, Vec<i32>) {
    let (mut v, mut f) = box_mesh(0.0, 0.0, 0.0, 2.0, 2.0, 2.0, 0);
    let (v2, f2) = box_mesh(4.0, 0.0, 0.0, 6.0, 2.0, 2.0, 8);
    v.extend_from_slice(&v2);
    f.extend_from_slice(&f2);
    (v, f)
}

/// FNV-1a 64 位哈希，用于紧凑锁定 body 内容。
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

/// 一次体素化调用的可断言指纹。
#[derive(Debug, PartialEq, Eq)]
struct Fingerprint {
    /// header[4] 候选总数
    candidate: i32,
    /// header[5] interior
    interior: i32,
    /// header[6] edge
    edge: i32,
    /// header[7] air
    air: i32,
    /// header[8] hit（实际放置方块数）
    hit: i32,
    /// header[9..12] cand16/32/64
    cand: [i32; 3],
    /// body 元素个数（应为 hit * 5）
    body_len: usize,
    /// body 的 FNV-1a 哈希
    body_hash: u64,
}

const HEADER_SIZE: usize = 12;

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
        convex, false, 0, None, variants,
        EPS,
        true, // collect_stats：锁定 cand16/32/64
    );
    assert!(
        out.len() >= HEADER_SIZE,
        "输出短于 header：{} < {}",
        out.len(),
        HEADER_SIZE
    );
    let body = &out[HEADER_SIZE..];
    Fingerprint {
        candidate: out[4],
        interior: out[5],
        edge: out[6],
        air: out[7],
        hit: out[8],
        cand: [out[9], out[10], out[11]],
        body_len: body.len(),
        body_hash: fnv1a(body),
    }
}

/// 全部测试用例的统一定义，供断言与黄金值发射共用。
fn cases() -> Vec<(&'static str, Fingerprint)> {
    let (cube_v, cube_f) = box_mesh(0.0, 0.0, 0.0, 4.0, 4.0, 4.0, 0);
    let (frac_v, frac_f) = box_mesh(0.3, 0.3, 0.3, 3.7, 3.7, 3.7, 0);
    let (tet_v, tet_f) = tetra_mesh(4.0);
    let (tb_v, tb_f) = two_boxes();

    vec![
        (
            "cube_convex",
            fingerprint(&cube_v, &cube_f, (0, 0, 0, 4, 4, 4), true, ALL_VARIANTS),
        ),
        (
            "cube_bvh",
            fingerprint(&cube_v, &cube_f, (0, 0, 0, 4, 4, 4), false, ALL_VARIANTS),
        ),
        (
            "cube_no_variants",
            fingerprint(&cube_v, &cube_f, (0, 0, 0, 4, 4, 4), false, NO_VARIANTS),
        ),
        (
            "frac_box_bvh",
            fingerprint(&frac_v, &frac_f, (0, 0, 0, 4, 4, 4), false, ALL_VARIANTS),
        ),
        (
            "tetra_bvh",
            fingerprint(&tet_v, &tet_f, (0, 0, 0, 4, 4, 4), false, ALL_VARIANTS),
        ),
        (
            "two_boxes_bvh",
            fingerprint(&tb_v, &tb_f, (0, 0, 0, 6, 2, 2), false, ALL_VARIANTS),
        ),
        (
            // 包围盒远大于网格：考察空气占比与（将来）粗筛优化的等价性
            "cube_padded_bounds",
            fingerprint(&cube_v, &cube_f, (-3, -3, -3, 7, 7, 7), false, ALL_VARIANTS),
        ),
    ]
}

/// 发射当前实现的黄金值（用于首次生成或有意更新基线）。
/// 默认 `#[ignore]`，不参与常规回归。
#[test]
#[ignore]
fn emit_golden() {
    println!("\n===== GOLDEN BEGIN =====");
    for (name, fp) in cases() {
        println!(
            "{name}\tcandidate={} interior={} edge={} air={} hit={} cand={:?} body_len={} body_hash=0x{:016x}",
            fp.candidate, fp.interior, fp.edge, fp.air, fp.hit, fp.cand, fp.body_len, fp.body_hash
        );
    }
    println!("===== GOLDEN END =====\n");
}

/// 凸包路径与 BVH 路径对**同一凸网格**应产出一致的实心体积。
///
/// 这是针对「绕序契约」失效模式的守卫：若面法线方向被改错，
/// `test_inside_convex_fast` 会判定所有点在外，凸包路径**静默产出 0 个方块**
/// 且无任何报错。此测试把该失效变成可见的红灯。
#[test]
fn convex_path_agrees_with_bvh_on_convex_mesh() {
    let (v, f) = box_mesh(0.0, 0.0, 0.0, 4.0, 4.0, 4.0, 0);
    let bounds = (0, 0, 0, 4, 4, 4);
    let convex_fp = fingerprint(&v, &f, bounds, true, ALL_VARIANTS);
    let bvh_fp = fingerprint(&v, &f, bounds, false, ALL_VARIANTS);

    assert!(
        convex_fp.hit > 0,
        "凸包路径产出 0 个方块 —— 极可能是面绕序反了（法线须朝外，见 box_mesh 文档）"
    );
    assert_eq!(
        convex_fp.interior + convex_fp.edge,
        bvh_fp.interior + bvh_fp.edge,
        "凸包路径与 BVH 路径对同一凸网格的实心体素总数应一致"
    );
    assert_eq!(
        convex_fp.air, bvh_fp.air,
        "凸包路径与 BVH 路径的空气体素数应一致"
    );
}

/// 黄金值基线：2026-08-20 于重构前的实现上采集（Phase 0 安全网）。
///
/// 字段顺序：candidate, interior, edge, air, hit, cand16, cand32, cand64, body_len, body_hash
///
/// **2026-11-01 重新采集（分类粗筛落地）**：`voxel_lib` 的分类阶段加入
/// 「盒内无三角形 → 一次射线判定整盒」的粗筛（`mesh_voxel::classify_region`）。
/// 数学上等价，唯一可见差异是**轴对齐实体的主对角内部格**：
/// 旧实现里这些格子因「三条轴射线同时命中三角形公共边」的浮点退化被误判为 EDGE，
/// 粗筛给出正确的 INTERIOR。它们位于实心体内部、不可见，原本放的也是 TYPE_FULL
/// （fill=100），改为 INTERIOR（fill=-1）后**方块放置结果不变**，仅统计头计数与
/// body 的 fill 字段变化。受影响用例：cube_bvh / cube_no_variants /
/// frac_box_bvh / cube_padded_bounds；cube_convex / tetra_bvh / two_boxes_bvh 逐位不变。
///
/// 若此测试变红，说明 mesh 体素化路径的输出发生了**逐位变化**。
/// 重构期间任何一处红灯都必须先解释清楚原因，确认是有意的行为变更后
/// 才用 `emit_golden` 重新生成基线。
const GOLDEN: &[(&str, i32, i32, i32, i32, i32, [i32; 3], usize, u64)] = &[
    ("cube_convex",        125, 64,  0,   61,   64, [0, 0, 0],    320, 0x6ac2_eab9_608b_8225),
    ("cube_bvh",           125, 62,  2,   61,   64, [110, 0, 0],  320, 0x58d4_2336_1c7f_f40d),
    ("cube_no_variants",   125, 62,  2,   61,   64, [2, 0, 0],    320, 0x58d4_2336_1c7f_f40d),
    ("frac_box_bvh",       125,  8, 56,   61,   64, [3545, 0, 0], 320, 0x32b6_d293_d56c_77e6),
    ("tetra_bvh",          125,  4, 16,  105,   10, [1120, 0, 0],  50, 0xcfab_f713_d913_1de6),
    ("two_boxes_bvh",       63, 12,  4,   47,   16, [220, 0, 0],   80, 0x6a69_aa97_3c67_2acd),
    ("cube_padded_bounds", 1331, 62, 2, 1267,   64, [110, 0, 0],  320, 0x58d4_2336_1c7f_f40d),
];

/// 逐位回归：当前输出必须与重构前采集的黄金值完全一致。
#[test]
fn golden_values_unchanged() {
    let actual = cases();
    assert_eq!(
        actual.len(),
        GOLDEN.len(),
        "用例数量变化：实际 {} 个，黄金值 {} 个",
        actual.len(),
        GOLDEN.len()
    );
    for ((name, fp), g) in actual.iter().zip(GOLDEN.iter()) {
        let (gname, candidate, interior, edge, air, hit, cand, body_len, body_hash) = *g;
        assert_eq!(*name, gname, "用例顺序与黄金值表不匹配");
        let expected = Fingerprint {
            candidate,
            interior,
            edge,
            air,
            hit,
            cand,
            body_len,
            body_hash,
        };
        assert_eq!(
            *fp, expected,
            "\n用例 {gname} 输出偏离黄金值基线。\n实际:   {fp:?}\n期望:   {expected:?}\n\
             如为有意的行为变更，请说明原因后用 emit_golden 重新生成基线。"
        );
    }
}

/// 并行确定性：同一输入重复多次，指纹必须完全一致。
/// 覆盖 rayon 归约顺序与原子计数的确定性。
#[test]
fn deterministic_across_runs() {
    let first = cases();
    for _ in 0..4 {
        let again = cases();
        for ((n1, f1), (n2, f2)) in first.iter().zip(again.iter()) {
            assert_eq!(n1, n2, "用例顺序不稳定");
            assert_eq!(f1, f2, "用例 {n1} 在重复运行间输出不一致（并行不确定性）");
        }
    }
}

/// 内部自洽：候选数 = interior + edge + air；hit*5 = body 长度。
#[test]
fn header_self_consistency() {
    for (name, fp) in cases() {
        assert_eq!(
            fp.candidate,
            fp.interior + fp.edge + fp.air,
            "用例 {name}：candidate 应等于 interior+edge+air"
        );
        assert_eq!(
            fp.body_len,
            fp.hit as usize * 5,
            "用例 {name}：body 长度应为 hit×5（BLOCK_STRIDE=5）"
        );
        assert!(
            fp.hit <= fp.interior + fp.edge,
            "用例 {name}：hit 不应超过 interior+edge"
        );
    }
}

/// 关闭全部变体时，所有方块必须是 TYPE_FULL(=0)。
#[test]
fn no_variants_yields_only_full() {
    let (cube_v, cube_f) = box_mesh(0.0, 0.0, 0.0, 4.0, 4.0, 4.0, 0);
    let out = voxelize(
        &cube_v, &cube_f,
        0, 0, 0, 4, 4, 4,
        false, false, 0, None, NO_VARIANTS,
        EPS,
        true,
    );
    let body = &out[HEADER_SIZE..];
    assert!(!body.is_empty(), "应至少产出一个方块");
    for (i, chunk) in body.chunks_exact(5).enumerate() {
        assert_eq!(
            chunk[3],
            voxel_lib::TYPE_FULL,
            "第 {i} 个方块类型码应为 TYPE_FULL，实际 {}",
            chunk[3]
        );
    }
}

/// 类型码必须落在 [0, TYPE_COUNT) 内 —— 防 Java 侧 typeCounts[ty]++ 越界。
#[test]
fn type_codes_within_protocol_range() {
    for (name, _) in cases() {
        let _ = name;
    }
    let inputs: Vec<(&str, Vec<f64>, Vec<i32>, (i32, i32, i32, i32, i32, i32), bool)> = vec![
        ("cube", box_mesh(0.0, 0.0, 0.0, 4.0, 4.0, 4.0, 0).0, box_mesh(0.0, 0.0, 0.0, 4.0, 4.0, 4.0, 0).1, (0, 0, 0, 4, 4, 4), false),
        ("frac", box_mesh(0.3, 0.3, 0.3, 3.7, 3.7, 3.7, 0).0, box_mesh(0.3, 0.3, 0.3, 3.7, 3.7, 3.7, 0).1, (0, 0, 0, 4, 4, 4), false),
        ("tetra", tetra_mesh(4.0).0, tetra_mesh(4.0).1, (0, 0, 0, 4, 4, 4), false),
    ];
    for (name, v, f, b, convex) in inputs {
        let (min_x, min_y, min_z, max_x, max_y, max_z) = b;
        let out = voxelize(
            &v, &f,
            min_x, min_y, min_z, max_x, max_y, max_z,
            convex, false, 0, None, ALL_VARIANTS,
            EPS,
            true,
        );
        for chunk in out[HEADER_SIZE..].chunks_exact(5) {
            let ty = chunk[3];
            assert!(
                ty >= 0 && (ty as usize) < voxel_lib::TYPE_COUNT,
                "用例 {name}：类型码 {ty} 越出协议范围 [0, {})",
                voxel_lib::TYPE_COUNT
            );
        }
    }
}

/// fillPct 语义：-1(interior) / -2(interior 紧邻 edge) / 0..=100(edge)。
#[test]
fn fill_pct_semantics() {
    let (v, f) = box_mesh(0.3, 0.3, 0.3, 3.7, 3.7, 3.7, 0);
    let out = voxelize(
        &v, &f,
        0, 0, 0, 4, 4, 4,
        false, false, 0, None, ALL_VARIANTS,
        EPS,
        true,
    );
    for chunk in out[HEADER_SIZE..].chunks_exact(5) {
        let fill = chunk[4];
        assert!(
            fill == -1 || fill == -2 || (0..=100).contains(&fill),
            "非法 fillPct：{fill}"
        );
    }
}
