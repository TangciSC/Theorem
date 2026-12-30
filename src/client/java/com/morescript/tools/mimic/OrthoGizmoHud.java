package com.morescript.tools.mimic;

import com.morescript.ide.MoreScriptConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.Camera;
import org.lwjgl.sdl.SDLMouse;

/**
 * 全局正交 Gizmo(HUD 层,不依赖任何工具):
 * 配置开启后常驻显示于屏幕右上角(非正交激活时),跟随当前相机朝向旋转 ——
 * 点击轴端自动进入/切换正交,即 Blender 式"视图导航小部件"。
 *
 * 鼠标坐标限制(字节码验证):正常游玩时光标锁定(CURSOR_DISABLED),
 * mc.mouseHandler 的 x/y 为虚拟坐标(从锁定点累积偏移),不能用于绝对定位,
 * 故锁定模式下点击一律放行(不影响游戏);光标可用时(Axiom 编辑器/其他 Screen
 * 未锁定时)精确命中。正交激活后由 OrthoViewScreen 接管绘制与交互,此处跳过。
 *
 * <p>26.3：按钮编号改为 SDL 语义（{@code SDLMouse.SDL_BUTTON_LEFT=1}，
 * 旧 GLFW 是 0=左键）。
 */
public final class OrthoGizmoHud {

    /** 当前悬停 gizmo 控制点(光标可用时由 MouseGizmoMixin 更新)。 */
    private static int hoverPart = OrthoGizmo.PART_NONE;

    private OrthoGizmoHud() {}

    public static int getHoverPart() {
        return hoverPart;
    }

    public static void setHoverPart(int part) {
        hoverPart = part;
    }

    /** HUD 渲染(非正交激活且无其他 Screen 时);配置关闭/无世界时跳过。 */
    public static void render(GuiGraphicsExtractor ctx, Font tr) {
        Minecraft mc = Minecraft.getInstance();
        if (OrthoView.isActive()) return;                    // 正交中由 OrthoViewScreen 绘制
        if (com.morescript.client.ScreenTracker.isScreenOpen()) return;                // 其他 Screen(背包等)不显示,避免干扰
        if (!MoreScriptConfig.isOrthoRenderEnabled()) return;
        if (mc.level == null || mc.player == null) return;
        // 26.2 迁移：Options.hudHidden 字段已移除（F1 隐藏 HUD 的状态不再暴露）。
        // 该守卫省略：F1 时 gizmo 仍会显示，属可接受的轻微行为差异。
        float x = OrthoGizmo.topRightX(mc.getWindow().getGuiScaledWidth());
        float y = OrthoGizmo.topRightY();
        // 跟随当前相机朝向:世界轴在玩家视角下的方向(与正交渲染同一旋转约定)
        Camera cam = mc.gameRenderer.mainCamera();
        OrthoGizmo.render(ctx, tr, x, y, cam.yRot(), cam.xRot(), hoverPart, OrthoGizmo.PART_NONE);
    }

    /**
     * 鼠标悬停更新(x/y 为与渲染同系的坐标:Axiom 激活 = viewport 内 1:1,
     * 否则 = 逻辑窗口坐标,换算由各 mixin 完成):光标可用且非正交时更新
     * gizmo 悬停高亮;其余情况置空。
     */
    public static void onMouseMove(float x, float y) {
        Minecraft mc = Minecraft.getInstance();
        if (OrthoView.isActive() || com.morescript.client.ScreenTracker.isScreenOpen()) {
            hoverPart = OrthoGizmo.PART_NONE;
            return;
        }
        if (!MoreScriptConfig.isOrthoRenderEnabled() || mc.level == null || mc.player == null) {
            hoverPart = OrthoGizmo.PART_NONE;
            return;
        }
        if (mc.mouseHandler.isMouseGrabbed()) {
            hoverPart = OrthoGizmo.PART_NONE;                // 锁定模式虚拟坐标,不参与悬停
            return;
        }
        float gx = OrthoGizmo.topRightX(mc.getWindow().getGuiScaledWidth());
        float gy = OrthoGizmo.topRightY();
        hoverPart = OrthoGizmo.hitTest(x, y, gx, gy,
            mc.gameRenderer.mainCamera().yRot(), mc.gameRenderer.mainCamera().xRot());
    }

    /**
     * 鼠标点击(坐标约定同上):命中轴端 → 进入/切换正交并消费点击
     * (阻止攻击等游戏交互);其余放行。
     */
    public static boolean onMouseClick(float x, float y, int button) {
        Minecraft mc = Minecraft.getInstance();
        if (OrthoView.isActive()) return false;              // Screen 已接管
        if (com.morescript.client.ScreenTracker.isScreenOpen()) return false;          // 其他 Screen 打开时不干预
        if (!MoreScriptConfig.isOrthoRenderEnabled()) return false;
        if (mc.level == null || mc.player == null) return false;
        if (button != SDLMouse.SDL_BUTTON_LEFT) return false;   // 26.3：SDL 编号 1=左键
        // 光标锁定(正常游玩)时坐标为虚拟值,命中不可靠 → 放行
        if (mc.mouseHandler.isMouseGrabbed()) return false;
        float gx = OrthoGizmo.topRightX(mc.getWindow().getGuiScaledWidth());
        float gy = OrthoGizmo.topRightY();
        int part = OrthoGizmo.hitTest(x, y, gx, gy,
            mc.gameRenderer.mainCamera().yRot(), mc.gameRenderer.mainCamera().xRot());
        hoverPart = part;   // 点击同步悬停反馈
        if (part >= 0 && part <= 5) {
            OrthoView.enterAxisView(OrthoGizmo.partAxis(part), OrthoGizmo.partSign(part));
            return true;
        }
        // 中心圆盘(HUD 模式)不消费,点击穿透(攻击/放置);
        // Screen 模式下中心圆盘由 Screen 兜住无动作 —— 行为可接受,与 Blender 一致
        return false;
    }
}
