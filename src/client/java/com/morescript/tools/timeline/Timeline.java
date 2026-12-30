package com.morescript.tools.timeline;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 场景时间轴：**唯一真实时间源**（对应 Blender 的 {@code Scene.r}）。
 *
 * <h2>为什么要有它，以及它与"仿真"的区别</h2>
 * <p>本类模仿 Blender 的时间轴模型（已核对源码，见下），核心特征是：
 * <b>时间是用户可以任意拖动的自变量，节点图只是被动读取</b>。
 * 因此结果必须是**确定性**的 —— 拖到第 50 帧，立刻就是第 50 帧的样子；
 * 拉到第 10 帧再拉回第 50 帧，必须得到完全相同的结果。
 * 这要求时间轴上**没有累积状态、没有 tick 循环、没有随机**。
 *
 * <p>这与"元胞自动机仿真"是两件事：仿真必须从第 0 帧跑到第 50 帧才能到那里，
 * 且不可回退。时间轴不是仿真器。
 *
 * <h2>Blender 对照（源码位置）</h2>
 * <table>
 *   <tr><th>本类</th><th>Blender</th></tr>
 *   <tr><td>{@link #currentFrame()} / {@link #subframe()}</td>
 *       <td>{@code Scene.r.cfra} + {@code Scene.r.subframe}（{@code DNA_scene_types.h:857-859}）</td></tr>
 *   <tr><td>{@link #startFrame()} / {@link #endFrame()}</td>
 *       <td>{@code Scene.r.sfra} / {@code efra}（场景范围）</td></tr>
 *   <tr><td>{@link #playStart()} / {@link #playEnd()}</td>
 *       <td>{@code Scene.r.psfra} / {@code pefra}（**播放**范围，可与场景范围不同）</td></tr>
 *   <tr><td>{@link #frameStep()}</td><td>{@code Scene.r.frame_step}</td></tr>
 *   <tr><td>{@link #frameFloat()}</td>
 *       <td>{@code BKE_scene_frame_get()} = {@code cfra + subframe}（{@code blenkernel/intern/scene.cc:2605}）</td></tr>
 *   <tr><td>{@link #seconds()}</td>
 *       <td>{@code BKE_scene_ctime_get()}（帧 → 秒，基于 fps）</td></tr>
 *   <tr><td>{@link #setFrame(double)}</td>
 *       <td>{@code BKE_scene_frame_set()}：{@code modf} 拆出子帧（{@code scene.cc:2610}）</td></tr>
 * </table>
 *
 * <h2>线程</h2>
 * <p>帧状态是 volatile 标量，求值期（含并行元素循环）只读、播放推进单线程写。
 * **不得在求值过程中调用 setFrame/advance**。
 */
public final class Timeline {

    /** 全进程唯一实例。写成单例是为了让"唯一时间源"在类型层面可见。 */
    private static final Timeline INSTANCE = new Timeline();

    public static Timeline get() {
        return INSTANCE;
    }

    // ==================================================================
    // 状态（对应 Scene.r）
    // ==================================================================

    /** 当前帧（整数部分）。 */
    private volatile int cfra = 1;
    /** 子帧偏移 [0,1)。拖动播放头时的亚帧精度，对应 Blender 的 subframe。 */
    private volatile float subframe = 0f;

    /** 场景范围起止（sfra/efra）。 */
    private volatile int sfra = 1;
    private volatile int efra = 250;

    /** 播放范围（psfra/pefra）。0 表示"未单独设置，跟随场景范围"。 */
    private volatile int psfra = 0;
    private volatile int pefra = 0;

    /** 播放步长（frame_step）。 */
    private volatile int frameStep = 1;

    /** 帧率，影响 seconds() 与 UI 显示。 */
    private volatile int fps = 24;

    /** 是否正在播放。 */
    private volatile boolean playing = false;

    /** 播放是否循环。 */
    private volatile boolean loop = true;

    // ==================================================================
    // 播放范围解析
    // ==================================================================

    /** 播放起点解析值：{@code psfra == 0} 时回退场景起点。 */
    public int resolvedPlayStart() {
        int v = psfra;
        return v == 0 ? sfra : v;
    }

    /** 播放终点解析值：{@code pefra == 0} 时回退场景终点。 */
    public int resolvedPlayEnd() {
        int v = pefra;
        return v == 0 ? efra : v;
    }

    // ==================================================================
    // 读取
    // ==================================================================

    public int currentFrame() { return cfra; }
    public float subframe() { return subframe; }
    public int startFrame() { return sfra; }
    public int endFrame() { return efra; }
    public int playStart() { return psfra; }
    public int playEnd() { return pefra; }
    public int frameStep() { return frameStep; }
    public int fps() { return fps; }
    public boolean isPlaying() { return playing; }
    public boolean isLoop() { return loop; }

    /**
     * 浮点帧（整数帧 + 子帧），对应 {@code BKE_scene_frame_get()}。
     * 这是节点图应当消费的"时间"。
     */
    public double frameFloat() {
        return (double) cfra + (double) subframe;
    }

    /**
     * 秒数（基于 fps）。负数/零 fps 会被夹到 1，避免除零。
     */
    public double seconds() {
        int f = fps <= 0 ? 1 : fps;
        return frameFloat() / (double) f;
    }

    /**
     * 场景范围内的归一化位置 [0,1]。
     * 起止重合时返回 0（而不是除零）。
     */
    public double normalized() {
        int s = sfra, e = efra;
        if (e <= s) return 0.0;
        double t = (frameFloat() - s) / (double) (e - s);
        return t < 0.0 ? 0.0 : (t > 1.0 ? 1.0 : t);
    }

    // ==================================================================
    // 可见帧范围（对应 Blender 的 View2D.cur）
    //
    // ⚠️ 这是初版最大的结构性遗漏：把「可见范围」与「场景范围」合成了一个，
    //    于是 250 帧被硬压进一屏 —— 刻度挤成一团、标签重复、无法缩放查看局部。
    //    Blender 里 `v2d->cur` 是独立的可见区间，支持缩放/平移；
    //    场景范围 sfra/efra 只是被绘制出来的两根参考线。
    // ==================================================================

    /** 可见范围起点（帧）。 */
    private volatile double viewStart = 1.0;
    /** 可见范围终点（帧）。 */
    private volatile double viewEnd = 250.0;
    /** 是否处于"自动适配场景范围"状态：手动缩放/平移后置 false。 */
    private volatile boolean viewAutoFit = true;

    /** 可见范围起点。 */
    public double viewStart() { return viewStart; }

    /** 可见范围终点。 */
    public double viewEnd() { return viewEnd; }

    /** 可见范围跨度（帧），至少 1。 */
    public double viewSpan() {
        double d = viewEnd - viewStart;
        return d < 1.0 ? 1.0 : d;
    }

    /** 每帧对应多少像素（供刻度密度与命中判定使用）。 */
    public double pixelsPerFrame(float pixelWidth) {
        return pixelWidth / viewSpan();
    }

    /** 是否处于自动适配状态。 */
    public boolean isViewAutoFit() { return viewAutoFit; }

    /**
     * 以某帧为锚点缩放可见范围。
     *
     * <p>锚点帧在缩放前后保持在同一屏幕位置 —— 这是滚轮缩放手感的关键
     * （对应 Blender {@code view2d_zoom} 的"保持鼠标下方内容不动"）。
     *
     * @param factor    &gt;1 放大（可见范围变窄），&lt;1 缩小
     * @param anchorFrame 锚点帧（通常是鼠标下的帧）
     */
    public void zoomView(double factor, double anchorFrame) {
        if (!Double.isFinite(factor) || factor <= 0.0) return;
        if (!Double.isFinite(anchorFrame)) return;
        viewAutoFit = false;
        double span = viewSpan();
        // 最小可见跨度：0.5 帧（再细就没有意义了）；最大 1e6 帧
        double newSpan = Math.max(0.5, Math.min(1_000_000.0, span / factor));
        double t = span > 0 ? (anchorFrame - viewStart) / span : 0.5;
        t = t < 0.0 ? 0.0 : (t > 1.0 ? 1.0 : t);
        viewStart = anchorFrame - t * newSpan;
        viewEnd = viewStart + newSpan;
        notifyFrameChanged();
    }

    /** 按帧平移可见范围。 */
    public void panView(double deltaFrames) {
        if (!Double.isFinite(deltaFrames) || deltaFrames == 0.0) return;
        viewAutoFit = false;
        viewStart += deltaFrames;
        viewEnd += deltaFrames;
        notifyFrameChanged();
    }

    /** 适配场景范围到可见范围（对应 Blender 的 View All）。 */
    public void fitViewToScene() {
        viewStart = sfra;
        viewEnd = Math.max(sfra + 1, efra);
        viewAutoFit = true;
        notifyFrameChanged();
    }

    /** 直接设置可见范围（供极端的程序化场景；非法输入被忽略）。 */
    public void setViewRange(double start, double end) {
        if (!Double.isFinite(start) || !Double.isFinite(end)) return;
        if (end - start < 0.5) end = start + 0.5;
        viewAutoFit = false;
        viewStart = start;
        viewEnd = end;
        notifyFrameChanged();
    }

    /**
     * 可见范围跟随场景范围（仅在自动适配状态下生效）。
     * 由 {@link #setRange} 调用，使"改场景范围"时视图自动跟上。
     */
    private void syncViewIfAutoFit() {
        if (viewAutoFit) {
            viewStart = sfra;
            viewEnd = Math.max(sfra + 1, efra);
        }
    }

    // ==================================================================
    // 写入
    // ==================================================================

    /**
     * 把任意帧吸附到 {@link #frameStep} 的整数倍（拖动定位用）。
     *
     * <p><b>为什么需要</b>：初版在拖动处硬编码了"按 0.25 帧取整"，
     * 于是用户怎么拖都只能拿到 44.25 / 44.5 这类非整帧，`frameStep` 设了等于没设。
     * 那是我的实现错误 —— 步长既然是个显式设置，吸附就必须走它。
     *
     * <p><b>结果一定是整数帧</b>：{@link #setFrameStep} 把步长夹在 {@code [1, 1000]}，
     * 所以 {@code frameStep >= 1} 恒成立，吸附结果必为整数。
     * （拖动亚帧只走 {@link #setFrame}，见 {@link #scrubTo} 的说明。）
     *
     * <p>吸附基准是 0（而不是场景起点）：这样"第 12 帧"在 12 的倍数上仍是原值，
     * 与 Blender 的 {@code snap} 语义一致。
     *
     * <p>非有限值原样返回：不制造新的错误，由调用方的范围夹取处理。
     */
    public double snapFrame(double frame) {
        if (!Double.isFinite(frame)) return frame;
        double s = Math.max(1, frameStep);          // 与 setFrameStep 的夹取保持一致
        double snapped = Math.round(frame / s) * s;
        // 步长为整数时结果必然落在整数上；仍取整一次以防浮点尾数（如 11.999999999）
        return Math.rint(snapped);
    }

    /** 当前步长（<=0 表示不吸附/允许亚帧）。 */
    public int frameStepRaw() { return frameStep; }

    /**
     * 拖动定位专用：**先吸附再写入**。
     *
     * <p>与 {@link #setFrame} 分开，是因为后者还要服务于程序化推进
     * （{@code SimClockDriver} 按 fps/20 累积，必然产生亚帧），不能在那里吸附。
     */
    public void scrubTo(double frame) {
        setFrame(snapFrame(frame));
    }

    /**
     * 设置当前帧，支持亚帧精度（等价于 {@code BKE_scene_frame_set}）。
     *
     * <p>非有限值被忽略（健壮性：错误输入不应把时间轴写坏，导致后续所有求值变成 NaN）。
     */
    public void setFrame(double frame) {
        if (!Double.isFinite(frame)) return;
        double intpart = Math.floor(frame);
        float frac = (float) (frame - intpart);
        // 处理负数与小误差：frac 归一到 [0,1)
        if (frac < 0f) { frac += 1f; intpart -= 1.0; }
        if (frac >= 1f) { frac -= 1f; intpart += 1.0; }
        long i = (long) intpart;
        if (i > Integer.MAX_VALUE) i = Integer.MAX_VALUE;
        if (i < Integer.MIN_VALUE) i = Integer.MIN_VALUE;
        boolean changed = (this.cfra != (int) i) || Math.abs(this.subframe - frac) > 1e-6f;
        this.cfra = (int) i;
        this.subframe = frac;
        if (changed) notifyFrameChanged();
    }

    /** 设置整数帧（子帧归零）。 */
    public void setFrame(int frame) {
        setFrame((double) frame);
    }

    /**
     * 播放推进：按 {@link #frameStep()} 前进一"步"。
     *
     * <p>循环时越过播放终点回到起点；不循环时停在终点并自动暂停
     * （对应 Blender 播放到末尾的行为）。
     */
    public void advance() {
        int step = Math.max(1, frameStep);
        double next = frameFloat() + step;
        int ps = resolvedPlayStart(), pe = resolvedPlayEnd();
        if (next > pe) {
            if (loop) {
                // 从终点回绕：保留越过终点的余量，使 loop 播放的速度不受范围长度影响
                double span = Math.max(1, pe - ps + 1);
                next = ps + ((next - ps) % span);
            } else {
                setFrame(pe);
                playing = false;
                return;
            }
        }
        if (next < ps) next = ps;   // 反向播放（step 为负）时的保护
        setFrame(next);
    }

    /** 跳到播放起点。 */
    public void goToStart() {
        setFrame(resolvedPlayStart());
    }

    /** 跳到播放终点。 */
    public void goToEnd() {
        setFrame(resolvedPlayEnd());
    }

    /** 上一帧 / 下一帧（受播放范围夹取）。 */
    public void stepBackward() {
        setFrame(Math.max(resolvedPlayStart(), cfra - Math.max(1, frameStep)));
    }

    public void stepForward() {
        setFrame(Math.min(resolvedPlayEnd(), cfra + Math.max(1, frameStep)));
    }

    public void setPlaying(boolean value) {
        this.playing = value;
    }

    public void togglePlaying() {
        this.playing = !this.playing;
    }

    public void setLoop(boolean value) {
        this.loop = value;
    }

    /**
     * 设置场景范围。会自动纠正 start &gt; end，并把当前帧夹进范围
     * （Blender 也保证当前帧在范围内，否则节点图会读到范围外的无意义时间）。
     */
    public void setRange(int start, int end) {
        if (start > end) { int t = start; start = end; end = t; }
        this.sfra = start;
        this.efra = end;
        clampCurrentIntoRange();
        syncViewIfAutoFit();
        notifyFrameChanged();
    }

    /** 设置播放范围（传入 0 表示"跟随场景范围"）。 */
    public void setPlayRange(int start, int end) {
        if (start != 0 && end != 0 && start > end) { int t = start; start = end; end = t; }
        this.psfra = start;
        this.pefra = end;
        notifyFrameChanged();
    }

    public void setFrameStep(int value) {
        this.frameStep = Math.max(1, Math.min(1000, value));
    }

    public void setFps(int value) {
        this.fps = Math.max(1, Math.min(240, value));
        notifyFrameChanged();
    }

    /** 把当前帧夹进场景范围。 */
    private void clampCurrentIntoRange() {
        if (cfra < sfra) { cfra = sfra; subframe = 0f; }
        else if (cfra > efra) { cfra = efra; subframe = 0f; }
    }

    /** 复位到初始状态（帧 1、范围 1..250、播放 24fps、暂停、视图适配）。 */
    public void reset() {
        this.cfra = 1;
        this.subframe = 0f;
        this.sfra = 1;
        this.efra = 250;
        this.psfra = 0;
        this.pefra = 0;
        this.frameStep = 1;
        this.fps = 24;
        this.playing = false;
        this.loop = true;
        this.viewStart = 1.0;
        this.viewEnd = 250.0;
        this.viewAutoFit = true;
        notifyFrameChanged();
    }

    // ==================================================================
    // 帧变化通知
    // ==================================================================

    /** 帧变化监听器（求值/UI 缓存失效等）。 */
    public interface FrameListener {
        void onFrameChanged(double frame);
    }

    private final List<FrameListener> listeners = new CopyOnWriteArrayList<>();

    /**
     * 注册帧变化监听器。
     *
     * <p>注意：**不**要求监听器去重或幂等 —— 同一个对象注册两次会被调用两次。
     * 注册发生在初始化阶段，遍历发生在帧变化时（读多写极少），故用 CopyOnWriteArrayList。
     */
    public void addListener(FrameListener fn) {
        if (fn != null) listeners.add(fn);
    }

    public void removeListener(FrameListener fn) {
        listeners.remove(fn);
    }

    /**
     * 通知所有监听器。监听器内部**必须**自己 try/catch ——
     * 单个监听器抛异常不应打断其它监听器，更不应让拖动播放头失败。
     */
    private void notifyFrameChanged() {
        double f = frameFloat();
        for (FrameListener l : listeners) {
            try {
                l.onFrameChanged(f);
            } catch (Throwable t) {
                System.err.println("[MoreScript] Timeline listener failed: " + t.getMessage());
            }
        }
    }

    /** 主动触发一次通知（外部批量改动状态后使用）。 */
    public void touch() {
        notifyFrameChanged();
    }

    /** 供 UI 显示的一行摘要。 */
    public String describe() {
        return "frame=" + cfra + (subframe > 1e-6f ? String.format(java.util.Locale.ROOT, "%.2f", subframe) : "")
            + " range=" + sfra + ".." + efra
            + " play=" + resolvedPlayStart() + ".." + resolvedPlayEnd()
            + " step=" + frameStep + " fps=" + fps
            + (playing ? " PLAYING" : "") + (loop ? " loop" : "");
    }
}
