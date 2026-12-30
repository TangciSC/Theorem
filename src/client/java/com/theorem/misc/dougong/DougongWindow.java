package com.theorem.misc.dougong;

import com.theorem.i18n.I18n;
import com.theorem.ui.ImGuiSafe;
import com.theorem.ui.TheoremWindowScope;
import com.theorem.ui.TheoremWindowState;

import com.moulberry.axiom.clipboard.Selection;
import com.moulberry.axiom.clipboard.SelectionBuffer;

import imgui.moulberry92.ImGui;
import imgui.moulberry92.type.ImBoolean;
import imgui.moulberry92.type.ImInt;

import net.fabricmc.loader.api.FabricLoader;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 「快速铺斗拱」的识别窗口（P1：<b>只读</b>，不写任何方块）。
 *
 * <h2>用法</h2>
 * <ol>
 *   <li>用 Axiom 选区框住整栋建筑（含地面也行，工具会自己找地面层）；</li>
 *   <li>菜单 → 杂项操作 → 快速铺斗拱；</li>
 *   <li>点「扫描当前选区」，下面列出柱头、类型、梁方向、样板位置。</li>
 * </ol>
 *
 * <h2>为什么先做只读</h2>
 * <p>识别判据（柱高、截面、梁长、地面占比）需要拿真实建筑校准。
 * 先只读跑通，判据不对就调参数重扫，不会在世界里留下一堆要撤的方块。
 */
public final class DougongWindow {

    /** 窗口开合状态（动画 key 全局唯一）。 */
    private static final TheoremWindowState STATE = new TheoremWindowState("misc_dougong");

    // ---- 参数（静态保存，关窗重开不丢） ----
    private static final ImInt P_MIN_RUN = new ImInt(ScanParams.defaults().minColumnRun());
    private static final ImInt P_MAX_WIDTH = new ImInt(ScanParams.defaults().maxColumnWidth());
    private static final ImInt P_BEAM_MIN = new ImInt(ScanParams.defaults().beamMinRun());
    private static final ImInt P_GROUND = new ImInt(ScanParams.defaults().groundPercent());
    private static final ImInt P_SAMPLE = new ImInt(ScanParams.defaults().sampleHeight());
    private static final ImBoolean P_SYMMETRY = new ImBoolean(true);
    /** 铺设时的整体额外旋转（90° 的倍数，0~3）：自动方向不对时手动补。 */
    private static final ImInt P_ROT = new ImInt(0);

    private static ScanResult result;
    /** 上一次扫描的错误（i18n 键）；{@code null} 表示没有错误。 */
    private static String errorKey;
    /** 导出/采集成功后的提示（i18n 键 + 参数）。 */
    private static String statusKey;
    private static Object[] statusArgs = new Object[0];
    /** 显式样板：按柱头类型保存，优先于自动识别。 */
    private static final Map<ScanResult.ColumnType, DougongPlacer.Proto> CAPTURES =
            new EnumMap<>(ScanResult.ColumnType.class);

    private DougongWindow() {}

    public static void open() {
        STATE.open();
    }

    public static boolean isOpen() {
        return STATE.isOpen();
    }

    /** 由 {@code EditorUIRenderMixin} 每帧调用（位于 Theorem 主题作用域内）。 */
    public static void render() {
        TheoremWindowScope.frame(STATE, I18n.get("misc.dougong.title"), 680f, 580f, DougongWindow::body);
    }

    // ==================================================================
    // 内容
    // ==================================================================

    private static void body() {
        ImGuiSafe.textWrapped(I18n.get("misc.dougong.hint"));
        ImGui.separator();

        ImGui.inputInt(I18n.get("misc.dougong.param.min_run") + "##msMinRun", P_MIN_RUN, 1, 2);
        ImGui.sameLine();
        ImGui.inputInt(I18n.get("misc.dougong.param.max_width") + "##msMaxW", P_MAX_WIDTH, 1, 2);
        ImGui.inputInt(I18n.get("misc.dougong.param.beam_min") + "##msBeamMin", P_BEAM_MIN, 1, 2);
        ImGui.sameLine();
        ImGui.inputInt(I18n.get("misc.dougong.param.ground") + "##msGround", P_GROUND, 5, 10);
        ImGui.inputInt(I18n.get("misc.dougong.param.sample") + "##msSample", P_SAMPLE, 1, 2);
        ImGui.sameLine();
        ImGui.checkbox(I18n.get("misc.dougong.param.symmetry") + "##msSym", P_SYMMETRY);
        ImGui.inputInt(I18n.get("misc.dougong.param.rotate") + "##msRot", P_ROT, 1, 1);

        if (ImGui.button(I18n.get("misc.dougong.scan") + "##msScan")) {
            doScan();
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("misc.dougong.clear") + "##msClear")) {
            result = null;
            errorKey = null;
            statusKey = null;
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("misc.dougong.export") + "##msExport")) {
            doExport();
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("misc.dougong.capture") + "##msCapture")) {
            doCapture();
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("misc.dougong.place") + "##msPlace")) {
            doPlace();
        }
        if (statusKey != null) {
            ImGuiSafe.text(I18n.get(statusKey, statusArgs));
        }
        if (!CAPTURES.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (var e : CAPTURES.entrySet()) {
                if (sb.length() > 0) {
                    sb.append("  ");
                }
                sb.append(I18n.get(e.getKey().i18nKey()))
                        .append(" @ ")
                        .append(e.getValue().anchorX())
                        .append(',')
                        .append(e.getValue().anchorZ());
            }
            ImGuiSafe.text(I18n.get("misc.dougong.capture.list", sb.toString()));
        }
        ImGui.separator();

        if (errorKey != null) {
            ImGuiSafe.text(I18n.get(errorKey));
        }
        if (result == null) {
            ImGuiSafe.textDisabled(I18n.get("misc.dougong.none"));
            return;
        }
        renderResult(result);
    }

    private static void renderResult(ScanResult r) {
        ImGuiSafe.text(I18n.get("misc.dougong.summary.range",
                r.bounds().width(), r.bounds().height(), r.bounds().depth()));
        ImGuiSafe.text(I18n.get("misc.dougong.summary.ground", groundText(r)));
        ImGuiSafe.text(I18n.get("misc.dougong.summary.beam", beamText(r)));
        ImGuiSafe.text(I18n.get("misc.dougong.summary.symmetry", symmetryText(r)));
        ImGuiSafe.text(I18n.get("misc.dougong.summary.counts",
                r.columns().size(), r.samples().size(), typeCounts(r.columns())));
        ImGuiSafe.text(I18n.get("misc.dougong.summary.elapsed", r.elapsedNanos() / 1_000_000.0));

        for (String w : r.warnings()) {
            ImGuiSafe.textDisabled(I18n.get(w));
        }

        ImGui.separator();
        ImGuiSafe.text(I18n.get("misc.dougong.columns.header"));
        if (ImGui.beginChild("##msColumns", 0f, 190f, true)) {
            if (r.columns().isEmpty()) {
                ImGuiSafe.textDisabled(I18n.get("misc.dougong.columns.empty"));
            } else {
                int i = 1;
                for (ScanResult.Column c : r.columns()) {
                    ImGuiSafe.text(I18n.get("misc.dougong.col.row",
                            i++, c.x(), c.z(), c.topY(), typeText(c), flagsText(c)));
                }
            }
        }
        ImGui.endChild();

        ImGuiSafe.text(I18n.get("misc.dougong.samples.header"));
        if (ImGui.beginChild("##msSamples", 0f, 120f, true)) {
            if (r.samples().isEmpty()) {
                ImGuiSafe.textDisabled(I18n.get("misc.dougong.samples.empty"));
            } else {
                int i = 1;
                for (ScanResult.Sample s : r.samples()) {
                    ImGuiSafe.text(I18n.get("misc.dougong.sample.row",
                            i++, s.x(), s.z(), s.baseY(),
                            s.width(), s.depth(), s.height(), s.blocks(),
                            I18n.get(s.sourceType().i18nKey())));
                }
            }
        }
        ImGui.endChild();
    }

    // ==================================================================
    // 文本拼装
    // ==================================================================

    private static String groundText(ScanResult r) {
        return r.groundY() == r.bounds().minY() - 1
                ? I18n.get("misc.dougong.none_short")
                : Integer.toString(r.groundY());
    }

    private static String beamText(ScanResult r) {
        return r.beamLayerY() == Integer.MIN_VALUE
                ? I18n.get("misc.dougong.none_short")
                : Integer.toString(r.beamLayerY());
    }

    private static String symmetryText(ScanResult r) {
        ScanResult.Symmetry s = r.symmetry();
        if (s == null) {
            return I18n.get("misc.dougong.symmetry.none");
        }
        String axis = I18n.get(s.alongX() ? "misc.dougong.symmetry.x" : "misc.dougong.symmetry.z");
        return I18n.get("misc.dougong.symmetry.value", axis,
                String.format(java.util.Locale.ROOT, "%.1f", s.plane()),
                s.paired(), s.total());
    }

    private static String typeText(ScanResult.Column c) {
        String base = I18n.get(c.type().i18nKey());
        if (c.type() == ScanResult.ColumnType.CORNER) {
            return base + " / " + I18n.get(c.cornerKind().i18nKey());
        }
        return base;
    }

    private static String flagsText(ScanResult.Column c) {
        StringBuilder sb = new StringBuilder();
        sb.append(beamsText(c.beamMask()));
        for (String f : c.flags()) {
            sb.append("  ").append(I18n.get(f));
        }
        return sb.toString();
    }

    private static String beamsText(int mask) {
        if (mask == 0) return "-";
        StringBuilder sb = new StringBuilder();
        if ((mask & ScanResult.DIR_X_NEG) != 0) sb.append("X-");
        if ((mask & ScanResult.DIR_X_POS) != 0) sb.append(sb.length() > 0 ? " X+" : "X+");
        if ((mask & ScanResult.DIR_Z_NEG) != 0) sb.append(sb.length() > 0 ? " Z-" : "Z-");
        if ((mask & ScanResult.DIR_Z_POS) != 0) sb.append(sb.length() > 0 ? " Z+" : "Z+");
        return sb.toString();
    }

    private static String typeCounts(List<ScanResult.Column> columns) {
        if (columns.isEmpty()) return "-";
        StringBuilder sb = new StringBuilder();
        for (ScanResult.ColumnType t : ScanResult.ColumnType.values()) {
            int n = 0;
            for (ScanResult.Column c : columns) {
                if (c.type() == t) n++;
            }
            if (n == 0) continue;
            if (sb.length() > 0) sb.append("  ");
            sb.append(I18n.get(t.i18nKey())).append(" x").append(n);
        }
        return sb.toString();
    }

    // ==================================================================
    // 扫描
    // ==================================================================

    /**
     * 把扫描范围（没扫描过就用当前选区）的方块导出成文本，供离线核对。
     *
     * <p>格式：{@code x y z minecraft:block_id}，只写非空气方块。
     * 文件落在游戏目录下的 {@code theorem-dougong-dump.txt}。
     */
    private static void doExport() {
        statusKey = null;
        errorKey = null;
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        if (level == null) {
            errorKey = "misc.dougong.err.no_level";
            return;
        }
        Bounds bounds = result != null ? result.bounds() : currentSelection();
        if (bounds == null) {
            errorKey = "misc.dougong.err.no_selection";
            return;
        }
        try {
            Path path = FabricLoader.getInstance().getGameDir().resolve("theorem-dougong-dump.txt");
            StringBuilder sb = new StringBuilder(1 << 20);
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            for (int y = bounds.minY(); y <= bounds.maxY(); y++) {
                for (int z = bounds.minZ(); z <= bounds.maxZ(); z++) {
                    for (int x = bounds.minX(); x <= bounds.maxX(); x++) {
                        var state = level.getBlockState(pos.set(x, y, z));
                        if (state.isAir()) continue;
                        sb.append(x).append(' ').append(y).append(' ').append(z).append(' ')
                                .append(BuiltInRegistries.BLOCK.getKey(state.getBlock())).append('\n');
                    }
                }
            }
            Files.writeString(path, sb.toString());
            statusKey = "misc.dougong.export.done";
            statusArgs = new Object[]{path.toString()};
        } catch (RuntimeException | java.io.IOException e) {
            errorKey = "misc.dougong.err.export_failed";
        }
    }

    /**
     * 把当前选区采集为该类型柱头的显式样板。
     *
     * <p>锚点取"离选区中心最近的已识别柱头"，偏移都相对它计算；
     * 之后铺设时按目标柱头的朝外方向做旋转/镜像。
     */
    private static void doCapture() {
        statusKey = null;
        errorKey = null;
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        if (level == null) {
            errorKey = "misc.dougong.err.no_level";
            return;
        }
        Bounds box = currentSelection();
        if (box == null) {
            errorKey = "misc.dougong.err.no_selection";
            return;
        }
        if (result == null || result.columns().isEmpty()) {
            errorKey = "misc.dougong.capture.none";
            return;
        }
        int cx = Math.floorDiv(box.minX() + box.maxX(), 2);
        int cz = Math.floorDiv(box.minZ() + box.maxZ(), 2);
        ScanResult.Column best = null;
        int bestD = Integer.MAX_VALUE;
        for (ScanResult.Column c : result.columns()) {
            int d = (c.x() - cx) * (c.x() - cx) + (c.z() - cz) * (c.z() - cz);
            if (d < bestD) {
                bestD = d;
                best = c;
            }
        }
        if (best == null) {
            errorKey = "misc.dougong.capture.none";
            return;
        }
        int baseY = result.beamTopY() != Integer.MIN_VALUE ? result.beamTopY() + 1 : best.topY() + 1;
        DougongPlacer.Proto proto = DougongPlacer.capture(level, box, best, baseY, best.type());
        CAPTURES.put(best.type(), proto);
        statusKey = "misc.dougong.capture.done";
        statusArgs = new Object[]{I18n.get(best.type().i18nKey()),
                box.width(), box.height(), box.depth(), best.x(), best.z()};
    }

    /**
     * 按识别结果把样板铺到同类柱头上。
     *
     * <p>写方块走 Axiom 的 {@code RegionHelper}，整批一次提交，Ctrl+Z 一步撤销。
     * 只写空气格，已有方块一律不动；没有样板的类型整根跳过。
     */
    private static void doPlace() {
        statusKey = null;
        errorKey = null;
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        if (level == null) {
            errorKey = "misc.dougong.err.no_level";
            return;
        }
        if (result == null) {
            errorKey = "misc.dougong.err.no_selection";
            return;
        }
        int extra = ((P_ROT.get() % 4) + 4) % 4;
        DougongPlacer.Plan plan = DougongPlacer.plan(level, result, extra, CAPTURES);
        if (plan.isEmpty()) {
            errorKey = "misc.dougong.place.none";
            return;
        }
        int placed = DougongPlacer.apply(level, plan, I18n.get("misc.dougong.place.title"));
        statusKey = "misc.dougong.place.done";
        statusArgs = new Object[]{plan.stamps().size(), placed, plan.skippedNoSample(), plan.skippedOccupied()};
    }

    /** 当前 Axiom 选区；空选区返回 {@code null}。 */
    private static Bounds currentSelection() {
        SelectionBuffer buf = Selection.getSelectionBuffer();
        if (buf == null || buf.isEmpty()) return null;
        BlockPos mn = buf.min();
        BlockPos mx = buf.max();
        if (mn == null || mx == null) return null;
        return new Bounds(mn.getX(), mn.getY(), mn.getZ(), mx.getX(), mx.getY(), mx.getZ());
    }

    private static void doScan() {
        errorKey = null;
        result = null;
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        if (level == null) {
            errorKey = "misc.dougong.err.no_level";
            return;
        }
        SelectionBuffer buf = Selection.getSelectionBuffer();
        if (buf == null || buf.isEmpty()) {
            errorKey = "misc.dougong.err.no_selection";
            return;
        }
        BlockPos mn = buf.min();
        BlockPos mx = buf.max();
        if (mn == null || mx == null) {
            errorKey = "misc.dougong.err.no_selection";
            return;
        }
        Bounds bounds = new Bounds(mn.getX(), mn.getY(), mn.getZ(), mx.getX(), mx.getY(), mx.getZ());
        ScanParams params = new ScanParams(
                P_MIN_RUN.get(), P_MAX_WIDTH.get(), P_BEAM_MIN.get(),
                P_GROUND.get(), P_SAMPLE.get(), P_SYMMETRY.get());
        try {
            result = DougongScanner.scan(new WorldBlockSource(level), bounds, params);
        } catch (IllegalArgumentException e) {
            errorKey = e.getMessage();
        } catch (RuntimeException e) {
            errorKey = "misc.dougong.err.failed";
        }
    }
}
