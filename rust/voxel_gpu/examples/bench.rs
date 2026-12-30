//! CPU vs GPU 深轮加速耗时对比（P1 验收）。
//!
//! 用法：cargo run -p voxel_gpu --release --example bench

use std::time::Instant;
use voxel_lib::gpu::{GpuDeepSampler, GpuSceneData};
use voxel_lib::voxelize;
use voxel_gpu::Session;

const EPS: f32 = 0.001;
const ALL: i32 = voxel_lib::VARIANT_ALL;
const TRAP: i32 = 1 << 2;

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

fn run(
    verts: &[f64], faces: &[i32], bounds: (i32, i32, i32, i32, i32, i32),
    solid: bool, r64_mode: i32, mask: i32, gpu: Option<&dyn GpuDeepSampler>,
) -> (Vec<i32>, f64) {
    let t = Instant::now();
    let out = voxelize(
        verts, faces,
        bounds.0, bounds.1, bounds.2, bounds.3, bounds.4, bounds.5,
        false, solid, r64_mode, gpu, mask, EPS, true,
    );
    (out, t.elapsed().as_secs_f64() * 1000.0)
}

fn median(xs: &mut [f64]) -> f64 {
    xs.sort_by(|a, b| a.partial_cmp(b).unwrap());
    xs[xs.len() / 2]
}

fn main() {
    // 初始化 GPU（复用全局设备；若不可用则只跑 CPU）
    let (v_probe, f_probe) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
    let probe_scene = GpuSceneData::build(&v_probe, &f_probe);
    let t = Instant::now();
    let session = Session::new(&probe_scene, 1).ok();
    let init_ms = t.elapsed().as_secs_f64() * 1000.0;
    let backend = session
        .as_ref()
        .map(|s| GpuDeepSampler::backend_name(s))
        .unwrap_or("none");
    println!("GPU backend={backend} init={init_ms:.1}ms\n");

    let cases: Vec<(&str, Vec<f64>, Vec<i32>, (i32, i32, i32, i32, i32, i32), bool, i32, i32)> = vec![
        (
            "sphere_384tri_32cube_A",
            uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12).0,
            uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12).1,
            (0, 0, 0, 32, 32, 32), true, 0, ALL,
        ),
        (
            "sphere_384tri_32cube_A_trap",
            uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12).0,
            uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12).1,
            (0, 0, 0, 32, 32, 32), true, 0, TRAP,
        ),
        (
            "sphere_1536tri_32cube_A",
            uv_sphere(16.0, 16.0, 16.0, 15.0, 32, 24).0,
            uv_sphere(16.0, 16.0, 16.0, 15.0, 32, 24).1,
            (0, 0, 0, 32, 32, 32), true, 0, ALL,
        ),
        (
            "sphere_6144tri_64cube_A",
            uv_sphere(32.0, 32.0, 32.0, 30.0, 64, 48).0,
            uv_sphere(32.0, 32.0, 32.0, 30.0, 64, 48).1,
            (0, 0, 0, 64, 64, 64), true, 0, ALL,
        ),
        (
            "sphere_6144tri_64cube_A_trap",
            uv_sphere(32.0, 32.0, 32.0, 30.0, 64, 48).0,
            uv_sphere(32.0, 32.0, 32.0, 30.0, 64, 48).1,
            (0, 0, 0, 64, 64, 64), true, 0, TRAP,
        ),
        (
            "sphere_384tri_32cube_D(默认)",
            uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12).0,
            uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12).1,
            (0, 0, 0, 32, 32, 32), true, 2, ALL,
        ),
        (
            "sphere_1536tri_32cube_D(默认)",
            uv_sphere(16.0, 16.0, 16.0, 15.0, 32, 24).0,
            uv_sphere(16.0, 16.0, 16.0, 15.0, 32, 24).1,
            (0, 0, 0, 32, 32, 32), true, 2, ALL,
        ),
        (
            "sphere_6144tri_64cube_D(默认)",
            uv_sphere(32.0, 32.0, 32.0, 30.0, 64, 48).0,
            uv_sphere(32.0, 32.0, 32.0, 30.0, 64, 48).1,
            (0, 0, 0, 64, 64, 64), true, 2, ALL,
        ),
        (
            "sphere_6144tri_64cube_C",
            uv_sphere(32.0, 32.0, 32.0, 30.0, 64, 48).0,
            uv_sphere(32.0, 32.0, 32.0, 30.0, 64, 48).1,
            (0, 0, 0, 64, 64, 64), true, 3, ALL,
        ),
    ];

    for (name, verts, faces, bounds, solid, r64_mode, mask) in cases {
        // 为当前网格创建 GPU 会话（真实 FFM 路径：每个 voxelize 调用各自建会话）
        let scene = GpuSceneData::build(&verts, &faces);
        let case_session = if session.is_some() { Session::new(&scene, 1).ok() } else { None };
        let _ = run(&verts, &faces, bounds, solid, r64_mode, mask, None);
        if let Some(s) = case_session.as_ref() {
            let _ = run(&verts, &faces, bounds, solid, r64_mode, mask, Some(s as &dyn GpuDeepSampler));
        }
        let mut cpu_t = Vec::new();
        let mut gpu_t = Vec::new();
        for _ in 0..3 {
            let (cpu_out, ms) = run(&verts, &faces, bounds, solid, r64_mode, mask, None);
            cpu_t.push(ms);
            if let Some(s) = case_session.as_ref() {
                let (gpu_out, ms) = run(&verts, &faces, bounds, solid, r64_mode, mask, Some(s as &dyn GpuDeepSampler));
                gpu_t.push(ms);
                // 每次调用重建会话的开销（FFM 当前实现方式）
                let t = Instant::now();
                let scene = GpuSceneData::build(&verts, &faces);
                let s2 = Session::new(&scene, 1).ok();
                let _build_ms = t.elapsed().as_secs_f64() * 1000.0;
                let _ = s2;
                drop(s2);
                // 逐位校验（header[0..4] 为线程/耗时，不比）
                assert_eq!(cpu_out[4..], gpu_out[4..], "{name}: GPU 与 CPU 输出不一致");
            }
        }
        let cpu = median(&mut cpu_t);
        if gpu_t.is_empty() {
            println!("{name:<30} CPU {cpu:>8.1} ms (GPU 不可用)");
        } else {
            let gpu = median(&mut gpu_t);
            println!(
                "{name:<30} CPU {cpu:>8.1} ms | GPU {gpu:>8.1} ms ({:.2}x)",
                cpu / gpu
            );
        }
    }
}
