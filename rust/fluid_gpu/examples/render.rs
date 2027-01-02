//! 流体高视觉离屏渲染演示：模拟 + 屏幕空间水体渲染 → 原始 RGBA8 帧文件。
//!
//! 用法（Theorem/rust 目录）：
//!   cargo run -p fluid_gpu --release --example render -- --mode drop --steps 90 \
//!        --width 1280 --height 720 --out ..\..\OnlySt\fluid-v20-bench\drop
//!
//! 输出的 `<out>-<step>.rgba` 为 width*height*4 字节的 RGBA8（sRGB，自上而下），
//! 可用脚本转换为 PNG。`--frames 60,80,100` 会在顺序模拟到这些帧时各渲染一张。

use fluid_gpu::render::{RenderConfig, Renderer};
use fluid_gpu::{seed_box, FluidConfig, Session};
use std::io::Write;

struct Args {
    mode: String,
    nx: u32,
    ny: u32,
    nz: u32,
    cell: f32,
    steps: usize,
    frames: Vec<usize>,
    width: u32,
    height: u32,
    out: String,
    yaw: f32,
    pitch: f32,
    dist: f32,
    target_y: f32,
    fov: f32,
    exposure: f32,
    refraction: f32,
    foam: f32,
    radius: f32,
    substeps: u32,
    iters: u32,
    gpu: i32,
}

impl Default for Args {
    fn default() -> Self {
        let rc = RenderConfig::default();
        Self {
            mode: "drop".into(),
            nx: 64,
            ny: 48,
            nz: 48,
            cell: 0.25,
            steps: 90,
            frames: Vec::new(),
            width: rc.width,
            height: rc.height,
            out: "fluid".into(),
            yaw: rc.yaw_deg,
            pitch: rc.pitch_deg,
            dist: rc.distance_factor,
            target_y: rc.target_y_fraction,
            fov: rc.fov_deg,
            exposure: rc.exposure,
            refraction: rc.refraction_strength,
            foam: rc.foam_threshold,
            radius: rc.sphere_radius_factor,
            substeps: 2,
            iters: 40,
            gpu: 1,
        }
    }
}

fn parse() -> Args {
    let mut a = Args::default();
    let argv: Vec<String> = std::env::args().collect();
    let mut i = 1;
    let mut next = |i: &mut usize| -> String {
        *i += 1;
        argv.get(*i).cloned().unwrap_or_default()
    };
    while i < argv.len() {
        let k = argv[i].clone();
        match k.as_str() {
            "--mode" => a.mode = next(&mut i),
            "--grid" => {
                let p: Vec<u32> = next(&mut i).split('x').filter_map(|x| x.parse().ok()).collect();
                if p.len() == 3 {
                    a.nx = p[0];
                    a.ny = p[1];
                    a.nz = p[2];
                }
            }
            "--cell" => a.cell = next(&mut i).parse().unwrap_or(a.cell),
            "--steps" => a.steps = next(&mut i).parse().unwrap_or(a.steps),
            "--frames" => {
                a.frames = next(&mut i).split(',').filter_map(|x| x.parse().ok()).collect();
            }
            "--width" => a.width = next(&mut i).parse().unwrap_or(a.width),
            "--height" => a.height = next(&mut i).parse().unwrap_or(a.height),
            "--out" => a.out = next(&mut i),
            "--yaw" => a.yaw = next(&mut i).parse().unwrap_or(a.yaw),
            "--pitch" => a.pitch = next(&mut i).parse().unwrap_or(a.pitch),
            "--dist" => a.dist = next(&mut i).parse().unwrap_or(a.dist),
            "--target-y" => a.target_y = next(&mut i).parse().unwrap_or(a.target_y),
            "--fov" => a.fov = next(&mut i).parse().unwrap_or(a.fov),
            "--exposure" => a.exposure = next(&mut i).parse().unwrap_or(a.exposure),
            "--refraction" => a.refraction = next(&mut i).parse().unwrap_or(a.refraction),
            "--foam" => a.foam = next(&mut i).parse().unwrap_or(a.foam),
            "--radius" => a.radius = next(&mut i).parse().unwrap_or(a.radius),
            "--substeps" => a.substeps = next(&mut i).parse().unwrap_or(a.substeps),
            "--iters" => a.iters = next(&mut i).parse().unwrap_or(a.iters),
            "--gpu" => a.gpu = next(&mut i).parse().unwrap_or(a.gpu),
            other => {
                eprintln!("unknown arg {other}");
                std::process::exit(2);
            }
        }
        i += 1;
    }
    a
}

fn build_scene(a: &Args) -> (FluidConfig, Vec<f32>, Vec<[f32; 6]>) {
    let h = a.cell;
    let mut cfg = FluidConfig::default();
    cfg.nx = a.nx;
    cfg.ny = a.ny;
    cfg.nz = a.nz;
    cfg.capacity = 262_144;
    cfg.cell_size = h;
    cfg.substeps = a.substeps;
    cfg.pressure_iterations = a.iters;
    cfg.flip_ratio = 0.97;
    let ext = cfg.extents();
    let margin = h * 1.5;
    let mut boxes: Vec<[f32; 6]> = Vec::new();
    let positions;
    match a.mode.as_str() {
        "pool" => {
            let hh = h;
            boxes.push([1.5, hh, 1.5, 14.5, hh + 0.25, 10.5]);
            boxes.push([1.0, hh, 1.0, 1.5, 2.5, 11.0]);
            boxes.push([14.5, hh, 1.0, 15.0, 2.5, 11.0]);
            boxes.push([1.0, hh, 1.0, 15.0, 2.5, 1.5]);
            boxes.push([1.0, hh, 10.5, 15.0, 2.5, 11.0]);
            let mut p = seed_box([1.6, hh + 0.3, 1.6], [14.4, 2.3, 10.4], h, 0.08, 0x9001);
            p.extend(seed_box([6.9, 6.0, 4.9], [9.1, 8.2, 7.1], h, 0.10, 0x9002));
            positions = p;
        }
        "drop" => {
            positions = seed_box(
                [ext[0] * 0.30, ext[1] * 0.42, ext[2] * 0.30],
                [ext[0] * 0.70, ext[1] * 0.86, ext[2] * 0.70],
                h,
                0.10,
                0xD20F,
            );
            let ped = 1.5;
            boxes.push([ext[0] * 0.40, h, ext[2] * 0.40, ext[0] * 0.60, h + ped, ext[2] * 0.60]);
        }
        "wave" => {
            cfg.flip_ratio = 0.98;
            positions = seed_box(
                [margin, margin, margin],
                [ext[0] - margin, ext[1] * 0.48, ext[2] - margin],
                h,
                0.10,
                0x7A1E,
            );
        }
        _ => {
            positions = seed_box(
                [margin, margin, margin],
                [ext[0] * 0.42, ext[1] * 0.82, ext[2] - margin],
                h,
                0.10,
                0xDA3B,
            );
        }
    }
    (cfg, positions, boxes)
}

fn main() {
    let a = parse();
    let (cfg, positions, boxes) = build_scene(&a);
    let ext = cfg.extents();
    println!(
        "fluid render mode={} grid={}x{}x{} particles={} steps={} {}x{} out={}",
        a.mode,
        cfg.nx,
        cfg.ny,
        cfg.nz,
        positions.len() / 3,
        a.steps,
        a.width,
        a.height,
        a.out
    );
    let mut session = match Session::new(cfg.clone(), &positions, &boxes.concat(), a.gpu) {
        Ok(s) => s,
        Err(e) => {
            eprintln!("session create failed: {e}");
            std::process::exit(1);
        }
    };
    let rc = RenderConfig {
        width: a.width,
        height: a.height,
        yaw_deg: a.yaw,
        pitch_deg: a.pitch,
        fov_deg: a.fov,
        distance_factor: a.dist,
        target_y_fraction: a.target_y,
        sphere_radius_factor: a.radius,
        foam_threshold: a.foam,
        refraction_strength: a.refraction,
        exposure: a.exposure,
        ..RenderConfig::default()
    };
    let mut renderer = match Renderer::new(&session, &boxes, rc) {
        Ok(r) => r,
        Err(e) => {
            eprintln!("renderer create failed: {e}");
            std::process::exit(1);
        }
    };
    let frames: Vec<usize> = if a.frames.is_empty() {
        vec![a.steps]
    } else {
        let mut f = a.frames.clone();
        f.sort_unstable();
        f
    };
    let mut rendered = 0usize;
    for step in 1..=a.steps {
        if let Err(e) = session.step(1.0 / 60.0) {
            eprintln!("step {step} failed: {e}");
            std::process::exit(1);
        }
        if frames.contains(&step) {
            let _ = session.read_frame();
            let t = step as f32 / 60.0;
            match renderer.render(&session, t) {
                Ok(rgba) => {
                    let path = format!("{}-{}.rgba", a.out, step);
                    match std::fs::File::create(&path).and_then(|mut f| f.write_all(&rgba)) {
                        Ok(_) => {
                            rendered += 1;
                            println!("rendered {path} ({} bytes, ext={:?})", rgba.len(), ext);
                        }
                        Err(e) => {
                            eprintln!("write {path} failed: {e}");
                            std::process::exit(1);
                        }
                    }
                }
                Err(e) => {
                    eprintln!("render step {step} failed: {e}");
                    std::process::exit(1);
                }
            }
        }
    }
    if rendered == 0 {
        eprintln!("no frame rendered (steps={} frames={:?})", a.steps, frames);
        std::process::exit(2);
    }
}
