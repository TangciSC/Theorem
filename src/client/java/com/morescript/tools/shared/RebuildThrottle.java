package com.morescript.tools.shared;

/**
 * 网格重建节流。
 *
 * <p>拖动控制点、gizmo 插值移动、拖动参数滑块时，工具的网格 hash 每帧都在变，
 * 大网格（导入模型 / 多形状 / 大细分线条 / 凸包）每帧全量重建会把主线程拖慢。
 * 本类把“连续变化期间的重建”限制到固定间隔（默认 40 ms，约 25 次/秒），
 * 停止变化后会在下一个节流窗口内完成最终一次重建。
 *
 * <p><b>执行体素化前必须 {@link #reset()}</b>：执行必须使用最新参数生成的网格，
 * 不能被节流挡在旧网格上。
 */
public final class RebuildThrottle {

    /** 默认节流间隔：40 ms。 */
    public static final long DEFAULT_INTERVAL_NANOS = 40_000_000L;

    private final long intervalNanos;
    private long lastAllowedNanos;

    public RebuildThrottle() {
        this(DEFAULT_INTERVAL_NANOS);
    }

    public RebuildThrottle(long intervalNanos) {
        this.intervalNanos = intervalNanos;
    }

    /** 距上次允许重建已超过间隔则放行并记账；否则返回 false（调用方保留旧网格）。 */
    public boolean allow() {
        long now = System.nanoTime();
        if (lastAllowedNanos != 0L && now - lastAllowedNanos < intervalNanos) return false;
        lastAllowedNanos = now;
        return true;
    }

    /** 强制下一次 {@link #allow()} 放行（执行体素化前调用，保证拿最新网格）。 */
    public void reset() {
        lastAllowedNanos = 0L;
    }
}
