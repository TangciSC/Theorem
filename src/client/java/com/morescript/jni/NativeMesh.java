package com.morescript.jni;

import com.morescript.ffm.binding.MeshBinding;

/**
 * 三角网格体素化的原生绑定。
 *
 * <p><b>实现已从 JNI 切换为 FFM</b>（{@code java.lang.foreign}）。
 * 本类保留原有包名与方法签名，调用方（如 {@code VoxelizationHelper}）无需改动。
 *
 * <p><b>变体开关为位掩码</b>：{@code variantMask} 的位序见
 * {@code com.morescript.tools.shared.VariantOptions}，与 Rust 侧
 * {@code variant_core::VARIANT_*} 一一对应。此前是 7 个 boolean 位置参数，
 * 顺序错一个即静默产出错误形状；改为掩码后新增类别不再需要改签名。
 * 两侧位布局漂移由 {@code variant_core::protocol_signature()} 的启动握手发现。
 *
 * <p><b>返回值语义</b>：失败返回 {@code null}，由调用方回退 Java 实现
 * —— 与迁移前的 JNI 契约一致。
 */
public class NativeMesh {

    /**
     * 体素化。
     *
     * @param vertices     顶点扁平数组（每顶点 x,y,z 三个 double）
     * @param faces        三角面索引扁平数组（每面 3 个 int）
     * @param minX/minY/minZ 区域最小角（含）
     * @param maxX/maxY/maxZ 区域最大角（含）
     * @param convex       是否凸体（低面数时走上凸半空间快速路径；超过 16 面自动回退通用 BVH 分类）
     * @param solid        实体分类模式：true = AABB 光栅化 + 泛洪 + 有符号 winding（并集语义，修复重叠/自交缺口）；false = 旧射线奇偶。低面数凸包快路径忽略此项
     * @param deepRoundMode 深轮策略：0 = A 完整 r16/32/64（最高保真）/ 1 = B 跨族才升级 / 2 = D 关闭深轮（默认，最快）/ 3 = C 正常 r16+r32 但不跑 r64
     * @param gpuMode      GPU 深轮加速：0 = 关闭 / 1 = 自动 / 2 = Vulkan（默认）/ 3 = DX12（实验性）/ 4 = OpenGL（实验性）。不可用时自动回退 CPU
     * @param variantMask  变体类别位掩码
     * @param voxelEps     变体判定容差
     * @param collectStats 是否收集统计头
     * @return 结果数组（前 12 个为统计头，其后每 5 个 int 描述一个方块）；
     *         原生库不可用或计算失败时返回 {@code null}
     */
    public static int[] voxelize(
        double[] vertices,
        int[] faces,
        int minX, int minY, int minZ,
        int maxX, int maxY, int maxZ,
        boolean convex,
        boolean solid,
        int deepRoundMode,
        int gpuMode,
        int variantMask,
        float voxelEps,
        boolean collectStats
    ) {
        return MeshBinding.voxelize(vertices, faces,
            minX, minY, minZ, maxX, maxY, maxZ,
            convex, solid, deepRoundMode, gpuMode, variantMask, voxelEps, collectStats);
    }

    /** FFM 绑定是否可用（不可用时 {@link #voxelize} 恒返回 null）。 */
    public static boolean isNativeAvailable() {
        return MeshBinding.isAvailable();
    }

    /**
     * 设置薄区域阈值（方块；严格小于它算「细」）。
     *
     * <p>只影响 {@code variantMask} 打开薄分区调试位（bit 30）时的分区判定；
     * 不改变 {@link #voxelize} 的签名。库不可用/参数非法返回 {@code false}。
     */
    public static boolean setThinThreshold(float threshold) {
        return MeshBinding.thinSetThreshold(threshold);
    }
}
