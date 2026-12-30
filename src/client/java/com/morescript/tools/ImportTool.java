package com.morescript.tools;

import java.util.*;
import com.mojang.blaze3d.vertex.MeshData;
import net.minecraft.world.InteractionResult;

import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.tools.Tool;
import com.moulberry.axiom.world_modification.undo.AdditionalUndoOperation;

import com.github.quickhull3d.Point3d;

import com.morescript.tools.shared.BlockColorPalette;
import com.morescript.tools.shared.MeshColorSampler;
import com.morescript.tools.shared.TextureColorResolver;
import com.morescript.tools.shared.VariantOptions;
import com.morescript.tools.shared.VoxelizationHelper;
import com.morescript.tools.shared.WireframeUtils;
import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptConfig;
import com.morescript.ide.MoreScriptIDE;

import com.morescript.ui.ImGuiSafe;
import imgui.moulberry92.ImGui;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.phys.Vec3;

public class ImportTool extends AbstractVoxelTool {

    public ImportTool(char iconChar) {
        super(iconChar);
    }

    private String selectedFile = "";
    private ObjParser.MeshData rawMesh;
    private List<String> fileList = new ArrayList<>();

    /** 边集缓存：边只依赖模型面/对角线（与顶点位置无关），换模型前无需重算。 */
    private Set<Long> cachedEdgeSet;
    private Object cachedEdgeMesh;
    private int[][] cachedEdgeFaces;

    /**
     * 线框预览边数上限：MB 级模型（百万顶点）的边集会膨胀到数百万条，
     * 展开成顶点后远超 MC BufferBuilder 的 16,777,215 上限，还会让首帧卡死。
     * 超过上限时按均匀步长抽稀预览（体素化仍用完整网格，不受影响）。
     */
    /** 预览边数上限改为配置项（0/负数由 config 钳制），见 {@link #previewEdgeLimit()}。 */
    private boolean previewCapped;
    /** 网格重建版本号：唯一反映 cachedVertices 内容变化（比每帧遍历百万顶点做哈希便宜）。 */
    private long meshRevision;

    private float stretchX = 1.0f;
    private float stretchY = 1.0f;
    private float stretchZ = 1.0f;
    private float yaw = 0f;
    private float pitch = 0f;
    private float roll = 0f;
    private boolean useTextureColoring = false;

    @Override public String name() { return I18n.get("tool.import.name"); }
    @Override public void writeSettings(CompoundTag tag) {}
    @Override public void loadSettings(CompoundTag tag) {}

    private void rotatePoint(Point3d p) {
        if (yaw == 0f && pitch == 0f && roll == 0f) return;
        double cosYaw = Math.cos(Math.toRadians(yaw));
        double sinYaw = Math.sin(Math.toRadians(yaw));
        double x1 = p.x * cosYaw - p.z * sinYaw;
        double y1 = p.y;
        double z1 = p.x * sinYaw + p.z * cosYaw;
        double cosPitch = Math.cos(Math.toRadians(pitch));
        double sinPitch = Math.sin(Math.toRadians(pitch));
        double x2 = x1;
        double y2 = y1 * cosPitch - z1 * sinPitch;
        double z2 = y1 * sinPitch + z1 * cosPitch;
        double cosRoll = Math.cos(Math.toRadians(roll));
        double sinRoll = Math.sin(Math.toRadians(roll));
        p.x = x2 * cosRoll - y2 * sinRoll;
        p.y = x2 * sinRoll + y2 * cosRoll;
        p.z = z2;
    }

    @Override
    public void render(AxiomWorldRenderContext ctx) {
        gizmoList.updateGizmos(ctx);
        gizmoList.renderGizmos(ctx);
        if (rawMesh != null) drawWireframe(ctx);
        var hit = Tool.raycastBlock();
        if (hit != null) Tool.renderRaycastOverlay(ctx, hit);
    }

    private void drawWireframe(AxiomWorldRenderContext ctx) {
        computeMesh();
        if (cachedFaces == null || cachedVertices == null) return;

        Set<Long> diagonals = rawMesh != null ? rawMesh.diagonalEdges : Collections.emptySet();
        Set<Long> edges = cachedEdges(diagonals);
        if (edges.isEmpty()) return;
        WireframeUtils.renderThickEdgesWithKey(ctx, cachedVertices, edges,
            0f, 1f, 0f, 0.35f, 2.0f,
            com.morescript.ide.MoreScriptConfig.isWireframeCrossLines(),
            com.morescript.ide.MoreScriptConfig.isWireframeRainbow(),
            com.morescript.ide.MoreScriptConfig.isRainbowPerEdge(),
            com.morescript.ide.MoreScriptConfig.getRainbowSpeed(),
            wireframeCacheKey(edges));
    }

    /** 便宜但充分的缓存 key：模型身份 + 定位/拉伸/旋转 + 边集规模。 */
    private long wireframeCacheKey(Set<Long> edges) {
        long h = 0x9E3779B97F4A7C15L;
        h = mixKey(h, System.identityHashCode(rawMesh));
        h = mixKey(h, meshRevision);
        h = mixKey(h, edges.size());
        h = mixKey(h, previewCapped ? 1 : 0);
        return h;
    }

    private static long mixKey(long h, long v) {
        long z = h ^ (v + 0x9E3779B97F4A7C15L);
        z ^= z >>> 30; z *= 0xBF58476D1CE4E5B9L;
        z ^= z >>> 27; z *= 0x94D049BB133111EBL;
        z ^= z >>> 31;
        return z;
    }

    /** 边集按模型缓存：旧实现每帧重新 extractEdges（new HashSet + 每边装箱），模型越大越卡。 */
    private Set<Long> cachedEdges(Set<Long> diagonals) {
        Object mesh = rawMesh;
        if (cachedEdgeSet == null || cachedEdgeMesh != mesh || cachedEdgeFaces != cachedFaces) {
            cachedEdgeMesh = mesh;
            cachedEdgeFaces = cachedFaces;
            previewCapped = false;
            cachedEdgeSet = extractPreviewEdges(cachedFaces, diagonals);
        }
        return cachedEdgeSet;
    }

    private static int previewEdgeLimit() {
        return Math.max(1000, com.morescript.ide.MoreScriptConfig.getImportPreviewEdgeLimit());
    }

    /** 大模型线框抽稀：按均匀步长取边，内存/顶点数都有上界；体素化仍用完整网格。 */
    private Set<Long> extractPreviewEdges(int[][] faces, Set<Long> diagonals) {
        if (faces == null || faces.length == 0) return Collections.emptySet();
        long estimated = (long) faces.length * 3L;
        int limit = previewEdgeLimit();
        int stride = (int) Math.max(1L, estimated / limit);
        Set<Long> edges = new HashSet<>(Math.min(limit * 2, 1 << 18));
        long seen = 0;
        outer:
        for (int[] face : faces) {
            for (int k = 0; k < face.length; k++) {
                int a = face[k], b = face[(k + 1) % face.length];
                long key = WireframeUtils.encodeEdge(a, b);
                if (diagonals != null && diagonals.contains(key)) continue;
                if ((seen++ % stride) != 0) continue;
                edges.add(key);
                if (edges.size() >= limit) {
                    previewCapped = true;
                    break outer;
                }
            }
        }
        if (estimated > (long) limit) previewCapped = true;
        return edges;
    }

    private void computeMesh() {
        if (rawMesh == null) { cachedFaces = null; cachedVertices = null; return; }
        int hash = gizmoHash() ^ Float.floatToIntBits(stretchX) ^ Float.floatToIntBits(stretchY) ^ Float.floatToIntBits(stretchZ);
        if (hash == lastGizmoHash && cachedFaces != null) return;
        // 拖动定位点 / 拖 stretch、旋转滑块时 hash 每帧变化：限频重建，避免整模型顶点每帧重算
        if (!meshThrottle.allow()) return;
        lastGizmoHash = hash;

        var gizmos = gizmoList.getGizmos();
        double cx = 0, cy = 0, cz = 0;
        if (!gizmos.isEmpty()) {
            var v = ((com.moulberry.axiom.gizmo.Gizmo) gizmos.get(0)).getInterpPosition();
            cx = v.x; cy = v.y; cz = v.z;
        }

        Point3d[] rawVerts = rawMesh.vertices;
        Point3d[] vs = new Point3d[rawVerts.length];
        for (int i = 0; i < rawVerts.length; i++) {
            Point3d p = new Point3d(rawVerts[i].x * stretchX, rawVerts[i].y * stretchY, rawVerts[i].z * stretchZ);
            rotatePoint(p);
            vs[i] = new Point3d(cx + p.x, cy + p.y, cz + p.z);
        }

        cachedVertices = vs;
        cachedFaces = rawMesh.faces;
        meshRevision++;
    }

    private int gizmoHash() {
        int h = 0;
        for (var g : gizmoList.getGizmos()) {
            var v = g.getInterpPosition();
            h = 31 * h + Float.floatToIntBits((float) v.x);
            h = 31 * h + Float.floatToIntBits((float) v.y);
            h = 31 * h + Float.floatToIntBits((float) v.z);
        }
        return h;
    }

    private void executeVoxel() {
        executeVoxel(null);
    }

    /**
     * 体素化并写入世界。
     *
     * @return 是否真的写入了世界；{@code false} 表示网格还没就绪或原生结果为空，
     *         调用方**不应**把它当成一次成功的执行去清空控制点。
     */
    private boolean executeVoxel(AdditionalUndoOperation undoOp) {
        meshThrottle.reset();   // 执行必须用最新参数生成的网格，不能被节流挡在旧网格上
        computeMesh();
        if (cachedFaces == null || cachedVertices == null) return false;

        VoxelizationHelper.BlockResolver resolver = null;
        if (useTextureColoring && rawMesh != null && rawMesh.hasColorData()) {
            try {
                MeshColorSampler sampler = new MeshColorSampler(cachedVertices, cachedFaces, rawMesh);
                BlockColorPalette palette = BlockColorPalette.get(
                    MoreScriptConfig.isPaletteExcludeFluid(),
                    MoreScriptConfig.isPaletteExcludeGlass(),
                    MoreScriptConfig.isPaletteExcludeLuminous());
                resolver = new TextureColorResolver(sampler, palette, MoreScriptConfig.getShapeWeight());
            } catch (Exception e) {
                MoreScriptIDE.addOutput(I18n.get("tool.import.coloring_failed", String.valueOf(e.getMessage())));
            }
        }

        // 非 null 表示原生真的产出了方块并已提交（结果无效 / 结果为空都是 null）。
        return VoxelizationHelper.executeVoxel(
            cachedVertices, cachedFaces,
            false, variants,
            debug, resolver, undoOp
        ) != null;
    }

    @Override
    public void displayImguiOptions() {
        int n = gizmoList.getGizmos().size();
        ImGui.separator();
        ImGuiSafe.text(I18n.get("tool.import.center_point", n));
        if (n == 0) ImGuiSafe.textDisabled(I18n.get("tool.import.hint_place_center"));
        if (n > 0) {
            if (ImGui.button(I18n.get("tool.common.clear_points"))) {
                // 统一走基类的可撤销清空：一条 (SetGizmos, ClearGizmos) 历史，Ctrl+Z 可整体恢复。
                // 旧的 while(undo) 会逐个回退、把历史游标推回栈底并留下脏 redo 记录，
                // 想撤回来得按 N 下。（改名/改语义与 LineTool、ModellingTool 的同一个按钮对齐）
                clearGizmosUndoably();
            }
        }
        ImGui.separator();

        List<String> files = ObjParser.listModels();
        if (!files.equals(fileList)) {
            fileList = files;
        }

        if (fileList.isEmpty()) {
            ImGuiSafe.textDisabled(I18n.get("tool.import.hint_obj_path"));
        } else {
            ImGuiSafe.text(I18n.get("tool.import.model_file"));
            if (ImGui.beginCombo("##objfile", selectedFile.isEmpty() ? I18n.get("tool.shape.select_shape") : selectedFile)) {
                for (String f : fileList) {
                    boolean sel = f.equals(selectedFile);
                    if (ImGui.selectable(f, sel)) {
                        if (!f.equals(selectedFile)) {
                            selectedFile = f;
                            try {
                                rawMesh = ObjParser.parse(java.nio.file.Paths.get("config", "morescript", "assets", "models", f));
                            } catch (Exception e) {
                                rawMesh = null;
                                MoreScriptIDE.addOutput(I18n.get("tool.import.load_failed", e.getMessage()));
                            }
                            lastGizmoHash = 0;
                        }
                    }
                    if (sel) ImGui.setItemDefaultFocus();
                }
                ImGui.endCombo();
            }
        }

        if (rawMesh != null) {
            ImGuiSafe.textDisabled(I18n.get("tool.import.mesh_info", rawMesh.vertices.length, rawMesh.faces.length));
            if ((long) rawMesh.faces.length * 3L > previewEdgeLimit()) {
                ImGuiSafe.textDisabled(I18n.get("tool.import.preview_capped", previewEdgeLimit()));
            }
        }

        float[] sx = {stretchX};
        ImGui.sliderFloat(I18n.get("tool.shape.stretch_x"), sx, 0.1f, 5.0f);
        if (sx[0] != stretchX) { stretchX = sx[0]; lastGizmoHash = 0; }
        float[] sy = {stretchY};
        ImGui.sliderFloat(I18n.get("tool.shape.stretch_y"), sy, 0.1f, 5.0f);
        if (sy[0] != stretchY) { stretchY = sy[0]; lastGizmoHash = 0; }
        float[] sz = {stretchZ};
        ImGui.sliderFloat(I18n.get("tool.shape.stretch_z"), sz, 0.1f, 5.0f);
        if (sz[0] != stretchZ) { stretchZ = sz[0]; lastGizmoHash = 0; }

        float[] pt2 = {pitch};
        ImGui.sliderFloat(I18n.get("tool.shape.slider_pitch"), pt2, -180f, 180f);
        if (pt2[0] != pitch) { pitch = pt2[0]; lastGizmoHash = 0; }
        float[] yw2 = {yaw};
        ImGui.sliderFloat(I18n.get("tool.shape.slider_yaw"), yw2, -180f, 180f);
        if (yw2[0] != yaw) { yaw = yw2[0]; lastGizmoHash = 0; }
        float[] rl = {roll};
        ImGui.sliderFloat(I18n.get("tool.shape.slider_roll"), rl, -180f, 180f);
        if (rl[0] != roll) { roll = rl[0]; lastGizmoHash = 0; }

        ImGui.separator();
        renderKeepOnExecuteCheckbox();
        ImGui.separator();

        // 变体选择：折叠菜单 + 配置开关 + 色板由 VariantSelector 统一处理。
        //
        // 此前这里是手写的 7 个 checkbox，与基类提供的 renderVariantToggles 并存，差异：
        //   · 不受 uiShowVariant 配置控制（用户关不掉）
        //   · 没有折叠菜单（直接平铺，与其他工具观感不一致）
        //   · 没有色板（其他工具能用颜色快速挑变体）
        //   · 文案是「使用台阶」，其他工具是「台阶」
        //   · 类别列表硬编码在本类，与 VariantOptions 的位序靠"顺序一致"维系
        renderVariantToggles("import");
        ImGui.separator();
        boolean colorAvailable = rawMesh != null && rawMesh.hasColorData();
        if (colorAvailable) {
            boolean us2 = useTextureColoring;
            if (ImGui.checkbox(I18n.get("tool.import.texture_coloring"), us2)) useTextureColoring = !us2;
            if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.import.texture_coloring_tooltip"));
        } else if (rawMesh != null) {
            ImGuiSafe.textDisabled(I18n.get("tool.import.no_color_data"));
        }
        if (rawMesh != null && rawMesh.warnings != null) {
            for (String w : rawMesh.warnings) {
                ImGuiSafe.textDisabled("鈿?" + w);
            }
        }
        ImGui.separator();
        if (ImGui.collapsingHeader(I18n.get("tool.common.debug"))) {
            ImGuiSafe.text(I18n.get("tool.common.candidates", debug.debugCandidate));
            ImGuiSafe.text(I18n.get("tool.common.interior") + ": " + String.format("%,d", debug.debugInterior) + "  " + I18n.get("tool.common.edge") + ": " + String.format("%,d", debug.debugEdge) + "  " + I18n.get("tool.common.air") + ": " + String.format("%,d", debug.debugAir));
            ImGuiSafe.text(I18n.get("tool.common.hit", debug.debugHit));
            if (debug.debugCandidate > 0) {
                ImGui.sameLine();
                ImGuiSafe.textDisabled(String.format(I18n.get("tool.common.percent_fmt"),
                    100.0 * debug.debugHit / debug.debugCandidate,
                    100.0 * debug.debugEdge / debug.debugCandidate,
                    100.0 * debug.debugInterior / debug.debugCandidate));
            }
            ImGui.separator();
            ImGuiSafe.text(I18n.get("tool.common.classify_ms", debug.debugPreclassMs));
            ImGuiSafe.text(I18n.get("tool.common.match_ms", debug.debugMatchMs));
            ImGuiSafe.text(I18n.get("tool.common.total_ms", debug.debugPreclassMs + debug.debugMatchMs, debug.debugJavaMs));
            ImGuiSafe.text(I18n.get("tool.common.parallel", debug.debugThreadCount, debug.debugCoreCount));
            if (debug.debugEdge > 0) {
                float perEdge = (float) debug.debugMatchMs / debug.debugEdge;
                ImGuiSafe.textDisabled(String.format(I18n.get("tool.common.per_edge_ms"), perEdge));
            }
        }
    }

    @Override
    public UserAction.ActionResult callAction(UserAction action, Object data) {
        switch (action) {
            case LEFT_MOUSE -> { if (gizmoList.leftClick()) return UserAction.ActionResult.USED_STOP; }
            case RIGHT_MOUSE -> {
                // 本工具只保留一个定位点：整组清空并丢弃历史。等价旧的 while(undo)，
                // 但不会留下脏 redo 记录，也不会把历史指针停在栈底。
                clearGizmosAndHistory();
                var hit = Tool.raycastBlock();
                if (hit != null) { gizmoList.addGizmo(Vec3.atCenterOf(hit.getBlockPos())); lastGizmoHash = 0; }
                return UserAction.ActionResult.USED_STOP;
            }
            // UNDO/REDO/DELETE 一律「真的改动了才消费事件」：返回 false 时落到方法末尾的
            // NOT_HANDLED，交给 Axiom 撤销世界修改。此前用 !isEmpty() 当判断依据 ——
            // 控制点还在但历史已空时会把 Ctrl+Z 吞掉，世界修改也就撤不掉。
            case UNDO -> { if (undoGizmos()) return UserAction.ActionResult.USED_STOP; }
            case REDO -> { if (redoGizmos()) return UserAction.ActionResult.USED_STOP; }
            case DELETE -> { if (deleteGizmo()) return UserAction.ActionResult.USED_STOP; }
            case ENTER -> {
                // 只有真的写入了世界才清控制点：没执行成功时（网格未就绪 / 结果为空）
                // 控制点原样留着，用户不用重新摆一遍。
                if (executeVoxel(new ImportToolUndoOp())) {
                    if (keepOnExecute) {
                        // 保留控制点供再次执行，但「添加控制点」的历史已经用完了，一并丢掉，
                        // 否则 Ctrl+Z 会先去回退控制点，要按 N+1 次才能撤销这次世界修改。
                        dropGizmoHistory();
                    } else {
                        clearGizmosAndHistory();
                    }
                }
                return UserAction.ActionResult.USED_STOP;
            }
            default -> { return UserAction.ActionResult.NOT_HANDLED; }
        }
        return UserAction.ActionResult.NOT_HANDLED;
    }

    @Override
    public void reset() {
        // 统一走基类的缓存作废（reset 只重置缓存，不清控制点 —— 与改动前语义一致）
        onGizmosChanged();
    }

    /**
     * 撤销世界修改时把定位点还原。
     *
     * <p>控制点的快照与重建由基类 {@link GizmoSnapshotUndoOp} 统一处理（顺带修掉了旧实现
     * 「只存第一个点」「走 ToolManager.getCurrentTool()，切走工具就不还原」和
     * 「while(undo) 把历史搅乱」三个问题）；本工具没有控制点以外的状态要恢复。
     */
    private class ImportToolUndoOp extends GizmoSnapshotUndoOp {
    }
}
