package com.theorem.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.moulberry.axiom.editor.EditorUI;
import com.theorem.ortho.OrthoBridge;
import com.theorem.tools.mimic.OrthoView;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 正交视图全工具兼容桥：Axiom {@link EditorUI} 输入门控与鼠标视线。
 *
 * <p>已核实（Axiom 6.1.5 反编译）：
 * <ul>
 *   <li>{@code drawOverlayInternal} 内有 3 处 {@code Gui.screen()}：前两处是加载界面判断，
 *       第 3 处（ordinal = 2）是主框架输入门控：有 Screen 时调用
 *       {@code setNextFrameWantCaptureMouse(false)}，而不调用 {@code handleScroll()} /
 *       {@code handleBasicInputs()}（LEFT_MOUSE / RIGHT_MOUSE / PICK_BLOCK 等全部不派发）。</li>
 *   <li>正交控制界面只负责光标/坐标，不应阻断工具输入 → 让第 3 处把 OrthoViewScreen 视作 null。</li>
 *   <li>滚轮语义改为：滚轮 = 工具滚轮、Shift+滚轮 = 正交缩放（由 OrthoViewScreen 统一派发），
 *       因此正交下取消 {@code handleScroll()}，避免重复派发和相机前后移动。</li>
 *   <li>直接调用 {@code getForwardsVectorRaw}/{@code getMouseForwardsVector} 的工具
 *       （Lasso / Path 等）在正交下改为正交前向；起点由虚拟眼睛负责。</li>
 * </ul>
 */
@Mixin(value = EditorUI.class, remap = false)
public abstract class AxiomEditorInputMixin {

    /**
     * 主框架输入分支：正交 Screen 对 Axiom 透明（走"无 Screen"分支）。
     * 注意：前两处 Gui.screen() 是加载界面判断，必须保持原样，故 ordinal = 2。
     */
    @ModifyExpressionValue(
        method = "drawOverlayInternal",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/gui/Gui;screen()Lnet/minecraft/client/gui/screens/Screen;",
            ordinal = 2
        ),
        remap = false
    )
    private static Screen theorem$orthoScreenTransparent(Screen original) {
        return OrthoBridge.effectiveAxiomScreen(original);
    }

    /** 正交下滚轮改由 OrthoViewScreen 派发（工具滚轮 / Shift+缩放），关闭 Axiom 原生相机滚轮路径。 */
    @Inject(method = "handleScroll", at = @At("HEAD"), cancellable = true, remap = false)
    private static void theorem$skipScrollInOrtho(CallbackInfo ci) {
        if (OrthoBridge.isOrthoUiActive()) {
            ci.cancel();
        }
    }

    /** 正交下直接调用者（PendingLassoSelect / Path 等）获得正交前向而非透视反投影方向。 */
    @Inject(method = "getForwardsVectorRaw", at = @At("HEAD"), cancellable = true, remap = false)
    private static void theorem$orthoForwardsRaw(float x, float y, CallbackInfoReturnable<Vec3> cir) {
        if (OrthoView.isActive()) {
            if (x >= -1.0F && x <= 1.0F && y >= -1.0F && y <= 1.0F) {
                OrthoBridge.recordNdcSample(x, y);
                cir.setReturnValue(OrthoBridge.orthoForwardsInCameraSpace());
            } else {
                cir.setReturnValue(null);
            }
        }
    }

    /** 见 {@link #theorem$orthoForwardsRaw(float, float)}；覆盖无参/带参 getMouseLookVector 的上游。 */
    @Inject(
        method = "getMouseForwardsVector(FF)Lnet/minecraft/world/phys/Vec3;",
        at = @At("HEAD"),
        cancellable = true,
        remap = false
    )
    private static void theorem$orthoMouseForwards(float mouseX, float mouseY, CallbackInfoReturnable<Vec3> cir) {
        if (OrthoView.isActive()) {
            // 与 Axiom 原生 getMouseForwardsVector 的有效性一致：光标必须在主框架/相机移动中
            if (OrthoBridge.isHoveringOrthoViewport()) {
                OrthoBridge.recordMouseSample(mouseX, mouseY);
                cir.setReturnValue(OrthoBridge.orthoForwardsInCameraSpace());
            } else {
                cir.setReturnValue(null);
            }
        }
    }

    /**
     * 直接返回正交世界前向。Lasso（PendingLassoSelect）、Path（ToolPather*）等会经
     * getMouseLookVector / getMouseLookVectorFromForwards 取方向；正交下所有像素方向相同，
     * 不必依赖 lastViewQuaternion 的帧时序，直接返回本帧正交前向最准确。
     * （起点偏移由正交虚拟眼睛负责。）
     */
    @Inject(method = "getMouseLookVectorFromForwards", at = @At("HEAD"), cancellable = true, remap = false)
    private static void theorem$orthoLookFromForwards(Vec3 forwards, CallbackInfoReturnable<Vec3> cir) {
        if (OrthoView.isActive()) {
            // 保留 forwards == null 时的 null 语义（调用方以此判断"光标是否有效"）
            cir.setReturnValue(forwards == null ? null : OrthoView.getViewDirection());
        }
    }
}
