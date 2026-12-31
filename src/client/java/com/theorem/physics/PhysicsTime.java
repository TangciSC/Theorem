package com.theorem.physics;

/**
 * {@link PhysicsScene} 固定步前瞻调度与插值相位的纯函数，单独抽出以便探针/回归测试
 * 直接验证生产逻辑。
 *
 * <p>调度规则：让模拟时间 {@code simTime} 追到渲染目标 {@code targetTime}（允许最多
 * {@code maxSteps} 个固定步）；因此每帧结束时 {@code 0 ≤ simTime − targetTime < dt}
 * （卡顿丢积压时除外），最近完成的固定步 {@code [simTime−dt, simTime]} 一定包含目标时间。
 * 线框在该步内按 {@link #interpolationAlpha} 采样：alpha=1 表示目标时刻正值固定步端点
 * （显示最新物理状态，零滞后）；0<alpha<1 表示目标时刻位于该步内部（沿 CCD 子步轨迹插值）。
 */
public final class PhysicsTime {
    private PhysicsTime() {}

    /**
     * 让 simTime 通过固定步追到 targetTime 所需的步数（0..maxSteps）。
     * 目标为正无穷（异常输入）时返回 maxSteps，让调用方推进并丢弃积压，而不是永久停滞；
     * NaN/负目标或 dt/maxSteps 非法时返回 0。
     */
    public static int stepsToCatchUp(double targetTime, double simTime, double dt, int maxSteps) {
        if (!(dt > 0.0) || maxSteps <= 0) return 0;
        double needed = targetTime - simTime;
        if (!(needed > 0.0)) return 0;
        double raw = Math.ceil((needed - 1.0e-9) / dt);
        if (!(raw > 0.0)) return 0;
        if (raw >= maxSteps) return maxSteps;
        return (int) raw;
    }

    /**
     * 目标时间在最近完成固定步 [simTime−dt, simTime] 内的插值因子（夹在 [0,1]）。
     * 输入非有限时返回 1（显示最新状态），而不是 0（上一固定步）。
     */
    public static float interpolationAlpha(double targetTime, double simTime, double dt) {
        if (!(dt > 0.0)) return 1.0f;
        if (!Double.isFinite(targetTime) || !Double.isFinite(simTime)) return 1.0f;
        double alpha = 1.0 - (simTime - targetTime) / dt;
        if (!(alpha > 0.0)) return 0.0f;
        if (alpha >= 1.0) return 1.0f;
        return (float) alpha;
    }
}
