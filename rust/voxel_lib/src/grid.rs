//! 体素网格的线性索引编解码。
//!
//! 布局为 **x-major**：`i = (x-min_x)*ny*nz + (y-min_y)*nz + (z-min_z)`。
//!
//! 此前该解码式在 `mesh_voxel` 内手写 2 遍、`shell` 内手写 1 遍，
//! 编码式手写 2 遍，且各自散落 `ny*nz` 这类步长表达式 ——
//! 任一处与其他处不一致都会让分类结果与 near_edge 位图静默错位。
//! 现收敛为单一实现。

/// 网格索引上下文（原点 + Y/Z 维度），避免 8 参数的自由函数。
#[derive(Clone, Copy)]
pub(crate) struct GridIndex {
    pub min_x: i32,
    pub min_y: i32,
    pub min_z: i32,
    pub ny: usize,
    pub nz: usize,
}

impl GridIndex {
    #[inline]
    pub(crate) fn new(min_x: i32, min_y: i32, min_z: i32, ny: usize, nz: usize) -> Self {
        GridIndex { min_x, min_y, min_z, ny, nz }
    }

    /// 线性索引 → 世界方块坐标。
    #[inline]
    pub(crate) fn decode(&self, i: usize) -> (i32, i32, i32) {
        (
            self.min_x + (i / (self.ny * self.nz)) as i32,
            self.min_y + ((i / self.nz) % self.ny) as i32,
            self.min_z + (i % self.nz) as i32,
        )
    }

    /// 世界方块坐标 → 线性索引。
    ///
    /// 调用方须自行保证坐标落在网格范围内（越界会得到错误索引或 panic）。
    #[inline]
    pub(crate) fn encode(&self, x: i32, y: i32, z: i32) -> usize {
        ((x - self.min_x) as usize) * self.ny * self.nz
            + ((y - self.min_y) as usize) * self.nz
            + ((z - self.min_z) as usize)
    }
}
