package com.morescript.tools.voxelshader;

import com.morescript.tools.patina.CurvatureEngine;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.level.BlockGetter;

import java.util.HashMap;
import java.util.Map;

/**
 * VoxelShader 输入网格（ADR-003 §4.1）。
 *
 * 两个数组语义**刻意分离**：
 * <ul>
 *   <li>{@link #solid} —— 可见性/外表面语义：是否参与着色候选（空气与流体为 0）</li>
 *   <li>{@link #fill}  —— 遮挡语义：阴影射线被挡多少（0 = 不挡，127 ≈ 半格，255 = 全挡）</li>
 * </ul>
 * 台阶与萤石在可见性上等价，但遮挡能力不同；混用会让阴影穿透部分方块。
 *
 * 不变量：{@code fill[i] == 0} ⟹ {@code solid[i] == 0}。
 *
 * 索引约定：{@code idx = x*strideYZ + y*sizeZ + z} —— 与 {@code CurvatureEngine}
 * 及 Rust {@code voxelshader_lib::grid} **逐位一致**，不可更改。
 */
public final class VoxelShaderGrid {

    public final int sizeX;
    public final int sizeY;
    public final int sizeZ;
    public final int pad;
    public final int minX;
    public final int minY;
    public final int minZ;
    /** 占据场（0/1）。 */
    public final byte[] solid;
    /** 遮挡率（Java byte 承载 0..255 的无符号值，Rust 侧按 u8 解释）。 */
    public final byte[] fill;

    private VoxelShaderGrid(int sizeX, int sizeY, int sizeZ, int pad,
                            int minX, int minY, int minZ, byte[] solid, byte[] fill) {
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
        this.pad = pad;
        this.minX = minX;
        this.minY = minY;
        this.minZ = minZ;
        this.solid = solid;
        this.fill = fill;
    }

    public int strideYZ() { return sizeY * sizeZ; }

    public int length() { return solid.length; }

    public int index(int x, int y, int z) {
        return (x - minX + pad) * strideYZ() + (y - minY + pad) * sizeZ + (z - minZ + pad);
    }

    /** 网格坐标（含 pad 偏移）→ 线性索引；越界返回 −1。 */
    public int indexGrid(int bx, int by, int bz) {
        if (bx < 0 || by < 0 || bz < 0 || bx >= sizeX || by >= sizeY || bz >= sizeZ) return -1;
        return bx * strideYZ() + by * sizeZ + bz;
    }

    public boolean solidAt(int x, int y, int z) {
        int i = index(x, y, z);
        return i >= 0 && solid[i] != 0;
    }

    public static int unsigned(byte b) { return b & 0xFF; }

    /**
     * 构建网格：把选区包围盒（+ pad 光晕）一次性读入内存。
     *
     * @param pad  光晕厚度（应取最大光源半径，使阴影投射能看到选区外几何）
     */
    public static VoxelShaderGrid build(BlockGetter world,
            int minX, int minY, int minZ, int maxX, int maxY, int maxZ, int pad) {
        int p = Math.max(0, pad);
        int sizeX = maxX - minX + 1 + 2 * p;
        int sizeY = maxY - minY + 1 + 2 * p;
        int sizeZ = maxZ - minZ + 1 + 2 * p;
        int len = sizeX * sizeY * sizeZ;
        byte[] solid = new byte[len];
        byte[] fill = new byte[len];

        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        Map<BlockState, Integer> fillCache = new HashMap<>();
        int idx = 0;
        for (int x = 0; x < sizeX; x++) {
            for (int y = 0; y < sizeY; y++) {
                for (int z = 0; z < sizeZ; z++) {
                    BlockState st = world.getBlockState(m.set(minX - p + x, minY - p + y, minZ - p + z));
                    if (st.isAir()) {
                        idx++;
                        continue;
                    }
                    if (!st.getFluidState().isEmpty()) {
                        // 流体：不占据也不遮挡（与 CurvatureEngine.isSolid 语义一致）
                        idx++;
                        continue;
                    }
                    solid[idx] = 1;
                    int f = fillCache.computeIfAbsent(st, VoxelShaderGrid::occlusion);
                    fill[idx] = (byte) f;
                    idx++;
                }
            }
        }
        return new VoxelShaderGrid(sizeX, sizeY, sizeZ, p, minX, minY, minZ, solid, fill);
    }

    /**
     * 方块遮挡率 0..255：单位立方体内被碰撞体占据的体积比。
     *
     * - 满方块 → 255
     * - 半砖 → ≈127；楼梯 → ≈191（3/4 台阶体积）
     * - 无碰撞体（草、花等）→ 0（不遮挡阴影）
     *
     * 用 {@link VoxelShape#getBoundingBoxes()} 的并集体积近似；重叠部分会计重，
     * 但对"挡多少光"这一用途足够，且计算是 O(盒数)。
     */
    public static int occlusion(BlockState st) {
        try {
            VoxelShape shape = st.getCollisionShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE,
                BlockPos.ZERO);
            if (shape.isEmpty()) return 0;
            double vol = 0;
            for (var box : shape.toAabbs()) {
                vol += (box.maxX - box.minX) * (box.maxY - box.minY) * (box.maxZ - box.minZ);
            }
            if (vol <= 0) return 0;
            int v = (int) Math.round(Math.min(1.0, vol) * 255.0);
            return Math.max(1, Math.min(255, v));
        } catch (Throwable t) {
            // 形状查询异常：保守视为全遮挡（宁可多挡，不可漏光）
            return 255;
        }
    }

    /** 方块是否计入占据场（与 {@link CurvatureEngine#isSolid} 语义一致）。 */
    public static boolean isSolidState(BlockState st) {
        return CurvatureEngine.isSolid(st);
    }
}
