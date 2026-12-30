package com.morescript.staging;

import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.utils.RegionHelper;
import com.moulberry.axiom.world_modification.undo.AdditionalUndoOperation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.core.BlockPos;

/**
 * 脚本暂存区域：Lua 脚本的 setBlock 等修改先暂存于此，批量提交。
 * 实例由 ScriptEngine 持有并显式传给各 API，不依赖任何线程局部状态。
 */
public class ScriptStagingRegion {

    private ChunkedBlockRegion region = new ChunkedBlockRegion();

    public ChunkedBlockRegion getRegion() {
        return region;
    }

    public void stageBlock(int x, int y, int z, int blockId) {
        BlockState st = Block.stateById(blockId);
        if (st != null) region.addBlock(x, y, z, st);
    }

    public BlockState getStaged(BlockPos pos) {
        return getStaged(pos.getX(), pos.getY(), pos.getZ());
    }

    /** 坐标版，避免 Lua 热循环中分配 BlockPos。 */
    public BlockState getStaged(int x, int y, int z) {
        return region.getBlockStateOrNull(x, y, z);
    }

    public void clearStaged() {
        region = new ChunkedBlockRegion();
    }

    public void apply(String toolName) {
        apply(toolName, null);
    }

    /**
     * 提交暂存改动，并可挂一个附加撤销操作。
     *
     * <p>脚本通道此前只调双参重载，于是「脚本工具执行后按 Ctrl+Z」永远回滚不了工具自己的
     * 控制点（例如 RunTool 的多点批量执行）。这里把带 {@code AdditionalUndoOperation} 的
     * 五参重载透出来 —— 与 {@code VoxelizationHelper.pushRegion} 走的是同一条路径。
     *
     * @param undoOp 可为 {@code null}；为 {@code null} 时行为与 {@link #apply(String)} 完全一致
     */
    public void apply(String toolName, AdditionalUndoOperation undoOp) {
        if (region.count() == 0) return;
        if (undoOp != null) {
            RegionHelper.pushBlockRegionChange(region, null, toolName, 0, undoOp);
        } else {
            RegionHelper.pushBlockRegionChange(region, toolName);
        }
    }
}
