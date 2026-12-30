package com.morescript.tools.nodegraph;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.stream.IntStream;

import com.morescript.tools.nodegraph.RuleGraphModel.EvalFn;
import com.morescript.tools.nodegraph.RuleGraphModel.Field;
import com.morescript.tools.nodegraph.RuleGraphModel.NodeTypeDef;
import com.morescript.tools.nodegraph.RuleGraphModel.PortDef;
import com.morescript.tools.nodegraph.RuleGraphModel.PortType;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleGraph;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleLink;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleNode;
import com.morescript.tools.nodegraph.RuleGraphModel.Value;
import com.morescript.tools.nodegraph.RuleGraphModel.WidgetSpec;

/**
 * 节点图求值器(纯逻辑, 可独立测试)。
 *
 * 双路径:
 * - evaluate(标量路径): 全常量输入立即求值; 输入含字段(Field)时节点输出字段引用(字段感知, Blender 语义)。
 * - evaluateForElement(字段路径): 在元素域(像素/体素)逐元素执行整图 —— 字段引用在元素上下文
 *   解析为上游该元素的值, position 节点输出元素坐标。消费端(预览/体素放置)调用。
 *
 * 拓扑排序框架(Kahn, 循环检测) + 多输入聚合(NUMBER 求和/VECTOR 逐分量) + 端口可用性过滤。
 */
public final class RuleEvaluator {

    /** 纹理类节点(Blender: 未连接 Vector 坐标端口时默认使用 Generated 元素坐标, 输出始终为逐点字段)。 */
    private static final Set<String> COORD_DEFAULT_TYPES = Set.of(
        "perlin_noise", "voronoi_noise", "white_noise", "gabor_noise", "wave",
        "checker", "gradient", "magic", "brick",
        // 以下三类同样"自带坐标系"，未连接输入时应默认作用在元素坐标上，否则用户必须先接
        // 一个 position 才能用（少了这个，缩放/旋转会全部作用在零向量上而失效）：
        "mapping",        // 坐标域变换
        "simplex_noise",  // 噪声场（与 perlin_noise 同类，参数几乎相同）
        "warp_noise",    // 用噪声推扭坐标 —— 本质就是坐标变换
        "curl_noise",     // 方向场，同样以坐标为输入
        "flow_field_noise");  // 流场（LIC 流线）：沿坐标采样速度场积分，同样自带坐标系

    /** 元素坐标字段哨兵(标量路径下标记纹理节点输出依赖元素坐标, 消费端逐元素执行)。 */
    private static final RuleGraphModel.Field ELEMENT_COORD_FIELD =
        new RuleGraphModel.Field(-1, -1);

    /**
     * `time` 节点取值。端口顺序**必须与注册表 NODE_TYPES 中 time 条目的 outputs 声明一致**：
     * 0=fac, 1=sin, 2=cos, 3=saw, 4=tri, 5=tick, 6=frame, 7=seconds。
     *
     * <p>实际计算全部委托给 {@link TimeSignals} —— 与注册表里那条防御性 eval lambda 共用同一份实现，
     * 避免两处漂移。
     *
     * <p>输出全部是常量(与元素坐标无关)，因此 `time` 节点**不是字段节点**：
     * 标量路径与元素路径得到同一个值，预览也能走 scalarFlatPreview 平色路径。
     */
    private static Value[] timeValues(RuleNode n) {
        double period = RuleGraphModel.floatProp(n, "period_val", TimeSignals.DEFAULT_PERIOD);
        double phase = RuleGraphModel.floatProp(n, "phase_val", 0.0);
        TimeSignals.Values v = TimeSignals.computeNow(period, phase);
        return new Value[]{
            Value.ok(PortType.NUMBER, v.fac()),
            Value.ok(PortType.NUMBER, v.sin()),
            Value.ok(PortType.NUMBER, v.cos()),
            Value.ok(PortType.NUMBER, v.saw()),
            Value.ok(PortType.NUMBER, v.tri()),
            Value.ok(PortType.NUMBER, v.tick()),
            Value.ok(PortType.NUMBER, v.frame()),
            Value.ok(PortType.NUMBER, v.seconds()),
        };
    }

    /**
     * 求值结果(有效性/失败原因/预览节点输入快照/输出为字段的节点集合/各节点标量输出)。
     *
     * <p>`nodeOutputs` 供预览侧使用：**非字段节点**的输出是常量，无需逐元素网格即可生成预览；
     * 有了它，常量图（const→math→color_ramp 这类完全不含字段的图）就不必再跑 128² 整图网格
     * （实测那种图跑网格要 39.5~59.2ms/75MB，而标量求值只要 0.003~0.006ms）。
     *
     * <p>语义注意：标量路径**跳过无下游连线的节点**（`execNode` 的 used 判断返回 undef），
     * 所以 `nodeOutputs` 里可能缺少孤立节点 —— 调用方必须容忍缺失。
     */
    public record EvalResult(boolean valid, String reason,
                             Map<Integer, double[]> nodeInputs, Set<Integer> fieldNodes,
                             Map<Integer, RuleGraphModel.Value[]> nodeOutputs) {
        public EvalResult(boolean valid, String reason) {
            this(valid, reason, new HashMap<>(), new HashSet<>(), new HashMap<>());
        }
    }

    /** 拓扑排序(Kahn)。返回节点执行序; 存在循环返回 null。 */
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

    /**
     * 求值节点图(标量路径 + 字段感知)。
     * 输入含字段时节点输出字段引用(不在本路径求值, 由消费端逐元素执行)。
     *
     * <p>等价于 {@code evaluate(graph, null)}：不注入体素状态缓冲。
     */
    public static EvalResult evaluate(RuleGraph graph) {
        return evaluate(graph, null);
    }

    /**
     * 求值节点图(标量路径 + 字段感知)，可注入体素状态缓冲。
     *
     * @param field 阶段 2 的体素状态；阶段 1 / 无仿真的场景传 {@code null}（节点必须能容忍）
     */
    public static EvalResult evaluate(RuleGraph graph, VoxelField field) {
        if (graph == null || graph.nodes.isEmpty()) {
            return new EvalResult(false, "节点图为空");
        }
        List<Integer> order = topologicalOrder(graph);
        if (order == null) {
            return new EvalResult(false, "节点图存在循环");
        }

        Map<Integer, RuleNode> byId = new HashMap<>();
        for (RuleNode n : graph.nodes) byId.put(n.id, n);
        Map<Integer, Value[]> values = new HashMap<>();
        Map<Integer, double[]> nodeInputs = new HashMap<>();
        Set<Integer> fieldNodes = new HashSet<>();
        boolean anyFailed = false;
        String finalReason = null;

        for (int id : order) {
            RuleNode n = byId.get(id);
            NodeTypeDef d = RuleGraphModel.defOf(n.type);
            Value[] ins = buildInputs(n, d, values, graph.links, null, field);
            for (int i = 0; i < ins.length; i++) {
                if (ins[i] == null) ins[i] = Value.undef();
            }
            // 带预览的节点: 收集端口输入快照(未连接/字段端口 = NaN, 预览内回退默认)
            if (d.preview() != null) {
                int slots = 0;
                for (PortDef p : d.inputs()) slots += p.type() == PortType.VECTOR ? 3 : 1;
                double[] snap = new double[slots];
                int s = 0;
                for (int i = 0; i < ins.length; i++) {
                    Value v = ins[i];
                    boolean vecPort = d.inputs().get(i).type() == PortType.VECTOR;
                    if (v != null && v.defined() && v.data() instanceof double[] vec && vecPort) {
                        System.arraycopy(vec, 0, snap, s, 3);
                        s += 3;
                    } else if (v != null && v.defined() && v.data() instanceof Number num && vecPort) {
                        double dv = num.doubleValue();
                        snap[s] = dv; snap[s + 1] = dv; snap[s + 2] = dv;
                        s += 3;
                    } else if (v != null && v.defined() && v.data() instanceof Number num && !vecPort) {
                        snap[s] = num.doubleValue();
                        s += 1;
                    } else {
                        if (vecPort) {
                            snap[s] = Double.NaN; snap[s + 1] = Double.NaN; snap[s + 2] = Double.NaN;
                            s += 3;
                        } else {
                            snap[s] = Double.NaN;
                            s += 1;
                        }
                    }
                }
                nodeInputs.put(n.id, snap);
            }
            Value[] outs;
            if ("time".equals(n.type)) {
                // 时间输入节点: 输出当前时间派生量(常量, 与元素坐标无关)
                outs = timeValues(n);
            } else {
                outs = execNode(n, d, ins, values, graph.links, false);
            }
            values.put(n.id, outs);
            // 字段感知: 输出为字段引用 → 记录(消费端逐元素执行)
            for (Value out : outs) {
                if (out.defined() && out.data() instanceof Field) {
                    fieldNodes.add(n.id);
                }
            }
            for (Value out : outs) {
                if (out.defined() && out.type() == PortType.BOOL && !Boolean.TRUE.equals(out.data())) {
                    anyFailed = true;
                    if (out.reason() != null) finalReason = out.reason();
                }
            }
        }

        return anyFailed
            ? new EvalResult(false, finalReason != null ? finalReason : "节点求值失败", nodeInputs, fieldNodes, values)
            : new EvalResult(true, null, nodeInputs, fieldNodes, values);
    }

    /**
     * 逐元素求值(字段语义): 在元素坐标 pos(如预览像素/体素格点)下执行整图。
     * position 节点输出 = 元素坐标; 字段引用在元素上下文解析为上游该元素的值。
     * 返回每节点输出值表(消费端取目标节点输出)。
     */
    public static Map<Integer, Value[]> evaluateForElement(RuleGraph graph, double[] pos) {
        return evaluateForElement(graph, pos, null);
    }

    /** 逐元素求值的可注入状态重载，见 {@link #evaluateForElement(RuleGraph, double[])}。 */
    public static Map<Integer, Value[]> evaluateForElement(RuleGraph graph, double[] pos, VoxelField field) {
        if (graph == null || graph.nodes.isEmpty()) return new HashMap<>();
        List<Integer> order = topologicalOrder(graph);
        if (order == null) return new HashMap<>();
        Map<Integer, RuleNode> byId = new HashMap<>();
        for (RuleNode n : graph.nodes) byId.put(n.id, n);
        return evaluateForElementInner(graph, byId, order, pos, field);
    }

    /**
     * 批量网格求值(字段预览/体素放置): 一次拓扑排序 + byId 构建, 逐元素并行, 避免每像素重复建图。
     *
     * <p><b>坐标系 = Minecraft 语义（X 东西 / Y 高度 / Z 南北）</b>。
     * 元素坐标构造为 {@code (xs[x], ySlice, xs[y])} —— 二维网格铺在 **XZ 水平面**上,
     * Y 取固定切片值。这与 3D 放置路径
     * ({@code NodeGraphBrush} 的 HEIGHT 模式: {@code samples = (sx, sz, 0.5)}) 一致。
     *
     * <p><b>历史</b>：这里原先是 {@code (xs[x], xs[y], z)} —— 二维网格铺在 XY 上、第三维固定。
     * 那是 Blender 的 Z-up 习惯，与 MC 的 Y-up 冲突：同一个 {@code mapping} 节点
     * 在预览与放置两条路径上作用在不同的轴上，用户看到的预览效果与放置结果不一致。
     * 现已统一到 MC：**第三维参数是 Y（高度）切片，不是 Z**。
     *
     * @param graph 图
     * @param size  网格边长
     * @param xs    每个格子对应的一维坐标（同时用作世界 X 与世界 Z）
     * @param ySlice Y（高度）方向的固定切片值；高度图预览取 0.5
     * @return size² 个元素的求值结果
     */
    public static Map<Integer, Value[]>[] evaluateGrid(RuleGraph graph, int size, double[] xs, double ySlice) {
        return evaluateGrid(graph, size, xs, ySlice, null);
    }

    /** 网格求值的可注入状态重载，见 {@link #evaluateGrid(RuleGraph, int, double[], double)}。 */
    public static Map<Integer, Value[]>[] evaluateGrid(RuleGraph graph, int size, double[] xs, double ySlice,
                                                       VoxelField field) {
        if (graph == null || graph.nodes.isEmpty()) return null;
        List<Integer> order = topologicalOrder(graph);
        if (order == null) return null;
        Map<Integer, RuleNode> byId = new HashMap<>();
        for (RuleNode n : graph.nodes) byId.put(n.id, n);
        @SuppressWarnings("unchecked")
        Map<Integer, Value[]>[] grid = new Map[size * size];
        IntStream.range(0, size * size).parallel().forEach(i -> {
            int x = i % size, z = i / size;
            // MC 坐标序: (X, Y, Z)。网格的第二个轴是世界 Z。
            grid[i] = evaluateForElementInner(graph, byId, order, new double[]{ xs[x], ySlice, xs[z] }, field);
        });
        return grid;
    }

    /**
     * 批量位置求值(3D 涂刷/任意坐标集): 一次拓扑排序 + byId 构建, 逐位置并行。
     * 每个位置直接作为元素坐标(世界坐标), position 节点输出该坐标。
     * 返回数组与 positions 一一对应; 图空/有环返回 null。
     */
    public static Map<Integer, Value[]>[] evaluatePositions(RuleGraph graph, double[][] positions) {
        return evaluatePositions(graph, positions, null);
    }

    /** 批量位置求值的可注入状态重载，见 {@link #evaluatePositions(RuleGraph, double[][])}。 */
    public static Map<Integer, Value[]>[] evaluatePositions(RuleGraph graph, double[][] positions,
                                                           VoxelField field) {
        if (graph == null || graph.nodes.isEmpty() || positions == null || positions.length == 0) return null;
        List<Integer> order = topologicalOrder(graph);
        if (order == null) return null;
        Map<Integer, RuleNode> byId = new HashMap<>();
        for (RuleNode n : graph.nodes) byId.put(n.id, n);
        @SuppressWarnings("unchecked")
        Map<Integer, Value[]>[] out = new Map[positions.length];
        IntStream.range(0, positions.length).parallel().forEach(i -> {
            out[i] = evaluateForElementInner(graph, byId, order, positions[i], field);
        });
        return out;
    }

    private static Map<Integer, Value[]> evaluateForElementInner(RuleGraph graph,
                                                                  Map<Integer, RuleNode> byId,
                                                                  List<Integer> order, double[] pos,
                                                                  VoxelField field) {
        Map<Integer, Value[]> values = new HashMap<>();
        for (int id : order) {
            RuleNode n = byId.get(id);
            NodeTypeDef d = RuleGraphModel.defOf(n.type);
            Value[] outs;
            if ("position".equals(n.type)) {
                // 坐标输入节点: 输出 = 元素坐标(字段在元素域的取值)
                outs = new Value[]{ Value.ok(PortType.VECTOR, pos.clone()) };
            } else if ("time".equals(n.type)) {
                // 时间输入节点: 输出当前时间派生量(与元素坐标无关, 故元素路径与标量路径同值)
                outs = timeValues(n);
            } else {
                Value[] ins = buildInputs(n, d, values, graph.links, pos, field);
                for (int i = 0; i < ins.length; i++) {
                    if (ins[i] == null) ins[i] = Value.undef();
                }
                // 消费端场景(预览/体素取目标输出): 终点节点不跳过求值
                outs = execNode(n, d, ins, values, graph.links, true);
            }
            values.put(n.id, outs);
        }
        return values;
    }

    /** 输入端口构建: 多输入按绑定控件聚合策略执行(sum 求和/avg 平均/first 取首值, Blender 语义);
     *  端口不可用忽略; 输入含字段 → 端口字段化(不聚合, 逐元素执行时在元素上下文聚合);
     *  elementPos: 元素坐标(字段路径)或 null(标量路径) —— 纹理节点未连接坐标端口默认注入元素坐标(Blender Generated)。
     *
     *  <p>field: 阶段 2 的体素状态缓冲(可为 null)。当前仅透传, 供后续「单元格算子」节点在内核里
     *  经 {@link EvalContext#field()} 读取邻域; 保留形参是为了阶段 2 无需再次改动本方法的全部调用点。 */
    private static Value[] buildInputs(RuleNode n, NodeTypeDef d, Map<Integer, Value[]> values,
                                       List<RuleLink> links, double[] elementPos, VoxelField field) {
        Value[] ins = new Value[d.inputs().size()];
        for (int p = 0; p < ins.length; p++) {
            if (!d.portAvailable(n, false, p)) {
                ins[p] = Value.undef();
                continue;
            }
            String agg = aggModeFor(d, p);
            Value acc = null;
            int count = 0;
            for (RuleLink l : links) {
                if (l.toNode == n.id && l.toPort == p) {
                    Value[] outs = values.get(l.fromNode);
                    Value v = (outs != null && l.fromPort >= 0 && l.fromPort < outs.length)
                        ? outs[l.fromPort] : Value.undef();
                    if (!v.defined()) continue;
                    if (v.data() instanceof Field) {
                        // 字段输入: 端口字段化(逐元素执行时在元素上下文聚合), 不在此路径聚合
                        acc = v;
                        break;
                    }
                    if (acc == null) { acc = v; count = 1; }
                    else if ("first".equals(agg)) { /* 取首个连接值 */ }
                    else { acc = addValues(acc, v); count++; }
                }
            }
            if ("avg".equals(agg) && acc != null && count > 0 && !(acc.data() instanceof Field)) {
                acc = divideValue(acc, count);
            }
            ins[p] = acc != null ? acc : coordDefaultValue(n, d, p, elementPos);
        }
        return ins;
    }

    /** 纹理节点未连接坐标端口(仅端口 0) → 默认元素坐标(Blender Generated 语义):
     *  标量路径注入字段哨兵(输出视为逐点字段, 消费端逐元素执行); 字段路径注入元素坐标值。
     *  其余 VECTOR 端口(颜色等)不注入, 保持 undef 由 eval 回退属性默认。 */
    private static Value coordDefaultValue(RuleNode n, NodeTypeDef d, int p, double[] elementPos) {
        if (!COORD_DEFAULT_TYPES.contains(n.type)) return Value.undef();
        if (p != 0) return Value.undef();
        if (p >= d.inputs().size()) return Value.undef();
        if (d.inputs().get(p).type() != PortType.VECTOR) return Value.undef();
        return elementPos != null
            ? Value.ok(PortType.VECTOR, elementPos.clone())
            : Value.ok(PortType.VECTOR, ELEMENT_COORD_FIELD);
    }

    /** 绑定端口的聚合策略(WidgetSpec.aggMode; 无控件绑定/无声明 → "sum")。 */
    private static String aggModeFor(NodeTypeDef d, int portIdx) {
        for (WidgetSpec ws : d.widgets()) {
            if (ws.portIdx() == portIdx && ws.aggMode() != null) return ws.aggMode();
        }
        return "sum";
    }

    /** 数值/矢量除以 n(平均聚合)。 */
    private static Value divideValue(Value v, int n) {
        Object data = v.data();
        if (data instanceof Number num) return Value.ok(PortType.NUMBER, num.doubleValue() / n);
        if (data instanceof double[] vec) {
            return Value.ok(PortType.VECTOR, new double[]{
                vec[0] / n, vec[1] / n, vec[2] / n });
        }
        return v;
    }

    /** 节点执行: 输入含字段 → 输出字段引用(字段感知, 优先于 usage 跳过 —— 终点节点的输出也需被字段判定);
     *  elementContext(消费端逐元素场景): 不跳过 usage(预览/体素取目标输出, 终点节点必须可读);
     *  标量路径无字段且无下游连线 → 跳过求值(纯函数图无副作用, Blender 输出 usage 语义)。 */
    private static Value[] execNode(RuleNode n, NodeTypeDef d, Value[] ins,
                                    Map<Integer, Value[]> values, List<RuleLink> links,
                                    boolean elementContext) {
        boolean hasField = false;
        for (Value v : ins) {
            if (v != null && v.defined() && v.data() instanceof Field) { hasField = true; break; }
        }
        if (hasField) {
            // 字段感知: 输出字段引用(消费端逐元素执行整图时重算本节点输出)
            Value[] outs = new Value[d.outputs().size()];
            for (int o = 0; o < outs.length; o++) {
                outs[o] = Value.ok(d.outputs().get(o).type(), new Field(n.id, o));
            }
            return outs;
        }
        if (!elementContext) {
            boolean used = false;
            for (RuleLink l : links) {
                if (l.fromNode == n.id) { used = true; break; }
            }
            if (!used) {
                Value[] outs = new Value[d.outputs().size()];
                for (int o = 0; o < outs.length; o++) outs[o] = Value.undef();
                return outs;
            }
        }
        EvalFn fn = d.eval();
        return fn != null ? fn.eval(n, ins) : new Value[]{ Value.fail("节点类型未定义: " + n.type) };
    }

    /**
     * 多连线输入聚合: NUMBER 求和, VECTOR 逐分量求和;
     * 混合类型(标量+矢量)按 Blender 隐式转换: 标量广播后与矢量逐分量相加。
     */
    private static Value addValues(Value a, Value b) {
        Object da = a.data(), db = b.data();
        if (da instanceof Field || db instanceof Field) return a;
        if (da instanceof Number an && db instanceof Number bn) {
            return Value.ok(PortType.NUMBER, an.doubleValue() + bn.doubleValue());
        }
        double[] av = asVec(da);
        double[] bv = asVec(db);
        if (av != null && bv != null) {
            return Value.ok(PortType.VECTOR, new double[]{
                av[0] + bv[0], av[1] + bv[1], av[2] + bv[2] });
        }
        return a;
    }

    /** 数值/矢量 → 3 分量矢量(标量广播, Blender 隐式转换)。 */
    private static double[] asVec(Object data) {
        if (data instanceof double[] v) return v;
        if (data instanceof Number n) {
            double d = n.doubleValue();
            return new double[]{ d, d, d };
        }
        return null;
    }

    private RuleEvaluator() {}
}
