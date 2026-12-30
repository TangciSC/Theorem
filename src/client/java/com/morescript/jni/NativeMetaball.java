package com.morescript.jni;

import com.morescript.ffm.binding.MetaballBinding;

/**
 * 元球体素化的原生绑定。
 *
 * <p><b>实现已从 JNI 切换为 FFM</b>。保留原包名与方法签名，调用方无感。
 *
 * <p><b>变体开关为位掩码</b>：{@code variantMask} 的位序见
 * {@code com.morescript.tools.shared.VariantOptions}，与 Rust 侧
 * {@code variant_core::VARIANT_*} 一一对应。此前是 7 个 boolean 位置参数，
 * 顺序错一个即静默产出错误形状；改为掩码后新增类别不再需要改签名。
 *
 * <p><b>失败语义</b>：不可用或计算失败返回 {@code null}，交由调用方回退。
 */
public class NativeMetaball {

    /**
     * 点源元球体素化。
     *
     * @param sources 扁平数组，每 4 个 double 为一组 {@code (x, y, z, r)}
     * @return 结果数组（前 12 为统计头，其后每 5 个 int 一个方块）；失败返回 null
     */
    public static int[] metaballVoxelize(
        double[] sources,
        float threshold,
        int minX, int maxX, int minY, int maxY, int minZ, int maxZ,
        int variantMask,
        float voxelEps
    ) {
        return MetaballBinding.voxelize(sources, threshold,
            minX, maxX, minY, maxY, minZ, maxZ, variantMask, voxelEps);
    }

    /**
     * 线段源元球体素化：每 7 个 double 为一组 {@code (x0,y0,z0, x1,y1,z1, r)}。
     */
    public static int[] metaballVoxelizeSegments(
        double[] sources,
        float threshold,
        int minX, int maxX, int minY, int maxY, int minZ, int maxZ,
        int variantMask,
        float voxelEps
    ) {
        return MetaballBinding.segments(sources, threshold,
            minX, maxX, minY, maxY, minZ, maxZ, variantMask, voxelEps);
    }

    /** FFM 绑定是否可用。 */
    public static boolean isNativeAvailable() {
        return MetaballBinding.isAvailable();
    }
}
