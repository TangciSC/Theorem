package com.morescript.misc.dougong;

import com.morescript.misc.dougong.ScanResult.Column;
import com.morescript.misc.dougong.ScanResult.ColumnType;
import com.morescript.misc.dougong.ScanResult.CornerKind;
import com.morescript.misc.dougong.ScanResult.Sample;
import com.morescript.misc.dougong.ScanResult.Symmetry;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 斗拱铺设的"结构识别器"（P1：只读）。
 *
 * <h2>为什么不用材质</h2>
 * <p>柱子和阑额可能是同一种方块，梁上还可能有彩画（多种方块拼贴）。
 * 所以本类<b>完全不看方块种类</b>，只看"实心 / 空气"这个二值场：
 * <ul>
 *   <li><b>柱</b>：竖向连续 ≥ {@code minColumnRun}，截面不超过 {@code maxColumnWidth}；</li>
 *   <li><b>阑额/枋</b>：在某一层水平连续 ≥ {@code beamMinRun}，但自身竖向很薄（不满足柱的条件）；</li>
 *   <li><b>柱头</b>：梁从柱头伸出去的方向决定类型（1 向=端柱，2 向相对=中柱，2 向相邻=转角…）。</li>
 * </ul>
 * 彩画只会换方块，不会改实心场，所以对彩画天然免疫。
 *
 * <h2>地面</h2>
 * <p>从选区最底层往上，找"整层实心占比 ≥ {@code groundPercent}"的最高一层。
 * 这一层以下视为地基/地面，以上才开始找柱。没有整层实心面时返回 {@code -1}，
 * 全部实心都参与识别。
 *
 * <h2>对称性</h2>
 * <p>柱距不假设等距（清官建等距、当心间加宽都行），只用"左右成对"来补漏与消误：
 * 镜像位置有弱结构证据（竖向 ≥2 格）就补一根柱；完全没有证据就只标记，不凭空造柱。
 *
 * <h2>样板</h2>
 * <p>柱顶上方 {@code sampleHeight} 格内、水平投影大于柱截面的一坨附加结构 = 斗拱样板。
 * 若该高度范围内出现"整层实心面"（屋面），则视为屋顶，不再往上找。
 */
public final class DougongScanner {

    /** 选区体素上限（超出直接拒绝，避免一次点击卡死客户端）。 */
    public static final long MAX_VOLUME = 16_000_000L;

    /** 样板搜索半径（水平）。 */
    private static final int SAMPLE_RADIUS = 3;

    private DougongScanner() {}

    /**
     * 扫描一次。
     *
     * @throws IllegalArgumentException 选区过大（message 是 i18n 键）
     */
    public static ScanResult scan(BlockSource src, Bounds b, ScanParams p) {
        long t0 = System.nanoTime();
        if (b.volume() > MAX_VOLUME) {
            throw new IllegalArgumentException("misc.dougong.err.too_large");
        }
        Grid g = Grid.read(src, b);
        List<String> warnings = new ArrayList<>();

        int groundY = findGround(g, b, p);
        if (groundY == b.minY() - 1) {
            warnings.add("misc.dougong.warn.no_ground");
        }

        // 先找梁层（只靠"水平长段"，不看柱顶）——柱顶会被斗拱污染，不能作为梁层依据。
        int beamLayerY = detectBeamLayer(g, b, p, groundY);
        // 再抽柱：柱高一律截到梁层为止，斗拱那一坨不算"柱子长得更高"。
        Map<Long, int[]> cand = collectColumnCells(g, b, p, groundY, beamLayerY);
        List<Column> columns = clusterColumns(b, p, cand, warnings);
        columns = classify(g, b, p, columns, beamLayerY, groundY);

        Symmetry symmetry = null;
        if (p.useSymmetry() && columns.size() >= 3) {
            symmetry = findSymmetry(columns, columnBox(columns, b));
            if (symmetry != null) {
                columns = applySymmetry(g, b, p, columns, symmetry, groundY);
            }
        }

        List<Sample> samples = findSamples(g, b, p, columns, beamLayerY);

        int beamTopY = findBeamTop(g, b, p, beamLayerY, columns);
        return new ScanResult(b, p, groundY, beamLayerY, beamTopY, symmetry,
                List.copyOf(columns), List.copyOf(samples), List.copyOf(warnings),
                System.nanoTime() - t0);
    }

    // ==================================================================
    // 实心场
    // ==================================================================

    private static final class Grid {
        final Bounds b;
        final boolean[] cells;

        private Grid(Bounds b) {
            this.b = b;
            this.cells = new boolean[(int) b.volume()];
        }

        static Grid read(BlockSource src, Bounds b) {
            Grid g = new Grid(b);
            for (int y = b.minY(); y <= b.maxY(); y++) {
                for (int z = b.minZ(); z <= b.maxZ(); z++) {
                    for (int x = b.minX(); x <= b.maxX(); x++) {
                        if (src.isSolid(x, y, z)) {
                            g.cells[g.index(x, y, z)] = true;
                        }
                    }
                }
            }
            return g;
        }

        int index(int x, int y, int z) {
            return ((y - b.minY()) * b.depth() + (z - b.minZ())) * b.width() + (x - b.minX());
        }

        boolean at(int x, int y, int z) {
            if (!b.contains(x, y, z)) return false;
            return cells[index(x, y, z)];
        }

        int countAt(int y) {
            int c = 0;
            for (int z = b.minZ(); z <= b.maxZ(); z++) {
                for (int x = b.minX(); x <= b.maxX(); x++) {
                    if (cells[index(x, y, z)]) c++;
                }
            }
            return c;
        }
    }

    // ==================================================================
    // 地面 / 柱候选
    // ==================================================================

    private static int findGround(Grid g, Bounds b, ScanParams p) {
        // 只统计"有方块的列"：选区里混进未生成区块时，整层实心占比会被稀释，
        // 导致地面层判定失败（表现为"地面层：无"、随后梁层被地形误判、柱头 0 根）。
        int w = b.width();
        int d = b.depth();
        boolean[] loaded = new boolean[w * d];
        int loadedCount = 0;
        for (int z = b.minZ(); z <= b.maxZ(); z++) {
            for (int x = b.minX(); x <= b.maxX(); x++) {
                for (int y = b.minY(); y <= b.maxY(); y++) {
                    if (g.at(x, y, z)) {
                        loaded[(z - b.minZ()) * w + (x - b.minX())] = true;
                        loadedCount++;
                        break;
                    }
                }
            }
        }
        if (loadedCount == 0) return b.minY() - 1;
        int need = (int) Math.ceil(p.groundFraction() * loadedCount);
        int groundY = b.minY() - 1;
        for (int y = b.minY(); y <= b.maxY(); y++) {
            int c = 0;
            for (int z = b.minZ(); z <= b.maxZ(); z++) {
                for (int x = b.minX(); x <= b.maxX(); x++) {
                    if (loaded[(z - b.minZ()) * w + (x - b.minX())] && g.at(x, y, z)) c++;
                }
            }
            if (c >= need) {
                groundY = y;
            } else {
                break; // 第一个不满的层就是地面之上
            }
        }
        return groundY;
    }

    /**
     * 每个 (x,z) 取"柱高"。
     *
     * <p><b>关键：柱高必须截到梁层为止。</b>斗拱/普拍枋压在柱头上，
     * 如果按"最高的一段竖向实心"算，柱子会被一路算到斗拱顶 ——
     * 柱顶 Y 变成斗拱顶，随后再往上找样板自然一个都找不到（P1 第一版的 bug）。
     * 有梁层时从梁层往下数；没有梁层（裸柱）才退回"最高一段"。
     *
     * @return 位置键 → {top, len}
     */
    private static Map<Long, int[]> collectColumnCells(Grid g, Bounds b, ScanParams p,
                                                       int groundY, int beamY) {
        Map<Long, int[]> out = new HashMap<>();
        for (int z = b.minZ(); z <= b.maxZ(); z++) {
            for (int x = b.minX(); x <= b.maxX(); x++) {
                int top;
                int len;
                if (beamY != Integer.MIN_VALUE && g.at(x, beamY, z)) {
                    int y = beamY;
                    while (y > groundY && g.at(x, y, z)) {
                        y--;
                    }
                    top = beamY;
                    len = beamY - y;
                } else {
                    int bestLen = 0;
                    int bestTop = -1;
                    int y = groundY + 1;
                    while (y <= b.maxY()) {
                        if (g.at(x, y, z)) {
                            int start = y;
                            while (y <= b.maxY() && g.at(x, y, z)) {
                                y++;
                            }
                            int run = y - start;
                            if (run > bestLen) {
                                bestLen = run;
                                bestTop = y - 1;
                            }
                        } else {
                            y++;
                        }
                    }
                    top = bestTop;
                    len = bestLen;
                }
                if (len >= p.minColumnRun()) {
                    out.put(key(x, z), new int[]{top, len});
                }
            }
        }
        return out;
    }

    /** 把相邻候选格并成一簇；截面够小、且不是空心的才算柱。 */
    private static List<Column> clusterColumns(Bounds b, ScanParams p, Map<Long, int[]> cand,
                                               List<String> warnings) {
        Set<Long> remaining = new HashSet<>(cand.keySet());
        List<Column> columns = new ArrayList<>();
        boolean warnedLarge = false;

        while (!remaining.isEmpty()) {
            long seed = remaining.iterator().next();
            remaining.remove(seed);
            ArrayDeque<Long> queue = new ArrayDeque<>();
            queue.add(seed);
            int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
            int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
            int topY = Integer.MIN_VALUE, runLen = 0;
            int members = 0;

            while (!queue.isEmpty()) {
                long cur = queue.poll();
                int[] info = cand.get(cur);
                if (info == null) continue;
                members++;
                int x = unpackX(cur);
                int z = unpackZ(cur);
                minX = Math.min(minX, x);
                maxX = Math.max(maxX, x);
                minZ = Math.min(minZ, z);
                maxZ = Math.max(maxZ, z);
                topY = Math.max(topY, info[0]);
                runLen = Math.max(runLen, info[1]);

                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dz == 0) continue;
                        long k = key(x + dx, z + dz);
                        if (remaining.remove(k)) {
                            queue.add(k);
                        }
                    }
                }
            }

            int cw = maxX - minX + 1;
            int cd = maxZ - minZ + 1;
            if (cw > p.maxColumnWidth() || cd > p.maxColumnWidth()) {
                // 截面过大：墙、台基、连片装饰。不算柱。
                if (!warnedLarge) {
                    warnings.add("misc.dougong.warn.large_cluster");
                    warnedLarge = true;
                }
                continue;
            }
            // 空心环（楼梯围一圈的装饰）不算柱
            if (members * 2 < cw * cd) {
                continue;
            }
            int cx = Math.floorDiv(minX + maxX, 2);
            int cz = Math.floorDiv(minZ + maxZ, 2);
            columns.add(new Column(cx, cz, topY, runLen, cw, cd,
                    ColumnType.SINGLE, 0, CornerKind.UNKNOWN, List.of()));
        }
        return columns;
    }

    // ==================================================================
    // 梁层 / 类型
    // ==================================================================

    /**
     * 找梁层：地面之上、"横向长段最多"的一层。
     *
     * <p>整层实心（占比 ≥60%）的层直接跳过 —— 那是楼板或屋面，不是梁层。
     * 这里<b>不看柱顶</b>：柱顶会被斗拱污染（见 {@link #collectColumnCells}）。
     */
    private static int detectBeamLayer(Grid g, Bounds b, ScanParams p, int groundY) {
        int area = b.width() * b.depth();
        int dense = (int) Math.ceil(0.60 * area);
        int bestY = Integer.MIN_VALUE;
        int bestScore = -1;
        for (int y = groundY + 1; y <= b.maxY(); y++) {
            if (g.countAt(y) >= dense) {
                continue; // 楼板 / 屋面
            }
            int score = beamScore(g, b, y, p.beamMinRun());
            if (score > bestScore) {
                bestScore = score;
                bestY = y;
            }
        }
        return bestScore >= p.beamMinRun() ? bestY : Integer.MIN_VALUE;
    }

    /**
     * 梁顶：从梁层往上，连续"仍有整圈梁"的最高层。
     *
     * <p>斗拱一定压在梁顶之上。多层梁（例如楼梯一层 + 台阶一层）时，
     * 只取最上面那一层作基准，否则梁的顶面会被当成斗拱的一部分。
     */
    private static int findBeamTop(Grid g, Bounds b, ScanParams p, int beamLayerY, List<Column> columns) {
        if (beamLayerY == Integer.MIN_VALUE) return Integer.MIN_VALUE;
        // 判据：相邻两根柱子**中点**那一格是否实心。
        // 圈梁会在每一跨的中间都铺满（中点实心）；斗拱只长在柱子附近，跨中必然是空的。
        // 这样能把"多层圈梁"和"斗拱的长栱"区分开 —— 后者虽然也可能很长，但不过跨中。
        List<int[]> mids = new ArrayList<>();
        for (Column c : columns) {
            Column east = nearest(columns, c, 1, 0);
            if (east != null) addMid(mids, c.x(), c.z(), east.x(), east.z());
            Column south = nearest(columns, c, 0, 1);
            if (south != null) addMid(mids, c.x(), c.z(), south.x(), south.z());
        }
        if (mids.isEmpty()) return beamLayerY;
        int need = Math.max(1, (int) Math.ceil(0.7 * mids.size()));
        int top = beamLayerY;
        for (int y = beamLayerY + 1; y <= b.maxY(); y++) {
            int solid = 0;
            for (int[] m : mids) {
                if (g.at(m[0], y, m[1])) solid++;
            }
            if (solid >= need) {
                top = y;
            } else {
                break;
            }
        }
        return top;
    }

    private static void addMid(List<int[]> out, int x1, int z1, int x2, int z2) {
        if ((x1 + x2) % 2 != 0 || (z1 + z2) % 2 != 0) return;
        out.add(new int[]{Math.floorDiv(x1 + x2, 2), Math.floorDiv(z1 + z2, 2)});
    }

    /** 同一条柱线上、朝给定方向最近的一根柱。 */
    private static Column nearest(List<Column> columns, Column c, int dx, int dz) {
        Column best = null;
        int bestD = Integer.MAX_VALUE;
        for (Column o : columns) {
            if (o == c) continue;
            int ox = o.x() - c.x();
            int oz = o.z() - c.z();
            if (dx != 0 && (oz != 0 || ox * dx <= 0)) continue;
            if (dz != 0 && (ox != 0 || oz * dz <= 0)) continue;
            int d = Math.abs(ox) + Math.abs(oz);
            if (d < bestD) {
                bestD = d;
                best = o;
            }
        }
        return best;
    }

    /** 取样半径：半个开间（最近邻柱距的一半），夹在 2~6 之间。 */
    private static int sampleRadius(List<Column> columns) {
        int min = Integer.MAX_VALUE;
        for (int i = 0; i < columns.size(); i++) {
            for (int j = i + 1; j < columns.size(); j++) {
                Column a = columns.get(i);
                Column c = columns.get(j);
                int d = Math.abs(a.x() - c.x()) + Math.abs(a.z() - c.z());
                if (d > 0) min = Math.min(min, d);
            }
        }
        if (min == Integer.MAX_VALUE) return 3;
        return Math.max(2, Math.min(6, min / 2));
    }

    /** 该层"属于长度 ≥ minRun 的横向长段"的格子数（X、Z 两向分别累加）。 */
    private static int beamScore(Grid g, Bounds b, int y, int minRun) {
        int score = 0;
        for (int z = b.minZ(); z <= b.maxZ(); z++) {
            int run = 0;
            for (int x = b.minX(); x <= b.maxX() + 1; x++) {
                if (g.at(x, y, z)) {
                    run++;
                } else {
                    if (run >= minRun) score += run;
                    run = 0;
                }
            }
        }
        for (int x = b.minX(); x <= b.maxX(); x++) {
            int run = 0;
            for (int z = b.minZ(); z <= b.maxZ() + 1; z++) {
                if (g.at(x, y, z)) {
                    run++;
                } else {
                    if (run >= minRun) score += run;
                    run = 0;
                }
            }
        }
        return score;
    }

    /** 按梁的方向给柱头定类型，并尝试判断转角的凹凸。 */
    private static List<Column> classify(Grid g, Bounds b, ScanParams p, List<Column> columns,
                                         int beamLayerY, int groundY) {
        if (beamLayerY == Integer.MIN_VALUE) return columns;
        List<Column> out = new ArrayList<>(columns.size());
        for (Column c : columns) {
            int halfW = c.width() / 2;
            int halfD = c.depth() / 2;
            int mask = 0;
            if (beamLen(g, c.x() + halfW + 1, beamLayerY, c.z(), 1, 0, p.beamMinRun())) {
                mask |= ScanResult.DIR_X_POS;
            }
            if (beamLen(g, c.x() - halfW - 1, beamLayerY, c.z(), -1, 0, p.beamMinRun())) {
                mask |= ScanResult.DIR_X_NEG;
            }
            if (beamLen(g, c.x(), beamLayerY, c.z() + halfD + 1, 0, 1, p.beamMinRun())) {
                mask |= ScanResult.DIR_Z_POS;
            }
            if (beamLen(g, c.x(), beamLayerY, c.z() - halfD - 1, 0, -1, p.beamMinRun())) {
                mask |= ScanResult.DIR_Z_NEG;
            }

            ColumnType type = typeOf(mask);
            CornerKind corner = type == ColumnType.CORNER
                    ? cornerKind(g, c, mask, groundY, beamLayerY)
                    : CornerKind.UNKNOWN;
            out.add(new Column(c.x(), c.z(), c.topY(), c.runLength(), c.width(), c.depth(),
                    type, mask, corner, c.flags()));
        }
        return out;
    }

    private static boolean beamLen(Grid g, int x, int y, int z, int dx, int dz, int need) {
        int run = 0;
        int cx = x;
        int cz = z;
        while (run < need && g.at(cx, y, cz)) {
            run++;
            cx += dx;
            cz += dz;
        }
        return run >= need;
    }

    private static ColumnType typeOf(int mask) {
        int n = Integer.bitCount(mask);
        return switch (n) {
            case 0 -> ColumnType.SINGLE;
            case 1 -> ColumnType.END;
            case 2 -> isOpposite(mask) ? ColumnType.MID : ColumnType.CORNER;
            case 3 -> ColumnType.TEE;
            default -> ColumnType.CROSS;
        };
    }

    private static boolean isOpposite(int mask) {
        boolean xBoth = (mask & ScanResult.DIR_X_POS) != 0 && (mask & ScanResult.DIR_X_NEG) != 0;
        boolean zBoth = (mask & ScanResult.DIR_Z_POS) != 0 && (mask & ScanResult.DIR_Z_NEG) != 0;
        return xBoth || zBoth;
    }

    /**
     * 转角凹凸：看"两条梁之间的对角象限"和"梁外侧两个象限"谁有实体。
     * <ul>
     *   <li>对角是实体、两侧是空 → 阳角（建筑在角的内侧）；</li>
     *   <li>两侧有实体、对角是空 → 阴角（凹口）。</li>
     * </ul>
     * 采样高度取柱脚往上 2 格左右（墙所在的高度），不是柱顶 —— 柱顶周围全是梁，看不出凹凸。
     */
    private static CornerKind cornerKind(Grid g, Column c, int mask, int groundY, int beamLayerY) {
        int d1x = (mask & ScanResult.DIR_X_POS) != 0 ? 1 : -1;
        int d2z = (mask & ScanResult.DIR_Z_POS) != 0 ? 1 : -1;

        int probeY = Math.min(groundY + 2, beamLayerY - 1);
        boolean opposite = solidNear(g, c.x() - d1x * 2, probeY, c.z() - d2z * 2, 1);
        boolean sideA = solidNear(g, c.x() + d1x * 2, probeY, c.z() - d2z * 2, 1);
        boolean sideB = solidNear(g, c.x() - d1x * 2, probeY, c.z() + d2z * 2, 1);

        if (opposite && !sideA && !sideB) return CornerKind.CONVEX;
        if (!opposite && (sideA || sideB)) return CornerKind.CONCAVE;
        return CornerKind.UNKNOWN;
    }

    /** 以 (x,y,z) 为心、半径 r 的立方体（上下各 1 层）内是否有实心。 */
    private static boolean solidNear(Grid g, int x, int y, int z, int r) {
        for (int dy = -1; dy <= 1; dy++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dx = -r; dx <= r; dx++) {
                    if (g.at(x + dx, y + dy, z + dz)) return true;
                }
            }
        }
        return false;
    }

    // ==================================================================
    // 对称性
    // ==================================================================

    /** 柱网包围盒：对称轴只在柱网上找，避免选区的空地影响判断。 */
    private static Bounds columnBox(List<Column> columns, Bounds fallback) {
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        for (Column c : columns) {
            minX = Math.min(minX, c.x());
            maxX = Math.max(maxX, c.x());
            minZ = Math.min(minZ, c.z());
            maxZ = Math.max(maxZ, c.z());
        }
        if (minX == Integer.MAX_VALUE) return fallback;
        return new Bounds(minX, fallback.minY(), minZ, maxX, fallback.maxY(), maxZ);
    }

    private static Symmetry findSymmetry(List<Column> columns, Bounds b) {
        Symmetry best = searchAxis(columns, b, true);
        Symmetry other = searchAxis(columns, b, false);
        if (best == null) return other;
        if (other == null) return best;
        return other.score() > best.score() ? other : best;
    }

    /** 沿一个轴搜"成对率最高"的镜像平面；平面坐标允许半整数。 */
    private static Symmetry searchAxis(List<Column> columns, Bounds b, boolean alongX) {
        int min = alongX ? b.minX() : b.minZ();
        int max = alongX ? b.maxX() : b.maxZ();
        Set<Long> keys = new HashSet<>();
        for (Column c : columns) {
            keys.add(key(c.x(), c.z()));
        }
        Symmetry best = null;
        for (int plane2 = min * 2; plane2 <= max * 2; plane2++) {
            int paired = 0;
            for (Column c : columns) {
                int v = alongX ? c.x() : c.z();
                int other = alongX ? c.z() : c.x();
                int mv = plane2 - v;
                long k = alongX ? key(mv, other) : key(other, mv);
                if (keys.contains(k)) paired++;
            }
            double score = (double) paired / columns.size();
            if (paired < 3 || score < 0.75) continue;
            Symmetry s = new Symmetry(alongX, plane2 / 2.0, paired, columns.size());
            if (best == null || s.score() > best.score()) best = s;
        }
        return best;
    }

    /**
     * 对称补漏：
     * <ul>
     *   <li>镜像位置有"弱证据"（竖向 ≥ {@code minColumnRun/2}，至少 2 格）但没被识别成柱 → 补一根；</li>
     *   <li>完全没有结构证据 → 只给原柱加"无对称对应"标记，不凭空造柱。</li>
     * </ul>
     */
    private static List<Column> applySymmetry(Grid g, Bounds b, ScanParams p, List<Column> columns,
                                              Symmetry s, int groundY) {
        List<Column> out = new ArrayList<>(columns.size());
        int plane2 = (int) Math.round(s.plane() * 2);
        for (Column c : columns) {
            int v = s.alongX() ? c.x() : c.z();
            int mv = plane2 - v;
            int mx = s.alongX() ? mv : c.x();
            int mz = s.alongX() ? c.z() : mv;
            boolean partner = false;
            for (Column o : columns) {
                if (o != c && o.x() == mx && o.z() == mz) {
                    partner = true;
                    break;
                }
            }
            if (partner) {
                out.add(c);
                continue;
            }
            int run = verticalRun(g, b, mx, mz, groundY);
            if (run >= Math.max(2, p.minColumnRun() / 2)) {
                int mask = mirrorMask(c.beamMask(), s.alongX());
                List<String> flags = new ArrayList<>(c.flags());
                flags.add("misc.dougong.flag.mirror_repaired");
                out.add(new Column(mx, mz, c.topY(), run, c.width(), c.depth(),
                        typeOf(mask), mask, c.cornerKind(), List.copyOf(flags)));
            } else {
                List<String> flags = new ArrayList<>(c.flags());
                flags.add("misc.dougong.flag.no_mirror");
                out.add(new Column(c.x(), c.z(), c.topY(), c.runLength(), c.width(), c.depth(),
                        c.type(), c.beamMask(), c.cornerKind(), List.copyOf(flags)));
            }
        }
        return out;
    }

    private static int mirrorMask(int mask, boolean alongX) {
        int m = mask & ~(ScanResult.DIR_X_POS | ScanResult.DIR_X_NEG | ScanResult.DIR_Z_POS | ScanResult.DIR_Z_NEG);
        if (alongX) {
            if ((mask & ScanResult.DIR_X_POS) != 0) m |= ScanResult.DIR_X_NEG;
            if ((mask & ScanResult.DIR_X_NEG) != 0) m |= ScanResult.DIR_X_POS;
            m |= mask & (ScanResult.DIR_Z_POS | ScanResult.DIR_Z_NEG);
        } else {
            if ((mask & ScanResult.DIR_Z_POS) != 0) m |= ScanResult.DIR_Z_NEG;
            if ((mask & ScanResult.DIR_Z_NEG) != 0) m |= ScanResult.DIR_Z_POS;
            m |= mask & (ScanResult.DIR_X_POS | ScanResult.DIR_X_NEG);
        }
        return m;
    }

    private static int verticalRun(Grid g, Bounds b, int x, int z, int groundY) {
        int best = 0;
        int y = groundY + 1;
        while (y <= b.maxY()) {
            if (g.at(x, y, z)) {
                int start = y;
                while (y <= b.maxY() && g.at(x, y, z)) y++;
                best = Math.max(best, y - start);
            } else {
                y++;
            }
        }
        return best;
    }

    // ==================================================================
    // 样板
    // ==================================================================

    private static List<Sample> findSamples(Grid g, Bounds b, ScanParams p, List<Column> columns, int beamLayerY) {
        List<Sample> out = new ArrayList<>();
        if (columns.isEmpty()) return out;

        int beamTop = findBeamTop(g, b, p, beamLayerY, columns);
        int radius = sampleRadius(columns);
        int area = b.width() * b.depth();
        int roofNeed = (int) Math.ceil(0.60 * area);
        int roofY = b.maxY() + 1;
        int fromY = beamLayerY == Integer.MIN_VALUE ? b.minY() : Math.max(b.minY(), beamLayerY + 1);
        for (int y = Math.max(fromY, beamTop + 1); y <= b.maxY(); y++) {
            if (g.countAt(y) >= roofNeed) {
                roofY = y;
                break;
            }
        }

        for (Column c : columns) {
            // 斗拱从"梁顶之上"开始找，而不是从柱顶往上 —— 柱顶被截到梁层，
            // 梁的顶面本身会落在柱顶之上，直接取样会把圈梁当成斗拱。
            int startY = Math.max(c.topY() + 1, beamTop + 1);
            int top = Math.min(beamTop + p.sampleHeight(), roofY - 1);
            if (top < startY) continue;

            // 不再用固定半径硬切，而是沿两条轴找"重复切片"的边界：
            // 相邻两片完全一样 = 等截面段（梁/连接件），从那里往回切。
            int[] xr = unitExtent(g, b, c, beamTop, startY, top, radius, true, columns);
            int[] zr = unitExtent(g, b, c, beamTop, startY, top, radius, false, columns);
            Sample s = sampleAround(g, c, startY, top, xr[0], xr[1], zr[0], zr[1]);
            if (s != null && !duplicate(out, s)) {
                out.add(s);
            }
        }
        return out;
    }

    /**
     * 沿一条轴找"斗拱单元"的范围。
     *
     * <p>判据来自重复性：从柱心往外走，逐片比较切片签名；
     * <b>相邻两片完全相同</b>说明进入了等截面段（横梁 / 连接件 / 空段），
     * 单元边界就停在重复开始前的那一片。这样即使有人习惯把连接件往斗拱里多搭两格，
     * 只要那部分仍然是等截面，也会被正确地排除在样板之外。
     *
     * @param alongX true 沿 X 走，false 沿 Z 走
     * @return {min, max}
     */
    private static int[] unitExtent(Grid g, Bounds b, Column c, int beamTop, int y0, int y1,
                                    int maxRange, boolean alongX, List<Column> columns) {
        int center = alongX ? c.x() : c.z();
        int min = center;
        int max = center;
        for (int dir = -1; dir <= 1; dir += 2) {
            Column nb = neighbor(columns, c, alongX, dir);
            int boundary;
            if (nb != null) {
                // 有邻居柱：取两柱中点对分。
                // 为什么不是切在"重复切片"处：斗拱自己最外缘的构件往往也是等截面的，
                // 按重复切会把它们当成连接件丢掉；而连接件又是相邻两套斗拱共用的，
                // 各取一半，铺到每个柱头时两半正好拼成完整的一根 —— 连接件也就跟着复制过去了。
                int nbPos = alongX ? nb.x() : nb.z();
                boundary = Math.floorDiv(center + nbPos, 2);
                if (Math.abs(boundary - center) < 2) {
                    boundary = center + dir * 2;
                }
            } else {
                // 边缘柱：没有邻居，一直走到"连续空片"为止，避免把出挑丢掉。
                int last = center;
                for (int d = 1; d <= maxRange; d++) {
                    int t = center + dir * d;
                    if (sliceHasBlocks(g, c, y0, y1, t, maxRange, alongX)) {
                        last = t;
                    } else if (Math.abs(t - last) >= 2 && t != center + dir) {
                        break;
                    }
                }
                boundary = last == center ? center + dir * 1 : last;
            }
            if (dir < 0) {
                min = Math.min(min, boundary);
            } else {
                max = Math.max(max, boundary);
            }
        }
        return new int[]{min, max};
    }

    /** 某一片里（梁顶之上、给范围内）有没有方块。 */
    private static boolean sliceHasBlocks(Grid g, Column c, int y0, int y1, int t, int range, boolean alongX) {
        int other = alongX ? c.z() : c.x();
        for (int u = other - range; u <= other + range; u++) {
            for (int y = y0; y <= y1; y++) {
                int x = alongX ? t : u;
                int z = alongX ? u : t;
                if (g.at(x, y, z)) return true;
            }
        }
        return false;
    }

    /** 同一条柱线上、朝给定轴方向最近的柱。 */
    private static Column neighbor(List<Column> columns, Column c, boolean alongX, int dir) {
        Column best = null;
        int bestD = Integer.MAX_VALUE;
        for (Column o : columns) {
            if (o == c) continue;
            int d;
            if (alongX) {
                if (o.z() != c.z()) continue;
                d = (o.x() - c.x()) * dir;
            } else {
                if (o.x() != c.x()) continue;
                d = (o.z() - c.z()) * dir;
            }
            if (d > 0 && d < bestD) {
                bestD = d;
                best = o;
            }
        }
        return best;
    }

    /** 某一片（垂直于给定轴）的签名：只看"梁顶之上"的格子位置。 */
    private static long sliceSignal(Grid g, Column c, int beamTop, int y0, int y1,
                                    int t, int range, boolean alongX) {
        long h = 1125899906842597L;
        int other = alongX ? c.z() : c.x();
        for (int u = other - range; u <= other + range; u++) {
            for (int y = y0; y <= y1; y++) {
                int x = alongX ? t : u;
                int z = alongX ? u : t;
                if (!g.at(x, y, z)) continue;
                h = h * 1099511628211L ^ ((long) (u + 64) << 8) ^ y;
            }
        }
        return h;
    }

    /** 在柱顶上方一个盒子里找连通簇，取最大的一坨；比柱截面大才算样板。 */
    private static Sample sampleAround(Grid g, Column c, int y0, int y1,
                                       int x0, int x1, int z0, int z1) {
        int sy = y1 - y0 + 1;
        int sx = x1 - x0 + 1;
        int sz = z1 - z0 + 1;
        if (sy <= 0 || sx <= 0 || sz <= 0) return null;

        boolean[] box = new boolean[sx * sy * sz];
        int count = 0;
        for (int yi = 0; yi < sy; yi++) {
            for (int zi = 0; zi < sz; zi++) {
                for (int xi = 0; xi < sx; xi++) {
                    if (g.at(x0 + xi, y0 + yi, z0 + zi)) {
                        box[(yi * sz + zi) * sx + xi] = true;
                        count++;
                    }
                }
            }
        }
        if (count == 0) return null;

        boolean[] seen = new boolean[box.length];
        int[] best = new int[]{-1, 0}; // {体积, 起始索引}
        int[] queue = new int[box.length];
        int[] sizes = new int[box.length];
        int comps = 0;
        int[] starts = new int[box.length];
        for (int i = 0; i < box.length; i++) {
            if (!box[i] || seen[i]) continue;
            int head = 0, tail = 0;
            queue[tail++] = i;
            seen[i] = true;
            int size = 0;
            while (head < tail) {
                int cur = queue[head++];
                size++;
                int xi = cur % sx;
                int zi = (cur / sx) % sz;
                int yi = cur / (sx * sz);
                if (xi > 0) tail = push(cur - 1, queue, tail, seen, box);
                if (xi < sx - 1) tail = push(cur + 1, queue, tail, seen, box);
                if (zi > 0) tail = push(cur - sx, queue, tail, seen, box);
                if (zi < sz - 1) tail = push(cur + sx, queue, tail, seen, box);
                if (yi > 0) tail = push(cur - sx * sz, queue, tail, seen, box);
                if (yi < sy - 1) tail = push(cur + sx * sz, queue, tail, seen, box);
            }
            sizes[comps] = size;
            starts[comps] = i;
            if (size > best[1]) {
                best[0] = comps;
                best[1] = size;
            }
            comps++;
        }
        if (best[0] < 0) return null;

        // 重新走一遍最大连通块，算包围盒
        java.util.Arrays.fill(seen, false);
        int head = 0, tail = 0;
        int start = starts[best[0]];
        queue[tail++] = start;
        seen[start] = true;
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        while (head < tail) {
            int cur = queue[head++];
            int xi = cur % sx;
            int zi = (cur / sx) % sz;
            int yi = cur / (sx * sz);
            minX = Math.min(minX, x0 + xi);
            maxX = Math.max(maxX, x0 + xi);
            minY = Math.min(minY, y0 + yi);
            maxY = Math.max(maxY, y0 + yi);
            minZ = Math.min(minZ, z0 + zi);
            maxZ = Math.max(maxZ, z0 + zi);
            if (xi > 0) tail = push(cur - 1, queue, tail, seen, box);
            if (xi < sx - 1) tail = push(cur + 1, queue, tail, seen, box);
            if (zi > 0) tail = push(cur - sx, queue, tail, seen, box);
            if (zi < sz - 1) tail = push(cur + sx, queue, tail, seen, box);
            if (yi > 0) tail = push(cur - sx * sz, queue, tail, seen, box);
            if (yi < sy - 1) tail = push(cur + sx * sz, queue, tail, seen, box);
        }

        int sw = maxX - minX + 1;
        int sd = maxZ - minZ + 1;
        if (sw <= c.width() && sd <= c.depth()) return null; // 比柱子还窄，不是斗拱
        // 锚点用柱心（不是包围盒中心）：斗拱往往不对称，用包围盒中心会在铺设时整体偏移。
        return new Sample(c.x(), c.z(), minY, minX, minZ, sw, sd, maxY - minY + 1, best[1], c.type());
    }

    private static int push(int idx, int[] queue, int tail, boolean[] seen, boolean[] box) {
        if (box[idx] && !seen[idx]) {
            seen[idx] = true;
            queue[tail++] = idx;
        }
        return tail;
    }

    private static boolean duplicate(List<Sample> samples, Sample s) {
        for (Sample o : samples) {
            if (Math.abs(o.x() - s.x()) <= 1 && Math.abs(o.z() - s.z()) <= 1
                    && Math.abs(o.baseY() - s.baseY()) <= 1) {
                return true;
            }
        }
        return false;
    }

    // ==================================================================
    // 位置编码
    // ==================================================================

    private static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xFFFFFFFFL);
    }

    private static int unpackX(long key) {
        return (int) (key >> 32);
    }

    private static int unpackZ(long key) {
        return (int) key;
    }
}
