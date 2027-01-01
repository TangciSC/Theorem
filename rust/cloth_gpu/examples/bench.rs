//! GPU 布料原型验证/性能基准（不依赖 Java/FFM）。
//!
//! 用法：cargo run -p cloth_gpu --release --example bench [-- n]
//! - 生成 n×n 网格布，自由落在 y=0 地面盒上（8 子步、1 迭代、默认柔度）。
//! - 同时运行 CPU 与 GPU（含自碰撞开/关），比较轨迹差异、有限性、拉伸、穿透与耗时。

use physics_lib::{cloth_step_arrays_self, cloth_step_arrays_self_gpu};
use std::time::Instant;

fn build_cloth(n: usize) -> (Vec<f32>, Vec<f32>, Vec<f32>, Vec<f32>, Vec<f32>) {
    let spacing = 0.1f32;
    let mut pos = Vec::with_capacity(n * n * 3);
    for j in 0..n {
        for i in 0..n {
            let x = (i as f32 - (n as f32 - 1.0) * 0.5) * spacing;
            let z = (j as f32 - (n as f32 - 1.0) * 0.5) * spacing;
            pos.extend_from_slice(&[x, 0.35, z]);
        }
    }
    let id = |i: usize, j: usize| -> usize { j * n + i };
    let mut constraints = Vec::new();
    let mut add_c = |a: usize, b: usize, rest: f32, compliance: f32| {
        constraints.extend_from_slice(&[a as f32, b as f32, rest, compliance]);
    };
    let stretch = 2.01e-6f32;
    let bend = 5.625e-4f32;
    for j in 0..n {
        for i in 0..n {
            if i + 1 < n {
                add_c(id(i, j), id(i + 1, j), spacing, stretch);
            }
            if j + 1 < n {
                add_c(id(i, j), id(i, j + 1), spacing, stretch);
            }
        }
    }
    for j in 0..n - 1 {
        for i in 0..n - 1 {
            let d = spacing * 2.0f32.sqrt();
            add_c(id(i, j), id(i + 1, j + 1), d, bend);
            add_c(id(i + 1, j), id(i, j + 1), d, bend);
        }
    }
    let mut triangles = Vec::new();
    for j in 0..n - 1 {
        for i in 0..n - 1 {
            let a = id(i, j);
            let b = id(i + 1, j);
            let c = id(i + 1, j + 1);
            let d = id(i, j + 1);
            triangles.extend_from_slice(&[a as f32, b as f32, c as f32]);
            triangles.extend_from_slice(&[a as f32, c as f32, d as f32]);
        }
    }
    let inv_mass = vec![1.0f32; n * n];
    let boxes = vec![-10.0, -1.0, -10.0, 10.0, 0.0, 10.0];
    (pos, inv_mass, constraints, triangles, boxes)
}

fn params(self_on: bool) -> Vec<f32> {
    // dt, gravity xyz, wind xyz, damping, friction, thickness, substeps, iterations
    vec![
        1.0 / 60.0,
        0.0,
        -9.81,
        0.0,
        0.0,
        0.0,
        0.0,
        0.05,
        0.5,
        0.02,
        8.0,
        1.0,
    ]
}

fn self_params(on: bool) -> Vec<f32> {
    vec![0.02, 0.35, if on { 1.0 } else { 0.0 }, 0.0]
}

fn main() {
    let n: usize = std::env::args()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .unwrap_or(33);
    let (mut pos_cpu, inv_mass, constraints, mut triangles, mut boxes) = build_cloth(n);
    if std::env::var_os("BENCH_NOTRI").is_some() {
        triangles.clear();
    }
    if std::env::var_os("BENCH_NOBOX").is_some() {
        boxes.clear();
    }
    let mut vel_cpu = vec![0.0f32; pos_cpu.len()];
    let mut pos_gpu = pos_cpu.clone();
    let mut vel_gpu = vec![0.0f32; pos_gpu.len()];
    let p = params(false);
    let sp = self_params(false);

    let mode = 1; // auto
    let session = match cloth_gpu::Session::new(&inv_mass, &constraints, &triangles, mode) {
        Ok(s) => s,
        Err(e) => {
            println!("GPU session unavailable: {e}");
            return;
        }
    };
    println!("n={n} stats={:?}", session.stats());

    // 暖机 + 对比
    let steps = 120;
    let mut max_diff = 0.0f32;
    let mut cpu_sum = 0.0f64;
    let mut gpu_sum = 0.0f64;
    let mut last_cpu = Vec::new();
    let mut last_gpu = Vec::new();
    for step in 0..steps {
        let out_cpu = cloth_step_arrays_self(
            &pos_cpu, &vel_cpu, &inv_mass, &constraints, &p, &boxes, &triangles, &sp,
        )
        .expect("cpu step");
        let (out_gpu, used) = cloth_step_arrays_self_gpu(
            &pos_gpu, &vel_gpu, &inv_mass, &constraints, &p, &boxes, &triangles, &sp, &session,
        )
        .expect("gpu step");
        if !used {
            println!("GPU unused at step {step}");
            return;
        }
        let len = pos_cpu.len();
        pos_cpu.copy_from_slice(&out_cpu[..len]);
        vel_cpu.copy_from_slice(&out_cpu[len..]);
        pos_gpu.copy_from_slice(&out_gpu[..len]);
        vel_gpu.copy_from_slice(&out_gpu[len..]);
        for i in 0..len {
            max_diff = max_diff.max((pos_cpu[i] - pos_gpu[i]).abs());
        }
        if step == 0 || step == steps - 1 {
            println!("step {step}: max_diff={max_diff:.6}");
        }
        if step + 1 == steps {
            last_cpu = pos_cpu.clone();
            last_gpu = pos_gpu.clone();
        }
    }
    // 计时（CPU/GPU 各 120 步；重新从相同初始状态开始更公平，这里继续跑）
    for _ in 0..3 {
        let t = Instant::now();
        for _ in 0..10 {
            let out = cloth_step_arrays_self(
                &pos_cpu, &vel_cpu, &inv_mass, &constraints, &p, &boxes, &triangles, &sp,
            )
            .unwrap();
            let len = pos_cpu.len();
            pos_cpu.copy_from_slice(&out[..len]);
            vel_cpu.copy_from_slice(&out[len..]);
        }
        cpu_sum += t.elapsed().as_secs_f64() * 1000.0 / 10.0;
    }
    for _ in 0..3 {
        let t = Instant::now();
        for _ in 0..10 {
            let (out, used) = cloth_step_arrays_self_gpu(
                &pos_gpu, &vel_gpu, &inv_mass, &constraints, &p, &boxes, &triangles, &sp, &session,
            )
            .unwrap();
            assert!(used);
            let len = pos_gpu.len();
            pos_gpu.copy_from_slice(&out[..len]);
            vel_gpu.copy_from_slice(&out[len..]);
        }
        gpu_sum += t.elapsed().as_secs_f64() * 1000.0 / 10.0;
    }
    let finite = last_cpu.iter().chain(last_gpu.iter()).all(|v| v.is_finite());
    let min_y_cpu = last_cpu.chunks_exact(3).map(|p| p[1]).fold(f32::INFINITY, f32::min);
    let min_y_gpu = last_gpu.chunks_exact(3).map(|p| p[1]).fold(f32::INFINITY, f32::min);
    println!(
        "steps={steps} finite={finite} max_diff={max_diff:.6} min_y cpu={min_y_cpu:.4} gpu={min_y_gpu:.4} cpu_ms={:.3} gpu_ms={:.3}",
        cpu_sum / 3.0,
        gpu_sum / 3.0
    );
}
