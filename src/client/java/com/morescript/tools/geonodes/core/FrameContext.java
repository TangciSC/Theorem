package com.morescript.tools.geonodes.core;

/**
 * 不可变求值帧上下文：几何求值的唯一时间来源。
 * <p>确定性承诺：相同 (graphRevision, frame, fps, seed) 下求值结果逐位相同；本类不含任何可变状态。
 * 时间轴只读适配：由 UI 层从 Timeline 读取当前帧后构造，core 不依赖 Timeline。
 *
 * @param frame         浮点帧（整数帧 + 子帧）
 * @param fps           帧率（≥1）
 * @param graphRevision 图内容版本号（每次编辑自增，用于缓存失效）
 * @param seed          随机种子（Phase 2 随机值节点使用；MVP 固定 0）
 */
public record FrameContext(double frame, int fps, long graphRevision, long seed) {

    public FrameContext {
        if (fps < 1) fps = 20;
    }

    public static FrameContext of(double frame, int fps, long graphRevision) {
        return new FrameContext(frame, fps, graphRevision, 0L);
    }

    public static FrameContext of(double frame, int fps) {
        return new FrameContext(frame, fps, 0L, 0L);
    }

    /** 场景时间：秒 = 帧 / fps。 */
    public double seconds() {
        return frame / fps;
    }

    /** 缓存失效键使用的量化整数：帧 × 1000（子帧 1/1000 精度）。 */
    public int frameKey() {
        return (int) Math.round(frame * 1000.0);
    }

    public int frameInt() {
        return (int) Math.floor(frame);
    }

    public double subframe() {
        return frame - Math.floor(frame);
    }

    @Override
    public String toString() {
        return "FrameContext[frame=" + frame + ", fps=" + fps + ", rev=" + graphRevision + "]";
    }
}
