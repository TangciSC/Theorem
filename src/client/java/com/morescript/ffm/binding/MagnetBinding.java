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
 * Magnet（磁场线）FFM 绑定 —— 包装 {@code morescript_magnet_*}。
 *
 * <h2>输出布局</h2>
 * 扁平 {@code double[]}：{@code [lineCount, len0 .. lenN-1, pts...]}，
 * 其中 {@code len_i} 是第 i 条线的**点数**（非分量数），{@code pts} 为各线
 * {@code 3*n} 交错 {@code (x,y,z)}（与 JNI 逐位一致）。
 *
 * <h2>⚠️ 为什么要两步走</h2>
 * 每条场线的点数取决于**提前终止**（出界 / 被捕获 / 进入排斥球）——是数据相关的，
 * 无法事后补齐：头部（{@code lineCount + 各线长度}）与体部长度互相牵制，
 * 缓冲不足只能整体失败。因此调用流程固定为
 * 「先问上界 {@code ..._max_out} → 按上界分配 → 调用」。
 * 上界 = {@code 1 + seeds + seeds × max(maxSteps,1) × 3}，
 * {@code seeds = 正强度磁极数 × max(density,1)}（只有 N 极发射）。
 *
 * <h2>与 JNI 版的差异</h2>
 * <ul>
 *   <li>JNI 由 Rust 分配返回数组、JVM 回收；本层按上界预分配调用方 {@link Arena}
 *       的缓冲，且因为上界已是「够用」值，正常路径不会有 {@code ERR_CAPACITY}。</li>
 *   <li>JNI 对空指针参数按「空数组」处理（{@code poles} 为空时输出 {@code [0.0]}）；
 *       本层 {@code poles} / {@code domain} 视为必需数组，{@code null} 即失败
 *       —— 空指针几乎总是编程错误，而非有意义的空输入。</li>
 *   <li>{@code repelPts} 仍可缺省（{@code null} 或空数组 → 传空指针 + 长度 0）。</li>
 * </ul>
 *
 * <h2>失败语义（对齐 JNI 版）</h2>
 * 绑定不可用、必需参数为 {@code null}、{@code domain} 不足 6 个元素、
 * 上界查询或原生调用返回负数 → 返回 {@code null}
 * （调用方 {@code MagnetNetwork.fieldLines} 据此回退 Java 参考实现）。
 */
public final class MagnetBinding {

    private static final String LIB = "ffm_bridge";

    private static final MethodHandle H_MAX_OUT;
    private static final MethodHandle H_FIELD_LINES;

    private static final boolean AVAILABLE;

    static {
        H_MAX_OUT = bindOrNull("morescript_magnet_field_lines_max_out",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,   // poles, poles_len
                ValueLayout.JAVA_INT,                         // density
                ValueLayout.JAVA_INT));                       // max_steps

        H_FIELD_LINES = bindOrNull("morescript_magnet_field_lines", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,        // poles, poles_len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,        // repel_pts, repel_len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,        // domain, domain_len
            ValueLayout.JAVA_INT,                              // decay
            ValueLayout.JAVA_INT,                              // density
            ValueLayout.JAVA_DOUBLE,                           // step
            ValueLayout.JAVA_INT,                              // max_steps
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));      // out, out_cap

        AVAILABLE = H_FIELD_LINES != null;
    }

    private MagnetBinding() {}

    private static MethodHandle bindOrNull(String symbol, FunctionDescriptor fd) {
        return NativeLibraryLoader.tryBind(LIB, symbol, fd).orElse(null);
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    /**
     * 计算磁场线（Rust + rayon 按种子点并行，与 {@code MagnetNetwork.fieldLinesJava} 逐位一致）。
     *
     * @param poles     磁极 {@code 4*k} 交错 {@code (x,y,z,strength)}，正 = N 极（发射）
     * @param repelPts  排斥区 {@code 4*k} 交错 {@code (x,y,z,r)}，可为 {@code null}
     * @param domain    域 6 元组 {@code minX,minY,minZ,maxX,maxY,maxZ}
     * @param decay     衰减指数 D（负数钳为 1）
     * @param density   每极场线条数（负数钳为 1）
     * @param step      积分步长（格）
     * @param maxSteps  步数上限（负数钳为 1）
     * @return 平铺 {@code double[]}（头部格式见类注释）；失败返回 {@code null}
     */
    public static double[] fieldLines(double[] poles, double[] repelPts,
                                      double[] domain, int decay, int density,
                                      double step, int maxSteps) {
        if (H_FIELD_LINES == null || H_MAX_OUT == null) return null;
        if (poles == null || domain == null || domain.length < 6) return null;

        try (Arena arena = Arena.ofConfined()) {
            // 1) 先用上界函数问容量（数据相关，必须给足，否则只能整体失败）
            MemorySegment sPoles = upload(arena, poles);
            long cap = (long) H_MAX_OUT.invokeExact(
                sPoles, (long) poles.length, density, maxSteps);
            if (cap < 0) return null;

            // 2) 输入 + 输出缓冲；cap 为 0 时多分配 1 个元素只为拿到非空指针
            MemorySegment sRepel = upload(arena, repelPts);
            MemorySegment sDomain = arena.allocateFrom(ValueLayout.JAVA_DOUBLE, domain);
            MemorySegment sOut = arena.allocate(ValueLayout.JAVA_DOUBLE, Math.max(1, cap));

            // 3) 调用
            long n = (long) H_FIELD_LINES.invokeExact(
                sPoles, (long) poles.length,
                sRepel, (long) (repelPts == null ? 0 : repelPts.length),
                sDomain, (long) domain.length,
                decay, density, step, maxSteps,
                sOut, cap);

            if (!FfmStatus.isOk(n)) return null;
            return FfmStatus.readDoubles(sOut, n);

        } catch (Throwable t) {
            throw new FfmException("magnet.fieldLines", "调用失败", t);
        }
    }

    /**
     * 上传输入数组；{@code null} 或长度 0 时给出空指针。
     *
     * <p>Rust 侧判据是「长度 &gt; 0 却给空指针才算 {@code ERR_NULL}」，
     * 长度 0 允许空指针 —— 这正是 {@code repelPts} 可缺省的表达方式。
     */
    private static MemorySegment upload(Arena arena, double[] v) {
        return v == null || v.length == 0
            ? MemorySegment.NULL
            : arena.allocateFrom(ValueLayout.JAVA_DOUBLE, v);
    }
}
