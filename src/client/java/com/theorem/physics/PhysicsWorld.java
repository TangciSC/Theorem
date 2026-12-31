package com.theorem.physics;

import com.theorem.i18n.I18n;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 从 Minecraft 世界收集刚体附近的实际方块碰撞盒。
 *
 * <p>使用与实体相同的 {@link BlockState#getCollisionShape(Level, BlockPos, CollisionContext)}
 * 与 {@link VoxelShape#toAabbs()}，因此能反映台阶、栅栏、楼梯、滑动门等实际碰撞形状，
 * 而不是简单把每个非空气方块当整格立方体。未加载的区块会被跳过，避免触发同步加载。
 *
 * <p>每帧或每个固定步之前调用一次，收集的碰撞盒供接下来的若干固定子步复用；包围盒按
 * 所有刚体的最大线速度/角速度扫掠速率与恒加速度位移外扩，并为碰撞后的速度增长与连续
 * 碰撞检测留出余量。速度项采用“2 × 当前扫掠速率 × 查询时长 + 基础余量”的启发式；
 * 刚体-刚体弹性碰撞可能把轻体弹到约 3 倍速（质量比极大时更高），因此
 * {@link PhysicsScene} 在每个固定步前检查扫掠速率，一旦超过上次查询时的速率就按剩余
 * 时间重新查询，而不是假设一次查询能覆盖整帧。加速度项取 |a|·T²：当查询时长是固定步
 * 的整数倍（≥ 1/120 s）时，它同时覆盖连续位移 ½|a|T² 和半隐式积分多出的 ½|a|·dt·T。
 * 单次查询余量超过 {@link #MAX_SWEPT_MARGIN} 格时，{@link PhysicsScene} 会缩短单次查询
 * 覆盖的步数并逐步重查，避免静默截断造成漏块。
 * 单次查询的方块位置总量有上限（{@link #MAX_BLOCK_VISITS}），
 * 超过时抛出带本地化说明的异常并暂停模拟，避免巨大形状卡死客户端。
 * 与物理预览“非破坏性”一致，这里只读世界，不写任何方块。
 */
public final class PhysicsWorld {

    private static final double BASE_MARGIN = 0.25;
    /**
     * 单次世界查询的扫掠余量上限（格）；连续碰撞检测需要比普通离散宽相更远的查询范围。
     * 超过上限时调用方（{@link PhysicsScene}）应缩短查询时间范围并分步重查。
     */
    public static final double MAX_SWEPT_MARGIN = 12.0;
    /** 单次世界查询允许遍历的方块位置上限（按刚体包围盒体积累计，去重前）。 */
    private static final int MAX_BLOCK_VISITS = 120_000;

    private PhysicsWorld() {}

    /**
     * @param level 客户端世界
     * @param state          当前刚体状态数组（每体 {@link PhysicsBinding#BODY_STRIDE} 个 float）
     * @param horizonSeconds 本帧计划推进的总时长，用于按速度外扩查询范围
     * @return 紧凑排列的世界 AABB 数组，每盒 6 个 float；无碰撞盒时为空数组
     */
    public static float[] collectBoxes(Level level, float[] state, double horizonSeconds) {
        return collectBoxes(level, state, horizonSeconds, null);
    }

    /**
     * 同 {@link #collectBoxes(Level, float[], double)}，但把本帧恒定加速度造成的额外位移
     * （½|a|T²）计入查询余量：只用当前速度外扩时，强加速度下刚体可能在查询范围之外
     * 就撞到方块，导致该方块未被收集而穿透。
     *
     * @param acceleration 本帧加速度（世界系，3 个 float；null 视为 0）
     */
    public static float[] collectBoxes(Level level, float[] state, double horizonSeconds,
                                       float[] acceleration) {
        return collectBoxes(level, state, horizonSeconds, acceleration, 0.0);
    }

    /**
     * 同 {@link #collectBoxes(Level, float[], double, float[])}，但允许调用方给出一个
     * 速率下界 {@code minMotionRate}（米/秒）用于扩大余量：当刚体-刚体碰撞把某个刚体
     * 弹到超过查询时速率时，{@link PhysicsScene} 会回滚到步前位置并按碰撞后的速率重新
     * 查询，使旧位置周围的查询范围覆盖被加速后的整步位移。
     */
    public static float[] collectBoxes(Level level, float[] state, double horizonSeconds,
                                       float[] acceleration, double minMotionRate) {
        if (level == null || state == null || state.length < PhysicsBinding.BODY_STRIDE) {
            return new float[0];
        }
        int bodyCount = state.length / PhysicsBinding.BODY_STRIDE;
        int minYWorld = level.getMinY();
        int maxYWorld = level.getMaxY();
        if (maxYWorld < minYWorld) {
            return new float[0];
        }

        HashSet<Long> visitedBlocks = new HashSet<>();
        BoxBuffer out = new BoxBuffer();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        long plannedVisits = 0L;

        // 以本次查询时所有刚体的最大“线速度 + 转动扫掠速度”统一外扩（2 倍余量），
        // 并加入查询时长内恒加速度造成的位移。碰撞可能提高速度：PhysicsScene 在
        // 每个固定步前比较扫掠速率并重新查询，因此这里不需要一次性覆盖整帧。
        double sharedMargin = sweptMargin(state, horizonSeconds, acceleration, minMotionRate);

        for (int i = 0; i < bodyCount; i++) {
            int base = i * PhysicsBinding.BODY_STRIDE;
            if (state[base + 24] > 0.5f) {
                continue; // 静态刚体不参与世界方块碰撞求解
            }
            double px = state[base];
            double py = state[base + 1];
            double pz = state[base + 2];
            double[] m = PhysicsMath.rotationMatrix(new float[]{
                state[base + 3], state[base + 4], state[base + 5], state[base + 6]
            });
            double hx = state[base + 7];
            double hy = state[base + 8];
            double hz = state[base + 9];
            double ex = Math.abs(m[0]) * hx + Math.abs(m[1]) * hy + Math.abs(m[2]) * hz;
            double ey = Math.abs(m[3]) * hx + Math.abs(m[4]) * hy + Math.abs(m[5]) * hz;
            double ez = Math.abs(m[6]) * hx + Math.abs(m[7]) * hy + Math.abs(m[8]) * hz;
            double margin = sharedMargin;

            int minX = Mth.floor(px - ex - margin);
            int maxX = Mth.floor(px + ex + margin);
            int minZ = Mth.floor(pz - ez - margin);
            int maxZ = Mth.floor(pz + ez + margin);
            int minY = Math.max(minYWorld, Mth.floor(py - ey - margin));
            int maxY = Math.min(maxYWorld, Mth.floor(py + ey + margin));
            if (maxY < minY) {
                continue;
            }
            long visits = (long) (maxX - minX + 1) * (long) (maxZ - minZ + 1) * (long) (maxY - minY + 1);
            plannedVisits += visits;
            if (plannedVisits > MAX_BLOCK_VISITS) {
                throw new IllegalStateException(I18n.get("tool.shape.physics.error.query_limit", MAX_BLOCK_VISITS));
            }

            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    for (int x = minX; x <= maxX; x++) {
                        long key = BlockPos.asLong(x, y, z);
                        if (!visitedBlocks.add(key)) {
                            continue;
                        }
                        pos.set(x, y, z);
                        if (!level.hasChunkAt(pos)) {
                            continue;
                        }
                        BlockState blockState = level.getBlockState(pos);
                        if (blockState.isAir()) {
                            continue;
                        }
                        VoxelShape shape = blockState.getCollisionShape(level, pos, CollisionContext.empty());
                        if (shape.isEmpty()) {
                            continue;
                        }
                        List<AABB> boxes = shape.toAabbs();
                        for (AABB box : boxes) {
                            double sx = box.maxX - box.minX;
                            double sy = box.maxY - box.minY;
                            double sz = box.maxZ - box.minZ;
                            if (sx <= 1.0e-4 || sy <= 1.0e-4 || sz <= 1.0e-4) {
                                continue;
                            }
                            out.add(
                                x + box.minX, y + box.minY, z + box.minZ,
                                x + box.maxX, y + box.maxY, z + box.maxZ
                            );
                        }
                    }
                }
            }
        }
        return out.toArray();
    }

    /**
     * 世界查询所需余量（米），不截断：基础余量 + 当前最大线/角扫掠速率 × 查询时长 × 2
     * + 加速度项 |a|·查询时长²。查询时长夹到 [0, 0.1] 秒。加速度项按固定步长 1/120 s
     * 设计：查询时长为固定步整数倍时，|a|T² 同时覆盖连续位移 ½|a|T² 与半隐式积分多出的
     * ½|a|·dt·T（因为 T ≥ dt）。数据非法（非有限）时返回正无穷，调用方会按单步重查。
     */
    public static double requiredSweptMargin(float[] state, double horizonSeconds, float[] acceleration) {
        return requiredSweptMargin(state, horizonSeconds, acceleration, 0.0);
    }

    /**
     * 同 {@link #requiredSweptMargin(float[], double, float[])}，但把扫掠速率至少提高到
     * {@code minMotionRate}（碰撞后速率下界）。参数非法（非有限）时仍返回正无穷。
     */
    public static double requiredSweptMargin(float[] state, double horizonSeconds, float[] acceleration,
                                             double minMotionRate) {
        double horizon = Math.max(0.0, Math.min(0.1, horizonSeconds));
        // 半隐式积分位移 = |v|T + ½|a|T² + ½|a|·dt·T ≤ |v|T + |a|T²（T ≥ dt）。
        double accelerationTerm = accelerationMagnitude(acceleration) * horizon * horizon;
        double rate = maxMotionRate(state);
        if (Double.isFinite(minMotionRate) && minMotionRate > rate) {
            rate = minMotionRate;
        }
        double required = BASE_MARGIN + rate * horizon * 2.0 + accelerationTerm;
        return Double.isFinite(required) ? required : Double.POSITIVE_INFINITY;
    }

    /**
     * 世界查询实际使用的扫掠余量（米）：{@link #requiredSweptMargin} 夹到
     * {@link #MAX_SWEPT_MARGIN}。调用方若需要知道是否被截断，应直接比较未截断值。
     */
    public static double sweptMargin(float[] state, double horizonSeconds, float[] acceleration) {
        return Math.min(MAX_SWEPT_MARGIN, requiredSweptMargin(state, horizonSeconds, acceleration));
    }

    /** 同 {@link #sweptMargin(float[], double, float[])}，带速率下界（见 requiredSweptMargin）。 */
    public static double sweptMargin(float[] state, double horizonSeconds, float[] acceleration,
                                     double minMotionRate) {
        return Math.min(MAX_SWEPT_MARGIN,
            requiredSweptMargin(state, horizonSeconds, acceleration, minMotionRate));
    }

    /**
     * 所有刚体中最大的“线速度 + 角速度 × 包围球半径”（米/秒）。刚体-刚体碰撞可能提高
     * 这个速率，{@link PhysicsScene} 在每个固定步前用它决定是否需要重新查询世界盒。
     */
    public static double maxMotionRate(float[] state) {
        double sharedMotionRate = 0.0;
        if (state != null) {
            int bodyCount = state.length / PhysicsBinding.BODY_STRIDE;
            for (int i = 0; i < bodyCount; i++) {
                sharedMotionRate = Math.max(sharedMotionRate, motionRate(state, i));
            }
        }
        return sharedMotionRate;
    }

    /** 单个刚体的“线速度 + 角速度 × 包围球半径”（米/秒）；越界索引返回 0。 */
    public static double motionRate(float[] state, int index) {
        if (state == null || index < 0 || (index + 1) * PhysicsBinding.BODY_STRIDE > state.length) {
            return 0.0;
        }
        int base = index * PhysicsBinding.BODY_STRIDE;
        double hx = state[base + 7];
        double hy = state[base + 8];
        double hz = state[base + 9];
        double vx = state[base + 10];
        double vy = state[base + 11];
        double vz = state[base + 12];
        double wx = state[base + 13];
        double wy = state[base + 14];
        double wz = state[base + 15];
        double radius = Math.sqrt(hx * hx + hy * hy + hz * hz);
        double linear = Math.sqrt(vx * vx + vy * vy + vz * vz);
        double angularSweep = Math.sqrt(wx * wx + wy * wy + wz * wz) * radius;
        return linear + angularSweep;
    }

    /**
     * 刚体当前旋转下世界 AABB 的半尺寸 {ex, ey, ez}（与 {@link #collectBoxes} 外扩前的
     * 计算一致）。用于检查旋转后的 AABB 是否仍落在世界查询扩展出的范围内；越界返回 0。
     */
    public static double[] aabbHalfExtents(float[] state, int index) {
        if (state == null || index < 0 || (index + 1) * PhysicsBinding.BODY_STRIDE > state.length) {
            return new double[]{0.0, 0.0, 0.0};
        }
        int base = index * PhysicsBinding.BODY_STRIDE;
        double[] m = PhysicsMath.rotationMatrix(new float[]{
            state[base + 3], state[base + 4], state[base + 5], state[base + 6]
        });
        double hx = state[base + 7];
        double hy = state[base + 8];
        double hz = state[base + 9];
        return new double[]{
            Math.abs(m[0]) * hx + Math.abs(m[1]) * hy + Math.abs(m[2]) * hz,
            Math.abs(m[3]) * hx + Math.abs(m[4]) * hy + Math.abs(m[5]) * hz,
            Math.abs(m[6]) * hx + Math.abs(m[7]) * hy + Math.abs(m[8]) * hz
        };
    }

    /** 恒加速度向量的模（米/秒²）；null 或非有限输入视为 0。 */
    public static double accelerationMagnitude(float[] acceleration) {
        if (acceleration == null || acceleration.length < 3) return 0.0;
        double ax = acceleration[0], ay = acceleration[1], az = acceleration[2];
        if (!Double.isFinite(ax) || !Double.isFinite(ay) || !Double.isFinite(az)) return 0.0;
        return Math.sqrt(ax * ax + ay * ay + az * az);
    }

    /** 可增长的紧凑 f32 缓冲；每盒 6 个 float。 */
    private static final class BoxBuffer {
        private float[] data = new float[PhysicsBinding.WORLD_BOX_STRIDE * 256];
        private int size = 0;

        void add(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
            if (size + PhysicsBinding.WORLD_BOX_STRIDE > data.length) {
                int grown = Math.max(data.length * 2, size + PhysicsBinding.WORLD_BOX_STRIDE);
                data = java.util.Arrays.copyOf(data, grown);
            }
            data[size++] = (float) minX;
            data[size++] = (float) minY;
            data[size++] = (float) minZ;
            data[size++] = (float) maxX;
            data[size++] = (float) maxY;
            data[size++] = (float) maxZ;
        }

        float[] toArray() {
            return java.util.Arrays.copyOf(data, size);
        }
    }
}
