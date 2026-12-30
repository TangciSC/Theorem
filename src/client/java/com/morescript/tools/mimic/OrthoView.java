package com.morescript.tools.mimic;

import com.moulberry.axiom.editor.EditorMovementControls;
import com.moulberry.axiom.editor.EditorUI;
import com.moulberry.axiom.tools.Tool;
import com.moulberry.axiom.RayCaster;
import com.mojang.blaze3d.platform.InputConstants;
import com.morescript.ui.SdlCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.Camera;
import net.minecraft.world.entity.player.Player;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.lwjgl.sdl.SDLMouse;

/**
 * 正交视图(最终架构):玩家飞临画板前的正交查看/绘制视图。
 *
 * 设计要点(综合研究结论):
 * - 玩家实体 = 画板锚点 − 视图方向×距离(画板前/上方,画板恒投影屏幕中心,对称正交即可);
 *   朝向强制为视图朝向(与渲染注入一致),退出恢复进入前朝向并保留最后位置。
 * - 旋转注入 rotationXYZ(pitch, yaw−π, 0) 与 MC 相机约定同构;输入方向(WASD/轨道旋转)
 *   由同一 yaw/pitch 解析解生成,无任何特判。
 * - 轨道旋转:中键拖拽 = 偏航绕世界 Z + 俯仰绕相机 X,俯仰钳制 ±90°
 *   (数值验证:rotationXYZ(pitch, yaw−π, 0) 与 MC view(rotationYXZ 共轭)
 *   在 ±90° 向量级零误差等价,精确 90° 安全)。
 * - 平滑:朝向/距离每帧向目标收敛;渲染注入/投影/射线统一使用"帧快照"
 *   (frameYaw/framePitch/frameDistance —— 注入发生在平滑推进之前),保证命中与画面严格同帧。
 * - 鼠标:由 OrthoViewScreen 提供(原版 Screen 管理光标,坐标 = 逻辑窗口坐标,精确可靠),
 *   根治 CURSOR_DISABLED 虚拟坐标问题;NDC = 2·mouse/scaled − 1。
 * - 平行射线:正交下 Axiom 反投影退化(透视专用),自建与画面一致的射线。
 * - 状态机:登出/换世界自动退出;工具/模式/配置防呆;进入首帧立即强制玩家状态。
 */
public final class OrthoView {

    /** 视角模式(轴视图预设;NORMAL = 退出正交)。 */
    public enum Mode {
        NORMAL, XY, YZ, ZX
    }

    private static boolean active;
    /** 目标视图朝向(自由轨道旋转 / 轴视图预设)。 */
    private static float yaw;
    private static float pitch;
    /** 渲染用插值朝向(每帧向目标收敛)。 */
    private static float renderYaw;
    private static float renderPitch;
    /** 本帧画面实际朝向/距离快照(渲染注入发生在平滑推进之前,射线/玩家状态须用同一值)。 */
    private static float frameYaw;
    private static float framePitch;
    private static float frameDistance;
    /** 画板锚点(轨道中心/平移对象,玩家位于其前方)。 */
    private static Vec3 center = new Vec3(0, 0, 0);
    /** 观察距离 = 视口半宽(格),1~512。 */
    private static float distance = 24f;
    private static float renderDistance = 24f;
    /**
     * 观察距离下限（格）。必须 ≥ {@link OrthoCameraCore#MIN_HALF_SIZE}（8）：
     * {@code Frustum.offsetToFullyIncludeCameraCube(8)} 在正交盒横截面不足 8 格时
     * 循环不收敛，会卡死主线程（详见 {@link OrthoCameraCore} 类注释第 2 条）。
     */
    public static final float MIN_DISTANCE = 8f;
    public static final float MAX_DISTANCE = 512f;
    /** 进入正交时的玩家朝向(退出恢复)。 */
    private static float savedYaw;
    private static float savedPitch;
    /** 进入正交时的玩家 yaw(ZX 俯视屏幕上方基准)。 */
    private static float enterYaw;
    private static EditorMovementControls savedControls;
    /** 当前鼠标逻辑坐标(OrthoViewScreen 提供,0..scaledWidth/Height)。 */
    private static float mouseX;
    private static float mouseY;

    /** 轨道旋转灵敏度(度/像素)。 */
    private static final float ROTATE_SENS = 0.25f;
    /** 俯仰钳制(±90,精确垂直视图安全 —— 数值验证见类注释)。 */
    private static final float PITCH_LIMIT = 90f;
    /** 平滑插值系数(每帧向目标收敛比例)。 */
    private static final float SMOOTH = 0.25f;
    /** 轴视图高亮容差(度)。 */
    private static final float AXIS_EPS = 2f;

    private static float lastMouseX, lastMouseY;
    private static boolean mouseInited;

    private OrthoView() {}

    public static boolean isActive() { return active; }

    public static Vec3 getCenter() { return center; }

    public static float getDistance() { return distance; }

    /** 渲染用朝向(插值值),供旋转注入使用。 */
    public static float getRenderYaw() { return renderYaw; }

    public static float getRenderPitch() { return renderPitch; }

    /** 本帧画面实际朝向(渲染注入/射线使用的帧快照,onRenderFrame 开头取值)。 */
    public static float getFrameYaw() { return frameYaw; }

    public static float getFramePitch() { return framePitch; }

    /**
     * 本帧画面实际观察距离(帧快照)。渲染投影矩阵、相机位置(applyPlayerState)与
     * 射线(raycastBlock)必须同源使用本值,否则画面与命中会差一个平滑步长。
     */
    public static float getFrameDistance() { return frameDistance; }

    /** 设置观察距离,限制在 [MIN_DISTANCE, MAX_DISTANCE] = [8, 512]。 */
    public static void setDistance(float d) {
        distance = Math.max(MIN_DISTANCE, Math.min(MAX_DISTANCE, d));
    }

    /** 视口中心更新(画板移动后同步,预留 API)。 */
    public static void setCenter(Vec3 c) {
        if (c != null) center = c;
    }

    /** 由 OrthoViewScreen 写入当前鼠标逻辑坐标(0..scaledWidth/Height)。 */
    public static void setMousePos(float x, float y) {
        mouseX = x;
        mouseY = y;
    }

    /**
     * 全局 gizmo 点击入口(点击轴端):未激活则进入正交并平滑过渡到该轴 6 方向视图,
     * 已激活则直接切换视图。
     */
    public static void enterAxisView(int axis, int sign) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) return;
        // 实验性开关门控:未启用正交渲染时拒绝进入
        if (!com.morescript.ide.MoreScriptConfig.isOrthoRenderEnabled()) {
            return;
        }
        boolean firstEnter = !active;
        if (firstEnter) {
            enterOrtho();
        }
        active = true;
        float[] t = axisViewTarget(axis, sign);
        setView(t[0], t[1]);
        if (firstEnter) {
            applyPlayerState(mc, mc.player);
        }
    }

    /** 首次进入正交的初始化:保存玩家朝向/输入控制,取画板锚点,打开控制界面。 */
    private static void enterOrtho() {
        Minecraft mc = Minecraft.getInstance();
        savedYaw = mc.player.getYRot();
        savedPitch = mc.player.getXRot();
        enterYaw = mc.player.getYRot();
        savedControls = EditorUI.movementControls;
        EditorUI.movementControls = EditorMovementControls.none();
        Vec3 picked = pickCenter();
        center = picked != null ? picked : mc.player.position();   // 画板锚点 = 准星点(防御 null,回退玩家位置)
        // 从玩家当前视角开始,平滑过渡到轴视图
        yaw = enterYaw;
        pitch = mc.player.getXRot();
        renderYaw = enterYaw;
        renderPitch = mc.player.getXRot();
        frameYaw = renderYaw;      // 同步帧快照(正交控制界面 init 即读,避免悬停初值错向)
        framePitch = renderPitch;
        distance = 24f;
        renderDistance = 24f;
        mouseInited = false;
        SodiumCompat.apply(true);   // 关闭 Sodium face culling(大缩放面缺失修复)
        OrthoViewScreen.open();     // 打开正交控制界面(管理光标与鼠标坐标)
    }

    /** 设置目标视图朝向(任意角度,平滑过渡);坐标轴小部件点击调用。 */
    public static void setView(float tyaw, float tpitch) {
        yaw = tyaw;
        pitch = Math.max(-PITCH_LIMIT, Math.min(PITCH_LIMIT, tpitch));
    }

    /**
     * 轴视图目标朝向(Blender 6 方向):axis 0=X 1=Y 2=Z,sign 1=正端 -1=负端。
     * 看向该轴方向即为轴视图(如 +Z → XY 正面,-X → YZ,-Y → ZX 俯视)。
     */
    public static float[] axisViewTarget(int axis, int sign) {
        return switch (axis) {
            case 0 -> sign > 0 ? new float[]{270f, 0f} : new float[]{90f, 0f};       // +X / -X
            case 1 -> sign > 0 ? new float[]{0f, -90f} : new float[]{enterYaw, 90f};  // +Y / -Y(俯视保持进入朝向)
            default -> sign > 0 ? new float[]{0f, 0f} : new float[]{180f, 0f};       // +Z / -Z
        };
    }

    /** 当前(帧快照朝向,与画面同帧)匹配的轴视图(6 方向,容差 2°);返回 {axis, sign},自由视角返回 null。 */
    public static int[] activeAxis() {
        if (!active) return null;
        for (int axis = 0; axis < 3; axis++) {
            for (int sign : new int[]{1, -1}) {
                float[] t = axisViewTarget(axis, sign);
                if (Math.abs(wrapAngle(frameYaw - t[0])) <= AXIS_EPS
                    && Math.abs(framePitch - t[1]) <= AXIS_EPS) {
                    return new int[]{axis, sign};
                }
            }
        }
        return null;
    }

    /** 当前视图标签(如 "Z+"/"X-"/"Y-"),自由视角返回 null(坐标轴小部件显示用)。 */
    public static String axisLabel() {
        int[] a = activeAxis();
        if (a == null) return null;
        String name = switch (a[0]) {
            case 0 -> "X";
            case 1 -> "Y";
            default -> "Z";
        };
        return name + (a[1] > 0 ? "+" : "-");
    }

    /** 当前(渲染)朝向是否接近轴视图预设(UI 高亮,容差 2°)。 */
    public static boolean isAxisActive(Mode m) {
        if (!active) return false;
        int[] a = activeAxis();
        if (a == null) return false;
        return switch (m) {
            case XY -> a[0] == 2 && a[1] > 0;   // Z+
            case YZ -> a[0] == 0 && a[1] < 0;   // X-
            case ZX -> a[0] == 1 && a[1] < 0;   // Y-
            default -> false;
        };
    }

    /** 当前模式(最近轴视图,供 CloudMixin 等门控;自由视角返回 NORMAL)。 */
    public static Mode getMode() {
        if (!active) return Mode.NORMAL;
        if (isAxisActive(Mode.ZX)) return Mode.ZX;
        if (isAxisActive(Mode.XY)) return Mode.XY;
        if (isAxisActive(Mode.YZ)) return Mode.YZ;
        return Mode.NORMAL;
    }

    /** 退出正交:玩家保留最后位置,恢复进入前朝向与 Axiom 输入控制,关闭控制界面。 */
    public static void deactivate() {
        if (!active) return;
        active = false;
        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        if (player != null) {
            player.setYRot(savedYaw);
            player.setXRot(savedPitch);
        }
        if (savedControls != null) {
            EditorUI.movementControls = savedControls;
        }
        savedControls = null;
        SodiumCompat.apply(false);   // 恢复 Sodium face culling 用户设置
        OrthoViewScreen.closeIfOpen();
    }

    /** 初始视口中心:准星指向方块,未命中则玩家前方 10 格。 */
    private static Vec3 pickCenter() {
        try {
            Minecraft mc = Minecraft.getInstance();
            Player player = mc.player;
            if (player == null) return null;
            RayCaster.RaycastResult hit = Tool.raycastBlock();
            if (hit != null) {
                BlockPos pos = hit.blockPos();
                return new Vec3(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
            }
            return player.getEyePosition(1.0f).add(player.getViewVector(1.0f).scale(10.0));
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== 每帧渲染挂点(OrthoProjectionMixin 调用) ====================

    /** 渲染帧入口:输入处理 + 平滑推进 + 玩家状态强制。 */
    public static void onRenderFrame(Camera camera) {
        if (!active) return;
        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        // 防呆:玩家/世界缺失(登出/换世界)时立即退出,避免状态卡死
        if (player == null || mc.level == null) {
            deactivate();
            return;
        }
        // 防呆:实验性开关被关闭时自动退出正交
        if (!com.morescript.ide.MoreScriptConfig.isOrthoRenderEnabled()) {
            deactivate();
            return;
        }

        // 快照本帧画面实际朝向/距离(渲染注入在 renderWorld 中、平滑推进之前取值)
        frameYaw = renderYaw;
        framePitch = renderPitch;
        frameDistance = renderDistance;

        handleInput(mc, player);
        advanceSmooth();

        applyPlayerState(mc, player);
    }

    /** 强制玩家位置/朝向到画板前(与渲染同帧快照一致;进入首帧与每帧共用)。 */
    private static void applyPlayerState(Minecraft mc, Player player) {
        Vec3 dir = viewDir(frameYaw, framePitch);
        Vec3 pos = clampToAir(mc, center.subtract(dir.scale(frameDistance)), dir);
        player.setPos(pos.x, pos.y, pos.z);
        player.setDeltaMovement(Vec3.ZERO);
        player.setYRot(frameYaw);
        player.setXRot(framePitch);
    }

    /** 朝向/距离平滑插值(每帧向目标收敛,轴视图切换/旋转/缩放无跳变)。 */
    private static void advanceSmooth() {
        renderYaw = wrapAngle(renderYaw + wrapAngle(yaw - renderYaw) * SMOOTH);
        renderPitch += (pitch - renderPitch) * SMOOTH;
        renderDistance += (distance - renderDistance) * SMOOTH;
    }

    /** 角度回绕到 (-180, 180]。 */
    private static float wrapAngle(float a) {
        float r = a % 360f;
        if (r > 180f) r -= 360f;
        if (r <= -180f) r += 360f;
        return r;
    }

    // ==================== 投影矩阵(渲染/剔除共用,对称正交) ====================

    /**
     * 通用正交矩阵入口(自定义 scale 时使用);渲染路径请走 {@link #createRenderOrthoMatrix()},
     * 剔除路径走 {@link #createCullOrthoMatrix()} —— 后两者用帧快照尺寸,与相机位置/射线同源。
     * 对称正交:玩家位于画板前(center − dir×dist),画板在相机空间
     * (0,0,−dist) 恰投影于屏幕中心,无需投影偏移。
     * 深度方向遵循 MC 26.2 的反向 Z(见 OrthoCameraCore 类注释)。
     */
    public static Matrix4f createOrthoMatrix(float scale, float minScale) {
        return OrthoCameraCore.createOrthoMatrix(scale, minScale);
    }

    /**
     * 本帧渲染用正交矩阵:半高 = 帧快照距离,半宽按窗口宽高比。
     * 与 applyPlayerState 放置相机、raycastBlock 生成射线使用同一帧快照,保证画面与命中一致。
     */
    public static Matrix4f createRenderOrthoMatrix() {
        return OrthoCameraCore.createOrthoMatrix(frameDistance, 0f);
    }

    /**
     * 剔除用正交矩阵:尺寸为渲染盒的 CULL_PADDING 倍。
     * Camera.update() 内取剔除矩阵时本帧 frameDistance 尚未刷新(只能拿到上一帧快照),
     * 余量用于覆盖平滑插值造成的尺寸差与旋转差,避免缩放动画中边缘区块被误剔除;
     * 深度参数经同一工厂方法生成,与渲染矩阵逐项一致。
     */
    public static Matrix4f createCullOrthoMatrix() {
        Minecraft mc = Minecraft.getInstance();
        float aspect = mc.getWindow().getWidth()
            / (float) Math.max(1, mc.getWindow().getHeight());
        float pad = OrthoCameraCore.CULL_PADDING;
        return OrthoCameraCore.createOrthoMatrixForSize(
            frameDistance * aspect * pad,
            frameDistance * pad);
    }

    // ==================== 输入:WASD 平移 / 中键轨道旋转 / Shift 空格 缩放 ====================

    private static void handleInput(Minecraft mc, Player player) {
        Options o = mc.options;
        Vec3 right = screenRight(yaw);
        Vec3 up = screenUp(yaw, pitch);

        // 中键拖拽 = 轨道旋转(Blender 转盘:偏航绕世界 Z + 俯仰绕相机 X,增量累积)
        // 鼠标坐标来自 OrthoViewScreen(逻辑坐标,精确可靠)
        boolean middleDown = isMouseDown(mc, SDLMouse.SDL_BUTTON_MIDDLE);
        if (middleDown) {
            float mx = mouseX, my = mouseY;
            if (!mouseInited) {
                lastMouseX = mx;
                lastMouseY = my;
                mouseInited = true;
            }
            float dx = mx - lastMouseX, dy = my - lastMouseY;
            lastMouseX = mx;
            lastMouseY = my;
            if (dx != 0 || dy != 0) {
                yaw = wrapAngle(yaw + dx * ROTATE_SENS);
                pitch = Math.max(-PITCH_LIMIT, Math.min(PITCH_LIMIT, pitch + dy * ROTATE_SENS));
            }
        } else {
            mouseInited = false;
        }

        // 平移速度绑定飞行速度(滑块 1x ≈ 步行 4.3 blocks/s,随 Axiom 滑块等比放大);
        // 疾跑加速;按帧时长(tick)规范化,帧率无关
        float dt = mc.getDeltaTracker().getRealtimeDeltaTicks();
        float flySpeed = player.getAbilities().getFlyingSpeed();
        if (!(flySpeed > 0f)) flySpeed = 0.05f;   // 防御:异常值回退默认
        float blocksPerSec = flySpeed * 86.34f;
        // Screen 打开时 KeyBinding.isPressed 恒 false(键盘事件被 Screen 屏蔽),
        // 故 WASD/疾跑以 SDL 键盘状态直读为主,KeyBinding 仅兜底(改键用户于 Screen 关闭时生效)
        boolean sprint = isKeyDown(mc, InputConstants.KEY_LCONTROL)
            || isKeyDown(mc, InputConstants.KEY_RCONTROL) || o.keySprint.isDown();
        if (sprint) blocksPerSec *= 1.3f;
        float step = blocksPerSec / 20f * dt;

        // 画板平面内平移:W = 屏幕上方,S = 下方,A = 屏幕左,D = 右;斜向输入归一化
        boolean keyW = isKeyDown(mc, InputConstants.KEY_W) || o.keyUp.isDown();
        boolean keyS = isKeyDown(mc, InputConstants.KEY_S) || o.keyDown.isDown();
        boolean keyA = isKeyDown(mc, InputConstants.KEY_A) || o.keyLeft.isDown();
        boolean keyD = isKeyDown(mc, InputConstants.KEY_D) || o.keyRight.isDown();
        Vec3 input = Vec3.ZERO;
        if (keyW) input = input.add(up);
        if (keyS) input = input.subtract(up);
        if (keyA) input = input.subtract(right);
        if (keyD) input = input.add(right);
        if (input.lengthSqr() > 1.0E-8) {
            if (input.lengthSqr() > 1.0) input = input.normalize();
            center = center.add(input.scale(step));
        }

        // 靠近/远离 = 视口半宽缩放(Blender 正交 zoom 语义),速度 = 飞行上升/下降速度
        boolean shiftDown = isKeyDown(mc, InputConstants.KEY_LSHIFT)
            || isKeyDown(mc, InputConstants.KEY_RSHIFT) || o.keyShift.isDown();
        boolean spaceDown = isKeyDown(mc, InputConstants.KEY_SPACE) || o.keyJump.isDown();
        float dStep = flySpeed * 3.0f * dt;
        if (shiftDown) setDistance(distance - dStep);
        if (spaceDown) setDistance(distance + dStep);
    }

    /**
     * SDL 键盘直读(26.3 起 GLFW 已移除)。
     * {@code InputConstants.isKeyDown} 内部就是 {@code SDLKeyboard.SDL_GetKeyboardState()}，
     * 与旧 GLFW 直读同样绕开 Axiom/ImGui 的键位捕获。
     */
    private static boolean isKeyDown(Minecraft mc, int key) {
        return InputConstants.isKeyDown(key);
    }

    /** SDL 鼠标按键直读(button 为 SDL 编号：1=左、2=中、3=右)。 */
    private static boolean isMouseDown(Minecraft mc, int button) {
        return SdlCompat.isMouseDown(button);
    }

    // ==================== 平行射线(与画面一致的正交命中) ====================

    /**
     * 正交激活时的方块命中(平行射线,与画面完全一致):
     * Axiom 的 EditorUI 反投影是透视专用,正交矩阵下退化,故自建射线:
     * 原点 = 相机位置 + 屏幕平面偏移(R⁻¹·(nx·w, ny·h, 0)),方向 = 视图方向。
     * 鼠标坐标由 OrthoViewScreen 提供(逻辑窗口坐标,精确可靠);
     * 屏幕中心即画板。未激活回退 Axiom 透视射线。
     */
    public static RayCaster.RaycastResult raycastBlock() {
        Minecraft mc = Minecraft.getInstance();
        if (!active || mc.player == null || mc.level == null) {
            return Tool.raycastBlock();
        }
        try {
            Vec3 camPos = mc.gameRenderer.mainCamera().position();
            // 视图旋转(与本帧画面渲染注入完全一致:平滑推进前的快照朝向)
            Quaternionf q = new Quaternionf().rotationXYZ(
                framePitch * 0.017453292F, frameYaw * 0.017453292F - (float) java.lang.Math.PI, 0f);
            // 鼠标逻辑坐标 → NDC(与 OrthoViewScreen 提供的坐标同系;缩放因子在
            // 逻辑→物理→NDC 换算中抵消,NDC = 2·mouse/scaled − 1)
            float winW = mc.getWindow().getGuiScaledWidth();
            float winH = mc.getWindow().getGuiScaledHeight();
            float nx = winW > 0 ? (float) (2.0 * mouseX / winW - 1.0) : 0f;
            float ny = winH > 0 ? (float) (1.0 - 2.0 * mouseY / winH) : 0f;
            // 正交半宽高(渲染矩阵同款,用帧快照距离保证与画面同帧)
            float w = frameDistance * mc.getWindow().getWidth()
                / Math.max(1, mc.getWindow().getHeight());
            // 平行射线:原点 = 相机位置 + 屏幕平面偏移,方向 = 视图方向
            Vector3f p = new Vector3f(nx * w, ny * frameDistance, 0f);
            p.rotate(q.conjugate(new Quaternionf()));
            Vec3 origin = camPos.add(p.x, p.y, p.z);
            Vec3 dir = viewDir(frameYaw, framePitch);
            return RayCaster.raycast(mc.level, origin, dir, false, Tool.defaultIncludeFluids(), true);
        } catch (Throwable t) {
            System.err.println("[MoreScript] OrthoView.raycastBlock failed: " + t);
            return null;
        }
    }

    /**
     * 防卡方块:若 pos 位于非空气方块内(如画板是实心结构,玩家位置落入其内部,
     * 内部面已被区块烘焙剔除),沿 -dir(远离画板方向)逐格外推至空气,上限 MAX_DISTANCE 格。
     */
    private static Vec3 clampToAir(Minecraft mc, Vec3 pos, Vec3 dir) {
        int guard = 0;
        while (guard++ < (int) MAX_DISTANCE && !mc.level.getBlockState(BlockPos.containing(pos)).isAir()) {
            pos = pos.subtract(dir.scale(1.0));
        }
        return pos;
    }

    // ==================== 视图几何(输入与渲染共用同一 yaw/pitch) ====================

    /** MC 视线向量:(-sin(yaw)·cos(pitch), -sin(pitch), cos(yaw)·cos(pitch))。 */
    private static Vec3 viewDir(float yaw, float pitch) {
        double yr = Math.toRadians(yaw);
        double pr = Math.toRadians(pitch);
        double cp = Math.cos(pr);
        return new Vec3(-Math.sin(yr) * cp, -Math.sin(pr), Math.cos(yr) * cp);
    }

    /**
     * 屏幕右方向 = 相机空间 +X → 世界 = R⁻¹·(1,0,0) 的解析解
     * (R = rotationXYZ(pitch, yaw−π, 0),推导:绕 X 不影响 X,Ry(π−yaw) 作用后),所有 pitch 精确。
     */
    private static Vec3 screenRight(float yaw) {
        double yr = Math.toRadians(yaw);
        return new Vec3(-Math.cos(yr), 0, -Math.sin(yr));
    }

    /** 屏幕上方向 = 相机空间 +Y → 世界 = R⁻¹·(0,1,0) 的解析解,所有 pitch 精确(无退化分支)。 */
    private static Vec3 screenUp(float yaw, float pitch) {
        double yr = Math.toRadians(yaw);
        double pr = Math.toRadians(pitch);
        float sp = (float) Math.sin(pr);
        float cp = (float) Math.cos(pr);
        return new Vec3(-sp * (float) Math.sin(yr), cp, sp * (float) Math.cos(yr));
    }
}
