package com.theorem.mixin;

import com.theorem.tools.mimic.OrthoView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Sodium 兼容（可选依赖）：正交视图激活时关闭 Sodium 的遮挡剔除（occlusion culling）。
 *
 * <p><b>问题</b>：Sodium 0.9.x 的分块可见性由 {@code OcclusionCuller} 从相机所在分区出发、
 * 依据分区遮挡图做 BFS，只有“从相机位置能看到”的分区才会渲染。正交投影没有透视：
 * 画面里有一半（屏幕下方/两侧）是从画板锚点<b>身后</b>观察到的几何（见
 * {@code OrthoCameraCore} 的对称深度范围）。这些分区在 Sodium 的遮挡图里位于相机身后，
 * 即便已经进入正交视锥，也会被遮挡剔除，表现为斜向视角下半屏整片天空/虚空、
 * 地面沿区块边界被“切掉”。
 *
 * <p><b>处理</b>：在正交激活期间把 {@code findVisible(..., useOcclusionCulling, ...)}
 * 的遮挡开关强制为 false。此时 Sodium 对该次剔除按“所有方向可见”处理（初始化连接掩码为
 * 0x3F，不做遮挡图裁剪），仍保留视锥与搜索距离裁剪，因此正交视锥内（含相机身后）的分区
 * 都会进入候选集合。退出正交后恢复 Sodium 原生遮挡剔除。
 *
 * <p><b>配合</b>：仅改这个开关还不够——{@code RenderSectionManager.findBestTree} 仍可能优先选
 * LOCAL 的射线遮挡树；{@link SodiumRenderSectionManagerMixin} 在正交时强制改选包含全部候选
 * 分区的 WIDE 树，并在主线程传参处同步关闭遮挡剔除。
 *
 * <p>目标类来自可选模组 Sodium：用 {@code targets} 字符串声明，编译期不依赖 Sodium；
 * 未安装 Sodium 时 Mixin 仅记录“找不到目标类”并跳过，不影响其余功能。
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.occlusion.OcclusionCuller", remap = false)
public abstract class SodiumOcclusionCullerMixin {

    /**
     * index 为局部变量槽位：实例方法 this 占槽 0，boolean useOcclusionCulling 是第 7 个参数 → 槽 7。
     */
    @ModifyVariable(method = "findVisible", at = @At("HEAD"), argsOnly = true, index = 7, remap = false, require = 0)
    private boolean theorem$orthoNoOcclusionCulling(boolean useOcclusionCulling) {
        return OrthoView.isActive() ? false : useOcclusionCulling;
    }
}
