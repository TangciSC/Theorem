package com.theorem.mcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 工具注册表。注册在服务端启动前完成；{@code tools/list} 每次按注册顺序生成。
 */
public final class McpToolRegistry {

    /** 保守字符集：避免不同 MCP 客户端对工具名的规范化差异。 */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final Map<String, McpTool> tools = new LinkedHashMap<>();

    public synchronized void register(McpTool tool) {
        if (tool == null) throw new IllegalArgumentException("tool == null");
        String name = tool.name();
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("非法 MCP 工具名: " + name);
        }
        if (tool.description() == null || tool.description().isBlank()) {
            throw new IllegalArgumentException("MCP 工具缺少描述: " + name);
        }
        if (tools.containsKey(name)) {
            throw new IllegalArgumentException("MCP 工具重复注册: " + name);
        }
        tools.put(name, tool);
    }

    public synchronized McpTool find(String name) {
        return name == null ? null : tools.get(name);
    }

    public synchronized List<McpTool> snapshot() {
        return List.copyOf(tools.values());
    }

    public synchronized int size() {
        return tools.size();
    }
}
