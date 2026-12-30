package com.morescript.jni;

import com.morescript.ffm.binding.ColorBinding;

/**
 * MimicBrush 色彩匹配绑定。
 *
 * <p><b>实现已从 JNI 切换为 FFM</b>（{@code java.lang.foreign}）。
 * 本类保留原有包名与方法签名，调用方（{@code MimicColorEngine}）无需改动。
 *
 * <p>语义与 {@code MimicColorEngine} 穷举搜索一致：玻璃权重 {@code w[i]=a·(1-a)^i}、
 * 混合在 RGB、距离用 OKLab（逐位复刻 {@code OkLabColourUtils}）。原生侧构建全部
 * 16^N 玻璃组合的 OKLab 空间 KD-tree（层数 6 = 1,048,576 点），批量查询用 rayon 并行。
 *
 * <h2>⚠️ 四个调用必须同走 FFM</h2>
 * 玻璃索引是**进程级全局状态**，但 {@code ffm_jni} 与旧的 {@code color_jni} 各有各的
 * 副本 —— 用 FFM 的 {@code buildSuffixTable} 建好索引后，JNI 的 {@code saveIndex}
 * 是看不到它的。因此本类**完全基于 FFM**，不做「失败回退 JNI」的降级：
 * 混用会得到「索引不存在」这类静默错误结果，比直接失败更危险。
 *
 * <h2>失败语义（与迁移前一致）</h2>
 * <ul>
 *   <li>{@code buildSuffixTable}：原本是 {@code void} 且失败静默 → 仍为 {@code void}，
 *       失败时全局索引保持原值（不破坏已有索引）</li>
 *   <li>{@code matchMany}：未建索引 / 参数非法时**不写**输出数组（保持原值），
 *       调用方靠「输出全 0 即视为失败」的检查回退</li>
 *   <li>{@code saveIndex}：无索引或层数不符时返回 {@code null}
 *       （JNI 是长度为 0 的数组，调用方对两者一视同仁）</li>
 *   <li>{@code loadIndex}：返回 {@code boolean}，数据损坏 / 层数不符为 {@code false}</li>
 * </ul>
 */
public final class NativeColorMimic {

    private NativeColorMimic() {}

    /**
     * 预加载原生库。
     *
     * <p>迁移到 FFM 后不再需要 {@code System.load}（{@code ffm_jni} 由
     * {@link ColorBinding} 的静态初始化按需提取并绑定）；本方法保留是为了
     * 不改调用方签名，内部只做一次「绑定是否可用」的探测。
     */
    public static void ensureLoaded() {
        ColorBinding.isAvailable();
    }

    /**
     * 构建玻璃组合索引（层数变化时调用）。
     *
     * @param layers   层数 2~6（= 基础 + 1~5 层玻璃）
     * @param glassRgb 16 种染色玻璃 RGB（0-255，16*3 float，顺序与 GLASS_BLOCKS 一致）
     */
    public static void buildSuffixTable(int layers, float[] glassRgb) {
        ColorBinding.buildSuffixTable(layers, glassRgb);
    }

    /**
     * 批量匹配（rayon 并行）。
     *
     * <p>失败（未建索引 / 参数非法）时**不写**输出数组，与迁移前的 JNI 行为一致。
     *
     * @param layers   层数（必须与 buildSuffixTable 一致）
     * @param n        目标数量
     * @param targets  n*3 float，目标 RGB（0-255）
     * @param baseRgb  n*3 float，base 方块 RGB（0-255，由 Java getNearestLab 确定）
     * @param outCombo n int，输出组合编码（4bit/层，层 0 = 最近玻璃）
     * @param outDist  n float，输出 OKLab 平方距离
     */
    public static void matchMany(int layers, int n, float[] targets, float[] baseRgb,
                                 int[] outCombo, float[] outDist) {
        ColorBinding.matchMany(layers, n, targets, baseRgb, outCombo, outDist);
    }

    /**
     * 序列化当前索引（本地缓存用）。层数与当前索引不符时返回 {@code null}
     * （JNI 版是空数组，调用方对两者同样处理）。
     *
     * @param layers 层数（必须与 buildSuffixTable 一致）
     * @return 索引二进制（点集 + KD 树）；不可用时 {@code null}
     */
    public static byte[] saveIndex(int layers) {
        return ColorBinding.saveIndex(layers);
    }

    /**
     * 从二进制还原索引（校验通过后写回全局索引）。
     *
     * @param layers 层数
     * @param data   索引二进制（saveIndex 输出）
     * @return true = 加载成功；false = 数据损坏/层数不符（调用方应重建）
     */
    public static boolean loadIndex(int layers, byte[] data) {
        return ColorBinding.loadIndex(layers, data);
    }
}
