package com.theorem.mixin;

import com.theorem.ortho.OrthoSelectionRender;
import net.caffeinemc.mods.sodium.client.render.model.AbstractBlockRenderContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Sodium 兼容（可选）：正交选区渲染（仅正交渲染）——在选区盒切口处补出方块表面。
 *
 * <p>Sodium 网格生成时用邻居方块遮挡关系剔除面（{@code AbstractBlockRenderContext.isFaceCulled}）。
 * 选区盒边界切过实心区域时，内侧最外一层方块的“朝外”面本来因邻居存在而被剔除；
 * 本次渲染又丢弃了外侧方块，若不处理切口就会直接透空。这里在
 * {@link OrthoSelectionRender#shouldForceCutFace} 为真（方块在选区内、相邻方块在选区外）时
 * 直接返回“不剔除”，让内侧方块朝切口的面被生成（使用该方块自身的材质，近似实心截面）。
 *
 * <p>{@code pos} 为 Sodium 渲染上下文中当前正在生成模型的方块坐标。
 */
@Mixin(value = AbstractBlockRenderContext.class, remap = false)
public abstract class SodiumBlockRenderContextMixin {

    @Shadow
    protected BlockPos pos;

    @Inject(method = "isFaceCulled(Lnet/minecraft/core/Direction;)Z", at = @At("HEAD"),
        cancellable = true, remap = false, require = 0)
    private void theorem$orthoSelectionCutFace(Direction face, CallbackInfoReturnable<Boolean> cir) {
        if (face != null && OrthoSelectionRender.shouldForceCutFace(this.pos, face)) {
            cir.setReturnValue(false);
        }
    }
}
