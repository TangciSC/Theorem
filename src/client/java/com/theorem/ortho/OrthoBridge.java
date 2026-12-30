package com.theorem.ortho;

import com.moulberry.axiom.editor.EditorUI;
import com.moulberry.axiom.editor.keybinds.Keybind;
import com.moulberry.axiom.editor.keybinds.Keybinds;
import com.moulberry.axiom.utils.InputHelper;
import com.theorem.tools.mimic.OrthoView;
import com.theorem.tools.mimic.OrthoViewScreen;
import imgui.moulberry92.ImGuiIO;
import imgui.moulberry92.flag.ImGuiKey;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.InputQuirks;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * 正交视图全工具兼容桥（Axiom 32 内置工具 + Theorem 9 工具）。
 *
 * <p>核心事实：正交渲染本身已是全局的（相机/投影/剔除对每个工具生效）；真正受限的是
 * Axiom 的交互与拾取层——它假定"存在原版 Screen 时工具不接收输入/射线"，
 * 并且射线模型是"玩家眼睛 + 鼠标方向"的透视模型。本类提供桥接所需的公共工具：
 * <ul>
 *   <li>让 Axiom 在正交控制界面（{@link OrthoViewScreen}）打开时按"无 Screen"处理输入；</li>
 *   <li>把 Axiom 的鼠标视线替换成正交平行射线（方向 = {@link OrthoView#getViewDirection()}）；</li>
 *   <li>在工具渲染/动作期间提供线程局部的"正交虚拟眼睛"
 *       （{@link OrthoView#getRayOrigin()}，随鼠标位置沿屏幕平面偏移），
 *       使 {@code player.getEyePosition()} 参与构造的射线/Gizmo 判定与画面一致；</li>
 *   <li>正交下屏蔽与正交导航冲突的 Axiom 键位（相机控制 / 中键拾取 / 半径拖拽）。</li>
 * </ul>
 *
 * <p>所有桥接仅在 {@link OrthoView#isActive()} 时生效；退出正交后恢复 Axiom 原生行为。
 */
public final class OrthoBridge {

    /** 正交虚拟眼睛作用域深度（仅客户端线程；工具渲染/动作可嵌套）。 */
    private static final ThreadLocal<Integer> EYE_DEPTH = ThreadLocal.withInitial(() -> 0);
    /**
     * 多采样工具（Lasso / Path / 画笔 pather）的当前采样点。
     * 它们先调用 EditorUI.getMouseLookVector(采样鼠标坐标) 再调用 RayCaster.raycast；
     * 该线程局部变量把采样鼠标坐标传给 RayCaster 桥，用 OrthoView.rayOrigin(采样坐标)
     * 替换射线起点（正交平行射线的每个像素原点不同）。
     */
    private static final ThreadLocal<PendingSample> PENDING_SAMPLE = new ThreadLocal<>();

    private record PendingSample(boolean ndc, float x, float y) {
    }

    /** 已按正交采样点修正的射线（起点 + 正交前向）。 */
    public record PendingRay(Vec3 origin, Vec3 direction) {
    }

    private OrthoBridge() {
    }

    // ==================== 状态判断 ====================

    /** 正交控制界面是否正在生效（正交激活 + OrthoViewScreen 已打开）。 */
    public static boolean isOrthoUiActive() {
        return OrthoView.isActive() && OrthoViewScreen.isOpen();
    }

    /**
     * 对 Axiom 的 {@code Gui.screen()} 判断做"正交 Screen 透明化"：
     * 正交控制界面只负责管理光标/坐标与轴 Gizmo，不应阻断 Axiom 的鼠标工具输入。
     * 其他 Screen（背包/暂停/加载等）保持原样，避免影响正常游戏。
     */
    public static Screen effectiveAxiomScreen(Screen original) {
        if (OrthoView.isActive() && original instanceof OrthoViewScreen) {
            return null;
        }
        return original;
    }

    /**
     * 正交下光标是否位于 Axiom 主视口（而非 ImGui 面板/弹窗）上。
     * Axiom 原生的 {@code Tool.getLookDirection()} 在光标位于面板上时返回 null
     * （{@code EditorUI.isFrameHovered()} 为 false）；正交桥必须保留该语义，
     * 否则鼠标悬停在面板上时仍会拾取世界/高亮 Gizmo。
     */
    public static boolean isHoveringOrthoViewport() {
        return !EditorUI.isActive() || EditorUI.isMainFrameHovered();
    }

    /**
     * Gizmo 尺寸/命中盒的距离基准（不受正交虚拟眼睛影响）。
     * 正交相机现在位于画板锚点（见 OrthoView.applyPlayerState），若仍用真实相机位置，
     * 锚点附近的 Gizmo 距离≈0 会被 Axiom 缩到最小尺寸；这里返回旧的有效相机位置
     * （锚点沿视线后退一个缩放量），让渲染尺寸与命中盒保持与之前一致。
     */
    public static Vec3 actualCameraPosition() {
        if (OrthoView.isActive()) {
            return OrthoView.getGizmoSizeBase();
        }
        Minecraft mc = Minecraft.getInstance();
        return mc.gameRenderer != null && mc.gameRenderer.mainCamera() != null
            ? mc.gameRenderer.mainCamera().position()
            : Vec3.ZERO;
    }

    // ==================== 射线与虚拟眼睛 ====================

    /**
     * 正交前向在 Axiom 相机空间中的向量。
     * Axiom 的 {@code EditorUI.getForwardsVectorRaw} 返回相机空间向量，再由
     * {@code getMouseLookVectorFromForwards} 用 {@code lastViewQuaternion} 旋到世界空间；
     * 这里逆变换正交前向，使所有直接调用 {@code EditorUI.getMouseLookVector*}
     * 或 {@code getForwardsVectorRaw} 的工具在正交下都得到正确的平行射线方向。
     */
    public static Vec3 orthoForwardsInCameraSpace() {
        Vec3 fwd = OrthoView.getViewDirection();
        Quaternionf view = EditorUI.lastViewQuaternion;
        if (view == null) {
            return new Vec3(0.0, 0.0, -1.0);
        }
        Vector3f v = fwd.toVector3f().rotate(new Quaternionf(view).conjugate());
        if (v.lengthSquared() < 1.0E-8) {
            return new Vec3(0.0, 0.0, -1.0);
        }
        v.normalize();
        return new Vec3(v.x, v.y, v.z);
    }

    /** 进入正交流程作用域（工具渲染 / 工具动作）。必须与 {@link #popVirtualEye()} 配对。 */
    public static void pushVirtualEye() {
        EYE_DEPTH.set(EYE_DEPTH.get() + 1);
    }

    /** 退出正交流程作用域。 */
    public static void popVirtualEye() {
        int d = EYE_DEPTH.get();
        if (d <= 1) {
            EYE_DEPTH.set(0);
            PENDING_SAMPLE.remove();   // 作用域结束：避免采样状态泄漏到作用域外的 RayCaster 调用
        } else {
            EYE_DEPTH.set(d - 1);
        }
    }

    /** 当前线程是否处于正交工具作用域内（仅此时才替换 getEyePosition，避免影响原版行为）。 */
    public static boolean isVirtualEyeScoped() {
        return OrthoView.isActive() && EYE_DEPTH.get() > 0;
    }

    /** 正交虚拟眼睛：当前鼠标对应的平行射线起点。 */
    public static Vec3 virtualEye() {
        return OrthoView.getRayOrigin();
    }

    // ==================== 多采样射线桥（Lasso / Path / pather） ====================

    /**
     * 记录一次原始窗口鼠标采样（EditorUI.getMouseForwardsVector / getMouseLookVector 传入的坐标）。
     * 仅在正交虚拟眼睛作用域内记录，避免影响普通流程。
     */
    public static void recordMouseSample(float rawMouseX, float rawMouseY) {
        if (isVirtualEyeScoped()) {
            PENDING_SAMPLE.set(new PendingSample(false, rawMouseX, rawMouseY));
        }
    }

    /** 记录一次 NDC 采样（EditorUI.getForwardsVectorRaw 的 x/y，范围 [-1,1]）。 */
    public static void recordNdcSample(float ndcX, float ndcY) {
        if (isVirtualEyeScoped()) {
            PENDING_SAMPLE.set(new PendingSample(true, ndcX, ndcY));
        }
    }

    /** 清空当前采样状态（直接走 Tool 射线的路径不应误用历史采样）。 */
    public static void clearMouseSample() {
        PENDING_SAMPLE.remove();
    }

    /**
     * RayCaster 桥：若当前存在多采样工具记录的采样点，且传入射线的起点就是当前鼠标的
     * 正交虚拟眼睛（或沿前向的偏移，如 Lasso 的 depth offset），则把原点改到采样像素对应
     * 的正交起点，方向统一为正交前向。
     *
     * @return 修正后的射线；没有采样或传入起点不是眼睛系时返回 null（保持原调用不变）
     */
    public static PendingRay resolvePendingOrthoRay(Vec3 givenStart) {
        PendingSample sample = PENDING_SAMPLE.get();
        if (sample == null) {
            return null;
        }
        PENDING_SAMPLE.remove();
        if (!OrthoView.isActive()) {
            return null;
        }
        Vec3 forward = OrthoView.getViewDirection();
        Vec3 baseEye = OrthoView.getRayOrigin();
        Vec3 delta = givenStart.subtract(baseEye);
        double along = delta.dot(forward);
        Vec3 lateral = delta.subtract(forward.scale(along));
        if (lateral.lengthSqr() > 0.04) {
            // 起点不在当前正交眼睛的平行射线上（可能是别的像素/别的用途）——保守放行
            return null;
        }
        float logicalX;
        float logicalY;
        if (sample.ndc) {
            Minecraft mc = Minecraft.getInstance();
            float w = mc.getWindow().getGuiScaledWidth();
            float h = mc.getWindow().getGuiScaledHeight();
            logicalX = (sample.x + 1.0F) * 0.5F * w;
            logicalY = (1.0F - sample.y) * 0.5F * h;
        } else {
            logicalX = sdlToLogicalX(sample.x);
            logicalY = sdlToLogicalY(sample.y);
        }
        Vec3 sampleEye = OrthoView.rayOrigin(logicalX, logicalY);
        return new PendingRay(sampleEye.add(forward.scale(along)), forward);
    }

    // ==================== 输入与坐标 ====================

    /**
     * SDL 窗口坐标（物理像素）→ MC Screen 逻辑坐标（与 OrthoViewScreen 的 mouseX/mouseY 同系）。
     * Axiom 激活时其 SDL 事件包装会把传给 MC 的鼠标坐标减去 frameX/frameY，
     * 这里与 Axiom 保持一致，保证 SDL 层点击命中与 Screen 内绘制/命中完全一致。
     */
    public static float sdlToLogicalX(double rawX) {
        Minecraft mc = Minecraft.getInstance();
        double offset = EditorUI.isActive() ? EditorUI.frameX : 0.0;
        int ww = Math.max(1, mc.getWindow().getWidth());
        return (float) ((rawX - offset) * mc.getWindow().getGuiScaledWidth() / ww);
    }

    /** 见 {@link #sdlToLogicalX(double)}。 */
    public static float sdlToLogicalY(double rawY) {
        Minecraft mc = Minecraft.getInstance();
        double offset = EditorUI.isActive() ? EditorUI.frameY : 0.0;
        int wh = Math.max(1, mc.getWindow().getHeight());
        return (float) ((rawY - offset) * mc.getWindow().getGuiScaledHeight() / wh);
    }

    /** Shift 是否按下（SDL 原始状态，Screen 打开时也可用）。 */
    public static boolean isShiftDownRaw() {
        if (InputHelper.isShiftDownRaw(Minecraft.getInstance().getWindow().handle())) {
            return true;
        }
        // 兜底：Screen 打开时由 OrthoViewScreen 转发按键并同步 ImGui 修饰键，
        // 若 SDL 原始状态与事件时序有偏差，ImGui 的 Shift 状态同样代表"按住 Shift"。
        return EditorUI.isActive() && EditorUI.getIO().getKeyShift();
    }

    /**
     * 把当前 Shift/Ctrl/Alt/Super 原始状态同步给 ImGui IO。
     * 原版 Axiom 在 Screen 打开时不会把键盘事件喂给 ImGui，导致
     * {@code Tool.isShiftDown()} / {@code EditorUI.isCtrlOrCmdDown()} 读到过期值；
     * 正交桥通过 OrthoViewScreen 转发按键并同步修饰键状态。
     */
    public static void syncImGuiModifiers() {
        if (!EditorUI.isActive()) {
            return;
        }
        long window = Minecraft.getInstance().getWindow().handle();
        boolean shift = InputHelper.isShiftDownRaw(window);
        boolean ctrl = InputHelper.isCtrlDownRaw(window);
        boolean alt = InputHelper.isAltDownRaw(window);
        boolean sup = InputHelper.isSuperDownRaw(window);
        if (InputQuirks.REPLACE_CTRL_KEY_WITH_CMD_KEY) {
            boolean tmp = ctrl;
            ctrl = sup;
            sup = tmp;
        }
        ImGuiIO io = EditorUI.getIO();
        io.addKeyEvent(ImGuiKey.ImGuiMod_Shift, shift);
        io.addKeyEvent(ImGuiKey.ImGuiMod_Ctrl, ctrl);
        io.addKeyEvent(ImGuiKey.ImGuiMod_Alt, alt);
        io.addKeyEvent(ImGuiKey.ImGuiMod_Super, sup);
    }

    /**
     * 正交下需要屏蔽的 Axiom 键位（避免与正交导航争用同一输入）：
     * <ul>
     *   <li>{@code ROTATE_CAMERA}（默认左键拖拽）、{@code ARCBALL_CAMERA}（Ctrl+左键）、
     *       {@code PAN_CAMERA}（Ctrl+右键）、{@code CROSSHAIR_CAMERA}（右键）：Axiom 相机控制；</li>
     *   <li>{@code PICK_BLOCK}（默认中键）：与正交中键轨道旋转冲突；</li>
     *   <li>{@code ADJUST_RADIUS}（默认 Ctrl+中键）：与正交中键轨道旋转冲突
     *       （半径可在正交下用滚轮触发工具滚轮动作调整）。</li>
     * </ul>
     * 只拦截 {@code isPressed}，不改变 {@code isDown}/{@code isDownRaw} 的原始状态语义。
     */
    public static boolean isOrthoSuppressedKeybind(Keybind keybind) {
        return keybind == Keybinds.ROTATE_CAMERA
            || keybind == Keybinds.ARCBALL_CAMERA
            || keybind == Keybinds.PAN_CAMERA
            || keybind == Keybinds.CROSSHAIR_CAMERA
            || keybind == Keybinds.PICK_BLOCK
            || keybind == Keybinds.ADJUST_RADIUS;
    }
}
