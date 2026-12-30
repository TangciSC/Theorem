package com.morescript.tools.nodegraph;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.TreeMap;

import com.morescript.tools.nodegraph.RuleGraphModel.RuleGraph;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleLink;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleNode;

/**
 * 节点图自动布局(纯逻辑, 无 ImGui/MC 依赖)。
 * - 无环图: Kahn 拓扑 → 最长路径分层 → 每层按节点高度垂直居中 → 列 x 按前层最大宽度推进。
 * - 有环图/空图: 回退为按 id 排序的网格布局。
 */
public final class NodeLayout {

    private NodeLayout() {}

    /** 执行自动布局; 返回 节点 id → [x, y](左上角世界坐标)。 */
    public static Map<Integer, float[]> layeredPositions(RuleGraph graph,
                                                         Map<Integer, Float> widths,
                                                         Map<Integer, Float> heights,
                                                         float hGap, float vGap) {
        Map<Integer, float[]> out = new LinkedHashMap<>();
        if (graph == null || graph.nodes == null || graph.nodes.isEmpty()) return out;
        List<Integer> order = topologicalOrder(graph);
        if (order == null) {
            return gridPositions(graph, widths, heights, hGap, vGap);
        }

        Map<Integer, Integer> layer = new HashMap<>();
        for (int id : order) layer.put(id, 0);
        if (graph.links != null) {
            for (RuleLink l : graph.links) {
                if (!layer.containsKey(l.fromNode) || !layer.containsKey(l.toNode)) continue;
                layer.put(l.toNode, Math.max(layer.get(l.toNode), layer.get(l.fromNode) + 1));
            }
        }

        // 按层分组(层内 id 升序稳定)
        Map<Integer, List<RuleNode>> layers = new TreeMap<>();
        for (RuleNode n : graph.nodes) {
            int l = layer.getOrDefault(n.id, 0);
            layers.computeIfAbsent(l, k -> new ArrayList<>()).add(n);
        }

        float x = 0f;
        float prevMaxW = 0f;
        for (Map.Entry<Integer, List<RuleNode>> e : layers.entrySet()) {
            List<RuleNode> nodes = e.getValue();
            nodes.sort((a, b) -> Integer.compare(a.id, b.id));
            float totalH = -vGap;
            float maxW = 0f;
            for (RuleNode n : nodes) {
                totalH += heightOf(n, heights) + vGap;
                maxW = Math.max(maxW, widthOf(n, widths));
            }
            x += prevMaxW + hGap;
            float y = -totalH / 2f;
            for (RuleNode n : nodes) {
                out.put(n.id, new float[]{ x, y });
                y += heightOf(n, heights) + vGap;
            }
            prevMaxW = maxW;
        }
        return out;
    }

    private static Map<Integer, float[]> gridPositions(RuleGraph graph,
                                                       Map<Integer, Float> widths,
                                                       Map<Integer, Float> heights,
                                                       float hGap, float vGap) {
        Map<Integer, float[]> out = new LinkedHashMap<>();
        List<RuleNode> nodes = new ArrayList<>(graph.nodes);
        nodes.sort((a, b) -> Integer.compare(a.id, b.id));
        int cols = Math.max(1, (int) Math.ceil(Math.sqrt(nodes.size())));
        float maxW = 0f, maxH = 0f;
        for (RuleNode n : nodes) {
            maxW = Math.max(maxW, widthOf(n, widths));
            maxH = Math.max(maxH, heightOf(n, heights));
        }
        int i = 0;
        for (RuleNode n : nodes) {
            int col = i % cols, row = i / cols;
            out.put(n.id, new float[]{ col * (maxW + hGap), row * (maxH + vGap) });
            i++;
        }
        return out;
    }

    private static float widthOf(RuleNode n, Map<Integer, Float> widths) {
        Float w = widths.get(n.id);
        return w != null && w > 0 ? w : 180f;
    }

    private static float heightOf(RuleNode n, Map<Integer, Float> heights) {
        Float h = heights.get(n.id);
        return h != null && h > 0 ? h : 120f;
    }

    /** Kahn 拓扑(与求值器相同语义); 循环返回 null。 */
    private static List<Integer> topologicalOrder(RuleGraph graph) {
        Map<Integer, List<RuleLink>> outLinks = new HashMap<>();
        Map<Integer, Integer> inDegree = new HashMap<>();
        for (RuleNode n : graph.nodes) {
            inDegree.put(n.id, 0);
            outLinks.put(n.id, new ArrayList<>());
        }
        for (RuleLink l : graph.links) {
            if (!inDegree.containsKey(l.toNode) || !inDegree.containsKey(l.fromNode)) continue;
            outLinks.get(l.fromNode).add(l);
            inDegree.merge(l.toNode, 1, Integer::sum);
        }
        Queue<Integer> queue = new LinkedList<>();
        for (Map.Entry<Integer, Integer> e : inDegree.entrySet()) {
            if (e.getValue() == 0) queue.add(e.getKey());
        }
        List<Integer> order = new ArrayList<>();
        while (!queue.isEmpty()) {
            int id = queue.poll();
            order.add(id);
            for (RuleLink l : outLinks.get(id)) {
                int d = inDegree.merge(l.toNode, -1, Integer::sum);
                if (d == 0) queue.add(l.toNode);
            }
        }
        return order.size() == graph.nodes.size() ? order : null;
    }
}
