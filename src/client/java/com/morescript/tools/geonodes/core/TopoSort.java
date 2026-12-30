package com.morescript.tools.geonodes.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Kahn 拓扑排序（几何节点系统的**唯一一份**实现；不复用旧 RuleGraph 的重复实现）。
 * <p>边界语义：
 * <ul>
 *   <li>{@code null} 图 → 空表（无节点可排，不算环）；</li>
 *   <li>悬空连线（fromNode/toNode 指向不存在的节点）**忽略**，不参与建边；</li>
 *   <li>自连（fromNode == toNode）视为环：建一条自环边，Kahn 永远无法出队 → 判环为真
 *       （编辑器/加载期会由 {@link LinkRules#sanitize(GeoGraph)} 先删掉自连；这里对裸图仍然保守判环）；</li>
 *   <li>有环 → {@link #order(GeoGraph)} 返回 {@code null}，{@link #hasCycle(GeoGraph)} 返回 true；</li>
 *   <li>多条连线连接同一对节点（不同端口）只会重复建同向边，Kahn 计数成对增减，结果正确。</li>
 * </ul>
 * <p>排序稳定性：初始入度为 0 的节点按 {@code graph.nodes} 顺序入队；出队后邻居按连线出现顺序处理，
 * 因此同一张图每次求值的拓扑序一致（确定性承诺的一部分）。
 * <p>注意：本类只依赖节点 id，不查 {@link GeoNodeRegistry}；端口/类型校验由
 * {@link LinkRules} 与 {@link GeoEvaluator} 负责，避免纯拓扑逻辑与注册表耦合。
 */
public final class TopoSort {

    private TopoSort() {}

    /**
     * 返回拓扑序节点列表；有环返回 {@code null}。
     * <p>返回的列表是只读快照，元素为图中原节点对象（求值器只读访问）。
     */
    public static List<GeoNode> order(GeoGraph graph) {
        if (graph == null) return List.of();

        // 按 id 建立节点表（重复 id 只保留第一个；正常图不会有重复 id，加载器也会去重）。
        Map<Integer, GeoNode> byId = new LinkedHashMap<>();
        for (GeoNode n : graph.nodes) {
            if (n != null && !byId.containsKey(n.id)) byId.put(n.id, n);
        }
        if (byId.isEmpty()) return List.of();

        Map<Integer, Integer> indegree = new HashMap<>(byId.size() * 2);
        for (Integer id : byId.keySet()) indegree.put(id, 0);
        Map<Integer, List<Integer>> adjacency = new HashMap<>(byId.size() * 2);

        for (GeoLink l : graph.links) {
            if (l == null) continue;
            // 悬空连线：端点节点不存在 → 忽略（端口校验不在此处做）
            if (!byId.containsKey(l.fromNode) || !byId.containsKey(l.toNode)) continue;
            adjacency.computeIfAbsent(l.fromNode, k -> new ArrayList<>(2)).add(l.toNode);
            indegree.merge(l.toNode, 1, Integer::sum);
        }

        Deque<Integer> ready = new ArrayDeque<>();
        for (Integer id : byId.keySet()) {
            if (indegree.get(id) == 0) ready.addLast(id);
        }

        List<GeoNode> out = new ArrayList<>(byId.size());
        while (!ready.isEmpty()) {
            int id = ready.pollFirst();
            out.add(byId.get(id));
            List<Integer> next = adjacency.get(id);
            if (next == null) continue;
            for (int to : next) {
                int left = indegree.merge(to, -1, Integer::sum);
                if (left == 0) ready.addLast(to);
            }
        }

        // 未能全部出队 = 存在环（含自环）
        return out.size() == byId.size() ? List.copyOf(out) : null;
    }

    /** 图中是否存在环（等价于 order(graph) == null）。 */
    public static boolean hasCycle(GeoGraph graph) {
        return order(graph) == null;
    }
}
