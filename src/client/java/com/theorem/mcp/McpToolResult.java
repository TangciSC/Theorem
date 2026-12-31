package com.theorem.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.List;

/**
 * MCP {@code tools/call} 的返回值，对应协议中的 {@code content} + {@code isError}。
 */
public final class McpToolResult {

    /**
     * 一条内容块。当前支持文本与图片；图片数据为 Base64，不带 data URI 前缀。
     */
    public static final class Content {
        private final String type;
        private final String text;
        private final String data;
        private final String mimeType;

        private Content(String type, String text, String data, String mimeType) {
            this.type = type;
            this.text = text;
            this.data = data;
            this.mimeType = mimeType;
        }

        public static Content text(String text) {
            return new Content("text", text == null ? "" : text, null, null);
        }

        public static Content image(String base64Data, String mimeType) {
            return new Content("image", null, base64Data == null ? "" : base64Data,
                mimeType == null || mimeType.isBlank() ? "image/png" : mimeType);
        }

        public String type() { return type; }

        private JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("type", type);
            if ("image".equals(type)) {
                o.addProperty("data", data);
                o.addProperty("mimeType", mimeType);
            } else {
                o.addProperty("text", text);
            }
            return o;
        }
    }

    private final List<Content> content;
    private final boolean error;

    private McpToolResult(List<Content> content, boolean error) {
        this.content = List.copyOf(content);
        this.error = error;
    }

    public static McpToolResult text(String text) {
        return new McpToolResult(List.of(Content.text(text)), false);
    }

    public static McpToolResult error(String message) {
        return new McpToolResult(List.of(Content.text(message)), true);
    }

    public static McpToolResult of(List<Content> content, boolean error) {
        return new McpToolResult(content, error);
    }

    public boolean isError() {
        return error;
    }

    public List<Content> content() {
        return content;
    }

    public JsonObject toJson() {
        JsonArray arr = new JsonArray();
        for (Content c : content) arr.add(c.toJson());
        JsonObject out = new JsonObject();
        out.add("content", arr);
        if (error) out.addProperty("isError", true);
        return out;
    }
}
