package com.morescript.tools.patina;

import com.moulberry.axiom.BlueNoiseArray;
import com.moulberry.axiom.block_maps.BlockColourMap;
import com.moulberry.axiomclientapi.funcinterfaces.TriIntConsumer;
import com.morescript.jni.NativeLibLoader;
import com.morescript.jni.NativePatina;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.level.BlockGetter;

import java.util.List;
import java.util.function.Consumer;

/**
 * 曲度着色引擎:按方块表面曲度对选中方块着色。
 *
 * 曲度分数:半径 radius 邻域加权实心密度相对"完美平面"基准的偏差,归一化到 [-1,1]。
 *   凸角(凸出角落)   → +1 (最亮)
 *   凸边(凸出边缘)   → 中正 (亮)
 *   平面             → 0 (原色)
 *   凹(内凹/接缝/坑) → 负 (暗)
 *
 * 半径由用户滑块控制(1..MAX_RADIUS),单半径计算保证曲度场连续(相邻方块尺度一致)。
 *
 * 权重按曼哈顿层衰减 w(m)=1/m;每个半径数值标定 完美平面(+Y 暴露半空间)与
 *   凸角(1/8 象限)基准,归一化使凸角=+1、平面=0(朝向无关:旋转对称)。
 *
 * 平滑混合(pickMixed):LAB 最近色匹配是离散的(相邻曲度可能跳到不同方块),
 *   取 top-K 候选按与目标色的距离倒数归一化百分比,用 32^3 蓝噪声
 *   (Axiom BlueNoiseArray, 与 Autoshade 同款)做累积区间加权选择 —— 曲度
 *   连续变化区两个候选方块按比例穿插,形成平滑渐变观感。蓝噪声确定性:
 *   预览与执行结果一致,无团簇。
 *
 * 性能:shadeRegion 将选区包围盒(+radius 填充)一次性读入内存网格,
 *   逐方块纯内存邻域查询;包围盒超大时自动降级为逐方块直读世界。
 */
public final class CurvatureEngine {

    /** 滑块最大半径:可检测特征尺度约 2*MAX_RADIUS 格。 */
    public static final int MAX_RADIUS = 8;

    /** 最小 ΔL 阈值:低于该幅度不替换(平面/弱曲度保持原样,明度模式)。 */
    public static final float MIN_DL = 0.5f;

    /** 色带模式平面死区:|曲度| 低于该值不替换(平面保持原方块,色带只作用于凸/凹)。 */
    public static final float RAMP_PLANAR_DEADBAND = 0.05f;

    /** 匹配 flags:与 MimicColorEngine 一致。 */
    public static final int FLAGS = BlockColourMap.FLAG_FULL_CUBE | BlockColourMap.FLAG_NO_TILE_ENTITIES;

    /** 混合候选数(最近色 top-K)。 */
    public static final int MIX_CANDIDATES = 3;

    /** 网格预处理内存上限(格子数),超出走直读世界降级路径。 */
    private static final long MAX_GRID_CELLS = 100_000_000L;

    /** 曼哈顿层权重 w(m)=1/m,索引 m=1..MAX_RADIUS*3。 */
    private static final float[] W_LAYER;

    /** 各半径 完美平面 加权基准。 */
    private static final float[] W_FLAT;

    /** 各半径 凸角 加权基准。 */
    private static final float[] W_CORNER;

    static {
        int maxM = MAX_RADIUS * 3;
        W_LAYER = new float[maxM + 1];
        for (int m = 1; m <= maxM; m++) W_LAYER[m] = 1f / m;
        W_FLAT = new float[MAX_RADIUS + 1];
        W_CORNER = new float[MAX_RADIUS + 1];
        for (int r = 1; r <= MAX_RADIUS; r++) {
            W_FLAT[r] = weightedPattern(r, false);
            W_CORNER[r] = weightedPattern(r, true);
        }
    }

    /** 着色结果回调。 */
    @FunctionalInterface
    public interface Sink {
        void add(int x, int y, int z, BlockState state);
    }

    /**
     * 着色决策(明度偏移 / 色带映射等由调用方闭包实现)。
     * 返回 null 表示不替换该方块。
     */
    @FunctionalInterface
    public interface Shader {
        BlockState shade(BlockState st, Vec3 lab, float curvature, int x, int y, int z);
    }

    private CurvatureEngine() {}

    /** 方块是否计入体量(非空气且非流体)。 */
    public static boolean isSolid(BlockState st) {
        return !st.isAir() && st.getFluidState().isEmpty();
    }

    /**
     * 对选区内每个坐标计算着色并回调。selection 提供选中坐标流(如 SelectionBuffer::forEach)。
     * 大包围盒走网格预处理,超限降级直读世界。
     */
    public static void shadeRegion(BlockGetter world,
            int selMinX, int selMinY, int selMinZ,
            int selMaxX, int selMaxY, int selMaxZ,
            int radius, Consumer<TriIntConsumer> selection, Shader shader, Sink sink) {
        int r = Math.max(1, Math.min(radius, MAX_RADIUS));
        long cells = (long) (selMaxX - selMinX + 1 + 2L * r)
                * (selMaxY - selMinY + 1 + 2L * r)
                * (selMaxZ - selMinZ + 1 + 2L * r);
        if (cells <= MAX_GRID_CELLS) {
            shadeRegionGrid(world, selMinX, selMinY, selMinZ, selMaxX, selMaxY, selMaxZ,
                r, selection, shader, sink);
        } else {
            shadeRegionDirect(world, r, selection, shader, sink);
        }
    }

    /** 网格预处理路径:包围盒(+填充)一次性读入内存,逐方块纯内存查询。 */
    private static void shadeRegionGrid(BlockGetter world,
            int selMinX, int selMinY, int selMinZ,
            int selMaxX, int selMaxY, int selMaxZ,
            int radius, Consumer<TriIntConsumer> selection, Shader shader, Sink sink) {
        int pad = radius;
        int sizeX = selMaxX - selMinX + 1 + 2 * pad;
        int sizeY = selMaxY - selMinY + 1 + 2 * pad;
        int sizeZ = selMaxZ - selMinZ + 1 + 2 * pad;
        int strideYZ = sizeY * sizeZ;
        byte[] solid = new byte[sizeX * strideYZ];

        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        int idx = 0;
        for (int x = -pad; x < sizeX - pad; x++) {
            for (int y = -pad; y < sizeY - pad; y++) {
                for (int z = -pad; z < sizeZ - pad; z++) {
                    if (isSolid(world.getBlockState(m.set(selMinX + x, selMinY + y, selMinZ + z)))) {
                        solid[idx] = 1;
                    }
                    idx++;
                }
            }
        }

        final int fStrideYZ = strideYZ;
        final int fSizeX = sizeX, fSizeY = sizeY, fSizeZ = sizeZ, fPad = pad;
        final int fMinX = selMinX, fMinY = selMinY, fMinZ = selMinZ;
        final int fRadius = radius;
        final Shader fShader = shader;
        final byte[] fSolid = solid;
        if (runNativeCurvatures(world, fSolid, fSizeX, fSizeY, fSizeZ, fPad,
                fMinX, fMinY, fMinZ, fRadius, selection, m, fShader, sink)) {
            return;
        }
        selection.accept((x, y, z) -> {
            float c = curvatureAt(fSolid, fSizeX, fSizeY, fSizeZ, fStrideYZ, fPad,
                fMinX, fMinY, fMinZ, fRadius, x, y, z);
            BlockState st = world.getBlockState(m.set(x, y, z));
            if (!isSolid(st)) return;
            Vec3 lab = BlockColourMap.getLab(st.getBlock());
            BlockState shaded = fShader.shade(st, lab, c, x, y, z);
            if (shaded != null) sink.add(x, y, z, shaded);
        });
    }

    /**
     * 原生路径:Rust(rayon) 并行曲度 + Java 匹配循环。
     * 任意失败(DLL 缺失/数组异常/计算 panic)返回 false,调用方回退 Java 实现。
     */
    private static boolean runNativeCurvatures(BlockGetter world, byte[] solid,
            int sizeX, int sizeY, int sizeZ, int pad,
            int minX, int minY, int minZ, int radius,
            Consumer<TriIntConsumer> selection, BlockPos.MutableBlockPos m,
            Shader shader, Sink sink) {
        try {
        // 26.2 FFM 迁移：原生库加载已由 com.morescript.ffm.NativeLibraryLoader
        // 惰性完成，无需在此预热。
            if (!NativeLibLoader.isPatinaLoaded()) return false;

            int[] cnt = { 0 };
            selection.accept((x, y, z) -> cnt[0]++);
            if (cnt[0] == 0) return true;
            int[] coords = new int[cnt[0] * 3];
            int[] i = { 0 };
            selection.accept((x, y, z) -> {
                coords[i[0]++] = x;
                coords[i[0]++] = y;
                coords[i[0]++] = z;
            });

            float[] curv = NativePatina.curvatures(solid,
                sizeX, sizeY, sizeZ, coords, radius, pad, minX, minY, minZ,
                W_LAYER, W_FLAT, W_CORNER);
            if (curv == null || curv.length != cnt[0]) return false;

            for (int k = 0; k < cnt[0]; k++) {
                int x = coords[k * 3], y = coords[k * 3 + 1], z = coords[k * 3 + 2];
                BlockState st = world.getBlockState(m.set(x, y, z));
                if (!isSolid(st)) continue;
                Vec3 lab = BlockColourMap.getLab(st.getBlock());
                BlockState shaded = shader.shade(st, lab, curv[k], x, y, z);
                if (shaded != null) sink.add(x, y, z, shaded);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 降级路径:逐方块直读世界(超大包围盒时避免内存爆炸)。 */
    private static void shadeRegionDirect(BlockGetter world, int radius,
            Consumer<TriIntConsumer> selection, Shader shader, Sink sink) {
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        final int fRadius = radius;
        final Shader fShader = shader;
        selection.accept((x, y, z) -> {
            float c = curvatureAtWorld(world, m, fRadius, x, y, z);
            BlockState st = world.getBlockState(m.set(x, y, z));
            if (!isSolid(st)) return;
            Vec3 lab = BlockColourMap.getLab(st.getBlock());
            BlockState shaded = fShader.shade(st, lab, c, x, y, z);
            if (shaded != null) sink.add(x, y, z, shaded);
        });
    }

    /** 网格版曲度(固定半径)。 */
    private static float curvatureAt(byte[] solid, int sizeX, int sizeY, int sizeZ, int strideYZ,
            int pad, int minX, int minY, int minZ, int radius, int x, int y, int z) {
        int bx = x - minX + pad;
        int by = y - minY + pad;
        int bz = z - minZ + pad;
        float w = 0f;
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    int base = (bx + dx) * strideYZ + (by + dy) * sizeZ + (bz + dz);
                    if (solid[base] != 0) {
                        w += W_LAYER[Math.abs(dx) + Math.abs(dy) + Math.abs(dz)];
                    }
                }
            }
        }
        return normalize(w, radius);
    }

    /** 世界直读版曲度(固定半径)。 */
    private static float curvatureAtWorld(BlockGetter world, BlockPos.MutableBlockPos m, int radius,
            int x, int y, int z) {
        float w = 0f;
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dx = -radius; dx <= radius; dx++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    if (isSolid(world.getBlockState(m.set(x + dx, y + dy, z + dz)))) {
                        w += W_LAYER[Math.abs(dx) + Math.abs(dy) + Math.abs(dz)];
                    }
                }
            }
        }
        return normalize(w, radius);
    }

    /** 加权值 → 归一化曲度:平面=0, 凸角=+1, 凹侧 clamp -1。 */
    private static float normalize(float weighted, int r) {
        float c = (W_FLAT[r] - weighted) / (W_FLAT[r] - W_CORNER[r]);
        return Math.max(-1f, Math.min(1f, c));
    }

    /** 数值标定:完美平面(+Y 暴露半空间)或凸角(1/8 象限)的加权和。 */
    private static float weightedPattern(int r, boolean corner) {
        float w = 0f;
        for (int dz = -r; dz <= r; dz++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dx = -r; dx <= r; dx++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    boolean solid = corner ? (dx <= 0 && dy <= 0 && dz <= 0) : (dy <= 0);
                    if (solid) {
                        w += W_LAYER[Math.abs(dx) + Math.abs(dy) + Math.abs(dz)];
                    }
                }
            }
        }
        return w;
    }

    /**
     * 平滑混合:目标 LAB 色 → top-K 最近色候选 → 距离倒数权重归一化 →
     * 蓝噪声累积区间选择(确定性,预览=执行;无团簇)。
     */
    public static BlockState pickMixed(Vec3 target, int x, int y, int z) {
        List<BlockState> cands = BlockColourMap.getNearestLabN(target.x, target.y, target.z, FLAGS, MIX_CANDIDATES);
        if (cands == null || cands.isEmpty()) return null;
        if (cands.size() == 1) return cands.get(0);

        float[] w = new float[cands.size()];
        float sum = 0f;
        for (int i = 0; i < cands.size(); i++) {
            Vec3 cl = BlockColourMap.getLab(cands.get(i).getBlock());
            double dx = cl.x - target.x, dy = cl.y - target.y, dz = cl.z - target.z;
            double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
            float wi = (float) (1.0 / (d + 0.01));
            w[i] = wi;
            sum += wi;
        }
        float n = BlueNoiseArray.NOISE[(x & 31) | ((y & 31) << 5) | ((z & 31) << 10)];
        float f = n * sum;
        for (int i = 0; i < cands.size(); i++) {
            f -= w[i];
            if (f <= 0f) return cands.get(i);
        }
        return cands.get(cands.size() - 1);
    }
}
