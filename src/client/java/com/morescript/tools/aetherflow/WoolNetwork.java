package com.morescript.tools.aetherflow;

import com.morescript.jni.NativeAetherflow;
import com.morescript.jni.NativeLibLoader;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 羊毛收缩网络算法 v5 —— PBD(位置动力学)模拟, Kangaroo 同款路线:
 * 上端组 × 下端组 二分全连接 → 细分 → 约束求解迭代至均衡。
 *
 * 粒子系统:每条线 segments+1 个粒子,两端端点固定。
 * 每帧:
 *   ① 跨线吸引外力:不同线粒子对(距离 < rAtt)短程吸引(Verlet 加速度项)
 *   ② Verlet 积分:next = pos + (pos−prev)·damping + F(阻尼 0.9)
 *   ③ 约束投影(高斯-赛德尔迭代,位置直接修正,不累积速度 → 无振荡不爆炸):
 *      - 距离约束:同线相邻粒子对保持段长(端点固定)
 *      - 弯曲约束:同线三连点保持 180° 直线(防折叠,根治毛线球)
 *      - 碰撞约束:不同线粒子对距离 < 2r 各推开一半(防束内重叠)
 *   ④ 收敛:帧内总位移 < ε → 全部线不再变化 = 均衡态
 *
 * PBD 约束投影对高细分(小段长)天然稳定,无需物理/输出解耦。
 * 元球:每个细分点一个源,统一半径(密集区由线束靠拢天然形成)。
 */
public final class WoolNetwork {

    /** 一条线:pts 3*(segments+1) 交错 (x,y,z),首=上端锚点,末=下端锚点。 */
    public static final class Line {
        public double[] pts;

        Line(double[] pts) {
            this.pts = pts;
        }
    }

    /** Verlet 阻尼系数(每帧速度衰减;稳态速度 = F/(1−damping),0.7 下 F 0.3 → 1 格/帧)。 */
    private static final double DAMPING = 0.7;

    /** 单粒子单帧最大外力加速度(格)。 */
    private static final double MAX_ACCEL = 0.2;

    /** 单粒子单帧最大位移(格),速度钳制防过冲。 */
    private static final double MAX_STEP = 0.3;

    /** 收敛判据:帧内平均每粒子位移小于该值(方块单位)。 */
    private static final double CONVERGE_EPS = 0.02;

    /** 约束求解轮数(高斯-赛德尔,每帧)。 */
    private static final int SOLVER_ITERATIONS = 4;

    private WoolNetwork() {}

    /**
     * 计算羊毛收缩网络(PBD 动力学模拟)。
     * Rust 并行加速优先(aetherflow_jni);DLL 缺失/异常自动回退 Java 参考实现
     * (两者确定性同构,逐位一致)。
     * @param topPts    上端组点 3*m 交错 (x,y,z)
     * @param bottomPts 下端组点 3*n 交错 (x,y,z)
     * @param segments  每条线细分段数(>=2)
     * @param maxFrames 最大模拟帧数(收敛通常提前停止)
     * @param spring    距离约束强度(0..1, 约束投影比例; 1=刚硬)
     * @param bend      弯曲约束强度(0..0.5, 三连点拉直比例; 防折叠)
     * @param attraction 跨线吸引强度(0.01..0.2, 短程吸引加速度)
     * @param attractionRadius 吸引半径 rAtt
     * @param repulsion 碰撞推开强度(0.05..1)
     * @param repulsionRadius 粒子碰撞半径(束间距基准, 间距≈2r)
     * @param repelPts  排斥点 4*k 交错 (x,y,z,r):路径绕开预留区域(纯规划约束,不参与输出)
     * @param repelStrength 排斥强度(0.05..1)
     */
    public static Line[] compute(double[] topPts, double[] bottomPts,
            int segments, int maxFrames,
            double spring, double bend,
            double attraction, double attractionRadius,
            double repulsion, double repulsionRadius,
            double[] repelPts, double repelStrength) {
        try {
        // 26.2 FFM 迁移：原生库加载已由 com.morescript.ffm.NativeLibraryLoader
        // 惰性完成，无需在此预热。
            if (NativeLibLoader.isAetherflowLoaded()) {
                double[] flat = NativeAetherflow.simulate(topPts, bottomPts, segments, maxFrames,
                    spring, bend, attraction, attractionRadius, repulsion, repulsionRadius,
                    repelPts, repelStrength);
                if (flat != null) {
                    Line[] decoded = decodeLines(flat, topPts.length / 3 * bottomPts.length / 3, segments);
                    if (decoded != null) return decoded;
                }
            }
        } catch (Throwable t) {
            // DLL 缺失/异常 → 回退 Java 参考实现
        }
        return computeJava(topPts, bottomPts, segments, maxFrames,
            spring, bend, attraction, attractionRadius, repulsion, repulsionRadius,
            repelPts, repelStrength);
    }

    /** Rust 平铺输出 → Line[](失败返回 null)。 */
    private static Line[] decodeLines(double[] flat, int lineCount, int outSeg) {
        int perLine = (outSeg + 1) * 3;
        if (flat.length != lineCount * perLine) return null;
        Line[] out = new Line[lineCount];
        for (int i = 0; i < lineCount; i++) {
            double[] pts = new double[perLine];
            System.arraycopy(flat, i * perLine, pts, 0, perLine);
            out[i] = new Line(pts);
        }
        return out;
    }

    /** Java 参考实现(确定性同构;Rust 逐位复刻本实现)。 */
    private static Line[] computeJava(double[] topPts, double[] bottomPts,
            int segments, int maxFrames,
            double spring, double bend,
            double attraction, double attractionRadius,
            double repulsion, double repulsionRadius,
            double[] repelPts, double repelStrength) {
        int m = topPts.length / 3, n = bottomPts.length / 3;
        segments = Math.max(2, segments);
        int maxOutSeg = segments;   // 用户输出精度(细分目标)

        // 物理迭代段数与输出解耦:物理固定 ≤16 段(段长 ≥1 格,粒子密度受控,
        // 碰撞/约束稳定),高细分只影响输出密度(迭代完成后插值细分)。
        int physSeg = Math.min(segments, 16);
        segments = physSeg;   // 迭代统一用物理段数

        // 1. 全连接 + 细分(线性插值初始化)
        int lineCount = m * n;
        List<Line> lines = new ArrayList<>(lineCount);
        double[][][] pos = new double[lineCount][segments + 1][3];
        double[][][] prev = new double[lineCount][segments + 1][3];
        double[][] restLen = new double[lineCount][segments];   // 各段初始长度
        int idx = 0;
        for (int i = 0; i < m; i++) {
            double ax = topPts[i * 3], ay = topPts[i * 3 + 1], az = topPts[i * 3 + 2];
            for (int j = 0; j < n; j++) {
                double bx = bottomPts[j * 3], by = bottomPts[j * 3 + 1], bz = bottomPts[j * 3 + 2];
                double[] pts = new double[(segments + 1) * 3];
                for (int k = 0; k <= segments; k++) {
                    double t = (double) k / segments;
                    pts[k * 3] = ax + (bx - ax) * t;
                    pts[k * 3 + 1] = ay + (by - ay) * t;
                    pts[k * 3 + 2] = az + (bz - az) * t;
                    pos[idx][k][0] = pts[k * 3];
                    pos[idx][k][1] = pts[k * 3 + 1];
                    pos[idx][k][2] = pts[k * 3 + 2];
                    prev[idx][k][0] = pts[k * 3];
                    prev[idx][k][1] = pts[k * 3 + 1];
                    prev[idx][k][2] = pts[k * 3 + 2];
                }
                double dx = bx - ax, dy = by - ay, dz = bz - az;
                double len = Math.sqrt(dx * dx + dy * dy + dz * dz) / segments;
                if (len < 1e-9) len = 1e-9;
                for (int k = 0; k < segments; k++) restLen[idx][k] = len;
                lines.add(new Line(pts));
                idx++;
            }
        }

        int total = lineCount * (segments + 1);
        if (total <= 0) return lines.toArray(new Line[0]);
        double rAtt = Math.max(attractionRadius, 0.5);
        double rCollide = Math.max(repulsionRadius, 0.25);
        double[][][] force = new double[lineCount][segments + 1][3];   // 外力加速度(每帧积分时清零)

        // 2. 帧循环(Verlet + 约束投影)
        for (int frame = 0; frame < maxFrames; frame++) {
            double moved = 0.0;

            // ① 跨线吸引外力(不同线粒子对,短程;桶查找)—— 累积到 force,积分时作为加速度。
            //    与碰撞互补:仅在 d ∈ [2r, rAtt] 生效(碰撞距离内由碰撞主导,交叉点稳定分开,
            //    消除"吸引vs碰撞"结构性振荡)。
            //    确定性参考(与 Rust 并行版同构):每粒子遍历自身 27 邻域、只累加自己的力;
            //    力 ×2 等效原"cell 遍历双写"(每对双向各贡献一次);累加序列 = 邻域序,逐位可复现。
            if (attraction > 0) {
                double minD = rCollide * 2.0;
                double minD2 = minD * minD;
                Map<Long, List<int[]>> buckets = new HashMap<>();
                double invR = 1.0 / rAtt;
                for (int li = 0; li < lineCount; li++) {
                    for (int k = 1; k < segments; k++) {
                        long key = bucketKey(pos[li][k][0] * invR, pos[li][k][1] * invR, pos[li][k][2] * invR);
                        buckets.computeIfAbsent(key, x -> new ArrayList<>()).add(new int[] { li, k });
                    }
                }
                double f2 = -2.0 * attraction;   // 等效原每对双处理(浮点末位差,双端同构一致)
                for (int li = 0; li < lineCount; li++) {
                    for (int k = 1; k < segments; k++) {
                        double[] pa = pos[li][k];
                        double[] fa = force[li][k];
                        long key = bucketKey(pa[0] * invR, pa[1] * invR, pa[2] * invR);
                        long bx = key & 0xFFFFF, by = (key >> 20) & 0xFFFFF, bz = key >> 40;
                        for (int dz = -1; dz <= 1; dz++) {
                            for (int dy = -1; dy <= 1; dy++) {
                                for (int dx = -1; dx <= 1; dx++) {
                                    List<int[]> near = buckets.get(((bz + dz) << 40) | ((by + dy) << 20) | (bx + dx));
                                    if (near == null) continue;
                                    for (int[] b : near) {
                                        if (li == b[0]) continue;          // 同线零作用
                                        double[] pb = pos[b[0]][b[1]];
                                        double ddx = pa[0] - pb[0], ddy = pa[1] - pb[1], ddz = pa[2] - pb[2];
                                        double d2 = ddx * ddx + ddy * ddy + ddz * ddz;
                                        if (d2 >= rAtt * rAtt || d2 <= minD2 || d2 < 1e-12) continue;
                                        double d = Math.sqrt(d2);
                                        double f = f2 * (rAtt - d) / d;   // 负值=吸引(近强远弱短程吸附)
                                        fa[0] += ddx * f;
                                        fa[1] += ddy * f;
                                        fa[2] += ddz * f;
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // ② Verlet 积分:next = pos + (pos−prev)·damping + force(限幅), 端点固定
            for (int li = 0; li < lineCount; li++) {
                for (int k = 1; k < segments; k++) {
                    double[] p = pos[li][k], pv = prev[li][k], f = force[li][k];
                    double fx = f[0], fy = f[1], fz = f[2];
                    double fl = Math.sqrt(fx * fx + fy * fy + fz * fz);
                    if (fl > MAX_ACCEL) {
                        double s = MAX_ACCEL / fl;
                        fx *= s; fy *= s; fz *= s;
                    }
                    double nx = p[0] + (p[0] - pv[0]) * DAMPING + fx;
                    double ny = p[1] + (p[1] - pv[1]) * DAMPING + fy;
                    double nz = p[2] + (p[2] - pv[2]) * DAMPING + fz;
                    double dx = nx - p[0], dy = ny - p[1], dz = nz - p[2];
                    double spd = Math.sqrt(dx * dx + dy * dy + dz * dz);
                    if (spd > MAX_STEP) {
                        double s = MAX_STEP / spd;
                        nx = p[0] + dx * s;
                        ny = p[1] + dy * s;
                        nz = p[2] + dz * s;
                    }
                    pv[0] = p[0]; pv[1] = p[1]; pv[2] = p[2];
                    p[0] = nx; p[1] = ny; p[2] = nz;
                    f[0] = 0; f[1] = 0; f[2] = 0;   // 清零(供下一帧)
                }
            }

            // ③ 约束投影(高斯-赛德尔轮)
            for (int s = 0; s < SOLVER_ITERATIONS; s++) {
                // 距离约束:同线相邻粒子对保持段长(端点固定)
                for (int li = 0; li < lineCount; li++) {
                    for (int k = 0; k < segments; k++) {
                        double[] p1 = pos[li][k], p2 = pos[li][k + 1];
                        double ddx = p2[0] - p1[0], ddy = p2[1] - p1[1], ddz = p2[2] - p1[2];
                        double d = Math.sqrt(ddx * ddx + ddy * ddy + ddz * ddz) + 1e-9;
                        double corr = (d - restLen[li][k]) / d * spring;   // 距离约束强度(默认1.0刚性)
                        if (k == 0) {          // p1 = 上端锚点,固定
                            p2[0] -= ddx * corr; p2[1] -= ddy * corr; p2[2] -= ddz * corr;
                        } else if (k == segments - 1) {   // p2 = 下端锚点,固定
                            p1[0] += ddx * corr; p1[1] += ddy * corr; p1[2] += ddz * corr;
                        } else {
                            p1[0] += ddx * corr * 0.5; p1[1] += ddy * corr * 0.5; p1[2] += ddz * corr * 0.5;
                            p2[0] -= ddx * corr * 0.5; p2[1] -= ddy * corr * 0.5; p2[2] -= ddz * corr * 0.5;
                        }
                    }
                }
                // 弯曲约束:三连点垂足投影(把 b 投影到 a-c 直线上,保持弧长位置;
                // 标准 PBD bending constraint,防折叠;端点不参与)
                if (bend > 0) {
                    for (int li = 0; li < lineCount; li++) {
                        for (int k = 1; k < segments; k++) {
                            double[] a = pos[li][k - 1], b = pos[li][k], c = pos[li][k + 1];
                            double ax = c[0] - a[0], ay = c[1] - a[1], az = c[2] - a[2];
                            double al2 = ax * ax + ay * ay + az * az;
                            if (al2 < 1e-12) continue;
                            double t = ((b[0] - a[0]) * ax + (b[1] - a[1]) * ay + (b[2] - a[2]) * az) / al2;
                            if (t < 0.0) t = 0.0; else if (t > 1.0) t = 1.0;
                            double px = a[0] + ax * t, py = a[1] + ay * t, pz = a[2] + az * t;
                            b[0] += (px - b[0]) * bend;
                            b[1] += (py - b[1]) * bend;
                            b[2] += (pz - b[2]) * bend;
                        }
                    }
                }
                // 碰撞约束:不同线粒子对距离 < 2r 各推开一半(桶查找;桶 cell = 碰撞距离,27 邻域完整覆盖;
                // repulsionRadius=0 时关闭碰撞)。桶按 key 排序遍历 → 确定性顺序(与 Rust 串行同构,逐位可复现)
                if (repulsion > 0 && repulsionRadius > 0) {
                    double minD = rCollide * 2.0;
                    Map<Long, List<int[]>> buckets = new HashMap<>();
                    double invC = 1.0 / minD;
                    for (int li = 0; li < lineCount; li++) {
                        for (int k = 1; k < segments; k++) {
                            long key = bucketKey(pos[li][k][0] * invC, pos[li][k][1] * invC, pos[li][k][2] * invC);
                            buckets.computeIfAbsent(key, x -> new ArrayList<>()).add(new int[] { li, k });
                        }
                    }
                    List<Map.Entry<Long, List<int[]>>> entries = new ArrayList<>(buckets.entrySet());
                    entries.sort(Map.Entry.comparingByKey());
                    for (Map.Entry<Long, List<int[]>> e : entries) {
                        long key = e.getKey();
                        List<int[]> cell = e.getValue();
                        long bx = key & 0xFFFFF, by = (key >> 20) & 0xFFFFF, bz = key >> 40;
                        for (int dz = -1; dz <= 1; dz++) {
                            for (int dy = -1; dy <= 1; dy++) {
                                for (int dx = -1; dx <= 1; dx++) {
                                    List<int[]> near = buckets.get(((bz + dz) << 40) | ((by + dy) << 20) | (bx + dx));
                                    if (near == null) continue;
                                    for (int[] a : cell) {
                                        double[] pa = pos[a[0]][a[1]];
                                        for (int[] b : near) {
                                            if (a[0] == b[0]) continue;          // 同线零作用
                                            if (a[0] > b[0]) continue;           // 每对一次
                                            double[] pb = pos[b[0]][b[1]];
                                            double ddx = pa[0] - pb[0], ddy = pa[1] - pb[1], ddz = pa[2] - pb[2];
                                            double d2 = ddx * ddx + ddy * ddy + ddz * ddz;
                                            if (d2 >= minD * minD || d2 < 1e-12) continue;
                                            double d = Math.sqrt(d2);
                                            double push = (minD - d) / d * 0.5 * repulsion;
                                            pa[0] += ddx * push; pa[1] += ddy * push; pa[2] += ddz * push;
                                            pb[0] -= ddx * push; pb[1] -= ddy * push; pb[2] -= ddz * push;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                // 排斥场约束:粒子在排斥球内 → 沿径向推出 × 强度(规划留空,与碰撞并列稳定)
                if (repelPts != null && repelPts.length >= 4 && repelStrength > 0) {
                    for (int li = 0; li < lineCount; li++) {
                        for (int k = 1; k < segments; k++) {
                            double[] p = pos[li][k];
                            for (int ri = 0; ri < repelPts.length; ri += 4) {
                                double rx = repelPts[ri], ry = repelPts[ri + 1], rz = repelPts[ri + 2];
                                double rr = repelPts[ri + 3];
                                double ddx = p[0] - rx, ddy = p[1] - ry, ddz = p[2] - rz;
                                double d2 = ddx * ddx + ddy * ddy + ddz * ddz;
                                if (d2 >= rr * rr) continue;
                                double d = Math.sqrt(d2);
                                double push;
                                if (d < 1e-6) {
                                    push = rr * repelStrength;
                                    ddx = 1.0; ddy = 0.0; ddz = 0.0;
                                } else {
                                    push = (rr - d) * repelStrength / d;
                                }
                                p[0] += ddx * push;
                                p[1] += ddy * push;
                                p[2] += ddz * push;
                            }
                        }
                    }
                }
            }

            // ④ 位移统计 + 收敛判据
            for (int li = 0; li < lineCount; li++) {
                for (int k = 1; k < segments; k++) {
                    double[] p = pos[li][k], pv = prev[li][k];
                    double dx = p[0] - pv[0], dy = p[1] - pv[1], dz = p[2] - pv[2];
                    moved += Math.sqrt(dx * dx + dy * dy + dz * dz);
                }
            }
            if (moved < CONVERGE_EPS * total) break;   // 全部线不再变化 = 均衡
        }

        // 物理结果写回
        for (int li = 0; li < lineCount; li++) {
            double[] pts = lines.get(li).pts;
            for (int k = 0; k <= segments; k++) {
                pts[k * 3] = pos[li][k][0];
                pts[k * 3 + 1] = pos[li][k][1];
                pts[k * 3 + 2] = pos[li][k][2];
            }
        }

        // 细分到用户精度(线性插值,物理段 → 输出段)
        int outSeg = maxOutSeg;
        if (outSeg > physSeg) {
            for (int li = 0; li < lineCount; li++) {
                double[] src = lines.get(li).pts;
                double[] dst = new double[(outSeg + 1) * 3];
                for (int k = 0; k <= outSeg; k++) {
                    double u = (double) k * physSeg / outSeg;
                    int i0 = (int) u;
                    if (i0 >= physSeg) i0 = physSeg - 1;
                    double f = u - i0;
                    dst[k * 3] = src[i0 * 3] + (src[(i0 + 1) * 3] - src[i0 * 3]) * f;
                    dst[k * 3 + 1] = src[i0 * 3 + 1] + (src[(i0 + 1) * 3 + 1] - src[i0 * 3 + 1]) * f;
                    dst[k * 3 + 2] = src[i0 * 3 + 2] + (src[(i0 + 1) * 3 + 2] - src[i0 * 3 + 2]) * f;
                }
                lines.get(li).pts = dst;
            }
        }

        // 尖刺后处理:迭代冲突(碰撞vs弯曲)可能遗留"反向段"折叠点,直接拉直消除
        fixSpikes(lines, outSeg);

        return lines.toArray(new Line[0]);
    }

    /** 尖刺修复:相邻段夹角 > 90°(cos<0)的折点,向两侧中点投影拉直,多轮收敛。 */
    private static void fixSpikes(List<Line> lines, int segments) {
        for (int pass = 0; pass < 6; pass++) {
            boolean fixed = false;
            for (Line line : lines) {
                double[] p = line.pts;
                for (int k = 1; k < segments; k++) {
                    double ax = p[k * 3] - p[(k - 1) * 3];
                    double ay = p[k * 3 + 1] - p[(k - 1) * 3 + 1];
                    double az = p[k * 3 + 2] - p[(k - 1) * 3 + 2];
                    double bx = p[(k + 1) * 3] - p[k * 3];
                    double by = p[(k + 1) * 3 + 1] - p[k * 3 + 1];
                    double bz = p[(k + 1) * 3 + 2] - p[k * 3 + 2];
                    double la = Math.sqrt(ax * ax + ay * ay + az * az) + 1e-9;
                    double lb = Math.sqrt(bx * bx + by * by + bz * bz) + 1e-9;
                    double cos = (ax * bx + ay * by + az * bz) / (la * lb);
                    if (cos < 0.0) {
                        p[k * 3] = (p[(k - 1) * 3] + p[(k + 1) * 3]) * 0.5;
                        p[k * 3 + 1] = (p[(k - 1) * 3 + 1] + p[(k + 1) * 3 + 1]) * 0.5;
                        p[k * 3 + 2] = (p[(k - 1) * 3 + 2] + p[(k + 1) * 3 + 2]) * 0.5;
                        fixed = true;
                    }
                }
            }
            if (!fixed) break;
        }
    }

    /** 3D 桶键(分辨率 20bit/轴)。 */
    private static long bucketKey(double bx, double by, double bz) {
        long lx = (long) Math.floor(bx) & 0xFFFFF;
        long ly = (long) Math.floor(by) & 0xFFFFF;
        long lz = (long) Math.floor(bz) & 0xFFFFF;
        return (lz << 40) | (ly << 20) | lx;
    }
}
