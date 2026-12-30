package com.morescript.tools.voxelshader;

import com.morescript.tools.shared.BlockColorPalette;
import com.morescript.tools.shared.BlockPalette;
import com.morescript.tools.shared.OklabColor;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.EmptyBlockGetter;

import java.util.HashMap;
import java.util.Map;

/**
 * 保形换色（ADR-003 §6）—— VoxelShader 的几何与数据不变式。
 *
 * <p><b>准则</b>：楼梯着色后仍是楼梯（同变种），完整方块仍是完整方块；
 * 没有对应变种的方块原样不动；带方块实体的方块（= 带 NBT）永不入选。
 *
 * <p><b>色彩空间</b>：调色板全用 **Oklab**；Axiom 的 {@code BlockColourMap.getLab}
 * 是 **CIELAB**。两者都叫 "LAB" 却不是同一空间，数值不可互换 —— 本类只用 Oklab：
 * 以原方块在调色板中的基准色为起点，按光照系数缩放其 L 分量，再找最近色。
 *
 * <p>匹配域复用项目已验证资产，不新造机制：
 * <ul>
 *   <li>全方块 → {@link BlockColorPalette#nearest}</li>
 *   <li>楼梯/台阶/墙 → {@link BlockColorPalette#nearestFamily}（vanilla {@code BlockFamilies}）</li>
 *   <li>属性迁移 → {@link BlockPalette#copyProperties}（同名 Property 逐个搬运）</li>
 * </ul>
 *
 * <p>刻意**不**采用 {@code TextureColorResolver} 的「形状 vs 颜色加权」——那会在
 * 形状分低时把楼梯换成整块；Omni 的准则是不牺牲几何。
 */
public final class ShapePreservingPainter {

    /** 槽位判定：与 {@link BlockPalette} 的八个槽位中我们支持保形的三类对齐。 */
    private static final int SLOT_FULL = BlockPalette.SLOT_FULL;
    private static final int SLOT_SLAB = BlockPalette.SLOT_SLAB;
    private static final int SLOT_STAIR = BlockPalette.SLOT_STAIR;
    private static final int SLOT_WALL = BlockPalette.SLOT_WALL;

    /** 亮度的额外权重：>1 时优先选明度贴合的方块（光照本质上只改明度）。 */
    private float lumaWeight = 2.0f;

    private final BlockColorPalette palette;
    private final Map<Block, OklabColor> baseColorCache = new HashMap<>();
    private final Map<Block, Integer> slotCache = new HashMap<>();
    private final Map<Block, Boolean> fullCubeCache = new HashMap<>();

    public ShapePreservingPainter(BlockColorPalette palette) {
        this.palette = palette;
    }

    /** 设置亮度优先权重（1 = 等权 Oklab 距离）。 */
    public ShapePreservingPainter lumaWeight(float w) {
        if (Float.isFinite(w) && w > 0f) this.lumaWeight = w;
        return this;
    }

    /**
     * 按光照系数求保形替换状态。
     *
     * @param st    原方块状态（属性来源，也是颜色基准来源）
     * @param shade 光照系数 {@code ambient + (1−ambient)·tonemap(E)}，∈ [0,1)
     * @return 替换后的状态；{@code null} 表示**保持不变**
     *         （未知方块 / 方块实体 / 非满方块非变种 / 无对应变种 / 结果与原来相同）
     */
    public BlockState paint(BlockState st, float shade) {
        if (st == null) return null;
        OklabColor base = baseColor(st);
        if (base == null) return null;
        return paintWithBase(st, base, shade);
    }

    /**
     * 同 {@link #paint}，但**显式指定颜色基准**。
     *
     * 用于内部方块：它自己的颜色不是想要的 —— 要继承**最近表面方块**的颜色与明暗
     * （用户准则「不暴露在外的方块直接使用最近方块的颜色」）。
     *
     * @param base 颜色基准（来自源格的方块），a/b 参与匹配以保留色相
     */
    public BlockState paintWithBase(BlockState st, OklabColor base, float shade) {
        return paintWithBase(st, base, shade, 0, 0, 0, 0f);
    }

    /**
     * 完整版：带**抖动**与**量化缓存**。
     *
     * 抖动把"选哪个方块"的离散跳变打散成颗粒过渡 —— 纯烘焙粒度是方块面，
     * 大平面上必然出现色阶台阶，蓝噪声抖动是唯一不改渲染管线就能缓解的手段。
     *
     * @param x/y/z     方块坐标（决定蓝噪声采样点，保证确定性）
     * @param dither    抖动幅度（0 = 关）
     */
    public BlockState paintWithBase(BlockState st, OklabColor base, float shade,
                                    int x, int y, int z, float dither) {
        if (st == null || base == null) return null;

        if (dither > 0f) {
            float n = com.moulberry.axiom.BlueNoiseArray.NOISE[
                (x & 31) | ((y & 31) << 5) | ((z & 31) << 10)];
            shade = clamp01(shade + (n - 0.5f) * dither);
        }

        // 带方块实体的方块：NBT 载体，绝不替换
        if (st.getBlock() instanceof EntityBlock) return null;

        // 光照只改明度：保持 a/b（色相 + 彩度），按 shade 缩放 L
        OklabColor target = new OklabColor(clamp01(base.l * shade), base.a, base.b);

        int qx = BlockColorPalette.quantL(target.l);
        int qy = BlockColorPalette.quantAB(target.a);
        int qz = BlockColorPalette.quantAB(target.b);
        double w = lumaWeight;

        int slot = slotOf(st.getBlock());
        if (slot == SLOT_STAIR || slot == SLOT_SLAB || slot == SLOT_WALL) {
            BlockColorPalette.Family family = palette.nearestFamily(slot, target, w, qx, qy, qz);
            if (family == null) return null;                 // 无对应变种 → 原样不动
            Block variant = BlockColorPalette.variantFor(family, slot);
            if (variant == null) return null;                // 该 family 缺此槽位 → 原样不动
            BlockState out = BlockPalette.copyProperties(st, variant.defaultBlockState());
            return out.equals(st) ? null : out;
        }

        if (slot != SLOT_FULL) return null;                  // 其他几何类别（活板门等）本轮不动
        if (!isFullCube(st)) return null;                    // 非满方块 → 原样不动
        BlockColorPalette.Entry entry = palette.nearest(target, w, qx, qy, qz);
        if (entry == null) return null;
        BlockState out = BlockPalette.copyProperties(st, entry.state);
        return out.equals(st) ? null : out;
    }

    /**
     * 原方块在调色板中的条目（含线性反照率，供路径追踪使用）。
     * 不在调色板（非满方块 / 被排除）返回 {@code null}。
     */
    public BlockColorPalette.Entry entryOf(BlockState st) {
        return st == null ? null : palette.byBlock(st.getBlock());
    }

    /**
     * 原方块的 Oklab 基准色（调色板内；缓存）。不在调色板返回 {@code null}。
     *
     * 全方块 = 其 entries 条目；楼梯/台阶/墙 = 所属 family 的基准色。
     */
    public OklabColor baseColor(BlockState st) {
        Block b = st.getBlock();
        if (baseColorCache.containsKey(b)) return baseColorCache.get(b);
        OklabColor c = null;
        BlockColorPalette.Entry e = palette.byBlock(b);
        if (e != null) {
            c = e.color;
        } else {
            int slot = slotOf(b);
            if (slot == SLOT_STAIR || slot == SLOT_SLAB || slot == SLOT_WALL) {
                // family 的基准色即其 base（满方块）的色，用 byBlock 反查该 family
                for (BlockColorPalette.Family f : palette.familiesFor(slot)) {
                    Block variant = BlockColorPalette.variantFor(f, slot);
                    if (variant == b) {
                        c = f.color;
                        break;
                    }
                }
            }
        }
        baseColorCache.put(b, c);
        return c;
    }

    private boolean isFullCube(BlockState st) {
        Block b = st.getBlock();
        Boolean cached = fullCubeCache.get(b);
        if (cached != null) return cached;
        boolean full;
        try {
            full = Block.isShapeFullBlock(st.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
        } catch (Throwable t) {
            full = false;
        }
        fullCubeCache.put(b, full);
        return full;
    }

    /** 方块 → 保形槽位（用类判定，与 vanilla 方块族一一对应）。 */
    private int slotOf(Block b) {
        Integer cached = slotCache.get(b);
        if (cached != null) return cached;
        int slot;
        if (b instanceof StairBlock) {
            slot = SLOT_STAIR;
        } else if (b instanceof SlabBlock) {
            slot = SLOT_SLAB;
        } else if (b instanceof WallBlock) {
            slot = SLOT_WALL;
        } else {
            slot = SLOT_FULL;
        }
        slotCache.put(b, slot);
        return slot;
    }

    /** 该格子占用的体积比（0..1）：用于半砖/台阶的"占位不足"提示（可选统计）。 */
    public static float fillRatio(BlockState st) {
        try {
            var shape = st.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            if (shape.isEmpty()) return 0f;
            double vol = 0;
            for (var box : shape.toAabbs()) {
                vol += (box.maxX - box.minX) * (box.maxY - box.minY) * (box.maxZ - box.minZ);
            }
            return (float) Math.min(1.0, vol);
        } catch (Throwable t) {
            return 0f;
        }
    }

    /** 半砖朝向（TOP/BOTTOM）仅用于日志说明，不参与匹配。 */
    public static String halfName(BlockState st) {
        try {
            if (st.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.HALF)) {
                Half h = st.getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.HALF);
                return h == null ? "?" : h.name();
            }
        } catch (Throwable ignored) {}
        return "-";
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : Math.min(v, 1f);
    }
}
