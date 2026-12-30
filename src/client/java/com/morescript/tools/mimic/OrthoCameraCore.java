/*
 * SPDX-FileCopyrightText: 2024 DimasKama
 * SPDX-License-Identifier: MIT
 */
package com.morescript.tools.mimic;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;

/**
 * 正交相机核心：正交投影矩阵计算。
 *
 * 移植自 OrthoCamera(DimasKama, MIT License, https://github.com/DimasKama/OrthoCamera)，
 * 剔除配置/热键/ModMenu/持久化等与本项目无关的部分，仅保留矩阵计算；
 * 启用状态与 scale 由 OrthoView 驱动。鸣谢见项目 GitHub。
 *
 * <p><b>26.2 修正：两条必须遵守的 MC 约定</b>
 * <ol>
 *   <li><b>反向 Z</b>。26.2 的深度测试是 {@code GREATER_THAN_OR_EQUAL} 且深度恒清 0
 *       （{@code DepthStencilState.java:6}、{@code GameRenderer.java:569}），
 *       因此投影矩阵必须让「近 → NDC z = 1，远 → NDC z = 0」。
 *       MC 自己在 {@code Projection.getMatrix} 中就是用
 *       {@code float near = this.zFar; float far = this.zNear;}（Projection.java:67-68）
 *       把 JOML 的 zNear 槽位填成「远」、zFar 槽位填成「近」。
 *       本类 {@link #createOrthoMatrixForSize} 采用同一写法。
 *       <br>旧写法 {@code setOrtho(-w, w, -h, h, -1000, 1000)} 实测得到
 *       「越远深度越大」（JOML 1.10.8 数值验证：视空间 z=-1000 → NDC 1.0、
 *       z=0 → 0.0、z=+1000 → -1.0），在 GREATER_THAN_OR_EQUAL 下会造成
 *       <b>远景压住近景</b>；而且对称盒把相机后方的几何也留在裁剪体内。</li>
 *   <li><b>视口最小半尺寸 8 格</b>（{@link #MIN_HALF_SIZE}）。
 *       {@code Frustum.offsetToFullyIncludeCameraCube(8)}（Frustum.java:43-68，
 *       经 {@code SectionOcclusionGraph.java:359} 调用）会沿视线逐步后退，直到
 *       8³ 相机立方体被视锥<b>完全包含</b>才停止。正交盒的横截面不随后退而变大，
 *       所以横截面不足 8 格时该循环<b>永不收敛 → 卡死主线程</b>。</li>
 * </ol>
 */
public final class OrthoCameraCore {

    /** 正交近平面距离（格，正数，沿视线向前）。与 MC 世界渲染的 zNear 一致。 */
    public static final float NEAR_PLANE = 0.05f;

    /** 正交远平面距离（格，正数）。须覆盖最大观察距离 512 及其周围几何。 */
    public static final float FAR_PLANE = 2048f;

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
     * 由半宽/半高直接构造对称正交矩阵。
     *
     * <p>渲染矩阵与剔除矩阵<b>都必须</b>经由本方法，以保证除尺寸外逐参数一致
     * （尤其深度方向）—— 视锥剔除盒与画面投影不同源会导致边缘区块误剔除。
     *
     * @param halfWidth  视口半宽（格）
     * @param halfHeight 视口半高（格）
     */
    public static Matrix4f createOrthoMatrixForSize(float halfWidth, float halfHeight) {
        float w = Math.max(MIN_HALF_SIZE, halfWidth);
        float h = Math.max(MIN_HALF_SIZE, halfHeight);
        boolean zZeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
        // JOML 的 setOrtho(zNear, zFar) 语义是「沿 -Z 的距离」，
        // 传 (远, 近) 才得到 MC 26.2 的反向 Z：近 → NDC 1，远 → NDC 0。
        return new Matrix4f().setOrtho(-w, w, -h, h, FAR_PLANE, NEAR_PLANE, zZeroToOne);
    }
}
