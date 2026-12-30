package com.morescript.tools.geonodes.ui;

import com.morescript.ide.MoreScriptConfig;
import com.morescript.jni.NativeMesh;
import com.morescript.tools.geonodes.core.TriangleSoup;
import com.morescript.tools.shared.VariantOptions;
import com.morescript.tools.shared.VoxelBlockStates;
import com.morescript.tools.shared.VoxelProtocolGuard;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.utils.RegionHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.HashMap;
import java.util.Map;

/**
 * 几何节点「体素化到世界」的旧引擎适配层（无业务状态）。
 *
 * <p>职责边界（严格）：
 * <ul>
 *   <li>{@link #compute} 是<b>唯一允许在 worker 线程执行</b>的入口：只调用 {@link NativeMesh}（FFM）
 *       与 {@link VoxelProtocolGuard}（纯 Java），<b>绝不</b>触碰 Minecraft / Axiom / {@link BlockState}
 *       —— 这一点由代码本身保证（本方法体内没有任何 MC/Axiom 引用）；</li>
 *   <li>{@link #buildRegion} / {@link #protocolBlocks} / {@link #airRegion} / {@link #pushRegion} /
 *       {@link #airState} 只能在渲染线程（主线程）调用：它们解析 {@link BlockState} 并操作 Axiom 区域。</li>
 * </ul>
 *
 * <p>与旧工具的差异：这里只做「变体码 → 默认几何模板方块」的最小映射（{@link VoxelBlockStates#lookup}），
 * 不接用户调色板/贴图着色（{@code BlockPalette}/{@code TextureColorResolver}）；后者属于后续阶段。
 *
 * <p>原生库加载：{@link #available()} 在渲染线程先调一次，把 dll 提取与符号绑定做完（FFM 惰性加载），
 * 再把纯计算交给 worker —— 避免 worker 线程首次调用时做 class-init / 文件 IO。
 */
public final class GeoVoxelBackend {

    /** 原生结果头长度（12 项统计；与 Rust {@code HEADER_SIZE} 一致）。 */
    public static final int HEADER_SIZE = 12;
    /** 原生结果每方块步长 {@code [x,y,z,type,fillPct]}。 */
    public static final int BLOCK_STRIDE = 5;

    /** 一次原生调用的结果：成功时 {@code errorKey == null}。 */
    public record NativeOut(int[] protocol, long elapsedMs, String errorKey) {
        public boolean ok() {
            return errorKey == null && protocol != null;
        }
    }

    // ---- i18n 键（由 nodes 双语文案提供；本类不依赖 I18n，仅返回键名） ----
    private static final String KEY_NO_GEOMETRY = TriangleSoup.WARN_NO_GEOMETRY;
    private static final String KEY_TOO_LARGE = "geonodes.warn.voxel_too_large";
    private static final String KEY_NATIVE_UNAVAILABLE = "geonodes.warn.voxel_native_unavailable";
    private static final String KEY_PROTOCOL_MISMATCH = "geonodes.warn.voxel_protocol_mismatch";
    private static final String KEY_VOXEL_FAILED = "geonodes.error.voxel_failed";

    /** 越界类型码一次性告警（避免逐方块刷屏）。 */
    private static boolean badTypeWarned;

    /** AIR 方块状态（懒解析：本类可能在 worker 线程被首次 <b>类加载</b>，静态字段不能碰 MC 注册表）。 */
    private static BlockState airState;

    /**
     * 实体分类模式快照（主线程刷新、worker 只读）。
     *
     * <p>为什么不在 worker 里直接读 {@code MoreScriptConfig}：配置首次载入含文件 IO 与类初始化，
     * 且不是线程安全的；worker 线程不应触发这些。主线程在 {@link #available()} 预热后调用
     * {@link #refreshSettings()} 刷新本快照。
     */
    private static volatile boolean solidMode = true;

    /** 深轮策略快照（主线程刷新、worker 只读），语义见 MoreScriptConfig#getDeepRoundMode。 */
    private static volatile int deepRoundMode = 2; // 默认 D（仅 r16）

    /** GPU 深轮加速模式快照（主线程刷新、worker 只读），语义见 MoreScriptConfig#getVoxelGpuMode。 */
    private static volatile int gpuMode = 2; // 默认 Vulkan

    /** 主线程：刷新设置快照（应在 {@link #available()} 之后调用）。 */
    public static void refreshSettings() {
        solidMode = MoreScriptConfig.isVoxelSolidMode();
        deepRoundMode = MoreScriptConfig.getDeepRoundMode();
        gpuMode = MoreScriptConfig.getVoxelGpuMode();
    }
    private GeoVoxelBackend() {}

    /** 原生体素化是否可用（主线程先调用一次以预热 FFM 库加载）。 */
    public static boolean available() {
        return NativeMesh.isNativeAvailable();
    }

    /** 全部 7 类变体掩码（等价旧工具默认 {@code VariantOptions.all().mask()}；仅主线程调用）。 */
    public static int allVariantMask() {
        return VariantOptions.all().mask();
    }

    /**
     * 体素化（<b>worker 线程安全</b>）：只做 FFM 调用，不碰 MC/Axiom/BlockState。
     *
     * @param soup        三角汤（世界坐标；空/过大时直接返回错误键）
     * @param variantMask 变体类别位掩码（{@link #allVariantMask()}）
     * @param eps         变体判定容差（旧引擎 {@code voxelEps}）
     * @return 原生协议数组 + 耗时 + 错误键；错误时 {@code protocol == null}
     */
    public static NativeOut compute(TriangleSoup soup, int variantMask, float eps) {
        long t0 = System.nanoTime();
        if (soup == null || soup.isEmpty()) {
            return fail(KEY_NO_GEOMETRY, t0);
        }
        if (soup.cellVolume() > TriangleSoup.MAX_CELLS) {
            return fail(KEY_TOO_LARGE, t0);
        }
        if (!available()) {
            return fail(KEY_NATIVE_UNAVAILABLE, t0);
        }
        if (!VoxelProtocolGuard.verify()) {
            // 70 码类型协议/头部布局握手不一致：继续执行只会放错方块
            return fail(KEY_PROTOCOL_MISMATCH, t0);
        }

        int[] b = soup.bounds;
        int[] out;
        try {
            // collectStats=false：省掉统计头采集开销；convex=false：任意网格都走 BVH 判定；
            // 全部变体交给旧引擎按 fillPct/eps 自行决定是否降级为整块。
            out = NativeMesh.voxelize(soup.vertices, soup.faces,
                    b[0], b[1], b[2], b[3], b[4], b[5],
                    false, solidMode, deepRoundMode, gpuMode, variantMask, eps, false);
        } catch (Throwable t) {
            // FFM 绑定异常（dll 缺失/参数错误/计算异常）统一折叠为失败键，由协调器显示提示
            return fail(KEY_VOXEL_FAILED, t0);
        }
        if (out == null || out.length < HEADER_SIZE) {
            // null = 原生调用失败；长度 < 12 = 溢出防护的「可区分失败」（Rust 返回空 Vec）
            return fail(KEY_VOXEL_FAILED, t0);
        }
        return new NativeOut(out, millisSince(t0), null);
    }

    // ==================================================================
    // 主线程侧：协议 → BlockState
    // ==================================================================

    /**
     * 解析原生协议为「位置 → BlockState」映射（<b>仅主线程</b>）。
     * <p>位置键见 {@link #packPos}；越界类型码跳过并一次性告警（协议漂移兜底）。
     */
    public static Map<Long, BlockState> protocolBlocks(int[] protocol) {
        Map<Long, BlockState> blocks = new HashMap<>();
        if (protocol == null || protocol.length < HEADER_SIZE) {
            return blocks;
        }
        for (int i = HEADER_SIZE; i + BLOCK_STRIDE <= protocol.length; i += BLOCK_STRIDE) {
            int x = protocol[i];
            int y = protocol[i + 1];
            int z = protocol[i + 2];
            int ty = protocol[i + 3];
            if (ty < 0 || ty >= VoxelBlockStates.TYPE_COUNT) {
                warnBadTypeCode(ty);
                continue;
            }
            BlockState state = VoxelBlockStates.lookup(ty);
            if (state != null) {
                blocks.put(packPos(x, y, z), state);
            }
        }
        return blocks;
    }

    /** 原生协议 → Axiom 区块区域（<b>仅主线程</b>）。 */
    public static ChunkedBlockRegion buildRegion(int[] protocol) {
        ChunkedBlockRegion region = new ChunkedBlockRegion();
        for (Map.Entry<Long, BlockState> e : protocolBlocks(protocol).entrySet()) {
            long pos = e.getKey();
            region.addBlock(unpackX(pos), unpackY(pos), unpackZ(pos), e.getValue());
        }
        return region;
    }

    /** 把区域提交进 Axiom 历史（<b>仅主线程</b>；2 参版本同样生成可撤销历史记录）。空区域跳过。 */
    public static void pushRegion(ChunkedBlockRegion region, String title) {
        if (region == null || region.isEmpty()) {
            return;
        }
        RegionHelper.pushBlockRegionChange(region, title);
    }

    /**
     * 用 AIR 覆盖给定位置集（<b>仅主线程</b>）：用于「清除本协调器放过的方块」与脏差量的删除侧。
     *
     * @param placedPositions 位置键集合（{@link #packPos}）；null/空返回空区域
     */
    public static ChunkedBlockRegion airRegion(Map<Long, ?> placedPositions) {
        ChunkedBlockRegion region = new ChunkedBlockRegion();
        if (placedPositions == null || placedPositions.isEmpty()) {
            return region;
        }
        BlockState air = airState();
        for (Long key : placedPositions.keySet()) {
            if (key == null) {
                continue;
            }
            long pos = key;
            region.addBlock(unpackX(pos), unpackY(pos), unpackZ(pos), air);
        }
        return region;
    }

    /** AIR 方块状态（<b>仅主线程</b>；首次调用时解析 MC 注册表）。 */
    public static BlockState airState() {
        if (airState == null) {
            airState = Blocks.AIR.defaultBlockState();
        }
        return airState;
    }

    // ==================================================================
    // 位置打包（等价 BlockPos.asLong / getX / getY / getZ）
    // ==================================================================

    /** 方块坐标 → 紧凑 long；公式与 {@code BlockPos.asLong(x,y,z)} 逐位一致。 */
    public static long packPos(int x, int y, int z) {
        long packed = 0L;
        packed |= (long) (x & 0x3FFFFFF) << 38; // 26 bit X
        packed |= (long) (z & 0x3FFFFFF) << 12; // 26 bit Z
        packed |= (long) (y & 0xFFF);            // 12 bit Y（有符号）
        return packed;
    }

    /** 等价 {@code BlockPos.getX(long)}。 */
    public static int unpackX(long packedPos) {
        return (int) (packedPos >> 38);
    }

    /** 等价 {@code BlockPos.getY(long)}（低 12 位符号扩展）。 */
    public static int unpackY(long packedPos) {
        return (int) (packedPos << 52 >> 52);
    }

    /** 等价 {@code BlockPos.getZ(long)}（位 12..37 的 26 位符号扩展）。 */
    public static int unpackZ(long packedPos) {
        return (int) (packedPos << 26 >> 38);
    }

    // ==================================================================
    // 内部
    // ==================================================================

    private static NativeOut fail(String errorKey, long startNanos) {
        return new NativeOut(null, millisSince(startNanos), errorKey);
    }

    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private static void warnBadTypeCode(int ty) {
        if (badTypeWarned) {
            return;
        }
        badTypeWarned = true;
        System.err.println("[MoreScript] 几何节点体素化返回越界类型码 " + ty
                + "（合法范围 [0, " + VoxelBlockStates.TYPE_COUNT + ")），已跳过该方块。"
                + " 这通常意味着 Java 与 Rust 的类型码协议不一致，见 VoxelProtocolGuard。");
    }
}
