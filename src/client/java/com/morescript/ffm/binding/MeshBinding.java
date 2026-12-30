package com.morescript.ffm.binding;

import com.morescript.ffm.FfmException;
import com.morescript.ffm.FfmStatus;
import com.morescript.ffm.NativeLibraryLoader;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/**
 * 体素化与重采样 FFM 绑定 —— 包装 {@code morescript_mesh_*}。
 *
 * <h2>输出布局（照抄 Rust 侧契约）</h2>
 * {@code voxelize} 的结果是「12 个统计头 + 每方块 {@code BLOCK_STRIDE(5)} 个 i32」
 * 的紧凑数组。因此缓冲上界是
 * {@code HEADER_SIZE + nx*ny*nz*BLOCK_STRIDE}，由
 * {@code morescript_mesh_voxelize_max_out} 提供。
 *
 * <p>调用流程固定为两步：先问上界 → 分配 → 调用。虽然每次都问一次，
 * 但该函数只是几次整数乘加，相对于体素化本身（数十到上千毫秒）可忽略。
 *
 * <h2>与 JNI 版的行为对齐</h2>
 * JNI 版失败返回 {@code null}，本绑定同样返回 {@code null}（不抛异常），
 * 以便上层 {@code VoxelizationHelper} 的现有回退逻辑无需改动。
 */
public final class MeshBinding {

    private static final String LIB = "ffm_bridge";

    private static final MethodHandle H_VOXELIZE;
    private static final MethodHandle H_VOXELIZE_MAX_OUT;
    private static final MethodHandle H_RESAMPLE;
    private static final MethodHandle H_THIN_SET_THRESHOLD;

    private static final boolean AVAILABLE;

    static {
        H_VOXELIZE = bindOrNull("morescript_mesh_voxelize", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,   // verts, len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,   // faces, len
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,  // min xyz
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,  // max xyz
            ValueLayout.JAVA_INT,                          // convex
            ValueLayout.JAVA_INT,                          // solidMode
            ValueLayout.JAVA_INT,                          // deepRoundMode (0=A/1=B/2=D/3=C)
            ValueLayout.JAVA_INT,                          // gpuMode (0=off/1=auto/2=vulkan/3=dx12/4=gl)
            ValueLayout.JAVA_INT,                          // variantMask
            ValueLayout.JAVA_FLOAT,                        // voxelEps
            ValueLayout.JAVA_INT,                          // collectStats
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));  // out, cap

        H_VOXELIZE_MAX_OUT = bindOrNull("morescript_mesh_voxelize_max_out",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

        H_RESAMPLE = bindOrNull("morescript_mesh_resample", FunctionDescriptor.of(
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,   // grid, len
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,   // gridW, gridH
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,   // gx0, gy0
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,  // drawSize, voxelSize, layers
            ValueLayout.JAVA_INT,                          // complementary
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,   // enabled, len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,   // masks, len
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,   // areas, len
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,   // vx0, vy0
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,   // vx1, vy1
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));  // out, len

        H_THIN_SET_THRESHOLD = bindOrNull("morescript_thin_set_threshold",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_FLOAT));

        AVAILABLE = H_VOXELIZE != null;
    }

    /**
     * 设置薄区域阈值（方块；严格小于它算「细」）。
     *
     * <p>只影响 `variant_mask` 打开薄分区调试位（bit 30）时的分区判定，
     * 不改变 {@link #voxelize} 的签名与既有输出。
     *
     * @return 原生侧是否接受（库不可用或参数非法返回 false）
     */
    public static boolean thinSetThreshold(float threshold) {
        if (H_THIN_SET_THRESHOLD == null) return false;
        try {
            return ((int) H_THIN_SET_THRESHOLD.invokeExact(threshold)) == 1;
        } catch (Throwable t) {
            return false;
        }
    }

    private MeshBinding() {}

    private static MethodHandle bindOrNull(String symbol, FunctionDescriptor fd) {
        return NativeLibraryLoader.tryBind(LIB, symbol, fd).orElse(null);
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    // ==================================================================
    // 体素化
    // ==================================================================

    /**
     * 三角网格体素化。
     *
     * @return 结果数组（含 12 个统计头）；失败返回 {@code null}
     */
    public static int[] voxelize(double[] vertices, int[] faces,
                                 int minX, int minY, int minZ,
                                 int maxX, int maxY, int maxZ,
                                 boolean convex, boolean solidMode, int deepRoundMode, int gpuMode, int variantMask,
                                 float voxelEps, boolean collectStats) {
        if (H_VOXELIZE == null || H_VOXELIZE_MAX_OUT == null) return null;
        if (vertices == null || faces == null) return null;

        try (Arena arena = Arena.ofConfined()) {
            // 1) 问输出上界（12 + 区域体积 × BLOCK_STRIDE）
            long cap = (long) H_VOXELIZE_MAX_OUT.invokeExact(
                minX, minY, minZ, maxX, maxY, maxZ);
            if (cap <= 0) return null;

            // 2) 输入零拷贝上传（一次必要复制），输出预分配
            MemorySegment sVerts = arena.allocateFrom(ValueLayout.JAVA_DOUBLE, vertices);
            MemorySegment sFaces = arena.allocateFrom(ValueLayout.JAVA_INT, faces);
            MemorySegment sOut = arena.allocate(ValueLayout.JAVA_INT, cap);

            // 3) 调用
            long n = (long) H_VOXELIZE.invokeExact(
                sVerts, (long) vertices.length,
                sFaces, (long) faces.length,
                minX, minY, minZ, maxX, maxY, maxZ,
                convex ? 1 : 0, solidMode ? 1 : 0, deepRoundMode, gpuMode, variantMask, voxelEps, collectStats ? 1 : 0,
                sOut, cap);

            if (!FfmStatus.isOk(n)) return null;
            return FfmStatus.readInts(sOut, n);

        } catch (Throwable t) {
            throw new FfmException("voxelize", "调用失败", t);
        }
    }

    // ==================================================================
    // 重采样
    // ==================================================================

    /**
     * 蓝图重采样（in-place 写 {@code out}）。
     *
     * @return 成功与否；失败返回 {@code false}（与 JNI 的 boolean 语义一致）
     */
    public static boolean resample(byte[] grid, int gridW, int gridH,
                                   int gx0, int gy0,
                                   int drawSize, int voxelSize, int layers,
                                   boolean complementary,
                                   byte[] enabled, long[] masksBits, int[] areas,
                                   int vx0, int vy0, int vx1, int vy1,
                                   int[] out) {
        if (H_RESAMPLE == null || grid == null || out == null) return false;

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment sGrid = arena.allocateFrom(ValueLayout.JAVA_BYTE, grid);
            MemorySegment sEnabled = enabled == null || enabled.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_BYTE, enabled);
            MemorySegment sMasks = masksBits == null || masksBits.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_LONG, masksBits);
            MemorySegment sAreas = areas == null || areas.length == 0
                ? MemorySegment.NULL
                : arena.allocateFrom(ValueLayout.JAVA_INT, areas);
            // 输出先拷进堆外，调用后写回 —— 与 Rust 侧"成功才写出"配合，
            // 保证失败时 out 保持原值，不会出现半写入
            MemorySegment sOut = arena.allocateFrom(ValueLayout.JAVA_INT, out);

            int ok = (int) H_RESAMPLE.invokeExact(
                sGrid, (long) grid.length,
                gridW, gridH, gx0, gy0,
                drawSize, voxelSize, layers,
                complementary ? 1 : 0,
                sEnabled, (long) (enabled == null ? 0 : enabled.length),
                sMasks, (long) (masksBits == null ? 0 : masksBits.length),
                sAreas, (long) (areas == null ? 0 : areas.length),
                vx0, vy0, vx1, vy1,
                sOut, (long) out.length);

            if (ok == 0) return false;

            MemorySegment.copy(sOut, ValueLayout.JAVA_INT, 0, out, 0, out.length);
            return true;

        } catch (Throwable t) {
            throw new FfmException("resample", "调用失败", t);
        }
    }
}
