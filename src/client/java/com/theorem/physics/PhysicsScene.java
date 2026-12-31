package com.theorem.physics;

import com.github.quickhull3d.Point3d;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.List;

/**
 * 刚体物理场景：保存当前/上一步状态，用固定 120 Hz 步长推进，并为渲染提供位姿插值。
 *
 * <p>每个固定步前从 Minecraft 世界查询方块碰撞盒（{@link PhysicsWorld}，按当前速度与
 * 查询时长外扩）；常规帧率下整帧只查询一次，若固定步内刚体-刚体碰撞把扫掠速率抬高
 * （轻体可能被弹到约 3 倍速）或所需余量超过上限，则按剩余步数重新查询，避免漏掉实际
 * 碰撞路径上的方块。之后按固定子步调用 {@link PhysicsBinding#stepTraced} 更新所有刚体，
 * 并保留最后一步的 CCD 子步轨迹供线框渲染采样。场景不写世界，也不持有 Rust 侧对象。
 */
public final class PhysicsScene {

    /** 固定模拟步长（秒）。 */
    public static final double FIXED_STEP_SECONDS = 1.0 / 120.0;
    /** 单帧最多补的子步数，防止卡顿后螺旋追帧。 */
    private static final int MAX_SUBSTEPS_PER_FRAME = 8;
    /** 单个固定步因碰撞超速而回滚重查的最大尝试次数（超过后接受最后结果）。 */
    private static final int MAX_ROLLBACK_ATTEMPTS = 4;
    /** 单帧计入的最大墙钟时间（秒）。 */
    private static final double MAX_FRAME_SECONDS = 0.1;

    private final List<RigidBodySpec> specs;
    private final int bodyCount;
    /** 所有刚体的复合碰撞体部件拼接（每项 7 个 float：中心、尺寸、类型）。 */
    private final float[] collisionParts;
    private final float[] acceleration = new float[3];
    private float linearDamping;
    private float angularDamping;
    private float worldFriction;
    private float worldRestitution;

    /** 当前状态（最后一次固定子步之后）；数组不可变，步进时整体替换。 */
    private float[] state;
    /** 最近一次固定子步之前的状态，用于渲染插值。 */
    private float[] previous;
    /**
     * 最近一次固定步内部的 CCD 子步轨迹（Rust traced FFI 返回）；null 或样本数<2 时
     * 渲染回退到 previous→state 的线性位置/slerp 插值。
     * 布局：trace[0]=样本数；每个样本 = 时间分数 + bodyCount×13 个 f32（位置/四元数/线速度/角速度）。
     */
    private float[] lastTrace;
    private int traceSampleCount;
    /**
     * 最近一次固定步轨迹末样本的时间分数（实际推进时间 / 固定步长）。正常为 1；CCD 子步
     * 预算耗尽（时间膨胀）时小于 1，渲染时把步内采样时间按比例压缩到 [0, span]，使慢放
     * 均匀分布在整个固定步内而不是在步末停住。
     */
    private float traceTimeSpan = 1.0f;
    /** 每个刚体独立保存的睡眠期世界碰撞盒基线（按下标）；用于方块变化唤醒。 */
    private float[][] sleepingWorldBoxesByBody;
    private boolean paused = false;
    private long lastNanos = -1L;
    /** 最近一次固定步完成后的模拟时间（秒）。物理状态最多比渲染目标领先一个固定步。 */
    private double simTime = 0.0;
    /** 按墙钟累积的渲染目标时间（秒）。线框始终采样目标时刻（或暂停时的最新状态）。 */
    private double renderTarget = 0.0;
    private float interpolationAlpha = 1.0f;
    private int fixedSteps = 0;
    private String lastError = null;

    public PhysicsScene(
        List<RigidBodySpec> specs,
        float[] acceleration,
        float linearDamping,
        float angularDamping,
        float worldFriction,
        float worldRestitution
    ) {
        if (specs == null || specs.isEmpty()) {
            throw new IllegalArgumentException("物理场景至少需要一个刚体");
        }
        this.specs = new ArrayList<>(specs);
        this.bodyCount = this.specs.size();
        this.sleepingWorldBoxesByBody = new float[this.bodyCount][];
        this.collisionParts = buildCollisionParts(this.specs);
        this.state = buildInitialState(this.specs);
        this.previous = this.state;
        updateTuning(acceleration, linearDamping, angularDamping, worldFriction, worldRestitution);
    }

    private static float[] buildCollisionParts(List<RigidBodySpec> specs) {
        int total = 0;
        for (RigidBodySpec spec : specs) total += spec.collisionParts.length;
        float[] parts = new float[total];
        int offset = 0;
        for (RigidBodySpec spec : specs) {
            System.arraycopy(spec.collisionParts, 0, parts, offset, spec.collisionParts.length);
            offset += spec.collisionParts.length;
        }
        return parts;
    }

    private static float[] buildInitialState(List<RigidBodySpec> specs) {
        float[] result = new float[specs.size() * PhysicsBinding.BODY_STRIDE];
        int partOffset = 0;
        for (int i = 0; i < specs.size(); i++) {
            RigidBodySpec spec = specs.get(i);
            int base = i * PhysicsBinding.BODY_STRIDE;
            System.arraycopy(spec.position, 0, result, base, 3);
            System.arraycopy(spec.orientation, 0, result, base + 3, 4);
            System.arraycopy(spec.halfExtents, 0, result, base + 7, 3);
            System.arraycopy(spec.initialLinearVelocity, 0, result, base + 10, 3);
            System.arraycopy(spec.initialAngularVelocity, 0, result, base + 13, 3);
            result[base + 16] = spec.mass;
            result[base + 17] = spec.restitution;
            result[base + 18] = spec.friction;
            result[base + 19] = 0.0f;
            result[base + 20] = 0.0f;
            // body[22]/[23] 是部件记录序号/条数（凸包记录算 1 条），不是 f32 长度。
            int partCount = ColliderParts.count(spec.collisionParts);
            result[base + 21] = spec.colliderType;
            result[base + 22] = spec.colliderType == RigidBodySpec.COLLIDER_COMPOUND ? partOffset : 0;
            result[base + 23] = spec.colliderType == RigidBodySpec.COLLIDER_COMPOUND ? partCount : 0;
            result[base + 24] = spec.isStatic ? 1.0f : 0.0f;
            partOffset += partCount;
        }
        return result;
    }

    /**
     * 更新可通过控制页实时调整的全局参数。加速度改变时唤醒所有休眠刚体，
     * 让它们对新重力作出反应；阻尼/地面材质只影响后续子步。
     */
    public void updateTuning(
        float[] newAcceleration,
        float newLinearDamping,
        float newAngularDamping,
        float newWorldFriction,
        float newWorldRestitution
    ) {
        if (newAcceleration == null || newAcceleration.length != 3) {
            throw new IllegalArgumentException("acceleration 必须包含 3 个 float");
        }
        boolean accelerationChanged = false;
        for (int i = 0; i < 3; i++) {
            if (Math.abs(this.acceleration[i] - newAcceleration[i]) > 1.0e-6f) {
                accelerationChanged = true;
            }
            this.acceleration[i] = newAcceleration[i];
        }
        this.linearDamping = Math.max(0.0f, newLinearDamping);
        this.angularDamping = Math.max(0.0f, newAngularDamping);
        this.worldFriction = Math.max(0.0f, newWorldFriction);
        this.worldRestitution = Math.max(0.0f, Math.min(1.0f, newWorldRestitution));
        if (accelerationChanged) {
            wakeAll();
        }
    }

    /** 清除所有刚体的休眠状态与计时器（重置/改变重力时使用）。 */
    public void wakeAll() {
        float[] copy = state.clone();
        for (int i = 0; i < bodyCount; i++) {
            int base = i * PhysicsBinding.BODY_STRIDE;
            copy[base + 19] = 0.0f;
            copy[base + 20] = 0.0f;
        }
        state = copy;
    }

    /**
     * 固定当前姿态：所有动态刚体立刻变为不可动静态碰撞体，速度清零、位置保留。
     * 之后仍可通过 {@link #unfreezeAll()} 恢复为动态（从当前姿态、零速度继续）。
     */
    public void freezeAll() {
        setAllStatic(true);
    }

    /** 解除所有刚体的静态固定，速度清零并以动态刚体从当前姿态继续。 */
    public void unfreezeAll() {
        setAllStatic(false);
    }

    private void setAllStatic(boolean fixed) {
        float[] copy = state.clone();
        for (int i = 0; i < bodyCount; i++) {
            int base = i * PhysicsBinding.BODY_STRIDE;
            copy[base + 10] = 0.0f;
            copy[base + 11] = 0.0f;
            copy[base + 12] = 0.0f;
            copy[base + 13] = 0.0f;
            copy[base + 14] = 0.0f;
            copy[base + 15] = 0.0f;
            copy[base + 19] = 0.0f;
            copy[base + 20] = 0.0f;
            copy[base + 24] = fixed ? 1.0f : 0.0f;
        }
        state = copy;
        previous = state;
        lastTrace = null;
        traceSampleCount = 0;
        traceTimeSpan = 1.0f;
        java.util.Arrays.fill(sleepingWorldBoxesByBody, null);
        renderTarget = simTime;
        interpolationAlpha = 1.0f;
        lastNanos = -1L;
    }

    /** 是否处于暂停状态（含原生错误导致的冻结）。 */
    public boolean isPaused() {
        return paused;
    }

    /**
     * 暂停或继续。由用户继续时丢弃累计的零碎时间并重置帧计时，
     * 避免暂停期间墙钟时间被一次性补进模拟。
     */
    public void setPaused(boolean paused) {
        if (this.paused == paused) {
            return;
        }
        this.paused = paused;
        lastNanos = -1L;
        if (!paused && lastError == null) {
            previous = state;
            lastTrace = null;
            traceSampleCount = 0;
            traceTimeSpan = 1.0f;
            // 注意：不要清空 sleepingWorldBoxesByBody——暂停期间世界方块可能被改动，
            // 保留基线才能在恢复后的第一帧检测到并唤醒受影响睡眠体。
            renderTarget = simTime;
            interpolationAlpha = 1.0f;
        }
    }

    /**
     * 世界碰撞盒查询回调：传入当前刚体状态、本次查询需要覆盖的时间范围（秒）与扫掠速率
     * 下界（米/秒，通常为 0；回滚重算时为碰撞后实测速率），返回紧凑排列的 AABB 数组
     * （每盒 6 个 float）。生产路径由 {@link PhysicsWorld#collectBoxes} 实现；抽出回调
     * 是为了让自动化探针能驱动与生产完全相同的调度/重查/回滚逻辑。
     */
    @FunctionalInterface
    public interface WorldBoxQuery {
        float[] collect(float[] state, double horizonSeconds, double minMotionRate);
    }

    /**
     * 用墙钟时间累积固定步长并推进。必须在渲染线程调用；第一帧只初始化计时。
     *
     * <p>时间调度采用“一个固定步前瞻 + 按当前目标时间插值”：始终把模拟推进到
     * {@code simTime ≥ renderTarget}（最多超前一个固定步），再在最近完成的一步
     * {@code [previous(simTime−dt), state(simTime)]} 上按
     * {@code alpha = 1 − (simTime − renderTarget)/dt} 采样。因此线框表示的正是
     * **当前累积时间**的位姿，没有传统“落后一个固定步”的插值延迟；当 alpha<1 时
     * 用该步的 CCD 子步轨迹在固定步内部精确定位。代价是物理状态最多领先渲染目标
     * 一个固定步（≤1/120 s），对预览无副作用；暂停/继续/固定会把目标对齐到当前状态。
     * 若某固定步因 CCD 子步预算耗尽只推进了部分时间（轨迹末时间分数 &lt; 1），线框
     * 仍按名义固定步采样，但把采样时间按该分数压缩，使整个实际位移均匀呈现在一步内。
     *
     * @param level 当前客户端世界；在固定步前按刚体包围盒查询碰撞方块
     */
    public void advance(Level level) {
        if (paused || lastError != null || level == null) {
            return;
        }
        long now = System.nanoTime();
        if (lastNanos < 0L) {
            lastNanos = now;
            return;
        }
        double frameSeconds = (now - lastNanos) * 1.0e-9;
        lastNanos = now;
        if (!(frameSeconds > 0.0)) {
            return;
        }
        advance(frameSeconds, (currentState, horizon, minRate) ->
            PhysicsWorld.collectBoxes(level, currentState, horizon, acceleration, minRate));
    }

    /**
     * 按给定帧时长推进模拟，不读取墙钟、不直接访问世界（世界盒由 {@code worldBoxQuery}
     * 提供）。与 {@link #advance(Level)} 共用同一套调度、重查与轨迹采样逻辑，供探针
     * 直接驱动生产代码。
     *
     * <p>世界查询按需覆盖若干固定步：所需余量超过 {@link PhysicsWorld#MAX_SWEPT_MARGIN}
     * 时自动缩短单次查询覆盖的步数（极端加速度/速度下逐步重查）。每个固定步完成后做
     * **覆盖性检查**：以查询时的位置与余量为基准，若某刚体的位移加上剩余覆盖步数内按
     * 当前扫掠速率可能产生的位移会超出查询余量（典型原因：刚体-刚体碰撞把轻体弹到远超
     * 查询时的速率），则回滚到步前状态、以碰撞后的实测速率为下界扩大余量、重新查询并
     * 确定性地重做该步（最多 {@value #MAX_ROLLBACK_ATTEMPTS} 次）。因此 120/144/165fps
     * 的单步帧也能在同一步内发现步中弹射路径上的墙/地面；常规运动（含重力加速与自由
     * 翻滚）都满足余量，不会触发回滚，重力下落仍是一帧一次查询。
     *
     * @param frameSeconds 本次推进的帧时长（秒）；非正数忽略
     * @param worldBoxQuery 世界碰撞盒提供者
     */
    public void advance(double frameSeconds, WorldBoxQuery worldBoxQuery) {
        if (paused || lastError != null || worldBoxQuery == null || !(frameSeconds > 0.0)) {
            return;
        }
        renderTarget += Math.min(frameSeconds, MAX_FRAME_SECONDS);

        int stepsToRun = PhysicsTime.stepsToCatchUp(
            renderTarget, simTime, FIXED_STEP_SECONDS, MAX_SUBSTEPS_PER_FRAME);
        if (stepsToRun <= 0) {
            interpolationAlpha = PhysicsTime.interpolationAlpha(
                renderTarget, simTime, FIXED_STEP_SECONDS);
            wakeSleepingOnWorldChange(worldBoxQuery);
            return;
        }

        float[] worldBoxes = null;
        float[] queryState = null;
        double queryMargin = 0.0;
        boolean queryClamped = false;
        int coveredUntil = 0;
        double rateFloor = 0.0;
        for (int substep = 0; substep < stepsToRun; substep++) {
            int attempts = 0;
            while (true) {
                if (worldBoxes == null || substep >= coveredUntil) {
                    double effectiveRate = Math.max(PhysicsWorld.maxMotionRate(state), rateFloor);
                    int coveredSteps = stepsCoveredByQuery(stepsToRun - substep, effectiveRate);
                    double horizon = coveredSteps * FIXED_STEP_SECONDS;
                    try {
                        worldBoxes = worldBoxQuery.collect(state, horizon, effectiveRate);
                        if (worldBoxes == null) worldBoxes = new float[0];
                    } catch (RuntimeException e) {
                        pauseOnError(e);
                        return;
                    }
                    queryState = state;
                    queryMargin = PhysicsWorld.sweptMargin(
                        state, horizon, acceleration, effectiveRate);
                    queryClamped = PhysicsWorld.requiredSweptMargin(
                        state, horizon, acceleration, effectiveRate) > PhysicsWorld.MAX_SWEPT_MARGIN;
                    coveredUntil = substep + coveredSteps;
                }
                try {
                    if (substep + 1 < stepsToRun) {
                        // 只有最后一步的轨迹会被渲染使用；前面的步用普通入口，避免每步分配
                        // 最大 257 样本的轨迹缓冲（两者最终状态逐位一致，见 Rust/FFI 测试）。
                        float[] next = PhysicsBinding.step(
                            state, worldBoxes, collisionParts, buildParams());
                        previous = state;
                        state = next;
                    } else {
                        PhysicsBinding.TracedStep stepped = PhysicsBinding.stepTraced(
                            state, worldBoxes, collisionParts, buildParams());
                        float[] next = stepped.state;
                        previous = state;
                        state = next;
                        if (stepped.sampleCount >= 2) {
                            lastTrace = stepped.trace;
                            traceSampleCount = stepped.sampleCount;
                            traceTimeSpan = PhysicsTrace.lastTimeFraction(
                                stepped.trace, stepped.sampleCount, bodyCount);
                        } else {
                            lastTrace = null;
                            traceSampleCount = 0;
                            traceTimeSpan = 1.0f;
                        }
                    }
                } catch (RuntimeException e) {
                    pauseOnError(e);
                    return;
                }
                // 覆盖性检查：本步后的位移 + 剩余覆盖步数内按当前速率的可能位移是否仍
                // 在查询余量内。加速度位移由余量的 |a|T² 项覆盖、自由翻滚由 2× 速率项
                // 覆盖，所以只有碰撞把速率抬到超过余量假设时才会触发回滚。
                double remainingSeconds = Math.max(0, coveredUntil - substep - 1) * FIXED_STEP_SECONDS;
                boolean insufficient = false;
                for (int i = 0; i < bodyCount && !insufficient; i++) {
                    int base = i * PhysicsBinding.BODY_STRIDE;
                    double[] extNow = PhysicsWorld.aabbHalfExtents(state, i);
                    double[] extQuery = PhysicsWorld.aabbHalfExtents(queryState, i);
                    double rateAfter = PhysicsWorld.motionRate(state, i);
                    double future = rateAfter * remainingSeconds;
                    for (int axis = 0; axis < 3; axis++) {
                        // 查询范围 = 查询时 AABB + M，且对每个轴同时生效：中心位移、旋转造成
                        // 的 AABB 半尺寸增长、以及剩余覆盖步数内按当前速率的位移之和不能超过 M。
                        double displaced = Math.abs(state[base + axis] - queryState[base + axis]);
                        double extentGrowth = Math.abs(extNow[axis] - extQuery[axis]);
                        if (displaced + extentGrowth + future > queryMargin + 1.0e-3) {
                            insufficient = true;
                            break;
                        }
                    }
                }
                if (!insufficient || queryClamped || attempts >= MAX_ROLLBACK_ATTEMPTS) {
                    break;
                }
                // 回滚到步前状态，以碰撞后的实测速率为下界重新查询并重做本步（Rust 步进
                // 是确定性纯函数）。多次重试时速率下界只增不减。
                double boostedRate = PhysicsWorld.maxMotionRate(state);
                state = previous;
                lastTrace = null;
                traceSampleCount = 0;
                traceTimeSpan = 1.0f;
                rateFloor = Math.max(rateFloor, boostedRate);
                worldBoxes = null;
                attempts++;
            }
            rateFloor = 0.0;
            simTime += FIXED_STEP_SECONDS;
            fixedSteps++;
        }
        // 卡顿时丢弃补不回来的积压，避免下一次渲染继续螺旋追帧。
        if (simTime < renderTarget) {
            renderTarget = simTime;
        }
        interpolationAlpha = PhysicsTime.interpolationAlpha(
            renderTarget, simTime, FIXED_STEP_SECONDS);
        wakeSleepingOnWorldChange(worldBoxQuery);
    }

    /**
     * 当前状态下一次世界查询最多能覆盖的固定步数（1..maxSteps）：取满足
     * {@link PhysicsWorld#requiredSweptMargin} 不超过上限的最大步数；若单步也超过上限，
     * 仍返回 1（余量由 {@link PhysicsWorld#sweptMargin} 截断，属文档中的极端输入边界）。
     */
    private int stepsCoveredByQuery(int maxSteps, double minMotionRate) {
        for (int k = maxSteps; k >= 1; k--) {
            double required = PhysicsWorld.requiredSweptMargin(
                state, k * FIXED_STEP_SECONDS, acceleration, minMotionRate);
            if (required <= PhysicsWorld.MAX_SWEPT_MARGIN) {
                return k;
            }
        }
        return 1;
    }

    private void pauseOnError(RuntimeException e) {
        lastError = e.getMessage() != null ? e.getMessage() : e.toString();
        paused = true;
        lastNanos = -1L;
    }

    /**
     * 世界方块被放置/挖掉/改变碰撞形状时唤醒附近的睡眠刚体。
     *
     * <p>每个睡眠动态刚体独立保存其附近的世界碰撞盒基线（按刚体下标索引）：每帧对该
     * 刚体做一次 horizon=0 的小范围查询（余量 0.25 m），若基线存在且碰撞盒列表变化，
     * 只唤醒该刚体（清零休眠计时，姿态/速度不变）；首次观察为睡眠（刚入睡）只建立
     * 基线。按体保存避免“同帧另一刚体入睡/醒来导致整体集合变化时漏掉持续睡眠体的
     * 世界变化”，也避免任一睡眠体附近变化就唤醒全部睡眠体。仅碰撞形状变化触发；
     * 材质替换但碰撞盒相同不唤醒。唤醒在帧末进行，该刚体从下一帧开始受重力/碰撞
     * （≤1 帧延迟）。有睡眠刚体时每帧多一次按体的世界查询。
     */
    private void wakeSleepingOnWorldChange(WorldBoxQuery worldBoxQuery) {
        float[] wokenState = null;
        for (int i = 0; i < bodyCount; i++) {
            if (!isSleeping(i)) {
                sleepingWorldBoxesByBody[i] = null;
                continue;
            }
            int base = i * PhysicsBinding.BODY_STRIDE;
            float[] singleState = new float[PhysicsBinding.BODY_STRIDE];
            System.arraycopy(state, base, singleState, 0, PhysicsBinding.BODY_STRIDE);
            float[] boxes;
            try {
                boxes = worldBoxQuery.collect(singleState, 0.0, 0.0);
                if (boxes == null) boxes = new float[0];
            } catch (RuntimeException e) {
                pauseOnError(e);
                return;
            }
            float[] previous = sleepingWorldBoxesByBody[i];
            if (previous == null) {
                sleepingWorldBoxesByBody[i] = boxes;
                continue;
            }
            if (!java.util.Arrays.equals(previous, boxes)) {
                if (wokenState == null) wokenState = state.clone();
                wokenState[base + 19] = 0.0f;
                wokenState[base + 20] = 0.0f;
                sleepingWorldBoxesByBody[i] = null;
            }
        }
        if (wokenState != null) {
            state = wokenState;
        }
    }

    private float[] buildParams() {
        return new float[]{
            acceleration[0], acceleration[1], acceleration[2],
            (float) FIXED_STEP_SECONDS,
            linearDamping, angularDamping,
            worldFriction, worldRestitution
        };
    }

    public int getBodyCount() {
        return bodyCount;
    }

    /** 当前休眠（含被冻结前已休眠）的刚体数量。 */
    public int countSleeping() {
        int count = 0;
        for (int i = 0; i < bodyCount; i++) {
            int base = i * PhysicsBinding.BODY_STRIDE;
            if (state[base + 24] <= 0.5f && state[base + 20] > 0.5f) {
                count++;
            }
        }
        return count;
    }

    /** 当前处于静态固定状态的刚体数量。 */
    public int countStatic() {
        int count = 0;
        for (int i = 0; i < bodyCount; i++) {
            if (state[i * PhysicsBinding.BODY_STRIDE + 24] > 0.5f) count++;
        }
        return count;
    }

    public int countAwake() {
        return bodyCount - countSleeping() - countStatic();
    }

    public int getFixedSteps() {
        return fixedSteps;
    }

    public String getLastError() {
        return lastError;
    }

    /**
     * 最近完成固定步内对应当前渲染目标时间的插值因子：1 表示目标时间落在最新状态上，
     * 0..1 表示目标时间位于该步内部（由 {@link PhysicsTrace} 沿 CCD 子步轨迹采样）。
     */
    public float getInterpolationAlpha() {
        return interpolationAlpha;
    }

    public boolean isSleeping(int index) {
        int base = index * PhysicsBinding.BODY_STRIDE;
        return state[base + 24] <= 0.5f && state[base + 20] > 0.5f;
    }

    public boolean isStatic(int index) {
        return state[index * PhysicsBinding.BODY_STRIDE + 24] > 0.5f;
    }

    public RigidBodySpec getSpec(int index) {
        return specs.get(index);
    }

    /**
     * 生成某刚体用于渲染的世界坐标线框顶点。
     *
     * @param alpha 最近完成固定步内的插值因子（1=最新状态）；暂停或非有限值强制最新状态。
     *              时间膨胀（轨迹末时间分数&lt;1）时按实际推进比例压缩采样时间，避免步末停顿。
     */
    public Point3d[] transformedVertices(int index, float alpha) {
        RigidBodySpec spec = specs.get(index);
        int base = index * PhysicsBinding.BODY_STRIDE;
        float t;
        if (paused || !Float.isFinite(alpha)) {
            t = 1.0f;
        } else {
            t = Math.max(0.0f, Math.min(1.0f, alpha));
        }

        double px, py, pz;
        float[] q;
        if (t >= 1.0f || previous == state) {
            px = state[base];
            py = state[base + 1];
            pz = state[base + 2];
            q = new float[]{
                state[base + 3], state[base + 4], state[base + 5], state[base + 6]
            };
        } else {
            // 时间膨胀：该步实际只推进到 lastTime=<1；把名义 alpha 映射到实际推进的
            // 物理时间区间 [0, lastTime]，使整个固定步均匀慢放而不在步末死区停住。
            float traceTime = t * traceTimeSpan;
            float[] traced = PhysicsTrace.samplePose(
                lastTrace, traceSampleCount, bodyCount, index, traceTime, FIXED_STEP_SECONDS);
            if (traced != null) {
                px = traced[0];
                py = traced[1];
                pz = traced[2];
                q = new float[]{traced[3], traced[4], traced[5], traced[6]};
            } else {
                px = previous[base] + (state[base] - previous[base]) * t;
                py = previous[base + 1] + (state[base + 1] - previous[base + 1]) * t;
                pz = previous[base + 2] + (state[base + 2] - previous[base + 2]) * t;
                q = PhysicsMath.slerp(
                    new float[]{
                        previous[base + 3], previous[base + 4], previous[base + 5], previous[base + 6]
                    },
                    new float[]{
                        state[base + 3], state[base + 4], state[base + 5], state[base + 6]
                    },
                    t
                );
            }
        }
        double[] m = PhysicsMath.rotationMatrix(q);
        Point3d[] local = spec.localVertices;
        Point3d[] world = new Point3d[local.length];
        for (int i = 0; i < local.length; i++) {
            Point3d p = local[i];
            world[i] = new Point3d(
                px + m[0] * p.x + m[1] * p.y + m[2] * p.z,
                py + m[3] * p.x + m[4] * p.y + m[5] * p.z,
                pz + m[6] * p.x + m[7] * p.y + m[8] * p.z
            );
        }
        return world;
    }
}
