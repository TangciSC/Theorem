package com.morescript.tools.assemblage.brush;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.moulberry.axiom.brush_shapes.BrushShape;
import com.moulberry.axiom.custom_blocks.CustomBlockState;
import com.moulberry.axiom.editor.EditorUI;
import com.moulberry.axiom.editor.ImGuiHelper;
import com.moulberry.axiom.editor.widgets.BrushWidget;
import com.moulberry.axiom.editor.widgets.SelectBlockWidget;
import com.moulberry.axiom.mask.MaskContext;
import com.moulberry.axiom.mask.MaskElement;
import com.moulberry.axiom.mask.MaskManager;
import com.moulberry.axiom.pather.async.AsyncToolPatherUnique;
import com.moulberry.axiom.pather.async.AsyncToolPathProvider;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.tools.Tool;
import com.moulberry.axiom.utils.Box;
import com.moulberry.axiom.utils.RegionHelper;
import com.moulberry.axiomclientapi.funcinterfaces.TriIntConsumer;
import com.morescript.client.ModContext;
import com.morescript.ide.MoreScriptIDE;
import com.morescript.i18n.I18n;
import com.morescript.tools.mimic.MimicColorEngine;
import com.morescript.tools.nodegraph.NodeGraphPersistence;
import com.morescript.tools.nodegraph.RuleGraphModel;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleGraph;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleNode;
import com.morescript.tools.nodegraph.RuleGraphModel.Value;
import com.morescript.ui.ImGuiSafe;

import imgui.moulberry92.ImGui;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;

/**
 * Assemblage 内嵌的节点图世界笔刷组件(取代旧 BrushOutputTool)。
 *
 * 交互参考 Axiom ScriptBrushTool/NoisePainterTool:
 * 右键开始一笔, AsyncToolPathProvider 负责路径平滑/去重, 渲染线程批量求值,
 * 整笔写入同一个 ChunkedBlockRegion, 松手一次性提交 undo; Esc/切工具取消丢弃。
 *
 * 图绑定规则(用户确认):
 * - 节点图编辑器打开时, 自动使用当前编辑器图;
 * - 编辑器关闭时, 使用面板中选择的已保存规则图。
 *
 * 输出模式:
 * - AUTO: 按 value/color 连接自动选择(与旧实现一致)
 * - HEIGHT: value → 列高地形, 可选 color 整列着色
 * - COLOR: color → 原地着色替换
 * - DENSITY: value 与阈值比较, 3D 笔刷形状内逐方块放置
 */
public class NodeGraphBrush {

    public enum Mode { AUTO, HEIGHT, COLOR, DENSITY }

    private static final int MAX_HEIGHT_MAX = 64;
    /** 每帧最多求值的笔刷方块数(剩余留到下一帧, 防止单帧冻结)。 */
    private static final int MAX_EVAL_PER_FRAME = 4096;

    // ---- 笔刷与方块选择(Axiom PainterTool 同款) ----
    private final BrushWidget brushWidget = new BrushWidget();
    private final SelectBlockWidget baseBlockPicker = new SelectBlockWidget(true);
    private CustomBlockState baseState;
    private int maxHeight = 16;

    // ---- 面板参数 ----
    private boolean enabled;
    private Mode mode = Mode.AUTO;
    private float densityThreshold = 0.5f;
    private boolean densityInvert;
    /** 叠玻璃层数(1=纯基础, 2~6=基础+玻璃; DENSITY 模式不使用玻璃)。 */
    private int glassLayers = 1;
    private boolean noGlass;
    private String selectedRule = "";

    // ---- 图绑定(每帧刷新) ----
    private RuleGraph boundGraph;
    private int brushNodeId = -1;
    private String nodeLabel = "?";
    private int[] valSrc;
    private int[] colSrc;
    private boolean boundHasValue;
    private boolean boundHasColor;

    private String loadedRuleFile = "\u0000";
    private RuleGraph fileGraph;
    private boolean lastEditorOpen;

    // ---- 笔画状态 ----
    private boolean painting;
    private AsyncToolPathProvider pathProvider;
    private ChunkedBlockRegion strokeRegion;
    private MaskContext maskCtx;
    private MaskElement mask;
    private final List<Long> pending = new ArrayList<>();

    private RuleGraph strokeGraph;
    private int[] strokeValSrc;
    private int[] strokeColSrc;
    private boolean strokeHasValue;
    private boolean strokeHasColor;
    private Mode strokeMode = Mode.AUTO;
    private CustomBlockState strokeBaseState;
    private int strokeMaxHeight = 16;
    private float strokeThreshold = 0.5f;
    private boolean strokeInvert;
    private int strokeGlassLayers = 1;
    private boolean strokeNoGlass;
    private Direction strokeStackDirection = Direction.UP;
    private long strokeBlockCount;

    /** 地形模式的列聚合: 列键 → 最小 y / 最大高度 / 最高着色位置及颜色。 */
    private final Map<Long, Column> columns = new HashMap<>();
    /** 每笔颜色匹配缓存: 量化 RGB → 基础+玻璃序列。 */
    private final Map<Integer, MimicColorEngine.BlendResult> colorCache = new HashMap<>();

    private static final class Column {
        int minY = Integer.MAX_VALUE;
        int height;
        int maxY = Integer.MIN_VALUE;
        double[] color;
    }

    public NodeGraphBrush() {}

    // ==================== 设置持久化 ====================

    public void writeSettings(CompoundTag tag) {
        brushWidget.writeSettings(tag);
        tag.putString("nodeBrushRule", selectedRule);
        tag.putInt("nodeBrushMaxHeight", maxHeight);
        tag.putInt("nodeBrushMode", mode.ordinal());
        tag.putFloat("nodeBrushDensityThreshold", densityThreshold);
        tag.putBoolean("nodeBrushDensityInvert", densityInvert);
        tag.putInt("nodeBrushGlassLayers", glassLayers);
        tag.putBoolean("nodeBrushNoGlass", noGlass);
        tag.putBoolean("nodeBrushEnabled", enabled);
    }

    public void loadSettings(CompoundTag tag) {
        brushWidget.loadSettings(tag);
        if (tag.contains("nodeBrushRule")) selectedRule = tag.getStringOr("nodeBrushRule", "");
        if (tag.contains("nodeBrushMaxHeight")) maxHeight = tag.getIntOr("nodeBrushMaxHeight", 0);
        else if (tag.contains("brushMaxHeight")) maxHeight = tag.getIntOr("brushMaxHeight", 0); // 旧 BrushOutputTool 设置迁移
        if (tag.contains("nodeBrushMode")) {
            int m = tag.getIntOr("nodeBrushMode", 0);
            Mode[] values = Mode.values();
            mode = m >= 0 && m < values.length ? values[m] : Mode.AUTO;
        }
        if (tag.contains("nodeBrushDensityThreshold")) {
            densityThreshold = Math.max(0f, Math.min(1f, tag.getFloatOr("nodeBrushDensityThreshold", 0f)));
        }
        if (tag.contains("nodeBrushDensityInvert")) densityInvert = tag.getBooleanOr("nodeBrushDensityInvert", false);
        if (tag.contains("nodeBrushGlassLayers")) glassLayers = tag.getIntOr("nodeBrushGlassLayers", 0);
        if (tag.contains("nodeBrushNoGlass")) noGlass = tag.getBooleanOr("nodeBrushNoGlass", false);
        if (tag.contains("nodeBrushEnabled")) enabled = tag.getBooleanOr("nodeBrushEnabled", false);
        maxHeight = Math.max(1, Math.min(MAX_HEIGHT_MAX, maxHeight));
        glassLayers = Math.max(1, Math.min(6, glassLayers));
    }

    public boolean enabled() { return enabled; }
    public boolean hasTarget() {
        return boundGraph != null
            && brushNodeId >= 0
            && NodeGraphBrushEngine.brushNode(boundGraph, brushNodeId) != null;
    }

    // ==================== 图绑定 ====================

    /** 每帧/每次交互前刷新绑定: 编辑器打开 → 当前图; 否则 → 选中的规则图文件。 */
    public void refreshBinding() {
        if (painting) return;
        var editor = ModContext.INSTANCE.nodeEditorWindow;
        boolean editorOpen = editor.isOpen();
        if (editorOpen != lastEditorOpen) {
            lastEditorOpen = editorOpen;
            loadedRuleFile = "\u0000";   // 编辑器开/关切换后强制重新加载规则文件, 避免保存后的旧缓存
        }
        RuleGraph editorGraph = editor.getGraph();
        RuleGraph next;
        if (editorOpen && editorGraph != null) {
            next = editorGraph;
        } else {
            ensureFileGraph();
            next = fileGraph;
        }
        if (next != boundGraph) {
            boundGraph = next;
            resolveBrushNodeId();
        } else if (next != null) {
            ensureBrushNodeValid();
        }
        recomputeSources();
    }

    private void ensureFileGraph() {
        List<String> rules = NodeGraphPersistence.listRules();
        if ((selectedRule == null || selectedRule.isEmpty()) && !rules.isEmpty()) {
            selectedRule = rules.get(0);
        }
        if (selectedRule == null || selectedRule.isEmpty()) {
            loadedRuleFile = "";
            fileGraph = null;
            return;
        }
        if (!loadedRuleFile.equals(selectedRule)) {
            loadedRuleFile = selectedRule;
            fileGraph = NodeGraphPersistence.loadFromFile(selectedRule);
        }
        if (fileGraph == null) {
            // 文件暂缺/解析失败时下一帧重试, 面板显示无效提示
            loadedRuleFile = "\u0000";
        }
    }

    private void resolveBrushNodeId() {
        List<RuleNode> nodes = NodeGraphBrushEngine.brushNodes(boundGraph);
        if (nodes.isEmpty()) {
            brushNodeId = -1;
            nodeLabel = "?";
            return;
        }
        RuleNode first = nodes.get(0);
        brushNodeId = first.id;
        nodeLabel = brushNodeLabel(nodes, first.id);
    }

    private void ensureBrushNodeValid() {
        if (boundGraph == null) return;
        List<RuleNode> nodes = NodeGraphBrushEngine.brushNodes(boundGraph);
        if (nodes.isEmpty()) {
            brushNodeId = -1;
            nodeLabel = "?";
            return;
        }
        if (NodeGraphBrushEngine.brushNode(boundGraph, brushNodeId) == null) {
            RuleNode first = nodes.get(0);
            brushNodeId = first.id;
        }
        nodeLabel = brushNodeLabel(nodes, brushNodeId);
    }

    private String brushNodeLabel(List<RuleNode> nodes, int id) {
        for (int i = 0; i < nodes.size(); i++) {
            if (nodes.get(i).id == id) return "#" + (i + 1);
        }
        return "#1";
    }

    private void recomputeSources() {
        valSrc = null;
        colSrc = null;
        boundHasValue = false;
        boundHasColor = false;
        if (!hasTarget()) return;
        valSrc = NodeGraphBrushEngine.inputSource(boundGraph, brushNodeId, 0);
        colSrc = NodeGraphBrushEngine.inputSource(boundGraph, brushNodeId, 1);
        boundHasValue = valSrc != null;
        boundHasColor = colSrc != null;
    }

    private String boundGraphName() {
        if (boundGraph == null) return "?";
        return boundGraph.name != null && !boundGraph.name.isEmpty() ? boundGraph.name : "?";
    }

    // ==================== 面板 ====================

    public void renderPanel() {
        refreshBinding();
        boolean en = enabled;
        if (ImGui.checkbox(I18n.get("tool.assemblage.brush_enable"), en)) enabled = !en;
        if (!enabled) return;

        var editor = ModContext.INSTANCE.nodeEditorWindow;
        if (editor.isOpen() && editor.getGraph() != null) {
            ImGuiSafe.textDisabled(I18n.get("tool.assemblage.brush_source_editor", boundGraphName()));
        } else {
            ImGuiSafe.text(I18n.get("tool.assemblage.brush_source_rule"));
            renderRuleCombo();
        }

        // 多个 brush_output 节点时可选绑定
        List<RuleNode> brushNodes = NodeGraphBrushEngine.brushNodes(boundGraph);
        if (brushNodes.isEmpty()) {
            ImGuiSafe.textDisabled(I18n.get("tool.assemblage.brush_no_node"));
            return;
        }
        if (brushNodes.size() > 1) {
            renderNodeCombo(brushNodes);
        }

        ImGui.separator();
        renderModeCombo();

        // 模式相关参数
        boolean showTerrain = mode == Mode.HEIGHT || (mode == Mode.AUTO && boundHasValue);
        boolean showDensity = mode == Mode.DENSITY;
        if (showTerrain || showDensity) {
            ensureBaseState();
            if (baseState != null) {
                baseState = ImGuiHelper.blockStateWidget(baseBlockPicker, baseState, "", 3150);
            } else {
                ImGuiSafe.textDisabled(I18n.get("tool.assemblage.brush_base_block_unavailable"));
            }
        }
        if (showTerrain) {
            int[] mh = { maxHeight };
            if (ImGui.sliderInt(I18n.get("tool.assemblage.brush_max_height"), mh, 1, MAX_HEIGHT_MAX)) {
                maxHeight = mh[0];
            }
        }
        if (showDensity) {
            float[] th = { densityThreshold };
            if (ImGui.sliderFloat(I18n.get("tool.assemblage.brush_density_threshold"), th, 0f, 1f)) {
                densityThreshold = th[0];
            }
            boolean inv = densityInvert;
            if (ImGui.checkbox(I18n.get("tool.assemblage.brush_density_invert"), inv)) densityInvert = !inv;
        }
        // 叠玻璃(等色彩转化): 颜色已连接且非 DENSITY 模式时可用
        boolean showGlass = boundHasColor && mode != Mode.DENSITY;
        if (showGlass) {
            int[] gl = { glassLayers };
            if (ImGui.sliderInt(I18n.get("tool.assemblage.brush_glass_layers"), gl, 1, 6)) {
                glassLayers = gl[0];
            }
            boolean ng = noGlass;
            if (ImGui.checkbox(I18n.get("tool.assemblage.brush_no_glass"), ng)) noGlass = !ng;
        }

        // 输入端口可用性提示
        if (mode == Mode.HEIGHT && !boundHasValue) {
            ImGuiSafe.textDisabled(I18n.get("tool.assemblage.brush_value_missing"));
        } else if (mode == Mode.COLOR && !boundHasColor) {
            ImGuiSafe.textDisabled(I18n.get("tool.assemblage.brush_color_missing"));
        } else if (mode == Mode.DENSITY && !boundHasValue) {
            ImGuiSafe.textDisabled(I18n.get("tool.assemblage.brush_value_missing"));
        } else if (mode == Mode.AUTO && !boundHasValue && !boundHasColor) {
            ImGuiSafe.textDisabled(I18n.get("tool.assemblage.brush_no_input"));
        }

        brushWidget.displayImgui();
        ImGuiSafe.textDisabled(I18n.get("tool.assemblage.brush_hint"));
    }

    private void renderRuleCombo() {
        List<String> rules = NodeGraphPersistence.listRules();
        String preview = selectedRule != null && !selectedRule.isEmpty() ? selectedRule : I18n.get("tool.assemblage.brush_no_rules");
        if (ImGui.beginCombo("##nodeBrushRule", preview)) {
            if (rules.isEmpty()) {
                ImGuiSafe.textDisabled(I18n.get("tool.assemblage.brush_no_rules"));
            }
            for (String rule : rules) {
                boolean selected = rule.equals(selectedRule);
                if (ImGui.selectable(rule, selected)) {
                    selectedRule = rule;
                    loadedRuleFile = "\u0000";
                    refreshBinding();
                }
            }
            ImGui.endCombo();
        }
        if (selectedRule != null && !selectedRule.isEmpty() && !rules.contains(selectedRule)) {
            ImGuiSafe.textDisabled(I18n.get("tool.assemblage.brush_rule_invalid"));
        }
    }

    private void renderNodeCombo(List<RuleNode> brushNodes) {
        if (ImGui.beginCombo(I18n.get("tool.assemblage.brush_node"), nodeLabel)) {
            for (int i = 0; i < brushNodes.size(); i++) {
                RuleNode n = brushNodes.get(i);
                String label = "#" + (i + 1);
                if (ImGui.selectable(label, n.id == brushNodeId)) {
                    brushNodeId = n.id;
                    nodeLabel = label;
                    recomputeSources();
                }
            }
            ImGui.endCombo();
        }
    }

    /**
     * 初始化基础方块选择器状态。ImGuiHelper.blockStateWidget 不接受 null state,
     * 因此先从 Axiom BlockList 创建石头 CustomBlockState(与 RunTool 选择器同源)。
     */
    private void ensureBaseState() {
        if (baseState != null) return;
        try {
            var blockList = EditorUI.getBlockList();
            if (blockList != null) {
                var entry = blockList.createEntry(Blocks.STONE.defaultBlockState());
                if (entry != null) baseState = entry.state();
            }
        } catch (Throwable ignored) {}
        if (baseState == null) {
            try {
                var blockList = EditorUI.getBlockList();
                if (blockList != null) {
                    // 用 getAllBlocks()（全部方块）而不是 getBlocks()（搜索结果）：
                    // 后者取决于搜索框内容，查不到时会静默退回"无基础方块"。
                    var all = blockList.getAllBlocks();
                    if (all != null && !all.isEmpty()) {
                        for (var e : all) {
                            if ("stone".equals(e.location().getPath())) {
                                baseState = e.state();
                                break;
                            }
                        }
                        if (baseState == null) baseState = all.get(0).state();
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private void renderModeCombo() {
        Mode current = mode;
        if (ImGui.beginCombo(I18n.get("tool.assemblage.brush_mode"), I18n.get(modeLabelKey(current)))) {
            for (Mode m : Mode.values()) {
                if (ImGui.selectable(I18n.get(modeLabelKey(m)), m == current)) mode = m;
            }
            ImGui.endCombo();
        }
    }

    private static String modeLabelKey(Mode m) {
        return switch (m) {
            case AUTO -> "tool.assemblage.brush_mode_auto";
            case HEIGHT -> "tool.assemblage.brush_mode_height";
            case COLOR -> "tool.assemblage.brush_mode_color";
            case DENSITY -> "tool.assemblage.brush_mode_density";
        };
    }

    // ==================== 世界渲染与笔画 ====================

    public void render(AxiomWorldRenderContext ctx) {
        if (!enabled) {
            cancelStroke();
            return;
        }
        refreshBinding();
        if (!hasTarget()) {
            cancelStroke();
            return;
        }
        if (painting) {
            renderPainting(ctx);
            return;
        }
        var hit = Tool.raycastBlock();
        if (hit != null) {
            brushWidget.renderPreview(ctx, Vec3.atCenterOf(hit.getBlockPos()), 3);
        }
    }

    private void renderPainting(AxiomWorldRenderContext ctx) {
        if (Tool.cancelUsing()) {
            cancelStroke();
            return;
        }
        if (!Tool.isMouseDown(1)) {
            finishStroke();
            return;
        }
        if (pathProvider == null) {
            cancelStroke();
            return;
        }
        try {
            pathProvider.update();
        } catch (Throwable t) {
            cancelStroke();
            MoreScriptIDE.addOutput(I18n.get("error.prefix") + ": " + t.getMessage());
            return;
        }
        processPending(MAX_EVAL_PER_FRAME);
        if (strokeRegion != null && !strokeRegion.isEmpty()) {
            strokeRegion.render(ctx, Vec3.ZERO, 0.75f, 0.3f);
        }
    }

    /** 右键按下: 开始一笔。成功返回 true(调用方应 USED_STOP)。 */
    public boolean onRightClick() {
        if (!enabled) return false;
        refreshBinding();
        if (!hasTarget()) return false;
        if (painting) return true;
        return beginStroke();
    }

    /** ENTER: 立即在命中位置刷一次并提交。 */
    public boolean placeOnce() {
        if (!enabled) return false;
        refreshBinding();
        if (!hasTarget()) return false;
        if (painting) finishStroke();
        var hit = Tool.raycastBlock();
        if (hit == null) return false;
        if (!prepareStroke(hit.direction())) return false;

        List<int[]> positions = new ArrayList<>();
        collectShapePositions(hit.getBlockPos(), positions);
        if (!positions.isEmpty()) {
            pending.clear();
            for (int[] p : positions) pending.add(BlockPos.asLong(p[0], p[1], p[2]));
            processPending(Integer.MAX_VALUE);
        }
        if (strokeBlockCount > 0) {
            commitRegion();
        }
        clearStrokeState();
        return true;
    }

    /** 取消当前笔(不提交)。 */
    public void cancelStroke() {
        if (pathProvider != null) {
            try { pathProvider.close(); } catch (Throwable ignored) {}
        }
        clearStrokeState();
    }

    public boolean initiateAdjustment() {
        if (!enabled) return false;
        if (!painting) refreshBinding();
        return hasTarget() && brushWidget.initiateAdjustment();
    }

    public net.minecraft.world.phys.Vec2 renderAdjustment(float deltaX, float deltaY, net.minecraft.world.phys.Vec2 vec2f) {
        if (!enabled) return vec2f;
        if (!painting) refreshBinding();
        if (hasTarget()) return brushWidget.renderAdjustment(deltaX, deltaY, vec2f);
        return vec2f;
    }

    private boolean beginStroke() {
        if (Minecraft.getInstance().level == null) return false;
        var hit = Tool.raycastBlock();
        Direction face = hit != null ? hit.direction() : Direction.UP;
        if (!prepareStroke(face)) return false;
        BrushShape shape = brushWidget.getBrushShape();
        try {
            pathProvider = new AsyncToolPathProvider(new AsyncToolPatherUnique(shape, (TriIntConsumer) (x, y, z) -> {
                if (checkMask(x, y, z)) pending.add(BlockPos.asLong(x, y, z));
            }));
        } catch (Throwable t) {
            clearStrokeState();
            MoreScriptIDE.addOutput(I18n.get("error.prefix") + ": " + t.getMessage());
            return false;
        }
        painting = true;
        return true;
    }

    private boolean prepareStroke(Direction stackDirection) {
        if (boundGraph == null || !hasTarget()) return false;
        if (boundGraph.nodes == null || boundGraph.nodes.isEmpty()) {
            MoreScriptIDE.addOutput(I18n.get("tool.assemblage.brush_graph_invalid"));
            return false;
        }
        strokeGraph = NodeGraphBrushEngine.snapshot(boundGraph);
        strokeValSrc = valSrc;
        strokeColSrc = colSrc;
        strokeHasValue = boundHasValue;
        strokeHasColor = boundHasColor;
        strokeMode = resolveEffectiveMode();
        strokeBaseState = baseState;
        strokeMaxHeight = maxHeight;
        strokeThreshold = densityThreshold;
        strokeInvert = densityInvert;
        strokeGlassLayers = glassLayers;
        strokeNoGlass = noGlass;
        strokeStackDirection = stackDirection != null ? stackDirection : Direction.UP;
        if (strokeMode == Mode.AUTO) {
            MoreScriptIDE.addOutput(I18n.get("tool.assemblage.brush_no_input"));
            clearStrokeState();
            return false;
        }
        if ((strokeMode == Mode.HEIGHT || strokeMode == Mode.DENSITY) && !strokeHasValue) {
            MoreScriptIDE.addOutput(I18n.get("tool.assemblage.brush_value_missing"));
            clearStrokeState();
            return false;
        }
        if (strokeMode == Mode.COLOR && !strokeHasColor) {
            MoreScriptIDE.addOutput(I18n.get("tool.assemblage.brush_color_missing"));
            clearStrokeState();
            return false;
        }
        var world = Minecraft.getInstance().level;
        maskCtx = world != null ? new MaskContext(world) : null;
        mask = world != null ? MaskManager.getDestMask() : null;
        strokeRegion = new ChunkedBlockRegion();
        strokeBlockCount = 0;
        columns.clear();
        colorCache.clear();
        return true;
    }

    private Mode resolveEffectiveMode() {
        if (mode != Mode.AUTO) return mode;
        if (boundHasValue) return Mode.HEIGHT;
        if (boundHasColor) return Mode.COLOR;
        return Mode.AUTO;
    }

    private boolean checkMask(int x, int y, int z) {
        if (mask == null || maskCtx == null) return true;
        // Axiom 6.x：MaskContext 改为"有状态"——坐标用 setPosition 写入，
        // test() 只收 ctx（旧版是 reset() + test(ctx, x, y, z)）
        maskCtx.setPosition(x, y, z);
        return mask.test(maskCtx);
    }

    private void collectShapePositions(BlockPos center, List<int[]> out) {
        BrushShape shape = brushWidget.getBrushShape();
        Box bb = shape.boundingBox();
        BlockPos p1 = bb.pos1(), p2 = bb.pos2();
        for (int dy = p1.getY(); dy <= p2.getY(); dy++) {
            for (int dz = p1.getZ(); dz <= p2.getZ(); dz++) {
                for (int dx = p1.getX(); dx <= p2.getX(); dx++) {
                    if (!shape.isInsideShape(dx, dy, dz)) continue;
                    int x = center.getX() + dx, y = center.getY() + dy, z = center.getZ() + dz;
                    if (!checkMask(x, y, z)) continue;
                    out.add(new int[]{ x, y, z });
                }
            }
        }
    }

    /**
     * 分批求值 pending 中的坐标。maxPositions 为每帧上限(0/负数表示不限制)。
     * 未处理完的坐标保留在 pending 中, 由后续帧继续处理。
     *
     * 缩放对应契约: 预览贴片为 128×128 像素, 因此世界侧每个方块按
     * (block + 0.5) / 128 换算为采样坐标 —— 1 方块 = 1 预览像素步长。
     * 高度地形取 XZ 平面、噪声 Z 固定 0.5(与预览一致); 颜色/密度保持三维采样。
     */
    private void processPending(int maxPositions) {
        if (strokeRegion == null) return;
        int size = RuleGraphModel.PREVIEW_SIZE;
        int processed = 0;
        while (!pending.isEmpty() && (maxPositions <= 0 || processed < maxPositions)) {
            int batchSize = pending.size();
            if (maxPositions > 0) batchSize = Math.min(batchSize, maxPositions - processed);
            double[][] world = new double[batchSize][3];
            double[][] samples = new double[batchSize][3];
            for (int i = 0; i < batchSize; i++) {
                long packed = pending.get(i);
                int wx = BlockPos.getX(packed);
                int wy = BlockPos.getY(packed);
                int wz = BlockPos.getZ(packed);
                world[i][0] = wx;
                world[i][1] = wy;
                world[i][2] = wz;
                double sx = (wx + 0.5) / size;
                double sy = (wy + 0.5) / size;
                double sz = (wz + 0.5) / size;
                if (strokeMode == Mode.HEIGHT) {
                    // 预览 X→世界 X, 预览 Y→世界 Z; 噪声第三维与预览切片一致
                    samples[i][0] = sx;
                    samples[i][1] = sz;
                    samples[i][2] = 0.5;
                } else {
                    samples[i][0] = sx;
                    samples[i][1] = sy;
                    samples[i][2] = sz;
                }
            }
            pending.subList(0, batchSize).clear();
            processed += batchSize;
            try {
                Map<Integer, Value[]>[] outs = NodeGraphBrushEngine.evaluate(strokeGraph, samples);
                if (outs == null) {
                    pending.clear();
                    MoreScriptIDE.addOutput(I18n.get("tool.assemblage.brush_graph_invalid"));
                    cancelStroke();
                    return;
                }
                applyEvaluated(world, outs);
            } catch (Throwable t) {
                pending.clear();
                MoreScriptIDE.addOutput(I18n.get("error.prefix") + ": " + t.getMessage());
                cancelStroke();
                return;
            }
        }
    }

    private void applyEvaluated(double[][] positions, Map<Integer, Value[]>[] outs) {
        switch (strokeMode) {
            case HEIGHT -> applyTerrain(positions, outs);
            case COLOR -> applyColor(positions, outs);
            case DENSITY -> applyDensity(positions, outs);
            default -> { }
        }
    }

    private void applyTerrain(double[][] positions, Map<Integer, Value[]>[] outs) {
        BlockState baseBlock = strokeBaseState != null ? strokeBaseState.getVanillaState() : Blocks.STONE.defaultBlockState();
        for (int i = 0; i < positions.length; i++) {
            int x = (int) Math.floor(positions[i][0]);
            int y = (int) Math.floor(positions[i][1]);
            int z = (int) Math.floor(positions[i][2]);
            double value = NodeGraphBrushEngine.sourceValue(outs[i], strokeValSrc);
            int h = Math.max(1, Math.min(strokeMaxHeight, (int) Math.round(value * strokeMaxHeight)));
            long col = BlockPos.asLong(x, 0, z);
            Column c = columns.get(col);
            if (c == null) {
                c = new Column();
                columns.put(col, c);
            }
            c.minY = Math.min(c.minY, y);
            c.height = Math.max(c.height, h);
            if (strokeHasColor) {
                if (y > c.maxY) {
                    c.maxY = y;
                    c.color = NodeGraphBrushEngine.sourceColor(outs[i], strokeColSrc);
                }
            }
        }
        rebuildTerrainRegion(baseBlock);
    }

    private void rebuildTerrainRegion(BlockState baseBlock) {
        strokeRegion.clear();
        strokeBlockCount = 0;
        for (Map.Entry<Long, Column> e : columns.entrySet()) {
            Column c = e.getValue();
            if (c.minY == Integer.MAX_VALUE || c.height <= 0) continue;
            int x = BlockPos.getX(e.getKey());
            int z = BlockPos.getZ(e.getKey());
            BlockState st = baseBlock;
            MimicColorEngine.BlendResult blend = null;
            if (strokeHasColor && c.color != null) {
                blend = blendFor(c.color);
                st = blend.base;
            }
            int bottom = c.minY;
            int top = bottom + c.height;
            for (int y = bottom; y < top; y++) {
                if (!addStrokeBlock(x, y, z, st)) return;
            }
            // 列顶上方叠玻璃: base 顶块之后隔 1 格空气, 再按内→外顺序放玻璃
            if (blend != null && !blend.glasses.isEmpty()) {
                int glassY = top + 1;
                for (int gi = blend.glasses.size() - 1; gi >= 0; gi--) {
                    if (checkMask(x, glassY, z)) {
                        if (!addStrokeBlock(x, glassY, z, blend.glasses.get(gi))) return;
                    }
                    glassY += 2;
                }
            }
        }
    }

    private void applyColor(double[][] positions, Map<Integer, Value[]>[] outs) {
        for (int i = 0; i < positions.length; i++) {
            int x = (int) Math.floor(positions[i][0]);
            int y = (int) Math.floor(positions[i][1]);
            int z = (int) Math.floor(positions[i][2]);
            double[] rgb = NodeGraphBrushEngine.sourceColor(outs[i], strokeColSrc);
            MimicColorEngine.BlendResult blend = blendFor(rgb);
            if (!addStrokeBlock(x, y, z, blend.base)) return;
            if (!placeGlassStack(x, y, z, blend.glasses)) return;
        }
    }

    private void applyDensity(double[][] positions, Map<Integer, Value[]>[] outs) {
        BlockState baseBlock = strokeBaseState != null ? strokeBaseState.getVanillaState() : Blocks.STONE.defaultBlockState();
        for (int i = 0; i < positions.length; i++) {
            double value = NodeGraphBrushEngine.sourceValue(outs[i], strokeValSrc);
            boolean place = strokeInvert ? value < strokeThreshold : value >= strokeThreshold;
            if (!place) continue;
            int x = (int) Math.floor(positions[i][0]);
            int y = (int) Math.floor(positions[i][1]);
            int z = (int) Math.floor(positions[i][2]);
            BlockState st = baseBlock;
            if (strokeHasColor) {
                // DENSITY 为三维体素模式, 不叠玻璃, 只使用匹配 base
                st = blendFor(NodeGraphBrushEngine.sourceColor(outs[i], strokeColSrc)).base;
            }
            if (!addStrokeBlock(x, y, z, st)) return;
        }
    }

    /** 颜色量化缓存: RGB(0-1) → 等色彩转化结果(DENSITY 模式强制纯基础)。 */
    private MimicColorEngine.BlendResult blendFor(double[] rgb) {
        int key = quantizeRgb(rgb);
        MimicColorEngine.BlendResult cached = colorCache.get(key);
        if (cached != null) return cached;
        int layers = (strokeMode == Mode.DENSITY || strokeNoGlass) ? 1 : strokeGlassLayers;
        MimicColorEngine.BlendResult result = NodeGraphBrushEngine.matchBlend(rgb, layers, strokeNoGlass);
        colorCache.put(key, result);
        return result;
    }

    private static int quantizeRgb(double[] rgb) {
        int r = (int) (clamp01(rgb[0]) * 255.0 + 0.5);
        int g = (int) (clamp01(rgb[1]) * 255.0 + 0.5);
        int b = (int) (clamp01(rgb[2]) * 255.0 + 0.5);
        return (r << 16) | (g << 8) | b;
    }

    private static double clamp01(double v) {
        return v < 0.0 ? 0.0 : Math.min(v, 1.0);
    }

    /** 统一方块写入(计数; 单笔不设上限, 风险由用户承担)。 */
    private boolean addStrokeBlock(int x, int y, int z, BlockState state) {
        strokeRegion.addBlock(x, y, z, state);
        strokeBlockCount++;
        return true;
    }

    /** COLOR 模式: 沿锁定绘制面法线放玻璃, 每层间隔 1 格空气; glasses 内→外倒序。 */
    private boolean placeGlassStack(int x, int y, int z, List<BlockState> glasses) {
        if (glasses.isEmpty()) return true;
        int offset = 1;
        for (int gi = glasses.size() - 1; gi >= 0; gi--) {
            BlockPos gp = new BlockPos(x, y, z).offset(strokeStackDirection.getUnitVec3i().multiply(offset + 1));
            if (checkMask(gp.getX(), gp.getY(), gp.getZ())) {
                if (!addStrokeBlock(gp.getX(), gp.getY(), gp.getZ(), glasses.get(gi))) return false;
            }
            offset += 2;
        }
        return true;
    }


    private void finishStroke() {
        if (pathProvider != null) {
            try {
                pathProvider.finish();
            } catch (Throwable ignored) {
            } finally {
                try { pathProvider.close(); } catch (Throwable ignored) {}
            }
            pathProvider = null;
        }
        processPending(Integer.MAX_VALUE);
        if (strokeRegion != null && strokeBlockCount > 0) {
            commitRegion();
        }
        clearStrokeState();
    }

    private void commitRegion() {
        if (strokeRegion == null || strokeRegion.isEmpty()) return;
        RegionHelper.pushBlockRegionChange(
            strokeRegion, I18n.get("tool.assemblage.brush_undo", strokeBlockCount));
    }

    private void clearStrokeState() {
        painting = false;
        pathProvider = null;
        pending.clear();
        strokeRegion = null;
        strokeGraph = null;
        strokeValSrc = null;
        strokeColSrc = null;
        strokeHasValue = false;
        strokeHasColor = false;
        strokeMode = Mode.AUTO;
        strokeBaseState = null;
        strokeMaxHeight = 16;
        strokeThreshold = 0.5f;
        strokeInvert = false;
        strokeGlassLayers = 1;
        strokeNoGlass = false;
        strokeStackDirection = Direction.UP;
        strokeBlockCount = 0;
        maskCtx = null;
        mask = null;
        columns.clear();
        colorCache.clear();
    }
}
