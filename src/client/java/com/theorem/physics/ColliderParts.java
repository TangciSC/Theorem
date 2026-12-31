package com.theorem.physics;

import com.github.quickhull3d.Point3d;
import com.github.quickhull3d.QuickHull3D;

import java.util.ArrayList;
import java.util.List;

/**
 * 刚体碰撞部件数组（{@code RigidBodySpec.collisionParts}）的编码、解析与校验。
 *
 * <p>数组是若干条变长记录的拼接；每条记录以 7 个 float 头开始：
 * {@code [cx, cy, cz, hx, hy, hz, kind]}。
 * <ul>
 *   <li>{@code kind=0}：OBB，中心 (cx,cy,cz)，半尺寸 (hx,hy,hz)；</li>
 *   <li>{@code kind=1}：解析球，中心 (cx,cy,cz)，半径 r，hx=hy=hz=r；</li>
 *   <li>{@code kind=2}：凸包。头为 {@code [0,0,0, nv, nf, 0, 2]}，随后紧跟
 *       {@code nv*3} 个顶点坐标（刚体局部、原点在质心），再随后 {@code nf} 个面，
 *       每个面为 {@code [n, i0, i1, ..., i(n-1)]}。面是凸多边形，顶点从外侧看
 *       逆时针（外法线）排列。凸包记录必须独占其所在刚体的记录区间。</li>
 * </ul>
 * 该格式与 Rust {@code physics_lib::decode_collider_parts} 一一对应。
 */
public final class ColliderParts {
    public static final int KIND_OBB = 0;
    public static final int KIND_SPHERE = 1;
    public static final int KIND_HULL = 2;
    /** 每条记录的固定头部长度。 */
    public static final int HEADER = 7;
    /** 凸包记录允许的最大顶点数/面数（与 Rust 侧校验一致）。 */
    public static final int MAX_HULL_VERTICES = 4096;
    public static final int MAX_HULL_FACES = 4096;
    /**
     * 作为碰撞体使用时的复杂度预算（超过则返回空，调用方回退体素复合体）。
     * 凸包 SAT 的边-边候选轴随边数平方增长；分段滑杆最高 128，弯曲超形状/平滑曲面
     * 的凸包可达数百个面，必须限制以免每次碰撞都做数万根候选轴。
     * 当前产品路径最复杂的凸包（圆锥/圆柱 24 段）为 48 顶点/26 面，余量充足。
     */
    public static final int MAX_COLLIDER_HULL_VERTICES = 64;
    public static final int MAX_COLLIDER_HULL_FACES = 96;

    private ColliderParts() {}

    /** 校验整个部件数组；结构非法时抛出 {@link IllegalArgumentException}。 */
    public static void validate(float[] parts) {
        if (parts == null) {
            throw new IllegalArgumentException("collisionParts 不能为空");
        }
        int offset = 0;
        while (offset < parts.length) {
            offset += recordLength(parts, offset);
            if (offset < 0 || offset > parts.length) {
                throw new IllegalArgumentException("collisionParts 记录长度越界");
            }
        }
        if (offset != parts.length) {
            throw new IllegalArgumentException("collisionParts 以不完整记录结尾");
        }
    }

    /** 统计部件记录条数（凸包算 1 条）。 */
    public static int count(float[] parts) {
        if (parts == null) return 0;
        int offset = 0;
        int count = 0;
        while (offset < parts.length) {
            offset += recordLength(parts, offset);
            count++;
        }
        return count;
    }

    /** 返回从 offset 开始的记录总长度（f32 个数）。 */
    public static int recordLength(float[] parts, int offset) {
        if (parts == null || offset < 0 || offset + HEADER > parts.length) {
            throw new IllegalArgumentException("collisionParts 记录头不完整（offset=" + offset + "）");
        }
        for (int i = 0; i < HEADER; i++) {
            if (!Float.isFinite(parts[offset + i])) {
                throw new IllegalArgumentException("collisionParts 记录头包含非有限值（offset=" + offset + "）");
            }
        }
        double kindRaw = parts[offset + 6];
        int kind = Math.round((float) kindRaw);
        if (Math.abs(kindRaw - kind) > 1.0e-6) {
            throw new IllegalArgumentException("collisionParts 记录类型不是整数：" + kindRaw);
        }
        if (kind == KIND_OBB) {
            if (parts[offset + 3] <= 0f || parts[offset + 4] <= 0f || parts[offset + 5] <= 0f) {
                throw new IllegalArgumentException("OBB 部件半尺寸必须为正");
            }
            return HEADER;
        }
        if (kind == KIND_SPHERE) {
            float radius = parts[offset + 3];
            if (radius <= 0f
                || Math.abs(parts[offset + 4] - radius) > 1.0e-4f * Math.max(1f, radius)
                || Math.abs(parts[offset + 5] - radius) > 1.0e-4f * Math.max(1f, radius)) {
                throw new IllegalArgumentException("球部件半径必须为正且三轴相等");
            }
            return HEADER;
        }
        if (kind != KIND_HULL) {
            throw new IllegalArgumentException("未知碰撞部件类型：" + kind);
        }
        // 与 Rust decode 一致：凸包头的中心/填充字段必须严格为 0。
        if (parts[offset] != 0f || parts[offset + 1] != 0f || parts[offset + 2] != 0f
            || parts[offset + 5] != 0f) {
            throw new IllegalArgumentException("凸包记录头的中心/填充字段必须为 0");
        }

        int nv = requireInt(parts, offset + 3, "凸包顶点数");
        int nf = requireInt(parts, offset + 4, "凸包面数");
        if (nv < 4 || nv > MAX_HULL_VERTICES || nf < 4 || nf > MAX_HULL_FACES) {
            throw new IllegalArgumentException("凸包顶点数/面数超出范围：" + nv + "/" + nf);
        }
        int pos = offset + HEADER;
        if (pos + nv * 3 > parts.length) {
            throw new IllegalArgumentException("凸包顶点数据被截断");
        }
        for (int i = 0; i < nv * 3; i++) {
            if (!Float.isFinite(parts[pos + i])) {
                throw new IllegalArgumentException("凸包顶点包含非有限值");
            }
        }
        pos += nv * 3;
        for (int f = 0; f < nf; f++) {
            if (pos >= parts.length) {
                throw new IllegalArgumentException("凸包面数据被截断");
            }
            int n = requireInt(parts, pos, "凸包面顶点数");
            if (n < 3 || n > nv) {
                throw new IllegalArgumentException("凸包面顶点数非法：" + n);
            }
            pos++;
            if (pos + n > parts.length) {
                throw new IllegalArgumentException("凸包面索引被截断");
            }
            for (int i = 0; i < n; i++) {
                int index = requireInt(parts, pos + i, "凸包面索引");
                if (index < 0 || index >= nv) {
                    throw new IllegalArgumentException("凸包面索引越界：" + index + "/" + nv);
                }
            }
            pos += n;
        }
        return pos - offset;
    }

    private static int requireInt(float[] parts, int index, String what) {
        float raw = parts[index];
        int value = Math.round(raw);
        if (!Float.isFinite(raw) || raw != (float) value) {
            throw new IllegalArgumentException(what + "不是整数：" + raw);
        }
        return value;
    }

    /** 部件数组中是否含凸包记录（用于刚体级别“凸包必须独占”校验）。 */
    public static boolean containsHull(float[] parts) {
        if (parts == null) return false;
        int offset = 0;
        while (offset < parts.length) {
            int len = recordLength(parts, offset);
            if (Math.round(parts[offset + 6]) == KIND_HULL) return true;
            offset += len;
        }
        return false;
    }

    /**
     * 由局部点集生成一条凸包碰撞部件记录（QuickHull3D 求凸包，合并共面面）。
     * 输入点应已平移到刚体质心局部系。点集退化或 QuickHull 失败时返回空数组，
     * 调用方回退到体素复合碰撞体。
     */
    public static float[] hullPart(Point3d[] points) {
        if (points == null) return new float[0];
        // 焊接近重合点：超球/超柱等参数化在极点附近会生成大量仅相差 1e-8 量级的点，
        // 不焊接时 QuickHull 可能产生面积趋零的极面（法线退化），导致凸包生成失败。
        // 容差取物体尺度的 1e-6（f32 在这些坐标下约 1e-7 相对精度）。
        double maxAbs = 0.0;
        for (Point3d p : points) {
            if (p == null || !Double.isFinite(p.x) || !Double.isFinite(p.y) || !Double.isFinite(p.z)) {
                continue;
            }
            maxAbs = Math.max(maxAbs, Math.max(Math.abs(p.x), Math.max(Math.abs(p.y), Math.abs(p.z))));
        }
        double weldSq = Math.pow(1.0e-6 * Math.max(1.0, maxAbs), 2.0);
        List<double[]> unique = new ArrayList<>();
        for (Point3d p : points) {
            if (p == null || !Double.isFinite(p.x) || !Double.isFinite(p.y) || !Double.isFinite(p.z)) {
                continue;
            }
            boolean duplicate = false;
            for (double[] q : unique) {
                double dx = q[0] - p.x, dy = q[1] - p.y, dz = q[2] - p.z;
                if (dx * dx + dy * dy + dz * dz <= weldSq) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) unique.add(new double[]{p.x, p.y, p.z});
        }
        if (unique.size() < 4) return new float[0];
        double[] flat = new double[unique.size() * 3];
        for (int i = 0; i < unique.size(); i++) {
            double[] q = unique.get(i);
            flat[i * 3] = q[0];
            flat[i * 3 + 1] = q[1];
            flat[i * 3 + 2] = q[2];
        }
        Point3d[] hv;
        int[][] hf;
        try {
            QuickHull3D hull = new QuickHull3D();
            hull.build(flat);
            hv = hull.getVertices();
            hf = hull.getFaces();
        } catch (RuntimeException e) {
            return new float[0];
        }
        if (hv == null || hf == null || hv.length < 4 || hf.length < 4) return new float[0];
        if (hv.length > MAX_COLLIDER_HULL_VERTICES || hf.length > MAX_COLLIDER_HULL_FACES) {
            // 凸包过于复杂（如指数接近 1 的超球近似球面）：回退体素复合体以控制 SAT 成本。
            return new float[0];
        }

        // 以顶点平均值为内部参考点，确保每个面的绕序为「从外侧看逆时针」。
        double mx = 0.0, my = 0.0, mz = 0.0;
        for (Point3d p : hv) {
            mx += p.x; my += p.y; mz += p.z;
        }
        mx /= hv.length; my /= hv.length; mz /= hv.length;
        int[][] oriented = new int[hf.length][];
        for (int f = 0; f < hf.length; f++) {
            int[] face = hf[f];
            if (face == null || face.length < 3) return new float[0];
            int[] clean = new int[face.length];
            for (int i = 0; i < face.length; i++) {
                if (face[i] < 0 || face[i] >= hv.length) return new float[0];
                clean[i] = face[i];
            }
            double nx = 0.0, ny = 0.0, nz = 0.0;
            for (int i = 0; i < clean.length; i++) {
                Point3d a = hv[clean[i]];
                Point3d b = hv[clean[(i + 1) % clean.length]];
                nx += (a.y - b.y) * (a.z + b.z);
                ny += (a.z - b.z) * (a.x + b.x);
                nz += (a.x - b.x) * (a.y + b.y);
            }
            double len = Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (!(len > 1.0e-12)) return new float[0];
            Point3d p0 = hv[clean[0]];
            double outward = nx * (p0.x - mx) + ny * (p0.y - my) + nz * (p0.z - mz);
            if (outward < 0.0) {
                for (int i = 0; i < clean.length / 2; i++) {
                    int tmp = clean[i];
                    clean[i] = clean[clean.length - 1 - i];
                    clean[clean.length - 1 - i] = tmp;
                }
            }
            oriented[f] = clean;
        }

        int total = HEADER + hv.length * 3;
        for (int[] face : oriented) total += 1 + face.length;
        float[] out = new float[total];
        out[0] = 0f; out[1] = 0f; out[2] = 0f;
        out[3] = hv.length; out[4] = oriented.length; out[5] = 0f; out[6] = KIND_HULL;
        int pos = HEADER;
        for (Point3d p : hv) {
            out[pos++] = (float) p.x;
            out[pos++] = (float) p.y;
            out[pos++] = (float) p.z;
        }
        for (int[] face : oriented) {
            out[pos++] = face.length;
            for (int index : face) out[pos++] = index;
        }
        return out;
    }
}
