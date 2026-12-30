//! 网格索引与占据查询。
//!
//! 索引约定（与 `CurvatureEngine` / `patina_lib` 一致，**不可更改**）：
//! `idx = x * stride_yz + y * size_z + z`，其中 `stride_yz = size_y * size_z`。
//! 网格含 `pad` 填充，网格坐标 `bx = world_x - min_x + pad`。

/// 网格维度与原点（世界坐标）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Dims {
    pub size_x: usize,
    pub size_y: usize,
    pub size_z: usize,
    pub pad: i32,
    pub min_x: i32,
    pub min_y: i32,
    pub min_z: i32,
}

/// 无可见面（face_mask 全 0）。
pub const NO_FACE: u8 = 0;

impl Dims {
    pub fn new(
        size_x: usize,
        size_y: usize,
        size_z: usize,
        pad: i32,
        min_x: i32,
        min_y: i32,
        min_z: i32,
    ) -> Self {
        Self { size_x, size_y, size_z, pad, min_x, min_y, min_z }
    }

    #[inline]
    pub fn stride_yz(&self) -> usize {
        self.size_y * self.size_z
    }

    #[inline]
    pub fn len(&self) -> usize {
        self.size_x * self.stride_yz()
    }

    #[inline]
    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// 世界坐标 → 网格坐标（可能越界，用 [`Grid::contains`] 判定）。
    #[inline]
    pub fn to_grid(&self, x: i32, y: i32, z: i32) -> (i32, i32, i32) {
        (x - self.min_x + self.pad, y - self.min_y + self.pad, z - self.min_z + self.pad)
    }

    /// 网格坐标 → 世界坐标。
    #[inline]
    pub fn to_world(&self, bx: i32, by: i32, bz: i32) -> (i32, i32, i32) {
        (bx - self.pad + self.min_x, by - self.pad + self.min_y, bz - self.pad + self.min_z)
    }

    /// 世界坐标是否落在网格覆盖范围内（含 pad 区）。
    #[inline]
    pub fn contains_world(&self, x: i32, y: i32, z: i32) -> bool {
        let (bx, by, bz) = self.to_grid(x, y, z);
        self.contains_grid(bx, by, bz)
    }

    #[inline]
    pub fn contains_grid(&self, bx: i32, by: i32, bz: i32) -> bool {
        bx >= 0
            && by >= 0
            && bz >= 0
            && (bx as usize) < self.size_x
            && (by as usize) < self.size_y
            && (bz as usize) < self.size_z
    }
}

/// 网格视图：`solid` 为可见性/外表面语义，`fill` 为遮挡语义。
///
/// 不变量：`fill == 0` ⟹ `solid == 0`（不占据必不遮挡）。
/// 两者分离的原因见 ADR-003 §4.1：台阶与萤石在可见性上等价，遮挡能力不同。
#[derive(Clone, Copy)]
pub struct Grid<'a> {
    pub dims: Dims,
    pub solid: &'a [i8],
    pub fill: &'a [u8],
}

impl<'a> Grid<'a> {
    pub fn new(dims: Dims, solid: &'a [i8], fill: &'a [u8]) -> Self {
        debug_assert_eq!(solid.len(), dims.len(), "solid 长度与网格维度不符");
        debug_assert_eq!(fill.len(), dims.len(), "fill 长度与网格维度不符");
        Self { dims, solid, fill }
    }

    /// 仅占据场（阴影测试用 fill；可见性用 solid）。调用方须保证长度一致。
    pub fn from_solid(dims: Dims, solid: &'a [i8]) -> Self {
        Self { dims, solid, fill: &[] }
    }

    #[inline]
    pub fn index(&self, bx: i32, by: i32, bz: i32) -> Option<usize> {
        if !self.dims.contains_grid(bx, by, bz) {
            return None;
        }
        Some(bx as usize * self.dims.stride_yz() + by as usize * self.dims.size_z + bz as usize)
    }

    /// 世界坐标处的占据值；越界视为 0（网格已含 pad，正常不应越界）。
    #[inline]
    pub fn solid_at_world(&self, x: i32, y: i32, z: i32) -> i8 {
        let (bx, by, bz) = self.dims.to_grid(x, y, z);
        match self.index(bx, by, bz) {
            Some(i) => self.solid[i],
            None => 0,
        }
    }

    /// 世界坐标处的遮挡值；越界视为 0。
    #[inline]
    pub fn fill_at_world(&self, x: i32, y: i32, z: i32) -> u8 {
        if self.fill.is_empty() {
            // 无 fill 数据时退化为"占据即全遮挡"
            return if self.solid_at_world(x, y, z) != 0 { 255 } else { 0 };
        }
        let (bx, by, bz) = self.dims.to_grid(x, y, z);
        match self.index(bx, by, bz) {
            Some(i) => self.fill[i],
            None => 0,
        }
    }

    /// 网格坐标处的遮挡值；越界视为 0。
    #[inline]
    pub fn fill_at_grid(&self, bx: i32, by: i32, bz: i32) -> u8 {
        match self.index(bx, by, bz) {
            Some(i) => self.fill[i],
            None => 0,
        }
    }

    /// 暴露面掩码：仅由占据场决定（相邻格为空 ⇒ 该面暴露）。
    /// 注意：本函数不看视锥，视角优先由 [`crate::visibility`] 叠加。
    pub fn exposed_mask(&self, bx: i32, by: i32, bz: i32) -> u8 {
        if self.index(bx, by, bz).is_none() {
            return NO_FACE;
        }
        let mut m = 0u8;
        for (bit, (dx, dy, dz)) in FACE_DIRS.iter().enumerate() {
            let nx = bx + dx;
            let ny = by + dy;
            let nz = bz + dz;
            let neighbour_solid = match self.index(nx, ny, nz) {
                Some(i) => self.solid[i] != 0,
                // 越界视为空气（暴露），与 Java 侧"网格含 pad"前提一致
                None => false,
            };
            if !neighbour_solid {
                m |= 1 << bit;
            }
        }
        m
    }
}

/// 6 个轴向面的方向，位序与 ADR-003 §4.2 一致。
pub const FACE_DIRS: [(i32, i32, i32); 6] = [
    (1, 0, 0),  // bit 0  +X
    (-1, 0, 0), // bit 1  −X
    (0, 1, 0),  // bit 2  +Y
    (0, -1, 0), // bit 3  −Y
    (0, 0, 1),  // bit 4  +Z
    (0, 0, -1), // bit 5  −Z
];

/// 面法线（与 [`FACE_DIRS`] 同序）。
pub const FACE_NORMALS: [[f32; 3]; 6] = [
    [1.0, 0.0, 0.0],
    [-1.0, 0.0, 0.0],
    [0.0, 1.0, 0.0],
    [0.0, -1.0, 0.0],
    [0.0, 0.0, 1.0],
    [0.0, 0.0, -1.0],
];

#[cfg(test)]
mod tests {
    use super::*;

    fn dims() -> Dims {
        // 3x3x3，无 pad，原点 (0,0,0)
        Dims::new(3, 3, 3, 0, 0, 0, 0)
    }

    #[test]
    fn index_matches_layout() {
        let d = dims();
        // z 变化最快
        assert_eq!(d.stride_yz(), 9);
        assert_eq!(d.index_check(0, 0, 0), 0);
        assert_eq!(d.index_check(0, 0, 1), 1);
        assert_eq!(d.index_check(0, 1, 0), 3);
        assert_eq!(d.index_check(1, 0, 0), 9);
        assert_eq!(d.index_check(2, 2, 2), 26);
    }

    #[test]
    fn grid_coords_roundtrip() {
        let d = Dims::new(4, 4, 4, 2, -10, 5, 100);
        let (bx, by, bz) = d.to_grid(-10, 5, 100);
        assert_eq!((bx, by, bz), (2, 2, 2));
        assert_eq!(d.to_world(bx, by, bz), (-10, 5, 100));
        assert!(d.contains_world(-12, 3, 98));
        assert!(!d.contains_world(-13, 3, 98));
    }

    #[test]
    fn single_block_exposes_all_faces() {
        let d = dims();
        let mut solid = vec![0i8; d.len()];
        solid[d.index_check(1, 1, 1)] = 1;
        let g = Grid::from_solid(d, &solid);
        assert_eq!(g.exposed_mask(1, 1, 1), 0b0011_1111);
    }

    #[test]
    fn adjacent_block_hides_shared_face() {
        let d = dims();
        let mut solid = vec![0i8; d.len()];
        solid[d.index_check(1, 1, 1)] = 1;
        solid[d.index_check(2, 1, 1)] = 1; // +X 邻居
        let g = Grid::from_solid(d, &solid);
        // +X 面（bit 0）被邻居遮住
        assert_eq!(g.exposed_mask(1, 1, 1), 0b0011_1110);
    }

    #[test]
    fn fill_falls_back_to_solid_when_absent() {
        let d = dims();
        let mut solid = vec![0i8; d.len()];
        solid[d.index_check(1, 1, 1)] = 1;
        let g = Grid::from_solid(d, &solid);
        assert_eq!(g.fill_at_world(1, 1, 1), 255);
        assert_eq!(g.fill_at_world(0, 0, 0), 0);
    }

    impl Dims {
        fn index_check(&self, bx: i32, by: i32, bz: i32) -> usize {
            bx as usize * self.stride_yz() + by as usize * self.size_z + bz as usize
        }
    }
}
