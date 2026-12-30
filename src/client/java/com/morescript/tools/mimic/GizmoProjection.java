package com.morescript.tools.mimic;

import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * 正交 Gizmo 纯数学层(无 MC 依赖,可独立数值验证):
 * 控制点(世界单位方向)经与渲染注入完全一致的 view 旋转变换到相机空间。
 *
 * 旋转约定(与 OrthoView.raycastBlock / GameRendererRotationMixin 同源):
 * q = rotationXYZ(pitch·RAD, yaw·RAD − π, 0) 即 MC 相机 view(世界 → 相机),
 * 故 世界方向 v → 相机空间 = v·rotate(q)。
 * 相机空间:+x 右, +y 上, −z 前;深度 depth = −z(朝前为正,与 Blender 一致)。
 */
public final class GizmoProjection {

    private static final float RAD_PER_DEG = (float) (Math.PI / 180.0);
    /**
     * 轴对齐阈值:单位方向在相机空间 xy 投影长度² < 此值 → 视为正对该轴。
     * 俯仰钳制 ±90° 时精确垂直视图投影² = 0(1e-6 即可);取 1e-4 兼容
     * 平滑过渡末段(约 0.57° 内判对齐,视觉无缝)。
     */
    private static final float ALIGN_EPS_SQ = 1e-4f;

    private GizmoProjection() {}

    /**
     * 世界单位方向(axis 0=X 1=Y 2=Z,sign ±1)→ 相机空间。
     * out 复用,返回 out。
     */
    public static Vector3f toCamera(float yawDeg, float pitchDeg, int axis, int sign, Vector3f out) {
        out.set(axis == 0 ? sign : 0f, axis == 1 ? sign : 0f, axis == 2 ? sign : 0f);
        Quaternionf q = new Quaternionf().rotationXYZ(
            pitchDeg * RAD_PER_DEG, yawDeg * RAD_PER_DEG - (float) Math.PI, 0f);
        return out.rotate(q);
    }

    /** 深度:朝前为正(−相机 z)。 */
    public static float depth(Vector3f c) {
        return -c.z;
    }

    /** 屏幕 x = 小部件中心 + 相机 x × 像素半径。 */
    public static float screenX(float centerX, Vector3f c, float radius) {
        return centerX + c.x * radius;
    }

    /** 屏幕 y = 小部件中心 − 相机 y × 像素半径(屏幕 y 向下)。 */
    public static float screenY(float centerY, Vector3f c, float radius) {
        return centerY - c.y * radius;
    }

    /**
     * 正对轴检测(Blender axis_align):按 X/Y/Z 顺序返回第一个 xy 投影长度²
     * < 1e-6 的轴(看向该轴时其投影退化为中心),无则 −1。
     */
    public static int alignedAxis(float yawDeg, float pitchDeg) {
        Vector3f c = new Vector3f();
        for (int axis = 0; axis < 3; axis++) {
            toCamera(yawDeg, pitchDeg, axis, 1, c);
            if (c.x * c.x + c.y * c.y < ALIGN_EPS_SQ) {
                return axis;
            }
        }
        return -1;
    }
}
