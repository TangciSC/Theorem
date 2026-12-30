package com.morescript.tools.assemblage;

import java.io.InputStream;
import net.minecraft.world.InteractionResult;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.github.quickhull3d.Point3d;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.blueprint.Blueprint;
import com.moulberry.axiom.blueprint.BlueprintIo;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.tools.Tool;
import com.morescript.i18n.I18n;
import com.morescript.ui.ImGuiSafe;
import com.morescript.tools.assemblage.ConnectRules.CNode;
import com.morescript.tools.assemblage.ConnectRules.CType;
import com.morescript.tools.assemblage.ConnectRules.F;
import com.morescript.tools.assemblage.brush.NodeGraphBrush;
import com.morescript.tools.nodegraph.RuleGraphModel;
import com.morescript.tools.nodegraph.RuleGraphProps;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleGraph;
import com.morescript.tools.shared.WireframeUtils;
import com.morescript.tools.assemblage.AssemblageNode.NodeType;
import com.morescript.tools.nodegraph.NodeEditorWindow;

import imgui.moulberry92.ImGui;
import imgui.moulberry92.type.ImString;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

/**
 * 组合装配 (Assemblage) 工具本体 —— 世界投影渲染与交互。
 *
 * 蓝图配置(蓝图库/装配方案/节点定义)已迁移至 MoreScript 菜单 →「程序化蓝图」窗口
 * (见 AssemblageWindow)。本工具负责:
 *  - 世界内实心投影渲染已加载的蓝图
 *  - 右键点击蓝图面添加/删除交互面节点, R 键旋转单向节点箭头
 *  - 节点与方案数据与 AssemblageWindow 共享(全部 static 状态)
 * 下一期将基于交互面实现程序化放置。
 */
public class Assemblage implements Tool {

    private static final ExecutorService LOADER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MoreScript-Assemblage");
        t.setDaemon(true);
        return t;
    });
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final char iconChar;
    private static final Quaternionf IDENTITY_QUAT = new Quaternionf();

    final List<Path> blueprintFiles = new ArrayList<>();
    final List<Path> schemeFiles = new ArrayList<>();
    boolean listInitialized = false;

    volatile Blueprint currentBlueprint;
    volatile String currentFileName;
    private volatile Vec3 anchorPos;
    volatile boolean loading = false;
    volatile String statusKey;
    volatile Object statusArg;

    // ---- 装配方案 ----
    volatile Path currentDataFile;   // 节点数据保存目标(方案文件或蓝图同名 json)
    volatile String currentSchemeName;
    final ImString schemeNameBuf = new ImString(64);

    // ---- 交互面节点系统 ----
    final List<AssemblageNode> nodes = new ArrayList<>();
    NodeType currentType = NodeType.UNDIRECTED;
    int nextNodeId = 1;
    /** 节点选取面板中选中的节点 id(-1 = 无)。R 键旋转优先作用于该节点。 */
    int selectedNodeId = -1;

    volatile RuleGraphModel.RuleGraph comboRule;

    volatile String comboRuleName;

    // ---- 节点图世界笔刷(节点图 brush_output → Assemblage 内嵌正式输出) ----
    /** 内嵌节点图笔刷组件: 图绑定/模式/笔画/预览/提交。 */
    private final NodeGraphBrush nodeGraphBrush = new NodeGraphBrush();

    // 每帧命中结果(渲染高亮用)
    BlockPos hitLocalPos;
    Direction hitFace;

    public Assemblage(char iconChar) {
        this.iconChar = iconChar;
    }

    @Override public String name() { return I18n.get("tool.assemblage.name"); }
    @Override public char iconChar() { return this.iconChar; }
    @Override public String keybindId() { return null; }
    @Override public int defaultKeybind() { return 0; }
    @Override public EnumSet<AxiomPermission> requiredPermissions() { return EnumSet.of(AxiomPermission.TOOL); }
    @Override public void writeSettings(CompoundTag tag) {
        nodeGraphBrush.writeSettings(tag);
    }
    @Override public void loadSettings(CompoundTag tag) {
        nodeGraphBrush.loadSettings(tag);
    }

    @Override
    public void displayImguiOptions() {
        // 世界操作主区: 面板开关 + 装配执行
        ImGuiSafe.text(I18n.get("tool.assemblage.name"));
        ImGui.separator();
        boolean win = com.morescript.client.ModContext.INSTANCE.assemblageWindow.isOpen();
        if (ImGui.button(win ? I18n.get("tool.assemblage.close_window") : I18n.get("tool.assemblage.open_window"))) {
            if (win) {
                com.morescript.client.ModContext.INSTANCE.assemblageWindow.close();
            } else {
                com.morescript.client.ModContext.INSTANCE.assemblageWindow.open();
            }
        }
        ImGui.sameLine();
        boolean nwin = com.morescript.client.ModContext.INSTANCE.nodeEditorWindow.isOpen();
        if (ImGui.button(nwin ? I18n.get("tool.assemblage.close_graph_editor") : I18n.get("tool.assemblage.open_graph_editor"))) {
            if (nwin) {
                com.morescript.client.ModContext.INSTANCE.nodeEditorWindow.close();
            } else {
                com.morescript.client.ModContext.INSTANCE.nodeEditorWindow.open();
            }
        }
        if (win) {
            if (currentBlueprint != null) {
                ImGuiSafe.textDisabled(I18n.get("tool.assemblage.status_loaded",
                    currentFileName != null ? currentFileName : "?", nodes.size()));
            } else {
                ImGuiSafe.textDisabled(I18n.get("tool.assemblage.node_no_blueprint"));
            }
        }

        renderBrushPanel();

    }

    // ------------------------------------------------------------------
    // 笔刷输出(节点图 brush_output → 组合装配内嵌放置)
    // ------------------------------------------------------------------

    /**
     * 节点图世界笔刷面板区块(Assemblage 内嵌):
     * 图源/节点/输出模式/密度参数/BrushWidget 均由 NodeGraphBrush.renderPanel 提供。
     */
    private void renderBrushPanel() {
        ImGui.separator();
        if (!ImGui.collapsingHeader(I18n.get("tool.assemblage.brush_section"))) return;
        nodeGraphBrush.renderPanel();
    }

    // ------------------------------------------------------------------
    // 路径与持久化
    // ------------------------------------------------------------------

    private Path blueprintsDir() {
        return Minecraft.getInstance().gameDirectory.toPath()
            .resolve("config").resolve("axiom").resolve("blueprints");
    }

    /**
     * 装配定义目录：{@code config/morescript/assets/assemblage/}。
     *
     * <p>归入 {@code assets/} 是因为它是**用户资产**（装配实例定义，每个指向一份 Axiom 蓝图），
     * 与配置、缓存分开便于备份与迁移。
     */
    private Path schemesDir() {
        return Minecraft.getInstance().gameDirectory.toPath()
            .resolve("config").resolve("morescript").resolve("assets").resolve("assemblage");
    }

    String baseName(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".bp")) return fileName.substring(0, fileName.length() - 3);
        if (lower.endsWith(".json")) return fileName.substring(0, fileName.length() - 5);
        return fileName;
    }

    private Path blueprintJsonPath(String fileName) {
        return schemesDir().resolve(baseName(fileName) + ".json");
    }

    private boolean writeJson(Path file, JsonObject root) {
        try {
            Files.createDirectories(file.getParent());
            try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                GSON.toJson(root, w);
            }
            return true;
        } catch (Exception e) {
            System.err.println("[MoreScript] Failed to write " + file + ": " + e.getMessage());
            return false;
        }
    }

    JsonObject readJson(Path file) {
        try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            return GSON.fromJson(r, JsonObject.class);
        } catch (Exception e) {
            return null;
        }
    }

    private JsonObject buildSchemeJson(String name) {
        JsonObject root = new JsonObject();
        root.addProperty("name", name);
        root.addProperty("blueprint", currentFileName);
        // 基准点: 编辑缓冲(缺省 = 蓝图范围的 min 角, applyLoaded 时初始化)
        JsonArray origin = new JsonArray();
        origin.add(editOrigin[0]); origin.add(editOrigin[1]); origin.add(editOrigin[2]);
        root.add("origin", origin);
        JsonArray arr = new JsonArray();
        for (AssemblageNode n : nodes) {
            JsonObject o = new JsonObject();
            o.addProperty("id", n.id());
            JsonArray pos = new JsonArray();
            pos.add(n.x()); pos.add(n.y()); pos.add(n.z());
            o.add("pos", pos);
            o.addProperty("face", n.face().name());
            o.addProperty("type", n.type().name());
            o.addProperty("rot", n.rotation());
            arr.add(o);
        }
        root.add("nodes", arr);
        return root;
    }

    private List<AssemblageNode> parseNodes(JsonArray arr) {
        List<AssemblageNode> list = new ArrayList<>();
        if (arr == null) return list;
        for (JsonElement e : arr) {
            try {
                JsonObject o = e.getAsJsonObject();
                JsonArray pos = o.getAsJsonArray("pos");
                if (pos == null || pos.size() < 3) {
                    System.err.println("[MoreScript] parseNodes: entry missing pos: " + o);
                    continue;
                }
                String faceName = o.has("face") ? o.get("face").getAsString() : "";
                Direction face = Direction.byName(faceName);
                if (face == null) {
                    // 双保险: 枚举名直查(byName 的任何意外行为都可绕过)
                    try { face = Direction.valueOf(faceName); } catch (Exception ignored) { face = null; }
                }
                if (face == null) {
                    System.err.println("[MoreScript] parseNodes: unknown face '" + faceName + "' in " + o);
                    continue;
                }
                String typeName = o.has("type") ? o.get("type").getAsString() : "";
                NodeType type;
                try {
                    type = NodeType.valueOf(typeName);
                } catch (Exception ex) {
                    System.err.println("[MoreScript] parseNodes: bad type '" + typeName + "', defaulting to UNDIRECTED");
                    type = NodeType.UNDIRECTED;
                }
                int id = o.has("id") ? o.get("id").getAsInt() : 1;
                int rot = o.has("rot") ? o.get("rot").getAsInt() : 0;
                AssemblageNode n = new AssemblageNode(id,
                    pos.get(0).getAsInt(), pos.get(1).getAsInt(), pos.get(2).getAsInt(),
                    face, type, rot);
                list.add(n);
            } catch (Exception ex) {
                System.err.println("[MoreScript] parseNodes: entry failed: " + ex);
            }
        }
        return list;
    }

    /** 自动保存当前节点到当前数据文件。 */
    void saveNodes() {
        Path file = currentDataFile;
        if (file == null) {
            System.err.println("[MoreScript] saveNodes: currentDataFile is null, node not persisted");
            return;
        }
        String name = currentSchemeName != null ? currentSchemeName : baseName(currentFileName);
        if (!writeJson(file, buildSchemeJson(name))) {
            statusKey = "tool.assemblage.failed";
            statusArg = name;
        }
    }

    private void loadNodes() {
        nodes.clear();
        nextNodeId = 1;
        Path file = currentDataFile;
        if (file == null || !Files.isRegularFile(file)) return;
        JsonObject root = readJson(file);
        if (root == null) return;
        JsonArray arr = root.getAsJsonArray("nodes");
        List<AssemblageNode> parsed = parseNodes(arr);
        if (arr != null && !arr.isEmpty() && parsed.isEmpty()) {
            // nodes 数组存在但全部解析失败: 提示用户检查 JSON 格式(避免静默丢失节点)
            statusKey = "tool.assemblage.nodes_failed";
            statusArg = baseName(file.getFileName().toString());
        }
        applyNodeList(parsed);
    }

    private void applyNodeList(List<AssemblageNode> list) {
        nodes.clear();
        nodes.addAll(list);
        selectedNodeId = -1;
        int maxId = 0;
        for (AssemblageNode n : nodes) {
            if (n.id() > maxId) maxId = n.id();
        }
        nextNodeId = maxId + 1;
    }

    // ------------------------------------------------------------------
    // 列表
    // ------------------------------------------------------------------

    public void refreshList() {
        blueprintFiles.clear();
        Path dir = blueprintsDir();
        try {
            if (Files.isDirectory(dir)) {
                try (var stream = Files.list(dir)) {
                    stream.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".bp"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .forEach(blueprintFiles::add);
                }
            }
        } catch (Exception ignored) {
            // 目录不可读时保持空列表
        }
    }

    public void refreshSchemes() {
        schemeFiles.clear();
        Path dir = schemesDir();
        try {
            if (Files.isDirectory(dir)) {
                try (var stream = Files.list(dir)) {
                    stream.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json"))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .forEach(schemeFiles::add);
                }
            }
        } catch (Exception ignored) {
            // 目录不可读时保持空列表
        }
    }

    // ------------------------------------------------------------------
    // 装配方案操作
    // ------------------------------------------------------------------

    /** 用输入框名称保存当前蓝图+节点为方案, 并切换当前数据文件。 */
    void saveSchemeAsInput() {
        if (currentBlueprint == null || currentFileName == null) return;
        String name = schemeNameBuf.get().trim();
        if (name.isEmpty()) name = baseName(currentFileName);
        name = baseName(name);   // 防御: 输入框手输 "a.json" 时去掉后缀, 避免 a.json.json
        Path file = schemesDir().resolve(name + ".json");
        if (!writeJson(file, buildSchemeJson(name))) {
            statusKey = "tool.assemblage.failed";
            statusArg = name;
            return;
        }
        currentDataFile = file;
        currentSchemeName = name;
        refreshSchemes();
        com.morescript.client.ModContext.INSTANCE.assemblageWindow.notifySchemeSaved(name, nodes.size());
        statusKey = "tool.assemblage.scheme_saved";
        statusArg = name;
    }

    void loadScheme(Path file, String schemeName) {
        if (loading) return;
        loading = true;
        statusKey = "tool.assemblage.loading";
        statusArg = schemeName;
        LOADER.submit(() -> {
            try {
                JsonObject root = readJson(file);
                if (root == null) throw new RuntimeException("invalid scheme file");
                String bpName = root.getAsJsonPrimitive("blueprint").getAsString();
                List<AssemblageNode> parsed = parseNodes(root.getAsJsonArray("nodes"));
                Path bpFile = blueprintsDir().resolve(bpName);
                if (!Files.isRegularFile(bpFile)) {
                    throw new RuntimeException("blueprint not found: " + bpName);
                }
                try (InputStream in = Files.newInputStream(bpFile)) {
                    Blueprint bp = BlueprintIo.readBlueprint(in);
                    final Blueprint fbp = bp;
                    Minecraft.getInstance().execute(() ->
                        applyLoaded(fbp, bpName, file, schemeName, parsed));
                }
            } catch (Exception e) {
                loading = false;
                statusKey = "tool.assemblage.scheme_failed";
                statusArg = (e.getMessage() != null && !e.getMessage().isEmpty()) ? e.getMessage() : schemeName;
            }
        });
    }

    /** 保存基准点: 把编辑缓冲写入当前数据文件(含节点, 原子覆盖)。 */
    void saveSchemeOrigin() {
        if (currentDataFile == null) return;
        String name = currentSchemeName != null ? currentSchemeName : baseName(currentFileName);
        if (writeJson(currentDataFile, buildSchemeJson(name))) {
            statusKey = "tool.assemblage.scheme_saved";
            statusArg = name;
        }
    }

    /** 重置基准点为蓝图 min 角。 */
    void resetOriginToDefault() {
        defaultOrigin();
        saveSchemeOrigin();
    }

    private void defaultOrigin() {
        if (currentBlueprint != null) {
            BlockPos min = currentBlueprint.blockRegion().min();
            editOrigin[0] = min.getX(); editOrigin[1] = min.getY(); editOrigin[2] = min.getZ();
        } else {
            editOrigin[0] = 0; editOrigin[1] = 0; editOrigin[2] = 0;
        }
    }

    void deleteScheme(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (Exception ignored) {}
        if (file.equals(currentDataFile)) {
            currentDataFile = currentFileName != null ? blueprintJsonPath(currentFileName) : null;
            currentSchemeName = null;
        }
        refreshSchemes();
    }

    // ------------------------------------------------------------------
    // 蓝图加载
    // ------------------------------------------------------------------

    void loadBlueprint(Path file, String fileName) {
        if (loading) return;
        loading = true;
        statusKey = "tool.assemblage.loading";
        statusArg = fileName;
        LOADER.submit(() -> {
            Blueprint loaded = null;
            try (InputStream in = Files.newInputStream(file)) {
                loaded = BlueprintIo.readBlueprint(in);
            } catch (Exception e) {
                String msg = e.getMessage();
                loading = false;
                statusKey = "tool.assemblage.failed";
                statusArg = (msg != null && !msg.isEmpty()) ? msg : fileName;
                return;
            }
            final Blueprint bp = loaded;
            Minecraft.getInstance().execute(() ->
                applyLoaded(bp, fileName, blueprintJsonPath(fileName), null, null));
        });
    }

    /** 应用已加载的蓝图(主线程)。preloaded 非空时直接使用该节点列表, 否则从数据文件读取。 */
    private void applyLoaded(Blueprint bp, String fileName, Path dataFile, String schemeName,
                                    List<AssemblageNode> preloaded) {
        Blueprint old = currentBlueprint;
        currentBlueprint = bp;
        currentFileName = fileName;
        currentDataFile = dataFile;
        currentSchemeName = schemeName;
        // 基准点: 方案 JSON 的 origin(无则默认蓝图 min 角)
        if (dataFile != null && Files.isRegularFile(dataFile)) {
            JsonObject root = readJson(dataFile);
            // 基准点(origin)读取: schemeOrigin 已随装配区注释, 待②蓝图库基准点功能重做
            defaultOrigin();
        } else {
            defaultOrigin();
        }
        // 静态锚点: 蓝图中心对齐加载时玩家脚下位置
        anchorPos = playerFootPos();
        loading = false;
        statusKey = "tool.assemblage.loaded";
        statusArg = null;
        if (preloaded != null) {
            applyNodeList(preloaded);
        } else {
            loadNodes();
        }
        schemeNameBuf.set(schemeName != null ? schemeName : baseName(fileName));
        if (old != null) old.close();
    }

    void unload() {
        Blueprint old = currentBlueprint;
        currentBlueprint = null;
        currentFileName = null;
        anchorPos = null;
        currentDataFile = null;
        currentSchemeName = null;
        loading = false;
        statusKey = null;
        statusArg = null;
        nodes.clear();
        nextNodeId = 1;
        selectedNodeId = -1;
        hitLocalPos = null;
        hitFace = null;
        if (old != null) old.close();
    }

    private Vec3 playerFootPos() {
        var player = Minecraft.getInstance().player;
        if (player == null) return Vec3.ZERO;
        var pos = player.blockPosition();
        // 块中心锚定: renderPos = anchor - ofCenter(center) 后为整数, 投影与拼接同网格
        return new Vec3(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
    }

    // ==================================================================
    // 组合会话(双蓝图拼接)
    // ==================================================================

    /** 适配: AssemblageNode -> 轻量 CNode(纯逻辑求值用)。 */
    ConnectRules.CNode toCNode(AssemblageNode n) {
        return new ConnectRules.CNode(n.id(), n.x(), n.y(), n.z(),
            ConnectRules.F.valueOf(n.face().name()),
            n.type() == NodeType.ONE_WAY ? ConnectRules.CType.ONE_WAY : ConnectRules.CType.UNDIRECTED,
            n.rotation());
    }

    List<ConnectRules.CNode> toCNodes(List<AssemblageNode> list) {
        List<ConnectRules.CNode> out = new ArrayList<>();
        for (AssemblageNode n : list) out.add(toCNode(n));
        return out;
    }

    /**
     * 加载规则（**节点编辑器**保存的 JSON）。
     *
     * <p>路径与 {@code NodeGraphPersistence.rulesDir()} 保持一致（都指向 {@code nodegraph/}）——
     * 这两个地方必须同步，否则会出现"节点图编辑器能存、装配读不到"。
     * 原先它们共用一个 {@code assemblage/rules/}，如今节点图已独立。
     */
    void loadComboRule(String name) {
        // 切换节点图: 清空旧装配结果(装配执行已注释保留)
        try {
            Path file = Minecraft.getInstance().gameDirectory.toPath()
                .resolve("config").resolve("morescript").resolve("nodegraph")
                .resolve(name + ".json");
            if (!Files.isRegularFile(file)) {
                comboRule = null;
                comboRuleName = null;
                return;
            }
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                comboRule = GSON.fromJson(r, RuleGraphModel.RuleGraph.class);
                if (comboRule != null) RuleGraphProps.normalizeGraph(comboRule);
                comboRuleName = name;
            }
        } catch (Exception e) {
            System.err.println("[MoreScript] 规则加载失败: " + e.getMessage());
            comboRule = null;
            comboRuleName = null;
        }
    }

    /*
     * 装配执行区 —— 注释保留(新定位: 节点图 = 综合编辑器, 蓝图仅其一功能;
     * 原内容: assembleValid/assembleReason/assemblePart/assemblePreviews/
     * AssemblePreview/peekNodes/schemeOrigin/loadPart/runAssemble/regionCache/
     * rebuildPreviews/probeWorld —— 装配拼接语义, 待新节点需求重设计。
     * 旧实现见 backup/ 快照。
     */
    /** 基准点编辑缓冲(当前方案, 随方案 JSON 的 origin 字段持久化)。 */
    final int[] editOrigin = { 0, 0, 0 };

    /** 装配基准点(部件基准系, 第一个蓝图 origin 变换后)与放置模式。 */
    /*
     * 装配状态与放置交互 —— 注释保留(assembleOrigin/assemblePlaceMode/
     * assembleBrushing/lastBrushPos/currentPlaceBase/placeAssembleAt/
     * placeAssemble/tickBrush/anchorInt/clearAssemble/clearCombo ——
     * 待新节点需求重设计。旧实现见 backup/ 快照。
     */
    private void addNode(BlockPos local, Direction face, NodeType type) {
        nodes.add(new AssemblageNode(nextNodeId++, local.getX(), local.getY(), local.getZ(), face, type));
        saveNodes();
    }

    void removeNode(AssemblageNode node) {
        nodes.remove(node);
        if (selectedNodeId == node.id()) selectedNodeId = -1;
        saveNodes();
    }

    void rotateNode(AssemblageNode node, int dir) {
        int rot = ((node.rotation() + dir) % 4 + 4) % 4;
        AssemblageNode updated = new AssemblageNode(node.id(), node.x(), node.y(), node.z(), node.face(), node.type(), rot);
        int idx = nodes.indexOf(node);
        if (idx >= 0) {
            nodes.set(idx, updated);
            saveNodes();
        }
    }

    private AssemblageNode findNode(BlockPos local, Direction face) {
        for (AssemblageNode n : nodes) {
            if (n.x() == local.getX() && n.y() == local.getY() && n.z() == local.getZ() && n.face() == face) {
                return n;
            }
        }
        return null;
    }

    /** 节点选取面板中选中的节点(可能为 null)。 */
    AssemblageNode selectedNode() {
        if (selectedNodeId < 0) return null;
        for (AssemblageNode n : nodes) {
            if (n.id() == selectedNodeId) return n;
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 射线-DDA: 命中蓝图投影中的方块面(整立方体处理)
    // ------------------------------------------------------------------

    private static final double DDA_EPS = 1e-8;

    /** 返回 [本地BlockPos, 进入面Direction]; 未命中返回 null。 */
    private Object[] raycastBlueprint(ChunkedBlockRegion region, Vec3 renderPos) {
        var camera = Minecraft.getInstance().gameRenderer.mainCamera();
        Vec3 start = camera.position();
        Vec3 dir = Tool.getLookDirection();
        if (dir == null) return null;

        // 转换到蓝图本地空间
        double sx = start.x - renderPos.x;
        double sy = start.y - renderPos.y;
        double sz = start.z - renderPos.z;
        double dx = dir.x, dy = dir.y, dz = dir.z;

        BlockPos min = region.min(), max = region.max();
        double ax = min.getX(), ay = min.getY(), az = min.getZ();
        double bx = max.getX() + 1.0, by = max.getY() + 1.0, bz = max.getZ() + 1.0;

        // slab 求交: 按方向直接计算近端/远端, 避免边界符号错误
        double[] near = new double[3], far = new double[3];
        Direction[] nearFace = new Direction[3];
        boolean[] ok = new boolean[3];
        // X 轴: 近端面法线 dx>0 为 -x (WEST), dx<0 为 +x (EAST)
        if (Math.abs(dx) < DDA_EPS) { ok[0] = sx >= ax && sx <= bx; near[0] = -Double.MAX_VALUE; far[0] = Double.MAX_VALUE; }
        else if (dx > 0) { near[0] = (ax - sx) / dx; nearFace[0] = Direction.WEST; far[0] = (bx - sx) / dx; ok[0] = true; }
        else { near[0] = (bx - sx) / dx; nearFace[0] = Direction.EAST; far[0] = (ax - sx) / dx; ok[0] = true; }
        // Y 轴
        if (Math.abs(dy) < DDA_EPS) { ok[1] = sy >= ay && sy <= by; near[1] = -Double.MAX_VALUE; far[1] = Double.MAX_VALUE; }
        else if (dy > 0) { near[1] = (ay - sy) / dy; nearFace[1] = Direction.DOWN; far[1] = (by - sy) / dy; ok[1] = true; }
        else { near[1] = (by - sy) / dy; nearFace[1] = Direction.UP; far[1] = (ay - sy) / dy; ok[1] = true; }
        // Z 轴
        if (Math.abs(dz) < DDA_EPS) { ok[2] = sz >= az && sz <= bz; near[2] = -Double.MAX_VALUE; far[2] = Double.MAX_VALUE; }
        else if (dz > 0) { near[2] = (az - sz) / dz; nearFace[2] = Direction.NORTH; far[2] = (bz - sz) / dz; ok[2] = true; }
        else { near[2] = (bz - sz) / dz; nearFace[2] = Direction.SOUTH; far[2] = (az - sz) / dz; ok[2] = true; }
        if (!ok[0] || !ok[1] || !ok[2]) return null;

        double tEnter = near[0], tExit = far[0];
        int enterAxis = 0;
        if (near[1] > tEnter) { tEnter = near[1]; enterAxis = 1; }
        if (near[2] > tEnter) { tEnter = near[2]; enterAxis = 2; }
        tExit = Math.min(tExit, far[1]);
        tExit = Math.min(tExit, far[2]);
        if (tEnter > tExit || tExit < 0) return null;

        // Amanatides-Woo DDA: 从进入格开始,沿射线遍历
        // 盒外进入时起点 = 进入点; 起点在盒内(或盒面)时从射线起点所在格开始
        double px, py, pz;
        if (tEnter > 0) {
            px = sx + tEnter * dx;
            py = sy + tEnter * dy;
            pz = sz + tEnter * dz;
        } else {
            px = sx;
            py = sy;
            pz = sz;
        }
        // 进入点可能精确落在格边界(整数坐标), floor 后 clamp 回盒内
        int gx = (int) Math.floor(px);
        int gy = (int) Math.floor(py);
        int gz = (int) Math.floor(pz);
        int minX = min.getX(), maxX = max.getX();
        int minY = min.getY(), maxY = max.getY();
        int minZ = min.getZ(), maxZ = max.getZ();
        gx = Math.max(minX, Math.min(maxX, gx));
        gy = Math.max(minY, Math.min(maxY, gy));
        gz = Math.max(minZ, Math.min(maxZ, gz));

        int stepX = dx > 0 ? 1 : -1, stepY = dy > 0 ? 1 : -1, stepZ = dz > 0 ? 1 : -1;
        double tDeltaX = Math.abs(dx) < DDA_EPS ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dx);
        double tDeltaY = Math.abs(dy) < DDA_EPS ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dy);
        double tDeltaZ = Math.abs(dz) < DDA_EPS ? Double.POSITIVE_INFINITY : Math.abs(1.0 / dz);
        double tMaxX = Math.abs(dx) < DDA_EPS ? Double.POSITIVE_INFINITY : (dx > 0 ? (gx + 1 - px) : (gx - px)) / dx;
        double tMaxY = Math.abs(dy) < DDA_EPS ? Double.POSITIVE_INFINITY : (dy > 0 ? (gy + 1 - py) : (gy - py)) / dy;
        double tMaxZ = Math.abs(dz) < DDA_EPS ? Double.POSITIVE_INFINITY : (dz > 0 ? (gz + 1 - pz) : (gz - pz)) / dz;

        // 迭代上限: 区域对角格数 + 余量
        int maxSteps = (maxX - minX + maxY - minY + maxZ - minZ) * 2 + 32;
        // 进入面: 最近近端面的法线(盒内起点同样成立)
        Direction face = nearFace[enterAxis];

        BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
        for (int i = 0; i < maxSteps; i++) {
            if (gx < minX || gx > maxX || gy < minY || gy > maxY || gz < minZ || gz > maxZ) {
                break;
            }
            probe.set(gx, gy, gz);
            BlockState state = region.getBlockState(probe);
            if (!state.isAir()) {
                return new Object[]{ new BlockPos(gx, gy, gz), face };
            }
            if (tMaxX < tMaxY && tMaxX < tMaxZ) {
                gx += stepX;
                face = stepX > 0 ? Direction.WEST : Direction.EAST;
                tMaxX += tDeltaX;
            } else if (tMaxY < tMaxZ) {
                gy += stepY;
                face = stepY > 0 ? Direction.DOWN : Direction.UP;
                tMaxY += tDeltaY;
            } else {
                gz += stepZ;
                face = stepZ > 0 ? Direction.NORTH : Direction.SOUTH;
                tMaxZ += tDeltaZ;
            }
            if (tMaxX > tExit && tMaxY > tExit && tMaxZ > tExit) break;
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 渲染
    // ------------------------------------------------------------------

    @Override
    public void render(AxiomWorldRenderContext ctx) {
        renderWorld(ctx);
    }

    /** 世界投影渲染(工具激活与窗口模式共用入口)。 */
    public void renderWorld(AxiomWorldRenderContext ctx) {
        Blueprint bp = currentBlueprint;
        Vec3 anchor = anchorPos;
        hitLocalPos = null;
        hitFace = null;
        if (bp != null && anchor != null) {
            var region = bp.blockRegion();
            Vec3 renderPos = anchor.subtract(Vec3.atCenterOf(region.getCenter()));
            // 实心渲染: alpha 1.0 / 1.0, 单位旋转
            region.render(ctx, renderPos, IDENTITY_QUAT, 1.0f, 1.0f);

            Object[] hit = raycastBlueprint(region, renderPos);
            if (hit != null) {
                hitLocalPos = (BlockPos) hit[0];
                hitFace = (Direction) hit[1];
            }
            renderHitHighlight(ctx, renderPos);
            renderNodes(ctx, renderPos);
        }
        var hitBlock = Tool.raycastBlock();
        if (hitBlock != null) Tool.renderRaycastOverlay(ctx, hitBlock);
        // 节点图世界笔刷: 启用时渲染命中预览; 绘制中驱动路径/求值/脉冲区域预览
        nodeGraphBrush.render(ctx);
    }

    /** 命中预览: 被瞄准方块面的黄色高亮框。 */
    private void renderHitHighlight(AxiomWorldRenderContext ctx, Vec3 renderPos) {
        if (hitLocalPos == null || hitFace == null) return;
        WireBatch batch = new WireBatch(1.0f, 1.0f, 0.3f, 3.0f);
        appendFaceBox(batch, renderPos, hitLocalPos, hitFace, 0.5);
        flushBatch(ctx, batch);
    }

    /** 节点标记: 面中心小面框 + 方向短线。无向=沿法线短针; 单向=面内箭头(可旋转)。 */
    private void renderNodes(AxiomWorldRenderContext ctx, Vec3 renderPos) {
        // 按 (颜色, 线宽) 合并批次：节点再多也只产生 2 次线框绘制（蓝/绿各一批），
        // 而不是旧实现“每个节点 2 次 draw”（2N 次 = 2N 组 GL 缓冲/帧）。
        Map<Long, WireBatch> batches = new LinkedHashMap<>();
        for (AssemblageNode n : nodes) {
            BlockPos local = new BlockPos(n.x(), n.y(), n.z());
            float r, g, b;
            if (n.type() == NodeType.UNDIRECTED) {
                r = 0.3f; g = 0.6f; b = 1.0f;      // 无向: 蓝
            } else {
                r = 0.3f; g = 1.0f; b = 0.4f;      // 单向: 绿
            }
            WireBatch batch = batches.computeIfAbsent(batchKey(r, g, b, 2.5f), k -> new WireBatch(r, g, b, 2.5f));
            appendFaceBox(batch, renderPos, local, n.face(), 0.15);
            // 方向短线
            Vec3 center = faceCenterWorld(renderPos, local, n.face());
            Vec3 dir;
            if (n.type() == NodeType.ONE_WAY) {
                // 箭头: 面内基准切向量绕面法线旋转 rotation*90°
                Vec3 normal = n.face().getUnitVec3();
                dir = rotateAroundAxis(baseTangent(normal), normal, n.rotation() * Math.PI / 2.0);
            } else {
                dir = n.face().getUnitVec3();
            }
            double len = n.type() == NodeType.ONE_WAY ? 0.45 : 0.25;
            batch.line(center, center.add(dir.scale(len)));
        }
        for (WireBatch batch : batches.values()) {
            flushBatch(ctx, batch);
        }
    }

    /** 一批同色同线宽的线框几何：先收集、最后一次性提交，减少 draw/缓冲数量。 */
    private static final class WireBatch {
        final float r, g, b, width;
        final List<Point3d> verts = new ArrayList<>();
        final Set<Long> edges = new HashSet<>();

        WireBatch(float r, float g, float b, float width) {
            this.r = r; this.g = g; this.b = b; this.width = width;
        }

        void line(Vec3 from, Vec3 to) {
            int i = verts.size();
            verts.add(new Point3d(from.x, from.y, from.z));
            verts.add(new Point3d(to.x, to.y, to.z));
            edges.add(WireframeUtils.encodeEdge(i, i + 1));
        }
    }

    private static long batchKey(float r, float g, float b, float width) {
        long ri = Math.round(r * 255f);
        long gi = Math.round(g * 255f);
        long bi = Math.round(b * 255f);
        long wi = Math.round(width * 100f);
        return (ri << 40) | (gi << 32) | (bi << 24) | wi;
    }

    private void flushBatch(AxiomWorldRenderContext ctx, WireBatch batch) {
        if (batch.edges.isEmpty()) return;
        WireframeUtils.renderThickEdges(ctx, batch.verts.toArray(new Point3d[0]), batch.edges,
            batch.r, batch.g, batch.b, batch.r, batch.g, batch.b, 0.6f, batch.width);
    }

    /** 在指定方块面上画一个以面中心为中心、半尺寸为 halfSize 的方框(4 条边)，追加到批次。 */
    private void appendFaceBox(WireBatch batch, Vec3 renderPos, BlockPos local, Direction face, double halfSize) {
        Vec3 c = faceCenterWorld(renderPos, local, face);
        Vec3 u, v;
        switch (face) {
            case UP, DOWN -> { u = new Vec3(1, 0, 0); v = new Vec3(0, 0, 1); }
            case NORTH, SOUTH -> { u = new Vec3(1, 0, 0); v = new Vec3(0, 1, 0); }
            default -> { u = new Vec3(0, 1, 0); v = new Vec3(0, 0, 1); } // WEST/EAST
        }
        Vec3 p0 = c.subtract(u.scale(halfSize)).subtract(v.scale(halfSize));
        Vec3 p1 = c.add(u.scale(halfSize)).subtract(v.scale(halfSize));
        Vec3 p2 = c.add(u.scale(halfSize)).add(v.scale(halfSize));
        Vec3 p3 = c.subtract(u.scale(halfSize)).add(v.scale(halfSize));
        batch.line(p0, p1);
        batch.line(p1, p2);
        batch.line(p2, p3);
        batch.line(p3, p0);
    }

    /** 蓝图本地方块面的世界坐标(面中心)。 */
    private Vec3 faceCenterWorld(Vec3 renderPos, BlockPos local, Direction face) {
        return renderPos
            .add(local.getX() + 0.5, local.getY() + 0.5, local.getZ() + 0.5)
            .add(face.getUnitVec3().scale(0.5));
    }

    /** 面内基准切向量(与法线正交, 确定性选择)。 */
    private Vec3 baseTangent(Vec3 normal) {
        Vec3 axis = Math.abs(normal.x) < 0.9 ? new Vec3(1, 0, 0) : new Vec3(0, 0, 1);
        return axis.subtract(normal.scale(axis.dot(normal))).normalize();
    }

    /** Rodrigues 旋转: 向量 v 绕单位轴 k 旋转 theta(v 与 k 正交)。 */
    private Vec3 rotateAroundAxis(Vec3 v, Vec3 k, double theta) {
        double cos = Math.cos(theta), sin = Math.sin(theta);
        return v.scale(cos).add(k.cross(v).scale(sin));
    }

    private Point3d toPoint3d(Vec3 v) {
        return new Point3d(v.x, v.y, v.z);
    }

    // ------------------------------------------------------------------
    // 交互
    // ------------------------------------------------------------------

    @Override
    public UserAction.ActionResult callAction(UserAction action, Object data) {
        // 滚轮：鼠标被节点图窗口"盖住"时，把这次滚轮摘出来（返回 USED_STOP 阻止 Axiom 缩放视野）。
        //
        // 【为什么这里不再调用缩放】画布自己的缩放由 NodeEditorWindow 直接读 ImGui 滚轮完成。
        // 走这条转发链路有两个毛病：① 它要求本工具处于激活态、还要经过工具分发，
        // 实测窗口内滚轮完全不生效；② 一旦链路通了，又会和 ImGui 的读数叠加成双重缩放。
        // 所以这里只负责"消费事件"，缩放统一由窗口那边做。
        if (action == UserAction.SCROLL && data instanceof UserAction.ScrollAmount sa) {
            if (sa.scrollY() != 0
                && com.morescript.client.ModContext.INSTANCE.nodeEditorWindow.consumesScroll()) {
                return UserAction.ActionResult.USED_STOP;
            }
            return UserAction.ActionResult.NOT_HANDLED;
        }
        // 节点图世界笔刷: 启用时右键开始一笔, ENTER 单次放置, ESC 取消当前笔
        if (nodeGraphBrush.enabled() && action == UserAction.RIGHT_MOUSE) {
            nodeGraphBrush.onRightClick();
            return UserAction.ActionResult.USED_STOP;
        }
        if (nodeGraphBrush.enabled() && action == UserAction.ENTER) {
            nodeGraphBrush.placeOnce();
            return UserAction.ActionResult.USED_STOP;
        }
        if (nodeGraphBrush.enabled() && action == UserAction.ESCAPE) {
            nodeGraphBrush.cancelStroke();
        }
        if (currentBlueprint == null || anchorPos == null) return UserAction.ActionResult.NOT_HANDLED;
        switch (action) {
            case RIGHT_MOUSE -> {
                // 右键: 命中空白面按当前类型添加节点; 命中已有节点则删除(toggle)
                if (hitLocalPos == null || hitFace == null) return UserAction.ActionResult.NOT_HANDLED;
                AssemblageNode existing = findNode(hitLocalPos, hitFace);
                if (existing != null) {
                    removeNode(existing);
                } else {
                    addNode(hitLocalPos, hitFace, currentType);
                }
                return UserAction.ActionResult.USED_STOP;
            }
            case LEFT_MOUSE -> {
                // 左键保留给 Axiom 的视角操作, 不拦截
                return UserAction.ActionResult.NOT_HANDLED;
            }
            case ROTATE_PLACEMENT -> {
                // 节点编辑器打开时 R 键归编辑器(与 Delete/撤销对称)
                if (com.morescript.client.ModContext.INSTANCE.nodeEditorWindow.isOpen()) return UserAction.ActionResult.NOT_HANDLED;
                // R 键: 优先旋转选取面板中选中的单向节点, 否则旋转瞄准的节点
                AssemblageNode n = selectedNode();
                if (n == null) n = hitNode();
                if (n != null && n.type() == NodeType.ONE_WAY) {
                    rotateNode(n, 1);
                    return UserAction.ActionResult.USED_STOP;
                }
                return UserAction.ActionResult.NOT_HANDLED;
            }
            case SAVE -> {
                // Ctrl+S: 保存为方案(节点编辑器打开时归编辑器所有)
                if (com.morescript.client.ModContext.INSTANCE.nodeEditorWindow.isOpen()) return UserAction.ActionResult.NOT_HANDLED;
                if (currentBlueprint != null) {
                    saveSchemeAsInput();
                    return UserAction.ActionResult.USED_STOP;
                }
                return UserAction.ActionResult.NOT_HANDLED;
            }
            case UNDO, DELETE -> {
                // 节点编辑器打开时撤销/删除键归编辑器, 避免误删世界节点
                if (com.morescript.client.ModContext.INSTANCE.nodeEditorWindow.isOpen()) return UserAction.ActionResult.NOT_HANDLED;
                if (!nodes.isEmpty()) {
                    removeNode(nodes.get(nodes.size() - 1));
                    return UserAction.ActionResult.USED_STOP;
                }
                return UserAction.ActionResult.NOT_HANDLED;
            }
            default -> { return UserAction.ActionResult.NOT_HANDLED; }
        }
    }

    /** 当前瞄准位置上的节点(可能为 null)。 */
    private AssemblageNode hitNode() {
        if (hitLocalPos == null || hitFace == null) return null;
        return findNode(hitLocalPos, hitFace);
    }

    // ---- Axiom 调整模式(笔刷启用时滚轮调半径, PainterTool 同款转发 BrushWidget) ----

    @Override
    public boolean initiateAdjustment() {
        return nodeGraphBrush.initiateAdjustment();
    }

    @Override
    public net.minecraft.world.phys.Vec2 renderAdjustment(float deltaX, float deltaY, net.minecraft.world.phys.Vec2 vec2f) {
        return nodeGraphBrush.renderAdjustment(deltaX, deltaY, vec2f);
    }

    @Override
    public void toolDeselected() {
        nodeGraphBrush.cancelStroke();
        unload();
    }

    @Override public void reset() {
        nodeGraphBrush.cancelStroke();
    }
}
