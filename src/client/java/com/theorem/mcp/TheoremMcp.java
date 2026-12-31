package com.theorem.mcp;

import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Theorem MCP 服务的生命周期入口。
 *
 * <p>{@link #init()} 在客户端初始化末尾调用；{@link #tick()} 每客户端 tick 驱动主线程工具队列；
 * {@link #shutdown()} 在客户端退出时释放端口。领域工具在 {@link #registerTools()} 中注册。
 */
public final class TheoremMcp {

    private static final Logger LOGGER = LoggerFactory.getLogger("theorem-mcp");
    private static final String SERVER_INSTRUCTIONS =
        "Theorem MCP 服务运行在 Minecraft 客户端内。工具调用会在客户端主线程执行；与游戏状态相关的工具需要先进入世界。";
    private static final McpToolRegistry TOOLS = new McpToolRegistry();

    private static McpSettings settings;
    private static volatile McpHttpServer server;
    private static volatile McpMainThreadQueue queue;
    private static String lastStartError;
    private static boolean initialized;

    private TheoremMcp() {}

    public static synchronized void init() {
        if (initialized) return;
        initialized = true;
        settings = McpSettings.load();
        registerTools();
        if (settings.enabled) startServer();
    }

    private static void registerTools() {
        TOOLS.register(new PingTool());
        // 领域工具（脚本、节点图、状态/选区、截图等）待用户确定清单后在此注册。
    }

    private static void startServer() {
        if (server != null || settings == null) return;
        McpMainThreadQueue newQueue = new McpMainThreadQueue(64);
        McpToolExecutor executor = (tool, arguments) -> newQueue.submit(() -> tool.call(arguments));
        try {
            String version = FabricLoader.getInstance().getModContainer("theorem")
                .map(container -> container.getMetadata().getVersion().getFriendlyString())
                .filter(value -> value != null && !value.isBlank())
                .orElse("unknown");
            McpHttpServer created = new McpHttpServer(settings.port, settings.token, TOOLS, executor,
                settings.toolTimeoutMs, version, SERVER_INSTRUCTIONS);
            queue = newQueue;
            server = created;
            lastStartError = null;
            LOGGER.info("Theorem MCP 服务就绪：{}，已注册工具 {} 个", created.endpoint(), TOOLS.size());
        } catch (Throwable t) {
            newQueue.close();
            lastStartError = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            LOGGER.error("Theorem MCP 服务启动失败（端口 {}）: {}", settings.port, lastStartError, t);
        }
    }

    private static void stopServer() {
        McpHttpServer current = server;
        server = null;
        if (current != null) {
            try {
                current.close();
            } catch (Throwable t) {
                LOGGER.warn("关闭 Theorem MCP 服务失败", t);
            }
        }
        McpMainThreadQueue currentQueue = queue;
        queue = null;
        if (currentQueue != null) currentQueue.close();
    }

    /** 每客户端 tick 调用；只处理有限数量的工具任务。 */
    public static void tick() {
        McpMainThreadQueue current = queue;
        if (current == null) return;
        try {
            current.drain(16);
        } catch (Throwable t) {
            LOGGER.error("Theorem MCP 主线程调度失败", t);
        }
    }

    /** 客户端退出时调用。 */
    public static synchronized void shutdown() {
        stopServer();
    }

    public static synchronized void setEnabled(boolean enabled) {
        if (settings == null || settings.enabled == enabled) return;
        settings.enabled = enabled;
        settings.save();
        if (enabled) {
            startServer();
        } else {
            lastStartError = null;
            stopServer();
        }
    }

    public static synchronized void setPort(int requestedPort) {
        if (settings == null) return;
        int port = Math.max(1024, Math.min(65535, requestedPort));
        if (settings.port == port) return;
        settings.port = port;
        settings.save();
        if (settings.enabled) {
            stopServer();
            lastStartError = null;
            startServer();
        }
    }

    public static synchronized void restart() {
        if (settings == null) return;
        stopServer();
        lastStartError = null;
        if (settings.enabled) startServer();
    }

    public static synchronized boolean isEnabled() {
        return settings != null && settings.enabled;
    }

    public static synchronized boolean isRunning() {
        return server != null;
    }

    public static synchronized int configuredPort() {
        return settings == null ? 25570 : settings.port;
    }

    public static synchronized int port() {
        McpHttpServer current = server;
        return current != null ? current.port() : configuredPort();
    }

    public static synchronized String endpoint() {
        return "http://127.0.0.1:" + port() + "/mcp";
    }

    /** 完整令牌，仅用于复制按钮等本地操作；不要写日志。 */
    public static synchronized String token() {
        return settings == null ? "" : settings.token;
    }

    public static synchronized String maskedToken() {
        String value = token();
        if (value.length() <= 4) return "****";
        return "********" + value.substring(value.length() - 4);
    }

    public static synchronized String lastError() {
        if (lastStartError != null) return lastStartError;
        McpHttpServer current = server;
        if (current == null) return null;
        String error = current.lastError();
        return error == null || error.isBlank() ? null : error;
    }

    public static synchronized long requestCount() {
        McpHttpServer current = server;
        return current == null ? 0 : current.requestCount();
    }

    public static synchronized long toolCallCount() {
        McpHttpServer current = server;
        return current == null ? 0 : current.toolCallCount();
    }

    public static synchronized String lastClient() {
        McpHttpServer current = server;
        return current == null ? "" : current.clientInfo();
    }

    public static synchronized long lastRequestAtMillis() {
        McpHttpServer current = server;
        return current == null ? 0L : current.lastRequestAtMillis();
    }

    public static synchronized String lastToolCall() {
        McpHttpServer current = server;
        return current == null ? "" : current.lastToolCall();
    }

    public static synchronized long lastToolCallAtMillis() {
        McpHttpServer current = server;
        return current == null ? 0L : current.lastToolCallAtMillis();
    }

    public static int toolCount() {
        return TOOLS.size();
    }

    public static String configPath() {
        return McpSettings.file().toString();
    }
}
