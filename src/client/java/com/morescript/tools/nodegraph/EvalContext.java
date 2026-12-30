package com.morescript.tools.nodegraph;

import com.morescript.tools.timeline.Timeline;

/**
 * 求值上下文：把**时间轴**的当前状态暴露给节点图求值。
 *
 * <h2>设计（与初版的根本区别）</h2>
 * <p>初版本类持有自己的"时钟"（一个被 20Hz 推进的秒数计数器），那是**仿真**模型：
 * 时间只能前进、不可回退、必须逐帧累积。
 *
 * <p>现在改为**时间轴的只读适配器**：{@link Timeline} 是唯一真实时间源
 * （用户可任意拖动、可跳帧、可回退），本类只负责把它的当前帧暴露成节点图能消费的形式。
 * 因此：
 * <ul>
 *   <li><b>无状态</b>：本类没有可变字段，只有转发方法 —— 不存在"求值期状态被改"的可能；</li>
 *   <li><b>确定性</b>：同一帧永远得到同一组值（无随机、无累积）；</li>
 *   <li><b>可回退</b>：拖到第 10 帧再拉回第 50 帧，结果逐位相同。</li>
 * </ul>
 *
 * <h2>为什么仍需要这层间接</h2>
 * <p>节点 lambda 里直接写 {@code Timeline.get().frameFloat()} 也可以，但：
 * ① 求值器内部有 40 处节点实现，统一入口便于将来把"时间"换成别的驱动源（如 Lua 脚本注入）；
 * ② 测试可以在不碰单例的情况下替换语义（见 {@code TimeSimCheck} 的做法）。
 */
public final class EvalContext {

    private EvalContext() {}

    // ==================================================================
    // 只读访问（节点 lambda 使用）
    // ==================================================================

    /** 当前浮点帧（整数帧 + 子帧），对应 Blender 的 {@code BKE_scene_frame_get()}。 */
    public static double frame() {
        return Timeline.get().frameFloat();
    }

    /** 当前时间（秒）= 帧 / fps。 */
    public static double time() {
        return Timeline.get().seconds();
    }

    /** 当前整数帧。 */
    public static int frameInt() {
        return Timeline.get().currentFrame();
    }

    /** 帧率（用于把帧换算成秒）。 */
    public static int fps() {
        return Timeline.get().fps();
    }

    /** 场景范围归一化位置 [0,1]。 */
    public static double normalized() {
        return Timeline.get().normalized();
    }

    /**
     * 供"缓存失效键"使用的确定性整数：帧 + 子帧的量化。
     *
     * <p>用途：预览缩略图的哈希需要包含"时间"这一维，否则拖动播放头时缩略图不刷新。
     * 用**量化后的整数**而不是 double 本身，是因为 double 直接参与 hashCode 时
     * 同一逻辑帧的微小浮点差异会导致无意义的重建。
     *
     * <p>子帧保留 1/1000 精度：比一帧的分辨率高得多，足够驱动重算。
     */
    public static int frameKey() {
        Timeline t = Timeline.get();
        return t.currentFrame() * 1000 + Math.round(t.subframe() * 1000f);
    }
}
