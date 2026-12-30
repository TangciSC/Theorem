package com.morescript.tools.mimic;

import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptIDE;
import com.morescript.jni.NativeColorMimic;
import com.moulberry.axiom.block_maps.BlockColourMap;
import com.moulberry.axiom.utils.OkLabColourUtils;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * 等色彩转化引擎:RGB → OKLab → 方块匹配(高还原度,基于 MC 真实玻璃渲染机制)。
 *
 * 层级语义:1 = 纯基础方块匹配;2~6 = 基础方块 + 玻璃叠层混合(穷举 16 色染色玻璃有序组合)。
 *
 * 真实混合模型(研究 MC 源码 + 贴图实测):
 * - 染色玻璃无 tint,颜色 = 贴图单色(DyeColor.getMapColor().color);
 * - alpha 全部来自贴图:三档 0.400/0.608/0.639,等效平均 ≈ 0.460(GLASS_ALPHA);
 * - TRANSLUCENT 层 SRC_ALPHA 混合,绘制远→近,近层最后画:
 *   C = B·(1-a)^N + Σ_{i=1..N} G_i·a·(1-a)^(i-1)   (i=1 最近层,权重最大;能量守恒)
 * - 混合在 RGB 空间(与 MC 渲染一致),匹配距离用 OKLab(感知最优)。
 *
 * 调色板复用 Axiom BlockColourMap(懒计算、含 tint,自动适配版本)。
 *
 * 性能:层≥2 时玻璃组合搜索由 Rust 唯一实现(color_jni,KD-tree + rayon 并行):
 * - 索引点 = 全部 16^N 玻璃组合混合色的 OKLab 坐标(层 6 = 1M 点,层数变化时重建 ~0.3s);
 * - 查询 = 目标 lab(含 base 项 RGB 域修正)最近 top-K,精算补 base 项取全局最优;
 * - base 匹配留 Java(getNearestLabN top-K 候选,层 1 行为不变);
 * - Rust KD-tree 为唯一实现;JNI 异常时返回 null(调用方提示),无 Java 副本。
 */
public final class MimicColorEngine {

    /** 基础匹配范围:完整立方体(含完整玻璃)+ 排除方块实体。 */
    public static final int FLAGS = BlockColourMap.FLAG_FULL_CUBE | BlockColourMap.FLAG_NO_TILE_ENTITIES;

    /**
     * 染色玻璃贴图等效平均 alpha(实测:191px@102、60px@163、5px@155,平均 ≈ 117.3/255 ≈ 0.460;
     * 可实测校准)。
     */
    public static final float GLASS_ALPHA = 0.46f;

    /** 玻璃叠层候选:16 色染色玻璃。 */
    private static final Block[] GLASS_BLOCKS = {
        Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.WHITE.ordinal()), Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.ORANGE.ordinal()), Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.MAGENTA.ordinal()),
        Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.LIGHT_BLUE.ordinal()), Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.YELLOW.ordinal()), Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.LIME.ordinal()),
        Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.PINK.ordinal()), Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.GRAY.ordinal()), Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.LIGHT_GRAY.ordinal()),
        Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.CYAN.ordinal()), Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.PURPLE.ordinal()), Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.BLUE.ordinal()),
        Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.BROWN.ordinal()), Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.GREEN.ordinal()), Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.RED.ordinal()),
        Blocks.STAINED_GLASS.asList().get(net.minecraft.world.item.DyeColor.BLACK.ordinal())
    };

    /** base top-K 候选数(层≥2 时,质量提升:多个 base 各搜玻璃取全局最优)。 */
    public static final int BASE_CANDIDATES = 4;

    /** Rust 加速开关(层≥2)。 */
    private static final boolean USE_RUST = true;

    /** 玻璃渲染 RGB(0-255),懒加载缓存。 */
    private static double[][] glassRgb;

    /** Rust 索引已构建的层数(0 = 未构建)。 */
    private static int rustLayers = 0;
    /** Rust 可用性(首次失败后回退 Java 穷举)。 */
    private static boolean rustOk = true;
    /** Rust 失败提示已输出(一次性,防每帧刷屏)。 */
    private static boolean nativeWarned;


    /** 匹配结果:基础方块 + 玻璃层序列(glasses[0] = 最外层,权重最大)。 */
    public static final class BlendResult {
        public final BlockState base;
        public final List<BlockState> glasses;

        public BlendResult(BlockState base, List<BlockState> glasses) {
            this.base = base;
            this.glasses = glasses;
        }
    }

    private MimicColorEngine() {}

    /**
     * RGB(0-1 float)→ 匹配。
     * layers=1:纯基础;layers=2~6:基础 + (layers-1) 层玻璃叠层(真实链式 alpha 混合)。
     */
    public static BlendResult match(float r, float g, float b, int layers) {
        long t0 = System.nanoTime();
        double[] lab = new double[4];
        OkLabColourUtils.rgb2lab(r * 255f, g * 255f, b * 255f, lab);
        double tl = lab[0], ta = lab[1], tb = lab[2];

        BlockState base = BlockColourMap.getNearestLab(tl, ta, tb, FLAGS);
        BlendResult result;
        if (base == null) {
            result = null;
        } else if (layers <= 1) {
            result = new BlendResult(base, List.of());
        } else if (USE_RUST && rustOk) {
            // Rust KD-tree 为唯一实现;异常时 rustOk=false,返回 null 由调用方提示
            result = matchRust(r, g, b, layers, tl, ta, tb);
        } else {
            result = null;
        }

        return result;
    }


    /**
     * 批量匹配(唯一色去重数组,PNG 导入用)。
     * layers=1:逐色 getNearestLab(不走 Rust,行为不变)。
     * layers≥2:base top-K 候选并行获取 → 一次 JNI 批量(rayon 全核)→ 按 K 行取最优;
     * 异常/失败自动回退逐色 match。
     */
    public static BlendResult[] matchBatch(int[] rgbs, int layers) {
        long t0 = System.nanoTime();
        int n = rgbs.length;
        BlendResult[] out = new BlendResult[n];
        if (n == 0) return out;

        if (layers <= 1) {
            for (int i = 0; i < n; i++) {
                int rgb = rgbs[i];
                double[] lab = new double[4];
                OkLabColourUtils.rgb2lab((rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF, lab);
                BlockState base = BlockColourMap.getNearestLab(lab[0], lab[1], lab[2], FLAGS);
                if (base != null) out[i] = new BlendResult(base, List.of());
            }
            return out;
        }

        boolean usedRust = false;
        if (USE_RUST && rustOk) {
            try {
                ensureRustTable(layers);
                usedRust = matchBatchRust(rgbs, layers, out);
            } catch (Throwable t) {
                rustOk = false;
                warnNativeFailed(t);
            }
        }
        if (!usedRust) {
            for (int i = 0; i < n; i++) {
                int rgb = rgbs[i];
                out[i] = match(((rgb >> 16) & 0xFF) / 255f, ((rgb >> 8) & 0xFF) / 255f,
                    (rgb & 0xFF) / 255f, layers);
            }
        }

        return out;
    }

    /**
     * 批量 Rust 匹配(层≥2):base top-K 并行获取 → 一次 matchMany(n×K)→ 按 K 行取最优。
     * 返回 true 表示成功(结果写入 out)。
     */
    private static boolean matchBatchRust(int[] rgbs, int layers, BlendResult[] out) {
        int n = rgbs.length;
        int glassCount = layers - 1;

        // 每色 base top-K 候选(并行;BlockColourMap 只读,竞态由异常回退兜底)
        @SuppressWarnings("unchecked")
        java.util.List<BlockState>[] cands = new java.util.List[n];
        try {
            java.util.stream.IntStream.range(0, n).parallel().forEach(i -> {
                int rgb = rgbs[i];
                double[] lab = new double[4];
                OkLabColourUtils.rgb2lab((rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF, lab);
                cands[i] = BlockColourMap.getNearestLabN(lab[0], lab[1], lab[2], FLAGS, BASE_CANDIDATES);
            });
        } catch (Throwable t) {
            return false;
        }

        int rows = n * BASE_CANDIDATES;
        float[] targets = new float[rows * 3];
        float[] baseRgbF = new float[rows * 3];
        boolean[] hasCand = new boolean[n];
        for (int i = 0; i < n; i++) {
            int rgb = rgbs[i];
            java.util.List<BlockState> list = cands[i];
            if (list == null || list.isEmpty() || list.get(0) == null) continue;
            hasCand[i] = true;
            double[] first = rgbOf(list.get(0));
            for (int k = 0; k < BASE_CANDIDATES; k++) {
                int row = i * BASE_CANDIDATES + k;
                // targets 按行铺开(Rust 侧按 n=rows 校验数组长度)
                targets[row * 3] = (rgb >> 16) & 0xFF;
                targets[row * 3 + 1] = (rgb >> 8) & 0xFF;
                targets[row * 3 + 2] = rgb & 0xFF;
                BlockState bs = k < list.size() ? list.get(k) : list.get(0);
                double[] br = bs == null ? first : rgbOf(bs);
                baseRgbF[row * 3] = (float) br[0];
                baseRgbF[row * 3 + 1] = (float) br[1];
                baseRgbF[row * 3 + 2] = (float) br[2];
            }
        }

        int[] outCombo = new int[rows];
        float[] outDist = new float[rows];
        NativeColorMimic.matchMany(layers, rows, targets, baseRgbF, outCombo, outDist);

        // 防静默失败:Rust 未写入输出(全部为 0)时抛错回退
        boolean rustOutput = false;
        for (int r = 0; r < rows; r++) {
            if (outDist[r] != 0f || outCombo[r] != 0) {
                rustOutput = true;
                break;
            }
        }
        if (!rustOutput) {
            throw new IllegalStateException("rust matchMany produced no output");
        }

        for (int i = 0; i < n; i++) {
            if (!hasCand[i]) continue;
            int bestRow = -1;
            float bestD = Float.MAX_VALUE;
            for (int k = 0; k < BASE_CANDIDATES; k++) {
                int row = i * BASE_CANDIDATES + k;
                if (outDist[row] < bestD) {
                    bestD = outDist[row];
                    bestRow = row;
                }
            }
            if (bestRow < 0) continue;
            java.util.List<BlockState> list = cands[i];
            int bestK = bestRow % BASE_CANDIDATES;
            BlockState bestBase = bestK < list.size() ? list.get(bestK) : list.get(0);
            out[i] = new BlendResult(bestBase, decodeGlasses(outCombo[bestRow], glassCount));
        }

        return true;
    }

    /** 组合编码(4bit/层,层 0 = 最近玻璃)→ 玻璃 BlockState 列表。 */
    private static List<BlockState> decodeGlasses(int combo, int glassCount) {
        List<BlockState> glasses = new ArrayList<>(glassCount);
        for (int i = 0; i < glassCount; i++) {
            glasses.add(GLASS_BLOCKS[(combo >> (i * 4)) & 0xF].defaultBlockState());
        }
        return glasses;
    }


    /** RGB(0-255 int 0xRRGGBB)→ 匹配(单层)。 */
    public static BlockState match(int rgb) {
        return match(((rgb >> 16) & 0xFF) / 255f, ((rgb >> 8) & 0xFF) / 255f, (rgb & 0xFF) / 255f, 1).base;
    }

    /** float RGB → ARGB int(参考 Axiom Annotation.colourFromFloat)。 */
    public static int colourFromFloat(float r, float g, float b) {
        return 0xFF000000 | ((int) (r * 255) << 16) | ((int) (g * 255) << 8) | (int) (b * 255);
    }

    // ==================== Rust 快速路径(层≥2) ====================

    /**
     * Rust KD-tree 匹配:base top-K 候选(≥2 时)各搜玻璃取全局最优;
     * 失败(索引/加载异常)时抛错并由调用方回退穷举。
     */
    private static BlendResult matchRust(float r, float g, float b, int layers,
                                         double tl, double ta, double tb) {
        try {
            ensureRustTable(layers);
        } catch (Throwable t) {
            rustOk = false;
            warnNativeFailed(t);
            return null;
        }
        int glassCount = layers - 1;
        try {
            List<BlockState> baseCands = BlockColourMap.getNearestLabN(tl, ta, tb, FLAGS, BASE_CANDIDATES);
            if (baseCands.isEmpty()) return null;

            float[] targets = {r * 255f, g * 255f, b * 255f};
            int[] outCombo = new int[1];
            float[] outDist = new float[1];
            BlockState bestBase = null;
            int bestCombo = 0;
            float bestDist = Float.MAX_VALUE;
            for (BlockState cand : baseCands) {
                if (cand == null) continue;
                double[] br = rgbOf(cand);
                NativeColorMimic.matchMany(layers, 1, targets,
                    new float[]{(float) br[0], (float) br[1], (float) br[2]}, outCombo, outDist);
                if (outDist[0] < bestDist) {
                    bestDist = outDist[0];
                    bestCombo = outCombo[0];
                    bestBase = cand;
                }
            }
            if (bestBase == null) return null;
            return new BlendResult(bestBase, decodeGlasses(bestCombo, glassCount));
        } catch (Throwable t) {
            rustOk = false;
            warnNativeFailed(t);
            return null;
        }
    }

    /** 原生引擎失败提示(一次性,输出到 IDE 面板;用户可区分 DLL 缺失与正常空结果)。 */
    private static void warnNativeFailed(Throwable t) {
        System.err.println("[MoreScript] MimicColorEngine rust failed: " + t);
        if (nativeWarned) return;
        nativeWarned = true;
        MoreScriptIDE.addOutput(I18n.get("tool.mimicbrush.native_failed"));
    }


    /** 构建/刷新 Rust 玻璃组合索引(层数变化时);优先从本地缓存加载,未命中则构建并同步写盘。 */
    private static void ensureRustTable(int layers) {
        NativeColorMimic.ensureLoaded();
        if (rustLayers == layers) return;
        ensureGlassRgb();
        float[] glassF = flattenGlassRgb();
        if (tryLoadRustIndex(layers, glassF)) {
            rustLayers = layers;
            return;
        }
        NativeColorMimic.buildSuffixTable(layers, glassF);
        rustLayers = layers;
        trySaveRustIndex(layers, glassF);
    }

    private static float[] flattenGlassRgb() {
        float[] glassF = new float[GLASS_BLOCKS.length * 3];
        int idx = 0;
        for (double[] gr : glassRgb) {
            glassF[idx++] = (float) gr[0];
            glassF[idx++] = (float) gr[1];
            glassF[idx++] = (float) gr[2];
        }
        return glassF;
    }

    // ==================== 本地索引缓存(全量:点集 + KD 树) ====================

    private static final long INDEX_MAGIC = 0x4D43494458563031L; // "MCIDXV01"
    private static final int INDEX_VERSION = 1;

    private static java.io.File indexFile(int layers) {
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc == null || mc.gameDirectory == null) return null;
            return new java.io.File(mc.gameDirectory, "config/morescript/cache/colorindex_v1_l" + layers + ".bin");
        } catch (Throwable t) {
            return null;
        }
    }

    /** 文件头:magic + version + layers + 玻璃 RGB(48 float)+ 数据体长度 + 数据体。 */
    private static boolean tryLoadRustIndex(int layers, float[] glassF) {
        java.io.File f = indexFile(layers);
        if (f == null || !f.isFile()) return false;
        try (java.io.DataInputStream in = new java.io.DataInputStream(
                new java.io.BufferedInputStream(new java.io.FileInputStream(f)))) {
            if (in.readLong() != INDEX_MAGIC) return false;
            if (in.readInt() != INDEX_VERSION) return false;
            if (in.readInt() != layers) return false;
            for (int i = 0; i < 48; i++) {
                if (in.readFloat() != glassF[i]) return false;
            }
            int len = in.readInt();
            if (len <= 0 || len > 256 * 1024 * 1024) return false;
            byte[] body = new byte[len];
            in.readFully(body);
            return NativeColorMimic.loadIndex(layers, body);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 同步写盘(失败静默,不影响功能)。 */
    private static void trySaveRustIndex(int layers, float[] glassF) {
        try {
            byte[] body = NativeColorMimic.saveIndex(layers);
            if (body == null || body.length == 0) return;
            java.io.File f = indexFile(layers);
            if (f == null) return;
            java.io.File parent = f.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            try (java.io.DataOutputStream out = new java.io.DataOutputStream(
                    new java.io.BufferedOutputStream(new java.io.FileOutputStream(f)))) {
                out.writeLong(INDEX_MAGIC);
                out.writeInt(INDEX_VERSION);
                out.writeInt(layers);
                for (float v : glassF) out.writeFloat(v);
                out.writeInt(body.length);
                out.write(body);
            }
        } catch (Throwable t) {
            // 静默:缓存失败不影响功能
        }
    }

    private static void ensureGlassRgb() {
        if (glassRgb != null) return;
        glassRgb = new double[GLASS_BLOCKS.length][];
        for (int i = 0; i < GLASS_BLOCKS.length; i++) {
            Vec3 lab = BlockColourMap.getLab(GLASS_BLOCKS[i]);
            glassRgb[i] = rgbOf(lab);
        }
    }

    private static double[] rgbOf(BlockState state) {
        return rgbOf(BlockColourMap.getLab(state.getBlock()));
    }

    private static double[] rgbOf(Vec3 lab) {
        int rgb = OkLabColourUtils.lab2rgb(lab.x, lab.y, lab.z);
        return new double[]{(rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF};
    }
}
