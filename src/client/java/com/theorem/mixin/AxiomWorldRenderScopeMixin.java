package com.theorem.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.moulberry.axiom.hooks.WorldRenderHook;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.theorem.ortho.OrthoBridge;
import org.spongepowered.asm.mixin.Mixin;

/**
 * 正交视图全工具兼容桥：Axiom 世界渲染的"正交虚拟眼睛"作用域。
 *
 * <p>{@code WorldRenderHook.renderHook} 是所有 Axiom 工具世界预览（{@code Tool.render}）、
 * Gizmo 绘制/更新、Placement 预览等的统一入口。这里用 try/finally 包住整个渲染钩子，
 * 让期间对 {@code player.getEyePosition()} 的调用返回当前鼠标对应的正交射线起点
 * （见 {@link EntityEyePositionMixin}），且异常时也能保证作用域退出。
 */
@Mixin(value = WorldRenderHook.class, remap = false)
public abstract class AxiomWorldRenderScopeMixin {

    @WrapMethod(method = "renderHook", remap = false)
    private static void theorem$orthoWorldRenderScope(AxiomWorldRenderContext rc, Operation<Void> original) {
        OrthoBridge.pushVirtualEye();
        try {
            original.call(rc);
        } finally {
            OrthoBridge.popVirtualEye();
        }
    }
}
