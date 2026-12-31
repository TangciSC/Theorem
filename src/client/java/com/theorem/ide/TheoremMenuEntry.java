package com.theorem.ide;

import com.mojang.blaze3d.Blaze3D;
import com.theorem.i18n.I18n;
import com.theorem.mcp.McpStatusWindow;
import com.theorem.ui.ImGuiSafe;
import imgui.moulberry92.ImGui;

public class TheoremMenuEntry {

    public static void render() {
        if (ImGui.beginMenu("Theorem")) {
            if (ImGui.menuItem("IDE")) {
                TheoremIDE.open();
            }
            if (ImGui.menuItem(I18n.get("menu.config"))) {
                ConfigScreen.open();
            }
            if (ImGui.menuItem(I18n.get("menu.mcp"))) {
                McpStatusWindow.open();
            }
            // 细模式（薄区域实验）总开关：勾选态 = 当前是否开启。
            // 放在菜单里而不是配置窗口，是为了能一边画一边开关做 A/B 对比。
            boolean thin = TheoremConfig.isThinDebug();
            if (ImGui.menuItem(I18n.get("menu.thin_debug"), "", thin, true)) {
                TheoremConfig.setThinDebug(!thin);
                TheoremConfig.saveConfig();
            }
            // 视觉主题的选择入口**放在设置窗口里**（配置 → 通用 → 界面），不放这里。
            // 理由：它是三选一（跟随宿主 / DCC 全局 / DCC 仅自己窗口）且需要说明文字，
            // 塞进菜单会把"Theorem"菜单撑长，也不便于写清"全局会改 Axiom 界面"这个代价。
            //
            // 主题测试页：用于肉眼验收 DCC 主题，并显示样式栈预算有没有超限。
            // 它属于"开发者/验收工具"，留在菜单里便于随时开关对照。
            if (ImGui.menuItem(I18n.get("menu.theme_test"))) {
                ThemeTestWindow.open();
            }
            // 几何节点编辑器（独立新系统）：窗口型工具，不入 Axiom 工具面板
            if (ImGui.menuItem(I18n.get("menu.geonodes"))) {
                com.theorem.client.ModContext.INSTANCE.geoNodeEditorWindow.open();
            }
            // 色带生成器：入口暂时隐去（见 ColorBandWindow.ENABLED 的说明）
            if (com.theorem.tools.colorband.ColorBandWindow.ENABLED
                && ImGui.menuItem(I18n.get("menu.colorband"))) {
                com.theorem.tools.colorband.ColorBandWindow.open();
            }
            // 赞助入口：用系统默认浏览器打开爱发电赞助页。
            // 26.3 的正规做法是 com.mojang.blaze3d.Blaze3D.openUri(URI)（javap 核对，
            // vanilla 的 ConfirmLinkScreen / Gui 也是走它）。
            ImGui.separator();
            if (ImGui.menuItem(I18n.get("menu.sponsor"))) {
                Blaze3D.openUri(java.net.URI.create("https://ifdian.net/a/theorem"));
            }
            ImGui.endMenu();
        }
    }
}
