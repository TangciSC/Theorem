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
 * Aetherflow（羊毛收缩网络）FFM 绑定 —— 包装 {@code morescript_aetherflow_*}。
 *
 * <h2>输出布局</h2>
 * 扁平 {@code double[]}：{@code m × n} 条线、每条 {@code (out_seg+1)} 个点、
 * 每点 {@code (x,y,z)} 三个 f64，整体连续（与 JNI 的 {@code .flatten()} 逐位一致）。
 * 其中 {@code m = topPts.length/3}、{@code n = bottomPts.length/3}、
 * {@code out_seg = max(segments, 2)}，元素总数为
 * {@code m*n*(out_seg+1)*3}，由 {@code morescript_aetherflow_simulate_out_len} 给出。
 *
 * <h2>与 JNI 版的差异</h2>
 * <ul>
 *   <li>JNI 自己分配返回数组；本层按 {@code ..._out_len} 预分配调用方 {@link Arena}
 *       的缓冲，所有权全在 Java 侧。</li>
 *   <li>输出长度是**数据无关**的（与 JNI 相同），故可以一次问准、无需重试；
 *       {@code _out_len} 用饱和乘，不会因超大参数回绕成负数。</li>
 *   <li>JNI 对「长度不是 3 的倍数」向下取整、静默丢弃尾部残元素；
 *       本层由 Rust 侧显式判 {@code ERR_INVALID} → 返回 {@code null} 回退 Java。</li>
 * </ul>
 *
 * <h2>失败语义（对齐 JNI 版）</h2>
 * 绑定不可用、原生返回负数 → 返回 {@code null}
 * （调用方 {@code WoolNetwork.compute} 据此回退 Java 参考实现）。
 * <b>长度 0 的输入返回空数组</b>而非 {@code null}（JNI 亦如此）——
 * 「确实没有输入」与「原生不可用」是两种情形，不该合并成同一种失败；
 * 而 {@code topPts}/{@code bottomPts} 为 {@code null} 属于调用方错误
 * （这两个数组是必需项），直接返回 {@code null} 走回退。
 */
public final class AetherflowBinding {

    private static final String LIB = "ffm_bridge";

    private static final MethodHandle H_OUT_LEN;
    private static final MethodHandle H_SIMULATE;

    private static final boolean AVAILABLE;

    static {
        H_OUT_LEN = bindOrNull("morescript_aetherflow_simulate_out_len",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_LONG,    // top_len
                ValueLayout.JAVA_LONG,    // bottom_len
                ValueLayout.JAVA_INT));   // segments

        H_SIMULATE = bindOrNull("morescript_aetherflow_simulate", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // top_pts, top_len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // bottom_pts, bottom_len
            ValueLayout.JAVA_INT,                          // segments
            ValueLayout.JAVA_INT,                          // max_frames
            ValueLayout.JAVA_DOUBLE,                       // spring
            ValueLayout.JAVA_DOUBLE,                       // bend
            ValueLayout.JAVA_DOUBLE,                       // attraction
            ValueLayout.JAVA_DOUBLE,                       // attraction_radius
            ValueLayout.JAVA_DOUBLE,                       // repulsion
            ValueLayout.JAVA_DOUBLE,                       // repulsion_radius
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // repel_pts, repel_len
            ValueLayout.JAVA_DOUBLE,                       // repel_strength
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));  // out, out_cap

        AVAILABLE = H_SIMULATE != null;
    }

    private AetherflowBinding() {}

    private static MethodHandle bindOrNull(String symbol, FunctionDescriptor fd) {
        return NativeLibraryLoader.tryBind(LIB, symbol, fd).orElse(null);
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    /**
     * 计算羊毛收缩网络（Rust + rayon 帧内并行，与 {@code WoolNetwork.computeJava} 逐位一致）。
     *
     * @param topPts          上端组点 {@code 3*m} 交错
     * @param bottomPts       下端组点 {@code 3*n} 交错
     * @param segments        每条线细分段数（库内钳为 ≥2）
     * @param maxFrames       最大模拟帧数（负数钳为 0 = 只做直线插值）
     * @param repelPts        排斥点 {@code 4*k} 交错 {@code (x,y,z,r)}，可为 {@code null}
     * @param repelStrength   排斥强度
     * @return 平铺 {@code double[]}；失败返回 {@code null}
     */
    public static double[] simulate(double[] topPts, double[] bottomPts,
                                    int segments, int maxFrames,
                                    double spring, double bend,
                                    double attraction, double attractionRadius,
                                    double repulsion, double repulsionRadius,
                                    double[] repelPts, double repelStrength) {
        if (H_SIMULATE == null || H_OUT_LEN == null) return null;
        if (topPts == null || bottomPts == null) return null;

        try (Arena arena = Arena.ofConfined()) {
            // 1) 问输出个数：m*n*(max(segments,2)+1)*3（数据无关，一次问准）
            long cap = (long) H_OUT_LEN.invokeExact(
                (long) topPts.length, (long) bottomPts.length, segments);
            if (cap < 0) return null;

            // 2) 输入上传：长度 0 时传 NULL（Rust 侧空指针约定允许，见类注释）
            MemorySegment sTop = upload(arena, topPts);
            MemorySegment sBottom = upload(arena, bottomPts);
            MemorySegment sRepel = upload(arena, repelPts);
            // cap 为 0 时仍要交出非空指针（Rust 侧 out.is_null() → ERR_NULL），
            // 故多分配 1 个元素，但容量照实报 cap
            MemorySegment sOut = arena.allocate(ValueLayout.JAVA_DOUBLE, Math.max(1, cap));

            // 3) 调用
            long n = (long) H_SIMULATE.invokeExact(
                sTop, (long) topPts.length,
                sBottom, (long) bottomPts.length,
                segments, maxFrames,
                spring, bend,
                attraction, attractionRadius,
                repulsion, repulsionRadius,
                sRepel, (long) (repelPts == null ? 0 : repelPts.length),
                repelStrength,
                sOut, cap);

            if (!FfmStatus.isOk(n)) return null;
            return FfmStatus.readDoubles(sOut, n);

        } catch (Throwable t) {
            throw new FfmException("aetherflow.simulate", "调用失败", t);
        }
    }

    /**
     * 上传输入数组；{@code null} 或长度 0 时给出空指针。
     *
     * <p>Rust 侧的空指针判据是「<b>长度 &gt; 0 却给空指针</b>才算 {@code ERR_NULL}」，
     * 长度 0 允许空指针。所以空指针在这里是「真的没有输入」的合法表达，
     * 不必为一个空数组造出非空地址。
     */
    private static MemorySegment upload(Arena arena, double[] v) {
        return v == null || v.length == 0
            ? MemorySegment.NULL
            : arena.allocateFrom(ValueLayout.JAVA_DOUBLE, v);
    }
}
