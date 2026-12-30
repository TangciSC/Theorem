package com.morescript.tools.mimic;

import com.moulberry.axiom.UserAction;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.lwjgl.sdl.SDLMouse;

/**
 * 正交视图控制界面(透明 Screen 方案):
 * 原版 Screen 打开时由 MC 自动管理光标(CURSOR_NORMAL,无锁定虚拟坐标问题),
 * mouseMoved 提供精确的逻辑窗口坐标(与 scaledWidth 同系),射线命中因此可靠。
 * UI:3D 轴 Gizmo 悬浮于屏幕右上角(无背景/无面板,Blender 导航小部件风格),
 *     点击轴端切 6 方向视图、悬停高亮、当前视图端白环;Esc 关闭退出。
 * 交互:滚轮缩放、中键拖拽轨道旋转(OrthoView GLFW 直读)、WASD 平移。
 * shouldPause=false 不暂停游戏,世界渲染与等色彩绘制不受影响。
 *
 * 快捷键(Screen 打开时 MC 键盘事件被 Screen 捕获,KeyBinding 不更新 pressed,
 * Axiom 的 Keybinds 轮询全部失效 —— 这里在 keyPressed 边沿转发到 Axiom 官方
 * UserAction 分发链,恢复 Enter(体素化)/Ctrl+Z(撤销)/Ctrl+Y(重做))。
 */
public final class OrthoViewScreen extends Screen {

    private static OrthoViewScreen instance;

    /** 当前悬停的 gizmo 控制点(mouseMoved 更新,绘制加亮)。 */
    private int hoverPart = OrthoGizmo.PART_NONE;
    /** Gizmo 中心(右上角,init 随窗口尺寸计算)。 */
    private float gizmoX;
    private float gizmoY;
    /** Enter 边沿检测(按住不重复触发)。 */
    private boolean enterDown;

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
        if (com.morescript.client.ScreenTracker.getCurrent() == instance) {
            mc.setScreenAndShow(null);
        }
        instance = null;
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
        double mouseX = event.x(), mouseY = event.y();
        int button = event.button();   // 26.3：SDL 编号 1=左、2=中、3=右（旧 GLFW 是 0=左）
        // 点击瞬间立即同步坐标:点击可能紧跟一次笔刷动作，不能等下一帧的
        // extractRenderState(否则本次点击仍落在旧坐标上)。
        updateMouse(mouseX, mouseY);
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
        return super.mouseClicked(event, doubled);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        // 滚轮缩放(Blender 正交 zoom 语义:上滚 = 视口半宽缩小 = 放大)
        if (verticalAmount != 0.0) {
            OrthoView.setDistance(OrthoView.getDistance() * (float) (1.0 - 0.1 * verticalAmount));
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
    }

    @Override
    public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
        // 26.3：KeyEvent 改为 record(key, keycode, modifiers) 且不再有 scancode()；
        // event.key() = SDL scancode（InputConstants 的取值空间），与旧 GLFW 键码语义对齐。
        // Screen 打开时 KeyBinding 失效,转发到 Axiom UserAction 分发链
        // (UserAction.ENTER → 当前工具 callAction,即 MimicBrush 体素化;
        //  UNDO/REDO → Axiom 全局撤销/重做,等色彩与等形状放置均覆盖)
        int keyCode = event.key();
        if (keyCode == InputConstants.KEY_RETURN || keyCode == InputConstants.KEY_NUMPADENTER) {
            if (!enterDown) {
                UserAction.ENTER.call(null);
            }
            enterDown = true;
            return true;
        }
        if (Minecraft.getInstance().hasControlDown()) {
            if (keyCode == InputConstants.KEY_Z) {
                UserAction.UNDO.call(null);
                return true;
            }
            if (keyCode == InputConstants.KEY_Y) {
                UserAction.REDO.call(null);
                return true;
            }
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean keyReleased(net.minecraft.client.input.KeyEvent event) {
        int keyCode = event.key();
        if (keyCode == InputConstants.KEY_RETURN || keyCode == InputConstants.KEY_NUMPADENTER) {
            enterDown = false;
            return true;
        }
        return super.keyReleased(event);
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
    }

    @Override
    public void onClose() {
        // 关闭(Esc)= 退出正交(玩家保留位置,恢复朝向与输入控制)
        OrthoView.deactivate();
        instance = null;
        super.onClose();
    }

    @Override
    public void removed() {
        // 兜底清理:登出/换世界/其他 Screen 顶替时也会触发(此时 onRenderFrame 可能已
        // 停止,deactivate 不会被调用),确保正交状态/输入控制/Sodium 设置不残留
        super.removed();
        instance = null;
        OrthoView.deactivate();
    }
}
