package com.theorem.tools.mimic;

import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.editor.EditorUI;
import com.moulberry.axiom.utils.InputHelper;
import com.mojang.blaze3d.platform.InputConstants;
import com.theorem.ortho.OrthoBridge;
import com.theorem.ortho.OrthoSelectionRender;
import imgui.moulberry92.ImGuiIO;
import imgui.moulberry92.flag.ImGuiKey;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.lwjgl.sdl.SDLMouse;

import java.util.HashSet;
import java.util.Set;

/**
 * 正交视图控制界面(透明 Screen 方案):
 * 原版 Screen 打开时由 MC 自动管理光标(CURSOR_NORMAL,无锁定虚拟坐标问题),
 * mouseMoved 提供精确的逻辑窗口坐标(与 scaledWidth 同系),射线命中因此可靠。
 * UI:3D 轴 Gizmo 悬浮于屏幕右上角(无背景/无面板,Blender 导航小部件风格),
 *     点击轴端切 6 方向视图、悬停高亮、当前视图端白环;Esc 关闭退出。
 * 交互:滚轮触发工具滚轮(UserAction.SCROLL)、Shift+滚轮正交缩放、
 *     中键拖拽轨道旋转(OrthoView SDL 直读)、WASD 平移。
 *     「仅正交渲染」:在 Axiom 选区工具的选项面板点击按钮，正交视图只显示选区内的方块、隐藏选区外内容；
 *     左下角 HUD 显示当前状态与选区范围（见 OrthoSelectionRender）。
 * shouldPause=false 不暂停游戏,世界渲染与等色彩绘制不受影响。
 *
 * 全工具兼容(正交桥):Screen 打开时 Axiom 的 SDL 键盘事件不会进 ImGui,
 * 这里把 keyPressed/keyReleased 翻译成 ImGui 键事件并同步 Shift/Ctrl/Alt/Super 修饰键,
 * 由此恢复 Axiom 原生快捷键分发(Enter/撤销/重做/复制粘贴/删除/工具切换/Shift 约束等)
 * 以及 Tool.isShiftDown()/EditorUI.isCtrlOrCmdDown() 的修饰键状态。
 */
public final class OrthoViewScreen extends Screen {

    private static OrthoViewScreen instance;

    /** 当前悬停的 gizmo 控制点(mouseMoved 更新,绘制加亮)。 */
    private int hoverPart = OrthoGizmo.PART_NONE;
    /** Gizmo 中心(右上角,init 随窗口尺寸计算)。 */
    private float gizmoX;
    private float gizmoY;
    /** init 完成前不处理全局点击/坐标同步(避免用到未初始化的 gizmo 坐标)。 */
    private boolean ready;
    /** 已转发给 ImGui 的按下的 SDL scancode(用于退出/切屏时补发释放,防止按键卡住)。 */
    private final Set<Integer> pressedKeys = new HashSet<>();

    private OrthoViewScreen() {
        super(Component.literal(""));
    }

    /** 打开正交控制界面(正交激活时调用;已打开则忽略)。 */
    public static void open() {
        if (instance != null) return;
        instance = new OrthoViewScreen();
        Minecraft.getInstance().setScreenAndShow(instance);
    }

    /** 关闭控制界面(正交退出时调用;未打开则忽略)。 */
    public static void closeIfOpen() {
        if (instance == null) return;
        Minecraft mc = Minecraft.getInstance();
        if (com.theorem.client.ScreenTracker.getCurrent() == instance) {
            mc.setScreenAndShow(null);
        }
        instance = null;
    }

    /** 正交控制界面是否已打开(桥接层用)。 */
    public static boolean isOpen() {
        return instance != null;
    }

    @Override
    public boolean isPauseScreen() {
        return false;   // 正交期间不暂停游戏(世界渲染/绘制继续)
    }

    @Override
    protected void init() {
        // Gizmo 中心:右上角(与 HUD 层同一位置,窗口 resize 时随 width 重算)
        gizmoX = OrthoGizmo.topRightX(this.width);
        gizmoY = OrthoGizmo.topRightY();
        // 初始化鼠标逻辑坐标(物理 → 逻辑,Screen 打开时不一定触发 mouseMoved,
        // 避免进入后不动鼠标时命中落在左上角)
        Minecraft mc = Minecraft.getInstance();
        float initX = (float) (mc.mouseHandler.xpos() * (double) this.width / (double) mc.getWindow().getWidth());
        float initY = (float) (mc.mouseHandler.ypos() * (double) this.height / (double) mc.getWindow().getHeight());
        OrthoView.setMousePos(initX, initY);
        hoverPart = OrthoGizmo.hitTest(initX, initY, gizmoX, gizmoY,
            OrthoView.getFrameYaw(), OrthoView.getFramePitch());
        ready = true;
        OrthoBridge.syncImGuiModifiers();   // 进入正交前就按住 Shift/Ctrl 的情况
    }

    /** 26.2 Screen 无 mouseMoved 重写点；改为内部方法，由 extractRenderState 调用。 */
    public void updateMouse(double mouseX, double mouseY) {
        // 鼠标逻辑坐标(与 scaledWidth 同系)写入 OrthoView 供射线命中
        OrthoView.setMousePos((float) mouseX, (float) mouseY);
        // 更新 gizmo 悬停控制点(与绘制同一投影公式,用帧快照与画面严格同帧)
        hoverPart = OrthoGizmo.hitTest((float) mouseX, (float) mouseY, gizmoX, gizmoY,
            OrthoView.getFrameYaw(), OrthoView.getFramePitch());
        
    }

    @Override
    public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent event, boolean doubled) {
        if (handleGizmoClick(event.x(), event.y(), event.button())) {
            return true;
        }
        return super.mouseClicked(event, doubled);
    }

    /**
     * 轴 Gizmo 点击处理(鼠标逻辑坐标 + SDL 按钮编号 1=左、2=中、3=右)。
     * 同时供原版 Screen 点击路径与 SDL 事件级预防穿透路径调用。
     *
     * @return 是否消费本次点击
     */
    private boolean handleGizmoClick(double mouseX, double mouseY, int button) {
        if (!ready) return false;
        // 点击瞬间立即同步坐标:点击可能紧跟一次笔刷动作，不能等下一帧的
        // extractRenderState(否则本次点击仍落在旧坐标上)。
        updateMouse((float) mouseX, (float) mouseY);
        if (button == SDLMouse.SDL_BUTTON_LEFT) {
            int part = OrthoGizmo.hitTest((float) mouseX, (float) mouseY, gizmoX, gizmoY,
                OrthoView.getFrameYaw(), OrthoView.getFramePitch());
            if (part >= 0 && part <= 5) {
                int axis = OrthoGizmo.partAxis(part);
                int sign = OrthoGizmo.partSign(part);
                int[] cur = OrthoView.activeAxis();
                float[] t;
                if (cur != null && cur[0] == axis) {
                    // 点击当前对齐轴的端(投影重叠点,含 +Y/−Y)→ 翻转到当前视图对面
                    // (目标与命中端无关,避免重叠歧义导致"点了没反应")
                    t = OrthoView.axisViewTarget(cur[0], -cur[1]);
                } else {
                    t = OrthoView.axisViewTarget(axis, sign);
                }
                OrthoView.setView(t[0], t[1]);
                return true;
            }
            if (part == OrthoGizmo.PART_CENTER) {
                // 点击中心圆盘:轴对齐时翻转到对面视图(如看 +Z 点中心 → 看 −Z)
                int[] cur = OrthoView.activeAxis();
                if (cur != null) {
                    float[] t = OrthoView.axisViewTarget(cur[0], -cur[1]);
                    OrthoView.setView(t[0], t[1]);
                }
                return true;
            }
        }
        return false;
    }

    /**
     * 全局 SDL 事件层点击入口(正交桥 Mixin 调用):
     * 在 Axiom 把点击喂给 ImGui / 派发工具动作之前先消费轴 Gizmo 点击，
     * 避免切换视角时同时触发工具的 LEFT_MOUSE 绘制/选择。
     */
    public static boolean tryConsumeGizmoClick(float mouseX, float mouseY, int sdlButton) {
        OrthoViewScreen screen = instance;
        if (screen == null || !OrthoView.isActive()) return false;
        return screen.handleGizmoClick(mouseX, mouseY, sdlButton);
    }

    /**
     * SDL 事件层坐标同步(正交桥 Mixin 调用):鼠标移动/点击时立即把逻辑坐标写入
     * OrthoView，使同一帧内工具渲染/动作使用最新的平行射线起点（不等 extractRenderState）。
     */
    public static boolean syncMouseFromSdl(float mouseX, float mouseY) {
        OrthoViewScreen screen = instance;
        if (screen == null || !screen.ready || !OrthoView.isActive()) return false;
        screen.updateMouse(mouseX, mouseY);
        return true;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        // 语义约定（全工具正交）:
        //   滚轮          → Axiom 工具滚轮动作（UserAction.SCROLL，如画笔半径/步进）
        //   Shift + 滚轮  → 正交缩放（Blender 正交 zoom 语义:上滚 = 视口半宽缩小 = 放大）
        // Axiom 未激活（普通游玩中进入正交）时没有工具系统，滚轮仍作为缩放。
        boolean zoom = !EditorUI.isActive() || OrthoBridge.isShiftDownRaw();
        if (zoom) {
            double amount = verticalAmount != 0.0 ? verticalAmount : horizontalAmount;
            if (amount != 0.0) {
                OrthoView.setDistance(OrthoView.getDistance() * (float) (1.0 - 0.1 * amount));
            }
            return true;
        }
        int wheelX = (int) Math.signum(horizontalAmount);
        int wheelY = (int) Math.signum(verticalAmount);
        if (wheelX != 0 || wheelY != 0) {
            // 不再触发 EditorUI.handleScroll 的相机前后移动/飞行动作；只派发工具滚轮。
            UserAction.SCROLL.call(new UserAction.ScrollAmount(wheelX, wheelY));
        }
        return true;
    }

    @Override
    public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
        // 26.3：KeyEvent 改为 record(key, keycode, modifiers) 且不再有 scancode()；
        // event.key() = SDL scancode（InputConstants 的取值空间），与旧 GLFW 键码语义对齐。
        // Screen 打开时 Axiom 的 ImGui 键事件不会被 processEvent 喂入,导致快捷键、
        // Shift/Ctrl 修饰键全部失效。这里把按键翻译成 ImGui 键事件,复用 Axiom 原生
        // 快捷键分发（Enter/撤销/重做/复制粘贴/删除/工具切换/Shift 约束等）。
        int keyCode = event.key();
        if (keyCode == InputConstants.KEY_ESCAPE) {
            // 沿用既有语义：Esc = 退出正交（关闭控制界面并恢复输入/朝向）。
            return super.keyPressed(event);
        }
        if (EditorUI.isActive()) {
            feedImGuiKey(keyCode, true);
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean keyReleased(net.minecraft.client.input.KeyEvent event) {
        int keyCode = event.key();
        if (EditorUI.isActive()) {
            // 即使该键是在进入正交前按住的（未进入 pressedKeys），也同步一次修饰键原始状态，
            // 避免 Shift/Ctrl 释放后 ImGui 侧仍残留按下状态。
            OrthoBridge.syncImGuiModifiers();
            if (pressedKeys.remove(keyCode)) {
                feedImGuiKey(keyCode, false);
                return true;
            }
        }
        return super.keyReleased(event);
    }

    /** 把 SDL scancode 按键转发给 Axiom 的 ImGui IO（含 Shift/Ctrl/Alt/Super 修饰键状态）。 */
    private void feedImGuiKey(int scancode, boolean down) {
        if (!EditorUI.isActive()) return;
        OrthoBridge.syncImGuiModifiers();
        int imguiKey = InputHelper.sdlScancodeToImguiKey(scancode);
        if (imguiKey != 0) {
            ImGuiIO io = EditorUI.getIO();
            io.addKeyEvent(imguiKey, down);
        }
        if (down) {
            pressedKeys.add(scancode);
        }
    }

    /** 退出/切屏时补发按键释放并清空修饰键状态，防止 ImGui 侧按键卡住。 */
    private void releaseImGuiKeys() {
        try {
            if (EditorUI.isActive()) {
                ImGuiIO io = EditorUI.getIO();
                for (int scancode : pressedKeys) {
                    int imguiKey = InputHelper.sdlScancodeToImguiKey(scancode);
                    if (imguiKey != 0) {
                        io.addKeyEvent(imguiKey, false);
                    }
                }
                io.addKeyEvent(ImGuiKey.ImGuiMod_Shift, false);
                io.addKeyEvent(ImGuiKey.ImGuiMod_Ctrl, false);
                io.addKeyEvent(ImGuiKey.ImGuiMod_Alt, false);
                io.addKeyEvent(ImGuiKey.ImGuiMod_Super, false);
            }
        } catch (Throwable ignored) {
            // 退出流程不因 ImGui 状态清理失败而中断
        }
        pressedKeys.clear();
    }

    /**
     * 26.2 迁移修复：**必须重写为 no-op**。
     *
     * <p>{@code Screen.extractRenderStateWithTooltipAndSubtitles} 的字节码顺序是：
     * <pre>
     *   nextStratum();
     *   extractBackground(...);   // ← 默认实现会画模糊/菜单背景
     *   nextStratum();
     *   extractRenderState(...);  // ← 我们的 gizmo
     * </pre>
     * 本类设计是「透明 Screen，只画右上角 Gizmo」，若不重写，默认背景会在
     * 相邻 stratum 上铺一层，把 Gizmo 盖掉（实测 fillCalls=201、颜色 0xff4d4dff
     * 完全不透明，却不可见）。
     *
     * <p>注意：{@code extractTransparentBackground} / {@code extractBlurredBackground}
     * 不会自动被调，无需处理。
     */
    @Override
    public void extractBackground(GuiGraphicsExtractor context, int mouseX, int mouseY, float delta) {
        // 透明 Screen：不画任何背景，正交视图需要直接看到世界
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor context, int mouseX, int mouseY, float delta) {
        // 每帧把鼠标逻辑坐标同步进 OrthoView —— raycastBlock() 的平行射线依赖它。
        // 缺这一步会让坐标永久停在 init() 的初值，而 init() 正是在"点击右上角 gizmo
        // 进入正交"那一刻执行，于是表现为「笔刷始终作用在屏幕右上角、拖不动」。
        updateMouse(mouseX, mouseY);
        // 无背景面板,仅绘制右上角 3D 轴 Gizmo
        int[] aa = OrthoView.activeAxis();
        int activePart = aa != null ? OrthoGizmo.partIndex(aa[0], aa[1]) : OrthoGizmo.PART_NONE;
        OrthoGizmo.render(context, this.font, gizmoX, gizmoY,
            OrthoView.getFrameYaw(), OrthoView.getFramePitch(), hoverPart, activePart);
        renderSelectionHud(context);
    }

    /** 左下角“仅正交渲染”状态与操作提示(随视口宽度/高度定位;正交视图操作辅助)。 */
    private void renderSelectionHud(GuiGraphicsExtractor context) {
        boolean enabled = OrthoSelectionRender.isEnabled();
        boolean supported = OrthoSelectionRender.isSupported();
        OrthoSelectionRender.ClipBox box = OrthoSelectionRender.getSelectedBox();
        OrthoSelectionRender.ClipBox applied = OrthoSelectionRender.getAppliedClip();
        Component status;
        if (!enabled) {
            status = Component.translatable("theorem.ortho.select_render.status_off");
        } else if (!supported) {
            status = Component.translatable("theorem.ortho.select_render.status_need_sodium");
        } else if (box == null) {
            status = Component.translatable("theorem.ortho.select_render.status_no_selection");
        } else {
            status = Component.translatable("theorem.ortho.select_render.status_on",
                box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ());
        }
        Component hint = Component.translatable("theorem.ortho.select_render.hud_hint");
        int lineH = this.font.lineHeight;
        int gap = 2;
        int padX = 6;
        int padY = 4;
        int w = Math.max(this.font.width(status), this.font.width(hint));
        int x = 8;
        int y = Math.max(8, this.height - 8 - padY * 2 - gap - lineH * 2);
        context.fill(x - padX, y - padY, x + w + padX, y + lineH * 2 + gap + padY, 0x90000000);
        context.text(this.font, status, x, y,
            (enabled && supported && box != null && applied != null) ? 0xFFFFD45C : 0xFFECECEC, false);
        context.text(this.font, hint, x, y + lineH + gap, 0xFFB9C6D4, false);
    }

    @Override
    public void onClose() {
        // 关闭(Esc)= 退出正交(玩家保留位置,恢复朝向与输入控制)
        releaseImGuiKeys();
        OrthoView.deactivate();
        instance = null;
        super.onClose();
    }

    @Override
    public void removed() {
        // 兜底清理:登出/换世界/其他 Screen 顶替时也会触发(此时 onRenderFrame 可能已
        // 停止,deactivate 不会被调用),确保正交状态/输入控制/Sodium 设置不残留
        super.removed();
        releaseImGuiKeys();
        ready = false;
        instance = null;
        OrthoView.deactivate();
    }
}
