package com.theorem.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Theorem 的本地 MCP Streamable HTTP 端点。
 *
 * <p><b>协议版本</b>：对外协商为 MCP {@value #PROTOCOL_VERSION}（旧版协议）。
 * DSH 0.4.0-rc.2 的客户端会先用 2026-07-28 发起 {@code server/discover} 探测；
 * 本端对该未知方法返回 JSON-RPC {@code -32601}，客户端随即回退到旧版
 * {@code initialize} 握手（实测官方 {@code @modelcontextprotocol/client} 2.2.0 支持此回退）。
 *
 * <p><b>传输</b>：只监听 {@code 127.0.0.1}，单一路径 {@code /mcp}，要求
 * {@code Authorization: Bearer <token>}；无状态、不发送会话 ID，响应统一为 JSON
 * （POST 的通知/响应返回 202，GET/DELETE 返回 405，不提供服务器主动 SSE 流）。
 *
 * <p>HTTP 线程只做协议解析；工具执行由 {@link McpToolExecutor} 转交给主线程。
 */
public final class McpHttpServer implements AutoCloseable {

    public static final String PROTOCOL_VERSION = "2025-06-18";

    private static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
    private static final int HTTP_THREADS = 8;
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final HttpServer http;
    private final ExecutorService httpExecutor;
    private final byte[] tokenBytes;
    private final McpToolRegistry tools;
    private final McpToolExecutor toolExecutor;
    private final long toolTimeoutMs;
    private final String serverVersion;
    private final String instructions;
    private final int port;
    private final Logger log = LoggerFactory.getLogger("theorem-mcp");
    private final ConcurrentHashMap<String, CompletableFuture<McpToolResult>> inFlight = new ConcurrentHashMap<>();
    private final AtomicLong requestCount = new AtomicLong();
    private final AtomicLong toolCallCount = new AtomicLong();
    private final AtomicLong authFailures = new AtomicLong();

    private volatile long lastRequestAt;
    private volatile String clientName = "";
    private volatile String clientVersion = "";
    private volatile String lastError = "";
    private volatile String lastToolCall = "";
    private volatile long lastToolCallAt;

    public McpHttpServer(int port, String token, McpToolRegistry tools, McpToolExecutor toolExecutor,
                         long toolTimeoutMs, String serverVersion, String instructions) throws IOException {
        if (token == null || token.isBlank()) throw new IllegalArgumentException("MCP token 不能为空");
        if (tools == null) throw new IllegalArgumentException("tools == null");
        if (toolExecutor == null) throw new IllegalArgumentException("toolExecutor == null");
        this.tokenBytes = token.getBytes(StandardCharsets.UTF_8);
        this.tools = tools;
        this.toolExecutor = toolExecutor;
        this.toolTimeoutMs = Math.max(1_000L, Math.min(toolTimeoutMs, 120_000L));
        this.serverVersion = serverVersion == null ? "" : serverVersion;
        this.instructions = instructions == null ? "" : instructions;

        HttpServer created = HttpServer.create(
            new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0);
        AtomicInteger threadSeq = new AtomicInteger();
        ExecutorService exec = Executors.newFixedThreadPool(HTTP_THREADS, r -> {
            Thread t = new Thread(r, "TheoremMCP-HTTP-" + threadSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        this.http = created;
        this.httpExecutor = exec;
        this.port = created.getAddress().getPort();
        try {
            created.createContext("/mcp", this::handle);
            created.setExecutor(exec);
            created.start();
        } catch (Throwable t) {
            try { created.stop(0); } catch (Throwable ignored) {}
            exec.shutdownNow();
            throw t;
        }
        log.info("Theorem MCP 服务已监听 {}", endpoint());
    }

    public int port() {
        return port;
    }

    public String endpoint() {
        return "http://127.0.0.1:" + port + "/mcp";
    }

    public long requestCount() { return requestCount.get(); }

    public long toolCallCount() { return toolCallCount.get(); }

    public long authFailures() { return authFailures.get(); }

    public long lastRequestAtMillis() { return lastRequestAt; }

    public String clientInfo() {
        if (clientName.isEmpty()) return "";
        return clientVersion.isEmpty() ? clientName : clientName + " " + clientVersion;
    }

    public String lastError() { return lastError; }

    public String lastToolCall() { return lastToolCall; }

    public long lastToolCallAtMillis() { return lastToolCallAt; }

    @Override
    public void close() {
        try {
            http.stop(0);
        } catch (Throwable t) {
            log.warn("停止 Theorem MCP HTTP 服务失败", t);
        } finally {
            httpExecutor.shutdownNow();
        }
        for (CompletableFuture<McpToolResult> future : inFlight.values()) {
            future.cancel(true);
        }
        inFlight.clear();
    }

    // ------------------------------------------------------------------ HTTP

    private void handle(HttpExchange exchange) {
        try {
            lastRequestAt = System.currentTimeMillis();
            if (!"/mcp".equals(exchange.getRequestURI().getPath())) {
                sendText(exchange, 404, "Not Found");
                return;
            }
            // 旧版 Streamable HTTP 规范要求校验 Origin。DSH 等本地 MCP 客户端不发送该头；
            // 拒绝浏览器来源请求可避免网页跨站访问本地端口（另有 Bearer 令牌防护）。
            if (exchange.getRequestHeaders().getFirst("Origin") != null) {
                lastError = "拒绝带 Origin 头的浏览器请求";
                sendText(exchange, 403, "Forbidden");
                return;
            }
            if (!authorized(exchange.getRequestHeaders().getFirst("Authorization"))) {
                authFailures.incrementAndGet();
                lastError = "未授权请求（Bearer 令牌无效）";
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                sendText(exchange, 401, "Unauthorized");
                return;
            }
            requestCount.incrementAndGet();

            String method = exchange.getRequestMethod() == null
                ? "" : exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            if (!"POST".equals(method)) {
                exchange.getResponseHeaders().set("Allow", "POST");
                sendText(exchange, 405, "Method Not Allowed");
                return;
            }

            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("application/json")) {
                sendText(exchange, 415, "Unsupported Media Type");
                return;
            }

            byte[] body;
            try (InputStream in = exchange.getRequestBody()) {
                body = in.readNBytes(MAX_BODY_BYTES + 1);
            }
            if (body.length > MAX_BODY_BYTES) {
                sendJsonRpcError(exchange, JsonNull.INSTANCE, -32600, "Request too large", 413);
                return;
            }

            JsonElement parsed;
            try {
                parsed = JsonParser.parseString(new String(body, StandardCharsets.UTF_8));
            } catch (JsonParseException e) {
                sendJsonRpcError(exchange, JsonNull.INSTANCE, -32700, "Parse error", 400);
                return;
            }

            if (parsed.isJsonArray()) {
                JsonArray batch = parsed.getAsJsonArray();
                if (batch.isEmpty()) {
                    sendJsonRpcError(exchange, JsonNull.INSTANCE, -32600, "Invalid Request", 400);
                    return;
                }
                JsonArray responses = new JsonArray();
                for (JsonElement element : batch) {
                    JsonObject response = handleMessage(element);
                    if (response != null) responses.add(response);
                }
                if (responses.isEmpty()) sendAccepted(exchange);
                else sendJson(exchange, 200, responses);
            } else if (parsed.isJsonObject()) {
                JsonObject response = handleMessage(parsed);
                if (response == null) sendAccepted(exchange);
                else sendJson(exchange, 200, response);
            } else {
                sendJsonRpcError(exchange, JsonNull.INSTANCE, -32600, "Invalid Request", 400);
            }
        } catch (IOException e) {
            // 客户端主动断开/超时属于正常情况，不应当作服务错误。
            log.debug("Theorem MCP HTTP I/O 异常: {}", e.getMessage());
        } catch (Throwable t) {
            lastError = "内部错误: " + t.getClass().getSimpleName();
            log.error("Theorem MCP HTTP 请求处理失败", t);
            try {
                sendJsonRpcError(exchange, JsonNull.INSTANCE, -32603, "Internal error", 500);
            } catch (Throwable ignored) {
                // 响应已开始或连接已断开，忽略。
            }
        } finally {
            exchange.close();
        }
    }

    private boolean authorized(String header) {
        if (header == null || header.length() < 7) return false;
        if (!header.regionMatches(true, 0, "Bearer ", 0, 7)) return false;
        String supplied = header.substring(7).trim();
        return MessageDigest.isEqual(tokenBytes, supplied.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------- JSON-RPC

    /** 处理一条 JSON-RPC 消息；通知/客户端响应返回 {@code null}（HTTP 202）。 */
    private JsonObject handleMessage(JsonElement element) {
        if (element == null || !element.isJsonObject()) {
            return error(null, -32600, "Invalid Request");
        }
        JsonObject message = element.getAsJsonObject();
        JsonElement version = message.get("jsonrpc");
        if (version == null || !version.isJsonPrimitive()
            || !version.getAsJsonPrimitive().isString() || !"2.0".equals(version.getAsString())) {
            return error(idOf(message), -32600, "Invalid Request");
        }

        JsonElement methodElement = message.get("method");
        if (methodElement == null || !methodElement.isJsonPrimitive()
            || !methodElement.getAsJsonPrimitive().isString()) {
            // 本服务端不向客户端发请求，因此正常流程不会收到响应消息；直接忽略。
            if (message.has("result") || message.has("error")) return null;
            return error(idOf(message), -32600, "Invalid Request");
        }
        String method = methodElement.getAsString();

        JsonObject params = new JsonObject();
        if (message.has("params")) {
            if (!message.get("params").isJsonObject()) {
                return error(idOf(message), -32602, "params must be an object");
            }
            params = message.getAsJsonObject("params");
        }

        JsonElement id = message.get("id");
        boolean notification = id == null || id.isJsonNull();
        if (notification) {
            if ("notifications/cancelled".equals(method)) cancel(params);
            return null;
        }
        if (!id.isJsonPrimitive() || id.getAsJsonPrimitive().isBoolean()) {
            return error(null, -32600, "Invalid Request");
        }

        return switch (method) {
            case "initialize" -> initialize(id, params);
            case "ping" -> success(id, new JsonObject());
            case "tools/list" -> listTools(id);
            case "tools/call" -> callTool(id, params);
            default -> error(id, -32601, "Method not found: " + method);
        };
    }

    private JsonObject initialize(JsonElement id, JsonObject params) {
        String requestedVersion = string(params, "protocolVersion");
        if (params.has("clientInfo") && params.get("clientInfo").isJsonObject()) {
            JsonObject info = params.getAsJsonObject("clientInfo");
            clientName = string(info, "name");
            clientVersion = string(info, "version");
        }

        JsonObject capabilities = new JsonObject();
        capabilities.add("tools", new JsonObject());

        JsonObject serverInfo = new JsonObject();
        serverInfo.addProperty("name", "theorem");
        serverInfo.addProperty("version", serverVersion);

        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion", PROTOCOL_VERSION);
        result.add("capabilities", capabilities);
        result.add("serverInfo", serverInfo);
        if (!instructions.isBlank()) result.addProperty("instructions", instructions);

        log.info("MCP initialize: client='{}' {}，请求协议={}，协商协议={}",
            clientName, clientVersion, requestedVersion, PROTOCOL_VERSION);
        return success(id, result);
    }

    private JsonObject listTools(JsonElement id) {
        JsonArray arr = new JsonArray();
        for (McpTool tool : tools.snapshot()) {
            JsonObject def = new JsonObject();
            def.addProperty("name", tool.name());
            def.addProperty("description", tool.description());
            JsonObject schema = tool.inputSchema();
            def.add("inputSchema", schema == null ? emptySchema() : schema);
            arr.add(def);
        }
        JsonObject result = new JsonObject();
        result.add("tools", arr);
        return success(id, result);
    }

    private JsonObject callTool(JsonElement id, JsonObject params) {
        String name = string(params, "name");
        if (name.isEmpty()) return error(id, -32602, "Missing tool name");
        McpTool tool = tools.find(name);
        if (tool == null) return error(id, -32602, "Unknown tool: " + name);

        JsonObject arguments = new JsonObject();
        if (params.has("arguments")) {
            if (!params.get("arguments").isJsonObject()) {
                return error(id, -32602, "arguments must be an object");
            }
            arguments = params.getAsJsonObject("arguments");
        }

        String key = id.toString();
        CompletableFuture<McpToolResult> future;
        try {
            future = toolExecutor.call(tool, arguments);
        } catch (RejectedExecutionException e) {
            return success(id, McpToolResult.error("主线程调度队列已满或已停止。").toJson());
        } catch (Throwable t) {
            log.warn("提交 MCP 工具 '{}' 失败", name, t);
            return success(id, McpToolResult.error("工具执行失败: " + messageOf(t)).toJson());
        }
        if (future == null) {
            return success(id, McpToolResult.error("工具执行器不可用。").toJson());
        }

        inFlight.put(key, future);
        toolCallCount.incrementAndGet();
        lastToolCall = name;
        lastToolCallAt = System.currentTimeMillis();

        McpToolResult result;
        try {
            result = future.get(toolTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            lastError = "工具调用超时: " + name;
            result = McpToolResult.error("工具调用超时（" + toolTimeoutMs + " ms）。");
        } catch (CancellationException e) {
            result = McpToolResult.error("工具调用已取消。");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            result = McpToolResult.error("请求已中断。");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            String message = messageOf(cause);
            log.warn("MCP 工具 '{}' 执行失败: {}", name, message, cause);
            lastError = "工具执行失败: " + name + " — " + message;
            result = McpToolResult.error("工具执行失败: " + message);
        } finally {
            inFlight.remove(key, future);
        }
        if (result == null) result = McpToolResult.error("工具没有返回结果。");
        return success(id, result.toJson());
    }

    private void cancel(JsonObject params) {
        if (!params.has("requestId")) return;
        String key = params.get("requestId").toString();
        CompletableFuture<McpToolResult> future = inFlight.get(key);
        if (future != null && future.cancel(true)) {
            lastError = "客户端取消了工具调用";
        }
    }

    private static String messageOf(Throwable t) {
        if (t == null) return "unknown";
        String message = t.getMessage();
        return message == null || message.isBlank() ? t.getClass().getSimpleName() : message;
    }

    private static JsonElement idOf(JsonObject message) {
        JsonElement id = message.get("id");
        if (id == null || id.isJsonNull()) return JsonNull.INSTANCE;
        return id.isJsonPrimitive() ? id : JsonNull.INSTANCE;
    }

    private static JsonObject success(JsonElement id, JsonElement result) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", id == null ? JsonNull.INSTANCE : id);
        response.add("result", result);
        return response;
    }

    private static JsonObject error(JsonElement id, int code, String message) {
        JsonObject detail = new JsonObject();
        detail.addProperty("code", code);
        detail.addProperty("message", message);
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", id == null ? JsonNull.INSTANCE : id);
        response.add("error", detail);
        return response;
    }

    private static String string(JsonObject object, String key) {
        if (!object.has(key)) return "";
        JsonElement element = object.get(key);
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) return "";
        return element.getAsString();
    }

    private static JsonObject emptySchema() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", new JsonObject());
        return schema;
    }

    // ------------------------------------------------------------- responses

    private void sendJson(HttpExchange exchange, int status, JsonElement body) throws IOException {
        byte[] bytes = GSON.toJson(body).getBytes(StandardCharsets.UTF_8);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "application/json; charset=utf-8");
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void sendJsonRpcError(HttpExchange exchange, JsonElement id, int code, String message,
                                  int status) throws IOException {
        sendJson(exchange, status, error(id, code, message));
    }

    private void sendAccepted(HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(202, -1);
    }

    private void sendText(HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
