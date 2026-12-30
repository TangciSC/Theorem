package com.morescript.tools.shared;

import com.github.quickhull3d.Point3d;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 网格构建工具：将顶面网格加厚为封闭体，以及顶点分组。
 * 提取自 ModellingTool，供各曲面模式复用。
 */
public final class MeshBuilder {

    private MeshBuilder() {}

    /** 加厚结果：双层顶点 + 封闭面。 */
    public static final class ThickMesh {
        public final Point3d[] verts;
        public final List<int[]> faces;

        public ThickMesh(Point3d[] verts, List<int[]> faces) {
            this.verts = verts;
            this.faces = faces;
        }
    }

    /**
     * 将顶面网格沿法线（或 Y 轴）加厚为封闭体：
     * 上半层为原顶点，下半层沿法线偏移 thickness；再补上下表面与边界侧面。
     */
    public static ThickMesh thicken(List<Point3d> topVerts, List<int[]> topFaces,
            Vec3[] nml, double thickness) {
        int n = topVerts.size();

        Point3d[] allVerts = new Point3d[n * 2];
        for (int i = 0; i < n; i++) {
            Point3d p = topVerts.get(i);
            allVerts[i] = new Point3d(p.x, p.y, p.z);
            if (nml != null) {
                Vec3 nm = nml[i];
                allVerts[i + n] = new Point3d(p.x - nm.x * thickness, p.y - nm.y * thickness, p.z - nm.z * thickness);
            } else {
                allVerts[i + n] = new Point3d(p.x, p.y - thickness, p.z);
            }
        }

        return new ThickMesh(allVerts, closeSurface(topFaces, n));
    }

    /**
     * 由顶面三角形封闭出双层体的全部面：顶面 + 反向底面 + 边界侧面。
     *
     * <p>顶点约定：下标 {@code 0..n-1} 为顶层，{@code n..2n-1} 为对应的底层。
     *
     * <p>边界侧面由「只出现一次的边」确定：用 {@link LinkedHashMap} 累计每条无向边，
     * 第二次出现即删除（内部边成对出现被消掉），剩下的即边界边。
     * 用 LinkedHashMap 而非 HashMap 是为了**保证面的输出顺序稳定**（可复现）。
     *
     * <p>此前这段逻辑在 {@code ModellingMeshEngine} 的 computeFlat / computeCatmullRom /
     * computeRevolution 中各内联一份（共 4 份含本处），任一处改动都可能与其他处发散。
     *
     * @param topFaces 顶面三角形（下标指向顶层顶点）
     * @param n        顶层顶点数（底层下标 = 顶层下标 + n）
     */
    public static List<int[]> closeSurface(List<int[]> topFaces, int n) {
        List<int[]> allFaces = new ArrayList<>();
        for (int[] f : topFaces) allFaces.add(new int[]{f[0], f[1], f[2]});
        for (int[] f : topFaces) allFaces.add(new int[]{f[2] + n, f[1] + n, f[0] + n});

        Map<Long, int[]> edgeMap = new LinkedHashMap<>();
        for (int[] f : topFaces) {
            for (int k = 0; k < 3; k++) {
                int a = f[k], b = f[(k + 1) % 3];
                long key = a < b ? ((long) a << 32) | (b & 0xFFFFFFFFL) : ((long) b << 32) | (a & 0xFFFFFFFFL);
                if (!edgeMap.containsKey(key)) edgeMap.put(key, new int[]{a, b});
                else edgeMap.remove(key);
            }
        }
        for (int[] edge : edgeMap.values()) {
            int a = edge[0], b = edge[1];
            allFaces.add(new int[]{a, b, a + n});
            allFaces.add(new int[]{b, b + n, a + n});
        }
        return allFaces;
    }

    /** 顶点分组：距离小于 eps 的顶点合并为一组，返回每顶点的组号。 */
    public static int[] vertexGroups(Point3d[] verts, double eps) {
        int n = verts.length;
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;

        double eps2 = eps * eps;
        for (int i = 0; i < n; i++) {
            Point3d pi = verts[i];
            for (int j = i + 1; j < n; j++) {
                Point3d pj = verts[j];
                double dx = pi.x - pj.x, dy = pi.y - pj.y, dz = pi.z - pj.z;
                if (dx * dx + dy * dy + dz * dz < eps2) {
                    int ri = find(parent, i), rj = find(parent, j);
                    if (ri != rj) parent[ri] = rj;
                }
            }
        }

        Map<Integer, Integer> compress = new LinkedHashMap<>();
        int[] groups = new int[n];
        for (int i = 0; i < n; i++) {
            int root = find(parent, i);
            groups[i] = compress.computeIfAbsent(root, k -> compress.size());
        }
        return groups;
    }

    private static int find(int[] parent, int x) {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    }
}
