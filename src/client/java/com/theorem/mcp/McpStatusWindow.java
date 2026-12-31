package com.theorem.mcp;

import com.theorem.i18n.I18n;
import com.theorem.ui.ImGuiSafe;
import com.theorem.ui.TheoremWindowScope;
import com.theorem.ui.TheoremWindowState;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.type.ImBoolean;
import imgui.moulberry92.type.ImInt;
import net.minecraft.client.Minecraft;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * MCP 服务状态与配置窗口：从 Theorem 主菜单打开。
 *
 * <p>窗口只负责展示与修改配置；真正的 HTTP 服务在客户端启动时就独立运行，
 * 不依赖编辑器界面是否打开。
 */
public final class McpStatusWindow {

    private static final TheoremWindowState STATE = new TheoremWindowState("mcp");
    private static final ImInt PORT_EDIT = new ImInt(25570);
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static boolean portInitialized;

    private McpStatusWindow() {}

    public static void open() {
        STATE.open();
    }

    public static boolean isOpen() {
        return STATE.isOpen();
    }

    public static void render() {
        TheoremWindowScope.frame(STATE, I18n.get("mcp.title"), 640f, 480f, McpStatusWindow::renderBody);
    }

    private static void renderBody() {
        boolean running = TheoremMcp.isRunning();
        String status = running
            ? I18n.get("mcp.status.running", TheoremMcp.port())
            : I18n.get("mcp.status.stopped");
        ImGuiSafe.text(I18n.get("mcp.status.label") + ": " + status);

        ImGuiSafe.text(I18n.get("mcp.endpoint") + ": " + TheoremMcp.endpoint());
        ImGui.sameLine();
        if (ImGui.button(I18n.get("mcp.copy") + "##mcpCopyEndpoint")) {
            copyToClipboard(TheoremMcp.endpoint());
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("mcp.copy_endpoint_tip"));

        ImGuiSafe.text(I18n.get("mcp.token") + ": " + TheoremMcp.maskedToken());
        ImGui.sameLine();
        if (ImGui.button(I18n.get("mcp.copy") + "##mcpCopyToken")) {
            copyToClipboard(TheoremMcp.token());
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("mcp.copy_token_tip"));

        ImGui.separator();

        ImBoolean enabled = new ImBoolean(TheoremMcp.isEnabled());
        if (ImGui.checkbox(I18n.get("mcp.enabled") + "##mcpEnabled", enabled)) {
            TheoremMcp.setEnabled(enabled.get());
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("mcp.enabled_tip"));

        if (!portInitialized) {
            PORT_EDIT.set(TheoremMcp.configuredPort());
            portInitialized = true;
        }
        ImGuiSafe.text(I18n.get("mcp.port") + ":");
        ImGui.sameLine();
        ImGui.setNextItemWidth(150f);
        ImGui.inputInt("##mcpPort", PORT_EDIT, 1, 16);
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("mcp.port_tip"));
        ImGui.sameLine();
        if (ImGui.button(I18n.get("mcp.apply_port") + "##mcpApplyPort")) {
            TheoremMcp.setPort(PORT_EDIT.get());
            PORT_EDIT.set(TheoremMcp.configuredPort());
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("mcp.restart") + "##mcpRestart")) {
            TheoremMcp.restart();
            PORT_EDIT.set(TheoremMcp.configuredPort());
        }

        ImGui.separator();
        ImGuiSafe.text(I18n.get("mcp.stats", TheoremMcp.toolCount(), TheoremMcp.requestCount(),
            TheoremMcp.toolCallCount()));

        String client = TheoremMcp.lastClient();
        ImGuiSafe.text(I18n.get("mcp.last_client") + ": "
            + (client.isBlank() ? I18n.get("mcp.client_not_initialized") : client));
        String lastTool = TheoremMcp.lastToolCall();
        ImGuiSafe.text(I18n.get("mcp.last_tool") + ": "
            + (lastTool.isBlank() ? I18n.get("mcp.none")
                : lastTool + " @ " + formatTime(TheoremMcp.lastToolCallAtMillis())));
        ImGuiSafe.text(I18n.get("mcp.last_request") + ": "
            + formatTime(TheoremMcp.lastRequestAtMillis()));

        String error = TheoremMcp.lastError();
        if (error != null && !error.isBlank()) {
            ImGuiSafe.textWrapped(I18n.get("mcp.last_error") + ": " + error);
        }

        ImGui.separator();
        ImGuiSafe.textWrapped(I18n.get("mcp.hint.local"));
        ImGuiSafe.textWrapped(I18n.get("mcp.hint.reconnect"));
        ImGuiSafe.textWrapped(I18n.get("mcp.config_path", TheoremMcp.configPath()));
    }

    private static String formatTime(long millis) {
        if (millis <= 0L) return I18n.get("mcp.never");
        return TIME_FORMAT.format(LocalTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault()));
    }

    private static void copyToClipboard(String text) {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.keyboardHandler != null) {
            mc.keyboardHandler.setClipboard(text);
        }
    }
}
