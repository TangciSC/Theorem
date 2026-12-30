package com.morescript.tools.nodegraph;

import com.morescript.tools.assemblage.Assemblage;
import com.morescript.tools.assemblage.brush.BlueprintExporter;
import com.morescript.tools.assemblage.brush.BlueprintItem;
import com.morescript.tools.nodegraph.RuleGraphModel.NodeTypeDef;
import com.morescript.tools.nodegraph.RuleGraphModel.PortDef;
import com.morescript.tools.nodegraph.RuleGraphModel.PortType;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleGraph;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleLink;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleNode;
import com.morescript.tools.nodegraph.RuleGraphModel.WidgetKind;
import com.morescript.tools.nodegraph.RuleGraphModel.WidgetSpec;
import com.morescript.tools.timeline.Timeline;
import com.morescript.tools.timeline.TimelineWindow;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.morescript.ide.MoreScriptConfig;
import com.morescript.i18n.I18n;
import com.morescript.ui.ImGuiSafe;
import com.morescript.ui.MsWindowScope;
import com.morescript.ui.MsWindowState;

import imgui.moulberry92.ImDrawList;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.flag.ImDrawFlags;
import imgui.moulberry92.flag.ImGuiKey;
import imgui.moulberry92.flag.ImGuiStyleVar;
import imgui.moulberry92.flag.ImGuiWindowFlags;
import imgui.moulberry92.type.ImString;


import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 游戏内节点图编辑器 —— 演示版（组合规则可视化编辑）。
 *
 * 视觉: ImDrawList 手绘 —— 点阵网格 / 圆角节点(类别配色标题栏) /
 *       类型配色端口(实心圆) / 贝塞尔采样平滑连线 / 金色选中描边。
 * 交互: 中键平移 / 滚轮缩放(经工具 SCROLL 转发) / 节点拖拽 /
 *       端口拖拽连线(类型校验) / 单击选中 / 右键菜单 / Delete 删除 / 撤销重做。
 * 数据: RuleGraph 序列化为 JSON, 保存至 config/morescript/nodegraph/。
 *
 * 节点端口类型: BOOL / NODE_DATA / DIRECTION / TRANSFORM —— 连线只能同类型。
 */
public class NodeEditorWindow {

    private static final MsWindowState STATE = new MsWindowState("nodeeditor");

    // ==================================================================
    // 数据模型
    // ==================================================================

    private static final int COL_CANVAS_BG   = 0xFF1A1A1F;
    private static final int COL_GRID        = 0xFF2E2E36;
    private static final int COL_NODE_BG     = 0xFF26262E;
    private static final int COL_NODE_BORDER = 0xFF3A3A44;
    private static final int COL_SEL_BORDER  = 0xFFFFD54A;
    private static final int COL_TEXT        = 0xFFE8E8EE;
    private static final int COL_TEXT_DIM    = 0xFF9A9AA6;
    private static final int COL_TITLE_TEXT  = 0xFFFFFFFF;
    private static final int COL_LINK_HOVER  = 0xFFE8C36A;

    private int portColor(RuleGraphModel.PortType t) {
        return switch (t) {
            case BOOL -> 0xFFEF4444;
            case NODE_DATA -> 0xFF22C55E;
            case DIRECTION -> 0xFFEAB308;
            case TRANSFORM -> 0xFF3B82F6;
            case PART -> 0xFF14B8A6;
            case NUMBER -> 0xFFF97316;
            case VECTOR -> 0xFF06B6D4;
        };
    }
    private int linkColor(RuleGraphModel.PortType t) {
        int c = portColor(t);
        return (c & 0x00FFFFFF) | 0xB3000000; // 70% 透明度
    }

    // ==================================================================
    // 布局常量
    // ==================================================================

    /* 节点宽度动态计算(nodeWidthPx), 原 NODE_W=260f 常量已移除 */
    private static final float TITLE_H = 28f;
    private static final float ROW_H = 24f;
    /** 标题条与第一行之间的间隙(世界单位): 防止首行控件与标题条颜色重叠。 */
    private static final float TOP_GAP = 4f;
    private static final float NODE_PAD = 8f;
    private static final float PORT_R = 5f;
    private static final float PORT_HIT_R = 10f;
    /** 端口命中半径平方(随缩放, 下限 5px 防缩小时不可点)。 */
    private boolean portHit(float mx, float my, float px, float py) {
        float hr = Math.max(PORT_HIT_R * zoom, 5f * zoom);
        float dx = mx - px, dy = my - py;
        return dx * dx + dy * dy < hr * hr;
    }
    private static final float LINK_WIDTH = 2.2f;

    /** 输入端口是否有连线(有值传入)。 */
    private boolean portConnected(RuleNode n, int portIdx) {
        for (RuleLink l : graph.links) {
            if (l.toNode == n.id && l.toPort == portIdx) return true;
        }
        return false;
    }

    /** 行高(世界单位): 以未缩放基准字体 + FramePadding 计算, 屏幕行距 = rowH()*zoom。 */
    private float rowH() {
        return Math.max(ROW_H, fontBaseH + 2f * framePadY + 2f);
    }

    /** 基准字体大小与帧 padding(render() 开头在未缩放窗口缓存一次)。 */
    private float fontBaseH = -1f;
    private float framePadY = -1f;
    private int baseFontSize = -1;

    /** 节点总行数 = max(端口行数, 控件最大行+1)(行数由注册表描述驱动)。 */
    private float nodeHeight(RuleNode n) {
        NodeTypeDef d = RuleGraphModel.defOf(n.type);
        // CURVE 控件内嵌图: 通道行+zoom 行(2 行) + 曲线区(3 行) = 5 行, 从 widget row 起占满 —
        // 注册表仅记 1 行, 补足余量防溢出节点体(仅影响含 CURVE widget 的节点)
        float extraRows = 0f;
        for (WidgetSpec w : d.widgets()) {
            if (w.kind() == WidgetKind.CURVE) {
                extraRows = 4f;
                break;
            }
        }
        return TITLE_H + TOP_GAP +
            (Math.max(d.portRows(), d.maxWidgetRow() + 1) + extraRows) * rowH() + NODE_PAD;
    }

    // ==================================================================
    // 画布状态
    // ==================================================================

    private float panX = 0f, panY = 0f, zoom = 1f;
    private float canvasW = 0f, canvasH = 0f;
    /**
     * 画布本帧是否被鼠标悬停（每帧在 renderCanvas 里更新）。
     *
     * <p>滚轮作用域判定用它：SCROLL 是渲染之外经工具转发的，只能读上一帧的值 ——
     * 滚轮是连续动作，差一帧无感。
     */
    private boolean canvasHovered = false;

    private float[] worldToScreen(float wx, float wy) {
        return new float[]{ wx * zoom + panX, wy * zoom + panY };
    }
    private float[] screenToWorld(float sx, float sy) {
        return new float[]{ (sx - panX) / zoom, (sy - panY) / zoom };
    }

    // 端口屏幕位置(画布相对坐标; y 偏移整体乘 zoom, 与节点体/标题条缩放一致)
    private float[] inputPortPos(RuleNode n, int idx) {
        float[] p = worldToScreen(n.x, n.y);
        return new float[]{ p[0], p[1] + (TITLE_H + TOP_GAP + idx * rowH() + rowH() / 2f) * zoom };
    }
    private float[] outputPortPos(RuleNode n, int idx) {
        float[] p = worldToScreen(n.x, n.y);
        return new float[]{ p[0] + screenNodeWidth(n), p[1] + (TITLE_H + TOP_GAP + idx * rowH() + rowH() / 2f) * zoom };
    }

    // ==================================================================
    // 图状态
    // ==================================================================

    private final RuleGraph graph = new RuleGraph();

    // ---- 节点预览(预览节点: 上方常驻贴片, 纹理/求值缓存由 NodeGraphPreview 管理) ----
    private final NodeGraphPreview preview = new NodeGraphPreview();

    // ---- 色带/曲线编辑器状态 ----
    private final com.morescript.ui.RampEditor.State rampState = new com.morescript.ui.RampEditor.State();
    private int curveSel = -1, curveDrag = -1;
    private long curveMask = 0L;   // 多选掩码(位 i = 点 i 选中, Blender CUMA_SELECT 语义); curveSel 为活动点
    private float curvePanLastX, curvePanLastY;   // 视图平移拖动上一帧鼠标
    private final java.util.Map<Integer, double[]> curveViews = new java.util.HashMap<>();   // 每节点视图矩形 [x0,y0,x1,y1]
    private boolean widgetCaptured = false;   // 色带/曲线点击捕获: 拖动期间抑制节点交互
    private static final int PREVIEW_W = RuleGraphModel.PREVIEW_SIZE, PREVIEW_H = RuleGraphModel.PREVIEW_SIZE;

    private final ImString graphNameBuf = new ImString(64);

    /**
     * TEXT 控件的持久输入缓冲，键 = {@code nodeId + ":" + propKey}。
     *
     * <p><b>为什么必须持久化</b>：{@code ImGui.inputText} 编辑的是缓冲对象本身。
     * 若每帧新建缓冲并只用 props 初始化，用户输入会在下一帧被 props 的旧值覆盖 ——
     * 表现为"光标一直在，但字打不进去"。这是 ImGui 文本输入的经典陷阱。
     *
     * <p>容量受 {@link #TEXT_BUF_LIMIT} 限制；超出时整体清空（重建代价 = 一次拷贝）。
     */
    private final java.util.Map<String, ImString> textBufs = new java.util.HashMap<>();

    /** 文本缓冲上限（防大量节点累积）。 */
    private static final int TEXT_BUF_LIMIT = 128;

    /** 各文本控件最后一次被编辑的帧号：用于区分"编辑中"与"被外部改动"。 */
    private final java.util.Map<String, Integer> lastTextEditFrame = new java.util.HashMap<>();

    /** 控件渲染失败计数（键 = nodeId:propKey），用于日志节流，防止每帧刷屏。 */
    private final java.util.Map<String, Integer> widgetFailures = new java.util.HashMap<>();

    /** 同一控件最多重复记录几次失败。 */
    private static final int WIDGET_FAILURE_LIMIT = 5;

    /** 「导出为手持方块」的结果提示(状态栏右侧临时顶替操作提示, 到期自动让位)。 */
    private String exportMessage = "";
    private long exportMessageUntil = 0L;
    private int nextNodeId = 1;
    private int nextLinkId = 1;

    private RuleNode nodeOf(int id) {
        for (RuleNode n : graph.nodes) if (n.id == id) return n;
        return null;    }
    private RuleLink linkOf(int id) {
        for (RuleLink l : graph.links) if (l.id == id) return l;
        return null;
    }

    /** 端口类型: 注册表 outputType 函数优先(常量节点输出随 props.type 参数化), 否则静态定义。 */
    private RuleGraphModel.PortType effectivePortType(RuleNode n, boolean output, int idx) {
        NodeTypeDef d = RuleGraphModel.defOf(n.type);
        if (output && d.outputType() != null) return d.outputType().outputType(n, idx);
        List<PortDef> ports = output ? d.outputs() : d.inputs();
        return ports.get(idx).type();
    }

    /** 连线类型兼容: 相同类型 或数值族(NUMBER/VECTOR)隐式互转(Blender 语义: 标量广播/矢量均值), BOOL->NUMBER。 */
    private boolean portTypesCompatible(RuleGraphModel.PortType from, RuleGraphModel.PortType to) {
        if (from == to) return true;
        if (from == RuleGraphModel.PortType.BOOL && to == RuleGraphModel.PortType.NUMBER) return true;
        boolean fromNum = from == RuleGraphModel.PortType.NUMBER || from == RuleGraphModel.PortType.VECTOR;
        boolean toNum = to == RuleGraphModel.PortType.NUMBER || to == RuleGraphModel.PortType.VECTOR;
        return fromNum && toNum;
    }

    /** 连线两端节点存在且端口索引在界内(防反序列化越界崩溃)。 */
    private boolean linkPortsValid(RuleLink l) {
        RuleNode fn = nodeOf(l.fromNode), tn = nodeOf(l.toNode);
        if (fn == null || tn == null) return false;
        NodeTypeDef fd = RuleGraphModel.defOf(fn.type), td = RuleGraphModel.defOf(tn.type);
        return l.fromPort >= 0 && l.fromPort < fd.outputs().size()
            && l.toPort >= 0 && l.toPort < td.inputs().size();
    }
    /** 丢弃非法连线(加载/撤销后调用)。 */
    private void sanitizeLinks() {
        graph.links.removeIf(l -> !linkPortsValid(l));
    }

    // ==================================================================
    // 交互状态
    // ==================================================================

    private enum Drag { NONE, NODE, LINK, PAN, BOX }
    private Drag drag = Drag.NONE;
    /** PAN 平移使用的鼠标键(0=左键空白拖动, 2=中键)。 */
    private int panButton = 2;
    private int dragNodeId = -1;
    private int linkFromNode = -1, linkFromPort = -1;
    /** 节点拖拽首次移动时已压撤销快照(避免每次 delta 都压栈)。 */
    private boolean nodeDragUndoed = false;
    private int selectedNodeId = -1;
    private int selectedLinkId = -1;
    /** 多选集合(selectedNodeId 仍为活动节点, 用于拖拽/对齐/删除)。 */
    private final Set<Integer> selectedNodes = new HashSet<>();
    private float gridSize = 20f;
    // 框选状态
    private boolean boxSelecting;
    private float boxStartX, boxStartY, boxEndX, boxEndY;
    // 多节点拖拽原点
    private final Map<Integer, float[]> dragOrigins = new HashMap<>();
    private float dragStartWorldX, dragStartWorldY;
    /** 100% 基准布局缓存(画布内所有屏幕尺寸 = 基准值 × zoom)。 */
    private final Map<Integer, Float> baseNodeWidths = new HashMap<>();
    private final Map<Integer, Float> baseNodeHeights = new HashMap<>();
    private final Map<Integer, Float> baseInputPads = new HashMap<>();
    private final Map<Integer, Float> baseOutputPads = new HashMap<>();
    private float addMenuWorldX, addMenuWorldY;
    private int hoverNode = -1, hoverPort = -1;
    private boolean hoverPortOut = false;
    private boolean dirty = false;
    /**
     * AI 面板与本编辑器的桥：AI 改图前拍撤销快照、改完标脏并刷新预览。
     *
     * <p>放在字段初始化里是因为它只捕获 {@code this}，无需构造期注入；
     * 这样 {@code pushUndo()} 的私有性也得以保留（不必为 AI 放开访问）。
     */
    private final com.morescript.tools.nodegraph.ai.AiPanel.UndoBridge aiBridge =
        new com.morescript.tools.nodegraph.ai.AiPanel.UndoBridge() {
            @Override public void pushUndo() { NodeEditorWindow.this.pushUndo(); }
            @Override public void onGraphChanged() {
                dirty = true;
                preview.invalidateEvalCache();
                preview.invalidateAllPreviews();
            }
        };
    /** 本帧节点体内嵌属性控件矩形(画布相对坐标, 输入仲裁用)。 */
    private final List<float[]> widgetRects = new ArrayList<>();

    private boolean widgetAt(float mx, float my) {
        for (float[] r : widgetRects) {
            if (mx >= r[0] && mx <= r[2] && my >= r[1] && my <= r[3]) return true;
        }
        return false;
    }

    // ==================================================================
    // 撤销/重做
    // ==================================================================

    private final List<String> undoStack = new ArrayList<>();
    private final List<String> redoStack = new ArrayList<>();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /**
     * 把运行时关键帧数据同步进图对象，使随后 {@code GSON.toJson(graph)} 的归档包含动画。
     *
     * <p>只在 `anim` 字段仍是**同一个 map 引用**时跳过：正常编辑过程中二者共享同一引用
     * （{@code rawChannels()} 返回内部 map），因此这里是零成本的；
     * 仅在一次撤销/装载把这个引用换成新对象后才真正赋值。
     *
     * <p>这样"关键帧进撤销栈"不需要单独的栈：撤销快照本来就序列化整个 {@code graph}。
     */
    private void captureAnimIntoGraph() {
        var anim = com.morescript.tools.nodegraph.anim.AnimationData.get();
        if (graph.anim != anim.rawChannels()) {
            graph.anim = anim.rawChannels();
        }
    }

    /** 从图对象恢复运行时关键帧数据（撤销/重做时调用）。 */
    private void restoreAnimFromGraph() {
        com.morescript.tools.nodegraph.anim.AnimationData.get().installFromRaw(graph.anim);
    }

    private void pushUndo() {
        // 属性变化: 预览端口驱动值可能变化, 按需重建(保留旧纹理防闪烁)
        preview.invalidateAllPreviews();
        preview.invalidateEvalCache();   // 图内容/属性变化: 求值缓存失效
        captureAnimIntoGraph();          // 关键帧也进快照（否则 Ctrl+Z 回退不了动画）
        undoStack.add(GSON.toJson(graph));
        if (undoStack.size() > 50) undoStack.remove(0);
        redoStack.clear();
    }
    private void undo() {
        if (undoStack.isEmpty()) return;
        captureAnimIntoGraph();
        redoStack.add(GSON.toJson(graph));
        RuleGraph g = GSON.fromJson(undoStack.remove(undoStack.size() - 1), RuleGraph.class);
        RuleGraphProps.normalizeGraph(g);   // Gson 会退化 props 中的 double[]/RampStop/curves
        graph.nodes.clear(); graph.nodes.addAll(g.nodes);
        graph.links.clear(); graph.links.addAll(g.links);
        graph.anim = g.anim;
        graph.name = g.name;
        graphNameBuf.set(graph.name);
        restoreAnimFromGraph();
        selectedNodeId = -1; selectedLinkId = -1;
        selectedNodes.clear();
        resetDragState();   // 拖拽中撤销: 端口/节点引用可能失效, 强制复位
        sanitizeLinks();
        recomputeIds();
        dirty = true;
        preview.invalidateEvalCache();
        preview.invalidateAllPreviews();   // 图结构变化: 预览按需重建(保留旧纹理防闪烁)
    }
    private void redo() {
        if (redoStack.isEmpty()) return;
        captureAnimIntoGraph();
        undoStack.add(GSON.toJson(graph));
        RuleGraph g = GSON.fromJson(redoStack.remove(redoStack.size() - 1), RuleGraph.class);
        RuleGraphProps.normalizeGraph(g);   // Gson 会退化 props 中的 double[]/RampStop/curves
        graph.nodes.clear(); graph.nodes.addAll(g.nodes);
        graph.links.clear(); graph.links.addAll(g.links);
        graph.anim = g.anim;
        graph.name = g.name;
        graphNameBuf.set(graph.name);
        restoreAnimFromGraph();
        selectedNodeId = -1; selectedLinkId = -1;
        selectedNodes.clear();
        resetDragState();
        sanitizeLinks();
        recomputeIds();
        dirty = true;
        preview.invalidateEvalCache();
        preview.invalidateAllPreviews();   // 图结构变化: 预览按需重建(保留旧纹理防闪烁)
    }

    /** 撤销/重做后复位拖拽状态(节点/端口引用可能已失效)。 */
    private void resetDragState() {
        drag = Drag.NONE;
        panButton = 2;
        dragNodeId = -1;
        linkFromNode = -1;
        linkFromPort = -1;
        nodeDragUndoed = false;
        dragOrigins.clear();
        boxSelecting = false;
    }
    private void recomputeIds() {
        int mn = 0, ml = 0;
        for (RuleNode n : graph.nodes) mn = Math.max(mn, n.id);
        for (RuleLink l : graph.links) ml = Math.max(ml, l.id);
        nextNodeId = mn + 1; nextLinkId = ml + 1;
    }

    // ==================================================================
    // 打开/入口
    // ==================================================================

    public void open() {
        STATE.open();
        gridSize = MoreScriptConfig.getNodeGraphGridSize();
        resetDragState();   // 关闭期间释放事件可能被消费, 重开复位
        NodeGraphPersistence.invalidateRuleCache();
        // 方案/蓝图列表保持最新(编辑器属性下拉依赖 Assemblage.schemeFiles)
        com.morescript.client.ModContext.INSTANCE.assemblage.refreshSchemes();
        com.morescript.client.ModContext.INSTANCE.assemblage.refreshList();
        // 首帧画布尺寸兜底(工具栏的"适应"按钮等使用 canvasW/H)
        if (canvasW < 1f) canvasW = 800f;
        if (canvasH < 1f) canvasH = 500f;
        // 节点库已清空: 打开空画布
        if (graph.nodes.isEmpty()) {
            graph.name = I18n.get("graph_editor.default_name");
            graphNameBuf.set(graph.name);
        }
    }
    public void close() {
        STATE.close();
        resetDragState();
        selectedNodes.clear();
        // 立即释放全部节点预览纹理(GL 资源, 窗口关闭后不再绘制)
        preview.releaseAllPreviewsNow();
    }
    public boolean isOpen() { return STATE.isOpen(); }

    /** 编辑器图对象(笔刷输出工具等消费方引用同一对象, 内容变化自动跟随)。 */
    public RuleGraph getGraph() { return graph; }

    /**
     * 是否由本窗口「吃掉」这次滚轮事件（缩放动作<b>不</b>在这里做）。
     *
     * <p>缩放由 {@link #renderCanvas()} 直接读 ImGui 的滚轮量完成 —— Axiom 的 SCROLL
     * 转发链路要求工具处于激活态、还要经过工具分发，实测在窗口内滚轮完全不生效。
     * 本方法只负责让调用方返回 {@code USED_STOP}，把这次滚轮从 Axiom 的视野缩放里摘出来，
     * 避免"画布缩放 + 视野缩放"同时发生。
     */
    public boolean consumesScroll() {
        return STATE.isOpen() && canvasHovered;
    }

    // ==================================================================
    // 示例图
    // ==================================================================



    // ==================================================================
    // 保存 / 加载(文件 IO 委托 NodeGraphPersistence, 本类只处理图状态变更)
    // ==================================================================

    private void saveGraph() {
        if (NodeGraphPersistence.saveToFile(graph, graphNameBuf.get() != null ? graphNameBuf.get() : "")) {
            dirty = false;
        }
    }

    private void loadGraphFrom(String name) {
        RuleGraph g = NodeGraphPersistence.loadFromFile(name);
        if (g == null) return;
        graph.nodes.clear(); graph.nodes.addAll(g.nodes);
        graph.links.clear(); graph.links.addAll(g.links);
        graph.name = g.name == null ? name : g.name;
        graphNameBuf.set(graph.name);
        // 关键帧数据跟着图走：装载进运行时单例（损坏条目会被跳过，不会让图打不开）
        int animChannels = com.morescript.tools.nodegraph.anim.AnimationData.get().installFromRaw(g.anim);
        if (animChannels > 0) {
            System.out.println("[MoreScript] 已装载 " + animChannels + " 条关键帧通道: " + graph.name);
        }
        sanitizeLinks();
        recomputeIds();
        selectedNodeId = -1; selectedLinkId = -1;
        selectedNodes.clear();
        dirty = false;
        preview.invalidateEvalCache();
        preview.invalidateAllPreviews();
        NodeGraphPersistence.invalidateRuleCache();
    }

    // ==================================================================
    // 导出为手持方块(BlueprintItem 的入口)
    // ==================================================================

    /**
     * 「导出为手持方块」：当前图先存盘，再给玩家一件引用该图名的物品。
     *
     * <p>图名的来源就是工具栏的规则名输入框（{@code graphNameBuf}），和"保存"按钮同一个
     * 来源 —— 避免出现"保存叫 A、导出叫 B"的两套名字。
     *
     * <p>先存盘是必须的：物品里存的是**引用**（图名），而 {@code BlueprintItem.tryPlace}
     * 会按名字去 {@code config/morescript/nodegraph/} 找文件。名字还要过一遍
     * {@link BlueprintExporter#sanitizeName}，因为落盘文件名会被清洗掉非法字符，
     * 带着非法字符的名字写进物品就永远找不到文件（右键无反应且无报错）。
     */
    private void exportToItem() {
        if (!BlueprintItem.hasItemOutput(graph)) {
            // 没有 item_output 节点: 导出的物品右键不会做任何事, 直接拦住并提示
            setExportMessage(I18n.get("graph_editor.export_need_output"));
            return;
        }
        String name = graphNameBuf.get();
        name = name == null ? "" : name.trim();
        if (name.isEmpty()) name = I18n.get("graph_editor.default_name");
        String safe = BlueprintExporter.sanitizeName(name);
        if (safe == null || !NodeGraphPersistence.saveToFile(graph, safe)) {
            setExportMessage(I18n.get("graph_editor.export_failed"));
            return;
        }
        graphNameBuf.set(safe);   // 让工具栏显示的名字与实际落盘的文件名一致
        dirty = false;
        if (BlueprintExporter.giveToPlayer(safe)) {
            setExportMessage(I18n.get("graph_editor.export_done", safe));
        } else {
            setExportMessage(I18n.get("graph_editor.export_failed"));
        }
    }

    /** 设置导出结果提示（状态栏右侧显示若干秒后自动让位给操作提示）。 */
    private void setExportMessage(String msg) {
        exportMessage = msg == null ? "" : msg;
        exportMessageUntil = System.currentTimeMillis() + 6000L;
    }

    // ==================================================================
    // 主渲染
    // ==================================================================

    public void render() {
        if (!STATE.isOpen()) return;
        // 在未缩放窗口(EditorUI)缓存字体基准: 字号 = 帧高 - 2*paddingY(padding 不随窗口字体缩放)
        if (fontBaseH < 0f) {
            framePadY = ImGui.getStyle().getFramePaddingY();
            fontBaseH = ImGui.getFrameHeight() - 2f * framePadY;
            baseFontSize = Math.max(1, ImGui.getFontSize());
        }
        // 窗口尺寸只用首次默认值：不做"跟随 MC 窗口缩放"（用户明确不需要这个行为）。
        ImGui.setNextWindowSizeConstraints(760f, 480f, Float.MAX_VALUE, Float.MAX_VALUE);
        // 窗口内容是按「正好填满」设计的（工具栏 + 画布 + 状态栏），不需要滚动：
        //   NoScrollbar       —— 内容比可用高度多出几像素时 ImGui 就会挂上滚动条，
        //                        那条滑轨既难看，鼠标停上去还会把滚轮吃掉（视野/画布都不缩放）。
        //   NoScrollWithMouse —— 兜底：滚轮不再被这个窗口消费。
        MsWindowScope.frame(STATE, I18n.get("graph_editor.title"), 1100f, 700f,
                ImGuiWindowFlags.NoScrollbar | ImGuiWindowFlags.NoScrollWithMouse, () -> {
            // 滚轮作用域判定：直接拿「窗口矩形」与「鼠标位置」比。
            // 【为什么不用 ImGui.isWindowHovered()】子窗口的 hover 受 ImGui 内部 HoveredWindow
            // 计算影响，在画布上会漏判 —— 那样 canvasHovered 恒为 false，滚轮完全不生效。
            // 矩形判定只依赖位置与尺寸，稳定可靠。
            float wpx = ImGui.getWindowPosX(), wpy = ImGui.getWindowPosY();
            float wsw = ImGui.getWindowSizeX(), wsh = ImGui.getWindowSizeY();
            float mpx = ImGui.getMousePosX(), mpy = ImGui.getMousePosY();
            canvasHovered = mpx >= wpx && mpx <= wpx + wsw && mpy >= wpy && mpy <= wpy + wsh;

            renderToolbar();
            ImGui.separator();

            float winH = ImGui.getWindowHeight();
            float usedTop = ImGui.getCursorPosY();   // 工具栏 + 分隔线已占用的高度（窗口坐标）
            // 状态栏高度按当前字体**实测**，不再写死 26 —— 字体或 GUI 缩放一变那个常量就不准。
            float statusH = ImGui.getTextLineHeight() + ImGui.getStyle().getItemSpacingY();
            float sep = ImGui.getStyle().getItemSpacingY();
            // 内容区下限（窗口坐标）：比 getContentRegionAvailY() 少一层推算，直接就是"能用到哪"。
            //   mainH = 内容区下限 - 顶部已用 - 状态栏区（含它上方那条分隔线）
            float contentBottom = ImGui.getWindowContentRegionMaxY();
            float mainH = Math.max(60f, contentBottom - usedTop - statusH - sep);
            int canvasHostFlags = ImGuiWindowFlags.NoScrollbar | ImGuiWindowFlags.NoScrollWithMouse;
            // ⚠️ 必须用 **5 参数**重载：4 参数版的 beginChild(String,float,float,int) 里那个 int 是
            // ImGuiChildFlags（新 API）。把 NoScrollbar(8)|NoScrollWithMouse(16)=24 传进去会被解释成
            // ResizeY(8)|AutoResizeX(16)，window_flags 反而变成 0 —— 高度参数因此不按预期生效。
            // 5 参数版 (child_flags, window_flags) 语义明确，child_flags 传 0。
            // 宽度传 0 = 占满剩余宽度。
            ImGui.beginChild("##canvasHost", 0f, mainH, 0, canvasHostFlags);
            renderCanvas();
            ImGui.endChild();

            // 底: 状态栏(Blender 风格)
            ImGui.separator();
            renderStatusBar();
        });

        // AI 面板必须在这里渲染 —— 即**节点编辑器窗口之外**。
        //
        // 原因（用户实测 bug）：AI 面板是个独立顶层窗口，原先我把它放在上面 begin()/end() 的
        // **内部**调用，等于在"节点编辑器窗口还开着"的时候又开一个窗口。两者被 dock 到同一
        // 区域时，ImGui 的窗口层级会在帧内来回翻转 —— 表现为整个界面闪烁且所有控件点不动。
        // 顶层窗口必须与其它顶层窗口平级，嵌套开启是非法用法。
        //
        // 放在这里还有个好处：节点编辑器关闭时 AI 面板仍可见（agent 继续推进），
        // 用户可以一边看日志一边操作别处。
        com.morescript.tools.nodegraph.ai.AiPanel.render(graph, aiBridge);
    }

    // ==================================================================
    // 色带编辑器(ColorRamp)
    // ==================================================================

    private int rampInterp(RuleNode n) {
        return switch (RuleGraphModel.strProp(n, "interp", "linear")) {
            case "ease" -> ColorFunc.RAMP_INTERP_EASE;
            case "constant" -> ColorFunc.RAMP_INTERP_CONSTANT;
            case "bspline" -> ColorFunc.RAMP_INTERP_BSPLINE;
            case "cardinal" -> ColorFunc.RAMP_INTERP_CARDINAL;
            default -> ColorFunc.RAMP_INTERP_LINEAR;
        };
    }

    private int rampMode(RuleNode n) {
        String m = RuleGraphModel.strProp(n, "color_mode", "rgb");
        return "hsv".equals(m) ? ColorFunc.RAMP_MODE_HSV : "hsl".equals(m) ? ColorFunc.RAMP_MODE_HSL
            : ColorFunc.RAMP_MODE_RGB;
    }

    private double clamp01(double v) {
        return v < 0.0 ? 0.0 : Math.min(v, 1.0);
    }

    private void sortCurve(java.util.List<double[]> pts) {
        pts.sort((a, b) -> Double.compare(a[0], b[0]));
    }

    // ---- 自动手柄(Blender 平滑手柄近似): 新点创建时应用 ----
    /** 重算点 i 的自动手柄并保持 7 元素结构(第 7 元素保留 0, 兼容旧序列化)。 */
    private void applyAutoHandles(java.util.List<double[]> pts, int i) {
        double[] p = pts.get(i);
        double[] h = ColorFunc.autoHandles(pts, i);
        // autoHandles 返回 [x, y, hx1, hy1, hx2, hy2]: 手柄取 h[2..5]
        pts.set(i, new double[]{ p[0], p[1], h[2], h[3], h[4], h[5], 0.0 });
    }

    /** 缩放后钳制视图到曲线域 [0,1]²(Blender curvemap_zoom clamp 语义, 阈值 0.01):
     *  视图边缘接近域边界时吸附, 防止缩小后视图超出域、暴露到无控制点的区域。 */
    private void clampCurveView(double[] view) {
        final double th = 0.01;
        if (view[0] < th) view[0] = 0.0;
        if (view[1] < th) view[1] = 0.0;
        if (view[2] > 1.0 - th) view[2] = 1.0;
        if (view[3] > 1.0 - th) view[3] = 1.0;
    }

    private int curveChannel(RuleNode n) {
        return switch (RuleGraphModel.strProp(n, "channel", "r")) {
            case "c" -> 3;
            case "g" -> 1;
            case "b" -> 2;
            default -> 0;
        };
    }

    // ==================================================================
    // 工具栏
    // ==================================================================

    private void renderToolbar() {
        // 左组: 图名 / 文件操作 / 库开关
        ImGuiSafe.text(I18n.get("graph_editor.rule_name"));
        ImGui.sameLine();
        ImGui.setNextItemWidth(120f);
        ImGui.inputText("##gname", graphNameBuf);
        ImGui.sameLine();
        if (ImGui.button(I18n.get("graph_editor.save"))) { saveGraph(); }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("graph_editor.new"))) { pushUndo(); graph.nodes.clear(); graph.links.clear(); selectedNodeId = -1; selectedLinkId = -1; selectedNodes.clear(); dirty = true; preview.releaseAllPreviews(); }
        ImGui.sameLine();
        List<String> ruleFiles = NodeGraphPersistence.listRules();
        if (!ruleFiles.isEmpty()) {
            ImGui.pushID("loadrule");
            ImGui.setNextItemWidth(110f);
            if (ImGui.beginCombo("##load", I18n.get("graph_editor.load"))) {
                for (String name : ruleFiles) {
                    if (ImGui.selectable(name)) {
                        pushUndo();
                        loadGraphFrom(name);
                        selectedNodes.clear();
                    }
                }
                ImGui.endCombo();
            }
            ImGui.popID();
            ImGui.sameLine();
        }
        if (ImGui.button(I18n.get("graph_editor.clear"))) { pushUndo(); graph.nodes.clear(); graph.links.clear(); selectedNodeId = -1; selectedLinkId = -1; selectedNodes.clear(); dirty = true; preview.releaseAllPreviews(); }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("graph_editor.export_item"))) exportToItem();
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("graph_editor.export_item_tip"));
        ImGui.sameLine();
        if (ImGui.button(I18n.get("graph_editor.ai.button"))) {
            com.morescript.tools.nodegraph.ai.AiPanel.toggle();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("graph_editor.ai.button_tip"));
        ImGui.sameLine();
        if (ImGui.button(I18n.get("graph_editor.timeline.open"))) {
            TimelineWindow.toggle();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("graph_editor.timeline.open_tip"));

        // 右组: 视图/布局/预览/吸附; 空间不足自动换行
        float rightW = toolbarTextWidth(I18n.get("graph_editor.preview_toggle")) + toolbarTextWidth(I18n.get("graph_editor.snap_toggle"))
            + toolbarTextWidth(I18n.get("graph_editor.auto_layout")) + toolbarTextWidth(I18n.get("graph_editor.align"))
            + toolbarTextWidth(I18n.get("graph_editor.center_selected")) + toolbarTextWidth(I18n.get("graph_editor.zoom_out"))
            + toolbarTextWidth(I18n.get("graph_editor.zoom_in")) + toolbarTextWidth(I18n.get("graph_editor.zoom_100"))
            + toolbarTextWidth(I18n.get("graph_editor.fit")) + 180f;
        float posX = ImGui.getCursorPosX();
        float maxX = ImGui.getWindowContentRegionMaxX();
        if (posX + rightW + 6f > maxX) ImGui.newLine();
        else ImGui.sameLine();

        boolean prev = MoreScriptConfig.isNodeGraphPreviews();
        if (ImGui.checkbox(I18n.get("graph_editor.preview_toggle"), prev)) {
            MoreScriptConfig.setNodeGraphPreviews(!prev);
            MoreScriptConfig.saveConfig();
        }
        ImGui.sameLine();
        boolean snap = MoreScriptConfig.isNodeGraphSnap();
        if (ImGui.checkbox(I18n.get("graph_editor.snap_toggle"), snap)) {
            MoreScriptConfig.setNodeGraphSnap(!snap);
            MoreScriptConfig.saveConfig();
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("graph_editor.auto_layout"))) autoLayout();
        ImGui.sameLine();
        if (ImGui.button(I18n.get("graph_editor.align"))) ImGui.openPopup("##nodeAlignPopup");
        renderAlignPopup();
        ImGui.sameLine();
        if (ImGui.button(I18n.get("graph_editor.center_selected"))) frameSelected();
        ImGui.sameLine();
        float zcX = Math.max(1f, canvasW) / 2f, zcY = Math.max(1f, canvasH) / 2f;
        if (ImGui.button(I18n.get("graph_editor.zoom_out"))) zoomAt(zcX, zcY, -1f);
        ImGui.sameLine();
        if (ImGui.button(I18n.get("graph_editor.zoom_in"))) zoomAt(zcX, zcY, 1f);
        ImGui.sameLine();
        if (ImGui.button(I18n.get("graph_editor.zoom_100"))) resetZoom(zcX, zcY);
        ImGui.sameLine();
        if (ImGui.button(I18n.get("graph_editor.fit"))) frameAllNodes();

        if (ImGui.isWindowFocused()) {
            if (ImGui.isKeyPressed(ImGuiKey.Z) && ImGui.getIO().getKeyCtrl()) undo();
            if (ImGui.isKeyPressed(ImGuiKey.Y) && ImGui.getIO().getKeyCtrl()) redo();
            if (ImGui.isKeyPressed(ImGuiKey.Delete)) {
                if (!selectedNodes.isEmpty()) deleteSelectedNodes();
                else if (selectedNodeId >= 0) deleteNode(selectedNodeId);
                else if (selectedLinkId >= 0) deleteLink(selectedLinkId);
            }
        }
    }

    private float toolbarTextWidth(String s) {
        return ImGui.calcTextSizeX(s) + 20f;
    }

    private void renderAlignPopup() {
        if (!ImGui.beginPopup("##nodeAlignPopup")) return;
        if (selectedNodes.size() > 1) {
            if (ImGui.menuItem(I18n.get("graph_editor.align_left"))) { pushUndo(); alignSelected(0); }
            if (ImGui.menuItem(I18n.get("graph_editor.align_center_h"))) { pushUndo(); alignSelected(1); }
            if (ImGui.menuItem(I18n.get("graph_editor.align_right"))) { pushUndo(); alignSelected(2); }
            ImGui.separator();
            if (ImGui.menuItem(I18n.get("graph_editor.align_top"))) { pushUndo(); alignSelected(3); }
            if (ImGui.menuItem(I18n.get("graph_editor.align_center_v"))) { pushUndo(); alignSelected(4); }
            if (ImGui.menuItem(I18n.get("graph_editor.align_bottom"))) { pushUndo(); alignSelected(5); }
            ImGui.separator();
            if (ImGui.menuItem(I18n.get("graph_editor.distribute_h"))) { pushUndo(); distributeSelected(true); }
            if (ImGui.menuItem(I18n.get("graph_editor.distribute_v"))) { pushUndo(); distributeSelected(false); }
        } else {
            ImGuiSafe.textDisabled(I18n.get("graph_editor.align_need_multi"));
        }
        ImGui.endPopup();
    }

    /** 重置缩放到 100%(以给定锚点保持世界点不动)。 */
    private void resetZoom(float mx, float my) {
        if (zoom == 1f) return;
        float wx = (mx - panX) / zoom, wy = (my - panY) / zoom;
        zoom = 1f;
        panX = mx - wx * zoom;
        panY = my - wy * zoom;
    }

    /** 适应全部节点(Blender Home): 缩放/平移使所有节点进入视野。 */
    private void frameAllNodes() {
        if (graph.nodes.isEmpty()) return;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (RuleNode n : graph.nodes) {
            NodeTypeDef d = RuleGraphModel.defOf(n.type);
            boolean hasPreview = MoreScriptConfig.isNodeGraphPreviews()
                && (d.preview() != null || d.previewable(n));
            float top = n.y;
            if (hasPreview) {
                float sc = zoom;
                top -= (PREVIEW_H * sc + 10f * sc) / zoom;
            }
            minX = Math.min(minX, n.x);
            minY = Math.min(minY, top);
            maxX = Math.max(maxX, n.x + nodeWidthPx(n) / zoom);
            maxY = Math.max(maxY, n.y + nodeHeight(n));
        }
        float bboxW = Math.max(1f, maxX - minX);
        float bboxH = Math.max(1f, maxY - minY);
        float z = Math.min(2.5f, Math.max(0.25f,
            Math.min((canvasW - 40f) / bboxW, (canvasH - 40f) / bboxH)));
        float cx = (minX + maxX) / 2f, cy = (minY + maxY) / 2f;
        zoom = z;
        panX = canvasW / 2f - cx * z;
        panY = canvasH / 2f - cy * z;
    }

    /** 自动布局: 无环图按拓扑分层, 有环图回退网格。 */
    private void autoLayout() {
        if (graph.nodes.isEmpty()) return;
        pushUndo();
        Map<Integer, Float> widths = new HashMap<>();
        Map<Integer, Float> heights = new HashMap<>();
        for (RuleNode n : graph.nodes) {
            widths.put(n.id, nodeWidthPx(n) / zoom);
            heights.put(n.id, nodeHeight(n));
        }
        Map<Integer, float[]> pos = NodeLayout.layeredPositions(graph, widths, heights,
            90f / zoom, 60f);
        for (RuleNode n : graph.nodes) {
            float[] p = pos.get(n.id);
            if (p != null) { n.x = p[0]; n.y = p[1]; }
        }
        dirty = true;
        frameAllNodes();
    }

    /** 选中节点居中(保留预览空间)。 */
    private void frameSelected() {
        if (selectedNodes.isEmpty()) return;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int id : selectedNodes) {
            RuleNode n = nodeOf(id);
            if (n == null) continue;
            float top = n.y;
            NodeTypeDef d = RuleGraphModel.defOf(n.type);
            if (MoreScriptConfig.isNodeGraphPreviews()
                    && (d.preview() != null || d.previewable(n))) {
                float sc = zoom;
                top -= (PREVIEW_H * sc + 10f * sc) / zoom;
            }
            minX = Math.min(minX, n.x); minY = Math.min(minY, top);
            maxX = Math.max(maxX, n.x + nodeWidthPx(n) / zoom);
            maxY = Math.max(maxY, n.y + nodeHeight(n));
        }
        float bw = Math.max(1f, maxX - minX), bh = Math.max(1f, maxY - minY);
        float z = Math.min(1.5f, Math.max(0.5f,
            Math.min((canvasW - 60f) / bw, (canvasH - 60f) / bh)));
        zoom = z;
        panX = canvasW / 2f - (minX + maxX) / 2f * z;
        panY = canvasH / 2f - (minY + maxY) / 2f * z;
    }

    /** mode: 0 左 1 水平中 2 右 3 上 4 垂直中 5 下。 */
    private void alignSelected(int mode) {
        if (selectedNodes.size() < 2) return;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int id : selectedNodes) {
            RuleNode n = nodeOf(id);
            if (n == null) continue;
            float w = nodeWidthPx(n) / zoom, h = nodeHeight(n);
            minX = Math.min(minX, n.x); minY = Math.min(minY, n.y);
            maxX = Math.max(maxX, n.x + w); maxY = Math.max(maxY, n.y + h);
        }
        float cx = (minX + maxX) / 2f, cy = (minY + maxY) / 2f;
        for (int id : selectedNodes) {
            RuleNode n = nodeOf(id);
            if (n == null) continue;
            float w = nodeWidthPx(n) / zoom, h = nodeHeight(n);
            switch (mode) {
                case 0 -> n.x = minX;
                case 1 -> n.x = cx - w / 2f;
                case 2 -> n.x = maxX - w;
                case 3 -> n.y = minY;
                case 4 -> n.y = cy - h / 2f;
                case 5 -> n.y = maxY - h;
            }
        }
        dirty = true;
    }

    /** 等距分布: 保持首尾位置, 其余按中心均匀分布。 */
    private void distributeSelected(boolean horizontal) {
        if (selectedNodes.size() < 3) return;
        List<RuleNode> nodes = new ArrayList<>();
        for (int id : selectedNodes) {
            RuleNode n = nodeOf(id);
            if (n != null) nodes.add(n);
        }
        nodes.sort((a, b) -> {
            float ac = horizontal ? a.x + nodeWidthPx(a) / zoom / 2f : a.y + nodeHeight(a) / 2f;
            float bc = horizontal ? b.x + nodeWidthPx(b) / zoom / 2f : b.y + nodeHeight(b) / 2f;
            return Float.compare(ac, bc);
        });
        RuleNode first = nodes.get(0), last = nodes.get(nodes.size() - 1);
        float firstC = horizontal ? first.x + nodeWidthPx(first) / zoom / 2f
                                  : first.y + nodeHeight(first) / 2f;
        float lastC = horizontal ? last.x + nodeWidthPx(last) / zoom / 2f
                                 : last.y + nodeHeight(last) / 2f;
        for (int i = 1; i < nodes.size() - 1; i++) {
            RuleNode n = nodes.get(i);
            float t = (float) i / (nodes.size() - 1f);
            float c = firstC + (lastC - firstC) * t;
            if (horizontal) n.x = c - nodeWidthPx(n) / zoom / 2f;
            else n.y = c - nodeHeight(n) / 2f;
        }
        dirty = true;
    }

    private void deleteSelectedNodes() {
        if (selectedNodes.isEmpty()) return;
        pushUndo();
        var anim = com.morescript.tools.nodegraph.anim.AnimationData.get();
        for (int id : selectedNodes) {
            preview.releaseNodePreview(id);
            // 连带清掉该节点的关键帧通道：留着的孤儿通道会：
            // ① 在通道列表里显示一个不存在的属性；② 让 AnimationData 永久非空，
            // 使所有属性读取都走哈希查询（性能退化）。
            anim.removeChannelsOfNode(id);
        }
        graph.nodes.removeIf(n -> selectedNodes.contains(n.id));
        graph.links.removeIf(l -> selectedNodes.contains(l.fromNode) || selectedNodes.contains(l.toNode));
        if (selectedNodes.contains(selectedNodeId)) selectedNodeId = -1;
        selectedNodes.clear();
        selectedLinkId = -1;
        dirty = true;
    }

    // ==================================================================
    // 底部状态栏(Blender 风格)
    // ==================================================================

    private void renderStatusBar() {        // 注意: ImGuiSafe.text 防止含 % 的字符串被当作 printf 格式串
        ImGuiSafe.text(I18n.get("graph_editor.status", graph.nodes.size(), graph.links.size(),
            Math.round(zoom * 100)) + (dirty ? " | " + I18n.get("graph_editor.unsaved") : ""));
        // 右侧提示(右对齐, 宽度动态计算); 导出结果在有效期内优先顶替操作提示
        String hint = System.currentTimeMillis() < exportMessageUntil && !exportMessage.isEmpty()
            ? exportMessage : I18n.get("graph_editor.hint_status");
        float hintW = ImGui.calcTextSizeX(hint) + 12f;
        float posX = ImGui.getCursorPosX();
        float maxX = ImGui.getWindowContentRegionMaxX();
        float target = maxX - hintW - 6f;
        if (target > posX) {
            ImGui.sameLine(target, 0f);
            ImGuiSafe.textDisabled(hint);
        }
    }

    // ==================================================================
    // 节点库
    // ==================================================================

    /**
     * Add 菜单里某个节点归到哪个分组。
     *
     * <p><b>为什么不能只写死一张清单</b>：这里原先是一张硬编码的节点 id 列表，
     * 而 {@code RuleGraphModel.NODE_TYPES} 才是唯一真相源 —— 两者一旦不同步，
     * 新增节点就会被 {@code default} 悄悄塞进「颜色」组（表现为"新节点看不见/找不着"）。
     * 本类问题真实发生过两次：mapping/vector_math 掉进颜色组、三个新噪声也掉进去。
     *
     * <p>现在改为三层判定，**新节点默认必然落在正确的大类里**：
     * <ol>
     *   <li>少量前缀规则（id 前缀即语义，最稳定）：_noise→噪声、_curve→曲线、_warp/_curl→噪声</li>
     *   <li>再按节点自带的 {@code categoryKey} 兜底（注册表里已有的事实，不会漏）</li>
     *   <li>最后才猜</li>
     * </ol>
     */
    private String libraryGroupKey(NodeTypeDef d) {
        String id = d.id();
        if ("brush_output".equals(id)) return "graph_editor.library_group.output";

        // 1) 前缀规则：以 id 自身语义为准（噪音类节点都以 _noise 结尾）
        if (id.endsWith("_noise") || id.equals("warp_noise") || id.equals("curl_noise")) {
            return "graph_editor.library_group.noise";
        }
        if (id.endsWith("_curves") || id.endsWith("_curve") || "color_ramp".equals(id)) {
            return "graph_editor.library_group.curves";
        }
        if ("wave".equals(id) || "checker".equals(id) || "gradient".equals(id)
                || "magic".equals(id) || "brick".equals(id)) {
            return "graph_editor.library_group.pattern";
        }
        if ("position".equals(id) || "const_value".equals(id)
                || "combine_vector".equals(id) || "split_vector".equals(id)) {
            return "graph_editor.library_group.input";
        }

        // 2) 按注册表里的 categoryKey 兜底 —— 新增节点无需再改这里
        String cat = d.categoryKey();
        if (cat != null) {
            if (cat.endsWith("category.operations")) return "graph_editor.library_group.operations";
            if (cat.endsWith("category.output")) return "graph_editor.library_group.output";
        }

        // 3) 数据类里剩下的（mapping / vector_math 等）与颜色处理归一起
        return "graph_editor.library_group.color";
    }

    private String portSummary(NodeTypeDef d) {
        StringBuilder sb = new StringBuilder();
        if (!d.inputs().isEmpty()) sb.append("<").append(d.inputs().size());
        if (!d.outputs().isEmpty()) sb.append(" >").append(d.outputs().size());
        return sb.toString();
    }

    /** 在指定世界坐标创建节点(Blender Add 菜单/旧入口共用)。 */
    private void addNodeAt(String type, float wx, float wy) {
        pushUndo();
        RuleNode n = new RuleNode(nextNodeId++, type);
        n.x = wx - nodeWidthPx(n) / zoom / 2f;
        n.y = wy - (TITLE_H + TOP_GAP) / 2f;
        graph.nodes.add(n);
        selectedNodeId = n.id; selectedLinkId = -1;
        selectedNodes.clear();
        selectedNodes.add(n.id);
        dirty = true;
    }

    // ==================================================================
    // 画布: 交互 + 绘制
    // ==================================================================

    private void renderCanvas() {
        gridSize = MoreScriptConfig.getNodeGraphGridSize();
        float w = ImGui.getContentRegionAvailX();
        float h = ImGui.getContentRegionAvailY();
        canvasW = Math.max(40f, w); canvasH = Math.max(40f, h);

        float ox = ImGui.getCursorScreenPosX();
        float oy = ImGui.getCursorScreenPosY();
        // 进入缩放字体栈前, 按 100% 基准重建所有节点布局度量
        rebuildBaseMetrics();
        // 画布子窗口(非 item): 内部控件(checkbox/slider 等)不参与 item 重叠 hovered 竞争,
        // 可正常点击; 画布自身的拖拽/平移由自研状态机处理
        //
        // WindowPadding=0 **必须在 beginChild 之前** push：ImGui 的窗口 padding 是在窗口
        // Begin 时读取的，写在 Begin 之后本帧根本不生效 —— 于是 ##canvas 的内容区比
        // canvasW/canvasH 各小 8px：绘制区(从 ox,oy 起)、裁剪区、以及 invisibleButton 热区
        // (setCursorScreenPos 会被 clamp 进内容区) 三者互相错位，窗口一缩放就格外明显。
        ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, 0f, 0f);
        // 同样用 5 参数重载：2 参数版 beginChild(String,int) 的那个 int 在新 API 语义下是
        // ImGuiChildFlags，直接塞 window flags 会被解释成 ResizeY|AutoResizeX（见 render() 里的说明）。
        // size=(0,0) = 占满剩余空间。
        ImGui.beginChild("##canvas", 0f, 0f, 0, ImGuiWindowFlags.NoScrollbar | ImGuiWindowFlags.NoScrollWithMouse);
        // 真正整体缩放: 临时切换字体大小, 使 ImGui 布局度量(按钮/滑条/文字)与手绘几何同步缩放
        ImGui.pushFont(ImGui.getFont(), Math.max(1f, baseFontSize * zoom));
        boolean hover = ImGui.isWindowHovered();

        // 滚轮缩放：直接读 ImGui 自己的滚轮量（canvasHovered 由 render() 用窗口矩形判定）。
        // 【为什么不走 Axiom 的 SCROLL 转发】那条链路要求工具处于激活态、还要经过工具分发，
        // 实测在窗口内滚轮完全不生效。本路径只依赖"鼠标在窗口内"，与工具状态无关。
        // Assemblage 的 SCROLL 分支已改成"只消费不缩放"，所以不会出现双重缩放。
        if (canvasHovered) {
            float wheel = ImGui.getIO().getMouseWheel();
            if (wheel != 0f) {
                zoomAt(Math.max(1f, canvasW) / 2f, Math.max(1f, canvasH) / 2f, wheel);
            }
        }

        float mx = ImGui.getMousePosX() - ox;
        float my = ImGui.getMousePosY() - oy;

        // ---- 绘制 ----
        // 注意: 必须用窗口 draw list(而非背景列表), 否则画布内容被面板背景覆盖
        ImDrawList dl = ImGui.getWindowDrawList();
        // 画布背景(裁剪到画布区域)
        dl.pushClipRect(ox, oy, ox + canvasW, oy + canvasH, true);
        dl.addRectFilled(ox, oy, ox + canvasW, oy + canvasH, COL_CANVAS_BG);

        drawGrid(dl, ox, oy);
        drawLinks(dl, ox, oy, mx, my);
        // 节点视觉与内嵌控件按节点顺序交错渲染: 控件 z 序与所属节点一致,
        // 重叠时后画节点的视觉+控件盖住先画节点(图层正确)
        drawNodes(dl, ox, oy);
        drawDraggingLink(dl, ox, oy, mx, my);

        dl.popClipRect();

        // 画布透明拦截器(注册在所有控件之后: 控件 hovered 优先; 非控件区域捕获点击,
        // 防止事件泄漏到 Axiom EditorUI 的窗口拖动逻辑导致整个窗口跟随移动)
        ImGui.setCursorScreenPos(ox, oy);
        ImGui.invisibleButton("##canvasBG", canvasW, canvasH);

        // ---- 框选绘制 ----
        drawBoxSelection(ox, oy);
        // ---- 交互状态机 ----
        processInput(hover, mx, my);

        ImGui.popFont();
        // 必须先恢复样式、再渲染菜单：popup 是独立顶层窗口，它的 padding 取自**当前 style** ——
        // 若把 popStyleVar 放到 endChild 之后，菜单会继承画布那份 0 padding，四周文字紧贴边框。
        ImGui.popStyleVar();
        // 右键菜单(在弹出字体栈外渲染, 菜单不随画布缩放; 仍处于画布 child 窗口上下文)
        renderContextMenus();
        ImGui.endChild();
    }

    // ---------------- 内嵌属性控件 ----------------

    /** 端口侧 label 区宽度(屏幕像素): 可用端口中最长 label 宽 + 圆半径 + 间距(文字已随窗口字体缩放)。
     *  无可用端口时给默认边距。 */
    private float portSidePad(RuleNode n, boolean output) {
        NodeTypeDef d = RuleGraphModel.defOf(n.type);
        List<PortDef> ports = output ? d.outputs() : d.inputs();
        float tw = 0f;
        boolean any = false;
        for (int i = 0; i < ports.size(); i++) {
            if (!d.portAvailable(n, output, i)) continue;
            any = true;
            tw = Math.max(tw, ImGui.calcTextSizeX(I18n.get(ports.get(i).nameKey())));
        }
        if (!any) return 12f;
        return PORT_R + 6f + tw + 8f;
    }

    /** 节点宽度最小值/最大值(屏幕像素)。 */
    private static final float MIN_W = 120f;
    private static final float MAX_NODE_W = 420f;

    /** 中间参数区需求宽(屏幕像素): 可见控件中 label+控件基宽 的最大值(控件基宽估算与 ImGui 控件尺寸一致)。 */
    private float widgetNeedPx(RuleNode n) {
        NodeTypeDef d = RuleGraphModel.defOf(n.type);
        float maxNeed = 0f;
        for (WidgetSpec ws : d.widgets()) {
            if (ws.portIdx() >= 0 && portConnected(n, ws.portIdx())) continue;
            if (ws.portIdx() >= 0 && !d.portAvailable(n, false, ws.portIdx())) continue;
            if (ws.visibleProp() != null && !String.valueOf(n.props.get(ws.visibleProp()))
                    .equals(String.valueOf(ws.visibleValue()))) continue;
            float labelW = ws.labelKey() != null ? ImGui.calcTextSizeX(I18n.get(ws.labelKey())) : 0f;
            float base = switch (ws.kind()) {
                case COMBO -> ImGui.calcTextSizeX(comboLabel(ws, strProp(n, ws.propKey(), ws.comboValues()[0]))) + 40f;
                case BOOL -> 32f;
                case FLOAT_SLIDER -> 100f;
                default -> 76f;   // INT / FLOAT
            };
            maxNeed = Math.max(maxNeed, labelW + base + 10f);
        }
        return Math.max(30f, maxNeed);
    }

    /** 每帧在进入缩放字体栈前重建 100% 基准布局。 */
    private void rebuildBaseMetrics() {
        baseNodeWidths.clear();
        baseNodeHeights.clear();
        baseInputPads.clear();
        baseOutputPads.clear();
        for (RuleNode n : graph.nodes) {
            baseNodeWidths.put(n.id, nodeWidthPx(n));
            baseNodeHeights.put(n.id, nodeHeight(n));
            baseInputPads.put(n.id, portSidePad(n, false));
            baseOutputPads.put(n.id, portSidePad(n, true));
        }
    }

    /** 节点 100% 基准宽度(画布外/世界换算使用)。 */
    private float baseNodeWidth(RuleNode n) {
        Float w = baseNodeWidths.get(n.id);
        return w != null ? w : nodeWidthPx(n);
    }

    /** 节点当前屏幕宽度 = 基准宽度 × zoom。 */
    private float screenNodeWidth(RuleNode n) {
        return baseNodeWidth(n) * zoom;
    }

    /** 节点当前屏幕高度 = 基准高度 × zoom。 */
    private float screenNodeHeight(RuleNode n) {
        Float h = baseNodeHeights.get(n.id);
        return (h != null ? h : nodeHeight(n)) * zoom;
    }

    /** 节点宽度(100% 基准屏幕像素): 左侧输入区 + 中间参数区 + 右侧输出区。 */
    private float nodeWidthPx(RuleNode n) {
        NodeTypeDef d = RuleGraphModel.defOf(n.type);
        return Math.min(MAX_NODE_W,
            Math.max(MIN_W, portSidePad(n, false) + widgetNeedPx(n) + portSidePad(n, true)));
    }

    /** 单节点内嵌属性控件(ImGui item, 画布坐标系)——由注册表 WidgetSpec 列表驱动通用渲染:
     *  控件与对应端口同行对齐; portIdx 端口已连接 → 隐藏; visibleProp 条件不满足 → 隐藏。
     *  由 drawNodes 按节点顺序交错调用(控件 z 序与所属节点一致), 并收集控件矩形供输入仲裁拦截。 */
    private void renderWidgetsFor(float ox, float oy, RuleNode n) {
        NodeTypeDef d = RuleGraphModel.defOf(n.type);
        List<WidgetSpec> widgets = d.widgets();
        if (widgets.isEmpty()) return;
        float[] p = worldToScreen(n.x, n.y);
        float x = p[0], y = p[1];
        float w = screenNodeWidth(n);
        // 控件区: 左右避开端口 label 区(使用 100% 基准 pad × zoom)
        float leftPad = baseInputPads.getOrDefault(n.id, portSidePad(n, false)) * zoom;
        float rightPad = baseOutputPads.getOrDefault(n.id, portSidePad(n, true)) * zoom;
        float wx = x + leftPad;
        float cw = Math.max(30f * zoom, w - leftPad - rightPad);   // 极端长 label 时保底宽度
        float rowH = rowH() * zoom;   // 屏幕行距
        float row0 = y + (TITLE_H + TOP_GAP) * zoom;
        float frameH = ImGui.getFrameHeight();   // 已在缩放字体栈内, 控件实际帧高
        ImGui.pushID("nw" + n.id);
        for (WidgetSpec ws : widgets) {
            // 端口连接隐藏 / 端口不可用(维度/类型切换后)隐藏 / 条件显示
            if (ws.portIdx() >= 0 && portConnected(n, ws.portIdx())) continue;
            if (ws.portIdx() >= 0 && !d.portAvailable(n, false, ws.portIdx())) continue;
            if (ws.visibleProp() != null && !String.valueOf(n.props.get(ws.visibleProp()))
                    .equals(String.valueOf(ws.visibleValue()))) continue;
                float cy = row0 + ws.row() * rowH + (rowH - frameH) / 2f;
                // 防崩护栏：单个控件渲染异常不得让整个客户端渲染帧崩溃。
                // 实测教训：TEXT 控件里一次 Map.get 返回 null 的自动拆箱 NPE 直接令游戏崩溃（crash-2026-10-04_12.31.33）。
                // 注意：异常后 ImGui 的 ID/布局栈可能已失衡，因此**出错即刻停止本节点的后续控件**（已 pushID 会在下方 pop）。
                try {
                    renderWidget(ws, n, ox + wx, oy + cy, cw);
                } catch (Throwable t) {
                    reportWidgetFailure(n, ws, t);
                    break;
                }
                float ry = row0 + ws.row() * rowH;
                // 大控件拦截区: 色带条(2 行 + 三角延展) / 曲线图(4 行) / 色标编辑(2 行)
                float rh = rowH;
                if (ws.kind() == WidgetKind.RAMP && "ramp".equals(ws.propKey())) rh = rowH * 2f + 18f * zoom;
                else if (ws.kind() == WidgetKind.RAMP) rh = rowH * 2f;
                else if (ws.kind() == WidgetKind.CURVE) rh = rowH * 5f + 8f * zoom;
                // 拦截区右边界 = 控件右边缘。行内已无关键帧按钮，不再需要外扩。
                widgetRects.add(new float[]{ wx, ry, wx + cw, ry + rh });
        }
        ImGui.popID();
    }

    /**
     * 汇报一次控件渲染失败。
     *
     * <p>刻意做成"有限次数 + 一次性禁用"而不是每次静默重试：
     * 失败控件通常每帧都会失败，无节流地写日志会在一秒内刷出上万行并把日志文件撑爆。
     */
    private void reportWidgetFailure(RuleNode n, WidgetSpec ws, Throwable t) {
        String key = n.id + ":" + ws.propKey();
        int count = widgetFailures.merge(key, 1, Integer::sum);
        if (count <= WIDGET_FAILURE_LIMIT) {
            System.err.println("[MoreScript] 节点控件渲染失败 node=" + n.id + " type=" + n.type
                + " prop=" + ws.propKey() + " kind=" + ws.kind()
                + " (" + count + "/" + WIDGET_FAILURE_LIMIT + "): " + t);
        } else if (count == WIDGET_FAILURE_LIMIT + 1) {
            System.err.println("[MoreScript] 该控件已连续失败 " + WIDGET_FAILURE_LIMIT
                + " 次, 后续不再重复记录: node=" + n.id + " prop=" + ws.propKey());
        }
        try {
            if (count <= WIDGET_FAILURE_LIMIT) {
                com.morescript.ide.MoreScriptIDE.addOutput(
                    "[MoreScript] 控件 " + ws.propKey() + " 渲染失败: " + t);
            }
        } catch (Throwable ignored) {}
    }



    private static final String MODE_SEP = "\u0000";
    private static final String MODE_BLANK = "\u0001";




    /** 颜色混合模式: 标准下拉框 + 组间分割线(单列平铺)。 */
    private void renderBlendColumnsCombo(RuleNode n, WidgetSpec ws, String cur, String curLabel) {
        if (!ImGui.beginCombo("##c", curLabel)) return;
        String[] entries = {
            "mix", MODE_SEP,
            "darken", "multiply", "burn", MODE_SEP,
            "lighten", "screen", "dodge", "add", MODE_SEP,
            "overlay", MODE_SEP,
            "soft_light", "linear_light", MODE_SEP,
            "difference", "exclusion", "subtract", "divide", MODE_SEP,
            "hue", "saturation", "color", "value"
        };
        renderSimpleComboEntries(entries, n, ws, cur);
        ImGui.endCombo();
    }

    /** 数学运算模式: 标准下拉框 + 分类分割线(单列平铺)。 */

    /** 关键帧"同帧"判定容差（帧）：批处理亚帧抖动，避免插入几乎重合的关键帧。 */
    private static final double KEY_SNAP_TOLERANCE = 0.001;

    /** 动画数据变化后的通知：预览必须重算，否则画面上看不到动画效果。 */
    private void notifyAnimChanged() {
        preview.invalidateAllPreviews();
        preview.invalidateEvalCache();
    }

    /**
     * 属性编辑的统一写入入口。
     *
     * <h2>语义（最终版）</h2>
     * <ol>
     *   <li><b>属性无动画</b> → 写 {@code props}（原行为，逐位不变）；</li>
     *   <li><b>属性有动画</b> → <b>在当前帧写入/更新关键帧</b>（与 Blender 一致）。</li>
     * </ol>
     *
     * <h2>为什么最终回到"在当前帧落键"</h2>
     * 中间试过一个折中方案："调值改最近的那个已有键、不新建键"，
     * 意图是既能让用户调值、又不会多出关键帧。**但那个平衡点不存在**：
     * <pre>
     *   播放头在第 50 帧（两键在第 1 与第 100 帧），拖滑条到 8.0
     *   → 改的是最近的键（第 100 帧）
     *   → 第 50 帧仍在两键之间插值，显示 8.99
     *   → 用户看到的是"我调了，值没变"（实测复现）
     * </pre>
     * 根因：**在两键之间调值，物理上没有一个键能让"当前帧的值 = 输入值"** ——
     * 除非在当前帧插一个新键。所以"在当前帧落键"不是可选项，而是唯一能兑现
     * "我调多少就显示多少"的做法。
     *
     * <p>用户对"自动多出关键帧"的担忧，由**显式动作**解决：
     * 打第一个关键帧必须点 {@code ○}；此后调值即在当前帧落键，
     * 行为完全可预期（每个你调过值的帧都会有一个键）。
     * 想"只改一个值、不要动画"时，删掉通道（通道行的 {@code x}）即可回到写 props。
     *
     * @return true 表示这次编辑写入了关键帧数据
     */
    private boolean writeAnimKeyOrProps(RuleNode n, WidgetSpec ws, double value, boolean snapFrame) {
        var data = com.morescript.tools.nodegraph.anim.AnimationData.get();
        String prop = ws.propKey();
        if (prop == null || prop.isEmpty()) return false;

        var ch = data.channel(n.id, prop);
        if (ch != null && !ch.isEmpty()) {
            double frame = Timeline.get().frameFloat();
            if (snapFrame) {
                frame = Math.rint(frame);   // 滑块拖动：吸附到整数帧，避免落在亚帧上
            }
            // 在当前帧写入/更新（EDIT_SAME_FRAME_TOLERANCE 保证"同一帧"是更新而不是新增）
            ch.setKey(frame, value, EDIT_SAME_FRAME_TOLERANCE);
            // ★ 关键：把**动画帧**也对齐到这个键所在的帧。
            //   否则会出现"写了第 8 帧的键、却在第 7.6 帧采样"的错位 ——
            //   采样走插值，显示值不等于用户输入值（实测："目标是 0，却闪回到 5"）。
            //   这是"只在播放时推进动画帧"（用户的明确要求）的必然配套：
            //   暂停时动画帧会冻结在任意位置，因此编辑落键后必须把它对齐到落键处。
            data.resetFrameTo(frame);
            data.invalidateSnapshot();
            dirty = true;
            notifyAnimChanged();
            // 明确告诉用户"这一下改的是关键帧、改在哪个帧"——
            // 否则会有"我只是调个值，怎么时间轴上多了一个点"的困惑。
            setExportMessage(I18n.get("graph_editor.timeline.key_written", prop, frame));
            return true;
        }

        n.props.put(prop, value);
        dirty = true;
        preview.invalidateAllPreviews();
        preview.invalidateEvalCache();
        return false;
    }

    /**
     * 键盘输入类控件（INT / FLOAT 输入框）的同帧判定容差。
     *
     * <p>取 0.5 帧：用户把播放头停在 47.6 这类位置时，
     * 期望的是"改第 48 帧的键"，而不是"另建一个 47.6 的键"。
     */
    private static final double EDIT_SAME_FRAME_TOLERANCE = 0.5;

    /**
     * 动画数据被外部（时间轴的轨道编辑）修改后的统一入口。
     *
     * <p>公开是为了让 {@code TimelineWindow} 的拖动/删除关键帧也能触发同样的失效 ——
     * 否则会出现"数据变了但预览没变"的假象。
     */
    public void markAnimDataChanged() {
        notifyAnimChanged();
        dirty = true;
    }

    private void renderMathColumnsCombo(RuleNode n, WidgetSpec ws, String cur, String curLabel) {
        if (!ImGui.beginCombo("##c", curLabel)) return;
        String[] entries = {
            "add", "subtract", "multiply", "divide", "multiply_add", MODE_SEP,
            "power", "logarithm", "sqrt", "inverse_sqrt", "absolute", "exponent", MODE_SEP,
            "minimum", "maximum", "less_than", "greater_than", "sign", "compare",
            "smooth_min", "smooth_max", MODE_SEP,
            "round", "floor", "ceil", "trunc", MODE_SEP,
            "fraction", "modulo", "floored_modulo", "wrap", "snap", "pingpong", MODE_SEP,
            "sine", "cosine", "tangent", MODE_SEP,
            "arcsine", "arccosine", "arctangent", "arctan2", "sinh", "cosh", "tanh", MODE_SEP,
            "radians", "degrees"
        };
        renderSimpleComboEntries(entries, n, ws, cur);
        ImGui.endCombo();
    }

    private void renderSimpleComboEntries(String[] entries, RuleNode n, WidgetSpec ws, String cur) {
        for (String e : entries) {
            if (MODE_SEP.equals(e)) {
                ImGui.separator();
                continue;
            }
            if (ImGui.selectable(comboLabel(ws, e), e.equals(cur))) {
                pushUndo();
                n.props.put(ws.propKey(), e);
                dirty = true;
            }
        }
    }

    /** 通用控件渲染(注册表 WidgetSpec 驱动): INT/FLOAT_SLIDER/BOOL/COMBO。 */
    private void renderWidget(WidgetSpec ws, RuleNode n, float sx, float cy, float cw) {
        ImGui.setCursorScreenPos(sx, cy);
        String label = ws.labelKey() != null ? I18n.get(ws.labelKey()) : "##" + ws.propKey();
        // ImGui 的 label 显示在组件右侧(额外占位): 组件本体宽 = 参数区宽 - label 宽,
        // 防止 label 被挤出参数区/与输出端口重叠
        float labelW = ws.labelKey() != null ? ImGui.calcTextSizeX(label) : 0f;
        // 控件使用完整可用宽度：行内已不再放关键帧按钮（动画改在时间轴里做），
        // 因此不需要为它预留宽度。
        float itemW = Math.max(30f * zoom, cw - labelW);
        ImGui.setNextItemWidth(itemW);
        switch (ws.kind()) {
            case INT -> {
                ImGui.pushID("w" + ws.propKey());
                imgui.moulberry92.type.ImInt v = new imgui.moulberry92.type.ImInt(intProp(n, ws.propKey(), (int) ws.defaultVal()));
                if (ImGui.inputInt(label, v)) {
                    // 有动画时写关键帧、否则写 props（见 writeAnimKeyOrProps 的说明：
                    // 动画属性若写 props 会被下一帧的动画值覆盖，用户拖了等于没拖）
                    writeAnimKeyOrProps(n, ws, v.get(), false);
                }
                if (ImGui.isItemDeactivatedAfterEdit()) {
                    pushUndo();   // 连续输入合并为一条 undo
                }
                ImGui.popID();
            }
            case FLOAT -> {
                ImGui.pushID("w" + ws.propKey());
                imgui.moulberry92.type.ImFloat v = new imgui.moulberry92.type.ImFloat(
                    (float) floatPropDouble(n, ws.propKey(), ws.defaultVal()));
                if (ImGui.inputFloat(label, v, 0.001f)) {
                    writeAnimKeyOrProps(n, ws, (double) v.get(), false);
                }
                if (ImGui.isItemDeactivatedAfterEdit()) {
                    pushUndo();   // 连续输入合并为一条 undo
                }
                ImGui.popID();
            }
            case FLOAT_SLIDER -> {
                ImGui.pushID("w" + ws.propKey());
                float[] f = { (float) floatPropDouble(n, ws.propKey(), ws.defaultVal()) };
                if (ImGui.sliderFloat(label, f, ws.min(), ws.max(), ws.format())) {
                    // 动画属性 → 写成当前帧的关键帧；否则写 props。
                    // 拖动中不推 undo（避免每帧整图 toJson），由下面的
                    // isItemDeactivatedAfterEdit() 在释放时统一推一条。
                    writeAnimKeyOrProps(n, ws, (double) f[0], true);
                }
                if (ImGui.isItemDeactivatedAfterEdit()) {
                    pushUndo();   // 拖动结束释放时合并为一条 undo(内含 invalidate, 无妨)
                }
                ImGui.popID();
            }
            case BOOL -> {
                ImGui.pushID("w" + ws.propKey());
                boolean cur = boolPropDef(n, ws.propKey(), ws.defaultVal() > 0f);
                if (ImGui.checkbox(label, cur)) {
                    pushUndo();
                    // 布尔同样走统一入口：动画时写关键帧，否则写 props
                    writeAnimKeyOrProps(n, ws, cur ? 0.0 : 1.0, true);
                }
                ImGui.popID();
            }
            case COMBO -> {
                ImGui.pushID("w" + ws.propKey());
                String cur = strProp(n, ws.propKey(), ws.comboValues()[0]);
                String curLabel = comboLabel(ws, cur);
                if (("mix".equals(n.type) || "mix_value".equals(n.type)) && "blend".equals(ws.propKey())) {
                    renderBlendColumnsCombo(n, ws, cur, curLabel);
                } else if ("math".equals(n.type) && "operation".equals(ws.propKey())) {
                    renderMathColumnsCombo(n, ws, cur, curLabel);
                } else if (ImGui.beginCombo("##c", curLabel)) {
                    for (int i = 0; i < ws.comboValues().length; i++) {
                        if (ImGui.selectable(I18n.get(ws.comboLabelKeys()[i]), ws.comboValues()[i].equals(cur))) {
                            pushUndo();
                            n.props.put(ws.propKey(), ws.comboValues()[i]);
                            dirty = true;
                        }
                    }
                    ImGui.endCombo();
                }
                ImGui.popID();
            }
            case COLOR -> {
                ImGui.pushID("w" + ws.propKey());
                double[] cur = RuleGraphModel.colorProp(n, ws.propKey(), toDouble(ws.colorDefault()));
                float[] col = { (float) cur[0], (float) cur[1], (float) cur[2] };
                // 色块 + 点击弹出取色器(RGB/HSV); 端口已连接时控件由外层隐藏
                if (ImGui.colorEdit3(label, col)) {
                    pushUndo();
                    n.props.put(ws.propKey(), new double[]{ col[0], col[1], col[2] });
                    dirty = true;
                }
                ImGui.popID();
            }
            case RAMP -> {
                if ("ramp_color".equals(ws.propKey())) {
                    renderRampColorEditor(n, sx, cy, cw);
                } else {
                    renderRampBar(n, sx, cy, cw);
                }
            }
            case CURVE -> {
                renderCurveGraph(n, sx, cy, cw);
            }
            case TEXT -> {
                // 表达式等单行文本。缓冲必须跨帧保留(见 textBufs 字段注释)。
                ImGui.pushID("w" + ws.propKey());
                String key = n.id + ":" + ws.propKey();
                String cur = RuleGraphModel.strProp(n, ws.propKey(), ws.textDefault());
                if (cur == null) cur = "";
                ImString buf = textBufs.get(key);
                if (buf == null) {
                    if (textBufs.size() >= TEXT_BUF_LIMIT) {
                        textBufs.clear();
                        lastTextEditFrame.clear();
                    }
                    buf = new ImString(Math.max(32, ws.textMaxLength() + 1));
                    buf.set(cur);
                    textBufs.put(key, buf);
                } else {
                    // 非编辑帧：把 props 的当前值同步进缓冲（覆盖 AI 改图/撤销/换模板等外部修改）。
                    // 用"帧号"而不是 isItemActive() —— 后者在此处判断的是**上一个**控件，不是即将创建的输入框。
                    //
                    // ⚠️ 必须用 Integer 取值再比较，不能写 `lastTextEditFrame.get(key) != ImGui.getFrameCount()`：
                    //    从未被编辑过的控件在 map 里没有条目，get 返回 null，
                    //    与 int 做 != 会触发**自动拆箱 NPE**（实测导致客户端渲染帧崩溃）。
                    Integer editedFrame = lastTextEditFrame.get(key);
                    if (editedFrame == null || editedFrame != ImGui.getFrameCount()) {
                        if (!cur.equals(buf.get())) buf.set(cur);
                    }
                }
                if (ImGui.inputText(label, buf)) {
                    n.props.put(ws.propKey(), buf.get());
                    dirty = true;
                    lastTextEditFrame.put(key, ImGui.getFrameCount());
                }
                // 昂贵的全图失效只做一次（松手/失焦时），不在每次按键时做 ——
                // 与 FLOAT_SLIDER 的既有约定一致（避免每帧整图 toJson/重建）。
                if (ImGui.isItemDeactivatedAfterEdit()) {
                    preview.invalidateAllPreviews();
                    preview.invalidateEvalCache();
                    pushUndo();   // 连续输入合并为一条 undo
                }
                ImGui.popID();
            }
        }
    }

    /**
     * 色带/曲线"编辑中"的缓存失效（**节流**）。
     *
     * <p>为什么需要它：`RampEditor` 拖动色标时回调
     * `{ n.props.put("stops", stops); dirty = true; }` —— 注意 **`stops` 是同一个 List 对象**
     * （由 `RuleGraphModel.rampStops(n)` 取出后反复复用）。而 `previewHash` 取 `props.hashCode()`，
     * 对象未换 → hash 不变 → 缩略图在整个拖动过程中保持陈旧，直到松手（`pushUndo` 才失效）。
     * 这是缺陷 D3。
     *
     * <p>直接每帧 `invalidateAllPreviews()` 会让拖动时每帧重建预览（含字段图 128² 网格），
     * 所以按时间节流：拖动中最多 ~8 次/秒刷新，松手时由 `pushUndo` 走完整失效路径保证收敛。
     * 与项目既有做法一致（SPH 预览 250ms 节流、variant-swatch 30 帧落盘）。
     */
    private void invalidatePreviewsThrottled() {
        long now = System.nanoTime();
        if (now - lastThrottledPreviewInvalidate < THROTTLED_INVALIDATE_NS) return;
        lastThrottledPreviewInvalidate = now;
        if (preview != null) preview.invalidateAllPreviews();
    }

    /** 节流间隔：125ms（约 8 次/秒）。 */
    private static final long THROTTLED_INVALIDATE_NS = 125_000_000L;
    private long lastThrottledPreviewInvalidate = 0L;

    /** 色带条(内嵌, 2 行高):委托 RampEditor 共享组件。 */
    private void renderRampBar(RuleNode n, float sx, float cy, float cw) {
        java.util.List<ColorFunc.RampStop> stops = RuleGraphModel.rampStops(n);
        boolean captured = com.morescript.ui.RampEditor.renderBarScaled(stops, rampState,
            sx, cy, cw, rowH() * zoom, rampInterp(n), rampMode(n), zoom,
            () -> { n.props.put("stops", stops); dirty = true; invalidatePreviewsThrottled(); },
            () -> { n.props.put("stops", stops); dirty = true; pushUndo(); });
        if (captured) widgetCaptured = true;
    }

    /** 色标颜色编辑(内嵌):委托 RampEditor 共享组件。 */
    private void renderRampColorEditor(RuleNode n, float sx, float cy, float cw) {
        java.util.List<ColorFunc.RampStop> stops = RuleGraphModel.rampStops(n);
        com.morescript.ui.RampEditor.renderColorEditorScaled(stops, rampState,
            sx, cy, cw, rowH() * zoom, zoom, I18n.get("graph_editor.ramp_delete"),
            () -> { n.props.put("stops", stops); dirty = true; invalidatePreviewsThrottled(); },
            () -> { n.props.put("stops", stops); dirty = true; pushUndo(); });
    }

    /** 曲线图(内嵌, Blender 还原): 通道按钮 + zoom/fit + 网格 + 贝塞尔曲线 + 手柄 + 控制点 + 视图平移。 */
    private void renderCurveGraph(RuleNode n, float sx, float cy, float cw) {
        @SuppressWarnings("unchecked")
        java.util.List<java.util.List<double[]>> curves = (java.util.List<java.util.List<double[]>>) n.props.get("curves");
        if (curves == null) {
            curves = new java.util.ArrayList<>(3);
            for (int c = 0; c < 3; c++) curves.add(RuleGraphModel.curvePts(n, c));
            n.props.put("curves", curves);
        }
        boolean singleCurve = "float_curve".equals(n.type);
        int ch = singleCurve ? 0 : curveChannel(n);
        while (curves.size() <= ch) curves.add(RuleGraphModel.curvePts(n, curves.size()));
        java.util.List<double[]> pts = curves.get(ch);
        double[] view = curveViews.computeIfAbsent(n.id, k -> new double[]{ 0.0, 0.0, 1.0, 1.0 });
        float size = cw;
        ImDrawList dl = ImGui.getWindowDrawList();
        // 布局(纵向): 通道行/zoom 行/曲线区均按当前缩放
        float btnH = 24f * zoom;
        float zy = cy + btnH + 1f * zoom;
        float gy = zy + btnH + 1f * zoom;
        float gh = rowH() * zoom * 3f;
        String[] chLbls = singleCurve ? new String[]{ "V" } : new String[]{ "C", "R", "G", "B" };
        int[] chColors = singleCurve ? new int[]{ 0xFFFFFFFF }
            : new int[]{ 0xFF9A9AA6, 0xFFFF5A5A, 0xFF5AFF5A, 0xFF5A9AFF };
        int chCount = singleCurve ? 1 : 4;
        float bx = sx;
        for (int c = 0; c < chCount; c++) {
            float bw2 = cw / chCount;
            boolean sel = c == ch;
            dl.addRectFilled(bx, cy, bx + bw2 - 2f * zoom, cy + btnH, sel ? 0xFF44444E : 0xFF2A2A33);
            if (sel) dl.addRect(bx, cy, bx + bw2 - 2f * zoom, cy + btnH, chColors[c], 1f * zoom);
            dl.addText(bx + bw2 / 2f - ImGui.calcTextSizeX(chLbls[c]) / 2f,
                cy + (btnH - fontBaseH * zoom) / 2f, sel ? 0xFFFFFFFF : chColors[c], chLbls[c]);
            bx += bw2;
        }
        float btnW = (cw - 4f * zoom) / 3f;
        float[] btnBxs = new float[3];
        String[] btnTxts = { "+", "-", "F" };
        // 视图不小于曲线域时禁用缩小(Blender curvemap_can_zoom_out 语义)
        boolean zoomOutDisabled = view[2] - view[0] >= 1.0 && view[3] - view[1] >= 1.0;
        for (int b = 0; b < 3; b++) {
            btnBxs[b] = sx + b * (btnW + 2f * zoom);
            boolean disabled = b == 1 && zoomOutDisabled;
            dl.addRectFilled(btnBxs[b], zy, btnBxs[b] + btnW, zy + btnH,
                disabled ? 0xFF1E1E24 : 0xFF2A2A33);
            dl.addRect(btnBxs[b], zy, btnBxs[b] + btnW, zy + btnH, 0xFF44444E, 1f * zoom);
            dl.addText(btnBxs[b] + btnW / 2f - ImGui.calcTextSizeX(btnTxts[b]) / 2f,
                zy + (btnH - fontBaseH * zoom) / 2f, disabled ? 0xFF66666E : 0xFFCCCCCC, btnTxts[b]);
        }
        if (ImGui.isMouseClicked(0)) {
            float mx0 = ImGui.getMousePosX(), my0 = ImGui.getMousePosY();
            if (mx0 > sx && mx0 < sx + cw) {
                if (my0 > cy && my0 < cy + btnH) {
                    // 通道行
                    int nc = (int) ((mx0 - sx) / (cw / chCount));
                    if (!singleCurve && nc >= 0 && nc < chCount && nc != ch) {
                        n.props.put("channel", nc == 3 ? "c" : nc == 0 ? "r" : nc == 1 ? "g" : "b");
                        curveSel = -1;
                        curveMask = 0L;
                        dirty = true;
                        pushUndo();
                    }
                } else if (my0 > zy && my0 < zy + btnH) {
                    // zoom 行
                    int btn = -1;
                    for (int b = 0; b < 3; b++) {
                        if (mx0 > btnBxs[b] && mx0 < btnBxs[b] + btnW) { btn = b; break; }
                    }
                    if (btn == 0) {
                        // Zoom in: 视图范围缩小(中心不变, 1.25x)
                        double cxv = (view[0] + view[2]) / 2.0, cyv = (view[1] + view[3]) / 2.0;
                        double sxr = (view[2] - view[0]) / 1.25f, syr = (view[3] - view[1]) / 1.25f;
                        view[0] = cxv - sxr / 2.0; view[1] = cyv - syr / 2.0;
                        view[2] = cxv + sxr / 2.0; view[3] = cyv + syr / 2.0;
                        clampCurveView(view);
                    } else if (btn == 1) {
                        // Zoom out(视图不小于曲线域时禁用)
                        if (!zoomOutDisabled) {
                            double cxv = (view[0] + view[2]) / 2.0, cyv = (view[1] + view[3]) / 2.0;
                            double sxr = (view[2] - view[0]) * 1.25f, syr = (view[3] - view[1]) * 1.25f;
                            view[0] = cxv - sxr / 2.0; view[1] = cyv - syr / 2.0;
                            view[2] = cxv + sxr / 2.0; view[3] = cyv + syr / 2.0;
                            clampCurveView(view);
                        }
                    } else if (btn == 2) {
                        // Fit: 重置为 [0,1]²(与默认曲线域一致)
                        view[0] = 0.0; view[1] = 0.0; view[2] = 1.0; view[3] = 1.0;
                    }
                    dirty = true;
                }
            }
        }
        int curveColor = singleCurve ? 0xFFFFFFFF : chColors[ch];
        // 视图→屏幕 / 屏幕→视图 变换(Blender curr→rect 映射)
        float invW = (float) (size / (view[2] - view[0])), invH = (float) (gh / (view[3] - view[1]));
        java.util.function.DoubleFunction<Float> tx = x -> sx + (float) ((x - view[0]) / (view[2] - view[0])) * size;
        java.util.function.DoubleFunction<Float> ty = y -> gy + gh - (float) ((y - view[1]) / (view[3] - view[1])) * gh;
        dl.pushClipRect(sx, gy, sx + size, gy + gh, true);
        dl.addRectFilled(sx, gy, sx + size, gy + gh, 0xFF1E1E24);
        // 网格: 0.25 细 / 1.0 粗, 视图范围内(限制条数防密集)
        boolean fine = (view[2] - view[0]) <= 8.0 && (view[3] - view[1]) <= 8.0;
        double step = fine ? 0.25 : 1.0;
        for (double gx = Math.ceil(view[0] / step) * step; gx <= view[2]; gx += step) {
            float px = tx.apply(gx);
            dl.addLine(px, gy, px, gy + gh, 0xFF33333A);
        }
        for (double gyv = Math.ceil(view[1] / step) * step; gyv <= view[3]; gyv += step) {
            float pyv = ty.apply(gyv);
            dl.addLine(sx, pyv, sx + size, pyv, 0xFF33333A);
        }
        for (double gx = Math.ceil(view[0]) ; gx <= view[2]; gx += 1.0) {
            float px = tx.apply(gx);
            dl.addLine(px, gy, px, gy + gh, 0xFF41414A);
        }
        for (double gyv = Math.ceil(view[1]); gyv <= view[3]; gyv += 1.0) {
            float pyv = ty.apply(gyv);
            dl.addLine(sx, pyv, sx + size, pyv, 0xFF41414A);
        }
        // 对角线(默认域 0,0→1,1)
        dl.addLine(tx.apply(0.0), ty.apply(0.0), tx.apply(1.0), ty.apply(1.0), 0xFF3A3A44);
        // 贝塞尔曲线(采样表折线)
        double[][] tab = ColorFunc.curveTable(pts, 64);
        for (int i = 0; i < tab.length - 1; i++) {
            dl.addLine(tx.apply(tab[i][0]), ty.apply(tab[i][1]),
                tx.apply(tab[i + 1][0]), ty.apply(tab[i + 1][1]), curveColor, 2f);
        }
        if (curveSel < 0 || curveSel >= pts.size()) {
            curveSel = -1;
            curveMask = 0L;
        }
        // 手柄线/点(活动点显示)
        if (curveSel >= 0) {
            double[] p = pts.get(curveSel);
            float px = tx.apply(p[0]), py = ty.apply(p[1]);
            float h1x = tx.apply(p[2]), h1y = ty.apply(p[3]);
            float h2x = tx.apply(p[4]), h2y = ty.apply(p[5]);
            dl.addLine(px, py, h1x, h1y, 0xFF66666E, 1.5f);
            dl.addLine(px, py, h2x, h2y, 0xFF66666E, 1.5f);
            dl.addRectFilled(h1x - 3, h1y - 3, h1x + 3, h1y + 3, 0xFFCCCCCC);
            dl.addRectFilled(h2x - 3, h2y - 3, h2x + 3, h2y + 3, 0xFFCCCCCC);
        }
        // 控制点(选中集用 mask, 活动点加描边)
        for (int i = 0; i < pts.size(); i++) {
            double[] p = pts.get(i);
            float px = tx.apply(p[0]), py = ty.apply(p[1]);
            boolean inSel = (curveMask & (1L << i)) != 0;
            dl.addRectFilled(px - 4, py - 4, px + 4, py + 4, inSel ? 0xFFFFFFFF : curveColor);
            if (i == curveSel) {
                dl.addRect(px - 7, py - 7, px + 7, py + 7, 0xFFAAAAAA, 1f);
            }
        }
        dl.popClipRect();
        float mx = ImGui.getMousePosX(), my = ImGui.getMousePosY();
        boolean shift = ImGui.getIO().getKeyShift();
        boolean ctrl = ImGui.getIO().getKeyCtrl();
        if (ImGui.isMouseClicked(0)) {
            curveDrag = -1;
            int hit = -1;
            // 手柄命中优先(活动点的手柄)
            if (curveSel >= 0 && curveSel < pts.size()) {
                double[] p = pts.get(curveSel);
                float h1x = tx.apply(p[2]), h1y = ty.apply(p[3]);
                float h2x = tx.apply(p[4]), h2y = ty.apply(p[5]);
                if (Math.abs(mx - h1x) < 5 && Math.abs(my - h1y) < 5) {
                    curveDrag = -2;   // 左手柄
                    widgetCaptured = true;
                } else if (Math.abs(mx - h2x) < 5 && Math.abs(my - h2y) < 5) {
                    curveDrag = -3;   // 右手柄
                    widgetCaptured = true;
                }
            }
            if (curveDrag == -1) {
                for (int i = 0; i < pts.size(); i++) {
                    double[] p = pts.get(i);
                    float px = tx.apply(p[0]), py = ty.apply(p[1]);
                    if (Math.abs(mx - px) < 6 && Math.abs(my - py) < 6) {
                        hit = i;
                        break;
                    }
                }
                if (hit >= 0) {
                    if (shift) {
                        // Shift: 切换该点选中; 活动点跟随(移除活动点时重选最近选中点)
                        long bit = 1L << hit;
                        if ((curveMask & bit) != 0) {
                            curveMask &= ~bit;
                            if (curveSel == hit) {
                                curveSel = -1;
                                for (int k = 0; k < pts.size(); k++) {
                                    if ((curveMask & (1L << k)) != 0) {
                                        curveSel = k;
                                        break;
                                    }
                                }
                            }
                        } else {
                            curveMask |= bit;
                            curveSel = hit;
                        }
                    } else {
                        curveMask = 1L << hit;
                        curveSel = hit;
                    }
                    curveDrag = hit;
                    widgetCaptured = true;
                    dirty = true;
                }
            }
            if (curveDrag == -1 && mx > sx && mx < sx + size && my > gy && my < gy + gh) {
                double[] newPt = null;
                if (pts.size() < 16) {
                    if (ctrl) {
                        // Ctrl+点击: 强制加点(Blender)
                        newPt = new double[]{ clamp01((mx - sx) / size * (view[2] - view[0]) + view[0]),
                            clamp01((gh - (my - gy)) / gh * (view[3] - view[1]) + view[1]), 0, 0, 0, 0 };
                        pts.add(newPt);
                    } else {
                        // 点击曲线段附近 → 加点(Blender: dist 8px, 采样表线段距离)
                        boolean onCurve = false;
                        float prevX = tx.apply(tab[0][0]), prevY = ty.apply(tab[0][1]);
                        for (int i = 1; i < tab.length; i++) {
                            float cx2 = tx.apply(tab[i][0]), cy2 = ty.apply(tab[i][1]);
                            float abx = cx2 - prevX, aby = cy2 - prevY;
                            float apx = mx - prevX, apy = my - prevY;
                            float len2 = abx * abx + aby * aby;
                            float t = len2 > 0 ? (apx * abx + apy * aby) / len2 : 0f;
                            t = t < 0 ? 0 : (t > 1 ? 1 : t);
                            float ddx = apx - t * abx, ddy = apy - t * aby;
                            if (ddx * ddx + ddy * ddy < 64f) {   // 8px 半径
                                onCurve = true;
                                break;
                            }
                            prevX = cx2;
                            prevY = cy2;
                        }
                        if (onCurve) {
                            newPt = new double[]{ clamp01((mx - sx) / size * (view[2] - view[0]) + view[0]),
                                clamp01((gh - (my - gy)) / gh * (view[3] - view[1]) + view[1]), 0, 0, 0, 0 };
                            pts.add(newPt);
                        }
                    }
                }
                if (newPt != null) {
                    sortCurve(pts);
                    curveSel = pts.indexOf(newPt);
                    applyAutoHandles(pts, curveSel);
                    curveMask = 1L << curveSel;
                    widgetCaptured = true;
                    n.props.put("curves", curves);
                    pushUndo();
                    dirty = true;
                } else {
                    // 空白处: 平移视图(Blender: sel==-1 → drag view)
                    // 初始视图 [0,1]² 时禁止平移: 拖一点就会把控制点移出可视范围
                    boolean initView = view[0] == 0.0 && view[1] == 0.0 && view[2] == 1.0 && view[3] == 1.0;
                    if (!initView) {
                        curveDrag = -4;
                        curvePanLastX = mx;
                        curvePanLastY = my;
                        widgetCaptured = true;
                    }
                }
            }
        }
        if (curveDrag == -2 && ImGui.isMouseDown(0)) {
            double[] p = pts.get(curveSel);
            p[2] = clamp01((mx - sx) / size * (view[2] - view[0]) + view[0]);
            p[3] = clamp01((gh - (my - gy)) / gh * (view[3] - view[1]) + view[1]);
            n.props.put("curves", curves);
            dirty = true;
        } else if (curveDrag == -3 && ImGui.isMouseDown(0)) {
            double[] p = pts.get(curveSel);
            p[4] = clamp01((mx - sx) / size * (view[2] - view[0]) + view[0]);
            p[5] = clamp01((gh - (my - gy)) / gh * (view[3] - view[1]) + view[1]);
            n.props.put("curves", curves);
            dirty = true;
        } else if (curveDrag >= 0 && ImGui.isMouseDown(0)) {
            // 拖动: 全部选中点联动(Blender: 所有 CUMA_SELECT 点同 delta 移动);
            // 活动点钳制在曲线域 [0,1]² 内, delta 再按全部选中点边界钳制(防鼠标拖出区域时点越界)
            double mcx = clamp01((mx - sx) / size * (view[2] - view[0]) + view[0]);
            double mcy = clamp01((gh - (my - gy)) / gh * (view[3] - view[1]) + view[1]);
            double dx = mcx - pts.get(curveDrag)[0];
            double dy = mcy - pts.get(curveDrag)[1];
            for (int i = 0; i < pts.size(); i++) {
                if ((curveMask & (1L << i)) == 0) continue;
                double[] q = pts.get(i);
                dx = Math.min(dx, 1.0 - q[0]);
                dx = Math.max(dx, -q[0]);
                dy = Math.min(dy, 1.0 - q[1]);
                dy = Math.max(dy, -q[1]);
            }
            for (int i = 0; i < pts.size(); i++) {
                if ((curveMask & (1L << i)) == 0) continue;
                double[] q = pts.get(i);
                q[0] += dx; q[1] += dy;
                q[2] += dx; q[3] += dy;   // 手柄相对跟随
                q[4] += dx; q[5] += dy;
            }
            n.props.put("curves", curves);
            dirty = true;
        } else if (curveDrag == -4 && ImGui.isMouseDown(0)) {
            // 视图平移: 屏幕位移 → 视图位移(方向相反)
            float ddx = mx - curvePanLastX, ddy = my - curvePanLastY;
            if (ddx != 0f || ddy != 0f) {
                double spanX = view[2] - view[0], spanY = view[3] - view[1];
                double nv0 = view[0] - ddx / size * spanX;
                double nv1 = view[2] - ddx / size * spanX;
                double nv2 = view[1] + ddy / gh * spanY;
                double nv3 = view[3] + ddy / gh * spanY;
                // 平移限制(Blender clip 语义): 视图保持宽度并与曲线域 [0,1]² 有交集,
                // 防止控制点被移出可视范围
                if (spanX <= 1.0) {
                    if (nv0 < 0.0) { nv1 -= nv0; nv0 = 0.0; }
                    if (nv1 > 1.0) { nv0 -= nv1 - 1.0; nv1 = 1.0; }
                } else {
                    if (nv0 > 0.0) { nv0 = 0.0; nv1 = spanX; }
                    else if (nv1 < 1.0) { nv1 = 1.0; nv0 = 1.0 - spanX; }
                }
                if (spanY <= 1.0) {
                    if (nv2 < 0.0) { nv3 -= nv2; nv2 = 0.0; }
                    if (nv3 > 1.0) { nv2 -= nv3 - 1.0; nv3 = 1.0; }
                } else {
                    if (nv2 > 0.0) { nv2 = 0.0; nv3 = spanY; }
                    else if (nv3 < 1.0) { nv3 = 1.0; nv2 = 1.0 - spanY; }
                }
                view[0] = nv0; view[1] = nv2; view[2] = nv1; view[3] = nv3;
                curvePanLastX = mx;
                curvePanLastY = my;
                dirty = true;
            }
        }
        if ((curveDrag >= 0 || curveDrag == -2 || curveDrag == -3 || curveDrag == -4) &&
            ImGui.isMouseReleased(0))
        {
            if (curveDrag >= 0) {
                // 排序前按引用记录选中集, 排序后重建掩码
                java.util.List<double[]> selRefs = new java.util.ArrayList<>();
                for (double[] q : pts) {
                    if ((curveMask & (1L << pts.indexOf(q))) != 0) selRefs.add(q);
                }
                double[] draggedP = pts.get(curveDrag);
                sortCurve(pts);
                long newMask = 0L;
                for (double[] q : selRefs) {
                    int idx = pts.indexOf(q);
                    if (idx >= 0) newMask |= 1L << idx;
                }
                curveMask = newMask;
                int di = pts.indexOf(draggedP);
                curveSel = di >= 0 ? di : -1;
            }
            n.props.put("curves", curves);
            if (curveDrag != -4) pushUndo();
            curveDrag = -1;
        }
        if (curveSel >= 0 && curveSel < pts.size() && ImGui.isMouseClicked(1)) {
            double[] p = pts.get(curveSel);
            float px = tx.apply(p[0]), py = ty.apply(p[1]);
            if (Math.abs(mx - px) < 8 && Math.abs(my - py) < 8 && pts.size() > 2) {
                pts.remove(curveSel);
                curveMask &= ~(1L << curveSel);
                if (curveMask != 0) {
                    for (int k = 0; k < pts.size(); k++) {
                        if ((curveMask & (1L << k)) != 0) { curveSel = k; break; }
                    }
                } else {
                    curveSel = -1;
                }
                n.props.put("curves", curves);
                pushUndo();
                dirty = true;
            }
        }
    }

    private double[] toDouble(float[] f) {
        return new double[]{ f[0], f[1], f[2] };
    }

    /** COMBO 当前值的显示文本(i18n)。 */
    private String comboLabel(WidgetSpec ws, String cur) {
        for (int i = 0; i < ws.comboValues().length; i++) {
            if (ws.comboValues()[i].equals(cur)) return I18n.get(ws.comboLabelKeys()[i]);
        }
        return cur;
    }

    // ---------------- 交互 ----------------

    private void drawBoxSelection(float ox, float oy) {
        if (!boxSelecting) return;
        float x0 = ox + Math.min(boxStartX, boxEndX);
        float y0 = oy + Math.min(boxStartY, boxEndY);
        float x1 = ox + Math.max(boxStartX, boxEndX);
        float y1 = oy + Math.max(boxStartY, boxEndY);
        ImDrawList dl = ImGui.getWindowDrawList();
        dl.addRectFilled(x0, y0, x1, y1, 0x225A9AFF);
        dl.addRect(x0, y0, x1, y1, 0xFF5A9AFF, 0f, 0, 1.2f * zoom);
    }

    private void processInput(boolean hover, float mx, float my) {
        updateHover(mx, my);
        if (ImGui.isMouseReleased(0) || ImGui.isMouseReleased(1)) widgetCaptured = false;

        // 平移: 中键拖动
        if (drag == Drag.NONE && hover && ImGui.isMouseDown(2)) {
            panButton = 2;
            drag = Drag.PAN;
        }
        if (drag == Drag.PAN) {
            if (ImGui.isMouseDown(panButton)) {
                if (!ImGui.isMouseClicked(panButton)) {
                    panX += ImGui.getIO().getMouseDeltaX();
                    panY += ImGui.getIO().getMouseDeltaY();
                }
            } else if (!ImGui.isWindowFocused()) {
                drag = Drag.NONE;
            } else {
                drag = Drag.NONE;
            }
        }

        // 左键按下
        if (hover && ImGui.isMouseClicked(0) && drag == Drag.NONE && !widgetAt(mx, my) && !widgetCaptured) {
            int[] out = hitOutputPort(mx, my);
            if (out != null) {
                drag = Drag.LINK;
                linkFromNode = out[0]; linkFromPort = out[1];
                nodeDragUndoed = false;
                selectedNodeId = -1; selectedLinkId = -1;
            } else {
                RuleNode hn = hitNode(mx, my);
                if (hn != null) {
                    boolean ctrl = ImGui.getIO().getKeyCtrl();
                    if (ctrl) {
                        if (selectedNodes.remove(hn.id)) {
                            if (selectedNodeId == hn.id) {
                                selectedNodeId = selectedNodes.isEmpty() ? -1 : selectedNodes.iterator().next();
                            }
                        } else {
                            selectedNodes.add(hn.id);
                            selectedNodeId = hn.id;
                        }
                    } else {
                        if (!selectedNodes.contains(hn.id)) selectedNodes.clear();
                        selectedNodes.add(hn.id);
                        selectedNodeId = hn.id;
                    }
                    selectedLinkId = -1;
                    startNodeDrag(mx, my, hn.id);
                } else {
                    RuleLink hl = hitLink(mx, my);
                    if (hl != null) {
                        selectedLinkId = hl.id; selectedNodeId = -1;
                    } else {
                        selectedNodeId = -1; selectedLinkId = -1;
                        selectedNodes.clear();
                        drag = Drag.BOX;
                        boxSelecting = true;
                        boxStartX = boxEndX = mx;
                        boxStartY = boxEndY = my;
                    }
                }
            }
        }

        // 框选: 按下时更新矩形; 释放单独判断(释放帧 isMouseDown 可能已为 false)
        if (drag == Drag.BOX) {
            if (ImGui.isMouseDown(0)) {
                boxEndX = mx; boxEndY = my;
            }
            if (ImGui.isMouseReleased(0) || !ImGui.isWindowFocused()) {
                boxSelecting = false;
                drag = Drag.NONE;
                applyBoxSelection();
            }
        }

        // 节点拖拽(多选同步移动 + 网格吸附)
        if (drag == Drag.NODE && ImGui.isMouseDown(0)) {
            if (!nodeDragUndoed) {
                pushUndo();
                nodeDragUndoed = true;
            }
            float[] cur = screenToWorld(mx, my);
            float dx = cur[0] - dragStartWorldX;
            float dy = cur[1] - dragStartWorldY;
            for (int id : selectedNodes) {
                RuleNode n = nodeOf(id);
                if (n == null) continue;
                float[] o = dragOrigins.get(id);
                if (o == null) continue;
                float nx = o[0] + dx, ny = o[1] + dy;
                if (MoreScriptConfig.isNodeGraphSnap()) {
                    nx = Math.round(nx / gridSize) * gridSize;
                    ny = Math.round(ny / gridSize) * gridSize;
                }
                n.x = nx; n.y = ny;
            }
            dirty = true;
        }

        // 连线释放
        if (drag == Drag.LINK && ImGui.isMouseReleased(0)) {
            int[] in = hitInputPort(mx, my);
            if (in != null) {
                RuleNode fn = nodeOf(linkFromNode);
                RuleNode tn = nodeOf(in[0]);
                if (fn != null && tn != null && fn.id != tn.id) {
                    PortType ft = effectivePortType(fn, true, linkFromPort);
                    PortType tt = effectivePortType(tn, false, in[1]);
                    if (portTypesCompatible(ft, tt)) {
                        pushUndo();
                        graph.links.add(new RuleLink(nextLinkId++, linkFromNode, linkFromPort, in[0], in[1]));
                        selectedLinkId = -1;
                        dirty = true;
                    }
                }
            }
            drag = Drag.NONE; linkFromNode = -1; linkFromPort = -1;
        }
        if (drag == Drag.NODE && ImGui.isMouseReleased(0)) {
            drag = Drag.NONE; dragNodeId = -1;
            dragOrigins.clear();
        }

        // 右键菜单
        if (hover && drag == Drag.NONE && ImGui.getIO().getMouseClicked(1) && !widgetAt(mx, my)) {
            RuleNode hn = hitNode(mx, my);
            if (hn != null) {
                if (!selectedNodes.contains(hn.id)) {
                    selectedNodes.clear();
                    selectedNodes.add(hn.id);
                }
                selectedNodeId = hn.id; selectedLinkId = -1;
                ImGui.openPopup("##nodeMenu");
            } else {
                RuleLink hl = hitLink(mx, my);
                if (hl != null) {
                    selectedLinkId = hl.id; selectedNodeId = -1;
                    ImGui.openPopup("##linkMenu");
                } else {
                    float[] wp = screenToWorld(mx, my);
                    addMenuWorldX = wp[0];
                    addMenuWorldY = wp[1];
                    ImGui.openPopup("##nodeAddMenu");
                }
            }
        }
    }

    private void startNodeDrag(float mx, float my, int activeId) {
        drag = Drag.NODE;
        dragNodeId = activeId;
        nodeDragUndoed = false;
        dragOrigins.clear();
        float[] start = screenToWorld(mx, my);
        dragStartWorldX = start[0];
        dragStartWorldY = start[1];
        for (int id : selectedNodes) {
            RuleNode n = nodeOf(id);
            if (n != null) dragOrigins.put(id, new float[]{ n.x, n.y });
        }
    }

    private void applyBoxSelection() {
        float x0 = Math.min(boxStartX, boxEndX), x1 = Math.max(boxStartX, boxEndX);
        float y0 = Math.min(boxStartY, boxEndY), y1 = Math.max(boxStartY, boxEndY);
        selectedNodes.clear();
        selectedNodeId = -1;
        for (RuleNode n : graph.nodes) {
            float[] p = worldToScreen(n.x, n.y);
            float w = screenNodeWidth(n), h = screenNodeHeight(n);
            if (p[0] < x1 && p[0] + w > x0 && p[1] < y1 && p[1] + h > y0) {
                selectedNodes.add(n.id);
            }
        }
        if (selectedNodes.size() == 1) selectedNodeId = selectedNodes.iterator().next();
    }

    // 端口悬停(高亮; 跳过不可用端口)
    private void updateHover(float mx, float my) {
        hoverNode = -1; hoverPort = -1; hoverPortOut = false;
        for (RuleNode n : graph.nodes) {
            NodeTypeDef d = RuleGraphModel.defOf(n.type);
            for (int i = 0; i < d.outputs().size(); i++) {
                if (!d.portAvailable(n, true, i)) continue;
                float[] p = outputPortPos(n, i);
                if (portHit(mx, my, p[0], p[1])) {
                    hoverNode = n.id; hoverPort = i; hoverPortOut = true; return;
                }
            }
            for (int i = 0; i < d.inputs().size(); i++) {
                if (!d.portAvailable(n, false, i)) continue;
                float[] p = inputPortPos(n, i);
                if (portHit(mx, my, p[0], p[1])) {
                    hoverNode = n.id; hoverPort = i; hoverPortOut = false; return;
                }
            }
        }
    }

    private int[] hitOutputPort(float mx, float my) {
        for (RuleNode n : graph.nodes) {
            NodeTypeDef d = RuleGraphModel.defOf(n.type);
            for (int i = 0; i < d.outputs().size(); i++) {
                if (!d.portAvailable(n, true, i)) continue;
                float[] p = outputPortPos(n, i);
                if (portHit(mx, my, p[0], p[1])) return new int[]{ n.id, i };
            }
        }
        return null;
    }
    private int[] hitInputPort(float mx, float my) {
        for (RuleNode n : graph.nodes) {
            NodeTypeDef d = RuleGraphModel.defOf(n.type);
            for (int i = 0; i < d.inputs().size(); i++) {
                if (!d.portAvailable(n, false, i)) continue;
                float[] p = inputPortPos(n, i);
                if (portHit(mx, my, p[0], p[1])) return new int[]{ n.id, i };
            }
        }
        return null;
    }
    private RuleNode hitNode(float mx, float my) {
        for (int i = graph.nodes.size() - 1; i >= 0; i--) {  // 后画的在上, 优先命中
            RuleNode n = graph.nodes.get(i);
            float[] p = worldToScreen(n.x, n.y);
            if (mx >= p[0] && mx <= p[0] + screenNodeWidth(n)
                    && my >= p[1] && my <= p[1] + screenNodeHeight(n)) {
                return n;
            }
        }
        return null;
    }
    private RuleLink hitLink(float mx, float my) {
        float best = 7f * 7f;
        RuleLink bestLink = null;
        for (RuleLink l : graph.links) {
            RuleNode fn = nodeOf(l.fromNode), tn = nodeOf(l.toNode);
            if (!linkPortsValid(l)) continue;
            float[] a = outputPortPos(fn, l.fromPort);
            float[] b = inputPortPos(tn, l.toPort);
            float dx = Math.max(48f, Math.abs(b[0] - a[0]) * 0.5f);
            float c0x = a[0] + dx, c0y = a[1], c1x = b[0] - dx, c1y = b[1];
            int segs = 16;
            float px = a[0], py = a[1];
            for (int i = 1; i <= segs; i++) {
                float t = i / (float) segs, it = 1 - t;
                float x = it * it * it * a[0] + 3 * it * it * t * c0x + 3 * it * t * t * c1x + t * t * t * b[0];
                float y = it * it * it * a[1] + 3 * it * it * t * c0y + 3 * it * t * t * c1y + t * t * t * b[1];
                float d = distToSegmentSq(mx, my, px, py, x, y);
                if (d < best) { best = d; bestLink = l; }
                px = x; py = y;
            }
        }
        return bestLink;
    }

    // ---------------- 绘制 ----------------

    /**
     * 画布网格点阵。
     *
     * <p><b>为什么需要 LOD</b>：网格点数是 `(画布/世界步长)²`，而世界步长随 zoom 缩小 ——
     * 点数 ∝ 1/zoom²。实测（1200×800 画布，gridSize=20）：
     * zoom 1.0 → 2,604 点；zoom 0.60 → 7,038 点；zoom 0.25 → **39,204 点**（1920×1000 下 77,972 点）。
     * 每个点是一次 `ImDrawList.addCircleFilled` —— 已 javap 确认那是 **native** 方法，
     * 即每点一次 JNI 过渡。39k~78k 点/帧足以把 60FPS 打到 30~45FPS，这正是"缩小画布就卡"的来源。
     *
     * <p><b>做法</b>：zoom 每减半就把步长按整数倍加倍，使屏幕上的点间距保持在合理范围。
     * 点数量降到 1/4 ~ 1/16；同时把点半径按 zoom 缩放（屏幕上大致仍是原大小），
     * 视觉上表现为"网格随缩小自动变稀"，与 Blender 的网格 LOD 语义一致。
     */
    private void drawGrid(ImDrawList dl, float ox, float oy) {
        if (zoom <= 0f) return;
        // 整数倍 LOD：让**屏幕上的点间距**保持在 gridSize×zoom 的"标准密度"附近。
        // 判据 zoom*lod >= 1 的含义：屏幕点间距 ≈ gridSize×zoom×lod 像素；
        // zoom=1 时 lod=1（间距=gridSize=20px，与旧实现相同），
        // zoom 每减半 lod 就翻倍 → 屏幕上始终看到相近密度的网格，而点数降到 1/4。
        // 用整数 lod 而非浮点 step，避免累积误差与"点落在非整数格"的偏移。
        int lod = 1;
        while (zoom * lod < 1.0f && lod < 64) lod *= 2;
        float step = gridSize * lod;

        float[] tl = screenToWorld(0, 0);
        float[] br = screenToWorld(canvasW, canvasH);
        int gx0 = (int) Math.floor(tl[0] / step) - 1, gx1 = (int) Math.ceil(br[0] / step) + 1;
        int gy0 = (int) Math.floor(tl[1] / step) - 1, gy1 = (int) Math.ceil(br[1] / step) + 1;

        // 点半径：保持屏幕上的视觉大小（等价于旧实现的 1.4f * zoom）
        float r = 1.4f * zoom;
        if (r < 0.5f) r = 0.5f;

        for (int gx = gx0; gx <= gx1; gx++) {
            float wx = gx * step * zoom + panX;
            for (int gy = gy0; gy <= gy1; gy++) {
                // 内联 worldToScreen，省掉每点一次 float[] 分配（点数上万时值得）
                dl.addCircleFilled(ox + wx, oy + (gy * step * zoom + panY), r, COL_GRID);
            }
        }
    }

    private void drawLinks(ImDrawList dl, float ox, float oy, float mx, float my) {
        // 两遍绘制: 选中连线最后(置顶, 避免被后续连线覆盖加粗金线)
        for (RuleLink l : graph.links) {
            if (l.id != selectedLinkId) drawLink(dl, ox, oy, l, false);
        }
        if (selectedLinkId >= 0) {
            RuleLink l = linkOf(selectedLinkId);
            if (l != null) drawLink(dl, ox, oy, l, true);
        }
    }

    private void drawLink(ImDrawList dl, float ox, float oy, RuleLink l, boolean sel) {
        RuleNode fn = nodeOf(l.fromNode), tn = nodeOf(l.toNode);
        if (!linkPortsValid(l)) return;
        float[] a = outputPortPos(fn, l.fromPort);
        float[] b = inputPortPos(tn, l.toPort);
        PortType t = effectivePortType(fn, true, l.fromPort);
        drawBezier(dl, ox + a[0], oy + a[1], ox + b[0], oy + b[1],
            sel ? COL_SEL_BORDER : linkColor(t), sel ? 3.2f * zoom : LINK_WIDTH * zoom);
    }

    private void drawDraggingLink(ImDrawList dl, float ox, float oy, float mx, float my) {
        if (drag != Drag.LINK) return;
        RuleNode fn = nodeOf(linkFromNode);
        if (fn == null) return;
        float[] a = outputPortPos(fn, linkFromPort);
        PortType t = effectivePortType(fn, true, linkFromPort);
        drawBezierDashed(dl, ox + a[0], oy + a[1], ox + mx, oy + my, linkColor(t), 2.0f * zoom);
    }

    /** 水平贝塞尔平滑连线(24 段采样)。 */
    private void drawBezier(ImDrawList dl, float x0, float y0, float x1, float y1, int color, float width) {
        float dx = Math.max(48f, Math.abs(x1 - x0) * 0.5f);
        float c0x = x0 + dx, c0y = y0, c1x = x1 - dx, c1y = y1;
        int segs = 24;
        float px = x0, py = y0;
        for (int i = 1; i <= segs; i++) {
            float t = i / (float) segs, it = 1 - t;
            float x = it * it * it * x0 + 3 * it * it * t * c0x + 3 * it * t * t * c1x + t * t * t * x1;
            float y = it * it * it * y0 + 3 * it * it * t * c0y + 3 * it * t * t * c1y + t * t * t * y1;
            dl.addLine(px, py, x, y, color, width);
            px = x; py = y;
        }
    }

    /** 虚线连线(拖拽中): 每 8px 画 5px。 */
    private void drawBezierDashed(ImDrawList dl, float x0, float y0, float x1, float y1, int color, float width) {
        float dx = Math.max(48f, Math.abs(x1 - x0) * 0.5f);
        float c0x = x0 + dx, c0y = y0, c1x = x1 - dx, c1y = y1;
        int segs = 48;
        float px = x0, py = y0, acc = 0f;
        for (int i = 1; i <= segs; i++) {
            float t = i / (float) segs, it = 1 - t;
            float x = it * it * it * x0 + 3 * it * it * t * c0x + 3 * it * t * t * c1x + t * t * t * x1;
            float y = it * it * it * y0 + 3 * it * it * t * c0y + 3 * it * t * t * c1y + t * t * t * y1;
            acc += 1f;
            if (acc % 8f < 5f) {
                dl.addLine(px, py, x, y, color, width);
            }
            px = x; py = y;
        }
    }

    private void drawNodes(ImDrawList dl, float ox, float oy) {
        // 控件矩形收集起点(单节点交错渲染时按节点顺序收集)
        widgetRects.clear();
        // 两遍绘制: 未选中节点在前, 选中节点最后(置顶, 保证选中高亮不被遮挡)
        // 每节点: 先画视觉再画其内嵌控件 —— 控件 z 序与所属节点一致,
        // 节点重叠时后画节点的视觉+控件整体盖住先画节点(图层正确)
        for (RuleNode n : graph.nodes) {
            if (n.id != selectedNodeId) {
                drawNode(dl, ox, oy, n);
                renderWidgetsFor(ox, oy, n);
            }
        }
        for (RuleNode n : graph.nodes) {
            if (n.id == selectedNodeId) {
                drawNode(dl, ox, oy, n);
                renderWidgetsFor(ox, oy, n);
            }
        }
    }

    /** 节点上方预览贴片(受全局开关/每节点眼睛开关控制)。 */
    /**
     * 时间轴帧变化回调（由 {@link TimelineWindow#attach()} 注册）。
     *
     * <p>语义：**拖动播放头必须让节点图重新求值**。含 {@code time} 节点的图其输出依赖帧，
     * 因此需要失效预览缓存；不含时间节点的图不受影响（它们的输出与帧无关），
     * 但这里无法廉价判断，故统一失效 —— 代价只是下一帧重建一次缩略图。
     *
     * <p>做成静态而非实例方法：{@link Timeline} 是全局单例，而监听器在初始化时注册，
     * 那时实例可能尚未创建。用 {@link ModContext} 取实例，实例为 null 时安全跳过。
     */
    public static void onTimelineFrameChanged() {
        try {
            NodeEditorWindow w = com.morescript.client.ModContext.INSTANCE.nodeEditorWindow;
            if (w == null || !w.isOpen()) return;
            w.preview.invalidateEvalCache();
            w.preview.invalidateAllPreviews();
        } catch (Throwable ignored) {
            // 初始化早期 ModContext 可能尚未构造完成：静默跳过，下一帧的哈希比对自然会重算
        }
    }

    /**
     * 当前正在编辑的图；无编辑器实例或未打开时返回 {@code null}。
     *
     * <p>供节点侧的通道名称解析器使用。只读 —— 外部不应通过它改图。
     */
    public static RuleGraph peekGraph() {
        try {
            NodeEditorWindow w = com.morescript.client.ModContext.INSTANCE.nodeEditorWindow;
            return w == null ? null : w.graph;
        } catch (Throwable ignored) {
            return null;   // 初始化早期 ModContext 尚未就绪
        }
    }

    /**
     * 把"节点 id → 可读名字"的解析规则注册给动画系统。
     *
     * <p>已迁至 {@link NodeAnimBridge#installAll()}（连同可动画属性枚举与建通道初值一起注册），
     * 保留此转发入口只为兼容旧调用点。
     *
     * @deprecated 用 {@link NodeAnimBridge#installAll()}
     */
    @Deprecated
    public static void installChannelNamer() {
        NodeAnimBridge.installAll();
    }

    private void drawNodePreview(RuleNode n, float ox, float oy) {
        if (!MoreScriptConfig.isNodeGraphPreviews()) return;
        if (zoom < 0.6f) return;   // 低缩放时隐藏贴片, 减少画面杂乱
        float[] p = worldToScreen(n.x, n.y);
        float x = ox + p[0], y = oy + p[1];
        float w = screenNodeWidth(n);
        // 预览区: 节点上方居中, 宽度不超过节点宽度
        float sc = zoom;
        float pw = Math.min(PREVIEW_W * sc, w);
        float ph = pw;
        float px = x + (w - pw) / 2f, py = y - ph - 10f * sc;
        ImDrawList dl = ImGui.getWindowDrawList();
        // 棋盘格底 + 边框
        dl.addRectFilled(px, py, px + pw, py + ph, 0xFF202027);
        int checker = 0xFF2A2A33;
        float cell = Math.max(4f, pw / 8f);
        for (int cy = 0; cy < 8; cy++) {
            for (int cx = 0; cx < 8; cx++) {
                if (((cx + cy) & 1) == 0) continue;
                dl.addRectFilled(px + cx * cell, py + cy * cell,
                    Math.min(px + (cx + 1) * cell, px + pw),
                    Math.min(py + (cy + 1) * cell, py + ph), checker);
            }
        }
        // 纹理最新化(props 变化检测)
        preview.update(n, graph, RuleGraphModel.defOf(n.type).preview());
        int glId = preview.glId(n.id);
        if (glId >= 0) {
            dl.addImage(glId, px, py, px + pw, py + ph);
        }
        dl.addRect(px, py, px + pw, py + ph, 0xFF4A4A52, 1.2f * zoom);
    }

    private boolean boolPropDef(RuleNode n, String key, boolean def) {
        Object o = n.props.get(key);
        return o instanceof Boolean b ? b : def;
    }

    private double floatPropDouble(RuleNode n, String key, double def) {
        Object o = n.props.get(key);
        if (o instanceof Number num) return num.doubleValue();
        try { return Double.parseDouble(String.valueOf(o)); } catch (Exception e) { return def; }
    }

    private void drawNode(ImDrawList dl, float ox, float oy, RuleNode n) {
        NodeTypeDef d = RuleGraphModel.defOf(n.type);
        if (d.preview() != null || d.previewable(n)) {
            drawNodePreview(n, ox, oy);   // 节点上方常驻预览(注册表描述或求值驱动)
        }
        float h = screenNodeHeight(n);
        float w = screenNodeWidth(n);
        float[] p = worldToScreen(n.x, n.y);
        float x = ox + p[0], y = oy + p[1];
        boolean sel = n.id == selectedNodeId;
        boolean multiSel = selectedNodes.contains(n.id);

        // 主体
        dl.addRectFilled(x, y, x + w, y + h, COL_NODE_BG, 7f * zoom, ImDrawFlags.RoundCornersAll);
        // 标题条(类别色, 顶部圆角)
        dl.addRectFilled(x, y, x + w, y + TITLE_H * zoom + 2f * zoom, d.color(),
            7f * zoom, ImDrawFlags.RoundCornersTop);
        // 标题文字
        dl.addText(x + 9f * zoom, y + 7f * zoom, COL_TITLE_TEXT, I18n.get(d.titleKey()));
        // 边框(活动节点金色, 其余多选节点浅蓝)
        int borderCol = sel ? COL_SEL_BORDER : (multiSel ? 0xFF6BA8FF : COL_NODE_BORDER);
        float borderW = (sel || multiSel) ? 2.2f : 1.2f;
        dl.addRect(x, y, x + w, y + h, borderCol, 7f * zoom, ImDrawFlags.RoundCornersAll, borderW);

        // 输入端口(左侧; 跳过不可用端口)
        for (int i = 0; i < d.inputs().size(); i++) {
            if (!d.portAvailable(n, false, i)) continue;
            float[] pp = inputPortPos(n, i);
            float px = ox + pp[0], py = oy + pp[1];
            boolean hov = hoverNode == n.id && hoverPort == i && !hoverPortOut;
            drawPort(dl, px, py, d.inputs().get(i), effectivePortType(n, false, i), hov, true);
        }
        // 输出端口(右侧; 跳过不可用端口)
        for (int i = 0; i < d.outputs().size(); i++) {
            if (!d.portAvailable(n, true, i)) continue;
            float[] pp = outputPortPos(n, i);
            float px = ox + pp[0], py = oy + pp[1];
            boolean hov = hoverNode == n.id && hoverPort == i && hoverPortOut;
            drawPort(dl, px, py, d.outputs().get(i), effectivePortType(n, true, i), hov, false);
        }
    }

    private void drawPort(ImDrawList dl, float px, float py, PortDef def, RuleGraphModel.PortType pt, boolean hover, boolean input) {
        int c = portColor(pt);
        // 圆半径随缩放(图形元素与控件/文字缩放一致)
        float r = (hover ? PORT_R + 2.2f : PORT_R) * zoom;
        dl.addCircleFilled(px, py, r, c);
        dl.addCircle(px, py, r, 0x99000000, 14, 1.1f);
        // 悬停外圈
        if (hover) {
            dl.addCircle(px, py, r + 3.5f * zoom, c, 20, 1.4f);
        }
        // 文字随窗口字体缩放: 偏移按缩放后文字高度居中(文字高 = fontBaseH*zoom)
        float ty = py - fontBaseH * zoom / 2f;
        float off = PORT_R * zoom + 6f * zoom;
        if (input) {
            dl.addText(px + off, ty, COL_TEXT_DIM, I18n.get(def.nameKey()));
        } else {
            float tw = ImGui.calcTextSizeX(I18n.get(def.nameKey()));
            dl.addText(px - off - tw, ty, COL_TEXT_DIM, I18n.get(def.nameKey()));
        }
    }

    // ---------------- 右键菜单 ----------------

    private void renderContextMenus() {
        if (ImGui.beginPopup("##nodeMenu")) {
            if (selectedNodeId >= 0) {
                RuleNode n = nodeOf(selectedNodeId);
                if (n != null) {
                    ImGuiSafe.textDisabled(I18n.get(RuleGraphModel.defOf(n.type).titleKey()));
                    ImGui.separator();
                    if (selectedNodes.size() > 1) {
                        if (ImGui.menuItem(I18n.get("graph_editor.delete_selected"))) deleteSelectedNodes();
                        ImGui.separator();
                    }
                    if (ImGui.menuItem(I18n.get("graph_editor.copy_node"))) {
                        pushUndo();
                        RuleNode c = new RuleNode(nextNodeId++, n.type);
                        c.x = n.x + 30f; c.y = n.y + 30f;
                        c.props.putAll(n.props);
                        graph.nodes.add(c);
                        selectedNodeId = c.id;
                        selectedNodes.clear();
                        selectedNodes.add(c.id);
                        dirty = true;
                    }
                    if (ImGui.menuItem(I18n.get("graph_editor.delete_node"))) deleteNode(n.id);
                }
            }
            ImGui.endPopup();
        }
        if (ImGui.beginPopup("##linkMenu")) {
            if (selectedLinkId >= 0) {
                if (ImGui.menuItem(I18n.get("graph_editor.delete_link"))) deleteLink(selectedLinkId);
            }
            ImGui.endPopup();
        }
        renderAddNodeMenu();
    }

    /** 右键空白 → Blender 式 Add 节点菜单(按分组二级菜单)。 */
    private void renderAddNodeMenu() {
        if (!ImGui.beginPopup("##nodeAddMenu")) return;
        ImGuiSafe.textDisabled(I18n.get("graph_editor.add_node"));
        ImGui.separator();
        List<String> groups = new ArrayList<>();
        for (NodeTypeDef d : RuleGraphModel.NODE_TYPES) {
            String key = libraryGroupKey(d);
            if (!groups.contains(key)) groups.add(key);
        }
        for (String key : groups) {
            if (!ImGui.beginMenu(I18n.get(key), true)) continue;
            for (NodeTypeDef d : RuleGraphModel.NODE_TYPES) {
                if (!libraryGroupKey(d).equals(key)) continue;
                if (ImGui.menuItem(I18n.get(d.titleKey()))) {
                    addNodeAt(d.id(), addMenuWorldX, addMenuWorldY);
                }
                if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(d.id() + "  " + portSummary(d));
            }
            ImGui.endMenu();
        }
        ImGui.endPopup();
    }

    private void deleteNode(int id) {
        if (nodeOf(id) == null) return;   // 幂等: 已删除则忽略
        preview.releaseNodePreview(id);           // 释放预览纹理
        pushUndo();
        graph.nodes.removeIf(n -> n.id == id);
        graph.links.removeIf(l -> l.fromNode == id || l.toNode == id);
        selectedNodes.remove(id);
        if (selectedNodeId == id) selectedNodeId = -1;
        dirty = true;
    }
    private void deleteLink(int id) {
        if (linkOf(id) == null) return;   // 幂等
        pushUndo();
        graph.links.removeIf(l -> l.id == id);
        if (selectedLinkId == id) selectedLinkId = -1;
        dirty = true;
    }

    // ---- 装配节点属性辅助 ----

    private String strProp(RuleNode n, String key, String def) {
        Object o = n.props.get(key);
        return o != null ? String.valueOf(o) : def;
    }

    private int intProp(RuleNode n, String key, int def) {
        Object o = n.props.get(key);
        if (o instanceof Number num) return num.intValue();
        try { return Integer.parseInt(String.valueOf(o)); } catch (Exception e) { return def; }
    }

    // ==================================================================
    // 工具
    // ==================================================================

    private void zoomAt(float mx, float my, float steps) {
        if (steps == 0) return;
        float f = steps > 0 ? 1.18f : 1f / 1.18f;
        float nz = Math.max(0.25f, Math.min(2.5f, zoom * f));
        if (nz == zoom) return;
        float wx = (mx - panX) / zoom, wy = (my - panY) / zoom;
        zoom = nz;
        panX = mx - wx * zoom;
        panY = my - wy * zoom;
    }

    private float dist2(float ax, float ay, float bx, float by) {
        float dx = ax - bx, dy = ay - by;
        return dx * dx + dy * dy;
    }
    private float distToSegmentSq(float px, float py, float ax, float ay, float bx, float by) {
        float abx = bx - ax, aby = by - ay;
        float t = ((px - ax) * abx + (py - ay) * aby) / (abx * abx + aby * aby + 1e-8f);
        t = Math.max(0f, Math.min(1f, t));
        float cx = ax + abx * t, cy = ay + aby * t;
        return dist2(px, py, cx, cy);
    }
}
