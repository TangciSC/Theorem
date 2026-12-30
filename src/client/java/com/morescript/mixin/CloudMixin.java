package com.morescript.mixin;

import com.morescript.tools.mimic.OrthoView;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Options;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 正交视图云层控制：俯视角度较大时（renderPitch &gt; 60°）把云层状态替换为 OFF，
 * 避免云层遮挡画板画面；其他情况保持用户设置。
 *
 * <p><b>26.2 迁移说明</b>：原实现 {@code @Redirect} 掉 {@code LevelRenderer.render}
 * 里对 {@code Options.getCloudStatus()} 的调用。但经 {@code javap -c} 确认，
 * 26.2 的 {@code LevelRenderer} 已<b>不再调用该方法</b> —— 云状态改为在 extract 阶段
 * 预取到 {@code OptionsRenderState.cloudStatus} 字段，render 里读的是字段：
 * <pre>
 * 431: getfield  #353  // Field .../state/OptionsRenderState.cloudStatus:Lnet/minecraft/client/CloudStatus;
 * </pre>
 * 原 {@code @Redirect} 目标消失。
 *
 * <p>改为直接注入 {@link Options#getCloudStatus()} 的 RETURN —— 等价于原语义
 * （拦截取值结果），且不依赖调用点位置，对 extract 阶段同样生效。
 */
@Mixin(Options.class)
public abstract class CloudMixin {

    @Inject(method = "getCloudStatus", at = @At("RETURN"), cancellable = true)
    private void morescript$orthoCloud(CallbackInfoReturnable<CloudStatus> cir) {
        if (OrthoView.isActive() && OrthoView.getRenderPitch() > 60f) {
            cir.setReturnValue(CloudStatus.OFF);
        }
    }
}
