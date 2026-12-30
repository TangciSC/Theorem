package com.morescript.tools.tree;

import com.moulberry.axiom.custom_blocks.CustomBlockState;
import com.moulberry.axiom.custom_blocks.CustomBlockStateImplementation;
import com.morescript.tools.mimic.MimicShapeEngine;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * 2D 细枝方块族的**缺省兜底**。
 *
 * <p>细枝 2D 管线复用的是无差笔刷（MimicBrush）里用户配置的 20 族。但用户可能
 * 从没配置过，或 Axiom 方块列表尚未就绪 —— 此时族状态大量为 {@code null}，
 * 候选表只剩极少数族（常见是只有锁链），于是细枝全变成同一种方块（"全是铁链"）。
 *
 * <p>本类为缺失的族填入合理的**原版默认方块**，保证：
 * <ul>
 *   <li>2D 匹配至少能在「活板门 / 墙 / 栅栏 / 玻璃板 / 半砖 / 楼梯 / 锁链 / 末地烛」之间选择；</li>
 *   <li>即使用户完全没打开过无差笔刷，细枝也能正常生成；</li>
 *   <li>用户配置过的族保持原样（不覆盖）。</li>
 * </ul>
 */
public final class ThinFamilies {

    private ThinFamilies() {
    }

    /** 补齐为 null 的族；传入 null 时返回一套全默认的 VariantState。 */
    public static MimicShapeEngine.VariantState ensure(MimicShapeEngine.VariantState s) {
        if (s == null) {
            s = new MimicShapeEngine.VariantState();
        }
        s.full = orDefault(s.full, Blocks.OAK_LOG.defaultBlockState());
        s.slab = orDefault(s.slab, Blocks.OAK_SLAB.defaultBlockState());
        s.stair = orDefault(s.stair, Blocks.OAK_STAIRS.defaultBlockState());
        s.trapdoor = orDefault(s.trapdoor, Blocks.OAK_TRAPDOOR.defaultBlockState());
        s.wall = orDefault(s.wall, Blocks.COBBLESTONE_WALL.defaultBlockState());
        s.piston = orDefault(s.piston, Blocks.PISTON.defaultBlockState());
        s.pane = orDefault(s.pane, Blocks.GLASS_PANE.defaultBlockState());
        s.chain = orDefault(s.chain, Blocks.IRON_CHAIN.defaultBlockState());
        s.endRod = orDefault(s.endRod, Blocks.END_ROD.defaultBlockState());
        // 26.3 的闪电避雷针是铜风化集合，直接借末地烛当族基块；
        // stateFor 的族推导失败时会回退默认避雷针，不会崩。
        s.lightningRod = orDefault(s.lightningRod, Blocks.END_ROD.defaultBlockState());
        s.fence = orDefault(s.fence, Blocks.OAK_FENCE.defaultBlockState());
        s.fenceGate = orDefault(s.fenceGate, Blocks.OAK_FENCE_GATE.defaultBlockState());
        return s;
    }

    private static CustomBlockState orDefault(CustomBlockState current, BlockState vanilla) {
        if (current != null) return current;
        return new CustomBlockStateImplementation(null, vanilla,
            new Property<?>[0], new Comparable<?>[0]);
    }
}
