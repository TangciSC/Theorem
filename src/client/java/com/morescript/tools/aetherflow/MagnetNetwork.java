package com.morescript.tools.aetherflow;

import com.morescript.jni.NativeLibLoader;
import com.morescript.jni.NativeMagnet;

/**
 * 磁场线网络(以太流·磁场线模式):
 * N-S 磁极(点磁荷场 1/r^D)→ 正极球面自动发射 N 条场线
 * (斐波那契分布,RK4 积分,方向 × 步长格)→ 曲线束。
 *
 * 确定性:场采样按磁极固定序求和;RK4 固定序;每场线独立 → Rust rayon 完美并行,
 * Java 参考与 Rust(magnet_lib)逐位一致;DLL 缺失回退本实现。
 */
public final class MagnetNetwork {

    /** 一条场线:pts 3*n 交错 (x,y,z),首 = 种子点。 */
    public static final class Line {
        public double[] pts;

        Line(double[] pts) {
            this.pts = pts;
        }
    }

    /** 软核半径(防磁极奇异点爆炸)。 */
    private static final double SOFT_CORE = 0.5;
    /** 种子球半径 = 极距 × 此比例(起点在捕获半径外)。 */
    private static final double SEED_RATIO = 0.08;
    /** 捕获半径 = 极距 × 此比例(到达对极终止)。 */
    private static final double CAPTURE_RATIO = 0.05;
    /** 场弱终止阈值。 */
    private static final double FIELD_EPS = 1e-9;

    private MagnetNetwork() {}

    /**
     * 计算磁场线(Rust 并行优先,失败回退 Java 参考)。
     * @param poles     磁极 4*k 交错 (x,y,z,strength) 强度正 = N 极(发射),负 = S 极(收线)
     * @param repelPts  排斥区 4*k 交错 (x,y,z,r),可为 null
     * @param domain    域 6 元组 minX,minY,minZ,maxX,maxY,maxZ(出界终止)
     * @param decay     衰减指数 D(默认 2 = 物理 1/r²)
     * @param density   每极场线条数
     * @param step      积分步长(格)
     * @param maxSteps  步数上限
     */
    public static Line[] fieldLines(double[] poles, double[] repelPts,
            double[] domain, int decay, int density,
            double step, int maxSteps) {
        try {
        // 26.2 FFM 迁移：原生库加载已由 com.morescript.ffm.NativeLibraryLoader
        // 惰性完成，无需在此预热。
            if (NativeLibLoader.isMagnetLoaded()) {
                double[] flat = NativeMagnet.fieldLines(poles, repelPts, domain, decay, density, step, maxSteps);
                if (flat != null) {
                    Line[] decoded = decodeLines(flat);
                    if (decoded != null) return decoded;
                }
            }
        } catch (Throwable t) {
            // magnet DLL 缺失/异常 → 回退 Java 参考
        }
        return fieldLinesJava(poles, repelPts, domain, decay, density, step, maxSteps);
    }

    /** Rust 平铺输出([lineCount, len0..lenN-1, pts...])→ Line[](失败返回 null)。 */
    private static Line[] decodeLines(double[] flat) {
        if (flat.length < 1) return null;
        int lineCount = (int) flat[0];
        if (flat.length < 1 + lineCount) return null;
        Line[] out = new Line[lineCount];
        int off = 1 + lineCount;
        for (int i = 0; i < lineCount; i++) {
            int n = (int) flat[1 + i];
            if (n < 0 || off + n * 3 > flat.length) return null;
            double[] pts = new double[n * 3];
            System.arraycopy(flat, off, pts, 0, n * 3);
            out[i] = new Line(pts);
            off += n * 3;
        }
        return out;
    }

    /** 整数幂(与 Rust powi 连乘逐位一致;Math.pow 走 fdlibm 会有 ulp 分歧,破坏逐位一致)。 */
    private static double ipow(double base, int exp) {
        double r = 1.0;
        for (int i = 0; i < exp; i++) r *= base;
        return r;
    }

    /** 磁场采样(点磁荷模型 C·r̂/r^D,软核;磁极固定序求和,与 Rust 同构)。 */
    private static void sampleField(double[] poles, int decay, double px, double py, double pz, double[] out) {
        double bx = 0, by = 0, bz = 0;
        for (int i = 0; i < poles.length; i += 4) {
            double cx = poles[i], cy = poles[i + 1], cz = poles[i + 2];
            double c = poles[i + 3];
            double dx = px - cx, dy = py - cy, dz = pz - cz;
            double r = Math.sqrt(dx * dx + dy * dy + dz * dz);
            double re = Math.max(r, SOFT_CORE);
            double inv = 1.0 / ipow(re, decay + 1);
            bx += c * dx * inv;
            by += c * dy * inv;
            bz += c * dz * inv;
        }
        out[0] = bx;
        out[1] = by;
        out[2] = bz;
    }

    /** Java 参考实现(与 Rust magnet_lib 同构)。 */
    private static Line[] fieldLinesJava(double[] poles, double[] repelPts,
            double[] domain, int decay, int density,
            double step, int maxSteps) {
        if (maxSteps <= 0) maxSteps = 1;
        if (density <= 0) density = 1;
        if (decay <= 0) decay = 1;   // 与 JNI 钳制对称
        int k = poles.length / 4;
        if (k == 0) return new Line[0];

        // 极距(最小磁极间距;单极用 16 兜底)
        double poleDist = 16.0;
        for (int i = 0; i < k; i++) {
            for (int j = i + 1; j < k; j++) {
                double dx = poles[i * 4] - poles[j * 4];
                double dy = poles[i * 4 + 1] - poles[j * 4 + 1];
                double dz = poles[i * 4 + 2] - poles[j * 4 + 2];
                double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (d > 0.01 && d < poleDist) poleDist = d;
            }
        }
        double seedR = poleDist * SEED_RATIO;
        double captureR = poleDist * CAPTURE_RATIO;
        double captureR2 = captureR * captureR;

        // 种子:正强度极(发射源)周围斐波那契球面均匀分布
        java.util.List<double[]> seeds = new java.util.ArrayList<>();
        double golden = Math.PI * (3.0 - Math.sqrt(5.0));
        for (int i = 0; i < k; i++) {
            double c = poles[i * 4 + 3];
            if (c <= 0) continue;   // 仅 N 极发射
            double px = poles[i * 4], py = poles[i * 4 + 1], pz = poles[i * 4 + 2];
            for (int s = 0; s < density; s++) {
                double y = 1.0 - (s + 0.5) / density * 2.0;
                double rr = Math.sqrt(Math.max(0.0, 1.0 - y * y));
                double th = s * golden;
                seeds.add(new double[]{
                    px + rr * Math.cos(th) * seedR,
                    py + y * seedR,
                    pz + rr * Math.sin(th) * seedR
                });
            }
        }
        if (seeds.isEmpty()) return new Line[0];

        double[] v1 = new double[3], v2 = new double[3], v3 = new double[3], v4 = new double[3];
        double[] p2 = new double[3], p3 = new double[3], p4 = new double[3];
        Line[] out = new Line[seeds.size()];
        for (int si = 0; si < seeds.size(); si++) {
            double[] sp = seeds.get(si);
            double px = sp[0], py = sp[1], pz = sp[2];
            double[] pts = new double[maxSteps * 3];
            pts[0] = px;
            pts[1] = py;
            pts[2] = pz;
            int n = 1;
            for (int j = 1; j < maxSteps; j++) {
                // RK4:方向 × step(与流线同构)
                sampleField(poles, decay, px, py, pz, v1);
                double l1 = Math.sqrt(v1[0] * v1[0] + v1[1] * v1[1] + v1[2] * v1[2]);
                if (l1 < FIELD_EPS) break;
                double k1x = v1[0] / l1 * step, k1y = v1[1] / l1 * step, k1z = v1[2] / l1 * step;
                p2[0] = px + k1x * 0.5;
                p2[1] = py + k1y * 0.5;
                p2[2] = pz + k1z * 0.5;
                sampleField(poles, decay, p2[0], p2[1], p2[2], v2);
                double l2 = Math.sqrt(v2[0] * v2[0] + v2[1] * v2[1] + v2[2] * v2[2]);
                double k2x = l2 < FIELD_EPS ? 0 : v2[0] / l2 * step;
                double k2y = l2 < FIELD_EPS ? 0 : v2[1] / l2 * step;
                double k2z = l2 < FIELD_EPS ? 0 : v2[2] / l2 * step;
                p3[0] = px + k2x * 0.5;
                p3[1] = py + k2y * 0.5;
                p3[2] = pz + k2z * 0.5;
                sampleField(poles, decay, p3[0], p3[1], p3[2], v3);
                double l3 = Math.sqrt(v3[0] * v3[0] + v3[1] * v3[1] + v3[2] * v3[2]);
                double k3x = l3 < FIELD_EPS ? 0 : v3[0] / l3 * step;
                double k3y = l3 < FIELD_EPS ? 0 : v3[1] / l3 * step;
                double k3z = l3 < FIELD_EPS ? 0 : v3[2] / l3 * step;
                p4[0] = px + k3x;
                p4[1] = py + k3y;
                p4[2] = pz + k3z;
                sampleField(poles, decay, p4[0], p4[1], p4[2], v4);
                double l4 = Math.sqrt(v4[0] * v4[0] + v4[1] * v4[1] + v4[2] * v4[2]);
                double k4x = l4 < FIELD_EPS ? 0 : v4[0] / l4 * step;
                double k4y = l4 < FIELD_EPS ? 0 : v4[1] / l4 * step;
                double k4z = l4 < FIELD_EPS ? 0 : v4[2] / l4 * step;
                px += (k1x + 2.0 * k2x + 2.0 * k3x + k4x) / 6.0;
                py += (k1y + 2.0 * k2y + 2.0 * k3y + k4y) / 6.0;
                pz += (k1z + 2.0 * k2z + 2.0 * k3z + k4z) / 6.0;
                // 终止:到达磁极(捕获半径内)
                boolean captured = false;
                for (int i = 0; i < k; i++) {
                    double dx = px - poles[i * 4], dy = py - poles[i * 4 + 1], dz = pz - poles[i * 4 + 2];
                    if (dx * dx + dy * dy + dz * dz < captureR2) {
                        captured = true;
                        break;
                    }
                }
                if (captured) break;
                // 出界终止
                if (px < domain[0] || px > domain[3] || py < domain[1] || py > domain[4]
                    || pz < domain[2] || pz > domain[5]) break;
                // 排斥球内终止
                if (repelPts != null && repelPts.length >= 4) {
                    boolean inside = false;
                    for (int ri = 0; ri < repelPts.length; ri += 4) {
                        double rx = repelPts[ri], ry = repelPts[ri + 1], rz = repelPts[ri + 2];
                        double rr = repelPts[ri + 3];
                        double dx = px - rx, dy = py - ry, dz = pz - rz;
                        if (dx * dx + dy * dy + dz * dz < rr * rr) {
                            inside = true;
                            break;
                        }
                    }
                    if (inside) break;
                }
                pts[n * 3] = px;
                pts[n * 3 + 1] = py;
                pts[n * 3 + 2] = pz;
                n++;
            }
            double[] trimmed = new double[n * 3];
            System.arraycopy(pts, 0, trimmed, 0, n * 3);
            out[si] = new Line(trimmed);
        }
        return out;
    }
}
