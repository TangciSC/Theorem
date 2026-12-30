package com.morescript.tools.tree;

import com.morescript.tools.shared.CurveMath;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * 空间殖民算法（Space Colonization，Runions et al. 2007）生成树枝干骨架。
 *
 * <h2>与 LineTool 树枝内核的区别</h2>
 * LineTool 的 {@code buildForked/growTwig} 是「沿主干按间距发侧枝 + 递归分叉」，
 * 形态可控但树冠轮廓来自参数；本类改为**吸引点驱动**：先按树冠形状撒吸引点，
 * 枝条朝最近吸引点生长并逐个「吃掉」它们，因此树冠轮廓由吸引点分布直接决定，
 * 更适合程序化树。
 *
 * <h2>主干如何保持可控</h2>
 * 空间殖民本身只长枝条。为了让 gizmo 控制点真正决定主干走向，这里：
 * <ol>
 *   <li>用 gizmo 控制点做 Catmull-Rom 样条，采样成**固定主干骨架**（半径按锥度通道）；</li>
 *   <li>只从主干 {@code branchStart} 以上的节点开始空间殖民长侧枝；</li>
 *   <li>主干附近的吸引点先被吸收，避免侧枝扎进树干。</li>
 * </ol>
 *
 * <h2>半径</h2>
 * 枝条用管道模型回推：{@code r_parent^n = Σ r_child^n}（默认 n=2.2），
 * 末梢取 {@link TreeParams#minRadius}；主干取「样条锥度半径」与「管道回推半径」的较大者。
 *
 * <p>全部随机数来自单一 {@link Random}（种子由控制点 + 用户种子派生），
 * 因此同一组控制点/参数生成**逐位相同**的树（预览与执行一致、可复现）。
 */
public final class SpaceColonization {

    private SpaceColonization() {
    }

    /** 生成骨架；控制点不足 2 个返回 {@code null}。 */
    public static TreeSkeleton grow(List<Vec3> gizmos, TreeParams p) {
        if (gizmos == null || gizmos.size() < 2) {
            return null;
        }
        long seed = p.seed != 0 ? (long) p.seed : deriveSeed(gizmos);
        Random rnd = new Random(seed);

        TreeSkeleton sk = new TreeSkeleton();

        // ---------- 1. 主干（gizmo 样条） ----------
        List<Vec3> ctrl = new ArrayList<>(gizmos);
        List<Vec3> trunkPts = sampleTrunk(ctrl, Math.max(2, Math.min(32, p.trunkSplineSteps)));
        int trunkCount = trunkPts.size();
        int[] trunkIdx = new int[trunkCount];
        double rootY = trunkPts.get(0).y;
        double topY = trunkPts.get(trunkCount - 1).y;
        double trunkHeight = Math.max(1.0, Math.abs(topY - rootY));
        for (int i = 0; i < trunkCount; i++) {
            double t = i / (double) (trunkCount - 1);
            double taper = 1.0 - (1.0 - p.trunkTaper) * t;
            double flare = 1.0 + p.rootFlare * Math.pow(1.0 - t, 2.5);
            float r = (float) Math.max(p.minRadius, p.trunkRadius * taper * flare);
            Vec3 v = trunkPts.get(i);
            trunkIdx[i] = sk.add(new TreeSkeleton.Node(v.x, v.y, v.z, r,
                i == 0 ? -1 : trunkIdx[i - 1], i, true));
        }
        Vec3 top = trunkPts.get(trunkCount - 1);
        Vec3 crownCenter = top.add(0.0, p.crownLift, 0.0);

        // ---------- 2. 树冠吸引点 ----------
        Vec3 light = lightDirection(p);
        List<Vec3> attrs = new ArrayList<>(Math.max(1, p.attractorCount));
        for (int i = 0; i < p.attractorCount; i++) {
            Vec3 a = sampleCrown(rnd, crownCenter, p);
            if (a == null) continue;
            if (p.shadeSparse > 1e-4) {
                Vec3 rel = a.subtract(crownCenter);
                if (rel.lengthSqr() > 1e-9 && rel.normalize().dot(light) < 0
                    && rnd.nextDouble() < p.shadeSparse * 0.85) {
                    continue;   // 背光侧吸引点按强度删减 ⇒ 背光侧稀疏
                }
            }
            attrs.add(a);
        }
        int attrCount = attrs.size();
        boolean[] alive = new boolean[attrCount];
        Arrays.fill(alive, true);
        int aliveCount = attrCount;

        // 主干附近吸引点先吸收（避免侧枝扎进树干）
        double kill2 = (double) p.killRadius * p.killRadius;
        for (int i = 0; i < attrCount; i++) {
            Vec3 a = attrs.get(i);
            for (Vec3 tp : trunkPts) {
                if (a.distanceToSqr(tp) <= kill2) {
                    alive[i] = false;
                    aliveCount--;
                    break;
                }
            }
        }

        // ---------- 3. 生长 ----------
        int startIdx = Math.max(0, Math.min(trunkCount - 1,
            (int) Math.round(p.branchStart * (trunkCount - 1))));
        List<Integer> active = new ArrayList<>();
        for (int i = startIdx; i < trunkCount; i++) {
            active.add(trunkIdx[i]);
        }
        double gravity = p.gravity;
        Vec3 windDir = new Vec3(Math.cos(Math.toRadians(p.windDir)), 0.0,
            Math.sin(Math.toRadians(p.windDir)));
        double step = Math.max(0.15f, p.stepLength);
        double influence2 = (double) p.influenceRadius * p.influenceRadius;
        double rootYLimit = rootY - 0.5;

        for (int iter = 0; iter < p.maxIterations && aliveCount > 0
            && sk.nodes.size() < p.maxNodes; iter++) {

            SpatialGrid grid = new SpatialGrid(p.influenceRadius, sk);
            for (int idx : active) {
                grid.add(idx);
            }

            // 每个活动节点累计来自其最近吸引点的方向
            Long2ObjectOpenHashMap<double[]> sums = new Long2ObjectOpenHashMap<>();
            for (int ai = 0; ai < attrCount; ai++) {
                if (!alive[ai]) continue;
                Vec3 a = attrs.get(ai);
                int best = grid.nearest(a, p.influenceRadius);
                if (best < 0) continue;
                TreeSkeleton.Node n = sk.nodes.get(best);
                long key = best;
                double[] s = sums.get(key);
                if (s == null) {
                    s = new double[3];
                    sums.put(key, s);
                }
                Vec3 d = a.subtract(n.x, n.y, n.z);
                if (d.lengthSqr() > 1e-12) {
                    d = d.normalize();
                    s[0] += d.x;
                    s[1] += d.y;
                    s[2] += d.z;
                }
            }
            if (sums.isEmpty()) break;   // 没有节点还能被吸引 → 停止

            List<Integer> newNodes = new ArrayList<>();
            for (var entry : sums.entrySet()) {
                int pi = Math.toIntExact(entry.getKey());
                double[] s = entry.getValue();
                TreeSkeleton.Node parent = sk.nodes.get(pi);
                Vec3 dir = new Vec3(s[0], s[1], s[2]);
                if (dir.lengthSqr() < 1e-12) continue;
                dir = dir.normalize();

                double heightFrac = Math.max(0.0, Math.min(2.0,
                    (parent.y - rootY) / trunkHeight));
                double windStrength = p.wind * (1.0 + p.windGain * heightFrac);
                Vec3 biased = dir
                    .add(0.0, -gravity, 0.0)
                    .add(windDir.scale(windStrength))
                    .add(light.scale(p.phototropism))
                    .add(randomUnit(rnd).scale(p.jitter));
                if (biased.lengthSqr() < 1e-12) continue;
                biased = biased.normalize();

                double nx = parent.x + biased.x * step;
                double ny = parent.y + biased.y * step;
                double nz = parent.z + biased.z * step;
                if (ny < rootYLimit) ny = rootYLimit;
                int ni = sk.add(new TreeSkeleton.Node(nx, ny, nz, p.minRadius,
                    pi, parent.depth + 1, false));
                newNodes.add(ni);
            }
            if (newNodes.isEmpty()) break;

            // 新节点吸收吸引点
            SpatialGrid newGrid = new SpatialGrid(Math.max(0.5, p.killRadius), sk);
            for (int ni : newNodes) {
                newGrid.add(ni);
            }
            for (int ai = 0; ai < attrCount; ai++) {
                if (!alive[ai]) continue;
                if (newGrid.nearest(attrs.get(ai), p.killRadius) >= 0) {
                    alive[ai] = false;
                    aliveCount--;
                }
            }
            active.addAll(newNodes);
        }

        // ---------- 4. 半径（管道模型）+ 平滑 ----------
        computeRadii(sk, p);
        smooth(sk, p.smoothIterations);
        sk.markTips();
        return sk;
    }

    // ==================== 主干 ====================

    static List<Vec3> sampleTrunk(List<Vec3> ctrl, int stepsPerSegment) {
        List<Vec3> out = new ArrayList<>();
        int n = ctrl.size();
        if (n == 2) {
            // 两点直接线性插值（Catmull-Rom 在两点退化，避免有意外的缓动）
            int total = Math.max(2, stepsPerSegment);
            for (int i = 0; i <= total; i++) {
                double t = i / (double) total;
                out.add(CurveMath.lerp(ctrl.get(0), ctrl.get(1), t));
            }
            return out;
        }
        int total = Math.max(2, (n - 1) * Math.max(2, stepsPerSegment));
        for (int i = 0; i <= total; i++) {
            out.add(CurveMath.catmullRom1D(i / (double) total, ctrl));
        }
        return out;
    }

    // ==================== 树冠形状 ====================

    private static Vec3 sampleCrown(Random rnd, Vec3 c, TreeParams p) {
        double rx = Math.max(0.2, p.crownRadiusXZ);
        double ry = Math.max(0.2, p.crownRadiusY);
        switch (p.crownShape) {
            case 1 -> {   // 锥形：底宽顶尖
                double t = Math.sqrt(rnd.nextDouble());           // 0=底 1=顶
                double rr = rx * (1.0 - t) * Math.cbrt(rnd.nextDouble());
                double a = rnd.nextDouble() * Math.PI * 2;
                return new Vec3(c.x + Math.cos(a) * rr, c.y + ry * (2 * t - 1),
                    c.z + Math.sin(a) * rr);
            }
            case 2 -> {   // 伞形：上部扁盘
                double rr = rx * Math.sqrt(rnd.nextDouble());
                double a = rnd.nextDouble() * Math.PI * 2;
                double y = c.y + ry * (0.15 + 0.85 * rnd.nextDouble());
                double flat = 0.35 + 0.65 * (rr / rx);
                return new Vec3(c.x + Math.cos(a) * rr, c.y + (y - c.y) * flat,
                    c.z + Math.sin(a) * rr);
            }
            case 3 -> {   // 柱形
                double rr = rx * Math.sqrt(rnd.nextDouble());
                double a = rnd.nextDouble() * Math.PI * 2;
                return new Vec3(c.x + Math.cos(a) * rr, c.y + ry * (2 * rnd.nextDouble() - 1),
                    c.z + Math.sin(a) * rr);
            }
            case 4 -> {   // 不规则：椭球 + 低频谱扰动
                Vec3 dir = randomUnit(rnd);
                double k = Math.cbrt(rnd.nextDouble());
                double wob = 1.0
                    + 0.35 * Math.sin(dir.x * 2.1 + 1.7) * Math.cos(dir.z * 2.7 - 0.4)
                    + 0.25 * Math.sin(dir.y * 3.3 + 0.9);
                return c.add(dir.x * rx * k * wob, dir.y * ry * k * wob, dir.z * rx * k * wob);
            }
            default -> {  // 椭球（均匀）
                Vec3 dir = randomUnit(rnd);
                double k = Math.cbrt(rnd.nextDouble());
                if (p.crownDensity > 1e-4) {
                    // 向外壳集中
                    k = k * (1.0 - p.crownDensity) + p.crownDensity * Math.sqrt(k);
                } else if (p.crownDensity < -1e-4) {
                    // 向内部集中
                    k *= (1.0 + p.crownDensity);
                }
                return c.add(dir.x * rx * k, dir.y * ry * k, dir.z * rx * k);
            }
        }
    }

    // ==================== 半径 / 平滑 ====================

    private static int[][] childrenOf(TreeSkeleton sk) {
        int n = sk.nodes.size();
        int[] count = new int[n];
        for (int i = 0; i < n; i++) {
            int par = sk.nodes.get(i).parent;
            if (par >= 0) count[par]++;
        }
        int[][] children = new int[n][];
        for (int i = 0; i < n; i++) children[i] = new int[count[i]];
        int[] cursor = new int[n];
        for (int i = 0; i < n; i++) {
            int par = sk.nodes.get(i).parent;
            if (par >= 0) children[par][cursor[par]++] = i;
        }
        return children;
    }

    /** 管道模型回推半径：父 = (Σ 子^n)^(1/n) × 缩放；末梢 = minRadius。 */
    static void computeRadii(TreeSkeleton sk, TreeParams p) {
        int n = sk.nodes.size();
        if (n == 0) return;
        int[][] children = childrenOf(sk);
        double exp = Math.max(1.2, Math.min(4.0, p.pipeExponent));
        double minR = Math.max(0.02f, p.minRadius);
        double[] pipe = new double[n];
        for (int i = n - 1; i >= 0; i--) {
            TreeSkeleton.Node nd = sk.nodes.get(i);
            if (nd.children == 0) {
                pipe[i] = minR;
            } else {
                double sum = 0;
                for (int c : children[i]) {
                    sum += Math.pow(Math.max(minR, pipe[c]), exp);
                }
                pipe[i] = Math.max(minR, Math.pow(sum, 1.0 / exp) * p.branchRadiusScale);
            }
        }
        double cap = Math.max(0.1, p.trunkRadius * 1.5);
        for (int i = 0; i < n; i++) {
            TreeSkeleton.Node nd = sk.nodes.get(i);
            if (nd.trunk) {
                nd.radius = (float) Math.min(cap, Math.max(nd.radius, pipe[i]));
            } else {
                nd.radius = (float) Math.min(cap, Math.max(minR, pipe[i]));
            }
        }
    }

    /** 枝条链内 Laplacian 平滑（主干不动）：位置 = 0.5·自己 + 0.25·父 + 0.25·子。 */
    static void smooth(TreeSkeleton sk, int iterations) {
        if (iterations <= 0) return;
        int n = sk.nodes.size();
        int[][] children = childrenOf(sk);
        for (int it = 0; it < iterations; it++) {
            for (int i = 0; i < n; i++) {
                TreeSkeleton.Node nd = sk.nodes.get(i);
                if (nd.trunk || nd.parent < 0 || children[i].length != 1) continue;
                TreeSkeleton.Node par = sk.nodes.get(nd.parent);
                TreeSkeleton.Node child = sk.nodes.get(children[i][0]);
                nd.x = 0.5 * nd.x + 0.25 * par.x + 0.25 * child.x;
                nd.y = 0.5 * nd.y + 0.25 * par.y + 0.25 * child.y;
                nd.z = 0.5 * nd.z + 0.25 * par.z + 0.25 * child.z;
            }
        }
    }

    // ==================== 工具函数 ====================

    static Vec3 randomUnit(Random rnd) {
        double z = 2.0 * rnd.nextDouble() - 1.0;
        double a = rnd.nextDouble() * Math.PI * 2;
        double s = Math.sqrt(Math.max(0.0, 1.0 - z * z));
        return new Vec3(s * Math.cos(a), z, s * Math.sin(a));
    }

    static Vec3 lightDirection(TreeParams p) {
        double elev = Math.toRadians(Math.max(-85.0, Math.min(89.0, p.lightElev)));
        double azim = Math.toRadians(p.lightAzim);
        Vec3 d = new Vec3(Math.cos(elev) * Math.cos(azim), Math.sin(elev),
            Math.cos(elev) * Math.sin(azim));
        if (d.lengthSqr() < 1e-9) d = new Vec3(0, 1, 0);
        return d.normalize();
    }

    /** 由控制点位置派生种子（与 LineTool 同思路：同一组控制点 ⇒ 同一棵树）。 */
    static long deriveSeed(List<Vec3> gizmos) {
        long seed = 0x9E3779B97F4A7C15L;
        for (Vec3 v : gizmos) {
            seed = seed * 31 + Double.doubleToLongBits(v.x);
            seed = seed * 31 + Double.doubleToLongBits(v.y);
            seed = seed * 31 + Double.doubleToLongBits(v.z);
        }
        return seed;
    }

    /** 空间哈希网格：按影响半径分格，查询只需看 27 个邻格。 */
    private static final class SpatialGrid {
        private final double cell;
        private final TreeSkeleton skeleton;
        private final Long2ObjectOpenHashMap<IntArrayList> map = new Long2ObjectOpenHashMap<>();

        SpatialGrid(double cell, TreeSkeleton skeleton) {
            this.cell = Math.max(0.25, cell);
            this.skeleton = skeleton;
        }

        void add(int index) {
            TreeSkeleton.Node n = skeleton.nodes.get(index);
            long key = key(floor(n.x / cell), floor(n.y / cell), floor(n.z / cell));
            IntArrayList list = map.get(key);
            if (list == null) {
                list = new IntArrayList(4);
                map.put(key, list);
            }
            list.add(index);
        }

        /** 返回距离不超过 {@code maxDist} 的最近节点下标；没有返回 -1。 */
        int nearest(Vec3 p, double maxDist) {
            int cx = floor(p.x / cell), cy = floor(p.y / cell), cz = floor(p.z / cell);
            int best = -1;
            double best2 = maxDist * maxDist;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        IntArrayList list = map.get(key(cx + dx, cy + dy, cz + dz));
                        if (list == null) continue;
                        for (int k = 0; k < list.size(); k++) {
                            int idx = list.getInt(k);
                            TreeSkeleton.Node n = skeleton.nodes.get(idx);
                            double d2 = p.distanceToSqr(n.x, n.y, n.z);
                            if (d2 <= best2) {
                                best2 = d2;
                                best = idx;
                            }
                        }
                    }
                }
            }
            return best;
        }

        private static int floor(double v) {
            return (int) Math.floor(v);
        }

        private static long key(int x, int y, int z) {
            // 每轴 21 位（±100 万格），足够树体量
            return ((long) (x & 0x1FFFFF) << 42) | ((long) (y & 0x1FFFFF) << 21) | (z & 0x1FFFFF);
        }
    }
}

