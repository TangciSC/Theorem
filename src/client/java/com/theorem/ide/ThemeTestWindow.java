package com.theorem.ide;

import com.theorem.i18n.I18n;
import com.theorem.ui.ImGuiSafe;
import com.theorem.ui.TheoremAnim;
import com.theorem.ui.TheoremTheme;

import imgui.moulberry92.ImGui;
import imgui.moulberry92.ImVec4;
import imgui.moulberry92.flag.ImGuiCol;
import imgui.moulberry92.flag.ImGuiColorEditFlags;
import imgui.moulberry92.flag.ImGuiCond;
import imgui.moulberry92.flag.ImGuiTableFlags;
import imgui.moulberry92.type.ImBoolean;
import imgui.moulberry92.type.ImInt;
import imgui.moulberry92.type.ImString;

/**
 * 主题测试页：把 DCC 主题的每一项色位与每种控件状态摊开，供肉眼验收，
 * 并用"读回对比"把"主题到底有没有落地"变成可判定的结论。
 *
 * <h2>为什么需要它</h2>
 * 主题这种东西"编译通过"毫无意义。本页解决两个只有运行时才能回答的问题：
 * <ol>
 *   <li><b>颜色有没有真的进样式</b>：{@link #renderValidation()} 把
 *       {@code TheoremTheme} 打算写入的值与 {@code getStyle()} 里**实际读回**的值逐槽对比。
 *       注意 {@code getColor(int)} 返回的是拷贝（见 {@link TheoremTheme} 类文档），
 *       所以这里是可信的快照，读回来是什么就是 ImGui 真正会用的颜色。</li>
 *   <li><b>作用域有没有生效</b>：{@link #renderDiagnostics()} 显示
 *       {@link TheoremTheme#isScoped()}。若某天有人把 push/pop 挪错位置，
 *       这一页会直接变红字报警，而不是安静地显示宿主配色、让人误判"主题没问题"。</li>
 * </ol>
 * <p>本页刻意**不做**自己的 pushScoped()：它只显示"我继承到的那一层样式"，
 * 这样它才能如实反映其它窗口看到的东西。自己做一层作用域会让它永远显示正确值，
 * 反而失去诊断意义。
 *
 * <h2>文本对比度约定</h2>
 * <p>本页是**给人读的验收工具**，所以正文一律用 {@code TheoremTheme.TEXT_DIM}（#9A9A9A），
 * **不用** {@code textDisabled()} —— 那走的是 {@code ImGuiCol.TextDisabled}
 * （本主题为 #6E6E6E），在 #1D1D1D 底上几乎读不清（第一版就是这么翻车的）。
 * {@code TextDisabled} 本身仍然需要被看到，所以它出现在色位表里。
 *
 * <h2>硬性约束（与其它顶层窗口相同）</h2>
 * <p>顶层窗口不得嵌套在别的窗口 begin/end 之内，否则层级翻转、界面闪烁且控件点不动。
 * 本类的 {@link #render()} 由 {@code EditorUIRenderMixin} 在 Axiom 第 2 个 ImGui 帧内调用。
 */
public final class ThemeTestWindow {

    private ThemeTestWindow() {}

    private static final ImBoolean open = new ImBoolean(false);

    /** 当前选中的色块（{@code ImGuiCol.*} 索引），-1 表示未选。 */
    private static int pickedCol = -1;
    private static boolean showAll = true;

    // 控件状态：用字段而非局部变量，这样勾选/输入的内容在重开窗口后还在，便于反复对照。
    private static final ImBoolean demoCheck = new ImBoolean(true);
    private static final ImString  demoText  = new ImString(64);
    /** 滑块值必须是数组（绑定按指针回写），用长度 1 的数组当可变标量。 */
    private static final float[]   demoScalar = { 0.5f };
    private static final float[]   demoColor = { 0.929f, 0.365f, 0.0f, 1.0f };
    private static final ImInt     demoCombo = new ImInt(0);

    private static final String[] COMBO_ITEMS = { "Option A", "Option B", "Option C" };

    /**
     * 全部 62 个色位的枚举名，索引即 {@code ImGuiCol} 的值。
     *
     * <p>刻意**手写**而不是靠 {@code getStyleColorName()}：后者返回 ImGui 内部名，
     * 与本页要教的"Java 侧该引用哪个常量"不是一回事。
     * 长度与 {@code ImGuiCol.COUNT} 对齐，改绑定版本时编译期即可发现。
     */
    private static final String[] COL_NAMES = {
        "Text", "TextDisabled", "WindowBg", "ChildBg", "PopupBg", "Border", "BorderShadow",
        "FrameBg", "FrameBgHovered", "FrameBgActive", "TitleBg", "TitleBgActive", "TitleBgCollapsed",
        "MenuBarBg", "ScrollbarBg", "ScrollbarGrab", "ScrollbarGrabHovered", "ScrollbarGrabActive",
        "CheckMark", "SliderGrab", "SliderGrabActive", "Button", "ButtonHovered", "ButtonActive",
        "Header", "HeaderHovered", "HeaderActive", "Separator", "SeparatorHovered", "SeparatorActive",
        "ResizeGrip", "ResizeGripHovered", "ResizeGripActive", "InputTextCursor", "TabHovered",
        "Tab", "TabSelected", "TabSelectedOverline", "TabDimmed", "TabDimmedSelected",
        "TabDimmedSelectedOverline", "DockingPreview", "DockingEmptyBg", "PlotLines",
        "PlotLinesHovered", "PlotHistogram", "PlotHistogramHovered", "TableHeaderBg",
        "TableBorderStrong", "TableBorderLight", "TableRowBg", "TableRowBgAlt", "TextLink",
        "TextSelectedBg", "TreeLines", "DragDropTarget", "DragDropTargetBg", "UnsavedMarker",
        "NavCursor", "NavWindowingHighlight", "NavWindowingDimBg", "ModalWindowDimBg"
    };

    /**
     * 用橙色的那 14 个色位（对应 {@code TheoremTheme} 的用色纪律）。
     * <p>列出来是为了能一键只看这些：如果截图里别处也发橙，就是纪律被破坏了。
     */
    private static final int[] ACCENT_SLOTS = {
        ImGuiCol.CheckMark, ImGuiCol.SliderGrabActive,
        ImGuiCol.SeparatorHovered, ImGuiCol.SeparatorActive,
        ImGuiCol.ResizeGripHovered, ImGuiCol.ResizeGripActive,
        ImGuiCol.TabSelectedOverline, ImGuiCol.TabDimmedSelectedOverline,
        ImGuiCol.DockingPreview, ImGuiCol.DragDropTarget, ImGuiCol.DragDropTargetBg,
        ImGuiCol.UnsavedMarker, ImGuiCol.NavCursor, ImGuiCol.NavWindowingHighlight
    };

    /**
     * 逐槽校验用的"期望值"表，格式 {色位, 期望的 0xRRGGBB}。
     *
     * <p>必须与 {@code TheoremTheme.pushScoped()} 里压入的 16 项**逐条对应**。
     * 这是一份刻意冗余的清单：它的价值就在于"两处独立书写、运行时对比"——
     * 如果哪天 {@code pushScoped()} 写错了索引或漏了一项，这里会立刻报不符，
     * 而不是等到有人肉眼发现"某个面板颜色不对"。
     * 新增/修改 pushScoped 的颜色时，这张表要一起改。
     */
    private static final int[][] EXPECTED_SCOPED_COLORS = {
        { ImGuiCol.WindowBg,      TheoremTheme.BG_PANEL },
        { ImGuiCol.ChildBg,       TheoremTheme.BG_DEEP },
        { ImGuiCol.PopupBg,       TheoremTheme.BG_POPUP },
        { ImGuiCol.MenuBarBg,     TheoremTheme.BG_PANEL },
        { ImGuiCol.Border,        TheoremTheme.LINE },
        { ImGuiCol.BorderShadow,  0x000000 },
        { ImGuiCol.Text,          TheoremTheme.TEXT },
        { ImGuiCol.TextDisabled,  TheoremTheme.TEXT_FAINT },
        { ImGuiCol.Separator,     TheoremTheme.LINE_SOFT },
        { ImGuiCol.FrameBg,       TheoremTheme.FRAME },
        { ImGuiCol.FrameBgHovered, TheoremTheme.FRAME_HOVER },
        { ImGuiCol.FrameBgActive, TheoremTheme.FRAME_ACTIVE },
        { ImGuiCol.TitleBg,       TheoremTheme.BG_PANEL },
        { ImGuiCol.TitleBgActive, TheoremTheme.BG_DEEP },
        { ImGuiCol.TitleBgCollapsed, TheoremTheme.BG_PANEL },
        { ImGuiCol.ScrollbarBg,   TheoremTheme.SCROLL_BG }
    };

    /**
     * 样式变量的校验表：{显示名, 期望值, 实际值读取器}。
     *
     * <p>用读取器（{@code Getter}）而不是枚举映射，是为了能一行加一项 ——
     * 圆角、边距这类值以后还会继续加，写样板代码只会让人不愿意加。
     *
     * <p>圆角这一项尤其值得盯：它现在不是写死的像素，而是
     * "Blender 的归一化比例 × 当前帧高"换算出来的，所以"实际值"必须
     * 与 {@code TheoremTheme.expectedFrameRounding()} 精确一致，
     * 否则说明换算或 push 有一边出了问题。
     */
    private static final Object[][] EXPECTED_STYLE_VARS = {
        { "WindowPadding.x", TheoremTheme.expectedWindowPaddingX(), (Getter) () -> ImGui.getStyle().getWindowPaddingX() },
        { "FramePadding.x",  TheoremTheme.expectedFramePaddingX(),  (Getter) () -> ImGui.getStyle().getFramePaddingX() },
        { "FramePadding.y",  TheoremTheme.expectedFramePaddingY(),  (Getter) () -> ImGui.getStyle().getFramePaddingY() },
        { "ItemSpacing.x",   TheoremTheme.expectedItemSpacingX(),   (Getter) () -> ImGui.getStyle().getItemSpacingX() },
        { "ItemSpacing.y",   TheoremTheme.expectedItemSpacingY(),   (Getter) () -> ImGui.getStyle().getItemSpacingY() },
        { "IndentSpacing",   TheoremTheme.expectedIndentSpacing(),  (Getter) () -> ImGui.getStyle().getIndentSpacing() },
        { "FrameRounding",   TheoremTheme.expectedFrameRounding(),  (Getter) () -> ImGui.getStyle().getFrameRounding() },
        { "WindowRounding",  TheoremTheme.expectedWindowRounding(), (Getter) () -> ImGui.getStyle().getWindowRounding() }
    };

    /** 读一个样式变量的当前值。 */
    private interface Getter {
        float get();
    }

    public static void open()  { open.set(true); }
    public static void close() { open.set(false); }
    public static boolean isOpen() { return open.get(); }

    /** 每帧由 {@code EditorUIRenderMixin} 调用（渲染线程，Axiom 第 2 个 ImGui 帧内）。 */
    public static void render() {
        if (!open.get()) return;

        ImGui.setNextWindowSize(860f, 660f, ImGuiCond.FirstUseEver);
        if (ImGui.begin(I18n.get("themetest.title"), open)) {
            com.theorem.ui.TheoremWindowScope.clampWindowToViewport();
            renderDiagnostics();
            ImGui.separatorText(I18n.get("themetest.validation"));
            renderValidation();
            ImGui.separatorText(I18n.get("themetest.palette"));
            renderPalette();
            ImGui.separatorText(I18n.get("themetest.widgets"));
            renderWidgets();
            ImGui.separatorText(I18n.get("themetest.output"));
            renderOutputSamples();
            ImGui.separatorText(I18n.get("themetest.band_title"));
            renderAlphaBand();
            ImGui.separatorText(I18n.get("themetest.tokens"));
            renderTokens();
            ImGui.spacing();
            muted(I18n.get("themetest.note"));
        }
        ImGui.end();
    }

    // ==================== 诊断 ====================

    private static void renderDiagnostics() {
        ImGui.separatorText(I18n.get("themetest.diagnostics"));

        // 主题被用户显式关掉时，"未生效"是**预期状态**而不是故障。
        // 之前只判断 isScoped()，于是关掉主题后这一页会整片报红 MISMATCH，
        // 属于假告警 —— 会把人引向错误的排查方向。先问配置再判作用域。
        boolean themeEnabled = TheoremConfig.isUseTheoremTheme();
        if (!themeEnabled) {
            colored(TheoremTheme.ACCENT);
            ImGuiSafe.text(I18n.get("themetest.scope_disabled"));
            ImGui.popStyleColor();
            muted(I18n.get("themetest.scope_disabled_hint"));
            return;
        }

        boolean scoped = TheoremTheme.isScoped();
        if (scoped) {
            colored(TheoremTheme.OK);
            ImGuiSafe.text(I18n.get("themetest.scope_on"));
            ImGui.popStyleColor();
        } else {
            colored(TheoremTheme.ERROR);
            ImGuiSafe.text(I18n.get("themetest.scope_off"));
            ImGui.popStyleColor();
        }

        muted(I18n.get("themetest.stack_slots") + ": "
            + TheoremTheme.styleStackSlotsUsed() + " / 12   (ImGui limit 16)");
        // 动画诊断：activeCount 一旦持续增长就是"有动画没走清理路径"的泄漏信号。
        // 正常值应当很小（只在真正播动画的那几帧非 0）。
        muted("ANIM  " + TheoremAnim.debugSummary()
            + "   popup=" + TheoremAnim.POPUP_DURATION + "s  window=" + TheoremAnim.WINDOW_DURATION + "s");
        muted("ACCENT " + TheoremTheme.hex(TheoremTheme.ACCENT)
            + "   HOVER " + TheoremTheme.hex(TheoremTheme.ACCENT_HOVER)
            + "   ACTIVE " + TheoremTheme.hex(TheoremTheme.ACCENT_ACTIVE));

        renderPushColorProbe();
    }

    /**
     * 决定性实验：{@code pushStyleColor} 到底生效没有。
     *
     * <p><b>为什么要单独做这个</b>：曾经的实测现象是"作用域模式下图1 显示宿主的蓝、
     * 全局模式显示主题的橙"，看起来像"颜色 push 没进样式"。但
     * {@code pushStyleColor} 与 {@code pushStyleVar} 走的是两条独立的栈
     * （反汇编确认 {@code PushStyleColor}/{@code PopStyleColor} 都真实存在于原生库），
     * 靠观察界面颜色无法判定 —— 因为界面颜色还可能受宿主主题、绘制顺序、看图工具影响。
     *
     * <p>所以这里做一个**闭环**：push 一个不可能与主题撞色的哨兵色（洋红），
     * 立刻用 {@link ImGui#getColorU32(int)} 读回（那是解析当前窗口颜色栈的唯一正确途径），
     * 比较两者。一致 = 颜色栈有效；不一致 = 环境在这条路上有问题，后续一切配色都免谈。
     */
    private static void renderPushColorProbe() {
        final int sentinel = 0xFF00FF;
        final int slot = ImGuiCol.Text;
        TheoremTheme.pushColor(slot, sentinel);
        String readBack = TheoremTheme.hexOfU32(ImGui.getColorU32(slot));
        ImGui.popStyleColor();

        boolean ok = readBack.equalsIgnoreCase(TheoremTheme.hex(sentinel));
        colored(ok ? TheoremTheme.OK : TheoremTheme.ERROR);
        ImGuiSafe.text("PUSHCOLOR  sentinel " + TheoremTheme.hex(sentinel)
            + " -> getColorU32 " + readBack + "   "
            + (ok ? I18n.get("themetest.mark_ok") : I18n.get("themetest.mark_bad")));
        ImGui.popStyleColor();
    }

    // ==================== 实战校验 ====================

    /**
     * 逐槽对比"打算写入的颜色"与"ImGui 实际会用的颜色"。
     *
     * <p><b>关键：必须用 {@code getColorU32()} 读，不能用 {@code getStyle().getColor()}。</b>
     * 这两者读的**不是同一个东西**（反汇编 + Dear ImGui 源码双向确认）：
     * <ul>
     *   <li>{@code getStyle()} 返回指向 {@code GImGui->Style} 的单例（字节码：
     *       复用静态字段 {@code _GETSTYLE_1} + 原生 {@code nGetStyle()} 刷新 ptr）。
     *       它读的是**基础样式**。</li>
     *   <li>{@code pushStyleColor} **不改** {@code Style.Colors[]} —— 它把覆盖压进
     *       <b>当前窗口的颜色栈</b>，由 {@code GetColorU32()} 在提交图元时解析。</li>
     * </ul>
     * 所以"用 {@code getStyle().getColor()} 读回作用域颜色"永远读到基础样式，
     * 会得出"主题没生效"的**错误结论**（本页第一版就差点这么误判）。
     * {@code ImGui.getColorU32(ImGuiCol.X)} 走的是 {@code GetColorU32(idx, 1.0f)}，
     * 它才是"这个色位此刻真正会画成什么颜色"。
     *
     * <p>本表同时列出两种读法，让这个差异在界面上可见 —— 一旦以后有人误用
     * {@code getStyle().getColor()} 去做校验，这里会立刻暴露出来。
     */
    private static void renderValidation() {
        // 主题被关掉时不校验：此时"不匹配"是正确结果，报红会把用户引向错误方向。
        if (!TheoremConfig.isUseTheoremTheme()) {
            muted(I18n.get("themetest.validation_skipped"));
            return;
        }
        int bad = 0;
        int colCount = 0;
        for (int[] pair : EXPECTED_SCOPED_COLORS) {
            if (!colorMatches(pair[0], pair[1])) bad++;
            colCount++;
        }
        int badVars = 0;
        for (Object[] row : EXPECTED_STYLE_VARS) {
            if (!varMatches(row)) badVars++;
        }

        if (bad == 0 && badVars == 0) {
            colored(TheoremTheme.OK);
            ImGuiSafe.text(I18n.get("themetest.validation_all_ok", colCount));
            ImGui.popStyleColor();
        } else {
            colored(TheoremTheme.ERROR);
            ImGuiSafe.text(I18n.get("themetest.validation_failed", bad + badVars));
            ImGui.popStyleColor();
            muted(I18n.get("themetest.validation_hint"));
        }

        if (ImGui.beginTable("##validate", 5,
                ImGuiTableFlags.Borders | ImGuiTableFlags.RowBg | ImGuiTableFlags.SizingFixedFit)) {
            header("themetest.validation_slot", 200f);
            header("themetest.validation_expected", 90f);
            header("themetest.validation_actual", 120f);
            header("themetest.validation_base_style", 120f);
            header("themetest.validation_alpha", 60f);

            for (int[] pair : EXPECTED_SCOPED_COLORS) {
                boolean ok = colorMatches(pair[0], pair[1]);
                ImGui.tableNextRow();

                ImGui.tableNextColumn();
                ImGuiSafe.text(nameOf(pair[0]));

                ImGui.tableNextColumn();
                muted(TheoremTheme.hex(pair[1]));

                ImGui.tableNextColumn();
                if (ok) {
                    muted(TheoremTheme.hexOfU32(packedFor(pair[0])) + "  " + I18n.get("themetest.mark_ok"));
                } else {
                    colored(TheoremTheme.ERROR);
                    ImGuiSafe.text(TheoremTheme.hexOfU32(packedFor(pair[0])) + "  " + I18n.get("themetest.mark_bad"));
                    ImGui.popStyleColor();
                }

                // 基础样式（getStyle().getColor）—— 作用域生效时这里应当**与上一列不同**，
                // 因为 pushStyleColor 不动 Style.Colors[]。两列相同就说明作用域根本没进栈。
                ImGui.tableNextColumn();
                muted(TheoremTheme.hexOf(baseStyleColor(pair[0])));

                ImGui.tableNextColumn();
                muted(fmt(TheoremTheme.alphaOfU32(packedFor(pair[0]))));
            }
            ImGui.endTable();
        }

        // 样式变量是另一条栈，单独成表：能直接看到"圆角实际是多少像素"
        if (ImGui.beginTable("##validatevars", 4,
                ImGuiTableFlags.Borders | ImGuiTableFlags.RowBg | ImGuiTableFlags.SizingFixedFit)) {
            header("themetest.validation_var", 170f);
            header("themetest.validation_expected", 90f);
            header("themetest.validation_actual", 90f);
            header("themetest.validation_verdict", 90f);
            for (Object[] row : EXPECTED_STYLE_VARS) {
                boolean ok = varMatches(row);
                ImGui.tableNextRow();
                ImGui.tableNextColumn();
                ImGuiSafe.text((String) row[0]);
                ImGui.tableNextColumn();
                muted(fmt((Float) row[1]));
                ImGui.tableNextColumn();
                muted(fmt(((Getter) row[2]).get()));
                ImGui.tableNextColumn();
                if (ok) {
                    muted(I18n.get("themetest.mark_ok"));
                } else {
                    colored(TheoremTheme.ERROR);
                    ImGuiSafe.text(I18n.get("themetest.mark_bad"));
                    ImGui.popStyleColor();
                }
            }
            ImGui.endTable();
        }
    }

    private static void header(String i18nKey, float width) {
        ImGui.tableSetupColumn(I18n.get(i18nKey), 0, width, 0);
    }

    /** 一项样式变量是否落地（容差 0.01，避免浮点表示差异造成假失败）。 */
    private static boolean varMatches(Object[] row) {
        float expected = (Float) row[1];
        float actual = ((Getter) row[2]).get();
        return Math.abs(expected - actual) < 0.01f;
    }

    /**
     * 该色位"此刻真正会画成什么颜色"的 {@code IM_COL32} 值。
     * <p>这是读取作用域覆盖的唯一正确途径（见 {@link #renderValidation()} 的说明）。
     */
    private static int packedFor(int styleCol) {
        if (styleCol < 0 || styleCol >= ImGuiCol.COUNT) return 0;
        return ImGui.getColorU32(styleCol);
    }

    private static boolean colorMatches(int styleCol, int expectedHexRgb) {
        return (TheoremTheme.hexOfU32(packedFor(styleCol))).equalsIgnoreCase(TheoremTheme.hex(expectedHexRgb));
    }

    /** 基础样式里的原值（会绕过作用域覆盖），只用来做"两列是否不同"的对照。 */
    private static imgui.moulberry92.ImVec4 baseStyleColor(int styleCol) {
        if (styleCol < 0 || styleCol >= ImGuiCol.COUNT) return null;
        return ImGui.getStyle().getColor(styleCol);
    }

    private static String nameOf(int styleCol) {
        return (styleCol >= 0 && styleCol < COL_NAMES.length) ? COL_NAMES[styleCol] : ("Col" + styleCol);
    }

    // ==================== 62 个色位 ====================

    /**
     * 用固定列数的表格排色位，而不是靠 {@code sameLine} 手工排版。
     *
     * <p>第一版用 sameLine + 余量计算，结果标签在窗口右缘被截断（"TabSel..."），
     * 行宽也不齐。表格把列宽交给 ImGui 统一分配，长名自动裁切而不是挤掉邻居；
     * 完整名与 hex 放在悬停提示里。
     */
    private static void renderPalette() {
        if (ImGui.smallButton(I18n.get("themetest.show_all"))) {
            showAll = true;
            pickedCol = -1;
        }
        ImGui.sameLine();
        if (ImGui.smallButton(I18n.get("themetest.only_orange"))) {
            showAll = false;
            pickedCol = -1;
        }
        ImGui.sameLine();
        muted(I18n.get("themetest.palette_hint"));

        final int columns = 6;
        final int rows = 12;   // 62 项 / 6 列 → 11 行，取 12 保证够

        if (ImGui.beginTable("##palette", columns,
                ImGuiTableFlags.SizingStretchSame | ImGuiTableFlags.PadOuterX)) {
            for (int row = 0; row < rows; row++) {
                ImGui.tableNextRow();
                for (int column = 0; column < columns; column++) {
                    if (!ImGui.tableNextColumn()) break;
                    if (showAll) {
                        int slot = row * columns + column;
                        if (slot < COL_NAMES.length && slot < ImGuiCol.COUNT) {
                            drawSwatch(slot);
                        }
                    } else {
                        // 只看用橙的色位：按顺序铺，最后一格自然留空
                        int index = row * columns + column;
                        if (index < ACCENT_SLOTS.length) {
                            drawSwatch(ACCENT_SLOTS[index]);
                        }
                    }
                }
            }
            ImGui.endTable();
        }

        if (pickedCol >= 0) {
            int packed = packedFor(pickedCol);
            ImGui.spacing();
            colored(TheoremTheme.ACCENT);
            ImGuiSafe.text(I18n.get("themetest.selected_swatch") + ": " + nameOf(pickedCol)
                + "   resolved " + TheoremTheme.hexOfU32(packed)
                + "   base style " + TheoremTheme.hexOf(baseStyleColor(pickedCol))
                + "   alpha " + fmt(TheoremTheme.alphaOfU32(packed)));
            ImGui.popStyleColor();
        }
    }

    /**
     * 画一个色块：用 **{@code ImGui.getColorU32()}** 解析出的值填色。
     *
     * <p>这是本页最容易写错的地方，也是它最有价值的地方。若改用
     * {@code getStyle().getColor(i)} 取值，得到的是**基础样式**，
     * 于是这一页会显示宿主配色并让人误判"主题没生效" —— 但 ImGui 实际绘制时
     * 用的却是作用域栈里的颜色。用 {@code getColorU32()} 才能显示"真正会画出来的颜色"。
     */
    private static void drawSwatch(int styleCol) {
        int packed = packedFor(styleCol);
        float r = (packed & 0xFF) / 255f;
        float g = ((packed >>> 8) & 0xFF) / 255f;
        float b = ((packed >>> 16) & 0xFF) / 255f;
        float al = TheoremTheme.alphaOfU32(packed);

        if (ImGui.colorButton("##sw" + styleCol, r, g, b, al,
                ImGuiColorEditFlags.NoTooltip, 26f, 16f)) {
            pickedCol = styleCol;
        }
        ImGui.sameLine(0f, 5f);
        // 标签用 TEXT_DIM 而不是 textDisabled：后者在本主题里是 #6E6E6E，
        // 在 #1D1D1D 底上几乎读不清，而这一页的标签是必须读的。
        if (styleCol == pickedCol) {
            colored(TheoremTheme.ACCENT);
            ImGuiSafe.text(shortName(styleCol));
            ImGui.popStyleColor();
        } else {
            muted(shortName(styleCol));
        }
        if (ImGui.isItemHovered()) {
            ImGuiSafe.setTooltip(nameOf(styleCol)
                + "\nresolved " + TheoremTheme.hexOfU32(packed) + "  a=" + fmt(al)
                + "\nbase style " + TheoremTheme.hexOf(baseStyleColor(styleCol)));
        }
    }

    /**
     * 把 {@code SeparatorHovered} 这类长名压成 {@code Separator·H}，好塞进 6 列。
     * <p>完整名在悬停提示里，缩写只影响显示，不影响任何逻辑。
     */
    private static String shortName(int styleCol) {
        String full = nameOf(styleCol);
        if (full.endsWith("Hovered")) return full.substring(0, full.length() - 7) + "·H";
        if (full.endsWith("Active"))  return full.substring(0, full.length() - 6) + "·A";
        if (full.length() > 15)       return full.substring(0, 14) + "…";
        return full;
    }

    // ==================== 控件状态 ====================

    private static void renderWidgets() {
        if (ImGui.button("Button")) { /* 无动作：只为看状态 */ }
        ImGui.sameLine();
        // 主操作按钮：选择蓝（Blender 的 inner_sel）
        TheoremTheme.pushPrimaryButton();
        if (ImGui.button("Primary")) { /* 无动作 */ }
        TheoremTheme.popPrimaryButton();
        ImGui.sameLine();
        // 对象级强调：橙（仅用于"当前操作对象"这类语义，不是界面级强调）
        TheoremTheme.pushAccentButton();
        if (ImGui.button("Accent")) { /* 无动作 */ }
        TheoremTheme.popAccentButton();
        ImGui.sameLine();
        TheoremTheme.pushDangerButton();
        if (ImGui.button("Danger")) { /* 无动作 */ }
        TheoremTheme.popDangerButton();
        ImGui.sameLine();
        ImGui.beginDisabled();
        ImGui.button("Disabled");
        ImGui.endDisabled();

        ImGui.checkbox("Checkbox", demoCheck);
        ImGui.sameLine();
        ImGui.setNextItemWidth(140f);
        ImGui.inputText("Input", demoText);

        ImGui.setNextItemWidth(200f);
        ImGui.sliderFloat("Slider", demoScalar, 0f, 1f);
        ImGui.sameLine();
        ImGui.setNextItemWidth(120f);
        if (ImGui.beginCombo("Combo", COMBO_ITEMS[demoCombo.get()])) {
            for (int i = 0; i < COMBO_ITEMS.length; i++) {
                if (ImGui.selectable(COMBO_ITEMS[i], demoCombo.get() == i)) demoCombo.set(i);
            }
            ImGui.endCombo();
        }

        ImGui.setNextItemWidth(200f);
        ImGui.progressBar(0.62f);
        ImGui.sameLine();
        ImGui.colorEdit4("Color", demoColor, ImGuiColorEditFlags.NoAlpha);

        if (ImGui.treeNode("Tree node")) {
            ImGui.selectable("Selectable (unselected)", false);
            ImGui.selectable("Selectable (selected)", true);
            // 选中行左侧橙条：与 ScriptFileBrowser 用的是同一套画法
            float y0 = ImGui.getItemRectMinY(), y1 = ImGui.getItemRectMaxY();
            float x = Math.max(ImGui.getItemRectMinX(), ImGui.getWindowPosX() + 1f);
            ImGui.getWindowDrawList().addRectFilled(x, y0, x + 2f, y1, TheoremTheme.argb(TheoremTheme.ACCENT));
            if (ImGui.treeNode("Nested")) {
                muted("nested content");
                ImGui.treePop();
            }
            ImGui.treePop();
        }

        if (ImGui.collapsingHeader("Collapsing header")) {
            muted("collapsing body");
        }
    }

    // ==================== 输出级别配色 ====================

    private static void renderOutputSamples() {
        sample(TheoremTheme.ERROR, I18n.get("themetest.log_error"));
        sample(TheoremTheme.WARN,  I18n.get("themetest.log_warn"));
        sample(TheoremTheme.OK,    I18n.get("themetest.log_ok"));
        sample(TheoremTheme.TEXT_DIM, I18n.get("themetest.log_info"));
        sample(TheoremTheme.LINK,  "TextLink / click-to-jump colour");
    }

    private static void sample(int hex, String text) {
        colored(hex);
        ImGuiSafe.text(text);
        ImGui.popStyleColor();
    }

    // ==================== 透明度验证带 ====================

    /**
     * 一条横跨 alpha 0 → 1 的条纹带。
     *
     * <p>若某处颜色通道失效（例如 {@code IM_COL32} 字节序写错、或后端混合被关掉），
     * 表现是"颜色看着有点偏"而不是崩溃，很难察觉。这条带子把问题变成肉眼可见：
     * <b>每一行应当从左到右平滑变实</b>。
     *
     * <p>半透明条纹会与下层（游戏画面）混合，所以看起来偏暗是正常的；
     * 要看的性质是"单调递增"，不是绝对亮度。
     */
    private static void renderAlphaBand() {
        muted(I18n.get("themetest.band_hint"));

        float w = ImGui.getContentRegionAvailX();
        final float h = 18f;
        final int steps = 16;
        final int[] stops = {
            TheoremTheme.ACCENT, TheoremTheme.ERROR, TheoremTheme.OK, TheoremTheme.WARN,
            TheoremTheme.TEXT, TheoremTheme.SELECT_BG
        };
        float x = ImGui.getCursorScreenPosX();
        float y = ImGui.getCursorScreenPosY();
        var dl = ImGui.getWindowDrawList();
        for (int row = 0; row < stops.length; row++) {
            float ry = y + row * (h + 2f);
            for (int s = 0; s < steps; s++) {
                float alpha = (s + 0.5f) / steps;
                dl.addRectFilled(x + w * s / steps, ry,
                    x + w * (s + 1) / steps, ry + h,
                    TheoremTheme.argb(stops[row], alpha));
            }
        }
        // 自绘不移动布局游标，用 dummy 把后续内容推到带子下方
        ImGui.dummy(w, stops.length * (h + 2f));
    }

    // ==================== 语义令牌 ====================

    /**
     * 把 {@code TheoremTheme} 的语义常量本身画出来。
     * <p>与上面 62 项的区别：那些是 **ImGui 色位**（样式里真正生效的），
     * 这些是 **Theorem 自己的令牌**（自绘控件用，例如时间轴帧条、节点连线、选中行橙条）。
     * 两边都要看，因为自绘控件不经过 ImGui 样式。
     */
    private static void renderTokens() {
        final int[] tokens = {
            TheoremTheme.BG_DEEP, TheoremTheme.BG_PANEL, TheoremTheme.BG_POPUP, TheoremTheme.LINE, TheoremTheme.LINE_SOFT,
            TheoremTheme.TEXT, TheoremTheme.TEXT_DIM, TheoremTheme.TEXT_FAINT,
            TheoremTheme.FRAME, TheoremTheme.BUTTON, TheoremTheme.HEADER,
            TheoremTheme.ACCENT, TheoremTheme.ACCENT_MUTED, TheoremTheme.SELECT_BG, TheoremTheme.CURSOR,
            TheoremTheme.ERROR, TheoremTheme.WARN, TheoremTheme.OK, TheoremTheme.LINK, TheoremTheme.UNSAVED
        };
        final String[] names = {
            "BG_DEEP", "BG_PANEL", "BG_POPUP", "LINE", "LINE_SOFT",
            "TEXT", "TEXT_DIM", "TEXT_FAINT",
            "FRAME", "BUTTON", "HEADER",
            "ACCENT", "ACCENT_MUTED", "SELECT_BG", "CURSOR",
            "ERROR", "WARN", "OK", "LINK", "UNSAVED"
        };

        final float w = 46f, h = 18f;
        var dl = ImGui.getWindowDrawList();
        for (int i = 0; i < tokens.length; i++) {
            float x = ImGui.getCursorScreenPosX();
            float y = ImGui.getCursorScreenPosY();
            dl.addRectFilled(x, y, x + w, y + h, TheoremTheme.argb(tokens[i]), 2f);
            ImGui.dummy(w, h);
            ImGui.sameLine(0f, 5f);
            muted(names[i]);
            if (i % 4 != 3) ImGui.sameLine();
        }
    }

    // ==================== 小工具 ====================

    /** 正文用的弱但可读的颜色（#9A9A9A），不要用 textDisabled。 */
    private static void muted(String s) {
        colored(TheoremTheme.TEXT_DIM);
        ImGuiSafe.text(s);
        ImGui.popStyleColor();
    }

    private static void colored(int hexRgb) {
        TheoremTheme.pushColor(ImGuiCol.Text, hexRgb);
    }

    /** 固定 2 位小数，避免 rgba 文本抖动导致整行宽度变化。 */
    private static String fmt(float v) {
        return String.format("%.2f", v);
    }
}
