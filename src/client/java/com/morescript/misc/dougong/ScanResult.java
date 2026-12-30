package com.morescript.misc.dougong;

import java.util.List;

/**
 * 一次扫描的结果（<b>只读</b>：P1 阶段不会写任何方块）。
 *
 * @param bounds      扫描范围
 * @param params      本次使用的参数（窗口回显用）
 * @param groundY     判定出的地面/楼板层；{@code -1} 表示选区里没有整层实心面
 * @param beamLayerY  判定出的梁层（阑额/枋所在高度）
 * @param beamTopY    梁的顶面（多层圈梁时取最高一层；斗拱从这里往上长）
 * @param symmetry    对称轴；没找到为 {@code null}
 * @param columns     识别出的柱头
 * @param samples     柱顶上方识别出的斗拱样板
 * @param warnings    告警（i18n 键）
 * @param elapsedNanos 扫描耗时
 */
public record ScanResult(
        Bounds bounds,
        ScanParams params,
        int groundY,
        int beamLayerY,
        int beamTopY,
        Symmetry symmetry,
        List<Column> columns,
        List<Sample> samples,
        List<String> warnings,
        long elapsedNanos) {

    public boolean hasColumns() {
        return !columns.isEmpty();
    }

    /** 柱头类型：按"梁从柱头伸出去的方向数"分。 */
    public enum ColumnType {
        /** 孤柱：四个方向都没有梁 */
        SINGLE("misc.dougong.type.single"),
        /** 端柱：只有一个方向有梁 */
        END("misc.dougong.type.end"),
        /** 中柱：两个方向、且相对（穿枋） */
        MID("misc.dougong.type.mid"),
        /** 转角柱：两个方向、且相邻 */
        CORNER("misc.dougong.type.corner"),
        /** 三面出梁 */
        TEE("misc.dougong.type.tee"),
        /** 十字：四面出梁 */
        CROSS("misc.dougong.type.cross");

        private final String i18nKey;

        ColumnType(String i18nKey) {
            this.i18nKey = i18nKey;
        }

        public String i18nKey() {
            return i18nKey;
        }
    }

    /** 转角柱的凹凸：决定用哪个转角样板。 */
    public enum CornerKind {
        /** 阳角：斗拱朝建筑外侧挑 */
        CONVEX("misc.dougong.corner.convex"),
        /** 阴角：斗拱朝凹口挑 */
        CONCAVE("misc.dougong.corner.concave"),
        /** 判不出来（周围没有墙/实体可参照） */
        UNKNOWN("misc.dougong.corner.unknown");

        private final String i18nKey;

        CornerKind(String i18nKey) {
            this.i18nKey = i18nKey;
        }

        public String i18nKey() {
            return i18nKey;
        }
    }

    /**
     * 一个柱头。
     *
     * @param x          柱心 X
     * @param z          柱心 Z
     * @param topY       柱顶 Y
     * @param runLength  竖向连续高度
     * @param width      柱截面 X 向宽度
     * @param depth      柱截面 Z 向深度
     * @param type       类型
     * @param beamMask   梁方向位掩码（见 {@link #DIR_X_POS} 等）
     * @param cornerKind 转角凹凸（非转角柱为 {@code UNKNOWN}）
     * @param flags      附注（i18n 键），如"对称补出"
     */
    public record Column(
            int x,
            int z,
            int topY,
            int runLength,
            int width,
            int depth,
            ColumnType type,
            int beamMask,
            CornerKind cornerKind,
            List<String> flags) {

        public boolean hasBeam(int dirBit) {
            return (beamMask & dirBit) != 0;
        }
    }

    /**
     * 柱顶上方找到的一坨"附加结构"（斗拱候样板）。
     *
     * @param x          锚点柱心 X（= 检测到它的那根柱头）
     * @param z          锚点柱心 Z
     * @param baseY      簇最低 Y
     * @param minX       簇包围盒最小 X
     * @param minZ       簇包围盒最小 Z
     * @param width      X 向包围盒宽
     * @param depth      Z 向包围盒深
     * @param height     Y 向包围盒高
     * @param blocks     方块数
     * @param sourceType 所在柱头的类型（样板按这个归档）
     */
    public record Sample(
            int x,
            int z,
            int baseY,
            int minX,
            int minZ,
            int width,
            int depth,
            int height,
            int blocks,
            ColumnType sourceType) {
    }

    /**
     * 对称轴。
     *
     * @param alongX  true = 轴垂直于 X（左右镜像 X 坐标）；false = 垂直于 Z
     * @param plane   对称平面的坐标（可以是半整数，例如 -4.0）
     * @param paired  成对的柱头数
     * @param total   柱头总数
     */
    public record Symmetry(boolean alongX, double plane, int paired, int total) {
        public double score() {
            return total == 0 ? 0.0 : (double) paired / total;
        }
    }

    /** 梁方向位掩码。 */
    public static final int DIR_X_POS = 1;
    public static final int DIR_X_NEG = 1 << 1;
    public static final int DIR_Z_POS = 1 << 2;
    public static final int DIR_Z_NEG = 1 << 3;
}
