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
 * 元球体素化 FFM 绑定 —— 包装 {@code morescript_metaball_*}。
 *
 * <p>输出布局与 {@link MeshBinding} 相同（12 头 + 每方块 5 个 i32），
 * 因此容量上界复用同一条公式（Rust 侧也共用 `max_out_for_region`）。
 */
public final class MetaballBinding {

    private static final String LIB = "ffm_bridge";

    private static final MethodHandle H_VOXELIZE;
    private static final MethodHandle H_SEGMENTS;
    private static final MethodHandle H_MAX_OUT;

    private static final boolean AVAILABLE;

    static {
        // 点源：sources*, len, threshold, minX,maxX,minY,maxY,minZ,maxZ, mask, eps, out*, cap
        H_VOXELIZE = bindOrNull("morescript_metaball_voxelize", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_FLOAT,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_FLOAT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));

        H_SEGMENTS = bindOrNull("morescript_metaball_segments", FunctionDescriptor.of(
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG,
            ValueLayout.JAVA_FLOAT,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_FLOAT,
            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));

        H_MAX_OUT = bindOrNull("morescript_metaball_max_out",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));

        AVAILABLE = H_VOXELIZE != null;
    }

    private MetaballBinding() {}

    private static MethodHandle bindOrNull(String symbol, FunctionDescriptor fd) {
        return NativeLibraryLoader.tryBind(LIB, symbol, fd).orElse(null);
    }

    public static boolean isAvailable() {
        return AVAILABLE;
    }

    /**
     * 点源元球体素化（{@code sources} 为 {@code (x,y,z,r)} 四元组扁平数组）。
     *
     * @return 结果数组；失败返回 {@code null}
     */
    public static int[] voxelize(double[] sources, float threshold,
                                 int minX, int maxX, int minY, int maxY, int minZ, int maxZ,
                                 int variantMask, float voxelEps) {
        return run(H_VOXELIZE, "metaballVoxelize", sources, threshold,
            minX, maxX, minY, maxY, minZ, maxZ, variantMask, voxelEps);
    }

    /**
     * 线段源元球体素化（{@code sources} 为 {@code (x0,y0,z0,x1,y1,z1,r)} 七元组）。
     */
    public static int[] segments(double[] sources, float threshold,
                                 int minX, int maxX, int minY, int maxY, int minZ, int maxZ,
                                 int variantMask, float voxelEps) {
        return run(H_SEGMENTS, "metaballVoxelizeSegments", sources, threshold,
            minX, maxX, minY, maxY, minZ, maxZ, variantMask, voxelEps);
    }

    private static int[] run(MethodHandle h, String op, double[] sources, float threshold,
                             int minX, int maxX, int minY, int maxY, int minZ, int maxZ,
                             int variantMask, float voxelEps) {
        if (h == null || H_MAX_OUT == null || sources == null) return null;

        try (Arena arena = Arena.ofConfined()) {
            long cap = (long) H_MAX_OUT.invokeExact(minX, maxX, minY, maxY, minZ, maxZ);
            if (cap <= 0) return null;

            MemorySegment sSrc = arena.allocateFrom(ValueLayout.JAVA_DOUBLE, sources);
            MemorySegment sOut = arena.allocate(ValueLayout.JAVA_INT, cap);

            long n = (long) h.invokeExact(
                sSrc, (long) sources.length, threshold,
                minX, maxX, minY, maxY, minZ, maxZ,
                variantMask, voxelEps,
                sOut, cap);

            if (!FfmStatus.isOk(n)) return null;
            return FfmStatus.readInts(sOut, n);

        } catch (Throwable t) {
            throw new FfmException(op, "调用失败", t);
        }
    }
}
