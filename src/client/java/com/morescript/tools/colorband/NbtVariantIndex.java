package com.morescript.tools.colorband;

import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.block.BannerBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BannerPattern;
import net.minecraft.world.level.block.state.BlockState;
import com.moulberry.axiom.utils.OkLabColourUtils;
import org.slf4j.Logger;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * NBT 变体索引：把「外观由 NBT 决定的方块」纳入色带候选池。
 *
 * <h2>为什么需要单独一条索引</h2>
 * {@code FaceColorIndex} 的颜色来自方块模型的 quad 贴图。而旗帜图案、陶罐面、物品展示
 * 的贴图<b>不在方块模型里</b> —— 那些渲染走 BlockEntityRenderer，quad 路径必然取不到色。
 * 所以 NBT 变体必须单独合成、单独建索引，再与主池合并。
 *
 * <h2>为什么走纯 CPU 合成，而不是 GPU 渲染</h2>
 * <ol>
 *   <li><b>光照会污染颜色</b>：{@code light.glsl:17} 的
 *       {@code lightAccum = min(1, (max(0,dot(L0,N)) + max(0,dot(L1,N)))*0.6 + 0.4)}
 *       取值范围 [0.4, 1.0]，是<b>逐面</b>系数。渲染平均色 = 贴图色 × 一个
 *       「取决于各面朝向与像素占比」的加权系数，同一张贴图在不同形状上会得到不同平均色，
 *       最近邻排序被系统性污染。本项目与 Axiom 两个独立实现都选择「未受光照的贴图色」。</li>
 *   <li><b>图案贴图就在 jar 里</b>：{@code assets/minecraft/textures/entity/banner/*.png}
 *       共 44 张（43 图案 + base），合成规则简单，纯 CPU 即可复现。</li>
 *   <li>顺带绕开 GPU 路线三个坑：{@code GuiItemAtlas} 的纹理 usage=13 不含
 *       {@code USAGE_COPY_SRC} 导致回读被拒；{@code renderAllFeatures} 不可重入；
 *       它不受光照只因恰好跑在 {@code useUiLightmap==true} 的窗口内。</li>
 * </ol>
 *
 * <h2>合成规则</h2>
 * 布面填底色 → 图案区把「图案像素灰度 × 层色」正片叠底上去。
 * 依据：图案贴图不是纯白遮罩（{@code border.png} 的 RGB 是 209~212，自带明暗细节），
 * 而 {@code BannerRenderer} 的最终像素 = 图案texel × 层色。
 *
 * <h2>双维度</h2>
 * 每个变体除平均色外还记录<b>图案强度</b>（格内 L 的标准差）。
 * 实测：同一目标色下常有 39~242 个变体落在 ΔE&lt;0.04 内，而它们的图案强度
 * 可相差 0.04~0.16 —— 这正是复现「人眼色带每格图案不同、颜色却连贯」的关键。
 *
 * <h2>NBT 格式</h2>
 * <pre>{"patterns":[{"pattern":"minecraft:circle_middle","color":"red"}]}</pre>
 * 键名来自 {@code BannerBlockEntity.TAG_PATTERNS}，两个内层键来自
 * {@code BannerPatternLayers.Layer.CODEC}（{@code pattern} / {@code color}）。
 * 注意 {@code BannerBlockEntity.MAX_PATTERNS = 6} 是游戏内上限。
 */
public final class NbtVariantIndex {

    private static final Logger LOG = LogUtils.getLogger();

    /** 面内网格：4×4 = 16 块。必须与 {@code FaceColorIndex.GRID} 一致，两池距离才可比。 */
    private static final int GRID = 4;
    private static final int CELLS = GRID * GRID;

    /** 旗帜布面贴图（遮罩：决定哪些像素是布）。 */
    private static final Identifier BANNER_BASE =
        Identifier.withDefaultNamespace("textures/entity/banner/base.png");

    /** 一个可放置的变体。 */
    public record Variant(
        double l, double a, double b,
        /** 图案强度：格内 L 的标准差。0 = 纯色。 */
        double patternSd,
        /**
         * 布面的 4×4 网格（{@code [块*3 + {L,a,b}]}，编码 0~255），与
         * {@code FaceColorIndex} 同口径 —— 这样两池的距离可以直接比较。
         */
        byte[] cells,
        /** 放置用的方块状态。 */
        BlockState state,
        /** 方块实体 NBT；纯色方块为 null。 */
        CompoundTag nbt,
        /** 展示名（tooltip 用）。 */
        String label
    ) {}

    private static volatile List<Variant> built;
    private static final Object BUILD_LOCK = new Object();

    /** 贴图像素缓存：sprite → 行优先 ARGB 二维数组。 */
    private static final Map<Identifier, int[][]> PIXEL_CACHE = new ConcurrentHashMap<>();
    private static final int[][] NO_PIXELS = new int[0][];

    private NbtVariantIndex() {}

    public static boolean isBuilt() {
        return built != null;
    }

    /** 已构建的变体；未构建时返回空表（不阻塞）。 */
    public static List<Variant> all() {
        List<Variant> b = built;
        return b == null ? List.of() : b;
    }

    /** 触发构建（幂等；约 1~3 秒，建议后台线程调用）。 */
    public static void ensureBuilt() {
        if (built != null) return;
        synchronized (BUILD_LOCK) {
            if (built != null) return;
            try {
                List<Variant> v = buildAll();
                built = v;
                LOG.info("[MoreScript] NBT 变体索引构建完成：{} 个变体", v.size());
            } catch (Throwable t) {
                LOG.warn("[MoreScript] NBT 变体索引构建失败", t);
                built = List.of();
            }
        }
    }

    // ==================== 构建 ====================

    private static List<Variant> buildAll() {
        HolderLookup.Provider regs = registryAccess();
        if (regs == null) return List.of();

        List<Holder.Reference<BannerPattern>> patterns;
        try {
            patterns = regs.lookupOrThrow(Registries.BANNER_PATTERN).listElements().toList();
        } catch (Throwable t) {
            LOG.warn("[MoreScript] 取不到 BannerPattern 注册表", t);
            return List.of();
        }

        int[][] basePixels = loadPixels(BANNER_BASE);
        if (basePixels.length == 0) return List.of();

        // 底色方块：注册名形如 white_banner / light_blue_banner，前缀即 DyeColor 名
        List<Map.Entry<DyeColor, BlockState>> bases = new ArrayList<>();
        for (Block b : BuiltInRegistries.BLOCK) {
            if (!(b instanceof BannerBlock)) continue;
            Identifier id = BuiltInRegistries.BLOCK.getKey(b);
            if (id == null) continue;
            String p = id.getPath();
            if (!p.endsWith("_banner")) continue;
            DyeColor c = DyeColor.byName(p.substring(0, p.length() - "_banner".length()), null);
            if (c == null) continue;
            try {
                bases.add(Map.entry(c, b.defaultBlockState()));
            } catch (Throwable ignored) {
                // 个别方块取不到默认状态，跳过
            }
        }
        if (bases.isEmpty()) return List.of();

        List<Variant> out = new ArrayList<>();
        for (Map.Entry<DyeColor, BlockState> be : bases) {
            int[] baseRgb = argbToRgb(be.getKey().getTextureDiffuseColor());
            for (Holder.Reference<BannerPattern> pat : patterns) {
                Identifier asset = pat.value().assetId();
                int[][] patPixels = loadPixels(asset);
                if (patPixels.length == 0) continue;
                String patternId = pat.key().identifier().toString();
                for (DyeColor layer : DyeColor.values()) {
                    Variant v = composeBanner(be.getValue(), baseRgb, basePixels,
                        asset, patPixels, patternId, layer);
                    if (v != null) out.add(v);
                }
            }
        }
        return List.copyOf(out);
    }

    /**
     * 合成一面旗帜并求平均色与图案强度。
     *
     * <p>合成：布面像素 = 底色；图案覆盖到的像素 = 图案灰度 × 层色（正片叠底）。
     * 只统计布面像素（{@code base.png} 的不透明像素），避免把透明背景算进去。
     */
    private static Variant composeBanner(BlockState state, int[] baseRgb, int[][] basePixels,
                                         Identifier asset, int[][] patPixels,
                                         String patternId, DyeColor layer) {
        int[] layerRgb = argbToRgb(layer.getTextureDiffuseColor());
        int h = Math.min(basePixels.length, patPixels.length);
        if (h == 0) return null;
        int w = Math.min(basePixels[0].length, patPixels[0].length);
        if (w == 0) return null;

        double sumL = 0, sumA = 0, sumB = 0, sumL2 = 0;
        int n = 0;
        double[] lab = new double[4];
        double[] cL = new double[GRID * GRID], cA = new double[GRID * GRID], cB = new double[GRID * GRID];
        int[] cN = new int[GRID * GRID];
        for (int y = 0; y < h; y++) {
            int[] baseRow = basePixels[y];
            int[] patRow = patPixels[y];
            for (int x = 0; x < w; x++) {
                if (((baseRow[x] >>> 24) & 0xFF) < 128) continue;   // 非布面
                int r, g, b;
                int ppx = patRow[x];
                if (((ppx >>> 24) & 0xFF) >= 128) {
                    r = (((ppx >> 16) & 0xFF) * layerRgb[0]) / 255;
                    g = (((ppx >> 8) & 0xFF) * layerRgb[1]) / 255;
                    b = ((ppx & 0xFF) * layerRgb[2]) / 255;
                } else {
                    r = baseRgb[0];
                    g = baseRgb[1];
                    b = baseRgb[2];
                }
                OkLabColourUtils.rgb2lab(r, g, b, lab);
                sumL += lab[0];
                sumA += lab[1];
                sumB += lab[2];
                sumL2 += lab[0] * lab[0];

                // 4×4 网格：与 FaceColorIndex 同口径（按比例映射，兼容 64×64 的旗帜贴图）
                int cx = Math.min(GRID - 1, x * GRID / Math.max(1, w));
                int cy = Math.min(GRID - 1, y * GRID / Math.max(1, h));
                int c = cy * GRID + cx;
                cL[c] += lab[0];
                cA[c] += lab[1];
                cB[c] += lab[2];
                cN[c]++;
                n++;
            }
        }
        if (n == 0) return null;

        double mL = sumL / n, mA = sumA / n, mB = sumB / n;
        double sd = Math.sqrt(Math.max(0.0, sumL2 / n - mL * mL));

        byte[] cells = new byte[GRID * GRID * 3];
        for (int c = 0; c < GRID * GRID; c++) {
            double cl = cN[c] > 0 ? cL[c] / cN[c] : mL;
            double ca = cN[c] > 0 ? cA[c] / cN[c] : mA;
            double cb = cN[c] > 0 ? cB[c] / cN[c] : mB;
            cells[c * 3] = clampByte(cl / 100.0 * 255.0);
            cells[c * 3 + 1] = clampByte(ca + 127.5);
            cells[c * 3 + 2] = clampByte(cb + 127.5);
        }

        CompoundTag layerTag = new CompoundTag();
        layerTag.putString("pattern", patternId);
        layerTag.putString("color", layer.getSerializedName());
        ListTag list = new ListTag();
        list.add(layerTag);
        CompoundTag nbt = new CompoundTag();
        nbt.put("patterns", list);

        String label = layer.getName() + " " + asset.getPath();
        return new Variant(mL, mA, mB, sd, cells, state, nbt, label);
    }

    private static byte clampByte(double v) {
        int i = (int) Math.round(v);
        if (i < 0) i = 0;
        if (i > 255) i = 255;
        return (byte) i;
    }

    // ==================== 工具 ====================

    private static int[] argbToRgb(int argb) {
        int opaque = ARGB.opaque(argb);
        return new int[]{(opaque >> 16) & 0xFF, (opaque >> 8) & 0xFF, opaque & 0xFF};
    }

    /**
     * 读贴图像素（行优先 ARGB 二维数组），带缓存。
     *
     * <p>只取首帧（动画贴图高度可能大于宽度），与 {@code FaceColorIndex.textureAverage} 同口径。
     * 读不到返回空数组哨兵，避免反复尝试。
     */
    private static int[][] loadPixels(Identifier spriteId) {
        int[][] cached = PIXEL_CACHE.get(spriteId);
        if (cached != null) return cached;

        int[][] result = NO_PIXELS;
        String path = spriteId.getPath();
        if (path.contains("missingno")) {
            PIXEL_CACHE.put(spriteId, NO_PIXELS);
            return NO_PIXELS;
        }
        try {
            Minecraft mc = Minecraft.getInstance();
            String full = path.startsWith("textures/") ? path + ".png" : "textures/" + path + ".png";
            Identifier tex = Identifier.fromNamespaceAndPath(spriteId.getNamespace(), full);
            var res = mc.getResourceManager().getResource(tex);
            if (res.isPresent()) {
                BufferedImage img;
                try (InputStream in = res.get().open()) {
                    img = ImageIO.read(in);
                }
                if (img != null) {
                    int w = img.getWidth();
                    int hh = Math.min(img.getHeight(), w);
                    int[][] px = new int[hh][];
                    for (int y = 0; y < hh; y++) {
                        int[] row = new int[w];
                        for (int x = 0; x < w; x++) {
                            row[x] = img.getRGB(x, y);
                        }
                        px[y] = row;
                    }
                    result = px;
                }
            }
        } catch (Throwable ignored) {
            // 读不到就是没有像素，缓存哨兵
        }
        PIXEL_CACHE.put(spriteId, result);
        return result;
    }

    private static HolderLookup.Provider registryAccess() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc.level != null) return mc.level.registryAccess();
            if (mc.getConnection() != null) return mc.getConnection().registryAccess();
        } catch (Throwable ignored) {
            // 主菜单等场景拿不到注册表
        }
        return null;
    }
}
