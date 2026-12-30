package com.theorem.ortho;

import com.moulberry.axiom.clipboard.Selection;
import com.moulberry.axiom.clipboard.SelectionBuffer;
import com.moulberry.axiom.RayCaster;
import com.moulberry.axiom.tools.Tool;
import com.moulberry.axiom.tools.ToolManager;
import com.moulberry.axiom.tools.box_select.BoxSelectTool;
import com.moulberry.axiom.tools.freehand.FreehandSelect;
import com.moulberry.axiom.tools.lasso_select.LassoSelect;
import com.moulberry.axiom.tools.magic_select.MagicSelectTool;
import com.theorem.tools.mimic.OrthoView;
import com.theorem.tools.mimic.SodiumCompat;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * 正交选区渲染（用户界面中的“仅正交渲染”）。
 *
 * <p><b>语义</b>：在正交视图激活期间，只渲染 Axiom 当前选区（世界坐标盒）内的方块，
 * 选区外全部隐藏；透视视图不受影响。退出正交或再次点击“仅正交渲染”按钮即恢复。
 * 选区被清空时自动关闭，避免出现“启用了但永远看不到世界”。
 *
 * <p><b>实现（Sodium 0.9.x，可选依赖）</b>：
 * <ul>
 *   <li>{@code SodiumVisibleChunkCollectorMixin}：在 Sodium 构建渲染列表时丢弃与选区盒不相交的分区，
 *       选区外分区完全不进入渲染列表（含方块实体提取、半透明排序）；</li>
 *   <li>{@code SodiumMeshingTaskMixin}：重建与选区相交的“边界分区”时，把选区外的方块当作空气，
 *       跳过其方块模型/流体/方块实体注册；</li>
 *   <li>{@code SodiumBlockRenderContextMixin}：边界分区内、选区外侧面朝向的方块面不再按邻居剔除，
 *       在选区盒的切口处补出方块表面（近似实心截面）；</li>
 *   <li>切入/切出/选区变化时，通过 {@link SodiumCompat#scheduleRebuildSections} 只重建受影响的
 *       边界分区（与外接盒相交、且不完全位于盒内缩 1 格区域内的分区）；完全在选区内部的分区无需重建。</li>
 * </ul>
 * 未安装 Sodium 时按钮不可用（HUD/按钮提示“需要 Sodium”），正交视图行为与之前一致。
 *
 * <p><b>拾取</b>：当“仅正交渲染”生效且当前不是选区工具时，正交射线会被裁剪到选区盒：
 * 起点移到射线进入选区盒处，命中点若落在选区外则视为未命中。选区工具（Box Select / Magic /
 * Lasso / Freehand）不裁剪射线，保证在开启本功能时仍能重新框选选区。
 *
 * <p>线程模型：{@link #appliedClip} 是 volatile 不可变快照；Sodium 网格线程只读取它。
 * 其余状态（选区读取、防抖、重建调度）只在客户端渲染线程上操作。
 */
public final class OrthoSelectionRender {

    /** 选区盒（方块坐标，含边界）。 */
    public record ClipBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        public boolean contains(int x, int y, int z) {
            return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
        }

        public boolean contains(BlockPos p) {
            return p != null && contains(p.getX(), p.getY(), p.getZ());
        }

        /** 分区（16³）是否与选区盒相交。 */
        public boolean sectionIntersects(int sx, int sy, int sz) {
            return sx * 16 <= maxX && sx * 16 + 15 >= minX
                && sy * 16 <= maxY && sy * 16 + 15 >= minY
                && sz * 16 <= maxZ && sz * 16 + 15 >= minZ;
        }

        public int sizeX() { return maxX - minX + 1; }

        public int sizeY() { return maxY - minY + 1; }

        public int sizeZ() { return maxZ - minZ + 1; }
    }

    /** 选区变化后的防抖时间：选区工具拖动时避免每帧重建分区。 */
    private static final long DEBOUNCE_NANOS = 150_000_000L;

    /** 按钮开关状态（跨线程序可见）。 */
    private static volatile boolean enabled;
    /** 当前选区盒（HUD/UI 展示，最近一次读取到的 Axiom 选区外接盒）；无选区为 null。 */
    private static volatile ClipBox selectedBox;
    /** 当前实际生效于 Sodium 剔除/网格的选区盒；仅正交激活 + 已启用 + Sodium 可用时非 null。 */
    private static volatile ClipBox appliedClip;

    /** 渲染线程私有：待稳定的新选区盒。 */
    private static ClipBox pendingBox;
    private static long pendingSinceNanos;

    private OrthoSelectionRender() {}

    // ==================== 状态查询 ====================

    public static boolean isEnabled() { return enabled; }

    public static ClipBox getSelectedBox() { return selectedBox; }

    public static ClipBox getAppliedClip() { return appliedClip; }

    /** Sodium 是否可用（可用时本功能才能生效）。 */
    public static boolean isSupported() { return SodiumCompat.isSodiumAvailable(); }

    // ==================== 按钮/选区输入（渲染线程） ====================

    /**
     * “仅正交渲染”按钮：切换开关。开启时立即捕获当前选区；关闭时清除裁剪并恢复被裁剪的分区。
     * 无 Sodium 时不允许开启（允许关闭）。
     */
    public static void toggle() {
        boolean newEnabled = !enabled;
        if (newEnabled && !isSupported()) {
            return;
        }
        enabled = newEnabled;
        pendingBox = null;
        pendingSinceNanos = 0L;
        if (newEnabled) {
            selectedBox = readSelectionBox();
            if (OrthoView.isActive()) {
                applyBox(selectedBox);
            }
        } else {
            clearClip();
        }
    }

    /**
     * 读取当前 Axiom 选区的外接盒；无选区返回 null，非盒子选区返回其外接盒。
     * 仅在客户端主线程调用（HUD 每帧跟踪与“聚焦”按钮共用）。
     */
    public static ClipBox readSelectionBox() {
        try {
            SelectionBuffer buffer = Selection.getSelectionBuffer();
            if (buffer == null || buffer.isEmpty()) {
                return null;
            }
            BlockPos min = buffer.min();
            BlockPos max = buffer.max();
            if (min == null || max == null) {
                return null;
            }
            return new ClipBox(min.getX(), min.getY(), min.getZ(), max.getX(), max.getY(), max.getZ());
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ==================== 正交生命周期（由 OrthoView 调用） ====================

    /** 正交激活状态变化：进入时若已启用则立即应用当前选区；退出时清除裁剪并恢复网格。 */
    public static void onOrthoChanged(boolean active) {
        pendingBox = null;
        pendingSinceNanos = 0L;
        if (active) {
            if (enabled && isSupported()) {
                selectedBox = readSelectionBox();
                applyBox(selectedBox);
            } else {
                clearClip();
            }
        } else {
            clearClip();
        }
    }

    /**
     * 每帧（正交激活时）调用：跟踪 Axiom 选区变化。
     * 选区变化稳定 {@link #DEBOUNCE_NANOS} 后应用；选区被清空时自动关闭功能。
     */
    public static void onOrthoFrame() {
        if (!OrthoView.isActive()) {
            return;
        }
        if (!enabled) {
            if (appliedClip != null) clearClip();
            return;
        }
        if (!isSupported()) {
            if (appliedClip != null) clearClip();
            return;
        }
        ClipBox box = readSelectionBox();
        selectedBox = box;
        if (box == null) {
            pendingBox = null;
            if (appliedClip != null) {
                // 选区被清空：自动关闭，恢复正常渲染
                enabled = false;
                clearClip();
            }
            return;
        }
        if (box.equals(appliedClip)) {
            pendingBox = null;
            return;
        }
        long now = System.nanoTime();
        if (!box.equals(pendingBox)) {
            pendingBox = box;
            pendingSinceNanos = now;
            return;
        }
        if (now - pendingSinceNanos < DEBOUNCE_NANOS) {
            return;
        }
        pendingBox = null;
        applyBox(box);
    }

    // ==================== 裁剪状态切换与重建 ====================

    private static void applyBox(ClipBox box) {
        if (box == null) {
            clearClip();
            return;
        }
        ClipBox old = appliedClip;
        if (box.equals(old)) {
            return;
        }
        // 先发布新快照再调度重建：新网格按新选区生成，旧选区边界分区也会被重建（新规则下可能恢复正常）
        appliedClip = box;
        rebuildBoundarySections(old);
        rebuildBoundarySections(box);
    }

    private static void clearClip() {
        ClipBox old = appliedClip;
        if (old == null) {
            return;
        }
        // 先撤销快照再重建：被裁剪过的边界分区按正常规则重新生成
        appliedClip = null;
        rebuildBoundarySections(old);
    }

    /**
     * 重建受该选区影响的分区：与选区盒相交、且不完全位于“盒内缩 1 格”区域内的分区。
     * 等价于“与选区相交的所有分区”减去“完全在选区内部（距边界 ≥1 格）的分区”，
     * 可用最多 6 个分区长方体覆盖，避免对巨大选区分区逐个反射调用。
     */
    private static void rebuildBoundarySections(ClipBox box) {
        if (box == null) {
            return;
        }
        int rMinSX = box.minX >> 4, rMaxSX = box.maxX >> 4;
        int rMinSY = box.minY >> 4, rMaxSY = box.maxY >> 4;
        int rMinSZ = box.minZ >> 4, rMaxSZ = box.maxZ >> 4;

        int innerMinX = box.minX + 1, innerMaxX = box.maxX - 1;
        int innerMinY = box.minY + 1, innerMaxY = box.maxY - 1;
        int innerMinZ = box.minZ + 1, innerMaxZ = box.maxZ - 1;

        boolean hasInner = innerMinX <= innerMaxX && innerMinY <= innerMaxY && innerMinZ <= innerMaxZ;
        int iMinSX = 0, iMaxSX = -1, iMinSY = 0, iMaxSY = -1, iMinSZ = 0, iMaxSZ = -1;
        if (hasInner) {
            iMinSX = Math.max(rMinSX, Math.ceilDiv(innerMinX, 16));
            iMaxSX = Math.min(rMaxSX, Math.floorDiv(innerMaxX - 15, 16));
            iMinSY = Math.max(rMinSY, Math.ceilDiv(innerMinY, 16));
            iMaxSY = Math.min(rMaxSY, Math.floorDiv(innerMaxY - 15, 16));
            iMinSZ = Math.max(rMinSZ, Math.ceilDiv(innerMinZ, 16));
            iMaxSZ = Math.min(rMaxSZ, Math.floorDiv(innerMaxZ - 15, 16));
            hasInner = iMinSX <= iMaxSX && iMinSY <= iMaxSY && iMinSZ <= iMaxSZ;
        }

        if (!hasInner) {
            // 选区太薄（某轴 ≤2 格）或太小：所有相交分区都受影响
            SodiumCompat.scheduleRebuildSections(rMinSX, rMinSY, rMinSZ, rMaxSX, rMaxSY, rMaxSZ);
            return;
        }
        // 6 个“外壳”长方体（不重叠覆盖 相交分区 \ 内部完全包含的分区）
        if (rMinSX < iMinSX) {
            SodiumCompat.scheduleRebuildSections(rMinSX, rMinSY, rMinSZ, iMinSX - 1, rMaxSY, rMaxSZ);
        }
        if (rMaxSX > iMaxSX) {
            SodiumCompat.scheduleRebuildSections(iMaxSX + 1, rMinSY, rMinSZ, rMaxSX, rMaxSY, rMaxSZ);
        }
        if (rMinSY < iMinSY) {
            SodiumCompat.scheduleRebuildSections(iMinSX, rMinSY, rMinSZ, iMaxSX, iMinSY - 1, rMaxSZ);
        }
        if (rMaxSY > iMaxSY) {
            SodiumCompat.scheduleRebuildSections(iMinSX, iMaxSY + 1, rMinSZ, iMaxSX, rMaxSY, rMaxSZ);
        }
        if (rMinSZ < iMinSZ) {
            SodiumCompat.scheduleRebuildSections(iMinSX, iMinSY, rMinSZ, iMaxSX, iMaxSY, iMinSZ - 1);
        }
        if (rMaxSZ > iMaxSZ) {
            SodiumCompat.scheduleRebuildSections(iMinSX, iMinSY, iMaxSZ + 1, iMaxSX, iMaxSY, rMaxSZ);
        }
    }

    // ==================== Sodium 网格/剔除线程查询（只读 volatile 快照） ====================

    /**
     * 网格任务：该方块是否应被当作空气（选区外、且所在分区与选区相交=边界分区）。
     * 完全在选区外的分区不应用此规则（它们由剔除层整体隐藏，网格保持正常，退出时无需重建）。
     */
    public static boolean shouldBlankBlock(int x, int y, int z) {
        ClipBox clip = appliedClip;
        if (clip == null) {
            return false;
        }
        if (clip.contains(x, y, z)) {
            return false;
        }
        return clip.sectionIntersects(x >> 4, y >> 4, z >> 4);
    }

    /** 网格任务：选区边界内侧方块朝向选区外的面不剔除（补出切口表面）。 */
    public static boolean shouldForceCutFace(BlockPos pos, net.minecraft.core.Direction face) {
        ClipBox clip = appliedClip;
        if (clip == null || pos == null || face == null) {
            return false;
        }
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        if (!clip.contains(x, y, z)) {
            return false;
        }
        return !clip.contains(x + face.getStepX(), y + face.getStepY(), z + face.getStepZ());
    }

    /** 渲染列表：完全在选区外的分区是否应隐藏。x/y/z 为分区坐标。 */
    public static boolean hideSection(int sx, int sy, int sz) {
        ClipBox clip = appliedClip;
        return clip != null && !clip.sectionIntersects(sx, sy, sz);
    }

    /** 渲染列表：命中位置是否允许（选区外不可拾取）。 */
    public static boolean isBlockInActiveClip(BlockPos pos) {
        ClipBox clip = appliedClip;
        return clip == null || clip.contains(pos);
    }

    // ==================== 射线裁剪（拾取） ====================

    /**
     * 当前是否应对射线施加选区裁剪。选区工具（用于重新框选）不裁剪，否则开启本功能后无法改选其他区域。
     */
    public static boolean shouldRestrictPicking() {
        if (appliedClip == null) {
            return false;
        }
        try {
            Tool tool = ToolManager.getCurrentTool();
            if (tool instanceof BoxSelectTool || tool instanceof MagicSelectTool
                || tool instanceof LassoSelect || tool instanceof FreehandSelect) {
                return false;
            }
        } catch (Throwable ignored) {
            // 保守：取不到工具时按普通工具处理
        }
        return true;
    }

    /**
     * 把射线起点裁剪到选区盒的入射点（不改变方向）。射线不与选区相交时返回 null。
     * 选区盒按方块范围换算为连续坐标 [min, max+1]。
     */
    public static Vec3 clipRayOrigin(Vec3 origin, Vec3 direction) {
        ClipBox clip = appliedClip;
        if (clip == null) {
            return origin;
        }
        Vec3 d = direction.normalize();
        RayEntry entry = rayBox(origin, d, clip);
        if (entry == null) {
            return null;
        }
        double t = Math.max(0.0, entry.tEnter) + 1.0E-4;
        if (t > entry.tExit) {
            t = Math.max(0.0, entry.tEnter);
        }
        return origin.add(d.scale(t));
    }

    /**
     * 正交选区拾取：正交射线与选区盒相交时，返回沿射线方向上选区盒内的第一个可命中方块。
     *
     * <p>为什么不用 Axiom 原生 RayCaster：原生射线从空气起点开始，射线起点若落在实心方块内部
     * （选区边界正好切在实心结构上时必然如此）会返回 null。这里实现一个选区内的体素 DDA：
     * 从选区盒入射点开始，沿射线逐格前进到出射点，按 Axiom 的 includeSelection / includeNonSolid /
     * includeFluids 语义寻找第一个候选方块；命中点为射线进入该方块的位置，方向为该入射面。
     *
     * <p>仅用于“仅正交渲染”生效且当前不是选区工具时的正交拾取（选区工具不受限，仍可框选任意区域）。
     */
    public static RayCaster.RaycastResult raycastInClip(Level level, Vec3 origin, Vec3 direction,
                                                        boolean includeSelection, boolean includeFluids,
                                                        boolean includeNonSolid) {
        ClipBox clip = appliedClip;
        if (clip == null || level == null) {
            return null;
        }
        Vec3 d = direction.normalize();
        RayEntry entry = rayBox(origin, d, clip);
        if (entry == null) {
            return null;
        }
        double tStart = Math.max(0.0, entry.tEnter) + 1.0E-5;
        double segmentLength = entry.tExit - tStart;
        if (segmentLength < 0.0) {
            return null;
        }
        Vec3 start = origin.add(d.scale(tStart));
        int bx = (int) Math.floor(start.x);
        int by = (int) Math.floor(start.y);
        int bz = (int) Math.floor(start.z);
        int stepX = d.x > 0 ? 1 : (d.x < 0 ? -1 : 0);
        int stepY = d.y > 0 ? 1 : (d.y < 0 ? -1 : 0);
        int stepZ = d.z > 0 ? 1 : (d.z < 0 ? -1 : 0);
        double tDeltaX = stepX != 0 ? 1.0 / Math.abs(d.x) : Double.POSITIVE_INFINITY;
        double tDeltaY = stepY != 0 ? 1.0 / Math.abs(d.y) : Double.POSITIVE_INFINITY;
        double tDeltaZ = stepZ != 0 ? 1.0 / Math.abs(d.z) : Double.POSITIVE_INFINITY;
        double tMaxX = stepX != 0 ? (stepX > 0 ? bx + 1 - start.x : bx - start.x) / d.x : Double.POSITIVE_INFINITY;
        double tMaxY = stepY != 0 ? (stepY > 0 ? by + 1 - start.y : by - start.y) / d.y : Double.POSITIVE_INFINITY;
        double tMaxZ = stepZ != 0 ? (stepZ > 0 ? bz + 1 - start.z : bz - start.z) / d.z : Double.POSITIVE_INFINITY;
        Direction face = entryFace(d, entry.axis);
        double tEnterBlock = 0.0;
        int maxSteps = 16384;
        for (int step = 0; step < maxSteps; step++) {
            if (tEnterBlock > segmentLength + 1.0E-4) {
                break;
            }
            BlockPos pos = new BlockPos(bx, by, bz);
            if (includeSelection && Selection.contains(bx, by, bz)) {
                return new RayCaster.RaycastResult(pos, Vec3.atCenterOf(pos), Direction.UP, true);
            }
            BlockState state = level.getBlockState(pos);
            boolean fluid = !state.getFluidState().isEmpty();
            if (!state.isAir() || fluid) {
                boolean pass;
                if (!state.isAir() && !state.getCollisionShape(level, pos).isEmpty()) {
                    pass = true;
                } else if (includeFluids && fluid) {
                    pass = true;
                } else {
                    pass = includeNonSolid && !state.isAir();
                }
                if (pass) {
                    Vec3 hitPos = start.add(d.scale(Math.max(0.0, tEnterBlock)));
                    return new RayCaster.RaycastResult(pos, hitPos, face, false);
                }
            }
            // 前进到下一个方块
            double tNext;
            if (tMaxY < tMaxX && tMaxY < tMaxZ) {
                tNext = tMaxY;
                tMaxY += tDeltaY;
                by += stepY;
                face = stepY > 0 ? Direction.DOWN : Direction.UP;
            } else if (tMaxZ < tMaxX) {
                tNext = tMaxZ;
                tMaxZ += tDeltaZ;
                bz += stepZ;
                face = stepZ > 0 ? Direction.NORTH : Direction.SOUTH;
            } else {
                tNext = tMaxX;
                tMaxX += tDeltaX;
                bx += stepX;
                face = stepX > 0 ? Direction.WEST : Direction.EAST;
            }
            tEnterBlock = tNext;
        }
        return null;
    }

    private record RayEntry(double tEnter, double tExit, int axis) {}

    /** 射线与选区连续盒 [min, max+1] 的相交参数；axis 为进入面所在轴（-1 表示起点在盒内）。 */
    private static RayEntry rayBox(Vec3 origin, Vec3 d, ClipBox clip) {
        double tMin = 0.0;
        double tMax = Double.POSITIVE_INFINITY;
        int axis = -1;
        double[] o = {origin.x, origin.y, origin.z};
        double[] dv = {d.x, d.y, d.z};
        double[] lo = {clip.minX, clip.minY, clip.minZ};
        double[] hi = {clip.maxX + 1.0, clip.maxY + 1.0, clip.maxZ + 1.0};
        for (int i = 0; i < 3; i++) {
            if (Math.abs(dv[i]) < 1.0E-9) {
                if (o[i] < lo[i] || o[i] > hi[i]) {
                    return null;
                }
            } else {
                double t1 = (lo[i] - o[i]) / dv[i];
                double t2 = (hi[i] - o[i]) / dv[i];
                if (t1 > t2) {
                    double tmp = t1;
                    t1 = t2;
                    t2 = tmp;
                }
                if (t1 > tMin) {
                    tMin = t1;
                    axis = i;
                }
                if (t2 < tMax) tMax = t2;
                if (tMin > tMax) return null;
            }
        }
        if (tMax < 0.0) return null;
        return new RayEntry(tMin, tMax, tMin > 0.0 ? axis : -1);
    }

    /** 射线进入第一个方块时所在面：axis 为入射面轴；起点在盒内（axis<0）时取射线主方向的反向面。 */
    private static Direction entryFace(Vec3 d, int axis) {
        if (axis < 0) {
            double ax = Math.abs(d.x), ay = Math.abs(d.y), az = Math.abs(d.z);
            if (ax >= ay && ax >= az) axis = 0;
            else if (ay >= az) axis = 1;
            else axis = 2;
        }
        double v = axis == 0 ? d.x : (axis == 1 ? d.y : d.z);
        if (axis == 0) return v < 0 ? Direction.EAST : Direction.WEST;
        if (axis == 1) return v < 0 ? Direction.UP : Direction.DOWN;
        return v < 0 ? Direction.SOUTH : Direction.NORTH;
    }
}
