package com.theorem.mcp;

import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;

/**
 * 最小连通性工具：验证 MCP 握手、主线程调度与游戏状态读取都正常。
 */
final class PingTool implements McpTool {

    @Override
    public String name() {
        return "ping";
    }

    @Override
    public String description() {
        return "检查 Theorem MCP 服务是否在线，并报告 Minecraft 当前是否已进入世界。";
    }

    @Override
    public JsonObject inputSchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", new JsonObject());
        schema.addProperty("additionalProperties", false);
        return schema;
    }

    @Override
    public McpToolResult call(JsonObject arguments) {
        Minecraft mc = Minecraft.getInstance();
        JsonObject status = new JsonObject();
        status.addProperty("ok", true);
        status.addProperty("pong", true);
        status.addProperty("worldLoaded", mc.level != null);
        status.addProperty("playerPresent", mc.player != null);
        status.addProperty("protocol", McpHttpServer.PROTOCOL_VERSION);
        return McpToolResult.text(status.toString());
    }
}
