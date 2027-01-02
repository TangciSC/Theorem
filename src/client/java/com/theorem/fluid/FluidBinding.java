package com.theorem.fluid;

import com.theorem.ffm.NativeLibraryLoader;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;

/**
 * 流体求解 FFM 绑定（Rust {@code fluid_gpu} 经 {@code ffm_bridge} 导出）。
 *
 * <p>与布料 FFI 相同约定：创建返回非 0 句柄（失败 0）；推进返回写入的粒子数或负错误码。
 * 旧 DLL 没有 {@code theorem_fluid_*} 符号时所有能力查询返回 false，调用方应显示本地化提示。
 */
public final class FluidBinding {
    private static final String LIB = "ffm_bridge";

    private static final MethodHandle H_CREATE;
    private static final MethodHandle H_UPDATE_PARAMS;
    private static final MethodHandle H_ADVANCE;
    private static final MethodHandle H_ADVANCE_RENDER;
    private static final MethodHandle H_READ_SPRAY;
    private static final MethodHandle H_SET_PUSH;
    private static final MethodHandle H_LAST_ERROR;
    private static final MethodHandle H_DESTROY;

    /** 参数块长度：布局见 Rust {@code ffm_bridge/src/fluid.rs} 模块注释。 */
    public static final int PARAM_FLOATS = 18;

    static {
        H_CREATE = NativeLibraryLoader.tryBind(LIB, "theorem_fluid_create", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, // nx ny nz
            ValueLayout.JAVA_FLOAT,                                            // cell_size
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,                        // positions, count
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,                        // boxes, box_count
            ValueLayout.ADDRESS,                                               // params
            ValueLayout.JAVA_INT                                               // gpu_mode
        )).orElse(null);
        H_UPDATE_PARAMS = NativeLibraryLoader.tryBind(LIB, "theorem_fluid_update_params", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS)).orElse(null);
        H_ADVANCE = NativeLibraryLoader.tryBind(LIB, "theorem_fluid_advance", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_LONG,                                             // handle
            ValueLayout.JAVA_FLOAT,                                            // dt
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG                         // out, out_cap
        )).orElse(null);
        H_ADVANCE_RENDER = NativeLibraryLoader.tryBind(LIB, "theorem_fluid_advance_render", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_LONG,                                             // handle
            ValueLayout.JAVA_FLOAT,                                            // dt
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG                         // out, out_cap
        )).orElse(null);
        H_READ_SPRAY = NativeLibraryLoader.tryBind(LIB, "theorem_fluid_read_spray", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_LONG,                                             // handle
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG                         // out, out_cap
        )).orElse(null);
        H_SET_PUSH = NativeLibraryLoader.tryBind(LIB, "theorem_fluid_set_push", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT,
            ValueLayout.JAVA_FLOAT,
            ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT,
            ValueLayout.JAVA_FLOAT)).orElse(null);
        H_LAST_ERROR = NativeLibraryLoader.tryBind(LIB, "theorem_fluid_last_error", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)).orElse(null);
        H_DESTROY = NativeLibraryLoader.tryBind(LIB, "theorem_fluid_destroy", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG)).orElse(null);
    }

    private FluidBinding() {}

    /** 原生库是否包含流体入口。 */
    public static boolean isAvailable() {
        return H_CREATE != null && H_ADVANCE != null && H_DESTROY != null;
    }

    /** 紧凑渲染路径（4n 位置+泡沫回读 + 水花粒子回读）是否可用；旧 DLL 时回退到 {@link #advance}。 */
    public static boolean isRenderPathAvailable() {
        return H_ADVANCE_RENDER != null && H_READ_SPRAY != null;
    }

    /**
     * 创建流体会话。
     *
     * @param positions 本地坐标 xyz（3n 个 f32）
     * @param boxes     本地坐标 AABB（6m 个 f32，min xyz / max xyz）
     * @param params    18 个 f32（见 Rust 侧布局）
     * @param gpuMode   1 自动，2 Vulkan，3 DX12，4 GL
     * @return 非 0 句柄；不可用/失败返回 0
     */
    public static long create(int nx, int ny, int nz, float cellSize, float[] positions, float[] boxes,
                              float[] params, int gpuMode) {
        if (H_CREATE == null || positions == null || params == null || params.length < PARAM_FLOATS
            || boxes == null || positions.length == 0 || positions.length % 3 != 0) return 0L;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sPos = arena.allocateFrom(ValueLayout.JAVA_FLOAT, positions);
            MemorySegment sBox = boxes.length == 0 ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_FLOAT, boxes);
            MemorySegment sParams = arena.allocateFrom(ValueLayout.JAVA_FLOAT, params);
            long handle = (long) H_CREATE.invokeExact(
                nx, ny, nz, cellSize,
                sPos, (long) (positions.length / 3),
                sBox, (long) (boxes.length / 6),
                sParams, gpuMode);
            return handle > 0L ? handle : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    /** 更新动力学参数（布局同 params）。返回是否成功。 */
    public static boolean updateParams(long handle, float[] params) {
        if (handle == 0L || H_UPDATE_PARAMS == null || params == null || params.length < PARAM_FLOATS) return false;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sParams = arena.allocateFrom(ValueLayout.JAVA_FLOAT, params);
            long r = (long) H_UPDATE_PARAMS.invokeExact(handle, sParams);
            return r == 0L;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 推进一帧并回读。{@code out} 原数组需至少 7n 个 f32，布局 [pos(3n), vel(3n), foam(n)]。
     *
     * @return 成功写入的粒子数；失败返回负数（0 表示不可用/失败）
     */
    public static int advance(long handle, float dt, float[] out) {
        if (handle == 0L || out == null || out.length == 0) return 0;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sOut = arena.allocate(out.length * (long) Float.BYTES);
            long r = (long) H_ADVANCE.invokeExact(handle, dt, sOut, (long) out.length);
            if (r <= 0L) return (int) Math.max(r, Integer.MIN_VALUE);
            // 返回的 r 是粒子数；实际写入的是 7n 个 f32（pos 3n + vel 3n + foam n）。
            long floats = r * 7L;
            if (floats > out.length) return -1;
            MemorySegment.copy(sOut, ValueLayout.JAVA_FLOAT, 0, out, 0, (int) floats);
            return (int) r;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 紧凑渲染路径：推进一帧并只回读渲染所需的 4n 个 f32（[x,y,z,foam] × n），
     * 同时把本帧水花粒子缓存在原生句柄里供 {@link #readSpray} 读取。
     *
     * @return 粒子数；失败返回负数/0
     */
    public static int advanceRender(long handle, float dt, float[] out4) {
        if (handle == 0L || H_ADVANCE_RENDER == null || out4 == null || out4.length == 0) return 0;
        try (Arena arena = Arena.ofConfined()) {
            long need = (long) out4.length * Integer.BYTES;
            MemorySegment sOut = arena.allocate(need);
            long r = (long) H_ADVANCE_RENDER.invokeExact(handle, dt, sOut, (long) out4.length);
            if (r <= 0L) return (int) Math.max(r, Integer.MIN_VALUE);
            long floats = r * 4L;
            if (floats > out4.length) return -1;
            MemorySegment.copy(sOut, ValueLayout.JAVA_FLOAT, 0, out4, 0, (int) floats);
            return (int) r;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 读取上一次 {@link #advanceRender} 产生的水花粒子：输出 4m 个 f32（[x,y,z,size] × m）。
     * {@code out4} 容量不足时原生层截断到 capacity/4 个；返回写入的水花粒子数。
     */
    public static int readSpray(long handle, float[] out4) {
        if (handle == 0L || H_READ_SPRAY == null || out4 == null || out4.length < 4) return 0;
        try (Arena arena = Arena.ofConfined()) {
            long bytes = (long) out4.length * Float.BYTES;
            MemorySegment sOut = arena.allocate(bytes);
            long r = (long) H_READ_SPRAY.invokeExact(handle, sOut, (long) out4.length);
            if (r <= 0L) return 0;
            long floats = r * 4L;
            if (floats > out4.length) {
                r = out4.length / 4L;
                floats = r * 4L;
            }
            MemorySegment.copy(sOut, ValueLayout.JAVA_FLOAT, 0, out4, 0, (int) floats);
            return (int) r;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 设置交互推球（本地坐标；半径 ≤0 关闭）。 */
    public static boolean setPush(long handle, float cx, float cy, float cz, float radius,
                                  float vx, float vy, float vz, float strength) {
        if (handle == 0L || H_SET_PUSH == null) return false;
        try {
            long r = (long) H_SET_PUSH.invokeExact(handle, cx, cy, cz, radius, vx, vy, vz, strength);
            return r == 0L;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 最近一次原生错误信息（UTF-8）；无错误/不可用返回空串。 */
    public static String lastError(long handle) {
        if (handle == 0L || H_LAST_ERROR == null) return "";
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate(1024);
            long r = (long) H_LAST_ERROR.invokeExact(handle, buf, 1024L);
            if (r <= 0L) return "";
            byte[] bytes = new byte[(int) r];
            MemorySegment.copy(buf, ValueLayout.JAVA_BYTE, 0, bytes, 0, (int) r);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    /** 销毁会话（幂等）。 */
    public static void destroy(long handle) {
        if (handle == 0L || H_DESTROY == null) return;
        try {
            long ignored = (long) H_DESTROY.invokeExact(handle);
        } catch (Throwable ignored) {
        }
    }
}
