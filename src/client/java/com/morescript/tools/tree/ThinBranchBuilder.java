package com.morescript.tools.tree;

import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.morescript.tools.mimic.MimicShapeEngine;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 细枝「2D + 偏移」管线：用**无差笔刷（Mimic）的 80 码方块族**表示细枝。
 *
 * <h2>为什么需要它</h2>
 * 细枝半径常低于 0.5 格，3D 体素化按整格分类时这类极细管经常整段落空/漏块。
 * 而 2D 引擎（{@link MimicShapeEngine}）本来就有锁链/避雷针/末地烛/墙/栅栏/玻璃板/
 * 活板门等**亚方块薄型方块**的 32×32 掩码匹配能力，正好用来表达 1 格以下粗细的枝条。
 *
 * <h2>做法</h2>
 * <ol>
 *   <li>把每条细枝链离散到 32×32 子像素的 **2D 平面**：按整条链的主方向选投影平面
 *       （法线 = 各轴绝对位移和最小的轴），这样枝条在平面内是一段连续曲线；</li>
 *   <li>沿链密集采样，把每个采样点按**亚格偏移**画进它所属格的 32×32 掩码；
 *       线宽按该处半径映射（2~6 子像素），所以细枝粗细有变化；</li>
 *   <li>每个格调用一次 {@link MimicShapeEngine#resample}（voxelSize=1、单层），
 *       在候选族里挑最接近的薄型类型码；</li>
 *   <li>{@link MimicShapeEngine#stateFor} 把类型码变成具体方块（族基块来自
 *       {@code MimicBrush.buildVariantState()}，即用户在无差笔刷里配置的方块族）；</li>
 *   <li>X 法线平面按 MimicWorldCanvas 同样的约定旋转 90°；</li>
 *   <li>3D 粗枝已占用的格（{@code occupied}）跳过，交界处由细段起点桥接到粗枝节点。</li>
 * </ol>
 *
 * <p>与 3D 管线共用同一个 {@link ChunkedBlockRegion}，最终一次性提交（单次撤销）。
 */
public final class ThinBranchBuilder {

    /** 2D 掩码分辨率（与 MimicShapeEngine 的 MATCH_SCALE 一致）。 */
    private static final int MASK_RES = 32;
    /** 沿枝采样步长（方块）：越小越连续，0.18 时格内至少 4~5 个采样点。 */
    private static final double SAMPLE_STEP = 0.18;

    private ThinBranchBuilder() {
    }

    /**
     * 把所有细枝写进 {@code region}（自动按 states 的非空族刷新候选表；测试/无 UI 调用用）。
     *
     * @param states  2D 方块族（为 null 时直接返回 0）
     * @param occupied 3D 粗枝已占的格（{@link BlockPos#asLong} 编码），避免覆盖
     * @return 实际放置的细枝方块数
     */
    public static int build(TreeSkeleton sk, TreeParams p, MimicShapeEngine.VariantState states,
                            ChunkedBlockRegion region, Set<Long> occupied) {
        return build(sk, p, states, region, occupied, false);
    }

    /**
     * @param candidatesAlreadyConfigured {@code true} = 调用方**已按自己的族开关**刷新过
     *        {@link MimicShapeEngine#refreshCandidates}（树工具的独立 2D 变体选择）。
     *        此时本方法不再根据 states 覆盖候选表，否则用户的勾选会被全部非空族冲掉
     *        （表现为"选择器的开关不生效"）。
     */
    public static int build(TreeSkeleton sk, TreeParams p, MimicShapeEngine.VariantState states,
                            ChunkedBlockRegion region, Set<Long> occupied,
                            boolean candidatesAlreadyConfigured) {
        if (sk == null || sk.isEmpty() || states == null || region == null) {
            return 0;
        }
        if (!candidatesAlreadyConfigured) {
            enableCandidates(states);
        }

        int n = sk.nodes.size();
        int[][] children = childrenOf(sk);
        Set<Long> placed = new HashSet<>();
        int count = 0;

        for (int i = 0; i < n; i++) {
            TreeSkeleton.Node nd = sk.nodes.get(i);
            if (nd.parent < 0 || nd.trunk) continue;
            TreeSkeleton.Node parent = sk.nodes.get(nd.parent);
            if (!(parent.trunk || parent.children > 1)) continue;

            List<Integer> chain = new ArrayList<>();
            int cur = i;
            while (true) {
                chain.add(cur);
                if (children[cur].length != 1) break;
                int next = children[cur][0];
                if (sk.nodes.get(next).trunk) break;
                cur = next;
            }

            int runStart = -1;
            for (int k = 0; k <= chain.size(); k++) {
                boolean thin = k < chain.size()
                    && sk.nodes.get(chain.get(k)).radius < p.splitRadius;
                if (thin && runStart < 0) {
                    runStart = k;
                } else if (!thin && runStart >= 0) {
                    count += emitRun(sk, p, states, region, occupied, placed, chain, runStart, k - 1);
                    runStart = -1;
                }
            }
        }
        return count;
    }

    // ==================== 单条细枝段 ====================

    private static int emitRun(TreeSkeleton sk, TreeParams p, MimicShapeEngine.VariantState states,
                               ChunkedBlockRegion region, Set<Long> occupied, Set<Long> placed,
                               List<Integer> chain, int from, int to) {
        // 桥接点：细段起点接上一个粗节点（链首则接父节点），避免 3D/2D 交界断掉
        int bridgeIdx = from > 0 ? chain.get(from - 1) : sk.nodes.get(chain.get(0)).parent;

        List<Vec3> pts = new ArrayList<>();
        List<Float> radii = new ArrayList<>();
        if (bridgeIdx >= 0) {
            TreeSkeleton.Node b = sk.nodes.get(bridgeIdx);
            pts.add(new Vec3(b.x, b.y, b.z));
            radii.add(Math.max(b.radius, p.splitRadius));
        }
        for (int k = from; k <= to; k++) {
            TreeSkeleton.Node nd = sk.nodes.get(chain.get(k));
            pts.add(new Vec3(nd.x, nd.y, nd.z));
            radii.add(nd.radius);
        }
        if (pts.size() < 2) return 0;

        // 按「方向变化」把一条细枝拆成若干近似直段：每段各自选侧面投影面。
        // 阈值越大越少拆（整条一段）；越小越贴合弯曲枝条（段更多、接缝处略有重叠）。
        double threshold = Math.toRadians(Math.max(2.0f, Math.min(90.0f, p.thinSplitAngle)));
        int count = 0;
        int start = 0;
        for (int s = 1; s < pts.size(); s++) {
            Vec3 chord = pts.get(s - 1).subtract(pts.get(start));
            Vec3 seg = pts.get(s).subtract(pts.get(s - 1));
            if (chord.lengthSqr() < 1e-12 || seg.lengthSqr() < 1e-12) continue;
            double dot = chord.normalize().dot(seg.normalize());
            double angle = Math.acos(Math.max(-1.0, Math.min(1.0, dot)));
            // 至少保留 2 个点成段；折点处两段共享边界点，保证不出现"断一节"
            if (angle > threshold && s - 1 > start) {
                count += emitPiece(sk, p, states, region, occupied, placed,
                    pts.subList(start, s), radii.subList(start, s));
                start = s - 1;
            }
        }
        if (pts.size() - start >= 2) {
            count += emitPiece(sk, p, states, region, occupied, placed,
                pts.subList(start, pts.size()), radii.subList(start, pts.size()));
        }
        return count;
    }

    /** 单个「近似直段」的 2D 投影 + 掩码匹配 + 放置（每段可独立选投影面/层）。 */
    private static int emitPiece(TreeSkeleton sk, TreeParams p, MimicShapeEngine.VariantState states,
                                 ChunkedBlockRegion region, Set<Long> occupied, Set<Long> placed,
                                 List<Vec3> pts, List<Float> radii) {
        int m = pts.size();
        if (m < 2) return 0;

        // 各轴绝对位移和：既有"位移最小轴"（旧行为）也有侧面投影的平面内长度判断
        double sx = 0, sy = 0, sz = 0;
        for (int i = 1; i < m; i++) {
            Vec3 d = pts.get(i).subtract(pts.get(i - 1));
            sx += Math.abs(d.x);
            sy += Math.abs(d.y);
            sz += Math.abs(d.z);
        }

        // ---- 投影平面选择 ----
        // 手动整体投影面优先：1 = XY 面（法线 Z），2 = ZY 面（法线 X）；
        // 0 = 自动（侧面投影 / 旧最小位移轴）。
        int normalAxis;
        if (p.thinProjectionPlane == 1) {
            normalAxis = 2;   // XY 面：U=X, V=Y，所有细枝压在同一 Z 层
        } else if (p.thinProjectionPlane == 2) {
            normalAxis = 0;   // ZY 面：U=Z, V=Y，所有细枝压在同一 X 层
        } else if (p.thinSideProjection) {
            // 平面内可表示的枝条长度：法线 X 时平面跨度 Z/Y；法线 Z 时平面跨度 X/Y
            double inX = Math.sqrt(sy * sy + sz * sz);   // normal=X：U=Z, V=Y
            double inZ = Math.sqrt(sx * sx + sy * sy);   // normal=Z：U=X, V=Y
            if (Math.abs(inX - inZ) > 1e-6) {
                normalAxis = inX > inZ ? 0 : 2;
            } else {
                // 近平局（多为竖直枝）：横向跨度大的那个轴留在平面内（从侧面看到它的倾斜）
                double hx = Math.abs(sx);
                double hz = Math.abs(sz);
                if (Math.abs(hx - hz) > 1e-6) {
                    normalAxis = hz >= hx ? 0 : 2;
                } else {
                    // 完全对称（纯竖直/纯水平）：用起点坐标散列决定朝 X 还是 Z 面，避免全树同一面
                    long h = (long) (pts.get(0).x * 73856093.0)
                        ^ (long) (pts.get(0).z * 19349663.0)
                        ^ (long) (pts.get(0).y * 83492791.0);
                    normalAxis = (h & 1L) == 0 ? 0 : 2;
                }
            }
        } else {
            // 旧行为：各轴绝对位移和最小的轴作为法线（可能是顶视 normal=Y）
            normalAxis = 2;
            double best = sz;
            if (sx < best) {
                normalAxis = 0;
                best = sx;
            }
            if (sy < best) {
                normalAxis = 1;
            }
        }
        // 主方向（细枝整体走向）：掩码匹配失败时的回退类型用
        int dominantAxis = (sy >= sx && sy >= sz) ? 1 : (sx >= sz ? 0 : 2);
        BlockState fallbackState = fallbackState(states, dominantAxis);

        // 固定层：整段压在同一层（2D 平面）；以段首点的法线坐标取整对齐。
        // 折点处相邻两段共享边界点，因此层也连续，不会错开。
        int layer = (int) Math.floor(layerOf(pts.get(0), normalAxis));
        boolean rotate = normalAxis == 0;   // 与 MimicWorldCanvas 的 X 面约定一致

        // ---- 逐格累积 32×32 掩码（含亚格偏移） ----
        Map<Long, Cell> cells = new HashMap<>();
        for (int i = 1; i < pts.size(); i++) {
            Vec3 a = pts.get(i - 1);
            Vec3 b = pts.get(i);
            float radius = (radii.get(i - 1) + radii.get(i)) * 0.5f;
            double len = a.distanceTo(b);
            int steps = Math.max(1, (int) Math.ceil(len / SAMPLE_STEP));
            for (int s = 0; s <= steps; s++) {
                double t = s / (double) steps;
                Vec3 q = a.add(b.subtract(a).scale(t));
                double u = uOf(q, normalAxis);
                double v = vOf(q, normalAxis);
                int ui = (int) Math.floor(u);
                int vi = (int) Math.floor(v);
                long key = ((long) (ui & 0x3FFFFFFL) << 32) | (vi & 0xFFFFFFFFL);
                Cell cell = cells.get(key);
                if (cell == null) {
                    cell = new Cell(ui, vi);
                    cells.put(key, cell);
                }
                double fu = u - ui;
                double fv = v - vi;
                int px = clamp((int) Math.round(fu * MASK_RES), 0, MASK_RES - 1);
                // 画布 y 向下，世界 v 向上 → 翻转
                int py = clamp((int) Math.round((1.0 - fv) * MASK_RES), 0, MASK_RES - 1);
                cell.drawDot(px, py, radius);
            }
        }

        // ---- 每格匹配 80 码薄型变体并写入区域 ----
        int count = 0;
        for (Cell cell : cells.values()) {
            if (!cell.hasInk()) continue;
            // 1) 原生重采样（与 MimicBrush 完全同一套语义）；2) 返回 0 时用保底
            // 掩码 F1 匹配（贴边/偏移图案常拿不到 >0 分，否则会全变成兜底锁链）。
            int type = resampleCell(cell.mask);
            if (type <= 0) {
                type = MimicShapeEngine.bestType(cell.mask);
            }
            BlockState st = null;
            if (type > 0) {
                try {
                    st = MimicShapeEngine.stateFor(states, type);
                } catch (Throwable t) {
                    st = null;
                }
                if (st != null) {
                    if (rotate) {
                        st = st.rotate(Rotation.CLOCKWISE_90);
                    }
                }
            }
            // 掩码在格子边缘/形状偏离候选族时可能匹配不到（type=0）→ 回退成
            // 按主方向的锁链/末地烛等基础薄型方块，保证细枝不断。
            if (st == null) {
                st = fallbackState;
            }
            if (st == null) continue;
            int wx, wy, wz;
            if (normalAxis == 0) {          // 法线 X：U=Z, V=Y
                wx = layer;
                wy = cell.v;
                wz = cell.u;
            } else if (normalAxis == 1) {   // 法线 Y：U=X, V=Z
                wx = cell.u;
                wy = layer;
                wz = cell.v;
            } else {                        // 法线 Z：U=X, V=Y
                wx = cell.u;
                wy = cell.v;
                wz = layer;
            }
            long key = BlockPos.asLong(wx, wy, wz);
            if (occupied != null && occupied.contains(key)) continue;
            if (!placed.add(key)) continue;
            region.addBlock(wx, wy, wz, st);
            count++;
        }
        return count;
    }

    // ==================== 候选族 / 工具 ====================

    /** 只启用「薄型」候选族（且族基块必须存在），保证 stateFor 不会取到空族。 */
    private static void enableCandidates(MimicShapeEngine.VariantState s) {
        // 放开全部 2D 族：树枝的 32×32 图案里既有贴边的"墙/栅栏/玻璃板"，
        // 也有中线的"锁链/避雷针/末地烛"，还有粗细过渡段的"台阶/半砖/活板门"。
        // 只启用非空族（Axiom 方块列表就绪后通常 20 族齐全）。
        MimicShapeEngine.refreshCandidates(
            s.full != null,
            s.slab != null,
            s.stair != null,
            s.trapdoor != null,
            s.wall != null,
            s.piston != null,
            s.pane != null,
            s.daylight != null,
            s.chain != null,
            s.lightningRod != null,
            s.endRod != null,
            s.flowerPot != null,
            s.wallSkull != null,
            s.skull != null,
            s.lever != null,
            s.button != null,
            s.wallSign != null,
            s.pumpkinStem != null,
            s.fence != null,
            s.fenceGate != null);
    }

    private static int resampleCell(boolean[] mask) {
        boolean[][] grid = new boolean[MASK_RES][MASK_RES];
        for (int y = 0; y < MASK_RES; y++) {
            for (int x = 0; x < MASK_RES; x++) {
                grid[y][x] = mask[y * MASK_RES + x];
            }
        }
        List<int[][]> out = new ArrayList<>(1);
        out.add(new int[1][1]);
        MimicShapeEngine.resample(grid, MASK_RES, 1, 1, true, true, 0, 0, 0, 0, out);
        return out.get(0)[0][0];
    }

    /**
     * 细枝回退方块：按整体主方向选锁链/末地烛（均为细薄方块），
     * 优先用锁链（axis=x / axis=y 有现成类型码；Z 方向旋转 90°）。
     */
    private static BlockState fallbackState(MimicShapeEngine.VariantState s, int dominantAxis) {
        try {
            if (s.chain != null) {
                int type = dominantAxis == 1 ? 36 : 35;
                BlockState st = MimicShapeEngine.stateFor(s, type);
                if (st != null && dominantAxis == 2) {
                    st = st.rotate(Rotation.CLOCKWISE_90);
                }
                return st;
            }
            if (s.endRod != null) {
                int type = dominantAxis == 1 ? 42 : 43;
                BlockState st = MimicShapeEngine.stateFor(s, type);
                if (st != null && dominantAxis == 2) {
                    st = st.rotate(Rotation.CLOCKWISE_90);
                }
                return st;
            }
            if (s.lightningRod != null) return MimicShapeEngine.stateFor(s, 37);
            if (s.fence != null) return MimicShapeEngine.stateFor(s, 70);
            if (s.wall != null) return MimicShapeEngine.stateFor(s, 12);
            if (s.pane != null) return MimicShapeEngine.stateFor(s, 31);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static int[][] childrenOf(TreeSkeleton sk) {
        int n = sk.nodes.size();
        int[] count = new int[n];
        for (int i = 0; i < n; i++) {
            int par = sk.nodes.get(i).parent;
            if (par >= 0) count[par]++;
        }
        int[][] children = new int[n][];
        for (int i = 0; i < n; i++) children[i] = new int[count[i]];
        int[] cursor = new int[n];
        for (int i = 0; i < n; i++) {
            int par = sk.nodes.get(i).parent;
            if (par >= 0) children[par][cursor[par]++] = i;
        }
        return children;
    }

    private static double layerOf(Vec3 v, int normalAxis) {
        return normalAxis == 0 ? v.x : normalAxis == 1 ? v.y : v.z;
    }

    private static double uOf(Vec3 v, int normalAxis) {
        return normalAxis == 0 ? v.z : v.x;
    }

    private static double vOf(Vec3 v, int normalAxis) {
        return normalAxis == 1 ? v.z : v.y;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** 一个放置格的 32×32 掩码累积器。 */
    private static final class Cell {
        final int u, v;
        final boolean[] mask = new boolean[MASK_RES * MASK_RES];

        Cell(int u, int v) {
            this.u = u;
            this.v = v;
        }

        boolean hasInk() {
            for (boolean b : mask) {
                if (b) return true;
            }
            return false;
        }

        /** 以 (px,py) 为中心按半径画一个小圆点（半径→2~6 子像素，保留粗细差异）。 */
        void drawDot(int px, int py, float radius) {
            int pr = Math.max(1, Math.min(3, Math.round(radius * 8f)));
            for (int dy = -pr; dy <= pr; dy++) {
                for (int dx = -pr; dx <= pr; dx++) {
                    if (dx * dx + dy * dy > pr * pr) continue;
                    int x = px + dx;
                    int y = py + dy;
                    if (x < 0 || x >= MASK_RES || y < 0 || y >= MASK_RES) continue;
                    mask[y * MASK_RES + x] = true;
                }
            }
        }
    }
}
