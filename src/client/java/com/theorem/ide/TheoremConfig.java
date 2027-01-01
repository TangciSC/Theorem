package com.theorem.ide;

import com.theorem.api.color.ColorUtil;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.annotations.SerializedName;
import imgui.moulberry92.flag.ImGuiKey;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Theorem 配置存储:全部配置字段 + JSON 持久化。
 * 设置窗口 UI 在 ConfigScreen,彩虹色数学在 ColorUtil。
 */
public class TheoremConfig {

    private static final Path CONFIG_FILE = resolveConfigFile();

    /**
     * 定位配置文件。正常游戏走 Fabric 的 config 目录；纯 Java 探针/离线工具里
     * FabricLoader 未初始化（configDir 可能为 null）时退到工作目录 ./config/theorem，
     * 让不启动游戏的建模/物理探针也能读取默认配置。
     */
    private static Path resolveConfigFile() {
        try {
            Path dir = FabricLoader.getInstance().getConfigDir();
            if (dir != null) return dir.resolve("theorem").resolve("config.json");
        } catch (Throwable ignored) {}
        return Path.of("config", "theorem", "config.json").toAbsolutePath();
    }

    private static boolean loaded;

    /**
     * 视觉主题模式。
     *
     * <p>三级而不是"开关"，因为"用哪套主题"和"作用范围"是两件事：
     * <ul>
     *   <li>{@link #THEME_FOLLOW_HOST}：完全跟随宿主 Axiom 主题，
     *       Theorem 窗口与 Axiom 其余界面统一。</li>
     *   <li>{@link #THEME_DCC_GLOBAL}：Theorem 的 DCC 主题**全局生效**，
     *       Axiom 自己的界面也一起换（用户主动选择覆盖宿主主题）。</li>
     *   <li>{@link #THEME_DCC_SCOPED}：DCC 主题只作用于 Theorem 自己的窗口，
     *       Axiom 界面保持原样（默认：两套界面各用各的，互不干扰）。</li>
     * </ul>
     *
     * <p><b>切换是热加载</b>：作用域版本每帧重施，全局版本在模式变化时立即重写，
     * 都不需要重启游戏。实现见 {@code TheoremTheme.applyGlobal()} / {@code pushScoped()}。
     */
    public static final int THEME_FOLLOW_HOST = 0;
    /** 见 {@link #THEME_FOLLOW_HOST}。 */
    public static final int THEME_DCC_GLOBAL  = 1;
    /** 见 {@link #THEME_FOLLOW_HOST}。 */
    public static final int THEME_DCC_SCOPED  = 2;

    /** 建模曲面细分模式：常规（均匀参数网格，默认）。 */
    public static final int MODELLING_SUBDIV_REGULAR = 0;
    /** 建模曲面细分模式：自适应（按曲率细分；当前用于 Bezier 预览）。 */
    public static final int MODELLING_SUBDIV_ADAPTIVE = 1;

    /**
     * 每次主题模式变化就自增。渲染入口拿它判断"要不要重新施加全局样式"。
     *
     * <p>为什么需要版本号而不是直接比较模式：全局样式是**写进 ImGui 上下文的一次性动作**，
     * 而"用户切走再切回同一个模式"也必须重新施加（中间可能被 Axiom 的样式编辑器覆盖过）。
     * 版本号能把这两种情况都覆盖住。
     */
    private static int themeVersion = 1;

    /**
     * 配置结构版本（随 {@code ConfigData} 落盘）。
     *
     * <p>v1：旧配置（无版本键，默认 0）里的 {@code thinDebugEnabled=true} 是实验期
     * 默认开启留下的值，升级时一次性强制关掉；此后用户在菜单里手动打开会写入 v1
     * 并正常保留。
     */
    private static final int CONFIG_VERSION = 1;

    private static boolean autoSaveEnabled = true;

    /**
     * 当前主题模式，取值见 {@link #THEME_FOLLOW_HOST} 三个常量。
     *
     * <p>默认 {@link #THEME_DCC_SCOPED}：Theorem 用自己的 DCC 主题，
     * 但不碰 Axiom —— 两套界面各用各的，互不干扰，这是最不容易出问题的默认值。
     */
    private static int themeMode = THEME_DCC_SCOPED;

    /**
     * 动画速度倍率。1.0 = 基准，>1 更快，<1 更慢。
     *
     * <p>作用范围是**全部界面过渡**（菜单弹出/收起、窗口淡入、面板展开折叠、
     * 分隔条与按钮的悬停反馈），由 {@code TheoremAnim.setSpeed()} 统一消费。
     * 用倍率而不是逐项配置，是为了让"手感"整体一致地变。
     */
    private static float animSpeed = 1.0f;

    /** 动画总开关。关掉等于回到 ImGui 原生的瞬变行为（无过渡）。 */
    private static boolean animEnabled = true;

    private static int autoSaveInterval = 5;
    private static float voxelEps = 0.001f;
    /**
     * 薄部位阈值（方块）：厚度**严格小于**它的部位归入「薄区域」。
     *
     * <p>实验项（配合 {@link #thinDebugEnabled}，顶部 Theorem 菜单开关）：默认 1.0，
     * 即用户定义的「<1 格」。运行时由配置页滑块调整，经
     * {@code theorem_thin_set_threshold} 推给原生侧，不参与体素化签名。
     */
    private static float thinThreshold = 1.0f;
    /**
     * 细模式（薄区域）总开关。
     *
     * <p>默认**关**：实验功能。默认开启时 47 网格基准有 10 个出现薄区域哨兵格
     * （hollow_noisy_shell 等还会破坏 hit=interior+edge 不变量），且改变变体分类；
     * 需要验收时可在顶部 Theorem 菜单里打开。关闭时不会向原生侧请求薄分区，
     * 输出与未引入细模式时逐位一致。
     */
    private static boolean thinDebugEnabled = false;
    private static float metaballThreshold = 0.001f;

    /**
     * 体素实体分类模式（默认开启）。
     *
     * <p>true = AABB 光栅化 + 泛洪 + 有符号 winding：重叠/自交模型按**并集**处理，
     * 交集处不再出现奇偶 XOR 缺口，hollow 内腔仍保持空气；
     * false = 旧射线奇偶语义（对重叠模型会挖掉交集）。
     *
     * <p>面绕序不一致的模型（部分 OBJ 导入）在有符号 winding 下会判错，
     * 可在设置窗口关闭本开关退回奇偶。
     */
    private static boolean voxelSolidMode = true;

    // ---- 深轮（r32/r64）策略：三档供用户按质量/速度取舍 ----

    /** 深轮策略 A：完整 r16→r32→r64 升级（最高保真，旧行为）。 */
    public static final int DEEP_ROUND_FULL = 0;
    /** 深轮策略 B：仅当 r32 平票集合跨变体族时才升级 r64，同族就地取最高分。 */
    public static final int DEEP_ROUND_CROSS_FAMILY = 1;
    /** 深轮策略 C：正常跑 r16→r32，但永不升级 r64（r32 平票取最高分，约省 60%）。 */
    public static final int DEEP_ROUND_NO_R64 = 3;
    /** 深轮策略 D（默认）：关闭 r32/r64，r16 平票就地取最高分（最快，变体细节会变）。 */
    public static final int DEEP_ROUND_OFF = 2;
    /** 当前深轮策略（默认 D：仅 r16，最快），见 {@link #DEEP_ROUND_FULL} 等常量。 */
    private static int deepRoundMode = DEEP_ROUND_OFF;

    // ---- GPU 深轮加速（wgpu 后端，可选；默认关闭）----

    /** GPU 模式：关闭（默认，纯 CPU）。 */
    public static final int GPU_MODE_OFF = 0;
    /** GPU 模式：自动（按 Vulkan → DX12 → GL 顺序探测可用后端）。 */
    public static final int GPU_MODE_AUTO = 1;
    /** GPU 模式：强制 Vulkan（默认）。 */
    public static final int GPU_MODE_VULKAN = 2;
    /** GPU 模式：强制 DX12（实验性）。 */
    public static final int GPU_MODE_DX12 = 3;
    /** GPU 模式：强制 OpenGL（实验性）。 */
    public static final int GPU_MODE_GL = 4;
    /** 当前 GPU 深轮加速模式（默认 Vulkan），见 {@link #GPU_MODE_OFF} 等常量。 */
    private static int voxelGpuMode = GPU_MODE_VULKAN;
    /** 是否输出体素化分段耗时日志（诊断用，默认关闭）。 */
    private static boolean metaballEnabled;
    private static boolean simplifyWireframe;
    private static boolean wireframeCrossLines = true;
    private static boolean wireframeRainbow;
    private static boolean wireframeRainbowPerEdge = true;
    private static float wireframeRainbowSpeed = 1.0f;

    private static boolean modellingCrossLines = true;
    private static float modellingLineWidth = 2.0f;
    /** 见 {@link #MODELLING_SUBDIV_REGULAR}/{@link #MODELLING_SUBDIV_ADAPTIVE}。 */
    private static int modellingSubdivisionMode = MODELLING_SUBDIV_REGULAR;
    private static float modellingColorR, modellingColorG = 1.0f, modellingColorB;
    private static float modellingInactiveR, modellingInactiveG = 0.5f, modellingInactiveB;
    private static boolean modellingRainbow;
    private static boolean modellingRainbowPerEdge = true;
    private static float modellingRainbowSpeed = 1.0f;

    private static boolean aetherflowCrossLines = true;
    private static float aetherflowLineWidth = 2.0f;
    private static float aetherflowColorR = 1.0f, aetherflowColorG = 1.0f, aetherflowColorB = 0.2f;
    private static float aetherflowInactiveR = 0.6f, aetherflowInactiveG = 0.6f, aetherflowInactiveB = 0.1f;
    private static boolean aetherflowRainbow;
    private static boolean aetherflowRainbowPerEdge = true;
    private static float aetherflowRainbowSpeed = 1.0f;

    private static float aetherflowRepelColorR = 0.3f, aetherflowRepelColorG = 1.0f, aetherflowRepelColorB = 1.0f;
    private static float aetherflowRepelInactiveR = 0.2f, aetherflowRepelInactiveG = 0.6f, aetherflowRepelInactiveB = 0.6f;
    private static float aetherflowRepelLineWidth = 2.0f;
    private static boolean aetherflowRepelCrossLines = true;

    private static boolean revShowAxis = true;
    private static float revAxisColorR = 1f, revAxisColorG = 0.8f, revAxisColorB = 0.2f;
    private static float revAxisLineWidth = 2.0f;
    private static boolean revAxisRainbow;
    private static float revAxisRainbowSpeed = 1.0f;
    private static boolean revAxisCrossLines = true;
    private static boolean unifiedNormals = true;

    private static float shapeWeight = 0.7f;
    private static boolean paletteExcludeFluid = true;
    private static boolean paletteExcludeGlass = true;
    private static boolean paletteExcludeLuminous = true;
    private static float wireframeLineWidth = 2.0f;
    /** 大模型线框预览边数上限（0 表示不限制；默认 120000 约 144 万顶点）。 */
    private static int importPreviewEdgeLimit = 120_000;
    private static float wireColorR, wireColorG = 1.0f, wireColorB;
    private static float wireInactiveR, wireInactiveG = 0.5f, wireInactiveB;

    private static boolean uiShowDebug;
    private static boolean uiShowAdvanced = true;
    private static boolean uiShowKeepOnExecute = true;
    private static boolean uiShowVariant = true;
    /** 变体色板的当前 RGB（0-1）。全局共享，供各工具的"按颜色快速选方块"使用。 */
    private static float variantSwatchR = 0.5f;
    private static float variantSwatchG = 0.5f;
    private static float variantSwatchB = 0.5f;
    /** [实验性] 启用正交渲染(默认关闭)。 */
    private static boolean orthoRenderEnabled;

    private static float ideBrowserWidth = 200f;
    private static float ideOutputRatio = 0.25f;

    // ---- 程序化蓝图窗口布局(可拖动分隔条) ----
    private static float assemLeftWidth = 240f;
    private static float assemRightWidth = 210f;
    private static float assemStatusHeight = 96f;

    // ---- 节点图编辑器布局(装配工具内打开) ----
    private static float nodeGraphLibraryWidth = 190f;
    private static boolean nodeGraphSnap = true;
    private static boolean nodeGraphPreviews = true;
    private static float nodeGraphGridSize = 20f;

    // ---- IDE 快捷键绑定(主键;修饰键固定:Ctrl / Ctrl+Shift) ----
    private static int keySave = ImGuiKey.S;
    private static int keySaveAll = ImGuiKey.S;
    private static int keyFind = ImGuiKey.F;

    // ---- IDE 会话 ----
    private static boolean liveCheck = true;
    private static List<String> openScripts = new ArrayList<>();

    public static boolean isAutoSaveEnabled()      { ensureLoaded(); return autoSaveEnabled; }

    /**
     * 是否使用 Theorem 自己的 DCC 视觉主题。
     *
     * <p>等价于"模式不是 {@link #THEME_FOLLOW_HOST}"，保留此方法是为了让调用点读起来简单。
     */
    public static boolean isUseTheoremTheme()           { ensureLoaded(); return themeMode != THEME_FOLLOW_HOST; }

    /** 当前主题模式，取值 {@link #THEME_FOLLOW_HOST} / {@link #THEME_DCC_GLOBAL} / {@link #THEME_DCC_SCOPED}。 */
    public static int getThemeMode()               { ensureLoaded(); return themeMode; }

    /** DCC 主题是否要作用于 Axiom 界面（全局模式）。 */
    public static boolean isThemeGlobal()          { ensureLoaded(); return themeMode == THEME_DCC_GLOBAL; }

    /** 主题模式版本号；渲染入口用它判断是否需要重新施加全局样式。 */
    public static int getThemeVersion()            { ensureLoaded(); return themeVersion; }

    /** 动画速度倍率。 */
    public static float getAnimSpeed()             { ensureLoaded(); return animSpeed; }

    /** 动画总开关。 */
    public static boolean isAnimEnabled()          { ensureLoaded(); return animEnabled; }

    /**
     * 设置动画速度倍率并立即生效。
     *
     * <p>不做持久化写盘：这里是滑块的**拖动过程**每帧调用，写盘会造成大量磁盘写。
     * 需要落盘时由调用方在 {@code IsItemDeactivatedAfterEdit()} 时调 {@code saveConfig()}。
     * 这与项目里其它滑块的既有做法一致（见 {@code ConfigScreen} 的滑条）。
     */
    public static void setAnimSpeed(float v) {
        animSpeed = Math.max(0.25f, Math.min(4f, v));
        com.theorem.ui.TheoremAnim.setSpeed(animSpeed);
    }

    /** 动画总开关，立即生效并写盘（这是离散选择，不是连续拖动）。 */
    public static void setAnimEnabled(boolean v) {
        animEnabled = v;
        com.theorem.ui.TheoremAnim.setEnabled(v);
        saveConfig();
    }

    /**
     * 取"是否需要用当前模式重新施加/还原全局样式"，并把版本标记为已处理。
     *
     * <p>返回 true 表示调用方应当执行一次全局侧的动作（施加 DCC 主题，或还原宿主主题）。
     * 这样把"何时该动"的判断收在配置里，渲染入口只负责执行。
     */
    public static boolean consumeThemeApplyRequest() {
        ensureLoaded();
        if (lastAppliedThemeVersion == themeVersion) return false;
        lastAppliedThemeVersion = themeVersion;
        return true;
    }

    /**
     * 已经施加过全局样式的版本号。渲染入口用它做幂等判断：
     * 只有版本变了才重新写全局样式（避免每帧写、也避免漏写）。
     */
    private static int lastAppliedThemeVersion = -1;

    /**
     * 切换主题模式并立即持久化。**下一个渲染帧即生效**，不需要重启。
     *
     * <p>自增 {@link #themeVersion} 是关键：它让渲染入口知道"全局样式需要重新施加或还原"。
     * 少了它，从全局模式切回跟随宿主时，Axiom 界面会一直留着 DCC 的配色。
     */
    public static void setThemeMode(int mode) {
        if (mode != THEME_FOLLOW_HOST && mode != THEME_DCC_GLOBAL && mode != THEME_DCC_SCOPED) return;
        themeMode = mode;
        themeVersion++;
        lastAppliedThemeVersion = -1;   // 强制下一帧重新施加
        saveConfig();
    }
    public static int     getAutoSaveIntervalMinutes() { ensureLoaded(); return autoSaveInterval; }
    public static float   getVoxelEps()            { ensureLoaded(); return voxelEps; }
    /** 薄部位阈值（方块，严格小于它算「细」；见 {@link #thinThreshold}）。 */
    public static float   getThinThreshold()       { ensureLoaded(); return thinThreshold; }
    /** 细模式总开关（见 {@link #thinDebugEnabled}）。 */
    public static boolean isThinDebug()            { ensureLoaded(); return thinDebugEnabled; }
    public static float   getMetaballThreshold()    { ensureLoaded(); return metaballThreshold; }
    
    /** 体素实体分类模式（见 {@link #voxelSolidMode}）。 */
    public static boolean isVoxelSolidMode()       { ensureLoaded(); return voxelSolidMode; }

    /** 深轮策略（0=A 完整 / 1=B 跨族才升级（默认） / 2=D 关闭深轮 / 3=C 只到 r32）。 */
    public static int getDeepRoundMode()            { ensureLoaded(); return deepRoundMode; }

    /** GPU 深轮加速模式（0=关闭 / 1=自动 / 2=Vulkan（默认） / 3=DX12 / 4=GL）。 */
    public static int getVoxelGpuMode()             { ensureLoaded(); return voxelGpuMode; }

    /** 是否输出体素化分段耗时日志。 */
    public static boolean isMetaballEnabled()        { ensureLoaded(); return metaballEnabled; }
    public static boolean isSimplifyWireframe()    { ensureLoaded(); return simplifyWireframe; }
    public static boolean isWireframeCrossLines()  { ensureLoaded(); return wireframeCrossLines; }
    public static boolean isWireframeRainbow()    { ensureLoaded(); return wireframeRainbow; }
    public static boolean isRainbowPerEdge()      { ensureLoaded(); return wireframeRainbowPerEdge; }
    public static float   getRainbowSpeed()       { ensureLoaded(); return wireframeRainbowSpeed; }
    public static boolean isWireframeRainbowPerEdge() { ensureLoaded(); return wireframeRainbowPerEdge; }
    public static float   getWireframeRainbowSpeed()  { ensureLoaded(); return wireframeRainbowSpeed; }
    public static boolean isModellingCrossLines()   { ensureLoaded(); return modellingCrossLines; }
    public static float   getModellingLineWidth()   { ensureLoaded(); return modellingLineWidth; }
    public static float   getModellingColorR()      { ensureLoaded(); return modellingColorR; }
    public static float   getModellingColorG()      { ensureLoaded(); return modellingColorG; }
    public static float   getModellingColorB()      { ensureLoaded(); return modellingColorB; }
    public static float   getModellingInactiveR()   { ensureLoaded(); return modellingInactiveR; }
    public static float   getModellingInactiveG()   { ensureLoaded(); return modellingInactiveG; }
    public static float   getModellingInactiveB()   { ensureLoaded(); return modellingInactiveB; }
    public static boolean isModellingRainbow()      { ensureLoaded(); return modellingRainbow; }
    public static boolean isModellingRainbowPerEdge(){ ensureLoaded(); return modellingRainbowPerEdge; }
    public static float   getModellingRainbowSpeed(){ ensureLoaded(); return modellingRainbowSpeed; }
    /** 建模曲面细分模式：{@link #MODELLING_SUBDIV_REGULAR} 或 {@link #MODELLING_SUBDIV_ADAPTIVE}。 */
    public static int     getModellingSubdivisionMode() { ensureLoaded(); return modellingSubdivisionMode; }

    public static boolean isAetherflowCrossLines()     { ensureLoaded(); return aetherflowCrossLines; }
    public static float   getAetherflowLineWidth()     { ensureLoaded(); return aetherflowLineWidth; }
    public static float   getAetherflowColorR()        { ensureLoaded(); return aetherflowColorR; }
    public static float   getAetherflowColorG()        { ensureLoaded(); return aetherflowColorG; }
    public static float   getAetherflowColorB()        { ensureLoaded(); return aetherflowColorB; }
    public static float   getAetherflowInactiveR()     { ensureLoaded(); return aetherflowInactiveR; }
    public static float   getAetherflowInactiveG()     { ensureLoaded(); return aetherflowInactiveG; }
    public static float   getAetherflowInactiveB()     { ensureLoaded(); return aetherflowInactiveB; }
    public static boolean isAetherflowRainbow()        { ensureLoaded(); return aetherflowRainbow; }
    public static boolean isAetherflowRainbowPerEdge() { ensureLoaded(); return aetherflowRainbowPerEdge; }
    public static float   getAetherflowRainbowSpeed()  { ensureLoaded(); return aetherflowRainbowSpeed; }

    public static float getAetherflowRepelColorR()          { ensureLoaded(); return aetherflowRepelColorR; }
    public static float getAetherflowRepelColorG()          { ensureLoaded(); return aetherflowRepelColorG; }
    public static float getAetherflowRepelColorB()          { ensureLoaded(); return aetherflowRepelColorB; }
    public static float getAetherflowRepelInactiveR()       { ensureLoaded(); return aetherflowRepelInactiveR; }
    public static float getAetherflowRepelInactiveG()       { ensureLoaded(); return aetherflowRepelInactiveG; }
    public static float getAetherflowRepelInactiveB()       { ensureLoaded(); return aetherflowRepelInactiveB; }
    public static float getAetherflowRepelLineWidth()       { ensureLoaded(); return aetherflowRepelLineWidth; }
    public static boolean isAetherflowRepelCrossLines()     { ensureLoaded(); return aetherflowRepelCrossLines; }
    public static boolean isRevShowAxis()           { ensureLoaded(); return revShowAxis; }
    public static float   getRevAxisColorR()        { ensureLoaded(); return revAxisColorR; }
    public static float   getRevAxisColorG()        { ensureLoaded(); return revAxisColorG; }
    public static float   getRevAxisColorB()        { ensureLoaded(); return revAxisColorB; }
    public static float   getRevAxisLineWidth()     { ensureLoaded(); return revAxisLineWidth; }
    public static boolean isRevAxisRainbow()        { ensureLoaded(); return revAxisRainbow; }
    public static float   getRevAxisRainbowSpeed()  { ensureLoaded(); return revAxisRainbowSpeed; }
    public static boolean isRevAxisCrossLines()      { ensureLoaded(); return revAxisCrossLines; }
    public static boolean isUnifiedNormals()         { ensureLoaded(); return unifiedNormals; }

    /** 带坐标偏移的彩虹色(渲染热路径)。 */
    public static float[] rainbowColorAt(double x, double y, double z, boolean dim, float speed) {
        return ColorUtil.rainbowColorAt(x, y, z, dim, speed);
    }

    /** 带坐标偏移的彩虹色,零分配(渲染热路径,每条边)。 */
    public static void rainbowColorAt(float[] out, double x, double y, double z, boolean dim, float speed) {
        ColorUtil.rainbowColorAt(out, x, y, z, dim, speed);
    }

    public static float   getShapeWeight()         { ensureLoaded(); return shapeWeight; }
    public static boolean isPaletteExcludeFluid()    { ensureLoaded(); return paletteExcludeFluid; }
    public static boolean isPaletteExcludeGlass()    { ensureLoaded(); return paletteExcludeGlass; }
    public static boolean isPaletteExcludeLuminous() { ensureLoaded(); return paletteExcludeLuminous; }
    public static float   getWireframeLineWidth()  { ensureLoaded(); return wireframeLineWidth; }
    public static int     getImportPreviewEdgeLimit() { ensureLoaded(); return importPreviewEdgeLimit; }
    public static float   getWireColorR()          { ensureLoaded(); return wireframeRainbow ? ColorUtil.rainbowChannel(wireframeRainbowSpeed, false, 0) : wireColorR; }
    public static float   getWireColorG()          { ensureLoaded(); return wireframeRainbow ? ColorUtil.rainbowChannel(wireframeRainbowSpeed, false, 1) : wireColorG; }
    public static float   getWireColorB()          { ensureLoaded(); return wireframeRainbow ? ColorUtil.rainbowChannel(wireframeRainbowSpeed, false, 2) : wireColorB; }
    public static float   getWireInactiveR()       { ensureLoaded(); return wireframeRainbow ? ColorUtil.rainbowChannel(wireframeRainbowSpeed, true, 0) : wireInactiveR; }
    public static float   getWireInactiveG()       { ensureLoaded(); return wireframeRainbow ? ColorUtil.rainbowChannel(wireframeRainbowSpeed, true, 1) : wireInactiveG; }
    public static float   getWireInactiveB()       { ensureLoaded(); return wireframeRainbow ? ColorUtil.rainbowChannel(wireframeRainbowSpeed, true, 2) : wireInactiveB; }

    public static boolean isUiShowDebug()           { ensureLoaded(); return uiShowDebug; }
    public static boolean isUiShowAdvanced()        { ensureLoaded(); return uiShowAdvanced; }
    public static boolean isUiShowKeepOnExecute()   { ensureLoaded(); return uiShowKeepOnExecute; }
    public static boolean isUiShowVariant()         { ensureLoaded(); return uiShowVariant; }

    /** 变体色板 RGB（0-1），打包为 0xRRGGBB 供色板类直接使用。 */
    public static float getVariantSwatchR()         { ensureLoaded(); return variantSwatchR; }
    public static float getVariantSwatchG()         { ensureLoaded(); return variantSwatchG; }
    public static float getVariantSwatchB()         { ensureLoaded(); return variantSwatchB; }
    /** 写回色板 RGB 并落盘 JSON（色板是全局共享的，故与其它外观设置同样持久化）。 */
    public static void setVariantSwatchRgb(float r, float g, float b) {
        variantSwatchR = r;
        variantSwatchG = g;
        variantSwatchB = b;
        saveConfig();
    }

    /**
     * 只更新内存中的色板值，<b>不</b>落盘。
     *
     * <p>给拖动色板这类高频交互用：每帧都 {@code saveConfig()}（全量 Gson 序列化 + 写文件）
     * 会明显卡顿。调用方在停手后用 {@link #setVariantSwatchRgb} 落盘。
     */
    public static void setVariantSwatchRgbMem(float r, float g, float b) {
        variantSwatchR = r;
        variantSwatchG = g;
        variantSwatchB = b;
    }

    public static boolean isOrthoRenderEnabled()    { ensureLoaded(); return orthoRenderEnabled; }

    public static float getIdeBrowserWidth()        { ensureLoaded(); return ideBrowserWidth; }
    public static float getIdeOutputRatio()         { ensureLoaded(); return ideOutputRatio; }

    public static int getKeySave()                  { ensureLoaded(); return keySave; }
    public static int getKeySaveAll()               { ensureLoaded(); return keySaveAll; }
    public static int getKeyFind()                  { ensureLoaded(); return keyFind; }

    public static boolean isLiveCheckEnabled()      { ensureLoaded(); return liveCheck; }
    public static void setLiveCheckEnabled(boolean v) { ensureLoaded(); liveCheck = v; saveConfig(); }
    public static List<String> getOpenScripts()     { ensureLoaded(); return openScripts; }
    public static void setOpenScripts(List<String> v) { ensureLoaded(); openScripts = v; saveConfig(); }

    public static void setIdeBrowserWidth(float v)  { ensureLoaded(); ideBrowserWidth = v; }
    public static void setIdeOutputRatio(float v)   { ensureLoaded(); ideOutputRatio = v; }

    public static float getAssemLeftWidth()         { ensureLoaded(); return assemLeftWidth; }
    public static float getAssemRightWidth()        { ensureLoaded(); return assemRightWidth; }
    public static float getAssemStatusHeight()      { ensureLoaded(); return assemStatusHeight; }
    public static float getNodeGraphLibraryWidth()  { ensureLoaded(); return nodeGraphLibraryWidth; }
    public static boolean isNodeGraphSnap()         { ensureLoaded(); return nodeGraphSnap; }
    public static boolean isNodeGraphPreviews()     { ensureLoaded(); return nodeGraphPreviews; }
    public static float getNodeGraphGridSize()      { ensureLoaded(); return nodeGraphGridSize; }
    public static void setAssemLeftWidth(float v)   { ensureLoaded(); assemLeftWidth = v; }
    public static void setAssemRightWidth(float v)  { ensureLoaded(); assemRightWidth = v; }
    public static void setAssemStatusHeight(float v){ ensureLoaded(); assemStatusHeight = v; }
    public static void setNodeGraphLibraryWidth(float v){ ensureLoaded(); nodeGraphLibraryWidth = v; }
    public static void setNodeGraphSnap(boolean v)  { ensureLoaded(); nodeGraphSnap = v; }
    public static void setNodeGraphPreviews(boolean v) { ensureLoaded(); nodeGraphPreviews = v; }
    public static void setNodeGraphGridSize(float v){ ensureLoaded(); nodeGraphGridSize = v; }
    public static void saveLayout()                 { saveConfig(); }

    // ---- 设置窗口 UI 使用的写入入口 ----

    public static void setAutoSaveEnabled(boolean v) { autoSaveEnabled = v; }
    public static void setAutoSaveInterval(int v)     { autoSaveInterval = v; }
    public static void setMetaballEnabled(boolean v)  { metaballEnabled = v; }
    public static void setSimplifyWireframe(boolean v){ simplifyWireframe = v; }
    public static void setWireframeCrossLines(boolean v) { wireframeCrossLines = v; }
    public static void setWireframeRainbow(boolean v) { wireframeRainbow = v; }
    public static void setWireframeRainbowPerEdge(boolean v) { wireframeRainbowPerEdge = v; }
    public static void setWireframeRainbowSpeed(float v) { wireframeRainbowSpeed = v; }
    public static void setModellingCrossLines(boolean v) { modellingCrossLines = v; }
    public static void setModellingLineWidth(float v) { modellingLineWidth = v; }
    /** 设置建模曲面细分模式；非法值回退到常规细分。写入后调用方负责 saveConfig()。 */
    public static void setModellingSubdivisionMode(int v) {
        modellingSubdivisionMode = v == MODELLING_SUBDIV_ADAPTIVE
            ? MODELLING_SUBDIV_ADAPTIVE : MODELLING_SUBDIV_REGULAR;
    }
    public static void setModellingColor(float r, float g, float b) { modellingColorR = r; modellingColorG = g; modellingColorB = b; }
    public static void setModellingInactiveColor(float r, float g, float b) { modellingInactiveR = r; modellingInactiveG = g; modellingInactiveB = b; }
    public static void setModellingRainbow(boolean v) { modellingRainbow = v; }
    public static void setModellingRainbowPerEdge(boolean v) { modellingRainbowPerEdge = v; }
    public static void setModellingRainbowSpeed(float v) { modellingRainbowSpeed = v; }

    public static void setAetherflowCrossLines(boolean v) { aetherflowCrossLines = v; }
    public static void setAetherflowLineWidth(float v) { aetherflowLineWidth = v; }
    public static void setAetherflowColor(float r, float g, float b) { aetherflowColorR = r; aetherflowColorG = g; aetherflowColorB = b; }
    public static void setAetherflowInactiveColor(float r, float g, float b) { aetherflowInactiveR = r; aetherflowInactiveG = g; aetherflowInactiveB = b; }
    public static void setAetherflowRainbow(boolean v) { aetherflowRainbow = v; }
    public static void setAetherflowRainbowPerEdge(boolean v) { aetherflowRainbowPerEdge = v; }
    public static void setAetherflowRainbowSpeed(float v) { aetherflowRainbowSpeed = v; }

    public static void setAetherflowRepelColor(float r, float g, float b) { aetherflowRepelColorR = r; aetherflowRepelColorG = g; aetherflowRepelColorB = b; }
    public static void setAetherflowRepelInactiveColor(float r, float g, float b) { aetherflowRepelInactiveR = r; aetherflowRepelInactiveG = g; aetherflowRepelInactiveB = b; }
    public static void setAetherflowRepelLineWidth(float v) { aetherflowRepelLineWidth = v; }
    public static void setAetherflowRepelCrossLines(boolean v) { aetherflowRepelCrossLines = v; }
    public static void setRevShowAxis(boolean v)    { revShowAxis = v; }
    public static void setRevAxisColor(float r, float g, float b) { revAxisColorR = r; revAxisColorG = g; revAxisColorB = b; }
    public static void setRevAxisLineWidth(float v) { revAxisLineWidth = v; }
    public static void setRevAxisRainbow(boolean v) { revAxisRainbow = v; }
    public static void setRevAxisRainbowSpeed(float v) { revAxisRainbowSpeed = v; }
    public static void setRevAxisCrossLines(boolean v) { revAxisCrossLines = v; }
    public static void setUnifiedNormals(boolean v) { unifiedNormals = v; }
    public static void setShapeWeight(float v)      { shapeWeight = v; }
    public static void setPaletteExcludeFluid(boolean v) { paletteExcludeFluid = v; }
    public static void setPaletteExcludeGlass(boolean v) { paletteExcludeGlass = v; }
    public static void setPaletteExcludeLuminous(boolean v) { paletteExcludeLuminous = v; }
    public static void setWireframeLineWidth(float v) { wireframeLineWidth = v; }
    public static void setImportPreviewEdgeLimit(int v) {
        importPreviewEdgeLimit = Math.max(1000, Math.min(2_000_000, v));
    }
    public static void setWireColor(float r, float g, float b) { wireColorR = r; wireColorG = g; wireColorB = b; }
    public static void setWireInactiveColor(float r, float g, float b) { wireInactiveR = r; wireInactiveG = g; wireInactiveB = b; }
    public static void setUiShowDebug(boolean v)    { uiShowDebug = v; }
    public static void setUiShowAdvanced(boolean v) { uiShowAdvanced = v; }
    public static void setUiShowKeepOnExecute(boolean v) { uiShowKeepOnExecute = v; }
    public static void setUiShowVariant(boolean v)  { uiShowVariant = v; }
    public static void setOrthoRenderEnabled(boolean v) { orthoRenderEnabled = v; }
    public static void setVoxelEps(float v)         { voxelEps = v; }
    /** 薄部位阈值；仅接受有限正数（否则忽略），合法范围由配置页滑块保证。 */
    public static void setThinThreshold(float v) {
        if (v > 0.0f && Float.isFinite(v)) thinThreshold = v;
    }
    /** 细模式总开关（开关本身不写盘，由调用方 saveConfig）。 */
    public static void setThinDebug(boolean v)      { thinDebugEnabled = v; }
    public static void setMetaballThreshold(float v){ metaballThreshold = v; }
    
    public static void setVoxelSolidMode(boolean v)  { voxelSolidMode = v; }

    /** 设置深轮策略；非法值回退到默认 B。 */
    public static void setDeepRoundMode(int v) {
        deepRoundMode = (v == DEEP_ROUND_FULL || v == DEEP_ROUND_CROSS_FAMILY || v == DEEP_ROUND_NO_R64)
            ? v : DEEP_ROUND_OFF;
    }
    /** 设置 GPU 深轮加速模式；非法值回退 Vulkan（默认）。 */
    public static void setVoxelGpuMode(int v) {
        voxelGpuMode = (v >= GPU_MODE_OFF && v <= GPU_MODE_GL) ? v : GPU_MODE_VULKAN;
    }

    /** 设置是否输出体素化耗时日志。 */
    public static void setKeySave(int v)            { keySave = v; }
    public static void setKeySaveAll(int v)         { keySaveAll = v; }
    public static void setKeyFind(int v)            { keyFind = v; }

    public static void loadConfig() {
        if (loaded) return;
        loaded = true;
        try {
            if (!Files.exists(CONFIG_FILE)) return;
            String json = Files.readString(CONFIG_FILE);
            ConfigData d = new Gson().fromJson(json, ConfigData.class);
            if (d != null) d.apply();
        } catch (Exception ignored) {}
    }

    private static void ensureLoaded() {
        if (!loaded) loadConfig();
    }

    public static void saveConfig() {
        ConfigData d = new ConfigData();
        d.fill();
        try {
            Files.createDirectories(CONFIG_FILE.getParent());
            Files.writeString(CONFIG_FILE, new GsonBuilder().setPrettyPrinting().create().toJson(d));
        } catch (IOException ignored) {}
    }

    private static class ConfigData {
        /** 配置结构版本；旧配置缺键时为 0，用于一次性迁移。 */
        @SerializedName("configVersion") int configVersion = 0;
        @SerializedName("autoSaveEnabled") boolean autoSaveEnabled = true;
        /**
         * 视觉主题模式。取值 0=跟随宿主 / 1=DCC 全局 / 2=DCC 仅自己窗口。
         *
         * <p>持久化成 int 而不是 boolean，是为了以后还能加模式而不破坏旧配置：
         * 旧配置里没有这个键时 Gson 保持默认值；有 {@code msThemeEnabled} 的历史键会被忽略。
         */
        @SerializedName("msThemeMode") int msThemeMode = TheoremConfig.THEME_DCC_SCOPED;
        /** 动画速度倍率（1.0 = 基准）。 */
        @SerializedName("animSpeed") float animSpeed = 1.0f;
        /** 动画总开关。 */
        @SerializedName("animEnabled") boolean animEnabled = true;
        @SerializedName("autoSaveInterval") int autoSaveInterval = 5;
        @SerializedName("voxelEps") float voxelEps = 0.001f;
        /** 薄部位阈值（方块）；缺键时用默认 1.0，旧配置可无缝读取。 */
        @SerializedName("thinThreshold") float thinThreshold = 1.0f;
        /** 细模式总开关；缺键默认 false。旧配置的 true 由 configVersion 迁移关闭一次。 */
        @SerializedName("thinDebugEnabled") boolean thinDebugEnabled = false;
        @SerializedName("metaballThreshold") float metaballThreshold = 0.001f;
        /** 体素实体分类模式（默认 true，见 TheoremConfig#voxelSolidMode）。 */
        @SerializedName("voxelSolidMode") boolean voxelSolidMode = true;
        /** 深轮策略（0=A 完整 / 1=B 跨族才升级 / 2=D 关闭深轮 / 3=C 只到 r32），见 TheoremConfig#deepRoundMode。 */
        @SerializedName("voxelR64Mode") int deepRoundMode = TheoremConfig.DEEP_ROUND_OFF;
        /** GPU 深轮加速模式（0=关闭/1=自动/2=Vulkan/3=DX12/4=GL），见 TheoremConfig#voxelGpuMode。 */
        @SerializedName("voxelGpuMode") int voxelGpuMode = TheoremConfig.GPU_MODE_VULKAN;
        /** 体素化分段耗时日志（诊断用）。 */
        @SerializedName("metaballEnabled") boolean metaballEnabled;
        @SerializedName("simplifyWireframe") boolean simplifyWireframe;
        @SerializedName("wireframeCrossLines") boolean wireframeCrossLines = true;
        @SerializedName("wireframeRainbow") boolean wireframeRainbow;
        @SerializedName("wireframeRainbowPerEdge") boolean wireframeRainbowPerEdge = true;
        @SerializedName("wireframeRainbowSpeed") float wireframeRainbowSpeed = 1.0f;
        @SerializedName("modellingCrossLines") boolean modellingCrossLines = true;
        @SerializedName("modellingLineWidth") float modellingLineWidth = 2.0f;
        @SerializedName("modellingColorR") float modellingColorR;
        @SerializedName("modellingColorG") float modellingColorG = 1.0f;
        @SerializedName("modellingColorB") float modellingColorB;
        @SerializedName("modellingInactiveR") float modellingInactiveR;
        @SerializedName("modellingInactiveG") float modellingInactiveG = 0.5f;
        @SerializedName("modellingInactiveB") float modellingInactiveB;
        @SerializedName("modellingRainbow") boolean modellingRainbow;
        @SerializedName("modellingRainbowPerEdge") boolean modellingRainbowPerEdge = true;
        @SerializedName("modellingRainbowSpeed") float modellingRainbowSpeed = 1.0f;
        /** 0=常规（默认；旧配置缺失该键时也落在这里），1=自适应。 */
        @SerializedName("modellingSubdivisionMode") int modellingSubdivisionMode = TheoremConfig.MODELLING_SUBDIV_REGULAR;
        @SerializedName("aetherflowCrossLines") boolean aetherflowCrossLines = true;
        @SerializedName("aetherflowLineWidth") float aetherflowLineWidth = 2.0f;
        @SerializedName("aetherflowColorR") float aetherflowColorR = 1.0f;
        @SerializedName("aetherflowColorG") float aetherflowColorG = 1.0f;
        @SerializedName("aetherflowColorB") float aetherflowColorB = 0.2f;
        @SerializedName("aetherflowInactiveR") float aetherflowInactiveR = 0.6f;
        @SerializedName("aetherflowInactiveG") float aetherflowInactiveG = 0.6f;
        @SerializedName("aetherflowInactiveB") float aetherflowInactiveB = 0.1f;
        @SerializedName("aetherflowRainbow") boolean aetherflowRainbow;
        @SerializedName("aetherflowRainbowPerEdge") boolean aetherflowRainbowPerEdge = true;
        @SerializedName("aetherflowRainbowSpeed") float aetherflowRainbowSpeed = 1.0f;
        @SerializedName("aetherflowRepelColorR") float aetherflowRepelColorR = 0.3f;
        @SerializedName("aetherflowRepelColorG") float aetherflowRepelColorG = 1.0f;
        @SerializedName("aetherflowRepelColorB") float aetherflowRepelColorB = 1.0f;
        @SerializedName("aetherflowRepelInactiveR") float aetherflowRepelInactiveR = 0.2f;
        @SerializedName("aetherflowRepelInactiveG") float aetherflowRepelInactiveG = 0.6f;
        @SerializedName("aetherflowRepelInactiveB") float aetherflowRepelInactiveB = 0.6f;
        @SerializedName("aetherflowRepelLineWidth") float aetherflowRepelLineWidth = 2.0f;
        @SerializedName("aetherflowRepelCrossLines") boolean aetherflowRepelCrossLines = true;
        @SerializedName("revShowAxis") boolean revShowAxis = true;
        @SerializedName("revAxisColorR") float revAxisColorR = 1f;
        @SerializedName("revAxisColorG") float revAxisColorG = 0.8f;
        @SerializedName("revAxisColorB") float revAxisColorB = 0.2f;
        @SerializedName("revAxisLineWidth") float revAxisLineWidth = 2.0f;
        @SerializedName("revAxisRainbow") boolean revAxisRainbow;
        @SerializedName("revAxisRainbowSpeed") float revAxisRainbowSpeed = 1.0f;
        @SerializedName("revAxisCrossLines") boolean revAxisCrossLines = true;
        @SerializedName("unifiedNormals") boolean unifiedNormals = true;
        @SerializedName("shapeWeight") float shapeWeight = 0.7f;
        @SerializedName("paletteExcludeFluid") boolean paletteExcludeFluid = true;
        @SerializedName("paletteExcludeGlass") boolean paletteExcludeGlass = true;
        @SerializedName("paletteExcludeLuminous") boolean paletteExcludeLuminous = true;
        @SerializedName("wireframeLineWidth") float wireframeLineWidth = 2.0f;
        @SerializedName("importPreviewEdgeLimit") int importPreviewEdgeLimit = 120_000;
        @SerializedName("wireColorR") float wireColorR;
        @SerializedName("wireColorG") float wireColorG = 1.0f;
        @SerializedName("wireColorB") float wireColorB;
        @SerializedName("wireInactiveR") float wireInactiveR;
        @SerializedName("wireInactiveG") float wireInactiveG = 0.5f;
        @SerializedName("wireInactiveB") float wireInactiveB;
        @SerializedName("uiShowDebug") boolean uiShowDebug;
        @SerializedName("uiShowAdvanced") boolean uiShowAdvanced = true;
        @SerializedName("uiShowKeepOnExecute") boolean uiShowKeepOnExecute = true;
        @SerializedName("uiShowVariant") boolean uiShowVariant = true;
        @SerializedName("variantSwatchR") float variantSwatchR = 0.5f;
        @SerializedName("variantSwatchG") float variantSwatchG = 0.5f;
        @SerializedName("variantSwatchB") float variantSwatchB = 0.5f;
        @SerializedName("orthoRenderEnabled") boolean orthoRenderEnabled;
        @SerializedName("ideBrowserWidth") float ideBrowserWidth = 200f;
        @SerializedName("ideOutputRatio") float ideOutputRatio = 0.25f;
        @SerializedName("assemLeftWidth") float assemLeftWidth = 240f;
        @SerializedName("assemRightWidth") float assemRightWidth = 210f;
        @SerializedName("assemStatusHeight") float assemStatusHeight = 96f;
        @SerializedName("nodeGraphLibraryWidth") float nodeGraphLibraryWidth = 190f;
        @SerializedName("nodeGraphSnap") boolean nodeGraphSnap = true;
        @SerializedName("nodeGraphPreviews") boolean nodeGraphPreviews = true;
        @SerializedName("nodeGraphGridSize") float nodeGraphGridSize = 20f;

        void fill() {
            configVersion = CONFIG_VERSION;
            autoSaveEnabled = TheoremConfig.autoSaveEnabled;
            msThemeMode = TheoremConfig.themeMode;
            animSpeed = TheoremConfig.animSpeed;
            animEnabled = TheoremConfig.animEnabled;
            autoSaveInterval = TheoremConfig.autoSaveInterval;
            voxelEps = TheoremConfig.voxelEps;
            thinThreshold = TheoremConfig.thinThreshold;
            thinDebugEnabled = TheoremConfig.thinDebugEnabled;
            voxelSolidMode = TheoremConfig.voxelSolidMode;
            deepRoundMode = TheoremConfig.deepRoundMode;
            voxelGpuMode = TheoremConfig.voxelGpuMode;
            metaballThreshold = TheoremConfig.metaballThreshold;
            metaballEnabled = TheoremConfig.metaballEnabled;
            simplifyWireframe = TheoremConfig.simplifyWireframe;
            wireframeCrossLines = TheoremConfig.wireframeCrossLines;
            wireframeRainbow = TheoremConfig.wireframeRainbow;
            wireframeRainbowPerEdge = TheoremConfig.wireframeRainbowPerEdge;
            wireframeRainbowSpeed = TheoremConfig.wireframeRainbowSpeed;
            modellingCrossLines = TheoremConfig.modellingCrossLines;
            modellingLineWidth = TheoremConfig.modellingLineWidth;
            modellingColorR = TheoremConfig.modellingColorR;
            modellingColorG = TheoremConfig.modellingColorG;
            modellingColorB = TheoremConfig.modellingColorB;
            modellingInactiveR = TheoremConfig.modellingInactiveR;
            modellingInactiveG = TheoremConfig.modellingInactiveG;
            modellingInactiveB = TheoremConfig.modellingInactiveB;
            modellingRainbow = TheoremConfig.modellingRainbow;
            modellingRainbowPerEdge = TheoremConfig.modellingRainbowPerEdge;
            modellingRainbowSpeed = TheoremConfig.modellingRainbowSpeed;
            modellingSubdivisionMode = TheoremConfig.modellingSubdivisionMode;
            aetherflowCrossLines = TheoremConfig.aetherflowCrossLines;
            aetherflowLineWidth = TheoremConfig.aetherflowLineWidth;
            aetherflowColorR = TheoremConfig.aetherflowColorR;
            aetherflowColorG = TheoremConfig.aetherflowColorG;
            aetherflowColorB = TheoremConfig.aetherflowColorB;
            aetherflowInactiveR = TheoremConfig.aetherflowInactiveR;
            aetherflowInactiveG = TheoremConfig.aetherflowInactiveG;
            aetherflowInactiveB = TheoremConfig.aetherflowInactiveB;
            aetherflowRainbow = TheoremConfig.aetherflowRainbow;
            aetherflowRainbowPerEdge = TheoremConfig.aetherflowRainbowPerEdge;
            aetherflowRainbowSpeed = TheoremConfig.aetherflowRainbowSpeed;
            aetherflowRepelColorR = TheoremConfig.aetherflowRepelColorR;
            aetherflowRepelColorG = TheoremConfig.aetherflowRepelColorG;
            aetherflowRepelColorB = TheoremConfig.aetherflowRepelColorB;
            aetherflowRepelInactiveR = TheoremConfig.aetherflowRepelInactiveR;
            aetherflowRepelInactiveG = TheoremConfig.aetherflowRepelInactiveG;
            aetherflowRepelInactiveB = TheoremConfig.aetherflowRepelInactiveB;
            aetherflowRepelLineWidth = TheoremConfig.aetherflowRepelLineWidth;
            aetherflowRepelCrossLines = TheoremConfig.aetherflowRepelCrossLines;
            revShowAxis = TheoremConfig.revShowAxis;
            revAxisColorR = TheoremConfig.revAxisColorR;
            revAxisColorG = TheoremConfig.revAxisColorG;
            revAxisColorB = TheoremConfig.revAxisColorB;
            revAxisLineWidth = TheoremConfig.revAxisLineWidth;
            revAxisRainbow = TheoremConfig.revAxisRainbow;
            revAxisRainbowSpeed = TheoremConfig.revAxisRainbowSpeed;
            revAxisCrossLines = TheoremConfig.revAxisCrossLines;
            unifiedNormals = TheoremConfig.unifiedNormals;
            shapeWeight = TheoremConfig.shapeWeight;
            paletteExcludeFluid = TheoremConfig.paletteExcludeFluid;
            paletteExcludeGlass = TheoremConfig.paletteExcludeGlass;
            paletteExcludeLuminous = TheoremConfig.paletteExcludeLuminous;
            wireframeLineWidth = TheoremConfig.wireframeLineWidth;
        importPreviewEdgeLimit = TheoremConfig.importPreviewEdgeLimit;
            wireColorR = TheoremConfig.wireColorR;
            wireColorG = TheoremConfig.wireColorG;
            wireColorB = TheoremConfig.wireColorB;
            wireInactiveR = TheoremConfig.wireInactiveR;
            wireInactiveG = TheoremConfig.wireInactiveG;
            wireInactiveB = TheoremConfig.wireInactiveB;
            uiShowDebug = TheoremConfig.uiShowDebug;
            uiShowAdvanced = TheoremConfig.uiShowAdvanced;
            uiShowKeepOnExecute = TheoremConfig.uiShowKeepOnExecute;
            uiShowVariant = TheoremConfig.uiShowVariant;
            variantSwatchR = TheoremConfig.variantSwatchR;
            variantSwatchG = TheoremConfig.variantSwatchG;
            variantSwatchB = TheoremConfig.variantSwatchB;
            orthoRenderEnabled = TheoremConfig.orthoRenderEnabled;
            ideBrowserWidth = TheoremConfig.ideBrowserWidth;
            ideOutputRatio = TheoremConfig.ideOutputRatio;
            assemLeftWidth = TheoremConfig.assemLeftWidth;
            assemRightWidth = TheoremConfig.assemRightWidth;
            assemStatusHeight = TheoremConfig.assemStatusHeight;
            nodeGraphLibraryWidth = TheoremConfig.nodeGraphLibraryWidth;
            nodeGraphSnap = TheoremConfig.nodeGraphSnap;
            nodeGraphPreviews = TheoremConfig.nodeGraphPreviews;
            nodeGraphGridSize = TheoremConfig.nodeGraphGridSize;
        }

        void apply() {
            TheoremConfig.autoSaveEnabled = autoSaveEnabled;
            // 直接写字段而不走 setThemeMode()：apply() 发生在载入阶段，
            // 走 setter 会触发 saveConfig() 回写，把"还没读完"的半成品配置写盘。
            // 但版本号必须自增，否则渲染入口不会知道要施加这个从盘里读到的模式。
            if (TheoremConfig.themeMode != msThemeMode) {
                TheoremConfig.themeMode = msThemeMode;
                TheoremConfig.themeVersion++;
            }
            // 动画设置走 setter：它们需要把值同步到 TheoremAnim 里（TheoremAnim 不反向依赖配置类）。
            // 载入阶段调用是安全的 —— 这两个 setter 不写盘（只有 setAnimEnabled 写，
            // 而这里直接赋值，避免"边读边写"）。
            TheoremConfig.animSpeed = animSpeed;
            TheoremConfig.animEnabled = animEnabled;
            com.theorem.ui.TheoremAnim.setSpeed(animSpeed);
            com.theorem.ui.TheoremAnim.setEnabled(animEnabled);
            TheoremConfig.autoSaveInterval = autoSaveInterval;
            TheoremConfig.voxelEps = voxelEps;
            // 旧配置没有 thinThreshold 键时 Gson 保持字段默认值 1.0；
            // 这里仍走 setter 过滤非法值（0 / NaN / 负数）。
            TheoremConfig.setThinThreshold(thinThreshold);
            // 旧配置（无 configVersion 键）在实验阶段默认 thin=true；升级时强制关一次。
            // 之后用户在菜单手动打开 → saveConfig 写入 configVersion=1 → 下次正常保留。
            TheoremConfig.thinDebugEnabled = configVersion >= 1 && thinDebugEnabled;
            TheoremConfig.voxelSolidMode = voxelSolidMode;
            TheoremConfig.deepRoundMode = deepRoundMode;
            TheoremConfig.voxelGpuMode = voxelGpuMode;
            TheoremConfig.metaballThreshold = metaballThreshold;
            TheoremConfig.metaballEnabled = metaballEnabled;
            TheoremConfig.simplifyWireframe = simplifyWireframe;
            TheoremConfig.wireframeCrossLines = wireframeCrossLines;
            TheoremConfig.wireframeRainbow = wireframeRainbow;
            TheoremConfig.wireframeRainbowPerEdge = wireframeRainbowPerEdge;
            TheoremConfig.wireframeRainbowSpeed = wireframeRainbowSpeed;
            TheoremConfig.modellingCrossLines = modellingCrossLines;
            TheoremConfig.modellingLineWidth = modellingLineWidth;
            TheoremConfig.modellingColorR = modellingColorR;
            TheoremConfig.modellingColorG = modellingColorG;
            TheoremConfig.modellingColorB = modellingColorB;
            TheoremConfig.modellingInactiveR = modellingInactiveR;
            TheoremConfig.modellingInactiveG = modellingInactiveG;
            TheoremConfig.modellingInactiveB = modellingInactiveB;
            TheoremConfig.modellingRainbow = modellingRainbow;
            TheoremConfig.modellingRainbowPerEdge = modellingRainbowPerEdge;
            TheoremConfig.modellingRainbowSpeed = modellingRainbowSpeed;
            // 旧配置没有该键时默认常规细分；非法值由 setter 回退。
            TheoremConfig.setModellingSubdivisionMode(modellingSubdivisionMode);
            TheoremConfig.aetherflowCrossLines = aetherflowCrossLines;
            TheoremConfig.aetherflowLineWidth = aetherflowLineWidth;
            TheoremConfig.aetherflowColorR = aetherflowColorR;
            TheoremConfig.aetherflowColorG = aetherflowColorG;
            TheoremConfig.aetherflowColorB = aetherflowColorB;
            TheoremConfig.aetherflowInactiveR = aetherflowInactiveR;
            TheoremConfig.aetherflowInactiveG = aetherflowInactiveG;
            TheoremConfig.aetherflowInactiveB = aetherflowInactiveB;
            TheoremConfig.aetherflowRainbow = aetherflowRainbow;
            TheoremConfig.aetherflowRainbowPerEdge = aetherflowRainbowPerEdge;
            TheoremConfig.aetherflowRainbowSpeed = aetherflowRainbowSpeed;
            TheoremConfig.aetherflowRepelColorR = aetherflowRepelColorR;
            TheoremConfig.aetherflowRepelColorG = aetherflowRepelColorG;
            TheoremConfig.aetherflowRepelColorB = aetherflowRepelColorB;
            TheoremConfig.aetherflowRepelInactiveR = aetherflowRepelInactiveR;
            TheoremConfig.aetherflowRepelInactiveG = aetherflowRepelInactiveG;
            TheoremConfig.aetherflowRepelInactiveB = aetherflowRepelInactiveB;
            TheoremConfig.aetherflowRepelLineWidth = aetherflowRepelLineWidth;
            TheoremConfig.aetherflowRepelCrossLines = aetherflowRepelCrossLines;
            TheoremConfig.revShowAxis = revShowAxis;
            TheoremConfig.revAxisColorR = revAxisColorR;
            TheoremConfig.revAxisColorG = revAxisColorG;
            TheoremConfig.revAxisColorB = revAxisColorB;
            TheoremConfig.revAxisLineWidth = revAxisLineWidth;
            TheoremConfig.revAxisRainbow = revAxisRainbow;
            TheoremConfig.revAxisRainbowSpeed = revAxisRainbowSpeed;
            TheoremConfig.revAxisCrossLines = revAxisCrossLines;
            TheoremConfig.unifiedNormals = unifiedNormals;
            TheoremConfig.shapeWeight = shapeWeight;
            TheoremConfig.paletteExcludeFluid = paletteExcludeFluid;
            TheoremConfig.paletteExcludeGlass = paletteExcludeGlass;
            TheoremConfig.paletteExcludeLuminous = paletteExcludeLuminous;
            TheoremConfig.wireframeLineWidth = wireframeLineWidth;
        TheoremConfig.importPreviewEdgeLimit = importPreviewEdgeLimit;
            TheoremConfig.wireColorR = wireColorR;
            TheoremConfig.wireColorG = wireColorG;
            TheoremConfig.wireColorB = wireColorB;
            TheoremConfig.wireInactiveR = wireInactiveR;
            TheoremConfig.wireInactiveG = wireInactiveG;
            TheoremConfig.wireInactiveB = wireInactiveB;
            TheoremConfig.uiShowDebug = uiShowDebug;
            TheoremConfig.uiShowAdvanced = uiShowAdvanced;
            TheoremConfig.uiShowKeepOnExecute = uiShowKeepOnExecute;
            TheoremConfig.uiShowVariant = uiShowVariant;
            TheoremConfig.orthoRenderEnabled = orthoRenderEnabled;
            TheoremConfig.ideBrowserWidth = ideBrowserWidth;
            TheoremConfig.ideOutputRatio = ideOutputRatio;
            TheoremConfig.assemLeftWidth = assemLeftWidth;
            TheoremConfig.assemRightWidth = assemRightWidth;
            TheoremConfig.assemStatusHeight = assemStatusHeight;
            TheoremConfig.nodeGraphLibraryWidth = nodeGraphLibraryWidth;
            TheoremConfig.nodeGraphSnap = nodeGraphSnap;
            TheoremConfig.nodeGraphPreviews = nodeGraphPreviews;
            TheoremConfig.nodeGraphGridSize = nodeGraphGridSize;
            TheoremConfig.keySave = keySave;
            TheoremConfig.keySaveAll = keySaveAll;
            TheoremConfig.keyFind = keyFind;
            TheoremConfig.liveCheck = liveCheck;
        }
    }
}
