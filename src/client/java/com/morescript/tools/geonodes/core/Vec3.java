package com.morescript.tools.geonodes.core;

/**
 * 3 分量矢量工具（纯静态，操作 float[]，不引入第三方数学库）。
 */
public final class Vec3 {

    private Vec3() {}

    public static float[] of(float x, float y, float z) {
        return new float[]{x, y, z};
    }

    public static float[] add(float[] a, float[] b) {
        return new float[]{a[0] + b[0], a[1] + b[1], a[2] + b[2]};
    }

    public static float[] sub(float[] a, float[] b) {
        return new float[]{a[0] - b[0], a[1] - b[1], a[2] - b[2]};
    }

    public static float[] mul(float[] a, float s) {
        return new float[]{a[0] * s, a[1] * s, a[2] * s};
    }

    public static float[] mulComponent(float[] a, float[] b) {
        return new float[]{a[0] * b[0], a[1] * b[1], a[2] * b[2]};
    }

    public static float dot(float[] a, float[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    public static float[] cross(float[] a, float[] b) {
        return new float[]{
                a[1] * b[2] - a[2] * b[1],
                a[2] * b[0] - a[0] * b[2],
                a[0] * b[1] - a[1] * b[0]};
    }

    public static float length(float[] a) {
        return (float) Math.sqrt(dot(a, a));
    }

    public static float[] normalize(float[] a) {
        float len = length(a);
        if (len <= 1e-12f) return of(0f, 0f, 0f);
        return mul(a, 1f / len);
    }

    public static boolean isZero(float[] a, float eps) {
        return Math.abs(a[0]) < eps && Math.abs(a[1]) < eps && Math.abs(a[2]) < eps;
    }

    public static float component(float[] a, int i) {
        return a[i];
    }
}
