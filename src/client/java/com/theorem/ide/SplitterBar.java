package com.theorem.ide;

import imgui.moulberry92.ImGui;
import imgui.moulberry92.flag.ImGuiCol;
import imgui.moulberry92.flag.ImGuiMouseCursor;

import com.theorem.ui.TheoremAnim;
import com.theorem.ui.TheoremTheme;

/**
 * ImGui 分隔条组件：垂直（调整左右宽度）与水平（调整上下高度）。
 * 调用方累加返回值并 clamp，拖动结束（isItemDeactivated）时持久化。
 *
 * <h2>视觉（DCC 主题）</h2>
 * <p>静止时是一道比背景略亮的<b>可见细条</b>（不能做成完全隐形 —— 那会让人找不到面板边界，
 * 表面"极简"实则难用）；悬停变中性灰表示"可拖"；拖动时用主题橙。
 * 橙色在本主题里表示"正在进行的那一个操作"，与活动标签、未保存标记同一语义。
 *
 * <p>用 {@code SeparatorHovered} / {@code SeparatorActive} 这两个语义更高的色位，
 * 而不是普通的 Button 三态：这样"可拖动分隔条"与"普通按钮"在主题层就分开了，
 * 以后调主题时不会互相牵连。
 *
 * <h2>过渡动画（本组件是手感最明显的地方）</h2>
 * <p>ImGui 的三态切换是**瞬变**的：悬停那一刻颜色直接跳过去。本组件改成按
 * {@link TheoremAnim#approach} 逐帧趋近，于是"条子亮起来/暗下去"是连续的。
 * 分隔条用手拖拽，是少数能直接摸到动画差别的地方 —— 收益比给按钮加过渡明显得多。
 *
 * <p>注意状态必须自己存（ImGui 每帧重绘、不保存任何跨帧状态），
 * 且拖动中的分隔条每帧都会命中，所以在窗口关闭后由 {@link TheoremAnim#tick} 兜底清扫。
 */
public final class SplitterBar {

    private SplitterBar() {}

    private static final int IDLE_COLOR   = 0x3A3A3A;
    private static final int HOVER_COLOR  = 0x6A6A6A;
    /** 趋近速率：约 100ms 收敛 70%。拖拽类交互要"跟手"，不能再慢。 */
    private static final float RATE = 14f;

    /** 两条分隔条各自的状态（垂直/水平不能共用一个，否则会互相打断动画）。 */
    private static float vFade, hFade;

    /** 压入分隔条的三种状态色；与 {@link #popColors()} 成对。 */
    private static void pushColors(float fade) {
        // fade: 0=静止, 1=悬停或拖动。静止/悬停之间插值；拖动时直接给满橙。
        TheoremTheme.pushColor(ImGuiCol.Button, TheoremAnim.lerpColor(IDLE_COLOR, HOVER_COLOR, fade));
        TheoremTheme.pushColor(ImGuiCol.SeparatorHovered, HOVER_COLOR);
        TheoremTheme.pushColor(ImGuiCol.SeparatorActive, TheoremTheme.ACCENT);
    }

    private static void popColors() {
        ImGui.popStyleColor(3);
    }

    /**
     * 推进一步过渡并返回当前 fade 值。
     *
     * @param current 上一帧的 fade
     * @param target  目标（悬停或拖动 → 1；否则 0）
     */
    private static float step(float current, float target) {
        return TheoremAnim.approach(current, target, RATE);
    }

    /**
     * 垂直分隔条：返回鼠标拖动增量（像素），调用方应 clamp 到 [min, max]。
     * @param id 唯一标识
     * @param height 分隔条高度（通常传 -1 占满可用高度）
     */
    public static float verticalDrag(String id, float height) {
        float delta = 0;
        // 静止时先给一个"低 fade"的底色，让条子可见；真正的高亮在下面测得 hover/active 后再叠加。
        pushColors(vFade);
        ImGui.button(id, 4.0f, height);
        boolean hovered = ImGui.isItemHovered();
        boolean active = ImGui.isItemActive();
        if (hovered) {
            ImGui.setMouseCursor(ImGuiMouseCursor.ResizeEW);
        }
        if (active && ImGui.isMouseDragging(0)) {
            delta = ImGui.getIO().getMouseDeltaX();
        }
        popColors();

        // 目标：拖动=1，仅悬停=0.6，都没有=0。拖动直接给满，避免"拖了还在渐变"的滞后感。
        // 拖动时的强橙由下一帧的 fade=1 经 SeparatorActive 表达，不需要额外叠加。
        float target = active ? 1f : (hovered ? 0.6f : 0f);
        vFade = active ? 1f : step(vFade, target);
        return delta;
    }

    /**
     * 水平分隔条：返回鼠标拖动增量（像素），调用方应 clamp 到 [min, max]。
     * @param id 唯一标识
     * @param width 分隔条宽度（通常传 0 占满可用宽度）
     */
    public static float horizontalDrag(String id, float width) {
        float delta = 0;
        pushColors(hFade);
        ImGui.button(id, width, 4.0f);
        boolean hovered = ImGui.isItemHovered();
        boolean active = ImGui.isItemActive();
        if (hovered) {
            ImGui.setMouseCursor(ImGuiMouseCursor.ResizeNS);
        }
        if (active && ImGui.isMouseDragging(0)) {
            delta = ImGui.getIO().getMouseDeltaY();
        }
        popColors();

        float target = active ? 1f : (hovered ? 0.6f : 0f);
        hFade = active ? 1f : step(hFade, target);
        return delta;
    }
}
