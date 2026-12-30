package com.morescript.mixin;

import com.mojang.renderpearl.frontend.FrontendRenderPass;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * 修复 scissor 尺寸校验崩溃（26.3：blaze3d → renderpearl 迁移版）。
 *
 * <h2>症状</h2>
 * <pre>
 * java.lang.IllegalArgumentException: Scissor size must be &gt;0, was 0x84
 *   at com.mojang.blaze3d.systems.RenderPass.enableScissor(RenderPass.java:110)   ← 26.2
 *   at com.moulberry.axiom.editor.CustomImGuiImplB3D.renderDrawData(...)
 * </pre>
 *
 * <h2>26.3 的对应位置（已用字节码核对）</h2>
 * 26.3 的渲染命令层迁到 {@code com.mojang.renderpearl}：
 * {@code RenderPass} 变成接口 {@code com.mojang.renderpearl.api.commands.RenderPass}，
 * 校验逻辑在唯一的实类 {@code com.mojang.renderpearl.frontend.FrontendRenderPass.enableScissor(IIII)V}：
 * 其字节码在入口处 {@code if (width <= 0 || height <= 0) throw new IllegalArgumentException(...)}，
 * 异常消息仍以 "Scissor size must be ..." 开头（全 jar 常量池扫描确认只有这一个类含该常量）。
 * 因此 Mixin 目标从旧的 blaze3d RenderPass 改到 {@code FrontendRenderPass}。
 *
 * <h2>根因（Axiom 侧，非本模组代码）</h2>
 * Axiom 的 ImGui 后端（{@code CustomImGuiImplB3D}）在 clip rect 为 0 宽/高时仍调用
 * {@code enableScissor(x, y, 0, h)}；旧版渲染层容忍 0 尺寸，新版入口校验直接抛异常。
 *
 * <h2>修复策略</h2>
 * 在 {@code enableScissor} 入口把宽/高钳制到最小 1 像素。
 * <ul>
 *   <li>语义安全：0 尺寸的裁剪区本就不显示任何像素，钳成 1×1 后可见效果等价
 *       （最多多裁剪掉 1 像素列/行，肉眼不可辨）；</li>
 *   <li>一次覆盖所有调用者（Axiom、vanilla、其他模组），无需逐个打补丁；</li>
 *   <li>{@code @ModifyVariable} 仅在方法入口做一次整数比较，开销可忽略。</li>
 * </ul>
 *
 * <p>参数索引：{@code enableScissor(int x, int y, int width, int height)} 是实例方法，
 * 故 index 0 = this、1 = x、2 = y、3 = width、4 = height
 * （已由 26.3 字节码描述符 {@code (IIII)V} 核实）。
 */
@Mixin(FrontendRenderPass.class)
public abstract class ScissorGuardMixin {

    @ModifyVariable(method = "enableScissor", at = @At("HEAD"), argsOnly = true, index = 3)
    private int morescript$clampScissorWidth(int width) {
        return Math.max(1, width);
    }

    @ModifyVariable(method = "enableScissor", at = @At("HEAD"), argsOnly = true, index = 4)
    private int morescript$clampScissorHeight(int height) {
        return Math.max(1, height);
    }
}
