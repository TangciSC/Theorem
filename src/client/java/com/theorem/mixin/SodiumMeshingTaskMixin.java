package com.theorem.mixin;

import com.theorem.ortho.OrthoSelectionRender;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask;
import net.caffeinemc.mods.sodium.client.world.LevelSlice;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Sodium 兼容（可选）：正交选区渲染（仅正交渲染）——边界分区网格生成时把选区外的方块当作空气。
 *
 * <p>{@code ChunkBuilderMeshingTask.execute} 对分区内每个非空气方块依次做：
 * 方块模型（{@code BlockRenderer.renderModel}）、流体（{@code FluidRenderer.render}）、
 * 方块实体注册与遮挡图。把循环里的唯一一次 {@code LevelSlice.getBlockState(int,int,int)}
 * 重定向为：当 {@link OrthoSelectionRender#shouldBlankBlock} 为真（方块在选区外，且所在分区
 * 与选区相交=边界分区）时返回空气。这样上述四条链路都会跳过选区外方块，
 * 且完全在选区外的分区不受影响（由渲染列表过滤整体隐藏，退出时无需重建它们的网格）。
 *
 * <p>边界内侧朝向选区外的方块面由 {@code SodiumBlockRenderContextMixin} 强制生成。
 */
@Mixin(value = ChunkBuilderMeshingTask.class, remap = false)
public abstract class SodiumMeshingTaskMixin {

    @Redirect(
        method = "execute",
        at = @At(value = "INVOKE",
            target = "Lnet/caffeinemc/mods/sodium/client/world/LevelSlice;getBlockState(III)Lnet/minecraft/world/level/block/state/BlockState;"),
        remap = false,
        require = 0
    )
    private BlockState theorem$orthoSelectionOutsideAsAir(LevelSlice slice, int x, int y, int z) {
        if (OrthoSelectionRender.shouldBlankBlock(x, y, z)) {
            return Blocks.AIR.defaultBlockState();
        }
        return slice.getBlockState(x, y, z);
    }
}
