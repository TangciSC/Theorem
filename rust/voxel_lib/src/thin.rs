//! 薄区域实验（临时）：按三角形局部厚度标出「细部位」覆盖的格子。
//!
//! <p><b>本模块只解决"分区"</b>：命中的格子由调用方以
//! `TYPE_FULL + fill = FILL_THIN_DEBUG` 的哨兵形式输出，Java 侧再染成羊毛，
//! 用来肉眼验证「细部位」与「厚实体表面」能否被分开。
//! 真正的薄族版本会换成独立形状表 + 独立码段（见 `_thin-voxel/DESIGN.md`），
//! 那时本模块的厚度判定与光栅化可以直接复用。
//!
//! <h2>判据</h2>
//! 逐三角形量一次**局部厚度**：从三角形质心沿法线方向、朝实体内部打一条射线，
//! 命中对面表面的距离就是该处的材料厚度。`t < 1 格` 视为「细」（按用户定义：
//! 严格小于 1 格；正好 1 格厚的墙/板不算），再把这个薄三角形光栅化成 per-cell 标记。
//! 厚实体的表面虽然也是 EDGE 格，但厚度 ≥ 1 格，不会被标记。
//!
//! <p>浮点边界：射线的起点故意放在表面内侧 `NORMAL_EPS`，量出来的 `t` 会比真实厚度
//! 小一个 `NORMAL_EPS`。若直接写 `t < 1.0`，**正好 1 格厚**的墙会算成 0.999 → 误判为细。
//! 故判定式是 `t < threshold × (1 - THIN_TOLERANCE_RATIO)`，把这一小段偏移和浮点噪声一起吃掉。
//! 阈值本身可在游戏内配置页调（`morescript_thin_set_threshold`），默认 1.0。
//!
//! <p><b>与绕序无关</b>：先在质心两侧各偏 `NORMAL_EPS` 做一次内点判定，
//! 哪一侧在实体内就往哪一侧打射线。所以反绕序的 OBJ 也能测。
//!
//! <h2>已知边界（实验版有意不处理）</h2>
//! - **开放表面（零厚度单面片）直接判薄**：两侧都不在实体内时没有厚度可测，
//!   但按「<1 格」的定义它必然满足，故视为细。代价是纯单面片模型会整体进薄区域
//!   （视觉上可接受：它本来就该用薄方块表达）。
//! - 与其它结构距离 &lt; 阈值 的厚壁，其朝向对方的那一面可能被误判为薄。
//!   生产版应改成按「同一实体的两侧」判定。
//! - 凸包路径没有共享 BVH，调用方会为本次调用临时建一个（只在开关打开时付费）。
//!
//! <p>性能：每个三角形 2 次内点判定（各 2~3 条轴射线，早退）+ 1 条厚度射线，
//! 按面并行。厚模型上这是本实验的主要开销。

use crate::geom::{collect_axis_hits, test_inside_bvh, tri_box_overlap, Bvh, FaceData};
use crate::grid::GridIndex;
use rayon::prelude::*;
use std::sync::atomic::{AtomicU64, Ordering};

/// 运行时阈值（f64 位模式；0 = 未设置，用 [`THIN_THRESHOLD`] 默认值）。
///
/// <p>由 Java 侧配置页通过 `morescript_thin_set_threshold` 写入 —— 阈值是实验参数，
/// 用户需要在游戏里直接调，不能编译期写死。
static THRESHOLD_BITS: AtomicU64 = AtomicU64::new(0);

/// 当前阈值（方块）。默认 [`THIN_THRESHOLD`]。
pub(crate) fn threshold() -> f64 {
    let bits = THRESHOLD_BITS.load(Ordering::Relaxed);
    if bits == 0 {
        THIN_THRESHOLD
    } else {
        f64::from_bits(bits)
    }
}

/// 供 FFM / 测试设置阈值；非有限值或 ≤0 拒绝。返回 1 = 已接受，0 = 非法。
pub fn set_threshold(value: f32) -> i32 {
    let v = value as f64;
    if !v.is_finite() || v <= 0.0 {
        return 0;
    }
    THRESHOLD_BITS.store(v.to_bits(), Ordering::Relaxed);
    1
}

/// 判定「细」的厚度上限（方块）：**严格小于 1 格**（用户定义）。
///
/// <p>1/16=0.0625、2/16=0.125、4/16=0.25、15/16=0.9375 都会命中；
/// 正好 1 格厚的墙/板不命中（见 [`THIN_TOLERANCE`]）。
pub(crate) const THIN_THRESHOLD: f64 = 1.0;

/// 阈值容差（**相对比例**）：抵消射线起点的 [`NORMAL_EPS`] 偏移与浮点噪声，
/// 保证「正好等于阈值」的厚度（尤其默认的 1 格）不会被算成「小于」。
///
/// <p>用相对比例而不是绝对量，是为了让 0.0625 这种很小的阈值也可用：
/// 绝对 5e-3 会把 1/16 的判定窗口整个吃掉。
const THIN_TOLERANCE_RATIO: f64 = 5e-3;

/// 薄区域调试标记：写进输出记录的 `fill` 字段（Java 侧镜像 `FILL_THIN_DEBUG`）。
///
/// 现有语义：`-1` = interior、`-2` = 紧邻边缘的 interior、`0..=100` = 边缘格填充率。
/// `-3` 未被占用，且不参与任何既有统计。
pub(crate) const FILL_THIN_DEBUG: i32 = -3;

/// 法线方向偏移（判断哪一侧是实体内部）。远小于最小特征尺寸（1/16）。
const NORMAL_EPS: f64 = 1e-3;

/// 射线自排除阈值：起点在表面上，本面/共面邻居的 `t≈0` 命中必须丢掉。
const SELF_EPS: f64 = 1e-4;

/// 计算每个格子是否被「薄三角形」覆盖（1 = 薄区域）。
///
/// 返回长度 `nx*ny*nz` 的标记数组（x-major，与 [`GridIndex`] 一致）。
pub(crate) fn build_thin_cells(
    bvh: &Bvh,
    gi: GridIndex,
    nx: usize,
    ny: usize,
    nz: usize,
) -> Vec<u8> {
    let total = nx * ny * nz;
    let mut cells = vec![0u8; total];
    if total == 0 {
        return cells;
    }

    // 1) 逐面厚度（并行：每个面只读 BVH，结果写各自的槽位）。
    let threshold = threshold();
    let cutoff = threshold * (1.0 - THIN_TOLERANCE_RATIO);
    let faces = bvh.faces();
    let thin_flags: Vec<bool> = faces
        .par_iter()
        .map(|fd| face_thickness(bvh, fd).map_or(false, |t| t < cutoff))
        .collect();

    // 2) 薄三角形 → 格子（串行写入共享数组；薄面通常只占少数）。
    for (fd, &thin) in faces.iter().zip(thin_flags.iter()) {
        if thin {
            rasterize_face(fd, gi, nx, ny, nz, &mut cells);
        }
    }
    cells
}

/// 单个三角形的局部厚度；无法判定（退化面 / 开放面且无近邻）返回 `None`。
fn face_thickness(bvh: &Bvh, fd: &FaceData) -> Option<f64> {
    let n = normalize(cross(fd.e1, fd.e2))?;
    let c = centroid(fd);

    // 质心两侧各偏一点：哪一侧在实体内，哪一侧就是「向内」。
    let inside_pos = test_inside_bvh(
        bvh, &[], &[],
        c[0] + n[0] * NORMAL_EPS,
        c[1] + n[1] * NORMAL_EPS,
        c[2] + n[2] * NORMAL_EPS,
    );
    let (dir, origin) = if inside_pos {
        (n, [c[0] + n[0] * NORMAL_EPS, c[1] + n[1] * NORMAL_EPS, c[2] + n[2] * NORMAL_EPS])
    } else {
        let inside_neg = test_inside_bvh(
            bvh, &[], &[],
            c[0] - n[0] * NORMAL_EPS,
            c[1] - n[1] * NORMAL_EPS,
            c[2] - n[2] * NORMAL_EPS,
        );
        if inside_neg {
            (
                [-n[0], -n[1], -n[2]],
                [c[0] - n[0] * NORMAL_EPS, c[1] - n[1] * NORMAL_EPS, c[2] - n[2] * NORMAL_EPS],
            )
        } else {
            // 两侧都不在实体内 ⇒ **开放表面**（单面片 / 布料 / 树叶这类零厚度模型）。
            // 没有体积可测，但按「厚度 < 1 格」的定义它显然是细的，直接判薄。
            // 注意：闭合网格（哪怕绕序反了）至少有一侧在实体内，不会走到这里
            // —— 内点判定用的是射线奇偶，与绕序无关。
            return Some(0.0);
        }
    };

    nearest_hit(bvh, origin, dir)
}

/// 从 `origin` 沿 `dir` 的最近命中距离（过滤掉自面命中）。
fn nearest_hit(bvh: &Bvh, origin: [f64; 3], dir: [f64; 3]) -> Option<f64> {
    let mut hits: Vec<f64> = Vec::with_capacity(8);
    collect_axis_hits(bvh, &[], &[], (origin[0], origin[1], origin[2]), (dir[0], dir[1], dir[2]), &mut hits);
    let mut best = f64::MAX;
    for &t in &hits {
        if t > SELF_EPS && t < best {
            best = t;
        }
    }
    if best == f64::MAX {
        None
    } else {
        Some(best)
    }
}

/// 开放面退路：早期版本用「两侧最近的命中距离」估算，现改为直接判薄（见
/// [`face_thickness`] 的分支说明），故不再需要。

/// 把一个薄三角形覆盖到的格子标成 1。
///
/// 格子区间推导与 `solid::classify_solid` 的光栅化**逐字一致**
/// （闭盒 `[i, i+1]` 相交 ⇒ `i ∈ [ceil(min)-1, floor(max)]`），
/// 只是这里不做内缩：贴边的薄片也算命中。
fn rasterize_face(
    fd: &FaceData,
    gi: GridIndex,
    nx: usize,
    ny: usize,
    nz: usize,
    cells: &mut [u8],
) {
    let b = &fd.bounds;
    let x_lo_lim = gi.min_x;
    let x_hi_lim = gi.min_x + nx as i32 - 1;
    let y_lo_lim = gi.min_y;
    let y_hi_lim = gi.min_y + ny as i32 - 1;
    let z_lo_lim = gi.min_z;
    let z_hi_lim = gi.min_z + nz as i32 - 1;

    let x0 = ((b.min_x.ceil() as i32) - 1).max(x_lo_lim);
    let x1 = (b.max_x.floor() as i32).min(x_hi_lim);
    let y0 = ((b.min_y.ceil() as i32) - 1).max(y_lo_lim);
    let y1 = (b.max_y.floor() as i32).min(y_hi_lim);
    let z0 = ((b.min_z.ceil() as i32) - 1).max(z_lo_lim);
    let z1 = (b.max_z.floor() as i32).min(z_hi_lim);
    if x0 > x1 || y0 > y1 || z0 > z1 {
        return;
    }

    let stride_x = ny * nz;
    for ix in x0..=x1 {
        let bx = ix as f64;
        for iy in y0..=y1 {
            let by = iy as f64;
            let base = ((ix - gi.min_x) as usize) * stride_x
                + ((iy - gi.min_y) as usize) * nz;
            for iz in z0..=z1 {
                let idx = base + ((iz - gi.min_z) as usize);
                if cells[idx] != 0 {
                    continue;
                }
                if tri_box_overlap(fd, [bx, by, iz as f64], 0.0) {
                    cells[idx] = 1;
                }
            }
        }
    }
}

#[inline]
fn cross(a: [f64; 3], b: [f64; 3]) -> [f64; 3] {
    [
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0],
    ]
}

#[inline]
fn normalize(v: [f64; 3]) -> Option<[f64; 3]> {
    let len = (v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).sqrt();
    if len <= 0.0 {
        return None;
    }
    Some([v[0] / len, v[1] / len, v[2] / len])
}

#[inline]
fn centroid(fd: &FaceData) -> [f64; 3] {
    [
        fd.v0[0] + (fd.e1[0] + fd.e2[0]) / 3.0,
        fd.v0[1] + (fd.e1[1] + fd.e2[1]) / 3.0,
        fd.v0[2] + (fd.e1[2] + fd.e2[2]) / 3.0,
    ]
}
