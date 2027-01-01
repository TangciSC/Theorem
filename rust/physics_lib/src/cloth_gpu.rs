//! GPU 布料求解后端接口（宿主侧、后端无关）。
//!
//! 具体 GPU 实现位于独立 crate `cloth_gpu`（wgpu）。`physics_lib` 不依赖任何 GPU 库：
//! 这里只定义 trait，由 `ffm_bridge` 构造实现并传入；CPU 路径与全部单元测试不受影响。
//!
//! 语义约定：
//! - 会话在构造时已经固定拓扑（粒子数、逆质量、约束、三角面）；`run_substeps` 只接收
//!   动态状态（位置/速度/合并后的世界盒/参数）与子步区间。
//! - `run_substeps` 在 `[first_substep, last_substep)` 上连续执行子步（不处理布料自碰撞；
//!   自碰撞由 `physics_lib` 在区间之间用 CPU 求解）。
//! - 返回 false 表示 GPU 失败/不可用；调用方必须回退纯 CPU 路径，且不得依赖部分输出。
//! - 数值：GPU 内核使用 f32，CPU 内核使用 f64；不保证逐位一致，用大规模测试集验证稳定性。

/// GPU 布料求解器。
pub trait ClothGpuSolver: Sync {
    /// 在当前状态上执行 `[first_substep, last_substep)` 子步。
    ///
    /// * `positions` / `velocities`：`3 * n` 个 f32（当前状态，只读）；
    /// * `boxes`：合并后的世界盒，每盒 6 个 f32（min xyz, max xyz）；
    /// * `params`：`CLOTH_PARAM_COUNT` 个 f32（含义同 CPU 求解器入口）；
    /// * `out`：`6 * n` 个 f32，先写位置后写速度；成功时完整覆盖。
    #[allow(clippy::too_many_arguments)]
    fn run_substeps(
        &self,
        positions: &[f32],
        velocities: &[f32],
        boxes: &[f32],
        params: &[f32],
        first_substep: usize,
        last_substep: usize,
        out: &mut [f32],
    ) -> bool;

    /// 后端名（诊断用，如 "vulkan"）。
    fn backend_name(&self) -> &'static str;
}
