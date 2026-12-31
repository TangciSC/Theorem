package com.theorem.mcp;

import com.google.gson.JsonObject;

/**
 * 一个对外暴露的 MCP 工具。
 *
 * <p>工具实现只在 Minecraft 客户端主线程被调用（由 {@link TheoremMcp} 的调度队列保证），
 * 因此可以直接读取/修改 Minecraft 客户端状态。HTTP 线程只负责协议解析。
 */
public interface McpTool {

    /** 原始工具名；DSH 侧会显示为 {@code mcp__theorem__<name>}。 */
    String name();

    /** 给模型看的工具说明。 */
    String description();

    /** JSON Schema（顶层必须是 object）。 */
    JsonObject inputSchema();

    /**
     * 在客户端主线程执行工具。
     *
     * @param arguments 已解析的 arguments 对象，不会是 {@code null}
     * @return 工具结果；业务错误请返回 {@link McpToolResult#error(String)}
     */
    McpToolResult call(JsonObject arguments) throws Exception;
}
