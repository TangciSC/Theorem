package com.morescript.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.morescript.MoreScript;
import com.morescript.tools.assemblage.brush.BlueprintItem;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.level.Level;

/**
 * 「手持方块」右键放置：客户端右键方块（{@code Minecraft.doItemUse} →
 * {@code MultiPlayerGameMode#interactBlock}）的入口拦截。
 *
 * <p>目标方法经 javap 核实（1.21.4 + yarn 1.21.4+build.8）：
 * <pre>
 *   public net.minecraft.world.InteractionResult interactBlock(
 *       net.minecraft.client.player.LocalPlayer,
 *       net.minecraft.world.InteractionHand,
 *       net.minecraft.world.phys.BlockHitResult);
 *   descriptor: (Lnet/minecraft/client/network/LocalPlayer;Lnet/minecraft/util/InteractionHand;
 *                Lnet/minecraft/util/hit/BlockHitResult;)Lnet/minecraft/util/InteractionResult;
 * </pre>
 * 注意同类里还有一个 {@code private InteractionResult interactBlockInternal(...)}，
 * 名字不同，不会被这里的 {@code method = "useItemOn"} 命中。
 *
 * <h2>为什么在 HEAD 也不干扰别人</h2>
 * 只有带 MoreScript 标记（{@link BlueprintItem#isBlueprint}）的物品才会走到
 * {@code cancel}；其余物品在方法最开头就 return，原版与 Axiom 的 special_place
 * 路径完全不受影响（本 mixin 不修改任何参数，也不改返回值）。
 */
@Mixin(MultiPlayerGameMode.class)
public abstract class BlueprintPlaceMixin {

    @Inject(method = "useItemOn", at = @At("HEAD"), cancellable = true)
    private void morescript$placeBlueprint(LocalPlayer player, InteractionHand hand, BlockHitResult hit,
                                           CallbackInfoReturnable<InteractionResult> cir) {
        if (player == null || hand == null || hit == null) return;

        // 不是我们的物品 -> 直接返回、不 cancel，放行原版/Axiom
        ItemStack stack = player.getItemInHand(hand);
        if (!BlueprintItem.isBlueprint(stack)) return;

        Level world = player.level();
        if (world == null) return;

        boolean placed;
        try {
            placed = BlueprintItem.tryPlace(world, hit.getBlockPos(), hit.getDirection(), stack);
        } catch (Throwable t) {
            // 自己出错不能连累这次交互：记日志后当作「没处理」，交回原版
            MoreScript.LOGGER.warn("Blueprint place failed", t);
            placed = false;
        }

        if (!placed) return;

        cir.setReturnValue(InteractionResult.SUCCESS);
        cir.cancel();
    }
}
