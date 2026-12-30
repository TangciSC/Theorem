package com.morescript.tools.shared;

import com.github.quickhull3d.Point3d;
import com.morescript.jni.NativeMesh;
import com.morescript.jni.NativeMetaball;
import com.morescript.jni.NativeLibLoader;
import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptConfig;
import com.morescript.ide.MoreScriptIDE;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.utils.RegionHelper;
import com.moulberry.axiom.world_modification.undo.AdditionalUndoOperation;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 体素化入口：几何 → 原生计算 → 方块变体 → 写入世界（可撤销）。
 *
 * <p><b>原生结果布局</b>：{@link #HEADER_SIZE} 项统计头 + 每方块
 * {@link #BLOCK_STRIDE} 项 {@code [x, y, z, type, fillPct]}。
 * 头部字段请用 {@link Header} 的具名访问器读取，勿写裸下标 ——
 * 此前 {@code result[8]} 在本类内出现 5 次、并泄漏到 2 个工具类。
 *
 * <p><b>协议对侧</b>：{@code variant_core}（Rust）是类型码协议与
 * {@code HEADER_SIZE}/{@code BLOCK_STRIDE} 的单一真相源；本类的同名常量是 Java 侧镜像，
 * 由 {@code variant_core::protocol_signature()} 的启动握手负责发现漂移（见 ADR-002 §2.1）。
 */
public final class VoxelizationHelper {

    /** Native result body stride: [x, y, z, type, fillPct] per block. */
    public static final int BLOCK_STRIDE = 5;

    /** Native header size (before block body). */
    public static final int HEADER_SIZE = 12;

    // ==================== 薄区域实验（临时） ====================
    //
    // 目的：只验证「细部位（薄三角形）」与「厚实体表面」能否在 3D 体素化阶段被分区。
    // 命中的格子用羊毛显示，肉眼确认分区正确后再换成正式的薄族变体表
    // （独立形状/体积表 + 独立码段，见 OnlySt/_thin-voxel/DESIGN.md）。
    //
    // 实现：variant_mask 的 bit 30 请求原生侧做厚度分区，薄格以
    // `TYPE_FULL + fill = FILL_THIN_DEBUG` 的哨兵形式返回，本类只负责换成羊毛。
    // 该位不在 VARIANT_* 位序里，不参与变体类别判定；关闭时输出与原来逐位一致。

    // 开关**不在编译期定死**：由 {@link MoreScriptConfig#isThinDebug()} 控制，
    // 入口在顶部 MoreScript 菜单（勾选 = 开启），阈值在配置页调。

    /** 请求原生分区的调试位（与 Rust {@code mesh_voxel::THIN_DEBUG_BIT} 一致，bit 30）。 */
    public static final int THIN_DEBUG_BIT = 1 << 30;

    /** 薄区域格子的 fill 哨兵（与 Rust {@code thin::FILL_THIN_DEBUG} 一致）。 */
    public static final int FILL_THIN_DEBUG = -3;

    /** 请求原生侧分区时附加的掩码位（细模式关闭时返回 0）。 */
    private static int thinDebugBits() {
        return MoreScriptConfig.isThinDebug() ? THIN_DEBUG_BIT : 0;
    }

    /** 上一次推给原生的阈值（{@code NaN} = 尚未推过）。 */
    private static float lastThinThreshold = Float.NaN;

    /**
     * 把配置页的阈值推给原生侧（仅在变化时调用）。
     *
     * <p>阈值是全局运行时参数（`morescript_thin_set_threshold`），
     * 不参与 {@code voxelize} 签名，因此不必每次体素化都跨 FFM 传一遍。
     */
    private static void syncThinThreshold() {
        if (!MoreScriptConfig.isThinDebug()) return;
        float t = MoreScriptConfig.getThinThreshold();
        if (t != lastThinThreshold) {
            if (NativeMesh.setThinThreshold(t)) {
                lastThinThreshold = t;
            }
        }
    }

    /**
     * 原生结果头部的具名访问器（12 项）。
     *
     * <p>调用方一律经此读取，不要写 {@code result[8]} 这类裸下标 ——
     * 头部布局变化时只需改这里一处。
     */
    public static final class Header {
        public static int threadCount(int[] r) { return r[0]; }
        public static int coreCount(int[] r)   { return r[1]; }
        public static int preclassMs(int[] r)  { return r[2]; }
        public static int matchMs(int[] r)     { return r[3]; }
        public static int candidate(int[] r)   { return r[4]; }
        public static int interior(int[] r)    { return r[5]; }
        public static int edge(int[] r)        { return r[6]; }
        public static int air(int[] r)         { return r[7]; }
        /** 实际放置的方块数。 */
        public static int hit(int[] r)         { return r[8]; }
        public static int cand16(int[] r)      { return r[9]; }
        public static int cand32(int[] r)      { return r[10]; }
        public static int cand64(int[] r)      { return r[11]; }

        /** 结果是否含有效头部。 */
        public static boolean isValid(int[] r) {
            return r != null && r.length >= HEADER_SIZE;
        }

        /** 结果是否为「计算成功但无方块」。 */
        public static boolean isEmpty(int[] r) {
            return r != null && r.length == HEADER_SIZE;
        }

        private Header() {}
    }

    /**
     * 一次体素化调用的结果状态。
     *
     * <p><b>为什么需要</b>：原生侧对「计算成功但无方块」返回长度为
     * {@link #HEADER_SIZE} 的数组，对「调用失败」（数组读写异常 / 计算 panic）返回
     * {@code null}。此前 Java 侧两种情况都让入口返回 {@code null}，
     * 调用方无从区分「没算出东西」与「原生崩了」—— 后者是需要排查的故障，
     * 前者是正常结果。
     */
    public enum Status {
        /** 成功且有方块产出。 */
        OK,
        /** 成功，但结果为空（例如选区内无可放置方块）。 */
        EMPTY,
        /** 原生调用失败：返回 null 或长度不足 HEADER_SIZE。 */
        NATIVE_FAILED,
    }

    public static class Result {
        /** 本次调用的状态。调用方传入 Result 即可区分空结果与原生失败。 */
        public Status status = Status.OK;

        public int debugThreadCount;
        public int debugCoreCount;
        public int debugPreclassMs;
        public int debugMatchMs;
        public int debugCandidate;
        public int debugInterior;
        public int debugEdge;
        public int debugAir;
        public int debugHit;
        public long debugJavaMs;
        public int debugCand16;
        public int debugCand32;
        public int debugCand64;
        public int debugBoundsX;
        public int debugBoundsY;
        public int debugBoundsZ;
        public int[] debugTypeCounts;
        public int debugFillInterior;
        public int debugFillNearEdge;
        public long debugBuildRegionMs;
        public boolean debugCollected;

        /**
         * 重置「采集类」统计（仅在本次调用确实要采集时调用）。
         *
         * <p><b>已知既有行为</b>：当 {@code uiShowDebug} 关闭时本方法不被调用，
         * 因此 {@code debugCollected} 等字段会残留上一次的值，调试面板可能显示过期数据。
         * 这是重构前即有的行为，此处仅做结构归拢，未改变调用时机
         * （Java 侧无自动化测试，不在无保护的情况下变更语义）。
         */
        void resetCollectedStats() {
            debugCand16 = 0; debugCand32 = 0; debugCand64 = 0;
            debugBoundsX = 0; debugBoundsY = 0; debugBoundsZ = 0;
            debugTypeCounts = null;
            debugFillInterior = 0; debugFillNearEdge = 0;
            debugBuildRegionMs = 0;
            debugCollected = false;
        }

        /** 重置「头部类」统计（原生调用失败时）。与上一组字段不相交。 */
        void resetHeaderStats() {
            debugThreadCount = 0; debugCoreCount = -1;
            debugPreclassMs = 0; debugMatchMs = 0;
            debugCandidate = 0; debugInterior = 0;
            debugEdge = 0; debugAir = 0; debugHit = 0;
        }
    }

    /**
     * Maps one native output record to the BlockState actually placed.
     * fillPct: 0-100 full-cube fill percentage for edge blocks, -1 for interior blocks.
     */
    @FunctionalInterface
    public interface BlockResolver {
        BlockState resolve(int x, int y, int z, int ty, int fillPct);
    }

    /** 整数包围盒（已完成 floor/ceil）。 */
    private static final class Bounds {
        final int minX, minY, minZ, maxX, maxY, maxZ;
        Bounds(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            this.minX = minX; this.minY = minY; this.minZ = minZ;
            this.maxX = maxX; this.maxY = maxY; this.maxZ = maxZ;
        }
    }

    /** 一次原生体素化调用；{@code collectStats} 由模板统一决定。 */
    @FunctionalInterface
    private interface NativeCall {
        int[] invoke(boolean collectStats);
    }

    // ==================== 公开入口 ====================

    /**
     * 三角网格体素化并写入世界。
     *
     * @param resolver 可空；为空时用 {@link VoxelBlockStates#lookup} 的固定调色板
     * @param undoOp   可空；非空时附加到撤销记录
     * @return 原生结果（含头部），无效或空结果返回 {@code null}
     */
    public static int[] executeVoxel(
        Point3d[] cachedVertices, int[][] cachedFaces,
        boolean convex, VariantOptions variants,
        Result out, BlockResolver resolver,
        AdditionalUndoOperation undoOp
    ) {
        double[] verts = flattenPoints(cachedVertices);
        int[] faceIndices = flattenFaces(cachedFaces);
        Bounds b = boundsOfPoints(cachedVertices);

        syncThinThreshold();
        if (MoreScriptConfig.isThinDebug()) {
            System.out.println("[MoreScript] voxelize: mask=0x"
                + Integer.toHexString(variants.mask() | thinDebugBits())
                + " solid=" + MoreScriptConfig.isVoxelSolidMode()
                + " r64=" + MoreScriptConfig.getDeepRoundMode()
                + " gpu=" + MoreScriptConfig.getVoxelGpuMode()
                + " verts=" + cachedVertices.length + " faces=" + cachedFaces.length);
        }

        return runAndPlace(b, out, resolver, undoOp, collect -> NativeMesh.voxelize(
            verts, faceIndices,
            b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ,
            convex,
            MoreScriptConfig.isVoxelSolidMode(),
            MoreScriptConfig.getDeepRoundMode(),
            MoreScriptConfig.getVoxelGpuMode(),
            variants.mask() | thinDebugBits(),
            MoreScriptConfig.getVoxelEps(), collect
        ));
    }

    /** 便捷重载：无 resolver、无附加撤销操作。 */
    public static int[] executeVoxel(
        Point3d[] cachedVertices, int[][] cachedFaces,
        boolean convex, VariantOptions variants, Result out
    ) {
        return executeVoxel(cachedVertices, cachedFaces, convex, variants, out, null, null);
    }

    /**
     * 只体素化、**不写世界**（供调用方自行合并/预览；失败或空返回 {@code null}）。
     *
     * <p>与 {@link #executeVoxel} 共用同一套原生参数（solid/gpu/深轮/epsilon），
     * 区别仅是不建区、不提交历史。调用方可用 {@link #regionOf} 把结果转成区域后
     * 与其它来源（例如 2D 细枝）合并，再一次性提交。
     */
    public static int[] voxelizeOnly(
        Point3d[] cachedVertices, int[][] cachedFaces,
        boolean convex, VariantOptions variants
    ) {
        if (!VoxelProtocolGuard.verify()) return null;
        syncThinThreshold();
        double[] verts = flattenPoints(cachedVertices);
        int[] faceIndices = flattenFaces(cachedFaces);
        Bounds b = boundsOfPoints(cachedVertices);
        int[] result = NativeMesh.voxelize(
            verts, faceIndices,
            b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ,
            convex,
            MoreScriptConfig.isVoxelSolidMode(),
            MoreScriptConfig.getDeepRoundMode(),
            MoreScriptConfig.getVoxelGpuMode(),
            variants.mask() | thinDebugBits(),
            MoreScriptConfig.getVoxelEps(), false);
        if (result == null || !Header.isValid(result) || Header.isEmpty(result)) {
            return null;
        }
        return result;
    }

    /** 原生结果 → 方块区域（不写世界）；结果无效/为空返回 {@code null}。 */
    public static ChunkedBlockRegion regionOf(int[] result, BlockResolver resolver) {
        if (result == null || !Header.isValid(result) || Header.isEmpty(result)) {
            return null;
        }
        ChunkedBlockRegion region = new ChunkedBlockRegion();
        int thinCount = 0;
        for (int i = HEADER_SIZE; i + BLOCK_STRIDE <= result.length; i += BLOCK_STRIDE) {
            int x = result[i], y = result[i + 1], z = result[i + 2];
            int ty = result[i + 3];
            int fill = result[i + 4];
            if (ty < 0 || ty >= VoxelBlockStates.TYPE_COUNT) {
                continue;
            }
            BlockState st;
            if (fill == FILL_THIN_DEBUG) {
                st = Blocks.WOOL.white().defaultBlockState();
                thinCount++;
            } else {
                st = resolver != null
                    ? resolver.resolve(x, y, z, ty, fill)
                    : VoxelBlockStates.lookup(ty);
            }
            if (st != null) region.addBlock(x, y, z, st);
        }
        if (MoreScriptConfig.isThinDebug() && thinCount > 0) {
            System.out.println("[MoreScript] thin-debug(regionOf): thin=" + thinCount);
        }
        return region;
    }

    /** 点源元球（4 元组 x,y,z,r）。 */
    public static int[] executeMetaball(
        double[] sources, float threshold, VariantOptions variants,
        Result out, BlockResolver resolver, AdditionalUndoOperation undoOp
    ) {
        // 26.2 FFM 迁移：原生库加载已由 com.morescript.ffm.NativeLibraryLoader
        // 惰性完成，无需在此预热。
        Bounds b = boundsOfSpheres(sources);

        return runAndPlace(b, out, resolver, undoOp, collect -> NativeMetaball.metaballVoxelize(
            sources, threshold,
            b.minX, b.maxX, b.minY, b.maxY, b.minZ, b.maxZ,
            variants.mask() | thinDebugBits(),
            MoreScriptConfig.getVoxelEps()
        ));
    }

    /**
     * 线段源元球（7 元组 x0,y0,z0,x1,y1,z1,r）：管线连续覆盖，两点远无空隙。
     */
    public static int[] executeMetaballSegments(
        double[] sources, float threshold, VariantOptions variants,
        Result out, BlockResolver resolver, AdditionalUndoOperation undoOp
    ) {
        // 26.2 FFM 迁移：原生库加载已由 com.morescript.ffm.NativeLibraryLoader
        // 惰性完成，无需在此预热。
        Bounds b = boundsOfSegments(sources);

        return runAndPlace(b, out, resolver, undoOp, collect -> NativeMetaball.metaballVoxelizeSegments(
            sources, threshold,
            b.minX, b.maxX, b.minY, b.maxY, b.minZ, b.maxZ,
            variants.mask() | thinDebugBits(),
            MoreScriptConfig.getVoxelEps()
        ));
    }

    /**
     * 把原生结果写入世界（可撤销）。计算与提交的接缝 ——
     * 需要「只算不放」（如预览）的调用方可自行组合。
     */
    public static void placeResult(
        int[] result, Result out, boolean collect,
        BlockResolver resolver, AdditionalUndoOperation undoOp
    ) {
        ChunkedBlockRegion region = buildRegion(result, resolver, out, collect);
        pushRegion(region, I18n.get("history.placed_blocks", Header.hit(result)),
            Header.hit(result), undoOp);
    }

    // ==================== 内部模板 ====================

    /**
     * 三个入口共用的执行骨架：统计准备 → 原生调用 → 头部解析 → 建区 → 提交。
     *
     * <p>此前这段在每个入口各写一份（共 5 份逐字重复，约 100 行）。
     */
    private static int[] runAndPlace(
        Bounds b, Result out, BlockResolver resolver,
        AdditionalUndoOperation undoOp, NativeCall nativeCall
    ) {
        if (!VoxelProtocolGuard.verify()) {
            // 协议漂移：继续只会放错方块，直接放弃并让调用方拿到 null
            if (out != null) out.status = Status.NATIVE_FAILED;
            MoreScriptIDE.addOutput(I18n.get("tool.common.protocol_mismatch"));
            return null;
        }

        boolean collect = out != null && MoreScriptConfig.isUiShowDebug();
        if (collect) {
            out.resetCollectedStats();
            out.debugBoundsX = b.maxX - b.minX;
            out.debugBoundsY = b.maxY - b.minY;
            out.debugBoundsZ = b.maxZ - b.minZ;
        }

        long t0 = System.nanoTime();
        int[] result = nativeCall.invoke(collect);
        if (out != null) out.debugJavaMs = (System.nanoTime() - t0) / 1_000_000;

        if (consumeHeader(result, out)) {
            if (out != null) out.status = Status.NATIVE_FAILED;
            // 原生失败是需要排查的故障，明确报出（空结果则属正常，不打扰）
            System.err.println("[MoreScript] 体素化原生调用失败（返回 null 或头部不完整）");
            return null;
        }
        if (Header.isEmpty(result)) {
            if (out != null) out.status = Status.EMPTY;
            return null;
        }
        if (out != null) out.status = Status.OK;

        placeResult(result, out, collect, resolver, undoOp);
        return result;
    }

    // ==================== 几何打包与包围盒 ====================

    private static double[] flattenPoints(Point3d[] pts) {
        double[] out = new double[pts.length * 3];
        for (int i = 0; i < pts.length; i++) {
            out[i * 3] = pts[i].x;
            out[i * 3 + 1] = pts[i].y;
            out[i * 3 + 2] = pts[i].z;
        }
        return out;
    }

    private static int[] flattenFaces(int[][] faces) {
        int[] out = new int[faces.length * 3];
        for (int i = 0; i < faces.length; i++) {
            out[i * 3] = faces[i][0];
            out[i * 3 + 1] = faces[i][1];
            out[i * 3 + 2] = faces[i][2];
        }
        return out;
    }

    private static Bounds boundsOfPoints(Point3d[] pts) {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (Point3d p : pts) {
            if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x;
            if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y;
            if (p.z < minZ) minZ = p.z; if (p.z > maxZ) maxZ = p.z;
        }
        return new Bounds(
            (int) Math.floor(minX), (int) Math.floor(minY), (int) Math.floor(minZ),
            (int) Math.ceil(maxX), (int) Math.ceil(maxY), (int) Math.ceil(maxZ));
    }

    /** 点源元球：4 元组 [x, y, z, r]。 */
    private static Bounds boundsOfSpheres(double[] sources) {
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        for (int i = 0; i < sources.length; i += 4) {
            double r = sources[i + 3];
            int sx = (int) Math.floor(sources[i] - r);
            int ex = (int) Math.ceil(sources[i] + r);
            if (sx < minX) minX = sx; if (ex > maxX) maxX = ex;
            int sy = (int) Math.floor(sources[i + 1] - r);
            int ey = (int) Math.ceil(sources[i + 1] + r);
            if (sy < minY) minY = sy; if (ey > maxY) maxY = ey;
            int sz = (int) Math.floor(sources[i + 2] - r);
            int ez = (int) Math.ceil(sources[i + 2] + r);
            if (sz < minZ) minZ = sz; if (ez > maxZ) maxZ = ez;
        }
        return new Bounds(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /** 线段源元球：7 元组 [x0, y0, z0, x1, y1, z1, r]。 */
    private static Bounds boundsOfSegments(double[] sources) {
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        for (int i = 0; i < sources.length; i += 7) {
            double r = sources[i + 6];
            int sx = (int) Math.floor(Math.min(sources[i], sources[i + 3]) - r);
            int ex = (int) Math.ceil(Math.max(sources[i], sources[i + 3]) + r);
            if (sx < minX) minX = sx; if (ex > maxX) maxX = ex;
            int sy = (int) Math.floor(Math.min(sources[i + 1], sources[i + 4]) - r);
            int ey = (int) Math.ceil(Math.max(sources[i + 1], sources[i + 4]) + r);
            if (sy < minY) minY = sy; if (ey > maxY) maxY = ey;
            int sz = (int) Math.floor(Math.min(sources[i + 2], sources[i + 5]) - r);
            int ez = (int) Math.ceil(Math.max(sources[i + 2], sources[i + 5]) + r);
            if (sz < minZ) minZ = sz; if (ez > maxZ) maxZ = ez;
        }
        return new Bounds(minX, minY, minZ, maxX, maxY, maxZ);
    }

    // ==================== 头部 / 建区 / 提交 ====================

    /**
     * 解析原生结果头部（调试统计）。结果无效（null 或长度不足）时重置头部字段并返回 true。
     */
    private static boolean consumeHeader(int[] result, Result out) {
        if (!Header.isValid(result)) {
            if (out != null) out.resetHeaderStats();
            return true;
        }
        if (out != null) {
            out.debugThreadCount = Header.threadCount(result);
            out.debugCoreCount = Header.coreCount(result);
            out.debugPreclassMs = Header.preclassMs(result);
            out.debugMatchMs = Header.matchMs(result);
            out.debugCandidate = Header.candidate(result);
            out.debugInterior = Header.interior(result);
            out.debugEdge = Header.edge(result);
            out.debugAir = Header.air(result);
            out.debugHit = Header.hit(result);
            if (out.debugCollected
                    || Header.cand16(result) != 0
                    || Header.cand32(result) != 0
                    || Header.cand64(result) != 0) {
                out.debugCand16 = Header.cand16(result);
                out.debugCand32 = Header.cand32(result);
                out.debugCand64 = Header.cand64(result);
            }
        }
        return false;
    }

    private static ChunkedBlockRegion buildRegion(int[] result, BlockResolver resolver, Result out, boolean collect) {
        ChunkedBlockRegion region = new ChunkedBlockRegion();
        int[] typeCounts = collect ? new int[VoxelBlockStates.TYPE_COUNT] : null;
        int fillInterior = 0, fillNearEdge = 0;
        int thinCells = 0;
        int placed = 0;
        long t0 = collect ? System.nanoTime() : 0;
        for (int i = HEADER_SIZE; i < result.length; i += BLOCK_STRIDE) {
            int x = result[i], y = result[i + 1], z = result[i + 2];
            int ty = result[i + 3];
            int fill = result[i + 4];
            if (ty < 0 || ty >= VoxelBlockStates.TYPE_COUNT) {
                // 协议漂移的兜底：此前是 typeCounts[ty]++ 裸越界（仅在采集时抛 AIOOBE），
                // 且 lookup() 会静默回退 FULL。这里改为跳过 + 一次性告警。
                warnBadTypeCode(ty);
                continue;
            }
            boolean thin = fill == FILL_THIN_DEBUG;
            if (collect && !thin) {
                typeCounts[ty]++;
                if (fill == -1) fillInterior++;
                else if (fill == -2) fillNearEdge++;
            }
            BlockState st;
            if (thin) {
                st = Blocks.WOOL.white().defaultBlockState();
                thinCells++;
            } else {
                st = resolver != null
                    ? resolver.resolve(x, y, z, ty, fill)
                    : VoxelBlockStates.lookup(ty);
            }
            if (st != null) {
                region.addBlock(x, y, z, st);
                placed++;
            }
        }
        // 诊断：终端日志留痕（方便事后从 latest.log 判断走没走到这条路径），
        // 游戏内只在真的有薄区域时弹一条聊天栏提示。
        if (MoreScriptConfig.isThinDebug()) {
            System.out.println("[MoreScript] thin-debug: blocks=" + placed + " thin=" + thinCells);
            if (thinCells > 0) {
                MoreScriptIDE.addOutputChat(I18n.get("tool.common.thin_debug", thinCells));
            }
        }
        if (collect && out != null) {
            out.debugTypeCounts = typeCounts;
            out.debugFillInterior = fillInterior;
            out.debugFillNearEdge = fillNearEdge;
            out.debugBuildRegionMs = (System.nanoTime() - t0) / 1_000_000;
            out.debugCollected = true;
        }
        return region;
    }

    private static boolean badTypeCodeWarned;

    /** 越界类型码一次性告警（避免逐方块刷屏）。 */
    private static void warnBadTypeCode(int ty) {
        if (badTypeCodeWarned) return;
        badTypeCodeWarned = true;
        System.err.println("[MoreScript] 原生返回越界类型码 " + ty
            + "（合法范围 [0, " + VoxelBlockStates.TYPE_COUNT + ")），已跳过该方块。"
            + " 这通常意味着 Java 与 Rust 的类型码协议不一致，见 VoxelProtocolGuard。");
    }

    private static void pushRegion(ChunkedBlockRegion region, String historyTitle,
            int placed, AdditionalUndoOperation additionalUndoOp) {
        if (placed <= 0) return;
        if (additionalUndoOp != null) {
            RegionHelper.pushBlockRegionChange(region, null, historyTitle, 0, additionalUndoOp);
        } else {
            RegionHelper.pushBlockRegionChange(region, historyTitle);
        }
        // TODO(ADR-002 Phase 2 遗留)：引擎直接依赖 UI 层（MoreScriptIDE）属分层倒置，
        // 应由调用方输出。此处保留以维持现有行为（Java 侧无自动化测试）。
        MoreScriptIDE.addOutput(I18n.get("tool.common.filled", placed));
    }

    private VoxelizationHelper() {}
}
