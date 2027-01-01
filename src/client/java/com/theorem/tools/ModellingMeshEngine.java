package com.theorem.tools;

import java.util.*;

import com.moulberry.axiom.tools.ToolManager;
import com.moulberry.axiom.tools.modelling.GizmoList;
import com.moulberry.axiom.world_modification.undo.AdditionalUndoOperation;

import com.github.quickhull3d.Point3d;
import com.github.quickhull3d.QuickHull3D;

import com.theorem.tools.shared.CurveMath;
import com.theorem.tools.shared.MeshBuilder;
import com.theorem.tools.shared.RebuildThrottle;

import net.minecraft.world.phys.Vec3;

/**
 * ModellingTool 网格生成引擎:从工具壳拆分而来,承载全部网格生成算法
 * (凸包/表面/贝塞尔/平面/Catmull-Rom/条带/扇形/旋转体/直纹面/厚度)。
 * 与壳共享 gizmoList 实例(构造注入),网格缓存独立维护,壳在渲染后同步到基类字段。
 */
public class ModellingMeshEngine {

    private final GizmoList gizmoList;

    public ModellingMeshEngine(GizmoList gizmoList) {
        this.gizmoList = gizmoList;
    }

    /** 渲染期网格重建节流：拖动/插值/拖参数滑块时限制重建频率，执行体素化前会 reset。 */
    private final RebuildThrottle meshThrottle = new RebuildThrottle();

    // ---- 网格参数(壳 UI 直接读写) ----

    /**
     * 曲面细分精度最高档。第十八阶段重标定：档位 5 = 第十七阶段的 1 档效果（目标格距 2 格），
     * 最高档 10 = 第十七阶段的 6 档效果（目标格距 0.0625 格）；64 格见方曲面在档位 L 下为 2^L 段。
     */
    public static final int MAX_SUBDIV_LEVEL = 10;
    /** 单轴分段安全上限（1024 段 → 约 105 万顶面顶点）；超过后按上限截断，防止巨量网格卡死。 */
    public static final int MAX_SUBDIV_SEGMENTS = 1024;
    /**
     * 细分精度的世界空间基准尺寸（格/方块）：64 格见方的曲面在档位 L 下为 2^L 等分；
     * 档位 5 的目标格距为 2 格（等于第十七阶段 1 档），档位 10 为 0.0625 格（等于第十七阶段 6 档）。
     */
    public static final double SUBDIV_REFERENCE_SIZE = 64.0;
    /** 自适应模式顶面三角形数预算（有效深度 6 = 新 10 档/旧 6 档基准 120k；更深的未来档位按 4 倍提升并封顶）。 */
    public static final int ADAPTIVE_TRIANGLE_BUDGET = 120_000;
    public static final int MAX_ADAPTIVE_TRIANGLE_BUDGET = 480_000;

    public static int clampSubdivLevel(int level) {
        return Math.max(1, Math.min(MAX_SUBDIV_LEVEL, level));
    }

    /** 档位 → 目标世界格距（格，1 格 = 1 方块）：64 / 2^档，与曲面尺寸无关（5 档=2 格、10 档=0.0625 格）。 */
    public static double subdivTargetCell(int level) {
        return SUBDIV_REFERENCE_SIZE / (double) (1 << clampSubdivLevel(level));
    }

    /**
     * 沿某参数方向的世界长度 → 分段数。
     *
     * <p>档位 L 的目标格距为 {@code 64/2^L} 格（档位 5=2 格、6=1 格、7=0.5 格、10=0.0625 格）：
     * 世界长度越大分段越多，大曲面不会因为“沿参数域只分 2^L 段”而变粗。最小相对密度沿用
     * 第十七阶段的 {@code 2^(L-4)} 段（L≤4 时 1 段），因此新档位 N 与第十七阶段 N-4 档在
     * 所有尺寸上效果一致；单轴最多 {@link #MAX_SUBDIV_SEGMENTS} 段。
     */
    public static int subdivSegmentsForExtent(double worldExtent, int level) {
        int l = clampSubdivLevel(level);
        int legacy = Math.max(1, 1 << Math.max(0, l - 4));
        double extent = (Double.isFinite(worldExtent) && worldExtent > 0.0) ? worldExtent : 0.0;
        long byCell = (long) Math.floor(extent / subdivTargetCell(l) + 1.0e-9);
        long wanted = Math.max((long) legacy, byCell);
        return (int) Math.max(1L, Math.min((long) MAX_SUBDIV_SEGMENTS, wanted));
    }

    @FunctionalInterface
    private interface SurfaceSampler {
        Vec3 sample(double u, double v);
    }

    /** 曲面两条 u 方向边界与两条 v 方向边界的平均弧长（世界单位，各 32 段折线）。 */
    private static double[] surfaceExtentsUv(SurfaceSampler f) {
        final int steps = 32;
        double u0 = polylineLength(f, true, 0.0, steps);
        double u1 = polylineLength(f, true, 1.0, steps);
        double v0 = polylineLength(f, false, 0.0, steps);
        double v1 = polylineLength(f, false, 1.0, steps);
        return new double[]{(u0 + u1) * 0.5, (v0 + v1) * 0.5};
    }

    private static double polylineLength(SurfaceSampler f, boolean alongU, double fixed, int steps) {
        Vec3 prev = alongU ? f.sample(0.0, fixed) : f.sample(fixed, 0.0);
        double len = 0.0;
        for (int i = 1; i <= steps; i++) {
            double t = (double) i / steps;
            Vec3 cur = alongU ? f.sample(t, fixed) : f.sample(fixed, t);
            len += cur.distanceTo(prev);
            prev = cur;
        }
        return len;
    }

    public ModellingTool.Mode mode = ModellingTool.Mode.CONVEX;
    public float thickness = 1.0f;
    public boolean thickenAlongNormal = true;
    public int bezierSubdivLevel = 7;
    public int flatSubdivLevel = 8;
    public int catmullRomSubdivLevel = 7;
    public int revSegments = 16;
    public boolean revSmoothProfile = true;
    public int revSubdivLevel = 7;
    public float revStartAngle = 0f;
    public float revEndAngle = 360f;
    public boolean ruledSmooth = true;
    public int ruledSubdivLevel = 7;

    // ---- 曲面程序化模板（GRID / TRUSS）+ 通用波纹调制 ----
    //
    // SOLID 为默认值，走原有实体生成路径，输出与旧版逐位一致；
    // GRID/TRUSS 在采样网格（或三角网格）上生成杆件结构，供体素化。
    // 波纹调制对所有模板生效（法向位移），不是独立模板。

    /** 曲面输出形态。 */
    public enum SurfaceStyle { SOLID, GRID, TRUSS, LOUVER, SHINGLE, HONEYCOMB, WOVEN, SPIRAL }

    public SurfaceStyle surfaceStyle = SurfaceStyle.SOLID;

    /** 杆件轴向模式：双向 / 仅沿 u / 仅沿 v。 */
    public enum AxisMode { BOTH, U_ONLY, V_ONLY }
    /** 斜撑模式：无 / 单向 / 之字 / 交叉。 */
    public enum BraceMode { NONE, SINGLE, ZIGZAG, CROSS }
    /** 波纹位移方向：沿法向 / 世界 Y / X / Z。 */
    public enum WaveDir { NORMAL, Y, X, Z }

    /** 杆件间距 U/V（方块；沿曲面估算平均边长后取整到网格步长）。 */
    public float styleSpacingU = 4.0f;
    public float styleSpacingV = 4.0f;
    /** 杆件宽度（面内，方块）；杆件厚度复用全局 thickness 滑块。 */
    public float styleBeamWidth = 1.0f;
    /** TRUSS 弦高：>0 生成上下双弦 + 立柱/交叉撑；0 = 单层贴面衍架。 */
    public float styleTrussDepth = 2.0f;
    /** 杆件轴向模式。 */
    public AxisMode styleAxisMode = AxisMode.BOTH;
    /** 斜撑模式。 */
    public BraceMode styleBraceMode = BraceMode.ZIGZAG;
    /** 双层衍架立柱间隔（每 N 个节点一根，1=全部）。 */
    public int stylePostSpacing = 1;
    /** 边界弦杆加粗倍数（1=与内部一致）。 */
    public float styleEdgeScale = 1.0f;
    /** 杆件截面边数：4=方杆，5~8=多边形杆。 */
    public int styleBarSides = 4;
    /** 通用调制：正弦波纹（对所有模板生效）。 */
    public boolean styleWave = false;
    public float styleWaveAmp = 1.5f;
    public float styleWaveFreqU = 2.0f;
    public float styleWaveFreqV = 2.0f;
    public float styleWavePhase = 0.0f;
    public WaveDir styleWaveDir = WaveDir.NORMAL;

    // ---- 新模板参数（按 MC 方块比例：1 格 ≈ 1 米，模型常见 10~40 格）----

    /** LOUVER 百叶：弦宽（方块，宜 ≤ 间距）、倾角（度）。 */
    public float louverAngle = 30.0f;
    public float louverWidth = 2.5f;
    /** SHINGLE 鳞片：单瓦宽/高（方块）、叠压、顶部收窄比、外翘高度、行错位。 */
    public float shingleTileW = 3.0f;
    public float shingleTileH = 4.0f;
    public float shingleOverlap = 0.5f;
    public float shingleTaper = 0.55f;
    public float shingleLift = 0.8f;
    public float shingleStagger = 0.5f;
    /** HONEYCOMB 蜂窝：胞元边长（方块）、旋转、壁厚、芯层深度（沿法向）。 */
    public float honeyRadius = 2.5f;
    public float honeyRotate = 0.0f;
    public float honeyWall = 0.4f;
    public float honeyDepth = 5.0f;
    /** WOVEN 编织：条带宽度（方块）、上下起伏幅度。 */
    public float weaveWidth = 3.0f;
    public float weaveAmp = 1.0f;
    /** SPIRAL 螺旋：条数、螺距（方块/圈，沿 v）、方向。 */
    public int spiralStrands = 2;
    public float spiralPitch = 8.0f;
    public boolean spiralCw = true;

    /** 结构化采样网格（行主序 idx = u*H + v；网格类曲面在重建时填写）。 */
    private int styleGridW;
    private int styleGridH;
    private Point3d[] styleGridPts;
    private Vec3[] styleGridNormals;
    /** 非结构化曲面的顶面三角网格（多点/条带/扇形）。 */
    private List<Point3d> styleTopVerts;
    private List<int[]> styleTopFaces;


    // ---- 网格缓存与列状态 ----

    public Point3d[] cachedVertices;
    public int[][] cachedFaces;
    public int lastGizmoHash;
    public Point3d[] surfaceTopVerts;
    public int[][] surfaceTopFaces;
    /**
     * 布料模拟使用的<b>未加厚顶面</b>网格（SOLID 曲面模板；模板/CONVEX/无有效网格时为 null）。
     * 与 cachedVertices/cachedFaces 不同：不包含背面/侧壁，也不随 thickness 改变。
     */
    public Point3d[] sheetVerts;
    public int[][] sheetFaces;
    // ---- 固定后的布料姿态（仅内存中的静态网格；不随设置保存） ----
    private Point3d[] frozenTopVerts;
    private int[][] frozenTopFaces;
    private Point3d[] frozenMeshVerts;
    private int[][] frozenMeshFaces;
    private float frozenThickness;
    public List<GizmoList> gridColumns = new ArrayList<>();
    public int activeColumnIdx = -1;

    private void computeConvex(List gizmos) {
        Point3d[] points = new Point3d[gizmos.size()];
        for (int i = 0; i < gizmos.size(); i++) {
            var g = (com.moulberry.axiom.gizmo.Gizmo) gizmos.get(i);
            var v = g.getInterpPosition();
            points[i] = new Point3d(v.x, v.y, v.z);
        }
        try {
            var hull = new QuickHull3D(points);
            hull.triangulate();
            cachedVertices = hull.getVertices();
            cachedFaces = hull.getFaces();
        } catch (Exception e) {
            cachedFaces = null; cachedVertices = null;
        }
    }

    @SuppressWarnings("unchecked")
    private void computeSurface(List gizmos) {
        int n = gizmos.size();
        Vec3[] pts = new Vec3[n];
        for (int i = 0; i < n; i++) {
            var g = (com.moulberry.axiom.gizmo.Gizmo) gizmos.get(i);
            pts[i] = g.getInterpPosition();
        }

        double _cx = 0, _cz = 0;
        for (var p : pts) { _cx += p.x; _cz += p.z; }
        final double cx = _cx / n, cz = _cz / n;

        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        Arrays.sort(idx, Comparator.comparingDouble(i -> Math.atan2(pts[i].z - cz, pts[i].x - cx)));

        Vec3[] sorted = new Vec3[n];
        for (int i = 0; i < n; i++) sorted[i] = pts[idx[i]];

        var tf = triangulatePolygon(sorted);
        int[][] topFaces = tf.toArray(new int[0][]);

        int vCount = n * 2;
        Point3d[] allVerts = new Point3d[vCount];

        List<Point3d> tvList = new ArrayList<>(n);
        for (int i = 0; i < n; i++) tvList.add(new Point3d(sorted[i].x, sorted[i].y, sorted[i].z));
        List<int[]> tfl = Arrays.asList(topFaces);
        Vec3[] nml = null;
        if (thickenAlongNormal) {
            if (com.theorem.ide.TheoremConfig.isUnifiedNormals()) {
                nml = CurveMath.uniformNormals(tvList, tfl);
            } else {
                nml = CurveMath.vertexNormals(tvList, tfl);
            }
        }

        if (styleActive()) {
            styleFromMesh(tvList, tfl, nml);
            return;
        }
        if (styleWave) {
            // 该模式的顶层顶点数组是 sorted（Vec3[]），单独做一次同样的世界 uv 调制，
            // 保证顶层与底面都随波纹位移（tvList 仅供法线/模板使用）。
            List<Point3d> tmp = new ArrayList<>(n);
            for (Vec3 s : sorted) tmp.add(new Point3d(s.x, s.y, s.z));
            applySolidWave(tmp, tfl, nml);
            for (int i = 0; i < n; i++) sorted[i] = new Vec3(tmp.get(i).x, tmp.get(i).y, tmp.get(i).z);
        }

        sheetVerts = new Point3d[n];
        for (int i = 0; i < n; i++) sheetVerts[i] = new Point3d(sorted[i].x, sorted[i].y, sorted[i].z);
        sheetFaces = topFaces;

        for (int i = 0; i < n; i++) {
            allVerts[i] = new Point3d(sorted[i].x, sorted[i].y, sorted[i].z);
            if (nml != null) {
                Vec3 nm = nml[i];
                allVerts[i + n] = new Point3d(
                    sorted[i].x - nm.x * thickness,
                    sorted[i].y - nm.y * thickness,
                    sorted[i].z - nm.z * thickness);
            } else {
                allVerts[i + n] = new Point3d(sorted[i].x, sorted[i].y - thickness, sorted[i].z);
            }
        }

        List<int[]> allFaces = new ArrayList<>();
        for (int[] f : topFaces) allFaces.add(new int[]{f[0], f[1], f[2]});
        for (int[] f : topFaces) allFaces.add(new int[]{f[2] + n, f[1] + n, f[0] + n});
        for (int i = 0; i < n; i++) {
            int ni = (i + 1) % n;
            allFaces.add(new int[]{ni, i, i + n});
            allFaces.add(new int[]{ni, i + n, ni + n});
        }

        cachedVertices = allVerts;
        cachedFaces = allFaces.toArray(new int[0][]);

        surfaceTopVerts = new Point3d[n];
        for (int i = 0; i < n; i++) surfaceTopVerts[i] = new Point3d(sorted[i].x, sorted[i].y, sorted[i].z);
        surfaceTopFaces = topFaces;
    }

    private static List<int[]> triangulatePolygon(Vec3[] pts) {
        int n = pts.length;
        boolean[] active = new boolean[n];
        int[] prev = new int[n], next = new int[n];
        for (int i = 0; i < n; i++) { active[i] = true; prev[i] = (i - 1 + n) % n; next[i] = (i + 1) % n; }

        List<int[]> result = new ArrayList<>();
        int remaining = n, safety = n * 3;
        while (remaining > 2 && safety-- > 0) {
            boolean found = false;
            for (int i = 0; i < n; i++) {
                if (!active[i]) continue;
                int p = prev[i], nt = next[i];
                double ax = pts[p].x, az = pts[p].z;
                double bx = pts[i].x, bz = pts[i].z;
                double cx = pts[nt].x, cz = pts[nt].z;
                if ((bx - ax) * (cz - bz) - (bz - az) * (cx - bx) < 0) continue;
                boolean isEar = true;
                for (int j = 0; j < n && isEar; j++) {
                    if (!active[j] || j == p || j == i || j == nt) continue;
                    if (pointInTriangle(pts[j].x, pts[j].z, ax, az, bx, bz, cx, cz)) isEar = false;
                }
                if (isEar) {
                    result.add(new int[]{p, i, nt});
                    active[i] = false;
                    next[p] = nt; prev[nt] = p;
                    remaining--; found = true; break;
                }
            }
            if (!found) break;
        }
        return result;
    }

    private static boolean pointInTriangle(double px, double pz, double ax, double az, double bx, double bz, double cx, double cz) {
        double v0x = cx - ax, v0z = cz - az;
        double v1x = bx - ax, v1z = bz - az;
        double v2x = px - ax, v2z = pz - az;
        double d00 = v0x * v0x + v0z * v0z, d01 = v0x * v1x + v0z * v1z, d11 = v1x * v1x + v1z * v1z;
        double d20 = v2x * v0x + v2z * v0z, d21 = v2x * v1x + v2z * v1z;
        double denom = d00 * d11 - d01 * d01;
        if (denom == 0) return false;
        double v = (d11 * d20 - d01 * d21) / denom, w = (d00 * d21 - d01 * d20) / denom;
        return v >= -1e-10 && w >= -1e-10 && v + w <= 1 + 1e-10;
    }

    private int gizmoHash() {
        int h = 0;
        for (var g : gizmoList.getGizmos()) {
            var v = g.getInterpPosition();
            h = 31 * h + Float.floatToIntBits((float) v.x);
            h = 31 * h + Float.floatToIntBits((float) v.y);
            h = 31 * h + Float.floatToIntBits((float) v.z);
        }
        return h;
    }

    /** 是否已将一次布料模拟姿态固定为静态网格。 */
    public boolean hasFrozenCloth() {
        return frozenMeshVerts != null && frozenMeshFaces != null;
    }

    public int getFrozenTopVertexCount() {
        return frozenTopVerts == null ? 0 : frozenTopVerts.length;
    }

    public int getFrozenTopFaceCount() {
        return frozenTopFaces == null ? 0 : frozenTopFaces.length;
    }

    public float getFrozenThickness() {
        return frozenThickness;
    }

    /**
     * 把当前模拟布料顶面（世界坐标、固定步边界）固定为静态曲面：用当前建模厚度/方向
     * 加厚成闭合网格，供预览与体素化。只保存在内存；解除或体素化成功后清除。
     */
    public boolean freezeClothPose(Point3d[] worldTopVerts, int[][] topFaces) {
        int n = worldTopVerts == null ? 0 : worldTopVerts.length;
        if (n < 3 || topFaces == null || topFaces.length == 0) return false;
        List<Point3d> top = Arrays.asList(worldTopVerts);
        List<int[]> faces = Arrays.asList(topFaces);
        Vec3[] normals = null;
        if (thickenAlongNormal) {
            if (com.theorem.ide.TheoremConfig.isUnifiedNormals()) {
                normals = CurveMath.uniformNormals(top, faces);
            } else {
                normals = CurveMath.vertexNormals(top, faces);
            }
        }
        MeshBuilder.ThickMesh tm = MeshBuilder.thicken(top, faces, normals, thickness);
        frozenTopVerts = worldTopVerts;
        frozenTopFaces = topFaces;
        frozenMeshVerts = tm.verts;
        frozenMeshFaces = tm.faces.toArray(new int[0][]);
        frozenThickness = thickness;
        cachedVertices = frozenMeshVerts;
        cachedFaces = frozenMeshFaces;
        sheetVerts = frozenTopVerts;
        sheetFaces = frozenTopFaces;
        surfaceTopVerts = frozenTopVerts;
        surfaceTopFaces = frozenTopFaces;
        return true;
    }

    /** 解除固定，丢弃静态模拟姿态；控制点仍然有效，下一次网格计算回到参数曲面。 */
    public void clearFrozenCloth() {
        frozenTopVerts = null;
        frozenTopFaces = null;
        frozenMeshVerts = null;
        frozenMeshFaces = null;
        frozenThickness = 0f;
        cachedVertices = null;
        cachedFaces = null;
        sheetVerts = null;
        sheetFaces = null;
        surfaceTopVerts = null;
        surfaceTopFaces = null;
        lastGizmoHash = 0;
    }

    void computeMesh() {
        if (hasFrozenCloth()) {
            cachedVertices = frozenMeshVerts;
            cachedFaces = frozenMeshFaces;
            sheetVerts = frozenTopVerts;
            sheetFaces = frozenTopFaces;
            surfaceTopVerts = frozenTopVerts;
            surfaceTopFaces = frozenTopFaces;
            return;
        }
        int hash = bezierHash();
        if (hash == lastGizmoHash && cachedFaces != null) return;
        // 拖动 / gizmo 插值 / 拖参数滑块时 hash 每帧变化：限频重建，避免大网格每帧全量重算
        if (!meshThrottle.allow()) return;
        lastGizmoHash = hash;
        styleResetGrid();
        sheetVerts = null;
        sheetFaces = null;

        if (mode == ModellingTool.Mode.TRI_STRIP) { computeStrip(); return; }
        if (mode == ModellingTool.Mode.TRI_FAN)   { computeFan(); return; }
        if (mode == ModellingTool.Mode.REVOLUTION) { computeRevolution(); return; }

        if (mode == ModellingTool.Mode.BEZIER || mode == ModellingTool.Mode.FLAT || mode == ModellingTool.Mode.CATMULL_ROM || mode == ModellingTool.Mode.RULED) {
            if (mode == ModellingTool.Mode.BEZIER) computeBezier();
            else if (mode == ModellingTool.Mode.FLAT) computeFlat();
            else if (mode == ModellingTool.Mode.CATMULL_ROM) computeCatmullRom();
            else computeRuled();
            return;
        }

        var gizmos = gizmoList.getGizmos();
        if (gizmos.size() < 4) { cachedFaces = null; cachedVertices = null; surfaceTopVerts = null; return; }

        if (mode == ModellingTool.Mode.SURFACE) {
            computeSurface(gizmos);
        } else {
            computeConvex(gizmos);
        }
    }
    /** 执行体素化前强制重建网格（绕过节流，保证参数最新）。 */
    void forceComputeMesh() {
        meshThrottle.reset();
        computeMesh();
    }

    private int bezierHash() {
        int h = 0;
        if (mode == ModellingTool.Mode.BEZIER || mode == ModellingTool.Mode.FLAT || mode == ModellingTool.Mode.CATMULL_ROM || mode == ModellingTool.Mode.RULED) {
            for (var col : gridColumns) {
                for (var g : col.getGizmos()) {
                    var v = g.getInterpPosition();
                    h = 31 * h + Float.floatToIntBits((float) v.x);
                    h = 31 * h + Float.floatToIntBits((float) v.y);
                    h = 31 * h + Float.floatToIntBits((float) v.z);
                }
            }
        } else {
            for (var g : gizmoList.getGizmos()) {
                var v = g.getInterpPosition();
                h = 31 * h + Float.floatToIntBits((float) v.x);
                h = 31 * h + Float.floatToIntBits((float) v.y);
                h = 31 * h + Float.floatToIntBits((float) v.z);
            }
        }
        h = 31 * h + mode.ordinal();
        h = 31 * h + Float.floatToIntBits(thickness);
        h = 31 * h + (thickenAlongNormal ? 1 : 0);
        h = 31 * h + (com.theorem.ide.TheoremConfig.isUnifiedNormals() ? 1 : 0);
        h = 31 * h + com.theorem.ide.TheoremConfig.getModellingSubdivisionMode();
        h = 31 * h + bezierSubdivLevel;
        h = 31 * h + flatSubdivLevel;
        h = 31 * h + catmullRomSubdivLevel;
        h = 31 * h + revSegments;
        h = 31 * h + (revSmoothProfile ? 1 : 0);
        h = 31 * h + revSubdivLevel;
        h = 31 * h + Float.floatToIntBits(revStartAngle);
        h = 31 * h + Float.floatToIntBits(revEndAngle);
        h = 31 * h + (ruledSmooth ? 1 : 0);
        h = 31 * h + ruledSubdivLevel;
        // 曲面程序化模板 + 通用调制：任一参数变化都要重建网格
        h = 31 * h + surfaceStyle.ordinal();
        h = 31 * h + Float.floatToIntBits(styleSpacingU);
        h = 31 * h + Float.floatToIntBits(styleSpacingV);
        h = 31 * h + Float.floatToIntBits(styleBeamWidth);
        h = 31 * h + styleAxisMode.ordinal();
        h = 31 * h + styleBraceMode.ordinal();
        h = 31 * h + stylePostSpacing;
        h = 31 * h + Float.floatToIntBits(styleEdgeScale);
        h = 31 * h + styleBarSides;
        h = 31 * h + Float.floatToIntBits(styleTrussDepth);
        h = 31 * h + (styleWave ? 1 : 0);
        h = 31 * h + styleWaveDir.ordinal();
        h = 31 * h + Float.floatToIntBits(styleWaveAmp);
        h = 31 * h + Float.floatToIntBits(styleWaveFreqU);
        h = 31 * h + Float.floatToIntBits(styleWaveFreqV);
        h = 31 * h + Float.floatToIntBits(styleWavePhase);
        // 新模板参数
        h = 31 * h + Float.floatToIntBits(louverAngle);
        h = 31 * h + Float.floatToIntBits(louverWidth);
        h = 31 * h + Float.floatToIntBits(shingleTileW);
        h = 31 * h + Float.floatToIntBits(shingleTileH);
        h = 31 * h + Float.floatToIntBits(shingleOverlap);
        h = 31 * h + Float.floatToIntBits(shingleTaper);
        h = 31 * h + Float.floatToIntBits(shingleLift);
        h = 31 * h + Float.floatToIntBits(shingleStagger);
        h = 31 * h + Float.floatToIntBits(honeyRadius);
        h = 31 * h + Float.floatToIntBits(honeyRotate);
        h = 31 * h + Float.floatToIntBits(honeyWall);
        h = 31 * h + Float.floatToIntBits(honeyDepth);
        h = 31 * h + Float.floatToIntBits(weaveWidth);
        h = 31 * h + Float.floatToIntBits(weaveAmp);
        h = 31 * h + spiralStrands;
        h = 31 * h + Float.floatToIntBits(spiralPitch);
        h = 31 * h + (spiralCw ? 1 : 0);
        return h;
    }

    /** 无裂缝自适应 Bézier 网格：参数域四叉树叶 + 全局共享顶点 + T 接缝协调三角化。 */
    static final class AdaptiveMesh {
        final List<Point3d> verts;
        final List<int[]> faces;
        final int leafCount;
        final int stitchedCells;

        AdaptiveMesh(List<Point3d> verts, List<int[]> faces, int leafCount, int stitchedCells) {
            this.verts = verts;
            this.faces = faces;
            this.leafCount = leafCount;
            this.stitchedCells = stitchedCells;
        }
    }

    /** 自适应四叉树叶：参数域整数格坐标（单位 1/2^level），边长 size 格。 */
    private static final class AdaptiveCell {
        final int u0;
        final int v0;
        final int size;

        AdaptiveCell(int u0, int v0, int size) {
            this.u0 = u0;
            this.v0 = v0;
            this.size = size;
        }
    }

    /** 按曲率判据递归收集叶 patch（p00/p10/p01/p11 分别对应参数域四个象限）。 */
    private static void collectAdaptiveCells(List<List<Vec3>> ctrl, int depth, int u0, int v0, int size,
                                             int maxDepth, double tolerance, int maxLeaves,
                                             List<AdaptiveCell> out) {
        // 达到叶预算时不再分裂（保留已有叶）：拓扑仍然闭合协调，只是细节更粗。
        if (depth >= maxDepth || out.size() >= maxLeaves
                || CurveMath.maxCurvature(ctrl) < tolerance) {
            out.add(new AdaptiveCell(u0, v0, size));
            return;
        }
        CurveMath.SubdivResult sub = CurveMath.subdivideSurface(ctrl);
        int half = size / 2;
        collectAdaptiveCells(sub.p00, depth + 1, u0, v0, half, maxDepth, tolerance, maxLeaves, out);
        collectAdaptiveCells(sub.p10, depth + 1, u0 + half, v0, half, maxDepth, tolerance, maxLeaves, out);
        collectAdaptiveCells(sub.p01, depth + 1, u0, v0 + half, half, maxDepth, tolerance, maxLeaves, out);
        collectAdaptiveCells(sub.p11, depth + 1, u0 + half, v0 + half, half, maxDepth, tolerance, maxLeaves, out);
    }

    /** 参数坐标量化精度（1/2^24）：相邻叶边界上数学相同的采样点得到同一个键。 */
    private static final long PARAM_QUANT = 1L << 24;

    private static long quantCoord(double x) {
        return Math.round(x * PARAM_QUANT);
    }

    /** 参数点 (u,v) 的全局键：u、v 各占 25 bit 量化值。 */
    private static long paramKey(double u, double v) {
        long ku = quantCoord(u);
        long kv = quantCoord(v);
        return ku * (PARAM_QUANT + 1L) + kv;
    }

    private static void registerBoundary(HashMap<Long, TreeMap<Long, Integer>> lines,
                                         long lineKey, long pointKey, int vertexId) {
        lines.computeIfAbsent(lineKey, k -> new TreeMap<>()).put(pointKey, vertexId);
    }

    /** 取一条参数坐标线上 [lo,hi] 区间内按升序/降序排列的顶点下标（含端点）。 */
    private static List<Integer> lineRange(TreeMap<Long, Integer> line, long lo, long hi, boolean ascending) {
        List<Integer> out = new ArrayList<>();
        if (line == null) return out;
        long a = Math.min(lo, hi);
        long b = Math.max(lo, hi);
        NavigableMap<Long, Integer> sub = line.subMap(a, true, b, true);
        if (ascending) {
            out.addAll(sub.values());
        } else {
            out.addAll(sub.descendingMap().values());
        }
        return out;
    }

    private static void appendSkipping(List<Integer> out, List<Integer> src, int skipStart, int skipEnd) {
        int from = Math.min(skipStart, src.size());
        int to = Math.max(from, src.size() - skipEnd);
        for (int i = from; i < to; i++) out.add(src.get(i));
    }

    /**
     * 构造无 T 接缝的自适应 Bézier 顶面网格（保留每个叶的控制网格采样密度）。
     *
     * <p>参数域按 1/2^level 的整数格离散；四叉树每个叶节点是一个参数矩形，叶内按控制
     * 网格分辨率 (cols x rows) 采样。同一参数坐标只求值/存储一次：相邻叶的共享边界
     * 天然使用同一批顶点。然而相邻叶深度不同时，较细一侧沿共享边界的采样点会更密，
     * 较粗叶的边界上会出现额外点（T 形接缝）。
     *
     * <p>解决方式：把所有叶的边界采样点按参数坐标线（u=const 或 v=const）登记到有序
     * 索引；每个叶在构造边界单元格时，从索引中取出该边区间内的**全部**端点（自己的
     * 采样 + 邻叶更细的采样）。若单元格边界没有额外点，仍用原来的对角线两三角剖分；
     * 若被细分，则在该单元格中心增加一个顶点，沿包含额外点的多边形边界扇形剖分。
     * 因为每条内部边两侧看到的是同一组参数端点，网格严格协调、无裂缝、无 T 接缝，
     * 可直接用于加厚封闭壳、布料顶面与体素化。
     *
     * <p>常规模式不经过此函数，行为与此前完全一致。
     */
    private AdaptiveMesh buildAdaptiveBezierMesh(List<List<Vec3>> ctrl, int level) {
        // 档位重标定：新档 L 的自适应深度等同于第十七阶段的 L-4 档（新 5=旧 1、新 10=旧 6）；
        // 新 1–4 没有对应旧档（旧最小 1 档 = 深度 1），取有效深度 0（单格不细分，比旧 1 更粗），
        // 与常规模式新 1–4 档最小 1 段保持一致。
        int maxDepth = Math.max(0, clampSubdivLevel(level) - 4);
        double tolerance = 1.5 / Math.pow(2, maxDepth);
        int cols = ctrl.size();
        int rows = ctrl.get(0).size();
        // 每个叶按控制网分辨率采样：基础三角形 = 2×(cols-1)×(rows-1)。按全局预算限制叶数。
        int baseTrianglesPerLeaf = Math.max(1, (cols - 1) * (rows - 1) * 2);
        // 叶预算沿用旧版规则（有效深度 6 以内为 120k；保留扩展公式以兼容未来更高深度）。
        int budget = Math.min(MAX_ADAPTIVE_TRIANGLE_BUDGET,
            ADAPTIVE_TRIANGLE_BUDGET << Math.min(2, Math.max(0, maxDepth - 6)));
        int maxLeaves = Math.max(1, budget / baseTrianglesPerLeaf);
        List<AdaptiveCell> cells = new ArrayList<>();
        collectAdaptiveCells(ctrl, 0, 0, 0, 1 << maxDepth, maxDepth, tolerance, maxLeaves, cells);

        int grid = 1 << maxDepth;
        int leaves = cells.size();
        double[][] us = new double[leaves][];
        double[][] vs = new double[leaves][];
        int[][][] sampleIds = new int[leaves][cols][rows];

        List<Point3d> verts = new ArrayList<>();
        HashMap<Long, Integer> byParam = new HashMap<>();
        HashMap<Long, TreeMap<Long, Integer>> horizontal = new HashMap<>();
        HashMap<Long, TreeMap<Long, Integer>> vertical = new HashMap<>();

        for (int c = 0; c < leaves; c++) {
            AdaptiveCell cell = cells.get(c);
            double[] uu = new double[cols];
            double[] vv = new double[rows];
            for (int i = 0; i < cols; i++) {
                uu[i] = (cell.u0 + (double) cell.size * i / (cols - 1)) / grid;
            }
            for (int j = 0; j < rows; j++) {
                vv[j] = (cell.v0 + (double) cell.size * j / (rows - 1)) / grid;
            }
            us[c] = uu;
            vs[c] = vv;
            for (int i = 0; i < cols; i++) {
                for (int j = 0; j < rows; j++) {
                    long key = paramKey(uu[i], vv[j]);
                    Integer id = byParam.get(key);
                    if (id == null) {
                        Vec3 p = CurveMath.bezierSurface(ctrl, uu[i], vv[j]);
                        id = verts.size();
                        verts.add(new Point3d(p.x, p.y, p.z));
                        byParam.put(key, id);
                    }
                    sampleIds[c][i][j] = id;
                }
            }
            // 登记四条边界线上的全部采样点；相邻叶/重复采样会映射到同一顶点。
            for (int i = 0; i < cols; i++) {
                registerBoundary(horizontal, quantCoord(vv[0]), quantCoord(uu[i]), sampleIds[c][i][0]);
                registerBoundary(horizontal, quantCoord(vv[rows - 1]), quantCoord(uu[i]), sampleIds[c][i][rows - 1]);
            }
            for (int j = 0; j < rows; j++) {
                registerBoundary(vertical, quantCoord(uu[0]), quantCoord(vv[j]), sampleIds[c][0][j]);
                registerBoundary(vertical, quantCoord(uu[cols - 1]), quantCoord(vv[j]), sampleIds[c][cols - 1][j]);
            }
        }

        List<int[]> faces = new ArrayList<>();
        int stitched = 0;
        for (int c = 0; c < leaves; c++) {
            double[] uu = us[c];
            double[] vv = vs[c];
            int[][] ids = sampleIds[c];
            TreeMap<Long, Integer> bottomLine = horizontal.get(quantCoord(vv[0]));
            TreeMap<Long, Integer> topLine = horizontal.get(quantCoord(vv[rows - 1]));
            TreeMap<Long, Integer> leftLine = vertical.get(quantCoord(uu[0]));
            TreeMap<Long, Integer> rightLine = vertical.get(quantCoord(uu[cols - 1]));
            for (int i = 0; i < cols - 1; i++) {
                for (int j = 0; j < rows - 1; j++) {
                    List<Integer> poly = new ArrayList<>(8);
                    // 逆时针（参数域）：下边从左到右，右边从下到上，上边从右到左，左边从上到下。
                    if (j == 0) {
                        poly.addAll(lineRange(bottomLine, quantCoord(uu[i]), quantCoord(uu[i + 1]), true));
                    } else {
                        poly.add(ids[i][j]);
                        poly.add(ids[i + 1][j]);
                    }
                    if (i == cols - 2) {
                        appendSkipping(poly, lineRange(rightLine, quantCoord(vv[j]), quantCoord(vv[j + 1]), true), 1, 0);
                    } else {
                        poly.add(ids[i + 1][j + 1]);
                    }
                    if (j == rows - 2) {
                        appendSkipping(poly, lineRange(topLine, quantCoord(uu[i]), quantCoord(uu[i + 1]), false), 1, 0);
                    } else {
                        poly.add(ids[i][j + 1]);
                    }
                    if (i == 0) {
                        appendSkipping(poly, lineRange(leftLine, quantCoord(vv[j]), quantCoord(vv[j + 1]), false), 1, 1);
                    }
                    if (poly.size() == 4) {
                        faces.add(new int[]{poly.get(0), poly.get(1), poly.get(2)});
                        faces.add(new int[]{poly.get(0), poly.get(2), poly.get(3)});
                    } else {
                        // 单元格边界被邻叶更细的采样点细分：加单元格中心，沿多边形边界扇形剖分。
                        double cu = (uu[i] + uu[i + 1]) * 0.5;
                        double cv = (vv[j] + vv[j + 1]) * 0.5;
                        Vec3 mid = CurveMath.bezierSurface(ctrl, cu, cv);
                        int center = verts.size();
                        verts.add(new Point3d(mid.x, mid.y, mid.z));
                        for (int k = 0; k < poly.size(); k++) {
                            faces.add(new int[]{center, poly.get(k), poly.get((k + 1) % poly.size())});
                        }
                        stitched++;
                    }
                }
            }
        }
        return new AdaptiveMesh(verts, faces, leaves, stitched);
    }

    private void computeBezier() {
        int total = 0;
        for (var col : gridColumns) total += col.getGizmos().size();
        if (gridColumns.isEmpty() || total < 2) { cachedVertices = null; cachedFaces = null; return; }

        List<List<Vec3>> columns = new ArrayList<>();
        for (var col : gridColumns) {
            List<Vec3> pts = new ArrayList<>();
            for (var g : col.getGizmos()) pts.add(g.getInterpPosition());
            if (pts.size() >= 2) columns.add(pts);
        }
        if (columns.size() < 2) { cachedVertices = null; cachedFaces = null; return; }

        int maxLen = 0;
        for (var col : columns) maxLen = Math.max(maxLen, col.size());
        if (maxLen < 2) { cachedVertices = null; cachedFaces = null; return; }

        List<List<Vec3>> padded = new ArrayList<>();
        for (var col : columns) {
            List<Vec3> pc = new ArrayList<>(col);
            Vec3 last = col.get(col.size() - 1);
            while (pc.size() < maxLen) pc.add(last);
            padded.add(pc);
        }

        List<List<Vec3>> ctrl = new ArrayList<>();
        for (int ci = 0; ci < padded.size(); ci++) ctrl.add(padded.get(ci));

        int level = clampSubdivLevel(bezierSubdivLevel);
        boolean regular = com.theorem.ide.TheoremConfig.getModellingSubdivisionMode()
            == com.theorem.ide.TheoremConfig.MODELLING_SUBDIV_REGULAR;
        if (styleActive() || regular) {
            // 世界空间精度：目标格距 4/2^档；大曲面自动更多分段，4 格及更小曲面保持旧版密度。
            double[] ext = surfaceExtentsUv((u, v) -> CurveMath.bezierSurface(ctrl, u, v));
            int segU = subdivSegmentsForExtent(ext[0], level);
            int segV = subdivSegmentsForExtent(ext[1], level);
            int gw = segU + 1, gh = segV + 1;
            List<Point3d> gv = new ArrayList<>(gw * gh);
            for (int ui = 0; ui <= segU; ui++) {
                double u = (double) ui / segU;
                for (int vi = 0; vi <= segV; vi++) {
                    double v = (double) vi / segV;
                    Vec3 pt = CurveMath.bezierSurface(ctrl, u, v);
                    gv.add(new Point3d(pt.x, pt.y, pt.z));
                }
            }
            List<int[]> gfaces = new ArrayList<>(segU * segV * 2);
            for (int ui = 0; ui < segU; ui++) {
                for (int vi = 0; vi < segV; vi++) {
                    int a = ui * gh + vi;
                    int b = (ui + 1) * gh + vi;
                    int c = (ui + 1) * gh + vi + 1;
                    int d = ui * gh + vi + 1;
                    gfaces.add(new int[]{a, b, c});
                    gfaces.add(new int[]{a, c, d});
                }
            }
            if (styleActive()) {
                styleFromGrid(gw, gh, gv, null);
                return;
            }
            // 常规细分：预览、封闭体与布料顶面共用同一张均匀网格；网格连续、无 T 形接缝。
            Vec3[] normals = null;
            if (thickenAlongNormal) {
                if (com.theorem.ide.TheoremConfig.isUnifiedNormals()) {
                    normals = CurveMath.uniformNormals(gv, gfaces);
                } else {
                    normals = CurveMath.vertexNormals(gv, gfaces);
                }
            }
            if (styleWave) applySolidWave(gv, gfaces, normals);
            sheetVerts = gv.toArray(new Point3d[0]);
            sheetFaces = gfaces.toArray(new int[0][]);
            MeshBuilder.ThickMesh tm = MeshBuilder.thicken(gv, gfaces, normals, thickness);
            cachedVertices = tm.verts;
            cachedFaces = tm.faces.toArray(new int[0][]);
            return;
        }
        // 自适应模式：按曲率收集四叉树叶，并在 T 接缝处共享顶点、扇形缝合。
        // 同一张协调网格用于预览、封闭体与布料顶面（不再有叶 patch 独立顶点/裂缝）。
        AdaptiveMesh adaptive = buildAdaptiveBezierMesh(ctrl, level);
        List<Point3d> topVerts = adaptive.verts;
        List<int[]> topFaces = adaptive.faces;

        Vec3[] normals = null;
        if (thickenAlongNormal) {
            if (com.theorem.ide.TheoremConfig.isUnifiedNormals()) {
                normals = CurveMath.uniformNormals(topVerts, topFaces);
            } else {
                normals = CurveMath.vertexNormals(topVerts, topFaces);
            }
        }
        if (styleWave) applySolidWave(topVerts, topFaces, normals);
        sheetVerts = topVerts.toArray(new Point3d[0]);
        sheetFaces = topFaces.toArray(new int[0][]);
        // 协调网格的顶点已共享，直接加厚即得闭合壳；不再需要按位置焊接底面顶点。
        MeshBuilder.ThickMesh tm = MeshBuilder.thicken(topVerts, topFaces, normals, thickness);
        cachedVertices = tm.verts;
        cachedFaces = tm.faces.toArray(new int[0][]);
    }

    private void computeFlat() {
        int total = 0;
        for (var col : gridColumns) total += col.getGizmos().size();
        if (gridColumns.isEmpty() || total < 2) { cachedVertices = null; cachedFaces = null; return; }

        List<List<Vec3>> columns = new ArrayList<>();
        for (var col : gridColumns) {
            List<Vec3> pts = new ArrayList<>();
            for (var g : col.getGizmos()) pts.add(g.getInterpPosition());
            if (pts.size() >= 2) columns.add(pts);
        }
        if (columns.size() < 2) { cachedVertices = null; cachedFaces = null; return; }

        int maxLen = 0;
        for (var col : columns) maxLen = Math.max(maxLen, col.size());
        if (maxLen < 2) { cachedVertices = null; cachedFaces = null; return; }

        List<List<Vec3>> padded = new ArrayList<>();
        for (var col : columns) {
            List<Vec3> pc = new ArrayList<>(col);
            Vec3 last = col.get(col.size() - 1);
            while (pc.size() < maxLen) pc.add(last);
            padded.add(pc);
        }

        int cols = padded.size(), rows = padded.get(0).size();
        int level = clampSubdivLevel(flatSubdivLevel);
        double[] ext = surfaceExtentsUv((u, v) -> CurveMath.bilinearSample(padded, u, v));
        int segU = subdivSegmentsForExtent(ext[0], level);
        int segV = subdivSegmentsForExtent(ext[1], level);
        int gw = segU + 1, gh = segV + 1;
        int n = gw * gh;

        List<Point3d> topVerts = new ArrayList<>(n);
        List<int[]> topFaces = new ArrayList<>(segU * segV * 2);

        for (int ui = 0; ui <= segU; ui++) {
            double u = (double) ui / segU;
            for (int vi = 0; vi <= segV; vi++) {
                double v = (double) vi / segV;
                Vec3 pt = CurveMath.bilinearSample(padded, u, v);
                topVerts.add(new Point3d(pt.x, pt.y, pt.z));
            }
        }
        for (int ui = 0; ui < segU; ui++) {
            for (int vi = 0; vi < segV; vi++) {
                int a = ui * gh + vi;
                int b = (ui + 1) * gh + vi;
                int c = (ui + 1) * gh + vi + 1;
                int d = ui * gh + vi + 1;
                topFaces.add(new int[]{a, b, c});
                topFaces.add(new int[]{a, c, d});
            }
        }

        Vec3[] nml = null;
        if (thickenAlongNormal) {
            if (com.theorem.ide.TheoremConfig.isUnifiedNormals()) {
                nml = CurveMath.uniformNormals(topVerts, topFaces);
            } else {
                nml = CurveMath.vertexNormals(topVerts, topFaces);
            }
        }

        if (styleActive()) {
            styleFromGrid(gw, gh, topVerts, nml);
            return;
        }
        if (styleWave) applySolidWave(topVerts, topFaces, nml);
        sheetVerts = topVerts.toArray(new Point3d[0]);
        sheetFaces = topFaces.toArray(new int[0][]);

        // 加厚为封闭体：此处原有 35 行内联实现，与 MeshBuilder.thicken 逐字等价
        // （已用归一化文本比对确认），改为复用共享实现。
        MeshBuilder.ThickMesh tm = MeshBuilder.thicken(topVerts, topFaces, nml, thickness);
        cachedVertices = tm.verts;
        cachedFaces = tm.faces.toArray(new int[0][]);
    }

    private void computeCatmullRom() {
        int total = 0;
        for (var col : gridColumns) total += col.getGizmos().size();
        if (gridColumns.isEmpty() || total < 2) { cachedVertices = null; cachedFaces = null; return; }

        List<List<Vec3>> columns = new ArrayList<>();
        for (var col : gridColumns) {
            List<Vec3> pts = new ArrayList<>();
            for (var g : col.getGizmos()) pts.add(g.getInterpPosition());
            if (pts.size() >= 2) columns.add(pts);
        }
        if (columns.size() < 2) { cachedVertices = null; cachedFaces = null; return; }

        int maxLen = 0;
        for (var col : columns) maxLen = Math.max(maxLen, col.size());
        if (maxLen < 2) { cachedVertices = null; cachedFaces = null; return; }

        List<List<Vec3>> padded = new ArrayList<>();
        for (var col : columns) {
            List<Vec3> pc = new ArrayList<>(col);
            Vec3 last = col.get(col.size() - 1);
            while (pc.size() < maxLen) pc.add(last);
            padded.add(pc);
        }

        int level = clampSubdivLevel(catmullRomSubdivLevel);
        double[] ext = surfaceExtentsUv((u, v) -> CurveMath.catmullRom2D(u, v, padded));
        int segU = subdivSegmentsForExtent(ext[0], level);
        int segV = subdivSegmentsForExtent(ext[1], level);
        int gw = segU + 1, gh = segV + 1;
        int n = gw * gh;

        List<Point3d> topVerts = new ArrayList<>(n);
        List<int[]> topFaces = new ArrayList<>(segU * segV * 2);

        for (int ui = 0; ui <= segU; ui++) {
            double u = (double) ui / segU;
            for (int vi = 0; vi <= segV; vi++) {
                double v = (double) vi / segV;
                Vec3 pt = CurveMath.catmullRom2D(u, v, padded);
                topVerts.add(new Point3d(pt.x, pt.y, pt.z));
            }
        }
        for (int ui = 0; ui < segU; ui++) {
            for (int vi = 0; vi < segV; vi++) {
                int a = ui * gh + vi;
                int b = (ui + 1) * gh + vi;
                int c = (ui + 1) * gh + vi + 1;
                int d = ui * gh + vi + 1;
                topFaces.add(new int[]{a, b, c});
                topFaces.add(new int[]{a, c, d});
            }
        }

        Vec3[] nml = null;
        if (thickenAlongNormal) {
            if (com.theorem.ide.TheoremConfig.isUnifiedNormals()) {
                nml = CurveMath.uniformNormals(topVerts, topFaces);
            } else {
                nml = CurveMath.vertexNormals(topVerts, topFaces);
            }
        }

        if (styleActive()) {
            styleFromGrid(gw, gh, topVerts, nml);
            return;
        }
        if (styleWave) applySolidWave(topVerts, topFaces, nml);
        sheetVerts = topVerts.toArray(new Point3d[0]);
        sheetFaces = topFaces.toArray(new int[0][]);

        // 加厚为封闭体：此处原有 35 行内联实现，与 MeshBuilder.thicken 逐字等价
        // （已用归一化文本比对确认），改为复用共享实现。
        MeshBuilder.ThickMesh tm = MeshBuilder.thicken(topVerts, topFaces, nml, thickness);
        cachedVertices = tm.verts;
        cachedFaces = tm.faces.toArray(new int[0][]);
    }

    private void computeStrip() {
        var gizmos = gizmoList.getGizmos();
        if (gizmos.size() < 3) { cachedVertices = null; cachedFaces = null; return; }
        int n = gizmos.size();
        List<Point3d> topVerts = new ArrayList<>(n);
        for (var g : gizmos) {
            var v = g.getInterpPosition();
            topVerts.add(new Point3d(v.x, v.y, v.z));
        }
        List<int[]> topFaces = new ArrayList<>(n - 2);
        for (int i = 0; i < n - 2; i++) topFaces.add(new int[]{i, i + 1, i + 2});
        buildThicknessMesh(topVerts, topFaces);
    }

    private void computeFan() {
        var gizmos = gizmoList.getGizmos();
        if (gizmos.size() < 3) { cachedVertices = null; cachedFaces = null; return; }
        int n = gizmos.size();
        List<Point3d> topVerts = new ArrayList<>(n);
        for (var g : gizmos) {
            var v = g.getInterpPosition();
            topVerts.add(new Point3d(v.x, v.y, v.z));
        }
        List<int[]> topFaces = new ArrayList<>(n - 2);
        for (int i = 1; i < n - 1; i++) topFaces.add(new int[]{0, i, i + 1});
        buildThicknessMesh(topVerts, topFaces);
    }

    private void computeRevolution() {
        var gizmos = gizmoList.getGizmos();
        if (gizmos.size() < 5) { cachedVertices = null; cachedFaces = null; return; }

        Vec3 axisStart = gizmos.get(0).getInterpPosition();
        Vec3 axisEnd = gizmos.get(1).getInterpPosition();
        Vec3 axisDir = axisEnd.subtract(axisStart);
        double axisLen = axisDir.length();
        if (axisLen < 1e-10) { cachedVertices = null; cachedFaces = null; return; }
        axisDir = axisDir.normalize();

        Vec3 worldY = new Vec3(0, 1, 0);
        Vec3 u = axisDir.cross(worldY);
        if (u.length() < 0.01) {
            Vec3 worldZ = new Vec3(0, 0, 1);
            u = axisDir.cross(worldZ);
        }
        u = u.normalize();
        Vec3 v = u.cross(axisDir).normalize();

        int profileCount = gizmos.size() - 2;
        double[] profileHeights = new double[profileCount];
        double[] profileRadii = new double[profileCount];

        for (int i = 0; i < profileCount; i++) {
            Vec3 P = gizmos.get(i + 2).getInterpPosition();
            Vec3 vec = P.subtract(axisStart);
            double t = vec.dot(axisDir) / axisLen;
            Vec3 axisPoint = axisStart.add(axisDir.scale(vec.dot(axisDir)));
            Vec3 radial = P.subtract(axisPoint);
            profileHeights[i] = t;
            profileRadii[i] = radial.length();
        }

        Integer[] indices = new Integer[profileCount];
        for (int i = 0; i < profileCount; i++) indices[i] = i;
        Arrays.sort(indices, Comparator.comparingDouble(i -> profileHeights[i]));
        double[] sortedH = new double[profileCount];
        double[] sortedR = new double[profileCount];
        for (int i = 0; i < profileCount; i++) {
            sortedH[i] = profileHeights[indices[i]];
            sortedR[i] = profileRadii[indices[i]];
        }

        List<Double> sampleH = new ArrayList<>();
        List<Double> sampleR = new ArrayList<>();
        if (revSmoothProfile && profileCount >= 3) {
            int level = clampSubdivLevel(revSubdivLevel);
            int legacySeg = (profileCount - 1) * Math.max(1, 1 << Math.max(0, level - 4));
            double profileLen = 0.0;
            for (int i = 1; i < profileCount; i++) {
                double dh = (sortedH[i] - sortedH[i - 1]) * axisLen;
                double dr = sortedR[i] - sortedR[i - 1];
                profileLen += Math.sqrt(dh * dh + dr * dr);
            }
            long byLen = (long) Math.floor(profileLen / subdivTargetCell(level) + 1.0e-9);
            long profileSeg = Math.min((long) MAX_SUBDIV_SEGMENTS,
                Math.max((long) legacySeg, Math.max(1L, byLen)));
            int samples = (int) profileSeg + 1;
            List<Vec3> profileVerts = new ArrayList<>(profileCount);
            for (int i = 0; i < profileCount; i++) {
                profileVerts.add(new Vec3(sortedH[i], sortedR[i], 0));
            }
            for (int i = 0; i < samples; i++) {
                double t = (double) i / (samples - 1);
                double f = t * (profileCount - 1);
                int seg = (int) f;
                double frac = f - seg;
                if (i == 0) {
                    sampleH.add(sortedH[0]);
                    sampleR.add(sortedR[0]);
                } else if (i == samples - 1) {
                    sampleH.add(sortedH[profileCount - 1]);
                    sampleR.add(sortedR[profileCount - 1]);
                } else {
                    int p0 = Math.max(0, seg - 1);
                    int p1 = seg;
                    int p2 = Math.min(profileCount - 1, seg + 1);
                    int p3 = Math.min(profileCount - 1, seg + 2);
                    Vec3 v0 = profileVerts.get(p0);
                    Vec3 v1 = profileVerts.get(p1);
                    Vec3 v2 = profileVerts.get(p2);
                    Vec3 v3 = profileVerts.get(p3);
                    Vec3 result = CurveMath.catmullRomUniform(v0, v1, v2, v3, frac);
                    sampleH.add(result.x);
                    sampleR.add(result.y);
                }
            }
        } else {
            for (int i = 0; i < profileCount; i++) {
                sampleH.add(sortedH[i]);
                sampleR.add(sortedR[i]);
            }
        }

        int numProfileSamples = sampleH.size();

        // ---- 旋转参数归一化（修复"某些情况下缺面/翻面"）----
        // 1) 起止角相同 → 视为整圈（旧实现会退化成一圈重合的扁片）；
        // 2) 负向/跨 0 角（如 350→10、180→0）→ 归一化成正向扫掠，避免整体绕序翻转→背面剔除后像缺面；
        // 3) 超过 360° → 截断为整圈（旧实现会重叠多圈/自交）。
        double startDeg = revStartAngle;
        double sweepDeg = revEndAngle - revStartAngle;
        if (Math.abs(sweepDeg) < 1e-6) {
            sweepDeg = 360.0;
        } else {
            while (sweepDeg < 0.0) sweepDeg += 360.0;
            if (sweepDeg > 360.0) sweepDeg = 360.0;
        }
        startDeg = ((startDeg % 360.0) + 360.0) % 360.0;
        double startRad = Math.toRadians(startDeg);
        double sweepRad = Math.toRadians(sweepDeg);
        boolean isFull = sweepDeg >= 360.0 - 1e-6;

        // ---- 平滑 profile 采样钳制（修复 Catmull-Rom 过冲导致的翻面/自交缺面）----
        // 高度必须单调（不超出首尾范围），半径不能为负（负半径会绕到轴另一侧）。
        double hMinC = sortedH[0];
        double hMaxC = sortedH[profileCount - 1];
        double prevH = hMinC;
        for (int i = 0; i < numProfileSamples; i++) {
            double h = Math.max(hMinC, Math.min(hMaxC, sampleH.get(i)));
            if (h < prevH) h = prevH;
            prevH = h;
            sampleH.set(i, h);
            double r = sampleR.get(i);
            if (r < 0.0) sampleR.set(i, 0.0);
        }

        int numAngles = isFull ? revSegments : revSegments + 1;

        List<Point3d> topVerts = new ArrayList<>(numAngles * numProfileSamples);
        for (int ai = 0; ai < numAngles; ai++) {
            double angle = startRad + ai * sweepRad / revSegments;
            double cosA = Math.cos(angle);
            double sinA = Math.sin(angle);
            for (int pi = 0; pi < numProfileSamples; pi++) {
                double h = sampleH.get(pi);
                double r = sampleR.get(pi);
                Vec3 axisPoint = axisStart.add(axisDir.scale(h * axisLen));
                double ox = axisPoint.x + r * (cosA * u.x + sinA * v.x);
                double oy = axisPoint.y + r * (cosA * u.y + sinA * v.y);
                double oz = axisPoint.z + r * (cosA * u.z + sinA * v.z);
                topVerts.add(new Point3d(ox, oy, oz));
            }
        }

        List<int[]> topFaces = new ArrayList<>();
        for (int ai = 0; ai < revSegments; ai++) {
            int aNext = isFull ? (ai + 1) % revSegments : ai + 1;
            for (int pi = 0; pi < numProfileSamples - 1; pi++) {
                int v00 = ai * numProfileSamples + pi;
                int v10 = aNext * numProfileSamples + pi;
                int v11 = aNext * numProfileSamples + pi + 1;
                int v01 = ai * numProfileSamples + pi + 1;
                topFaces.add(new int[]{v00, v10, v11});
                topFaces.add(new int[]{v00, v11, v01});
            }
        }

        int n = topVerts.size();
        Vec3[] nml = null;
        if (thickenAlongNormal) {
            if (com.theorem.ide.TheoremConfig.isUnifiedNormals()) {
                nml = CurveMath.uniformNormals(topVerts, topFaces);
            } else {
                nml = CurveMath.vertexNormals(topVerts, topFaces);
            }
        }

        if (styleActive()) {
            styleFromGrid(numAngles, numProfileSamples, topVerts, nml);
            return;
        }

        if (styleWave) applySolidWave(topVerts, topFaces, nml);
        sheetVerts = topVerts.toArray(new Point3d[0]);
        sheetFaces = topFaces.toArray(new int[0][]);
        Point3d[] allVerts = new Point3d[n * 2];
        for (int i = 0; i < n; i++) {
            Point3d p = topVerts.get(i);
            allVerts[i] = new Point3d(p.x, p.y, p.z);
            if (thickenAlongNormal) {
                // 极点（r≈0）处法线可能退化为零，回退为沿旋转轴偏移；
                // 旧实现硬编码世界 Y，轴倾斜时会撕开顶/底壳 → 缺面。
                Vec3 off = (nml != null && nml[i].length() > 1e-9) ? nml[i] : axisDir;
                allVerts[i + n] = new Point3d(
                    p.x - off.x * thickness, p.y - off.y * thickness, p.z - off.z * thickness);
            } else {
                allVerts[i + n] = new Point3d(p.x, p.y - thickness, p.z);
            }
        }

        // 面构造与 MeshBuilder 共享；顶点构造为本方法自有（极点处 sampleR<=0.001
        // 时回退为 Y 轴偏移，故不能直接用 thicken）。
        List<int[]> allFaces = MeshBuilder.closeSurface(topFaces, n);

        cachedVertices = allVerts;
        cachedFaces = allFaces.toArray(new int[0][]);
    }

    private List<Vec3> sampleCurve(List<Vec3> pts, int samples) {
        if (pts.size() < 2) return new ArrayList<>(pts);
        List<Vec3> result = new ArrayList<>(samples);
        for (int i = 0; i < samples; i++) {
            double t = (double) i / (samples - 1);
            double f = t * (pts.size() - 1);
            int seg = (int) f;
            double frac = f - seg;
            if (i == 0) { result.add(pts.get(0)); }
            else if (i == samples - 1) { result.add(pts.get(pts.size() - 1)); }
            else {
                int p0 = Math.max(0, seg - 1);
                int p1 = seg;
                int p2 = Math.min(pts.size() - 1, seg + 1);
                int p3 = Math.min(pts.size() - 1, seg + 2);
                result.add(CurveMath.catmullRomUniform(pts.get(p0), pts.get(p1), pts.get(p2), pts.get(p3), frac));
            }
        }
        return result;
    }

    private void computeRuled() {
        List<List<Vec3>> rawCols = new ArrayList<>();
        for (var col : gridColumns) {
            List<Vec3> pts = new ArrayList<>();
            for (var g : col.getGizmos()) pts.add(g.getInterpPosition());
            if (pts.size() >= 2) rawCols.add(pts);
        }
        if (rawCols.size() < 2) { cachedVertices = null; cachedFaces = null; return; }

        int maxPts = 0;
        for (var col : rawCols) maxPts = Math.max(maxPts, col.size());
        int samples;
        if (ruledSmooth) {
            int level = clampSubdivLevel(ruledSubdivLevel);
            int legacySeg = (maxPts - 1) * Math.max(1, 1 << Math.max(0, level - 4));
            double maxLen = 0.0;
            for (var col : rawCols) {
                double len = 0.0;
                for (int i = 1; i < col.size(); i++) len += col.get(i).distanceTo(col.get(i - 1));
                maxLen = Math.max(maxLen, len);
            }
            long byLen = (long) Math.floor(maxLen / subdivTargetCell(level) + 1.0e-9);
            long seg = Math.max((long) legacySeg, Math.max(1L, byLen));
            seg = Math.min((long) MAX_SUBDIV_SEGMENTS, seg);
            samples = (int) seg + 1;
        } else {
            samples = maxPts;
        }
        if (samples < 2) { cachedVertices = null; cachedFaces = null; return; }

        List<List<Vec3>> curves = new ArrayList<>(rawCols.size());
        for (var col : rawCols) {
            if (ruledSmooth && col.size() >= 3) {
                curves.add(sampleCurve(col, samples));
            } else {
                List<Vec3> curve = new ArrayList<>(samples);
                for (int i = 0; i < samples; i++) {
                    double t = (double)i / (samples - 1) * (col.size() - 1);
                    int lo = Math.min((int)t, col.size() - 2);
                    double frac = t - lo;
                    Vec3 a = col.get(lo), b = col.get(Math.min(lo + 1, col.size() - 1));
                    curve.add(CurveMath.lerp(a, b, frac));
                }
                curves.add(curve);
            }
        }

        int numCols = curves.size();
        List<Point3d> topVerts = new ArrayList<>(samples * numCols);
        for (var curve : curves) {
            for (Vec3 v : curve) topVerts.add(new Point3d(v.x, v.y, v.z));
        }

        List<int[]> topFaces = new ArrayList<>();
        for (int ci = 0; ci < numCols - 1; ci++) {
            int baseA = ci * samples, baseB = (ci + 1) * samples;
            for (int i = 0; i < samples - 1; i++) {
                int a = baseA + i, b = baseA + i + 1;
                int c = baseB + i, d = baseB + i + 1;
                topFaces.add(new int[]{a, b, d});
                topFaces.add(new int[]{a, d, c});
            }
        }

        int n = topVerts.size();
        Vec3[] nml = null;
        if (thickenAlongNormal) {
            if (com.theorem.ide.TheoremConfig.isUnifiedNormals() && numCols >= 2) {
                Vec3[] stripNml = new Vec3[numCols - 1];
                for (int ci = 0; ci < numCols - 1; ci++) {
                    Vec3 sum = new Vec3(0, 0, 0);
                    int baseA = ci * samples, baseB = (ci + 1) * samples;
                    for (int i = 0; i < samples - 1; i++) {
                        Point3d a = topVerts.get(baseA + i), b = topVerts.get(baseA + i + 1);
                        Point3d c = topVerts.get(baseB + i), d = topVerts.get(baseB + i + 1);
                        Vec3 e1 = new Vec3(b.x - a.x, b.y - a.y, b.z - a.z);
                        Vec3 e2 = new Vec3(d.x - a.x, d.y - a.y, d.z - a.z);
                        Vec3 fn = e1.cross(e2);
                        sum = sum.add(fn);
                        e2 = new Vec3(c.x - a.x, c.y - a.y, c.z - a.z);
                        fn = e1.cross(e2);
                        sum = sum.add(fn);
                    }
                    double len = sum.length();
                    stripNml[ci] = len > 1e-10 ? sum.scale(1.0 / len) : new Vec3(0, -1, 0);
                }
                nml = new Vec3[n];
                for (int ci = 0; ci < numCols; ci++) {
                    int base = ci * samples;
                    Vec3 colNormal;
                    if (ci == 0) {
                        colNormal = stripNml[0];
                    } else if (ci == numCols - 1) {
                        colNormal = stripNml[numCols - 2];
                    } else {
                        Vec3 avg = stripNml[ci - 1].add(stripNml[ci]);
                        double len = avg.length();
                        colNormal = len > 1e-10 ? avg.scale(1.0 / len) : new Vec3(0, -1, 0);
                    }
                    for (int i = 0; i < samples; i++) nml[base + i] = colNormal;
                }
            } else {
                nml = CurveMath.vertexNormals(topVerts, topFaces);
            }
        }

        if (styleActive()) {
            styleFromGrid(numCols, samples, topVerts, nml);
            return;
        }
        if (styleWave) applySolidWave(topVerts, topFaces, nml);
        sheetVerts = topVerts.toArray(new Point3d[0]);
        sheetFaces = topFaces.toArray(new int[0][]);

        MeshBuilder.ThickMesh m = MeshBuilder.thicken(topVerts, topFaces, nml, thickness);
        cachedVertices = m.verts;
        cachedFaces = m.faces.toArray(new int[0][]);
    }

    // ==================== 曲面程序化模板（GRID / TRUSS）====================
    //
    // 模板层消费「采样网格」或「三角网格」生成杆件结构：
    // - 网格类曲面（FLAT / CATMULL_ROM / BEZIER / RULED / REVOLUTION）→ 行主序 (u,v) 网格；
    // - 非结构化曲面（SURFACE / TRI_STRIP / TRI_FAN）→ 顶面三角网格，沿边生成杆件。
    // 杆件厚度复用全局 thickness 滑块；厚度方向 = thickenAlongNormal（沿法向）或世界 Y。
    // 波纹调制统一在模板层最前面作用（方向 styleWaveDir），对所有模板生效。

    private boolean styleActive() { return surfaceStyle != SurfaceStyle.SOLID; }

    private void styleResetGrid() {
        styleGridW = 0;
        styleGridH = 0;
        styleGridPts = null;
        styleGridNormals = null;
        styleTopVerts = null;
        styleTopFaces = null;
    }

    /** 网格类曲面：把行主序采样网格交给模板层。 */
    private void styleFromGrid(int w, int h, List<Point3d> pts, Vec3[] normals) {
        styleGridW = w;
        styleGridH = h;
        styleGridPts = pts.toArray(new Point3d[0]);
        // 法线修复：极点/退化处的零法线用网格差分法线补齐（否则模板偏移方向为零）
        Vec3[] gn = gridNormals(w, h, styleGridPts);
        if (normals != null && normals.length == w * h) {
            for (int i = 0; i < normals.length; i++) {
                if (normals[i] == null || normals[i].length() < 1e-9) normals[i] = gn[i];
            }
            styleGridNormals = normals;
        } else {
            styleGridNormals = gn;
        }
        styleTopVerts = null;
        styleTopFaces = null;
        buildStyleMesh();
    }

    /** 非结构化曲面：沿顶面三角网格的边生成模板杆件。 */
    private void styleFromMesh(List<Point3d> verts, List<int[]> faces, Vec3[] normals) {
        styleGridW = 0;
        styleGridH = 0;
        styleGridPts = null;
        styleTopVerts = verts;
        styleTopFaces = faces;
        styleGridNormals = (normals != null && normals.length == verts.size())
            ? normals
            : CurveMath.vertexNormals(verts, faces);
        buildStyleMesh();
    }

    /** 由网格中心差分求每点法线（杆件截面朝向/波纹位移方向）。 */
    private Vec3[] gridNormals(int w, int h, Point3d[] pts) {
        Vec3[] out = new Vec3[w * h];
        for (int u = 0; u < w; u++) {
            for (int v = 0; v < h; v++) {
                int u0 = Math.max(0, u - 1), u1 = Math.min(w - 1, u + 1);
                int v0 = Math.max(0, v - 1), v1 = Math.min(h - 1, v + 1);
                Point3d a = pts[u1 * h + v], b = pts[u0 * h + v];
                Point3d c = pts[u * h + v1], d = pts[u * h + v0];
                Vec3 du = new Vec3(a.x - b.x, a.y - b.y, a.z - b.z);
                Vec3 dv = new Vec3(c.x - d.x, c.y - d.y, c.z - d.z);
                Vec3 n = du.cross(dv);
                double len = n.length();
                out[u * h + v] = len > 1e-12 ? n.scale(1.0 / len) : new Vec3(0, 1, 0);
            }
        }
        return out;
    }

    /** 杆件厚度方向：沿法向 或 世界 Y（复用 thickness 滑块的「沿法向/沿Y轴」选项）。 */
    private Vec3 depthDir(Vec3 normal) {
        return thickenAlongNormal ? normal : new Vec3(0, 1, 0);
    }

    /** 波纹位移方向。 */
    private Vec3 waveDir(Vec3 normal) {
        return switch (styleWaveDir) {
            case NORMAL -> normal;
            case Y -> new Vec3(0, 1, 0);
            case X -> new Vec3(1, 0, 0);
            case Z -> new Vec3(0, 0, 1);
        };
    }

    /** 波纹位移量（u/v 为 0..1 参数坐标）。 */
    private double waveDisp(double u, double v) {
        return styleWaveAmp
            * Math.sin(2.0 * Math.PI * styleWaveFreqU * u + styleWavePhase)
            * Math.cos(2.0 * Math.PI * styleWaveFreqV * v);
    }

    private Point3d displace(Point3d p, Vec3 dir, double u, double v) {
        if (!styleWave) return p;
        double d = waveDisp(u, v);
        return new Point3d(p.x + dir.x * d, p.y + dir.y * d, p.z + dir.z * d);
    }

    private void buildStyleMesh() {
        List<Point3d> outV = new ArrayList<>();
        List<int[]> outF = new ArrayList<>();
        if (styleGridPts != null) {
            buildStyleFromGrid(outV, outF);
        } else if (styleTopVerts != null) {
            buildStyleFromMesh(outV, outF);
        } else {
            cachedVertices = null;
            cachedFaces = null;
            return;
        }
        if (outF.isEmpty()) {
            cachedVertices = null;
            cachedFaces = null;
            return;
        }
        cachedVertices = outV.toArray(new Point3d[0]);
        cachedFaces = outF.toArray(new int[0][]);
    }

    private void buildStyleFromGrid(List<Point3d> outV, List<int[]> outF) {
        int w = styleGridW, h = styleGridH;
        if (w < 2 || h < 2 || styleGridPts == null || styleGridNormals == null) return;

        // 1) 波纹调制：网格点沿 waveDir 位移
        Point3d[] p = new Point3d[w * h];
        for (int u = 0; u < w; u++) {
            for (int v = 0; v < h; v++) {
                int i = u * h + v;
                Point3d q = styleGridPts[i];
                Vec3 n = styleGridNormals[i];
                p[i] = displace(q, waveDir(n), (double) u / (w - 1), (double) v / (h - 1));
            }
        }

        // 2) 选线：U/V 独立间距
        int strideU = styleStride(w, h, true);
        int strideV = styleStride(w, h, false);
        int[] iu = styleIndices(w, strideU);
        int[] iv = styleIndices(h, strideV);
        if (iu.length < 2 || iv.length < 2) return;

        float bw = Math.max(0.02f, styleBeamWidth);
        float bd = Math.max(0.02f, thickness);
        int sides = Math.max(4, Math.min(8, styleBarSides));

        switch (surfaceStyle) {
            case GRID, TRUSS -> buildGridOrTruss(outV, outF, p, w, h, iu, iv, bw, bd, sides);
            case LOUVER -> buildLouver(outV, outF, p, w, h, iu, iv, bw, bd, sides);
            case WOVEN -> buildWoven(outV, outF, p, w, h, iu, iv, bw, bd, sides);
            case SHINGLE -> buildShingle(outV, outF, p, w, h, iu, iv, bd);
            case HONEYCOMB -> buildHoneycomb(outV, outF, p, w, h, bw, bd, sides);
            case SPIRAL -> buildSpiral(outV, outF, p, w, h, bw, bd, sides);
            default -> { }
        }
    }

    /** 格栅 / 衍架（原逻辑）。 */
    private void buildGridOrTruss(List<Point3d> outV, List<int[]> outF, Point3d[] p,
                                  int w, int h, int[] iu, int[] iv,
                                  float bw, float bd, int sides) {
        int nu = iu.length, nv = iv.length;
        boolean twoLayer = surfaceStyle == SurfaceStyle.TRUSS && styleTrussDepth > 0.001f;
        double half = twoLayer ? styleTrussDepth * 0.5 : 0.0;
        Point3d[][] bot = new Point3d[nu][nv];
        Point3d[][] top = twoLayer ? new Point3d[nu][nv] : null;
        Vec3[][] dep = new Vec3[nu][nv];
        for (int i = 0; i < nu; i++) {
            for (int j = 0; j < nv; j++) {
                int idx = iu[i] * h + iv[j];
                Point3d q = p[idx];
                Vec3 dd = depthDir(styleGridNormals[idx]);
                dep[i][j] = dd;
                if (twoLayer) {
                    bot[i][j] = new Point3d(q.x - dd.x * half, q.y - dd.y * half, q.z - dd.z * half);
                    top[i][j] = new Point3d(q.x + dd.x * half, q.y + dd.y * half, q.z + dd.z * half);
                } else {
                    bot[i][j] = q;
                }
            }
        }
        boolean doU = styleAxisMode != AxisMode.V_ONLY;
        boolean doV = styleAxisMode != AxisMode.U_ONLY;

        if (doU) {
            for (int j = 0; j < nv; j++) {
                float sc = (j == 0 || j == nv - 1) ? Math.max(1.0f, styleEdgeScale) : 1.0f;
                for (int i = 0; i + 1 < nu; i++) {
                    addBeam(outV, outF, bot[i][j], dep[i][j], bot[i + 1][j], dep[i + 1][j], bw * sc, bd * sc, sides);
                    if (twoLayer) {
                        addBeam(outV, outF, top[i][j], dep[i][j], top[i + 1][j], dep[i + 1][j], bw * sc, bd * sc, sides);
                    }
                }
            }
        }
        if (doV) {
            for (int i = 0; i < nu; i++) {
                float sc = (i == 0 || i == nu - 1) ? Math.max(1.0f, styleEdgeScale) : 1.0f;
                for (int j = 0; j + 1 < nv; j++) {
                    addBeam(outV, outF, bot[i][j], dep[i][j], bot[i][j + 1], dep[i][j + 1], bw * sc, bd * sc, sides);
                    if (twoLayer) {
                        addBeam(outV, outF, top[i][j], dep[i][j], top[i][j + 1], dep[i][j + 1], bw * sc, bd * sc, sides);
                    }
                }
            }
        }
        if (twoLayer) {
            int postStep = Math.max(1, stylePostSpacing);
            for (int i = 0; i < nu; i++) {
                for (int j = 0; j < nv; j++) {
                    if (i % postStep == 0 && j % postStep == 0) {
                        addBeam(outV, outF, bot[i][j], dep[i][j], top[i][j], dep[i][j], bw, bd, sides);
                    }
                }
            }
            if (doU && doV) {
                for (int i = 0; i + 1 < nu; i++) {
                    for (int j = 0; j + 1 < nv; j++) {
                        switch (styleBraceMode) {
                            case NONE -> { }
                            case SINGLE -> addBeam(outV, outF, bot[i][j], dep[i][j], top[i + 1][j], dep[i + 1][j], bw, bd, sides);
                            case ZIGZAG -> {
                                if (((i + j) & 1) == 0) {
                                    addBeam(outV, outF, bot[i][j], dep[i][j], top[i + 1][j], dep[i + 1][j], bw, bd, sides);
                                } else {
                                    addBeam(outV, outF, top[i][j], dep[i][j], bot[i + 1][j], dep[i + 1][j], bw, bd, sides);
                                }
                            }
                            case CROSS -> {
                                addBeam(outV, outF, bot[i][j], dep[i][j], top[i + 1][j], dep[i + 1][j], bw, bd, sides);
                                addBeam(outV, outF, top[i][j], dep[i][j], bot[i + 1][j], dep[i + 1][j], bw, bd, sides);
                                addBeam(outV, outF, bot[i][j], dep[i][j], top[i][j + 1], dep[i][j + 1], bw, bd, sides);
                                addBeam(outV, outF, top[i][j], dep[i][j], bot[i][j + 1], dep[i][j + 1], bw, bd, sides);
                            }
                        }
                    }
                }
            }
        } else if (doU && doV && styleBraceMode != BraceMode.NONE) {
            for (int i = 0; i + 1 < nu; i++) {
                for (int j = 0; j + 1 < nv; j++) {
                    switch (styleBraceMode) {
                        case NONE -> { }
                        case SINGLE -> addBeam(outV, outF, bot[i][j], dep[i][j], bot[i + 1][j + 1], dep[i + 1][j + 1], bw, bd, sides);
                        case ZIGZAG -> {
                            if (((i + j) & 1) == 0) {
                                addBeam(outV, outF, bot[i][j], dep[i][j], bot[i + 1][j + 1], dep[i + 1][j + 1], bw, bd, sides);
                            } else {
                                addBeam(outV, outF, bot[i + 1][j], dep[i + 1][j], bot[i][j + 1], dep[i][j + 1], bw, bd, sides);
                            }
                        }
                        case CROSS -> {
                            addBeam(outV, outF, bot[i][j], dep[i][j], bot[i + 1][j + 1], dep[i + 1][j + 1], bw, bd, sides);
                            addBeam(outV, outF, bot[i + 1][j], dep[i + 1][j], bot[i][j + 1], dep[i][j + 1], bw, bd, sides);
                        }
                    }
                }
            }
        }
    }

    /** 百叶：沿选定方向生成倾斜板条。 */
    private void buildLouver(List<Point3d> outV, List<int[]> outF, Point3d[] p,
                             int w, int h, int[] iu, int[] iv,
                             float bw, float bd, int sides) {
        int nu = iu.length, nv = iv.length;
        float lw = Math.max(0.1f, louverWidth);
        boolean doU = styleAxisMode != AxisMode.V_ONLY;
        boolean doV = styleAxisMode != AxisMode.U_ONLY;
        if (doU) {
            for (int j = 0; j < nv; j++) {
                float sc = (j == 0 || j == nv - 1) ? Math.max(1.0f, styleEdgeScale) : 1.0f;
                for (int i = 0; i + 1 < nu; i++) {
                    int ia = iu[i] * h + iv[j], ib = iu[i + 1] * h + iv[j];
                    Point3d a = p[ia], b = p[ib];
                    Vec3 na = styleGridNormals[ia], nb = styleGridNormals[ib];
                    Vec3 dir = new Vec3(b.x - a.x, b.y - a.y, b.z - a.z);
                    addBeam(outV, outF, a, tiltNormal(na, dir, louverAngle), b, tiltNormal(nb, dir, louverAngle),
                        lw * sc, bd * sc, sides);
                }
            }
        }
        if (doV) {
            for (int i = 0; i < nu; i++) {
                float sc = (i == 0 || i == nu - 1) ? Math.max(1.0f, styleEdgeScale) : 1.0f;
                for (int j = 0; j + 1 < nv; j++) {
                    int ia = iu[i] * h + iv[j], ib = iu[i] * h + iv[j + 1];
                    Point3d a = p[ia], b = p[ib];
                    Vec3 na = styleGridNormals[ia], nb = styleGridNormals[ib];
                    Vec3 dir = new Vec3(b.x - a.x, b.y - a.y, b.z - a.z);
                    addBeam(outV, outF, a, tiltNormal(na, dir, louverAngle), b, tiltNormal(nb, dir, louverAngle),
                        lw * sc, bd * sc, sides);
                }
            }
        }
    }

    /** 编织：扁平条带沿条带方向交替上下穿越（每组条带取偶数条，交叉处一上一下）。 */
    private void buildWoven(List<Point3d> outV, List<int[]> outF, Point3d[] p,
                            int w, int h, int[] iu, int[] iv,
                            float bw, float bd, int sides) {
        int nu = iu.length, nv = iv.length;
        double amp = Math.max(0.0f, weaveAmp);
        float ww = Math.max(0.1f, weaveWidth);
        boolean doU = styleAxisMode != AxisMode.V_ONLY;
        boolean doV = styleAxisMode != AxisMode.U_ONLY;
        int uCount = (nv % 2 == 0) ? nv : nv - 1;
        int vCount = (nu % 2 == 0) ? nu : nu - 1;
        if (doU) {
            for (int j = 0; j < uCount; j++) {
                for (int i = 0; i + 1 < nu; i++) {
                    int ia = iu[i] * h + iv[j], ib = iu[i + 1] * h + iv[j];
                    double sa = ((i + j) & 1) == 0 ? amp : -amp;
                    double sb = ((i + 1 + j) & 1) == 0 ? amp : -amp;
                    Point3d a = offsetPoint(p[ia], styleGridNormals[ia], sa);
                    Point3d b = offsetPoint(p[ib], styleGridNormals[ib], sb);
                    addBeam(outV, outF, a, depthDir(styleGridNormals[ia]), b, depthDir(styleGridNormals[ib]), ww, bd, sides);
                }
            }
        }
        if (doV) {
            for (int i = 0; i < vCount; i++) {
                for (int j = 0; j + 1 < nv; j++) {
                    int ia = iu[i] * h + iv[j], ib = iu[i] * h + iv[j + 1];
                    // 与 U 向相位相反：交叉处一上一下
                    double sa = ((i + j) & 1) == 0 ? -amp : amp;
                    double sb = ((i + j + 1) & 1) == 0 ? -amp : amp;
                    Point3d a = offsetPoint(p[ia], styleGridNormals[ia], sa);
                    Point3d b = offsetPoint(p[ib], styleGridNormals[ib], sb);
                    addBeam(outV, outF, a, depthDir(styleGridNormals[ia]), b, depthDir(styleGridNormals[ib]), ww, bd, sides);
                }
            }
        }
    }
    /** 鳞片：真实瓦片做法——楔形瓦、逐行半片错位、行间叠压、外露下缘外翘。 */
    private void buildShingle(List<Point3d> outV, List<int[]> outF, Point3d[] p,
                              int w, int h, int[] iu, int[] iv, float bd) {
        double su = avgSeg(w, h, true);
        double sv = avgSeg(w, h, false);
        if (su <= 1e-9 || sv <= 1e-9) return;
        double uLen = su * (w - 1), vLen = sv * (h - 1);
        double tileW = Math.max(0.5f, shingleTileW);
        double tileH = Math.max(0.5f, shingleTileH);
        int cols = Math.max(1, (int) Math.round(uLen / tileW));
        int rows = Math.max(1, (int) Math.round(vLen / tileH));
        double cw = uLen / cols, ch = vLen / rows;
        double overlap = Math.max(0.0, Math.min(0.8, shingleOverlap));
        // 瓦片长度按重叠率放大；小曲面（v 长度小于瓦片长度，默认 4m 瓦片 ×1.5 约 6m 以上）
        // 原本会因全部格点越界而生成空网格。这里把瓦片长度夹到曲面长度，并把每行上缘截到
        // vLen，最小曲面也能生成至少一行瓦片，大曲面末行不再因越界被整行丢弃。
        double tileLen = Math.min(vLen, ch / (1.0 - overlap));
        double taper = Math.max(0.1, Math.min(1.0, shingleTaper));
        double stagger = Math.max(0.0, Math.min(1.0, shingleStagger));
        for (int r = 0; r < rows; r++) {
            double vBottom = r * ch;
            double vTop = Math.min(vLen, vBottom + tileLen);
            double rowShift = ((r & 1) == 1 ? stagger * cw : 0.0);
            for (int col = -1; col <= cols; col++) {
                double u0 = col * cw + rowShift;
                double u1 = u0 + cw;
                double uMid = (u0 + u1) * 0.5;
                double halfTop = cw * taper * 0.5;
                double[][] world = {
                    {u0, vBottom}, {u1, vBottom}, {uMid + halfTop, vTop}, {uMid - halfTop, vTop}
                };
                double[][] grid = new double[4][2];
                boolean ok = true;
                for (int k = 0; k < 4; k++) {
                    double gu = world[k][0] / su;
                    double gv = world[k][1] / sv;
                    // 允许 1e-9 的边界舍入误差：旋转面等非均匀采样的 sv（平均段长）使
                    // vLen/sv 在浮点上可能略大于 h-1，否则整块小曲面瓦片会因 1 ulp 被丢弃。
                    if (gu < -1.0e-9 || gu > w - 1.0 + 1.0e-9 || gv < -1.0e-9 || gv > h - 1.0 + 1.0e-9) {
                        ok = false;
                        break;
                    }
                    grid[k][0] = gu;
                    grid[k][1] = gv;
                }
                if (!ok) continue;
                Point3d q00 = samplePoint(p, w, h, grid[0][0], grid[0][1]);
                Point3d q10 = samplePoint(p, w, h, grid[1][0], grid[1][1]);
                Point3d q11 = samplePoint(p, w, h, grid[2][0], grid[2][1]);
                Point3d q01 = samplePoint(p, w, h, grid[3][0], grid[3][1]);
                Vec3 n00 = sampleNormal(styleGridNormals, w, h, grid[0][0], grid[0][1]);
                Vec3 n10 = sampleNormal(styleGridNormals, w, h, grid[1][0], grid[1][1]);
                Vec3 n11 = sampleNormal(styleGridNormals, w, h, grid[2][0], grid[2][1]);
                Vec3 n01 = sampleNormal(styleGridNormals, w, h, grid[3][0], grid[3][1]);
                // 下缘（外露边）外翘，上缘贴合 → 叠瓦阴影
                addQuadPlate(outV, outF, q00, q10, q11, q01, n00, n10, n11, n01,
                    Math.max(0.0f, shingleLift), 0.0, bd);
            }
        }
    }
    /** 蜂窝：在参数网格上铺六边形肋。 */
    private void buildHoneycomb(List<Point3d> outV, List<int[]> outF, Point3d[] p,
                                int w, int h, float bw, float bd, int sides) {
        double su = avgSeg(w, h, true);
        double sv = avgSeg(w, h, false);
        if (su <= 1e-9 || sv <= 1e-9) return;
        float wall = Math.max(0.05f, honeyWall);
        float depth = Math.max(0.1f, honeyDepth);
        double R = Math.max(0.5f, honeyRadius);
        double dx = Math.sqrt(3.0) * R;
        double dy = 1.5 * R;
        double uExt = (w - 1) * su, vExt = (h - 1) * sv;
        double cx = uExt * 0.5, cy = vExt * 0.5;
        double rot = Math.toRadians(honeyRotate);
        double cosR = Math.cos(rot), sinR = Math.sin(rot);
        Set<String> seen = new HashSet<>();
        java.util.List<double[]> edges = new ArrayList<>();
        int rows = (int) Math.ceil(vExt / dy) + 2;
        int cols = (int) Math.ceil(uExt / dx) + 2;
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                double x = c * dx + ((r & 1) == 1 ? dx * 0.5 : 0.0);
                double y = r * dy;
                double[][] vs = new double[6][];
                for (int k = 0; k < 6; k++) {
                    double th = Math.PI / 6.0 + k * Math.PI / 3.0;
                    double lx = R * Math.cos(th), ly = R * Math.sin(th);
                    // 绕参数区域中心旋转整个晶格
                    double px = x + lx - cx, py = y + ly - cy;
                    vs[k] = new double[]{cx + px * cosR - py * sinR, cy + px * sinR + py * cosR};
                }
                for (int k = 0; k < 6; k++) {
                    int k2 = (k + 1) % 6;
                    addUniqueEdge(edges, seen, vs[k], vs[k2], w, h, su, sv, p, outV, outF, wall, depth, sides);
                }
            }
        }
    }

    /** 螺旋：真实螺旋按「螺距（方块/圈）」定圈数，旋转面整圈时跨缝连续。 */
    private void buildSpiral(List<Point3d> outV, List<int[]> outF, Point3d[] p,
                             int w, int h, float bw, float bd, int sides) {
        boolean wrapU = revolutionWrapsU();
        double vLen = avgSeg(w, h, false) * (h - 1);
        double pitch = Math.max(1.0f, spiralPitch);
        double turns = Math.max(0.25, vLen / pitch);
        int strands = Math.max(1, Math.min(16, spiralStrands));
        int samples = Math.max(64, Math.min(6000, (int) (turns * Math.max(w, h) * 4)));
        double sign = spiralCw ? 1.0 : -1.0;
        for (int s = 0; s < strands; s++) {
            Point3d prev = null;
            Vec3 prevDep = null;
            double prevGu = 0.0;
            for (int k = 0; k <= samples; k++) {
                double t = (double) k / samples;
                double u01 = s / (double) strands + sign * turns * t;
                u01 -= Math.floor(u01);
                double gu = wrapU ? u01 * w : u01 * (w - 1);
                double gv = t * (h - 1);
                Point3d q = wrapU ? samplePointWrapU(p, w, h, gu, gv) : samplePoint(p, w, h, gu, gv);
                Vec3 n = wrapU ? sampleNormalWrapU(styleGridNormals, w, h, gu, gv) : sampleNormal(styleGridNormals, w, h, gu, gv);
                Vec3 dep = depthDir(n);
                if (prev != null) {
                    if (!wrapU && Math.abs(gu - prevGu) > (w - 1) * 0.5) {
                        prev = null; // 非周期面跨缝：断开
                    } else {
                        addBeam(outV, outF, prev, prevDep, q, dep, bw, bd, sides);
                    }
                }
                prev = q;
                prevDep = dep;
                prevGu = gu;
            }
        }
    }
    /** 网格类曲面的边·杆件回退（HONEYCOMB/SPIRAL 在非结构化曲面上的近似）。 */
    private void buildEdgeBeams(List<Point3d> outV, List<int[]> outF, Point3d[] p, Vec3[] dep,
                                float bw, float bd, int sides, double tiltDeg, double weave) {
        List<int[]> edges = uniqueEdges(styleTopFaces, p.length);
        for (int[] e : edges) {
            int ia = e[0], ib = e[1];
            Point3d a = p[ia], b = p[ib];
            Vec3 na = styleGridNormals[ia], nb = styleGridNormals[ib];
            if (weave != 0.0) {
                double off = ((ia & 1) == 0 ? weave : -weave);
                a = offsetPoint(a, na, off);
                b = offsetPoint(b, nb, off);
            }
            Vec3 da = tiltDeg > 0.5 ? tiltNormal(na, new Vec3(b.x - a.x, b.y - a.y, b.z - a.z), tiltDeg) : dep[ia];
            Vec3 db = tiltDeg > 0.5 ? tiltNormal(nb, new Vec3(b.x - a.x, b.y - a.y, b.z - a.z), tiltDeg) : dep[ib];
            addBeam(outV, outF, a, da, b, db, bw, bd, sides);
        }
    }

    /** 非结构化曲面：按模板类型沿三角网格生成。 */
    private void buildStyleFromMesh(List<Point3d> outV, List<int[]> outF) {
        List<Point3d> verts = styleTopVerts;
        List<int[]> faces = styleTopFaces;
        Vec3[] nrm = styleGridNormals;
        if (verts == null || faces == null || nrm == null || verts.size() < 2) return;
        int n = verts.size();

        // 世界坐标投影取 uv 做波纹调制
        double[] min = {Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE};
        double[] max = {-Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
        for (Point3d q : verts) {
            min[0] = Math.min(min[0], q.x); max[0] = Math.max(max[0], q.x);
            min[1] = Math.min(min[1], q.y); max[1] = Math.max(max[1], q.y);
            min[2] = Math.min(min[2], q.z); max[2] = Math.max(max[2], q.z);
        }
        double[] ext = {max[0] - min[0], max[1] - min[1], max[2] - min[2]};
        int ax = 0, ay = 1;
        if (ext[1] >= ext[ax] && ext[1] >= ext[2]) { ax = 1; ay = (ext[0] >= ext[2]) ? 0 : 2; }
        else if (ext[2] >= ext[0]) { ax = 2; ay = (ext[0] >= ext[1]) ? 0 : 1; }
        else { ay = (ext[1] >= ext[2]) ? 1 : 2; }
        Point3d[] p = new Point3d[n];
        Vec3[] dep = new Vec3[n];
        for (int i = 0; i < n; i++) {
            Point3d q = verts.get(i);
            double[] cc = {q.x, q.y, q.z};
            double u = ext[ax] > 1e-9 ? (cc[ax] - min[ax]) / ext[ax] : 0.0;
            double v = ext[ay] > 1e-9 ? (cc[ay] - min[ay]) / ext[ay] : 0.0;
            Vec3 nm = nrm[i];
            p[i] = displace(q, waveDir(nm), u, v);
            dep[i] = depthDir(nm);
        }

        float bw = Math.max(0.02f, styleBeamWidth);
        float bd = Math.max(0.02f, thickness);
        int sides = Math.max(4, Math.min(8, styleBarSides));
        switch (surfaceStyle) {
            case GRID, TRUSS -> {
                List<int[]> edges = uniqueEdges(faces, n);
                boolean twoLayer = surfaceStyle == SurfaceStyle.TRUSS && styleTrussDepth > 0.001f;
                if (twoLayer) {
                    double half = styleTrussDepth * 0.5;
                    Point3d[] pb = new Point3d[n];
                    Point3d[] pt = new Point3d[n];
                    for (int i = 0; i < n; i++) {
                        Vec3 dd = dep[i];
                        pb[i] = new Point3d(p[i].x - dd.x * half, p[i].y - dd.y * half, p[i].z - dd.z * half);
                        pt[i] = new Point3d(p[i].x + dd.x * half, p[i].y + dd.y * half, p[i].z + dd.z * half);
                    }
                    for (int[] e : edges) {
                        addBeam(outV, outF, pb[e[0]], dep[e[0]], pb[e[1]], dep[e[1]], bw, bd, sides);
                        addBeam(outV, outF, pt[e[0]], dep[e[0]], pt[e[1]], dep[e[1]], bw, bd, sides);
                    }
                    for (int i = 0; i < n; i++) addBeam(outV, outF, pb[i], dep[i], pt[i], dep[i], bw, bd, sides);
                } else {
                    for (int[] e : edges) addBeam(outV, outF, p[e[0]], dep[e[0]], p[e[1]], dep[e[1]], bw, bd, sides);
                }
            }
            case LOUVER -> buildEdgeBeams(outV, outF, p, dep, Math.max(bw, louverWidth), bd, sides, louverAngle, 0.0);
            case WOVEN -> buildEdgeBeams(outV, outF, p, dep, Math.max(0.1f, weaveWidth), bd, sides, 0.0, Math.max(0.0f, weaveAmp));
            case SHINGLE -> {
                for (int[] f : faces) {
                    if (f[0] >= n || f[1] >= n || f[2] >= n) continue;
                    addTriPlate(outV, outF,
                        p[f[0]], p[f[1]], p[f[2]],
                        nrm[f[0]], nrm[f[1]], nrm[f[2]],
                        Math.max(0.0f, shingleLift), bd);
                }
            }
            case HONEYCOMB -> buildEdgeBeams(outV, outF, p, dep, Math.max(0.05f, honeyWall), Math.max(0.1f, honeyDepth), sides, 0.0, 0.0);
            case SPIRAL -> buildEdgeBeams(outV, outF, p, dep, bw, bd, sides, 0.0, 0.0);
            default -> { }
        }
    }

    // ==================== 几何辅助 ====================

    private Point3d offsetPoint(Point3d q, Vec3 n, double off) {
        if (off == 0.0) return q;
        return new Point3d(q.x + n.x * off, q.y + n.y * off, q.z + n.z * off);
    }

    /** 让厚度方向绕杆轴倾斜 angleDeg（用于百叶）。 */
    private Vec3 tiltNormal(Vec3 n, Vec3 dir, double angleDeg) {
        Vec3 d = dir.length() > 1e-9 ? dir.normalize() : new Vec3(1, 0, 0);
        Vec3 nn = n.length() > 1e-9 ? n.normalize() : new Vec3(0, 1, 0);
        Vec3 side = d.cross(nn);
        if (side.length() < 1e-9) {
            side = d.cross(new Vec3(0, 0, 1));
            if (side.length() < 1e-9) side = d.cross(new Vec3(1, 0, 0));
        }
        side = side.normalize();
        double a = Math.toRadians(angleDeg);
        return new Vec3(nn.x * Math.cos(a) + side.x * Math.sin(a),
                        nn.y * Math.cos(a) + side.y * Math.sin(a),
                        nn.z * Math.cos(a) + side.z * Math.sin(a));
    }

    /** 网格双线性采样（gu/gv 为浮点网格坐标，自动 clamp）。 */
    private Point3d samplePoint(Point3d[] p, int w, int h, double gu, double gv) {
        double fu = Math.max(0.0, Math.min(w - 1.0, gu));
        double fv = Math.max(0.0, Math.min(h - 1.0, gv));
        int u0 = (int) Math.floor(fu), v0 = (int) Math.floor(fv);
        int u1 = Math.min(w - 1, u0 + 1), v1 = Math.min(h - 1, v0 + 1);
        double tu = fu - u0, tv = fv - v0;
        Point3d a = p[u0 * h + v0], b = p[u1 * h + v0], c = p[u1 * h + v1], d = p[u0 * h + v1];
        double x = lerp(lerp(a.x, b.x, tu), lerp(d.x, c.x, tu), tv);
        double y = lerp(lerp(a.y, b.y, tu), lerp(d.y, c.y, tu), tv);
        double z = lerp(lerp(a.z, b.z, tu), lerp(d.z, c.z, tu), tv);
        return new Point3d(x, y, z);
    }

    private double lerp(double a, double b, double t) { return a + (b - a) * t; }

    private Vec3 sampleNormal(Vec3[] n, int w, int h, double gu, double gv) {
        double fu = Math.max(0.0, Math.min(w - 1.0, gu));
        double fv = Math.max(0.0, Math.min(h - 1.0, gv));
        int u0 = (int) Math.floor(fu), v0 = (int) Math.floor(fv);
        int u1 = Math.min(w - 1, u0 + 1), v1 = Math.min(h - 1, v0 + 1);
        double tu = fu - u0, tv = fv - v0;
        Vec3 a = n[u0 * h + v0], b = n[u1 * h + v0], c = n[u1 * h + v1], d = n[u0 * h + v1];
        Vec3 x = a.scale(1 - tu).add(b.scale(tu));
        Vec3 y = d.scale(1 - tu).add(c.scale(tu));
        Vec3 r = x.scale(1 - tv).add(y.scale(tv));
        return r.length() > 1e-9 ? r.normalize() : new Vec3(0, 1, 0);
    }

    /** 整圈旋转面的 U 向环绕采样（经向接缝连续）。 */
    private Point3d samplePointWrapU(Point3d[] p, int w, int h, double gu, double gv) {
        double fu = gu - Math.floor(gu / w) * w; // [0,w)
        double fv = Math.max(0.0, Math.min(h - 1.0, gv));
        int u0 = (int) Math.floor(fu) % w;
        int u1 = (u0 + 1) % w;
        double tu = fu - Math.floor(fu);
        int v0 = (int) Math.floor(fv), v1 = Math.min(h - 1, v0 + 1);
        double tv = fv - v0;
        Point3d a = p[u0 * h + v0], b = p[u1 * h + v0], c = p[u1 * h + v1], d = p[u0 * h + v1];
        return new Point3d(
            lerp(lerp(a.x, b.x, tu), lerp(d.x, c.x, tu), tv),
            lerp(lerp(a.y, b.y, tu), lerp(d.y, c.y, tu), tv),
            lerp(lerp(a.z, b.z, tu), lerp(d.z, c.z, tu), tv));
    }

    private Vec3 sampleNormalWrapU(Vec3[] n, int w, int h, double gu, double gv) {
        double fu = gu - Math.floor(gu / w) * w;
        double fv = Math.max(0.0, Math.min(h - 1.0, gv));
        int u0 = (int) Math.floor(fu) % w;
        int u1 = (u0 + 1) % w;
        double tu = fu - Math.floor(fu);
        int v0 = (int) Math.floor(fv), v1 = Math.min(h - 1, v0 + 1);
        double tv = fv - v0;
        Vec3 a = n[u0 * h + v0], b = n[u1 * h + v0], c = n[u1 * h + v1], d = n[u0 * h + v1];
        Vec3 x = a.scale(1 - tu).add(b.scale(tu));
        Vec3 y = d.scale(1 - tu).add(c.scale(tu));
        Vec3 r = x.scale(1 - tv).add(y.scale(tv));
        return r.length() > 1e-9 ? r.normalize() : new Vec3(0, 1, 0);
    }

    private boolean revolutionWrapsU() {
        if (mode != ModellingTool.Mode.REVOLUTION) return false;
        double sweep = revEndAngle - revStartAngle;
        if (Math.abs(sweep) < 1e-6) sweep = 360.0;
        else {
            while (sweep < 0.0) sweep += 360.0;
            if (sweep > 360.0) sweep = 360.0;
        }
        return sweep >= 360.0 - 1e-6;
    }

    private double avgSeg(int w, int h, boolean alongU) {
        double sum = 0.0;
        int cnt = 0;
        if (alongU) {
            for (int u = 0; u + 1 < w; u++) {
                for (int v = 0; v < h; v++) {
                    int i = u * h + v;
                    Point3d a = styleGridPts[i], b = styleGridPts[i + h];
                    sum += Math.sqrt((a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y) + (a.z - b.z) * (a.z - b.z));
                    cnt++;
                }
            }
        } else {
            for (int u = 0; u < w; u++) {
                for (int v = 0; v + 1 < h; v++) {
                    int i = u * h + v;
                    Point3d a = styleGridPts[i], b = styleGridPts[i + 1];
                    sum += Math.sqrt((a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y) + (a.z - b.z) * (a.z - b.z));
                    cnt++;
                }
            }
        }
        return cnt > 0 ? sum / cnt : 0.0;
    }

    private List<int[]> uniqueEdges(List<int[]> faces, int n) {
        Set<Long> seen = new HashSet<>();
        List<int[]> edges = new ArrayList<>();
        if (faces == null) return edges;
        for (int[] f : faces) {
            for (int k = 0; k < 3; k++) {
                int a = f[k], b = f[(k + 1) % 3];
                if (a == b || a < 0 || b < 0 || a >= n || b >= n) continue;
                int lo = Math.min(a, b), hi = Math.max(a, b);
                long key = ((long) lo << 32) | (hi & 0xFFFFFFFFL);
                if (seen.add(key)) edges.add(new int[]{lo, hi});
            }
        }
        return edges;
    }

    /** 蜂窝边去重：按量化后的世界坐标保存唯一边，再映射回曲面采样。 */
    private void addUniqueEdge(List<double[]> edges, Set<String> seen, double[] a, double[] b,
                               int w, int h, double su, double sv, Point3d[] p,
                               List<Point3d> outV, List<int[]> outF,
                               float bw, float bd, int sides) {
        double ax = a[0], ay = a[1], bx = b[0], by = b[1];
        if (ax > bx || (ax == bx && ay > by)) { double t; t = ax; ax = bx; bx = t; t = ay; ay = by; by = t; }
        String key = String.format(Locale.ROOT, "%d,%d,%d,%d",
            Math.round(ax * 1000), Math.round(ay * 1000), Math.round(bx * 1000), Math.round(by * 1000));
        if (!seen.add(key)) return;
        double gua = ax / su, gva = ay / sv;
        double gub = bx / su, gvb = by / sv;
        Point3d pa = samplePoint(p, w, h, gua, gva);
        Point3d pb = samplePoint(p, w, h, gub, gvb);
        Vec3 na = sampleNormal(styleGridNormals, w, h, gua, gva);
        Vec3 nb = sampleNormal(styleGridNormals, w, h, gub, gvb);
        addBeam(outV, outF, pa, depthDir(na), pb, depthDir(nb), bw, bd, sides);
    }

    /** 四边形薄板：liftLower/liftUpper 分别作用在 v 的下/上两条边（鳞片翘起）。 */
    private void addQuadPlate(List<Point3d> outV, List<int[]> outF,
                              Point3d q0, Point3d q1, Point3d q2, Point3d q3,
                              Vec3 n0, Vec3 n1, Vec3 n2, Vec3 n3,
                              double liftLower, double liftUpper, double thick) {
        Point3d[] t = new Point3d[4];
        Vec3[] nn = {n0, n1, n2, n3};
        double[] lifts = {liftLower, liftLower, liftUpper, liftUpper};
        for (int k = 0; k < 4; k++) {
            Point3d q = switch (k) { case 0 -> q0; case 1 -> q1; case 2 -> q2; default -> q3; };
            t[k] = new Point3d(q.x + nn[k].x * lifts[k], q.y + nn[k].y * lifts[k], q.z + nn[k].z * lifts[k]);
        }
        int base = outV.size();
        for (int k = 0; k < 4; k++) outV.add(t[k]);
        for (int k = 0; k < 4; k++) outV.add(new Point3d(
            t[k].x - nn[k].x * thick, t[k].y - nn[k].y * thick, t[k].z - nn[k].z * thick));
        int a0 = base, a1 = base + 1, a2 = base + 2, a3 = base + 3;
        int b0 = base + 4, b1 = base + 5, b2 = base + 6, b3 = base + 7;
        outF.add(new int[]{a0, a1, a2});
        outF.add(new int[]{a0, a2, a3});
        outF.add(new int[]{b0, b2, b1});
        outF.add(new int[]{b0, b3, b2});
        int[][] sides = {{a0, a1, b1, b0}, {a1, a2, b2, b1}, {a2, a3, b3, b2}, {a3, a0, b0, b3}};
        for (int[] s : sides) {
            outF.add(new int[]{s[1], s[0], s[3]});
            outF.add(new int[]{s[1], s[3], s[2]});
        }
    }

    /** 三角薄板（非结构化曲面的鳞片近似）。 */
    private void addTriPlate(List<Point3d> outV, List<int[]> outF,
                             Point3d q0, Point3d q1, Point3d q2,
                             Vec3 n0, Vec3 n1, Vec3 n2,
                             double lift, double thick) {
        Point3d t0 = new Point3d(q0.x + n0.x * lift, q0.y + n0.y * lift, q0.z + n0.z * lift);
        Point3d t1 = new Point3d(q1.x + n1.x * lift, q1.y + n1.y * lift, q1.z + n1.z * lift);
        Point3d t2 = new Point3d(q2.x + n2.x * lift, q2.y + n2.y * lift, q2.z + n2.z * lift);
        int base = outV.size();
        outV.add(t0); outV.add(t1); outV.add(t2);
        outV.add(new Point3d(t0.x - n0.x * thick, t0.y - n0.y * thick, t0.z - n0.z * thick));
        outV.add(new Point3d(t1.x - n1.x * thick, t1.y - n1.y * thick, t1.z - n1.z * thick));
        outV.add(new Point3d(t2.x - n2.x * thick, t2.y - n2.y * thick, t2.z - n2.z * thick));
        outF.add(new int[]{base, base + 1, base + 2});
        outF.add(new int[]{base + 3, base + 5, base + 4});
        int[][] sides = {{0, 1}, {1, 2}, {2, 0}};
        for (int[] s : sides) {
            int a = base + s[0], b = base + s[1];
            int ba = base + 3 + s[0], bb = base + 3 + s[1];
            outF.add(new int[]{b, a, ba});
            outF.add(new int[]{b, ba, bb});
        }
    }

    private int styleStride(int w, int h, boolean alongU) {
        double sum = 0.0;
        int cnt = 0;
        if (alongU) {
            for (int u = 0; u + 1 < w; u++) {
                for (int v = 0; v < h; v++) {
                    int i = u * h + v;
                    Point3d a = styleGridPts[i], b = styleGridPts[i + h];
                    sum += Math.sqrt((a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y) + (a.z - b.z) * (a.z - b.z));
                    cnt++;
                }
            }
        } else {
            for (int u = 0; u < w; u++) {
                for (int v = 0; v + 1 < h; v++) {
                    int i = u * h + v;
                    Point3d a = styleGridPts[i], b = styleGridPts[i + 1];
                    sum += Math.sqrt((a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y) + (a.z - b.z) * (a.z - b.z));
                    cnt++;
                }
            }
        }
        double avg = cnt > 0 ? sum / cnt : 0.0;
        if (avg <= 1e-9) return 1;
        double target = alongU ? styleSpacingU : styleSpacingV;
        int stride = (int) Math.round(target / avg);
        return Math.max(1, stride);
    }

    private int[] styleIndices(int dim, int stride) {
        List<Integer> list = new ArrayList<>();
        for (int i = 0; i < dim; i += Math.max(1, stride)) list.add(i);
        if (list.isEmpty() || list.get(list.size() - 1) != dim - 1) {
            if (list.isEmpty() || list.get(list.size() - 1) != dim - 1) list.add(dim - 1);
        }
        int[] arr = new int[list.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = list.get(i);
        return arr;
    }

    /**
     * 沿线段生成一根杆件：sides=4 为矩形截面闭合盒（12 三角）；
     * sides>4 为多边形截面棱柱（两端扇形封口）。
     * 截面两轴：ey = 厚度方向在垂直杆轴平面的分量；ex = ey × ez（右手系 ex×ey=ez）。
     */
    private void addBeam(List<Point3d> outV, List<int[]> outF,
                         Point3d a, Vec3 depA, Point3d b, Vec3 depB,
                         float width, float depth, int sides) {
        Vec3 dir = new Vec3(b.x - a.x, b.y - a.y, b.z - a.z);
        double len = dir.length();
        if (len < 1e-9) return;
        Vec3 ez = dir.scale(1.0 / len);
        Vec3 dsum = depA.add(depB);
        if (dsum.length() < 1e-9) dsum = new Vec3(0, 1, 0);
        Vec3 ey = dsum.subtract(ez.scale(dsum.dot(ez)));
        if (ey.length() < 1e-9) {
            ey = ez.cross(new Vec3(1, 0, 0));
            if (ey.length() < 1e-9) ey = ez.cross(new Vec3(0, 0, 1));
        }
        ey = ey.normalize();
        Vec3 ex = ey.cross(ez).normalize();
        double hw = Math.max(0.01, width) * 0.5;
        double hd = Math.max(0.01, depth) * 0.5;
        int base = outV.size();

        if (sides <= 4) {
            int[][] c4 = {{-1, -1}, {1, -1}, {1, 1}, {-1, 1}};
            for (int e = 0; e < 2; e++) {
                Point3d c = (e == 0) ? a : b;
                for (int[] sc2 : c4) {
                    Vec3 off = ex.scale(sc2[0] * hw).add(ey.scale(sc2[1] * hd));
                    outV.add(new Point3d(c.x + off.x, c.y + off.y, c.z + off.z));
                }
            }
            int[][] tris = {
                {0, 3, 2}, {0, 2, 1},
                {4, 5, 6}, {4, 6, 7},
                {0, 1, 5}, {0, 5, 4},
                {2, 3, 7}, {2, 7, 6},
                {3, 0, 4}, {3, 4, 7},
                {1, 2, 6}, {1, 6, 5},
            };
            for (int[] t : tris) outF.add(new int[]{base + t[0], base + t[1], base + t[2]});
            return;
        }

        int s = Math.min(8, sides);
        for (int e = 0; e < 2; e++) {
            Point3d c = (e == 0) ? a : b;
            for (int k = 0; k < s; k++) {
                double th = 2.0 * Math.PI * k / s;
                Vec3 off = ex.scale(Math.cos(th) * hw).add(ey.scale(Math.sin(th) * hd));
                outV.add(new Point3d(c.x + off.x, c.y + off.y, c.z + off.z));
            }
        }
        int b0 = base, b1 = base + s;
        for (int k = 0; k < s; k++) {
            int k2 = (k + 1) % s;
            outF.add(new int[]{b0 + k, b0 + k2, b1 + k2});
            outF.add(new int[]{b0 + k, b1 + k2, b1 + k});
        }
        for (int k = 1; k + 1 < s; k++) {
            outF.add(new int[]{b1, b1 + k, b1 + k + 1});
            outF.add(new int[]{b0, b0 + k + 1, b0 + k});
        }
    }

    /** SOLID 模板的通用波纹调制：顶面点沿 waveDir 正弦位移（世界坐标投影 uv）。 */
    private void applySolidWave(List<Point3d> pts, List<int[]> faces, Vec3[] normals) {
        if (!styleWave || pts == null || pts.isEmpty()) return;
        int n = pts.size();
        Vec3[] nm = (normals != null && normals.length == n) ? normals : CurveMath.vertexNormals(pts, faces);
        double[] min = {Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE};
        double[] max = {-Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
        for (Point3d p : pts) {
            min[0] = Math.min(min[0], p.x); max[0] = Math.max(max[0], p.x);
            min[1] = Math.min(min[1], p.y); max[1] = Math.max(max[1], p.y);
            min[2] = Math.min(min[2], p.z); max[2] = Math.max(max[2], p.z);
        }
        double[] ext = {max[0] - min[0], max[1] - min[1], max[2] - min[2]};
        int ax = 0, ay = 1;
        if (ext[1] >= ext[ax] && ext[1] >= ext[2]) { ax = 1; ay = (ext[0] >= ext[2]) ? 0 : 2; }
        else if (ext[2] >= ext[0]) { ax = 2; ay = (ext[0] >= ext[1]) ? 0 : 1; }
        else { ay = (ext[1] >= ext[2]) ? 1 : 2; }
        for (int i = 0; i < n; i++) {
            Point3d p = pts.get(i);
            double[] cc = {p.x, p.y, p.z};
            double u = ext[ax] > 1e-9 ? (cc[ax] - min[ax]) / ext[ax] : 0.0;
            double v = ext[ay] > 1e-9 ? (cc[ay] - min[ay]) / ext[ay] : 0.0;
            double d = waveDisp(u, v);
            Vec3 wd = waveDir(nm[i]);
            pts.set(i, new Point3d(p.x + wd.x * d, p.y + wd.y * d, p.z + wd.z * d));
        }
    }
    private void buildThicknessMesh(List<Point3d> topVerts, List<int[]> topFaces) {
        if (styleActive()) {
            styleFromMesh(topVerts, topFaces, CurveMath.vertexNormals(topVerts, topFaces));
            return;
        }
        if (styleWave) applySolidWave(topVerts, topFaces, null);
        sheetVerts = topVerts.toArray(new Point3d[0]);
        sheetFaces = topFaces.toArray(new int[0][]);
        Vec3[] nml = null;
        if (thickenAlongNormal) {
            if (com.theorem.ide.TheoremConfig.isUnifiedNormals()) {
                nml = CurveMath.uniformNormals(topVerts, topFaces);
            } else {
                nml = CurveMath.vertexNormals(topVerts, topFaces);
            }
        }
        MeshBuilder.ThickMesh m = MeshBuilder.thicken(topVerts, topFaces, nml, thickness);
        cachedVertices = m.verts;
        cachedFaces = m.faces.toArray(new int[0][]);
    }

}
