//! voxel_gpu 后端快速探测：构建场景并对一个格子采样，打印耗时/校验。
//! 用法：`cargo run -p voxel_gpu --release --example probe -- <mode>`（mode: 1=auto 2=vulkan 3=dx12 4=gl）

use std::time::Instant;
use voxel_lib::gpu::{GpuDeepSampler, GpuSceneData};
use voxel_gpu::Session;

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

fn main() {
    let mode: i32 = std::env::args().nth(1).and_then(|s| s.parse().ok()).unwrap_or(1);
    let t = Instant::now();
    let (verts, faces) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
    let scene = GpuSceneData::build(&verts, &faces);
    let build_ms = t.elapsed().as_secs_f64() * 1000.0;
    let t = Instant::now();
    let session = match Session::new(&scene, mode) {
        Ok(s) => s,
        Err(e) => {
            println!("mode={mode} 初始化失败: {e}");
            return;
        }
    };
    let init_ms = t.elapsed().as_secs_f64() * 1000.0;
    println!("mode={mode} backend={} scene_build={build_ms:.1}ms init={init_ms:.1}ms", session.backend_name());

    for res in [32u32, 64] {
        let samples: Vec<u32> = (0..res * res * res).collect();
        let t = Instant::now();
        let out = session.sample_sparse([15, 15, 15], res, false, &samples).expect("采样失败");
        let ms = t.elapsed().as_secs_f64() * 1000.0;
        let ones: u32 = out.inside.iter().map(|w| w.count_ones()).sum();
        println!("  res={res} sparse_full_cell={ms:.2}ms inside={ones}/{} guard_words={}", res * res * res, out.guard.len());
    }
}
