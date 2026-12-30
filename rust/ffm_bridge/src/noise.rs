//! 噪声模块 FFM 导出（16 个函数）。
//!
//! 全部为**纯透传**：参数即业务参数，直接转发给 `noise_lib`，
//! 无数组解包/打包的胶水逻辑。
//!
//! 命名规范 `morescript_noise_<camelCase>`，与 Java 侧
//! `NoiseBinding` 的常量表一一对应（改名不会像 JNI 那样破坏链接，
//! 但两侧仍需同步 —— 由 Java 侧的 `FfmStatus`/符号查找失败报错兜底）。

use noise_lib::noise::cellular::voronoi::voronoi_edge;
use noise_lib::noise::cellular::worley::worley_noise;
use noise_lib::noise::fbm::{curl_noise, domain_warp_noise, fbm_noise};
use noise_lib::noise::perlin::perlin_noise;
use noise_lib::noise::simplex::simplex_noise;
use noise_lib::noise::spectral::blue::blue_noise;
use noise_lib::noise::spectral::gabor::gabor_noise;
use noise_lib::noise::spectral::lattice::lattice_convolution;
use noise_lib::noise::spectral::phasor::phasor_noise;
use noise_lib::noise::spectral::pink::pink_noise;
use noise_lib::noise::spectral::wavelet::wavelet_noise;
use noise_lib::noise::white::white_noise;
use noise_lib::node_preview;

use crate::{ffi_guard, in_slice, write_out, ERR_NULL, ERR_PANIC};

// ==================================================================
// 标量噪声（归一化到 [0,1] 或原生范围，与 JNI 版逐位一致）
// ==================================================================

#[no_mangle]
pub extern "C" fn morescript_noise_perlin(x: f64, y: f64, z: f64, seed: i64) -> f64 {
    ffi_guard!(f64::NAN, (perlin_noise(x, y, z, seed) + 1.0) * 0.5)
}

/// Simplex 噪声。
///
/// 注意 `simplex_noise` 返回 **f32**（其余噪声函数返回 f64），
/// 需显式 `as f64` —— JNI 版同样有 `as jdouble`，漏掉会编译不过。
#[no_mangle]
pub extern "C" fn morescript_noise_simplex(x: f64, y: f64, z: f64, seed: i64) -> f64 {
    ffi_guard!(f64::NAN, simplex_noise(x, y, z, seed).mul_add(0.5, 0.5) as f64)
}

#[no_mangle]
pub extern "C" fn morescript_noise_white(x: f64, y: f64, z: f64, seed: i64) -> f64 {
    ffi_guard!(f64::NAN, white_noise(x, y, z, seed))
}

#[no_mangle]
pub extern "C" fn morescript_noise_worley(
    x: f64, y: f64, z: f64, seed: i64,
    freq: f64, w1: f64, w2: f64, w3: f64, jitter: f64,
) -> f64 {
    ffi_guard!(f64::NAN, worley_noise(x, y, z, seed, freq, w1, w2, w3, jitter))
}

#[no_mangle]
pub extern "C" fn morescript_noise_voronoi_edge(
    x: f64, y: f64, z: f64, seed: i64, jitter: f64,
) -> f64 {
    ffi_guard!(f64::NAN, voronoi_edge(x, y, z, seed, jitter))
}

#[no_mangle]
pub extern "C" fn morescript_noise_gabor(
    x: f64, y: f64, z: f64, seed: i64,
    freq: f64, aniso: f64, dir: f64, kernel_width: f64,
) -> f64 {
    ffi_guard!(f64::NAN, gabor_noise(x, y, z, seed, freq, aniso, dir, kernel_width))
}

#[no_mangle]
pub extern "C" fn morescript_noise_wavelet(
    x: f64, y: f64, z: f64, seed: i64,
    octaves: i32, persistence: f64, lacunarity: f64,
) -> f64 {
    ffi_guard!(f64::NAN, wavelet_noise(x, y, z, seed, octaves, persistence, lacunarity))
}

#[no_mangle]
pub extern "C" fn morescript_noise_blue(
    x: f64, y: f64, z: f64, seed: i64, radius: f64,
) -> f64 {
    ffi_guard!(f64::NAN, blue_noise(x, y, z, seed, radius))
}

#[no_mangle]
pub extern "C" fn morescript_noise_lattice(
    x: f64, y: f64, z: f64, seed: i64,
    cell_size: f64, k_radius: f64, k_count: i32,
) -> f64 {
    ffi_guard!(f64::NAN, lattice_convolution(x, y, z, seed, cell_size, k_radius, k_count))
}

#[no_mangle]
pub extern "C" fn morescript_noise_phasor(
    x: f64, y: f64, z: f64, seed: i64,
    count: i32, freq: f64, aniso: f64, spiral: f64,
) -> f64 {
    ffi_guard!(f64::NAN, phasor_noise(x, y, z, seed, count, freq, aniso, spiral))
}

#[no_mangle]
pub extern "C" fn morescript_noise_pink(
    x: f64, y: f64, z: f64, seed: i64, beta: f64,
) -> f64 {
    ffi_guard!(f64::NAN, pink_noise(x, y, z, seed, beta))
}

#[no_mangle]
pub extern "C" fn morescript_noise_fbm(
    x: f64, y: f64, z: f64, seed: i64,
    noise_type: i32, octaves: i32, persistence: f64, lacunarity: f64, style: i32,
) -> f64 {
    ffi_guard!(f64::NAN,
        fbm_noise(x, y, z, seed, noise_type, octaves, persistence, lacunarity, style))
}

#[no_mangle]
pub extern "C" fn morescript_noise_domain_warp(
    x: f64, y: f64, z: f64, seed: i64,
    noise_type: i32, freq: f64, strength: f64,
) -> f64 {
    ffi_guard!(f64::NAN, domain_warp_noise(x, y, z, seed, noise_type, freq, strength))
}

// ==================================================================
// 向量噪声：curl
// ==================================================================

/// 输出长度（3 个 f64）。Java 侧据此分配缓冲。
#[no_mangle]
pub extern "C" fn morescript_noise_curl_len() -> i64 {
    3
}

/// Curl 噪声：把三分量写进 `out`（长度须 ≥ 3）。返回写入个数（3）或错误码。
#[no_mangle]
pub extern "C" fn morescript_noise_curl(
    x: f64, y: f64, z: f64, seed: i64,
    noise_type: i32, freq: f64,
    out: *mut f64, out_cap: usize,
) -> i64 {
    if out.is_null() {
        return ERR_NULL;
    }
    let (vx, vy, vz) = ffi_guard!(ERR_PANIC, curl_noise(x, y, z, seed, noise_type, freq));
    // SAFETY: 调用方保证 out 至少 out_cap 个 f64
    unsafe { write_out(&[vx, vy, vz], out, out_cap) }
}

// ==================================================================
// 批量预览（rayon 并行，输出 size×size）
// ==================================================================

/// 预览批量输出长度 = `size * size`。
#[no_mangle]
pub extern "C" fn morescript_noise_preview_len(size: i32) -> i64 {
    let s = size.max(1) as i64;
    s * s
}

/// 节点图预览批量计算。`params` 可为空（`params_len == 0`）。
#[no_mangle]
pub extern "C" fn morescript_noise_preview(
    kind: i32,
    params: *const f64, params_len: usize,
    size: i32,
    out: *mut f64, out_cap: usize,
) -> i64 {
    if out.is_null() || (params_len > 0 && params.is_null()) {
        return ERR_NULL;
    }
    // SAFETY: 调用方保证指针有效
    let p = unsafe { in_slice(params, params_len) };
    let result = ffi_guard!(ERR_PANIC, node_preview::preview_batch(kind, p, size));
    // SAFETY: 调用方保证 out 至少 out_cap 个 f64
    unsafe { write_out(&result, out, out_cap) }
}

/// 流场（LIC）批量预览。
///
/// 与 JNI 版一致，`kind` 必须是 [`node_preview::PREVIEW_FLOW_FIELD`]（12）——
/// 传错会让兜底分支静默渲染成白噪声，故显式拒绝。
/// `params` 不可为空（缺失即报错，而非用默认参数静默出图）。
#[no_mangle]
pub extern "C" fn morescript_noise_flow_field(
    kind: i32,
    params: *const f64, params_len: usize,
    size: i32,
    out: *mut f64, out_cap: usize,
) -> i64 {
    if out.is_null() || params.is_null() || params_len == 0 {
        return ERR_NULL;
    }
    if kind != node_preview::PREVIEW_FLOW_FIELD || size <= 0 {
        return crate::ERR_INVALID;
    }
    let p = unsafe { in_slice(params, params_len) };
    let result = ffi_guard!(
        ERR_PANIC,
        node_preview::preview_batch(node_preview::PREVIEW_FLOW_FIELD, p, size)
    );
    // 长度必须恰好 size²，否则视为失败（与 JNI 版同款防御）
    if result.len() != (size as usize) * (size as usize) {
        return crate::ERR_INVALID;
    }
    unsafe { write_out(&result, out, out_cap) }
}
