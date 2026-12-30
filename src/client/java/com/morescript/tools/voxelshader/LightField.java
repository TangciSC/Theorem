package com.morescript.tools.voxelshader;

import com.morescript.jni.NativeLibLoader;
import com.morescript.jni.NativeVoxelShader;

import java.util.List;

/**
 * 光照场求值（ADR-003 §5）：逐面可见性掩码 + 逐面辐照度。
 *
 * 两条通路，语义等价：
 * <ul>
 *   <li><b>Rust 通路</b>：{@link NativeVoxelShader}（rayon 并行）</li>
 *   <li><b>Java 回退</b>：{@link #shadeJava}（DLL 缺失环境 / A-B 对照）</li>
 * </ul>
 * 任何失败都退到 Java，绝不让 DLL 问题变成"功能不可用"。
 */
public class LightField {

    /**
     * 未着色哨兵值。
     *
     * **必须是负数**：{@code ambient = 0} 是合法参数，此时「已着色但全黑」（shade = 0）
     * 与「未着色」必须可区分。与 Rust {@code lighting::NO_SHADE} 保持一致。
     */
    public static final float NO_SHADE = -1.0f;

    /** 距离软核，与 Rust {@code lighting::SOFT_CORE} 一致。 */
    private static final float SOFT_CORE = 0.5f;

    /** 面法线（位 0..5 = +X,−X,+Y,−Y,+Z,−Z），与 Rust {@code grid::FACE_NORMALS} 一致。 */
    public static final float[][] FACE_NORMALS = {
        { 1f, 0f, 0f }, { -1f, 0f, 0f },
        { 0f, 1f, 0f }, { 0f, -1f, 0f },
        { 0f, 0f, 1f }, { 0f, 0f, -1f },
    };

    /** 该次求值是否走了原生通路（供调试面板显示）。 */
    private boolean usedNative;
    /** 强制 Java 回退（A/B 对照：验证两条通路语义等价）。 */
    private boolean forceJava;

    /** 强制使用 Java 回退通路；返回自身便于串接。 */
    public LightField forceJava(boolean v) {
        this.forceJava = v;
        return this;
    }
    /** 回退次数统计。 */
    private static int nativeFailures;

    public boolean usedNative() { return usedNative; }

    public static int nativeFailures() { return nativeFailures; }

    /**
     * 逐面可见性掩码。
     *
     * @param cameraPos   相机世界坐标（{@code null} 时退化为"只算暴露面"）
     * @param exposedOnly 为 true 时忽略视锥（对照用）
     */
    public byte[] visibility(VoxelShaderGrid grid, float[] viewProjection,
                             float[] cameraPos, boolean exposedOnly) {
        if (forceJava) return visibilityJava(grid, viewProjection, cameraPos, exposedOnly);
        if (viewProjection != null && cameraPos != null && !exposedOnly) {
            try {
        // 26.2 FFM 迁移：原生库加载已由 com.morescript.ffm.NativeLibraryLoader
        // 惰性完成，无需在此预热。
                if (NativeLibLoader.isVoxelShaderLoaded()) {
                    byte[] m = NativeVoxelShader.faceVisibility(
                        grid.solid, grid.sizeX, grid.sizeY, grid.sizeZ,
                        grid.pad, grid.minX, grid.minY, grid.minZ,
                        viewProjection, false);
                    if (m != null && m.length == grid.length()) {
                        usedNative = true;
                        return m;
                    }
                    nativeFailures++;
                }
            } catch (Throwable t) {
                nativeFailures++;
            }
        }
        return visibilityJava(grid, viewProjection, cameraPos, exposedOnly);
    }

    /**
     * 逐面辐照度。
     *
     * @return 长度 {@code 2*len}：前段 shade（未着色 = {@link #NO_SHADE}），后段选定面索引
     */
    public float[] shade(VoxelShaderGrid grid, byte[] faceMask, List<VoxelLight> lights,
                         VoxelShaderEngine.Settings cfg) {
        if (forceJava) return shadeJava(grid, faceMask, lights, cfg);
        int n = lights.size();
        float[] pos = new float[n * 3];
        int[] rgb = new int[n];
        float[] scalar = new float[n * 4];
        for (int i = 0; i < n; i++) {
            VoxelLight l = lights.get(i);
            l.sanitize();
            pos[i * 3] = (float) l.x;
            pos[i * 3 + 1] = (float) l.y;
            pos[i * 3 + 2] = (float) l.z;
            rgb[i] = l.rgb;
            scalar[i * 4] = l.intensity;
            scalar[i * 4 + 1] = l.decay;
            scalar[i * 4 + 2] = l.radius;
            scalar[i * 4 + 3] = l.alpha;
        }

        float[] settings = {
            cfg.ambient, cfg.ambientHorizon, cfg.aoStrength,
            cfg.shadowSoftness, cfg.wrap, cfg.sunIntensity, cfg.sunSoftness
        };
        float[] sunDir = { cfg.sunDirX, cfg.sunDirY, cfg.sunDirZ };

        try {
        // 26.2 FFM 迁移：原生库加载已由 com.morescript.ffm.NativeLibraryLoader
        // 惰性完成，无需在此预热。
            if (NativeLibLoader.isVoxelShaderLoaded()) {
                float[] out = NativeVoxelShader.shadeFaces(
                    grid.solid, grid.fill, grid.sizeX, grid.sizeY, grid.sizeZ,
                    grid.pad, grid.minX, grid.minY, grid.minZ,
                    faceMask, pos, rgb, scalar,
                    settings, cfg.castShadows ? Math.max(1, cfg.shadowSamples) : 1,
                    sunDir, cfg.sunRgb, cfg.sunEnabled);
                if (out != null && out.length == grid.length() * 2) {
                    usedNative = true;
                    return out;
                }
                nativeFailures++;
            }
        } catch (Throwable t) {
            nativeFailures++;
        }
        return shadeJava(grid, faceMask, lights, cfg);
    }

    // ------------------------------------------------------------------ 回退通路

    /** Java 等价实现（与 Rust {@code voxelshader_lib} 逐式对应）。 */
    public static byte[] visibilityJava(VoxelShaderGrid grid, float[] viewProjection,
                                        float[] cameraPos, boolean exposedOnly) {
        byte[] mask = new byte[grid.length()];
        float[] planes = viewProjection == null ? null : extractPlanes(viewProjection);
        boolean useFrustum = planes != null && cameraPos != null && !exposedOnly;

        for (int bx = 0; bx < grid.sizeX; bx++) {
            for (int by = 0; by < grid.sizeY; by++) {
                for (int bz = 0; bz < grid.sizeZ; bz++) {
                    int i = bx * grid.strideYZ() + by * grid.sizeZ + bz;
                    if (grid.solid[i] == 0) continue;
                    int exposed = exposedMask(grid, bx, by, bz);
                    if (exposed == 0) continue;
                    if (!useFrustum) {
                        mask[i] = (byte) exposed;
                        continue;
                    }
                    float wx = grid.minX - grid.pad + bx;
                    float wy = grid.minY - grid.pad + by;
                    float wz = grid.minZ - grid.pad + bz;
                    if (!aabbInside(planes, wx, wy, wz)) continue;

                    int m = 0;
                    for (int f = 0; f < 6; f++) {
                        if ((exposed & (1 << f)) == 0) continue;
                        float[] n = FACE_NORMALS[f];
                        float cx = wx + 0.5f + n[0] * 0.5f;
                        float cy = wy + 0.5f + n[1] * 0.5f;
                        float cz = wz + 0.5f + n[2] * 0.5f;
                        // 背面剔除：法线须朝向相机
                        float facing = n[0] * (cameraPos[0] - cx)
                                     + n[1] * (cameraPos[1] - cy)
                                     + n[2] * (cameraPos[2] - cz);
                        if (facing <= 0f) continue;
                        if (pointInside(planes, cx, cy, cz)) m |= 1 << f;
                    }
                    mask[i] = (byte) m;
                }
            }
        }
        return mask;
    }

    /** Java 等价实现（与 Rust {@code shade_faces} 逐式对应，含 T2 的太阳/半球环境/AO）。 */
    public static float[] shadeJava(VoxelShaderGrid grid, byte[] faceMask,
                                    List<VoxelLight> lights, VoxelShaderEngine.Settings cfg) {
        int len = grid.length();
        float[] out = new float[len * 2];
        java.util.Arrays.fill(out, 0, len, NO_SHADE);

        float amb = clamp01(cfg.ambient);
        float horizon = clamp01(cfg.ambientHorizon);
        float aoStrength = clamp01(cfg.aoStrength);
        float wrap = clamp01(cfg.wrap);
        int samples = Math.max(1, cfg.shadowSamples);

        // 太阳方向：归一化"指向光源"的反向（dir 是光传播方向）
        float[] sunTo = null;
        float[] sunLin = { 0f, 0f, 0f };
        if (cfg.sunEnabled && cfg.sunIntensity > 1e-4f) {
            float dx = -cfg.sunDirX, dy = -cfg.sunDirY, dz = -cfg.sunDirZ;
            float l = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            float[] sl = linearRgb(cfg.sunRgb);
            if (l > 1e-9f && (sl[0] + sl[1] + sl[2]) > 1e-4f) {
                sunTo = new float[] { dx / l, dy / l, dz / l };
                sunLin = new float[] {
                    sl[0] * cfg.sunIntensity, sl[1] * cfg.sunIntensity, sl[2] * cfg.sunIntensity
                };
            }
        }

        for (int bx = 0; bx < grid.sizeX; bx++) {
            for (int by = 0; by < grid.sizeY; by++) {
                for (int bz = 0; bz < grid.sizeZ; bz++) {
                    int i = bx * grid.strideYZ() + by * grid.sizeZ + bz;
                    int mask = faceMask[i] & 0xFF;
                    if (mask == 0) continue;
                    float wx = grid.minX - grid.pad + bx;
                    float wy = grid.minY - grid.pad + by;
                    float wz = grid.minZ - grid.pad + bz;

                    float best = NO_SHADE;
                    int bestFace = 0;
                    for (int f = 0; f < 6; f++) {
                        if ((mask & (1 << f)) == 0) continue;
                        float[] n = FACE_NORMALS[f];
                        float cx = wx + 0.5f + n[0] * (0.5f + 1e-3f);
                        float cy = wy + 0.5f + n[1] * (0.5f + 1e-3f);
                        float cz = wz + 0.5f + n[2] * (0.5f + 1e-3f);

                        // 逐通道累积辐照度 —— 有色光按线性 RGB 加权
                        float e0 = 0f, e1 = 0f, e2 = 0f;
                        if (sunTo != null) {
                            float cos = applyWrap(n[0] * sunTo[0] + n[1] * sunTo[1] + n[2] * sunTo[2], wrap);
                            if (cos > 0f) {
                                float vis = cfg.castShadows
                                    ? tracePenumbra(grid, cx, cy, cz, sunTo, SUN_SHADOW_REACH,
                                        cfg.sunSoftness, samples)
                                    : 1f;
                                float k = cos * vis;
                                e0 += sunLin[0] * k; e1 += sunLin[1] * k; e2 += sunLin[2] * k;
                            }
                        }
                        float[] e = irradianceRgb(grid, cx, cy, cz, n, lights, cfg, wrap, samples, e0, e1, e2);

                        float ao = ambientOcclusion(grid, cx, cy, cz, n, AO_REACH);
                        float a = hemisphereAmbient(amb, horizon, aoStrength, ao, n);
                        // 彩色辐照度 → 亮度即明暗；不做色度重标定（那是恒等式）
                        float lum = 0.2126f * e[0] + 0.7152f * e[1] + 0.0722f * e[2];
                        float sh = a + (1f - a) * tonemap(lum);
                        if (sh > best) {
                            best = sh;
                            bestFace = f;
                        }
                    }
                    if (best > NO_SHADE) {
                        out[i] = best;
                        out[len + i] = bestFace;
                    }
                }
            }
        }
        return out;
    }

    /**
     * 点光源辐照度（**逐颜色通道累积**）。
     *
     * 早期版本把光的 RGB 压成标量 luma 再乘 —— 那会让「有色光与白光完全等价」。
     * 辐照度是物理量，颜色加权必须逐通道做。返回 `{e0,e1,e2}`。
     */
    private static float[] irradianceRgb(VoxelShaderGrid grid, float cx, float cy, float cz,
                                         float[] n, List<VoxelLight> lights,
                                         VoxelShaderEngine.Settings cfg, float wrap, int samples,
                                         float e0, float e1, float e2) {
        for (VoxelLight l : lights) {
            l.sanitize();
            if (l.alpha <= 0f || l.intensity <= 1e-4f) continue;
            float dx = (float) l.x - cx;
            float dy = (float) l.y - cy;
            float dz = (float) l.z - cz;
            float dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (dist > l.radius || dist <= 1e-6f) continue;
            float inv = 1f / dist;
            float lx = dx * inv, ly = dy * inv, lz = dz * inv;
            float cos = applyWrap(n[0] * lx + n[1] * ly + n[2] * lz, wrap);
            if (cos <= 0f) continue;

            float d = Math.max(dist, SOFT_CORE);
            float fall = l.intensity * l.alpha / (float) Math.pow(d, l.decay);
            float vis = 1f;
            if (cfg.castShadows) {
                vis = tracePenumbra(grid, cx, cy, cz, new float[] { lx, ly, lz }, dist,
                    cfg.shadowSoftness, samples);
                if (vis <= 0f) continue;
            }
            float k = cos * fall * vis;
            float[] lc = linearRgb(l.rgb);
            e0 += lc[0] * k; e1 += lc[1] * k; e2 += lc[2] * k;
        }
        return new float[] { e0, e1, e2 };
    }

    /** 太阳阴影步进上限（方向光无限远；网格外视为空气）。与 Rust 常量一致。 */
    public static final float SUN_SHADOW_REACH = 1.0e4f;
    /** AO 采样半径（格）。与 Rust 常量一致。 */
    public static final float AO_REACH = 1.6f;

    /** 半兰伯特包裹：`(cos + w) / (1 + w)`；w=0 时等价 `max(0, cos)`。 */
    public static float applyWrap(float cos, float w) {
        if (w <= 0f) return (Float.isFinite(cos) && cos > 0f) ? cos : 0f;
        float v = (cos + w) / (1f + w);
        return Float.isFinite(v) ? Math.max(0f, Math.min(1f, v)) : 0f;
    }

    /** 半球环境：朝上取天顶值，侧面取 `base*horizon`，朝下再压一档；并按 AO 衰减。 */
    public static float hemisphereAmbient(float base, float horizon, float aoStrength, float ao, float[] n) {
        float h = clamp01(horizon);
        float up = Math.max(-1f, Math.min(1f, n[1]));
        float hemi = up >= 0f ? h + (1f - h) * up : h * (1f + up) + h * h * (-up);
        float occ = 1f - clamp01(aoStrength) * (1f - clamp01(ao));
        return Math.max(0f, Math.min(1f, base * hemi * occ));
    }

    /**
     * 线性空间 RGB（0..1）。
     *
     * **为什么必须线性**：辐照度是物理量，颜色加权要在光强可相加的空间做；
     * sRGB 的传递函数非线性，直接按 sRGB 分量加权会把色相压歪。
     * 与 Rust `Light::linear_rgb` 逐式一致。
     */
    public static float[] linearRgb(int rgb) {
        return new float[] {
            srgbToLinear(((rgb >> 16) & 0xFF) / 255f),
            srgbToLinear(((rgb >> 8) & 0xFF) / 255f),
            srgbToLinear((rgb & 0xFF) / 255f),
        };
    }

    private static float srgbToLinear(float c) {
        return c <= 0.04045f ? c / 12.92f : (float) Math.pow((c + 0.055) / 1.055, 2.4);
    }

    /** Rec.709 亮度。 */
    public static float luma(int rgb) {
        float r = ((rgb >> 16) & 0xFF) / 255f;
        float g = ((rgb >> 8) & 0xFF) / 255f;
        float b = (rgb & 0xFF) / 255f;
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    private static float clamp01(float v) {
        if (!Float.isFinite(v)) return 0f;
        return v < 0f ? 0f : Math.min(v, 1f);
    }

    /** 13 个 AO 采样方向（6 主轴 + 斜向），与 Rust {@code AO_DIRS} 一致。 */
    private static final int[][] AO_DIRS = {
        {1,0,0},{-1,0,0},{0,1,0},{0,-1,0},{0,0,1},{0,0,-1},
        {1,1,0},{1,-1,0},{-1,1,0},{-1,-1,0},{1,0,1},{0,1,1},{1,1,1},
    };

    /** 环境遮蔽：面心外侧半球内的占据密度。1 = 完全开阔。与 Rust 同算法。 */
    public static float ambientOcclusion(VoxelShaderGrid grid, float cx, float cy, float cz,
                                        float[] n, float reach) {
        float occ = 0f, total = 0f;
        for (int[] d : AO_DIRS) {
            float dot = d[0] * n[0] + d[1] * n[1] + d[2] * n[2];
            if (dot <= 0.05f) continue;
            total += dot;
            int steps = 2;
            float acc = 0f;
            for (int k = 1; k <= steps; k++) {
                float t = reach * k / steps;
                int bx = (int) Math.floor(cx + d[0] * t);
                int by = (int) Math.floor(cy + d[1] * t);
                int bz = (int) Math.floor(cz + d[2] * t);
                int i = grid.indexGrid(bx, by, bz);
                float f = i < 0 ? 0f : VoxelShaderGrid.unsigned(grid.fill[i]) / 255f;
                acc += f * (1f - (k - 1f) / (steps + 1f));
            }
            occ += dot * Math.min(1f, acc / steps);
        }
        if (total <= 1e-6f) return 1f;
        return 1f - Math.max(0f, Math.min(1f, occ / total));
    }

    /**
     * 软阴影：圆盘内抖动的 N 条光线，返回可见比例。
     * 抖动基与 Rust {@code JITTER_BASIS} 一致（确定性，重复烘焙逐位可复现）。
     */
    public static float tracePenumbra(VoxelShaderGrid grid, float ox, float oy, float oz,
                                      float[] dir, float maxDistance, float soft, int samples) {
        if (samples <= 1 || soft <= 1e-4f) {
            return rayShadowJava(grid, ox, oy, oz, dir[0], dir[1], dir[2], maxDistance) ? 0f : 1f;
        }
        float[] t = new float[3], b = new float[3];
        tangentBasis(dir, t, b);
        int visible = 0;
        for (int k = 0; k < samples; k++) {
            float[] pat = JITTER_BASIS[k % 4];
            float ring = 1f + (k / 4);
            float jx = pat[0] * soft * ring;
            float jy = pat[1] * soft * ring;
            float jz = pat[2] * soft * ring;
            float r2 = jx * jx + jy * jy + jz * jz;
            float maxR2 = soft * soft * 4f;
            if (r2 > maxR2 && r2 > 1e-9f) {
                float k2 = (float) Math.sqrt(maxR2 / r2);
                jx *= k2; jy *= k2; jz *= k2;
            }
            float px = ox + t[0] * jx + b[0] * jy;
            float py = oy + t[1] * jx + b[1] * jy;
            float pz = oz + t[2] * jx + b[2] * jy;
            float ndx = dir[0] * maxDistance + ox - px;
            float ndy = dir[1] * maxDistance + oy - py;
            float ndz = dir[2] * maxDistance + oz - pz;
            float nl = (float) Math.sqrt(ndx * ndx + ndy * ndy + ndz * ndz);
            if (nl <= 1e-9f) { visible++; continue; }
            if (!rayShadowJava(grid, px, py, pz, ndx / nl, ndy / nl, ndz / nl, nl)) visible++;
        }
        return visible / (float) samples;
    }

    private static final float[][] JITTER_BASIS = {
        {0.7630f, 0.3914f, 0.5137f},
        {-0.4521f, 0.8175f, -0.3546f},
        {0.1863f, -0.5342f, 0.8248f},
        {-0.6219f, -0.2871f, 0.7296f},
    };

    private static void tangentBasis(float[] d, float[] t, float[] b) {
        float[] up = Math.abs(d[1]) < 0.9f ? new float[] { 0f, 1f, 0f } : new float[] { 1f, 0f, 0f };
        t[0] = d[1] * up[2] - d[2] * up[1];
        t[1] = d[2] * up[0] - d[0] * up[2];
        t[2] = d[0] * up[1] - d[1] * up[0];
        float len = (float) Math.sqrt(t[0] * t[0] + t[1] * t[1] + t[2] * t[2]);
        if (len > 1e-9f) { t[0] /= len; t[1] /= len; t[2] /= len; }
        else { t[0] = 1f; t[1] = 0f; t[2] = 0f; }
        b[0] = d[1] * t[2] - d[2] * t[1];
        b[1] = d[2] * t[0] - d[0] * t[2];
        b[2] = d[0] * t[1] - d[1] * t[0];
    }

    /** Reinhard 色调映射；上限 1−1e-6 保证 shade < 1（与 Rust 一致）。 */
    public static float tonemap(float e) {
        if (!Float.isFinite(e) || e <= 0f) return 0f;
        return Math.min(e / (1f + e), 1f - 1e-6f);
    }

    /** DDA 硬阴影（与 Rust {@code shadow::ray_shadow} 同算法同阈值）。 */
    public static boolean rayShadowJava(VoxelShaderGrid grid,
                                        float ox, float oy, float oz,
                                        float dx, float dy, float dz, float maxDistance) {
        if (maxDistance <= 0f) return false;
        float lenSq = dx * dx + dy * dy + dz * dz;
        if (!(lenSq > 1e-12f)) return false;

        float[] p = { ox, oy, oz };
        float[] dir = { dx, dy, dz };
        float t = 0f;
        if (!insideBounds(grid, p)) {
            float tc = clipToBounds(grid, p, dir);
            if (Float.isNaN(tc) || tc >= maxDistance) return false;
            t = tc;
            p[0] = ox + dx * t;
            p[1] = oy + dy * t;
            p[2] = oz + dz * t;
        }

        int bx = (int) Math.floor(p[0]);
        int by = (int) Math.floor(p[1]);
        int bz = (int) Math.floor(p[2]);
        int[] step = new int[3];
        float[] tMax = { Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY };
        float[] tDelta = { Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY };
        int[] b = { bx, by, bz };
        for (int a = 0; a < 3; a++) {
            if (dir[a] > 0f) {
                step[a] = 1;
                tMax[a] = ((b[a] + 1) - p[a]) / dir[a];
                tDelta[a] = 1f / dir[a];
            } else if (dir[a] < 0f) {
                step[a] = -1;
                tMax[a] = (b[a] - p[a]) / dir[a];
                tDelta[a] = -1f / dir[a];
            }
        }

        float transmittance = 1f;
        while (true) {
            if (bx < 0 || by < 0 || bz < 0 || bx >= grid.sizeX || by >= grid.sizeY || bz >= grid.sizeZ) {
                return false; // 走出网格：外部视为空气
            }
            int fill = VoxelShaderGrid.unsigned(grid.fill[bx * grid.strideYZ() + by * grid.sizeZ + bz]);
            if (fill == 255) return true;

            int axis = (tMax[0] <= tMax[1] && tMax[0] <= tMax[2]) ? 0 : (tMax[1] <= tMax[2] ? 1 : 2);
            float tExit = tMax[axis];
            float advance = Math.min(tExit, maxDistance);
            float segLen = Math.max(0f, advance - t);
            if (fill > 0 && segLen > 0f) {
                transmittance *= 1f - (fill / 255f) * segLen;
                if (transmittance <= 0.02f) return true;
            }
            if (advance >= maxDistance) return false;

            t = tExit;
            switch (axis) {
                case 0 -> { bx += step[0]; tMax[0] += tDelta[0]; }
                case 1 -> { by += step[1]; tMax[1] += tDelta[1]; }
                default -> { bz += step[2]; tMax[2] += tDelta[2]; }
            }
        }
    }

    private static boolean insideBounds(VoxelShaderGrid g, float[] p) {
        return p[0] >= g.minX && p[0] < g.minX + g.sizeX
            && p[1] >= g.minY && p[1] < g.minY + g.sizeY
            && p[2] >= g.minZ && p[2] < g.minZ + g.sizeZ;
    }

    private static float clipToBounds(VoxelShaderGrid g, float[] o, float[] d) {
        float[] mn = { g.minX, g.minY, g.minZ };
        float[] mx = { g.minX + g.sizeX, g.minY + g.sizeY, g.minZ + g.sizeZ };
        float tNear = 0f, tFar = Float.POSITIVE_INFINITY;
        for (int a = 0; a < 3; a++) {
            if (Math.abs(d[a]) < 1e-9f) {
                if (o[a] < mn[a] || o[a] > mx[a]) return Float.NaN;
                continue;
            }
            float inv = 1f / d[a];
            float t1 = (mn[a] - o[a]) * inv;
            float t2 = (mx[a] - o[a]) * inv;
            if (t1 > t2) { float s = t1; t1 = t2; t2 = s; }
            tNear = Math.max(tNear, t1);
            tFar = Math.min(tFar, t2);
            if (tNear > tFar) return Float.NaN;
        }
        return tNear;
    }

    private static int exposedMask(VoxelShaderGrid g, int bx, int by, int bz) {
        int m = 0;
        for (int f = 0; f < 6; f++) {
            float[] n = FACE_NORMALS[f];
            int nx = bx + (int) n[0];
            int ny = by + (int) n[1];
            int nz = bz + (int) n[2];
            int i = g.indexGrid(nx, ny, nz);
            boolean neighbourSolid = i >= 0 && g.solid[i] != 0;
            if (!neighbourSolid) m |= 1 << f;
        }
        return m;
    }

    /** 从列主序 4x4 视图投影矩阵提取 6 个平面（n[0..2] + d，内侧 ≥ 0）。 */
    public static float[] extractPlanes(float[] vp) {
        if (vp == null || vp.length != 16) return null;
        // 列主序：元素 (row, col) = vp[col*4 + row]
        float[] r0 = { vp[0], vp[4], vp[8], vp[12] };
        float[] r1 = { vp[1], vp[5], vp[9], vp[13] };
        float[] r2 = { vp[2], vp[6], vp[10], vp[14] };
        float[] r3 = { vp[3], vp[7], vp[11], vp[15] };
        float[] out = new float[6 * 4];
        putPlane(out, 0, add(r3, r0));   // 左
        putPlane(out, 1, sub(r3, r0));   // 右
        putPlane(out, 2, add(r3, r1));   // 下
        putPlane(out, 3, sub(r3, r1));   // 上
        putPlane(out, 4, add(r3, r2));   // 近
        putPlane(out, 5, sub(r3, r2));   // 远
        return out;
    }

    private static float[] add(float[] a, float[] b) {
        return new float[] { a[0] + b[0], a[1] + b[1], a[2] + b[2], a[3] + b[3] };
    }

    private static float[] sub(float[] a, float[] b) {
        return new float[] { a[0] - b[0], a[1] - b[1], a[2] - b[2], a[3] - b[3] };
    }

    private static void putPlane(float[] out, int i, float[] pl) {
        float len = (float) Math.sqrt(pl[0] * pl[0] + pl[1] * pl[1] + pl[2] * pl[2]);
        int o = i * 4;
        if (len > 1e-12f) {
            out[o] = pl[0] / len;
            out[o + 1] = pl[1] / len;
            out[o + 2] = pl[2] / len;
            out[o + 3] = pl[3] / len;
        } else {
            // 退化平面：不参与剔除
            out[o] = 0f; out[o + 1] = 0f; out[o + 2] = 0f;
            out[o + 3] = Float.MAX_VALUE;
        }
    }

    private static boolean pointInside(float[] planes, float x, float y, float z) {
        for (int i = 0; i < 6; i++) {
            int o = i * 4;
            if (planes[o] * x + planes[o + 1] * y + planes[o + 2] * z + planes[o + 3] < 0f) return false;
        }
        return true;
    }

    private static boolean aabbInside(float[] planes, float x, float y, float z) {
        for (int i = 0; i < 6; i++) {
            int o = i * 4;
            float nx = planes[o], ny = planes[o + 1], nz = planes[o + 2];
            float px = nx >= 0f ? x + 1f : x;
            float py = ny >= 0f ? y + 1f : y;
            float pz = nz >= 0f ? z + 1f : z;
            if (nx * px + ny * py + nz * pz + planes[o + 3] < 0f) return false;
        }
        return true;
    }
}
