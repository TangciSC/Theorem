package com.morescript.mixin;

import com.morescript.tools.mimic.OrthoView;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 正交视图每帧驱动挂点。
 *
 * <p><b>26.2 迁移说明</b>：原实现注入 {@code LevelRenderer.render} 的 HEAD，
 * 回调签名里能直接拿到 {@link Camera} 实例：
 * <pre>
 * render(SectionRenderDispatcher, DeltaTracker, boolean, Camera, GameRenderer,
 *        Matrix4f, Matrix4f)
 * </pre>
 * 26.2 的渲染管线改成 extract/submit 两阶段后，该方法的参数表变为：
 * <pre>
 * render(GraphicsResourceAllocator, DeltaTracker, boolean, CameraRenderState,
 *        Matrix4fc, GpuBufferSlice, Vector4f, boolean)
 * </pre>
 * <b>{@code Camera} 实例不再出现</b>（换成了已提取好的 {@code CameraRenderState} 快照），
 * 因此无法再从 render 拿到相机对象。
 *
 * <p>改为注入 {@link Camera#extractRenderState(CameraRenderState, DeltaTracker)} 的 HEAD ——
 * 这是 MC 每帧构建相机快照的唯一入口，时机比原挂点更早、且能拿到 {@code this}（Camera 实例），
 * 语义与原实现等价（每帧驱动一次）。
 *
 * <p><b>26.3 迁移说明</b>：{@code extractRenderState} 第 2 参由 26.2 的 {@code float partialTick}
 * 改成了 {@link DeltaTracker}（描述符 {@code (…;F)V} → {@code (…;LDeltaTracker;)V}）。
 * {@code @Inject} 回调必须逐参精确匹配（Mixin 只允许「完全一致」或「零目标参数」两种写法），
 * 否则运行时报 {@code Invalid descriptor ... Expected (…DeltaTracker;)V but found (…F)V}，启动即崩。
 */
@Mixin(Camera.class)
public abstract class OrthoProjectionMixin {

    @Inject(method = "extractRenderState", at = @At("HEAD"))
    private void morescript$orthoRenderHead(CameraRenderState state, DeltaTracker partialTick, CallbackInfo ci) {
        OrthoView.onRenderFrame((Camera) (Object) this);
    }
}
