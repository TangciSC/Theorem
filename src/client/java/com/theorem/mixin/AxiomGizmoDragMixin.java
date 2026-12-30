package com.theorem.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.moulberry.axiom.gizmo.Gizmo;
import com.moulberry.axiom.gizmo.GizmoTarget;
import com.theorem.ortho.OrthoBridge;
import com.theorem.tools.mimic.OrthoView;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 正交视图全工具兼容桥：Gizmo 中心拖拽(Move3D)的正交深度。
 *
 * <p>{@code Gizmo.calculateAxisTarget} 为 Move3D 记录的是"相机眼睛到目标的三维距离"，
 * 拖拽时用 {@code virtualEye + lookDirection * distance} 计算新位置。透视模式下方向指向目标，
 * 三维距离恰好落在目标上；正交模式下方向恒为视图前向，若仍用三维距离，屏幕边缘处
 * 侧向偏移会让目标沿深度方向"漂移"（离屏中心越远越明显，首次按住左键就会跳）。
 *
 * <p>正交下改为记录"目标沿视图前向到虚拟眼睛的深度"，拖拽时目标保持在原深度平面内
 * 随鼠标平移，符合 Blender 正交视图的平面拖拽语义。
 */
@Mixin(value = Gizmo.class, remap = false)
public abstract class AxiomGizmoDragMixin {

    @Shadow
    private Vec3 targetPositionVec;
    @Shadow
    private Vec3 offsetFromBlockPos;

    @ModifyReturnValue(method = "calculateAxisTarget", at = @At("RETURN"), remap = false)
    private GizmoTarget theorem$orthoMove3DDepth(GizmoTarget original) {
        if (original instanceof GizmoTarget.Move3D && OrthoBridge.isVirtualEyeScoped()) {
            Vec3 targetPos = targetPositionVec.add(offsetFromBlockPos);
            Vec3 forward = OrthoView.getViewDirection();
            float depth = (float) targetPos.subtract(OrthoView.getRayOrigin()).dot(forward);
            if (depth > 0.0F) {
                return new GizmoTarget.Move3D(depth);
            }
        }
        return original;
    }
}
