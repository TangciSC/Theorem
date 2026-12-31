package com.theorem.physics;

import com.github.quickhull3d.Point3d;

/**
 * 由闭合三角/多边形可视化网格计算体积质心（质心与体积，供刚体原点使用）。
 *
 * <p>把每个多边形按扇形三角化，对每个三角形与原点的有向四面体求和：
 * 体积 V = Σ(a·(b×c))/6，一阶矩 M = Σ V_tet·(a+b+c)/4。
 * 对于封闭网格，整体绕序一致时各面贡献同号，因此不要求所有形状都统一成“朝外”
 * 或“朝内”，只要内壳相对于外壳反向即可正确处理空心壳（与现有网格生成一致）。
 * 若网格不封闭、绕序不一致或计算非有限，则返回无效结果，由调用方回退到旧原点。
 */
public final class MassProperties {

    public final boolean valid;
    /** 网格有向体积的绝对值（与面绕序整体方向无关）。 */
    public final double volume;
    public final double centroidX;
    public final double centroidY;
    public final double centroidZ;

    private MassProperties(boolean valid, double volume, double cx, double cy, double cz) {
        this.valid = valid;
        this.volume = volume;
        this.centroidX = cx;
        this.centroidY = cy;
        this.centroidZ = cz;
    }

    public static MassProperties invalid() {
        return new MassProperties(false, 0.0, 0.0, 0.0, 0.0);
    }

    /**
     * @param vertices 网格顶点（任意局部坐标）
     * @param faces    面索引，三角或多边形；内壳应相对外壳反向
     */
    public static MassProperties compute(Point3d[] vertices, int[][] faces) {
        if (vertices == null || faces == null || vertices.length == 0 || faces.length == 0) {
            return invalid();
        }
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (Point3d p : vertices) {
            if (p == null || !Double.isFinite(p.x) || !Double.isFinite(p.y) || !Double.isFinite(p.z)) {
                return invalid();
            }
            minX = Math.min(minX, p.x); maxX = Math.max(maxX, p.x);
            minY = Math.min(minY, p.y); maxY = Math.max(maxY, p.y);
            minZ = Math.min(minZ, p.z); maxZ = Math.max(maxZ, p.z);
        }
        int n = vertices.length;
        double volume6 = 0.0;
        double momentX = 0.0, momentY = 0.0, momentZ = 0.0;
        for (int[] face : faces) {
            if (face == null || face.length < 3) continue;
            for (int j = 0; j < face.length; j++) {
                if (face[j] < 0 || face[j] >= n) return invalid();
            }
            Point3d a = vertices[face[0]];
            for (int i = 1; i < face.length - 1; i++) {
                Point3d b = vertices[face[i]];
                Point3d c = vertices[face[i + 1]];
                double crossX = b.y * c.z - b.z * c.y;
                double crossY = b.z * c.x - b.x * c.z;
                double crossZ = b.x * c.y - b.y * c.x;
                double six = a.x * crossX + a.y * crossY + a.z * crossZ;
                if (!Double.isFinite(six)) return invalid();
                volume6 += six;
                momentX += six * (a.x + b.x + c.x);
                momentY += six * (a.y + b.y + c.y);
                momentZ += six * (a.z + b.z + c.z);
            }
        }
        if (!Double.isFinite(volume6) || Math.abs(volume6) <= 1.0e-12) {
            return invalid();
        }
        double cx = momentX / (4.0 * volume6);
        double cy = momentY / (4.0 * volume6);
        double cz = momentZ / (4.0 * volume6);
        if (!Double.isFinite(cx) || !Double.isFinite(cy) || !Double.isFinite(cz)) {
            return invalid();
        }
        double extent = Math.max(maxX - minX, Math.max(maxY - minY, maxZ - minZ));
        double tol = 1.0e-6 * Math.max(1.0, extent);
        if (cx < minX - tol || cx > maxX + tol || cy < minY - tol || cy > maxY + tol
            || cz < minZ - tol || cz > maxZ + tol) {
            // 绕序不一致或网格不封闭时质心可能跑出包围盒，宁可回退也不移动刚体原点。
            return invalid();
        }
        return new MassProperties(true, Math.abs(volume6) / 6.0, cx, cy, cz);
    }
}
