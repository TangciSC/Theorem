package com.morescript.ui;

import com.morescript.tools.nodegraph.ColorFunc;

import imgui.moulberry92.ImDrawList;
import imgui.moulberry92.ImGui;

import java.util.List;

/**
 * 色带编辑器共享组件(从 NodeEditorWindow 提取,行为逐字等价):
 * - renderBar:色带条渐变渲染 + 三角色标 + 点击选中/添加(上限 MAX_STOPS) + 拖动移动
 * - renderColorEditor:选中色标的颜色(colorEdit3)/alpha/删除按钮
 *
 * 调用方负责数据存储与撤销:onChange(拖动中每帧) 与 onCommit(添加/松开/删除/改色)
 * 两种回调按事件粒度触发;返回是否捕获鼠标输入,由调用方仲裁外层交互。
 */
public final class RampEditor {

    public static final int MAX_STOPS = 32;

    /** 编辑器会话状态(选中/拖动索引),调用方持有实例跨帧保持。 */
    public static class State {
        public int sel = -1;
        public int drag = -1;
    }

    private RampEditor() {}

    /**
     * 色带条(内嵌, 2 行高):渐变渲染 + 色标三角, 点击选中/添加, 拖动移动。
     * @return true 表示本次调用捕获了鼠标输入(调用方应抑制外层交互)。
     */
    public static boolean renderBar(List<ColorFunc.RampStop> stops, State st,
            float sx, float cy, float cw, float rowH,
            int interp, int mode, Runnable onChange, Runnable onCommit) {
        return renderBarScaled(stops, st, sx, cy, cw, rowH, interp, mode, 1f, onChange, onCommit);
    }

    /** 带缩放系数的色带条(rowH/cw 已为屏幕值; 内部固定像素随 scale 缩放)。 */
    public static boolean renderBarScaled(List<ColorFunc.RampStop> stops, State st,
            float sx, float cy, float cw, float rowH,
            int interp, int mode, float scale, Runnable onChange, Runnable onCommit) {
        float bh = rowH * 2f - 14f * scale;
        ImDrawList dl = ImGui.getWindowDrawList();
        int segs = Math.max(32, (int) cw);
        for (int i = 0; i <= segs; i++) {
            double t = (double) i / segs;
            double[] c = ColorFunc.rampEvaluate(stops, t, interp, mode);
            dl.addRectFilled(sx + (float) (i - 1) * cw / segs, cy, sx + (float) i * cw / segs + 1, cy + bh, argbOf(c));
        }
        dl.addRect(sx, cy, sx + cw, cy + bh, 0xFF4A4A52);
        if (st.sel < 0 || st.sel >= stops.size()) st.sel = 0;
        for (int i = 0; i < stops.size(); i++) {
            ColorFunc.RampStop s = stops.get(i);
            float px = sx + (float) s.pos * cw;
            dl.addTriangleFilled(px - 6f * scale, cy + bh, px + 6f * scale, cy + bh,
                px, cy + bh + 9f * scale, i == st.sel ? 0xFFFFFFFF : 0xFFCCCCCC);
            dl.addTriangleFilled(px - 6f * scale, cy, px + 6f * scale, cy, px, cy - 6f * scale,
                i == st.sel ? 0xFFFFFFFF : 0xFF66666E);
        }
        boolean captured = false;
        float mx = ImGui.getMousePosX(), my = ImGui.getMousePosY();
        if (ImGui.isMouseClicked(0)) {
            st.drag = -1;
            for (int i = 0; i < stops.size(); i++) {
                float px = sx + (float) stops.get(i).pos * cw;
                if (Math.abs(mx - px) < 8f * scale && my > cy - 8f * scale
                        && my < cy + bh + 10f * scale) {
                    st.sel = i;
                    st.drag = i;
                    captured = true;
                    break;
                }
            }
            if (st.drag < 0 && my > cy && my < cy + bh && mx > sx && mx < sx + cw && stops.size() < MAX_STOPS) {
                ColorFunc.RampStop ns = new ColorFunc.RampStop(clamp01((mx - sx) / cw), 0.5, 0.5, 0.5, 1.0);
                stops.add(ns);
                sortStops(stops);
                st.sel = stops.indexOf(ns);   // 排序后定位新色标(勿用 size-1, 排序会错位)
                captured = true;
                onChange.run();
                onCommit.run();
            }
        }
        if (st.drag >= 0 && ImGui.isMouseDown(0)) {
            ColorFunc.RampStop s = stops.get(st.drag);
            s.pos = clamp01((mx - sx) / cw);
            captured = true;
            onChange.run();
        }
        if (st.drag >= 0 && ImGui.isMouseReleased(0)) {
            ColorFunc.RampStop dragged = stops.get(st.drag);
            sortStops(stops);
            st.sel = stops.indexOf(dragged);   // 排序后选中仍跟随被拖色标
            st.drag = -1;
            onChange.run();
            onCommit.run();
        }
        return captured;
    }

    /** 色标颜色编辑(内嵌): 选中色标的颜色/alpha/删除。 */
    public static void renderColorEditor(List<ColorFunc.RampStop> stops, State st,
            float sx, float cy, float cw, float rowH,
            String deleteLabel, Runnable onChange, Runnable onCommit) {
        renderColorEditorScaled(stops, st, sx, cy, cw, rowH, 1f, deleteLabel, onChange, onCommit);
    }

    /** 带缩放系数的色标颜色编辑。 */
    public static void renderColorEditorScaled(List<ColorFunc.RampStop> stops, State st,
            float sx, float cy, float cw, float rowH, float scale,
            String deleteLabel, Runnable onChange, Runnable onCommit) {
        if (stops.isEmpty()) return;
        if (st.sel < 0 || st.sel >= stops.size()) st.sel = 0;
        ColorFunc.RampStop s = stops.get(st.sel);
        ImGui.setCursorScreenPos(sx, cy);
        float[] col = { (float) s.r, (float) s.g, (float) s.b };
        if (ImGui.colorEdit3("##stopcol", col)) {
            s.r = col[0]; s.g = col[1]; s.b = col[2];
            onChange.run();
            onCommit.run();
        }
        ImGui.setCursorScreenPos(sx, cy + rowH);
        float[] a = { (float) s.a };
        ImGui.setNextItemWidth(cw - 50f * scale);
        if (ImGui.sliderFloat("##stopa", a, 0f, 1f, "%.2f")) {
            s.a = a[0];
            onChange.run();
            onCommit.run();
        }
        ImGui.sameLine();
        if (ImGui.button(deleteLabel) && stops.size() > 1) {
            stops.remove(st.sel);
            st.sel = 0;
            onChange.run();
            onCommit.run();
        }
    }

    /** RGBA(double) → ImDrawList 颜色(ABGR 约定 0xAABBGGRR, moulberry92 绑定)。 */
    public static int argbOf(double[] rgba) {
        int r = (int) ((rgba[0] < 0.0 ? 0.0 : Math.min(rgba[0], 1.0)) * 255.0 + 0.5);
        int g = (int) ((rgba[1] < 0.0 ? 0.0 : Math.min(rgba[1], 1.0)) * 255.0 + 0.5);
        int b = (int) ((rgba[2] < 0.0 ? 0.0 : Math.min(rgba[2], 1.0)) * 255.0 + 0.5);
        return 0xFF000000 | (b << 16) | (g << 8) | r;
    }

    public static double clamp01(double v) {
        return v < 0.0 ? 0.0 : Math.min(v, 1.0);
    }

    public static void sortStops(List<ColorFunc.RampStop> stops) {
        stops.sort((a, b) -> Double.compare(a.pos, b.pos));
    }
}
