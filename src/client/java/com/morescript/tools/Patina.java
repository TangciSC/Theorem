package com.morescript.tools;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.world.InteractionResult;
import java.util.EnumSet;
import java.util.List;

import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.clipboard.Selection;
import com.moulberry.axiom.clipboard.SelectionBuffer;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.tools.Tool;
import com.moulberry.axiom.tools.modelling.GizmoList;
import com.moulberry.axiom.utils.RegionHelper;
import com.moulberry.axiom.world_modification.HistoryEntry;
import com.moulberry.axiom.world_modification.undo.AdditionalUndoOperation;
import com.morescript.api.color.ColorUtil;
import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptConfig;
import com.morescript.ide.MoreScriptIDE;
import com.morescript.tools.nodegraph.ColorFunc;
import com.morescript.tools.patina.CurvatureEngine;
import com.morescript.tools.mimic.MimicShapeEngine;
import com.morescript.tools.shared.BlockPalette;
import com.morescript.tools.shared.VariantOptions;
import com.morescript.tools.shared.VariantSelector;
import com.morescript.tools.shared.VoxelizationHelper;
import com.morescript.tools.shared.WireframeUtils;
import com.morescript.tools.tree.TreeBuilder;
import com.morescript.tools.tree.ThinBranchBuilder;
import com.morescript.tools.tree.ThinFamilies;
import com.morescript.tools.tree.ThinVariantOptions;
import com.morescript.tools.tree.TreeMeshBuilder;
import com.morescript.tools.tree.TreeParams;
import com.morescript.tools.tree.TreeSkeleton;
import com.morescript.tools.voxelshader.VoxelLight;
import com.morescript.tools.voxelshader.VoxelShaderEngine;
import com.morescript.ui.ImGuiSafe;
import com.morescript.ui.RampEditor;

import imgui.moulberry92.ImGui;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.ListTag;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

public class Patina implements Tool {

    public enum Mode {
        /** 曲度着色（既有通路，行为保持不变）。 */
        CURVATURE("tool.patina.mode_curvature"),
        /** 点光影（VoxelShader Omni，ADR-003）。 */
        POINT_LIGHT("tool.patina.mode_point_light"),
        /** 程序化树枝干（空间殖民 + gizmo 控制点；树叶二期）。 */
        TREE("tool.patina.mode_tree");
        public final String label;
        Mode(String l) { label = l; }
    }

    private static final String[] INTERP_KEYS = { "linear", "ease", "constant", "bspline", "cardinal" };

    /** 树冠形状下拉的本地化 key（下标与 {@link TreeParams#crownShape} 一致）。 */
    private static final String[] TREE_CROWN_KEYS = {
        "tool.patina.tree.crown_ellipsoid",
        "tool.patina.tree.crown_cone",
        "tool.patina.tree.crown_umbrella",
        "tool.patina.tree.crown_column",
        "tool.patina.tree.crown_irregular"
    };

    /** L-system 分支布局的本地化 key（下标与 {@link TreeParams#lsystemMode} 一致）。 */
    private static final String[] LSYSTEM_MODE_KEYS = {
        "tool.patina.tree.lsys_mode_fork",
        "tool.patina.tree.lsys_mode_whorl",
        "tool.patina.tree.lsys_mode_alternate"
    };

    /** 细枝整体投影面本地化 key（下标与 {@link TreeParams#thinProjectionPlane} 一致）。 */
    private static final String[] THIN_PLANE_KEYS = {
        "tool.patina.tree.plane_auto",
        "tool.patina.tree.plane_xy",
        "tool.patina.tree.plane_zy"
    };
    private static final String[] INTERP_LABELS = {
        "graph_editor.ramp_interp.linear", "graph_editor.ramp_interp.ease",
        "graph_editor.ramp_interp.constant", "graph_editor.ramp_interp.bspline",
        "graph_editor.ramp_interp.cardinal"
    };
    private static final String[] MODE_KEYS = { "rgb", "hsv", "hsl" };
    private static final String[] MODE_LABELS = {
        "graph_editor.combsep_mode.rgb", "graph_editor.combsep_mode.hsv", "graph_editor.combsep_mode.hsl"
    };

    /** 点光源数量上限（面板 3 个内置槽位之外仍允许继续添加）。 */
    public static final int MAX_LIGHTS = 8;

    private final char iconChar;
    private Mode mode = Mode.CURVATURE;
    private float strength = 10f;
    private int radius = 4;
    private boolean preview = true;

    // 自定义色带着色
    private boolean useRamp = false;
    private String interp = "linear";
    private String colorMode = "rgb";
    private final List<ColorFunc.RampStop> stops = new ArrayList<>();
    private final RampEditor.State rampState = new RampEditor.State();

    // ---- VoxelShader 点光影（ADR-003） ----
    private final VoxelShaderEngine shaderEngine = new VoxelShaderEngine();
    private final List<VoxelLight> lights = new ArrayList<>();
    /** 主环境项（背光面基准亮度）。 */
    private float ambient = 0.35f;
    /** 是否投射 DDA 硬阴影。 */
    private boolean castShadows = true;
    /** 视角优先：只着色摄像机可见面。 */
    private boolean viewFirst = true;
    /** 背面占位：不可见面用同一光源参数廉价着色（防转身漏色）。 */
    private boolean fillHidden = true;
    /** 内部填充：完全被包围（无暴露面）的方块也上色（用环境项作为 shade）。 */
    private boolean fillInterior = true;
    /** 是否使用 Rust 原生通路（关闭 = Java 回退，A/B 对照）。 */
    private boolean useNative = true;

    // ---- T2：方向光（太阳）与光照质量 ----
    private boolean sunEnabled = false;
    /** 太阳仰角（度）：0 = 地平，90 = 天顶。 */
    private float sunElevation = 50f;
    /** 太阳方位角（度）：0 = +X，90 = +Z。 */
    private float sunAzimuth = 135f;
    private int sunRgb = 0xFFF4E0;
    private float sunIntensity = 1.4f;
    private float sunSoftness = 1.5f;
    /** 上次发送给引擎的太阳方向（用于变化检测，避免每帧失效预览）。 */
    private float lastSunX = Float.NaN, lastSunY = Float.NaN, lastSunZ = Float.NaN;
    /** 软阴影采样数（质量/性能旋钮）。 */
    private int shadowSamples = 4;
    /** 点光源半影柔度。 */
    private float shadowSoftness = 1.0f;
    /** 半兰伯特包裹。 */
    private float wrap = 0.15f;
    /** 地平环境比例。 */
    private float ambientHorizon = 0.75f;
    /** 环境遮蔽强度。 */
    private float aoStrength = 0.5f;
    /** 蓝噪声抖动幅度。 */
    private float dither = 0.35f;
    /** 亮度优先选色权重。 */
    private float lumaWeight = 2.0f;
    /** 质量区参数指纹（变化才失效预览）。 */
    private int qualityFingerprint = Integer.MIN_VALUE;

    /** 预览用的相机指纹（含位置与朝向，视角优先需要它触发重建）。 */
    private int cameraFingerprint = Integer.MIN_VALUE;
    /** 上一帧展开面板的光源参数哈希（变化才失效预览缓存）。 */
    private int lastLightHash = Integer.MIN_VALUE;

    private ChunkedBlockRegion previewRegion;
    private int previewKey = Integer.MIN_VALUE;

    // ---- 程序化树枝干（Mode.TREE） ----
    /** 控制点：右键依次添加「根部 → 主干顶端（可多个弯折点）」，左键拖拽/删除。 */
    private final GizmoList treeGizmos = new GizmoList();
    private TreeParams treeParams = new TreeParams();
    /** 3D 体素化使用的变体开关与调色板（默认全变体，可在面板里改）。 */
    private final VariantOptions treeVariants = VariantOptions.all();
    private final BlockPalette treePalette = new BlockPalette();
    /** 细枝 2D 专用 20 族变体（独立于 3D 变体选择）。 */
    private final ThinVariantOptions treeThinVariants = new ThinVariantOptions();
    private TreeSkeleton treeSkeleton;
    private TreeBuilder.Wire treeWire;
    private long treePreviewHash = Long.MIN_VALUE;
    private long treePreviewTime;
    /** true = 线框按真实管径画（截面环 + 纵向母线，能看出粗细/锥度）；false = 只画中心线。 */
    private boolean treePreviewThickness = true;

    public Patina(char iconChar) {
        this.iconChar = iconChar;
        resetDefaultStops();
        ensureDefaultLights();
    }

    /** 默认 3 个光源槽位：位于选区中心上方与两侧，开箱即有可看效果。 */
    private void ensureDefaultLights() {
        if (!lights.isEmpty()) return;
        lights.add(new VoxelLight(0, 70, 0));
        lights.get(0).rgb = 0xFFF2D0;
        lights.get(0).intensity = 12f;
        lights.get(0).radius = 28f;
    }

    private void resetDefaultStops() {
        stops.clear();
        stops.add(new ColorFunc.RampStop(0.0, 0.0, 0.0, 0.0, 1.0));
        stops.add(new ColorFunc.RampStop(1.0, 1.0, 1.0, 1.0, 1.0));
    }

    @Override public String name() { return I18n.get("tool.patina.name"); }
    @Override public char iconChar() { return this.iconChar; }
    @Override public String keybindId() { return null; }
    @Override public int defaultKeybind() { return 0; }
    @Override public EnumSet<AxiomPermission> requiredPermissions() { return EnumSet.of(AxiomPermission.TOOL); }

    @Override
    public void writeSettings(CompoundTag tag) {
        tag.putString("mode", mode.name());
        tag.putFloat("strength", strength);
        tag.putInt("radius", radius);
        tag.putBoolean("preview", preview);
        tag.putBoolean("useRamp", useRamp);
        tag.putString("interp", interp);
        tag.putString("colorMode", colorMode);
        ListTag list = new ListTag();
        for (ColorFunc.RampStop s : stops) {
            CompoundTag c = new CompoundTag();
            c.putDouble("pos", s.pos);
            c.putDouble("r", s.r);
            c.putDouble("g", s.g);
            c.putDouble("b", s.b);
            c.putDouble("a", s.a);
            list.add(c);
        }
        tag.put("stops", list);

        // VoxelShader 点光影设置
        tag.putFloat("ambient", ambient);
        tag.putBoolean("castShadows", castShadows);
        tag.putBoolean("viewFirst", viewFirst);
        tag.putBoolean("fillHidden", fillHidden);
        tag.putBoolean("fillInterior", fillInterior);
        tag.putBoolean("useNative", useNative);
        tag.putBoolean("sunEnabled", sunEnabled);
        tag.putFloat("sunElevation", sunElevation);
        tag.putFloat("sunAzimuth", sunAzimuth);
        tag.putInt("sunRgb", sunRgb);
        tag.putFloat("sunIntensity", sunIntensity);
        tag.putFloat("sunSoftness", sunSoftness);
        tag.putInt("shadowSamples", shadowSamples);
        tag.putFloat("shadowSoftness", shadowSoftness);
        tag.putFloat("wrap", wrap);
        tag.putFloat("ambientHorizon", ambientHorizon);
        tag.putFloat("aoStrength", aoStrength);
        tag.putFloat("dither", dither);
        tag.putFloat("lumaWeight", lumaWeight);
        ListTag lightList = new ListTag();
        for (VoxelLight l : lights) {
            CompoundTag c = new CompoundTag();
            l.writeNbt(c);
            lightList.add(c);
        }
        tag.put("lights", lightList);

        // 程序化树枝干：参数 + 变体开关 + 调色板（嵌套在 "tree" 下，避免与既有 key 冲突）
        CompoundTag treeTag = new CompoundTag();
        treeParams.writeNbt(treeTag);
        treeVariants.writeNbt(treeTag, "variant");
        treePalette.writeNbt(treeTag);
        treeThinVariants.writeNbt(treeTag);
        tag.put("tree", treeTag);
    }

    @Override
    public void loadSettings(CompoundTag tag) {
        if (tag.contains("mode")) {
            try { mode = Mode.valueOf(tag.getStringOr("mode", "")); } catch (Exception ignored) {}
        }
        if (tag.contains("strength")) strength = tag.getFloatOr("strength", 0f);
        if (tag.contains("radius")) radius = tag.getIntOr("radius", 0);
        if (tag.contains("preview")) preview = tag.getBooleanOr("preview", false);
        if (tag.contains("useRamp")) useRamp = tag.getBooleanOr("useRamp", false);
        if (tag.contains("interp")) interp = tag.getStringOr("interp", "");
        if (tag.contains("colorMode")) colorMode = tag.getStringOr("colorMode", "");
        if (tag.contains("stops")) {
            stops.clear();
            for (Tag e : tag.getListOrEmpty("stops")) {
                CompoundTag c = (CompoundTag) e;
                stops.add(new ColorFunc.RampStop(c.getDoubleOr("pos", 0d), c.getDoubleOr("r", 0d),
                    c.getDoubleOr("g", 0d), c.getDoubleOr("b", 0d), c.getDoubleOr("a", 0d)));
            }
            if (stops.isEmpty()) resetDefaultStops();
        }

        if (tag.contains("ambient")) ambient = tag.getFloatOr("ambient", 0f);
        if (tag.contains("castShadows")) castShadows = tag.getBooleanOr("castShadows", false);
        if (tag.contains("viewFirst")) viewFirst = tag.getBooleanOr("viewFirst", false);
        if (tag.contains("fillHidden")) fillHidden = tag.getBooleanOr("fillHidden", false);
        if (tag.contains("fillInterior")) fillInterior = tag.getBooleanOr("fillInterior", false);
        if (tag.contains("useNative")) useNative = tag.getBooleanOr("useNative", false);
        if (tag.contains("sunEnabled")) sunEnabled = tag.getBooleanOr("sunEnabled", false);
        if (tag.contains("sunElevation")) sunElevation = tag.getFloatOr("sunElevation", 0f);
        if (tag.contains("sunAzimuth")) sunAzimuth = tag.getFloatOr("sunAzimuth", 0f);
        if (tag.contains("sunRgb")) sunRgb = tag.getIntOr("sunRgb", 0);
        if (tag.contains("sunIntensity")) sunIntensity = tag.getFloatOr("sunIntensity", 0f);
        if (tag.contains("sunSoftness")) sunSoftness = tag.getFloatOr("sunSoftness", 0f);
        if (tag.contains("shadowSamples")) shadowSamples = tag.getIntOr("shadowSamples", 0);
        if (tag.contains("shadowSoftness")) shadowSoftness = tag.getFloatOr("shadowSoftness", 0f);
        if (tag.contains("wrap")) wrap = tag.getFloatOr("wrap", 0f);
        if (tag.contains("ambientHorizon")) ambientHorizon = tag.getFloatOr("ambientHorizon", 0f);
        if (tag.contains("aoStrength")) aoStrength = tag.getFloatOr("aoStrength", 0f);
        if (tag.contains("dither")) dither = tag.getFloatOr("dither", 0f);
        if (tag.contains("lumaWeight")) lumaWeight = tag.getFloatOr("lumaWeight", 0f);
        if (tag.contains("lights")) {
            lights.clear();
            for (Tag e : tag.getListOrEmpty("lights")) {
                lights.add(VoxelLight.fromNbt((CompoundTag) e));
            }
        }
        if (tag.contains("tree")) {
            CompoundTag treeTag = tag.getCompoundOrEmpty("tree");
            treeParams.readNbt(treeTag);
            treeVariants.readNbt(treeTag, "variant");
            treePalette.readNbt(treeTag);
            treeThinVariants.readNbt(treeTag);
            invalidateTreePreview();
        }
        ensureDefaultLights();
    }

    @Override
    public void displayImguiOptions() {
        ImGuiSafe.text(I18n.get("tool.patina.name"));
        ImGui.separator();

        for (var m : Mode.values()) {
            if (ImGui.radioButton(I18n.get(m.label) + "##mode_" + m.name(), mode == m)) {
                mode = m;
                previewKey = Integer.MIN_VALUE;
                cameraFingerprint = Integer.MIN_VALUE;
            }
            ImGui.sameLine();
        }
        ImGui.newLine();
        ImGui.separator();

        if (mode == Mode.TREE) {
            renderTreeSection();
            return;
        }
        if (mode == Mode.POINT_LIGHT) {
            renderPointLightSection();
            return;
        }

        boolean light = !useRamp;
        if (ImGui.radioButton(I18n.get("tool.patina.shade_lightness"), light)) useRamp = false;
        ImGui.sameLine();
        if (ImGui.radioButton(I18n.get("tool.patina.shade_ramp"), !light)) useRamp = true;
        ImGui.newLine();
        ImGui.separator();

        SelectionBuffer buf = Selection.getSelectionBuffer();
        if (buf.isEmpty()) {
            ImGuiSafe.textDisabled(I18n.get("tool.patina.no_selection"));
            return;
        }

        ImGuiSafe.text(I18n.get("tool.patina.selected", buf.size()));

        int[] rv = { radius };
        if (ImGui.sliderInt(I18n.get("tool.patina.radius"), rv, 1, CurvatureEngine.MAX_RADIUS)) radius = rv[0];
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.patina.radius_tip"));

        if (useRamp) {
            renderRampSection();
        } else {
            float[] v = { strength };
            if (ImGui.sliderFloat(I18n.get("tool.patina.strength"), v, 0f, 20f)) strength = v[0];
            if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.patina.strength_tip"));
        }

        boolean p = preview;
        if (ImGui.checkbox(I18n.get("tool.patina.preview"), p)) preview = !p;

        ImGui.newLine();
        if (ImGui.button(I18n.get("tool.patina.execute"))) execute();
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.patina.hint_enter"));
    }

    // ------------------------------------------------------------------ 程序化树枝干面板

    /**
     * 「程序化树枝干」参数面板。
     *
     * <p>布局参考其它体素工具：分节折叠菜单 + 变体选择 + 底部执行。
     * 参数刻意分组（生长/主干/枝条/环境/表示），便于调出不同树形：
     * 参数组合不变时骨架不重建（hash 缓存）。
     */
    private void renderTreeSection() {
        ImGuiSafe.text(I18n.get("tool.patina.tree.title"));
        ImGuiSafe.textDisabled(I18n.get("tool.patina.tree.hint_points"));
        ImGuiSafe.text(I18n.get("tool.patina.tree.points", treeGizmos.size()));
        if (ImGui.button(I18n.get("tool.common.clear_points"))) {
            treeGizmos.clear();
            invalidateTreePreview();
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("tool.patina.tree.reset_params"))) {
            treeParams = new TreeParams();
            invalidateTreePreview();
        }
        ImGui.separator();

        // ---- 生成算法 ----
        if (ImGui.beginCombo("##tree_algorithm",
                I18n.get(treeParams.algorithm == 1
                    ? "tool.patina.tree.alg_lsystem"
                    : "tool.patina.tree.alg_space_colonization"))) {
            if (ImGui.selectable(I18n.get("tool.patina.tree.alg_space_colonization"),
                    treeParams.algorithm == 0)) {
                treeParams.algorithm = 0;
                invalidateTreePreview();
            }
            if (ImGui.selectable(I18n.get("tool.patina.tree.alg_lsystem"),
                    treeParams.algorithm == 1)) {
                treeParams.algorithm = 1;
                invalidateTreePreview();
            }
            ImGui.endCombo();
        }
        ImGui.separator();

        if (treeParams.algorithm == 0) {
            // ---- 生长（空间殖民） ----
            if (ImGui.collapsingHeader(I18n.get("tool.patina.tree.section_growth"))) {
            float[] f;
            int[] i;

            i = new int[] { treeParams.attractorCount };
            if (ImGui.sliderInt(I18n.get("tool.patina.tree.attractor_count"), i, 60, 4000)) {
                treeParams.attractorCount = i[0];
                invalidateTreePreview();
            }

            f = new float[] { treeParams.crownRadiusXZ };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.crown_radius_xz"), f, 0.5f, 24f)) {
                treeParams.crownRadiusXZ = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.crownRadiusY };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.crown_radius_y"), f, 0.5f, 24f)) {
                treeParams.crownRadiusY = f[0];
                invalidateTreePreview();
            }

            if (ImGui.beginCombo("##tree_crown_shape", I18n.get(TREE_CROWN_KEYS[treeParams.crownShape]))) {
                for (int k = 0; k < TREE_CROWN_KEYS.length; k++) {
                    if (ImGui.selectable(I18n.get(TREE_CROWN_KEYS[k]), treeParams.crownShape == k)) {
                        treeParams.crownShape = k;
                        invalidateTreePreview();
                    }
                }
                ImGui.endCombo();
            }

            f = new float[] { treeParams.crownDensity };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.crown_density"), f, -1f, 1f)) {
                treeParams.crownDensity = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.crownLift };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.crown_lift"), f, -8f, 12f)) {
                treeParams.crownLift = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.influenceRadius };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.influence_radius"), f, 1f, 12f)) {
                treeParams.influenceRadius = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.killRadius };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.kill_radius"), f, 0.3f, 4f)) {
                treeParams.killRadius = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.stepLength };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.step_length"), f, 0.2f, 2f)) {
                treeParams.stepLength = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.jitter };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.jitter"), f, 0f, 1f)) {
                treeParams.jitter = f[0];
                invalidateTreePreview();
            }
            i = new int[] { treeParams.maxIterations };
            if (ImGui.sliderInt(I18n.get("tool.patina.tree.max_iterations"), i, 40, 1200)) {
                treeParams.maxIterations = i[0];
                invalidateTreePreview();
            }
            i = new int[] { treeParams.maxNodes };
            if (ImGui.sliderInt(I18n.get("tool.patina.tree.max_nodes"), i, 200, 12000)) {
                treeParams.maxNodes = i[0];
                invalidateTreePreview();
            }
            }
        } else {
            renderLSystemSection();
        }

        // ---- 主干 ----
        if (ImGui.collapsingHeader(I18n.get("tool.patina.tree.section_trunk"))) {
            float[] f;
            int[] i;
            i = new int[] { treeParams.trunkSplineSteps };
            if (ImGui.sliderInt(I18n.get("tool.patina.tree.spline_steps"), i, 2, 24)) {
                treeParams.trunkSplineSteps = i[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.trunkRadius };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.trunk_radius"), f, 0.2f, 6f)) {
                treeParams.trunkRadius = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.trunkTaper };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.trunk_taper"), f, 0.05f, 1f)) {
                treeParams.trunkTaper = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.rootFlare };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.root_flare"), f, 0f, 2f)) {
                treeParams.rootFlare = f[0];
                invalidateTreePreview();
            }
            i = new int[] { treeParams.trunkCrossSection };
            if (ImGui.sliderInt(I18n.get("tool.patina.tree.trunk_sides"), i, 4, 16)) {
                treeParams.trunkCrossSection = i[0];
                invalidateTreePreview();
            }
            i = new int[] { treeParams.branchCrossSection };
            if (ImGui.sliderInt(I18n.get("tool.patina.tree.branch_sides"), i, 4, 12)) {
                treeParams.branchCrossSection = i[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.branchStart };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.branch_start"), f, 0f, 0.9f)) {
                treeParams.branchStart = f[0];
                invalidateTreePreview();
            }
        }

        // ---- 枝条 ----
        if (ImGui.collapsingHeader(I18n.get("tool.patina.tree.section_branch"))) {
            float[] f;
            int[] i;
            f = new float[] { treeParams.pipeExponent };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.pipe_exponent"), f, 1.2f, 4f)) {
                treeParams.pipeExponent = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.minRadius };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.min_radius"), f, 0.03f, 0.6f)) {
                treeParams.minRadius = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.branchRadiusScale };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.branch_scale"), f, 0.2f, 2f)) {
                treeParams.branchRadiusScale = f[0];
                invalidateTreePreview();
            }
            i = new int[] { treeParams.smoothIterations };
            if (ImGui.sliderInt(I18n.get("tool.patina.tree.smooth"), i, 0, 30)) {
                treeParams.smoothIterations = i[0];
                invalidateTreePreview();
            }
        }

        // ---- 环境因素 ----
        if (ImGui.collapsingHeader(I18n.get("tool.patina.tree.section_env"))) {
            float[] f;
            f = new float[] { treeParams.gravity };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.gravity"), f, -0.5f, 0.8f)) {
                treeParams.gravity = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.wind };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.wind"), f, 0f, 0.8f)) {
                treeParams.wind = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.windDir };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.wind_dir"), f, 0f, 360f)) {
                treeParams.windDir = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.windGain };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.wind_gain"), f, 0f, 2f)) {
                treeParams.windGain = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.phototropism };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.photo"), f, 0f, 0.8f)) {
                treeParams.phototropism = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.lightAzim };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.light_azim"), f, 0f, 360f)) {
                treeParams.lightAzim = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.lightElev };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.light_elev"), f, -85f, 89f)) {
                treeParams.lightElev = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.shadeSparse };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.shade"), f, 0f, 1f)) {
                treeParams.shadeSparse = f[0];
                invalidateTreePreview();
            }
        }

        // ---- 表示 / 输出 ----
        if (ImGui.collapsingHeader(I18n.get("tool.patina.tree.section_output"))) {
            float[] f;
            int[] i;
            f = new float[] { treeParams.splitRadius };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.split_radius"), f, 0.2f, 2f)) {
                treeParams.splitRadius = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.thinFallbackRadius };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.thin_fallback"), f, 0.1f, 1f)) {
                treeParams.thinFallbackRadius = f[0];
                invalidateTreePreview();
            }
            i = new int[] { treeParams.seed };
            if (ImGui.sliderInt(I18n.get("tool.patina.tree.seed"), i, 0, 9999)) {
                treeParams.seed = i[0];
                invalidateTreePreview();
            }
            int plane = Math.max(0, Math.min(THIN_PLANE_KEYS.length - 1,
                treeParams.thinProjectionPlane));
            ImGuiSafe.text(I18n.get("tool.patina.tree.projection_plane"));
            if (ImGui.beginCombo("##tree_thin_plane", I18n.get(THIN_PLANE_KEYS[plane]))) {
                for (int k = 0; k < THIN_PLANE_KEYS.length; k++) {
                    if (ImGui.selectable(I18n.get(THIN_PLANE_KEYS[k]),
                            treeParams.thinProjectionPlane == k)) {
                        treeParams.thinProjectionPlane = k;
                        invalidateTreePreview();
                    }
                }
                ImGui.endCombo();
            }
            if (ImGui.isItemHovered()) {
                ImGuiSafe.setTooltip(I18n.get("tool.patina.tree.projection_plane_hint"));
            }
            if (treeParams.thinProjectionPlane == 0) {
                boolean sideProj = treeParams.thinSideProjection;
                if (ImGui.checkbox(I18n.get("tool.patina.tree.side_projection"), sideProj)) {
                    treeParams.thinSideProjection = !sideProj;
                    invalidateTreePreview();
                }
                if (ImGui.isItemHovered()) {
                    ImGuiSafe.setTooltip(I18n.get("tool.patina.tree.side_projection_hint"));
                }
            }
            f = new float[] { treeParams.thinSplitAngle };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.thin_split_angle"), f, 5f, 90f)) {
                treeParams.thinSplitAngle = f[0];
                invalidateTreePreview();
            }
            if (ImGui.isItemHovered()) {
                ImGuiSafe.setTooltip(I18n.get("tool.patina.tree.thin_split_angle_hint"));
            }
            ImGuiSafe.textDisabled(I18n.get("tool.patina.tree.thin_todo"));
        }

        // ---- 3D 变体选择（顶层折叠区，独立于下面的 2D 细枝变体）----
        VariantSelector.renderWithPalette("patina_tree", treeVariants, treePalette);

        // ---- 细枝变体（2D，与 3D 变体选择独立）----
        if (MoreScriptConfig.isUiShowVariant()
                && ImGui.collapsingHeader(I18n.get("tool.patina.tree.section_thin_variant")
                    + "##tree_thin_variant")) {
            ImGuiSafe.textDisabled(I18n.get("tool.patina.tree.thin_variant_hint"));
            treeThinVariants.render();
        }

        ImGui.separator();
        boolean p = preview;
        if (ImGui.checkbox(I18n.get("tool.patina.preview"), p)) preview = !p;

        boolean th = treePreviewThickness;
        if (ImGui.checkbox(I18n.get("tool.patina.tree.preview_thickness"), th)) {
            treePreviewThickness = !th;
            invalidateTreePreview();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.patina.tree.preview_thickness_hint"));

        if (ImGui.button(I18n.get("tool.patina.tree.execute"))) {
            executeTree();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.patina.tree.execute_hint"));
        if (treeSkeleton != null) {
            ImGuiSafe.textDisabled(I18n.get("tool.patina.tree.stats",
                treeSkeleton.size(), treeWire == null ? 0 : treeWire.edges.size()));
        }
    }

    /** L-system 模式参数面板：文法递归分叉（主干/环境/半径/细枝管线与空间殖民共用）。 */
    private void renderLSystemSection() {
        if (ImGui.collapsingHeader(I18n.get("tool.patina.tree.section_lsystem"))) {
            if (ImGui.beginCombo("##tree_lsys_mode",
                    I18n.get(LSYSTEM_MODE_KEYS[treeParams.lsystemMode]))) {
                for (int k = 0; k < LSYSTEM_MODE_KEYS.length; k++) {
                    if (ImGui.selectable(I18n.get(LSYSTEM_MODE_KEYS[k]),
                            treeParams.lsystemMode == k)) {
                        treeParams.lsystemMode = k;
                        invalidateTreePreview();
                    }
                }
                ImGui.endCombo();
            }
            int[] i;
            float[] f;

            i = new int[] { treeParams.lsystemDepth };
            if (ImGui.sliderInt(I18n.get("tool.patina.tree.lsys_depth"), i, 1, 10)) {
                treeParams.lsystemDepth = i[0];
                invalidateTreePreview();
            }
            i = new int[] { treeParams.lsystemBranches };
            if (ImGui.sliderInt(I18n.get("tool.patina.tree.lsys_branches"), i, 1, 6)) {
                treeParams.lsystemBranches = i[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.lsystemAngle };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.lsys_angle"), f, 5f, 85f)) {
                treeParams.lsystemAngle = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.lsystemRoll };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.lsys_roll"), f, -180f, 180f)) {
                treeParams.lsystemRoll = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.lsystemLength };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.lsys_length"), f, 0.5f, 8f)) {
                treeParams.lsystemLength = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.lsystemLengthTaper };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.lsys_taper"), f, 0.3f, 0.95f)) {
                treeParams.lsystemLengthTaper = f[0];
                invalidateTreePreview();
            }
            i = new int[] { treeParams.lsystemSegments };
            if (ImGui.sliderInt(I18n.get("tool.patina.tree.lsys_segments"), i, 1, 8)) {
                treeParams.lsystemSegments = i[0];
                invalidateTreePreview();
            }
            // L-system 也复用 maxNodes 作为节点上限（6 叉 × 10 层会指数爆炸）
            i = new int[] { treeParams.maxNodes };
            if (ImGui.sliderInt(I18n.get("tool.patina.tree.max_nodes"), i, 200, 12000)) {
                treeParams.maxNodes = i[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.lsystemSpacing };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.lsys_spacing"), f, 0.5f, 8f)) {
                treeParams.lsystemSpacing = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.lsystemAzimuthStep };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.lsys_azimuth"), f, 0f, 180f)) {
                treeParams.lsystemAzimuthStep = f[0];
                invalidateTreePreview();
            }
            f = new float[] { treeParams.lsystemTilt };
            if (ImGui.sliderFloat(I18n.get("tool.patina.tree.lsys_tilt"), f, 0f, 89f)) {
                treeParams.lsystemTilt = f[0];
                invalidateTreePreview();
            }
        }
    }

    private void invalidateTreePreview() {
        treePreviewHash = Long.MIN_VALUE;
        treePreviewTime = 0L;
    }

    private List<Vec3> treeGizmoPositions() {
        List<Vec3> pts = new ArrayList<>();
        for (var g : treeGizmos.getGizmos()) {
            pts.add(g.getInterpPosition());
        }
        return pts;
    }

    /** TREE 模式的每帧渲染：gizmo + 骨架线框预览。 */
    private void renderTree(AxiomWorldRenderContext ctx) {
        treeGizmos.updateGizmos(ctx);
        treeGizmos.renderGizmos(ctx);
        updateTreePreview();
        if (preview && treeWire != null && !treeWire.isEmpty()) {
            // 复用全局线框设置（颜色/线宽/彩虹/十字线），与其它工具的预览观感一致
            WireframeUtils.renderThickEdges(ctx, treeWire.vertices, treeWire.edges,
                MoreScriptConfig.getWireColorR(), MoreScriptConfig.getWireColorG(),
                MoreScriptConfig.getWireColorB(),
                MoreScriptConfig.getWireInactiveR(), MoreScriptConfig.getWireInactiveG(),
                MoreScriptConfig.getWireInactiveB(), 0.85f,
                MoreScriptConfig.getWireframeLineWidth(),
                MoreScriptConfig.isWireframeCrossLines(),
                MoreScriptConfig.isWireframeRainbow(),
                MoreScriptConfig.isRainbowPerEdge(),
                MoreScriptConfig.getRainbowSpeed());
        }
    }

    /**
     * 骨架预览缓存：控制点/参数未变化时直接复用。
     * 参数拖动很频繁，重建加 60ms 节流（骨架生成实测 3~36ms，拖动时约 16fps 刷新）；
     * 松开后下一帧必然重建到最新值。
     */
    private void updateTreePreview() {
        List<Vec3> pts = treeGizmoPositions();
        if (pts.size() < 2) {
            treeSkeleton = null;
            treeWire = null;
            treePreviewHash = Long.MIN_VALUE;
            return;
        }
        long hash = TreeBuilder.previewHash(pts, treeParams) * 31
            + (treePreviewThickness ? 1 : 0);
        if (hash == treePreviewHash) return;
        long now = System.currentTimeMillis();
        if (treePreviewHash != Long.MIN_VALUE && now - treePreviewTime < 60L) return;
        treePreviewTime = now;
        treePreviewHash = hash;
        try {
            treeSkeleton = TreeBuilder.skeleton(pts, treeParams);
            treeWire = TreeBuilder.wireframe(treeSkeleton, treeParams, treePreviewThickness);
        } catch (Throwable t) {
            treeSkeleton = null;
            treeWire = null;
            System.err.println("[MoreScript] 树枝干骨架生成失败: " + t);
        }
    }

    /** 生成并写入世界（可撤销；撤销时控制点一并恢复）。 */
    private void executeTree() {
        List<Vec3> pts = treeGizmoPositions();
        if (pts.size() < 2) {
            MoreScriptIDE.addOutput(I18n.get("tool.patina.tree.need_points"));
            return;
        }
        long t0 = System.nanoTime();
        TreeSkeleton sk;
        try {
            sk = TreeBuilder.skeleton(pts, treeParams);
        } catch (Throwable t) {
            sk = null;
            System.err.println("[MoreScript] 树枝干生成失败: " + t);
        }
        if (sk == null || sk.isEmpty()) {
            MoreScriptIDE.addOutput(I18n.get("tool.patina.tree.failed"));
            return;
        }

        // ---- 粗枝：3D 体素化（不直接写世界，先拿结果/区域，便于与细枝合并） ----
        TreeMeshBuilder.Mesh thickMesh = TreeBuilder.thickMesh(sk, treeParams);
        int[] thickResult = null;
        if (!thickMesh.isEmpty()) {
            thickResult = VoxelizationHelper.voxelizeOnly(
                thickMesh.vertices, thickMesh.faces, false, treeVariants);
        }
        Set<Long> thickCells = cellsOf(thickResult);
        ChunkedBlockRegion region = VoxelizationHelper.regionOf(thickResult,
            (x, y, z, ty, fill) -> treePalette.resolve(ty));
        if (region == null) {
            region = new ChunkedBlockRegion();
        }

        // ---- 细枝：2D + 偏移（使用本工具独立的 20 族变体配置） ----
        int thinCount = 0;
        MimicShapeEngine.VariantState states;
        try {
            treeThinVariants.ensureDefaults();
            states = treeThinVariants.variantState();
            // 方块列表完全未就绪时用原版默认族兜底（只影响执行期，不覆盖 UI 配置）
            states = ThinFamilies.ensure(states);
            // 按「勾选开关 × 生效族」刷新候选表；随后 build 不再覆盖候选表
            // （否则用户关掉的族会被全部非空族重新打开 —— "开关不生效"）。
            treeThinVariants.refreshCandidates(states);
        } catch (Throwable t) {
            System.err.println("[MoreScript] 细枝 2D 变体配置异常，使用缺省族: " + t);
            states = ThinFamilies.ensure(null);
        }
        thinCount = ThinBranchBuilder.build(sk, treeParams, states, region, thickCells, true);

        int total = region.count();
        if (total <= 0) {
            MoreScriptIDE.addOutput(I18n.get("tool.patina.tree.failed"));
            return;
        }
        // 3D 粗枝 + 2D 细枝合并成一个区域一次性提交（单次撤销）
        RegionHelper.pushBlockRegionChange(region, null,
            I18n.get("tool.patina.tree.executed_title"), 0, new TreeUndoOp());

        long ms = (System.nanoTime() - t0) / 1_000_000L;
        MoreScriptIDE.addOutput(I18n.get("tool.patina.tree.executed", total));
        MoreScriptIDE.addOutput(I18n.get("tool.patina.tree.stats_full",
            thickCells.size(), thinCount, ms));
        // 执行成功后丢掉「添加控制点」的历史：否则 Ctrl+Z 会先回退控制点，
        // 而不是撤销刚写进世界的树（与 LineTool 的 dropGizmoHistory 同理）。
        treeGizmos.getHistoryBuffer().clear();
        invalidateTreePreview();
    }

    /** 从原生体素化结果里收集已占格（{@link BlockPos#asLong} 编码），细枝放置时避让。 */
    private static Set<Long> cellsOf(int[] result) {
        Set<Long> cells = new HashSet<>();
        if (result == null) return cells;
        for (int i = VoxelizationHelper.HEADER_SIZE;
             i + VoxelizationHelper.BLOCK_STRIDE <= result.length;
             i += VoxelizationHelper.BLOCK_STRIDE) {
            cells.add(BlockPos.asLong(result[i], result[i + 1], result[i + 2]));
        }
        return cells;
    }

    /** TREE 模式的输入处理：右键加控制点、左键拖拽、撤销/重做/删除、Enter 执行。 */
    private UserAction.ActionResult treeAction(UserAction action) {
        switch (action) {
            case LEFT_MOUSE -> {
                if (treeGizmos.leftClick()) {
                    invalidateTreePreview();
                    return UserAction.ActionResult.USED_STOP;
                }
            }
            case RIGHT_MOUSE -> {
                var hit = Tool.raycastBlock();
                if (hit != null) {
                    treeGizmos.addGizmo(Vec3.atCenterOf(hit.getBlockPos()));
                    invalidateTreePreview();
                }
                return UserAction.ActionResult.USED_STOP;
            }
            case UNDO -> {
                if (treeGizmos.undo()) {
                    invalidateTreePreview();
                    return UserAction.ActionResult.USED_STOP;
                }
            }
            case REDO -> {
                if (treeGizmos.redo()) {
                    invalidateTreePreview();
                    return UserAction.ActionResult.USED_STOP;
                }
            }
            case DELETE -> {
                if (!treeGizmos.isEmpty()) {
                    treeGizmos.delete();
                    invalidateTreePreview();
                    return UserAction.ActionResult.USED_STOP;
                }
            }
            case ENTER -> {
                executeTree();
                return UserAction.ActionResult.USED_STOP;
            }
            default -> {
                return UserAction.ActionResult.NOT_HANDLED;
            }
        }
        return UserAction.ActionResult.NOT_HANDLED;
    }

    /** 世界撤销时把控制点恢复到执行前（与 LineTool 的 GizmoSnapshotUndoOp 同思路）。 */
    private final class TreeUndoOp implements AdditionalUndoOperation {
        private final List<Vec3> snapshot = treeGizmoPositions();

        @Override
        public void perform() {
            new GizmoList.ClearGizmos().apply(treeGizmos);
            for (Vec3 p : snapshot) {
                treeGizmos.addGizmo(p);
            }
            treeGizmos.getHistoryBuffer().clear();
            invalidateTreePreview();
        }
    }

    // ------------------------------------------------------------------ 点光影面板

    /**
     * VoxelShader Omni 面板：光源列表 + 光照参数 + 执行。
     *
     * 与曲度模式不同，**不要求先有选区**才能编辑光源 —— 位置安放往往需要
     * 先调到满意再配选区（未选中时只禁用执行按钮）。
     */
    private void renderPointLightSection() {
        ImGuiSafe.text(I18n.get("tool.voxelshader.title"));

        float[] amb = { ambient };
        if (ImGui.sliderFloat(I18n.get("tool.voxelshader.ambient"), amb, 0f, 1f)) {
            ambient = amb[0];
            previewKey = Integer.MIN_VALUE;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.ambient_tip"));

        boolean cs = castShadows;
        if (ImGui.checkbox(I18n.get("tool.voxelshader.cast_shadows"), cs)) {
            castShadows = !cs;
            previewKey = Integer.MIN_VALUE;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.cast_shadows_tip"));

        boolean vf = viewFirst;
        if (ImGui.checkbox(I18n.get("tool.voxelshader.view_first"), vf)) {
            viewFirst = !vf;
            previewKey = Integer.MIN_VALUE;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.view_first_tip"));

        boolean fh = fillHidden;
        if (ImGui.checkbox(I18n.get("tool.voxelshader.fill_hidden"), fh)) {
            fillHidden = !fh;
            previewKey = Integer.MIN_VALUE;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.fill_hidden_tip"));

        boolean fi = fillInterior;
        if (ImGui.checkbox(I18n.get("tool.voxelshader.fill_interior"), fi)) {
            fillInterior = !fi;
            previewKey = Integer.MIN_VALUE;
            lastLightHash = Integer.MIN_VALUE;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.fill_interior_tip"));

        boolean un = useNative;
        if (ImGui.checkbox(I18n.get("tool.voxelshader.use_native"), un)) {
            useNative = !un;
            previewKey = Integer.MIN_VALUE;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.use_native_tip"));

        renderSunSection();
        renderQualitySection();

        ImGui.separator();
        ImGuiSafe.text(I18n.get("tool.voxelshader.light_count", lights.size(), MAX_LIGHTS));

        SelectionBuffer buf = Selection.getSelectionBuffer();
        if (ImGui.button(I18n.get("tool.voxelshader.add_light"))) {
            if (lights.size() < MAX_LIGHTS) {
                VoxelLight l = new VoxelLight();
                if (buf.isEmpty()) {
                    var player = Minecraft.getInstance().player;
                    if (player != null) {
                        l.x = player.getX();
                        l.y = player.getY() + 8;
                        l.z = player.getZ();
                    }
                } else {
                    BlockPos mn2 = buf.min(), mx2 = buf.max();
                    l.x = (mn2.getX() + mx2.getX()) / 2.0 + 0.5;
                    l.y = (mn2.getY() + mx2.getY()) / 2.0 + 8.0;
                    l.z = (mn2.getZ() + mx2.getZ()) / 2.0 + 0.5;
                }
                lights.add(l);
                previewKey = Integer.MIN_VALUE;
            }
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("tool.voxelshader.light_at_player"))) {
            var player = Minecraft.getInstance().player;
            if (player != null) {
                VoxelLight l = new VoxelLight(player.getX(), player.getEyeY(), player.getZ());
                lights.add(l);
                previewKey = Integer.MIN_VALUE;
            }
        }

        int removeIndex = -1;
        for (int i = 0; i < lights.size(); i++) {
            VoxelLight l = lights.get(i);
            String header = I18n.get("tool.voxelshader.light_n", i + 1) + "##light" + i;
            if (ImGui.collapsingHeader(header)) {
                imgui.moulberry92.type.ImFloat px = new imgui.moulberry92.type.ImFloat((float) l.x);
                if (ImGui.inputFloat(I18n.get("tool.voxelshader.light_x"), px, 0.5f)) l.x = px.get();
                imgui.moulberry92.type.ImFloat py = new imgui.moulberry92.type.ImFloat((float) l.y);
                if (ImGui.inputFloat(I18n.get("tool.voxelshader.light_y"), py, 0.5f)) l.y = py.get();
                imgui.moulberry92.type.ImFloat pz = new imgui.moulberry92.type.ImFloat((float) l.z);
                if (ImGui.inputFloat(I18n.get("tool.voxelshader.light_z"), pz, 0.5f)) l.z = pz.get();

                float[] col = {
                    ((l.rgb >> 16) & 0xFF) / 255f,
                    ((l.rgb >> 8) & 0xFF) / 255f,
                    (l.rgb & 0xFF) / 255f
                };
                if (ImGui.colorEdit3(I18n.get("tool.voxelshader.light_color"), col)) {
                    l.rgb = (to255(col[0]) << 16) | (to255(col[1]) << 8) | to255(col[2]);
                }

                float[] inten = { l.intensity };
                if (ImGui.sliderFloat(I18n.get("tool.voxelshader.light_intensity"), inten, 0f, 64f)) l.intensity = inten[0];
                if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.light_intensity_tip"));

                float[] rad = { l.radius };
                if (ImGui.sliderFloat(I18n.get("tool.voxelshader.light_radius"), rad, 1f, 64f)) l.radius = rad[0];
                if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.light_radius_tip"));

                float[] dec = { l.decay };
                if (ImGui.sliderFloat(I18n.get("tool.voxelshader.light_decay"), dec, 0f, 4f)) l.decay = dec[0];
                if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.light_decay_tip"));

                float[] al = { l.alpha };
                if (ImGui.sliderFloat(I18n.get("tool.voxelshader.light_alpha"), al, 0f, 1f)) l.alpha = al[0];

                if (ImGui.button(I18n.get("tool.voxelshader.light_move_to_player") + "##mv" + i)) {
                    var player = Minecraft.getInstance().player;
                    if (player != null) {
                        l.x = player.getX();
                        l.y = player.getEyeY();
                        l.z = player.getZ();
                    }
                }
                ImGui.sameLine();
                if (ImGui.button(I18n.get("tool.voxelshader.light_remove") + "##rm" + i)) removeIndex = i;

                // 仅在参数实际变化时失效预览缓存（否则每帧重建，拖动/静止都会卡）
                int lh = lightHash(l);
                if (lh != lastLightHash) {
                    lastLightHash = lh;
                    previewKey = Integer.MIN_VALUE;
                }
            }
        }
        if (removeIndex >= 0) lights.remove(removeIndex);

        ImGui.separator();

        if (buf.isEmpty()) {
            ImGuiSafe.textDisabled(I18n.get("tool.patina.no_selection"));
            return;
        }
        ImGuiSafe.text(I18n.get("tool.patina.selected", buf.size()));

        boolean p = preview;
        if (ImGui.checkbox(I18n.get("tool.patina.preview"), p)) preview = !p;

        ImGui.newLine();
        if (ImGui.button(I18n.get("tool.patina.execute"))) execute();
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.patina.hint_enter"));

        ImGui.separator();
        ImGuiSafe.textDisabled(shaderEngine.lastStats().toString());
    }

    /** 方向光（太阳）：仰角/方位角 → 方向向量，避免直接让用户填三分量。 */
    private void renderSunSection() {
        if (!ImGui.collapsingHeader(I18n.get("tool.voxelshader.sun_section") + "##sunsec")) return;

        boolean se = sunEnabled;
        if (ImGui.checkbox(I18n.get("tool.voxelshader.sun_enabled"), se)) {
            sunEnabled = !se;
            previewKey = Integer.MIN_VALUE;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.sun_enabled_tip"));

        float[] el = { sunElevation };
        if (ImGui.sliderFloat(I18n.get("tool.voxelshader.sun_elevation"), el, 0f, 90f)) sunElevation = el[0];
        float[] az = { sunAzimuth };
        if (ImGui.sliderFloat(I18n.get("tool.voxelshader.sun_azimuth"), az, 0f, 360f)) sunAzimuth = az[0];

        float[] col = {
            ((sunRgb >> 16) & 0xFF) / 255f,
            ((sunRgb >> 8) & 0xFF) / 255f,
            (sunRgb & 0xFF) / 255f
        };
        if (ImGui.colorEdit3(I18n.get("tool.voxelshader.sun_color"), col)) {
            sunRgb = (to255(col[0]) << 16) | (to255(col[1]) << 8) | to255(col[2]);
            previewKey = Integer.MIN_VALUE;
        }

        float[] si = { sunIntensity };
        if (ImGui.sliderFloat(I18n.get("tool.voxelshader.sun_intensity"), si, 0f, 8f)) sunIntensity = si[0];
        float[] ss = { sunSoftness };
        if (ImGui.sliderFloat(I18n.get("tool.voxelshader.sun_softness"), ss, 0f, 6f)) sunSoftness = ss[0];
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.sun_softness_tip"));

        // 方向变化才失效预览（滑块静止时不再重建）
        float[] d = sunDirection();
        if (d[0] != lastSunX || d[1] != lastSunY || d[2] != lastSunZ) {
            lastSunX = d[0]; lastSunY = d[1]; lastSunZ = d[2];
            previewKey = Integer.MIN_VALUE;
        }
    }

    /** 光照质量：软阴影采样/柔度、半兰伯特、半球环境、AO、抖动、选色权重。 */
    private void renderQualitySection() {
        if (!ImGui.collapsingHeader(I18n.get("tool.voxelshader.quality_section") + "##qsec")) return;

        int fp = qualityHash();

        String[] sampleLabels = { "1", "4", "8", "16" };
        int[] sampleValues = { 1, 4, 8, 16 };
        String cur = I18n.get("tool.voxelshader.shadow_samples") + ": " + shadowSamples;
        if (ImGui.beginCombo(I18n.get("tool.voxelshader.shadow_samples") + "##ss", cur)) {
            for (int i = 0; i < sampleValues.length; i++) {
                if (ImGui.selectable(sampleLabels[i] + "##ss" + i, shadowSamples == sampleValues[i])) {
                    shadowSamples = sampleValues[i];
                    previewKey = Integer.MIN_VALUE;
                }
            }
            ImGui.endCombo();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.shadow_samples_tip"));

        float[] ssoft = { shadowSoftness };
        if (ImGui.sliderFloat(I18n.get("tool.voxelshader.shadow_softness"), ssoft, 0f, 6f)) shadowSoftness = ssoft[0];
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.shadow_softness_tip"));

        float[] wr = { wrap };
        if (ImGui.sliderFloat(I18n.get("tool.voxelshader.wrap"), wr, 0f, 1f)) wrap = wr[0];
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.wrap_tip"));

        float[] ah = { ambientHorizon };
        if (ImGui.sliderFloat(I18n.get("tool.voxelshader.ambient_horizon"), ah, 0f, 1f)) ambientHorizon = ah[0];
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.ambient_horizon_tip"));

        float[] ao = { aoStrength };
        if (ImGui.sliderFloat(I18n.get("tool.voxelshader.ao_strength"), ao, 0f, 1f)) aoStrength = ao[0];
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.ao_strength_tip"));

        float[] dt = { dither };
        if (ImGui.sliderFloat(I18n.get("tool.voxelshader.dither"), dt, 0f, 1f)) dither = dt[0];
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.dither_tip"));

        float[] lw = { lumaWeight };
        if (ImGui.sliderFloat(I18n.get("tool.voxelshader.luma_weight"), lw, 0.5f, 6f)) lumaWeight = lw[0];
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.voxelshader.luma_weight_tip"));

        if (fp != qualityHash()) previewKey = Integer.MIN_VALUE;
    }

    /** 太阳方向（单位向量，从天空指向地面）。 */
    private float[] sunDirection() {
        double el = Math.toRadians(sunElevation);
        double az = Math.toRadians(sunAzimuth);
        double cosEl = Math.cos(el);
        return new float[] {
            (float) (-cosEl * Math.cos(az)),
            (float) (-Math.sin(el)),
            (float) (-cosEl * Math.sin(az)),
        };
    }

    private int qualityHash() {
        int h = Float.floatToIntBits(shadowSoftness);
        h = 31 * h + shadowSamples;
        h = 31 * h + Float.floatToIntBits(wrap);
        h = 31 * h + Float.floatToIntBits(ambientHorizon);
        h = 31 * h + Float.floatToIntBits(aoStrength);
        h = 31 * h + Float.floatToIntBits(dither);
        h = 31 * h + Float.floatToIntBits(lumaWeight);
        h = 31 * h + sunRgb;
        h = 31 * h + Float.floatToIntBits(sunIntensity);
        h = 31 * h + Float.floatToIntBits(sunSoftness);
        h = 31 * h + (sunEnabled ? 1 : 0);
        return h;
    }

    private static int to255(float v) {
        int i = Math.round(v * 255f);
        return i < 0 ? 0 : Math.min(i, 255);
    }

    /** 色带编辑区:色带条 + 插值/模式下拉 + 色标颜色编辑(复用 RampEditor 组件)。 */
    private void renderRampSection() {
        float lineH = ImGui.getTextLineHeightWithSpacing();
        float sx = ImGui.getCursorScreenPosX();
        float cy = ImGui.getCursorScreenPosY();
        float cw = ImGui.getContentRegionAvailX();
        float barTop = cy + 8f;   // 选中色标上三角 -6px, 上方留白

        RampEditor.renderBar(stops, rampState, sx, barTop, cw, lineH,
            rampInterp(), rampColorMode(), this::rampChanged, this::rampChanged);
        ImGui.setCursorScreenPos(sx, barTop + (lineH * 2f - 14f) + 9f + 6f);

        String interpLabel = labelFor(INTERP_KEYS, INTERP_LABELS, interp);
        if (ImGui.beginCombo("##pinterp", I18n.get(interpLabel))) {
            for (int i = 0; i < INTERP_KEYS.length; i++) {
                if (ImGui.selectable(I18n.get(INTERP_LABELS[i]), interp.equals(INTERP_KEYS[i]))) {
                    interp = INTERP_KEYS[i];
                }
            }
            ImGui.endCombo();
        }
        ImGui.sameLine();
        String modeLabel = labelFor(MODE_KEYS, MODE_LABELS, colorMode);
        if (ImGui.beginCombo("##pcmode", I18n.get(modeLabel))) {
            for (int i = 0; i < MODE_KEYS.length; i++) {
                if (ImGui.selectable(I18n.get(MODE_LABELS[i]), colorMode.equals(MODE_KEYS[i]))) {
                    colorMode = MODE_KEYS[i];
                }
            }
            ImGui.endCombo();
        }

        float cy2 = ImGui.getCursorScreenPosY();
        RampEditor.renderColorEditor(stops, rampState, sx, cy2, cw, lineH,
            I18n.get("graph_editor.ramp_delete"), this::rampChanged, this::rampChanged);
        ImGui.setCursorScreenPos(sx, cy2 + lineH * 2f);
    }

    private static String labelFor(String[] keys, String[] labels, String cur) {
        for (int i = 0; i < keys.length; i++) {
            if (keys[i].equals(cur)) return labels[i];
        }
        return labels[0];
    }

    private void rampChanged() {
        previewKey = Integer.MIN_VALUE;   // 强制预览重建
    }

    private int rampInterp() {
        return switch (interp) {
            case "ease" -> ColorFunc.RAMP_INTERP_EASE;
            case "constant" -> ColorFunc.RAMP_INTERP_CONSTANT;
            case "bspline" -> ColorFunc.RAMP_INTERP_BSPLINE;
            case "cardinal" -> ColorFunc.RAMP_INTERP_CARDINAL;
            default -> ColorFunc.RAMP_INTERP_LINEAR;
        };
    }

    private int rampColorMode() {
        return "hsv".equals(colorMode) ? ColorFunc.RAMP_MODE_HSV
            : "hsl".equals(colorMode) ? ColorFunc.RAMP_MODE_HSL : ColorFunc.RAMP_MODE_RGB;
    }

    @Override
    public void render(AxiomWorldRenderContext ctx) {
        if (mode == Mode.TREE) {
            renderTree(ctx);
            return;
        }
        SelectionBuffer buf = Selection.getSelectionBuffer();
        if (buf.isEmpty()) return;
        // Axiom 6.x：Selection.render 的第二个参数由 int 改为 boolean
        Selection.render(ctx, true);
        if (!preview) return;
        updatePreview(ctx);
        if (previewRegion != null && !previewRegion.isEmpty()) {
            previewRegion.render(ctx, Vec3.ZERO, 0.6f, 0.3f);
        }
    }

    @Override
    public UserAction.ActionResult callAction(UserAction action, Object data) {
        if (mode == Mode.TREE) {
            return treeAction(action);
        }
        if (action == UserAction.ENTER) {
            if (!Selection.getSelectionBuffer().isEmpty()) execute();
            return UserAction.ActionResult.USED_STOP;
        }
        return UserAction.ActionResult.NOT_HANDLED;
    }

    @Override public void reset() {
        previewRegion = null;
        previewKey = Integer.MIN_VALUE;
        invalidateTreePreview();
    }

    private void updatePreview() { updatePreview(null); }

    private void updatePreview(AxiomWorldRenderContext ctx) {
        SelectionBuffer buf = Selection.getSelectionBuffer();
        int key = mode.ordinal();
        BlockPos mn = buf.min(), mx = buf.max();
        if (mode == Mode.POINT_LIGHT) {
            key = 31 * key + lightsHash();
            key = 31 * key + Float.floatToIntBits(ambient);
            key = 31 * key + (castShadows ? 1 : 0);
            key = 31 * key + (viewFirst ? 1 : 0);
            key = 31 * key + (fillHidden ? 1 : 0);
            key = 31 * key + (fillInterior ? 1 : 0);
            qualityFingerprint = qualityHash();
            key = 31 * key + qualityFingerprint;
            key = 31 * key + (useNative ? 1 : 0);
            // 视角优先：相机移动/转向必须触发重建（否则可见面集合是旧的）
            cameraFingerprint = cameraFingerprint(ctx);
            key = 31 * key + cameraFingerprint;
        } else {
            key = Float.floatToIntBits(strength);
            key = 31 * key + radius;
            key = 31 * key + (useRamp ? 1 : 0);
            key = 31 * key + interp.hashCode();
            key = 31 * key + colorMode.hashCode();
            key = 31 * key + stopsHash();
        }
        key = 31 * key + buf.size();
        key = 31 * key + mn.hashCode();
        key = 31 * key + mx.hashCode();
        if (key == previewKey) return;
        previewKey = key;
        previewRegion = buildRegion(ctx);
    }

    /** 由渲染上下文取列主序视图投影矩阵；不可用返回 null（引擎会自动降级）。 */
    private static float[] viewProjectionOf(AxiomWorldRenderContext ctx) {
        if (ctx == null) return null;
        try {
            org.joml.Matrix4fc proj = ctx.projection();
            if (proj == null) return null;
            // 相机旋转的共轭 = 视图旋转（与 MC 相机约定一致）
            org.joml.Quaternionf rot = new org.joml.Quaternionf(ctx.rotation());
            org.joml.Matrix4f view = new org.joml.Matrix4f()
                .rotate(rot.conjugate())
                .translate((float) -ctx.x(), (float) -ctx.y(), (float) -ctx.z());
            float[] out = new float[16];
            new org.joml.Matrix4f(proj).mul(view).get(out);
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 相机世界坐标：预览时用渲染上下文的（与本帧画面严格一致），否则用当前相机。 */
    private static float[] cameraPosOf(AxiomWorldRenderContext ctx) {
        if (ctx != null) return new float[] { (float) ctx.x(), (float) ctx.y(), (float) ctx.z() };
        return VoxelShaderEngine.cameraPosition();
    }

    /** 相机指纹：位置按 1 格量化 + 朝向按 5° 量化（小抖动不触发重建）。 */
    private int cameraFingerprint(AxiomWorldRenderContext ctx) {
        com.moulberry.axiom.render.AxiomWorldRenderContext c = ctx;
        if (c != null) {
            int h = c.blockPosition().hashCode();
            h = 31 * h + Math.round(c.xRot() / 5f);
            h = 31 * h + Math.round(c.yRot() / 5f);
            return h;
        }
        float[] pos = VoxelShaderEngine.cameraPosition();
        if (pos == null) return 0;
        int h = Math.round(pos[0]);
        h = 31 * h + Math.round(pos[1]);
        h = 31 * h + Math.round(pos[2]);
        return h;
    }

    /** 单个光源参数哈希。 */
    private static int lightHash(VoxelLight l) {
        int h = Double.hashCode(l.x);
        h = 31 * h + Double.hashCode(l.y);
        h = 31 * h + Double.hashCode(l.z);
        h = 31 * h + l.rgb;
        h = 31 * h + Float.floatToIntBits(l.intensity);
        h = 31 * h + Float.floatToIntBits(l.decay);
        h = 31 * h + Float.floatToIntBits(l.radius);
        h = 31 * h + Float.floatToIntBits(l.alpha);
        return h;
    }

    /** 光源列表内容哈希（拖动滑块时能触发预览重建）。 */
    private int lightsHash() {
        int h = 0;
        for (VoxelLight l : lights) {
            h = 31 * h + Double.hashCode(l.x);
            h = 31 * h + Double.hashCode(l.y);
            h = 31 * h + Double.hashCode(l.z);
            h = 31 * h + l.rgb;
            h = 31 * h + Float.floatToIntBits(l.intensity);
            h = 31 * h + Float.floatToIntBits(l.decay);
            h = 31 * h + Float.floatToIntBits(l.radius);
            h = 31 * h + Float.floatToIntBits(l.alpha);
        }
        return h;
    }

    /** 色标内容哈希(拖动中 pos/颜色变化也能触发预览重建)。 */
    private int stopsHash() {
        int h = 0;
        for (ColorFunc.RampStop s : stops) {
            h = 31 * h + Double.hashCode(s.pos);
            h = 31 * h + Double.hashCode(s.r);
            h = 31 * h + Double.hashCode(s.g);
            h = 31 * h + Double.hashCode(s.b);
        }
        return h;
    }

    private void execute() {
        ChunkedBlockRegion region = buildRegion(null);
        if (region == null || region.isEmpty()) return;
        int count = region.count();
        RegionHelper.pushBlockRegionChange(region, I18n.get(executedTitleKey()),
            HistoryEntry.MODIFIER_SELECT_ON_BACKSTEP);
        MoreScriptIDE.addOutput(I18n.get("tool.patina.executed", count));
        if (mode == Mode.POINT_LIGHT) {
            MoreScriptIDE.addOutput(I18n.get("tool.voxelshader.stats", shaderEngine.lastStats().toString()));
        }
    }

    private String executedTitleKey() {
        return mode == Mode.POINT_LIGHT ? "tool.voxelshader.executed_title" : "tool.patina.executed_title";
    }

    private ChunkedBlockRegion buildRegion(AxiomWorldRenderContext ctx) {
        var world = Minecraft.getInstance().level;
        if (world == null) return null;
        ChunkedBlockRegion region = new ChunkedBlockRegion();
        SelectionBuffer buf = Selection.getSelectionBuffer();
        BlockPos mn = buf.min(), mx = buf.max();
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();

        if (mode == Mode.POINT_LIGHT) {
            shaderEngine.settings().ambient = ambient;
            shaderEngine.settings().castShadows = castShadows;
            shaderEngine.settings().viewFirst = viewFirst;
            shaderEngine.settings().fillHiddenFaces = fillHidden;
            shaderEngine.settings().fillInteriorBlocks = fillInterior;
            shaderEngine.settings().useNative = useNative;
            var vs = shaderEngine.settings();
            vs.sunEnabled = sunEnabled;
            float[] sd = sunDirection();
            vs.sunDirX = sd[0]; vs.sunDirY = sd[1]; vs.sunDirZ = sd[2];
            vs.sunRgb = sunRgb;
            vs.sunIntensity = sunIntensity;
            vs.sunSoftness = sunSoftness;
            vs.shadowSamples = shadowSamples;
            vs.shadowSoftness = shadowSoftness;
            vs.wrap = wrap;
            vs.ambientHorizon = ambientHorizon;
            vs.aoStrength = aoStrength;
            vs.dither = dither;
            vs.lumaWeight = lumaWeight;
            vs.preview = (ctx != null);
            shaderEngine.shade(world,
                mn.getX(), mn.getY(), mn.getZ(), mx.getX(), mx.getY(), mx.getZ(),
                buf::forEach, lights,
                viewFirst ? cameraPosOf(ctx) : null,
                viewFirst ? viewProjectionOf(ctx) : null,
                (x, y, z, st) -> {
                    if (!st.equals(world.getBlockState(mp.set(x, y, z)))) region.addBlock(x, y, z, st);
                });
            return region;
        }

        CurvatureEngine.shadeRegion(world,
            mn.getX(), mn.getY(), mn.getZ(),
            mx.getX(), mx.getY(), mx.getZ(),
            radius, buf::forEach, useRamp ? rampShader() : lightnessShader(),
            (x, y, z, st) -> {
                if (!st.equals(world.getBlockState(mp.set(x, y, z)))) region.addBlock(x, y, z, st);
            });
        return region;
    }

    /** 明度偏移:ΔL = 曲度 × strength, 平滑混合匹配。 */
    private CurvatureEngine.Shader lightnessShader() {
        float s = strength;
        return (st, lab, c, x, y, z) -> {
            float dl = c * s;
            if (Math.abs(dl) < CurvatureEngine.MIN_DL) return null;
            return CurvatureEngine.pickMixed(new Vec3(lab.x + dl, lab.y, lab.z), x, y, z);
        };
    }

    /** 自定义色带:曲度 [-1,1] → 色带位置 [0,1] → 采样颜色 → 平滑混合匹配(忽略 alpha)。 */
    private CurvatureEngine.Shader rampShader() {
        List<ColorFunc.RampStop> sts = stops;
        int ip = rampInterp(), cm = rampColorMode();
        return (st, lab, c, x, y, z) -> {
            if (Math.abs(c) < CurvatureEngine.RAMP_PLANAR_DEADBAND) return null;
            double[] col = ColorFunc.rampEvaluate(sts, (c + 1.0) / 2.0, ip, cm);
            int rgb = ((int) (clamp01(col[0]) * 255.0 + 0.5) << 16)
                    | ((int) (clamp01(col[1]) * 255.0 + 0.5) << 8)
                    | (int) (clamp01(col[2]) * 255.0 + 0.5);
            return CurvatureEngine.pickMixed(ColorUtil.rgbToLab(rgb), x, y, z);
        };
    }

    private double clamp01(double v) {
        return v < 0.0 ? 0.0 : Math.min(v, 1.0);
    }
}
