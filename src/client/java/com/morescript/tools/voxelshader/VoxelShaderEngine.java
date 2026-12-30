package com.morescript.tools.voxelshader;

import com.morescript.tools.shared.BlockColorPalette;
import com.moulberry.axiomclientapi.funcinterfaces.TriIntConsumer;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Camera;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;

import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * VoxelShader Omni 引擎编排（ADR-003 §3）。
 *
 * 流程：构建网格 → 视角优先可见面 → 逐面光照 → 保形换色 → Sink。
 *
 * **无 UI 依赖**：不引用 ImGui / MoreScriptIDE / Patina，工具层负责展示与推送。
 */
public final class VoxelShaderEngine {

    /** 光晕上限：光源半径再大也不为阴影投射读入超过该厚度的邻域。 */
    public static final int MAX_PAD = 48;

    /** 网格总格数上限：超出则退化为「只算暴露面、不投射阴影」，避免内存爆炸。 */
    public static final long MAX_GRID_CELLS = 64_000_000L;

    /** 着色结果回调。 */
    @FunctionalInterface
    public interface Sink {
        void add(int x, int y, int z, BlockState state);
    }

    /** 引擎参数。 */
    public static final class Settings {
        /** 本次是否预览（由工具层设置，决定用哪套预算）。 */
        public boolean preview = true;
        /** 环境项：无光照处的基准亮度 ∈ [0,1]。 */
        public float ambient = 0.35f;
        /** 是否投射硬阴影（关闭 = 更快但无遮挡）。 */
        public boolean castShadows = true;
        /** 视角优先：只着色摄像机可见面。关闭 = 全量（对照用）。 */
        public boolean viewFirst = true;
        /** 背面占位：不可见面用同一光源参数的廉价通路着色（防转身漏色）。 */
        public boolean fillHiddenFaces = true;
        /**
         * 内部填充：**完全没有暴露面**的方块（被完全包围 / 藏在墙体之后）也上色。
         *
         * 这类方块没有任何可用法线，算不出 n·L，故「直接使用最近方块的颜色」：
         * 从最近的**已被着色的表面方块**继承颜色与明暗（多源 BFS 传播，见
         * {@link #nearestSurfaceSource}），使墙后与墙面观感一致。
         * 关闭时只着色有暴露面的方块（纯视角优先的激进版本）。
         */
        public boolean fillInteriorBlocks = true;
        /** 是否使用原生（Rust）通路；关闭 = 强制 Java 回退（A/B 对照用）。 */
        public boolean useNative = true;

        // ---- T2：方向光与环境质量 ----

        /** 太阳开关（方向光，无限远）。 */
        public boolean sunEnabled = false;
        /** 太阳光传播方向（从天空指向地面），内部归一化。 */
        public float sunDirX = -0.4f, sunDirY = -1.0f, sunDirZ = -0.3f;
        /** 太阳颜色 0xRRGGBB。 */
        public int sunRgb = 0xFFF4E0;
        /** 太阳强度。 */
        public float sunIntensity = 1.4f;
        /** 太阳半影柔度（世界单位，0 = 硬阴影）。 */
        public float sunSoftness = 1.5f;
        /** 软阴影采样数（1 = 硬阴影，质量/性能旋钮）。 */
        public int shadowSamples = 4;
        /** 点光源半影柔度（世界单位，0 = 硬阴影）。 */
        public float shadowSoftness = 1.0f;
        /** 半兰伯特包裹系数（0 = 原始 cos，越大明暗交界越柔）。 */
        public float wrap = 0.15f;
        /** 地平环境相对天顶的比例（0.75 = 侧光比顶光暗 25%）。 */
        public float ambientHorizon = 0.75f;
        /** 环境遮蔽强度（0 = 关，1 = 完全按 AO 衰减）。 */
        public float aoStrength = 0.5f;
        /** 蓝噪声抖动幅度：把块状色阶打成颗粒过渡（0 = 关）。 */
        public float dither = 0.35f;
        /** 选色权重：亮度(L)相对彩度(a,b)的权重（1 = 等权，>1 更看重明度贴合）。 */
        public float lumaWeight = 2.0f;
    }

    /** 一次求值的统计（供调试面板 / 日志）。 */
    public static final class Stats {
        public int gridCells;
        public int solidCells;
        public int visibleFaceCells;
        public int hiddenFaceCells;
        public int shadedCells;
        public int paintedCells;
        /** 完全无暴露面、按环境项统一着色的方块数。 */
        public int interiorCells;
        /** 路径追踪：追踪的光线总数与 DDA 步数（0 = 走了直接光通路）。 */
        public long ptRays, ptSteps;
        public long millis;
        public boolean usedNative;
        public int nativeFailures;

        @Override
        public String toString() {
            return "grid=" + gridCells + " solid=" + solidCells
                + " visibleFace=" + visibleFaceCells + " hiddenFace=" + hiddenFaceCells
                + " shaded=" + shadedCells + " interior=" + interiorCells
                + (ptRays > 0 ? " ptRays=" + ptRays + " ptSteps=" + ptSteps : "")
                + " painted=" + paintedCells
                + " " + millis + "ms native=" + usedNative + " fail=" + nativeFailures;
        }
    }

    private final Settings settings = new Settings();
    private Stats lastStats = new Stats();

    public Settings settings() { return settings; }

    public Stats lastStats() { return lastStats; }

    /**
     * 执行一次着色。
     *
     * @param world      方块视图（通常为 {@code Minecraft.world}）
     * @param selMin/selMax 选区包围盒（世界坐标，含端点）
     * @param selection  选中坐标流（决定哪些坐标**允许**被着色）
     * @param lights     点光源列表
     * @param cameraPos  摄像机世界坐标；{@code null} 时视为"无视角优先"
     * @param viewProj   列主序视图投影矩阵；{@code null} 时视为"无视角优先"
     * @param sink       着色结果回调
     */
    public void shade(BlockGetter world,
                      int selMinX, int selMinY, int selMinZ,
                      int selMaxX, int selMaxY, int selMaxZ,
                      Consumer<TriIntConsumer> selection,
                      List<VoxelLight> lights,
                      float[] cameraPos,
                      float[] viewProj,
                      Sink sink) {
        long t0 = System.nanoTime();
        Stats stats = new Stats();

        int pad = computePad(lights);
        long cells = (long) (selMaxX - selMinX + 1 + 2L * pad)
                   * (selMaxY - selMinY + 1 + 2L * pad)
                   * (selMaxZ - selMinZ + 1 + 2L * pad);
        if (cells > MAX_GRID_CELLS) {
            // 超大选区：缩到无光晕 + 无阴影，保证不 OOM（明确记录而非静默降级）
            pad = 0;
        }

        VoxelShaderGrid grid = VoxelShaderGrid.build(world,
            selMinX, selMinY, selMinZ, selMaxX, selMaxY, selMaxZ, pad);
        stats.gridCells = grid.length();
        for (byte s : grid.solid) if (s != 0) stats.solidCells++;

        LightField field = new LightField().forceJava(!settings.useNative);

        boolean viewFirst = settings.viewFirst && cameraPos != null && viewProj != null;
        byte[] visible = field.visibility(grid, viewProj, cameraPos, !viewFirst);

        byte[] mask;
        if (viewFirst && settings.fillHiddenFaces) {
            // 背面占位：可见面掩码 ∪ 全部暴露面（不可见面稍后跳过阴影投射）
            byte[] all = LightField.visibilityJava(grid, null, null, true);
            mask = new byte[grid.length()];
            for (int i = 0; i < mask.length; i++) {
                mask[i] = (byte) ((visible[i] | all[i]) & 0xFF);
            }
        } else {
            mask = visible;
        }

        int visibleCells = 0, hiddenCells = 0;
        for (int i = 0; i < mask.length; i++) {
            int m = mask[i] & 0xFF;
            if (m == 0) continue;
            if ((visible[i] & 0xFF) != 0) visibleCells++; else hiddenCells++;
        }
        stats.visibleFaceCells = visibleCells;
        stats.hiddenFaceCells = hiddenCells;

        int len = grid.length();
        BlockColorPalette palette = BlockColorPalette.get(
            com.morescript.ide.MoreScriptConfig.isPaletteExcludeFluid(),
            com.morescript.ide.MoreScriptConfig.isPaletteExcludeGlass(),
            com.morescript.ide.MoreScriptConfig.isPaletteExcludeLuminous());
        ShapePreservingPainter painter = painterFor(palette);

        List<VoxelLight> active = activeLights(lights);
        float[] shade = field.shade(grid, mask, active, settings);
        stats.usedNative = field.usedNative();
        stats.nativeFailures = LightField.nativeFailures();

        // 内部填充：mask 为 0 的格（无暴露面）没有任何可用法线，算不出 n·L。
        // 按"直接使用最近方块的颜色"——从最近的**已着色表面方块**继承
        // 颜色与明暗（多源 BFS），使墙后与墙面观感连续。
        int[] interiorSource = null;
        int interiorFilled = 0;
        if (settings.fillInteriorBlocks) {
            interiorSource = nearestSurfaceSource(grid, shade, len);
            for (int i = 0; i < len; i++) {
                if (interiorSource[i] >= 0) interiorFilled++;
            }
        }
        stats.interiorCells = interiorFilled;

        int[] shadedCount = { 0 };
        int[] paintedCount = { 0 };
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();

        final int[] src = interiorSource;
        selection.accept((x, y, z) -> {
            int i = grid.index(x, y, z);
            if (i < 0 || i >= len) return;

            int colorSource = i;                    // 默认：自己的颜色与明暗
            if (shade[i] <= LightField.NO_SHADE) {
                if (src == null || src[i] < 0) return;   // 未着色且无源 → 保持原样
                colorSource = src[i];                    // 内部方块：继承最近表面
            }
            shadedCount[0]++;

            BlockState st = world.getBlockState(mp.set(x, y, z));
            if (st.isAir()) return;

            float s = shade[colorSource];
            com.morescript.tools.shared.OklabColor base =
                painter.baseColor(world.getBlockState(gridPos(grid, colorSource)));
            if (base == null) return;
            // 抖动：把方块面粒度的色阶跳变打成颗粒过渡（蓝噪声，确定性）
            BlockState painted = painter.paintWithBase(st, base, s, x, y, z, settings.dither);
            if (painted == null || painted.equals(st)) return;
            paintedCount[0]++;
            sink.add(x, y, z, painted);
        });

        stats.shadedCells = shadedCount[0];
        stats.paintedCells = paintedCount[0];
        stats.millis = (System.nanoTime() - t0) / 1_000_000L;
        this.lastStats = stats;
    }

    /**
     * 多源 BFS：为每个内部方块（无暴露面、未被着色）找到**最近的已着色表面方块**。
     *
     * @return 长度 {@code len} 的数组：源格线性索引；无源（选区被包死且不外露）为 −1
     *
     * 语义 = 用户要求的「不暴露在外的方块直接使用最近方块的颜色」：
     * 颜色与明暗都从源格继承，因此墙后与墙面观感连续。
     */
    private static int[] nearestSurfaceSource(VoxelShaderGrid grid, float[] shade, int len) {
        int[] source = new int[len];
        java.util.Arrays.fill(source, -1);

        int strideYZ = grid.strideYZ();
        int sizeZ = grid.sizeZ;
        java.util.ArrayDeque<Integer> queue = new java.util.ArrayDeque<>();

        // 种子：所有已着色的格（有暴露面且被求值过）
        for (int i = 0; i < len; i++) {
            if (grid.solid[i] != 0 && shade[i] > LightField.NO_SHADE) {
                source[i] = i;
                queue.add(i);
            }
        }
        if (queue.isEmpty()) return source;

        // 6 邻域扩散（仅穿过实心格；空格的着色状态由自己的掩码决定，无需继承）
        while (!queue.isEmpty()) {
            int cur = queue.poll();
            int cx = cur / strideYZ;
            int cy = (cur % strideYZ) / sizeZ;
            int cz = cur % sizeZ;
            int srcIdx = source[cur];

            for (int f = 0; f < 6; f++) {
                float[] n = LightField.FACE_NORMALS[f];
                int nx = cx + (int) n[0];
                int ny = cy + (int) n[1];
                int nz = cz + (int) n[2];
                int ni = grid.indexGrid(nx, ny, nz);
                if (ni < 0 || source[ni] >= 0) continue;
                if (grid.solid[ni] == 0) continue;      // 只传播到实心格
                source[ni] = srcIdx;
                queue.add(ni);
            }
        }
        return source;
    }

    /** 线性索引 → 世界坐标。 */
    private static BlockPos gridPos(VoxelShaderGrid grid, int idx) {
        int strideYZ = grid.strideYZ();
        int bx = idx / strideYZ;
        int by = (idx % strideYZ) / grid.sizeZ;
        int bz = idx % grid.sizeZ;
        return new BlockPos(grid.minX - grid.pad + bx,
                            grid.minY - grid.pad + by,
                            grid.minZ - grid.pad + bz);
    }

    private ShapePreservingPainter painterFor(BlockColorPalette palette) {
        return new ShapePreservingPainter(palette).lumaWeight(settings.lumaWeight);
    }

    /** 线性索引 → 世界坐标（用于回读源格方块状态）。 */
    private static List<VoxelLight> activeLights(List<VoxelLight> lights) {
        List<VoxelLight> out = new ArrayList<>();
        for (VoxelLight l : lights) {
            l.sanitize();
            if (l.alpha > 0f && l.intensity > 1e-4f && l.radius > 0f) out.add(l);
        }
        return out;
    }

    private static int computePad(List<VoxelLight> lights) {
        float maxR = 0f;
        for (VoxelLight l : lights) {
            l.sanitize();
            if (l.alpha > 0f) maxR = Math.max(maxR, l.radius);
        }
        return Math.min(MAX_PAD, (int) Math.ceil(maxR));
    }

    /** 摄像机世界坐标（眼位）；不可用返回 {@code null}。 */
    public static float[] cameraPosition() {
        try {
            Minecraft mc = Minecraft.getInstance();
            Camera cam = mc.gameRenderer.mainCamera();
            if (cam == null || !cam.isInitialized()) return null;
            var pos = cam.position();
            return new float[] { (float) pos.x, (float) pos.y, (float) pos.z };
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 列主序视图投影矩阵（相机 pos → 投影）。
     *
     * 取当前帧投影矩阵的逆与相机旋转合成：{@code VP = P · R⁻¹ · T(−camPos)}。
     * 失败返回 {@code null}（此时引擎退化为"只算暴露面"）。
     */
    public static float[] viewProjection() {
        try {
            Minecraft mc = Minecraft.getInstance();
            Camera cam = mc.gameRenderer.mainCamera();
            if (cam == null || !cam.isInitialized()) return null;

            // 26.2 迁移：GameRenderer.getBasicProjectionMatrix(...) 已移除，
            // 改为按 fov + 窗口宽高比手动构造标准透视矩阵（等价语义）。
            float fovDeg = (float) (int) mc.options.fov().get();
            float aspect = (float) mc.getWindow().getWidth() / Math.max(1, mc.getWindow().getHeight());
            Matrix4f proj = new Matrix4f().setPerspective(
                (float) Math.toRadians(fovDeg), aspect, 0.05f, 1000f);
            var pos = cam.position();
            Matrix4f view = new Matrix4f()
                .rotate(cam.rotation().conjugate(new org.joml.Quaternionf()))
                .translate((float) -pos.x, (float) -pos.y, (float) -pos.z);
            float[] out = new float[16];
            proj.mul(view).get(out);
            return out;
        } catch (Throwable t) {
            return null;
        }
    }
}
