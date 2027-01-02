package com.theorem.tools;

import java.util.*;
import net.minecraft.world.InteractionResult;

import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.tools.Tool;
import com.moulberry.axiom.tools.ToolManager;
import com.moulberry.axiom.tools.modelling.GizmoList;
import com.moulberry.axiom.world_modification.undo.AdditionalUndoOperation;

import com.github.quickhull3d.Point3d;
import com.github.quickhull3d.QuickHull3D;

import com.theorem.i18n.I18n;
import com.theorem.ide.TheoremConfig;
import com.theorem.fluid.FluidBinding;
import com.theorem.fluid.FluidRenderer;
import com.theorem.fluid.FluidScene;
import com.theorem.physics.ClothScene;
import com.theorem.physics.PhysicsBinding;
import com.theorem.tools.shared.CurveMath;
import com.theorem.tools.shared.MeshBuilder;
import com.theorem.tools.shared.ToolPresetWidget;
import com.theorem.tools.shared.VoxelizationHelper;

import com.theorem.ui.ImGuiSafe;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.flag.ImGuiCol;

import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.phys.Vec3;

public class ModellingTool extends AbstractVoxelTool {

    enum Mode { FLAT, CATMULL_ROM, BEZIER, CONVEX, SURFACE, TRI_STRIP, TRI_FAN, REVOLUTION, RULED }

    public ModellingTool(char iconChar) {
        super(iconChar);
    }

    /** 网格生成引擎:参数与网格缓存在此,壳 UI/交互经其读写。 */
    final ModellingMeshEngine engine = new ModellingMeshEngine(gizmoList);

    // ---- 曲面布料模拟（MVP；运行状态不持久化，参数随设置/预设保存）----
    /** 布料控制页是否打开；与 ShapeTool 的刚体物理页一样，打开时用独立页面替换建模面板。 */
    private boolean clothPageOpen = false;
    private ClothScene clothScene = null;
    private String clothError = null;
    private int clothBuiltHash = 0;
    private int clothBuiltPinMode = -1;
    private int clothPinMode = ClothScene.PIN_TOP_EDGE;
    private float clothGravity = 9.81f;
    private float clothWindX = 0f;
    private float clothWindY = 0f;
    private float clothWindZ = 0f;
    private float clothDamping = 0.05f;
    private float clothFriction = 0.5f;
    private float clothThickness = 0.02f;
    private float clothStretchStiffness = 0.9f;
    private float clothBendStiffness = 0.25f;
    private int clothSubsteps = 8;
    private int clothIterations = 1;
    /** 布料自碰撞（顶点-三角形/边-边/边-三角形穿越）；实验性功能，默认关闭。 */
    private boolean clothSelfCollision = false;
    /** 自碰撞库仑摩擦（0..1）。 */
    private float clothSelfFriction = 0.35f;
    /**
     * GPU 布料求解（实验性，默认开启）：中大分辨率（原生层阈值默认 2000 粒子 ≈ 49×49）在
     * GPU 可用时使用 wgpu 求解；小规模/失败自动回退 CPU。切换会重建场景。
     */
    private boolean clothGpu = true;
    /** 游戏内布料粒子上限：如 64 格见方曲面最高可到 8 档（66,049 粒子）；更大的曲面/9–10 档超限时提示，仅用于预览/体素化。 */
    private static final int CLOTH_SAFE_PARTICLE_LIMIT = 70_000;
    /** 细分档位重标定版本（第十八阶段：新 5 档 = 旧 1 档、新 10 档 = 旧 6 档）；旧 NBT/预设缺此键时档位 +4。 */
    private static final int SUBDIV_SCALE_VERSION = 2;
    private static final int SUBDIV_SCALE_OFFSET = 4;
    /** 建模预览 LOD：顶面超过该顶点数时不再提取全部边/粗线带网格，改用抽样的动态 LINES 预览。 */
    private static final int PREVIEW_LOD_VERTEX_THRESHOLD = 12_000;
    private static final int PREVIEW_LOD_EDGE_BUDGET = 180_000;
    private long[] previewLodEdges;
    private int previewLodHash;
    /** 固定姿态所属的客户端世界；换世界/重连后首次渲染时自动丢弃（避免旧坐标写入新世界）。 */
    private net.minecraft.client.multiplayer.ClientLevel frozenWorld;
    private static final float CLOTH_COLOR_R = 0.32f;
    private static final float CLOTH_COLOR_G = 0.78f;
    private static final float CLOTH_COLOR_B = 0.95f;

    // ---- 流体模拟（wgpu FLIP；运行状态不持久化，参数随设置/预设保存）----
    /** 流体控制页是否打开；与布料页互斥，打开期间用独立页面替换建模面板。 */
    private boolean fluidPageOpen = false;
    private FluidScene fluidScene = null;
    private String fluidError = null;
    /** 场景所属客户端世界；换世界/重连后首次渲染或显示面板时释放旧场景（避免旧坐标/旧 GPU 会话）。 */
    private net.minecraft.client.multiplayer.ClientLevel fluidWorld = null;
    /** 运行中修改了域/预设/世界方块/分辨率：参数已写入字段，需重置场景后生效。 */
    private boolean fluidNeedsRebuild = false;
    /** 当前场景中心（运行时坐标，不写 NBT）；重置保持中心，重新开始按玩家站位重新定位。 */
    private double fluidCenterX = 0.0, fluidCenterY = 64.0, fluidCenterZ = 0.0;
    private boolean fluidHasCenter = false;
    // 可持久化流体参数（NBT 键 fluid*；旧存档缺键用默认值）。
    private FluidScene.Preset fluidPreset = FluidScene.Preset.POOL;
    private float fluidWidth = 16f;
    private float fluidHeight = 12f;
    private float fluidDepth = 12f;
    private float fluidCellSize = 0.20f;
    /** 独立的流区域：相对域最小角的偏移与尺寸（格/米）。修改域不会自动改写这里。 */
    private float fluidFlowMinX = FLUID_POOL_DEFAULT_FLOW.minX();
    private float fluidFlowMinY = FLUID_POOL_DEFAULT_FLOW.minY();
    private float fluidFlowMinZ = FLUID_POOL_DEFAULT_FLOW.minZ();
    private float fluidFlowWidth = FLUID_POOL_DEFAULT_FLOW.width();
    private float fluidFlowHeight = FLUID_POOL_DEFAULT_FLOW.height();
    private float fluidFlowDepth = FLUID_POOL_DEFAULT_FLOW.depth();
    /** 烘焙（录制）帧数，含当前帧；实际上限由 FluidScene 的烘焙内存预算决定。 */
    private int fluidBakeFrames = 180;
    private boolean fluidUseWorldBoxes = false;
    private float fluidGravity = 9.81f;
    private float fluidWindX = 0f;
    private float fluidWindY = 0f;
    private float fluidWindZ = 0f;
    private float fluidViscosity = 0f;
    private float fluidFlipRatio = 0.97f;
    private int fluidIterations = 32;
    private float fluidSorOmega = 1.7f;
    private float fluidDensityCorrection = 0.25f;
    private float fluidMaxSpeed = 20f;
    private int fluidSubsteps = 2;
    private float fluidFoamThreshold = 3.5f;
    private float fluidFoamGain = 0.10f;
    private float fluidFoamDecay = 0.90f;
    private static final float FLUID_WIND_LIMIT = 10f;
    private static final int FLUID_BAKE_FRAMES_DEFAULT = 180;
    /** 与 FluidScene v21 默认 POOL 场景逐位一致的默认流区域；UI 新实例的初始值。 */
    private static final FluidScene.FlowRegion FLUID_POOL_DEFAULT_FLOW =
        FluidScene.defaultFlowRegion(FluidScene.Preset.POOL, 16f, 12f, 12f, 0.20f);

    private final ToolPresetWidget presetWidget = new ToolPresetWidget("modelling",
        tag -> { loadSettings(tag); },
        () -> { CompoundTag tag = new CompoundTag(); writeSettings(tag); return tag; });

    @Override public String name() { return I18n.get("tool.modelling.name"); }
    @Override public void writeSettings(CompoundTag tag) {
        writeCommonSettings(tag);
        tag.putBoolean("thickenAlongNormal", engine.thickenAlongNormal);
        tag.putInt("subdivScale", SUBDIV_SCALE_VERSION);
        tag.putInt("bezierSubdivLevel", engine.bezierSubdivLevel);
        tag.putInt("flatSubdivLevel", engine.flatSubdivLevel);
        tag.putInt("catmullRomSubdivLevel", engine.catmullRomSubdivLevel);
        tag.putInt("revSegments", engine.revSegments);
        tag.putBoolean("revSmoothProfile", engine.revSmoothProfile);
        tag.putInt("revSubdivLevel", engine.revSubdivLevel);
        tag.putFloat("revStartAngle", engine.revStartAngle);
        tag.putFloat("revEndAngle", engine.revEndAngle);
        tag.putBoolean("ruledSmooth", engine.ruledSmooth);
        tag.putInt("ruledSubdivLevel", engine.ruledSubdivLevel);
        // 曲面程序化模板 + 通用调制
        tag.putString("surfaceStyle", engine.surfaceStyle.name());
        tag.putFloat("styleSpacingU", engine.styleSpacingU);
        tag.putFloat("styleSpacingV", engine.styleSpacingV);
        tag.putFloat("styleBeamWidth", engine.styleBeamWidth);
        tag.putString("styleAxisMode", engine.styleAxisMode.name());
        tag.putString("styleBraceMode", engine.styleBraceMode.name());
        tag.putInt("stylePostSpacing", engine.stylePostSpacing);
        tag.putFloat("styleEdgeScale", engine.styleEdgeScale);
        tag.putInt("styleBarSides", engine.styleBarSides);
        tag.putFloat("styleTrussDepth", engine.styleTrussDepth);
        tag.putBoolean("styleWave", engine.styleWave);
        tag.putString("styleWaveDir", engine.styleWaveDir.name());
        tag.putFloat("styleWaveAmp", engine.styleWaveAmp);
        tag.putFloat("styleWaveFreqU", engine.styleWaveFreqU);
        tag.putFloat("styleWaveFreqV", engine.styleWaveFreqV);
        tag.putFloat("styleWavePhase", engine.styleWavePhase);
        // v3 模板参数
        tag.putFloat("louverAngle", engine.louverAngle);
        tag.putFloat("louverWidth", engine.louverWidth);
        tag.putFloat("shingleTileW", engine.shingleTileW);
        tag.putFloat("shingleTileH", engine.shingleTileH);
        tag.putFloat("shingleOverlap", engine.shingleOverlap);
        tag.putFloat("shingleTaper", engine.shingleTaper);
        tag.putFloat("shingleLift", engine.shingleLift);
        tag.putFloat("shingleStagger", engine.shingleStagger);
        tag.putFloat("honeyRadius", engine.honeyRadius);
        tag.putFloat("honeyRotate", engine.honeyRotate);
        tag.putFloat("honeyWall", engine.honeyWall);
        tag.putFloat("honeyDepth", engine.honeyDepth);
        tag.putFloat("weaveWidth", engine.weaveWidth);
        tag.putFloat("weaveAmp", engine.weaveAmp);
        tag.putInt("spiralStrands", engine.spiralStrands);
        tag.putFloat("spiralPitch", engine.spiralPitch);
        tag.putBoolean("spiralCw", engine.spiralCw);
        // 布料模拟参数（运行状态不持久化）
        tag.putInt("clothPinMode", clothPinMode);
        tag.putFloat("clothGravity", clothGravity);
        tag.putFloat("clothWindX", clothWindX);
        tag.putFloat("clothWindY", clothWindY);
        tag.putFloat("clothWindZ", clothWindZ);
        tag.putFloat("clothDamping", clothDamping);
        tag.putFloat("clothFriction", clothFriction);
        tag.putFloat("clothThickness", clothThickness);
        tag.putFloat("clothStretchStiffness", clothStretchStiffness);
        tag.putFloat("clothBendStiffness", clothBendStiffness);
        tag.putInt("clothSubsteps", clothSubsteps);
        tag.putInt("clothIterations", clothIterations);
        tag.putBoolean("clothSelfCollision", clothSelfCollision);
        tag.putFloat("clothSelfFriction", clothSelfFriction);
        tag.putBoolean("clothGpu", clothGpu);
        // 流体模拟参数（运行态场景/粒子/中心/暂停不持久化；预设只保存静态参数）
        tag.putInt("fluidPreset", fluidPreset.ordinal());
        tag.putFloat("fluidWidth", fluidWidth);
        tag.putFloat("fluidHeight", fluidHeight);
        tag.putFloat("fluidDepth", fluidDepth);
        tag.putFloat("fluidCellSize", fluidCellSize);
        tag.putFloat("fluidFlowMinX", fluidFlowMinX);
        tag.putFloat("fluidFlowMinY", fluidFlowMinY);
        tag.putFloat("fluidFlowMinZ", fluidFlowMinZ);
        tag.putFloat("fluidFlowWidth", fluidFlowWidth);
        tag.putFloat("fluidFlowHeight", fluidFlowHeight);
        tag.putFloat("fluidFlowDepth", fluidFlowDepth);
        tag.putInt("fluidBakeFrames", fluidBakeFrames);
        tag.putBoolean("fluidUseWorldBoxes", fluidUseWorldBoxes);
        tag.putFloat("fluidGravity", fluidGravity);
        tag.putFloat("fluidWindX", fluidWindX);
        tag.putFloat("fluidWindY", fluidWindY);
        tag.putFloat("fluidWindZ", fluidWindZ);
        tag.putFloat("fluidViscosity", fluidViscosity);
        tag.putFloat("fluidFlipRatio", fluidFlipRatio);
        tag.putInt("fluidIterations", fluidIterations);
        tag.putFloat("fluidSorOmega", fluidSorOmega);
        tag.putFloat("fluidDensityCorrection", fluidDensityCorrection);
        tag.putFloat("fluidMaxSpeed", fluidMaxSpeed);
        tag.putInt("fluidSubsteps", fluidSubsteps);
        tag.putFloat("fluidFoamThreshold", fluidFoamThreshold);
        tag.putFloat("fluidFoamGain", fluidFoamGain);
        tag.putFloat("fluidFoamDecay", fluidFoamDecay);
    }
    @Override public void loadSettings(CompoundTag tag) {
        loadCommonSettings(tag);
        engine.thickenAlongNormal = tag.getBooleanOr("thickenAlongNormal", true);
        boolean legacySubdivScale = tag.getIntOr("subdivScale", 1) < SUBDIV_SCALE_VERSION;
        engine.bezierSubdivLevel = migrateSubdivLevel(
            tag.getIntOr("bezierSubdivLevel", legacySubdivScale ? 3 : 7), legacySubdivScale);
        engine.flatSubdivLevel = migrateSubdivLevel(
            tag.getIntOr("flatSubdivLevel", legacySubdivScale ? 4 : 8), legacySubdivScale);
        engine.catmullRomSubdivLevel = migrateSubdivLevel(
            tag.getIntOr("catmullRomSubdivLevel", legacySubdivScale ? 3 : 7), legacySubdivScale);
        engine.revSegments = tag.getIntOr("revSegments", 16);
        engine.revSmoothProfile = tag.getBooleanOr("revSmoothProfile", true);
        engine.revSubdivLevel = migrateSubdivLevel(
            tag.getIntOr("revSubdivLevel", legacySubdivScale ? 3 : 7), legacySubdivScale);
        engine.revStartAngle = tag.getFloatOr("revStartAngle", 0f);
        engine.revEndAngle = tag.getFloatOr("revEndAngle", 360f);
        engine.ruledSmooth = tag.getBooleanOr("ruledSmooth", true);
        engine.ruledSubdivLevel = migrateSubdivLevel(
            tag.getIntOr("ruledSubdivLevel", legacySubdivScale ? 3 : 7), legacySubdivScale);
        String styleKey = tag.getStringOr("surfaceStyle", ModellingMeshEngine.SurfaceStyle.SOLID.name());
        engine.surfaceStyle = ModellingMeshEngine.SurfaceStyle.SOLID;
        for (ModellingMeshEngine.SurfaceStyle s : ModellingMeshEngine.SurfaceStyle.values()) {
            if (s.name().equals(styleKey)) { engine.surfaceStyle = s; break; }
        }
        engine.styleSpacingU = tag.getFloatOr("styleSpacingU", tag.getFloatOr("styleSpacing", 4.0f));
        engine.styleSpacingV = tag.getFloatOr("styleSpacingV", tag.getFloatOr("styleSpacing", 4.0f));
        engine.styleBeamWidth = tag.getFloatOr("styleBeamWidth", 1.0f);
        engine.styleAxisMode = parseAxisMode(tag.getStringOr("styleAxisMode", "BOTH"));
        String legacyBrace = tag.getBooleanOr("styleDiagonals", true) ? "ZIGZAG" : "NONE";
        engine.styleBraceMode = parseBraceMode(tag.getStringOr("styleBraceMode", legacyBrace));
        engine.stylePostSpacing = tag.getIntOr("stylePostSpacing", 1);
        engine.styleEdgeScale = tag.getFloatOr("styleEdgeScale", 1.0f);
        engine.styleBarSides = tag.getIntOr("styleBarSides", 4);
        engine.styleTrussDepth = tag.getFloatOr("styleTrussDepth", 2.0f);
        engine.styleWave = tag.getBooleanOr("styleWave", false);
        engine.styleWaveDir = parseWaveDir(tag.getStringOr("styleWaveDir", "NORMAL"));
        engine.styleWaveAmp = tag.getFloatOr("styleWaveAmp", 1.5f);
        engine.styleWaveFreqU = tag.getFloatOr("styleWaveFreqU", 2.0f);
        engine.styleWaveFreqV = tag.getFloatOr("styleWaveFreqV", 2.0f);
        engine.styleWavePhase = tag.getFloatOr("styleWavePhase", 0.0f);
        // v3 模板参数
        engine.louverAngle = tag.getFloatOr("louverAngle", 30.0f);
        engine.louverWidth = tag.getFloatOr("louverWidth", 2.5f);
        engine.shingleTileW = tag.getFloatOr("shingleTileW", 3.0f);
        engine.shingleTileH = tag.getFloatOr("shingleTileH", 4.0f);
        engine.shingleOverlap = tag.getFloatOr("shingleOverlap", 0.5f);
        engine.shingleTaper = tag.getFloatOr("shingleTaper", 0.55f);
        engine.shingleLift = tag.getFloatOr("shingleLift", 0.8f);
        engine.shingleStagger = tag.getFloatOr("shingleStagger", 0.5f);
        engine.honeyRadius = tag.getFloatOr("honeyRadius", 2.5f);
        engine.honeyRotate = tag.getFloatOr("honeyRotate", 0.0f);
        engine.honeyWall = tag.getFloatOr("honeyWall", 0.4f);
        engine.honeyDepth = tag.getFloatOr("honeyDepth", 5.0f);
        engine.weaveWidth = tag.getFloatOr("weaveWidth", 3.0f);
        engine.weaveAmp = tag.getFloatOr("weaveAmp", 1.0f);
        engine.spiralStrands = tag.getIntOr("spiralStrands", 2);
        engine.spiralPitch = tag.getFloatOr("spiralPitch", 8.0f);
        engine.spiralCw = tag.getBooleanOr("spiralCw", true);
        clothPinMode = Math.max(0, Math.min(ClothScene.PIN_COUNT - 1,
            tag.getIntOr("clothPinMode", ClothScene.PIN_TOP_EDGE)));
        clothGravity = Math.max(0f, tag.getFloatOr("clothGravity", 9.81f));
        clothWindX = tag.getFloatOr("clothWindX", 0f);
        clothWindY = tag.getFloatOr("clothWindY", 0f);
        clothWindZ = tag.getFloatOr("clothWindZ", 0f);
        clothDamping = Math.max(0f, tag.getFloatOr("clothDamping", 0.05f));
        clothFriction = Math.max(0f, Math.min(1f, tag.getFloatOr("clothFriction", 0.5f)));
        clothThickness = Math.max(0f, tag.getFloatOr("clothThickness", 0.02f));
        clothStretchStiffness = Math.max(0f, Math.min(1f, tag.getFloatOr("clothStretchStiffness", 0.9f)));
        clothBendStiffness = Math.max(0f, Math.min(1f, tag.getFloatOr("clothBendStiffness", 0.25f)));
        // 生产路径最少 4 子步：33×33 高分辨率布在 1–2 子步下默认刚度会被拉长 1.5–1.8×，
        // 且薄方块更容易被穿透；FFI/Rust API 仍支持 1..16 以便测试与后续调参。
        clothSubsteps = Math.max(4, Math.min(16, tag.getIntOr("clothSubsteps", 8)));
        clothIterations = Math.max(1, Math.min(8, tag.getIntOr("clothIterations", 1)));
        clothSelfCollision = tag.getBooleanOr("clothSelfCollision", false);
        clothSelfFriction = Math.max(0f, Math.min(1f, tag.getFloatOr("clothSelfFriction", 0.35f)));
        clothGpu = tag.getBooleanOr("clothGpu", true);
        // 流体参数：缺失键用默认值，读取后逐项 clamp（NaN/Inf 回退默认值）。
        fluidPreset = fluidPresetFromOrdinal(tag.getIntOr("fluidPreset", 0));
        fluidWidth = fluidPositive(tag.getFloatOr("fluidWidth", 16f), 16f);
        fluidHeight = fluidPositive(tag.getFloatOr("fluidHeight", 12f), 12f);
        fluidDepth = fluidPositive(tag.getFloatOr("fluidDepth", 12f), 12f);
        fluidCellSize = fluidPositive(tag.getFloatOr("fluidCellSize", 0.20f), 0.20f);
        // 旧 NBT 没有流区域键：以旧版“域/预设推导种子”的公式作为缺省，保证旧存档行为不变。
        FluidScene.FlowRegion flowDefault;
        try {
            flowDefault = FluidScene.defaultFlowRegion(
                fluidPreset, fluidWidth, fluidHeight, fluidDepth, fluidCellSize);
        } catch (IllegalArgumentException e) {
            flowDefault = FLUID_POOL_DEFAULT_FLOW;
        }
        fluidFlowMinX = fluidNonNegative(tag.getFloatOr("fluidFlowMinX", flowDefault.minX()), flowDefault.minX());
        fluidFlowMinY = fluidNonNegative(tag.getFloatOr("fluidFlowMinY", flowDefault.minY()), flowDefault.minY());
        fluidFlowMinZ = fluidNonNegative(tag.getFloatOr("fluidFlowMinZ", flowDefault.minZ()), flowDefault.minZ());
        fluidFlowWidth = fluidPositive(tag.getFloatOr("fluidFlowWidth", flowDefault.width()), flowDefault.width());
        fluidFlowHeight = fluidPositive(tag.getFloatOr("fluidFlowHeight", flowDefault.height()), flowDefault.height());
        fluidFlowDepth = fluidPositive(tag.getFloatOr("fluidFlowDepth", flowDefault.depth()), flowDefault.depth());
        fluidBakeFrames = Math.max(1, tag.getIntOr("fluidBakeFrames", FLUID_BAKE_FRAMES_DEFAULT));
        fluidUseWorldBoxes = tag.getBooleanOr("fluidUseWorldBoxes", false);
        fluidGravity = fluidClamp(tag.getFloatOr("fluidGravity", 9.81f), 0f, 30f, 9.81f);
        fluidWindX = fluidClamp(tag.getFloatOr("fluidWindX", 0f), -FLUID_WIND_LIMIT, FLUID_WIND_LIMIT, 0f);
        fluidWindY = fluidClamp(tag.getFloatOr("fluidWindY", 0f), -FLUID_WIND_LIMIT, FLUID_WIND_LIMIT, 0f);
        fluidWindZ = fluidClamp(tag.getFloatOr("fluidWindZ", 0f), -FLUID_WIND_LIMIT, FLUID_WIND_LIMIT, 0f);
        fluidViscosity = fluidClamp(tag.getFloatOr("fluidViscosity", 0f), 0f, 2f, 0f);
        fluidFlipRatio = fluidClamp(tag.getFloatOr("fluidFlipRatio", 0.97f), 0f, 1f, 0.97f);
        fluidIterations = Math.max(10, Math.min(120, tag.getIntOr("fluidIterations", 32)));
        fluidSorOmega = fluidClamp(tag.getFloatOr("fluidSorOmega", 1.7f), 1.0f, 1.95f, 1.7f);
        fluidDensityCorrection = fluidClamp(tag.getFloatOr("fluidDensityCorrection", 0.25f), 0f, 1f, 0.25f);
        fluidMaxSpeed = fluidClamp(tag.getFloatOr("fluidMaxSpeed", 20f), 5f, 40f, 20f);
        fluidSubsteps = Math.max(1, Math.min(4, tag.getIntOr("fluidSubsteps", 2)));
        fluidFoamThreshold = fluidClamp(tag.getFloatOr("fluidFoamThreshold", 3.5f), 0f, 10f, 3.5f);
        fluidFoamGain = fluidClamp(tag.getFloatOr("fluidFoamGain", 0.10f), 0f, 1f, 0.10f);
        fluidFoamDecay = fluidClamp(tag.getFloatOr("fluidFoamDecay", 0.90f), 0f, 1f, 0.90f);
        if (fluidScene != null) fluidNeedsRebuild = true;
    }

    @Override
    public void render(AxiomWorldRenderContext ctx) {
        discardFrozenIfWorldChanged();
        discardFluidIfWorldChanged();
        if (engine.hasFrozenCloth()) {
            // 固定后的布料是静态工作网格：只画线框预览，不显示控制点/射线高亮。
            drawWireframe(ctx);
            return;
        }
        if (fluidPageOpen) {
            if (fluidScene != null) {
                renderFluid(ctx);
            } else {
                updateGizmoPositions(ctx);
                drawWireframe(ctx);
            }
            return;
        }
        if (clothPageOpen) {
            if (clothScene != null) {
                renderCloth(ctx);
            } else {
                updateGizmoPositions(ctx);
                drawWireframe(ctx);
            }
            return;
        }
        if (engine.mode == Mode.BEZIER || engine.mode == Mode.FLAT || engine.mode == Mode.CATMULL_ROM || engine.mode == Mode.RULED) {
            for (var col : engine.gridColumns) {
                col.updateGizmos(ctx);
                col.renderGizmos(ctx);
            }
        } else {
            gizmoList.updateGizmos(ctx);
            gizmoList.renderGizmos(ctx);
        }
        drawWireframe(ctx);
        var hit = Tool.raycastBlock();
        if (hit != null) Tool.renderRaycastOverlay(ctx, hit);
    }

    /** 只更新控制点插值，不绘制句柄：布料控制页空闲预览保留静态线框（与刚体物理页一致）。 */
    private void updateGizmoPositions(AxiomWorldRenderContext ctx) {
        if (engine.mode == Mode.BEZIER || engine.mode == Mode.FLAT || engine.mode == Mode.CATMULL_ROM || engine.mode == Mode.RULED) {
            for (var col : engine.gridColumns) col.updateGizmos(ctx);
        } else {
            gizmoList.updateGizmos(ctx);
        }
    }

    private void drawWireframe(AxiomWorldRenderContext ctx) {
        if (!engine.hasFrozenCloth() && engine.mode == Mode.REVOLUTION
                && gizmoList.getGizmos().size() >= 2 && com.theorem.ide.TheoremConfig.isRevShowAxis()) {
            Vec3 ax0 = gizmoList.getGizmos().get(0).getInterpPosition();
            Vec3 ax1 = gizmoList.getGizmos().get(1).getInterpPosition();
            var axisVerts = new Point3d[]{new Point3d(ax0.x, ax0.y, ax0.z), new Point3d(ax1.x, ax1.y, ax1.z)};
            var axisEdge = Collections.singleton(0L | (1L << 32));
            float lw = com.theorem.ide.TheoremConfig.getRevAxisLineWidth();
            float ar = com.theorem.ide.TheoremConfig.getRevAxisColorR();
            float ag = com.theorem.ide.TheoremConfig.getRevAxisColorG();
            float ab = com.theorem.ide.TheoremConfig.getRevAxisColorB();
            com.theorem.tools.shared.WireframeUtils.renderThickEdges(ctx, axisVerts, axisEdge, ar, ag, ab, ar, ag, ab, 0.6f, lw,
                com.theorem.ide.TheoremConfig.isRevAxisCrossLines(), com.theorem.ide.TheoremConfig.isRevAxisRainbow(), false,
                com.theorem.ide.TheoremConfig.getRevAxisRainbowSpeed());
        }
        engine.computeMesh();
        syncMeshCache();
        if (engine.cachedFaces == null || engine.cachedVertices == null) return;

        // 高细分精度（LOD）：百万级顶点时旧“全部边 + 粗线带缓存”会提取数百万条边并展开为
        // 数千万顶点，极易爆内存/卡死。此处只对真正的大网格改用：顶面抽样边（最多约 18 万条）
        // + 动态 LINES 渲染；≤12,000 顶点（例如 64 格见方 10 档的 65×65）保持旧粗线带外观。
        if (engine.sheetVerts != null && engine.sheetFaces != null && engine.sheetFaces.length > 0
                && engine.cachedVertices.length == engine.sheetVerts.length * 2
                && engine.sheetVerts.length > PREVIEW_LOD_VERTEX_THRESHOLD) {
            drawPreviewLod(ctx);
            return;
        }

        Set<Long> edges = allPairsEdges();
        if (edges == null) return;

        float lw = com.theorem.ide.TheoremConfig.getModellingLineWidth();
        float r = com.theorem.ide.TheoremConfig.getModellingColorR();
        float g = com.theorem.ide.TheoremConfig.getModellingColorG();
        float b = com.theorem.ide.TheoremConfig.getModellingColorB();
        com.theorem.tools.shared.WireframeUtils.renderThickEdges(ctx, engine.cachedVertices, edges, r, g, b, r, g, b, 0.35f, lw,
            com.theorem.ide.TheoremConfig.isModellingCrossLines(),
            com.theorem.ide.TheoremConfig.isModellingRainbow(),
            com.theorem.ide.TheoremConfig.isModellingRainbowPerEdge(),
            com.theorem.ide.TheoremConfig.getModellingRainbowSpeed());
    }

    /** 大网格建模预览：从引擎顶面抽样三角形边（按网格哈希缓存），用动态 LINES 绘制。 */
    private void drawPreviewLod(AxiomWorldRenderContext ctx) {
        Point3d[] verts = engine.sheetVerts;
        int[][] faces = engine.sheetFaces;
        if (previewLodEdges == null || previewLodHash != engine.lastGizmoHash) {
            int stride = Math.max(1, (int) Math.ceil(faces.length * 3.0 / PREVIEW_LOD_EDGE_BUDGET));
            long[] buf = new long[PREVIEW_LOD_EDGE_BUDGET + 8];
            int count = 0;
            for (int f = 0; f < faces.length && count < buf.length - 4; f += stride) {
                int[] tri = faces[f];
                for (int k = 0; k < tri.length && count < buf.length; k++) {
                    int a = tri[k];
                    int b = tri[(k + 1) % tri.length];
                    if (a == b) continue;
                    buf[count++] = a < b ? ((long) a << 32) | (b & 0xFFFFFFFFL)
                        : ((long) b << 32) | (a & 0xFFFFFFFFL);
                }
            }
            previewLodEdges = Arrays.copyOf(buf, count);
            previewLodHash = engine.lastGizmoHash;
        }
        if (previewLodEdges.length == 0) return;
        float lw = com.theorem.ide.TheoremConfig.getModellingLineWidth();
        float lineWidth = Math.max(1.0f,
            com.moulberry.axiom.utils.RenderHelper.baseLineWidth * (lw * 0.5f));
        com.theorem.tools.shared.WireframeUtils.renderDynamicEdges(ctx, verts, previewLodEdges,
            com.theorem.ide.TheoremConfig.getModellingColorR(),
            com.theorem.ide.TheoremConfig.getModellingColorG(),
            com.theorem.ide.TheoremConfig.getModellingColorB(), 0.80f, lineWidth);
    }

    /** 网格缓存同步到基类字段(调试面板/导出读取基类缓存)。 */
    private void syncMeshCache() {
        cachedVertices = engine.cachedVertices;
        cachedFaces = engine.cachedFaces;
        lastGizmoHash = engine.lastGizmoHash;
    }

    // ==================== 曲面布料模拟（MVP） ====================

    /** 退出布料控制页并结束模拟预览；不修改控制点、网格设置或世界。 */
    private void closeClothPage() {
        stopCloth();
        clothPageOpen = false;
    }

    /** 进入布料控制页；与流体页互斥（切页前释放另一页的运行态，避免双重模拟）。 */
    private void openClothPage() {
        if (fluidPageOpen || fluidScene != null) closeFluidPage();
        clothPageOpen = true;
        clothError = null;
        engine.forceComputeMesh();
        syncMeshCache();
    }

    /**
     * 把当前布料固定步姿态固化为静态工作曲面：用当前建模厚度/方向加厚，退出控制页，
     * 回到只读的“固定后的布料”面板；不修改世界。失败时保留控制页并显示错误。
     */
    private void freezeClothPose() {
        if (clothScene == null || clothScene.isFailed()) return;
        try {
            Point3d[] top = clothScene.getFixedStepVertices();
            int[][] faces = clothScene.getFaces();
            if (!engine.freezeClothPose(top, faces)) {
                clothError = I18n.get("tool.modelling.cloth_unavailable");
                return;
            }
            stopCloth(); // 清场景/错误；随后 clothPageOpen=false 退出控制页
            clothPageOpen = false;
            clothError = null;
            frozenWorld = clientLevelOrNull();
            syncMeshCache();
        } catch (RuntimeException e) {
            String message = e.getMessage() != null ? e.getMessage() : e.toString();
            clothError = I18n.get("tool.modelling.cloth_error", message);
        }
    }

    /**
     * 把固定后的布料（含当前建模厚度、调色板/变体）体素化写入世界。走
     * VoxelizationHelper 与 ModellingUndoOp，可撤销；成功后清除固定态并按
     * keepOnExecute 决定保留还是清空原控制点。
     */
    private void voxelizeFrozenCloth() {
        if (!engine.hasFrozenCloth()) return;
        try {
            engine.forceComputeMesh();
            syncMeshCache();
            if (engine.cachedVertices == null || engine.cachedFaces == null) {
                clothError = I18n.get("tool.modelling.cloth_error",
                    I18n.get("tool.modelling.cloth_voxelize_error"));
                return;
            }
            ModellingUndoOp undoOp = new ModellingUndoOp();
            VoxelizationHelper.BlockResolver resolver = (x, y, z, ty, fill) -> palette.resolve(ty);
            int[] result = VoxelizationHelper.executeVoxel(
                engine.cachedVertices, engine.cachedFaces, false,
                variants, debug, resolver, undoOp);
            if (result == null) {
                clothError = I18n.get("tool.modelling.cloth_error",
                    I18n.get("tool.modelling.cloth_voxelize_error"));
                return;
            }
            engine.clearFrozenCloth();
            frozenWorld = null;
            clothError = null;
            syncMeshCache();
            if (keepOnExecute) {
                dropGizmoHistory();
            } else {
                clearGizmosAndHistory();
                engine.gridColumns.clear();
                engine.activeColumnIdx = -1;
            }
        } catch (RuntimeException e) {
            String message = e.getMessage() != null ? e.getMessage() : e.toString();
            clothError = I18n.get("tool.modelling.cloth_error", message);
        }
    }

    /** 用当前引擎顶面网格与布料参数（重新）创建 ClothScene。 */
    private void startCloth() {
        clothError = null;
        if (clothScene != null) {
            clothScene.dispose();
            clothScene = null;
        }
        try {
            engine.forceComputeMesh();
            syncMeshCache();
            if (engine.sheetVerts == null || engine.sheetFaces == null) {
                clothScene = null;
                clothError = I18n.get("tool.modelling.cloth_unavailable");
                return;
            }
            if (engine.sheetVerts.length > CLOTH_SAFE_PARTICLE_LIMIT) {
                clothScene = null;
                clothError = I18n.get("tool.modelling.cloth_too_many",
                    engine.sheetVerts.length, CLOTH_SAFE_PARTICLE_LIMIT);
                return;
            }
            ClothScene scene = new ClothScene(engine.sheetVerts, engine.sheetFaces, clothPinMode);
            scene.configure(clothGravity, clothWindX, clothWindY, clothWindZ, clothDamping, clothFriction,
                clothThickness, clothStretchStiffness, clothBendStiffness, clothSubsteps, clothIterations);
            scene.configureSelf(clothSelfCollision, clothSelfFriction);
            scene.setGpuEnabled(clothGpu);
            clothBuiltHash = engine.lastGizmoHash;
            clothBuiltPinMode = clothPinMode;
            clothScene = scene;
        } catch (RuntimeException e) {
            clothScene = null;
            String message = e.getMessage() != null ? e.getMessage() : e.toString();
            clothError = I18n.get("tool.modelling.cloth_error", message);
        }
    }

    /** 重置布料模拟；只保留用户手动暂停，原生错误导致的冻结不会让新场景停在暂停态。 */
    private void rebuildCloth() {
        boolean wasPaused = clothScene != null && clothScene.isPaused()
            && clothScene.getLastError() == null;
        startCloth();
        if (wasPaused && clothScene != null) clothScene.setPaused(true);
    }

    private void stopCloth() {
        if (clothScene != null) clothScene.dispose();
        clothScene = null;
        clothError = null;
        clothBuiltHash = 0;
        clothBuiltPinMode = -1;
    }

    /** 布料运行时的渲染：推进模拟并绘制插值后的布料线框（隐藏建模线框与 gizmo）。 */
    private void renderCloth(AxiomWorldRenderContext ctx) {
        if (clothScene == null) return;
        engine.computeMesh();
        syncMeshCache();
        if (engine.sheetVerts == null || engine.sheetFaces == null) {
            clothError = I18n.get("tool.modelling.cloth_unavailable");
            if (clothScene != null) clothScene.dispose();
            clothScene = null;
            return;
        }
        if (engine.lastGizmoHash != clothBuiltHash || clothPinMode != clothBuiltPinMode) {
            startCloth(); // 曲面几何/引擎参数或固定方式变化：按新顶面重建
            if (clothScene == null) return;
        }
        ClothScene scene = clothScene;
        scene.configure(clothGravity, clothWindX, clothWindY, clothWindZ, clothDamping, clothFriction,
            clothThickness, clothStretchStiffness, clothBendStiffness, clothSubsteps, clothIterations);
        scene.configureSelf(clothSelfCollision, clothSelfFriction);
        scene.setGpuEnabled(clothGpu);
        scene.advance(Minecraft.getInstance().level);
        if (scene.isFailed()) {
            clothError = I18n.get("tool.modelling.cloth_error", scene.getLastError());
            scene.dispose();
            clothScene = null;
            return;
        }
        Point3d[] verts = scene.transformedVertices(scene.getInterpolationAlpha());
        float lw = TheoremConfig.getModellingLineWidth();
        float shade = 0.92f;
        // 动态布料线框：LINES 管线（2 顶点/边、无每帧几何哈希/粗线带展开/边集合装箱）。
        float lineWidth = Math.max(1.0f,
            com.moulberry.axiom.utils.RenderHelper.baseLineWidth * (lw * 0.5f));
        com.theorem.tools.shared.WireframeUtils.renderDynamicEdges(ctx, verts, scene.getRenderEdgeKeys(),
            CLOTH_COLOR_R * shade, CLOTH_COLOR_G * shade, CLOTH_COLOR_B * shade, 0.90f, lineWidth);
    }

    private static String clothPinName(int mode) {
        return switch (mode) {
            case ClothScene.PIN_NONE -> I18n.get("tool.modelling.cloth_pin_none");
            case ClothScene.PIN_FOUR_CORNERS -> I18n.get("tool.modelling.cloth_pin_corners");
            case ClothScene.PIN_CENTER -> I18n.get("tool.modelling.cloth_pin_center");
            default -> I18n.get("tool.modelling.cloth_pin_top");
        };
    }

    // ==================== 流体模拟（wgpu FLIP） ====================

    /** 进入流体控制页；与布料页互斥（切页前关闭并释放布料运行态，避免双重模拟）。 */
    private void openFluidPage() {
        if (engine.hasFrozenCloth()) return;
        if (clothPageOpen || clothScene != null) closeClothPage();
        fluidPageOpen = true;
        fluidError = null;
        fluidNeedsRebuild = false;
        engine.forceComputeMesh();
        syncMeshCache();
    }

    /** 退出流体控制页并释放场景/错误；不修改控制点、网格设置或世界。 */
    private void closeFluidPage() {
        stopFluid();
        fluidPageOpen = false;
    }

    /** 只释放运行时场景（保留页面错误/重建标记），可重复调用。 */
    private void disposeFluidScene() {
        if (fluidScene != null) {
            try {
                fluidScene.dispose();
            } catch (Throwable ignored) {
                // dispose 约定幂等；原生释放失败也不能让工具/渲染循环崩溃。
            }
            fluidScene = null;
        }
        fluidWorld = null;
    }

    /** 用户点击「结束模拟」：释放场景并清掉错误与重建提示，页面保留。 */
    private void stopFluid() {
        disposeFluidScene();
        fluidError = null;
        fluidNeedsRebuild = false;
        fluidHasCenter = false;
    }

    /** 原生库可能缺符号或类初始化失败（LinkageError）；任何情况下都返回 false 而不是抛出。 */
    private static boolean isFluidNativeAvailable() {
        try {
            return FluidBinding.isAvailable();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static float fluidClamp(float v, float lo, float hi, float def) {
        if (!Float.isFinite(v)) return def;
        return Math.max(lo, Math.min(hi, v));
    }

    private static float fluidPositive(float v, float def) {
        return Float.isFinite(v) && v > 0f ? v : def;
    }

    private static float fluidNonNegative(float v, float def) {
        return Float.isFinite(v) && v >= 0f ? v : def;
    }

    private FluidScene.FlowRegion currentFluidFlow() {
        return new FluidScene.FlowRegion(fluidFlowMinX, fluidFlowMinY, fluidFlowMinZ,
            fluidFlowWidth, fluidFlowHeight, fluidFlowDepth);
    }

    /** 只重置流区域为该预设在当前域/格子尺寸下的默认布局；不会改动域参数。 */
    private boolean resetFluidFlowToPresetDefault() {
        try {
            FluidScene.FlowRegion flow = FluidScene.defaultFlowRegion(fluidPreset,
                fluidPositive(fluidWidth, 16f),
                fluidPositive(fluidHeight, 12f),
                fluidPositive(fluidDepth, 12f),
                fluidPositive(fluidCellSize, 0.20f));
            fluidFlowMinX = flow.minX();
            fluidFlowMinY = flow.minY();
            fluidFlowMinZ = flow.minZ();
            fluidFlowWidth = flow.width();
            fluidFlowHeight = flow.height();
            fluidFlowDepth = flow.depth();
            return true;
        } catch (IllegalArgumentException e) {
            fluidError = I18n.get("tool.modelling.fluid_invalid_grid");
            return false;
        }
    }

    private static FluidScene.Preset fluidPresetFromOrdinal(int ordinal) {
        FluidScene.Preset[] all = FluidScene.Preset.values();
        return all[Math.max(0, Math.min(all.length - 1, ordinal))];
    }

    private static String fluidPresetName(FluidScene.Preset preset) {
        return switch (preset) {
            case POOL -> I18n.get("tool.modelling.fluid_preset_pool");
            case DROP -> I18n.get("tool.modelling.fluid_preset_drop");
            case DAM -> I18n.get("tool.modelling.fluid_preset_dam");
        };
    }

    private static String fluidPresetHint(FluidScene.Preset preset) {
        return switch (preset) {
            case POOL -> I18n.get("tool.modelling.fluid_preset_hint_pool");
            case DROP -> I18n.get("tool.modelling.fluid_preset_hint_drop");
            case DAM -> I18n.get("tool.modelling.fluid_preset_hint_dam");
        };
    }

    /**
     * 默认域中心：水平放在玩家视线正前方（域深一半 + 3 格），域底位于脚下 0.5 格、竖直居中。
     * 垂直向下/向上看时改用玩家朝向（yaw）的水平分量，避免正上方看不到域。
     */
    private double[] computeFluidCenter() {
        float h = fluidPositive(fluidHeight, 12f);
        float d = fluidPositive(fluidDepth, 12f);
        try {
            Minecraft mc = Minecraft.getInstance();
            var player = mc != null ? mc.player : null;
            if (player != null) {
                Vec3 look = player.getLookAngle();
                double hx = look.x;
                double hz = look.z;
                double len = Math.sqrt(hx * hx + hz * hz);
                if (len < 1.0e-4) {
                    double yaw = Math.toRadians(player.getYRot());
                    hx = -Math.sin(yaw);
                    hz = Math.cos(yaw);
                    len = 1.0;
                }
                hx /= len;
                hz /= len;
                double distance = d * 0.5 + 3.0;
                return new double[]{
                    player.getX() + hx * distance,
                    player.getY() - 0.5 + h * 0.5,
                    player.getZ() + hz * distance
                };
            }
        } catch (Throwable ignored) {
            // 非游戏环境回退到固定中心，保证探针/无玩家场景不崩溃。
        }
        return new double[]{0.5, 64.0 - 0.5 + h * 0.5, 0.5};
    }

    /** 与 FluidScene 构造一致的网格取整（仅用于开始前预览/可表示性预检）；不可表示时返回 null。 */
    private int[] plannedFluidGrid() {
        float cell = fluidPositive(fluidCellSize, 0.20f);
        int nx = FluidScene.gridDimension(fluidWidth, cell);
        int ny = FluidScene.gridDimension(fluidHeight, cell);
        int nz = FluidScene.gridDimension(fluidDepth, cell);
        if (nx < 0 || ny < 0 || nz < 0) return null;
        long cells = FluidScene.gridCells(nx, ny, nz);
        long nodes = FluidScene.gridNodes(nx, ny, nz);
        if (cells < 0L || nodes < 0L || nodes > 0xFFFF_FFFFL) return null;
        return new int[]{nx, ny, nz};
    }

    /** 与 FluidScene 构造一致的网格取整后的实际域尺寸（米）；网格不可表示/尺寸溢出时返回 null。 */
    private float[] plannedFluidExtents() {
        int[] grid = plannedFluidGrid();
        if (grid == null) return null;
        float cell = fluidPositive(fluidCellSize, 0.20f);
        float ex = grid[0] * cell, ey = grid[1] * cell, ez = grid[2] * cell;
        if (!(Float.isFinite(ex) && Float.isFinite(ey) && Float.isFinite(ez))) return null;
        return new float[]{ex, ey, ez};
    }

    /** 把字段中的动力学/求解参数下发给场景（每帧调用安全，原生层会再次 clamp）。 */
    private void applyFluidParams(FluidScene scene) {
        scene.configure(fluidGravity, fluidWindX, fluidWindY, fluidWindZ, fluidViscosity, fluidFlipRatio,
            fluidIterations, fluidSorOmega, fluidDensityCorrection, fluidMaxSpeed, fluidSubsteps,
            fluidFoamThreshold, fluidFoamGain, fluidFoamDecay);
    }

    /** 用当前字段（重新）创建 FluidScene；recenter=true 时按玩家当前站位/朝向重新放置域中心。 */
    private void startFluid(boolean recenter) {
        fluidError = null;
        disposeFluidScene();
        fluidNeedsRebuild = false;
        if (!isFluidNativeAvailable()) {
            fluidError = I18n.get("tool.modelling.fluid_unavailable");
            return;
        }
        int[] grid = plannedFluidGrid();
        float[] plannedExtents = plannedFluidExtents();
        if (grid == null || plannedExtents == null) {
            fluidError = I18n.get("tool.modelling.fluid_invalid_grid");
            return;
        }
        FluidScene.FlowRegion flow = currentFluidFlow();
        if (!FluidScene.flowFitsDomain(fluidPreset, plannedExtents, flow)) {
            fluidError = I18n.get("tool.modelling.fluid_flow_outside_hint");
            return;
        }
        FluidScene created = null;
        try {
            if (recenter || !fluidHasCenter) {
                double[] center = computeFluidCenter();
                fluidCenterX = center[0];
                fluidCenterY = center[1];
                fluidCenterZ = center[2];
                fluidHasCenter = true;
            }
            net.minecraft.client.multiplayer.ClientLevel level = clientLevelOrNull();
            created = new FluidScene(level, fluidCenterX, fluidCenterY, fluidCenterZ,
                fluidPositive(fluidWidth, 16f),
                fluidPositive(fluidHeight, 12f),
                fluidPositive(fluidDepth, 12f),
                fluidPositive(fluidCellSize, 0.20f),
                fluidPreset, fluidUseWorldBoxes, flow);
            applyFluidParams(created);
            fluidScene = created;
            fluidWorld = level;
            fluidNeedsRebuild = false;
        } catch (Throwable t) {
            if (created != null) {
                try {
                    created.dispose();
                } catch (Throwable ignored) {
                    // 构造期间已创建会话但后续失败：尽量释放，错误仍按本地化方式显示。
                }
            }
            disposeFluidScene();
            String msg = t.getMessage() != null ? t.getMessage() : t.toString();
            if (msg.contains("flow region")) {
                fluidError = I18n.get("tool.modelling.fluid_flow_outside_hint")
                    + "\n" + I18n.get("tool.modelling.fluid_error", msg);
            } else if (msg.contains("grid") || msg.contains("particle count") || msg.contains("buffer capacity")
                || msg.contains("out of memory") || msg.contains("domain/resolution")
                || msg.contains("index range") || msg.contains("allocation")) {
                fluidError = I18n.get("tool.modelling.fluid_invalid_grid")
                    + "\n" + I18n.get("tool.modelling.fluid_error", msg);
            } else {
                fluidError = I18n.get("tool.modelling.fluid_error", msg);
            }
        }
    }

    /** 重置流体模拟：保留用户手动暂停（失败场景不保留暂停），重新查询世界方块并保持域中心。 */
    private void rebuildFluid() {
        boolean wasPaused = fluidScene != null && fluidScene.isPaused() && !fluidScene.isFailed();
        startFluid(false);
        if (wasPaused && fluidScene != null) fluidScene.setPaused(true);
    }

    /**
     * 流体运行时的渲染：暂停不步进但继续绘制最后一帧；每帧下发参数；失败释放场景并本地化报错。
     * 渲染器本身不推进模拟，因此 advanceRender 只在这里调用（紧凑回读 + 水花粒子路径）。
     */
    private void renderFluid(AxiomWorldRenderContext ctx) {
        FluidScene scene = fluidScene;
        if (scene == null) return;
        try {
            if (!scene.isFailed()) {
                applyFluidParams(scene);
                if (!scene.isPaused()) scene.advanceRender(clientLevelOrNull());
            }
            if (scene.isFailed()) {
                String msg = scene.getLastError();
                disposeFluidScene();
                fluidNeedsRebuild = false;
                fluidError = I18n.get("tool.modelling.fluid_error",
                    msg != null ? msg : "unknown");
                return;
            }
            FluidRenderer.render(ctx, scene);
        } catch (Throwable t) {
            String msg = t.getMessage() != null ? t.getMessage() : t.toString();
            disposeFluidScene();
            fluidNeedsRebuild = false;
            fluidError = I18n.get("tool.modelling.fluid_error", msg);
        }
    }

    /** 换世界/重连后释放旧世界的流体场景并退出控制页（避免旧坐标/旧 GPU 会话写入新世界）。 */
    private void discardFluidIfWorldChanged() {
        if (fluidScene == null) {
            fluidWorld = null;
            return;
        }
        net.minecraft.client.multiplayer.ClientLevel level = clientLevelOrNull();
        if (level != null && level == fluidWorld) return;
        disposeFluidScene();
        fluidNeedsRebuild = false;
        fluidError = null;
        fluidHasCenter = false;
        fluidPageOpen = false;
    }

    private static final float FLUID_TEXT_ERROR_R = 0.96f;
    private static final float FLUID_TEXT_ERROR_G = 0.42f;
    private static final float FLUID_TEXT_ERROR_B = 0.42f;
    private static final float FLUID_TEXT_WARN_R = 0.98f;
    private static final float FLUID_TEXT_WARN_G = 0.76f;
    private static final float FLUID_TEXT_WARN_B = 0.35f;
    private static final float FLUID_TEXT_OK_R = 0.48f;
    private static final float FLUID_TEXT_OK_G = 0.86f;
    private static final float FLUID_TEXT_OK_B = 0.56f;

    private static void fluidSection(String key) {
        ImGui.separator();
        ImGuiSafe.text(I18n.get(key));
    }

    private static void fluidNotice(float r, float g, float b, String text) {
        ImGui.pushStyleColor(ImGuiCol.Text, r, g, b, 1.0f);
        ImGuiSafe.textWrapped(text);
        ImGui.popStyleColor();
    }

    /** 紧跟在控件后：悬停时显示本地化 tooltip（ImGuiSafe 已转义 %）。 */
    private static void fluidTooltip(String key) {
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get(key));
    }

    /**
     * 流体控制页：结构与布料页一致——标题/说明置顶，操作区与状态紧随其后，
     * 随后按「域与世界 / 流体区域定义 / 流体与外力 / 求解器 / 泡沫」分节；每项滑条带唯一 ## 后缀和 tooltip。
     * 域、流区域、预设、世界方块或分辨率修改只打重建标记（避免拖滑条时每帧重建 GPU 会话），由重置按钮生效。
     */
    private void displayFluidPage() {
        boolean available = isFluidNativeAvailable();
        ImGuiSafe.text(I18n.get("tool.modelling.fluid_title"));
        ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_hint"));
        int[] plannedGrid = plannedFluidGrid();
        float[] plannedExtents = plannedFluidExtents();
        boolean gridOk = plannedGrid != null && plannedExtents != null;
        long plannedCells = gridOk ? FluidScene.gridCells(plannedGrid[0], plannedGrid[1], plannedGrid[2]) : 0L;
        FluidScene.FlowRegion plannedFlow = currentFluidFlow();
        boolean flowFits = gridOk && FluidScene.flowFitsDomain(fluidPreset, plannedExtents, plannedFlow);
        boolean canBuild = gridOk && flowFits;

        // ---- 运行控制：操作区置顶（错误、状态、开始/暂停/重置/结束、统计） ----
        fluidSection("tool.modelling.fluid_run");
        if (fluidError != null) {
            fluidNotice(FLUID_TEXT_ERROR_R, FLUID_TEXT_ERROR_G, FLUID_TEXT_ERROR_B, fluidError);
        }
        FluidScene scene = fluidScene;
        if (scene == null) {
            if (!gridOk) {
                fluidNotice(FLUID_TEXT_WARN_R, FLUID_TEXT_WARN_G, FLUID_TEXT_WARN_B,
                    I18n.get("tool.modelling.fluid_invalid_grid"));
            } else if (!flowFits) {
                fluidNotice(FLUID_TEXT_WARN_R, FLUID_TEXT_WARN_G, FLUID_TEXT_WARN_B,
                    I18n.get("tool.modelling.fluid_flow_outside_hint"));
            }
            ImGui.beginDisabled(!available || !canBuild);
            if (ImGui.button(I18n.get("tool.modelling.fluid_start") + "##fluid_start")) startFluid(true);
            ImGui.endDisabled();
            fluidTooltip("tool.modelling.fluid_start_hint");
            if (!available) {
                ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_unavailable"));
            } else if (gridOk) {
                ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_stats_planned",
                    plannedGrid[0], plannedGrid[1], plannedGrid[2], plannedCells));
                if (flowFits) {
                    ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_stats_flow",
                        plannedFlow.width(), plannedFlow.height(), plannedFlow.depth(),
                        plannedFlow.minX(), plannedFlow.minY(), plannedFlow.minZ()));
                }
            }
        } else {
            boolean failed = scene.isFailed();
            String state = I18n.get(failed
                ? "tool.modelling.fluid_status.failed"
                : (scene.isPaused()
                    ? "tool.modelling.fluid_status.paused"
                    : "tool.modelling.fluid_status.running"));
            if (failed) {
                fluidNotice(FLUID_TEXT_ERROR_R, FLUID_TEXT_ERROR_G, FLUID_TEXT_ERROR_B,
                    I18n.get("tool.modelling.fluid_status", state));
                fluidNotice(FLUID_TEXT_ERROR_R, FLUID_TEXT_ERROR_G, FLUID_TEXT_ERROR_B,
                    I18n.get("tool.modelling.fluid_error", String.valueOf(scene.getLastError())));
            } else if (scene.isPaused()) {
                fluidNotice(FLUID_TEXT_WARN_R, FLUID_TEXT_WARN_G, FLUID_TEXT_WARN_B,
                    I18n.get("tool.modelling.fluid_status", state));
            } else {
                fluidNotice(FLUID_TEXT_OK_R, FLUID_TEXT_OK_G, FLUID_TEXT_OK_B,
                    I18n.get("tool.modelling.fluid_status", state));
            }
            if (!failed) {
                String pauseLabel = I18n.get(scene.isPaused()
                    ? "tool.modelling.fluid_resume" : "tool.modelling.fluid_pause") + "##fluid_pause";
                if (ImGui.button(pauseLabel)) scene.setPaused(!scene.isPaused());
                fluidTooltip("tool.modelling.fluid_pause_hint");
                ImGui.sameLine();
            }
            ImGui.beginDisabled(!canBuild);
            if (ImGui.button(I18n.get("tool.modelling.fluid_reset") + "##fluid_reset")) rebuildFluid();
            ImGui.endDisabled();
            fluidTooltip("tool.modelling.fluid_reset_hint");
            ImGui.sameLine();
            if (ImGui.button(I18n.get("tool.modelling.fluid_stop") + "##fluid_stop")) stopFluid();
            fluidTooltip("tool.modelling.fluid_stop_hint");
            // 重置/结束可能已替换或释放场景：后续统计只能用当前字段。
            scene = fluidScene;
            if (scene != null) {
                ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_stats",
                    scene.nx, scene.ny, scene.nz, (long) scene.nx * scene.ny * scene.nz));
                ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_stats_particles",
                    scene.particleCount, scene.cellSize));
                ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_stats_extent",
                    scene.extents[0], scene.extents[1], scene.extents[2],
                    scene.originX + scene.extents[0] * 0.5,
                    scene.originY + scene.extents[1] * 0.5,
                    scene.originZ + scene.extents[2] * 0.5));
                ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_stats_flow",
                    scene.flow.width(), scene.flow.height(), scene.flow.depth(),
                    scene.flow.minX(), scene.flow.minY(), scene.flow.minZ()));
                ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_stats_spray",
                    scene.getSprayCount()));
                if (fluidNeedsRebuild) {
                    fluidNotice(FLUID_TEXT_WARN_R, FLUID_TEXT_WARN_G, FLUID_TEXT_WARN_B,
                        I18n.get("tool.modelling.fluid_rebuild_hint"));
                }
            }
        }

        // ---- 烘焙与回放：逐帧快照，不推进物理；主暂停按钮同样暂停烘焙/回放 ----
        fluidSection("tool.modelling.fluid_bake_section");
        FluidScene bakeScene = fluidScene;
        if (bakeScene == null) {
            ImGui.beginDisabled(true);
            ImGui.button(I18n.get("tool.modelling.fluid_bake_start") + "##fluid_bake_start");
            ImGui.endDisabled();
            ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_bake_no_scene_hint"));
        } else {
            FluidScene.BakeState bakeState = bakeScene.getBakeState();
            boolean bakeIdle = bakeState == FluidScene.BakeState.OFF;
            ImGui.beginDisabled(!bakeIdle);
            int[] bakeFrames = {fluidBakeFrames};
            if (ImGui.dragInt(I18n.get("tool.modelling.fluid_bake_frames") + "##fluid_bake_frames",
                    bakeFrames, 5f, 1, 0, "%d")) {
                fluidBakeFrames = Math.max(1, bakeFrames[0]);
            }
            ImGui.endDisabled();
            fluidTooltip("tool.modelling.fluid_bake_frames_hint");

            int maxBake = bakeScene.getBakeMaxFramesByMemory();
            long perFrame = bakeScene.getBakeBytesPerFrameEstimate();
            long budget = FluidScene.getBakeMemoryBudgetBytes();
            double totalMb = (double) Math.max(1, fluidBakeFrames) * perFrame / (1024.0 * 1024.0);
            ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_bake_estimate",
                perFrame / (1024.0 * 1024.0), fluidBakeFrames, totalMb, budget / (1024.0 * 1024.0)));
            boolean bakeFitsMemory = fluidBakeFrames <= maxBake;
            if (!bakeFitsMemory) {
                fluidNotice(FLUID_TEXT_WARN_R, FLUID_TEXT_WARN_G, FLUID_TEXT_WARN_B,
                    I18n.get("tool.modelling.fluid_bake_memory", fluidBakeFrames, totalMb,
                        budget / (1024.0 * 1024.0), maxBake));
            }

            if (bakeIdle) {
                ImGui.beginDisabled(!bakeFitsMemory || bakeScene.isFailed());
                if (ImGui.button(I18n.get("tool.modelling.fluid_bake_start") + "##fluid_bake_start")) {
                    if (bakeScene.startBake(fluidBakeFrames)) {
                        fluidError = null;
                        bakeScene.setPaused(false);
                    }
                }
                ImGui.endDisabled();
                fluidTooltip("tool.modelling.fluid_bake_start_hint");
                if (bakeScene.hasBakeFrames()) {
                    ImGui.sameLine();
                    if (ImGui.button(I18n.get("tool.modelling.fluid_bake_replay") + "##fluid_bake_replay")) {
                        fluidError = null;
                        bakeScene.replayBake();
                    }
                    fluidTooltip("tool.modelling.fluid_bake_replay_hint");
                    ImGui.sameLine();
                    if (ImGui.button(I18n.get("tool.modelling.fluid_bake_clear") + "##fluid_bake_clear")) {
                        bakeScene.clearBake();
                    }
                    fluidTooltip("tool.modelling.fluid_bake_clear_hint");
                }
            } else if (bakeState == FluidScene.BakeState.RECORDING) {
                if (ImGui.button(I18n.get("tool.modelling.fluid_bake_stop") + "##fluid_bake_stop")) {
                    bakeScene.finishBakeAndReplay();
                }
                fluidTooltip("tool.modelling.fluid_bake_stop_hint");
                ImGui.sameLine();
                if (ImGui.button(I18n.get("tool.modelling.fluid_bake_clear") + "##fluid_bake_clear")) {
                    bakeScene.clearBake();
                }
                fluidTooltip("tool.modelling.fluid_bake_clear_hint");
            } else {
                if (ImGui.button(I18n.get("tool.modelling.fluid_bake_return") + "##fluid_bake_return")) {
                    bakeScene.stopReplay();
                }
                fluidTooltip("tool.modelling.fluid_bake_return_hint");
                ImGui.sameLine();
                if (ImGui.button(I18n.get("tool.modelling.fluid_bake_clear") + "##fluid_bake_clear")) {
                    bakeScene.clearBake();
                }
                fluidTooltip("tool.modelling.fluid_bake_clear_hint");
            }
            switch (bakeState) {
                case RECORDING -> ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_bake_recording",
                    Math.min(bakeScene.getBakeFrameCount(), Math.max(1, bakeScene.getBakeTargetFrames())),
                    Math.max(1, bakeScene.getBakeTargetFrames())));
                case PLAYING -> ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_bake_playing",
                    bakeScene.getPlaybackFrame() + 1, Math.max(1, bakeScene.getBakeFrameCount())));
                default -> {
                    if (bakeScene.hasBakeFrames()) {
                        ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_bake_ready",
                            bakeScene.getBakeFrameCount(),
                            bakeScene.getBakeMemoryBytes() / (1024.0 * 1024.0)));
                    }
                }
            }
            if (bakeScene.getBakeError() != null) {
                fluidNotice(FLUID_TEXT_ERROR_R, FLUID_TEXT_ERROR_G, FLUID_TEXT_ERROR_B,
                    I18n.get("tool.modelling.fluid_bake_failed", bakeScene.getBakeError()));
            }
        }

        // ---- 域与世界 ----
        fluidSection("tool.modelling.fluid_domain");
        float[] width = {fluidWidth};
        if (ImGui.dragFloat(I18n.get("tool.modelling.fluid_width") + "##fluid_width",
                width, 0.1f, 0f, 0f, "%.2f")) {
            fluidWidth = fluidPositive(width[0], fluidWidth);
            if (fluidScene != null) fluidNeedsRebuild = true;
        }
        fluidTooltip("tool.modelling.fluid_domain_hint");
        float[] height = {fluidHeight};
        if (ImGui.dragFloat(I18n.get("tool.modelling.fluid_height") + "##fluid_height",
                height, 0.1f, 0f, 0f, "%.2f")) {
            fluidHeight = fluidPositive(height[0], fluidHeight);
            if (fluidScene != null) fluidNeedsRebuild = true;
        }
        fluidTooltip("tool.modelling.fluid_domain_hint");
        float[] depth = {fluidDepth};
        if (ImGui.dragFloat(I18n.get("tool.modelling.fluid_depth") + "##fluid_depth",
                depth, 0.1f, 0f, 0f, "%.2f")) {
            fluidDepth = fluidPositive(depth[0], fluidDepth);
            if (fluidScene != null) fluidNeedsRebuild = true;
        }
        fluidTooltip("tool.modelling.fluid_domain_hint");
        float[] cellSize = {fluidCellSize};
        if (ImGui.dragFloat(I18n.get("tool.modelling.fluid_cell_size") + "##fluid_cell_size",
                cellSize, 0.01f, 0f, 0f, "%.3f")) {
            fluidCellSize = fluidPositive(cellSize[0], fluidCellSize);
            if (fluidScene != null) fluidNeedsRebuild = true;
        }
        fluidTooltip("tool.modelling.fluid_cell_size_hint");

        boolean useWorld = fluidUseWorldBoxes;
        if (ImGui.checkbox(I18n.get("tool.modelling.fluid_use_world") + "##fluid_use_world", useWorld)) {
            fluidUseWorldBoxes = !useWorld;
            if (fluidScene != null) fluidNeedsRebuild = true;
        }
        fluidTooltip("tool.modelling.fluid_world_hint");
        ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_world_hint"));
        if (fluidPreset != FluidScene.Preset.POOL && !fluidUseWorldBoxes) {
            fluidNotice(FLUID_TEXT_WARN_R, FLUID_TEXT_WARN_G, FLUID_TEXT_WARN_B,
                I18n.get("tool.modelling.fluid_world_missing_hint"));
        }
        ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_center_hint"));
        ImGui.beginDisabled(fluidScene == null || !canBuild);
        if (ImGui.button(I18n.get("tool.modelling.fluid_refresh_world") + "##fluid_refresh_world")) {
            if (fluidScene != null) rebuildFluid();
        }
        ImGui.endDisabled();
        fluidTooltip("tool.modelling.fluid_refresh_world_hint");

        // ---- 流体区域定义（域与流分开：这里的尺寸/偏移不会随域尺寸自动变化） ----
        fluidSection("tool.modelling.fluid_flow_definition");
        if (ImGui.beginCombo("##fluid_preset",
                I18n.get("tool.modelling.fluid_preset") + ": " + fluidPresetName(fluidPreset))) {
            for (FluidScene.Preset p : FluidScene.Preset.values()) {
                if (ImGui.selectable(fluidPresetName(p), fluidPreset == p)) {
                    if (fluidPreset != p) {
                        fluidPreset = p;
                        fluidError = null;
                        resetFluidFlowToPresetDefault();
                        if (fluidScene != null) fluidNeedsRebuild = true;
                    }
                }
            }
            ImGui.endCombo();
        }
        fluidTooltip("tool.modelling.fluid_preset_hint");
        ImGuiSafe.textWrapped(fluidPresetHint(fluidPreset));
        ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_flow_hint"));

        float[] flowWidth = {fluidFlowWidth};
        if (ImGui.dragFloat(I18n.get("tool.modelling.fluid_flow_width") + "##fluid_flow_width",
                flowWidth, 0.05f, 0f, 0f, "%.2f")) {
            fluidFlowWidth = fluidPositive(flowWidth[0], fluidFlowWidth);
            if (fluidScene != null) fluidNeedsRebuild = true;
        }
        fluidTooltip("tool.modelling.fluid_flow_size_hint");
        float[] flowHeight = {fluidFlowHeight};
        if (ImGui.dragFloat(I18n.get("tool.modelling.fluid_flow_height") + "##fluid_flow_height",
                flowHeight, 0.05f, 0f, 0f, "%.2f")) {
            fluidFlowHeight = fluidPositive(flowHeight[0], fluidFlowHeight);
            if (fluidScene != null) fluidNeedsRebuild = true;
        }
        fluidTooltip("tool.modelling.fluid_flow_size_hint");
        float[] flowDepth = {fluidFlowDepth};
        if (ImGui.dragFloat(I18n.get("tool.modelling.fluid_flow_depth") + "##fluid_flow_depth",
                flowDepth, 0.05f, 0f, 0f, "%.2f")) {
            fluidFlowDepth = fluidPositive(flowDepth[0], fluidFlowDepth);
            if (fluidScene != null) fluidNeedsRebuild = true;
        }
        fluidTooltip("tool.modelling.fluid_flow_size_hint");
        float[] flowX = {fluidFlowMinX};
        if (ImGui.dragFloat(I18n.get("tool.modelling.fluid_flow_offset_x") + "##fluid_flow_offset_x",
                flowX, 0.05f, 0f, 0f, "%.2f")) {
            fluidFlowMinX = fluidNonNegative(flowX[0], fluidFlowMinX);
            if (fluidScene != null) fluidNeedsRebuild = true;
        }
        fluidTooltip("tool.modelling.fluid_flow_offset_hint");
        float[] flowY = {fluidFlowMinY};
        if (ImGui.dragFloat(I18n.get("tool.modelling.fluid_flow_offset_y") + "##fluid_flow_offset_y",
                flowY, 0.05f, 0f, 0f, "%.2f")) {
            fluidFlowMinY = fluidNonNegative(flowY[0], fluidFlowMinY);
            if (fluidScene != null) fluidNeedsRebuild = true;
        }
        fluidTooltip("tool.modelling.fluid_flow_offset_hint");
        float[] flowZ = {fluidFlowMinZ};
        if (ImGui.dragFloat(I18n.get("tool.modelling.fluid_flow_offset_z") + "##fluid_flow_offset_z",
                flowZ, 0.05f, 0f, 0f, "%.2f")) {
            fluidFlowMinZ = fluidNonNegative(flowZ[0], fluidFlowMinZ);
            if (fluidScene != null) fluidNeedsRebuild = true;
        }
        fluidTooltip("tool.modelling.fluid_flow_offset_hint");
        if (!gridOk) {
            fluidNotice(FLUID_TEXT_WARN_R, FLUID_TEXT_WARN_G, FLUID_TEXT_WARN_B,
                I18n.get("tool.modelling.fluid_invalid_grid"));
        } else if (!flowFits) {
            fluidNotice(FLUID_TEXT_WARN_R, FLUID_TEXT_WARN_G, FLUID_TEXT_WARN_B,
                I18n.get("tool.modelling.fluid_flow_outside_hint"));
        }

        // ---- 流体与外力 ----
        fluidSection("tool.modelling.fluid_flow");
        float[] gravity = {fluidGravity};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.fluid_gravity") + "##fluid_gravity",
                gravity, 0.0f, 30.0f, "%.2f")) {
            fluidGravity = fluidClamp(gravity[0], 0f, 30f, 9.81f);
        }
        fluidTooltip("tool.modelling.fluid_gravity_hint");
        float[] wind = {fluidWindX, fluidWindY, fluidWindZ};
        if (ImGui.sliderFloat3(I18n.get("tool.modelling.fluid_wind") + "##fluid_wind",
                wind, -FLUID_WIND_LIMIT, FLUID_WIND_LIMIT, "%.2f")) {
            fluidWindX = fluidClamp(wind[0], -FLUID_WIND_LIMIT, FLUID_WIND_LIMIT, 0f);
            fluidWindY = fluidClamp(wind[1], -FLUID_WIND_LIMIT, FLUID_WIND_LIMIT, 0f);
            fluidWindZ = fluidClamp(wind[2], -FLUID_WIND_LIMIT, FLUID_WIND_LIMIT, 0f);
        }
        fluidTooltip("tool.modelling.fluid_wind_hint");
        float[] viscosity = {fluidViscosity};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.fluid_viscosity") + "##fluid_viscosity",
                viscosity, 0.0f, 2.0f, "%.2f")) {
            fluidViscosity = fluidClamp(viscosity[0], 0f, 2f, 0f);
        }
        fluidTooltip("tool.modelling.fluid_viscosity_hint");
        float[] flip = {fluidFlipRatio};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.fluid_flip_ratio") + "##fluid_flip_ratio",
                flip, 0.0f, 1.0f, "%.2f")) {
            fluidFlipRatio = fluidClamp(flip[0], 0f, 1f, 0.97f);
        }
        fluidTooltip("tool.modelling.fluid_flip_ratio_hint");
        ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_spray_hint"));

        // ---- 求解器 ----
        fluidSection("tool.modelling.fluid_solver");
        int[] iterations = {fluidIterations};
        if (ImGui.sliderInt(I18n.get("tool.modelling.fluid_iterations") + "##fluid_iterations",
                iterations, 10, 120)) {
            fluidIterations = Math.max(10, Math.min(120, iterations[0]));
        }
        fluidTooltip("tool.modelling.fluid_iterations_hint");
        float[] sor = {fluidSorOmega};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.fluid_sor") + "##fluid_sor",
                sor, 1.0f, 1.95f, "%.2f")) {
            fluidSorOmega = fluidClamp(sor[0], 1.0f, 1.95f, 1.7f);
        }
        fluidTooltip("tool.modelling.fluid_sor_hint");
        float[] density = {fluidDensityCorrection};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.fluid_density_correction") + "##fluid_density_correction",
                density, 0.0f, 1.0f, "%.2f")) {
            fluidDensityCorrection = fluidClamp(density[0], 0f, 1f, 0.25f);
        }
        fluidTooltip("tool.modelling.fluid_density_correction_hint");
        float[] maxSpeed = {fluidMaxSpeed};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.fluid_max_speed") + "##fluid_max_speed",
                maxSpeed, 5.0f, 40.0f, "%.1f")) {
            fluidMaxSpeed = fluidClamp(maxSpeed[0], 5f, 40f, 20f);
        }
        fluidTooltip("tool.modelling.fluid_max_speed_hint");
        int[] substeps = {fluidSubsteps};
        if (ImGui.sliderInt(I18n.get("tool.modelling.fluid_substeps") + "##fluid_substeps",
                substeps, 1, 4)) {
            fluidSubsteps = Math.max(1, Math.min(4, substeps[0]));
        }
        fluidTooltip("tool.modelling.fluid_substeps_hint");

        // ---- 泡沫 ----
        fluidSection("tool.modelling.fluid_foam");
        float[] foamThreshold = {fluidFoamThreshold};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.fluid_foam_threshold") + "##fluid_foam_threshold",
                foamThreshold, 0.0f, 10.0f, "%.2f")) {
            fluidFoamThreshold = fluidClamp(foamThreshold[0], 0f, 10f, 3.5f);
        }
        fluidTooltip("tool.modelling.fluid_foam_threshold_hint");
        float[] foamGain = {fluidFoamGain};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.fluid_foam_gain") + "##fluid_foam_gain",
                foamGain, 0.0f, 1.0f, "%.2f")) {
            fluidFoamGain = fluidClamp(foamGain[0], 0f, 1f, 0.10f);
        }
        fluidTooltip("tool.modelling.fluid_foam_gain_hint");
        float[] foamDecay = {fluidFoamDecay};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.fluid_foam_decay") + "##fluid_foam_decay",
                foamDecay, 0.0f, 1.0f, "%.2f")) {
            fluidFoamDecay = fluidClamp(foamDecay[0], 0f, 1f, 0.90f);
        }
        fluidTooltip("tool.modelling.fluid_foam_decay_hint");

        ImGui.separator();
        ImGuiSafe.textWrapped(I18n.get("tool.modelling.fluid_params_hint"));
    }

    @SuppressWarnings("unchecked")
    private void executeVoxel() {
        executeVoxel(null);
    }

    /**
     * 体素化并写入世界。
     *
     * @return 是否真的写入了世界（网格为空就算没执行）；调用方**不应**把 false
     *         当成一次成功的执行去清空控制点。
     */
    private boolean executeVoxel(AdditionalUndoOperation undoOp) {
        // 布料/流体控制页打开或布料姿态已固定时屏蔽普通体素化（固定姿态有专用面板/按钮）。
        if (clothPageOpen || clothScene != null || fluidPageOpen || fluidScene != null
            || engine.hasFrozenCloth()) return false;
        engine.forceComputeMesh();
        syncMeshCache();
        if (engine.cachedFaces == null || engine.cachedVertices == null) return false;

        boolean convex = (engine.mode == Mode.CONVEX);
        VoxelizationHelper.BlockResolver resolver = (x, y, z, ty, fill) -> palette.resolve(ty);
        return VoxelizationHelper.executeVoxel(
            engine.cachedVertices, engine.cachedFaces,
            convex, variants,
            debug, resolver, undoOp
        ) != null;
    }

    private static ModellingMeshEngine.AxisMode parseAxisMode(String s) {
        for (var m : ModellingMeshEngine.AxisMode.values()) if (m.name().equals(s)) return m;
        return ModellingMeshEngine.AxisMode.BOTH;
    }

    private static int clampSubdiv(int v) {
        return Math.max(1, Math.min(ModellingMeshEngine.MAX_SUBDIV_LEVEL, v));
    }

    /** 旧档位（NBT/预设无 subdivScale 标记）→ 新档位：+4（新 5 = 旧 1、新 10 = 旧 6）；新格式保持原值。 */
    static int migrateSubdivLevel(int stored, boolean legacyScale) {
        return clampSubdiv(legacyScale ? stored + SUBDIV_SCALE_OFFSET : stored);
    }

    private static ModellingMeshEngine.BraceMode parseBraceMode(String s) {
        for (var m : ModellingMeshEngine.BraceMode.values()) if (m.name().equals(s)) return m;
        return ModellingMeshEngine.BraceMode.ZIGZAG;
    }

    private static ModellingMeshEngine.WaveDir parseWaveDir(String s) {
        for (var m : ModellingMeshEngine.WaveDir.values()) if (m.name().equals(s)) return m;
        return ModellingMeshEngine.WaveDir.NORMAL;
    }

    private static String axisModeName(ModellingMeshEngine.AxisMode m) {
        return switch (m) {
            case BOTH -> I18n.get("tool.modelling.style_axis_both");
            case U_ONLY -> I18n.get("tool.modelling.style_axis_u");
            case V_ONLY -> I18n.get("tool.modelling.style_axis_v");
        };
    }

    private static String braceModeName(ModellingMeshEngine.BraceMode m) {
        return switch (m) {
            case NONE -> I18n.get("tool.modelling.style_brace_none");
            case SINGLE -> I18n.get("tool.modelling.style_brace_single");
            case ZIGZAG -> I18n.get("tool.modelling.style_brace_zigzag");
            case CROSS -> I18n.get("tool.modelling.style_brace_cross");
        };
    }

    private static String waveDirName(ModellingMeshEngine.WaveDir m) {
        return switch (m) {
            case NORMAL -> I18n.get("tool.modelling.style_wave_dir_normal");
            case Y -> I18n.get("tool.modelling.style_wave_dir_y");
            case X -> I18n.get("tool.modelling.style_wave_dir_x");
            case Z -> I18n.get("tool.modelling.style_wave_dir_z");
        };
    }

    private static String styleName(ModellingMeshEngine.SurfaceStyle s) {
        return switch (s) {
            case SOLID -> I18n.get("tool.modelling.style_solid");
            case GRID -> I18n.get("tool.modelling.style_grid");
            case TRUSS -> I18n.get("tool.modelling.style_truss");
            case LOUVER -> I18n.get("tool.modelling.style_louver");
            case SHINGLE -> I18n.get("tool.modelling.style_shingle");
            case HONEYCOMB -> I18n.get("tool.modelling.style_honeycomb");
            case WOVEN -> I18n.get("tool.modelling.style_woven");
            case SPIRAL -> I18n.get("tool.modelling.style_spiral");
        };
    }

    /** 固定后的布料面板：静态工作曲面预览、体素化与解除固定；不修改世界直到点体素化。 */
    private void displayFrozenClothPanel() {
        ImGui.separator();
        ImGuiSafe.text(I18n.get("tool.modelling.cloth_frozen_title"));
        ImGuiSafe.textWrapped(I18n.get("tool.modelling.cloth_frozen_hint",
            engine.getFrozenTopVertexCount(), engine.getFrozenTopFaceCount(),
            engine.getFrozenThickness()));
        ImGuiSafe.textWrapped(I18n.get("tool.modelling.cloth_frozen_exec", engine.getFrozenThickness(),
            keepOnExecute ? I18n.get("tool.modelling.cloth_frozen_keep_on")
                : I18n.get("tool.modelling.cloth_frozen_keep_off")));
        renderKeepOnExecuteCheckbox();
        if (clothError != null) {
            ImGuiSafe.textWrapped(clothError);
        }
        if (ImGui.button(I18n.get("tool.modelling.cloth_frozen_voxelize") + "##cloth_frozen_voxelize")) {
            voxelizeFrozenCloth();
            if (!engine.hasFrozenCloth()) return;
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("tool.modelling.cloth_frozen_unfix") + "##cloth_frozen_unfix")) {
            engine.clearFrozenCloth();
            frozenWorld = null;
            clothError = null;
            syncMeshCache();
            return;
        }
        // 固定姿态期间入口面板被固定布料面板替换：明确告知流体页此时不可用，避免用户找不到入口。
        fluidNotice(0.65f, 0.65f, 0.65f, I18n.get("tool.modelling.fluid_frozen_hint"));
        ImGui.separator();
    }

    /**
     * 布料控制页：结构与 ShapeTool 的刚体物理页一致——顶部返回、标题与说明，
     * 无效状态提示，操作区置顶，随后按“全局设置 / 布料属性 / 求解精度”分区。
     */
    private void displayClothPage() {
        engine.computeMesh();
        syncMeshCache();

        ImGuiSafe.text(I18n.get("tool.modelling.cloth_title"));
        ImGuiSafe.textWrapped(I18n.get("tool.modelling.cloth_proxy_hint"));

        if (engine.mode == Mode.CONVEX) {
            ImGui.separator();
            ImGuiSafe.textWrapped(I18n.get("tool.modelling.cloth_no_convex"));
            return;
        }
        if (engine.surfaceStyle != ModellingMeshEngine.SurfaceStyle.SOLID) {
            ImGui.separator();
            ImGuiSafe.textWrapped(I18n.get("tool.modelling.cloth_needs_solid"));
            return;
        }
        if (engine.sheetVerts == null || engine.sheetFaces == null) {
            ImGui.separator();
            ImGuiSafe.textWrapped(I18n.get("tool.modelling.cloth_no_surface"));
            return;
        }

        // 操作区置顶：开始/状态/暂停/重置/结束无需滚动到面板底部才能看到。
        if (clothError != null) {
            ImGuiSafe.textWrapped(clothError);
        }
        if (clothScene == null) {
            if (ImGui.button(I18n.get("tool.modelling.cloth_start") + "##cloth_start")) startCloth();
        } else {
            boolean failed = clothScene.isFailed() || clothScene.getLastError() != null;
            String state = I18n.get(failed || clothScene.isPaused()
                ? "tool.modelling.cloth_status.paused" : "tool.modelling.cloth_status.running");
            ImGuiSafe.text(I18n.get("tool.modelling.cloth_status",
                state, clothScene.getParticleCount(), clothScene.getPinnedCount(),
                clothScene.getConstraintCount()));
            if (failed) {
                ImGuiSafe.textWrapped(I18n.get("tool.modelling.cloth_error", clothScene.getLastError()));
            }
            if (!failed) {
                String pauseLabel = I18n.get(clothScene.isPaused()
                    ? "tool.modelling.cloth_resume" : "tool.modelling.cloth_pause") + "##cloth_pause";
                if (ImGui.button(pauseLabel)) clothScene.setPaused(!clothScene.isPaused());
                ImGui.sameLine();
            }
            if (ImGui.button(I18n.get("tool.modelling.cloth_reset") + "##cloth_reset")) rebuildCloth();
            ImGui.sameLine();
            if (ImGui.button(I18n.get("tool.modelling.cloth_stop") + "##cloth_stop")) stopCloth();
            if (!failed) {
                ImGui.sameLine();
                if (ImGui.button(I18n.get("tool.modelling.cloth_fix") + "##cloth_fix")) {
                    freezeClothPose();
                    // 成功后控制页关闭、切到固定后的布料面板；避免同帧继续读取已结束的场景。
                    if (!clothPageOpen || engine.hasFrozenCloth()) return;
                }
            }
        }

        // 自碰撞是实验性但关键的可选项：放在操作区下方（无需滚动即可看到并切换）。
        ImGui.separator();
        boolean[] selfCol = {clothSelfCollision};
        if (ImGui.checkbox(I18n.get("tool.modelling.cloth_self_collision") + "##cloth_self_collision",
                selfCol[0])) {
            // Axiom 的 checkbox(label, boolean) 返回“本次是否发生切换”（同其它建模复选框），
            // 不是切换后的新值：必须取反。旧写法赋回旧值导致复选框永远无法开启自碰撞。
            clothSelfCollision = !selfCol[0];
            // 切换自碰撞会改变求解路径：若正在模拟则按新模式从头重建（与固定方式变化一致，
            // 保留手动暂停），避免旧位置姿态下开启后看不出效果或从已自交状态难以收敛。
            if (clothScene != null) rebuildCloth();
        }
        if (!PhysicsBinding.isClothSelfAvailable()) {
            ImGuiSafe.textDisabled(I18n.get("tool.modelling.cloth_self_unavailable"));
        }
        float[] selfFric = {clothSelfFriction};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.cloth_self_friction") + "##cloth_self_friction",
                selfFric, 0.0f, 1.0f, "%.2f")) {
            clothSelfFriction = selfFric[0];
        }
        if (clothSelfCollision) {
            ImGuiSafe.textWrapped(I18n.get("tool.modelling.cloth_self_hint"));
        }
        // GPU 加速：默认开启；小规模和失败由原生层回退 CPU。切换求解路径会重建场景。
        boolean[] gpu = {clothGpu};
        if (ImGui.checkbox(I18n.get("tool.modelling.cloth_gpu") + "##cloth_gpu", gpu[0])) {
            clothGpu = !gpu[0];
            if (clothScene != null) rebuildCloth();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.modelling.cloth_gpu_hint"));
        if (!PhysicsBinding.isClothGpuAvailable()) {
            ImGuiSafe.textDisabled(I18n.get("tool.modelling.cloth_gpu_unavailable"));
        }

        ImGui.separator();
        ImGuiSafe.text(I18n.get("tool.modelling.cloth_global"));
        float[] gravity = {clothGravity};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.cloth_gravity") + "##cloth_gravity",
                gravity, 0.0f, 20.0f, "%.2f")) {
            clothGravity = gravity[0];
        }
        float[] wind = {clothWindX, clothWindY, clothWindZ};
        if (ImGui.sliderFloat3(I18n.get("tool.modelling.cloth_wind") + "##cloth_wind",
                wind, -10.0f, 10.0f, "%.2f")) {
            clothWindX = wind[0];
            clothWindY = wind[1];
            clothWindZ = wind[2];
        }
        float[] damping = {clothDamping};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.cloth_damping") + "##cloth_damping",
                damping, 0.0f, 2.0f, "%.2f")) {
            clothDamping = damping[0];
        }
        float[] friction = {clothFriction};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.cloth_friction") + "##cloth_friction",
                friction, 0.0f, 1.0f, "%.2f")) {
            clothFriction = friction[0];
        }
        float[] thickness = {clothThickness};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.cloth_thickness") + "##cloth_thickness",
                thickness, 0.005f, 0.2f, "%.3f")) {
            clothThickness = thickness[0];
        }
        ImGui.separator();
        ImGuiSafe.text(I18n.get("tool.modelling.cloth_material"));
        if (ImGui.beginCombo("##cloth_pin",
                I18n.get("tool.modelling.cloth_pin") + ": " + clothPinName(clothPinMode))) {
            for (int m = 0; m < ClothScene.PIN_COUNT; m++) {
                if (ImGui.selectable(clothPinName(m), clothPinMode == m)) {
                    clothPinMode = m;
                    // 固定方式改变拓扑约束：运行中重建，并保留用户手动暂停状态。
                    if (clothScene != null) rebuildCloth();
                }
            }
            ImGui.endCombo();
        }
        float[] stretch = {clothStretchStiffness};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.cloth_stretch") + "##cloth_stretch",
                stretch, 0.0f, 1.0f, "%.2f")) {
            clothStretchStiffness = stretch[0];
        }
        float[] bend = {clothBendStiffness};
        if (ImGui.sliderFloat(I18n.get("tool.modelling.cloth_bend") + "##cloth_bend",
                bend, 0.0f, 1.0f, "%.2f")) {
            clothBendStiffness = bend[0];
        }
        if (clothScene != null) {
            // 说明文字可能较长（尤其是中文），用自动换行避免被面板右缘裁切。
            ImGuiSafe.textWrapped(I18n.get("tool.modelling.cloth_params_hint"));
        }

        ImGui.separator();
        ImGuiSafe.text(I18n.get("tool.modelling.cloth_solver"));
        int[] substeps = {clothSubsteps};
        if (ImGui.sliderInt(I18n.get("tool.modelling.cloth_substeps") + "##cloth_substeps",
                substeps, 4, 16)) {
            clothSubsteps = substeps[0];
        }
        int[] iterations = {clothIterations};
        if (ImGui.sliderInt(I18n.get("tool.modelling.cloth_iterations") + "##cloth_iterations",
                iterations, 1, 4)) {
            clothIterations = iterations[0];
        }
    }

    @Override
    public void displayImguiOptions() {
        discardFrozenIfWorldChanged();
        discardFluidIfWorldChanged();
        if (engine.hasFrozenCloth()) {
            displayFrozenClothPanel();
            return;
        }
        // 与刚体物理页一致：顶部入口按钮切到独立控制页；打开期间不再显示建模编辑控件。
        ImGui.separator();
        if (clothPageOpen) {
            // 布料页：顶部返回按钮（沿用原 ##cloth_page 与文案）；打开期间隐藏建模控件与流体入口。
            if (ImGui.button(I18n.get("tool.modelling.cloth_back") + "##cloth_page")) closeClothPage();
            ImGui.separator();
            displayClothPage();
            return;
        }
        if (fluidPageOpen) {
            // 流体页：顶部返回按钮释放场景并恢复建模页。
            if (ImGui.button(I18n.get("tool.modelling.fluid_back") + "##fluid_back")) closeFluidPage();
            ImGui.separator();
            displayFluidPage();
            return;
        }
        // 建模编辑态：布料与流体两个入口纵向各占一行（互斥；打开一个前由 open*Page 关闭另一个）。
        // 不并排：Axiom 工具面板很窄（约 156px），sameLine 溢出后第二个按钮文字被裁切，
        // 且点击区域会与第一个按钮重叠（点布料按钮右侧误触发布料页）。
        if (ImGui.button(I18n.get("tool.modelling.cloth") + "##cloth_page")) openClothPage();
        if (ImGui.button(I18n.get("tool.modelling.fluid") + "##fluid_page")) openFluidPage();
        ImGui.separator();

        String modeLabel = switch (engine.mode) {
            case FLAT -> I18n.get("tool.modelling.mode_flat");
            case CATMULL_ROM -> I18n.get("tool.modelling.mode_catmull_rom");
            case BEZIER -> I18n.get("tool.modelling.mode_bezier");
            case CONVEX -> I18n.get("tool.modelling.mode_convex");
            case SURFACE -> I18n.get("tool.modelling.mode_surface");
            case TRI_STRIP -> I18n.get("tool.modelling.mode_tri_strip");
            case TRI_FAN -> I18n.get("tool.modelling.mode_tri_fan");
            case REVOLUTION -> I18n.get("tool.modelling.mode_revolution");
            case RULED -> I18n.get("tool.modelling.mode_ruled");
        };
        if (ImGui.beginCombo("##mode", modeLabel)) {
            if (ImGui.selectable(I18n.get("tool.modelling.mode_flat"), engine.mode == Mode.FLAT)) {
                engine.mode = Mode.FLAT; engine.lastGizmoHash = 0;
            }
            if (ImGui.selectable(I18n.get("tool.modelling.mode_catmull_rom"), engine.mode == Mode.CATMULL_ROM)) {
                engine.mode = Mode.CATMULL_ROM; engine.lastGizmoHash = 0;
            }
            if (ImGui.selectable(I18n.get("tool.modelling.mode_bezier"), engine.mode == Mode.BEZIER)) {
                engine.mode = Mode.BEZIER; engine.lastGizmoHash = 0;
            }
            if (ImGui.selectable(I18n.get("tool.modelling.mode_convex"), engine.mode == Mode.CONVEX)) {
                engine.mode = Mode.CONVEX; engine.lastGizmoHash = 0;
            }
            if (ImGui.selectable(I18n.get("tool.modelling.mode_surface"), engine.mode == Mode.SURFACE)) {
                engine.mode = Mode.SURFACE; engine.lastGizmoHash = 0;
            }
            if (ImGui.selectable(I18n.get("tool.modelling.mode_tri_strip"), engine.mode == Mode.TRI_STRIP)) {
                engine.mode = Mode.TRI_STRIP; engine.lastGizmoHash = 0;
            }
            if (ImGui.selectable(I18n.get("tool.modelling.mode_tri_fan"), engine.mode == Mode.TRI_FAN)) {
                engine.mode = Mode.TRI_FAN; engine.lastGizmoHash = 0;
            }
            if (ImGui.selectable(I18n.get("tool.modelling.mode_revolution"), engine.mode == Mode.REVOLUTION)) {
                engine.mode = Mode.REVOLUTION; engine.lastGizmoHash = 0;
            }
            if (ImGui.selectable(I18n.get("tool.modelling.mode_ruled"), engine.mode == Mode.RULED)) {
                engine.mode = Mode.RULED; engine.lastGizmoHash = 0;
            }
            ImGui.endCombo();
        }

        ImGui.separator();

        if (engine.mode == Mode.BEZIER || engine.mode == Mode.FLAT || engine.mode == Mode.CATMULL_ROM || engine.mode == Mode.RULED) {
            int total = 0;
            for (var col : engine.gridColumns) total += col.getGizmos().size();
            if (total > 0) {
                if (ImGui.button(I18n.get("tool.common.clear_points"))) {
                    // 统一走基类：清空各列控制点并丢弃 gizmo 历史。
                    // 不要用 while(undo) 逐个回退 —— 那会把历史游标推回栈底并留下脏 redo 记录。
                    clearGizmosAndHistory();
                    engine.gridColumns.clear();   // 空列本身也丢掉，回到初始态
                    engine.activeColumnIdx = -1;
                }
                ImGui.sameLine();
            }
            ImGuiSafe.text(I18n.get("tool.modelling.control_points", total));
            if (total == 0) ImGuiSafe.textDisabled(I18n.get("tool.modelling.hint_empty"));
            else {
                int validCols = 0;
                for (var col : engine.gridColumns) { if (col.getGizmos().size() >= 2) validCols++; }
                if (validCols >= 2 && engine.gridColumns.size() >= 2) {
                    ImGuiSafe.textDisabled(I18n.get("tool.modelling.live_preview"));
                } else {
                    ImGuiSafe.textDisabled(I18n.get("tool.modelling.need_grid", validCols));
                }
            }

            // 列管理：grid 模式的日常核心操作
            ImGui.separator();
            if (ImGui.button(I18n.get("tool.modelling.add_row"))) {
                engine.gridColumns.add(new GizmoList());
                engine.activeColumnIdx = engine.gridColumns.size() - 1;
                engine.lastGizmoHash = 0;
            }

            if (!engine.gridColumns.isEmpty()) {
                ImGui.sameLine();
                ImGuiSafe.text(" ");
                ImGui.sameLine();
                ImGui.setNextItemWidth(ImGui.calcTextSize(I18n.get("tool.modelling.active_column") + " 99999").x + 30);
                if (ImGui.beginCombo("##activeCol",
                        I18n.get("tool.modelling.active_column") + " " + (engine.activeColumnIdx + 1))) {
                    for (int i = 0; i < engine.gridColumns.size(); i++) {
                        int sz = engine.gridColumns.get(i).getGizmos().size();
                        if (ImGui.selectable(I18n.get("tool.modelling.active_column") + " " + (i + 1)
                                + " (" + sz + ")", i == engine.activeColumnIdx)) {
                            engine.activeColumnIdx = i;
                        }
                    }
                    ImGui.endCombo();
                }

                ImGui.sameLine();
                if (ImGui.button(I18n.get("tool.modelling.delete_column"))) {
                    if (engine.activeColumnIdx >= 0 && engine.activeColumnIdx < engine.gridColumns.size()) {
                        engine.gridColumns.remove(engine.activeColumnIdx);
                        if (engine.activeColumnIdx >= engine.gridColumns.size()) engine.activeColumnIdx = engine.gridColumns.size() - 1;
                        engine.lastGizmoHash = 0;
                    }
                }
            }

            if (engine.activeColumnIdx >= 0 && engine.activeColumnIdx < engine.gridColumns.size()) {
                ImGui.sameLine();
                ImGuiSafe.textDisabled(I18n.get("tool.modelling.column_pts", engine.gridColumns.get(engine.activeColumnIdx).getGizmos().size()));
            }
        } else {
            int n = gizmoList.getGizmos().size();
            if (n > 0) {
                if (ImGui.button(I18n.get("tool.common.clear_points"))) {
                    // 统一走基类的可撤销清空：一条 (SetGizmos, ClearGizmos) 历史，
                    // Ctrl+Z 可整体恢复（旧的 while(undo) 写法会留下脏 redo 记录）
                    clearGizmosUndoably();
                }
                ImGui.sameLine();
            }
            ImGuiSafe.text(I18n.get("tool.modelling.control_points", n));
            if (n == 0) ImGuiSafe.textDisabled(I18n.get("tool.modelling.hint_empty"));
            else {
                int min = (engine.mode == Mode.REVOLUTION) ? 5 : (engine.mode == Mode.CONVEX) ? 4 : 3;
                if (n >= min) ImGuiSafe.textDisabled(I18n.get("tool.modelling.live_preview"));
                else ImGuiSafe.textDisabled(I18n.get("tool.modelling.need_points", min - n));
            }
        }

        // 核心参数：厚度（常驻）
        if (engine.mode == Mode.SURFACE || engine.mode == Mode.TRI_STRIP || engine.mode == Mode.TRI_FAN || engine.mode == Mode.FLAT || engine.mode == Mode.CATMULL_ROM || engine.mode == Mode.BEZIER || engine.mode == Mode.REVOLUTION || engine.mode == Mode.RULED) {
            ImGui.separator();
            float[] th = {engine.thickness};
            ImGui.sliderFloat(I18n.get("tool.modelling.thickness"), th, 0.1f, 16.0f);
            if (th[0] != engine.thickness) { engine.thickness = th[0]; engine.lastGizmoHash = 0; }
            // 厚度方向：唯一入口（实体/模板共用；此前模板区与高级区各放一份 → ImGui ID 冲突）
            if (ImGui.radioButton(I18n.get("tool.modelling.thickness_normal"), engine.thickenAlongNormal)) {
                engine.thickenAlongNormal = true; engine.lastGizmoHash = 0;
            }
            ImGui.sameLine();
            if (ImGui.radioButton(I18n.get("tool.modelling.thickness_y"), !engine.thickenAlongNormal)) {
                engine.thickenAlongNormal = false; engine.lastGizmoHash = 0;
            }
        }

        // 曲面程序化模板（GRID / TRUSS）+ 通用波纹调制；CONVEX 不是曲面，不显示
        if (engine.mode != Mode.CONVEX) {
            ImGui.separator();
            String styleLabel = styleName(engine.surfaceStyle);
            if (ImGui.beginCombo("##surfaceStyle", I18n.get("tool.modelling.style") + ": " + styleLabel)) {
                for (ModellingMeshEngine.SurfaceStyle st : ModellingMeshEngine.SurfaceStyle.values()) {
                    if (ImGui.selectable(styleName(st), engine.surfaceStyle == st)) {
                        engine.surfaceStyle = st;
                        engine.lastGizmoHash = 0;
                    }
                }
                ImGui.endCombo();
            }
            if (engine.surfaceStyle != ModellingMeshEngine.SurfaceStyle.SOLID) {
                float[] spu = {engine.styleSpacingU};
                ImGui.sliderFloat(I18n.get("tool.modelling.style_spacing_u"), spu, 1.0f, 32.0f);
                if (spu[0] != engine.styleSpacingU) { engine.styleSpacingU = spu[0]; engine.lastGizmoHash = 0; }
                float[] spv = {engine.styleSpacingV};
                ImGui.sliderFloat(I18n.get("tool.modelling.style_spacing_v"), spv, 1.0f, 32.0f);
                if (spv[0] != engine.styleSpacingV) { engine.styleSpacingV = spv[0]; engine.lastGizmoHash = 0; }
                float[] bw = {engine.styleBeamWidth};
                ImGui.sliderFloat(I18n.get("tool.modelling.style_beam_width"), bw, 0.1f, 16.0f);
                if (bw[0] != engine.styleBeamWidth) { engine.styleBeamWidth = bw[0]; engine.lastGizmoHash = 0; }
                int[] sides = {engine.styleBarSides};
                ImGui.sliderInt(I18n.get("tool.modelling.style_bar_sides"), sides, 4, 8);
                if (sides[0] != engine.styleBarSides) { engine.styleBarSides = sides[0]; engine.lastGizmoHash = 0; }
                String axisLabel = axisModeName(engine.styleAxisMode);
                if (ImGui.beginCombo("##styleAxis", I18n.get("tool.modelling.style_axis_mode") + ": " + axisLabel)) {
                    for (var m : ModellingMeshEngine.AxisMode.values()) {
                        if (ImGui.selectable(axisModeName(m), engine.styleAxisMode == m)) {
                            engine.styleAxisMode = m; engine.lastGizmoHash = 0;
                        }
                    }
                    ImGui.endCombo();
                }
                float[] es = {engine.styleEdgeScale};
                ImGui.sliderFloat(I18n.get("tool.modelling.style_edge_scale"), es, 1.0f, 6.0f);
                if (es[0] != engine.styleEdgeScale) { engine.styleEdgeScale = es[0]; engine.lastGizmoHash = 0; }
                if (engine.surfaceStyle == ModellingMeshEngine.SurfaceStyle.TRUSS) {
                    String braceLabel = braceModeName(engine.styleBraceMode);
                    if (ImGui.beginCombo("##styleBrace", I18n.get("tool.modelling.style_brace_mode") + ": " + braceLabel)) {
                        for (var m : ModellingMeshEngine.BraceMode.values()) {
                            if (ImGui.selectable(braceModeName(m), engine.styleBraceMode == m)) {
                                engine.styleBraceMode = m; engine.lastGizmoHash = 0;
                            }
                        }
                        ImGui.endCombo();
                    }
                    float[] td = {engine.styleTrussDepth};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_truss_depth"), td, 0.0f, 16.0f);
                    if (td[0] != engine.styleTrussDepth) { engine.styleTrussDepth = td[0]; engine.lastGizmoHash = 0; }
                    int[] ps = {engine.stylePostSpacing};
                    ImGui.sliderInt(I18n.get("tool.modelling.style_post_spacing"), ps, 1, 16);
                    if (ps[0] != engine.stylePostSpacing) { engine.stylePostSpacing = ps[0]; engine.lastGizmoHash = 0; }
                }
                if (engine.surfaceStyle == ModellingMeshEngine.SurfaceStyle.LOUVER) {
                    float[] la = {engine.louverAngle};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_louver_angle"), la, 0.0f, 90.0f);
                    if (la[0] != engine.louverAngle) { engine.louverAngle = la[0]; engine.lastGizmoHash = 0; }
                    float[] lw = {engine.louverWidth};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_louver_width"), lw, 0.5f, 32.0f);
                    if (lw[0] != engine.louverWidth) { engine.louverWidth = lw[0]; engine.lastGizmoHash = 0; }
                }
                if (engine.surfaceStyle == ModellingMeshEngine.SurfaceStyle.SHINGLE) {
                    float[] tw = {engine.shingleTileW};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_shingle_tile_w"), tw, 1.0f, 16.0f);
                    if (tw[0] != engine.shingleTileW) { engine.shingleTileW = tw[0]; engine.lastGizmoHash = 0; }
                    float[] th2 = {engine.shingleTileH};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_shingle_tile_h"), th2, 1.0f, 16.0f);
                    if (th2[0] != engine.shingleTileH) { engine.shingleTileH = th2[0]; engine.lastGizmoHash = 0; }
                    float[] so = {engine.shingleOverlap};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_shingle_overlap"), so, 0.0f, 0.8f);
                    if (so[0] != engine.shingleOverlap) { engine.shingleOverlap = so[0]; engine.lastGizmoHash = 0; }
                    float[] tp = {engine.shingleTaper};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_shingle_taper"), tp, 0.1f, 1.0f);
                    if (tp[0] != engine.shingleTaper) { engine.shingleTaper = tp[0]; engine.lastGizmoHash = 0; }
                    float[] sl = {engine.shingleLift};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_shingle_lift"), sl, 0.0f, 4.0f);
                    if (sl[0] != engine.shingleLift) { engine.shingleLift = sl[0]; engine.lastGizmoHash = 0; }
                    float[] ss = {engine.shingleStagger};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_shingle_stagger"), ss, 0.0f, 1.0f);
                    if (ss[0] != engine.shingleStagger) { engine.shingleStagger = ss[0]; engine.lastGizmoHash = 0; }
                }
                if (engine.surfaceStyle == ModellingMeshEngine.SurfaceStyle.HONEYCOMB) {
                    float[] hr = {engine.honeyRadius};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_honey_radius"), hr, 1.0f, 12.0f);
                    if (hr[0] != engine.honeyRadius) { engine.honeyRadius = hr[0]; engine.lastGizmoHash = 0; }
                    float[] hrot = {engine.honeyRotate};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_honey_rotate"), hrot, -90.0f, 90.0f);
                    if (hrot[0] != engine.honeyRotate) { engine.honeyRotate = hrot[0]; engine.lastGizmoHash = 0; }
                    float[] hw = {engine.honeyWall};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_honey_wall"), hw, 0.2f, 4.0f);
                    if (hw[0] != engine.honeyWall) { engine.honeyWall = hw[0]; engine.lastGizmoHash = 0; }
                    float[] hd = {engine.honeyDepth};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_honey_depth"), hd, 0.5f, 24.0f);
                    if (hd[0] != engine.honeyDepth) { engine.honeyDepth = hd[0]; engine.lastGizmoHash = 0; }
                }
                if (engine.surfaceStyle == ModellingMeshEngine.SurfaceStyle.WOVEN) {
                    float[] wwid = {engine.weaveWidth};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_weave_width"), wwid, 0.5f, 16.0f);
                    if (wwid[0] != engine.weaveWidth) { engine.weaveWidth = wwid[0]; engine.lastGizmoHash = 0; }
                    float[] wamp = {engine.weaveAmp};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_weave_amp"), wamp, 0.0f, 8.0f);
                    if (wamp[0] != engine.weaveAmp) { engine.weaveAmp = wamp[0]; engine.lastGizmoHash = 0; }
                }
                if (engine.surfaceStyle == ModellingMeshEngine.SurfaceStyle.SPIRAL) {
                    int[] st = {engine.spiralStrands};
                    ImGui.sliderInt(I18n.get("tool.modelling.style_spiral_strands"), st, 1, 16);
                    if (st[0] != engine.spiralStrands) { engine.spiralStrands = st[0]; engine.lastGizmoHash = 0; }
                    float[] sp = {engine.spiralPitch};
                    ImGui.sliderFloat(I18n.get("tool.modelling.style_spiral_pitch"), sp, 2.0f, 64.0f);
                    if (sp[0] != engine.spiralPitch) { engine.spiralPitch = sp[0]; engine.lastGizmoHash = 0; }
                    boolean cw = engine.spiralCw;
                    if (ImGui.checkbox(I18n.get("tool.modelling.style_spiral_cw"), cw)) {
                        engine.spiralCw = !cw; engine.lastGizmoHash = 0;
                    }
                }
                ImGuiSafe.textDisabled(I18n.get("tool.modelling.style_hint"));
            }
            // 通用调制：波纹对 SOLID 与所有模板都生效（不是独立模板）
            ImGui.separator();
            boolean wv = engine.styleWave;
            if (ImGui.checkbox(I18n.get("tool.modelling.style_wave"), wv)) {
                engine.styleWave = !wv; engine.lastGizmoHash = 0;
            }
            if (engine.styleWave) {
                float[] wa = {engine.styleWaveAmp};
                ImGui.sliderFloat(I18n.get("tool.modelling.style_wave_amp"), wa, 0.0f, 16.0f);
                if (wa[0] != engine.styleWaveAmp) { engine.styleWaveAmp = wa[0]; engine.lastGizmoHash = 0; }
                float[] fu = {engine.styleWaveFreqU};
                ImGui.sliderFloat(I18n.get("tool.modelling.style_wave_freq_u"), fu, 0.0f, 16.0f);
                if (fu[0] != engine.styleWaveFreqU) { engine.styleWaveFreqU = fu[0]; engine.lastGizmoHash = 0; }
                float[] fv = {engine.styleWaveFreqV};
                ImGui.sliderFloat(I18n.get("tool.modelling.style_wave_freq_v"), fv, 0.0f, 16.0f);
                if (fv[0] != engine.styleWaveFreqV) { engine.styleWaveFreqV = fv[0]; engine.lastGizmoHash = 0; }
                float[] ph = {engine.styleWavePhase};
                ImGui.sliderFloat(I18n.get("tool.modelling.style_wave_phase"), ph, 0.0f, 6.283f);
                if (ph[0] != engine.styleWavePhase) { engine.styleWavePhase = ph[0]; engine.lastGizmoHash = 0; }
                String wdLabel = waveDirName(engine.styleWaveDir);
                if (ImGui.beginCombo("##styleWaveDir", I18n.get("tool.modelling.style_wave_dir") + ": " + wdLabel)) {
                    for (var m : ModellingMeshEngine.WaveDir.values()) {
                        if (ImGui.selectable(waveDirName(m), engine.styleWaveDir == m)) {
                            engine.styleWaveDir = m; engine.lastGizmoHash = 0;
                        }
                    }
                    ImGui.endCombo();
                }
            }
        }

        // 高级参数（默认折叠，可配置隐藏；CONVEX 无高级参数不显示）
        if (TheoremConfig.isUiShowAdvanced() && engine.mode != Mode.CONVEX) {
            ImGui.separator();
            if (ImGui.collapsingHeader(I18n.get("tool.common.advanced"))) {
                if (engine.mode == Mode.SURFACE || engine.mode == Mode.TRI_STRIP || engine.mode == Mode.TRI_FAN || engine.mode == Mode.FLAT || engine.mode == Mode.CATMULL_ROM || engine.mode == Mode.BEZIER || engine.mode == Mode.REVOLUTION || engine.mode == Mode.RULED) {
                    ImGui.separator();
                }
                if (engine.mode == Mode.BEZIER) {
                    int[] subdiv = {engine.bezierSubdivLevel};
                    ImGui.sliderInt(I18n.get("tool.modelling.subdiv"), subdiv, 1, ModellingMeshEngine.MAX_SUBDIV_LEVEL);
                    if (subdiv[0] != engine.bezierSubdivLevel) { engine.bezierSubdivLevel = subdiv[0]; engine.lastGizmoHash = 0; }
                }
                if (engine.mode == Mode.FLAT) {
                    int[] subdiv = {engine.flatSubdivLevel};
                    ImGui.sliderInt(I18n.get("tool.modelling.subdiv"), subdiv, 1, ModellingMeshEngine.MAX_SUBDIV_LEVEL);
                    if (subdiv[0] != engine.flatSubdivLevel) { engine.flatSubdivLevel = subdiv[0]; engine.lastGizmoHash = 0; }
                }
                if (engine.mode == Mode.CATMULL_ROM) {
                    int[] subdiv = {engine.catmullRomSubdivLevel};
                    ImGui.sliderInt(I18n.get("tool.modelling.subdiv"), subdiv, 1, ModellingMeshEngine.MAX_SUBDIV_LEVEL);
                    if (subdiv[0] != engine.catmullRomSubdivLevel) { engine.catmullRomSubdivLevel = subdiv[0]; engine.lastGizmoHash = 0; }
                }
                if (engine.mode == Mode.RULED) {
                    boolean rs = engine.ruledSmooth;
                    if (ImGui.checkbox(I18n.get("tool.modelling.ruled_smooth"), rs)) {
                        engine.ruledSmooth = !rs; engine.lastGizmoHash = 0;
                    }
                    if (engine.ruledSmooth) {
                        int[] subdiv = {engine.ruledSubdivLevel};
                        ImGui.sliderInt(I18n.get("tool.modelling.subdiv"), subdiv, 1, ModellingMeshEngine.MAX_SUBDIV_LEVEL);
                        if (subdiv[0] != engine.ruledSubdivLevel) { engine.ruledSubdivLevel = subdiv[0]; engine.lastGizmoHash = 0; }
                    }
                }
                if (engine.mode == Mode.REVOLUTION) {
                    int[] seg = {engine.revSegments};
                    ImGui.sliderInt(I18n.get("tool.modelling.rev_segments"), seg, 4, 64);
                    if (seg[0] != engine.revSegments) { engine.revSegments = seg[0]; engine.lastGizmoHash = 0; }
                    float[] sAng = {engine.revStartAngle};
                    ImGui.sliderFloat(I18n.get("tool.modelling.rev_start_angle"), sAng, 0f, 360f);
                    if (Math.abs(sAng[0] - engine.revStartAngle) > 0.01f) { engine.revStartAngle = sAng[0]; engine.lastGizmoHash = 0; }
                    float[] eAng = {engine.revEndAngle};
                    ImGui.sliderFloat(I18n.get("tool.modelling.rev_end_angle"), eAng, 0f, 360f);
                    if (Math.abs(eAng[0] - engine.revEndAngle) > 0.01f) { engine.revEndAngle = eAng[0]; engine.lastGizmoHash = 0; }
                    boolean smooth = engine.revSmoothProfile;
                    if (ImGui.checkbox(I18n.get("tool.modelling.rev_smooth_profile"), smooth)) {
                        engine.revSmoothProfile = !smooth; engine.lastGizmoHash = 0;
                    }
                    if (engine.revSmoothProfile) {
                        int[] subdiv = {engine.revSubdivLevel};
                        ImGui.sliderInt(I18n.get("tool.modelling.subdiv"), subdiv, 1, ModellingMeshEngine.MAX_SUBDIV_LEVEL);
                        if (subdiv[0] != engine.revSubdivLevel) { engine.revSubdivLevel = subdiv[0]; engine.lastGizmoHash = 0; }
                    }
                }
                if (engine.mode == Mode.BEZIER || engine.mode == Mode.FLAT || engine.mode == Mode.CATMULL_ROM
                    || (engine.mode == Mode.RULED && engine.ruledSmooth)
                    || (engine.mode == Mode.REVOLUTION && engine.revSmoothProfile)) {
                    ImGuiSafe.textWrapped(I18n.get("tool.modelling.subdiv_hint"));
                }
            }
        }

        if (TheoremConfig.isUiShowKeepOnExecute()) {
            ImGui.separator();
            renderKeepOnExecuteCheckbox();
        }

        // 变体选择：折叠菜单 + 配置开关 + 色板由 VariantSelector 统一处理。
        // 预设控件放在展开区**内部**（折叠时一并隐藏，与其他工具收起时的观感一致）。
        renderVariantToggles("modelling", () -> presetWidget.displayImGui());

        if (TheoremConfig.isUiShowDebug() && ImGui.collapsingHeader(I18n.get("tool.common.debug"))) {
            renderDebugSection(true);
        }
    }

    @Override
    protected String debugContextLine() {
        String modeLabel = switch (engine.mode) {
            case FLAT -> I18n.get("tool.modelling.mode_flat");
            case CATMULL_ROM -> I18n.get("tool.modelling.mode_catmull_rom");
            case BEZIER -> I18n.get("tool.modelling.mode_bezier");
            case CONVEX -> I18n.get("tool.modelling.mode_convex");
            case SURFACE -> I18n.get("tool.modelling.mode_surface");
            case TRI_STRIP -> I18n.get("tool.modelling.mode_tri_strip");
            case TRI_FAN -> I18n.get("tool.modelling.mode_tri_fan");
            case REVOLUTION -> I18n.get("tool.modelling.mode_revolution");
            case RULED -> I18n.get("tool.modelling.mode_ruled");
        };
        return I18n.get("tool.modelling.name") + " | " + modeLabel + " | "
            + I18n.get("tool.modelling.thickness") + " " + String.format("%.1f", engine.thickness)
            + " (" + (engine.thickenAlongNormal
                ? I18n.get("tool.modelling.thickness_normal")
                : I18n.get("tool.modelling.thickness_y")) + ")";
    }

    @Override
    public UserAction.ActionResult callAction(UserAction action, Object data) {
        if (clothPageOpen || fluidPageOpen || clothScene != null || fluidScene != null
            || engine.hasFrozenCloth()) {
            // 与刚体物理页一致：控制页打开或固定姿态时屏蔽会编辑/应用/撤销建模的操作；
            // Ctrl+右键平移走 PAN_CAMERA 分支，不受影响。
            switch (action) {
                case RIGHT_MOUSE, ENTER, DELETE, UNDO, REDO -> {
                    return UserAction.ActionResult.USED_STOP;
                }
                default -> { }
            }
            // 注意不要拦截 LEFT_MOUSE：Axiom 默认用左键拖动旋转相机，且 EditorUI 在
            // UserAction.LEFT_MOUSE 返回 USED_STOP 时会跳过后续的相机旋转初始化。
            // 页面打开时也不再让左键点击隐藏的建模 gizmo，直接返回 NOT_HANDLED 交还相机。
            if (action == UserAction.LEFT_MOUSE) return UserAction.ActionResult.NOT_HANDLED;
        }
        if (engine.mode == Mode.BEZIER || engine.mode == Mode.FLAT || engine.mode == Mode.CATMULL_ROM || engine.mode == Mode.RULED) {
            return callActionBezier(action, data);
        }
        return callActionDefault(action, data);
    }

    private UserAction.ActionResult callActionDefault(UserAction action, Object data) {
        switch (action) {
            case LEFT_MOUSE -> { if (gizmoList.leftClick()) return UserAction.ActionResult.USED_STOP; }
            case RIGHT_MOUSE -> {
                var hit = Tool.raycastBlock();
                if (hit != null) { gizmoList.addGizmo(Vec3.atCenterOf(hit.getBlockPos())); engine.lastGizmoHash = 0; }
                return UserAction.ActionResult.USED_STOP;
            }
            // UNDO/REDO/DELETE 统一走基类：真的改动了才消费事件，否则落到末尾 NOT_HANDLED，
            // 交给 Axiom 撤销世界修改（并触发 ModellingUndoOp 还原控制点与参数）。
            // 老写法拿 !isEmpty() 当判据：控制点非空但 gizmo 历史已空时会白吞一次 Ctrl+Z。
            case UNDO -> { if (undoGizmos()) return UserAction.ActionResult.USED_STOP; }
            case REDO -> { if (redoGizmos()) return UserAction.ActionResult.USED_STOP; }
            case DELETE -> { if (deleteGizmo()) return UserAction.ActionResult.USED_STOP; }
            case ENTER -> {
                // 网格为空（点不够 / 几何退化）时什么都不做，控制点留着让用户继续加点
                if (executeVoxel(new ModellingUndoOp())) {
                    if (keepOnExecute) dropGizmoHistory();
                    else clearGizmosAndHistory();
                }
                return UserAction.ActionResult.USED_STOP;
            }
            default -> { return UserAction.ActionResult.NOT_HANDLED; }
        }
        return UserAction.ActionResult.NOT_HANDLED;
    }

    private UserAction.ActionResult callActionBezier(UserAction action, Object data) {
        switch (action) {
            case LEFT_MOUSE -> {
                int hitCol = -1;
                for (int ci = 0; ci < engine.gridColumns.size(); ci++) {
                    if (engine.gridColumns.get(ci).leftClick()) hitCol = ci;
                }
                if (hitCol >= 0) {
                    engine.activeColumnIdx = hitCol;
                    engine.lastGizmoHash = 0;
                    return UserAction.ActionResult.USED_STOP;
                }
            }
            case RIGHT_MOUSE -> {
                for (var col : engine.gridColumns) col.leftClick();
                if (engine.activeColumnIdx < 0 || engine.activeColumnIdx >= engine.gridColumns.size()) {
                    if (engine.gridColumns.isEmpty()) {
                        engine.gridColumns.add(new GizmoList());
                        engine.activeColumnIdx = 0;
                    } else {
                        engine.activeColumnIdx = engine.gridColumns.size() - 1;
                    }
                }
                var hit = Tool.raycastBlock();
                if (hit != null) {
                    engine.gridColumns.get(engine.activeColumnIdx).addGizmo(Vec3.atCenterOf(hit.getBlockPos()));
                    engine.lastGizmoHash = 0;
                }
                return UserAction.ActionResult.USED_STOP;
            }
            // 网格模式的控制点分散在 engine.gridColumns 的每一列，基类会遍历
            // undoableGizmoLists() 返回的全部列，不必再自己算 activeColumnIdx。
            case UNDO -> { if (undoGizmos()) return UserAction.ActionResult.USED_STOP; }
            case REDO -> { if (redoGizmos()) return UserAction.ActionResult.USED_STOP; }
            case DELETE -> {
                // 删除「当前活动列里选中的那个点」：基类的 deleteGizmo() 只认第一个非空列表，
                // 对多列不适用，所以这里按列取。delete() 返回 void（无选中时会清空整列），
                // 只能拿"列非空"当是否消费事件的依据 —— 与旧行为一致。
                if (engine.activeColumnIdx >= 0 && engine.activeColumnIdx < engine.gridColumns.size()) {
                    GizmoList col = engine.gridColumns.get(engine.activeColumnIdx);
                    if (!col.getGizmos().isEmpty()) {
                        col.delete();
                        onGizmosChanged();
                        return UserAction.ActionResult.USED_STOP;
                    }
                }
            }
            case ENTER -> {
                int total = 0;
                for (var col : engine.gridColumns) total += col.getGizmos().size();
                if (total >= 2 && engine.gridColumns.size() >= 2) {
                    if (executeVoxel(new ModellingUndoOp())) {
                        if (keepOnExecute) {
                            dropGizmoHistory();
                        } else {
                            clearGizmosAndHistory();
                            // 网格模式额外把空列丢掉：恢复成"一列都没有"的初始态（旧行为）
                            engine.gridColumns.clear();
                            engine.activeColumnIdx = -1;
                        }
                    }
                }
                return UserAction.ActionResult.USED_STOP;
            }
            default -> { return UserAction.ActionResult.NOT_HANDLED; }
        }
        return UserAction.ActionResult.NOT_HANDLED;
    }

    private void deleteColumn(int idx) {
        engine.gridColumns.remove(idx);
        if (engine.activeColumnIdx >= engine.gridColumns.size()) engine.activeColumnIdx = engine.gridColumns.size() - 1;
    }

    // ---- 统一撤销（实现见基类 AbstractVoxelTool） ----

    /**
     * 网格模式（BEZIER / FLAT / CATMULL_ROM / RULED）的控制点按"列"存在
     * {@code engine.gridColumns} 里，其余模式用基类的 {@code gizmoList} ——
     * 撤销用哪一组容器，全部以此判据为准。
     */
    private boolean isGridMode() {
        return engine.mode == Mode.BEZIER || engine.mode == Mode.FLAT
            || engine.mode == Mode.CATMULL_ROM || engine.mode == Mode.RULED;
    }

    @Override
    protected List<GizmoList> undoableGizmoLists() {
        // 顺序稳定：网格模式按列序，其余模式只有基类那一组
        return isGridMode() ? List.copyOf(engine.gridColumns) : List.of(gizmoList);
    }

    /** 控制点改动后的统一收尾：除基类缓存外，建模网格另有一份缓存挂在 engine 上。 */
    @Override
    protected void onGizmosChanged() {
        super.onGizmosChanged();
        engine.lastGizmoHash = 0;
        engine.cachedFaces = null;
        engine.cachedVertices = null;
    }

    /**
     * 撤销世界修改时恢复建模工具的控制点与参数。
     *
     * <p>控制点的快照与重建交给基类 {@link GizmoSnapshotUndoOp}（顺带修掉了旧实现
     * 「走 ToolManager.getCurrentTool()，切走工具就不还原」和「while(undo) 搅乱历史」
     * 两个问题）；这里额外负责两件事：网格模式下按快照重建"列"对象本身，以及恢复参数。
     */
    private class ModellingUndoOp extends GizmoSnapshotUndoOp {
        private final Mode modeSnap;
        private final float thicknessSnap;
        private final boolean alongNormalSnap;

        ModellingUndoOp() {
            super();
            this.modeSnap = engine.mode;
            this.thicknessSnap = engine.thickness;
            this.alongNormalSnap = engine.thickenAlongNormal;
        }

        @Override
        protected void prepareGizmoLists(List<List<Vec3>> snapshots) {
            // 先恢复模式：undoableGizmoLists() 正是靠它决定返回哪一组容器
            engine.mode = modeSnap;
            if (isGridMode()) {
                engine.gridColumns.clear();
                for (int i = 0; i < snapshots.size(); i++) engine.gridColumns.add(new GizmoList());
                engine.activeColumnIdx = snapshots.isEmpty() ? -1 : 0;
            }
        }

        @Override
        protected void restoreToolState() {
            engine.mode = modeSnap;
            engine.thickness = thicknessSnap;
            engine.thickenAlongNormal = alongNormalSnap;
        }
    }

    /** 无客户端/探针环境返回 null（不触发固定态丢弃）；真实客户端始终返回当前世界。 */
    private static net.minecraft.client.multiplayer.ClientLevel clientLevelOrNull() {
        try {
            Minecraft mc = Minecraft.getInstance();
            return mc != null ? mc.level : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 固定姿态只在被固定时所在的世界有效：Axiom 在 JOIN/DISCONNECT 时调用 resetAll→reset，
     * 但 reset 也会在切换工具槽时调用（需保留跨工具切换的固定态）。因此这里按世界标识判定，
     * 换世界/重连后（ClientLevel 实例改变）首次渲染/显示面板前丢弃旧世界的固定布，避免把
     * 旧世界坐标体素化到新世界。
     */
    private void discardFrozenIfWorldChanged() {
        if (!engine.hasFrozenCloth()) {
            frozenWorld = null;
            return;
        }
        net.minecraft.client.multiplayer.ClientLevel level = clientLevelOrNull();
        if (level == null || level == frozenWorld) return;
        engine.clearFrozenCloth();
        frozenWorld = null;
        clothError = null;
        syncMeshCache();
    }

    public void reset() {
        closeClothPage();
        closeFluidPage();
        engine.cachedFaces = null; engine.cachedVertices = null; engine.lastGizmoHash = 0;
        engine.surfaceTopVerts = null; engine.surfaceTopFaces = null;
        syncMeshCache();
    }

    @Override
    public void toolDeselected() {
        // 切换工具时退出布料/流体控制页并停止预览；与 ShapeTool 退出刚体物理页的行为一致。
        closeClothPage();
        closeFluidPage();
    }
}
