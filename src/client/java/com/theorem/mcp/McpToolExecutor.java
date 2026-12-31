package com.theorem.mcp;

import com.google.gson.JsonObject;

import java.util.concurrent.CompletableFuture;

/**
 * 把工具调用切换到拥有 Minecraft 客户端状态的线程执行。
 */
@FunctionalInterface
public interface McpToolExecutor {
    CompletableFuture<McpToolResult> call(McpTool tool, JsonObject arguments);
}
