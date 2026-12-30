package com.morescript.misc.display;

/**
 * block_display 变换的纯数学部分：把任意 3×3 线性变换（平移、旋转、缩放、剪切、镜像、压平）
 * 拆成 display 能表达的 <b>L · S · R</b>（左旋转 · 非均匀缩放 · 右旋转）。
 *
 * <h2>为什么需要它</h2>
 * <p>display 实体只同步四个字段：translation / left_rotation / scale / right_rotation，
 * 客户端按 {@code T · L · S · R} 合成矩阵。任意 3×3 矩阵都能做 SVD：
 * {@code A = U · Σ · Vᵀ}，于是只要令 {@code L = U, S = Σ, R = Vᵀ} 就能精确表达，
 * 包括原版没有字段的剪切和负缩放的镜像。
 *
 * <h2>为什么自己算</h2>
 * <p>原版 {@code MatrixUtil.svdDecompose} 是 5 步近似 Jacobi（给网络同步用的），
 * 典型误差 1e-4，近奇异矩阵更差。这里用双精度、收敛到 1e-15 量级，
 * 最后只把结果量化成 float，误差降到 1e-7 量级。
 *
 * <h2>约定</h2>
 * <ul>
 *   <li>矩阵一律 <b>行优先</b> {@code double[9]}：{@code m[row * 3 + col]}。</li>
 *   <li>欧拉角用 {@code Ry(yaw) · Rx(pitch) · Rz(roll)}（与 MC 实体 YXZ 习惯一致）。</li>
 *   <li>剪切矩阵是上三角：{@code X += kxy·Y + kxz·Z}，{@code Y += kyz·Z}。</li>
 *   <li>四元数返回 {@code [x, y, z, w]}，与 NBT 的 {@code left_rotation} 顺序一致。</li>
 * </ul>
 */
public final class DisplayTransform {

    private DisplayTransform() {}

    /** 拆好的四个字段 + 量化后的自检残差（float 量化引入的最大矩阵元素误差）。 */
    public record Trs(float[] translation, float[] leftRotation, float[] scale,
                      float[] rightRotation, double residual) {

        public Trs {
            requireLength(translation, 3, "translation");
            requireLength(leftRotation, 4, "leftRotation");
            requireLength(scale, 3, "scale");
            requireLength(rightRotation, 4, "rightRotation");
        }

        private static void requireLength(float[] array, int expected, String name) {
            if (array == null || array.length != expected) {
                throw new IllegalArgumentException(name + " 需要长度 " + expected);
            }
        }
    }

    // ==================================================================
    // 矩阵构造（行优先）
    // ==================================================================

    public static double[] identity() {
        return new double[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
    }

    public static double[] diagonal(double x, double y, double z) {
        return new double[]{x, 0, 0, 0, y, 0, 0, 0, z};
    }

    /** {@code Ry(yaw) · Rx(pitch) · Rz(roll)}，角度制。 */
    public static double[] rotationYXZ(double yawDeg, double pitchDeg, double rollDeg) {
        double yaw = Math.toRadians(yawDeg);
        double pitch = Math.toRadians(pitchDeg);
        double roll = Math.toRadians(rollDeg);
        double cy = Math.cos(yaw), sy = Math.sin(yaw);
        double cx = Math.cos(pitch), sx = Math.sin(pitch);
        double cz = Math.cos(roll), sz = Math.sin(roll);

        double[] ry = {cy, 0, sy, 0, 1, 0, -sy, 0, cy};
        double[] rx = {1, 0, 0, 0, cx, -sx, 0, sx, cx};
        double[] rz = {cz, -sz, 0, sz, cz, 0, 0, 0, 1};
        return mul(ry, mul(rx, rz));
    }

    /** 上三角剪切：{@code X += kxy·Y + kxz·Z}，{@code Y += kyz·Z}。 */
    public static double[] shear(double kxy, double kxz, double kyz) {
        return new double[]{1, kxy, kxz, 0, 1, kyz, 0, 0, 1};
    }

    public static double[] mul(double[] a, double[] b) {
        double[] out = new double[9];
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                out[r * 3 + c] = a[r * 3] * b[c]
                        + a[r * 3 + 1] * b[3 + c]
                        + a[r * 3 + 2] * b[6 + c];
            }
        }
        return out;
    }

    public static double[] mulVec(double[] a, double[] v) {
        return new double[]{
                a[0] * v[0] + a[1] * v[1] + a[2] * v[2],
                a[3] * v[0] + a[4] * v[1] + a[5] * v[2],
                a[6] * v[0] + a[7] * v[1] + a[8] * v[2]};
    }

    public static double[] transpose(double[] a) {
        return new double[]{a[0], a[3], a[6], a[1], a[4], a[7], a[2], a[5], a[8]};
    }

    public static double[] toColumnMajor(double[] a) {
        return transpose(a);
    }

    // ==================================================================
    // 4x4 仿射（给"用多个 display 近似非仿射变形"用）
    // ==================================================================

    /** 由 3×3 线性部分 + 平移拼 4×4（行优先）。 */
    public static double[] affine(double[] linear, double tx, double ty, double tz) {
        return new double[]{
                linear[0], linear[1], linear[2], tx,
                linear[3], linear[4], linear[5], ty,
                linear[6], linear[7], linear[8], tz,
                0, 0, 0, 1};
    }

    public static double[] translate4(double x, double y, double z) {
        return affine(identity(), x, y, z);
    }

    /** 4×4 仿射矩阵相乘（行优先，最后一列参与平移）。 */
    public static double[] mul4(double[] a, double[] b) {
        double[] out = new double[16];
        for (int r = 0; r < 4; r++) {
            for (int c = 0; c < 4; c++) {
                out[r * 4 + c] = a[r * 4] * b[c]
                        + a[r * 4 + 1] * b[4 + c]
                        + a[r * 4 + 2] * b[8 + c]
                        + a[r * 4 + 3] * b[12 + c];
            }
        }
        return out;
    }

    /** 4×4 仿射矩阵 → display 的四个字段。 */
    public static Trs decomposeAffine(double[] m) {
        double[] linear = {
                m[0], m[1], m[2],
                m[4], m[5], m[6],
                m[8], m[9], m[10]};
        return decompose(new double[]{m[3], m[7], m[11]}, linear);
    }

    public static boolean isFinite4(double[] m) {
        for (double value : m) {
            if (!Double.isFinite(value)) return false;
        }
        return true;
    }

    public static boolean isFinite(double[] a) {
        for (double value : a) {
            if (!Double.isFinite(value)) return false;
        }
        return true;
    }

    // ==================================================================
    // 分解
    // ==================================================================

    /**
     * 把线性部分 {@code a} 与平移 {@code t} 拆成 display 的四个字段。
     *
     * @param translation 平移（已在实体局部坐标系，单位=方块）
     * @param a           3×3 线性部分（行优先），必须全部有限
     * @return 四个字段 + float 量化残差
     * @throws IllegalArgumentException {@code a} 含 NaN/Infinity
     */
    public static Trs decompose(double[] translation, double[] a) {
        if (!isFinite(a)) {
            throw new IllegalArgumentException("linear part contains NaN/Infinity");
        }
        double[] u = new double[9];
        double[] v = new double[9];
        double[] sigma = new double[3];
        svd3(a, u, sigma, v);

        // SVD 的 U/V 可能是反射（det=-1）。display 的两个字段都是四元数（只表示旋转），
        // 所以把符号吸收进 scale：翻一列并同时翻转对应奇异值，乘积不变。
        if (det(u) < 0) {
            flipColumn(u, 0);
            sigma[0] = -sigma[0];
        }
        if (det(v) < 0) {
            flipColumn(v, 0);
            sigma[0] = -sigma[0];
        }

        float[] left = quaternionFromMatrix(u);
        float[] right = quaternionFromMatrix(transpose(v));
        float[] scale = {(float) sigma[0], (float) sigma[1], (float) sigma[2]};
        float[] translationOut = {(float) translation[0], (float) translation[1], (float) translation[2]};

        // 自检：用"量化后的 float 字段"重建矩阵，与目标比较。
        double[] rebuilt = mul(mul(matrixFromQuaternion(left),
                diagonal(scale[0], scale[1], scale[2])), matrixFromQuaternion(right));
        return new Trs(translationOut, left, scale, right, maxAbsDiff(rebuilt, a));
    }

    /** 单向 Jacobi SVD：{@code a = u · diag(sigma) · vᵀ}，sigma ≥ 0。 */
    private static void svd3(double[] a, double[] u, double[] sigma, double[] v) {
        System.arraycopy(a, 0, u, 0, 9);
        for (int i = 0; i < 9; i++) {
            v[i] = (i % 4 == 0) ? 1.0 : 0.0;
        }
        for (int sweep = 0; sweep < 32; sweep++) {
            boolean rotated = false;
            for (int p = 0; p < 2; p++) {
                for (int q = p + 1; q < 3; q++) {
                    double alpha = columnNormSq(u, p);
                    double beta = columnNormSq(u, q);
                    double gamma = columnDot(u, p, q);
                    if (Math.abs(gamma) <= 1e-18 * Math.sqrt(alpha * beta)) {
                        continue;
                    }
                    rotated = true;
                    double zeta = (beta - alpha) / (2.0 * gamma);
                    double t = (zeta == 0.0)
                            ? 1.0
                            : Math.signum(zeta) / (Math.abs(zeta) + Math.sqrt(1.0 + zeta * zeta));
                    double c = 1.0 / Math.sqrt(1.0 + t * t);
                    double s = c * t;
                    rotateColumns(u, p, q, c, s);
                    rotateColumns(v, p, q, c, s);
                }
            }
            if (!rotated) break;
        }
        for (int j = 0; j < 3; j++) {
            sigma[j] = Math.sqrt(columnNormSq(u, j));
            if (sigma[j] > 1e-300) {
                for (int i = 0; i < 3; i++) {
                    u[i * 3 + j] /= sigma[j];
                }
            }
        }
    }

    private static void rotateColumns(double[] m, int p, int q, double c, double s) {
        for (int i = 0; i < 3; i++) {
            double colP = m[i * 3 + p];
            double colQ = m[i * 3 + q];
            m[i * 3 + p] = c * colP - s * colQ;
            m[i * 3 + q] = s * colP + c * colQ;
        }
    }

    private static double columnNormSq(double[] m, int column) {
        double sum = 0.0;
        for (int i = 0; i < 3; i++) {
            double value = m[i * 3 + column];
            sum += value * value;
        }
        return sum;
    }

    private static double columnDot(double[] m, int p, int q) {
        double sum = 0.0;
        for (int i = 0; i < 3; i++) {
            sum += m[i * 3 + p] * m[i * 3 + q];
        }
        return sum;
    }

    private static void flipColumn(double[] m, int column) {
        for (int i = 0; i < 3; i++) {
            m[i * 3 + column] = -m[i * 3 + column];
        }
    }

    static double det(double[] m) {
        return m[0] * (m[4] * m[8] - m[5] * m[7])
                - m[1] * (m[3] * m[8] - m[5] * m[6])
                + m[2] * (m[3] * m[7] - m[4] * m[6]);
    }

    static double maxAbsDiff(double[] a, double[] b) {
        double max = 0.0;
        for (int i = 0; i < 9; i++) {
            max = Math.max(max, Math.abs(a[i] - b[i]));
        }
        return max;
    }

    // ==================================================================
    // 四元数 <-> 旋转矩阵
    // ==================================================================

    /** 旋转矩阵（行优先）→ 四元数 [x, y, z, w]（Shepperd 方法）。 */
    static float[] quaternionFromMatrix(double[] m) {
        double m00 = m[0], m01 = m[1], m02 = m[2];
        double m10 = m[3], m11 = m[4], m12 = m[5];
        double m20 = m[6], m21 = m[7], m22 = m[8];
        double x, y, z, w;
        double trace = m00 + m11 + m22;
        if (trace > 0.0) {
            double s = 0.5 / Math.sqrt(trace + 1.0);
            w = 0.25 / s;
            x = (m21 - m12) * s;
            y = (m02 - m20) * s;
            z = (m10 - m01) * s;
        } else if (m00 > m11 && m00 > m22) {
            double s = 2.0 * Math.sqrt(1.0 + m00 - m11 - m22);
            w = (m21 - m12) / s;
            x = 0.25 * s;
            y = (m01 + m10) / s;
            z = (m02 + m20) / s;
        } else if (m11 > m22) {
            double s = 2.0 * Math.sqrt(1.0 + m11 - m00 - m22);
            w = (m02 - m20) / s;
            x = (m01 + m10) / s;
            y = 0.25 * s;
            z = (m12 + m21) / s;
        } else {
            double s = 2.0 * Math.sqrt(1.0 + m22 - m00 - m11);
            w = (m10 - m01) / s;
            x = (m02 + m20) / s;
            y = (m12 + m21) / s;
            z = 0.25 * s;
        }
        double norm = Math.sqrt(x * x + y * y + z * z + w * w);
        if (norm < 1e-12) {
            return new float[]{0f, 0f, 0f, 1f};
        }
        return new float[]{(float) (x / norm), (float) (y / norm), (float) (z / norm), (float) (w / norm)};
    }

    /** 四元数 [x, y, z, w] → 旋转矩阵（行优先）。 */
    static double[] matrixFromQuaternion(float[] q) {
        double x = q[0], y = q[1], z = q[2], w = q[3];
        double xx = x * x, yy = y * y, zz = z * z;
        double xy = x * y, xz = x * z, yz = y * z;
        double wx = w * x, wy = w * y, wz = w * z;
        return new double[]{
                1 - 2 * (yy + zz), 2 * (xy - wz), 2 * (xz + wy),
                2 * (xy + wz), 1 - 2 * (xx + zz), 2 * (yz - wx),
                2 * (xz - wy), 2 * (yz + wx), 1 - 2 * (xx + yy)};
    }
}
