package com.morescript.tools;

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

import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptConfig;
import com.morescript.tools.shared.CurveMath;
import com.morescript.tools.shared.MeshBuilder;
import com.morescript.tools.shared.ToolPresetWidget;
import com.morescript.tools.shared.VoxelizationHelper;

import com.morescript.ui.ImGuiSafe;
import imgui.moulberry92.ImGui;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.phys.Vec3;

public class ModellingTool extends AbstractVoxelTool {

    enum Mode { FLAT, CATMULL_ROM, BEZIER, CONVEX, SURFACE, TRI_STRIP, TRI_FAN, REVOLUTION, RULED }

    public ModellingTool(char iconChar) {
        super(iconChar);
    }

    /** 网格生成引擎:参数与网格缓存在此,壳 UI/交互经其读写。 */
    final ModellingMeshEngine engine = new ModellingMeshEngine(gizmoList);

    private final ToolPresetWidget presetWidget = new ToolPresetWidget("modelling",
        tag -> { loadSettings(tag); },
        () -> { CompoundTag tag = new CompoundTag(); writeSettings(tag); return tag; });

    @Override public String name() { return I18n.get("tool.modelling.name"); }
    @Override public void writeSettings(CompoundTag tag) {
        writeCommonSettings(tag);
        tag.putBoolean("thickenAlongNormal", engine.thickenAlongNormal);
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
    }
    @Override public void loadSettings(CompoundTag tag) {
        loadCommonSettings(tag);
        engine.thickenAlongNormal = tag.getBooleanOr("thickenAlongNormal", true);
        engine.revSegments = tag.getIntOr("revSegments", 16);
        engine.revSmoothProfile = tag.getBooleanOr("revSmoothProfile", true);
        engine.revSubdivLevel = tag.getIntOr("revSubdivLevel", 3);
        engine.revStartAngle = tag.getFloatOr("revStartAngle", 0f);
        engine.revEndAngle = tag.getFloatOr("revEndAngle", 360f);
        engine.ruledSmooth = tag.getBooleanOr("ruledSmooth", true);
        engine.ruledSubdivLevel = tag.getIntOr("ruledSubdivLevel", 3);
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
    }

    @Override
    public void render(AxiomWorldRenderContext ctx) {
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

    private void drawWireframe(AxiomWorldRenderContext ctx) {
        if (engine.mode == Mode.REVOLUTION && gizmoList.getGizmos().size() >= 2 && com.morescript.ide.MoreScriptConfig.isRevShowAxis()) {
            Vec3 ax0 = gizmoList.getGizmos().get(0).getInterpPosition();
            Vec3 ax1 = gizmoList.getGizmos().get(1).getInterpPosition();
            var axisVerts = new Point3d[]{new Point3d(ax0.x, ax0.y, ax0.z), new Point3d(ax1.x, ax1.y, ax1.z)};
            var axisEdge = Collections.singleton(0L | (1L << 32));
            float lw = com.morescript.ide.MoreScriptConfig.getRevAxisLineWidth();
            float ar = com.morescript.ide.MoreScriptConfig.getRevAxisColorR();
            float ag = com.morescript.ide.MoreScriptConfig.getRevAxisColorG();
            float ab = com.morescript.ide.MoreScriptConfig.getRevAxisColorB();
            com.morescript.tools.shared.WireframeUtils.renderThickEdges(ctx, axisVerts, axisEdge, ar, ag, ab, ar, ag, ab, 0.6f, lw,
                com.morescript.ide.MoreScriptConfig.isRevAxisCrossLines(), com.morescript.ide.MoreScriptConfig.isRevAxisRainbow(), false,
                com.morescript.ide.MoreScriptConfig.getRevAxisRainbowSpeed());
        }
        engine.computeMesh();
        syncMeshCache();
        if (engine.cachedFaces == null || engine.cachedVertices == null) return;

        Set<Long> edges = allPairsEdges();
        if (edges == null) return;

        float lw = com.morescript.ide.MoreScriptConfig.getModellingLineWidth();
        float r = com.morescript.ide.MoreScriptConfig.getModellingColorR();
        float g = com.morescript.ide.MoreScriptConfig.getModellingColorG();
        float b = com.morescript.ide.MoreScriptConfig.getModellingColorB();
        com.morescript.tools.shared.WireframeUtils.renderThickEdges(ctx, engine.cachedVertices, edges, r, g, b, r, g, b, 0.35f, lw,
            com.morescript.ide.MoreScriptConfig.isModellingCrossLines(),
            com.morescript.ide.MoreScriptConfig.isModellingRainbow(),
            com.morescript.ide.MoreScriptConfig.isModellingRainbowPerEdge(),
            com.morescript.ide.MoreScriptConfig.getModellingRainbowSpeed());
    }

    /** 网格缓存同步到基类字段(调试面板/导出读取基类缓存)。 */
    private void syncMeshCache() {
        cachedVertices = engine.cachedVertices;
        cachedFaces = engine.cachedFaces;
        lastGizmoHash = engine.lastGizmoHash;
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

    @Override
    public void displayImguiOptions() {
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
        if (MoreScriptConfig.isUiShowAdvanced() && engine.mode != Mode.CONVEX) {
            ImGui.separator();
            if (ImGui.collapsingHeader(I18n.get("tool.common.advanced"))) {
                if (engine.mode == Mode.SURFACE || engine.mode == Mode.TRI_STRIP || engine.mode == Mode.TRI_FAN || engine.mode == Mode.FLAT || engine.mode == Mode.CATMULL_ROM || engine.mode == Mode.BEZIER || engine.mode == Mode.REVOLUTION || engine.mode == Mode.RULED) {
                    ImGui.separator();
                }
                if (engine.mode == Mode.BEZIER) {
                    int[] subdiv = {engine.bezierSubdivLevel};
                    ImGui.sliderInt(I18n.get("tool.modelling.subdiv"), subdiv, 1, 5);
                    if (subdiv[0] != engine.bezierSubdivLevel) { engine.bezierSubdivLevel = subdiv[0]; engine.lastGizmoHash = 0; }
                }
                if (engine.mode == Mode.FLAT) {
                    int[] subdiv = {engine.flatSubdivLevel};
                    ImGui.sliderInt(I18n.get("tool.modelling.subdiv"), subdiv, 1, 5);
                    if (subdiv[0] != engine.flatSubdivLevel) { engine.flatSubdivLevel = subdiv[0]; engine.lastGizmoHash = 0; }
                }
                if (engine.mode == Mode.CATMULL_ROM) {
                    int[] subdiv = {engine.catmullRomSubdivLevel};
                    ImGui.sliderInt(I18n.get("tool.modelling.subdiv"), subdiv, 1, 5);
                    if (subdiv[0] != engine.catmullRomSubdivLevel) { engine.catmullRomSubdivLevel = subdiv[0]; engine.lastGizmoHash = 0; }
                }
                if (engine.mode == Mode.RULED) {
                    boolean rs = engine.ruledSmooth;
                    if (ImGui.checkbox(I18n.get("tool.modelling.ruled_smooth"), rs)) {
                        engine.ruledSmooth = !rs; engine.lastGizmoHash = 0;
                    }
                    if (engine.ruledSmooth) {
                        int[] subdiv = {engine.ruledSubdivLevel};
                        ImGui.sliderInt(I18n.get("tool.modelling.subdiv"), subdiv, 1, 5);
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
                        ImGui.sliderInt(I18n.get("tool.modelling.subdiv"), subdiv, 1, 5);
                        if (subdiv[0] != engine.revSubdivLevel) { engine.revSubdivLevel = subdiv[0]; engine.lastGizmoHash = 0; }
                    }
                }
            }
        }

        if (MoreScriptConfig.isUiShowKeepOnExecute()) {
            ImGui.separator();
            renderKeepOnExecuteCheckbox();
        }

        // 变体选择：折叠菜单 + 配置开关 + 色板由 VariantSelector 统一处理。
        // 预设控件放在展开区**内部**（折叠时一并隐藏，与其他工具收起时的观感一致）。
        renderVariantToggles("modelling", () -> presetWidget.displayImGui());

        if (MoreScriptConfig.isUiShowDebug() && ImGui.collapsingHeader(I18n.get("tool.common.debug"))) {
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

    public void reset() {
        engine.cachedFaces = null; engine.cachedVertices = null; engine.lastGizmoHash = 0;
        engine.surfaceTopVerts = null; engine.surfaceTopFaces = null;
        syncMeshCache();
    }
}
