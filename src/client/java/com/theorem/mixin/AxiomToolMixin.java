package com.theorem.mixin;

import com.moulberry.axiom.RayCaster;
import com.moulberry.axiom.editor.EditorUI;
import com.moulberry.axiom.tools.Tool;
import com.theorem.ortho.OrthoBridge;
import com.theorem.tools.mimic.OrthoView;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 正交视图全工具兼容桥：Axiom {@link Tool} 静态入口。
 *
 * <p>Axiom 的 {@code Tool.getLookDirection()} / {@code raycastBlock()} / {@code cancelUsing()}
 * 都以 {@code Minecraft.gui.screen() != null} 为门控。正交控制界面 {@code OrthoViewScreen}
 * 本身是原版 Screen，因此正交下这些方法全部失效（33 个工具类引用 raycastBlock、
 * 23 个引用 cancelUsing）。这里在正交激活时改为：
 * <ul>
 *   <li>视线方向 = 正交前向（所有像素相同）；</li>
 *   <li>方块命中 = {@link OrthoView#raycastBlock(boolean, boolean, boolean)} 平行射线；</li>
 *   <li>{@code cancelUsing()} 去掉 screen 判断（保留 level/player/EditorUI 检查）。</li>
 * </ul>
 *
 * <p>{@code Tool} 是接口，故使用接口 Mixin；{@code remap = false}（Axiom 非 MC 类）。
 */
@Mixin(value = Tool.class, remap = false)
public interface AxiomToolMixin {

    @Inject(method = "getLookDirection", at = @At("HEAD"), cancellable = true, remap = false)
    private static void theorem$orthoLookDirection(CallbackInfoReturnable<Vec3> cir) {
        if (OrthoView.isActive()) {
            OrthoBridge.clearMouseSample();
            // 保留 Axiom "光标在面板上时无有效视线" 的语义
            cir.setReturnValue(OrthoBridge.isHoveringOrthoViewport() ? OrthoView.getViewDirection() : null);
        }
    }

    @Inject(
        method = "raycastBlock()Lcom/moulberry/axiom/RayCaster$RaycastResult;",
        at = @At("HEAD"),
        cancellable = true,
        remap = false
    )
    private static void theorem$orthoRaycast(CallbackInfoReturnable<RayCaster.RaycastResult> cir) {
        if (OrthoView.isActive() && OrthoBridge.isHoveringOrthoViewport()) {
            OrthoBridge.clearMouseSample();
            cir.setReturnValue(OrthoView.raycastBlock());
        }
    }

    @Inject(
        method = "raycastBlock(ZZZ)Lcom/moulberry/axiom/RayCaster$RaycastResult;",
        at = @At("HEAD"),
        cancellable = true,
        remap = false
    )
    private static void theorem$orthoRaycast(boolean includeSelection, boolean includeNonSolid, boolean includeFluids,
                                             CallbackInfoReturnable<RayCaster.RaycastResult> cir) {
        if (OrthoView.isActive() && OrthoBridge.isHoveringOrthoViewport()) {
            OrthoBridge.clearMouseSample();
            cir.setReturnValue(OrthoView.raycastBlock(includeSelection, includeNonSolid, includeFluids));
        }
    }

    @Inject(method = "cancelUsing", at = @At("HEAD"), cancellable = true, remap = false)
    private static void theorem$orthoCancelUsing(CallbackInfoReturnable<Boolean> cir) {
        if (OrthoView.isActive()) {
            Minecraft mc = Minecraft.getInstance();
            cir.setReturnValue(mc.level == null || mc.player == null || !EditorUI.isEnabled());
        }
    }
}
