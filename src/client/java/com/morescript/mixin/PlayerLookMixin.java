package com.morescript.mixin;

import com.morescript.tools.mimic.OrthoView;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 正交视图输入接管:吞掉鼠标视角旋转(26.2 里该方法名为 turn,原 Yarn 名 changeLookDirection),
 * 防止正交视角被鼠标转动(正交期间由中键轨道旋转接管);编辑器模式由 movementControls=none 覆盖。
 */
@Mixin(Entity.class)
public abstract class PlayerLookMixin {

    @Inject(method = "turn", at = @At("HEAD"), cancellable = true)
    private void morescript$lockLook(double cursorDeltaX, double cursorDeltaY, CallbackInfo ci) {
        if (OrthoView.isActive()) {
            ci.cancel();
        }
    }
}
