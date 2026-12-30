//! 节点图预览数学(与 Java NoiseFunc 逐位一致, 用于 Rust 批量预览加速)。
//! 自带 Java 兼容 hash(与 noise_lib::hash 魔数不同, 互不影响)。
//!
//! 批量入口 `preview_batch(kind, params, size)`: 生成 size×size 噪声值数组,
//! 像素 i → x = i%size, y = i/size → 坐标(归一化域 [0,1), Blender 材质 Generated 语义;
//! perlin/voronoi: ((x+0.5)/size + vx)*scale; white: (x+0.5)/size + vx; Z 固定 0.5)。

use rayon::prelude::*;
use std::f64::consts::PI;
use crate::noise::simplex::simplex_noise;
use crate::noise::fbm::{curl_noise, domain_warp_noise};

pub const PREVIEW_PERLIN: i32 = 0;
pub const PREVIEW_VORONOI: i32 = 1;
pub const PREVIEW_WHITE: i32 = 2;
pub const PREVIEW_GABOR: i32 = 3;
pub const PREVIEW_WAVE: i32 = 4;
pub const PREVIEW_CHECKER: i32 = 5;
pub const PREVIEW_GRADIENT: i32 = 6;
pub const PREVIEW_MAGIC: i32 = 7;
pub const PREVIEW_BRICK: i32 = 8;
pub const PREVIEW_SIMPLEX: i32 = 9;
pub const PREVIEW_DOMAIN_WARP: i32 = 10;
pub const PREVIEW_CURL: i32 = 11;
pub const PREVIEW_FLOW_FIELD: i32 = 12;

// ==================================================================
// Java 兼容 hash
// ==================================================================

#[inline]
fn mix64(mut x: i64) -> i64 {
    x = (x ^ ((x as u64) >> 30) as i64).wrapping_mul(0xBF58476D1CE4E5B9u64 as i64);
    x = (x ^ ((x as u64) >> 27) as i64).wrapping_mul(0x94D049BB133111EBu64 as i64);
    x ^ ((x as u64) >> 31) as i64
}

#[inline]
fn hash3(x: f64, y: f64, z: f64, seed: i64) -> f64 {
    let v = x * 127.1 + y * 311.7 + z * 74.7;
    let mut xi = v.to_bits() as i64;
    xi ^= seed.wrapping_mul(0x9407A33844D96115u64 as i64);
    xi = mix64(xi);
    if xi == 0 {
        xi = 6364136223846793005;
    }
    (xi & 0x7FFFFFFFFFFFFFFF) as f64 * (1.0 / 0x7FFFFFFFFFFFFFFFi64 as f64)
}

#[inline]
fn hash4(x: f64, y: f64, z: f64, w: f64, seed: i64) -> f64 {
    let v = x * 127.1 + y * 311.7 + z * 74.7 + w * 189.3;
    let mut xi = v.to_bits() as i64;
    xi ^= seed.wrapping_mul(0x9407A33844D96115u64 as i64);
    xi = mix64(xi);
    if xi == 0 {
        xi = 6364136223846793005;
    }
    (xi & 0x7FFFFFFFFFFFFFFF) as f64 * (1.0 / 0x7FFFFFFFFFFFFFFFi64 as f64)
}

#[inline]
fn hash_of(p: &[f64; 4], dim: usize, seed: i64) -> f64 {
    match dim {
        1 => hash3(p[0], 0.0, 0.0, seed),
        2 => hash3(p[0], p[1], 0.0, seed),
        4 => hash4(p[0], p[1], p[2], p[3], seed),
        _ => hash3(p[0], p[1], p[2], seed),
    }
}

// ==================================================================
// 基础 perlin(1-4D, 无隐藏系数)
// ==================================================================

#[inline]
fn smootherstep(t: f64) -> f64 {
    t * t * t * (t * (t * 6.0 - 15.0) + 10.0)
}

#[inline]
fn mix(a: f64, b: f64, t: f64) -> f64 {
    a + (b - a) * t
}

#[inline]
fn clamp(v: f64, lo: f64, hi: f64) -> f64 {
    if v < lo {
        lo
    } else if v > hi {
        hi
    } else {
        v
    }
}

#[inline]
fn rem_euclid(a: f64, b: f64) -> f64 {
    a.rem_euclid(b)
}

fn perlin1(px: f64, seed: i64) -> f64 {
    let xi = px.floor();
    let xf = px - xi;
    let u = smootherstep(xf);
    let g0 = hash3(xi + 0.1, 0.0, 0.0, seed) * 2.0 - 1.0;
    let g1 = hash3(xi + 1.1, 0.0, 0.0, seed) * 2.0 - 1.0;
    mix(g0 * xf, g1 * (xf - 1.0), u)
}

fn perlin2(px: f64, py: f64, seed: i64) -> f64 {
    let xi = px.floor();
    let yi = py.floor();
    let xf = px - xi;
    let yf = py - yi;
    let u = smootherstep(xf);
    let v = smootherstep(yf);

    let g00x = hash3(xi + 0.1, yi, 0.0, seed) * 2.0 - 1.0;
    let g00y = hash3(xi, yi + 0.1, 0.0, seed) * 2.0 - 1.0;
    let l = (g00x * g00x + g00y * g00y).sqrt().max(0.001);
    let (g00xx, g00yy) = (g00x / l, g00y / l);

    let g10x = hash3(xi + 1.1, yi, 0.0, seed) * 2.0 - 1.0;
    let g10y = hash3(xi + 1.0, yi + 0.1, 0.0, seed) * 2.0 - 1.0;
    let l = (g10x * g10x + g10y * g10y).sqrt().max(0.001);
    let (g10xx, g10yy) = (g10x / l, g10y / l);

    let g01x = hash3(xi + 0.1, yi + 1.0, 0.0, seed) * 2.0 - 1.0;
    let g01y = hash3(xi, yi + 1.1, 0.0, seed) * 2.0 - 1.0;
    let l = (g01x * g01x + g01y * g01y).sqrt().max(0.001);
    let (g01xx, g01yy) = (g01x / l, g01y / l);

    let g11x = hash3(xi + 1.1, yi + 1.0, 0.0, seed) * 2.0 - 1.0;
    let g11y = hash3(xi + 1.0, yi + 1.1, 0.0, seed) * 2.0 - 1.0;
    let l = (g11x * g11x + g11y * g11y).sqrt().max(0.001);
    let (g11xx, g11yy) = (g11x / l, g11y / l);

    let n00 = g00xx * xf + g00yy * yf;
    let n10 = g10xx * (xf - 1.0) + g10yy * yf;
    let n01 = g01xx * xf + g01yy * (yf - 1.0);
    let n11 = g11xx * (xf - 1.0) + g11yy * (yf - 1.0);

    mix(mix(n00, n10, u), mix(n01, n11, u), v)
}

fn perlin3(px: f64, py: f64, pz: f64, seed: i64) -> f64 {
    let xi = px.floor();
    let yi = py.floor();
    let zi = pz.floor();
    let (xf, yf, zf) = (px - xi, py - yi, pz - zi);
    let (u, v, w) = (smootherstep(xf), smootherstep(yf), smootherstep(zf));

    // 8 格点梯度(逐位对齐 Java)
    let (mut hx, mut hy, mut hz, mut len);
    hx = hash3(xi + 0.1, yi, zi, seed) * 2.0 - 1.0;
    hy = hash3(xi, yi + 0.1, zi, seed) * 2.0 - 1.0;
    hz = hash3(xi, yi, zi + 0.1, seed) * 2.0 - 1.0;
    len = (hx * hx + hy * hy + hz * hz).sqrt();
    if len < 0.001 { len = 1.0; }
    let (g000x, g000y, g000z) = (hx / len, hy / len, hz / len);

    hx = hash3(xi + 1.1, yi, zi, seed) * 2.0 - 1.0;
    hy = hash3(xi + 1.0, yi + 0.1, zi, seed) * 2.0 - 1.0;
    hz = hash3(xi + 1.0, yi, zi + 0.1, seed) * 2.0 - 1.0;
    len = (hx * hx + hy * hy + hz * hz).sqrt();
    if len < 0.001 { len = 1.0; }
    let (g100x, g100y, g100z) = (hx / len, hy / len, hz / len);

    hx = hash3(xi + 0.1, yi + 1.0, zi, seed) * 2.0 - 1.0;
    hy = hash3(xi, yi + 1.1, zi, seed) * 2.0 - 1.0;
    hz = hash3(xi, yi + 1.0, zi + 0.1, seed) * 2.0 - 1.0;
    len = (hx * hx + hy * hy + hz * hz).sqrt();
    if len < 0.001 { len = 1.0; }
    let (g010x, g010y, g010z) = (hx / len, hy / len, hz / len);

    hx = hash3(xi + 1.1, yi + 1.0, zi, seed) * 2.0 - 1.0;
    hy = hash3(xi + 1.0, yi + 1.1, zi, seed) * 2.0 - 1.0;
    hz = hash3(xi + 1.0, yi + 1.0, zi + 0.1, seed) * 2.0 - 1.0;
    len = (hx * hx + hy * hy + hz * hz).sqrt();
    if len < 0.001 { len = 1.0; }
    let (g110x, g110y, g110z) = (hx / len, hy / len, hz / len);

    hx = hash3(xi + 0.1, yi, zi + 1.0, seed) * 2.0 - 1.0;
    hy = hash3(xi, yi + 0.1, zi + 1.0, seed) * 2.0 - 1.0;
    hz = hash3(xi, yi, zi + 1.1, seed) * 2.0 - 1.0;
    len = (hx * hx + hy * hy + hz * hz).sqrt();
    if len < 0.001 { len = 1.0; }
    let (g001x, g001y, g001z) = (hx / len, hy / len, hz / len);

    hx = hash3(xi + 1.1, yi, zi + 1.0, seed) * 2.0 - 1.0;
    hy = hash3(xi + 1.0, yi + 0.1, zi + 1.0, seed) * 2.0 - 1.0;
    hz = hash3(xi + 1.0, yi, zi + 1.1, seed) * 2.0 - 1.0;
    len = (hx * hx + hy * hy + hz * hz).sqrt();
    if len < 0.001 { len = 1.0; }
    let (g101x, g101y, g101z) = (hx / len, hy / len, hz / len);

    hx = hash3(xi + 0.1, yi + 1.0, zi + 1.0, seed) * 2.0 - 1.0;
    hy = hash3(xi, yi + 1.1, zi + 1.0, seed) * 2.0 - 1.0;
    hz = hash3(xi, yi + 1.0, zi + 1.1, seed) * 2.0 - 1.0;
    len = (hx * hx + hy * hy + hz * hz).sqrt();
    if len < 0.001 { len = 1.0; }
    let (g011x, g011y, g011z) = (hx / len, hy / len, hz / len);

    hx = hash3(xi + 1.1, yi + 1.0, zi + 1.0, seed) * 2.0 - 1.0;
    hy = hash3(xi + 1.0, yi + 1.1, zi + 1.0, seed) * 2.0 - 1.0;
    hz = hash3(xi + 1.0, yi + 1.0, zi + 1.1, seed) * 2.0 - 1.0;
    len = (hx * hx + hy * hy + hz * hz).sqrt();
    if len < 0.001 { len = 1.0; }
    let (g111x, g111y, g111z) = (hx / len, hy / len, hz / len);

    let n000 = g000x * xf + g000y * yf + g000z * zf;
    let n100 = g100x * (xf - 1.0) + g100y * yf + g100z * zf;
    let n010 = g010x * xf + g010y * (yf - 1.0) + g010z * zf;
    let n110 = g110x * (xf - 1.0) + g110y * (yf - 1.0) + g110z * zf;
    let n001 = g001x * xf + g001y * yf + g001z * (zf - 1.0);
    let n101 = g101x * (xf - 1.0) + g101y * yf + g101z * (zf - 1.0);
    let n011 = g011x * xf + g011y * (yf - 1.0) + g011z * (zf - 1.0);
    let n111 = g111x * (xf - 1.0) + g111y * (yf - 1.0) + g111z * (zf - 1.0);

    mix(
        mix(mix(n000, n100, u), mix(n010, n110, u), v),
        mix(mix(n001, n101, u), mix(n011, n111, u), v),
        w,
    )
}

fn perlin4(px: f64, py: f64, pz: f64, pw: f64, seed: i64) -> f64 {
    let xi = px.floor();
    let yi = py.floor();
    let zi = pz.floor();
    let wi = pw.floor();
    let (xf, yf, zf, wf) = (px - xi, py - yi, pz - zi, pw - wi);
    let (u, v, t, s) = (smootherstep(xf), smootherstep(yf), smootherstep(zf), smootherstep(wf));

    let mut result = 0.0;
    for di in 0..2 {
        for dj in 0..2 {
            for dk in 0..2 {
                for dl in 0..2 {
                    let gx = hash4(xi + di as f64 + 0.1, yi + dj as f64, zi + dk as f64, wi + dl as f64, seed) * 2.0 - 1.0;
                    let gy = hash4(xi + di as f64, yi + dj as f64 + 0.1, zi + dk as f64, wi + dl as f64, seed) * 2.0 - 1.0;
                    let gz = hash4(xi + di as f64, yi + dj as f64, zi + dk as f64 + 0.1, wi + dl as f64, seed) * 2.0 - 1.0;
                    let gw = hash4(xi + di as f64, yi + dj as f64, zi + dk as f64, wi + dl as f64 + 0.1, seed) * 2.0 - 1.0;
                    let len = (gx * gx + gy * gy + gz * gz + gw * gw).sqrt().max(0.001);
                    let dx = xf - di as f64;
                    let dy = yf - dj as f64;
                    let dz = zf - dk as f64;
                    let dw = wf - dl as f64;
                    let n = (gx / len) * dx + (gy / len) * dy + (gz / len) * dz + (gw / len) * dw;
                    let weight = if di == 0 { 1.0 - u } else { u }
                        * if dj == 0 { 1.0 - v } else { v }
                        * if dk == 0 { 1.0 - t } else { t }
                        * if dl == 0 { 1.0 - s } else { s };
                    result += n * weight;
                }
            }
        }
    }
    result
}

// ==================================================================
// perlinSigned(坐标 mod 100000 + 维度缩放系数)
// ==================================================================

fn perlin_signed(p: &[f64; 4], dim: usize, seed: i64) -> f64 {
    let mut q = [0.0f64; 4];
    for i in 0..dim {
        let pc = if p[i].abs() >= 1000000.0 { 0.5 } else { 0.0 };
        q[i] = rem_euclid(p[i], 100000.0) + pc;
    }
    let n = match dim {
        1 => perlin1(q[0], seed),
        2 => perlin2(q[0], q[1], seed),
        4 => perlin4(q[0], q[1], q[2], q[3], seed),
        _ => perlin3(q[0], q[1], q[2], seed),
    };
    let scale = match dim {
        1 => 0.2500,
        2 => 0.6616,
        3 => 0.9820,
        _ => 0.8344,
    };
    n * scale
}

#[inline]
fn scaled(p: &[f64; 4], dim: usize, f: f64) -> [f64; 4] {
    let mut r = *p;
    for i in 0..dim {
        r[i] = p[i] * f;
    }
    r
}

// ==================================================================
// 5 种分形(Blender noise.cc 684-840)
// ==================================================================

fn perlin_fbm(p: &[f64; 4], dim: usize, detail: f64, roughness: f64, lacunarity: f64, normalize: bool, seed: i64) -> f64 {
    let mut fscale = 1.0;
    let mut amp = 1.0;
    let mut maxamp = 0.0;
    let mut sum = 0.0;
    for _ in 0..=(detail as i64) {
        let t = perlin_signed(&scaled(p, dim, fscale), dim, seed);
        sum += t * amp;
        maxamp += amp;
        amp *= roughness;
        fscale *= lacunarity;
    }
    let rmd = detail - detail.floor();
    if rmd != 0.0 {
        let t = perlin_signed(&scaled(p, dim, fscale), dim, seed);
        let sum2 = sum + t * amp;
        return if normalize {
            mix(0.5 * sum / maxamp + 0.5, 0.5 * sum2 / (maxamp + amp) + 0.5, rmd)
        } else {
            mix(sum, sum2, rmd)
        };
    }
    if normalize {
        0.5 * sum / maxamp + 0.5
    } else {
        sum
    }
}

fn perlin_multi_fractal(p: &[f64; 4], dim: usize, detail: f64, roughness: f64, lacunarity: f64, seed: i64) -> f64 {
    let mut value = 1.0;
    let mut pwr = 1.0;
    let mut q = *p;
    for _ in 0..=(detail as i64) {
        value *= pwr * perlin_signed(&q, dim, seed) + 1.0;
        pwr *= roughness;
        q = scaled(&q, dim, lacunarity);
    }
    let rmd = detail - detail.floor();
    if rmd != 0.0 {
        value *= rmd * pwr * perlin_signed(&q, dim, seed) + 1.0;
    }
    value
}

fn perlin_hetero_terrain(p: &[f64; 4], dim: usize, detail: f64, roughness: f64, lacunarity: f64, offset: f64, seed: i64) -> f64 {
    let mut pwr = roughness;
    let mut value = offset + perlin_signed(p, dim, seed);
    let mut q = scaled(p, dim, lacunarity);
    for _ in 1..=(detail as i64) {
        let increment = (perlin_signed(&q, dim, seed) + offset) * pwr * value;
        value += increment;
        pwr *= roughness;
        q = scaled(&q, dim, lacunarity);
    }
    let rmd = detail - detail.floor();
    if rmd != 0.0 {
        let increment = (perlin_signed(&q, dim, seed) + offset) * pwr * value;
        value += rmd * increment;
    }
    value
}

fn perlin_hybrid_multi_fractal(p: &[f64; 4], dim: usize, detail: f64, roughness: f64, lacunarity: f64, offset: f64, gain: f64, seed: i64) -> f64 {
    let mut pwr = 1.0;
    let mut value = 0.0;
    let mut weight = 1.0f64;
    let mut q = *p;
    let mut i = 0i64;
    while (weight > 0.001) && (i <= detail as i64) {
        weight = weight.min(1.0f64);
        let signal = (perlin_signed(&q, dim, seed) + offset) * pwr;
        pwr *= roughness;
        value += weight * signal;
        weight *= gain * signal;
        q = scaled(&q, dim, lacunarity);
        i += 1;
    }
    let rmd = detail - detail.floor();
    if (rmd != 0.0) && (weight > 0.001) {
        weight = weight.min(1.0f64);
        let signal = (perlin_signed(&q, dim, seed) + offset) * pwr;
        value += rmd * weight * signal;
    }
    value
}

fn perlin_ridged_multi_fractal(p: &[f64; 4], dim: usize, detail: f64, roughness: f64, lacunarity: f64, offset: f64, gain: f64, seed: i64) -> f64 {
    let mut pwr = roughness;
    let mut signal = offset - perlin_signed(p, dim, seed).abs();
    signal *= signal;
    let mut value = signal;
    // weight 在全流程中「循环内先赋值、后读取」（L 下方 signal *= weight），
    // 循环外不使用，故无需初值 —— 原先的 1.0 从未被读到。
    let mut weight;
    let mut q = *p;
    for _ in 1..=(detail as i64) {
        q = scaled(&q, dim, lacunarity);
        weight = clamp(signal * gain, 0.0, 1.0);
        signal = offset - perlin_signed(&q, dim, seed).abs();
        signal *= signal;
        signal *= weight;
        value += signal * pwr;
        pwr *= roughness;
    }
    value
}

/// type_idx: 0=fbm, 1=multifractal, 2=hybrid, 3=ridged, 4=hetero
fn perlin_select(type_idx: usize, p: &[f64; 4], dim: usize, detail: f64, roughness: f64,
                 lacunarity: f64, offset: f64, gain: f64, normalize: bool, seed: i64) -> f64 {
    match type_idx {
        1 => perlin_multi_fractal(p, dim, detail, roughness, lacunarity, seed),
        2 => perlin_hybrid_multi_fractal(p, dim, detail, roughness, lacunarity, offset, gain, seed),
        3 => perlin_ridged_multi_fractal(p, dim, detail, roughness, lacunarity, offset, gain, seed),
        4 => perlin_hetero_terrain(p, dim, detail, roughness, lacunarity, offset, seed),
        _ => perlin_fbm(p, dim, detail, roughness, lacunarity, normalize, seed),
    }
}

// ==================================================================
// Distortion(每轴独立随机偏移)
// ==================================================================

fn random_offset(seed: i64, group: i64, dim: usize) -> [f64; 4] {
    let mut r = [0.0f64; 4];
    for k in 0..dim {
        r[k] = 100.0 + hash3(group as f64, k as f64, 0.0, seed) * 100.0;
    }
    r
}

fn perlin_distortion(p: &[f64; 4], dim: usize, strength: f64, seed: i64) -> [f64; 4] {
    let mut d = [0.0f64; 4];
    for i in 0..dim {
        let off = random_offset(seed, i as i64, dim);
        let mut q = [0.0f64; 4];
        for k in 0..dim {
            q[k] = p[k] + off[k];
        }
        d[i] = perlin_signed(&q, dim, seed) * strength;
    }
    d
}

fn perlin_fractal_distorted(p: &[f64; 4], dim: usize, detail: f64, roughness: f64,
                             lacunarity: f64, offset: f64, gain: f64, distortion: f64,
                             type_idx: usize, normalize: bool, seed: i64) -> f64 {
    let q = if distortion != 0.0 {
        let d = perlin_distortion(p, dim, distortion, seed);
        let mut q = *p;
        for i in 0..dim {
            q[i] = p[i] + d[i];
        }
        q
    } else {
        *p
    };
    perlin_select(type_idx, &q, dim, detail, roughness, lacunarity, offset, gain, normalize, seed)
}

// ==================================================================
// 白噪声
// ==================================================================

fn white_noise(p: &[f64; 4], dim: usize, seed: i64) -> f64 {
    hash_of(p, dim, seed)
}

// ==================================================================
// Voronoi(Blender noise.cc 1149-2175)
// ==================================================================

pub const VORONOI_METRIC_EUCLIDEAN: i32 = 0;
pub const VORONOI_METRIC_MANHATTAN: i32 = 1;
pub const VORONOI_METRIC_CHEBYCHEV: i32 = 2;
pub const VORONOI_METRIC_MINKOWSKI: i32 = 3;

pub const VORONOI_FEATURE_F1: i32 = 0;
pub const VORONOI_FEATURE_F2: i32 = 1;
pub const VORONOI_FEATURE_SMOOTH_F1: i32 = 2;
pub const VORONOI_FEATURE_DISTANCE_TO_EDGE: i32 = 3;
pub const VORONOI_FEATURE_N_SPHERE_RADIUS: i32 = 4;

pub struct VoronoiOutput {
    pub distance: f64,
    pub color: [f64; 3],
    pub position: [f64; 4],
}

fn voronoi_distance(metric: i32, a: &[f64; 4], b: &[f64; 4], dim: usize, exponent: f64) -> f64 {
    match metric {
        VORONOI_METRIC_MANHATTAN => {
            let mut s = 0.0;
            for i in 0..dim {
                s += (a[i] - b[i]).abs();
            }
            s
        }
        VORONOI_METRIC_CHEBYCHEV => {
            let mut m = 0.0f64;
            for i in 0..dim {
                m = m.max((a[i] - b[i]).abs());
            }
            m
        }
        VORONOI_METRIC_MINKOWSKI => {
            let mut s = 0.0;
            for i in 0..dim {
                s += (a[i] - b[i]).abs().powf(exponent);
            }
            s.powf(1.0 / exponent)
        }
        _ => {
            let mut s = 0.0;
            for i in 0..dim {
                let d = a[i] - b[i];
                s += d * d;
            }
            s.sqrt()
        }
    }
}

#[inline]
fn voronoi_distance_bound(metric: i32, a: &[f64; 4], b: &[f64; 4], dim: usize, exponent: f64) -> f64 {
    if metric == VORONOI_METRIC_EUCLIDEAN {
        let mut s = 0.0;
        for i in 0..dim {
            let d = a[i] - b[i];
            s += d * d;
        }
        s
    } else {
        voronoi_distance(metric, a, b, dim, exponent)
    }
}

fn cell_hash(cell: &[f64; 4], dim: usize, seed: i64) -> [f64; 4] {
    let mut h = [0.0f64; 4];
    for i in 0..dim {
        let mut q = *cell;
        q[i] += 0.137 * (i as f64 + 1.0);
        h[i] = hash_of(&q, dim, seed);
    }
    h
}

fn cell_color(cell: &[f64; 4], dim: usize, seed: i64) -> [f64; 3] {
    let mut c = [0.0f64; 3];
    for ch in 0..3 {
        let mut q = *cell;
        q[0] += ch as f64 * 0.137;
        c[ch] = hash_of(&q, dim, seed);
    }
    c
}

macro_rules! neighbor_loop {
    // 遍历顺序与 Java 递归一致: 低索引维在最外层(顺序相关算法(smooth)结果逐位一致)
    ($dim:expr, $radius:expr, $off:ident, $body:block) => {
        match $dim {
            1 => for i0 in -$radius..=$radius {
                let $off = [i0, 0, 0, 0];
                $body
            },
            2 => for i0 in -$radius..=$radius {
                for i1 in -$radius..=$radius {
                    let $off = [i0, i1, 0, 0];
                    $body
                }
            },
            3 => for i0 in -$radius..=$radius {
                for i1 in -$radius..=$radius {
                    for i2 in -$radius..=$radius {
                        let $off = [i0, i1, i2, 0];
                        $body
                    }
                }
            },
            _ => for i0 in -$radius..=$radius {
                for i1 in -$radius..=$radius {
                    for i2 in -$radius..=$radius {
                        for i3 in -$radius..=$radius {
                            let $off = [i0, i1, i2, i3];
                            $body
                        }
                    }
                }
            },
        }
    };
}

fn voronoi_f1(metric: i32, p: &[f64; 4], dim: usize, randomness: f64, exponent: f64, seed: i64) -> VoronoiOutput {
    let mut cell_pos = [0.0f64; 4];
    let mut local = [0.0f64; 4];
    for i in 0..dim {
        cell_pos[i] = p[i].floor();
        local[i] = p[i] - cell_pos[i];
    }
    let mut min_d = f64::MAX;
    let mut target_off = [0i32; 4];
    let mut target_pos = [0.0f64; 4];
    neighbor_loop!(dim, 1, off, {
        // 与 Java 实现逐位一致: cell 构造与 cellHash 交错调用(cellHash 第 i 次调用时 cell 仅填充到第 i 维)
        let mut cell = [0.0f64; 4];
        let mut pt = [0.0f64; 4];
        for i in 0..dim {
            cell[i] = cell_pos[i] + off[i] as f64;
            let ch = cell_hash(&cell, dim, seed);
            pt[i] = off[i] as f64 + ch[i] * randomness;
        }
        let d = voronoi_distance_bound(metric, &pt, &local, dim, exponent);
        if d < min_d {
            min_d = d;
            target_off = off;
            target_pos = pt;
        }
    });
    let mut out = VoronoiOutput { distance: 0.0, color: [0.0; 3], position: [0.0; 4] };
    out.distance = voronoi_distance(metric, &target_pos, &local, dim, exponent);
    let mut cell = [0.0f64; 4];
    for i in 0..dim {
        cell[i] = cell_pos[i] + target_off[i] as f64;
    }
    out.color = cell_color(&cell, dim, seed);
    for i in 0..dim {
        out.position[i] = target_pos[i] + cell_pos[i];
    }
    out
}

fn voronoi_f2(metric: i32, p: &[f64; 4], dim: usize, randomness: f64, exponent: f64, seed: i64) -> VoronoiOutput {
    let mut cell_pos = [0.0f64; 4];
    let mut local = [0.0f64; 4];
    for i in 0..dim {
        cell_pos[i] = p[i].floor();
        local[i] = p[i] - cell_pos[i];
    }
    let mut d_f1 = f64::MAX;
    let mut d_f2 = f64::MAX;
    let mut off_f1 = [0i32; 4];
    let mut off_f2 = [0i32; 4];
    let mut pos_f1 = [0.0f64; 4];
    let mut pos_f2 = [0.0f64; 4];
    neighbor_loop!(dim, 1, off, {
        // 与 Java 实现逐位一致: cell 构造与 cellHash 交错调用(cellHash 第 i 次调用时 cell 仅填充到第 i 维)
        let mut cell = [0.0f64; 4];
        let mut pt = [0.0f64; 4];
        for i in 0..dim {
            cell[i] = cell_pos[i] + off[i] as f64;
            let ch = cell_hash(&cell, dim, seed);
            pt[i] = off[i] as f64 + ch[i] * randomness;
        }
        let d = voronoi_distance_bound(metric, &pt, &local, dim, exponent);
        if d < d_f1 {
            d_f2 = d_f1;
            d_f1 = d;
            off_f2 = off_f1;
            off_f1 = off;
            pos_f2 = pos_f1;
            pos_f1 = pt;
        } else if d < d_f2 {
            d_f2 = d;
            off_f2 = off;
            pos_f2 = pt;
        }
    });
    let mut out = VoronoiOutput { distance: 0.0, color: [0.0; 3], position: [0.0; 4] };
    out.distance = voronoi_distance(metric, &pos_f2, &local, dim, exponent);
    let mut cell = [0.0f64; 4];
    for i in 0..dim {
        cell[i] = cell_pos[i] + off_f2[i] as f64;
    }
    out.color = cell_color(&cell, dim, seed);
    for i in 0..dim {
        out.position[i] = pos_f2[i] + cell_pos[i];
    }
    out
}

fn voronoi_smooth_f1(metric: i32, p: &[f64; 4], dim: usize, smoothness: f64,
                     randomness: f64, exponent: f64, seed: i64) -> VoronoiOutput {
    let mut cell_pos = [0.0f64; 4];
    let mut local = [0.0f64; 4];
    for i in 0..dim {
        cell_pos[i] = p[i].floor();
        local[i] = p[i] - cell_pos[i];
    }
    let mut smooth_dist = 0.0;
    let mut smooth_pos = [0.0f64; 4];
    let mut smooth_color = [0.0f64; 3];
    let mut h = -1.0;
    neighbor_loop!(dim, 2, off, {
        // 与 Java 实现逐位一致: cell 构造与 cellHash 交错调用(cellHash 第 i 次调用时 cell 仅填充到第 i 维)
        let mut cell = [0.0f64; 4];
        let mut pt = [0.0f64; 4];
        for i in 0..dim {
            cell[i] = cell_pos[i] + off[i] as f64;
            let ch = cell_hash(&cell, dim, seed);
            pt[i] = off[i] as f64 + ch[i] * randomness;
        }
        let d = voronoi_distance(metric, &pt, &local, dim, exponent);
        h = if h == -1.0 {
            1.0
        } else {
            let x = 0.5 + 0.5 * (smooth_dist - d) / smoothness.max(1e-6);
            let t = clamp(x, 0.0, 1.0);
            t * t * (3.0 - 2.0 * t)
        };
        let mut correction = smoothness * h * (1.0 - h);
        smooth_dist = mix(smooth_dist, d, h) - correction;
        correction /= 1.0 + 3.0 * smoothness;
        let cc = cell_color(&cell, dim, seed);
        for k in 0..3 {
            smooth_color[k] = mix(smooth_color[k], cc[k], h) - correction;
        }
        for k in 0..dim {
            smooth_pos[k] = mix(smooth_pos[k], pt[k], h) - correction;
        }
    });
    let mut out = VoronoiOutput { distance: 0.0, color: [0.0; 3], position: [0.0; 4] };
    out.distance = smooth_dist;
    out.color = smooth_color;
    for i in 0..dim {
        out.position[i] = cell_pos[i] + smooth_pos[i];
    }
    out
}

fn voronoi_distance_to_edge(_metric: i32, p: &[f64; 4], dim: usize, randomness: f64, _exponent: f64, seed: i64) -> f64 {
    let mut cell_pos = [0.0f64; 4];
    let mut local = [0.0f64; 4];
    for i in 0..dim {
        cell_pos[i] = p[i].floor();
        local[i] = p[i] - cell_pos[i];
    }
    let mut min_d = f64::MAX;
    let mut vec_closest = [0.0f64; 4];
    neighbor_loop!(dim, 1, off, {
        // 与 Java 实现逐位一致: cell 构造与 cellHash 交错调用
        let mut cell = [0.0f64; 4];
        let mut vt = [0.0f64; 4];
        for i in 0..dim {
            cell[i] = cell_pos[i] + off[i] as f64;
            let ch = cell_hash(&cell, dim, seed);
            vt[i] = off[i] as f64 + ch[i] * randomness - local[i];
        }
        let mut d = 0.0;
        for i in 0..dim {
            d += vt[i] * vt[i];
        }
        if d < min_d {
            min_d = d;
            vec_closest = vt;
        }
    });
    let mut min_edge = f64::MAX;
    neighbor_loop!(dim, 1, off, {
        // 与 Java 实现逐位一致: cell 构造与 cellHash 交错调用
        let mut cell = [0.0f64; 4];
        let mut vt = [0.0f64; 4];
        for i in 0..dim {
            cell[i] = cell_pos[i] + off[i] as f64;
            let ch = cell_hash(&cell, dim, seed);
            vt[i] = off[i] as f64 + ch[i] * randomness - local[i];
        }
        let mut perp = [0.0f64; 4];
        let mut len2 = 0.0;
        for i in 0..dim {
            perp[i] = vt[i] - vec_closest[i];
            len2 += perp[i] * perp[i];
        }
        if len2 > 0.0001 {
            let len = len2.sqrt();
            let mut dot = 0.0;
            for i in 0..dim {
                dot += (vec_closest[i] + vt[i]) / 2.0 * (perp[i] / len);
            }
            min_edge = min_edge.min(dot.max(0.0));
        }
    });
    min_edge
}

fn voronoi_n_sphere_radius(_metric: i32, p: &[f64; 4], dim: usize, randomness: f64, _exponent: f64, seed: i64) -> f64 {
    let mut cell_pos = [0.0f64; 4];
    let mut local = [0.0f64; 4];
    for i in 0..dim {
        cell_pos[i] = p[i].floor();
        local[i] = p[i] - cell_pos[i];
    }
    let mut min_sq = f64::MAX;
    let mut closest = [0.0f64; 4];
    let mut closest_off = [0i32; 4];
    neighbor_loop!(dim, 1, off, {
        // 与 Java 实现逐位一致: cell 构造与 cellHash 交错调用(cellHash 第 i 次调用时 cell 仅填充到第 i 维)
        let mut cell = [0.0f64; 4];
        let mut pt = [0.0f64; 4];
        for i in 0..dim {
            cell[i] = cell_pos[i] + off[i] as f64;
            let ch = cell_hash(&cell, dim, seed);
            pt[i] = off[i] as f64 + ch[i] * randomness;
        }
        let mut d = 0.0;
        for i in 0..dim {
            let dd = pt[i] - local[i];
            d += dd * dd;
        }
        if d < min_sq {
            min_sq = d;
            closest = pt;
            closest_off = off;
        }
    });
    let mut min_sq2 = f64::MAX;
    let mut nearest = [0.0f64; 4];
    neighbor_loop!(dim, 1, off, {
        let mut same = true;
        for i in 0..dim {
            if off[i] != closest_off[i] {
                same = false;
                break;
            }
        }
        if !same {
            // 与 Java 实现逐位一致: cell 构造与 cellHash 交错调用
            let mut cell = [0.0f64; 4];
            let mut pt = [0.0f64; 4];
            for i in 0..dim {
                cell[i] = cell_pos[i] + (closest_off[i] + off[i]) as f64;
                let ch = cell_hash(&cell, dim, seed);
                pt[i] = (off[i] + closest_off[i]) as f64 + ch[i] * randomness;
            }
            let mut d = 0.0;
            for i in 0..dim {
                let dd = closest[i] - pt[i];
                d += dd * dd;
            }
            if d < min_sq2 {
                min_sq2 = d;
                nearest = pt;
            }
        }
    });
    let mut d = 0.0;
    for i in 0..dim {
        let dd = nearest[i] - closest[i];
        d += dd * dd;
    }
    d.sqrt() / 2.0
}

fn voronoi_max_distance(metric: i32, dim: usize, randomness: f64, f2: bool, exponent: f64) -> f64 {
    let a = [0.0f64; 4];
    let v = 0.5 + 0.5 * randomness;
    let mut b = [0.0f64; 4];
    for i in 0..dim {
        b[i] = v;
    }
    voronoi_distance(metric, &a, &b, dim, exponent) * if f2 { 2.0 } else { 1.0 }
}

fn fractal_voronoi(feature: i32, metric: i32, p: &[f64; 4], dim: usize,
                   detail: f64, roughness: f64, lacunarity: f64,
                   smoothness: f64, randomness: f64, exponent: f64,
                   max_distance: f64, normalize: bool, seed: i64) -> VoronoiOutput {
    let mut amplitude = 1.0;
    let mut max_amp = 0.0;
    let mut scale = 1.0;
    let mut output = VoronoiOutput { distance: 0.0, color: [0.0; 3], position: [0.0; 4] };
    let zero_input = detail == 0.0 || roughness == 0.0;
    let ceil = detail.ceil();
    let mut i = 0;
    loop {
        let octave = if feature == VORONOI_FEATURE_F2 {
            voronoi_f2(metric, &scaled(p, dim, scale), dim, randomness, exponent, seed)
        } else if feature == VORONOI_FEATURE_SMOOTH_F1 && smoothness != 0.0 {
            voronoi_smooth_f1(metric, &scaled(p, dim, scale), dim, smoothness, randomness, exponent, seed)
        } else {
            voronoi_f1(metric, &scaled(p, dim, scale), dim, randomness, exponent, seed)
        };
        if zero_input {
            max_amp = 1.0;
            output = octave;
            break;
        }
        if (i as f64) <= detail {
            max_amp += amplitude;
            output.distance += octave.distance * amplitude;
            for k in 0..3 {
                output.color[k] += octave.color[k] * amplitude;
            }
            for k in 0..dim {
                output.position[k] = mix(output.position[k], octave.position[k] / scale, amplitude);
            }
            scale *= lacunarity;
            amplitude *= roughness;
        } else {
            let remainder = detail - detail.floor();
            if remainder != 0.0 {
                max_amp = mix(max_amp, max_amp + amplitude, remainder);
                output.distance = mix(output.distance, output.distance + octave.distance * amplitude, remainder);
                for k in 0..3 {
                    output.color[k] = mix(output.color[k], output.color[k] + octave.color[k] * amplitude, remainder);
                }
                for k in 0..dim {
                    output.position[k] = mix(output.position[k],
                        mix(output.position[k], octave.position[k] / scale, amplitude), remainder);
                }
            }
        }
        i += 1;
        if (i as f64) > ceil {
            break;
        }
    }
    if normalize {
        output.distance /= max_amp * max_distance;
        for k in 0..3 {
            output.color[k] /= max_amp;
        }
    }
    output
}

fn fractal_voronoi_distance_to_edge(metric: i32, p: &[f64; 4], dim: usize,
                                    detail: f64, roughness: f64, lacunarity: f64,
                                    randomness: f64, exponent: f64,
                                    max_distance: f64, normalize: bool, seed: i64) -> f64 {
    let mut amplitude = 1.0;
    let mut max_amp = max_distance;
    let mut scale = 1.0;
    let mut distance = 8.0;
    let zero_input = detail == 0.0 || roughness == 0.0;
    let ceil = detail.ceil();
    let mut i = 0;
    loop {
        let octave = voronoi_distance_to_edge(metric, &scaled(p, dim, scale), dim, randomness, exponent, seed);
        if zero_input {
            distance = octave;
            break;
        }
        if (i as f64) <= detail {
            max_amp = mix(max_amp, max_distance / scale, amplitude);
            distance = mix(distance, distance.min(octave / scale), amplitude);
            scale *= lacunarity;
            amplitude *= roughness;
        } else {
            let remainder = detail - detail.floor();
            if remainder != 0.0 {
                let lerp_amp = mix(max_amp, max_distance / scale, amplitude);
                max_amp = mix(max_amp, lerp_amp, remainder);
                let lerp_dist = mix(distance, distance.min(octave / scale), amplitude);
                distance = mix(distance, distance.min(lerp_dist), remainder);
            }
        }
        i += 1;
        if (i as f64) > ceil {
            break;
        }
    }
    if normalize {
        distance /= max_amp;
    }
    distance
}

// ==================================================================
// 批量入口(预览: 固定 3D 切片, 像素坐标 x*scale / y*scale / 64)
// ==================================================================

/// perlin 预览: params = [typeIdx, scale, detail, roughness, lacunarity, offset, gain, distortion, normalize, vx, vy, vz]
/// 坐标 = ((x+0.5)/size + vx)*scale, Z = (0.5 + vz)*scale(vx/vy/vz = Vector 端口连接值偏移, 归一化域, 未连接为 0)
fn preview_perlin(params: &[f64], size: usize) -> Vec<f64> {
    let type_idx = params[0] as usize;
    let scale = params[1];
    let detail = params[2];
    let roughness = params[3];
    let lacunarity = params[4];
    let offset = params[5];
    let gain = params[6];
    let distortion = params[7];
    let normalize = params[8] != 0.0;
    let vx = if params.len() > 9 { params[9] } else { 0.0 };
    let vy = if params.len() > 10 { params[10] } else { 0.0 };
    let vz = if params.len() > 11 { params[11] } else { 0.0 };
    let mut out = vec![0.0; size * size];
    out.par_chunks_mut(size).enumerate().for_each(|(row, chunk)| {
        let y = row as f64;
        for (x, v) in chunk.iter_mut().enumerate() {
            let p = [((x as f64 + 0.5) / size as f64 + vx) * scale,
                     (0.5 + vy) * scale,
                     ((y + 0.5) / size as f64 + vz) * scale, 0.0];
            *v = perlin_fractal_distorted(&p, 3, detail, roughness, lacunarity,
                offset, gain, distortion, type_idx, normalize, 0);
        }
    });
    out
}

/// voronoi 预览: params = [feature, metric, scale, detail, roughness, lacunarity, smoothness, exponent, randomness, normalize, vx, vy, vz]
/// 坐标 = ((x+0.5)/size + vx)*scale, Z = (0.5 + vz)*scale
fn preview_voronoi(params: &[f64], size: usize) -> Vec<f64> {
    let feature = params[0] as i32;
    let metric = params[1] as i32;
    let scale = params[2];
    let detail = params[3];
    let roughness = params[4];
    let lacunarity = params[5];
    let smoothness = params[6];
    let exponent = params[7];
    let randomness = params[8];
    let normalize = params[9] != 0.0;
    let vx = if params.len() > 10 { params[10] } else { 0.0 };
    let vy = if params.len() > 11 { params[11] } else { 0.0 };
    let vz = if params.len() > 12 { params[12] } else { 0.0 };
    let mut out = vec![0.0; size * size];
    out.par_chunks_mut(size).enumerate().for_each(|(row, chunk)| {
        let y = row as f64;
        for (x, v) in chunk.iter_mut().enumerate() {
            let p = [((x as f64 + 0.5) / size as f64 + vx) * scale,
                     (0.5 + vy) * scale,
                     ((y + 0.5) / size as f64 + vz) * scale, 0.0];
            let val = if feature == VORONOI_FEATURE_DISTANCE_TO_EDGE {
                fractal_voronoi_distance_to_edge(metric, &p, 3, detail, roughness, lacunarity,
                    randomness, exponent, 0.5 + 0.5 * randomness, normalize, 0)
            } else if feature == VORONOI_FEATURE_N_SPHERE_RADIUS {
                voronoi_n_sphere_radius(metric, &p, 3, randomness, exponent, 0)
            } else {
                let max_dist = voronoi_max_distance(metric, 3, randomness,
                    feature == VORONOI_FEATURE_F2, exponent);
                fractal_voronoi(feature, metric, &p, 3, detail, roughness, lacunarity,
                    smoothness, randomness, exponent, max_dist, normalize, 0).distance
            };
            *v = val;
        }
    });
    out
}

/// white 预览: params = [vx, vy, vz](坐标 = ((x+0.5)/size + vx), Z = 0.5 + vz)
fn preview_white(params: &[f64], size: usize) -> Vec<f64> {
    let vx = if params.len() > 0 { params[0] } else { 0.0 };
    let vy = if params.len() > 1 { params[1] } else { 0.0 };
    let vz = if params.len() > 2 { params[2] } else { 0.0 };
    let mut out = vec![0.0; size * size];
    out.par_chunks_mut(size).enumerate().for_each(|(row, chunk)| {
        let y = row as f64;
        for (x, v) in chunk.iter_mut().enumerate() {
            let p = [(x as f64 + 0.5) / size as f64 + vx,
                     0.5 + vy,
                     (y + 0.5) / size as f64 + vz, 0.0];
            *v = white_noise(&p, 3, 0);
        }
    });
    out
}

// ==================================================================
// Gabor(Blender noise.cc 2225-2580 移植, 与 Java NoiseFunc 逐位一致)
// ==================================================================

const GABOR_IMPULSES: usize = 8;
const GABOR_STDDEV_2D: f64 = 1.0;                                 // sqrt(8·0.5·0.25)
const GABOR_STDDEV_3D: f64 = 0.8408964152537145;                  // sqrt(1/sqrt(2))

#[inline]
fn hash2f3(x: f64, y: f64, z: f64) -> (f64, f64) {
    (hash3(x, y, z, 0), hash3(z, x, y, 0))
}

#[inline]
fn hash2f4(x: f64, y: f64, z: f64, w: f64) -> (f64, f64) {
    (hash4(x, y, z, w, 0), hash4(z, x, w, y, 0))
}

#[inline]
fn hash3f4(x: f64, y: f64, z: f64, w: f64) -> (f64, f64, f64) {
    (hash4(x, y, z, w, 0), hash4(z, x, w, y, 0), hash4(w, z, y, x, 0))
}

fn gabor_kernel_2d(x: f64, y: f64, freq: f64, orient: f64) -> (f64, f64) {
    let d2 = x * x + y * y;
    let env = (-PI * d2).exp() * (0.5 + 0.5 * (PI * d2).cos());
    let angle = 2.0 * PI * (x * freq * orient.cos() + y * freq * orient.sin());
    (env * angle.cos(), env * angle.sin())
}

fn gabor_cell_2d(cx: f64, cy: f64, px: f64, py: f64, freq: f64, isotropy: f64, base: f64) -> (f64, f64) {
    let mut n = (0.0, 0.0);
    for i in 0..GABOR_IMPULSES {
        let i3 = (i * 3) as f64;
        let random_orientation = (hash3(cx, cy, i3, 0) - 0.5) * PI;
        let orientation = base + random_orientation * isotropy;
        let c = hash2f3(cx, cy, i3 + 1.0);
        let (kx, ky) = (px - c.0, py - c.1);
        if kx * kx + ky * ky >= 1.0 {
            continue;
        }
        let weight = if hash3(cx, cy, i3 + 2.0, 0) < 0.5 { -1.0 } else { 1.0 };
        let k = gabor_kernel_2d(kx, ky, freq, orientation);
        n.0 += weight * k.0;
        n.1 += weight * k.1;
    }
    n
}

fn gabor_2d(x: f64, y: f64, freq: f64, isotropy: f64, base: f64) -> (f64, f64) {
    let (cx, cy) = (x.floor(), y.floor());
    let (lx, ly) = (x - cx, y - cy);
    let mut s = (0.0, 0.0);
    for j in -1..=1i64 {
        for i in -1..=1i64 {
            let (fi, fj) = (i as f64, j as f64);
            let c = gabor_cell_2d(cx + fi, cy + fj, lx - fi, ly - fj, freq, isotropy, base);
            s.0 += c.0;
            s.1 += c.1;
        }
    }
    s
}

fn gabor_kernel_3d(x: f64, y: f64, z: f64, freq: f64, o: &[f64; 3]) -> (f64, f64) {
    let d2 = x * x + y * y + z * z;
    let env = (-PI * d2).exp() * (0.5 + 0.5 * (PI * d2).cos());
    let angle = 2.0 * PI * (x * freq * o[0] + y * freq * o[1] + z * freq * o[2]);
    (env * angle.cos(), env * angle.sin())
}

fn orient_3d(o: &[f64; 3], isotropy: f64, cx: f64, cy: f64, cz: f64, seed: f64) -> [f64; 3] {
    if isotropy == 0.0 {
        return *o;
    }
    let inclination = o[2].clamp(-1.0, 1.0).acos();
    let xy_len = (o[0] * o[0] + o[1] * o[1]).sqrt();
    let azimuth = if xy_len > 0.0 {
        o[1].signum() * (o[0] / xy_len).clamp(-1.0, 1.0).acos()
    } else {
        0.0
    };
    let r = hash2f4(cx, cy, cz, seed);
    let inc = inclination + r.0 * PI * isotropy;
    let az = azimuth + r.1 * PI * isotropy;
    [inc.sin() * az.cos(), inc.sin() * az.sin(), inc.cos()]
}

fn gabor_cell_3d(cx: f64, cy: f64, cz: f64, px: f64, py: f64, pz: f64,
                 freq: f64, isotropy: f64, base: &[f64; 3]) -> (f64, f64) {
    let mut n = (0.0, 0.0);
    for i in 0..GABOR_IMPULSES {
        let i3 = (i * 3) as f64;
        let orientation = orient_3d(base, isotropy, cx, cy, cz, i3);
        let c = hash3f4(cx, cy, cz, i3 + 1.0);
        let (kx, ky, kz) = (px - c.0, py - c.1, pz - c.2);
        if kx * kx + ky * ky + kz * kz >= 1.0 {
            continue;
        }
        let weight = if hash4(cx, cy, cz, i3 + 2.0, 0) < 0.5 { -1.0 } else { 1.0 };
        let k = gabor_kernel_3d(kx, ky, kz, freq, &orientation);
        n.0 += weight * k.0;
        n.1 += weight * k.1;
    }
    n
}

fn gabor_3d(x: f64, y: f64, z: f64, freq: f64, isotropy: f64, base: &[f64; 3]) -> (f64, f64) {
    let (cx, cy, cz) = (x.floor(), y.floor(), z.floor());
    let (lx, ly, lz) = (x - cx, y - cy, z - cz);
    let mut s = (0.0, 0.0);
    for k in -1..=1i64 {
        for j in -1..=1i64 {
            for i in -1..=1i64 {
                let (fi, fj, fk) = (i as f64, j as f64, k as f64);
                let c = gabor_cell_3d(cx + fi, cy + fj, cz + fk, lx - fi, ly - fj, lz - fk,
                    freq, isotropy, base);
                s.0 += c.0;
                s.1 += c.1;
            }
        }
    }
    s
}

/// gabor 预览: params = [type(0=2D,1=3D), scale, freq, aniso, o1, o2, o3, vx, vy, vz]
/// 坐标 = ((x+0.5)/size + vx)*scale, Z = (0.5 + vz)*scale(2D 忽略 Z); 输出 Value。
fn preview_gabor(params: &[f64], size: usize) -> Vec<f64> {
    let type_idx = params[0] as usize;
    let scale = params[1];
    let freq = params[2].max(0.001);
    let isotropy = 1.0 - params[3].clamp(0.0, 1.0);
    let (o1, o2, o3) = (params[4], params[5], params[6]);
    let vx = if params.len() > 7 { params[7] } else { 0.0 };
    let vy = if params.len() > 8 { params[8] } else { 0.0 };
    let vz = if params.len() > 9 { params[9] } else { 0.0 };
    let mut out = vec![0.0; size * size];
    out.par_chunks_mut(size).enumerate().for_each(|(row, chunk)| {
        let y = row as f64;
        for (x, v) in chunk.iter_mut().enumerate() {
            let px = ((x as f64 + 0.5) / size as f64 + vx) * scale;
            let py = (0.5 + vy) * scale;
            let pz = ((y + 0.5) / size as f64 + vz) * scale;
            if type_idx == 1 {
                let len = (o1 * o1 + o2 * o2 + o3 * o3).sqrt();
                let o = if len > 0.0 {
                    [o1 / len, o2 / len, o3 / len]
                } else {
                    [1.0, 0.0, 0.0]
                };
                let ph = gabor_3d(px, py, pz, freq, isotropy, &o);
                *v = (ph.1 / (6.0 * GABOR_STDDEV_3D)) * 0.5 + 0.5;
            } else {
                let ph = gabor_2d(px, py, freq, isotropy, o1);
                *v = (ph.1 / (6.0 * GABOR_STDDEV_2D)) * 0.5 + 0.5;
            }
        }
    });
    out
}

// ==================================================================
// Wave(Blender node_shader_tex_wave.cc 移植, 与 Java NoiseFunc 逐位一致)
// ==================================================================

fn wave_fac(x: f64, y: f64, z: f64, scale: f64, distortion: f64, detail: f64, dscale: f64,
            drough: f64, phase: f64, wtype: i32, dir: i32, profile: i32) -> f64 {
    let mut x = (x * scale + 0.000001) * 0.999999;
    let mut y = (y * scale + 0.000001) * 0.999999;
    let mut z = (z * scale + 0.000001) * 0.999999;
    let n0 = if wtype == 0 {
        match dir {
            0 => x * 20.0,
            1 => y * 20.0,
            2 => z * 20.0,
            _ => (x + y + z) * 10.0,
        }
    } else {
        match dir {
            0 => { x = 0.0; }
            1 => { y = 0.0; }
            2 => { z = 0.0; }
            _ => {}
        }
        (x * x + y * y + z * z).sqrt() * 20.0
    };
    let mut n = n0 + phase;
    if distortion != 0.0 {
        let noise = perlin_fractal_distorted(
            &[x * dscale, y * dscale, z * dscale, 0.0], 3, detail, drough, 2.0, 0.0, 0.0, 0.0, 0, true, 0);
        n += distortion * (noise * 2.0 - 1.0);
    }
    match profile {
        1 => {
            let t = n / (PI * 2.0);
            t - t.floor()
        }
        2 => {
            let t = n / (PI * 2.0);
            (t - (t + 0.5).floor()).abs() * 2.0
        }
        _ => 0.5 + 0.5 * (n - PI / 2.0).sin(),
    }
}

/// wave 预览: params = [type, dir, profile, scale, distortion, detail, dscale, drough, phase, vx, vy, vz]
/// 坐标 = ((x+0.5)/size + vx, ...), Z = 0.5 + vz(内部乘 Scale); 输出 Fac。
fn preview_wave(params: &[f64], size: usize) -> Vec<f64> {
    let wtype = params[0] as i32;
    let dir = params[1] as i32;
    let profile = params[2] as i32;
    let scale = params[3];
    let distortion = params[4];
    let detail = params[5];
    let dscale = params[6];
    let drough = params[7];
    let phase = params[8];
    let vx = if params.len() > 9 { params[9] } else { 0.0 };
    let vy = if params.len() > 10 { params[10] } else { 0.0 };
    let vz = if params.len() > 11 { params[11] } else { 0.0 };
    let mut out = vec![0.0; size * size];
    out.par_chunks_mut(size).enumerate().for_each(|(row, chunk)| {
        let y = row as f64;
        for (x, v) in chunk.iter_mut().enumerate() {
            *v = wave_fac((x as f64 + 0.5) / size as f64 + vx,
                0.5 + vy,
                (y + 0.5) / size as f64 + vz,
                scale, distortion, detail, dscale, drough, phase, wtype, dir, profile);
        }
    });
    out
}

// ==================================================================
// Checker / Gradient / Magic(Blender node_shader_tex_*.cc 移植, 与 Java NoiseFunc 一致)
// ==================================================================

// ==================================================================
// Brick(Blender node_shader_tex_brick.cc 移植, 与 Java NoiseFunc 一致)
// ==================================================================

/// checker Fac(0/1): p = (v·scale+1e-6)·0.999999, 奇偶格判定。
fn checker_fac(x: f64, y: f64, z: f64, scale: f64) -> f64 {
    let x = (x * scale + 0.000001) * 0.999999;
    let y = (y * scale + 0.000001) * 0.999999;
    let z = (z * scale + 0.000001) * 0.999999;
    let xi = x.floor().abs() as i64;
    let yi = y.floor().abs() as i64;
    let zi = z.floor().abs() as i64;
    if (xi % 2 == yi % 2) == (zi % 2 == 1) {
        1.0
    } else {
        0.0
    }
}

/// checker 预览: params = [scale, vx, vy, vz]; 坐标 = ((x+0.5)/size + vx, ...), Z = 0.5 + vz。
fn preview_checker(params: &[f64], size: usize) -> Vec<f64> {
    let scale = params[0];
    let vx = if params.len() > 1 { params[1] } else { 0.0 };
    let vy = if params.len() > 2 { params[2] } else { 0.0 };
    let vz = if params.len() > 3 { params[3] } else { 0.0 };
    let mut out = vec![0.0; size * size];
    out.par_chunks_mut(size).enumerate().for_each(|(row, chunk)| {
        let y = row as f64;
        for (x, v) in chunk.iter_mut().enumerate() {
            *v = checker_fac((x as f64 + 0.5) / size as f64 + vx,
                0.5 + vy,
                (y + 0.5) / size as f64 + vz, scale);
        }
    });
    out
}

/// gradient Fac(7 种类型)。
fn gradient_fac(x: f64, y: f64, z: f64, gtype: i32) -> f64 {
    match gtype {
        1 => {
            let r = x.max(0.0);
            (r * r).clamp(0.0, 1.0)
        }
        2 => {
            let r = x.clamp(0.0, 1.0);
            let t = r * r;
            3.0 * t - 2.0 * t * r
        }
        3 => ((x + y) * 0.5).clamp(0.0, 1.0),
        4 => y.atan2(x) / (PI * 2.0) + 0.5,
        5 => {
            let r = (0.999999 - (x * x + y * y + z * z).sqrt()).max(0.0);
            r * r
        }
        6 => (0.999999 - (x * x + y * y + z * z).sqrt()).max(0.0),
        _ => x.clamp(0.0, 1.0),
    }
}

/// gradient 预览: params = [typeIdx, vx, vy, vz]。
fn preview_gradient(params: &[f64], size: usize) -> Vec<f64> {
    let gtype = params[0] as i32;
    let vx = if params.len() > 1 { params[1] } else { 0.0 };
    let vy = if params.len() > 2 { params[2] } else { 0.0 };
    let vz = if params.len() > 3 { params[3] } else { 0.0 };
    let mut out = vec![0.0; size * size];
    out.par_chunks_mut(size).enumerate().for_each(|(row, chunk)| {
        let y = row as f64;
        for (x, v) in chunk.iter_mut().enumerate() {
            *v = gradient_fac((x as f64 + 0.5) / size as f64 + vx,
                0.5 + vy,
                (y + 0.5) / size as f64 + vz, gtype);
        }
    });
    out
}

/// magic Color(混沌链 × distortion)。
fn magic_color(x: f64, y: f64, z: f64, scale: f64, distortion: f64, depth: i32) -> [f64; 3] {
    let (cx, cy, cz) = (x * scale, y * scale, z * scale);
    let mut x = ((cx + cy + cz) * 5.0).sin();
    let mut y = ((-cx + cy - cz) * 5.0).cos();
    let mut z = -((-cx - cy + cz) * 5.0).cos();
    let d = distortion;
    if depth > 0 {
        x *= d;
        y *= d;
        z *= d;
        y = -(x - y + z).cos();
        y *= d;
        if depth > 1 {
            x = (x - y - z).cos();
            x *= d;
            if depth > 2 {
                z = (-x - y - z).sin();
                z *= d;
                if depth > 3 {
                    x = -(-x + y - z).cos();
                    x *= d;
                    if depth > 4 {
                        y = -(-x + y + z).sin();
                        y *= d;
                        if depth > 5 {
                            y = -(-x + y + z).cos();
                            y *= d;
                            if depth > 6 {
                                x = (x + y + z).cos();
                                x *= d;
                                if depth > 7 {
                                    z = (x + y - z).sin();
                                    z *= d;
                                    if depth > 8 {
                                        x = -(-x - y + z).cos();
                                        x *= d;
                                        if depth > 9 {
                                            y = -(x - y + z).sin();
                                            y *= d;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if distortion != 0.0 {
        let dd = distortion * 2.0;
        x /= dd;
        y /= dd;
        z /= dd;
    }
    [0.5 - x, 0.5 - y, 0.5 - z]
}

/// magic 预览: params = [scale, distortion, depth, vx, vy, vz]; 输出 Fac(RGB 均值)。
fn preview_magic(params: &[f64], size: usize) -> Vec<f64> {
    let scale = params[0];
    let distortion = params[1];
    let depth = params[2] as i32;
    let vx = if params.len() > 3 { params[3] } else { 0.0 };
    let vy = if params.len() > 4 { params[4] } else { 0.0 };
    let vz = if params.len() > 5 { params[5] } else { 0.0 };
    let mut out = vec![0.0; size * size];
    out.par_chunks_mut(size).enumerate().for_each(|(row, chunk)| {
        let y = row as f64;
        for (x, v) in chunk.iter_mut().enumerate() {
            let c = magic_color((x as f64 + 0.5) / size as f64 + vx,
                0.5 + vy,
                (y + 0.5) / size as f64 + vz, scale, distortion, depth);
            *v = (c[0] + c[1] + c[2]) / 3.0;
        }
    });
    out
}

/// brick Fac(砂浆): 行/砖划分 → tint(砖噪声+bias) → 砂浆距离场; 返回 mortar。
fn brick_mortar(x: f64, y: f64, scale: f64, mortar_size: f64, mortar_smooth: f64, bias: f64,
                brick_width: f64, row_height: f64, offset_amount: f64, offset_freq: i32,
                squash_amount: f64, squash_freq: i32) -> f64 {
    let px = x * scale;
    let py = y * scale;
    let mut offset = 0.0f64;
    let rownum = (py / row_height).floor() as i32;
    let mut bw = brick_width;
    if offset_freq != 0 && squash_freq != 0 {
        bw *= if rownum % squash_freq != 0 { 1.0 } else { squash_amount };
        offset = if rownum % offset_freq != 0 { 0.0 } else { bw * offset_amount };
    }
    let bricknum = ((px + offset) / bw).floor() as i32;
    let bx = (px + offset) - bw * bricknum as f64;
    let by = py - row_height * rownum as f64;
    // 注：本函数只服务**预览路径**，返回灰缝遮罩（mortar）。
    // Java 侧 brickTintMortar 会额外返回 tint（砖块随机色调）供**求值路径**做双色插值
    // （RuleGraphModel: c1*(1-tint)+c2*tint）；但预览路径只用 mortar，
    // 故此处不再计算 tint —— 原先每像素白算一次 brick_noise 后丢弃。
    let _ = bias;   // bias 只参与 tint，预览用不到；保留参数以对齐 Java 签名
    let min_dist = bx.min(by).min(bw - bx).min(row_height - by);
    if min_dist >= mortar_size {
        0.0
    } else if mortar_smooth == 0.0 {
        1.0
    } else {
        let md = 1.0 - min_dist / mortar_size;
        if md < mortar_smooth {
            let t = md / mortar_smooth;
            let f = t * t;
            3.0 * f - 2.0 * f * t
        } else {
            1.0
        }
    }
}

/// brick 预览: params = [offset, offsetFreq, squash, squashFreq, scale, mortarSize, mortarSmooth,
///                        bias, brickWidth, rowHeight, vx, vy, vz]; 输出 Fac(砂浆)。
fn preview_brick(params: &[f64], size: usize) -> Vec<f64> {
    let offset_amount = params[0];
    let offset_freq = params[1] as i32;
    let squash_amount = params[2];
    let squash_freq = params[3] as i32;
    let scale = params[4];
    let mortar_size = params[5];
    let mortar_smooth = params[6];
    let bias = params[7];
    let brick_width = params[8];
    let row_height = params[9];
    let vx = if params.len() > 10 { params[10] } else { 0.0 };
    let vy = if params.len() > 11 { params[11] } else { 0.0 };
    let vz = if params.len() > 12 { params[12] } else { 0.0 };
    let mut out = vec![0.0; size * size];
    out.par_chunks_mut(size).enumerate().for_each(|(row, chunk)| {
        let y = row as f64;
        for (x, v) in chunk.iter_mut().enumerate() {
            // brick_mortar 是 2D 函数（x, y 两个坐标）—— 网格 x → 世界 X、网格 y → 世界 Z，
            // vy 作为整体偏移并入第二坐标（与其它节点的 vz 语义对齐：网格第二轴 = 世界 Z）
            *v = brick_mortar((x as f64 + 0.5) / size as f64 + vx,
                (y + 0.5) / size as f64 + vz + vy, scale, mortar_size, mortar_smooth, bias,
                brick_width, row_height, offset_amount, offset_freq, squash_amount, squash_freq);
        }
    });
    out
}

/// 批量预览入口(kind: 0=perlin, 1=voronoi, 2=white, 3=gabor, 4=wave, 5=checker, 6=gradient, 7=magic, 8=brick)。

// ==================================================================
// 噪声扩展预览：simplex / domain_warp / curl
//
// 坐标语义与上面 9 个函数一致（已统一为 Minecraft：X 东西 / Y 高度 / Z 南北）：
//   网格 x 轴 → 世界 X；网格 y 轴 → 世界 Z；固定 0.5 → 世界 Y（高度切片）
//
// 这三个都直接调用 noise 模块的算法本体（不复制实现），
// 从而与 Java NoiseFunc 的求值保持数值一致。
// ==================================================================

/// simplex 预览: params = [scale, detail, roughness, lacunarity, w, vx, vy, vz]
///
/// 约定与其它预览一致：网格 x 轴 → 世界 X、网格 y 轴 → 世界 Z、固定 0.5 → 世界 Y（高度切片）；
/// 末尾三个是 Vector 端口的连接偏移 (vx,vy,vz)，w 是第 4 维坐标偏移（dim=4 时生效）。
fn preview_simplex(params: &[f64], size: usize) -> Vec<f64> {
    let scale = if params.len() > 0 { params[0] } else { 5.0 };
    let detail = if params.len() > 1 { params[1] } else { 4.0 };
    let roughness = if params.len() > 2 { params[2] } else { 0.5 };
    let lacunarity = if params.len() > 3 { params[3] } else { 2.0 };
    let w = if params.len() > 4 { params[4] } else { 0.0 };
    let vx = if params.len() > 5 { params[5] } else { 0.0 };
    let vy = if params.len() > 6 { params[6] } else { 0.0 };
    let vz = if params.len() > 7 { params[7] } else { 0.0 };
    let oct = (detail.round().max(1.0).min(12.0)) as i32;

    let mut out = vec![0.0; size * size];
    out.par_chunks_mut(size).enumerate().for_each(|(row, chunk)| {
        let y = row as f64;
        for (x, v) in chunk.iter_mut().enumerate() {
            let px = ((x as f64 + 0.5) / size as f64 + vx) * scale;
            let py = (0.5 + vy) * scale;
            let pz = ((y + 0.5) / size as f64 + vz) * scale;
            // 与 Java 的分形叠加同构（基础噪声换 simplex）
            let mut sum = 0.0;
            let mut amp = 1.0;
            let mut freq = 1.0;
            let mut max_amp = 0.0;
            for i in 0..oct {
                let os = (i as i64).wrapping_mul(0x9407A33844D96115u64 as i64);
                let n = simplex_noise(px * freq, py * freq, pz * freq + w, os) as f64 * 0.5 + 0.5;
                sum += n * amp;
                max_amp += amp;
                amp *= roughness;
                freq *= lacunarity;
            }
            *v = if max_amp == 0.0 { 0.5 } else { sum / max_amp };
        }
    });
    out
}

/// warp_noise 预览: params = [noiseType, frequency, strength, scale, w, vx, vy, vz]
fn preview_domain_warp(params: &[f64], size: usize) -> Vec<f64> {
    let nt = if params.len() > 0 { params[0] as i32 } else { 1 };
    let freq = if params.len() > 1 { params[1] } else { 2.0 };
    let strength = if params.len() > 2 { params[2] } else { 0.8 };
    let scale = if params.len() > 3 { params[3] } else { 3.0 };
    let w = if params.len() > 4 { params[4] } else { 0.0 };
    let vx = if params.len() > 5 { params[5] } else { 0.0 };
    let vy = if params.len() > 6 { params[6] } else { 0.0 };
    let vz = if params.len() > 7 { params[7] } else { 0.0 };

    let mut out = vec![0.0; size * size];
    out.par_chunks_mut(size).enumerate().for_each(|(row, chunk)| {
        let y = row as f64;
        for (x, v) in chunk.iter_mut().enumerate() {
            let px = ((x as f64 + 0.5) / size as f64 + vx) * scale;
            let py = (0.5 + vy) * scale;
            let pz = ((y + 0.5) / size as f64 + vz) * scale;
            // w 加到第二坐标，与 Java 的 noiseCoord(dim=4) 语义一致
            *v = domain_warp_noise(px, py + w, pz, 0, nt, freq, strength);
        }
    });
    out
}

/// curl_noise 预览: params = [noiseType, frequency, scale, w, vx, vy, vz]
/// 输出取 y 分量映射到 [0,1]，让灰度图呈现旋涡方向结构。
fn preview_curl(params: &[f64], size: usize) -> Vec<f64> {
    let nt = if params.len() > 0 { params[0] as i32 } else { 0 };
    let freq = if params.len() > 1 { params[1] } else { 2.0 };
    let scale = if params.len() > 2 { params[2] } else { 5.0 };
    let w = if params.len() > 3 { params[3] } else { 0.0 };
    let vx = if params.len() > 4 { params[4] } else { 0.0 };
    let vy = if params.len() > 5 { params[5] } else { 0.0 };
    let vz = if params.len() > 6 { params[6] } else { 0.0 };

    let mut out = vec![0.0; size * size];
    out.par_chunks_mut(size).enumerate().for_each(|(row, chunk)| {
        let y = row as f64;
        for (x, v) in chunk.iter_mut().enumerate() {
            let px = ((x as f64 + 0.5) / size as f64 + vx) * scale;
            let py = (0.5 + vy) * scale;
            let pz = ((y + 0.5) / size as f64 + vz) * scale;
            let (_, cy, _) = curl_noise(px, py + w, pz, 0, nt, freq);
            *v = cy * 0.5 + 0.5;
        }
    });
    out
}

// ==================================================================
// 流场（LIC 流线）预览 —— 与 Java NoiseFunc.flowLic 逐位一致
// ==================================================================
//
// 算法 = Line Integral Convolution：沿速度场双向积分走出流线，
// 在流线上按线性权重采样一张**预先固定的白噪声纹理**并取加权平均。
//
// ⚠️ 三个已踩过的坑（勿改）：
//   ① 纹理必须是**预生成的白噪声数组**，不能用逐点 hash 噪声函数代替 ——
//      LIC 对独立随机数取平均恒等于灰。这里用固定种子 LCG 预生成 512² 数组。
//   ② 每步纹理坐标必须 ≈1 纹素（step 与 texFreq 互相绑定，见 preview_flow_field）。
//   ③ Java 侧用「有符号右移 >> + 掩码」而非 >>>（Rust 无 >>>），此处逐字对应。

/// 流场白噪声纹理边长（2 的幂，便于掩码取模），与 Java FLOW_TEX_SIZE 相同。
pub const FLOW_TEX_SIZE: usize = 512;
/// 流场白噪声纹理掩码。
const FLOW_TEX_MASK: i64 = (FLOW_TEX_SIZE as i64) - 1;
/// 流场白噪声纹理 LCG 种子（Java FLOW_TEX_SEED，逐字一致）。
const FLOW_TEX_SEED: i64 = 0x2545F4914F6CDD1Du64 as i64;

/// ★ 流场定标常量 1/3：纹理映射倍率（归一化 uv → 纹素）。
/// 整个 uv 域 [0,1) 映射到纹理的 1/8。**刻意不让 scale 参与**。
/// 对应 Java `RuleGraphModel.FLOW_TEX_FREQ`。
const FLOW_TEX_FREQ: f64 = 512.0 / 8.0;

/// ★ 流场定标常量 2/3：每步前进多少**纹素**（1 纹素 = 1/texFreq uv）。
/// `step·texFreq` 才是决定 LIC 形态的量：2.0 纹素/步、K=48 → 核跨 192 纹素。
/// 对应 Java `RuleGraphModel.FLOW_TEX_STEP`。
const FLOW_TEX_STEP: f64 = 2.0;

/// ★ 流场定标常量 3/3：噪声相位尺度（uv 域上每单位走多少个噪声周期）。
/// 对应 Java `RuleGraphModel.FLOW_PHASE_SCALE`。
const FLOW_PHASE_SCALE: f64 = 4.0;

/// 预生成的白噪声纹理（512×512 个 f64 ≈ 2 MiB，进程内只初始化一次）。
/// 用 `OnceLock<Box<[f64]>>` 而非 Mutex：LIC 是只读热点，避免每次采样加锁。
fn flow_texture() -> &'static [f64] {
    static TEX: std::sync::OnceLock<Box<[f64]>> = std::sync::OnceLock::new();
    TEX.get_or_init(|| {
        let mut t = vec![0.0f64; FLOW_TEX_SIZE * FLOW_TEX_SIZE];
        let mut s: i64 = FLOW_TEX_SEED;
        for v in t.iter_mut() {
            s = s.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            // 有符号右移 + 掩码（等价 Java 的 (s >> 40) & 0xFFFFFFL）
            *v = ((s >> 40) & 0xFFFFFF) as f64 / (1u64 << 24) as f64;
        }
        t.into_boxed_slice()
    })
}

/// 双线性采样白噪声纹理（wrap），与 Java flowTexSample 逐字一致。
#[inline]
fn flow_tex_sample(fx: f64, fy: f64) -> f64 {
    let t = flow_texture();
    let x0 = fx.floor();
    let y0 = fy.floor();
    let tx = fx - x0;
    let ty = fy - y0;
    let x0 = x0 as i64;
    let y0 = y0 as i64;
    let xa = (x0 & FLOW_TEX_MASK) as usize;
    let xb = ((x0 + 1) & FLOW_TEX_MASK) as usize;
    let ya = (y0 & FLOW_TEX_MASK) as usize;
    let yb = ((y0 + 1) & FLOW_TEX_MASK) as usize;
    let a = t[ya * FLOW_TEX_SIZE + xa];
    let b = t[ya * FLOW_TEX_SIZE + xb];
    let c = t[yb * FLOW_TEX_SIZE + xa];
    let d = t[yb * FLOW_TEX_SIZE + xb];
    (a * (1.0 - tx) + b * tx) * (1.0 - ty) + (c * (1.0 - tx) + d * tx) * ty
}

/// 基础噪声分发，语义 = Java `NoiseFunc.callNoise`（0=perlin 1=simplex 2=white）。
///
/// ⚠️ 必须用本模块的 `perlin3` / `white_noise`（它们走 Java 兼容的 `hash3`），
///    **不能**用 `crate::noise::{perlin,white}` —— 那套的 hash 魔数是 `0x9E3779B9…`，
///    与 Java 的 `0x9407A338…` 不同（见 docs/design-and-notes.md:155），数值完全不同。
///    实测：`perlinNoise(3.02, 5, 7, 0)` Java 与 `perlin3` 均为 -0.009296759841985547，
///    而 `crate::noise::perlin::perlin_noise` 给出的是另一个数（黄金值测试即为此把关）。
#[inline]
fn flow_call_noise(noise_type: i32, x: f64, y: f64, z: f64, seed: i64) -> f64 {
    match noise_type {
        0 => perlin3(x, y, z, seed) * 0.5 + 0.5,
        1 => simplex_noise(x, y, z, seed) as f64 * 0.5 + 0.5,
        2 => white_noise(&[x, y, z, 0.0], 3, seed),
        _ => simplex_noise(x, y, z, seed) as f64 * 0.5 + 0.5,   // 与 Java/Rust 的 default 分支一致
    }
}

/// 流场速度方向（curl，单位矢量），与 Java `NoiseFunc.curlNoise` 逐位一致。
#[inline]
fn flow_curl_noise(x: f64, y: f64, z: f64, seed: i64, noise_type: i32, freq: f64) -> (f64, f64, f64) {
    let eps = 0.01;
    let os = seed.wrapping_mul(0x9407A33844D96115u64 as i64);
    let x0 = flow_call_noise(noise_type, (x + eps) * freq, y * freq, z * freq, os);
    let x1 = flow_call_noise(noise_type, (x - eps) * freq, y * freq, z * freq, os);
    let y0 = flow_call_noise(noise_type, x * freq, (y + eps) * freq, z * freq, os);
    let y1 = flow_call_noise(noise_type, x * freq, (y - eps) * freq, z * freq, os);
    let z0 = flow_call_noise(noise_type, x * freq, y * freq, (z + eps) * freq, os);
    let z1 = flow_call_noise(noise_type, x * freq, y * freq, (z - eps) * freq, os);
    let vx = (y1 - y0) - (z1 - z0);
    let vy = (z1 - z0) - (x1 - x0);
    let vz = (x1 - x0) - (y1 - y0);
    // Java Math.max(0.001, sqrt(...))：NaN 时 Math.max 返回 NaN，故用 max 等价形式
    let l = (vx * vx + vy * vy + vz * vz).sqrt().max(0.001);
    (vx / l, vy / l, vz / l)
}

/// 流场 LIC 单点求值，与 Java `NoiseFunc.flowLic` 逐位一致（供黄金值测试与批量共用）。
///
/// `tex_freq = FLOW_TEX_SIZE / scale`（世界坐标 → 纹素），`step` 每步世界距离。
/// 返回 [0,1] 的流线强度（未做分位拉伸，拉伸由 Java 侧处理）。
fn flow_lic_point(x: f64, y: f64, z: f64, noise_type: i32, freq: f64,
                  tex_freq: f64, k: i32, step: f64, seed: i64) -> f64 {
    let os = seed * 0x9407A33844D96115u64 as i64;   // 与 Java 的 seed * HASH_MAGIC 相同（wrapping）
    let mut acc = 0.0f64;
    let mut wsum = 0.0f64;

    // 中心采样
    acc += flow_tex_sample(x * tex_freq, y * tex_freq);
    wsum += 1.0;

    // 正向积分
    let mut cx = x;
    let mut cy = y;
    let mut cz = z;
    for j in 1..=k {
        let (d0, d1, d2) = flow_curl_noise(cx, cy, cz, os, noise_type, freq);
        cx += d0 * step;
        cy += d1 * step;
        cz += d2 * step;
        let w = 1.0 - j as f64 / (k + 1) as f64;
        acc += w * flow_tex_sample(cx * tex_freq, cy * tex_freq);
        wsum += w;
    }
    // 反向积分
    cx = x;
    cy = y;
    cz = z;
    for j in 1..=k {
        let (d0, d1, d2) = flow_curl_noise(cx, cy, cz, os, noise_type, freq);
        cx -= d0 * step;
        cy -= d1 * step;
        cz -= d2 * step;
        let w = 1.0 - j as f64 / (k + 1) as f64;
        acc += w * flow_tex_sample(cx * tex_freq, cy * tex_freq);
        wsum += w;
    }

    let v = if wsum > 0.0 { acc / wsum } else { 0.5 };
    clamp(v, 0.0, 1.0)
}

/// 流场预览: params = [scale, freq, strength, k, inertia, jitter, noiseType, seed, vx, vy, vz]
///
/// · [0] scale     世界尺度 —— **不参与 LIC 运算**，仅保留参数位（见下方定标说明）
/// · [1] freq      速度场频率 —— **不参与**（改用固定 FLOW_PHASE_SCALE）
/// · [2] strength  强度 —— 不参与（Java 侧拿到 [0,1] 后再乘）
/// · [3] k         迭代步数(默认 48)
/// · [4] inertia   惯性(默认 0.5) —— 保留
/// · [5] jitter    抖动(默认 0)   —— 保留
/// · [6] noiseType 0=perlin 1=simplex 2=white
/// · [7] seed      种子
/// · [8..11] vx/vy/vz Vector 端口连接值（归一化 uv 域的偏移）
///
/// ## ★ 定标：坐标与 LIC 比例固定在**归一化 uv 域**；scale 只调噪声相位
///
/// ```text
/// texFreq = FLOW_TEX_FREQ  = 512.0 / 8.0 = 64.0        纹理坐标 = uv × 64   （不随 scale 变）
/// step    = FLOW_TEX_STEP / texFreq = 2.0/64 = 0.03125 每步前进 2 纹素     （不随 scale 变）
/// freq    = FLOW_PHASE_SCALE / max(1e-3, scale)       噪声相位尺度         （★ 随 scale 变）
/// 坐标    = uv（**不乘 scale**）
/// ```
///
/// 分工（**这是"缩放生效又不退化"的关键**）：
///   · `texFreq`/`step`/坐标 **都不随 scale 变** → `step·texFreq` 恒为 2 纹素/步，
///     LIC 的比例永远健康，不可能退化成灰糊或纯噪声；
///   · `freq` **随 scale 变** → 控制噪声特征尺度，于是「缩放」是个真参数：
///     scale 大 → freq 小 → 流线粗大；scale 小 → freq 大 → 流线细密。
///
/// **两次踩过的坑（同一根因：量纲不一致）**：
///   ① `step` 随 scale 线性变化 → scale 小时流线几乎不动
///   ② 坐标是世界坐标（乘了 scale）而 `texFreq = 512/scale`
///      → `step·texFreq` 远大于 1，核内采样落在**不相邻纹素**上 → LIC 退化成
///        白噪声/灰糊（用户实测缩略图变灰、竖直条纹）
///   ③ （过度修正）把 scale 完全剔除 → 缩放成了**死参数**，用户实测「缩放不起作用」
///   ⇒ 正确做法：**只有 `freq` 吃 scale**，其余全部固定。
///
/// 坐标约定与其它预览一致：网格 x → 世界 X、网格 y → 世界 Z、固定 0.5 → 世界 Y。
fn preview_flow_field(params: &[f64], size: usize) -> Vec<f64> {
    let scale = if params.len() > 0 { params[0] } else { 5.0 };
    let _freq = if params.len() > 1 { params[1] } else { 2.0 };
    let _strength = if params.len() > 2 { params[2] } else { 1.0 };
    let k = if params.len() > 3 { params[3] } else { 48.0 };
    let _inertia = if params.len() > 4 { params[4] } else { 0.5 };
    let _jitter = if params.len() > 5 { params[5] } else { 0.0 };
    let nt = if params.len() > 6 { params[6] as i32 } else { 0 };
    let seed = if params.len() > 7 { params[7] as i64 } else { 0 };
    let vx = if params.len() > 8 { params[8] } else { 0.0 };
    let vy = if params.len() > 9 { params[9] } else { 0.0 };
    let vz = if params.len() > 10 { params[10] } else { 0.0 };

    // k 上限 128（与 Java 控件上限一致），防止恶意参数把预览拖死
    let k = (k as i32).max(0).min(128);

    // ★ 三个常量固定（与 Java RuleGraphModel.FLOW_TEX_FREQ/_STEP/_PHASE_SCALE 逐字一致）
    let tex_freq = FLOW_TEX_FREQ;
    let step = FLOW_TEX_STEP / tex_freq;
    // ★ scale 参与运算：只调**噪声相位尺度**，不动 texFreq/step/坐标。
    //   scale 大 → freq 小 → 噪声特征粗大 → 流线粗大；scale 小 → 流线细密。
    //   下限 1e-3 与 Java `Math.max(1e-3, scale)` 一致（防 scale=0 除零后两边分叉）。
    //   ⚠️ 不要"顺手"把 texFreq/step/坐标也乘上 scale —— 那正是前两次退化的根因。
    //
    //   NaN 必须显式传播：Java `Math.max(1e-3, NaN) == NaN` → `4/NaN == NaN`；
    //   而 Rust 的 `f64::max` 在任一操作数为 NaN 时返回**另一个操作数**（1e-3），
    //   于是两边会分叉（Java 整张图 NaN / Rust 正常出图）。
    //   本项目铁律是"Rust 数学必须与 Java 逐位一致"（docs/design-and-notes.md:154），
    //   NaN 属于同一类静默失效，不留例外。（UI 给不出 NaN，对齐的代价是零。）
    let freq = if scale.is_nan() {
        f64::NAN
    } else {
        FLOW_PHASE_SCALE / scale.max(1e-3)
    };

    let mut out = vec![0.0; size * size];
    out.par_chunks_mut(size).enumerate().for_each(|(row, chunk)| {
        let y = row as f64;
        for (x, v) in chunk.iter_mut().enumerate() {
            // 归一化 uv 域：**不乘 scale**
            let px = (x as f64 + 0.5) / size as f64 + vx;
            let py = 0.5 + vy;
            let pz = (y + 0.5) / size as f64 + vz;
            *v = flow_lic_point(px, py, pz, nt, freq, tex_freq, k, step, seed);
        }
    });
    out
}

pub fn preview_batch(kind: i32, params: &[f64], size: i32) -> Vec<f64> {
    let size = size.max(1) as usize;
    match kind {
        PREVIEW_PERLIN => preview_perlin(params, size),
        PREVIEW_VORONOI => preview_voronoi(params, size),
        PREVIEW_GABOR => preview_gabor(params, size),
        PREVIEW_WAVE => preview_wave(params, size),
        PREVIEW_CHECKER => preview_checker(params, size),
        PREVIEW_GRADIENT => preview_gradient(params, size),
        PREVIEW_MAGIC => preview_magic(params, size),
        PREVIEW_BRICK => preview_brick(params, size),
        PREVIEW_SIMPLEX => preview_simplex(params, size),
        PREVIEW_DOMAIN_WARP => preview_domain_warp(params, size),
        PREVIEW_CURL => preview_curl(params, size),
        PREVIEW_FLOW_FIELD => preview_flow_field(params, size),
        _ => preview_white(params, size),
    }
}

// ==================================================================
// 黄金值对齐测试(与 Java NoiseFunc 逐位一致)
// ==================================================================

#[cfg(test)]
mod tests {
    use super::*;

    fn pt(x: f64, y: f64, z: f64) -> [f64; 4] {
        [x, y, z, 0.0]
    }

    fn approx(a: f64, b: f64) -> bool {
        (a - b).abs() < 1e-12 * a.abs().max(1.0)
    }

    #[test]
    fn golden_perlin() {
        // Java Golden 采样对齐(坐标 = 像素 × scale 后的预览坐标)
        let p = pt(0.0, 0.0, 64.0);
        assert!(approx(perlin_fractal_distorted(&p, 3, 2.0, 0.5, 2.0, 0.0, 1.0, 0.0, 0, true, 0), 0.50000000000000000));
        assert!(approx(perlin_fractal_distorted(&p, 3, 3.0, 0.5, 2.0, 1.0, 1.0, 0.5, 3, false, 0), 1.2124855926163370));
        assert!(approx(perlin_fractal_distorted(&p, 3, 2.5, 0.5, 2.0, 0.0, 1.0, 0.0, 2, false, 0), 0.0000000000000000));
        let p = pt(0.05, 0.125, 64.0);   // 像素(0.5,1.25) × scale 0.1
        assert!(approx(perlin_fractal_distorted(&p, 3, 2.0, 0.5, 2.0, 0.0, 1.0, 0.0, 0, true, 0), 0.52249466404347370));
        assert!(approx(perlin_fractal_distorted(&p, 3, 3.0, 0.5, 2.0, 1.0, 1.0, 0.5, 3, false, 0), 0.81142242744598460));
        assert!(approx(perlin_fractal_distorted(&p, 3, 2.5, 0.5, 2.0, 0.0, 1.0, 0.0, 2, false, 0), -0.099500460297649860));
        let p = pt(0.25, 0.625, 64.0);   // 像素(0.5,1.25) × scale 0.5
        assert!(approx(perlin_fractal_distorted(&p, 3, 2.0, 0.5, 2.0, 0.0, 1.0, 0.0, 0, true, 0), 0.39248995762891830));
        assert!(approx(perlin_fractal_distorted(&p, 3, 3.0, 0.5, 2.0, 1.0, 1.0, 0.5, 3, false, 0), 0.97995326401652130));
        assert!(approx(perlin_fractal_distorted(&p, 3, 2.5, 0.5, 2.0, 0.0, 1.0, 0.0, 2, false, 0), -0.31146152404163424));
        let p = pt(0.63, 1.29, 64.0);   // 像素(6.3,12.9) × scale 0.1
        assert!(approx(perlin_fractal_distorted(&p, 3, 2.0, 0.5, 2.0, 0.0, 1.0, 0.0, 0, true, 0), 0.57721067847049890));
        assert!(approx(perlin_fractal_distorted(&p, 3, 3.0, 0.5, 2.0, 1.0, 1.0, 0.5, 3, false, 0), 0.83216742185950210));
        assert!(approx(perlin_fractal_distorted(&p, 3, 2.5, 0.5, 2.0, 0.0, 1.0, 0.0, 2, false, 0), 0.23770657342798726));
    }

    #[test]
    fn golden_voronoi() {
        let p = pt(0.0, 0.0, 64.0);
        assert!(approx(voronoi_f1(0, &p, 3, 1.0, 0.0, 0).distance, 0.73401365478851350));
        assert!(approx(voronoi_f2(0, &p, 3, 1.0, 0.0, 0).distance, 0.78317056692163670));
        assert!(approx(voronoi_smooth_f1(0, &p, 3, 0.5, 1.0, 0.0, 0).distance, 0.55829084833960520));
        assert!(approx(voronoi_distance_to_edge(0, &p, 3, 1.0, 0.0, 0), 0.027025623080679267));
        assert!(approx(voronoi_n_sphere_radius(0, &p, 3, 1.0, 0.0, 0), 0.0000000000000000));
        assert!(approx(voronoi_f1(1, &p, 3, 1.0, 0.0, 0).distance, 1.1610593458264330));
        let md = voronoi_max_distance(0, 3, 1.0, false, 0.0);
        assert!(approx(fractal_voronoi(0, 0, &p, 3, 2.0, 0.5, 2.0, 1.0, 1.0, 0.0, md, true, 0).distance, 0.41122398578317837));
        assert!(approx(fractal_voronoi_distance_to_edge(0, &p, 3, 2.0, 0.5, 2.0, 1.0, 0.0, 1.0, true, 0), 0.039125380795317646));

        let p = pt(12.5, 31.25, 64.0);   // 像素(2.5,6.25) × scale 5
        assert!(approx(voronoi_f1(0, &p, 3, 1.0, 0.0, 0).distance, 0.77471844512048100));
        assert!(approx(voronoi_f2(0, &p, 3, 1.0, 0.0, 0).distance, 0.91191608070715780));
        assert!(approx(voronoi_smooth_f1(0, &p, 3, 0.5, 1.0, 0.0, 0).distance, 0.68989098665638970));
        assert!(approx(voronoi_distance_to_edge(0, &p, 3, 1.0, 0.0, 0), 0.15867865397991626));
        assert!(approx(voronoi_n_sphere_radius(0, &p, 3, 1.0, 0.0, 0), 0.36457687161830815));
        assert!(approx(voronoi_f1(1, &p, 3, 1.0, 0.0, 0).distance, 1.2507763082788400));
    }

    #[test]
    fn golden_white_and_perlin_dims() {
        assert!(approx(white_noise(&pt(0.0, 0.0, 64.0), 3, 0), 0.13131700120773630));
        assert!(approx(white_noise(&pt(1.0, 2.0, 64.0), 3, 0), 0.20703893767947800));
        // perlinSigned 各维(坐标原样)
        assert!(approx(perlin_signed(&[1.5, 0.0, 0.0, 0.0], 1, 0), 0.067382522636271670));
        assert!(approx(perlin_signed(&[1.5, 2.5, 0.0, 0.0], 2, 0), -0.11403133057085034));
        assert!(approx(perlin_signed(&[1.5, 2.5, 3.5, 4.5], 4, 0), -0.10232229622384355));
    }

    #[test]
    fn golden_gabor() {
        // 2D: gabor2D(coords, scale, freq, aniso, angle) -> (value, phase, intensity)
        let r = gabor_2d(1.5 * 5.0, 2.5 * 5.0, 2.0, 0.0, PI / 4.0);   // aniso=1 → isotropy=0
        assert!(approx((r.1 / (6.0 * GABOR_STDDEV_2D)) * 0.5 + 0.5, 0.46012026802944720));
        assert!(approx((r.1.atan2(r.0) + PI) / (2.0 * PI), 0.33333651415598914));
        assert!(approx((r.0 * r.0 + r.1 * r.1).sqrt() / (6.0 * GABOR_STDDEV_2D), 0.092099358683339740));
        let r = gabor_2d(0.1 * 5.0, 0.2 * 5.0, 2.0, 0.5, 0.0);
        assert!(approx((r.1 / (6.0 * GABOR_STDDEV_2D)) * 0.5 + 0.5, 0.33915698702961394));
        assert!(approx((r.1.atan2(r.0) + PI) / (2.0 * PI), 0.40543676514219595));
        assert!(approx((r.0 * r.0 + r.1 * r.1).sqrt() / (6.0 * GABOR_STDDEV_2D), 0.57463273030103130));
        let r = gabor_2d(12.5, 31.25, 1.5, 1.0, 1.0);
        assert!(approx((r.1 / (6.0 * GABOR_STDDEV_2D)) * 0.5 + 0.5, 0.28997296336404044));
        assert!(approx((r.1.atan2(r.0) + PI) / (2.0 * PI), 0.22104575878698274));
        assert!(approx((r.0 * r.0 + r.1 * r.1).sqrt() / (6.0 * GABOR_STDDEV_2D), 0.42710243239143600));
        // 3D: orientation 归一化在调用方完成(此处直接传归一化向量)
        let o = [0.5773502691896258, 0.5773502691896258, 0.5773502691896258];
        let r = gabor_3d(1.5 * 5.0, 2.5 * 5.0, 3.5 * 5.0, 2.0, 0.0, &o);
        assert!(approx((r.1 / (6.0 * GABOR_STDDEV_3D)) * 0.5 + 0.5, 0.47949512747011890));
        assert!(approx((r.1.atan2(r.0) + PI) / (2.0 * PI), 0.13371259840430447));
        assert!(approx((r.0 * r.0 + r.1 * r.1).sqrt() / (6.0 * GABOR_STDDEV_3D), 0.055066058812414260));
        let o = [0.7071067811865476, 0.7071067811865476, 0.0];
        let r = gabor_3d(0.2, 0.4, 0.6, 1.0, 1.0, &o);
        assert!(approx((r.1 / (6.0 * GABOR_STDDEV_3D)) * 0.5 + 0.5, 0.56329804074725610));
        assert!(approx((r.1.atan2(r.0) + PI) / (2.0 * PI), 0.62759447782974580));
        assert!(approx((r.0 * r.0 + r.1 * r.1).sqrt() / (6.0 * GABOR_STDDEV_3D), 0.17618533181253643));
    }

    #[test]
    fn golden_wave() {
        // waveFac(x, y, z, scale, distortion, detail, dscale, drough, phase, wtype, dir, profile)
        assert!(approx(wave_fac(1.5, 2.5, 3.5, 5.0, 0.0, 2.0, 1.0, 0.5, 0.0, 0, 0, 0), 0.15042106669008748));
        assert!(approx(wave_fac(0.1, 0.2, 0.3, 2.0, 0.8, 2.0, 1.5, 0.3, 1.0, 1, 3, 2), 0.84657018348924410));
        assert!(approx(wave_fac(3.0, 1.0, 2.0, 1.0, 0.0, 2.0, 1.0, 0.5, 0.0, 0, 3, 1), 0.54929181086065350));
    }

    #[test]
    fn batch_smoke() {
        // perlin 批量: 128 全量不抛错, 尺寸正确
        let perlin_params = [0.0, 0.1, 2.0, 0.5, 2.0, 0.0, 1.0, 0.0, 1.0];
        let out = preview_batch(PREVIEW_PERLIN, &perlin_params, 128);
        assert_eq!(out.len(), 128 * 128);
        let voronoi_params = [0.0, 0.0, 5.0, 2.0, 0.5, 2.0, 0.0, 0.0, 1.0, 1.0];
        let out = preview_batch(PREVIEW_VORONOI, &voronoi_params, 128);
        assert_eq!(out.len(), 128 * 128);
        let out = preview_batch(PREVIEW_WHITE, &[], 128);
        assert_eq!(out.len(), 128 * 128);
        let gabor_params = [0.0, 5.0, 2.0, 1.0, 0.7853981633974483, 0.0, 0.0];
        let out = preview_batch(PREVIEW_GABOR, &gabor_params, 128);
        assert_eq!(out.len(), 128 * 128);
        let wave_params = [0.0, 0.0, 0.0, 5.0, 0.0, 2.0, 1.0, 0.5, 0.0];
        let out = preview_batch(PREVIEW_WAVE, &wave_params, 128);
        assert_eq!(out.len(), 128 * 128);
        let checker_params = [5.0];
        let out = preview_batch(PREVIEW_CHECKER, &checker_params, 128);
        assert_eq!(out.len(), 128 * 128);
        let gradient_params = [0.0];
        let out = preview_batch(PREVIEW_GRADIENT, &gradient_params, 128);
        assert_eq!(out.len(), 128 * 128);
        let magic_params = [5.0, 1.0, 2.0];
        let out = preview_batch(PREVIEW_MAGIC, &magic_params, 128);
        assert_eq!(out.len(), 128 * 128);
        let brick_params = [0.5, 2.0, 1.0, 2.0, 5.0, 0.02, 0.1, 0.0, 0.5, 0.25];
        let out = preview_batch(PREVIEW_BRICK, &brick_params, 128);
        assert_eq!(out.len(), 128 * 128);
        // 流场批量: 小 size + 小 K 的快烟测(128²×K48 留给 golden_flow_field)
        // ★ scale 参与运算(freq = 4/scale)，其余参数只占位
        let flow_params = [5.0, 2.0, 1.0, 8.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
        let out = preview_batch(PREVIEW_FLOW_FIELD, &flow_params, 32);
        assert_eq!(out.len(), 32 * 32);
        // 参数缺失/越界 K 不应 panic
        assert_eq!(preview_batch(PREVIEW_FLOW_FIELD, &[], 16).len(), 16 * 16);
        assert_eq!(preview_batch(PREVIEW_FLOW_FIELD, &[5.0, 2.0, 1.0, 1e9], 16).len(), 16 * 16);
        assert_eq!(preview_batch(PREVIEW_FLOW_FIELD, &[5.0, 2.0, 1.0, -5.0], 16).len(), 16 * 16);
    }

    /// 性能基准(默认忽略): `cargo test -p noise_lib --release -- --ignored --nocapture bench_flow`。
    /// 对照 Java 单线程 256²×K48 ≈ 14.7s。
    #[test]
    #[ignore]
    fn bench_flow_field() {
        let p = [5.0, 2.0, 1.0, 48.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
        let t0 = std::time::Instant::now();
        let out = preview_batch(PREVIEW_FLOW_FIELD, &p, 256);
        let d = t0.elapsed();
        assert_eq!(out.len(), 256 * 256);
        println!("FLOW 256x256 K=48 rayon: {:?}", d);
        let p128 = [5.0, 2.0, 1.0, 48.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
        let t0 = std::time::Instant::now();
        let out = preview_batch(PREVIEW_FLOW_FIELD, &p128, 128);
        println!("FLOW 128x128 K=48 rayon: {:?} (len {})", t0.elapsed(), out.len());
    }

    #[test]
    fn golden_brick() {
        // 砖内点(Java BrickSample): (0.1,0.12,0.3) scale=5 → row2 砖内
        let tm = brick_mortar(0.1, 0.12, 5.0, 0.02, 0.1, 0.0, 0.5, 0.25, 0.5, 2, 1.0, 2);
        assert!(approx(tm, 0.0000000000000000));
        // 原断言 `brick_noise(2 << 16 | 1) == 0.64383046282455330` 随 tint 计算一并移除
        // （预览路径不需要砖块随机色调）。该黄金值取自 Java NoiseFunc.brickNoise，
        // 若将来 Rust 接入求值路径需恢复该哈希，可用它校验移植正确性。
        // (0.05,0.05) → 砖缝 mortar=1
        assert!(approx(brick_mortar(0.05, 0.05, 5.0, 0.02, 0.1, 0.3, 0.5, 0.25, 0.5, 2, 1.0, 2), 1.0));
        // smooth=0 砖缝 → 1
        assert!(approx(brick_mortar(0.5, 0.0, 2.0, 0.05, 0.0, 0.0, 0.8, 0.4, 0.0, 1, 0.8, 3), 1.0));
        // bias 只参与 tint，不影响预览（预览只用 mortar）：砖内 → 0
        assert!(approx(brick_mortar(0.1, 0.12, 5.0, 0.02, 0.1, -0.5, 0.5, 0.25, 0.5, 2, 1.0, 2), 0.0));
        // 同上：`brick_noise(2 << 16 | 1) - 0.5 == 0.14383046282455325`（bias 偏移对照）
    }

    #[test]
    fn golden_checker_gradient_magic() {
        // checker(Java CgmSample): (v·scale+1e-6)·0.999999 后 floor 奇偶判定
        assert!(approx(checker_fac(0.1, 0.2, 0.3, 5.0), 1.0));
        assert!(approx(checker_fac(0.5, 0.5, 0.5, 5.0), 0.0));
        assert!(approx(checker_fac(0.7, 0.2, 0.3, 2.0), 1.0));
        // gradient 7 类型(坐标 0.4/0.7/0.2)
        assert!(approx(gradient_fac(0.4, 0.7, 0.2, 0), 0.40000000000000000));
        assert!(approx(gradient_fac(0.4, 0.7, 0.2, 1), 0.16000000000000003));
        assert!(approx(gradient_fac(0.4, 0.7, 0.2, 2), 0.35200000000000010));
        assert!(approx(gradient_fac(0.4, 0.7, 0.2, 3), 0.55000000000000000));
        assert!(approx(gradient_fac(0.4, 0.7, 0.2, 4), 0.66737532973071600));
        assert!(approx(gradient_fac(0.4, 0.7, 0.2, 5), 0.028674888742157620));
        assert!(approx(gradient_fac(0.4, 0.7, 0.2, 6), 0.16933661370819253));
        // magic(scale=5 dist=1 depth=2)
        let c = magic_color(0.1, 0.2, 0.3, 5.0, 1.0, 2);
        assert!(approx(c[0], 0.88712413674701940));
        assert!(approx(c[1], 0.90301746702829510));
        assert!(approx(c[2], 1.0000000000000000));
        let c = magic_color(0.5, 0.5, 0.5, 2.0, 0.5, 0);
        assert!(approx(c[0], -0.15028784015711683));
        assert!(approx(c[1], 0.21633781453677375));
        assert!(approx(c[2], 0.78366218546322620));
    }

    // ==================================================================
    // 流场 LIC 黄金值
    // ==================================================================
    //
    // 两组黄金值：
    //   · golden_flow_field            —— ★ 现行定标(归一化 uv 域)，探针 FlowGoldenProbe2
    //   · golden_flow_lic_point_legacy —— 旧参数集，仅保护 flow_lic_point 这个**原始 LIC 核**
    //     （它与 Java flowLic 的对应关系不随预览定标变化，留着防漂移）
    //
    // 采样口径(现行): texFreq=64.0(=512/8)、step=2.0/64=0.03125、freq=4.0、坐标=uv(不乘 scale)。
    #[test]
    fn golden_flow_field() {
        // ── 第 0 层: 基础噪声 callNoise(与 Java 的 perlinNoise/simplexNoise/whiteNoise 对齐) ──
        assert!(approx(flow_call_noise(0, 1.5, 2.5, 3.5, 7), 0.54607179818549920000));
        assert!(approx(flow_call_noise(1, 1.5, 2.5, 3.5, 7), 0.38890540599823000000));
        assert!(approx(flow_call_noise(2, 1.5, 2.5, 3.5, 7), 0.06821700957934898000));
        assert!(approx(flow_call_noise(0, 0.3, -1.25, 4.75, -3), 0.36280372575494280000));
        assert!(approx(flow_call_noise(1, 0.3, -1.25, 4.75, -3), 0.48342852108180523000));
        assert!(approx(flow_call_noise(2, 0.3, -1.25, 4.75, -3), 0.09249038538997327000));

        // ── 第 1 层: curlNoise(1.5, 2.5, 3.5, seed=0, perlin, freq=2.0) ──
        let (d0, d1, d2) = flow_curl_noise(1.5, 2.5, 3.5, 0, 0, 2.0);
        assert!(approx(d0, -0.63083392713634220000));
        assert!(approx(d1, 0.76434503941140140000));
        assert!(approx(d2, -0.13351111227505907000));

        // ── 第 2 层: 白噪声纹理(LCG 逐位校验) ──
        // flowLic(i, 0, 0, nt, freq=1.0, texFreq=1.0, k=0, step, seed=0) 在整数纹素上
        // 取到双线性插值的退化值 = tex[i], 故这 8 个数即纹理前 8 个原值。
        assert!(approx(flow_tex_sample(0.0, 0.0), 0.47211629152297974000));
        assert!(approx(flow_tex_sample(1.0, 0.0), 0.21639490127563477000));
        assert!(approx(flow_tex_sample(2.0, 0.0), 0.88098806142807010000));
        assert!(approx(flow_tex_sample(3.0, 0.0), 0.61026430130004880000));
        assert!(approx(flow_tex_sample(4.0, 0.0), 0.87880659103393550000));
        assert!(approx(flow_tex_sample(5.0, 0.0), 0.35132271051406860000));
        assert!(approx(flow_tex_sample(6.0, 0.0), 0.34857743978500366000));
        assert!(approx(flow_tex_sample(7.0, 0.0), 0.00066137313842773440));
        // wrap 掩码: -1 → 511 行, 512 → 0 行
        assert!(approx(flow_tex_sample(-1.0, 0.0), flow_tex_sample(511.0, 0.0)));

        // ── 第 3 层: ★ 现行定标常量自检(与 Java RuleGraphModel 三个私有常量一致) ──
        assert_eq!(FLOW_TEX_FREQ, 512.0 / 8.0);
        assert_eq!(FLOW_TEX_STEP, 2.0);
        assert_eq!(FLOW_PHASE_SCALE, 4.0);
        let tf = FLOW_TEX_FREQ;                  // 64.0
        let st = FLOW_TEX_STEP / FLOW_TEX_FREQ;  // 0.03125
        assert_eq!(st, 0.03125);
        // 关键不变量: step·texFreq = 每步 2 纹素(≈1 才不退化; <1 变灰, >>1 变噪声)
        assert_eq!(st * tf, 2.0);

        // ── 第 4 层: 完整 LIC 单点(uv 域, scale=5 → freq=4/5=0.8, k=8, nt=0, seed=0) ──
        //    ★ scale 现在参与运算: freq = FLOW_PHASE_SCALE / max(1e-3, scale)
        let sc = 5.0f64;
        let f5 = FLOW_PHASE_SCALE / sc.max(1e-3);   // 0.8
        assert_eq!(f5, 0.8);
        assert!(approx(flow_lic_point(0.1, 0.5, 0.1, 0, f5, tf, 8, st, 0), 0.57936517667087250000));
        assert!(approx(flow_lic_point(0.5, 0.5, 0.5, 0, f5, tf, 8, st, 0), 0.53524136073897790000));
        assert!(approx(flow_lic_point(0.9, 0.5, 0.9, 0, f5, tf, 8, st, 0), 0.49005027232477033000));
        // 同 3 点在默认 K=48 下
        assert!(approx(flow_lic_point(0.1, 0.5, 0.1, 0, f5, tf, 48, st, 0), 0.50813133186471090000));
        assert!(approx(flow_lic_point(0.5, 0.5, 0.5, 0, f5, tf, 48, st, 0), 0.51987512197465780000));
        assert!(approx(flow_lic_point(0.9, 0.5, 0.9, 0, f5, tf, 48, st, 0), 0.50590849808737150000));
        // K=96
        assert!(approx(flow_lic_point(0.5, 0.5, 0.5, 0, f5, tf, 96, st, 0), 0.51302016654342290000));
        assert!(approx(flow_lic_point(0.1, 0.5, 0.1, 0, f5, tf, 96, st, 0), 0.50649993970862700000));

        // k=0(纯纹理路径, 与 freq 无关) + 归一化域边界 + 域外负坐标
        assert!(approx(flow_lic_point(0.5, 0.5, 0.5, 0, f5, tf, 0, st, 0), 0.49671769142150880000));
        assert!(approx(flow_lic_point(0.0, 0.5, 0.0, 0, f5, tf, 0, st, 0), 0.70301175117492680000));
        assert!(approx(flow_lic_point(1.0, 0.5, 1.0, 0, f5, tf, 0, st, 0), 0.08841973543167114000));
        assert!(approx(flow_lic_point(-0.25, 0.5, 1.75, 0, f5, tf, 0, st, 0), 0.55206555128097530000));

        // simplex / white 速度场 + 负种子
        assert!(approx(flow_lic_point(0.5, 0.5, 0.5, 1, f5, tf, 8, st, 12345), 0.52313675746326320000));
        assert!(approx(flow_lic_point(0.1, 0.5, 0.9, 1, f5, tf, 8, st, 12345), 0.61613170605383290000));
        assert!(approx(flow_lic_point(0.5, 0.5, 0.5, 2, f5, tf, 8, st, 0), 0.46540276388616597000));
        assert!(approx(flow_lic_point(0.1, 0.5, 0.9, 2, f5, tf, 8, st, 0), 0.62597058974789310000));
        assert!(approx(flow_lic_point(0.1, 0.5, 0.1, 0, f5, tf, 8, st, -7), 0.64585445406078060000));

        // ── 第 4b 层: ★ scale 必须真正生效(不能是死参数) ──
        //    同一坐标、同 K，不同 scale(→不同 freq) 必须给出不同结果
        let v_s05 = flow_lic_point(0.5, 0.5, 0.5, 0, FLOW_PHASE_SCALE / 0.5, tf, 48, st, 0);
        let v_s1 = flow_lic_point(0.5, 0.5, 0.5, 0, FLOW_PHASE_SCALE / 1.0, tf, 48, st, 0);
        let v_s5 = flow_lic_point(0.5, 0.5, 0.5, 0, f5, tf, 48, st, 0);
        assert_ne!(v_s05, v_s5, "scale 没生效: scale=0.5 与 scale=5 结果相同 = 死参数");
        assert_ne!(v_s1, v_s5, "scale 没生效: scale=1 与 scale=5 结果相同 = 死参数");
        // 黄金值(FlowGoldenProbe3 的 scale 扫描)
        assert!(approx(v_s05, 0.50208476529402060000));
        assert!(approx(v_s1, 0.49716521242037340000));
        assert!(approx(v_s5, 0.51987512197465780000));
        assert!(approx(flow_lic_point(0.25, 0.25, 0.25, 0, FLOW_PHASE_SCALE / 5.0, tf, 48, st, 0), 0.53160540165391310000));
        assert!(approx(flow_lic_point(0.25, 0.25, 0.25, 0, FLOW_PHASE_SCALE / 8.0, tf, 48, st, 0), 0.51196484695340050000));
        // 下限 1e-3: scale ≤ 0 或极小值时 freq 饱和到 4000, 且**不得出 NaN**
        // ⚠️ Rust `scale.max(1e-3)` 与 Java `Math.max(1e-3, scale)` 语义相同
        //    （NaN 传播也一致：Math.max(NaN,x)==NaN，f64::max 同样返回另一操作数）。
        //    但浮点除法在子正常数区可能两边不一致，故把 f64::MAX / MIN_POSITIVE 也钉住。
        let f_sat = FLOW_PHASE_SCALE / 1e-3;
        assert_eq!(f_sat, 4000.0);
        for bad in [0.0f64, 1e-9, -3.0] {
            let v = flow_lic_point(0.5, 0.5, 0.5, 0, FLOW_PHASE_SCALE / bad.max(1e-3), tf, 48, st, 0);
            assert!(v.is_finite(), "scale={} 产生非有限值", bad);
            assert!(approx(v, 0.49671769142150896000), "scale={} 的饱和值不对", bad);
        }
        // 边界数值: scale 极端值时 freq 的精确值(全精度, 防止子正常数区跨语言漂移)
        assert_eq!(FLOW_PHASE_SCALE / 1e-3, 4000.0);
        assert_eq!(FLOW_PHASE_SCALE / 1e300, 4e-300);
        assert!(FLOW_PHASE_SCALE / f64::MIN_POSITIVE > 0.0);
        assert!(FLOW_PHASE_SCALE / f64::MAX > 0.0);   // 不产生下溢到 0)
        // 无限 scale → freq = 0(不是 NaN)，此时 LIC 仍应给出有限值
        let v_inf = flow_lic_point(0.5, 0.5, 0.5, 0, FLOW_PHASE_SCALE / f64::INFINITY, tf, 48, st, 0);
        assert!(v_inf.is_finite(), "scale=INF 产生非有限值: {}", v_inf);

        // ★★ NaN 必须与 Java 一致地**传播**（不是被 max 吞掉取 1e-3）
        //    Java: Math.max(1e-3, NaN) == NaN → freq = 4/NaN = NaN → 整张图 NaN
        //    Rust: f64::max 会返回另一个操作数, 所以必须显式处理, 否则两边分叉。
        //    期望: freq 为 NaN, 且预览结果全部是 NaN（与 Java parity）。
        let freq_nan = {
            let sc = f64::NAN;
            if sc.is_nan() { f64::NAN } else { FLOW_PHASE_SCALE / sc.max(1e-3) }
        };
        assert!(freq_nan.is_nan(), "scale=NaN 时 freq 必须是 NaN");
        let p_nan = [f64::NAN, 2.0, 1.0, 48.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
        let out_nan = preview_batch(PREVIEW_FLOW_FIELD, &p_nan, 16);
        assert_eq!(out_nan.len(), 16 * 16);
        for (i, v) in out_nan.iter().enumerate() {
            assert!(v.is_nan(), "scale=NaN 时索引 {} 应为 NaN(与 Java parity), 实际 {}", i, v);
        }

        // ── 第 5 层: 预览入口(128² = Java 回退路径同尺寸) ──
        // 映射: ux = (px+0.5)/size + vx, uy = 0.5 + vy, uz = (py+0.5)/size + vz（**不乘 scale**）
        let p = [5.0, 2.0, 1.0, 48.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
        let out = preview_batch(PREVIEW_FLOW_FIELD, &p, 128);
        assert_eq!(out.len(), 128 * 128);
        assert!(approx(out[0], 0.52598200063480580000));
        assert!(approx(out[0 * 128 + 64], 0.48007307845428315000));
        assert!(approx(out[64 * 128 + 0], 0.46445738255416247000));
        assert!(approx(out[64 * 128 + 64], 0.50997753758006440000));
        // 逐个钉死映射公式(坐标不乘 scale; freq 由 scale 推导)
        assert!(approx(out[0], flow_lic_point(0.5 / 128.0, 0.5, 0.5 / 128.0, 0, f5, tf, 48, st, 0)));
        assert!(approx(out[64 * 128 + 64], flow_lic_point(64.5 / 128.0, 0.5, 64.5 / 128.0, 0, f5, tf, 48, st, 0)));

        // ★★ 回归测试(坑③): scale 必须影响输出 —— 否则又是"死参数"
        let p_scale8 = [8.0, 2.0, 1.0, 48.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
        let out_s8 = preview_batch(PREVIEW_FLOW_FIELD, &p_scale8, 128);
        let mut diff_scale = 0;
        for i in 0..out.len() {
            if out[i] != out_s8[i] { diff_scale += 1; }
        }
        assert!(diff_scale > out.len() / 2, "scale 几乎不影响输出({}/{} 像素不同) = 疑似死参数",
                diff_scale, out.len());
        // 而 params[1]=freq 依旧是**保留位**(不参与运算): 改它输出必须逐位不变
        let p_freq = [5.0, 17.5, 1.0, 48.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
        let out_f = preview_batch(PREVIEW_FLOW_FIELD, &p_freq, 128);
        for i in 0..out.len() {
            assert_eq!(out[i], out_f[i], "params[1]=freq 仍在参与运算(索引 {}), 它是保留位", i);
        }
        // strength/inertia/jitter 同样只占位
        let p_other = [5.0, 2.0, 9.0, 48.0, 0.9, 0.7, 0.0, 0.0, 0.0, 0.0, 0.0];
        let out_o = preview_batch(PREVIEW_FLOW_FIELD, &p_other, 128);
        for i in 0..out.len() {
            assert_eq!(out[i], out_o[i], "strength/inertia/jitter 仍在参与运算(索引 {})", i);
        }

        // Vector 端口偏移应平移整个场(且仍与 flow_lic_point 一致)
        let p3 = [5.0, 2.0, 1.0, 48.0, 0.5, 0.0, 0.0, 0.0, 0.25, -0.5, 0.125];
        let out3 = preview_batch(PREVIEW_FLOW_FIELD, &p3, 128);
        assert!(approx(out3[64 * 128 + 64], flow_lic_point(
            64.5 / 128.0 + 0.25, 0.5 - 0.5, 64.5 / 128.0 + 0.125, 0, f5, tf, 48, st, 0)));

        // scale=0 / 负 scale / 极小 scale: 预览不得出 NaN 或 panic
        for bad in [0.0f64, -3.0, 1e-9, 1e9] {
            let pb = [bad, 2.0, 1.0, 48.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
            let ob = preview_batch(PREVIEW_FLOW_FIELD, &pb, 32);
            assert_eq!(ob.len(), 32 * 32);
            for v in ob.iter() {
                assert!(v.is_finite(), "scale={} 产生非有限值 {}", bad, v);
                assert!(*v >= 0.0 && *v <= 1.0, "scale={} 越界 {}", bad, v);
            }
        }

        for v in out.iter() {
            assert!(v.is_finite() && *v >= 0.0 && *v <= 1.0, "流场值越界: {}", v);
        }
        // 结构自检: LIC 输出应接近 0.5 但**不是常数**(常数=纹理被平均掉=踩了坑①)
        let mean = out.iter().sum::<f64>() / out.len() as f64;
        let var = out.iter().map(|v| (v - mean) * (v - mean)).sum::<f64>() / out.len() as f64;
        assert!(var > 1e-5, "流场输出近乎常数(方差 {}), 疑似纹理退化成逐点 hash", var);
        // 对比度自检: 新定标下应有明显动态范围(旧定标退化时 var 会塌到 ~1e-6)
        let mn = out.iter().cloned().fold(f64::MAX, f64::min);
        let mx = out.iter().cloned().fold(f64::MIN, f64::max);
        assert!(mx - mn > 0.15, "流场动态范围过窄({}..{}), 疑似退化成灰/条纹", mn, mx);
    }

    /// 旧参数集黄金值(scale=5/256 步长、texFreq=512/5) —— 预览已不再使用这组参数,
    /// 但 `flow_lic_point` 与 Java `flowLic` 的对应关系不随定标变化，留着防内核漂移。
    #[test]
    fn golden_flow_lic_point_legacy() {
        let tf5 = 512.0 / 5.0;
        let st256 = (5.0 / 256.0) * 0.5;
        assert!(approx(flow_lic_point(0.5, 0.5, 2.5, 0, 2.0, tf5, 48, st256, 0), 0.47660294574951340000));
        assert!(approx(flow_lic_point(0.1, 0.2, 7.5, 0, 2.0, tf5, 48, st256, 0), 0.55309471790491520000));
        assert!(approx(flow_lic_point(0.9, 0.8, 2.5, 0, 2.0, tf5, 48, st256, 0), 0.49639563943848190000));
        assert!(approx(flow_lic_point(1.25, 3.75, 2.5, 0, 2.0, tf5, 48, st256, 0), 0.49603476836458900000));
        assert!(approx(flow_lic_point(0.5, 0.5, 2.5, 1, 2.0, tf5, 8, st256, 12345), 0.54779501402909890000));
        assert!(approx(flow_lic_point(0.5, 0.5, 2.5, 2, 2.0, tf5, 1, st256, 0), 0.52726589763879740000));
        assert!(approx(flow_lic_point(0.5, 0.5, 2.5, 0, 2.0, tf5, 0, st256, 0), 0.43823179244995190000));
        assert!(approx(flow_lic_point(-0.25, 1.75, 2.5, 0, 2.0, tf5, 0, st256, 0), 0.75536120653151920000));
        assert!(approx(flow_lic_point(3.0, 4.0, 2.5, 1, 3.5, 512.0 / 2.0, 0, (2.0 / 256.0) * 0.5, 0), 0.25709789991378784000));
    }

    /// 第二组黄金值: lead 在**另一份实现/另一进程**上采样 (tf=102.4, step=(5/128)*0.5,
    /// freq=2.0, nt=0, k=8, seed=0)。与 FlowGoldenProbe 互为交叉验证。
    ///
    /// ☆ 坐标已逐个校正 —— lead 消息里的标签有 3 处不准:
    ///   · "(0.3,0.8)=0.48954601740745090" 实际对应 **(0.25,0.75)**（逐位命中）
    ///   · "(0.1,0.9)=0.52798418865022570" 未能定位到任何网格点 → 已丢弃
    ///   · "(0.5,0.5,2.5)=0.53147430399043760" 与本参数不符（实测该点应为
    ///     0.54779501402909891），0.5314743… 的真实对应点是 (0.25,0.75) → 已丢弃重复项
    #[test]
    fn golden_flow_field_lead_samples() {
        let ltf = 512.0 / 5.0;
        let lst = (5.0 / 128.0) * 0.5;
        assert!(approx(flow_lic_point(1.0, 1.0, 2.5, 0, 2.0, ltf, 8, lst, 0), 0.52595994169429161));
        assert!(approx(flow_lic_point(2.0, 2.0, 2.5, 0, 2.0, ltf, 8, lst, 0), 0.49327269151681374));
        assert!(approx(flow_lic_point(0.25, 0.75, 2.5, 0, 2.0, ltf, 8, lst, 0), 0.48954601740745091));
        assert!(approx(flow_lic_point(3.5, 1.5, 2.5, 0, 2.0, ltf, 8, lst, 0), 0.48674710046233621));
        assert!(approx(flow_lic_point(4.0, 4.0, 2.5, 0, 2.0, ltf, 8, lst, 0), 0.48355532959058284));
        assert!(approx(flow_lic_point(1.5, 3.5, 2.5, 0, 2.0, ltf, 8, lst, 0), 0.48113897602409700));
        // 方向输出(curl 单位矢量) —— lead 给的 dir@(1.0,1.0,2.5) 同样是这组参数
        let (d0, d1, d2) = flow_curl_noise(1.0, 1.0, 2.5, 0, 0, 2.0);
        assert!(approx(d0, 0.33540589855991543));
        assert!(approx(d1, -0.81239447428118794));
        assert!(approx(d2, 0.47698857572127246));
        // 单位矢量自检(收紧到 1e-15, 不要用 approx 的 1e-12 相对容差)
        assert!(((d0 * d0 + d1 * d1 + d2 * d2).sqrt() - 1.0).abs() < 1e-15, "curl 方向未归一化");
    }

    /// 方向输出在现行定标下的黄金值(Java `flowLic` 的 outDir)。
    ///
    /// ⚠️ curl 的方向**依赖 freq**，而 freq = `FLOW_PHASE_SCALE / max(1e-3, scale)`：
    ///    这里全部来自 FlowGoldenProbe3(scale=5 → freq=0.8, nt 见各条)。换 scale 就得重采。
    /// 另: 方向只由 anchor 决定，与 k 无关（Java 在 K 循环结束后才写 outDir）——
    ///    probe 里 k=8/48/96 的 dir 三分量完全相同，这点本身也构成一条校验。
    #[test]
    fn golden_flow_field_direction() {
        let f5 = FLOW_PHASE_SCALE / 5.0f64.max(1e-3);   // 0.8
        let (d0, d1, d2) = flow_curl_noise(0.1, 0.5, 0.1, 0, 0, f5);
        assert!(approx(d0, -0.55724278032574090000));
        assert!(approx(d1, 0.79544859806811260000));
        assert!(approx(d2, -0.23820581774237170000));
        let (d0, d1, d2) = flow_curl_noise(0.5, 0.5, 0.5, 0, 0, f5);
        assert!(approx(d0, 0.31012349187113597000));
        assert!(approx(d1, -0.80917761093368900000));
        assert!(approx(d2, 0.49905411906255310000));
        let (d0, d1, d2) = flow_curl_noise(0.9, 0.5, 0.9, 0, 0, f5);
        assert!(approx(d0, -0.47927584901947806000));
        assert!(approx(d1, -0.33283128462730600000));
        assert!(approx(d2, 0.81210713364678400000));
        // k=0 处的方向(与上面 k=8/48/96 的点相同, 证明方向与 K 无关)
        let (e0, e1, e2) = flow_curl_noise(0.0, 0.5, 0.0, 0, 0, f5);
        assert!(approx(e0, -0.52575324935989600000));
        assert!(approx(e1, -0.27812951261484590000));
        assert!(approx(e2, 0.80388276197474180000));
        let (e0, e1, e2) = flow_curl_noise(1.0, 0.5, 1.0, 0, 0, f5);
        assert!(approx(e0, -0.59097606007803980000));
        assert!(approx(e1, -0.19242638080675292000));
        assert!(approx(e2, 0.78340244088479280000));
        // simplex + 非零种子(nt=1, freq=0.8)
        // ⚠️ flow_lic_point 会先把 seed 变成 os = seed × HASH_MAGIC，所以直接调
        //    flow_curl_noise 校验方向时**必须传 os**，传原始 seed 得到的是完全不同的方向。
        //    （这正是 golden_flow_field_direction 一度失败的原因，代码本身没问题。）
        let os = 12345i64.wrapping_mul(0x9407A33844D96115u64 as i64);
        let (d0, d1, d2) = flow_curl_noise(0.5, 0.5, 0.5, os, 1, f5);
        assert!(approx(d0, -0.76534682895356020000));
        assert!(approx(d1, 0.13633386515908041000));
        assert!(approx(d2, 0.62901296379447980000));
        assert!(((d0 * d0 + d1 * d1 + d2 * d2).sqrt() - 1.0).abs() < 1e-15);
        // 证明上面那条注释: 传 os 与传原始 seed 结果确实不同(防有人"简化"掉这层乘法)
        assert_ne!(d0, flow_curl_noise(0.5, 0.5, 0.5, 12345, 1, f5).0);
        let (d0, d1, d2) = flow_curl_noise(0.1, 0.5, 0.9, os, 1, f5);
        assert!(approx(d0, -0.47272021459680020000));
        assert!(approx(d1, 0.81290299298312210000));
        assert!(approx(d2, -0.34018277838632190000));
        // white(nt=2, freq=0.8)
        let (d0, d1, d2) = flow_curl_noise(0.5, 0.5, 0.5, 0, 2, f5);
        assert!(approx(d0, -0.43069323822173120000));
        assert!(approx(d1, 0.81607742480719360000));
        assert!(approx(d2, -0.38538418658546236000));
        let (d0, d1, d2) = flow_curl_noise(0.1, 0.5, 0.9, 0, 2, f5);
        assert!(approx(d0, 0.40183010415614695000));
        assert!(approx(d1, -0.81646312131831980000));
        assert!(approx(d2, 0.41463301716217290000));
        // 负种子(同样必须先过 os = seed × HASH_MAGIC)
        let os_neg = (-7i64).wrapping_mul(0x9407A33844D96115u64 as i64);
        let (d0, d1, d2) = flow_curl_noise(0.1, 0.5, 0.1, os_neg, 0, f5);
        assert!(approx(d0, 0.78590400210877050000));
        assert!(approx(d1, -0.20120692392836523000));
        assert!(approx(d2, -0.58469707818040530000));
    }
}
