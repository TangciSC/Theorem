/*
 * SPDX-FileCopyrightText: 2023 Blender Authors
 * SPDX-License-Identifier: GPL-2.0-or-later
 *
 * 视觉参数与命中逻辑移植自 Blender(数值/公式不受版权保护);
 * 实现为独立 Java 编写,2026 MoreScript 修改。GPL-2.0-or-later 允许按 GPL-3.0 使用。
 */
package com.morescript.tools.mimic;

import net.minecraft.resources.Identifier;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.network.chat.Component;
import org.joml.Matrix3x2f;
import org.joml.Matrix3x2fc;
import org.joml.Vector3f;

import java.util.OptionalDouble;

/**
 * 正交 3D 轴 Gizmo(Blender 导航风格):
 * 控制点定义在 3D 空间(±X/±Y/±Z 单位方向),经与渲染注入完全一致的 view 旋转
 * (GizmoProjection,q = rotationXYZ(pitch, yaw−π, 0))变换到相机空间,正交投影到屏幕
 * (保留 z 深度:排序/fading/近大远小)。
 *
 * 渲染:26.2 原生 GUI 几何通途 —— 自实现 GuiElementRenderState,把圆盘/圆环/线段
 * 拆成 QUADS 四边形(RenderPipelines.GUI:POSITION_COLOR + QUADS + BLEND_TRANSLUCENT)
 * 一次性提交给 ctx.guiRenderState。圆盘用「实心主体 + 半透明外环」两层做边缘抗锯齿,
 * 线段是单个旋转四边形 —— 彻底摆脱旧 fill 方案的方块串观感。
 * 字母 = MC 文字管线(无阴影),在几何之后提交,确保覆盖在球面之上。
 *
 * 视觉参数 1:1 移植 Blender view3d_gizmo_navigate_type.cc:
 * AXIS_HANDLE_SIZE 0.20、fading=(depth+1)·0.25+0.5、杆 lerp 0.75、
 * 球近大远小 (depth+1)·0.08+0.92;轴对齐隐藏背端;悬停加亮;
 * 当前轴视图端白环。命中(球/杆/中心盘)与绘制同式。
 */
public final class OrthoGizmo {

    /** 小部件总半径(px,逻辑屏幕坐标)。 */
    public static final float RADIUS = 60f;
    /** Gizmo 距屏幕边缘的边距(px,逻辑坐标;Screen 与 HUD 共用同一位置)。 */
    public static final float MARGIN = 12f;
    /** 球半径占小部件半径比例(Blender AXIS_HANDLE_SIZE)。 */
    static final float AXIS_HANDLE_SIZE = 0.20f;
    /** 轴端位置比例 = 1 − 球半径占比(Blender 1.0f − AXIS_HANDLE_SIZE)。 */
    static final float AXIS_END = 1f - AXIS_HANDLE_SIZE;
    /** 轴杆命中容差(px,点到线段距离)。 */
    private static final float LINE_HIT_RADIUS = 6f;
    /** 杆命中中心禁区半径(px):杆从中心出发,中心区域点击不误触杆(应落中心盘)。 */
    private static final float LINE_CENTER_EXCLUDE = 10f;
    /** 轴端球命中容差(px)。 */
    private static final float HIT_RADIUS = 13f;

    // ==================== 顶点几何(QUADS,经 GuiElementRenderState 提交) ====================

    /** 圆盘分段数:28 段在半径 60px 下已看不出多边形，且顶点量可控。 */
    private static final int DISC_SEGMENTS = 28;

    /** 每帧复用的顶点收集器(避免逐帧重新分配数组)。 */
    private static final Mesh MESH = new Mesh();

    /**
     * QUADS 顶点收集器。
     *
     * <p>{@code RenderPipelines.GUI} 是 POSITION_COLOR + QUADS + BLEND_TRANSLUCENT，
     * 每 4 个顶点构成一个四边形；圆盘/圆环/线段因此都拆成四边形提交，
     * 而不是像旧的 fill 方案那样铺小方块。
     *
     * <p>顶点顺序统一按 vanilla {@code ColoredRectangleRenderState} 的绕序(有向面积为负)排列。
     */
    static final class Mesh {
        private float[] xy = new float[4096];
        private int[] argb = new int[2048];
        private int count;

        void reset() {
            count = 0;
        }

        void vertex(float x, float y, int c) {
            if (count * 2 + 2 > xy.length || count + 1 > argb.length) {
                xy = java.util.Arrays.copyOf(xy, xy.length * 2);
                argb = java.util.Arrays.copyOf(argb, argb.length * 2);
            }
            xy[count * 2] = x;
            xy[count * 2 + 1] = y;
            argb[count] = c;
            count++;
        }

        /** 提交一个四边形(v0..v3 必须为同绕序的凸四边形)。 */
        void quad(float x0, float y0, float x1, float y1, float x2, float y2, float x3, float y3, int c) {
            vertex(x0, y0, c);
            vertex(x1, y1, c);
            vertex(x2, y2, c);
            vertex(x3, y3, c);
        }

        /**
         * 生成提交状态。这里必须<b>拷贝</b>数组：GUI 走 extract/submit 两阶段，
         * 顶点要等到渲染阶段才被 {@code buildVertices} 读取，
         * 直接交出复用数组会被下一帧覆盖。
         */
        GuiElementRenderState toState(Matrix3x2fc pose, int x, int y, int w, int h) {
            ScreenRectangle bounds = new ScreenRectangle(x, y, w, h).transformMaxBounds(pose);
            return new GizmoGeometry(
                java.util.Arrays.copyOf(xy, count * 2),
                java.util.Arrays.copyOf(argb, count),
                count, pose, bounds);
        }
    }

    public static final int PART_NONE = -1;
    /** 中心圆盘(仅悬停反馈,点击无动作,Blender 语义)。 */
    public static final int PART_CENTER = 6;

    /** 面板背景色(与 OrthoViewScreen 面板一致),供 fading 混合。 */
    static final int BG_COLOR = 0xFF101014;
    /** 轴色(X/Y/Z):(1,.3,.3) (.3,1,.3) (.3,.3,1)。 */
    static final int[] AXIS_COLOR = {0xFFFF4D4D, 0xFF4DFF4D, 0xFF4D4DFF};

    private OrthoGizmo() {}

    // ==================== 轴端索引编码 ====================

    /** part ← axis/sign(0:X+ 1:X− 2:Y+ 3:Y− 4:Z+ 5:Z−)。 */
    public static int partIndex(int axis, int sign) {
        return axis * 2 + (sign > 0 ? 0 : 1);
    }

    public static int partAxis(int part) {
        return part >> 1;
    }

    public static int partSign(int part) {
        return (part & 1) == 0 ? 1 : -1;
    }

    /** 右上角定位:中心 x(距右缘 MARGIN + 半径)。 */
    public static float topRightX(float screenWidth) {
        return screenWidth - MARGIN - RADIUS;
    }

    /** 右上角定位:中心 y(距顶缘 MARGIN + 半径)。 */
    public static float topRightY() {
        return MARGIN + RADIUS;
    }

    // ==================== 命中(Blender gizmo_axis_test_select 移植) ====================

    /**
     * 命中检测:优先 6 轴端(球 < HIT_RADIUS,其次杆段 < LINE_HIT_RADIUS;
     * 轴对齐时背端不可点),其次中心圆盘(RADIUS 内);返回 PART_NONE / 0..5 / PART_CENTER。
     * 投影与绘制完全同一公式,无偏移;同轴重叠(±Y)前端优先,与绘制图层一致。
     */
    public static int hitTest(float mx, float my, float cx, float cy, float yawDeg, float pitchDeg) {
        Vector3f c = new Vector3f();
        int aligned = GizmoProjection.alignedAxis(yawDeg, pitchDeg);
        float bestSq = HIT_RADIUS * HIT_RADIUS;
        int best = PART_NONE;
        float bestDepth = -2f;
        for (int part = 0; part < 6; part++) {
            int axis = partAxis(part);
            int sign = partSign(part);
            GizmoProjection.toCamera(yawDeg, pitchDeg, axis, sign, c);
            // 轴对齐时背端(该端方向朝后,c.z>0)不可点(Blender:投影退化端无点击意义)
            if (aligned == axis && c.z > 0f) {
                continue;
            }
            float sx = GizmoProjection.screenX(cx, c, RADIUS * AXIS_END);
            float sy = GizmoProjection.screenY(cy, c, RADIUS * AXIS_END);
            float depth = GizmoProjection.depth(c);
            // 轴端球(同轴重叠歧义(如 ±Y):距离几乎相同 → 前端(depth 大)优先,与绘制图层一致)
            float d = (mx - sx) * (mx - sx) + (my - sy) * (my - sy);
            if (d < bestSq || (Math.abs(d - bestSq) < 9f && partAxis(best) == axis && depth > bestDepth)) {
                bestSq = d;
                best = part;
                bestDepth = depth;
            }
            // 轴杆段(点到中心→端线段距离;距中心 < LINE_CENTER_EXCLUDE 不判杆,
            // 避免中心/重叠点点击误触杆;同轴重叠时前端优先)
            float dx = sx - cx;
            float dy = sy - cy;
            float segLen2 = dx * dx + dy * dy;
            if (segLen2 > 1e-6f) {
                float t = ((mx - cx) * dx + (my - cy) * dy) / segLen2;
                t = Math.max(0f, Math.min(1f, t));
                if (t * (float) Math.sqrt(segLen2) > LINE_CENTER_EXCLUDE) {
                    float px = cx + t * dx;
                    float py = cy + t * dy;
                    float dl = (mx - px) * (mx - px) + (my - py) * (my - py);
                    if (dl < LINE_HIT_RADIUS * LINE_HIT_RADIUS
                        && (partAxis(best) != axis || depth > bestDepth)) {
                        best = part;
                        bestDepth = depth;
                    }
                }
            }
        }
        if (best != PART_NONE) {
            return best;
        }
        float dc = (mx - cx) * (mx - cx) + (my - cy) * (my - cy);
        if (dc < RADIUS * RADIUS) {
            return PART_CENTER;
        }
        return PART_NONE;
    }

    // ==================== 渲染(MC 原生 LINES 渲染层,GUI 阶段统一) ====================

    /**
     * 绘制 3D 轴 Gizmo。yaw/pitch 为帧快照朝向(与画面/射线同帧);
     * GUI 全局矩阵已就绪(GUI 正交),零状态设置;独立 immediate 立即冲刷,
     * 不触碰共享 GUI 批处理,层相位自动还原 —— HUD/Screen/Axiom 环境统一。
     */
    public static void render(GuiGraphicsExtractor ctx, Font tr, float cx, float cy,
                              float yawDeg, float pitchDeg, int hoverPart, int activePart) {
        MESH.reset();


        // 6 端投影与深度
        float[] sx = new float[6];
        float[] sy = new float[6];
        float[] depth = new float[6];
        Vector3f[] cs = new Vector3f[6];
        float endR = RADIUS * AXIS_END;
        for (int part = 0; part < 6; part++) {
            cs[part] = GizmoProjection.toCamera(yawDeg, pitchDeg, partAxis(part), partSign(part), new Vector3f());
            depth[part] = GizmoProjection.depth(cs[part]);
            sx[part] = GizmoProjection.screenX(cx, cs[part], endR);
            sy[part] = GizmoProjection.screenY(cy, cs[part], endR);
        }
        int aligned = GizmoProjection.alignedAxis(yawDeg, pitchDeg);

        // 按深度升序(远 → 近)插入排序
        int[] order = {0, 1, 2, 3, 4, 5};
        for (int i = 1; i < 6; i++) {
            int key = order[i];
            int j = i - 1;
            while (j >= 0 && depth[order[j]] > depth[key]) {
                order[j + 1] = order[j];
                j--;
            }
            order[j + 1] = key;
        }

        // 顶点提交(坐标 = GUI 逻辑,经单位矩阵 → RenderSystem 全局矩阵;
        // 注意 1.21.4 Immediate.getBuffer 层切换即 flush 并重置旧层 begin 状态,
        // 故每次写顶点前按需 getBuffer,不能持有跨层引用)

        for (int k = 0; k < 6; k++) {
            int part = order[k];
            int axis = partAxis(part);
            int sign = partSign(part);
            float d = depth[part];
            // 背端(该端方向朝后,c.z>0):隐藏杆/球/字母(Blender is_aligned_back)
            boolean isAlignedBack = aligned == axis && cs[part].z > 0f;
            boolean isHighlight = part == hoverPart;

            // 轴杆(非对齐轴正端画;对齐轴整条杆跳过 —— 该轴投影退化为零长段,
            // 提交会触发 shader normalize(0,0) 的 NaN,且 Blender 同样不画退化杆;
            // 每段 2 顶点,normal = 线段方向)
            if (aligned != axis && !isAlignedBack) {
                int lineColor = lerpColor(BG_COLOR, AXIS_COLOR[axis], 0.75f);
                if (isHighlight) {
                    lineColor = lerpColor(lineColor, 0xFFFFFFFF, 0.45f);
                }
                float dx = sx[part] - cx;
                float dy = sy[part] - cy;
                float len = (float) Math.sqrt(dx * dx + dy * dy);
                float nx = len > 1e-4f ? dx / len : 0f;
                float ny = len > 1e-4f ? dy / len : 1f;   // 退化时给非零法线(防 shader 除零)
                line(MESH, cx, cy, sx[part], sy[part], lineColor, 2f);
            }

            // 球(三角扇填充;背端不画)
            if (!isAlignedBack) {
                float scale = (d + 1f) * 0.08f + 0.92f;   // 近大远小 0.92..1.08
                float r = RADIUS * AXIS_HANDLE_SIZE * scale;
                int ballColor;
                if (sign > 0) {
                    ballColor = fadingColor(axis, d);
                } else {
                    ballColor = isHighlight ? halfWhiteColor(axis, d) : negativeColor(axis, d);
                }
                if (activePart == part) {
                    ring(MESH, sx[part], sy[part], r + 1.5f, 1.5f, 0x99FFFFFF);   // 当前轴视图端白环(贴球外缘)
                }
                disc(MESH, sx[part], sy[part], r, ballColor);
            }
        }

        // 先提交轴/球几何,再画字母:GUI 元素按提交顺序渲染,几何必须先入列,
        // 字母才会覆盖在球面之上。
        if (MESH.count > 0) {
            int bx = Math.round(cx - RADIUS);
            int by = Math.round(cy - RADIUS);
            int bs = Math.round(RADIUS * 2);
            ctx.guiRenderState.addGuiElement(MESH.toState(new Matrix3x2f(ctx.pose()), bx, by, bs, bs));
        }

        // 字母(普通文字管线,无阴影;正端亮球黑字,负端暗球白字,悬停负端转黑)
        for (int k = 0; k < 6; k++) {
            int part = order[k];
            int axis = partAxis(part);
            int sign = partSign(part);
            boolean isAlignedBack = aligned == axis && cs[part].z > 0f;
            boolean isHighlight = part == hoverPart;
            if ((sign > 0 || isHighlight || axis == aligned) && !isAlignedBack) {
                String str = (sign > 0 ? "" : "-") + (char) ('X' + axis);
                int textColor = sign > 0 ? 0xFF000000 : (isHighlight ? 0xFF000000 : 0xFFFFFFFF);
                // 文字真正居中(以球心为基准;drawText 的 x/y 为左缘/顶缘)
                int tw = tr.width(str);
                ctx.text(tr, Component.literal(str),
                    Math.round(sx[part] - tw * 0.5f), Math.round(sy[part] - tr.lineHeight * 0.5f),
                    textColor, false);
            }
        }
    }

    /**
     * 圆盘:分段四边形填充。
     *
     * <p>用「实心主体(半径 r−1px) + 半透明外环(最后 1px)」两层近似抗锯齿 ——
     * GUI pipeline 是 {@code BlendFunction.TRANSLUCENT},半透明边缘与背景自然过渡,
     * 所以既不再是正方形,也没有旧 fill 方案的方块台阶。
     */
    private static void disc(Mesh mesh, float cx, float cy, float r, int color) {
        if (r <= 0.6f) return;
        float core = Math.max(0.4f, r - 1f);
        fan(mesh, cx, cy, core, color);
        annulus(mesh, cx, cy, core, r, withAlphaScale(color, 0.45f));
    }

    /**
     * 线段:单个旋转四边形(4 顶点),沿法线撑开半宽 —— 完全平滑,不再是方块串。
     * 端部为平头(与旧 LINES 层的平头语义一致)。
     */
    private static void line(Mesh mesh, float x1, float y1, float x2, float y2, int color, float w) {
        float dx = x2 - x1, dy = y2 - y1;
        float len = (float) Math.sqrt(dx * dx + dy * dy);
        if (len < 1e-4f) return;
        float hw = Math.max(0.5f, w * 0.5f);
        float nx = -dy / len * hw;
        float ny = dx / len * hw;
        mesh.quad(x1 - nx, y1 - ny, x1 + nx, y1 + ny, x2 + nx, y2 + ny, x2 - nx, y2 - ny, color);
    }

    /** 圆环(等宽环带):分段四边形,用于当前轴视图端的白环。 */
    private static void ring(Mesh mesh, float cx, float cy, float radius, float width, int color) {
        annulus(mesh, cx, cy, Math.max(0.3f, radius), radius + Math.max(0.8f, width), color);
    }

    /**
     * 扇形填充:以 (cx,cy) 为扇心,每段一个四边形。
     *
     * <p>顶点顺序 {@code [center, P(a2), P(mid), P(a1)]} 是<b>角度递减</b>的,
     * 其 shoelace 有向面积为负 —— 与 vanilla {@code ColoredRectangleRenderState}
     * 的 {@code (x0,y0)→(x0,y1)→(x1,y1)→(x1,y0)} 同号,避免开启背面剔除时整片被剔除。
     *
     * <p>弧中点的半径取 {@code r/cos(step/2)}(= 弧两端切线的交点),
     * 使四边形外缘恰好贴合多边形边,不留缝隙也不外凸。
     */
    private static void fan(Mesh mesh, float cx, float cy, float r, int color) {
        float step = (float) (Math.PI * 2.0 / DISC_SEGMENTS);
        float midR = r / (float) Math.cos(step * 0.5);
        for (int i = 0; i < DISC_SEGMENTS; i++) {
            float a1 = i * step;
            float a2 = a1 + step;
            float am = a1 + step * 0.5f;
            mesh.quad(cx, cy,
                cx + (float) Math.cos(a2) * r, cy + (float) Math.sin(a2) * r,
                cx + (float) Math.cos(am) * midR, cy + (float) Math.sin(am) * midR,
                cx + (float) Math.cos(a1) * r, cy + (float) Math.sin(a1) * r,
                color);
        }
    }

    /**
     * 等宽环带填充:每段一个四边形
     * {@code [inner(a1), inner(a2), outer(a2), outer(a1)]}。
     * 同为负向面积绕序(代入可得 shoelace 和 = (inner² − outer²)·sin(step) &lt; 0)。
     */
    private static void annulus(Mesh mesh, float cx, float cy, float inner, float outer, int color) {
        float step = (float) (Math.PI * 2.0 / DISC_SEGMENTS);
        for (int i = 0; i < DISC_SEGMENTS; i++) {
            float a1 = i * step;
            float a2 = a1 + step;
            float c1 = (float) Math.cos(a1), s1 = (float) Math.sin(a1);
            float c2 = (float) Math.cos(a2), s2 = (float) Math.sin(a2);
            mesh.quad(cx + c1 * inner, cy + s1 * inner,
                      cx + c2 * inner, cy + s2 * inner,
                      cx + c2 * outer, cy + s2 * outer,
                      cx + c1 * outer, cy + s1 * outer,
                      color);
        }
    }

    /** 按比例缩放 ARGB 的 alpha(边缘抗锯齿用)。 */
    static int withAlphaScale(int color, float scale) {
        int a = (color >>> 24) & 0xFF;
        int na = Math.max(0, Math.min(255, Math.round(a * scale)));
        return (na << 24) | (color & 0x00FFFFFF);
    }

    // ==================== 颜色(Blender 混合公式) ====================

    static int lerpColor(int c1, int c2, float t) {
        int a1 = (c1 >>> 24) & 0xFF, r1 = (c1 >>> 16) & 0xFF, g1 = (c1 >>> 8) & 0xFF, b1 = c1 & 0xFF;
        int a2 = (c2 >>> 24) & 0xFF, r2 = (c2 >>> 16) & 0xFF, g2 = (c2 >>> 8) & 0xFF, b2 = c2 & 0xFF;
        return ((int) (a1 + (a2 - a1) * t) << 24) | ((int) (r1 + (r2 - r1) * t) << 16)
            | ((int) (g1 + (g2 - g1) * t) << 8) | (int) (b1 + (b2 - b1) * t);
    }

    static float clamp01(float t) {
        return t < 0f ? 0f : (t > 1f ? 1f : t);
    }

    /** 正端球:朝前纯轴色 → 朝后 50% 混背景(Blender fading_color)。 */
    static int fadingColor(int axis, float depth) {
        return lerpColor(BG_COLOR, AXIS_COLOR[axis], clamp01((depth + 1f) * 0.25f + 0.5f));
    }

    /** 负端球:25% 轴色混背景,alpha = min(depth+1, 1)(Blender negative_color)。 */
    static int negativeColor(int axis, float depth) {
        int c = lerpColor(BG_COLOR, AXIS_COLOR[axis], 0.25f);
        int a = (int) (clamp01(depth + 1f) * 255f);
        return (c & 0x00FFFFFF) | (a << 24);
    }

    /** 悬停负端球:50% 白混轴色,alpha = min(depth+1, 1)(Blender highlight)。 */
    static int halfWhiteColor(int axis, float depth) {
        int c = lerpColor(0xFFFFFFFF, AXIS_COLOR[axis], 0.5f);
        int a = (int) (clamp01(depth + 1f) * 255f);
        return (c & 0x00FFFFFF) | (a << 24);
    }
}
