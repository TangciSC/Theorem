package com.theorem.physics;

/**
 * 刚体固定步内 CCD 子步轨迹的采样工具。
 *
 * <p>轨迹布局（与 Rust {@code theorem_physics_step_traced} 一致）：
 * {@code trace[0] = sampleCount}；随后每个样本是 1 个时间分数（累计推进时间 / dt，0..1）
 * 加 {@code bodyCount × 13} 个 f32（位置 3、四元数 4、线速度 3、角速度 3）。
 *
 * <p>位置在相邻样本间用三次 Hermite（带端点速度）插值，以保持自由/加速下落的 C1 连续
 * 与抛物线曲率；当相邻样本速度突变（|Δv| 超过阈值）或 Hermite 曲线会在任一坐标轴上
 * 越出两个端点值的范围时，该段退化为线性。因此采样轨迹在任何坐标轴上都不会越过真实
 * 样本端点（逐段精确检查三次导数根，而不是只靠速度差阈值）。旋转用四元数 slerp。
 *
 * <p>f32 时间戳可能相等：查询时刻取“时间戳 ≤ 查询时刻的最后一个样本”，因此重复时间戳
 * 处返回该时刻最新的样本；非有限时间或早于首样本的查询返回 null。
 */
public final class PhysicsTrace {
    private PhysicsTrace() {}

    /**
     * 从轨迹中采样某刚体在时间分数 {@code time} 处的位姿。
     *
     * @return {px, py, pz, qx, qy, qz, qw}；轨迹无效或时间无效时返回 null
     */
    public static float[] samplePose(float[] trace, int sampleCount, int bodyCount, int index,
                                     float time, double fixedStepSeconds) {
        if (trace == null || sampleCount < 2 || bodyCount <= 0 || index < 0 || index >= bodyCount) {
            return null;
        }
        if (!Float.isFinite(time)) return null;
        final int bodyStride = PhysicsBinding.TRACE_BODY_STRIDE;
        int stride = 1 + bodyCount * bodyStride;
        if (trace.length < 1 + sampleCount * stride) return null;
        int last = sampleCount - 1;
        float lastTime = trace[1 + last * stride];
        if (!(lastTime >= 0.0f)) return null;
        // 上界查找：最后一个时间戳 ≤ time 的样本（重复时间戳取最新样本）。
        int lo = 0;
        int hi = last;
        int at = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            float t = trace[1 + mid * stride];
            if (t <= time) {
                at = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        if (at < 0) return null; // time 早于首样本（通常为负时间）
        if (at >= last) {
            int off = 1 + last * stride + 1 + index * bodyStride;
            return poseAt(trace, off);
        }
        int base0 = 1 + at * stride;
        int base1 = base0 + stride;
        int o0 = base0 + 1 + index * bodyStride;
        int o1 = base1 + 1 + index * bodyStride;
        if (o1 + bodyStride > trace.length) return null;
        float t0 = trace[base0];
        float t1 = trace[base1];
        float span = t1 - t0;
        // 上界查找保证 t0 ≤ time < t1（时间戳单调时），span 为正；病态轨迹按末端处理。
        float u = span > 0.0f ? Math.max(0.0f, Math.min(1.0f, (time - t0) / span)) : 1.0f;
        double p0x = trace[o0], p0y = trace[o0 + 1], p0z = trace[o0 + 2];
        double p1x = trace[o1], p1y = trace[o1 + 1], p1z = trace[o1 + 2];
        double v0x = trace[o0 + 7], v0y = trace[o0 + 8], v0z = trace[o0 + 9];
        double v1x = trace[o1 + 7], v1y = trace[o1 + 8], v1z = trace[o1 + 9];
        double dvx = v1x - v0x, dvy = v1y - v0y, dvz = v1z - v0z;
        double speed = Math.max(Math.sqrt(v0x * v0x + v0y * v0y + v0z * v0z),
            Math.sqrt(v1x * v1x + v1y * v1y + v1z * v1z));
        double dv = Math.sqrt(dvx * dvx + dvy * dvy + dvz * dvz);
        // 速度突变（碰撞/反弹/接触求解）段：线性，避免冲击速度造成的虚假弧线。
        boolean smooth = dv <= 0.5 + 0.25 * speed;
        double x, y, z;
        boolean hermite = false;
        double dtSeg = span * fixedStepSeconds;
        if (smooth && span > 1.0e-9f && dtSeg > 0.0) {
            double m0x = dtSeg * v0x, m0y = dtSeg * v0y, m0z = dtSeg * v0z;
            double m1x = dtSeg * v1x, m1y = dtSeg * v1y, m1z = dtSeg * v1z;
            // Hermite 可能因端点速度方向与位移不一致而在段内下探/上冲；逐轴检查三次
            // 导数的区间内根，只要会越出端点范围就整段退化为线性（保证不越过真实样本）。
            hermite = !hermiteOvershoots(p0x, p1x, m0x, m1x)
                && !hermiteOvershoots(p0y, p1y, m0y, m1y)
                && !hermiteOvershoots(p0z, p1z, m0z, m1z);
        }
        if (hermite) {
            double u2 = u * (double) u;
            double u3 = u2 * u;
            double h00 = 2.0 * u3 - 3.0 * u2 + 1.0;
            double h10 = u3 - 2.0 * u2 + u;
            double h01 = -2.0 * u3 + 3.0 * u2;
            double h11 = u3 - u2;
            x = h00 * p0x + h10 * dtSeg * v0x + h01 * p1x + h11 * dtSeg * v1x;
            y = h00 * p0y + h10 * dtSeg * v0y + h01 * p1y + h11 * dtSeg * v1y;
            z = h00 * p0z + h10 * dtSeg * v0z + h01 * p1z + h11 * dtSeg * v1z;
        } else {
            x = p0x + (p1x - p0x) * u;
            y = p0y + (p1y - p0y) * u;
            z = p0z + (p1z - p0z) * u;
        }
        float[] q = PhysicsMath.slerp(
            new float[]{trace[o0 + 3], trace[o0 + 4], trace[o0 + 5], trace[o0 + 6]},
            new float[]{trace[o1 + 3], trace[o1 + 4], trace[o1 + 5], trace[o1 + 6]},
            u
        );
        return new float[]{(float) x, (float) y, (float) z, q[0], q[1], q[2], q[3]};
    }

    /**
     * 轨迹末样本的时间分数（累计推进时间 / 固定步长）。正常为 1；CCD 子步预算耗尽
     * （时间膨胀）时小于 1。轨迹无效时返回 1（不压缩时间）。
     */
    public static float lastTimeFraction(float[] trace, int sampleCount, int bodyCount) {
        if (trace == null || sampleCount < 2 || bodyCount <= 0) return 1.0f;
        int stride = 1 + bodyCount * PhysicsBinding.TRACE_BODY_STRIDE;
        if (trace.length < 1 + sampleCount * stride) return 1.0f;
        float t = trace[1 + (sampleCount - 1) * stride];
        if (!Float.isFinite(t) || t <= 0.0f) return 1.0f;
        return Math.min(1.0f, t);
    }

    private static float[] poseAt(float[] trace, int offset) {
        if (offset < 0 || offset + PhysicsBinding.TRACE_BODY_STRIDE > trace.length) return null;
        return new float[]{
            trace[offset], trace[offset + 1], trace[offset + 2],
            trace[offset + 3], trace[offset + 4], trace[offset + 5], trace[offset + 6]
        };
    }

    /**
     * 三次 Hermite 段在 u∈(0,1) 内是否越过两个端点值 [min(p0,p1), max(p0,p1)]。
     * m0/m1 为缩放后的切线（速度 × 段时长）；导数是二次多项式，求区间内根并比较端点范围。
     */
    private static boolean hermiteOvershoots(double p0, double p1, double m0, double m1) {
        double lo = Math.min(p0, p1);
        double hi = Math.max(p0, p1);
        double eps = 1.0e-6 * Math.max(1.0, Math.max(Math.abs(p0), Math.abs(p1)));
        // p(u)=h00 p0 + h10 m0 + h01 p1 + h11 m1；
        // p'(u)=a u² + b u + c，其中 h10'=3u²−4u+1、h11'=3u²−2u，故常数项 c=m0。
        double a = 6.0 * (p0 - p1) + 3.0 * (m0 + m1);
        double b = -6.0 * (p0 - p1) - 4.0 * m0 - 2.0 * m1;
        double c = m0;
        if (Math.abs(a) < 1.0e-14) {
            if (Math.abs(b) > 1.0e-14) {
                double u = -c / b;
                if (u > 0.0 && u < 1.0) {
                    double value = hermiteAt(p0, p1, m0, m1, u);
                    if (value < lo - eps || value > hi + eps) return true;
                }
            }
            return false;
        }
        double disc = b * b - 4.0 * a * c;
        if (disc < 0.0) return false;
        double root = Math.sqrt(disc);
        for (int sign = -1; sign <= 1; sign += 2) {
            double u = (-b + sign * root) / (2.0 * a);
            if (u > 0.0 && u < 1.0) {
                double value = hermiteAt(p0, p1, m0, m1, u);
                if (value < lo - eps || value > hi + eps) return true;
            }
        }
        return false;
    }

    private static double hermiteAt(double p0, double p1, double m0, double m1, double u) {
        double u2 = u * u;
        double u3 = u2 * u;
        return (2.0 * u3 - 3.0 * u2 + 1.0) * p0
            + (u3 - 2.0 * u2 + u) * m0
            + (-2.0 * u3 + 3.0 * u2) * p1
            + (u3 - u2) * m1;
    }
}
