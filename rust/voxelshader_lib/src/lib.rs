//! VoxelShader Omni 引擎算法内核（见 `docs/architecture/voxelshader-omni.md`）。
//!
//! 分层：
//! - [`grid`]      占据场 / 填充率的网格索引与边界
//! - [`shadow`]    占据网格上的 DDA 硬阴影
//! - [`lighting`]  逐面 n·L + 距离衰减 + 色调映射
//! - [`visibility`] 视锥 × 暴露面 → 可见性掩码（视角优先准则）
//!
//! 本 crate 为纯数值实现：不依赖 Minecraft、不依赖 JNI，可独立单元测试。
//! Java 侧语义等价实现（回退通路）见 `com.morescript.tools.voxelshader.LightField`。

pub mod grid;
pub mod lighting;
pub mod shadow;
pub mod visibility;

pub use grid::{Dims, Grid, NO_FACE};
pub use lighting::{shade_faces, Light};
pub use shadow::{ray_shadow, Traversal};
pub use visibility::{face_center, face_visibility, Frustum, Plane};
