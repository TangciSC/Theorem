package com.morescript.tools.geonodes.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 连线规则（编辑器与求值器**共用**一份判定，杜绝 UI 允许连、求值器却不认的口径漂移）。
 *
 * <h2>类型兼容（Blender 语义的 MVP 子集）</h2>
 * <ul>
 *   <li>同类型：允许；</li>
 *   <li>{@code FLOAT ↔ INT}：允许（数值取整/化浮）；</li>
 *   <li>{@code VECTOR → FLOAT/INT}：允许（编辑器语义取平均；实际转换由节点端的
 *       {@link ExecContext} 助手完成，求值器只透传上游 SocketValue）；</li>
 *   <li>{@code FLOAT/INT → VECTOR}：允许（标量广播成三分量，Blender 隐式转换；如 scene_time →
 *       Transform 的 translation），转换由节点端 {@link ExecContext} 助手完成；</li>
 *   <li><b>{@code COLOR ↔ VECTOR}</b>：双向允许（Blender 隐式转换：Color→Vector 取 RGB、丢弃 Alpha；
 *       Vector→Color 取 XYZ + Alpha=1）。这是截图示例「颜色渐变.颜色 → 实例化于点.缩放」能连通的关键；</li>
 *   <li>{@code COLOR → FLOAT/INT}：允许（按 Rec.709 亮度转灰度）；{@code FLOAT/INT → COLOR}：允许（灰度三通道）；</li>
 *   <li>{@code BOOL}、GEOMETRY、STRING、MENU：仅同类型允许；</li>
 *   <li>其余组合一律拒绝（如 GEOMETRY→FLOAT）。</li>
 * </ul>
 *
 * <h2>sanitize 语义（加载/求值前清理）</h2>
 * <ol>
 *   <li>端点节点不存在 / 端口 id 为 null → 悬空，删除；</li>
 *   <li>fromPortId 不是该节点的**输出**端口、toPortId 不是**输入**端口 → 悬空，删除；</li>
 *   <li>自连（fromNode == toNode）→ 删除；</li>
 *   <li>完全重复的连线（四个端点字段全同）→ 删除；</li>
 *   <li>类型不兼容（{@link #canConnect}）→ 删除；</li>
 *   <li>单输入端口（multiInput=false）被多条连线占用 → 只保留第一条，其余删除；</li>
 *   <li><b>未知节点类型</b>（注册表里不存在）→ 无法校验端口，**保留其相关连线**，
 *       否则编辑器保存一次就会丢掉未来版本节点的连接（数据丢失比多一条无效连线更糟）。</li>
 * </ol>
 * 删除是在原 {@link GeoGraph} 上就地做的（调用方持有同一对象）；返回值为技术性提示串
 * （英文、非 UI 文案，空串=没有删除任何连线），供加载器/求值器打日志用。
 */
public final class LinkRules {

    private LinkRules() {}

    /** socket 类型兼容判定：编辑器建线前调用；求值器/加载清理复用同一口径。 */
    public static boolean canConnect(SocketType from, SocketType to) {
        if (from == null || to == null) return false;
        if (from == to) return true;
        return switch (from) {
            case FLOAT -> to == SocketType.INT || to == SocketType.VECTOR || to == SocketType.COLOR;
            case INT -> to == SocketType.FLOAT || to == SocketType.VECTOR || to == SocketType.COLOR;
            case VECTOR -> to == SocketType.FLOAT || to == SocketType.INT || to == SocketType.COLOR;
            // Color→Vector 取 RGB（截图示例：颜色渐变.颜色 → 实例化于点.缩放）；
            // Color→Float/Int 按亮度；其余类型仅同类。
            case COLOR -> to == SocketType.VECTOR || to == SocketType.FLOAT || to == SocketType.INT;
            default -> false;
        };
    }

    /** 清理非法连线（使用全局注册表 {@link GeoNodeRegistry#defOf(String)}）。 */
    public static String sanitize(GeoGraph graph) {
        return sanitize(graph, GeoNodeRegistry::defOf);
    }

    /**
     * 清理非法连线（指定类型解析器）。
     *
     * @param graph     就地清理的图（null 直接返回空串）
     * @param defSource 类型解析器；null 回退全局注册表。自检/单元测试可注入临时 NodeDef 表。
     * @return 技术性提示串（空串=无需清理）
     */
    public static String sanitize(GeoGraph graph, Function<String, NodeDef> defSource) {
        if (graph == null) return "";
        Function<String, NodeDef> source = defSource == null ? GeoNodeRegistry::defOf : defSource;

        // 节点 id → 节点 / 定义（重复 id 只保留第一个）
        Map<Integer, GeoNode> nodes = new LinkedHashMap<>();
        for (GeoNode n : graph.nodes) {
            if (n != null) nodes.putIfAbsent(n.id, n);
        }
        Map<Integer, NodeDef> defs = new HashMap<>();
        for (GeoNode n : nodes.values()) defs.put(n.id, source.apply(n.typeId));

        int dangling = 0, self = 0, typeMismatch = 0, duplicate = 0;
        List<GeoLink> kept = new ArrayList<>(graph.links.size());
        Set<String> seenEndpoints = new HashSet<>();     // 完全重复连线
        Set<String> occupiedSingleInputs = new HashSet<>(); // 单输入端口占用槽

        for (GeoLink l : graph.links) {
            if (l == null) {
                dangling++;
                continue;
            }
            GeoNode fromNode = nodes.get(l.fromNode);
            GeoNode toNode = nodes.get(l.toNode);
            if (fromNode == null || toNode == null || l.fromPortId == null || l.toPortId == null) {
                dangling++;
                continue;
            }
            if (l.fromNode == l.toNode) {
                self++;
                continue;
            }
            String endpointKey = l.fromNode + "|" + l.fromPortId + "|" + l.toNode + "|" + l.toPortId;
            if (!seenEndpoints.add(endpointKey)) {
                duplicate++;
                continue;
            }

            NodeDef fromDef = defs.get(fromNode.id);
            NodeDef toDef = defs.get(toNode.id);
            boolean fromUnknown = isUnknown(fromDef);
            boolean toUnknown = isUnknown(toDef);

            int outIndex = -1;
            if (!fromUnknown) {
                outIndex = fromDef.outputIndex(l.fromPortId);
                if (outIndex < 0) {
                    dangling++;
                    continue;
                }
            }
            int inIndex = -1;
            if (!toUnknown) {
                inIndex = toDef.inputIndex(l.toPortId);
                if (inIndex < 0) {
                    dangling++;
                    continue;
                }
            }

            if (!fromUnknown && !toUnknown) {
                PortDef outPort = fromDef.outputs().get(outIndex);
                PortDef inPort = toDef.inputs().get(inIndex);
                if (!canConnect(outPort.type(), inPort.type())) {
                    typeMismatch++;
                    continue;
                }
                if (!inPort.multiInput()) {
                    String slot = l.toNode + "|" + l.toPortId;
                    if (!occupiedSingleInputs.add(slot)) {
                        duplicate++;
                        continue;
                    }
                }
            }

            kept.add(l);
        }

        int removed = dangling + self + typeMismatch + duplicate;
        if (removed == 0) return "";
        graph.links.clear();
        graph.links.addAll(kept);
        return "removed " + removed + " invalid link(s) [dangling=" + dangling
                + ", self=" + self + ", type=" + typeMismatch + ", duplicate=" + duplicate + "]";
    }

    /** 未知节点类型：注册表占位 UNKNOWN / null / id 为 "unknown"。这类节点无法做端口校验。 */
    public static boolean isUnknown(NodeDef def) {
        return def == null || def == GeoNodeRegistry.UNKNOWN || "unknown".equals(def.id());
    }
}
