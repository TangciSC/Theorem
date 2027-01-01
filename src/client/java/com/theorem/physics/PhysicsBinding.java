package com.theorem.physics;

import com.theorem.ffm.FfmException;
import com.theorem.ffm.FfmStatus;
import com.theorem.ffm.NativeLibraryLoader;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/**
 * 物理 FFM 绑定 —— 包装刚体 {@code theorem_physics_step(_traced)} 与布料
 * {@code theorem_cloth_step(_mesh)}。
 *
 * <p>沿用项目 FFM 约定：输入由调用方持有并复制到 {@link Arena}，输出写入调用方预分配缓冲，
 * 不在 Rust 与 Java 之间转移内存所有权。步进是纯函数：Java 传入当前状态、世界碰撞盒和参数，
 * Rust 返回下一状态。布局常量必须与 {@code physics_lib} 的 crate 文档保持一致。
 */
public final class PhysicsBinding {

    private static final String LIB = "ffm_bridge";
    private static final MethodHandle H_STEP;
    private static final MethodHandle H_STEP_TRACED;
    private static final MethodHandle H_CLOTH_STEP;
    private static final MethodHandle H_CLOTH_STEP_MESH;
    private static final MethodHandle H_CLOTH_STEP_SELF;
    private static final MethodHandle H_CLOTH_STEP_SELF_GPU;
    private static final MethodHandle H_CLOTH_GPU_LAST_USED;
    private static final MethodHandle H_CLOTH_SESSION_CREATE;
    private static final MethodHandle H_CLOTH_SESSION_FRAME;
    private static final MethodHandle H_CLOTH_SESSION_DESTROY;
    private static final MethodHandle H_CLOTH_SELF_CONTACTS;

    /** 每个刚体的 f32 元素数。 */
    public static final int BODY_STRIDE = 28;
    /** 每个世界 AABB 的 f32 元素数。 */
    public static final int WORLD_BOX_STRIDE = 6;
    /**
     * 每条碰撞部件记录的固定头部长度（f32 个数）：局部中心 xyz、尺寸 xyz、类型。
     * 类型 0=OBB（尺寸为半尺寸）；类型 1=解析球（尺寸三轴均等于半径）；
     * 类型 2=凸包（变长记录，头后紧跟顶点与面索引，见 {@link ColliderParts}）。
     */
    public static final int COLLIDER_PART_STRIDE = 7;
    /** 步进参数数组长度。 */
    public static final int PARAM_COUNT = 8;
    /** 与 Rust {@code physics_lib::MAX_CCD_SUBSTEPS} 一致：单个固定步最多连续子步数。 */
    public static final int MAX_CCD_SUBSTEPS = 256;
    /** 轨迹中每个刚体样本的 f32 个数：位置 3、四元数 4、线速度 3、角速度 3。 */
    public static final int TRACE_BODY_STRIDE = 13;
    /** 布料参数数组长度（f32）：dt、重力 xyz、风 xyz、阻尼、摩擦、厚度、子步、迭代。 */
    public static final int CLOTH_PARAM_COUNT = 12;
    /** 自碰撞参数个数：[selfThickness, selfFriction, enabled, reserved]。 */
    public static final int CLOTH_SELF_PARAM_COUNT = 4;
    /** 每条布料距离约束的 f32 个数：i、j、初始长度、柔度。 */
    public static final int CLOTH_CONSTRAINT_STRIDE = 4;
    /** 与 Rust `cloth_gpu_min_particles()` 默认值一致的 GPU 启用门槛（≈49×49）。 */
    public static final int CLOTH_GPU_MIN_PARTICLES = 2000;
    /** 与 Rust GPU 入口一致的厚度门槛（m）；更厚的布走 CPU 顺序接触语义。 */
    public static final float CLOTH_GPU_MAX_THICKNESS = 0.04f;
    /** 会话帧批处理可接受的原始世界盒上限（Rust 端按并集规则合并并缓存；与 FFI 的 65536 对齐）。 */
    public static final int CLOTH_SESSION_MAX_RAW_BOXES = 65536;

    static {
        H_STEP = NativeLibraryLoader.tryBind(LIB, "theorem_physics_step", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // bodies, body_count
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // world boxes, world_box_count
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // collider parts, part_count
            ValueLayout.ADDRESS,                        // params
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG  // out, out_cap
        )).orElse(null);
        H_STEP_TRACED = NativeLibraryLoader.tryBind(LIB, "theorem_physics_step_traced", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // bodies, body_count
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // world boxes, world_box_count
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // collider parts, part_count
            ValueLayout.ADDRESS,                        // params
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // out, out_cap
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG  // trace, trace_cap
        )).orElse(null);
        H_CLOTH_STEP = NativeLibraryLoader.tryBind(LIB, "theorem_cloth_step", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // positions, particle_count
            ValueLayout.ADDRESS,                        // velocities
            ValueLayout.ADDRESS,                        // inverse_masses
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // constraints, constraint_count
            ValueLayout.ADDRESS,                        // params
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // world boxes, world_box_count
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG  // out, out_cap
        )).orElse(null);
        H_CLOTH_STEP_MESH = NativeLibraryLoader.tryBind(LIB, "theorem_cloth_step_mesh", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // positions, particle_count
            ValueLayout.ADDRESS,                        // velocities
            ValueLayout.ADDRESS,                        // inverse_masses
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // constraints, constraint_count
            ValueLayout.ADDRESS,                        // params
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // world boxes, world_box_count
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // triangles, triangle_count
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG  // out, out_cap
        )).orElse(null);
        H_CLOTH_STEP_SELF = NativeLibraryLoader.tryBind(LIB, "theorem_cloth_step_self", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // positions, particle_count
            ValueLayout.ADDRESS,                        // velocities
            ValueLayout.ADDRESS,                        // inverse_masses
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // constraints, constraint_count
            ValueLayout.ADDRESS,                        // params
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // world boxes, world_box_count
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // triangles, triangle_count
            ValueLayout.ADDRESS,                        // self params (4 floats)
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG  // out, out_cap
        )).orElse(null);
        H_CLOTH_STEP_SELF_GPU = NativeLibraryLoader.tryBind(LIB, "theorem_cloth_step_self_gpu", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // positions, particle_count
            ValueLayout.ADDRESS,                        // velocities
            ValueLayout.ADDRESS,                        // inverse_masses
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // constraints, constraint_count
            ValueLayout.ADDRESS,                        // params
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // world boxes, world_box_count
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // triangles, triangle_count
            ValueLayout.ADDRESS,                        // self params (4 floats)
            ValueLayout.JAVA_INT,                       // gpu mode (0=off, 1=auto, 2=VK, 3=DX12, 4=GL)
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG  // out, out_cap
        )).orElse(null);
        H_CLOTH_GPU_LAST_USED = NativeLibraryLoader.tryBind(LIB, "theorem_cloth_gpu_last_used",
            FunctionDescriptor.of(ValueLayout.JAVA_INT)).orElse(null);
        H_CLOTH_SESSION_CREATE = NativeLibraryLoader.tryBind(LIB, "theorem_cloth_session_create",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,     // inverse_masses, particle_count
                ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,     // constraints, constraint_count
                ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,     // triangles, triangle_count
                ValueLayout.JAVA_INT                            // gpu_mode
            )).orElse(null);
        H_CLOTH_SESSION_FRAME = NativeLibraryLoader.tryBind(LIB, "theorem_cloth_frame_gpu",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_LONG,                           // handle
                ValueLayout.ADDRESS,                             // positions
                ValueLayout.ADDRESS,                             // velocities
                ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,      // world boxes, box_count
                ValueLayout.ADDRESS,                             // params
                ValueLayout.JAVA_INT,                            // fixed_steps
                ValueLayout.ADDRESS, ValueLayout.JAVA_LONG       // out, out_cap
            )).orElse(null);
        H_CLOTH_SESSION_DESTROY = NativeLibraryLoader.tryBind(LIB, "theorem_cloth_session_destroy",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)).orElse(null);
        H_CLOTH_SELF_CONTACTS = NativeLibraryLoader.tryBind(LIB, "theorem_cloth_self_contacts",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // positions, particle_count
                ValueLayout.ADDRESS,                        // velocities
                ValueLayout.ADDRESS,                        // inverse_masses
                ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, // triangles, triangle_count
                ValueLayout.ADDRESS,                        // self params (4 floats)
                ValueLayout.ADDRESS, ValueLayout.JAVA_LONG  // out, out_cap
            )).orElse(null);
    }

    private PhysicsBinding() {}

    /** 原生库是否包含物理导出。 */
    public static boolean isAvailable() {
        return H_STEP != null;
    }

    /** 原生库是否包含带连续子步轨迹的步进入口。 */
    public static boolean isTraceAvailable() {
        return H_STEP_TRACED != null;
    }

    /** 原生库是否包含布料步进入口 {@code theorem_cloth_step}（旧 DLL 可能没有）。 */
    public static boolean isClothAvailable() {
        return H_CLOTH_STEP != null;
    }

    /** 原生库是否包含带三角面碰撞的布料步进入口 {@code theorem_cloth_step_mesh}。 */
    public static boolean isClothMeshAvailable() {
        return H_CLOTH_STEP_MESH != null;
    }

    /** 原生库是否包含带布料自碰撞参数的步进入口 {@code theorem_cloth_step_self}。 */
    public static boolean isClothSelfAvailable() {
        return H_CLOTH_STEP_SELF != null;
    }

    /** 原生库是否包含 GPU 布料入口 {@code theorem_cloth_step_self_gpu}。 */
    public static boolean isClothGpuAvailable() {
        return H_CLOTH_STEP_SELF_GPU != null;
    }

    /** 最近一次带 GPU 模式的布料步进是否实际使用 GPU（旧 DLL/未调用/回退返回 false）。 */
    public static boolean clothGpuLastUsed() {
        if (H_CLOTH_GPU_LAST_USED == null) return false;
        try {
            return (int) H_CLOTH_GPU_LAST_USED.invokeExact() != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 原生库是否支持持久化 GPU 布料会话与帧级批处理。 */
    public static boolean isClothSessionAvailable() {
        return H_CLOTH_SESSION_CREATE != null && H_CLOTH_SESSION_FRAME != null
            && H_CLOTH_SESSION_DESTROY != null;
    }

    /** 原生库是否支持仅执行 CPU 自碰撞（持久化 GPU 会话的自碰撞路径使用）。 */
    public static boolean isClothSelfContactsAvailable() {
        return H_CLOTH_SELF_CONTACTS != null;
    }

    /**
     * 创建持久化 GPU 布料会话（拓扑只传一次，后续每帧只传状态/世界盒/参数）。
     *
     * @return 非 0 句柄；不可用/失败返回 0（调用方回退旧逐固定步入口）
     */
    public static long clothSessionCreate(float[] inverseMasses, float[] constraints,
                                          float[] triangles, int gpuMode) {
        if (!isClothSessionAvailable() || gpuMode <= 0 || inverseMasses == null
            || constraints == null || triangles == null) return 0L;
        int n = inverseMasses.length;
        if (n < CLOTH_GPU_MIN_PARTICLES || constraints.length % CLOTH_CONSTRAINT_STRIDE != 0
            || triangles.length % 3 != 0) return 0L;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sInv = arena.allocateFrom(ValueLayout.JAVA_FLOAT, inverseMasses);
            MemorySegment sCons = constraints.length == 0 ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, constraints);
            MemorySegment sTri = triangles.length == 0 ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, triangles);
            long handle = (long) H_CLOTH_SESSION_CREATE.invokeExact(
                sInv, (long) n, sCons, (long) (constraints.length / CLOTH_CONSTRAINT_STRIDE),
                sTri, (long) (triangles.length / 3), gpuMode);
            return handle > 0L ? handle : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    /**
     * 在持久化会话上连续执行 {@code fixedSteps} 个固定步。
     *
     * @return {@code 9*n} 个 f32：最终位置、最终速度、最后一个固定步开始前的位置；
     *         失败或不支持返回 {@code null}（调用方回退旧逐固定步入口）
     */
    public static float[] clothSessionFrame(long handle, float[] positions, float[] velocities,
                                            float[] params, float[] worldBoxes, int fixedSteps) {
        if (!isClothSessionAvailable() || handle == 0L || positions == null || velocities == null
            || params == null || worldBoxes == null) return null;
        if (positions.length % 3 != 0 || velocities.length != positions.length
            || params.length != CLOTH_PARAM_COUNT || worldBoxes.length % WORLD_BOX_STRIDE != 0
            || fixedSteps <= 0 || fixedSteps > 8) return null;
        long outCount = (long) positions.length * 3L;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sPos = positions.length == 0 ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, positions);
            MemorySegment sVel = velocities.length == 0 ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, velocities);
            MemorySegment sBoxes = worldBoxes.length == 0 ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, worldBoxes);
            MemorySegment sParams = arena.allocateFrom(ValueLayout.JAVA_FLOAT, params);
            MemorySegment sOut = arena.allocate(ValueLayout.JAVA_FLOAT, outCount);
            long written = (long) H_CLOTH_SESSION_FRAME.invokeExact(
                handle, sPos, sVel, sBoxes, (long) (worldBoxes.length / WORLD_BOX_STRIDE),
                sParams, fixedSteps, sOut, outCount);
            if (written != outCount) return null;
            return FfmStatus.readFloats(sOut, outCount);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 释放持久化 GPU 布料会话；多次调用/0 句柄均安全（由原生侧忽略 0）。 */
    public static void clothSessionDestroy(long handle) {
        if (handle == 0L || H_CLOTH_SESSION_DESTROY == null) return;
        try {
            int ignored = (int) H_CLOTH_SESSION_DESTROY.invokeExact(handle);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 仅执行一次 CPU 布料自碰撞（不推进约束/世界接触），用于持久化 GPU 会话的自碰撞路径。
     *
     * @return 位置后接速度（{@code 6*n} 个 f32）；输入非法、调用失败或不支持返回 {@code null}
     */
    public static float[] clothSelfContacts(float[] positions, float[] velocities,
                                            float[] inverseMasses, float[] triangles,
                                            float[] selfParams) {
        if (!isClothSelfContactsAvailable() || positions == null || velocities == null
            || inverseMasses == null || triangles == null || selfParams == null
            || positions.length % 3 != 0 || velocities.length != positions.length
            || inverseMasses.length != positions.length / 3
            || triangles.length % 3 != 0
            || selfParams.length != CLOTH_SELF_PARAM_COUNT) return null;
        int particleCount = positions.length / 3;
        long outCount = (long) particleCount * 6L;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sPos = positions.length == 0 ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, positions);
            MemorySegment sVel = velocities.length == 0 ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, velocities);
            MemorySegment sInv = inverseMasses.length == 0 ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, inverseMasses);
            MemorySegment sTri = triangles.length == 0 ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, triangles);
            MemorySegment sSelf = arena.allocateFrom(ValueLayout.JAVA_FLOAT, selfParams);
            MemorySegment sOut = outCount == 0 ? MemorySegment.NULL
                : arena.allocate(ValueLayout.JAVA_FLOAT, outCount);
            long written = (long) H_CLOTH_SELF_CONTACTS.invokeExact(
                sPos, (long) particleCount, sVel, sInv,
                sTri, (long) (triangles.length / 3), sSelf, sOut, outCount);
            if (written != outCount) return null;
            return outCount == 0 ? new float[0] : FfmStatus.readFloats(sOut, outCount);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 带 CCD 子步轨迹的一次固定步长结果。
     *
     * <p>{@code trace} 布局与 Rust 一致：{@code trace[0]=sampleCount}，随后每个样本为
     * 1 个时间分数（累计推进时间 / dt）与该步所有刚体的 13 个 f32（位置、四元数、线速度、
     * 角速度）。{@code sampleCount==0} 表示本次没有可用轨迹（旧原生库或轨迹过短），
     * 调用方应回退到固定步端点插值。
     */
    public static final class TracedStep {
        public final float[] state;
        public final float[] trace;
        public final int sampleCount;
        public final int bodyCount;

        TracedStep(float[] state, float[] trace, int sampleCount, int bodyCount) {
            this.state = state;
            this.trace = trace;
            this.sampleCount = sampleCount;
            this.bodyCount = bodyCount;
        }
    }

    /**
     * 执行一次固定步长模拟。
     *
     * @param bodies     当前刚体状态，长度必须是 {@link #BODY_STRIDE} 的倍数
     * @param worldBoxes 静态世界 AABB，长度必须是 {@link #WORLD_BOX_STRIDE} 的倍数；可为空
     * @param colliderParts 碰撞体部件数组（OBB/解析球/凸包的变长记录拼接，格式见
     *                      {@link ColliderParts}）；可为空
     * @param params     8 个 f32：加速度 xyz、dt、线性阻尼、角阻尼、世界摩擦、世界恢复系数
     * @return 新的刚体状态数组
     * @throws FfmException 原生调用失败、原生库不可用或输入非法
     */
    public static float[] step(float[] bodies, float[] worldBoxes, float[] colliderParts, float[] params) {
        if (H_STEP == null) {
            throw new FfmException("theorem_physics_step", "原生物理库不可用（缺少 theorem_physics_step）", null);
        }
        if (bodies == null || bodies.length % BODY_STRIDE != 0) {
            throw new IllegalArgumentException("bodies 长度必须是 " + BODY_STRIDE + " 的倍数");
        }
        if (worldBoxes == null || worldBoxes.length % WORLD_BOX_STRIDE != 0) {
            throw new IllegalArgumentException("worldBoxes 长度必须是 " + WORLD_BOX_STRIDE + " 的倍数");
        }
        if (colliderParts == null) {
            throw new IllegalArgumentException("colliderParts 不能为空");
        }
        ColliderParts.validate(colliderParts);
        if (params == null || params.length != PARAM_COUNT) {
            throw new IllegalArgumentException("params 必须恰好包含 " + PARAM_COUNT + " 个 float");
        }

        int bodyCount = bodies.length / BODY_STRIDE;
        long outCount = (long) bodyCount * BODY_STRIDE;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sBodies = bodyCount == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, bodies);
            MemorySegment sWorld = worldBoxes.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, worldBoxes);
            MemorySegment sParts = colliderParts.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, colliderParts);
            MemorySegment sParams = arena.allocateFrom(ValueLayout.JAVA_FLOAT, params);
            MemorySegment sOut = outCount == 0
                ? MemorySegment.NULL
                : arena.allocate(ValueLayout.JAVA_FLOAT, outCount);

            long written = (long) H_STEP.invokeExact(
                sBodies, (long) bodyCount,
                sWorld, (long) (worldBoxes.length / WORLD_BOX_STRIDE),
                sParts, (long) colliderParts.length,
                sParams, sOut, outCount);
            FfmStatus.require(written, "physics step");
            if (written != outCount) {
                throw new FfmException("physics step",
                    "输出长度不符：期望 " + outCount + " 个 float，实际 " + written, null);
            }
            return outCount == 0 ? new float[0] : FfmStatus.readFloats(sOut, outCount);
        } catch (FfmException e) {
            throw e;
        } catch (Throwable t) {
            throw new FfmException("physics step", "调用失败", t);
        }
    }

    /** 无复合碰撞体部件的便捷入口（OBB / 解析球体刚体）。 */
    public static float[] step(float[] bodies, float[] worldBoxes, float[] params) {
        return step(bodies, worldBoxes, new float[0], params);
    }

    /**
     * 与 {@link #step} 相同的固定步进，但额外返回本步内部每个 CCD 子步后的刚体轨迹。
     *
     * <p>线框渲染可用该轨迹在固定步内连续插值，使高速/加速碰撞步中的真实接触与反弹
     * 也出现在渲染路径上。物理结果与 {@link #step} 完全一致；若原生库不支持或轨迹无效，
     * 返回的 {@code sampleCount==0}，最终状态仍然有效。
     */
    public static TracedStep stepTraced(float[] bodies, float[] worldBoxes, float[] colliderParts, float[] params) {
        if (H_STEP_TRACED == null) {
            return new TracedStep(step(bodies, worldBoxes, colliderParts, params), new float[0], 0, 0);
        }
        if (bodies == null || bodies.length % BODY_STRIDE != 0) {
            throw new IllegalArgumentException("bodies 长度必须是 " + BODY_STRIDE + " 的倍数");
        }
        if (worldBoxes == null || worldBoxes.length % WORLD_BOX_STRIDE != 0) {
            throw new IllegalArgumentException("worldBoxes 长度必须是 " + WORLD_BOX_STRIDE + " 的倍数");
        }
        if (colliderParts == null) {
            throw new IllegalArgumentException("colliderParts 不能为空");
        }
        ColliderParts.validate(colliderParts);
        if (params == null || params.length != PARAM_COUNT) {
            throw new IllegalArgumentException("params 必须恰好包含 " + PARAM_COUNT + " 个 float");
        }

        int bodyCount = bodies.length / BODY_STRIDE;
        long outCount = (long) bodyCount * BODY_STRIDE;
        if (bodyCount == 0) {
            return new TracedStep(new float[0], new float[0], 0, 0);
        }
        int sampleStride = 1 + bodyCount * TRACE_BODY_STRIDE;
        long traceCap = 1L + (1L + MAX_CCD_SUBSTEPS) * sampleStride;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sBodies = arena.allocateFrom(ValueLayout.JAVA_FLOAT, bodies);
            MemorySegment sWorld = worldBoxes.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, worldBoxes);
            MemorySegment sParts = colliderParts.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, colliderParts);
            MemorySegment sParams = arena.allocateFrom(ValueLayout.JAVA_FLOAT, params);
            MemorySegment sOut = arena.allocate(ValueLayout.JAVA_FLOAT, outCount);
            MemorySegment sTrace = arena.allocate(ValueLayout.JAVA_FLOAT, traceCap);

            long written = (long) H_STEP_TRACED.invokeExact(
                sBodies, (long) bodyCount,
                sWorld, (long) (worldBoxes.length / WORLD_BOX_STRIDE),
                sParts, (long) colliderParts.length,
                sParams, sOut, outCount,
                sTrace, traceCap);
            FfmStatus.require(written, "physics step traced");
            if (written != outCount) {
                throw new FfmException("physics step traced",
                    "输出长度不符：期望 " + outCount + " 个 float，实际 " + written, null);
            }
            float[] state = FfmStatus.readFloats(sOut, outCount);
            float[] header = FfmStatus.readFloats(sTrace, 1);
            int sampleCount = Math.round(header[0]);
            if (sampleCount <= 0 || sampleCount > 1 + MAX_CCD_SUBSTEPS) {
                return new TracedStep(state, new float[0], 0, bodyCount);
            }
            long traceFloats = 1L + (long) sampleCount * sampleStride;
            if (traceFloats > traceCap) {
                return new TracedStep(state, new float[0], 0, bodyCount);
            }
            float[] trace = FfmStatus.readFloats(sTrace, traceFloats);
            return new TracedStep(state, trace, sampleCount, bodyCount);
        } catch (FfmException e) {
            throw e;
        } catch (Throwable t) {
            throw new FfmException("physics step traced", "调用失败", t);
        }
    }

    /**
     * 执行一次布料固定步进（XPBD 距离约束 + 世界 AABB 碰撞）。
     *
     * @param positions     粒子位置，长度必须是 3 的倍数（n 个粒子）
     * @param velocities    粒子速度，长度必须与 positions 相同
     * @param inverseMasses 每个粒子的逆质量（n 个；0 = 固定/钉住）
     * @param constraints   距离约束记录拼接：每条 {@link #CLOTH_CONSTRAINT_STRIDE} 个 float
     *                      （i、j、初始长度、柔度）；长度必须是 4 的倍数
     * @param params        {@link #CLOTH_PARAM_COUNT} 个 float：
     *                      dt、重力 xyz、风加速度 xyz、线性阻尼、摩擦、碰撞厚度、子步数、迭代数
     * @param worldBoxes    世界 AABB（每盒 6 个 float）；可为空
     * @return {@code 2 * n * 3} 个 float：先位置（xyz），再速度（xyz）
     * @throws FfmException 原生库不可用/调用失败/输入非法
     */
    public static float[] clothStep(float[] positions, float[] velocities, float[] inverseMasses,
                                    float[] constraints, float[] params, float[] worldBoxes) {
        if (H_CLOTH_STEP == null) {
            throw new FfmException("theorem_cloth_step",
                "原生布料库不可用（缺少 theorem_cloth_step，请重新构建 ffm_bridge）", null);
        }
        if (positions == null || positions.length % 3 != 0) {
            throw new IllegalArgumentException("positions 长度必须是 3 的倍数");
        }
        if (velocities == null || velocities.length != positions.length) {
            throw new IllegalArgumentException("velocities 长度必须与 positions 相同");
        }
        int particleCount = positions.length / 3;
        if (inverseMasses == null || inverseMasses.length != particleCount) {
            throw new IllegalArgumentException("inverseMasses 长度必须等于粒子数 " + particleCount);
        }
        if (constraints == null || constraints.length % CLOTH_CONSTRAINT_STRIDE != 0) {
            throw new IllegalArgumentException("constraints 长度必须是 " + CLOTH_CONSTRAINT_STRIDE + " 的倍数");
        }
        if (params == null || params.length != CLOTH_PARAM_COUNT) {
            throw new IllegalArgumentException("params 必须恰好包含 " + CLOTH_PARAM_COUNT + " 个 float");
        }
        if (worldBoxes == null || worldBoxes.length % WORLD_BOX_STRIDE != 0) {
            throw new IllegalArgumentException("worldBoxes 长度必须是 " + WORLD_BOX_STRIDE + " 的倍数");
        }

        long outCount = (long) particleCount * 6L;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sPositions = particleCount == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, positions);
            MemorySegment sVelocities = particleCount == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, velocities);
            MemorySegment sInverseMasses = particleCount == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, inverseMasses);
            MemorySegment sConstraints = constraints.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, constraints);
            MemorySegment sParams = arena.allocateFrom(ValueLayout.JAVA_FLOAT, params);
            MemorySegment sWorld = worldBoxes.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, worldBoxes);
            MemorySegment sOut = outCount == 0
                ? MemorySegment.NULL
                : arena.allocate(ValueLayout.JAVA_FLOAT, outCount);

            long written = (long) H_CLOTH_STEP.invokeExact(
                sPositions, (long) particleCount,
                sVelocities,
                sInverseMasses,
                sConstraints, (long) (constraints.length / CLOTH_CONSTRAINT_STRIDE),
                sParams,
                sWorld, (long) (worldBoxes.length / WORLD_BOX_STRIDE),
                sOut, outCount);
            FfmStatus.require(written, "cloth step");
            if (written != outCount) {
                throw new FfmException("cloth step",
                    "输出长度不符：期望 " + outCount + " 个 float，实际 " + written, null);
            }
            return outCount == 0 ? new float[0] : FfmStatus.readFloats(sOut, outCount);
        } catch (FfmException e) {
            throw e;
        } catch (Throwable t) {
            throw new FfmException("cloth step", "调用失败", t);
        }
    }

    /**
     * 带三角面碰撞的布料步进：在粒子-AABB 碰撞之外，用每个三角形的 SAT 检测
     * 边/三角面内部穿入世界盒，并执行两轮接触/约束交错。世界盒与旧入口含义相同。
     *
     * @param triangles 三角形顶点下标拼接（每 3 个 f32 一个三角形，共 3*T 个）；不可为 null
     * @return 与旧入口相同：{@code 2 * n * 3} 个 float（位置后接速度）
     * @throws FfmException 原生库缺少 {@code theorem_cloth_step_mesh} 或调用失败
     */
    public static float[] clothStep(float[] positions, float[] velocities, float[] inverseMasses,
                                    float[] constraints, float[] params, float[] worldBoxes,
                                    float[] triangles) {
        if (H_CLOTH_STEP_MESH == null) {
            throw new FfmException("theorem_cloth_step_mesh",
                "原生布料库不可用（缺少 theorem_cloth_step_mesh，请重新构建 ffm_bridge）", null);
        }
        if (positions == null || positions.length % 3 != 0) {
            throw new IllegalArgumentException("positions 长度必须是 3 的倍数");
        }
        if (velocities == null || velocities.length != positions.length) {
            throw new IllegalArgumentException("velocities 长度必须与 positions 相同");
        }
        int particleCount = positions.length / 3;
        if (inverseMasses == null || inverseMasses.length != particleCount) {
            throw new IllegalArgumentException("inverseMasses 长度必须等于粒子数 " + particleCount);
        }
        if (constraints == null || constraints.length % CLOTH_CONSTRAINT_STRIDE != 0) {
            throw new IllegalArgumentException("constraints 长度必须是 " + CLOTH_CONSTRAINT_STRIDE + " 的倍数");
        }
        if (params == null || params.length != CLOTH_PARAM_COUNT) {
            throw new IllegalArgumentException("params 必须恰好包含 " + CLOTH_PARAM_COUNT + " 个 float");
        }
        if (worldBoxes == null || worldBoxes.length % WORLD_BOX_STRIDE != 0) {
            throw new IllegalArgumentException("worldBoxes 长度必须是 " + WORLD_BOX_STRIDE + " 的倍数");
        }
        if (triangles == null || triangles.length % 3 != 0) {
            throw new IllegalArgumentException("triangles 长度必须是 3 的倍数");
        }

        long outCount = (long) particleCount * 6L;
        int triangleCount = triangles.length / 3;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sPositions = particleCount == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, positions);
            MemorySegment sVelocities = particleCount == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, velocities);
            MemorySegment sInverseMasses = particleCount == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, inverseMasses);
            MemorySegment sConstraints = constraints.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, constraints);
            MemorySegment sParams = arena.allocateFrom(ValueLayout.JAVA_FLOAT, params);
            MemorySegment sWorld = worldBoxes.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, worldBoxes);
            MemorySegment sTriangles = triangles.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, triangles);
            MemorySegment sOut = outCount == 0
                ? MemorySegment.NULL
                : arena.allocate(ValueLayout.JAVA_FLOAT, outCount);

            long written = (long) H_CLOTH_STEP_MESH.invokeExact(
                sPositions, (long) particleCount,
                sVelocities,
                sInverseMasses,
                sConstraints, (long) (constraints.length / CLOTH_CONSTRAINT_STRIDE),
                sParams,
                sWorld, (long) (worldBoxes.length / WORLD_BOX_STRIDE),
                sTriangles, (long) triangleCount,
                sOut, outCount);
            FfmStatus.require(written, "cloth mesh step");
            if (written != outCount) {
                throw new FfmException("cloth mesh step",
                    "输出长度不符：期望 " + outCount + " 个 float，实际 " + written, null);
            }
            return outCount == 0 ? new float[0] : FfmStatus.readFloats(sOut, outCount);
        } catch (FfmException e) {
            throw e;
        } catch (Throwable t) {
            throw new FfmException("cloth mesh step", "调用失败", t);
        }
    }

    /**
     * 带三角面世界碰撞与**布料自碰撞**的步进。
     *
     * @param triangles  三角形顶点下标拼接（每 3 个 f32 一个三角形）；不可为 null
     * @param selfParams 4 个 float：{@code [selfThickness, selfFriction, enabled, reserved]}；
     *                   enabled 为 0 时与 {@link #clothStep(float[], float[], float[], float[],
     *                   float[], float[], float[])} 语义相同
     * @return 与旧入口相同：{@code 2 * n * 3} 个 float（位置后接速度）
     * @throws FfmException 原生库缺少 {@code theorem_cloth_step_self} 或调用失败
     */
    public static float[] clothStep(float[] positions, float[] velocities, float[] inverseMasses,
                                    float[] constraints, float[] params, float[] worldBoxes,
                                    float[] triangles, float[] selfParams) {
        if (H_CLOTH_STEP_SELF == null) {
            throw new FfmException("theorem_cloth_step_self",
                "原生布料库不可用（缺少 theorem_cloth_step_self，请重新构建 ffm_bridge）", null);
        }
        if (positions == null || positions.length % 3 != 0) {
            throw new IllegalArgumentException("positions 长度必须是 3 的倍数");
        }
        if (velocities == null || velocities.length != positions.length) {
            throw new IllegalArgumentException("velocities 长度必须与 positions 相同");
        }
        int particleCount = positions.length / 3;
        if (inverseMasses == null || inverseMasses.length != particleCount) {
            throw new IllegalArgumentException("inverseMasses 长度必须等于粒子数 " + particleCount);
        }
        if (constraints == null || constraints.length % CLOTH_CONSTRAINT_STRIDE != 0) {
            throw new IllegalArgumentException("constraints 长度必须是 " + CLOTH_CONSTRAINT_STRIDE + " 的倍数");
        }
        if (params == null || params.length != CLOTH_PARAM_COUNT) {
            throw new IllegalArgumentException("params 必须恰好包含 " + CLOTH_PARAM_COUNT + " 个 float");
        }
        if (worldBoxes == null || worldBoxes.length % WORLD_BOX_STRIDE != 0) {
            throw new IllegalArgumentException("worldBoxes 长度必须是 " + WORLD_BOX_STRIDE + " 的倍数");
        }
        if (triangles == null || triangles.length % 3 != 0) {
            throw new IllegalArgumentException("triangles 长度必须是 3 的倍数");
        }
        if (selfParams == null || selfParams.length != CLOTH_SELF_PARAM_COUNT) {
            throw new IllegalArgumentException("selfParams 必须恰好包含 " + CLOTH_SELF_PARAM_COUNT + " 个 float");
        }

        long outCount = (long) particleCount * 6L;
        int triangleCount = triangles.length / 3;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sPositions = particleCount == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, positions);
            MemorySegment sVelocities = particleCount == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, velocities);
            MemorySegment sInverseMasses = particleCount == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, inverseMasses);
            MemorySegment sConstraints = constraints.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, constraints);
            MemorySegment sParams = arena.allocateFrom(ValueLayout.JAVA_FLOAT, params);
            MemorySegment sWorld = worldBoxes.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, worldBoxes);
            MemorySegment sTriangles = triangles.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, triangles);
            MemorySegment sSelf = arena.allocateFrom(ValueLayout.JAVA_FLOAT, selfParams);
            MemorySegment sOut = outCount == 0
                ? MemorySegment.NULL
                : arena.allocate(ValueLayout.JAVA_FLOAT, outCount);

            long written = (long) H_CLOTH_STEP_SELF.invokeExact(
                sPositions, (long) particleCount,
                sVelocities,
                sInverseMasses,
                sConstraints, (long) (constraints.length / CLOTH_CONSTRAINT_STRIDE),
                sParams,
                sWorld, (long) (worldBoxes.length / WORLD_BOX_STRIDE),
                sTriangles, (long) triangleCount,
                sSelf,
                sOut, outCount);
            FfmStatus.require(written, "cloth self step");
            if (written != outCount) {
                throw new FfmException("cloth self step",
                    "输出长度不符：期望 " + outCount + " 个 float，实际 " + written, null);
            }
            return outCount == 0 ? new float[0] : FfmStatus.readFloats(sOut, outCount);
        } catch (FfmException e) {
            throw e;
        } catch (Throwable t) {
            throw new FfmException("cloth self step", "调用失败", t);
        }
    }

    /**
     * 带 GPU 加速请求的布料步进（自碰撞版本）。
     *
     * <p>{@code gpuMode}：0 = 强制 CPU；1 = 自动（Vulkan→DX12→GL，GPU 不可用时回退 CPU）；
     * 2/3/4 = 强制对应后端。是否实际使用 GPU 可用 {@link #clothGpuLastUsed()} 查询
     * （在本次调用返回后立即读取）。旧 DLL 无 GPU 入口时自动走 CPU 自碰撞版本。
     */
    public static float[] clothStep(float[] positions, float[] velocities, float[] inverseMasses,
                                    float[] constraints, float[] params, float[] worldBoxes,
                                    float[] triangles, float[] selfParams, int gpuMode) {
        if (gpuMode <= 0 || H_CLOTH_STEP_SELF_GPU == null) {
            return clothStep(positions, velocities, inverseMasses, constraints, params,
                worldBoxes, triangles, selfParams);
        }
        if (positions == null || positions.length % 3 != 0) {
            throw new IllegalArgumentException("positions 长度必须是 3 的倍数");
        }
        if (velocities == null || velocities.length != positions.length) {
            throw new IllegalArgumentException("velocities 长度必须与 positions 相同");
        }
        int particleCount = positions.length / 3;
        if (inverseMasses == null || inverseMasses.length != particleCount) {
            throw new IllegalArgumentException("inverseMasses 长度必须等于粒子数 " + particleCount);
        }
        if (constraints == null || constraints.length % CLOTH_CONSTRAINT_STRIDE != 0) {
            throw new IllegalArgumentException("constraints 长度必须是 " + CLOTH_CONSTRAINT_STRIDE + " 的倍数");
        }
        if (params == null || params.length != CLOTH_PARAM_COUNT) {
            throw new IllegalArgumentException("params 必须恰好包含 " + CLOTH_PARAM_COUNT + " 个 float");
        }
        if (worldBoxes == null || worldBoxes.length % WORLD_BOX_STRIDE != 0) {
            throw new IllegalArgumentException("worldBoxes 长度必须是 " + WORLD_BOX_STRIDE + " 的倍数");
        }
        if (triangles == null || triangles.length % 3 != 0) {
            throw new IllegalArgumentException("triangles 长度必须是 3 的倍数");
        }
        if (selfParams == null || selfParams.length != CLOTH_SELF_PARAM_COUNT) {
            throw new IllegalArgumentException("selfParams 必须恰好包含 " + CLOTH_SELF_PARAM_COUNT + " 个 float");
        }

        long outCount = (long) particleCount * 6L;
        int triangleCount = triangles.length / 3;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sPositions = particleCount == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, positions);
            MemorySegment sVelocities = particleCount == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, velocities);
            MemorySegment sInverseMasses = particleCount == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, inverseMasses);
            MemorySegment sConstraints = constraints.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, constraints);
            MemorySegment sParams = arena.allocateFrom(ValueLayout.JAVA_FLOAT, params);
            MemorySegment sWorld = worldBoxes.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, worldBoxes);
            MemorySegment sTriangles = triangles.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, triangles);
            MemorySegment sSelf = arena.allocateFrom(ValueLayout.JAVA_FLOAT, selfParams);
            MemorySegment sOut = outCount == 0
                ? MemorySegment.NULL
                : arena.allocate(ValueLayout.JAVA_FLOAT, outCount);

            long written = (long) H_CLOTH_STEP_SELF_GPU.invokeExact(
                sPositions, (long) particleCount,
                sVelocities,
                sInverseMasses,
                sConstraints, (long) (constraints.length / CLOTH_CONSTRAINT_STRIDE),
                sParams,
                sWorld, (long) (worldBoxes.length / WORLD_BOX_STRIDE),
                sTriangles, (long) triangleCount,
                sSelf,
                gpuMode,
                sOut, outCount);
            FfmStatus.require(written, "cloth gpu self step");
            if (written != outCount) {
                throw new FfmException("cloth gpu self step",
                    "输出长度不符：期望 " + outCount + " 个 float，实际 " + written, null);
            }
            return outCount == 0 ? new float[0] : FfmStatus.readFloats(sOut, outCount);
        } catch (FfmException e) {
            throw e;
        } catch (Throwable t) {
            throw new FfmException("cloth gpu self step", "调用失败", t);
        }
    }
}
