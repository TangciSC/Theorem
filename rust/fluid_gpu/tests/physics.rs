//! GPU 流体力学的无头正确性测试（真实 wgpu 设备）。
//!
//! 覆盖：自由落体加速度、封闭域/固体盒无穿透、粒子数守恒、有限性、泡沫范围、
//! 逐位确定性、推球交互与静置稳定性。需要可用的 Vulkan/DX12/GL 后端。

use fluid_gpu::{seed_box, FluidConfig, Session};

fn small_config(nx: u32, ny: u32, nz: u32, cell: f32, capacity: u32) -> FluidConfig {
    FluidConfig {
        nx,
        ny,
        nz,
        cell_size: cell,
        capacity,
        gravity: [0.0, -9.81, 0.0],
        substeps: 2,
        pressure_iterations: 40,
        ..FluidConfig::default()
    }
}

fn bits_eq(a: &[f32], b: &[f32]) -> bool {
    a.len() == b.len()
        && a.iter()
            .zip(b.iter())
            .all(|(x, y)| x.to_bits() == y.to_bits())
}

fn check_frame_inside(cfg: &FluidConfig, boxes: &[f32], frame: &fluid_gpu::FluidFrame) {
    let h = cfg.cell_size;
    let margin = h * cfg.wall_margin_h;
    let ext = cfg.extents();
    let tol = 2.0e-4;
    assert_eq!(frame.positions.len(), frame.count * 3);
    assert_eq!(frame.velocities.len(), frame.count * 3);
    assert_eq!(frame.foam.len(), frame.count);
    for i in 0..frame.count {
        let p = [frame.positions[i * 3], frame.positions[i * 3 + 1], frame.positions[i * 3 + 2]];
        assert!(p.iter().all(|v| v.is_finite()), "particle {i} non-finite position");
        assert!(frame.velocities[i * 3..i * 3 + 3].iter().all(|v| v.is_finite()));
        assert!(frame.foam[i].is_finite() && (0.0..=1.0).contains(&frame.foam[i]));
        for a in 0..3 {
            assert!(
                p[a] >= h + margin - tol,
                "particle {i} below inner wall on axis {a}: {} < {}",
                p[a],
                h + margin - tol
            );
            assert!(
                p[a] <= ext[a] - h - margin + tol,
                "particle {i} above inner wall on axis {a}: {} > {}",
                p[a],
                ext[a] - h - margin + tol
            );
        }
        // 不在任何固体盒内部（留 1e-3 数值容差；粒子可能贴着盒面）。
        for b in boxes.chunks_exact(6) {
            let inside = p[0] > b[0] + 1.0e-3
                && p[0] < b[3] - 1.0e-3
                && p[1] > b[1] + 1.0e-3
                && p[1] < b[4] - 1.0e-3
                && p[2] > b[2] + 1.0e-3
                && p[2] < b[5] - 1.0e-3;
            assert!(!inside, "particle {i} inside solid box {b:?}: {p:?}");
        }
    }
}

/// 自由落体：一帧 1/60s 后速度应约为 g*dt（重力每子步施加，总量与子步数无关）。
#[test]
fn free_fall_accelerates_at_gravity() {
    let mut cfg = small_config(16, 32, 16, 0.5, 4096);
    cfg.gravity = [0.0, -10.0, 0.0];
    cfg.pressure_iterations = 4;
    cfg.substeps = 2;
    // 单粒子没有内部压力/密度修正，应严格按 g*dt 下落。
    let pos = vec![4.0, 14.0, 4.0];
    let mut s = Session::new(cfg.clone(), &pos, &[], 1).expect("GPU session");
    let dt = 1.0 / 60.0;
    s.step(dt).unwrap();
    let f = s.read_frame().unwrap();
    assert!(f.max_speed.is_finite());
    let expect = 10.0 * dt;
    assert!(
        (f.max_speed - expect).abs() < expect * 0.35,
        "free-fall max speed {} not near g*dt {}",
        f.max_speed,
        expect
    );
    // 平均竖直速度应向下。
    assert!(f.velocities[1] < -0.08, "free-fall vy should be negative, got {}", f.velocities[1]);
}

/// 石池场景：60 步后粒子数不变、全部有限且在域内、不进入 5 个固体盒、泡沫在 [0,1]。
#[test]
fn pool_preserves_particles_and_avoids_solids() {
    let h = 0.25f32;
    let mut cfg = small_config(64, 48, 48, h, 131_072);
    cfg.foam_threshold = 3.5;
    cfg.foam_gain = 0.10;
    cfg.foam_decay = 0.90;
    let boxes: Vec<f32> = vec![
        1.5, h, 1.5, 14.5, h + 0.25, 10.5, // 池底
        1.0, h, 1.0, 1.5, 2.5, 11.0, // 左壁
        14.5, h, 1.0, 15.0, 2.5, 11.0, // 右壁
        1.0, h, 1.0, 15.0, 2.5, 1.5, // 前壁
        1.0, h, 10.5, 15.0, 2.5, 11.0, // 后壁
    ];
    let mut pos = seed_box([1.6, h + 0.3, 1.6], [14.4, 2.3, 10.4], h, 0.08, 0x9001);
    let drop = seed_box([6.9, 6.0, 4.9], [9.1, 8.2, 7.1], h, 0.10, 0x9002);
    let n = pos.len() / 3 + drop.len() / 3;
    pos.extend(drop);
    assert_eq!(n, 13_007, "reference pool particle count");
    let mut s = Session::new(cfg.clone(), &pos, &boxes, 1).expect("GPU session");
    let mut peak_speed = 0.0f32;
    let mut foam_seen = 0usize;
    for _ in 0..120 {
        s.step(1.0 / 60.0).unwrap();
        let f = s.read_frame().unwrap();
        assert_eq!(f.count, n, "particle count must stay constant");
        peak_speed = peak_speed.max(f.max_speed);
        foam_seen += f.foam.iter().filter(|&&v| v > 0.01).count();
    }
    let f = s.read_frame().unwrap();
    assert_eq!(f.count, n);
    assert!(peak_speed > 0.5 && peak_speed < 40.0, "peak speed {peak_speed} out of sane range");
    assert!(foam_seen > 0, "splash should create foam during 120 steps");
    check_frame_inside(&cfg, &boxes, &f);
    assert!(f.foam.iter().any(|&v| v >= 0.0));
}

/// 同一输入的两个独立 GPU 会话在 40 步后逐位一致（定点原子 P2G + 单提交）。
#[test]
fn simulation_is_bitwise_deterministic() {
    let h = 0.25f32;
    let cfg = small_config(48, 40, 40, h, 65_536);
    let boxes = [2.0, h, 2.0, 10.0, 3.0, 8.0];
    let pos = seed_box([2.2, 5.0, 2.2], [6.0, 8.0, 6.0], h, 0.1, 0x1234);
    let mut a = Session::new(cfg.clone(), &pos, &boxes, 1).expect("GPU session a");
    let mut b = Session::new(cfg.clone(), &pos, &boxes, 1).expect("GPU session b");
    for step in 0..40 {
        a.step(1.0 / 60.0).unwrap();
        b.step(1.0 / 60.0).unwrap();
        let fa = a.read_frame().unwrap();
        let fb = b.read_frame().unwrap();
        assert!(
            bits_eq(&fa.positions, &fb.positions)
                && bits_eq(&fa.velocities, &fb.velocities)
                && bits_eq(&fa.foam, &fb.foam),
            "sessions diverged at step {step}"
        );
    }
    let f = a.read_frame().unwrap();
    check_frame_inside(&cfg, &boxes, &f);
}

/// 推球交互应扰动流场并提高最大速度，而对照组保持静止/沉降。
#[test]
fn push_sphere_perturbs_flow() {
    let h = 0.25f32;
    let cfg = small_config(48, 40, 40, h, 65_536);
    let pos = seed_box([4.0, 2.0, 4.0], [8.0, 4.0, 6.0], h, 0.1, 0x2222);
    let mut base = Session::new(cfg.clone(), &pos, &[], 1).expect("GPU session base");
    let mut pushed = Session::new(cfg.clone(), &pos, &[], 1).expect("GPU session pushed");
    for i in 0..8 {
        base.step(1.0 / 60.0).unwrap();
        pushed.step(1.0 / 60.0).unwrap();
        if i >= 2 {
            pushed.set_push_sphere([6.0, 3.0, 5.0], 2.0, [8.0, 0.0, 0.0], 1.0);
        }
    }
    let fb = base.read_frame().unwrap();
    let fp = pushed.read_frame().unwrap();
    assert!(fp.max_speed > fb.max_speed * 1.2, "push should raise max speed: base={} push={}", fb.max_speed, fp.max_speed);
    assert!(!bits_eq(&fb.positions, &fp.positions), "push should perturb positions");
    check_frame_inside(&cfg, &[], &fp);
}

/// 长时间静置（300 步）不爆炸/不出现 NaN，且最终速度衰减到低值（数值稳定）。
#[test]
fn long_run_stays_stable_and_settles() {
    let h = 0.25f32;
    let mut cfg = small_config(40, 32, 32, h, 32_768);
    cfg.flip_ratio = 0.95;
    let pos = seed_box([2.0, 0.6, 2.0], [8.0, 2.2, 6.0], h, 0.08, 0x3333);
    let mut s = Session::new(cfg.clone(), &pos, &[], 1).expect("GPU session");
    let mut last_speed = 0.0;
    for step in 0..300 {
        s.step(1.0 / 60.0).unwrap();
        let f = s.read_frame().unwrap();
        assert!(f.max_speed.is_finite(), "non-finite max speed at step {step}");
        last_speed = f.max_speed;
        if step % 50 == 49 {
            check_frame_inside(&cfg, &[], &f);
        }
    }
    let f = s.read_frame().unwrap();
    check_frame_inside(&cfg, &[], &f);
    assert!(last_speed < 3.0, "settled fluid should be slow, max speed={last_speed}");
}

/// 紧凑渲染回读 + 次级水花：位置数/有限性/泡沫范围/水花上限与冲击阶段确实喷射飞沫。
#[test]
fn render_readback_and_spray_are_valid() {
    let h = 0.25f32;
    let mut cfg = small_config(40, 32, 32, h, 32_768);
    cfg.flip_ratio = 0.96;
    // 一个小平台 + 上方落水块：冲击平台附近应当产生泡沫与飞沫。
    let boxes = [1.0, h, 1.0, 9.0, h + 0.5, 7.0];
    let pos = seed_box([3.0, 2.2, 3.0], [6.0, 4.4, 5.0], h, 0.08, 0x51A7);
    let mut s = Session::new(cfg.clone(), &pos, &boxes, 1).expect("GPU session");
    let n = pos.len() / 3;
    let mut spray_peak = 0usize;
    let mut spray_sum = 0usize;
    for step in 0..70 {
        s.step(1.0 / 60.0).unwrap();
        let rf = s.read_render_frame().unwrap();
        assert_eq!(rf.count, n);
        assert_eq!(rf.positions.len(), n * 4, "render positions must be 4n");
        assert_eq!(rf.spray.len(), rf.spray_count * 4, "spray must be 4m");
        assert!(rf.spray_count <= fluid_gpu::SPRAY_OUT_CAPACITY);
        assert!(rf.max_speed.is_finite());
        for i in 0..n {
            let p = &rf.positions[i * 4..i * 4 + 4];
            assert!(p.iter().all(|v| v.is_finite()), "render particle {i} non-finite at step {step}");
            assert!((0.0..=1.0).contains(&p[3]), "foam out of range: {}", p[3]);
            assert!(rf.positions[i * 4 + 2] >= 0.0);
        }
        for v in &rf.spray {
            assert!(v.is_finite(), "spray non-finite at step {step}");
        }
        for i in 0..rf.spray_count {
            let size = rf.spray[i * 4 + 3];
            assert!(size > 0.0 && size < h * 4.0, "spray size out of range: {size}");
        }
        spray_peak = spray_peak.max(rf.spray_count);
        spray_sum += rf.spray_count;
    }
    let rf = s.read_render_frame().unwrap();
    // 同一状态再用旧 read_frame 复核 xyz 一致（只允许位模式完全一致）。
    let full = s.read_frame().unwrap();
    assert_eq!(full.count, rf.count);
    for i in 0..n {
        for c in 0..3 {
            assert_eq!(
                full.positions[i * 3 + c].to_bits(),
                rf.positions[i * 4 + c].to_bits(),
                "render xyz must match full readback at particle {i} axis {c}"
            );
        }
    }
    assert!(spray_peak > 0, "impact splash should emit spray droplets");
    assert!(spray_sum > 0);
    // 紧凑渲染缓冲容量之外没有越界索引（由 read_render_frame 强制）。
    assert!(rf.spray_count <= fluid_gpu::SPRAY_OUT_CAPACITY);
}
