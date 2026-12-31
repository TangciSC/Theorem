//! 刚体物理 FFM 导出。
//!
//! 提供两个 C ABI 导出，与 `physics_lib` 的数组入口对应：
//! * [`theorem_physics_step`]：固定步长模拟，只写最终状态；
//! * [`theorem_physics_step_traced`]：同一物理步进，额外把每个 CCD 子步之后的轨迹
//!   写入调用方缓冲（样本布局见 [`physics_lib::step_arrays_with_parts_traced`]）。
//!
//! 输入只读、输出写入调用方预分配缓冲，不持有任何跨 FFI 生命周期的内存。
//! 布局常量见 `physics_lib` 的 crate 文档。

use physics_lib::{
    step_arrays_with_parts, step_arrays_with_parts_traced, BODY_STRIDE, PARAM_COUNT,
    WORLD_BOX_STRIDE,
};

use crate::{ffi_guard, in_slice, in_slice_mut, write_out, ERR_INVALID, ERR_NULL, ERR_PANIC};

/// 执行一次固定步长刚体模拟，结果原地写入 `out`。
///
/// 参数顺序与 Java `PhysicsBinding` 的 `FunctionDescriptor` 严格一致：
/// `(bodies_ptr, body_count, world_ptr, world_box_count, parts_ptr, part_count,
///   params_ptr, out_ptr, out_cap) -> i64`。
///
/// `collider_part_count` 是碰撞部件数组中 **f32 元素的总数**（不是记录数；基础记录 7 个
/// f32，凸包记录变长），由 Java `PhysicsBinding` 直接传入 `parts.length`。
///
/// 返回写入的 f32 元素个数（`body_count * BODY_STRIDE`）；负数见 `ffm_bridge` 错误码。
#[no_mangle]
pub extern "C" fn theorem_physics_step(
    bodies: *const f32,
    body_count: usize,
    world_boxes: *const f32,
    world_box_count: usize,
    collider_parts: *const f32,
    collider_part_count: usize,
    params: *const f32,
    out: *mut f32,
    out_cap: usize,
) -> i64 {
    ffi_guard!(ERR_PANIC, {
        if body_count > 0 && (bodies.is_null() || out.is_null()) {
            return ERR_NULL;
        }
        if world_box_count > 0 && world_boxes.is_null() {
            return ERR_NULL;
        }
        if collider_part_count > 0 && collider_parts.is_null() {
            return ERR_NULL;
        }
        if params.is_null() {
            return ERR_NULL;
        }

        let Some(body_len) = body_count.checked_mul(BODY_STRIDE) else {
            return ERR_INVALID;
        };
        let Some(world_len) = world_box_count.checked_mul(WORLD_BOX_STRIDE) else {
            return ERR_INVALID;
        };
        let in_bodies = unsafe { in_slice(bodies, body_len) };
        let in_world = unsafe { in_slice(world_boxes, world_len) };
        let in_parts = unsafe { in_slice(collider_parts, collider_part_count) };
        let in_params = unsafe { in_slice(params, PARAM_COUNT) };

        match step_arrays_with_parts(in_bodies, in_world, in_parts, in_params) {
            Ok(result) => unsafe { write_out(&result, out, out_cap) },
            Err(reason) => {
                // 非法输入在 Java 侧会显示为 ERR_INVALID 并暂停模拟；把具体字段原因留在日志里，
                // 便于定位 ABI/布局或数据生成问题。正常物理步进不会走到这里。
                eprintln!("[physics] invalid step input: {reason}");
                ERR_INVALID
            }
        }
    })
}

/// 带 CCD 子步轨迹采集的固定步长模拟；最终状态与 [`theorem_physics_step`] 逐位一致。
///
/// 参数顺序与 Java `PhysicsBinding` 的 traced `FunctionDescriptor` 严格一致：
/// `(bodies_ptr, body_count, world_ptr, world_box_count, parts_ptr, part_count,
///   params_ptr, out_ptr, out_cap, trace_ptr, trace_cap) -> i64`。
///
/// * 输入/输出参数校验与错误码完全沿用 [`theorem_physics_step`]；返回写入 `out` 的
///   f32 元素个数（`body_count * BODY_STRIDE`）。
/// * `collider_part_count` 同样是碰撞部件数组的 **f32 元素总数**。
/// * `trace_ptr` 是**只写**输出缓冲，`trace_cap` 是其 f32 容量；不读取其初值。
///   `trace_ptr == null` 或 `trace_cap == 0` 时完全跳过轨迹采集，正常返回最终状态。
/// * 轨迹布局（详见 `physics_lib` 文档）：`trace[0]` 为样本数（0=无有效轨迹），随后每个
///   样本为 `1 + 13 * body_count` 个 f32：`time_fraction` + 每刚体
///   `px,py,pz, qx,qy,qz,qw, vx,vy,vz, wx,wy,wz`。样本 0 为初始状态，之后每个 CCD
///   子步结束记录一次，最多 257 个样本；容量不足时库内写 `trace[0] = 0` 并正常返回
///   最终状态（调用方回退到端点线性插值）。
#[no_mangle]
pub extern "C" fn theorem_physics_step_traced(
    bodies: *const f32,
    body_count: usize,
    world_boxes: *const f32,
    world_box_count: usize,
    collider_parts: *const f32,
    collider_part_count: usize,
    params: *const f32,
    out: *mut f32,
    out_cap: usize,
    trace: *mut f32,
    trace_cap: usize,
) -> i64 {
    ffi_guard!(ERR_PANIC, {
        if body_count > 0 && (bodies.is_null() || out.is_null()) {
            return ERR_NULL;
        }
        if world_box_count > 0 && world_boxes.is_null() {
            return ERR_NULL;
        }
        if collider_part_count > 0 && collider_parts.is_null() {
            return ERR_NULL;
        }
        if params.is_null() {
            return ERR_NULL;
        }

        let Some(body_len) = body_count.checked_mul(BODY_STRIDE) else {
            return ERR_INVALID;
        };
        let Some(world_len) = world_box_count.checked_mul(WORLD_BOX_STRIDE) else {
            return ERR_INVALID;
        };
        let in_bodies = unsafe { in_slice(bodies, body_len) };
        let in_world = unsafe { in_slice(world_boxes, world_len) };
        let in_parts = unsafe { in_slice(collider_parts, collider_part_count) };
        let in_params = unsafe { in_slice(params, PARAM_COUNT) };
        // trace 是纯输出缓冲：null 或 cap=0 时 in_slice_mut 返回空切片，lib 自动跳过采集。
        let in_trace = unsafe { in_slice_mut(trace, trace_cap) };

        match step_arrays_with_parts_traced(in_bodies, in_world, in_parts, in_params, in_trace) {
            Ok((result, _sample_count)) => unsafe { write_out(&result, out, out_cap) },
            Err(reason) => {
                // 与旧导出保持一致：非法输入返回 ERR_INVALID，原因留在日志里便于定位。
                eprintln!("[physics] invalid traced step input: {reason}");
                ERR_INVALID
            }
        }
    })
}
