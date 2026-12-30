package com.theorem.mixin;

import com.theorem.ortho.OrthoSelectionRender;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.VisibleChunkCollector;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Sodium 兼容（可选）：正交选区渲染（仅正交渲染）——在渲染列表层隐藏选区外的分区。
 *
 * <p>{@link VisibleChunkCollector#visit(int, int, int)} 是 Sodium 0.9.3 把分区加入渲染列表的
 * 唯一入口：图内分区（{@code SectionTree.traverse}）与图外/回退分区
 * （{@code FallbackVisibleChunkCollector.visit} 委托给它）都经过这里，且参数是分区坐标。
 * 在与选区盒完全不相交的分区上取消调用，即可让选区外分区不参与渲染、方块实体提取和半透明排序。
 *
 * <p>正常网格与渲染列表生成在每个分区都读取 {@link OrthoSelectionRender#hideSection}；
 * 未启用/未在正交视图时快照为 null，直接放行。
 */
@Mixin(value = VisibleChunkCollector.class, remap = false)
public abstract class SodiumVisibleChunkCollectorMixin {

    @Inject(method = "visit(III)V", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void theorem$orthoSelectionHideOutside(int x, int y, int z, CallbackInfo ci) {
        if (OrthoSelectionRender.hideSection(x, y, z)) {
            ci.cancel();
        }
    }
}
