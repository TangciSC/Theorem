package com.theorem.fluid;

import com.theorem.ffm.FfmStatus;
import com.theorem.physics.PhysicsBinding;
import com.theorem.physics.PhysicsWorld;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * 流体模拟场景（Rust {@code fluid_gpu} wgpu FLIP 求解器的 Java 封装）。
 *
 * <p>域与流分开定义：域是仿真网格范围（世界坐标轴对齐长方体，默认 16×12×12 方块），
 * 流是域内独立的矩形流体区域（{@link FlowRegion}，相对域最小角的本地坐标/尺寸），可单独
 * 调整而不随域尺寸缩放。每帧由调用方 {@link #advance(Level)} 推进（固定 1/60 s，内部子步由参数控制），
 * 一次 FFI 调用完成模拟 + 粒子回读：{@code packed = [pos(3n), vel(3n), foam(n)]}。
 *
 * <p>世界障碍只在创建时查询一次（{@code PhysicsWorld.collectBoxes}，合成一个覆盖域的刚体
 * AABB）；世界方块改变后需重新创建场景（工具页提供“重置”）。预设：
 * <ul>
 *   <li>{@link Preset#POOL}：围绕流区域生成石砌水池（池底+四壁）+ 流中心上方 2.4m 落水块（视觉演示，可不含世界方块）；</li>
 *   <li>{@link Preset#DROP}：直接把流区域作为下落水块（通常配合世界方块）；</li>
 *   <li>{@link Preset#DAM}：直接把流区域作为溃坝水柱（通常配合世界方块）。</li>
 * </ul>
 * 粒子数量不再单独设上限，由域网格、流区域尺寸与格子尺寸决定；构造/分配失败会报错。
 *
 * <p>线程/生命周期：仅在客户端渲染线程调用；{@link #dispose()} 幂等；所有 FFI 失败转为
 * {@link #getLastError()} 并使场景停止推进（与 ClothScene 相同的“失败不继续”语义）。
 */
public final class FluidScene {
    public enum Preset { POOL, DROP, DAM }

    /**
     * 流区域（本地坐标，域最小角为原点）：偏移 (minX,minY,minZ) 与尺寸 (width,height,depth)。
     * 域尺寸变化不会自动改写已定义的流区域；由调用方 UI 显式维护。
     */
    public record FlowRegion(float minX, float minY, float minZ,
                             float width, float height, float depth) {
        public float maxX() { return minX + width; }
        public float maxY() { return minY + height; }
        public float maxZ() { return minZ + depth; }
    }

    /** 固定模拟步长。 */
    public static final float FIXED_STEP_SECONDS = 1.0f / 60.0f;
    public static final int MAX_STEPS_PER_FRAME = 2;
    /** 回放只读帧快照，低帧率时允许一帧追赶更多固定步以保持近似 60Hz 墙钟速度。 */
    private static final int MAX_PLAYBACK_STEPS_PER_FRAME = 16;
    public static final double MAX_FRAME_SECONDS = 0.1;
    /** 每帧最多回读的水花/飞沫粒子数（需与 Rust fluid_gpu::SPRAY_OUT_CAPACITY 保持一致）。 */
    public static final int SPRAY_CAPACITY = 4096;

    public final int nx, ny, nz;
    public final float cellSize;
    public final float[] extents;
    public final double originX, originY, originZ;
    public final Preset preset;
    public final boolean useWorldBoxes;
    /** 独立定义的流体初始区域（域本地坐标）。 */
    public final FlowRegion flow;
    public final int particleCount;
    /** 预设自带的场景盒数量（POOL=5：池底+四壁；DROP/DAM=0）。用于渲染器只绘制预设几何，
     *  不重复绘制世界方块（世界地形仍由原版渲染）。 */
    public final int builtinBoxCount;

    private final float[] boxes;
    private final float[] params = new float[FluidBinding.PARAM_FLOATS];
    /** 完整 7n 回读缓冲；按需分配，纯渲染路径不会为它保留内存。 */
    private float[] packed;
    /** 紧凑渲染回读：[x,y,z,foam] × n（4n 个 f32），只含渲染所需字段。 */
    private final float[] renderPacked;
    /** 水花/飞沫粒子：[x,y,z,size] × sprayCount，容量 SPRAY_CAPACITY*4。 */
    private final float[] sprayPacked;
    private int sprayCount = 0;
    private boolean renderValid = false;
    private long handle;
    private String lastError;
    private boolean paused;
    private long lastNanos = -1L;
    private double accumulator = 0.0;
    private float gravity = 9.81f;
    private float windX = 0f, windY = 0f, windZ = 0f;
    private float viscosity = 0f;
    private float flipRatio = 0.97f;
    private int pressureIterations = 32;
    private float sorOmega = 1.7f;
    private float densityCorrection = 0.25f;
    private float maxSpeed = 20f;
    private int substeps = 2;
    private float foamThreshold = 3.5f;
    private float foamGain = 0.10f;
    private float foamDecay = 0.90f;
    private float wallMarginH = 0.04f;

    // ---- 烘焙（逐帧快照）与回放 ----
    public enum BakeState { OFF, RECORDING, PLAYING }
    private static final class BakedFrame {
        final float[] render;
        final float[] spray;
        BakedFrame(float[] render, float[] spray) { this.render = render; this.spray = spray; }
        long bytes() { return ((long) render.length + spray.length) * Float.BYTES; }
    }
    private final ArrayList<BakedFrame> bakedFrames = new ArrayList<>();
    private BakeState bakeState = BakeState.OFF;
    private int bakeTargetFrames = 0;
    private int playbackFrame = 0;
    private double playbackAccumulator = 0.0;
    private long bakeMemoryBytes = 0L;
    private String bakeError;

    /**
     * 兼容构造器：流区域取当前预设/域对应的默认布局（与 v21 行为一致）。
     * 新 UI 应使用带显式 {@link FlowRegion} 的构造器分别定义域与流。
     */
    public FluidScene(Level level, double centerX, double centerY, double centerZ,
                      float widthBlocks, float heightBlocks, float depthBlocks,
                      float cellSize, Preset preset, boolean useWorldBoxes) {
        this(level, centerX, centerY, centerZ, widthBlocks, heightBlocks, depthBlocks,
            cellSize, preset, useWorldBoxes,
            defaultFlowRegion(preset, widthBlocks, heightBlocks, depthBlocks, cellSize));
    }

    public FluidScene(Level level, double centerX, double centerY, double centerZ,
                      float widthBlocks, float heightBlocks, float depthBlocks,
                      float cellSize, Preset preset, boolean useWorldBoxes, FlowRegion flow) {
        if (!FluidBinding.isAvailable()) {
            throw new IllegalStateException("fluid native entry points are not available");
        }
        if (!(widthBlocks > 0f && heightBlocks > 0f && depthBlocks > 0f)
            || !(cellSize > 0f && Float.isFinite(cellSize))
            || !Float.isFinite(widthBlocks) || !Float.isFinite(heightBlocks) || !Float.isFinite(depthBlocks)) {
            throw new IllegalArgumentException("invalid fluid domain/resolution");
        }
        this.cellSize = cellSize;
        this.nx = gridDimension(widthBlocks, cellSize);
        this.ny = gridDimension(heightBlocks, cellSize);
        this.nz = gridDimension(depthBlocks, cellSize);
        if (this.nx < 0 || this.ny < 0 || this.nz < 0) {
            throw new IllegalArgumentException("fluid grid dimension is outside representable range");
        }
        if (gridCells(nx, ny, nz) < 0L) {
            throw new IllegalArgumentException("fluid grid cell count overflow");
        }
        long nodes = gridNodes(nx, ny, nz);
        if (nodes < 0L || nodes > 0xFFFF_FFFFL) {
            throw new IllegalArgumentException("fluid grid node count exceeds the 32-bit index range");
        }
        this.extents = new float[]{nx * cellSize, ny * cellSize, nz * cellSize};
        this.originX = centerX - extents[0] * 0.5;
        this.originY = centerY - extents[1] * 0.5;
        this.originZ = centerZ - extents[2] * 0.5;
        this.preset = preset == null ? Preset.POOL : preset;
        this.useWorldBoxes = useWorldBoxes;
        if (!flowFitsDomain(this.preset, extents, flow)) {
            throw new IllegalArgumentException("fluid flow region is invalid or outside the domain"
                + (this.preset == Preset.POOL ? " (POOL flow bottom must be at least 0.1 m above the domain bottom)" : ""));
        }
        this.flow = flow;

        float h = cellSize;
        FloatList pos = new FloatList();
        FloatList boxList = new FloatList();
        switch (this.preset) {
            case POOL -> {
                seedBox(pos, flow.minX(), flow.minY(), flow.minZ(),
                    flow.maxX(), flow.maxY(), flow.maxZ(), h, 0.08f, 0x9001);
                addPoolBoxes(boxList, extents, flow);
                addPoolDrop(pos, extents, flow, h);
            }
            case DROP -> {
                seedBox(pos, flow.minX(), flow.minY(), flow.minZ(),
                    flow.maxX(), flow.maxY(), flow.maxZ(), h, 0.10f, 0xD20F);
            }
            case DAM -> {
                seedBox(pos, flow.minX(), flow.minY(), flow.minZ(),
                    flow.maxX(), flow.maxY(), flow.maxZ(), h, 0.10f, 0xDA3B);
            }
        }
        int builtinBoxes = boxList.size() / 6;
        if (useWorldBoxes && level != null) {
            float[] world = collectWorldBoxes(level, originX, originY, originZ, extents);
            for (float v : world) boxList.add(v);
        }
        this.builtinBoxCount = builtinBoxes;
        if (pos.isEmpty()) {
            throw new IllegalArgumentException("fluid flow region produced no particles");
        }
        this.particleCount = pos.size() / 3;
        long renderLen = (long) particleCount * 4L;
        if (renderLen > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("fluid particle count exceeds Java render buffer capacity");
        }
        float[] initialPositions = pos.toArray();
        this.boxes = boxList.toArray();
        this.packed = null;
        this.renderPacked = new float[(int) renderLen];
        for (int i = 0; i < particleCount; i++) {
            renderPacked[i * 4] = initialPositions[i * 3];
            renderPacked[i * 4 + 1] = initialPositions[i * 3 + 1];
            renderPacked[i * 4 + 2] = initialPositions[i * 3 + 2];
            renderPacked[i * 4 + 3] = 0f;
        }
        this.sprayPacked = new float[SPRAY_CAPACITY * 4];
        this.renderValid = true;
        writeParams();
        this.handle = FluidBinding.create(nx, ny, nz, cellSize, initialPositions, boxes, params, 1);
        if (this.handle == 0L) {
            throw new IllegalStateException("fluid GPU session create failed (backend unavailable or allocation failed)");
        }
        System.out.println("[fluid] scene created: preset=" + this.preset + " grid=" + nx + "x" + ny + "x" + nz
            + " particles=" + particleCount + " boxes=" + (boxes.length / 6)
            + " builtinBoxes=" + this.builtinBoxCount
            + " flow=" + flow.width() + "x" + flow.height() + "x" + flow.depth()
            + "@" + flow.minX() + "," + flow.minY() + "," + flow.minZ()
            + " extents=" + extents[0] + "x" + extents[1] + "x" + extents[2]);
    }

    /** 网格轴取整（最少 8 格；不再设最大单元数）。返回 -1 表示参数不可表示（非正/NaN/超出 int）。 */
    public static int gridDimension(float blocks, float cellSize) {
        if (!(blocks > 0f && cellSize > 0f) || !Float.isFinite(blocks) || !Float.isFinite(cellSize)) return -1;
        float q = blocks / cellSize;
        if (!Float.isFinite(q) || q > (float) (Integer.MAX_VALUE - 1)) return -1;
        return Math.max(8, Math.round(q));
    }

    /** 网格单元数；long 溢出返回 -1。 */
    public static long gridCells(int nx, int ny, int nz) {
        if (nx <= 0 || ny <= 0 || nz <= 0) return -1L;
        try {
            return Math.multiplyExact(Math.multiplyExact((long) nx, (long) ny), (long) nz);
        } catch (ArithmeticException e) {
            return -1L;
        }
    }

    /** 网格节点数（nx+1)(ny+1)(nz+1)；long 溢出返回 -1。 */
    public static long gridNodes(int nx, int ny, int nz) {
        if (nx <= 0 || ny <= 0 || nz <= 0) return -1L;
        try {
            return Math.multiplyExact(Math.multiplyExact((long) nx + 1L, (long) ny + 1L), (long) nz + 1L);
        } catch (ArithmeticException e) {
            return -1L;
        }
    }

    /**
     * 当前域/预设对应的默认流区域（仅用于预设切换、旧构造器与旧 NBT 缺键兼容）。
     * 域与流仍是两个独立定义；显式流区域建立后，修改域不会自动改写它。
     */
    public static FlowRegion defaultFlowRegion(Preset preset, float widthBlocks, float heightBlocks,
                                               float depthBlocks, float cellSize) {
        Preset p = preset == null ? Preset.POOL : preset;
        int nx = gridDimension(widthBlocks, cellSize);
        int ny = gridDimension(heightBlocks, cellSize);
        int nz = gridDimension(depthBlocks, cellSize);
        if (nx < 0 || ny < 0 || nz < 0) {
            throw new IllegalArgumentException("invalid fluid domain/resolution");
        }
        float ex = nx * cellSize, ey = ny * cellSize, ez = nz * cellSize;
        float sx = ex / 16f, sz = ez / 12f;
        return switch (p) {
            case POOL -> {
                float floorBottom = cellSize;
                float floorTop = Math.max(floorBottom + Math.max(cellSize, 0.2f), 0.55f);
                float wallTop = Math.max(floorTop + 1.0f, 1.55f);
                float waterTop = Math.min(wallTop - 0.15f, floorTop + 0.85f);
                float waterBottom = floorTop + 0.05f;
                float x0 = 1.6f * sx, x1 = 14.4f * sx;
                float z0 = 1.6f * sz, z1 = 10.4f * sz;
                yield new FlowRegion(x0, waterBottom, z0, x1 - x0, waterTop - waterBottom, z1 - z0);
            }
            case DROP -> {
                float x0 = ex * 0.30f, x1 = ex * 0.70f;
                float y0 = ey * 0.42f, y1 = ey * 0.86f;
                float z0 = ez * 0.30f, z1 = ez * 0.70f;
                yield new FlowRegion(x0, y0, z0, x1 - x0, y1 - y0, z1 - z0);
            }
            case DAM -> {
                float margin = cellSize * 1.5f;
                float x0 = margin, x1 = ex * 0.42f;
                float y0 = margin, y1 = ey * 0.82f;
                float z0 = margin, z1 = ez - margin;
                yield new FlowRegion(x0, y0, z0, x1 - x0, y1 - y0, z1 - z0);
            }
        };
    }

    /** 流区域是否完全位于域内；POOL 还要求流底距域底至少 0.1m 以容纳石池底板。 */
    public static boolean flowFitsDomain(Preset preset, float[] extents, FlowRegion flow) {
        if (extents == null || extents.length < 3 || flow == null) return false;
        if (!(Float.isFinite(flow.minX()) && Float.isFinite(flow.minY()) && Float.isFinite(flow.minZ())
            && Float.isFinite(flow.width()) && Float.isFinite(flow.height()) && Float.isFinite(flow.depth()))) {
            return false;
        }
        if (!(flow.width() > 0f && flow.height() > 0f && flow.depth() > 0f)) return false;
        if (!(Float.isFinite(extents[0]) && Float.isFinite(extents[1]) && Float.isFinite(extents[2])
            && extents[0] > 0f && extents[1] > 0f && extents[2] > 0f)) {
            return false;
        }
        final float eps = 1.0e-4f;
        if (flow.minX() < -eps || flow.minY() < -eps || flow.minZ() < -eps) return false;
        if (flow.maxX() > extents[0] + eps || flow.maxY() > extents[1] + eps
            || flow.maxZ() > extents[2] + eps) {
            return false;
        }
        Preset p = preset == null ? Preset.POOL : preset;
        return p != Preset.POOL || flow.minY() >= 0.1f - eps;
    }

    /**
     * 围绕流区域生成石池：底板 + 四壁，池壁/底板自适应域边界（贴域边时对应侧不生成壁）。
     * 第 0 个盒子始终是池底，满足渲染器“box #0 +Y 为湿石池底”的约定。
     */
    private static void addPoolBoxes(FloatList out, float[] ext, FlowRegion flow) {
        float floorBottom = Math.max(0f, flow.minY() - 0.4f);
        float floorTop = flow.minY() - 0.05f;
        float floorX0 = Math.max(0f, flow.minX() - 0.1f);
        float floorX1 = Math.min(ext[0], flow.maxX() + 0.1f);
        float floorZ0 = Math.max(0f, flow.minZ() - 0.1f);
        float floorZ1 = Math.min(ext[2], flow.maxZ() + 0.1f);
        float outerX0 = Math.max(0f, flow.minX() - 0.6f);
        float outerX1 = Math.min(ext[0], flow.maxX() + 0.6f);
        float outerZ0 = Math.max(0f, flow.minZ() - 0.6f);
        float outerZ1 = Math.min(ext[2], flow.maxZ() + 0.6f);
        float wallTop = Math.min(ext[1], flow.maxY() + 0.15f);
        addBoxIfValid(out, floorX0, floorBottom, floorZ0, floorX1, floorTop, floorZ1);
        addBoxIfValid(out, outerX0, floorBottom, outerZ0, floorX0, wallTop, outerZ1);
        addBoxIfValid(out, floorX1, floorBottom, outerZ0, outerX1, wallTop, outerZ1);
        addBoxIfValid(out, outerX0, floorBottom, outerZ0, outerX1, wallTop, floorZ0);
        addBoxIfValid(out, outerX0, floorBottom, floorZ1, outerX1, wallTop, outerZ1);
    }

    /** POOL 的额外演示水块：居中于流区域上方 2.4m；域内放不下时跳过（不影响流与石池）。 */
    private static void addPoolDrop(FloatList pos, float[] ext, FlowRegion flow, float h) {
        float wallTop = Math.min(ext[1], flow.maxY() + 0.15f);
        float dropBlock = 2.4f;
        float dropBottom = Math.max(flow.maxY() + 1.8f, wallTop + 0.8f);
        float dropTop = dropBottom + dropBlock;
        float dropLimit = ext[1] - h * 1.5f - 0.1f;
        if (dropTop > dropLimit) {
            dropTop = dropLimit;
            dropBottom = dropTop - dropBlock;
        }
        if (!(dropBottom > wallTop + 0.3f && dropTop > wallTop + 0.8f
            && dropTop <= dropLimit + 1.0e-4f)) {
            return;
        }
        float cx = (flow.minX() + flow.maxX()) * 0.5f;
        float cz = (flow.minZ() + flow.maxZ()) * 0.5f;
        float half = dropBlock * 0.5f;
        if (cx - half < -1.0e-4f || cx + half > ext[0] + 1.0e-4f
            || cz - half < -1.0e-4f || cz + half > ext[2] + 1.0e-4f) {
            return;
        }
        seedBox(pos, cx - half, dropBottom, cz - half,
            cx + half, dropTop, cz + half, h, 0.10f, 0x9002);
    }

    private static void addBoxIfValid(FloatList out, float x0, float y0, float z0,
                                      float x1, float y1, float z1) {
        if (x1 > x0 + 1.0e-4f && y1 > y0 + 1.0e-4f && z1 > z0 + 1.0e-4f) {
            addBox(out, x0, y0, z0, x1, y1, z1);
        }
    }

    private static void addBox(FloatList out, float x0, float y0, float z0, float x1, float y1, float z1) {
        out.add(x0); out.add(y0); out.add(z0);
        out.add(x1); out.add(y1); out.add(z1);
    }

    /** 确定性 LCG 抖动网格 seeding（与 Rust fluid_gpu::seed_box 语义一致，用于探针对照）。 */
    static void seedBox(FloatList out, float minX, float minY, float minZ,
                        float maxX, float maxY, float maxZ, float spacing, float jitter, int seed) {
        int state = seed * 747796405 + (int) 2891336453L;
        // 使用与 v21 相同的 float 除法取整，保持默认场景粒子数/位置不变；仅在索引/数组不可表示时报错。
        float fx = (maxX - minX) / spacing, fy = (maxY - minY) / spacing, fz = (maxZ - minZ) / spacing;
        if (!Float.isFinite(fx) || !Float.isFinite(fy) || !Float.isFinite(fz)
            || fx > Integer.MAX_VALUE || fy > Integer.MAX_VALUE || fz > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("fluid seed region exceeds Java array index range");
        }
        int nx = Math.max(0, (int) Math.floor(fx));
        int ny = Math.max(0, (int) Math.floor(fy));
        int nz = Math.max(0, (int) Math.floor(fz));
        try {
            long total = Math.multiplyExact(Math.multiplyExact((long) nx, (long) ny), (long) nz);
            if (total > Integer.MAX_VALUE / 3L) {
                throw new IllegalArgumentException("fluid seed region exceeds Java array capacity (" + total + " particles)");
            }
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("fluid seed region exceeds Java array index range");
        }
        for (int i = 0; i < nx; i++) {
            for (int j = 0; j < ny; j++) {
                for (int k = 0; k < nz; k++) {
                    state = state * 1664525 + 1013904223;
                    float jx = (((state >> 8) & 0x00FFFFFF) / 16777216f - 0.5f) * 2f * jitter * spacing;
                    state = state * 1664525 + 1013904223;
                    float jy = (((state >> 8) & 0x00FFFFFF) / 16777216f - 0.5f) * 2f * jitter * spacing;
                    state = state * 1664525 + 1013904223;
                    float jz = (((state >> 8) & 0x00FFFFFF) / 16777216f - 0.5f) * 2f * jitter * spacing;
                    out.add(minX + (i + 0.5f) * spacing + jx);
                    out.add(minY + (j + 0.5f) * spacing + jy);
                    out.add(minZ + (k + 0.5f) * spacing + jz);
                }
            }
        }
    }

    /** 原始 float 增长缓冲，避免大场景播种时 ArrayList<Float> 的装箱开销。 */
    static final class FloatList {
        private float[] data;
        private int size;

        FloatList() { this(1024); }
        FloatList(int initialCapacity) { data = new float[Math.max(16, initialCapacity)]; }

        void add(float v) {
            if (size == data.length) {
                if (data.length >= Integer.MAX_VALUE - 8) {
                    throw new IllegalArgumentException("fluid buffer exceeds Java array capacity");
                }
                data = Arrays.copyOf(data, Math.max(16, data.length * 2));
            }
            data[size++] = v;
        }

        int size() { return size; }
        boolean isEmpty() { return size == 0; }
        float[] toArray() { return Arrays.copyOf(data, size); }
    }

    private static float[] collectWorldBoxes(Level level, double ox, double oy, double oz, float[] ext) {
        float[] s = new float[PhysicsBinding.BODY_STRIDE];
        s[0] = (float) (ox + ext[0] * 0.5);
        s[1] = (float) (oy + ext[1] * 0.5);
        s[2] = (float) (oz + ext[2] * 0.5);
        s[6] = 1.0f;
        s[7] = ext[0] * 0.5f;
        s[8] = ext[1] * 0.5f;
        s[9] = ext[2] * 0.5f;
        s[16] = 1.0f;
        s[24] = 0.0f; // 动态（解析域 AABB，不跳过世界方块查询）
        float[] world = PhysicsWorld.collectBoxes(level, s, 0.0, null, 0.0);
        if (world.length == 0) return new float[0];
        float[] local = new float[world.length];
        for (int i = 0; i + 5 < world.length; i += 6) {
            local[i] = (float) (world[i] - ox);
            local[i + 1] = (float) (world[i + 1] - oy);
            local[i + 2] = (float) (world[i + 2] - oz);
            local[i + 3] = (float) (world[i + 3] - ox);
            local[i + 4] = (float) (world[i + 4] - oy);
            local[i + 5] = (float) (world[i + 5] - oz);
        }
        return local;
    }

    private void writeParams() {
        // 重力约定：configure 接收正的重力大小，求解器使用向下 (0, -g, 0)。
        params[0] = 0f;
        params[1] = -Math.abs(gravity);
        params[2] = 0f;
        params[3] = windX;
        params[4] = windY;
        params[5] = windZ;
        params[6] = viscosity;
        params[7] = flipRatio;
        params[8] = pressureIterations;
        params[9] = sorOmega;
        params[10] = 1.0f;
        params[11] = densityCorrection;
        params[12] = maxSpeed;
        params[13] = substeps;
        params[14] = foamThreshold;
        params[15] = foamGain;
        params[16] = foamDecay;
        params[17] = wallMarginH;
    }

    /** 更新可实时修改的动力学/求解参数（不会重建会话）。UI 每帧调用亦安全。 */
    public void configure(float gravity, float windX, float windY, float windZ, float viscosity,
                          float flipRatio, int pressureIterations, float sorOmega,
                          float densityCorrection, float maxSpeed, int substeps,
                          float foamThreshold, float foamGain, float foamDecay) {
        this.gravity = finiteClamp(gravity, 0f, 100f, 9.81f);
        this.windX = finiteClamp(windX, -50f, 50f, 0f);
        this.windY = finiteClamp(windY, -50f, 50f, 0f);
        this.windZ = finiteClamp(windZ, -50f, 50f, 0f);
        this.viscosity = finiteClamp(viscosity, 0f, 10f, 0f);
        this.flipRatio = finiteClamp(flipRatio, 0f, 1f, 0.97f);
        this.pressureIterations = Math.max(0, Math.min(200, pressureIterations));
        this.sorOmega = finiteClamp(sorOmega, 0.5f, 1.95f, 1.7f);
        this.densityCorrection = finiteClamp(densityCorrection, 0f, 2f, 0.25f);
        this.maxSpeed = finiteClamp(maxSpeed, 1f, 60f, 20f);
        this.substeps = Math.max(1, Math.min(4, substeps));
        this.foamThreshold = finiteClamp(foamThreshold, 0f, 50f, 3.5f);
        this.foamGain = finiteClamp(foamGain, 0f, 5f, 0.10f);
        this.foamDecay = finiteClamp(foamDecay, 0f, 1f, 0.90f);
        writeParams();
        if (handle != 0L) FluidBinding.updateParams(handle, params);
    }

    private static float finiteClamp(float v, float lo, float hi, float def) {
        if (!Float.isFinite(v)) return def;
        return Math.max(lo, Math.min(hi, v));
    }

    public void setPaused(boolean paused) {
        this.paused = paused;
        if (paused) lastNanos = -1L;
    }

    public boolean isPaused() {
        return paused;
    }

    public boolean isFailed() {
        return lastError != null;
    }

    public String getLastError() {
        return lastError;
    }

    private float[] ensurePacked() {
        if (packed == null) {
            long len = (long) particleCount * 7L;
            if (len > Integer.MAX_VALUE) {
                throw new IllegalStateException("fluid full readback needs " + len
                    + " floats, exceeding the Java array limit");
            }
            packed = new float[(int) len];
        }
        return packed;
    }

    /** 原始 7n 回读缓冲：[pos(3n), vel(3n), foam(n)]（本地坐标）。 */
    public float[] getPacked() {
        return ensurePacked();
    }

    /** 紧凑渲染回读：[x,y,z,foam] × n（4n 个 f32）。由 {@link #advanceRender} 更新。 */
    public float[] getRenderPacked() {
        return renderPacked;
    }

    /** 当前帧水花/飞沫粒子：[x,y,z,size] × {@link #getSprayCount()}（本地坐标，size 为世界半径）。 */
    public float[] getSprayPacked() {
        return sprayPacked;
    }

    public int getSprayCount() {
        return sprayCount;
    }

    /** 渲染回读缓冲是否已初始化（构造后初值为初始粒子位置）。 */
    public boolean hasRenderData() {
        return renderValid;
    }

    public int getParticleCount() {
        return particleCount;
    }

    public float[] getBoxes() {
        return boxes;
    }

    /** 固定步推进一次并回读（探针/确定性测试用；正常游戏用 {@link #advance(Level)}）。 */
    public boolean stepOnce(float dt) {
        if (handle == 0L || lastError != null) return false;
        float[] out = ensurePacked();
        int r = FluidBinding.advance(handle, dt, out);
        if (r != particleCount) {
            String msg = FluidBinding.lastError(handle);
            lastError = "fluid advance failed (" + (msg.isEmpty() ? (r + " / " + FfmStatus.describe(r)) : msg) + ")";
            dispose();
            return false;
        }
        return true;
    }

    /**
     * 渲染用固定步推进：优先走紧凑 FFI（4n pos+foam + 水花粒子），旧 DLL 缺少新符号时
     * 自动回退到 {@link #stepOnce} 并把 7n 回读转换到紧凑缓冲，保证兼容。
     */
    public boolean stepRenderOnce(float dt) {
        if (handle == 0L || lastError != null) return false;
        if (bakeState == BakeState.PLAYING) {
            advancePlaybackOne();
            return true;
        }
        if (FluidBinding.isRenderPathAvailable()) {
            int r = FluidBinding.advanceRender(handle, dt, renderPacked);
            if (r != particleCount) {
                String msg = FluidBinding.lastError(handle);
                lastError = "fluid advance failed (" + (msg.isEmpty() ? (r + " / " + FfmStatus.describe(r)) : msg) + ")";
                dispose();
                return false;
            }
            int m = FluidBinding.readSpray(handle, sprayPacked);
            sprayCount = Math.max(0, Math.min(SPRAY_CAPACITY, m));
            renderValid = true;
        } else {
            if (!stepOnce(dt)) return false;
            float[] full = ensurePacked();
            int foamBase = particleCount * 6;
            for (int i = 0; i < particleCount; i++) {
                renderPacked[i * 4] = full[i * 3];
                renderPacked[i * 4 + 1] = full[i * 3 + 1];
                renderPacked[i * 4 + 2] = full[i * 3 + 2];
                renderPacked[i * 4 + 3] = full[foamBase + i];
            }
            sprayCount = 0;
            renderValid = true;
        }
        if (bakeState == BakeState.RECORDING) {
            if (captureBakedFrame() && bakedFrames.size() >= bakeTargetFrames) {
                enterPlayback(0);
            }
        }
        return true;
    }

    /** 推进固定步（无墙钟调度；按 frameSeconds 累加，最多 MAX_STEPS_PER_FRAME 步）。 */
    public void advance(double frameSeconds) {
        if (lastError != null || handle == 0L || paused) return;
        if (!(frameSeconds > 0.0)) return;
        accumulator += Math.min(frameSeconds, MAX_FRAME_SECONDS);
        int steps = 0;
        while (accumulator >= FIXED_STEP_SECONDS && steps < MAX_STEPS_PER_FRAME) {
            if (!stepOnce(FIXED_STEP_SECONDS)) return;
            accumulator -= FIXED_STEP_SECONDS;
            steps++;
        }
        if (accumulator > FIXED_STEP_SECONDS * 4) accumulator = FIXED_STEP_SECONDS * 4;
    }

    /** 渲染用固定步调度（无墙钟；按 frameSeconds 累加，最多 MAX_STEPS_PER_FRAME 步）。 */
    public void advanceRender(double frameSeconds) {
        if (lastError != null || handle == 0L || paused) return;
        if (!(frameSeconds > 0.0)) return;
        if (bakeState == BakeState.PLAYING) {
            playbackAccumulator += Math.min(frameSeconds, MAX_FRAME_SECONDS);
            int steps = 0;
            while (playbackAccumulator >= FIXED_STEP_SECONDS && steps < MAX_PLAYBACK_STEPS_PER_FRAME) {
                advancePlaybackOne();
                playbackAccumulator -= FIXED_STEP_SECONDS;
                steps++;
            }
            if (playbackAccumulator > FIXED_STEP_SECONDS * 4) {
                playbackAccumulator = FIXED_STEP_SECONDS * 4;
            }
            return;
        }
        accumulator += Math.min(frameSeconds, MAX_FRAME_SECONDS);
        int steps = 0;
        while (accumulator >= FIXED_STEP_SECONDS && steps < MAX_STEPS_PER_FRAME
            && bakeState != BakeState.PLAYING) {
            if (!stepRenderOnce(FIXED_STEP_SECONDS)) return;
            accumulator -= FIXED_STEP_SECONDS;
            steps++;
        }
        if (accumulator > FIXED_STEP_SECONDS * 4) accumulator = FIXED_STEP_SECONDS * 4;
    }

    /** 按墙钟推进（与 ClothScene.advance(Level) 同样以首帧为基准、暂停不补时）。 */
    public void advance(Level level) {
        if (lastError != null || handle == 0L) return;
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
        advance(frameSeconds);
    }

    /** 按墙钟推进（渲染路径：紧凑回读 + 水花；首帧为基准、暂停不补时）。 */
    public void advanceRender(Level level) {
        if (lastError != null || handle == 0L) return;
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
        advanceRender(frameSeconds);
    }

    /** 交互推球（本地坐标；半径 ≤0 关闭）。 */
    public void setPushSphere(float cx, float cy, float cz, float radius,
                              float vx, float vy, float vz, float strength) {
        if (handle == 0L) return;
        FluidBinding.setPush(handle, cx, cy, cz, radius, vx, vy, vz, Math.max(0f, Math.min(1f, strength)));
    }

    // ---- 烘焙 / 回放（只读帧快照；不改变粒子顺序，回放不推进物理） ----

    /** 烘焙可使用的估算内存预算（当前 JVM 最大堆的 1/4，至少 64 MiB）。 */
    public static long getBakeMemoryBudgetBytes() {
        return Math.max(64L << 20, Runtime.getRuntime().maxMemory() / 4L);
    }

    /** 每帧快照的最坏字节数：4n 主粒子 + 4×SPRAY_CAPACITY 水花。 */
    public long getBakeBytesPerFrameEstimate() {
        return ((long) particleCount * 4L + (long) SPRAY_CAPACITY * 4L) * Float.BYTES;
    }

    /** 当前预算下最多可烘焙的帧数（含当前帧）；仅供 UI 预估。 */
    public int getBakeMaxFramesByMemory() {
        long per = getBakeBytesPerFrameEstimate();
        if (per <= 0L) return Integer.MAX_VALUE;
        long fit = getBakeMemoryBudgetBytes() / per;
        return (int) Math.max(0L, Math.min(Integer.MAX_VALUE, fit));
    }

    private boolean captureBakedFrame() {
        try {
            int m = Math.max(0, Math.min(SPRAY_CAPACITY, sprayCount));
            float[] r = Arrays.copyOf(renderPacked, renderPacked.length);
            float[] s = m == 0 ? new float[0] : Arrays.copyOf(sprayPacked, m * 4);
            BakedFrame f = new BakedFrame(r, s);
            bakedFrames.add(f);
            bakeMemoryBytes += f.bytes();
            return true;
        } catch (OutOfMemoryError e) {
            bakeError = "out of memory while baking; kept " + bakedFrames.size() + " frames";
            if (!bakedFrames.isEmpty()) {
                enterPlayback(0);
            } else {
                bakeState = BakeState.OFF;
            }
            return false;
        }
    }

    private void copyBakedFrame(int index) {
        if (bakedFrames.isEmpty()) return;
        BakedFrame f = bakedFrames.get(Math.floorMod(index, bakedFrames.size()));
        System.arraycopy(f.render, 0, renderPacked, 0, renderPacked.length);
        int m = Math.min(SPRAY_CAPACITY, f.spray.length / 4);
        sprayCount = m;
        if (m > 0) System.arraycopy(f.spray, 0, sprayPacked, 0, m * 4);
        renderValid = true;
    }

    private void enterPlayback(int index) {
        if (bakedFrames.isEmpty()) {
            bakeState = BakeState.OFF;
            return;
        }
        bakeState = BakeState.PLAYING;
        playbackFrame = Math.floorMod(index, bakedFrames.size());
        playbackAccumulator = 0.0;
        copyBakedFrame(playbackFrame);
    }

    private void advancePlaybackOne() {
        if (bakedFrames.isEmpty()) {
            bakeState = BakeState.OFF;
            return;
        }
        playbackFrame = (playbackFrame + 1) % bakedFrames.size();
        copyBakedFrame(playbackFrame);
    }

    /**
     * 开始烘焙：以当前渲染帧作为第 0 帧，之后每个固定步录制一帧，共 {@code frames} 帧。
     * 达到目标后自动进入循环回放；内存超过烘焙预算时拒绝并返回 false（{@link #getBakeError()}）。
     */
    public boolean startBake(int frames) {
        if (handle == 0L || lastError != null) {
            bakeError = "no live fluid simulation to bake";
            return false;
        }
        if (bakeState != BakeState.OFF) {
            bakeError = "finish or leave the current bake/replay first";
            return false;
        }
        if (frames < 1) {
            bakeError = "bake frames must be >= 1";
            return false;
        }
        long per = getBakeBytesPerFrameEstimate();
        long budget = getBakeMemoryBudgetBytes();
        if (per <= 0L || (long) frames > budget / per) {
            long fit = per > 0L ? budget / per : 0L;
            bakeError = "bake memory budget exceeded: requested " + frames + " frames, about " + fit
                + " fit in " + (budget >> 20) + " MiB";
            return false;
        }
        bakedFrames.clear();
        bakeMemoryBytes = 0L;
        playbackFrame = 0;
        playbackAccumulator = 0.0;
        bakeTargetFrames = frames;
        bakeError = null;
        bakeState = BakeState.RECORDING;
        if (!captureBakedFrame()) return false;
        if (bakedFrames.size() >= bakeTargetFrames) enterPlayback(0);
        return true;
    }

    /** 录制中手动停止：用已录制的帧进入循环回放。 */
    public void finishBakeAndReplay() {
        if (bakeState == BakeState.RECORDING && !bakedFrames.isEmpty()) enterPlayback(0);
    }

    /** 回放结束，返回实时模拟（物理状态停留在烘焙结束时的状态；烘焙帧保留，可再次回放）。 */
    public void stopReplay() {
        if (bakeState == BakeState.PLAYING) {
            bakeState = BakeState.OFF;
            playbackAccumulator = 0.0;
        }
    }

    /** 用已烘焙帧重新进入循环回放。 */
    public boolean replayBake() {
        if (bakeState != BakeState.OFF || bakedFrames.isEmpty()) return false;
        enterPlayback(0);
        return true;
    }

    /** 丢弃全部烘焙帧并返回实时模拟。 */
    public void clearBake() {
        bakedFrames.clear();
        bakeMemoryBytes = 0L;
        bakeTargetFrames = 0;
        playbackFrame = 0;
        playbackAccumulator = 0.0;
        bakeState = BakeState.OFF;
        bakeError = null;
    }

    public BakeState getBakeState() { return bakeState; }
    public int getBakeFrameCount() { return bakedFrames.size(); }
    public int getBakeTargetFrames() { return bakeTargetFrames; }
    /** 0 起始的回放帧下标。 */
    public int getPlaybackFrame() { return playbackFrame; }
    public long getBakeMemoryBytes() { return bakeMemoryBytes; }
    public String getBakeError() { return bakeError; }
    public boolean hasBakeFrames() { return !bakedFrames.isEmpty(); }

    /** 释放原生会话（幂等）；之后对象不可再推进。 */
    public void dispose() {
        clearBake();
        if (handle != 0L) {
            FluidBinding.destroy(handle);
            handle = 0L;
        }
    }
}
