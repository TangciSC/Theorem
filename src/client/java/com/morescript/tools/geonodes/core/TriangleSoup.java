package com.morescript.tools.geonodes.core;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 三角汤：把 {@link GeometrySet} 展开成体素化引擎可直接消费的「三角形 + 世界坐标顶点」扁平数组。
 *
 * <h2>为什么需要这一层</h2>
 * <p>本系统 core 的几何表示是索引网格（{@link Mesh}：共享顶点 + 多边形面 + 属性），而旧体素化
 * 引擎（{@code NativeMesh.voxelize}）只吃两样东西：{@code double[]} 顶点流（3 个 double 一个点）
 * 与 {@code int[]} 面索引流（3 个 int 一个三角形）。本类就是这两套表示之间的**唯一**转换点：
 * 三角化 + 逐角展开 + 实例展开 + 偏移平移 + 包围盒计算，一次性完成。
 *
 * <h2>三角化策略（逐角展开）</h2>
 * <p>对每个面做<b>扇形三角化</b>（{@code (c0, ci, ci+1)}，与 {@link MeshOps#triangulate} 同一算法），
 * 但顶点按<b>面角</b>逐角展开：每个面的每个角各写一个顶点，不跨面共享。
 * <ul>
 *   <li>这是真正的 "triangle soup" 语义：{@code cube(1,1,1)}（6 个四边形 / 24 个角）展开后是
 *       <b>24 顶点 / 12 三角形</b>；</li>
 *   <li>不直接调用 {@link MeshOps#triangulate}：那个方法保持共享顶点与顶点下标不变（cube 仍是 8 顶点），
 *       调用后再展开需要额外的顶点身份重映射；直接对原面做扇形三角化更短、语义更明确。</li>
 * </ul>
 *
 * <h2>实例展开</h2>
 * <p>{@link Instances} 递归展开（深度上限 {@value #MAX_INSTANCE_DEPTH}）：世界矩阵
 * {@code parent × instance.transform()}（列主序，{@link Mat4#multiply}），父级初始化为
 * 「平移 offset」矩阵。mesh 分量做「矩阵变换后三角化展开」；instances 分量继续递归；
 * points 分量无法体素化 → 跳过并记警告 {@link #WARN_POINTS_UNSUPPORTED}。
 *
 * <h2>线程与纯度</h2>
 * <p>本类<b>纯 Java</b>，只依赖 core（不 import Minecraft / Axiom / ImGui），可脱离游戏独立编译
 * 与单测（见 {@code OnlySt/geonodes-check/voxelsoup_selfcheck.java}）。不可变：构造完成后
 * 数组只读（调用方不得修改）。
 */
public final class TriangleSoup {

    /** 允许体素化的最大包围盒格数（{@code nx*ny*nz}）；超过则该帧不提交（主线程 OOM 护栏）。 */
    public static final long MAX_CELLS = 2_000_000L;

    /** 实例嵌套展开深度上限（root 为 0；允许 8 层实例嵌套）。 */
    public static final int MAX_INSTANCE_DEPTH = 8;

    // 警告键（i18n；由 nodes 双语文案提供。core 不依赖 I18n，这里只存裸键）。
    public static final String WARN_NO_GEOMETRY = "geonodes.warn.voxel_no_geometry";
    public static final String WARN_POINTS_UNSUPPORTED = "geonodes.warn.voxel_points_unsupported";
    public static final String WARN_INSTANCE_DEPTH = "geonodes.warn.voxel_instance_depth";

    /** 顶点流：{@code 3*V}，世界坐标（已应用 offset 与实例变换）。 */
    public final double[] vertices;
    /** 面索引流：{@code 3*F}，每 3 个 int 一个三角形，值域 {@code [0, V)}。 */
    public final int[] faces;
    /** 整数包围盒：{@code {minX,minY,minZ,maxX,maxY,maxZ}}（顶点 floor/ceil，含端点）；无顶点时全 0。 */
    public final int[] bounds;
    /** 展开过程中的警告（i18n 键，去重、保持首次出现顺序）。 */
    public final List<String> warnings;

    private TriangleSoup(double[] vertices, int[] faces, int[] bounds, List<String> warnings) {
        this.vertices = vertices;
        this.faces = faces;
        this.bounds = bounds;
        this.warnings = warnings;
    }

    /** 没有任何可体素化的三角形（无面 / 无线条网格）返回 true。 */
    public boolean isEmpty() {
        return vertices.length == 0 || faces.length == 0;
    }

    /**
     * 包围盒格数 {@code (maxX-minX+1)*(maxY-minY+1)*(maxZ-minZ+1)}，带溢出保护。
     * 无顶点返回 0；乘法溢出返回 {@link Long#MAX_VALUE}（调用方按 &gt; {@link #MAX_CELLS} 处理即可）。
     */
    public long cellVolume() {
        if (vertices.length == 0) {
            return 0L;
        }
        long nx = (long) bounds[3] - (long) bounds[0] + 1L;
        long ny = (long) bounds[4] - (long) bounds[1] + 1L;
        long nz = (long) bounds[5] - (long) bounds[2] + 1L;
        if (nx <= 0L || ny <= 0L || nz <= 0L) {
            return 0L;
        }
        // 先做除法判断再乘，避免 long 回绕成负数（大坐标/大缩放时可能发生）
        if (nx > Long.MAX_VALUE / ny) {
            return Long.MAX_VALUE;
        }
        long nxy = nx * ny;
        if (nxy > Long.MAX_VALUE / nz) {
            return Long.MAX_VALUE;
        }
        return nxy * nz;
    }

    /**
     * 展开几何为三角汤。
     *
     * @param g      几何集合（可为 null → 视为空几何，记 {@link #WARN_NO_GEOMETRY}）
     * @param offset 世界偏移（长度 &lt;3 或 null 视为 (0,0,0)）
     */
    public static TriangleSoup of(GeometrySet g, float[] offset) {
        float ox = 0f, oy = 0f, oz = 0f;
        if (offset != null && offset.length >= 3) {
            ox = offset[0];
            oy = offset[1];
            oz = offset[2];
        }
        Builder b = new Builder();
        Mat4 root = Mat4.fromTranslation(ox, oy, oz);
        if (g == null || g.isEmpty()) {
            b.warn(WARN_NO_GEOMETRY);
        } else {
            b.appendGeometry(g, root, 0);
            if (b.vertexCount() == 0 || b.triangleCount() == 0) {
                // points-only / 空实例源 / 只有线网格：都归到「没有可体素化几何」
                b.warn(WARN_NO_GEOMETRY);
            }
        }
        return b.build();
    }

    // ==================================================================
    // 构建器（append-only；只为一次 of() 存活）
    // ==================================================================

    private static final class Builder {

        private double[] verts = new double[3 * 256];
        private int vertexCount;
        private int[] tris = new int[3 * 256];
        private int faceCount;
        private final Set<String> warnings = new LinkedHashSet<>();

        // 包围盒（只统计有限值；NaN/Inf 在写入时按 0 处理）
        private boolean hasVertex;
        private double minX, minY, minZ, maxX, maxY, maxZ;

        int vertexCount() {
            return vertexCount;
        }

        int triangleCount() {
            return faceCount;
        }

        void warn(String key) {
            if (key != null && !key.isEmpty()) {
                warnings.add(key);
            }
        }

        private void appendGeometry(GeometrySet g, Mat4 parent, int depth) {
            if (g == null || g.isEmpty()) {
                return;
            }
            // mesh：变换 + 逐角展开
            Mesh mesh = g.mesh();
            if (mesh != null && !mesh.isEmpty()) {
                appendMesh(mesh, parent);
            }
            // instances：世界矩阵复合后递归；深度上限防止实例自引用/爆炸
            Instances instances = g.instances();
            if (instances != null && !instances.isEmpty()) {
                if (depth >= MAX_INSTANCE_DEPTH) {
                    warn(WARN_INSTANCE_DEPTH);
                    return;
                }
                for (Instances.Instance inst : instances.entries()) {
                    // 列主序：world = parent × local（先应用实例局部变换，再应用父级变换）
                    Mat4 world = parent.multiply(inst.transform());
                    appendGeometry(inst.source(), world, depth + 1);
                }
            }
            // points：旧引擎只吃三角网格，点云无法体素化 → 跳过并提示
            PointCloud points = g.points();
            if (points != null && !points.isEmpty()) {
                warn(WARN_POINTS_UNSUPPORTED);
            }
        }

        private void appendMesh(Mesh mesh, Mat4 transform) {
            Mesh m = isIdentity(transform) ? mesh : MeshOps.transform(mesh, transform);
            float[] pos = m.positionsRaw();
            int[] cornerVerts = m.cornerVertsRaw();
            int[] faceOffsets = m.faceOffsetsRaw();
            int faceTotal = m.faceCount();
            for (int f = 0; f < faceTotal; f++) {
                int start = faceOffsets[f];
                int n = faceOffsets[f + 1] - start;
                if (n < 3) {
                    continue; // 退化面（Mesh 构造期已禁止，双保险）
                }
                // 逐角展开：该面的 n 个角各写一个 soup 顶点
                int base = vertexCount;
                for (int k = 0; k < n; k++) {
                    int vi = cornerVerts[start + k];
                    addVertex(pos[vi * 3], pos[vi * 3 + 1], pos[vi * 3 + 2]);
                }
                // 扇形三角化（与 MeshOps.triangulate 同一算法）
                for (int k = 1; k < n - 1; k++) {
                    addTriangle(base, base + k, base + k + 1);
                }
            }
        }

        private void addVertex(double x, double y, double z) {
            // 非有限值按 0 处理：NaN 一旦进入体素化内点判定会污染整批结果（且无法 floor/ceil）
            double sx = Double.isFinite(x) ? x : 0.0;
            double sy = Double.isFinite(y) ? y : 0.0;
            double sz = Double.isFinite(z) ? z : 0.0;
            int need = vertexCount * 3 + 3;
            if (need > verts.length) {
                verts = java.util.Arrays.copyOf(verts, Math.max(need, verts.length * 2));
            }
            verts[vertexCount * 3] = sx;
            verts[vertexCount * 3 + 1] = sy;
            verts[vertexCount * 3 + 2] = sz;
            vertexCount++;
            if (!hasVertex) {
                hasVertex = true;
                minX = maxX = sx;
                minY = maxY = sy;
                minZ = maxZ = sz;
            } else {
                if (sx < minX) minX = sx;
                if (sx > maxX) maxX = sx;
                if (sy < minY) minY = sy;
                if (sy > maxY) maxY = sy;
                if (sz < minZ) minZ = sz;
                if (sz > maxZ) maxZ = sz;
            }
        }

        private void addTriangle(int a, int b, int c) {
            int need = faceCount * 3 + 3;
            if (need > tris.length) {
                tris = java.util.Arrays.copyOf(tris, Math.max(need, tris.length * 2));
            }
            tris[faceCount * 3] = a;
            tris[faceCount * 3 + 1] = b;
            tris[faceCount * 3 + 2] = c;
            faceCount++;
        }

        TriangleSoup build() {
            int vLen = vertexCount * 3;
            int fLen = faceCount * 3;
            double[] outVerts = java.util.Arrays.copyOf(verts, vLen);
            int[] outFaces = java.util.Arrays.copyOf(tris, fLen);
            int[] outBounds = new int[6];
            if (hasVertex) {
                outBounds[0] = floorClamped(minX);
                outBounds[1] = floorClamped(minY);
                outBounds[2] = floorClamped(minZ);
                outBounds[3] = ceilClamped(maxX);
                outBounds[4] = ceilClamped(maxY);
                outBounds[5] = ceilClamped(maxZ);
            }
            return new TriangleSoup(outVerts, outFaces, outBounds, List.copyOf(warnings));
        }
    }

    // ==================================================================
    // 工具
    // ==================================================================

    private static boolean isIdentity(Mat4 m) {
        float[] r = m.raw();
        return r[0] == 1f && r[1] == 0f && r[2] == 0f && r[3] == 0f
                && r[4] == 0f && r[5] == 1f && r[6] == 0f && r[7] == 0f
                && r[8] == 0f && r[9] == 0f && r[10] == 1f && r[11] == 0f
                && r[12] == 0f && r[13] == 0f && r[14] == 0f && r[15] == 1f;
    }

    /** double → int（floor），超出 int 范围按饱和处理（后续 cellVolume 会命中 too_large 护栏）。 */
    private static int floorClamped(double v) {
        if (!(v > (double) Integer.MIN_VALUE)) return Integer.MIN_VALUE;
        if (v >= (double) Integer.MAX_VALUE) return Integer.MAX_VALUE;
        return (int) Math.floor(v);
    }

    /** double → int（ceil），超界饱和。 */
    private static int ceilClamped(double v) {
        if (v <= (double) Integer.MIN_VALUE) return Integer.MIN_VALUE;
        if (!(v < (double) Integer.MAX_VALUE)) return Integer.MAX_VALUE;
        return (int) Math.ceil(v);
    }

    @Override
    public String toString() {
        return "TriangleSoup[V=" + (vertices.length / 3) + ", F=" + (faces.length / 3)
                + ", bounds=" + java.util.Arrays.toString(bounds)
                + (warnings.isEmpty() ? "" : ", warnings=" + warnings) + "]";
    }
}
