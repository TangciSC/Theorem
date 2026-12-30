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
 * 颜色匹配（玻璃叠层配色）FFM 绑定 —— 包装 {@code morescript_color_*}。
 *
 * <h2>⚠️ 状态归属：必须四条调用同走一条路径</h2>
 * Rust 侧维护一个**进程级的全局配色索引**（{@code RwLock<Option<ColorIndex>>}），
 * 与 JNI 版同构，但**两个 DLL 各有各的副本** ——
 * 用 FFM 的 {@code build} 建好索引后，JNI 的 {@code saveIndex} 是看不到它的。
 * 因此本类**完全基于 FFM 实现**，不做「FFM 失败回退 JNI」的降级：
 * 混用会得到「索引不存在」的静默错误结果，比直接失败更危险。
 *
 * <h2>失败语义（对齐 JNI 版）</h2>
 * <ul>
 *   <li>{@code buildSuffixTable}：JNI 是 {@code void} 且失败静默 → 本类同样不抛</li>
 *   <li>{@code matchMany}：未建索引时 JNI 静默不写 → 本类同样不写</li>
 *   <li>{@code saveIndex}：JNI 返回空数组 → 本类返回 {@code null}</li>
 *   <li>{@code loadIndex}：返回 {@code boolean}</li>
 * </ul>
 */
public final class ColorBinding {

    private static final String LIB = "ffm_bridge";

    private static final MethodHandle H_BUILD;
    private static final MethodHandle H_MATCH;
    private static final MethodHandle H_SAVE_LEN;
    private static final MethodHandle H_SAVE;
    private static final MethodHandle H_LOAD;

    private static final boolean AVAILABLE;

    static {
        H_BUILD = bindOrNull("morescript_color_build_suffix_table", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));

        H_MATCH = bindOrNull("morescript_color_match_many", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,                          // _layers（未使用，保留兼容）
            ValueLayout.JAVA_INT,                          // n
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // targets, len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // baseRgb, len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,    // outCombo, cap
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));  // outDist, cap

        H_SAVE_LEN = bindOrNull("morescript_color_save_index_len",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT));

        H_SAVE = bindOrNull("morescript_color_save_index", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));

        H_LOAD = bindOrNull("morescript_color_load_index", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));

        AVAILABLE = H_BUILD != null && H_SAVE != null && H_LOAD != null;
    }

    private ColorBinding() {}

    private static MethodHandle bindOrNull(String symbol, FunctionDescriptor fd) {
        return NativeLibraryLoader.tryBind(LIB, symbol, fd).orElse(null);
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    // ==================================================================
    // 建表
    // ==================================================================

    /**
     * 构建后缀表索引。
     *
     * @param layers   总层数（Rust 侧取 {@code layers - 1} 作为玻璃层数）
     * @param glassRgb 玻璃 RGB 扁平数组（每组 3 个 float）
     * @return 是否成功（JNI 版无返回值，这里返回状态仅供调用方记日志）
     */
    public static boolean buildSuffixTable(int layers, float[] glassRgb) {
        if (H_BUILD == null || glassRgb == null) return false;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment s = arena.allocateFrom(ValueLayout.JAVA_FLOAT, glassRgb);
            long st = (long) H_BUILD.invokeExact(layers, s, (long) glassRgb.length);
            return FfmStatus.isOk(st);
        } catch (Throwable t) {
            throw new FfmException("color.buildSuffixTable", "调用失败", t);
        }
    }

    // ==================================================================
    // 批量匹配
    // ==================================================================

    /**
     * 批量匹配：结果原地写进 {@code outCombo} 与 {@code outDist}。
     *
     * <p>与 JNI 版一致：未建索引 / 参数非法时**不写**输出数组（保持原值）。
     *
     * @param n        目标数量
     * @param targets  目标 RGB（3n 个）
     * @param baseRgb  底色 RGB（3n 个）
     * @param outCombo 输出组合索引（n 个）
     * @param outDist  输出距离（n 个）
     * @return 是否成功
     */
    public static boolean matchMany(int layers, int n,
                                    float[] targets, float[] baseRgb,
                                    int[] outCombo, float[] outDist) {
        if (H_MATCH == null || targets == null || baseRgb == null
            || outCombo == null || outDist == null) {
            return false;
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sT = arena.allocateFrom(ValueLayout.JAVA_FLOAT, targets);
            MemorySegment sB = arena.allocateFrom(ValueLayout.JAVA_FLOAT, baseRgb);
            MemorySegment sCombo = arena.allocate(ValueLayout.JAVA_INT, outCombo.length);
            MemorySegment sDist = arena.allocate(ValueLayout.JAVA_FLOAT, outDist.length);

            long st = (long) H_MATCH.invokeExact(
                layers, n,
                sT, (long) targets.length,
                sB, (long) baseRgb.length,
                sCombo, (long) outCombo.length,
                sDist, (long) outDist.length);

            if (!FfmStatus.isOk(st)) return false;

            // 成功才回写 —— Rust 侧「先一起判容量再写」保证了这里不会读到半写数据
            MemorySegment.copy(sCombo, ValueLayout.JAVA_INT, 0, outCombo, 0, outCombo.length);
            MemorySegment.copy(sDist, ValueLayout.JAVA_FLOAT, 0, outDist, 0, outDist.length);
            return true;
        } catch (Throwable t) {
            throw new FfmException("color.matchMany", "调用失败", t);
        }
    }

    // ==================================================================
    // 索引序列化 / 反序列化（供落盘缓存）
    // ==================================================================

    /**
     * 序列化当前索引。
     *
     * <p>先用 {@code save_index_len} 拿长度再分配 —— 避免 JNI 版那样
     * 先序列化出几十 MB 再判断要不要。
     *
     * @return 序列化字节；无索引时为 {@code null}
     */
    public static byte[] saveIndex(int layers) {
        if (H_SAVE == null || H_SAVE_LEN == null) return null;
        try (Arena arena = Arena.ofConfined()) {
            long need = (long) H_SAVE_LEN.invokeExact(layers);
            if (need <= 0) return null;   // 无索引 → 与 JNI 的空数组语义对齐（此处返回 null）

            MemorySegment out = arena.allocate(ValueLayout.JAVA_BYTE, need);
            long n = (long) H_SAVE.invokeExact(layers, out, need);
            if (!FfmStatus.isOk(n) || n == 0) return null;
            return FfmStatus.readBytes(out, n);
        } catch (Throwable t) {
            throw new FfmException("color.saveIndex", "调用失败", t);
        }
    }

    /**
     * 从字节恢复索引。
     *
     * @return 是否成功
     */
    public static boolean loadIndex(int layers, byte[] data) {
        if (H_LOAD == null || data == null || data.length == 0) return false;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment s = arena.allocateFrom(ValueLayout.JAVA_BYTE, data);
            long st = (long) H_LOAD.invokeExact(layers, s, (long) data.length);
            return st == 1;
        } catch (Throwable t) {
            throw new FfmException("color.loadIndex", "调用失败", t);
        }
    }
}
