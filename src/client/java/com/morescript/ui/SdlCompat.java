package com.morescript.ui;

import org.lwjgl.BufferUtils;
import org.lwjgl.sdl.SDLMouse;

import java.nio.FloatBuffer;

/**
 * 26.3 输入兼容层：GLFW 已被 SDL3 取代（26.3 的 minecraft 依赖改为 {@code org.lwjgl:lwjgl-sdl:3.4.3}，
 * 不再有 {@code org.lwjgl.glfw}）。
 *
 * <p>旧代码用 GLFW 直读光标位置与鼠标按键（为了绕过 MC 的 MouseHandler 回调链，
 * 避免 Axiom 接管事件转发时状态过期）。这里给出语义等价的 SDL 直读实现：
 * <ul>
 *   <li>旧 {@code GLFW.glfwGetCursorPos(handle, xBuf, yBuf)} → {@link #mouseX()}/{@link #mouseY()}
 *       （{@code SDLMouse.SDL_GetMouseState} 返回窗口坐标，与旧 GLFW 光标坐标同一空间）；</li>
 *   <li>旧 {@code GLFW.glfwGetMouseButton(handle, button) == GLFW_PRESS} → {@link #isMouseDown(int)}；</li>
 *   <li>旧 {@code GLFW.glfwGetKey(handle, key) == GLFW_PRESS} → 直接用
 *       {@code com.mojang.blaze3d.platform.InputConstants.isKeyDown(int)}
 *       （26.3 的 MC 自己就是这么实现的：内部 {@code SDLKeyboard.SDL_GetKeyboardState().get(scancode)}）。</li>
 * </ul>
 *
 * <p><b>按钮编号</b>：SDL 用 1=左键、2=中键、3=右键（{@code SDLMouse.SDL_BUTTON_LEFT/MIDDLE/RIGHT}），
 * 与旧 GLFW 的 0=左、1=右、2=中不同。本类及所有调用方统一使用 SDL 编号。
 *
 * <p><b>线程约束</b>：SDL 鼠标状态属于窗口线程，本类只在客户端主/渲染线程调用（与旧 GLFW 直读一致）。
 */
public final class SdlCompat {

    /** {@code SDL_GetMouseState} 的输出缓冲：x=窗口坐标（SDL 事件同一坐标空间）。 */
    private static final FloatBuffer MOUSE_X = BufferUtils.createFloatBuffer(1);
    private static final FloatBuffer MOUSE_Y = BufferUtils.createFloatBuffer(1);

    private SdlCompat() {
    }

    /** 当前光标 x（窗口坐标，等价旧 {@code glfwGetCursorPos} 的第一个输出）。 */
    public static double mouseX() {
        SDLMouse.SDL_GetMouseState(MOUSE_X, MOUSE_Y);
        return MOUSE_X.get(0);
    }

    /** 当前光标 y（窗口坐标，等价旧 {@code glfwGetCursorPos} 的第二个输出）。 */
    public static double mouseY() {
        SDLMouse.SDL_GetMouseState(MOUSE_X, MOUSE_Y);
        return MOUSE_Y.get(0);
    }

    /**
     * 鼠标按键当前是否按下（等价旧 {@code glfwGetMouseButton(handle, button) == GLFW_PRESS}）。
     *
     * @param sdlButton  SDL 按钮编号，取 {@code SDLMouse.SDL_BUTTON_*}（1=左、2=中、3=右）
     */
    public static boolean isMouseDown(int sdlButton) {
        int state = SDLMouse.SDL_GetMouseState(MOUSE_X, MOUSE_Y);
        return (state & (1 << (sdlButton - 1))) != 0;
    }
}
