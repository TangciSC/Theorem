package com.morescript.tools;

import java.util.ArrayList;
import net.minecraft.world.InteractionResult;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.github.quickhull3d.Point3d;
import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.gizmo.Gizmo;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.tools.Tool;
import com.moulberry.axiom.tools.modelling.GizmoList;
import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptConfig;
import com.morescript.ide.MoreScriptIDE;
import com.morescript.tools.aetherflow.WoolNetwork;
import com.morescript.tools.shared.BlockPalette;
import com.morescript.tools.shared.VariantOptions;
import com.morescript.tools.shared.BlockPalette;
import com.morescript.tools.shared.VariantSelector;
import com.morescript.tools.shared.BlockPalette;
import com.morescript.tools.shared.VoxelizationHelper;
import com.morescript.tools.shared.BlockPalette;
import com.morescript.tools.shared.WireframeUtils;
import com.morescript.ui.ImGuiSafe;

import imgui.moulberry92.ImGui;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.phys.Vec3;

public class AetherFlowTool extends AbstractVoxelTool {

    /** 工具模式(参考 ModellingTool 多模式做法)。 */
    private enum Mode { WOOL, MAGNET }

    private enum Group { TOP, BOTTOM, REPEL }

    private Mode mode = Mode.WOOL;
    private final MagnetMode magnet = new MagnetMode();   // 磁场线模式(姊妹算法)
    private Group group = Group.TOP;
    private final GizmoList topGizmos = new GizmoList();
    private final GizmoList bottomGizmos = new GizmoList();
    private final GizmoList repelGizmos = new GizmoList();
    private final List<Float> repelRadii = new ArrayList<>();   // 与 repelGizmos 平行(每点独立半径)

    // 羊毛收缩参数(PBD 动力学)
    private int segments = 32;
    private int iterations = 200;
    private float spring = 0.7f;
    private float straight = 0f;
    private float attraction = 0.1f;
    private float attractionRadius = 6f;
    private float repulsion = 0.05f;
    private float repulsionRadius = 0.5f;

    // 元球输出参数(每细分点一个源,统一半径)
    private float baseRadius = 2f;
    private float threshold = 0.5f;
    /**
     * 变体类别开关。注意：本工具的旧字段无初始化器（Java 默认 false），
     * 故此处用 {@link VariantOptions#none()} 保持「默认不启用任何变体」的原行为。
     */
    private final VariantOptions variants = VariantOptions.none();

    /**
     * 方块调色板：**只用于把变体选择区渲染成与其它工具一致的样式**
     * （色板 + 每类的方块图标 + 勾选框）。
     *
     * <p>注意本工具的实际方块取自世界（{@code executeMetaballSegments} 里只传 {@code variants}，
     * 不传 resolver），所以这里选中的方块**不参与生成** —— 它是与其它 6 个工具统一的
     * "外观与色板联动"部分。若将来希望它真正生效，需要把 resolver 接上
     * （见 {@code VoxelizationHelper} 的调用）。
     */
    private final BlockPalette variantPalette = new BlockPalette();

    // 排斥场(规划留空)
    private float repelStrength = 0.3f;
    private float defaultRepelRadius = 4f;

    // 预览缓存
    private WoolNetwork.Line[] previewLines;
    private int previewKey = Integer.MIN_VALUE;
    /** 预览重算节流时间戳（与 MagnetMode 一致的 250 ms）。 */
    private long lastPreviewTime;

    public AetherFlowTool(char iconChar) {
        super(iconChar);
    }

    @Override public String name() { return I18n.get("tool.aetherflow.name"); }
    @Override public char iconChar() { return super.iconChar(); }
    @Override public String keybindId() { return null; }
    @Override public int defaultKeybind() { return 0; }
    @Override public EnumSet<AxiomPermission> requiredPermissions() { return EnumSet.of(AxiomPermission.TOOL); }

    @Override
    public void writeSettings(CompoundTag tag) {
        tag.putString("mode", mode.name());
        magnet.writeSettings(tag);
        tag.putString("group", group.name());
        tag.putInt("segments", segments);
        tag.putInt("iterations", iterations);
        tag.putFloat("spring", spring);
        tag.putFloat("straight", straight);
        tag.putFloat("attraction", attraction);
        tag.putFloat("attractionRadius", attractionRadius);
        tag.putFloat("repulsion", repulsion);
        tag.putFloat("repulsionRadius", repulsionRadius);
        tag.putFloat("baseRadius", baseRadius);
        tag.putFloat("threshold", threshold);
        tag.putFloat("repelStrength", repelStrength);
        tag.putFloat("defaultRepelRadius", defaultRepelRadius);
        variants.writeNbt(tag);
    }

    @Override
    public void loadSettings(CompoundTag tag) {
        if (tag.contains("mode")) {
            try { mode = Mode.valueOf(tag.getStringOr("mode", "")); } catch (Exception ignored) {}
        }
        magnet.loadSettings(tag);
        if (tag.contains("group")) {
            try { group = Group.valueOf(tag.getStringOr("group", "")); } catch (Exception ignored) {}
        }
        if (tag.contains("segments")) segments = tag.getIntOr("segments", 0);
        if (tag.contains("iterations")) iterations = tag.getIntOr("iterations", 0);
        if (tag.contains("spring")) spring = tag.getFloatOr("spring", 0f);
        if (tag.contains("straight")) straight = tag.getFloatOr("straight", 0f);
        if (tag.contains("attraction")) attraction = tag.getFloatOr("attraction", 0f);
        if (tag.contains("attractionRadius")) attractionRadius = tag.getFloatOr("attractionRadius", 0f);
        if (tag.contains("repulsion")) repulsion = tag.getFloatOr("repulsion", 0f);
        if (tag.contains("repulsionRadius")) repulsionRadius = tag.getFloatOr("repulsionRadius", 0f);
        if (tag.contains("baseRadius")) baseRadius = tag.getFloatOr("baseRadius", 0f);
        if (tag.contains("threshold")) threshold = tag.getFloatOr("threshold", 0f);
        if (tag.contains("repelStrength")) repelStrength = tag.getFloatOr("repelStrength", 0f);
        if (tag.contains("defaultRepelRadius")) defaultRepelRadius = tag.getFloatOr("defaultRepelRadius", 0f);
        variants.readNbtPresentOnly(tag, "");
    }

    @Override
    public void displayImguiOptions() {
        ImGuiSafe.text(I18n.get("tool.aetherflow.name"));
        ImGui.separator();

        // 模式切换(参考 ModellingTool)
        boolean wool = mode == Mode.WOOL;
        if (ImGui.radioButton(I18n.get("tool.aetherflow.mode_wool"), wool)) {
            if (!wool) {
                mode = Mode.WOOL;
                reset();
            }
        }
        ImGui.sameLine();
        if (ImGui.radioButton(I18n.get("tool.aetherflow.mode_magnet"), !wool)) {
            if (wool) {
                mode = Mode.MAGNET;
                reset();
            }
        }
        ImGui.separator();

        if (mode == Mode.MAGNET) {
            magnet.displayImguiOptions();
            return;
        }

        boolean top = group == Group.TOP;
        if (ImGui.radioButton(I18n.get("tool.aetherflow.group_top"), top)) group = Group.TOP;
        ImGui.sameLine();
        if (ImGui.radioButton(I18n.get("tool.aetherflow.group_bottom"), group == Group.BOTTOM)) group = Group.BOTTOM;
        ImGui.sameLine();
        if (ImGui.radioButton(I18n.get("tool.aetherflow.group_repel"), group == Group.REPEL)) group = Group.REPEL;
        ImGui.newLine();
        if (group == Group.REPEL) {
            ImGuiSafe.text(I18n.get("tool.aetherflow.group_counts_repel", repelGizmos.size()));
            ImGuiSafe.textDisabled(I18n.get("tool.aetherflow.repel_hint"));
            ImGui.separator();
            float[] rs = { repelStrength };
            if (ImGui.sliderFloat(I18n.get("tool.aetherflow.repel_strength"), rs, 0.05f, 1f)) repelStrength = rs[0];
            int sel = repelGizmos.getActiveGizmoIndex();
            if (sel >= 0 && sel < repelRadii.size()) {
                float[] rr2 = { repelRadii.get(sel) };
                if (ImGui.sliderFloat(I18n.get("tool.aetherflow.repel_radius"), rr2, 1f, 16f)) {
                    repelRadii.set(sel, rr2[0]);
                }
            } else {
                float[] dr = { defaultRepelRadius };
                if (ImGui.sliderFloat(I18n.get("tool.aetherflow.repel_default_radius"), dr, 1f, 16f)) defaultRepelRadius = dr[0];
                ImGuiSafe.textDisabled(I18n.get("tool.aetherflow.repel_none"));
            }
            ImGui.separator();
        } else {
            ImGuiSafe.text(I18n.get("tool.aetherflow.group_counts", topGizmos.size(), bottomGizmos.size()));
            ImGuiSafe.textDisabled(I18n.get("tool.aetherflow.add_hint"));
            ImGui.separator();
        }

        int[] si = { segments };
        if (ImGui.sliderInt(I18n.get("tool.aetherflow.segments"), si, 8, 128)) segments = si[0];
        int[] it = { iterations };
        if (ImGui.sliderInt(I18n.get("tool.aetherflow.iterations"), it, 50, 2000)) iterations = it[0];
        float[] sp = { spring };
        if (ImGui.sliderFloat(I18n.get("tool.aetherflow.spring"), sp, 0.5f, 1f)) spring = sp[0];
        float[] st = { straight };
        if (ImGui.sliderFloat(I18n.get("tool.aetherflow.straightness"), st, 0f, 0.5f)) straight = st[0];
        float[] at = { attraction };
        if (ImGui.sliderFloat(I18n.get("tool.aetherflow.attraction"), at, 0.01f, 0.2f)) attraction = at[0];
        float[] ar = { attractionRadius };
        if (ImGui.sliderFloat(I18n.get("tool.aetherflow.attraction_radius"), ar, 1f, 12f)) attractionRadius = ar[0];
        float[] re = { repulsion };
        if (ImGui.sliderFloat(I18n.get("tool.aetherflow.repulsion"), re, 0.05f, 1f)) repulsion = re[0];
        float[] rr = { repulsionRadius };
        if (ImGui.sliderFloat(I18n.get("tool.aetherflow.repulsion_radius"), rr, 0f, 4f)) repulsionRadius = rr[0];
        ImGui.separator();
        float[] br = { baseRadius };
        if (ImGui.sliderFloat(I18n.get("tool.aetherflow.base_radius"), br, 0.5f, 6f)) baseRadius = br[0];
        float[] th = { threshold };
        if (ImGui.sliderFloat(I18n.get("tool.aetherflow.threshold"), th, 0.1f, 1f)) threshold = th[0];
        ImGui.separator();

        // 变体：与其它 6 个工具共用同一入口与样式（色板 + 方块图标 + 勾选框）。
        VariantSelector.renderWithPalette("aetherflow", variants, variantPalette);

        ImGui.newLine();
        if (ImGui.button(I18n.get("tool.aetherflow.execute"))) execute();
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.aetherflow.hint_enter"));
    }


    @Override
    public void render(AxiomWorldRenderContext ctx) {
        if (mode == Mode.MAGNET) {
            magnet.render(ctx);
            return;
        }
        for (Gizmo g : topGizmos.getGizmos()) g.centerColour = 0xFF5050FF;   // 上端组:红
        for (Gizmo g : bottomGizmos.getGizmos()) g.centerColour = 0xFFFF5050;   // 下端组:蓝
        for (Gizmo g : repelGizmos.getGizmos()) g.centerColour = 0xFF50FFFF;   // 排斥区:青
        topGizmos.updateGizmos(ctx);
        bottomGizmos.updateGizmos(ctx);
        repelGizmos.updateGizmos(ctx);
        topGizmos.renderGizmos(ctx);
        bottomGizmos.renderGizmos(ctx);
        repelGizmos.renderGizmos(ctx);
        renderRepelSpheres(ctx);
        renderConnectLines(ctx);
        renderPreview(ctx);
    }

    /** 排斥区半径可视化:经纬网格球体(ShapeTool 同款) + 配置色(选中 active/未选 inactive)。 */
    private void renderRepelSpheres(AxiomWorldRenderContext ctx) {
        List<Gizmo> repels = repelGizmos.getGizmos();
        if (repels.isEmpty()) return;
        int activeIdx = repelGizmos.getActiveGizmoIndex();
        int lats = 8, lons = 12;
        for (int ri = 0; ri < repels.size(); ri++) {
            float r = ri < repelRadii.size() ? repelRadii.get(ri) : defaultRepelRadius;
            Vec3 c = repels.get(ri).getInterpPosition();
            int nLat = lats + 1, nLon = lons + 1;
            Point3d[] verts = new Point3d[nLat * nLon];
            int[][] faces = new int[lats * lons][4];
            for (int la = 0; la <= lats; la++) {
                double phi = la * Math.PI / lats;
                double sy = Math.cos(phi), sr = Math.sin(phi);
                for (int lo = 0; lo <= lons; lo++) {
                    double theta = lo * Math.PI * 2 / lons;
                    verts[la * nLon + lo] = new Point3d(
                        c.x + sr * Math.cos(theta) * r,
                        c.y + sy * r,
                        c.z + sr * Math.sin(theta) * r);
                }
            }
            int fi = 0;
            for (int la = 0; la < lats; la++) {
                for (int lo = 0; lo < lons; lo++) {
                    int a = la * nLon + lo;
                    faces[fi][0] = a;
                    faces[fi][1] = a + 1;
                    faces[fi][2] = a + nLon + 1;
                    faces[fi][3] = a + nLon;
                    fi++;
                }
            }
            Set<Long> edges = WireframeUtils.extractEdges(faces, null);
            boolean sel = ri == activeIdx;
            float cr = sel ? MoreScriptConfig.getAetherflowRepelColorR() : MoreScriptConfig.getAetherflowRepelInactiveR();
            float cg = sel ? MoreScriptConfig.getAetherflowRepelColorG() : MoreScriptConfig.getAetherflowRepelInactiveG();
            float cb = sel ? MoreScriptConfig.getAetherflowRepelColorB() : MoreScriptConfig.getAetherflowRepelInactiveB();
            WireframeUtils.renderThickEdges(ctx, verts, edges, cr, cg, cb, cr, cg, cb, 0.5f,
                MoreScriptConfig.getAetherflowRepelLineWidth(),
                MoreScriptConfig.isAetherflowRepelCrossLines(), false, false, 0f);
        }
    }

    /** 上端 × 下端全连接线(初始网络可视化,inactive 色厚线)。 */
    private void renderConnectLines(AxiomWorldRenderContext ctx) {
        List<Gizmo> top = topGizmos.getGizmos(), bottom = bottomGizmos.getGizmos();
        if (top.isEmpty() || bottom.isEmpty()) return;
        Point3d[] verts = new Point3d[top.size() * bottom.size() * 2];
        Set<Long> edges = new HashSet<>();
        int idx = 0;
        for (Gizmo a : top) {
            for (Gizmo b : bottom) {
                Vec3 va = a.getInterpPosition(), vb = b.getInterpPosition();
                verts[idx] = new Point3d(va.x, va.y, va.z);
                verts[idx + 1] = new Point3d(vb.x, vb.y, vb.z);
                edges.add(WireframeUtils.encodeEdge(idx, idx + 1));
                idx += 2;
            }
        }
        WireframeUtils.renderThickEdges(ctx, verts, edges,
            MoreScriptConfig.getAetherflowInactiveR(), MoreScriptConfig.getAetherflowInactiveG(), MoreScriptConfig.getAetherflowInactiveB(),
            MoreScriptConfig.getAetherflowInactiveR(), MoreScriptConfig.getAetherflowInactiveG(), MoreScriptConfig.getAetherflowInactiveB(),
            0.35f, MoreScriptConfig.getAetherflowLineWidth(),
            MoreScriptConfig.isAetherflowCrossLines(), MoreScriptConfig.isAetherflowRainbow(),
            MoreScriptConfig.isAetherflowRainbowPerEdge(), MoreScriptConfig.getAetherflowRainbowSpeed());
    }

    /** 收缩稳定形态骨架预览(active 色厚线),参数/点变化节流重算。 */
    private void renderPreview(AxiomWorldRenderContext ctx) {
        int key = previewHash();
        if (key != previewKey) {
            // 拖动 / 插值 / 拖参数滑块时 hash 每帧变化，完整 PBD 模拟每帧重跑会造成单帧尖峰；
            // 与 MagnetMode 一致：250 ms 内最多重算一次（hint 值仍持续变化，停下后立刻收敛）。
            long now = System.nanoTime();
            if (now - lastPreviewTime > 250_000_000L) {
                lastPreviewTime = now;
                previewKey = key;
                previewLines = computeNetwork();
            }
        }
        if (previewLines == null || previewLines.length == 0) return;
        int total = 0;
        for (WoolNetwork.Line line : previewLines) total += line.pts.length / 3;
        Point3d[] verts = new Point3d[total];
        Set<Long> edges = new HashSet<>();
        int idx = 0;
        for (WoolNetwork.Line line : previewLines) {
            int n = line.pts.length / 3;
            for (int k = 0; k < n; k++) {
                verts[idx] = new Point3d(line.pts[k * 3], line.pts[k * 3 + 1], line.pts[k * 3 + 2]);
                if (k > 0) edges.add(WireframeUtils.encodeEdge(idx - 1, idx));
                idx++;
            }
        }
        WireframeUtils.renderThickEdges(ctx, verts, edges,
            MoreScriptConfig.getAetherflowColorR(), MoreScriptConfig.getAetherflowColorG(), MoreScriptConfig.getAetherflowColorB(),
            MoreScriptConfig.getAetherflowColorR(), MoreScriptConfig.getAetherflowColorG(), MoreScriptConfig.getAetherflowColorB(),
            0.7f, MoreScriptConfig.getAetherflowLineWidth(),
            MoreScriptConfig.isAetherflowCrossLines(), MoreScriptConfig.isAetherflowRainbow(),
            MoreScriptConfig.isAetherflowRainbowPerEdge(), MoreScriptConfig.getAetherflowRainbowSpeed());
    }

    private int previewHash() {
        int h = segments * 31 + iterations;
        h = 31 * h + Float.floatToIntBits(spring);
        h = 31 * h + Float.floatToIntBits(straight);
        h = 31 * h + Float.floatToIntBits(attraction);
        h = 31 * h + Float.floatToIntBits(attractionRadius);
        h = 31 * h + Float.floatToIntBits(repulsion);
        h = 31 * h + Float.floatToIntBits(repulsionRadius);
        h = 31 * h + Float.floatToIntBits(repelStrength);
        for (Gizmo g : topGizmos.getGizmos()) {
            Vec3 v = g.getInterpPosition();
            h = 31 * h + Float.floatToIntBits((float) v.x);
            h = 31 * h + Float.floatToIntBits((float) v.y);
            h = 31 * h + Float.floatToIntBits((float) v.z);
        }
        for (Gizmo g : bottomGizmos.getGizmos()) {
            Vec3 v = g.getInterpPosition();
            h = 31 * h + Float.floatToIntBits((float) v.x);
            h = 31 * h + Float.floatToIntBits((float) v.y);
            h = 31 * h + Float.floatToIntBits((float) v.z);
        }
        for (int i = 0; i < repelGizmos.getGizmos().size(); i++) {
            Vec3 v = repelGizmos.getGizmos().get(i).getInterpPosition();
            h = 31 * h + Float.floatToIntBits((float) v.x);
            h = 31 * h + Float.floatToIntBits((float) v.y);
            h = 31 * h + Float.floatToIntBits((float) v.z);
            h = 31 * h + Float.floatToIntBits(i < repelRadii.size() ? repelRadii.get(i) : defaultRepelRadius);
        }
        return h;
    }

    private double[] collectRepelPts() {
        int n = repelGizmos.getGizmos().size();
        if (n == 0) return null;
        double[] out = new double[n * 4];
        for (int i = 0; i < n; i++) {
            Vec3 v = repelGizmos.getGizmos().get(i).getInterpPosition();
            out[i * 4] = v.x;
            out[i * 4 + 1] = v.y;
            out[i * 4 + 2] = v.z;
            out[i * 4 + 3] = i < repelRadii.size() ? repelRadii.get(i) : defaultRepelRadius;
        }
        return out;
    }

    private WoolNetwork.Line[] computeNetwork() {
        List<Gizmo> top = topGizmos.getGizmos(), bottom = bottomGizmos.getGizmos();
        if (top.isEmpty() || bottom.isEmpty()) return null;
        double[] t = new double[top.size() * 3];
        for (int i = 0; i < top.size(); i++) {
            Vec3 v = top.get(i).getInterpPosition();
            t[i * 3] = v.x; t[i * 3 + 1] = v.y; t[i * 3 + 2] = v.z;
        }
        double[] b = new double[bottom.size() * 3];
        for (int i = 0; i < bottom.size(); i++) {
            Vec3 v = bottom.get(i).getInterpPosition();
            b[i * 3] = v.x; b[i * 3 + 1] = v.y; b[i * 3 + 2] = v.z;
        }
        return WoolNetwork.compute(t, b, segments, iterations,
            spring, straight, attraction, attractionRadius, repulsion, repulsionRadius,
            collectRepelPts(), repelStrength);
    }

    @Override
    public UserAction.ActionResult callAction(UserAction action, Object data) {
        if (mode == Mode.MAGNET) {
            return magnet.callAction(action, data);
        }
        switch (action) {
            case LEFT_MOUSE -> {
                if (topGizmos.leftClick()) return UserAction.ActionResult.USED_STOP;
                if (bottomGizmos.leftClick()) return UserAction.ActionResult.USED_STOP;
                if (repelGizmos.leftClick()) return UserAction.ActionResult.USED_STOP;
            }
            case RIGHT_MOUSE -> {
                var hit = Tool.raycastBlock();
                if (hit != null) {
                    switch (group) {
                        case TOP -> topGizmos.addGizmo(Vec3.atCenterOf(hit.getBlockPos()));
                        case BOTTOM -> bottomGizmos.addGizmo(Vec3.atCenterOf(hit.getBlockPos()));
                        case REPEL -> {
                            repelGizmos.addGizmo(Vec3.atCenterOf(hit.getBlockPos()));
                            repelRadii.add(defaultRepelRadius);
                        }
                    }
                }
                return UserAction.ActionResult.USED_STOP;
            }
            case DELETE -> {
                // 这里刻意**不用**基类的 deleteGizmo()：
                // 那个方法按 undoableGizmoLists() 顺序命中第一个非空列表，
                // 而本工具的删除必须按当前 group 路由(选中 TOP 组时不能删掉 BOTTOM 的点)，
                // 且排斥组还要同步移除平行列表 repelRadii 里的半径。
                if (deleteGizmosInCurrentGroup()) return UserAction.ActionResult.USED_STOP;
            }
            case UNDO -> {
                // 只回退**一组**控制点(基类内部按固定顺序遍历三组)。
                // 必须保留 if：返回 false 时控制流落到 switch 之后的 NOT_HANDLED，
                // 把这次 Ctrl+Z 交给 Axiom 去撤销世界修改 —— 否则按键被吞、方块永远撤不掉。
                if (undoGizmos()) return UserAction.ActionResult.USED_STOP;
            }
            case REDO -> {
                if (redoGizmos()) return UserAction.ActionResult.USED_STOP;
            }
            case ENTER -> {
                // 无论是否真的执行都消费 ENTER：点不够时 execute() 只输出提示，按键语义不变
                execute();
                return UserAction.ActionResult.USED_STOP;
            }
            default -> { return UserAction.ActionResult.NOT_HANDLED; }
        }
        return UserAction.ActionResult.NOT_HANDLED;
    }

    /**
     * 删除当前 group 的控制点；真的删掉了(该组数量变少)才返回 true。
     *
     * <p>判断不依赖 {@code GizmoList.delete()} 的返回值 —— 它是 {@code void}：
     * 有选中点就删那一个，没有选中点则整体 {@code clear()}（基类清空逻辑同款判断）。
     */
    private boolean deleteGizmosInCurrentGroup() {
        switch (group) {
            case TOP -> {
                int before = topGizmos.size();
                topGizmos.delete();
                if (topGizmos.size() == before) return false;
            }
            case BOTTOM -> {
                int before = bottomGizmos.size();
                bottomGizmos.delete();
                if (bottomGizmos.size() == before) return false;
            }
            case REPEL -> {
                int before = repelGizmos.size();
                int idx = repelGizmos.getActiveGizmoIndex();
                repelGizmos.delete();
                if (repelGizmos.size() == before) return false;
                // 有选中点：只删对应的一条半径；
                // 无选中点(delete() 走 clear())：整体清空，否则平行列表会残留旧半径，
                // 下一次在该组放点时会套用到错误的默认半径。
                if (idx >= 0 && idx < repelRadii.size()) repelRadii.remove(idx);
                else repelRadii.clear();
            }
        }
        // 通过基类回调作废缓存，与统一路径保持一致(不要绕过它直接改字段)
        onGizmosChanged();
        return true;
    }

    /**
     * 执行一次收缩并放置方块。
     *
     * @return 是否真的执行了(点不够、算不出网络时返回 false)。
     *         调用方据此决定要不要清控制点 —— 什么都没做时绝不能清，
     *         否则用户刚放下、还没执行的点会被白白扔掉。
     */
    private boolean execute() {
        WoolNetwork.Line[] lines = computeNetwork();
        if (lines == null || lines.length == 0) {
            MoreScriptIDE.addOutput(I18n.get("tool.aetherflow.need_points"));
            return false;
        }
        // 线段源(7 元组 x0,y0,z0,x1,y1,z1,r):每段一个元柱,两点远也连续覆盖
        int segCount = 0;
        for (WoolNetwork.Line line : lines) segCount += line.pts.length / 3 - 1;
        double[] sources = new double[segCount * 7];
        int off = 0;
        for (WoolNetwork.Line line : lines) {
            double[] p = line.pts;
            int n = p.length / 3;
            for (int k = 0; k < n - 1; k++) {
                sources[off++] = p[k * 3];
                sources[off++] = p[k * 3 + 1];
                sources[off++] = p[k * 3 + 2];
                sources[off++] = p[(k + 1) * 3];
                sources[off++] = p[(k + 1) * 3 + 1];
                sources[off++] = p[(k + 1) * 3 + 2];
                sources[off++] = baseRadius;
            }
        }
        int[] result = VoxelizationHelper.executeMetaballSegments(sources, threshold,
            variants,
            null,   // out（不收集明细）
            // resolver：让调色板里选的方块真正参与生成（此前传 null → 方块选择不生效）
            (x, y, z, ty, fill) -> variantPalette.resolve(ty),
            // undoOp：此前传 null，导致 Ctrl+Z 撤销这批方块时三组控制点不会跟着还原
            new AetherFlowUndoOp());
        // 有效性统一走 VoxelizationHelper.Header 的具名访问器（勿写裸下标或长度比较）：
        //   isValid —— null、或长度不足 HEADER_SIZE（= 原生调用失败）
        //   isEmpty —— 只有统计头、一个方块都没放下
        // 两者都不算"执行成功"：不输出、不清控制点，用户可调参后重试。
        // 只判 isValid 会把"算出来是空的"当成成功，白清掉用户刚放下的点。
        if (!VoxelizationHelper.Header.isValid(result)
            || VoxelizationHelper.Header.isEmpty(result)) return false;
        MoreScriptIDE.addOutput(I18n.get("tool.aetherflow.executed",
            VoxelizationHelper.Header.hit(result)));
        // 只有真的执行了才清控制点
        discardGizmosAfterExecute();
        return true;
    }

    // ---- 统一撤销支持(基类 AbstractVoxelTool) ----

    /**
     * 参与撤销的控制点：三组线网控制点 + 磁铁模式的两组磁极。
     *
     * <p><b>顺序固定为 TOP → BOTTOM → REPEL → POLE → REPEL-磁铁</b>：基类按此顺序
     * 拍快照与恢复，漂移会让状态错位。
     *
     * <p>两种模式互斥（{@code callAction} 里 MAGNET 模式整体委托给 {@code magnet}），
     * 同一时刻至多一组非空，所以一起纳入既不会互相干扰，又让<b>两种模式都能在
     * Ctrl+Z 撤销方块时还原自己的控制点</b>。
     *
     * <p>必须是固定列表、<b>不能</b>按当前模式动态返回：撤销可能发生在模式切换之后，
     * 那样快照数量与容器数量就对不上了。
     */
    @Override
    protected List<GizmoList> undoableGizmoLists() {
        return List.of(topGizmos, bottomGizmos, repelGizmos,
            magnet.poleGizmos(), magnet.repelGizmos());
    }

    /**
     * 控制点被增删/撤销/重做后作废本工具的预览缓存。
     *
     * <p>撤销控制点时点的位置是"回退"而不是"移动"，{@code updateGizmos} 的
     * 位置变化检测捕捉不到，所以必须在这里显式作废；否则预览线会一直停在旧形态。
     */
    @Override
    protected void onGizmosChanged() {
        super.onGizmosChanged();
        previewLines = null;
        previewKey = Integer.MIN_VALUE;
        magnet.onGizmosChanged();   // 磁铁模式另有一份预览缓存，一并作废
    }

    /**
     * 执行成功后把三组控制点一起清掉。本工具没有 keepOnExecute 开关
     * (基类字段默认 false 且本工具不渲染该复选框)，所以统一走"连历史一起丢"：
     * 这些"添加控制点"的历史条目已经随方块改动一起进了世界撤销栈，
     * 再留在 gizmo 历史里只会让后续 Ctrl+Z 先去撤控制点、撤不到刚放的方块。
     */
    private void discardGizmosAfterExecute() {
        clearGizmosAndHistory();
    }

    /**
     * 世界撤销时还原三组控制点 + 与 repelGizmos 平行的半径列表。
     * 快照在自己构造里拍：基类只负责控制点位置。
     */
    private class AetherFlowUndoOp extends GizmoSnapshotUndoOp {
        private final List<Float> repelRadiiSnapshot;

        AetherFlowUndoOp() {
            // 必须先 super()：基类构造里就拍完了控制点快照，随后点可能被清空
            super();
            this.repelRadiiSnapshot = new ArrayList<>(repelRadii);
        }

        @Override
        protected void restoreToolState() {
            // 此刻控制点已由基类按快照重建完毕，所以直接对齐 gizmo 数量即可。
            // 半径与控制点平行：按快照整体替换，避免残留上一次的长度。
            int n = Math.min(repelGizmos.getGizmos().size(), repelRadiiSnapshot.size());
            repelRadii.clear();
            for (int i = 0; i < n; i++) repelRadii.add(repelRadiiSnapshot.get(i));
        }
    }

    @Override public void reset() {
        previewLines = null;
        previewKey = Integer.MIN_VALUE;
        magnet.reset();
    }
}
