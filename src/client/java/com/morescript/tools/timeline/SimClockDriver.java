package com.morescript.tools.timeline;

import com.morescript.tools.timeline.Timeline;

/**
 * 时间轴播放驱动：把客户端 tick 变成时间轴的播放推进。
 *
 * <h2>与初版（20Hz 仿真时钟）的根本区别</h2>
 * <p>初版本类是"每 tick 把秒数 +0.05"，那属于仿真：时间只能前进、不可控。
 * 现在它只做一件事：<b>当用户按下播放时，让时间轴按自己的 fps 前进</b>。
 * 暂停/拖动时时间轴完全静止，节点图读到的是用户指定的那一帧。
 *
 * <h2>播放速度为什么要做累积</h2>
 * <p>Minecraft 的客户端 tick 是 20Hz，而时间轴 fps 是任意值（默认 24）。
 * 若每 tick 无条件 +1 帧，则 24fps 的时间轴实际会以 20fps 播放 —— 速度不对。
 * 因此这里累积"应走的帧数"：{@code accumulator += fps / 20}，
 * 每满 1 帧才推进一次。这与 Blender 的播放循环按真实时间推进帧是同一个思路。
 *
 * <h2>线程</h2>
 * <p>{@link #tick()} 由客户端 tick 调用（单线程）。求值期不得调用。
 */
public final class SimClockDriver {

    /** Minecraft 客户端 tick 频率（20Hz）。 */
    public static final double CLIENT_TPS = 20.0;

    /** 上一 tick 的播放位置累积器（只属于播放驱动，不属于时间轴状态）。 */
    private static double accumulator = 0.0;

    /** 是否整体启用（关掉后播放按钮不生效，便于调试）。 */
    private static volatile boolean enabled = true;

    private SimClockDriver() {}

    /**
     * 由客户端 tick 每 tick 调用一次。**只在播放状态下推进时间轴**。
     *
     * <p>健壮性：不访问 Minecraft 单例、不访问世界，因此主菜单/断线/极端时机都不会出错。
     */
    public static void tick() {
        if (!enabled) return;
        Timeline t = Timeline.get();
        if (!t.isPlaying()) {
            accumulator = 0.0;      // 暂停即清零，恢复播放时不会"补走"暂停期间的时间
            return;
        }
        int fps = t.fps();
        accumulator += fps / CLIENT_TPS;
        // 一次 tick 最多推进 8 帧：极端 fps 或卡顿后不要瞬间跳过大段（那会让用户看不清过程）
        int guard = 0;
        while (accumulator >= 1.0 && guard++ < 8) {
            accumulator -= 1.0;
            t.advance();
            if (!t.isPlaying()) break;   // 不循环时播放到末尾会自动暂停
        }
        if (accumulator > 64.0) accumulator = 0.0;   // 异常累积保护
    }

    /** 启用/停用播放驱动。 */
    public static void setEnabled(boolean value) {
        enabled = value;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    /** 复位累积器（时间轴被外部改写后调用，避免残留进度立刻触发跳帧）。 */
    public static void resetAccumulator() {
        accumulator = 0.0;
    }

    /** 当前时间轴帧（便于面板显示）。 */
    public static double frame() {
        return Timeline.get().frameFloat();
    }

    /** 当前时间轴秒数（便于面板显示）。 */
    public static double time() {
        return Timeline.get().seconds();
    }
}
