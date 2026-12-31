package com.theorem.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * MCP 服务配置：{@code config/theorem/mcp.json}。
 *
 * <p>命令行/配置中的令牌只保存在本地，不写入日志。默认关闭服务；
 * 首次加载会生成随机令牌并落盘，之后由 MCP 窗口或配置文件启用。
 */
public final class McpSettings {

    private static final Logger LOGGER = LoggerFactory.getLogger("theorem-mcp");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int DEFAULT_PORT = 25570;
    private static final int DEFAULT_TOOL_TIMEOUT_MS = 30_000;
    private static final Path FILE = FabricLoader.getInstance().getConfigDir()
        .resolve("theorem").resolve("mcp.json");

    private static McpSettings instance;

    /** 是否在客户端启动后自动开启 MCP 服务。 */
    public boolean enabled = false;
    /** 只绑定 127.0.0.1 的端口。 */
    public int port = DEFAULT_PORT;
    /** Bearer 令牌。 */
    public String token = "";
    /** 单次工具调用在服务端等待主线程结果的超时。 */
    public int toolTimeoutMs = DEFAULT_TOOL_TIMEOUT_MS;

    private McpSettings() {}

    public static synchronized McpSettings load() {
        if (instance != null) return instance;
        McpSettings loaded = null;
        if (Files.exists(FILE)) {
            try {
                loaded = GSON.fromJson(Files.readString(FILE, StandardCharsets.UTF_8), McpSettings.class);
            } catch (Exception e) {
                LOGGER.error("读取 Theorem MCP 配置失败，将使用默认配置: {}", FILE, e);
            }
        }
        if (loaded == null) loaded = new McpSettings();
        boolean changed = loaded.normalize();
        instance = loaded;
        if (changed) loaded.save();
        return loaded;
    }

    private boolean normalize() {
        boolean changed = false;
        if (port < 1024 || port > 65535) {
            port = DEFAULT_PORT;
            changed = true;
        }
        if (toolTimeoutMs < 1_000) {
            toolTimeoutMs = 1_000;
            changed = true;
        } else if (toolTimeoutMs > 120_000) {
            toolTimeoutMs = 120_000;
            changed = true;
        }
        String normalizedToken = token == null ? "" : token.trim();
        if (!normalizedToken.equals(token)) {
            token = normalizedToken;
            changed = true;
        }
        if (token.isBlank()) {
            token = newToken();
            changed = true;
        }
        return changed;
    }

    public void save() {
        try {
            Files.createDirectories(FILE.getParent());
            Files.writeString(FILE, GSON.toJson(this), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.error("写入 Theorem MCP 配置失败: {}", FILE, e);
        }
    }

    public static Path file() {
        return FILE;
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
