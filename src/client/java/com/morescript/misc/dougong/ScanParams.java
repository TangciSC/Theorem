package com.morescript.misc.dougong;

/**
 * 识别参数（全部可在窗口里现场调）。
 *
 * <p>默认值是照"轴线对齐的单层木构"定的：柱高至少 4 格、柱截面不超过 3×3、
 * 梁（阑额/枋）连续至少 3 格。判据全部基于"实心/空气"，不看材质 ——
 * 彩画、包镶、不同木料都不影响。
 *
 * @param minColumnRun    柱子的最小竖向连续高度（格）
 * @param maxColumnWidth  柱子允许的最大截面边长（格）
 * @param beamMinRun      梁的最小连续长度（格）
 * @param groundPercent   判定"地面/楼板整层"的实心占比（%）；从选区最底层往上找，
 *                        第一个低于该占比的层就是地面之上
 * @param sampleHeight    柱顶上方寻找斗拱样板的最高格数
 * @param useSymmetry     是否用对称性做补漏/消误
 */
public record ScanParams(
        int minColumnRun,
        int maxColumnWidth,
        int beamMinRun,
        int groundPercent,
        int sampleHeight,
        boolean useSymmetry) {

    public ScanParams {
        if (minColumnRun < 2) minColumnRun = 2;
        if (maxColumnWidth < 1) maxColumnWidth = 1;
        if (beamMinRun < 2) beamMinRun = 2;
        if (groundPercent < 10) groundPercent = 10;
        if (groundPercent > 100) groundPercent = 100;
        if (sampleHeight < 1) sampleHeight = 1;
    }

    public static ScanParams defaults() {
        return new ScanParams(4, 3, 3, 50, 6, true);
    }

    public float groundFraction() {
        return groundPercent / 100f;
    }
}
