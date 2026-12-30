package com.morescript.tools.assemblage.brush;

import java.util.Map;

import com.morescript.tools.nodegraph.NodeGraphPersistence;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleGraph;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleNode;
import com.morescript.tools.nodegraph.RuleGraphModel.Value;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.ItemStack;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;

/**
 * 手持方块输出（{@code item_output}）——「颜色刷」物品的全部逻辑。
 *
 * <h2>它是什么</h2>
 * 与实时笔刷（{@code brush_output}）并列的第二种出口：把一个**已保存的节点图**
 * 变成一件可以拿在手里的方块。手持它右键一格，就在该格按节点图求值出的颜色
 * 放一个方块 —— 噪声决定这一格放什么，所以相邻两格的颜色会不同。
 *
 * <h2>为什么只消费颜色</h2>
 * 形状不由图决定：本节点**没有 value 端口**（见 {@code RuleGraphModel.NODE_TYPES}）。
 * 也就是说这里是「上色」而不是「塑形」，堆叠玻璃的层数与方向也不经过图，
 * 而是来自右键点击面的法向。
 *
 * <h2>与撤销体系的关系</h2>
 * <b>不进撤销体系</b>：放置走的是「像原版那样放一格」的路径，
 * 而不是 {@code RegionHelper.pushBlockRegionChange}（那会生成一条 undo 记录）。
 * 这样它就不会污染笔刷的撤销栈。
 *
 * <h2>NBT 约定</h2>
 * 物品上有一个我们自己的标记根，里面记着引用的图名：
 * <pre>
 *   morescript_blueprint: { graph: "&lt;config/morescript/nodegraph/ 下的文件名&gt;" }
 * </pre>
 * 只有带这个标记的物品才会被右键拦截；其余物品一律放行，不干扰原版/Axiom。
 */
public final class BlueprintItem {

    /** 物品 NBT 上的标记根键。没有它 = 不是我们的物品，右键直接放行。 */
    public static final String NBT_ROOT = "morescript_blueprint";

    /** 标记根里记录图名的键。 */
    public static final String NBT_GRAPH = "graph";

    private BlueprintItem() {}

    // ==================== 物品的标记读写 ====================

    /** 取这件物品引用的图名；不是我们的物品返回 null。 */
    public static String graphName(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return null;
        try {
            CustomData comp = stack.get(DataComponents.CUSTOM_DATA);
            if (comp == null) return null;
            CompoundTag root = comp.copyTag();
            if (root == null || !root.contains(NBT_ROOT)) return null;
            CompoundTag tag = root.getCompoundOrEmpty(NBT_ROOT);
            String name = tag.getStringOr(NBT_GRAPH, "");
            return name == null || name.isEmpty() ? null : name;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 判断这件物品是不是「手持方块」出口。 */
    public static boolean isBlueprint(ItemStack stack) {
        return graphName(stack) != null;
    }

    /**
     * 把图名写进这件物品的 NBT（就地修改 stack）。
     *
     * @return 图名是否有效（无效时不动物品）
     */
    public static boolean setGraphName(ItemStack stack, String graphName) {
        if (stack == null || stack.isEmpty() || graphName == null || graphName.isEmpty()) return false;
        try {
            CompoundTag root = new CompoundTag();
            CustomData comp = stack.get(DataComponents.CUSTOM_DATA);
            if (comp != null) {
                CompoundTag old = comp.copyTag();
                if (old != null) root = old.copy();
            }
            CompoundTag tag = new CompoundTag();
            tag.putString(NBT_GRAPH, graphName);
            root.put(NBT_ROOT, tag);
            stack.set(DataComponents.CUSTOM_DATA, CustomData.of(root));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ==================== 右键放置 ====================

    /**
     * 尝试执行一次「手持方块」放置。
     *
     * @return true = 已处理（调用方应消费掉这次右键）；false = 不是我们的物品，放行
     */
    public static boolean tryPlace(Level world, BlockPos hitPos, Direction side, ItemStack stack) {
        if (world == null || hitPos == null || side == null) return false;
        String name = graphName(stack);
        if (name == null) return false;

        // 1) 载入图（引用式：图改了，手里的方块跟着变）
        RuleGraph graph = NodeGraphPersistence.loadFromFile(name);
        if (graph == null) return false;

        // 2) 找 item_output 节点，取它的颜色输入连线
        RuleNode out = findItemOutput(graph);
        if (out == null) return false;
        int[] colorSrc = NodeGraphBrushEngine.inputSource(graph, out.id, 0);

        // 3) 放置位置：放在点击面的相邻格（像原版放方块那样）
        BlockPos placePos = hitPos.offset(side.getUnitVec3i());
        if (!world.getBlockState(placePos).canBeReplaced()) return false;

        // 4) 在该点求值一次 → 颜色 → 匹配方块
        double[] p = sampleAt(placePos);
        Map<Integer, Value[]>[] outs = NodeGraphBrushEngine.evaluate(graph, new double[][]{ p });
        if (outs == null || outs.length == 0 || outs[0] == null) return false;
        double[] rgb = NodeGraphBrushEngine.sourceColor(outs[0], colorSrc);

        BlockState state = NodeGraphBrushEngine.matchColor(rgb);
        if (state == null) state = Blocks.STONE.defaultBlockState();

        // 5) 放置（不进撤销体系：直接写世界，像原版放置一样）
        world.setBlock(placePos, state, 3);
        return true;
    }

    /**
     * 世界坐标 → 求值用的归一化坐标。
     *
     * <p>与实时笔刷的取样方式一致（见 {@code NodeGraphBrush} 里的 {@code sx/sy/sz}），
     * 这样同一张图在笔刷和手持方块下求出来的颜色是一致的。
     * 取格中心，避免落在网格边界上。
     */
    private static double[] sampleAt(BlockPos pos) {
        // 归一化尺度：用与噪声节点一致的量级（1 格 ≈ 1/16），保证相邻格之间有变化
        final double scale = 16.0;
        return new double[]{
            (pos.getX() + 0.5) / scale,
            (pos.getY() + 0.5) / scale,
            (pos.getZ() + 0.5) / scale,
        };
    }

    /** 图中第一个 {@code item_output} 节点（保持节点列表顺序）。 */
    public static RuleNode findItemOutput(RuleGraph graph) {
        if (graph == null || graph.nodes == null) return null;
        for (RuleNode n : graph.nodes) {
            if ("item_output".equals(n.type)) return n;
        }
        return null;
    }

    /** 图中是否存在 {@code item_output} 节点。 */
    public static boolean hasItemOutput(RuleGraph graph) {
        return findItemOutput(graph) != null;
    }

    /** 给这件物品起一个可读的名字（导出时用）。 */
    public static void setName(ItemStack stack, String graphName) {
        try {
            stack.set(DataComponents.CUSTOM_NAME,
                Component.literal(graphName).copy().withStyle(net.minecraft.network.chat.Style.EMPTY.withItalic(false)));
        } catch (Throwable ignored) {}
    }
}
