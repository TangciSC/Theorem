package com.morescript.jni;

import com.morescript.ffm.binding.NoiseBinding;

/**
 * 噪声原生绑定。
 *
 * <p><b>实现已从 JNI 切换为 FFM</b>。保留原包名与方法签名，调用方无感。
 *
 * <p><b>失败语义（与迁移前一致）</b>：原生库不可用或计算失败时，
 * 标量函数返回 {@code NaN}、数组函数返回 {@code null}，
 * 由调用方回退纯 Java 实现（{@code NoiseFunc} / {@code RuleGraphModel} 等）。
 * 这是刻意保留的降级路径 —— 原生库缺失不应让工具不可用。
 */
public class NativeNoise {

    // ==================================================================
    // 标量噪声
    // ==================================================================

    public static double perlinNoise(double x, double y, double z, long seed) {
        return NoiseBinding.perlin(x, y, z, seed);
    }

    public static double simplexNoise(double x, double y, double z, long seed) {
        return NoiseBinding.simplex(x, y, z, seed);
    }

    public static double whiteNoise(double x, double y, double z, long seed) {
        return NoiseBinding.white(x, y, z, seed);
    }

    public static double worleyNoise(double x, double y, double z, long seed,
                                     double freq, double w1, double w2, double w3, double jitter) {
        return NoiseBinding.worley(x, y, z, seed, freq, w1, w2, w3, jitter);
    }

    public static double voronoiEdgeNoise(double x, double y, double z, long seed,
                                          double jitter) {
        return NoiseBinding.voronoiEdge(x, y, z, seed, jitter);
    }

    public static double gaborNoise(double x, double y, double z, long seed,
                                    double freq, double aniso, double dir, double kernelWidth) {
        return NoiseBinding.gabor(x, y, z, seed, freq, aniso, dir, kernelWidth);
    }

    public static double waveletNoise(double x, double y, double z, long seed,
                                      int octaves, double persistence, double lacunarity) {
        return NoiseBinding.wavelet(x, y, z, seed, octaves, persistence, lacunarity);
    }

    public static double blueNoise(double x, double y, double z, long seed, double radius) {
        return NoiseBinding.blue(x, y, z, seed, radius);
    }

    public static double latticeConvolutionNoise(double x, double y, double z, long seed,
                                                 double cellSize, double kRadius, int kCount) {
        return NoiseBinding.lattice(x, y, z, seed, cellSize, kRadius, kCount);
    }

    public static double phasorNoise(double x, double y, double z, long seed,
                                     int count, double freq, double aniso, double spiral) {
        return NoiseBinding.phasor(x, y, z, seed, count, freq, aniso, spiral);
    }

    public static double pinkNoise(double x, double y, double z, long seed, double beta) {
        return NoiseBinding.pink(x, y, z, seed, beta);
    }

    public static double fbmNoise(double x, double y, double z, long seed,
                                  int noiseType, int octaves,
                                  double persistence, double lacunarity, int style) {
        return NoiseBinding.fbm(x, y, z, seed, noiseType, octaves, persistence, lacunarity, style);
    }

    public static double domainWarpNoise(double x, double y, double z, long seed,
                                         int noiseType, double freq, double strength) {
        return NoiseBinding.domainWarp(x, y, z, seed, noiseType, freq, strength);
    }

    // ==================================================================
    // 向量 / 批量
    // ==================================================================

    /**
     * Curl 噪声（**in-place 写入 {@code out}**，长度须 ≥ 3）。
     *
     * <p>FFM 侧的 {@code NoiseBinding.curl} 返回新数组，这里做一次拷贝以保持
     * 原有的「写进调用方数组」语义 —— 调用方因此无需改动。
     * 失败时不改动 {@code out}（与 JNI 版失败即不写的行为一致）。
     */
    public static void curlNoise(double x, double y, double z, long seed,
                                 int noiseType, double freq, double[] out) {
        if (out == null || out.length < 3) return;
        double[] r = NoiseBinding.curl(x, y, z, seed, noiseType, freq);
        if (r == null || r.length < 3) return;
        out[0] = r[0];
        out[1] = r[1];
        out[2] = r[2];
    }

    /**
     * 节点图预览批量通道：生成 size×size 噪声值数组。
     *
     * @param kind 预览类型（0=perlin, 1=voronoi, 2=white, 3=gabor, ...）
     * @return 长度 size*size 的数组；原生库不可用或失败时返回 {@code null}
     */
    public static double[] previewNoiseBatch(int kind, double[] params, int size) {
        return NoiseBinding.preview(kind, params, size);
    }

    /**
     * 流场（LIC 流线）预览批量通道 —— Rust 侧 rayon 并行。
     *
     * <p>为什么单独开一个原生方法而不是塞进 {@link #previewNoiseBatch}：
     * LIC 每点要做 2K+1 次 curlNoise（K 默认 48 → 97 次，每次 curlNoise 内部还有 6 次采样），
     * Java 单线程 128² 需要数秒，必须并行。
     *
     * <p>params 布局（与 {@code RuleGraphModel.flowPreview} 及 Rust 侧逐字对应）：
     * <pre>
     *   [0] scale  [1] freq  [2] strength  [3] k(迭代)  [4] inertia  [5] jitter
     *   [6] noiseType(0=perlin,1=simplex,2=white)  [7] seed
     *   [8] vx  [9] vy  [10] vz    （Vector 端口连接值，作为预览坐标偏移）
     * </pre>
     *
     * @param kind 预览类型（须与 Rust PREVIEW_FLOW_FIELD 一致；当前 12）
     * @return 长度 size*size 的强度数组（[0,1]）；不可用或失败时返回 null，
     *         由调用方回退 Java 逐点
     */
    public static double[] flowFieldBatch(int kind, double[] params, int size) {
        return NoiseBinding.flowField(kind, params, size);
    }

    /** 流场批量通道的 kind（与 Rust node_preview.rs 的 PREVIEW_FLOW_FIELD 对应）。 */
    public static final int FLOW_FIELD_KIND = 12;

    /** FFM 绑定是否可用。 */
    public static boolean isNativeAvailable() {
        return NoiseBinding.isAvailable();
    }
}
