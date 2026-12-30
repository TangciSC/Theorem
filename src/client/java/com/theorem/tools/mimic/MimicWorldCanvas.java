package com.theorem.tools.mimic;

import com.moulberry.axiom.RayCaster;
import com.moulberry.axiom.core_rendering.AxiomBufferUsage;
import com.moulberry.axiom.core_rendering.AxiomDraw;
import com.moulberry.axiom.core_rendering.AxiomDrawBuffer;
import com.moulberry.axiom.core_rendering.AxiomRenderPipelines;
import com.moulberry.axiom.core_rendering.AxiomRenderer;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.render.VertexConsumerProvider;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.tools.Tool;
import com.moulberry.axiom.utils.RegionHelper;
import com.moulberry.axiom.utils.RenderHelper;
import com.theorem.i18n.I18n;
import com.theorem.ide.TheoremIDE;
import com.theorem.tools.shared.ImageImport;
import com.theorem.ui.SdlCompat;
import net.minecraft.client.Minecraft;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.lwjgl.sdl.SDLMouse;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 等形状转化「世界表面画布」:取代 2D 屏幕画布,直接在世界的方块表面上像素级绘制。
 *
 * 语义(用户确认):
 * - 无画布/体素化大小限制:绘制数据按图层组织,每图层按方块面分块存储
 *   (Map<pos, byte[6][]>),按需分配,用户可在世界任意方块表面绘制,跨方块连续
 *   (全局像素坐标 Bresenham,笔刷天然跨方块)。
 * - 单方块分辨率 res(每方块表面像素细分,8/16/32 可调,默认 16):绘制时命中方块面的
 *   局部坐标(getPositionWithinBlock 0~1)×res → 像素。
 * - 图层系统(PS 式):多绘制图层(上限 8),每层独立绘制/显示隐藏;体素化时所有可见
 *   图层按面 OR 合并成一个图案再匹配;堆叠深度仍由 layers(1~6,互补固定开启)控制,
 *   沿法线正向(面外)逐层堆叠。
 * - 痕迹仅显示当前绘制图层(切换图层痕迹随之切换);隐藏当前层自动切到最近可见层。
 * - 体素化:Enter(UserAction.ENTER 由 MimicBrush 转发)遍历所有已画面,每面一次
 *   resample(drawSize=res, voxelSize=1, layers)——32×32 子像素采样自动适配 8/16/32,
 *   结果直接放置到世界(RegionHelper 可撤销),数据保留可再次 Enter(覆盖式)。
 * - 交互:右键按住绘制/Shift+右键擦除;透视/正交均可(OrthoView.raycastBlock
 *   自动切换);悬停面显示网格线 + 已画像素 quad + 笔刷高亮。
 */
public final class MimicWorldCanvas {

    // ==================== 参数 ====================

    /** 单方块分辨率(每面像素数/边):8/16/32,默认 16。 */
    public int res = 16;
    /** 体素化堆叠层数 1-6(互补固定开启)。 */
    public int layers = 1;
    /** 笔刷大小(像素,方形)。 */
    public int brushSize = 1;
    /**
     * 上一次体素化里"类型码解析不出方块"的格子数（见 {@code placeBlock}）。
     *
     * <p>用于把"零结果"的两种成因区分开：是变体基础方块没就绪（需要玩家去变体匹配里
     * 选一次方块），还是真的没有可放置内容 —— 两者的处理方式完全不同。
     */
    private int invalidVariantCount = 0;
    /** 突出:开启后各层沿法线方向逐层收缩(形态学腐蚀)叠加放置,形成阶梯浮雕。 */
    public boolean emboss;
    /**
     * 突出收缩比例(0~50%,默认 15):最上层累计收缩 = 图案包围盒短边 × 比例,
     * 各层线性递增(层 l = 短边×比例×l/(层数-1)),并钳制在「保证非空」上限内
     * —— 收缩量再大也不会把上层腐蚀空,阶梯始终可见。
     */
    public int embossShrink = 15;

    // ==================== 数据:图层列表,每层按方块分块存储 ====================

    /** 图层数上限。 */
    public static final int MAX_LAYERS = 8;

    /** 一个绘制图层:方块面位图 + 可见性(参与体素化合并)。 */
    public static final class Layer {
        /** 方块坐标(BlockPos.asLong) → 6 面位图[faceId][res*res],null = 未绘制。 */
        final Map<Long, byte[][]> surfaces = new HashMap<>();
        boolean visible = true;
        final String name;

        Layer(String name) {
            this.name = name;
        }
    }

    private final List<Layer> layerList = new ArrayList<>();
    /** 当前绘制图层索引。 */
    private int activeLayer;
    /** 显示全部开关:痕迹叠加显示所有可见图层(默认仅当前层)。 */
    private boolean showAllLayers;

    public MimicWorldCanvas() {
        layerList.add(new Layer(I18n.get("tool.mimicbrush.layer") + " 1"));
    }

    private Layer currentLayer() {
        return layerList.get(activeLayer);
    }

    // ==================== 渲染缓存 ====================

    /**
     * 全局像素痕迹顶点缓冲(世界坐标,内容变化才重建):
     * ChunkedBlockRegion 同款 AxiomDraw 路径 —— 相机平移走每帧 modelViewMatrix
     * uniform,顶点零重建;贪心矩形合并减少顶点量(大面积图案 2~10 倍)。
     */
    private AxiomDrawBuffer traceBuffer;
    private boolean traceDirty = true;

    // ==================== 绘制状态 ====================

    private boolean painting;
    private Direction lastFace;
    /** 笔画基准方块(当前面平面,法线轴分量)。 */
    private BlockPos lastBase;
    /** 笔画所在面的法线轴坐标(同朝向不同平行平面不连线)。 */
    private int lastNormal;
    /** 当前笔画画/擦(Shift+右键=擦)。 */
    private boolean lastErase;
    private int lastGu, lastGv;  // 上次全局像素(u/v 轴:方块 u 分量×res + 局部像素)
    /** 右键上一帧状态(图章模式边沿检测)。 */
    private boolean rmbWasDown;

    // ==================== 面轴约定(与等色彩模式一致) ====================

    private static Direction.Axis uAxis(Direction face) {
        Direction.Axis axis = face.getAxis();
        return axis == Direction.Axis.X ? Direction.Axis.Z : Direction.Axis.X;
    }

    private static Direction.Axis vAxis(Direction face) {
        Direction.Axis axis = face.getAxis();
        return axis == Direction.Axis.Y ? Direction.Axis.Z : Direction.Axis.Y;
    }

    private static int coord(BlockPos p, Direction.Axis a) {
        return a == Direction.Axis.X ? p.getX() : a == Direction.Axis.Y ? p.getY() : p.getZ();
    }

    private static double comp(Vec3 v, Direction.Axis a) {
        return a == Direction.Axis.X ? v.x : a == Direction.Axis.Y ? v.y : v.z;
    }

    /**
     * 面内 (u, v)(方块单位,可小数)→ 世界坐标 {x, y, z}。
     * 面所在平面:正方向面(EAST/UP/SOUTH)在方块最小角 +1 处,负方向面在方块最小角。
     */
    private static double[] worldOf(BlockPos pos, Direction face, double u, double v) {
        Direction.Axis uA = uAxis(face), vA = vAxis(face);
        Direction.Axis axis = face.getAxis();
        double base = coord(pos, axis)
            + (face.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 1 : 0);
        double x = uA == Direction.Axis.X ? u : vA == Direction.Axis.X ? v : base;
        double y = uA == Direction.Axis.Y ? u : vA == Direction.Axis.Y ? v : base;
        double z = uA == Direction.Axis.Z ? u : vA == Direction.Axis.Z ? v : base;
        return new double[]{x, y, z};
    }

    /** 以 base 为法线轴基准,把面内 u/v 方块分量写回坐标。 */
    private static BlockPos setUV(BlockPos base, Direction face, int bu, int bv) {
        Direction.Axis uA = uAxis(face), vA = vAxis(face);
        int x = uA == Direction.Axis.X ? bu : vA == Direction.Axis.X ? bv : base.getX();
        int y = uA == Direction.Axis.Y ? bu : vA == Direction.Axis.Y ? bv : base.getY();
        int z = uA == Direction.Axis.Z ? bu : vA == Direction.Axis.Z ? bv : base.getZ();
        return new BlockPos(x, y, z);
    }

    // ==================== 像素写入 ====================

    /**
     * 命中方块面的局部像素 [lu, lv](0..res-1,clamp)。
     * 注意:getPositionWithinBlock 返回的是世界坐标(已 clamp 到方块内 [n+0.01, n+0.99]),
     * 需先减去方块坐标得 0~1 局部坐标。
     */
    private int[] localPixels(BlockPos pos, Direction face, Vec3 local) {
        double u = comp(local, uAxis(face)) - coord(pos, uAxis(face));
        double v = comp(local, vAxis(face)) - coord(pos, vAxis(face));
        int lu = (int) Math.floor(u * res);
        int lv = (int) Math.floor(v * res);
        lu = Math.max(0, Math.min(res - 1, lu));
        lv = Math.max(0, Math.min(res - 1, lv));
        return new int[]{lu, lv};
    }

    /** 取当前图层位图(按需分配)。 */
    private byte[] getBits(BlockPos pos, Direction face) {
        Map<Long, byte[][]> surfaces = currentLayer().surfaces;
        long key = pos.asLong();
        byte[][] faces = surfaces.get(key);
        if (faces == null) {
            faces = new byte[6][];
            surfaces.put(key, faces);
        }
        int f = face.ordinal();
        if (faces[f] == null) {
            faces[f] = new byte[res * res];
        }
        return faces[f];
    }

    private void setPixel(BlockPos pos, Direction face, int lu, int lv, boolean value) {
        byte[] bits = getBits(pos, face);
        bits[lv * res + lu] = (byte) (value ? 1 : 0);
        traceDirty = true;
    }

    /**
     * 笔刷写入:全局像素 (gu, gv) 为中心的 brushSize×brushSize 方形。
     * 全局像素 = 面平面坐标:方块 u 分量×res + 局部像素;笔刷溢出自动落到相邻方块,
     * 跨方块绘制天然连续。value=true 画 / false 擦(Shift+右键)。
     */
    private void paintBrush(BlockPos base, Direction face, int gu, int gv, boolean value) {
        int r = (brushSize - 1) / 2;
        for (int du = -r; du < -r + brushSize; du++) {
            for (int dv = -r; dv < -r + brushSize; dv++) {
                int pu = gu + du, pv = gv + dv;
                int bu = Math.floorDiv(pu, res);
                int bv = Math.floorDiv(pv, res);
                int lu = pu - bu * res, lv = pv - bv * res;
                setPixel(setUV(base, face, bu, bv), face, lu, lv, value);
            }
        }
    }

    // ==================== 查询 ====================

    /** 当前图层已绘制面数(侧边栏显示;含像素的面)。 */
    public int paintedFaceCount() {
        int n = 0;
        for (byte[][] faces : currentLayer().surfaces.values()) {
            for (byte[] b : faces) {
                if (b != null && !isEmpty(b)) n++;
            }
        }
        return n;
    }

    private static boolean isEmpty(byte[] bits) {
        for (byte b : bits) {
            if (b != 0) return false;
        }
        return true;
    }

    /** 清空当前图层(侧边栏按钮;入撤销栈可恢复)。 */
    public void clearActiveLayer() {
        pushHistory();
        currentLayer().surfaces.clear();
        traceDirty = true;
    }

    /** 清绘制中状态(工具切换时调用,避免切回后残留笔画状态)。 */
    public void resetPainting() {
        painting = false;
        lastFace = null;
        lastBase = null;
        lastNormal = 0;
    }

    /** 单方块分辨率变化:所有图层已有绘制最近邻重采样(放大每像素铺开/缩小抽样)。 */
    public void setRes(int newRes) {
        if (newRes == res) return;
        int oldRes = res;
        for (Layer layer : layerList) {
            for (byte[][] faces : layer.surfaces.values()) {
                for (int f = 0; f < 6; f++) {
                    byte[] bits = faces[f];
                    if (bits == null) continue;
                    faces[f] = resampleBits(bits, oldRes, newRes);
                }
            }
        }
        res = newRes;
        // 分辨率变化重采样后历史快照的位图尺寸失效,清空历史栈
        undoStack.clear();
        redoStack.clear();
        traceDirty = true;
    }

    private static byte[] resampleBits(byte[] bits, int oldRes, int newRes) {
        byte[] out = new byte[newRes * newRes];
        for (int ny = 0; ny < newRes; ny++) {
            int oy = Math.min(oldRes - 1, ny * oldRes / newRes);
            for (int nx = 0; nx < newRes; nx++) {
                int ox = Math.min(oldRes - 1, nx * oldRes / newRes);
                out[ny * newRes + nx] = bits[oy * oldRes + ox];
            }
        }
        return out;
    }

    // ==================== 笔画级撤销/重做(整画布位图快照,上限 64 步) ====================

    private static final int MAX_HISTORY = 64;
    private final java.util.Deque<Snapshot> undoStack = new java.util.ArrayDeque<>();
    private final java.util.Deque<Snapshot> redoStack = new java.util.ArrayDeque<>();

    /** 快照:深拷贝全部图层(含可见性)+ 当前图层索引。 */
    /** 快照:深拷贝全部图层(含可见性)+ 当前图层索引。 */
    private static final class Snapshot {
        final java.util.List<Layer> snapshotLayers;
        final int activeLayer;

        Snapshot(java.util.List<Layer> snapshotLayers, int activeLayer) {
            this.snapshotLayers = snapshotLayers;
            this.activeLayer = activeLayer;
        }
    }

    private Snapshot snapshot() {
        java.util.List<Layer> copy = new ArrayList<>();
        for (Layer layer : layerList) {
            java.util.Map<Long, byte[][]> sc = new HashMap<>();
            for (java.util.Map.Entry<Long, byte[][]> e : layer.surfaces.entrySet()) {
                byte[][] faces = e.getValue();
                byte[][] fc = new byte[6][];
                for (int f = 0; f < 6; f++) {
                    byte[] b = faces[f];
                    if (b != null) fc[f] = b.clone();
                }
                sc.put(e.getKey(), fc);
            }
            Layer lc = new Layer(layer.name);
            lc.visible = layer.visible;
            lc.surfaces.putAll(sc);
            copy.add(lc);
        }
        return new Snapshot(copy, activeLayer);
    }

    /** 用户操作开始前调用:记录当前状态入撤销栈(新操作清空重做栈)。 */
    public void pushHistory() {
        if (!redoStack.isEmpty()) {
            redoStack.clear();
        }
        undoStack.push(snapshot());
        while (undoStack.size() > MAX_HISTORY) {
            undoStack.removeLast();
        }
    }

    public boolean canUndo() {
        return !undoStack.isEmpty();
    }

    public boolean canRedo() {
        return !redoStack.isEmpty();
    }

    /** 撤销一步(恢复全部图层快照与当前层,痕迹缓冲重建);无可撤销时无操作。 */
    public void undo() {
        if (undoStack.isEmpty()) {
            return;
        }
        redoStack.push(snapshot());
        Snapshot s = undoStack.pop();
        restoreSnapshot(s);
        traceDirty = true;
    }

    /** 重做一步;无可重做时无操作。 */
    public void redo() {
        if (redoStack.isEmpty()) {
            return;
        }
        undoStack.push(snapshot());
        Snapshot s = redoStack.pop();
        restoreSnapshot(s);
        traceDirty = true;
    }

    private void restoreSnapshot(Snapshot s) {
        layerList.clear();
        layerList.addAll(s.snapshotLayers);
        activeLayer = Math.max(0, Math.min(s.activeLayer, layerList.size() - 1));
    }

    // ==================== 图层操作 ====================

    public int getLayerCount() {
        return layerList.size();
    }

    public int getActiveLayerIndex() {
        return activeLayer;
    }

    public String getLayerName(int i) {
        return layerList.get(i).name;
    }

    public boolean isLayerVisible(int i) {
        return layerList.get(i).visible;
    }

    /** 新建图层并切换为当前层(空层,不入历史)。 */
    public void newLayer() {
        if (layerList.size() >= MAX_LAYERS) return;
        layerList.add(new Layer(I18n.get("tool.mimicbrush.layer") + " " + (layerList.size() + 1)));
        activeLayer = layerList.size() - 1;
        traceDirty = true;
    }

    /** 删除图层(至少保留 1 层;删除丢数据,入撤销栈可恢复)。 */
    public void deleteLayer(int i) {
        if (layerList.size() <= 1 || i < 0 || i >= layerList.size()) return;
        pushHistory();
        layerList.remove(i);
        if (activeLayer == i) {
            activeLayer = Math.min(i, layerList.size() - 1);
        } else if (activeLayer > i) {
            activeLayer--;
        }
        traceDirty = true;
    }

    /** 切换当前绘制图层(痕迹随之切换)。 */
    public void setActiveLayer(int i) {
        if (i < 0 || i >= layerList.size()) return;
        activeLayer = i;
        traceDirty = true;
    }

    /** 切换图层可见性(隐藏当前层时自动切到最近可见层,保证痕迹可见)。 */
    public void toggleLayerVisible(int i) {
        if (i < 0 || i >= layerList.size()) return;
        layerList.get(i).visible = !layerList.get(i).visible;
        if (i == activeLayer && !layerList.get(i).visible) {
            for (int k = 0; k < layerList.size(); k++) {
                if (layerList.get(k).visible) {
                    activeLayer = k;
                    break;
                }
            }
        }
        traceDirty = true;
    }

    public boolean isShowAllLayers() {
        return showAllLayers;
    }

    /** 显示全部开关:开启后痕迹叠加显示所有可见图层(关闭仅当前层)。 */
    public void setShowAllLayers(boolean v) {
        if (showAllLayers == v) return;
        showAllLayers = v;
        traceDirty = true;
    }

    /** 合并所有可见图层(按方块面 OR;同面位图逐像素或)—— 痕迹叠加与体素化共用。 */
    private Map<Long, byte[][]> mergeVisibleLayers() {
        Map<Long, byte[][]> merged = new HashMap<>();
        for (Layer layer : layerList) {
            if (!layer.visible) continue;
            for (Map.Entry<Long, byte[][]> e : layer.surfaces.entrySet()) {
                byte[][] src = e.getValue();
                byte[][] dst = merged.get(e.getKey());
                if (dst == null) {
                    dst = new byte[6][];
                    merged.put(e.getKey(), dst);
                }
                for (int f = 0; f < 6; f++) {
                    byte[] sb = src[f];
                    if (sb == null) continue;
                    byte[] db = dst[f];
                    if (db == null) {
                        dst[f] = sb.clone();
                        continue;
                    }
                    for (int i = 0; i < sb.length; i++) {
                        db[i] |= sb[i];
                    }
                }
            }
        }
        return merged;
    }

    // ==================== PNG 图章(导入到世界画布位图) ====================

    /** PNG 文件列表与选中项(等形状图章;与等色彩独立)。 */
    private static final java.util.List<String> pngFiles = new java.util.ArrayList<>();
    private static int selectedPng = -1;
    private boolean importMode;
    private int imgW, imgH;
    /** 每像素亮度 0-255(标准亮度 r*299+g*587+b*114 / 1000),透明 = -1。 */
    private int[] imgLuma;
    /** 二值化掩码(1=填充),由亮度/阈值/反转重建。 */
    private byte[] imgMask;
    /** 二值化阈值 0-255(默认 128:亮度大于阈值视为填充)。 */
    private int importThreshold = 128;
    /** 黑白反转(默认 亮→填充;开启 暗→填充)。 */
    private boolean importInvert;
    /** 图章比例(0.1~10.0,默认 1.0 = 原图像素)。 */
    private float importScale = 1.0f;
    /** 最近导入的文件(比例变化时重新导入)。 */
    private String lastImportedFile;

    public static java.util.List<String> getPngFiles() {
        return pngFiles;
    }

    public static int getSelectedPng() {
        return selectedPng;
    }

    public static void setSelectedPng(int i) {
        selectedPng = i;
    }

    public boolean isImportMode() {
        return importMode;
    }

    public int getImgWidth() {
        return imgW;
    }

    public int getImgHeight() {
        return imgH;
    }

    /** 导入 PNG 图章:按比例缩放解码(最近邻,等色彩同款)→ 每像素亮度(alpha<128=透明)。 */
    public void importPng(String fileName) {
        com.mojang.blaze3d.platform.NativeImage img = ImageImport.load(fileName);
        if (img == null) return;
        try {
            int w = img.getWidth(), h = img.getHeight();
            if (w <= 0 || h <= 0) return;
            lastImportedFile = fileName;
            double s = importScale;
            int nw = Math.max(1, (int) Math.round(w * s));
            int nh = Math.max(1, (int) Math.round(h * s));
            imgW = nw;
            imgH = nh;
            imgLuma = new int[nw * nh];
            for (int y = 0; y < nh; y++) {
                int sy = Math.min(h - 1, y * h / nh);
                for (int x = 0; x < nw; x++) {
                    int sx = Math.min(w - 1, x * w / nw);
                    int argb = img.getPixel(sx, sy);
                    int alpha = (argb >>> 24) & 0xFF;
                    if (alpha < 128) {
                        imgLuma[y * nw + x] = -1;
                        continue;
                    }
                    int r = (argb >> 16) & 0xFF, g = (argb >> 8) & 0xFF, b = argb & 0xFF;
                    imgLuma[y * nw + x] = (r * 299 + g * 587 + b * 114) / 1000;
                }
            }
            rebuildMask();
            importMode = true;
            TheoremIDE.addOutput(I18n.get("tool.mimicbrush.import_ok", imgW + "x" + imgH));
        } catch (Throwable t) {
            TheoremIDE.addOutput(I18n.get("tool.mimicbrush.import_failed", t.getMessage()));
        } finally {
            img.close();
        }
    }

    public float getImportScale() {
        return importScale;
    }

    /** 图章比例(0.1~10.0),变化时若已导入自动重新导入(最近邻重采样)。 */
    public void setImportScale(float s) {
        importScale = Math.max(0.1f, Math.min(10.0f, s));
        if (importMode && lastImportedFile != null) {
            importPng(lastImportedFile);
        }
    }

    /** 由亮度/阈值/反转重建二值化掩码(与旧画布同款语义:亮度>阈值填充,invert 反转)。 */
    private void rebuildMask() {
        if (imgLuma == null) return;
        imgMask = new byte[imgLuma.length];
        for (int i = 0; i < imgLuma.length; i++) {
            int luma = imgLuma[i];
            if (luma < 0) continue;
            boolean filled = luma > importThreshold;
            imgMask[i] = (byte) (importInvert ? (filled ? 0 : 1) : (filled ? 1 : 0));
        }
    }

    public int getImportThreshold() {
        return importThreshold;
    }

    public void setImportThreshold(int t) {
        importThreshold = Math.max(0, Math.min(255, t));
        rebuildMask();
    }

    public boolean isImportInvert() {
        return importInvert;
    }

    public void setImportInvert(boolean v) {
        importInvert = v;
        rebuildMask();
    }

    /** 清除图章(退出图章模式,保留已绘制内容)。 */
    public void clearImport() {
        importMode = false;
        imgLuma = null;
        imgMask = null;
    }

    /** 图章写入:锚定命中像素(中心对齐),掩码像素 → 全局像素 → 面位图(跨方块自动)。 */
    private void stamp(RayCaster.RaycastResult hit) {
        Direction face = hit.direction();
        BlockPos pos = hit.blockPos();
        Vec3 local = hit.getPositionWithinBlock();
        int[] px = localPixels(pos, face, local);
        int gu = coord(pos, uAxis(face)) * res + px[0];
        int gv = coord(pos, vAxis(face)) * res + px[1];
        for (int py = 0; py < imgH; py++) {
            for (int pxx = 0; pxx < imgW; pxx++) {
                if (imgMask[py * imgW + pxx] == 0) continue;
                int pu = gu + pxx - imgW / 2;
                int pv = gv + py - imgH / 2;
                int bu = Math.floorDiv(pu, res);
                int bv = Math.floorDiv(pv, res);
                int lu = pu - bu * res, lv = pv - bv * res;
                setPixel(setUV(pos, face, bu, bv), face, lu, lv, true);
            }
        }
    }

    // ==================== 每帧挂点(MimicBrush.render 调用) ====================

    /** SDL 直读右键(26.3 起 GLFW 已移除；与等色彩模式一致,不受 ImGui/编辑器键位捕获影响)。 */
    private static boolean isRmbDown() {
        return SdlCompat.isMouseDown(SDLMouse.SDL_BUTTON_RIGHT);
    }

    public void render(AxiomWorldRenderContext ctx) {
        RayCaster.RaycastResult hit = OrthoView.raycastBlock();
        boolean rmb = isRmbDown();

        // PNG 图章模式:右键按下边沿 = 放置整图(中心对齐,透明跳过)
        if (importMode && imgMask != null) {
            if (rmb && !rmbWasDown && hit != null) {
                pushHistory();
                stamp(hit);
            }
            rmbWasDown = rmb;
            renderWorld(ctx, hit);
            return;
        }
        rmbWasDown = rmb;

        if (rmb && hit != null) {
            // 擦除 = Shift+右键(与等色彩模式交互统一)
            boolean erase = Tool.isShiftDown();
            Direction face = hit.direction();
            BlockPos pos = hit.blockPos();
            int normal = coord(pos, face.getAxis());
            Vec3 local = hit.getPositionWithinBlock();
            int[] px = localPixels(pos, face, local);
            int gu = coord(pos, uAxis(face)) * res + px[0];
            int gv = coord(pos, vAxis(face)) * res + px[1];
            if (!painting || lastFace != face || lastNormal != normal || lastErase != erase) {
                // 首像素 / 换面 / 换平行平面 / 切换画擦:笔画开始(入撤销栈),重置基准
                painting = true;
                lastErase = erase;
                lastFace = face;
                lastNormal = normal;
                lastBase = pos;
                lastGu = gu;
                lastGv = gv;
                pushHistory();
                paintBrush(lastBase, lastFace, lastGu, lastGv, !erase);
            } else {
                // 同一面平面:Bresenham 全局像素连线(跨方块连续)
                int x0 = lastGu, y0 = lastGv;
                int dx = Math.abs(gu - x0), dy = -Math.abs(gv - y0);
                int sx = x0 < gu ? 1 : -1, sy = y0 < gv ? 1 : -1;
                int err = dx + dy;
                while (true) {
                    paintBrush(lastBase, face, x0, y0, !erase);
                    if (x0 == gu && y0 == gv) break;
                    int e2 = 2 * err;
                    if (e2 >= dy) { err += dy; x0 += sx; }
                    if (e2 <= dx) { err += dx; y0 += sy; }
                }
                lastGu = gu;
                lastGv = gv;
            }
        } else if (!rmb) {
            if (painting) painting = false;
            lastFace = null;
        } else {
            // 右键按下但未命中:重置连线基准(避免恢复命中时从旧点桥接)
            lastFace = null;
        }

        renderWorld(ctx, hit);
    }

    // ==================== 世界渲染 ====================

    private void renderWorld(AxiomWorldRenderContext ctx, RayCaster.RaycastResult hit) {
        Minecraft mc = Minecraft.getInstance();
        // 1) 全局像素痕迹:世界坐标顶点缓存,内容变化才重建;每帧仅更新矩阵
        if (traceDirty) {
            rebuildTraceBuffer();
            traceDirty = false;
        }
        if (traceBuffer != null) {
            // 世界坐标顶点缓存(内容变化才重建);mat = poseStack 初始(视图旋转矩阵) × T(−相机),
            // double 精度构建;渲染前 pushModelViewMatrix(mat) 同步 RenderSystem 模型视图,
            // AxiomDraw.modelViewMatrix 同值 → shader clip = ProjMat uniform × mat × world
            Matrix4d m = new Matrix4d();
            m.translate(-ctx.position().x, -ctx.position().y, -ctx.position().z);
            var ps = ctx.poseStack();
            ps.pushPose();
            ps.mulPose(new Matrix4f(m));
            Matrix4f mat = new Matrix4f(ps.last().pose());
            ps.popPose();
            RenderHelper.pushModelViewMatrix(mat);
            try {
                AxiomRenderer.renderPipeline(AxiomRenderPipelines.POSITION_COLOR_WITHOUT_WRITE_DEPTH,
                    mc.gameRenderer.mainRenderTarget(),
                    // Axiom 6.2.1 的 renderPipeline(List) 会 removeIf 清理无效缓冲，传入的列表必须可变。
                    new ArrayList<>(List.of(new AxiomDraw(traceBuffer, mat, null))));
            } finally {
                RenderHelper.popModelViewStack();
            }
        }
        // 2) 悬停辅助:网格线 + 笔刷高亮(白色,仅悬停面,顶点少每帧重建)
        if (hit != null) {
            rebuildHoverOverlay(ctx, hit);
        }
    }

    /**
     * 线段渲染上下文:
     * poseStack 初始矩阵 = 视图旋转矩阵(AxiomWorldRenderContext 由 CameraRenderState.viewRotationMatrix 构建),
     * push 后 translate(−相机) 得到视图矩阵;
     * 顶点经 mat 变换(视图 × 平移),渲染时再 pushModelViewMatrix(mat),
     * shader 侧 clip = ProjMat uniform × mat × world,
     * 附着世界坐标不随视角漂移。法线偏移由 emitLine/emitQuad 逐条传入(各面法线不同)。
     */
    private static final class LineCtx {
        final VertexConsumer buf;
        final Matrix4f mat;

        LineCtx(AxiomWorldRenderContext ctx, VertexConsumer buf) {
            this.buf = buf;
            var ps = ctx.poseStack();
            ps.pushPose();
            ps.translate((float) -ctx.position().x, (float) -ctx.position().y, (float) -ctx.position().z);
            this.mat = new Matrix4f(ps.last().pose());
            ps.popPose();
        }
    }

    /**
     * 重建全局像素痕迹顶点缓冲(世界坐标 + 沿面法线偏移,不含相机变换):
     * 仅当前绘制图层(切换图层痕迹随之切换);「显示全部」开启时叠加所有可见图层
     * (按面 OR 合并);每面每行扫描连续已画段并向下扩展矩形(贪心矩形合并,visited 标记),
     * 大面积/实心图案顶点量比逐像素 quad 降低 2~10 倍;仅内容变化时调用。
     */
    private void rebuildTraceBuffer() {
        if (traceBuffer != null) {
            traceBuffer.close();
            traceBuffer = null;
        }
        Map<Long, byte[][]> surfaces = showAllLayers ? mergeVisibleLayers() : currentLayer().surfaces;
        if (surfaces.isEmpty()) return;
        var vcp = VertexConsumerProvider.shared();
        var buf = vcp.begin(
            com.mojang.renderpearl.api.pipeline.PrimitiveTopology.TRIANGLES,
            DefaultVertexFormat.POSITION_COLOR);
        for (Map.Entry<Long, byte[][]> e : surfaces.entrySet()) {
            BlockPos pos = BlockPos.of(e.getKey());
            byte[][] faces = e.getValue();
            for (int f = 0; f < 6; f++) {
                byte[] bits = faces[f];
                if (bits == null || isEmpty(bits)) continue;
                Direction face = Direction.from3DDataValue(f);
                double ox = face.getStepX() * 0.025;
                double oy = face.getStepY() * 0.025;
                double oz = face.getStepZ() * 0.025;
                int u0 = coord(pos, uAxis(face)), v0 = coord(pos, vAxis(face));
                boolean[] visited = new boolean[res * res];
                for (int lv = 0; lv < res; lv++) {
                    for (int lu = 0; lu < res; lu++) {
                        if (bits[lv * res + lu] == 0 || visited[lv * res + lu]) continue;
                        // 向右扩展最大宽
                        int w = 1;
                        while (lu + w < res && bits[lv * res + lu + w] != 0
                            && !visited[lv * res + lu + w]) w++;
                        // 向下扩展最大高(每行 [lu, lu+w) 全部已画且未访问)
                        int h = 1;
                        outer:
                        while (lv + h < res) {
                            for (int dx = 0; dx < w; dx++) {
                                int idx = (lv + h) * res + lu + dx;
                                if (bits[idx] == 0 || visited[idx]) break outer;
                            }
                            h++;
                        }
                        for (int dy = 0; dy < h; dy++) {
                            for (int dx = 0; dx < w; dx++) {
                                visited[(lv + dy) * res + lu + dx] = true;
                            }
                        }
                        double s = 1.0 / res;
                        double u = u0 + (double) lu / res;
                        double v = v0 + (double) lv / res;
                        double uw = (double) w / res;
                        double vh = (double) h / res;
                        emitQuadRaw(buf, worldOf(pos, face, u, v),
                            worldOf(pos, face, u + uw, v),
                            worldOf(pos, face, u + uw, v + vh),
                            worldOf(pos, face, u, v + vh),
                            ox, oy, oz, 0f, 0f, 0f, 0.65f);
                    }
                }
            }
        }
        var mesh = vcp.build();
        traceBuffer = new AxiomDrawBuffer(AxiomBufferUsage.STATIC_WRITE);
        traceBuffer.upload(mesh);
    }

    /** 悬停辅助:方块边界粗线 + res 细分淡线 + 笔刷高亮(白色,像素痕迹由全局痕迹承担)。 */
    private void rebuildHoverOverlay(AxiomWorldRenderContext ctx, RayCaster.RaycastResult hit) {
        BlockPos pos = hit.blockPos();
        Direction face = hit.direction();
        double[] n = {face.getStepX(), face.getStepY(), face.getStepZ()};
        var vcp = VertexConsumerProvider.shared();
        var buf = vcp.begin(
            com.mojang.renderpearl.api.pipeline.PrimitiveTopology.TRIANGLES,
            DefaultVertexFormat.POSITION_COLOR);
        LineCtx lc = new LineCtx(ctx, buf);
        int u0 = coord(pos, uAxis(face)), v0 = coord(pos, vAxis(face));

        // 方块边界(粗,亮)
        double[][] corners = {
            worldOf(pos, face, u0, v0), worldOf(pos, face, u0 + 1, v0),
            worldOf(pos, face, u0 + 1, v0 + 1), worldOf(pos, face, u0, v0 + 1)
        };
        for (int i = 0; i < 4; i++) {
            emitLine(lc, corners[i], corners[(i + 1) % 4],
                n[0] * 0.02, n[1] * 0.02, n[2] * 0.02, 0.02f, 1f, 1f, 1f, 0.6f);
        }
        // res 细分淡线
        for (int i = 1; i < res; i++) {
            double u = u0 + (double) i / res;
            emitLine(lc, worldOf(pos, face, u, v0), worldOf(pos, face, u, v0 + 1),
                n[0] * 0.02, n[1] * 0.02, n[2] * 0.02, 0.008f, 1f, 1f, 1f, 0.25f);
            double v = v0 + (double) i / res;
            emitLine(lc, worldOf(pos, face, u0, v), worldOf(pos, face, u0 + 1, v),
                n[0] * 0.02, n[1] * 0.02, n[2] * 0.02, 0.008f, 1f, 1f, 1f, 0.25f);
        }
        // 笔刷高亮(悬停像素区域,偏移略大于像素痕迹防 z-fighting)
        Vec3 local = hit.getPositionWithinBlock();
        int[] px = localPixels(pos, face, local);
        int r = (brushSize - 1) / 2;
        double u = u0 + (double) (px[0] - r) / res;
        double v = v0 + (double) (px[1] - r) / res;
        double w = (double) brushSize / res;
        emitQuad(lc, worldOf(pos, face, u, v),
            worldOf(pos, face, u + w, v),
            worldOf(pos, face, u + w, v + w),
            worldOf(pos, face, u, v + w),
            n[0] * 0.03, n[1] * 0.03, n[2] * 0.03, 1f, 1f, 1f, 0.55f);

        var mesh = vcp.build();
        AxiomRenderer.setShaderColour(1, 1, 1, 1);
        // 缓冲对象按槽位复用；注意 Axiom 的 upload 仍会 close 旧 GpuBuffer 再 createBuffer，
        // 复用的只是 AxiomDrawBuffer 对象，不是跨帧复用 GL 缓冲。
        com.theorem.ui.AxiomRenderCompat.drawBuilt(
            com.theorem.ui.AxiomRenderCompat.SLOT_MIMIC_HIGHLIGHT,
            AxiomRenderPipelines.POSITION_COLOR_WITHOUT_WRITE_DEPTH, mesh);
        AxiomRenderer.setShaderColour(1, 1, 1, 1);
    }

    /** 线段 = 细四边形(双面 12 顶点,颜色带 alpha;无剔除依赖;顶点经 mat 变换)。 */
    private static void emitLine(LineCtx lc, double[] a, double[] b,
                                 double ox, double oy, double oz,
                                 float half, float r, float g, float bl, float alpha) {
        double dx = b[0] - a[0], dy = b[1] - a[1], dz = b[2] - a[2];
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1e-6) return;
        double nx, ny, nz;
        double fx = ox, fy = oy, fz = oz;
        double fl = Math.sqrt(fx * fx + fy * fy + fz * fz);
        if (fl > 1e-9) { fx /= fl; fy /= fl; fz /= fl; }
        nx = dy * fz - dz * fy;
        ny = dz * fx - dx * fz;
        nz = dx * fy - dy * fx;
        double nl = Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (nl < 1e-9) return;
        nx = nx / nl * half;
        ny = ny / nl * half;
        nz = nz / nl * half;
        float ax = (float) (a[0] + ox), ay = (float) (a[1] + oy), az = (float) (a[2] + oz);
        float bx = (float) (b[0] + ox), by = (float) (b[1] + oy), bz = (float) (b[2] + oz);
        float axp = ax + (float) nx, ayp = ay + (float) ny, azp = az + (float) nz;
        float axm = ax - (float) nx, aym = ay - (float) ny, azm = az - (float) nz;
        float bxp = bx + (float) nx, byp = by + (float) ny, bzp = bz + (float) nz;
        float bxm = bx - (float) nx, bym = by - (float) ny, bzm = bz - (float) nz;
        VertexConsumer buf = lc.buf;
        Matrix4f mat = lc.mat;
        buf.addVertex(mat, axp, ayp, azp).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, axm, aym, azm).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, bxp, byp, bzp).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, bxp, byp, bzp).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, axm, aym, azm).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, bxm, bym, bzm).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, axp, ayp, azp).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, bxp, byp, bzp).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, axm, aym, azm).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, bxp, byp, bzp).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, bxm, bym, bzm).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, axm, aym, azm).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
    }

    /** 填充四边形(双面 2 三角形;无剔除依赖;顶点经 mat 变换;颜色/法线偏移参数化)。 */
    private static void emitQuad(LineCtx lc, double[] p0, double[] p1,
                                 double[] p2, double[] p3,
                                 double ox, double oy, double oz,
                                 float r, float g, float bl, float alpha) {
        float x0 = (float) (p0[0] + ox), y0 = (float) (p0[1] + oy), z0 = (float) (p0[2] + oz);
        float x1 = (float) (p1[0] + ox), y1 = (float) (p1[1] + oy), z1 = (float) (p1[2] + oz);
        float x2 = (float) (p2[0] + ox), y2 = (float) (p2[1] + oy), z2 = (float) (p2[2] + oz);
        float x3 = (float) (p3[0] + ox), y3 = (float) (p3[1] + oy), z3 = (float) (p3[2] + oz);
        VertexConsumer buf = lc.buf;
        Matrix4f mat = lc.mat;
        buf.addVertex(mat, x0, y0, z0).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, x1, y1, z1).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, x2, y2, z2).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, x0, y0, z0).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, x2, y2, z2).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, x3, y3, z3).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, x0, y0, z0).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, x2, y2, z2).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, x1, y1, z1).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, x0, y0, z0).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, x3, y3, z3).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(mat, x2, y2, z2).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
    }

    /** 填充四边形裸顶点版(世界坐标 + 法线偏移,不含相机变换;渲染时由 AxiomDraw
     *  modelViewMatrix uniform 处理相机平移 —— 顶点缓存路径用)。 */
    private static void emitQuadRaw(VertexConsumer buf, double[] p0, double[] p1,
                                    double[] p2, double[] p3,
                                    double ox, double oy, double oz,
                                    float r, float g, float bl, float alpha) {
        float x0 = (float) (p0[0] + ox), y0 = (float) (p0[1] + oy), z0 = (float) (p0[2] + oz);
        float x1 = (float) (p1[0] + ox), y1 = (float) (p1[1] + oy), z1 = (float) (p1[2] + oz);
        float x2 = (float) (p2[0] + ox), y2 = (float) (p2[1] + oy), z2 = (float) (p2[2] + oz);
        float x3 = (float) (p3[0] + ox), y3 = (float) (p3[1] + oy), z3 = (float) (p3[2] + oz);
        buf.addVertex(x0, y0, z0).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(x1, y1, z1).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(x2, y2, z2).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(x0, y0, z0).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(x2, y2, z2).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(x3, y3, z3).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(x0, y0, z0).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(x2, y2, z2).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(x1, y1, z1).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(x0, y0, z0).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(x3, y3, z3).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
        buf.addVertex(x2, y2, z2).setColor((int)(r*255), (int)(g*255), (int)(bl*255), (int)(alpha*255));
    }

    // ==================== 体素化(Enter / 侧边栏按钮) ====================

    /**
     * 体素化并直接放置到世界:所有**可见图层**按面 OR 合并成一个图案。
     * 普通模式:每面一次 resample(res×res 像素 → 1 格 × layers 层,32×32 子像素采样
     * 自动适配 8/16/32,互补),类型码沿法线正向逐层放置。
     * 突出模式:层 l = 合并图案形态学腐蚀 (l×embossShrink) 次,各层独立匹配单层,
     * 沿法线叠加放置(阶梯浮雕)。
     * 结果进 RegionHelper 历史(可撤销);数据保留,可再次 Enter(覆盖式)。
     * 调用前需已 MimicShapeEngine.refreshCandidates(由 MimicBrush 侧边栏状态驱动)。
     */
    public void voxelizeAndPlace(MimicShapeEngine.VariantState states) {
        ChunkedBlockRegion region = new ChunkedBlockRegion();
        int count = 0;
        // 合并可见图层(按方块面 OR;同面位图逐像素或)—— 与「显示全部」痕迹共用
        Map<Long, byte[][]> merged = mergeVisibleLayers();
        for (Map.Entry<Long, byte[][]> e : merged.entrySet()) {
            BlockPos pos = BlockPos.of(e.getKey());
            byte[][] faces = e.getValue();
            for (int f = 0; f < 6; f++) {
                byte[] bits = faces[f];
                if (bits == null || isEmpty(bits)) continue;
                Direction face = Direction.from3DDataValue(f);
                if (emboss) {
                    // 突出:层 l = 腐蚀(短边×比例×l/(层数-1))次,钳制保证非空,独立匹配单层
                    int d = patternSize(bits);
                    int maxErode = d > 0 ? (d - 1) / 2 : 0;   // 保证剩余≥1px 的最大腐蚀次数
                    for (int l = 0; l < layers; l++) {
                        int shrinkPx = 0;
                        if (l > 0 && d > 0 && layers > 1) {
                            shrinkPx = (int) Math.round(d * (embossShrink / 100.0) * l / (layers - 1));
                            shrinkPx = Math.max(0, Math.min(maxErode, shrinkPx));
                        }
                        byte[] eroded = shrinkPx <= 0 ? bits : erode(bits, shrinkPx);
                        if (isEmpty(eroded)) continue;
                        int type = resampleSingle(eroded);
                        if (type == 0) continue;
                        count += placeBlock(region, pos, face, l, type, states);
                    }
                } else {
                    // 普通:一次 resample layers 层(互补)
                    boolean[][] grid = toGrid(bits);
                    List<int[][]> one = new ArrayList<>();
                    for (int l = 0; l < layers; l++) {
                        one.add(new int[1][1]);
                    }
                    MimicShapeEngine.resample(grid, res, 1, layers, true, true, 0, 0, 0, 0, one);
                    for (int l = 0; l < layers; l++) {
                        int type = one.get(l)[0][0];
                        if (type == 0) continue;
                        count += placeBlock(region, pos, face, l, type, states);
                    }
                }
            }
        }
        if (count == 0) {
            // 区分两种"零结果"：变体基础方块没就绪 vs 真的没有可放置内容。
            // 两者处理方式完全不同（前者去变体匹配里点一次方块，后者要先去画布上画），
            // 所以分别给出不同文案。输出走 IDE 面板，不进聊天栏。
            if (invalidVariantCount > 0) {
                TheoremIDE.addOutput(I18n.get("tool.mimicbrush.invalid_variant", invalidVariantCount));
            } else {
                TheoremIDE.addOutput(I18n.get("tool.mimicbrush.no_paint"));
            }
            invalidVariantCount = 0;
            return;
        }
        RegionHelper.pushBlockRegionChange(region, I18n.get("tool.mimicbrush.shape_applied"));
        TheoremIDE.addOutput(I18n.get("tool.mimicbrush.shape_applied_count", count));
        // 部分失败的也要说：成功提示之外再补一条，避免"看起来放好了其实缺了一块"
        if (invalidVariantCount > 0) {
            TheoremIDE.addOutput(I18n.get("tool.mimicbrush.invalid_variant", invalidVariantCount));
        }
        invalidVariantCount = 0;
    }

    /** 单层图案匹配(1 格 × 1 层),返回类型码(0=空)。 */
    private int resampleSingle(byte[] bits) {
        boolean[][] grid = toGrid(bits);
        List<int[][]> one = new ArrayList<>();
        one.add(new int[1][1]);
        MimicShapeEngine.resample(grid, res, 1, 1, true, true, 0, 0, 0, 0, one);
        return one.get(0)[0][0];
    }

    /** 放置一个方块到面外第 l 层(法线正向偏移 l+1;YZ 面属性旋转),返回放置数。 */
    private int placeBlock(ChunkedBlockRegion region, BlockPos pos, Direction face, int l,
                           int type, MimicShapeEngine.VariantState states) {
        BlockPos bp = pos.offset(face.getUnitVec3i().multiply(l + 1));
        net.minecraft.world.level.block.state.BlockState state = MimicShapeEngine.stateFor(states, type);
        if (state == null) {
            // 该类型码解析不出方块 —— 通常是变体基础方块尚未就绪（familyDefault 依赖
            // Axiom 的方块列表，列表未构建时整条兜底链都返回 null）。
            //
            // 以前这里会继续 region.addBlock(..., null) 并 **返回 1**：方块根本没写进世界，
            // count 却照样增长，于是报告"已放置 N 个方块"而世界毫无变化 —— 对玩家来说
            // 就是"按了回车没反应、也没有任何提示"。这里改为计入失败数并返回 0。
            invalidVariantCount++;
            return 0;
        }
        if (face.getAxis() == Direction.Axis.X) {
            // YZ 面(u=Z):mask 的水平方向语义为 X 系(E/W),面内水平轴为 Z,
            // 属性绕 Y 顺时针 90°(EAST→SOUTH/WEST→NORTH)与形状/显示一致
            // (MC 原版 Rotation,与 Axiom region 旋转内部同源)
            state = state.rotate(net.minecraft.world.level.block.Rotation.CLOCKWISE_90);
        }
        region.addBlock(bp.getX(), bp.getY(), bp.getZ(), state);
        return 1;
    }

    /** 形态学腐蚀(4-邻域):每次收缩 1 像素边缘,passes 次;0 次返回原数组。 */
    private byte[] erode(byte[] bits, int passes) {
        if (passes <= 0) return bits;
        byte[] cur = bits;
        for (int p = 0; p < passes; p++) {
            byte[] next = new byte[res * res];
            for (int y = 0; y < res; y++) {
                for (int x = 0; x < res; x++) {
                    if (cur[y * res + x] == 0) continue;
                    if (y > 0 && cur[(y - 1) * res + x] == 0) continue;
                    if (y < res - 1 && cur[(y + 1) * res + x] == 0) continue;
                    if (x > 0 && cur[y * res + x - 1] == 0) continue;
                    if (x < res - 1 && cur[y * res + x + 1] == 0) continue;
                    next[y * res + x] = 1;
                }
            }
            cur = next;
        }
        return cur;
    }

    /** 图案包围盒短边(非空像素的 u/v 范围最小边;空图案返回 0)。 */
    private int patternSize(byte[] bits) {
        int minU = res, maxU = -1, minV = res, maxV = -1;
        for (int v = 0; v < res; v++) {
            for (int u = 0; u < res; u++) {
                if (bits[v * res + u] != 0) {
                    if (u < minU) minU = u;
                    if (u > maxU) maxU = u;
                    if (v < minV) minV = v;
                    if (v > maxV) maxV = v;
                }
            }
        }
        if (maxU < 0) return 0;
        return Math.min(maxU - minU + 1, maxV - minV + 1);
    }

    /**
     * 位图 → resample 输入网格([lv][lu] → [y][x],**v 轴翻转**)。
     * resample/mask 约定 y=0=画布顶(世界高处),而面局部 v=0=世界低处(法线 X/Z 面),
     * 翻转后顶部像素匹配上半方块(TOP),图案方向与 overlay 显示一致。
     */
    private boolean[][] toGrid(byte[] bits) {
        boolean[][] g = new boolean[res][res];
        for (int y = 0; y < res; y++) {
            for (int x = 0; x < res; x++) {
                g[y][x] = bits[(res - 1 - y) * res + x] != 0;
            }
        }
        return g;
    }
}
