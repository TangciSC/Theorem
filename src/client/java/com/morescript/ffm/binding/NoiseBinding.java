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
 * 噪声模块 FFM 绑定 —— 包装 {@code ffm_jni.dll} 的 {@code morescript_noise_*} 符号。
 *
 * <h2>两类调用形态</h2>
 * <ul>
 *   <li><b>标量</b>（13 个噪声函数）：参数全是基本类型，**不需要 {@code Arena}**，
 *       直接 {@code invokeExact}。这是 FFM 相对 JNI 最占优的形态
 *       —— 省掉 {@code JNIEnv} 往返与数组装箱。</li>
 *   <li><b>数组</b>（curl / preview / flowField）：输入用
 *       {@code Arena.allocateFrom} 复制到堆外，输出用预分配段接收，
 *       调用后读回。每次调用一个 {@code Arena.ofConfined()}，退栈即释放。</li>
 * </ul>
 *
 * <h2>为什么用 ofConfined 而非复用 Arena</h2>
 * 基准实测显示两者差异落在测量噪音内（多线程场景尤甚），
 * 故优先选更简单、无跨线程共享风险的 {@code ofConfined}。
 * 若将来确有高频大数组场景，可在本类内部改为可复用会话，调用方接口不变。
 *
 * <h2>失败语义</h2>
 * 与 JNI 版保持一致：库不可用或 Rust 侧失败时**返回 null / NaN**，
 * 由调用方回退 Java 实现。只有 ABI 层面的严重错误（缓冲不足、符号缺失）才抛
 * {@link FfmException} —— 那属于打包或编程错误，不该被静默降级掩盖。
 */
public final class NoiseBinding {

    private static final String LIB = "ffm_bridge";

    // ---------------- 标量 ----------------
    private static final MethodHandle H_PERLIN;
    private static final MethodHandle H_SIMPLEX;
    private static final MethodHandle H_WHITE;
    private static final MethodHandle H_WORLEY;
    private static final MethodHandle H_VORONOI_EDGE;
    private static final MethodHandle H_GABOR;
    private static final MethodHandle H_WAVELET;
    private static final MethodHandle H_BLUE;
    private static final MethodHandle H_LATTICE;
    private static final MethodHandle H_PHASOR;
    private static final MethodHandle H_PINK;
    private static final MethodHandle H_FBM;
    private static final MethodHandle H_DOMAIN_WARP;

    // ---------------- 数组 ----------------
    private static final MethodHandle H_CURL;
    private static final MethodHandle H_CURL_LEN;
    private static final MethodHandle H_PREVIEW;
    private static final MethodHandle H_PREVIEW_LEN;
    private static final MethodHandle H_FLOW_FIELD;

    private static final boolean AVAILABLE;

    static {
        FunctionDescriptor scalar4 = FunctionDescriptor.of(
            ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_LONG);

        H_PERLIN = bindOrNull("morescript_noise_perlin", scalar4);
        H_SIMPLEX = bindOrNull("morescript_noise_simplex", scalar4);
        H_WHITE = bindOrNull("morescript_noise_white", scalar4);

        H_WORLEY = bindOrNull("morescript_noise_worley", FunctionDescriptor.of(
            ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE));

        H_VORONOI_EDGE = bindOrNull("morescript_noise_voronoi_edge", FunctionDescriptor.of(
            ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_LONG, ValueLayout.JAVA_DOUBLE));

        H_GABOR = bindOrNull("morescript_noise_gabor", FunctionDescriptor.of(
            ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE));

        H_WAVELET = bindOrNull("morescript_noise_wavelet", FunctionDescriptor.of(
            ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE));

        H_BLUE = bindOrNull("morescript_noise_blue", FunctionDescriptor.of(
            ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_LONG, ValueLayout.JAVA_DOUBLE));

        H_LATTICE = bindOrNull("morescript_noise_lattice", FunctionDescriptor.of(
            ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_INT));

        H_PHASOR = bindOrNull("morescript_noise_phasor", FunctionDescriptor.of(
            ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE));

        H_PINK = bindOrNull("morescript_noise_pink", FunctionDescriptor.of(
            ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_LONG, ValueLayout.JAVA_DOUBLE));

        H_FBM = bindOrNull("morescript_noise_fbm", FunctionDescriptor.of(
            ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_INT));

        H_DOMAIN_WARP = bindOrNull("morescript_noise_domain_warp", FunctionDescriptor.of(
            ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE));

        // curl: (x,y,z,seed,type,freq, out*, cap) -> i64
        H_CURL = bindOrNull("morescript_noise_curl", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE,
            ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_DOUBLE,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));

        H_CURL_LEN = bindOrNull("morescript_noise_curl_len",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG));

        // preview: (kind, params*, paramsLen, size, out*, cap) -> i64
        H_PREVIEW = bindOrNull("morescript_noise_preview", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));

        H_PREVIEW_LEN = bindOrNull("morescript_noise_preview_len",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT));

        H_FLOW_FIELD = bindOrNull("morescript_noise_flow_field", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));

        AVAILABLE = H_PERLIN != null && H_PREVIEW != null;
    }

    private NoiseBinding() {}

    private static MethodHandle bindOrNull(String symbol, FunctionDescriptor fd) {
        return NativeLibraryLoader.tryBind(LIB, symbol, fd).orElse(null);
    }

    /** 噪声模块是否可用（符号齐备）。 */
    public static boolean isAvailable() {
        return AVAILABLE;
    }

    // ==================================================================
    // 标量噪声
    // ==================================================================

    public static double perlin(double x, double y, double z, long seed) {
        return callScalar(H_PERLIN, x, y, z, seed, "perlin");
    }

    public static double simplex(double x, double y, double z, long seed) {
        return callScalar(H_SIMPLEX, x, y, z, seed, "simplex");
    }

    public static double white(double x, double y, double z, long seed) {
        return callScalar(H_WHITE, x, y, z, seed, "white");
    }

    public static double worley(double x, double y, double z, long seed,
                                double freq, double w1, double w2, double w3, double jitter) {
        if (H_WORLEY == null) return Double.NaN;
        try {
            return (double) H_WORLEY.invokeExact(x, y, z, seed, freq, w1, w2, w3, jitter);
        } catch (Throwable t) {
            throw new FfmException("worley", "调用失败", t);
        }
    }

    public static double voronoiEdge(double x, double y, double z, long seed, double jitter) {
        if (H_VORONOI_EDGE == null) return Double.NaN;
        try {
            return (double) H_VORONOI_EDGE.invokeExact(x, y, z, seed, jitter);
        } catch (Throwable t) {
            throw new FfmException("voronoiEdge", "调用失败", t);
        }
    }

    public static double gabor(double x, double y, double z, long seed,
                               double freq, double aniso, double dir, double kernelWidth) {
        if (H_GABOR == null) return Double.NaN;
        try {
            return (double) H_GABOR.invokeExact(x, y, z, seed, freq, aniso, dir, kernelWidth);
        } catch (Throwable t) {
            throw new FfmException("gabor", "调用失败", t);
        }
    }

    public static double wavelet(double x, double y, double z, long seed,
                                 int octaves, double persistence, double lacunarity) {
        if (H_WAVELET == null) return Double.NaN;
        try {
            return (double) H_WAVELET.invokeExact(x, y, z, seed, octaves, persistence, lacunarity);
        } catch (Throwable t) {
            throw new FfmException("wavelet", "调用失败", t);
        }
    }

    public static double blue(double x, double y, double z, long seed, double radius) {
        if (H_BLUE == null) return Double.NaN;
        try {
            return (double) H_BLUE.invokeExact(x, y, z, seed, radius);
        } catch (Throwable t) {
            throw new FfmException("blue", "调用失败", t);
        }
    }

    public static double lattice(double x, double y, double z, long seed,
                                 double cellSize, double kRadius, int kCount) {
        if (H_LATTICE == null) return Double.NaN;
        try {
            return (double) H_LATTICE.invokeExact(x, y, z, seed, cellSize, kRadius, kCount);
        } catch (Throwable t) {
            throw new FfmException("lattice", "调用失败", t);
        }
    }

    public static double phasor(double x, double y, double z, long seed,
                                int count, double freq, double aniso, double spiral) {
        if (H_PHASOR == null) return Double.NaN;
        try {
            return (double) H_PHASOR.invokeExact(x, y, z, seed, count, freq, aniso, spiral);
        } catch (Throwable t) {
            throw new FfmException("phasor", "调用失败", t);
        }
    }

    public static double pink(double x, double y, double z, long seed, double beta) {
        if (H_PINK == null) return Double.NaN;
        try {
            return (double) H_PINK.invokeExact(x, y, z, seed, beta);
        } catch (Throwable t) {
            throw new FfmException("pink", "调用失败", t);
        }
    }

    public static double fbm(double x, double y, double z, long seed, int noiseType,
                             int octaves, double persistence, double lacunarity, int style) {
        if (H_FBM == null) return Double.NaN;
        try {
            return (double) H_FBM.invokeExact(x, y, z, seed, noiseType, octaves,
                persistence, lacunarity, style);
        } catch (Throwable t) {
            throw new FfmException("fbm", "调用失败", t);
        }
    }

    public static double domainWarp(double x, double y, double z, long seed,
                                    int noiseType, double freq, double strength) {
        if (H_DOMAIN_WARP == null) return Double.NaN;
        try {
            return (double) H_DOMAIN_WARP.invokeExact(x, y, z, seed, noiseType, freq, strength);
        } catch (Throwable t) {
            throw new FfmException("domainWarp", "调用失败", t);
        }
    }

    private static double callScalar(MethodHandle h, double x, double y, double z, long seed,
                                     String op) {
        if (h == null) return Double.NaN;
        try {
            return (double) h.invokeExact(x, y, z, seed);
        } catch (Throwable t) {
            throw new FfmException(op, "调用失败", t);
        }
    }

    // ==================================================================
    // 向量 / 批量（需要 Arena）
    // ==================================================================

    /** Curl 噪声：返回长度 3 的数组；失败返回 null。 */
    public static double[] curl(double x, double y, double z, long seed,
                                int noiseType, double freq) {
        if (H_CURL == null || H_CURL_LEN == null) return null;
        try (Arena arena = Arena.ofConfined()) {
            long len = (long) H_CURL_LEN.invokeExact();
            if (len <= 0) return null;
            MemorySegment out = arena.allocate(ValueLayout.JAVA_DOUBLE, len);
            long n = (long) H_CURL.invokeExact(x, y, z, seed, noiseType, freq, out, len);
            if (!FfmStatus.isOk(n)) return null;
            return FfmStatus.readDoubles(out, n);
        } catch (Throwable t) {
            throw new FfmException("curl", "调用失败", t);
        }
    }

    /** 节点图预览批量；失败返回 null（调用方回退 Java 实现）。 */
    public static double[] preview(int kind, double[] params, int size) {
        return batch(H_PREVIEW, kind, params, size, "preview");
    }

    /** 流场（LIC）批量预览；失败返回 null。 */
    public static double[] flowField(int kind, double[] params, int size) {
        return batch(H_FLOW_FIELD, kind, params, size, "flowField");
    }

    private static double[] batch(MethodHandle h, int kind, double[] params, int size, String op) {
        if (h == null || H_PREVIEW_LEN == null) return null;
        if (params == null || size <= 0) return null;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sParams = arena.allocateFrom(ValueLayout.JAVA_DOUBLE, params);
            long len = (long) H_PREVIEW_LEN.invokeExact(size);
            if (len <= 0) return null;
            MemorySegment out = arena.allocate(ValueLayout.JAVA_DOUBLE, len);
            long n = (long) h.invokeExact(kind, sParams, (long) params.length, size, out, len);
            if (!FfmStatus.isOk(n)) return null;
            return FfmStatus.readDoubles(out, n);
        } catch (Throwable t) {
            throw new FfmException(op, "调用失败", t);
        }
    }
}
