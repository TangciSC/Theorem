//! Phase 6 前置条件：性能基线探针。
//!
//! 默认 `#[ignore]`，不参与常规回归（耗时且结果依机器而异）。
//! 用途：Phase 6 做「粗筛剔除空气」「JNI 零冗余拷贝」「并行粒度调优」前后对比，
//! 防止静默劣化。
//!
//! 运行（必须 release，debug 数据无参考意义）：
//! ```text
//! cargo test -p voxel_lib --locked --release --test perf_baseline -- --nocapture --ignored
//! ```
//!
//! # 噪声警告（必读）
//!
//! 实测本机（WSL2 / 32 逻辑核）**跨运行噪声极大**：同一用例 4 次测量可相差 2×
//! （pad24 曾录得 556 / 764 / 1078 / 1112 ms），个别情况下大包围盒用例甚至比
//! 小包围盒更快。原因推测：共享虚拟机负载、32 线程 rayon 池在 3.5 万格的小任务上
//! 调度开销占比过高、单次工作量仅数百毫秒。
//!
//! 因此本探针：
//! - 采集 `REPS` 次并报告 **min / median / max**，而非只报 best —— 让噪声可见；
//! - 结论只应基于 median，且**只用于识别数量级变化**（>2×），
//!   不足以支撑 ±30% 以内的优化声明；
//! - 若需可靠的绝对数值，应在空闲物理机上跑，或改用 criterion 之类的统计框架。
//!
//! 重点观察 `padding_waste` 组的 **us/cell** 列：该比值随包围盒放大而显著下降
//! （实测 16 → 2 us/cell），说明空气格远比实心格便宜，但并非免费 ——
//! `voxelize` 确实对 bbox 内每个格子都调用 `shell_count`（见 `mesh_voxel.rs`
//! 的 `(0..total).into_par_iter()`），这是 Phase 6 粗筛的结构性依据。
//! **注意**：该结构性事实来自代码，不依赖本探针的绝对耗时数值。

use std::time::Instant;
use voxel_lib::voxelize;

const EPS: f32 = 0.001;
/// 每个用例的采样次数。噪声大，需足够样本才能取出有意义的中位数。
const REPS: usize = 9;
/// 全部变体类别开启（位掩码）。
const ALL: i32 = voxel_lib::VARIANT_ALL;
/// 全部关闭 —— 边缘格只有 TYPE_FULL 一个候选，用于隔离变体匹配开销。
const NONE: i32 = 0;

/// 生成 UV 球网格（三角形，法线朝外）。
/// `seg` = 经度分段，`ring` = 纬度分段。三角形数 ≈ 2*seg*ring。
fn uv_sphere(cx: f64, cy: f64, cz: f64, r: f64, seg: usize, ring: usize) -> (Vec<f64>, Vec<i32>) {
    let mut verts: Vec<f64> = Vec::new();
    // 顶点：ring+1 圈纬度 × seg 条经度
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
            // 绕序 (a,c,b)/(a,d,c) 使法线朝外（`n = (v1-v0)×(v2-v0)`）。
            // 已在北极处解析验算：用 (a,b,c) 会得到 n_y < 0（朝内），
            // 导致 test_inside_convex_fast 判定全部点在外、凸包路径静默产出 0 方块。
            faces.extend_from_slice(&[a, c, b]);
            faces.extend_from_slice(&[a, d, c]);
        }
    }
    (verts, faces)
}

/// 轴对齐长方体（12 三角形，法线朝外 —— 绕序同 golden_voxelize.rs 并已验算）。
fn box_mesh(x0: f64, y0: f64, z0: f64, x1: f64, y1: f64, z1: f64) -> (Vec<f64>, Vec<i32>) {
    let verts = vec![
        x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1,
        x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1,
    ];
    let faces = vec![
        0, 1, 2, 0, 2, 3, // 底 -Y
        4, 6, 5, 4, 7, 6, // 顶 +Y
        0, 5, 1, 0, 4, 5, // 前 -Z
        3, 6, 7, 3, 2, 6, // 后 +Z
        0, 7, 4, 0, 3, 7, // 左 -X
        1, 6, 2, 1, 5, 6, // 右 +X
    ];
    (verts, faces)
}

fn bench(
    label: &str,
    verts: &[f64],
    faces: &[i32],
    bounds: (i32, i32, i32, i32, i32, i32),
    convex: bool,
    variants: i32,
) {
    let (min_x, min_y, min_z, max_x, max_y, max_z) = bounds;
    let nx = (max_x - min_x + 1) as i64;
    let ny = (max_y - min_y + 1) as i64;
    let nz = (max_z - min_z + 1) as i64;
    let cells = nx * ny * nz;

    // 预热一次，避免首次分配/线程池启动计入
    let warm = voxelize(
        verts, faces, min_x, min_y, min_z, max_x, max_y, max_z,
        convex, false, 0, None, variants,
        EPS, false,
    );
    assert!(warm.len() > 12, "{label}: 未产出方块，输入或绕序有问题");
    let hit = warm[8];
    let interior = warm[5];
    let edge = warm[6];
    let air = warm[7];

    let mut samples: Vec<f64> = Vec::with_capacity(REPS);
    for _ in 0..REPS {
        let t = Instant::now();
        let out = voxelize(
            verts, faces, min_x, min_y, min_z, max_x, max_y, max_z,
            convex, false, 0, None, variants,
            EPS, false,
        );
        let ms = t.elapsed().as_secs_f64() * 1000.0;
        std::hint::black_box(&out);
        samples.push(ms);
    }
    samples.sort_by(|a, b| a.partial_cmp(b).unwrap());
    let min = samples[0];
    let med = samples[samples.len() / 2];
    let max = samples[samples.len() - 1];
    let spread = if min > 0.0 { max / min } else { f64::NAN };

    let air_pct = 100.0 * air as f64 / cells as f64;
    println!(
        "{label:<28} cells={cells:>8} hit={hit:>6} int={interior:>6} edge={edge:>5} \
         air={air:>7}({air_pct:>5.1}%) | min={min:>7.1} med={med:>7.1} max={max:>7.1} ms \
         spread={spread:>4.1}x | us/cell(med)={:>6.2}",
        med * 1000.0 / cells as f64
    );
}

#[test]
#[ignore]
fn perf_baseline() {
    println!("\n===== PERF BASELINE BEGIN =====");
    println!(
        "available_parallelism = {:?}, profile = {}",
        std::thread::available_parallelism().map(|n| n.get()),
        if cfg!(debug_assertions) { "debug (数据无参考意义!)" } else { "release" }
    );

    // ---- 组 1：网格复杂度递增（紧包围盒） ----
    println!("\n-- 组1 网格复杂度（紧包围盒 32³）--");
    for (seg, ring) in [(8, 6), (16, 12), (32, 24), (64, 48)] {
        let (v, f) = uv_sphere(16.0, 16.0, 16.0, 15.0, seg, ring);
        let tris = f.len() / 3;
        bench(
            &format!("sphere_{seg}x{ring}_{tris}tri"),
            &v, &f, (0, 0, 0, 32, 32, 32), false, ALL,
        );
    }

    // ---- 组 2：包围盒填充浪费（同一网格，bbox 递增） ----
    // 网格与输出完全不变（hit/interior/edge 三项恒定），仅 bbox 体积增长。
    // 观察 us/cell(med) 随 padding 下降 —— 空气格远比实心格便宜但并非免费。
    // 注意：绝对耗时受噪声支配（见文件头噪声警告），勿据此声明具体节省毫秒数。
    println!("\n-- 组2 padding_waste（同一球体，包围盒逐步放大）--");
    let (v, f) = uv_sphere(16.0, 16.0, 16.0, 12.0, 16, 12);
    for pad in [0, 8, 16, 24] {
        bench(
            &format!("pad{pad}"),
            &v, &f,
            (0 - pad, 0 - pad, 0 - pad, 32 + pad, 32 + pad, 32 + pad),
            false, ALL,
        );
    }

    // ---- 组 3：凸包 vs BVH 路径 ----
    println!("\n-- 组3 凸包 vs BVH（同一球体）--");
    let (v, f) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
    bench("sphere_bvh", &v, &f, (0, 0, 0, 32, 32, 32), false, ALL);
    bench("sphere_convex", &v, &f, (0, 0, 0, 32, 32, 32), true, ALL);

    // ---- 组 4：大区域 ----
    println!("\n-- 组4 大区域（64³）--");
    let (v, f) = uv_sphere(32.0, 32.0, 32.0, 30.0, 32, 24);
    bench("sphere_64cube", &v, &f, (0, 0, 0, 64, 64, 64), false, ALL);

    // ---- 组 5：隔离「变体匹配」开销（决定性实验）----
    // 同一输入，仅切换 7 个变体开关。关闭后边缘格只有 TYPE_FULL 一个候选，
    // pick_variant 的多分辨率前缀和搜索被跳过。
    // 若耗时大幅下降 → 说明总耗时由边缘格变体匹配支配，而非空气扫描；
    // 这决定 Phase 6 该优化哪里。
    println!("\n-- 组5 变体匹配开销隔离（同输入，仅切变体开关）--");
    let (v, f) = uv_sphere(16.0, 16.0, 16.0, 15.0, 16, 12);
    bench("variants_ALL", &v, &f, (0, 0, 0, 32, 32, 32), false, ALL);
    bench("variants_NONE", &v, &f, (0, 0, 0, 32, 32, 32), false, NONE);
    let (v2, f2) = uv_sphere(32.0, 32.0, 32.0, 30.0, 32, 24);
    bench("64cube_ALL", &v2, &f2, (0, 0, 0, 64, 64, 64), false, ALL);
    bench("64cube_NONE", &v2, &f2, (0, 0, 0, 64, 64, 64), false, NONE);

    // ---- 组 6：分离 interior 与 edge 的单位成本（决定性实验）----
    // 固定包围盒 32³，用不同厚度的长方体拉开 edge:interior 比例。
    // 薄板几乎全是 edge 格（无深处 interior）；厚方块 interior 占绝大多数。
    // 对 (interior, edge, median) 做线性拟合即可分离两者单位成本，
    // 从而确定 Phase 6 应优化 shell_count(每 interior 格 56 次内点测试)
    // 还是 pick_variant/prefsum(每 edge 格 16³=4096 次采样)。
    println!("\n-- 组6 interior vs edge 单位成本分离 --");
    for (label, sx, sy, sz) in [
        ("slab_20x20x1",  20.0, 20.0,  1.0),
        ("slab_20x20x2",  20.0, 20.0,  2.0),
        ("slab_20x20x4",  20.0, 20.0,  4.0),
        ("box_20x20x10",  20.0, 20.0, 10.0),
        ("box_20x20x20",  20.0, 20.0, 20.0),
    ] {
        let (v, f) = box_mesh(6.0, 6.0, 6.0, 6.0 + sx, 6.0 + sy, 6.0 + sz);
        bench(label, &v, &f, (0, 0, 0, 32, 32, 32), false, ALL);
    }

    // ---- 组 7：深轮触发统计（决定「是否值得优化深轮」的依据）----
    // header[9..12] = cand16/cand32/cand64，非零即表示该分辨率轮执行过。
    // 结论：cand32/cand64 相对 cand16 极小（约 0.1%），深轮只对极少数边缘格触发，
    // 属**冷路径** —— 故 Phase 6 未对 prefsum_from_inside_deep 施加轴向扫掠。
    println!("\n-- 组7 深轮触发统计（cand16 / cand32 / cand64）--");
    for (label, seg, ring, r) in [
        ("sphere_8x6", 8usize, 6usize, 15.0f64),
        ("sphere_16x12", 16, 12, 15.0),
        ("sphere_32x24", 32, 24, 15.0),
        ("sphere_64x48", 64, 48, 15.0),
    ] {
        let (v, f) = uv_sphere(16.0, 16.0, 16.0, r, seg, ring);
        let out = voxelize(&v, &f, 0, 0, 0, 32, 32, 32, false, false, 0, None, ALL, EPS, true);
        let (c16, c32, c64) = (out[9], out[10], out[11]);
        let deep_pct = if c16 > 0 { 100.0 * (c32 + c64) as f64 / c16 as f64 } else { 0.0 };
        println!("  {label:<14} edge={:>6} cand16={:>9} cand32={:>7} cand64={:>7} \
                  深轮占比={deep_pct:>6.3}%", out[6], c16, c32, c64);
    }

    println!("\n===== PERF BASELINE END =====\n");
}
