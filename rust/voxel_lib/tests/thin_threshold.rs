//! 运行时阈值（`morescript_thin_set_threshold` 的 Rust 侧对应物）行为验证。
//!
//! 场景：一块 **15/16 = 0.9375 格**厚的薄板。
//! - 阈值 1.0（默认，用户定义「<1 格」）→ 必须判薄；
//! - 阈值 0.5 → 不得判薄；
//! - 复位 1.0 → 重新判薄。
//!
//! 单独一个测试文件：阈值是进程级全局量，独立进程可避免与其它测试并行相撞。

use voxel_lib::{set_threshold, voxelize, VARIANT_ALL};

const THIN_DEBUG_BIT: i32 = 1 << 30;
const FILL_THIN: i32 = -3;
const HEADER: usize = 12;
const STRIDE: usize = 5;

/// 15/16 厚的板：x/y 0..8，z 1.2..2.1375。
fn plate_15_16() -> (Vec<f64>, Vec<i32>) {
    let (x0, y0, z0, x1, y1, z1) = (0.0, 0.0, 1.2, 8.0, 8.0, 2.1375);
    let verts = vec![
        x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1,
        x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1,
    ];
    let tris = [
        [0, 1, 2], [0, 2, 3],
        [4, 6, 5], [4, 7, 6],
        [0, 5, 1], [0, 4, 5],
        [3, 6, 7], [3, 2, 6],
        [0, 7, 4], [0, 3, 7],
        [1, 6, 2], [1, 5, 6],
    ];
    let mut faces = Vec::with_capacity(tris.len() * 3);
    for t in tris {
        faces.extend_from_slice(&t);
    }
    (verts, faces)
}

fn thin_cells(mask: i32) -> usize {
    let (verts, faces) = plate_15_16();
    let out = voxelize(&verts, &faces, 0, 0, 0, 8, 8, 3,
        false, true, 1, None, mask, 0.001, false);
    assert!(out.len() >= HEADER, "voxelize 失败");
    let mut n = 0;
    let mut i = HEADER;
    while i + STRIDE <= out.len() {
        if out[i + 4] == FILL_THIN {
            n += 1;
        }
        i += STRIDE;
    }
    n
}

#[test]
fn threshold_controls_partition() {
    let mask = VARIANT_ALL | THIN_DEBUG_BIT;

    assert_eq!(set_threshold(1.0), 1, "阈值 1.0 应被接受");
    let at_one = thin_cells(mask);
    assert!(at_one > 0, "阈值 1.0 时 15/16 薄板应判薄，实际 {at_one} 格");

    assert_eq!(set_threshold(0.5), 1, "阈值 0.5 应被接受");
    let at_half = thin_cells(mask);
    assert_eq!(at_half, 0, "阈值 0.5 时 15/16 薄板不应判薄，实际 {at_half} 格");

    // 非法值必须被拒绝且不改变当前阈值
    assert_eq!(set_threshold(0.0), 0, "0 应被拒绝");
    assert_eq!(set_threshold(f32::NAN), 0, "NaN 应被拒绝");
    assert_eq!(thin_cells(mask), 0, "非法值不应改变阈值");

    // 复位，保证同进程后续调用回到默认语义
    assert_eq!(set_threshold(1.0), 1);
    assert!(thin_cells(mask) > 0, "复位后应重新判薄");
}
