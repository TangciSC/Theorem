package com.theorem.mixin;

import com.moulberry.axiom.editor.CustomImGuiWindowerSdl;
import com.moulberry.axiom.editor.MouseHandledBy;
import com.theorem.ortho.OrthoBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 正交视图全工具兼容桥：鼠标事件同时喂给 ImGui 与 MC Screen。
 *
 * <p>正交控制界面（原版 Screen）负责光标与射线坐标，必须持续收到 MC 的鼠标移动/按键事件；
 * 而 Axiom 工具/ImGui 面板也需要同一批事件。Axiom 的 {@code getMouseHandledBy()} 在
 * {@code wantCaptureMouse == true} 时返回 {@code IMGUI}，导致 {@code processEvent}
 * 把事件消费掉、MC Screen 收不到（坐标冻结、轴 Gizmo 不可点）。
 *
 * <p>因此正交激活且 OrthoViewScreen 打开时，把 {@code IMGUI} 提升为 {@code BOTH}：
 * ImGui 与游戏同时收到鼠标事件（与 Axiom 原生 BOTH 分支完全一致）；面板悬停时的
 * 工具动作仍由 {@code EditorUI} 的主窗口 hover 判定保护（只处理主框架区域）。
 */
@Mixin(value = CustomImGuiWindowerSdl.class, remap = false)
public abstract class AxiomMouseHandledByMixin {

    @Inject(method = "getMouseHandledBy", at = @At("RETURN"), cancellable = true, remap = false)
    private void theorem$orthoMouseBoth(CallbackInfoReturnable<MouseHandledBy> cir) {
        if (OrthoBridge.isOrthoUiActive() && cir.getReturnValue() == MouseHandledBy.IMGUI) {
            cir.setReturnValue(MouseHandledBy.BOTH);
        }
    }
}
