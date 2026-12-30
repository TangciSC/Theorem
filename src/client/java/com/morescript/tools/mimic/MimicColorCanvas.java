package com.morescript.tools.mimic;

import com.moulberry.axiom.RayCaster;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.tools.Tool;
import com.moulberry.axiom.utils.RegionHelper;
import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptIDE;
import com.morescript.tools.shared.ImageImport;
import com.morescript.ui.SdlCompat;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.sdl.SDLMouse;

/**
 * 等色彩转化世界画板:直接在世界上绘制(无锚点/画板概念)。
 * 交互(参考 Axiom ScriptBrushTool/PainterTool):
 * - 按住右键 = 开始绘制(当前色匹配,笔刷大小,多层模式:基础 + 玻璃叠层,
 *   沿命中面法线堆叠,层间 1 格空气间隔)
 * - 渐变模式:按住右键从起点拖动到终点,路径上颜色由 起点色→终点色 线性插值,
 *   每格独立匹配(多层);已绘制格子增量匹配,不重复计算
 * - 松开右键 = 绘制完成,自动应用(RegionHelper.pushBlockRegionChange,可撤销)
 * - Shift+右键 = 擦除命中方块(空气)
 * - 悬停预览 = ChunkedBlockRegion.render 半透明呼吸效果
 * 视角无关:透视(Tool.raycastBlock)/正交(平行射线反投影)均可用。
 */
public final class MimicColorCanvas {

    /** 笔刷大小(方形,格)。 */
    private static int brushSize = 1;
    /** 层数:1=纯基础;2~4=基础 + 玻璃叠层。 */
    private static int layers = 1;
    /** 不使用玻璃:开启时强制纯基础匹配(忽略层数)。 */
    private static boolean noGlass;
    /** 当前颜色 RGB(0-1),面板 colorPicker3 直接写回。 */
    private static final float[] colour = {1f, 1f, 1f};
    // ---- 渐变笔刷 ----
    private static boolean gradientMode;
    private static final float[] gradStart = {1f, 1f, 1f};
    private static final float[] gradEnd = {0f, 0f, 0f};
    private static BlockPos gradFrom;
    private static final java.util.Set<Long> gradPainted = new java.util.HashSet<>();
    // ---- PNG 导入(图章) ----
    private static boolean importMode;
    /** 导入比例(图章尺寸 = 原图 × 比例,默认 1.0 = 原图像素)。 */
    private static float importScale = 1.0f;
    private static int imgW, imgH;
    private static int[] imgPixels;   // 每像素 RGB int,透明 = -1
    private static final java.util.Map<Integer, MimicColorEngine.BlendResult> imgCache = new java.util.HashMap<>();
    private static BlockPos importAnchor;
    /** 按下时锁定的放置面(放置用锁定面,避免拖动中换面导致图像方向突变)。 */
    private static Direction importAnchorFace;
    private static String lastImportedFile;
    /** 待应用区域(右键绘制内容)。 */
    private static final ChunkedBlockRegion pending = new ChunkedBlockRegion();
    /** 悬停笔刷预览(每帧重建)。 */
    private static final ChunkedBlockRegion hover = new ChunkedBlockRegion();
    private static MimicColorEngine.BlendResult lastMatch;
    private static boolean lastMatchDirty = true;
    private static boolean painting;
    // ---- 等色彩 PNG 导入文件列表(从 MimicCanvas 迁移,等形状 2D 画布移除后保留) ----
    private static final java.util.List<String> pngFiles = new java.util.ArrayList<>();
    private static int selectedPng = -1;

    private MimicColorCanvas() {}

    public static java.util.List<String> getPngFiles() { return pngFiles; }

    public static int getSelectedPng() { return selectedPng; }

    public static void setSelectedPng(int i) { selectedPng = i; }


    public static int getBrushSize() { return brushSize; }

    public static void setBrushSize(int s) { brushSize = Math.max(1, Math.min(5, s)); }

    public static int getLayers() { return layers; }

    public static void setLayers(int l) {
        layers = Math.max(1, Math.min(6, l));
        markColourDirty();
        rebuildImportCache();
    }

    /** 不使用玻璃:开启时强制纯基础(忽略层数)。 */
    public static boolean isNoGlass() { return noGlass; }

    public static void setNoGlass(boolean g) {
        noGlass = g;
        markColourDirty();
        rebuildImportCache();
    }

    /** 生效层数:不使用玻璃时为 1(纯基础)。 */
    private static int effectiveLayers() {
        return noGlass ? 1 : layers;
    }

    /** 导入比例(0.1~10.0),变化时若已导入自动重新导入。 */
    public static float getImportScale() { return importScale; }

    public static void setImportScale(float s) {
        importScale = Math.max(0.1f, Math.min(10.0f, s));
        if (importMode && lastImportedFile != null) {
            importPng(lastImportedFile);
        }
    }

    public static float[] getColour() { return colour; }

    public static boolean isGradientMode() { return gradientMode; }

    public static void setGradientMode(boolean g) {
        gradientMode = g;
        markColourDirty();   // 切换模式后匹配缓存按对应颜色刷新
    }

    public static float[] getGradStart() { return gradStart; }

    public static float[] getGradEnd() { return gradEnd; }

    public static boolean isImportMode() { return importMode; }

    public static int getImgWidth() { return imgW; }

    public static int getImgHeight() { return imgH; }

    /**
     * 导入 PNG 图章:解码 → 逐像素(alpha<128=透明)→ 唯一色预匹配缓存。
     * 尺寸 = 原图像素 × 导入比例(默认 1.0 = 原图原始像素,每像素 1 方块);
     * 导入模式开启后,按住右键拖动预览、松开放置整图。
     */
    public static void importPng(String fileName) {
        com.mojang.blaze3d.platform.NativeImage img = ImageImport.load(fileName);
        if (img == null) return;
        try {
            int w = img.getWidth(), h = img.getHeight();
            if (w <= 0 || h <= 0) return;
            lastImportedFile = fileName;
            // 尺寸 = 原图 × 比例(默认 1.0 = 原始像素;最近邻采样)
            double s = importScale;
            int nw = Math.max(1, (int) Math.round(w * s));
            int nh = Math.max(1, (int) Math.round(h * s));
            imgW = nw;
            imgH = nh;
            imgPixels = new int[nw * nh];
            imgCache.clear();
            for (int y = 0; y < nh; y++) {
                int sy = Math.min(h - 1, y * h / nh);
                for (int x = 0; x < nw; x++) {
                    int sx = Math.min(w - 1, x * w / nw);
                    int argb = img.getPixel(sx, sy);
                    int alpha = (argb >>> 24) & 0xFF;
                    if (alpha < 128) {
                        imgPixels[y * nw + x] = -1;
                        continue;
                    }
                    imgPixels[y * nw + x] = argb & 0xFFFFFF;
                }
            }
            rebuildImportCache();
            importMode = true;
            MoreScriptIDE.addOutput(I18n.get("tool.mimicbrush.import_ok", imgW + "x" + imgH));
        } catch (Throwable t) {
            MoreScriptIDE.addOutput(I18n.get("tool.mimicbrush.import_failed", t.getMessage()));
        } finally {
            img.close();
        }
    }

    /** 重建导入唯一色缓存(层数/不使用玻璃变化时;唯一色收集后批量匹配一次填缓存)。 */
    private static void rebuildImportCache() {
        if (!importMode || imgPixels == null) return;
        imgCache.clear();
        java.util.HashSet<Integer> seen = new java.util.HashSet<>();
        java.util.List<Integer> uniq = new java.util.ArrayList<>();
        for (int i = 0; i < imgPixels.length; i++) {
            int rgb = imgPixels[i];
            if (rgb >= 0 && seen.add(rgb)) uniq.add(rgb);
        }
        int[] arr = new int[uniq.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = uniq.get(i);
        MimicColorEngine.BlendResult[] res = MimicColorEngine.matchBatch(arr, effectiveLayers());
        for (int i = 0; i < arr.length; i++) {
            imgCache.put(arr[i], res[i]);
        }
    }

    public static void clearImport() {
        importMode = false;
        imgPixels = null;
        imgCache.clear();
        importAnchor = null;
        importAnchorFace = null;
        clearPending();
    }

    /**
     * 复制导入图片到 Axiom 剪贴板(逻辑与等形状转化一致):
     * 左上对齐原点,图片行 Y 镜像(顶行 = 世界高处),玻璃层沿 Z 堆叠(带空气间隔)。
     */
    public static void copyImageToClipboard() {
        if (!importMode || imgPixels == null) {
            MoreScriptIDE.addOutput(I18n.get("tool.mimicbrush.import_none"));
            return;
        }
        com.moulberry.axiom.render.regions.ChunkedBlockRegion region =
            new com.moulberry.axiom.render.regions.ChunkedBlockRegion();
        int count = 0;
        for (int py = 0; py < imgH; py++) {
            int wy = imgH - 1 - py;
            for (int px = 0; px < imgW; px++) {
                int rgb = imgPixels[py * imgW + px];
                if (rgb < 0) continue;
                MimicColorEngine.BlendResult m = imgCache.get(rgb);
                if (m == null) continue;
                region.addBlock(px, wy, 0, m.base);
                int offset = 1;
                for (int gi = m.glasses.size() - 1; gi >= 0; gi--) {
                    region.addBlock(px, wy, offset + 1, m.glasses.get(gi));
                    offset += 2;
                }
                count++;
            }
        }
        if (count == 0) {
            return;
        }
        com.moulberry.axiom.clipboard.Clipboard.INSTANCE.setClipboard(region,
            new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(),
            java.util.Collections.emptyList(),
            "MimicBrush Image", 0f, true);
        MoreScriptIDE.addOutput(I18n.get("tool.mimicbrush.generated", count));
    }

    public static boolean isPainting() { return painting; }

    /** 当前颜色 → 匹配结果(缓存,颜色/层数变化时经 markColourDirty 刷新;渐变模式逐格匹配不缓存)。 */
    public static MimicColorEngine.BlendResult getCurrentMatch() {
        // 渐变模式显示起点色匹配(仅侧边栏信息;实际逐格匹配由 drawGradient 完成)
        float[] c = gradientMode ? gradStart : colour;
        if (lastMatchDirty || lastMatch == null) {
            lastMatch = MimicColorEngine.match(c[0], c[1], c[2], effectiveLayers());
            lastMatchDirty = false;
        }
        return lastMatch;
    }

    public static void markColourDirty() { lastMatchDirty = true; }

    public static boolean hasPending() { return !pending.isEmpty(); }

    /** 清绘制中状态(保留待应用区域);工具切换时调用,避免切回后松键意外应用半笔。 */
    public static void resetPainting() {
        painting = false;
        gradFrom = null;
        gradPainted.clear();
        importAnchor = null;
        importAnchorFace = null;
    }

    public static void clearPending() {
        pending.clear();
        painting = false;
        gradFrom = null;
        gradPainted.clear();
    }

    // ==================== 每帧渲染挂点(工具 render 调用) ====================

    public static void render(AxiomWorldRenderContext ctx) {
        // 正交激活时用与画面一致的平行射线(OrthoView 自建),否则 Axiom 透视射线
        RayCaster.RaycastResult hit = OrthoView.raycastBlock();
        boolean rmb = isRmbDown();
        boolean shift = Tool.isShiftDown();

        if (importMode && imgPixels != null) {
            renderImport(ctx, hit, rmb, shift);
            return;
        }

        MimicColorEngine.BlendResult match = getCurrentMatch();

        if (rmb && hit != null) {
            painting = true;
            BlockPos pos = hit.blockPos();
            Direction face = hit.direction();
            if (shift) {
                // Shift+右键:擦除命中方块
                pending.addBlock(pos.getX(), pos.getY(), pos.getZ(), Blocks.AIR.defaultBlockState());
            } else if (gradientMode) {
                // 渐变:记录起点(首次按下),路径插值增量绘制
                BlockPos target = pos.offset(face.getUnitVec3i());
                if (gradFrom == null) {
                    gradFrom = target;
                    gradPainted.clear();
                }
                drawGradient(target, face);
            } else if (match != null) {
                // 普通:多层柱体绘制
                BlockPos target = pos.offset(face.getUnitVec3i());
                for (BlockPos p : brushArea(target, face)) {
                    addColumn(p, face, match);
                }
            }
        } else if (!rmb && painting) {
            // 松开右键:绘制完成,自动应用(可撤销)
            painting = false;
            gradFrom = null;
            gradPainted.clear();
            apply();
        }

        // 悬停预览(非绘制时显示)
        hover.clear();
        if (!rmb && hit != null) {
            BlockPos target = hit.blockPos().offset(hit.direction().getUnitVec3i());
            if (gradientMode && gradFrom != null) {
                // 渐变路径预览
                for (BlockPos p : lineOnFace(gradFrom, target, hit.direction())) {
                    hover.addBlock(p.getX(), p.getY(), p.getZ(), Blocks.STONE.defaultBlockState());
                }
            } else {
                BlockState hov = match != null ? match.base : Blocks.STONE.defaultBlockState();
                for (BlockPos p : brushArea(target, hit.direction())) {
                    addColumnPreview(p, hit.direction(), match, hov);
                }
            }
        }

        // 呼吸动画(参考 ScriptBrushTool: sin(nanos/1e6/50/8))
        float t = (float) Math.sin(ctx.nanos() / 1e6 / 50.0 / 8.0);
        if (!hover.isEmpty()) {
            hover.render(ctx, Vec3.ZERO, 0.5f + 0.2f * t, 0.25f - 0.15f * t);
        }
        if (!pending.isEmpty()) {
            pending.render(ctx, Vec3.ZERO, 0.75f + 0.25f * t, 0.3f - 0.2f * t);
        }
    }

    // ==================== PNG 图章(导入模式) ====================

    private static void renderImport(AxiomWorldRenderContext ctx, RayCaster.RaycastResult hit,
                                     boolean rmb, boolean shift) {
        if (rmb && hit != null) {
            painting = true;
            importAnchor = hit.blockPos().offset(hit.direction().getUnitVec3i());
            importAnchorFace = hit.direction();   // 锁定放置面(拖动中换面不影响方向)
            if (shift) {
                pending.addBlock(hit.blockPos().getX(), hit.blockPos().getY(), hit.blockPos().getZ(),
                    Blocks.AIR.defaultBlockState());
            }
        } else if (!rmb && painting) {
            // 松开:在锚点放置整图,自动应用(可撤销);方向用按下时锁定的面
            painting = false;
            if (importAnchor != null && importAnchorFace != null) {
                placeImage(importAnchor, importAnchorFace);
            }
            importAnchor = null;
            importAnchorFace = null;
            apply();
        }

        // 预览:图片抽样跟随鼠标(中心对齐)
        hover.clear();
        if (hit != null && !rmb) {
            BlockPos target = hit.blockPos().offset(hit.direction().getUnitVec3i());
            if (importAnchor == null) importAnchor = target;
            previewImage(importAnchor, hit.direction());
        }

        float t = (float) Math.sin(ctx.nanos() / 1e6 / 50.0 / 8.0);
        if (!hover.isEmpty()) {
            hover.render(ctx, Vec3.ZERO, 0.5f + 0.2f * t, 0.25f - 0.15f * t);
        }
        if (!pending.isEmpty()) {
            pending.render(ctx, Vec3.ZERO, 0.75f + 0.25f * t, 0.3f - 0.2f * t);
        }
    }

    /** 放置整图:中心对齐 anchor,逐像素(跳过透明)用唯一色缓存放置多层柱体。 */
    private static void placeImage(BlockPos center, Direction face) {
        Direction.Axis axis = face.getAxis();
        Direction.Axis u = axis == Direction.Axis.X ? Direction.Axis.Z : Direction.Axis.X;
        Direction.Axis v = axis == Direction.Axis.Y ? Direction.Axis.Z : Direction.Axis.Y;
        BlockPos origin = buildPos(center, u, -imgW / 2, v, -imgH / 2);
        for (int py = 0; py < imgH; py++) {
            for (int px = 0; px < imgW; px++) {
                int rgb = imgPixels[py * imgW + px];
                if (rgb < 0) continue;
                MimicColorEngine.BlendResult m = imgCache.get(rgb);
                if (m == null) continue;
                addColumn(buildPos(origin, u, px, v, py), face, m);
            }
        }
    }

    /** 抽样预览(最多约 32×32 格,避免大图每帧全量重建)。 */
    private static void previewImage(BlockPos center, Direction face) {
        Direction.Axis axis = face.getAxis();
        Direction.Axis u = axis == Direction.Axis.X ? Direction.Axis.Z : Direction.Axis.X;
        Direction.Axis v = axis == Direction.Axis.Y ? Direction.Axis.Z : Direction.Axis.Y;
        BlockPos origin = buildPos(center, u, -imgW / 2, v, -imgH / 2);
        int step = Math.max(1, Math.max(imgW, imgH) / 32);
        for (int py = 0; py < imgH; py += step) {
            for (int px = 0; px < imgW; px += step) {
                int rgb = imgPixels[py * imgW + px];
                if (rgb < 0) continue;
                MimicColorEngine.BlendResult m = imgCache.get(rgb);
                if (m == null) continue;
                addColumnPreview(buildPos(origin, u, px, v, py), face, m, m.base);
            }
        }
    }

    // ==================== 应用(松开右键,可撤销) ====================

    public static void apply() {
        if (pending.isEmpty()) {
            // 这一笔没往世界写任何方块 —— 最常见的触发路径是当前颜色匹配不到方块：
            // render() 里 match == null 时绘制分支根本不写入 pending，于是松手时这里是空的。
            // 以前是静默 return：用户看到的是"右键画了、松手什么都没发生、也没有任何提示"，
            // 无从判断原因（表现为"偶发放置失败"，实际上只是该颜色无匹配方块）。
            MoreScriptIDE.addOutput(I18n.get("tool.mimicbrush.paint_empty"));
            return;
        }
        int count = pending.count();
        RegionHelper.pushBlockRegionChange(pending, I18n.get("tool.mimicbrush.color_applied"));
        pending.clear();
        MoreScriptIDE.addOutput(I18n.get("tool.mimicbrush.color_applied_count", count));
    }

    // ==================== 渐变绘制 ====================

    /**
     * 渐变路径增量绘制:从 gradFrom 到 to 的面上直线,路径上每个格子
     * 按 起点→终点 颜色线性插值,独立匹配(多层)。已绘制的格子跳过(增量)。
     */
    private static void drawGradient(BlockPos to, Direction face) {
        java.util.List<BlockPos> line = lineOnFace(gradFrom, to, face);
        int n = line.size();
        for (int i = 0; i < n; i++) {
            BlockPos p = line.get(i);
            if (!gradPainted.add(p.asLong())) continue;
            float t = n <= 1 ? 0f : (float) i / (n - 1);
            float r = gradStart[0] + (gradEnd[0] - gradStart[0]) * t;
            float g = gradStart[1] + (gradEnd[1] - gradStart[1]) * t;
            float b = gradStart[2] + (gradEnd[2] - gradStart[2]) * t;
            MimicColorEngine.BlendResult m = MimicColorEngine.match(r, g, b, effectiveLayers());
            if (m != null) addColumn(p, face, m);
        }
    }

    /** 面平面上两点间的 Bresenham 直线(格子序列,含两端)。 */
    private static java.util.List<BlockPos> lineOnFace(BlockPos from, BlockPos to, Direction face) {
        java.util.List<BlockPos> out = new java.util.ArrayList<>();
        Direction.Axis axis = face.getAxis();
        Direction.Axis u = axis == Direction.Axis.X ? Direction.Axis.Z : Direction.Axis.X;
        Direction.Axis v = axis == Direction.Axis.Y ? Direction.Axis.Z : Direction.Axis.Y;
        int u1 = coord(from, u), v1 = coord(from, v);
        int u2 = coord(to, u), v2 = coord(to, v);
        int du = Math.abs(u2 - u1), dv = -Math.abs(v2 - v1);
        int su = u1 < u2 ? 1 : -1, sv = v1 < v2 ? 1 : -1;
        int err = du + dv;
        while (true) {
            out.add(buildPos(from, u, u1, v, v1));
            if (u1 == u2 && v1 == v2) break;
            int e2 = 2 * err;
            if (e2 >= dv) { err += dv; u1 += su; }
            if (e2 <= du) { err += du; v1 += sv; }
        }
        return out;
    }

    private static int coord(BlockPos p, Direction.Axis a) {
        return a == Direction.Axis.X ? p.getX() : a == Direction.Axis.Y ? p.getY() : p.getZ();
    }

    private static BlockPos buildPos(BlockPos base, Direction.Axis u, int u1, Direction.Axis v, int v1) {
        int x = u == Direction.Axis.X ? u1 : v == Direction.Axis.X ? v1 : base.getX();
        int y = u == Direction.Axis.Y ? u1 : v == Direction.Axis.Y ? v1 : base.getY();
        int z = u == Direction.Axis.Z ? u1 : v == Direction.Axis.Z ? v1 : base.getZ();
        return new BlockPos(x, y, z);
    }

    // ==================== 辅助 ====================

    /**
     * 多层柱体写入 pending:位置 0 = 基础,其后每层玻璃前隔 1 格空气
     * (防玻璃面互相剔除/纹理融合,同 glasspixel 的 air gap)。
     */
    private static void addColumn(BlockPos basePos, Direction face, MimicColorEngine.BlendResult match) {
        pending.addBlock(basePos.getX(), basePos.getY(), basePos.getZ(), match.base);
        // 玻璃层倒序:权重最小(glasses 末尾)贴 base 最里,权重最大(glasses[0])在最外层
        int offset = 1;
        for (int gi = match.glasses.size() - 1; gi >= 0; gi--) {
            BlockPos gp = basePos.offset(face.getUnitVec3i().multiply(offset + 1));
            pending.addBlock(gp.getX(), gp.getY(), gp.getZ(), match.glasses.get(gi));
            offset += 2;
        }
    }

    /** 悬停预览版(玻璃层无匹配时用基础占位,空气间隔跳过)。 */
    private static void addColumnPreview(BlockPos basePos, Direction face,
                                         MimicColorEngine.BlendResult match, BlockState hov) {
        hover.addBlock(basePos.getX(), basePos.getY(), basePos.getZ(), hov);
        if (match == null) return;
        int offset = 1;
        for (int gi = match.glasses.size() - 1; gi >= 0; gi--) {
            BlockPos gp = basePos.offset(face.getUnitVec3i().multiply(offset + 1));
            hover.addBlock(gp.getX(), gp.getY(), gp.getZ(), match.glasses.get(gi));
            offset += 2;
        }
    }

    /** 面平面上以 center 为中心的 brushSize×brushSize 方块集合(偶数笔刷同样居中)。 */
    private static java.util.List<BlockPos> brushArea(BlockPos center, Direction face) {
        java.util.List<BlockPos> out = new java.util.ArrayList<>();
        Direction.Axis axis = face.getAxis();
        Direction.Axis u = axis == Direction.Axis.X ? Direction.Axis.Z : Direction.Axis.X;
        Direction.Axis v = axis == Direction.Axis.Y ? Direction.Axis.Z : Direction.Axis.Y;
        int r = (brushSize - 1) / 2;
        for (int du = -r; du < -r + brushSize; du++) {
            for (int dv = -r; dv < -r + brushSize; dv++) {
                int x = center.getX() + (u == Direction.Axis.X ? du : v == Direction.Axis.X ? dv : 0);
                int y = center.getY() + (u == Direction.Axis.Y ? du : v == Direction.Axis.Y ? dv : 0);
                int z = center.getZ() + (u == Direction.Axis.Z ? du : v == Direction.Axis.Z ? dv : 0);
                out.add(new BlockPos(x, y, z));
            }
        }
        return out;
    }

    /** SDL 直读右键(26.3 起 GLFW 已移除,不受 ImGui/编辑器键位捕获影响)。 */
    private static boolean isRmbDown() {
        return SdlCompat.isMouseDown(SDLMouse.SDL_BUTTON_RIGHT);
    }
}
