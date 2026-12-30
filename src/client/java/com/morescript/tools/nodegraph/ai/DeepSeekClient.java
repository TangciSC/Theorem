package com.morescript.tools.nodegraph.ai;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DeepSeek Chat Completions 客户端（OpenAI 兼容协议）。
 *
 * <p><b>协议依据</b>（api-docs.deepseek.com，非猜测）：
 * <ul>
 *   <li>{@code POST {baseUrl}/chat/completions}，{@code baseUrl} 默认 {@code https://api.deepseek.com}</li>
 *   <li>模型可选 {@code deepseek-flash} / {@code deepseek-v4-pro}</li>
 *   <li>工具调用：请求带 {@code tools:[{type:"function",function:{name,description,parameters}}]}；
 *       响应 {@code choices[0].message} 可能带 {@code tool_calls[]}（每项含 {@code id} 与
 *       {@code function.name} / {@code function.arguments}（**JSON 字符串**，需自行解析））</li>
 *   <li>回话：把 assistant 消息原样放回，再追加
 *       {@code {"role":"tool","tool_call_id":<id>,"content":"<结果文本>"}}</li>
 *   <li>{@code thinking} 可关（{@code {"type":"disabled"}}）；Agent 场景关掉可显著降延迟</li>
 * </ul>
 *
 * <p><b>线程</b>：{@link #chat} 立即返回 {@link CompletableFuture}，网络在独立线程池执行 ——
 * Minecraft 渲染线程**绝不能**被 HTTP 阻塞。
 */
public final class DeepSeekClient {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /** 默认端点（官方文档值）。 */
    public static final String DEFAULT_BASE_URL = "https://api.deepseek.com";
    /** 默认模型（官方文档列出的两个 id 之一；flash 更快更省）。 */
    public static final String DEFAULT_MODEL = "deepseek-flash";

    /** 网络线程池：守护线程，避免拖住 JVM 退出。 */
    private static final ExecutorService NET = Executors.newFixedThreadPool(2, new ThreadFactory() {
        private final AtomicInteger seq = new AtomicInteger();
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "morescript-ai-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        }
    });

    private static volatile HttpClient http;

    private DeepSeekClient() {}

    private static HttpClient http() {
        HttpClient h = http;
        if (h == null) {
            synchronized (DeepSeekClient.class) {
                if (http == null) {
                    http = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(20))
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .executor(NET)
                        .build();
                }
                h = http;
            }
        }
        return h;
    }

    /** 一次对话请求的参数。 */
    public static final class Request {
        public String baseUrl = DEFAULT_BASE_URL;
        public String apiKey;
        public String model = DEFAULT_MODEL;
        public List<JsonObject> messages = new ArrayList<>();
        /** 工具定义（OpenAI 格式的 function 对象数组）；空 = 不带工具。 */
        public JsonArray tools;
        public float temperature = 0.3f;
        public int maxTokens = 8192;
        /** 关掉思考模式：Agent 多轮场景下显著降延迟（文档默认是 enabled）。 */
        public boolean disableThinking = true;
        public int timeoutSeconds = 180;
    }

    /** 模型回话的结果。 */
    public static final class Reply {
        /** 自然语言内容（可能为 null —— 只发起工具调用时）。 */
        public String content;
        /** 思考内容（thinking 模式才有；仅供展示/调试）。 */
        public String reasoning;
        /** 工具调用列表（可能为空）。 */
        public final List<ToolCall> toolCalls = new ArrayList<>();
        public String finishReason;
        public int promptTokens, completionTokens, totalTokens;
        /**
         * 命中的输入 token（DeepSeek 专有）。
         *
         * <p><b>口径注意</b>：DeepSeek 的 {@code prompt_tokens} **包含**缓存命中部分
         * （{@code prompt_tokens = prompt_cache_hit_tokens + prompt_cache_miss_tokens}），
         * 这与 OpenAI 的 {@code prompt_tokens_details.cached_tokens} 语义不同 —— 后者是"其中多少命中"。
         * 两个字段名都解析，避免换端点后统计失真。
         */
        public int cacheHitTokens, cacheMissTokens;
        /** 失败时非 null。 */
        public String error;

        public boolean hasToolCalls() { return !toolCalls.isEmpty(); }
        public boolean ok() { return error == null; }
    }

    /** 一次工具调用。 */
    public static final class ToolCall {
        public String id;
        public String name;
        /** 原始 JSON 字符串（模型不保证合法，调用方必须容错解析）。 */
        public String argumentsJson;
        /** 解析后的参数（解析失败时为空对象）。 */
        public JsonObject arguments = new JsonObject();

        /** 供回话时原样放回的 assistant 消息片段。 */
        public JsonObject toJson() {
            JsonObject fn = new JsonObject();
            fn.addProperty("name", name);
            fn.addProperty("arguments", argumentsJson == null ? "{}" : argumentsJson);
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("type", "function");
            o.add("function", fn);
            return o;
        }
    }

    /** 便捷构造一条消息。 */
    public static JsonObject msg(String role, String content) {
        JsonObject o = new JsonObject();
        o.addProperty("role", role);
        o.addProperty("content", content == null ? "" : content);
        return o;
    }

    /** 便捷构造一条工具结果消息（字段名按官方示例：role + tool_call_id + content）。 */
    public static JsonObject toolMsg(String toolCallId, String content) {
        JsonObject o = new JsonObject();
        o.addProperty("role", "tool");
        o.addProperty("tool_call_id", toolCallId);
        o.addProperty("content", content == null ? "" : content);
        return o;
    }

    /**
     * 构造一条「文本 + 图片」的 user 消息。
     *
     * <p><b>为什么必须是 user 消息</b>：DeepSeek 视觉文档明确 ——
     * 图片只允许出现在 {@code user} 消息里，放进 {@code system}/{@code assistant} 会返回 400；
     * 而工具结果走 {@code tool} 角色，同样不能带图。所以"让模型看图"的唯一合法通道
     * 就是**另起一条 user 消息**，这也正是本方法存在的原因。
     *
     * @param text 随图说明（例如"[节点 #2 的预览]"）
     * @param img 图像字节（**JPEG**：预览用 JPEG 编码，见 GraphTools.argbToJpeg 的实测依据）；为空时退化为纯文本消息
     * @param detail 视觉细节档（{@code low} / {@code high}），null 视为 low
     */
    public static JsonObject imageMsg(String text, byte[] img, String detail) {
        JsonObject o = new JsonObject();
        o.addProperty("role", "user");
        if (img == null || img.length == 0) {
            o.addProperty("content", text == null ? "" : text);
            return o;
        }
        JsonArray parts = new JsonArray();
        JsonObject t = new JsonObject();
        t.addProperty("type", "text");
        t.addProperty("text", text == null ? "" : text);
        parts.add(t);

        JsonObject imgPart = new JsonObject();
        imgPart.addProperty("type", "image_url");
        JsonObject url = new JsonObject();
        // 按**实际字节**选 mime，而不是假定调用方给了 JPEG：
        // 标错 mime 在 DeepSeek 侧是按内容检测、不会失败，但一旦将来换了数据源
        // （比如某个节点改成导出 PNG），错误的 mime 会让排查变得很痛苦。
        url.addProperty("url", "data:" + sniffMime(img) + ";base64,"
            + Base64.getEncoder().encodeToString(img));
        // 细节档位。注意：真正决定开销的是**我们导出的像素数**（见 GraphTools.PreviewLevel），
        // detail 只是告诉服务端按什么精度处理；预览是结构性内容，统一用 low 足够。
        url.addProperty("detail", (detail == null || detail.isBlank()) ? "low" : detail.trim());
        imgPart.add("image_url", url);
        parts.add(imgPart);

        o.add("content", parts);
        return o;
    }

    /** 便捷重载：默认 low 细节档。 */
    public static JsonObject imageMsg(String text, byte[] img) {
        return imageMsg(text, img, "low");
    }

    /**
     * 按魔数判断图片格式，返回 mime 子类型。
     *
     * <p>DeepSeek 侧按**文件内容**检测格式（不看声明），所以标错不会失败；
     * 但标对能让日志与抓包可读，也避免将来换数据源时把问题藏起来。
     */
    static String sniffMime(byte[] b) {
        if (b == null || b.length < 4) return "image/png";
        int b0 = b[0] & 0xFF, b1 = b[1] & 0xFF, b2 = b[2] & 0xFF, b3 = b[3] & 0xFF;
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return "image/jpeg";
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return "image/png";
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46) return "image/gif";
        if (b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46) return "image/webp";
        return "image/png";
    }

    /** 把 assistant 消息（含 tool_calls）原样放回消息历史 —— 官方示例要求。 */
    public static JsonObject assistantMsg(Reply reply) {
        JsonObject o = new JsonObject();
        o.addProperty("role", "assistant");
        o.add("content", reply.content == null ? com.google.gson.JsonNull.INSTANCE
                                               : new com.google.gson.JsonPrimitive(reply.content));
        if (reply.hasToolCalls()) {
            JsonArray arr = new JsonArray();
            for (ToolCall tc : reply.toolCalls) arr.add(tc.toJson());
            o.add("tool_calls", arr);
        }
        return o;
    }

    /**
     * 发起一次对话（异步）。**不会**抛异常：所有失败都收敛到 {@link Reply#error}。
     */
    public static CompletableFuture<Reply> chat(Request req) {
        CompletableFuture<Reply> out = new CompletableFuture<>();
        if (req == null) {
            out.complete(err("请求为空"));
            return out;
        }
        String key = req.apiKey == null ? "" : req.apiKey.trim();
        if (key.isEmpty()) {
            out.complete(err("未配置 API Key（请在 MoreScript 设置里填写）"));
            return out;
        }

        HttpRequest httpReq;
        try {
            httpReq = buildHttpRequest(req, key, false);
        } catch (Exception e) {
            out.complete(err("请求构造失败: " + e.getMessage()));
            return out;
        }

        http().sendAsync(httpReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .whenComplete((resp, ex) -> {
                try {
                    if (ex != null) {
                        out.complete(err(describeNetworkError(ex)));
                        return;
                    }
                    int code = resp.statusCode();
                    String text = resp.body() == null ? "" : resp.body();
                    if (code < 200 || code >= 300) {
                        out.complete(err("HTTP " + code + ": " + shorten(extractApiError(text), 500)));
                        return;
                    }
                    out.complete(parseReply(text));
                } catch (Throwable t) {
                    out.complete(err("响应解析异常: " + t));
                }
            });
        return out;
    }

    /** 解析成功响应体为 {@link Reply}。 */
    static Reply parseReply(String json) {
        Reply r = new Reply();
        try {
            JsonObject root = asObject(JsonParser.parseString(json));
            if (root == null) {
                r.error = "响应不是 JSON 对象";
                return r;
            }
            // 同流式路径：字段可能是 JsonNull，"choices": null 在真实响应里出现过
            JsonElement choicesEl = root.get("choices");
            if (choicesEl == null || !choicesEl.isJsonArray() || choicesEl.getAsJsonArray().isEmpty()) {
                r.error = "响应没有 choices";
                return r;
            }
            JsonArray choices = choicesEl.getAsJsonArray();
            JsonObject ch = asObject(choices.get(0));
            if (ch == null) {
                r.error = "响应 choices[0] 不是对象";
                return r;
            }
            r.finishReason = optString(ch, "finish_reason");
            JsonObject m = asObject(ch.get("message"));
            if (m != null) {
                r.content = optString(m, "content");
                r.reasoning = optString(m, "reasoning_content");
                // tool_calls 也可能是 JsonNull（真实响应里出现过）
                JsonElement tcsEl = m.get("tool_calls");
                if (tcsEl != null && tcsEl.isJsonArray()) {
                    for (JsonElement e : tcsEl.getAsJsonArray()) {
                        JsonObject t = asObject(e);
                        if (t == null) continue;
                        ToolCall tc = new ToolCall();
                        tc.id = optString(t, "id");
                        JsonObject fn = asObject(t.get("function"));
                        if (fn != null) {
                            tc.name = optString(fn, "name");
                            tc.argumentsJson = optString(fn, "arguments");
                        }
                        tc.arguments = tryParseObject(tc.argumentsJson);
                        r.toolCalls.add(tc);
                    }
                }
            }
            JsonObject usage = asObject(root.get("usage"));
            if (usage != null) {
                r.promptTokens = optInt(usage, "prompt_tokens");
                r.completionTokens = optInt(usage, "completion_tokens");
                r.totalTokens = optInt(usage, "total_tokens");
                readCacheTokens(usage, r);
            }
        } catch (Throwable t) {
            r.error = "响应解析失败: " + t.getMessage();
        }
        return r;
    }

    /** 模型给的 arguments 是 JSON 字符串，**不保证合法** —— 解析失败退化为空对象，由工具层报"参数错误"。 */
    static JsonObject tryParseObject(String s) {
        if (s == null || s.isBlank()) return new JsonObject();
        try {
            JsonElement e = JsonParser.parseString(s);
            if (e.isJsonObject()) return e.getAsJsonObject();
        } catch (Throwable ignored) {
        }
        return new JsonObject();
    }

    // ==================================================================
    // 流式（SSE）
    // ==================================================================

    /**
     * 流式回调。全部方法都在**后台线程**调用，实现方若碰 UI 状态须自行切回主线程。
     */
    public interface StreamHandler {
        /** 正文增量（直接可追加到展示内容）。 */
        void onTextDelta(String delta);
        /** 推理增量（思考模式才有）。 */
        void onReasoningDelta(String delta);
        /** 一段完整工具调用已组装完成（arguments 已拼好并解析）。 */
        void onToolCall(ToolCall call);
    }

    /**
     * 流式解析累积器。
     *
     * <p><b>三条来自 DeepSeek 协议的硬约束</b>（均已在其官方 adapter 实现中核实）：
     * <ol>
     *   <li><b>工具调用按 {@code delta.tool_calls[].index} 分片累积</b>：id 与函数名只在首片出现，
     *       后续片只带 arguments 片段 —— 必须按 index 归并，不能每片当新调用。</li>
     *   <li><b>空的 {@code reasoning_content} 不能开块</b>：思考模式的首片会带一个空字符串，
     *       若据此开块会产生多余的空推理块。</li>
     *   <li><b>usage 与 finish 要延迟到 {@code [DONE]}</b>：usage 可能挂在 finish 片上，
     *       也可能作为尾随的纯 usage 片到达；统一压到结束再结算，保证"finish 之后不再有内容"。</li>
     * </ol>
     */
    static final class Accumulator {
        final StringBuilder text = new StringBuilder();
        final StringBuilder reasoning = new StringBuilder();
        /** index → 工具调用（按 index 归并分片）。 */
        final java.util.TreeMap<Integer, ToolCall> calls = new java.util.TreeMap<>();
        final StringBuilder[] argBufs = new StringBuilder[64];

        String finishReason;
        int promptTokens, completionTokens, totalTokens;
        int cacheHitTokens, cacheMissTokens;
        /** 非 2xx 或协议错误：只保留首条，避免尾随噪声覆盖根因。 */
        String error;

        /**
         * 吃一个 SSE data 负载。
         *
         * @return true 表示收到 {@code [DONE]}，流应正常结束
         */
        boolean accept(String payload, StreamHandler handler) {
            if (payload == null) return false;
            String p = payload.trim();
            if (p.isEmpty()) return false;
            if ("[DONE]".equals(p)) {
                if (finishReason == null) finishReason = "stop";
                return true;
            }
            JsonObject chunk;
            try {
                JsonElement parsed = JsonParser.parseString(p);
                // 注意：必须显式判类型。JsonParser 可能给出 null/数组/标量，
                // 直接 getAsJsonObject() 会抛 ClassCastException（JsonNull → JsonObject），
                // 而那是 RuntimeException，不会被下面的语法异常兜住。
                if (!parsed.isJsonObject()) {
                    if (error == null) {
                        error = "流式数据不是 JSON 对象（MALFORMED_RESPONSE）: " + shorten(p, 120);
                    }
                    return false;
                }
                chunk = parsed.getAsJsonObject();
            } catch (Throwable t) {
                if (error == null) error = "流式数据解析失败（MALFORMED_RESPONSE）: " + shorten(p, 120);
                return false;
            }
            // 注意：getAsJsonArray() 在字段为 JsonNull 时会抛 ClassCastException，
            // 必须先用 isJsonArray() 判类型（真实 API 会给出 "choices": null）。
            JsonElement choicesEl = chunk.get("choices");
            if (choicesEl != null && choicesEl.isJsonArray()) {
                JsonArray choices = choicesEl.getAsJsonArray();
                for (JsonElement ce : choices) {
                    if (!ce.isJsonObject()) continue;
                    JsonObject ch = ce.getAsJsonObject();
                    JsonElement de = ch.get("delta");
                    JsonObject delta = (de != null && de.isJsonObject()) ? de.getAsJsonObject() : null;
                    if (delta != null) {
                        // 1) 推理增量（空串忽略，避免开空块）
                        JsonElement re = delta.get("reasoning_content");
                        if (re != null && !re.isJsonNull()) {
                            String r = re.getAsString();
                            if (r != null && !r.isEmpty()) {
                                reasoning.append(r);
                                if (handler != null) handler.onReasoningDelta(r);
                            }
                        }
                        // 2) 正文增量
                        JsonElement ce2 = delta.get("content");
                        if (ce2 != null && !ce2.isJsonNull()) {
                            String c = ce2.getAsString();
                            if (c != null && !c.isEmpty()) {
                                text.append(c);
                                if (handler != null) handler.onTextDelta(c);
                            }
                        }
                        // 3) 工具调用分片：按 index 归并
                        JsonElement tcsEl = delta.get("tool_calls");
                        if (tcsEl != null && tcsEl.isJsonArray()) {
                            for (JsonElement te : tcsEl.getAsJsonArray()) {
                                JsonObject t = asObject(te);
                                if (t == null) continue;
                                int idx = optInt(t, "index");
                                if (idx < 0 || idx >= argBufs.length) idx = 0;
                                ToolCall tc = calls.get(idx);
                                if (tc == null) {
                                    tc = new ToolCall();
                                    calls.put(idx, tc);
                                    argBufs[idx] = new StringBuilder();
                                }
                                JsonElement idEl = t.get("id");
                                if (idEl != null && !idEl.isJsonNull()) tc.id = idEl.getAsString();
                                JsonObject fn = asObject(t.get("function"));
                                if (fn != null) {
                                    JsonElement ne = fn.get("name");
                                    if (ne != null && !ne.isJsonNull()) tc.name = ne.getAsString();
                                    JsonElement ae = fn.get("arguments");
                                    if (ae != null && !ae.isJsonNull()) argBufs[idx].append(ae.getAsString());
                                }
                            }
                        }
                    }
                    JsonElement fr = ch.get("finish_reason");
                    if (fr != null && !fr.isJsonNull() && fr.isJsonPrimitive()) finishReason = fr.getAsString();
                }
            }
            JsonObject usage = asObject(chunk.get("usage"));
            if (usage != null) {
                promptTokens = optInt(usage, "prompt_tokens");
                completionTokens = optInt(usage, "completion_tokens");
                totalTokens = optInt(usage, "total_tokens");
                // 复用非流式那套解析：口径（命中是否含在 prompt 里）必须一致，否则统计会漂
                Reply tmp = new Reply();
                tmp.promptTokens = promptTokens;
                readCacheTokens(usage, tmp);
                cacheHitTokens = tmp.cacheHitTokens;
                cacheMissTokens = tmp.cacheMissTokens;
            }
            return false;
        }

        /** 流结束后结算为一次完整回话（按 index 顺序触发工具回调）。 */
        Reply toReply(StreamHandler handler) {
            Reply r = new Reply();
            r.content = text.length() > 0 ? text.toString() : null;
            r.reasoning = reasoning.length() > 0 ? reasoning.toString() : null;
            r.finishReason = finishReason;
            r.promptTokens = promptTokens;
            r.completionTokens = completionTokens;
            r.totalTokens = totalTokens;
            r.cacheHitTokens = cacheHitTokens;
            r.cacheMissTokens = cacheMissTokens;
            for (java.util.Map.Entry<Integer, ToolCall> e : calls.entrySet()) {
                ToolCall tc = e.getValue();
                StringBuilder ab = argBufs[e.getKey()];
                tc.argumentsJson = ab == null ? "{}" : ab.toString();
                tc.arguments = tryParseObject(tc.argumentsJson);
                r.toolCalls.add(tc);
                if (handler != null) handler.onToolCall(tc);
            }
            if (error != null) r.error = error;
            return r;
        }
    }

    /**
     * 发起一次**流式**对话。
     *
     * <p>始终开 {@code stream_options.include_usage}：usage 可能附着在 finish 片，
     * 也可能作为尾随的纯 usage 片到达，由累积器统一结算。
     *
     * <p>失败语义与 {@link #chat} 一致：不抛异常，错误收敛到 {@link Reply#error}。
     *
     * @param handler 增量回调；可为 null（只取最终结果）
     */
    public static CompletableFuture<Reply> chatStream(Request req, StreamHandler handler) {
        CompletableFuture<Reply> out = new CompletableFuture<>();
        String key = req == null ? "" : (req.apiKey == null ? "" : req.apiKey.trim());
        if (req == null) { out.complete(err("请求为空")); return out; }
        if (key.isEmpty()) { out.complete(err("未配置 API Key（请在 MoreScript 设置里填写）")); return out; }

        HttpRequest httpReq;
        try {
            httpReq = buildHttpRequest(req, key, true);
        } catch (Exception e) {
            out.complete(err("请求构造失败: " + e.getMessage()));
            return out;
        }

        NET.execute(() -> {
            try {
                HttpResponse<InputStream> resp = http().send(httpReq, HttpResponse.BodyHandlers.ofInputStream());
                int code = resp.statusCode();
                if (code < 200 || code >= 300) {
                    String body = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
                    out.complete(err("HTTP " + code + ": " + shorten(extractApiError(body), 500)));
                    return;
                }
                out.complete(readSse(resp.body(), handler));
            } catch (Throwable t) {
                out.complete(err(describeNetworkError(t)));
            }
        });
        return out;
    }

    /**
     * 读 SSE 流并结算为 {@link Reply}。
     *
     * <p>SSE 分帧规则：空行分隔事件、{@code data:} 行承载负载。
     * 流在未见 {@code [DONE]} 时结束 ⇒ 传输被截断，结果不可信（{@code STREAM_CLOSED}）。
     */
    static Reply readSse(InputStream in, StreamHandler handler) throws Exception {
        Accumulator acc = new Accumulator();
        StringBuilder data = new StringBuilder();
        boolean done = false;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty()) {
                    if (data.length() > 0) {
                        if (acc.accept(data.toString(), handler)) { done = true; break; }
                        data.setLength(0);
                    }
                    continue;
                }
                // SSE 注释（以 ':' 开头）是传输层心跳，不进入负载
                if (line.charAt(0) == ':') continue;
                if (line.startsWith("data:")) {
                    String v = line.substring(5);
                    if (v.startsWith(" ")) v = v.substring(1);
                    if (data.length() > 0) data.append('\n');
                    data.append(v);
                }
            }
            if (!done && data.length() > 0) {
                done = acc.accept(data.toString(), handler);
            }
        }
        Reply r = acc.toReply(handler);
        if (r.error == null && !done) {
            r.error = "流式响应未正常结束（缺少 [DONE]），结果可能不完整（STREAM_CLOSED）";
        }
        // 协议退化：正常结束但既无内容也无工具调用
        if (r.error == null && !r.hasToolCalls()
            && (r.content == null || r.content.isBlank())
            && (r.reasoning == null || r.reasoning.isBlank())
            && !"length".equals(r.finishReason)) {
            r.error = "模型返回了空响应（EMPTY_RESPONSE）";
        }
        return r;
    }

    /** 按流式/非流式构造请求体（两处共用，避免字段漂移）。 */
    private static JsonObject buildRequestBody(Request req, boolean stream) {
        JsonObject body = new JsonObject();
        body.addProperty("model", req.model == null || req.model.isBlank() ? DEFAULT_MODEL : req.model.trim());
        JsonArray msgs = new JsonArray();
        for (JsonObject m : req.messages) msgs.add(m);
        body.add("messages", msgs);
        if (req.tools != null && !req.tools.isEmpty()) {
            body.add("tools", req.tools);
            body.addProperty("tool_choice", "auto");
        }
        body.addProperty("temperature", req.temperature);
        body.addProperty("max_tokens", req.maxTokens);
        body.addProperty("stream", stream);
        if (stream) {
            // 让 usage 随流返回（官方 adapter 恒开此开关）
            JsonObject so = new JsonObject();
            so.addProperty("include_usage", true);
            body.add("stream_options", so);
        }
        if (req.disableThinking) {
            JsonObject th = new JsonObject();
            th.addProperty("type", "disabled");
            body.add("thinking", th);
        }
        return body;
    }

    /** 构造 HTTP 请求（流式/非流式共用）。 */
    private static HttpRequest buildHttpRequest(Request req, String key, boolean stream) {
        String url = stripTrailingSlash(req.baseUrl == null || req.baseUrl.isBlank()
            ? DEFAULT_BASE_URL : req.baseUrl.trim()) + "/chat/completions";
        return HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(Math.max(10, req.timeoutSeconds)))
            .header("Content-Type", "application/json; charset=utf-8")
            .header("Accept", stream ? "text/event-stream" : "application/json")
            .header("Authorization", "Bearer " + key)
            .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(buildRequestBody(req, stream)), StandardCharsets.UTF_8))
            .build();
    }


    /** 从错误响应里挖出可读信息（DeepSeek 与 OpenAI 同为 {"error":{"message":..}}）。 */
    static String extractApiError(String body) {
        if (body == null || body.isBlank()) return "(空响应体)";
        try {
            JsonObject root = asObject(JsonParser.parseString(body));
            if (root != null) {
                JsonObject e = asObject(root.get("error"));
                if (e != null) {
                    String m = optString(e, "message");
                    if (m != null && !m.isBlank()) return m;
                }
            }
        } catch (Throwable ignored) {
        }
        return body;
    }

    /**
     * 从 usage 里读缓存命中/未命中。
     *
     * <p>兼容两种写法：DeepSeek 的 {@code prompt_cache_hit_tokens / prompt_cache_miss_tokens}，
     * 以及 OpenAI 风格的 {@code prompt_tokens_details.cached_tokens}（此时 miss = prompt - cached）。
     * 两者都缺失时不做任何推断 —— 宁可显示"无数据"，也不要编一个数字出来。
     */
    static void readCacheTokens(JsonObject usage, Reply r) {
        int hit = optInt(usage, "prompt_cache_hit_tokens");
        int miss = optInt(usage, "prompt_cache_miss_tokens");
        if (hit == 0 && miss == 0) {
            JsonObject det = asObject(usage.get("prompt_tokens_details"));
            if (det != null) {
                int cached = optInt(det, "cached_tokens");
                if (cached > 0) {
                    hit = cached;
                    miss = Math.max(0, r.promptTokens - cached);
                }
            }
        }
        r.cacheHitTokens = hit;
        r.cacheMissTokens = miss;
    }

    /**
     * 安全取对象：非对象（含 {@code JsonNull}）一律返回 {@code null}。
     *
     * <p>必须用它替代 {@code getAsJsonObject()} —— 后者对 {@code JsonNull}/数组/标量会抛
     * {@code ClassCastException}，而那是 {@code RuntimeException}，容易穿透只捕获语法异常的兜底。
     */
    static JsonObject asObject(JsonElement e) {
        return (e != null && e.isJsonObject()) ? e.getAsJsonObject() : null;
    }

    /** 网络异常转人话（把常见情况点明，省得用户面对一串类名）。 */
    static String describeNetworkError(Throwable ex) {
        Throwable t = ex;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        String name = t.getClass().getSimpleName();
        String m = t.getMessage() == null ? "" : t.getMessage();
        if (name.contains("ConnectTimeout") || m.contains("Connect timed out")) {
            return "连接超时：无法访问 API 地址（检查网络/代理，或改用可访问的 baseUrl）";
        }
        if (name.contains("HttpTimeout") || m.contains("request timed out")) {
            return "请求超时：模型响应过慢（可减小图规模，或在设置里加大超时）";
        }
        if (name.contains("UnknownHost")) {
            return "域名解析失败：检查 baseUrl 是否正确";
        }
        return name + ": " + m;
    }

    private static Reply err(String message) {
        Reply r = new Reply();
        r.error = message;
        return r;
    }

    private static String stripTrailingSlash(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') end--;
        return s.substring(0, end);
    }

    private static String shorten(String s, int max) {
        if (s == null) return "";
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String optString(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return (e == null || e.isJsonNull()) ? null : e.getAsString();
    }

    private static int optInt(JsonObject o, String key) {
        JsonElement e = o.get(key);
        try {
            return (e == null || e.isJsonNull()) ? 0 : e.getAsInt();
        } catch (Throwable ignored) {
            return 0;
        }
    }
}
