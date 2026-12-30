package com.theorem.mixin;

import com.theorem.ortho.OrthoBridge;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 正交视图全工具兼容桥：虚拟眼睛。
 *
 * <p>Axiom 的射线模型是"眼睛 + 方向"（{@code player.getEyePosition()} + {@code Tool.getLookDirection()}）。
 * 正交是平行射线：方向恒定，起点随鼠标在屏幕平面平移。{@link AxiomToolMixin} 已把方向改为正交前向，
 * 这里在**正交工具渲染/动作作用域内**把玩家眼睛替换为当前鼠标对应的平行射线起点
 * （{@link com.theorem.tools.mimic.OrthoView#getRayOrigin()}），使 Gizmo 悬停/拖拽与
 * 直接使用眼睛位置的 Axiom 内置工具（Shape/Slope/Stamp/Lasso/Path 等）在偏心位置也准确。
 *
 * <p>只在 {@link OrthoBridge#isVirtualEyeScoped()} 为真时替换，且只对 Player 生效；
 * 作用域之外（普通游玩、非 Axiom 渲染）一律保持原版行为。
 */
@Mixin(Entity.class)
public abstract class EntityEyePositionMixin {

    @Inject(method = "getEyePosition()Lnet/minecraft/world/phys/Vec3;", at = @At("HEAD"), cancellable = true)
    private void theorem$orthoEye(CallbackInfoReturnable<Vec3> cir) {
        if (((Object) this) instanceof Player && OrthoBridge.isVirtualEyeScoped()) {
            cir.setReturnValue(OrthoBridge.virtualEye());
        }
    }

    @Inject(method = "getEyePosition(F)Lnet/minecraft/world/phys/Vec3;", at = @At("HEAD"), cancellable = true)
    private void theorem$orthoEye(float partialTick, CallbackInfoReturnable<Vec3> cir) {
        if (((Object) this) instanceof Player && OrthoBridge.isVirtualEyeScoped()) {
            cir.setReturnValue(OrthoBridge.virtualEye());
        }
    }
}
