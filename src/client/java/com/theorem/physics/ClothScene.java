package com.theorem.physics;

import com.github.quickhull3d.Point3d;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 建模工具曲面布料场景（MVP）：从曲面顶面三角网格构建粒子与距离约束，固定步长
 * 1/120 s（{@link PhysicsTime} 前瞻调度 + 位置插值），每个固定步前用合成包围体查询
 * 世界方块碰撞盒，再经 {@link PhysicsBinding#clothStep} 调用 Rust XPBD 布料求解器。
 *
 * <p>约束：每条唯一网格边（含三角剖分对角线）为结构约束；共享同一条边的两个三角形的
 * 对顶点连线为弯曲/剪切约束（初始长度取构建时距离）。固定模式：无、上边、四角、中心。
 * 无撕裂（MVP）。当原生库提供 {@code theorem_cloth_step_mesh} 时，求解器还会
 * 用三角面-AABB SAT 碰撞覆盖边/面内部穿模（旧 DLL 自动退回顶点碰撞）。原生库提供
 * {@code theorem_cloth_step_self} 时还支持布料自碰撞（顶点-三角形 / 边-边距离约束）；
 * 自碰撞是**实验性、默认关闭**的功能（{@link #configureSelf} 可实时开启），碰撞厚度复用
 * 布料厚度（{@link #configure} 的 thickness，内部再钳到 0.6×平均边长）。求解器是无状态的
 * 纯函数，同一输入产生逐位相同的输出。
 */
public final class ClothScene {

    public static final double FIXED_STEP_SECONDS = 1.0 / 120.0;
    public static final int MAX_STEPS_PER_FRAME = 8;
    public static final double MAX_FRAME_SECONDS = 0.1;

    public static final int PIN_NONE = 0;
    public static final int PIN_TOP_EDGE = 1;
    public static final int PIN_FOUR_CORNERS = 2;
    public static final int PIN_CENTER = 3;
    public static final int PIN_COUNT = 4;

    /**
     * 布料面密度（kg/m²）。每个粒子的质量 = 面密度 × 初始顶面总面积 / 粒子数，逆质量随之
     * 按 1/m 分配——总质量与拉伸行为不随细分分辨率暴涨（若所有粒子固定 invMass=1，33×33
     * 布料的质量会是 9×9 的 ~15 倍，默认柔度下被拉长 30%–100%+）。
     */
    private static final double CLOTH_DENSITY = 1.0;

    /** 固定方式（可读标签由调用方本地化）。 */
    public final int pinMode;

    private final int particleCount;
    /** 内部局部原点（世界系 double）：粒子位置以相对坐标存储，避免远坐标 f32 量化速度/抖动。 */
    private final double originX;
    private final double originY;
    private final double originZ;
    private final float[] positions;
    private final float[] previousPositions;
    private final float[] velocities;
    /** 会话自碰撞路径失败回退时恢复当前固定步开始速度（仅失败时使用）。 */
    private final float[] stepStartVelocities;
    private final float[] inverseMasses;
    private final boolean[] pinned;
    private final int pinnedCount;
    private final Set<Long> renderEdges;
    /** 渲染边数组（构造时从 renderEdges 固化；供高频线框渲染避免每帧装箱/哈希遍历）。 */
    private final long[] renderEdgeKeys;
    /** 焊接/压缩后的三角面下标，供布料烘焙与 Rust 三角面碰撞使用。 */
    private final int[][] faces;
    private final float[] triangleIndices;

    private final int[] structuralI;
    private final int[] structuralJ;
    private final float[] structuralRest;
    private final int[] bendI;
    private final int[] bendJ;
    private final float[] bendRest;
    private float[] constraints;

    // 可实时修改的材质/环境参数（由 ModellingTool 每帧 configure）。
    private float gravity = 9.81f;
    private float windX = 0f;
    private float windY = 0f;
    private float windZ = 0f;
    private float damping = 0.05f;
    private float friction = 0.5f;
    private float thickness = 0.02f;
    private float stretchStiffness = 0.9f;
    private float bendStiffness = 0.25f;
    private int substeps = 8;
    private int iterations = 1;
    /** 自碰撞开关（实验性、默认关闭；需要旧 DLL 无 self 入口时自动退回 mesh 入口）。 */
    private boolean selfCollision = false;
    /** 自碰撞库仑摩擦（0..1）。 */
    private float selfFriction = 0.35f;
    private boolean constraintsDirty = true;
    private final float[] params = new float[PhysicsBinding.CLOTH_PARAM_COUNT];
    private final float[] selfParams = new float[PhysicsBinding.CLOTH_SELF_PARAM_COUNT];

    private double simTime = 0.0;
    private double renderTarget = 0.0;
    private long lastNanos = -1L;
    private float interpolationAlpha = 1.0f;
    private boolean paused = false;
    private String lastError = null;
    private int lastWorldBoxCount = 0;
    /**
     * 是否请求 GPU 布料求解（仅对支持自碰撞入口的原生库有效；小规模/失败由原生层自动回退
     * CPU）。默认 CPU，避免探针与确定性回归在无提示下改变数值路径；游戏内由建模工具按
     * 设置调用 {@link #setGpuEnabled(boolean)}；探针可用 -Dtheorem.cloth.gpu=true 启用。
     */
    private static final boolean DEFAULT_GPU_ENABLED = Boolean.getBoolean("theorem.cloth.gpu");
    /** 可用 -Dtheorem.cloth.frameBatch=false 关闭帧级批处理（回退旧逐固定步 GPU 路径，便于 A/B）。 */
    private static final boolean FRAME_BATCH_ENABLED =
        !"false".equalsIgnoreCase(System.getProperty("theorem.cloth.frameBatch"));
    private boolean gpuEnabled = DEFAULT_GPU_ENABLED;
    /** 持久化 GPU 会话（帧级批处理用；0 = 未创建）。由 ModellingTool 在销毁场景时释放。 */
    private long gpuSessionHandle = 0L;
    private boolean gpuSessionDisabled = false;

    /**
     * @param vertices 曲面顶面顶点（未加厚；点序号即粒子下标）
     * @param faces    三角网格（顶点下标）；大于 3 边的面会扇形三角化
     * @param pinMode  {@link #PIN_NONE}/{@link #PIN_TOP_EDGE}/{@link #PIN_FOUR_CORNERS}/{@link #PIN_CENTER}
     * @throws IllegalArgumentException 网格为空或不足以构成约束
     */
    public ClothScene(Point3d[] vertices, int[][] faces, int pinMode) {
        if (vertices == null || vertices.length < 3 || faces == null || faces.length == 0) {
            throw new IllegalArgumentException("cloth surface mesh is empty");
        }
        // 焊接同一位置的重复顶点并丢弃未被面引用的顶点：自适应细分接缝、旋转轴退化
        // 圆环等会给出位置相同但下标不同的顶点；不焊接会让布料拓扑裂成互不相连的多块。
        WeldResult mesh = weldMesh(vertices, faces);
        vertices = mesh.vertices;
        faces = mesh.faces;
        if (vertices.length < 3 || faces.length == 0) {
            throw new IllegalArgumentException("cloth surface mesh is empty");
        }
        this.particleCount = vertices.length;
        this.faces = faces;
        this.triangleIndices = new float[faces.length * 3];
        for (int fi = 0; fi < faces.length; fi++) {
            triangleIndices[fi * 3] = faces[fi][0];
            triangleIndices[fi * 3 + 1] = faces[fi][1];
            triangleIndices[fi * 3 + 2] = faces[fi][2];
        }
        this.pinMode = Math.max(0, Math.min(PIN_COUNT - 1, pinMode));
        TreeMap<Long, EdgeInfo> edges = buildEdges(faces, particleCount);
        if (edges.isEmpty()) {
            throw new IllegalArgumentException("cloth surface mesh has no edges");
        }
        // 拓扑门禁：所有顶点必须通过边连成一张网。焊接/压缩后若仍有多个连通分量，
        // 明确报错而不是让各块独立模拟（否则视觉上就是“碎成片”）。
        int[] parent = new int[particleCount];
        for (int i = 0; i < particleCount; i++) parent[i] = i;
        for (EdgeInfo e : edges.values()) {
            int ra = findRoot(parent, e.i);
            int rb = findRoot(parent, e.j);
            if (ra != rb) parent[ra] = rb;
        }
        int pieces = 0;
        for (int i = 0; i < particleCount; i++) if (findRoot(parent, i) == i) pieces++;
        if (pieces > 1) {
            throw new IllegalArgumentException("cloth surface mesh is disconnected (" + pieces + " pieces)");
        }
        this.pinned = selectPins(vertices, edges, this.pinMode);
        int pins = 0;
        for (boolean p : pinned) if (p) pins++;
        this.pinnedCount = pins;

        this.positions = new float[particleCount * 3];
        this.previousPositions = new float[particleCount * 3];
        this.velocities = new float[particleCount * 3];
        this.stepStartVelocities = new float[particleCount * 3];
        this.inverseMasses = new float[particleCount];
        double sx = 0.0, sy = 0.0, sz = 0.0;
        for (Point3d p : vertices) {
            sx += p.x;
            sy += p.y;
            sz += p.z;
        }
        this.originX = sx / particleCount;
        this.originY = sy / particleCount;
        this.originZ = sz / particleCount;
        double totalArea = 0.0;
        for (int[] f : faces) {
            Point3d a = vertices[f[0]];
            Point3d b = vertices[f[1]];
            Point3d c = vertices[f[2]];
            double ux = b.x - a.x, uy = b.y - a.y, uz = b.z - a.z;
            double vx = c.x - a.x, vy = c.y - a.y, vz = c.z - a.z;
            double cx = uy * vz - uz * vy;
            double cy = uz * vx - ux * vz;
            double cz = ux * vy - uy * vx;
            totalArea += 0.5 * Math.sqrt(cx * cx + cy * cy + cz * cz);
        }
        if (!(totalArea > 1.0e-9)) {
            throw new IllegalArgumentException("cloth surface has zero area (degenerate mesh)");
        }
        double particleMass = totalArea * CLOTH_DENSITY / particleCount;
        float freeInverseMass = (float) (1.0 / Math.max(particleMass, 1.0e-9));
        for (int i = 0; i < particleCount; i++) {
            Point3d p = vertices[i];
            positions[i * 3] = (float) (p.x - originX);
            positions[i * 3 + 1] = (float) (p.y - originY);
            positions[i * 3 + 2] = (float) (p.z - originZ);
            previousPositions[i * 3] = positions[i * 3];
            previousPositions[i * 3 + 1] = positions[i * 3 + 1];
            previousPositions[i * 3 + 2] = positions[i * 3 + 2];
            inverseMasses[i] = pinned[i] ? 0.0f : freeInverseMass;
        }

        List<Integer> si = new ArrayList<>();
        List<Integer> sj = new ArrayList<>();
        List<Float> sr = new ArrayList<>();
        List<Integer> bi = new ArrayList<>();
        List<Integer> bj = new ArrayList<>();
        List<Float> br = new ArrayList<>();
        Set<Long> renderEdgeSet = new HashSet<>();
        for (var entry : edges.entrySet()) {
            EdgeInfo e = entry.getValue();
            renderEdgeSet.add(entry.getKey());
            double rest = distance(vertices[e.i], vertices[e.j]);
            if (rest > 1.0e-7) {
                si.add(e.i);
                sj.add(e.j);
                sr.add((float) rest);
            }
            if (e.faces == 2 && e.oppA >= 0 && e.oppB >= 0 && e.oppA != e.oppB) {
                double bend = distance(vertices[e.oppA], vertices[e.oppB]);
                if (bend > 1.0e-7) {
                    bi.add(e.oppA);
                    bj.add(e.oppB);
                    br.add((float) bend);
                }
            }
        }
        if (si.isEmpty()) {
            throw new IllegalArgumentException("cloth surface mesh has no valid constraints");
        }
        this.structuralI = si.stream().mapToInt(Integer::intValue).toArray();
        this.structuralJ = sj.stream().mapToInt(Integer::intValue).toArray();
        this.structuralRest = new float[sr.size()];
        for (int i = 0; i < sr.size(); i++) this.structuralRest[i] = sr.get(i);
        this.bendI = bi.stream().mapToInt(Integer::intValue).toArray();
        this.bendJ = bj.stream().mapToInt(Integer::intValue).toArray();
        this.bendRest = new float[br.size()];
        for (int i = 0; i < br.size(); i++) this.bendRest[i] = br.get(i);
        this.renderEdges = Collections.unmodifiableSet(renderEdgeSet);
        long[] edgeKeys = new long[renderEdgeSet.size()];
        int edgeKeyIndex = 0;
        for (long key : renderEdgeSet) edgeKeys[edgeKeyIndex++] = key;
        this.renderEdgeKeys = edgeKeys;
        rebuildConstraints();
    }

    private static double distance(Point3d a, Point3d b) {
        double dx = a.x - b.x;
        double dy = a.y - b.y;
        double dz = a.z - b.z;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    // ==================== 拓扑与固定方式 ====================

    private static final class EdgeInfo {
        final int i;
        final int j;
        int faces = 0;
        int oppA = -1;
        int oppB = -1;

        EdgeInfo(int i, int j) {
            this.i = i;
            this.j = j;
        }
    }

    private static long edgeKey(int i, int j) {
        int lo = Math.min(i, j);
        int hi = Math.max(i, j);
        return ((long) lo << 32) | (hi & 0xFFFFFFFFL);
    }

    private static TreeMap<Long, EdgeInfo> buildEdges(int[][] faces, int vertexCount) {
        TreeMap<Long, EdgeInfo> edges = new TreeMap<>();
        if (faces == null) return edges;
        for (int[] face : faces) {
            if (face == null || face.length < 3) continue;
            for (int k = 1; k + 1 < face.length; k++) {
                addTriangleEdge(edges, face[0], face[k], face[k + 1], vertexCount);
                addTriangleEdge(edges, face[k], face[k + 1], face[0], vertexCount);
                addTriangleEdge(edges, face[k + 1], face[0], face[k], vertexCount);
            }
        }
        return edges;
    }

    private static void addTriangleEdge(TreeMap<Long, EdgeInfo> edges, int a, int b, int opposite,
                                        int vertexCount) {
        if (a < 0 || b < 0 || opposite < 0 || a >= vertexCount || b >= vertexCount
            || opposite >= vertexCount || a == b) {
            return;
        }
        long key = edgeKey(a, b);
        EdgeInfo e = edges.get(key);
        if (e == null) {
            e = new EdgeInfo(Math.min(a, b), Math.max(a, b));
            edges.put(key, e);
        }
        e.faces++;
        if (e.faces == 1) {
            e.oppA = opposite;
        } else if (e.faces == 2) {
            e.oppB = opposite;
        } else {
            e.oppB = -2; // 非流形：不生成弯曲约束
        }
    }

    /**
     * 计算固定顶点集合。基于曲面初始位置的轴向包围范围：
     * 若 Y 范围 ≥ 最大范围的 20%（垂直/倾斜/旋转曲面等）则 v 取世界 Y（“上边”朝上），
     * 否则取两个最大的水平轴作为 u/v；四角 = 最接近 (u,v) 包围盒四角的边界顶点；
     * 上边 = 两个上角之间沿边界两条路径中平均 v 更高的一条（网格类曲面即整条上边缘）；
     * 两条路径平均 v 相同（如完整旋转曲面的闭合顶环）时固定整条边界环；
     * 中心 = 离质心最近的顶点。非流形/边界异常时回退为“v 在顶部 2% 范围内的边界顶点”；
     * 无边界顶点（封闭网格）时回退到全部顶点。返回值按焊接/压缩后的顶点顺序索引，
     * 长度可能小于输入顶点数（重复顶点被合并、未引用顶点被丢弃）。
     */
    public static boolean[] selectPinnedVertices(Point3d[] vertices, int[][] faces, int pinMode) {
        WeldResult mesh = weldMesh(vertices, faces);
        TreeMap<Long, EdgeInfo> edges = buildEdges(mesh.faces, mesh.vertices.length);
        return selectPins(mesh.vertices, edges, pinMode);
    }

    // ==================== 顶点焊接/压缩（连通性防护） ====================

    /** 布料网格顶点焊接容差（米）：合并同一位置的重复顶点（模型最小特征尺寸应远大于 0.01 mm）。 */
    private static final double WELD_EPS = 1.0e-5;

    private static final class WeldResult {
        final Point3d[] vertices;
        final int[][] faces;

        WeldResult(Point3d[] vertices, int[][] faces) {
            this.vertices = vertices;
            this.faces = faces;
        }
    }

    private static long weldCellKey(long cx, long cy, long cz) {
        long h = cx * 73856093L;
        h ^= cy * 19349663L;
        h ^= cz * 83492791L;
        return h;
    }

    private static int remapIndex(int[] remap, int old) {
        return old >= 0 && old < remap.length ? remap[old] : -1;
    }

    /**
     * 焊接同一位置（容差 1e-4 m）的顶点、三角化/去除退化面、压缩未引用顶点。
     * 这是通用防护：即使某个曲面生成器给出重复顶点或退化三角形，布料仍是一张连通网格。
     */
    private static WeldResult weldMesh(Point3d[] input, int[][] faces) {
        int n = input.length;
        double inv = 1.0 / WELD_EPS;
        int[] remap = new int[n];
        java.util.Arrays.fill(remap, -1);
        List<Point3d> unique = new ArrayList<>();
        Map<Long, List<Integer>> cells = new HashMap<>();
        for (int i = 0; i < n; i++) {
            Point3d p = input[i];
            if (p == null || !Double.isFinite(p.x) || !Double.isFinite(p.y) || !Double.isFinite(p.z)) {
                throw new IllegalArgumentException("cloth surface has a non-finite vertex");
            }
            long cx = (long) Math.floor(p.x * inv);
            long cy = (long) Math.floor(p.y * inv);
            long cz = (long) Math.floor(p.z * inv);
            int found = -1;
            outer:
            for (long dx = -1; dx <= 1; dx++) {
                for (long dy = -1; dy <= 1; dy++) {
                    for (long dz = -1; dz <= 1; dz++) {
                        List<Integer> bucket = cells.get(weldCellKey(cx + dx, cy + dy, cz + dz));
                        if (bucket == null) continue;
                        for (int idx : bucket) {
                            Point3d q = unique.get(idx);
                            double ddx = q.x - p.x;
                            double ddy = q.y - p.y;
                            double ddz = q.z - p.z;
                            if (ddx * ddx + ddy * ddy + ddz * ddz <= WELD_EPS * WELD_EPS) {
                                found = idx;
                                break outer;
                            }
                        }
                    }
                }
            }
            if (found < 0) {
                found = unique.size();
                unique.add(new Point3d(p.x, p.y, p.z));
                cells.computeIfAbsent(weldCellKey(cx, cy, cz), k -> new ArrayList<>()).add(found);
            }
            remap[i] = found;
        }
        List<int[]> tris = new ArrayList<>();
        for (int[] face : faces) {
            if (face == null || face.length < 3) continue;
            for (int k = 1; k + 1 < face.length; k++) {
                int a = remapIndex(remap, face[0]);
                int b = remapIndex(remap, face[k]);
                int c = remapIndex(remap, face[k + 1]);
                if (a < 0 || b < 0 || c < 0 || a == b || b == c || a == c) continue;
                tris.add(new int[]{a, b, c});
            }
        }
        boolean[] used = new boolean[unique.size()];
        for (int[] t : tris) {
            used[t[0]] = true;
            used[t[1]] = true;
            used[t[2]] = true;
        }
        int[] compact = new int[unique.size()];
        java.util.Arrays.fill(compact, -1);
        List<Point3d> outVerts = new ArrayList<>();
        for (int i = 0; i < unique.size(); i++) {
            if (used[i]) {
                compact[i] = outVerts.size();
                outVerts.add(unique.get(i));
            }
        }
        int[][] outFaces = new int[tris.size()][];
        for (int i = 0; i < tris.size(); i++) {
            int[] t = tris.get(i);
            outFaces[i] = new int[]{compact[t[0]], compact[t[1]], compact[t[2]]};
        }
        return new WeldResult(outVerts.toArray(new Point3d[0]), outFaces);
    }

    private static boolean[] selectPins(Point3d[] v, TreeMap<Long, EdgeInfo> edges, int mode) {
        int n = v.length;
        boolean[] pinned = new boolean[n];
        if (mode == PIN_NONE || n == 0) return pinned;
        if (mode == PIN_CENTER) {
            double cx = 0, cy = 0, cz = 0;
            for (Point3d p : v) {
                cx += p.x;
                cy += p.y;
                cz += p.z;
            }
            cx /= n;
            cy /= n;
            cz /= n;
            int best = 0;
            double bestD = Double.POSITIVE_INFINITY;
            for (int i = 0; i < n; i++) {
                double d = sq(v[i].x - cx) + sq(v[i].y - cy) + sq(v[i].z - cz);
                if (d < bestD) {
                    bestD = d;
                    best = i;
                }
            }
            pinned[best] = true;
            return pinned;
        }

        // 两个范围最大的世界轴为 u/v；v 优先取 Y（垂直方向的“上边”）。
        double[] min = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};
        double[] max = {Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
        for (Point3d p : v) {
            double[] c = {p.x, p.y, p.z};
            for (int k = 0; k < 3; k++) {
                min[k] = Math.min(min[k], c[k]);
                max[k] = Math.max(max[k], c[k]);
            }
        }
        double[] range = {max[0] - min[0], max[1] - min[1], max[2] - min[2]};
        double maxRange = Math.max(range[0], Math.max(range[1], range[2]));
        int uAxis, vAxis;
        if (range[1] > 1.0e-9 && range[1] >= 0.2 * maxRange) {
            // 有显著高度范围的曲面（垂直/倾斜/旋转曲面等）：“上边”取世界 Y 的高侧。
            vAxis = 1;
            uAxis = range[0] >= range[2] ? 0 : 2;
        } else {
            // 近水平曲面：取两个最大的水平轴作为 u/v。
            int[] axes = {0, 1, 2};
            for (int i = 0; i < 3; i++) {
                for (int j = i + 1; j < 3; j++) {
                    if (range[axes[j]] > range[axes[i]]) {
                        int t = axes[i];
                        axes[i] = axes[j];
                        axes[j] = t;
                    }
                }
            }
            int a = axes[0], b = axes[1];
            uAxis = a;
            vAxis = b;
        }
        double[] u = new double[n];
        double[] vv = new double[n];
        double uMin = Double.POSITIVE_INFINITY, uMax = Double.NEGATIVE_INFINITY;
        double vMin = Double.POSITIVE_INFINITY, vMax = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < n; i++) {
            Point3d p = v[i];
            u[i] = uAxis == 0 ? p.x : (uAxis == 1 ? p.y : p.z);
            vv[i] = vAxis == 0 ? p.x : (vAxis == 1 ? p.y : p.z);
            uMin = Math.min(uMin, u[i]);
            uMax = Math.max(uMax, u[i]);
            vMin = Math.min(vMin, vv[i]);
            vMax = Math.max(vMax, vv[i]);
        }

        boolean[] boundary = new boolean[n];
        List<Integer>[] boundaryAdj = new List[n];
        for (EdgeInfo e : edges.values()) {
            if (e.faces == 1) {
                boundary[e.i] = true;
                boundary[e.j] = true;
                if (boundaryAdj[e.i] == null) boundaryAdj[e.i] = new ArrayList<>(2);
                if (boundaryAdj[e.j] == null) boundaryAdj[e.j] = new ArrayList<>(2);
                boundaryAdj[e.i].add(e.j);
                boundaryAdj[e.j].add(e.i);
            }
        }
        boolean anyBoundary = false;
        for (boolean b : boundary) {
            if (b) {
                anyBoundary = true;
                break;
            }
        }

        if (mode == PIN_FOUR_CORNERS) {
            double[][] corners = {{uMin, vMin}, {uMin, vMax}, {uMax, vMin}, {uMax, vMax}};
            for (double[] corner : corners) {
                int best = -1;
                double bestD = Double.POSITIVE_INFINITY;
                for (int i = 0; i < n; i++) {
                    if (anyBoundary && !boundary[i]) continue;
                    double d = sq(u[i] - corner[0]) + sq(vv[i] - corner[1]);
                    if (d < bestD) {
                        bestD = d;
                        best = i;
                    }
                }
                if (best >= 0) pinned[best] = true;
            }
            return pinned;
        }

        // PIN_TOP_EDGE：两个上角（离 (uMin,vMax)/(uMax,vMax) 最近的边界顶点）之间
        // 沿边界两条路径中平均 v 更高者。
        int c1 = nearestBoundary(v, boundary, u, vv, uMin, vMax);
        int c2 = nearestBoundary(v, boundary, u, vv, uMax, vMax);
        boolean done = false;
        if (c1 >= 0 && c2 >= 0 && c1 != c2
            && boundaryAdj[c1] != null && boundaryAdj[c1].size() == 2
            && boundaryAdj[c2] != null) {
            List<Integer> p1 = walkBoundary(c1, boundaryAdj[c1].get(0), c2, boundaryAdj);
            List<Integer> p2 = walkBoundary(c1, boundaryAdj[c1].get(1), c2, boundaryAdj);
            if (p1 != null && p2 != null) {
                double mean1 = meanV(vv, p1);
                double mean2 = meanV(vv, p2);
                double tol = 1.0e-4 * Math.max(1.0, vMax - vMin);
                if (Math.abs(mean1 - mean2) <= tol) {
                    // 两条路径平均高度相同（如完整旋转曲面的顶部闭合环）：固定整条边界环。
                    List<Integer> union = new ArrayList<>(p1);
                    for (int idx : p2) {
                        if (!union.contains(idx)) union.add(idx);
                    }
                    for (int idx : union) pinned[idx] = true;
                    done = true;
                } else {
                    List<Integer> chosen = mean1 >= mean2 ? p1 : p2;
                    for (int idx : chosen) pinned[idx] = true;
                    done = true;
                }
            } else {
                List<Integer> chosen = p1 != null ? p1 : p2;
                if (chosen != null) {
                    for (int idx : chosen) pinned[idx] = true;
                    done = true;
                }
            }
        }
        if (!done) {
            // 回退：边界上（无边界时取全部顶点）v 位于顶部 2% 范围内的顶点（至少最高点）。
            double tol = 0.02 * (vMax - vMin);
            int top = -1;
            for (int i = 0; i < n; i++) {
                boolean eligible = !anyBoundary || boundary[i];
                if (eligible && vv[i] >= vMax - tol) pinned[i] = true;
                if (eligible && (top < 0 || vv[i] > vv[top])) top = i;
            }
            if (top >= 0) pinned[top] = true;
        }
        return pinned;
    }

    private static int nearestBoundary(Point3d[] v, boolean[] boundary, double[] u, double[] vv,
                                       double targetU, double targetV) {
        // 用 Axis 选择结果直接比较 u/v 坐标；target 是边界 bbox 的角，指向量距离即可。
        int best = -1;
        double bestD = Double.POSITIVE_INFINITY;
        for (int i = 0; i < v.length; i++) {
            if (!boundary[i]) continue;
            double d = sq(u[i] - targetU) + sq(vv[i] - targetV);
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    private static List<Integer> walkBoundary(int start, int firstNext, int target,
                                              List<Integer>[] adj) {
        List<Integer> path = new ArrayList<>();
        path.add(start);
        int prev = start;
        int cur = firstNext;
        int limit = adj.length + 2;
        for (int guard = 0; guard < limit; guard++) {
            if (cur < 0) return null;
            path.add(cur);
            if (cur == target) return path;
            List<Integer> nb = adj[cur];
            if (nb == null || nb.size() != 2) return null;
            int next;
            if (nb.get(0) == prev) {
                next = nb.get(1);
            } else if (nb.get(1) == prev) {
                next = nb.get(0);
            } else {
                return null; // 非连续边界（多连通/分叉）
            }
            prev = cur;
            cur = next;
        }
        return null;
    }

    private static double meanV(double[] vv, List<Integer> path) {
        double sum = 0;
        for (int i : path) sum += vv[i];
        return path.isEmpty() ? 0 : sum / path.size();
    }

    private static double sq(double x) {
        return x * x;
    }

    private static int findRoot(int[] parent, int x) {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    }

    // ==================== 约束/参数 ====================

    private void rebuildConstraints() {
        // 约束拓扑改变：旧持久化会话失效（下一次可批处理帧重新创建）。
        disposeGpuSession();
        int structural = structuralI.length;
        int bending = bendI.length;
        float stretchCompliance = stretchCompliance(stretchStiffness);
        float bendCompliance = bendCompliance(bendStiffness);
        constraints = new float[(structural + bending) * PhysicsBinding.CLOTH_CONSTRAINT_STRIDE];
        int o = 0;
        for (int k = 0; k < structural; k++) {
            constraints[o++] = structuralI[k];
            constraints[o++] = structuralJ[k];
            constraints[o++] = structuralRest[k];
            constraints[o++] = stretchCompliance;
        }
        for (int k = 0; k < bending; k++) {
            constraints[o++] = bendI[k];
            constraints[o++] = bendJ[k];
            constraints[o++] = bendRest[k];
            constraints[o++] = bendCompliance;
        }
        constraintsDirty = false;
    }

    /**
     * UI 刚度 0..1 → XPBD 拉伸柔度。默认 0.9 时约 2e-6（几乎不可伸长）；低刚度区间用四次方
     * 展开（0.5→1.3e-3、0.2→8e-3、0→2e-2），否则“拉伸刚度”滑块在低值区几乎看不出效果。
     */
    public static float stretchCompliance(float stiffness) {
        float s = Math.max(0f, Math.min(1f, stiffness));
        float t = 1f - s;
        float t2 = t * t;
        return 1.0e-8f + t2 * t2 * 2.0e-2f;
    }

    /** UI 刚度 0..1 → XPBD 弯曲柔度：默认 0.25 时约 5.6e-4（柔软），1 时 1e-8（很硬）。 */
    public static float bendCompliance(float stiffness) {
        float s = Math.max(0f, Math.min(1f, stiffness));
        return 1.0e-8f + (1f - s) * (1f - s) * 1.0e-3f;
    }

    /**
     * 同步可实时修改的环境/材质/精度参数（每帧从界面调用即可）。刚度变化时重建约束数组；
     * 固定方式不在此处修改（更改固定方式请重建 ClothScene）。
     */
    public void configure(float gravity, float windX, float windY, float windZ, float damping,
                          float friction, float thickness, float stretchStiffness,
                          float bendStiffness, int substeps, int iterations) {
        this.gravity = Math.max(0f, gravity);
        this.windX = windX;
        this.windY = windY;
        this.windZ = windZ;
        this.damping = Math.max(0f, damping);
        this.friction = Math.max(0f, Math.min(1f, friction));
        this.thickness = Math.max(0f, thickness);
        float ns = Math.max(0f, Math.min(1f, stretchStiffness));
        float nb = Math.max(0f, Math.min(1f, bendStiffness));
        if (ns != this.stretchStiffness || nb != this.bendStiffness) {
            this.stretchStiffness = ns;
            this.bendStiffness = nb;
            constraintsDirty = true;
        }
        this.substeps = Math.max(1, Math.min(16, substeps));
        this.iterations = Math.max(1, Math.min(8, iterations));
        if (constraintsDirty) rebuildConstraints();
    }

    /**
     * 实时配置布料自碰撞（不重建场景）。
     *
     * @param enabled 是否启用顶点-三角形/边-边自碰撞
     * @param friction 自接触库仑摩擦（0..1）
     */
    public void configureSelf(boolean enabled, float friction) {
        this.selfCollision = enabled;
        this.selfFriction = Math.max(0f, Math.min(1f, friction));
    }

    /** 自碰撞是否开启（原生库无 self 入口时实际不生效，可用 {@link #isSelfCollisionActive()} 判断）。 */
    public boolean isSelfCollisionEnabled() {
        return selfCollision;
    }

    /** 当前是否会真实执行自碰撞（开启且原生库含 self 入口且有三角面）。 */
    public boolean isSelfCollisionActive() {
        return selfCollision && PhysicsBinding.isClothSelfAvailable() && triangleIndices.length > 0;
    }

    public float getSelfFriction() {
        return selfFriction;
    }

    private void writeParams() {
        params[0] = (float) FIXED_STEP_SECONDS;
        params[1] = 0f;
        params[2] = -gravity;
        params[3] = 0f;
        params[4] = windX;
        params[5] = windY;
        params[6] = windZ;
        params[7] = damping;
        params[8] = friction;
        params[9] = thickness;
        params[10] = substeps;
        params[11] = iterations;
    }

    // ==================== 模拟推进 ====================

    private double accelerationMagnitude() {
        double ax = windX;
        double ay = windY - gravity;
        double az = windZ;
        return Math.sqrt(ax * ax + ay * ay + az * az);
    }

    private double maxParticleSpeed() {
        double worst = 0.0;
        for (int i = 0; i < particleCount; i++) {
            double vx = velocities[i * 3];
            double vy = velocities[i * 3 + 1];
            double vz = velocities[i * 3 + 2];
            worst = Math.max(worst, Math.sqrt(vx * vx + vy * vy + vz * vz));
        }
        return worst;
    }

    /** 用当前粒子包围盒与速度合成一个刚体状态（供 PhysicsWorld.collectBoxes 查询世界盒）。 */
    private float[] buildQueryState() {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < particleCount; i++) {
            double x = positions[i * 3] + originX;
            double y = positions[i * 3 + 1] + originY;
            double z = positions[i * 3 + 2] + originZ;
            minX = Math.min(minX, x);
            maxX = Math.max(maxX, x);
            minY = Math.min(minY, y);
            maxY = Math.max(maxY, y);
            minZ = Math.min(minZ, z);
            maxZ = Math.max(maxZ, z);
        }
        float[] s = new float[PhysicsBinding.BODY_STRIDE];
        s[0] = (float) ((minX + maxX) * 0.5);
        s[1] = (float) ((minY + maxY) * 0.5);
        s[2] = (float) ((minZ + maxZ) * 0.5);
        s[6] = 1.0f; // 单位四元数
        s[7] = (float) Math.max(0.0, (maxX - minX) * 0.5);
        s[8] = (float) Math.max(0.0, (maxY - minY) * 0.5);
        s[9] = (float) Math.max(0.0, (maxZ - minZ) * 0.5);
        s[16] = 1.0f;
        s[24] = 0.0f; // 动态（不被 PhysicsWorld 跳过）
        return s;
    }

    private void fail(RuntimeException e) {
        lastError = e.getMessage() != null ? e.getMessage() : e.toString();
    }

    /**
     * 用真实 {@link Level} 推进一帧：按墙钟计时（单帧最多 0.1 s），以布料当前位置 AABB
     * 合成查询体调用 {@link PhysicsWorld#collectBoxes} 获取世界方块碰撞盒。
     */
    public void advance(Level level) {
        if (level == null || lastError != null) return;
        if (paused) {
            lastNanos = -1L;
            return;
        }
        long now = System.nanoTime();
        if (lastNanos < 0L) {
            lastNanos = now;
            return;
        }
        double frameSeconds = (now - lastNanos) * 1.0e-9;
        lastNanos = now;
        if (!(frameSeconds > 0.0)) return;
        final float[] accel = {windX, windY - gravity, windZ};
        advance(frameSeconds, (state, horizon, minRate) ->
            PhysicsWorld.collectBoxes(level, state, horizon, accel, minRate));
    }

    /** 启用/关闭 GPU 布料求解请求（原生层仍会按规模/可用性自动回退 CPU）。 */
    public void setGpuEnabled(boolean enabled) {
        this.gpuEnabled = enabled;
    }

    /** 当前是否请求 GPU 布料求解。 */
    public boolean isGpuEnabled() {
        return gpuEnabled;
    }

    /** 最近一次固定步进是否实际使用 GPU（需在 advance 后立即读取）。 */
    public static boolean lastStepUsedGpu() {
        return PhysicsBinding.clothGpuLastUsed();
    }

    /** 释放持久化 GPU 会话（场景丢弃时调用；重复调用安全）。 */
    public void dispose() {
        disposeGpuSession();
    }

    private void disposeGpuSession() {
        if (gpuSessionHandle != 0L) {
            PhysicsBinding.clothSessionDestroy(gpuSessionHandle);
            gpuSessionHandle = 0L;
        }
    }

    /**
     * 推进一帧（可由探针直接驱动）：查询回调返回本帧使用的世界 AABB 紧凑数组。
     * 查询只在本帧确有固定步要跑时调用一次；horizon 覆盖本帧所有固定步。
     */
    public void advance(double frameSeconds, PhysicsScene.WorldBoxQuery query) {
        if (paused || lastError != null || query == null || !(frameSeconds > 0.0)) return;
        renderTarget += Math.min(frameSeconds, MAX_FRAME_SECONDS);
        int steps = PhysicsTime.stepsToCatchUp(renderTarget, simTime, FIXED_STEP_SECONDS, MAX_STEPS_PER_FRAME);
        if (steps <= 0) {
            interpolationAlpha = PhysicsTime.interpolationAlpha(renderTarget, simTime, FIXED_STEP_SECONDS);
            return;
        }
        writeParams();
        double horizon = Math.min(0.1, steps * FIXED_STEP_SECONDS);
        float[] boxes;
        try {
            float[] queryState = buildQueryState();
            double minRate = maxParticleSpeed() + accelerationMagnitude() * horizon;
            boxes = query.collect(queryState, horizon, minRate);
            if (boxes == null) boxes = new float[0];
        } catch (RuntimeException e) {
            fail(e);
            return;
        }
        if (boxes.length > 0) {
            // 查询返回世界系 AABB；Rust 求解器内部使用与粒子相同的局部原点坐标。
            float[] local = new float[boxes.length];
            for (int b = 0; b < boxes.length; b += PhysicsBinding.WORLD_BOX_STRIDE) {
                local[b] = (float) (boxes[b] - originX);
                local[b + 1] = (float) (boxes[b + 1] - originY);
                local[b + 2] = (float) (boxes[b + 2] - originZ);
                local[b + 3] = (float) (boxes[b + 3] - originX);
                local[b + 4] = (float) (boxes[b + 4] - originY);
                local[b + 5] = (float) (boxes[b + 5] - originZ);
            }
            boxes = local;
        }
        lastWorldBoxCount = boxes.length / PhysicsBinding.WORLD_BOX_STRIDE;
        boolean selfAvailable = PhysicsBinding.isClothSelfAvailable();
        if (selfAvailable) {
            selfParams[0] = thickness;
            selfParams[1] = selfFriction;
            selfParams[2] = selfCollision ? 1f : 0f;
            selfParams[3] = 0f;
        }
        // 持久化 GPU 会话 + 帧级批处理（仅自碰撞关闭、世界盒 ≤4 个、达到规模/厚度门槛时）。
        // 一个帧内的 steps 个固定步在 GPU 上一次提交、一次读回；拓扑只在创建会话时上传一次。
        if (FRAME_BATCH_ENABLED && gpuEnabled && !selfCollision && !gpuSessionDisabled
            && PhysicsBinding.isClothSessionAvailable()
            && particleCount >= PhysicsBinding.CLOTH_GPU_MIN_PARTICLES
            && thickness <= PhysicsBinding.CLOTH_GPU_MAX_THICKNESS
            && lastWorldBoxCount <= PhysicsBinding.CLOTH_SESSION_MAX_RAW_BOXES) {
            if (gpuSessionHandle == 0L) {
                long h = PhysicsBinding.clothSessionCreate(inverseMasses, constraints, triangleIndices, 1);
                if (h != 0L) {
                    gpuSessionHandle = h;
                } else {
                    gpuSessionDisabled = true;
                }
            }
            if (gpuSessionHandle != 0L) {
                float[] frameOut;
                try {
                    frameOut = PhysicsBinding.clothSessionFrame(
                        gpuSessionHandle, positions, velocities, params, boxes, steps);
                } catch (RuntimeException e) {
                    frameOut = null;
                }
                if (frameOut != null && frameOut.length == positions.length * 3) {
                    System.arraycopy(frameOut, 0, positions, 0, positions.length);
                    System.arraycopy(frameOut, positions.length, velocities, 0, positions.length);
                    System.arraycopy(frameOut, positions.length * 2, previousPositions, 0, positions.length);
                    simTime += steps * FIXED_STEP_SECONDS;
                    if (simTime < renderTarget) {
                        renderTarget = simTime; // 卡顿时丢弃补不回来的积压
                    }
                    interpolationAlpha = PhysicsTime.interpolationAlpha(renderTarget, simTime, FIXED_STEP_SECONDS);
                    return;
                }
                // GPU 帧批处理失败：销毁会话并无条件回退旧逐固定步路径（不保留部分状态）。
                disposeGpuSession();
                gpuSessionDisabled = true;
            }
        }
        // 持久化 GPU 会话（自碰撞开）：每固定步仍由 GPU 推进约束/世界接触、CPU 求解自碰撞，
        // 但拓扑只上传一次，跳过旧逐固定步入口每步的拓扑校验/哈希（剖析约 0.4–0.5 ms/步）。
        boolean selfSession = FRAME_BATCH_ENABLED && gpuEnabled && selfCollision && selfAvailable
            && selfParams[2] == 1f && !gpuSessionDisabled
            && PhysicsBinding.isClothSessionAvailable()
            && PhysicsBinding.isClothSelfContactsAvailable()
            && particleCount >= PhysicsBinding.CLOTH_GPU_MIN_PARTICLES
            && thickness <= PhysicsBinding.CLOTH_GPU_MAX_THICKNESS
            && lastWorldBoxCount <= PhysicsBinding.CLOTH_SESSION_MAX_RAW_BOXES;
        if (selfSession && gpuSessionHandle == 0L) {
            long h = PhysicsBinding.clothSessionCreate(inverseMasses, constraints, triangleIndices, 1);
            if (h != 0L) {
                gpuSessionHandle = h;
            } else {
                gpuSessionDisabled = true;
                selfSession = false;
            }
        }
        for (int s = 0; s < steps; s++) {
            System.arraycopy(positions, 0, previousPositions, 0, positions.length);
            boolean stepDone = false;
            if (selfSession) {
                System.arraycopy(velocities, 0, stepStartVelocities, 0, velocities.length);
                float[] frameOut = null;
                try {
                    frameOut = PhysicsBinding.clothSessionFrame(
                        gpuSessionHandle, positions, velocities, params, boxes, 1);
                } catch (RuntimeException e) {
                    frameOut = null;
                }
                float[] selfOut = null;
                if (frameOut != null && frameOut.length == positions.length * 3) {
                    System.arraycopy(frameOut, 0, positions, 0, positions.length);
                    System.arraycopy(frameOut, positions.length, velocities, 0, positions.length);
                    try {
                        selfOut = PhysicsBinding.clothSelfContacts(
                            positions, velocities, inverseMasses, triangleIndices, selfParams);
                    } catch (RuntimeException e) {
                        selfOut = null;
                    }
                }
                if (selfOut != null && selfOut.length == positions.length * 2) {
                    System.arraycopy(selfOut, 0, positions, 0, positions.length);
                    System.arraycopy(selfOut, positions.length, velocities, 0, positions.length);
                    stepDone = true;
                } else {
                    // 会话自碰撞路径失败：销毁会话并退回旧逐固定步入口重做当前步。
                    disposeGpuSession();
                    gpuSessionDisabled = true;
                    selfSession = false;
                    System.arraycopy(previousPositions, 0, positions, 0, positions.length);
                    System.arraycopy(stepStartVelocities, 0, velocities, 0, velocities.length);
                }
            }
            if (!stepDone) {
                try {
                    float[] out;
                    if (selfAvailable) {
                        out = PhysicsBinding.clothStep(
                            positions, velocities, inverseMasses, constraints, params, boxes,
                            triangleIndices, selfParams, gpuEnabled ? 1 : 0);
                    } else if (PhysicsBinding.isClothMeshAvailable()) {
                        out = PhysicsBinding.clothStep(
                            positions, velocities, inverseMasses, constraints, params, boxes, triangleIndices);
                    } else {
                        out = PhysicsBinding.clothStep(
                            positions, velocities, inverseMasses, constraints, params, boxes);
                    }
                    if (out.length != positions.length * 2) {
                        lastError = "cloth step returned unexpected output length " + out.length;
                        return;
                    }
                    System.arraycopy(out, 0, positions, 0, positions.length);
                    System.arraycopy(out, positions.length, velocities, 0, positions.length);
                } catch (RuntimeException e) {
                    fail(e);
                    return;
                }
            }
            simTime += FIXED_STEP_SECONDS;
        }
        if (simTime < renderTarget) {
            renderTarget = simTime; // 卡顿时丢弃补不回来的积压
        }
        interpolationAlpha = PhysicsTime.interpolationAlpha(renderTarget, simTime, FIXED_STEP_SECONDS);
    }

    // ==================== 渲染/调试访问 ====================

    /** 在当前步与上一固定步之间按 alpha 插值的位置（所有粒子）。 */
    public Point3d[] transformedVertices(float alpha) {
        float a = Math.max(0f, Math.min(1f, Float.isFinite(alpha) ? alpha : 1f));
        Point3d[] out = new Point3d[particleCount];
        for (int i = 0; i < particleCount; i++) {
            int o = i * 3;
            out[i] = new Point3d(
                originX + previousPositions[o] + (positions[o] - previousPositions[o]) * a,
                originY + previousPositions[o + 1] + (positions[o + 1] - previousPositions[o + 1]) * a,
                originZ + previousPositions[o + 2] + (positions[o + 2] - previousPositions[o + 2]) * a);
        }
        return out;
    }

    /** 网格边集合（键格式与 {@code WireframeUtils} 一致：(min<<32)|max）。 */
    public Set<Long> getRenderEdges() {
        return renderEdges;
    }

    /** 渲染边键的只读数组（元素格式同 {@link #getRenderEdges()}：高 32 位/低 32 位为端点下标）。 */
    public long[] getRenderEdgeKeys() {
        return renderEdgeKeys;
    }

    /** 焊接/压缩后的三角面副本（顶面网格；可用于烘焙为静态曲面）。 */
    public int[][] getFaces() {
        int[][] copy = new int[faces.length][];
        for (int i = 0; i < faces.length; i++) copy[i] = faces[i].clone();
        return copy;
    }

    /**
     * 当前固定步结束时的世界坐标顶面顶点（不插值）。供“固定当前姿态”烘焙使用；
     * 渲染插值位置请用 {@link #transformedVertices(float)}。
     */
    public Point3d[] getFixedStepVertices() {
        Point3d[] out = new Point3d[particleCount];
        for (int i = 0; i < particleCount; i++) {
            int o = i * 3;
            out[i] = new Point3d(
                originX + positions[o],
                originY + positions[o + 1],
                originZ + positions[o + 2]);
        }
        return out;
    }

    public int getParticleCount() {
        return particleCount;
    }

    public int getPinnedCount() {
        return pinnedCount;
    }

    public int getConstraintCount() {
        return (structuralI.length + bendI.length);
    }

    public int getStructuralConstraintCount() {
        return structuralI.length;
    }

    public int getBendingConstraintCount() {
        return bendI.length;
    }

    public int getPinMode() {
        return pinMode;
    }

    public boolean isPinned(int index) {
        return index >= 0 && index < pinned.length && pinned[index];
    }

    public float getInterpolationAlpha() {
        return interpolationAlpha;
    }

    /** 暂停/继续布料模拟（不推进物理时间；继续时重新建立墙钟基准，不补暂停期间时间）。 */
    public void setPaused(boolean paused) {
        if (this.paused == paused) return;
        this.paused = paused;
        lastNanos = -1L;
    }

    public boolean isPaused() {
        return paused;
    }

    public float[] getPositions() {
        float[] world = positions.clone();
        for (int i = 0; i < particleCount; i++) {
            world[i * 3] += (float) originX;
            world[i * 3 + 1] += (float) originY;
            world[i * 3 + 2] += (float) originZ;
        }
        return world;
    }

    public int getLastWorldBoxCount() {
        return lastWorldBoxCount;
    }

    public String getLastError() {
        return lastError;
    }

    public boolean isFailed() {
        return lastError != null;
    }

    public double getSimTime() {
        return simTime;
    }
}
