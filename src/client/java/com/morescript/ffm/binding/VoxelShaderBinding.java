package com.morescript.ffm.binding;

import com.morescript.ffm.FfmException;
import com.morescript.ffm.FfmStatus;
import com.morescript.ffm.NativeLibraryLoader;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/**
 * VoxelShader（逐面可见性 + 光照 + 阴影射线）FFM 绑定 ——
 * 包装 {@code morescript_voxelshader_*}。
 *
 * <h2>与 JNI 版的差异</h2>
 * <ul>
 *   <li>输出改由调用方预分配：可见性缓冲大小 = 体积
 *       （{@code ..._face_visibility_out_len}），光照缓冲 = 2×体积
 *       （{@code ..._shade_faces_out_len}）；JNI 版由 Rust 分配后交给 JVM。</li>
 *   <li>长度校验在 Rust 侧显式给出 {@code ERR_INVALID}（JNI 靠 panic 兜底），
 *       对外表现相同：返回 {@code null} 让调用方回退 Java。</li>
 *   <li>{@code rayShadow} 保持布尔折叠语义 —— JNI 把所有失败折成 {@code false}，
 *       本层 {@code 0} 与错误码同样都算 {@code false}。</li>
 * </ul>
 *
 * <h2>⚠️ {@code viewProjection} 目前不参与结果</h2>
 * 库在 {@code camera == None} 时直接返回暴露面掩码，而 JNI 两条分支传的
 * {@code camera} 都是 {@code None}；本层照抄这一行为以保持两侧逐位一致。
 * 也就是说当前 {@code viewProjection} 只是"照原样传参"，
 * <b>不要试图在此"修复"</b> —— 真正启用视锥剔除须同时改 JNI、Rust 与调用方，
 * 属于行为变更。
 *
 * <h2>失败语义（对齐 JNI 版）</h2>
 * {@code faceVisibility} / {@code shadeFaces} 失败返回 {@code null}；
 * {@code rayShadow} 失败返回 {@code false}（数值接口返回 0 的同义表达）。
 * 调用方 {@code LightField} 两者都接（{@code catch (Throwable)} + null 判定）→ 回退 Java。
 */
public final class VoxelShaderBinding {

    private static final String LIB = "ffm_bridge";

    private static final MethodHandle H_VISIBILITY_OUT_LEN;
    private static final MethodHandle H_VISIBILITY;
    private static final MethodHandle H_SHADE_OUT_LEN;
    private static final MethodHandle H_SHADE;
    private static final MethodHandle H_RAY_SHADOW;

    private static final boolean AVAILABLE;

    static {
        H_VISIBILITY_OUT_LEN = bindOrNull("morescript_voxelshader_face_visibility_out_len",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

        H_VISIBILITY = bindOrNull("morescript_voxelshader_face_visibility", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // solid, solid_len
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,  // size xyz
            ValueLayout.JAVA_INT,                          // pad
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,  // min xyz
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // view_projection(16), len
            ValueLayout.JAVA_INT,                          // exposed_only
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));  // out(i8), out_cap

        H_SHADE_OUT_LEN = bindOrNull("morescript_voxelshader_shade_faces_out_len",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

        H_SHADE = bindOrNull("morescript_voxelshader_shade_faces", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // solid, solid_len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // fill, fill_len
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,  // size xyz
            ValueLayout.JAVA_INT,                          // pad
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,  // min xyz
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // face_mask, len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // light_pos(3n), len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // light_rgb(n), len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // light_scalar(4n), len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // settings(7), len
            ValueLayout.JAVA_INT,                          // shadow_samples
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // sun_dir(3), len
            ValueLayout.JAVA_INT,                          // sun_rgb
            ValueLayout.JAVA_INT,                          // sun_enabled
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));  // out(f32), out_cap

        H_RAY_SHADOW = bindOrNull("morescript_voxelshader_ray_shadow", FunctionDescriptor.of(
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // solid, solid_len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // fill, fill_len
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,  // size xyz
            ValueLayout.JAVA_INT,                          // pad
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,  // min xyz
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // origin(3), len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // dir(3), len
            ValueLayout.JAVA_FLOAT));                      // max_distance

        AVAILABLE = H_VISIBILITY != null;
    }

    private VoxelShaderBinding() {}

    private static MethodHandle bindOrNull(String symbol, FunctionDescriptor fd) {
        return NativeLibraryLoader.tryBind(LIB, symbol, fd).orElse(null);
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    // ==================================================================
    // 逐面可见性
    // ==================================================================

    /**
     * 逐面可见性掩码（视角优先：暴露 ∧ 面向相机 ∧ 视锥内）。
     *
     * @param solid           占据场（0/1），长度须**恰好**等于 {@code sizeX*sizeY*sizeZ}
     * @param viewProjection  列主序 4x4 视图投影矩阵（JOML {@code get(float[])} 输出，16 个 f32）
     * @param exposedOnly     为 true 时忽略视锥，只算暴露面（对照/调试用）
     * @return 每格 1 字节，位 0..5 = {@code +X,−X,+Y,−Y,+Z,−Z}；失败返回 {@code null}
     */
    public static byte[] faceVisibility(byte[] solid,
                                        int sizeX, int sizeY, int sizeZ,
                                        int pad, int minX, int minY, int minZ,
                                        float[] viewProjection,
                                        boolean exposedOnly) {
        if (H_VISIBILITY == null || H_VISIBILITY_OUT_LEN == null) return null;
        if (solid == null || viewProjection == null || viewProjection.length != 16) return null;

        try (Arena arena = Arena.ofConfined()) {
            long cap = (long) H_VISIBILITY_OUT_LEN.invokeExact(sizeX, sizeY, sizeZ);
            if (cap < 0) return null;

            MemorySegment sSolid = arena.allocateFrom(ValueLayout.JAVA_BYTE, solid);
            MemorySegment sVp = arena.allocateFrom(ValueLayout.JAVA_FLOAT, viewProjection);
            MemorySegment sOut = arena.allocate(ValueLayout.JAVA_BYTE, Math.max(1, cap));

            long n = (long) H_VISIBILITY.invokeExact(
                sSolid, (long) solid.length,
                sizeX, sizeY, sizeZ,
                pad, minX, minY, minZ,
                sVp, (long) viewProjection.length,
                exposedOnly ? 1 : 0,
                sOut, cap);

            if (!FfmStatus.isOk(n)) return null;
            return FfmStatus.readBytes(sOut, n);

        } catch (Throwable t) {
            throw new FfmException("voxelshader.faceVisibility", "调用失败", t);
        }
    }

    // ==================================================================
    // 逐面光照
    // ==================================================================

    /**
     * 逐面光照求值。
     *
     * @param fill         遮挡率（0 = 不遮挡，127 ≈ 半格，**只有 255 才全遮挡**）
     * @param faceMask     {@link #faceVisibility} 的输出，长度须等于体积
     * @param lightPos     长度 {@code 3n} 的 {@code (x,y,z)}
     * @param lightRgb     长度 {@code n} 的 {@code 0xRRGGBB}
     * @param lightScalar  长度 {@code 4n} 的 {@code (intensity, decay, radius, alpha)}
     * @param settings     长度 7 的
     *                     {@code (ambient, ambientHorizon, aoStrength, shadowSoftness, wrap, sunIntensity, sunSoftness)}
     * @param shadowSamples 软阴影采样数（1 = 硬阴影；负数钳为 1）
     * @param sunDir       长度 3 的光传播方向（从天空指向地面）
     * @return 长度 {@code 2*体积}：前一半 shade（未着色 = {@code −1.0}），
     *         后一半选定面索引；失败返回 {@code null}
     */
    public static float[] shadeFaces(byte[] solid,
                                     byte[] fill,
                                     int sizeX, int sizeY, int sizeZ,
                                     int pad, int minX, int minY, int minZ,
                                     byte[] faceMask,
                                     float[] lightPos,
                                     int[] lightRgb,
                                     float[] lightScalar,
                                     float[] settings,
                                     int shadowSamples,
                                     float[] sunDir,
                                     int sunRgb,
                                     boolean sunEnabled) {
        if (H_SHADE == null || H_SHADE_OUT_LEN == null) return null;
        if (solid == null || fill == null || faceMask == null) return null;
        if (lightPos == null || lightRgb == null || lightScalar == null) return null;
        if (settings == null || sunDir == null) return null;

        try (Arena arena = Arena.ofConfined()) {
            long cap = (long) H_SHADE_OUT_LEN.invokeExact(sizeX, sizeY, sizeZ);
            if (cap < 0) return null;

            MemorySegment sSolid = arena.allocateFrom(ValueLayout.JAVA_BYTE, solid);
            MemorySegment sFill = upload(arena, fill);
            MemorySegment sMask = upload(arena, faceMask);
            // 光源数组可为空（没有点光源）：长度 0 时传空指针是允许的
            MemorySegment sPos = upload(arena, lightPos);
            MemorySegment sRgb = upload(arena, lightRgb);
            MemorySegment sScalar = upload(arena, lightScalar);
            MemorySegment sSettings = upload(arena, settings);
            MemorySegment sSunDir = upload(arena, sunDir);
            MemorySegment sOut = arena.allocate(ValueLayout.JAVA_FLOAT, Math.max(1, cap));

            long n = (long) H_SHADE.invokeExact(
                sSolid, (long) solid.length,
                sFill, (long) fill.length,
                sizeX, sizeY, sizeZ,
                pad, minX, minY, minZ,
                sMask, (long) faceMask.length,
                sPos, (long) lightPos.length,
                sRgb, (long) lightRgb.length,
                sScalar, (long) lightScalar.length,
                sSettings, (long) settings.length,
                shadowSamples,
                sSunDir, (long) sunDir.length,
                sunRgb, sunEnabled ? 1 : 0,
                sOut, cap);

            if (!FfmStatus.isOk(n)) return null;
            return FfmStatus.readFloats(sOut, n);

        } catch (Throwable t) {
            throw new FfmException("voxelshader.shadeFaces", "调用失败", t);
        }
    }

    // ==================================================================
    // 单条硬阴影射线
    // ==================================================================

    /**
     * 单条硬阴影射线（调试 / A-B 核对用）。
     *
     * <p>失败与「未遮挡」都返回 {@code false} —— 这是**刻意保留**的折叠语义：
     * 该入口是布尔语义的调试通路（JNI 同样把所有失败折成 {@code false}），
     * 调用方已有依赖 {@code false} 的回退逻辑。
     *
     * @param origin      射线起点，长度 3
     * @param dir         射线方向，长度 3
     * @param maxDistance 最远距离
     * @return true = 被遮挡
     */
    public static boolean rayShadow(byte[] solid,
                                    byte[] fill,
                                    int sizeX, int sizeY, int sizeZ,
                                    int pad, int minX, int minY, int minZ,
                                    float[] origin,
                                    float[] dir,
                                    float maxDistance) {
        if (H_RAY_SHADOW == null) return false;
        if (solid == null || fill == null || origin == null || dir == null) return false;
        if (origin.length != 3 || dir.length != 3) return false;

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sSolid = arena.allocateFrom(ValueLayout.JAVA_BYTE, solid);
            MemorySegment sFill = arena.allocateFrom(ValueLayout.JAVA_BYTE, fill);
            MemorySegment sOrigin = arena.allocateFrom(ValueLayout.JAVA_FLOAT, origin);
            MemorySegment sDir = arena.allocateFrom(ValueLayout.JAVA_FLOAT, dir);

            int hit = (int) H_RAY_SHADOW.invokeExact(
                sSolid, (long) solid.length,
                sFill, (long) fill.length,
                sizeX, sizeY, sizeZ,
                pad, minX, minY, minZ,
                sOrigin, (long) origin.length,
                sDir, (long) dir.length,
                maxDistance);

            // 布尔语义函数只返回 1（真）或错误码（负数）—— 判定必须用 == 1，
            // 写成 != 0 会把负错误码当成「被遮挡」
            return hit == 1;

        } catch (Throwable t) {
            throw new FfmException("voxelshader.rayShadow", "调用失败", t);
        }
    }

    // ==================================================================
    // 工具
    // ==================================================================

    /**
     * 上传输入数组；{@code null} 或长度 0 时给出空指针。
     *
     * <p>Rust 侧判据是「长度 &gt; 0 却给空指针才算 {@code ERR_NULL}」，
     * 长度 0 允许空指针 —— 这正是「没有点光源」这类空数组的表达方式。
     */
    private static MemorySegment upload(Arena arena, byte[] v) {
        return v == null || v.length == 0
            ? MemorySegment.NULL
            : arena.allocateFrom(ValueLayout.JAVA_BYTE, v);
    }

    private static MemorySegment upload(Arena arena, float[] v) {
        return v == null || v.length == 0
            ? MemorySegment.NULL
            : arena.allocateFrom(ValueLayout.JAVA_FLOAT, v);
    }

    private static MemorySegment upload(Arena arena, int[] v) {
        return v == null || v.length == 0
            ? MemorySegment.NULL
            : arena.allocateFrom(ValueLayout.JAVA_INT, v);
    }
}
