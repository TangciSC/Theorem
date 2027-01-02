//! 流体 GPU 核心无头基准/正确性探针。
//!
//! 用法（在 Theorem/rust 目录）：
//!   cargo run -p fluid_gpu --release --example bench -- [--mode dam|drop|wave]
//!        [--grid 64x48x48] [--steps 60] [--warmup 10] [--substeps 2] [--iters 40]
//!        [--capacity 262144] [--det] [--gpu 1]

use fluid_gpu::{seed_box, FluidConfig, Session};
use std::time::Instant;

struct Args {
    mode: String,
    nx: u32,
    ny: u32,
    nz: u32,
    steps: usize,
    warmup: usize,
    substeps: u32,
    iters: u32,
    capacity: u32,
    det: bool,
    gpu: i32,
    cell: f32,
    max_speed: f32,
}

fn parse() -> Args {
    let mut a = Args {
        mode: "dam".into(),
        nx: 64,
        ny: 48,
        nz: 48,
        steps: 60,
        warmup: 10,
        substeps: 2,
        iters: 40,
        capacity: 262_144,
        det: false,
        gpu: 1,
        cell: 0.25,
        max_speed: 20.0,
    };
    let argv: Vec<String> = std::env::args().collect();
    let mut i = 1;
    while i < argv.len() {
        let k = argv[i].as_str();
        let mut next = || -> String {
            i += 1;
            argv.get(i).cloned().unwrap_or_default()
        };
        match k {
            "--mode" => a.mode = next(),
            "--grid" => {
                let s = next();
                let p: Vec<u32> = s.split('x').filter_map(|x| x.parse().ok()).collect();
                if p.len() == 3 {
                    a.nx = p[0];
                    a.ny = p[1];
                    a.nz = p[2];
                }
            }
            "--steps" => a.steps = next().parse().unwrap_or(a.steps),
            "--warmup" => a.warmup = next().parse().unwrap_or(a.warmup),
            "--substeps" => a.substeps = next().parse().unwrap_or(a.substeps),
            "--iters" => a.iters = next().parse().unwrap_or(a.iters),
            "--capacity" => a.capacity = next().parse().unwrap_or(a.capacity),
            "--max-speed" => a.max_speed = next().parse().unwrap_or(a.max_speed),
            "--gpu" => a.gpu = next().parse().unwrap_or(a.gpu),
            "--cell" => a.cell = next().parse().unwrap_or(a.cell),
            "--det" => a.det = true,
            _ => {
                eprintln!("unknown arg {k}");
                std::process::exit(2);
            }
        }
        i += 1;
    }
    a
}

fn build_scene(a: &Args) -> (FluidConfig, Vec<f32>, Vec<f32>) {
    let h = a.cell;
    let mut cfg = FluidConfig::default();
    cfg.nx = a.nx;
    cfg.ny = a.ny;
    cfg.nz = a.nz;
    cfg.capacity = a.capacity;
    cfg.cell_size = h;
    cfg.max_speed = a.max_speed;
    cfg.substeps = a.substeps;
    cfg.pressure_iterations = a.iters;
    cfg.flip_ratio = 0.97;
    let ext = cfg.extents();
    let margin = h * 1.5;
    let mut boxes: Vec<f32> = Vec::new();
    let positions;
    match a.mode.as_str() {
        "ingame" => {
            // 复刻 Minecraft FluidScene.POOL（v21）：16×12×12m、cell 0.2、低矮石池 +
            // 2.4m 落水块；用于与 Java/实机默认场景对齐的基准。
            cfg.gravity = [0.0, -9.81, 0.0];
            let floor_bottom = h;
            let floor_top = (floor_bottom + h.max(0.2)).max(0.55);
            let wall_top = (floor_top + 1.0).max(1.55);
            let water_top = (wall_top - 0.15).min(floor_top + 0.85);
            let water_bottom = floor_top + 0.05;
            let sx = ext[0] / 16.0;
            let sz = ext[2] / 12.0;
            boxes.extend_from_slice(&[1.5 * sx, floor_bottom, 1.5 * sz, 14.5 * sx, floor_top, 10.5 * sz]);
            boxes.extend_from_slice(&[1.0 * sx, floor_bottom, 1.0 * sz, 1.5 * sx, wall_top, 11.0 * sz]);
            boxes.extend_from_slice(&[14.5 * sx, floor_bottom, 1.0 * sz, 15.0 * sx, wall_top, 11.0 * sz]);
            boxes.extend_from_slice(&[1.0 * sx, floor_bottom, 1.0 * sz, 15.0 * sx, wall_top, 1.5 * sz]);
            boxes.extend_from_slice(&[1.0 * sx, floor_bottom, 10.5 * sz, 15.0 * sx, wall_top, 11.0 * sz]);
            let mut p = Vec::new();
            if water_top > water_bottom + 0.1 {
                p.extend(seed_box(
                    [1.6 * sx, water_bottom, 1.6 * sz],
                    [14.4 * sx, water_top, 10.4 * sz],
                    h,
                    0.08,
                    0x9001,
                ));
            }
            let drop_limit = ext[1] - h * 1.5 - 0.1;
            let drop_block = 2.4f32;
            let mut drop_bottom = (wall_top + 0.8).max(3.2);
            let mut drop_top = drop_bottom + drop_block;
            if drop_top > drop_limit {
                drop_top = drop_limit;
                drop_bottom = drop_top - drop_block;
            }
            if drop_bottom > wall_top + 0.3 && drop_top > wall_top + 0.8 && drop_top <= drop_limit + 1.0e-4 {
                p.extend(seed_box(
                    [6.8 * sx, drop_bottom, 4.8 * sz],
                    [9.2 * sx, drop_top, 7.2 * sz],
                    h,
                    0.10,
                    0x9002,
                ));
            }
            positions = p;
        }
        "pool" => {
            cfg.gravity = [0.0, -9.81, 0.0];
            // 石砌水池（池底 + 四壁，内部 13×9 格、水深约 1.8 格）+ 从上方落入的 2.2 格水块。
            let hh = h;
            boxes.extend_from_slice(&[1.5, hh, 1.5, 14.5, hh + 0.25, 10.5]);
            boxes.extend_from_slice(&[1.0, hh, 1.0, 1.5, 2.5, 11.0]);
            boxes.extend_from_slice(&[14.5, hh, 1.0, 15.0, 2.5, 11.0]);
            boxes.extend_from_slice(&[1.0, hh, 1.0, 15.0, 2.5, 1.5]);
            boxes.extend_from_slice(&[1.0, hh, 10.5, 15.0, 2.5, 11.0]);
            let mut p = seed_box([1.6, hh + 0.3, 1.6], [14.4, 2.3, 10.4], h, 0.08, 0x9001);
            p.extend(seed_box([6.9, 6.0, 4.9], [9.1, 8.2, 7.1], h, 0.10, 0x9002));
            positions = p;
        }
        "drop" => {
            cfg.gravity = [0.0, -9.81, 0.0];
            // 中心水块从高处落下，落到下方台座上
            let (x0, x1) = (ext[0] * 0.30, ext[0] * 0.70);
            let (y0, y1) = (ext[1] * 0.42, ext[1] * 0.86);
            let (z0, z1) = (ext[2] * 0.30, ext[2] * 0.70);
            positions = seed_box([x0, y0, z0], [x1, y1, z1], h, 0.10, 0xD20F);
            // 台座：中心 20% 面积、高 1.5 格
            let ped = 1.5;
            boxes.extend_from_slice(&[
                ext[0] * 0.40,
                h,
                ext[2] * 0.40,
                ext[0] * 0.60,
                h + ped,
                ext[2] * 0.60,
            ]);
        }
        "wave" => {
            cfg.gravity = [0.0, -9.81, 0.0];
            cfg.flip_ratio = 0.98;
            // 下半槽水体（约占域 45%），用于波传播/静置稳定性
            let (x0, x1) = (margin, ext[0] - margin);
            let (y0, y1) = (margin, ext[1] * 0.48);
            let (z0, z1) = (margin, ext[2] - margin);
            positions = seed_box([x0, y0, z0], [x1, y1, z1], h, 0.10, 0x7A1E);
        }
        _ => {
            cfg.gravity = [0.0, -9.81, 0.0];
            // dam break：左侧高水柱，右侧空
            let (x0, x1) = (margin, ext[0] * 0.42);
            let (y0, y1) = (margin, ext[1] * 0.82);
            let (z0, z1) = (margin, ext[2] - margin);
            positions = seed_box([x0, y0, z0], [x1, y1, z1], h, 0.10, 0xDA3B);
        }
    }
    (cfg, positions, boxes)
}

fn percentile(sorted: &[f64], p: f64) -> f64 {
    if sorted.is_empty() {
        return 0.0;
    }
    let idx = ((sorted.len() - 1) as f64 * p).round() as usize;
    sorted[idx.min(sorted.len() - 1)]
}

fn run_once(a: &Args) -> Result<(Session, fluid_gpu::FluidFrame, Vec<f64>), String> {
    let (cfg, positions, boxes) = build_scene(a);
    let mut s = Session::new(cfg, &positions, &boxes, a.gpu)?;
    for _ in 0..a.warmup {
        s.step(1.0 / 60.0)?;
        let _ = s.read_frame()?;
    }
    let mut times = Vec::with_capacity(a.steps);
    let mut last = None;
    for _ in 0..a.steps {
        let t0 = Instant::now();
        s.step(1.0 / 60.0)?;
        let f = s.read_frame()?;
        times.push(t0.elapsed().as_secs_f64() * 1000.0);
        last = Some(f);
    }
    Ok((s, last.unwrap(), times))
}

fn main() {
    let a = parse();
    let (cfg, positions, _boxes) = build_scene(&a);
    let active = positions.len() / 3;
    println!(
        "fluid bench mode={} grid={}x{}x{} cell={} capacity={} particles={} substeps={} iters={} flip={} det={}",
        a.mode, cfg.nx, cfg.ny, cfg.nz, cfg.cell_size, cfg.capacity, active, cfg.substeps, cfg.pressure_iterations, cfg.flip_ratio, a.det
    );
    let t0 = Instant::now();
    let (s, frame, mut times) = match run_once(&a) {
        Ok(v) => v,
        Err(e) => {
            eprintln!("FAIL: {e}");
            std::process::exit(1);
        }
    };
    let st = s.stats();
    let ext = cfg.extents();
    let vel_max = frame
        .velocities
        .chunks_exact(3)
        .map(|v| (v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).sqrt())
        .fold(0.0f32, f32::max);
    println!(
        "backend={} cells={} wall_ms={:.1} max_speed={:.3} vel_max={:.3} limit={:.1} ms/step mean={:.3} median={:.3} p95={:.3} min={:.3} max={:.3}",
        st.backend,
        st.cells,
        t0.elapsed().as_secs_f64() * 1000.0,
        frame.max_speed,
        vel_max,
        cfg.max_speed,
        times.iter().sum::<f64>() / times.len() as f64,
        percentile(&{
            let mut t = times.clone();
            t.sort_by(|x, y| x.partial_cmp(y).unwrap());
            t
        }, 0.5),
        percentile(&{
            let mut t = times.clone();
            t.sort_by(|x, y| x.partial_cmp(y).unwrap());
            t
        }, 0.95),
        times.iter().cloned().fold(f64::INFINITY, f64::min),
        times.iter().cloned().fold(f64::NEG_INFINITY, f64::max),
    );
    times.sort_by(|x, y| x.partial_cmp(y).unwrap());
    // 正确性/不变量
    let mut finite = true;
    let h = cfg.cell_size;
    let margin = h * cfg.wall_margin_h;
    let mut out_of_bounds = 0usize;
    let mut in_solid = 0usize;
    let mut max_pen = 0.0f32;
    for i in 0..frame.count {
        let x = frame.positions[i * 3];
        let y = frame.positions[i * 3 + 1];
        let z = frame.positions[i * 3 + 2];
        if !(x.is_finite() && y.is_finite() && z.is_finite()) {
            finite = false;
            continue;
        }
        let tol = 2.0e-4;
        let lo = [h + margin - tol, h + margin - tol, h + margin - tol];
        let hi = [
            ext[0] - h - margin + tol,
            ext[1] - h - margin + tol,
            ext[2] - h - margin + tol,
        ];
        let pen = (lo[0] - x).max(x - hi[0]).max(lo[1] - y).max(y - hi[1]).max(lo[2] - z).max(z - hi[2]);
        if pen > 1e-3 {
            out_of_bounds += 1;
        }
        max_pen = max_pen.max(pen.max(0.0));
        if s.is_solid_at([x, y, z]) {
            in_solid += 1;
        }
    }
    println!(
        "invariants finite={} count={} out_of_bounds={} in_solid={} max_penetration={:.4}",
        finite, frame.count, out_of_bounds, in_solid, max_pen
    );
    let mut ok = finite
        && frame.count == active
        && out_of_bounds == 0
        && in_solid == 0
        && vel_max <= cfg.max_speed * 1.001
        && frame.max_speed <= cfg.max_speed * 1.001;
    if a.det {
        match run_once(&a) {
            Ok((_, f2, _)) => {
                let same = f2.count == frame.count
                    && f2.positions.iter().zip(&frame.positions).all(|(x, y)| x.to_bits() == y.to_bits())
                    && f2.velocities.iter().zip(&frame.velocities).all(|(x, y)| x.to_bits() == y.to_bits());
                println!("determinism bitwise={same}");
                ok = ok && same;
            }
            Err(e) => {
                println!("determinism FAIL: {e}");
                ok = false;
            }
        }
    }
    println!("fluid bench: {}", if ok { "PASS" } else { "FAIL" });
    if !ok {
        std::process::exit(1);
    }
}
