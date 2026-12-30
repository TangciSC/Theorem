package com.morescript.tools.geonodes.core;

/**
 * 点云（Phase 3 预留）：POINT 域几何，只有位置与 POINT 属性。
 * <p>MVP 不产生该类型；接口保留以稳定 GeometrySet 结构。
 */
public final class PointCloud {

    public static final PointCloud EMPTY = new PointCloud(new float[0], new AttributeSet(new int[]{0, 0, 0, 0}));

    private final float[] positions; // 3*N
    private final AttributeSet attributes;

    public PointCloud(float[] positions, AttributeSet attributes) {
        if (positions == null || positions.length % 3 != 0) {
            throw new IllegalArgumentException("positions 长度必须是 3 的倍数");
        }
        if (attributes == null) throw new IllegalArgumentException("attributes 不能为 null");
        this.positions = positions;
        this.attributes = attributes;
    }

    public int count() {
        return positions.length / 3;
    }

    public boolean isEmpty() {
        return positions.length == 0;
    }

    public float[] positionsRaw() {
        return positions;
    }

    public AttributeSet attributes() {
        return attributes;
    }

    @Override
    public String toString() {
        return "PointCloud[N=" + count() + "]";
    }
}
