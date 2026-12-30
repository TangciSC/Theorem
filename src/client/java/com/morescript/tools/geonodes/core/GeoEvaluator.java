package com.morescript.tools.geonodes.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 几何图求值器（架构 §5 执行模型）：
 * <ol>
 *   <li>清理非法连线：{@link LinkRules#sanitize}（与编辑器同一口径；未知类型节点的连线保留）；</li>
 *   <li>{@link TopoSort} 拓扑排序；有环 → {@code valid=false, reason="geonodes.error.cycle"}；</li>
 *   <li>按拓扑序逐个节点装配输入并执行：
 *     <ul>
 *       <li>已连接 → 取上游节点输出对应的 {@link SocketValue}（可跨类型透传：FLOAT↔INT、VECTOR→FLOAT/INT 由
 *           节点端 {@link ExecContext} 助手归一化）；</li>
 *       <li>未连接 → 先读 {@code node.props[端口id]}（inline 控件的 propKey == 端口 id），
 *           再回退端口控件默认值 / 端口默认值，最后回退类型空值。FIELD 端口同样回填**常量**单值；</li>
 *       <li>multiInput → 收集全部上游输出（保持 graph.links 中的连线顺序）为
 *           {@link SocketValue#ofMulti(List)}；</li>
 *       <li>未知节点类型（{@link GeoNodeRegistry#UNKNOWN}）→ 告警
 *           {@code geonodes.error.unknown_node} 并跳过（下游按未连接处理）；</li>
 *       <li>节点执行抛异常 → 告警 {@code geonodes.error.node_exception}（带 nodeId），
 *           该节点输出空默认值，整图继续；</li>
 *       <li>{@code exec == null}（如 viewer）→ 输出端口数量的空默认值。</li>
 *     </ul>
 *   </li>
 *   <li>输出定位：优先取 {@link NodeOptions#OUTPUT} 节点（拓扑序第一个）第一个 GEOMETRY 输入的上游几何；
 *       图中没有 OUTPUT 节点时取**拓扑序最后一个**带 GEOMETRY 输出的节点；都没有 →
 *       {@code valid=false, reason="geonodes.error.no_output"}；</li>
 *   <li>返回带警告、耗时、各节点输出快照的 {@link EvalResult}。</li>
 * </ol>
 * <p>线程约定：与 {@link GeoGraph} 一致——求值期会就地清理非法连线，调用方需保证没有别的线程同时改图
 * （编辑器单线程渲染，缓存层 {@link GeoCache} 用 synchronized 串行化）。
 */
public final class GeoEvaluator {

    /** 类型解析：默认 {@link GeoNodeRegistry#defOf(String)}；测试可注入临时注册表。 */
    private final Function<String, NodeDef> defSource;

    public GeoEvaluator() {
        this(GeoNodeRegistry::defOf);
    }

    /**
     * 注入式类型解析（自检/单元测试用；生产路径用无参构造器，行为不变）。
     *
     * @param defSource typeId → NodeDef；null 回退全局注册表
     */
    public GeoEvaluator(Function<String, NodeDef> defSource) {
        this.defSource = defSource == null ? GeoNodeRegistry::defOf : defSource;
    }

    /** 求值入口（契约签名保持不变）。 */
    public EvalResult evaluate(GeoGraph graph, FrameContext frame) {
        long startNanos = System.nanoTime();
        if (graph == null) {
            return new EvalResult(false, "geonodes.error.no_output", GeometrySet.empty(), -1,
                    Map.of(), List.of(), System.nanoTime() - startNanos);
        }
        FrameContext fc = frame == null ? FrameContext.of(0, 20) : frame;
        ExecContext ctx = new ExecContext(fc);

        // 1) 非法连线清理（unknown 类型的连线保留，见 LinkRules 注释）
        LinkRules.sanitize(graph, defSource);

        // 2) 拓扑排序：有环即失败（不执行任何节点）
        List<GeoNode> order = TopoSort.order(graph);
        if (order == null) {
            return new EvalResult(false, "geonodes.error.cycle", GeometrySet.empty(), -1,
                    Map.of(), List.copyOf(ctx.warnings()), System.nanoTime() - startNanos);
        }

        // 3) 按拓扑序执行；nodeDefs 供上游端口 id→下标解析
        Map<Integer, SocketValue[]> nodeOutputs = new LinkedHashMap<>();
        Map<Integer, NodeDef> nodeDefs = new HashMap<>();
        for (GeoNode node : order) {
            NodeDef def = defSource.apply(node.typeId);
            nodeDefs.put(node.id, def);
            if (LinkRules.isUnknown(def)) {
                // 未知类型：跳过执行（下游把该连线视作"无上游输出"→回退默认值）。
                // 文案参数对齐 i18n "geonodes.error.unknown_node"（"Unknown node type skipped: %s"）。
                ctx.warn(node, "geonodes.error.unknown_node", node.typeId == null ? "unknown" : node.typeId);
                continue;
            }
            SocketValue[] ins = buildInputs(graph, node, def, nodeOutputs, nodeDefs);
            nodeOutputs.put(node.id, executeNode(ctx, node, def, ins));
        }

        // 快照：编辑器只读；LinkedHashMap 保留拓扑顺序便于调试/展示
        Map<Integer, SocketValue[]> snapshot = Collections.unmodifiableMap(new LinkedHashMap<>(nodeOutputs));

        // 4) 输出定位
        OutputPick pick = pickOutput(graph, order, nodeDefs, nodeOutputs);
        if (pick == null) {
            return new EvalResult(false, "geonodes.error.no_output", GeometrySet.empty(), -1,
                    snapshot, List.copyOf(ctx.warnings()), System.nanoTime() - startNanos);
        }
        return new EvalResult(true, null, pick.geometry, pick.nodeId, snapshot,
                List.copyOf(ctx.warnings()), System.nanoTime() - startNanos);
    }

    // ------------------------------------------------------------------
    // 输入装配
    // ------------------------------------------------------------------

    private SocketValue[] buildInputs(GeoGraph graph, GeoNode node, NodeDef def,
                                      Map<Integer, SocketValue[]> nodeOutputs,
                                      Map<Integer, NodeDef> nodeDefs) {
        List<PortDef> ports = def.inputs();
        SocketValue[] ins = new SocketValue[ports.size()];
        for (int i = 0; i < ports.size(); i++) {
            PortDef port = ports.get(i);
            List<GeoLink> links = graph.linksInto(node.id, port.id());
            if (port.multiInput()) {
                List<SocketValue> values = new ArrayList<>(links.size());
                for (GeoLink link : links) {
                    SocketValue v = upstreamValue(link, nodeOutputs, nodeDefs);
                    if (v != null) values.add(v);
                }
                ins[i] = SocketValue.ofMulti(values);
            } else {
                // 单输入端口：取最后一条能解析出上游值的连线（sanitize 后至多一条；
                // 保留"最后"= 编辑器最近一次连接优先，语义更贴近用户预期）
                SocketValue upstream = null;
                for (int k = links.size() - 1; k >= 0; k--) {
                    upstream = upstreamValue(links.get(k), nodeOutputs, nodeDefs);
                    if (upstream != null) break;
                }
                ins[i] = upstream != null ? upstream : defaultInput(node, port);
            }
        }
        return ins;
    }

    /** 解析一条连线的上游输出值；上游被跳过/未执行/端口不存在 → null。 */
    private static SocketValue upstreamValue(GeoLink link, Map<Integer, SocketValue[]> nodeOutputs,
                                             Map<Integer, NodeDef> nodeDefs) {
        if (link == null) return null;
        SocketValue[] outs = nodeOutputs.get(link.fromNode);
        NodeDef fromDef = nodeDefs.get(link.fromNode);
        if (outs == null || fromDef == null || LinkRules.isUnknown(fromDef)) return null;
        int outIndex = fromDef.outputIndex(link.fromPortId);
        if (outIndex < 0 || outIndex >= outs.length) return null;
        return outs[outIndex];
    }

    /**
     * 未连接端口的取值：props 当前值 → 端口 inline 控件默认值 → PortDef.defaultValue → 类型空值。
     * <p>inline 控件约定 {@code propKey == port.id}（架构 §4.5），所以 props 键就是端口 id。
     * <p>FIELD 端口：若 PortDef.defaultValue 是 {@link Field}（隐式字段，如位置/编号），
     * 未连接时直接作为默认字段（Blender Generated 坐标语义）；否则回填常量默认值。
     */
    private static SocketValue defaultInput(GeoNode node, PortDef port) {
        SocketType type = port.type();
        Object propValue = node.props.get(port.id());
        SocketValue v = propValue == null ? null : dataToSocket(type, propValue);
        if (v != null) return v;

        Object portDefault = null;
        if (port.inlineWidget() != null && port.inlineWidget().defaultValue() != null) {
            portDefault = port.inlineWidget().defaultValue();
        } else if (port.defaultValue() != null) {
            portDefault = port.defaultValue();
        }
        // 隐式字段默认值（未连接 = 位置/编号等上下文相关字段）
        if (portDefault instanceof Field implicitField && port.structure() == StructureType.FIELD) {
            return SocketValue.ofField(type, implicitField);
        }
        SocketValue dv = portDefault == null ? null : dataToSocket(type, portDefault);
        return dv != null ? dv : SocketValue.ofEmpty(type);
    }

    // ------------------------------------------------------------------
    // 节点执行
    // ------------------------------------------------------------------

    private static SocketValue[] executeNode(ExecContext ctx, GeoNode node, NodeDef def, SocketValue[] ins) {
        try {
            if (def.exec() == null) return emptyOutputs(def);
            SocketValue[] outs = def.exec().exec(ctx, node, ins);
            if (outs == null) return emptyOutputs(def);
            if (outs.length != def.outputs().size()) {
                // 节点实现数量不符：保留能对上的部分，其余补空默认值（不让一个疏忽拖垮整图）
                ctx.warn(node, "geonodes.error.node_exception", node.typeId,
                        "expected " + def.outputs().size() + " outputs, got " + outs.length);
                SocketValue[] fixed = emptyOutputs(def);
                System.arraycopy(outs, 0, fixed, 0, Math.min(outs.length, fixed.length));
                return fixed;
            }
            return outs;
        } catch (RuntimeException e) {
            // 节点内部异常：告警 + 空默认输出，整图继续求值（架构 §4.3 不定义 fail 值）。
            // 文案参数对齐 i18n "geonodes.error.node_exception"（"Node '%s' failed: %s"）：
            // 第一个 %s = 节点类型 id（nodeId 本来就在 EvalWarning.nodeId 里），第二个 %s = 异常摘要。
            ctx.warn(node, "geonodes.error.node_exception", node.typeId,
                    e.getClass().getSimpleName() + ": " + e.getMessage());
            return emptyOutputs(def);
        }
    }

    private static SocketValue[] emptyOutputs(NodeDef def) {
        List<PortDef> outs = def.outputs();
        SocketValue[] arr = new SocketValue[outs.size()];
        for (int i = 0; i < outs.size(); i++) arr[i] = SocketValue.ofEmpty(outs.get(i).type());
        return arr;
    }

    // ------------------------------------------------------------------
    // 输出定位
    // ------------------------------------------------------------------

    private record OutputPick(GeometrySet geometry, int nodeId) {}

    private static OutputPick pickOutput(GeoGraph graph, List<GeoNode> order,
                                         Map<Integer, NodeDef> nodeDefs,
                                         Map<Integer, SocketValue[]> nodeOutputs) {
        // 4a) 优先：拓扑序第一个 OUTPUT 节点（viewer）的第一个 GEOMETRY 输入
        for (GeoNode node : order) {
            NodeDef def = nodeDefs.get(node.id);
            if (LinkRules.isUnknown(def) || !def.has(NodeOptions.OUTPUT)) continue;
            int geoIn = firstGeometryInputIndex(def);
            if (geoIn < 0) return null;
            PortDef port = def.inputs().get(geoIn);
            List<GeoLink> links = graph.linksInto(node.id, port.id());
            for (int k = links.size() - 1; k >= 0; k--) {
                SocketValue v = upstreamValue(links.get(k), nodeOutputs, nodeDefs);
                GeometrySet g = asSingleGeometry(v);
                if (g != null) return new OutputPick(g, node.id);
            }
            // OUTPUT 节点存在但几何输入未连接/上游无值 → 合法空输出（用户刚加预览器还没接线，
            // 这属于"空几何"而非图错误；编辑器状态栏显示空统计即可，不标红 invalid）。
            return new OutputPick(GeometrySet.empty(), node.id);
        }

        // 4b) 无 OUTPUT 节点：取拓扑序最后一个带 GEOMETRY 输出且有输出值的节点
        for (int i = order.size() - 1; i >= 0; i--) {
            GeoNode node = order.get(i);
            NodeDef def = nodeDefs.get(node.id);
            if (LinkRules.isUnknown(def)) continue;
            SocketValue[] outs = nodeOutputs.get(node.id);
            if (outs == null) continue;
            for (int p = 0; p < def.outputs().size(); p++) {
                PortDef port = def.outputs().get(p);
                if (port.type() != SocketType.GEOMETRY || p >= outs.length) continue;
                GeometrySet g = asSingleGeometry(outs[p]);
                if (g != null) return new OutputPick(g, node.id);
            }
        }
        return null;
    }

    /** 上游值 → 单一 GeometrySet；MULTI 取第一个非空分量；非几何返回 null。 */
    private static GeometrySet asSingleGeometry(SocketValue v) {
        if (v == null || v.type() != SocketType.GEOMETRY) return null;
        if (v.isMulti()) {
            List<SocketValue> parts = v.asMulti();
            for (SocketValue part : parts) {
                GeometrySet g = asSingleGeometry(part);
                if (g != null && !g.isEmpty()) return g;
            }
            return parts.isEmpty() ? GeometrySet.empty() : null;
        }
        return v.asGeometry();
    }

    private static int firstGeometryInputIndex(NodeDef def) {
        for (int i = 0; i < def.inputs().size(); i++) {
            if (def.inputs().get(i).type() == SocketType.GEOMETRY) return i;
        }
        return -1;
    }

    // ------------------------------------------------------------------
    // props 值 → SocketValue（Gson 读出的 Double/List 与编辑器写入的 Float/float[] 都要兼容）
    // ------------------------------------------------------------------

    /** 把 props 里的原始值按目标 socket 类型归一化；无法归一化返回 null（调用方回退默认值）。 */
    static SocketValue dataToSocket(SocketType type, Object value) {
        if (type == null || value == null) return null;
        return switch (type) {
            case FLOAT -> value instanceof Number n ? SocketValue.ofFloat(n.floatValue())
                    : value instanceof Boolean b ? SocketValue.ofFloat(b ? 1f : 0f) : null;
            case INT -> value instanceof Number n ? SocketValue.ofInt(n.intValue())
                    : value instanceof Boolean b ? SocketValue.ofInt(b ? 1 : 0) : null;
            case BOOL -> value instanceof Boolean b ? SocketValue.ofBool(b)
                    : value instanceof Number n ? SocketValue.ofBool(n.floatValue() != 0f) : null;
            case VECTOR -> {
                float[] a = toFloatArray(value, 3);
                yield a == null ? null : SocketValue.ofVec3(a);
            }
            case COLOR -> {
                float[] a = toFloatArray(value, 4);
                yield a == null ? null : SocketValue.ofColor(a[0], a[1], a[2], a[3]);
            }
            case STRING -> SocketValue.ofString(String.valueOf(value));
            case MENU -> SocketValue.ofMenu(String.valueOf(value));
            case GEOMETRY -> value instanceof GeometrySet g ? SocketValue.ofGeometry(g) : null;
        };
    }

    /** 归一化为 float[len]：标量广播（COLOR 的 alpha 补 1）；无法转换返回 null。 */
    static float[] toFloatArray(Object value, int len) {
        float[] src = null;
        if (value instanceof float[] f) {
            src = f.clone();
        } else if (value instanceof double[] d) {
            src = new float[d.length];
            for (int i = 0; i < d.length; i++) src[i] = (float) d[i];
        } else if (value instanceof int[] ia) {
            src = new float[ia.length];
            for (int i = 0; i < ia.length; i++) src[i] = ia[i];
        } else if (value instanceof List<?> list) {
            src = new float[list.size()];
            for (int i = 0; i < list.size(); i++) {
                Object o = list.get(i);
                if (!(o instanceof Number n)) return null;
                src[i] = n.floatValue();
            }
        } else if (value instanceof Number n) {
            float f = n.floatValue();
            float[] out = new float[len];
            java.util.Arrays.fill(out, f);
            if (len == 4) out[3] = 1f; // 标量 → COLOR 时 alpha=1
            return out;
        }
        if (src == null || src.length < len) return null;
        if (src.length == len) return src;
        return java.util.Arrays.copyOf(src, len);
    }
}
