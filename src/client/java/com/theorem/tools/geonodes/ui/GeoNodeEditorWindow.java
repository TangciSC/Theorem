package com.theorem.tools.geonodes.ui;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.theorem.i18n.I18n;
import com.theorem.tools.geonodes.core.EvalResult;
import com.theorem.tools.geonodes.core.FrameContext;
import com.theorem.tools.geonodes.core.GeoEvaluator;
import com.theorem.tools.geonodes.core.GeoGraph;
import com.theorem.tools.geonodes.core.GeoLink;
import com.theorem.tools.geonodes.core.GeoNode;
import com.theorem.tools.geonodes.core.GeoNodeRegistry;
import com.theorem.tools.geonodes.core.GeoNodeTypeIds;
import com.theorem.tools.geonodes.core.GeometrySet;
import com.theorem.tools.geonodes.core.LinkRules;
import com.theorem.tools.geonodes.core.Mesh;
import com.theorem.tools.geonodes.core.NodeDef;
import com.theorem.tools.geonodes.core.PortDef;
import com.theorem.tools.geonodes.core.SocketType;
import com.theorem.tools.geonodes.core.SocketValue;
import com.theorem.tools.geonodes.core.WidgetKind;
import com.theorem.tools.geonodes.core.WidgetSpec;
import com.theorem.tools.nodegraph.ColorFunc;
import com.theorem.tools.timeline.Timeline;
import com.theorem.ui.ImGuiSafe;
import com.theorem.ui.TheoremTheme;
import com.theorem.ui.TheoremWindowScope;
import com.theorem.ui.TheoremWindowState;
import com.theorem.ui.RampEditor;

import imgui.moulberry92.ImDrawList;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.flag.ImDrawFlags;
import imgui.moulberry92.flag.ImGuiFocusedFlags;
import imgui.moulberry92.flag.ImGuiKey;
import imgui.moulberry92.flag.ImGuiMouseCursor;
import imgui.moulberry92.flag.ImGuiStyleVar;
import imgui.moulberry92.flag.ImGuiTreeNodeFlags;
import imgui.moulberry92.flag.ImGuiWindowFlags;
import imgui.moulberry92.type.ImString;

/**
 * 几何节点编辑器主窗口（MVP）。
 *
 * <h2>设计定位（见 00-architecture.md §6）</h2>
 * <p>新写、不复制旧 {@code NodeEditorWindow}（2668 行、与 RuleGraph 强绑定）。本类只依赖
 * {@code geonodes.core} 的公开契约 + 三个既有 UI 基座（{@link TheoremWindowState} /
 * {@link TheoremWindowScope} / {@link TheoremTheme}）。不 import 旧 {@code tools.nodegraph} 的图/求值类；
 * 仅按 task-12 允许复用其**纯函数库/共享控件** {@link ColorFunc}（RampStop/渐变求值）与
 * {@link RampEditor}（色带条绘制），不改旧包任何文件。
 *
 * <h2>结构</h2>
 * <ul>
 *   <li>顶部工具栏：新建/保存/加载/图名/自动布局/适应视图/撤销/重做；含 voxelize_world 节点时追加「落地一次」；</li>
 *   <li>中部：左侧画布（ImDrawList 自绘 + 真 ImGui 控件混排）、右侧可折叠 3D 线框预览；</li>
 *   <li>底部状态栏：节点/连线数、求值耗时、valid/reason、几何 V/E/F 统计、体素世界状态（活动时）。</li>
 * </ul>
 *
 * <h2>求值接线</h2>
 * <p>编辑器持有 {@link GeoGraph} 与 {@link GeoEvaluator}。参数/结构变化置 dirty，每帧读取
 * {@link Timeline} 的浮点帧构造 {@link FrameContext}；只有 dirty 或帧变化时才求值，
 * 且两次求值间隔 ≥ {@link #EVAL_THROTTLE_NS}（拖动参数期间避免每帧重算几何）。
 * 求值结果缓存在 {@link #lastResult} 里供画布（节点统计行）与预览面板使用。
 *
 * <h2>撤销/重做</h2>
 * <p>用 {@link GeoGraphIo#snapshotCopy(GeoGraph)} 做整图深拷贝快照，栈深 {@link #UNDO_DEPTH}=50。
 * 结构性修改（加/删节点、连线、加载、新建）前直接 push；参数控件在"激活瞬间"抓一次
 * 编辑前快照，只在真的产生变化时才入栈（一次拖动 = 一条撤销记录）。
 */
public final class GeoNodeEditorWindow {

    // ==================================================================
    // 常量 / 窗口状态
    // ==================================================================

    /** 窗口状态（key 全局唯一；开合动画/尺寸记忆由 TheoremWindowScope 负责）。 */
    private static final TheoremWindowState STATE = new TheoremWindowState("geonodes");

    /** 撤销栈深度（与旧编辑器一致的 50）。 */
    private static final int UNDO_DEPTH = 50;
    /** 求值节流间隔：100ms（架构 §5.4：≥100ms 或参数停稳后再算）。 */
    private static final long EVAL_THROTTLE_NS = 100_000_000L;
    /** 画布缩放范围（架构 §6.1：0.25–2.5）。 */
    private static final float MIN_ZOOM = 0.25f;
    private static final float MAX_ZOOM = 2.5f;
    private static final float ZOOM_STEP = 1.18f;
    /** 右侧预览面板默认宽度（像素；任务 A 要求会话内保持，存静态字段）。 */
    private static final float DEFAULT_PREVIEW_W = 300f;
    /** 预览面板最小宽度（像素）。 */
    private static final float MIN_PREVIEW_W = 180f;
    /** 预览面板最大宽度占可用宽的比例。 */
    private static final float MAX_PREVIEW_RATIO = 0.6f;
    /** 竖向分隔条宽度（像素）。 */
    private static final float SPLITTER_W = 6f;
    /** 预览宽度：静态字段，窗口会话内保持（不落盘；双击分隔条复位默认值）。 */
    private static float previewPanelWidth = DEFAULT_PREVIEW_W;

    // ==================================================================
    // 数据与求值
    // ==================================================================

    /** 当前编辑的图（撤销/加载时整体替换引用）。 */
    private GeoGraph graph = new GeoGraph();
    private final GeoEvaluator evaluator = new GeoEvaluator();

    /** 图内容版本号（任何影响求值的修改都自增；进入 FrameContext）。 */
    private long graphRevision = 1L;
    /** 是否需要重新求值。 */
    private boolean dirty = true;
    /** 最近一次求值结果（画布统计行 / 预览 / 状态栏共用；也是体素协调器 tick/bakeNow 的输入）。 */
    private EvalResult lastResult;
    /** 最近一次求值使用的帧上下文（与 lastResult 配套，tick/bakeNow 直接复用，不重复求值）。 */
    private FrameContext lastFrame;
    private long lastEvalNanos = 0L;
    private double lastEvalFrame = Double.NaN;
    private int lastEvalFps = -1;

    // ==================================================================
    // 体素化协调器（voxelize_world 输出节点）
    // ==================================================================

    /**
     * 体素化到世界的协调器（实现于 {@code ui/GeoVoxelCoordinator}，API 由 Lead 固定；编辑器只消费）。
     *
     * <p>职责：每帧 tick 轮询后台 worker、把脏差量写进世界、清理已删除/禁用的节点；bakeNow 一次性落地。
     * 编辑器只提供 graph + 最近一次 EvalResult/FrameContext + 当前毫秒时间。
     *
     * <p><b>已知限制（协调器实现，写在编辑器侧便于排查）</b>：
     * <ul>
     *   <li>实时重建每次写世界都会产生一条 Axiom 历史记录（引擎限制，协调器用节流控制频率）；</li>
     *   <li>单次改动 &gt; 30 万方块会跳过该帧（避免主线程长时间占用）。</li>
     * </ul>
     * <p>线程约束：tick/bakeNow/clearAndStop 都会写世界，只能在渲染线程（{@link #render()}）里调用。
     */
    private final GeoVoxelCoordinator voxelizer = new GeoVoxelCoordinator();
    /** 窗口关闭后是否已执行过 clearAndStop（幂等防重复；重新打开窗口时复位）。 */
    private boolean voxelClearRequested;

    // ==================================================================
    // 撤销 / 重做
    // ==================================================================

    private final List<GeoGraph> undoStack = new ArrayList<>();
    private final List<GeoGraph> redoStack = new ArrayList<>();
    /** 参数控件"编辑前"快照（激活瞬间抓取；真正产生变化时才入栈）。 */
    private GeoGraph pendingParamSnapshot;
    private String pendingParamKey;
    /** 节点拖拽"开始前"快照（第一次移动时才入栈）。 */
    private GeoGraph pendingNodeDragSnapshot;

    // ==================================================================
    // UI 状态
    // ==================================================================

    private final ImString graphNameBuf = new ImString(64);
    private final ImString addSearchBuf = new ImString(64);
    /** 基准字体大小（在未缩放的窗口字体下缓存一次；画布缩放以它为基准）。 */
    private float fontBaseSize = -1f;
    /** 预览面板是否展开（折叠时把宽度还给画布）。 */
    private boolean previewOpen = true;
    /** 分隔条本帧悬停/拖动状态（视觉在画布之后绘制，需要记住刚提交的热区状态）。 */
    private boolean splitterHovered;
    private boolean splitterActive;
    private final GeoCanvasView previewView = new GeoCanvasView();
    /** 保存文件列表缓存（避免每帧扫目录）。 */
    private List<String> graphFiles = List.of();
    private boolean graphListDirty = true;
    private long graphListNanos = 0L;

    // ---- 画布视图 ----
    private float panX = 0f;
    private float panY = 0f;
    private float zoom = 1f;
    private float canvasW = 1f;
    private float canvasH = 1f;

    // ---- 选择 ----
    private final Set<Integer> selectedNodes = new LinkedHashSet<>();
    private int selectedNodeId = -1;
    private int selectedLinkId = -1;

    // ---- 交互状态机 ----
    private enum Drag {
        NONE, PAN, RMB, NODE, LINK, BOX
    }

    private Drag drag = Drag.NONE;
    private int panButton = 2;
    private float rmbDownX, rmbDownY;
    private boolean rmbMoved;
    private final Map<Integer, float[]> dragOrigins = new HashMap<>();
    private float dragStartWorldX, dragStartWorldY;
    private int linkFromNode = -1;
    private int linkFromPortIndex = -1;
    private boolean boxSelecting;
    private float boxStartX, boxStartY, boxEndX, boxEndY;
    private float addMenuWorldX, addMenuWorldY;
    // 悬停（本帧命中，供下一帧绘制高亮；差一帧无感）
    private int hoverNodeId = -1;
    private int hoverPortIndex = -1;
    private boolean hoverPortIsOutput;
    private int hoverLinkId = -1;

    /** 本帧节点内嵌控件的屏幕矩形（用于画布输入仲裁：控件上的点击不触发画布交互）。 */
    private final List<float[]> widgetRects = new ArrayList<>();
    /** TEXT 控件的持久输入缓冲（ImGui 文本输入的经典陷阱：每帧新建缓冲会导致输入被覆盖）。 */
    private final Map<String, ImString> textBufs = new HashMap<>();
    private final Map<String, Integer> lastTextEditFrame = new HashMap<>();
    /** 控件渲染异常计数（节流日志，避免单控件异常刷屏）。 */
    private final Map<String, Integer> widgetErrors = new HashMap<>();
    /** 求值异常计数（节流日志）。 */
    private final Map<String, Integer> evalErrors = new HashMap<>();

    /** 每节点 RampEditor 会话状态（选中/拖动色标），跨帧保持；节点删除/撤销后清理。 */
    private final Map<Integer, RampEditor.State> rampStates = new HashMap<>();
    /** RAMP 控件"编辑前"快照：点击控件时抓取，onCommit 时才入撤销栈（避免把改动后状态当撤销点）。 */
    private GeoGraph pendingRampSnapshot;
    private int pendingRampNodeId = -1;
    private String pendingRampPropKey;
    /** 未知 WidgetKind 只记录一次日志，防止每帧刷屏。 */
    private final Set<WidgetKind> loggedWidgetKinds = new HashSet<>();

    // ==================================================================
    // 生命周期
    // ==================================================================

    /** 打开窗口（只改状态，不做文件 IO）。 */
    public void open() {
        STATE.open();
        graphNameBuf.set(graph.name == null ? "" : graph.name);
        resetInteraction();
        voxelClearRequested = false;   // 重开窗口：允许下一次关闭时再次 clearAndStop
        dirty = true;   // 第一次渲染时求值一次，画布统计/预览立即有数据
    }

    public void close() {
        STATE.close();
        // 注意：这里**不能**调 voxelizer.clearAndStop() —— 它会写世界（AIR 差量），
        // 必须在渲染线程的 render() 里做；关闭后的清理见 render() 开头的逻辑。
        resetInteraction();
        selectedNodes.clear();
        selectedNodeId = -1;
        selectedLinkId = -1;
        pendingParamSnapshot = null;
        pendingNodeDragSnapshot = null;
    }

    public boolean isOpen() {
        return STATE.isOpen();
    }

    /** 供外部（工具/笔刷）只读访问当前图。 */
    public GeoGraph getGraph() {
        return graph;
    }

    // ==================================================================
    // 主渲染
    // ==================================================================

    public void render() {
        if (!STATE.isOpen()) {
            // 窗口已关闭但协调器仍在活动：必须在本函数（渲染线程）里清理。
            // clearAndStop 会写世界（AIR 差量），而 close() 可能由菜单/其它路径触发（线程不确定），
            // 所以清理放在 render() 而不是 close()。幂等 + 本地 boolean 防每帧重复调用。
            if (!voxelClearRequested) {
                voxelClearRequested = true;
                try {
                    GeoVoxelCoordinator.Status st = voxelizer.status();
                    if (st != null && st.active()) {
                        voxelizer.clearAndStop();
                    }
                } catch (Throwable t) {
                    logThrottled(evalErrors, "voxel-clear", t);
                }
            }
            return;
        }
        // 窗口重新打开：允许下一次关闭时再次清理
        voxelClearRequested = false;
        // 先求值再画：本帧画布/预览/状态栏用的是最新结果（参数编辑产生的 dirty 下一帧才生效，
        // 与 100ms 节流一致；拖动参数时预览以 ~10Hz 刷新）。
        tickEvaluation();
        // 求值完成/缓存命中之后：**每帧**驱动体素协调器（轮询 worker、清理、写世界都在 tick 内完成）。
        // 复用 lastResult/lastFrame，不做第二次求值。
        try {
            voxelizer.tick(graph, lastResult, lastFrame, System.currentTimeMillis());
        } catch (Throwable t) {
            logThrottled(evalErrors, "voxel-tick", t);
        }
        if (fontBaseSize < 0f) {
            fontBaseSize = Math.max(1f, ImGui.getFontSize());
        }
        // 尺寸只设首次默认值；最小约束防止用户把窗口拖到画布不可用
        ImGui.setNextWindowSizeConstraints(900f, 560f, Float.MAX_VALUE, Float.MAX_VALUE);
        TheoremWindowScope.frame(STATE, I18n.get("geonodes.title"), 1100f, 700f,
                ImGuiWindowFlags.NoScrollbar | ImGuiWindowFlags.NoScrollWithMouse, () -> {
                    // 防崩护栏：窗口内容渲染异常不得让整个客户端渲染帧崩溃。
                    // 这里位于 TheoremWindowScope 的 body 内，所有 begin/end 已在各自的 finally 里配对，
                    // 捕获后窗口栈仍然一致，只损失本帧该窗口的绘制。
                    try {
                        renderBody();
                    } catch (Throwable t) {
                        logThrottled(evalErrors, "render", t);
                    }
                });
    }

    private void renderBody() {
        renderToolbar();
        ImGui.separator();

        float usedTop = ImGui.getCursorPosY();
        float statusH = ImGui.getTextLineHeight() + ImGui.getStyle().getItemSpacingY();
        float sep = ImGui.getStyle().getItemSpacingY();
        float contentBottom = ImGui.getWindowContentRegionMaxY();
        float mainH = Math.max(80f, contentBottom - usedTop - statusH - sep);
        renderMainArea(mainH);

        ImGui.separator();
        renderStatusBar();
    }

    // ==================================================================
    // 求值接线
    // ==================================================================

    private void tickEvaluation() {
        double frame = Timeline.get().frameFloat();
        int fps = Timeline.get().fps();
        boolean frameChanged = frame != lastEvalFrame || fps != lastEvalFps;
        if (!dirty && !frameChanged) {
            return;
        }
        long now = System.nanoTime();
        if (lastEvalNanos != 0L && now - lastEvalNanos < EVAL_THROTTLE_NS) {
            return;   // 节流：拖动参数期间最多 10 次/秒
        }
        lastEvalNanos = now;
        lastEvalFrame = frame;
        lastEvalFps = fps;
        dirty = false;
        FrameContext ctx = FrameContext.of(frame, fps, graphRevision);
        lastFrame = ctx;
        try {
            EvalResult r = evaluator.evaluate(graph, ctx);
            lastResult = r != null ? r : EvalResult.failed(null);
        } catch (Throwable t) {
            // 求值器尚未就绪/节点内部异常：只记失败结果，绝不让渲染线程崩
            lastResult = EvalResult.failed(null);
            logThrottled(evalErrors, "evaluate", t);
        }
    }

    /** 标记图已变化（下次 tick 重新求值）。 */
    private void markDirty() {
        dirty = true;
        graphRevision++;
    }

    // ==================================================================
    // 工具栏
    // ==================================================================

    private void renderToolbar() {
        float s = tbScale();
        if (ImGui.button(I18n.get("geonodes.toolbar.new") + "##gnNew")) {
            newGraph();
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("geonodes.toolbar.save") + "##gnSave")) {
            saveGraph();
        }
        ImGui.sameLine();
        // 加载下拉：文件列表低频刷新（2s）并支持 dirty 立即刷新
        ensureGraphList();
        ImGui.setNextItemWidth(130f * s);
        if (ImGui.beginCombo("##gnLoadCombo", I18n.get("geonodes.toolbar.load"))) {
            for (String name : graphFiles) {
                if (ImGui.selectable(name)) {
                    loadGraph(name);
                }
            }
            ImGui.endCombo();
        }
        ImGui.sameLine();
        ImGuiSafe.text(I18n.get("geonodes.toolbar.graph_name"));
        ImGui.sameLine();
        ImGui.setNextItemWidth(140f * s);
        ImGui.inputText("##gnGraphName", graphNameBuf);
        ImGui.sameLine();
        if (ImGui.button(I18n.get("geonodes.toolbar.auto_layout") + "##gnAutoLayout")) {
            autoLayout();
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("geonodes.toolbar.frame_all") + "##gnFrameAll")) {
            frameAll();
        }
        ImGui.sameLine();
        ImGui.beginDisabled(undoStack.isEmpty());
        if (ImGui.button(I18n.get("geonodes.toolbar.undo") + "##gnUndo")) {
            undo();
        }
        ImGui.endDisabled();
        ImGui.sameLine();
        ImGui.beginDisabled(redoStack.isEmpty());
        if (ImGui.button(I18n.get("geonodes.toolbar.redo") + "##gnRedo")) {
            redo();
        }
        ImGui.endDisabled();
        // 体素化按钮组：仅当图里有 voxelize_world 节点时出现
        if (hasVoxelizeWorldNode()) {
            GeoVoxelCoordinator.Status vst = voxelizer.status();
            boolean baking = vst != null && vst.baking();
            boolean hasCache = !baking && vst != null && vst.cachedFrames() > 0;
            // 空间不足时整组换行：默认 1100px 宽下「落地一次+烘焙动画(+清除缓存)」可能被窗口右边缘裁掉
            float needW = buttonTextWidth(I18n.get("geonodes.toolbar.bake"))
                    + buttonTextWidth(baking ? I18n.get("geonodes.toolbar.bake_cancel")
                            : I18n.get("geonodes.toolbar.bake_anim"))
                    + (hasCache ? buttonTextWidth(I18n.get("geonodes.toolbar.bake_clear")) : 0f)
                    + 24f * s;
            if (ImGui.getCursorPosX() + needW > ImGui.getWindowContentRegionMaxX()) {
                ImGui.newLine();
            } else {
                ImGui.sameLine();
            }
            // 「落地一次」：一次性把当前几何写入世界
            // 回放模式下禁用：否则实时结果会被下一帧的缓存回放覆盖（coordinator 回放优先），造成闪烁。
            boolean inPlayback = vst != null && vst.playback();
            ImGui.beginDisabled(lastResult == null || lastFrame == null || inPlayback);
            if (ImGui.button(I18n.get("geonodes.toolbar.bake") + "##gnBake")) {
                bakeVoxelsNow();
            }
            ImGui.endDisabled();
            // 「烘焙动画 / 停止烘焙」：同一位置按 baking 状态切换（逐帧预计算，回放零抖动）
            ImGui.sameLine();
            if (baking) {
                if (ImGui.button(I18n.get("geonodes.toolbar.bake_cancel") + "##gnBakeCancel")) {
                    cancelBakeSafe();
                }
            } else {
                // 首次求值前禁用：协调器需要当前 EvalResult/FrameContext 才能确定几何来源
                ImGui.beginDisabled(lastResult == null || lastFrame == null);
                if (ImGui.button(I18n.get("geonodes.toolbar.bake_anim") + "##gnBakeAnim")) {
                    startBakeAnimSafe();
                }
                ImGui.endDisabled();
            }
            // 有缓存且非烘焙中：「清除烘焙缓存」小按钮（复用同排空间）
            if (hasCache) {
                ImGui.sameLine();
                if (ImGui.smallButton(I18n.get("geonodes.toolbar.bake_clear") + "##gnBakeClear")) {
                    clearBakeCacheSafe();
                }
            }
        }

        // 快捷键：仅窗口（含画布/预览等子窗口）聚焦时生效；文本输入期间不抢 Z/Y/Delete/Esc
        // 注意用 ChildWindows：点击画布后焦点在画布 child 上，不带该 flags 时 isWindowFocused() 会返回 false。
        if (ImGui.isWindowFocused(ImGuiFocusedFlags.ChildWindows)
                && !ImGui.getIO().getWantTextInput()) {
            // 拖动控件时不响应删除/撤销，避免"正在拖滑块却把节点删了"
            boolean idle = !ImGui.isAnyItemActive();
            if (idle && ImGui.isKeyPressed(ImGuiKey.Z) && ImGui.getIO().getKeyCtrl()) {
                undo();
            }
            if (idle && ImGui.isKeyPressed(ImGuiKey.Y) && ImGui.getIO().getKeyCtrl()) {
                redo();
            }
            if (idle && ImGui.isKeyPressed(ImGuiKey.Delete)) {
                deleteSelection();
            }
            if (ImGui.isKeyPressed(ImGuiKey.Escape)) {
                clearSelection();
            }
        }
    }

    /** 工具栏/窗口内使用的 UI 缩放（窗口字体相对 16px 的倍数）。 */
    private float tbScale() {
        return Math.max(0.5f, ImGui.getFontSize() / 16f);
    }

    /** 估算一个按钮的宽度（文本像素宽 + 左右 FramePadding），用于工具栏自动换行判断。 */
    private float buttonTextWidth(String text) {
        return ImGui.calcTextSizeX(text == null ? "" : text)
                + 2f * ImGui.getStyle().getFramePaddingX() + 8f;
    }

    // ==================================================================
    // 主区域：画布 + 预览
    // ==================================================================

    private void renderMainArea(float mainH) {
        ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, 0f, 0f);
        ImGui.beginChild("##gnMain", 0f, mainH, 0, ImGuiWindowFlags.NoScrollbar | ImGuiWindowFlags.NoScrollWithMouse);
        ImGui.popStyleVar();
        try {
            // 主区域用"显式屏幕坐标"布局：画布 | 6px 分隔条 | 预览（任务 A）。
            // 与 sameLine 流式布局相比，显式坐标让分隔条宽度/拖动计算与子窗口宽度一一对应，不会出现累计间距误差。
            float contentX = ImGui.getCursorScreenPosX();
            float contentY = ImGui.getCursorScreenPosY();
            float availW = Math.max(40f, ImGui.getContentRegionAvailX());
            float availH = Math.max(40f, ImGui.getContentRegionAvailY());

            if (previewOpen) {
                // ① 先提交分隔条热区并处理拖动（先处理再布局，画布/预览同帧跟手）
                float pw = clampPreviewWidth(previewPanelWidth, availW);
                float sepX = contentX + availW - pw - SPLITTER_W;
                renderPreviewSplitter(sepX, contentY, availH, availW);
                pw = clampPreviewWidth(previewPanelWidth, availW);
                previewPanelWidth = pw;
                float canvasWpx = Math.max(40f, availW - pw - SPLITTER_W);
                // ② 画布
                renderCanvasArea(contentX, contentY, canvasWpx, availH);
                // ③ 分隔条视觉（画布之后提交 → 画在画布图元之上，边界清晰）
                drawPreviewSplitterVisual(contentX + canvasWpx, contentY, availH);
                // ④ 预览
                renderPreviewArea(contentX + canvasWpx + SPLITTER_W, contentY, pw, availH);
            } else {
                // 折叠：隐藏预览内容与分隔条；只保留窄标题列用于重新展开。
                float headerW = collapsedPreviewWidth(availW);
                float canvasWpx = Math.max(40f, availW - headerW - 4f);
                renderCanvasArea(contentX, contentY, canvasWpx, availH);
                renderPreviewArea(contentX + canvasWpx + 4f, contentY, headerW, availH);
            }
        } finally {
            ImGui.endChild();
        }
    }

    /** 画布子窗口（padding=0：绘制区/裁剪区/热区三者对齐）。 */
    private void renderCanvasArea(float x, float y, float w, float h) {
        ImGui.setCursorScreenPos(x, y);
        ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, 0f, 0f);
        ImGui.beginChild("##gnCanvas", w, h, 0,
                ImGuiWindowFlags.NoScrollbar | ImGuiWindowFlags.NoScrollWithMouse);
        ImGui.popStyleVar();
        try {
            renderCanvas();
        } finally {
            ImGui.endChild();
        }
    }

    /** 预览子窗口（内容留边 6px）。 */
    private void renderPreviewArea(float x, float y, float w, float h) {
        ImGui.setCursorScreenPos(x, y);
        ImGui.pushStyleVar(ImGuiStyleVar.WindowPadding, 6f, 6f);
        ImGui.beginChild("##gnPreview", w, h, 0,
                ImGuiWindowFlags.NoScrollbar | ImGuiWindowFlags.NoScrollWithMouse);
        ImGui.popStyleVar();
        try {
            renderPreviewPanel();
        } finally {
            ImGui.endChild();
        }
    }

    /**
     * 分隔条热区与拖动逻辑：左键按住左右拖动改变预览宽度；双击复位默认 300px。
     * 拖动期间只改静态宽度，不触发任何图数据修改。
     */
    private void renderPreviewSplitter(float sepX, float y, float h, float availW) {
        ImGui.setCursorScreenPos(sepX, y);
        ImGui.invisibleButton("##gnPreviewSplitter", SPLITTER_W, h);
        splitterHovered = ImGui.isItemHovered();
        splitterActive = ImGui.isItemActive();
        if (splitterHovered) {
            ImGui.setMouseCursor(ImGuiMouseCursor.ResizeEW);
        }
        if (splitterActive && ImGui.isMouseDragging(0)) {
            // 分隔条向右拖 = 画布变宽 = 预览变窄（鼠标位移直接映射到宽度变化）
            previewPanelWidth = clampPreviewWidth(
                    previewPanelWidth - ImGui.getIO().getMouseDeltaX(), availW);
        }
        if (splitterHovered && ImGui.isMouseDoubleClicked(0)) {
            previewPanelWidth = DEFAULT_PREVIEW_W;
        }
    }

    /** 分隔条视觉：静止=BG_PANEL、悬停=LINE、拖动=ACCENT（与项目"进行中操作"的橙色语义一致）。 */
    private void drawPreviewSplitterVisual(float sepX, float y, float h) {
        ImDrawList dl = ImGui.getWindowDrawList();
        int col = splitterActive ? TheoremTheme.argb(TheoremTheme.ACCENT)
                : splitterHovered ? TheoremTheme.argb(TheoremTheme.LINE)
                : TheoremTheme.argb(TheoremTheme.BG_PANEL);
        dl.addRectFilled(sepX, y, sepX + SPLITTER_W, y + h, col);
        // 中间竖向握把：两条 1px 短竖线（悬停/拖动时提亮，提示可拖）
        int grip = TheoremTheme.argb(splitterActive ? TheoremTheme.TEXT_HI : TheoremTheme.TEXT_FAINT,
                splitterHovered || splitterActive ? 0.9f : 0.45f);
        float cx = sepX + SPLITTER_W * 0.5f;
        float cy = y + h * 0.5f;
        dl.addLine(cx - 1f, cy - 10f, cx - 1f, cy + 10f, grip, 1f);
        dl.addLine(cx + 1f, cy - 10f, cx + 1f, cy + 10f, grip, 1f);
    }

    /** 预览宽度 clamp：最小 180px，最大可用宽 × 0.6（窗口极窄时退化为比例上限）。 */
    private static float clampPreviewWidth(float w, float availW) {
        float max = availW * MAX_PREVIEW_RATIO;
        if (max < MIN_PREVIEW_W) {
            return Math.max(60f, max);
        }
        return Math.max(MIN_PREVIEW_W, Math.min(w, max));
    }

    /** 折叠态窄标题列宽度（仅够显示可点击的标题，用于重新展开）。 */
    private float collapsedPreviewWidth(float availW) {
        float headerW = ImGui.calcTextSizeX(I18n.get("geonodes.preview.title")) + 44f * tbScale();
        return Math.min(availW * 0.5f, headerW);
    }

    private void renderPreviewPanel() {
        // 标题随语言变化，但折叠状态不能因切语言丢失 —— 用 ### 固定 ImGui ID（项目不变量 #4）
        String title = I18n.get("geonodes.preview.title") + "###gnPreviewHeader";
        previewOpen = ImGui.collapsingHeader(title, ImGuiTreeNodeFlags.DefaultOpen);
        if (!previewOpen) {
            return;
        }
        float x = ImGui.getCursorScreenPosX();
        float y = ImGui.getCursorScreenPosY();
        float w = ImGui.getContentRegionAvailX();
        float h = ImGui.getContentRegionAvailY();
        GeometrySet geom = lastResult == null ? GeometrySet.empty() : lastResult.outputOrEmpty();
        try {
            previewView.render(geom, x, y, w, h);
        } catch (Throwable t) {
            // 预览是纯绘制；异常只影响本帧预览，不让整个窗口/客户端崩
            logThrottled(widgetErrors, "preview", t);
        }
    }

    // ==================================================================
    // 画布：尺寸度量（跟随字体缩放，画布内字体已乘 zoom）
    // ==================================================================

    /**
     * 当前上下文的"UI 单位"（相对 16px 基准字体的倍数）。
     * <ul>
     *   <li>窗口/工具栏上下文：{@code baseFontSize/16}（Axiom 的 UI 缩放，通常 1）；</li>
     *   <li>画布内：字体被 push 成 {@code baseFontSize*zoom}，因此返回 {@code baseScale*zoom}。</li>
     * </ul>
     * 节点世界坐标以"窗口上下文的 UI 单位"为长度基准：屏幕尺寸 = 世界尺寸 × zoom，
     * 而 nodeWidth()/nodeHeight() 在任一上下文都返回"当前上下文的像素"，
     * 换算关系见 {@link #nodeWidthWorld}/{@link #nodeHeightWorld}。这样画布文字/控件与节点体
     * 始终按同一比例缩放，UI 缩放不是 1 时也不会出现"标题条比文字矮"。
     */
    private float ui() {
        return Math.max(0.01f, ImGui.getFontSize() / 16f);
    }

    /** 基准字体相对 16px 的缩放（Axiom UI 缩放；在窗口上下文等于 {@link #ui()}）。 */
    private float baseScale() {
        return fontBaseSize > 0f ? Math.max(0.01f, fontBaseSize / 16f) : 1f;
    }

    /** 世界坐标 → 屏幕像素的比例：节点 x/y 以"基准 16px 字体像素"为世界单位。 */
    private float worldScale() {
        return baseScale() * zoom;
    }

    private float titleH() {
        return 24f * ui();
    }

    private float titleGap() {
        return 2f * ui();
    }

    private float rowH() {
        return Math.max(22f * ui(), ImGui.getFrameHeight() + 4f * ui());
    }

    private float pad() {
        return 8f * ui();
    }

    private float portLabelOff() {
        return 14f * ui();
    }

    /** 端口 inline 控件宽度：VECTOR 端口用三分量 dragFloat3、RAMP 控件需要色带宽度。 */
    private float inlineWidgetWidth(SocketType portType, WidgetSpec ws) {
        if (ws != null && ws.kind() == WidgetKind.RAMP) {
            return 220f * ui();
        }
        return (portType == SocketType.VECTOR ? 168f : 104f) * ui();
    }

    /** 当前节点上最宽的可见 inline 控件宽度（未连接才可见）。 */
    private float maxInlineWidgetWidth(GeoNode n, NodeDef d) {
        float w = 0f;
        for (PortDef p : d.inputs()) {
            if (p.inlineWidget() != null && !inputLinked(n.id, p.id())) {
                w = Math.max(w, inlineWidgetWidth(p.type(), p.inlineWidget()));
            }
        }
        return w;
    }

    /**
     * inline RAMP 控件额外占用的行数。
     * <p>RAMP 需要 4 行：渐变条 2 行 + 色标颜色编辑 2 行；端口行只占 1 行，因此后续端口行整体下移 3 行。
     * （当前 color_ramp 节点用的是节点级 RAMP，这里是给"未来 inline RAMP"预留的通用布局支持。）
     */
    private int inlineRampExtraRows(GeoNode n, NodeDef d) {
        int extra = 0;
        for (PortDef p : d.inputs()) {
            if (p.inlineWidget() != null && p.inlineWidget().kind() == WidgetKind.RAMP
                    && !inputLinked(n.id, p.id())) {
                extra += 3;
            }
        }
        return extra;
    }

    /** 输入端口在节点行网格中的行号（前面若有 inline RAMP 需整体下移）。 */
    private int inputRowIndex(GeoNode n, NodeDef d, int portIndex) {
        int extra = 0;
        for (int i = 0; i < portIndex && i < d.inputs().size(); i++) {
            PortDef p = d.inputs().get(i);
            if (p.inlineWidget() != null && p.inlineWidget().kind() == WidgetKind.RAMP
                    && !inputLinked(n.id, p.id())) {
                extra += 3;
            }
        }
        return portIndex + extra;
    }

    /** 节点端口区总行数 = max(输入行数含 inline RAMP 扩展, 输出行数)。 */
    private int portRows(GeoNode n, NodeDef d) {
        int inRows = d.inputs().size() + inlineRampExtraRows(n, d);
        return Math.max(inRows, d.outputs().size());
    }

    /** 单个节点级控件占用的行数（RAMP = 4 行 + 可选标签行；其余 = 1 行）。 */
    private int widgetRowCount(WidgetSpec ws) {
        if (ws.kind() == WidgetKind.RAMP) {
            return 4 + (ws.labelKey() != null ? 1 : 0);
        }
        return 1;
    }

    /** 节点级控件总行数。 */
    private int nodeWidgetRows(GeoNode n, NodeDef d) {
        int rows = 0;
        for (WidgetSpec ws : visibleNodeWidgets(n, d)) {
            rows += widgetRowCount(ws);
        }
        return rows;
    }

    private float colGap() {
        return 26f * ui();
    }

    /** 节点世界宽度（供工具栏/自动布局在窗口上下文使用）。 */
    private float nodeWidthWorld(GeoNode n) {
        return nodeWidth(n) / ui();
    }

    private float nodeHeightWorld(GeoNode n) {
        return nodeHeight(n) / ui();
    }

    // ==================================================================
    // 画布：节点布局度量
    // ==================================================================

    private NodeDef defOf(String typeId) {
        return GeoNodeRegistry.defOf(typeId == null ? null : typeId);
    }

    /** 输入端口中可见的 inline 控件（未连接才显示）。 */
    private boolean hasVisibleInlineWidget(GeoNode n, NodeDef d) {
        for (PortDef p : d.inputs()) {
            if (p.inlineWidget() != null && !inputLinked(n.id, p.id())) {
                return true;
            }
        }
        return false;
    }

    private float maxInputLabelWidth(NodeDef d) {
        float w = 0f;
        for (PortDef p : d.inputs()) {
            w = Math.max(w, ImGui.calcTextSizeX(I18n.get(p.nameKey())));
        }
        return w;
    }

    private float maxOutputLabelWidth(NodeDef d) {
        float w = 0f;
        for (PortDef p : d.outputs()) {
            w = Math.max(w, ImGui.calcTextSizeX(I18n.get(p.nameKey())));
        }
        return w;
    }

    /** 当前可见的节点级控件（visibleProp 条件不满足时隐藏）。 */
    private List<WidgetSpec> visibleNodeWidgets(GeoNode n, NodeDef d) {
        if (d.widgets().isEmpty()) {
            return List.of();
        }
        List<WidgetSpec> out = new ArrayList<>(d.widgets().size());
        for (WidgetSpec ws : d.widgets()) {
            if (!widgetVisible(n, ws)) {
                continue;
            }
            out.add(ws);
        }
        return out;
    }

    private float maxNodeWidgetLabelWidth(GeoNode n, NodeDef d) {
        float w = 0f;
        for (WidgetSpec ws : visibleNodeWidgets(n, d)) {
            if (ws.labelKey() != null) {
                w = Math.max(w, ImGui.calcTextSizeX(I18n.get(ws.labelKey())));
            }
        }
        return w;
    }

    /** 节点屏幕宽度（画布上下文）/ 世界宽度（窗口上下文）。 */
    private float nodeWidth(GeoNode n) {
        NodeDef d = defOf(n.typeId);
        float k = ui();
        float leftCol = maxInputLabelWidth(d);
        if (hasVisibleInlineWidget(n, d)) {
            leftCol += 6f * k + maxInlineWidgetWidth(n, d);
        }
        float w = portLabelOff() + leftCol + colGap() + maxOutputLabelWidth(d) + portLabelOff();
        // 节点级控件行：标签 + 控件最小宽（RAMP 色带需要更宽，保证渐变条与色标可用）
        float labelW = maxNodeWidgetLabelWidth(n, d);
        float controlW = 96f * k;
        for (WidgetSpec ws : visibleNodeWidgets(n, d)) {
            if (ws.kind() == WidgetKind.RAMP) {
                controlW = Math.max(controlW, 220f * k);
            }
        }
        if (labelW > 0f || !visibleNodeWidgets(n, d).isEmpty()) {
            w = Math.max(w, portLabelOff() + labelW + 8f * k + controlW);
        }
        return Math.max(150f * k, w);
    }

    /** 节点屏幕高度。 */
    private float nodeHeight(GeoNode n) {
        NodeDef d = defOf(n.typeId);
        int rows = portRows(n, d);
        int widgetRows = nodeWidgetRows(n, d);
        int statsRows = hasGeometryOutput(d) ? 1 : 0;
        // 体素化节点额外一行紧凑状态（进行中/警告/已落地方块数），必须计入高度避免压到控件
        int voxelRows = isVoxelizeWorldNode(n) ? 1 : 0;
        return titleH() + titleGap() + (rows + widgetRows + statsRows + voxelRows) * rowH() + pad();
    }

    // ==================================================================
    // 画布：坐标与命中
    // ==================================================================

    private float[] worldToScreen(float wx, float wy) {
        float ws = worldScale();
        return new float[]{wx * ws + panX, wy * ws + panY};
    }

    private float[] screenToWorld(float sx, float sy) {
        float ws = Math.max(0.0001f, worldScale());
        return new float[]{(sx - panX) / ws, (sy - panY) / ws};
    }

    private float nodeScreenX(GeoNode n) {
        return n.x * worldScale() + panX;
    }

    private float nodeScreenY(GeoNode n) {
        return n.y * worldScale() + panY;
    }

    /** 输入端口屏幕位置（画布相对坐标）。 */
    private float[] inputPortPos(GeoNode n, int idx) {
        int row = inputRowIndex(n, defOf(n.typeId), idx);
        return new float[]{
                nodeScreenX(n),
                nodeScreenY(n) + titleH() + titleGap() + (row + 0.5f) * rowH()};
    }

    /** 输出端口屏幕位置（画布相对坐标）。 */
    private float[] outputPortPos(GeoNode n, int idx) {
        return new float[]{
                nodeScreenX(n) + nodeWidth(n),
                nodeScreenY(n) + titleH() + titleGap() + (idx + 0.5f) * rowH()};
    }

    private float portHitRadius() {
        return Math.max(9f * ui(), 6f);
    }

    private boolean portHit(float mx, float my, float px, float py) {
        float r = portHitRadius();
        float dx = mx - px;
        float dy = my - py;
        return dx * dx + dy * dy < r * r;
    }

    private GeoNode hitNode(float mx, float my) {
        for (int i = graph.nodes.size() - 1; i >= 0; i--) {
            GeoNode n = graph.nodes.get(i);
            float x = nodeScreenX(n);
            float y = nodeScreenY(n);
            if (mx >= x && mx <= x + nodeWidth(n) && my >= y && my <= y + nodeHeight(n)) {
                return n;
            }
        }
        return null;
    }

    /** 命中输出端口：返回 {nodeId, portIndex}。 */
    private int[] hitOutputPort(float mx, float my) {
        for (int i = graph.nodes.size() - 1; i >= 0; i--) {
            GeoNode n = graph.nodes.get(i);
            NodeDef d = defOf(n.typeId);
            for (int p = 0; p < d.outputs().size(); p++) {
                float[] pos = outputPortPos(n, p);
                if (portHit(mx, my, pos[0], pos[1])) {
                    return new int[]{n.id, p};
                }
            }
        }
        return null;
    }

    /** 命中输入端口：返回 {nodeId, portIndex}。 */
    private int[] hitInputPort(float mx, float my) {
        for (int i = graph.nodes.size() - 1; i >= 0; i--) {
            GeoNode n = graph.nodes.get(i);
            NodeDef d = defOf(n.typeId);
            for (int p = 0; p < d.inputs().size(); p++) {
                float[] pos = inputPortPos(n, p);
                if (portHit(mx, my, pos[0], pos[1])) {
                    return new int[]{n.id, p};
                }
            }
        }
        return null;
    }

    /** 命中连线（贝塞尔采样 16 段，阈值 7px）。 */
    private GeoLink hitLink(float mx, float my) {
        float best = 7f * 7f;
        GeoLink bestLink = null;
        for (GeoLink l : graph.links) {
            GeoNode fn = graph.node(l.fromNode);
            GeoNode tn = graph.node(l.toNode);
            if (fn == null || tn == null) {
                continue;
            }
            NodeDef fd = defOf(fn.typeId);
            NodeDef td = defOf(tn.typeId);
            int fi = fd.outputIndex(l.fromPortId);
            int ti = td.inputIndex(l.toPortId);
            if (fi < 0 || ti < 0) {
                continue;
            }
            float[] a = outputPortPos(fn, fi);
            float[] b = inputPortPos(tn, ti);
            float dx = Math.max(48f * ui(), Math.abs(b[0] - a[0]) * 0.5f);
            float c0x = a[0] + dx, c0y = a[1];
            float c1x = b[0] - dx, c1y = b[1];
            int segs = 16;
            float px = a[0], py = a[1];
            for (int i = 1; i <= segs; i++) {
                float t = i / (float) segs;
                float it = 1f - t;
                float x = it * it * it * a[0] + 3f * it * it * t * c0x
                        + 3f * it * t * t * c1x + t * t * t * b[0];
                float y = it * it * it * a[1] + 3f * it * it * t * c0y
                        + 3f * it * t * t * c1y + t * t * t * b[1];
                float d = distToSegmentSq(mx, my, px, py, x, y);
                if (d < best) {
                    best = d;
                    bestLink = l;
                }
                px = x;
                py = y;
            }
        }
        return bestLink;
    }

    private boolean widgetAt(float mx, float my) {
        for (float[] r : widgetRects) {
            if (mx >= r[0] && mx <= r[2] && my >= r[1] && my <= r[3]) {
                return true;
            }
        }
        return false;
    }

    // ==================================================================
    // 画布：渲染入口
    // ==================================================================

    private void renderCanvas() {
        canvasW = Math.max(1f, ImGui.getContentRegionAvailX());
        canvasH = Math.max(1f, ImGui.getContentRegionAvailY());
        float ox = ImGui.getCursorScreenPosX();
        float oy = ImGui.getCursorScreenPosY();

        ImDrawList dl = ImGui.getWindowDrawList();
        dl.addRectFilled(ox, oy, ox + canvasW, oy + canvasH, TheoremTheme.argb(TheoremTheme.BG_DEEP));

        // 画布内一切 ImGui 布局度量/控件/手绘几何统一乘 zoom：临时改字体大小是最省事且一致的做法
        ImGui.pushFont(ImGui.getFont(), Math.max(1f, fontBaseSize * zoom));
        try {
            float mx = ImGui.getMousePosX() - ox;
            float my = ImGui.getMousePosY() - oy;
            // 鼠标是否在画布子窗口上（弹窗打开时 ImGui 会判定为 popup，这里自然为 false）
            boolean hover = ImGui.isWindowHovered();

            // 滚轮缩放：锚点 = 鼠标位置（修掉旧编辑器"锚点画布中心"的缺陷）
            if (hover) {
                float wheel = ImGui.getIO().getMouseWheel();
                if (wheel != 0f) {
                    zoomAt(mx, my, wheel);
                }
            }

            dl.pushClipRect(ox, oy, ox + canvasW, oy + canvasH, true);
            try {
                drawGrid(dl, ox, oy);
                drawLinks(dl, ox, oy);
                drawNodes(dl, ox, oy);
                drawDraggingLink(dl, ox, oy, mx, my);
            } finally {
                dl.popClipRect();
            }

            // 画布透明拦截器：注册在所有节点控件之后 —— ImGui 的 hover 判定是"先提交者优先"，
            // 因此控件仍能正常拿到 hover/点击，空白区域的点击落到这里，不泄漏给宿主窗口拖动。
            ImGui.setCursorScreenPos(ox, oy);
            ImGui.invisibleButton("##gnCanvasBG", canvasW, canvasH);

            drawBoxSelection(dl, ox, oy);
            processInput(hover, mx, my);
        } finally {
            ImGui.popFont();
        }
        // 右键"添加节点"菜单：在缩放字体栈外渲染（菜单不随画布缩放），仍处于画布 child 的 ID 栈内
        renderAddPopup();
    }

    // ==================================================================
    // 画布：绘制辅助
    // ==================================================================

    /** 0xAARRGGBB → ImDrawList 的 IM_COL32（0xAABBGGRR）。 */
    private static int imArgb(int argb) {
        int alpha = (argb >>> 24) & 0xFF;
        return TheoremTheme.argb(argb & 0xFFFFFF, alpha / 255f);
    }

    private void drawGrid(ImDrawList dl, float ox, float oy) {
        if (zoom <= 0f) {
            return;
        }
        // LOD：随缩小把世界步长按整数倍翻倍，屏幕线距保持在 ~20px，避免线数爆炸
        float ws = worldScale();
        float step = 20f;
        int lod = 1;
        while (step * lod * ws < 12f && lod < 64) {
            lod *= 2;
        }
        step *= lod;
        float[] tl = screenToWorld(0f, 0f);
        float[] br = screenToWorld(canvasW, canvasH);
        int gx0 = (int) Math.floor(tl[0] / step) - 1;
        int gx1 = (int) Math.ceil(br[0] / step) + 1;
        int gy0 = (int) Math.floor(tl[1] / step) - 1;
        int gy1 = (int) Math.ceil(br[1] / step) + 1;
        int col = TheoremTheme.argb(TheoremTheme.LINE, 0.55f);
        for (int gx = gx0; gx <= gx1; gx++) {
            float sx = ox + gx * step * ws + panX;
            dl.addLine(sx, oy, sx, oy + canvasH, col, 1f);
        }
        for (int gy = gy0; gy <= gy1; gy++) {
            float sy = oy + gy * step * ws + panY;
            dl.addLine(ox, sy, ox + canvasW, sy, col, 1f);
        }
    }

    private void drawLinks(ImDrawList dl, float ox, float oy) {
        // 两遍：选中连线最后画（置顶加粗）
        for (GeoLink l : graph.links) {
            if (l.id != selectedLinkId) {
                drawLink(dl, ox, oy, l, false);
            }
        }
        if (selectedLinkId >= 0) {
            for (GeoLink l : graph.links) {
                if (l.id == selectedLinkId) {
                    drawLink(dl, ox, oy, l, true);
                    break;
                }
            }
        }
    }

    private void drawLink(ImDrawList dl, float ox, float oy, GeoLink l, boolean selected) {
        GeoNode fn = graph.node(l.fromNode);
        GeoNode tn = graph.node(l.toNode);
        if (fn == null || tn == null) {
            return;
        }
        NodeDef fd = defOf(fn.typeId);
        NodeDef td = defOf(tn.typeId);
        int fi = fd.outputIndex(l.fromPortId);
        int ti = td.inputIndex(l.toPortId);
        if (fi < 0 || ti < 0) {
            return;
        }
        float[] a = outputPortPos(fn, fi);
        float[] b = inputPortPos(tn, ti);
        SocketType t = fd.outputs().get(fi).type();
        int col = selected
                ? TheoremTheme.argb(TheoremTheme.ACCENT)
                : TheoremTheme.argb(t.colorArgb() & 0xFFFFFF, 0.9f);
        if (!selected && hoverLinkId == l.id) {
            col = TheoremTheme.argb(TheoremTheme.TEXT_HI);
        }
        float width = (selected ? 3f : 2f) * ui();
        drawBezier(dl, ox + a[0], oy + a[1], ox + b[0], oy + b[1], col, width);
    }

    private void drawDraggingLink(ImDrawList dl, float ox, float oy, float mx, float my) {
        if (drag != Drag.LINK || linkFromNode < 0) {
            return;
        }
        GeoNode fn = graph.node(linkFromNode);
        if (fn == null) {
            return;
        }
        NodeDef fd = defOf(fn.typeId);
        if (linkFromPortIndex < 0 || linkFromPortIndex >= fd.outputs().size()) {
            return;
        }
        float[] a = outputPortPos(fn, linkFromPortIndex);
        SocketType t = fd.outputs().get(linkFromPortIndex).type();
        drawBezier(dl, ox + a[0], oy + a[1], ox + mx, oy + my,
                TheoremTheme.argb(t.colorArgb() & 0xFFFFFF, 0.9f), 2f * ui());
        // 端口圆点提示
        dl.addCircleFilled(ox + a[0], oy + a[1], 5f * ui(),
                TheoremTheme.argb(t.colorArgb() & 0xFFFFFF, 0.9f));
    }

    /** 水平三次贝塞尔（端点水平切线偏移，保证从右侧出、左侧入的视觉语义）。 */
    private void drawBezier(ImDrawList dl, float x0, float y0, float x1, float y1, int col, float width) {
        float dx = Math.max(48f * ui(), Math.abs(x1 - x0) * 0.5f);
        dl.addBezierCubic(x0, y0, x0 + dx, y0, x1 - dx, y1, x1, y1, col, width);
    }

    private void drawBoxSelection(ImDrawList dl, float ox, float oy) {
        if (!boxSelecting) {
            return;
        }
        float x0 = ox + Math.min(boxStartX, boxEndX);
        float y0 = oy + Math.min(boxStartY, boxEndY);
        float x1 = ox + Math.max(boxStartX, boxEndX);
        float y1 = oy + Math.max(boxStartY, boxEndY);
        dl.addRectFilled(x0, y0, x1, y1, TheoremTheme.argb(TheoremTheme.SELECT_BG, 0.25f));
        dl.addRect(x0, y0, x1, y1, TheoremTheme.argb(TheoremTheme.SELECT_BLUE_HI), 0f, 0, 1.2f * ui());
    }

    private void drawNodes(ImDrawList dl, float ox, float oy) {
        widgetRects.clear();
        // 清理已删除节点的 RampEditor 状态（撤销/删除/加载后节点 id 可能消失）
        pruneRampStates();
        // 两遍绘制：未选中节点在前、活动节点最后（选中节点置顶，高亮不被遮挡）
        for (GeoNode n : graph.nodes) {
            if (n.id != selectedNodeId) {
                drawNodeAndWidgets(dl, ox, oy, n);
            }
        }
        for (GeoNode n : graph.nodes) {
            if (n.id == selectedNodeId) {
                drawNodeAndWidgets(dl, ox, oy, n);
            }
        }
        // 本帧结束仍没有提交 → 说明只是一次"点了但没改"的交互，丢弃过期快照
        if (pendingRampSnapshot != null && !ImGui.isMouseDown(0) && !ImGui.isAnyItemActive()) {
            clearPendingRampEdit();
        }
    }

    private void drawNodeAndWidgets(ImDrawList dl, float ox, float oy, GeoNode n) {
        if (!nodeVisible(n)) {
            return;
        }
        drawNode(dl, ox, oy, n);
        try {
            renderWidgetsFor(n, ox, oy);
        } catch (Throwable t) {
            logThrottled(widgetErrors, "widget node=" + n.id, t);
        }
    }

    private boolean nodeVisible(GeoNode n) {
        float x = nodeScreenX(n);
        float y = nodeScreenY(n);
        float w = nodeWidth(n);
        float h = nodeHeight(n);
        return x + w >= -16f && x <= canvasW + 16f && y + h >= -16f && y <= canvasH + 16f;
    }

    private void drawNode(ImDrawList dl, float ox, float oy, GeoNode n) {
        NodeDef d = defOf(n.typeId);
        float k = ui();
        float x = ox + nodeScreenX(n);
        float y = oy + nodeScreenY(n);
        float w = nodeWidth(n);
        float h = nodeHeight(n);
        float th = titleH();
        boolean active = n.id == selectedNodeId;
        boolean multi = selectedNodes.contains(n.id);
        float rounding = 7f * k;

        // 主体
        dl.addRectFilled(x, y, x + w, y + h, TheoremTheme.argb(TheoremTheme.BG_PANEL),
                rounding, ImDrawFlags.RoundCornersAll);
        // 标题条（类别色）
        dl.addRectFilled(x, y, x + w, y + th, imArgb(d.colorArgb()),
                rounding, ImDrawFlags.RoundCornersTop);
        // 标题文字
        String title = I18n.get(d.titleKey());
        dl.addText(x + 9f * k, y + (th - ImGui.getTextLineHeight()) * 0.5f,
                TheoremTheme.argb(TheoremTheme.TEXT_HI), title);
        // 边框（活动=强调橙；多选=选择蓝；普通=分隔线）
        int border = active ? TheoremTheme.argb(TheoremTheme.ACCENT)
                : (multi ? TheoremTheme.argb(TheoremTheme.SELECT_BLUE_HI) : TheoremTheme.argb(TheoremTheme.LINE));
        dl.addRect(x, y, x + w, y + h, border, rounding,
                ImDrawFlags.RoundCornersAll, (active || multi) ? 2f * k : 1f * k);

        // 端口圆点 + 标签（输入行号含 inline RAMP 的额外行偏移）
        float rowTop = y + th + titleGap();
        float lh = ImGui.getTextLineHeight();
        int rows = portRows(n, d);
        for (int i = 0; i < d.inputs().size(); i++) {
            PortDef p = d.inputs().get(i);
            float cy = rowTop + (inputRowIndex(n, d, i) + 0.5f) * rowH();
            boolean hov = hoverNodeId == n.id && !hoverPortIsOutput && hoverPortIndex == i;
            drawPortDot(dl, x, cy, p.type(), hov);
            dl.addText(x + portLabelOff(), cy - lh * 0.5f,
                    TheoremTheme.argb(TheoremTheme.TEXT_DIM), I18n.get(p.nameKey()));
        }
        for (int i = 0; i < d.outputs().size(); i++) {
            PortDef p = d.outputs().get(i);
            float cy = rowTop + (i + 0.5f) * rowH();
            boolean hov = hoverNodeId == n.id && hoverPortIsOutput && hoverPortIndex == i;
            drawPortDot(dl, x + w, cy, p.type(), hov);
            String label = I18n.get(p.nameKey());
            float tw = ImGui.calcTextSizeX(label);
            dl.addText(x + w - portLabelOff() - tw, cy - lh * 0.5f,
                    TheoremTheme.argb(TheoremTheme.TEXT_DIM), label);
        }
        // 节点级控件标签（控件本身由 renderWidgetsFor 用真 ImGui item 提交）
        // 行偏移按每个控件占用的行数累加（RAMP 占 4 行 + 可选标签行）
        List<WidgetSpec> nodeWidgets = visibleNodeWidgets(n, d);
        int widgetRow = rows;
        for (WidgetSpec ws : nodeWidgets) {
            if (ws.labelKey() != null) {
                float cy = rowTop + (widgetRow + 0.5f) * rowH();
                dl.addText(x + portLabelOff(), cy - lh * 0.5f,
                        TheoremTheme.argb(TheoremTheme.TEXT), I18n.get(ws.labelKey()));
            }
            widgetRow += widgetRowCount(ws);
        }
        // 几何统计行（EvalResult.nodeOutputs 里对应输出的 V/E/F）
        String stats = geometryStatsText(n, d);
        if (stats != null) {
            float cy = rowTop + (widgetRow + 0.5f) * rowH();
            dl.addText(x + portLabelOff(), cy - lh * 0.5f,
                    TheoremTheme.argb(TheoremTheme.TEXT_FAINT), stats);
        }
        // 体素化节点：额外一行紧凑状态（进行中脉冲点+耗时 / 警告 / 已落地方块数），
        // 行位置与 nodeHeight 的 voxelRows 预留一致（几何统计行之后）。
        if (isVoxelizeWorldNode(n)) {
            int statusRow = widgetRow + (hasGeometryOutput(d) ? 1 : 0);
            float cy = rowTop + (statusRow + 0.5f) * rowH();
            drawVoxelNodeStatus(dl, x, cy, w, lh);
        }
    }

    /**
     * 体素化节点体上的紧凑状态行。
     * <p>优先级：进行中（脉冲圆点 + 耗时）&gt; messageKey 警告（WARN 色）&gt; 已落地方块数。
     * 文本按节点宽度截断，避免溢出节点右边框；只复用已登记 i18n 键，不自造文案。
     */
    private void drawVoxelNodeStatus(ImDrawList dl, float x, float centerY, float w, float lineH) {
        GeoVoxelCoordinator.Status st = voxelizer.status();
        if (st == null) {
            return;
        }
        float k = ui();
        String text;
        int color;
        boolean pulsing = false;
        if (st.inFlight()) {
            pulsing = true;
            text = I18n.get("geonodes.status_voxelizing", st.elapsedMs());
            color = TheoremTheme.argb(TheoremTheme.TEXT);
        } else if (st.messageKey() != null && !st.messageKey().isEmpty()) {
            text = voxelMessage(st);
            color = TheoremTheme.argb(TheoremTheme.WARN);
        } else if (st.blocks() > 0) {
            text = I18n.get("geonodes.status_world", st.blocks(), st.computeMs());
            color = TheoremTheme.argb(TheoremTheme.TEXT_FAINT);
        } else {
            return;
        }
        float maxW = Math.max(20f * k, w - portLabelOff() - pad());
        float dotW = pulsing ? 11f * k : 0f;
        text = ellipsizeText(text, maxW - dotW);
        float tx = x + portLabelOff();
        if (pulsing) {
            // 脉冲圆点：半径/透明度随时间变化（与状态栏进度条同相位，一眼看出"在跑"）
            float pulse = 0.5f + 0.5f * (float) Math.sin(ImGui.getTime() * 4.0);
            float r = (2.5f + 1.5f * pulse) * k;
            dl.addCircleFilled(tx + r, centerY, r, TheoremTheme.argb(TheoremTheme.ACCENT, 0.35f + 0.65f * pulse));
            tx += dotW;
        }
        dl.addText(tx, centerY - lineH * 0.5f, color, text);
    }

    /** 协调器 messageKey → 本地化文本（arg==0 走无参版本，避免把 "%d" 格式化成占位语义）。 */
    private String voxelMessage(GeoVoxelCoordinator.Status st) {
        String key = st.messageKey();
        if (key == null || key.isEmpty()) {
            return "";
        }
        return st.messageArg() == 0 ? I18n.get(key) : I18n.get(key, st.messageArg());
    }

    /** 按实际像素宽截断文本（超出加 "…"）；用于节点体内一行状态，避免溢出节点右边框。 */
    private String ellipsizeText(String text, float maxWidth) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        if (maxWidth <= 0f) {
            return "";
        }
        if (ImGui.calcTextSizeX(text) <= maxWidth) {
            return text;
        }
        String ellipsis = "…";
        float ellipsisW = ImGui.calcTextSizeX(ellipsis);
        if (ellipsisW > maxWidth) {
            return "";
        }
        int lo = 0;
        int hi = text.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (ImGui.calcTextSizeX(text.substring(0, mid)) + ellipsisW <= maxWidth) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return text.substring(0, lo) + ellipsis;
    }

    private void drawPortDot(ImDrawList dl, float px, float py, SocketType type, boolean hover) {
        float k = ui();
        float r = (hover ? 6f : 4.5f) * k;
        int col = imArgb(type.colorArgb());
        dl.addCircleFilled(px, py, r, col);
        dl.addCircle(px, py, r, TheoremTheme.argb(0x000000, 0.55f), 14, 1.1f * k);
        if (hover) {
            dl.addCircle(px, py, r + 3.5f * k, col, 20, 1.4f * k);
        }
    }

    // ==================================================================
    // 画布：统计行
    // ==================================================================

    private static boolean hasGeometryOutput(NodeDef d) {
        for (PortDef p : d.outputs()) {
            if (p.type() == SocketType.GEOMETRY) {
                return true;
            }
        }
        return false;
    }

    /** 节点统计文本；无求值数据/非网格输出返回 null（该行仍预留占位，避免布局抖动）。 */
    private String geometryStatsText(GeoNode n, NodeDef d) {
        EvalResult r = lastResult;
        if (r == null) {
            return null;
        }
        SocketValue[] outs = r.nodeOutputs().get(n.id);
        if (outs == null) {
            return null;
        }
        for (int i = 0; i < d.outputs().size() && i < outs.length; i++) {
            if (d.outputs().get(i).type() != SocketType.GEOMETRY) {
                continue;
            }
            SocketValue v = outs[i];
            if (v == null || v.type() != SocketType.GEOMETRY || v.isMulti() || v.isField()) {
                continue;
            }
            GeometrySet g = v.asGeometry();
            Mesh m = g.mesh();
            if (m == null) {
                // 实例/点云输出没有 Mesh：V/E/F 统计不适用（预览面板会画出它们），留空避免误导
                if (g.instances() != null || g.points() != null) {
                    return null;
                }
                // 节点有几何输出但当前为空（未接线/上游空）：显示 0/0/0，避免出现一行空白
                return I18n.get("geonodes.status_geom", 0, 0, 0);
            }
            return I18n.get("geonodes.status_geom", m.vertexCount(), m.edgeCount(), m.faceCount());
        }
        return null;
    }

    // ==================================================================
    // 画布：内嵌控件（端口 inline 控件 + 节点级控件）
    // ==================================================================

    private void renderWidgetsFor(GeoNode n, float ox, float oy) {
        NodeDef d = defOf(n.typeId);
        float k = ui();
        float x = ox + nodeScreenX(n);
        float y = oy + nodeScreenY(n);
        float w = nodeWidth(n);
        float frameH = ImGui.getFrameHeight();
        float maxInLabel = maxInputLabelWidth(d);
        float rowH = rowH();
        float rowTop0 = y + titleH() + titleGap();
        ImGui.pushID("gnNode" + n.id);
        try {
            // ① 端口 inline 控件：仅在端口未连接时显示（已连接 = 值来自上游）。
            //    RAMP 需要 4 行（渐变条 2 + 色标编辑 2），行号由 inputRowIndex 计入额外下移。
            for (int i = 0; i < d.inputs().size(); i++) {
                PortDef p = d.inputs().get(i);
                WidgetSpec ws = p.inlineWidget();
                if (ws == null || inputLinked(n.id, p.id())) {
                    continue;
                }
                int row = inputRowIndex(n, d, i);
                float sx = x + portLabelOff() + maxInLabel + 6f * k;
                float rowTop = rowTop0 + row * rowH;
                float cw = inlineWidgetWidth(p.type(), ws);
                float blockH = widgetRowCount(ws) * rowH;
                float sy = ws.kind() == WidgetKind.RAMP ? rowTop : rowTop + (rowH - frameH) * 0.5f;
                // 注意：命中仲裁用的是"画布相对坐标"（processInput 的 mx/my 都减了 ox/oy），
                // 而控件提交用屏幕坐标 —— 矩形必须减去画布原点后再收集，否则控件点击会被画布交互抢走。
                widgetRects.add(new float[]{sx - ox, rowTop - oy,
                        sx - ox + cw, rowTop - oy + blockH});
                if (ws.kind() == WidgetKind.RAMP) {
                    captureRampEditStart(n, ws, sx, sy, cw, blockH);
                }
                drawWidget(n, ws, sx, sy, cw, p.type());
            }
            // ② 节点级控件：端口区下方，按每个控件实际占用的行数累加（RAMP = 4 行）
            int rows = portRows(n, d);
            List<WidgetSpec> widgets = visibleNodeWidgets(n, d);
            float labelW = maxNodeWidgetLabelWidth(n, d);
            int widgetRow = rows;
            for (WidgetSpec ws : widgets) {
                int wsRows = widgetRowCount(ws);
                float rowTop = rowTop0 + widgetRow * rowH;
                float sx = x + portLabelOff() + labelW + 8f * k;
                float cw = Math.max(50f * k, w - (sx - x) - pad());
                float blockH = wsRows * rowH;
                float sy = ws.kind() == WidgetKind.RAMP ? rowTop : rowTop + (rowH - frameH) * 0.5f;
                widgetRects.add(new float[]{x - ox + 2f, rowTop - oy,
                        x - ox + w - 2f, rowTop - oy + blockH});
                if (ws.kind() == WidgetKind.RAMP) {
                    captureRampEditStart(n, ws, sx, sy, cw, blockH);
                }
                drawWidget(n, ws, sx, sy, cw, null);
                widgetRow += wsRows;
            }
        } finally {
            ImGui.popID();
        }
    }

    /**
     * 渲染单个控件（端口 inline / 节点级共用）。
     *
     * <p>取值/写值语义与 {@code ExecContext.widgetXxx} 一致：**直接读写 node.props[propKey]**，
     * 缺省回退 {@link WidgetSpec#defaultValue()}（注册表是默认值的唯一来源，杜绝两处默认值漂移）。
     *
     * @param portType 端口 inline 控件时的端口类型（用于识别 VECTOR 三分量控件）；节点级控件传 null
     */
    private void drawWidget(GeoNode n, WidgetSpec ws, float sx, float sy, float width, SocketType portType) {
        ImGui.setCursorScreenPos(sx, sy);
        ImGui.setNextItemWidth(width);
        String label = "##gnw_" + ws.propKey();
        String editKey = n.id + ":" + ws.propKey();
        // 契约补充（Lead 裁决）：WidgetKind 没有 VECTOR 种类，nodes 侧用 kind=FLOAT + default=float[3]
        // 表达 VECTOR 端口的 inline widget。这里**按端口类型优先**：VECTOR 端口一律走 3 分量 dragFloat3，
        // 值读写都落 node.props[port.id()]（float[3]；Gson 归一交由 GeoNode.vec3Prop 处理）。
        boolean isVector = portType == SocketType.VECTOR
                || (ws.kind() == WidgetKind.FLOAT
                && ws.defaultValue() instanceof float[] fa && fa.length >= 3);
        switch (ws.kind()) {
            case INT -> {
                int[] v = {readIntProp(n, ws)};
                int min = (int) ws.min();
                int max = (int) ws.max();
                String fmt = ws.format() != null ? ws.format() : "%d";
                boolean changed = ImGui.dragInt(label, v, 0.25f, min, max, fmt);
                captureParamEditStart(n, editKey);
                if (changed) {
                    n.props.put(ws.propKey(), v[0]);
                }
                finishParamEdit(n, editKey, changed);
            }
            case FLOAT, FLOAT_SLIDER -> {
                String fmt = ws.format() != null ? ws.format() : "%.3f";
                if (isVector) {
                    float[] v = readVec3Prop(n, ws);
                    boolean changed = ImGui.dragFloat3(label, v, 0.01f, ws.min(), ws.max(), fmt);
                    captureParamEditStart(n, editKey);
                    if (changed) {
                        n.props.put(ws.propKey(), v);
                    }
                    finishParamEdit(n, editKey, changed);
                } else {
                    float[] v = {readFloatProp(n, ws)};
                    boolean changed = ImGui.dragFloat(label, v, 0.01f, ws.min(), ws.max(), fmt);
                    captureParamEditStart(n, editKey);
                    if (changed) {
                        n.props.put(ws.propKey(), v[0]);
                    }
                    finishParamEdit(n, editKey, changed);
                }
            }
            case BOOL -> {
                boolean v = readBoolProp(n, ws);
                boolean changed = ImGui.checkbox(label, v);
                captureParamEditStart(n, editKey);
                if (changed) {
                    n.props.put(ws.propKey(), v);
                }
                finishParamEdit(n, editKey, changed);
            }
            case COMBO -> {
                String cur = readStringProp(n, ws);
                if (ImGui.beginCombo(label, comboLabel(ws, cur))) {
                    String[] values = ws.comboValues() == null ? new String[0] : ws.comboValues();
                    String[] labelKeys = ws.comboLabelKeys() == null
                            ? new String[0] : ws.comboLabelKeys();
                    for (int i = 0; i < values.length; i++) {
                        if (values[i] == null) {
                            continue;
                        }
                        String itemLabel = i < labelKeys.length ? I18n.get(labelKeys[i]) : values[i];
                        boolean selected = values[i].equals(cur);
                        if (ImGui.selectable(itemLabel + "##gnc" + i, selected)) {
                            captureParamEditStart(n, editKey);
                            n.props.put(ws.propKey(), values[i]);
                            finishParamEdit(n, editKey, true);
                            break;
                        }
                    }
                    ImGui.endCombo();
                }
            }
            case COLOR -> {
                float[] col = readColorProp(n, ws);
                boolean changed = ImGui.colorEdit4(label, col);
                captureParamEditStart(n, editKey);
                if (changed) {
                    n.props.put(ws.propKey(), new float[]{col[0], col[1], col[2], col[3]});
                }
                finishParamEdit(n, editKey, changed);
            }
            case TEXT -> {
                // 持久缓冲：编辑期不能每帧用 props 覆盖用户输入（ImGui 文本输入经典陷阱）
                String cur = readStringProp(n, ws);
                ImString buf = textBufs.get(editKey);
                if (buf == null) {
                    if (textBufs.size() >= 128) {
                        textBufs.clear();
                        lastTextEditFrame.clear();
                    }
                    buf = new ImString(128);
                    buf.set(cur);
                    textBufs.put(editKey, buf);
                } else {
                    Integer editedFrame = lastTextEditFrame.get(editKey);
                    if (editedFrame == null || editedFrame != ImGui.getFrameCount()) {
                        if (!cur.equals(buf.get())) {
                            buf.set(cur);
                        }
                    }
                }
                boolean changed = ImGui.inputText(label, buf);
                captureParamEditStart(n, editKey);
                if (changed) {
                    n.props.put(ws.propKey(), buf.get());
                    lastTextEditFrame.put(editKey, ImGui.getFrameCount());
                }
                finishParamEdit(n, editKey, changed);
            }
            case RAMP -> {
                // 色带控件（color_ramp 节点）：渐变条 + 色标三角 + 选中色标颜色编辑。
                // sy 对 RAMP 传的是"块顶部"（含可选标签行），不是单行居中位置。
                drawRampWidget(n, ws, sx, sy, width);
            }
            default -> logUnknownWidgetKind(ws.kind());
        }
    }

    // ==================================================================
    // 画布：色带（RAMP）控件
    // ==================================================================

    /**
     * RAMP 控件渲染：复用旧系统共享组件 {@link RampEditor}（纯绘制 + 交互状态机），
     * 数据结构复用 {@link ColorFunc.RampStop}（旧系统纯函数库；task-12 明确允许，不改旧包）。
     *
     * <p>数据流：{@code node.props[propKey]} = {@code List<ColorFunc.RampStop>}；
     * 拖动/加删色标/改色都直接改这个 List（RampEditor 就地 mutate），
     * 因此每次回调把同一个 List 写回 props 以兼容"外部替换过 props 引用"的情况。
     *
     * <p>撤销粒度：点击控件时（{@link #captureRampEditStart}）抓一次编辑前快照，
     * 第一次 onCommit 时入栈 —— 一次拖动只产生一条撤销记录。
     */
    private void drawRampWidget(GeoNode n, WidgetSpec ws, float sx, float sy, float width) {
        float scale = ui();
        float rowH = rowH();
        int labelRows = ws.labelKey() != null ? 1 : 0;
        // 顶部留 6px 给渐变条上方的色标三角（否则会压到标签行/端口行文字）
        float barY = sy + labelRows * rowH + 6f * scale;
        String propKey = ws.propKey();
        List<ColorFunc.RampStop> stops = rampStopsOf(n, propKey);
        RampEditor.State st = rampStates.computeIfAbsent(n.id, id -> new RampEditor.State());
        int interp = rampInterp(n);
        int mode = rampMode(n);
        // onChange：拖动中每帧 → 只标脏（求值有 100ms 节流），不入撤销栈
        Runnable onChange = () -> {
            n.props.put(propKey, stops);
            markDirty();
        };
        // onCommit：加色标/松开拖动/删除色标/改颜色 → 编辑前快照入撤销栈
        Runnable onCommit = () -> {
            n.props.put(propKey, stops);
            commitRampEdit(n, propKey);
            markDirty();
        };
        ImGui.pushID("gnRamp" + propKey);
        try {
            RampEditor.renderBarScaled(stops, st, sx, barY, width, rowH, interp, mode, scale,
                    onChange, onCommit);
            // 色标颜色编辑（colorEdit3 + alpha + 删除）紧接在渐变条下方（2 行）。
            // 宽度略微收窄：RampEditor 内部 alpha 行是 "slider 宽 = cw-50s + 删除按钮"，
            // 传满宽会让删除按钮溢出节点右边框（旧组件固定公式，不能改旧包，只能在调用侧收窄）。
            float editorW = Math.max(80f * scale, width - 40f * scale);
            RampEditor.renderColorEditorScaled(stops, st, sx, barY + rowH * 2f, editorW, rowH, scale,
                    I18n.get("graph_editor.ramp_delete"), onChange, onCommit);
        } catch (Throwable t) {
            // 色带组件异常只影响该控件本帧；ImGui 栈可能已失衡，故记录后不再继续本控件
            logThrottled(widgetErrors, "ramp node=" + n.id, t);
        } finally {
            ImGui.popID();
        }
    }

    /** 读取/修正 RAMP 的色标列表；非 List&lt;RampStop&gt; 时回退默认黑→白并写回 props。 */
    private List<ColorFunc.RampStop> rampStopsOf(GeoNode n, String propKey) {
        Object v = n.props.get(propKey);
        // 快速路径：GeoGraphIo 归一 / 节点默认值都是可变 ArrayList（RampEditor 需要 add/remove/sort）
        if (v instanceof ArrayList<?> list && !list.isEmpty() && allRampStops(list)) {
            @SuppressWarnings("unchecked")
            ArrayList<ColorFunc.RampStop> typed = (ArrayList<ColorFunc.RampStop>) list;
            return typed;
        }
        if (v instanceof List<?> list && !list.isEmpty() && allRampStops(list)) {
            // 其它 List 实现（不可变 List/自定义）→ 复制成 ArrayList 并写回，后续帧走快速路径
            ArrayList<ColorFunc.RampStop> stops = new ArrayList<>(list.size());
            for (Object o : list) {
                stops.add((ColorFunc.RampStop) o);
            }
            n.props.put(propKey, stops);
            return stops;
        }
        // 容错：Gson 未归一/旧数据/空列表 → 默认两色标（黑→白）并写回
        ArrayList<ColorFunc.RampStop> stops = newDefaultRampStops();
        n.props.put(propKey, stops);
        return stops;
    }

    /** 默认色带：pos0 黑(alpha 1) → pos1 白(alpha 1)。每次返回新列表（RampStop 可变，不共享）。 */
    private static ArrayList<ColorFunc.RampStop> newDefaultRampStops() {
        ArrayList<ColorFunc.RampStop> stops = new ArrayList<>(2);
        stops.add(new ColorFunc.RampStop(0.0, 0.0, 0.0, 0.0, 1.0));
        stops.add(new ColorFunc.RampStop(1.0, 1.0, 1.0, 1.0, 1.0));
        return stops;
    }

    private static boolean allRampStops(List<?> list) {
        for (Object o : list) {
            if (!(o instanceof ColorFunc.RampStop)) {
                return false;
            }
        }
        return true;
    }

    /** 色带插值方式：props.interpolation（兼容旧名 interp），大小写不敏感。 */
    private int rampInterp(GeoNode n) {
        String s = n.strProp("interpolation", n.strProp("interp", "LINEAR"))
                .trim().toUpperCase(Locale.ROOT);
        return switch (s) {
            case "EASE" -> ColorFunc.RAMP_INTERP_EASE;
            case "CONSTANT" -> ColorFunc.RAMP_INTERP_CONSTANT;
            case "BSPLINE" -> ColorFunc.RAMP_INTERP_BSPLINE;
            case "CARDINAL" -> ColorFunc.RAMP_INTERP_CARDINAL;
            default -> ColorFunc.RAMP_INTERP_LINEAR;
        };
    }

    /** 色带颜色空间：props.color_mode（兼容旧名 mode），大小写不敏感。 */
    private int rampMode(GeoNode n) {
        String s = n.strProp("color_mode", n.strProp("mode", "RGB"))
                .trim().toUpperCase(Locale.ROOT);
        return switch (s) {
            case "HSV" -> ColorFunc.RAMP_MODE_HSV;
            case "HSL" -> ColorFunc.RAMP_MODE_HSL;
            default -> ColorFunc.RAMP_MODE_RGB;
        };
    }

    /** 点击 RAMP 控件时抓"编辑前"快照（此时 RampEditor 还没 mutate props）。 */
    private void captureRampEditStart(GeoNode n, WidgetSpec ws, float sx, float sy, float w, float h) {
        if (pendingRampSnapshot != null || !ImGui.isMouseClicked(0)) {
            return;
        }
        float mx = ImGui.getMousePosX();
        float my = ImGui.getMousePosY();
        if (mx >= sx && mx <= sx + w && my >= sy && my <= sy + h) {
            pendingRampSnapshot = snapshotCopySafe();
            pendingRampNodeId = n.id;
            pendingRampPropKey = ws.propKey();
        }
    }

    /** RAMP 提交：把本次交互开始前抓的快照入撤销栈（每个手势只入一次）。 */
    private void commitRampEdit(GeoNode n, String propKey) {
        if (pendingRampSnapshot != null && pendingRampNodeId == n.id
                && propKey != null && propKey.equals(pendingRampPropKey)) {
            pushUndoSnapshot(pendingRampSnapshot);
        }
        clearPendingRampEdit();
    }

    private void clearPendingRampEdit() {
        pendingRampSnapshot = null;
        pendingRampNodeId = -1;
        pendingRampPropKey = null;
    }

    /** 清理已删除节点的 RampEditor 状态。 */
    private void pruneRampStates() {
        if (rampStates.isEmpty()) {
            return;
        }
        rampStates.keySet().removeIf(id -> graph.node(id) == null);
    }

    /** 未覆盖的 WidgetKind：只记录一次日志（不静默吞掉，便于新增控件时发现漏渲染）。 */
    private void logUnknownWidgetKind(WidgetKind kind) {
        if (loggedWidgetKinds.add(kind)) {
            System.err.println("[Theorem] GeoNodes UI: unknown WidgetKind ignored: " + kind);
        }
    }

    /** 控件激活瞬间抓一次"编辑前"快照（此时 props 还没被本次编辑写入）。 */
    private void captureParamEditStart(GeoNode n, String editKey) {
        if (ImGui.isItemActivated()) {
            pendingParamSnapshot = snapshotCopySafe();
            pendingParamKey = editKey;
        }
    }

    /** 控件本次产生变化时：若有编辑前快照则入撤销栈，然后标记求值脏。 */
    private void finishParamEdit(GeoNode n, String editKey, boolean changed) {
        if (changed) {
            if (pendingParamSnapshot != null && editKey.equals(pendingParamKey)) {
                pushUndoSnapshot(pendingParamSnapshot);
                pendingParamSnapshot = null;
                pendingParamKey = null;
            }
            markDirty();
        }
        if (ImGui.isItemDeactivated()) {
            pendingParamSnapshot = null;
            pendingParamKey = null;
        }
    }

    // ---- 属性读取（props 优先，回退注册表默认值） ----

    private int readIntProp(GeoNode n, WidgetSpec ws) {
        int def = ws.defaultValue() instanceof Number num ? num.intValue() : 0;
        return n.intProp(ws.propKey(), def);
    }

    private float readFloatProp(GeoNode n, WidgetSpec ws) {
        float def = 0f;
        if (ws.defaultValue() instanceof Number num) {
            def = num.floatValue();
        } else if (ws.defaultValue() instanceof float[] fa && fa.length > 0) {
            def = fa[0];
        }
        return n.floatProp(ws.propKey(), def);
    }

    private float[] readVec3Prop(GeoNode n, WidgetSpec ws) {
        float dx = 0f, dy = 0f, dz = 0f;
        if (ws.defaultValue() instanceof float[] fa && fa.length >= 3) {
            dx = fa[0];
            dy = fa[1];
            dz = fa[2];
        }
        return n.vec3Prop(ws.propKey(), dx, dy, dz);
    }

    private boolean readBoolProp(GeoNode n, WidgetSpec ws) {
        boolean def = ws.defaultValue() instanceof Boolean b && b;
        return n.boolProp(ws.propKey(), def);
    }

    private String readStringProp(GeoNode n, WidgetSpec ws) {
        String def = ws.defaultValue() == null ? "" : String.valueOf(ws.defaultValue());
        return n.strProp(ws.propKey(), def);
    }

    private float[] readColorProp(GeoNode n, WidgetSpec ws) {
        Object v = n.props.get(ws.propKey());
        if (v instanceof float[] fa && fa.length >= 4) {
            return new float[]{fa[0], fa[1], fa[2], fa[3]};
        }
        if (v instanceof float[] fa && fa.length == 3) {
            return new float[]{fa[0], fa[1], fa[2], 1f};
        }
        if (ws.defaultValue() instanceof float[] fa && fa.length >= 4) {
            return new float[]{fa[0], fa[1], fa[2], fa[3]};
        }
        return new float[]{1f, 1f, 1f, 1f};
    }

    /** COMBO 当前值的显示文本（持久化值是英文常量，显示走 comboLabelKeys 的 i18n）。 */
    private String comboLabel(WidgetSpec ws, String cur) {
        String[] values = ws.comboValues();
        String[] labelKeys = ws.comboLabelKeys();
        if (values == null || labelKeys == null) {
            return cur == null ? "" : cur;
        }
        for (int i = 0; i < values.length && i < labelKeys.length; i++) {
            if (values[i] != null && values[i].equals(cur)) {
                return I18n.get(labelKeys[i]);
            }
        }
        return cur == null ? "" : cur;
    }

    private boolean widgetVisible(GeoNode n, WidgetSpec ws) {
        if (ws.visibleProp() == null) {
            return true;
        }
        Object v = n.props.get(ws.visibleProp());
        return v != null && String.valueOf(v).equals(String.valueOf(ws.visibleValue()));
    }

    // ==================================================================
    // 画布：输入处理
    // ==================================================================

    private void processInput(boolean hover, float mx, float my) {
        // 弹出菜单打开时画布不接收任何交互（否则点菜单会同时拖动节点/开始框选）
        if (ImGui.isPopupOpen("##gnAddMenu")) {
            updateHover(mx, my);
            return;
        }
        updateHover(mx, my);

        // ---- 中键：平移 ----
        if (hover && drag == Drag.NONE && ImGui.isMouseClicked(2)) {
            drag = Drag.PAN;
            panButton = 2;
        }
        if (drag == Drag.PAN) {
            if (ImGui.isMouseDown(panButton)) {
                if (!ImGui.isMouseClicked(panButton)) {
                    panX += ImGui.getIO().getMouseDeltaX();
                    panY += ImGui.getIO().getMouseDeltaY();
                }
            } else {
                drag = Drag.NONE;
            }
        }

        // ---- 右键：拖动=平移；未拖动=选择/添加菜单 ----
        if (hover && drag == Drag.NONE && ImGui.isMouseClicked(1)) {
            drag = Drag.RMB;
            rmbDownX = mx;
            rmbDownY = my;
            rmbMoved = false;
        }
        if (drag == Drag.RMB) {
            if (ImGui.isMouseDown(1)) {
                float dx = mx - rmbDownX;
                float dy = my - rmbDownY;
                if (!rmbMoved && (Math.abs(dx) > 3f || Math.abs(dy) > 3f)) {
                    rmbMoved = true;
                }
                if (rmbMoved) {
                    panX += ImGui.getIO().getMouseDeltaX();
                    panY += ImGui.getIO().getMouseDeltaY();
                }
            }
            if (ImGui.isMouseReleased(1)) {
                if (!rmbMoved) {
                    handleRightClick(mx, my);
                }
                drag = Drag.NONE;
            }
        }

        // ---- 双击空白：适应视图 ----
        if (hover && drag == Drag.NONE && ImGui.isMouseDoubleClicked(0)
                && !widgetAt(mx, my) && hitNode(mx, my) == null && hitLink(mx, my) == null) {
            frameAll();
            return;
        }

        // ---- 左键按下：端口拉线 / 选节点 / 选连线 / 框选 ----
        if (hover && drag == Drag.NONE && ImGui.isMouseClicked(0) && !widgetAt(mx, my)) {
            int[] out = hitOutputPort(mx, my);
            if (out != null) {
                drag = Drag.LINK;
                linkFromNode = out[0];
                linkFromPortIndex = out[1];
            } else if (hitInputPort(mx, my) != null) {
                // 从输入端口反向拉线：MVP 不做（架构 §6.1 只要求输出→输入方向）
            } else {
                GeoNode hn = hitNode(mx, my);
                if (hn != null) {
                    boolean ctrl = ImGui.getIO().getKeyCtrl();
                    if (ctrl) {
                        if (!selectedNodes.remove(hn.id)) {
                            selectedNodes.add(hn.id);
                            selectedNodeId = hn.id;
                        } else if (selectedNodeId == hn.id) {
                            selectedNodeId = selectedNodes.isEmpty()
                                    ? -1 : selectedNodes.iterator().next();
                        }
                    } else {
                        if (!selectedNodes.contains(hn.id)) {
                            selectedNodes.clear();
                        }
                        selectedNodes.add(hn.id);
                        selectedNodeId = hn.id;
                    }
                    selectedLinkId = -1;
                    startNodeDrag(mx, my);
                } else {
                    GeoLink hl = hitLink(mx, my);
                    if (hl != null) {
                        selectedLinkId = hl.id;
                        selectedNodeId = -1;
                        selectedNodes.clear();
                    } else {
                        selectedNodeId = -1;
                        selectedLinkId = -1;
                        if (!ImGui.getIO().getKeyCtrl()) {
                            selectedNodes.clear();
                        }
                        drag = Drag.BOX;
                        boxSelecting = true;
                        boxStartX = boxEndX = mx;
                        boxStartY = boxEndY = my;
                    }
                }
            }
        }

        // ---- 框选 ----
        if (drag == Drag.BOX) {
            if (ImGui.isMouseDown(0)) {
                boxEndX = mx;
                boxEndY = my;
            }
            if (ImGui.isMouseReleased(0)) {
                boxSelecting = false;
                applyBoxSelection();
                drag = Drag.NONE;
            }
        }

        // ---- 节点拖动（多选一起动；第一次实际移动时才压撤销快照） ----
        if (drag == Drag.NODE && ImGui.isMouseDown(0)) {
            float[] cur = screenToWorld(mx, my);
            float dx = cur[0] - dragStartWorldX;
            float dy = cur[1] - dragStartWorldY;
            boolean moved = dx != 0f || dy != 0f;
            if (moved && pendingNodeDragSnapshot != null) {
                pushUndoSnapshot(pendingNodeDragSnapshot);
                pendingNodeDragSnapshot = null;
            }
            if (moved) {
                for (int id : selectedNodes) {
                    GeoNode n = graph.node(id);
                    float[] origin = dragOrigins.get(id);
                    if (n != null && origin != null) {
                        n.x = origin[0] + dx;
                        n.y = origin[1] + dy;
                    }
                }
            }
        }
        if (drag == Drag.NODE && ImGui.isMouseReleased(0)) {
            drag = Drag.NONE;
            dragOrigins.clear();
            pendingNodeDragSnapshot = null;
        }

        // ---- 拉线释放：命中输入端口则建连接 ----
        if (drag == Drag.LINK && ImGui.isMouseReleased(0)) {
            finishLinkDrag(mx, my);
            drag = Drag.NONE;
            linkFromNode = -1;
            linkFromPortIndex = -1;
        }
    }

    private void startNodeDrag(float mx, float my) {
        drag = Drag.NODE;
        dragOrigins.clear();
        float[] start = screenToWorld(mx, my);
        dragStartWorldX = start[0];
        dragStartWorldY = start[1];
        for (int id : selectedNodes) {
            GeoNode n = graph.node(id);
            if (n != null) {
                dragOrigins.put(id, new float[]{n.x, n.y});
            }
        }
        pendingNodeDragSnapshot = snapshotCopySafe();
    }

    private void handleRightClick(float mx, float my) {
        GeoNode hn = hitNode(mx, my);
        if (hn != null) {
            if (!selectedNodes.contains(hn.id)) {
                selectedNodes.clear();
                selectedNodes.add(hn.id);
            }
            selectedNodeId = hn.id;
            selectedLinkId = -1;
            return;
        }
        GeoLink hl = hitLink(mx, my);
        if (hl != null) {
            selectedLinkId = hl.id;
            selectedNodeId = -1;
            selectedNodes.clear();
            return;
        }
        // 空白处：记录世界坐标并打开"添加节点"菜单（输入搜索框自动聚焦）
        float[] wp = screenToWorld(mx, my);
        addMenuWorldX = wp[0];
        addMenuWorldY = wp[1];
        addSearchBuf.set("");
        ImGui.openPopup("##gnAddMenu");
    }

    private void applyBoxSelection() {
        float x0 = Math.min(boxStartX, boxEndX);
        float x1 = Math.max(boxStartX, boxEndX);
        float y0 = Math.min(boxStartY, boxEndY);
        float y1 = Math.max(boxStartY, boxEndY);
        if (!ImGui.getIO().getKeyCtrl()) {
            selectedNodes.clear();
            selectedNodeId = -1;
        }
        for (GeoNode n : graph.nodes) {
            float x = nodeScreenX(n);
            float y = nodeScreenY(n);
            if (x < x1 && x + nodeWidth(n) > x0 && y < y1 && y + nodeHeight(n) > y0) {
                selectedNodes.add(n.id);
            }
        }
        if (selectedNodes.size() == 1) {
            selectedNodeId = selectedNodes.iterator().next();
        }
        selectedLinkId = -1;
    }

    /** 每帧更新端口/连线悬停（绘制用；差一帧无感）。 */
    private void updateHover(float mx, float my) {
        hoverNodeId = -1;
        hoverPortIndex = -1;
        hoverPortIsOutput = false;
        hoverLinkId = -1;
        for (int i = graph.nodes.size() - 1; i >= 0; i--) {
            GeoNode n = graph.nodes.get(i);
            NodeDef d = defOf(n.typeId);
            for (int p = 0; p < d.outputs().size(); p++) {
                float[] pos = outputPortPos(n, p);
                if (portHit(mx, my, pos[0], pos[1])) {
                    hoverNodeId = n.id;
                    hoverPortIndex = p;
                    hoverPortIsOutput = true;
                    return;
                }
            }
            for (int p = 0; p < d.inputs().size(); p++) {
                float[] pos = inputPortPos(n, p);
                if (portHit(mx, my, pos[0], pos[1])) {
                    hoverNodeId = n.id;
                    hoverPortIndex = p;
                    hoverPortIsOutput = false;
                    return;
                }
            }
        }
        GeoLink hl = hitLink(mx, my);
        if (hl != null) {
            hoverLinkId = hl.id;
        }
    }

    /** 拉线释放：类型校验（LinkRules）+ 单输入自动替换 + 多输入追加。 */
    private void finishLinkDrag(float mx, float my) {
        if (linkFromNode < 0) {
            return;
        }
        int[] in = hitInputPort(mx, my);
        if (in == null) {
            return;
        }
        GeoNode fn = graph.node(linkFromNode);
        GeoNode tn = graph.node(in[0]);
        if (fn == null || tn == null || fn.id == tn.id) {
            return;
        }
        NodeDef fd = defOf(fn.typeId);
        NodeDef td = defOf(tn.typeId);
        if (linkFromPortIndex < 0 || linkFromPortIndex >= fd.outputs().size()) {
            return;
        }
        PortDef fromPort = fd.outputs().get(linkFromPortIndex);
        if (in[1] < 0 || in[1] >= td.inputs().size()) {
            return;
        }
        PortDef toPort = td.inputs().get(in[1]);
        // 类型兼容由 core/LinkRules 统一判定（编辑器与求值器共用同一份规则，杜绝"UI 能连、求值报错"）
        if (!LinkRules.canConnect(fromPort.type(), toPort.type())) {
            return;
        }
        // 已存在的同一连接不重复添加
        for (GeoLink l : graph.links) {
            if (l.fromNode == fn.id && fromPort.id().equals(l.fromPortId)
                    && l.toNode == tn.id && toPort.id().equals(l.toPortId)) {
                return;
            }
        }
        pushUndo();
        // 非多输入端口：Blender 语义 = 新连接替换旧连接
        if (!toPort.multiInput()) {
            graph.links.removeIf(l -> l.toNode == tn.id && toPort.id().equals(l.toPortId));
        }
        graph.links.add(new GeoLink(graph.nextLinkId(), fn.id, fromPort.id(), tn.id, toPort.id()));
        markDirty();
    }

    // ==================================================================
    // 图操作：新建 / 保存 / 加载
    // ==================================================================

    private void newGraph() {
        pushUndo();
        graph = new GeoGraph();
        graphNameBuf.set(graph.name == null ? "" : graph.name);
        clearSelection();
        resetInteraction();
        markDirty();
    }

    private void saveGraph() {
        String name = graphNameBuf.get();
        if (name == null || name.isBlank()) {
            name = graph.name;
        }
        try {
            if (GeoGraphIo.save(graph, name)) {
                // save 内部会把 graph.name 归一成清洗后的文件名，这里回读保证"显示名 = 落盘名"
                graphNameBuf.set(graph.name == null ? "" : graph.name);
                graphListDirty = true;
            }
        } catch (Throwable t) {
            logThrottled(evalErrors, "save", t);
        }
    }

    private void loadGraph(String name) {
        try {
            GeoGraph loaded = GeoGraphIo.load(name);
            if (loaded == null) {
                return;
            }
            pushUndo();
            graph = loaded;
            String graphName = graph.name;
            graphNameBuf.set(graphName == null || graphName.isBlank() ? name : graphName);
            clearSelection();
            resetInteraction();
            graphListDirty = true;
            markDirty();
        } catch (Throwable t) {
            logThrottled(evalErrors, "load", t);
        }
    }

    private void ensureGraphList() {
        long now = System.nanoTime();
        if (!graphListDirty && now - graphListNanos < 2_000_000_000L) {
            return;
        }
        graphListDirty = false;
        graphListNanos = now;
        try {
            List<String> names = GeoGraphIo.listGraphs();
            graphFiles = names == null ? List.of() : new ArrayList<>(names);
        } catch (Throwable t) {
            graphFiles = List.of();
            logThrottled(evalErrors, "list", t);
        }
    }

    // ==================================================================
    // 图操作：添加节点 / 删除 / 自动布局 / 适应视图
    // ==================================================================

    /** 右键菜单点击节点：在记录的世界坐标处创建节点。 */
    private void addNodeAt(String typeId) {
        NodeDef d = defOf(typeId);
        if (d == null || d == GeoNodeRegistry.UNKNOWN) {
            return;
        }
        pushUndo();
        GeoNode n = new GeoNode(graph.nextNodeId(), typeId);
        // 以鼠标位置为节点中心（标题条中点），与旧编辑器一致的"落点手感"
        n.x = addMenuWorldX - nodeWidthWorld(n) * 0.5f;
        n.y = addMenuWorldY - (titleH() / ui() + titleGap() / ui()) * 0.5f;
        initNodeProps(n, d);
        graph.nodes.add(n);
        selectedNodes.clear();
        selectedNodes.add(n.id);
        selectedNodeId = n.id;
        selectedLinkId = -1;
        markDirty();
    }

    /** 新节点属性初始化：从注册表默认值写入 props（缺省值唯一来源）。 */
    private void initNodeProps(GeoNode n, NodeDef d) {
        for (PortDef p : d.inputs()) {
            Object v = normalizePortDefault(p);
            if (v == null && p.inlineWidget() != null) {
                // 端口默认值缺失但 inline 控件有默认值：仍按端口类型归一化后写入，保证 UI 与求值一致
                v = normalizeWidgetDefaultByType(p.inlineWidget(), p.type());
            }
            if (v != null) {
                n.props.put(p.id(), v);
            }
        }
        for (WidgetSpec ws : d.widgets()) {
            if (ws.kind() == WidgetKind.RAMP) {
                // RAMP 默认值是 List<ColorFunc.RampStop>（core 不能依赖旧系统类型，故 WidgetSpec 默认值为 null），
                // 由 UI 在创建节点时写入；求值侧 NodesSupport.readRampStops 亦有同样的容错兜底。
                n.props.computeIfAbsent(ws.propKey(), k -> newDefaultRampStops());
                continue;
            }
            Object v = normalizeWidgetDefault(ws);
            if (v != null) {
                n.props.put(ws.propKey(), v);
            }
        }
    }

    /** 端口 inline 控件默认值按 socket 类型归一化（VECTOR 的 kind=FLOAT+float[3] 也归一到 float[3]）。 */
    private static Object normalizeWidgetDefaultByType(WidgetSpec ws, SocketType type) {
        Object v = ws.defaultValue();
        if (v == null) {
            return null;
        }
        return switch (type) {
            case INT -> v instanceof Number num ? Integer.valueOf(num.intValue()) : null;
            case FLOAT -> v instanceof Number num ? Float.valueOf(num.floatValue()) : null;
            case BOOL -> v instanceof Boolean b ? b : null;
            case VECTOR, COLOR -> v instanceof float[] fa ? fa.clone() : null;
            case STRING, MENU -> String.valueOf(v);
            case GEOMETRY -> null;
        };
    }

    private static Object normalizePortDefault(PortDef p) {
        Object v = p.defaultValue();
        if (v == null) {
            return null;
        }
        return switch (p.type()) {
            case INT -> v instanceof Number num ? Integer.valueOf(num.intValue()) : null;
            case FLOAT -> v instanceof Number num ? Float.valueOf(num.floatValue()) : null;
            case BOOL -> v instanceof Boolean b ? b : null;
            case VECTOR, COLOR -> v instanceof float[] fa ? fa.clone() : null;
            case STRING, MENU -> String.valueOf(v);
            case GEOMETRY -> null;
        };
    }

    private static Object normalizeWidgetDefault(WidgetSpec ws) {
        Object v = ws.defaultValue();
        if (v == null) {
            return null;
        }
        return switch (ws.kind()) {
            case INT -> v instanceof Number num ? Integer.valueOf(num.intValue()) : null;
            case FLOAT, FLOAT_SLIDER -> v instanceof Number num ? Float.valueOf(num.floatValue())
                    : (v instanceof float[] fa ? fa.clone() : null);
            case BOOL -> v instanceof Boolean b ? b : null;
            case COMBO, TEXT -> String.valueOf(v);
            case COLOR -> v instanceof float[] fa ? fa.clone() : null;
            // RAMP 默认值是 List<ColorFunc.RampStop>，由 UI 侧首次渲染时懒创建并写回
            // （core/NodeDef 不能依赖旧系统的 RampStop，所以这里不重复造默认值）
            case RAMP -> null;
        };
    }

    private void deleteSelection() {
        if (!selectedNodes.isEmpty()) {
            pushUndo();
            graph.nodes.removeIf(n -> selectedNodes.contains(n.id));
            graph.links.removeIf(l -> selectedNodes.contains(l.fromNode)
                    || selectedNodes.contains(l.toNode));
            selectedNodes.clear();
            selectedNodeId = -1;
            selectedLinkId = -1;
            pruneRampStates();   // 节点删除后清掉它的色带编辑状态
            markDirty();
            return;
        }
        if (selectedLinkId >= 0) {
            int id = selectedLinkId;
            pushUndo();
            graph.links.removeIf(l -> l.id == id);
            selectedLinkId = -1;
            markDirty();
        }
    }

    private void clearSelection() {
        selectedNodes.clear();
        selectedNodeId = -1;
        selectedLinkId = -1;
    }

    /**
     * 自动布局：按连线做 Kahn 拓扑分层（独立实现，不复用/不 import 旧 NodeLayout）。
     * 有环时未分层节点统一落到最后一层之后（保持可读，不阻断编辑）。
     */
    private void autoLayout() {
        if (graph.nodes.isEmpty()) {
            return;
        }
        pushUndo();
        Map<Integer, List<Integer>> next = new LinkedHashMap<>();
        Map<Integer, Integer> indeg = new HashMap<>();
        for (GeoNode n : graph.nodes) {
            next.put(n.id, new ArrayList<>());
            indeg.put(n.id, 0);
        }
        for (GeoLink l : graph.links) {
            if (!next.containsKey(l.fromNode) || !indeg.containsKey(l.toNode)) {
                continue;   // 悬空连线防御性忽略（求值器/加载会 sanitize）
            }
            next.get(l.fromNode).add(l.toNode);
            indeg.merge(l.toNode, 1, Integer::sum);
        }
        Map<Integer, Integer> layer = new HashMap<>();
        Deque<Integer> queue = new ArrayDeque<>();
        for (GeoNode n : graph.nodes) {
            if (indeg.get(n.id) == 0) {
                layer.put(n.id, 0);
                queue.addLast(n.id);
            }
        }
        while (!queue.isEmpty()) {
            int id = queue.removeFirst();
            int lay = layer.getOrDefault(id, 0);
            for (int to : next.get(id)) {
                layer.put(to, Math.max(layer.getOrDefault(to, 0), lay + 1));
                int d = indeg.merge(to, -1, Integer::sum);
                if (d == 0) {
                    queue.addLast(to);
                }
            }
        }
        int maxLayer = 0;
        for (int v : layer.values()) {
            maxLayer = Math.max(maxLayer, v);
        }
        for (GeoNode n : graph.nodes) {
            layer.putIfAbsent(n.id, maxLayer + 1);   // 环内节点兜底
        }
        // 按层分列：列宽取层内最大节点宽，层内按当前 y 排序后纵向堆叠
        Map<Integer, List<GeoNode>> columns = new LinkedHashMap<>();
        for (GeoNode n : graph.nodes) {
            columns.computeIfAbsent(layer.get(n.id), k -> new ArrayList<>()).add(n);
        }
        List<Integer> keys = new ArrayList<>(columns.keySet());
        keys.sort(Integer::compareTo);
        float cursorX = 0f;
        for (int key : keys) {
            List<GeoNode> col = columns.get(key);
            col.sort((a, b) -> Float.compare(a.y, b.y));
            float maxW = 0f;
            for (GeoNode n : col) {
                maxW = Math.max(maxW, nodeWidthWorld(n));
            }
            float cursorY = 0f;
            for (GeoNode n : col) {
                n.x = cursorX;
                n.y = cursorY;
                cursorY += nodeHeightWorld(n) + 30f;
            }
            cursorX += maxW + 80f;
        }
        // 节点位置不影响几何结果，不置求值 dirty；但位置变化也属于可撤销编辑
        frameAll();
    }

    /** 适应视图：缩放/平移使全部节点进入画布视野。 */
    private void frameAll() {
        if (graph.nodes.isEmpty()) {
            panX = canvasW * 0.5f;
            panY = canvasH * 0.5f;
            zoom = 1f;
            return;
        }
        float minX = Float.MAX_VALUE;
        float minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE;
        float maxY = -Float.MAX_VALUE;
        for (GeoNode n : graph.nodes) {
            float w = nodeWidthWorld(n);
            float h = nodeHeightWorld(n);
            minX = Math.min(minX, n.x);
            minY = Math.min(minY, n.y);
            maxX = Math.max(maxX, n.x + w);
            maxY = Math.max(maxY, n.y + h);
        }
        float bw = Math.max(1f, maxX - minX);
        float bh = Math.max(1f, maxY - minY);
        // 世界尺寸需乘 UI 缩放才是屏幕像素：zoom = 可容纳的世界宽度比例
        float bs = baseScale();
        float z = Math.min(MAX_ZOOM, Math.max(MIN_ZOOM,
                Math.min((canvasW - 60f) / (bw * bs), (canvasH - 60f) / (bh * bs))));
        zoom = z;
        panX = canvasW * 0.5f - (minX + maxX) * 0.5f * bs * z;
        panY = canvasH * 0.5f - (minY + maxY) * 0.5f * bs * z;
    }

    /** 以屏幕点 (mx,my) 为锚点缩放（滚轮缩放不改变鼠标下的世界点）。 */
    private void zoomAt(float mx, float my, float wheel) {
        float factor = (float) Math.pow(ZOOM_STEP, wheel);
        float nz = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoom * factor));
        if (nz == zoom) {
            return;
        }
        float ws0 = Math.max(0.0001f, worldScale());
        float wx = (mx - panX) / ws0;
        float wy = (my - panY) / ws0;
        zoom = nz;
        float ws1 = worldScale();
        panX = mx - wx * ws1;
        panY = my - wy * ws1;
    }

    // ==================================================================
    // 撤销 / 重做
    // ==================================================================

    private GeoGraph snapshotCopySafe() {
        try {
            GeoGraph snap = GeoGraphIo.snapshotCopy(graph);
            if (snap != null) {
                return snap;
            }
        } catch (Throwable t) {
            // GeoGraphIo 序列化失败时退回 core 自带深拷贝（语义等价，保证编辑器可用）
        }
        return graph.copy();
    }

    private void pushUndo() {
        pushUndoSnapshot(snapshotCopySafe());
    }

    private void pushUndoSnapshot(GeoGraph snapshot) {
        if (snapshot == null) {
            return;
        }
        undoStack.add(snapshot);
        if (undoStack.size() > UNDO_DEPTH) {
            undoStack.remove(0);
        }
        redoStack.clear();
    }

    private void undo() {
        if (undoStack.isEmpty()) {
            return;
        }
        redoStack.add(snapshotCopySafe());
        graph = undoStack.remove(undoStack.size() - 1);
        graphNameBuf.set(graph.name == null ? "" : graph.name);
        clearSelection();
        resetInteraction();
        markDirty();
    }

    private void redo() {
        if (redoStack.isEmpty()) {
            return;
        }
        undoStack.add(snapshotCopySafe());
        graph = redoStack.remove(redoStack.size() - 1);
        graphNameBuf.set(graph.name == null ? "" : graph.name);
        clearSelection();
        resetInteraction();
        markDirty();
    }

    /** 复位交互状态（撤销/加载/关窗后节点/端口引用可能已失效）。 */
    private void resetInteraction() {
        drag = Drag.NONE;
        panButton = 2;
        rmbMoved = false;
        dragOrigins.clear();
        linkFromNode = -1;
        linkFromPortIndex = -1;
        boxSelecting = false;
        pendingParamSnapshot = null;
        pendingParamKey = null;
        pendingNodeDragSnapshot = null;
        clearPendingRampEdit();
        // 图的节点集合已整体替换：色带编辑状态（选中/拖动色标下标）全部失效
        rampStates.clear();
    }

    // ==================================================================
    // "添加节点"右键菜单（分组 + 搜索）
    // ==================================================================

    private void renderAddPopup() {
        if (!ImGui.beginPopup("##gnAddMenu")) {
            return;
        }
        ImGuiSafe.textDisabled(I18n.get("geonodes.add.title"));
        ImGui.setNextItemWidth(190f * tbScale());
        ImGui.inputTextWithHint("##gnAddSearch", I18n.get("geonodes.add.search"), addSearchBuf);
        ImGui.separator();

        String filter = addSearchBuf.get();
        filter = filter == null ? "" : filter.trim().toLowerCase(Locale.ROOT);
        List<NodeDef> defs = GeoNodeRegistry.defs();

        // 已知分类（顺序 = 注册表分类顺序）
        Set<String> knownCategories = new HashSet<>();
        for (GeoNodeRegistry.Category cat : GeoNodeRegistry.categories()) {
            knownCategories.add(cat.nameKey());
            renderAddGroup(I18n.get(cat.nameKey()), defs, cat.nameKey(), filter);
        }
        // 未归类节点（未来节点/未知类型）按自己的 categoryKey 兜底分组，保证不会从菜单里"消失"
        Map<String, List<NodeDef>> extra = new LinkedHashMap<>();
        for (NodeDef d : defs) {
            if (!knownCategories.contains(d.categoryKey())) {
                extra.computeIfAbsent(d.categoryKey(), k -> new ArrayList<>()).add(d);
            }
        }
        for (Map.Entry<String, List<NodeDef>> e : extra.entrySet()) {
            renderAddGroup(I18n.get(e.getKey()), e.getValue(), null, filter);
        }
        ImGui.endPopup();
    }

    private void renderAddGroup(String label, List<NodeDef> defs, String categoryKey, String filter) {
        List<NodeDef> matched = new ArrayList<>();
        for (NodeDef d : defs) {
            if (categoryKey != null && !categoryKey.equals(d.categoryKey())) {
                continue;
            }
            if (!matchesFilter(d, filter)) {
                continue;
            }
            matched.add(d);
        }
        if (matched.isEmpty()) {
            return;
        }
        if (!ImGui.beginMenu(label)) {
            return;
        }
        for (NodeDef d : matched) {
            if (ImGui.menuItem(I18n.get(d.titleKey()))) {
                addNodeAt(d.id());
                ImGui.closeCurrentPopup();
            }
        }
        ImGui.endMenu();
    }

    /** 搜索匹配：中英文显示名 + 类型 id（ASCII 也允许按 id 搜）。 */
    private boolean matchesFilter(NodeDef d, String filter) {
        if (filter == null || filter.isEmpty()) {
            return true;
        }
        String title = I18n.get(d.titleKey()).toLowerCase(Locale.ROOT);
        return title.contains(filter) || d.id().toLowerCase(Locale.ROOT).contains(filter);
    }

    // ==================================================================
    // 体素化协调器（voxelize_world）
    // ==================================================================

    /** 是否为体素化到世界节点（节点体状态行/工具栏按钮共用判定）。 */
    private static boolean isVoxelizeWorldNode(GeoNode n) {
        return n != null && GeoNodeTypeIds.VOXELIZE_WORLD.equals(n.typeId);
    }

    /** 图中是否存在 voxelize_world 节点（决定是否显示「落地一次」按钮/世界状态）。 */
    private boolean hasVoxelizeWorldNode() {
        for (GeoNode n : graph.nodes) {
            if (isVoxelizeWorldNode(n)) {
                return true;
            }
        }
        return false;
    }

    /** 工具栏「落地一次」：把当前求值几何立刻写入世界（一次性，不等节流；仍在本渲染线程）。 */
    private void bakeVoxelsNow() {
        try {
            voxelizer.bakeNow(graph, lastResult, lastFrame);
        } catch (Throwable t) {
            // 协调器异常不应让编辑器/客户端渲染帧崩溃
            logThrottled(evalErrors, "voxel-bake", t);
        }
    }

    /**
     * 工具栏「烘焙动画」：取当前时间轴的播放范围（start/end/step/fps），交给协调器逐帧预计算进缓存。
     * <p>范围非法（起点晚于终点）时本地跳过、不启动；协调器内部对其它边界（步长/帧数上限）会给出
     * messageKey 告警并在状态栏显示。首次求值前按钮已禁用，因此这里 lastResult/lastFrame 必然可用。
     */
    private void startBakeAnimSafe() {
        if (lastResult == null || lastFrame == null) {
            return;
        }
        try {
            Timeline tl = Timeline.get();
            int start = tl.resolvedPlayStart();
            int end = tl.resolvedPlayEnd();
            int step = Math.max(1, tl.frameStep());
            int fps = Math.max(1, tl.fps());
            if (end < start) {
                // 播放范围非法：本地跳过（不自造 i18n 键；协调器对合法范围外的请求有 bake warn 键）
                return;
            }
            voxelizer.startBake(graph, start, end, step, fps);
        } catch (Throwable t) {
            logThrottled(evalErrors, "bake-start", t);
        }
    }

    /** 工具栏「停止烘焙」：取消当前烘焙任务（已算好的缓存帧保留，可继续回放）。 */
    private void cancelBakeSafe() {
        try {
            voxelizer.cancelBake();
        } catch (Throwable t) {
            logThrottled(evalErrors, "bake-cancel", t);
        }
    }

    /** 工具栏「清除烘焙缓存」：丢弃逐帧缓存（不影响已落地的世界方块）。 */
    private void clearBakeCacheSafe() {
        try {
            voxelizer.clearBakeCache();
        } catch (Throwable t) {
            logThrottled(evalErrors, "bake-clear", t);
        }
    }

    /**
     * 状态栏体素进度条（真实百分比/脉冲共用样式）：宽 120 UI 单位、高约一行；overlay 传空串避免重复文字。
     * <p>已核实绑定签名：{@code ImGui.progressBar(float fraction, float sizeX, float sizeY, String overlay)}
     * （OnlySt/_axiom_peek/ImGui.txt:529；项目内用法见 ThemeTestWindow:554）。
     */
    private void drawVoxelProgressBar(float fraction) {
        float s = tbScale();
        float barW = 120f * s;
        float barH = Math.max(8f, ImGui.getTextLineHeight() - 2f * s);
        ImGui.progressBar(Math.max(0f, Math.min(1f, fraction)), barW, barH, "");
    }

    // ==================================================================
    // 状态栏
    // ==================================================================

    private void renderStatusBar() {
        ImGuiSafe.text(I18n.get("geonodes.status", graph.nodes.size(), graph.links.size()));
        if (lastResult != null) {
            ImGui.sameLine(0f, 12f);
            double elapsedMs = lastResult.elapsedNanos() / 1_000_000.0;
            ImGuiSafe.text(I18n.get("geonodes.status_eval", elapsedMs));
            ImGui.sameLine(0f, 12f);
            if (lastResult.valid()) {
                ImGuiSafe.text(I18n.get("geonodes.status_ok"));
            } else {
                ImGuiSafe.text(I18n.get("geonodes.status_failed"));
                String reason = lastResult.reason();
                if (reason != null && !reason.isEmpty()) {
                    ImGui.sameLine(0f, 6f);
                    // reason 可能是 i18n 键（I18n.get 找不到时原样返回已格式化文本）
                    ImGuiSafe.textDisabled(I18n.get(reason));
                }
            }
            Mesh m = lastResult.outputOrEmpty().mesh();
            if (m != null && !m.isEmpty()) {
                ImGui.sameLine(0f, 12f);
                ImGuiSafe.textDisabled(I18n.get("geonodes.status_geom",
                        m.vertexCount(), m.edgeCount(), m.faceCount()));
            }
        }
        // 世界状态（体素化协调器）：图里有 voxelize_world 节点时追加
        if (hasVoxelizeWorldNode()) {
            GeoVoxelCoordinator.Status st = voxelizer.status();
            if (st != null) {
                boolean baking = st.baking();
                boolean showWorld = st.active() || baking || st.cachedFrames() > 0;
                if (showWorld) {
                    if (baking) {
                        // 两阶段烘焙（Phase1=几何预计算，Phase2=体素化）：
                        // 两阶段进度比例都是 done/total，因此进度条连续、只切换文案。
                        // phase 未知/0 时不显示烘焙进度条（避免把"未开始"画成 0%）。
                        if (st.bakePhase() > 0) {
                            float frac = st.bakeDone() / (float) Math.max(1, st.bakeTotal());
                            ImGui.sameLine(0f, 12f);
                            drawVoxelProgressBar(frac);
                            ImGui.sameLine(0f, 6f);
                            ImGuiSafe.text(st.bakePhase() == 1
                                    ? I18n.get("geonodes.status_bake_geometry",
                                            st.bakeDone(), st.bakeTotal())
                                    : I18n.get("geonodes.status_baking",
                                            st.bakeDone(), st.bakeTotal()));
                        }
                    } else if (st.inFlight()) {
                        // live 模式：脉冲式不确定进度条（兼容迭代 3.1 行为）
                        float pulse01 = (float) (0.5 + 0.5 * Math.sin(ImGui.getTime() * 4.0));
                        ImGui.sameLine(0f, 12f);
                        drawVoxelProgressBar(0.15f + 0.7f * pulse01);
                        ImGui.sameLine(0f, 6f);
                        ImGuiSafe.text(I18n.get("geonodes.status_voxelizing", st.elapsedMs()));
                    } else if (st.active()) {
                        ImGui.sameLine(0f, 12f);
                        // status_world 是 2 个 %d：已写方块数 / 本轮计算耗时(ms)
                        ImGuiSafe.text(I18n.get("geonodes.status_world", st.blocks(), st.computeMs()));
                        // 应用耗时放进 tooltip，避免状态栏过长
                        if (st.applyMs() > 0 && ImGui.isItemHovered()) {
                            ImGuiSafe.setTooltip(I18n.get("geonodes.status_apply", st.blocks(), st.applyMs()));
                        }
                    }
                    // 非烘焙且有缓存：追加缓存帧数（回放用；playback 提示暂无登记键，不显示文字）
                    if (!baking && st.cachedFrames() > 0) {
                        ImGui.sameLine(0f, 12f);
                        ImGuiSafe.textDisabled(I18n.get("geonodes.status_cached", st.cachedFrames()));
                    }
                }
                // messageKey（含 bake 相关 warn）：照常显示（不受 showWorld 限制，避免烘焙告警被吞）
                if (st.messageKey() != null && !st.messageKey().isEmpty()) {
                    ImGui.sameLine(0f, 6f);
                    ImGuiSafe.textDisabled(voxelMessage(st));
                }
            }
        }
    }

    // ==================================================================
    // 通用工具
    // ==================================================================

    /** 端口是否已有入线。 */
    private boolean inputLinked(int nodeId, String portId) {
        for (GeoLink l : graph.links) {
            if (l.toNode == nodeId && portId.equals(l.toPortId)) {
                return true;
            }
        }
        return false;
    }

    private float distToSegmentSq(float px, float py, float ax, float ay, float bx, float by) {
        float abx = bx - ax;
        float aby = by - ay;
        float t = ((px - ax) * abx + (py - ay) * aby) / (abx * abx + aby * aby + 1e-8f);
        t = Math.max(0f, Math.min(1f, t));
        float cx = ax + abx * t;
        float cy = ay + aby * t;
        float dx = px - cx;
        float dy = py - cy;
        return dx * dx + dy * dy;
    }

    /** 节流日志：同一来源最多记录 3 次，避免渲染循环里异常刷屏。 */
    private static void logThrottled(Map<String, Integer> counter, String where, Throwable t) {
        int count = counter.merge(where, 1, Integer::sum);
        if (count <= 3) {
            System.err.println("[Theorem] GeoNodes UI failure (" + count + "/3) at " + where + ": " + t);
        }
    }
}
