// GPU 深轮路径 vs 纯 CPU 的逐位等价测试。
//
// 目的：GPU(f32 + 守卫回退) 必须与纯 CPU(f64) 产出**完全相同的输出**。
// 无 GPU/Vulkan 可用时自动跳过（不影响其它机器上的测试）。

use voxel_lib::gpu::GpuSceneData;
use voxel_lib::voxelize;
use voxel_gpu::Session;

const EPS: f32 = 0.001;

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

#[test]
fn gpu_deep_rounds_match_cpu_bitwise() {
    let (verts, faces) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
    let scene = match GpuSceneData::build(&verts, &faces) {
        s => s,
    };
    let session = match Session::new(&scene, 2) {
        Ok(s) => s,
        Err(e) => {
            eprintln!("[skip] GPU 不可用: {e}");
            return;
        }
    };
    eprintln!("[gpu] backend={}", voxel_lib::gpu::GpuDeepSampler::backend_name(&session));

    let variants = voxel_lib::VARIANT_ALL;
    let cases: [(bool, bool, i32, i32); 6] = [
        // (solid, convex, r64_mode, variant_mask)
        (true, false, 0, variants),          // A 完整深轮（会走 GPU r64）
        (true, false, 1, variants),          // B 跨族才升级
        (true, false, 0, 1 << 2),            // A + 仅 trapdoor（深轮触发多）
        (false, false, 0, variants),         // parity + A
        (true, true, 0, variants),           // 凸包路径（cd != None，不应走 GPU）
        (true, false, 2, variants),          // D 关闭深轮（不应走 GPU）
    ];
    for (solid, convex, r64_mode, mask) in cases {
        let bounds = (0, 0, 0, 32, 32, 32);
        let cpu = voxelize(
            &verts, &faces, bounds.0, bounds.1, bounds.2, bounds.3, bounds.4, bounds.5,
            convex, solid, r64_mode, None, mask, EPS, true,
        );
        let gpu = voxelize(
            &verts, &faces, bounds.0, bounds.1, bounds.2, bounds.3, bounds.4, bounds.5,
            convex, solid, r64_mode, Some(&session), mask, EPS, true,
        );
        assert!(cpu.len() >= 12 && gpu.len() >= 12);
        // header[0..4] 是线程/耗时，天然不同；其余必须逐位一致
        assert_eq!(cpu[4..], gpu[4..],
            "GPU 与 CPU 输出不一致: solid={solid} convex={convex} r64_mode={r64_mode} mask={mask}");
    }
}

/// 大世界坐标偏移回归：GPU 场景与采样点局部化到 `GpuSceneData.origin`，
/// 使 f32 精度不随世界偏移衰减。修复前 100k~10M 偏移下 sphere_384 每模式
/// 有 8~26 处不一致（见 OnlySt 基准 offset 套件）；修复后必须逐位一致。
/// 覆盖 X/Y/Z 单轴、三轴混合与负坐标。
#[test]
fn gpu_large_world_offsets_match_cpu_bitwise() {
    let (base_verts, faces) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
    let variants = voxel_lib::VARIANT_ALL;
    let offsets: [(f64, f64, f64); 8] = [
        (0.0, 0.0, 0.0),
        (1_000.0, 0.0, 0.0),
        (0.0, 1_000_000.0, 0.0),
        (0.0, 0.0, 10_000_000.0),
        (100_000.0, 100_000.0, 100_000.0),
        (1_000_000.0, -1_000_000.0, 1_000_000.0),
        (-10_000_000.0, 0.0, 0.0),
        (-100_000.0, -1_000_000.0, 10_000_000.0),
    ];
    for &(ox, oy, oz) in &offsets {
        let mut verts = base_verts.clone();
        for p in verts.chunks_exact_mut(3) {
            p[0] += ox;
            p[1] += oy;
            p[2] += oz;
        }
        let scene = GpuSceneData::build(&verts, &faces);
        let session = match Session::new(&scene, 2) {
            Ok(s) => s,
            Err(e) => {
                eprintln!("[skip] GPU 不可用: {e}");
                return;
            }
        };
        let (bx, by, bz) = (ox as i32, oy as i32, oz as i32);
        let bounds = (bx, by, bz, bx + 32, by + 32, bz + 32);
        // A（完整深轮）与 C（r16+r32，不跑 r64）都会触发 GPU 稀疏采样。
        for r64_mode in [0, 3] {
            let cpu = voxelize(
                &verts, &faces, bounds.0, bounds.1, bounds.2, bounds.3, bounds.4, bounds.5,
                false, true, r64_mode, None, variants, EPS, true,
            );
            let gpu = voxelize(
                &verts, &faces, bounds.0, bounds.1, bounds.2, bounds.3, bounds.4, bounds.5,
                false, true, r64_mode, Some(&session), variants, EPS, true,
            );
            assert!(cpu.len() >= 12 && gpu.len() >= 12);
            assert_eq!(
                cpu[4..], gpu[4..],
                "offset=({ox},{oy},{oz}) r64_mode={r64_mode}: GPU 与 CPU 输出不一致"
            );
        }
    }
}
