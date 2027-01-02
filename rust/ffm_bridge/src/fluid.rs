//! 流体求解 FFI 导出（FFM / C ABI）。
//!
//! 约定与布料 FFI 相同：输入借用调用方内存，输出写进调用方缓冲；返回值 >=0 成功，
//! 负数见 `ERR_*`。流体求解为 GPU（wgpu）专用，创建失败返回 0 句柄（Java 显示本地化错误）。
//!
//! 句柄：`theorem_fluid_create` 返回非 0 整数；内部用指针地址作为句柄 id 注册在全局表里，
//! 所有调用先查表并克隆 Arc，避免重复销毁/销毁后使用造成 UB。`destroy` 幂等（不存在返回 0）。
//!
//! 参数块（`params`，18 个 f32，布局固定）：
//! `[0..2] gravity xyz, [3..5] wind xyz, [6] viscosity, [7] flip_ratio,
//!  [8] pressure_iterations, [9] sor_omega, [10] rest_density, [11] density_correction,
//!  [12] max_speed, [13] substeps, [14] foam_threshold, [15] foam_gain,
//!  [16] foam_decay, [17] wall_margin_h`

use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock};

use fluid_gpu::{FluidConfig, Session};

use crate::{ffi_guard, in_slice, ERR_CAPACITY, ERR_INVALID, ERR_NULL, ERR_PANIC};

pub const FLUID_PARAM_FLOATS: usize = 18;

struct FluidHandle {
    session: Mutex<Session>,
    last_error: Mutex<String>,
    /// 最近一次 `advance_render` 产生的水花输出快照（[x,y,z,size] × m）。
    last_spray: Mutex<Vec<f32>>,
    particle_count: usize,
}

fn registry() -> &'static Mutex<HashMap<usize, Arc<FluidHandle>>> {
    static REG: OnceLock<Mutex<HashMap<usize, Arc<FluidHandle>>>> = OnceLock::new();
    REG.get_or_init(|| Mutex::new(HashMap::new()))
}

fn lookup(handle: i64) -> Option<Arc<FluidHandle>> {
    if handle <= 0 {
        return None;
    }
    let map = registry().lock().ok()?;
    map.get(&(handle as usize)).cloned()
}

fn set_error(h: &FluidHandle, msg: impl Into<String>) {
    if let Ok(mut e) = h.last_error.lock() {
        *e = msg.into();
    }
}

fn clear_error(h: &FluidHandle) {
    if let Ok(mut e) = h.last_error.lock() {
        e.clear();
    }
}

#[inline]
fn f32_at(p: &[f32], i: usize) -> f32 {
    p.get(i).copied().unwrap_or(0.0)
}

fn parse_config(p: &[f32], nx: u32, ny: u32, nz: u32, capacity: u32, cell_size: f32) -> FluidConfig {
    let mut cfg = FluidConfig::default();
    cfg.nx = nx;
    cfg.ny = ny;
    cfg.nz = nz;
    cfg.capacity = capacity;
    cfg.cell_size = cell_size;
    cfg.gravity = [f32_at(p, 0), f32_at(p, 1), f32_at(p, 2)];
    cfg.wind = [f32_at(p, 3), f32_at(p, 4), f32_at(p, 5)];
    cfg.viscosity = f32_at(p, 6);
    cfg.flip_ratio = f32_at(p, 7);
    cfg.pressure_iterations = f32_at(p, 8).round().clamp(0.0, 512.0) as u32;
    cfg.sor_omega = f32_at(p, 9);
    cfg.rest_density = f32_at(p, 10);
    cfg.density_correction = f32_at(p, 11);
    cfg.max_speed = f32_at(p, 12);
    cfg.substeps = f32_at(p, 13).round().clamp(1.0, 32.0) as u32;
    cfg.foam_threshold = f32_at(p, 14);
    cfg.foam_gain = f32_at(p, 15);
    cfg.foam_decay = f32_at(p, 16);
    cfg.wall_margin_h = f32_at(p, 17);
    cfg
}

/// 创建流体会话。
///
/// `(nx, ny, nz, cell_size, positions_ptr, particle_count, boxes_ptr, box_count,
///   params_ptr, gpu_mode) -> i64 handle`（失败返回 0）。
/// `positions` 为本地坐标 xyz 扁平数组（3*particle_count 个 f32）；`boxes` 为本地坐标
/// AABB（6*box_count 个 f32，min xyz / max xyz）；`params` 见模块注释。
/// `gpu_mode`：1 自动（Vulkan→DX12→GL），2 Vulkan，3 DX12，4 GL。
#[no_mangle]
pub extern "C" fn theorem_fluid_create(
    nx: i32,
    ny: i32,
    nz: i32,
    cell_size: f32,
    positions: *const f32,
    particle_count: usize,
    boxes: *const f32,
    box_count: usize,
    params: *const f32,
    gpu_mode: i32,
) -> i64 {
    ffi_guard!(0, {
        if nx <= 0 || ny <= 0 || nz <= 0 || positions.is_null() || particle_count == 0 || params.is_null() {
            return 0;
        }
        if particle_count > 8_000_000 {
            return 0;
        }
        if box_count > 1_000_000 {
            return 0;
        }
        let Some(pos_len) = particle_count.checked_mul(3) else {
            return 0;
        };
        let Some(box_len) = box_count.checked_mul(6) else {
            return 0;
        };
        if box_count > 0 && boxes.is_null() {
            return 0;
        }
        let p = unsafe { in_slice(params, FLUID_PARAM_FLOATS) };
        let cfg = parse_config(p, nx as u32, ny as u32, nz as u32, particle_count as u32, cell_size);
        if let Err(e) = cfg.validate() {
            eprintln!("[fluid] invalid config: {e}");
            return 0;
        }
        let pos = unsafe { in_slice(positions, pos_len) };
        let bx = unsafe { in_slice(boxes, box_len) };
        match Session::new(cfg, pos, bx, gpu_mode) {
            Ok(session) => {
                let handle = Arc::new(FluidHandle {
                    session: Mutex::new(session),
                    last_error: Mutex::new(String::new()),
                    last_spray: Mutex::new(Vec::new()),
                    particle_count,
                });
                let id = Arc::as_ptr(&handle) as usize as i64;
                match registry().lock() {
                    Ok(mut map) => {
                        map.insert(id as usize, handle);
                        id
                    }
                    Err(_) => 0,
                }
            }
            Err(e) => {
                eprintln!("[fluid] session create failed: {e}");
                0
            }
        }
    })
}

/// 更新动力学参数（不影响网格/缓冲布局的字段，布局同 `params`）。
/// `(handle, params_ptr) -> i32`（0 成功）。
#[no_mangle]
pub extern "C" fn theorem_fluid_update_params(handle: i64, params: *const f32) -> i64 {
    ffi_guard!(ERR_PANIC, {
        let Some(h) = lookup(handle) else {
            return ERR_INVALID;
        };
        if params.is_null() {
            return ERR_NULL;
        }
        let p = unsafe { in_slice(params, FLUID_PARAM_FLOATS) };
        let Ok(mut guard) = h.session.lock() else {
            return ERR_INVALID;
        };
        let base = guard.config().clone();
        let mut cfg = parse_config(
            p,
            base.nx,
            base.ny,
            base.nz,
            base.capacity,
            base.cell_size,
        );
        // 保持网格相关字段不变；其余字段做有限性检查后写入。
        if !(cfg.viscosity.is_finite()
            && cfg.flip_ratio.is_finite()
            && cfg.sor_omega.is_finite()
            && cfg.rest_density.is_finite()
            && cfg.density_correction.is_finite()
            && cfg.max_speed.is_finite()
            && cfg.foam_threshold.is_finite()
            && cfg.foam_gain.is_finite()
            && cfg.foam_decay.is_finite()
            && cfg.wall_margin_h.is_finite()
            && cfg.gravity.iter().all(|x| x.is_finite())
            && cfg.wind.iter().all(|x| x.is_finite()))
        {
            return ERR_INVALID;
        }
        cfg.flip_ratio = cfg.flip_ratio.clamp(0.0, 1.0);
        cfg.sor_omega = cfg.sor_omega.clamp(0.1, 1.99);
        cfg.max_speed = cfg.max_speed.clamp(0.5, 200.0);
        cfg.substeps = cfg.substeps.clamp(1, 32);
        cfg.foam_gain = cfg.foam_gain.max(0.0);
        cfg.foam_decay = cfg.foam_decay.clamp(0.0, 1.0);
        cfg.wall_margin_h = cfg.wall_margin_h.clamp(0.0, 0.4);
        let session = &mut *guard;
        *session.config_mut() = cfg;
        0
    })
}

/// 推进一帧并回读全部活跃粒子。`out` 布局：`[pos(3n), vel(3n), foam(n)]`，共 7n 个 f32。
/// `(handle, dt, out_ptr, out_cap) -> i64`：成功返回粒子数 n；缓冲不足返回 `ERR_CAPACITY`。
#[no_mangle]
pub extern "C" fn theorem_fluid_advance(
    handle: i64,
    dt: f32,
    out: *mut f32,
    out_cap: usize,
) -> i64 {
    ffi_guard!(ERR_PANIC, {
        let Some(h) = lookup(handle) else {
            return ERR_INVALID;
        };
        let n = h.particle_count;
        let Some(need) = n.checked_mul(7) else {
            return ERR_CAPACITY;
        };
        if out_cap < need {
            return ERR_CAPACITY;
        }
        if out.is_null() {
            return ERR_NULL;
        }
        let Ok(mut guard) = h.session.lock() else {
            return ERR_INVALID;
        };
        let session = &mut *guard;
        if let Err(e) = session.step(dt) {
            set_error(&h, e.clone());
            return ERR_INVALID;
        }
        match session.read_frame() {
            Ok(frame) => {
                clear_error(&h);
                let dst = unsafe { in_slice_mut_f32(out, need) };
                for i in 0..n {
                    let p = i * 3;
                    dst[p] = frame.positions[p];
                    dst[p + 1] = frame.positions[p + 1];
                    dst[p + 2] = frame.positions[p + 2];
                    dst[need_pos_offset(n) + p] = frame.velocities[p];
                    dst[need_pos_offset(n) + p + 1] = frame.velocities[p + 1];
                    dst[need_pos_offset(n) + p + 2] = frame.velocities[p + 2];
                    dst[6 * n + i] = frame.foam[i];
                }
                n as i64
            }
            Err(e) => {
                set_error(&h, e.clone());
                ERR_INVALID
            }
        }
    })
}

/// 紧凑渲染路径：推进一帧，只回读 `[x,y,z,foam] × n`（4n 个 f32），并把本帧水花
/// `[x,y,z,size] × m` 缓存在句柄中，随后用 [`theorem_fluid_read_spray`] 读取。
/// `(handle, dt, out_ptr, out_cap) -> n`；`out_cap` 为 f32 个数（至少 4n）。
#[no_mangle]
pub extern "C" fn theorem_fluid_advance_render(
    handle: i64,
    dt: f32,
    out: *mut f32,
    out_cap: usize,
) -> i64 {
    ffi_guard!(ERR_PANIC, {
        let Some(h) = lookup(handle) else {
            return ERR_INVALID;
        };
        let n = h.particle_count;
        let Some(need) = n.checked_mul(4) else {
            return ERR_CAPACITY;
        };
        if out_cap < need {
            return ERR_CAPACITY;
        }
        if out.is_null() {
            return ERR_NULL;
        }
        let Ok(mut guard) = h.session.lock() else {
            return ERR_INVALID;
        };
        let session = &mut *guard;
        if let Err(e) = session.step(dt) {
            set_error(&h, e.clone());
            if let Ok(mut s) = h.last_spray.lock() {
                s.clear();
            }
            return ERR_INVALID;
        }
        match session.read_render_frame() {
            Ok(frame) => {
                clear_error(&h);
                let dst = unsafe { in_slice_mut_f32(out, need) };
                dst[..frame.positions.len()].copy_from_slice(&frame.positions);
                if let Ok(mut s) = h.last_spray.lock() {
                    *s = frame.spray;
                }
                n as i64
            }
            Err(e) => {
                set_error(&h, e.clone());
                if let Ok(mut s) = h.last_spray.lock() {
                    s.clear();
                }
                ERR_INVALID
            }
        }
    })
}

/// 读取最近一次 [`theorem_fluid_advance_render`] 缓存的水花输出。
/// `out` 为 `[x,y,z,size]` 扁平 f32；`out_cap` 为 f32 个数。返回写入的飞沫数量 m
/// （最多 `out_cap/4`）；失败返回负错误码。
#[no_mangle]
pub extern "C" fn theorem_fluid_read_spray(
    handle: i64,
    out: *mut f32,
    out_cap: usize,
) -> i64 {
    ffi_guard!(ERR_PANIC, {
        let Some(h) = lookup(handle) else {
            return ERR_INVALID;
        };
        let Ok(spray) = h.last_spray.lock() else {
            return ERR_INVALID;
        };
        let m = spray.len() / 4;
        if m == 0 {
            return 0;
        }
        let cap_items = out_cap / 4;
        if cap_items == 0 {
            return ERR_CAPACITY;
        }
        if out.is_null() {
            return ERR_NULL;
        }
        let take_items = m.min(cap_items);
        let floats = take_items * 4;
        let dst = unsafe { in_slice_mut_f32(out, floats) };
        dst.copy_from_slice(&spray[..floats]);
        take_items as i64
    })
}

#[inline]
fn need_pos_offset(n: usize) -> usize {
    3 * n
}

/// `out` 视为可写 f32 切片（长度由调用方按 out_cap 校验后传入）。
#[inline]
unsafe fn in_slice_mut_f32<'a>(ptr: *mut f32, len: usize) -> &'a mut [f32] {
    std::slice::from_raw_parts_mut(ptr, len)
}

/// 设置交互推球（本地坐标；半径 ≤0 关闭）。`(handle, cx,cy,cz, radius, vx,vy,vz, strength) -> i32`。
#[no_mangle]
pub extern "C" fn theorem_fluid_set_push(
    handle: i64,
    cx: f32,
    cy: f32,
    cz: f32,
    radius: f32,
    vx: f32,
    vy: f32,
    vz: f32,
    strength: f32,
) -> i64 {
    ffi_guard!(ERR_PANIC, {
        let Some(h) = lookup(handle) else {
            return ERR_INVALID;
        };
        let Ok(mut guard) = h.session.lock() else {
            return ERR_INVALID;
        };
        guard.set_push_sphere([cx, cy, cz], radius, [vx, vy, vz], strength);
        0
    })
}

/// 读取最近一次错误信息（UTF-8 字节，不保证 NUL 结尾）。`(handle, out_ptr, cap) -> i64` 字节数。
#[no_mangle]
pub extern "C" fn theorem_fluid_last_error(handle: i64, out: *mut u8, cap: usize) -> i64 {
    ffi_guard!(ERR_PANIC, {
        let Some(h) = lookup(handle) else {
            return ERR_INVALID;
        };
        let msg = match h.last_error.lock() {
            Ok(e) => e.clone(),
            Err(_) => String::new(),
        };
        let bytes = msg.as_bytes();
        if bytes.len() > cap {
            return ERR_CAPACITY;
        }
        if bytes.is_empty() {
            return 0;
        }
        if out.is_null() {
            return ERR_NULL;
        }
        unsafe {
            std::ptr::copy_nonoverlapping(bytes.as_ptr(), out, bytes.len());
        }
        bytes.len() as i64
    })
}

/// 销毁会话（幂等；未知/重复句柄返回 0）。`(handle) -> i32`。
#[no_mangle]
pub extern "C" fn theorem_fluid_destroy(handle: i64) -> i64 {
    ffi_guard!(ERR_PANIC, {
        if handle <= 0 {
            return 0;
        }
        if let Ok(mut map) = registry().lock() {
            map.remove(&(handle as usize));
        }
        0
    })
}
