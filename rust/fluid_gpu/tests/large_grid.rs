//! 大网格回归：用户场景 155x245x206 的节点数换算成 compute 工作组后超过
//! 常见的 65535 单维上限；验证求解器能完成推进与回读。

use fluid_gpu::{FluidConfig, Session};

#[test]
fn large_grid_steps_beyond_single_axis_dispatch_limit() {
    let nx = 155;
    let ny = 245;
    let nz = 206;
    let nodes = (nx as u64 + 1) * (ny as u64 + 1) * (nz as u64 + 1);
    assert_eq!(nodes, 7_943_832);
    assert!(
        nodes.div_ceil(64) > 65_535,
        "this regression requires more than 65535 workgroups on one axis"
    );

    // 单粒子最小化复现；网格尺寸与该用户失败场景一致。
    let cfg = FluidConfig {
        nx,
        ny,
        nz,
        capacity: 1,
        cell_size: 0.1,
        gravity: [0.0, -9.81, 0.0],
        substeps: 1,
        pressure_iterations: 1,
        ..FluidConfig::default()
    };
    let pos = [7.75f32, 12.25, 10.3];
    let mut session = Session::new(cfg, &pos, &[], 1).expect("create large-grid session");
    let result = session.step(1.0 / 60.0).and_then(|_| session.read_frame());
    assert!(
        result.is_ok(),
        "large grid must advance without GPU validation failure: {:?}",
        result.err()
    );
}
