/*
 * SPDX-FileCopyrightText: 2024 DimasKama
 * SPDX-License-Identifier: MIT
 */
package com.theorem.tools.mimic;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;

/**
 * 正交相机核心：正交投影矩阵计算。
 *
 * 移植自 OrthoCamera(DimasKama, MIT License, https://github.com/DimasKama/OrthoCamera)，
 * 剔除配置/热键/ModMenu/持久化等与本项目无关的部分，仅保留矩阵计算；启用状态与 scale
 * 由 OrthoView 驱动。鸣谢见项目 GitHub。
 *
 * <p><b>26.2 约定：反向 Z、视口最小半尺寸</b>
 * <ol>
 *   <li><b>反向 Z</b>。26.2 的深度测试是 {@code GREATER_THAN_OR_EQUAL} 且深度恒清 0
 *       （{@code DepthStencilState.java:6}、{@code GameRenderer.java:569}），
 *       因此投影矩阵必须让「近 → NDC z = 1，远 → NDC z = 0」。MC 自己在
 *       {@code Projection.getMatrix} 中就是用
 *       {@code float near = this.zFar; float far = this.zNear;}（{@code Projection.java:67-68}）
 *       把 JOML 的 zNear 槽位填成「远」、zFar 槽位填成「近」。
 *       本类传入 (depthFar, depthNear) 得到同一映射。</li>
 *   <li><b>视口最小半尺寸 8 格</b>（{@link #MIN_HALF_SIZE}）。
 *       {@code Frustum.offsetToFullyIncludeCameraCube(8)}（{@code Frustum.java:43-68}，
 *       经 {@code SectionOcclusionGraph.java:359} 调用）会沿视线逐步后退，直到
 *       8³ 相机立方体被视锥<b>完全包含</b>才停止。正交盒的横截面不随后退而变大，
 *       所以横截面不足 8 格时该循环<b>永不收敛 → 卡死主线程</b>。</li>
 * </ol>
 *
 * <p><b>2026-12 修正：深度范围必须覆盖相机身后（前景）</b>。
 * 正交投影没有透视，画面只取决于垂直视线的位置；沿视线的深度只影响裁剪。
 * 旧实现把相机放在画板后方、近平面固定为 0.05 格，于是「斜向俯视时屏幕下半部分的射线
 * 起点位于地面以下，命中的地面却在相机平面之后被近裁剪剔掉」，表现为斜向视角下半屏
 * 整片天空/虚空（像世界被切掉）。现在：
 * <ul>
 *   <li>相机位于画板锚点（玩家眼睛 = 锚点，见 {@code OrthoView.applyPlayerState}），
 *       玩家/区块加载/雾/光照都以正在观察的区域为中心；</li>
 *   <li>深度范围默认关于相机对称：身后 {@link #DEPTH_HALF} 格 ～ 身前 {@link #DEPTH_HALF} 格，
 *       因此落在锚点平面后方的前景几何（斜向俯视时屏幕下方的地面）仍会被绘制；</li>
 *   <li>“仅正交渲染”由 Axiom 选区盒在世界坐标下裁剪（见 {@code OrthoSelectionRender}，
 *       在 Sodium 剔除/网格层处理），不再使用沿视线的深度切片；本类的深度范围固定为对称
 *       ±{@link #DEPTH_HALF}。{@link #createOrthoMatrixForSize(float, float, float, float)}
 *       仍保留可指定深度的重载（近平面允许为负）。</li>
 * </ul>
 */
public final class OrthoCameraCore {

    /**
     * 正交深度半程（格）：默认显示相机身后 {@code DEPTH_HALF} 格到身前 {@code DEPTH_HALF} 格的几何。
     * 相机位于画板锚点时，这等价于「锚点前后各 2048 格」。必须覆盖锚点平面之后的前景
     * （斜向俯视时屏幕下方的地面），因此不能再用旧实现的近平面 0.05。
     */
    public static final float DEPTH_HALF = 2048f;

    /** 深度区间的最小跨度（格）：避免切片上下界重合导致投影矩阵退化。 */
    public static final float MIN_DEPTH_SPAN = 0.5f;

    /**
     * 视口最小半尺寸（格）。必须 ≥ 8 —— 理由见类注释第 2 条
     * （{@code Frustum} 相机立方体外扩循环不收敛会卡死主线程）。
     * 渲染盒与剔除盒共用此下限。
     */
    public static final float MIN_HALF_SIZE = 8f;

    /** 剔除盒相对渲染盒的放大倍数：覆盖平滑插值造成的帧间尺寸差与旋转差，避免边缘缺块。 */
    public static final float CULL_PADDING = 1.5f;

    private OrthoCameraCore() {}

    /**
     * 对称正交投影矩阵（以画面中心为原点）：
     * 半高 = max(下限, scale)，半宽按窗口宽高比等比缩放。
     *
     * @param scale    视口半高（格），即正交缩放量
     * @param minScale 额外下限（0 表示只用 {@link #MIN_HALF_SIZE}）
     */
    public static Matrix4f createOrthoMatrix(float scale, float minScale) {
        Minecraft client = Minecraft.getInstance();
        float windowWidth = client.getWindow().getWidth();
        float windowHeight = Math.max(1, client.getWindow().getHeight());
        float floor = Math.max(MIN_HALF_SIZE, minScale);
        return createOrthoMatrixForSize(
            Math.max(floor, scale * windowWidth / windowHeight),
            Math.max(floor, scale));
    }

    /**
     * 由半宽/半高直接构造对称正交矩阵（深度取默认对称范围 ±{@link #DEPTH_HALF}）。
     *
     * <p>渲染矩阵与剔除矩阵<b>都必须</b>经由本类生成，以保证除尺寸外逐参数一致
     * （尤其深度方向）—— 视锥剔除盒与画面投影不同源会导致边缘区块误剔除。
     *
     * @param halfWidth  视口半宽（格）
     * @param halfHeight 视口半高（格）
     */
    public static Matrix4f createOrthoMatrixForSize(float halfWidth, float halfHeight) {
        return createOrthoMatrixForSize(halfWidth, halfHeight, -DEPTH_HALF, DEPTH_HALF);
    }

    /**
     * 由半宽/半高与深度区间直接构造对称正交矩阵。
     *
     * @param halfWidth  视口半宽（格）
     * @param halfHeight 视口半高（格）
     * @param depthNear  近裁剪深度（格，沿视线向前为正；<b>允许为负</b> = 相机身后）
     * @param depthFar   远裁剪深度（格，沿视线向前为正；必须大于 depthNear）
     */
    public static Matrix4f createOrthoMatrixForSize(float halfWidth, float halfHeight,
                                                    float depthNear, float depthFar) {
        float w = Math.max(MIN_HALF_SIZE, halfWidth);
        float h = Math.max(MIN_HALF_SIZE, halfHeight);
        float dn = Math.max(-DEPTH_HALF, Math.min(DEPTH_HALF, depthNear));
        float df = Math.max(-DEPTH_HALF, Math.min(DEPTH_HALF, depthFar));
        if (df - dn < MIN_DEPTH_SPAN) {
            df = Math.min(DEPTH_HALF, dn + MIN_DEPTH_SPAN);
            dn = Math.max(-DEPTH_HALF, df - MIN_DEPTH_SPAN);
        }
        boolean zZeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
        // JOML 的 setOrtho(zNear, zFar) 语义是「沿 -Z 的距离」，传 (depthFar, depthNear)
        // 得到 MC 26.2 的反向 Z：depthNear → NDC 1，depthFar → NDC 0。
        // depthNear 可以为负（相机身后），JOML 的仿射公式对负值同样成立。
        return new Matrix4f().setOrtho(-w, w, -h, h, df, dn, zZeroToOne);
    }
}
