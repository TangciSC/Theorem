package com.morescript.tools.tree;

import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 程序化树 · **L-system 模式**生成器。
 *
 * <h2>与空间殖民的关系</h2>
 * 两者共用同一套「主干 = gizmo 样条 + 锥度」「枝条半径 = 管道模型」「环境偏置
 * （重力/风/向光）」「平滑」以及后续的 3D 粗枝 / 2D 细枝管线 —— 只有**侧枝如何长**
 * 不同：本类用文法式递归分叉，形态更规整、可控（适合人工造型/风格化树）。
 *
 * <h2>文法</h2>
 * 把经典 L-system {@code A → F[+A][-A]A} 落到 3D 参数化实现：
 * <ul>
 *   <li>{@code F}：一段前进（{@link TreeParams#lsystemSegments} 段共同构成一根枝），
 *       每段方向受环境偏置与抖动影响，因此枝干是弯的；</li>
 *   <li>{@code A}：递归分叉 —— 在枝端按 {@link TreeParams#lsystemMode} 生成子枝：</li>
 * </ul>
 * <ul>
 *   <li>0 = 二叉分叉（经典 {@code F[+A][-A]}，可加滚转避免共面）；</li>
 *   <li>1 = 轮生（同一节 n 枝绕父枝均匀分布，像松/杉）；</li>
 *   <li>2 = 互生（左右交替单枝，像银杏/藤蔓）。</li>
 * </ul>
 *
 * <h2>侧枝出生点</h2>
 * 与空间殖民一致：主干保持 gizmo 样条，侧枝从主干 {@link TreeParams#branchStart}
 * 以上按 {@link TreeParams#lsystemSpacing} 的间距依次发出；主干顶端额外长一根
 * 「顶芽」延续主干方向，让树冠自然收尖。
 *
 * <p>随机数种子由控制点派生（不同算法用不同 salt），同一组控制点/参数生成
 * **逐位相同**的树。
 */
public final class LSystemGenerator {

    /** 与空间殖民使用不同 salt，避免同一组控制点长出相同的随机序列。 */
    private static final long SEED_SALT = 0x4C53595354454DL;   // "LSYSTEM"

    private LSystemGenerator() {
    }

    /** 生成骨架；控制点不足 2 个返回 {@code null}。 */
    public static TreeSkeleton grow(List<Vec3> gizmos, TreeParams p) {
        if (gizmos == null || gizmos.size() < 2) {
            return null;
        }
        Random rnd = new Random((p.seed != 0 ? (long) p.seed : SpaceColonization.deriveSeed(gizmos))
            * 31 + SEED_SALT);

        TreeSkeleton sk = new TreeSkeleton();

        // ---------- 主干（与空间殖民完全相同的 gizmo 样条 + 锥度） ----------
        List<Vec3> ctrl = new ArrayList<>(gizmos);
        List<Vec3> trunkPts = SpaceColonization.sampleTrunk(ctrl,
            Math.max(2, Math.min(32, p.trunkSplineSteps)));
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

        // 主干弧长表（侧枝按弧长间距出生）
        double[] arc = new double[trunkCount];
        for (int i = 1; i < trunkCount; i++) {
            arc[i] = arc[i - 1] + trunkPts.get(i).distanceTo(trunkPts.get(i - 1));
        }
        double totalLen = Math.max(1e-6, arc[trunkCount - 1]);
        double startLen = Math.max(0.0, Math.min(1.0, p.branchStart)) * totalLen;
        double spacing = Math.max(0.5f, p.lsystemSpacing);

        Env env = new Env(p, rootY, trunkHeight);
        int branchNo = 0;
        for (double s = startLen; s <= totalLen + 1e-6; s += spacing) {
            int idx = nearestTrunkIndex(arc, s);
            Vec3 base = trunkPts.get(idx);
            Vec3 tangent = trunkTangent(trunkPts, idx);
            double t = s / totalLen;

            // 侧枝方向：主干切线绕径向张开 lsystemTilt；方位角按黄金角递增
            Vec3 radial = radialAround(tangent, Math.toRadians(p.lsystemAzimuthStep * branchNo));
            Vec3 dir = tangent.scale(Math.cos(Math.toRadians(p.lsystemTilt)))
                .add(radial.scale(Math.sin(Math.toRadians(p.lsystemTilt))));
            if (dir.lengthSqr() < 1e-12) dir = tangent;
            dir = dir.normalize();

            // 侧枝长度随高度略收（基部稍长），再乘 L-system 层级衰减
            double len = p.lsystemLength * (0.55 + 0.45 * (1.0 - t));
            int depth = Math.max(1, p.lsystemDepth);
            growBranch(sk, p, env, trunkIdx[idx], base, dir, len, depth, rnd);
            branchNo++;
        }

        // 顶芽：沿主干切线继续长一根，树冠收尖
        int topIdx = trunkIdx[trunkCount - 1];
        Vec3 topDir = trunkTangent(trunkPts, trunkCount - 1);
        growBranch(sk, p, env, topIdx, trunkPts.get(trunkCount - 1), topDir,
            p.lsystemLength * 1.35, Math.max(1, p.lsystemDepth + 1), rnd);

        // ---------- 半径（管道模型）+ 平滑 ----------
        SpaceColonization.computeRadii(sk, p);
        SpaceColonization.smooth(sk, p.smoothIterations);
        sk.markTips();
        return sk;
    }

    // ==================== 递归分叉 ====================

    private static void growBranch(TreeSkeleton sk, TreeParams p, Env env, int parentIdx,
                                   Vec3 start, Vec3 dir, double length, int depth, Random rnd) {
        if (depth <= 0 || length < 0.3) return;
        // 节点预算：复用 maxNodes 作为硬上限（6 叉 × 10 层会爆炸，必须截断）
        if (sk.size() >= Math.max(200, p.maxNodes)) return;

        int segments = Math.max(1, Math.min(8, p.lsystemSegments));
        double segLen = length / segments;
        Vec3 pos = start;
        Vec3 dirN = normalizeSafe(dir);
        int par = parentIdx;

        // ---- F：前进若干段（环境偏置 + 抖动，段间方向渐变）----
        for (int i = 0; i < segments; i++) {
            Vec3 biased = dirN
                .add(env.gravity.scale(0.9))
                .add(env.windAt(pos.y).scale(0.9))
                .add(env.light.scale(p.phototropism * 0.4))
                .add(SpaceColonization.randomUnit(rnd).scale(p.jitter * 0.6));
            dirN = normalizeSafe(biased);
            Vec3 np = pos.add(dirN.scale(segLen));
            if (np.y < env.rootY - 0.5) {
                np = np.add(0, (env.rootY - 0.5) - np.y, 0);   // 不穿地
            }
            int idx = sk.add(new TreeSkeleton.Node(np.x, np.y, np.z, p.minRadius,
                par, sk.nodes.get(par).depth + 1, false));
            par = idx;
            pos = np;
        }

        int childDepth = depth - 1;
        double childLen = length * Math.max(0.2f, Math.min(0.98f, p.lsystemLengthTaper));
        int branches = Math.max(1, Math.min(6, p.lsystemBranches));
        double angle = Math.toRadians(Math.max(0.0f, Math.min(89.0f, p.lsystemAngle)));
        Vec3 axis = dirN;
        Vec3 side = anyPerpendicular(axis);

        switch (p.lsystemMode) {
            case 1 -> {   // 轮生：同一节 n 枝绕父枝均匀分布
                double az0 = rnd.nextDouble() * Math.PI * 2;
                for (int c = 0; c < branches && childDepth > 0; c++) {
                    double az = az0 + Math.PI * 2 * c / branches;
                    Vec3 radial = radiusDir(side, axis, az);
                    Vec3 cd = normalizeSafe(axis.scale(Math.cos(angle))
                        .add(radial.scale(Math.sin(angle))));
                    growBranch(sk, p, env, par, pos, cd, childLen, childDepth, rnd);
                }
            }
            case 2 -> {   // 互生：左右交替单枝（roll 每层翻转）
                double roll = Math.toRadians(p.lsystemRoll);
                for (int c = 0; c < branches && childDepth > 0; c++) {
                    double sign = ((depth + c) & 1) == 0 ? 1.0 : -1.0;
                    Vec3 radial = rotateAround(side, axis, roll + Math.PI * c / branches);
                    Vec3 cd = normalizeSafe(axis.scale(Math.cos(angle))
                        .add(radial.scale(sign * Math.sin(angle))));
                    growBranch(sk, p, env, par, pos, cd, childLen, childDepth, rnd);
                }
            }
            default -> {  // 二叉分叉：经典 F[+A][-A]，roll 让两层分叉不共面
                double roll = Math.toRadians(p.lsystemRoll);
                for (int c = 0; c < branches && childDepth > 0; c++) {
                    double sign = (c % 2 == 0) ? 1.0 : -1.0;
                    Vec3 radial = rotateAround(side, axis, roll + (c / 2) * (Math.PI * 2 / Math.max(1, branches)));
                    Vec3 cd = normalizeSafe(axis.scale(Math.cos(angle))
                        .add(radial.scale(sign * Math.sin(angle))));
                    growBranch(sk, p, env, par, pos, cd, childLen, childDepth, rnd);
                }
            }
        }
    }

    // ==================== 环境 / 数学工具 ====================

    /** 每根树共享的环境偏置（重力 / 风 / 光）。 */
    private static final class Env {
        final Vec3 gravity;
        final Vec3 windDir;
        final Vec3 light;
        final double rootY;
        final double heightScale;
        final double windGain;

        Env(TreeParams p, double rootY, double trunkHeight) {
            this.gravity = new Vec3(0, -Math.max(-1.0, Math.min(1.0, p.gravity)), 0);
            double windAz = Math.toRadians(p.windDir);
            this.windDir = new Vec3(Math.cos(windAz), 0, Math.sin(windAz))
                .scale(Math.max(0.0, Math.min(1.0, p.wind)));
            this.light = SpaceColonization.lightDirection(p)
                .scale(Math.max(0.0, Math.min(1.0, p.phototropism)));
            this.rootY = rootY;
            this.heightScale = Math.max(1.0, trunkHeight);
            this.windGain = Math.max(0.0, Math.min(2.0, p.windGain));
        }

        /** 风随高度增强（树冠比树干受风大）。 */
        Vec3 windAt(double y) {
            double hf = Math.max(0.0, Math.min(2.0, (y - rootY) / heightScale));
            return windDir.scale(1.0 + windGain * hf);
        }
    }

    private static int nearestTrunkIndex(double[] arc, double s) {
        int best = 0;
        double bestD = Double.MAX_VALUE;
        for (int i = 0; i < arc.length; i++) {
            double d = Math.abs(arc[i] - s);
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    private static Vec3 trunkTangent(List<Vec3> pts, int i) {
        Vec3 t;
        if (i <= 0) {
            t = pts.get(1).subtract(pts.get(0));
        } else if (i >= pts.size() - 1) {
            t = pts.get(pts.size() - 1).subtract(pts.get(pts.size() - 2));
        } else {
            t = pts.get(i + 1).subtract(pts.get(i - 1));
        }
        return normalizeSafe(t);
    }

    /** 在主干的垂直平面上取一个径向方向（按方位角）。 */
    private static Vec3 radialAround(Vec3 axis, double azimuth) {
        Vec3 side = anyPerpendicular(axis);
        Vec3 bin = normalizeSafe(axis.cross(side));
        return normalizeSafe(side.scale(Math.cos(azimuth)).add(bin.scale(Math.sin(azimuth))));
    }

    private static Vec3 radiusDir(Vec3 side, Vec3 axis, double azimuth) {
        Vec3 bin = normalizeSafe(axis.cross(side));
        return normalizeSafe(side.scale(Math.cos(azimuth)).add(bin.scale(Math.sin(azimuth))));
    }

    private static Vec3 rotateAround(Vec3 v, Vec3 axis, double angle) {
        double c = Math.cos(angle);
        double s = Math.sin(angle);
        return v.scale(c).add(normalizeSafe(axis).cross(v).scale(s))
            .add(normalizeSafe(axis).scale(normalizeSafe(axis).dot(v) * (1.0 - c)));
    }

    private static Vec3 anyPerpendicular(Vec3 t) {
        Vec3 axis = Math.abs(t.y) < 0.9 ? new Vec3(0, 1, 0) : new Vec3(1, 0, 0);
        Vec3 n = t.cross(axis);
        if (n.lengthSqr() < 1e-10) n = t.cross(new Vec3(0, 0, 1));
        return n.lengthSqr() < 1e-10 ? new Vec3(1, 0, 0) : n.normalize();
    }

    private static Vec3 normalizeSafe(Vec3 v) {
        return v.lengthSqr() < 1e-12 ? new Vec3(0, 1, 0) : v.normalize();
    }
}

