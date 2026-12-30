//! 形状变体类型码协议（70 码）与体素分类常量。
//!
//! 见 lib.rs 顶部模块文档说明单一真相源与 80 码协议的区别。

// ==================== 形状变体类型码协议（70 码） ====================
//
// **单一真相源 = `variant_core`**。本 crate 仅重导出，不再自行定义 ——
// 此前 voxel_lib / variant_core / metaball_lib / VoxelBlockStates.java 各存一份
// 拷贝（4 份），仅靠注释「MUST match」约定，改一处漏一处即静默放错方块。
//
// 布局：[0]=full, [1,2]=slabs, [3..26]=stairs, [27..32]=trapdoors,
//       [33..38]=pistons, [39..53]=walls, [54..68]=panes, [69]=daylight_detector。
//
// Java 侧 `VoxelBlockStates.java` 无法共享 Rust 常量，由
// `variant_core::protocol_signature()` 在启动时做握手校验（见 ADR-002 §2.1）。
//
// 注意：`resample` 走的是**另一套 80 码协议**（函数内 `const TYPES = 80`），
// 与本协议互不兼容 —— 同一个 27 在两套里分别是「活板门」与「活塞」。
pub use variant_core::{
    PANE_START, PISTON_START, SLAB_START, STAIR_START, TRAPDOOR_START, TYPE_COUNT,
    TYPE_DAYLIGHT_DETECTOR, TYPE_FULL, WALL_START,
};

// 变体类别位掩码(位序与 Java 侧 VariantOptions 一致)。
pub use variant_core::{
    VARIANT_ALL, VARIANT_COUNT, VARIANT_DAYLIGHT_DETECTORS, VARIANT_PANES, VARIANT_PISTONS,
    VARIANT_SLABS, VARIANT_STAIRS, VARIANT_TRAPDOORS, VARIANT_WALLS,
};

pub(crate) const CLASS_AIR: u8 = 0;
pub(crate) const CLASS_INTERIOR: u8 = 1;
pub(crate) const CLASS_EDGE: u8 = 2;

/// 协议指纹（供 Java 启动握手校验）。转导自 variant_core。
pub use variant_core::protocol_signature;
