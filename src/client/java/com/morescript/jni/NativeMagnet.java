package com.morescript.jni;

import com.morescript.ffm.binding.MagnetBinding;

/**
 * 磁场线 Rust 并行加速绑定。
 *
 * <p><b>实现已从 JNI 切换为 FFM</b>（{@code java.lang.foreign}）。
 * 本类保留原有包名与方法签名，调用方（{@code MagnetNetwork}）无需改动。
 *
 * <p><b>失败语义（与迁移前一致）</b>：原生库不可用 / 参数非法 / 计算 panic 时
 * 返回 {@code null}，调用方回退 Java 参考实现（两者确定性同构，逐位一致）。
 * 与 JNI 的一处差别：{@code poles} / {@code domain} 为 {@code null} 时本层直接失败，
 * 而 JNI 把空指针当空数组（`poles` 为空时返回 {@code [0.0]}）—— 空指针几乎总是
 * 编程错误，回退 Java 更安全。
 *
 * <p>返回平铺 {@code double[]}：{@code [lineCount, len0..lenN-1, pts...]}
 * （{@code pts} 为各场线 {@code 3*n} 交错 {@code x,y,z}）。
 */
public final class NativeMagnet {

    private NativeMagnet() {}

    /**
     * 计算磁场线（Rust + rayon 按种子点并行，与 {@code MagnetNetwork.fieldLinesJava} 逐位一致）。
     *
     * @param poles     磁极 {@code 4*k} 交错 {@code (x,y,z,strength)}，正 = N 极（发射）
     * @param repelPts  排斥区 {@code 4*k} 交错 {@code (x,y,z,r)}，可为 {@code null}
     * @param domain    域 6 元组 {@code minX,minY,minZ,maxX,maxY,maxZ}
     * @param decay     衰减指数 D
     * @param density   每极场线条数
     * @param step      积分步长（格）
     * @param maxSteps  步数上限
     * @return 平铺 {@code double[]}（头部格式见类注释）或 {@code null}
     */
    public static double[] fieldLines(double[] poles, double[] repelPts,
        double[] domain, int decay, int density,
        double step, int maxSteps) {
        return MagnetBinding.fieldLines(poles, repelPts, domain, decay, density, step, maxSteps);
    }

    /** FFM 绑定是否可用（不可用时 {@link #fieldLines} 恒返回 null）。 */
    public static boolean isNativeAvailable() {
        return MagnetBinding.isAvailable();
    }
}
