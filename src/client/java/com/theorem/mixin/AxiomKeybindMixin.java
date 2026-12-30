package com.theorem.mixin;

import com.moulberry.axiom.editor.keybinds.Keybind;
import com.theorem.ortho.OrthoBridge;
import com.theorem.tools.mimic.OrthoView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 正交视图全工具兼容桥：屏蔽与正交导航冲突的 Axiom 键位。
 *
 * <p>Axiom 默认键位中 ROTATE_CAMERA = 左键、ARCBALL_CAMERA = Ctrl+左键、PAN_CAMERA = Ctrl+右键、
 * CROSSHAIR_CAMERA = 右键、PICK_BLOCK = 中键、ADJUST_RADIUS = Ctrl+中键。
 * 正交已用中键拖拽做轨道旋转、左/右键做工具动作，若不屏蔽，恢复 EditorUI 输入后
 * 每次点击都会同时启动 Axiom 相机/拾取/半径调整。这里仅在正交激活时令这些绑定的
 * {@code isPressed} 返回 false；退出正交即恢复。
 */
@Mixin(value = Keybind.class, remap = false)
public abstract class AxiomKeybindMixin {

    @Inject(method = "isPressed", at = @At("HEAD"), cancellable = true, remap = false)
    private void theorem$suppressOrthoConflict(boolean repeat, CallbackInfoReturnable<Boolean> cir) {
        if (OrthoView.isActive() && OrthoBridge.isOrthoSuppressedKeybind((Keybind) (Object) this)) {
            cir.setReturnValue(false);
        }
    }
}
