package com.theorem.tools;

import java.util.*;
import net.minecraft.world.InteractionResult;

import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.tools.Tool;
import com.moulberry.axiom.tools.ToolManager;
import com.moulberry.axiom.world_modification.undo.AdditionalUndoOperation;

import com.github.quickhull3d.Point3d;

import com.theorem.tools.shared.ToolPresetWidget;
import com.theorem.tools.shared.VoxelizationHelper;
import com.theorem.tools.shared.WireframeUtils;
import com.theorem.i18n.I18n;
import com.theorem.ide.TheoremConfig;
import com.theorem.physics.PhysicsBinding;
import com.theorem.physics.PhysicsMath;
import com.theorem.physics.PhysicsScene;
import com.theorem.physics.PhysicsWorld;
import com.theorem.physics.RigidBodySpec;
import com.theorem.physics.ColliderParts;
import com.theorem.physics.CollisionVoxelizer;
import com.theorem.physics.MassProperties;

import com.theorem.ui.ImGuiSafe;
import imgui.moulberry92.ImGui;

import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

public class ShapeTool extends AbstractVoxelTool {

    public static final String[] SHAPE_NAMES = {
        "tool.shape.type_sphere","tool.shape.type_box","tool.shape.type_octahedron",
        "tool.shape.type_cylinder","tool.shape.type_supersphere","tool.shape.type_supercylinder",
        "tool.shape.type_capsule","tool.shape.type_tube","tool.shape.type_pyramid",
        "tool.shape.type_icosahedron",
        "tool.shape.type_ring","tool.shape.type_cone",
    };

    public static class ShapeData {
        int shapeMode;
        float radius = 4.0f, height = 6.0f, exponent = 2.0f;
        float innerRadius = 1.0f, capHeight = 1.0f, baseSize = 4.0f;
        int sides = 4, segments = 24;
        float ringMajorR = 4.0f, ringMinorR = 1.0f;
        int ringSegs = 32, ringTubeSegs = 16;
        float coneTopR = 0.5f, coneBottomR = 4.0f;
        float pitch, yaw, roll;
        float stretchX = 1.0f, stretchY = 1.0f, stretchZ = 1.0f;
        boolean splitAxes = false, hollow = false;
        int hollowThickness = 1;

        // 物理选项：初始/材质参数在开始或重置模拟时生成刚体；不影响网格几何。
        float mass = 1.0f;
        float restitution = 0.2f;
        float friction = 0.5f;
        float initialVelX, initialVelY, initialVelZ;
        float initialAngVelX, initialAngVelY, initialAngVelZ;
        boolean physicsFixed = false;

        ShapeData(int mode) { this.shapeMode = mode; }

        int hashParams() {
            int h = shapeMode;
            h = 31*h+Float.floatToIntBits(radius); h = 31*h+Float.floatToIntBits(height);
            h = 31*h+Float.floatToIntBits(exponent); h = 31*h+Float.floatToIntBits(innerRadius);
            h = 31*h+Float.floatToIntBits(capHeight); h = 31*h+Float.floatToIntBits(baseSize);
            h = 31*h+sides; h = 31*h+segments;
            h = 31*h+Float.floatToIntBits(ringMajorR); h = 31*h+Float.floatToIntBits(ringMinorR);
            h = 31*h+ringSegs; h = 31*h+ringTubeSegs;
            h = 31*h+Float.floatToIntBits(coneTopR); h = 31*h+Float.floatToIntBits(coneBottomR);
            h = 31*h+Float.floatToIntBits(pitch); h = 31*h+Float.floatToIntBits(yaw);
            h = 31*h+Float.floatToIntBits(roll);
            h = 31*h+Float.floatToIntBits(stretchX); h = 31*h+Float.floatToIntBits(stretchY);
            h = 31*h+Float.floatToIntBits(stretchZ);
            h = 31*h+(splitAxes?1:0); h = 31*h+(hollow?1:0); h = 31*h+hollowThickness;
            return h;
        }

        /** 深拷贝，包含物理选项；撤销快照与物理刚体生成共用。 */
        ShapeData copy() {
            ShapeData c = new ShapeData(shapeMode);
            c.radius = radius; c.height = height; c.exponent = exponent;
            c.innerRadius = innerRadius; c.capHeight = capHeight; c.baseSize = baseSize;
            c.sides = sides; c.segments = segments;
            c.ringMajorR = ringMajorR; c.ringMinorR = ringMinorR;
            c.ringSegs = ringSegs; c.ringTubeSegs = ringTubeSegs;
            c.coneTopR = coneTopR; c.coneBottomR = coneBottomR;
            c.pitch = pitch; c.yaw = yaw; c.roll = roll;
            c.stretchX = stretchX; c.stretchY = stretchY; c.stretchZ = stretchZ;
            c.splitAxes = splitAxes; c.hollow = hollow; c.hollowThickness = hollowThickness;
            c.mass = mass; c.restitution = restitution; c.friction = friction;
            c.initialVelX = initialVelX; c.initialVelY = initialVelY; c.initialVelZ = initialVelZ;
            c.initialAngVelX = initialAngVelX; c.initialAngVelY = initialAngVelY;
            c.initialAngVelZ = initialAngVelZ;
            c.physicsFixed = physicsFixed;
            return c;
        }
    }

    private static class MeshResult { final Point3d[] vertices; final int[][] faces; MeshResult(Point3d[] v, int[][] f) { vertices = v; faces = f; } }

    private final List<ShapeData> shapes = new ArrayList<>();

    public ShapeTool(char iconChar) { super(iconChar); }
    private int[] shapeVertexCounts;
    private Point3d[] cachedHollowVertices; private int[][] cachedHollowFaces;

    private int selectedIndex = -1;

    // ---- 刚体物理控制页状态（不参与形状网格哈希，也不持久化） ----
    private boolean physicsPageOpen = false;
    private PhysicsScene physicsScene = null;
    private String physicsError = null;
    private String physicsNotice = null;
    private final float[] physicsAcceleration = {0.0f, -9.81f, 0.0f};
    private float physicsLinearDamping = 0.05f;
    private float physicsAngularDamping = 0.1f;
    private float physicsWorldFriction = 0.8f;
    private float physicsWorldRestitution = 0.0f;
    private static final float[][] PHYSICS_COLORS = {
        {0.20f, 0.85f, 1.00f}, {1.00f, 0.60f, 0.20f}, {0.35f, 0.95f, 0.45f},
        {1.00f, 0.35f, 0.75f}, {1.00f, 0.90f, 0.30f}, {0.40f, 0.55f, 1.00f},
        {1.00f, 0.35f, 0.35f}, {0.65f, 1.00f, 0.35f}, {0.20f, 0.95f, 0.75f},
        {1.00f, 0.55f, 0.75f}, {0.70f, 0.50f, 1.00f}, {1.00f, 0.78f, 0.35f}
    };

    private final ToolPresetWidget presetWidget = new ToolPresetWidget("shape",
        tag -> { loadSettings(tag); },
        () -> { CompoundTag tag = new CompoundTag(); writeSettings(tag); return tag; });

    @Override public String name() { return I18n.get("tool.shape.name"); }
    @Override public void writeSettings(CompoundTag tag) {
        writeCommonSettings(tag);
    }
    @Override public void loadSettings(CompoundTag tag) {
        loadCommonSettings(tag);
    }
    private void syncGizmoList() { if (selectedIndex >= shapes.size()) selectedIndex = shapes.size() - 1; }

    /**
     * 撤销/重做之后把 shapes 的数量对齐到控制点数量。
     *
     * <p>撤销一步 {@code AddGizmo} 数量减一、撤销 {@code MoveGizmo} 数量不变 —— 所以不能
     * 拿"size 有没有变"当成功判据，只能按数量对齐：两种历史都能正确处理，也不会越界。
     *
     * <p>撤销"删除"或重做"新增"时补出来的是默认形状：Axiom 的 gizmo 历史只存位置、
     * 不存 ShapeData，这是既有局限（原实现同样补的是 {@code new ShapeData(0)}）。
     */
    private void syncShapesToGizmos() {
        int n = gizmoList.getGizmos().size();
        while (shapes.size() > n) shapes.remove(shapes.size() - 1);
        while (shapes.size() < n) shapes.add(new ShapeData(0));
        if (selectedIndex >= shapes.size()) selectedIndex = shapes.size() - 1;
    }

    /** 控制点改动后的统一收尾：除基类缓存外，形状工具另有几份与形状列表绑定的缓存。 */
    @Override
    protected void onGizmosChanged() {
        super.onGizmosChanged();
        shapeVertexCounts = null;
        cachedHollowVertices = null;
        cachedHollowFaces = null;
        lastPartitionHash = Integer.MIN_VALUE;
        lastPartitionSelection = Integer.MIN_VALUE;
        cachedHollowEdges = null;
        lastHollowEdgeHash = Integer.MIN_VALUE;
    }
    private boolean needsStretch(ShapeData sd) { return sd.stretchX != 1.0f || sd.stretchY != 1.0f || sd.stretchZ != 1.0f; }

    @Override
    public void render(AxiomWorldRenderContext ctx) {
        if (physicsPageOpen) {
            if (physicsScene != null) {
                physicsScene.advance(Minecraft.getInstance().level);
                renderPhysicsBodies(ctx);
            } else {
                // 控制页已打开但尚未开始模拟：只显示形状线框，不显示可拖拽 gizmo，
                // 与“物理页内不编辑形状”的语义一致。
                gizmoList.updateGizmos(ctx);
                drawWireframe(ctx);
            }
            return;
        }
        gizmoList.updateGizmos(ctx); gizmoList.renderGizmos(ctx); drawWireframe(ctx);
        var hit = Tool.raycastBlock(); if (hit != null) Tool.renderRaycastOverlay(ctx, hit);
    }

    private void renderPhysicsBodies(AxiomWorldRenderContext ctx) {
        if (physicsScene == null) return;
        float alpha = physicsScene.getInterpolationAlpha();
        float lineWidth = TheoremConfig.getWireframeLineWidth();
        for (int i = 0; i < physicsScene.getBodyCount(); i++) {
            RigidBodySpec spec = physicsScene.getSpec(i);
            Point3d[] verts = physicsScene.transformedVertices(i, alpha);
            // 休眠刚体调暗，便于观察哪些物体已稳定。
            float shade = physicsScene.isSleeping(i) ? 0.55f : 1.0f;
            float r = spec.color[0] * shade;
            float g = spec.color[1] * shade;
            float b = spec.color[2] * shade;
            if (physicsScene.isStatic(i)) {
                // 固定（静态）刚体混入冷灰色，和活动/休眠刚体区分。
                r = 0.35f * r + 0.65f * 0.68f;
                g = 0.35f * g + 0.65f * 0.74f;
                b = 0.35f * b + 0.65f * 0.84f;
            }
            WireframeUtils.renderThickEdges(ctx, verts, spec.edges,
                r, g, b, r, g, b, 0.88f, lineWidth);
        }
    }

    private static Set<Long> extractAllEdges(int[][] faces) {
        Set<Long> edges = new HashSet<>();
        for (int[] f : faces) {
            for (int i = 0; i < f.length; i++)
                for (int j = i + 1; j < f.length; j++)
                    edges.add(edgeKey(f[i], f[j]));
        }
        return edges;
    }

    private static Set<Long> extractPerimeterEdges(int[][] faces) {
        Set<Long> edges = new HashSet<>();
        for (int[] f : faces) {
            for (int i = 0; i < f.length; i++) {
                int a = f[i], b = f[(i + 1) % f.length];
                edges.add(edgeKey(a, b));
            }
        }
        return edges;
    }

    private static long edgeKey(int a, int b) {
        return a < b ? ((long)a << 32) | (b & 0xFFFFFFFFL) : ((long)b << 32) | (a & 0xFFFFFFFFL);
    }

    private void renderEdges(AxiomWorldRenderContext ctx, Point3d[] vertices, int[][] faces, float r, float g, float b, boolean simplify) {
        if (vertices == null || faces == null) return;
        Set<Long> edges = simplify ? extractPerimeterEdges(faces) : extractAllEdges(faces);
        float lw = TheoremConfig.getWireframeLineWidth();
        WireframeUtils.renderThickEdges(ctx, vertices, edges, r, g, b, r, g, b, 0.35f, lw);
    }

    private void drawWireframe(AxiomWorldRenderContext ctx) {
        computeMesh();
        if (cachedVertices == null || cachedFaces == null) return;
        if (shapes.isEmpty() || shapeVertexCounts == null) return;

        boolean simplify = TheoremConfig.isSimplifyWireframe();
        Set<Long> allEdges = simplify ? cachedPerimeterEdges() : allPairsEdges();
        if (allEdges == null) return;

        // 选中/未选中分区只在（网格, 选中项, 简化开关）变化时重算；旧实现每帧 clear+逐边装箱重建。
        if (lastPartitionHash != lastGizmoHash || lastPartitionSelection != selectedIndex
                || lastPartitionSimplify != simplify) {
            lastPartitionHash = lastGizmoHash;
            lastPartitionSelection = selectedIndex;
            lastPartitionSimplify = simplify;
            Map<Integer, Integer> vertToShape = cachedVertToShape();
            cachedSelEdges.clear();
            cachedUnsEdges.clear();
            for (long edge : allEdges) {
                int a = (int)(edge >>> 32), b = (int)(edge & 0xFFFFFFFFL);
                boolean hasSel = (vertToShape.getOrDefault(a, -1) == selectedIndex
                               || vertToShape.getOrDefault(b, -1) == selectedIndex);
                if (hasSel) cachedSelEdges.add(edge); else cachedUnsEdges.add(edge);
            }
        }

        float lw = TheoremConfig.getWireframeLineWidth();
        float ar = TheoremConfig.getWireColorR(), ag = TheoremConfig.getWireColorG(), ab = TheoremConfig.getWireColorB();
        float ir = TheoremConfig.getWireInactiveR(), ig = TheoremConfig.getWireInactiveG(), ib = TheoremConfig.getWireInactiveB();

        WireframeUtils.renderThickEdges(ctx, cachedVertices, cachedSelEdges, ar, ag, ab, ar, ag, ab, 0.35f, lw);
        WireframeUtils.renderThickEdges(ctx, cachedVertices, cachedUnsEdges, ir, ig, ib, ir, ig, ib, 0.35f, lw);

        // hollow 网格全局只有一份：有任意 hollow 形状就画一次（旧实现按 hollow 形状数量重复画 k 次）。
        boolean anyHollow = false;
        for (var sd : shapes) {
            if (sd.hollow) { anyHollow = true; break; }
        }
        if (anyHollow && cachedHollowVertices != null && cachedHollowFaces != null) {
            Set<Long> hollowEdges = hollowEdges(simplify);
            if (hollowEdges != null && !hollowEdges.isEmpty()) {
                WireframeUtils.renderThickEdges(ctx, cachedHollowVertices, hollowEdges,
                    0.6f, 0.6f, 0.6f, 0.6f, 0.6f, 0.6f, 0.35f, lw);
            }
        }
    }

    private Set<Long> cachedPerimeterEdges;
    private int lastPerimeterStamp;
    private boolean lastSimplify;
    private final Set<Long> cachedSelEdges = new HashSet<>();
    private final Set<Long> cachedUnsEdges = new HashSet<>();
    private Map<Integer, Integer> cachedVertToShape;
    private int lastVertToShapeStamp;

    /** 选中/未选中边集分区缓存 key：网格 + 选中下标 + 简化开关。 */
    private int lastPartitionHash = Integer.MIN_VALUE;
    private int lastPartitionSelection = Integer.MIN_VALUE;
    private boolean lastPartitionSimplify;
    /** hollow 边集缓存（hollow 网格全局只有一份，不应每帧重算、更不应按 hollow 数量重复画）。 */
    private Set<Long> cachedHollowEdges;
    private int lastHollowEdgeHash = Integer.MIN_VALUE;
    private boolean lastHollowSimplify;

    private Set<Long> cachedPerimeterEdges() {
        boolean simplify = TheoremConfig.isSimplifyWireframe();
        if (cachedPerimeterEdges == null || lastPerimeterStamp != lastGizmoHash || lastSimplify != simplify) {
            cachedPerimeterEdges = extractPerimeterEdges(cachedFaces);
            lastPerimeterStamp = lastGizmoHash;
            lastSimplify = simplify;
        }
        return cachedPerimeterEdges;
    }

    private Map<Integer, Integer> cachedVertToShape() {
        if (cachedVertToShape == null || lastVertToShapeStamp != lastGizmoHash) {
            Map<Integer, Integer> map = new HashMap<>();
            int vidx = 0;
            for (int i = 0; i < shapes.size(); i++) {
                int count = shapeVertexCounts[i];
                for (int v = 0; v < count; v++) map.put(vidx + v, i);
                vidx += count;
            }
            cachedVertToShape = map;
            lastVertToShapeStamp = lastGizmoHash;
        }
        return cachedVertToShape;
    }

    /** hollow 边集按（网格, 简化开关）缓存，避免每帧重新 extract。 */
    private Set<Long> hollowEdges(boolean simplify) {
        if (cachedHollowEdges == null || lastHollowEdgeHash != lastGizmoHash || lastHollowSimplify != simplify) {
            cachedHollowEdges = simplify ? extractPerimeterEdges(cachedHollowFaces) : extractAllEdges(cachedHollowFaces);
            lastHollowEdgeHash = lastGizmoHash;
            lastHollowSimplify = simplify;
        }
        return cachedHollowEdges;
    }

    private Vec3 getGizmoCenter(int idx) {
        var gizmos = gizmoList.getGizmos();
        if (idx >= gizmos.size()) return Vec3.ZERO;
        return ((com.moulberry.axiom.gizmo.Gizmo) gizmos.get(idx)).getInterpPosition();
    }

    private MeshResult computeSingleShape(ShapeData sd, Vec3 center) {
        double cx = center.x, cy = center.y, cz = center.z;
        MeshResult mr = switch (sd.shapeMode) {
            case 0 -> computeSphere(sd, cx, cy, cz);
            case 1 -> computeBox(sd, cx, cy, cz);
            case 2 -> computeOctahedron(sd, cx, cy, cz);
            case 3 -> computeCylinder(sd, cx, cy, cz);
            case 4 -> computeSupersphere(sd, cx, cy, cz);
            case 5 -> computeSupercylinder(sd, cx, cy, cz);
            case 6 -> computeCapsule(sd, cx, cy, cz);
            case 7 -> computeTube(sd, cx, cy, cz);
            case 8 -> computePyramid(sd, cx, cy, cz);
            case 9 -> computeIcosahedron(sd, cx, cy, cz);
            case 10 -> computeRing(sd, cx, cy, cz);
            case 11 -> computeCone(sd, cx, cy, cz);
            default -> null;
        };
        if (mr != null && needsStretch(sd)) {
            for (var v : mr.vertices) {
                v.x = cx + (v.x - cx) * sd.stretchX;
                v.y = cy + (v.y - cy) * sd.stretchY;
                v.z = cz + (v.z - cz) * sd.stretchZ;
            }
        }
        return mr;
    }

    private void computeMesh() {
        syncGizmoList();
        int hash = gizmoHash();
        if (hash == lastGizmoHash && cachedFaces != null) return;
        // 拖动 / gizmo 插值 / 拖参数滑块时 hash 每帧变化：限频重建，避免所有形状每帧全量重算
        if (!meshThrottle.allow()) return;
        lastGizmoHash = hash;
        cachedHollowVertices = null; cachedHollowFaces = null;
        if (shapes.isEmpty()) { cachedFaces=null; cachedVertices=null; shapeVertexCounts=null; return; }

        List<Point3d> allVerts = new ArrayList<>();
        List<int[]> allFaces = new ArrayList<>();
        List<Point3d> hollowVerts = new ArrayList<>();
        List<int[]> hollowFaces = new ArrayList<>();
        shapeVertexCounts = new int[shapes.size()];

        for (int i = 0; i < shapes.size(); i++) {
            int baseIdx = allVerts.size();
            var sd = shapes.get(i);
            var center = getGizmoCenter(i);
            var mr = computeSingleShape(sd, center);
            if (mr != null) {
                for (var v : mr.vertices) allVerts.add(v);
                shapeVertexCounts[i] = mr.vertices.length;
                for (var f : mr.faces) {
                    int[] of = new int[f.length];
                    for (int j = 0; j < f.length; j++) of[j] = f[j] + baseIdx;
                    allFaces.add(of);
                }

                if (sd.hollow) {
                    int hBase = hollowVerts.size();
                    MeshResult inner = computeHollowInner(mr, (float)center.x, (float)center.y, (float)center.z, sd.hollowThickness);
                    if (inner != null) {
                        for (var v : inner.vertices) hollowVerts.add(v);
                        for (var f : inner.faces) {
                            int[] of = new int[f.length];
                            for (int j = 0; j < f.length; j++) of[j] = f[j] + hBase;
                            hollowFaces.add(of);
                        }
                        int mBase = allVerts.size();
                        for (var v : inner.vertices) allVerts.add(v);
                        for (var f : inner.faces) {
                            int[] of = new int[f.length];
                            for (int j = f.length - 1; j >= 0; j--) of[f.length-1-j] = f[j] + mBase;
                            allFaces.add(of);
                        }
                    }
                }
            } else { shapeVertexCounts[i] = 0; }
        }
        cachedVertices = allVerts.toArray(new Point3d[0]);
        cachedFaces = allFaces.toArray(new int[0][]);
        if (!hollowVerts.isEmpty()) { cachedHollowVertices = hollowVerts.toArray(new Point3d[0]); cachedHollowFaces = hollowFaces.toArray(new int[0][]); }
    }

    private MeshResult computeHollowInner(MeshResult outer, float cx, float cy, float cz, int thickness) {
        Point3d[] oV = outer.vertices; int[][] oF = outer.faces;
        Vec3 centroid = new Vec3(cx, cy, cz);
        Map<String, Integer> weldMap = new HashMap<>();
        List<Point3d> iVerts = new ArrayList<>();
        List<int[]> iFaces = new ArrayList<>();
        for (int[] f : oF) {
            int[] innerFace = new int[f.length];
            for (int k = 0; k < f.length; k++) {
                int vi = f[k]; Point3d p = oV[vi];
                Vec3 dir = new Vec3(centroid.x - p.x, centroid.y - p.y, centroid.z - p.z);
                double len = dir.length();
                if (len > 1e-10) dir = dir.scale(1.0 / len);
                Point3d ip = new Point3d(p.x + dir.x * thickness, p.y + dir.y * thickness, p.z + dir.z * thickness);
                String key = String.format("%.4f,%.4f,%.4f", ip.x, ip.y, ip.z);
                Integer existing = weldMap.get(key);
                if (existing != null) { innerFace[k] = existing; }
                else { int idx = iVerts.size(); iVerts.add(ip); weldMap.put(key, idx); innerFace[k] = idx; }
            }
            iFaces.add(innerFace);
        }
        if (iVerts.isEmpty()) return null;
        return new MeshResult(iVerts.toArray(new Point3d[0]), iFaces.toArray(new int[0][]));
    }

    private void rotatePoint(ShapeData sd, Point3d p) {
        if (sd.yaw == 0f && sd.pitch == 0f && sd.roll == 0f) return;
        double cosY=Math.cos(Math.toRadians(sd.yaw)), sinY=Math.sin(Math.toRadians(sd.yaw));
        double x1=p.x*cosY-p.z*sinY, y1=p.y, z1=p.x*sinY+p.z*cosY;
        double cosP=Math.cos(Math.toRadians(sd.pitch)), sinP=Math.sin(Math.toRadians(sd.pitch));
        double x2=x1, y2=y1*cosP-z1*sinP, z2=y1*sinP+z1*cosP;
        double cosR=Math.cos(Math.toRadians(sd.roll)), sinR=Math.sin(Math.toRadians(sd.roll));
        p.x=x2*cosR-y2*sinR; p.y=x2*sinR+y2*cosR; p.z=z2;
    }

    private MeshResult computeSphere(ShapeData sd, double cx, double cy, double cz) {
        int segs = Math.max(sd.segments, 4);
        int stacks = segs, slices = segs;
        double r = Math.max(sd.radius, 0.5);
        int nv = 2 + (stacks+1)*slices;
        Point3d[] vs = new Point3d[nv];
        Point3d tp = new Point3d(0, r, 0); rotatePoint(sd, tp); vs[0] = new Point3d(cx+tp.x, cy+tp.y, cz+tp.z);
        Point3d bp = new Point3d(0, -r, 0); rotatePoint(sd, bp); vs[1] = new Point3d(cx+bp.x, cy+bp.y, cz+bp.z);
        int vi = 2;
        for (int si = 0; si <= stacks; si++) {
            double phi = Math.PI * (si+1)/(stacks+1);
            double sy = Math.cos(phi)*r, sr = Math.sin(phi)*r;
            for (int ti = 0; ti < slices; ti++) {
                double th = ti*Math.PI*2/slices;
                Point3d pt = new Point3d(Math.cos(th)*sr, sy, Math.sin(th)*sr);
                rotatePoint(sd, pt); vs[vi++] = new Point3d(cx+pt.x, cy+pt.y, cz+pt.z);
            }
        }
        List<int[]> fs = new ArrayList<>();
        // 顶盖须与侧面同向朝外（此前顺序朝内，会让球/超球的体积质心系统性偏移）。
        for (int ti = 0; ti < slices; ti++) { int nt = (ti+1)%slices; fs.add(new int[]{0,2+nt,2+ti}); }
        for (int ti = 0; ti < slices; ti++) { int nt = (ti+1)%slices; fs.add(new int[]{1,2+stacks*slices+nt,2+stacks*slices+ti}); }
        for (int si = 0; si < stacks; si++) {
            for (int ti = 0; ti < slices; ti++) {
                int nt = (ti+1)%slices;
                int a=2+si*slices+ti, b=2+si*slices+nt, c=2+(si+1)*slices+ti, d=2+(si+1)*slices+nt;
                fs.add(new int[]{a,b,d,c});
            }
        }
        return new MeshResult(vs, fs.toArray(new int[0][]));
    }

    private MeshResult computeBox(ShapeData sd, double cx, double cy, double cz) {
        Point3d[] vs = new Point3d[8];
        int[] ix={0,1,1,0,0,1,1,0}, iy={0,0,1,1,0,0,1,1}, iz={0,0,0,0,1,1,1,1};
        for (int i=0;i<8;i++) {
            Point3d pt = new Point3d((ix[i]-0.5)*2, (iy[i]-0.5)*2, (iz[i]-0.5)*2);
            rotatePoint(sd,pt);
            vs[i]=new Point3d(cx+pt.x, cy+pt.y, cz+pt.z);
        }
        int[][] qs = {{0,1,2,3},{4,7,6,5},{0,4,5,1},{3,2,6,7},{0,3,7,4},{1,5,6,2}};
        return new MeshResult(vs, qs);
    }

    private MeshResult computeOctahedron(ShapeData sd, double cx, double cy, double cz) {
        Point3d[] base = { new Point3d(0,1,0),new Point3d(0,-1,0), new Point3d(1,0,0),new Point3d(-1,0,0), new Point3d(0,0,1),new Point3d(0,0,-1) };
        Point3d[] vs = new Point3d[6];
        for (int i=0;i<6;i++) { Point3d pt = base[i]; rotatePoint(sd,pt); vs[i]=new Point3d(cx+pt.x, cy+pt.y, cz+pt.z); }
        int[][] tri = {{0,2,4},{0,4,3},{0,3,5},{0,5,2},{1,4,2},{1,3,4},{1,5,3},{1,2,5}};
        return new MeshResult(vs, tri);
    }

    private MeshResult computeCylinder(ShapeData sd, double cx, double cy, double cz) {
        int segs=Math.max(sd.segments,4); double r=Math.max(sd.radius,0.5), h=sd.height, hh=h/2;
        Point3d[] vs = new Point3d[segs*2+2];
        Point3d tc = new Point3d(0,hh,0); rotatePoint(sd,tc); vs[0]=new Point3d(cx+tc.x, cy+tc.y, cz+tc.z);
        Point3d bc = new Point3d(0,-hh,0); rotatePoint(sd,bc); vs[1]=new Point3d(cx+bc.x, cy+bc.y, cz+bc.z);
        for (int i=0;i<segs;i++) { double a=i*Math.PI*2/segs;
            Point3d t=new Point3d(Math.cos(a)*r,hh,Math.sin(a)*r); rotatePoint(sd,t); vs[2+i]=new Point3d(cx+t.x,cy+t.y,cz+t.z);
            Point3d b=new Point3d(Math.cos(a)*r,-hh,Math.sin(a)*r); rotatePoint(sd,b); vs[2+segs+i]=new Point3d(cx+b.x,cy+b.y,cz+b.z);
        }
        List<int[]> fs = new ArrayList<>();
        for (int i=0;i<segs;i++) { int n=(i+1)%segs; fs.add(new int[]{0,2+n,2+i}); fs.add(new int[]{1,2+segs+i,2+segs+n}); fs.add(new int[]{2+i,2+n,2+segs+n,2+segs+i}); }
        return new MeshResult(vs, fs.toArray(new int[0][]));
    }

    private static double sphPow(double v, double e) { return Math.pow(Math.abs(v), e); }

    private MeshResult computeSupersphere(ShapeData sd, double cx, double cy, double cz) {
        int segs=Math.max(sd.segments,4); double r=Math.max(sd.radius,0.5), e=Math.max(sd.exponent,0.1f);
        int stacks=segs,slices=segs;
        Point3d[] vs = new Point3d[2+(stacks+1)*slices];
        Point3d tp=new Point3d(0,r,0); rotatePoint(sd,tp); vs[0]=new Point3d(cx+tp.x,cy+tp.y,cz+tp.z);
        Point3d bp=new Point3d(0,-r,0); rotatePoint(sd,bp); vs[1]=new Point3d(cx+bp.x,cy+bp.y,cz+bp.z);
        int vi=2;
        for(int si=0;si<=stacks;si++){double phi=Math.PI*(si+1)/(stacks+1);double sy=sphPow(Math.cos(phi),e)*r*Math.signum(Math.cos(phi)),sr=sphPow(Math.sin(phi),e)*r;
        for(int ti=0;ti<slices;ti++){double th=ti*Math.PI*2/slices;double sx=sphPow(Math.cos(th),e)*sr,sz=sphPow(Math.sin(th),e)*sr;
        Point3d pt=new Point3d(sx*Math.signum(Math.cos(th)),sy,sz*Math.signum(Math.sin(th)));rotatePoint(sd,pt);vs[vi++]=new Point3d(cx+pt.x,cy+pt.y,cz+pt.z);}}
        List<int[]> fs=new ArrayList<>();
        // 顶盖朝外（与 computeSphere 的修正一致）。
        for(int ti=0;ti<slices;ti++){int nt=(ti+1)%slices;fs.add(new int[]{0,2+nt,2+ti});}
        for(int ti=0;ti<slices;ti++){int nt=(ti+1)%slices;fs.add(new int[]{1,2+stacks*slices+nt,2+stacks*slices+ti});}
        for(int si=0;si<stacks;si++)for(int ti=0;ti<slices;ti++){int nt=(ti+1)%slices;int a=2+si*slices+ti,b=2+si*slices+nt,c=2+(si+1)*slices+ti,d=2+(si+1)*slices+nt;fs.add(new int[]{a,b,d,c});}
        return new MeshResult(vs,fs.toArray(new int[0][]));
    }

    private MeshResult computeSupercylinder(ShapeData sd, double cx, double cy, double cz) {
        int segs=Math.max(sd.segments,4); double r=Math.max(sd.radius,0.5),h=sd.height,e=Math.max(sd.exponent,0.1f),hh=h/2;
        Point3d[] vs=new Point3d[segs*2+2];
        Point3d tc=new Point3d(0,hh,0); rotatePoint(sd,tc); vs[0]=new Point3d(cx+tc.x,cy+tc.y,cz+tc.z);
        Point3d bc=new Point3d(0,-hh,0); rotatePoint(sd,bc); vs[1]=new Point3d(cx+bc.x,cy+bc.y,cz+bc.z);
        for(int i=0;i<segs;i++){double th=i*Math.PI*2/segs;double sx=sphPow(Math.cos(th),e)*r*Math.signum(Math.cos(th)),sz=sphPow(Math.sin(th),e)*r*Math.signum(Math.sin(th));
        Point3d tp=new Point3d(sx,hh,sz); rotatePoint(sd,tp); vs[2+i]=new Point3d(cx+tp.x,cy+tp.y,cz+tp.z);
        Point3d bp=new Point3d(sx,-hh,sz); rotatePoint(sd,bp); vs[2+segs+i]=new Point3d(cx+bp.x,cy+bp.y,cz+bp.z);}
        List<int[]> fs=new ArrayList<>();
        for(int i=0;i<segs;i++){int n=(i+1)%segs;fs.add(new int[]{0,2+n,2+i});fs.add(new int[]{1,2+segs+i,2+segs+n});fs.add(new int[]{2+i,2+n,2+segs+n,2+segs+i});}
        return new MeshResult(vs,fs.toArray(new int[0][]));
    }

    private MeshResult computeCapsule(ShapeData sd, double cx, double cy, double cz) {
        int segs=Math.max(sd.segments,4); double r=Math.max(sd.radius,0.5),h=Math.max(sd.height,0.1f),hh=h/2;
        int hemiSegs=Math.max(segs/2,2);
        List<Point3d> vl=new ArrayList<>(); List<int[]> fs=new ArrayList<>();

        Point3d ta=new Point3d(0,hh+r,0); rotatePoint(sd,ta); int topApex=vl.size(); vl.add(new Point3d(cx+ta.x,cy+ta.y,cz+ta.z));
        for(int si=1;si<=hemiSegs;si++){double phi=si*Math.PI/2/hemiSegs;double ry=Math.sin(phi)*r,yOff=Math.cos(phi)*r;for(int ti=0;ti<segs;ti++){double th=ti*Math.PI*2/segs;Point3d p=new Point3d(Math.cos(th)*ry,hh+yOff,Math.sin(th)*ry);rotatePoint(sd,p);vl.add(new Point3d(cx+p.x,cy+p.y,cz+p.z));}}
        for(int si=hemiSegs;si>=1;si--){double phi=si*Math.PI/2/hemiSegs;double ry=Math.sin(phi)*r,yOff=Math.cos(phi)*r;for(int ti=0;ti<segs;ti++){double th=ti*Math.PI*2/segs;Point3d p=new Point3d(Math.cos(th)*ry,-hh-yOff,Math.sin(th)*ry);rotatePoint(sd,p);vl.add(new Point3d(cx+p.x,cy+p.y,cz+p.z));}}
        Point3d ba=new Point3d(0,-hh-r,0); rotatePoint(sd,ba); int botApex=vl.size(); vl.add(new Point3d(cx+ba.x,cy+ba.y,cz+ba.z));

        // 胶囊两端球冠的绕序朝外（此前朝内，体积偏小；质心因对称未偏）。
        int topRing0=topApex+1; for(int ti=0;ti<segs;ti++){int nt=(ti+1)%segs;fs.add(new int[]{topApex,topRing0+nt,topRing0+ti});}
        int ringCount=hemiSegs*2; for(int ri=0;ri<ringCount-1;ri++){int ra=topRing0+ri*segs,rb=ra+segs;for(int ti=0;ti<segs;ti++){int nt=(ti+1)%segs;fs.add(new int[]{ra+ti,ra+nt,rb+nt,rb+ti});}}
        int botRing0=topRing0+(ringCount-1)*segs; for(int ti=0;ti<segs;ti++){int nt=(ti+1)%segs;fs.add(new int[]{botApex,botRing0+ti,botRing0+nt});}
        return new MeshResult(vl.toArray(new Point3d[0]),fs.toArray(new int[0][]));
    }

    private MeshResult computeTube(ShapeData sd, double cx, double cy, double cz) {
        int segs=Math.max(sd.segments,4); double or=Math.max(sd.radius,0.5),ir=Math.max(sd.innerRadius,0.1);
        if(ir>=or)ir=or*0.3;double h=sd.height,hh=h/2;
        Point3d[] vs=new Point3d[segs*4];
        for(int i=0;i<segs;i++){double th=i*Math.PI*2/segs;double cox=Math.cos(th)*or,coz=Math.sin(th)*or;double cix=Math.cos(th)*ir,ciz=Math.sin(th)*ir;
            Point3d ot=new Point3d(cox,hh,coz);rotatePoint(sd,ot);vs[i*4]=new Point3d(cx+ot.x,cy+ot.y,cz+ot.z);
            Point3d ob=new Point3d(cox,-hh,coz);rotatePoint(sd,ob);vs[i*4+1]=new Point3d(cx+ob.x,cy+ob.y,cz+ob.z);
            Point3d it=new Point3d(cix,hh,ciz);rotatePoint(sd,it);vs[i*4+2]=new Point3d(cx+it.x,cy+it.y,cz+it.z);
            Point3d ib=new Point3d(cix,-hh,ciz);rotatePoint(sd,ib);vs[i*4+3]=new Point3d(cx+ib.x,cy+ib.y,cz+ib.z);}
        List<int[]> fs=new ArrayList<>();
        for(int i=0;i<segs;i++){int n=(i+1)%segs;
            fs.add(new int[]{i*4,n*4,n*4+1,i*4+1});
            fs.add(new int[]{i*4+2,i*4+3,n*4+3,n*4+2});
            fs.add(new int[]{i*4,i*4+2,n*4+2,n*4});
            fs.add(new int[]{i*4+1,n*4+1,n*4+3,i*4+3});}
        return new MeshResult(vs,fs.toArray(new int[0][]));
    }

    private MeshResult computePyramid(ShapeData sd, double cx, double cy, double cz) {
        int sides=Math.max(Math.min(sd.sides,16),3);double base=Math.max(sd.baseSize,0.5),h=sd.height,hh=h/2;
        Point3d[] vs=new Point3d[sides+2];
        Point3d tc=new Point3d(0,hh,0); rotatePoint(sd,tc); vs[0]=new Point3d(cx+tc.x,cy+tc.y,cz+tc.z);
        Point3d bc=new Point3d(0,-hh,0); rotatePoint(sd,bc); vs[1]=new Point3d(cx+bc.x,cy+bc.y,cz+bc.z);
        for(int i=0;i<sides;i++){double a=i*Math.PI*2/sides;Point3d bp=new Point3d(Math.cos(a)*base/2,-hh,Math.sin(a)*base/2);rotatePoint(sd,bp);vs[2+i]=new Point3d(cx+bp.x,cy+bp.y,cz+bp.z);}
        List<int[]> fs=new ArrayList<>();
        for(int i=0;i<sides;i++){int n=(i+1)%sides;fs.add(new int[]{0,2+i,2+n});fs.add(new int[]{1,2+n,2+i});}
        return new MeshResult(vs,fs.toArray(new int[0][]));
    }

    private MeshResult computeIcosahedron(ShapeData sd, double cx, double cy, double cz) {
        double phi=(1+Math.sqrt(5))/2;
        Point3d[] lc={new Point3d(-1,phi,0),new Point3d(1,phi,0),new Point3d(-1,-phi,0),new Point3d(1,-phi,0),new Point3d(0,-1,phi),new Point3d(0,1,phi),new Point3d(0,-1,-phi),new Point3d(0,1,-phi),new Point3d(phi,0,-1),new Point3d(phi,0,1),new Point3d(-phi,0,-1),new Point3d(-phi,0,1)};
        Point3d[] vs=new Point3d[12];
        for(int i=0;i<12;i++){double len=Math.sqrt(lc[i].x*lc[i].x+lc[i].y*lc[i].y+lc[i].z*lc[i].z);Point3d pt=new Point3d(lc[i].x/len,lc[i].y/len,lc[i].z/len);rotatePoint(sd,pt);vs[i]=new Point3d(cx+pt.x,cy+pt.y,cz+pt.z);}
        int[][] tri={{0,11,5},{0,5,1},{0,1,7},{0,7,10},{0,10,11},{1,5,9},{5,11,4},{11,10,2},{10,7,6},{7,1,8},{3,9,4},{3,4,2},{3,2,6},{3,6,8},{3,8,9},{4,9,5},{2,4,11},{6,2,10},{8,6,7},{9,8,1}};
        return new MeshResult(vs,tri);
    }

    private MeshResult computeRing(ShapeData sd, double cx, double cy, double cz) {
        int segs=Math.max(sd.ringSegs,8),tSegs=Math.max(sd.ringTubeSegs,4);double R=Math.max(sd.ringMajorR,1.0),r=Math.max(sd.ringMinorR,0.2);
        Point3d[] vs=new Point3d[segs*tSegs];List<int[]> fs=new ArrayList<>();
        for(int si=0;si<segs;si++){double th=si*Math.PI*2/segs;double rx=Math.cos(th)*R,rz=Math.sin(th)*R,nx=Math.cos(th),nz=Math.sin(th);
        for(int ti=0;ti<tSegs;ti++){double phi=ti*Math.PI*2/tSegs;double vy=Math.sin(phi)*r,vr=Math.cos(phi)*r;Point3d pt=new Point3d(rx+nx*vr,vy,rz+nz*vr);rotatePoint(sd,pt);vs[si*tSegs+ti]=new Point3d(cx+pt.x,cy+pt.y,cz+pt.z);}}
        for(int si=0;si<segs;si++){int ns=(si+1)%segs;for(int ti=0;ti<tSegs;ti++){int nt=(ti+1)%tSegs;int a=si*tSegs+ti,b=ns*tSegs+ti,c=si*tSegs+nt,d=ns*tSegs+nt;fs.add(new int[]{a,b,d,c});}}
        return new MeshResult(vs,fs.toArray(new int[0][]));
    }

    private MeshResult computeCone(ShapeData sd, double cx, double cy, double cz) {
        int segs=Math.max(sd.segments,8);double topR=Math.max(sd.coneTopR,0.0),botR=Math.max(sd.coneBottomR,0.5),h=Math.max(sd.height,1.0),hh=h/2;
        List<Point3d> vl=new ArrayList<>();List<int[]> fs=new ArrayList<>();
        Point3d tc=new Point3d(0,hh,0);rotatePoint(sd,tc);vl.add(new Point3d(cx+tc.x,cy+tc.y,cz+tc.z));
        Point3d bc=new Point3d(0,-hh,0);rotatePoint(sd,bc);vl.add(new Point3d(cx+bc.x,cy+bc.y,cz+bc.z));
        int topS=vl.size(); if(topR>0.001){for(int i=0;i<segs;i++){double a=i*Math.PI*2/segs;Point3d v=new Point3d(Math.cos(a)*topR,hh,Math.sin(a)*topR);rotatePoint(sd,v);vl.add(new Point3d(cx+v.x,cy+v.y,cz+v.z));}}else topS=0;
        int botS=vl.size(); for(int i=0;i<segs;i++){double a=i*Math.PI*2/segs;Point3d v=new Point3d(Math.cos(a)*botR,-hh,Math.sin(a)*botR);rotatePoint(sd,v);vl.add(new Point3d(cx+v.x,cy+v.y,cz+v.z));}
        // 统一外法线绕序：有顶盖时侧面四边形已是向外，顶盖与底盖都需反向；
        // 无顶盖时顶点侧三角形与底盖也需反向。此前有顶盖分支的顶盖/底盖与侧面
        // 绕序不一致，会让按有向体积计算的质心/惯量（以及后续凸包法线）严重失真。
        if(topR>0.001){for(int i=0;i<segs;i++){int n=(i+1)%segs;fs.add(new int[]{0,topS+n,topS+i});}}else{for(int i=0;i<segs;i++){int n=(i+1)%segs;fs.add(new int[]{0,botS+n,botS+i});}}
        for(int i=0;i<segs;i++){int n=(i+1)%segs;fs.add(new int[]{1,botS+i,botS+n});}
        if(topR>0.001){for(int i=0;i<segs;i++){int n=(i+1)%segs;int t1=topS+i,t2=topS+n,b1=botS+i,b2=botS+n;fs.add(new int[]{t1,t2,b2,b1});}}
        return new MeshResult(vl.toArray(new Point3d[0]),fs.toArray(new int[0][]));
    }

    private int gizmoHash() {
        int h=0;for(var g:gizmoList.getGizmos()){var v=g.getInterpPosition();h=31*h+Float.floatToIntBits((float)v.x);h=31*h+Float.floatToIntBits((float)v.y);h=31*h+Float.floatToIntBits((float)v.z);}
        for(var sd:shapes)h=31*h+sd.hashParams();
        return h;
    }

    private boolean executeVoxel() { return executeVoxel(null); }

    /**
     * 体素化并写入世界。
     *
     * @return 是否真的写入了世界（几何为空 / 没有形状 / 原生结果为空都算没执行）；
     *         调用方**不应**把 false 当成一次成功的执行去清空控制点。
     */
    private boolean executeVoxel(AdditionalUndoOperation undoOp) {
        meshThrottle.reset();   // 执行必须用最新参数生成的网格，不能被节流挡在旧网格上
        computeMesh();
        if (cachedFaces == null || cachedVertices == null) return false;
        if (shapes.isEmpty()) return false;
        VoxelizationHelper.BlockResolver r = (x, y, z, ty, fill) -> palette.resolve(ty);
        int[][] triFaces = triangulate(cachedFaces);
        return VoxelizationHelper.executeVoxel(cachedVertices, triFaces, false, variants, debug, r, undoOp) != null;
    }

    private static int[][] triangulate(int[][] faces) {
        List<int[]> out = new ArrayList<>();
        for (int[] f : faces) {
            for (int i = 1; i < f.length - 1; i++)
                out.add(new int[]{f[0], f[i], f[i+1]});
        }
        return out.toArray(new int[0][]);
    }

    // ==================================================================
    // 刚体物理：控制页、场景构建与生命周期
    // ==================================================================

    /** 退出物理控制页并结束物理预览；不修改形状列表与世界。 */
    private void closePhysics() {
        physicsScene = null;
        physicsError = null;
        physicsNotice = null;
        physicsPageOpen = false;
    }

    private void applyPhysicsTuning() {
        if (physicsScene != null) {
            physicsScene.updateTuning(physicsAcceleration, physicsLinearDamping,
                physicsAngularDamping, physicsWorldFriction, physicsWorldRestitution);
        }
    }

    private void startPhysics() {
        physicsError = null;
        physicsNotice = null;
        PhysicsScene created = buildPhysicsScene();
        if (created != null) physicsScene = created;
    }

    /** 用当前 ShapeData 与全局设置重新生成场景；保留之前的暂停状态。 */
    private void rebuildPhysicsScene() {
        // 仅保留用户手动暂停；原生错误导致的冻结不应让重置后的新场景仍停在暂停态。
        boolean wasPaused = physicsScene != null && physicsScene.isPaused()
            && physicsScene.getLastError() == null;
        PhysicsScene created = buildPhysicsScene();
        if (created == null) {
            physicsScene = null;
            return;
        }
        if (wasPaused) created.setPaused(true);
        physicsScene = created;
        physicsNotice = null;
    }

    private void stopPhysicsScene() {
        physicsScene = null;
        physicsError = null;
        physicsNotice = null;
    }

    private PhysicsScene buildPhysicsScene() {
        physicsError = null;
        if (shapes.isEmpty()) {
            physicsError = I18n.get("tool.shape.physics.error.start");
            return null;
        }
        if (!PhysicsBinding.isAvailable()) {
            physicsError = I18n.get("tool.shape.physics.error.native");
            return null;
        }
        List<RigidBodySpec> specs = new ArrayList<>(shapes.size());
        Level level = Minecraft.getInstance().level;
        for (int i = 0; i < shapes.size(); i++) {
            RigidBodySpec spec = buildRigidBodySpec(i, shapes.get(i), level);
            if (spec == null) {
                physicsError = I18n.get("tool.shape.physics.error.start");
                return null;
            }
            specs.add(spec);
        }
        try {
            return new PhysicsScene(specs, physicsAcceleration, physicsLinearDamping,
                physicsAngularDamping, physicsWorldFriction, physicsWorldRestitution);
        } catch (RuntimeException e) {
            physicsError = I18n.get("tool.shape.physics.error.runtime",
                e.getMessage() != null ? e.getMessage() : e.toString());
            return null;
        }
    }

    /**
     * 把一个 ShapeData 转换成刚体定义。
     *
     * <p>形状工具预览的顶点是 {@code V = S_world · R · p}：先应用欧拉旋转 R，
     * 再在**世界轴**上做非均匀拉伸 S_world。刚体则按 {@code pos + R · (W - c)} 渲染，
     * 因此这里直接生成预览网格 V，再把每个顶点反向旋转到刚体局部系
     * {@code W = Rᵀ · V}，取 W 的 AABB 中心 c 与半尺寸 h。这样质量中心位置
     * {@code pos = gizmo + R·c}、局部线框 {@code W - c}、局部碰撞体三者一致，
     * 即使 splitAxes 非均匀拉伸且带旋转，开始模拟的第一帧也与形状预览完全重合。
     * 碰撞体按以下规则选择：非空心球（均匀拉伸）→解析球体；非空心盒（刚体变换后仍是盒）
     * →OBB；其余带真实棱/尖点的凸实心形状（八面体、二十面体、圆柱、圆锥、棱锥、
     * 超球/超柱、非解析盒）→局部凸包（QuickHull3D）；平滑曲面（球、胶囊）、
     * 空心壳与凹形（圆环/圆管）→局部网格体素化并贪心合并为多个局部 OBB（带尖角球护块）。
     */
    private RigidBodySpec buildRigidBodySpec(int index, ShapeData sd, Level level) {
        MeshResult outer = computeSingleShape(sd, Vec3.ZERO);
        if (outer == null || outer.vertices == null || outer.vertices.length == 0
            || outer.faces == null || outer.faces.length == 0) {
            return null;
        }

        float[] orientation = PhysicsMath.quatFromShapeEuler(sd.pitch, sd.yaw, sd.roll);
        float[] inverseOrientation = PhysicsMath.conjugate(orientation);
        // outer.vertices 已是“先旋转、再按世界轴拉伸”的预览局部网格 V。
        // 逆旋转得到刚体局部系中的 W，后续所有 AABB / 质心 / 线框都在该局部系计算。
        List<Point3d> physicsLocal = new ArrayList<>(outer.vertices.length);
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (Point3d v : outer.vertices) {
            if (!Double.isFinite(v.x) || !Double.isFinite(v.y) || !Double.isFinite(v.z)) return null;
            double[] w = PhysicsMath.rotateVector(inverseOrientation, v.x, v.y, v.z);
            Point3d local = new Point3d(w[0], w[1], w[2]);
            physicsLocal.add(local);
            minX = Math.min(minX, local.x); minY = Math.min(minY, local.y); minZ = Math.min(minZ, local.z);
            maxX = Math.max(maxX, local.x); maxY = Math.max(maxY, local.y); maxZ = Math.max(maxZ, local.z);
        }
        double cx = (minX + maxX) * 0.5;
        double cy = (minY + maxY) * 0.5;
        double cz = (minZ + maxZ) * 0.5;
        double hx = (maxX - minX) * 0.5;
        double hy = (maxY - minY) * 0.5;
        double hz = (maxZ - minZ) * 0.5;
        if (!(hx > 1.0e-4) || !(hy > 1.0e-4) || !(hz > 1.0e-4)) return null;

        List<Point3d> centered = new ArrayList<>(outer.vertices.length);
        List<int[]> faces = new ArrayList<>(outer.faces.length);
        for (Point3d v : physicsLocal) centered.add(new Point3d(v.x - cx, v.y - cy, v.z - cz));
        for (int[] f : outer.faces) faces.add(f);
        if (sd.hollow) {
            MeshResult inner = computeHollowInner(outer, 0.0f, 0.0f, 0.0f, sd.hollowThickness);
            if (inner != null) {
                int innerBase = centered.size();
                for (Point3d v : inner.vertices) {
                    double[] w = PhysicsMath.rotateVector(inverseOrientation, v.x, v.y, v.z);
                    centered.add(new Point3d(w[0] - cx, w[1] - cy, w[2] - cz));
                }
                for (int[] f : inner.faces) {
                    int[] shifted = new int[f.length];
                    // 与 computeMesh/voxelization 的面朝向保持一致：内壳反向。
                    for (int j = 0; j < f.length; j++) shifted[j] = f[f.length - 1 - j] + innerBase;
                    faces.add(shifted);
                }
            }
        }
        boolean uniformStretch = approxEqual(sd.stretchX, sd.stretchY)
            && approxEqual(sd.stretchY, sd.stretchZ);
        boolean noRotation = Math.abs(sd.pitch) < 1.0e-4f
            && Math.abs(sd.yaw) < 1.0e-4f && Math.abs(sd.roll) < 1.0e-4f;
        boolean analyticSphere = !sd.hollow && sd.shapeMode == 0 && uniformStretch;
        boolean analyticObb = !sd.hollow && sd.shapeMode == 1 && (uniformStretch || noRotation);

        // 用完整可视网格（含反向内壳）求真实体积质心，并把它作为刚体局部原点。
        // 此前用 AABB 中心当作质心：圆锥/棱锥的真实质心偏移可达 1.5 m，会改变重力
        // 作用线、接触力矩与惯量参考点。解析球/盒关于 AABB 中心对称，且其碰撞体
        // 定义在 AABB 中心上，保持原点不偏移；其余形状交给质量属性结果。
        MassProperties props = MassProperties.compute(
            centered.toArray(new Point3d[0]), faces.toArray(new int[0][]));
        double gx = 0.0, gy = 0.0, gz = 0.0;
        if (props.valid && !analyticSphere && !analyticObb) {
            gx = props.centroidX;
            gy = props.centroidY;
            gz = props.centroidZ;
        }
        if (gx != 0.0 || gy != 0.0 || gz != 0.0) {
            for (Point3d v : centered) {
                v.x -= gx;
                v.y -= gy;
                v.z -= gz;
            }
        }

        int[][] localFaces = faces.toArray(new int[0][]);
        Set<Long> edges = extractAllEdges(localFaces);
        if (edges == null || edges.isEmpty()) return null;

        double[] rotatedCenter = PhysicsMath.rotateVector(orientation, cx + gx, cy + gy, cz + gz);
        Vec3 gizmoCenter = getGizmoCenter(index);
        float[] position = {
            (float) (gizmoCenter.x + rotatedCenter[0]),
            (float) (gizmoCenter.y + rotatedCenter[1]),
            (float) (gizmoCenter.z + rotatedCenter[2])
        };
        float[] halfExtents = {(float) hx, (float) hy, (float) hz};
        float[] linearVelocity = {sd.initialVelX, sd.initialVelY, sd.initialVelZ};
        float[] angularVelocity = {sd.initialAngVelX, sd.initialAngVelY, sd.initialAngVelZ};

        int colliderType = RigidBodySpec.COLLIDER_OBB;
        float[] collisionParts = new float[0];
        if (analyticSphere) {
            colliderType = RigidBodySpec.COLLIDER_SPHERE;
        } else if (analyticObb) {
            colliderType = RigidBodySpec.COLLIDER_OBB;
        } else {
            // 凸实心形状：用真实凸包作为窄相位碰撞体（Blender/Houdini 等对动态刚体的
            // 标准做法），精确表示面/棱/尖点，不产生体素整格在尖端、棱旁造成的宽平底
            // 支撑或尖端空洞。凹形（圆环/圆管）与空心壳仍回退到体素复合体。
            if (!sd.hollow && isConvexHullShape(sd)) {
                collisionParts = buildConvexHullPart(sd, inverseOrientation, cx, cy, cz, gx, gy, gz);
            }
            if (collisionParts.length == 0) {
                collisionParts = buildCollisionParts(sd, inverseOrientation, cx, cy, cz,
                    (float) hx, (float) hy, (float) hz, gx, gy, gz);
            }
            if (collisionParts.length > 0) {
                colliderType = RigidBodySpec.COLLIDER_COMPOUND;
            } else {
                colliderType = RigidBodySpec.COLLIDER_OBB;
            }
        }
        if (!analyticSphere && !analyticObb) {
            // 刚体原点移到真实质心后，局部 AABB 一般不再关于原点对称；宽相/世界查询
            // 使用关于质心对称的保守半尺寸，精确碰撞仍由复合部件处理。
            halfExtents = conservativeHalfExtents(centered, collisionParts);
        }
        if (colliderType == RigidBodySpec.COLLIDER_SPHERE) {
            // 三角化球体的 AABB 在轴向上可能略小于真实半径（分段未正好落在赤道），
            // 解析球碰撞体应使用真实半径，并让宽相包围盒三轴都等于该半径。
            float sphereRadius = Math.max(sd.radius, 0.5f) * sd.stretchX;
            halfExtents[0] = sphereRadius;
            halfExtents[1] = sphereRadius;
            halfExtents[2] = sphereRadius;
        }
        // 理想对称摆放（尖顶朝下、正二十面体以棱着地等）处于不稳定平衡，确定性求解器在
        // 零扰动下会停在平衡点；真实物体总有微小的摆放不水平。只有“初始接触是退化的
        // 点/棱、质心投影正好落在接触凸包内，**并且该支撑确实已经接触世界碰撞面**”的
        // 对称平衡才需要扰动：此时对静止放置（初始线/角速度全 0）的动态刚体施加恰好 1°
        // 的确定性初始倾角，并抬升使最低可视点高度不变（不穿地、不注入能量）。平底稳定
        // 支撑（底面朝下的锥/棱锥/柱、顶面平放的截锥等）与已经倾斜的不稳定姿态（重力已会
        // 产生力矩）都不加倾角，保持输入姿态，避免稳定物体无意义地摇摆数十秒。有初始速度
        // （抛掷）的刚体不施加该扰动；**悬空（哪怕零初速、即将垂直下落）的刚体也不施加**，
        // 否则接触点正对质心的垂直落体会在生成时被偷偷倾斜，落地后异常偏转/水平漂移。
        if (!sd.physicsFixed
            && sd.initialVelX == 0f && sd.initialVelY == 0f && sd.initialVelZ == 0f
            && sd.initialAngVelX == 0f && sd.initialAngVelY == 0f && sd.initialAngVelZ == 0f
            && initialSupportIsDegenerateEquilibrium(orientation, centered)
            && initialSupportRestsOnWorld(level, position, orientation, halfExtents, centered)) {
            applyPlacementTilt(position, orientation, centered);
        }
        return new RigidBodySpec(position, orientation, halfExtents, linearVelocity, angularVelocity,
            sd.mass, sd.restitution, sd.friction,
            centered.toArray(new Point3d[0]), localFaces, edges,
            PHYSICS_COLORS[index % PHYSICS_COLORS.length],
            colliderType, collisionParts, sd.physicsFixed);
    }

    private static boolean approxEqual(float a, float b) {
        return Math.abs(a - b) <= 1.0e-4f * Math.max(1.0f, Math.max(Math.abs(a), Math.abs(b)));
    }

    /**
     * 给静止放置的刚体施加恰好 1° 的确定性初始倾角（绕水平单位轴 (1,0,0.6)/|(1,0,0.6)|，
     * PhysicsMath.axisAngle 要求单位轴），并沿 Y 平移使最低可视点保持原世界高度。
     * 只改变初始姿态（相当于微小的摆放误差），不注入角速度。
     */
    private static void applyPlacementTilt(float[] position, float[] orientation,
                                           List<Point3d> localVertices) {
        final float invLen = 1.0f / 1.16619038f; // |(1,0,0.6)| = sqrt(1.36)
        float[] tilt = PhysicsMath.axisAngle(1.0f * invLen, 0.0f, 0.6f * invLen, Math.toRadians(1.0));
        float[] tilted = PhysicsMath.normalize(PhysicsMath.multiply(tilt, orientation));
        double[] before = PhysicsMath.rotationMatrix(orientation);
        double[] after = PhysicsMath.rotationMatrix(tilted);
        double minBefore = Double.POSITIVE_INFINITY, minAfter = Double.POSITIVE_INFINITY;
        for (Point3d p : localVertices) {
            minBefore = Math.min(minBefore, before[3] * p.x + before[4] * p.y + before[5] * p.z);
            minAfter = Math.min(minAfter, after[3] * p.x + after[4] * p.y + after[5] * p.z);
        }
        position[1] += (float) (minBefore - minAfter);
        System.arraycopy(tilted, 0, orientation, 0, 4);
    }

    /**
     * 判断初始姿态是否为“退化接触（单点或共线棱）且质心投影就在接触凸包内”的对称平衡。
     *
     * <p>做法：把局部可视顶点按当前朝向旋转，取世界最低的一层顶点（容差 1e-4×高度），
     * 投影到水平面求二维凸包与面积。面积大于阈值 → 面/多边形支撑，属真实稳定姿态，返回
     * false；面积≈0 时若质心水平投影（水平面原点）在接触点/线段内（容差 2e-4 m），才是
     * 需要打破的理想对称平衡。若原点不在接触凸包内，说明输入本身就是倾斜的不稳定姿态，
     * 重力已经会产生力矩，不需要额外扰动。
     */
    private static boolean initialSupportIsDegenerateEquilibrium(float[] orientation,
                                                                List<Point3d> localVertices) {
        if (localVertices.isEmpty()) return false;
        double[] m = PhysicsMath.rotationMatrix(orientation);
        int n = localVertices.size();
        double[] ys = new double[n];
        double minY = Double.POSITIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < n; i++) {
            Point3d p = localVertices.get(i);
            ys[i] = m[3] * p.x + m[4] * p.y + m[5] * p.z;
            minY = Math.min(minY, ys[i]);
            maxY = Math.max(maxY, ys[i]);
        }
        double extent = Math.max(1.0, maxY - minY);
        double heightTol = 1.0e-4 * extent;
        List<double[]> contacts = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (ys[i] > minY + heightTol) continue;
            Point3d p = localVertices.get(i);
            contacts.add(new double[]{
                m[0] * p.x + m[1] * p.y + m[2] * p.z,
                m[6] * p.x + m[7] * p.y + m[8] * p.z
            });
        }
        if (contacts.isEmpty()) return false;
        double[][] hull = convexHull2d(contacts);
        double area = Math.abs(polygonArea2d(hull));
        double areaEps = 1.0e-8 * extent * extent;
        if (area > areaEps) {
            return false; // 面支撑：稳定（底面/顶面平放）
        }
        final double tol = 2.0e-4;
        if (hull.length == 1) {
            return Math.hypot(hull[0][0], hull[0][1]) <= tol;
        }
        // 共线点集（点/棱）：以最远的两个端点为线段，检查原点到线段的距离。
        int a = 0, b = 1;
        double best = -1.0;
        for (int i = 0; i < hull.length; i++) {
            for (int j = i + 1; j < hull.length; j++) {
                double dx = hull[i][0] - hull[j][0];
                double dz = hull[i][1] - hull[j][1];
                double d2 = dx * dx + dz * dz;
                if (d2 > best) {
                    best = d2;
                    a = i;
                    b = j;
                }
            }
        }
        return distanceToSegment2d(0.0, 0.0, hull[a], hull[b]) <= tol;
    }

    /**
     * 初始退化支撑是否确实落在世界碰撞面上。用与物理步进相同的实际方块碰撞盒
     * （{@link PhysicsWorld#collectBoxes}）判断，因而台阶、栅栏、楼梯等非整格碰撞形状
     * 也按真实支撑判断。悬空或下方无支撑时返回 false——这类刚体应由重力自然下落，不能
     * 预加用于打破对称平衡的 1° 摆放倾角（否则接触点正对质心的垂直落体会异常偏转）。
     */
    private static boolean initialSupportRestsOnWorld(Level level, float[] position,
                                                      float[] orientation, float[] halfExtents,
                                                      List<Point3d> localVertices) {
        if (level == null || localVertices.isEmpty()) return false;
        float[] probeState = new float[PhysicsBinding.BODY_STRIDE];
        System.arraycopy(position, 0, probeState, 0, 3);
        System.arraycopy(orientation, 0, probeState, 3, 4);
        System.arraycopy(halfExtents, 0, probeState, 7, 3);
        // 速度/角速度保持 0，仅按静态 AABB 查询周围的实际方块碰撞盒（余量 0.25 m）。
        float[] boxes;
        try {
            boxes = PhysicsWorld.collectBoxes(level, probeState, 0.0, null);
        } catch (RuntimeException e) {
            return false; // 查询失败时保守地不注入扰动
        }
        return initialSupportRestsOnBoxes(position, orientation, localVertices, boxes);
    }

    /**
     * {@link #initialSupportRestsOnWorld} 的纯几何部分（便于自动化验证）：世界碰撞盒
     * 数组每盒 6 个 float。要求所有最低层可视顶点各自落在某个同高（±1 mm）碰撞盒顶面
     * 的水平范围内；只要有一个最低点悬空/伸出支撑面，就不算已支撑。
     */
    private static boolean initialSupportRestsOnBoxes(float[] position, float[] orientation,
                                                      List<Point3d> localVertices, float[] boxes) {
        if (boxes == null || boxes.length == 0 || localVertices.isEmpty()) return false;
        double[] m = PhysicsMath.rotationMatrix(orientation);
        int n = localVertices.size();
        double[] xs = new double[n];
        double[] ys = new double[n];
        double[] zs = new double[n];
        double minY = Double.POSITIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < n; i++) {
            Point3d p = localVertices.get(i);
            xs[i] = position[0] + m[0] * p.x + m[1] * p.y + m[2] * p.z;
            ys[i] = position[1] + m[3] * p.x + m[4] * p.y + m[5] * p.z;
            zs[i] = position[2] + m[6] * p.x + m[7] * p.y + m[8] * p.z;
            minY = Math.min(minY, ys[i]);
            maxY = Math.max(maxY, ys[i]);
        }
        double heightTol = 1.0e-4 * Math.max(1.0, maxY - minY);
        final double contactTol = 1.0e-3;
        final double horizontalTol = 1.0e-4;
        int lowestCount = 0;
        for (int i = 0; i < n; i++) {
            if (ys[i] > minY + heightTol) continue;
            lowestCount++;
            boolean supported = false;
            for (int b = 0; b + PhysicsBinding.WORLD_BOX_STRIDE <= boxes.length;
                 b += PhysicsBinding.WORLD_BOX_STRIDE) {
                double top = boxes[b + 4];
                if (Math.abs(ys[i] - top) > contactTol + heightTol) continue;
                if (xs[i] >= boxes[b] - horizontalTol && xs[i] <= boxes[b + 3] + horizontalTol
                    && zs[i] >= boxes[b + 2] - horizontalTol && zs[i] <= boxes[b + 5] + horizontalTol) {
                    supported = true;
                    break;
                }
            }
            if (!supported) return false;
        }
        return lowestCount > 0;
    }

    private static double[][] convexHull2d(List<double[]> points) {
        List<double[]> pts = new ArrayList<>(points);
        pts.sort((p, q) -> {
            int c = Double.compare(p[0], q[0]);
            return c != 0 ? c : Double.compare(p[1], q[1]);
        });
        List<double[]> unique = new ArrayList<>();
        for (double[] p : pts) {
            if (!unique.isEmpty()) {
                double[] last = unique.get(unique.size() - 1);
                double dx = p[0] - last[0], dz = p[1] - last[1];
                if (dx * dx + dz * dz <= 1.0e-16) continue;
            }
            unique.add(p);
        }
        if (unique.size() <= 2) return unique.toArray(new double[0][]);
        List<double[]> lower = new ArrayList<>();
        for (double[] p : unique) {
            while (lower.size() >= 2
                && cross2d(lower.get(lower.size() - 2), lower.get(lower.size() - 1), p) <= 0.0) {
                lower.remove(lower.size() - 1);
            }
            lower.add(p);
        }
        List<double[]> upper = new ArrayList<>();
        for (int i = unique.size() - 1; i >= 0; i--) {
            double[] p = unique.get(i);
            while (upper.size() >= 2
                && cross2d(upper.get(upper.size() - 2), upper.get(upper.size() - 1), p) <= 0.0) {
                upper.remove(upper.size() - 1);
            }
            upper.add(p);
        }
        lower.remove(lower.size() - 1);
        upper.remove(upper.size() - 1);
        lower.addAll(upper);
        return lower.toArray(new double[0][]);
    }

    private static double cross2d(double[] o, double[] a, double[] b) {
        return (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0]);
    }

    private static double polygonArea2d(double[][] poly) {
        if (poly.length < 3) return 0.0;
        double twice = 0.0;
        for (int i = 0; i < poly.length; i++) {
            double[] a = poly[i];
            double[] b = poly[(i + 1) % poly.length];
            twice += a[0] * b[1] - b[0] * a[1];
        }
        return 0.5 * twice;
    }

    private static double distanceToSegment2d(double px, double pz, double[] a, double[] b) {
        double dx = b[0] - a[0], dz = b[1] - a[1];
        double len2 = dx * dx + dz * dz;
        double t = len2 <= 1.0e-18 ? 0.0
            : Math.max(0.0, Math.min(1.0, ((px - a[0]) * dx + (pz - a[1]) * dz) / len2));
        double qx = a[0] + t * dx, qz = a[1] + t * dz;
        return Math.hypot(px - qx, pz - qz);
    }

    /**
     * 非空心时使用凸包窄相位的形状：八面体、圆柱、超球、超柱、棱锥、二十面体、圆锥、
     * 以及非解析的盒。球/胶囊是平滑曲面：球用解析球（均匀拉伸），其余仍用体素复合体，
     * 因为高分段凸包的边-边 SAT 代价过高而平滑形状不存在尖点假支撑问题；圆环/圆管是凹形。
     */
    private static boolean isConvexHullShape(ShapeData sd) {
        int shapeMode = sd.shapeMode;
        if (shapeMode == 4 || shapeMode == 5) {
            // 超球/超柱的顶点满足 |x|^(2/e)+|y|^(2/e)+|z|^(2/e)=1：e≤2 时指数 2/e≥1 为凸体，
            // e>2 时截面内凹（星形），凸包会填平凹处，必须回退体素复合体。
            if (sd.exponent > 2.0f + 1.0e-4f) return false;
        }
        return shapeMode == 1 || shapeMode == 2 || shapeMode == 3 || shapeMode == 4
            || shapeMode == 5 || shapeMode == 8 || shapeMode == 9 || shapeMode == 11;
    }

    /**
     * 为凸实心形状生成一个凸包碰撞部件。碰撞体网格沿用体素化时的降采样上限
     * （分段≤24、边数≤16），避免分段滑到 128 时凸包顶点/边数爆炸；局部坐标与线框
     * 一致：先逆旋转到刚体局部系，再减去 AABB 中心与真实质心偏移。
     */
    private float[] buildConvexHullPart(ShapeData sd, float[] inverseOrientation,
                                        double cx, double cy, double cz,
                                        double gx, double gy, double gz) {
        ShapeData coarse = sd.copy();
        coarse.segments = Math.min(coarse.segments, 24);
        coarse.sides = Math.min(coarse.sides, 16);
        coarse.ringSegs = Math.min(coarse.ringSegs, 32);
        coarse.ringTubeSegs = Math.min(coarse.ringTubeSegs, 12);
        MeshResult outer = computeSingleShape(coarse, Vec3.ZERO);
        if (outer == null || outer.vertices == null || outer.vertices.length == 0) {
            return new float[0];
        }
        List<Point3d> local = new ArrayList<>(outer.vertices.length);
        for (Point3d v : outer.vertices) {
            if (!Double.isFinite(v.x) || !Double.isFinite(v.y) || !Double.isFinite(v.z)) {
                return new float[0];
            }
            double[] w = PhysicsMath.rotateVector(inverseOrientation, v.x, v.y, v.z);
            local.add(new Point3d(w[0] - cx - gx, w[1] - cy - gy, w[2] - cz - gz));
        }
        return ColliderParts.hullPart(local.toArray(new Point3d[0]));
    }

    /**
     * 为复合碰撞体生成体素化局部盒。用降采样的同形网格（封顶分段数）减少三角形数量；
     * 顶点仍先按原旋转/世界轴拉伸生成预览网格，再逆旋转/居中到刚体局部系。
     */
    private float[] buildCollisionParts(ShapeData sd, float[] inverseOrientation,
                                        double cx, double cy, double cz,
                                        float hx, float hy, float hz,
                                        double gx, double gy, double gz) {
        ShapeData coarse = sd.copy();
        coarse.segments = Math.min(coarse.segments, 24);
        coarse.sides = Math.min(coarse.sides, 16);
        coarse.ringSegs = Math.min(coarse.ringSegs, 32);
        coarse.ringTubeSegs = Math.min(coarse.ringTubeSegs, 12);
        MeshResult outer = computeSingleShape(coarse, Vec3.ZERO);
        if (outer == null || outer.vertices == null || outer.faces == null
            || outer.vertices.length == 0 || outer.faces.length == 0) {
            return new float[0];
        }
        List<Point3d> verts = new ArrayList<>(outer.vertices.length);
        List<int[]> faces = new ArrayList<>(outer.faces.length);
        for (Point3d v : outer.vertices) {
            double[] w = PhysicsMath.rotateVector(inverseOrientation, v.x, v.y, v.z);
            verts.add(new Point3d(w[0] - cx, w[1] - cy, w[2] - cz));
        }
        for (int[] f : outer.faces) faces.add(f);
        if (coarse.hollow) {
            MeshResult inner = computeHollowInner(outer, 0.0f, 0.0f, 0.0f, coarse.hollowThickness);
            if (inner != null) {
                int innerBase = verts.size();
                for (Point3d v : inner.vertices) {
                    double[] w = PhysicsMath.rotateVector(inverseOrientation, v.x, v.y, v.z);
                    verts.add(new Point3d(w[0] - cx, w[1] - cy, w[2] - cz));
                }
                for (int[] f : inner.faces) {
                    int[] shifted = new int[f.length];
                    for (int j = 0; j < f.length; j++) shifted[j] = f[f.length - 1 - j] + innerBase;
                    faces.add(shifted);
                }
            }
        }
        int resolution = sd.hollow
            ? CollisionVoxelizer.HOLLOW_RESOLUTION : CollisionVoxelizer.DEFAULT_RESOLUTION;
        float[] parts = CollisionVoxelizer.voxelize(
            verts.toArray(new Point3d[0]), faces.toArray(new int[0][]),
            hx, hy, hz, resolution);
        // 体素化以 AABB 中心为原点；把部件中心搬回以真实质心为原点的刚体局部系。
        if (gx != 0.0 || gy != 0.0 || gz != 0.0) {
            for (int i = 0; i < parts.length; i += PhysicsBinding.COLLIDER_PART_STRIDE) {
                parts[i] -= (float) gx;
                parts[i + 1] -= (float) gy;
                parts[i + 2] -= (float) gz;
            }
        }
        return parts;
    }

    /** 以刚体原点为中心、覆盖全部局部可视顶点/碰撞部件的保守对称半尺寸。 */
    private static float[] conservativeHalfExtents(List<Point3d> vertices, float[] parts) {
        double ex = 0.0, ey = 0.0, ez = 0.0;
        for (Point3d v : vertices) {
            ex = Math.max(ex, Math.abs(v.x));
            ey = Math.max(ey, Math.abs(v.y));
            ez = Math.max(ez, Math.abs(v.z));
        }
        for (int i = 0; i + 5 < parts.length; ) {
            int kind = Math.round(parts[i + 6]);
            if (kind == ColliderParts.KIND_HULL) {
                // 凸包顶点来自可视网格（或其降采样），已包含在顶点极值统计中。
                i += ColliderParts.recordLength(parts, i);
                continue;
            }
            ex = Math.max(ex, Math.abs(parts[i]) + parts[i + 3]);
            ey = Math.max(ey, Math.abs(parts[i + 1]) + parts[i + 4]);
            ez = Math.max(ez, Math.abs(parts[i + 2]) + parts[i + 5]);
            i += PhysicsBinding.COLLIDER_PART_STRIDE;
        }
        return new float[]{(float) ex, (float) ey, (float) ez};
    }

    /**
     * 把当前物理姿态下的所有完整形状网格按现有调色板体素化并写入世界。
     * 写入走 VoxelizationHelper/Axiom 世界历史（可撤销），不把物理预览中的中间状态写回 ShapeData。
     * 成功后结束模拟并关闭物理页；附加撤销操作会在撤销世界修改时恢复形状/控制点。
     */
    private void voxelizePhysicsPose() {
        if (physicsScene == null) return;
        try {
            List<Point3d> vertices = new ArrayList<>();
            List<int[]> faces = new ArrayList<>();
            for (int i = 0; i < physicsScene.getBodyCount(); i++) {
                RigidBodySpec spec = physicsScene.getSpec(i);
                Point3d[] world = physicsScene.transformedVertices(i, 1.0f);
                int baseIndex = vertices.size();
                vertices.addAll(Arrays.asList(world));
                for (int[] f : spec.localFaces) {
                    int[] shifted = new int[f.length];
                    for (int j = 0; j < f.length; j++) shifted[j] = f[j] + baseIndex;
                    faces.add(shifted);
                }
            }
            int[][] triFaces = triangulate(faces.toArray(new int[0][]));
            ShapeToolUndoOp undoOp = new ShapeToolUndoOp();
            VoxelizationHelper.BlockResolver resolver = (x, y, z, ty, fill) -> palette.resolve(ty);
            int[] result = VoxelizationHelper.executeVoxel(
                vertices.toArray(new Point3d[0]), triFaces, false,
                variants, debug, resolver, undoOp);
            if (result == null) {
                physicsError = I18n.get("tool.shape.physics.error.runtime",
                    I18n.get("tool.shape.physics.error.voxelize"));
                return;
            }
            // 成功烘焙：结束物理模拟并关闭物理页；世界方块已由历史系统记录，可撤销。
            physicsScene = null;
            physicsPageOpen = false;
            physicsError = null;
            physicsNotice = null;
            if (keepOnExecute) {
                dropGizmoHistory();
            } else {
                clearGizmosAndHistory();
                shapes.clear();
                selectedIndex = -1;
            }
        } catch (RuntimeException e) {
            physicsError = I18n.get("tool.shape.physics.error.runtime",
                e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    private void displayPhysicsPage() {
        int n = shapes.size();
        ImGuiSafe.text(I18n.get("tool.shape.physics.title"));
        ImGuiSafe.textWrapped(I18n.get("tool.shape.physics.proxy_hint"));
        if (n == 0) {
            ImGui.separator();
            ImGuiSafe.textWrapped(I18n.get("tool.shape.physics.no_shapes"));
            return;
        }
        if (selectedIndex < 0 || selectedIndex >= n) selectedIndex = 0;

        // 操作区置顶：开始/暂停/重置/结束与状态无需滚动到面板底部才能看到。
        if (physicsError != null) {
            ImGuiSafe.textWrapped(physicsError);
        }
        if (physicsNotice != null) {
            ImGuiSafe.textWrapped(physicsNotice);
        }
        if (physicsScene == null) {
            if (ImGui.button(I18n.get("tool.shape.physics.start") + "##phys_start")) startPhysics();
        } else {
            boolean failed = physicsScene.getLastError() != null;
            String state = I18n.get(failed || physicsScene.isPaused()
                ? "tool.shape.physics.status.paused" : "tool.shape.physics.status.running");
            ImGuiSafe.text(I18n.get("tool.shape.physics.status",
                state, physicsScene.getBodyCount(), physicsScene.countSleeping(), physicsScene.countStatic()));
            if (failed) {
                ImGuiSafe.textWrapped(I18n.get("tool.shape.physics.error.runtime", physicsScene.getLastError()));
            }
            if (!failed) {
                String pauseLabel = I18n.get(physicsScene.isPaused()
                    ? "tool.shape.physics.resume" : "tool.shape.physics.pause") + "##phys_pause";
                if (ImGui.button(pauseLabel)) physicsScene.setPaused(!physicsScene.isPaused());
                ImGui.sameLine();
            }
            if (ImGui.button(I18n.get("tool.shape.physics.reset") + "##phys_reset")) rebuildPhysicsScene();
            ImGui.sameLine();
            if (ImGui.button(I18n.get("tool.shape.physics.stop") + "##phys_stop")) stopPhysicsScene();
            if (!failed) {
                if (ImGui.button(I18n.get("tool.shape.physics.freeze") + "##phys_freeze")) {
                    physicsScene.freezeAll();
                    physicsNotice = I18n.get("tool.shape.physics.notice.frozen", physicsScene.countStatic());
                }
                ImGui.sameLine();
                if (ImGui.button(I18n.get("tool.shape.physics.unfreeze") + "##phys_unfreeze")) {
                    physicsScene.unfreezeAll();
                    physicsNotice = I18n.get("tool.shape.physics.notice.unfrozen");
                }
                ImGui.sameLine();
                if (ImGui.button(I18n.get("tool.shape.physics.voxelize_pose") + "##phys_voxelize")) {
                    voxelizePhysicsPose();
                    // 成功后本方法会结束模拟、关闭控制页并清空形状；必须立即返回，
                    // 否则同一帧接下来还会用旧的 n/selectedIndex 读取已清空的 shapes。
                    if (!physicsPageOpen) return;
                }
            }
        }

        ImGui.separator();
        ImGuiSafe.text(I18n.get("tool.shape.physics.global"));
        boolean tuningChanged = false;
        float[] acc = {physicsAcceleration[0], physicsAcceleration[1], physicsAcceleration[2]};
        if (ImGui.sliderFloat3(I18n.get("tool.shape.physics.acceleration") + "##phys_accel",
                acc, -30.0f, 30.0f, "%.2f")) {
            physicsAcceleration[0] = acc[0];
            physicsAcceleration[1] = acc[1];
            physicsAcceleration[2] = acc[2];
            tuningChanged = true;
        }
        float[] ld = {physicsLinearDamping};
        if (ImGui.sliderFloat(I18n.get("tool.shape.physics.linear_damping") + "##phys_linear_damping",
                ld, 0.0f, 2.0f, "%.2f")) {
            physicsLinearDamping = ld[0];
            tuningChanged = true;
        }
        float[] ad = {physicsAngularDamping};
        if (ImGui.sliderFloat(I18n.get("tool.shape.physics.angular_damping") + "##phys_angular_damping",
                ad, 0.0f, 2.0f, "%.2f")) {
            physicsAngularDamping = ad[0];
            tuningChanged = true;
        }
        float[] wf = {physicsWorldFriction};
        if (ImGui.sliderFloat(I18n.get("tool.shape.physics.world_friction") + "##phys_world_friction",
                wf, 0.0f, 1.0f, "%.2f")) {
            physicsWorldFriction = wf[0];
            tuningChanged = true;
        }
        float[] wr = {physicsWorldRestitution};
        if (ImGui.sliderFloat(I18n.get("tool.shape.physics.world_restitution") + "##phys_world_restitution",
                wr, 0.0f, 1.0f, "%.2f")) {
            physicsWorldRestitution = wr[0];
            tuningChanged = true;
        }
        if (tuningChanged) applyPhysicsTuning();

        ImGui.separator();
        ImGuiSafe.text(I18n.get("tool.shape.physics.body"));
        if (n > 1) {
            String prev = "#" + (selectedIndex + 1) + " - " + I18n.get(SHAPE_NAMES[shapes.get(selectedIndex).shapeMode]);
            if (ImGui.beginCombo("##physicsBodySelect", prev)) {
                for (int i = 0; i < n; i++) {
                    if (ImGui.selectable("#" + (i + 1) + " - " + I18n.get(SHAPE_NAMES[shapes.get(i).shapeMode]), i == selectedIndex)) {
                        selectedIndex = i;
                    }
                }
                ImGui.endCombo();
            }
        } else {
            ImGuiSafe.text("#1 - " + I18n.get(SHAPE_NAMES[shapes.get(selectedIndex).shapeMode]));
        }
        ShapeData sd = shapes.get(selectedIndex);
        if (physicsScene != null) {
            ImGuiSafe.textDisabled(I18n.get("tool.shape.physics.body_params_hint"));
        }
        boolean fixed = sd.physicsFixed;
        if (ImGui.checkbox(I18n.get("tool.shape.physics.fixed_body") + "##phys_fixed_body", fixed)) {
            sd.physicsFixed = !fixed;
        }
        float[] mass = {sd.mass};
        if (ImGui.sliderFloat(I18n.get("tool.shape.physics.mass") + "##phys_mass",
                mass, 0.1f, 100.0f, "%.2f")) sd.mass = mass[0];
        float[] restitution = {sd.restitution};
        if (ImGui.sliderFloat(I18n.get("tool.shape.physics.restitution") + "##phys_restitution",
                restitution, 0.0f, 1.0f, "%.2f")) sd.restitution = restitution[0];
        float[] friction = {sd.friction};
        if (ImGui.sliderFloat(I18n.get("tool.shape.physics.friction") + "##phys_friction",
                friction, 0.0f, 1.0f, "%.2f")) sd.friction = friction[0];
        float[] linVel = {sd.initialVelX, sd.initialVelY, sd.initialVelZ};
        if (ImGui.sliderFloat3(I18n.get("tool.shape.physics.initial_velocity") + "##phys_initial_velocity",
                linVel, -20.0f, 20.0f, "%.2f")) {
            sd.initialVelX = linVel[0];
            sd.initialVelY = linVel[1];
            sd.initialVelZ = linVel[2];
        }
        float[] angVel = {sd.initialAngVelX, sd.initialAngVelY, sd.initialAngVelZ};
        if (ImGui.sliderFloat3(I18n.get("tool.shape.physics.initial_angular_velocity") + "##phys_initial_angular_velocity",
                angVel, -10.0f, 10.0f, "%.2f")) {
            sd.initialAngVelX = angVel[0];
            sd.initialAngVelY = angVel[1];
            sd.initialAngVelZ = angVel[2];
        }

    }

    @Override
    public void displayImguiOptions() {
        int n = shapes.size();
        ImGui.separator();
        if (ImGui.button(I18n.get(physicsPageOpen
                ? "tool.shape.physics.back" : "tool.shape.physics.button") + "##phys_page")) {
            if (physicsPageOpen) {
                closePhysics();
            } else {
                physicsPageOpen = true;
                physicsError = null;
            }
        }
        ImGui.separator();
        if (physicsPageOpen) {
            displayPhysicsPage();
            return;
        }
        ImGuiSafe.text(I18n.get("tool.shape.placed_count", n));
        if (n == 0) {
            ImGuiSafe.textDisabled(I18n.get("tool.shape.hint_add"));
            ImGui.separator();
            return;
        }
        if (n > 1) {
            String prev = selectedIndex >= 0
                ? "#" + (selectedIndex + 1) + " - " + I18n.get(SHAPE_NAMES[shapes.get(selectedIndex).shapeMode])
                : I18n.get("tool.shape.select_shape");
            if (ImGui.beginCombo("##shapeSelect", prev)) {
                for (int i = 0; i < n; i++) {
                    var s = shapes.get(i);
                    if (ImGui.selectable("#" + (i + 1) + " - " + I18n.get(SHAPE_NAMES[s.shapeMode]), i == selectedIndex)) {
                        selectedIndex = i;
                        lastGizmoHash = 0;
                    }
                }
                ImGui.endCombo();
            }
        }
        ImGui.separator();
        if (selectedIndex < 0 || selectedIndex >= shapes.size()) return;
        var sd = shapes.get(selectedIndex);
        if (ImGui.beginCombo("##shape", I18n.get(SHAPE_NAMES[sd.shapeMode]))) {
            for (int i = 0; i < 12; i++) {
                if (ImGui.selectable(I18n.get(SHAPE_NAMES[i]), sd.shapeMode == i)) {
                    sd.shapeMode = i;
                    lastGizmoHash = 0;
                }
            }
            ImGui.endCombo();
        }

        // 核心参数（按类型常驻）
        switch (sd.shapeMode) {
            case 0 -> {
                float[] rr = {sd.radius};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_radius"), rr, 0.5f, 16f);
                if (rr[0] != sd.radius) { sd.radius = rr[0]; lastGizmoHash = 0; }
                int[] ss = {sd.segments};
                ImGui.sliderInt(I18n.get("tool.shape.slider_segments"), ss, 4, 128);
                if (ss[0] != sd.segments) { sd.segments = ss[0]; lastGizmoHash = 0; }
            }
            case 3 -> {
                float[] rr = {sd.radius};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_radius"), rr, 0.5f, 16f);
                if (rr[0] != sd.radius) { sd.radius = rr[0]; lastGizmoHash = 0; }
                float[] hh = {sd.height};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_height"), hh, 0.5f, 32f);
                if (hh[0] != sd.height) { sd.height = hh[0]; lastGizmoHash = 0; }
                int[] ss = {sd.segments};
                ImGui.sliderInt(I18n.get("tool.shape.slider_segments"), ss, 4, 128);
                if (ss[0] != sd.segments) { sd.segments = ss[0]; lastGizmoHash = 0; }
            }
            case 4 -> {
                float[] rr = {sd.radius};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_radius"), rr, 0.5f, 16f);
                if (rr[0] != sd.radius) { sd.radius = rr[0]; lastGizmoHash = 0; }
                float[] ee = {sd.exponent};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_exponent"), ee, 0.1f, 10f);
                if (ee[0] != sd.exponent) { sd.exponent = ee[0]; lastGizmoHash = 0; }
                int[] ss = {sd.segments};
                ImGui.sliderInt(I18n.get("tool.shape.slider_segments"), ss, 4, 128);
                if (ss[0] != sd.segments) { sd.segments = ss[0]; lastGizmoHash = 0; }
            }
            case 5 -> {
                float[] rr = {sd.radius};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_radius"), rr, 0.5f, 16f);
                if (rr[0] != sd.radius) { sd.radius = rr[0]; lastGizmoHash = 0; }
                float[] hh = {sd.height};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_height"), hh, 0.5f, 32f);
                if (hh[0] != sd.height) { sd.height = hh[0]; lastGizmoHash = 0; }
                float[] ee = {sd.exponent};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_exponent"), ee, 0.1f, 10f);
                if (ee[0] != sd.exponent) { sd.exponent = ee[0]; lastGizmoHash = 0; }
                int[] ss = {sd.segments};
                ImGui.sliderInt(I18n.get("tool.shape.slider_segments"), ss, 4, 128);
                if (ss[0] != sd.segments) { sd.segments = ss[0]; lastGizmoHash = 0; }
            }
            case 6 -> {
                float[] rr = {sd.radius};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_radius"), rr, 0.5f, 16f);
                if (rr[0] != sd.radius) { sd.radius = rr[0]; lastGizmoHash = 0; }
                float[] hh = {sd.height};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_height"), hh, 0.5f, 32f);
                if (hh[0] != sd.height) { sd.height = hh[0]; lastGizmoHash = 0; }
                int[] ss = {sd.segments};
                ImGui.sliderInt(I18n.get("tool.shape.slider_segments"), ss, 4, 64);
                if (ss[0] != sd.segments) { sd.segments = ss[0]; lastGizmoHash = 0; }
            }
            case 7 -> {
                float[] rr = {sd.radius};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_radius"), rr, 0.5f, 16f);
                if (rr[0] != sd.radius) { sd.radius = rr[0]; lastGizmoHash = 0; }
                float[] ir = {sd.innerRadius};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_inner_radius"), ir, 0.1f, 15f);
                if (ir[0] != sd.innerRadius) { sd.innerRadius = ir[0]; lastGizmoHash = 0; }
                float[] hh = {sd.height};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_height"), hh, 0.5f, 32f);
                if (hh[0] != sd.height) { sd.height = hh[0]; lastGizmoHash = 0; }
                int[] ss = {sd.segments};
                ImGui.sliderInt(I18n.get("tool.shape.slider_segments"), ss, 4, 128);
                if (ss[0] != sd.segments) { sd.segments = ss[0]; lastGizmoHash = 0; }
            }
            case 8 -> {
                float[] bs = {sd.baseSize};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_base_size"), bs, 0.5f, 16f);
                if (bs[0] != sd.baseSize) { sd.baseSize = bs[0]; lastGizmoHash = 0; }
                float[] hh = {sd.height};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_height"), hh, 0.5f, 32f);
                if (hh[0] != sd.height) { sd.height = hh[0]; lastGizmoHash = 0; }
                int[] si = {sd.sides};
                ImGui.sliderInt(I18n.get("tool.shape.slider_sides"), si, 3, 16);
                if (si[0] != sd.sides) { sd.sides = si[0]; lastGizmoHash = 0; }
            }
            case 11 -> {
                float[] R = {sd.ringMajorR};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_major_radius"), R, 1f, 16f);
                if (R[0] != sd.ringMajorR) { sd.ringMajorR = R[0]; lastGizmoHash = 0; }
                float[] r2 = {sd.ringMinorR};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_minor_radius"), r2, 0.2f, 8f);
                if (r2[0] != sd.ringMinorR) { sd.ringMinorR = r2[0]; lastGizmoHash = 0; }
                int[] rs = {sd.ringSegs};
                ImGui.sliderInt(I18n.get("tool.shape.slider_ring_segments"), rs, 16, 64);
                if (rs[0] != sd.ringSegs) { sd.ringSegs = rs[0]; lastGizmoHash = 0; }
                int[] ts = {sd.ringTubeSegs};
                ImGui.sliderInt(I18n.get("tool.shape.slider_tube_segments"), ts, 8, 32);
                if (ts[0] != sd.ringTubeSegs) { sd.ringTubeSegs = ts[0]; lastGizmoHash = 0; }
            }
            case 12 -> {
                float[] tr = {sd.coneTopR};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_top_radius"), tr, 0f, 8f);
                if (tr[0] != sd.coneTopR) { sd.coneTopR = tr[0]; lastGizmoHash = 0; }
                float[] br = {sd.coneBottomR};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_bottom_radius"), br, 1f, 16f);
                if (br[0] != sd.coneBottomR) { sd.coneBottomR = br[0]; lastGizmoHash = 0; }
                float[] h = {sd.height};
                ImGui.sliderFloat(I18n.get("tool.shape.slider_height"), h, 1f, 16f);
                if (h[0] != sd.height) { sd.height = h[0]; lastGizmoHash = 0; }
                int[] cs = {sd.segments};
                ImGui.sliderInt(I18n.get("tool.shape.slider_segments"), cs, 8, 64);
                if (cs[0] != sd.segments) { sd.segments = cs[0]; lastGizmoHash = 0; }
            }
        }

        // 高级（默认折叠，可配置隐藏）：旋转 / 拉伸 / 空心
        if (TheoremConfig.isUiShowAdvanced()) {
            ImGui.separator();
            if (ImGui.collapsingHeader(I18n.get("tool.common.advanced"))) {
                if (ImGui.collapsingHeader(I18n.get("tool.shape.rotation"))) {
                    float[] pt2 = {sd.pitch};
                    ImGui.sliderFloat(I18n.get("tool.shape.slider_pitch"), pt2, -180f, 180f);
                    if (pt2[0] != sd.pitch) { sd.pitch = pt2[0]; lastGizmoHash = 0; }
                    float[] yw2 = {sd.yaw};
                    ImGui.sliderFloat(I18n.get("tool.shape.slider_yaw"), yw2, -180f, 180f);
                    if (yw2[0] != sd.yaw) { sd.yaw = yw2[0]; lastGizmoHash = 0; }
                    float[] rl = {sd.roll};
                    ImGui.sliderFloat(I18n.get("tool.shape.slider_roll"), rl, -180f, 180f);
                    if (rl[0] != sd.roll) { sd.roll = rl[0]; lastGizmoHash = 0; }
                }
                if (sd.splitAxes) {
                    if (ImGui.collapsingHeader(I18n.get("tool.shape.per_axis"))) {
                        float[] sx = {sd.stretchX};
                        ImGui.sliderFloat(I18n.get("tool.shape.stretch_x"), sx, 0.1f, 5f);
                        if (sx[0] != sd.stretchX) { sd.stretchX = sx[0]; lastGizmoHash = 0; }
                        float[] sy = {sd.stretchY};
                        ImGui.sliderFloat(I18n.get("tool.shape.stretch_y"), sy, 0.1f, 5f);
                        if (sy[0] != sd.stretchY) { sd.stretchY = sy[0]; lastGizmoHash = 0; }
                        float[] sz = {sd.stretchZ};
                        ImGui.sliderFloat(I18n.get("tool.shape.stretch_z"), sz, 0.1f, 5f);
                        if (sz[0] != sd.stretchZ) { sd.stretchZ = sz[0]; lastGizmoHash = 0; }
                    }
                } else {
                    float[] sc = {sd.stretchX};
                    ImGui.sliderFloat(I18n.get("tool.shape.scale"), sc, 0.1f, 5f);
                    if (sc[0] != sd.stretchX) { sd.stretchX = sd.stretchY = sd.stretchZ = sc[0]; lastGizmoHash = 0; }
                }
                boolean spl = sd.splitAxes;
                if (ImGui.checkbox(I18n.get("tool.shape.split_axes"), spl)) sd.splitAxes = !spl;

                if (sd.shapeMode != 7) {
                    boolean hl = sd.hollow;
                    if (ImGui.checkbox(I18n.get("tool.shape.hollow"), hl)) sd.hollow = !hl;
                    if (sd.hollow) {
                        int[] ht = {sd.hollowThickness};
                        ImGui.sliderInt(I18n.get("tool.shape.hollow_thickness"), ht, 1, 8);
                        if (ht[0] != sd.hollowThickness) { sd.hollowThickness = ht[0]; lastGizmoHash = 0; }
                    }
                }
            }
        }

        if (TheoremConfig.isUiShowKeepOnExecute()) {
            ImGui.separator();
            renderKeepOnExecuteCheckbox();
        }

        // 变体选择：折叠菜单 + 配置开关 + 色板由 VariantSelector 统一处理。
        // 预设控件放在展开区**内部**（折叠时一并隐藏，与其他工具收起时的观感一致）。
        renderVariantToggles("shape", () -> presetWidget.displayImGui());

        if (TheoremConfig.isUiShowDebug() && ImGui.collapsingHeader(I18n.get("tool.common.debug"))) {
            renderDebugSection(true);
        }
    }

    @Override
    protected String debugContextLine() {
        if (selectedIndex < 0 || selectedIndex >= shapes.size()) return I18n.get("tool.shape.name");
        var sd = shapes.get(selectedIndex);
        return I18n.get("tool.shape.name") + " | " + I18n.get(SHAPE_NAMES[sd.shapeMode])
            + " | " + I18n.get("tool.shape.slider_radius") + " " + String.format("%.1f", sd.radius);
    }

    @Override
    public UserAction.ActionResult callAction(UserAction action, Object data) {
        // 物理控制页打开时冻结形状编辑：不允许新增/移动 gizmo、删除形状或 ENTER 体素化。
        // ESC 等未列出的动作仍交给 Axiom 处理，因此可以正常退出工具。
        if (physicsPageOpen) {
            switch (action) {
                // 注意不要拦截 LEFT_MOUSE：Axiom 默认用左键拖动旋转相机，且 EditorUI 在
                // UserAction.LEFT_MOUSE 返回 USED_STOP 时会跳过后续的相机旋转初始化。
                // 右键仍拦截，避免物理页打开时误触"使用工具"添加形状；Ctrl+右键平移
                // 走的是 PAN_CAMERA 分支，不经过这里的 RIGHT_MOUSE。
                case RIGHT_MOUSE, ENTER, DELETE, UNDO, REDO -> {
                    return UserAction.ActionResult.USED_STOP;
                }
                default -> { }
            }
        }
        switch(action){case LEFT_MOUSE->{if(gizmoList.leftClick())return UserAction.ActionResult.USED_STOP;}
        case RIGHT_MOUSE->{var hit=Tool.raycastBlock();if(hit!=null){gizmoList.addGizmo(Vec3.atCenterOf(hit.getBlockPos()));var sd=new ShapeData(selectedIndex>=0&&selectedIndex<shapes.size()?shapes.get(selectedIndex).shapeMode:0);shapes.add(sd);selectedIndex=shapes.size()-1;onGizmosChanged();}return UserAction.ActionResult.USED_STOP;}
        // UNDO/REDO/DELETE 全部走基类：真的改动了才消费事件，否则落到末尾的 NOT_HANDLED，
        // 交给 Axiom 撤销世界修改（并触发 ShapeToolUndoOp 还原控制点与形状参数）。
        //
        // 老实现用「前后 size 比较」当判据：拖动控制点产生的是 MoveGizmo，撤销它 size 不变，
        // 于是里层的 gizmoList.undo() 已经执行、外层却返回 NOT_HANDLED，Axiom 接着又撤一次
        // 世界修改 —— 一次 Ctrl+Z 撤掉了两样东西。
        case UNDO->{if(undoGizmos()){syncShapesToGizmos();return UserAction.ActionResult.USED_STOP;}}
        case REDO->{if(redoGizmos()){syncShapesToGizmos();return UserAction.ActionResult.USED_STOP;}}
        // 删除「UI 里选中的那一个」：先把 GizmoList 的选中项对准 selectedIndex 再删，然后同步
        // 移除对应的 ShapeData。老实现删的是「最后添加的那个」控制点、却从 shapes 里删
        // selectedIndex 那一项，两者会错位；而且 while(size==gs) undo() 在历史为空时是死循环。
        case DELETE->{if(selectedIndex>=0&&selectedIndex<shapes.size()){gizmoList.setActiveGizmo(selectedIndex);if(deleteGizmo()){shapes.remove(selectedIndex);syncShapesToGizmos();return UserAction.ActionResult.USED_STOP;}}}
        case ENTER->{if(executeVoxel(new ShapeToolUndoOp())){if(keepOnExecute){dropGizmoHistory();}else{clearGizmosAndHistory();shapes.clear();selectedIndex=-1;}}return UserAction.ActionResult.USED_STOP;}
        default->{return UserAction.ActionResult.NOT_HANDLED;}}
        return UserAction.ActionResult.NOT_HANDLED;
    }

    @Override public void reset() { closePhysics(); onGizmosChanged(); }
    @Override public void toolDeselected() { closePhysics(); }

    /**
     * 撤销世界修改时恢复形状的控制点与全部形状参数。
     *
     * <p>控制点由基类 {@link GizmoSnapshotUndoOp} 统一快照与重建（不再走
     * {@code ToolManager.getCurrentTool()}，切走工具后撤销一样能还原）；这里只补形状参数。
     */
    private class ShapeToolUndoOp extends GizmoSnapshotUndoOp {
        private final List<ShapeData> shapesSnap;
        private final int selectedIdx;

        ShapeToolUndoOp() {
            super();
            this.shapesSnap = new ArrayList<>();
            for (var s : shapes) {
                this.shapesSnap.add(s.copy());
            }
            this.selectedIdx = selectedIndex;
        }

        @Override
        protected void restoreToolState() {
            shapes.clear();
            shapes.addAll(shapesSnap);
            selectedIndex = selectedIdx;
        }
    }
}
