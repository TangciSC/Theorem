package com.theorem.mixin;

import com.moulberry.axiom.editor.CustomImGuiWindowerSdl;
import com.moulberry.axiom.editor.EditorUI;
import com.moulberry.axiom.utils.AsyncFileDialogs;
import com.theorem.ortho.OrthoBridge;
import com.theorem.tools.mimic.OrthoView;
import com.theorem.tools.mimic.OrthoGizmoHud;
import com.theorem.tools.mimic.OrthoViewScreen;
import net.minecraft.client.Minecraft;
import org.lwjgl.sdl.SDL_Event;
import org.lwjgl.sdl.SDLEvents;
import org.lwjgl.sdl.SDL_MouseButtonEvent;
import org.lwjgl.sdl.SDL_MouseMotionEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Axiom 编辑器环境下的正交 Gizmo 点击入口（26.3：GLFW → SDL3 迁移版）。
 *
 * <p><b>全工具兼容桥（正交激活）</b>：当正交控制界面 {@code OrthoViewScreen} 打开时，
 * 本入口同时负责：
 * <ul>
 *   <li>鼠标移动/按下时把 SDL 窗口坐标换算成逻辑坐标并立即同步到 OrthoView
 *       （与 Axiom 给 MC 的坐标同基准：减去 frameX/frameY），使平行射线起点、
 *       轴 Gizmo 命中与当前事件同帧；</li>
 *   <li>命中轴 Gizmo 的左键点击在进入 ImGui / 工具派发之前消费，
 *       避免"切视角同时触发工具 LEFT_MOUSE"；</li>
 *   <li>同步 Shift/Ctrl/Alt/Super 到 ImGui IO（Screen 打开时 Axiom 原键盘分支不喂 ImGui）。</li>
 * </ul>
 * 未命中时原样放行。所有全工具正交事件桥都集中在这一个 {@code processEvent} HEAD 注入，
 * 不保留第二个可取消 HEAD 注入，避免依赖注入顺序。
 *
 * <p><b>为什么迁移</b>：26.3 起 MC 用 SDL3（{@code org.lwjgl:lwjgl-sdl}）取代 GLFW，Axiom 6.1.5 的
 * ImGui 事件入口也随之重写——旧 {@code CustomImGuiImplGlfw.mouseButtonCallback(long,int,int,int)}
 * 已不存在，改为 {@code CustomImGuiWindowerSdl.processEvent(org.lwjgl.sdl.SDL_Event):boolean}。
 * Axiom 自己的 {@code com.moulberry.axiom.mixin.MixinSDLEventHandler} 用 MixinExtras 包住 MC 的
 * SDL 轮询：对每个轮询到的事件先调 {@code EditorUI.imguiWindower.processEvent(event)}，
 * <b>返回 true 表示 Axiom 已消费该事件</b>（Axiom 的 wrap 会把轮询结果改成 -1，跳过 MC 的处理）。
 *
 * <p>因此这里在 {@code processEvent} 的 HEAD 命中 HUD 轴端时 {@code setReturnValue(true)}，
 * 语义等价于旧版的 {@code ci.cancel()}（不把点击转发给 MC / 不喂 ImGui）；
 * 未命中则原样放行，零副作用。
 *
 * <p><b>坐标</b>：SDL 鼠标按钮事件自带窗口坐标 {@code x()/y()}（与旧 {@code glfwGetCursorPos}
 * 同一坐标空间），等价旧实现里在回调中查询光标位置。Axiom 激活时 HUD 以 viewport 内 1:1 渲染，
 * 命中坐标 = 物理 − (EditorUI.frameX, frameY)，再除 guiScale 得逻辑坐标（与 HUD 渲染同系）。
 *
 * <p><b>按钮编号</b>：SDL 为 1=左、2=中、3=右（旧 GLFW 为 0=左、1=右、2=中）。
 * 这里直接传 SDL 编号，{@link OrthoGizmoHud#onMouseClick} 已按 SDL 编号判断。
 *
 * <p>{@code remap = false}：Axiom 是非 MC 类，不参与官方名映射。
 */
@Mixin(value = CustomImGuiWindowerSdl.class, remap = false)
public abstract class AxiomGizmoMixin {

    @Inject(method = "processEvent", at = @At("HEAD"), cancellable = true)
    private void theorem$processEvent(SDL_Event event, CallbackInfoReturnable<Boolean> cir) {
        // 正交激活：全工具事件桥（移动同步 / 轴 Gizmo 点击 / 修饰键同步）
        if (OrthoView.isActive() && OrthoViewScreen.isOpen()) {
            if (AsyncFileDialogs.hasDialog()) return;
            int type = event.type();
            if (type == SDLEvents.SDL_EVENT_MOUSE_MOTION) {
                SDL_MouseMotionEvent motion = event.motion();
                OrthoViewScreen.syncMouseFromSdl(
                    OrthoBridge.sdlToLogicalX(motion.x()),
                    OrthoBridge.sdlToLogicalY(motion.y()));
                return;
            }
            if (type == SDLEvents.SDL_EVENT_MOUSE_BUTTON_DOWN) {
                SDL_MouseButtonEvent buttonEvent = event.button();
                float lx = OrthoBridge.sdlToLogicalX(buttonEvent.x());
                float ly = OrthoBridge.sdlToLogicalY(buttonEvent.y());
                OrthoBridge.syncImGuiModifiers();
                OrthoViewScreen.syncMouseFromSdl(lx, ly);
                if (OrthoViewScreen.tryConsumeGizmoClick(lx, ly, buttonEvent.button())) {
                    cir.setReturnValue(true);
                }
                return;
            }
            // 其他事件（键盘/滚轮等）交回 Axiom 原生 processEvent 处理
            return;
        }

        // 非正交：Axiom HUD 轴 Gizmo 的原有路径
        // 只关心鼠标按下；移动/滚轮/文本等事件原样放行
        if (event.type() != SDLEvents.SDL_EVENT_MOUSE_BUTTON_DOWN) return;
        if (AsyncFileDialogs.hasDialog()) return;   // 文件对话框模态，不干预
        if (!EditorUI.isActive()) return;           // Axiom 未激活：由 MouseGizmoMixin(GAME 转发)处理

        SDL_MouseButtonEvent buttonEvent = event.button();
        if (!buttonEvent.down()) return;            // 防御：DOWN 事件必为 down（事件类型已过滤）

        Minecraft mc = Minecraft.getInstance();
        double scale = mc.getWindow().getGuiScale();
        boolean consumed = OrthoGizmoHud.onMouseClick(
            (float) ((buttonEvent.x() - EditorUI.frameX) / scale),
            (float) ((buttonEvent.y() - EditorUI.frameY) / scale),
            buttonEvent.button());
        if (consumed) {
            // 消费点击：Axiom 跳过后续处理（不转发 MC、不喂 ImGui）
            cir.setReturnValue(true);
        }
    }
}
