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
 * Patina 曲度 FFM 绑定 —— 包装 {@code morescript_patina_*}。
 *
 * <h2>与 JNI 版的差异</h2>
 * <ul>
 *   <li>JNI 用 {@code new_float_array} 让 Rust 分配、JVM 回收；本层写进调用方
 *       {@link Arena} 的缓冲（长度先由 {@code ..._out_len} 问出，恒为
 *       {@code coords.length / 3}），跨语言生命周期歧义随之消失。</li>
 *   <li>JNI 只有「{@code null}」一种失败（DLL 缺失 / panic / 数组异常不分）；
 *       本层把失败原因收敛成 {@link FfmStatus} 错误码，判定后仍返回 {@code null}。</li>
 *   <li>JNI 在 {@code coords.length % 3 != 0}、{@code solid} 短于体积时靠
 *       Rust 侧索引越界 panic 兜底；本层在 Rust 侧显式判 {@code ERR_INVALID}，
 *       对外表现同为「返回 {@code null} 回退 Java」。</li>
 * </ul>
 *
 * <h2>失败语义（对齐 JNI 版）</h2>
 * 绑定不可用、输出长度非正、原生返回负数 → 返回 {@code null}
 * （调用方 {@code CurvatureEngine} 据此回退 Java 实现）；
 * ABI 层面的编程错误（句柄调用异常）抛 {@link FfmException}，
 * 调用方同样以 {@code catch (Throwable)} 兜住并回退。
 *
 * <h2>权重数组</h2>
 * {@code wLayer / wFlat / wCorner} 是 Java 标定后传入的基准值，
 * <b>语义不可在此重算</b>，本层只做搬运。
 */
public final class PatinaBinding {

    private static final String LIB = "ffm_bridge";

    private static final MethodHandle H_OUT_LEN;
    private static final MethodHandle H_CURVATURES;

    private static final boolean AVAILABLE;

    static {
        H_OUT_LEN = bindOrNull("morescript_patina_curvatures_out_len",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_LONG));                       // coords_len

        H_CURVATURES = bindOrNull("morescript_patina_curvatures", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,        // solid, solid_len
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,  // size xyz
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,        // coords, coords_len
            ValueLayout.JAVA_INT,                              // radius
            ValueLayout.JAVA_INT,                              // pad
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,  // min xyz
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,        // w_layer
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,        // w_flat
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,        // w_corner
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));      // out, out_cap

        AVAILABLE = H_CURVATURES != null;
    }

    private PatinaBinding() {}

    private static MethodHandle bindOrNull(String symbol, FunctionDescriptor fd) {
        return NativeLibraryLoader.tryBind(LIB, symbol, fd).orElse(null);
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    /**
     * 批量曲度计算。
     *
     * @param solid  平铺字节网格（索引 {@code x*sizeY*sizeZ + y*sizeZ + z}，含 pad），
     *               长度须 ≥ {@code sizeX*sizeY*sizeZ}
     * @param coords {@code 3*k} 交错的世界坐标 {@code (x,y,z)}
     * @param radius 采样半径（1..8）
     * @param pad    网格填充，网格坐标 {@code bx = x - minX + pad}
     * @param wLayer 曼哈顿层权重、{@code wFlat} 各半径平面基准、{@code wCorner} 凸角基准
     * @return 长度 {@code coords.length / 3} 的曲度数组；失败返回 {@code null}
     */
    public static float[] curvatures(byte[] solid,
                                     int sizeX, int sizeY, int sizeZ,
                                     int[] coords,
                                     int radius,
                                     int pad,
                                     int minX, int minY, int minZ,
                                     float[] wLayer, float[] wFlat, float[] wCorner) {
        if (H_CURVATURES == null || H_OUT_LEN == null) return null;
        if (solid == null || coords == null || coords.length == 0) return null;
        if (wLayer == null || wFlat == null || wCorner == null) return null;

        try (Arena arena = Arena.ofConfined()) {
            // 1) 问输出个数（= coords_len / 3）
            long cap = (long) H_OUT_LEN.invokeExact((long) coords.length);
            if (cap < 0) return null;

            // 2) 输入借用调用方内存（一次必要复制），输出预分配
            MemorySegment sSolid = arena.allocateFrom(ValueLayout.JAVA_BYTE, solid);
            MemorySegment sCoords = arena.allocateFrom(ValueLayout.JAVA_INT, coords);
            MemorySegment sWL = arena.allocateFrom(ValueLayout.JAVA_FLOAT, wLayer);
            MemorySegment sWF = arena.allocateFrom(ValueLayout.JAVA_FLOAT, wFlat);
            MemorySegment sWC = arena.allocateFrom(ValueLayout.JAVA_FLOAT, wCorner);
            MemorySegment sOut = arena.allocate(ValueLayout.JAVA_FLOAT, Math.max(1, cap));

            // 3) 调用
            long n = (long) H_CURVATURES.invokeExact(
                sSolid, (long) solid.length,
                sizeX, sizeY, sizeZ,
                sCoords, (long) coords.length,
                radius, pad,
                minX, minY, minZ,
                sWL, (long) wLayer.length,
                sWF, (long) wFlat.length,
                sWC, (long) wCorner.length,
                sOut, cap);

            if (!FfmStatus.isOk(n)) return null;
            return FfmStatus.readFloats(sOut, n);

        } catch (Throwable t) {
            throw new FfmException("patina.curvatures", "调用失败", t);
        }
    }
}
