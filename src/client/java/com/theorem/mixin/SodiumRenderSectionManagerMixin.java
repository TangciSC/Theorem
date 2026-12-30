package com.theorem.mixin;

import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.CullType;
import net.caffeinemc.mods.sodium.client.render.chunk.occlusion.SectionTree;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import com.theorem.tools.mimic.OrthoView;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;

/**
 * Sodium 兼容（可选依赖）：在主线程创建正交剔除任务前就关闭遮挡剔除。
 *
 * <p>Sodium 0.9.x 的 {@code RenderSectionManager.prepareRenderTrees(viewport, fog, useOcclusionCulling)}
 * 由渲染线程调用，再把该布尔值交给异步 {@code CullTask}（最终进入
 * {@code OcclusionCuller.findVisible(..., useOcclusionCulling, ...)}）。
 * {@link SodiumOcclusionCullerMixin} 会在异步线程按正交状态再兜底一次；这里在主线程直接改传参，
 * 不依赖异步线程对 {@link OrthoView#isActive()} 的可见性时序，也保证进入/退出正交时缓存的分区树
 * 不再按旧的遮挡模式生成。
 *
 * <p><b>为什么还必须固定选宽树</b>：仅把 {@code useOcclusionCulling} 置 false 仍不够。Sodium 0.9.3
 * 的 {@code findBestTree} 会优先取 LOCAL / REGULAR 树；LOCAL 树（{@code RayOcclusionSectionTree}）
 * 在收集分区时仍从相机做射线遮挡测试（{@code visitTestVisible}），而 REGULAR/LOCAL 路径还受
 * {@code intersectSlopes} 限制。正交视图能直接看到相机<b>身后/下方</b>（对称深度）的几何，这些
 * 分区会被上述“从相机出发的可见性”优化排除；若渲染列表继续优先采用被裁剪过的 LOCAL 树，
 * 仍可能把正交视图中合法可见的分区裁掉，表现为屏幕下方沿分区边界阶梯状缺失、露出天空。
 * 正交期间这里强制返回未做遮挡裁剪的 WIDE 树（{@code TaskCollectingTree}）；它由
 * {@code findVisible} 在 {@code useOcclusionCulling=false} 时收集视锥/搜索距离内全部分区。
 * 非正交时完全保持 Sodium 原逻辑。
 *
 * <p>目标类来自可选模组 Sodium：用 {@code targets} 字符串声明，编译期不依赖 Sodium。
 * {@code require = 0} 允许 Sodium 未来版本调整签名时静默跳过（此时仍有异步层兜底）。
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager", remap = false)
public abstract class SodiumRenderSectionManagerMixin {

    @Shadow
    @Final
    private int renderDistance;

    @Shadow
    @Final
    private Map<CullType, SectionTree> cullResults;

    /**
     * 实例方法参数槽位：this=0、viewport=1、fogParameters=2、boolean useOcclusionCulling=3。
     * {@code argsOnly = true} 且 index 取局部变量槽位（Mixin 的约定）。
     */
    @ModifyVariable(
        method = "prepareRenderTrees(Lnet/caffeinemc/mods/sodium/client/render/viewport/Viewport;"
            + "Lnet/caffeinemc/mods/sodium/client/util/FogParameters;Z)V",
        at = @At("HEAD"), argsOnly = true, index = 3, remap = false, require = 0
    )
    private boolean theorem$orthoNoOcclusionCulling(boolean useOcclusionCulling) {
        return OrthoView.isActive() ? false : useOcclusionCulling;
    }

    /**
     * 正交时强制使用 WIDE 树。WIDE 的搜索距离是 {@code getRenderDistance()}（不受雾剔除影响），
     * 因此以 {@code renderDistance * 16} 校验其有效性；相机移动超过其 BFS 宽度或树尚未构建时返回原结果。
     */
    @Inject(method = "findBestTree", at = @At("RETURN"), cancellable = true, remap = false, require = 0)
    private void theorem$orthoUseWideTree(Viewport viewport, FogParameters fogParameters,
                                          CallbackInfoReturnable<SectionTree> cir) {
        if (!OrthoView.isActive()) return;
        SectionTree wide = this.cullResults.get(CullType.WIDE);
        if (wide != null && wide.isValidFor(viewport, this.renderDistance * 16.0F)) {
            cir.setReturnValue(wide);
        }
    }
}
