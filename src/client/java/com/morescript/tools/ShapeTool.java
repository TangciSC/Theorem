package com.morescript.tools;

import java.util.*;
import net.minecraft.world.InteractionResult;

import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.tools.Tool;
import com.moulberry.axiom.tools.ToolManager;
import com.moulberry.axiom.world_modification.undo.AdditionalUndoOperation;

import com.github.quickhull3d.Point3d;

import com.morescript.tools.shared.ToolPresetWidget;
import com.morescript.tools.shared.VoxelizationHelper;
import com.morescript.tools.shared.WireframeUtils;
import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptConfig;

import com.morescript.ui.ImGuiSafe;
import imgui.moulberry92.ImGui;

import net.minecraft.nbt.CompoundTag;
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
    }

    private static class MeshResult { final Point3d[] vertices; final int[][] faces; MeshResult(Point3d[] v, int[][] f) { vertices = v; faces = f; } }

    private final List<ShapeData> shapes = new ArrayList<>();

    public ShapeTool(char iconChar) { super(iconChar); }
    private int[] shapeVertexCounts;
    private Point3d[] cachedHollowVertices; private int[][] cachedHollowFaces;

    private int selectedIndex = -1;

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
        gizmoList.updateGizmos(ctx); gizmoList.renderGizmos(ctx); drawWireframe(ctx);
        var hit = Tool.raycastBlock(); if (hit != null) Tool.renderRaycastOverlay(ctx, hit);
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
        float lw = MoreScriptConfig.getWireframeLineWidth();
        WireframeUtils.renderThickEdges(ctx, vertices, edges, r, g, b, r, g, b, 0.35f, lw);
    }

    private void drawWireframe(AxiomWorldRenderContext ctx) {
        computeMesh();
        if (cachedVertices == null || cachedFaces == null) return;
        if (shapes.isEmpty() || shapeVertexCounts == null) return;

        boolean simplify = MoreScriptConfig.isSimplifyWireframe();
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

        float lw = MoreScriptConfig.getWireframeLineWidth();
        float ar = MoreScriptConfig.getWireColorR(), ag = MoreScriptConfig.getWireColorG(), ab = MoreScriptConfig.getWireColorB();
        float ir = MoreScriptConfig.getWireInactiveR(), ig = MoreScriptConfig.getWireInactiveG(), ib = MoreScriptConfig.getWireInactiveB();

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
        boolean simplify = MoreScriptConfig.isSimplifyWireframe();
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
        for (int ti = 0; ti < slices; ti++) { int nt = (ti+1)%slices; fs.add(new int[]{0,2+ti,2+nt}); }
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
        for(int ti=0;ti<slices;ti++){int nt=(ti+1)%slices;fs.add(new int[]{0,2+ti,2+nt});}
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

        int topRing0=topApex+1; for(int ti=0;ti<segs;ti++){int nt=(ti+1)%segs;fs.add(new int[]{topApex,topRing0+ti,topRing0+nt});}
        int ringCount=hemiSegs*2; for(int ri=0;ri<ringCount-1;ri++){int ra=topRing0+ri*segs,rb=ra+segs;for(int ti=0;ti<segs;ti++){int nt=(ti+1)%segs;fs.add(new int[]{ra+ti,ra+nt,rb+nt,rb+ti});}}
        int botRing0=topRing0+(ringCount-1)*segs; for(int ti=0;ti<segs;ti++){int nt=(ti+1)%segs;fs.add(new int[]{botApex,botRing0+nt,botRing0+ti});}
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
        if(topR>0.001){for(int i=0;i<segs;i++){int n=(i+1)%segs;fs.add(new int[]{0,topS+i,topS+n});}}else{for(int i=0;i<segs;i++){int n=(i+1)%segs;fs.add(new int[]{0,botS+i,botS+n});}}
        for(int i=0;i<segs;i++){int n=(i+1)%segs;fs.add(new int[]{1,botS+n,botS+i});}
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

    @Override
    public void displayImguiOptions() {
        int n = shapes.size();
        ImGui.separator();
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
        if (MoreScriptConfig.isUiShowAdvanced()) {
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

        if (MoreScriptConfig.isUiShowKeepOnExecute()) {
            ImGui.separator();
            renderKeepOnExecuteCheckbox();
        }

        // 变体选择：折叠菜单 + 配置开关 + 色板由 VariantSelector 统一处理。
        // 预设控件放在展开区**内部**（折叠时一并隐藏，与其他工具收起时的观感一致）。
        renderVariantToggles("shape", () -> presetWidget.displayImGui());

        if (MoreScriptConfig.isUiShowDebug() && ImGui.collapsingHeader(I18n.get("tool.common.debug"))) {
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

    @Override public void reset() { onGizmosChanged(); }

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
                ShapeData copy = new ShapeData(s.shapeMode);
                copy.radius = s.radius; copy.height = s.height; copy.exponent = s.exponent;
                copy.innerRadius = s.innerRadius; copy.capHeight = s.capHeight; copy.baseSize = s.baseSize;
                copy.sides = s.sides; copy.segments = s.segments;
                copy.ringMajorR = s.ringMajorR; copy.ringMinorR = s.ringMinorR;
                copy.ringSegs = s.ringSegs; copy.ringTubeSegs = s.ringTubeSegs;
                copy.coneTopR = s.coneTopR; copy.coneBottomR = s.coneBottomR;
                copy.pitch = s.pitch; copy.yaw = s.yaw; copy.roll = s.roll;
                copy.stretchX = s.stretchX; copy.stretchY = s.stretchY; copy.stretchZ = s.stretchZ;
                copy.splitAxes = s.splitAxes; copy.hollow = s.hollow; copy.hollowThickness = s.hollowThickness;
                this.shapesSnap.add(copy);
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
