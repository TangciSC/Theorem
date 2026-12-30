package com.morescript.tools.tree;

import com.github.quickhull3d.Point3d;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * 由骨架生成**粗枝 3D 管状网格**（喂给 3D 体素化）。
 *
 * <p>每条「从主干/分叉点出发、中途不再分叉」的链各生成一根变半径管：
 * 截面为正多边形（主干 8 边、枝条 6 边，可调），沿链用平行传输（parallel transport）
 * 求标架，半径逐节点插值 —— 这样锥度是连续的，不会出现台阶。
 *
 * <p><b>中间产物 {@link Tube}</b>：中心线 + 每环半径 + 每环截面顶点。
 * 网格（{@link #build}）和 Patina 的**粗细线框预览**（{@link TreeBuilder#wireframe}）
 * 共用同一份管几何，保证「预览看到的粗细 = 体素化前的真实几何」。
 *
 * <p><b>细枝</b>：半径小于 {@link TreeParams#splitRadius} 的节点，本阶段先用
 * {@link TreeParams#thinFallbackRadius} 作为最小半径并入同一根管（保证整棵树可见且
 * 保留锥度）；二期的「2D+偏移」细枝管线会替换掉这段回退逻辑。
 */
public final class TreeMeshBuilder {

    /** 生成结果：三角网格（顶点 + 三角面索引）。 */
    public static final class Mesh {
        public final Point3d[] vertices;
        public final int[][] faces;

        Mesh(Point3d[] vertices, int[][] faces) {
            this.vertices = vertices;
            this.faces = faces;
        }

        public boolean isEmpty() {
            return vertices == null || vertices.length == 0 || faces == null || faces.length == 0;
        }
    }

    /** 一根管：中心线 + 半径 + 各环截面顶点（网格与线框预览共用）。 */
    public static final class Tube {
        public final Vec3[] centers;
        public final double[] radii;
        public final boolean trunk;
        /** {@code rings[环][截面顶点]}；环数 = 节点数，每环顶点数 = 截面边数。 */
        public final Vec3[][] rings;
        /** 对应骨架节点下标（调试/连续性检测用）。 */
        public final int[] nodes;

        Tube(Vec3[] centers, double[] radii, boolean trunk, Vec3[][] rings, int[] nodes) {
            this.centers = centers;
            this.radii = radii;
            this.trunk = trunk;
            this.rings = rings;
            this.nodes = nodes;
        }
    }

    private TreeMeshBuilder() {
    }

    /** 骨架 → 三角网格（粗枝 3D 管，含两端封口 + 关节球）。 */
    public static Mesh build(TreeSkeleton sk, TreeParams p) {
        List<Point3d> verts = new ArrayList<>();
        List<int[]> faces = new ArrayList<>();
        for (Tube tube : buildTubes(sk, p)) {
            addTubeGeometry(verts, faces, tube);
        }
        addJointSpheres(sk, p, verts, faces, true);
        return new Mesh(verts.toArray(new Point3d[0]), faces.toArray(new int[0][]));
    }

    /**
     * 骨架 → 所有管的几何（不生成三角面）。线框预览（粗细）与体素化网格共用。
     *
     * <p>管半径对细枝做「最小可见半径」回退：{@code max(节点半径, thinFallbackRadius)}，
     * 但不会再统一压成同一个值 —— 因此细枝内部仍保留锥度。
     */
    public static List<Tube> buildTubes(TreeSkeleton sk, TreeParams p) {
        List<Tube> tubes = new ArrayList<>();
        if (sk == null || sk.isEmpty()) return tubes;

        int n = sk.nodes.size();
        int[][] children = childrenOf(sk);

        // ---------- 主干 ----------
        List<Integer> trunk = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (sk.nodes.get(i).trunk) trunk.add(i);
        }
        if (trunk.size() >= 2) {
            Tube t = makeTube(sk, p, trunk, true, true, 0.0);
            if (t != null) tubes.add(t);
        }

        // ---------- 枝条链 ----------
        for (int i = 0; i < n; i++) {
            TreeSkeleton.Node nd = sk.nodes.get(i);
            if (nd.parent < 0 || nd.trunk) continue;
            TreeSkeleton.Node parent = sk.nodes.get(nd.parent);
            boolean chainStart = parent.trunk || parent.children > 1;
            if (!chainStart) continue;

            List<Integer> chain = new ArrayList<>();
            int cur = i;
            while (true) {
                chain.add(cur);
                if (children[cur].length != 1) break;
                int next = children[cur][0];
                if (sk.nodes.get(next).trunk) break;
                cur = next;
            }
            // 链首接上父分叉节点：管子从分叉中心开始，与父管重叠 → 关节不再缺一段
            if (nd.parent >= 0) chain.add(0, nd.parent);
            if (chain.size() >= 2) {
                Tube t = makeTube(sk, p, chain, false, true, 0.0);
                if (t != null) tubes.add(t);
            }
        }
        return tubes;
    }

    /**
     * 只生成「粗枝」管集合：枝条链按 {@link TreeParams#splitRadius} 拆成连续粗段
     * （每段 ≥2 节点才成管），主干整根保留（结构主干不拆）。
     *
     * <p>细枝部分不在这里生成，交给 {@link ThinBranchBuilder} 的 2D+偏移管线。
     */
    public static List<Tube> buildThickTubes(TreeSkeleton sk, TreeParams p) {
        List<Tube> tubes = new ArrayList<>();
        if (sk == null || sk.isEmpty()) return tubes;

        int n = sk.nodes.size();
        int[][] children = childrenOf(sk);

        List<Integer> trunk = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (sk.nodes.get(i).trunk) trunk.add(i);
        }
        if (trunk.size() >= 2) {
            Tube t = makeTube(sk, p, trunk, true, false, 0.0);
            if (t != null) tubes.add(t);
        }

        for (int i = 0; i < n; i++) {
            TreeSkeleton.Node nd = sk.nodes.get(i);
            if (nd.parent < 0 || nd.trunk) continue;
            TreeSkeleton.Node parent = sk.nodes.get(nd.parent);
            boolean chainStart = parent.trunk || parent.children > 1;
            if (!chainStart) continue;

            List<Integer> chain = new ArrayList<>();
            int cur = i;
            while (true) {
                chain.add(cur);
                if (children[cur].length != 1) break;
                int next = children[cur][0];
                if (sk.nodes.get(next).trunk) break;
                cur = next;
            }
            if (chain.size() < 2) continue;
            // 链首接父分叉节点（从分叉中心开始，与父管重叠）
            if (nd.parent >= 0) chain.add(0, nd.parent);

            int runStart = -1;
            for (int k = 0; k <= chain.size(); k++) {
                boolean thick = k < chain.size()
                    && sk.nodes.get(chain.get(k)).radius >= p.splitRadius;
                if (thick && runStart < 0) {
                    runStart = k;
                } else if (!thick && runStart >= 0) {
                    int to = k - 1;
                    // 两端各多带一个节点，并把细节点的半径抬到接近 splitRadius：
                    // 让粗枝管与相邻粗段/2D 细枝在交界处有体积重叠，体素化不会断
                    int from = Math.max(0, runStart - 1);
                    int extTo = Math.min(chain.size() - 1, to + 1);
                    if (extTo - from + 1 >= 2) {
                        Tube t = makeTube(sk, p, chain.subList(from, extTo + 1),
                            false, false, p.splitRadius * 0.9);
                        if (t != null) tubes.add(t);
                    }
                    runStart = -1;
                }
            }
        }
        return tubes;
    }

    /** 骨架 → 仅粗枝的三角网格（3D 体素化用；含关节球）。 */
    public static Mesh buildThickMesh(TreeSkeleton sk, TreeParams p) {
        List<Point3d> verts = new ArrayList<>();
        List<int[]> faces = new ArrayList<>();
        for (Tube tube : buildThickTubes(sk, p)) {
            addTubeGeometry(verts, faces, tube);
        }
        addJointSpheres(sk, p, verts, faces, false);
        return new Mesh(verts.toArray(new Point3d[0]), faces.toArray(new int[0][]));
    }

    /**
     * 在分叉/主枝连接处补球形关节。
     *
     * <p>两根管在分叉点共享的是「中心点」而不是完整截面：两段管各自以不同切线方向
     * 端接，外侧会留出楔形缺口（体素化后表现为关节处断一格）。补一个半径等于该节点
     * 半径的球体，就能把缺口填实，且与管网求并集后表面依然闭合。
     *
     * @param clampToVisible true = 半径至少抬到 splitRadius*0.8（整树回退网格用）
     */
    private static void addJointSpheres(TreeSkeleton sk, TreeParams p,
                                        List<Point3d> verts, List<int[]> faces,
                                        boolean clampToVisible) {
        for (int i = 0; i < sk.nodes.size(); i++) {
            TreeSkeleton.Node nd = sk.nodes.get(i);
            boolean fork = nd.children >= 2;
            boolean attach = !nd.trunk && nd.parent >= 0
                && (sk.nodes.get(nd.parent).trunk || sk.nodes.get(nd.parent).children >= 2);
            if (!fork && !attach) continue;
            double r = nd.radius;
            if (clampToVisible) {
                r = Math.max(r, p.splitRadius * 0.8);
            }
            if (r < p.splitRadius * 0.6) continue;
            addSphere(verts, faces, new Vec3(nd.x, nd.y, nd.z), r, 8, 4);
        }
    }

    /** 低多边形球体（法线朝外；作为关节补洞用，不需要高精度）。 */
    private static void addSphere(List<Point3d> verts, List<int[]> faces,
                                  Vec3 center, double radius, int seg, int rings) {
        int faceStart = faces.size();
        int base = verts.size();
        int top = verts.size();
        verts.add(new Point3d(center.x, center.y + radius, center.z));
        for (int iy = 1; iy < rings; iy++) {
            double v = Math.PI * iy / rings;
            double y = Math.cos(v);
            double rr = Math.sin(v);
            for (int ix = 0; ix < seg; ix++) {
                double u = 2.0 * Math.PI * ix / seg;
                verts.add(new Point3d(center.x + radius * rr * Math.cos(u),
                    center.y + radius * y,
                    center.z + radius * rr * Math.sin(u)));
            }
        }
        int bottom = verts.size();
        verts.add(new Point3d(center.x, center.y - radius, center.z));

        int ringStart = base + 1;
        int storedRings = rings - 1;
        for (int ix = 0; ix < seg; ix++) {
            int ix1 = (ix + 1) % seg;
            faces.add(new int[] { top, ringStart + ix, ringStart + ix1 });
        }
        for (int iy = 0; iy < storedRings - 1; iy++) {
            for (int ix = 0; ix < seg; ix++) {
                int ix1 = (ix + 1) % seg;
                int a = ringStart + iy * seg + ix;
                int b = ringStart + iy * seg + ix1;
                int c = ringStart + (iy + 1) * seg + ix1;
                int d = ringStart + (iy + 1) * seg + ix;
                faces.add(new int[] { a, b, c });
                faces.add(new int[] { a, c, d });
            }
        }
        int lastRing = ringStart + (storedRings - 1) * seg;
        for (int ix = 0; ix < seg; ix++) {
            int ix1 = (ix + 1) % seg;
            faces.add(new int[] { bottom, lastRing + ix1, lastRing + ix });
        }
        // 统一绕序：法线必须朝外（体素化 solid 模式靠有符号 winding 求并集）
        for (int fi = faceStart; fi < faces.size(); fi++) {
            int[] f = faces.get(fi);
            Point3d a = verts.get(f[0]);
            Point3d b = verts.get(f[1]);
            Point3d c = verts.get(f[2]);
            double nx = (b.y - a.y) * (c.z - a.z) - (b.z - a.z) * (c.y - a.y);
            double ny = (b.z - a.z) * (c.x - a.x) - (b.x - a.x) * (c.z - a.z);
            double nz = (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x);
            double cx = (a.x + b.x + c.x) / 3.0 - center.x;
            double cy = (a.y + b.y + c.y) / 3.0 - center.y;
            double cz = (a.z + b.z + c.z) / 3.0 - center.z;
            if (nx * cx + ny * cy + nz * cz < 0) {
                faces.set(fi, new int[] { f[0], f[2], f[1] });
            }
        }
    }

    // ==================== 单根管 ====================

    private static Tube makeTube(TreeSkeleton sk, TreeParams p, List<Integer> chain, boolean trunk,
                                 boolean clampThin, double minRadius) {
        int m = chain.size();
        if (m < 2) return null;

        int cs = trunk ? p.trunkCrossSection : p.branchCrossSection;
        cs = Math.max(4, Math.min(16, cs));

        Vec3[] centers = new Vec3[m];
        double[] radii = new double[m];
        double thin = Math.max(0.05, p.thinFallbackRadius);
        for (int i = 0; i < m; i++) {
            TreeSkeleton.Node nd = sk.nodes.get(chain.get(i));
            centers[i] = new Vec3(nd.x, nd.y, nd.z);
            // 预览/整树：细枝保底 thin（但保留各自差异）；粗枝网格：用真实半径
            double r = clampThin ? Math.max(nd.radius, thin) : Math.max(0.02, nd.radius);
            if (minRadius > 0) {
                r = Math.max(r, minRadius);
            }
            radii[i] = r;
        }

        Vec3[] tangents = new Vec3[m];
        for (int i = 0; i < m; i++) {
            Vec3 t;
            if (i == 0) {
                t = centers[1].subtract(centers[0]);
            } else if (i == m - 1) {
                t = centers[m - 1].subtract(centers[m - 2]);
            } else {
                t = centers[i + 1].subtract(centers[i - 1]);
            }
            tangents[i] = t.lengthSqr() < 1e-12 ? new Vec3(0, 1, 0) : t.normalize();
        }

        // 平行传输标架：法线尽量跟随切线，避免扫管扭曲
        Vec3[] normals = new Vec3[m];
        normals[0] = anyPerpendicular(tangents[0]);
        for (int i = 1; i < m; i++) {
            Vec3 t = tangents[i];
            Vec3 nPrev = normals[i - 1];
            Vec3 n = nPrev.subtract(t.scale(nPrev.dot(t)));
            if (n.lengthSqr() < 1e-10) {
                n = anyPerpendicular(t);
            }
            normals[i] = n.normalize();
        }

        Vec3[][] rings = new Vec3[m][cs];
        for (int i = 0; i < m; i++) {
            Vec3 t = tangents[i];
            Vec3 nrm = normals[i];
            Vec3 b = t.cross(nrm).normalize();
            double r = radii[i];
            for (int k = 0; k < cs; k++) {
                double a = 2.0 * Math.PI * k / cs;
                rings[i][k] = centers[i]
                    .add(nrm.scale(Math.cos(a) * r))
                    .add(b.scale(Math.sin(a) * r));
            }
        }
        return new Tube(centers, radii, trunk, rings,
            chain.stream().mapToInt(Integer::intValue).toArray());
    }

    /** 把一根管写成三角网格（侧面 + 两端封口）。 */
    private static void addTubeGeometry(List<Point3d> verts, List<int[]> faces, Tube tube) {
        int m = tube.rings.length;
        int cs = tube.rings[0].length;
        int base = verts.size();

        for (Vec3[] ring : tube.rings) {
            for (Vec3 v : ring) {
                verts.add(new Point3d(v.x, v.y, v.z));
            }
        }

        // 侧面
        for (int i = 0; i < m - 1; i++) {
            for (int k = 0; k < cs; k++) {
                int k1 = (k + 1) % cs;
                int a = base + i * cs + k;
                int b = base + i * cs + k1;
                int c = base + (i + 1) * cs + k1;
                int d = base + (i + 1) * cs + k;
                faces.add(new int[] { a, b, c });
                faces.add(new int[] { a, c, d });
            }
        }

        // 起点封口（法线 -tangent）
        int startCenter = verts.size();
        Vec3 c0 = tube.centers[0];
        verts.add(new Point3d(c0.x, c0.y, c0.z));
        for (int k = 0; k < cs; k++) {
            int k1 = (k + 1) % cs;
            faces.add(new int[] { startCenter, base + k1, base + k });
        }

        // 终点封口（法线 +tangent）
        int endCenter = verts.size();
        Vec3 cEnd = tube.centers[m - 1];
        verts.add(new Point3d(cEnd.x, cEnd.y, cEnd.z));
        int endRing = base + (m - 1) * cs;
        for (int k = 0; k < cs; k++) {
            int k1 = (k + 1) % cs;
            faces.add(new int[] { endCenter, endRing + k, endRing + k1 });
        }
    }

    // ==================== 工具 ====================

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

    /** 任取一个与 t 垂直的单位向量。 */
    private static Vec3 anyPerpendicular(Vec3 t) {
        Vec3 axis = Math.abs(t.y) < 0.9 ? new Vec3(0, 1, 0) : new Vec3(1, 0, 0);
        Vec3 n = t.cross(axis);
        if (n.lengthSqr() < 1e-10) {
            n = t.cross(new Vec3(0, 0, 1));
        }
        return n.lengthSqr() < 1e-10 ? new Vec3(1, 0, 0) : n.normalize();
    }
}
