package com.morescript.tools.geonodes.core;

/**
 * 字段求值上下文：目标几何 + 目标域 + 域元素数量 + 内建属性访问。
 * <p>一个 ctx 只服务于一个域的一次求值；跨域需要新建 ctx。
 */
public final class FieldContext {

    private final GeometrySet geometry;
    private final AttributeDomain domain;
    private final int size;
    private float[] positionCache;
    private int[] indexCache;

    public FieldContext(GeometrySet geometry, AttributeDomain domain) {
        this.geometry = geometry == null ? GeometrySet.EMPTY : geometry;
        this.domain = domain == null ? AttributeDomain.POINT : domain;
        Mesh mesh = this.geometry.mesh();
        this.size = switch (this.domain) {
            case POINT -> mesh == null ? 0 : mesh.vertexCount();
            case EDGE -> mesh == null ? 0 : mesh.edgeCount();
            case FACE -> mesh == null ? 0 : mesh.faceCount();
            case CORNER -> mesh == null ? 0 : mesh.cornerCount();
            case INSTANCE -> this.geometry.instances() == null ? 0 : this.geometry.instances().count();
        };
    }

    public GeometrySet geometry() {
        return geometry;
    }

    public AttributeDomain domain() {
        return domain;
    }

    public int size() {
        return size;
    }

    public Mesh mesh() {
        return geometry.mesh();
    }

    /**
     * 该域上的"位置"内建属性：返回 float[3*size]。
     * <ul>
     *   <li>POINT → 顶点位置</li>
     *   <li>CORNER → 角所属顶点位置</li>
     *   <li>EDGE → 边两端点中点</li>
     *   <li>FACE → 面顶点质心</li>
     *   <li>INSTANCE / 无网格 → null</li>
     * </ul>
     */
    public float[] position() {
        if (positionCache != null) return positionCache;
        Mesh m = mesh();
        if (m == null) return null;
        float[] src = m.positionsRaw();
        float[] out;
        switch (domain) {
            case POINT -> {
                out = src.clone();
            }
            case CORNER -> {
                int[] corners = m.cornerVertsRaw();
                out = new float[corners.length * 3];
                for (int c = 0; c < corners.length; c++) {
                    int v = corners[c] * 3;
                    out[c * 3] = src[v];
                    out[c * 3 + 1] = src[v + 1];
                    out[c * 3 + 2] = src[v + 2];
                }
            }
            case EDGE -> {
                int[] edges = m.edgeVertsRaw();
                int edgeCount = m.edgeCount();
                out = new float[edgeCount * 3];
                for (int e = 0; e < edgeCount; e++) {
                    int a = edges[e * 2] * 3, b = edges[e * 2 + 1] * 3;
                    out[e * 3] = (src[a] + src[b]) * 0.5f;
                    out[e * 3 + 1] = (src[a + 1] + src[b + 1]) * 0.5f;
                    out[e * 3 + 2] = (src[a + 2] + src[b + 2]) * 0.5f;
                }
            }
            case FACE -> {
                int faceCount = m.faceCount();
                int[] offsets = m.faceOffsetsRaw();
                int[] corners = m.cornerVertsRaw();
                out = new float[faceCount * 3];
                for (int f = 0; f < faceCount; f++) {
                    int start = offsets[f], end = offsets[f + 1];
                    int n = end - start;
                    float sx = 0, sy = 0, sz = 0;
                    for (int c = start; c < end; c++) {
                        int v = corners[c] * 3;
                        sx += src[v];
                        sy += src[v + 1];
                        sz += src[v + 2];
                    }
                    out[f * 3] = sx / n;
                    out[f * 3 + 1] = sy / n;
                    out[f * 3 + 2] = sz / n;
                }
            }
            default -> {
                return null;
            }
        }
        positionCache = out;
        return out;
    }

    /** 该域上的"编号"内建属性：0..size-1。 */
    public int[] index() {
        if (indexCache == null) {
            indexCache = new int[size];
            for (int i = 0; i < size; i++) indexCache[i] = i;
        }
        return indexCache;
    }

    /** 读取 FLOAT 类型的已命名属性（域必须匹配）；不存在/类型不符返回 null。 */
    public float[] namedFloat(String name) {
        Attribute a = attribute(name);
        return a != null && a.type() == AttributeType.FLOAT ? a.floatData() : null;
    }

    /** 读取 VECTOR 类型的已命名属性（返回 float[3*size]）。 */
    public float[] namedVec3(String name) {
        Attribute a = attribute(name);
        return a != null && a.type() == AttributeType.VECTOR ? a.floatData() : null;
    }

    /** 读取 INT 类型的已命名属性。 */
    public int[] namedInt(String name) {
        Attribute a = attribute(name);
        return a != null && a.type() == AttributeType.INT ? a.intData() : null;
    }

    public Attribute attribute(String name) {
        Mesh m = mesh();
        if (m == null) return null;
        Attribute a = m.attributes().getOrNull(name);
        if (a == null) return null;
        return a.domain() == domain ? a : null;
    }

    @Override
    public String toString() {
        return "FieldContext[domain=" + domain + ", size=" + size + "]";
    }
}
