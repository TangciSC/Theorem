package com.theorem.physics;

import com.github.quickhull3d.Point3d;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 把刚体局部三角网格体素化，并贪心合并为若干局部 OBB。
 *
 * <p>占用度用多根带轻微扰动的 +Y 射线做奇偶判定：对每个 (x,z) 列求所有与网格的交点 y，
 * 按交点区间填充体素。该方式不依赖面朝向，能直接处理凹形（圆环/圆管）和带内壳的空心网格。
 * 随后按 x→y→z 贪心扩张合并相邻体素，减少局部盒数量；所有碰撞仍由现有 OBB SAT
 * 求解器处理，因此球、盒以外的形状无需引入新的碰撞算法。
 *
 * <p>仅按体素中心采样会漏掉尖角：圆锥/棱锥尖端处截面积小于一个体素，最低体素中心落在
 * 形状外，碰撞体会比可见网格短，看起来像尖端插进了地面。因此射线填充后还会额外覆盖
 * “显著尖角”和“局部 AABB 极值”顶点。尖角用角亏损判定（2π 减去该顶点周围所有
 * 三角面角之和）：圆柱、圆环等平滑/可展曲面的角亏损接近 0，而圆锥、棱锥、
 * 二十面体等尖顶的角亏损很大。显著尖角不再填满一个整格（那会在 0.5 m 体素尺度上
 * 制造一个宽平面支撑，使倒立尖物被人为稳定），而是添加一个包含该顶点、略向体内
 * 偏移的极小“球护块”（半径约 4 mm）并把尖端轮廓体素清理掉。球与平面是单点接触，
 * 不会拼出落在质心正下方的假支承面；AABB 极值顶点若未被体素覆盖，也以护块保证
 * 碰撞体到达网格包围盒边界。该体素路径只用于空心/凹形（圆环、圆管）网格；凸实心
 * 形状由 ShapeTool 直接生成凸包碰撞体，不再经过体素化。
 *
 * <p>返回的碰撞部件每项 7 个 float：[cx,cy,cz,hx,hy,hz,kind]。
 * kind=0 为 OBB（h 为半尺寸）；kind=1 为解析球（hx/hy/hz 均为半径）。
 */
public final class CollisionVoxelizer {

    /** 普通形状沿最长轴的目标体素段数。 */
    public static final int DEFAULT_RESOLUTION = 12;
    /** 空心壳层较薄，采用较低分辨率控制局部盒数量。 */
    public static final int HOLLOW_RESOLUTION = 10;
    private static final int MIN_RESOLUTION = 4;
    private static final int MAX_RESOLUTION = 24;
    /**
     * 顶点角亏损超过 8° 即视为需要特征护块的棱/尖角。实测默认参数下：
     * 圆锥/圆台边缘约 19–23°、圆柱/圆管边缘 15°、棱锥底角 111°、正二十面体 60°；
     * 圆环最大约 4.4°、球/胶囊约 1.9°。较低阈值能把“截锥小顶面”和“圆柱端缘”
     * 的整格平底换成真实端缘的小球护块，而不会把圆环/球当作尖角处理。
     */
    private static final double SHARP_VERTEX_ANGLE_DEFICIT = Math.toRadians(8.0);
    /** 顶点到网格 AABB 面的距离容差（相对整体尺寸），用于识别包围盒极值顶点。 */
    private static final double MESH_BOUNDARY_EPS = 1.0e-7;
    /** 顶点恰在体素边界上时，同时标记相邻体素，保持尖顶碰撞的对称性。 */
    private static final double GRID_BOUNDARY_EPS = 1.0e-9;
    /** 内在尖角的球护块半径（米）。取毫米级，避免把尖端磨圆成可站立的平底。 */
    private static final double FEATURE_GUARD_RADIUS = 0.004;
    /** 球心沿切向错开的比例（相对护块半径），用于打破理想点接触的对称平衡。 */
    private static final double FEATURE_GUARD_TANGENT = 0.6;
    private static final int PART_STRIDE = 7;
    private static final int PART_KIND_OBB = 0;
    private static final int PART_KIND_SPHERE = 1;
    /** 每个体素列的三根射线的小幅 x/z 偏移（体素尺寸的比例）。 */
    private static final double[][] COLUMN_JITTER = {
        {0.173, 0.091},
        {-0.083, 0.157},
        {0.113, -0.199},
    };

    private CollisionVoxelizer() {}

    /**
     * @param vertices   刚体局部坐标（AABB 居中）下的网格顶点
     * @param faces      三角/多边形面，索引指向 vertices；可包含空心内壳
     * @param hx,hy,hz   局部包围盒半尺寸，作为体素网格边界
     * @param resolution 沿最长轴的目标段数（4..24）
     * @return 展平的碰撞部件数组，每项 7 个 float：[cx,cy,cz,hx,hy,hz,kind]；
     *         kind=0 是 OBB，kind=1 是半径等于 hx/hy/hz 的解析球；无有效部件时为空数组
     */
    public static float[] voxelize(
        Point3d[] vertices,
        int[][] faces,
        float hx,
        float hy,
        float hz,
        int resolution
    ) {
        if (vertices == null || faces == null || hx <= 0f || hy <= 0f || hz <= 0f) {
            return new float[0];
        }
        int n = Math.max(MIN_RESOLUTION, Math.min(MAX_RESOLUTION, resolution));
        double maxHalf = Math.max(hx, Math.max(hy, hz));
        double targetCell = 2.0 * maxHalf / n;
        int nx = Math.max(1, (int) Math.ceil(2.0 * hx / targetCell));
        int ny = Math.max(1, (int) Math.ceil(2.0 * hy / targetCell));
        int nz = Math.max(1, (int) Math.ceil(2.0 * hz / targetCell));
        // 三轴都严格贴合局部 AABB；避免最后一列体素超出形状包围盒。
        double cellX = 2.0 * hx / nx;
        double cellY = 2.0 * hy / ny;
        double cellZ = 2.0 * hz / nz;

        List<double[]> triangles = buildProjectedTriangles(vertices, faces);
        byte[] occupancy = new byte[nx * ny * nz]; // 0/1
        byte[] votes = new byte[ny];
        double[] hits = new double[triangles.size()];

        for (int iz = 0; iz < nz; iz++) {
            for (int ix = 0; ix < nx; ix++) {
                Arrays.fill(votes, (byte) 0);
                double baseX = -hx + (ix + 0.5) * cellX;
                double baseZ = -hz + (iz + 0.5) * cellZ;
                for (double[] jitter : COLUMN_JITTER) {
                    double rayX = baseX + jitter[0] * cellX;
                    double rayZ = baseZ + jitter[1] * cellZ;
                    int hitCount = 0;
                    for (double[] t : triangles) {
                        if (rayX < t[2] || rayX > t[3] || rayZ < t[4] || rayZ > t[5]) continue;
                        double px = rayX - t[0];
                        double pz = rayZ - t[1];
                        double b1 = (px * t[8] - t[9] * pz) * t[10];
                        double b2 = (t[7] * pz - t[6] * px) * t[10];
                        if (b1 < -1.0e-12 || b2 < -1.0e-12 || b1 + b2 > 1.0 + 1.0e-12) continue;
                        hits[hitCount++] = t[11] + b1 * t[12] + b2 * t[13];
                    }
                    if (hitCount == 0) continue;
                    Arrays.sort(hits, 0, hitCount);
                    for (int iy = 0; iy < ny; iy++) {
                        double y = -hy + (iy + 0.5) * cellY;
                        int below = 0;
                        while (below < hitCount && hits[below] < y) below++;
                        if ((below & 1) == 1) votes[iy]++;
                    }
                }
                for (int iy = 0; iy < ny; iy++) {
                    if (votes[iy] >= 2) {
                        occupancy[(iz * ny + iy) * nx + ix] = 1;
                    }
                }
            }
        }

        List<float[]> featureGuards = new ArrayList<>();
        markExtremeAndSharpVertices(vertices, faces, occupancy, featureGuards, nx, ny, nz,
            hx, hy, hz, cellX, cellY, cellZ);

        byte[] used = new byte[occupancy.length];
        List<float[]> boxes = new ArrayList<>();
        for (int z = 0; z < nz; z++) {
            for (int y = 0; y < ny; y++) {
                for (int x = 0; x < nx; x++) {
                    int start = (z * ny + y) * nx + x;
                    if (occupancy[start] == 0 || used[start] != 0) continue;
                    // 先沿 x 扩到当前行连续占用段，再沿 y、z 扩张整块矩形。
                    int x1 = x + 1;
                    while (x1 < nx && occupancy[(z * ny + y) * nx + x1] != 0
                        && used[(z * ny + y) * nx + x1] == 0) {
                        x1++;
                    }
                    int y1 = y + 1;
                    while (y1 < ny && rowAvailable(occupancy, used, nx, ny, x, x1, y1, z)) {
                        y1++;
                    }
                    int z1 = z + 1;
                    while (z1 < nz && rectAvailable(occupancy, used, nx, ny, x, x1, y, y1, z1)) {
                        z1++;
                    }
                    for (int zz = z; zz < z1; zz++) {
                        for (int yy = y; yy < y1; yy++) {
                            int row = (zz * ny + yy) * nx;
                            for (int xx = x; xx < x1; xx++) used[row + xx] = 1;
                        }
                    }
                    boxes.add(new float[]{
                        (float) (-hx + (x + x1) * 0.5 * cellX),
                        (float) (-hy + (y + y1) * 0.5 * cellY),
                        (float) (-hz + (z + z1) * 0.5 * cellZ),
                        (float) ((x1 - x) * 0.5 * cellX),
                        (float) ((y1 - y) * 0.5 * cellY),
                        (float) ((z1 - z) * 0.5 * cellZ),
                        PART_KIND_OBB
                    });
                }
            }
        }
        // 特征护块与体素盒一起作为复合碰撞部件返回。球护块体积极小（4 mm 半径），
        // 对质量分布/惯量的影响可忽略，但把尖端的整格平底接触换成单点球接触。
        boxes.addAll(featureGuards);
        float[] result = new float[boxes.size() * PART_STRIDE];
        for (int i = 0; i < boxes.size(); i++) {
            System.arraycopy(boxes.get(i), 0, result, i * PART_STRIDE, PART_STRIDE);
        }
        return result;
    }

    /**
     * 对顶点累计相邻三角面的夹角和：
     * <ul>
     *   <li>内在尖角（角亏损大）→ 添加极小特征护块，不再填满整格；</li>
     *   <li>非尖角的 AABB 极值顶点 → 标记所在封闭体素，保证包围盒极值；</li>
     * </ul>
     * 坐标落在体素边界上时标记两侧；越界顶点夹到最近的边界体素。
     * 之前“所有尖角/极值都填整格”会让倒立圆锥/棱锥的尖端变成 0.5 m 级平底，
     * 即使质心正确也会长时间保持直立。
     */
    private static void markExtremeAndSharpVertices(
        Point3d[] vertices,
        int[][] faces,
        byte[] occupancy,
        List<float[]> featureGuards,
        int nx,
        int ny,
        int nz,
        double hx,
        double hy,
        double hz,
        double cellX,
        double cellY,
        double cellZ
    ) {
        int vertexCount = vertices.length;
        if (vertexCount == 0) return;
        double minX = Double.POSITIVE_INFINITY, maxX = Double.NEGATIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (Point3d v : vertices) {
            if (v == null || !Double.isFinite(v.x) || !Double.isFinite(v.y) || !Double.isFinite(v.z)) {
                continue;
            }
            minX = Math.min(minX, v.x); maxX = Math.max(maxX, v.x);
            minY = Math.min(minY, v.y); maxY = Math.max(maxY, v.y);
            minZ = Math.min(minZ, v.z); maxZ = Math.max(maxZ, v.z);
        }
        if (!Double.isFinite(minX)) return;
        double boundaryTol = MESH_BOUNDARY_EPS * Math.max(1.0, Math.max(maxX - minX,
            Math.max(maxY - minY, maxZ - minZ)));
        // 球护块向刚体内部偏移的方向：优先用封闭网格的体积质心；网格不可靠时回退 AABB 中心。
        MassProperties mass = MassProperties.compute(vertices, faces);
        double targetX = mass.valid ? mass.centroidX : (minX + maxX) * 0.5;
        double targetY = mass.valid ? mass.centroidY : (minY + maxY) * 0.5;
        double targetZ = mass.valid ? mass.centroidZ : (minZ + maxZ) * 0.5;

        double[] angleSums = new double[vertexCount];
        for (int[] face : faces) {
            if (face == null || face.length < 3) continue;
            for (int i = 1; i < face.length - 1; i++) {
                int ia = face[0], ib = face[i], ic = face[i + 1];
                if (ia < 0 || ia >= vertexCount || ib < 0 || ib >= vertexCount
                    || ic < 0 || ic >= vertexCount) {
                    continue;
                }
                addCornerAngle(angleSums, ia, vertices[ia], vertices[ib], vertices[ic]);
                addCornerAngle(angleSums, ib, vertices[ib], vertices[ia], vertices[ic]);
                addCornerAngle(angleSums, ic, vertices[ic], vertices[ia], vertices[ib]);
            }
        }
        boolean[] sharp = new boolean[vertexCount];
        boolean[] onBoundary = new boolean[vertexCount];
        for (int i = 0; i < vertexCount; i++) {
            Point3d v = vertices[i];
            if (v == null || !Double.isFinite(v.x) || !Double.isFinite(v.y) || !Double.isFinite(v.z)) {
                continue;
            }
            double deficit = Math.PI * 2.0 - angleSums[i];
            sharp[i] = deficit > SHARP_VERTEX_ANGLE_DEFICIT;
            onBoundary[i] = v.x <= minX + boundaryTol || v.x >= maxX - boundaryTol
                || v.y <= minY + boundaryTol || v.y >= maxY - boundaryTol
                || v.z <= minZ + boundaryTol || v.z >= maxZ - boundaryTol;
        }

        // 第一遍：内在尖角不再保留任何“包含该顶点”的整块体素。仅替换标记点不够：
        // 当网格对齐到体素中心列时（例如 R=2.2、H=6 的圆锥，nx=9 使 x=z=0 恰为
        // 中心列的体素中心），中心采样本身就会产生一块顶到尖端的整格，形成 0.5 m
        // 宽的平面支撑。将它们清掉，只留下锚在顶点的极小护块。
        for (int i = 0; i < vertexCount; i++) {
            if (!sharp[i]) continue;
            Point3d v = vertices[i];
            int ixLow = clampCell((int) Math.floor((v.x + hx) / cellX - GRID_BOUNDARY_EPS), nx);
            int ixHigh = clampCell((int) Math.floor((v.x + hx) / cellX), nx);
            int iyLow = clampCell((int) Math.floor((v.y + hy) / cellY - GRID_BOUNDARY_EPS), ny);
            int iyHigh = clampCell((int) Math.floor((v.y + hy) / cellY), ny);
            int izLow = clampCell((int) Math.floor((v.z + hz) / cellZ - GRID_BOUNDARY_EPS), nz);
            int izHigh = clampCell((int) Math.floor((v.z + hz) / cellZ), nz);
            for (int iz = Math.min(izLow, izHigh); iz <= Math.max(izLow, izHigh); iz++) {
                for (int iy = Math.min(iyLow, iyHigh); iy <= Math.max(iyLow, iyHigh); iy++) {
                    for (int ix = Math.min(ixLow, ixHigh); ix <= Math.max(ixLow, ixHigh); ix++) {
                        occupancy[(iz * ny + iy) * nx + ix] = 0;
                    }
                }
            }
            addFeatureGuard(v, targetX, targetY, targetZ,
                minX, maxX, minY, maxY, minZ, maxZ, featureGuards);
        }

        // 第二遍：非特征的 AABB 极值顶点——若其所在体素已被采样覆盖，则该格已保证
        // 到达包围盒边界；只有当包含它的所有格都未被占用（或被第一遍清掉）时，
        // 才补一个小球护块。不再写整格：这正是之前截锥小顶面/圆柱端缘仍然出现
        // 1.3 m 级平面支撑的原因。
        for (int i = 0; i < vertexCount; i++) {
            if (sharp[i] || !onBoundary[i]) continue;
            Point3d v = vertices[i];
            int ixLow = clampCell((int) Math.floor((v.x + hx) / cellX - GRID_BOUNDARY_EPS), nx);
            int ixHigh = clampCell((int) Math.floor((v.x + hx) / cellX), nx);
            int iyLow = clampCell((int) Math.floor((v.y + hy) / cellY - GRID_BOUNDARY_EPS), ny);
            int iyHigh = clampCell((int) Math.floor((v.y + hy) / cellY), ny);
            int izLow = clampCell((int) Math.floor((v.z + hz) / cellZ - GRID_BOUNDARY_EPS), nz);
            int izHigh = clampCell((int) Math.floor((v.z + hz) / cellZ), nz);
            boolean covered = false;
            scan:
            for (int iz = Math.min(izLow, izHigh); iz <= Math.max(izLow, izHigh); iz++) {
                for (int iy = Math.min(iyLow, iyHigh); iy <= Math.max(iyLow, iyHigh); iy++) {
                    for (int ix = Math.min(ixLow, ixHigh); ix <= Math.max(ixLow, ixHigh); ix++) {
                        if (occupancy[(iz * ny + iy) * nx + ix] != 0) {
                            covered = true;
                            break scan;
                        }
                    }
                }
            }
            if (!covered) {
                addFeatureGuard(v, targetX, targetY, targetZ,
                    minX, maxX, minY, maxY, minZ, maxZ, featureGuards);
            }
        }
    }

    /**
     * 在尖角顶点处放一个毫米级解析球护块，球面包含该顶点。
     *
     * <p>球心沿“顶点→体积质心”方向内移约 0.8r，并沿切向错开约 0.6r：
     * 球半径 r 满足 (0.8r)² + (0.6r)² = r²，顶点在球面上；球在尖端外方向只多出
     * r − 0.8r = 0.2r（4 mm 护块约 0.8 mm）。球与平面接触只有一个点，且该接触点
     * 相对通过尖端的重力线水平错开约 0.6r，因此倒立尖物没有可包含质心投影的假支承面，
     * 会像现实中有微小瑕疵的尖端一样立即失去平衡；而靠宽底面/内部体素支撑的稳定
     * 姿态不受这点 2.4 mm 偏置影响。球可能略超出原 AABB（最多约 r），调用方需把它
     * 计入保守宽相半尺寸。
     */
    private static void addFeatureGuard(
        Point3d v,
        double targetX, double targetY, double targetZ,
        double minX, double maxX,
        double minY, double maxY,
        double minZ, double maxZ,
        List<float[]> featureGuards
    ) {
        double extent = Math.min(maxX - minX, Math.min(maxY - minY, maxZ - minZ));
        if (!(extent > 0.0) || !Double.isFinite(extent)) return;
        double r = Math.min(FEATURE_GUARD_RADIUS, extent * 0.25);
        if (!(r > 1.0e-5)) return;
        double inX = targetX - v.x, inY = targetY - v.y, inZ = targetZ - v.z;
        double inLen = Math.sqrt(inX * inX + inY * inY + inZ * inZ);
        if (inLen <= 1.0e-9) {
            inX = 0.0; inY = 1.0; inZ = 0.0;
        } else {
            inX /= inLen; inY /= inLen; inZ /= inLen;
        }
        // 选一个与内移方向不平行的参考轴，构造确定性切向；只要切向非零即可打破对称。
        double refX, refY, refZ;
        if (Math.abs(inY) < 0.9) {
            refX = 0.0; refY = 1.0; refZ = 0.0;
        } else {
            refX = 1.0; refY = 0.0; refZ = 0.0;
        }
        double tanX = inY * refZ - inZ * refY;
        double tanY = inZ * refX - inX * refZ;
        double tanZ = inX * refY - inY * refX;
        double tanLen = Math.sqrt(tanX * tanX + tanY * tanY + tanZ * tanZ);
        if (tanLen <= 1.0e-9) {
            refX = 0.0; refY = 0.0; refZ = 1.0;
            tanX = inY * refZ - inZ * refY;
            tanY = inZ * refX - inX * refZ;
            tanZ = inX * refY - inY * refX;
            tanLen = Math.sqrt(tanX * tanX + tanY * tanY + tanZ * tanZ);
            if (tanLen <= 1.0e-9) return;
        }
        tanX /= tanLen; tanY /= tanLen; tanZ /= tanLen;
        double tangential = r * FEATURE_GUARD_TANGENT;
        double axial = Math.sqrt(Math.max(0.0, r * r - tangential * tangential));
        double cx = v.x + inX * axial + tanX * tangential;
        double cy = v.y + inY * axial + tanY * tangential;
        double cz = v.z + inZ * axial + tanZ * tangential;
        featureGuards.add(new float[]{
            (float) cx, (float) cy, (float) cz,
            (float) r, (float) r, (float) r, PART_KIND_SPHERE
        });
    }

    private static void addCornerAngle(
        double[] angleSums,
        int vertexIndex,
        Point3d a,
        Point3d b,
        Point3d c
    ) {
        double ux = b.x - a.x, uy = b.y - a.y, uz = b.z - a.z;
        double vx = c.x - a.x, vy = c.y - a.y, vz = c.z - a.z;
        double crossX = uy * vz - uz * vy;
        double crossY = uz * vx - ux * vz;
        double crossZ = ux * vy - uy * vx;
        double sin = Math.sqrt(crossX * crossX + crossY * crossY + crossZ * crossZ);
        double cos = ux * vx + uy * vy + uz * vz;
        angleSums[vertexIndex] += Math.atan2(sin, cos);
    }

    private static int clampCell(int index, int size) {
        return Math.max(0, Math.min(size - 1, index));
    }

    private static boolean rowAvailable(byte[] occ, byte[] used, int nx, int ny,
                                        int x0, int x1, int y, int z) {
        int row = (z * ny + y) * nx;
        for (int x = x0; x < x1; x++) {
            if (occ[row + x] == 0 || used[row + x] != 0) return false;
        }
        return true;
    }

    private static boolean rectAvailable(byte[] occ, byte[] used, int nx, int ny,
                                         int x0, int x1, int y0, int y1, int z) {
        for (int y = y0; y < y1; y++) {
            int row = (z * ny + y) * nx;
            for (int x = x0; x < x1; x++) {
                if (occ[row + x] == 0 || used[row + x] != 0) return false;
            }
        }
        return true;
    }

    /**
     * 将三角/多边形面投影到 xz 平面，预先计算平面内重心坐标系数与高度插值系数。
     * 数组字段：
     * [0]=x0, [1]=z0, [2]=minX, [3]=maxX, [4]=minZ, [5]=maxZ,
     * [6]=e1z, [7]=e1x, [8]=e2z, [9]=e2x, [10]=1/det,
     * [11]=y0, [12]=y1-y0, [13]=y2-y0。
     */
    private static List<double[]> buildProjectedTriangles(Point3d[] vertices, int[][] faces) {
        List<double[]> tris = new ArrayList<>();
        for (int[] face : faces) {
            if (face == null || face.length < 3) continue;
            for (int i = 1; i < face.length - 1; i++) {
                Point3d a = vertices[face[0]];
                Point3d b = vertices[face[i]];
                Point3d c = vertices[face[i + 1]];
                double e1x = b.x - a.x, e1z = b.z - a.z;
                double e2x = c.x - a.x, e2z = c.z - a.z;
                double det = e1x * e2z - e2x * e1z;
                if (Math.abs(det) < 1.0e-12) continue; // 竖直三角形：竖直播射线不会穿过其内部
                tris.add(new double[]{
                    a.x, a.z,
                    Math.min(a.x, Math.min(b.x, c.x)) - 1.0e-9,
                    Math.max(a.x, Math.max(b.x, c.x)) + 1.0e-9,
                    Math.min(a.z, Math.min(b.z, c.z)) - 1.0e-9,
                    Math.max(a.z, Math.max(b.z, c.z)) + 1.0e-9,
                    e1z, e1x, e2z, e2x, 1.0 / det,
                    a.y, b.y - a.y, c.y - a.y
                });
            }
        }
        return tris;
    }
}
