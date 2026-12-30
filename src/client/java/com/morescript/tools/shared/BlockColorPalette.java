package com.morescript.tools.shared;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.TransparentBlock;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.data.BlockFamilies;
import net.minecraft.data.BlockFamily;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.EmptyBlockGetter;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Auto-generated block color palette: average texture color of every eligible
 * full-cube block, in Oklab space. Also derives variant "families" (base block
 * + stairs/slab/wall) from vanilla BlockFamilies for shape-preserving coloring.
 *
 * Exclusion rules (fluid / glass / luminous configurable; non-full-cube and
 * block-entity blocks always excluded).
 */
public final class BlockColorPalette {

    public static final class Entry {
        public final BlockState state;
        public final OklabColor color;

        /** sRGB 平均贴图色（0..1，按需计算并缓存）—— 供路径追踪的反照率使用。 */
        private float[] albedo;

        Entry(BlockState state, OklabColor color) { this.state = state; this.color = color; }

        /**
         * 线性空间反照率（0..1）。物理上反照率应在线性空间做乘性弹射；
         * 取方块的平均贴图色并做 sRGB→线性转换。
         *
         * 调色板构造时平均色已被算过一次（用于 Oklab），此处按需重算并缓存，
         * 避免改动既有构造函数签名（那是被多处依赖的稳定接口）。
         */
        public float[] linearAlbedo() {
            if (albedo != null) return albedo;
            float[] out = { 0.5f, 0.5f, 0.5f };
            try {
                Integer rgb = averageTextureColor(state);
                if (rgb != null) {
                    out[0] = srgbToLinear(((rgb >> 16) & 0xFF) / 255f);
                    out[1] = srgbToLinear(((rgb >> 8) & 0xFF) / 255f);
                    out[2] = srgbToLinear((rgb & 0xFF) / 255f);
                }
            } catch (Throwable ignored) {}
            albedo = out;
            return out;
        }

        private static float srgbToLinear(float c) {
            return c <= 0.04045f ? c / 12.92f : (float) Math.pow((c + 0.055) / 1.055, 2.4);
        }
    }

    public static final class Family {
        public final Block base;
        public final Block stairs;
        public final Block slab;
        public final Block wall;
        public final OklabColor color;

        Family(Block base, Block stairs, Block slab, Block wall, OklabColor color) {
            this.base = base; this.stairs = stairs; this.slab = slab; this.wall = wall; this.color = color;
        }
    }

    private static final Set<Block> BLACKLIST = Set.of(
        Blocks.BARRIER, Blocks.STRUCTURE_VOID, Blocks.STRUCTURE_BLOCK, Blocks.JIGSAW,
        Blocks.COMMAND_BLOCK, Blocks.CHAIN_COMMAND_BLOCK, Blocks.REPEATING_COMMAND_BLOCK,
        Blocks.BEDROCK, Blocks.REINFORCED_DEEPSLATE, Blocks.SLIME_BLOCK, Blocks.HONEY_BLOCK
    );

    private final List<Entry> entries = new ArrayList<>();
    private final List<Family> families = new ArrayList<>();

    private static BlockColorPalette instance;
    private static int builtConfigHash = 0;

    /** 亮度优先匹配的缓存上限（超出整体清空；量化键使重复请求仍能命中）。 */
    private static final int NEAREST_CACHE_MAX = 1 << 16;

    private final Map<Long, Entry> nearestCache = new HashMap<>();
    private final Map<Long, Family> familyCache = new HashMap<>();
    /** 任意方块 → 代表色（含非满方块，值为 null 表示该方块取不到贴图）。 */
    private final Map<Block, OklabColor> anyBlockColor = new HashMap<>();

    public static synchronized BlockColorPalette get(boolean excludeFluid, boolean excludeGlass, boolean excludeLuminous) {
        int hash = (excludeFluid ? 1 : 0) | (excludeGlass ? 2 : 0) | (excludeLuminous ? 4 : 0);
        if (instance == null || builtConfigHash != hash) {
            instance = new BlockColorPalette(excludeFluid, excludeGlass, excludeLuminous);
            builtConfigHash = hash;
        }
        // 调色板内容变了（换配置）→ 缓存必须失效；同配置复用则保留缓存

        return instance;
    }

    private BlockColorPalette(boolean excludeFluid, boolean excludeGlass, boolean excludeLuminous) {
        Map<Block, OklabColor> colorMap = new HashMap<>();

        for (Block block : BuiltInRegistries.BLOCK) {
            BlockState state = block.defaultBlockState();
            if (state.isAir()) continue;
            if (BLACKLIST.contains(block)) continue;
            if (block instanceof EntityBlock) continue;
            if (!Block.isShapeFullBlock(state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO))) continue;
            if (excludeFluid && !state.getFluidState().isEmpty()) continue;
            if (excludeGlass && (block instanceof TransparentBlock || !state.canOcclude())) continue;
            if (excludeLuminous && state.getLightEmission() > 0) continue;

            Integer rgb = averageTextureColor(state);
            if (rgb == null) continue;

            OklabColor color = OklabColor.fromRgb(rgb);
            entries.add(new Entry(state, color));
            colorMap.put(block, color);
        }

        try {
            BlockFamilies.getAllFamilies().forEach(family -> {
                Block base = family.getBaseBlock();
                OklabColor color = colorMap.get(base);
                if (color == null) return;
                Block stairs = family.get(BlockFamily.Variant.STAIRS);
                Block slab = family.get(BlockFamily.Variant.SLAB);
                Block wall = family.get(BlockFamily.Variant.WALL);
                if (stairs == null && slab == null && wall == null) return;
                families.add(new Family(base, stairs, slab, wall, color));
            });
        } catch (Throwable ignored) {}
    }

    public int size() { return entries.size(); }

    public int familyCount() { return families.size(); }

    /**
     * 只读访问满方块条目列表。
     *
     * <p>供 {@link VariantColorSwatch} 做"按颜色快速选方块"的最近色匹配：
     * 色板需要遍历候选集，但不该（也无法）重建这份调色板。
     * 返回的是**内部列表本身**，调用方只读，禁止修改。
     */
    public List<Entry> entriesView() {
        return java.util.Collections.unmodifiableList(entries);
    }

    /**
     * 任意方块的代表色（平均贴图色 → Oklab），含**非满方块**。
     *
     * <p>{@link #entriesView} 只收录满方块（那是 VoxelShader 的着色池），
     * 而变体色板还要给玻璃板 / 活板门 / 按钮这类非满方块选色，
     * 因此单独提供按方块的查询。结果按方块缓存，重复查询无额外开销；
     * 取不到贴图（模型缺失 / 无贴图）时返回 {@code null}，调用方应跳过该方块
     * —— 否则它会被当成黑色而永远匹配不上。
     */
    public OklabColor colorOfBlock(Block block) {
        OklabColor cached = anyBlockColor.get(block);
        if (cached != null) return cached;
        if (anyBlockColor.containsKey(block)) return null;   // 已知取不到，不再重试

        Integer rgb = averageTextureColor(block.defaultBlockState());
        OklabColor color = rgb == null ? null : OklabColor.fromRgb(rgb);
        anyBlockColor.put(block, color);
        return color;
    }

    /**
     * 按方块身份取调色板条目（同一方块颜色唯一）。
     *
     * 用于 VoxelShader 保形换色：需要知道某方块在 Oklab 空间的**基准色**，
     * 而 entries 是按方块注册的；不在池中（非满方块 / 被排除）返回 {@code null}。
     */
    public Entry byBlock(Block block) {
        for (Entry e : entries) {
            if (e.state.getBlock() == block) return e;
        }
        return null;
    }

    /**
     * 最近色（等权 Oklab 距离）。等价于 {@code nearest(target, 1.0)}。
     */
    public Entry nearest(OklabColor target) {
        return nearest(target, 1.0, -1, -1, -1);
    }

    /**
     * 亮度优先最近色：`distSq = lumaWeight·ΔL² + (Δa² + Δb²)`。
     *
     * `lumaWeight > 1` 时更看重**明度贴合** —— 光照本质上只改明度，
     * 因此"明度对但色相略偏"通常比"色相对但明暗错"更顺眼。
     *
     * @param qx/qy/qz 量化缓存键（≥0 时启用）；传 −1 表示不缓存
     */
    public Entry nearest(OklabColor target, double lumaWeight, int qx, int qy, int qz) {
        if (qx >= 0) {
            long key = ((long) qx << 42) | ((long) qy << 21) | (long) qz;
            Entry cached = nearestCache.get(key);
            if (cached != null) return cached;
            Entry r = nearestUncached(target, lumaWeight);
            // 缓存有界：超过阈值整体清空（简单、无 LRU 维护成本，且重复请求仍会命中）
            if (nearestCache.size() > NEAREST_CACHE_MAX) nearestCache.clear();
            nearestCache.put(key, r);
            return r;
        }
        return nearestUncached(target, lumaWeight);
    }

    private Entry nearestUncached(OklabColor target, double lumaWeight) {
        Entry best = null;
        double bestDist = Double.MAX_VALUE;
        double w = (lumaWeight > 0 && Double.isFinite(lumaWeight)) ? lumaWeight : 1.0;
        for (Entry e : entries) {
            double dl = e.color.l - target.l;
            double da = e.color.a - target.a;
            double db = e.color.b - target.b;
            double d = w * dl * dl + da * da + db * db;
            if (d < bestDist) { bestDist = d; best = e; }
        }
        return best;
    }

    /** 该槽位下所有可用 family（供保形换色按方块反查基准色）。 */
    public java.util.List<Family> familiesFor(int slot) {
        java.util.List<Family> out = new ArrayList<>();
        for (Family f : families) {
            if (variantFor(f, slot) != null) out.add(f);
        }
        return out;
    }

    /** Nearest family that provides the given variant slot (SLOT_STAIR/SLOT_SLAB/SLOT_WALL). */
    public Family nearestFamily(int slot, OklabColor target) {
        return nearestFamily(slot, target, 1.0, -1, -1, -1);
    }

    /** 亮度优先的最近 family（语义同 {@link #nearest(OklabColor, double, int, int, int)}）。 */
    public Family nearestFamily(int slot, OklabColor target, double lumaWeight,
                                int qx, int qy, int qz) {
        if (qx >= 0) {
            long key = (1L << 62) | ((long) slot << 55)
                     | ((long) qx << 36) | ((long) qy << 18) | (long) qz;
            Family cached = familyCache.get(key);
            if (cached != null) return cached;
            Family r = nearestFamilyUncached(slot, target, lumaWeight);
            if (familyCache.size() > NEAREST_CACHE_MAX) familyCache.clear();
            familyCache.put(key, r);
            return r;
        }
        return nearestFamilyUncached(slot, target, lumaWeight);
    }

    private Family nearestFamilyUncached(int slot, OklabColor target, double lumaWeight) {
        Family best = null;
        double bestDist = Double.MAX_VALUE;
        double w = (lumaWeight > 0 && Double.isFinite(lumaWeight)) ? lumaWeight : 1.0;
        for (Family f : families) {
            Block variant = variantFor(f, slot);
            if (variant == null) continue;
            double dl = f.color.l - target.l;
            double da = f.color.a - target.a;
            double db = f.color.b - target.b;
            double d = w * dl * dl + da * da + db * db;
            if (d < bestDist) { bestDist = d; best = f; }
        }
        return best;
    }

    /** 量化缓存键：L 取 1/24 精度、a/b 取 1/8 精度（足够稳定，缓存命中率高）。 */
    public static int quantL(float l) { return Math.round(clamp01(l) * 24f); }

    public static int quantAB(float v) { return Math.round((v + 0.5f) * 8f); }

    private static float clamp01(float v) {
        return v < 0f ? 0f : Math.min(v, 1f);
    }

    /** 清空匹配缓存（调色板重建后调用）。 */
    public void clearCache() {
        nearestCache.clear();
        familyCache.clear();
        anyBlockColor.clear();
    }

    public static Block variantFor(Family f, int slot) {
        return switch (slot) {
            case BlockPalette.SLOT_STAIR -> f.stairs;
            case BlockPalette.SLOT_SLAB -> f.slab;
            case BlockPalette.SLOT_WALL -> f.wall;
            default -> null;
        };
    }

    /**
     * 方块状态的平均贴图色（0xRRGGBB）；取不到贴图返回 {@code null}。
     *
     * <p>原本只服务于满方块调色板的构造。变体色板（{@link VariantColorSwatch}）
     * 需要给**非满方块**（玻璃板 / 活板门 / 按钮 …）按颜色排序，因此开放为包内可用 ——
     * 逻辑与调色板构造时用的是同一份实现，不会产生两套口径。
     */
    static Integer averageTextureColor(BlockState state) {
        try {
            Minecraft mc = Minecraft.getInstance();
            TextureAtlasSprite sprite = mc.getModelManager().getBlockStateModelSet().getParticleMaterial(state).sprite();
            Identifier sid = sprite.contents().name();
            if (sid.getPath().contains("missingno")) return null;
            Identifier tex = Identifier.fromNamespaceAndPath(sid.getNamespace(), "textures/" + sid.getPath() + ".png");
            var resource = mc.getResourceManager().getResource(tex);
            if (resource.isEmpty()) return null;
            BufferedImage img;
            try (var in = resource.get().open()) {
                img = ImageIO.read(in);
            }
            if (img == null) return null;
            int w = img.getWidth();
            int h = Math.min(img.getHeight(), w);
            long r = 0, g = 0, b = 0, count = 0;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int argb = img.getRGB(x, y);
                    int alpha = (argb >>> 24) & 0xFF;
                    if (alpha < 128) continue;
                    r += (argb >> 16) & 0xFF;
                    g += (argb >> 8) & 0xFF;
                    b += argb & 0xFF;
                    count++;
                }
            }
            if (count == 0) return null;
            return (int) ((r / count) << 16 | (g / count) << 8 | (b / count));
        } catch (Throwable t) {
            return null;
        }
    }
}
