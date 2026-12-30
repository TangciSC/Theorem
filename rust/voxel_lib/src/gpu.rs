//! GPU 深轮加速的宿主侧接口（后端无关）。
//!
//! 本模块只定义数据布局与 trait；具体 wgpu 实现位于独立 crate `voxel_gpu`，
//! 由 FFM 层构造后以 trait object 传入 `voxelize`。这样 `voxel_lib` 不依赖任何 GPU 库，
//! 纯 CPU 路径与全部黄金值测试不受影响；后续 CUDA 实现只需再实现同一个 trait。

use crate::geom::Bvh;
use crate::mesh_voxel::unpack_mesh;

/// 扁平化 GPU 场景数据（f32/u32 数组，布局与 `voxel_gpu` 的 WGSL 内核一致）。
pub struct GpuSceneData {
    /// 场景局部坐标系对应的世界原点（整数格偏移）。
    ///
    /// 顶点与采样点都先减去该原点再转 f32：世界坐标达到 1e5~1e7 时，f32 的
    /// 亚格精度会丢失（实测 offset 套件 33 处 GPU/CPU 不一致）；局部化后局部
    /// 坐标只覆盖网格自身尺寸，精度与大世界偏移无关。
    pub origin: [i32; 3],
    /// 每节点 6 个 f32：min xyz / max xyz。
    pub node_bounds: Vec<f32>,
    /// 每节点 3 个 u32：first, count, right（count == u32::MAX 为内部节点）。
    pub node_ctrl: Vec<u32>,
    /// 每三角形 9 个 f32：v0, e1, e2。
    pub tri: Vec<f32>,
    /// 每三角形 3 个 i32：法线各轴符号（winding 用）。
    pub tri_orient: Vec<i32>,
}

impl GpuSceneData {
    /// 从原始网格构建（内部重建一份 BVH；构建是确定性的，与 `voxelize` 内的 BVH 同构）。
    pub fn build(verts: &[f64], faces: &[i32]) -> Self {
        let origin = scene_origin(verts);
        // 用 f64 整数偏移平移顶点，再交给 f32 导出路径；减法是精确的（原点为整数）。
        let origin_f = [origin[0] as f64, origin[1] as f64, origin[2] as f64];
        let local: Vec<f64> = verts
            .iter()
            .enumerate()
            .map(|(i, v)| v - origin_f[i % 3])
            .collect();
        let (vertices, face_indices) = unpack_mesh(&local, faces);
        let bvh = Bvh::build(&vertices, &face_indices);
        let (node_bounds, node_ctrl, tri, tri_orient) = bvh.export_gpu();
        Self { origin, node_bounds, node_ctrl, tri, tri_orient }
    }
}

/// 场景局部原点：各轴网格顶点最小值的 floor（整数）。
///
/// 空网格 / 非有限顶点返回 0（非法输入由 FFM/`voxelize` 入口拦截；这里只保证
/// 单独调用 `GpuSceneData::build` 时不会恐慌）。
fn scene_origin(verts: &[f64]) -> [i32; 3] {
    let mut lo = [f64::INFINITY; 3];
    for v in verts.chunks_exact(3) {
        for k in 0..3 {
            if v[k] < lo[k] {
                lo[k] = v[k];
            }
        }
    }
    let mut origin = [0i32; 3];
    for k in 0..3 {
        // `.floor()` 后转 i32：Rust 浮点→整数转换饱和，越界值不会回绕。
        if lo[k].is_finite() {
            origin[k] = lo[k].floor() as i32;
        }
    }
    origin
}

/// 稀疏批量采样结果：`inside[i]` 的位 `i` 对应请求 `samples[i]`。
#[derive(Clone)]
pub struct SparseOutcome {
    /// 内点位图：第 i 位 = 第 i 个请求样本是否在内。
    pub inside: Vec<u32>,
    /// 守卫位图：第 i 位 = 该样本需 CPU f64 复核。
    pub guard: Vec<u32>,
}

impl SparseOutcome {
    #[inline]
    pub fn words(samples: usize) -> usize {
        samples.div_ceil(32)
    }
    #[inline]
    pub fn inside_at(&self, i: usize) -> bool {
        (self.inside[i / 32] >> (i % 32)) & 1 != 0
    }
    #[inline]
    pub fn guarded_at(&self, i: usize) -> bool {
        (self.guard[i / 32] >> (i % 32)) & 1 != 0
    }
}

/// GPU 深轮采样器（后端无关）。
///
/// 实现必须 `Sync`：`voxelize` 内部会从多个 rayon 线程按需调用。
/// 实现方应把并发请求**合并成批量 dispatch**（每格一次提交的固定开销是 P0/P1 实测的
/// 主要瓶颈）；失败时返回 None，调用方必须回退纯 CPU 路径（不得 panic）。
pub trait GpuDeepSampler: Sync {
    /// 稀疏采样：对单个体素格，只求 `samples` 中的线性索引
    /// `idx = (i * res + j) * res + k`（升序）对应的内点判定。
    ///
    /// 返回 None 表示 GPU 失败/不可用。
    fn sample_sparse(
        &self,
        cell: [i32; 3],
        res: u32,
        solid: bool,
        samples: &[u32],
    ) -> Option<SparseOutcome>;

    /// 后端名，用于日志/诊断。
    fn backend_name(&self) -> &'static str;
}
/// 诊断用：CPU f64 逐点采样参考（与 `voxelize` 深轮实测路径完全相同的判定函数）。
///
/// 仅用于 GPU 守卫覆盖率的对拍/测试；生产路径不调用（避免额外开销）。
pub struct CpuReference {
    vertices: Vec<crate::geom::Vertex>,
    faces: Vec<crate::geom::FaceIdx>,
    bvh: Bvh,
}

impl CpuReference {
    pub fn build(verts: &[f64], faces: &[i32]) -> Self {
        let (vertices, faces) = unpack_mesh(verts, faces);
        let bvh = Bvh::build(&vertices, &faces);
        Self { vertices, faces, bvh }
    }

    /// 单格 `res³` 采样位图（布局与 [`GpuCellBits`] 一致）。
    pub fn cell_bits(&self, cell: [i32; 3], res: u32, solid: bool) -> Vec<u32> {
        let n = res as usize;
        let wpr = (n + 31) / 32;
        let mut out = vec![0u32; n * n * wpr];
        for i in 0..n {
            for j in 0..n {
                for k in 0..n {
                    let px = cell[0] as f64 + (i as f64 + 0.5) / res as f64;
                    let py = cell[1] as f64 + (j as f64 + 0.5) / res as f64;
                    let pz = cell[2] as f64 + (k as f64 + 0.5) / res as f64;
                    let inside = if solid {
                        crate::geom::test_inside_bvh_solid(&self.bvh, &self.vertices, &self.faces, px, py, pz)
                    } else {
                        crate::geom::test_inside_bvh(&self.bvh, &self.vertices, &self.faces, px, py, pz)
                    };
                    if inside {
                        out[(i * n + j) * wpr + k / 32] |= 1u32 << (k % 32);
                    }
                }
            }
        }
        out
    }
}
