//! 体素化引擎：三角网格 → Minecraft 方块变体。
//!
//! # 模块结构（依赖方向单向，无环）
//!
//! ```text
//! protocol      类型码协议（70 码）与体素分类常量
//! geom          几何基元 + 内点测试（BVH / 凸包平面）—— 自包含
//!   ↑
//! shell         外壳采样 shell_count + 边缘邻域预标记（旧奇偶分类路径）
//! solid         实体分类：三角形 AABB 光栅化 + 泛洪区域 + 有符号 winding（并集语义）
//!   ↑
//! prefsum       体素内 3D 前缀和（依赖 variant_core 的线程局部缓冲）
//!   ↑
//! variant_pick  边缘方块的 16/32/64 三级变体匹配
//!   ↑
//! mesh_voxel    体素化驱动（公开入口 voxelize）
//!
//! resample      无差笔刷重采样（公开入口 resample）—— 完全独立
//! ```
//!
//! # 两种分类语义（`voxelize` 的 `solid` 参数）
//!
//! | 模式 | 语义 | 适用 |
//! |---|---|---|
//! | `solid = false` | 射线奇偶（56 点外壳采样）：重叠/自交网格按 XOR，交集变空气 | 旧行为兼容；面绕序异常的模型 |
//! | `solid = true`（默认） | AABB 光栅化 + 泛洪 + **有符号 winding**：重叠/自交按**并集**，hollow 空腔保持空气 | 多模型叠放、自交笔刷/曲线、hollow |
//!
//! 实体分类的 CPU 实现见 `solid`；GPU 化时三步（光栅化 / 区域标记 / winding）都可并行。
//! 有符号 winding 依赖模型面绕序一致朝外（工具生成的网格满足；部分 OBJ 不保证，
//! 此时 Java 侧可关闭「实体模式」退回奇偶）。
//!
//! # 两套互不兼容的类型码协议（重要）
//!
//! 本 crate 内并存两套编号，且都使用裸 `i32`，编译器无法区分：
//!
//! | 协议 | 定义处 | 使用者 |
//! |---|---|---|
//! | 70 码形状变体 | `variant_core`（单一真相源），本 crate 经 `protocol` 重导出 | `voxelize` |
//! | 80 码 Mimic | `resample` 模块内 `const TYPES = 80` | `resample` |
//!
//! 同一个码 `27` 在两套里分别是「活板门关闭下半」与「活塞」；`12` 分别是
//! 「楼梯内左下」与「墙」。跨协议混用只会静默产出错误方块。
//! 隔离方案见 `docs/architecture/voxel-engine-refactor.md`（ADR-002）Phase 3。
//!
//! # 单一真相源
//!
//! 形状变体类型码的唯一定义处是 `variant_core`。本 crate 与 `metaball_lib`
//! 均重导出/复用，不得自行定义（历史上曾各存一份拷贝，仅靠注释约定，
//! 改一处漏一处即静默放错方块）。Java 侧 `VoxelBlockStates.java` 无法共享
//! Rust 常量，由 `variant_core::protocol_signature()` 做启动握手校验。

mod geom;
/// GPU 深轮加速的宿主侧接口（后端无关）。
pub mod gpu;
mod grid;
mod mesh_voxel;
mod prefsum;
mod proj2d;
mod protocol;
mod resample;
mod shell;
mod solid;
mod thin;
mod variant_pick;

// ==================== 公开 API ====================
// 保持与拆分前完全一致的 crate 根导出面。

pub use mesh_voxel::voxelize;
pub use resample::resample;

pub use protocol::{
    PANE_START, PISTON_START, SLAB_START, STAIR_START, TRAPDOOR_START, TYPE_COUNT,
    TYPE_DAYLIGHT_DETECTOR, TYPE_FULL, WALL_START,
};

pub use protocol::{
    VARIANT_ALL, VARIANT_COUNT, VARIANT_DAYLIGHT_DETECTORS, VARIANT_PANES, VARIANT_PISTONS,
    VARIANT_SLABS, VARIANT_STAIRS, VARIANT_TRAPDOORS, VARIANT_WALLS,
};

pub use geom::{Bvh, FaceIdx, Vertex};

/// 薄区域阈值（运行时可由 Java 配置页调整）。
pub use thin::set_threshold;

/// 协议指纹（供 Java 启动握手校验，见 variant_core::protocol_signature）。
pub use protocol::protocol_signature;
