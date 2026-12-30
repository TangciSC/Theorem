package com.morescript.tools.mimic;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import org.joml.Matrix3x2fc;

/**
 * GUI 阶段「任意二维几何」的提交载体 —— 26.2 的正确做法。
 *
 * <h2>为什么需要这个类</h2>
 * 26.2 的 GUI 改成 extract/submit 两阶段后，mod 在绘制时拿到的是
 * {@code GuiGraphicsExtractor}，它只暴露高层 API（fill / blit / text / ...）。
 * 于是旧实现退化成了「用 {@code ctx.fill} 铺一串小方块」来近似圆和线段 ——
 * 视觉上就是一堆方块（球变方块、线变方块串、圆环几乎看不见）。
 *
 * <p>但 26.2 其实保留了完整的几何提交通路，三处证据：
 * <ol>
 *   <li>{@link GuiElementRenderState} 是<b>开放接口</b>，只需要实现
 *       {@code buildVertices(VertexConsumer)} —— 可以提交<b>任意顶点</b>；</li>
 *   <li>{@code GuiGraphicsExtractor.guiRenderState} 是 <b>public final</b> 字段，
 *       而 {@code GuiRenderState.addGuiElement(GuiElementRenderState)}
 *       （GuiRenderState.java:78-80）会把元素加入<b>当前 stratum</b>，
 *       与同帧其它 GUI 元素一起正确排序；</li>
 *   <li>{@code RenderPipelines.GUI} 的规格（RenderPipelines.java:145-152）是
 *       {@code DefaultVertexFormat.POSITION_COLOR} +
 *       {@code PrimitiveTopology.QUADS} + {@code BlendFunction.TRANSLUCENT} ——
 *       每 4 个顶点构成一个四边形，且<b>支持 alpha 混合</b>，
 *       因此可以做边缘半透明的抗锯齿。</li>
 * </ol>
 *
 * <p>顶点写法与 vanilla 的 {@code ColoredRectangleRenderState}
 * （renderer/state/gui/ColoredRectangleRenderState.java:39-44）完全一致：
 * {@code vertexConsumer.addVertexWith2DPose(pose, x, y).setColor(argb)}。
 *
 * <h2>顶点布局</h2>
 * 按 QUADS 顺序平铺 {@code [v0,v1,v2,v3, v4,v5,v6,v7, ...]}，每 4 个成一个四边形。
 * {@code xy} 与 {@code argb} 按索引一一对应。
 *
 * <p><b>绕序</b>：所有四边形都必须与 vanilla 同向。以
 * {@code ColoredRectangleRenderState} 的
 * {@code (x0,y0)→(x0,y1)→(x1,y1)→(x1,y0)} 为基准，其 shoelace 有向面积为
 * <b>负</b>；{@link com.morescript.tools.mimic.OrthoGizmo} 中生成扇形/环带/线段的
 * 顶点顺序都按同一符号排列，避免在开启背面剔除时被整片剔除。
 */
public final class GizmoGeometry implements GuiElementRenderState {

    /** 交错顶点坐标 [x0,y0, x1,y1, ...]。 */
    private final float[] xy;
    /** 与 xy 一一对应的顶点颜色（ARGB）。 */
    private final int[] argb;
    /** 有效顶点数（数组可能按容量扩容，故与实际提交数分离）。 */
    private final int count;
    /** 提交时刻的 2D 变换快照（取自 {@code ctx.pose()}）。 */
    private final Matrix3x2fc pose;
    /** 屏幕包围盒，供 GUI 排序/裁剪使用。 */
    private final ScreenRectangle bounds;

    public GizmoGeometry(float[] xy, int[] argb, int count, Matrix3x2fc pose, ScreenRectangle bounds) {
        this.xy = xy;
        this.argb = argb;
        this.count = count;
        this.pose = pose;
        this.bounds = bounds;
    }

    @Override
    public void buildVertices(VertexConsumer vertexConsumer) {
        for (int i = 0; i < count; i++) {
            vertexConsumer.addVertexWith2DPose(pose, xy[i * 2], xy[i * 2 + 1]).setColor(argb[i]);
        }
    }

    @Override
    public RenderPipeline pipeline() {
        return RenderPipelines.GUI;
    }

    @Override
    public TextureSetup textureSetup() {
        return TextureSetup.noTexture();
    }

    /** 不参与 GUI scissor 裁剪；gizmo 常驻 HUD 右上角，无被裁剪场景。 */
    @Override
    public ScreenRectangle scissorArea() {
        return null;
    }

    @Override
    public ScreenRectangle bounds() {
        return bounds;
    }
}
