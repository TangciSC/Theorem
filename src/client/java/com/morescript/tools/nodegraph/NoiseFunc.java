/*
 * SPDX-FileCopyrightText: 2023 Blender Authors
 * SPDX-License-Identifier: GPL-2.0-or-later
 *
 * 算法与数值移植自 Blender(数学公式/枚举常量不受版权保护);
 * 实现为独立 Java 编写,2026 MoreScript 修改。GPL-2.0-or-later 允许按 GPL-3.0 使用。
 */
package com.morescript.tools.nodegraph;

import net.minecraft.resources.Identifier;

/**
 * 纯 Java 噪声函数 —— 按 Blender blenlib/intern/noise.cc 重构。
 *
 * 语义对齐 Blender Noise Texture 节点:
 *  - 基础 perlin 返回 [-1,1], 无隐藏频率系数(频率由调用方乘 Scale 显式控制)
 *  - perlinSigned: 坐标 mod 100000 精度保护 + 维度缩放系数(1D:0.25 / 2D:0.6616 / 3D:0.9820 / 4D:0.8344)
 *  - 5 种分形: fbm / multi-fractal / hetero-terrain / hybrid-multi-fractal / ridged-multi-fractal
 *  - distortion: 每轴独立随机偏移种子的 perlin 扭曲
 *  - float3 分形(Color 输出): 3 通道独立随机偏移种子
 */
public final class NoiseFunc {

    // ==================================================================
    // 基础 perlin(无隐藏系数, 返回 [-1,1])
    // ==================================================================

    /** 3D Perlin 噪声, 返回 [-1,1](坐标原样使用, 频率由调用方控制)。 */
    public static double perlinNoise(double px, double py, double pz, long seed) {
        int xi = (int) Math.floor(px);
        int yi = (int) Math.floor(py);
        int zi = (int) Math.floor(pz);

        double xf = px - xi;
        double yf = py - yi;
        double zf = pz - zi;

        double u = smootherstep(xf);
        double v = smootherstep(yf);
        double w = smootherstep(zf);

        double hx, hy, hz, len;

        hx = hash(xi + 0.1, yi, zi, seed) * 2.0 - 1.0;
        hy = hash(xi, yi + 0.1, zi, seed) * 2.0 - 1.0;
        hz = hash(xi, yi, zi + 0.1, seed) * 2.0 - 1.0;
        len = Math.sqrt(hx * hx + hy * hy + hz * hz);
        if (len < 0.001) len = 1.0;
        double g000x = hx / len, g000y = hy / len, g000z = hz / len;

        hx = hash(xi + 1.1, yi, zi, seed) * 2.0 - 1.0;
        hy = hash(xi + 1, yi + 0.1, zi, seed) * 2.0 - 1.0;
        hz = hash(xi + 1, yi, zi + 0.1, seed) * 2.0 - 1.0;
        len = Math.sqrt(hx * hx + hy * hy + hz * hz);
        if (len < 0.001) len = 1.0;
        double g100x = hx / len, g100y = hy / len, g100z = hz / len;

        hx = hash(xi + 0.1, yi + 1, zi, seed) * 2.0 - 1.0;
        hy = hash(xi, yi + 1.1, zi, seed) * 2.0 - 1.0;
        hz = hash(xi, yi + 1, zi + 0.1, seed) * 2.0 - 1.0;
        len = Math.sqrt(hx * hx + hy * hy + hz * hz);
        if (len < 0.001) len = 1.0;
        double g010x = hx / len, g010y = hy / len, g010z = hz / len;

        hx = hash(xi + 1.1, yi + 1, zi, seed) * 2.0 - 1.0;
        hy = hash(xi + 1, yi + 1.1, zi, seed) * 2.0 - 1.0;
        hz = hash(xi + 1, yi + 1, zi + 0.1, seed) * 2.0 - 1.0;
        len = Math.sqrt(hx * hx + hy * hy + hz * hz);
        if (len < 0.001) len = 1.0;
        double g110x = hx / len, g110y = hy / len, g110z = hz / len;

        hx = hash(xi + 0.1, yi, zi + 1, seed) * 2.0 - 1.0;
        hy = hash(xi, yi + 0.1, zi + 1, seed) * 2.0 - 1.0;
        hz = hash(xi, yi, zi + 1.1, seed) * 2.0 - 1.0;
        len = Math.sqrt(hx * hx + hy * hy + hz * hz);
        if (len < 0.001) len = 1.0;
        double g001x = hx / len, g001y = hy / len, g001z = hz / len;

        hx = hash(xi + 1.1, yi, zi + 1, seed) * 2.0 - 1.0;
        hy = hash(xi + 1, yi + 0.1, zi + 1, seed) * 2.0 - 1.0;
        hz = hash(xi + 1, yi, zi + 1.1, seed) * 2.0 - 1.0;
        len = Math.sqrt(hx * hx + hy * hy + hz * hz);
        if (len < 0.001) len = 1.0;
        double g101x = hx / len, g101y = hy / len, g101z = hz / len;

        hx = hash(xi + 0.1, yi + 1, zi + 1, seed) * 2.0 - 1.0;
        hy = hash(xi, yi + 1.1, zi + 1, seed) * 2.0 - 1.0;
        hz = hash(xi, yi + 1, zi + 1.1, seed) * 2.0 - 1.0;
        len = Math.sqrt(hx * hx + hy * hy + hz * hz);
        if (len < 0.001) len = 1.0;
        double g011x = hx / len, g011y = hy / len, g011z = hz / len;

        hx = hash(xi + 1.1, yi + 1, zi + 1, seed) * 2.0 - 1.0;
        hy = hash(xi + 1, yi + 1.1, zi + 1, seed) * 2.0 - 1.0;
        hz = hash(xi + 1, yi + 1, zi + 1.1, seed) * 2.0 - 1.0;
        len = Math.sqrt(hx * hx + hy * hy + hz * hz);
        if (len < 0.001) len = 1.0;
        double g111x = hx / len, g111y = hy / len, g111z = hz / len;

        double n000 = g000x * xf + g000y * yf + g000z * zf;
        double n100 = g100x * (xf - 1) + g100y * yf + g100z * zf;
        double n010 = g010x * xf + g010y * (yf - 1) + g010z * zf;
        double n110 = g110x * (xf - 1) + g110y * (yf - 1) + g110z * zf;
        double n001 = g001x * xf + g001y * yf + g001z * (zf - 1);
        double n101 = g101x * (xf - 1) + g101y * yf + g101z * (zf - 1);
        double n011 = g011x * xf + g011y * (yf - 1) + g011z * (zf - 1);
        double n111 = g111x * (xf - 1) + g111y * (yf - 1) + g111z * (zf - 1);

        return mix(
            mix(mix(n000, n100, u), mix(n010, n110, u), v),
            mix(mix(n001, n101, u), mix(n011, n111, u), v),
            w
        );
    }

    /** 2D Perlin 噪声(4 格点插值), 返回 [-1,1]。 */
    public static double perlinNoise2(double px, double py, long seed) {
        int xi = (int) Math.floor(px);
        int yi = (int) Math.floor(py);
        double xf = px - xi;
        double yf = py - yi;
        double u = smootherstep(xf);
        double v = smootherstep(yf);

        double g00x = hash(xi + 0.1, yi, 0, seed) * 2.0 - 1.0;
        double g00y = hash(xi, yi + 0.1, 0, seed) * 2.0 - 1.0;
        double l = Math.sqrt(g00x * g00x + g00y * g00y);
        if (l < 0.001) l = 1.0;
        double g00xx = g00x / l, g00yy = g00y / l;

        double g10x = hash(xi + 1.1, yi, 0, seed) * 2.0 - 1.0;
        double g10y = hash(xi + 1, yi + 0.1, 0, seed) * 2.0 - 1.0;
        l = Math.sqrt(g10x * g10x + g10y * g10y);
        if (l < 0.001) l = 1.0;
        double g10xx = g10x / l, g10yy = g10y / l;

        double g01x = hash(xi + 0.1, yi + 1, 0, seed) * 2.0 - 1.0;
        double g01y = hash(xi, yi + 1.1, 0, seed) * 2.0 - 1.0;
        l = Math.sqrt(g01x * g01x + g01y * g01y);
        if (l < 0.001) l = 1.0;
        double g01xx = g01x / l, g01yy = g01y / l;

        double g11x = hash(xi + 1.1, yi + 1, 0, seed) * 2.0 - 1.0;
        double g11y = hash(xi + 1, yi + 1.1, 0, seed) * 2.0 - 1.0;
        l = Math.sqrt(g11x * g11x + g11y * g11y);
        if (l < 0.001) l = 1.0;
        double g11xx = g11x / l, g11yy = g11y / l;

        double n00 = g00xx * xf + g00yy * yf;
        double n10 = g10xx * (xf - 1) + g10yy * yf;
        double n01 = g01xx * xf + g01yy * (yf - 1);
        double n11 = g11xx * (xf - 1) + g11yy * (yf - 1);

        return mix(mix(n00, n10, u), mix(n01, n11, u), v);
    }

    /** 1D Perlin 噪声(2 格点插值), 返回 [-1,1]。 */
    public static double perlinNoise1(double px, long seed) {
        int xi = (int) Math.floor(px);
        double xf = px - xi;
        double u = smootherstep(xf);
        double g0 = hash(xi + 0.1, 0, 0, seed) * 2.0 - 1.0;
        double g1 = hash(xi + 1.1, 0, 0, seed) * 2.0 - 1.0;
        return mix(g0 * xf, g1 * (xf - 1), u);
    }

    /** 4D Perlin 噪声(16 格点超立方体插值), 返回 [-1,1]。 */
    public static double perlinNoise4(double px, double py, double pz, double pw, long seed) {
        int xi = (int) Math.floor(px);
        int yi = (int) Math.floor(py);
        int zi = (int) Math.floor(pz);
        int wi = (int) Math.floor(pw);
        double xf = px - xi, yf = py - yi, zf = pz - zi, wf = pw - wi;
        double u = smootherstep(xf), v = smootherstep(yf), t = smootherstep(zf), s = smootherstep(wf);

        double result = 0.0;
        for (int di = 0; di < 2; di++) {
            for (int dj = 0; dj < 2; dj++) {
                for (int dk = 0; dk < 2; dk++) {
                    for (int dl = 0; dl < 2; dl++) {
                        double gx = hash(xi + di + 0.1, yi + dj, zi + dk, wi + dl, seed) * 2.0 - 1.0;
                        double gy = hash(xi + di, yi + dj + 0.1, zi + dk, wi + dl, seed) * 2.0 - 1.0;
                        double gz = hash(xi + di, yi + dj, zi + dk + 0.1, wi + dl, seed) * 2.0 - 1.0;
                        double gw = hash(xi + di, yi + dj, zi + dk, wi + dl + 0.1, seed) * 2.0 - 1.0;
                        double len = Math.sqrt(gx * gx + gy * gy + gz * gz + gw * gw);
                        if (len < 0.001) len = 1.0;
                        double dx = xf - di, dy = yf - dj, dz = zf - dk, dw = wf - dl;
                        double n = (gx / len) * dx + (gy / len) * dy + (gz / len) * dz + (gw / len) * dw;
                        double weight = (di == 0 ? 1 - u : u) * (dj == 0 ? 1 - v : v)
                            * (dk == 0 ? 1 - t : t) * (dl == 0 ? 1 - s : s);
                        result += n * weight;
                    }
                }
            }
        }
        return result;
    }

    // ==================================================================
    // perlinSigned(坐标 mod 100000 精度保护 + 维度缩放系数)
    // ==================================================================

    /** 有符号 perlin, 返回 [-1,1](Blender 610-660 行)。 */
    public static double perlinSigned(double[] p, int dim, long seed) {
        double[] q = new double[dim];
        for (int i = 0; i < dim; i++) {
            double pc = Math.abs(p[i]) >= 1000000.0 ? 0.5 : 0.0;
            q[i] = mod(p[i], 100000.0) + pc;
        }
        double n = switch (dim) {
            case 1 -> perlinNoise1(q[0], seed);
            case 2 -> perlinNoise2(q[0], q[1], seed);
            case 3 -> perlinNoise(q[0], q[1], q[2], seed);
            default -> perlinNoise4(q[0], q[1], q[2], q[3], seed);
        };
        double scale = switch (dim) {
            case 1 -> 0.2500;
            case 2 -> 0.6616;
            case 3 -> 0.9820;
            default -> 0.8344;
        };
        return n * scale;
    }

    // ==================================================================
    // 5 种分形(Blender noise.cc 684-840 行)
    // ==================================================================

    /** fBM = Fractal Brownian Motion(687-721 行)。normalize 时输出 [0,1]。 */
    public static double perlinFbm(double[] p, int dim, double detail, double roughness,
                                   double lacunarity, boolean normalize, long seed) {
        double fscale = 1.0;
        double amp = 1.0;
        double maxamp = 0.0;
        double sum = 0.0;
        for (int i = 0; i <= (int) detail; i++) {
            double t = perlinSigned(scaled(p, dim, fscale), dim, seed);
            sum += t * amp;
            maxamp += amp;
            amp *= roughness;
            fscale *= lacunarity;
        }
        double rmd = detail - Math.floor(detail);
        if (rmd != 0.0) {
            double t = perlinSigned(scaled(p, dim, fscale), dim, seed);
            double sum2 = sum + t * amp;
            return normalize ? mix(0.5 * sum / maxamp + 0.5, 0.5 * sum2 / (maxamp + amp) + 0.5, rmd)
                : mix(sum, sum2, rmd);
        }
        return normalize ? 0.5 * sum / maxamp + 0.5 : sum;
    }

    /** 多重分形(737-754 行): 乘积型。 */
    public static double perlinMultiFractal(double[] p, int dim, double detail, double roughness,
                                            double lacunarity, long seed) {
        double value = 1.0;
        double pwr = 1.0;
        for (int i = 0; i <= (int) detail; i++) {
            value *= (pwr * perlinSigned(p, dim, seed) + 1.0);
            pwr *= roughness;
            p = scaled(p, dim, lacunarity);
        }
        double rmd = detail - Math.floor(detail);
        if (rmd != 0.0) {
            value *= (rmd * pwr * perlinSigned(p, dim, seed) + 1.0);
        }
        return value;
    }

    /** 异质地形(757-780 行): 带 offset 的增量。 */
    public static double perlinHeteroTerrain(double[] p, int dim, double detail, double roughness,
                                             double lacunarity, double offset, long seed) {
        double pwr = roughness;
        double value = offset + perlinSigned(p, dim, seed);
        p = scaled(p, dim, lacunarity);
        for (int i = 1; i <= (int) detail; i++) {
            double increment = (perlinSigned(p, dim, seed) + offset) * pwr * value;
            value += increment;
            pwr *= roughness;
            p = scaled(p, dim, lacunarity);
        }
        double rmd = detail - Math.floor(detail);
        if (rmd != 0.0) {
            double increment = (perlinSigned(p, dim, seed) + offset) * pwr * value;
            value += rmd * increment;
        }
        return value;
    }

    /** 混合多重分形(783-812 行): weight 衰减。 */
    public static double perlinHybridMultiFractal(double[] p, int dim, double detail, double roughness,
                                                  double lacunarity, double offset, double gain, long seed) {
        double pwr = 1.0;
        double value = 0.0;
        double weight = 1.0;
        for (int i = 0; (weight > 0.001) && (i <= (int) detail); i++) {
            weight = Math.min(weight, 1.0);
            double signal = (perlinSigned(p, dim, seed) + offset) * pwr;
            pwr *= roughness;
            value += weight * signal;
            weight *= gain * signal;
            p = scaled(p, dim, lacunarity);
        }
        double rmd = detail - Math.floor(detail);
        if ((rmd != 0.0) && (weight > 0.001)) {
            weight = Math.min(weight, 1.0);
            double signal = (perlinSigned(p, dim, seed) + offset) * pwr;
            value += rmd * weight * signal;
        }
        return value;
    }

    /** 山脊多重分形(815-840 行): (offset-|n|)² 加权。 */
    public static double perlinRidgedMultiFractal(double[] p, int dim, double detail, double roughness,
                                                  double lacunarity, double offset, double gain, long seed) {
        double pwr = roughness;
        double signal = offset - Math.abs(perlinSigned(p, dim, seed));
        signal *= signal;
        double value = signal;
        double weight = 1.0;
        for (int i = 1; i <= (int) detail; i++) {
            p = scaled(p, dim, lacunarity);
            weight = clamp(signal * gain, 0.0, 1.0);
            signal = offset - Math.abs(perlinSigned(p, dim, seed));
            signal *= signal;
            signal *= weight;
            value += signal * pwr;
            pwr *= roughness;
        }
        return value;
    }

    /** 类型分发(Blender perlin_select, 843-877 行)。type: multifractal/fbm/hybrid/ridged/hetero。 */
    public static double perlinSelect(double[] p, int dim, double detail, double roughness, double lacunarity,
                                      double offset, double gain, String type, boolean normalize, long seed) {
        return switch (type == null ? "fbm" : type) {
            case "multifractal" -> perlinMultiFractal(p, dim, detail, roughness, lacunarity, seed);
            case "hybrid" -> perlinHybridMultiFractal(p, dim, detail, roughness, lacunarity, offset, gain, seed);
            case "ridged" -> perlinRidgedMultiFractal(p, dim, detail, roughness, lacunarity, offset, gain, seed);
            case "hetero" -> perlinHeteroTerrain(p, dim, detail, roughness, lacunarity, offset, seed);
            default -> perlinFbm(p, dim, detail, roughness, lacunarity, normalize, seed);
        };
    }

    // ==================================================================
    // Distortion 与 Color 输出(Blender 885-1029 行)
    // ==================================================================

    /** 随机坐标偏移(100 + hash×100), group 为偏移组号(每轴独立)。 */
    public static double[] randomOffset(long seed, int group, int dim) {
        double[] r = new double[dim];
        for (int k = 0; k < dim; k++) {
            r[k] = 100.0 + hash(group, k, 0, seed) * 100.0;
        }
        return r;
    }

    /** 坐标扭曲: 每轴一个带独立随机偏移的 perlin_signed × strength(917-933 行)。 */
    public static double[] perlinDistortion(double[] p, int dim, double strength, long seed) {
        double[] d = new double[dim];
        for (int i = 0; i < dim; i++) {
            double[] off = randomOffset(seed, i, dim);
            double[] q = new double[dim];
            for (int k = 0; k < dim; k++) q[k] = p[k] + off[k];
            d[i] = perlinSigned(q, dim, seed) * strength;
        }
        return d;
    }

    /** 扭曲后分形(946-958 行): 坐标 += 扭曲, 再按类型分形。 */
    public static double perlinFractalDistorted(double[] p, int dim, double detail, double roughness,
                                                double lacunarity, double offset, double gain,
                                                double distortion, String type, boolean normalize, long seed) {
        double[] q = p;
        if (distortion != 0.0) {
            double[] d = perlinDistortion(p, dim, distortion, seed);
            q = new double[dim];
            for (int i = 0; i < dim; i++) q[i] = p[i] + d[i];
        }
        return perlinSelect(q, dim, detail, roughness, lacunarity, offset, gain, type, normalize, seed);
    }

    /** 3 通道分形(Color 输出, 1000-1029 行): 每通道独立随机偏移种子。 */
    public static double[] perlinFloat3FractalDistorted(double[] p, int dim, double detail, double roughness,
                                                        double lacunarity, double offset, double gain,
                                                        double distortion, String type, boolean normalize, long seed) {
        double[] out = new double[3];
        for (int c = 0; c < 3; c++) {
            double[] q = p.clone();
            if (distortion != 0.0) {
                double[] d = perlinDistortion(q, dim, distortion, seed);
                for (int i = 0; i < dim; i++) q[i] += d[i];
            }
            double[] off = randomOffset(seed, dim + c, dim);   // 通道间去相关的固定偏移组
            for (int i = 0; i < dim; i++) q[i] += off[i];
            out[c] = perlinSelect(q, dim, detail, roughness, lacunarity, offset, gain, type, normalize, seed);
        }
        return out;
    }

    /** 白噪声, 返回 [0, 1]。 */
    public static double whiteNoise(double px, double py, double pz, long seed) {
        return hash(px, py, pz, seed);
    }

    /** 白噪声(1-4 维, Blender node_shader_tex_white_noise.cc): 坐标哈希 → [0,1]。 */
    public static double whiteNoise(double[] p, int dim, long seed) {
        return switch (dim) {
            case 1 -> hash(p[0], 0, 0, seed);
            case 2 -> hash(p[0], p[1], 0, seed);
            case 4 -> hash(p[0], p[1], p[2], p[3], seed);
            default -> hash(p[0], p[1], p[2], seed);
        };
    }

    /** 白噪声 Color(3 通道独立哈希, 通道间坐标偏移去相关)。 */
    public static double[] whiteNoiseColor(double[] p, int dim, long seed) {
        double[] c = new double[3];
        for (int ch = 0; ch < 3; ch++) {
            double[] q = p.clone();
            q[0] += ch * 0.137;
            c[ch] = whiteNoise(q, dim, seed);
        }
        return c;
    }

    // ==================================================================
    // Voronoi 噪声(Blender noise.cc 1149-2175 行)
    // ==================================================================

    public static final int VORONOI_METRIC_EUCLIDEAN = 0;
    public static final int VORONOI_METRIC_MANHATTAN = 1;
    public static final int VORONOI_METRIC_CHEBYCHEV = 2;
    public static final int VORONOI_METRIC_MINKOWSKI = 3;

    public static final int VORONOI_FEATURE_F1 = 0;
    public static final int VORONOI_FEATURE_F2 = 1;
    public static final int VORONOI_FEATURE_SMOOTH_F1 = 2;
    public static final int VORONOI_FEATURE_DISTANCE_TO_EDGE = 3;
    public static final int VORONOI_FEATURE_N_SPHERE_RADIUS = 4;

    /** Voronoi 求值输出: 距离/格点色/位置(x,y,z,w)。 */
    public static class VoronoiOutput {
        public double distance = 0.0;
        public final double[] color = new double[3];
        public final double[] position = new double[4];
    }

    /** 距离度量(Blender 1165-1232 行)。 */
    public static double voronoiDistance(int metric, double[] a, double[] b, double exponent) {
        int n = a.length;
        switch (metric) {
            case VORONOI_METRIC_MANHATTAN: {
                double s = 0;
                for (int i = 0; i < n; i++) s += Math.abs(a[i] - b[i]);
                return s;
            }
            case VORONOI_METRIC_CHEBYCHEV: {
                double m = 0;
                for (int i = 0; i < n; i++) m = Math.max(m, Math.abs(a[i] - b[i]));
                return m;
            }
            case VORONOI_METRIC_MINKOWSKI: {
                double s = 0;
                for (int i = 0; i < n; i++) s += Math.pow(Math.abs(a[i] - b[i]), exponent);
                return Math.pow(s, 1.0 / exponent);
            }
            default: {   // 欧几里得
                double s = 0;
                for (int i = 0; i < n; i++) { double d = a[i] - b[i]; s += d * d; }
                return Math.sqrt(s);
            }
        }
    }

    /** 最近点搜索用界距离: 欧几里得用平方加速(1234-1243 行)。 */
    private static double voronoiDistanceBound(int metric, double[] a, double[] b, double exponent) {
        if (metric == VORONOI_METRIC_EUCLIDEAN) {
            double s = 0;
            for (int i = 0; i < a.length; i++) { double d = a[i] - b[i]; s += d * d; }
            return s;
        }
        return voronoiDistance(metric, a, b, exponent);
    }

    /** 邻域遍历(offset 数组复用, 访问时立即消费)。 */
    private interface NeighborVisitor { void visit(int[] offset); }
    private static void foreachNeighbor(int dim, int[] offset, int idx, int lo, int hi, NeighborVisitor v) {
        if (idx == dim) { v.visit(offset); return; }
        for (int o = lo; o <= hi; o++) {
            offset[idx] = o;
            foreachNeighbor(dim, offset, idx + 1, lo, hi, v);
        }
    }

    /** 格点哈希 → 抖动偏移分量(每轴独立去相关)。 */
    private static double[] cellHash(double[] cell, int dim, long seed) {
        double[] h = new double[dim];
        for (int i = 0; i < dim; i++) {
            double[] q = cell.clone();
            q[i] += 0.137 * (i + 1);
            h[i] = hashOf(q, dim, seed);
        }
        return h;
    }

    /** 格点单值哈希(格点色用)。 */
    private static double[] cellColor(double[] cell, int dim, long seed) {
        double[] c = new double[3];
        for (int ch = 0; ch < 3; ch++) {
            double[] q = cell.clone();
            q[0] += ch * 0.137;
            c[ch] = hashOf(q, dim, seed);
        }
        return c;
    }

    private static double hashOf(double[] p, int dim, long seed) {
        return switch (dim) {
            case 1 -> hash(p[0], 0, 0, seed);
            case 2 -> hash(p[0], p[1], 0, seed);
            case 4 -> hash(p[0], p[1], p[2], p[3], seed);
            default -> hash(p[0], p[1], p[2], seed);
        };
    }

    /** F1(最近点, 1620-1650 行泛化)。 */
    public static VoronoiOutput voronoiF1(int metric, double[] p, double randomness, double exponent, long seed) {
        int dim = p.length;
        double[] cellPos = new double[dim], local = new double[dim];
        for (int i = 0; i < dim; i++) { cellPos[i] = Math.floor(p[i]); local[i] = p[i] - cellPos[i]; }
        final double[] minDist = { Double.MAX_VALUE };
        final int[] targetOffset = new int[dim];
        final double[][] targetPosition = { null };
        foreachNeighbor(dim, new int[dim], 0, -1, 1, off -> {
            double[] cell = new double[dim];
            double[] pt = new double[dim];
            for (int i = 0; i < dim; i++) { cell[i] = cellPos[i] + off[i]; pt[i] = off[i] + cellHash(cell, dim, seed)[i] * randomness; }
            double d = voronoiDistanceBound(metric, pt, local, exponent);
            if (d < minDist[0]) {
                minDist[0] = d;
                System.arraycopy(off, 0, targetOffset, 0, dim);
                targetPosition[0] = pt;
            }
        });
        VoronoiOutput out = new VoronoiOutput();
        out.distance = voronoiDistance(metric, targetPosition[0], local, exponent);
        double[] cell = new double[dim];
        for (int i = 0; i < dim; i++) cell[i] = cellPos[i] + targetOffset[i];
        System.arraycopy(cellColor(cell, dim, seed), 0, out.color, 0, 3);
        for (int i = 0; i < dim; i++) out.position[i] = targetPosition[0][i] + cellPos[i];
        return out;
    }

    /** F2(次近距离, 1317-1352 行泛化)。 */
    public static VoronoiOutput voronoiF2(int metric, double[] p, double randomness, double exponent, long seed) {
        int dim = p.length;
        double[] cellPos = new double[dim], local = new double[dim];
        for (int i = 0; i < dim; i++) { cellPos[i] = Math.floor(p[i]); local[i] = p[i] - cellPos[i]; }
        final double[] distF1 = { Double.MAX_VALUE }, distF2 = { Double.MAX_VALUE };
        final int[] offsetF1 = new int[dim], offsetF2 = new int[dim];
        final double[][] posF1 = { null }, posF2 = { null };
        foreachNeighbor(dim, new int[dim], 0, -1, 1, off -> {
            double[] cell = new double[dim];
            double[] pt = new double[dim];
            for (int i = 0; i < dim; i++) { cell[i] = cellPos[i] + off[i]; pt[i] = off[i] + cellHash(cell, dim, seed)[i] * randomness; }
            double d = voronoiDistanceBound(metric, pt, local, exponent);
            if (d < distF1[0]) {
                distF2[0] = distF1[0];
                distF1[0] = d;
                System.arraycopy(offsetF1, 0, offsetF2, 0, dim);
                System.arraycopy(off, 0, offsetF1, 0, dim);
                posF2[0] = posF1[0];
                posF1[0] = pt;
            } else if (d < distF2[0]) {
                distF2[0] = d;
                System.arraycopy(off, 0, offsetF2, 0, dim);
                posF2[0] = pt;
            }
        });
        VoronoiOutput out = new VoronoiOutput();
        out.distance = voronoiDistance(metric, posF2[0], local, exponent);
        double[] cell = new double[dim];
        for (int i = 0; i < dim; i++) cell[i] = cellPos[i] + offsetF2[i];
        System.arraycopy(cellColor(cell, dim, seed), 0, out.color, 0, 3);
        for (int i = 0; i < dim; i++) out.position[i] = posF2[0][i] + cellPos[i];
        return out;
    }

    /** Smooth F1(1279-1315 行泛化, 邻域 -2..2, smoothstep 混合)。 */
    public static VoronoiOutput voronoiSmoothF1(int metric, double[] p, double smoothness,
                                                double randomness, double exponent, long seed) {
        int dim = p.length;
        double[] cellPos = new double[dim], local = new double[dim];
        for (int i = 0; i < dim; i++) { cellPos[i] = Math.floor(p[i]); local[i] = p[i] - cellPos[i]; }
        final double[] smoothDist = { 0.0 };
        final double[] smoothPos = new double[4];
        final double[] smoothColor = new double[3];
        final double[] h = { -1.0 };
        foreachNeighbor(dim, new int[dim], 0, -2, 2, off -> {
            double[] cell = new double[dim];
            double[] pt = new double[dim];
            for (int i = 0; i < dim; i++) { cell[i] = cellPos[i] + off[i]; pt[i] = off[i] + cellHash(cell, dim, seed)[i] * randomness; }
            double d = voronoiDistance(metric, pt, local, exponent);
            h[0] = h[0] == -1.0 ? 1.0 : smoothstep(0.0, 1.0, 0.5 + 0.5 * (smoothDist[0] - d) / Math.max(smoothness, 1e-6));
            double correction = smoothness * h[0] * (1.0 - h[0]);
            smoothDist[0] = mix(smoothDist[0], d, h[0]) - correction;
            correction /= 1.0 + 3.0 * smoothness;
            double[] cc = cellColor(cell, dim, seed);
            for (int k = 0; k < 3; k++) smoothColor[k] = mix(smoothColor[k], cc[k], h[0]) - correction;
            for (int k = 0; k < dim; k++) smoothPos[k] = mix(smoothPos[k], pt[k], h[0]) - correction;
        });
        VoronoiOutput out = new VoronoiOutput();
        out.distance = smoothDist[0];
        System.arraycopy(smoothColor, 0, out.color, 0, 3);
        for (int i = 0; i < dim; i++) out.position[i] = cellPos[i] + smoothPos[i];
        return out;
    }

    /** 到最近边缘的距离(iquilezles voronoi lines, 1528-1567 行泛化)。 */
    public static double voronoiDistanceToEdge(int metric, double[] p, double randomness, double exponent, long seed) {
        int dim = p.length;
        double[] cellPos = new double[dim], local = new double[dim];
        for (int i = 0; i < dim; i++) { cellPos[i] = Math.floor(p[i]); local[i] = p[i] - cellPos[i]; }
        final double[] minDist = { Double.MAX_VALUE };
        final double[][] vectorToClosest = { null };
        foreachNeighbor(dim, new int[dim], 0, -1, 1, off -> {
            double[] cell = new double[dim];
            double[] vt = new double[dim];
            for (int i = 0; i < dim; i++) { cell[i] = cellPos[i] + off[i]; vt[i] = off[i] + cellHash(cell, dim, seed)[i] * randomness - local[i]; }
            double d = 0;
            for (int i = 0; i < dim; i++) d += vt[i] * vt[i];
            if (d < minDist[0]) { minDist[0] = d; vectorToClosest[0] = vt; }
        });
        final double[] minEdge = { Double.MAX_VALUE };
        foreachNeighbor(dim, new int[dim], 0, -1, 1, off -> {
            double[] cell = new double[dim];
            double[] vt = new double[dim];
            for (int i = 0; i < dim; i++) { cell[i] = cellPos[i] + off[i]; vt[i] = off[i] + cellHash(cell, dim, seed)[i] * randomness - local[i]; }
            double[] perp = new double[dim];
            double len2 = 0;
            for (int i = 0; i < dim; i++) { perp[i] = vt[i] - vectorToClosest[0][i]; len2 += perp[i] * perp[i]; }
            if (len2 > 0.0001) {
                double len = Math.sqrt(len2);
                double dot = 0;
                for (int i = 0; i < dim; i++) dot += (vectorToClosest[0][i] + vt[i]) / 2.0 * (perp[i] / len);
                minEdge[0] = Math.min(minEdge[0], Math.max(dot, 0.0));
            }
        });
        return minEdge[0];
    }

    /** N 球半径(最近点与其最近邻的距离/2, 1569-1611 行泛化)。 */
    public static double voronoiNSphereRadius(int metric, double[] p, double randomness, double exponent, long seed) {
        int dim = p.length;
        double[] cellPos = new double[dim], local = new double[dim];
        for (int i = 0; i < dim; i++) { cellPos[i] = Math.floor(p[i]); local[i] = p[i] - cellPos[i]; }
        final double[] minSq = { Double.MAX_VALUE };
        final double[][] closest = { null };
        final int[] closestOffset = new int[dim];
        foreachNeighbor(dim, new int[dim], 0, -1, 1, off -> {
            double[] cell = new double[dim];
            double[] pt = new double[dim];
            for (int i = 0; i < dim; i++) { cell[i] = cellPos[i] + off[i]; pt[i] = off[i] + cellHash(cell, dim, seed)[i] * randomness; }
            double d = 0;
            for (int i = 0; i < dim; i++) { double dd = pt[i] - local[i]; d += dd * dd; }
            if (d < minSq[0]) { minSq[0] = d; closest[0] = pt; System.arraycopy(off, 0, closestOffset, 0, dim); }
        });
        final double[] minSq2 = { Double.MAX_VALUE };
        final double[][] nearestToClosest = { null };
        foreachNeighbor(dim, new int[dim], 0, -1, 1, off -> {
            boolean same = true;
            for (int i = 0; i < dim; i++) if (off[i] != closestOffset[i]) { same = false; break; }
            if (same) return;
            double[] cell = new double[dim];
            double[] pt = new double[dim];
            for (int i = 0; i < dim; i++) { cell[i] = cellPos[i] + closestOffset[i] + off[i]; pt[i] = off[i] + closestOffset[i] + cellHash(cell, dim, seed)[i] * randomness; }
            double d = 0;
            for (int i = 0; i < dim; i++) { double dd = closest[0][i] - pt[i]; d += dd * dd; }
            if (d < minSq2[0]) { minSq2[0] = d; nearestToClosest[0] = pt; }
        });
        double d = 0;
        for (int i = 0; i < dim; i++) { double dd = nearestToClosest[0][i] - closest[0][i]; d += dd * dd; }
        return Math.sqrt(d) / 2.0;
    }

    /** 最大距离(归一化基准, node_shader_tex_voronoi.cc 391-424 行): 原点到 (0.5+0.5r) 向量, F2 ×2。 */
    public static double voronoiMaxDistance(int metric, int dim, double randomness, boolean f2, double exponent) {
        double[] a = new double[dim];
        double[] b = new double[dim];
        double v = 0.5 + 0.5 * randomness;
        for (int i = 0; i < dim; i++) b[i] = v;
        return voronoiDistance(metric, a, b, exponent) * (f2 ? 2.0 : 1.0);
    }

    /** 分形叠加(2077-2131 行): F1/F2/SmoothF1 累加 + position lerp + normalize。 */
    public static VoronoiOutput fractalVoronoi(int feature, int metric, double[] p,
                                                double detail, double roughness, double lacunarity,
                                                double smoothness, double randomness, double exponent,
                                                double maxDistance, boolean normalize, long seed) {
        int dim = p.length;
        double amplitude = 1.0, maxAmplitude = 0.0, scale = 1.0;
        VoronoiOutput output = new VoronoiOutput();
        boolean zeroInput = detail == 0.0 || roughness == 0.0;
        for (int i = 0; i <= Math.ceil(detail); i++) {
            VoronoiOutput octave;
            if (feature == VORONOI_FEATURE_F2) {
                octave = voronoiF2(metric, scaled(p, dim, scale), randomness, exponent, seed);
            } else if (feature == VORONOI_FEATURE_SMOOTH_F1 && smoothness != 0.0) {
                octave = voronoiSmoothF1(metric, scaled(p, dim, scale), smoothness, randomness, exponent, seed);
            } else {
                octave = voronoiF1(metric, scaled(p, dim, scale), randomness, exponent, seed);
            }
            if (zeroInput) {
                maxAmplitude = 1.0;
                output = octave;
                break;
            }
            if (i <= detail) {
                maxAmplitude += amplitude;
                output.distance += octave.distance * amplitude;
                for (int k = 0; k < 3; k++) output.color[k] += octave.color[k] * amplitude;
                for (int k = 0; k < dim; k++) output.position[k] = mix(output.position[k], octave.position[k] / scale, amplitude);
                scale *= lacunarity;
                amplitude *= roughness;
            } else {
                double remainder = detail - Math.floor(detail);
                if (remainder != 0.0) {
                    maxAmplitude = mix(maxAmplitude, maxAmplitude + amplitude, remainder);
                    output.distance = mix(output.distance, output.distance + octave.distance * amplitude, remainder);
                    for (int k = 0; k < 3; k++) output.color[k] = mix(output.color[k], output.color[k] + octave.color[k] * amplitude, remainder);
                    for (int k = 0; k < dim; k++) output.position[k] = mix(output.position[k],
                        mix(output.position[k], octave.position[k] / scale, amplitude), remainder);
                }
            }
        }
        if (normalize) {
            output.distance /= maxAmplitude * maxDistance;
            for (int k = 0; k < 3; k++) output.color[k] /= maxAmplitude;
        }
        return output;
    }

    /** 边缘距离分形(2136-2175 行): mix(min) 累加 + normalize。 */
    public static double fractalVoronoiDistanceToEdge(int metric, double[] p,
                                                      double detail, double roughness, double lacunarity,
                                                      double randomness, double exponent,
                                                      double maxDistance, boolean normalize, long seed) {
        int dim = p.length;
        double amplitude = 1.0, maxAmplitude = maxDistance, scale = 1.0;
        double distance = 8.0;
        boolean zeroInput = detail == 0.0 || roughness == 0.0;
        for (int i = 0; i <= Math.ceil(detail); i++) {
            double octaveDistance = voronoiDistanceToEdge(metric, scaled(p, dim, scale), randomness, exponent, seed);
            if (zeroInput) { distance = octaveDistance; break; }
            if (i <= detail) {
                maxAmplitude = mix(maxAmplitude, maxDistance / scale, amplitude);
                distance = mix(distance, Math.min(distance, octaveDistance / scale), amplitude);
                scale *= lacunarity;
                amplitude *= roughness;
            } else {
                double remainder = detail - Math.floor(detail);
                if (remainder != 0.0) {
                    double lerpAmp = mix(maxAmplitude, maxDistance / scale, amplitude);
                    maxAmplitude = mix(maxAmplitude, lerpAmp, remainder);
                    double lerpDist = mix(distance, Math.min(distance, octaveDistance / scale), amplitude);
                    distance = mix(distance, Math.min(distance, lerpDist), remainder);
                }
            }
        }
        if (normalize) distance /= maxAmplitude;
        return distance;
    }

    /** smoothstep(用于 Smooth F1)。 */
    private static double smoothstep(double edge0, double edge1, double x) {
        double t = clamp((x - edge0) / (edge1 - edge0), 0.0, 1.0);
        return t * t * (3.0 - 2.0 * t);
    }

    // ==================================================================
    // Gabor 噪声(Blender BLI_noise.hh gabor, noise.cc 2225-2580 行移植)
    // 结构严格按 Blender: 8 脉冲/单元 × 3x3(2D)/3x3x3(3D) 邻域, hann 窗 × 高斯包络 × 相位子,
    // Bernoulli 权重, isotropy 线性插值(2D 方向 / 3D 球坐标随机); 伪随机源沿用本文件 hash 体系(与 perlin/voronoi 自洽)。
    // ==================================================================

    public static final int GABOR_2D = 0;
    public static final int GABOR_3D = 1;
    private static final int GABOR_IMPULSES = 8;
    /** 2D 标准差 = sqrt(8·0.5·0.25) = 1.0(noise.cc 2306); 3D = sqrt(8·0.5·(1/(4√2))) = sqrt(1/√2)(noise.cc 2406)。 */
    private static final double GABOR_STDDEV_2D = Math.sqrt(8.0 * 0.5 * 0.25);
    private static final double GABOR_STDDEV_3D = Math.sqrt(8.0 * 0.5 * (1.0 / (4.0 * Math.sqrt(2.0))));

    /** 2D Gabor: {value, phase, intensity}, value = 虚部归一化重映射 [0,1]。 */
    public static double[] gabor2D(double[] coords, double scale, double frequency,
                                   double anisotropy, double orientation) {
        double isotropy = 1.0 - clamp(anisotropy, 0.0, 1.0);
        double freq = Math.max(0.001, frequency);
        double[] phasor = compute2dGaborNoise(coords[0] * scale, coords[1] * scale, freq, isotropy, orientation);
        double norm = 6.0 * GABOR_STDDEV_2D;
        return gaborOutputs(phasor, norm);
    }

    /** 3D Gabor: {value, phase, intensity}(orientation 输入自动归一化, Blender normalize)。 */
    public static double[] gabor3D(double[] coords, double scale, double frequency,
                                   double anisotropy, double[] orientation) {
        double isotropy = 1.0 - clamp(anisotropy, 0.0, 1.0);
        double freq = Math.max(0.001, frequency);
        double len = Math.sqrt(orientation[0] * orientation[0] + orientation[1] * orientation[1]
            + orientation[2] * orientation[2]);
        double[] o = len > 0.0 ? new double[]{ orientation[0] / len, orientation[1] / len, orientation[2] / len }
            : new double[]{ 1.0, 0.0, 0.0 };
        double[] phasor = compute3dGaborNoise(coords[0] * scale, coords[1] * scale, coords[2] * scale,
            freq, isotropy, o);
        double norm = 6.0 * GABOR_STDDEV_3D;
        return gaborOutputs(phasor, norm);
    }

    private static double[] gaborOutputs(double[] phasor, double norm) {
        double value = (phasor[1] / norm) * 0.5 + 0.5;
        double phase = (Math.atan2(phasor[1], phasor[0]) + Math.PI) / (2.0 * Math.PI);
        double intensity = Math.sqrt(phasor[0] * phasor[0] + phasor[1] * phasor[1]) / norm;
        return new double[]{ value, phase, intensity };
    }

    private static double[] compute2dGaborNoise(double x, double y, double frequency,
                                                double isotropy, double baseOrientation) {
        double cx = Math.floor(x), cy = Math.floor(y);
        double lx = x - cx, ly = y - cy;
        double sx = 0.0, sy = 0.0;
        for (int j = -1; j <= 1; j++) {
            for (int i = -1; i <= 1; i++) {
                double[] cell = compute2dGaborNoiseCell(cx + i, cy + j, lx - i, ly - j,
                    frequency, isotropy, baseOrientation);
                sx += cell[0]; sy += cell[1];
            }
        }
        return new double[]{ sx, sy };
    }

    private static double[] compute2dGaborNoiseCell(double cellX, double cellY,
                                                    double px, double py, double frequency,
                                                    double isotropy, double baseOrientation) {
        double nx = 0.0, ny = 0.0;
        for (int i = 0; i < GABOR_IMPULSES; i++) {
            double randomOrientation = (hash(cellX, cellY, i * 3, 0L) - 0.5) * Math.PI;
            double orientation = baseOrientation + randomOrientation * isotropy;
            double[] center = hash2f3(cellX, cellY, i * 3 + 1);
            double kx = px - center[0], ky = py - center[1];
            double d2 = kx * kx + ky * ky;
            if (d2 >= 1.0) continue;
            double weight = hash(cellX, cellY, i * 3 + 2, 0L) < 0.5 ? -1.0 : 1.0;
            double[] k = gaborKernel2D(kx, ky, frequency, orientation);
            nx += weight * k[0]; ny += weight * k[1];
        }
        return new double[]{ nx, ny };
    }

    private static double[] gaborKernel2D(double x, double y, double frequency, double orientation) {
        double d2 = x * x + y * y;
        double env = Math.exp(-Math.PI * d2) * (0.5 + 0.5 * Math.cos(Math.PI * d2));
        double angle = 2.0 * Math.PI * (x * frequency * Math.cos(orientation)
            + y * frequency * Math.sin(orientation));
        return new double[]{ env * Math.cos(angle), env * Math.sin(angle) };
    }

    private static double[] compute3dGaborNoise(double x, double y, double z, double frequency,
                                                double isotropy, double[] baseOrientation) {
        double cx = Math.floor(x), cy = Math.floor(y), cz = Math.floor(z);
        double lx = x - cx, ly = y - cy, lz = z - cz;
        double sx = 0.0, sy = 0.0;
        for (int k = -1; k <= 1; k++) {
            for (int j = -1; j <= 1; j++) {
                for (int i = -1; i <= 1; i++) {
                    double[] cell = compute3dGaborNoiseCell(cx + i, cy + j, cz + k, lx - i, ly - j, lz - k,
                        frequency, isotropy, baseOrientation);
                    sx += cell[0]; sy += cell[1];
                }
            }
        }
        return new double[]{ sx, sy };
    }

    private static double[] compute3dGaborNoiseCell(double cellX, double cellY, double cellZ,
                                                    double px, double py, double pz, double frequency,
                                                    double isotropy, double[] baseOrientation) {
        double nx = 0.0, ny = 0.0;
        for (int i = 0; i < GABOR_IMPULSES; i++) {
            double[] orientation = compute3dOrientation(baseOrientation, isotropy, cellX, cellY, cellZ, i * 3);
            double[] center = hash3f4(cellX, cellY, cellZ, i * 3 + 1);
            double kx = px - center[0], ky = py - center[1], kz = pz - center[2];
            double d2 = kx * kx + ky * ky + kz * kz;
            if (d2 >= 1.0) continue;
            double weight = hash(cellX, cellY, cellZ, i * 3 + 2, 0L) < 0.5 ? -1.0 : 1.0;
            double[] k = gaborKernel3D(kx, ky, kz, frequency, orientation);
            nx += weight * k[0]; ny += weight * k[1];
        }
        return new double[]{ nx, ny };
    }

    private static double[] gaborKernel3D(double x, double y, double z, double frequency, double[] orientation) {
        double d2 = x * x + y * y + z * z;
        double env = Math.exp(-Math.PI * d2) * (0.5 + 0.5 * Math.cos(Math.PI * d2));
        double angle = 2.0 * Math.PI * (x * frequency * orientation[0]
            + y * frequency * orientation[1] + z * frequency * orientation[2]);
        return new double[]{ env * Math.cos(angle), env * Math.sin(angle) };
    }

    /** 3D 方向随机化(noise.cc 2416): 球坐标; isotropy==0 返回基准方向; 随机角范围 π(核对称)。 */
    private static double[] compute3dOrientation(double[] orientation, double isotropy,
                                                 double cellX, double cellY, double cellZ, double seed) {
        if (isotropy == 0.0) return orientation;
        double inclination = Math.acos(clamp(orientation[2], -1.0, 1.0));
        double xyLen = Math.sqrt(orientation[0] * orientation[0] + orientation[1] * orientation[1]);
        double azimuth = xyLen > 0.0
            ? Math.signum(orientation[1]) * Math.acos(clamp(orientation[0] / xyLen, -1.0, 1.0))
            : 0.0;
        double[] random = hash2f4(cellX, cellY, cellZ, seed);
        inclination += random[0] * Math.PI * isotropy;
        azimuth += random[1] * Math.PI * isotropy;
        return new double[]{ Math.sin(inclination) * Math.cos(azimuth),
            Math.sin(inclination) * Math.sin(azimuth), Math.cos(inclination) };
    }

    /** hash_float_to_float2(float3) 映射: (h(k), h(k.z,k.x,k.y))。 */
    private static double[] hash2f3(double x, double y, double z) {
        return new double[]{ hash(x, y, z, 0L), hash(z, x, y, 0L) };
    }

    /** hash_float_to_float2(float4) 映射: (h(k), h(k.z,k.x,k.w,k.y))。 */
    private static double[] hash2f4(double x, double y, double z, double w) {
        return new double[]{ hash(x, y, z, w, 0L), hash(z, x, w, y, 0L) };
    }

    /** hash_float_to_float3(float4) 映射: (h(k), h(k.z,k.x,k.w,k.y), h(k.w,k.z,k.y,k.x))。 */
    private static double[] hash3f4(double x, double y, double z, double w) {
        return new double[]{ hash(x, y, z, w, 0L), hash(z, x, w, y, 0L), hash(w, z, y, x, 0L) };
    }

    // ==================================================================
    // Wave 波形(Blender node_shader_tex_wave.cc 移植)
    // bands(x/y/z·20、对角·10) / rings(轴置零后半径·20、球面), distortion = perlin_fbm·2-1,
    // profile sin/saw/tri; 坐标 (p+1e-6)·0.999999 精度保护。
    // ==================================================================

    public static final int WAVE_BANDS = 0;
    public static final int WAVE_RINGS = 1;
    public static final int WAVE_DIR_X = 0;
    public static final int WAVE_DIR_Y = 1;
    public static final int WAVE_DIR_Z = 2;
    public static final int WAVE_DIR_DIAGONAL = 3;    // bands 专用
    public static final int WAVE_DIR_SPHERICAL = 3;   // rings 专用(索引与 diagonal 共用槽位)
    public static final int WAVE_PROFILE_SIN = 0;
    public static final int WAVE_PROFILE_SAW = 1;
    public static final int WAVE_PROFILE_TRI = 2;

    /** Wave Fac(0~1); Color = (fac, fac, fac), 由调用方构造。 */
    public static double waveFac(double[] p, double scale, double distortion, double detail,
                                 double dscale, double drough, double phase,
                                 int waveType, int direction, int profile) {
        double x = (p[0] * scale + 0.000001) * 0.999999;
        double y = (p[1] * scale + 0.000001) * 0.999999;
        double z = (p[2] * scale + 0.000001) * 0.999999;
        double n;
        if (waveType == WAVE_BANDS) {
            n = switch (direction) {
                case WAVE_DIR_X -> x * 20.0;
                case WAVE_DIR_Y -> y * 20.0;
                case WAVE_DIR_Z -> z * 20.0;
                default -> (x + y + z) * 10.0;
            };
        } else {
            double rx = x, ry = y, rz = z;
            switch (direction) {
                case WAVE_DIR_X -> rx = 0.0;
                case WAVE_DIR_Y -> ry = 0.0;
                case WAVE_DIR_Z -> rz = 0.0;
                default -> { /* spherical: 保持 */ }
            }
            n = Math.sqrt(rx * rx + ry * ry + rz * rz) * 20.0;
        }
        n += phase;
        if (distortion != 0.0) {
            double noise = perlinFractalDistorted(new double[]{ x * dscale, y * dscale, z * dscale },
                3, detail, drough, 2.0, 0.0, 0.0, 0.0, "fbm", true, 0L);
            n += distortion * (noise * 2.0 - 1.0);
        }
        return switch (profile) {
            case WAVE_PROFILE_SAW -> {
                double t = n / (Math.PI * 2.0);
                yield t - Math.floor(t);
            }
            case WAVE_PROFILE_TRI -> {
                double t = n / (Math.PI * 2.0);
                yield Math.abs(t - Math.floor(t + 0.5)) * 2.0;
            }
            default -> 0.5 + 0.5 * Math.sin(n - Math.PI / 2.0);
        };
    }

    // ==================================================================
    // Checker 棋盘格(Blender node_shader_tex_checker.cc 移植)
    // p = (v·scale + 1e-6)·0.999999; Fac = ((xi%2==yi%2)==(zi%2)) ? 1 : 0
    // ==================================================================

    /** Checker Fac(0/1); Color = fac ? c1 : c2, 由调用方构造。 */
    public static double checkerFac(double[] p, double scale) {
        double x = (p[0] * scale + 0.000001) * 0.999999;
        double y = (p[1] * scale + 0.000001) * 0.999999;
        double z = (p[2] * scale + 0.000001) * 0.999999;
        int xi = (int) Math.abs(Math.floor(x));
        int yi = (int) Math.abs(Math.floor(y));
        int zi = (int) Math.abs(Math.floor(z));
        return ((xi % 2 == yi % 2) == (zi % 2 == 1)) ? 1.0 : 0.0;
    }

    // ==================================================================
    // Gradient 渐变(Blender node_shader_tex_gradient.cc 移植, 7 种类型)
    // ==================================================================

    public static final int GRADIENT_LINEAR = 0;
    public static final int GRADIENT_QUADRATIC = 1;
    public static final int GRADIENT_EASING = 2;
    public static final int GRADIENT_DIAGONAL = 3;
    public static final int GRADIENT_RADIAL = 4;
    public static final int GRADIENT_QUADRATIC_SPHERE = 5;
    public static final int GRADIENT_SPHERICAL = 6;

    /** Gradient Fac(0~1); Color = (fac, fac, fac), 由调用方构造。 */
    public static double gradientFac(double[] p, int type) {
        return switch (type) {
            case GRADIENT_QUADRATIC -> {
                double r = Math.max(p[0], 0.0);
                yield clamp(r * r, 0.0, 1.0);
            }
            case GRADIENT_EASING -> {
                double r = clamp(p[0], 0.0, 1.0);
                double t = r * r;
                yield 3.0 * t - 2.0 * t * r;
            }
            case GRADIENT_DIAGONAL -> clamp((p[0] + p[1]) * 0.5, 0.0, 1.0);
            case GRADIENT_RADIAL -> Math.atan2(p[1], p[0]) / (Math.PI * 2.0) + 0.5;
            case GRADIENT_QUADRATIC_SPHERE -> {
                double r = Math.max(0.999999 - Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]), 0.0);
                yield r * r;
            }
            case GRADIENT_SPHERICAL ->
                Math.max(0.999999 - Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]), 0.0);
            default -> clamp(p[0], 0.0, 1.0);   // LINEAR
        };
    }

    // ==================================================================
    // Magic 分形噪点(Blender node_shader_tex_magic.cc 移植)
    // co = v·scale; sin/cos 混沌链(嵌套 depth 层); distort 归一化; Color = (0.5-x, 0.5-y, 0.5-z)
    // ==================================================================

    /** Magic Color(3 分量); Fac = RGB 均值。depth 0-9(默认 2)。 */
    public static double[] magicColor(double[] p, double scale, double distortion, int depth) {
        double cx = p[0] * scale, cy = p[1] * scale, cz = p[2] * scale;
        double x = Math.sin((cx + cy + cz) * 5.0);
        double y = Math.cos((-cx + cy - cz) * 5.0);
        double z = -Math.cos((-cx - cy + cz) * 5.0);
        double d = distortion;
        if (depth > 0) {
            x *= d; y *= d; z *= d;
            y = -Math.cos(x - y + z);
            y *= d;
            if (depth > 1) {
                x = Math.cos(x - y - z);
                x *= d;
                if (depth > 2) {
                    z = Math.sin(-x - y - z);
                    z *= d;
                    if (depth > 3) {
                        x = -Math.cos(-x + y - z);
                        x *= d;
                        if (depth > 4) {
                            y = -Math.sin(-x + y + z);
                            y *= d;
                            if (depth > 5) {
                                y = -Math.cos(-x + y + z);
                                y *= d;
                                if (depth > 6) {
                                    x = Math.cos(x + y + z);
                                    x *= d;
                                    if (depth > 7) {
                                        z = Math.sin(x + y - z);
                                        z *= d;
                                        if (depth > 8) {
                                            x = -Math.cos(-x - y + z);
                                            x *= d;
                                            if (depth > 9) {
                                                y = -Math.sin(x - y + z);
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
        if (distortion != 0.0) {
            double dd = distortion * 2.0;
            x /= dd; y /= dd; z /= dd;
        }
        return new double[]{ 0.5 - x, 0.5 - y, 0.5 - z };
    }

    // ==================================================================
    // Brick 砖墙(Blender node_shader_tex_brick.cc 移植)
    // 行号/砖号划分 → 双色 tint(砖噪声+bias) → 砂浆距离场(平滑步进); 返回 {tint, mortar}
    // 注意: brick_noise 与行号编码为 32 位回绕运算(Java int 与 C++ uint 一致)
    // ==================================================================

    /** Brick 砖噪声(C++ uint 回绕; Java int 溢出回绕等价)。 */
    private static double brickNoise(int n) {
        n = (n + 1013) & 0x7fffffff;
        n = (n >>> 13) ^ n;
        int nn = (n * (n * n * 60493 + 19990303) + 1376312589) & 0x7fffffff;
        return 0.5 * (nn / 1073741824.0);
    }

    /** Brick: {tint(0~1), mortar(0~1)}。offset/squash 为属性(常量), 其余端口驱动。 */
    public static double[] brickTintMortar(double[] p, double scale, double mortarSize,
                                           double mortarSmooth, double bias, double brickWidth,
                                           double rowHeight, double offsetAmount, int offsetFrequency,
                                           double squashAmount, int squashFrequency) {
        double px = p[0] * scale, py = p[1] * scale;
        double offset = 0.0;
        int rownum = (int) Math.floor(py / rowHeight);
        if (offsetFrequency != 0 && squashFrequency != 0) {
            brickWidth *= (rownum % squashFrequency) != 0 ? 1.0 : squashAmount;
            offset = (rownum % offsetFrequency) != 0 ? 0.0 : (brickWidth * offsetAmount);
        }
        int bricknum = (int) Math.floor((px + offset) / brickWidth);
        double x = (px + offset) - brickWidth * bricknum;
        double y = py - rowHeight * rownum;
        double tint = clamp(brickNoise((rownum << 16) + (bricknum & 0xFFFF)) + bias, 0.0, 1.0);
        double minDist = Math.min(Math.min(x, y), Math.min(brickWidth - x, rowHeight - y));
        double mortar;
        if (minDist >= mortarSize) {
            mortar = 0.0;
        } else if (mortarSmooth == 0.0) {
            mortar = 1.0;
        } else {
            minDist = 1.0 - minDist / mortarSize;
            mortar = minDist < mortarSmooth ? smoothstepf(minDist / mortarSmooth) : 1.0;
        }
        return new double[]{ tint, mortar };
    }

    /** 平滑步进(3t²-2t³, Blender smoothstepf)。 */
    private static double smoothstepf(double t) {
        double f = t * t;
        return 3.0 * f - 2.0 * f * t;
    }

    // ==================================================================
    // 内部工具
    // ==================================================================

    /** 向量整体缩放。 */
    private static double[] scaled(double[] p, int dim, double f) {
        double[] r = new double[dim];
        for (int i = 0; i < dim; i++) r[i] = p[i] * f;
        return r;
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : Math.min(v, hi);
    }

    private static double mod(double a, double b) {
        double r = a % b;
        return r < 0 ? r + b : r;
    }

    /** 3 参哈希(与 IDE Lua API 的 NoiseUtil.hash 一致)。 */
    private static double hash(double x, double y, double z, long seed) {
        double v = x * 127.1 + y * 311.7 + z * 74.7;
        long xi = Double.doubleToRawLongBits(v);
        xi ^= seed * 0x9407A33844D96115L;   // HASH_MAGIC1 = -7780070369190649579
        xi = mix64(xi);
        if (xi == 0) xi = 6364136223846793005L;
        return (double) (xi & 0x7FFFFFFFFFFFFFFFL) * (1.0 / (double) 0x7FFFFFFFFFFFFFFFL);
    }

    /** 4 参哈希(4D 噪声用)。 */
    private static double hash(double x, double y, double z, double w, long seed) {
        double v = x * 127.1 + y * 311.7 + z * 74.7 + w * 189.3;
        long xi = Double.doubleToRawLongBits(v);
        xi ^= seed * 0x9407A33844D96115L;
        xi = mix64(xi);
        if (xi == 0) xi = 6364136223846793005L;
        return (double) (xi & 0x7FFFFFFFFFFFFFFFL) * (1.0 / (double) 0x7FFFFFFFFFFFFFFFL);
    }

    private static long mix64(long x) {
        x = (x ^ (x >>> 30)) * 0xBF58476D1CE4E5B9L;
        x = (x ^ (x >>> 27)) * 0x94D049BB133111EBL;
        return x ^ (x >>> 31);
    }

    private static double smootherstep(double t) {
        return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
    }

    private static double mix(double a, double b, double t) {
        return a + (b - a) * t;
    }

    // ==================================================================
    // 以下为「噪声节点扩展」：simplex / domain_warp / curl
    //
    // 与 Rust 侧（noise_lib）**逐位对应**，这样编辑器预览（走 Rust 批处理）
    // 与体素放置（走这里的 Java 求值）得到同一组数值 —— 否则同一张图
    // 在预览和放置时会呈现不同的纹理，是最难排查的一类问题。
    // ==================================================================

    // ---- OpenSimplex2S(3D) 常量（与 Rust noise/simplex.rs 一一对应）----
    private static final long SX_PRIME_X = 0x5205402B9270C86FL;
    private static final long SX_PRIME_Y = 0x598CD327003817B5L;
    private static final long SX_PRIME_Z = 0x5BCC226E9FA0BACBL;
    private static final long SX_HASH_MULTIPLIER = 0x53A3F72DEEC546F5L;
    private static final long SX_SEED_FLIP_3D = -0x52D547B2E96ED629L;
    private static final double SX_ROOT3OVER3 = 0.577350269189626;
    private static final double SX_ROTATE3_ORTHOGONALIZER = -0.21132486540518713;
    private static final float SX_RSQUARED_3D = 3.0f / 4.0f;
    private static final int SX_N_GRADS_3D = 256;

    /** OpenSimplex2S 3D 梯度原始表（192 项）。
     *  由 Rust noise/simplex.rs 的 gradients_3d() 提取生成，勿手改 —— 手抄浮点表必然出错。 */
    private static final double[] SX_RAW_GRADS = {
        2.22474487139, 2.22474487139, -1.0, 0.0, 
        2.22474487139, 2.22474487139, 1.0, 0.0, 
        3.0862664687972017, 1.1721513422464978, 0.0, 0.0, 
        1.1721513422464978, 3.0862664687972017, 0.0, 0.0, 
        -2.22474487139, 2.22474487139, -1.0, 0.0, 
        -2.22474487139, 2.22474487139, 1.0, 0.0, 
        -1.1721513422464978, 3.0862664687972017, 0.0, 0.0, 
        -3.0862664687972017, 1.1721513422464978, 0.0, 0.0, 
        -1.0, -2.22474487139, -2.22474487139, 0.0, 
        1.0, -2.22474487139, -2.22474487139, 0.0, 
        0.0, -3.0862664687972017, -1.1721513422464978, 0.0, 
        0.0, -1.1721513422464978, -3.0862664687972017, 0.0, 
        -1.0, -2.22474487139, 2.22474487139, 0.0, 
        1.0, -2.22474487139, 2.22474487139, 0.0, 
        0.0, -1.1721513422464978, 3.0862664687972017, 0.0, 
        0.0, -3.0862664687972017, 1.1721513422464978, 0.0, 
        -2.22474487139, -2.22474487139, -1.0, 0.0, 
        -2.22474487139, -2.22474487139, 1.0, 0.0, 
        -3.0862664687972017, -1.1721513422464978, 0.0, 0.0, 
        -1.1721513422464978, -3.0862664687972017, 0.0, 0.0, 
        -2.22474487139, -1.0, -2.22474487139, 0.0, 
        -2.22474487139, 1.0, -2.22474487139, 0.0, 
        -1.1721513422464978, 0.0, -3.0862664687972017, 0.0, 
        -3.0862664687972017, 0.0, -1.1721513422464978, 0.0, 
        -2.22474487139, -1.0, 2.22474487139, 0.0, 
        -2.22474487139, 1.0, 2.22474487139, 0.0, 
        -3.0862664687972017, 0.0, 1.1721513422464978, 0.0, 
        -1.1721513422464978, 0.0, 3.0862664687972017, 0.0, 
        -1.0, 2.22474487139, -2.22474487139, 0.0, 
        1.0, 2.22474487139, -2.22474487139, 0.0, 
        0.0, 1.1721513422464978, -3.0862664687972017, 0.0, 
        0.0, 3.0862664687972017, -1.1721513422464978, 0.0, 
        -1.0, 2.22474487139, 2.22474487139, 0.0, 
        1.0, 2.22474487139, 2.22474487139, 0.0, 
        0.0, 3.0862664687972017, 1.1721513422464978, 0.0, 
        0.0, 1.1721513422464978, 3.0862664687972017, 0.0, 
        2.22474487139, -2.22474487139, -1.0, 0.0, 
        2.22474487139, -2.22474487139, 1.0, 0.0, 
        1.1721513422464978, -3.0862664687972017, 0.0, 0.0, 
        3.0862664687972017, -1.1721513422464978, 0.0, 0.0, 
        2.22474487139, -1.0, -2.22474487139, 0.0, 
        2.22474487139, 1.0, -2.22474487139, 0.0, 
        3.0862664687972017, 0.0, -1.1721513422464978, 0.0, 
        1.1721513422464978, 0.0, -3.0862664687972017, 0.0, 
        2.22474487139, -1.0, 2.22474487139, 0.0, 
        2.22474487139, 1.0, 2.22474487139, 0.0, 
        1.1721513422464978, 0.0, 3.0862664687972017, 0.0, 
        3.0862664687972017, 0.0, 1.1721513422464978, 0.0
    };

    /** 展开成 1024 项梯度表：arr[i] = raw[i % 192] / n（与 Rust gradients_3d 一致）。 */
    private static final float[] SX_GRADS_3D = buildSimplexGrads();

    private static float[] buildSimplexGrads() {
        final double n = 0.2781926117527186;
        float[] arr = new float[SX_N_GRADS_3D * 4];
        for (int i = 0; i < arr.length; i++) {
            arr[i] = (float) (SX_RAW_GRADS[i % SX_RAW_GRADS.length] / n);
        }
        return arr;
    }


    /** 与 Rust floor_to_int 等价：向下取整后截断为 int（负数也向下，不是向零）。 */
    private static int floorToInt(double v) {
        return (int) Math.floor(v);
    }

    /** OpenSimplex2S 3D 梯度点积（与 Rust grad 对应）。 */
    private static float sxGrad(long seed, long xrvp, long yrvp, long zrvp, float dx, float dy, float dz) {
        long hash = (seed ^ xrvp) ^ (yrvp ^ zrvp);
        hash = hash * SX_HASH_MULTIPLIER;
        // Rust: hash ^ ((hash as u64) >> (64 - 8 + 2))  → 无符号右移 58 位
        hash = hash ^ (hash >>> 58);
        int gi = (int) (hash & ((SX_N_GRADS_3D - 1) << 2));
        if (gi < 0 || gi + 2 >= SX_GRADS_3D.length) return 0f;
        return SX_GRADS_3D[gi] * dx + SX_GRADS_3D[gi | 1] * dy + SX_GRADS_3D[gi | 2] * dz;
    }

    /**
     * OpenSimplex2S(3D) 噪声，返回 [-1, 1]（Rust: simplex_noise）。
     *
     * <p>相比 Perlin 没有轴向方向性伪影 —— 做石材、地形这类"要自然"的材质时
     * 不会有沿坐标轴可见的方格感。
     */
    public static double simplexNoise(double x, double y, double z, long seed) {
        double xy = x + y;
        double s2 = xy * SX_ROTATE3_ORTHOGONALIZER;
        double zz = z * SX_ROOT3OVER3;
        double xr = x + s2 + zz;
        double yr = y + s2 + zz;
        double zr = xy * (-SX_ROOT3OVER3) + zz;
        return simplexUnrotatedBase(seed, xr, yr, zr);
    }

    /** OpenSimplex2S 未旋转基（与 Rust noise3_unrotated_base 逐位对应）。 */
    private static float simplexUnrotatedBase(long seed, double xr, double yr, double zr) {
        int xrb = floorToInt(xr), yrb = floorToInt(yr), zrb = floorToInt(zr);
        float xi = (float) (xr - (double) xrb);
        float yi = (float) (yr - (double) yrb);
        float zi = (float) (zr - (double) zrb);

        long xrbp = (long) xrb * SX_PRIME_X;
        long yrbp = (long) yrb * SX_PRIME_Y;
        long zrbp = (long) zrb * SX_PRIME_Z;
        long seed2 = seed ^ SX_SEED_FLIP_3D;

        int xn = (int) (-0.5f - xi);
        int yn = (int) (-0.5f - yi);
        int zn = (int) (-0.5f - zi);

        float x0 = xi + (float) xn, y0 = yi + (float) yn, z0 = zi + (float) zn;
        float a0 = SX_RSQUARED_3D - x0 * x0 - y0 * y0 - z0 * z0;
        float value = (a0 * a0) * (a0 * a0) * sxGrad(seed,
            xrbp + ((long) xn & SX_PRIME_X), yrbp + ((long) yn & SX_PRIME_Y),
            zrbp + ((long) zn & SX_PRIME_Z), x0, y0, z0);

        float x1 = xi - 0.5f, y1 = yi - 0.5f, z1 = zi - 0.5f;
        float a1 = SX_RSQUARED_3D - x1 * x1 - y1 * y1 - z1 * z1;
        value += (a1 * a1) * (a1 * a1) * sxGrad(seed2,
            xrbp + SX_PRIME_X, yrbp + SX_PRIME_Y, zrbp + SX_PRIME_Z, x1, y1, z1);

        float xaf0 = (float) ((xn | 1) << 1) * x1;
        float yaf0 = (float) ((yn | 1) << 1) * y1;
        float zaf0 = (float) ((zn | 1) << 1) * z1;
        float xaf1 = (float) (-2 - (xn << 2)) * x1 - 1.0f;
        float yaf1 = (float) (-2 - (yn << 2)) * y1 - 1.0f;
        float zaf1 = (float) (-2 - (zn << 2)) * z1 - 1.0f;

        boolean skip5 = false;
        float a2 = xaf0 + a0;
        if (a2 > 0f) {
            float x2 = x0 - (float) (xn | 1), y2 = y0, z2 = z0;
            value += (a2 * a2) * (a2 * a2) * sxGrad(seed,
                xrbp + ((long) (~xn) & SX_PRIME_X), yrbp + ((long) yn & SX_PRIME_Y),
                zrbp + ((long) zn & SX_PRIME_Z), x2, y2, z2);
        } else {
            float a3 = yaf0 + zaf0 + a0;
            if (a3 > 0f) {
                float x3 = x0, y3 = y0 - (float) (yn | 1), z3 = z0 - (float) (zn | 1);
                value += (a3 * a3) * (a3 * a3) * sxGrad(seed,
                    xrbp + ((long) xn & SX_PRIME_X), yrbp + ((long) (~yn) & SX_PRIME_Y),
                    zrbp + ((long) (~zn) & SX_PRIME_Z), x3, y3, z3);
            }
            float a4 = xaf1 + a1;
            if (a4 > 0f) {
                float x4 = (float) (xn | 1) + x1, y4 = y1, z4 = z1;
                value += (a4 * a4) * (a4 * a4) * sxGrad(seed2,
                    xrbp + ((long) xn & (SX_PRIME_X * 2)), yrbp + SX_PRIME_Y, zrbp + SX_PRIME_Z, x4, y4, z4);
                skip5 = true;
            }
        }

        boolean skip9 = false;
        float a6 = yaf0 + a0;
        if (a6 > 0f) {
            float x6 = x0, y6 = y0 - (float) (yn | 1), z6 = z0;
            value += (a6 * a6) * (a6 * a6) * sxGrad(seed,
                xrbp + ((long) xn & SX_PRIME_X), yrbp + ((long) (~yn) & SX_PRIME_Y),
                zrbp + ((long) zn & SX_PRIME_Z), x6, y6, z6);
        } else {
            float a7 = xaf0 + zaf0 + a0;
            if (a7 > 0f) {
                float x7 = x0 - (float) (xn | 1), y7 = y0, z7 = z0 - (float) (zn | 1);
                value += (a7 * a7) * (a7 * a7) * sxGrad(seed,
                    xrbp + ((long) (~xn) & SX_PRIME_X), yrbp + ((long) yn & SX_PRIME_Y),
                    zrbp + ((long) (~zn) & SX_PRIME_Z), x7, y7, z7);
            }
            float a8 = yaf1 + a1;
            if (a8 > 0f) {
                float x8 = x1, y8 = (float) (yn | 1) + y1, z8 = z1;
                value += (a8 * a8) * (a8 * a8) * sxGrad(seed2,
                    xrbp + SX_PRIME_X, yrbp + ((long) yn & (SX_PRIME_Y * 2)), zrbp + SX_PRIME_Z, x8, y8, z8);
                skip9 = true;
            }
        }

        boolean skipD = false;
        float aa = zaf0 + a0;
        if (aa > 0f) {
            float xa = x0, ya = y0, za = z0 - (float) (zn | 1);
            value += (aa * aa) * (aa * aa) * sxGrad(seed,
                xrbp + ((long) xn & SX_PRIME_X), yrbp + ((long) yn & SX_PRIME_Y),
                zrbp + ((long) (~zn) & SX_PRIME_Z), xa, ya, za);
        } else {
            float ab = xaf0 + yaf0 + a0;
            if (ab > 0f) {
                float xb = x0 - (float) (xn | 1), yb = y0 - (float) (yn | 1), zb = z0;
                value += (ab * ab) * (ab * ab) * sxGrad(seed,
                    xrbp + ((long) (~xn) & SX_PRIME_X), yrbp + ((long) (~yn) & SX_PRIME_Y),
                    zrbp + ((long) zn & SX_PRIME_Z), xb, yb, zb);
            }
            float ac = zaf1 + a1;
            if (ac > 0f) {
                float xc = x1, yc = y1, zc = (float) (zn | 1) + z1;
                value += (ac * ac) * (ac * ac) * sxGrad(seed2,
                    xrbp + SX_PRIME_X, yrbp + SX_PRIME_Y, zrbp + ((long) zn & (SX_PRIME_Z * 2)), xc, yc, zc);
                skipD = true;
            }
        }

        if (!skip5) {
            float a5 = yaf1 + zaf1 + a1;
            if (a5 > 0f) {
                float x5 = x1, y5 = (float) (yn | 1) + y1, z5 = (float) (zn | 1) + z1;
                value += (a5 * a5) * (a5 * a5) * sxGrad(seed2,
                    xrbp + SX_PRIME_X, yrbp + ((long) yn & (SX_PRIME_Y * 2)),
                    zrbp + ((long) zn & (SX_PRIME_Z * 2)), x5, y5, z5);
            }
        }
        if (!skip9) {
            float a9 = xaf1 + zaf1 + a1;
            if (a9 > 0f) {
                float x9 = (float) (xn | 1) + x1, y9 = y1, z9 = (float) (zn | 1) + z1;
                value += (a9 * a9) * (a9 * a9) * sxGrad(seed2,
                    xrbp + ((long) xn & (SX_PRIME_X * 2)), yrbp + SX_PRIME_Y,
                    zrbp + ((long) zn & (SX_PRIME_Z * 2)), x9, y9, z9);
            }
        }
        if (!skipD) {
            float ad = xaf1 + yaf1 + a1;
            if (ad > 0f) {
                float xd = (float) (xn | 1) + x1, yd = (float) (yn | 1) + y1, zd = z1;
                value += (ad * ad) * (ad * ad) * sxGrad(seed2,
                    xrbp + ((long) xn & (SX_PRIME_X * 2)), yrbp + ((long) yn & (SX_PRIME_Y * 2)),
                    zrbp + SX_PRIME_Z, xd, yd, zd);
            }
        }
        return value;
    }

    /**
     * 噪声种类（与 Rust fbm.rs 的 NOISE_* 常量对齐）。
     *
     * <p><b>刻意不提供 NOISE_WORLEY</b>：Java 侧没有单个 worley 入口，
     * 只能用 maxDistance/fractalVoronoi 拼一个"近似值"，其数值与 Rust 的 worley_noise
     * **不一致** —— 那样预览与放置会呈现不同纹理。宁可少一个选项，也不要一个看起来能跑
     * 但结果对不上的东西。需要 worley 时把 warp_noise 的坐标先过一遍 voronoi_noise 即可。
     */
    public static final int NOISE_PERLIN = 0;
    public static final int NOISE_SIMPLEX = 1;
    public static final int NOISE_WHITE = 2;

    /**
     * 基础噪声分发，统一返回 [0,1]（与 Rust call_noise 逐位对应）。
     *
     * <p>注意 perlin/simplex 是 [-1,1] 需映射；white/worley 本身已是 [0,1]。
     */
    public static double callNoise(int type, double x, double y, double z, long seed) {
        return switch (type) {
            case NOISE_PERLIN -> perlinNoise(x, y, z, seed) * 0.5 + 0.5;
            case NOISE_SIMPLEX -> simplexNoise(x, y, z, seed) * 0.5 + 0.5;
            case NOISE_WHITE -> whiteNoise(x, y, z, seed);

            default -> simplexNoise(x, y, z, seed) * 0.5 + 0.5;   // Rust 的 _ 分支也是 simplex
        };
    }

    /**
     * 域扭曲（与 Rust domain_warp_noise 逐位对应）。
     *
     * <p>用三个错位的噪声分别扰动三个轴的坐标，再在扰动后的坐标上采样。
     * 这是程序化材质里做出**大理石纹理、木纹、云彩、风化痕迹**的核心手法 ——
     * 它改变的是"域"本身，与单纯调 scale/roughness 有本质区别。
     *
     * <p>注意三个轴的采样坐标是**错位**的（wx 用 (y,z,x)、wy 用 (z,x,y)、wz 用 (x,y,z)），
     * 这样三个扰动分量彼此不相关；直接照抄这一顺序才能与 Rust 预览一致。
     */
    public static double domainWarpNoise(double x, double y, double z, long seed,
                                         int noiseType, double freq, double strength) {
        long os = seed * 0x9407A33844D96115L;   // HASH_MAGIC1
        double wx = callNoise(noiseType, y * freq, z * freq, x * freq, os + 1) * strength;
        double wy = callNoise(noiseType, z * freq, x * freq, y * freq, os + 2) * strength;
        double wz = callNoise(noiseType, x * freq, y * freq, z * freq, os + 3) * strength;
        return callNoise(noiseType, x * freq + wx, y * freq + wy, z * freq + wz, os);
    }

    /**
     * 旋度噪声（与 Rust curl_noise 逐位对应）：对噪声场取有限差分旋度并归一化。
     *
     * <p><b>性质已实测确认</b>（我曾误写成"无散度场"，实测推翻了它）：
     * <ul>
     *   <li>输出**恒为单位长度**（完全归一化）—— 所以它是**方向场**，不含幅度信息</li>
     *   <li>方向高度**相干**：相邻点方向点积 0.971（随机场≈0），
     *       点积随步长 0.985(0.01)→0.22(0.3)→-0.06(1.0)，相关长度约 0.35</li>
     *   <li><b>并非严格无散度</b>：数值散度随 eps 在 -3.8~+9.4 间剧烈变化。
     *       原因是有限差分未除以 eps，且归一化破坏了散度结构</li>
     * </ul>
     * 结论：它是"方向相干、随位置平滑旋转"的旋涡场，做**旋涡/卷曲/流体感**纹理有效；
     * 但不要指望它有流体模拟那种物理无散度性质。
     *
     * @param out 长度 ≥3 的输出数组，写入归一化后的 (vx, vy, vz)
     */
    public static void curlNoise(double x, double y, double z, long seed,
                                 int noiseType, double freq, double[] out) {
        double eps = 0.01;
        long os = seed * 0x9407A33844D96115L;
        double x0 = callNoise(noiseType, (x + eps) * freq, y * freq, z * freq, os);
        double x1 = callNoise(noiseType, (x - eps) * freq, y * freq, z * freq, os);
        double y0 = callNoise(noiseType, x * freq, (y + eps) * freq, z * freq, os);
        double y1 = callNoise(noiseType, x * freq, (y - eps) * freq, z * freq, os);
        double z0 = callNoise(noiseType, x * freq, y * freq, (z + eps) * freq, os);
        double z1 = callNoise(noiseType, x * freq, y * freq, (z - eps) * freq, os);
        double vx = (y1 - y0) - (z1 - z0);
        double vy = (z1 - z0) - (x1 - x0);
        double vz = (x1 - x0) - (y1 - y0);
        double l = Math.max(0.001, Math.sqrt(vx * vx + vy * vy + vz * vz));
        out[0] = vx / l;
        out[1] = vy / l;
        out[2] = vz / l;
    }

    /**
     * 噪声类型名 → 索引（供 warp_noise / curl 的 noise_type 下拉使用）。
     *
     * <p>默认 simplex：它是这里唯一"无方向性伪影"的基础噪声，做扭曲时最不容易看出网格感。
     */
    public static int baseNoiseIndex(String name) {
        if (name == null) return NOISE_SIMPLEX;
        return switch (name.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "perlin" -> NOISE_PERLIN;
            case "white" -> NOISE_WHITE;
            case "simplex" -> NOISE_SIMPLEX;
            default -> NOISE_SIMPLEX;
        };
    }

    // ==================================================================
    // 流场（LIC 流线）—— flow_field_noise 节点
    //
    // 算法 = Line Integral Convolution：对每个点，沿速度场（curl 噪声）
    // 双向积分出一条流线，在流线上采样一张**固定的白噪声纹理**并加权平均。
    // 结果就是"沿流向的条纹" —— 即用户要的流线效果。
    //
    // ⚠️ 三个已验证的关键约束（12 版离线试错才找到，改动前务必理解）：
    //   ① 纹理必须是**预先固定**的白噪声数组。
    //      绝不能用 whiteNoise(x,y,z,seed) 当纹理 —— 它是逐点 hash 函数，
    //      每次调用都独立随机，LIC 平均独立随机数 = 一律灰色（最隐蔽的坑）。
    //   ② 步长必须让**每步纹理坐标恰好走 1 个纹素**，否则采样点不相关 → 输出噪声。
    //      纹理 512² 铺在 256² 上 = 放大 2 倍 → 步长取 0.5 屏幕像素。
    //   ③ 核跨度（K*step）要远小于图像尺寸，否则会把一切平均掉。
    //
    // ⚠️ 与 Rust 侧（node_preview.rs 的 preview_flow_field）必须**逐位一致**：
    //   · LCG 用纯 64 位整数运算（Java long 溢出回绕 == Rust wrapping_mul）
    //   · 纹理取值走整数高位（>> 40）再归一化，不走浮点，杜绝跨语言分歧
    //   · 所有常量、运算顺序逐字对应
    // ==================================================================

    /** 白噪声纹理边长（2 的幂，便于掩码取模）。 */
    public static final int FLOW_TEX_SIZE = 512;
    /** 纹理掩码 = FLOW_TEX_SIZE - 1。 */
    private static final int FLOW_TEX_MASK = FLOW_TEX_SIZE - 1;
    /** 纹理 LCG 种子（Java / Rust 必须一致）。 */
    private static final long FLOW_TEX_SEED = 0x2545F4914F6CDD1DL;

    /** 懒初始化的白噪声纹理，长度 FLOW_TEX_SIZE²，值域 [0,1]。 */
    private static double[] flowTex;

    /** 生成白噪声纹理（整数 LCG → 取高位归一化，公式与 Rust 侧逐字相同）。 */
    private static double[] flowTexture() {
        double[] t = flowTex;
        if (t != null) return t;
        t = new double[FLOW_TEX_SIZE * FLOW_TEX_SIZE];
        long s = FLOW_TEX_SEED;
        for (int i = 0; i < t.length; i++) {
            s = s * 6364136223846793005L + 1442695040888963407L;   // 溢出回绕 == Rust wrapping_mul
            // ⚠️ 用「有符号右移 + 掩码」而不是 >>> —— Rust 没有 >>>，用掩码模拟极易出错。
            //    两语言对 >> 负数都是算术右移，掩码后再取，结果严格一致。
            t[i] = (double) ((s >> 40) & 0xFFFFFFL) / (double) (1L << 24);
        }
        flowTex = t;
        return t;
    }

    /** 双线性采样白噪声纹理（wrap）。 */
    private static double flowTexSample(double fx, double fy) {
        double[] t = flowTexture();
        int x0 = (int) Math.floor(fx);
        int y0 = (int) Math.floor(fy);
        double tx = fx - x0, ty = fy - y0;
        int xa = x0 & FLOW_TEX_MASK, xb = (x0 + 1) & FLOW_TEX_MASK;
        int ya = y0 & FLOW_TEX_MASK, yb = (y0 + 1) & FLOW_TEX_MASK;
        double a = t[ya * FLOW_TEX_SIZE + xa], b = t[ya * FLOW_TEX_SIZE + xb];
        double c = t[yb * FLOW_TEX_SIZE + xa], d = t[yb * FLOW_TEX_SIZE + xb];
        return (a * (1.0 - tx) + b * tx) * (1.0 - ty) + (c * (1.0 - tx) + d * tx) * ty;
    }

    /**
     * 流场 LIC 单点求值（与 Rust preview_flow_field 逐位一致）。
     *
     * @param x,y,z    已按 scale 缩放过的坐标
     * @param noiseType 速度场用哪种基础噪声
     * @param freq     速度场频率
     * @param texFreq  纹理采样频率（把世界坐标映射到纹素：texFreq = FLOW_TEX_SIZE / scale）
     * @param k        迭代步数（越大流线越长）
     * @param step     每步世界距离（应让每步纹理坐标 ≈1 纹素）
     * @param seed     噪声种子
     * @param outDir   长度 ≥3；写入该点的流动方向（原始未 remap 的单位矢量）
     * @return 流线强度 [0,1]（LIC 结果已做 2%~98% 分位拉伸前的原值，处于 [0,1]）
     */
    public static double flowLic(double x, double y, double z, int noiseType, double freq,
                                 double texFreq, int k, double step, int seed, double[] outDir) {
        long os = seed * 0x9407A33844D96115L;
        double acc = 0.0, wsum = 0.0;
        double[] d = new double[3];

        // 中心采样
        acc += flowTexSample(x * texFreq, y * texFreq);
        wsum += 1.0;

        // 正向积分
        double cx = x, cy = y, cz = z;
        for (int j = 1; j <= k; j++) {
            curlNoise(cx, cy, cz, os, noiseType, freq, d);
            cx += d[0] * step; cy += d[1] * step; cz += d[2] * step;
            double w = 1.0 - (double) j / (double) (k + 1);
            acc += w * flowTexSample(cx * texFreq, cy * texFreq);
            wsum += w;
        }
        // 反向积分
        cx = x; cy = y; cz = z;
        for (int j = 1; j <= k; j++) {
            curlNoise(cx, cy, cz, os, noiseType, freq, d);
            cx -= d[0] * step; cy -= d[1] * step; cz -= d[2] * step;
            double w = 1.0 - (double) j / (double) (k + 1);
            acc += w * flowTexSample(cx * texFreq, cy * texFreq);
            wsum += w;
        }

        if (outDir != null && outDir.length >= 3) {
            curlNoise(x, y, z, os, noiseType, freq, outDir);
        }
        double v = wsum > 0.0 ? acc / wsum : 0.5;
        return v < 0.0 ? 0.0 : (v > 1.0 ? 1.0 : v);
    }

    private NoiseFunc() {}
}
