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
    cloth_step_arrays, cloth_step_arrays_mesh, cloth_step_arrays_self, step_arrays_with_parts,
    step_arrays_with_parts_traced, BODY_STRIDE, CLOTH_CONSTRAINT_STRIDE, CLOTH_PARAM_COUNT,
    cloth_step_arrays_self_gpu, cloth_resolve_self_contacts_f32, ClothGpuSolver, CLOTH_SELF_PARAM_COUNT, PARAM_COUNT,
    WORLD_BOX_STRIDE,
};
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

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

// ==================== 持久化布料会话 + 帧级批处理 ====================

/// 持久化 GPU 布料会话：拓扑在创建时固定并常驻显存，后续每帧只传状态/世界盒/参数。
/// 句柄由 Java `ClothScene` 持有，`theorem_cloth_session_destroy` 释放。
struct ClothFrameSession {
    n: usize,
    session: cloth_gpu::Session,
    /// 上一帧的原始世界盒（局部坐标）与合并结果缓存：生产世界通常静止，逐帧重合并 1.5 万盒
    /// 会占掉大量 CPU；完全相同的输入直接复用。只用字节内容比较，与调用方内存地址无关。
    last_raw_boxes: Vec<f32>,
    last_merged_boxes: Vec<f32>,
}

/// 创建持久化 GPU 布料会话。
///
/// `(inverse_masses_ptr, particle_count, constraints_ptr, constraint_count,
///   triangles_ptr, triangle_count, gpu_mode) -> i64 handle`。
/// 返回 0 表示不可用/失败（调用方继续走旧逐固定步 API）；成功返回非 0 句柄。
#[no_mangle]
pub extern "C" fn theorem_cloth_session_create(
    inverse_masses: *const f32,
    particle_count: usize,
    constraints: *const f32,
    constraint_count: usize,
    triangles: *const f32,
    triangle_count: usize,
    gpu_mode: i32,
) -> i64 {
    ffi_guard!(0, {
        if particle_count == 0
            || inverse_masses.is_null()
            || (constraint_count > 0 && constraints.is_null())
            || (triangle_count > 0 && triangles.is_null())
        {
            return 0;
        }
        if gpu_mode <= 0
            || particle_count < cloth_gpu_min_particles()
            || CLOTH_GPU_DISABLED.load(Ordering::Relaxed)
        {
            return 0;
        }
        let Some(constraint_len) = constraint_count.checked_mul(CLOTH_CONSTRAINT_STRIDE) else {
            return 0;
        };
        let Some(triangle_len) = triangle_count.checked_mul(3) else {
            return 0;
        };
        let in_inv = unsafe { in_slice(inverse_masses, particle_count) };
        let in_cons = unsafe { in_slice(constraints, constraint_len) };
        let in_tris = unsafe { in_slice(triangles, triangle_len) };
        match cloth_gpu::Session::new(in_inv, in_cons, in_tris, gpu_mode) {
            Ok(session) => Box::into_raw(Box::new(ClothFrameSession {
                n: particle_count,
                session,
                last_raw_boxes: Vec::new(),
                last_merged_boxes: Vec::new(),
            })) as i64,
            Err(e) => {
                eprintln!("[cloth-gpu] frame session create failed: {e}");
                0
            }
        }
    })
}

/// 在一个持久化会话上连续执行 `fixed_steps` 个固定步（GPU 内一次 dispatch、一次读回）。
///
/// `(handle, positions, velocities, boxes_ptr, box_count, params, fixed_steps,
///   out, out_cap) -> i64`。
///
/// `boxes` 为**原始**世界方块盒（最多 65536 个，局部坐标）；内部按与旧逐固定步入口相同的
/// 分层并集规则合并并缓存（世界静止时后续帧不再重复合并）。合并盒最多 8192 个，超过由
/// `cloth_gpu` 返回失败（调用方回退）。`box_count` 不再限制为 4。
/// 输出 `9*n` 个 f32：`[final_pos(3n), final_vel(3n), prev_fixed_pos(3n)]`。
/// `out_cap` 必须 ≥ 9n；失败返回负数且不保证写 out（Java 端回退旧逐固定步路径）。
#[no_mangle]
pub extern "C" fn theorem_cloth_frame_gpu(
    handle: i64,
    positions: *const f32,
    velocities: *const f32,
    boxes: *const f32,
    box_count: usize,
    params: *const f32,
    fixed_steps: i32,
    out: *mut f32,
    out_cap: usize,
) -> i64 {
    CLOTH_GPU_LAST_USED.store(0, Ordering::Relaxed);
    ffi_guard!(ERR_PANIC, {
        if handle == 0
            || positions.is_null()
            || velocities.is_null()
            || params.is_null()
            || out.is_null()
            || (box_count > 0 && boxes.is_null())
            || fixed_steps <= 0
            || fixed_steps > 8
        {
            return ERR_NULL;
        }
        let frame = unsafe { &mut *(handle as *mut ClothFrameSession) };
        let n = frame.n;
        let Some(pos_len) = n.checked_mul(3) else { return ERR_INVALID };
        let Some(box_len) = box_count.checked_mul(WORLD_BOX_STRIDE) else { return ERR_INVALID };
        if box_count > 65_536 || out_cap < n.saturating_mul(9) {
            return ERR_INVALID;
        }
        let in_pos = unsafe { in_slice(positions, pos_len) };
        let in_vel = unsafe { in_slice(velocities, pos_len) };
        let in_params = unsafe { in_slice(params, CLOTH_PARAM_COUNT) };
        // 与逐固定步路径同样的厚度门槛（避免调用方误把很厚布料送入并行接触语义）。
        if !in_params[9].is_finite() || in_params[9] > 0.04 {
            return ERR_INVALID;
        }
        let raw_boxes = unsafe { in_slice(boxes, box_len) };
        let merged_boxes: Vec<f32> = if raw_boxes == frame.last_raw_boxes.as_slice() {
            frame.last_merged_boxes.clone()
        } else {
            match physics_lib::merge_world_boxes_f32(raw_boxes) {
                Ok(merged) => {
                    frame.last_raw_boxes.clear();
                    frame.last_raw_boxes.extend_from_slice(raw_boxes);
                    frame.last_merged_boxes = merged.clone();
                    merged
                }
                Err(reason) => {
                    eprintln!("[cloth] invalid world boxes in frame session: {reason}");
                    return ERR_INVALID;
                }
            }
        };
        let out_slice = unsafe { in_slice_mut(out, n * 9) };
        if !frame.session.run_frame(
            in_pos,
            in_vel,
            &merged_boxes,
            in_params,
            fixed_steps as usize,
            out_slice,
        ) {
            return ERR_INVALID;
        }
        CLOTH_GPU_LAST_USED.store(1, Ordering::Relaxed);
        (n * 9) as i64
    })
}

/// 释放持久化 GPU 布料会话。
#[no_mangle]
pub extern "C" fn theorem_cloth_session_destroy(handle: i64) -> i32 {
    ffi_guard!(0, {
        if handle != 0 {
            unsafe { drop(Box::from_raw(handle as *mut ClothFrameSession)); }
        }
        0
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

/// 执行一次布料固定步进（XPBD 粒子/距离约束 + 世界 AABB 碰撞），结果写入 `out`。
///
/// 参数顺序与 Java `PhysicsBinding.clothStep` 的 `FunctionDescriptor` 严格一致：
/// `(positions_ptr, particle_count, velocities_ptr, inverse_masses_ptr,
///   constraints_ptr, constraint_count, params_ptr,
///   world_ptr, world_box_count, out_ptr, out_cap) -> i64`。
///
/// * `constraint_count` 是约束**记录数**（每条记录 `CLOTH_CONSTRAINT_STRIDE`=4 个 f32：
///   `i, j, rest_length, compliance`），不是 f32 元素总数。
/// * `params_ptr` 指向 `CLOTH_PARAM_COUNT`=12 个 f32（布局见 `physics_lib::soft` 模块文档）。
/// * 输出为 `2 * particle_count * 3` 个 f32：先是位置（xyz），再是速度（xyz）。
/// * 输入只读；不持有跨 FFI 生命周期的内存。返回写入的 f32 元素个数或负错误码。
#[no_mangle]
pub extern "C" fn theorem_cloth_step(
    positions: *const f32,
    particle_count: usize,
    velocities: *const f32,
    inverse_masses: *const f32,
    constraints: *const f32,
    constraint_count: usize,
    params: *const f32,
    world_boxes: *const f32,
    world_box_count: usize,
    out: *mut f32,
    out_cap: usize,
) -> i64 {
    CLOTH_GPU_LAST_USED.store(0, Ordering::Relaxed);
    ffi_guard!(ERR_PANIC, {
        if particle_count > 0
            && (positions.is_null() || velocities.is_null() || inverse_masses.is_null())
        {
            return ERR_NULL;
        }
        if constraint_count > 0 && constraints.is_null() {
            return ERR_NULL;
        }
        if world_box_count > 0 && world_boxes.is_null() {
            return ERR_NULL;
        }
        if params.is_null() {
            return ERR_NULL;
        }
        let Some(position_len) = particle_count.checked_mul(3) else {
            return ERR_INVALID;
        };
        let Some(constraint_len) = constraint_count.checked_mul(CLOTH_CONSTRAINT_STRIDE) else {
            return ERR_INVALID;
        };
        let Some(world_len) = world_box_count.checked_mul(WORLD_BOX_STRIDE) else {
            return ERR_INVALID;
        };
        let in_positions = unsafe { in_slice(positions, position_len) };
        let in_velocities = unsafe { in_slice(velocities, position_len) };
        let in_inverse_masses = unsafe { in_slice(inverse_masses, particle_count) };
        let in_constraints = unsafe { in_slice(constraints, constraint_len) };
        let in_world = unsafe { in_slice(world_boxes, world_len) };
        let in_params = unsafe { in_slice(params, CLOTH_PARAM_COUNT) };
        match cloth_step_arrays(
            in_positions,
            in_velocities,
            in_inverse_masses,
            in_constraints,
            in_params,
            in_world,
        ) {
            Ok(result) => unsafe { write_out(&result, out, out_cap) },
            Err(reason) => {
                eprintln!("[cloth] invalid step input: {reason}");
                ERR_INVALID
            }
        }
    })
}

/// 带三角面碰撞的布料固定步进。
///
/// 参数顺序与 Java `PhysicsBinding` 的 mesh 版本 `FunctionDescriptor` 严格一致：
/// `(positions_ptr, particle_count, velocities_ptr, inverse_masses_ptr,
///   constraints_ptr, constraint_count, params_ptr, world_boxes_ptr, world_box_count,
///   triangles_ptr, triangle_count, out_ptr, out_cap) -> i64`。
///
/// `triangles_ptr` 指向 `triangle_count * 3` 个 f32 粒子下标（`[a,b,c]` 连续排列）。
/// `triangle_count == 0` 时行为与 [`theorem_cloth_step`] 相同；存在三角面时每个子步
/// 额外执行三角面-AABB SAT 碰撞，并与距离约束交错两轮（最后一轮为接触）。
#[no_mangle]
pub extern "C" fn theorem_cloth_step_mesh(
    positions: *const f32,
    particle_count: usize,
    velocities: *const f32,
    inverse_masses: *const f32,
    constraints: *const f32,
    constraint_count: usize,
    params: *const f32,
    world_boxes: *const f32,
    world_box_count: usize,
    triangles: *const f32,
    triangle_count: usize,
    out: *mut f32,
    out_cap: usize,
) -> i64 {
    CLOTH_GPU_LAST_USED.store(0, Ordering::Relaxed);
    ffi_guard!(ERR_PANIC, {
        if particle_count > 0
            && (positions.is_null() || velocities.is_null() || inverse_masses.is_null())
        {
            return ERR_NULL;
        }
        if constraint_count > 0 && constraints.is_null() {
            return ERR_NULL;
        }
        if world_box_count > 0 && world_boxes.is_null() {
            return ERR_NULL;
        }
        if triangle_count > 0 && triangles.is_null() {
            return ERR_NULL;
        }
        if params.is_null() {
            return ERR_NULL;
        }
        let Some(position_len) = particle_count.checked_mul(3) else {
            return ERR_INVALID;
        };
        let Some(constraint_len) = constraint_count.checked_mul(CLOTH_CONSTRAINT_STRIDE) else {
            return ERR_INVALID;
        };
        let Some(world_len) = world_box_count.checked_mul(WORLD_BOX_STRIDE) else {
            return ERR_INVALID;
        };
        let Some(triangle_len) = triangle_count.checked_mul(3) else {
            return ERR_INVALID;
        };
        let in_positions = unsafe { in_slice(positions, position_len) };
        let in_velocities = unsafe { in_slice(velocities, position_len) };
        let in_inverse_masses = unsafe { in_slice(inverse_masses, particle_count) };
        let in_constraints = unsafe { in_slice(constraints, constraint_len) };
        let in_world = unsafe { in_slice(world_boxes, world_len) };
        let in_triangles = unsafe { in_slice(triangles, triangle_len) };
        let in_params = unsafe { in_slice(params, CLOTH_PARAM_COUNT) };
        match cloth_step_arrays_mesh(
            in_positions,
            in_velocities,
            in_inverse_masses,
            in_constraints,
            in_params,
            in_world,
            in_triangles,
        ) {
            Ok(result) => unsafe { write_out(&result, out, out_cap) },
            Err(reason) => {
                eprintln!("[cloth] invalid mesh step input: {reason}");
                ERR_INVALID
            }
        }
    })
}

// ==================== GPU 布料会话缓存 ====================

/// GPU 布料会话缓存条目：同一拓扑（逆质量/约束/三角面完全相同）跨帧复用着色结果、
/// 静态缓冲与 wgpu 管线。
struct ClothGpuCacheEntry {
    hash: u64,
    mode: i32,
    session: Arc<cloth_gpu::Session>,
}

const CLOTH_GPU_CACHE_CAP: usize = 4;
static CLOTH_GPU_CACHE: OnceLock<Mutex<Vec<ClothGpuCacheEntry>>> = OnceLock::new();
/// 最近一次 `theorem_cloth_step_self_gpu` 是否实际使用 GPU（1）或回退 CPU（0）。
static CLOTH_GPU_LAST_USED: AtomicI32 = AtomicI32::new(0);
/// GPU 初始化失败后本进程不再重试（避免每帧重复付出设备/管线初始化失败成本）。
static CLOTH_GPU_DISABLED: AtomicBool = AtomicBool::new(false);

/// 拓扑内容哈希（FNV-1a 64，覆盖逆质量、约束、三角面原始 f32 位模式；含长度）。
fn cloth_topology_hash(inv: &[f32], constraints: &[f32], triangles: &[f32]) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    let mut mix = |v: u64| {
        h ^= v;
        h = h.wrapping_mul(0x100_0000_01b3);
    };
    mix(inv.len() as u64);
    mix(constraints.len() as u64);
    mix(triangles.len() as u64);
    for &v in inv.iter().chain(constraints.iter()).chain(triangles.iter()) {
        mix(v.to_bits() as u64);
    }
    h
}

fn cloth_gpu_cache_get(hash: u64, mode: i32) -> Option<Arc<cloth_gpu::Session>> {
    let cache = CLOTH_GPU_CACHE.get_or_init(|| Mutex::new(Vec::new()));
    let mut list = cache.lock().ok()?;
    let pos = list.iter().position(|e| e.hash == hash && e.mode == mode)?;
    let entry = list.remove(pos);
    let session = entry.session.clone();
    list.push(entry);
    Some(session)
}

fn cloth_gpu_cache_put(hash: u64, mode: i32, session: Arc<cloth_gpu::Session>) {
    let cache = CLOTH_GPU_CACHE.get_or_init(|| Mutex::new(Vec::new()));
    if let Ok(mut list) = cache.lock() {
        list.push(ClothGpuCacheEntry { hash, mode, session });
        if list.len() > CLOTH_GPU_CACHE_CAP {
            list.remove(0);
        }
    }
}

/// 惰性 GPU 布料采样器：只有真正进入 GPU 路径时才建立会话；拓扑哈希命中缓存时零构建成本。
struct LazyClothGpu<'a> {
    inverse_masses: &'a [f32],
    constraints: &'a [f32],
    triangles: &'a [f32],
    mode: i32,
    session: Mutex<Option<Arc<cloth_gpu::Session>>>,
    failed: AtomicBool,
}

impl<'a> LazyClothGpu<'a> {
    fn get(&self) -> Option<Arc<cloth_gpu::Session>> {
        if self.failed.load(Ordering::Relaxed) || CLOTH_GPU_DISABLED.load(Ordering::Relaxed) {
            return None;
        }
        let mut guard = self.session.lock().ok()?;
        if let Some(s) = guard.as_ref() {
            return Some(s.clone());
        }
        let hash = cloth_topology_hash(self.inverse_masses, self.constraints, self.triangles);
        let session = if let Some(s) = cloth_gpu_cache_get(hash, self.mode) {
            s
        } else {
            match cloth_gpu::Session::new(self.inverse_masses, self.constraints, self.triangles, self.mode) {
                Ok(s) => {
                    let s = Arc::new(s);
                    cloth_gpu_cache_put(hash, self.mode, s.clone());
                    s
                }
                Err(e) => {
                    eprintln!("[cloth-gpu] GPU 布料会话不可用，回退 CPU: {e}");
                    self.failed.store(true, Ordering::Relaxed);
                    CLOTH_GPU_DISABLED.store(true, Ordering::Relaxed);
                    return None;
                }
            }
        };
        *guard = Some(session.clone());
        Some(session)
    }
}

impl ClothGpuSolver for LazyClothGpu<'_> {
    fn run_substeps(
        &self,
        positions: &[f32],
        velocities: &[f32],
        boxes: &[f32],
        params: &[f32],
        first_substep: usize,
        last_substep: usize,
        out: &mut [f32],
    ) -> bool {
        let Some(session) = self.get() else {
            return false;
        };
        let ok = session.run_substeps(
            positions,
            velocities,
            boxes,
            params,
            first_substep,
            last_substep,
            out,
        );
        if !ok {
            self.failed.store(true, Ordering::Relaxed);
        }
        ok
    }

    fn backend_name(&self) -> &'static str {
        "cloth-gpu"
    }
}

/// GPU 路径的最小粒子数（低于此走 CPU，避免小规模同步开销）；可用环境变量覆盖以便测试。
fn cloth_gpu_min_particles() -> usize {
    static MIN: OnceLock<usize> = OnceLock::new();
    *MIN.get_or_init(|| {
        std::env::var("THEOREM_CLOTH_GPU_MIN")
            .ok()
            .and_then(|s| s.parse::<usize>().ok())
            .unwrap_or(2000)
    })
}

/// 最近一次 GPU 布料入口是否实际使用 GPU（0=CPU/未调用，1=GPU）。供 Java/探针诊断。
#[no_mangle]
pub extern "C" fn theorem_cloth_gpu_last_used() -> i32 {
    CLOTH_GPU_LAST_USED.load(Ordering::Relaxed)
}

/// 带三角面世界碰撞与**布料自碰撞**的固定步进。
///
/// 参数顺序与 Java `PhysicsBinding` 的 self 版本 `FunctionDescriptor` 严格一致：
/// `(positions_ptr, particle_count, velocities_ptr, inverse_masses_ptr,
///   constraints_ptr, constraint_count, params_ptr, world_boxes_ptr, world_box_count,
///   triangles_ptr, triangle_count, self_params_ptr, out_ptr, out_cap) -> i64`。
///
/// `self_params_ptr` 指向 4 个 f32：`[self_thickness, self_friction, enabled, reserved]`
/// （含义见 [`physics_lib::soft::cloth_step_arrays_self`]）。`enabled == 0` 时与
/// [`theorem_cloth_step_mesh`] 语义相同。
#[no_mangle]
pub extern "C" fn theorem_cloth_step_self(
    positions: *const f32,
    particle_count: usize,
    velocities: *const f32,
    inverse_masses: *const f32,
    constraints: *const f32,
    constraint_count: usize,
    params: *const f32,
    world_boxes: *const f32,
    world_box_count: usize,
    triangles: *const f32,
    triangle_count: usize,
    self_params: *const f32,
    out: *mut f32,
    out_cap: usize,
) -> i64 {
    CLOTH_GPU_LAST_USED.store(0, Ordering::Relaxed);
    ffi_guard!(ERR_PANIC, {
        if particle_count > 0
            && (positions.is_null() || velocities.is_null() || inverse_masses.is_null())
        {
            return ERR_NULL;
        }
        if constraint_count > 0 && constraints.is_null() {
            return ERR_NULL;
        }
        if world_box_count > 0 && world_boxes.is_null() {
            return ERR_NULL;
        }
        if triangle_count > 0 && triangles.is_null() {
            return ERR_NULL;
        }
        if params.is_null() || self_params.is_null() {
            return ERR_NULL;
        }
        let Some(position_len) = particle_count.checked_mul(3) else {
            return ERR_INVALID;
        };
        let Some(constraint_len) = constraint_count.checked_mul(CLOTH_CONSTRAINT_STRIDE) else {
            return ERR_INVALID;
        };
        let Some(world_len) = world_box_count.checked_mul(WORLD_BOX_STRIDE) else {
            return ERR_INVALID;
        };
        let Some(triangle_len) = triangle_count.checked_mul(3) else {
            return ERR_INVALID;
        };
        let in_positions = unsafe { in_slice(positions, position_len) };
        let in_velocities = unsafe { in_slice(velocities, position_len) };
        let in_inverse_masses = unsafe { in_slice(inverse_masses, particle_count) };
        let in_constraints = unsafe { in_slice(constraints, constraint_len) };
        let in_world = unsafe { in_slice(world_boxes, world_len) };
        let in_triangles = unsafe { in_slice(triangles, triangle_len) };
        let in_params = unsafe { in_slice(params, CLOTH_PARAM_COUNT) };
        let in_self = unsafe { in_slice(self_params, CLOTH_SELF_PARAM_COUNT) };
        match cloth_step_arrays_self(
            in_positions,
            in_velocities,
            in_inverse_masses,
            in_constraints,
            in_params,
            in_world,
            in_triangles,
            in_self,
        ) {
            Ok(result) => unsafe { write_out(&result, out, out_cap) },
            Err(reason) => {
                eprintln!("[cloth] invalid self step input: {reason}");
                ERR_INVALID
            }
        }
    })
}

/// 带 GPU 加速请求的布料固定步进（自碰撞版本）。
///
/// 参数顺序在 [`theorem_cloth_step_self`] 基础上于 `self_params` 与 `out` 之间多一个
/// `gpu_mode: i32`（0 = 关闭/CPU；1 = 自动回退链；2/3/4 = 强制 Vulkan/DX12/GL）。
/// GPU 仅在粒子数达到阈值（默认 2000 ≈ 49×49，可由 `THEOREM_CLOTH_GPU_MIN` 覆盖）、
/// 厚度 ≤4cm（更厚的布在并行接触语义下偏差较大）且后端可用时启用；
/// 任何 GPU 失败都会在本调用内自动回退纯 CPU 求解，输出始终合法。可用
/// [`theorem_cloth_gpu_last_used`] 查询本次调用是否实际走了 GPU。
///
/// `self_params_ptr` 指向 4 个 f32：`[self_thickness, self_friction, enabled, reserved]`。
#[no_mangle]
pub extern "C" fn theorem_cloth_step_self_gpu(
    positions: *const f32,
    particle_count: usize,
    velocities: *const f32,
    inverse_masses: *const f32,
    constraints: *const f32,
    constraint_count: usize,
    params: *const f32,
    world_boxes: *const f32,
    world_box_count: usize,
    triangles: *const f32,
    triangle_count: usize,
    self_params: *const f32,
    gpu_mode: i32,
    out: *mut f32,
    out_cap: usize,
) -> i64 {
    ffi_guard!(ERR_PANIC, {
        if particle_count > 0
            && (positions.is_null() || velocities.is_null() || inverse_masses.is_null())
        {
            return ERR_NULL;
        }
        if constraint_count > 0 && constraints.is_null() {
            return ERR_NULL;
        }
        if world_box_count > 0 && world_boxes.is_null() {
            return ERR_NULL;
        }
        if triangle_count > 0 && triangles.is_null() {
            return ERR_NULL;
        }
        if params.is_null() || self_params.is_null() {
            return ERR_NULL;
        }
        let Some(position_len) = particle_count.checked_mul(3) else {
            return ERR_INVALID;
        };
        let Some(constraint_len) = constraint_count.checked_mul(CLOTH_CONSTRAINT_STRIDE) else {
            return ERR_INVALID;
        };
        let Some(world_len) = world_box_count.checked_mul(WORLD_BOX_STRIDE) else {
            return ERR_INVALID;
        };
        let Some(triangle_len) = triangle_count.checked_mul(3) else {
            return ERR_INVALID;
        };
        let in_positions = unsafe { in_slice(positions, position_len) };
        let in_velocities = unsafe { in_slice(velocities, position_len) };
        let in_inverse_masses = unsafe { in_slice(inverse_masses, particle_count) };
        let in_constraints = unsafe { in_slice(constraints, constraint_len) };
        let in_world = unsafe { in_slice(world_boxes, world_len) };
        let in_triangles = unsafe { in_slice(triangles, triangle_len) };
        let in_params = unsafe { in_slice(params, CLOTH_PARAM_COUNT) };
        let in_self = unsafe { in_slice(self_params, CLOTH_SELF_PARAM_COUNT) };

        // 过厚的布料（>4cm，非默认）在并行接触语义下拉伸偏差较大：保守回退 CPU。
        let gpu_eligible = gpu_mode > 0
            && particle_count >= cloth_gpu_min_particles()
            && in_params[9] <= 0.04
            && !CLOTH_GPU_DISABLED.load(Ordering::Relaxed);
        if gpu_eligible {
            let lazy = LazyClothGpu {
                inverse_masses: in_inverse_masses,
                constraints: in_constraints,
                triangles: in_triangles,
                mode: gpu_mode,
                session: Mutex::new(None),
                failed: AtomicBool::new(false),
            };
            match cloth_step_arrays_self_gpu(
                in_positions,
                in_velocities,
                in_inverse_masses,
                in_constraints,
                in_params,
                in_world,
                in_triangles,
                in_self,
                &lazy,
            ) {
                Ok((result, used)) => {
                    CLOTH_GPU_LAST_USED.store(if used { 1 } else { 0 }, Ordering::Relaxed);
                    return unsafe { write_out(&result, out, out_cap) };
                }
                Err(reason) => {
                    eprintln!("[cloth] invalid gpu self step input: {reason}");
                    CLOTH_GPU_LAST_USED.store(0, Ordering::Relaxed);
                    return ERR_INVALID;
                }
            }
        }

        CLOTH_GPU_LAST_USED.store(0, Ordering::Relaxed);
        match cloth_step_arrays_self(
            in_positions,
            in_velocities,
            in_inverse_masses,
            in_constraints,
            in_params,
            in_world,
            in_triangles,
            in_self,
        ) {
            Ok(result) => unsafe { write_out(&result, out, out_cap) },
            Err(reason) => {
                eprintln!("[cloth] invalid self step input: {reason}");
                ERR_INVALID
            }
        }
    })
}

/// 仅执行一次 CPU 布料自碰撞（持久化 GPU 会话的“自碰撞开”路径在每个固定步后调用）。
///
/// 参数顺序与 Java `PhysicsBinding#clothSelfContacts` 严格一致：
/// `(positions_ptr, particle_count, velocities_ptr, inverse_masses_ptr, triangles_ptr,
///   triangle_count, self_params_ptr, out_ptr, out_cap) -> i64`。
/// 输入只读；输出 `6n` 个 f32（位置后接速度）。不修改 GPU 最近使用标记。
#[no_mangle]
pub extern "C" fn theorem_cloth_self_contacts(
    positions: *const f32,
    particle_count: usize,
    velocities: *const f32,
    inverse_masses: *const f32,
    triangles: *const f32,
    triangle_count: usize,
    self_params: *const f32,
    out: *mut f32,
    out_cap: usize,
) -> i64 {
    ffi_guard!(ERR_PANIC, {
        if particle_count == 0
            || positions.is_null()
            || velocities.is_null()
            || inverse_masses.is_null()
            || self_params.is_null()
            || (triangle_count > 0 && triangles.is_null())
        {
            return ERR_NULL;
        }
        let Some(position_len) = particle_count.checked_mul(3) else {
            return ERR_INVALID;
        };
        let Some(triangle_len) = triangle_count.checked_mul(3) else {
            return ERR_INVALID;
        };
        let in_pos = unsafe { in_slice(positions, position_len) };
        let in_vel = unsafe { in_slice(velocities, position_len) };
        let in_inv = unsafe { in_slice(inverse_masses, particle_count) };
        let in_tri = unsafe { in_slice(triangles, triangle_len) };
        let in_self = unsafe { in_slice(self_params, CLOTH_SELF_PARAM_COUNT) };
        match cloth_resolve_self_contacts_f32(in_pos, in_vel, in_inv, in_tri, in_self) {
            Ok(result) => unsafe { write_out(&result, out, out_cap) },
            Err(reason) => {
                eprintln!("[cloth] invalid self contacts input: {reason}");
                ERR_INVALID
            }
        }
    })
}
