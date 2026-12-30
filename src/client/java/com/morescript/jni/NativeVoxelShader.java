package com.morescript.jni;

import com.morescript.ffm.binding.VoxelShaderBinding;

/**
 * VoxelShader 光照求值绑定。
 *
 * <p><b>实现已从 JNI 切换为 FFM</b>（{@code java.lang.foreign}）。
 * 本类保留原有包名与方法签名，调用方（{@code LightField}）无需改动。
 *
 * <p><b>失败契约（与迁移前一致）</b>：任意失败（原生库缺失 / 数组异常 /
 * 计算 panic）时数组接口返回 {@code null}、布尔接口返回 {@code false}，
 * 调用方回退 Java 等价实现（{@code LightField} 的 Java 通路）。
 *
 * <p><b>注意 {@code viewProjection} 目前不参与结果</b>：库在 {@code camera == None}
 * 时直接返回暴露面掩码，JNI 与本层传的都是 {@code None}。照原样传参即可，
 * 不要在此"修复" —— 那属于行为变更。
 */
public class NativeVoxelShader {

    private NativeVoxelShader() {}

    /**
     * 逐面可见性掩码（视角优先：暴露 ∧ 面向相机 ∧ 视锥内）。
     *
     * @param solid            占据场（0/1），长度 = sizeX*sizeY*sizeZ
     * @param viewProjection   列主序 4x4 视图投影矩阵（JOML {@code get(float[])} 输出）
     * @param exposedOnly      为 true 时忽略视锥，只算暴露面（对照/调试用）
     * @return 每格 1 字节，位 0..5 = +X,−X,+Y,−Y,+Z,−Z；失败返回 null
     */
    public static byte[] faceVisibility(
        byte[] solid,
        int sizeX, int sizeY, int sizeZ,
        int pad, int minX, int minY, int minZ,
        float[] viewProjection,
        boolean exposedOnly
    ) {
        return VoxelShaderBinding.faceVisibility(solid, sizeX, sizeY, sizeZ,
            pad, minX, minY, minZ, viewProjection, exposedOnly);
    }

    /**
     * 逐面光照求值。
     *
     * @param fill     遮挡率（0 = 不遮挡，127 = 约半格，255 = 全遮挡）
     * @param faceMask {@link #faceVisibility} 的输出
     * @param lightPos 长度 3n 的 (x,y,z)
     * @param lightRgb 长度 n 的 0xRRGGBB
     * @param lightScalar 长度 4n 的 (intensity, decay, radius, alpha)
     * @param settings 长度 7 的
     *        (ambient, ambientHorizon, aoStrength, shadowSoftness, wrap, sunIntensity, sunSoftness)
     * @param shadowSamples 软阴影采样数（1 = 硬阴影）
     * @param sunDir 长度 3 的光传播方向（从天空指向地面）
     * @param sunRgb 太阳颜色 0xRRGGBB
     * @param sunEnabled 太阳开关
     * @return 长度 2*len：前 len 为 shade（未着色 = −1.0），后 len 为选定面索引；失败返回 null
     */
    public static float[] shadeFaces(
        byte[] solid,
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
        boolean sunEnabled
    ) {
        return VoxelShaderBinding.shadeFaces(solid, fill, sizeX, sizeY, sizeZ,
            pad, minX, minY, minZ, faceMask, lightPos, lightRgb, lightScalar,
            settings, shadowSamples, sunDir, sunRgb, sunEnabled);
    }

    /** 单条硬阴影射线（调试 / A-B 核对用）。被遮挡返回 true。 */
    public static boolean rayShadow(
        byte[] solid,
        byte[] fill,
        int sizeX, int sizeY, int sizeZ,
        int pad, int minX, int minY, int minZ,
        float[] origin,
        float[] dir,
        float maxDistance
    ) {
        return VoxelShaderBinding.rayShadow(solid, fill, sizeX, sizeY, sizeZ,
            pad, minX, minY, minZ, origin, dir, maxDistance);
    }

    /** FFM 绑定是否可用（不可用时三个方法分别恒返回 null / null / false）。 */
    public static boolean isNativeAvailable() {
        return VoxelShaderBinding.isAvailable();
    }
}
