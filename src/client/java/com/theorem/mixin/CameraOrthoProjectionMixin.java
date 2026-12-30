package com.theorem.mixin;

import com.theorem.tools.mimic.OrthoView;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 正交投影接管 —— 26.2 的<b>正确</b>注入点（两条链路都必须改，缺一不可）。
 *
 * <p><b>为什么不能像旧实现那样改 {@code LevelRenderer.render} 的参数</b>：
 * 26.2 的 {@code GameRenderer.renderLevel} 在 {@code GameRenderer.java:563} 调
 * {@code levelRenderer.render(..., cameraState, modelViewMatrix, ...)}，其中
 * index 4 是 {@code modelViewMatrix = cameraState.viewRotationMatrix}（{@code GameRenderer.java:531}
 * 取值），即<b>视图矩阵</b>；它在 {@code LevelRenderer.java:172} 被
 * {@code modelViewStack.mul(modelViewMatrix)} 乘进全局 ModelView 栈，
 * 而 {@code LevelRenderer} 内部<b>从不</b>调用 {@code setProjectionMatrix}。
 * 旧实现把正交<i>投影</i>矩阵塞进那个参数，等于污染 ModelView 栈，
 * 会让实体/粒子/天空/云/天气/世界边界全部错乱（地形因走
 * {@code LevelRenderer.java:211} 的 {@code cameraState.viewRotationMatrix} 而侥幸不受影响）。
 *
 * <p><b>投影链路的两个真值来源</b>
 * <ol>
 *   <li><b>渲染</b>：{@code GameRenderer.java:533}
 *       {@code Matrix4f projectionMatrix = new Matrix4f(cameraState.projectionMatrix)}
 *       → {@code :555} {@code RenderSystem.setProjectionMatrix(
 *       levelProjectionMatrixBuffer.getBuffer(projectionMatrix), ProjectionType.PERSPECTIVE)}。
 *       所以只要覆写 {@code cameraState.projectionMatrix}，世界渲染（含 Sodium，
 *       它是在 {@code getBuffer} 调用前抄走参数的）就会跟着变正交。</li>
 *   <li><b>剔除</b>：{@code Camera.java:106}
 *       {@code prepareCullFrustum(..., createProjectionMatrixForCulling(), ...)}，
 *       而 {@code createProjectionMatrixForCulling()}（{@code Camera.java:179-189}）
 *       <b>硬编码透视</b>，与 {@code Camera.projection} 字段完全无关。
 *       它经 {@code Camera.java:132 → cameraState.cullFrustum} 一路驱动
 *       {@code LevelExtractor.java:130/175/201} 与 {@code SectionOcclusionGraph} 的可见集筛选。
 *       不一起改，大正交视口下区块/实体/粒子会被透视锥整块剔除。</li>
 * </ol>
 *
 * <p><b>时序说明</b>：{@code Camera.update()} 先跑（内含剔除矩阵），
 * {@code extractRenderState} 后跑（内含渲染矩阵）。剔除矩阵因此只能用上一帧的
 * 视口尺寸，故 {@code OrthoView.createCullOrthoMatrix()} 在渲染尺寸上乘
 * {@code OrthoCameraCore.CULL_PADDING} 留出余量，避免缩放动画中边缘缺块。
 * 深度参数（近/远平面与反向 Z）两个矩阵<b>完全一致</b>。
 */
@Mixin(Camera.class)
public abstract class CameraOrthoProjectionMixin {

    /**
     * 世界渲染投影：覆写相机快照中的投影矩阵。
     *
     * <p>{@code extractRenderState} 内部顺序为
     * {@code state.projectionMatrix ← projection.getMatrix(...)}（{@code Camera.java:134}）
     * → {@code state.viewRotationMatrix ← getViewRotationMatrix(...)}（{@code :135}），
     * 取 {@code TAIL} 可确保覆写发生在原写入之后、且方法返回前。
     * 用帧快照尺寸（{@code OrthoView.getFrameDistance()}）与
     * {@code applyPlayerState} 放置相机、{@link OrthoView#raycastBlock()} 生成射线所用的
     * 尺寸严格同源，保证画面与命中一致。
     */
    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void theorem$orthoRenderProjection(CameraRenderState state, DeltaTracker partialTick, CallbackInfo ci) {
        if (!OrthoView.isActive()) return;
        state.projectionMatrix.set(OrthoView.createRenderOrthoMatrix());
    }

    /**
     * 视锥剔除投影：把硬编码的透视矩阵换成与渲染同源的正交矩阵。
     *
     * <p>{@code createProjectionMatrixForCulling()} 是 private、无参、无字段依赖，
     * 返回一个 {@code new Matrix4f()} 后直接 {@code perspective(...)}，全仓唯一调用者
     * 就是 {@code Camera.update()}。因此在 {@code HEAD} 处直接返回正交矩阵即可整条链路生效
     * （{@code Camera → Frustum → cameraState.cullFrustum → LevelExtractor → SectionOcclusionGraph}）。
     *
     * <p><b>为什么必须在 HEAD 而不是 RETURN</b>：Sodium 也在这个方法上注入 RETURN
     * （{@code CameraMixin.editMatrix}，用于处理传送门/反胃旋转）。同一 RETURN 点上的多个回调
     * 按 Mixin 应用顺序串联；若排在它之后，它一旦通过返回值短路（例如存在屏幕旋转效果），
     * 后面的 RETURN 回调就得不到执行机会。实机对比中曾出现剔除矩阵仍是透视矩阵
     * （{@code m22=-1.0000244, m32=-0.0500012}）的情况，此时正交视图里相机身后（屏幕下半）
     * 的分区会被整块剔除，呈沿分区边界的阶梯状缺失。在 HEAD 直接取消原方法并返回正交矩阵，
     * 可彻底避开同点上的其它模组回调。</p>
     *
     * <p>{@code Frustum} 内部是纯 {@code FrustumIntersection} 平面半空间测试
     * （{@code Frustum.java:76-79}），<b>不假设透视</b>，可直接吃正交矩阵。
     */
    @Inject(method = "createProjectionMatrixForCulling", at = @At("HEAD"), cancellable = true)
    private void theorem$orthoCullProjection(CallbackInfoReturnable<Matrix4f> cir) {
        if (OrthoView.isActive()) {
            cir.setReturnValue(OrthoView.createCullOrthoMatrix());
        }
    }
}
