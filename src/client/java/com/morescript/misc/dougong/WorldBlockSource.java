package com.morescript.misc.dougong;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

/**
 * 运行期实现：直接读客户端世界。
 *
 * <p>只做"是否空气"的判断 —— 彩画、包镶、不同木料都不影响识别，
 * 楼梯/台阶/墙/栅栏一律算实心（斗拱本身就是这些拼的）。
 */
public final class WorldBlockSource implements BlockSource {

    private final Level level;
    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

    public WorldBlockSource(Level level) {
        this.level = level;
    }

    @Override
    public boolean isSolid(int x, int y, int z) {
        // 越界坐标直接交给 getBlockState：26.3 对范围外返回空气，不抛异常。
        return !level.getBlockState(pos.set(x, y, z)).isAir();
    }
}
