package com.theorem.mixin;

import com.moulberry.axiom.gizmo.Gizmo;
import com.theorem.ortho.OrthoBridge;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * 正交视图全工具兼容桥：Gizmo 尺寸/命中盒缩放与"虚拟眼睛"解耦。
 *
 * <p>Axiom 的 {@code Gizmo.getDistanceMultiplier(Vec3 cameraPosition)} 用"相机到 Gizmo 的距离 / 20"
 * 决定 Gizmo 的世界尺寸与命中盒大小：渲染时传入 {@code rc.position()}（真实相机位置），
 * 命中检测时传入 {@code player.getEyePosition()}。正交桥把作用域内的 {@code getEyePosition()}
 * 换成了随鼠标平移的虚拟眼睛；若不做处理，命中盒会按"虚拟眼睛到目标"的距离放大，
 * 与渲染尺寸不一致（越靠屏幕边缘偏差越大）。
 *
 * <p>因此在正交虚拟眼睛作用域内，把该方法的相机位置参数统一替换为真实相机位置：
 * 渲染与命中检测使用同一距离基准，其它位置（如 {@code Move3D.distance} 的拖拽深度、
 * 射线起点）仍保留虚拟眼睛。
 */
@Mixin(value = Gizmo.class, remap = false)
public abstract class AxiomGizmoScaleMixin {

    @ModifyVariable(method = "getDistanceMultiplier", at = @At("HEAD"), argsOnly = true, remap = false)
    private Vec3 theorem$orthoGizmoDistanceBase(Vec3 cameraPosition) {
        if (OrthoBridge.isVirtualEyeScoped()) {
            return OrthoBridge.actualCameraPosition();
        }
        return cameraPosition;
    }
}
