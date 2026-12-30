package com.morescript.mixin;

import com.mojang.blaze3d.ProjectionType;
import com.morescript.tools.mimic.OrthoView;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * 正交渲染的 {@link ProjectionType} 接管。
 *
 * <p><b>为什么必须改</b>：{@code ProjectionType} 不映射任何 shader 宏或 uniform
 * （{@code ProjectionType.java:7-8} 只有 {@code vertexSorting} 与 {@code layeringTransform}
 * 两个字段，GPU 只看到 64 字节的 ProjMat），但它驱动两处 CPU 侧排序/分层，
 * 全仓仅两个消费点：
 * <ul>
 *   <li>{@code RenderTypeFeatureRenderer.java:84}
 *       {@code renderType.sortOnUpload() ? RenderSystem.getProjectionType().vertexSorting() : null}
 *       —— 决定上传期四边形排序索引。{@code PERSPECTIVE} 对应
 *       {@code VertexSorting.DISTANCE_TO_ORIGIN}（到原点距离），
 *       {@code ORTHOGRAPHIC} 对应 {@code VertexSorting.ORTHOGRAPHIC_Z}（按视空间 -z 深度）。
 *       正交投影下沿用后者之外的分支，半透明盔甲/实体/物品/信标光束/旗帜/眼睛/
 *       移动方块/文字等 {@code sortOnUpload} 渲染类型的叠加顺序会错乱。</li>
 *   <li>{@code LayeringTransform.java:13,16} —— {@code VIEW_OFFSET_Z_LAYERING}
 *       的 z 分层。{@code PERSPECTIVE} 是 {@code matrix.scale(1 - bias/4096)}（随深度等比缩放），
 *       {@code ORTHOGRAPHIC} 是 {@code matrix.translate(0, 0, bias/512)}（常量平移）。
 *       正交下用错分支等于该分层失效（z-fighting 没被修掉），却把 x/y 缩了约 0.024%。</li>
 * </ul>
 *
 * <p><b>为什么用 {@code ordinal = 0}</b>：{@code GameRenderer.renderLevel} 内<strong>只有一次</strong>
 * {@code setProjectionMatrix}（26.3 里世界渲染那次；另一处 3D 手部/HUD 的已搬到独立的
 * {@code render3dHud(...)}，用 {@code hudProjection} 必须保持透视，不会被本注入命中）。
 * {@code ordinal = 0} 精确锁定世界渲染那一次。
 *
 * <p><b>26.3 迁移说明</b>：{@code RenderSystem.setProjectionMatrix} 的 {@code GpuBufferSlice}
 * 参数换了包——26.2 是 {@code com.mojang.blaze3d.buffers.GpuBufferSlice}，26.3 是
 * {@code com.mojang.renderpearl.api.buffers.GpuBufferSlice}。{@code @At.target} 是字符串描述符，
 * 编译期不检查；若沿用旧包名会 0 命中 → {@code @ModifyArg} 注入失败 → 启动崩溃，故必须同步更新。
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererProjectionTypeMixin {

    @ModifyArg(
        method = "renderLevel",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/systems/RenderSystem;setProjectionMatrix(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lcom/mojang/blaze3d/ProjectionType;)V",
            ordinal = 0
        ),
        index = 1
    )
    private ProjectionType morescript$orthoProjectionType(ProjectionType type) {
        return OrthoView.isActive() ? ProjectionType.ORTHOGRAPHIC : type;
    }
}
