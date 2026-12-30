//! 元球体素化 FFM 导出。
//!
//! 输出布局与 [`crate::mesh`] 相同（`HEADER_SIZE` + `BLOCK_STRIDE` 紧凑块）。

use metaball_lib::{metaball_voxelize, metaball_voxelize_segments};

use crate::mesh::max_out_for_region;
use crate::{ffi_guard, in_slice, write_out, ERR_NULL, ERR_PANIC};

/// [`morescript_metaball_voxelize`] / [`morescript_metaball_segments`] 的输出上界。
#[no_mangle]
pub extern "C" fn morescript_metaball_max_out(
    min_x: i32, max_x: i32,
    min_y: i32, max_y: i32,
    min_z: i32, max_z: i32,
) -> i64 {
    max_out_for_region(min_x, min_y, min_z, max_x, max_y, max_z)
}

/// 点源元球体素化（`sources` 为 `(x,y,z,r)` 四元组扁平数组）。
///
/// 返回写入的 i32 个数；负数为错误码。
#[no_mangle]
pub extern "C" fn morescript_metaball_voxelize(
    sources: *const f64, sources_len: usize,
    threshold: f32,
    min_x: i32, max_x: i32,
    min_y: i32, max_y: i32,
    min_z: i32, max_z: i32,
    variant_mask: i32,
    voxel_eps: f32,
    out: *mut i32, out_cap: usize,
) -> i64 {
    if sources.is_null() || out.is_null() {
        return ERR_NULL;
    }
    let s = unsafe { in_slice(sources, sources_len) };
    let result = ffi_guard!(
        ERR_PANIC,
        metaball_voxelize(
            s, threshold,
            min_x, max_x, min_y, max_y, min_z, max_z,
            variant_mask, voxel_eps,
        )
    );
    unsafe { write_out(&result, out, out_cap) }
}

/// 线段源元球体素化（`sources` 为 `(x0,y0,z0,x1,y1,z1,r)` 七元组扁平数组）。
#[no_mangle]
pub extern "C" fn morescript_metaball_segments(
    sources: *const f64, sources_len: usize,
    threshold: f32,
    min_x: i32, max_x: i32,
    min_y: i32, max_y: i32,
    min_z: i32, max_z: i32,
    variant_mask: i32,
    voxel_eps: f32,
    out: *mut i32, out_cap: usize,
) -> i64 {
    if sources.is_null() || out.is_null() {
        return ERR_NULL;
    }
    let s = unsafe { in_slice(sources, sources_len) };
    let result = ffi_guard!(
        ERR_PANIC,
        metaball_voxelize_segments(
            s, threshold,
            min_x, max_x, min_y, max_y, min_z, max_z,
            variant_mask, voxel_eps,
        )
    );
    unsafe { write_out(&result, out, out_cap) }
}
