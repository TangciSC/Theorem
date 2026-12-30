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
 * 颜色数学(Blender GPU shader 逐位移植, 纯 Java):
 * - Mix 19 模式(gpu_shader_material_mix_color.glsl, MA_RAMP 枚举数值)
 * - RGB/HSV/HSL 转换(gpu_shader_common_color_utils.glsl)
 * - Hue/Saturation/Value(gpu_shader_material_hue_sat_val.glsl)
 * - Blackbody / Wavelength(colormanagement.cc 分段多项式 + CIE 匹配表)
 * - Brightness/Contrast、Gamma(compatible_pow)、Invert、RGB to BW、Light Falloff
 */
public final class ColorFunc {

    // ==================================================================
    // Mix 混合模式(MA_RAMP 枚举数值, DNA_material_types.h)
    // ==================================================================

    public static final int BLEND = 0, ADD = 1, MULT = 2, SUB = 3, SCREEN = 4, DIV = 5,
        DIFF = 6, DARK = 7, LIGHT = 8, OVERLAY = 9, DODGE = 10, BURN = 11, HUE = 12,
        SAT = 13, VAL = 14, COLOR = 15, SOFT = 16, LINEAR = 17, EXCLUSION = 18;

    private ColorFunc() {}

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : Math.min(v, hi);
    }

    // ==================================================================
    // RGB/HSV/HSL 转换(gpu_shader_common_color_utils.glsl)
    // ==================================================================

    /** RGB → HSV [h, s, v]。 */
    public static double[] rgbToHsv(double[] rgb) {
        double cmax = Math.max(rgb[0], Math.max(rgb[1], rgb[2]));
        double cmin = Math.min(rgb[0], Math.min(rgb[1], rgb[2]));
        double cdelta = cmax - cmin;
        double v = cmax;
        double s = 0.0, h = 0.0;
        if (cmax != 0.0) {
            s = cdelta / cmax;
        }
        if (s != 0.0) {
            double[] c = new double[]{ (cmax - rgb[0]) / cdelta, (cmax - rgb[1]) / cdelta, (cmax - rgb[2]) / cdelta };
            if (rgb[0] == cmax) h = c[2] - c[1];
            else if (rgb[1] == cmax) h = 2.0 + c[0] - c[2];
            else h = 4.0 + c[1] - c[0];
            h /= 6.0;
            if (h < 0.0) h += 1.0;
        }
        return new double[]{ h, s, v };
    }

    /** HSV → RGB。 */
    public static double[] hsvToRgb(double[] hsv) {
        double h = hsv[0], s = hsv[1], v = hsv[2];
        double[] rgb = new double[3];
        if (s == 0.0) {
            rgb[0] = v; rgb[1] = v; rgb[2] = v;
        } else {
            if (h == 1.0) h = 0.0;
            h *= 6.0;
            double i = Math.floor(h);
            double f = h - i;
            double p = v * (1.0 - s);
            double q = v * (1.0 - (s * f));
            double t = v * (1.0 - (s * (1.0 - f)));
            if (i == 0.0) { rgb[0] = v; rgb[1] = t; rgb[2] = p; }
            else if (i == 1.0) { rgb[0] = q; rgb[1] = v; rgb[2] = p; }
            else if (i == 2.0) { rgb[0] = p; rgb[1] = v; rgb[2] = t; }
            else if (i == 3.0) { rgb[0] = p; rgb[1] = q; rgb[2] = v; }
            else if (i == 4.0) { rgb[0] = t; rgb[1] = p; rgb[2] = v; }
            else { rgb[0] = v; rgb[1] = p; rgb[2] = q; }
        }
        return rgb;
    }

    /** RGB → HSL [h, s, l]。 */
    public static double[] rgbToHsl(double[] rgb) {
        double cmax = Math.max(rgb[0], Math.max(rgb[1], rgb[2]));
        double cmin = Math.min(rgb[0], Math.min(rgb[1], rgb[2]));
        double l = Math.min(1.0, (cmax + cmin) / 2.0);
        double h = 0.0, s = 0.0;
        if (cmax != cmin) {
            double cdelta = cmax - cmin;
            s = l > 0.5 ? cdelta / (2.0 - cmax - cmin) : cdelta / (cmax + cmin);
            if (cmax == rgb[0]) h = (rgb[1] - rgb[2]) / cdelta + (rgb[1] < rgb[2] ? 6.0 : 0.0);
            else if (cmax == rgb[1]) h = (rgb[2] - rgb[0]) / cdelta + 2.0;
            else h = (rgb[0] - rgb[1]) / cdelta + 4.0;
        }
        h /= 6.0;
        return new double[]{ h, s, l };
    }

    /** HSL → RGB。 */
    public static double[] hslToRgb(double[] hsl) {
        double h = hsl[0], s = hsl[1], l = hsl[2];
        double nr = clamp(Math.abs(h * 6.0 - 3.0) - 1.0, 0.0, 1.0);
        double ng = clamp(2.0 - Math.abs(h * 6.0 - 2.0), 0.0, 1.0);
        double nb = clamp(2.0 - Math.abs(h * 6.0 - 4.0), 0.0, 1.0);
        double chroma = (1.0 - Math.abs(2.0 * l - 1.0)) * s;
        return new double[]{ (nr - 0.5) * chroma + l, (ng - 0.5) * chroma + l, (nb - 0.5) * chroma + l };
    }

    // ==================================================================
    // Hue/Saturation/Value(gpu_shader_material_hue_sat_val.glsl)
    // ==================================================================

    /** Hue(0-1, +0.5=色相偏移)/Sat(×)/Val(×)/Fac 混合。 */
    public static double[] hueSatVal(double[] col, double hue, double sat, double val, double fac) {
        double[] hsv = rgbToHsv(col);
        hsv[0] = fract(hsv[0] + hue + 0.5);
        hsv[1] = clamp(hsv[1] * sat, 0.0, 1.0);
        hsv[2] = hsv[2] * val;
        double[] out = hsvToRgb(hsv);
        return mixEnd(col, out, fac);
    }

    private static double fract(double x) {
        return x - Math.floor(x);
    }

    /** endvalue_preserving_mix: (1-t)*a + t*b。 */
    private static double[] mixEnd(double[] a, double[] b, double t) {
        return new double[]{
            (1.0 - t) * a[0] + t * b[0],
            (1.0 - t) * a[1] + t * b[1],
            (1.0 - t) * a[2] + t * b[2]
        };
    }

    // ==================================================================
    // Mix 19 模式(gpu_shader_material_mix_color.glsl)
    // ==================================================================

    /** 颜色混合(fac 0-1, c1 基准/c2 混合, mode = MA_RAMP 数值)。 */
    public static double[] mixColor(double fac, double[] c1, double[] c2, int mode) {
        double f = fac, fm = 1.0 - fac;
        double[] out = new double[3];
        switch (mode) {
            case ADD -> {
                for (int i = 0; i < 3; i++) out[i] = c1[i] + f * c2[i];
            }
            case MULT -> {
                for (int i = 0; i < 3; i++) out[i] = c1[i] * (fm + f * c2[i]);
            }
            case SUB -> {
                for (int i = 0; i < 3; i++) out[i] = c1[i] - f * c2[i];
            }
            case SCREEN -> {
                for (int i = 0; i < 3; i++) out[i] = 1.0 - (fm + f * (1.0 - c2[i])) * (1.0 - c1[i]);
            }
            case DIV -> {
                for (int i = 0; i < 3; i++) {
                    out[i] = c1[i];
                    if (c2[i] != 0.0) out[i] = fm * c1[i] + f * c1[i] / c2[i];
                }
            }
            case DIFF -> {
                for (int i = 0; i < 3; i++) out[i] = mixEnd(c1, new double[]{ Math.abs(c1[0] - c2[0]), Math.abs(c1[1] - c2[1]), Math.abs(c1[2] - c2[2]) }, f)[i];
            }
            case EXCLUSION -> {
                for (int i = 0; i < 3; i++) {
                    double m = mixEnd(c1, new double[]{ c1[0] + c2[0] - 2.0 * c1[0] * c2[0], c1[1] + c2[1] - 2.0 * c1[1] * c2[1], c1[2] + c2[2] - 2.0 * c1[2] * c2[2] }, f)[i];
                    out[i] = Math.max(m, 0.0);
                }
            }
            case DARK -> {
                for (int i = 0; i < 3; i++) out[i] = mixEnd(c1, new double[]{ Math.min(c1[0], c2[0]), Math.min(c1[1], c2[1]), Math.min(c1[2], c2[2]) }, f)[i];
            }
            case LIGHT -> {
                for (int i = 0; i < 3; i++) out[i] = mixEnd(c1, new double[]{ Math.max(c1[0], c2[0]), Math.max(c1[1], c2[1]), Math.max(c1[2], c2[2]) }, f)[i];
            }
            case OVERLAY -> {
                for (int i = 0; i < 3; i++) {
                    if (c1[i] < 0.5) out[i] = c1[i] * (fm + 2.0 * f * c2[i]);
                    else out[i] = 1.0 - (fm + 2.0 * f * (1.0 - c2[i])) * (1.0 - c1[i]);
                }
            }
            case DODGE -> {
                for (int i = 0; i < 3; i++) {
                    out[i] = c1[i];
                    if (out[i] != 0.0) {
                        double tmp = 1.0 - f * c2[i];
                        if (tmp <= 0.0) out[i] = 1.0;
                        else if ((tmp = out[i] / tmp) > 1.0) out[i] = 1.0;
                        else out[i] = tmp;
                    }
                }
            }
            case BURN -> {
                for (int i = 0; i < 3; i++) {
                    double tmp = fm + f * c2[i];
                    if (tmp <= 0.0) out[i] = 0.0;
                    else if ((tmp = (1.0 - (1.0 - c1[i]) / tmp)) < 0.0) out[i] = 0.0;
                    else if (tmp > 1.0) out[i] = 1.0;
                    else out[i] = tmp;
                }
            }
            case HUE -> {
                out = c1.clone();
                double[] hsv2 = rgbToHsv(c2);
                if (hsv2[1] != 0.0) {
                    double[] hsv = rgbToHsv(out);
                    hsv[0] = hsv2[0];
                    double[] tmp = hsvToRgb(hsv);
                    out = mixEnd(out, tmp, f);
                }
            }
            case SAT -> {
                out = c1.clone();
                double[] hsv = rgbToHsv(out);
                if (hsv[1] != 0.0) {
                    double[] hsv2 = rgbToHsv(c2);
                    hsv[1] = (1.0 - f) * hsv[1] + f * hsv2[1];
                    out = hsvToRgb(hsv);
                }
            }
            case VAL -> {
                double[] hsv = rgbToHsv(c1);
                double[] hsv2 = rgbToHsv(c2);
                hsv[2] = (1.0 - f) * hsv[2] + f * hsv2[2];
                out = hsvToRgb(hsv);
            }
            case COLOR -> {
                out = c1.clone();
                double[] hsv2 = rgbToHsv(c2);
                if (hsv2[1] != 0.0) {
                    double[] hsv = rgbToHsv(out);
                    hsv[0] = hsv2[0];
                    hsv[1] = hsv2[1];
                    double[] tmp = hsvToRgb(hsv);
                    out = mixEnd(out, tmp, f);
                }
            }
            case SOFT -> {
                double[] scr = new double[3];
                for (int i = 0; i < 3; i++) scr[i] = 1.0 - (1.0 - c2[i]) * (1.0 - c1[i]);
                for (int i = 0; i < 3; i++) out[i] = fm * c1[i] + f * ((1.0 - c1[i]) * c2[i] * c1[i] + c1[i] * scr[i]);
            }
            case LINEAR -> {
                for (int i = 0; i < 3; i++) out[i] = c1[i] + f * (2.0 * (c2[i] - 0.5));
            }
            default -> {   // BLEND
                for (int i = 0; i < 3; i++) out[i] = (1.0 - f) * c1[i] + f * c2[i];
            }
        }
        return out;
    }

    // ==================================================================
    // Brightness/Contrast / Gamma / Invert / RGB to BW / Light Falloff
    // ==================================================================

    /** Brightness(-100~100)/Contrast(-100~100): a=1+c, b=bright-c*0.5, max(a*col+b, 0)。 */
    public static double[] brightnessContrast(double[] col, double brightness, double contrast) {
        double a = 1.0 + contrast;
        double b = brightness - contrast * 0.5;
        return new double[]{
            Math.max(a * col[0] + b, 0.0),
            Math.max(a * col[1] + b, 0.0),
            Math.max(a * col[2] + b, 0.0)
        };
    }

    /** Gamma: 分量 > 0 时 pow(col, g)(Blender compatible_pow 保护)。 */
    public static double[] gammaCol(double[] col, double g) {
        return new double[]{
            col[0] > 0.0 ? Math.pow(col[0], g) : col[0],
            col[1] > 0.0 ? Math.pow(col[1], g) : col[1],
            col[2] > 0.0 ? Math.pow(col[2], g) : col[2]
        };
    }

    /** Invert: mix(col, 1-col, fac)。 */
    public static double[] invertCol(double[] col, double fac) {
        return mixEnd(col, new double[]{ 1.0 - col[0], 1.0 - col[1], 1.0 - col[2] }, fac);
    }

    /** RGB to BW: dot(rgb, luminance 系数)。 */
    public static double rgbToBw(double[] col) {
        return 0.2126 * col[0] + 0.7152 * col[1] + 0.0722 * col[2];
    }

    /** Light Falloff: strength / (smooth + 1)(ray_length=1.0, Blender CPU 语义)。 */
    public static double lightFalloff(double strength, double smooth) {
        return strength / (smooth + 1.0);
    }

    // ==================================================================
    // Blackbody(colormanagement.cc 分段多项式, 输出 rec709 线性值)
    // ==================================================================

    private static final double[][] BLACKBODY_R = {
        { 1.61919106e+03, -2.05010916e-03, 5.02995757e+00 },
        { 2.48845471e+03, -1.11330907e-03, 3.22621544e+00 },
        { 3.34143193e+03, -4.86551192e-04, 1.76486769e+00 },
        { 4.09461742e+03, -1.27446582e-04, 7.25731635e-01 },
        { 4.67028036e+03, 2.91258199e-05, 1.26703442e-01 },
        { 4.59509185e+03, 2.87495649e-05, 1.50345020e-01 },
        { 3.78717450e+03, 9.35907826e-06, 3.99075871e-01 }
    };
    private static final double[][] BLACKBODY_G = {
        { -4.88999748e+02, 6.04330754e-04, -7.55807526e-02 },
        { -7.55994277e+02, 3.16730098e-04, 4.78306139e-01 },
        { -1.02363977e+03, 1.20223470e-04, 9.36662319e-01 },
        { -1.26571316e+03, 4.87340896e-06, 1.27054498e+00 },
        { -1.42529332e+03, -4.01150431e-05, 1.43972784e+00 },
        { -1.17554822e+03, -2.16378048e-05, 1.30408023e+00 },
        { -5.00799571e+02, -4.59832026e-06, 1.09098763e+00 }
    };
    private static final double[][] BLACKBODY_B = {
        { 5.96945309e-11, -4.85742887e-08, -9.70622247e-05, -4.07936148e-03 },
        { 2.40430366e-11, 5.55021075e-08, -1.98503712e-04, 2.89312858e-02 },
        { -1.40949732e-11, 1.89878968e-07, -3.56632824e-04, 9.10767778e-02 },
        { -3.61460868e-11, 2.84822009e-07, -4.93211319e-04, 1.56723440e-01 },
        { -1.97075738e-11, 1.75359352e-07, -2.50542825e-04, -2.22783266e-02 },
        { -1.61997957e-13, -1.64216008e-08, 3.86216271e-04, -7.38077418e-01 },
        { 6.72650283e-13, -2.73078809e-08, 4.24098264e-04, -7.52335691e-01 }
    };

    /** 温度 K(800-12000)→ RGB(rec709 线性, 负值 clamp 0)。 */
    public static double[] blackbody(double t) {
        double r, g, b;
        if (t >= 12000.0) {
            r = 0.8262954810464208;
            g = 0.9945080501520986;
            b = 1.566307710274283;
        } else if (t < 800.0) {
            r = 5.413294490189271;
            g = -0.20319390035873933;
            b = -0.0822535242887164;
        } else {
            int i = t >= 6365.0 ? 6 : t >= 3315.0 ? 5 : t >= 1902.0 ? 4
                : t >= 1449.0 ? 3 : t >= 1167.0 ? 2 : t >= 965.0 ? 1 : 0;
            double[] rp = BLACKBODY_R[i], gp = BLACKBODY_G[i], bp = BLACKBODY_B[i];
            double ti = 1.0 / t;
            r = rp[0] * ti + rp[1] * t + rp[2];
            g = gp[0] * ti + gp[1] * t + gp[2];
            b = ((bp[0] * t + bp[1]) * t + bp[2]) * t + bp[3];
        }
        return new double[]{ Math.max(r, 0.0), Math.max(g, 0.0), Math.max(b, 0.0) };
    }

    // ==================================================================
    // Wavelength(colormanagement.cc CIE 匹配表 380-780nm 每 5nm + XYZ→RGB)
    // ==================================================================

    private static final double[][] CIE = {
        { 0.0014, 0.0000, 0.0065 }, { 0.0022, 0.0001, 0.0105 }, { 0.0042, 0.0001, 0.0201 },
        { 0.0076, 0.0002, 0.0362 }, { 0.0143, 0.0004, 0.0679 }, { 0.0232, 0.0006, 0.1102 },
        { 0.0435, 0.0012, 0.2074 }, { 0.0776, 0.0022, 0.3713 }, { 0.1344, 0.0040, 0.6456 },
        { 0.2148, 0.0073, 1.0391 }, { 0.2839, 0.0116, 1.3856 }, { 0.3285, 0.0168, 1.6230 },
        { 0.3483, 0.0230, 1.7471 }, { 0.3481, 0.0298, 1.7826 }, { 0.3362, 0.0380, 1.7721 },
        { 0.3187, 0.0480, 1.7441 }, { 0.2908, 0.0600, 1.6692 }, { 0.2511, 0.0739, 1.5281 },
        { 0.1954, 0.0910, 1.2876 }, { 0.1421, 0.1126, 1.0419 }, { 0.0956, 0.1390, 0.8130 },
        { 0.0580, 0.1693, 0.6162 }, { 0.0320, 0.2080, 0.4652 }, { 0.0147, 0.2586, 0.3533 },
        { 0.0049, 0.3230, 0.2720 }, { 0.0024, 0.4073, 0.2123 }, { 0.0093, 0.5030, 0.1582 },
        { 0.0291, 0.6082, 0.1117 }, { 0.0633, 0.7100, 0.0782 }, { 0.1096, 0.7932, 0.0573 },
        { 0.1655, 0.8620, 0.0422 }, { 0.2257, 0.9149, 0.0298 }, { 0.2904, 0.9540, 0.0203 },
        { 0.3597, 0.9803, 0.0134 }, { 0.4334, 0.9950, 0.0087 }, { 0.5121, 1.0000, 0.0057 },
        { 0.5945, 0.9950, 0.0039 }, { 0.6784, 0.9786, 0.0027 }, { 0.7621, 0.9520, 0.0021 },
        { 0.8425, 0.9154, 0.0018 }, { 0.9163, 0.8700, 0.0017 }, { 0.9786, 0.8163, 0.0014 },
        { 1.0263, 0.7570, 0.0011 }, { 1.0567, 0.6949, 0.0010 }, { 1.0622, 0.6310, 0.0008 },
        { 1.0456, 0.5668, 0.0006 }, { 1.0026, 0.5030, 0.0003 }, { 0.9384, 0.4412, 0.0002 },
        { 0.8544, 0.3810, 0.0002 }, { 0.7514, 0.3210, 0.0001 }, { 0.6424, 0.2650, 0.0000 },
        { 0.5419, 0.2170, 0.0000 }, { 0.4479, 0.1750, 0.0000 }, { 0.3608, 0.1382, 0.0000 },
        { 0.2835, 0.1070, 0.0000 }, { 0.2187, 0.0816, 0.0000 }, { 0.1649, 0.0610, 0.0000 },
        { 0.1212, 0.0446, 0.0000 }, { 0.0874, 0.0320, 0.0000 }, { 0.0636, 0.0232, 0.0000 },
        { 0.0468, 0.0170, 0.0000 }, { 0.0329, 0.0119, 0.0000 }, { 0.0227, 0.0082, 0.0000 },
        { 0.0158, 0.0057, 0.0000 }, { 0.0114, 0.0041, 0.0000 }, { 0.0081, 0.0029, 0.0000 },
        { 0.0058, 0.0021, 0.0000 }, { 0.0041, 0.0015, 0.0000 }, { 0.0029, 0.0010, 0.0000 },
        { 0.0020, 0.0007, 0.0000 }, { 0.0014, 0.0005, 0.0000 }, { 0.0010, 0.0004, 0.0000 },
        { 0.0007, 0.0002, 0.0000 }, { 0.0005, 0.0002, 0.0000 }, { 0.0003, 0.0001, 0.0000 },
        { 0.0002, 0.0001, 0.0000 }, { 0.0002, 0.0001, 0.0000 }, { 0.0001, 0.0000, 0.0000 },
        { 0.0001, 0.0000, 0.0000 }, { 0.0001, 0.0000, 0.0000 }, { 0.0000, 0.0000, 0.0000 }
    };

    /** XYZ → 线性 RGB(sRGB 标准矩阵, Blender OCIO 默认 Rec.709 近似)。 */
    private static double[] xyzToRgb(double[] xyz) {
        return new double[]{
            3.2404542 * xyz[0] - 1.5371385 * xyz[1] - 0.4985314 * xyz[2],
            -0.9692660 * xyz[0] + 1.8760108 * xyz[1] + 0.0415560 * xyz[2],
            0.0556434 * xyz[0] - 0.2040259 * xyz[1] + 1.0572252 * xyz[2]
        };
    }

    /** 波长 nm(380-780)→ RGB(CIE 插值 × 1/2.52 缩放 + clamp)。 */
    public static double[] wavelength(double nm) {
        double[] rgb = new double[3];
        double ii = (nm - 380.0) * (1.0 / 5.0);
        int i = (int) ii;
        if (i < 0 || i >= 80) {
            rgb[0] = 0.0; rgb[1] = 0.0; rgb[2] = 0.0;
        } else {
            ii -= i;
            double[] c = CIE[i];
            double[] xyz = { c[0] + ii * (CIE[i + 1][0] - c[0]),
                             c[1] + ii * (CIE[i + 1][1] - c[1]),
                             c[2] + ii * (CIE[i + 1][2] - c[2]) };
            rgb = xyzToRgb(xyz);
        }
        for (int k = 0; k < 3; k++) {
            rgb[k] *= 1.0 / 2.52;
            rgb[k] = clamp(rgb[k], 0.0, 1.0);
        }
        return rgb;
    }

    // ==================================================================
    // ColorRamp(BKE_colorband_evaluate, colorband.cc 移植)
    // ==================================================================

    /** 色带色标(JSON 持久化)。 */
    public static class RampStop {
        public double pos, r, g, b, a;
        public RampStop() {}
        public RampStop(double pos, double r, double g, double b, double a) {
            this.pos = pos; this.r = r; this.g = g; this.b = b; this.a = a;
        }
    }

    public static final int RAMP_INTERP_LINEAR = 0;
    public static final int RAMP_INTERP_EASE = 1;
    public static final int RAMP_INTERP_CONSTANT = 2;
    public static final int RAMP_INTERP_BSPLINE = 3;
    public static final int RAMP_INTERP_CARDINAL = 4;
    public static final int RAMP_MODE_RGB = 0;
    public static final int RAMP_MODE_HSV = 1;
    public static final int RAMP_MODE_HSL = 2;

    /** 4 点样条权重(Blender key_curve_position_weights)。 */
    private static double[] keyWeights(double t, boolean cardinal) {
        double t2 = t * t, t3 = t2 * t;
        double fc = cardinal ? 0.71 : 0.0;
        if (cardinal) {
            return new double[]{
                -fc * t3 + 2.0 * fc * t2 - fc * t,
                (2.0 - fc) * t3 + (fc - 3.0) * t2 + 1.0,
                (fc - 2.0) * t3 + (3.0 - 2.0 * fc) * t2 + fc * t,
                fc * t3 - fc * t2
            };
        }
        return new double[]{
            -0.16666666 * t3 + 0.5 * t2 - 0.5 * t + 0.16666666,
            0.5 * t3 - t2 + 0.66666666,
            -0.5 * t3 + 0.5 * t2 + 0.5 * t + 0.16666666,
            0.16666666 * t3
        };
    }

    /** 色相插值(Blender colorband_hue_interp, NEAR 模式)。 */
    private static double hueInterp(double mfac, double fac, double h1, double h2) {
        h1 = h1 < 1.0 ? h1 : h1 - 1.0;
        h2 = h2 < 1.0 ? h2 : h2 - 1.0;
        int mode = 0;
        if (h1 < h2 && h2 - h1 > 0.5) mode = 1;
        else if (h1 > h2 && h2 - h1 < -0.5) mode = 2;
        double hi;
        if (mode == 1) hi = mfac * (h1 + 1.0) + fac * h2;
        else if (mode == 2) hi = mfac * h1 + fac * (h2 + 1.0);
        else hi = mfac * h1 + fac * h2;
        return hi < 1.0 ? hi : hi - 1.0;
    }

    /** 色带求值(stops 按 pos 升序; interp 插值模式; mode RGB/HSV/HSL; HSV/HSL 强制线性+色相插值)。 */
    public static double[] rampEvaluate(java.util.List<RampStop> stops, double in, int interp, int mode) {
        int tot = stops.size();
        if (tot == 0) return new double[]{ 0.5, 0.5, 0.5, 1.0 };
        RampStop first = stops.get(0), last = stops.get(tot - 1);
        int ipotype = (mode == RAMP_MODE_RGB) ? interp : RAMP_INTERP_LINEAR;
        if (tot == 1) {
            RampStop s = stops.get(0);
            return new double[]{ s.r, s.g, s.b, s.a };
        }
        if (in <= first.pos && (ipotype <= RAMP_INTERP_CONSTANT)) {
            return new double[]{ first.r, first.g, first.b, first.a };
        }
        // 找第一个 pos > in 的色标
        int a = 0;
        while (a < tot && stops.get(a).pos <= in) a++;
        RampStop cbd1, cbd2;
        boolean afterLast = false;
        double rightPos;
        if (a == tot) {
            cbd2 = stops.get(tot - 1);
            cbd1 = new RampStop(1.0, cbd2.r, cbd2.g, cbd2.b, cbd2.a);
            afterLast = true;
        } else if (a == 0) {
            cbd1 = stops.get(0);
            cbd2 = new RampStop(0.0, cbd1.r, cbd1.g, cbd1.b, cbd1.a);
        } else {
            cbd2 = stops.get(a - 1);
            cbd1 = stops.get(a);
        }
        if (afterLast && ipotype <= RAMP_INTERP_CONSTANT) {
            return new double[]{ cbd2.r, cbd2.g, cbd2.b, cbd2.a };
        }
        if (ipotype == RAMP_INTERP_CONSTANT) {
            return new double[]{ cbd2.r, cbd2.g, cbd2.b, cbd2.a };
        }
        double fac;
        if (cbd2.pos != cbd1.pos) {
            fac = (in - cbd1.pos) / (cbd2.pos - cbd1.pos);
        } else {
            fac = (a != tot) ? 0.0 : 1.0;
        }
        if (ipotype == RAMP_INTERP_BSPLINE || ipotype == RAMP_INTERP_CARDINAL) {
            RampStop cbd0, cbd3;
            cbd0 = (a >= tot - 1) ? cbd1 : stops.get(a + 1);
            cbd3 = (a < 2) ? cbd2 : stops.get(a - 2);
            fac = clamp(fac, 0.0, 1.0);
            double[] t = keyWeights(fac, ipotype == RAMP_INTERP_CARDINAL);
            return new double[]{
                clamp(t[3] * cbd3.r + t[2] * cbd2.r + t[1] * cbd1.r + t[0] * cbd0.r, 0, 1),
                clamp(t[3] * cbd3.g + t[2] * cbd2.g + t[1] * cbd1.g + t[0] * cbd0.g, 0, 1),
                clamp(t[3] * cbd3.b + t[2] * cbd2.b + t[1] * cbd1.b + t[0] * cbd0.b, 0, 1),
                clamp(t[3] * cbd3.a + t[2] * cbd2.a + t[1] * cbd1.a + t[0] * cbd0.a, 0, 1)
            };
        }
        if (ipotype == RAMP_INTERP_EASE) {
            double f2 = fac * fac;
            fac = 3.0 * f2 - 2.0 * f2 * fac;
        }
        double mfac = 1.0 - fac;
        if (mode == RAMP_MODE_HSV) {
            double[] c1 = rgbToHsv(new double[]{ cbd1.r, cbd1.g, cbd1.b });
            double[] c2 = rgbToHsv(new double[]{ cbd2.r, cbd2.g, cbd2.b });
            double h = hueInterp(mfac, fac, c1[0], c2[0]);
            double[] rgb = hsvToRgb(new double[]{ h, mfac * c1[1] + fac * c2[1], mfac * c1[2] + fac * c2[2] });
            return new double[]{ rgb[0], rgb[1], rgb[2], mfac * cbd1.a + fac * cbd2.a };
        }
        if (mode == RAMP_MODE_HSL) {
            double[] c1 = rgbToHsl(new double[]{ cbd1.r, cbd1.g, cbd1.b });
            double[] c2 = rgbToHsl(new double[]{ cbd2.r, cbd2.g, cbd2.b });
            double h = hueInterp(mfac, fac, c1[0], c2[0]);
            double[] rgb = hslToRgb(new double[]{ h, mfac * c1[1] + fac * c2[1], mfac * c1[2] + fac * c2[2] });
            return new double[]{ rgb[0], rgb[1], rgb[2], mfac * cbd1.a + fac * cbd2.a };
        }
        return new double[]{
            mfac * cbd1.r + fac * cbd2.r,
            mfac * cbd1.g + fac * cbd2.g,
            mfac * cbd1.b + fac * cbd2.b,
            mfac * cbd1.a + fac * cbd2.a
        };
    }

    // ==================================================================
    // RGB Curves(Blender 还原: 控制点 6 维 [x, y, hx1, hy1, hx2, hy2] 贝塞尔手柄;
    // h1 = 左手柄(控制前段), h2 = 右手柄(控制后段); 每段 cubic bezier。
    // 求值用采样表(每段 16 采样, 按 x 排序, 均匀插值) —— 与 Blender CurveMapping 表机制一致)
    // ==================================================================

    /** 自动手柄(Blender 平滑手柄近似): 中间点 C1 连续, 端点与邻段对齐。
     *  @return 6 维控制点 [x, y, hx1, hy1, hx2, hy2] */
    public static double[] autoHandles(java.util.List<double[]> pts, int i) {
        double[] p = pts.get(i);
        double hx1, hy1, hx2, hy2;
        int n = pts.size();
        if (n <= 1) {
            hx1 = p[0]; hy1 = p[1]; hx2 = p[0]; hy2 = p[1];
        } else if (i == 0) {
            double[] q = pts.get(1);
            hx2 = p[0] + (q[0] - p[0]) / 3.0;
            hy2 = p[1] + (q[1] - p[1]) / 3.0;
            hx1 = p[0] - (q[0] - p[0]) / 3.0;
            hy1 = p[1] - (q[1] - p[1]) / 3.0;
        } else if (i == n - 1) {
            double[] q = pts.get(n - 2);
            hx1 = p[0] + (p[0] - q[0]) / 3.0;
            hy1 = p[1] + (p[1] - q[1]) / 3.0;
            hx2 = p[0] - (p[0] - q[0]) / 3.0;
            hy2 = p[1] - (p[1] - q[1]) / 3.0;
        } else {
            double[] a = pts.get(i - 1), b = pts.get(i + 1);
            double tx = (b[0] - a[0]) / 6.0, ty = (b[1] - a[1]) / 6.0;
            hx1 = p[0] - tx; hy1 = p[1] - ty;
            hx2 = p[0] + tx; hy2 = p[1] + ty;
        }
        return new double[]{ p[0], p[1], hx1, hy1, hx2, hy2 };
    }

    /** 归一化控制点: 2 维 [x,y] → 6 维自动手柄; 6 维原样。 */
    public static java.util.List<double[]> normalizeCurve(java.util.List<double[]> pts) {
        java.util.List<double[]> out = new java.util.ArrayList<>(pts.size());
        for (int i = 0; i < pts.size(); i++) {
            double[] p = pts.get(i);
            if (p.length >= 6) out.add(p);
            else {
                java.util.List<double[]> tmp = pts;   // 手柄计算需要相邻点
                out.add(autoHandles(tmp, i));
            }
        }
        return out;
    }

    /** 贝塞尔段采样(控制点 i → i+1), 追加 (x,y) 点。 */
    private static void bezierSegment(double[] p0, double[] p1, java.util.List<double[]> out) {
        double h1x = p0[4], h1y = p0[5];      // p0 右手柄
        double h2x = p1[2], h2y = p1[3];      // p1 左手柄
        for (int s = 1; s <= 16; s++) {
            double t = s / 16.0;
            double mt = 1.0 - t;
            double a = mt * mt * mt, b = 3 * mt * mt * t, c = 3 * mt * t * t, d = t * t * t;
            out.add(new double[]{
                a * p0[0] + b * h1x + c * h2x + d * p1[0],
                a * p0[1] + b * h1y + c * h2y + d * p1[1]
            });
        }
    }

    /** 曲线采样表: 每段 16 采样 → 按 x 排序 → x 均匀 n 点 (xi, yi)。 */
    public static double[][] curveTable(java.util.List<double[]> pts, int n) {
        java.util.List<double[]> samples = new java.util.ArrayList<>();
        for (int i = 0; i < pts.size() - 1; i++) {
            samples.add(new double[]{ pts.get(i)[0], pts.get(i)[1] });
            bezierSegment(pts.get(i), pts.get(i + 1), samples);
        }
        if (!samples.isEmpty()) {
            double[] last = pts.get(pts.size() - 1);
            samples.add(new double[]{ last[0], last[1] });
        }
        samples.sort((a, b) -> Double.compare(a[0], b[0]));
        double[][] tab = new double[n][2];
        if (samples.isEmpty()) {
            for (int i = 0; i < n; i++) tab[i][0] = (double) i / (n - 1);
            return tab;
        }
        for (int i = 0; i < n; i++) {
            double x = (double) i / (n - 1);
            tab[i][0] = x;
            // 线性插值(水平外推)
            double[] first = samples.get(0), last = samples.get(samples.size() - 1);
            if (x <= first[0]) tab[i][1] = first[1];
            else if (x >= last[0]) tab[i][1] = last[1];
            else {
                double prevX = first[0], prevY = first[1];
                for (double[] s : samples) {
                    if (s[0] >= x) {
                        double t = s[0] != prevX ? (x - prevX) / (s[0] - prevX) : 0.0;
                        tab[i][1] = prevY * (1.0 - t) + s[1] * t;
                        break;
                    }
                    prevX = s[0];
                    prevY = s[1];
                }
            }
        }
        return tab;
    }

    /** 曲线求值(贝塞尔手柄; x 越界水平外推)。 */
    public static double curveEvaluate(java.util.List<double[]> pts, double x) {
        java.util.List<double[]> norm = normalizeCurve(pts);
        double[][] tab = curveTable(norm, 128);
        if (tab.length == 0) return x;
        if (x <= tab[0][0]) return tab[0][1];
        if (x >= tab[tab.length - 1][0]) return tab[tab.length - 1][1];
        int i = (int) (x * (tab.length - 1));
        if (i >= tab.length - 1) i = tab.length - 2;
        double t = tab[i + 1][0] != tab[i][0] ? (x - tab[i][0]) / (tab[i + 1][0] - tab[i][0]) : 0.0;
        return tab[i][1] * (1.0 - t) + tab[i + 1][1] * t;
    }
}
