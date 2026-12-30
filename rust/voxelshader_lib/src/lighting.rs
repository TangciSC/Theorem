//! 逐面光照累积与色调映射（ADR-003 §5.1）。
//!
//! 对一格内每个「可着色面」求辐照度：
//! ```text
//! E = Σ_light  max(0, n·L̂) · I / max(d, ε)^decay · S
//! shade = ambient + (1 − ambient) · tonemap(E)
//! ```
//! 取 `shade` 最大的面作为该格代表（"取最亮可见面定该格颜色"）。

use rayon::prelude::*;

use crate::grid::{Grid, FACE_NORMALS};

/// 距离软核：防止 `d → 0` 时 `I / d^decay` 溢出为无穷。
pub const SOFT_CORE: f32 = 0.5;

/// 每个颜色通道的辐照度上限（防极端参数下溢出为 Inf；正常场景远达不到）。
const MAX_CHANNEL: f32 = 1.0e6;

/// 光源最小可用强度（低于此值不参与累积）。
const MIN_INTENSITY: f32 = 1e-4;

/// 未着色哨兵值（见 [`NO_SHADE`]）。
///
/// **必须是负数，不能用 0.0**：`ambient = 0` 是合法参数，此时「已着色但全黑」
/// （`shade == 0`）与「未着色」必须可区分。早期版本用 `0.0`，导致
/// `ambient = 0` 的全部结果被误判为未处理（被单元测试截获）。
pub const NO_SHADE: f32 = -1.0;

/// 点光源（世界坐标浮点，不吸附格心）。
#[derive(Clone, Copy, Debug)]
pub struct Light {
    pub x: f32,
    pub y: f32,
    pub z: f32,
    /// 0xRRGGBB —— 亮度系数与颜色分量相乘（ADR-003 §4.3）。
    pub rgb: u32,
    pub intensity: f32,
    pub decay: f32,
    pub radius: f32,
}

impl Light {
    /// 规范化参数：`decay` 夹到 `[0, 8]`，负强度归零。非法输入不致 NaN。
    pub fn sanitized(&self) -> Light {
        let mut l = *self;
        if !l.intensity.is_finite() || matches!(l.intensity.partial_cmp(&0.0), Some(std::cmp::Ordering::Less)) {
            l.intensity = 0.0;
        }
        if !l.decay.is_finite() {
            l.decay = 2.0;
        }
        l.decay = l.decay.clamp(0.0, 8.0);
        if !l.radius.is_finite() || matches!(l.radius.partial_cmp(&0.0), Some(std::cmp::Ordering::Less)) {
            l.radius = 0.0;
        }
        l
    }

    /// 亮度系数：颜色分量的 Rec.709 luma ∈ [0,1]（保持色相，只调明度）。
    #[inline]
    pub fn luma(&self) -> f32 {
        let c = self.linear_rgb();
        0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]
    }

    /// 线性空间 RGB（0..1）。
    ///
    /// **为什么必须用线性空间**：辐照度是物理量，颜色加权必须在光强可相加的空间做。
    /// sRGB 的传递函数是非线性的，直接拿 sRGB 分量加权会把色相压歪。
    #[inline]
    pub fn linear_rgb(&self) -> [f32; 3] {
        fn to_linear(u: u32) -> f32 {
            let s = (u & 0xFF) as f32 / 255.0;
            if s <= 0.04045 { s / 12.92 } else { ((s + 0.055) / 1.055).powf(2.4) }
        }
        [to_linear(self.rgb >> 16), to_linear(self.rgb >> 8), to_linear(self.rgb)]
    }
    /// 按颜色分量加权求和（每通道独立累积）—— 有色光必须这样累积，而非乘标量亮度。
    #[inline]
    pub fn accumulate(&self, out: &mut [f32; 3], scale: f32) {
        let c = self.linear_rgb();
        out[0] += c[0] * scale;
        out[1] += c[1] * scale;
        out[2] += c[2] * scale;
    }
}

/// 太阳（方向光，无限远）：T2 新增。
///
/// 与点光源的区别：无距离衰减、无 `radius`，遮蔽按**方向**统一投射。
/// 这正是"像 EEVEE"的关键 —— 给场景一个主宰方向与投影。
#[derive(Clone, Copy, Debug)]
pub struct Sun {
    /// 光传播方向（从天空指向地面），内部会归一化。
    pub dir: [f32; 3],
    pub rgb: u32,
    pub intensity: f32,
    /// 半影柔度（世界单位；0 = 硬阴影）。
    pub softness: f32,
    /// 是否启用。
    pub enabled: bool,
}

impl Default for Sun {
    fn default() -> Self {
        Self {
            dir: [-0.4, -1.0, -0.3],
            rgb: 0xFFF4E0,
            intensity: 1.2,
            softness: 1.5,
            enabled: false,
        }
    }
}

impl Sun {
    /// 亮度系数（Rec.709 luma），与 [`Light::luma`] 同口径。
    pub fn luma(&self) -> f32 {
        let c = self.linear_rgb();
        0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]
    }

    /// 太阳的线性 RGB 辐射度（= 强度 × 线性颜色）。
    #[inline]
    pub fn radiance(&self) -> [f32; 3] {
        let c = self.linear_rgb();
        [c[0] * self.intensity, c[1] * self.intensity, c[2] * self.intensity]
    }

    #[inline]
    fn linear_rgb(&self) -> [f32; 3] {
        fn to_linear(u: u32) -> f32 {
            let s = (u & 0xFF) as f32 / 255.0;
            if s <= 0.04045 { s / 12.92 } else { ((s + 0.055) / 1.055).powf(2.4) }
        }
        [to_linear(self.rgb >> 16), to_linear(self.rgb >> 8), to_linear(self.rgb)]
    }
}

/// 光照求值参数。
#[derive(Clone, Copy, Debug)]
pub struct ShadeParams {
    /// 环境项：无光照处的基准亮度 ∈ [0,1]。
    ///
    /// 现已升级为**半球环境**：天顶方向取 `ambient`，地平方向取
    /// `ambient * horizon_scale`（朝下的面再压一档），并按 AO 衰减。
    pub ambient: f32,
    /// 地平环境相对天顶的比例 ∈ [0,1]（0.7 表示侧光比顶光暗 30%）。
    pub ambient_horizon: f32,
    /// 环境遮蔽强度 ∈ [0,1]：0 = 忽略 AO，1 = 完全按 AO 衰减。
    pub ao_strength: f32,
    /// 阴影投射：`false` 时跳过 DDA（背面占位通路，成本 ≈ 1/3）。
    pub cast_shadows: bool,
    /// 软阴影采样数（1 = 硬阴影；4/8/16 = 半影质量档）。
    pub shadow_samples: u32,
    /// 阴影柔度（世界单位），与采样数配合；0 = 硬阴影。
    pub shadow_softness: f32,
    /// 半兰伯特包裹系数 ∈ [0,1]：`(cos+wrap)/(1+wrap)`，软化明暗交界线。
    pub wrap: f32,
    /// 太阳（方向光）。
    pub sun: Sun,
}

impl Default for ShadeParams {
    fn default() -> Self {
        Self {
            ambient: 0.35,
            ambient_horizon: 0.75,
            ao_strength: 0.5,
            cast_shadows: true,
            shadow_samples: 4,
            shadow_softness: 1.0,
            wrap: 0.15,
            sun: Sun::default(),
        }
    }
}

/// 逐格求阴影系数。
///
/// - `face_mask[i] != 0` 的格参与求值；掩码位序见 ADR-003 §4.2
/// - 返回 `(shade, face_sel)`，长度均为 `dims.len()`
/// - `shade == NO_SHADE`（-1.0）表示该格未被着色，`face_sel` 无意义；
///   合法着色值恒 `>= 0`（含 `ambient = 0` 的全黑结果）
///
/// 一格内多个面都有值时取最大者（最亮面定色）。
pub fn shade_faces(
    grid: &Grid,
    face_mask: &[u8],
    lights: &[Light],
    alpha: &[f32],
    params: ShadeParams,
) -> (Vec<f32>, Vec<u8>) {
    let dims = grid.dims;
    let n = dims.len();
    let mut shade = vec![NO_SHADE; n];
    let mut face_sel = vec![0u8; n];
    if n == 0 {
        return (shade, face_sel);
    }

    let ambient = if params.ambient.is_finite() { params.ambient.clamp(0.0, 1.0) } else { 0.0 };
    let p = params;
    let sun_dir = {
        let d = p.sun.dir;
        let l = (d[0] * d[0] + d[1] * d[1] + d[2] * d[2]).sqrt();
        if l > 1e-9 { [d[0] / l, d[1] / l, d[2] / l] } else { [0.0, -1.0, 0.0] }
    };
    let sun_radiance = p.sun.radiance();
    let sun_luma = p.sun.luma();
    let sun_on = p.sun.enabled && p.sun.intensity > MIN_INTENSITY && sun_luma > 1e-4;
    let wrap = if p.wrap.is_finite() { p.wrap.clamp(0.0, 1.0) } else { 0.0 };
    let sanitized: Vec<Light> = lights
        .iter()
        .map(|l| l.sanitized())
        .filter(|l| l.intensity > MIN_INTENSITY)
        .collect();

    let stride_yz = dims.stride_yz();
    let (min_x, min_y, min_z) = (dims.min_x, dims.min_y, dims.min_z);
    let size_z = dims.size_z;

    // 逐格并行：每格独立读写自己的槽位，无共享可变状态
    shade
        .par_iter_mut()
        .zip(face_sel.par_iter_mut())
        .enumerate()
        .for_each(|(i, (out_shade, out_face))| {
            let mask = face_mask[i];
            if mask == 0 {
                return;
            }
            // 线性索引 → 网格坐标
            let bx = (i / stride_yz) as i32;
            let by = ((i % stride_yz) / size_z) as i32;
            let bz = (i % size_z) as i32;
            let wx = (bx - dims.pad + min_x) as f32;
            let wy = (by - dims.pad + min_y) as f32;
            let wz = (bz - dims.pad + min_z) as f32;

            let mut best = NO_SHADE;
            let mut best_face = 0u8;

            for (f, nrm) in FACE_NORMALS.iter().enumerate() {
                if mask & (1 << f) == 0 {
                    continue;
                }
                let nrm = *nrm;
                // 面心：格心 + n·0.5；再沿法线外推 1e-3 规避自相交
                let cx = wx + 0.5 + nrm[0] * (0.5 + 1e-3);
                let cy = wy + 0.5 + nrm[1] * (0.5 + 1e-3);
                let cz = wz + 0.5 + nrm[2] * (0.5 + 1e-3);

                // 逐通道累积辐照度 —— 有色光必须按颜色分量加权，而非乘标量亮度
                let mut e = [0.0f32; 3];
                if sun_on {
                    // 光传播方向 → 指向光源
                    let to_sun = [-sun_dir[0], -sun_dir[1], -sun_dir[2]];
                    let cos = apply_wrap(
                        nrm[0] * to_sun[0] + nrm[1] * to_sun[1] + nrm[2] * to_sun[2],
                        wrap,
                    );
                    if cos > 0.0 {
                        let vis = if p.cast_shadows {
                            crate::shadow::trace_penumbra(
                                grid,
                                [cx, cy, cz],
                                to_sun,
                                SUN_SHADOW_REACH,
                                p.sun.softness,
                                p.shadow_samples,
                            )
                        } else {
                            1.0
                        };
                        let k = cos * vis;
                        for c in 0..3 {
                            e[c] += sun_radiance[c] * k;
                        }
                    }
                }

                // 点光源（同样是逐通道）
                irradiance_rgb(grid, [cx, cy, cz], nrm, &sanitized, alpha, &p, &mut e);

                // 半球环境 + AO
                let ao = crate::shadow::ambient_occlusion(grid, [cx, cy, cz], nrm, AO_REACH);
                let amb = hemisphere_ambient(ambient, p.ambient_horizon, p.ao_strength, ao, nrm);

                // 彩色辐照度 → 亮度（Rec.709）即明暗。
                //
                // 注意：这里**不做**"峰值归一"之类的色度重标定 —— 那是个数学恒等式
                // （对 c 与 c/peak(c) 取亮度结果相同），写了等于没写。饱和色光按物理
                // 就是更暗（纯红 luma 仅 0.2126），需要更亮请调强度。
                let e = [e[0].min(MAX_CHANNEL), e[1].min(MAX_CHANNEL), e[2].min(MAX_CHANNEL)];
                let lum = 0.2126 * e[0] + 0.7152 * e[1] + 0.0722 * e[2];

                let s = amb + (1.0 - amb) * tonemap(lum);
                if s > best {
                    best = s;
                    best_face = f as u8;
                }
            }

            if best > NO_SHADE {
                *out_shade = best;
                *out_face = best_face;
            }
        });

    (shade, face_sel)
}

/// 单面辐照度（点光源部分，**逐颜色通道累积**）。
///
/// `alpha[k]` 为第 k 个光源的强度系数（与 `lights` **同序同长**）——
/// 注意：是**逐光源**而非逐面。
///
/// **为什么按通道累积**：早期版本把光的 RGB 压成标量 luma 再乘，导致
/// 「有色光与白光完全等价」—— 色相被丢弃。辐照度是物理量，颜色加权必须逐通道做。
fn irradiance_rgb(
    grid: &Grid,
    c: [f32; 3],
    nrm: [f32; 3],
    lights: &[Light],
    alpha: &[f32],
    p: &ShadeParams,
    out: &mut [f32; 3],
) {
    for (k, l) in lights.iter().enumerate() {
        let a = alpha.get(k).copied().unwrap_or(1.0);
        if !a.is_finite() || a <= 0.0 {
            continue;
        }
        let dx = l.x - c[0];
        let dy = l.y - c[1];
        let dz = l.z - c[2];
        let dist = (dx * dx + dy * dy + dz * dz).sqrt();
        if dist > l.radius {
            // 超出光源半径：无贡献（ADR-003 §5.2 的天然剪枝）
            continue;
        }
        // NaN 安全：不是"确定的有限正值"就跳过（等价于旧写法 `!(dist > 1e-6)`）
        if !matches!(dist.partial_cmp(&1e-6), Some(std::cmp::Ordering::Greater)) {
            continue;
        }
        let inv = 1.0 / dist;
        let lx = dx * inv;
        let ly = dy * inv;
        let lz = dz * inv;

        let cos = apply_wrap(nrm[0] * lx + nrm[1] * ly + nrm[2] * lz, p.wrap);
        if cos <= 0.0 {
            // 背面：不接受该光源
            continue;
        }

        let d = dist.max(SOFT_CORE);
        let fall = l.intensity * a / d.powf(l.decay);
        if p.cast_shadows {
            let vis = crate::shadow::trace_penumbra(
                grid, c, [lx, ly, lz], dist, p.shadow_softness, p.shadow_samples);
            if vis <= 0.0 {
                continue;
            }
            l.accumulate(out, cos * fall * vis);
        } else {
            l.accumulate(out, cos * fall);
        }
    }
}

/// 太阳阴影的步进上限：方向光是无限远的，取一个足够大的固定值
/// （大于常见选区尺度即可；网格外视为空气，故不会误判）。
const SUN_SHADOW_REACH: f32 = 1.0e4;

/// AO 采样半径（格）。
const AO_REACH: f32 = 1.6;

/// 半兰伯特包裹：`(cos + w) / (1 + w)`。
///
/// `w = 0` 时等价于原始 `max(0, cos)`；`w > 0` 让明暗交界线更柔
/// （Valve 半兰伯特），避免低模场景里出现生硬的终止线。
#[inline]
pub fn apply_wrap(cos: f32, w: f32) -> f32 {
    if w <= 0.0 {
        return if cos.is_finite() && cos > 0.0 { cos } else { 0.0 };
    }
    let v = (cos + w) / (1.0 + w);
    if !v.is_finite() {
        return 0.0;
    }
    v.clamp(0.0, 1.0)
}

/// 半球环境项：按面法线的 Y 分量在天顶/地平之间插值，并按 AO 衰减。
///
/// - 朝上（+Y）：取天顶值 `ambient`
/// - 朝侧面：取 `ambient * horizon`
/// - 朝下（−Y）：再压一档（`* horizon * horizon`）—— 朝下的面在真实场景里最暗
#[inline]
pub fn hemisphere_ambient(base: f32, horizon: f32, ao_strength: f32, ao: f32, n: [f32; 3]) -> f32 {
    let h = if horizon.is_finite() { horizon.clamp(0.0, 1.0) } else { 1.0 };
    let up = n[1].clamp(-1.0, 1.0);
    let hemi = if up >= 0.0 {
        h + (1.0 - h) * up
    } else {
        h * (1.0 + up) + h * h * (-up)
    };
    let a = if ao_strength.is_finite() { ao_strength.clamp(0.0, 1.0) } else { 0.0 };
    let ao_f = if ao.is_finite() { ao.clamp(0.0, 1.0) } else { 1.0 };
    let occ = 1.0 - a * (1.0 - ao_f);
    (base * hemi * occ).clamp(0.0, 1.0)
}

/// Reinhard 色调映射：`E / (1 + E)`，保证 `shade < 1` 且无过曝。
///
/// 末尾 `min(1 − 1e-6)` 是**单精度保护**：`E = 1e9` 时 `1 + E` 在 f32 下与 `E` 相等，
/// 除法会精确得到 `1.0`；而 `shade = ambient + (1 − ambient)·tonemap(E)` 要求
/// `tonemap(E) < 1` 才能保证 `shade < 1`（否则极端光照下会与"未着色"边界混淆）。
#[inline]
pub fn tonemap(e: f32) -> f32 {
    if !e.is_finite() || e <= 0.0 {
        return 0.0;
    }
    (e / (1.0 + e)).min(1.0 - 1e-6)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::grid::Dims;

    /// 5x5x5 网格，原点 (0,0,0)，`solid`/`fill` 由闭包决定。
    fn grid5(fill_of: impl Fn(i32, i32, i32) -> u8) -> (Dims, Vec<i8>, Vec<u8>) {
        let d = Dims::new(5, 5, 5, 0, 0, 0, 0);
        let mut solid = vec![0i8; d.len()];
        let mut fill = vec![0u8; d.len()];
        for x in 0..5 {
            for y in 0..5 {
                for z in 0..5 {
                    let f = fill_of(x, y, z);
                    let i = x as usize * d.stride_yz() + y as usize * d.size_z + z as usize;
                    fill[i] = f;
                    if f > 0 {
                        solid[i] = 1;
                    }
                }
            }
        }
        (d, solid, fill)
    }

    /// 构造参数：以默认值为基准，再覆盖指定字段。
    ///
    /// 用函数而非 `..Default::default()` 结构体更新语法 —— 后者是"先求值后赋字段"，
    /// 显式字段会被默认值覆盖，是个安静的坑。
    fn params() -> ShadeParams {
        ShadeParams::default()
    }


    fn ambient_only(p: &mut ShadeParams, a: f32) {
        p.ambient = a;
        p.cast_shadows = false;
        p.ao_strength = 0.0;          // 关 AO：让期望值可精确手算
        p.wrap = 0.0;                 // 关半兰伯特
        p.ambient_horizon = 1.0;      // 关半球差异
        p.shadow_softness = 0.0;      // 硬阴影（软阴影会让"全遮挡"仍是部分可见）
        p.shadow_samples = 1;
    }

    fn mask_at(d: &Dims, x: i32, y: i32, z: i32, mask: u8) -> Vec<u8> {
        let mut m = vec![0u8; d.len()];
        m[x as usize * d.stride_yz() + y as usize * d.size_z + z as usize] = mask;
        m
    }

    /// 两个坐标各写入一个掩码，合并为一个掩码数组。
    fn mask_at_two(d: &Dims, a: (i32, i32, i32, u8), b: (i32, i32, i32, u8)) -> Vec<u8> {
        let mut m = vec![0u8; d.len()];
        for (x, y, z, mask) in [a, b] {
            let i = x as usize * d.stride_yz() + y as usize * d.size_z + z as usize;
            m[i] |= mask;
        }
        m
    }

    fn light_at(x: f32, y: f32, z: f32) -> Light {
        Light { x, y, z, rgb: 0xFFFFFF, intensity: 8.0, decay: 2.0, radius: 32.0 }
    }

    #[test]
    fn no_mask_yields_no_shade() {
        let (d, solid, fill) = grid5(|_, _, _| 0);
        let g = Grid::new(d, &solid, &fill);
        let mask = vec![0u8; d.len()];
        let (shade, sel) = shade_faces(&g, &mask, &[light_at(0.0, 0.0, 0.0)], &[1.0], params());
        assert!(shade.iter().all(|s| *s == NO_SHADE));
        assert!(sel.iter().all(|s| *s == 0));
    }

    #[test]
    fn face_toward_light_is_brighter_than_away() {
        let (d, solid, fill) = grid5(|x, y, z| if x == 2 && y == 2 && z == 2 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        let lights = [light_at(2.5, 2.5, 8.0)]; // 位于 +Z 方向

        let mask_plus_z = mask_at(&d, 2, 2, 2, 1 << 4);
        let (shade_pz, sel_pz) = shade_faces(&g, &mask_plus_z, &lights, &[1.0], {
            let mut p = params();
            ambient_only(&mut p, 0.35);
            p.cast_shadows = true;
            p
        });
        let idx = 2 * d.stride_yz() + 2 * d.size_z + 2;
        assert_eq!(sel_pz[idx], 4);
        let bright = shade_pz[idx];

        let mask_minus_z = mask_at(&d, 2, 2, 2, 1 << 5);
        let (shade_nz, _) = shade_faces(&g, &mask_minus_z, &lights, &[1.0], {
            let mut p = params();
            ambient_only(&mut p, 0.35);
            p.cast_shadows = true;
            p
        });
        let dark = shade_nz[idx];

        assert!(bright > dark, "朝向光源的面应更亮: {bright} vs {dark}");
        // ambient_only 关掉了半球差异与 AO，故背光面精确等于环境项
        assert!((dark - 0.35).abs() < 1e-3, "背光面应等于环境项: {dark}");
    }

    #[test]
    fn brighter_face_wins_when_multiple_visible() {
        let (d, solid, fill) = grid5(|x, y, z| if x == 2 && y == 2 && z == 2 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        let lights = [light_at(2.5, 2.5, 8.0)];
        // 同时暴露 +Z 与 −Z；+Z 朝光 → 应选 +Z
        let mask = mask_at(&d, 2, 2, 2, (1 << 4) | (1 << 5));
        let (_, sel) = shade_faces(&g, &mask, &lights, &[1.0], params());
        let idx = 2 * d.stride_yz() + 2 * d.size_z + 2;
        assert_eq!(sel[idx], 4, "应选最亮可见面");
    }

    #[test]
    fn falloff_decreases_with_distance() {
        // 关键几何约束：点光必须落在**面法线外侧**，否则 cos ≤ 0 → E = 0（正确行为）。
        // 两块沿 Z 排布在同一 x 面（x=2），均取 +X 面（bit 0）：
        //   光源 (6.0, 2.5, 2.5)，两块 +X 面心 x 均为 3.0
        //   near z=1.5 → Δ=(3,0,1) d=√10 → cos=3/√10 → E=0.758947 → shade=0.459904
        //   far  z=4.5 → Δ=(3,0,2) d=√13 → cos=3/√13 → E=0.512031 → shade=0.371706
        let (d, solid, fill) =
            grid5(|x, y, z| if x == 2 && y == 2 && (z == 1 || z == 4) { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        let lights = [Light { x: 6.0, y: 2.5, z: 2.5, rgb: 0xFFFFFF, intensity: 8.0, decay: 2.0, radius: 32.0 }];
        let mask = mask_at_two(&d, (2, 2, 1, 1 << 0), (2, 2, 4, 1 << 0));
        let (shade, _) =
            shade_faces(&g, &mask, &lights, &[1.0], {
            let mut p = params(); ambient_only(&mut p, 0.05); if false { p.cast_shadows = true; }
            p
        });
        let near = shade[2 * d.stride_yz() + 2 * d.size_z + 1];
        let far = shade[2 * d.stride_yz() + 2 * d.size_z + 4];
        assert!(near > far, "近处应更亮: {near} vs {far}");
        // 与手算逐位对照（容差仅留浮点余量）
        assert!((near - 0.459904f32).abs() < 0.005, "近处数值异常: {near}");
        assert!((far - 0.371706f32).abs() < 0.005, "远处数值异常: {far}");
    }

    #[test]
    fn shadow_blocks_light_but_ambient_remains() {
        // 光源在 +X 远端，中间 x=3 放一堵全方块墙
        let (d, solid, fill) = grid5(|x, y, z| {
            if y == 2 && z == 2 && (x == 1 || x == 3) {
                255
            } else {
                0
            }
        });
        let g = Grid::new(d, &solid, &fill);
        let lights = [Light { x: 8.0, y: 2.5, z: 2.5, rgb: 0xFFFFFF, intensity: 8.0, decay: 2.0, radius: 32.0 }];
        let mask = mask_at(&d, 1, 2, 2, 1 << 0); // +X 面
        let idx = d.stride_yz() + 2 * d.size_z + 2;

        let (with_shadow, _) = shade_faces(&g, &mask, &lights, &[1.0], {
            let mut p = params();
            ambient_only(&mut p, 0.35);
            p.cast_shadows = true;
            p
        });
        let (no_shadow, _) = shade_faces(&g, &mask, &lights, &[1.0], {
            let mut p = params(); ambient_only(&mut p, 0.35); if false { p.cast_shadows = true; }
            p
        });

        assert!(
            (with_shadow[idx] - 0.35).abs() < 1e-3,
            "被完全遮挡时应只剩环境项: {}",
            with_shadow[idx]
        );
        assert!(no_shadow[idx] > with_shadow[idx], "关闭阴影应有直射光贡献");
    }

    #[test]
    fn out_of_radius_light_contributes_nothing() {
        let (d, solid, fill) = grid5(|x, y, z| if x == 2 && y == 2 && z == 2 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        let lights = [Light { x: 40.0, y: 2.5, z: 2.5, rgb: 0xFFFFFF, intensity: 8.0, decay: 2.0, radius: 4.0 }];
        let mask = mask_at(&d, 2, 2, 2, 1 << 0);
        let (shade, _) = shade_faces(&g, &mask, &lights, &[1.0], {
            let mut p = params(); ambient_only(&mut p, 0.2); if false { p.cast_shadows = true; }
            p
        });
        let idx = 2 * d.stride_yz() + 2 * d.size_z + 2;
        assert!((shade[idx] - 0.2).abs() < 1e-3);
    }

    #[test]
    fn tonemap_is_bounded_and_zero_safe() {
        assert_eq!(tonemap(0.0), 0.0);
        assert_eq!(tonemap(-5.0), 0.0);
        assert!(tonemap(1e9) < 1.0);
        assert!(tonemap(f32::NAN) == 0.0);
        assert!((tonemap(1.0) - 0.5).abs() < 1e-6);
    }

    #[test]
    fn sanitize_rejects_nan() {
        let l = Light { x: 0.0, y: 0.0, z: 0.0, rgb: 0, intensity: f32::NAN, decay: f32::NAN, radius: -1.0 }
            .sanitized();
        assert_eq!(l.intensity, 0.0);
        assert_eq!(l.decay, 2.0);
        assert_eq!(l.radius, 0.0);
    }

    #[test]
    fn alpha_scales_contribution() {
        let (d, solid, fill) = grid5(|x, y, z| if x == 2 && y == 2 && z == 2 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        let lights = [light_at(2.5, 2.5, 8.0)];
        let mask = mask_at(&d, 2, 2, 2, 1 << 4);
        let idx = 2 * d.stride_yz() + 2 * d.size_z + 2;
        let (full, _) = shade_faces(&g, &mask, &lights, &[1.0], {
            let mut p = params(); ambient_only(&mut p, 0.05); if false { p.cast_shadows = true; }
            p
        });
        let (half, _) = shade_faces(&g, &mask, &lights, &[0.5], {
            let mut p = params(); ambient_only(&mut p, 0.05); if false { p.cast_shadows = true; }
            p
        });
        assert!(full[idx] > half[idx], "full={} half={}", full[idx], half[idx]);
        assert!((half[idx] - 0.05).abs() > 1e-6, "半强度仍应有直射贡献");
    }

    // ---------------------------------------------------------------- T2 新特性

    /// 太阳（方向光）：朝向太阳的面更亮，背向的只剩环境。
    #[test]
    fn sun_lights_facing_faces_only() {
        let (d, solid, fill) = grid5(|x, y, z| if x == 2 && y == 2 && z == 2 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        let idx = 2 * d.stride_yz() + 2 * d.size_z + 2;

        let mut p = params();
        p.ambient = 0.1;
        p.ambient_horizon = 1.0;
        p.ao_strength = 0.0;
        p.wrap = 0.0;
        p.shadow_softness = 0.0;          // 硬阴影便于精确比较
        p.shadow_samples = 1;
        p.sun = Sun { dir: [0.0, 0.0, -1.0], rgb: 0xFFFFFF, intensity: 2.0,
                      softness: 0.0, enabled: true };

        // +Z 面朝太阳（太阳在 +Z 方向的天空，光向 −Z 传播）
        let mask_pz = mask_at(&d, 2, 2, 2, 1 << 4);
        let (lit, _) = shade_faces(&g, &mask_pz, &[], &[], p);
        // −Z 面背向太阳
        let mask_nz = mask_at(&d, 2, 2, 2, 1 << 5);
        let (unlit, _) = shade_faces(&g, &mask_nz, &[], &[], p);

        assert!(lit[idx] > unlit[idx], "朝阳面应更亮: {} vs {}", lit[idx], unlit[idx]);
        assert!((unlit[idx] - 0.1).abs() < 1e-3, "背阳面应只剩环境: {}", unlit[idx]);
        // 无遮挡时 E = cos(1.0) * I(2.0) * luma(1.0) = 2.0 → Reinhard = 2/3
        let expected = 0.1 + 0.9 * (2.0f32 / 3.0);
        assert!((lit[idx] - expected).abs() < 0.01, "朝阳面数值异常: {} vs {}", lit[idx], expected);
    }

    /// 太阳被遮挡时应只剩环境项。
    #[test]
    fn sun_is_occluded_by_geometry() {
        // 受光块在 (2,2,2)，其 +Z 面心为 (2.5,2.5,3.0)；太阳在 +Z 方向的天空
        // （光向 −Z 传播）→ 遮挡物必须放在光线路径上，即 (2,2,3)
        let (d, solid, fill) = grid5(|x, y, z| {
            if y == 2 && (x == 2 && (z == 2 || z == 3)) { 255 } else { 0 }
        });
        let g = Grid::new(d, &solid, &fill);

        let mut p = params();
        p.ambient = 0.1;
        p.ambient_horizon = 1.0;
        p.ao_strength = 0.0;
        p.wrap = 0.0;
        p.shadow_softness = 0.0;
        p.shadow_samples = 1;
        p.sun = Sun { dir: [0.0, 0.0, -1.0], rgb: 0xFFFFFF, intensity: 2.0,
                      softness: 0.0, enabled: true };

        let mask = mask_at(&d, 2, 2, 2, 1 << 4);
        let (shaded, _) = shade_faces(&g, &mask, &[], &[], p);
        let idx = 2 * d.stride_yz() + 2 * d.size_z + 2;
        assert!((shaded[idx] - 0.1).abs() < 1e-3, "被墙挡住应只剩环境: {}", shaded[idx]);
    }

    /// 半球环境：朝上的面比朝下的面亮（天光来自上方）。
    #[test]
    fn hemisphere_ambient_prefers_upward_faces() {
        let (d, solid, fill) = grid5(|x, y, z| if x == 2 && y == 2 && z == 2 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        let idx = 2 * d.stride_yz() + 2 * d.size_z + 2;
        let mut p = params();
        p.ambient = 0.4;
        p.ambient_horizon = 0.5;
        p.ao_strength = 0.0;
        p.cast_shadows = false;
        p.wrap = 0.0;
        p.sun.enabled = false;

        let (up, _) = shade_faces(&g, &mask_at(&d, 2, 2, 2, 1 << 2), &[], &[], p);   // +Y
        let (down, _) = shade_faces(&g, &mask_at(&d, 2, 2, 2, 1 << 3), &[], &[], p); // −Y
        let (side, _) = shade_faces(&g, &mask_at(&d, 2, 2, 2, 1 << 4), &[], &[], p); // +Z

        assert!((up[idx] - 0.4).abs() < 1e-3, "朝上应取天顶值: {}", up[idx]);
        assert!(side[idx] < up[idx], "侧面应比朝上暗: {} vs {}", side[idx], up[idx]);
        assert!(down[idx] < side[idx], "朝下应最暗: {} vs {}", down[idx], side[idx]);
    }

    /// AO：贴墙的面比开阔面暗。
    #[test]
    fn ambient_occlusion_darkens_enclosed_faces() {
        // 在 x=4 立一堵墙，比较 x=3 处朝 +X 的面（贴墙）与 x=1 处朝 +X 的面（开阔）
        let (d, solid, fill) = grid5(|x, y, z| {
            if x == 4 || (x == 3 && y == 2 && z == 2) || (x == 1 && y == 2 && z == 2) { 255 } else { 0 }
        });
        let g = Grid::new(d, &solid, &fill);
        let mut p = params();
        p.ambient = 0.4;
        p.ambient_horizon = 1.0;
        p.ao_strength = 1.0;               // 拉满 AO 便于观察差异
        p.cast_shadows = false;
        p.wrap = 0.0;
        p.sun.enabled = false;

        let (near, _) = shade_faces(&g, &mask_at(&d, 3, 2, 2, 1 << 0), &[], &[], p);
        let (far, _) = shade_faces(&g, &mask_at(&d, 1, 2, 2, 1 << 0), &[], &[], p);
        let i_near = 3 * d.stride_yz() + 2 * d.size_z + 2;
        let i_far = d.stride_yz() + 2 * d.size_z + 2;
        assert!(near[i_near] < far[i_far], "贴墙面应更暗: {} vs {}", near[i_near], far[i_far]);
    }

    /// 半兰伯特包裹：把明暗交界线提亮，但不改变完全背光的下限。
    #[test]
    fn wrap_lifts_terminator_without_brightening_backfaces() {
        assert!((apply_wrap(1.0, 0.0) - 1.0).abs() < 1e-6);
        assert_eq!(apply_wrap(-0.5, 0.0), 0.0);
        assert!((apply_wrap(0.0, 0.2) - 0.2 / 1.2).abs() < 1e-6);
        assert_eq!(apply_wrap(-1.0, 0.2), 0.0);
        assert!(apply_wrap(0.05, 0.2) > 0.0, "包裹后轻微背光仍有一点贡献");
    }

    /// 环境项与 AO 的合成：AO=0 时等价于半球项；AO 越小环境越暗。
    #[test]
    fn hemisphere_ambient_blends_ao() {
        let n_up = [0.0, 1.0, 0.0];
        let no_ao = hemisphere_ambient(0.4, 0.5, 1.0, 1.0, n_up);
        assert!((no_ao - 0.4).abs() < 1e-6, "AO=1（全开阔）应等于天顶值: {no_ao}");
        let dark = hemisphere_ambient(0.4, 0.5, 1.0, 0.0, n_up);
        assert!(dark < no_ao, "AO=0 应更暗: {dark} vs {no_ao}");
        let half = hemisphere_ambient(0.4, 0.5, 0.5, 0.0, n_up);
        assert!(half > dark && half < no_ao, "AO 强度应线性内插: {half}");
    }

    /// 太阳关闭时结果应与旧行为一致（半球/AO 之外无额外贡献）。
    #[test]
    fn disabled_sun_contributes_nothing() {
        let (d, solid, fill) = grid5(|x, y, z| if x == 2 && y == 2 && z == 2 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        let idx = 2 * d.stride_yz() + 2 * d.size_z + 2;
        let mask = mask_at(&d, 2, 2, 2, 1 << 4);

        let mut with_sun = params();
        with_sun.sun = Sun { intensity: 5.0, enabled: false, ..Sun::default() };
        let mut without = params();
        without.sun = Sun { intensity: 0.0, enabled: false, ..Sun::default() };

        let (a, _) = shade_faces(&g, &mask, &[], &[], with_sun);
        let (b, _) = shade_faces(&g, &mask, &[], &[], without);
        assert!((a[idx] - b[idx]).abs() < 1e-6, "未启用的太阳不应有贡献");
    }

    /// 软阴影采样数不影响"完全无遮挡"的判定。
    #[test]
    fn soft_shadow_keeps_open_faces_lit() {
        let (d, solid, fill) = grid5(|x, y, z| if x == 2 && y == 2 && z == 2 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        let idx = 2 * d.stride_yz() + 2 * d.size_z + 2;
        let mask = mask_at(&d, 2, 2, 2, 1 << 4);
        let mut p = params();
        p.ambient = 0.1;
        p.ambient_horizon = 1.0;
        p.ao_strength = 0.0;
        p.wrap = 0.0;
        p.sun = Sun { dir: [0.0, 0.0, -1.0], rgb: 0xFFFFFF, intensity: 2.0,
                      softness: 1.5, enabled: true };
        p.shadow_softness = 1.5;
        p.shadow_samples = 16;
        let (lit, _) = shade_faces(&g, &mask, &[], &[], p);
        let expected = 0.1 + 0.9 * (2.0f32 / 3.0);
        assert!((lit[idx] - expected).abs() < 0.01,
            "开阔处软阴影不应误判为遮挡: {} vs {}", lit[idx], expected);
    }

    // ---------------------------------------------------------------- 颜色（有色光影）

    /// 线性 RGB：白 = (1,1,1)，黑 = (0,0,0)，且单调。
    #[test]
    fn linear_rgb_matches_srgb_conversion() {
        let white = Light { rgb: 0xFFFFFF, ..light_at(0.0, 0.0, 0.0) };
        let c = white.linear_rgb();
        for v in c {
            assert!((v - 1.0).abs() < 1e-6, "白色线性分量应为 1: {v}");
        }
        let black = Light { rgb: 0x000000, ..light_at(0.0, 0.0, 0.0) };
        assert_eq!(black.linear_rgb(), [0.0, 0.0, 0.0]);
        // sRGB 128 → 线性 ≈ 0.2159（非线性传递函数）
        let mid = Light { rgb: 0x808080, ..light_at(0.0, 0.0, 0.0) };
        let m = mid.linear_rgb()[0];
        assert!((m - 0.2159).abs() < 0.002, "中灰线性值异常: {m}");
    }


    /// **核心回归**：有色光必须与白光产生不同结果（修复前完全相同）。
    #[test]
    fn colored_light_changes_shading() {
        let (d, solid, fill) = grid5(|x, y, z| if x == 2 && y == 2 && z == 2 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        let idx = 2 * d.stride_yz() + 2 * d.size_z + 2;
        let mask = mask_at(&d, 2, 2, 2, 1 << 4);

        let mut p = params();
        p.ambient = 0.0;
        p.ambient_horizon = 1.0;
        p.ao_strength = 0.0;
        p.wrap = 0.0;
        p.cast_shadows = false;
        p.sun.enabled = false;

        let shade_of = |rgb: u32| {
            let lights = [Light { x: 2.5, y: 2.5, z: 8.0, rgb, intensity: 8.0,
                                  decay: 2.0, radius: 32.0 }];
            shade_faces(&g, &mask, &lights, &[1.0], p).0[idx]
        };

        let white = shade_of(0xFFFFFF);
        let red = shade_of(0xFF0000);
        let green = shade_of(0x00FF00);
        let blue = shade_of(0x0000FF);

        assert!(white > red && white > green && white > blue, "白光应最亮");
        // Rec.709 亮度序：绿 > 红 > 蓝
        assert!(green > red && red > blue,
            "亮度序应为 绿>红>蓝: g={green} r={red} b={blue}");
        // 修复前四者相同；现在至少有一个不同（实际都不同）
        assert!((red - blue).abs() > 1e-6, "有色光必须产生不同结果");
    }

    /// 逐通道累积：单色光只应点亮对应通道。
    #[test]
    fn accumulate_weights_per_channel() {
        let red = Light { rgb: 0xFF0000, ..light_at(0.0, 0.0, 0.0) };
        let mut acc = [0.0f32; 3];
        red.accumulate(&mut acc, 2.0);
        assert!((acc[0] - 2.0).abs() < 1e-5, "R 通道应被点亮: {acc:?}");
        assert!(acc[1] < 1e-6 && acc[2] < 1e-6, "G/B 应为 0: {acc:?}");

        let cyan = Light { rgb: 0x00FFFF, ..light_at(0.0, 0.0, 0.0) };
        let mut acc2 = [0.0f32; 3];
        cyan.accumulate(&mut acc2, 1.0);
        assert!(acc2[0] < 1e-6 && (acc2[1] - 1.0).abs() < 1e-5 && (acc2[2] - 1.0).abs() < 1e-5);
    }

    /// 太阳颜色同样参与（修复前被 luma 压成灰）。
    #[test]
    fn sun_color_changes_shading() {
        let (d, solid, fill) = grid5(|x, y, z| if x == 2 && y == 2 && z == 2 { 255 } else { 0 });
        let g = Grid::new(d, &solid, &fill);
        let idx = 2 * d.stride_yz() + 2 * d.size_z + 2;
        let mask = mask_at(&d, 2, 2, 2, 1 << 2); // +Y 面

        let mut p = params();
        p.ambient = 0.0;
        p.ambient_horizon = 1.0;
        p.ao_strength = 0.0;
        p.wrap = 0.0;
        p.cast_shadows = false;

        let shade_of = |rgb: u32| {
            let mut q = p;
            q.sun = Sun { dir: [0.0, -1.0, 0.0], rgb, intensity: 2.0,
                          softness: 0.0, enabled: true };
            shade_faces(&g, &mask, &[], &[], q).0[idx]
        };
        let white = shade_of(0xFFFFFF);
        let red = shade_of(0xFF0000);
        assert!(white > red, "白光应亮于红光: {white} vs {red}");
        assert!((red - shade_of(0xFF0000)).abs() < 1e-9, "确定性");
    }
}
