package com.morescript.tools.shared;

import com.morescript.ide.MoreScriptConfig;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 变体选择的 RGB 色板 —— 一个**全局共享**的颜色，用于按颜色快速挑选方块变体。
 *
 * <p><b>语义契约（本类存在的理由）</b>：
 * <ol>
 *   <li>色板是<b>单向</b>驱动：改色板 → 更新方块；手动改方块 → <b>不</b>回写色板。</li>
 *   <li>方块只会在<b>色板真的被用户修改</b>时更新。加载配置、切工具、切换预设
 *       都只是把数值写进色板，不会触发匹配 —— 因此手选的方块不会被覆盖。</li>
 * </ol>
 * 判定"用户修改"的依据是数值变化（{@link #consumeChanged}）+ 色板上的显式动作
 * （清除 / 重置）。这比追踪 ImGui 返回值更可靠：滑块拖动、键盘输入数值、
 * 点击色块弹窗选色，全部会改变数值。
 *
 * <p>持久化在 {@link MoreScriptConfig} 的 JSON 配置里（跨会话、跨工具共享）；
 * 工具预设则通过各工具自己的 NBT 快照读写（见 {@link BlockPalette#writeNbt}）。
 */
public final class VariantColorSwatch {

    /** 全局共享实例：所有工具、所有选择器看到同一个色板。 */
    private static final VariantColorSwatch SHARED = new VariantColorSwatch();

    public static VariantColorSwatch shared() {
        return SHARED;
    }

    /** 中性灰：与默认方块（石头系）大致同色，避免首次打开时"跳色"。 */
    private static final float DEFAULT_R = 0.50f;
    private static final float DEFAULT_G = 0.50f;
    private static final float DEFAULT_B = 0.50f;

    private final float[] rgb = { DEFAULT_R, DEFAULT_G, DEFAULT_B };

    /** 上一帧数值快照（变化检测）；NaN = 尚未建立。 */
    private final float[] lastSeen = { Float.NaN, Float.NaN, Float.NaN };

    /** 显式动作（清除 / 重置）置位的一次性更新请求。 */
    private boolean forced;

    /** 色板值 → 槽位 → 方块状态 的匹配缓存（只在色板被改时失效）。 */
    private final Map<Integer, BlockState> cache = new HashMap<>();
    /** 关键词 → 候选方块池。 */
    private final Map<String, List<Block>> poolCache = new HashMap<>();

    private VariantColorSwatch() {}

    // ---------------------------------------------------------------- 颜色读写

    /** 打包为 0xRRGGBB（供 NBT / JSON 存储）。 */
    public static int packRgb(float r, float g, float b) {
        return (channel(r) << 16) | (channel(g) << 8) | channel(b);
    }

    private static int channel(float v) {
        if (Float.isNaN(v)) return 0;
        int i = Math.round(v * 255f);
        return i < 0 ? 0 : Math.min(i, 255);
    }

    /** 色板当前的 0xRRGGBB。 */
    public int rgb() {
        return packRgb(rgb[0], rgb[1], rgb[2]);
    }

    /**
     * 配置加载 / 预设读取专用：写值并**立即同步快照**，因此不产生"用户修改"。
     *
     * <p>这正是"没动就不更新方块"的实现点 —— 被动写入绝不触发匹配。
     */
    public void silentLoad(int rgbPacked) {
        rgb[0] = ((rgbPacked >> 16) & 0xFF) / 255f;
        rgb[1] = ((rgbPacked >> 8) & 0xFF) / 255f;
        rgb[2] = (rgbPacked & 0xFF) / 255f;
        lastSeen[0] = rgb[0];
        lastSeen[1] = rgb[1];
        lastSeen[2] = rgb[2];
        forced = false;
    }

    /**
     * 从 {@link MoreScriptConfig} 的 JSON **一次性**初始化共享色板。
     *
     * <p>只在色板还没被任何工具初始化过时生效；之后重复调用是空操作。
     * 这样第二个打开的工具不会把用户刚在第一个工具里调好的颜色顶回配置里的旧值
     * （配置写盘是节流的，可能还落后于界面）。
     */
    /**
     * 色板是否**尚未**被任何工具初始化过（内部快照未建立）。
     *
     * <p>构造新的工具实例时用它做守卫：已初始化就不要再读配置，
     * 否则会把用户刚调好的颜色拉回 JSON 里的旧值。
     */
    public boolean isUninitialised() {
        return Float.isNaN(lastSeen[0]);
    }

    public void adoptConfigIfUnset() {
        if (!Float.isNaN(lastSeen[0])) return;
        silentLoad(packRgb(
            MoreScriptConfig.getVariantSwatchR(),
            MoreScriptConfig.getVariantSwatchG(),
            MoreScriptConfig.getVariantSwatchB()));
    }

    /** 清除：回到中性灰，并标记为一次显式更新。 */
    public void clearAndApply() {
        rgb[0] = DEFAULT_R;
        rgb[1] = DEFAULT_G;
        rgb[2] = DEFAULT_B;
        lastSeen[0] = rgb[0];
        lastSeen[1] = rgb[1];
        lastSeen[2] = rgb[2];
        forced = true;
    }

    /**
     * 重置为默认色并强制一次更新。
     *
     * <p>与 {@link #clearAndApply} 语义相同（默认色即中性灰），
     * 分开命名是为了让调用点的意图（"重置色板" vs "清除取色"）可读。
     */
    public void resetToDefault() {
        clearAndApply();
    }

    // ---------------------------------------------------------------- 变化检测

    /**
     * 取出"是否发生了用户修改"并消费（同步内部快照）。
     *
     * @return true = 色板刚被改过，下游应重新匹配方块
     */
    public boolean consumeChanged() {
        boolean first = Float.isNaN(lastSeen[0]);
        boolean diff = first
            || rgb[0] != lastSeen[0] || rgb[1] != lastSeen[1] || rgb[2] != lastSeen[2];

        lastSeen[0] = rgb[0];
        lastSeen[1] = rgb[1];
        lastSeen[2] = rgb[2];

        if (forced) {
            forced = false;
            return true;
        }
        // 首帧只建立快照：此时工具里还没有"用户的选择"可被覆盖
        return diff && !first;
    }

    /** 色板变化后清空匹配缓存（配置里的调色板开关变化时也应由调用方清一次）。 */
    public void clearCache() {
        cache.clear();
        poolCache.clear();
    }

    // ---------------------------------------------------------------- 最近色查询（BlockPalette 的 8 槽位）

    /**
     * 按 {@link BlockPalette} 槽位取最近色方块；无可用候选返回 {@code null}
     * （调用方保持原样，绝不换成一个形状不对的方块）。
     */
    public BlockState stateForSlot(int slot) {
        BlockState cached = cache.get(slot);
        if (cached != null) return cached;

        OklabColor target = OklabColor.fromRgb(rgb());
        BlockState out = switch (slot) {
            case BlockPalette.SLOT_FULL -> nearestFullCube(target);
            case BlockPalette.SLOT_SLAB -> familyVariant(BlockPalette.SLOT_SLAB, target);
            case BlockPalette.SLOT_STAIR -> familyVariant(BlockPalette.SLOT_STAIR, target);
            case BlockPalette.SLOT_WALL -> familyVariant(BlockPalette.SLOT_WALL, target);
            default -> {
                String kw = BLOCK_PALETTE_KEYWORDS[slot];
                yield kw == null ? null : nearestInPool(kw, target);
            }
        };
        if (out != null) cache.put(slot, out);
        return out;
    }

    /** BlockPalette 8 槽位的关键词；{@code null} = 走 family（楼梯/台阶/墙）或满方块池。 */
    private static final String[] BLOCK_PALETTE_KEYWORDS = {
        null,                       // SLOT_FULL —— 满方块池
        null,                       // SLOT_SLAB —— family
        null,                       // SLOT_STAIR —— family
        "trapdoor",                 // SLOT_TRAPDOOR
        "_piston",                  // SLOT_PISTON
        null,                       // SLOT_WALL —— family
        "stained_glass_pane",       // SLOT_PANE
        "daylight_detector",        // SLOT_DAYLIGHT_DETECTOR
    };

    // ---------------------------------------------------------------- 最近色查询（MimicBrush 的 20 选择器）

    public static final int M_FULL = 0;
    public static final int M_SLAB = 1;
    public static final int M_STAIR = 2;
    public static final int M_TRAPDOOR = 3;
    public static final int M_WALL = 4;
    public static final int M_PISTON = 5;
    public static final int M_PANE = 6;
    public static final int M_DAYLIGHT = 7;
    public static final int M_CHAIN = 8;
    public static final int M_LIGHTNING_ROD = 9;
    public static final int M_END_ROD = 10;
    public static final int M_FLOWER_POT = 11;
    public static final int M_WALL_SKULL = 12;
    public static final int M_SKULL = 13;
    public static final int M_LEVER = 14;
    public static final int M_BUTTON = 15;
    public static final int M_WALL_SIGN = 16;
    public static final int M_PUMPKIN_STEM = 17;
    public static final int M_FENCE = 18;
    public static final int M_FENCE_GATE = 19;

    public static final int M_COUNT = 20;

    /**
     * MimicBrush 20 个选择器的关键词；{@code null} = 该类别没有可换色的同类方块，
     * 色板对它不生效（保持用户手选）。这类别多数在 vanilla 里只有一种方块
     * （锁链 / 避雷针 / 末地烛 / 花盆 / 拉杆 / 阳光探测器 / 活塞），
     * 强行"按色匹配"会把它们换成形状不对的方块，因此刻意不做。
     */
    private static final String[] MIMIC_KEYWORDS = {
        null,                 // M_FULL —— 满方块池
        null,                 // M_SLAB —— family
        null,                 // M_STAIR —— family
        "trapdoor",           // M_TRAPDOOR —— 各式木质活板门
        null,                 // M_WALL —— family
        null,                 // M_PISTON —— 仅普通/黏性
        "stained_glass_pane", // M_PANE —— 16 色染色玻璃板
        null,                 // M_DAYLIGHT —— 仅一种
        null,                 // M_CHAIN —— 仅一种
        null,                 // M_LIGHTNING_ROD —— 仅一种
        null,                 // M_END_ROD —— 仅一种
        null,                 // M_FLOWER_POT —— 仅一种
        "skull",              // M_WALL_SKULL
        "skull",              // M_SKULL
        null,                 // M_LEVER —— 仅一种
        "button",             // M_BUTTON —— 各式按钮
        "sign",               // M_WALL_SIGN —— 各式告示牌
        null,                 // M_PUMPKIN_STEM —— 仅三种且形状不同
        "fence",              // M_FENCE —— 各式栅栏（不含栅栏门）
        "fence_gate",         // M_FENCE_GATE
    };

    /**
     * 按 MimicBrush 槽位取最近色方块；返回 {@code null} 表示该类别不支持换色
     * 或池里没有同色候选，调用方应保持用户手选的方块不动。
     */
    public BlockState stateForMimicSlot(int slot) {
        OklabColor target = OklabColor.fromRgb(rgb());
        return switch (slot) {
            case M_FULL -> nearestFullCube(target);
            case M_SLAB -> familyVariant(BlockPalette.SLOT_SLAB, target);
            case M_STAIR -> familyVariant(BlockPalette.SLOT_STAIR, target);
            case M_WALL -> familyVariant(BlockPalette.SLOT_WALL, target);
            default -> {
                String kw = (slot >= 0 && slot < M_COUNT) ? MIMIC_KEYWORDS[slot] : null;
                yield kw == null ? null : nearestInPool(kw, target);
            }
        };
    }

    // ---------------------------------------------------------------- 内部匹配

    /** 满方块池（调色板条目）里取最近色。 */
    private static BlockState nearestFullCube(OklabColor target) {
        BlockColorPalette.Entry best = null;
        double bestD = Double.MAX_VALUE;
        for (BlockColorPalette.Entry e : paletteEntries()) {
            double d = e.color.distSq(target);
            if (d < bestD) { bestD = d; best = e; }
        }
        return best == null ? null : best.state;
    }

    /**
     * 台阶 / 楼梯 / 墙走 vanilla {@code BlockFamilies}：先按颜色选最近基础方块，
     * 再取其对应形状的变体 —— 保证"色对且形状对"。
     */
    private static BlockState familyVariant(int slot, OklabColor target) {
        BlockColorPalette.Family fam = palette().nearestFamily(slot, target);
        if (fam == null) return null;
        Block variant = BlockColorPalette.variantFor(fam, slot);
        return variant == null ? null : variant.defaultBlockState();
    }

    /** 在"名称含关键词"的方块池里取最近色。 */
    private static BlockState nearestInPool(String keyword, OklabColor target) {
        List<Block> pool = poolFor(keyword);
        Block best = null;
        double bestD = Double.MAX_VALUE;
        for (Block b : pool) {
            OklabColor c = averageColorOf(b);
            if (c == null) continue;
            double d = c.distSq(target);
            if (d < bestD) { bestD = d; best = b; }
        }
        return best == null ? null : best.defaultBlockState();
    }

    /** 关键词 → 候选方块池（惰性构建并缓存）。 */
    private static List<Block> poolFor(String keyword) {
        List<Block> cached = SHARED.poolCache.get(keyword);
        if (cached != null) return cached;

        List<Block> pool = new ArrayList<>();
        for (Block b : BuiltInRegistries.BLOCK) {
            Identifier id = BuiltInRegistries.BLOCK.getKey(b);
            if (id == null) continue;
            if (id.getPath().contains(keyword)) pool.add(b);
        }
        SHARED.poolCache.put(keyword, pool);
        return pool;
    }

    /**
     * 方块的代表色（平均贴图色 → Oklab），含**非满方块**。
     *
     * <p>委托给 {@link BlockColorPalette#colorOfBlock}：色板要给玻璃板 / 活板门 /
     * 按钮这类非满方块选色，而 {@code entriesView()} 只收录满方块。
     * 取不到贴图的方块返回 {@code null} 并被跳过，避免被当成黑色。
     */
    private static OklabColor averageColorOf(Block b) {
        return palette().colorOfBlock(b);
    }

    private static BlockColorPalette palette() {
        return BlockColorPalette.get(
            MoreScriptConfig.isPaletteExcludeFluid(),
            MoreScriptConfig.isPaletteExcludeGlass(),
            MoreScriptConfig.isPaletteExcludeLuminous());
    }

    private static List<BlockColorPalette.Entry> paletteEntries() {
        return palette().entriesView();
    }
}
