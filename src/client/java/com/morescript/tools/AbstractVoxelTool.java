package com.morescript.tools;

import com.github.quickhull3d.Point3d;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.tools.Tool;
import com.moulberry.axiom.tools.modelling.GizmoList;
import com.moulberry.axiom.world_modification.undo.AdditionalUndoOperation;
import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptConfig;
import com.morescript.tools.shared.BlockPalette;
import com.morescript.tools.shared.VariantSelector;
import com.morescript.tools.shared.DebugReport;
import com.morescript.tools.shared.VariantSelector;
import com.morescript.ui.ImGuiSafe;
import com.morescript.tools.shared.VoxelBlockStates;
import com.morescript.tools.shared.VariantSelector;
import com.morescript.tools.shared.VariantOptions;
import com.morescript.tools.shared.VariantSelector;
import com.morescript.tools.shared.VoxelizationHelper;
import com.morescript.tools.shared.RebuildThrottle;
import com.morescript.tools.shared.VariantSelector;
import imgui.moulberry92.ImGui;
import net.fabricmc.loader.api.FabricLoader;
import org.lwjgl.opengl.GL11;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 体素类工具公共基类：承载 gizmo 列表、方块变体开关、调色板、网格缓存与调试统计，
 * 以及共享的 NBT 读写与 ImGui 片段。行为与各工具原有实现保持一致。
 */
public abstract class AbstractVoxelTool implements Tool {

    protected final GizmoList gizmoList = new GizmoList();
    protected final char iconChar;

    protected boolean keepOnExecute;
    /**
     * 方块变体类别开关。此前是 7 个独立 boolean 字段，改为位掩码参数对象 ——
     * 新增类别只需在 {@link VariantOptions} 追加一个 bit，调用链签名零变更。
     */
    protected final VariantOptions variants = new VariantOptions();

    protected final VoxelizationHelper.Result debug = new VoxelizationHelper.Result();
    protected final BlockPalette palette = new BlockPalette();

    protected int lastGizmoHash;
    protected Point3d[] cachedVertices;
    protected int[][] cachedFaces;
    private Set<Long> cachedEdges;
    private int lastEdgesHash;

    /** 渲染期网格重建节流：拖动/插值/拖滑块时限制重建频率，执行体素化前会 reset。 */
    protected final RebuildThrottle meshThrottle = new RebuildThrottle();

    protected AbstractVoxelTool(char iconChar) {
        this.iconChar = iconChar;
    }

    @Override public char iconChar() { return this.iconChar; }
    @Override public String keybindId() { return null; }
    @Override public int defaultKeybind() { return 0; }
    @Override public EnumSet<AxiomPermission> requiredPermissions() { return EnumSet.of(AxiomPermission.TOOL); }

    // ---- NBT 共享读写 ----

    protected void writeCommonSettings(CompoundTag tag) {
        palette.writeNbt(tag);
        tag.putBoolean("keepOnExecute", keepOnExecute);
        variants.writeNbt(tag);
    }

    protected void loadCommonSettings(CompoundTag tag) {
        palette.readNbt(tag);
        keepOnExecute = tag.getBooleanOr("keepOnExecute", false);
        variants.readNbt(tag);
    }

    // ---- ImGui 共享片段 ----

    /** “执行后保留线框”复选框 + 提示。 */
    protected void renderKeepOnExecuteCheckbox() {
        boolean v = keepOnExecute;
        if (ImGui.checkbox(I18n.get("tool.common.keep_execute"), v)) keepOnExecute = !v;
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("tool.common.keep_tooltip"));
    }

    /**
     * 渲染**本工具自己的**变体选择区（折叠菜单 + 色板 + 槽位勾选框 + 配置开关）。
     *
     * <p>实际渲染委托给 {@link VariantSelector#renderWithPalette}，
     * 与 {@code AetherFlowTool} / {@code MagnetMode}（它们没有色板，走
     * {@link VariantSelector#render}）在折叠菜单、默认状态、文案上完全一致。
     *
     * <p><b>本方法只负责渲染，不包折叠菜单</b> —— 调用方需要自己决定放在哪个位置。
     * 折叠菜单由 {@code VariantSelector} 内部处理，所以调用方直接调本方法即可。
     *
     * @param toolId 本工具的唯一 id（用于隔离 ImGui 折叠/控件状态），不可为空
     */
    protected void renderVariantToggles(String toolId) {
        VariantSelector.renderWithPalette(toolId, variants, palette);
    }

    /**
     * 渲染本工具的变体选择区，并在展开区域内部插入额外内容（通常是"工具预设"）。
     *
     * @param toolId 本工具的唯一 id，不可为空
     * @param extraContent 展开时渲染的内容，可为 {@code null}
     */
    protected void renderVariantToggles(String toolId, Runnable extraContent) {
        VariantSelector.renderWithPalette(toolId, variants, palette, extraContent);
    }

    // ---- 统一撤销支持 ----
    //
    // 此前每个工具各写一套：判断依据有的是 undo() 返回值、有的是 !isEmpty()、
    // 还有的是"前后 size 比较"；清空有的是 clear()、有的是 while(undo)；
    // 世界撤销回滚（AdditionalUndoOperation）只有 4 个工具实现过。
    // 结果就是同一类 bug 反复出现（Ctrl+Z 被吞、一次撤销撤两件事、撤销后控制点不还原）。
    // 现在统一到这里：各工具只声明"我有哪几组控制点"和自己的额外状态。

    /**
     * 本工具参与撤销的控制点列表。默认只有基类的 {@link #gizmoList}；
     * 有多组控制点的工具（AetherFlow / Magnet）覆写它返回全部列表。
     *
     * <p><b>顺序必须稳定</b>：{@link GizmoSnapshotUndoOp} 构造时按此顺序拍快照、
     * 撤销时按同一顺序恢复，顺序漂移会让状态错位（恢复处另有长度校验兜底）。
     */
    protected List<GizmoList> undoableGizmoLists() {
        return List.of(gizmoList);
    }

    /**
     * 撤销一步控制点历史。
     *
     * <p>返回 {@code true} 表示<b>真的回退了一步</b>，调用方应返回
     * {@code UserAction.ActionResult.USED_STOP} 消费这次按键；返回 {@code false} 时
     * 调用方<b>必须放行</b>（{@code NOT_HANDLED}），交给 Axiom 撤销世界修改。
     * 这是 Axiom 官方 {@code ModellingTool} 的既定契约 —— 也是"线条撤不掉"的根因。
     */
    protected boolean undoGizmos() {
        for (GizmoList list : undoableGizmoLists()) {
            if (list.undo()) { onGizmosChanged(); return true; }
        }
        return false;
    }

    /** 重做一步控制点历史；语义与 {@link #undoGizmos()} 对称。 */
    protected boolean redoGizmos() {
        for (GizmoList list : undoableGizmoLists()) {
            if (list.redo()) { onGizmosChanged(); return true; }
        }
        return false;
    }

    /** 删除当前选中的控制点；真的删掉了一个才算消费事件。 */
    protected boolean deleteGizmo() {
        for (GizmoList list : undoableGizmoLists()) {
            if (!list.getGizmos().isEmpty()) { list.delete(); onGizmosChanged(); return true; }
        }
        return false;
    }

    /**
     * 清空控制点并丢弃其历史（等价 Axiom {@code ModellingTool.reset()} 换一个新 GizmoList）。
     *
     * <p>用于"执行完一次工具动作"之后：那些「添加控制点」的历史条目已经消费完毕，
     * 若继续留在栈里，Ctrl+Z 会先去回退控制点，而不是撤销刚放下的方块。
     */
    protected void clearGizmosAndHistory() {
        for (GizmoList list : undoableGizmoLists()) {
            new GizmoList.ClearGizmos().apply(list);
            list.getHistoryBuffer().clear();
        }
        onGizmosChanged();
    }

    /** 只丢弃控制点历史、保留控制点本身（执行成功后配合 keepOnExecute 使用）。 */
    protected void dropGizmoHistory() {
        for (GizmoList list : undoableGizmoLists()) list.getHistoryBuffer().clear();
        onGizmosChanged();
    }

    /**
     * 清空控制点但保留一条可撤销历史（Axiom 原生 {@code GizmoList.clear()}），
     * 用于 UI 上的「清空控制点」按钮：Ctrl+Z 能整体恢复。
     *
     * <p>列表本来就空时 Axiom 的 clear() 不 push 历史，重复调用是安全的。
     */
    protected void clearGizmosUndoably() {
        for (GizmoList list : undoableGizmoLists()) list.clear();
        onGizmosChanged();
    }

    /**
     * 控制点被改动后的统一收尾：作废网格/线框缓存，并通知子类清理自己的缓存。
     *
     * <p>子类覆写时<b>必须</b>先调 {@code super.onGizmosChanged()}，再处理自己的字段。
     */
    protected void onGizmosChanged() {
        cachedFaces = null;
        cachedVertices = null;
        cachedEdges = null;
        lastEdgesHash = 0;
        lastGizmoHash = 0;
    }

    /**
     * 世界撤销（Ctrl+Z 撤销方块改动）时把控制点恢复成快照的样子。
     *
     * <p>Axiom 的 {@code AdditionalUndoOperation} 只在撤销时回调、重做没有对称回调
     * （与官方 {@code ModellingAdditionalUndoOperation} 一致），所以这里只处理撤销。
     *
     * <p>恢复方式对齐 Axiom 官方 {@code ModellingTool.restore()}：重建控制点后把
     * gizmo 历史整体清干净，避免"撤销一次世界修改却在控制点历史里留下 N 条记录"，
     * 把后续 Ctrl+Z 的语义搞乱 —— 撤销后控制点历史是空的，再按 Ctrl+Z 会继续
     * 撤销上一条世界修改。
     *
     * <p>子类继承它来追加自己的状态回滚：构造里拍快照，覆写
     * {@link #restoreToolState()} 恢复。{@link #perform()} 是 final 的，子类不要覆写。
     */
    protected class GizmoSnapshotUndoOp implements AdditionalUndoOperation {
        private final List<List<Vec3>> snapshots;

        protected GizmoSnapshotUndoOp() {
            List<GizmoList> lists = undoableGizmoLists();
            this.snapshots = new ArrayList<>(lists.size());
            for (GizmoList list : lists) {
                List<Vec3> pts = new ArrayList<>();
                for (var g : list.getGizmos()) pts.add(g.getInterpPosition());
                snapshots.add(pts);
            }
        }

        /**
         * 子类覆写：恢复控制点以外的工具状态（模式、参数、与列表平行的数据）。
         * 需要的快照请在自己的构造里拍。
         */
        protected void restoreToolState() {}

        /**
         * 子类覆写：在写入控制点之前把容器调整到与快照一致。
         *
         * <p>典型场景是「控制点容器会被整体重建」的工具（ModellingTool 的网格模式：
         * 它的每一列就是一个 {@code GizmoList}，撤销时旧列整个丢弃再按快照重建）。
         * 默认什么都不做，直接复用现有列表。
         *
         * <p>覆写时若要按模式分支，请<b>先</b>在这里把模式字段恢复回去 ——
         * {@link #undoableGizmoLists()} 正是依赖它决定返回哪一组容器。
         */
        protected void prepareGizmoLists(List<List<Vec3>> snapshots) {}

        @Override
        public final void perform() {
            prepareGizmoLists(snapshots);
            List<GizmoList> lists = undoableGizmoLists();
            // 列表数量若与拍快照时不一致（工具被重新配置过），只恢复能对上的部分，
            // 绝不让下标越界把整条撤销链弄崩。
            int n = Math.min(lists.size(), snapshots.size());
            for (int i = 0; i < n; i++) {
                GizmoList list = lists.get(i);
                new GizmoList.ClearGizmos().apply(list);
                try {
                    for (Vec3 p : snapshots.get(i)) list.addGizmo(p);
                } finally {
                    // 重建过程中即便出问题也要把历史清掉，不能留半截脏记录
                    list.getHistoryBuffer().clear();
                }
            }
            restoreToolState();
            onGizmosChanged();
        }
    }

    /**
     * 从 cachedFaces 提取全部顶点对边集（含对角线），惰性缓存。
     * 网格（lastGizmoHash）未变化时复用，避免每帧重建。
     */
    protected Set<Long> allPairsEdges() {
        if (cachedFaces == null) return null;
        if (cachedEdges == null || lastEdgesHash != lastGizmoHash) {
            Set<Long> edges = new HashSet<>();
            for (int[] face : cachedFaces) {
                for (int vi : face) {
                    for (int vj : face) {
                        if (vi == vj) continue;
                        long key = vi < vj ? ((long) vi << 32) | (vj & 0xFFFFFFFFL) : ((long) vj << 32) | (vi & 0xFFFFFFFFL);
                        edges.add(key);
                    }
                }
            }
            cachedEdges = edges;
            lastEdgesHash = lastGizmoHash;
        }
        return cachedEdges;
    }

    /**
     * 工具状态摘要（调试面板/导出报告用）。子类按需覆写。
     */
    protected String debugContextLine() {
        return "";
    }

    /**
     * 调试统计面板。full 模式额外显示总耗时/并行度/单边匹配耗时，
     * 以及调试采集（区域/类型分布/裁剪/网格/系统信息）与 Markdown 导出。
     */
    protected void renderDebugSection(boolean full) {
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
        if (full) {
            ImGui.separator();
        }
        ImGuiSafe.text(I18n.get("tool.common.classify_ms", debug.debugPreclassMs));
        ImGuiSafe.text(I18n.get("tool.common.match_ms", debug.debugMatchMs));
        if (full) {
            ImGuiSafe.text(I18n.get("tool.common.total_ms", debug.debugPreclassMs + debug.debugMatchMs, debug.debugJavaMs));
            ImGuiSafe.text(I18n.get("tool.common.parallel", debug.debugThreadCount, debug.debugCoreCount));
            if (debug.debugEdge > 0) {
                float perEdge = (float) debug.debugMatchMs / debug.debugEdge;
                ImGuiSafe.textDisabled(String.format(I18n.get("tool.common.per_edge_ms"), perEdge));
            }

            // ---- 调试采集扩展（仅 uiShowDebug 开启时采集，渲染仅读值） ----
            if (debug.debugCollected) {
                ImGui.separator();
                ImGuiSafe.text(I18n.get("tool.common.region", debug.debugBoundsX, debug.debugBoundsY, debug.debugBoundsZ));
                long javaOther = debug.debugJavaMs - debug.debugPreclassMs - debug.debugMatchMs;
                if (javaOther < 0) javaOther = 0;
                ImGuiSafe.text(I18n.get("tool.common.java_other_ms", javaOther) + "  " + I18n.get("tool.common.build_region_ms", debug.debugBuildRegionMs));
                if (debug.debugTypeCounts != null) {
                    ImGuiSafe.text(I18n.get("tool.common.type_dist") + "  " + formatTypeDistribution(debug.debugTypeCounts));
                }
                ImGuiSafe.text(I18n.get("tool.common.fill_interior", debug.debugFillInterior) + "  " + I18n.get("tool.common.fill_near_edge", debug.debugFillNearEdge));
                if (debug.debugEdge > 0) {
                    ImGuiSafe.text(I18n.get("tool.common.cand_mean",
                        debug.debugCand16 / (double) debug.debugEdge,
                        debug.debugCand32 / (double) debug.debugEdge,
                        debug.debugCand64 / (double) debug.debugEdge));
                }
            }

            // 网格信息（直接读缓存）
            if (cachedVertices != null && cachedFaces != null) {
                ImGuiSafe.text(I18n.get("tool.common.mesh_debug", cachedVertices.length, cachedFaces.length));
            }
            // 工具状态
            String ctx = debugContextLine();
            if (!ctx.isEmpty()) {
                ImGuiSafe.text(ctx);
            }
            // 系统信息（一次性缓存）
            ImGuiSafe.textDisabled(systemInfo());

            ImGui.separator();
            if (ImGui.button(I18n.get("tool.common.export_md"))) {
                DebugReport.export(debug, name(), debugContextLine(),
                    cachedVertices == null ? 0 : cachedVertices.length,
                    cachedFaces == null ? 0 : cachedFaces.length);
            }
        }
    }

    private static String formatTypeDistribution(int[] counts) {
        StringBuilder sb = new StringBuilder();
        for (VoxelBlockStates.CategoryRange c : VoxelBlockStates.CATEGORIES) {
            appendType(sb, counts, c.from(), c.to(), c.i18nKey());
        }
        return sb.toString();
    }

    private static void appendType(StringBuilder sb, int[] counts, int from, int to, String i18nKey) {
        int sum = 0;
        for (int i = from; i < to && i < counts.length; i++) sum += counts[i];
        if (sb.length() > 0) sb.append(" | ");
        sb.append(I18n.get(i18nKey)).append(' ').append(String.format("%,d", sum));
    }

    private static String cachedSystemInfo;

    private static String systemInfo() {
        if (cachedSystemInfo == null) {
            try {
                long max = Runtime.getRuntime().maxMemory() / (1024 * 1024);
                long used = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024);
                String javaVer = System.getProperty("java.version");
                String mcVer = FabricLoader.getInstance().getModContainer("minecraft")
                    .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?");
                String axiomVer = FabricLoader.getInstance().getModContainer("axiom")
                    .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?");
                String msVer = FabricLoader.getInstance().getModContainer("morescript")
                    .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?");
                String gl = GL11.glGetString(GL11.GL_RENDERER);
                cachedSystemInfo = String.format("Java %s | MC %s | Axiom %s | MoreScript %s | %d/%dMB | %s",
                    javaVer, mcVer, axiomVer, msVer, used, max, gl);
            } catch (Throwable t) {
                cachedSystemInfo = "System info unavailable";
            }
        }
        return cachedSystemInfo;
    }
}
