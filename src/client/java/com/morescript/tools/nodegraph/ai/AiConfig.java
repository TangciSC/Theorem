package com.morescript.tools.nodegraph.ai;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.morescript.ide.MoreScriptConfig;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * AI 功能的配置（API Key / 端点 / 模型）。
 *
 * <p><b>存哪</b>：{@code config/morescript/secrets/ai.json}，用 Gson（与 {@code NodeGraphPersistence} 一致）。
 * 不放 {@code MoreScriptConfig} 的原因是后者会被「设置界面」整体重写，
 * 而 API Key 属于敏感项，单独一个文件更便于用户自己决定要不要随存档分享。
 *
 * <p><b>关于安全，说实话</b>：Key 以**明文**存在本地 JSON 里（Minecraft 客户端 mod 没有可靠的
 * 系统级密钥库可用）。因此：① 界面会明确提示存放位置；② 不要把该文件随整合包/存档分发；
 * ③ 若担心，可用环境变量 {@code MORESCRIPT_DEEPSEEK_KEY} 覆盖（不落盘）。
 */
public final class AiConfig {

    /** 环境变量优先级高于配置文件（适合不想让 key 落盘的场景）。 */
    public static final String ENV_API_KEY = "MORESCRIPT_DEEPSEEK_KEY";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private static String apiKey = "";
    private static String baseUrl = DeepSeekClient.DEFAULT_BASE_URL;
    private static String model = DeepSeekClient.DEFAULT_MODEL;
    private static float temperature = 0.3f;
    /**
     * 轮数上限：**0 = 不限制**（默认）。
     *
     * <p>默认不设限是刻意的：复杂图 12 轮经常不够用，被截断后还得手动"接着改"。
     * 不设限的代价是模型绕圈会持续消耗 token，所以配了两道刹车：
     * ① 用户随时可点「停止」；② 连续 25 轮无任何成功操作的自动保险丝。
     * 想保守一些就把它设成正数（也可以直接改 config/morescript/secrets/ai.json）。
     */
    private static int maxRounds = 0;
    private static boolean loaded;

    private AiConfig() {}

    /**
     * 配置文件路径：{@code config/morescript/secrets/ai.json}。
     *
     * <p>放在 {@code secrets/} 而不是与 {@code config.json} 平级：这里含 **API Key**，
     * 单独分目录便于将来"打包/分享配置时排除敏感信息"，也让用户一眼看出哪个文件别外传。
     */
    public static Path configPath() {
        try {
            return FabricLoader.getInstance().getConfigDir()
                .resolve("morescript").resolve("secrets").resolve("ai.json");
        } catch (Throwable t) {
            return Path.of("config", "morescript", "secrets", "ai.json");
        }
    }

    // ---------------------------------------------------------------- 读写

    /** 落盘用的数据形状（字段名固定，便于手改）。 */
    private static final class Data {
        String apiKey = "";
        String baseUrl = DeepSeekClient.DEFAULT_BASE_URL;
        String model = DeepSeekClient.DEFAULT_MODEL;
        float temperature = 0.3f;
        int maxRounds = 0;      // 0 = 不限制
    }

    private static void ensureLoaded() {
        if (loaded) return;
        loaded = true;
        load();
    }

    public static synchronized void load() {
        try {
            Path p = configPath();
            if (!Files.isRegularFile(p)) return;
            String json = Files.readString(p, StandardCharsets.UTF_8);
            Data d = GSON.fromJson(json, Data.class);
            if (d == null) return;
            if (d.apiKey != null) apiKey = d.apiKey.trim();
            if (d.baseUrl != null && !d.baseUrl.isBlank()) baseUrl = d.baseUrl.trim();
            if (d.model != null && !d.model.isBlank()) model = d.model.trim();
            if (d.temperature > 0f && d.temperature <= 2f) temperature = d.temperature;
        } catch (Throwable t) {
            System.err.println("[MoreScript] AI 配置读取失败: " + t.getMessage());
        }
    }

    public static synchronized boolean save() {
        try {
            Path p = configPath();
            Files.createDirectories(p.getParent());
            Data d = new Data();
            d.apiKey = apiKey;
            d.baseUrl = baseUrl;
            d.model = model;
            d.temperature = temperature;
            Files.writeString(p, GSON.toJson(d), StandardCharsets.UTF_8);
            return true;
        } catch (Throwable t) {
            System.err.println("[MoreScript] AI 配置保存失败: " + t.getMessage());
            return false;
        }
    }

    // ---------------------------------------------------------------- 取值

    /** 生效的 API Key：环境变量优先，其次配置文件。 */
    public static String effectiveApiKey() {
        ensureLoaded();
        String env = System.getenv(ENV_API_KEY);
        if (env != null && !env.isBlank()) return env.trim();
        return apiKey == null ? "" : apiKey.trim();
    }

    /** Key 是否来自环境变量（界面据此提示"已由环境变量提供，界面输入会被忽略"）。 */
    public static boolean apiKeyFromEnv() {
        String env = System.getenv(ENV_API_KEY);
        return env != null && !env.isBlank();
    }

    public static String getApiKey()      { ensureLoaded(); return apiKey == null ? "" : apiKey; }
    public static String getBaseUrl()     { ensureLoaded(); return baseUrl; }
    public static String getModel()       { ensureLoaded(); return model; }
    public static float getTemperature()  { ensureLoaded(); return temperature; }
    /** 轮数上限；0 = 不限制（默认）。 */
    public static int getMaxRounds()      { ensureLoaded(); return maxRounds; }

    public static void setApiKey(String v)      { ensureLoaded(); apiKey = v == null ? "" : v.trim(); }
    public static void setBaseUrl(String v)     { ensureLoaded(); baseUrl = (v == null || v.isBlank()) ? DeepSeekClient.DEFAULT_BASE_URL : v.trim(); }
    public static void setModel(String v)       { ensureLoaded(); model = (v == null || v.isBlank()) ? DeepSeekClient.DEFAULT_MODEL : v.trim(); }
    public static void setTemperature(float v)  { ensureLoaded(); temperature = Math.max(0.01f, Math.min(2f, v)); }
    /** 设置轮数上限（<=0 一律记为 0 = 不限制）。 */
    public static void setMaxRounds(int v)      { ensureLoaded(); maxRounds = Math.max(0, v); }

    /** 是否已配置到"可以发请求"的程度。 */
    public static boolean isConfigured() {
        return !effectiveApiKey().isEmpty();
    }

    /** 供界面显示：Key 打码。 */
    public static String maskedApiKey() {
        String k = effectiveApiKey();
        if (k.isEmpty()) return "";
        if (k.length() <= 8) return "****";
        return k.substring(0, 4) + "****" + k.substring(k.length() - 4);
    }

    /**
     * 结合"设置界面里正在编辑的临时值"生成一次请求配置。
     *
     * <p>界面允许未保存就试用，故传入临时值而非直接读全局。
     */
    public static void applyTo(GraphAgent agent, String keyOverride, String urlOverride, String modelOverride) {
        String k = (keyOverride != null && !keyOverride.isBlank()) ? keyOverride : effectiveApiKey();
        String u = (urlOverride != null && !urlOverride.isBlank()) ? urlOverride : getBaseUrl();
        String m = (modelOverride != null && !modelOverride.isBlank()) ? modelOverride : getModel();
        agent.configure(k, u, m);
        agent.setRoundLimit(getMaxRounds());
    }

    /** 便捷：是否处于"离线无 Key"状态（界面据此给出引导）。 */
    public static boolean needsSetup() {
        return !isConfigured();
    }

    /** 与 MoreScriptConfig 的坐标设置无冲突的小工具：返回 config 目录的可读路径。 */
    public static String configPathForDisplay() {
        try {
            return configPath().toAbsolutePath().toString();
        } catch (Throwable t) {
            return configPath().toString();
        }
    }
}
