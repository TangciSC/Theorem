//! 薄区域分区实验的自动验证（进游戏前的确定性检查）。
//!
//! 用户对「细」的定义是**严格小于 1 格**，所以这里的场景专门压边界：
//! - 1/16 厚薄板（z=0 层）          → 必须进薄区域（`fill = -3`）
//! - 15/16 厚薄板（0.9375 < 1 格）  → 必须进薄区域
//! - 正好 1 格厚的板                → **不得**进薄区域（边界值，容差保护）
//! - 2 格厚实心块                   → 不得进薄区域
//!
//! 运行：
//! ```text
//! cargo test -p voxel_lib --test thin_debug -- --nocapture
//! ```

use voxel_lib::voxelize;

/// 全部变体类别开启。
const ALL_VARIANTS: i32 = voxel_lib::VARIANT_ALL;
/// 与 `voxel_lib::mesh_voxel::THIN_DEBUG_BIT` 一致（crate 内常量，集成测试里复写值）。
const THIN_DEBUG_BIT: i32 = 1 << 30;
/// 与 `MoreScriptConfig.voxelEps` 默认值一致。
const EPS: f32 = 0.001;
/// `variant_core::HEADER_SIZE` / `BLOCK_STRIDE` 的镜像。
const HEADER: usize = 12;
const STRIDE: usize = 5;
/// 薄区域哨兵（与 `thin::FILL_THIN_DEBUG` 一致）。
const FILL_THIN: i32 = -3;
/// 薄板必须落在的层（1/16 板在 z=0；15/16 板跨 z=1..2；开放面片在 z=5）。
const THIN_LAYERS: [i32; 4] = [0, 1, 2, 5];
/// 正好 1 格厚的板所在层（不得被判薄）。
const SLAB_ONE_LAYERS: [i32; 2] = [3, 4];

/// 生成轴对齐长方体网格（12 三角形，法线朝外）。
///
/// 顶点/绕序与 `golden_voxelize.rs::box_mesh` 逐字相同（该处已逐面验算）。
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

/// 解析输出体：[x, y, z, type, fill] 五元组。
fn parse_blocks(out: &[i32]) -> Vec<(i32, i32, i32, i32, i32)> {
    let mut blocks = Vec::new();
    let mut i = HEADER;
    while i + STRIDE <= out.len() {
        blocks.push((out[i], out[i + 1], out[i + 2], out[i + 3], out[i + 4]));
        i += STRIDE;
    }
    blocks
}

/// 场景：四种厚度的板上下叠放（互不相交），覆盖「<1 格 / 正好 1 格 / 2 格」。
fn thickness_ladder() -> (Vec<f64>, Vec<i32>) {
    let mut verts = Vec::new();
    let mut faces = Vec::new();
    // 1) 1/16 厚：z 0.2..0.2625（落在 z=0 层）
    let (v, f) = box_mesh(0.0, 0.0, 0.2, 8.0, 8.0, 0.2625, 0);
    verts.extend_from_slice(&v);
    faces.extend_from_slice(&f);
    // 2) 15/16 厚：z 1.2..2.1375（跨 z=1..2 层，0.9375 < 1 格）
    let (v, f) = box_mesh(0.0, 0.0, 1.2, 8.0, 8.0, 2.1375, 8);
    verts.extend_from_slice(&v);
    faces.extend_from_slice(&f);
    // 3) 正好 1 格厚：z 3.2..4.2（边界值，不得判薄）
    let (v, f) = box_mesh(0.0, 0.0, 3.2, 8.0, 8.0, 4.2, 16);
    verts.extend_from_slice(&v);
    faces.extend_from_slice(&f);
    // 4) 2 格厚：z 6.2..8.2（明确是厚体）
    let (v, f) = box_mesh(0.0, 0.0, 6.2, 8.0, 8.0, 8.2, 24);
    verts.extend_from_slice(&v);
    faces.extend_from_slice(&f);
    // 5) 开放面片（零厚度单面片）：z=5.5 平面，x/y 10..14。
    //    它没有任何体积可测 —— 若判不出薄，单面片模型在游戏里就是"完全没效果"。
    verts.extend_from_slice(&[
        10.0, 10.0, 5.5,
        14.0, 10.0, 5.5,
        14.0, 14.0, 5.5,
        10.0, 14.0, 5.5,
    ]);
    for tri in [[0i32, 1, 2], [0, 2, 3]] {
        faces.extend_from_slice(&[tri[0] + 32, tri[1] + 32, tri[2] + 32]);
    }
    (verts, faces)
}

#[test]
fn thin_region_is_split_from_thick_surfaces() {
    let (verts, faces) = thickness_ladder();
    let out = voxelize(
        &verts, &faces,
        0, 0, 0, 14, 14, 8,
        false, // convex
        true,  // solid（默认模式）
        1,     // 深轮策略 B
        None,  // GPU
        ALL_VARIANTS | THIN_DEBUG_BIT,
        EPS,
        false,
    );
    assert!(out.len() >= HEADER, "voxelize 返回失败（长度 {}）", out.len());

    let blocks = parse_blocks(&out);
    let thin: Vec<(i32, i32, i32)> = blocks
        .iter()
        .filter(|b| b.4 == FILL_THIN)
        .map(|b| (b.0, b.1, b.2))
        .collect();
    let solid_blocks: Vec<&(i32, i32, i32, i32, i32)> =
        blocks.iter().filter(|b| b.4 != FILL_THIN).collect();

    let mut layers: Vec<i32> = thin.iter().map(|t| t.2).collect();
    layers.sort_unstable();
    layers.dedup();
    println!(
        "总方块 {} / 薄区域 {} / 其它 {}；薄区域层 = {:?}",
        blocks.len(), thin.len(), solid_blocks.len(), layers
    );

    // 1) 两块薄板必须被识别（1/16 与 15/16 各 81 格，给边界留余量）
    assert!(!thin.is_empty(), "薄区域为空 —— 薄板没有被分区");
    assert!(
        thin.len() >= 140,
        "薄区域只有 {} 格，预期 ≥ 140（两块 8×8 薄板）",
        thin.len()
    );

    // 2) 薄区域只能出现在两块薄板所在的层
    for &(x, y, z) in &thin {
        assert!(
            THIN_LAYERS.contains(&z),
            "格子 ({x},{y},{z}) 被误判为薄区域（只应出现在 {THIN_LAYERS:?}）"
        );
    }

    // 3) 正好 1 格厚的板：层内不得出现任何薄区域（用户定义「<1 格」的边界）
    for z in SLAB_ONE_LAYERS {
        let bad = thin.iter().filter(|t| t.2 == z).count();
        assert_eq!(bad, 0, "正好 1 格厚的板在 z={z} 层被误判为薄区域（{bad} 格）");
    }

    // 4) 厚体仍要正常出方块（分区没有把厚实体吃掉）
    let thick_blocks = solid_blocks.iter().filter(|b| b.2 >= 3).count();
    assert!(thick_blocks > 0, "1 格/2 格厚的板没有任何方块，说明分区把厚实体吃掉了");

    // 5) 打印各层薄区域格数，便于人工核对
    for z in 0..=8 {
        let n = thin.iter().filter(|t| t.2 == z).count();
        if n > 0 {
            println!("  z={z}: 薄区域 {n} 格");
        }
    }
}

#[test]
fn thin_debug_channel_is_opt_in() {
    let (verts, faces) = thickness_ladder();
    let out = voxelize(
        &verts, &faces,
        0, 0, 0, 14, 14, 8,
        false, true, 1, None,
        ALL_VARIANTS, // 不带实验位
        EPS,
        false,
    );
    assert!(out.len() >= HEADER, "voxelize 返回失败");
    let blocks = parse_blocks(&out);
    assert!(
        blocks.iter().all(|b| b.4 != FILL_THIN),
        "关闭实验位后仍出现 fill=-3，调试通道泄漏到普通路径"
    );
}
