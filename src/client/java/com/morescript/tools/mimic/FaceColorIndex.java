package com.morescript.tools.mimic;

import com.moulberry.axiom.utils.OkLabColourUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.GlazedTerracottaBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按观察面建立的方块颜色索引（OKLab），供「色带生成器」做主要面加权匹配。
 *
 * <h2>为什么需要它</h2>
 * 项目现有的两条取色路径都<b>不区分面</b>：
 * <ul>
 *   <li>Axiom {@code BlockColourMap} 把 6 个面、所有贴图加权合并成<b>一个</b> OKLab 值
 *       （{@code BlockColourComputation.java:60-90}）；</li>
 *   <li>本项目 {@code BlockColorPalette.averageTextureColor}（{@code :318-351}）
 *       只取 {@code getParticleMaterial(state)} 的<b>单张</b>贴图做 RGB 平均。</li>
 * </ul>
 * 于是原木、石英柱、草方块这类各面差异大的方块，匹配色与玩家实际看到的那一面不符。
 * 本类改为<b>逐方向</b>建表：UP/DOWN/NORTH/SOUTH/EAST/WEST 六个面各一份平均色，
 * 另加 AVERAGE（六面按 quad 数合并，供对照）。匹配时按用户选定的「主要面」加权。
 *
 * <h2>贴图像素从哪来</h2>
 * 与 {@code BlockColorPalette} 同一口径、同一理由：<b>不走</b> {@code SpriteContents}
 * 的 private 图像字段（那需要 accesswidener 或 accessor mixin），而是用
 * {@code ResourceManager} 直接读原始 PNG（{@code ImageIO}）。
 * 每个面的贴图名从模型 quad 上取（{@code materialInfo().sprite().contents().name()}），
 * 这一步只需要名字、不需要像素，因此完全绕开了私有字段。
 *
 * <p>贴图平均色按 {@link Identifier} 缓存（同一张贴图被大量方块复用）；
 * 动画贴图只取首帧，与 {@code BlockColorPalette} 的 {@code h = min(h, w)} 处理一致；
 * alpha &lt; 128 的像素丢弃，同样沿用既有口径。
 *
 * <h2>性能</h2>
 * 全量构建覆盖上千个方块状态 × 6 方向；模型烘焙访问与贴图读取都走并行流。
 * 构建结果一次性发布为只读表，匹配阶段不再分配。
 */
public final class FaceColorIndex {

    /** 索引方向：6 个面 + AVERAGE（六面按 quad 数合并）。 */
    public enum Face {
        UP, DOWN, NORTH, SOUTH, EAST, WEST, AVERAGE;

        public static final int COUNT = 7;

        public static Face of(Direction dir) {
            if (dir == null) return AVERAGE;
            return switch (dir) {
                case UP -> UP;
                case DOWN -> DOWN;
                case NORTH -> NORTH;
                case SOUTH -> SOUTH;
                case EAST -> EAST;
                case WEST -> WEST;
            };
        }

        /** 中文短名（供 UI 下拉；调用方负责双语翻译键的完整性）。 */
        public String label() {
            return switch (this) {
                case UP -> "UP";
                case DOWN -> "DOWN";
                case NORTH -> "NORTH";
                case SOUTH -> "SOUTH";
                case EAST -> "EAST";
                case WEST -> "WEST";
                case AVERAGE -> "AVERAGE";
            };
        }
    }

    /** 匹配时排除矿石（{@code *_ore}）：斑点纹理本身是混合色，作纯色块观感差。 */
    public static final int FLAG_EXCLUDE_ORES = 1;
    /** 匹配时排除图案陶瓦（glazed terracotta）：花纹明显。 */
    public static final int FLAG_EXCLUDE_GLAZED = 2;
    /**
     * 匹配时排除<b>透明方块</b>：玻璃、冰、粘液块、树叶等 —— 它们是完整立方体，
     * 但 {@code canOcclude()} 为 false。
     *
     * <p><b>必须排除的理由</b>：染色玻璃的贴图是「纯色 + 半透明」，其平均色极其饱和，
     * 会在匹配中大量抢走目标色；但玻璃在世界里是透明的，实际观感 = 背景色叠玻璃色，
     * 与目标色根本不是一回事。选了它，色带就会「颜色对不上、观感发空」。
     */
    public static final int FLAG_EXCLUDE_TRANSPARENT = 4;
    /** 默认排除这三类。 */
    public static final int FLAG_DEFAULT =
        FLAG_EXCLUDE_ORES | FLAG_EXCLUDE_GLAZED | FLAG_EXCLUDE_TRANSPARENT;

    /** 主要面预筛候选数：先按主要面取最近 K 个，再对候选精算六面加权距离。 */
    private static final int PRESELECT = 48;

    private static final Direction[] DIRECTIONS = Direction.values();

    /** 贴图失败哨兵（空数组），避免 ConcurrentHashMap 拒绝 null。 */
    private static final int[] NO_COLOR = new int[0];

    /**
     * 面内空间网格边长：{@code 4×4 = 16} 块。
     *
     * <p>原实现把一个面压成一个平均色，丢掉全部空间信息；分块后逐块比距离，
     * 能区分「平均色相同但纹理分布不同」的方块。先取 4×4；若观感仍不够细腻可提到 8×8
     * （代价是索引内存 ×4）。
     */
    public static final int GRID = 4;
    /** 面内块数。 */
    public static final int CELLS = GRID * GRID;
    /** {@link #textureAverage} 返回数组里网格数据的起始下标（前 4 位是平均色与 sd）。 */
    private static final int TEX_HEAD = 4;
    /** {@link #textureAverage} 的返回长度。 */
    private static final int TEX_LEN = TEX_HEAD + CELLS * 3;
    /** {@code acc} 数组里网格累加段的起始偏移（之前是每面 L/a/b/权重 + 失败计数）。 */
    private static final int ACC_GRID = Face.COUNT * 5 + 1;
    /** {@code acc} 的完整长度。 */
    private static final int ACC_LEN = ACC_GRID + Face.COUNT * CELLS * 3;

    /**
     * 逐块（16 块）项在总评分里的权重。
     *
     * <p><b>必须小于 1</b>：颜色对是首要目标，图案只该在"颜色相近的候选里"优选。
     * 等权（1.0）会出问题 —— 一个中心色差得远、但 16 块分布恰好像梯度的方块
     * （典型是带图案的旗帜）会打败中心色准确却均匀的纯色块，表现为色带里
     * 冒出颜色完全不对的格子。
     */
    public static final double CELL_WEIGHT = 0.35;

    private static volatile Table built;
    private static final Object BUILD_LOCK = new Object();

    /** 贴图平均 RGB 缓存（不含 tint）。 */
    private static final Map<Identifier, int[]> textureCache = new ConcurrentHashMap<>();

    private FaceColorIndex() {}

    /**
     * 只读索引表。
     *
     * @param states   候选方块状态
     * @param lab      {@code [状态索引][面序 * 3 + {0,1,2}]} 的 OKLab 扁平数组
     * @param excluded    与 states 等长：是否属于矿石或图案陶瓦（供 flags 过滤）
     * @param transparent 与 states 等长：是否为透明方块（玻璃/冰/粘液块/树叶…）
     */
    private record Table(BlockState[] states, double[] lab, boolean[] excluded, boolean[] transparent,
                         /** 每方块的图案强度：贴图亮度标准差（0~255 尺度）。0 = 纯色。 */
                         double[] patternSd,
                         /** 面内 4×4 网格：{@code [状态][面][块*3 + {L,a,b}]}，通道编码为 0~255。 */
                         byte[] cells) {
        int size() {
            return states.length;
        }

        double l(int i, int f) {
            return lab[i * (Face.COUNT * 3) + f * 3];
        }

        double a(int i, int f) {
            return lab[i * (Face.COUNT * 3) + f * 3 + 1];
        }

        double b(int i, int f) {
            return lab[i * (Face.COUNT * 3) + f * 3 + 2];
        }
    }

    /** 懒构建（线程安全；构建期间调用方阻塞）。 */
    public static void ensureBuilt() {
        if (built != null) return;
        synchronized (BUILD_LOCK) {
            if (built != null) return;
            built = build();
        }
    }

    public static boolean isBuilt() {
        return built != null;
    }

    /** 资源重载后贴图可能变化，需重建。 */
    public static void invalidate() {
        synchronized (BUILD_LOCK) {
            built = null;
            textureCache.clear();
        }
    }

    /** 已索引的方块数量（UI 显示用）。 */
    public static int size() {
        Table t = built;
        return t == null ? 0 : t.size();
    }

    /**
     * 加权最近邻匹配。
     *
     * @param l       目标 OKLab 的 L
     * @param a       目标 OKLab 的 a
     * @param b       目标 OKLab 的 b
     * @param primary 主要观察面
     * @param weight  主要面权重（0..1）：1 = 只看主要面，0 = 六面平均
     * @param flags   {@link #FLAG_EXCLUDE_ORES} / {@link #FLAG_EXCLUDE_GLAZED}
     * @return 最匹配的方块状态；索引为空时 null
     */
    /** 单色目标匹配（向后兼容）：等价于所有采样点都是同一个色。 */
    public static BlockState nearest(double l, double a, double b, Face primary, double weight, int flags) {
        double[][] s = new double[GRID][3];
        for (int k = 0; k < GRID; k++) {
            s[k][0] = l;
            s[k][1] = a;
            s[k][2] = b;
        }
        return nearestGradient(s, primary, weight, flags);
    }

    /**
     * 渐变匹配：让方块面内的每个小块去对应<b>渐变上的一个采样点</b>，而不是全部对应同一个色。
     *
     * <p><b>为什么要这样</b>：把目标当单色时，「16 块全等于该色」的纯色块天然占优，
     * 匹配器于是系统性偏向平坦方块。而人眼色带恰恰相反 —— 渐变陡的地方用图案对比强的方块
     * （它的块间差异正好"走出来"那段变化），平缓的地方才用纯色块。
     * 所以图案强度应当跟着<b>渐变的局部斜率</b>走，而不是随机的。
     *
     * <p><b>几何对应</b>：方块 4×4 网格里，<b>列(cx)</b>沿色带推进方向、<b>行(cy)</b>是色带宽度方向
     * （同一格，目标相同）。因此每一行的 4 个块分别对应该格覆盖区间上的 4 个采样。
     *
     * @param samples 沿色带方向的采样，{@code [k][{l,a,b}]}，k = 0 最靠近起点
     */
    public static BlockState nearestGradient(double[][] samples, Face primary, double weight, int flags) {
        ensureBuilt();
        Table t = built;
        if (t == null || t.size() == 0) return null;
        if (samples == null || samples.length == 0) return null;
        int S = Math.min(GRID, samples.length);

        // 目标中点：用于粗筛与「其余面」的距离
        double l = 0, a = 0, b = 0;
        for (int k = 0; k < S; k++) {
            l += samples[k][0];
            a += samples[k][1];
            b += samples[k][2];
        }
        l /= S;
        a /= S;
        b /= S;

        boolean excludeOres = (flags & FLAG_EXCLUDE_ORES) != 0;
        boolean excludeGlazed = (flags & FLAG_EXCLUDE_GLAZED) != 0;
        boolean excludeTransparent = (flags & FLAG_EXCLUDE_TRANSPARENT) != 0;

        int pf = primary.ordinal();
        double w = Math.max(0.0, Math.min(1.0, weight));
        boolean primaryIsAverage = primary == Face.AVERAGE;

        // 1) 按主要面预筛 top-K（插入式部分选择，避免整体排序）
        int[] idx = new int[PRESELECT];
        double[] dist = new double[PRESELECT];
        int n = 0;
        for (int i = 0; i < t.size(); i++) {
            if (excludeTransparent && t.transparent()[i]) continue;
            if (t.excluded()[i]) {
                if (excludeOres && isOreState(t.states()[i])) continue;
                if (excludeGlazed && isGlazedState(t.states()[i])) continue;
            }
            double dl = t.l(i, pf) - l, da = t.a(i, pf) - a, db = t.b(i, pf) - b;
            double d2 = dl * dl + da * da + db * db;
            if (n < PRESELECT) {
                idx[n] = i;
                dist[n] = d2;
                n++;
            } else {
                int worst = 0;
                for (int k = 1; k < PRESELECT; k++) {
                    if (dist[k] > dist[worst]) worst = k;
                }
                if (d2 < dist[worst]) {
                    idx[worst] = i;
                    dist[worst] = d2;
                }
            }
        }
        if (n == 0) return null;

        // 2) 候选精算：主要面权重 w，其余面平分 (1-w)；再叠加 4×4 逐块距离
        int best = -1;
        double bestScore = Double.MAX_VALUE;
        for (int k = 0; k < n; k++) {
            int i = idx[k];
            double score;
            if (primaryIsAverage || w >= 1.0) {
                score = dist[k];
            } else {
                double other = 0;
                int cnt = 0;
                for (int f = 0; f < Face.COUNT; f++) {
                    if (f == pf || f == Face.AVERAGE.ordinal()) continue;
                    double dl = t.l(i, f) - l, da = t.a(i, f) - a, db = t.b(i, f) - b;
                    other += dl * dl + da * da + db * db;
                    cnt++;
                }
                score = w * dist[k] + (1.0 - w) * (cnt > 0 ? other / cnt : dist[k]);
            }
            // 逐块距离：方块的 4×4 小块分别对应该格覆盖的渐变采样点。
            // 权重 < 1，避免"图案对位"压过"颜色正确"（见 CELL_WEIGHT 的说明）。
            score += CELL_WEIGHT * gradientScore(t, i, pf, samples, S);
            if (score < bestScore) {
                bestScore = score;
                best = i;
            }
        }
        return best < 0 ? null : t.states()[best];
    }

    /**
     * 4×4 逐块平均平方距离（与 {@code dist[k]} 同量级，可直接相加）。
     *
     * <p>色带目标是<b>纯色</b>，所以目标的 16 块视为 16 个相同色；于是「块内偏差」会被
     * 逐块累加出来。这样「整面均匀」与「15 块接近 + 1 块亮斑」就不再等价 ——
     * 它们平均色相同，但人眼一看就知道不同，这正是「平均色对了、观感却不对」的来源。
     *
     * <p>解码：{@code L = byte/255*100}、{@code a = byte-127.5}，与 OKLab 同尺度。
     */
    /**
     * 沿色带方向的逐块距离：方块 4×4 网格里，列(cx) 对应色带推进方向、
     * 行(cy) 是色带宽度方向（同一格，目标相同）。
     *
     * <p>每行的 4 个块分别对上该格覆盖区间上的 4 个采样点，4 行取平均。于是
     * 「块间有差异且方向正确」的方块在渐变陡峭处胜出，纯色块在平缓处胜出。
     *
     * <p>解码：{@code L = byte/255*100}、{@code a = byte-127.5}，与 OKLab 同尺度。
     */
    private static double gradientScore(Table t, int i, int f, double[][] samples, int S) {
        byte[] cells = t.cells();
        if (cells.length == 0) return 0.0;
        int base = (i * Face.COUNT + f) * CELLS * 3;
        double sum = 0;
        for (int cy = 0; cy < GRID; cy++) {
            for (int cx = 0; cx < GRID; cx++) {
                int c = cy * GRID + cx;
                // 列 → 采样点：S<GRID 时按比例折叠
                int sk = S <= 1 ? 0 : Math.min(S - 1, cx * S / GRID);
                double[] tgt = samples[sk];
                double dl = (cells[base + c * 3] & 0xFF) / 255.0 * 100.0 - tgt[0];
                double da = (cells[base + c * 3 + 1] & 0xFF) - 127.5 - tgt[1];
                double db = (cells[base + c * 3 + 2] & 0xFF) - 127.5 - tgt[2];
                sum += dl * dl + da * da + db * db;
            }
        }
        return sum / CELLS;
    }

    /** 某方块某面的 4×4 网格（编码 0~255），供 UI 或调试使用；未收录返回 null。 */
    public static byte[] cellsOf(BlockState state, Face face) {
        ensureBuilt();
        Table t = built;
        if (t == null) return null;
        for (int i = 0; i < t.size(); i++) {
            if (t.states()[i] == state) {
                int base = (i * Face.COUNT + face.ordinal()) * CELLS * 3;
                byte[] out = new byte[CELLS * 3];
                System.arraycopy(t.cells(), base, out, 0, CELLS * 3);
                return out;
            }
        }
        return null;
    }

    /**
     * 统一候选快照：把索引导出成扁平列表，供上层做
     * 「CIEDE2000 精排 + 蓝噪声纹理分布 + Viterbi DP」。
     *
     * <p>为什么要快照而不是逐次调用 {@code labOf/cellsOf}：上层需要在每格对<b>全部</b>候选
     * 算一次距离再取 top-K，逐次走线性查找会退化成 O(格数 × 候选数²)。
     */
    public record Candidate(BlockState state, double l, double a, double b,
                            byte[] cells, double tex) {}

    /**
     * 纹理标量：把"图案强度"归一化到 [0,1]。
     *
     * <p>用于蓝噪声纹理分布 —— 在颜色已合格的近并列候选里按它排序，从而分布纹理差异。
     * 实测混凝土族 sd≈0.6~1.0（纯色），structure_block 达 71.3；取 40 作饱和点，
     * 于是"够粗糙"的方块落在 1.0 附近。
     */
    public static double textureScalar(double sd) {
        return Math.min(1.0, Math.max(0.0, sd / 40.0));
    }

    /** 导出候选快照（按 flags 过滤）。 */
    public static List<Candidate> snapshot(Face face, int flags) {
        ensureBuilt();
        Table t = built;
        if (t == null || t.size() == 0) return List.of();

        int f = face.ordinal();
        boolean exOres = (flags & FLAG_EXCLUDE_ORES) != 0;
        boolean exGlazed = (flags & FLAG_EXCLUDE_GLAZED) != 0;
        boolean exTrans = (flags & FLAG_EXCLUDE_TRANSPARENT) != 0;

        List<Candidate> out = new ArrayList<>(t.size());
        for (int i = 0; i < t.size(); i++) {
            if (exTrans && t.transparent()[i]) continue;
            if (t.excluded()[i]) {
                if (exOres && isOreState(t.states()[i])) continue;
                if (exGlazed && isGlazedState(t.states()[i])) continue;
            }
            byte[] cells = new byte[CELLS * 3];
            System.arraycopy(t.cells(), (i * Face.COUNT + f) * CELLS * 3, cells, 0, CELLS * 3);
            out.add(new Candidate(t.states()[i], t.l(i, f), t.a(i, f), t.b(i, f),
                cells, textureScalar(t.patternSd()[i])));
        }
        return out;
    }

    /** 图案强度（贴图亮度标准差，0~255 尺度）；未收录返回 0。 */
    public static double patternSdOf(BlockState state) {
        ensureBuilt();
        Table t = built;
        if (t == null) return 0.0;
        for (int i = 0; i < t.size(); i++) {
            if (t.states()[i] == state) return t.patternSd()[i];
        }
        return 0.0;
    }

    /**
     * 取某方块状态某面的 OKLab（未构建或未收录时返回 null）。
     * 供 UI 预览"这个方块在我选的那个面上到底什么颜色"。
     */
    public static double[] labOf(BlockState state, Face face) {
        ensureBuilt();
        Table t = built;
        if (t == null) return null;
        for (int i = 0; i < t.size(); i++) {
            if (t.states()[i] == state) {
                int f = face.ordinal();
                return new double[]{t.l(i, f), t.a(i, f), t.b(i, f)};
            }
        }
        return null;
    }

    // ==================== 构建 ====================

    private static Table build() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) return new Table(new BlockState[0], new double[0], new boolean[0],
            new boolean[0], new double[0], new byte[0]);

        BlockStateModelSet models = mc.getModelManager().getBlockStateModelSet();

        List<BlockState> candidates = new ArrayList<>();
        for (Block block : BuiltInRegistries.BLOCK) {
            BlockState state;
            try {
                state = block.defaultBlockState();
            } catch (Throwable t) {
                continue;
            }
            if (isCandidate(state)) candidates.add(state);
        }

        int n = candidates.size();
        BlockState[] states = candidates.toArray(new BlockState[0]);
        double[] lab = new double[n * Face.COUNT * 3];
        boolean[] excluded = new boolean[n];
        boolean[] transparent = new boolean[n];

        // 并行：每个方块独立算六面
        // drop[i] = 该状态要整条丢弃（面不全 / 有贴图读不到）
        boolean[] drop = new boolean[n];
        double[] sd = new double[n];
        byte[] cells = new byte[n * Face.COUNT * CELLS * 3];
        java.util.stream.IntStream.range(0, n).parallel().forEach(i -> {
            BlockState state = states[i];
            // acc 布局：每面 5 位（L,a,b,权重和,sd 累加）+ 失败计数 + 每面 4×4×3 网格累加
            double[] acc = new double[ACC_LEN];
            try {
                accumulateFaces(models, state, acc);
            } catch (Throwable ignored) {
                // 单个方块失败不影响整体（个别 mod 模型可能抛异常）
            }

            // R2：只要有一张贴图读不到，就整条丢弃。
            // 若只跳过错过的 quad，会留下「部分面真、部分面缺」的方块；
            // 更糟的是若那一张是唯一贴图，整套 lab 会停在 (0,0,0) = OKLab 绝对黑。
            if (acc[Face.COUNT * 5] > 0) {
                drop[i] = true;
                return;
            }

            // R1：面不全的状态整条丢弃。
            // 缺的面会留在数组默认值 (0,0,0) = 绝对黑，而绝对黑到任何目标色的距离都极小，
            // 于是该面被匹配到时必然胜出 —— 表现为色带里稳定出现的「怪块」。
            // 实测 1198 个原版 blockstate 里有 132 个零 quad、3 个一面、35 个两面、
            // 99 个四面、2 个五面（例：HugeMushroomBlock 默认态只产出一个方向的 quad）。
            int full = 0;
            for (int f = 0; f < Face.COUNT; f++) {
                if (acc[f * 4 + 3] > 0) full++;
            }
            if (full < Face.COUNT) {
                drop[i] = true;
                return;
            }

            for (int f = 0; f < Face.COUNT; f++) {
                double wsum = acc[f * 4 + 3];
                lab[i * (Face.COUNT * 3) + f * 3] = acc[f * 4] / wsum;
                lab[i * (Face.COUNT * 3) + f * 3 + 1] = acc[f * 4 + 1] / wsum;
                lab[i * (Face.COUNT * 3) + f * 3 + 2] = acc[f * 4 + 2] / wsum;
            }

            // 图案强度：AVERAGE 面的加权平均 sd
            double avgW = acc[Face.AVERAGE.ordinal() * 4 + 3];
            if (avgW > 0) {
                sd[i] = acc[Face.COUNT * 4 + Face.AVERAGE.ordinal()] / avgW;
            }

            // 4×4 网格：按各面的权重和求平均，编码为 0~255
            for (int f = 0; f < Face.COUNT; f++) {
                double wsum = acc[f * 4 + 3];
                if (wsum <= 0) continue;
                int ob = (i * Face.COUNT + f) * CELLS * 3;
                for (int c = 0; c < CELLS; c++) {
                    int gb = ACC_GRID + (f * CELLS + c) * 3;
                    cells[ob + c * 3] = clampByte(acc[gb] / wsum);
                    cells[ob + c * 3 + 1] = clampByte(acc[gb + 1] / wsum);
                    cells[ob + c * 3 + 2] = clampByte(acc[gb + 2] / wsum);
                }
            }

            excluded[i] = isOreState(state) || isGlazedState(state);
            transparent[i] = isTransparent(state);
        });

        // 紧凑化：把 drop 掉的状态从表里删掉
        int keep = 0;
        for (int i = 0; i < n; i++) {
            if (!drop[i]) keep++;
        }
        BlockState[] kStates = new BlockState[keep];
        double[] kLab = new double[keep * Face.COUNT * 3];
        boolean[] kExcluded = new boolean[keep];
        boolean[] kTransparent = new boolean[keep];
        double[] kSd = new double[keep];
        byte[] kCells = new byte[keep * Face.COUNT * CELLS * 3];
        int w = 0;
        for (int i = 0; i < n; i++) {
            if (drop[i]) continue;
            kStates[w] = states[i];
            System.arraycopy(lab, i * Face.COUNT * 3, kLab, w * Face.COUNT * 3, Face.COUNT * 3);
            System.arraycopy(cells, i * Face.COUNT * CELLS * 3, kCells,
                w * Face.COUNT * CELLS * 3, Face.COUNT * CELLS * 3);
            kExcluded[w] = excluded[i];
            kTransparent[w] = transparent[i];
            kSd[w] = sd[i];
            w++;
        }
        return new Table(kStates, kLab, kExcluded, kTransparent, kSd, kCells);
    }

    /** 把 {@code double} 夹到 byte 的无符号范围。 */
    private static byte clampByte(double v) {
        int i = (int) Math.round(v);
        if (i < 0) i = 0;
        if (i > 255) i = 255;
        return (byte) i;
    }

    /** 累加一个方块六个方向的贴图颜色（每 quad 等权）。 */
    private static void accumulateFaces(BlockStateModelSet models, BlockState state, double[] acc) {
        Minecraft mc = Minecraft.getInstance();
        RandomSource rand = RandomSource.create(42L);
        BlockStateModel model = models.get(state);
        if (model == null) return;

        List<BlockStateModelPart> parts = new ArrayList<>();
        model.collectParts(rand, parts);

        double[] rgba = new double[3];

        for (BlockStateModelPart part : parts) {
            for (Direction dir : DIRECTIONS) {
                List<BakedQuad> quads = part.getQuads(dir);
                if (quads == null || quads.isEmpty()) continue;

                int faceIdx = Face.of(dir).ordinal();
                int avgIdx = Face.AVERAGE.ordinal();

                for (BakedQuad quad : quads) {
                    if (quad == null) continue;
                    TextureAtlasSprite sprite = quad.materialInfo().sprite();
                    if (sprite == null) continue;

                    Identifier spriteId;
                    try {
                        spriteId = sprite.contents().name();
                    } catch (Throwable t) {
                        continue;
                    }
                    int[] rgb = textureAverage(spriteId);
                    if (rgb == null || rgb.length == 0) {
                        // 记录失败；由 build() 决定是否丢弃整个状态（避免留下缺面方块）
                        // 计数放在最后一位（见 acc 的长度：Face.COUNT*5 + 1）
                        acc[Face.COUNT * 5] += 1;
                        continue;
                    }

                    // tint（草方块/树叶等）；mod 的 tint source 可能对 null 上下文抛异常
                    double tr = 1, tg = 1, tb = 1;
                    if (quad.materialInfo().isTinted()) {
                        try {
                            int tintIndex = quad.materialInfo().tintIndex();
                            BlockTintSource src = mc.getBlockColors().getTintSource(state, tintIndex);
                            if (src != null) {
                                int tint = src.color(state) & 0xFFFFFF;
                                tr = ((tint >> 16) & 0xFF) / 255.0;
                                tg = ((tint >> 8) & 0xFF) / 255.0;
                                tb = (tint & 0xFF) / 255.0;
                            }
                        } catch (Throwable ignored) {
                            // 按无 tint 处理
                        }
                    }

                    int r = (int) (rgb[0] * tr);
                    int g = (int) (rgb[1] * tg);
                    int b = (int) (rgb[2] * tb);
                    OkLabColourUtils.rgb2lab(r, g, b, rgba);

                    acc[faceIdx * 4] += rgba[0];
                    acc[faceIdx * 4 + 1] += rgba[1];
                    acc[faceIdx * 4 + 2] += rgba[2];
                    acc[faceIdx * 4 + 3] += 1;

                    acc[avgIdx * 4] += rgba[0];
                    acc[avgIdx * 4 + 1] += rgba[1];
                    acc[avgIdx * 4 + 2] += rgba[2];
                    acc[avgIdx * 4 + 3] += 1;

                    // 图案强度：贴图亮度标准差按面累加（存在 acc 的末段 Face.COUNT 位里）
                    double sd = rgb.length > 3 ? rgb[3] : 0.0;
                    acc[Face.COUNT * 4 + faceIdx] += sd;
                    acc[Face.COUNT * 4 + avgIdx] += sd;

                    // 4×4 分块累加（每面独立）；rgb 布局见 textureAverage 的 javadoc
                    if (rgb.length >= TEX_LEN) {
                        for (int c = 0; c < CELLS; c++) {
                            int src = TEX_HEAD + c * 3;
                            int gb = ACC_GRID + (faceIdx * CELLS + c) * 3;
                            acc[gb] += rgb[src];
                            acc[gb + 1] += rgb[src + 1];
                            acc[gb + 2] += rgb[src + 2];
                            int ga = ACC_GRID + (avgIdx * CELLS + c) * 3;
                            acc[ga] += rgb[src];
                            acc[ga + 1] += rgb[src + 1];
                            acc[ga + 2] += rgb[src + 2];
                        }
                    }
                }
            }
        }
    }

    /**
     * 贴图平均 RGB（走 ResourceManager 读原始 PNG，与 {@code BlockColorPalette} 同口径）。
     *
     * @return {@code [r,g,b,sd, 然后是 16 块 × 3 通道]}；不可读时返回空数组（哨兵，便于缓存）。
     *         前 4 位是整面平均色与亮度标准差；其后是 {@link #CELLS} 个块各自的 OKLab，
     *         编码成 0~255 的整数（{@code L/100*255}、{@code a+127.5}、{@code b+127.5}）。
     *
     *         <p><b>为什么要分块而不是一个平均色</b>：平均会丢掉全部空间信息，于是
     *         「16×16 全是 (100,100,100)」与「15 块 (95,95,95) + 1 块亮斑 (180,180,180)」
     *         在匹配器眼里完全一样 —— 而人眼一眼就能分辨，这正是「平均色对了、观感却不对」的来源。
     *         分块后逐块比距离，同时保住了「抖了多少」和「抖在哪」两件事。
     */
    private static int[] textureAverage(Identifier spriteId) {
        int[] cached = textureCache.get(spriteId);
        if (cached != null) return cached;

        int[] result = NO_COLOR;
        // 与 BlockColorPalette 同款：缺失贴图直接判哨兵。
        // missingno 并不存在于 jar（是 MissingTextureAtlasSprite 在内存里生成的），
        // 所以 getResource 必然返回 empty；这里显式判一次是让语义明确、不依赖路径推断。
        if (spriteId.getPath().contains("missingno")) {
            textureCache.put(spriteId, NO_COLOR);
            return NO_COLOR;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            Identifier tex = Identifier.fromNamespaceAndPath(spriteId.getNamespace(),
                "textures/" + spriteId.getPath() + ".png");
            var resource = mc.getResourceManager().getResource(tex);
            if (resource.isPresent()) {
                BufferedImage img;
                try (var in = resource.get().open()) {
                    img = ImageIO.read(in);
                }
                if (img != null) {
                    int w = img.getWidth();
                    int h = Math.min(img.getHeight(), w);   // 动画贴图只取首帧

                    int[] out = new int[TEX_LEN];
                    long r = 0, g = 0, b = 0, count = 0;
                    double sumLum = 0, sumLum2 = 0;
                    double[] cL = new double[CELLS], cA = new double[CELLS], cB = new double[CELLS];
                    int[] cN = new int[CELLS];
                    double[] lab = new double[4];

                    for (int y = 0; y < h; y++) {
                        for (int x = 0; x < w; x++) {
                            int argb = img.getRGB(x, y);
                            if (((argb >>> 24) & 0xFF) < 128) continue;
                            int pr = (argb >> 16) & 0xFF;
                            int pg = (argb >> 8) & 0xFF;
                            int pb = argb & 0xFF;
                            r += pr;
                            g += pg;
                            b += pb;
                            double lum = 0.2126 * pr + 0.7152 * pg + 0.0722 * pb;
                            sumLum += lum;
                            sumLum2 += lum * lum;

                            // 分块：按比例映射，兼容非 16×16 的贴图（动画帧 / 高清材质）
                            int cx = Math.min(GRID - 1, x * GRID / Math.max(1, w));
                            int cy = Math.min(GRID - 1, y * GRID / Math.max(1, h));
                            int c = cy * GRID + cx;
                            OkLabColourUtils.rgb2lab(pr, pg, pb, lab);
                            cL[c] += lab[0];
                            cA[c] += lab[1];
                            cB[c] += lab[2];
                            cN[c]++;
                            count++;
                        }
                    }
                    if (count > 0) {
                        double meanLum = sumLum / count;
                        double sd = Math.sqrt(Math.max(0.0, sumLum2 / count - meanLum * meanLum));
                        out[0] = (int) (r / count);
                        out[1] = (int) (g / count);
                        out[2] = (int) (b / count);
                        out[3] = (int) Math.round(sd);
                        for (int c = 0; c < CELLS; c++) {
                            int base = TEX_HEAD + c * 3;
                            if (cN[c] == 0) {
                                // 该块没有不透明像素：退化成整面平均，避免留下 0 造成「假黑」
                                out[base] = out[0];
                                out[base + 1] = out[1];
                                out[base + 2] = out[2];
                                continue;
                            }
                            // L: 0~100 → 0~255；a/b: ±127.5 → 0~255
                            out[base] = (int) Math.round(cL[c] / cN[c] / 100.0 * 255.0);
                            out[base + 1] = (int) Math.round(cA[c] / cN[c] + 127.5);
                            out[base + 2] = (int) Math.round(cB[c] / cN[c] + 127.5);
                        }
                        result = out;
                    }
                }
            }
        } catch (Throwable ignored) {
            // 读不到就是没有颜色，缓存哨兵避免反复尝试
        }
        textureCache.put(spriteId, result);
        return result;
    }

    // ==================== 候选判定 ====================

    /**
     * 「视觉怪异」方块名单：不该出现在像素画 / 色带里。
     *
     * <p><b>为什么不能只靠 {@code RenderShape} 过滤</b>：Axiom 的 blockAttributes.show*
     * 会把 barrier / light / structure_void 的 RenderShape 改成 MODEL
     * （MixinStructureVoidBlock / MixinLightBlock），而 structure_void 的碰撞形状
     * 是完整立方体，能通过下面的满方块判定 —— 那就等于放进了一个完全不可见的方块。
     *
     * <p>也覆盖调试 / 结构类：它们的贴图是「字母 + 彩块」，方差极大
     * （实测 structure_block 的 L 标准差 71.3、debug2 达 118.9，而混凝土族只有 0.6~1.0），
     * 只看平均色时它们会挤进纯色段的前排。
     */
    private static final java.util.Set<String> WEIRD_BLOCKS = java.util.Set.of(
        "barrier", "light", "structure_void", "moving_piston",
        "debug", "debug2",
        "structure_block", "jigsaw",
        "command_block", "chain_command_block", "repeating_command_block",
        "test_block", "test_instance_block",
        "nether_portal", "end_portal", "end_gateway",
        "spawner", "trial_spawner", "vault",
        "brown_mushroom_block", "red_mushroom_block", "mushroom_stem");

    /** 纳入索引：可烘焙模型 + 完整碰撞形状 + 非方块实体 + 不在怪异名单。 */
    private static boolean isCandidate(BlockState state) {
        try {
            if (state.isAir()) return false;
            Identifier id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
            if (id != null && WEIRD_BLOCKS.contains(id.getPath())) return false;
            if (state.getRenderShape() != RenderShape.MODEL) return false;
            if (state.getBlock() instanceof EntityBlock) return false;
            VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            return Block.isShapeFullBlock(shape);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 透明判定：完整立方体但<b>不能遮挡</b>的方块（玻璃、冰、粘液块、树叶…）。
     *
     * <p>沿用项目 {@code BlockColorPalette} 的既有口径（{@code !state.canOcclude()}），
     * 再补一个 {@link TransparentBlock} 类型判断以覆盖特例。
     *
     * <p>为什么必须能区分：染色玻璃的贴图是「纯色 + 半透明」，平均色极度饱和，
     * 会在最近邻匹配中抢走大量目标色；但它在世界里是透明的，
     * 观感 = 背景色叠玻璃色，与目标色无关 —— 这正是「色带颜色对不上」的常见来源。
     */
    private static boolean isTransparent(BlockState state) {
        try {
            return !state.canOcclude() || state.getBlock() instanceof TransparentBlock;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isOreState(BlockState state) {
        try {
            return state.getBlock().builtInRegistryHolder().key().identifier().getPath().contains("_ore");
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isGlazedState(BlockState state) {
        try {
            if (state.getBlock() instanceof GlazedTerracottaBlock) return true;
            return state.getBlock().builtInRegistryHolder().key().identifier().getPath().contains("_glazed_terracotta");
        } catch (Throwable t) {
            return false;
        }
    }
}
