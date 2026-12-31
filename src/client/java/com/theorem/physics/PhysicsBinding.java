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
 * 刚体物理 FFM 绑定 —— 包装 {@code theorem_physics_step}。
 *
 * <p>沿用项目 FFM 约定：输入由调用方持有并复制到 {@link Arena}，输出写入调用方预分配缓冲，
 * 不在 Rust 与 Java 之间转移内存所有权。步进是纯函数：Java 传入当前状态、世界碰撞盒和参数，
 * Rust 返回下一状态。布局常量必须与 {@code physics_lib} 的 crate 文档保持一致。
 */
public final class PhysicsBinding {

    private static final String LIB = "ffm_bridge";
    private static final MethodHandle H_STEP;
    private static final MethodHandle H_STEP_TRACED;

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
}
