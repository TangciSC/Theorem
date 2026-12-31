package com.theorem.physics;

/**
 * 物理场景使用的四元数小工具（xyzw 布局，与 Rust 侧一致）。
 */
public final class PhysicsMath {

    private PhysicsMath() {}

    /** 绕单位轴旋转的四元数。 */
    public static float[] axisAngle(float ax, float ay, float az, double radians) {
        double half = radians * 0.5;
        float s = (float) Math.sin(half);
        return new float[]{ax * s, ay * s, az * s, (float) Math.cos(half)};
    }

    /** 四元数乘法 a*b：旋转效果等价于先应用 b，再应用 a。 */
    public static float[] multiply(float[] a, float[] b) {
        return new float[]{
            a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
            a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
            a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
            a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2]
        };
    }

    public static float[] normalize(float[] q) {
        double len = Math.sqrt((double) q[0] * q[0] + (double) q[1] * q[1]
            + (double) q[2] * q[2] + (double) q[3] * q[3]);
        if (!(len > 1.0e-12) || !Double.isFinite(len)) {
            return new float[]{0f, 0f, 0f, 1f};
        }
        float inv = (float) (1.0 / len);
        return new float[]{q[0] * inv, q[1] * inv, q[2] * inv, q[3] * inv};
    }

    /** 单位四元数的共轭，即逆旋转。 */
    public static float[] conjugate(float[] q) {
        return new float[]{-q[0], -q[1], -q[2], q[3]};
    }

    /**
     * 由形状工具的欧拉角（度）生成刚体初始姿态。
     *
     * <p>{@code ShapeTool.rotatePoint} 对局部点依次应用 yaw（其 Y 轴正向与标准右手系相反）、
     * pitch(X)、roll(Z)，因此等价四元数为 {@code qz(roll) * qx(pitch) * qy(-yaw)}。
     */
    public static float[] quatFromShapeEuler(float pitchDeg, float yawDeg, float rollDeg) {
        float[] qy = axisAngle(0f, 1f, 0f, -Math.toRadians(yawDeg));
        float[] qx = axisAngle(1f, 0f, 0f, Math.toRadians(pitchDeg));
        float[] qz = axisAngle(0f, 0f, 1f, Math.toRadians(rollDeg));
        return normalize(multiply(qz, multiply(qx, qy)));
    }

    /**
     * 四元数 → 3×3 旋转矩阵（行主序：m[0..2] 为第一行）。
     */
    public static double[] rotationMatrix(float[] q) {
        float[] n = normalize(q);
        double x = n[0], y = n[1], z = n[2], w = n[3];
        return new double[]{
            1.0 - 2.0 * (y * y + z * z), 2.0 * (x * y - w * z), 2.0 * (x * z + w * y),
            2.0 * (x * y + w * z), 1.0 - 2.0 * (x * x + z * z), 2.0 * (y * z - w * x),
            2.0 * (x * z - w * y), 2.0 * (y * z + w * x), 1.0 - 2.0 * (x * x + y * y)
        };
    }

    /** 球面线性插值，自动选择最短路径。 */
    public static float[] slerp(float[] a, float[] b, float t) {
        if (!(t > 0.0f)) {
            return new float[]{a[0], a[1], a[2], a[3]};
        }
        if (t >= 1.0f) {
            return new float[]{b[0], b[1], b[2], b[3]};
        }
        double dot = (double) a[0] * b[0] + (double) a[1] * b[1]
            + (double) a[2] * b[2] + (double) a[3] * b[3];
        float[] bb = b;
        if (dot < 0.0) {
            dot = -dot;
            bb = new float[]{-b[0], -b[1], -b[2], -b[3]};
        }
        if (dot > 0.9995) {
            return normalize(new float[]{
                a[0] + (bb[0] - a[0]) * t,
                a[1] + (bb[1] - a[1]) * t,
                a[2] + (bb[2] - a[2]) * t,
                a[3] + (bb[3] - a[3]) * t
            });
        }
        double theta0 = Math.acos(Math.min(1.0, Math.max(-1.0, dot)));
        double theta = theta0 * t;
        double sin0 = Math.sin(theta0);
        double sa = Math.sin(theta0 - theta) / sin0;
        double sb = Math.sin(theta) / sin0;
        return normalize(new float[]{
            (float) (a[0] * sa + bb[0] * sb),
            (float) (a[1] * sa + bb[1] * sb),
            (float) (a[2] * sa + bb[2] * sb),
            (float) (a[3] * sa + bb[3] * sb)
        });
    }

    public static double[] rotateVector(float[] q, double x, double y, double z) {
        double[] m = rotationMatrix(q);
        return new double[]{
            m[0] * x + m[1] * y + m[2] * z,
            m[3] * x + m[4] * y + m[5] * z,
            m[6] * x + m[7] * y + m[8] * z
        };
    }
}
