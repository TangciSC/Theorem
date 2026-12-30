//! Regression tests for the r16 sweep optimization + convex fallback + input validation.
//! (The golden suites lock the numerical outputs; these lock the new safety/fallback contracts.)

use voxel_lib::{voxelize, VARIANT_ALL};

const EPS: f32 = 0.001;

fn box_mesh(x0: f64, y0: f64, z0: f64, x1: f64, y1: f64, z1: f64) -> (Vec<f64>, Vec<i32>) {
    let verts = vec![
        x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1,
        x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1,
    ];
    let faces = vec![
        0, 1, 2, 0, 2, 3, 4, 6, 5, 4, 7, 6, 0, 5, 1, 0, 4, 5,
        3, 6, 7, 3, 2, 6, 0, 7, 4, 0, 3, 7, 1, 6, 2, 1, 5, 6,
    ];
    (verts, faces)
}

fn uv_sphere(cx: f64, cy: f64, cz: f64, r: f64, seg: usize, ring: usize) -> (Vec<f64>, Vec<i32>) {
    let mut verts = Vec::new();
    for i in 0..=ring {
        let theta = std::f64::consts::PI * i as f64 / ring as f64;
        let (st, ct) = theta.sin_cos();
        for j in 0..seg {
            let phi = 2.0 * std::f64::consts::PI * j as f64 / seg as f64;
            let (sp, cp) = phi.sin_cos();
            verts.extend_from_slice(&[cx + r * st * cp, cy + r * ct, cz + r * st * sp]);
        }
    }
    let idx = |i: usize, j: usize| -> i32 { (i * seg + (j % seg)) as i32 };
    let mut faces = Vec::new();
    for i in 0..ring {
        for j in 0..seg {
            let (a, b, c, d) = (idx(i, j), idx(i + 1, j), idx(i + 1, j + 1), idx(i, j + 1));
            faces.extend_from_slice(&[a, c, b, a, d, c]);
        }
    }
    (verts, faces)
}

fn call(
    verts: &[f64], faces: &[i32], convex: bool, solid: bool, eps: f32,
    bounds: (i32, i32, i32, i32, i32, i32), mask: i32,
) -> Vec<i32> {
    voxelize(
        verts, faces,
        bounds.0, bounds.1, bounds.2, bounds.3, bounds.4, bounds.5,
        convex, solid, 2, None, mask, eps, true,
    )
}

#[test]
fn high_poly_convex_falls_back_to_bvh() {
    // 384 面 > CONVEX_FAST_MAX_FACES：convex=true 应走与非 convex 相同的 BVH/solid 路径，
    // 输出逐位一致；这同时避免 O(面数 × 盒数) 的半空间分类悬崖。
    let (v, f) = uv_sphere(16.0, 16.0, 16.0, 14.5, 16, 12);
    let bounds = (0, 0, 0, 32, 32, 32);
    let convex = call(&v, &f, true, true, EPS, bounds, VARIANT_ALL);
    let plain = call(&v, &f, false, true, EPS, bounds, VARIANT_ALL);
    assert!(plain.len() > 12, "test mesh produced no blocks");
    assert_eq!(convex.len(), plain.len());
    assert_eq!(&convex[4..], &plain[4..], "high-poly convex must match BVH/solid path");
}

#[test]
fn low_poly_convex_still_works() {
    let (v, f) = box_mesh(4.0, 4.0, 4.0, 12.0, 12.0, 12.0);
    let bounds = (0, 0, 0, 16, 16, 16);
    let out = call(&v, &f, true, true, EPS, bounds, VARIANT_ALL);
    assert!(out.len() >= 12);
    assert_eq!(out[8], 8 * 8 * 8, "8x8x8 box should yield 512 blocks");
}

#[test]
fn invalid_inputs_return_empty_instead_of_panicking() {
    let (v, f) = box_mesh(4.0, 4.0, 4.0, 12.0, 12.0, 12.0);
    let bounds = (0, 0, 0, 16, 16, 16);

    // 合法输入作为对照
    assert!(!call(&v, &f, false, true, EPS, bounds, VARIANT_ALL).is_empty());

    // 顶点长度非 3 倍数
    let mut odd_v = v.clone();
    odd_v.push(0.0);
    assert!(call(&odd_v, &f, false, true, EPS, bounds, VARIANT_ALL).is_empty());

    // 面索引越界
    let mut bad_f = f.clone();
    bad_f[0] = 99_999;
    assert!(call(&v, &bad_f, false, true, EPS, bounds, VARIANT_ALL).is_empty());

    // 负索引
    let mut neg_f = f.clone();
    neg_f[1] = -1;
    assert!(call(&v, &neg_f, false, true, EPS, bounds, VARIANT_ALL).is_empty());

    // NaN / Inf 顶点
    let mut nan_v = v.clone();
    nan_v[0] = f64::NAN;
    assert!(call(&nan_v, &f, false, true, EPS, bounds, VARIANT_ALL).is_empty());
    let mut inf_v = v.clone();
    inf_v[1] = f64::INFINITY;
    assert!(call(&inf_v, &f, false, true, EPS, bounds, VARIANT_ALL).is_empty());

    // NaN eps（此前深轮会在空候选集上 unwrap panic）
    assert!(call(&v, &f, false, true, f32::NAN, bounds, VARIANT_ALL).is_empty());

    // 反向包围盒
    assert!(call(&v, &f, false, true, EPS, (16, 16, 16, 0, 0, 0), VARIANT_ALL).is_empty());

    // 合法空网格仍返回 12 项空头（不是失败）
    let empty = call(&[], &[], false, true, EPS, (0, 0, 0, 8, 8, 8), VARIANT_ALL);
    assert_eq!(empty.len(), 12);
    assert_eq!(empty[8], 0);
}
