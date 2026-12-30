package com.morescript.tools.assemblage.brush;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.moulberry.axiom.block_maps.BlockColourMap;
import com.moulberry.axiom.utils.OkLabColourUtils;
import com.morescript.tools.nodegraph.RuleEvaluator;
import com.morescript.tools.mimic.MimicColorEngine;
import com.morescript.tools.nodegraph.RuleGraphProps;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleGraph;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleLink;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleNode;
import com.morescript.tools.nodegraph.RuleGraphModel.Value;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;

/**
 * 节点图笔刷求值引擎(纯逻辑, 无 UI/世界状态)。
 *
 * 与旧 BrushOutputTool 保持相同取值/颜色契约:
 * - value 端口: NUMBER 直取 / VECTOR 均值 / BOOL 0-1, clamp [0,1]
 * - color 端口: VECTOR 直取 / NUMBER 广播, clamp [0,1]
 * - 颜色匹配: OKLab + BlockColourMap(完整立方体, 排除方块实体), 失败兜底石头
 *
 * 本类只做适配, 不改变 RuleGraphModel/RuleEvaluator 的既有语义。
 */
public final class NodeGraphBrushEngine {

    private NodeGraphBrushEngine() {}

    /**
     * 深拷贝图快照(类型保持式)。每次落笔使用独立快照, 避免绘制期间编辑器修改造成竞态。
     * 不使用 Gson: Gson 会把 props 中的 double[]/RampStop/curves 退化为 List/Map,
     * 导致颜色节点参数回退默认值。
     */
    public static RuleGraph snapshot(RuleGraph graph) {
        try {
            RuleGraph copy = RuleGraphProps.copyGraph(graph);
            return copy != null ? copy : graph;
        } catch (Throwable t) {
            return graph;
        }
    }

    /** 图中全部 brush_output 节点(保持节点列表顺序)。 */
    public static List<RuleNode> brushNodes(RuleGraph graph) {
        List<RuleNode> out = new ArrayList<>();
        if (graph == null || graph.nodes == null) return out;
        for (RuleNode n : graph.nodes) {
            if ("brush_output".equals(n.type)) out.add(n);
        }
        return out;
    }

    /** 查找 brush_output 节点。 */
    public static RuleNode brushNode(RuleGraph graph, int nodeId) {
        if (graph == null || graph.nodes == null) return null;
        for (RuleNode n : graph.nodes) {
            if (n.id == nodeId && "brush_output".equals(n.type)) return n;
        }
        return null;
    }

    /** 解析 brush_output 节点某输入端口的连线来源(未连接返回 null)。 */
    public static int[] inputSource(RuleGraph graph, int nodeId, int portIdx) {
        if (graph == null || graph.links == null) return null;
        for (RuleLink l : graph.links) {
            if (l.toNode == nodeId && l.toPort == portIdx) {
                return new int[]{ l.fromNode, l.fromPort };
            }
        }
        return null;
    }

    /** 批量逐位置求值; 图空/有环返回 null。positions 与返回值一一对应。 */
    public static Map<Integer, Value[]>[] evaluate(RuleGraph graph, double[][] positions) {
        if (graph == null || graph.nodes == null || graph.nodes.isEmpty()) return null;
        if (positions == null || positions.length == 0) return null;
        return RuleEvaluator.evaluatePositions(graph, positions);
    }

    /** 值源取值: Number 直取 / Vector 均值 / Bool 0-1 / 未连接默认 0.5, clamp [0,1]。 */
    public static double sourceValue(Map<Integer, Value[]> nodeOuts, int[] src) {
        Object d = sourceData(nodeOuts, src);
        if (d instanceof Number num) return clamp01(num.doubleValue());
        if (d instanceof double[] vec) {
            double s = 0;
            for (double v : vec) s += v;
            return vec.length > 0 ? clamp01(s / vec.length) : 0.5;
        }
        if (d instanceof Boolean b) return b ? 1.0 : 0.0;
        return 0.5;
    }

    /** 颜色源取值: Vector 直取 / Number 广播 / 未连接默认灰 0.5。 */
    public static double[] sourceColor(Map<Integer, Value[]> nodeOuts, int[] src) {
        Object d = sourceData(nodeOuts, src);
        if (d instanceof double[] vec && vec.length >= 3) {
            return new double[]{ clamp01(vec[0]), clamp01(vec[1]), clamp01(vec[2]) };
        }
        if (d instanceof Number num) {
            double v = clamp01(num.doubleValue());
            return new double[]{ v, v, v };
        }
        return new double[]{ 0.5, 0.5, 0.5 };
    }

    /** 连线源节点某输出端口的值(无效引用返回 null)。 */
    private static Object sourceData(Map<Integer, Value[]> nodeOuts, int[] src) {
        if (src == null || nodeOuts == null) return null;
        Value[] outs = nodeOuts.get(src[0]);
        if (outs == null || src[1] < 0 || src[1] >= outs.length) return null;
        Value v = outs[src[1]];
        return v != null && v.defined() ? v.data() : null;
    }

    /**
     * RGB(0-1) → 等色彩转化(可含叠玻璃)。
     * layers<=1 / noGlass=true / 原生失败时, 回退为单方块 matchColor。
     */
    public static MimicColorEngine.BlendResult matchBlend(double[] rgb, int layers, boolean noGlass) {
        if (noGlass || layers <= 1) {
            return new MimicColorEngine.BlendResult(matchColor(rgb), List.of());
        }
        try {
            MimicColorEngine.BlendResult result = MimicColorEngine.match(
                (float) rgb[0], (float) rgb[1], (float) rgb[2], layers);
            if (result != null && result.base != null) return result;
        } catch (Throwable ignored) {}
        return new MimicColorEngine.BlendResult(matchColor(rgb), List.of());
    }

    /** RGB(0-1) → OKLab → BlockColourMap 最近方块(失败兜底石头)。 */
    public static BlockState matchColor(double[] rgb) {
        try {
            int colorFlags = BlockColourMap.FLAG_FULL_CUBE | BlockColourMap.FLAG_NO_TILE_ENTITIES;
            double[] lab = new double[4];
            OkLabColourUtils.rgb2lab(
                (float) rgb[0] * 255.0f,
                (float) rgb[1] * 255.0f,
                (float) rgb[2] * 255.0f, lab);
            BlockState st = BlockColourMap.getNearestLab(lab[0], lab[1], lab[2], colorFlags);
            if (st != null) return st;
        } catch (Throwable ignored) {}
        return Blocks.STONE.defaultBlockState();
    }

    private static double clamp01(double v) {
        return v < 0.0 ? 0.0 : Math.min(v, 1.0);
    }
}
