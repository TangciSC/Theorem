package com.morescript.tools.nodegraph;

import com.morescript.tools.timeline.Timeline;

/**
 * 时间信号计算：把**时间轴的当前帧**算成 {@code time} 节点的输出。
 *
 * <h2>时间轴语义（不是仿真）</h2>
 * <p>输入是浮点帧（{@code cfra + subframe}），周期以**帧**为单位 —— 这与动画师的直觉一致
 * （"每 24 帧循环一次"），也便于与 fps 解耦：改变帧率不会改变图案的循环节奏。
 *
 * <p>全部输出都是帧的**纯函数**：同一帧永远得到同一组值，因此拖动播放头、
 * 跳帧、前后拖动都会得到一致结果。这是时间轴模型的核心要求。
 *
 * <h2>为什么单独一个类</h2>
 * <p>本计算有**两个调用方**：{@link RuleEvaluator} 的求值特判、以及
 * {@code RuleGraphModel} 中 {@code time} 节点条目的防御性 eval lambda。
 * 若各写一份迟早漂移（节点图已有"预览与放置必须同值"的教训）。
 * 抽成静态纯函数后只有一个来源，且**不依赖任何 Minecraft 类型，可独立单元测试**。
 *
 * <h2>健壮性约定</h2>
 * <p>对一切非法输入都归一到合法输出，绝不产生 {@code NaN} / {@code Infinity}：
 * 周期非有限或小于 {@link #MIN_PERIOD} → 取 {@link #MIN_PERIOD}；相位非有限 → 0；帧非有限 → 0。
 * 这样下游节点（map_range / math / 噪声）永远不会收到 NaN。
 */
public final class TimeSignals {

    /** 最小周期（帧）。防止 period≈0 导致相位除零与 tick 数值爆炸。 */
    public static final double MIN_PERIOD = 0.25;

    /** 默认周期（帧），与注册表里 {@code period_val} 的默认值保持一致。 */
    public static final double DEFAULT_PERIOD = 24.0;

    private TimeSignals() {}

    /**
     * `time` 节点的输出，顺序**必须与注册表 NODE_TYPES 中 time 条目的 outputs 声明一致**：
     * 0=fac 1=sin 2=cos 3=saw 4=tri 5=tick 6=frame 7=seconds。
     *
     * @param fac     循环相位 [0,1)
     * @param sin     正弦 0.5+0.5sin(2π·fac)，[0,1]
     * @param cos     余弦 0.5+0.5cos(2π·fac)，[0,1]
     * @param saw     锯齿（= 循环相位），[0,1]
     * @param tri     三角波，[0,1]
     * @param tick    周期计数（离散整数，用 double 承载），≥0 —— 做"每 N 帧跳变"用它
     * @param frame   当前浮点帧（含子帧）
     * @param seconds 当前时间（帧 / fps）
     */
    public record Values(double fac, double sin, double cos, double saw,
                         double tri, double tick, double frame, double seconds) {}

    /**
     * 计算时间信号。
     *
     * @param frame      当前浮点帧
     * @param period     周期（帧）
     * @param phase      相位偏移（任意实数，内部取小数部分）
     * @param fps        帧率，仅用于 {@code seconds} 输出
     */
    public static Values compute(double frame, double period, double phase, int fps) {
        double p = period;
        if (!Double.isFinite(p) || p < MIN_PERIOD) p = MIN_PERIOD;

        double ph0 = Double.isFinite(phase) ? phase : 0.0;

        double f = frame;
        if (!Double.isFinite(f)) f = 0.0;

        double raw = f / p + ph0;
        double fac = raw - Math.floor(raw);           // frac，天然处理负相位
        if (!Double.isFinite(fac)) fac = 0.0;         // 极端值兜底（理论上不可达）

        double ang = fac * 2.0 * Math.PI;
        double sin = 0.5 + 0.5 * Math.sin(ang);
        double cos = 0.5 + 0.5 * Math.cos(ang);
        double tri = 1.0 - Math.abs(2.0 * fac - 1.0);
        double ticks = Math.floor(f / p);
        int rate = fps <= 0 ? 1 : fps;

        return new Values(
            clamp01(fac),
            clamp01(sin),
            clamp01(cos),
            clamp01(fac),
            clamp01(tri),
            ticks < 0.0 ? 0.0 : ticks,
            f,
            f / (double) rate);
    }

    /**
     * 用当前时间轴状态计算。
     *
     * <p>注意：**不使用** {@code animate} 属性 —— 该属性只控制预览是否随帧刷新
     * （见注册表注释）。求值路径始终使用时间轴的真实帧，否则会出现
     * "预览不动、落笔却在动"的两端不一致。
     */
    public static Values computeNow(double period, double phase) {
        return compute(Timeline.get().frameFloat(), period, phase, Timeline.get().fps());
    }

    private static double clamp01(double v) {
        if (!Double.isFinite(v)) return 0.0;
        return v < 0.0 ? 0.0 : (v > 1.0 ? 1.0 : v);
    }
}
