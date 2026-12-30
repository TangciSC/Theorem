package com.morescript.tools.geonodes.core;

/**
 * 几何集合：一次求值产出的几何容器（每类分量至多一个，Blender GeometrySet 语义）。
 * <p>MVP 只实现 mesh 分量；points/instances 为 Phase 3 预留字段。
 * <p>不可变：组合操作返回新对象。
 */
public final class GeometrySet {

    public static final GeometrySet EMPTY = new GeometrySet(null, null, null);

    private final Mesh mesh;
    private final PointCloud points;
    private final Instances instances;

    private GeometrySet(Mesh mesh, PointCloud points, Instances instances) {
        this.mesh = mesh;
        this.points = points;
        this.instances = instances;
    }

    public static GeometrySet of(Mesh mesh) {
        if (mesh == null || mesh.isEmpty()) return EMPTY;
        return new GeometrySet(mesh, null, null);
    }

    public static GeometrySet ofPoints(PointCloud points) {
        if (points == null || points.isEmpty()) return EMPTY;
        return new GeometrySet(null, points, null);
    }

    public static GeometrySet ofInstances(Instances instances) {
        if (instances == null || instances.isEmpty()) return EMPTY;
        return new GeometrySet(null, null, instances);
    }

    /** 把多个几何集合机械合并（Join 节点的辅助；同类型 mesh 由调用方合并）。 */
    public static GeometrySet empty() {
        return EMPTY;
    }

    public Mesh mesh() {
        return mesh;
    }

    public PointCloud points() {
        return points;
    }

    public Instances instances() {
        return instances;
    }

    public boolean isEmpty() {
        return (mesh == null || mesh.isEmpty())
                && (points == null || points.isEmpty())
                && (instances == null || instances.isEmpty());
    }

    public boolean hasMesh() {
        return mesh != null && !mesh.isEmpty();
    }

    @Override
    public String toString() {
        return "GeometrySet[mesh=" + (mesh == null ? "null" : mesh.toString())
                + ", points=" + (points == null ? "null" : points.toString())
                + ", instances=" + (instances == null ? "null" : instances.toString()) + "]";
    }
}
