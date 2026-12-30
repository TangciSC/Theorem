package com.theorem.mixin;

import com.moulberry.axiom.tools.magic_select.MagicSelectTool;
import com.theorem.ortho.OrthoSelectionUi;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Axiom Magic Select 选区工具选项面板：追加“仅正交渲染”按钮。 */
@Mixin(value = MagicSelectTool.class, remap = false)
public abstract class MagicSelectOrthoRenderButtonMixin {

    @Inject(method = "displayImguiOptions", at = @At("TAIL"), remap = false)
    private void theorem$orthoSelectionRenderButton(CallbackInfo ci) {
        OrthoSelectionUi.renderButton();
    }
}
