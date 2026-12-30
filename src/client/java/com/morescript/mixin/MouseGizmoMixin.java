package com.morescript.mixin;

import com.moulberry.axiom.editor.EditorUI;
import com.morescript.tools.mimic.OrthoGizmoHud;
import com.morescript.ui.SdlCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 全局正交 Gizmo 鼠标入口（Axiom 未激活时的 GAME 转发路径，26.3：GLFW → SDL3 迁移版）。
 *
 * <p>光标可用时命中右上角轴端 → 进入/切换正交并消费点击；onMove 同步悬停高亮。
 * 未命中（或光标锁定/正交激活中）一律放行，不影响游戏输入。
 *
 * <p>Axiom 激活时事件可能被其回调吞掉，此时由 {@link AxiomGizmoMixin} 在事件源头处理，
 * 本类跳过（{@link EditorUI#isActive()} 短路）。
 *
 * <p><b>26.3 签名变化（已用 javap 核对）</b>：
 * <ul>
 *   <li>{@code MouseHandler.onMove(long, double, double, double, double)} —— 第 2/3 参是 SDL 事件
 *       x/y，第 4/5 参是 xrel/yrel（26.2 是三参 {@code onMove(long,double,double)}）；</li>
 *   <li>{@code MouseHandler.onButton(long, MouseButtonInfo, int)} —— action 仍为 1=按下/0=抬起；
 *       按钮号 {@code buttonInfo.button()} 现在直接是 SDL 编号（1=左、2=中、3=右）。</li>
 * </ul>
 *
 * <p>坐标：不再使用 {@code GLFW.glfwGetCursorPos}（GLFW 已移除），改用 SDL 原始光标状态
 * （{@link SdlCompat}，与旧实现「不依赖 mc.mouseHandler 回调链」的意图一致），物理 → 逻辑。
 */
@Mixin(MouseHandler.class)
public abstract class MouseGizmoMixin {

    @Inject(method = "onMove", at = @At("HEAD"))
    private void morescript$onMove(long window, double x, double y, double xrel, double yrel,
                                   CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (window != mc.getWindow().handle()) return;
        double scale = mc.getWindow().getGuiScale();
        OrthoGizmoHud.onMouseMove((float) (x / scale), (float) (y / scale));
    }

    @Inject(method = "onButton", at = @At("HEAD"), cancellable = true)
    private void morescript$onButton(long window, MouseButtonInfo buttonInfo,
                                     int action, CallbackInfo ci) {
        if (action != 1) return;            // 仅按下（SDL_EVENT_MOUSE_BUTTON_DOWN），避免释放时重复处理
        int button = buttonInfo.button();   // 26.3：SDL 编号 1=左 2=中 3=右
        Minecraft mc = Minecraft.getInstance();
        if (window != mc.getWindow().handle()) return;
        if (EditorUI.isActive()) return;    // Axiom 激活时由 AxiomGizmoMixin(事件源头)处理
        // SDL 原始光标坐标：不依赖 mc.mouseHandler(其由 MC 回调链更新，Axiom 可能接管回调)
        double scale = mc.getWindow().getGuiScale();
        boolean consumed = OrthoGizmoHud.onMouseClick(
            (float) (SdlCompat.mouseX() / scale),
            (float) (SdlCompat.mouseY() / scale),
            button);
        if (consumed) {
            ci.cancel();   // 消费点击：不触发攻击/方块交互
        }
    }
}
