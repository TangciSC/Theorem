package com.theorem.tools.shared;

import com.github.quickhull3d.Point3d;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * 公共曲线/曲面数学工具。
 * 提取自 ModellingTool 与 LineTool，避免重复实现。
 */
public final class CurveMath {

    private CurveMath() {}

    /** 二项式系数 C(n,k)。 */
    public static double binomial(int n, int k) {
        if (k < 0 || k > n) return 0;
        if (k == 0 || k == n) return 1;
        k = Math.min(k, n - k);
        double r = 1;
        for (int i = 1; i <= k; i++) {
            r = r * (n - k + i) / i;
        }
        return r;
    }

    /** 贝塞尔曲线采样。 */
    public static Vec3 bezierCurve(List<Vec3> cps, double t) {
        int n = cps.size() - 1;
        Vec3 result = new Vec3(0, 0, 0);
        for (int i = 0; i <= n; i++) {
            double b = binomial(n, i) * Math.pow(t, i) * Math.pow(1 - t, n - i);
            Vec3 p = cps.get(i);
            result = result.add(p.x * b, p.y * b, p.z * b);
        }
        return result;
    }

    /** 贝塞尔曲面采样（张量积）。 */
    public static Vec3 bezierSurface(List<List<Vec3>> ctrl, double u, double v) {
        List<Vec3> intermediate = new ArrayList<>();
        for (List<Vec3> col : ctrl) {
            intermediate.add(bezierCurve(col, v));
        }
        return bezierCurve(intermediate, u);
    }

    /**
     * 自适应细分的曲面弯曲代理：5×5 参数采样上，曲面点到“四角双线性基准”的最大偏移。
     * 旧实现只比较中心与四角平均（鞍形/对称波浪会相互抵消）；3×3 采样仍会漏检两周期
     * 对称波 sin(2πu)·sin(2πv)（0, 0.5, 1 上恒为 0）。5×5 采样（步长 0.25）可捕获该
     * 频率，同时仍沿边界与控制方向检测曲率。
     */
    public static double maxCurvature(List<List<Vec3>> ctrl) {
        Vec3 p00 = bezierSurface(ctrl, 0.0, 0.0);
        Vec3 p10 = bezierSurface(ctrl, 1.0, 0.0);
        Vec3 p01 = bezierSurface(ctrl, 0.0, 1.0);
        Vec3 p11 = bezierSurface(ctrl, 1.0, 1.0);
        double worst = 0.0;
        for (int ui = 0; ui <= 4; ui++) {
            double u = ui * 0.25;
            for (int vi = 0; vi <= 4; vi++) {
                double v = vi * 0.25;
                Vec3 surface = bezierSurface(ctrl, u, v);
                Vec3 bilerp = p00.scale((1.0 - u) * (1.0 - v))
                    .add(p10.scale(u * (1.0 - v)))
                    .add(p01.scale((1.0 - u) * v))
                    .add(p11.scale(u * v));
                double dx = surface.x - bilerp.x;
                double dy = surface.y - bilerp.y;
                double dz = surface.z - bilerp.z;
                worst = Math.max(worst, Math.sqrt(dx * dx + dy * dy + dz * dz));
            }
        }
        return worst;
    }

    /** 曲面四分之一细分结果。 */
    public static class SubdivResult {
        public List<List<Vec3>> p00, p10, p01, p11;
    }

    /** 在 u=v=0.5 处将贝塞尔曲面拆分为四个子曲面。 */
    public static SubdivResult subdivideSurface(List<List<Vec3>> ctrl) {
        int cols = ctrl.size();
        int rows = ctrl.get(0).size();

        List<List<Vec3>> left = new ArrayList<>();
        List<List<Vec3>> right = new ArrayList<>();
        for (int ci = 0; ci < cols; ci++) {
            left.add(new ArrayList<>(rows));
            right.add(new ArrayList<>(rows));
        }

        for (int ri = 0; ri < rows; ri++) {
            List<Vec3> colCurve = new ArrayList<>(cols);
            for (int ci = 0; ci < cols; ci++) colCurve.add(ctrl.get(ci).get(ri));
            List<Vec3> l = new ArrayList<>();
            List<Vec3> r = new ArrayList<>();
            deCasteljauSplit(colCurve, 0.5, l, r);
            for (int ci = 0; ci < cols; ci++) {
                left.get(ci).add(l.get(ci));
                right.get(ci).add(r.get(ci));
            }
        }

        List<List<Vec3>> p00 = new ArrayList<>();
        List<List<Vec3>> p01 = new ArrayList<>();
        List<List<Vec3>> p10 = new ArrayList<>();
        List<List<Vec3>> p11 = new ArrayList<>();
        for (int ci = 0; ci < cols; ci++) {
            List<Vec3> bL = new ArrayList<>(), tL = new ArrayList<>();
            deCasteljauSplit(left.get(ci), 0.5, bL, tL);
            p00.add(bL);
            p01.add(tL);
            List<Vec3> bR = new ArrayList<>(), tR = new ArrayList<>();
            deCasteljauSplit(right.get(ci), 0.5, bR, tR);
            p10.add(bR);
            p11.add(tR);
        }

        SubdivResult result = new SubdivResult();
        result.p00 = p00;
        result.p10 = p10;
        result.p01 = p01;
        result.p11 = p11;
        return result;
    }

    /** de Casteljau 曲线分裂。 */
    public static void deCasteljauSplit(List<Vec3> pts, double t, List<Vec3> left, List<Vec3> right) {
        int n = pts.size();
        Vec3[][] d = new Vec3[n][n];
        for (int i = 0; i < n; i++) d[0][i] = pts.get(i);
        for (int k = 1; k < n; k++) {
            for (int i = 0; i < n - k; i++) {
                d[k][i] = d[k - 1][i].scale(1 - t).add(d[k - 1][i + 1].scale(t));
            }
        }
        for (int i = 0; i < n; i++) left.add(d[i][0]);
        for (int i = 0; i < n; i++) right.add(d[n - 1 - i][i]);
    }

    /** 顶点法线：累加共享面法线后归一化。 */
    public static Vec3[] vertexNormals(List<Point3d> verts, List<int[]> faces) {
        Vec3[] result = new Vec3[verts.size()];
        for (int i = 0; i < result.length; i++) result[i] = new Vec3(0, 0, 0);
        for (int[] f : faces) {
            Point3d v0 = verts.get(f[0]), v1 = verts.get(f[1]), v2 = verts.get(f[2]);
            Vec3 e1 = new Vec3(v1.x - v0.x, v1.y - v0.y, v1.z - v0.z);
            Vec3 e2 = new Vec3(v2.x - v0.x, v2.y - v0.y, v2.z - v0.z);
            Vec3 fn = e1.cross(e2).normalize();
            result[f[0]] = result[f[0]].add(fn);
            result[f[1]] = result[f[1]].add(fn);
            result[f[2]] = result[f[2]].add(fn);
        }
        for (int i = 0; i < result.length; i++) {
            double len = result[i].length();
            if (len > 1e-10) result[i] = result[i].scale(1.0 / len);
        }
        return result;
    }

    /** 统一法线：所有面法线平均后归一化（退化时回退 (0,-1,0)）。 */
    public static Vec3[] uniformNormals(List<Point3d> topVerts, List<int[]> topFaces) {
        Vec3 sum = new Vec3(0, 0, 0);
        for (int[] f : topFaces) {
            Point3d v0 = topVerts.get(f[0]);
            Point3d v1 = topVerts.get(f[1]);
            Point3d v2 = topVerts.get(f[2]);
            Vec3 e1 = new Vec3(v1.x - v0.x, v1.y - v0.y, v1.z - v0.z);
            Vec3 e2 = new Vec3(v2.x - v0.x, v2.y - v0.y, v2.z - v0.z);
            sum = sum.add(e1.cross(e2));
        }
        double len = sum.length();
        Vec3 avg = len > 1e-10 ? sum.scale(1.0 / len) : new Vec3(0, -1, 0);
        Vec3[] nml = new Vec3[topVerts.size()];
        for (int i = 0; i < nml.length; i++) nml[i] = avg;
        return nml;
    }

    /** 双线性采样（等长列网格）。 */
    public static Vec3 bilinearSample(List<List<Vec3>> padded, double u, double v) {
        int cols = padded.size(), rows = padded.get(0).size();
        double uu = u * (cols - 1);
        double vv = v * (rows - 1);
        int i0 = (int) uu, i1 = Math.min(i0 + 1, cols - 1);
        int j0 = (int) vv, j1 = Math.min(j0 + 1, rows - 1);
        double su = uu - i0, sv = vv - j0;

        Vec3 a = lerp(padded.get(i0).get(j0), padded.get(i1).get(j0), su);
        Vec3 b = lerp(padded.get(i0).get(j1), padded.get(i1).get(j1), su);
        return lerp(a, b, sv);
    }

    public static Vec3 lerp(Vec3 a, Vec3 b, double t) {
        return new Vec3(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t, a.z + (b.z - a.z) * t);
    }

    /** 2D Catmull-Rom 曲面采样（列网格）。 */
    public static Vec3 catmullRom2D(double u, double v, List<List<Vec3>> grid) {
        int rows = grid.size();
        double f = u * (rows - 1);
        int i = (int) f;
        double frac = f - i;
        int p0 = Math.max(0, i - 1), p1 = i, p2 = Math.min(rows - 1, i + 1), p3 = Math.min(rows - 1, i + 2);
        Vec3 a = catmullRom1D(v, grid.get(p0));
        Vec3 b = catmullRom1D(v, grid.get(p1));
        Vec3 c = catmullRom1D(v, grid.get(p2));
        Vec3 d = catmullRom1D(v, grid.get(p3));
        return catmullRomPosition(a, b, c, d, frac);
    }

    /** 1D Catmull-Rom 采样。 */
    public static Vec3 catmullRom1D(double t, List<Vec3> pts) {
        int n = pts.size();
        double f = t * (n - 1);
        int i = (int) f;
        double frac = f - i;
        int p0 = Math.max(0, i - 1), p1 = i, p2 = Math.min(n - 1, i + 1), p3 = Math.min(n - 1, i + 2);
        return catmullRomPosition(pts.get(p0), pts.get(p1), pts.get(p2), pts.get(p3), frac);
    }

    /** 向心 Catmull-Rom 插值。 */
    public static Vec3 catmullRomPosition(Vec3 p0, Vec3 p1, Vec3 p2, Vec3 p3, double t) {
        double t0 = 0;
        double t1 = t0 + Math.sqrt(p1.distanceToSqr(p0));
        double t2 = t1 + Math.sqrt(p2.distanceToSqr(p1));
        double t3 = t2 + Math.sqrt(p3.distanceToSqr(p2));
        double target = t1 + t * (t2 - t1);

        Vec3 A = (t1 != t0) ? lerp(p0, p1, (target - t0) / (t1 - t0)) : lerp(p0, p1, 0.5);
        Vec3 B = (t2 != t1) ? lerp(p1, p2, (target - t1) / (t2 - t1)) : lerp(p1, p2, 0.5);
        Vec3 C = (t3 != t2) ? lerp(p2, p3, (target - t2) / (t3 - t2)) : lerp(p2, p3, 0.5);

        Vec3 D = (t2 != t0) ? lerp(A, B, (target - t0) / (t2 - t0)) : lerp(A, B, 0.5);
        Vec3 E = (t3 != t1) ? lerp(B, C, (target - t1) / (t3 - t1)) : lerp(B, C, 0.5);

        return (t2 != t1) ? lerp(D, E, (target - t1) / (t2 - t1)) : lerp(D, E, 0.5);
    }

    /** 均匀 Catmull-Rom 插值。 */
    public static Vec3 catmullRomUniform(Vec3 p0, Vec3 p1, Vec3 p2, Vec3 p3, double t) {
        double t2 = t * t;
        double t3 = t2 * t;
        return new Vec3(
            0.5 * ((2 * p1.x) + (-p0.x + p2.x) * t + (2 * p0.x - 5 * p1.x + 4 * p2.x - p3.x) * t2 + (-p0.x + 3 * p1.x - 3 * p2.x + p3.x) * t3),
            0.5 * ((2 * p1.y) + (-p0.y + p2.y) * t + (2 * p0.y - 5 * p1.y + 4 * p2.y - p3.y) * t2 + (-p0.y + 3 * p1.y - 3 * p2.y + p3.y) * t3),
            0.5 * ((2 * p1.z) + (-p0.z + p2.z) * t + (2 * p0.z - 5 * p1.z + 4 * p2.z - p3.z) * t2 + (-p0.z + 3 * p1.z - 3 * p2.z + p3.z) * t3)
        );
    }

    /** 曲线切线（端点单向、内部中心差分）。 */
    public static Vec3 tangent(List<Vec3> curve, int i) {
        if (curve.size() == 1) return new Vec3(0, 1, 0);
        if (i == 0) return curve.get(1).subtract(curve.get(0)).normalize();
        if (i == curve.size() - 1) return curve.get(i).subtract(curve.get(i - 1)).normalize();
        return curve.get(i + 1).subtract(curve.get(i - 1)).normalize();
    }

    // ==================== 悬链线（catenary） ====================
    //
    // 由**首尾两个控制点 + 松弛度**决定，不是"穿过所有控制点"的样条。
    // 调用方（LineTool）在每一对相邻控制点之间各生成一段，因此多段是首尾相接的。

    /**
     * 悬链线（catenary）：理想柔性绳索自重下垂的形状 {@code y = a·cosh(x/a)}。
     *
     * <p><b>参数是"松弛度"</b>（绳长 / 弦长，1.0 = 绷直），与 Axiom 原生钢笔工具
     * {@code PathTool} 的 {@code slack} 同一定义（它存百分比整数 {@code 1 + slack/100}，
     * 等价于这里的 1.3 = 它的 30）。松弛度是**相对量**：任何段长都会产生肉眼可见的下垂，
     * 而绝对的"下垂格数"在长段上会被拉平成一条斜线（这正是它不够用的原因）。
     *
     * <p><b>推导</b>（斜段同样成立 —— 这是与"把低点固定死在段中点"的简化写法的区别）：
     * 记水平跨距 d、两端高度差 dy、绳长 S，令 {@code n = d/(2a)}、{@code m = (x₁+x₂)/(2a)}，
     * 由 {@code sinh} 的和差恒等式得到
     * <pre>
     *   dy / S = tanh(m)          →  m = atanh(dy / S)        （低点相对中点的偏移）
     *   2a·sinh(n) = √(S² − dy²)  →  sinh(n)/n = √(S²−dy²)/d  （解出 n 即得 a = d/(2n)）
     * </pre>
     * 后一式右端已知且 {@code sinh(n)/n} 关于 n 严格单调递增，二分即解。
     * 最后以 {@code t ∈ [m−n, m+n]} 采样 {@code (a·t, a·cosh t)}，两端的水平位移与高度
     * 会精确落回两个控制点（可代数验证，见末尾注释）。
     *
     * <p>Axiom 用牛顿法（{@code findBigA}）+ 两个初值分支解同一个方程；这里用二分，
     * 结果一致但无需初值调参。
     *
     * @param slack 松弛度，1.0 = 绷直成直线；越大越松垂（建议 1.0–3.0）
     */
    public static List<Vec3> catenary(Vec3 p0, Vec3 p1, double slack, int samples) {
        int n = Math.max(2, samples);
        double dx = p1.x - p0.x, dy = p1.y - p0.y, dz = p1.z - p0.z;
        double dh = Math.sqrt(dx * dx + dz * dz);        // 水平跨距
        double d3 = Math.sqrt(dh * dh + dy * dy);        // 空间弦长
        double rope = d3 * Math.max(1.0, slack);         // 绳长
        List<Vec3> out = new ArrayList<>(n);

        // 退化情形（垂直段 / 弦长为零 / 绳长连高度差都不够）→ 直线
        if (dh < 1e-9 || rope <= Math.abs(dy) + 1e-9) {
            return straight(p0, p1, n);
        }

        // sinh(nn)/nn = √(S²−dy²)/d
        double arg = Math.sqrt(rope * rope - dy * dy) / dh;
        double nn = 0.0;
        if (arg > 1.0 + 1e-9) {
            double lo = 1e-6, hi = 30.0;
            for (int i = 0; i < 100; i++) {
                double mid = 0.5 * (lo + hi);
                if (Math.sinh(mid) / mid < arg) lo = mid; else hi = mid;
            }
            nn = 0.5 * (lo + hi);
        }
        if (nn < 1e-9) {
            return straight(p0, p1, n);                  // 松弛度≈1：绷直
        }

        double a = dh / (2.0 * nn);                      // 悬链线参数
        // m = atanh(dy / S)；因 rope > |dy|，比值必在 (−1,1) 内，不会 NaN
        double ratio = dy / rope;
        double m = 0.5 * Math.log((1.0 + ratio) / (1.0 - ratio));
        double t0 = m - nn;                              // 起点参数
        double y0 = a * Math.cosh(t0);
        double hx = dx / dh, hz = dz / dh;               // 水平方向单位向量

        for (int i = 0; i < n; i++) {
            double u = (double) i / (n - 1);
            double t = t0 + u * (2.0 * nn);              // t0 → t0+2n
            double along = a * (t - t0);                 // 水平方向位移（u=1 时 = dh）
            double up = a * Math.cosh(t) - y0;           // 相对起点的高度（u=1 时 = dy）
            out.add(new Vec3(p0.x + hx * along, p0.y + up, p0.z + hz * along));
        }
        return out;
    }

    /** 两点之间等分直线（悬链线的退化情形共用）。 */
    private static List<Vec3> straight(Vec3 p0, Vec3 p1, int n) {
        List<Vec3> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            double t = (double) i / (n - 1);
            out.add(new Vec3(
                p0.x + (p1.x - p0.x) * t,
                p0.y + (p1.y - p0.y) * t,
                p0.z + (p1.z - p0.z) * t));
        }
        return out;
    }
}
