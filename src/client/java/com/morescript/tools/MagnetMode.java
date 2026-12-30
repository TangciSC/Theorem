package com.morescript.tools;

import java.util.ArrayList;
import net.minecraft.world.InteractionResult;
import java.util.List;
import java.util.HashSet;
import java.util.Set;

import com.github.quickhull3d.Point3d;
import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.gizmo.Gizmo;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.tools.modelling.GizmoList;
import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptConfig;
import com.morescript.ide.MoreScriptIDE;
import com.morescript.tools.aetherflow.MagnetNetwork;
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

/**
 * 以太流·磁场线模式(羊毛收缩的姊妹算法):
 * N-S 磁极 → 1/r^D 磁场 → 正极球面自动发射 N 条场线(RK4)→ 曲线束 → 元球输出。
 * 由 AetherFlowTool 持有并委托(非独立工具);计算 Rust + rayon 并行,回退 Java 参考。
 */
final class MagnetMode {

    enum Group { POLE, REPEL }

    private Group group = Group.POLE;
    private final GizmoList poleGizmos = new GizmoList();   // 磁极(强度列表平行)
    private final List<Float> poleStrengths = new ArrayList<>();   // 每极强度 ±(正 = N 极发射)
    private final GizmoList repelGizmos = new GizmoList();  // 排斥区(场线终止)
    private final List<Float> repelRadii = new ArrayList<>();

    // 磁场参数
    private int decay = 2;
    private int density = 12;
    private float step = 0.5f;
    private int maxSteps = 300;
    private float defaultStrength = 1f;
    private float defaultRepelRadius = 2f;

    // 元球输出参数(与羊毛共用语义)
    private float baseRadius = 0.8f;
    private float threshold = 0.5f;
    /**
     * 变体类别开关。旧字段无初始化器（Java 默认 false），
     * 故用 {@link VariantOptions#none()} 保持原「默认不启用任何变体」行为。
     * NBT 前缀 "magnet." 与旧键名一致，存档兼容。
     */
    private final VariantOptions variants = VariantOptions.none();

    /**
     * 方块调色板：**只用于把变体选择区渲染成与其它工具一致的样式**
     * （色板 + 每类的方块图标 + 勾选框）。理由同 {@code AetherFlowTool}：
     * 本工具的方块取自世界，调色板不参与生成。
     */
    private final BlockPalette variantPalette = new BlockPalette();

    // 预览缓存
    private MagnetNetwork.Line[] previewLines;
    private int previewKey = Integer.MIN_VALUE;
    private long lastPreviewTime;   // 预览重算节流

    MagnetMode() {}

    void writeSettings(CompoundTag tag) {
        tag.putString("magnet.group", group.name());
        tag.putInt("magnet.decay", decay);
        tag.putInt("magnet.density", density);
        tag.putFloat("magnet.step", step);
        tag.putInt("magnet.maxSteps", maxSteps);
        tag.putFloat("magnet.defaultStrength", defaultStrength);
        tag.putFloat("magnet.defaultRepelRadius", defaultRepelRadius);
        tag.putFloat("magnet.baseRadius", baseRadius);
        tag.putFloat("magnet.threshold", threshold);
        variants.writeNbt(tag, "magnet.");
    }

    void loadSettings(CompoundTag tag) {
        if (tag.contains("magnet.group")) {
            try { group = Group.valueOf(tag.getStringOr("magnet.group", "")); } catch (Exception ignored) {}
        }
        if (tag.contains("magnet.decay")) decay = tag.getIntOr("magnet.decay", 0);
        if (tag.contains("magnet.density")) density = tag.getIntOr("magnet.density", 0);
        if (tag.contains("magnet.step")) step = tag.getFloatOr("magnet.step", 0f);
        if (tag.contains("magnet.maxSteps")) maxSteps = tag.getIntOr("magnet.maxSteps", 0);
        if (tag.contains("magnet.defaultStrength")) defaultStrength = tag.getFloatOr("magnet.defaultStrength", 0f);
        if (tag.contains("magnet.defaultRepelRadius")) defaultRepelRadius = tag.getFloatOr("magnet.defaultRepelRadius", 0f);
        if (tag.contains("magnet.baseRadius")) baseRadius = tag.getFloatOr("magnet.baseRadius", 0f);
        if (tag.contains("magnet.threshold")) threshold = tag.getFloatOr("magnet.threshold", 0f);
        variants.readNbtPresentOnly(tag, "magnet.");
    }

    void displayImguiOptions() {
        boolean pole = group == Group.POLE;
        if (ImGui.radioButton(I18n.get("tool.aetherflow.group_pole"), pole)) group = Group.POLE;
        ImGui.sameLine();
        if (ImGui.radioButton(I18n.get("tool.aetherflow.group_repel"), group == Group.REPEL)) group = Group.REPEL;
        ImGui.newLine();
        if (group == Group.POLE) {
            ImGuiSafe.text(I18n.get("tool.aetherflow.group_counts_pole", poleGizmos.size()));
            ImGuiSafe.textDisabled(I18n.get("tool.aetherflow.pole_hint"));
            int sel = poleGizmos.getActiveGizmoIndex();
            if (sel >= 0 && sel < poleStrengths.size()) {
                float[] ps = { poleStrengths.get(sel) };
                if (ImGui.sliderFloat(I18n.get("tool.aetherflow.pole_strength"), ps, -5f, 5f)) {
                    poleStrengths.set(sel, ps[0]);
                    previewKey = Integer.MIN_VALUE;
                }
            } else {
                float[] ds = { defaultStrength };
                if (ImGui.sliderFloat(I18n.get("tool.aetherflow.pole_default_strength"), ds, -5f, 5f)) defaultStrength = ds[0];
                ImGuiSafe.textDisabled(I18n.get("tool.aetherflow.pole_none"));
            }
            ImGui.separator();
        } else {
            ImGuiSafe.text(I18n.get("tool.aetherflow.group_counts_repel", repelGizmos.size()));
            ImGuiSafe.textDisabled(I18n.get("tool.aetherflow.repel_hint"));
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
        }

        // 磁场参数
        int[] dc = { decay };
        if (ImGui.sliderInt(I18n.get("tool.aetherflow.decay"), dc, 1, 3)) { decay = dc[0]; previewKey = Integer.MIN_VALUE; }
        int[] dn = { density };
        if (ImGui.sliderInt(I18n.get("tool.aetherflow.density"), dn, 6, 60)) { density = dn[0]; previewKey = Integer.MIN_VALUE; }
        float[] st = { step };
        if (ImGui.sliderFloat(I18n.get("tool.aetherflow.step"), st, 0.1f, 2f)) { step = st[0]; previewKey = Integer.MIN_VALUE; }
        int[] ms = { maxSteps };
        if (ImGui.sliderInt(I18n.get("tool.aetherflow.max_steps"), ms, 100, 500)) { maxSteps = ms[0]; previewKey = Integer.MIN_VALUE; }
        ImGui.separator();
        float[] br = { baseRadius };
        if (ImGui.sliderFloat(I18n.get("tool.aetherflow.base_radius"), br, 0.5f, 6f)) baseRadius = br[0];
        float[] th = { threshold };
        if (ImGui.sliderFloat(I18n.get("tool.aetherflow.threshold"), th, 0.1f, 1f)) threshold = th[0];
        ImGui.separator();

        // 变体：与其它 6 个工具共用同一入口与样式（色板 + 方块图标 + 勾选框）。
        VariantSelector.renderWithPalette("magnet", variants, variantPalette);

        ImGui.newLine();
        if (ImGui.button(I18n.get("tool.aetherflow.execute"))) execute();
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.aetherflow.hint_enter"));
    }


    void render(AxiomWorldRenderContext ctx) {
        List<Gizmo> poles = poleGizmos.getGizmos();
        for (int i = 0; i < poles.size(); i++) {
            float s = i < poleStrengths.size() ? poleStrengths.get(i) : defaultStrength;
            poles.get(i).centerColour = s > 0 ? 0xFFFF5050 : 0xFF5050FF;   // N 极红 / S 极蓝
        }
        for (Gizmo g : repelGizmos.getGizmos()) g.centerColour = 0xFF50FFFF;   // 排斥区:青
        poleGizmos.updateGizmos(ctx);
        repelGizmos.updateGizmos(ctx);
        poleGizmos.renderGizmos(ctx);
        repelGizmos.renderGizmos(ctx);
        renderRepelSpheres(ctx);
        renderPreview(ctx);
    }

    /** 排斥区半径可视化:经纬网格球体 + 配置色(与羊毛模式同款)。 */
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

    /** 场线线框预览(active 色厚线),参数/点变化 250ms 节流重算。 */
    private void renderPreview(AxiomWorldRenderContext ctx) {
        int key = previewHash();
        if (key != previewKey) {
            long now = System.nanoTime();
            if (now - lastPreviewTime > 250_000_000L) {
                lastPreviewTime = now;
                previewKey = key;
                previewLines = computeLines();
            }
        }
        if (previewLines == null || previewLines.length == 0) return;
        int total = 0;
        for (MagnetNetwork.Line line : previewLines) total += line.pts.length / 3;
        Point3d[] verts = new Point3d[total];
        Set<Long> edges = new HashSet<>();
        int idx = 0;
        for (MagnetNetwork.Line line : previewLines) {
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
        int h = decay * 31 + density;
        h = 31 * h + Float.floatToIntBits(step);
        h = 31 * h + maxSteps;
        for (int i = 0; i < poleGizmos.getGizmos().size(); i++) {
            Vec3 v = poleGizmos.getGizmos().get(i).getInterpPosition();
            h = 31 * h + Float.floatToIntBits((float) v.x);
            h = 31 * h + Float.floatToIntBits((float) v.y);
            h = 31 * h + Float.floatToIntBits((float) v.z);
            h = 31 * h + Float.floatToIntBits(i < poleStrengths.size() ? poleStrengths.get(i) : defaultStrength);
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

    /** 域:磁极 + 排斥包围盒 + pad(场线可能绕行,pad 大些)。 */
    private double[] computeDomain() {
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, minZ = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        boolean any = false;
        for (GizmoList list : new GizmoList[]{poleGizmos, repelGizmos}) {
            for (Gizmo g : list.getGizmos()) {
                Vec3 v = g.getInterpPosition();
                minX = Math.min(minX, v.x); minY = Math.min(minY, v.y); minZ = Math.min(minZ, v.z);
                maxX = Math.max(maxX, v.x); maxY = Math.max(maxY, v.y); maxZ = Math.max(maxZ, v.z);
                any = true;
            }
        }
        if (!any) return null;
        double pad = 15.0;
        return new double[]{minX - pad, minY - pad, minZ - pad, maxX + pad, maxY + pad, maxZ + pad};
    }

    private double[] collectPoles() {
        List<Gizmo> gz = poleGizmos.getGizmos();
        if (gz.isEmpty()) return null;
        double[] out = new double[gz.size() * 4];
        for (int i = 0; i < gz.size(); i++) {
            Vec3 v = gz.get(i).getInterpPosition();
            out[i * 4] = v.x;
            out[i * 4 + 1] = v.y;
            out[i * 4 + 2] = v.z;
            out[i * 4 + 3] = i < poleStrengths.size() ? poleStrengths.get(i) : defaultStrength;
        }
        return out;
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

    private MagnetNetwork.Line[] computeLines() {
        double[] poles = collectPoles();
        if (poles == null) return null;
        double[] domain = computeDomain();
        if (domain == null) return null;
        return MagnetNetwork.fieldLines(poles, collectRepelPts(), domain, decay, density, step, maxSteps);
    }

    UserAction.ActionResult callAction(UserAction action, Object data) {
        switch (action) {
            case LEFT_MOUSE -> {
                if (poleGizmos.leftClick()) return UserAction.ActionResult.USED_STOP;
                if (repelGizmos.leftClick()) return UserAction.ActionResult.USED_STOP;
            }
            case RIGHT_MOUSE -> {
                var hit = com.moulberry.axiom.tools.Tool.raycastBlock();
                if (hit != null) {
                    switch (group) {
                        case POLE -> {
                            // Axiom addGizmo 在选中时插入 activeGizmo+1 位置 → 平行列表同步插入
                            int ins = poleGizmos.getActiveGizmoIndex();
                            poleGizmos.addGizmo(Vec3.atCenterOf(hit.getBlockPos()));
                            if (ins >= 0) poleStrengths.add(ins + 1, defaultStrength);
                            else poleStrengths.add(defaultStrength);
                        }
                        case REPEL -> {
                            int ins = repelGizmos.getActiveGizmoIndex();
                            repelGizmos.addGizmo(Vec3.atCenterOf(hit.getBlockPos()));
                            if (ins >= 0) repelRadii.add(ins + 1, defaultRepelRadius);
                            else repelRadii.add(defaultRepelRadius);
                        }
                    }
                }
                return UserAction.ActionResult.USED_STOP;
            }
            case DELETE -> {
                switch (group) {
                    case POLE -> {
                        int idx = poleGizmos.getActiveGizmoIndex();
                        poleGizmos.delete();
                        if (idx >= 0 && idx < poleStrengths.size()) {
                            poleStrengths.remove(idx);
                        } else {
                            syncStrengths();   // 无选中(清空全部)/失配 → 按数量对齐
                        }
                    }
                    case REPEL -> {
                        int idx = repelGizmos.getActiveGizmoIndex();
                        repelGizmos.delete();
                        if (idx >= 0 && idx < repelRadii.size()) {
                            repelRadii.remove(idx);
                        } else {
                            syncRadii(repelRadii);
                        }
                    }
                }
                onGizmosChanged();   // 删除后预览必须重算(元素已变，位置检测同样捕捉不到)
                return UserAction.ActionResult.USED_STOP;
            }
            case UNDO -> {
                // 保持「真的回退了一步才消费按键」的语义：两组都没历史时落到
                // switch 之后的 NOT_HANDLED，把这次 Ctrl+Z 让给 Axiom 撤销世界修改。
                // (注：本类不是 AbstractVoxelTool 子类，拿不到 undoGizmos()，
                //  故沿用 GizmoList.undo() 的返回值判断；语义与基类一致。)
                boolean undone = false;
                if (poleGizmos.undo()) {
                    syncStrengths();   // 强度不随历史精确回退,至少数量对齐(近似)
                    undone = true;
                } else if (repelGizmos.undo()) {
                    syncRadii(repelRadii);
                    undone = true;
                }
                if (undone) {
                    onGizmosChanged();
                    return UserAction.ActionResult.USED_STOP;
                }
            }
            case REDO -> {
                boolean redone = false;
                if (poleGizmos.redo()) {
                    syncStrengths();
                    redone = true;
                } else if (repelGizmos.redo()) {
                    syncRadii(repelRadii);
                    redone = true;
                }
                if (redone) {
                    onGizmosChanged();
                    return UserAction.ActionResult.USED_STOP;
                }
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
     * 控制点增删/撤销/重做之后的缓存收尾。
     *
     * <p>本类不是 {@code AbstractVoxelTool} 的子类（它是被 AetherFlowTool 持有并委托的
     * 模式实现），所以手动对齐基类 {@code onGizmosChanged()} 的语义：本模式没有网格缓存，
     * 只需作废预览 —— {@code updateGizmos} 的位置变化检测捕捉不到"整点回退"，
     * 不作废的话场线预览会一直停在旧形态。
     *
     * <p>包级可见性：{@code AetherFlowTool.onGizmosChanged()} 要连带作废本模式的预览缓存。
     */
    void onGizmosChanged() {
        previewLines = null;
        previewKey = Integer.MIN_VALUE;
        // 平行表与控制点数量对齐：控制点可能被 AetherFlowTool 的统一撤销改掉
        // （基类 clearGizmosAndHistory 会一并清空磁极），不对齐的话下次放点会套用错的默认值。
        // syncStrengths / syncRadii 都是"多则截断、少则补默认"的幂等操作，重复调用安全。
        syncStrengths();
        syncRadii(repelRadii);
    }

    // ---- 交给 AetherFlowTool 纳入统一撤销 ----

    /**
     * 磁极控制点。两组顺序固定 POLE → REPEL，由 {@code AetherFlowTool.undoableGizmoLists()}
     * 拼进统一撤销列表 —— 这样 Ctrl+Z 撤销这类方块时磁极也会跟着还原
     * （此前它的 undoOp 一直是 null，永远不回滚）。
     */
    GizmoList poleGizmos() {
        return this.poleGizmos;
    }

    /** 排斥区控制点，见 {@link #poleGizmos()}。 */
    GizmoList repelGizmos() {
        return this.repelGizmos;
    }

    /** UNDO/REDO 后同步磁极强度列表与 gizmo 数量对齐(近似:多则截断,少则补默认)。 */
    private void syncStrengths() {
        int size = poleGizmos.getGizmos().size();
        while (poleStrengths.size() > size) poleStrengths.remove(poleStrengths.size() - 1);
        while (poleStrengths.size() < size) poleStrengths.add(defaultStrength);
    }

    /** UNDO/REDO 后同步平行列表数量(近似:多则截断,少则补默认)。 */
    private void syncRadii(List<Float> list) {
        int size = repelGizmos.getGizmos().size();
        while (list.size() > size) list.remove(list.size() - 1);
        while (list.size() < size) list.add(defaultRepelRadius);
    }

    /**
     * 执行一次磁场线生成并放置方块。
     *
     * @return 是否真的执行了(点不够、算不出场线时返回 false)。
     *         调用方据此决定要不要清控制点 —— 什么都没做时绝不能清，
     *         否则用户刚放下、还没执行的磁极/排斥点会被白白扔掉。
     */
    private boolean execute() {
        MagnetNetwork.Line[] lines = computeLines();
        if (lines == null || lines.length == 0) {
            MoreScriptIDE.addOutput(I18n.get("tool.aetherflow.need_poles"));
            return false;
        }
        int segCount = 0;
        for (MagnetNetwork.Line line : lines) segCount += line.pts.length / 3 - 1;
        if (segCount <= 0) {
            MoreScriptIDE.addOutput(I18n.get("tool.aetherflow.need_poles"));
            return false;
        }
        double[] sources = new double[segCount * 7];
        int off = 0;
        for (MagnetNetwork.Line line : lines) {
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
            // undoOp 仍传 null：世界撤销时还原控制点需要 GizmoSnapshotUndoOp，
            // 而它是 AbstractVoxelTool 的 protected 内部类。本类**不是**该基类的子类
            // （它不实现 Tool、由 AetherFlowTool 持有并委托，继承会带上用不到的
            // gizmoList/palette/debug 与一堆哑实现），所以这里只能留空。
            // 后果：撤销这批方块时磁极/排斥点不会跟着还原(改动前也是这个行为)。
            null);
        // 有效性统一走 VoxelizationHelper.Header 的具名访问器（勿写裸下标或长度比较）：
        //   isValid —— null、或长度不足 HEADER_SIZE（= 原生调用失败）
        //   isEmpty —— 只有统计头、一个方块都没放下
        // 两者都不算"执行成功"：不输出、不清控制点，用户可调参后重试。
        if (!VoxelizationHelper.Header.isValid(result)
            || VoxelizationHelper.Header.isEmpty(result)) return false;
        MoreScriptIDE.addOutput(I18n.get("tool.aetherflow.executed",
            VoxelizationHelper.Header.hit(result)));
        // 只有真的执行了才清控制点。
        // 本类没有 keepOnExecute 开关（该开关属于 AbstractVoxelTool，见 AetherFlowTool），
        // 所以统一"连历史一起丢"：这些添加控制点的历史条目已经随方块改动进了世界撤销栈，
        // 再留在 gizmo 历史里只会让后续 Ctrl+Z 先去撤控制点、撤不到刚放的方块。
        clearGizmosAndHistory();
        return true;
    }

    /**
     * 清空两组控制点并丢弃其 gizmo 历史。
     *
     * <p>刻意模仿基类 {@code AbstractVoxelTool#clearGizmosAndHistory()} 的两步：
     * 先用 Axiom 原生的 {@code ClearGizmos} 动作清点(不 push 历史)，
     * 再直接丢弃历史缓冲；<b>不要</b>写成 {@code while (!list.getGizmos().isEmpty()) list.undo();}
     * —— 那会把历史游标一路推回栈底、留下脏 redo 记录，后续 Ctrl+Z/REDO 语义全乱。
     */
    private void clearGizmosAndHistory() {
        for (GizmoList list : new GizmoList[]{ poleGizmos, repelGizmos }) {
            new GizmoList.ClearGizmos().apply(list);
            list.getHistoryBuffer().clear();
        }
        // 点数已变，平行列表与预览都要跟着归零
        poleStrengths.clear();
        repelRadii.clear();
        onGizmosChanged();
    }

    void reset() {
        previewLines = null;
        previewKey = Integer.MIN_VALUE;
        lastPreviewTime = 0;
    }
}
