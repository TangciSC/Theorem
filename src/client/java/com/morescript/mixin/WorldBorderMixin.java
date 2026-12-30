package com.morescript.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.morescript.tools.mimic.OrthoView;
import net.minecraft.client.renderer.WorldBorderRenderer;
import net.minecraft.client.renderer.state.level.WorldBorderRenderState;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 正交视图世界边界隐藏：正交模式（尤其 ZX 俯视）下取消世界边界框线渲染，
 * 避免边界线遮挡画板画面。
 *
 * <p><b>26.3 迁移说明</b>：{@code WorldBorderRenderer.render} 再次改签名——
 * 渲染管线从 blaze3d 迁到 renderpearl 后，命令提交改为显式传 {@link RenderPass}：
 * <pre>
 * 26.2: render(WorldBorderRenderState, Vec3, double, double)
 * 26.3: render(WorldBorderRenderState, RenderPass, Vec3, double)
 * </pre>
 * {@code @Inject} 的回调参数必须与目标方法<b>逐参精确匹配</b>（Mixin 只允许「完全一致」或
 * 「零目标参数」两种写法），否则运行时报
 * {@code Invalid descriptor ... Expected (WorldBorderRenderState;RenderPass;Vec3;D)V but found (...Vec3;DD)V}，
 * 而 {@code required=true} + {@code defaultRequire=1} 会让它直接变成启动崩溃。
 */
@Mixin(WorldBorderRenderer.class)
public abstract class WorldBorderMixin {

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void morescript$orthoHideBorder(WorldBorderRenderState state, RenderPass pass,
                                            Vec3 vec3d, double d, CallbackInfo ci) {
        if (OrthoView.isActive()) {
            ci.cancel();
        }
    }
}
