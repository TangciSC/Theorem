package com.morescript.tools.nodegraph.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.morescript.tools.nodegraph.RuleGraphModel;
import com.morescript.tools.nodegraph.RuleGraphModel.NodeTypeDef;
import com.morescript.tools.nodegraph.RuleGraphModel.PortType;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleGraph;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleLink;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AI 可调用的**图操作工具集**（Agent 的"手脚"）。
 *
 * <p><b>设计原则</b>：
 * <ol>
 *   <li>工具执行的每一步都**校验**（节点存在？端口下标在界内？端口类型相容？属性键合法？），
 *       因为官方文档明确说模型"不保证 arguments 合法，也可能臆造参数"。</li>
 *   <li>不合法时返回**可读的错误文本**而不是抛异常 —— 模型据此自我修正，这正是 Agent 循环的价值。</li>
 *   <li>所有操作只碰数据模型（{@link RuleGraph}），不碰 UI；调用方须保证在**客户端主线程**执行
 *       （编辑器会在主线程消费结果并刷新预览）。</li>
 * </ol>
 */
public final class GraphTools {

    private GraphTools() {}

    // ==================================================================
    // 工具定义（OpenAI / DeepSeek function 格式）
    // ==================================================================

    /** 生成给模型的 tools 数组。 */
    public static JsonArray definitions() {
        JsonArray tools = new JsonArray();
        tools.add(fn("get_graph",
            "读取当前节点图（节点、连线、每个节点的属性）。改动前先看现状，避免重复添加。",
            obj(props(), new String[0])));

        JsonObject addProps = props();
        addProps.add("type", strProp("节点类型 id，必须是节点库清单里列出的 id"));
        addProps.add("props", objProp("该节点的属性，键名必须是该类型清单里列出的属性键；数值写数字，布尔写 true/false，颜色写 [r,g,b]"));
        addProps.add("x", numProp("画布横坐标；省略则自动放在右侧空白处"));
        addProps.add("y", numProp("画布纵坐标；省略则自动排列"));
        tools.add(fn("add_node", "添加一个节点。返回新节点的 id。", obj(addProps, new String[]{"type"})));

        JsonObject connProps = props();
        connProps.add("fromNode", numProp("上游节点 id"));
        connProps.add("fromPort", numProp("上游输出端口下标（从 0 开始）"));
        connProps.add("toNode", numProp("下游节点 id"));
        connProps.add("toPort", numProp("下游输入端口下标（从 0 开始）"));
        tools.add(fn("connect", "连接两个端口。端口类型必须相容，否则会被拒绝。",
            obj(connProps, new String[]{"fromNode", "fromPort", "toNode", "toPort"})));

        JsonObject rmProps = props();
        rmProps.add("nodeId", numProp("要删除的节点 id"));
        tools.add(fn("remove_node", "删除节点及其所有连线。", obj(rmProps, new String[]{"nodeId"})));

        JsonObject spProps = props();
        spProps.add("nodeId", numProp("节点 id"));
        spProps.add("props", objProp("要设置的属性（可只给要改的键）"));
        tools.add(fn("set_props", "修改已有节点的属性值。", obj(spProps, new String[]{"nodeId", "props"})));

        JsonObject dcProps = props();
        dcProps.add("linkId", numProp("要删除的连线 id"));
        tools.add(fn("disconnect", "删除一条连线。", obj(dcProps, new String[]{"linkId"})));

        tools.add(fn("clear_graph", "清空整张图（所有节点与连线）。",
            obj(props(), new String[0])));

        tools.add(fn("auto_layout", "按拓扑顺序自动排版所有节点，使连线从左到右不重叠。图结构复杂时建议最后调用一次。",
            obj(props(), new String[0])));

        JsonObject pvProps = props();
        pvProps.add("nodeId", numProp("要查看预览的节点 id"));
        pvProps.add("detail", strProp("清晰度档位：" + previewLevelDoc() + "。默认 mid；"
            + "只是确认「纹理疏密/明暗分布」用 low 就够，别默认用 high 浪费开销"));
        tools.add(fn("get_node_preview",
            "查看指定节点的**输出预览图**（把该节点的输出渲染成一张图给你看）。"
            + "调完参数后用它可以确认实际效果，再决定要不要继续调 —— 比盲调准得多。"
            + "图有 token 开销，按需选低/中/高档，不要每个节点都看一眼。",
            obj(pvProps, new String[]{"nodeId"})));

        return tools;
    }

    // ==================================================================
    // 预览图：本轮工具调用产生的待附加图像
    // ==================================================================

    /** 一次工具调用产生的预览图（供 Agent 作为 user 消息回传给模型）。 */
    public static final class AttachedImage {
        public final String nodeLabel;
        public final byte[] png;
        public final String detail;
        public AttachedImage(String nodeLabel, byte[] png, String detail) {
            this.nodeLabel = nodeLabel;
            this.png = png;
            this.detail = detail;
        }
    }

    /**
     * 预览档位：边长取 128（预览原始尺寸）的整数倍。
     *
     * <p><b>档位为什么这样切</b>（依据 DeepSeek 视觉文档的计费规则）：
     * <ul>
     *   <li>图片 token 按尺寸折算，**每图上限 1024**；小于 544×544 的图会被**放大**处理，
     *       更大的图会被缩到约 1300×1300 —— 所以 128/256/384 **图片 token 几乎相同**，
     *       而 768 会明显更贵。</li>
     *   <li>但**真正的开销大头是 base64 文本**：它作为文本进入请求，按字符计费。
     *       所以"导出像素少 → PNG 小 → base64 短"才是省钱的关键路径。</li>
     * </ul>
     * 于是分档按"PNG 大小"切，而不是按"图片 token"切：低=128（原始像素，最省）、
     * 中=256（默认，多数判断够用）、高=768（要看清细节结构时才用，明显更贵）。
     *
     * <p>整数倍缩放不引入插值，纹理边界保持锐利（预览是离散场，插值会把它糊掉）。
     */
    private enum PreviewLevel {
        LOW("low", 1, "最省（原始 128px）：看整体明暗/疏密分布足够"),
        MID("mid", 2, "默认（256px）：多数判断够用"),
        HIGH("high", 4, "较贵（512px）：要看细节结构、色带精确落点时用");

        final String key;
        final int scale;
        final String desc;
        PreviewLevel(String key, int scale, String desc) { this.key = key; this.scale = scale; this.desc = desc; }

        static PreviewLevel of(String s) {
            if (s == null) return MID;
            switch (s.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "low": case "l": case "低": return LOW;
                case "high": case "h": case "高": return HIGH;
                case "mid": case "m": case "medium": case "中": return MID;
                default: return MID;
            }
        }
        int size() { return com.morescript.tools.nodegraph.RuleGraphModel.PREVIEW_SIZE * scale; }
    }

    /** 供提示词引用：合法档位说明。 */
    public static String previewLevelDoc() {
        StringBuilder sb = new StringBuilder();
        for (PreviewLevel l : PreviewLevel.values()) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(l.key).append('=').append(l.desc);
        }
        return sb.toString();
    }

    /**
     * 线程内的待附加图像。
     *
     * <p>为什么不让工具直接返回 base64：模型看不到我们自己解析的字段，
     * 而把 768×768 PNG 的 base64（几十 KB）塞进 tool 消息会**长期占用上下文**、
     * 每轮都重复计费。所以走"工具返回文字确认 + 图像另行作为 user 消息发送"，
     * 图像只发一次且不进入后续历史。
     */
    private static final ThreadLocal<List<AttachedImage>> PENDING_IMAGES =
        ThreadLocal.withInitial(ArrayList::new);

    /** Agent 在一批工具执行完后取走图像（取走即清空）。 */
    public static List<AttachedImage> drainPendingImages() {
        List<AttachedImage> list = PENDING_IMAGES.get();
        if (list.isEmpty()) return List.of();
        List<AttachedImage> copy = new ArrayList<>(list);
        list.clear();
        return copy;
    }

    /** 模型侧显示用的预览边长由 {@link PreviewLevel} 决定（默认中清 384）。 */

    private static JsonObject fn(String name, String desc, JsonObject params) {
        JsonObject f = new JsonObject();
        f.addProperty("name", name);
        f.addProperty("description", desc);
        f.add("parameters", params);
        JsonObject o = new JsonObject();
        o.addProperty("type", "function");
        o.add("function", f);
        return o;
    }

    private static JsonObject props() { return new JsonObject(); }
    private static JsonObject objProp(String d) { JsonObject o = new JsonObject(); o.addProperty("type", "object"); o.addProperty("description", d); return o; }
    private static JsonObject numProp(String d) { JsonObject o = new JsonObject(); o.addProperty("type", "number"); o.addProperty("description", d); return o; }
    private static JsonObject strProp(String d) { JsonObject o = new JsonObject(); o.addProperty("type", "string"); o.addProperty("description", d); return o; }

    private static JsonObject obj(JsonObject properties, String[] required) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "object");
        o.add("properties", properties);
        JsonArray req = new JsonArray();
        for (String r : required) req.add(r);
        o.add("required", req);
        o.addProperty("additionalProperties", false);
        return o;
    }

    // ==================================================================
    // 工具执行
    // ==================================================================

    /**
     * 执行一次工具调用。
     *
     * @param graph 目标图（**调用方保证在主线程**）
     * @param name  工具名
     * @param args  模型给的参数（可能缺字段/类型不符，本方法全程容错）
     * @return 结果 JSON 文本（既是给模型的观察，也是给用户看的摘要）
     */
    public static String execute(RuleGraph graph, String name, JsonObject args) {
        if (graph == null) return err("没有可操作的图");
        if (name == null) return err("缺少工具名");
        if (args == null) args = new JsonObject();
        try {
            return switch (name) {
                case "get_graph"    -> getGraph(graph);
                case "add_node"     -> addNode(graph, args);
                case "remove_node"  -> removeNode(graph, args);
                case "connect"      -> connect(graph, args);
                case "disconnect"   -> disconnect(graph, args);
                case "set_props"    -> setProps(graph, args);
                case "clear_graph"  -> clearGraph(graph);
                case "auto_layout"  -> autoLayout(graph);
                case "get_node_preview" -> getNodePreview(graph, args);
                default -> err("未知工具: " + name);
            };
        } catch (Throwable t) {
            // 工具内部异常也要变成可读观察，不能让 agent 循环崩掉
            return err("工具执行异常: " + t);
        }
    }

    // ---------------------------------------------------------------- 各工具实现

    private static String getGraph(RuleGraph g) {
        JsonObject o = new JsonObject();
        o.addProperty("name", g.name);
        JsonArray nodes = new JsonArray();
        for (RuleNode n : g.nodes) {
            JsonObject jn = new JsonObject();
            jn.addProperty("id", n.id);
            jn.addProperty("type", n.type);
            jn.addProperty("x", n.x);
            jn.addProperty("y", n.y);
            if (n.props != null && !n.props.isEmpty()) {
                JsonObject p = new JsonObject();
                for (Map.Entry<String, Object> e : n.props.entrySet()) {
                    p.add(e.getKey(), toJsonValue(e.getValue()));
                }
                jn.add("props", p);
            }
            nodes.add(jn);
        }
        o.add("nodes", nodes);
        JsonArray links = new JsonArray();
        for (RuleLink l : g.links) {
            JsonObject jl = new JsonObject();
            jl.addProperty("id", l.id);
            jl.addProperty("fromNode", l.fromNode);
            jl.addProperty("fromPort", l.fromPort);
            jl.addProperty("toNode", l.toNode);
            jl.addProperty("toPort", l.toPort);
            links.add(jl);
        }
        o.add("links", links);
        o.addProperty("summary", "共 " + g.nodes.size() + " 个节点、" + g.links.size() + " 条连线");
        return o.toString();
    }

    private static String addNode(RuleGraph g, JsonObject args) {
        String type = optStr(args, "type");
        if (type == null || type.isBlank()) return err("缺少参数 type");
        NodeTypeDef def = RuleGraphModel.defOf(type.trim());
        if (def == null) {
            return err("未知节点类型 '" + type + "'。可用类型见系统提示中的节点库清单。");
        }
        RuleNode n = new RuleNode(nextNodeId(g), def.id());
        if (args.has("x") && isNumber(args.get("x"))) n.x = (float) args.get("x").getAsDouble();
        else n.x = autoX(g);
        if (args.has("y") && isNumber(args.get("y"))) n.y = (float) args.get("y").getAsDouble();
        else n.y = autoY(g);

        List<String> bad = new ArrayList<>();
        JsonObject p = optObj(args, "props");
        if (p != null) applyProps(n, def, p, bad);

        g.nodes.add(n);
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("nodeId", n.id);
        out.addProperty("type", n.type);
        out.addProperty("x", n.x);
        out.addProperty("y", n.y);
        if (!bad.isEmpty()) out.addProperty("warning", "以下属性未被接受: " + String.join("; ", bad));
        out.addProperty("summary", "已添加节点 #" + n.id + " (" + n.type + ")");
        return out.toString();
    }

    private static String removeNode(RuleGraph g, JsonObject args) {
        int id = optInt(args, "nodeId", Integer.MIN_VALUE);
        if (id == Integer.MIN_VALUE) return err("缺少参数 nodeId");
        RuleNode n = findNode(g, id);
        if (n == null) return err("节点 #" + id + " 不存在");
        g.nodes.remove(n);
        int before = g.links.size();
        g.links.removeIf(l -> l.fromNode == id || l.toNode == id);
        return ok("已删除节点 #" + id + "，同时移除 " + (before - g.links.size()) + " 条连线");
    }

    private static String connect(RuleGraph g, JsonObject args) {
        int fromNode = optInt(args, "fromNode", Integer.MIN_VALUE);
        int toNode = optInt(args, "toNode", Integer.MIN_VALUE);
        int fromPort = optInt(args, "fromPort", Integer.MIN_VALUE);
        int toPort = optInt(args, "toPort", Integer.MIN_VALUE);
        if (fromNode == Integer.MIN_VALUE || toNode == Integer.MIN_VALUE
            || fromPort == Integer.MIN_VALUE || toPort == Integer.MIN_VALUE) {
            return err("connect 需要 fromNode/fromPort/toNode/toPort 四个参数");
        }
        RuleNode a = findNode(g, fromNode);
        RuleNode b = findNode(g, toNode);
        if (a == null) return err("上游节点 #" + fromNode + " 不存在");
        if (b == null) return err("下游节点 #" + toNode + " 不存在");
        if (fromNode == toNode) return err("不能把节点连到自己");

        NodeTypeDef defA = RuleGraphModel.defOf(a.type);
        NodeTypeDef defB = RuleGraphModel.defOf(b.type);
        if (defA == null) return err("节点 #" + fromNode + " 类型未知: " + a.type);
        if (defB == null) return err("节点 #" + toNode + " 类型未知: " + b.type);
        if (fromPort < 0 || fromPort >= defA.outputs().size()) {
            return err("节点 #" + fromNode + "(" + a.type + ") 没有输出端口 " + fromPort
                + "（有效范围 0.." + (defA.outputs().size() - 1) + "）");
        }
        if (toPort < 0 || toPort >= defB.inputs().size()) {
            return err("节点 #" + toNode + "(" + b.type + ") 没有输入端口 " + toPort
                + "（有效范围 0.." + (defB.inputs().size() - 1) + "）");
        }
        PortType ta = defA.outputs().get(fromPort).type();
        PortType tb = defB.inputs().get(toPort).type();
        if (!compatible(ta, tb)) {
            return err("端口类型不相容：#" + fromNode + " 的输出 " + fromPort + " 是 " + ta
                + "，而 #" + toNode + " 的输入 " + toPort + " 是 " + tb);
        }
        // 输入端口是单连接的：重复连同一输入时替换旧连线（与编辑器行为一致）
        g.links.removeIf(l -> l.toNode == toNode && l.toPort == toPort);
        // 避免已有的完全相同连线（同一输出扇出到多个输入是允许的）
        for (RuleLink l : g.links) {
            if (l.fromNode == fromNode && l.fromPort == fromPort && l.toNode == toNode && l.toPort == toPort) {
                return ok("该连线已存在，未重复添加");
            }
        }
        RuleLink link = new RuleLink(nextLinkId(g), fromNode, fromPort, toNode, toPort);
        g.links.add(link);
        return ok("已连接 #" + fromNode + ":" + fromPort + " (" + ta + ") → #" + toNode + ":" + toPort
            + " (" + tb + ")，连线 id=" + link.id);
    }

    private static String disconnect(RuleGraph g, JsonObject args) {
        int id = optInt(args, "linkId", Integer.MIN_VALUE);
        if (id == Integer.MIN_VALUE) return err("缺少参数 linkId");
        for (int i = 0; i < g.links.size(); i++) {
            if (g.links.get(i).id == id) {
                g.links.remove(i);
                return ok("已删除连线 #" + id);
            }
        }
        return err("连线 #" + id + " 不存在");
    }

    private static String setProps(RuleGraph g, JsonObject args) {
        int id = optInt(args, "nodeId", Integer.MIN_VALUE);
        if (id == Integer.MIN_VALUE) return err("缺少参数 nodeId");
        RuleNode n = findNode(g, id);
        if (n == null) return err("节点 #" + id + " 不存在");
        NodeTypeDef def = RuleGraphModel.defOf(n.type);
        if (def == null) return err("节点 #" + id + " 类型未知: " + n.type);
        JsonObject p = optObj(args, "props");
        if (p == null || p.isEmpty()) return err("缺少参数 props（要设置的属性）");
        List<String> bad = new ArrayList<>();
        applyProps(n, def, p, bad);
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("summary", "已更新节点 #" + id + " 的属性");
        if (!bad.isEmpty()) out.addProperty("warning", "以下属性未被接受: " + String.join("; ", bad));
        return out.toString();
    }

    private static String clearGraph(RuleGraph g) {
        int n = g.nodes.size(), l = g.links.size();
        g.nodes.clear();
        g.links.clear();
        return ok("已清空（移除 " + n + " 个节点、" + l + " 条连线）");
    }

    private static String autoLayout(RuleGraph g) {
        if (g.nodes.isEmpty()) return ok("图是空的");
        Map<Integer, RuleNode> byId = new HashMap<>();
        for (RuleNode n : g.nodes) byId.put(n.id, n);
        // 入度 + 邻接（忽略指向不存在节点的连线）
        Map<Integer, Integer> indeg = new HashMap<>();
        Map<Integer, List<Integer>> next = new HashMap<>();
        for (RuleNode n : g.nodes) { indeg.put(n.id, 0); next.put(n.id, new ArrayList<>()); }
        for (RuleLink l : g.links) {
            if (!byId.containsKey(l.fromNode) || !byId.containsKey(l.toNode)) continue;
            indeg.merge(l.toNode, 1, Integer::sum);
            next.get(l.fromNode).add(l.toNode);
        }
        // Kahn 拓扑分层；有环时把剩余节点追加为最后一层（不阻塞排版）
        List<List<Integer>> layers = new ArrayList<>();
        Set<Integer> done = new HashSet<>();
        ArrayDeque<Integer> q = new ArrayDeque<>();
        for (RuleNode n : g.nodes) if (indeg.get(n.id) == 0) q.add(n.id);
        while (!q.isEmpty()) {
            List<Integer> layer = new ArrayList<>(q);
            layers.add(layer);
            ArrayDeque<Integer> nq = new ArrayDeque<>();
            for (int id : layer) {
                if (!done.add(id)) continue;
                for (int nx : next.getOrDefault(id, List.of())) {
                    int d = indeg.merge(nx, -1, Integer::sum);
                    if (d == 0) nq.add(nx);
                }
            }
            q = nq;
        }
        List<Integer> leftover = new ArrayList<>();
        for (RuleNode n : g.nodes) if (!done.contains(n.id)) leftover.add(n.id);
        if (!leftover.isEmpty()) layers.add(leftover);

        final float COL = 260f, ROW = 170f;
        int moved = 0;
        for (int col = 0; col < layers.size(); col++) {
            List<Integer> layer = layers.get(col);
            // 同层按 y 排序，保持相对顺序稳定
            layer.sort((x, y) -> Float.compare(byId.get(x).y, byId.get(y).y));
            for (int row = 0; row < layer.size(); row++) {
                RuleNode n = byId.get(layer.get(row));
                float nx = col * COL, ny = row * ROW;
                if (n.x != nx || n.y != ny) moved++;
                n.x = nx;
                n.y = ny;
            }
        }
        return ok("已按拓扑排版 " + layers.size() + " 列，移动了 " + moved + " 个节点");
    }

    /**
     * 生成某节点的预览图，挂到 {@link #drainPendingImages()} 供 Agent 作为 user 消息回传。
     *
     * <p>像素取自 {@code NodeGraphPreview.captureArgb} —— 与编辑器**同一份逻辑**，
     * 避免"AI 看到的和玩家看到的不是一张图"。放大用最近邻：噪声/纹理预览放大后
     * 边缘依然锐利，比双线性插值更能反映真实观感。
     */
    private static String getNodePreview(RuleGraph g, JsonObject args) {
        int id = optInt(args, "nodeId", Integer.MIN_VALUE);
        if (id == Integer.MIN_VALUE) return err("缺少参数 nodeId");
        RuleNode n = findNode(g, id);
        if (n == null) return err("节点 #" + id + " 不存在");

        // 档位：不填默认中清（多数判断够用，也不至于太贵）
        String raw = optStr(args, "detail");
        PreviewLevel lv = PreviewLevel.of(raw);

        int[] argb;
        try {
            argb = com.morescript.tools.nodegraph.NodeGraphPreview.captureArgb(g, n);
        } catch (Throwable t) {
            return err("预览生成失败: " + t);
        }
        if (argb == null) {
            return err("节点 #" + id + "(" + n.type + ") 暂不支持预览（该节点没有输出图像）");
        }
        byte[] jpg;
        try {
            jpg = argbToJpeg(argb, com.morescript.tools.nodegraph.RuleGraphModel.PREVIEW_SIZE, lv.size());
        } catch (Throwable t) {
            return err("预览编码失败: " + t);
        }
        if (jpg == null) return err("预览编码失败（JPEG 为空）");

        String label = "#" + n.id + " " + n.type;
        PENDING_IMAGES.get().add(new AttachedImage(label, jpg, "low"));

        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("nodeId", n.id);
        out.addProperty("type", n.type);
        out.addProperty("detail", lv.key);
        out.addProperty("size", lv.size());
        out.addProperty("summary", "已生成节点 " + label + " 的输出预览（" + lv.key + " "
            + lv.size() + "×" + lv.size() + "，约 " + Math.max(1, jpg.length / 1024)
            + " KB），图像随后附在对话里，请据此判断效果");
        return out.toString();
    }

    /**
     * ARGB → **JPEG** 字节。
     *
     * <p><b>为什么用 JPEG 而不是 PNG</b>（实测依据）：PNG 对噪声型内容几乎压不动
     * （相邻像素无相关性），而预览图恰恰是噪声/渐变。实测真实 perlin 风格预览：
     * 128px PNG 21,168 字符 → JPEG(q0.7) 2,404 字符（**−89%**）；256px 25,884 → 4,876（−81%）。
     * base64 是**文本**、按字符计费，所以这一步比调分辨率省得多。
     * 代价：JPEG 有损，且对纯随机噪声可能略大于 PNG（实测 256px 下 +7%）——
     * 但预览图是连续场（噪声、渐变、色带），属于 JPEG 的强项区间，收益远大于风险。
     *
     * <p>灰度内容写进 RGB JPEG 视觉完全一致（灰度值在 R=G=B 上重建）。
     * {@code scale} 为整数倍最近邻放大（不插值：预览是离散场，插值会糊掉边界）。
     */
    private static byte[] argbToJpeg(int[] argb, int srcSize, int scale) {
        if (argb == null || argb.length < srcSize * srcSize) return null;
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(
            scale, scale, java.awt.image.BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < scale; y++) {
            int sy = y * srcSize / scale;
            for (int x = 0; x < scale; x++) {
                int sx = x * srcSize / scale;
                img.setRGB(x, y, argb[sy * srcSize + sx] & 0xFFFFFF);   // 丢 alpha（JPEG 不支持）
            }
        }
        try (java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(64 * 1024)) {
            java.util.Iterator<javax.imageio.ImageWriter> it =
                javax.imageio.ImageIO.getImageWritersByFormatName("jpeg");
            if (!it.hasNext()) return null;
            javax.imageio.ImageWriter w = it.next();
            javax.imageio.ImageWriteParam p = w.getDefaultWriteParam();
            p.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
            p.setCompressionQuality(JPEG_QUALITY);
            try (javax.imageio.stream.MemoryCacheImageOutputStream out =
                     new javax.imageio.stream.MemoryCacheImageOutputStream(bos)) {
                w.setOutput(out);
                w.write(null, new javax.imageio.IIOImage(img, null, null), p);
            } catch (Throwable t) {
                return null;
            } finally {
                w.dispose();
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    /** JPEG 质量：0.7 附近是"体积/清晰度"的拐点（实测见 {@link #argbToJpeg}）。 */
    private static final float JPEG_QUALITY = 0.7f;

    // ---------------------------------------------------------------- 辅助

    /** 端口的相容规则：类型相同，或数值↔矢量（编辑器也允许 NUMBER 与 VECTOR 之间互转）。 */
    static boolean compatible(PortType from, PortType to) {
        if (from == to) return true;
        return (from == PortType.NUMBER && to == PortType.VECTOR)
            || (from == PortType.VECTOR && to == PortType.NUMBER);
    }

    /** 校验并写入属性：只接受该节点类型声明过的 propKey；颜色/色带/曲线做结构检查。 */
    private static void applyProps(RuleNode n, NodeTypeDef def, JsonObject props, List<String> bad) {
        Set<String> allowed = new HashSet<>();
        Map<String, RuleGraphModel.WidgetKind> kinds = new HashMap<>();
        for (RuleGraphModel.WidgetSpec w : def.widgets()) {
            if (w.propKey() == null) continue;
            allowed.add(w.propKey());
            kinds.put(w.propKey(), w.kind());
        }
        if (n.props == null) n.props = new HashMap<>();
        for (Map.Entry<String, JsonElement> e : props.entrySet()) {
            String k = e.getKey();
            JsonElement v = e.getValue();
            if (!allowed.contains(k)) {
                bad.add(k + "(未知属性)");
                continue;
            }
            RuleGraphModel.WidgetKind kind = kinds.get(k);
            switch (kind) {
                case BOOL -> {
                    if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isBoolean()) n.props.put(k, v.getAsBoolean());
                    else if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) n.props.put(k, v.getAsDouble() != 0);
                    else bad.add(k + "(应为 true/false)");
                }
                case INT -> {
                    if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) n.props.put(k, (int) Math.round(v.getAsDouble()));
                    else bad.add(k + "(应为整数)");
                }
                case FLOAT, FLOAT_SLIDER -> {
                    if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) n.props.put(k, v.getAsDouble());
                    else bad.add(k + "(应为数字)");
                }
                case COMBO -> {
                    String s = v.isJsonPrimitive() ? v.getAsString() : null;
                    String[] vals = comboValuesOf(def, k);
                    if (s == null || vals == null) { bad.add(k + "(应为字符串)");
                    } else {
                        boolean found = false;
                        for (String cv : vals) if (cv.equals(s)) { found = true; break; }
                        if (found) n.props.put(k, s);
                        else bad.add(k + "(必须是 " + String.join("/", vals) + " 之一)");
                    }
                }
                case COLOR -> {
                    double[] rgb = readRgb(v);
                    if (rgb != null) n.props.put(k, rgb);
                    else bad.add(k + "(应为 [r,g,b]，0..1)");
                }
                case RAMP -> {
                    // 控件键是 "ramp"，但真正的数据源是 props["stops"]
                    // （编辑器与求值器都读它：RuleGraphModel.rampStops / NodeEditorWindow.renderRampBar）。
                    // 故这里做键名与格式转换，而不是把数组 toString 塞进 "ramp"。
                    java.util.List<com.morescript.tools.nodegraph.ColorFunc.RampStop> stops = readRampStops(v);
                    if (stops != null) n.props.put("stops", stops);
                    else bad.add(k + "(应为 [{\"pos\":0..1,\"r\":0..1,\"g\":..,\"b\":..}, …])");
                }
                case CURVE -> {
                    // 同理：控件键是 "curve"，数据源是 props["curves"] = 通道 → 控制点([x,y])
                    Object curves = readCurves(v);
                    if (curves != null) n.props.put("curves", curves);
                    else bad.add(k + "(应为 [[[x,y], …], …]，每个通道一组控制点)");
                }
                default -> n.props.put(k, v.isJsonPrimitive() ? v.getAsString() : v.toString());
            }
        }
    }

    private static String[] comboValuesOf(NodeTypeDef def, String propKey) {
        for (RuleGraphModel.WidgetSpec w : def.widgets()) {
            if (propKey.equals(w.propKey()) && w.comboValues() != null) return w.comboValues();
        }
        return null;
    }

    private static double[] readRgb(JsonElement v) {
        if (v == null || !v.isJsonArray()) return null;
        JsonArray a = v.getAsJsonArray();
        if (a.size() < 3) return null;
        double[] out = new double[3];
        for (int i = 0; i < 3; i++) {
            JsonElement e = a.get(i);
            if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) return null;
            out[i] = e.getAsDouble();
        }
        return out;
    }

    /**
     * 解析色带：模型给的是 {@code [{"pos":0,"r":..,"g":..,"b":..,"a":..}, …]}。
     *
     * <p>产出的是 {@code ColorFunc.RampStop} 列表 —— 直接写进 {@code props["stops"]}，
     * 与编辑器/求值器读的形态一致（避免"设了不生效"）。
     * {@code a}（透明度）可省，默认 1。
     */
    private static java.util.List<com.morescript.tools.nodegraph.ColorFunc.RampStop> readRampStops(JsonElement v) {
        if (v == null || !v.isJsonArray()) return null;
        JsonArray arr = v.getAsJsonArray();
        if (arr.isEmpty()) return null;
        java.util.List<com.morescript.tools.nodegraph.ColorFunc.RampStop> out = new ArrayList<>();
        for (JsonElement e : arr) {
            if (!e.isJsonObject()) return null;
            JsonObject o = e.getAsJsonObject();
            Double pos = num(o.get("pos"));
            Double r = num(o.get("r"));
            Double g = num(o.get("g"));
            Double b = num(o.get("b"));
            if (pos == null || r == null || g == null || b == null) return null;
            Double a = num(o.get("a"));
            out.add(new com.morescript.tools.nodegraph.ColorFunc.RampStop(
                pos, r, g, b, a == null ? 1.0 : a));
        }
        return out;
    }

    /**
     * 解析曲线：模型给的是 {@code [[[x,y], …], …]}（每个通道一组控制点）或单个通道的点数组。
     *
     * <p>产出写进 {@code props["curves"]}；控制点补成 7 分量（[x,y] → 自动手柄），
     * 与 {@code RuleGraphModel.curvePts} 的迁移分支同构，避免下游类型检查失败。
     */
    private static Object readCurves(JsonElement v) {
        if (v == null || !v.isJsonArray()) return null;
        JsonArray arr = v.getAsJsonArray();
        if (arr.isEmpty()) return null;
        // 判断形状：首元素是对象数组 → 单通道的点表；首元素是数组且其首元素也是数组 → 多通道
        boolean nested = false;
        JsonElement first = arr.get(0);
        if (first.isJsonArray()) {
            JsonArray fa = first.getAsJsonArray();
            if (!fa.isEmpty() && fa.get(0).isJsonArray()) nested = true;
        }
        java.util.List<java.util.List<double[]>> curves = new ArrayList<>();
        if (!nested) {
            java.util.List<double[]> pts = readCurvePoints(arr);
            if (pts == null) return null;
            curves.add(withAutoHandles(pts));
        } else {
            for (JsonElement ch : arr) {
                if (!ch.isJsonArray()) return null;
                java.util.List<double[]> pts = readCurvePoints(ch.getAsJsonArray());
                if (pts == null) return null;
                curves.add(withAutoHandles(pts));
            }
        }
        return curves;
    }

    /** 一组控制点：[x,y] 或更长的数组都收下（多余分量交给下游迁移逻辑）。 */
    private static java.util.List<double[]> readCurvePoints(JsonArray arr) {
        if (arr == null || arr.isEmpty()) return null;
        java.util.List<double[]> out = new ArrayList<>();
        for (JsonElement pe : arr) {
            if (!pe.isJsonArray()) return null;
            JsonArray pa = pe.getAsJsonArray();
            if (pa.size() < 2) return null;
            double[] p = new double[pa.size()];
            for (int i = 0; i < pa.size(); i++) {
                Double d = num(pa.get(i));
                if (d == null) return null;
                p[i] = d;
            }
            out.add(p);
        }
        return out;
    }

    /** 只给了 [x,y] 时补出贝塞尔手柄（与编辑器 hand 语义一致），长度不足 7 的全部补齐。 */
    private static java.util.List<double[]> withAutoHandles(java.util.List<double[]> pts) {
        java.util.List<double[]> out = new ArrayList<>(pts.size());
        for (int i = 0; i < pts.size(); i++) {
            double[] p = pts.get(i);
            if (p.length >= 7) { out.add(p); continue; }
            try {
                double[] h = com.morescript.tools.nodegraph.ColorFunc.autoHandles(pts, i);
                out.add(h != null && h.length >= 7 ? h : pad(p));
            } catch (Throwable t) {
                out.add(pad(p));
            }
        }
        return out;
    }

    /** 兜底补零到 7 分量（x,y 后 5 个为手柄/标记位）。 */
    private static double[] pad(double[] p) {
        double[] out = new double[7];
        System.arraycopy(p, 0, out, 0, Math.min(p.length, 7));
        return out;
    }

    /** JSON 数字 → Double；非数字返回 null。 */
    private static Double num(JsonElement e) {
        if (e == null || e.isJsonNull()) return null;
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) return null;
        return e.getAsDouble();
    }

    private static RuleNode findNode(RuleGraph g, int id) {
        for (RuleNode n : g.nodes) if (n.id == id) return n;
        return null;
    }

    private static int nextNodeId(RuleGraph g) {
        int max = 0;
        for (RuleNode n : g.nodes) max = Math.max(max, n.id);
        return max + 1;
    }

    private static int nextLinkId(RuleGraph g) {
        int max = 0;
        for (RuleLink l : g.links) max = Math.max(max, l.id);
        return max + 1;
    }

    /** 未给坐标时：新建节点放在最右侧一列的空白处，避免叠在已有节点上。 */
    private static float autoX(RuleGraph g) {
        if (g.nodes.isEmpty()) return 0f;
        float maxX = Float.NEGATIVE_INFINITY;
        for (RuleNode n : g.nodes) maxX = Math.max(maxX, n.x);
        return maxX + 260f;
    }

    private static float autoY(RuleGraph g) {
        if (g.nodes.isEmpty()) return 0f;
        // 与"最右一列"已有节点错开
        float maxX = Float.NEGATIVE_INFINITY;
        for (RuleNode n : g.nodes) maxX = Math.max(maxX, n.x);
        int count = 0;
        for (RuleNode n : g.nodes) if (Math.abs(n.x - maxX) < 1f) count++;
        return count * 170f;
    }

    private static JsonElement toJsonValue(Object v) {
        if (v == null) return com.google.gson.JsonNull.INSTANCE;
        if (v instanceof Number num) return new JsonPrimitive(num);
        if (v instanceof Boolean b) return new JsonPrimitive(b);
        if (v instanceof double[] arr) {
            JsonArray a = new JsonArray();
            for (double d : arr) a.add(d);
            return a;
        }
        return new JsonPrimitive(String.valueOf(v));
    }

    private static String ok(String summary) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        o.addProperty("summary", summary);
        return o.toString();
    }

    private static String err(String message) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", message);
        return o.toString();
    }

    private static String optStr(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return (e == null || e.isJsonNull()) ? null : (e.isJsonPrimitive() ? e.getAsString() : null);
    }

    private static int optInt(JsonObject o, String k, int def) {
        JsonElement e = o.get(k);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) return def;
        return (int) Math.round(e.getAsDouble());
    }

    private static JsonObject optObj(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return (e != null && e.isJsonObject()) ? e.getAsJsonObject() : null;
    }

    private static boolean isNumber(JsonElement e) {
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber();
    }
}
