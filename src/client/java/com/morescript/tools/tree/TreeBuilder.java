package com.morescript.tools.tree;

import com.github.quickhull3d.Point3d;
import com.morescript.tools.shared.WireframeUtils;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 程序化树的对外门面：骨架生成 / 线框提取 / 网格生成。
 *
 * <p>Patina 只依赖本类，不直接碰算法细节 —— 以后换生成算法（L-system 等）或
 * 接入「2D+偏移」细枝管线时，Patina 的改动面最小。
 */
public final class TreeBuilder {

    /** 线框预览数据：顶点 + 由顶点下标对编码的边集。 */
    public static final class Wire {
        public final Point3d[] vertices;
        public final Set<Long> edges;

        Wire(Point3d[] vertices, Set<Long> edges) {
            this.vertices = vertices;
            this.edges = edges;
        }

        public boolean isEmpty() {
            return vertices == null || vertices.length == 0 || edges == null || edges.isEmpty();
        }
    }

    private TreeBuilder() {
    }

    /** 生成骨架；控制点不足 2 个返回 null。按参数自动选算法。 */
    public static TreeSkeleton skeleton(List<Vec3> gizmos, TreeParams params) {
        if (params != null && params.algorithm == 1) {
            return LSystemGenerator.grow(gizmos, params);
        }
        return SpaceColonization.grow(gizmos, params);
    }

    /** 骨架 → 线框顶点/边（中心线版，预览用，不体素化）。 */
    public static Wire wireframe(TreeSkeleton sk) {
        return wireframe(sk, null, false);
    }

    /**
     * 骨架 → 线框顶点/边。
     *
     * @param params        粗细预览需要真实管几何（传 {@code null} 时退化为中心线）
     * @param showThickness {@code true} = 画每节截面环 + 纵向母线（**能看出枝干粗细/锥度**）；
     *                      {@code false} = 只画中心线（轻量）
     */
    public static Wire wireframe(TreeSkeleton sk, TreeParams params, boolean showThickness) {
        if (sk == null || sk.isEmpty()) {
            return new Wire(new Point3d[0], new HashSet<>());
        }
        if (!showThickness || params == null) {
            return centerlineWire(sk);
        }
        List<TreeMeshBuilder.Tube> tubes = TreeMeshBuilder.buildTubes(sk, params);
        if (tubes.isEmpty()) {
            return centerlineWire(sk);
        }
        List<Point3d> verts = new ArrayList<>();
        Set<Long> edges = new HashSet<>();
        for (TreeMeshBuilder.Tube tube : tubes) {
            int rings = tube.rings.length;
            int cs = tube.rings[0].length;
            int base = verts.size();
            for (Vec3[] ring : tube.rings) {
                for (Vec3 v : ring) {
                    verts.add(new Point3d(v.x, v.y, v.z));
                }
            }
            // 每环截面：圆圈边缘 —— 半径越大环越大，粗细/锥度一眼可见
            for (int i = 0; i < rings; i++) {
                for (int k = 0; k < cs; k++) {
                    int k1 = (k + 1) % cs;
                    edges.add(WireframeUtils.encodeEdge(base + i * cs + k, base + i * cs + k1));
                }
            }
            // 纵向母线：取 cs/4 条（至少 1 条），勾勒走向又不过密
            int step = Math.max(1, cs / 4);
            for (int i = 0; i < rings - 1; i++) {
                for (int k = 0; k < cs; k += step) {
                    edges.add(WireframeUtils.encodeEdge(base + i * cs + k, base + (i + 1) * cs + k));
                }
            }
        }
        return new Wire(verts.toArray(new Point3d[0]), edges);
    }

    private static Wire centerlineWire(TreeSkeleton sk) {
        Point3d[] verts = new Point3d[sk.nodes.size()];
        for (int i = 0; i < sk.nodes.size(); i++) {
            TreeSkeleton.Node n = sk.nodes.get(i);
            verts[i] = new Point3d(n.x, n.y, n.z);
        }
        Set<Long> edges = new HashSet<>();
        for (int i = 0; i < sk.nodes.size(); i++) {
            int par = sk.nodes.get(i).parent;
            if (par >= 0) {
                edges.add(WireframeUtils.encodeEdge(par, i));
            }
        }
        return new Wire(verts, edges);
    }

    /** 骨架 → 粗枝 3D 管状网格。 */
    public static TreeMeshBuilder.Mesh mesh(TreeSkeleton sk, TreeParams params) {
        return TreeMeshBuilder.build(sk, params);
    }

    /** 骨架 → **只含粗枝**的 3D 管网格（细枝由 2D+偏移管线负责）。 */
    public static TreeMeshBuilder.Mesh thickMesh(TreeSkeleton sk, TreeParams params) {
        return TreeMeshBuilder.buildThickMesh(sk, params);
    }

    /**
     * 预览缓存 key：控制点位置 + 影响树形的参数哈希。
     * 控制点移动/增删或参数变化时 key 变化，触发骨架重建。
     */
    public static long previewHash(List<Vec3> gizmos, TreeParams params) {
        long h = params.shapeHash();
        for (Vec3 v : gizmos) {
            h = h * 31 + Double.doubleToLongBits(v.x);
            h = h * 31 + Double.doubleToLongBits(v.y);
            h = h * 31 + Double.doubleToLongBits(v.z);
        }
        return h;
    }
}
