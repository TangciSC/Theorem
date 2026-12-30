package com.morescript.tools.geonodes.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 网格算法（几何节点系统的纯算法层）：图元生成、三角化、线性细分、Catmull-Clark 表面细分、
 * 变换、合并、拓扑校验。
 *
 * <p><b>纯函数约定</b>：只依赖 {@code java.*} 与同包 core 类型；不 import Minecraft / ImGui / Axiom。
 * 所有方法返回新 {@link Mesh}（`level=0` 等无操作场景直接返回输入本身，遵循 Mesh 的不可变约定）；
 * 不就地修改输入。输入为 {@code null} 时返回 {@link Mesh#EMPTY}（节点链路里“空几何”是常态，不抛异常）。
 *
 * <p><b>属性域策略总览</b>（MVP 只有 position，以下为 Phase 2 属性系统预留的完整规则）：
 * <ul>
 *   <li>{@link #triangulate}：POINT 属性保留；CORNER/EDGE/FACE 属性丢弃（三角化改变角/面/边的
 *       元素身份与数量，MVP 尚无这些属性，Phase 2 需要时再做重采样）。</li>
 *   <li>{@link #subdivide}：POINT/CORNER 的 FLOAT/VECTOR/COLOR 线性插值；INT/BOOL 沿用来源角
 *       （或来源顶点）的原值，避免布尔/整型被“插成小数”；EDGE/FACE 属性按父元素复制到子元素。</li>
 *   <li>{@link #transform}：拓扑/属性原样保留，只改 positions。</li>
 *   <li>{@link #join}：只保留所有输入共有且域/类型一致的属性，其余丢弃并写入 warnings。</li>
 *   <li>{@link #subdivisionSurface}：POINT 的 FLOAT/VECTOR/COLOR 用 Catmull-Clark 权重重采样，
 *       INT/BOOL 沿用来源顶点；其它域暂时丢弃（Phase 2 TODO）。</li>
 * </ul>
 *
 * <p>坐标约定：单位 = 1 方块，Y-up（Minecraft 习惯），图元以原点为中心。
 */
public final class MeshOps {

    private MeshOps() {
    }

    /** 线性细分最大层数（每层面数 ×4，防止误传大数字炸内存）。 */
    public static final int MAX_SUBDIVIDE_LEVEL = 6;

    /** Catmull-Clark 最大层数（每层面数 ×4，同上）。 */
    public static final int MAX_SURFACE_LEVEL = 6;

    /** 退化面判定阈值：Newell 面积小于该值视为退化（单位²，覆盖 MVP 的方块级尺度）。 */
    private static final float DEGENERATE_AREA_EPS = 1e-9f;

    /** validate 最多报告的问题条数（避免异常网格刷爆日志/警告面板）。 */
    private static final int MAX_ISSUES = 100;

    // 细分时新角（CORNER）的来源标记：来自原角 / 来自边的两个角 / 来自面中心。
    private static final int CORNER_SRC_VERTEX = 0;
    private static final int CORNER_SRC_EDGE = 1;
    private static final int CORNER_SRC_FACE = 2;

    // ==================================================================
    // 图元
    // ==================================================================

    /** 立方体表面格点数的单轴上限（[2,64]，越界 clamp；防止误传大数字炸内存）。 */
    public static final int MAX_CUBE_VERTICES = 64;

    /**
     * 立方体（旧签名兼容，等价于 {@link #cube(float, float, float, int, int, int)
     * cube(sx, sy, sz, 2, 2, 2)}）：8 顶点 / 6 四边形面 / 12 边，以原点为中心。
     *
     * <p>尺寸参数是<b>整边长</b>（与 Blender 的 {@code size} 语义一致：{@code cube(1,1,1)} 的包围盒是
     * [-0.5, 0.5]）。负尺寸取绝对值（负缩放会翻转绕序，图元生成阶段直接规范化）。
     * 带 CORNER 域 {@code "uv"} 属性（见 6 参重载的注释）。
     */
    public static Mesh cube(float sx, float sy, float sz) {
        return cube(sx, sy, sz, 2, 2, 2);
    }

    /**
     * 立方体（表面细分格，Blender 5.3 Cube 节点语义）：每个轴向的顶点数可配，
     * 顶点是立方体<b>表面</b>的唯一格点，六个面的网格共享棱/角顶点（闭合流形，无重复顶点）。
     *
     * <p>规则：
     * <ul>
     *   <li>{@code verticesX/Y/Z ∈ [2, 64]}，越界 clamp（{@link #MAX_CUBE_VERTICES}）；</li>
     *   <li>位置：{@code x_i = -sx/2 + sx*i/(vx-1)}（i∈[0,vx-1]），y/z 同理；尺寸取绝对值
     *       （负尺寸会翻转绕序，图元阶段直接规范化，保证有向体积 = |sx*sy*sz| &gt; 0）；</li>
     *   <li>顶点数 = {@code vx*vy*vz - max(0,vx-2)*max(0,vy-2)*max(0,vz-2)}（只保留表面格点）；</li>
     *   <li>面数 = {@code 2[(vx-1)(vy-1) + (vy-1)(vz-1) + (vz-1)(vx-1)]}，
     *       边数满足球面欧拉公式 V-E+F = 2；</li>
     *   <li>六个面的四边形<b>绕序全部朝外</b>：面法线 · 面质心 &gt; 0，有向体积 = sx*sy*sz &gt; 0
     *       （用 {@link #signedVolume(Mesh)} 校验）；</li>
     *   <li>UV 属性：{@code Attribute("uv", VECTOR, CORNER, float[3*C])}，每个角存 {@code (u,v,0)}，
     *       六个面各自铺满 0..1（面局部参数化：u 沿该面第一条边方向、v 沿第二条边方向，
     *       (0,0) 在该面局部原点）。构建期直接逐角算，供贴图类节点/UV 展开复用。</li>
     * </ul>
     *
     * <p>顶点顺序：按 x-、x+、y-、y+、z-、z+ 的面顺序遍历各面局部格点，
     * 用 {@code LinkedHashMap<(i,j,k) → index>} 首次出现即分配下标（顺序稳定、可复现）。
     * 六个面的局部方向 (du, dv) 均满足 {@code du × dv = 朝外法线}，四边形角序
     * {@code (u,v) → (u+1,v) → (u+1,v+1) → (u,v+1)}，因此整体逆时针朝外。
     */
    public static Mesh cube(float sx, float sy, float sz, int verticesX, int verticesY, int verticesZ) {
        int vx = clampInt(verticesX, 2, MAX_CUBE_VERTICES);
        int vy = clampInt(verticesY, 2, MAX_CUBE_VERTICES);
        int vz = clampInt(verticesZ, 2, MAX_CUBE_VERTICES);
        float hx = Math.abs(sx) * 0.5f;
        float hy = Math.abs(sy) * 0.5f;
        float hz = Math.abs(sz) * 0.5f;
        float[] xs = new float[vx];
        float[] ys = new float[vy];
        float[] zs = new float[vz];
        for (int i = 0; i < vx; i++) xs[i] = -hx + 2f * hx * i / (vx - 1);
        for (int j = 0; j < vy; j++) ys[j] = -hy + 2f * hy * j / (vy - 1);
        for (int k = 0; k < vz; k++) zs[k] = -hz + 2f * hz * k / (vz - 1);

        MeshBuilder b = new MeshBuilder();
        LinkedHashMap<Long, Integer> lattice = new LinkedHashMap<>();
        int faceCount = 2 * ((vx - 1) * (vy - 1) + (vy - 1) * (vz - 1) + (vz - 1) * (vx - 1));
        // UV：每个角 (u,v,0)；面数已确定，直接按 4 角/面分配
        float[] uv = new float[faceCount * 4 * 3];
        int uvPos = 0;

        // 六个面：origin（格点坐标）+ du + dv（du × dv = 朝外法线）+ 两方向的段数 nu/nv
        uvPos = addCubeFace(b, lattice, xs, ys, zs, uv, uvPos,
                0, 0, 0, 0, 0, 1, 0, 1, 0, vz - 1, vy - 1);              // x-：du=+Z, dv=+Y
        uvPos = addCubeFace(b, lattice, xs, ys, zs, uv, uvPos,
                vx - 1, 0, 0, 0, 1, 0, 0, 0, 1, vy - 1, vz - 1);          // x+：du=+Y, dv=+Z
        uvPos = addCubeFace(b, lattice, xs, ys, zs, uv, uvPos,
                0, 0, 0, 1, 0, 0, 0, 0, 1, vx - 1, vz - 1);               // y-：du=+X, dv=+Z
        uvPos = addCubeFace(b, lattice, xs, ys, zs, uv, uvPos,
                0, vy - 1, 0, 0, 0, 1, 1, 0, 0, vz - 1, vx - 1);          // y+：du=+Z, dv=+X
        uvPos = addCubeFace(b, lattice, xs, ys, zs, uv, uvPos,
                0, 0, 0, 0, 1, 0, 1, 0, 0, vy - 1, vx - 1);               // z-：du=+Y, dv=+X
        uvPos = addCubeFace(b, lattice, xs, ys, zs, uv, uvPos,
                0, 0, vz - 1, 1, 0, 0, 0, 1, 0, vx - 1, vy - 1);          // z+：du=+X, dv=+Y
        if (uvPos != uv.length) {
            // 内部一致性保护：UV 数组应被恰好写满（面数公式或角序不一致时会命中）
            throw new IllegalStateException("cube UV 数据长度不符: " + uvPos + "/" + uv.length);
        }
        b.addAttribute(new Attribute("uv", AttributeType.VECTOR, AttributeDomain.CORNER, uv));
        return b.build();
    }

    /**
     * 立方体的一个面：先按 (u,v) 行优先插入该面的格点（首次出现才建顶点，棱/角顶点自动复用），
     * 再生成四边形并逐角写入 0..1 的面局部 UV。
     *
     * @return 更新后的 UV 写指针
     */
    private static int addCubeFace(MeshBuilder b, LinkedHashMap<Long, Integer> lattice,
                                   float[] xs, float[] ys, float[] zs,
                                   float[] uv, int uvPos,
                                   int oi, int oj, int ok, int di, int dj, int dk,
                                   int ei, int ej, int ek, int nu, int nv) {
        for (int u = 0; u <= nu; u++) {
            for (int v = 0; v <= nv; v++) {
                cubeLatticeVertex(b, lattice, xs, ys, zs,
                        oi + u * di + v * ei, oj + u * dj + v * ej, ok + u * dk + v * ek);
            }
        }
        // du × dv 朝外 ⇒ (u,v) → (u+1,v) → (u+1,v+1) → (u,v+1) 为逆时针（右手法则朝外）
        for (int u = 0; u < nu; u++) {
            for (int v = 0; v < nv; v++) {
                int a = cubeLatticeVertex(b, lattice, xs, ys, zs,
                        oi + u * di + v * ei, oj + u * dj + v * ej, ok + u * dk + v * ek);
                int c1 = cubeLatticeVertex(b, lattice, xs, ys, zs,
                        oi + (u + 1) * di + v * ei, oj + (u + 1) * dj + v * ej, ok + (u + 1) * dk + v * ek);
                int c2 = cubeLatticeVertex(b, lattice, xs, ys, zs,
                        oi + (u + 1) * di + (v + 1) * ei, oj + (u + 1) * dj + (v + 1) * ej,
                        ok + (u + 1) * dk + (v + 1) * ek);
                int c3 = cubeLatticeVertex(b, lattice, xs, ys, zs,
                        oi + u * di + (v + 1) * ei, oj + u * dj + (v + 1) * ej, ok + u * dk + (v + 1) * ek);
                b.addQuad(a, c1, c2, c3);
                float u0 = (float) u / nu, u1 = (float) (u + 1) / nu;
                float v0 = (float) v / nv, v1 = (float) (v + 1) / nv;
                uv[uvPos++] = u0; uv[uvPos++] = v0; uv[uvPos++] = 0f;
                uv[uvPos++] = u1; uv[uvPos++] = v0; uv[uvPos++] = 0f;
                uv[uvPos++] = u1; uv[uvPos++] = v1; uv[uvPos++] = 0f;
                uv[uvPos++] = u0; uv[uvPos++] = v1; uv[uvPos++] = 0f;
            }
        }
        return uvPos;
    }

    /** 取/建立方体表面格点 (i,j,k) 的顶点（LinkedHashMap 去重，顺序稳定）。 */
    private static int cubeLatticeVertex(MeshBuilder b, LinkedHashMap<Long, Integer> lattice,
                                         float[] xs, float[] ys, float[] zs, int i, int j, int k) {
        // i/j/k ∈ [0,63]（clamp 保证），每轴 6 bit 打包成 key
        long key = ((long) i << 12) | ((long) j << 6) | k;
        Integer got = lattice.get(key);
        if (got != null) return got;
        int idx = b.vertexCount();
        b.addVertex(xs[i], ys[j], zs[k]);
        lattice.put(key, idx);
        return idx;
    }

    private static int clampInt(int value, int min, int max) {
        return value < min ? min : Math.min(value, max);
    }

    /**
     * 栅格：铺在水平面（XZ 平面，Y=0）上的规则四边形网格，以原点为中心，法线朝 +Y。
     *
     * <p>参数：{@code sizeX}/{@code sizeY} 是<b>整边长</b>（X 方向 / Z 方向），
     * {@code verticesX}/{@code verticesY} 是 X/Z 方向的顶点数（所以面数 = (vx-1)*(vy-1)）。
     * 顶点数 &lt;2 时按 2 处理；上限 1024（避免误传超大值导致 OOM，节点控件本身有更小上限）。
     * 尺寸取绝对值（与 {@link #cube} 一致）。
     *
     * <p>Minecraft 约定：Y 是高度轴，所以“栅格”铺在 XZ 而不是 Blender 的 XY 平面。
     */
    public static Mesh grid(float sizeX, float sizeY, int verticesX, int verticesY) {
        int vx = Math.max(2, Math.min(1024, verticesX));
        int vy = Math.max(2, Math.min(1024, verticesY));
        float halfX = Math.abs(sizeX) * 0.5f;
        float halfZ = Math.abs(sizeY) * 0.5f;
        MeshBuilder b = new MeshBuilder();
        int[][] idx = new int[vx][vy];
        for (int ix = 0; ix < vx; ix++) {
            float x = -halfX + (2f * halfX) * ix / (vx - 1);
            for (int iy = 0; iy < vy; iy++) {
                float z = -halfZ + (2f * halfZ) * iy / (vy - 1);
                idx[ix][iy] = b.addVertex(x, 0f, z);
            }
        }
        // 逆时针绕序（从 +Y 俯视）：(i,j) → (i,j+1) → (i+1,j+1) → (i+1,j)
        for (int ix = 0; ix < vx - 1; ix++) {
            for (int iy = 0; iy < vy - 1; iy++) {
                b.addQuad(idx[ix][iy], idx[ix][iy + 1], idx[ix + 1][iy + 1], idx[ix + 1][iy]);
            }
        }
        return b.build();
    }

    /**
     * 网格直线：{@code count} 个顶点 + {@code count-1} 条边，无面。
     *
     * <p>顶点 k 的位置 = {@code start + offset * k}（k=0..count-1）。有面网格才有“三角化/细分”的意义，
     * 直线用 {@link MeshBuilder#addEdge} 显式挂边；{@code validate} 对无面的线边（0 个面引用）不报问题。
     * {@code count <= 0} 返回空网格；{@code start}/{@code offset} 为 null 或长度 &lt;3 抛
     * {@link IllegalArgumentException}（编程错误，不静默兜底）。
     */
    public static Mesh line(int count, float[] start, float[] offset) {
        if (start == null || start.length < 3 || offset == null || offset.length < 3) {
            throw new IllegalArgumentException("line 的 start/offset 必须是长度 >=3 的 float[]");
        }
        int n = Math.max(0, Math.min(1_000_000, count));
        if (n == 0) return Mesh.EMPTY;
        MeshBuilder b = new MeshBuilder();
        int prev = -1;
        for (int k = 0; k < n; k++) {
            int cur = b.addVertex(start[0] + offset[0] * k,
                    start[1] + offset[1] * k,
                    start[2] + offset[2] * k);
            if (prev >= 0) b.addEdge(prev, cur);
            prev = cur;
        }
        return b.build();
    }

    // ==================================================================
    // 几何量（朝向 / 体积）
    // ==================================================================

    /**
     * 有向体积（闭合网格，单位³）：用散度定理对每个面做扇形三角拆分后累加
     * {@code V = (1/6) Σ det(a, b, c)}（a/b/c 为三角形顶点，按面绕序取序）。
     *
     * <p>用途：朝向 / 自检。面绕序朝外（逆时针、右手法则）时结果为正，绕序翻转为负；
     * 本类的图元与细分都保证朝外，所以 {@code signedVolume(mesh) > 0} 可直接做朝向校验。
     * 退化面（面积 ≈ 0）贡献 0。
     *
     * <p><b>开放/非闭合网格</b>得到的是近似值（把边界当“开口”，会偏小或失真；
     * 例如 XZ 平面上过原点的 {@link #grid} 为 0）；{@code null}/无面网格返回 0。
     * 本方法只做几何量报告，不抛异常、不校验闭合性（闭合性由 {@link #validate} 负责）。
     */
    public static float signedVolume(Mesh mesh) {
        if (mesh == null || mesh.faceCount() == 0) return 0f;
        float[] pos = mesh.positionsRaw();
        int[] cv = mesh.cornerVertsRaw();
        int[] fo = mesh.faceOffsetsRaw();
        int faceCount = mesh.faceCount();
        double vol = 0.0;
        for (int f = 0; f < faceCount; f++) {
            int s = fo[f], n = fo[f + 1] - s;
            int a = cv[s] * 3;
            double ax = pos[a], ay = pos[a + 1], az = pos[a + 2];
            for (int k = 1; k < n - 1; k++) {
                int b = cv[s + k] * 3;
                int c = cv[s + k + 1] * 3;
                double bx = pos[b], by = pos[b + 1], bz = pos[b + 2];
                double cx = pos[c], cy = pos[c + 1], cz = pos[c + 2];
                // det(a, b, c) = a · (b × c)
                vol += ax * (by * cz - bz * cy) + ay * (bz * cx - bx * cz) + az * (bx * cy - by * cx);
            }
        }
        return (float) (vol / 6.0);
    }

    // ==================================================================
    // 三角化
    // ==================================================================

    /**
     * 多边形 → 三角形（扇形三角化，与旧 ShapeTool.triangulate 同思路：以面首角为扇心，
     * 连接 (c0, ci, ci+1)）。
     *
     * <p>顶点与位置不变（顶点下标保持原序），只重写面/边：
     * <ul>
     *   <li>每条边被 fan 三角形覆盖后仍由 {@link MeshBuilder} 派生，另外新增扇形对角线；</li>
     *   <li>原来的无面线边（显式边）原样保留；</li>
     *   <li><b>属性策略</b>：POINT 属性保留（顶点集合/顺序不变）；CORNER/FACE/EDGE 属性丢弃
     *       ——三角化改变了面数、角数与边数（新增对角线），这三类属性的元素身份无法一一对应。
     *       MVP 只有 position（内置），所以当前实际不丢任何数据；Phase 2 若需要，可在本方法里做
     *       角属性按面重采样、面属性复制到子三角。</li>
     * </ul>
     * 无面网格直接返回输入本身（无可三角化内容）。
     */
    public static Mesh triangulate(Mesh mesh) {
        if (mesh == null || mesh.isEmpty()) return Mesh.EMPTY;
        int V = mesh.vertexCount();
        int F = mesh.faceCount();
        if (F == 0) return mesh;
        float[] pos = mesh.positionsRaw();
        int[] cv = mesh.cornerVertsRaw();
        int[] fo = mesh.faceOffsetsRaw();
        int[] ev = mesh.edgeVertsRaw();

        MeshBuilder b = new MeshBuilder();
        for (int v = 0; v < V; v++) {
            b.addVertex(pos[v * 3], pos[v * 3 + 1], pos[v * 3 + 2]);
        }
        for (int f = 0; f < F; f++) {
            int s = fo[f], n = fo[f + 1] - s;
            for (int k = 1; k < n - 1; k++) {
                b.addTriangle(cv[s], cv[s + k], cv[s + k + 1]);
            }
        }
        // 保留原网格里“不参与任何面”的线边（面边会被上面的三角形自动派生，重复添加也无害，这里只补线边）
        boolean[] faceEdge = faceEdgeFlags(mesh);
        for (int e = 0; e < mesh.edgeCount(); e++) {
            if (!faceEdge[e]) b.addEdge(ev[e * 2], ev[e * 2 + 1]);
        }
        Mesh out = b.build();
        // POINT 属性保留；CORNER/EDGE/FACE 属性丢弃（见方法注释）
        for (Attribute a : mesh.attributes().all()) {
            if (a.domain() == AttributeDomain.POINT) out = out.withAttribute(a.copy());
        }
        return out;
    }

    // ==================================================================
    // 线性细分（Blender Subdivide Mesh 语义）
    // ==================================================================

    /**
     * 线性细分：{@code level} 次迭代（0..{@value #MAX_SUBDIVIDE_LEVEL}，越界 clamp；0 = 原样返回）。
     *
     * <p>一次细分（见 {@link #subdivideOnce}）：
     * <ul>
     *   <li>三角形 → 4 个三角形（3 个边中点，标准 1 分 4 拓扑）；</li>
     *   <li>四边形 → 4 个四边形（4 个边中点 + 1 个面中心）；</li>
     *   <li>n 边形（n≥5）→ 先扇形三角化成 n-2 个三角形，再各自 1 分 4
     *       （得到 4(n-2) 个三角形；“n 边形一次拆 n 个四边形”的 Blender 变体不做，保持实现简单、
     *       与架构 D11 的“线性 Subdivide Mesh”一致）。</li>
     * </ul>
     *
     * <p><b>位置</b>：全部线性插值 —— 边中点 = 两端点平均；四边形面中心 = 4 角平均。
     * <p><b>属性</b>：
     * <ul>
     *   <li>POINT：FLOAT/VECTOR/COLOR 线性插值（边中点=两端点均值，面中心=角点均值）；
     *       INT/BOOL 沿用来源顶点原值（边中点取规范序首个端点 {@code edgeVerts[2e]}，面中心取首角顶点）。</li>
     *   <li>CORNER：FLOAT/VECTOR/COLOR 沿角插值（原角保留原值；边中点角取该边两角均值；
     *       四边形面中心角取该面全部角均值）；INT/BOOL 沿用来源角原值（边中点角取边的起始角，
     *       面中心角取面首角）——布尔/整型不做“插值成小数”，避免语义漂移。</li>
     *   <li>EDGE：父边值复制到两条子半边（没有天然插值参数，线性细分的通行做法）；
     *       FACE：父面值复制到全部子面。</li>
     * </ul>
     * <p>线网格（无面）不细分（原样返回；细分线边属于 TODO，MVP 的 mesh_line 不需要）。
     */
    public static Mesh subdivide(Mesh mesh, int level) {
        if (mesh == null || mesh.isEmpty()) return Mesh.EMPTY;
        int lv = Math.max(0, Math.min(MAX_SUBDIVIDE_LEVEL, level));
        Mesh cur = mesh;
        for (int i = 0; i < lv; i++) cur = subdivideOnce(cur);
        return cur;
    }

    /** 一次线性细分（三角形 1→4、四边形 1→4、n 边形先 fan 三角化再 1→4）。 */
    private static Mesh subdivideOnce(Mesh mesh) {
        final int V = mesh.vertexCount();
        final int E = mesh.edgeCount();
        final int F = mesh.faceCount();
        if (F == 0) return mesh; // 无面（线/点）：不细分线边，原样返回

        final float[] pos = mesh.positionsRaw();
        final int[] cv = mesh.cornerVertsRaw();
        final int[] fo = mesh.faceOffsetsRaw();
        final int[] ev = mesh.edgeVertsRaw();
        final int[] ce = mesh.cornerEdgesRaw();

        // 新顶点来源（用于属性插值）：0=原顶点、1=边中点(a,b)、2=四边形面中心(face)
        // 容量上界：原顶点 + 原边中点 + n 边形扇形三角化新增的对角线中点 + 四边形面中心
        int extraDiagonalPoints = 0;
        for (int f = 0; f < F; f++) {
            int n = fo[f + 1] - fo[f];
            if (n >= 5) extraDiagonalPoints += n - 3;
        }
        final int cap = V + E + extraDiagonalPoints + F;
        final byte[] pKind = new byte[cap];
        final int[] pA = new int[cap];
        final int[] pB = new int[cap];
        for (int v = 0; v < V; v++) pA[v] = v;

        MeshBuilder b = new MeshBuilder();
        for (int v = 0; v < V; v++) b.addVertex(pos[v * 3], pos[v * 3 + 1], pos[v * 3 + 2]);

        final LinkedHashMap<Long, Integer> edgePoint = new LinkedHashMap<>();
        final int[] faceCenter = new int[F];
        Arrays.fill(faceCenter, -1);

        // ---- 阶段 1：分配新顶点（边中点 / 四边形面中心）----
        for (int f = 0; f < F; f++) {
            int s = fo[f], n = fo[f + 1] - s;
            for (int i = 0; i < n; i++) {
                ensureEdgeMidpoint(b, edgePoint, pos, pKind, pA, pB, cv[s + i], cv[s + (i + 1) % n]);
            }
            if (n >= 5) {
                // n 边形先扇形三角化：补上扇心到各角的对角线中点
                for (int i = 2; i < n - 1; i++) {
                    ensureEdgeMidpoint(b, edgePoint, pos, pKind, pA, pB, cv[s], cv[s + i]);
                }
            }
            if (n == 4) {
                int idx = b.vertexCount();
                float cx = 0f, cy = 0f, cz = 0f;
                for (int i = 0; i < 4; i++) {
                    int v = cv[s + i];
                    cx += pos[v * 3];
                    cy += pos[v * 3 + 1];
                    cz += pos[v * 3 + 2];
                }
                b.addVertex(cx * 0.25f, cy * 0.25f, cz * 0.25f);
                pKind[idx] = 2;
                pA[idx] = f;
                faceCenter[f] = idx;
            }
        }

        // ---- 阶段 2：生成子面 + 新角来源描述 ----
        // CORNER 属性需要知道每个新角来自“哪个原角 / 哪条边的两个角 / 哪个面的中心”，先记录再统一计算。
        final IntList ck = new IntList();
        final IntList ca = new IntList();
        final IntList cb = new IntList();
        final int[] childStart = new int[F + 1];
        int nf = 0;
        for (int f = 0; f < F; f++) {
            int s = fo[f], n = fo[f + 1] - s;
            childStart[f] = nf;
            if (n == 3) {
                addSubdividedTriangle(b, ck, ca, cb, s, 0, 1, 2, cv, edgePoint);
                nf += 4;
            } else if (n == 4) {
                addSubdividedQuad(b, ck, ca, cb, s, faceCenter[f], f, cv, edgePoint);
                nf += 4;
            } else {
                // n 边形：扇形三角化后的每个扇三角形各自 1 分 4（共享的对角线中点由 edgePoint 去重）
                for (int i = 1; i < n - 1; i++) {
                    addSubdividedTriangle(b, ck, ca, cb, s, 0, i, i + 1, cv, edgePoint);
                    nf += 4;
                }
            }
            childStart[f + 1] = nf;
        }
        // 保留无面线边（不细分：MVP 不做线边 cuts）
        boolean[] faceEdge = faceEdgeFlags(mesh);
        for (int e = 0; e < E; e++) {
            if (!faceEdge[e]) b.addEdge(ev[e * 2], ev[e * 2 + 1]);
        }

        Mesh built = b.build();
        final int newV = built.vertexCount();
        final int newC = built.cornerCount();
        final int newF = built.faceCount();
        final int newE = built.edgeCount();

        // 新边 key → 下标（EDGE 属性转移用；按 MeshBuilder 派生顺序，与数组顺序无关）
        Map<Long, Integer> newEdgeIndex = new HashMap<>();
        int[] bev = built.edgeVertsRaw();
        for (int e = 0; e < newE; e++) {
            newEdgeIndex.put(MeshBuilder.edgeKey(bev[e * 2], bev[e * 2 + 1]), e);
        }

        Mesh out = built;
        for (Attribute a : mesh.attributes().all()) {
            Attribute na = switch (a.domain()) {
                case POINT -> transferPointAttribute(a, mesh, pKind, pA, pB, newV);
                case CORNER -> transferCornerAttribute(a, mesh, ck, ca, cb, newC);
                case EDGE -> transferEdgeAttribute(a, mesh, edgePoint, newEdgeIndex, newE);
                case FACE -> transferFaceAttribute(a, childStart, newF);
                default -> null; // INSTANCE：Phase 3 预留，丢弃
            };
            if (na != null) out = out.withAttribute(na);
        }
        return out;
    }

    /** 取/建一条边的中点顶点。 */
    private static int ensureEdgeMidpoint(MeshBuilder b, Map<Long, Integer> edgePoint, float[] pos,
                                          byte[] pKind, int[] pA, int[] pB, int va, int vb) {
        long key = MeshBuilder.edgeKey(va, vb);
        Integer got = edgePoint.get(key);
        if (got != null) return got;
        int idx = b.vertexCount();
        b.addVertex((pos[va * 3] + pos[vb * 3]) * 0.5f,
                (pos[va * 3 + 1] + pos[vb * 3 + 1]) * 0.5f,
                (pos[va * 3 + 2] + pos[vb * 3 + 2]) * 0.5f);
        edgePoint.put(key, idx);
        pKind[idx] = 1;
        pA[idx] = va;
        pB[idx] = vb;
        return idx;
    }

    /** 三角形 1 分 4：局部角 t0/t1/t2（均相对于面起始角 start）。 */
    private static void addSubdividedTriangle(MeshBuilder b, IntList ck, IntList ca, IntList cb,
                                              int start, int t0, int t1, int t2,
                                              int[] cv, Map<Long, Integer> edgePoint) {
        int v0 = cv[start + t0], v1 = cv[start + t1], v2 = cv[start + t2];
        int m01 = edgePoint.get(MeshBuilder.edgeKey(v0, v1));
        int m12 = edgePoint.get(MeshBuilder.edgeKey(v1, v2));
        int m20 = edgePoint.get(MeshBuilder.edgeKey(v2, v0));
        // 角 0 的子三角
        b.addTriangle(v0, m01, m20);
        addCornerSrc(ck, ca, cb, CORNER_SRC_VERTEX, start + t0, 0);
        addCornerSrc(ck, ca, cb, CORNER_SRC_EDGE, start + t0, start + t1);
        addCornerSrc(ck, ca, cb, CORNER_SRC_EDGE, start + t2, start + t0);
        // 角 1 的子三角
        b.addTriangle(m01, v1, m12);
        addCornerSrc(ck, ca, cb, CORNER_SRC_EDGE, start + t0, start + t1);
        addCornerSrc(ck, ca, cb, CORNER_SRC_VERTEX, start + t1, 0);
        addCornerSrc(ck, ca, cb, CORNER_SRC_EDGE, start + t1, start + t2);
        // 角 2 的子三角
        b.addTriangle(m20, m12, v2);
        addCornerSrc(ck, ca, cb, CORNER_SRC_EDGE, start + t2, start + t0);
        addCornerSrc(ck, ca, cb, CORNER_SRC_EDGE, start + t1, start + t2);
        addCornerSrc(ck, ca, cb, CORNER_SRC_VERTEX, start + t2, 0);
        // 中心子三角
        b.addTriangle(m01, m12, m20);
        addCornerSrc(ck, ca, cb, CORNER_SRC_EDGE, start + t0, start + t1);
        addCornerSrc(ck, ca, cb, CORNER_SRC_EDGE, start + t1, start + t2);
        addCornerSrc(ck, ca, cb, CORNER_SRC_EDGE, start + t2, start + t0);
    }

    /** 四边形 1 分 4：面中心 + 4 个边中点，保持绕序。 */
    private static void addSubdividedQuad(MeshBuilder b, IntList ck, IntList ca, IntList cb,
                                          int start, int centerIdx, int face,
                                          int[] cv, Map<Long, Integer> edgePoint) {
        int[] c = {cv[start], cv[start + 1], cv[start + 2], cv[start + 3]};
        int[] m = new int[4];
        for (int i = 0; i < 4; i++) {
            m[i] = edgePoint.get(MeshBuilder.edgeKey(c[i], c[(i + 1) % 4]));
        }
        for (int i = 0; i < 4; i++) {
            // 绕序：角 i → 边 i 中点 → 面中心 → 边 i-1 中点
            b.addQuad(c[i], m[i], centerIdx, m[(i + 3) % 4]);
            addCornerSrc(ck, ca, cb, CORNER_SRC_VERTEX, start + i, 0);
            addCornerSrc(ck, ca, cb, CORNER_SRC_EDGE, start + i, start + (i + 1) % 4);
            addCornerSrc(ck, ca, cb, CORNER_SRC_FACE, face, 0);
            addCornerSrc(ck, ca, cb, CORNER_SRC_EDGE, start + (i + 3) % 4, start + i);
        }
    }

    private static void addCornerSrc(IntList ck, IntList ca, IntList cb, int kind, int a, int b) {
        ck.add(kind);
        ca.add(a);
        cb.add(b);
    }

    /** POINT 属性：float 类线性插值，INT/BOOL 沿用来源顶点原值。 */
    private static Attribute transferPointAttribute(Attribute a, Mesh mesh, byte[] pKind, int[] pA, int[] pB,
                                                    int newV) {
        int comp = a.type().components();
        int[] cv = mesh.cornerVertsRaw();
        int[] fo = mesh.faceOffsetsRaw();
        switch (a.type()) {
            case FLOAT, VECTOR, COLOR -> {
                float[] src = a.floatData();
                float[] out = new float[newV * comp];
                for (int v = 0; v < newV; v++) {
                    int kind = pKind[v];
                    if (kind == 0) {
                        System.arraycopy(src, pA[v] * comp, out, v * comp, comp);
                    } else if (kind == 1) {
                        int x = pA[v] * comp, y = pB[v] * comp;
                        for (int c = 0; c < comp; c++) out[v * comp + c] = (src[x + c] + src[y + c]) * 0.5f;
                    } else {
                        int f = pA[v];
                        int s = fo[f], n = fo[f + 1] - s;
                        for (int c = 0; c < comp; c++) {
                            float sum = 0f;
                            for (int k = 0; k < n; k++) sum += src[cv[s + k] * comp + c];
                            out[v * comp + c] = sum / n;
                        }
                    }
                }
                return new Attribute(a.name(), a.type(), a.domain(), out);
            }
            case INT -> {
                int[] src = a.intData();
                int[] out = new int[newV];
                for (int v = 0; v < newV; v++) {
                    int kind = pKind[v];
                    out[v] = kind == 2 ? src[cv[fo[pA[v]]]] : src[pA[v]];
                }
                return new Attribute(a.name(), a.type(), a.domain(), out);
            }
            case BOOL -> {
                boolean[] src = a.boolData();
                boolean[] out = new boolean[newV];
                for (int v = 0; v < newV; v++) {
                    int kind = pKind[v];
                    out[v] = kind == 2 ? src[cv[fo[pA[v]]]] : src[pA[v]];
                }
                return new Attribute(a.name(), a.type(), a.domain(), out);
            }
            default -> throw new IllegalArgumentException("不支持的属性类型: " + a.type());
        }
    }

    /** CORNER 属性：float 类沿角插值，INT/BOOL 沿用来源角原值。 */
    private static Attribute transferCornerAttribute(Attribute a, Mesh mesh, IntList ck, IntList ca, IntList cb,
                                                     int newC) {
        int comp = a.type().components();
        int[] cv = mesh.cornerVertsRaw();
        int[] fo = mesh.faceOffsetsRaw();
        switch (a.type()) {
            case FLOAT, VECTOR, COLOR -> {
                float[] src = a.floatData();
                float[] out = new float[newC * comp];
                for (int i = 0; i < newC; i++) {
                    int kind = ck.get(i), x = ca.get(i), y = cb.get(i);
                    if (kind == CORNER_SRC_VERTEX) {
                        System.arraycopy(src, x * comp, out, i * comp, comp);
                    } else if (kind == CORNER_SRC_EDGE) {
                        int sx = x * comp, sy = y * comp;
                        for (int c = 0; c < comp; c++) out[i * comp + c] = (src[sx + c] + src[sy + c]) * 0.5f;
                    } else {
                        int f = x;
                        int s = fo[f], n = fo[f + 1] - s;
                        for (int c = 0; c < comp; c++) {
                            float sum = 0f;
                            for (int k = 0; k < n; k++) sum += src[(s + k) * comp + c];
                            out[i * comp + c] = sum / n;
                        }
                    }
                }
                return new Attribute(a.name(), a.type(), a.domain(), out);
            }
            case INT -> {
                int[] src = a.intData();
                int[] out = new int[newC];
                for (int i = 0; i < newC; i++) {
                    int kind = ck.get(i), x = ca.get(i);
                    out[i] = kind == CORNER_SRC_FACE ? src[fo[x]] : src[x];
                }
                return new Attribute(a.name(), a.type(), a.domain(), out);
            }
            case BOOL -> {
                boolean[] src = a.boolData();
                boolean[] out = new boolean[newC];
                for (int i = 0; i < newC; i++) {
                    int kind = ck.get(i), x = ca.get(i);
                    out[i] = kind == CORNER_SRC_FACE ? src[fo[x]] : src[x];
                }
                return new Attribute(a.name(), a.type(), a.domain(), out);
            }
            default -> throw new IllegalArgumentException("不支持的属性类型: " + a.type());
        }
    }

    /**
     * EDGE 属性：父边值复制到每条子边（面边 1→2，线边 1→1）。
     * <p>细分新产生的“面中心 ↔ 边中点”连接边（spoke）没有父边，保持属性默认值
     * （float 0 / int 0 / false）；Phase 2 需要时可改为按相邻边插值。
     */
    private static Attribute transferEdgeAttribute(Attribute a, Mesh mesh, Map<Long, Integer> edgePoint,
                                                   Map<Long, Integer> newEdgeIndex, int newE) {
        int comp = a.type().components();
        int E = mesh.edgeCount();
        int[] ev = mesh.edgeVertsRaw();
        int[][] children = new int[E][];
        for (int e = 0; e < E; e++) {
            int va = ev[e * 2], vb = ev[e * 2 + 1];
            Integer mid = edgePoint.get(MeshBuilder.edgeKey(va, vb));
            if (mid != null) {
                Integer e1 = newEdgeIndex.get(MeshBuilder.edgeKey(va, mid));
                Integer e2 = newEdgeIndex.get(MeshBuilder.edgeKey(mid, vb));
                children[e] = (e1 == null || e2 == null) ? new int[0] : new int[]{e1, e2};
            } else {
                Integer self = newEdgeIndex.get(MeshBuilder.edgeKey(va, vb));
                children[e] = self == null ? new int[0] : new int[]{self};
            }
        }
        switch (a.type()) {
            case FLOAT, VECTOR, COLOR -> {
                float[] src = a.floatData();
                float[] out = new float[newE * comp];
                for (int e = 0; e < E; e++) {
                    for (int child : children[e]) {
                        System.arraycopy(src, e * comp, out, child * comp, comp);
                    }
                }
                return new Attribute(a.name(), a.type(), a.domain(), out);
            }
            case INT -> {
                int[] src = a.intData();
                int[] out = new int[newE];
                for (int e = 0; e < E; e++) for (int child : children[e]) out[child] = src[e];
                return new Attribute(a.name(), a.type(), a.domain(), out);
            }
            case BOOL -> {
                boolean[] src = a.boolData();
                boolean[] out = new boolean[newE];
                for (int e = 0; e < E; e++) for (int child : children[e]) out[child] = src[e];
                return new Attribute(a.name(), a.type(), a.domain(), out);
            }
            default -> throw new IllegalArgumentException("不支持的属性类型: " + a.type());
        }
    }

    /** FACE 属性：父面值复制到其全部子面。 */
    private static Attribute transferFaceAttribute(Attribute a, int[] childStart, int newF) {
        int comp = a.type().components();
        int F = childStart.length - 1;
        switch (a.type()) {
            case FLOAT, VECTOR, COLOR -> {
                float[] src = a.floatData();
                float[] out = new float[newF * comp];
                for (int f = 0; f < F; f++) {
                    for (int g = childStart[f]; g < childStart[f + 1]; g++) {
                        System.arraycopy(src, f * comp, out, g * comp, comp);
                    }
                }
                return new Attribute(a.name(), a.type(), a.domain(), out);
            }
            case INT -> {
                int[] src = a.intData();
                int[] out = new int[newF];
                for (int f = 0; f < F; f++) for (int g = childStart[f]; g < childStart[f + 1]; g++) out[g] = src[f];
                return new Attribute(a.name(), a.type(), a.domain(), out);
            }
            case BOOL -> {
                boolean[] src = a.boolData();
                boolean[] out = new boolean[newF];
                for (int f = 0; f < F; f++) for (int g = childStart[f]; g < childStart[f + 1]; g++) out[g] = src[f];
                return new Attribute(a.name(), a.type(), a.domain(), out);
            }
            default -> throw new IllegalArgumentException("不支持的属性类型: " + a.type());
        }
    }

    // ==================================================================
    // 变换
    // ==================================================================

    /**
     * 逐点变换：positions 全部过 {@link Mat4#transformPoint}（含平移，w=1），拓扑与属性原样保留。
     * <p>属性不随位置一起旋转（属性语义由域决定；Phase 2 的矢量属性重采样另行处理）。
     * {@code mesh == null} → {@link Mesh#EMPTY}；{@code matrix == null} 抛
     * {@link IllegalArgumentException}（编程错误）。
     */
    public static Mesh transform(Mesh mesh, Mat4 matrix) {
        if (mesh == null) return Mesh.EMPTY;
        if (matrix == null) throw new IllegalArgumentException("transform 的矩阵不能为 null");
        float[] src = mesh.positionsRaw();
        float[] dst = new float[src.length];
        for (int i = 0; i < src.length; i += 3) {
            float[] p = matrix.transformPoint(src[i], src[i + 1], src[i + 2]);
            dst[i] = p[0];
            dst[i + 1] = p[1];
            dst[i + 2] = p[2];
        }
        return mesh.withPositions(dst);
    }

    // ==================================================================
    // 合并
    // ==================================================================

    /** {@link #join(List, List)} 的无警告版本。空列表/全空输入返回 {@link Mesh#EMPTY}。 */
    public static Mesh join(List<Mesh> meshes) {
        return join(meshes, null);
    }

    /**
     * 合并网格（Join Geometry 语义）：顶点/边/面按输入顺序拼接，顶点下标整体偏移。
     *
     * <p>拼接是“不相交并集”，不焊接重合顶点、不产生新边，因此直接按域拼接原始数组（保持各输入的
     * 元素顺序）。null 输入被跳过；空网格不贡献元素。
     *
     * <p><b>属性</b>：只保留“所有输入都存在且域、类型一致”的属性，数据按输入顺序拼接；
     * 只在部分输入存在、或域/类型不一致的属性被丢弃，原因写入 {@code warnings}（可为 null；
     * 传入时必须可变）。POINT/EDGE/FACE/CORNER 四个域的元素在拼接结果里都是“按输入的连续块”，
     * 所以属性数组可以直接顺序拼接。
     */
    public static Mesh join(List<Mesh> meshes, List<String> warnings) {
        if (meshes == null || meshes.isEmpty()) return Mesh.EMPTY;
        List<Mesh> list = new ArrayList<>(meshes.size());
        for (Mesh m : meshes) {
            if (m == null) {
                warn(warnings, "join: 跳过 null 网格输入");
                continue;
            }
            if (m.isEmpty()) continue;
            list.add(m);
        }
        if (list.isEmpty()) return Mesh.EMPTY;
        if (list.size() == 1) return list.get(0);

        int V = 0, E = 0, F = 0, C = 0;
        for (Mesh m : list) {
            V += m.vertexCount();
            E += m.edgeCount();
            F += m.faceCount();
            C += m.cornerCount();
        }

        float[] pos = new float[V * 3];
        int[] cornerVerts = new int[C];
        int[] faceOffsets = new int[F + 1];
        int[] edgeVerts = new int[E * 2];
        int[] cornerEdges = new int[C];

        int vOff = 0, eOff = 0, coOff = 0, faceI = 0;
        for (Mesh m : list) {
            float[] mp = m.positionsRaw();
            System.arraycopy(mp, 0, pos, vOff * 3, mp.length);
            int[] mcv = m.cornerVertsRaw();
            for (int i = 0; i < mcv.length; i++) cornerVerts[coOff + i] = mcv[i] + vOff;
            int[] mfo = m.faceOffsetsRaw();
            int baseCorner = coOff;
            for (int f = 0; f < m.faceCount(); f++) {
                faceOffsets[++faceI] = baseCorner + mfo[f + 1];
            }
            int[] mev = m.edgeVertsRaw();
            for (int i = 0; i < mev.length; i++) edgeVerts[eOff * 2 + i] = mev[i] + vOff;
            int[] mce = m.cornerEdgesRaw();
            for (int i = 0; i < mce.length; i++) cornerEdges[coOff + i] = mce[i] + eOff;
            vOff += m.vertexCount();
            eOff += m.edgeCount();
            coOff += m.cornerCount();
        }
        // faceOffsets[0] 保持 0（数组默认值），上面按面累计写入
        int[] counts = {V, E, F, C};
        AttributeSet attrSet = new AttributeSet(counts);
        Set<String> keptNames = new HashSet<>();
        Set<String> droppedNames = new HashSet<>();
        for (Attribute a : list.get(0).attributes().all()) {
            if (!a.domain().isImplemented()) {
                warn(warnings, "join: 属性 \"" + a.name() + "\" 已丢弃（域未实现: " + a.domain() + "）");
                droppedNames.add(a.name());
                continue;
            }
            boolean consistent = true;
            String reason = null;
            for (int i = 1; i < list.size(); i++) {
                Attribute o = list.get(i).attributes().getOrNull(a.name());
                if (o == null) {
                    consistent = false;
                    reason = "部分输入缺少该属性";
                    break;
                }
                if (o.type() != a.type()) {
                    consistent = false;
                    reason = "输入间类型不一致";
                    break;
                }
                if (o.domain() != a.domain()) {
                    consistent = false;
                    reason = "输入间域不一致";
                    break;
                }
            }
            if (!consistent) {
                warn(warnings, "join: 属性 \"" + a.name() + "\" 已丢弃（" + reason + "）");
                droppedNames.add(a.name());
                continue;
            }
            attrSet.add(concatAttribute(a, list, counts));
            keptNames.add(a.name());
        }
        // 只在后续输入里出现的属性同样丢弃并告警（第一个输入的属性表是“候选集”）
        for (int i = 1; i < list.size(); i++) {
            for (Attribute a : list.get(i).attributes().all()) {
                if (keptNames.contains(a.name()) || droppedNames.contains(a.name())) continue;
                warn(warnings, "join: 属性 \"" + a.name() + "\" 已丢弃（部分输入缺少该属性）");
                droppedNames.add(a.name());
            }
        }
        return new Mesh(pos, cornerVerts, faceOffsets, edgeVerts, cornerEdges, attrSet);
    }

    /** 按输入顺序拼接同一条属性（域元素在结果里是连续块）。 */
    private static Attribute concatAttribute(Attribute template, List<Mesh> list, int[] domainCounts) {
        int total = domainCounts[template.domain().ordinal()];
        int comp = template.type().components();
        int len = total * comp;
        switch (template.type()) {
            case FLOAT, VECTOR, COLOR -> {
                float[] out = new float[len];
                int off = 0;
                for (Mesh m : list) {
                    float[] d = m.attributes().getOrNull(template.name()).floatData();
                    System.arraycopy(d, 0, out, off, d.length);
                    off += d.length;
                }
                return new Attribute(template.name(), template.type(), template.domain(), out);
            }
            case INT -> {
                int[] out = new int[len];
                int off = 0;
                for (Mesh m : list) {
                    int[] d = m.attributes().getOrNull(template.name()).intData();
                    System.arraycopy(d, 0, out, off, d.length);
                    off += d.length;
                }
                return new Attribute(template.name(), template.type(), template.domain(), out);
            }
            case BOOL -> {
                boolean[] out = new boolean[len];
                int off = 0;
                for (Mesh m : list) {
                    boolean[] d = m.attributes().getOrNull(template.name()).boolData();
                    System.arraycopy(d, 0, out, off, d.length);
                    off += d.length;
                }
                return new Attribute(template.name(), template.type(), template.domain(), out);
            }
            default -> throw new IllegalArgumentException("不支持的属性类型: " + template.type());
        }
    }

    private static void warn(List<String> warnings, String message) {
        if (warnings != null) warnings.add(message);
    }

    // ==================================================================
    // Catmull-Clark 表面细分
    // ==================================================================

    /**
     * Catmull-Clark 表面细分（{@code levels} 次，0..{@value #MAX_SURFACE_LEVEL}，越界 clamp）。
     *
     * <p>一次 Catmull-Clark 迭代（标准规则，支持开放网格的边界规则）：
     * <ol>
     *   <li>面点 = 面所有角的平均；</li>
     *   <li>边点：内部边（2 个面）= (v0+v1+f1+f2)/4；边界边 = 两端点中点；
     *       非流形边（&gt;2 面，尽力处理）= (两端点 + 所有相邻面点) 的平均；</li>
     *   <li>顶点点：内部顶点（valence=n）= (Q + 2R + (n-3)S)/n，Q=相邻面点均值、R=相邻边中点均值、S=原位置；
     *       边界顶点（恰 2 条边界边）= (6S + m1 + m2)/8；其它边界/角点保持 S 不变；</li>
     *   <li>拓扑：每个 n 边形拆成 n 个四边形 (面点, 前一条边点, 原顶点, 后一条边点)，
     *       所以 V' = V+E+F、F' = 角总数、E' = 2E+角总数（欧拉示性数不变）。</li>
     * </ol>
     *
     * <p><b>属性</b>：POINT 的 FLOAT/VECTOR/COLOR 用同一套 CC 权重向量化重采样（位置本身就是 3 分量通道，
     * 代码与位置共用一份 {@link #catmullClarkChannel}）；POINT 的 INT/BOOL 沿用来源顶点原值。
     * CORNER/EDGE/FACE 属性本轮丢弃（Phase 2 TODO：按子四边形/半边做重采样）。
     *
     * <p>无面网格（线/点）原样返回；非流形网格不崩溃（边界/非流形规则按上面尽力处理）。
     * 状态：level=1 对立方体得到 26V/24F/48E（与线性细分的拓扑计数相同，形状是圆角化的）。
     */
    public static Mesh subdivisionSurface(Mesh mesh, int levels) {
        if (mesh == null || mesh.isEmpty()) return Mesh.EMPTY;
        int lv = Math.max(0, Math.min(MAX_SURFACE_LEVEL, levels));
        Mesh cur = mesh;
        for (int i = 0; i < lv; i++) cur = catmullClarkOnce(cur);
        return cur;
    }

    private static Mesh catmullClarkOnce(Mesh mesh) {
        CcTopology t = new CcTopology(mesh);
        if (t.F == 0) return mesh;

        // 位置 = 3 分量通道，与普通 FLOAT/VECTOR 属性共用同一套 CC 权重
        float[] newPos = catmullClarkChannel(t, mesh.positionsRaw(), 3);
        int total = t.V + t.E + t.F;
        MeshBuilder b = new MeshBuilder();
        for (int i = 0; i < total; i++) {
            b.addVertex(newPos[i * 3], newPos[i * 3 + 1], newPos[i * 3 + 2]);
        }
        // 每个角生成一个子四边形：面点 → 前一条边点 → 原顶点 → 后一条边点（保持原绕序）
        for (int f = 0; f < t.F; f++) {
            int s = t.fo[f], n = t.fo[f + 1] - s;
            for (int k = 0; k < n; k++) {
                int v = t.cv[s + k];
                int eCur = t.ce[s + k];
                int ePrev = t.ce[s + (k + n - 1) % n];
                b.addQuad(t.V + t.E + f, t.V + ePrev, v, t.V + eCur);
            }
        }
        // 保留无面线边：用其边点拆成两段（避免边点成为孤立顶点，也不产生 t 形接点）
        boolean[] faceEdge = faceEdgeFlags(mesh);
        for (int e = 0; e < t.E; e++) {
            if (!faceEdge[e]) {
                int mid = t.V + e;
                b.addEdge(t.ev[e * 2], mid);
                b.addEdge(mid, t.ev[e * 2 + 1]);
            }
        }
        Mesh out = b.build();

        for (Attribute a : mesh.attributes().all()) {
            if (a.domain() != AttributeDomain.POINT) continue; // TODO(Phase 2): CORNER/EDGE/FACE 重采样
            Attribute na;
            switch (a.type()) {
                case FLOAT, VECTOR, COLOR -> {
                    float[] ch = catmullClarkChannel(t, a.floatData(), a.type().components());
                    na = new Attribute(a.name(), a.type(), a.domain(), ch);
                }
                case INT -> {
                    int[] src = a.intData();
                    int[] d = new int[total];
                    System.arraycopy(src, 0, d, 0, t.V);
                    for (int e = 0; e < t.E; e++) d[t.V + e] = src[t.ev[e * 2]];
                    for (int f = 0; f < t.F; f++) d[t.V + t.E + f] = src[t.cv[t.fo[f]]];
                    na = new Attribute(a.name(), a.type(), a.domain(), d);
                }
                case BOOL -> {
                    boolean[] src = a.boolData();
                    boolean[] d = new boolean[total];
                    System.arraycopy(src, 0, d, 0, t.V);
                    for (int e = 0; e < t.E; e++) d[t.V + e] = src[t.ev[e * 2]];
                    for (int f = 0; f < t.F; f++) d[t.V + t.E + f] = src[t.cv[t.fo[f]]];
                    na = new Attribute(a.name(), a.type(), a.domain(), d);
                }
                default -> throw new IllegalArgumentException("不支持的属性类型: " + a.type());
            }
            out = out.withAttribute(na);
        }
        return out;
    }

    /**
     * 对一个 float 通道执行一次 Catmull-Clark 权重计算（位置、FLOAT、VECTOR、COLOR 属性共用）。
     *
     * @param src 旧通道数据，按元素连续存放（元素数 = V+E+F 中的旧部分，即 V 个点 / E 条边 / F 个面）
     * @return 新通道数据，元素顺序 = [原顶点 V 个][边点 E 个][面点 F 个]
     */
    private static float[] catmullClarkChannel(CcTopology t, float[] src, int comp) {
        final int V = t.V, E = t.E, F = t.F;
        // 面点通道
        float[] fp = new float[F * comp];
        for (int f = 0; f < F; f++) {
            int s = t.fo[f], n = t.fo[f + 1] - s;
            for (int c = 0; c < comp; c++) {
                float sum = 0f;
                for (int k = 0; k < n; k++) sum += src[t.cv[s + k] * comp + c];
                fp[f * comp + c] = sum / n;
            }
        }
        // 边点通道
        float[] ep = new float[E * comp];
        for (int e = 0; e < E; e++) {
            int a = t.ev[e * 2], b = t.ev[e * 2 + 1];
            int[] faces = t.edgeFaces[e];
            if (faces.length <= 1) {
                // 边界边 / 线边：两端点中点
                for (int c = 0; c < comp; c++) {
                    ep[e * comp + c] = (src[a * comp + c] + src[b * comp + c]) * 0.5f;
                }
            } else {
                // 内部边（标准 2 面）/ 非流形边（>2 面尽力处理）：两端点 + 全部相邻面点 的平均
                float inv = 1f / (2f + faces.length);
                for (int c = 0; c < comp; c++) {
                    float sum = src[a * comp + c] + src[b * comp + c];
                    for (int f : faces) sum += fp[f * comp + c];
                    ep[e * comp + c] = sum * inv;
                }
            }
        }
        float[] out = new float[(V + E + F) * comp];
        // 原顶点通道
        for (int v = 0; v < V; v++) {
            int[] inc = t.vEdges[v];
            int boundary = t.vBoundaryEdgeCount[v];
            if (boundary == 2) {
                // 边界顶点（2 条边界边）：(6S + m1 + m2)/8
                float[] sum = new float[comp];
                int found = 0;
                for (int e : inc) {
                    if (t.edgeFaces[e].length < 2) {
                        int a = t.ev[e * 2], b = t.ev[e * 2 + 1];
                        for (int c = 0; c < comp; c++) {
                            sum[c] += (src[a * comp + c] + src[b * comp + c]) * 0.5f;
                        }
                        found++;
                        if (found == 2) break;
                    }
                }
                for (int c = 0; c < comp; c++) {
                    out[v * comp + c] = (6f * src[v * comp + c] + sum[c]) / 8f;
                }
            } else if (boundary > 0 || inc.length == 0) {
                // 角点 / 非流形边界 / 孤立点：保持原位
                System.arraycopy(src, v * comp, out, v * comp, comp);
            } else {
                // 内部顶点：(Q + 2R + (n-3)S)/n
                int n = inc.length;
                float[] q = new float[comp];
                float[] r = new float[comp];
                int[] vf = t.vFaces[v];
                for (int f : vf) {
                    for (int c = 0; c < comp; c++) q[c] += fp[f * comp + c];
                }
                if (vf.length > 0) {
                    for (int c = 0; c < comp; c++) q[c] /= vf.length;
                }
                for (int e : inc) {
                    int a = t.ev[e * 2], b = t.ev[e * 2 + 1];
                    for (int c = 0; c < comp; c++) {
                        r[c] += (src[a * comp + c] + src[b * comp + c]) * 0.5f;
                    }
                }
                for (int c = 0; c < comp; c++) r[c] /= n;
                float inv = 1f / n;
                for (int c = 0; c < comp; c++) {
                    out[v * comp + c] = (q[c] + 2f * r[c] + (n - 3f) * src[v * comp + c]) * inv;
                }
            }
        }
        System.arraycopy(ep, 0, out, V * comp, E * comp);
        System.arraycopy(fp, 0, out, (V + E) * comp, F * comp);
        return out;
    }

    /** Catmull-Clark 需要的拓扑邻接（一次构建、多次通道复用）。 */
    private static final class CcTopology {
        final int V, E, F, C;
        final int[] cv, fo, ev, ce;
        /** 边 → 相邻面下标（1 = 边界边，2 = 内部边，&gt;2 = 非流形）。 */
        final int[][] edgeFaces;
        /** 顶点 → 相邻边下标。 */
        final int[][] vEdges;
        /** 顶点 → 相邻面下标。 */
        final int[][] vFaces;
        /** 顶点 → 相邻边界边数量（0 = 内部顶点）。 */
        final int[] vBoundaryEdgeCount;

        CcTopology(Mesh mesh) {
            V = mesh.vertexCount();
            E = mesh.edgeCount();
            F = mesh.faceCount();
            C = mesh.cornerCount();
            cv = mesh.cornerVertsRaw();
            fo = mesh.faceOffsetsRaw();
            ev = mesh.edgeVertsRaw();
            ce = mesh.cornerEdgesRaw();

            int[] cornerFace = new int[C];
            for (int f = 0; f < F; f++) {
                for (int c = fo[f]; c < fo[f + 1]; c++) cornerFace[c] = f;
            }
            int[] edgeFaceCount = new int[E];
            for (int c = 0; c < C; c++) edgeFaceCount[ce[c]]++;
            edgeFaces = new int[E][];
            for (int e = 0; e < E; e++) edgeFaces[e] = new int[edgeFaceCount[e]];
            int[] fill = new int[E];
            for (int c = 0; c < C; c++) {
                int e = ce[c];
                edgeFaces[e][fill[e]++] = cornerFace[c];
            }

            int[] vEdgeCount = new int[V];
            for (int e = 0; e < E; e++) {
                vEdgeCount[ev[e * 2]]++;
                vEdgeCount[ev[e * 2 + 1]]++;
            }
            vEdges = new int[V][];
            for (int v = 0; v < V; v++) vEdges[v] = new int[vEdgeCount[v]];
            int[] vFill = new int[V];
            for (int e = 0; e < E; e++) {
                int a = ev[e * 2], b = ev[e * 2 + 1];
                vEdges[a][vFill[a]++] = e;
                vEdges[b][vFill[b]++] = e;
            }

            int[] vFaceCount = new int[V];
            for (int c = 0; c < C; c++) vFaceCount[cv[c]]++;
            vFaces = new int[V][];
            for (int v = 0; v < V; v++) vFaces[v] = new int[vFaceCount[v]];
            int[] vfFill = new int[V];
            for (int c = 0; c < C; c++) {
                int v = cv[c];
                vFaces[v][vfFill[v]++] = cornerFace[c];
            }

            vBoundaryEdgeCount = new int[V];
            for (int e = 0; e < E; e++) {
                if (edgeFaces[e].length != 2) {
                    vBoundaryEdgeCount[ev[e * 2]]++;
                    vBoundaryEdgeCount[ev[e * 2 + 1]]++;
                }
            }
        }
    }

    // ==================================================================
    // 校验
    // ==================================================================

    /**
     * 拓扑/属性不变量检查，返回问题列表（空 = 通过）。
     *
     * <p>检查项：
     * <ol>
     *   <li>positions 全为有限值；边表按规范序 (min &lt; max)；</li>
     *   <li>cornerEdges 与 edgeVerts 一致（每个角的边确实是该角到下一个角的边）；</li>
     *   <li>每条边被 1 或 2 个面引用；&gt;2 报告为非流形；
     *       0 个面引用视为“线边/孤立边”（{@link #line} 产生的无面网格合法），不报问题；</li>
     *   <li>无重复面（顶点集合完全相同）、无退化面（重复顶点或 Newell 面积 ≈ 0）；</li>
     *   <li>Attributes 域计数与拓扑一致、每个属性数组长度 = 域元素数 × 分量数；</li>
     *   <li>欧拉示性数报告：闭合网格（每条边恰 2 个面）每个连通分量应满足 V-E+F=2，
     *       异常时报出（MVP 图元均为 genus=0；环面等 genus&gt;0 网格在 Phase 2 支持前会报此项）；</li>
     * </ol>
     * 问题最多报告 {@value #MAX_ISSUES} 条（超出时追加一条截断说明），避免异常网格刷爆警告面板。
     */
    public static List<String> validate(Mesh mesh) {
        List<String> issues = new ArrayList<>();
        if (mesh == null) {
            issues.add("网格为 null");
            return issues;
        }
        final int V = mesh.vertexCount();
        final int E = mesh.edgeCount();
        final int F = mesh.faceCount();
        final int C = mesh.cornerCount();
        final float[] pos = mesh.positionsRaw();
        final int[] cv = mesh.cornerVertsRaw();
        final int[] fo = mesh.faceOffsetsRaw();
        final int[] ev = mesh.edgeVertsRaw();
        final int[] ce = mesh.cornerEdgesRaw();

        // 1) 位置有限 + 边规范序
        for (int v = 0; v < V; v++) {
            if (!Float.isFinite(pos[v * 3]) || !Float.isFinite(pos[v * 3 + 1]) || !Float.isFinite(pos[v * 3 + 2])) {
                addIssue(issues, "顶点 " + v + " 的位置含非有限值");
                break;
            }
        }
        for (int e = 0; e < E; e++) {
            int a = ev[e * 2], b = ev[e * 2 + 1];
            if (a == b) addIssue(issues, "边 " + e + " 两端点相同: " + a);
            else if (a > b) addIssue(issues, "边 " + e + " 未按规范序 (min,max): (" + a + "," + b + ")");
        }

        // 2) cornerEdges 与 edgeVerts 一致
        for (int f = 0; f < F; f++) {
            int s = fo[f], n = fo[f + 1] - s;
            for (int k = 0; k < n; k++) {
                int c = s + k;
                int e = ce[c];
                if (e < 0 || e >= E) {
                    addIssue(issues, "角 " + c + " 的边下标越界: " + e);
                    continue;
                }
                int va = cv[c];
                int vb = cv[s + (k + 1) % n];
                int ea = ev[e * 2], eb = ev[e * 2 + 1];
                boolean match = (ea == va && eb == vb) || (ea == vb && eb == va);
                if (!match) {
                    addIssue(issues, "cornerEdges 与 edgeVerts 不一致: 面 " + f + " 角 " + k
                            + " 边 " + e + " (" + ea + "," + eb + ") 应为 (" + va + "," + vb + ")");
                }
            }
        }

        // 3) 边被面引用的次数
        int[] edgeUse = new int[E];
        for (int f = 0; f < F; f++) {
            int s = fo[f], n = fo[f + 1] - s;
            for (int k = 0; k < n; k++) {
                int e = ce[s + k];
                if (e >= 0 && e < E) edgeUse[e]++;
            }
        }
        for (int e = 0; e < E; e++) {
            if (edgeUse[e] > 2) {
                addIssue(issues, "非流形边: 边 " + e + " 被 " + edgeUse[e] + " 个面引用");
            }
        }

        // 4) 重复面 / 退化面
        Map<String, Integer> seenFaces = new HashMap<>();
        for (int f = 0; f < F; f++) {
            int s = fo[f], n = fo[f + 1] - s;
            int[] sorted = new int[n];
            System.arraycopy(cv, s, sorted, 0, n);
            Arrays.sort(sorted);
            String key = Arrays.toString(sorted);
            Integer prev = seenFaces.putIfAbsent(key, f);
            if (prev != null) addIssue(issues, "重复面: 面 " + f + " 与面 " + prev + " 顶点集合相同");
            boolean repeated = false;
            for (int i = 1; i < n; i++) {
                if (sorted[i] == sorted[i - 1]) {
                    repeated = true;
                    break;
                }
            }
            if (repeated) {
                addIssue(issues, "退化面: 面 " + f + " 含重复顶点");
            } else {
                float area = faceArea(cv, s, n, pos);
                if (area <= DEGENERATE_AREA_EPS) {
                    addIssue(issues, "退化面: 面 " + f + " 面积 ≈ 0");
                }
            }
        }

        // 5) 属性集合域计数与长度
        int[] counts = {V, E, F, C};
        int[] attrCounts = mesh.attributes().domainCounts();
        for (int d = 0; d < 4; d++) {
            if (attrCounts[d] != counts[d]) {
                addIssue(issues, "属性集合域计数不一致: domain=" + AttributeDomain.values()[d]
                        + " expected=" + counts[d] + " actual=" + attrCounts[d]);
            }
        }
        for (Attribute a : mesh.attributes().all()) {
            int expected = a.expectedLength(mesh.attributes().count(a.domain()));
            int actual = switch (a.type()) {
                case INT -> a.intData().length;
                case BOOL -> a.boolData().length;
                default -> a.floatData().length;
            };
            if (actual != expected) {
                addIssue(issues, "属性长度不符: " + a.name() + " expected=" + expected + " actual=" + actual);
            }
            if (!a.domain().isImplemented()) {
                addIssue(issues, "属性使用了未实现的域: " + a.name() + " domain=" + a.domain());
            }
        }

        // 6) 欧拉示性数：闭合网格（每条边恰 2 个面）每个连通分量应为 V-E+F=2（MVP 假定 genus=0），
        //    多分量（如 join 出来的两个立方体）期望值为 2×分量数。
        boolean closed = F > 0;
        for (int e = 0; e < E; e++) {
            if (edgeUse[e] != 2) {
                closed = false;
                break;
            }
        }
        if (closed) {
            int[] parent = new int[V];
            for (int v = 0; v < V; v++) parent[v] = v;
            boolean[] touched = new boolean[V];
            for (int e = 0; e < E; e++) {
                int a = ev[e * 2], b = ev[e * 2 + 1];
                touched[a] = true;
                touched[b] = true;
                union(parent, a, b);
            }
            boolean looseVertex = false;
            for (int v = 0; v < V; v++) {
                if (!touched[v]) {
                    looseVertex = true;
                    break;
                }
            }
            if (!looseVertex) {
                int components = 0;
                for (int v = 0; v < V; v++) {
                    if (find(parent, v) == v) components++;
                }
                int euler = V - E + F;
                if (euler != 2 * components) {
                    addIssue(issues, "欧拉示性数异常: V-E+F=" + euler + "，闭合网格应为 2×分量数="
                            + (2 * components) + "（MVP 假定 genus=0）");
                }
            }
        }
        return issues;
    }

    /** 欧拉示性数 V - E + F（报告用；闭合 genus=0 单分量网格为 2）。 */
    public static int eulerCharacteristic(Mesh mesh) {
        if (mesh == null) return 0;
        return mesh.vertexCount() - mesh.edgeCount() + mesh.faceCount();
    }

    private static int find(int[] parent, int x) {
        int root = x;
        while (parent[root] != root) root = parent[root];
        while (parent[x] != root) {
            int next = parent[x];
            parent[x] = root;
            x = next;
        }
        return root;
    }

    private static void union(int[] parent, int a, int b) {
        int ra = find(parent, a), rb = find(parent, b);
        if (ra != rb) parent[ra] = rb;
    }

    /** Newell 法求多边形面积（用于退化面判定）。 */
    private static float faceArea(int[] cv, int start, int n, float[] pos) {
        float nx = 0f, ny = 0f, nz = 0f;
        for (int k = 0; k < n; k++) {
            int a = cv[start + k] * 3;
            int b = cv[start + (k + 1) % n] * 3;
            float xi = pos[a], yi = pos[a + 1], zi = pos[a + 2];
            float xj = pos[b], yj = pos[b + 1], zj = pos[b + 2];
            nx += (yi - yj) * (zi + zj);
            ny += (zi - zj) * (xi + xj);
            nz += (xi - xj) * (yi + yj);
        }
        return 0.5f * (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
    }

    private static void addIssue(List<String> issues, String message) {
        if (issues.size() >= MAX_ISSUES) {
            if (issues.size() == MAX_ISSUES) {
                issues.add("……问题过多，仅显示前 " + MAX_ISSUES + " 条");
            }
            return;
        }
        issues.add(message);
    }

    // ==================================================================
    // 内部工具
    // ==================================================================

    /** 标记哪些边被至少一个面引用（其余为线边/孤立边）。 */
    private static boolean[] faceEdgeFlags(Mesh mesh) {
        boolean[] used = new boolean[mesh.edgeCount()];
        int[] ce = mesh.cornerEdgesRaw();
        for (int c = 0; c < ce.length; c++) {
            if (ce[c] >= 0 && ce[c] < used.length) used[ce[c]] = true;
        }
        return used;
    }

    /** 极简 int 动态数组（避免核心层用装箱 Integer 造成大量垃圾）。 */
    private static final class IntList {
        private int[] data = new int[64];
        private int size;

        void add(int value) {
            if (size == data.length) data = Arrays.copyOf(data, data.length * 2);
            data[size++] = value;
        }

        int get(int index) {
            return data[index];
        }
    }
}
