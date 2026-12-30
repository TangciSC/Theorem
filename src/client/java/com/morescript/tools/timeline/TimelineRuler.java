package com.morescript.tools.timeline;

import com.morescript.i18n.I18n;

import imgui.moulberry92.ImDrawList;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.flag.ImGuiCol;
import imgui.moulberry92.ImVec4;

/**
 * 时间轴帧标尺：**Blender 实现的逐行翻译**（GPLv3 → GPLv3）。
 *
 * <h2>许可</h2>
 * <p>Blender 为 GPL v3（{@code COPYING}、README 的 License 段），MoreScript 亦为 GPL v3
 * （{@code LICENSE.txt}、{@code fabric.mod.json} 的 {@code "license": "GPL-3.0"}），
 * 两者兼容，故本文件是对以下 Blender 源码的**翻译**，保留其算法与常量：
 * <ul>
 *   <li>{@code editors/animation/time_scrub_ui.cc} —— 播放头几何与绘制</li>
 *   <li>{@code editors/animation/anim_draw.cc} —— 当前帧线、场景范围压暗、预览范围</li>
 *   <li>{@code editors/interface/view2d/view2d_draw.cc} —— 刻度步长与标签格式</li>
 *   <li>{@code editors/include/UI_view2d.hh:493} —— {@code UI_TIME_SCRUB_MARGIN_Y = 23 * UI_SCALE_FAC}</li>
 * </ul>
 *
 * <h2>与 Blender 的差异（必须说明）</h2>
 * <ol>
 *   <li><b>坐标系</b>：Blender 的 View2D 原点在左下、y 向上；ImGui 原点在左上、y 向下。
 *       因此所有 Blender 的 {@code ymin/ymax} 在此处**翻转**（标尺带在上方，播放头竖杆向下）。</li>
 *   <li><b>主题色</b>：Blender 用 {@code TH_CFRAME} / {@code TH_GRID} / {@code TH_BACK} /
 *       {@code TH_ANIM_PREVIEW_RANGE} / {@code TH_TIME_SCRUB_BACKGROUND}，宿主没有这套主题；
 *       这里映射到语义最接近的 {@code ImGuiCol}（见各调用点注释），因此会随宿主主题变化。</li>
 *   <li><b>着色</b>：Blender 的 {@code immUniformThemeColorShadeAlpha(color, shade, alpha)}
 *       在此用 {@link #shadeAlpha} 复刻同语义（shade 为 -255..255，alpha 为 -255..255）。</li>
 *   <li><b>比例因子</b>：Blender 的 {@code UI_SCALE_FAC} 在此取 1；尺寸改用 ImGui 的行高推导，
 *       以便跟随宿主的字体/缩放设置。</li>
 * </ol>
 */
public final class TimelineRuler {

    private TimelineRuler() {}

    // ==================================================================
    // 常量（Blender 原值）
    // ==================================================================

    /** {@code UI_view2d.hh:493}：{@code UI_TIME_SCRUB_MARGIN_Y = 23 * UI_SCALE_FAC}。 */
    public static final float SCRUB_MARGIN_Y = 23f;

    /** {@code time_scrub_ui.cc:114}：帧号盒最小宽度 {@code 24 * UI_SCALE_FAC}。 */
    private static final float BOX_MIN_WIDTH = 24f;

    /** {@code time_scrub_ui.cc:113}：盒内文字左右内边距 {@code 4 * UI_SCALE_FAC}。 */
    private static final float BOX_TEXT_PADDING = 4f;

    /** {@code time_scrub_ui.cc:116}：盒与标尺上下边的间距 {@code 2 * UI_SCALE_FAC}。
     *  <p>改为包级可见：TimelineWindow 需要用它与【刻度数字同带】对齐。 */
    static final float PLAYHEAD_BOX_MARGIN = 2f;

    /** {@code time_scrub_ui.cc:182}：盒圆角 {@code 4 * UI_SCALE_FAC}。 */
    private static final float BOX_CORNER_RADIUS = 4f;

    /** {@code time_scrub_ui.cc:140}：三角尖半宽 {@code 6 * UI_SCALE_FAC}。 */
    private static final float TIP_HALF_WIDTH = 6f;

    /** {@code time_scrub_ui.cc:66}：竖杆线宽，{@code DRAWCFRA_WIDE} 时 3.0，否则 2.0。 */
    private static final float STALK_WIDTH = 2f;

    /** {@code view2d_draw.cc:480}：标签额外内边距 {@code text_padding = 6}。 */
    private static final int LABEL_TEXT_PADDING = 6;

    /** {@code view2d_draw.cc:285}：次刻度出现条件为像素间距 &gt; {@code MIN_MAJOR_LINE_DISTANCE / 5}。 */
    private static final float MINOR_LINE_RATIO = 5f;

    /** 用户偏好「视图网格最小尺寸」的回退值（Blender 默认 8）。 */
    private static final float DEFAULT_V2D_MIN_GRIDSIZE = 8f;

    // ==================================================================
    // 刻度步长（view2d_draw.cc:50-137 的翻译）
    // ==================================================================

    /**
     * {@code get_divisor}：把 distance 做「只用 2/3/5 的质因数分解」。
     * **优先返回让结果为 2 的除数** —— 源码注释说明理由：动画师常用 2 帧节奏，
     * 那种间距的线必须显示出来。
     */
    private static int getDivisor(int distance) {
        final int[] divisors = { 2, 3, 5 };
        boolean[] noRemainder = new boolean[divisors.length];
        for (int i = 0; i < divisors.length; i++) {
            int d = divisors[i];
            int result = distance / d;
            boolean clean = result * d == distance;
            if (clean && result == 2) return d;
            noRemainder[i] = clean;
        }
        for (int i = 0; i < divisors.length; i++) {
            if (noRemainder[i]) return divisors[i];
        }
        return distance;
    }

    /**
     * {@code calculate_grid_step}：算出主刻度的**帧间距**（最小 1）。
     *
     * @param base         基准（Blender 传 fps；这样刻度天然按「秒」对齐）
     * @param pixelWidth   可用像素宽
     * @param viewWidth    视图覆盖的帧跨度
     * @param minDistance  两刻度之间的最小像素距离
     */
    public static int calculateGridStep(int base, float pixelWidth, float viewWidth, float minDistance) {
        if (viewWidth == 0f) return 1;
        float pixelsPerUnit = pixelWidth / viewWidth;
        int distance = Math.max(base, 1);
        if (pixelsPerUnit * distance > minDistance) {
            // 缩：逐步除以 2/3/5，直到再缩就低于阈值
            while (distance > 1) {
                int divisor = getDivisor(distance);
                int result = distance / divisor;
                if (pixelsPerUnit * result < minDistance) break;
                distance = result;
            }
        } else {
            // 放：每次翻倍（带上限，避免整数溢出导致死循环 —— 对应源码的 1<<30 保护）
            while (pixelsPerUnit * distance < minDistance && distance < (1 << 30)) {
                distance *= 2;
            }
        }
        return distance;
    }

    /**
     * {@code get_min_line_distance_x}：两刻度最小像素距离 =
     * {@code max(MIN_MAJOR_LINE_DISTANCE, 标签宽 + 6)}。
     * 即**标签不能重叠**决定了刻度密度。
     *
     * <p>宽度用近似估算（{@link #labelWidthEstimate}）而**不用** {@code ImGui.calcTextSizeX}：
     * 后者要求 ImGui 帧上下文，会把一个纯算法拖成"只能在游戏里跑"，
     * 从而无法单测 —— 实测这种依赖的代价是进程级崩溃（EXCEPTION_ACCESS_VIOLATION）。
     */
    public static float minLineDistance(int fps, boolean useTimecode) {
        return Math.max(DEFAULT_V2D_MIN_GRIDSIZE,
            labelWidthEstimate(fps, useTimecode) + LABEL_TEXT_PADDING);
    }

    /**
     * {@code frame_to_string}（view2d_draw.cc:442-459）：按步长决定小数位。
     * <pre>
     *   step &gt;= 1.0  → "%d"
     *   step &gt;= 0.5  → "%.1f"
     *   step &gt;= 0.01 → "%.2f"
     *   else          → "%.3f"
     * </pre>
     */
    public static String frameToString(double frame, double step) {
        if (step >= 1.0) return String.valueOf((int) frame);
        if (step >= 0.5) return String.format(java.util.Locale.ROOT, "%.1f", frame);
        if (step >= 0.01) return String.format(java.util.Locale.ROOT, "%.2f", frame);
        return String.format(java.util.Locale.ROOT, "%.3f", frame);
    }

    // ==================================================================
    // 时间码标签（MM:SS/F）
    //
    // Blender 也支持秒显示（`display_seconds` → 见 time_scrub_ui.cc:68-76 与
    // view2d_draw.cc:422-436 的 frame_to_time_string），但格式由用户偏好 timecode_style 决定。
    // 这里采用剪辑软件通用的 MM:SS/FF：它同时给出"秒"与"秒内第几帧"两个层次，
    // 长跨度下可读性最好 —— 这正是初版"裸帧号挤成一团"问题的正解。
    // ==================================================================

    /** 帧 → 时间码 {@code MM:SS/F}（F 为秒内帧号 0..fps-1）。负数与非法输入按 0 处理。 */
    public static String frameToTimecode(double frame, int fps) {
        if (!Double.isFinite(frame) || frame < 0.0) frame = 0.0;
        int f = fps <= 0 ? 1 : fps;
        long total = (long) Math.floor(frame);
        long m = total / (f * 60L);
        long s = (total / f) % 60L;
        long rem = total % f;
        return String.format(java.util.Locale.ROOT, "%02d:%02d/%d", m, s, rem);
    }

    /**
     * 时间码文本的近似宽度（供"标签不重叠"的刻度密度计算）。
     *
     * <p>刻意**不调用** {@code ImGui.calcTextSizeX}：那需要 ImGui 帧上下文，
     * 会让刻度密度算法无法独立单测。等宽近似对密度判断已足够。
     */
    private static float timecodeTextWidth(int fps) {
        String sample = frameToTimecode(fps * 3661.0, fps);   // 1 小时 1 分 1 秒，取最长形态
        return sample.length() * 6.2f;
    }

    /**
     * 按当前刻度密度决定标签形态：足够宽松时用时间码，否则退回纯帧号。
     *
     * <p>即"不是把所有帧号都画出来，而是让**密度**决定显示什么" ——
     * Blender 的 {@code get_min_line_distance_x} 也是这个思路（标签宽度决定刻度密度）。
     */
    public static String formatGridLabel(double frame, int step, int fps) {
        if (step >= Math.max(1, fps)) return frameToTimecode(frame, fps);   // 步长 ≥1 秒 → 时间码
        return frameToString(frame, step);
    }

    /**
     * 供刻度密度使用的"最宽标签"文本。{@code useTimecode} 为真时用时间码形态。
     */
    public static String widestLabelSample(int fps, boolean useTimecode) {
        return useTimecode ? frameToTimecode(fps * 3661.0, fps)
                           : String.valueOf(999999);
    }

    /** 时间码形态下的近似标签宽度（像素）。 */
    public static float labelWidthEstimate(int fps, boolean useTimecode) {
        return useTimecode ? timecodeTextWidth(fps) : 6f * 6.2f;
    }

    // ==================================================================
    // 颜色（复刻 immUniformThemeColorShade / ShadeAlpha）
    // ==================================================================

    /**
     * 翻译 {@code immUniformThemeColorShade(color, shade)}：把颜色朝黑/白偏移。
     *
     * @param shade -255..255；负值变暗、正值变亮（Blender 语义）
     */
    public static int shade(int argb, int shade) {
        float[] c = unpack(argb);
        float f = 1f + shade / 255f;
        c[0] *= f; c[1] *= f; c[2] *= f;
        return pack(clamp01(c[0]), clamp01(c[1]), clamp01(c[2]), c[3]);
    }

    /**
     * 翻译 {@code immUniformThemeColorShadeAlpha(color, shade, alpha)}：
     * shade 同上；alpha 为 -255..255，直接加到原 alpha 上。
     */
    public static int shadeAlpha(int argb, int shade, int alpha) {
        float[] c = unpack(argb);
        float f = 1f + shade / 255f;
        c[0] *= f; c[1] *= f; c[2] *= f;
        c[3] += alpha / 255f;
        return pack(clamp01(c[0]), clamp01(c[1]), clamp01(c[2]), clamp01(c[3]));
    }

    /** 直接改 alpha（0..1）。 */
    public static int withAlpha(int argb, float alpha) {
        float[] c = unpack(argb);
        return pack(c[0], c[1], c[2], clamp01(alpha));
    }

    /** IM_COL32（0xAABBGGRR）→ [r,g,b,a]（各 0..1）。 */
    private static float[] unpack(int argb) {
        return new float[]{
            (argb & 0xFF) / 255f,
            ((argb >>> 8) & 0xFF) / 255f,
            ((argb >>> 16) & 0xFF) / 255f,
            ((argb >>> 24) & 0xFF) / 255f,
        };
    }

    private static int pack(float r, float g, float b, float a) {
        int ai = Math.round(a * 255f), ri = Math.round(r * 255f),
            gi = Math.round(g * 255f), bi = Math.round(b * 255f);
        return (ai << 24) | (bi << 16) | (gi << 8) | ri;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    // ==================================================================
    // 主题色映射
    // ==================================================================

    /** {@code TH_CFRAME}（Blender 默认浅绿）→ 宿主主题的滑块抓取色（最强调的可交互色）。 */
    static int colCurrentFrame() {
        return ThemeBridge.of(ImGuiCol.SliderGrab);
    }

    /** {@code TH_BACK} → 窗口底色。 */
    static int colBack() {
        return ThemeBridge.of(ImGuiCol.WindowBg);
    }

    /** {@code TH_TEXT_HI} → 主文字色。 */
    static int colTextHi() {
        return ThemeBridge.of(ImGuiCol.Text);
    }

    /** {@code TH_TEXT} → 次要文字色。 */
    static int colText() {
        return ThemeBridge.of(ImGuiCol.TextDisabled);
    }

    /** {@code TH_GRID} → 边框色（刻度用）。 */
    static int colGrid() {
        return ThemeBridge.of(ImGuiCol.Border);
    }

    /** {@code TH_TIME_SCRUB_BACKGROUND} → 帧底色（比窗口底略亮一档，与 Blender 的层次一致）。 */
    static int colScrubBg() {
        return ThemeBridge.of(ImGuiCol.FrameBg);
    }

    /** {@code TH_ANIM_PREVIEW_RANGE} → 标题/强调底色（播放范围用）。 */
    static int colPreviewRange() {
        return ThemeBridge.of(ImGuiCol.Header);
    }

    // ==================================================================
    // 绘制
    // ==================================================================

    /**
     * 绘制当前帧竖杆（{@code ANIM_draw_cfra}，{@code anim_draw.cc:59-81} 的翻译。
     *
     * <p>Blender 画一条贯穿视图的线（一端伸到视图下方 500 单位，注释自陈"XXX arbitrary... 
     * want it go to bottom"）。这里照此让竖杆贯穿整个标尺带，并在标尺下方继续延伸到帧条底部。
     *
     * @param x       播放头所在的屏幕 X
     * @param top     竖杆顶端（标尺带顶）
     * @param bottom  竖杆底端
     */
    static void drawCurrentFrameStalk(ImDrawList dl, float x, float top, float bottom) {
        dl.addLine(x, top, x, bottom, colCurrentFrame(), STALK_WIDTH);
    }

    /**
     * 绘制场景范围之外的压暗区（{@code ANIM_draw_framerange}，{@code anim_draw.cc:175-210}）。
     *
     * <p>Blender 用 {@code immUniformThemeColorShadeAlpha(TH_BACK, -25, -100)}：
     * 底色变暗 25/255 且 alpha 降 100/255。这里逐字复刻。
     *
     * @return 场景起止帧对应的屏幕 X（供随后画那两条细线用）；顺序为 {minX, maxX}
     */
    static float[] drawOutOfRangeCurtains(ImDrawList dl, float x0, float x1,
                                          float sfraX, float efraX,
                                          float top, float bottom) {
        int col = shadeAlpha(colBack(), -25, -100);
        if (sfraX > efraX) { float t = sfraX; sfraX = efraX; efraX = t; }
        if (sfraX > x0) dl.addRectFilled(x0, top, sfraX, bottom, col);
        if (efraX < x1) dl.addRectFilled(efraX, top, x1, bottom, col);
        return new float[]{ sfraX, efraX };
    }

    /**
     * 绘制场景起止的两条细线（{@code anim_draw.cc:196-205}）：
     * {@code immUniformThemeColorShade(TH_BACK, -60)}。
     */
    static void drawSceneRangeLines(ImDrawList dl, float sfraX, float efraX, float top, float bottom) {
        int col = shade(colBack(), -60);
        dl.addLine(sfraX, top, sfraX, bottom, col, 1f);
        dl.addLine(efraX, top, efraX, bottom, col, 1f);
    }

    /**
     * 绘制预览（播放）范围的两侧"幕布"（{@code ANIM_draw_previewrange}，{@code anim_draw.cc:87-116}）。
     *
     * <p>源码行为：若两个幕布不重叠（{@code psfra < pefra + end_frame_width}），
     * 画左右两块；否则整块压暗。{@code end_frame_width} 在此为 0（无"结束帧宽"概念）。
     */
    static void drawPreviewRangeCurtains(ImDrawList dl, float x0, float x1,
                                         float psfraX, float pefraX, float top, float bottom) {
        int col = shadeAlpha(colPreviewRange(), -25, -30);
        if (psfraX < pefraX) {
            if (psfraX > x0) dl.addRectFilled(x0, top, psfraX, bottom, col);
            if (pefraX < x1) dl.addRectFilled(pefraX, top, x1, bottom, col);
        } else {
            dl.addRectFilled(x0, top, x1, bottom, col);
        }
    }

    /**
     * 绘制播放头（{@code time_scrub_ui.cc:145-222} 的翻译）：竖杆 + 三角尖 + 帧号盒。
     *
     * <h2>关键：只夹取**盒子**，绝不移动播放头</h2>
     * <p>初版对播放头本身的 x 做夹取（{@code cx = max(tlX0+boxW/2, min(cx, tlX1-boxW/2))}），
     * 于是当播放头靠近边界时，**竖杆、三角尖、时刻码整组被推离真实位置**（实测偏了约 40px），
     * 而下方轨道的播放头用自己的映射算出真实位置 —— 两者必然对不上。
     * 这个 bug 伪装成"对齐问题"，掩盖了真正的原因。
     *
     * <p>正确做法（也是 Blender 的做法）：**竖杆与三角尖永远画在真实帧位置**，
     * 只有帧号盒在贴边时贴住边界（{@code time_scrub_ui.cc} 让盒子随 View2D 自然滚动，
     * 这里用夹取达到同样效果，但只作用于盒子）。
     *
     * @param frameText 要显示的帧号/时间码文本
     * @param boxTop    帧号盒顶（即标尺带内的垂直居中位置）
     * @param stalkTop  竖杆顶（与盒底相接）
     * @param stalkBottom 竖杆底
     * @param boundLo   标尺带左边界（盒子夹取下限）
     * @param boundHi   标尺带右边界（盒子夹取上限）
     */
    static void drawPlayhead(ImDrawList dl, float frameX, String frameText,
                             float boxTop, float stalkTop, float stalkBottom,
                             float boundLo, float boundHi) {
        final int fg = colCurrentFrame();
        final int textHi = colTextHi();

        // 竖杆与三角尖：**真实帧位置**，不做任何夹取
        dl.addLine(frameX, stalkTop, frameX, stalkBottom, fg, STALK_WIDTH);
        float tipTop = stalkTop;
        float tipBottom = stalkTop + TIP_HALF_WIDTH + 2f;
        dl.addTriangleFilled(frameX - TIP_HALF_WIDTH, tipTop, frameX + TIP_HALF_WIDTH, tipTop,
            frameX, tipBottom, fg);

        // 帧号盒：只有它允许夹取（贴边时贴住边界，指针对准真实帧位置）
        float textW = ImGui.calcTextSizeX(frameText);
        float boxW = Math.max(textW + 2f * BOX_TEXT_PADDING, BOX_MIN_WIDTH);
        float boxCX = frameX;
        float lo = boundLo + boxW / 2f;
        float hi = boundHi - boxW / 2f;
        if (hi >= lo) boxCX = Math.max(lo, Math.min(boxCX, hi));   // 区间过窄时不夹取，避免反向
        float bx0 = boxCX - boxW / 2f;
        float bx1 = boxCX + boxW / 2f + 1f;   // 源码的 +1.0f
        float by0 = boxTop;
        float by1 = boxTop + ImGui.getTextLineHeight() + 2f * PLAYHEAD_BOX_MARGIN;
        dl.addRectFilled(bx0, by0, bx1, by1, fg, BOX_CORNER_RADIUS);
        dl.addText(boxCX - textW / 2f, by0 + PLAYHEAD_BOX_MARGIN, textHi, frameText);
    }

    /** 兼容入口：不夹取（盒子也跟随真实位置）。 */
    static void drawPlayhead(ImDrawList dl, float frameX, String frameText,
                             float boxTop, float stalkTop, float stalkBottom) {
        drawPlayhead(dl, frameX, frameText, boxTop, stalkTop, stalkBottom,
            frameX - 1e6f, frameX + 1e6f);
    }

    /**
     * 计算主刻度间距（帧），对应 {@code view2d_grid_resolution_x}（{@code view2d_draw.cc:510-516}）：
     * base 取 fps，故刻度天然按整秒对齐。
     *
     * <p>纯算法、不依赖 ImGui 上下文，可独立单测。
     *
     * @param useTimecode 标签是否为时间码形态（决定标签宽度估算）
     */
    public static int gridStepFrames(int fps, float pixelWidth, float frameSpan, boolean useTimecode) {
        float minDist = minLineDistance(fps, useTimecode);
        return calculateGridStep(Math.max(1, fps), pixelWidth, frameSpan, minDist);
    }

    /**
     * 次刻度是否应绘制（{@code view2d_draw.cc:285}）：
     * {@code (pixelWidth / viewWidth) * (majorDistance / divisor) > MIN_MAJOR_LINE_DISTANCE / 5}，
     * 其中 divisor 为 2（Blender 取 {@code get_divisor(major_distance)} 的首选）。
     */
    public static boolean shouldDrawMinorLines(float pixelWidth, float frameSpan, int majorDistance) {
        if (frameSpan == 0f || majorDistance <= 1) return false;
        float pxPerUnit = pixelWidth / frameSpan;
        float minDist = DEFAULT_V2D_MIN_GRIDSIZE;
        return pxPerUnit * (majorDistance / 2f) > minDist / MINOR_LINE_RATIO;
    }

    /** 帧号盒宽度（供外部预留空间）。 */
    static float boxWidth(String frameText) {
        return Math.max(ImGui.calcTextSizeX(frameText) + 2f * BOX_TEXT_PADDING, BOX_MIN_WIDTH);
    }

    /**
     * 播放头（帧号盒 + 三角尖）所占的垂直高度。
     *
     * <p>对外暴露是为了让**刻度数字与帧号盒共用同一条带**：
     * Blender 的 {@code scrub_region_rect}（23px）同时用于居中文字与放帧号盒，
     * 即"同一行，盒子盖住数字"。调用方用本方法算出带高，两者便自然对齐。
     */
    public static float playheadBandHeight(float textLineHeight) {
        return 2f * PLAYHEAD_BOX_MARGIN + textLineHeight + TIP_HALF_WIDTH + 2f;
    }

    /** 帧号盒的垂直偏移（相对带顶）：盒高的一半居中后，盒顶的位置。 */
    public static float playheadBoxTop(float bandTop) {
        return bandTop + PLAYHEAD_BOX_MARGIN;
    }

    /** 把 {@code ImGuiCol} 取色转成打包色（薄封装，便于替换主题来源）。 */
    private static final class ThemeBridge {
        static int of(int col) {
            // 直接内联 ThemeColors 的取色逻辑，避免额外的类依赖链
            ImVec4 c = ImGui.getStyle().getColor(col);
            if (c == null) return 0xFFFFFFFF;
            return ImGui.colorConvertFloat4ToU32(c.x, c.y, c.z, c.w);
        }
    }
}
