package com.morescript.tools.geonodes.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 网格增量构建器。唯一合法的 Mesh 写入路径。
 * <p>build() 时派生边（面相邻角对 + 显式边，去重且顺序稳定），并校验属性长度。
 */
public final class MeshBuilder {

    private float[] positions = new float[48];
    private int positionFloats = 0;

    private int[] cornerVerts = new int[48];
    private int cornerCount = 0;

    private int[] faceOffsets = new int[17]; // faceCount+1，初值 faceOffsets[0]=0
    private int faceCount = 0;

    private int[] explicitEdges = new int[32]; // 扁平 (a,b)
    private int explicitEdgeCount = 0;

    private final List<Attribute> pendingAttributes = new ArrayList<>();

    public int vertexCount() {
        return positionFloats / 3;
    }

    public int faceCount() {
        return faceCount;
    }

    /** 添加顶点，返回顶点下标。 */
    public int addVertex(float x, float y, float z) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
            throw new IllegalArgumentException("顶点坐标必须是有限值: (" + x + "," + y + "," + z + ")");
        }
        if (positionFloats + 3 > positions.length) {
            positions = java.util.Arrays.copyOf(positions, Math.max(positions.length * 2, positionFloats + 3));
        }
        positions[positionFloats++] = x;
        positions[positionFloats++] = y;
        positions[positionFloats++] = z;
        return vertexCount() - 1;
    }

    public int addVertex(float[] xyz) {
        return addVertex(xyz[0], xyz[1], xyz[2]);
    }

    /** 添加多边形面（至少 3 个顶点，顺序决定绕序）。 */
    public MeshBuilder addFace(int... verts) {
        if (verts == null || verts.length < 3) {
            throw new IllegalArgumentException("面至少需要 3 个顶点");
        }
        int vc = vertexCount();
        for (int v : verts) {
            if (v < 0 || v >= vc) throw new IllegalArgumentException("面顶点下标越界: " + v + " (V=" + vc + ")");
        }
        if (cornerCount + verts.length > cornerVerts.length) {
            cornerVerts = java.util.Arrays.copyOf(cornerVerts,
                    Math.max(cornerVerts.length * 2, cornerCount + verts.length));
        }
        System.arraycopy(verts, 0, cornerVerts, cornerCount, verts.length);
        cornerCount += verts.length;
        if (faceCount + 2 > faceOffsets.length) {
            faceOffsets = java.util.Arrays.copyOf(faceOffsets, Math.max(faceOffsets.length * 2, faceCount + 2));
        }
        faceOffsets[++faceCount] = cornerCount;
        return this;
    }

    public MeshBuilder addTriangle(int a, int b, int c) {
        return addFace(a, b, c);
    }

    public MeshBuilder addQuad(int a, int b, int c, int d) {
        return addFace(a, b, c, d);
    }

    /** 显式边（无面网格，如网格直线）。 */
    public MeshBuilder addEdge(int a, int b) {
        int vc = vertexCount();
        if (a < 0 || a >= vc || b < 0 || b >= vc || a == b) {
            throw new IllegalArgumentException("非法边: (" + a + "," + b + ") V=" + vc);
        }
        if (explicitEdgeCount * 2 + 2 > explicitEdges.length) {
            explicitEdges = java.util.Arrays.copyOf(explicitEdges,
                    Math.max(explicitEdges.length * 2, explicitEdgeCount * 2 + 2));
        }
        explicitEdges[explicitEdgeCount * 2] = a;
        explicitEdges[explicitEdgeCount * 2 + 1] = b;
        explicitEdgeCount++;
        return this;
    }

    public MeshBuilder addAttribute(Attribute a) {
        if (a == null) throw new IllegalArgumentException("属性不能为 null");
        pendingAttributes.add(a);
        return this;
    }

    public Mesh build() {
        int vertexCount = vertexCount();
        int[] faces = java.util.Arrays.copyOf(faceOffsets, faceCount + 1);
        int[] corners = java.util.Arrays.copyOf(cornerVerts, cornerCount);

        // 1. 派生边（规范序、首次出现顺序稳定）
        Map<Long, Integer> edgeIndex = new LinkedHashMap<>();
        List<int[]> edges = new ArrayList<>();
        for (int f = 0; f < faceCount; f++) {
            int start = faces[f], end = faces[f + 1];
            int size = end - start;
            for (int k = 0; k < size; k++) {
                int a = corners[start + k];
                int b = corners[start + (k + 1) % size];
                edgeIndex.computeIfAbsent(edgeKey(a, b), key -> {
                    int idx = edges.size();
                    edges.add(new int[]{Math.min(a, b), Math.max(a, b)});
                    return idx;
                });
            }
        }
        for (int e = 0; e < explicitEdgeCount; e++) {
            int a = explicitEdges[e * 2], b = explicitEdges[e * 2 + 1];
            edgeIndex.computeIfAbsent(edgeKey(a, b), key -> {
                int idx = edges.size();
                edges.add(new int[]{Math.min(a, b), Math.max(a, b)});
                return idx;
            });
        }
        int[] edgeVerts = new int[edges.size() * 2];
        for (int i = 0; i < edges.size(); i++) {
            edgeVerts[i * 2] = edges.get(i)[0];
            edgeVerts[i * 2 + 1] = edges.get(i)[1];
        }

        // 2. 角 → 边
        int[] cornerEdges = new int[corners.length];
        for (int f = 0; f < faceCount; f++) {
            int start = faces[f], end = faces[f + 1];
            int size = end - start;
            for (int k = 0; k < size; k++) {
                int a = corners[start + k];
                int b = corners[start + (k + 1) % size];
                Integer idx = edgeIndex.get(edgeKey(a, b));
                if (idx == null) throw new IllegalStateException("内部错误：角边未派生");
                cornerEdges[start + k] = idx;
            }
        }

        // 3. 属性集合（域计数已确定）
        AttributeSet attrSet = new AttributeSet(
                new int[]{vertexCount, edges.size(), faceCount, corners.length});
        for (Attribute a : pendingAttributes) {
            attrSet.add(a);
        }

        return new Mesh(
                java.util.Arrays.copyOf(positions, positionFloats),
                corners, faces, edgeVerts, cornerEdges, attrSet);
    }

    /** 无向边的稳定 key（min<<32 | max），与 AttributeSet 无依赖。 */
    public static long edgeKey(int a, int b) {
        int lo = Math.min(a, b), hi = Math.max(a, b);
        return ((long) lo << 32) | (hi & 0xFFFFFFFFL);
    }
}
