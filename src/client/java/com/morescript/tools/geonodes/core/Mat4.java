package com.morescript.tools.geonodes.core;

/**
 * 4x4 变换矩阵：float[16]，**列主序**（Blender/OpenGL 约定）。
 * <p>索引布局：m[0..3] 为第 0 列 (m00,m10,m20,m30)；m[4..7] 第 1 列；m[8..11] 第 2 列；m[12..15] 第 3 列。
 * <p>旋转顺序固定 XYZ（与 Blender 默认 Euler XYZ 一致），单位弧度。
 */
public final class Mat4 {

    private final float[] m; // 16, column-major

    private Mat4(float[] m) {
        this.m = m;
    }

    public static Mat4 identity() {
        return new Mat4(new float[]{
                1, 0, 0, 0,
                0, 1, 0, 0,
                0, 0, 1, 0,
                0, 0, 0, 1});
    }

    public static Mat4 fromTranslation(float x, float y, float z) {
        return new Mat4(new float[]{
                1, 0, 0, 0,
                0, 1, 0, 0,
                0, 0, 1, 0,
                x, y, z, 1});
    }

    public static Mat4 fromScale(float x, float y, float z) {
        return new Mat4(new float[]{
                x, 0, 0, 0,
                0, y, 0, 0,
                0, 0, z, 0,
                0, 0, 0, 1});
    }

    /** 欧拉角（弧度，XYZ 顺序）：R = Rz * Ry * Rx（Blender 的 XYZ euler 语义）。 */
    public static Mat4 fromEulerXYZ(float rx, float ry, float rz) {
        float cx = (float) Math.cos(rx), sx = (float) Math.sin(rx);
        float cy = (float) Math.cos(ry), sy = (float) Math.sin(ry);
        float cz = (float) Math.cos(rz), sz = (float) Math.sin(rz);

        float[] rxM = {
                1, 0, 0, 0,
                0, cx, sx, 0,
                0, -sx, cx, 0,
                0, 0, 0, 1};
        float[] ryM = {
                cy, 0, -sy, 0,
                0, 1, 0, 0,
                sy, 0, cy, 0,
                0, 0, 0, 1};
        float[] rzM = {
                cz, sz, 0, 0,
                -sz, cz, 0, 0,
                0, 0, 1, 0,
                0, 0, 0, 1};
        return new Mat4(rzM).multiply(new Mat4(ryM)).multiply(new Mat4(rxM));
    }

    /** 从欧拉角（度）构造。 */
    public static Mat4 fromEulerDegreesXYZ(float rxDeg, float ryDeg, float rzDeg) {
        final float d2r = (float) (Math.PI / 180.0);
        return fromEulerXYZ(rxDeg * d2r, ryDeg * d2r, rzDeg * d2r);
    }

    public float[] raw() {
        return m.clone();
    }

    /** this × other（矩阵乘法，结果仍是列主序）。 */
    public Mat4 multiply(Mat4 other) {
        float[] a = this.m, b = other.m, r = new float[16];
        for (int c = 0; c < 4; c++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0f;
                for (int k = 0; k < 4; k++) {
                    sum += a[k * 4 + row] * b[c * 4 + k];
                }
                r[c * 4 + row] = sum;
            }
        }
        return new Mat4(r);
    }

    /** 变换点（含平移，w=1）。 */
    public float[] transformPoint(float x, float y, float z) {
        return new float[]{
                m[0] * x + m[4] * y + m[8] * z + m[12],
                m[1] * x + m[5] * y + m[9] * z + m[13],
                m[2] * x + m[6] * y + m[10] * z + m[14]};
    }

    /** 变换方向（忽略平移，w=0）。 */
    public float[] transformVector(float x, float y, float z) {
        return new float[]{
                m[0] * x + m[4] * y + m[8] * z,
                m[1] * x + m[5] * y + m[9] * z,
                m[2] * x + m[6] * y + m[10] * z};
    }

    public static Mat4 compose(Mat4 translation, Mat4 rotation, Mat4 scale) {
        return translation.multiply(rotation).multiply(scale);
    }
}
