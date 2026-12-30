package com.morescript.misc.dougong;

/**
 * 方块查询的最小抽象（<b>不含任何 Minecraft 类型</b>）。
 *
 * <p>之所以单开一个接口：识别算法必须能脱离游戏跑测试。
 * 离线测试用存档导出的体素格，运行期用 {@link WorldBlockSource}。
 */
@FunctionalInterface
public interface BlockSource {

    /**
     * 该坐标是否"实心"。
     *
     * <p>这里的实心 = 非空气。楼梯、台阶、墙、栅栏都算实心 ——
     * 斗拱本身就是这些方块拼的，用"是否满方块"会把斗拱拆散。
     * 越界或未加载返回 {@code false}。
     */
    boolean isSolid(int x, int y, int z);
}
