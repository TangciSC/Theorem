package com.theorem.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.moulberry.axiom.RayCaster;
import com.theorem.ortho.OrthoBridge;
import com.theorem.ortho.OrthoSelectionRender;
import com.theorem.tools.mimic.OrthoView;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;
import org.spongepowered.asm.mixin.Mixin;

/**
 * 正交视图全工具兼容桥：多采样工具（Lasso / Path / 画笔 pather）的逐采样射线起点。
 *
 * <p>Axiom 的射线模型是"一个眼睛 + 每个鼠标像素一个方向"。正交下方向相同（视图前向），
 * 但**每个像素的射线原点不同**（相机位置 + 屏幕平面偏移）。{@code PendingLassoSelect}、
 * {@code ToolPather*}、{@code AsyncToolPathProvider} 都是先取一个 {@code start = entity.getEyePosition()}，
 * 再对多个采样鼠标坐标调用 {@code EditorUI.getMouseLookVector(...)} 并 {@code RayCaster.raycast(...)}。
 * 若只替换眼睛，所有采样会共用当前鼠标那一条射线（Lasso 选区坍塌、Path/笔刷插值退化）。
 *
 * <p>桥接方式：{@link AxiomEditorInputMixin} 在 getter 中记录采样坐标（原始窗口坐标 / NDC），
 * 这里在 {@code RayCaster.raycast} 入口把"当前鼠标眼睛（可沿前向偏移，如 Lasso 的 depth offset）"
 * 替换为"采样像素对应的正交起点"，方向统一为正交前向。其它来源的 RayCaster 调用（没有采样记录
 * 或起点不在正交眼睛射线上）原样放行。
 *
 * <p>正交选区渲染（仅正交渲染）启用时，非选区工具的射线改走选区内的体素 DDA
 * （{@link OrthoSelectionRender#raycastInClip}）：只命中选区盒内、沿射线方向最近的方块。
 * 选区工具自身不做限制，以便在功能开启时仍能重新框选；未启用时完全保持原 RayCaster 行为。
 */
@Mixin(value = RayCaster.class, remap = false)
public abstract class AxiomRayCasterOrthoMixin {

    @WrapMethod(
        method = "raycast(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/Vec3;ZZZ)Lcom/moulberry/axiom/RayCaster$RaycastResult;",
        remap = false
    )
    private static RayCaster.RaycastResult theorem$orthoRayVec3(Level level, Vec3 start, Vec3 view,
                                                                boolean includeSelection, boolean includeFluids,
                                                                boolean includeNonSolid,
                                                                Operation<RayCaster.RaycastResult> original) {
        OrthoBridge.PendingRay adjusted = OrthoBridge.resolvePendingOrthoRay(start);
        Vec3 origin = adjusted != null ? adjusted.origin() : start;
        Vec3 direction = adjusted != null ? adjusted.direction() : view;
        boolean clip = OrthoView.isActive() && OrthoSelectionRender.shouldRestrictPicking();
        if (clip) {
            return OrthoSelectionRender.raycastInClip(level, origin, direction,
                includeSelection, includeFluids, includeNonSolid);
        }
        return original.call(level, origin, direction, includeSelection, includeFluids, includeNonSolid);
    }

    @WrapMethod(
        method = "raycast(Lnet/minecraft/world/level/Level;Lorg/joml/Vector3d;Lorg/joml/Vector3d;ZZZ)Lcom/moulberry/axiom/RayCaster$RaycastResult;",
        remap = false
    )
    private static RayCaster.RaycastResult theorem$orthoRayVec3d(Level level, Vector3d start, Vector3d view,
                                                                 boolean includeSelection, boolean includeFluids,
                                                                 boolean includeNonSolid,
                                                                 Operation<RayCaster.RaycastResult> original) {
        OrthoBridge.PendingRay adjusted = OrthoBridge.resolvePendingOrthoRay(
            new Vec3(start.x, start.y, start.z));
        Vec3 origin = adjusted != null ? adjusted.origin() : new Vec3(start.x, start.y, start.z);
        Vec3 direction = adjusted != null ? adjusted.direction() : new Vec3(view.x, view.y, view.z);
        boolean clip = OrthoView.isActive() && OrthoSelectionRender.shouldRestrictPicking();
        if (clip) {
            return OrthoSelectionRender.raycastInClip(level, origin, direction,
                includeSelection, includeFluids, includeNonSolid);
        }
        return original.call(level,
            new Vector3d(origin.x, origin.y, origin.z), new Vector3d(direction.x, direction.y, direction.z),
            includeSelection, includeFluids, includeNonSolid);
    }
}
