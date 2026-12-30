package com.theorem.tools.geonodes.ui;

import java.util.Arrays;

import com.theorem.i18n.I18n;
import com.theorem.tools.geonodes.core.GeometrySet;
import com.theorem.tools.geonodes.core.Instances;
import com.theorem.tools.geonodes.core.Mat4;
import com.theorem.tools.geonodes.core.Mesh;
import com.theorem.tools.geonodes.core.PointCloud;
import com.theorem.ui.TheoremTheme;

import imgui.moulberry92.ImDrawList;
import imgui.moulberry92.ImGui;

/**
 * 内嵌 3D 线框预览视图（MVP 的几何可视化手段）。
 *
 * <h2>为什么用 ImGui drawList 手绘而不是 GL 纹理</h2>
 * <p>旧节点编辑器的预览走 GL 纹理（{@code NodeGraphPreview}），需要管理纹理生命周期
 * （{@code close()} 里必须释放），且与规则图求值强绑定。几何节点 MVP 只需要"看到细分效果"，
 * 用 {@link ImDrawList} 直接画投影后的线段即可：零 GL 资源、无生命周期负担、
 * 窗口关闭不需要清理（见 00-architecture.md §6.2 的既定决策）。
 *
 * <h2>坐标与相机</h2>
 * <ul>
 *   <li>几何是 MC 本土化约定：<b>Y-up</b>、单位 = 1 方块、局部坐标以原点为中心；</li>
 *   <li>轨道相机：{@code yaw/pitch/distance/target}，左键拖动旋转、右键/中键拖动平移、滚轮缩放；</li>
 *   <li>透视投影（fov 45°），近平面 {@link #NEAR} 处对线段做一次裁剪（避免相机穿进几何时线段乱飞）；</li>
 *   <li>首个非空几何出现时按展开后的包围盒自动取景；用户手动动过相机后不再自动挪，
 *       双击预览面板重新取景。</li>
 * </ul>
 *
 * <h2>几何展开（迭代 2）</h2>
 * <p>预览的输入是 {@link GeometrySet}，可能包含 mesh / pointCloud / instances 三种分量。
 * 本类在每帧渲染前先把它"展开"成世界空间线段与点：
 * <ul>
 *   <li>mesh → 所有边；</li>
 *   <li>pointCloud → 每个点画 6 段小十字（尺寸 = 0.03×包围盒对角线，最小 0.01）；</li>
 *   <li>instances → 对每个实例把 {@code source} 递归展开，源几何顶点先经
 *       {@code instance.transform()}（嵌套时与父级矩阵相乘）变换；深度上限 {@link #MAX_DEPTH}
 *       防循环引用。</li>
 * </ul>
 * 自动取景 / 包围盒 / 降级判定都用展开后的世界坐标；> {@link #MAX_EDGES} 段时降级为
 * "只画包围盒 + 统计"，避免百万级实例把主渲染线程拖死。
 */
public final class GeoCanvasView {

    // ------------------------------------------------------------------
    // 相机状态（轨道相机）
    // ------------------------------------------------------------------

    private float yawDeg = -35f;
    private float pitchDeg = 22f;
    private float distance = 8f;
    private final float[] target = {0f, 0f, 0f};

    /** 右键/中键平移是否进行中（InvisibleButton 只被左键激活，因此平移要自己记状态）。 */
    private boolean panning;

    /** 用户是否还没手动动过相机；为 true 时首个几何会自动取景。 */
    private boolean autoFrame = true;
    /** 是否已经做过一次自动取景（之后新几何不再自动挪相机，避免动画图每 100ms 跳一次取景）。 */
    private boolean hasFramed;
    /** 上一次渲染的几何集合引用（按引用判断"求值产出了新几何"）。 */
    private GeometrySet lastGeometry;
    /** 上一次完成展开的几何引用（几何对象不可变；引用未变时跳过展开，空闲帧零展开开销）。 */
    private GeometrySet lastExpandedGeometry;

    // ------------------------------------------------------------------
    // 颜色（0xRRGGBB；经 TheoremTheme.argb 打包成 ImDrawList 的 IM_COL32）
    // 色板来源：03-ui-i18n.md §1.7（TheoremTheme 语义常量）。线框色取架构 §6.2 指定的 0xFF8B9DC3。
    // ------------------------------------------------------------------

    private static final int COL_WIRE = 0x8B9DC3;
    private static final int COL_POINT = 0xFBBF24;
    private static final int COL_GRID = TheoremTheme.LINE;
    private static final int COL_GRID_STRONG = TheoremTheme.LINE_MID;
    private static final int COL_BBOX = TheoremTheme.WARN;
    private static final int COL_AXIS_X = TheoremTheme.ERROR;
    private static final int COL_AXIS_Y = TheoremTheme.OK;
    private static final int COL_AXIS_Z = TheoremTheme.LINK;

    // ------------------------------------------------------------------
    // 投影/展开参数
    // ------------------------------------------------------------------

    /** 垂直视场角（度）。 */
    private static final float FOV_DEG = 45f;
    /** 近平面（相机空间 z 的下限）。 */
    private static final float NEAR = 0.05f;
    /** 展开后线段总数上限；超限降级为包围盒。 */
    private static final int MAX_EDGES = 200_000;
    /** 实例递归深度上限（防循环引用/深层嵌套爆栈）。 */
    private static final int MAX_DEPTH = 4;
    /** 点云存储上限（每个点 6 段十字，会占线段名额）。 */
    private static final int MAX_POINTS = 30_000;

    /** 当前帧相机（世界空间）。 */
    private float eyeX, eyeY, eyeZ;
    private float rightX, rightY, rightZ;
    private float upX, upY, upZ;
    private float fwdX, fwdY, fwdZ;
    /** 焦距（像素）：focal = (h/2) / tan(fov/2)。 */
    private float focal;

    /** 当前帧视图矩形（屏幕坐标）。 */
    private float viewX, viewY, viewW, viewH;

    /** 复用的小坐标缓冲（网格/坐标轴/包围盒投影用，数量很少）。 */
    private final float[] p0 = new float[2];
    private final float[] p1 = new float[2];
    /** 线段端点相机空间坐标（两次投影复用，避免每段分配）。 */
    private final float[] camA = new float[3];
    private final float[] camB = new float[3];

    // ------------------------------------------------------------------
    // 几何展开缓存（每帧重置，按需扩容，避免每帧大量分配）
    // ------------------------------------------------------------------

    /** 世界空间线段：每条 6 个 float（x0,y0,z0,x1,y1,z1）。 */
    private float[] segs = new float[0];
    private int segCount;
    /** 世界空间点：每个 3 个 float。 */
    private float[] pts = new float[0];
    private int ptCount;
    /** 递归展开时命中的实例总数（含嵌套层）。 */
    private int instanceCount;
    /** 展开后的几何统计（用于降级信息行）。 */
    private long sumVerts;
    private long sumEdges;
    private long sumFaces;
    /** 展开后的包围盒 {minX,minY,minZ,maxX,maxY,maxZ}。 */
    private final float[] bounds = {0f, 0f, 0f, 0f, 0f, 0f};
    private boolean hasBounds;
    /** 展开后线段数超限 → 降级为只画包围盒。 */
    private boolean degraded;

    /** 变换顶点时的临时数组（按最大 mesh 顶点数扩容复用）。 */
    private float[] worldScratch = new float[0];

    // ------------------------------------------------------------------
    // 主入口
    // ------------------------------------------------------------------

    /**
     * 在指定屏幕矩形内绘制预览。
     *
     * <p>本方法自己提交一个覆盖整块区域的 invisibleButton 作为输入热区：
     * 相机交互（旋转/平移/缩放）只在鼠标位于预览面板内时生效，
     * 滚轮不会被外层画布或窗口滚动吃掉（预览 child 使用 NoScrollWithMouse）。
     *
     * @param geometry 当前求值输出（null 视为空几何）
     * @param x        矩形左上角屏幕 X
     * @param y        矩形左上角屏幕 Y
     * @param w        矩形宽（像素，必须 &gt; 0）
     * @param h        矩形高（像素，必须 &gt; 0）
     */
    public void render(GeometrySet geometry, float x, float y, float w, float h) {
        // 尺寸退化时直接跳过：26.2 的 0 尺寸 scissor 会崩（项目已有 ScissorGuardMixin 兜底，
        // 但这里也没必要提交非法图元）。
        if (w < 8f || h < 8f) {
            return;
        }
        viewX = x;
        viewY = y;
        viewW = w;
        viewH = h;

        // 输入热区：先提交（父窗口控件顺序无冲突），hover/active 走 ImGui 标准判定。
        ImGui.setCursorScreenPos(x, y);
        ImGui.invisibleButton("##gnPreviewCanvas", w, h);
        boolean hovered = ImGui.isItemHovered();
        boolean active = ImGui.isItemActive();

        // ① 展开几何（实例/点云 → 世界空间线段/点，同时算包围盒与统计）
        collectGeometry(geometry);
        // 几何被清空后允许下一次非空几何重新自动取景（否则删图再建会沿用很久以前的相机）
        if (geometry == null || geometry.isEmpty()) {
            hasFramed = false;
        }

        // ② 首个非空几何出现时按展开后的包围盒自动取景
        if (geometry != lastGeometry) {
            lastGeometry = geometry;
            if (autoFrame && !hasFramed && hasBounds) {
                frameBounds();
                hasFramed = true;
            }
        }

        // ③ 先算一次相机基（平移用上一帧的 right/up/focal 会有一帧滞后），交互后再算一次，
        //    保证本帧投影与刚发生的旋转/缩放一致。
        setupCamera();
        handleCamera(hovered, active);
        setupCamera();

        ImDrawList dl = ImGui.getWindowDrawList();
        // 先画背景（invisibleButton 无视觉，顺序不影响交互）
        dl.addRectFilled(x, y, x + w, y + h, TheoremTheme.argb(TheoremTheme.BG_SUNKEN), 4f);
        drawGrid(dl);
        drawAxes(dl);

        if (!hasBounds) {
            // 没有任何可绘制几何（空几何，或实例的 source 全空）
            drawCenteredText(dl, I18n.get("geonodes.hint.empty"), TheoremTheme.TEXT_FAINT);
        } else if (degraded) {
            // 降级：展开后线段数超限 → 只画包围盒 + 统计
            drawBoundingBox(dl);
            drawStatsLine(dl);
        } else if (segCount == 0 && ptCount == 0) {
            // 有包围盒但没有可画线段/点（例如只有孤立顶点）：至少画出包围盒，避免一片空白
            drawBoundingBox(dl);
        } else {
            drawSegments(dl);
            drawPointCrosses(dl);
        }

        dl.addRect(x, y, x + w, y + h, TheoremTheme.argb(TheoremTheme.LINE), 4f);
    }

    // ------------------------------------------------------------------
    // 几何展开
    // ------------------------------------------------------------------

    /** 重置缓存并从根几何集合开始递归展开。 */
    private void collectGeometry(GeometrySet geometry) {
        // 几何对象不可变：引用未变就复用上一帧展开结果（相机拖动时无需重复实例展开）。
        // 特例：非空但展开不出包围盒（实例 source 全空）时允许每帧重试一次，避免状态卡死。
        if (geometry == lastExpandedGeometry && (geometry == null || geometry.isEmpty() || hasBounds)) {
            return;
        }
        lastExpandedGeometry = geometry;
        segCount = 0;
        ptCount = 0;
        instanceCount = 0;
        sumVerts = 0L;
        sumEdges = 0L;
        sumFaces = 0L;
        hasBounds = false;
        degraded = false;
        collect(geometry, null, 0);
        // 点云十字也占线段名额：把它计入降级判定（统计里已经算进 sumEdges）
        if ((long) segCount + (long) ptCount * 6L > MAX_EDGES) {
            degraded = true;
        }
    }

    /**
     * 递归展开一个几何集合。
     *
     * @param g      待展开几何（null 直接返回）
     * @param parent 父级累计变换（null = 单位矩阵）；实例的 source 顶点先乘本矩阵
     * @param depth  当前递归深度（根 = 0，超过 {@link #MAX_DEPTH} 停止）
     */
    private void collect(GeometrySet g, Mat4 parent, int depth) {
        if (g == null || depth > MAX_DEPTH) {
            return;
        }
        Mesh mesh = g.mesh();
        if (mesh != null) {
            collectMesh(mesh, parent);
        }
        PointCloud cloud = g.points();
        if (cloud != null) {
            collectPoints(cloud, parent);
        }
        Instances instances = g.instances();
        if (instances != null && !instances.isEmpty()) {
            instanceCount += instances.count();
            for (Instances.Instance inst : instances.entries()) {
                // 嵌套实例：世界变换 = 父级 × 本实例（列主序矩阵乘法，左乘父级）
                Mat4 combined = parent == null ? inst.transform() : parent.multiply(inst.transform());
                collect(inst.source(), combined, depth + 1);
            }
        }
    }

    /** 展开一个 mesh：顶点变换一次，边写入线段缓存，同时更新包围盒/统计。 */
    private void collectMesh(Mesh mesh, Mat4 parent) {
        int vc = mesh.vertexCount();
        if (vc <= 0) {
            return;
        }
        sumVerts += vc;
        long edgeCount = mesh.edgeCount();
        sumEdges += edgeCount;
        sumFaces += mesh.faceCount();

        ensureWorldScratch(vc * 3);
        float[] pos = mesh.positionsRaw();
        float[] m = parent == null ? null : parent.raw();
        for (int i = 0; i < vc; i++) {
            float px = pos[i * 3];
            float py = pos[i * 3 + 1];
            float pz = pos[i * 3 + 2];
            float wx;
            float wy;
            float wz;
            if (m == null) {
                wx = px;
                wy = py;
                wz = pz;
            } else {
                // 内联 Mat4.transformPoint（列主序）：避免每顶点一次 float[] 分配
                wx = m[0] * px + m[4] * py + m[8] * pz + m[12];
                wy = m[1] * px + m[5] * py + m[9] * pz + m[13];
                wz = m[2] * px + m[6] * py + m[10] * pz + m[14];
            }
            worldScratch[i * 3] = wx;
            worldScratch[i * 3 + 1] = wy;
            worldScratch[i * 3 + 2] = wz;
            extendBounds(wx, wy, wz);
        }
        if (degraded) {
            // 已决定降级：只保留包围盒/统计，不再累积线段（省内存/时间）
            return;
        }
        int[] edgeVerts = mesh.edgeVertsRaw();
        int ec = (int) Math.min(edgeCount, Integer.MAX_VALUE);
        for (int e = 0; e < ec; e++) {
            if (segCount >= MAX_EDGES) {
                degraded = true;
                return;
            }
            int a = edgeVerts[e * 2];
            int b = edgeVerts[e * 2 + 1];
            appendSeg(
                    worldScratch[a * 3], worldScratch[a * 3 + 1], worldScratch[a * 3 + 2],
                    worldScratch[b * 3], worldScratch[b * 3 + 1], worldScratch[b * 3 + 2]);
        }
    }

    /** 展开点云：位置变换后写入点缓存（渲染时画 6 段小十字）。 */
    private void collectPoints(PointCloud cloud, Mat4 parent) {
        int n = cloud.count();
        if (n <= 0) {
            return;
        }
        sumVerts += n;
        // 每个点 6 段十字，计入总线段数统计
        sumEdges += (long) n * 6L;
        float[] pos = cloud.positionsRaw();
        float[] m = parent == null ? null : parent.raw();
        for (int i = 0; i < n; i++) {
            float px = pos[i * 3];
            float py = pos[i * 3 + 1];
            float pz = pos[i * 3 + 2];
            float wx;
            float wy;
            float wz;
            if (m == null) {
                wx = px;
                wy = py;
                wz = pz;
            } else {
                wx = m[0] * px + m[4] * py + m[8] * pz + m[12];
                wy = m[1] * px + m[5] * py + m[9] * pz + m[13];
                wz = m[2] * px + m[6] * py + m[10] * pz + m[14];
            }
            extendBounds(wx, wy, wz);
            if (degraded) {
                continue;
            }
            if (ptCount >= MAX_POINTS) {
                degraded = true;
                continue;
            }
            appendPoint(wx, wy, wz);
        }
    }

    private void extendBounds(float x, float y, float z) {
        if (!hasBounds) {
            bounds[0] = bounds[3] = x;
            bounds[1] = bounds[4] = y;
            bounds[2] = bounds[5] = z;
            hasBounds = true;
            return;
        }
        if (x < bounds[0]) bounds[0] = x;
        if (y < bounds[1]) bounds[1] = y;
        if (z < bounds[2]) bounds[2] = z;
        if (x > bounds[3]) bounds[3] = x;
        if (y > bounds[4]) bounds[4] = y;
        if (z > bounds[5]) bounds[5] = z;
    }

    private void appendSeg(float x0, float y0, float z0, float x1, float y1, float z1) {
        int need = (segCount + 1) * 6;
        if (need > segs.length) {
            int newLen = Math.max(6 * 4096, segs.length * 2);
            while (newLen < need) {
                newLen *= 2;
            }
            segs = Arrays.copyOf(segs, newLen);
        }
        int o = segCount * 6;
        segs[o] = x0;
        segs[o + 1] = y0;
        segs[o + 2] = z0;
        segs[o + 3] = x1;
        segs[o + 4] = y1;
        segs[o + 5] = z1;
        segCount++;
    }

    private void appendPoint(float x, float y, float z) {
        int need = (ptCount + 1) * 3;
        if (need > pts.length) {
            int newLen = Math.max(3 * 4096, pts.length * 2);
            while (newLen < need) {
                newLen *= 2;
            }
            pts = Arrays.copyOf(pts, newLen);
        }
        int o = ptCount * 3;
        pts[o] = x;
        pts[o + 1] = y;
        pts[o + 2] = z;
        ptCount++;
    }

    private void ensureWorldScratch(int need) {
        if (worldScratch.length >= need) {
            return;
        }
        int newLen = Math.max(3 * 4096, worldScratch.length * 2);
        while (newLen < need) {
            newLen *= 2;
        }
        worldScratch = new float[newLen];
    }

    /** 按展开后的包围盒自动取景。 */
    private void frameBounds() {
        if (!hasBounds) {
            return;
        }
        target[0] = (bounds[0] + bounds[3]) * 0.5f;
        target[1] = (bounds[1] + bounds[4]) * 0.5f;
        target[2] = (bounds[2] + bounds[5]) * 0.5f;
        float radius = 0.5f * Math.max(0.5f, Math.max(
                bounds[3] - bounds[0],
                Math.max(bounds[4] - bounds[1], bounds[5] - bounds[2])));
        // 距离按包围球半径的 3.6 倍：45° fov 下留出舒适边距
        distance = clamp(radius * 3.6f, 1.5f, 200f);
    }

    // ------------------------------------------------------------------
    // 相机交互
    // ------------------------------------------------------------------

    private void handleCamera(boolean hovered, boolean active) {
        // 拖动旋转：invisibleButton 在左键按住期间保持 active。
        if (active) {
            float dx = ImGui.getIO().getMouseDeltaX();
            float dy = ImGui.getIO().getMouseDeltaY();
            if (ImGui.isMouseDown(0)) {
                // 左键旋转：水平拖 = 绕 Y 轴，垂直拖 = 抬升/压低俯仰（夹到 ±89° 防万向节翻转）
                yawDeg -= dx * 0.4f;
                pitchDeg = clamp(pitchDeg + dy * 0.4f, -89f, 89f);
                autoFrame = false;
            }
        }
        // 右键/中键平移：InvisibleButton 只响应左键，无法用 active 判定，这里自己维护拖动状态
        if (hovered && (ImGui.isMouseClicked(1) || ImGui.isMouseClicked(2))) {
            panning = true;
        }
        if (panning) {
            if (ImGui.isMouseDown(1) || ImGui.isMouseDown(2)) {
                panCamera(ImGui.getIO().getMouseDeltaX(), ImGui.getIO().getMouseDeltaY());
                autoFrame = false;
            } else {
                panning = false;
            }
        }
        if (hovered) {
            float wheel = ImGui.getIO().getMouseWheel();
            if (wheel != 0f) {
                // 指数缩放：每格 ~15%，范围 0.5..200 单位
                distance = clamp(distance * (float) Math.pow(0.85f, wheel), 0.5f, 200f);
                autoFrame = false;
            }
            if (ImGui.isMouseDoubleClicked(0)) {
                // 双击：重新取景（等价 Blender 小键盘 . / Home）
                autoFrame = true;
                hasFramed = true;
                if (hasBounds) {
                    frameBounds();
                } else {
                    yawDeg = -35f;
                    pitchDeg = 22f;
                    distance = 8f;
                    target[0] = target[1] = target[2] = 0f;
                }
            }
        }
    }

    /** 平移相机目标点：屏幕上"场景跟着鼠标走"，因此目标点朝反方向移动。 */
    private void panCamera(float dxPixels, float dyPixels) {
        // 每屏幕像素对应的世界单位（近似：透视下与深度相关，这里用 target 处深度 distance）
        float worldPerPixel = distance / Math.max(1f, focal);
        float dRight = -dxPixels * worldPerPixel;
        float dUp = -dyPixels * worldPerPixel;
        target[0] += rightX * dRight + upX * dUp;
        target[1] += rightY * dRight + upY * dUp;
        target[2] += rightZ * dRight + upZ * dUp;
    }

    /** 计算本帧相机基与焦距。 */
    private void setupCamera() {
        double yaw = Math.toRadians(yawDeg);
        double pitch = Math.toRadians(pitchDeg);
        float cp = (float) Math.cos(pitch);
        float sp = (float) Math.sin(pitch);
        float sy = (float) Math.sin(yaw);
        float cy = (float) Math.cos(yaw);
        // 相机位于 target 的球面上（Y-up）：yaw=0 时相机在 +Z 方向
        eyeX = target[0] + distance * cp * sy;
        eyeY = target[1] + distance * sp;
        eyeZ = target[2] + distance * cp * cy;
        // forward = normalize(target - eye)
        fwdX = -cp * sy;
        fwdY = -sp;
        fwdZ = -cp * cy;
        // right = normalize(cross(forward, worldUp))；worldUp=(0,1,0) 时退化为 (cy, 0, -sy)
        rightX = cy;
        rightY = 0f;
        rightZ = -sy;
        // up = cross(right, forward)
        upX = rightY * fwdZ - rightZ * fwdY;
        upY = rightZ * fwdX - rightX * fwdZ;
        upZ = rightX * fwdY - rightY * fwdX;
        focal = (float) ((viewH * 0.5f) / Math.tan(Math.toRadians(FOV_DEG) * 0.5));
    }

    // ------------------------------------------------------------------
    // 地面网格 / 坐标轴
    // ------------------------------------------------------------------

    /** 地面网格（MC Y-up：铺在 y=0 平面，1 单位格）。范围随相机距离自适应，上限 40 单位。 */
    private void drawGrid(ImDrawList dl) {
        int n = Math.max(4, Math.min(40, (int) Math.ceil(distance * 1.2f)));
        int cx = Math.round(target[0]);
        int cz = Math.round(target[2]);
        int colWeak = TheoremTheme.argb(COL_GRID, 0.55f);
        int colStrong = TheoremTheme.argb(COL_GRID_STRONG, 0.9f);
        for (int i = -n; i <= n; i++) {
            int col = (i % 5 == 0) ? colStrong : colWeak;
            float wx = cx + i;
            float wz = cz + i;
            // 平行 X 轴的线
            drawWorldLine(dl, cx - n, 0, wz, cx + n, 0, wz, col, 1f);
            // 平行 Z 轴的线
            drawWorldLine(dl, wx, 0, cz - n, wx, 0, cz + n, col, 1f);
        }
    }

    /** 世界坐标轴（X 红 / Y 绿 / Z 蓝；MC 语境 Y 向上）。 */
    private void drawAxes(ImDrawList dl) {
        float len = Math.max(2.5f, Math.min(8f, distance * 0.4f));
        drawWorldLine(dl, 0, 0, 0, len, 0, 0, TheoremTheme.argb(COL_AXIS_X), 2f);
        drawWorldLine(dl, 0, 0, 0, 0, len, 0, TheoremTheme.argb(COL_AXIS_Y), 2f);
        drawWorldLine(dl, 0, 0, 0, 0, 0, len, TheoremTheme.argb(COL_AXIS_Z), 2f);
        // 轴端点字母（ASCII，不属于 i18n 显示文案：X/Y/Z 是数学符号）
        drawAxisLabel(dl, len, 0, 0, TheoremTheme.argb(COL_AXIS_X), "X");
        drawAxisLabel(dl, 0, len, 0, TheoremTheme.argb(COL_AXIS_Y), "Y");
        drawAxisLabel(dl, 0, 0, len, TheoremTheme.argb(COL_AXIS_Z), "Z");
    }

    private void drawAxisLabel(ImDrawList dl, float wx, float wy, float wz, int col, String text) {
        if (projectPoint(wx, wy, wz, p0)) {
            dl.addText(p0[0] + 2f, p0[1] - 2f, col, text);
        }
    }

    // ------------------------------------------------------------------
    // 线段 / 点云 / 包围盒绘制
    // ------------------------------------------------------------------

    /** 画展开后的全部线段（mesh 边 + 实例展开后的边）。 */
    private void drawSegments(ImDrawList dl) {
        int col = TheoremTheme.argb(COL_WIRE, 0.85f);
        for (int s = 0; s < segCount; s++) {
            int o = s * 6;
            drawWorldSegment(dl,
                    segs[o], segs[o + 1], segs[o + 2],
                    segs[o + 3], segs[o + 4], segs[o + 5], col, 1.2f);
        }
    }

    /** 点云：每个点画 6 段小十字（世界尺寸 = 0.03×包围盒对角线，最小 0.01）。 */
    private void drawPointCrosses(ImDrawList dl) {
        if (ptCount <= 0) {
            return;
        }
        float diag = (float) Math.sqrt(
                sq(bounds[3] - bounds[0]) + sq(bounds[4] - bounds[1]) + sq(bounds[5] - bounds[2]));
        // size = max(0.01, 0.03*diag)，半臂 = size/2
        float half = Math.max(0.005f, 0.015f * diag);
        int col = TheoremTheme.argb(COL_POINT, 0.95f);
        for (int i = 0; i < ptCount; i++) {
            int o = i * 3;
            float x = pts[o];
            float y = pts[o + 1];
            float z = pts[o + 2];
            // X 轴两段
            drawWorldSegment(dl, x, y, z, x + half, y, z, col, 1.2f);
            drawWorldSegment(dl, x, y, z, x - half, y, z, col, 1.2f);
            // Y 轴两段
            drawWorldSegment(dl, x, y, z, x, y + half, z, col, 1.2f);
            drawWorldSegment(dl, x, y, z, x, y - half, z, col, 1.2f);
            // Z 轴两段
            drawWorldSegment(dl, x, y, z, x, y, z + half, col, 1.2f);
            drawWorldSegment(dl, x, y, z, x, y, z - half, col, 1.2f);
        }
    }

    /** 降级模式：只画展开后包围盒的 12 条棱。 */
    private void drawBoundingBox(ImDrawList dl) {
        float[] b = bounds;
        // 8 个角点
        float[][] corners = {
                {b[0], b[1], b[2]}, {b[3], b[1], b[2]}, {b[3], b[1], b[5]}, {b[0], b[1], b[5]},
                {b[0], b[4], b[2]}, {b[3], b[4], b[2]}, {b[3], b[4], b[5]}, {b[0], b[4], b[5]}};
        int[][] edgeIdx = {
                {0, 1}, {1, 2}, {2, 3}, {3, 0},
                {4, 5}, {5, 6}, {6, 7}, {7, 4},
                {0, 4}, {1, 5}, {2, 6}, {3, 7}};
        int col = TheoremTheme.argb(COL_BBOX, 0.9f);
        for (int[] e : edgeIdx) {
            float[] a = corners[e[0]];
            float[] c = corners[e[1]];
            drawWorldSegment(dl, a[0], a[1], a[2], c[0], c[1], c[2], col, 1.5f);
        }
    }

    private void drawStatsLine(ImDrawList dl) {
        // 复用已登记的 status_geom 键（V/E/F 三个 %d）；点云顶点/十字线已计入统计
        String text = I18n.get("geonodes.status_geom",
                clampToInt(sumVerts), clampToInt(sumEdges), clampToInt(sumFaces));
        dl.addText(viewX + 6f, viewY + viewH - ImGui.getTextLineHeight() - 6f,
                TheoremTheme.argb(TheoremTheme.TEXT_FAINT), text);
    }

    private void drawCenteredText(ImDrawList dl, String text, int hexRgb) {
        if (text == null || text.isEmpty()) return;
        float tw = ImGui.calcTextSizeX(text);
        float th = ImGui.getTextLineHeight();
        dl.addText(viewX + (viewW - tw) * 0.5f, viewY + (viewH - th) * 0.5f,
                TheoremTheme.argb(hexRgb), text);
    }

    // ------------------------------------------------------------------
    // 投影与工具
    // ------------------------------------------------------------------

    /**
     * 世界点 → 屏幕点（网格/坐标轴用；线段绘制走带近平面裁剪的 {@link #drawWorldSegment}）。
     *
     * @param out 长度 ≥ 2 的输出缓冲（屏幕 x/y）
     * @return false 表示点在近平面之后（不可投影）
     */
    private boolean projectPoint(float wx, float wy, float wz, float[] out) {
        float px = wx - eyeX;
        float py = wy - eyeY;
        float pz = wz - eyeZ;
        float cz = px * fwdX + py * fwdY + pz * fwdZ;
        if (cz <= NEAR) {
            return false;
        }
        float cx = px * rightX + py * rightY + pz * rightZ;
        float cy = px * upX + py * upY + pz * upZ;
        out[0] = viewX + viewW * 0.5f + cx * focal / cz;
        out[1] = viewY + viewH * 0.5f - cy * focal / cz;
        return true;
    }

    /** 世界空间线段：两端都能投影时画一条线（用于网格/坐标轴，不做近平面裁剪）。 */
    private void drawWorldLine(ImDrawList dl, float x0, float y0, float z0,
                               float x1, float y1, float z1, int col, float thickness) {
        if (!projectPoint(x0, y0, z0, p0) || !projectPoint(x1, y1, z1, p1)) {
            return;
        }
        dl.addLine(p0[0], p0[1], p1[0], p1[1], col, thickness);
    }

    /** 世界空间线段（带近平面裁剪）：几何线框/点云十字/包围盒统一走这里。 */
    private void drawWorldSegment(ImDrawList dl, float ax, float ay, float az,
                                  float bx, float by, float bz, int col, float thickness) {
        // 相机空间变换（内联，避免每段分配）
        float arx = ax - eyeX;
        float ary = ay - eyeY;
        float arz = az - eyeZ;
        camA[0] = arx * rightX + ary * rightY + arz * rightZ;
        camA[1] = arx * upX + ary * upY + arz * upZ;
        camA[2] = arx * fwdX + ary * fwdY + arz * fwdZ;
        float brx = bx - eyeX;
        float bry = by - eyeY;
        float brz = bz - eyeZ;
        camB[0] = brx * rightX + bry * rightY + brz * rightZ;
        camB[1] = brx * upX + bry * upY + brz * upZ;
        camB[2] = brx * fwdX + bry * fwdY + brz * fwdZ;

        float ax2 = camA[0], ay2 = camA[1], az2 = camA[2];
        float bx2 = camB[0], by2 = camB[1], bz2 = camB[2];
        if (az2 <= NEAR && bz2 <= NEAR) {
            return; // 整段在相机后方
        }
        // 近平面裁剪：把在相机后方的一端沿相机空间插值到近平面
        if (az2 <= NEAR) {
            float t = (NEAR - az2) / (bz2 - az2);
            ax2 += (bx2 - ax2) * t;
            ay2 += (by2 - ay2) * t;
            az2 = NEAR;
        } else if (bz2 <= NEAR) {
            float t = (NEAR - bz2) / (az2 - bz2);
            bx2 += (ax2 - bx2) * t;
            by2 += (ay2 - by2) * t;
            bz2 = NEAR;
        }
        float cx = viewX + viewW * 0.5f;
        float cy = viewY + viewH * 0.5f;
        dl.addLine(
                cx + ax2 * focal / az2, cy - ay2 * focal / az2,
                cx + bx2 * focal / bz2, cy - by2 * focal / bz2,
                col, thickness);
    }

    private static int clampToInt(long v) {
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, v));
    }

    private static float sq(float v) {
        return v * v;
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
