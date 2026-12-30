package com.morescript.tools.timeline;

import com.morescript.i18n.I18n;
import com.morescript.ui.MsWindowScope;
import com.morescript.ui.MsWindowState;
import com.morescript.tools.nodegraph.anim.AnimationChannel;
import com.morescript.tools.nodegraph.anim.AnimationData;
import com.morescript.tools.nodegraph.anim.TimelineHooks;
import com.morescript.ui.ImGuiSafe;

import java.util.List;

import imgui.moulberry92.ImDrawList;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.flag.ImGuiCond;
import imgui.moulberry92.flag.ImGuiWindowFlags;
import imgui.moulberry92.type.ImBoolean;
import imgui.moulberry92.type.ImInt;

/**
 * 时间轴窗口（独立窗口，对应 Blender 的 Timeline editor）。
 *
 * <h2>它做什么</h2>
 * <p>提供场景时间轴的全部交互：播放/暂停/单步/跳首尾、拖动播放头、场景范围与播放范围、
 * 帧率与步长。**拖动播放头 = 立刻重新求值节点图**，这是确定性的重算，不是仿真推进。
 *
 * <h2>帧标尺：Blender 实现的逐行翻译（GPLv3 → GPLv3）</h2>
 * <p>Blender 为 GPL v3，MoreScript 亦为 GPL v3，两者兼容。故帧标尺的绘制
 * （播放头几何、场景范围压暗、预览范围幕布、刻度步长与标签格式）是对 Blender 源码的**翻译**，
 * 见 {@link TimelineRuler} 的许可说明、源码对照与已知差异。
 *
 * <p>本类只负责窗口布局与 ImGui 控件（传输按钮、数值输入），
 * <b>自绘部分全部委托给 {@link TimelineRuler}</b>，以便那部分保持与 Blender 的一一对应关系。
 *
 * <h2>与 Blender 的布局差异</h2>
 * <p>Blender 的时间轴标题/播放按钮在**顶部 header**、帧标尺在下方窗口中；
 * 这里把传输控件与帧标尺放进同一个独立窗口（按用户要求做成独立窗口），
 * 因此帧标尺在控件之下，而不是 Blender 那种"header 最上、标尺紧随"的相对关系。
 */
public final class TimelineWindow {

    /** 播放/暂停按钮宽度缓存：按文字宽度自适应，避免切换时按钮跳位。 */
    private static float playBtnWidth = 0f;

    /** 停靠高度（首次出现时的初始值，之后用户可拖边缘调整）。 */
    private static float dockedHeight = 190f;

    /** 是否已应用过停靠尺寸（只需设一次，之后交给用户）。 */
    /** 窗口开合状态（范式）：动画 key 与 open 标志收在一处。 */
    private static final MsWindowState STATE = new MsWindowState("timeline");

    private static boolean dockApplied = false;

    /**
     * 通道列表宽度（左侧栏）：左列属性名 + 跳转按钮，右列曲线。
     *
     * <p>取值 244 而不是 208：208 时"属性名 + 三个按钮"放不下，
     * `<` 会压在属性名上（用户实测截图确认）。纯布局算术问题。
     */
    private static final float CHANNEL_LIST_W = 244f;

        /** 通道行高：要容得下一条可读的曲线与渐变带，故比单行文字高。左右两栏**必须一致**。 */
    private static final float CHANNEL_ROW_H = 34f;

    /** 关键帧菱形半径（含描边后视觉尺寸约 KEY_HALF+2）。 */
    private static final float KEY_HALF = 6f;

    /**
     * 曲线线宽（像素）。
     *
     * <p>用户明确要求"关键帧之间绘制较粗的线"。1.6px 在深色背景上几乎看不出曲线走向，
     * 2.5px 才既清晰又不至于糊住关键帧菱形。
     */
    private static final float CURVE_THICKNESS = 2.5f;

    private TimelineWindow() {}

    // ==================================================================
    // 生命周期
    // ==================================================================

    public static boolean isOpen() { return STATE.isOpen(); }
    public static void open()  { STATE.open(); }
    public static void close() { STATE.close(); }
    public static void toggle() { if (STATE.isOpen()) STATE.close(); else STATE.open(); }

    /** 接入：帧变化时把当前帧推给动画系统，并通知所有注册的消费者重算。 */
    public static void attach() {
        Timeline.get().addListener(f -> {
            // ① 推给动画系统。**只在播放时才推进**（用户的明确要求）：
            //    暂停/拖动播放头时动画帧保持不动，节点值不被时间轴覆盖。
            AnimationData.get().setCurrentFrame(f, Timeline.get().isPlaying());
            // ② 广播给消费者（节点图预览、将来的舞台系统…）。
            //    走 TimelineHooks 而不是直接调用节点编辑器 —— 时间轴不该 import 任何
            //    使用方类型，否则就没法复用到别的目标（相机/灯光/场景状态）上。
            TimelineHooks.notifyFrameChanged(f);
        });
        // 初始同步一次：用 resetFrameTo（不受"只在播放时推进"限制），
        // 否则启动时动画帧会停在 0，用户一进游戏就看到"第一个关键帧之前的值"。
        AnimationData.get().resetFrameTo(Timeline.get().frameFloat());
    }

    // ==================================================================
    // 渲染
    // ==================================================================

    public static void render() {
        if (!STATE.isOpen()) return;
        try {
            renderInner();
        } catch (Throwable t) {
            // 与节点图控件同样的护栏：时间轴出错不得让渲染帧崩溃
            System.err.println("[MoreScript] Timeline window failed: " + t.getMessage());
        }
    }

    private static void renderInner() {
        Timeline tl = Timeline.get();
        // 默认停靠在**视口底部、占满宽度**（像 Blender 的 Timeline editor / 剪辑软件的底部时间轴）。
        // 只设一次，之后由用户自由拖动/缩放 —— 反复强制位置会让人无法调整。
        if (!dockApplied) {
            dockApplied = true;
            applyBottomDock();
        }
        // 范式入口：开窗淡入 + 主题作用域 + Alpha 配对 + 稳定的窗口 ID 全由它负责。
        // 尺寸传 0：本窗口的大小由上面的 applyBottomDock() 决定（首次强制一次），
        // 若在这里再传尺寸会和"用户拖动后保留"的语义打架。
        //
        // ⚠️ 行为变化（有意为之）：原先是 begin(title, null, ...)，即**没有标题栏关闭按钮**，
        // 只能从菜单关。现在接入范式后有了 X 按钮，与其它工具窗口一致。
        MsWindowScope.frame(STATE, I18n.get("graph_editor.timeline.title"), () -> {
            // 记住用户调整后的高度，视图重置时恢复
            dockedHeight = Math.max(120f, ImGui.getWindowHeight());

            renderTransport(tl);
        ImGui.separator();
        renderRangeInputs(tl);
        ImGui.spacing();

        // ---- 计算**唯一**的轴矩形（此后帧条与轨道都只读它，不再各算一遍）----
        // 基准用 getWindowPosX()（窗口内容左上角）而不是 getCursorScreenPosX()：
        // 后者受本帧光标位置影响，而"轴从哪里开始"必须是**可预测**的常量关系。
        // 轴起点 = 窗口内容左边缘 + 通道面板宽 —— 面板右边缘与刻度起点严格重合。
        float winX = ImGui.getWindowPosX();
        float padX = ImGui.getStyle().getWindowPaddingX();
        axisX0 = winX + CHANNEL_LIST_W;
        axisX1 = winX + ImGui.getWindowSizeX() - padX;

        // ---- 帧条**先画**：播放头与时刻码要像 Blender 一样在最顶上 ----
        // 顺序说明：Blender 的时间轴里播放头/时间码在**最顶部**，刻度数字在其下方。
        // 所以这里先画帧条（把播放头放在窗口内容顶端），再画通道列表；
        // 通道列表用 drawList 手绘，会自然覆盖在帧条之上，但其交互控件仍是最后一层的
        // ImGui item，因此悬停/点击优先于帧条的 invisibleButton（顺序即优先级）。
        renderFrameStrip(tl);
        renderChannelArea(tl);
        renderFooter(tl);

        // 这里原先有一次 ImGui.end()：现在窗口由 MsWindowScope.frame 的开合负责，
        // 多写一次会与外层 End 错配（ImGui 的窗口栈一错位，后续窗口全部异常）。
        });
    }

    /**
     * 停靠到视口底部：宽度铺满工作区，高度 {@link #dockedHeight}。
     *
     * <p>用 {@code ImGuiCond.Always} 是刻意的：窗口尺寸/位置只在**首次**设置一次，
     * 若用 {@code FirstUseEver} 则 ImGui 会把它记到 imgui.ini，
     * 而窗口标识变化或 ini 被清空时会退回默认大小，看起来像"停靠失效"。
     */
    private static void applyBottomDock() {
        try {
            var vp = ImGui.getMainViewport();
            if (vp == null) {
                ImGui.setNextWindowSize(900f, dockedHeight, ImGuiCond.Always);
                return;
            }
            float wx = vp.getWorkPosX();
            float wy = vp.getWorkPosY();
            float ww = vp.getWorkSizeX();
            float wh = vp.getWorkSizeY();
            if (ww <= 1f || wh <= 1f) return;   // 视口尚未就绪，下一帧再试
            ImGui.setNextWindowPos(wx, wy + wh - dockedHeight, ImGuiCond.Always);
            ImGui.setNextWindowSize(ww, dockedHeight, ImGuiCond.Always);
        } catch (Throwable t) {
            // 视口 API 不可用时退回普通窗口，不影响功能
            ImGui.setNextWindowSize(900f, dockedHeight, ImGuiCond.Always);
        }
    }

    /** 重新停靠（供"重置视图"类操作调用）。 */
    public static void redock() {
        dockApplied = false;
    }

    /** 传输控制：跳首 / 上一帧 / 播放暂停 / 下一帧 / 跳尾 / 循环。 */
    private static void renderTransport(Timeline tl) {
        float spacing = ImGui.getStyle().getItemSpacingX();

        // 已经不在起点时才有意义 —— 用禁用态表达"当前不可用"，而不是让按钮点了没反应
        boolean atStart = tl.currentFrame() <= tl.resolvedPlayStart();
        boolean atEnd = tl.currentFrame() >= tl.resolvedPlayEnd();

        ImGui.beginDisabled(atStart);
        if (ImGui.button(I18n.get("graph_editor.timeline.to_start"))) {
            tl.goToStart();
            SimClockDriver.resetAccumulator();
        }
        tooltip("graph_editor.timeline.to_start_tip");
        ImGui.sameLine(0f, spacing);
        if (ImGui.button(I18n.get("graph_editor.timeline.prev"))) {
            tl.stepBackward();
            SimClockDriver.resetAccumulator();
        }
        ImGui.endDisabled();

        ImGui.sameLine(0f, spacing * 2f);
        // 播放/暂停：主操作，宽度固定避免文字切换导致跳动
        float w = ImGui.calcTextSizeX(I18n.get("graph_editor.timeline.pause")) + 20f;
        if (w > playBtnWidth) playBtnWidth = w;
        if (ImGui.button(tl.isPlaying() ? I18n.get("graph_editor.timeline.pause")
                                        : I18n.get("graph_editor.timeline.play"), playBtnWidth, 0f)) {
            tl.togglePlaying();
            SimClockDriver.resetAccumulator();
        }

        ImGui.sameLine(0f, spacing * 2f);
        ImGui.beginDisabled(atEnd);
        if (ImGui.button(I18n.get("graph_editor.timeline.next"))) {
            tl.stepForward();
            SimClockDriver.resetAccumulator();
        }
        ImGui.sameLine(0f, spacing);
        if (ImGui.button(I18n.get("graph_editor.timeline.to_end"))) {
            tl.goToEnd();
            SimClockDriver.resetAccumulator();
        }
        ImGui.endDisabled();

        ImGui.sameLine(0f, spacing * 2f);
        ImBoolean loop = new ImBoolean(tl.isLoop());
        if (ImGui.checkbox(I18n.get("graph_editor.timeline.loop"), loop)) {
            tl.setLoop(loop.get());
        }


        // 视图操作：适配场景范围 / 重新停靠底部。
        // 放在右侧尾部，因为它们改变的是"看的方式"，不是播放本身。
        ImGui.sameLine(0f, spacing * 3f);
        ImGui.beginDisabled(tl.isViewAutoFit());
        if (ImGui.button(I18n.get("graph_editor.timeline.fit"))) {
            tl.fitViewToScene();
        }
        ImGui.endDisabled();
        tooltip("graph_editor.timeline.fit_tip");
        ImGui.sameLine(0f, spacing);
        if (ImGui.button(I18n.get("graph_editor.timeline.redock"))) {
            redock();
        }
        tooltip("graph_editor.timeline.redock_tip");
    }

    /**
     * 范围与帧参数输入。
     *
     * <p>用 4 列等宽布局（两行各两项），避免长标签把输入框推得东倒西歪。
     */
    private static void renderRangeInputs(Timeline tl) {
        float colW = 120f;

        ImGui.setNextItemWidth(colW);
        ImInt start = new ImInt(tl.startFrame());
        if (ImGui.inputInt(I18n.get("graph_editor.timeline.range_start"), start, 1, 10)) {
            tl.setRange(start.get(), tl.endFrame());
        }
        ImGui.sameLine(0f, ImGui.getStyle().getItemSpacingX() * 3f);
        ImGui.setNextItemWidth(colW);
        ImInt end = new ImInt(tl.endFrame());
        if (ImGui.inputInt(I18n.get("graph_editor.timeline.range_end"), end, 1, 10)) {
            tl.setRange(tl.startFrame(), end.get());
        }
        ImGui.sameLine(0f, ImGui.getStyle().getItemSpacingX() * 3f);
        ImGui.setNextItemWidth(colW);
        ImInt fps = new ImInt(tl.fps());
        if (ImGui.inputInt(I18n.get("graph_editor.timeline.fps"), fps, 1, 6)) {
            tl.setFps(fps.get());
        }

        ImGui.setNextItemWidth(colW);
        ImInt ps = new ImInt(tl.playStart());
        if (ImGui.inputInt(I18n.get("graph_editor.timeline.play_start"), ps, 1, 10)) {
            tl.setPlayRange(ps.get(), tl.playEnd());
        }
        tooltip("graph_editor.timeline.play_range_tip");
        ImGui.sameLine(0f, ImGui.getStyle().getItemSpacingX() * 3f);
        ImGui.setNextItemWidth(colW);
        ImInt pe = new ImInt(tl.playEnd());
        if (ImGui.inputInt(I18n.get("graph_editor.timeline.play_end"), pe, 1, 10)) {
            tl.setPlayRange(tl.playStart(), pe.get());
        }
        ImGui.sameLine(0f, ImGui.getStyle().getItemSpacingX() * 3f);
        ImGui.setNextItemWidth(colW);
        ImInt step = new ImInt(tl.frameStep());
        if (ImGui.inputInt(I18n.get("graph_editor.timeline.step"), step, 1, 4)) {
            tl.setFrameStep(step.get());
        }
    }

    /**
     * 时间轴的**轴矩形**（屏幕坐标）：帧条与通道轨道都只读这一份。
     *
     * <h2>为什么反复出错</h2>
     * <p>对齐坏了三次，每次都是"同一份几何在两处各算一遍"：
     * <ol>
     *   <li>帧条 {@code x0+208+1} vs 轨道 {@code wx+208+6}（差 5px）</li>
     *   <li>只统一了数值，轨道仍自行推算</li>
     *   <li>帧条内部又留着 {@code innerX0} 与 {@code tlX0} 两套 lambda（差 1px）</li>
     * </ol>
     *
     * <h2>现在的做法</h2>
     * <p>{@link #renderInner} 在 {@code begin()} 之后**算一次**，
     * 然后 {@link #renderFrameStrip} 与 {@link #drawKeyframeLanes} 都从这些字段取值。
     * 帧条还在这个矩形里 {@code pushClipRect} ——
     * 于是"画出来的东西"与"轴边界"物理上不可能是两套值。
     *
     * <p>左侧通道面板也被强制成 {@link #CHANNEL_LIST_W} 宽（显式矩形，不用表格宽度），
     * 所以 {@code axisX0} 就是面板右边缘 —— 刻度起点与面板边缘严格对齐。
     */
    private static float axisX0 = 0f, axisX1 = 0f, axisTopY = 0f;

    /**
     * 帧条：**按可见范围（Blender 的 {@code v2d->cur}）绘制**，支持滚轮缩放与中键平移。
     *
     * <p>初版的结构性错误是把"可见范围"与"场景范围"当成同一个：250 帧全压进一屏，
     * 于是刻度挤成一团、帧号重复、无法查看局部。现在两者分离：
     * <b>可见范围决定画什么、场景范围只被画成两根参考线</b>。
     *
     * <p>绘制顺序（沿用 Blender 的层次，后画的在上）：
     * 标尺底色 → 范围外压暗 → 播放范围幕布 → 刻度与标签 → 场景起止细线 → 播放头。
     */
    /**
     * 帧条：标尺 + 播放头 + 刻度。
     *
     * <h2>布局（自上而下，对齐 Blender）</h2>
     * <pre>
     *   [top,   +barH)       场景范围条（范围外压暗、播放范围高亮）—— 紧贴顶端
     *   [..,    +numBandH)   **刻度数字 与 时刻码盒 同一行**
     *   [..,    +gridH)      网格竖线（Blender 的 draw_parallel_lines 是贯通竖线）
     * </pre>
     *
     * <h2>为什么数字与时刻码同排</h2>
     * 用户指出初版把两者分了两带、中间留出一片空白。Blender 的
     * {@code time_scrub_ui.cc} 里 {@code scrub_region_rect}（23px 高）就是**同时**
     * 用来居中文字（{@code get_centered_text_y}）和放帧号盒的 ——
     * 即"同一行，盒子盖住数字"。现在照此实现：绘制顺序为
     * **刻度数字 → 时刻码盒**，盒子自然压住它下面的数字。
     *
     * <h2>为什么刻度是"贯通竖线"而不是矮刻度</h2>
     * Blender 的 {@code view2d_draw.cc:draw_parallel_lines} 画的是
     * {@code immVertex2f(pos, xpos, rect->ymin)} → {@code rect->ymax} 的**整条竖线**。
     * 本实现同样让竖线贯穿，并让通道区复用同一个 {@link #drawGridLines}。
     *
     * <p>另外照搬了 Blender 的一个保护（{@code view2d_draw.cc:206}）：
     * **线太密时整片不画** —— 源码注释说明那时等于画一片纯色，
     * 而数值不稳定会导致闪烁。见 {@link #drawGridLines} 的密度上限。
     */
    private static void renderFrameStrip(Timeline tl) {
        final float lineH = ImGui.getTextLineHeight();
        final float barH = Math.max(5f, lineH * 0.40f);
        // 数字与盒**共享**的高度：盒(上边距+文字+下边距) + 三角尖
        final float numBandH = TimelineRuler.playheadBandHeight(lineH);
        final float gridH = Math.max(10f, lineH * 0.8f);

        final float barY = 0f;                      // 场景范围条紧贴顶端
        final float bandY = barY + barH;            // 数字与时刻码共用的带
        final float gridY = bandY + numBandH;       // 网格竖线起点
        final float stripH = gridY + gridH;

        final float x0 = ImGui.getCursorScreenPosX();
        final float y0 = ImGui.getCursorScreenPosY();
        final float w = Math.max(200f, ImGui.getContentRegionAvailX());

        ImGui.invisibleButton("##timeline_strip", w, stripH);
        boolean active = ImGui.isItemActive();
        boolean hovered = ImGui.isItemHovered();
        lastStripHovered = hovered;

        // 时间轴部分 = 面板右侧的 [axisX0, axisX1]。这两个值由 renderInner 一次算出，
        // 这里**只读**；轨道（drawKeyframeLanes）读的是同一对字段。
        final float tlX0 = axisX0;
        final float tlX1 = axisX1;
        final float innerX0 = tlX0 + 1f;
        final float innerW = Math.max(1f, tlX1 - tlX0 - 1f);
        double vs = tl.viewStart();
        double vSpan = tl.viewSpan();
        final double pxPerFrame = innerW / vSpan;
        java.util.function.DoubleUnaryOperator toX = f -> innerX0 + (f - vs) * pxPerFrame;
        java.util.function.DoubleUnaryOperator toFrame = px -> vs + (px - innerX0) / pxPerFrame;
        // 刻度文字留白：边缘的标签需要往里推，否则会被面板边缘/右边界吞掉
        // （用户实测最左边的 "0" 被吞了半个字）。
        final float labelPad = ImGui.calcTextSizeX("000000") * 0.5f;

        // ---- 交互 1：滚轮缩放（锚定鼠标下的帧，对应 view2d_zoom 的"内容不动"手感）----
        if (hovered) {
            float wheel = ImGui.getIO().getMouseWheel();
            if (wheel != 0f) {
                double anchor = toFrame.applyAsDouble(ImGui.getMousePosX());
                tl.zoomView(wheel > 0f ? 1.15 : 1.0 / 1.15, anchor);
            }
        }

        // ---- 交互 2：中键拖动平移 ----
        if (hovered && ImGui.isMouseDown(2)) {
            float dx = ImGui.getIO().getMouseDeltaX();
            if (dx != 0f) tl.panView(-dx / pxPerFrame);
        }

        // ---- 交互 3：左键拖动定位播放头 ----
        if (active || (hovered && ImGui.isMouseDown(0))) {
            double f = toFrame.applyAsDouble(ImGui.getMousePosX());
            f = Math.max(vs, Math.min(f, vs + vSpan));
            // 走 scrubTo（先按 frameStep 吸附再写入）。
            // 初版在这里硬编码"按 1/4 帧取整"，完全没读 frameStep，
            // 于是怎么拖都是 44.25/44.5 这类非整帧 —— 那是实现错误，不是设计选择。
            tl.scrubTo(f);
        }

        ImDrawList dl = ImGui.getWindowDrawList();
        // 分带的绝对屏幕坐标（与上面 stripH 的计算同源，一处定义）
        final float barTop = y0 + barY;
        final float barBottom = barTop + barH;
        final float bandTop = y0 + bandY;                    // 数字与时刻码共用的带
        final float gridTop = y0 + gridY;
        final float stripBottom = y0 + stripH;
        // 数字在该带内**垂直居中**（Blender 的 get_centered_text_y 就是这个语义）
        final float labelAbsY = bandTop + (numBandH - lineH) / 2f;
        // 在轴矩形内裁剪绘制：这样"画出来的刻度"与"轴边界 axisX0/axisX1"物理上同源，
        // 不可能再出现"刻度在一个地方、播放头在另一个地方"。
        dl.pushClipRect(tlX0, y0, tlX1, stripBottom, true);

        // 0) 通道列表区域底色：与时间轴区域区分，形成左右分栏观感
        dl.addRectFilled(x0, y0, tlX0, stripBottom, TimelineRuler.shade(TimelineRuler.colScrubBg(), -18));
        // 面板与时间轴的分隔线（这条线就是"帧 1 所在位置"的视觉基准）
        dl.addLine(tlX0, y0, tlX0, stripBottom, TimelineRuler.shade(TimelineRuler.colGrid(), 10), 1f);

        // 1) 标尺整体底色（整条都铺，避免分带出现"露背景"的缝）
        dl.addRectFilled(tlX0, y0, tlX1, stripBottom, TimelineRuler.shade(TimelineRuler.colScrubBg(), -10));

        // 2) 场景范围条：紧贴顶端的一条窄带
        dl.addRectFilled(tlX0, barTop, tlX1, barBottom, TimelineRuler.colScrubBg());
        float sfx = (float) toX.applyAsDouble(tl.startFrame());
        float efx = (float) toX.applyAsDouble(tl.endFrame());
        TimelineRuler.drawOutOfRangeCurtains(dl, tlX0, tlX1, sfx, efx, barTop, barBottom);
        TimelineRuler.drawPreviewRangeCurtains(dl, tlX0, tlX1,
            (float) toX.applyAsDouble(tl.resolvedPlayStart()),
            (float) toX.applyAsDouble(tl.resolvedPlayEnd()), barTop, barBottom);

        // 3) 网格竖线（与通道区共用 drawGridLines，间距必然一致）
        drawGridLines(dl, tl, vs, vSpan, pxPerFrame, tlX0, tlX1, gridTop, stripBottom, 1f);

        // 4) 刻度数字 —— **先画数字**，随后画时刻码盒盖在它上面（Blender 的层次）
        boolean useTimecode = pxPerFrame * Math.max(1, tl.fps()) >= 42f;
        int major = TimelineRuler.gridStepFrames(tl.fps(), innerW, (float) vSpan, useTimecode);
        int firstTick = (int) Math.floor(vs / major) * major;
        for (long f = firstTick; f <= vs + vSpan + major; f += major) {
            float fx = (float) toX.applyAsDouble(f);
            if (fx < tlX0 || fx > tlX1) continue;
            String label = TimelineRuler.formatGridLabel(f, major, tl.fps());
            float labelW = ImGui.calcTextSizeX(label);
            // **标签居中于刻度**（而不是右移 3px）：刻度与数字中心的对应关系更直观。
            float lx = fx - labelW / 2f;
            if (lx < tlX0 + 1f) lx = tlX0 + 1f;                 // 左边界留白
            if (lx + labelW > tlX1 - 2f) continue;              // 右边界越界则跳过
            dl.addText(lx, labelAbsY, TimelineRuler.colText(), label);
        }

        // 5) 场景起止细线（画在网格之上，标出场景范围的两端）
        TimelineRuler.drawSceneRangeLines(dl, sfx, efx, barTop, stripBottom);

        // 6) 播放头：盒与刻度数字**同排**（Blender 布局），盒压住其下的数字。
        //    盒顶 = 带顶 + BOX_MARGIN；三角尖在盒底，竖杆继续贯穿到条带底部。
        double curF = tl.frameFloat();
        String frameText = TimelineRuler.frameToTimecode(curF, tl.fps());
        float trueX = (float) toX.applyAsDouble(curF);
        float boxTop = bandTop + TimelineRuler.PLAYHEAD_BOX_MARGIN;
        TimelineRuler.drawPlayhead(dl, trueX, frameText, boxTop,
            boxTop + lineH + TimelineRuler.PLAYHEAD_BOX_MARGIN, stripBottom, tlX0, tlX1);

        // 7) 通道面板表头 + 「新建关键帧通道」按钮
        //    没有这个入口就无法为某个属性创建**第一个**关键帧
        //    （通道列表只显示已有通道，而编辑的前提是通道已存在）。
        String header = I18n.get("graph_editor.timeline.channels_header");
        float headerX = x0 + 6f;
        dl.addText(headerX, labelAbsY, TimelineRuler.colText(), header);
        renderAddChannelButton(headerX + ImGui.calcTextSizeX(header) + 6f, labelAbsY, tl);
        dl.popClipRect();
    }

    /**
     * 「新建关键帧通道」按钮：列出所有可动画的目标属性，选一个即在当前帧建通道 + 首个关键帧。
     *
     * <p><b>为什么必须有这个入口</b>：节点面板上的 {@code ○} 按钮已按要求移除，
     * 而通道列表只显示**已有**通道 —— 于是"为某个属性创建第一个关键帧"就没有路径了。
     * 关键帧的创建入口应当在**时间轴**上（这也是 Blender 的组织方式：
     * 动画数据属于时间轴侧，属性面板只负责显示与编辑）。
     *
     * <p>列表内容由上层通过 {@link AnimationData#animatable()} 提供 ——
     * 时间轴不知道目标是节点还是灯，只知道"有个可动画的 (目标, 属性, 名)"。
     */
    private static void renderAddChannelButton(float x, float y, Timeline tl) {
        ImGui.setCursorScreenPos(x, y);
        if (ImGui.smallButton("+##addchan")) {
            ImGui.openPopup("##addchan_popup");
        }
        tooltip("graph_editor.timeline.add_channel_tip");

        if (!ImGui.beginPopup("##addchan_popup")) return;
        var items = AnimationData.animatable();
        if (items.isEmpty()) {
            ImGui.textDisabled(I18n.get("graph_editor.timeline.add_channel_empty"));
        } else {
            // 超过一定数量时用滚动区，避免弹出菜单比屏幕还高
            float maxH = Math.min(360f, ImGui.getTextLineHeightWithSpacing() * 14f);
            if (ImGui.beginChild("##addchan_list", 320f, maxH, false)) {
                String lastTarget = null;
                for (var it : items) {
                    // 按目标分组：同一节点的属性连在一起，便于查找
                    String target = it.label().contains(" · ")
                        ? it.label().substring(0, it.label().indexOf(" · ")) : it.label();
                    if (!target.equals(lastTarget)) {
                        if (lastTarget != null) ImGui.separator();
                        lastTarget = target;
                    }
                    if (ImGui.selectable(it.label() + "##" + it.targetId() + "_" + it.propKey())) {
                        // 建通道 + 在当前帧写入首个关键帧（初值 = 属性当前值）
                        double v = AnimationData.initialValue(it.targetId(), it.propKey());
                        var ch = AnimationData.get().channelOrCreate(it.targetId(), it.propKey());
                        if (ch != null) {
                            ch.setKey(tl.frameFloat(), v, 0.001);
                            AnimationData.get().invalidateSnapshot();
                        }
                        markAnimDirty();
                    }
                }
            }
            ImGui.endChild();
        }
        ImGui.endPopup();
    }

    // ==================================================================
    // 通道区（Flashback 风格：左侧通道名 + 右侧关键帧轨道）
    // ==================================================================

    /**
     * 画贯穿时间轴的网格竖线（Blender {@code draw_parallel_lines} 的等价物）。
     *
     * <p>抽成共用方法是为了让**标尺带与通道区用同一组竖线**：
     * 若两处各算一次间距，边界处必然对不上（这是本项目反复踩过的坑）。
     *
     * @param alphaMul 透明度系数：标尺带用 1.0，通道区用更淡的值以免压住曲线
     * @return 画出的主线条数（供诊断）
     */
    private static void drawGridLines(ImDrawList dl, Timeline tl, double vs, double vSpan,
                                      double pxPerFrame, float tlX0, float tlX1,
                                      float yTop, float yBottom, float alphaMul) {
        float innerW = Math.max(1f, tlX1 - tlX0 - 1f);
        boolean useTimecode = pxPerFrame * Math.max(1, tl.fps()) >= 42f;
        int major = TimelineRuler.gridStepFrames(tl.fps(), innerW, (float) vSpan, useTimecode);
        boolean minor = TimelineRuler.shouldDrawMinorLines(innerW, (float) vSpan, major);
        java.util.function.DoubleUnaryOperator toX = f -> tlX0 + 1f + (f - vs) * pxPerFrame;

        int colMinor = withAlphaMul(TimelineRuler.shade(TimelineRuler.colGrid(), 22), alphaMul);
        int colMajor = withAlphaMul(TimelineRuler.shade(TimelineRuler.colGrid(), 8), alphaMul);
        // 密度上限：Blender view2d_draw.cc:206 的保护 —— 线太密等于画一片纯色且会闪烁
        int maxLines = Math.max(1, (int) ((tlX1 - tlX0) / 3f));

        int firstMajor = (int) Math.floor(vs / major) * major;
        int drawn = 0;
        if (minor && major > 1) {
            int minorStep = Math.max(1, major / 2);
            int firstMinor = (int) Math.floor(vs / minorStep) * minorStep;
            for (long f = firstMinor; f <= vs + vSpan + minorStep && drawn < maxLines;
                 f += minorStep) {
                if (f % major == 0) continue;
                float fx = (float) toX.applyAsDouble(f);
                if (fx < tlX0 || fx > tlX1) continue;
                dl.addLine(fx, yTop, fx, yBottom, colMinor, 1f);
                drawn++;
            }
        }
        for (long f = firstMajor; f <= vs + vSpan + major && drawn < maxLines; f += major) {
            float fx = (float) toX.applyAsDouble(f);
            if (fx < tlX0 || fx > tlX1) continue;
            dl.addLine(fx, yTop, fx, yBottom, colMajor, 1f);
            drawn++;
        }
    }

    /** 按系数调整 alpha（用于把网格线在通道区画得更淡）。 */
    private static int withAlphaMul(int argb, float mul) {
        float a = ((argb >>> 24) & 0xFF) / 255f;
        return TimelineRuler.withAlpha(argb, a * mul);
    }

    /**
     * 通道区：左栏列出被动画的属性，右栏画曲线与关键帧菱形。
     *
     * <h2>为什么不用 ImGui 表格</h2>
     * <p>表格会给内容加**自己的裁剪矩形与内边距**，于是"表格里画的按钮/文字"与
     * "表格外用 drawList 画的曲线"处在两套裁剪区里 —— 这正是曲线/菱形看不见的成因之一
     * （表格内部画的轨道会被表格裁掉；表格宽度又不等于我给的 208）。
     *
     * <p>现在两栏都用**显式矩形**手绘：左栏的行背景/文字/按钮、右栏的曲线/菱形，
     * 全部来自 {@link #axisX0}/{@link #axisX1}/{@link #axisTopY} 这三个人为设定的值。
     * 没有隐式裁剪、没有列宽假设，对齐由构造保证。
     */
    private static void renderChannelArea(Timeline tl) {
        AnimationData data = AnimationData.get();
        data.pruneEmptyChannels();      // 关键帧被删光的通道不该继续占一行

        // 轨道区顶部：在这里**实测**（不是推算，也不是在帧条里提前记录）——
        // 左右两栏都从这里开始，所以行与曲线天然对齐。
        axisTopY = ImGui.getCursorScreenPosY();

        List<AnimationData.ChannelKey> channels = data.allChannels();
        float winBottom = ImGui.getWindowPosY() + ImGui.getWindowHeight();
        // 给底部状态栏**预留**空间：否则通道多时曲线会画到状态栏文字上（实测重叠）。
        float footerH = ImGui.getTextLineHeight() + ImGui.getStyle().getItemSpacingY() + 6f;
        float listBottom = Math.min(winBottom - footerH,
            axisTopY + Math.max(CHANNEL_ROW_H, channels.size() * CHANNEL_ROW_H));
        if (listBottom < axisTopY + CHANNEL_ROW_H) listBottom = axisTopY + CHANNEL_ROW_H;
        float laneX1 = axisX1;
        float rowH = CHANNEL_ROW_H;

        ImDrawList dl = ImGui.getWindowDrawList();
        int colRowBg = TimelineRuler.shade(TimelineRuler.colScrubBg(), -18);
        int colRowBgAlt = TimelineRuler.shade(TimelineRuler.colScrubBg(), -26);
        int colSep = TimelineRuler.shade(TimelineRuler.colGrid(), 10);

        // 面板分割线（面板右边缘 = 轴起点，因此这条线就是"帧 1 所在的位置"）
        dl.addLine(axisX0, axisTopY, axisX0, listBottom, colSep, 1f);

        if (channels.isEmpty()) {
            dl.addText(axisX0 - CHANNEL_LIST_W + 6f, axisTopY + 4f, TimelineRuler.colText(),
                I18n.get("graph_editor.timeline.no_channels"));
            renderAddChannelButton(axisX0 - CHANNEL_LIST_W + 6f, axisTopY + CHANNEL_ROW_H * 0.6f, tl);
            return;
        }

        float y = axisTopY;
        // ---- 按钮：从右往左**测量后排布**（不再手算偏移）----
        // 初版用固定偏移（bx、bx+24、bx+48）定位三个按钮，而属性名用的是另一个宽度 ——
        // 两套数值必然打架，实测 `<` 压在 "scale_val" 上。
        // 正确做法：先量出三个按钮各自的实际宽度，从面板右边缘往里排；
        // 属性名的可用宽度 = 剩余空间（并据此截断），几何上不可能重叠。
        float btnH = ImGui.getFrameHeight();
        float btnPad = 4f;
        String[] btnLabels = { "<##pk", ">##nk", "x##rm" };
        float[] btnW = new float[btnLabels.length];
        float btnTotal = 0f;
        for (int i = 0; i < btnLabels.length; i++) {
            float tw = ImGui.calcTextSizeX(btnLabels[i].replaceAll("##.*", ""));
            btnW[i] = tw + ImGui.getStyle().getFramePaddingX() * 2f;
            btnTotal += btnW[i] + btnPad;
        }
        float btnX0 = axisX0 - btnPad - btnTotal;          // 按钮区左边界
        float labelAvail = Math.max(20f, btnX0 - (axisX0 - CHANNEL_LIST_W) - 8f);
        float labelX = axisX0 - CHANNEL_LIST_W + 6f;
        // 名称解析走**注册的钩子**（AnimationData.displayName）：时间轴不认识"节点"，
        // 也不 import 节点图的任何类型。节点编辑器初始化时注册自己的解析规则；
        // 将来的舞台系统注册它自己的（相机 / 灯光 / 场景状态）。

        for (int idx = 0; idx < channels.size(); idx++) {
            AnimationData.ChannelKey ck = channels.get(idx);
            AnimationChannel c = data.channel(ck.nodeId(), ck.propKey());
            if (c == null || c.isEmpty()) continue;

            // 行背景（交替色，便于横向对齐到右栏曲线）
            dl.addRectFilled(axisX0 - CHANNEL_LIST_W, y, axisX0, y + rowH,
                (idx % 2 == 0) ? colRowBg : colRowBgAlt);

            // 显示名：由注册的解析器给出（节点图 → "Perlin 噪声 · scale_val"）。
            String name = AnimationData.displayName(ck.nodeId(), ck.propKey());
            float textY = y + (rowH - ImGui.getTextLineHeight()) / 2f;
            dl.addText(labelX, textY, TimelineRuler.colText(),
                ellipsize(name, labelAvail));

            // 操作按钮：逐个按实测宽度推进
            float bx = btnX0;
            float by = y + (rowH - btnH) / 2f;
            ImGui.pushID("ch" + ck.nodeId() + "_" + ck.propKey());
            ImGui.setCursorScreenPos(bx, by);
            if (ImGui.smallButton(btnLabels[0])) {
                double t = previousKeyFrame(c, tl.frameFloat());
                if (!Double.isNaN(t)) tl.setFrame(t);
            }
            tooltip("graph_editor.timeline.prev_key_tip");
            bx += btnW[0] + btnPad;
            ImGui.setCursorScreenPos(bx, by);
            if (ImGui.smallButton(btnLabels[1])) {
                double t = nextKeyFrame(c, tl.frameFloat());
                if (!Double.isNaN(t)) tl.setFrame(t);
            }
            tooltip("graph_editor.timeline.next_key_tip");
            bx += btnW[1] + btnPad;
            ImGui.setCursorScreenPos(bx, by);
            if (ImGui.smallButton(btnLabels[2])) {
                data.removeChannel(ck.nodeId(), ck.propKey());
            }
            tooltip("graph_editor.timeline.remove_channel_tip");
            ImGui.popID();

            y += rowH;
        }

        // ---- 右栏：曲线与关键帧（在轴矩形内裁剪）----
        float laneTop = axisTopY;
        float laneBottom = Math.min(y, listBottom);
        if (laneBottom <= laneTop) laneBottom = laneTop + rowH;
        dl.pushClipRect(axisX0, laneTop, laneX1, laneBottom, true);
        // 网格竖线**延续到通道区**（与标尺同一组线，间距由同一方法算出）——
        // 这样标尺与曲线行在视觉上连成一体，而不是两条互不相关的横带。
        double vSpanL = tl.viewSpan();
        double pxPerFrameL = Math.max(1f, laneX1 - axisX0 - 1f) / vSpanL;
        drawGridLines(dl, tl, tl.viewStart(), vSpanL, pxPerFrameL,
            axisX0, laneX1, laneTop, laneBottom, 0.45f);
        drawKeyframeLanes(tl, data, channels, 0f, laneTop, laneBottom);
        dl.popClipRect();

        // **必须推进 ImGui 光标**：本函数全部用 drawList 手工绘制，光标始终停在入口位置。
        // 不推进的话，紧随其后的底部状态栏会画在轨道区上（实测重叠）。
        float cursorY = ImGui.getCursorScreenPosY();
        if (laneBottom > cursorY) {
            ImGui.dummy(1f, laneBottom - cursorY);
        }
    }

    /**
     * 画每个通道的**插值曲线**与关键帧菱形（曲线编辑器观感）。
     *
     * <h2>为什么不是"把菱形连成一条线"</h2>
     * <p>初版只画了一排菱形在行中线上，看不出属性怎么变。用户期望的是曲线编辑器：
     * **曲线本身**要被画出来 —— 纵向按该通道的**值域**映射，横向按帧。
     * 关键帧菱形落在曲线上（Blender 的 Graph Editor 就是这个语义）。
     *
     * <p>直接连接相邻关键帧点是不够的：{@code SMOOTH} 模式的中间形状、以及
     * {@code CONSTANT} 的阶跃，都必须按 {@link AnimationChannel#sample} 真实采样，
     * 否则画出来的形状与实际求值不一致（"看到的"与"算出来的"不符是最坏的一类 bug）。
     *
     * <h2>坐标</h2>
     * <p>横向用 {@link #axisX0}/{@link #axisX1}，纵向起点用 {@code topY}
     * —— 全部由调用方从 {@link #renderFrameStrip} 的实测值传来，
     * 本函数**不自己推算任何坐标**。
     */
    private static void drawKeyframeLanes(Timeline tl, AnimationData data,
                                          List<AnimationData.ChannelKey> channels,
                                          float scrollY, float topY, float bottomY) {
        ImDrawList dl = ImGui.getWindowDrawList();
        float lx0 = axisX0, lx1 = axisX1;
        if (lx1 <= lx0 + 10f) return;

        float laneY0 = topY;

        double vs = tl.viewStart();
        double vSpan = tl.viewSpan();
        double pxPerFrame = (lx1 - lx0) / vSpan;
        // 横向映射从 lx0 派生 —— 与刻度用的 innerX0 只差 1px（轴内边框），
        // 且与曲线、菱形、播放头**全部同源**，因此它们之间绝不会错位。
        java.util.function.DoubleUnaryOperator toX = f -> lx0 + 1f + (f - vs) * pxPerFrame;

        int colKey = TimelineRuler.colCurrentFrame();
        int colLine = TimelineRuler.shade(TimelineRuler.colGrid(), 10);
        int colCurve = TimelineRuler.shade(TimelineRuler.colCurrentFrame(), -18);
        int colGridLine = TimelineRuler.shade(TimelineRuler.colGrid(), 26);
        // 渐变带：上端=曲线色（略透明，避免盖住曲线），下端=同色压暗且更透明
        int colBandTop = TimelineRuler.withAlpha(
            TimelineRuler.shade(TimelineRuler.colCurrentFrame(), -6), 0.5f);
        int colBandBot = TimelineRuler.withAlpha(
            TimelineRuler.shade(TimelineRuler.colCurrentFrame(), -90), 0.10f);
        int colPlay = TimelineRuler.shade(TimelineRuler.colCurrentFrame(), -30);
        // 菱形描边：把当前帧色压暗，保证在浅/深色主题下都与曲线区分开
        int colKeyOutline = TimelineRuler.shade(TimelineRuler.colCurrentFrame(), -110);
        // 拖动中的关键帧高亮色（比常态更亮，给出抓取反馈）
        int colKeyHover = TimelineRuler.shade(TimelineRuler.colCurrentFrame(), 60);

        // 每行可用高度（扣除行间距）。纵向映射交给 LaneMapping，这里只需上下边界。
        final float rowPad = 3f;
        final float rowH = CHANNEL_ROW_H;

        float rowY = laneY0 - scrollY;
        for (AnimationData.ChannelKey ck : channels) {
            AnimationChannel c = data.channel(ck.nodeId(), ck.propKey());
            if (c == null || c.isEmpty()) continue;

            // 行背景 + 分隔线
            dl.addLine(lx0, rowY + rowH, lx1, rowY + rowH, colLine, 1f);

            // 值域 → 纵向映射（上下各留 rowPad）。抽成 LaneMapping 以便单测退化情形
            // （常量通道除零、值域倒退、NaN 值）。
            final float yTop = rowY + rowPad;
            final float yBot = rowY + rowH - rowPad;
            final com.morescript.tools.nodegraph.anim.LaneMapping map =
                com.morescript.tools.nodegraph.anim.LaneMapping.of(c, yTop, yBot);
            final double loF = map.lo();

            // 值域参考线（上下边界），让"当前值处在值域什么位置"可读
            dl.addLine(lx0, yTop, lx1, yTop, colGridLine, 1f);
            dl.addLine(lx0, yBot, lx1, yBot, colGridLine, 1f);

            // 曲线：按像素采样（不是只连关键帧点）——
            // 这样 CONSTANT 的阶跃与 SMOOTH 的中间形状都如实呈现，与求值结果一致。
            final AnimationChannel cc = c;
            int steps = (int) Math.max(2, Math.min(2048, (lx1 - lx0 - 1f)));
            float prevX = lx0 + 1f;
            float prevY = map.toY(cc.sample(vs, loF));   // 用真实首点，避免从 0 起画一条斜线

            // 关键帧之间的**渐变带**（Blender 观感：连线有厚度、带明暗过渡）。
            // 做法：把曲线与行底之间的区域用竖直渐变填成一条带 ——
            // 上端取曲线色，越往下越暗、越透明。
            // 分段宽度取 2px：再窄会浪费绘制调用，再宽会出现明显竖条纹。
            final float bandStep = 2f;
            int bandCount = (int) Math.max(1, Math.ceil((lx1 - lx0 - 1f) / bandStep));
            float bPrevX = lx0 + 1f;
            float bPrevY = prevY;
            for (int i = 1; i <= bandCount; i++) {
                float px = Math.min(lx1, lx0 + 1f + bandStep * i);
                if (px <= bPrevX) break;
                double frame = vs + (px - lx0 - 1f) / pxPerFrame;
                float py = map.toY(cc.sample(frame, loF));
                // 每个 2px 条带画成"上亮下暗"的竖直渐变四边形
                dl.addRectFilledMultiColor(
                    (int) bPrevX, (int) Math.min(bPrevY, py),
                    (int) px, (int) yBot,
                    colBandTop, colBandTop, colBandBot, colBandBot);
                bPrevX = px;
                bPrevY = py;
            }

            // 曲线本体：**加粗到 2.5px**（用户要求"关键帧之间绘制较粗的线"）
            for (int i = 1; i <= steps; i++) {
                float px = lx0 + 1f + (lx1 - lx0 - 1f) * i / steps;
                double frame = vs + (px - lx0 - 1f) / pxPerFrame;
                float py = map.toY(cc.sample(frame, loF));
                dl.addLine(prevX, prevY, px, py, colCurve, CURVE_THICKNESS);
                prevX = px;
                prevY = py;
            }

            // 关键帧菱形落在曲线上（带深色描边，保证在任何主题下都醒目）
            for (int i = 0; i < c.size(); i++) {
                AnimationChannel.Key key = c.keyAt(i);
                if (key == null) continue;
                float kx = (float) toX.applyAsDouble(key.frame);
                if (kx < lx0 - 8f || kx > lx1 + 8f) continue;
                float ky = map.toY(key.value);
                // 正在拖动的那个菱形高亮显示（给出"抓到了"的反馈）
                boolean isDragging = dragKeyChannel != null
                    && dragKeyChannel.equals(ck)
                    && Math.abs(key.frame - dragKeyFrame) <= KEY_SNAP;
                // addQuadFilled 的坐标参数是 int（与 addLine 的 float 重载不同），故显式取整。
                // 先画一圈深色描边菱形再填色：单色菱形在浅色主题上会与曲线糊在一起。
                int kxi = Math.round(kx), kyi = Math.round(ky);
                int r = Math.round(KEY_HALF) + (isDragging ? 1 : 0);
                int ro = r + 2;
                dl.addQuadFilled(kxi, kyi - ro, kxi + ro, kyi, kxi, kyi + ro, kxi - ro, kyi, colKeyOutline);
                dl.addQuadFilled(kxi, kyi - r, kxi + r, kyi, kxi, kyi + r, kxi - r, kyi,
                    isDragging ? colKeyHover : colKey);
            }

            rowY += rowH;
        }

        // 播放头竖线贯穿通道区（与帧条的播放头同一 x —— 两处都用 axisX0 派生，故必然对齐）
        float cx = (float) toX.applyAsDouble(tl.frameFloat());
        if (cx >= lx0 && cx <= lx1) {
            dl.addLine(cx, laneY0, cx, bottomY, colPlay, 2f);
        }

        // ---- 交互：拖动 / 右键删除 / Ctrl 切换关键帧 ----
        handleKeyframeInteraction(tl, data, channels, vs, pxPerFrame, lx0, laneY0, bottomY, rowH);
    }

    /**
     * 关键帧数据变化后的统一通知：失效求值缓存 + 重算预览。
     *
     * <p>抽成方法是因为有**四条**改关键帧的路径（打点、拖动、右键删除、Ctrl 切换），
     * 每条都必须走同样的后处理；漏一处就会出现"数据变了但画面没变"的假象。
     */
    private static void markAnimDirty() {
        // 走 TimelineHooks 广播，而不是直接调用节点编辑器 ——
        // 时间轴不知道、也不该知道消费者是谁（节点图 / 舞台系统 / …）。
        TimelineHooks.notifyFrameChanged(Timeline.get().frameFloat());
    }

    /** 关键帧"同帧"判定容差（帧）——与打点用的一致。 */
    private static final double KEY_SNAP = 0.02;

    /** 拖拽中：被拖动的通道 + 当前跟随的帧。 */
    private static AnimationData.ChannelKey dragKeyChannel = null;
    private static double dragKeyFrame = Double.NaN;
    /** 按下时该关键帧所在的帧（用于移动提交）。 */
    private static double dragKeyOrigin = Double.NaN;

    /**
     * 轨道区交互：拖动关键帧、右键删除、Ctrl+左键在鼠标帧处切换关键帧。
     *
     * <p><b>拖动的实现是"删除旧的 + 在新位置插入"</b>（{@link AnimationChannel#moveKey}），
     * 而不是直接改 {@code frame} 字段：后者会破坏按帧排序的不变量，而采样依赖排序。
     *
     * <p>提交时机是**鼠标释放**，拖动过程中只更新预览位置（{@link #dragKeyFrame}）——
     * 若在拖动中每次都真正移动，会因为"同帧去重"把被拖的关键帧吃掉
     * （移动到另一个关键帧上时两者合并，再拖走就找不到了）。
     */
    private static void handleKeyframeInteraction(Timeline tl, AnimationData data,
                                                  List<AnimationData.ChannelKey> channels,
                                                  double vs, double pxPerFrame,
                                                  float lx0, float laneY0, float bottomY,
                                                  float rowH) {
        float laneX1 = axisX1;
        boolean inLane = ImGui.getMousePosX() >= lx0 && ImGui.getMousePosX() <= laneX1
            && ImGui.getMousePosY() >= laneY0 && ImGui.getMousePosY() <= bottomY;
        // 命中半径：略大于菱形（视觉半径 6+描边 2），否则要精确点到中心才生效
        final float hitR = KEY_HALF + 4f;

        // 命中测试：找到鼠标下的 (通道, 关键帧)
        AnimationData.ChannelKey hitCh = null;
        double hitFrame = Double.NaN;
        if (inLane) {
            float my = ImGui.getMousePosY();
            float mx = ImGui.getMousePosX();
            float rowY = laneY0;
            for (AnimationData.ChannelKey ck : channels) {
                AnimationChannel c = data.channel(ck.nodeId(), ck.propKey());
                if (c == null || c.isEmpty()) { rowY += rowH; continue; }
                if (my >= rowY && my <= rowY + rowH) {
                    float bestDist = Float.MAX_VALUE;
                    for (int i = 0; i < c.size(); i++) {
                        AnimationChannel.Key k = c.keyAt(i);
                        if (k == null) continue;
                        float kx = (float) (lx0 + 1f + (k.frame - vs) * pxPerFrame);
                        float d = Math.abs(mx - kx);
                        if (d <= hitR && d < bestDist) { bestDist = d; hitCh = ck; hitFrame = k.frame; }
                    }
                }
                rowY += rowH;
            }
        }

        // 右键：删除鼠标下的关键帧（不弹菜单，删关键帧是高频操作）
        if (inLane && ImGui.isMouseClicked(1) && hitCh != null) {
            AnimationChannel c = data.channel(hitCh.nodeId(), hitCh.propKey());
            if (c != null && c.removeKeyNear(hitFrame, KEY_SNAP)) {
                if (c.isEmpty()) data.removeChannel(hitCh.nodeId(), hitCh.propKey());
                data.invalidateSnapshot();
                markAnimDirty();
            }
            return;
        }

        // Ctrl + 左键：在鼠标所在帧切换关键帧（值取当前动画值，即"在此处钉住"）
        if (inLane && hitCh == null && ImGui.getIO().getKeyCtrl()
                && ImGui.isMouseClicked(0)) {
            installKeyAtMouse(data, channels, vs, pxPerFrame, lx0, laneY0, rowH);
            return;
        }

        // 左键按下在有菱形的行上 → 开始拖动
        if (inLane && ImGui.isMouseClicked(0) && hitCh != null) {
            dragKeyChannel = hitCh;
            dragKeyOrigin = hitFrame;
            dragKeyFrame = hitFrame;
        }

        // 拖动中：更新预览帧
        if (dragKeyChannel != null && ImGui.isMouseDown(0)) {
            double f = vs + (ImGui.getMousePosX() - lx0 - 1f) / pxPerFrame;
            dragKeyFrame = tl.snapFrame(f);   // 走 frameStep 吸附（与拖动播放头一致）
        }

        // 释放：提交移动
        if (dragKeyChannel != null && !ImGui.isMouseDown(0)) {
            AnimationChannel c = data.channel(dragKeyChannel.nodeId(), dragKeyChannel.propKey());
            if (c != null && !Double.isNaN(dragKeyFrame)
                    && Math.abs(dragKeyFrame - dragKeyOrigin) > KEY_SNAP) {
                if (c.moveKey(dragKeyOrigin, dragKeyFrame, KEY_SNAP)) {
                    data.invalidateSnapshot();
                    markAnimDirty();
                }
            }
            dragKeyChannel = null;
            dragKeyOrigin = Double.NaN;
            dragKeyFrame = Double.NaN;
        }
    }

    /** 在鼠标所在帧、鼠标所在行插入关键帧（值 = 该帧的当前动画值）。 */
    private static void installKeyAtMouse(AnimationData data,
                                          List<AnimationData.ChannelKey> channels,
                                          double vs, double pxPerFrame, float lx0,
                                          float laneY0, float rowH) {
        float my = ImGui.getMousePosY();
        double frame = vs + (ImGui.getMousePosX() - lx0 - 1f) / pxPerFrame;
        frame = Math.rint(frame);
        float rowY = laneY0;
        for (AnimationData.ChannelKey ck : channels) {
            AnimationChannel c = data.channel(ck.nodeId(), ck.propKey());
            if (c == null || c.isEmpty()) { rowY += rowH; continue; }
            if (my >= rowY && my <= rowY + rowH) {
                double cur = c.sample(frame, 0.0);
                data.toggleKey(ck.nodeId(), ck.propKey(), frame, cur, KEY_SNAP);
                markAnimDirty();
                return;
            }
            rowY += rowH;
        }
    }

    /**
     * 按最大像素宽度截断文本（超出部分用省略号）。
     *
     * <p>为什么要截断而不是直接画：属性名长度不可控（用户/AI 生成的图里可能出现很长的键名），
     * 不截断就会压到右侧的按钮上。截断宽度由**实测**的可用空间给出，
     * 因此任何字体/缩放/语言下都不会重叠。
     */
    private static String ellipsize(String text, float maxW) {
        if (text == null || text.isEmpty()) return "";
        if (ImGui.calcTextSizeX(text) <= maxW) return text;
        final String dots = "\u2026";
        float dotsW = ImGui.calcTextSizeX(dots);
        if (dotsW > maxW) return "";
        for (int end = text.length() - 1; end > 0; end--) {
            String cut = text.substring(0, end);
            if (ImGui.calcTextSizeX(cut) + dotsW <= maxW) return cut + dots;
        }
        return dots;
    }

    /** 取给定帧之前最近的关键帧；没有返回 NaN。 */
    private static double previousKeyFrame(AnimationChannel c, double frame) {
        double best = Double.NaN;
        for (AnimationChannel.Key k : c.keys()) {
            if (k.frame < frame - 1e-6 && (Double.isNaN(best) || k.frame > best)) best = k.frame;
        }
        return best;
    }

    /** 取给定帧之后最近的关键帧；没有返回 NaN。 */
    private static double nextKeyFrame(AnimationChannel c, double frame) {
        double best = Double.NaN;
        for (AnimationChannel.Key k : c.keys()) {
            if (k.frame > frame + 1e-6 && (Double.isNaN(best) || k.frame < best)) best = k.frame;
        }
        return best;
    }

    /**
     * 底部状态栏：播放状态、当前帧、时间、帧率，**以及操作提示与视图状态**。
     *
     * <p>提示与视图状态原本单独占标尺下方一行；用户要求"移到最下方、和已暂停放一起"。
     * 现在全部并进这一条，标尺下方因此不再有额外的文字行。
     *
     * <p><b>钉在窗口底部用前景绘制列表画</b>，而不是走 ImGui 光标：
     * 通道区全部用 drawList 手工绘制，光标不随内容前进；
     * 若状态栏跟着光标走，它就会画在轨道上。钉底之后"会不会重叠"在结构上排除。
     *
     * <p>各段用 {@code |} 分隔并**按实测宽度**排布 —— 分隔符位置由文本宽度决定，
     * 不写死偏移（写死偏移正是前面反复出问题的原因）。
     */
    private static void renderFooter(Timeline tl) {
        String state = tl.isPlaying()
            ? (tl.isLoop() ? I18n.get("graph_editor.timeline.state_playing_loop")
                           : I18n.get("graph_editor.timeline.state_playing"))
            : I18n.get("graph_editor.timeline.state_paused");
        String main = I18n.get("graph_editor.timeline.status",
            state, tl.frameFloat(), tl.seconds(), tl.fps());
        String viewInfo = I18n.get("graph_editor.timeline.view_info",
            tl.viewStart(), tl.viewEnd(),
            (axisX1 - axisX0) / Math.max(1e-9, tl.viewSpan()),
            tl.isViewAutoFit() ? I18n.get("graph_editor.timeline.view_fit")
                               : I18n.get("graph_editor.timeline.view_manual"));
        String hint = I18n.get(lastStripHovered
            ? "graph_editor.timeline.hint" : "graph_editor.timeline.hint_idle");

        ImDrawList fg = ImGui.getWindowDrawList();
        float lineH = ImGui.getTextLineHeight();
        float padX = ImGui.getStyle().getWindowPaddingX();
        float padY = ImGui.getStyle().getWindowPaddingY();
        float rx0 = ImGui.getWindowPosX();
        float rx1 = rx0 + ImGui.getWindowSizeX();
        float ry1 = ImGui.getWindowPosY() + ImGui.getWindowSizeY();
        float ry0 = ry1 - lineH - padY - 2f;
        fg.addRectFilled(rx0, ry0 - 2f, rx1, ry1, TimelineRuler.shade(TimelineRuler.colScrubBg(), -22));
        fg.addLine(rx0 + padX, ry0 - 2f, rx1 - padX, ry0 - 2f,
            TimelineRuler.shade(TimelineRuler.colGrid(), 10), 1f);

        // 逐段按**实测宽度**推进；超出右边界则停止后续段（不换行、不重叠）
        final String sep = "  |  ";
        float sepW = ImGui.calcTextSizeX(sep);
        float x = rx0 + padX;
        float limit = rx1 - padX;
        int colText = TimelineRuler.colText();
        int colDim = TimelineRuler.shade(TimelineRuler.colText(), -30);
        String[] parts = { main, viewInfo, hint };
        int[] colors = { colText, colDim, colDim };
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p == null || p.isEmpty()) continue;
            float w = ImGui.calcTextSizeX(p);
            float need = (i == 0 ? 0f : sepW) + w;
            if (x + need > limit && i > 0) break;
            if (i > 0) {
                fg.addText(x, ry0, colDim, sep);
                x += sepW;
            }
            fg.addText(x, ry0, colors[i], p);
            x += w;
        }
    }

    /** 标尺是否被鼠标悬停（状态栏据此切换提示文案）。 */
    private static boolean lastStripHovered = false;

    private static void tooltip(String key) {
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get(key));
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static double clamp01(double v) {
        return v < 0.0 ? 0.0 : (v > 1.0 ? 1.0 : v);
    }
}
