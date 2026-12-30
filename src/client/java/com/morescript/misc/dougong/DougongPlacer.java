package com.morescript.misc.dougong;

import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.utils.RegionHelper;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 把样板斗拱变换后复制到同类柱头上。
 *
 * <h2>两种样板来源</h2>
 * <ul>
 *   <li><b>显式样板（推荐，复杂结构必须用）</b>：用户用 Axiom 选区框住**一个完整的斗拱单元**，
 *       点「采集样板」。工具以"离选区中心最近的柱头"为锚点，把选区里的方块记成相对锚点的偏移。
 *       互连斗拱、多层叠涩、带横梁的单元都能按用户框的范围原样复制。</li>
 *   <li><b>自动样板</b>：没采集时退回"柱顶上方一坨连通块"的老办法，只适合孤立的简单斗拱。</li>
 * </ul>
 *
 * <h2>变换</h2>
 * <p>按"朝外"方向对齐：柱头从建筑包围盒中心算出的朝外方向（转角柱是两个方向的 L）。
 * 找一个正方形对称变换（旋转 × 镜像）把样板锚点柱头的朝外方向搬到目标柱头上；
 * 方块状态用 {@link BlockState#mirror(Mirror)} / {@link BlockState#rotate(Rotation)} 同步变换。
 *
 * <h2>写入规则</h2>
 * <ul>
 *   <li>只写**空气格**：已有方块（横梁、阑额、已铺的斗拱）一律不动；</li>
 *   <li>足迹范围内只要有一格实心就认为该柱头已铺过，整根跳过；</li>
 *   <li>按柱头类型取样板，某类型没有样板就跳过；</li>
 *   <li>整批合成一个 {@link ChunkedBlockRegion}，一次提交 → Ctrl+Z 一步撤销。</li>
 * </ul>
 */
public final class DougongPlacer {

    /** 一次铺设计划。 */
    public record Plan(List<Stamp> stamps, int skippedNoSample, int skippedOccupied, int totalBlocks) {
        public boolean isEmpty() {
            return stamps.isEmpty();
        }
    }

    /**
     * 一个待铺的柱头。
     *
     * @param mirror   0=无, 1=左右镜像, 2=前后镜像
     * @param quarters 镜像之后的 90° 旋转次数（顺时针）
     */
    public record Stamp(ScanResult.Column column, Proto proto, int mirror, int quarters,
                        int baseY, int blocks) {
    }

    /**
     * 一个样板单元（显式采集或自动识别）。
     *
     * @param anchorX     锚点柱心 X（方块偏移相对它）
     * @param anchorZ     锚点柱心 Z
     * @param baseY       偏移基准 Y（锚点柱顶 + 1）
     * @param box         采样包围盒（世界坐标）
     * @param sourceType  该样板适用的柱头类型
     */
    public record Proto(int anchorX, int anchorZ, int baseY, Bounds box, ScanResult.ColumnType sourceType) {
    }

    private DougongPlacer() {}

    /**
     * 计算铺设计划（只读，不动世界）。
     *
     * @param captures      显式样板（按柱头类型）；没有时退回自动样板
     * @param extraQuarters 手动额外旋转（0~3）
     */
    public static Plan plan(Level level, ScanResult result, int extraQuarters,
                            Map<ScanResult.ColumnType, Proto> captures) {
        List<Stamp> stamps = new ArrayList<>();
        int noSample = 0;
        int occupied = 0;
        int total = 0;
        // 建筑平面中心只由柱网决定 —— 用选区包围盒算会把"多框进去的地面"算成建筑的一部分，
        // 中心一偏，朝外方向就全错，旋转也跟着错（哪怕只多加了一点地面）。
        Bounds planBox = planBox(result);

        for (ScanResult.Column col : result.columns()) {
            boolean explicit = captures != null && captures.containsKey(col.type());
            Proto proto = protoFor(result, col, captures);
            if (proto == null) {
                noSample++;
                continue;
            }
            ScanResult.Column anchor = anchorOf(result, proto);
            if (anchor == null) {
                noSample++;
                continue;
            }
            int baseY = targetBaseY(result, col);
            // 显式样板通常把横梁一起框了进去；横梁在目标柱头上本来就存在，
            // 用"足迹里有一格实心"判已铺会把所有柱头都误判成已铺。显式模式下不预判，
            // 直接靠"只写空气格"保证幂等（重复点铺设也不会叠出第二层）。
            if (!explicit && occupied(level, col, proto, baseY)) {
                occupied++;
                continue;
            }
            int[] transform = transformFor(planBox, anchor, col);
            int mirror = transform[0];
            int quarters = (transform[1] + extraQuarters) & 3;
            int n = countWritable(level, col, proto, baseY, mirror, quarters);
            if (n == 0) {
                occupied++;
                continue;
            }
            stamps.add(new Stamp(col, proto, mirror, quarters, baseY, n));
            total += n;
        }
        return new Plan(List.copyOf(stamps), noSample, occupied, total);
    }

    /**
     * 执行计划：写进一个区域并提交历史。
     *
     * @return 实际写入的方块数
     */
    public static int apply(Level level, Plan plan, String historyTitle) {
        ChunkedBlockRegion region = new ChunkedBlockRegion();
        for (Stamp stamp : plan.stamps()) {
            ScanResult.Column col = stamp.column();
            Proto proto = stamp.proto();
            int baseY = stamp.baseY();

            forEachProtoBlock(level, proto, stamp.mirror(), stamp.quarters(), (dx, dy, dz, state) -> {
                BlockPos target = new BlockPos(col.x() + dx, baseY + dy, col.z() + dz);
                if (level.getBlockState(target).isAir()) {
                    region.addBlock(target.getX(), target.getY(), target.getZ(), state);
                }
            });
        }
        if (region.isEmpty()) return 0;
        RegionHelper.pushBlockRegionChange(region, historyTitle);
        return region.count();
    }

    /**
     * 把当前选区采集成"显式样板"。
     *
     * @param baseY      目标基准 Y（= 梁顶 + 1），铺设时斗拱的第一个方块就落在这里
     * @param anchorType 该样板适用的柱头类型（通常取锚点柱头的类型）
     */
    public static Proto capture(Level level, Bounds box, ScanResult.Column anchorColumn,
                                int baseY, ScanResult.ColumnType anchorType) {
        return new Proto(anchorColumn.x(), anchorColumn.z(), baseY, box, anchorType);
    }

    /**
     * 铺设基准 Y：<b>梁顶 + 1</b>，不是柱顶 + 1。
     *
     * <p>柱顶被截到梁层（可能出现多层圈梁），而斗拱是从梁顶之上开始长；
     * 用柱顶 + 1 会整体错一格，错位后的方块正好落在已有圈梁上，被"只写空气"全部跳过 ——
     * 表现就是"点了铺设却没反应"。
     */
    private static int targetBaseY(ScanResult result, ScanResult.Column col) {
        int top = result.beamTopY();
        if (top != Integer.MIN_VALUE) return top + 1;
        return col.topY() + 1;
    }


    // ==================================================================
    // 样板选择
    // ==================================================================

    private static Proto protoFor(ScanResult result, ScanResult.Column col,
                                  Map<ScanResult.ColumnType, Proto> captures) {
        if (captures != null) {
            Proto p = captures.get(col.type());
            if (p != null) return p;
        }
        ScanResult.Sample s = sampleFor(result, col);
        if (s == null) return null;
        Bounds box = new Bounds(s.minX(), s.baseY(), s.minZ(),
                s.minX() + s.width() - 1, s.baseY() + s.height() - 1, s.minZ() + s.depth() - 1);
        return new Proto(s.x(), s.z(), s.baseY(), box, s.sourceType());
    }

    /** 同类样板：类型完全一致才用。 */
    private static ScanResult.Sample sampleFor(ScanResult result, ScanResult.Column col) {
        for (ScanResult.Sample s : result.samples()) {
            if (s.sourceType() == col.type()) return s;
        }
        return null;
    }

    /** 由柱网决定的建筑平面包围盒（忽略选区里多出来的空地/地面）。 */
    static Bounds planBox(ScanResult result) {
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        for (ScanResult.Column c : result.columns()) {
            minX = Math.min(minX, c.x());
            maxX = Math.max(maxX, c.x());
            minZ = Math.min(minZ, c.z());
            maxZ = Math.max(maxZ, c.z());
        }
        if (minX == Integer.MAX_VALUE) return result.bounds();
        return new Bounds(minX, result.bounds().minY(), minZ, maxX, result.bounds().maxY(), maxZ);
    }

    private static ScanResult.Column anchorOf(ScanResult result, Proto proto) {
        return columnAt(result, proto.anchorX(), proto.anchorZ());
    }

    private static ScanResult.Column columnAt(ScanResult result, int x, int z) {
        for (ScanResult.Column c : result.columns()) {
            if (c.x() == x && c.z() == z) return c;
        }
        return null;
    }

    // ==================================================================
    // 变换求解
    // ==================================================================

    /**
     * 求把样板锚点柱头的朝向搬到目标柱头的变换。
     *
     * @return {mirror, quarters}
     */
    static int[] transformFor(Bounds planBox, ScanResult.Column source, ScanResult.Column target) {
        int[][] srcDirs = outwardDirs(planBox, source);
        int[][] dstDirs = outwardDirs(planBox, target);
        if (srcDirs.length == 0 || dstDirs.length == 0) return new int[]{0, 0};

        // 优先纯旋转（m=0），不行再试左右/前后镜像。
        for (int m = 0; m < 3; m++) {
            for (int q = 0; q < 4; q++) {
                if (matches(srcDirs, dstDirs, m, q)) {
                    return new int[]{m, q};
                }
            }
        }
        return new int[]{0, 0};
    }

    private static boolean matches(int[][] src, int[][] dst, int m, int q) {
        boolean[] used = new boolean[dst.length];
        for (int[] s : src) {
            int[] d = apply(m, q, s[0], s[1]);
            boolean hit = false;
            for (int i = 0; i < dst.length; i++) {
                if (!used[i] && dst[i][0] == d[0] && dst[i][1] == d[1]) {
                    used[i] = true;
                    hit = true;
                    break;
                }
            }
            if (!hit) return false;
        }
        return true;
    }

    /** 变换后的方向向量：先镜像，再旋转。 */
    private static int[] apply(int mirror, int quarters, int dx, int dz) {
        int x = dx;
        int z = dz;
        if (mirror == 1) x = -x;
        else if (mirror == 2) z = -z;
        return rotateDir(x, z, quarters);
    }

    /**
     * 柱头的朝外方向集合：转角柱两个（L 的两条边），其它柱头取主轴一个。
     */
    private static int[][] outwardDirs(Bounds b, ScanResult.Column c) {
        int cx = Math.floorDiv(b.minX() + b.maxX(), 2);
        int cz = Math.floorDiv(b.minZ() + b.maxZ(), 2);
        int dx = c.x() - cx;
        int dz = c.z() - cz;
        boolean xOut = dx != 0;
        boolean zOut = dz != 0;
        if (c.type() != ScanResult.ColumnType.CORNER) {
            if (Math.abs(dx) >= Math.abs(dz)) {
                zOut = false;
            } else {
                xOut = false;
            }
        }
        int count = (xOut ? 1 : 0) + (zOut ? 1 : 0);
        if (count == 0) return new int[0][];
        int[][] out = new int[count][];
        int i = 0;
        if (xOut) out[i++] = new int[]{dx > 0 ? 1 : -1, 0};
        if (zOut) out[i] = new int[]{0, dz > 0 ? 1 : -1};
        return out;
    }

    /** 2D 顺时针旋转 q×90°：(dx,dz) → (-dz,dx) 重复 q 次。 */
    static int[] rotateDir(int dx, int dz, int q) {
        int x = dx;
        int z = dz;
        for (int i = 0; i < q; i++) {
            int nx = -z;
            int nz = x;
            x = nx;
            z = nz;
        }
        return new int[]{x, z};
    }

    private static Rotation rotationOf(int q) {
        return switch (q & 3) {
            case 1 -> Rotation.CLOCKWISE_90;
            case 2 -> Rotation.CLOCKWISE_180;
            case 3 -> Rotation.COUNTERCLOCKWISE_90;
            default -> Rotation.NONE;
        };
    }

    private static Mirror mirrorOf(int m) {
        return switch (m) {
            case 1 -> Mirror.LEFT_RIGHT;
            case 2 -> Mirror.FRONT_BACK;
            default -> Mirror.NONE;
        };
    }

    // ==================================================================
    // 取样板 / 铺设
    // ==================================================================

    private interface SampleBlockConsumer {
        void accept(int dx, int dy, int dz, BlockState state);
    }

    /** 遍历样板里的非空气方块，回调变换后的相对偏移（相对柱心/柱顶+1）与变换后的状态。 */
    private static void forEachProtoBlock(Level level, Proto proto, int mirror, int quarters,
                                          SampleBlockConsumer fn) {
        Rotation rot = rotationOf(quarters);
        Mirror mir = mirrorOf(mirror);
        Bounds box = proto.box();
        for (int y = box.minY(); y <= box.maxY(); y++) {
            for (int z = box.minZ(); z <= box.maxZ(); z++) {
                for (int x = box.minX(); x <= box.maxX(); x++) {
                    BlockState st = level.getBlockState(new BlockPos(x, y, z));
                    if (st.isAir()) continue;
                    int[] d = apply(mirror, quarters, x - proto.anchorX(), z - proto.anchorZ());
                    BlockState out = st;
                    if (mirror != 0) out = out.mirror(mir);
                    if (quarters != 0) out = out.rotate(rot);
                    fn.accept(d[0], y - proto.baseY(), d[1], out);
                }
            }
        }
    }

    /** 足迹里已经有一格实心 → 认为这根柱头已经铺过（用不变换的足迹判断）。 */
    private static boolean occupied(Level level, ScanResult.Column col, Proto proto, int baseY) {
        boolean[] hit = {false};
        forEachProtoBlock(level, proto, 0, 0, (dx, dy, dz, state) -> {
            if (!hit[0] && !level.getBlockState(new BlockPos(col.x() + dx, baseY + dy, col.z() + dz)).isAir()) {
                hit[0] = true;
            }
        });
        return hit[0];
    }

    private static int countWritable(Level level, ScanResult.Column col, Proto proto, int baseY,
                                     int mirror, int quarters) {
        int[] n = {0};
        forEachProtoBlock(level, proto, mirror, quarters, (dx, dy, dz, state) -> {
            if (level.getBlockState(new BlockPos(col.x() + dx, baseY + dy, col.z() + dz)).isAir()) {
                n[0]++;
            }
        });
        return n[0];
    }
}
