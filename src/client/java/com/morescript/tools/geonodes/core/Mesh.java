package com.morescript.tools.geonodes.core;

/**
 * 网格：顶点位置 + 多边形面（角索引）+ 派生边 + 属性集合。
 * <p>约定（构造时校验）：
 * <ul>
 *   <li>positions: 3*V，局部坐标，单位=方块，Y-up</li>
 *   <li>cornerVerts: 所有面的角顶点下标，按面顺序拼接</li>
 *   <li>faceOffsets: F+1，面 f 的角区间 [f, f+1)</li>
 *   <li>edgeVerts: 2*E，每条边的两个顶点（规范序 min&lt;max）</li>
 *   <li>cornerEdges: L，每个角对应边的下标（角 c 与 c+1 之间的边）</li>
 *   <li>attributes: 各域属性；position 为内置属性（即 positions），不重复存储</li>
 * </ul>
 * <p><b>只读约定</b>：返回的数组是内部存储，调用方不得修改；节点输出新 Mesh（不做就地修改）。
 * 构造器与 {@link MeshBuilder} 是唯一合法的写入路径。
 */
public final class Mesh {

    public static final Mesh EMPTY = new Mesh(
            new float[0], new int[0], new int[]{0}, new int[0], new int[0],
            new AttributeSet(new int[]{0, 0, 0, 0}));

    private final float[] positions;
    private final int[] cornerVerts;
    private final int[] faceOffsets;
    private final int[] edgeVerts;
    private final int[] cornerEdges;
    private final AttributeSet attributes;

    public Mesh(float[] positions, int[] cornerVerts, int[] faceOffsets,
                int[] edgeVerts, int[] cornerEdges, AttributeSet attributes) {
        if (positions == null || cornerVerts == null || faceOffsets == null
                || edgeVerts == null || cornerEdges == null || attributes == null) {
            throw new IllegalArgumentException("Mesh 构造参数不能为 null");
        }
        if (positions.length % 3 != 0) {
            throw new IllegalArgumentException("positions 长度必须是 3 的倍数: " + positions.length);
        }
        if (faceOffsets.length < 1 || faceOffsets[0] != 0
                || faceOffsets[faceOffsets.length - 1] != cornerVerts.length) {
            throw new IllegalArgumentException("faceOffsets 不合法");
        }
        if (edgeVerts.length % 2 != 0) {
            throw new IllegalArgumentException("edgeVerts 长度必须是 2 的倍数");
        }
        if (cornerEdges.length != cornerVerts.length) {
            throw new IllegalArgumentException("cornerEdges 长度必须等于 cornerVerts 长度");
        }
        int vertexCount = positions.length / 3;
        int edgeCount = edgeVerts.length / 2;
        int faceCount = faceOffsets.length - 1;
        for (int f = 0; f < faceCount; f++) {
            int size = faceOffsets[f + 1] - faceOffsets[f];
            if (size < 3) throw new IllegalArgumentException("面 " + f + " 的角数 < 3: " + size);
            if (faceOffsets[f + 1] < faceOffsets[f]) throw new IllegalArgumentException("faceOffsets 非单调: " + f);
        }
        for (int c = 0; c < cornerVerts.length; c++) {
            int v = cornerVerts[c];
            if (v < 0 || v >= vertexCount) throw new IllegalArgumentException("角顶点越界: " + v);
        }
        for (int e = 0; e < edgeCount; e++) {
            int a = edgeVerts[e * 2], b = edgeVerts[e * 2 + 1];
            if (a < 0 || a >= vertexCount || b < 0 || b >= vertexCount || a == b) {
                throw new IllegalArgumentException("非法边: " + e + " (" + a + "," + b + ")");
            }
        }
        int[] counts = {vertexCount, edgeCount, faceCount, cornerVerts.length};
        int[] actual = attributes.domainCounts();
        for (int i = 0; i < counts.length; i++) {
            if (actual[i] != counts[i]) {
                throw new IllegalArgumentException("属性集合域计数与拓扑不一致: domain=" + i
                        + " expected=" + counts[i] + " actual=" + actual[i]);
            }
        }
        this.positions = positions;
        this.cornerVerts = cornerVerts;
        this.faceOffsets = faceOffsets;
        this.edgeVerts = edgeVerts;
        this.cornerEdges = cornerEdges;
        this.attributes = attributes;
    }

    // ------------------------------------------------------------------
    // 拓扑查询
    // ------------------------------------------------------------------

    public int vertexCount() {
        return positions.length / 3;
    }

    public int edgeCount() {
        return edgeVerts.length / 2;
    }

    public int faceCount() {
        return faceOffsets.length - 1;
    }

    public int cornerCount() {
        return cornerVerts.length;
    }

    public boolean isEmpty() {
        return vertexCount() == 0 && faceCount() == 0 && edgeCount() == 0;
    }

    /** 顶点位置分量（只读访问用）。 */
    public float position(int vertex, int component) {
        return positions[vertex * 3 + component];
    }

    /** 面 f 的角数。 */
    public int faceSize(int face) {
        return faceOffsets[face + 1] - faceOffsets[face];
    }

    /** 面 f 的顶点下标副本。 */
    public int[] faceVertices(int face) {
        int start = faceOffsets[face], end = faceOffsets[face + 1];
        int[] out = new int[end - start];
        System.arraycopy(cornerVerts, start, out, 0, out.length);
        return out;
    }

    /** 角 c 的顶点下标。 */
    public int cornerVertex(int corner) {
        return cornerVerts[corner];
    }

    /** 边 e 的两个顶点（返回 int[2]，新数组）。 */
    public int[] edgeVertices(int edge) {
        return new int[]{edgeVerts[edge * 2], edgeVerts[edge * 2 + 1]};
    }

    // ------------------------------------------------------------------
    // 原始数组访问（只读！）
    // ------------------------------------------------------------------

    public float[] positionsRaw() {
        return positions;
    }

    public int[] cornerVertsRaw() {
        return cornerVerts;
    }

    public int[] faceOffsetsRaw() {
        return faceOffsets;
    }

    public int[] edgeVertsRaw() {
        return edgeVerts;
    }

    public int[] cornerEdgesRaw() {
        return cornerEdges;
    }

    public AttributeSet attributes() {
        return attributes;
    }

    /** 各域元素数量数组（POINT/EDGE/FACE/CORNER）。 */
    public int[] domainCounts() {
        return new int[]{vertexCount(), edgeCount(), faceCount(), cornerCount()};
    }

    /** 属性写入版（仅 MeshBuilder 构建期使用；返回新副本，绝不改本对象）。 */
    public Mesh withAttribute(Attribute a) {
        AttributeSet copySet = new AttributeSet(domainCounts());
        for (Attribute existing : attributes.all()) copySet.add(existing.copy());
        copySet.add(a.copy());
        return new Mesh(positions, cornerVerts, faceOffsets, edgeVerts, cornerEdges, copySet);
    }

    /** 换位置（共享拓扑与属性；用于位移类节点）。 */
    public Mesh withPositions(float[] newPositions) {
        if (newPositions == null || newPositions.length != positions.length) {
            throw new IllegalArgumentException("新位置数组长度必须与原网格一致");
        }
        return new Mesh(newPositions, cornerVerts, faceOffsets, edgeVerts, cornerEdges, attributes);
    }

    /** 深拷贝（数据数组 + 属性）。 */
    public Mesh copy() {
        return new Mesh(positions.clone(), cornerVerts.clone(), faceOffsets.clone(),
                edgeVerts.clone(), cornerEdges.clone(), attributes.copy());
    }

    /** 轴对齐包围盒：返回 {minX,minY,minZ,maxX,maxY,maxZ}；空网格返回全 0。 */
    public float[] bounds() {
        if (positions.length == 0) return new float[6];
        float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY, minZ = Float.POSITIVE_INFINITY;
        float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY, maxZ = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < positions.length; i += 3) {
            float x = positions[i], y = positions[i + 1], z = positions[i + 2];
            if (x < minX) minX = x;
            if (y < minY) minY = y;
            if (z < minZ) minZ = z;
            if (x > maxX) maxX = x;
            if (y > maxY) maxY = y;
            if (z > maxZ) maxZ = z;
        }
        return new float[]{minX, minY, minZ, maxX, maxY, maxZ};
    }

    @Override
    public String toString() {
        return "Mesh[V=" + vertexCount() + ", E=" + edgeCount() + ", F=" + faceCount()
                + ", C=" + cornerCount() + ", attrs=" + attributes.size() + "]";
    }
}
