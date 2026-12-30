package com.morescript.mixin;

import com.morescript.tools.mimic.OrthoView;
import net.minecraft.client.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * 正交视图相机稳定:正交模式下 Camera.moveBy 的水平 X/Z 偏移清零,
 * 防止玩家物理移动(推挤/惯性)造成画面水平抖动(参考 OrthoCamera)。
 */
@Mixin(Camera.class)
public abstract class CameraOrthoMixin {

    @ModifyVariable(method = "move", at = @At("HEAD"), index = 1, argsOnly = true)
    private float morescript$moveByHeadX(float value) {
        return OrthoView.isActive() ? 0.0F : value;
    }

    @ModifyVariable(method = "move", at = @At("HEAD"), index = 3, argsOnly = true)
    private float morescript$moveByHeadZ(float value) {
        return OrthoView.isActive() ? 0.0F : value;
    }
}
