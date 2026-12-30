package com.morescript.jni;

import com.morescript.ffm.binding.MeshBinding;

/**
 * 无差笔刷重采样的原生绑定。
 *
 * <p><b>实现已从 JNI 切换为 FFM</b>（{@code java.lang.foreign}）。
 * 本类保留原有包名与方法签名，调用方（{@code MimicResampler}）无需改动。
 *
 * <p>语义与 Java 位集评分完全一致：逐层贪心（命中 − 误置）、互补扣除、
 * 相邻相同合并、mask 面积升序。并行实现按行分块（rayon）。
 */
public final class NativeMimic {

    private NativeMimic() {}

    /**
     * 预加载原生库。
     *
     * <p>重采样已改走 FFM（{@code ffm_jni}），不再需要 {@code System.load}
     * 旧的 {@code voxel_jni}；本方法保留是为了不改调用方签名，
     * 内部只做一次「绑定是否可用」的探测。
     */
    public static void ensureLoaded() {
        MeshBinding.isAvailable();
    }

    /**
     * 重采样 drawGrid 的局部子区域，结果写入 out（平铺 [layer][y][x]，0=空）。
     *
     * @param grid   drawGrid 子区域（行主序，局部坐标，1=有方块）
     * @param gridW  子区域宽度（draw 格）
     * @param gridH  子区域高度
     * @param gx0    子区域在全局 drawGrid 中的 x 偏移
     * @param gy0    子区域在全局 drawGrid 中的 y 偏移
     * @param drawSize 全局绘制画布分辨率
     * @param voxelSize 体素化画布分辨率
     * @param layers 层数 1-6
     * @param complementary 层间互补（不重叠）
     * @param enabled 候选类型启用标志（[80]，索引 1..79 有效）
     * @param masksBits mask 位集（平铺 [80][16]，每 mask 1024 bit）
     * @param areas   mask 面积（[80]，用于面积升序排序）
     * @param vx0,vy0,vx1,vy1 体素格范围（含）
     * @param out     输出平铺数组（长度 voxelSize²×layers），原地填充
     * @return true = 成功；false = 失败（数组读写异常或原生计算 panic）。
     *         <b>失败时 out 保持调用前的内容</b>（原生侧在本地缓冲上计算，
     *         仅成功才整块回写）—— 旧实现返回 void 且会把 panic 后的半写入
     *         脏数据回写给 Java，调用方无从察觉。
     */
    public static boolean resample(
        byte[] grid, int gridW, int gridH, int gx0, int gy0,
        int drawSize, int voxelSize, int layers, boolean complementary,
        byte[] enabled, long[] masksBits, int[] areas,
        int vx0, int vy0, int vx1, int vy1, int[] out) {
        return MeshBinding.resample(grid, gridW, gridH, gx0, gy0,
            drawSize, voxelSize, layers, complementary,
            enabled, masksBits, areas, vx0, vy0, vx1, vy1, out);
    }

    /** FFM 绑定是否可用（不可用时 {@link #resample} 恒返回 false）。 */
    public static boolean isNativeAvailable() {
        return MeshBinding.isAvailable();
    }
}
