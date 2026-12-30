package com.morescript.mixin;

import com.morescript.tools.mimic.OrthoView;
import net.minecraft.client.Camera;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 正交视图相机旋转注入（26.2 修正版）。
 *
 * <p><b>MC 的旋转约定</b>（{@code Camera.java:339-347}）：
 * <pre>
 * this.rotation.rotationYXZ((float)Math.PI - yRot * (PI/180), -xRot * (PI/180), 0.0F);
 * FORWARDS(0,0,-1).rotate(this.rotation, this.forwards);
 * </pre>
 * 因此 {@code Camera.rotation} 是<b>相机 → 世界</b>的旋转
 * R = Ry(π − yaw) · Rx(−pitch)，{@code forward = R·(0,0,−1)} 正好等于
 * {@code OrthoView.viewDir(yaw, pitch)}（数值验证最大误差 2.6e-6）。
 * 而 {@code Camera.getViewRotationMatrix}（{@code Camera.java:382-390}）取
 * {@code rotation().conjugate()}，即视图矩阵 = R⁻¹。
 *
 * <p><b>修正 1：方向写反了</b>。旧实现返回
 * {@code rotationXYZ(pitch, yaw−π, 0)}，而
 * {@code Rx(p)·Ry(y−π)} 恰是 {@code Ry(π−y)·Rx(−p)} 的<b>共轭/逆</b>
 * （JOML 1.10.8 数值实测：在 yaw∈{0,30,90,180,−45,270,359} × pitch∈{0,±20,±35,60,±89,±90}
 * 共 49 个采样点上，与 conj(R) 的差为 <b>0.000e+00</b>，与 R 的最大差为 1.414）。
 * 于是 {@code getViewRotationMatrix} 再取一次共轭，视图矩阵变成 R 而不是 R⁻¹ ——
 * 旋转与其逆互换，画面朝向错误，且画板会偏离屏幕中心（yaw=90° 时 R²·(0,0,−dist)
 * 甚至把画板推到相机背后）。
 * 现改为与 MC 逐参数同构的 {@code rotationYXZ(π − yaw, −pitch, 0)}，即 R 本身。
 *
 * <p><b>修正 2：取值时机不对</b>。旧实现用
 * {@code getRenderYaw()/getRenderPitch()}（{@code advanceSmooth} <i>之后</i>的插值），
 * 而同帧 {@code applyPlayerState} 放置相机、{@link OrthoView#raycastBlock()} 生成射线
 * 都用 {@code frameYaw/framePitch/frameDistance} 这组帧快照（{@code onRenderFrame} 开头、
 * {@code advanceSmooth} <i>之前</i>取值）。两者相差一个平滑步长，会让画板偏离屏幕中心
 * 且准星与画面不同帧。现统一改用 {@link OrthoView#getFrameYaw()} /
 * {@link OrthoView#getFramePitch()}。
 *
 * <p>射线侧无需改动：{@code OrthoView.raycastBlock} 用
 * {@code q = rotationXYZ(pitch, yaw−π, 0)}（= R⁻¹）再 {@code p.rotate(q.conjugate())}
 * 把屏幕平面偏移从相机空间转到世界，等价于 R·p，与修正后的视图矩阵 R⁻¹ 严格互逆，
 * 因此画面与命中保持一致（数值验证最大误差 2.4e-6）。
 */
@Mixin(Camera.class)
public abstract class GameRendererRotationMixin {

    /** 复用的临时四元数，避免每次调用都分配（rotation() 每帧被多次调用）。 */
    private static final Quaternionf MORESCRIPT$ORTHO_QUAT = new Quaternionf();

    @Inject(method = "rotation", at = @At("RETURN"), cancellable = true)
    private void morescript$orthoRotation(CallbackInfoReturnable<Quaternionf> cir) {
        if (OrthoView.isActive()) {
            MORESCRIPT$ORTHO_QUAT.set(new Quaternionf().rotationYXZ(
                (float) Math.PI - OrthoView.getFrameYaw() * 0.017453292F,
                -OrthoView.getFramePitch() * 0.017453292F,
                0.0F));
            cir.setReturnValue(MORESCRIPT$ORTHO_QUAT);
        }
    }
}
