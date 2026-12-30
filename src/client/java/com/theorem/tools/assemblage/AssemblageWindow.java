package com.theorem.tools.assemblage;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.moulberry.axiom.blueprint.BlueprintHeader;
import com.moulberry.axiom.blueprint.BlueprintIo;
import com.moulberry.axiom.utils.DynamicTextureSupplier;
import com.moulberry.axiom.utils.AutoCleaningDynamicTexture;
import com.theorem.i18n.I18n;
import com.theorem.ide.TheoremConfig;
import com.theorem.ide.SplitterBar;
import com.theorem.ui.ImGuiSafe;
import com.theorem.ui.TheoremWindowScope;
import com.theorem.ui.TheoremWindowState;
import com.theorem.tools.assemblage.AssemblageNode.NodeType;
import com.theorem.tools.nodegraph.NodeEditorWindow;

import imgui.moulberry92.ImGui;
import imgui.moulberry92.flag.ImGuiTreeNodeFlags;
import imgui.moulberry92.flag.ImGuiCol;
import imgui.moulberry92.type.ImString;
import net.minecraft.client.Minecraft;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.DynamicTexture;

/**
 * 「程序化蓝图」配置窗口 —— 四区动态布局。
 *
 * ┌ 工具栏(搜索/刷新)
 * ├ 左·蓝图库     缩略图网格, 所有 .bp, 点击加载
 * ├ 中·已编辑列表 已配置节点的蓝图(方案 json), 点击切换, 当前高亮
 * ├ 右·节点选取栏 节点类型(无向/单向) + 旋转 + 计数/图例/快捷键
 * └ 底部·状态控制 状态点 + 当前蓝图信息 + 方案保存 + 卸载
 *
 * 三栏宽度与高度随窗口动态自适应(中间栏 flex); 所有文本按容器宽度换行/截断,
 * 不超出组件范围。数据与 Assemblage 工具共享(static 状态)。
 */
public class AssemblageWindow {

    private static final ExecutorService THUMB_LOADER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Theorem-Thumbnails");
        t.setDaemon(true);
        return t;
    });

    private static final TheoremWindowState STATE = new TheoremWindowState("assemblage");
    private final ImString searchBuf = new ImString(128);
    /** 上一帧窗口状态: 关闭瞬间自动卸载蓝图(停止投影)。 */
    private boolean wasOpen = false;

    // ---- 缩略图/头部信息缓存(Concurrent: 后台线程写入, 渲染线程读取) ----
    private final Map<String, Integer> thumbIds = new ConcurrentHashMap<>();
    private final Map<String, BlueprintHeader> headerCache = new ConcurrentHashMap<>();
    private final Map<String, Integer> schemeNodeCounts = new ConcurrentHashMap<>();
    private final Map<String, DynamicTextureSupplier> suppliers = new ConcurrentHashMap<>();
    private int placeholderTexId = -1;
    private int thumbGeneration = 0;

    private static final float CARD_W = 92f;
    private static final float CARD_GAP = 8f;

    private final Assemblage assemblage;

    public AssemblageWindow(Assemblage assemblage) {
        this.assemblage = assemblage;
    }

    public void open() {
        STATE.open();
        // 世界投影/节点标记/装配预览的渲染依赖工具激活(Tool.render 才提供世界上下文),
        // 打开窗口时自动激活组合装配工具, 否则加载后节点面不可见
        try {
            if (!com.moulberry.axiom.tools.ToolManager.isToolActive()
                    || !(com.moulberry.axiom.tools.ToolManager.getCurrentTool() instanceof Assemblage)) {
                com.moulberry.axiom.tools.ToolManager.setTool(Assemblage.class);
                // setTool 只切换当前工具索引; 工具槽未选中时需显式激活(无权限会被 Axiom 弹回)
                if (!com.moulberry.axiom.tools.ToolManager.isToolActive()) {
                    com.moulberry.axiom.tools.ToolManager.setToolSelected(true);
                }
            }
        } catch (Exception e) {
            System.err.println("[Theorem] Failed to activate Assemblage tool: " + e.getMessage());
        }
        assemblage.refreshList();
        assemblage.refreshSchemes();
        refreshMeta();
    }

    /** 关闭窗口: 同时卸载当前蓝图(停止世界投影)。 */
    public void close() {
        STATE.close();
        assemblage.unload();
    }

    public boolean isOpen() {
        return STATE.isOpen();
    }

    // ------------------------------------------------------------------
    // 元数据加载(header/缩略图/方案节点数) —— 后台线程
    // ------------------------------------------------------------------

    void notifySchemeSaved(String name, int nodeCount) {
        schemeNodeCounts.put(name, nodeCount);
    }

    private void refreshMeta() {
        thumbGeneration++;
        final int gen = thumbGeneration;
        // 快照拷贝: 避免与渲染线程的列表修改并发冲突
        List<Path> bps = new ArrayList<>(assemblage.blueprintFiles);
        List<Path> schemes = new ArrayList<>(assemblage.schemeFiles);
        THUMB_LOADER.submit(() -> {
            try {
                for (Path file : bps) {
                    if (gen != thumbGeneration) return;
                    String name = file.getFileName().toString();
                    if (thumbIds.containsKey(name)) continue;
                try {
                    // readHeader 与 readThumbnail 各自从头读(magic 校验), 必须分开流
                    BlueprintHeader header;
                    try (InputStream in = Files.newInputStream(file)) {
                        header = BlueprintIo.readHeader(in);
                    }
                    DynamicTextureSupplier sup;
                    try (InputStream in = Files.newInputStream(file)) {
                        sup = BlueprintIo.readThumbnail(in);
                    }
                    headerCache.put(name, header);
                    suppliers.put(name, sup);
                    Minecraft.getInstance().execute(() -> uploadThumbnail(name));
                } catch (Exception e) {
                    // 无缩略图或损坏: 卡片使用占位纹理(棋盘格)
                    System.err.println("[Theorem] Thumbnail failed for " + name + ": " + e.getMessage());
                }
                }
                for (Path file : schemes) {
                    if (gen != thumbGeneration) return;
                    String name = assemblage.baseName(file.getFileName().toString());
                    if (schemeNodeCounts.containsKey(name)) continue;
                    var root = assemblage.readJson(file);
                    if (root != null && root.getAsJsonArray("nodes") != null) {
                        schemeNodeCounts.put(name, root.getAsJsonArray("nodes").size());
                    }
                }
            } catch (Exception e) {
                // 后台线程异常不能影响游戏
                System.err.println("[Theorem] Thumbnail refresh aborted: " + e.getMessage());
            }
        });
    }

    private void uploadThumbnail(String name) {
        DynamicTextureSupplier sup = suppliers.get(name);
        if (sup == null) return;
        try {
            AutoCleaningDynamicTexture tex = sup.get();
            tex.upload();
            // 26.2：纹理后端改为 GpuTexture/GpuTextureView，无 int GL 名。
            // 必须交给 Axiom 的 ImGui 后端注册拿到它分配的 ID（原先填 hashCode() 是错的，
            // 会让 addImage 用假 ID 画出未定义纹理）。
            thumbIds.put(name, (int) com.moulberry.axiom.editor.EditorUI.imguiRenderer
                .getTextureId(tex.getTextureView()));
        } catch (Exception ignored) {
        }
    }

    private int placeholderTexture() {
        if (placeholderTexId < 0) {
            try {
                // 16x16 棋盘格占位: 深色面板上清晰可见
                NativeImage img = new NativeImage(16, 16, true);
                for (int y = 0; y < 16; y++) {
                    for (int x = 0; x < 16; x++) {
                        boolean dark = ((x / 4) + (y / 4)) % 2 == 0;
                        img.setPixel(x, y, dark ? 0xFF3A3A48 : 0xFF26262E);
                    }
                }
                DynamicTexture tex = new DynamicTexture(() -> "theorem-preview", img);
                tex.upload();
                // 26.2：同上，走 Axiom 后端的纹理注册
                placeholderTexId = (int) com.moulberry.axiom.editor.EditorUI.imguiRenderer
                    .getTextureId(tex.getTextureView());
            } catch (Exception ignored) {
                placeholderTexId = -1;
            }
        }
        return placeholderTexId;
    }

    private int thumbIdOf(String blueprintName) {
        Integer id = thumbIds.get(blueprintName);
        return id != null ? id : placeholderTexture();
    }

    // ------------------------------------------------------------------
    // 窗口渲染 —— 四区动态布局
    // ------------------------------------------------------------------

    public void render() {
        if (!STATE.isOpen()) {
            // 窗口关闭瞬间自动卸载蓝图(工具面板开关或 ✕ 关闭按钮都走这里)
            if (wasOpen) {
                wasOpen = false;
                assemblage.unload();
            }
            return;
        }
        wasOpen = true;
        TheoremWindowScope.frame(STATE, I18n.get("menu.blueprint_setup"), () -> {
            renderToolbar();
            ImGui.separator();

            // 动态布局: 可用宽/高随窗口缩放自适应, 分隔条可拖动调整占比
            float availW = ImGui.getContentRegionAvailX();
            float availH = ImGui.getContentRegionAvailY();
            float leftW = clamp(TheoremConfig.getAssemLeftWidth(), 140f, Math.max(160f, availW * 0.45f));
            float rightW = clamp(TheoremConfig.getAssemRightWidth(), 140f, Math.max(160f, availW * 0.45f));
            float statusH = clamp(TheoremConfig.getAssemStatusHeight(), 70f, Math.max(90f, availH * 0.5f));
            float mainH = Math.max(220f, availH - statusH - 12f);
            // 中间栏吃掉剩余宽度(预留两个分隔条 4px + sameLine 间距)
            float midW = Math.max(120f, availW - leftW - rightW - 24f);

            ImGui.beginChild("##left", leftW, mainH, true);
            renderLeftLibrary();
            ImGui.endChild();
            // 分隔条 1: 左|中
            ImGui.sameLine();
            float vd1 = SplitterBar.verticalDrag("##LVSplit", mainH);
            if (vd1 != 0) {
                TheoremConfig.setAssemLeftWidth(
                    clamp(leftW + vd1, 140f, Math.max(160f, availW * 0.45f)));
            }
            if (ImGui.isItemDeactivated()) TheoremConfig.saveLayout();
            ImGui.sameLine();

            ImGui.beginChild("##mid", midW, mainH, true);
            renderEditedList();
            ImGui.endChild();
            // 分隔条 2: 中|右
            ImGui.sameLine();
            float vd2 = SplitterBar.verticalDrag("##RVSplit", mainH);
            if (vd2 != 0) {
                TheoremConfig.setAssemRightWidth(
                    clamp(rightW - vd2, 140f, Math.max(160f, availW * 0.45f)));
            }
            if (ImGui.isItemDeactivated()) TheoremConfig.saveLayout();
            ImGui.sameLine();

            ImGui.beginChild("##right", rightW, mainH, true);
            renderPickBar();
            ImGui.endChild();

            // 水平分隔条: 主区|状态条
            float hd = SplitterBar.horizontalDrag("##HSplit", availW);
            if (hd != 0) {
                TheoremConfig.setAssemStatusHeight(
                    clamp(statusH - hd, 70f, Math.max(90f, availH * 0.5f)));
            }
            if (ImGui.isItemDeactivated()) TheoremConfig.saveLayout();

            ImGui.beginChild("##status", 0f, statusH, true);
            renderStatusBar();
            ImGui.endChild();
        });
    }

    private float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    // ---- 工具栏: 搜索 + 刷新 ----
    private void renderToolbar() {
        ImGui.inputText("##search", searchBuf);
        ImGui.sameLine();
        if (ImGui.button(I18n.get("tool.assemblage.refresh"))) {
            assemblage.refreshList();
            assemblage.refreshSchemes();
            refreshMeta();
        }
    }

    // ------------------------------------------------------------------
    // 左·蓝图库 —— 缩略图网格(动态列数, 文本换行不溢出)
    // ------------------------------------------------------------------

    private void renderLeftLibrary() {
        ImGuiSafe.text(I18n.get("tool.assemblage.blueprint_grid"));
        ImGui.separator();
        if (assemblage.blueprintFiles.isEmpty()) {
            ImGuiSafe.textDisabled(I18n.get("tool.assemblage.no_blueprints"));
            return;
        }
        String search = searchBuf.get().trim().toLowerCase(Locale.ROOT);
        List<Path> shown = new ArrayList<>();
        for (Path file : new ArrayList<>(assemblage.blueprintFiles)) {
            String name = file.getFileName().toString();
            if (search.isEmpty() || name.toLowerCase(Locale.ROOT).contains(search)) {
                shown.add(file);
            }
        }
        if (shown.isEmpty()) {
            ImGuiSafe.textDisabled(I18n.get("tool.assemblage.search_empty"));
            return;
        }

        float availW = ImGui.getContentRegionAvailX();
        int perRow = Math.max(1, (int) ((availW + CARD_GAP) / (CARD_W + CARD_GAP)));
        ImGui.beginChild("##leftGrid", 0f, 0f, false);
        int idx = 0;
        for (Path file : shown) {
            if (idx % perRow != 0) {
                ImGui.sameLine();
            }
            renderBlueprintCard(file);
            idx++;
        }
        ImGui.endChild();
    }

    private void renderBlueprintCard(Path file) {
        String fileName = file.getFileName().toString();
        boolean selected = fileName.equals(assemblage.currentFileName);
        int tex = thumbIdOf(fileName);

        ImGui.pushID("bpc" + fileName);
        if (selected) {
            ImGui.pushStyleColor(ImGuiCol.Button, 0.30f, 0.55f, 0.95f, 1.0f);
        }
        boolean clicked = ImGui.imageButton("##thumb", (long) tex, CARD_W, CARD_W, 0f, 1f, 1f, 0f);
        if (selected) {
            ImGui.popStyleColor();
        }
        if (clicked) {
            assemblage.loadBlueprint(file, fileName);
        }
        if (ImGui.isItemHovered()) {
            BlueprintHeader h = headerCache.get(fileName);
            StringBuilder tip = new StringBuilder(fileName);
            if (h != null) {
                if (h.author() != null && !h.author().isEmpty()) {
                    tip.append("\n").append(I18n.get("tool.assemblage.author", h.author()));
                }
                tip.append("\n").append(I18n.get("tool.assemblage.blocks", h.blockCount()));
                if (!h.tags().isEmpty()) {
                    tip.append("\n").append(String.join(", ", h.tags()));
                }
            }
            ImGui.setItemTooltip(tip.toString());
        }
        // 卡片文字: 名称(换行不溢出卡片宽) + 方块数
        String display = fileName;
        if (display.toLowerCase(Locale.ROOT).endsWith(".bp")) {
            display = display.substring(0, display.length() - 3);
        }
        ImGui.pushTextWrapPos(CARD_W);
        ImGuiSafe.text(display);
        BlueprintHeader h = headerCache.get(fileName);
        if (h != null) {
            ImGuiSafe.textDisabled(I18n.get("tool.assemblage.blocks", h.blockCount()));
        }
        ImGui.popTextWrapPos();
        ImGui.popID();
    }

    // ------------------------------------------------------------------
    // 中·已编辑列表 —— 已配置节点的蓝图(方案 json), 点击切换
    // ------------------------------------------------------------------

    private void renderEditedList() {
        ImGuiSafe.text(I18n.get("tool.assemblage.edited_list"));
        ImGui.separator();
        if (assemblage.schemeFiles.isEmpty()) {
            ImGuiSafe.textDisabled(I18n.get("tool.assemblage.scheme_empty"));
            return;
        }
        String search = searchBuf.get().trim().toLowerCase(Locale.ROOT);
        ImGui.beginChild("##edited", 0f, 0f, false);
        // 快照遍历: 行内删除按钮会修改 schemeFiles, 迭代器需遍历副本
        for (Path file : new ArrayList<>(assemblage.schemeFiles)) {
            String schemeName = assemblage.baseName(file.getFileName().toString());
            if (!search.isEmpty() && !schemeName.toLowerCase(Locale.ROOT).contains(search)) continue;
            renderEditedRow(file, schemeName);
        }
        ImGui.endChild();
    }

    private void renderEditedRow(Path file, String schemeName) {
        // 当前编辑中: 加载的 json 与当前数据文件一致
        boolean selected = file.equals(assemblage.currentDataFile);
        String bpName = schemeBlueprintName(file);
        int tex = thumbIdOf(bpName);
        int count = schemeNodeCounts.getOrDefault(schemeName, 0);

        ImGui.pushID("edit" + schemeName);
        if (selected) {
            ImGui.pushStyleColor(ImGuiCol.Button, 0.30f, 0.55f, 0.95f, 1.0f);
        }
        boolean clicked = ImGui.imageButton("##thumb", (long) tex, 36f, 36f, 0f, 1f, 1f, 0f);
        if (selected) {
            ImGui.popStyleColor();
        }
        ImGui.sameLine();
        // 名称 + 节点数, 换行不溢出; selectable 限宽保证行尾 [×] 可点
        float rowW = Math.max(60f, ImGui.getContentRegionAvailX() - 26f);
        if (clicked) {
            assemblage.loadScheme(file, schemeName);
        }
        if (ImGui.selectable(bpName.isEmpty() ? schemeName : bpName, selected, 0, rowW, 0f)) {
            assemblage.loadScheme(file, schemeName);
        }
        ImGui.pushTextWrapPos(rowW);
        ImGuiSafe.textDisabled(I18n.get("tool.assemblage.node_count", count));
        ImGui.popTextWrapPos();
        ImGui.sameLine();
        ImGui.pushID("dels" + schemeName);
        if (ImGui.button("×")) {
            assemblage.deleteScheme(file);
        }
        ImGui.popID();
        ImGui.popID();
    }

    private String schemeBlueprintName(Path schemeFile) {
        var root = assemblage.readJson(schemeFile);
        if (root != null && root.has("blueprint")) {
            return root.getAsJsonPrimitive("blueprint").getAsString();
        }
        return "";
    }

    // ------------------------------------------------------------------
    // 右·节点选取栏 —— 类型/旋转/计数/图例/快捷键
    // ------------------------------------------------------------------

    private void renderPickBar() {
        ImGuiSafe.text(I18n.get("tool.assemblage.pick_bar"));
        ImGui.separator();

        ImGuiSafe.text(I18n.get("tool.assemblage.node_type"));
        boolean isUndirected = assemblage.currentType == NodeType.UNDIRECTED;
        if (ImGui.radioButton(I18n.get("tool.assemblage.node_type_undirected"), isUndirected)) {
            assemblage.currentType = NodeType.UNDIRECTED;
        }
        boolean isOneWay = assemblage.currentType == NodeType.ONE_WAY;
        if (ImGui.radioButton(I18n.get("tool.assemblage.node_type_one_way"), isOneWay)) {
            assemblage.currentType = NodeType.ONE_WAY;
        }
        ImGui.separator();

        // 旋转: 优先旋转选中的单向节点
        boolean hasOneWay = assemblage.selectedNode() != null ? assemblage.selectedNode().type() == NodeType.ONE_WAY : hasOneWayNode();
        ImGui.beginDisabled(!hasOneWay);
        if (ImGui.button(I18n.get("tool.assemblage.node_rotate"))) {
            rotateTarget();
        }
        ImGui.endDisabled();

        ImGui.separator();

        // ---- 折叠面板: 节点选择(有节点时默认展开) ----
        if (ImGui.collapsingHeader(I18n.get("tool.assemblage.node_select"),
                assemblage.nodes.isEmpty() ? ImGuiTreeNodeFlags.None : ImGuiTreeNodeFlags.DefaultOpen)) {
            if (assemblage.nodes.isEmpty()) {
                ImGuiSafe.textDisabled(I18n.get("tool.assemblage.node_empty"));
            } else {
                // 快照遍历: 行内删除按钮会修改 nodes
                for (AssemblageNode n : new ArrayList<>(assemblage.nodes)) {
                    renderNodePickRow(n);
                }
            }
        }

        // ---- 折叠面板: 基准点(放置锚点, 随方案保存; 缺省 = 蓝图 min 角) ----
        if (ImGui.collapsingHeader(I18n.get("tool.assemblage.origin_section"))) {
            renderOriginEditor();
        }

        ImGui.separator();
        ImGuiSafe.text(I18n.get("tool.assemblage.node_count", assemblage.nodes.size()));
        // 图例
        ImGui.pushStyleColor(ImGuiCol.Text, 0.3f, 0.6f, 1.0f, 1.0f);
        ImGuiSafe.text(I18n.get("tool.assemblage.legend_undirected"));
        ImGui.popStyleColor();
        ImGui.pushStyleColor(ImGuiCol.Text, 0.3f, 1.0f, 0.4f, 1.0f);
        ImGuiSafe.text(I18n.get("tool.assemblage.legend_oneway"));
        ImGui.popStyleColor();
        ImGui.separator();

        ImGui.pushTextWrapPos(0f);
        ImGuiSafe.textDisabled(I18n.get("tool.assemblage.node_rotate_hint"));
        ImGui.popTextWrapPos();
    }

    /** 节点选择行: "#<id> <类型> <若有旋转> [×]" */
    private void renderNodePickRow(AssemblageNode n) {
        boolean sel = n.id() == assemblage.selectedNodeId;
        StringBuilder label = new StringBuilder();
        label.append("#").append(n.id()).append(" ");
        label.append(I18n.get(n.type() == NodeType.UNDIRECTED
            ? "tool.assemblage.node_type_undirected" : "tool.assemblage.node_type_one_way"));
        if (n.type() == NodeType.ONE_WAY && n.rotation() != 0) {
            label.append(" ↻").append(n.rotation() * 90).append("°");
        }
        ImGui.pushID("pick" + n.id());
        // 限宽 selectable: 不撑满整行, 保证行尾 [×] 按钮可见可点
        float rowW = Math.max(60f, ImGui.getContentRegionAvailX() - 30f);
        if (ImGui.selectable(label.toString(), sel, 0, rowW, 0f)) {
            assemblage.selectedNodeId = n.id();
        }
        ImGui.sameLine();
        ImGui.pushID("del" + n.id());
        if (ImGui.button("×")) {
            assemblage.removeNode(n);
        }
        ImGui.popID();
        ImGui.popID();
    }

    /** 基准点编辑: 三轴输入, 随方案保存(缺省 = 蓝图 min 角)。 */
    private void renderOriginEditor() {
        ImGuiSafe.textDisabled(I18n.get("tool.assemblage.origin_hint"));
        int[] v = { assemblage.editOrigin[0], assemblage.editOrigin[1], assemblage.editOrigin[2] };
        ImGui.pushID("origin");
        if (ImGui.inputInt3("##xyz", v, 0)) {
            assemblage.editOrigin[0] = v[0];
            assemblage.editOrigin[1] = v[1];
            assemblage.editOrigin[2] = v[2];
        }
        boolean hasFile = assemblage.currentDataFile != null;
        ImGui.beginDisabled(!hasFile);
        if (ImGui.button(I18n.get("tool.assemblage.origin_save"))) {
            assemblage.saveSchemeOrigin();
        }
        ImGui.endDisabled();
        ImGui.sameLine();
        ImGui.beginDisabled(!hasFile);
        if (ImGui.button(I18n.get("tool.assemblage.origin_default"))) {
            assemblage.resetOriginToDefault();
        }
        ImGui.endDisabled();
        ImGui.popID();
        if (hasFile) {
            ImGuiSafe.textDisabled(I18n.get("tool.assemblage.origin_current",
                assemblage.editOrigin[0], assemblage.editOrigin[1], assemblage.editOrigin[2]));
        } else {
            ImGuiSafe.textDisabled(I18n.get("tool.assemblage.node_no_blueprint"));
        }
    }

    private String typeName(AssemblageNode n) {
        return I18n.get(n.type() == NodeType.UNDIRECTED
            ? "tool.assemblage.node_type_undirected" : "tool.assemblage.node_type_one_way");
    }

    private boolean hasOneWayNode() {
        for (AssemblageNode n : assemblage.nodes) {
            if (n.type() == NodeType.ONE_WAY) return true;
        }
        return false;
    }

    /** 旋转目标: 优先选中的单向节点, 否则最后一个单向节点。 */
    private void rotateTarget() {
        AssemblageNode sel = assemblage.selectedNode();
        if (sel != null && sel.type() == NodeType.ONE_WAY) {
            assemblage.rotateNode(sel, 1);
            return;
        }
        for (int i = assemblage.nodes.size() - 1; i >= 0; i--) {
            AssemblageNode n = assemblage.nodes.get(i);
            if (n.type() == NodeType.ONE_WAY) {
                assemblage.rotateNode(n, 1);
                return;
            }
        }
    }

    // ------------------------------------------------------------------
    // 底部·状态控制条 —— 状态点 + 信息 + 方案保存 + 卸载
    // ------------------------------------------------------------------

    private void renderStatusBar() {
        // 行 1: 状态点 + 当前蓝图信息
        if (assemblage.statusKey == null) {
            ImGuiSafe.textDisabled(I18n.get("tool.assemblage.hint"));
        } else if (assemblage.loading) {
            ImGui.pushStyleColor(ImGuiCol.Text, 1.0f, 0.85f, 0.3f, 1.0f);
            ImGuiSafe.text("● " + I18n.get("tool.assemblage.status_loading", assemblage.statusArg));
            ImGui.popStyleColor();
        } else if ("tool.assemblage.loaded".equals(assemblage.statusKey) && assemblage.currentBlueprint != null) {
            var header = assemblage.currentBlueprint.header();
            StringBuilder info = new StringBuilder();
            info.append("● ").append(I18n.get("tool.assemblage.status_loaded",
                header.name(), assemblage.nodes.size()));
            if (header.author() != null && !header.author().isEmpty()) {
                info.append(" · ").append(I18n.get("tool.assemblage.author", header.author()));
            }
            info.append(" · ").append(I18n.get("tool.assemblage.blocks", header.blockCount()));
            if (assemblage.currentSchemeName != null) {
                info.append(" · ").append(I18n.get("tool.assemblage.status_scheme", assemblage.currentSchemeName));
            }
            ImGui.pushStyleColor(ImGuiCol.Text, 0.4f, 1.0f, 0.5f, 1.0f);
            ImGui.pushTextWrapPos(0f);
            ImGuiSafe.text(info.toString());
            ImGui.popTextWrapPos();
            ImGui.popStyleColor();
        } else if ("tool.assemblage.scheme_saved".equals(assemblage.statusKey)) {
            // 保存成功(绿色) —— 不能落入错误分支
            ImGui.pushStyleColor(ImGuiCol.Text, 0.4f, 1.0f, 0.5f, 1.0f);
            ImGuiSafe.text("● " + I18n.get("tool.assemblage.status_scheme_saved", assemblage.statusArg));
            ImGui.popStyleColor();
        } else {
            ImGui.pushStyleColor(ImGuiCol.Text, 1.0f, 0.4f, 0.4f, 1.0f);
            ImGuiSafe.text("● " + I18n.get("tool.assemblage.status_error", assemblage.statusArg));
            ImGui.popStyleColor();
        }

        // 行 2: 方案名输入 + 保存为方案 + 卸载
        ImGui.separator();
        float availW = ImGui.getContentRegionAvailX();
        ImGui.setNextItemWidth(Math.max(120f, availW * 0.4f));
        ImGui.inputText("##schemeName", assemblage.schemeNameBuf);
        ImGui.sameLine();
        if (ImGui.button(I18n.get("tool.assemblage.scheme_save"))) {
            assemblage.saveSchemeAsInput();
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("tool.assemblage.unload"))) {
            assemblage.unload();
        }
        // 行 3: 装配图编辑器入口
        ImGui.separator();
        boolean editorOpen = com.theorem.client.ModContext.INSTANCE.nodeEditorWindow.isOpen();
        if (ImGui.button(editorOpen
                ? I18n.get("tool.assemblage.close_graph_editor")
                : I18n.get("tool.assemblage.open_graph_editor"))) {
            if (editorOpen) com.theorem.client.ModContext.INSTANCE.nodeEditorWindow.close();
            else com.theorem.client.ModContext.INSTANCE.nodeEditorWindow.open();
        }
    }
}
