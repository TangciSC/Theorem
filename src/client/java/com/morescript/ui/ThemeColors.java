package com.morescript.ui;

import imgui.moulberry92.ImGui;
import imgui.moulberry92.ImVec4;
import imgui.moulberry92.flag.ImGuiCol;

/**
 * 主题色取用助手：把当前 ImGui 样式里的颜色取出来，供自行绘制的控件使用。
 *
 * <h2>为什么需要它</h2>
 * <p>用 {@code ImDrawList} 自绘的控件（时间轴帧条、节点连线等）默认只能写死色值，
 * 于是外观与用户选定的 ImGui 主题脱节 —— 表现为"这个窗口不像这个 mod 的一部分"。
 * MoreScript 宿主在 Axiom 里，Axiom 有完整的主题系统
 * （{@code StyleManager} / {@code StyleHelper$Theme} / {@code StyleEditorWindow}，
 * 用户可切换基础样式与自定义主题）。
 *
 * <p>本类把主题色统一转成 {@code ImDrawList} 需要的 ARGB int，
 * 自绘控件因此**自动跟随主题切换**，无需任何额外接线。
 *
 * <h2>色位约定</h2>
 * <p>{@code ImDrawList.addRectFilled(...)} 等接受的是 {@code IM_COL32} 打包值
 * （0xAABBGGRR：alpha 在高位字节，**红在最低字节**）。
 * ImGui 自带的 {@code colorConvertFloat4ToU32} 直接产出该格式，故本类只在其上做 alpha 调整。
 *
 * <h2>⚠️ 前置条件：必须在 ImGui 帧上下文内调用</h2>
 * <p>{@link #of(int)} / {@link #of(int, float)} 依赖 {@code ImGui.getStyle()}。
 * <p><b>没有当前 ImGui 上下文时，ImGui 会在原生层触发硬断言并直接终止进程</b>
 * （实测：{@code Dear ImGui Assertion Failed: GImGui != NULL}，进程退出码 1，
 * 并打印完整 Java 栈；这**不是**可捕获的 Java 异常）。
 * 因此本类**不能**在无头环境/单元测试里调用 —— 与 {@code ImGui.getStyle()} 的其它调用点同一条约束。
 *
 * <p>本类刻意**不**做 try/catch 兜底：那会给出"安全"的假象，而实际错误根本无法被捕获，
 * 反而掩盖问题。调用点须保证处于渲染帧内（{@code TimelineWindow.render()} 等自绘控件满足此条件）。
 *
 * <p>纯算术方法 {@link #lighten(int, float)} / {@link #withAlpha(int, float)} 不碰 ImGui，可自由单测。
 */
public final class ThemeColors {

    private ThemeColors() {}

    /**
     * 取主题色，并把 alpha 乘以一个系数。
     *
     * @param styleVar {@code ImGuiCol.*} 索引
     * @param alphaMul 透明度倍数；&lt;1 用于"背景/次要"元素，&gt;1 会被夹到 1
     * @throws RuntimeException 若当前不在 ImGui 帧内（由原生断言终止，见类文档）
     */
    public static int of(int styleVar, float alphaMul) {
        ImVec4 c = ImGui.getStyle().getColor(styleVar);
        if (c == null) return 0xFFFFFFFF;
        float a = c.w * alphaMul;
        if (a < 0f) a = 0f;
        if (a > 1f) a = 1f;
        return ImGui.colorConvertFloat4ToU32(c.x, c.y, c.z, a);
    }

    /** 取主题色原样（alpha 不变）。 */
    public static int of(int styleVar) {
        return of(styleVar, 1f);
    }

    /**
     * 把一个颜色向白色方向混合，用于悬停/选中态提亮。
     *
     * @param argb  原始打包色
     * @param amount 0=不变, 1=全白
     */
    public static int lighten(int argb, float amount) {
        if (amount <= 0f) return argb;
        if (amount > 1f) amount = 1f;
        int a = (argb >>> 24) & 0xFF;
        int r = (argb) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = (argb >>> 16) & 0xFF;
        r = (int) (r + (255 - r) * amount);
        g = (int) (g + (255 - g) * amount);
        b = (int) (b + (255 - b) * amount);
        return (a << 24) | (b << 16) | (g << 8) | r;
    }

    /** 把包装成 IM_COL32 的 alpha 替换掉（其余分量不变）。 */
    public static int withAlpha(int argb, float alpha) {
        int a = (int) (Math.max(0f, Math.min(1f, alpha)) * 255f);
        return (a << 24) | (argb & 0x00FFFFFF);
    }
}
