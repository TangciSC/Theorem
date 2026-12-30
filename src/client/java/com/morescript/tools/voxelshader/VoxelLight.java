package com.morescript.tools.voxelshader;

import net.minecraft.nbt.CompoundTag;

/**
 * 点光源（VoxelShader Omni，见 ADR-003 §4.3）。
 *
 * 位置为**世界坐标浮点**，不吸附格心 —— 允许把光源贴在几何内侧或悬空，
 * 便于调节光斑位置。颜色与强度分离：颜色只提供色相/亮度权重（Rec.709 luma），
 * 强度决定照度尺度。
 */
public final class VoxelLight {

    public double x;
    public double y;
    public double z;
    /** 0xRRGGBB。 */
    public int rgb = 0xFFFFFF;
    /** 照度尺度（游戏格单位）。 */
    public float intensity = 8.0f;
    /** 距离衰减指数。0 = 不衰减，2 = 物理平方反比。 */
    public float decay = 2.0f;
    /** 影响半径（格）。超出该距离无贡献 —— 引擎的天然剪枝边界。 */
    public float radius = 24.0f;
    /** 该光源的强度系数（面板可开关单个光源而不丢失参数）。 */
    public float alpha = 1.0f;

    public VoxelLight() {}

    public VoxelLight(double x, double y, double z) {
        this.x = x;
        this.y = y;
        this.z = z;
    }

    /** 参数规范化：与 Rust `Light::sanitized` 语义一致（非法值不致 NaN）。 */
    public void sanitize() {
        if (!Float.isFinite(intensity) || intensity < 0f) intensity = 0f;
        if (!Float.isFinite(decay)) decay = 2f;
        decay = Math.max(0f, Math.min(8f, decay));
        if (!Float.isFinite(radius) || radius < 0f) radius = 0f;
        if (!Float.isFinite(alpha) || alpha < 0f) alpha = 0f;
        if (alpha > 1f) alpha = 1f;
        if (!Double.isFinite(x)) x = 0;
        if (!Double.isFinite(y)) y = 0;
        if (!Double.isFinite(z)) z = 0;
    }

    /** Rec.709 亮度权重 ∈ [0,1]：保持色相，只调明度。 */
    public float luma() {
        float r = ((rgb >> 16) & 0xFF) / 255f;
        float g = ((rgb >> 8) & 0xFF) / 255f;
        float b = (rgb & 0xFF) / 255f;
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    public VoxelLight copy() {
        VoxelLight l = new VoxelLight(x, y, z);
        l.rgb = rgb;
        l.intensity = intensity;
        l.decay = decay;
        l.radius = radius;
        l.alpha = alpha;
        return l;
    }

    public void writeNbt(CompoundTag tag) {
        tag.putDouble("x", x);
        tag.putDouble("y", y);
        tag.putDouble("z", z);
        tag.putInt("rgb", rgb);
        tag.putFloat("intensity", intensity);
        tag.putFloat("decay", decay);
        tag.putFloat("radius", radius);
        tag.putFloat("alpha", alpha);
    }

    public static VoxelLight fromNbt(CompoundTag tag) {
        VoxelLight l = new VoxelLight(
            tag.getDoubleOr("x", 0d), tag.getDoubleOr("y", 0d), tag.getDoubleOr("z", 0d));
        l.rgb = tag.getIntOr("rgb", 0);
        if (tag.contains("intensity")) l.intensity = tag.getFloatOr("intensity", 0f);
        if (tag.contains("decay")) l.decay = tag.getFloatOr("decay", 0f);
        if (tag.contains("radius")) l.radius = tag.getFloatOr("radius", 0f);
        if (tag.contains("alpha")) l.alpha = tag.getFloatOr("alpha", 0f);
        l.sanitize();
        return l;
    }
}
