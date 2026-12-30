package com.morescript.tools.geonodes.ui;

import com.morescript.i18n.I18n;
import com.morescript.tools.geonodes.core.BakeCache;
import com.morescript.tools.geonodes.core.BakeSoupCache;
import com.morescript.tools.geonodes.core.EvalResult;
import com.morescript.tools.geonodes.core.FrameContext;
import com.morescript.tools.geonodes.core.GeoEvaluator;
import com.morescript.tools.geonodes.core.GeoGraph;
import com.morescript.tools.geonodes.core.GeoLink;
import com.morescript.tools.geonodes.core.GeoNode;
import com.morescript.tools.geonodes.core.GeoNodeRegistry;
import com.morescript.tools.geonodes.core.GeoNodeTypeIds;
import com.morescript.tools.geonodes.core.GeometrySet;
import com.morescript.tools.geonodes.core.Instances;
import com.morescript.tools.geonodes.core.Mesh;
import com.morescript.tools.geonodes.core.NodeDef;
import com.morescript.tools.geonodes.core.PointCloud;
import com.morescript.tools.geonodes.core.SocketType;
import com.morescript.tools.geonodes.core.SocketValue;
import com.morescript.tools.geonodes.core.TriangleSoup;
import com.morescript.tools.geonodes.core.WidgetSpec;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import net.minecraft.world.level.block.state.BlockState;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 「体素化到世界」协调器：把 {@code voxelize_world} 输出节点的上游几何异步体素化，并以<b>脏差量</b>
 * 方式写进 Minecraft 世界。
 *
 * <h2>线程模型（最重要）</h2>
 * <ul>
 *   <li>{@link #tick} / {@link #bakeNow} / {@link #clearAndStop} 只能由<b>渲染线程</b>调用：
 *       它们解析 {@link BlockState}、构建 Axiom {@link ChunkedBlockRegion} 并提交历史；</li>
 *   <li>体素化计算与几何预计算在单线程 daemon worker（线程名 {@value #WORKER_NAME}）里执行：
 *       worker 只做纯 Java（图求值/三角汤展开）与 {@link GeoVoxelBackend#compute}（FFM），
 *       不碰 MC/Axiom/BlockState；</li>
 *   <li>主线程与 worker 只通过 {@link #pending}（请求槽）、{@link #completed}（结果槽）与
 *       {@link #bakeJob}（两阶段烘焙任务）通信，全部业务状态（{@code placed}/{@code status} 字段）
 *       只在渲染线程读写。</li>
 * </ul>
 *
 * <h2>实时重建策略</h2>
 * <ul>
 *   <li><b>latest-wins 单飞行请求</b>：worker 在算时新请求只保留最新一条（覆盖 {@link #pending}），
 *       绝不排队堆积；结果带回请求序号，序号落后于已提交请求的结果被丢弃；</li>
 *   <li><b>节流</b>：live 模式要求「帧号变化 且 距上次提交 ≥ interval_ms（默认 250ms）」；</li>
 *   <li><b>脏差量</b>：把新协议与 {@link #placed} 做 diff，只提交「新增/状态变化/需清除」的方块；
 *       diff 为空不产生 Axiom 历史记录；单次 diff &gt; {@value #DIFF_LIMIT} 方块则跳过该帧；</li>
 *   <li><b>安全护栏</b>：三角汤包围盒格数 &gt; {@link TriangleSoup#MAX_CELLS} 时不提交。</li>
 * </ul>
 *
 * <h2>两阶段烘焙 + 缓存回放（Blender bake 思路）</h2>
 * <ul>
 *   <li><b>Phase 1（几何预计算，快）</b>：worker 对图快照（{@code graph.copy()}）逐帧求值 → 展开三角汤 →
 *       存入 {@link BakeSoupCache}（顶点/三角双上限）；主线程从状态看 {@code bakePhase=1}、进度=已预计算帧数；</li>
 *   <li><b>Phase 2（体素化，慢）</b>：worker 对 Phase 1 的 soups 逐帧 {@link GeoVoxelBackend#compute}，
 *       结果放进并发队列；主线程每 tick 排空并 {@link BakeCache#put} 进帧缓存（{@code bakePhase=2}、
 *       进度=已入缓存帧数）；<b>烘焙期间完全不写世界、不产生 Axiom 历史</b>；</li>
 *   <li>缓存满 / 几何超限 / 原生失败 → 停止烘焙并告警（已入缓存帧保留，可部分回放）；
 *       烘焙期间图结构哈希变化 → 取消并清两缓存（{@code geonodes.warn.bake_graph_changed}）；</li>
 *   <li>烘焙完成后进入<b>回放模式</b>：时间轴帧号命中缓存时直接 {@code applyProtocol(缓存帧)}（毫秒级、
 *       不需要 worker）；未命中且 live=false → {@code geonodes.warn.bake_frame_missing}，live=true 则回落实时重建；</li>
 *   <li>同一帧不重复应用（{@link #lastPlaybackFrame}），只产生真正有差异的脏差量历史。</li>
 * </ul>
 *
 * <h2>已知限制</h2>
 * <ul>
 *   <li><b>烘焙期间不写世界</b>（用户可继续用当前世界）；烘焙完成后的回放/实时重建才写世界，
 *       每次真正写世界仍会产生一条 Axiom 历史记录（旧引擎 2 参 pushBlockRegionChange 即入历史），
 *       由回放帧切换与 live 节流控制频率；</li>
 *   <li>live=true 时<b>时间段推进与参数/图结构变化都会触发重建</b>（后者让暂停时间轴时调参数也能更新世界），
 *       但两者共用同一 interval_ms 节流；</li>
 *   <li>BakeCache 只存原生协议（约 20B/方块，上限 200 万方块）；BakeSoupCache 只存 Phase 1 三角汤
 *       （顶点 150 万 / 三角 200 万上限），Phase 2 结束后即释放。</li>
 * </ul>
 */
public final class GeoVoxelCoordinator {

    /**
     * 协调器对外状态快照（不可变；编辑器状态栏/节点体消费）。
     *
     * @param active   节点存在且启用（可能暂无方块）
     * @param inFlight 体素化计算正在排队/执行（或结果待应用）——编辑器据此显示进行中进度条
     * @param elapsedMs inFlight=true 时=当前请求已耗时；false=上次原生计算耗时
     * @param blocks   上次落地后的方块数
     * @param computeMs 上次原生计算耗时（毫秒）
     * @param applyMs  上次主线程脏差量应用耗时（毫秒）
     * @param updates  累计写世界次数（Axiom 历史条数）
     * @param messageKey 最近的警告/错误 i18n 键（null=正常）
     * @param messageArg 警告参数（0=无参）
     * @param baking   两阶段烘焙进行中
     * @param bakeDone 当前阶段已完成的帧数（Phase 1=几何预计算帧数；Phase 2=已入缓存帧数）
     * @param bakeTotal 本次烘焙总帧数（0=未烘焙）
     * @param cachedFrames 当前帧缓存中的帧数（回放可用）
     * @param playback 缓存回放模式生效中（当前帧命中缓存并用缓存落地）
     * @param bakePhase 烘焙阶段：0=未烘焙，1=几何预计算，2=体素化
     */
    public record Status(boolean active, boolean inFlight, long elapsedMs, int blocks,
                         long computeMs, long applyMs, int updates,
                         String messageKey, int messageArg,
                         boolean baking, int bakeDone, int bakeTotal,
                         int cachedFrames, boolean playback, int bakePhase) {}

    /** worker 线程名（旧工具线程命名风格 {@code MoreScript-XXX}）。 */
    public static final String WORKER_NAME = "MoreScript-GeoVoxel";

    /** 单次脏差量允许的最大方块改动数；超过则跳过该帧（避免主线程长时间被占）。 */
    private static final int DIFF_LIMIT = 300_000;

    /** 重建间隔允许范围（毫秒）。 */
    private static final int INTERVAL_MIN_MS = 50;
    private static final int INTERVAL_MAX_MS = 5_000;

    /** eps 合法范围（与节点控件 0..0.05 一致）。 */
    private static final float EPS_MIN = 0f;
    private static final float EPS_MAX = 0.05f;

    // ---- i18n 键（实际文案由 nodes 双语文案提供） ----
    private static final String KEY_NO_GEOMETRY = TriangleSoup.WARN_NO_GEOMETRY;
    private static final String KEY_TOO_LARGE = "geonodes.warn.voxel_too_large";
    private static final String KEY_NATIVE_UNAVAILABLE = "geonodes.warn.voxel_native_unavailable";
    private static final String KEY_CHANGES_TOO_MANY = "geonodes.warn.voxel_changes_too_many";
    private static final String KEY_VOXEL_FAILED = "geonodes.error.voxel_failed";
    private static final String HISTORY_TITLE_KEY = "geonodes.world.history_title";
    private static final String KEY_BAKE_CACHE_FULL = "geonodes.warn.bake_cache_full";
    private static final String KEY_BAKE_GEOMETRY_FULL = "geonodes.warn.bake_geometry_cache_full";
    private static final String KEY_BAKE_GRAPH_CHANGED = "geonodes.warn.bake_graph_changed";
    private static final String KEY_BAKE_FRAME_MISSING = "geonodes.warn.bake_frame_missing";
    private static final String KEY_BAKE_EMPTY_RANGE = "geonodes.warn.bake_empty_range";

    // ==================================================================
    // 主线程状态（只在渲染线程读写）
    // ==================================================================

    /** 本协调器已放过的方块：位置键 → 状态。用于脏差量与清理。 */
    private Map<Long, BlockState> placed = new HashMap<>();

    private boolean active;
    private int blocks;
    private long computeMs;
    private long applyMs;
    private int updates;
    private String messageKey;
    private int messageArg;

    // ---- 两阶段烘焙 + 缓存回放（只渲染线程读写） ----
    /** 帧缓存（Phase 2 产出的原生协议，约 20B/方块，上限 200 万方块）。 */
    private final BakeCache bakeCache = new BakeCache();
    private boolean baking;
    private boolean playback;
    /** 烘焙阶段：0=未烘焙，1=几何预计算（Phase 1），2=体素化（Phase 2）。 */
    private int bakePhase;
    /** Phase 2：主线程已塞进 BakeCache 的帧数。 */
    private int bakeDone;
    private int bakeTotal;
    /** 烘焙开始时的图结构哈希：烘焙期间图被编辑（哈希变化）→ 取消并清两缓存。 */
    private long bakeHash;
    /** 当前两阶段烘焙任务（待 worker 取走；主线程可置 cancel）。 */
    private volatile BakeJob bakeJob;
    /** worker 正在执行的烘焙任务（主线程取消/finish 检查用；worker 执行完自动置 null）。 */
    private volatile BakeJob runningBakeJob;
    /**
     * 主线程持有的当前烘焙任务引用：从 startBake 一直到完成/取消都由主线程清空。
     * <p>必须单独持有：worker 可能在主线程下一次 tick 之前就已完成并清掉 {@link #bakeJob}/
     * {@link #runningBakeJob}，若主线程只从这两个 volatile 字段取任务，会丢失已完成任务的
     * 结果队列（帧缓存永远收不到）。
     */
    private BakeJob activeBakeJob;
    /** 回放模式：上一次已应用的缓存帧（同一帧不重复写入世界）。 */
    private int lastPlaybackFrame = Integer.MIN_VALUE;

    // ---- 触发判定 ----
    private int lastNodeId = -1;
    private long lastSubmitMs;
    private int lastSubmittedFrameKey = Integer.MIN_VALUE;
    /** live=false：图结构哈希 ⊕ 解析后几何哈希 ⊕ offset 的合并 token。 */
    private long lastLiveToken;
    /** live=true：上一次见到的图结构哈希（参数/连线变化也要触发重建，不能只看帧号）。 */
    private long lastLiveGraphHash;
    private boolean triggerPrimed;

    // ==================================================================
    // 跨线程通信（两个槽 + 序号）
    // ==================================================================

    /** 请求：三角汤 + 参数 + 序号（worker 消费；仅实时/手动路径使用，两阶段烘焙走 {@link BakeJob}）。 */
    private record Request(long seq, int frameKey, TriangleSoup soup, int variantMask, float eps) {}

    /** 完成结果：序号 + 原生输出（主线程消费）。 */
    private record Completed(long seq, GeoVoxelBackend.NativeOut out) {}

    /** Phase 2 的一帧结果（帧号 + 原生输出）。 */
    private record BakeItem(int frame, GeoVoxelBackend.NativeOut out) {}

    /**
     * 两阶段烘焙任务（worker 独占执行）。
     *
     * <p>Phase 1：逐帧对图快照求值 → 展开三角汤 → {@link #soups} 缓存；每帧 {@link #geomDone}++。
     * <p>Phase 2：按帧号升序把 soups 逐帧 FFM 体素化 → {@link #results} 并发队列；主线程排空后写入
     * {@link GeoVoxelCoordinator#bakeCache}（不写世界）。
     *
     * <p>线程边界：本对象除 {@link #results}/{@link #geomDone}/{@link #cancel}/{@link #phase}/
     * {@link #finished}/{@link #errorKey} 外全部字段只在 worker 内读写；主线程只读这些 volatile/并发字段，
     * 从不触碰 {@link #graph}/{@link #evaluator}/{@link #soups}（避免与 worker 竞争）。
     */
    private static final class BakeJob {
        final GeoGraph graph;
        final GeoEvaluator evaluator = new GeoEvaluator();
        final int startFrame;
        final int endFrame;
        final int step;
        final int fps;
        final int total;
        final int variantMask;
        final float eps;

        final ConcurrentLinkedQueue<BakeItem> results = new ConcurrentLinkedQueue<>();
        final AtomicInteger geomDone = new AtomicInteger();
        volatile boolean cancel;
        volatile int phase = 1;
        volatile boolean finished;
        volatile String errorKey;

        /** Phase 1 产出的几何缓存；worker 在 Phase 2 结束/异常时置 null 释放内存。 */
        BakeSoupCache soups;

        BakeJob(GeoGraph graph, int startFrame, int endFrame, int step, int fps, int total,
                int variantMask, float eps) {
            this.graph = graph;
            this.startFrame = startFrame;
            this.endFrame = endFrame;
            this.step = step;
            this.fps = fps;
            this.total = total;
            this.variantMask = variantMask;
            this.eps = eps;
        }

        /** 第 index 个烘焙帧（升序；调用方保证 index ∈ [0,total)）。 */
        int frameAt(int index) {
            return (int) ((long) startFrame + (long) step * index);
        }
    }

    private final Object workerLock = new Object();
    private final AtomicReference<Request> pending = new AtomicReference<>();
    private final AtomicReference<Completed> completed = new AtomicReference<>();

    /** 最新一次提交的请求序号（主线程写；worker 只读其请求内快照）。 */
    private long lastSubmittedSeq;
    /** 已应用（或已作废）的结果序号（主线程）。 */
    private long lastAppliedSeq;
    /** 当前在途请求的提交时刻（毫秒；用于显示已耗时）。 */
    private long inFlightStartMs;

    private volatile boolean workerStop;
    private Thread workerThread;

    // ==================================================================
    // 对外 API
    // ==================================================================

    /**
     * 每帧调用（渲染线程）：轮询 worker 结果并应用 → 按触发规则决定是否提交新的体素化请求。
     * 会在需要时写世界（Axiom 历史），因此在渲染线程调用是硬约束。
     */
    public void tick(GeoGraph graph, EvalResult result, FrameContext frame, long nowMs) {
        GeoNode node = graph == null ? null : findVoxelNode(graph);
        if (node == null) {
            // 节点被删除：放弃在途请求、清掉它放过的方块、让烘焙缓存失效（一条历史；无放置时为空操作）
            discardInFlight();
            clearPlacedWorld();
            invalidateBakeState();
            active = false;
            lastNodeId = -1;
            return;
        }
        if (node.id != lastNodeId) {
            // 换成另一个 voxelize_world 节点实例：旧实例放过的方块/缓存先清掉，避免两套方块叠加
            discardInFlight();
            clearPlacedWorld();
            invalidateBakeState();
            lastNodeId = node.id;
            resetTriggers();
        }

        NodeDef def = GeoNodeRegistry.defOf(GeoNodeTypeIds.VOXELIZE_WORLD);
        boolean enabled = boolProp(node, def, "enabled", true);
        boolean live = boolProp(node, def, "live", true);
        int intervalMs = clampInt(intProp(node, def, "interval_ms", 250), INTERVAL_MIN_MS, INTERVAL_MAX_MS);
        float eps = clampFloat(floatProp(node, def, "eps", 0.001f), EPS_MIN, EPS_MAX);
        boolean clearOnDisable = boolProp(node, def, "clear_on_disable", true);

        if (!enabled) {
            // 停用：放弃在途请求；按 clear_on_disable 决定是否清除已放方块；烘焙缓存一并失效
            discardInFlight();
            invalidateBakeState();
            if (clearOnDisable) {
                clearPlacedWorld();
            }
            active = false;
            messageKey = null;
            messageArg = 0;
            return;
        }

        // 节点存在且启用：协调器视为活动（即使暂时没有可提交几何，状态栏也要能显示告警）
        active = true;

        // 烘焙期间图被编辑（结构哈希变化）→ 取消烘焙并清缓存（旧图缓存对当前图无意义）
        if (baking && graph.structureHash() != bakeHash) {
            abortBakeGraphChanged();
            return; // 本帧不再走回放/实时路径，让告警至少显示一帧
        }

        // 先应用后台已完成的结果（普通请求或烘焙帧；即使本帧还不能提交新请求也要落地上一轮）
        pollCompleted();

        // ---- 两阶段烘焙：worker 里 Phase 1（几何）→ Phase 2（体素化）；主线程只排空结果、不写世界 ----
        if (baking) {
            tickBake();
            return;
        }

        // ---- 缓存回放：当前帧命中缓存 → 直接用缓存协议落地（毫秒级、无 worker） ----
        if (frame != null && updatePlayback(graph, frame, live)) {
            return;
        }

        if (result == null || frame == null) {
            return; // 首帧求值尚未完成：没有可提交的几何
        }

        // ---- 解析输入：geometry（必填）与 offset（可选） ----
        GeometrySet geometry = resolveGeometry(graph, result, node);
        if (geometry == null || geometry.isEmpty()) {
            messageKey = KEY_NO_GEOMETRY;
            messageArg = 0;
            discardInFlight();
            return;
        }
        float[] offset = resolveOffset(graph, result, node);

        // ---- 触发判定 ----
        boolean submitNow;
        long liveGraphHash = 0L;
        if (live) {
            // 时间段推进 或 图结构/参数变化 都算「需要重建」——否则暂停时间轴后调参数世界不会更新。
            // 两者共用同一个 interval_ms 节流（structureHash 只遍历节点/连线/props，成本可忽略）。
            liveGraphHash = graph.structureHash();
            boolean graphChanged = liveGraphHash != lastLiveGraphHash;
            boolean frameChanged = frame.frameKey() != lastSubmittedFrameKey;
            boolean intervalDue = lastSubmitMs == 0L || nowMs - lastSubmitMs >= intervalMs;
            submitNow = (frameChanged || graphChanged) && intervalDue;
        } else {
            // 手动模式：仅当「图结构 或 该节点输入几何 或 offset」快照变化时提交一次。
            // 注意：几何哈希必须用 resolveGeometry 解析出的那份（= 本节点输入），不能用 result.output
            // （图里可能有多个 OUTPUT 节点，按拓扑序第一个不一定是 voxelize_world）。
            long token = graph.structureHash();
            token = token * 31L + hashGeometrySet(geometry, 0);
            token = token * 31L + Float.floatToIntBits(offset[0])
                    + Float.floatToIntBits(offset[1]) * 17L + Float.floatToIntBits(offset[2]) * 257L;
            submitNow = !triggerPrimed || token != lastLiveToken;
            lastLiveToken = token;
            triggerPrimed = true;
        }
        if (!submitNow) {
            return;
        }
        if (live) {
            // 只在真正决定提交时才消费结构哈希：否则「节流窗口内的参数变化」会被吞掉
            //（live=true 且时间轴暂停时 frameChanged 恒 false，被吞掉就再也不触发重建）。
            lastLiveGraphHash = liveGraphHash;
        }
        // 无论本次提交是否成功都消费掉「帧号/快照」：避免同一帧或同一快照每帧重试（含失败重试风暴）
        lastSubmittedFrameKey = frame.frameKey();
        lastSubmitMs = nowMs;

        // ---- 主线程预热原生库（FFM 惰性加载：先在这里完成，worker 只做纯计算） ----
        GeoVoxelBackend.refreshSettings();
        if (!GeoVoxelBackend.available()) {
            messageKey = KEY_NATIVE_UNAVAILABLE;
            messageArg = 0;
            return;
        }

        // ---- 展开三角汤（主线程；实例展开是纯 Java，不含 MC/Axiom） ----
        TriangleSoup soup;
        try {
            soup = TriangleSoup.of(geometry, offset);
        } catch (Throwable t) {
            messageKey = KEY_VOXEL_FAILED;
            messageArg = 0;
            return;
        }
        if (soup.isEmpty()) {
            messageKey = KEY_NO_GEOMETRY;
            messageArg = 0;
            return;
        }
        long volume = soup.cellVolume();
        if (volume > TriangleSoup.MAX_CELLS) {
            messageKey = KEY_TOO_LARGE;
            messageArg = (int) Math.min(Integer.MAX_VALUE, volume);
            return;
        }

        // ---- latest-wins 提交：覆盖仍在等待的旧请求；在途请求由序号过滤 ----
        int variantMask = GeoVoxelBackend.allVariantMask();
        long seq = ++lastSubmittedSeq;
        pending.set(new Request(seq, frame.frameKey(), soup, variantMask, eps));
        inFlightStartMs = nowMs;
        active = true;
        ensureWorker();
        synchronized (workerLock) {
            workerLock.notifyAll();
        }
        messageKey = null;
        messageArg = 0;
    }

    // ==================================================================
    // 两阶段烘焙 + 缓存回放（公开 API，渲染线程）
    // ==================================================================

    /**
     * 开始两阶段烘焙（渲染线程，不阻塞）：worker 先做 Phase 1（对图快照逐帧求值并展开三角汤，
     * 存入 {@link BakeSoupCache}），再做 Phase 2（逐帧 FFM 体素化，结果交给主线程存入
     * {@link BakeCache}）。<b>烘焙期间完全不写世界</b>；全部完成后进入回放模式。
     *
     * @param startFrame 首帧（含）
     * @param endFrame   末帧（含）；endFrame &lt; startFrame → 空范围，记 {@code geonodes.warn.bake_empty_range}
     * @param step       帧步长（&lt;1 按 1 处理）
     * @param fps        帧率（&lt;1 按 1 处理；进入每帧 FrameContext）
     */
    public void startBake(GeoGraph graph, int startFrame, int endFrame, int step, int fps) {
        if (graph == null) {
            return;
        }
        int s = Math.max(1, step);
        int fpsSafe = Math.max(1, fps);
        long totalLong = frameCount(startFrame, endFrame, s);
        int total = (int) Math.min(Integer.MAX_VALUE, totalLong);

        cancelBakeJobInternal(); // 已有烘焙进行中 → 先让旧任务退出（新任务覆盖 bakeJob）
        discardInFlight();
        playStateReset();
        // 标记当前节点身份：否则「开始烘焙后的第一次 tick」会把这次烘焙当作"换了新节点"而清掉
        //（编辑器正常每帧 tick 时 lastNodeId 已就绪，但 startBake 可能先于下一次 tick 被调用）。
        GeoNode node = findVoxelNode(graph);
        lastNodeId = node == null ? -1 : node.id;
        bakeHash = graph.structureHash();
        bakeCache.reset(bakeHash, fpsSafe, s);
        bakeDone = 0;
        bakeTotal = total;
        baking = total > 0;
        bakePhase = baking ? 1 : 0;
        messageKey = null;
        messageArg = 0;
        if (!baking) {
            messageKey = KEY_BAKE_EMPTY_RANGE;
            return;
        }

        // 图快照 + 帧/参数在主线程准备好后交给 worker（Phase 1/2 全程在 worker 执行，主线程不阻塞）
        GeoGraph snapshot = graph.copy();
        GeoNode snapNode = findVoxelNode(snapshot);
        NodeDef def = GeoNodeRegistry.defOf(GeoNodeTypeIds.VOXELIZE_WORLD);
        float eps = snapNode == null
                ? 0.001f
                : clampFloat(floatProp(snapNode, def, "eps", 0.001f), EPS_MIN, EPS_MAX);
        // 主线程预热 FFM 加载（惰性加载不在 worker 首次调用时做文件 IO）；真正不可用由 Phase 2 报告
        GeoVoxelBackend.available();
        GeoVoxelBackend.refreshSettings();
        int mask = GeoVoxelBackend.allVariantMask();
        BakeJob job = new BakeJob(snapshot, startFrame, endFrame, s, fpsSafe, total, mask, eps);
        activeBakeJob = job;
        bakeJob = job;
        ensureWorker();
        synchronized (workerLock) {
            workerLock.notifyAll();
        }
    }

    /**
     * 取消烘焙（保留已入 {@link BakeCache} 的帧；有缓存则进入回放模式）。幂等：未在烘焙时为空操作。
     * 不清理世界方块（烘焙期间本来就没写世界）。
     */
    public void cancelBake() {
        if (!baking && bakeJob == null) {
            return;
        }
        cancelBakeJobInternal();
        discardInFlight();
        baking = false;
        bakePhase = 0;
        playback = bakeCache.size() > 0;
        lastPlaybackFrame = Integer.MIN_VALUE;
        messageKey = null;
        messageArg = 0;
    }

    /**
     * 清除烘焙缓存（帧缓存 + 几何缓存）并回到实时模式（LIVE）；<b>不写 AIR</b>，世界保留当前方块。
     * 若正在烘焙则一并停止。
     */
    public void clearBakeCache() {
        cancelBakeJobInternal();
        discardInFlight();
        invalidateBakeState();
        messageKey = null;
        messageArg = 0;
    }

    /** 让当前烘焙任务的 worker 尽快退出并丢弃它（不等 join：worker 每帧检查 cancel）。 */
    private void cancelBakeJobInternal() {
        BakeJob pendingJob = bakeJob;
        BakeJob running = runningBakeJob;
        BakeJob active = activeBakeJob;
        activeBakeJob = null;
        bakeJob = null;
        if (pendingJob != null) {
            pendingJob.cancel = true;
        }
        if (running != null) {
            running.cancel = true;
        }
        if (active != null) {
            active.cancel = true;
        }
    }

    /** 空范围/步长统计：帧数 = floor((end-start)/step)+1（end&lt;start → 0；用 long 防 int 溢出）。 */
    private static long frameCount(int startFrame, int endFrame, int step) {
        if (endFrame < startFrame) {
            return 0L;
        }
        long span = (long) endFrame - (long) startFrame;
        return span / Math.max(1, step) + 1L;
    }

    /** 重置回放/烘焙的瞬时状态（不碰 cache 与图快照，供 startBake 复用）。 */
    private void playStateReset() {
        playback = false;
        lastPlaybackFrame = Integer.MIN_VALUE;
    }

    /**
     * 立即落地一次（渲染线程；允许同步阻塞几十~几百 ms，属用户显式操作）：
     * 同步完成体素化 → 与已放方块做脏差量 → 提交一条历史记录。不会先清空世界。
     */
    public void bakeNow(GeoGraph graph, EvalResult result, FrameContext frame) {
        if (graph == null || result == null || frame == null) {
            return;
        }
        GeoNode node = findVoxelNode(graph);
        if (node == null) {
            return;
        }
        NodeDef def = GeoNodeRegistry.defOf(GeoNodeTypeIds.VOXELIZE_WORLD);
        float eps = clampFloat(floatProp(node, def, "eps", 0.001f), EPS_MIN, EPS_MAX);

        GeometrySet geometry = resolveGeometry(graph, result, node);
        if (geometry == null || geometry.isEmpty()) {
            messageKey = KEY_NO_GEOMETRY;
            messageArg = 0;
            return;
        }
        GeoVoxelBackend.refreshSettings();
        if (!GeoVoxelBackend.available()) {
            messageKey = KEY_NATIVE_UNAVAILABLE;
            messageArg = 0;
            return;
        }
        TriangleSoup soup;
        try {
            soup = TriangleSoup.of(geometry, resolveOffset(graph, result, node));
        } catch (Throwable t) {
            messageKey = KEY_VOXEL_FAILED;
            messageArg = 0;
            return;
        }
        if (soup.isEmpty()) {
            messageKey = KEY_NO_GEOMETRY;
            messageArg = 0;
            return;
        }
        long volume = soup.cellVolume();
        if (volume > TriangleSoup.MAX_CELLS) {
            messageKey = KEY_TOO_LARGE;
            messageArg = (int) Math.min(Integer.MAX_VALUE, volume);
            return;
        }

        // 作废在途请求：bakeNow 的结果必须「后写」（否则旧 worker 结果可能在之后覆盖它）
        discardInFlight();
        lastSubmitMs = System.currentTimeMillis();
        lastSubmittedFrameKey = frame.frameKey();

        GeoVoxelBackend.NativeOut out;
        try {
            out = GeoVoxelBackend.compute(soup, GeoVoxelBackend.allVariantMask(), eps);
        } catch (Throwable t) {
            out = new GeoVoxelBackend.NativeOut(null, 0L, KEY_VOXEL_FAILED);
        }
        if (out == null || out.errorKey() != null) {
            computeMs = out == null ? 0L : out.elapsedMs();
            messageKey = out == null ? KEY_VOXEL_FAILED : out.errorKey();
            messageArg = 0;
            return;
        }
        computeMs = out.elapsedMs();
        lastAppliedSeq = lastSubmittedSeq;
        applyProtocol(out.protocol());
    }

    /**
     * 清除本协调器放置的全部方块（一条 Axiom 历史记录）并停止 worker，同时让烘焙缓存失效。
     * 窗口关闭 / 节点删除时调用；幂等（重复调用不会重复写世界）。
     */
    public void clearAndStop() {
        stopWorker();
        discardInFlight();
        clearPlacedWorld();
        invalidateBakeState();
        active = false;
        lastNodeId = -1;
        resetTriggers();
        messageKey = null;
        messageArg = 0;
    }

    /** 仅停止 worker（不写世界；已放方块与已入 BakeCache 的帧保留；正在进行的烘焙取消）。 */
    public void shutdown() {
        stopWorker();
        cancelBakeJobInternal();
        discardInFlight();
        baking = false;
        bakePhase = 0;
        playback = bakeCache.size() > 0;
        active = !placed.isEmpty();
    }

    /** 当前状态快照（永不返回 null）。 */
    public Status status() {
        boolean inFlight = hasInFlight();
        long elapsed = inFlight
                ? Math.max(0L, System.currentTimeMillis() - inFlightStartMs)
                : computeMs;
        BakeJob job = activeBakeJob;
        int phase = baking ? (job != null ? job.phase : bakePhase) : 0;
        // 阶段化进度：Phase 1 显示已预计算几何帧数，Phase 2 显示已入缓存帧数
        int done = bakeDone;
        if (baking && phase == 1 && job != null) {
            done = job.geomDone.get();
        }
        return new Status(active, inFlight, elapsed, blocks, computeMs, applyMs, updates,
                messageKey, messageArg,
                baking, done, bakeTotal, bakeCache.size(), playback, phase);
    }

    /** 是否有已提交但尚未应用/作废的请求（worker 队列里还有最新请求也算）。 */
    private boolean hasInFlight() {
        return lastSubmittedSeq > lastAppliedSeq || pending.get() != null;
    }

    // ==================================================================
    // 主线程：轮询/应用/清理
    // ==================================================================

    /** 取回 worker 结果并按序号过滤；丢弃过期结果。 */
    private void pollCompleted() {
        Completed c = completed.getAndSet(null);
        if (c == null) {
            return;
        }
        if (c.seq() != lastSubmittedSeq || c.seq() <= lastAppliedSeq) {
            // 过期：期间已提交更新的请求（或已清理），结果作废
            return;
        }
        lastAppliedSeq = c.seq();
        applyNativeOut(c.out());
    }

    private void applyNativeOut(GeoVoxelBackend.NativeOut out) {
        if (out == null) {
            return;
        }
        computeMs = out.elapsedMs();
        if (out.errorKey() != null) {
            // 计算失败：世界保持现状，仅把失败原因显示到状态栏
            messageKey = out.errorKey();
            messageArg = 0;
            active = true;
            return;
        }
        applyProtocol(out.protocol());
    }

    /** 解析协议 → 脏差量 → 一次性提交（主线程）。 */
    private void applyProtocol(int[] protocol) {
        long t0 = System.nanoTime();
        try {
            Map<Long, BlockState> next = GeoVoxelBackend.protocolBlocks(protocol);

            // 先计数：单次改动过大时跳过该帧（不写世界、不产生历史）
            int changes = 0;
            for (Long pos : placed.keySet()) {
                if (!next.containsKey(pos)) {
                    changes++;
                }
            }
            for (Map.Entry<Long, BlockState> e : next.entrySet()) {
                BlockState old = placed.get(e.getKey());
                if (old == null || !old.equals(e.getValue())) {
                    changes++;
                }
            }
            if (changes > DIFF_LIMIT) {
                messageKey = KEY_CHANGES_TOO_MANY;
                messageArg = changes;
                return;
            }
            if (changes == 0) {
                // 世界无变化：不构建区域、不产生历史记录
                messageKey = null;
                messageArg = 0;
                active = true;
                return;
            }

            // 合成一个区域：删除侧写 AIR，新增/变化侧写新状态
            ChunkedBlockRegion delta = new ChunkedBlockRegion();
            BlockState air = GeoVoxelBackend.airState();
            for (Long pos : placed.keySet()) {
                if (!next.containsKey(pos)) {
                    delta.addBlock(GeoVoxelBackend.unpackX(pos), GeoVoxelBackend.unpackY(pos),
                            GeoVoxelBackend.unpackZ(pos), air);
                }
            }
            for (Map.Entry<Long, BlockState> e : next.entrySet()) {
                BlockState old = placed.get(e.getKey());
                if (old == null || !old.equals(e.getValue())) {
                    long pos = e.getKey();
                    delta.addBlock(GeoVoxelBackend.unpackX(pos), GeoVoxelBackend.unpackY(pos),
                            GeoVoxelBackend.unpackZ(pos), e.getValue());
                }
            }
            if (!delta.isEmpty()) {
                GeoVoxelBackend.pushRegion(delta, I18n.get(HISTORY_TITLE_KEY));
                updates++;
            }
            placed = next;
            blocks = placed.size();
            messageKey = null;
            messageArg = 0;
            active = true;
        } catch (Throwable t) {
            // 应用期异常（Axiom 提交/状态解析）：保持旧 placed，仅报错，避免状态半更新
            messageKey = KEY_VOXEL_FAILED;
            messageArg = 0;
        } finally {
            applyMs = (System.nanoTime() - t0) / 1_000_000L;
        }
    }

    /** 清掉本协调器放过的全部方块（一条历史记录）；placed 为空时为空操作。 */
    private void clearPlacedWorld() {
        if (placed.isEmpty()) {
            return;
        }
        try {
            ChunkedBlockRegion air = GeoVoxelBackend.airRegion(placed);
            GeoVoxelBackend.pushRegion(air, I18n.get(HISTORY_TITLE_KEY));
            updates++;
        } catch (Throwable t) {
            messageKey = KEY_VOXEL_FAILED;
            messageArg = 0;
        } finally {
            // 无论提交成功与否都清本地记录：避免后续 tick 反复尝试写同一批 AIR
            placed = new HashMap<>();
            blocks = 0;
        }
    }

    // ==================================================================
    // 两阶段烘焙 + 缓存回放（内部实现，渲染线程）
    // ==================================================================

    /**
     * 主线程每 tick 驱动烘焙：排空 Phase 2 结果队列 → 写入 {@link BakeCache}；观测 job 状态推进阶段/收尾。
     * <b>不写世界</b>（烘焙期间世界保持原样），也不提交 live 请求 —— 这是两阶段批处理的核心收益。
     */
    private void tickBake() {
        BakeJob job = activeBakeJob;
        if (job == null) {
            // 任务已被取消/清理但 baking 标志残留：兜底收尾
            baking = false;
            bakePhase = 0;
            return;
        }
        // Phase 2 结果：主线程逐个塞进帧缓存（不做任何 BlockState/Axiom 调用）
        BakeItem item;
        while ((item = job.results.poll()) != null) {
            GeoVoxelBackend.NativeOut out = item.out();
            if (out == null || out.errorKey() != null) {
                stopBakeWithMessage(job, out == null ? KEY_VOXEL_FAILED : out.errorKey(), 0);
                return;
            }
            if (!bakeCache.put(item.frame(), out.protocol())) {
                stopBakeWithMessage(job, KEY_BAKE_CACHE_FULL, 0);
                return;
            }
            bakeDone++;
        }
        if (job.errorKey != null) {
            stopBakeWithMessage(job, job.errorKey, 0);
            return;
        }
        if (job.finished) {
            completeBake(job);
            return;
        }
        // 阶段/进度只读 job 的 volatile 字段（Phase 1 进度另见 status() 的 geomDone）
        bakePhase = job.phase;
    }

    /**
     * worker 端：执行两阶段烘焙（本方法只在 worker 线程运行，主线程不阻塞）。
     *
     * <p>Phase 1 逐帧图求值 + 三角汤展开（较快）；Phase 2 逐帧 FFM 体素化并把结果推入并发队列（较慢）。
     * 两阶段之间不写世界、不碰 MC/Axiom/BlockState。
     */
    private void runBakeJob(BakeJob job) {
        try {
            // ---- Phase 1：几何预计算 ----
            job.phase = 1;
            GeoNode node = findVoxelNode(job.graph);
            if (node == null) {
                job.errorKey = KEY_NO_GEOMETRY;
                return;
            }
            BakeSoupCache soups = new BakeSoupCache();
            soups.reset();
            for (int i = 0; i < job.total; i++) {
                if (job.cancel || workerStop) {
                    return;
                }
                int frame = job.frameAt(i);
                EvalResult eval;
                try {
                    eval = job.evaluator.evaluate(job.graph, FrameContext.of((double) frame, job.fps, 0L));
                } catch (Throwable t) {
                    job.errorKey = KEY_VOXEL_FAILED;
                    return;
                }
                TriangleSoup soup = buildSoup(job.graph, eval, node);
                if (!soups.put(frame, soup)) {
                    // 顶点/三角超限：停止烘焙并把错误键交给主线程显示
                    job.errorKey = KEY_BAKE_GEOMETRY_FULL;
                    return;
                }
                job.geomDone.incrementAndGet();
            }
            if (job.cancel || workerStop) {
                return;
            }
            job.soups = soups;

            // ---- Phase 2：批量体素化（结果进并发队列，由主线程存入 BakeCache） ----
            job.phase = 2;
            for (Integer frameObj : soups.frames()) {
                if (job.cancel || workerStop) {
                    return;
                }
                int frame = frameObj;
                TriangleSoup soup = soups.get(frame);
                GeoVoxelBackend.NativeOut out;
                if (soup == null || soup.isEmpty()) {
                    // 空几何帧 → 空协议（回放时清空该帧），无需 FFM 调用
                    out = new GeoVoxelBackend.NativeOut(new int[0], 0L, null);
                } else {
                    try {
                        out = GeoVoxelBackend.compute(soup, job.variantMask, job.eps);
                    } catch (Throwable t) {
                        out = new GeoVoxelBackend.NativeOut(null, 0L, KEY_VOXEL_FAILED);
                    }
                }
                job.results.add(new BakeItem(frame, out));
            }
            job.finished = true;
        } finally {
            job.soups = null; // Phase 2 结束/取消/失败：清引用释放几何缓存内存
        }
    }

    /** 对一帧求值结果展开三角汤（几何为空/展开异常 → 空 soup，回放时该帧清空）。 */
    private static TriangleSoup buildSoup(GeoGraph graph, EvalResult eval, GeoNode node) {
        GeometrySet geometry = resolveGeometry(graph, eval, node);
        if (geometry == null || geometry.isEmpty()) {
            return TriangleSoup.of(GeometrySet.empty(), null);
        }
        float[] offset = resolveOffset(graph, eval, node);
        try {
            return TriangleSoup.of(geometry, offset);
        } catch (Throwable t) {
            return TriangleSoup.of(GeometrySet.empty(), null);
        }
    }

    /** 烘焙完成：进入回放模式（有缓存时），清空瞬时告警。 */
    private void completeBake(BakeJob job) {
        if (activeBakeJob == job) {
            activeBakeJob = null;
        }
        if (bakeJob == job) {
            bakeJob = null;
        }
        baking = false;
        bakePhase = 0;
        playback = bakeCache.size() > 0;
        lastPlaybackFrame = Integer.MIN_VALUE; // 下一帧立刻应用当前时间轴帧的缓存
        messageKey = null;
        messageArg = 0;
    }

    /** 停止烘焙但保留已入缓存帧（回放仍可用），显示指定告警（缓存满/几何超限/原生失败等）。 */
    private void stopBakeWithMessage(BakeJob job, String key, int arg) {
        if (job != null) {
            job.cancel = true; // 让 worker 尽快退出（Phase 1/2 每帧检查）
        }
        if (activeBakeJob == job) {
            activeBakeJob = null;
        }
        if (bakeJob == job) {
            bakeJob = null;
        }
        baking = false;
        bakePhase = 0;
        playback = bakeCache.size() > 0;
        lastPlaybackFrame = Integer.MIN_VALUE;
        messageKey = key;
        messageArg = arg;
    }

    /** 烘焙期间图被编辑：取消 worker、清空两个失效缓存（旧图帧不能用于新图回放）。 */
    private void abortBakeGraphChanged() {
        cancelBakeJobInternal();
        discardInFlight();
        baking = false;
        bakePhase = 0;
        bakeCache.clear();
        playback = false;
        bakeDone = 0;
        bakeTotal = 0;
        lastPlaybackFrame = Integer.MIN_VALUE;
        messageKey = KEY_BAKE_GRAPH_CHANGED;
        messageArg = 0;
    }

    /** 节点删除/禁用/关窗/换节点：让烘焙与回放状态整体失效（不写世界）。 */
    private void invalidateBakeState() {
        cancelBakeJobInternal();
        baking = false;
        bakePhase = 0;
        bakeCache.clear();
        playback = false;
        bakeDone = 0;
        bakeTotal = 0;
        lastPlaybackFrame = Integer.MIN_VALUE;
    }

    /**
     * 回放：非烘焙且缓存有效时，当前整数帧命中缓存 → 直接 applyProtocol（无 worker）。
     *
     * @return true = 本帧已由回放处理（调用方不再走实时路径）
     */
    private boolean updatePlayback(GeoGraph graph, FrameContext frame, boolean live) {
        if (baking) {
            return false;
        }
        if (bakeCache.size() == 0) {
            playback = false;
            return false;
        }
        if (!bakeCache.matches(graph.structureHash())) {
            // 图被编辑：缓存整体失效（回放旧帧会与当前图不一致）
            bakeCache.clear();
            playback = false;
            bakeDone = 0;
            bakeTotal = 0;
            lastPlaybackFrame = Integer.MIN_VALUE;
            return false;
        }
        int f = frame.frameInt();
        int[] cached = bakeCache.frame(f);
        if (cached != null) {
            playback = true;
            if (f != lastPlaybackFrame) {
                // 同一帧不重复应用；只有帧号变化才写世界（脏差量保证只提交差异方块）
                lastPlaybackFrame = f;
                // 回放成功落地会清空状态栏告警（applyProtocol 的既有行为）；烘焙阶段的终止性告警
                // （缓存满/图改/原生失败等）属于「本次烘焙结果」，需要保留到用户下一次操作。
                String keepKey = messageKey;
                int keepArg = messageArg;
                applyProtocol(cached);
                if (keepKey != null && persistentBakeMessage(keepKey)) {
                    messageKey = keepKey;
                    messageArg = keepArg;
                }
            }
            return true;
        }
        // 当前帧不在缓存
        lastPlaybackFrame = Integer.MIN_VALUE;
        if (!live) {
            playback = true;
            messageKey = KEY_BAKE_FRAME_MISSING;
            messageArg = f;
            return true; // live=false：不回退实时重建，仅提示该帧未烘焙
        }
        playback = false; // live=true：回退现有实时重建路径
        return false;
    }

    /** 是否为「烘焙结果类」终止告警（回放落地不应把它清掉）。 */
    private static boolean persistentBakeMessage(String key) {
        return KEY_BAKE_CACHE_FULL.equals(key)
                || KEY_BAKE_GEOMETRY_FULL.equals(key)
                || KEY_BAKE_GRAPH_CHANGED.equals(key)
                || KEY_VOXEL_FAILED.equals(key)
                || KEY_NATIVE_UNAVAILABLE.equals(key)
                || KEY_TOO_LARGE.equals(key);
    }

    // ==================================================================
    // worker
    // ==================================================================

    /** 懒启动单线程 daemon worker（只在渲染线程调用）。 */
    private void ensureWorker() {
        if (workerThread != null && workerThread.isAlive()) {
            // 旧 worker 正在退出（clearAndStop/shutdown 后）：本帧不重启，等它自然结束
            return;
        }
        workerStop = false;
        Thread t = new Thread(this::workerLoop, WORKER_NAME);
        t.setDaemon(true);
        workerThread = t;
        t.start();
    }

    private void workerLoop() {
        while (!workerStop) {
            Request req;
            BakeJob job;
            synchronized (workerLock) {
                while (!workerStop && pending.get() == null && bakeJob == null) {
                    try {
                        workerLock.wait();
                    } catch (InterruptedException e) {
                        if (workerStop) {
                            return;
                        }
                    }
                }
                if (workerStop) {
                    return;
                }
                // 烘焙任务优先（烘焙期间主线程禁止 live 提交，正常不会同时有两者）
                job = bakeJob;
                if (job != null) {
                    // 先发布 running 再清 bakeJob：主线程任何时刻至少能在其中一个字段看到当前任务
                    runningBakeJob = job;
                    bakeJob = null;
                }
                req = job == null ? pending.getAndSet(null) : null;
            }
            if (job != null) {
                try {
                    runBakeJob(job); // 两阶段都在本线程：Phase 1 几何 + Phase 2 体素化
                } finally {
                    if (runningBakeJob == job) {
                        runningBakeJob = null;
                    }
                }
                continue;
            }
            if (req == null) {
                continue;
            }
            GeoVoxelBackend.NativeOut out;
            try {
                // 只做 FFM 纯计算；本调用内没有任何 MC/Axiom/BlockState 访问
                out = GeoVoxelBackend.compute(req.soup(), req.variantMask(), req.eps());
            } catch (Throwable t) {
                out = new GeoVoxelBackend.NativeOut(null, 0L, KEY_VOXEL_FAILED);
            }
            if (workerStop) {
                return; // 停止中：丢弃本次结果，不写结果槽
            }
            completed.set(new Completed(req.seq(), out));
        }
    }

    private void stopWorker() {
        workerStop = true;
        pending.set(null);
        completed.set(null);
        synchronized (workerLock) {
            workerLock.notifyAll();
        }
        Thread t = workerThread;
        if (t != null) {
            t.interrupt(); // FFM 计算不可中断；interrupt 只用于唤醒 wait()，线程是 daemon，自然退出
        }
    }

    /** 作废在途/待处理请求（序号自增使所有旧结果过期，并视为已消费以便 inFlight 归位）。 */
    private void discardInFlight() {
        pending.set(null);
        completed.set(null);
        lastSubmittedSeq++;
        lastAppliedSeq = lastSubmittedSeq;
    }

    // ==================================================================
    // 节点/输入解析
    // ==================================================================

    private static GeoNode findVoxelNode(GeoGraph graph) {
        for (GeoNode n : graph.nodes) {
            if (GeoNodeTypeIds.VOXELIZE_WORLD.equals(n.typeId)) {
                return n;
            }
        }
        return null;
    }

    /** 取 voxelize_world 的 geometry 输入（连线上游输出）；失败时回退求值器的图输出。 */
    private static GeometrySet resolveGeometry(GeoGraph graph, EvalResult result, GeoNode node) {
        SocketValue v = upstreamValue(graph, result, node.id, "geometry");
        GeometrySet g = asSingleGeometry(v);
        if (g != null) {
            return g;
        }
        // 兜底：voxelize_world 带 OUTPUT 选项，求值器会把它的 geometry 输入当作图输出；
        // 万一上游节点输出未被记录进 nodeOutputs（如被跳过），这时仍能拿到同一份几何。
        if (result.outputNodeId() == node.id && result.output() != null) {
            return result.output();
        }
        return null;
    }

    /** 取 offset 输入（连线上游输出优先，其次节点 props 的内嵌控件值，默认 0）。 */
    private static float[] resolveOffset(GeoGraph graph, EvalResult result, GeoNode node) {
        SocketValue v = upstreamValue(graph, result, node.id, "offset");
        if (v != null && !v.isField() && !v.isMulti()) {
            try {
                return v.asVec3();
            } catch (RuntimeException ignored) {
                // 类型不是数值（理论上不应发生）：回退 props 默认值
            }
        }
        return node.vec3Prop("offset", 0f, 0f, 0f);
    }

    /** 解析某输入端口最后一条可解析连线的上游值（与求值器「最后连接优先」一致）。 */
    private static SocketValue upstreamValue(GeoGraph graph, EvalResult result, int toNodeId, String portId) {
        List<GeoLink> links = graph.linksInto(toNodeId, portId);
        for (int i = links.size() - 1; i >= 0; i--) {
            GeoLink link = links.get(i);
            if (link == null || link.fromNode == toNodeId) {
                continue;
            }
            SocketValue[] outs = result.nodeOutputs().get(link.fromNode);
            if (outs == null) {
                continue;
            }
            GeoNode fromNode = graph.node(link.fromNode);
            if (fromNode == null) {
                continue;
            }
            NodeDef fromDef = GeoNodeRegistry.defOf(fromNode.typeId);
            int outIndex = fromDef.outputIndex(link.fromPortId);
            if (outIndex < 0 || outIndex >= outs.length) {
                continue;
            }
            SocketValue v = outs[outIndex];
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    /** 上游值 → 单一 GeometrySet（MULTI 取第一个非空分量；非几何返回 null）。 */
    private static GeometrySet asSingleGeometry(SocketValue v) {
        if (v == null || v.type() != SocketType.GEOMETRY) {
            return null;
        }
        if (v.isMulti()) {
            for (SocketValue part : v.asMulti()) {
                GeometrySet g = asSingleGeometry(part);
                if (g != null && !g.isEmpty()) {
                    return g;
                }
            }
            return null;
        }
        return v.asGeometry();
    }

    // ==================================================================
    // 属性读取（默认值优先取 NodeDef.widgets()，避免节点定义与协调器两处漂移）
    // ==================================================================

    private static Object widgetDefault(NodeDef def, String propKey) {
        if (def == null) {
            return null;
        }
        for (WidgetSpec w : def.widgets()) {
            if (w.propKey().equals(propKey)) {
                return w.defaultValue();
            }
        }
        return null;
    }

    private static boolean boolProp(GeoNode node, NodeDef def, String key, boolean fallback) {
        Object raw = node.props.get(key);
        Boolean parsed = toBool(raw);
        if (parsed != null) {
            return parsed;
        }
        Boolean widget = toBool(widgetDefault(def, key));
        return widget != null ? widget : fallback;
    }

    private static int intProp(GeoNode node, NodeDef def, String key, int fallback) {
        Object raw = node.props.get(key);
        Integer parsed = toInt(raw);
        if (parsed != null) {
            return parsed;
        }
        Integer widget = toInt(widgetDefault(def, key));
        return widget != null ? widget : fallback;
    }

    private static float floatProp(GeoNode node, NodeDef def, String key, float fallback) {
        Object raw = node.props.get(key);
        Float parsed = toFloat(raw);
        if (parsed != null) {
            return parsed;
        }
        Float widget = toFloat(widgetDefault(def, key));
        return widget != null ? widget : fallback;
    }

    private static Boolean toBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.floatValue() != 0f;
        return null;
    }

    private static Integer toInt(Object v) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof Boolean b) return b ? 1 : 0;
        return null;
    }

    private static Float toFloat(Object v) {
        if (v instanceof Number n) return n.floatValue();
        if (v instanceof Boolean b) return b ? 1f : 0f;
        return null;
    }

    private static int clampInt(int v, int min, int max) {
        return v < min ? min : Math.min(v, max);
    }

    private static float clampFloat(float v, float min, float max) {
        return v < min ? min : Math.min(v, max);
    }

    // ==================================================================
    // 几何快照哈希（仅 live=false 用；直接对「解析出的输入几何」求内容哈希）
    // ==================================================================

    private static long hashGeometrySet(GeometrySet g, int depth) {
        long h = 1125899906842597L;
        if (g == null || depth > 8) {
            return h;
        }
        Mesh mesh = g.mesh();
        if (mesh != null && !mesh.isEmpty()) {
            h = 31L * h + mesh.vertexCount();
            h = 31L * h + mesh.edgeCount();
            h = 31L * h + mesh.faceCount();
            h = hashFloats(h, mesh.positionsRaw());
            h = hashInts(h, mesh.cornerVertsRaw());
            h = hashInts(h, mesh.faceOffsetsRaw());
        }
        Instances instances = g.instances();
        if (instances != null && !instances.isEmpty()) {
            h = 31L * h + instances.count();
            for (Instances.Instance inst : instances.entries()) {
                float[] raw = inst.transform().raw();
                h = hashFloats(h, raw);
                h = 31L * h + hashGeometrySet(inst.source(), depth + 1);
            }
        }
        PointCloud points = g.points();
        if (points != null && !points.isEmpty()) {
            h = 31L * h + points.count();
            h = hashFloats(h, points.positionsRaw());
        }
        return h;
    }

    private static long hashFloats(long h, float[] values) {
        if (values == null) {
            return h;
        }
        h = 31L * h + values.length;
        for (float v : values) {
            h = 31L * h + Float.floatToIntBits(v);
        }
        return h;
    }

    private static long hashInts(long h, int[] values) {
        if (values == null) {
            return h;
        }
        h = 31L * h + values.length;
        for (int v : values) {
            h = 31L * h + v;
        }
        return h;
    }

    // ==================================================================
    // 触发状态
    // ==================================================================

    private void resetTriggers() {
        lastSubmittedFrameKey = Integer.MIN_VALUE;
        lastSubmitMs = 0L;
        lastLiveToken = 0L;
        lastLiveGraphHash = 0L;
        triggerPrimed = false;
    }
}
