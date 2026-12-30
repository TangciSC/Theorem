package com.theorem.ortho;

import com.moulberry.axiom.clipboard.Selection;
import com.moulberry.axiom.clipboard.SelectionBuffer;
import com.moulberry.axiom.editor.ImGuiHelper;
import com.theorem.tools.mimic.OrthoView;
import imgui.moulberry92.ImGui;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * Axiom 选区工具选项面板中的“仅正交渲染”与“聚焦”按钮（ImGui）。
 *
 * <p>由 4 个选区工具（Box Select / Magic Select / Lasso / Freehand）的
 * {@code displayImguiOptions} 末尾注入调用。第一行切换 {@link OrthoSelectionRender} 的开关；
 * 下方“聚焦”把正交视图居中并缩放到当前选区（未进入正交时以当前视角进入）。
 * 右侧显示当前状态（未启用 / 已启用（仅正交视图）/ 进入正交视图后生效 / 等待选区 / 需要 Sodium / 先创建选区）。
 */
public final class OrthoSelectionUi {

    private OrthoSelectionUi() {}

    private static String tr(String key, Object... args) {
        return Component.translatable(key, args).getString();
    }

    /** 在选区工具选项面板末尾绘制按钮与状态。只在 Axiom 的 ImGui 上下文内调用。 */
    public static void renderButton() {
        ImGuiHelper.separatorWithText(tr("theorem.ortho.select_render.section"));
        boolean supported = OrthoSelectionRender.isSupported();
        boolean enabled = OrthoSelectionRender.isEnabled();
        boolean hasSelection = false;
        try {
            SelectionBuffer buffer = Selection.getSelectionBuffer();
            hasSelection = buffer != null && !buffer.isEmpty();
        } catch (Throwable ignored) {
            // 保守：取不到选区时视为无选区
        }

        // 无选中内容且未启用时不可点击（避免开启后无从应用）；已启用时总允许点击关闭
        boolean disabled = !supported || (!hasSelection && !enabled);
        if (disabled) {
            ImGui.beginDisabled();
        }
        boolean clicked = ImGui.button(tr("theorem.ortho.select_render.button") + "##theorem_ortho_selection_render");
        ImGuiHelper.tooltip(tr("theorem.ortho.select_render.tooltip"));
        if (disabled) {
            ImGui.endDisabled();
        }
        if (clicked) {
            OrthoSelectionRender.toggle();
            enabled = OrthoSelectionRender.isEnabled();
        }

        ImGui.sameLine();
        if (enabled) {
            String status;
            if (!supported) {
                status = tr("theorem.ortho.select_render.need_sodium");
            } else if (!OrthoView.isActive()) {
                status = tr("theorem.ortho.select_render.wait_ortho");
            } else if (OrthoSelectionRender.getSelectedBox() == null) {
                status = tr("theorem.ortho.select_render.wait_selection");
            } else {
                status = tr("theorem.ortho.select_render.enabled");
            }
            ImGui.textColored(1.0F, 0.82F, 0.36F, 1.0F, status);
        } else {
            String status;
            if (!supported) {
                status = tr("theorem.ortho.select_render.need_sodium");
            } else if (!hasSelection) {
                status = tr("theorem.ortho.select_render.no_selection");
            } else {
                status = tr("theorem.ortho.select_render.off");
            }
            ImGui.text(status);
        }

        ImGuiHelper.separatorWithText(tr("theorem.ortho.focus.section"));
        boolean orthoEnabled = com.theorem.ide.TheoremConfig.isOrthoRenderEnabled();
        boolean focusDisabled = !hasSelection || !orthoEnabled;
        if (focusDisabled) {
            ImGui.beginDisabled();
        }
        boolean focusClicked = ImGui.button(
            tr("theorem.ortho.focus.button") + "##theorem_ortho_selection_focus");
        ImGuiHelper.tooltip(tr("theorem.ortho.focus.tooltip"));
        if (focusDisabled) {
            ImGui.endDisabled();
        }
        if (focusClicked) {
            // 不在 ImGui 绘制回调内直接切换 Screen：排队到主线程下一轮安全执行。
            Minecraft.getInstance().execute(OrthoView::focusSelection);
        }
        ImGui.sameLine();
        if (!hasSelection) {
            ImGui.text(tr("theorem.ortho.focus.disabled_no_selection"));
        } else if (!orthoEnabled) {
            ImGui.text(tr("theorem.ortho.focus.disabled_config"));
        } else {
            ImGui.text(tr("theorem.ortho.focus.hint"));
        }
    }
}
