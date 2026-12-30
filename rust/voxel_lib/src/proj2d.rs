//! 轴对齐射线的二维投影均匀网格加速（`proj2d`）。
//!
//! ## 数学依据
//!
//! 对 +X 方向的 Möller–Trumbore 求交（`dir = (1,0,0)`）：
//! - `pvec = d × e2 = (0, -e2z, e2y)`
//! - `u = (tx*0 + ty*(-e2z) + tz*e2y) / det` —— 只依赖原点 y/z 分量；
//! - `v = qx / det`，`qx = ty*e1z - tz*e1y` —— 同样只依赖 y/z；
//! - `det = e1y*(-e2z) + e1z*e2y` —— 只依赖三角形 y/z 分量。
//!
//! 因此 **「+X 射线命中三角形」⇒「(origin.y, origin.z) 落在该三角形 YZ 投影内」**。
//! 反向不成立，但候选集只要**是超集**就不改变命中集合：对候选三角形调用
//! **与原来逐字相同的** `ray_triangle_t_pre`，t 的数值逐位不变；命中集合、
//! 排序、奇偶/winding 全部逐位一致。Y 轴投影到 XZ、Z 轴投影到 XY，同理。
//!
//! ## 为什么用均匀网格而不是 2D BVH
//!
//! 轴对齐射线的查询点落在一个二维格子里，网格查询是 O(1) 取 CSR 列表；
//! 实测（球 6k~55k 三角形）比 2D BVH 的遍历快 1.3~1.6x。构建成本也更低：
//! 两遍三角形扫描（计数 + 填充）+ 一次前缀和，O(三角形数 + 投影面积/格面积)。
//!
//! 关键不变量：**每个候选三角形的投影 AABB 都外扩 1e-9 相对量**，并插入到它
//! 覆盖的所有网格（含边界格），保证 MT 的浮点边界判定不会漏候选。
//!
//! 大三角形（投影 AABB 覆盖格数超过阈值）进“兜底列表”，每次查询都测一遍：
//! 避免大三角形在网格里展开成天文数字条目（如轴对齐大平面）。

use crate::geom::FaceData;

/// 网格目标分辨率：每个投影轴最多约这么多格。越小候选越少，但内存/构建越大。
const GRID_TARGET: usize = 256;
/// 投影 AABB 覆盖超过该格数的三角形进“大三角形”兜底列表（每次查询都测）。
const GRID_LARGE_CELLS: usize = 4096;

/// 单个投影轴的均匀网格（CSR 存储：offsets + entries）。
struct GridAxis {
    min0: f64,
    min1: f64,
    /// 1/格宽（预存倒数，查询时只乘一次）。
    inv0: f64,
    inv1: f64,
    dim0: u32,
    dim1: u32,
    /// CSR 偏移，长度 = 格数 + 1。
    offsets: Vec<u32>,
    entries: Vec<u32>,
    /// 覆盖格数超阈值的三角形下标，每次查询兜底测试。
    large: Vec<u32>,
}

impl GridAxis {
    fn build(leaf_faces: &[FaceData], ia: usize, ib: usize) -> Self {
        let n = leaf_faces.len();
        if n == 0 {
            return GridAxis {
                min0: 0.0,
                min1: 0.0,
                inv0: 1.0,
                inv1: 1.0,
                dim0: 1,
                dim1: 1,
                offsets: vec![0, 0],
                entries: Vec::new(),
                large: Vec::new(),
            };
        }
        // 1) 全局投影包围盒（取外扩后 AABB 的并集，保证任何候选查询点都在盒内）
        let mut boxes: Vec<[f64; 4]> = Vec::with_capacity(n);
        let mut gmin0 = f64::MAX;
        let mut gmin1 = f64::MAX;
        let mut gmax0 = f64::MIN;
        let mut gmax1 = f64::MIN;
        for fd in leaf_faces {
            let (min0, max0, min1, max1) = proj_aabb(fd, ia, ib);
            boxes.push([min0, min1, max0, max1]);
            gmin0 = gmin0.min(min0);
            gmin1 = gmin1.min(min1);
            gmax0 = gmax0.max(max0);
            gmax1 = gmax1.max(max1);
        }
        let ext0 = (gmax0 - gmin0).max(0.0);
        let ext1 = (gmax1 - gmin1).max(0.0);
        let cell = (ext0.max(ext1) / GRID_TARGET as f64).max(1e-9);
        // +1 保证边界点（恰好在最大坐标上）也有格可落；查询侧再 clamp。
        let dim0 = ((ext0 / cell).ceil() as u32).saturating_add(1).max(1);
        let dim1 = ((ext1 / cell).ceil() as u32).saturating_add(1).max(1);
        let cells = (dim0 as usize) * (dim1 as usize);
        let inv0 = 1.0 / cell;
        let inv1 = 1.0 / cell;

        // 2) 统计每格三角形数（大三角形进兜底列表，不占网格条目）
        let mut counts = vec![0u32; cells];
        let mut large: Vec<u32> = Vec::new();
        for (ti, b) in boxes.iter().enumerate() {
            let (c0, c1, r0, r1) = Self::cell_range(*b, gmin0, gmin1, inv0, inv1, dim0, dim1);
            let cnt = ((c1 - c0 + 1) as usize) * ((r1 - r0 + 1) as usize);
            if cnt > GRID_LARGE_CELLS {
                large.push(ti as u32);
                continue;
            }
            for r in r0..=r1 {
                let base = (r as usize) * (dim0 as usize);
                for c in c0..=c1 {
                    counts[base + c as usize] += 1;
                }
            }
        }
        // 3) 前缀和 → CSR 偏移
        let mut offsets = vec![0u32; cells + 1];
        for i in 0..cells {
            offsets[i + 1] = offsets[i] + counts[i];
        }
        // 4) 填充条目
        let mut entries = vec![0u32; offsets[cells] as usize];
        let mut cursor = offsets.clone();
        for (ti, b) in boxes.iter().enumerate() {
            if large.contains(&(ti as u32)) {
                continue;
            }
            let (c0, c1, r0, r1) = Self::cell_range(*b, gmin0, gmin1, inv0, inv1, dim0, dim1);
            for r in r0..=r1 {
                let base = (r as usize) * (dim0 as usize);
                for c in c0..=c1 {
                    let idx = base + c as usize;
                    entries[cursor[idx] as usize] = ti as u32;
                    cursor[idx] += 1;
                }
            }
        }
        GridAxis {
            min0: gmin0,
            min1: gmin1,
            inv0,
            inv1,
            dim0,
            dim1,
            offsets,
            entries,
            large,
        }
    }

    #[inline]
    fn cell_range(
        b: [f64; 4],
        gmin0: f64,
        gmin1: f64,
        inv0: f64,
        inv1: f64,
        dim0: u32,
        dim1: u32,
    ) -> (u32, u32, u32, u32) {
        let c0 = (((b[0] - gmin0) * inv0).floor() as i64).clamp(0, dim0 as i64 - 1) as u32;
        let c1 = (((b[2] - gmin0) * inv0).floor() as i64).clamp(0, dim0 as i64 - 1) as u32;
        let r0 = (((b[1] - gmin1) * inv1).floor() as i64).clamp(0, dim1 as i64 - 1) as u32;
        let r1 = (((b[3] - gmin1) * inv1).floor() as i64).clamp(0, dim1 as i64 - 1) as u32;
        (c0, c1, r0, r1)
    }

    /// 查询投影点 `(a0,b0)` 所在格子的候选三角形（下标 → `Bvh::leaf_faces`），
    /// 再补测大三角形兜底列表。
    #[inline]
    fn for_each<F: FnMut(u32)>(&self, a0: f64, b0: f64, mut f: F) {
        let c = (((a0 - self.min0) * self.inv0).floor() as i64)
            .clamp(0, self.dim0 as i64 - 1) as usize;
        let r = (((b0 - self.min1) * self.inv1).floor() as i64)
            .clamp(0, self.dim1 as i64 - 1) as usize;
        let idx = r * self.dim0 as usize + c;
        let start = self.offsets[idx] as usize;
        let end = self.offsets[idx + 1] as usize;
        for &t in &self.entries[start..end] {
            f(t);
        }
        for &t in &self.large {
            f(t);
        }
    }
}

/// 三个投影轴各一张网格。
///
/// 轴映射：X 射线 → 投影平面 (y,z)；Y 射线 → (x,z)；Z 射线 → (x,y)。
pub(crate) struct Proj2 {
    axes: [GridAxis; 3],
}

impl Proj2 {
    pub(crate) fn build(leaf_faces: &[FaceData]) -> Self {
        Proj2 {
            axes: [
                GridAxis::build(leaf_faces, 1, 2),
                GridAxis::build(leaf_faces, 0, 2),
                GridAxis::build(leaf_faces, 0, 1),
            ],
        }
    }

    /// 查询投影点 `(a0,b0)` 命中的候选三角形，逐个回调（下标 → `Bvh::leaf_faces`）。
    #[inline]
    pub(crate) fn for_each_candidate<F: FnMut(u32)>(
        &self,
        axis: usize,
        a0: f64,
        b0: f64,
        f: F,
    ) {
        self.axes[axis].for_each(a0, b0, f);
    }
}

/// 三角形在投影平面（`ia`、`ib` 两轴）上的外扩 AABB：返回 `(min0, max0, min1, max1)`。
///
/// 外扩 1e-9 相对量：MT 的 u/v 浮点判定可能在投影边界外 1ulp 处仍判「内」，
/// 外扩保证候选集是超集（只会多测三角形，不会漏命中 → 输出逐位不变）。
#[inline]
fn proj_aabb(fd: &FaceData, ia: usize, ib: usize) -> (f64, f64, f64, f64) {
    let p0 = fd.v0[ia];
    let q0 = fd.v0[ib];
    let p1 = fd.v0[ia] + fd.e1[ia];
    let q1 = fd.v0[ib] + fd.e1[ib];
    let p2 = fd.v0[ia] + fd.e2[ia];
    let q2 = fd.v0[ib] + fd.e2[ib];
    let min0 = p0.min(p1).min(p2);
    let max0 = p0.max(p1).max(p2);
    let min1 = q0.min(q1).min(q2);
    let max1 = q0.max(q1).max(q2);
    let pad0 = 1e-9 * (1.0 + min0.abs().max(max0.abs()));
    let pad1 = 1e-9 * (1.0 + min1.abs().max(max1.abs()));
    (min0 - pad0, max0 + pad0, min1 - pad1, max1 + pad1)
}
