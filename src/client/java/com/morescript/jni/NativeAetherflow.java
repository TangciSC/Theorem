package com.morescript.jni;

import com.morescript.ffm.binding.AetherflowBinding;

/**
 * 羊毛网络 Rust 并行加速绑定。
 *
 * <p><b>实现已从 JNI 切换为 FFM</b>（{@code java.lang.foreign}）。
 * 本类保留原有包名与方法签名，调用方（{@code WoolNetwork}）无需改动。
 *
 * <p><b>失败语义（与迁移前一致）</b>：原生库不可用 / 参数非法 / 计算 panic 时
 * 返回 {@code null}，调用方回退 Java 参考实现（两者确定性同构，逐位一致）；
 * 空输入返回空数组（JNI 亦如此）。
 *
 * <p>返回平铺 {@code double[]}：{@code lineCount × (segments+1) × 3} 交错 {@code (x,y,z)}。
 */
public final class NativeAetherflow {

    private NativeAetherflow() {}

    /**
     * 计算羊毛收缩网络（Rust + rayon 帧内并行，与 {@code WoolNetwork.computeJava} 逐位一致）。
     *
     * @param topPts    上端组点 {@code 3*m} 交错
     * @param bottomPts 下端组点 {@code 3*n} 交错
     * @param segments  每条线细分段数（输出精度）
     * @param maxFrames 最大模拟帧数
     * @param repelPts  排斥点 {@code 4*k} 交错 {@code (x,y,z,r)}，可为 {@code null}
     * @return 平铺 {@code double[]}；失败返回 {@code null}（调用方回退 Java）
     */
    public static double[] simulate(double[] topPts, double[] bottomPts,
        int segments, int maxFrames,
        double spring, double bend,
        double attraction, double attractionRadius,
        double repulsion, double repulsionRadius,
        double[] repelPts, double repelStrength) {
        return AetherflowBinding.simulate(topPts, bottomPts, segments, maxFrames,
            spring, bend, attraction, attractionRadius, repulsion, repulsionRadius,
            repelPts, repelStrength);
    }

    /** FFM 绑定是否可用（不可用时 {@link #simulate} 恒返回 null）。 */
    public static boolean isNativeAvailable() {
        return AetherflowBinding.isAvailable();
    }
}
