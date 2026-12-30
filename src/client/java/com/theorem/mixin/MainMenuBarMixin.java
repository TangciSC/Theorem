package com.theorem.mixin;

import com.moulberry.axiom.editor.windows.MainMenuBar;
import com.theorem.ide.TheoremMenuEntry;
import com.theorem.misc.MiscMenu;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = MainMenuBar.class, remap = false)
public class MainMenuBarMixin {

    @Inject(method = "render", at = @At(value = "INVOKE", target = "Limgui/moulberry92/ImGui;endMainMenuBar()V", shift = At.Shift.BEFORE), remap = false)
    private static void beforeEndMainMenuBar(CallbackInfo ci) {
        TheoremMenuEntry.render();
        // 「杂项操作」：紧跟在 Theorem 右侧的第二个顶层菜单，
        // 作为后续实用功能的容器（功能登记见 com.theorem.misc.MiscActions）。
        MiscMenu.render();
    }
}
