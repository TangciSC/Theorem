package com.morescript.tools.nodegraph.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleGraph;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 节点图 AI Agent：自然语言 → 多轮工具调用 → 修改图。
 *
 * <p><b>为什么是"轮询驱动"而不是"后台线程跑完"</b>：
 * 图数据（{@link RuleGraph}）被编辑器与预览在读，修改必须在**客户端主线程**做。
 * 若让后台线程自己跑完整个 agent 循环，就要跨线程加锁或回投主线程，
 * 复杂度与出错面都大。这里改成：网络在后台、**每一步推进都在主线程**（由 UI 每帧调用
 * {@link #tick()}），既保证线程安全，也让 UI 能实时显示进度。
 *
 * <p><b>循环协议</b>（依 DeepSeek 官方 Tool Calls 示例）：
 * <pre>
 * 请求(messages + tools)
 *   → 回话含 tool_calls → 逐个执行工具 → 追加 assistant 消息 + 每条 tool 结果消息 → 再请求
 *   → 回话只有文本 → 结束，把文本作为最终答复
 * </pre>
 */
public final class GraphAgent {

    /** 单次任务允许的最大轮数（防模型陷入无限工具调用）。 */
    /**
     * 不设轮数上限。
     *
     * <p>原先硬编码 12 轮，复杂图（多层遮罩 + 配色 + 细节）经常不够用，被截断后
     * 用户还得手动"接着改"。现在**不限制轮数**，改由用户自己随时停止 —— 见 {@link #cancel()}。
     * 之所以必须配停止：不设上限意味着模型一旦绕圈就会持续消耗 token，
     * 需要一个由人掌握的刹车，而不是让代码替用户猜"多少轮算够"。
     */
    public static final int NO_ROUND_LIMIT = 0;

    /**
     * 内部兜底阈值：连续这么多轮**一次成功操作都没有**才强制停。
     *
     * <p>为什么不用"连续多少轮没有工具调用"：模型不调工具时本来就会走 {@code finish(null)} 正常收尾，
     * 那种情况根本到不了阈值。真正危险的是**反复失败**（端口连错、类型不兼容、参数被拒），
     * 模型在同一个坑里来回试、每轮都在烧 token 却毫无进展 —— 那才是最该自动刹车的场景。
     */
    private static final int STALL_ROUNDS_LIMIT = 25;

    private final RuleGraph graph;
    private final List<JsonObject> messages = new ArrayList<>();

    /** 工具定义（构造时快照，避免每轮重建）。 */
    private final JsonArray tools = GraphTools.definitions();

    private CompletableFuture<DeepSeekClient.Reply> pending;
    private DeepSeekClient.Request requestTemplate;
    private String apiKey = "";
    private String baseUrl = DeepSeekClient.DEFAULT_BASE_URL;
    private String model = DeepSeekClient.DEFAULT_MODEL;

    private int round;
    private String status = "";
    private boolean running;
    private boolean graphChanged;

    /** 对话与工具调用记录（给 UI 展示）。 */
    public static final class LogEntry {
        public final String kind;      // user / assistant / tool / error / info
        public final String text;
        public LogEntry(String kind, String text) { this.kind = kind; this.text = text; }
    }
    private final List<LogEntry> log = new ArrayList<>();

    /** 完成后回调（在主线程调用）；用于编辑器刷新预览/标脏。 */
    private Runnable onFinished;

    // ---- 流式：网络线程写、主线程读；UI 只碰 streaming，避免跨线程动 ImGui ----

    /** 网络线程写入的增量缓冲（每轮开始时重置）。 */
    private final StringBuilder streamBuf = new StringBuilder();
    /** 主线程已同步到的长度。 */
    private int streamShown;
    /** 当前正在生成的文本（主线程可见，供 UI 边收边显示）。 */
    private final StringBuilder streaming = new StringBuilder();
    /** 本轮是否已进入过流式（决定 UI 是否显示"正在生成"）。 */
    private boolean streamingActive;

    // ---- 运行统计（供面板显示：轮/步/token/缓存命中/速度）----

    private int steps;                 // 累计工具调用数（每次工具调用 = 一步）
    private long sumPromptTokens;      // 累计输入 token（各轮之和）
    private long sumCompletionTokens;  // 累计输出 token
    private long sumCacheHitTokens;    // 累计缓存命中 token
    private long sumCacheMissTokens;   // 累计缓存未命中 token
    /** 本次任务首字延迟（首个增量到达耗时，毫秒；无流式内容时为 -1）。 */
    private long firstTokenMs = -1;
    /** 本次任务生成耗时（从提交到结束，毫秒）—— 分母用于算 token/s。 */
    private long genMillis;
    private long startedAtMs, firstDeltaAtMs;
    /** 连续"一次成功操作都没有"的轮数（防死循环的保险丝，见 STALL_ROUNDS_LIMIT）。 */
    private int stallRounds;
    /** 用户是否请求停止（由 {@link #cancel()} 置位）。 */
    private boolean cancelRequested;
    /** 用户设定的轮数上限；{@link #NO_ROUND_LIMIT}（=0）= 不限制。 */
    private int roundLimit = NO_ROUND_LIMIT;

    /** 设置轮数上限（0 = 不限制）。 */
    public void setRoundLimit(int n) { roundLimit = Math.max(0, n); }
    public int roundLimit() { return roundLimit; }

    /** 取消信号：用于在工具循环中途立刻中断（不是错误，不写进错误日志）。 */
    private static final class Cancelled extends RuntimeException {
        Cancelled() { super("cancelled", null, false, false); }
    }

    /** 一次任务的运行统计快照（UI 只读，字段不可变）。 */
    public static final class Stats {
        public final int round, steps;
        /** 轮数上限；{@link #NO_ROUND_LIMIT} 表示不限制。 */
        public final int maxRounds;
        public final long promptTokens, completionTokens, cacheHitTokens, cacheMissTokens;
        public final long genMillis, firstTokenMs;
        Stats(int round, int steps, int maxRounds, long p, long c, long hit, long miss,
              long genMillis, long firstTokenMs) {
            this.round = round; this.steps = steps; this.maxRounds = maxRounds;
            this.promptTokens = p; this.completionTokens = c;
            this.cacheHitTokens = hit; this.cacheMissTokens = miss;
            this.genMillis = genMillis; this.firstTokenMs = firstTokenMs;
        }
        /** 是否设了轮数上限（false = 不限制，UI 不显示 "/N"）。 */
        public boolean hasRoundLimit() { return maxRounds > 0; }
        /**
         * 缓存命中率（0..1）；**没有缓存数据时返回 -1**（UI 显示"无数据"）。
         *
         * <p>这里刻意不用 {@code promptTokens} 兜底：把"接口没返回缓存字段"折算成 0% 命中
         * 会让人以为缓存完全失效，是**误导性**的统计。宁可什么都不显示。
         */
        public double cacheHitRate() {
            long total = cacheHitTokens + cacheMissTokens;
            if (total <= 0) return -1;
            return cacheHitTokens / (double) total;
        }
        /** 生成速度（token/s）；耗时过短或没有输出 token 时返回 -1。 */
        public double tokensPerSecond() {
            if (genMillis < 200 || completionTokens <= 0) return -1;
            return completionTokens * 1000.0 / genMillis;
        }
        public long totalTokens() { return promptTokens + completionTokens; }
    }

    public Stats stats() {
        return new Stats(round, steps, roundLimit, sumPromptTokens, sumCompletionTokens,
            sumCacheHitTokens, sumCacheMissTokens, genMillis, firstTokenMs);
    }

    /**
     * 请求停止当前任务（由 UI 的「停止」按钮调用）。
     *
     * <p>停止是**协作式**的，分两种情况：
     * <ul>
     *   <li>正在等网络 → 取消 {@code CompletableFuture}，本轮立即作废；</li>
     *   <li>正在执行工具（轮次之间）→ 置位标记，工具循环下一轮开头抛出 {@link Cancelled} 中断。</li>
     * </ul>
     * 已经执行完的工具**不会回滚** —— 用户看到图改到哪就是哪，可用 Ctrl+Z 自行撤回。
     */
    public void cancel() {
        if (!running) return;
        cancelRequested = true;
        addLog("info", "已请求停止");
        CompletableFuture<DeepSeekClient.Reply> f = pending;
        if (f != null) {
            f.cancel(true);          // 正在等网络：直接作废这一轮
        }
        // 若 pending 为 null，说明此刻在工具循环里，由循环开头的检查中断
    }

    /** 供 UI 判断是否显示「停止」按钮。 */
    public boolean isCancelling() { return cancelRequested; }

    /** 清空统计（新对话时调用）。 */
    public void resetStats() {
        steps = 0;
        sumPromptTokens = sumCompletionTokens = 0;
        sumCacheHitTokens = sumCacheMissTokens = 0;
        firstTokenMs = -1;
        genMillis = 0;
        startedAtMs = firstDeltaAtMs = 0;
    }

    public GraphAgent(RuleGraph graph) {
        this.graph = graph;
    }

    // ---------------------------------------------------------------- 配置

    public void configure(String apiKey, String baseUrl, String model) {
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.baseUrl = (baseUrl == null || baseUrl.isBlank()) ? DeepSeekClient.DEFAULT_BASE_URL : baseUrl.trim();
        this.model = (model == null || model.isBlank()) ? DeepSeekClient.DEFAULT_MODEL : model.trim();
    }

    public void setOnFinished(Runnable r) { this.onFinished = r; }

    public boolean isRunning() { return running; }
    public boolean hasPending() { return pending != null && !pending.isDone(); }
    public String status() { return status; }
    public int round() { return round; }
    /** 本次任务是否改过图（供编辑器决定是否标脏/刷新预览）。 */
    public boolean graphChanged() { return graphChanged; }
    public List<LogEntry> log() { return log; }

    /**
     * 当前正在流式生成的文本（主线程安全读取）。
     *
     * <p>UI 用它做"边收边显示"；为空表示当前没有正在生成的内容。
     */
    public String streamingText() {
        return streaming.length() == 0 ? "" : streaming.toString();
    }

    /** 本轮是否已经收到过流式内容（UI 据此决定显示"正在生成"还是"等待响应"）。 */
    public boolean isStreamingActive() { return streamingActive; }

    /** 主线程：把网络线程累积的增量同步进展示缓冲。 */
    private void flushStream() {
        int n = streamBuf.length();
        if (n <= streamShown) return;
        // 网络线程只 append，不会改写已有前缀，故按下标取增量是安全的
        String delta = streamBuf.substring(streamShown, n);
        streamShown = n;
        streaming.append(delta);
        streamingActive = true;
        if (firstDeltaAtMs == 0) firstDeltaAtMs = System.currentTimeMillis();   // 首字延迟
    }

    /**
     * 清掉流式缓冲（只清展示层，不写记录）。
     *
     * <p>记录由 {@code tick()} 统一写：那里能同时看到"流式累积"与"最终 reply.content"，
     * 两边都写会重复一条 assistant 记录。
     */
    private void endStream() {
        streaming.setLength(0);
        streamShown = 0;
        streamingActive = false;
    }

    public void clearLog() { log.clear(); }

    // ---------------------------------------------------------------- 启动

    /**
     * 提交一个自然语言需求。已有对话会保留（支持"再改一下…"这类追问）。
     *
     * @return false = 未启动（缺 key 或正在运行）
     */
    public boolean submit(String userText) {
        if (running) {
            addLog("error", "上一条还在处理中，请稍候");
            return false;
        }
        if (userText == null || userText.isBlank()) return false;
        if (apiKey == null || apiKey.isBlank()) {
            addLog("error", "未配置 API Key：请先在「AI 设置」里填写 DeepSeek API Key");
            return false;
        }

        if (messages.isEmpty()) {
            // 首次：给系统提示（含节点库清单）
            messages.add(DeepSeekClient.msg("system", NodeSchemaExporter.buildSystemPrompt(true)));
        }
        messages.add(DeepSeekClient.msg("user", userText.trim()));
        addLog("user", userText.trim());

        round = 0;
        graphChanged = false;
        running = true;
        // 统计：每次提交都是新一轮任务，累计量与计时都从零开始
        resetStats();
        startedAtMs = System.currentTimeMillis();
        firstDeltaAtMs = 0;
        stallRounds = 0;
        cancelRequested = false;
        sendRequest();
        return true;
    }

    /** 清空对话（保留系统提示在下次提交时重建）。 */
    public void resetConversation() {
        if (running) return;
        messages.clear();
        log.clear();
        status = "";
    }

    private void sendRequest() {
        DeepSeekClient.Request req = new DeepSeekClient.Request();
        req.apiKey = apiKey;
        req.baseUrl = baseUrl;
        req.model = model;
        req.tools = tools;
        req.messages = new ArrayList<>(messages);   // 快照，避免后台线程读到后续修改
        requestTemplate = req;
        status = "请求模型中…（第 " + (round + 1) + " 轮）";

        // 新一轮：先清掉上一轮的流式展示缓冲，再开始接收增量
        flushStream();          // 把还没同步的增量补进展示（正常应为空）
        endStream();            // 该轮的完整回复已在 handleReply 里入记录
        streamBuf.setLength(0);
        streamShown = 0;
        streamingActive = false;
        streaming.setLength(0);

        pending = DeepSeekClient.chatStream(req, new DeepSeekClient.StreamHandler() {
            @Override public void onTextDelta(String delta) { appendStream(delta); }
            @Override public void onReasoningDelta(String delta) { /* 思考模式默认关闭；如需展示在此接入 */ }
            @Override public void onToolCall(DeepSeekClient.ToolCall call) { /* 由 handleReply 统一执行 */ }
        });
    }

    /** 网络线程调用：只做 StringBuilder.append（线程安全），不碰任何 UI/图状态。 */
    private void appendStream(String delta) {
        if (delta == null || delta.isEmpty()) return;
        synchronized (streamBuf) {
            streamBuf.append(delta);
        }
    }

    // ---------------------------------------------------------------- 每帧推进（主线程）

    /**
     * 由 UI 每帧调用。推进 agent 状态机；所有图操作都在本调用栈（主线程）内执行。
     */
    public void tick() {
        if (!running) return;
        // 1) 先把网络线程累积的增量同步进展示缓冲（UI 因此能"边收边显示"）
        flushStream();

        CompletableFuture<DeepSeekClient.Reply> f = pending;
        if (f == null) { finish("内部状态异常：没有进行中的请求"); return; }
        if (!f.isDone()) return;                     // 还在等网络

        // 2) 全程兜底：解析出的 Reply 里任何字段比预期"野"（例如 delta 为 null）
        //    都不允许把异常抛到 UI 循环外 —— 那会让 running 永远为 true，
        //    之后每次提交都被拒成"上一条还在处理中，请稍候"。
        boolean handled = false;
        try {
        pending = null;
        DeepSeekClient.Reply reply;
        try {
            reply = f.getNow(null);
        } catch (Throwable t) {
            endStream();
            finish("请求失败: " + t);
            return;
        }
        if (reply == null) {
            endStream();
            finish("请求失败：无响应");
            return;
        }
        if (!reply.ok()) {
            // 失败时把已收到的部分流式内容也留在记录里，便于用户看到"到哪一步断的"
            endStream();
            addLog("error", reply.error);
            finish(reply.error);
            return;
        }

        // 2) 流式已累积的文本优先（它就是模型这次的正文）
        flushStream();
        String streamedText = streamingText().trim();
        endStream();                                  // 清缓冲（下面统一入记录）

        // 2.5) 统计：本轮的 token 用量累加（流式/非流式同源，不会重复计）
        sumPromptTokens += reply.promptTokens;
        sumCompletionTokens += reply.completionTokens;
        sumCacheHitTokens += reply.cacheHitTokens;
        sumCacheMissTokens += reply.cacheMissTokens;

        // 3) 统一写一条 assistant 记录（流式优先，回退到 reply.content）
        String finalText = streamedText.isEmpty()
            ? (reply.content == null ? "" : reply.content.trim())
            : streamedText;
        if (!finalText.isEmpty()) addLog("assistant", finalText);

        // 4) assistant 消息回填历史：优先用流式原文，保证与模型所见一致
        if (!streamedText.isEmpty()) reply.content = streamedText;
        messages.add(DeepSeekClient.assistantMsg(reply));

        if (!reply.hasToolCalls()) {
            // 没有工具调用 = 模型认为做完了（正文已由 endStream 记入对话）
            finish(null);
            return;
        }

        // 4) 逐个执行工具（主线程），把每条结果作为 tool 消息追加回去
        boolean anyProgress = false;                  // 本轮是否至少有一次成功操作
        for (DeepSeekClient.ToolCall tc : reply.toolCalls) {
            if (cancelRequested) throw new Cancelled();
            steps++;                                  // 一次工具调用 = 一步
            String result = GraphTools.execute(graph, tc.name, tc.arguments);
            addLog("tool", describeCall(tc) + " → " + summarize(result));
            if (looksLikeMutation(tc.name) && isOk(result)) graphChanged = true;
            if (isOk(result)) anyProgress = true;
            messages.add(DeepSeekClient.toolMsg(tc.id, result));

            // 预览图：图片**不能**放在 tool 消息里（协议限制：图片仅允许出现在 user 消息），
            // 所以另起一条 user 消息。图像只随本轮发出，不进入后续请求 ——
            // 否则几十 KB 的 base64 会长期占用上下文并被重复计费。
            for (GraphTools.AttachedImage img : GraphTools.drainPendingImages()) {
                messages.add(DeepSeekClient.imageMsg(
                    "[节点预览] " + img.nodeLabel + " 的输出预览图如下，请据此判断效果",
                    img.png, img.detail));
                addLog("info", "已附上节点 " + img.nodeLabel + " 的预览图（"
                    + Math.max(1, img.png.length / 1024) + " KB，" + img.detail + " 档）");
            }
        }

        round++;
        // 轮数：默认不设上限（用户可随时点「停止」）。下面只是防死循环的保险丝 ——
        // 连续多轮一次成功操作都没有，说明模型卡在某个错误里反复试，继续下去纯烧 token。
        stallRounds = anyProgress ? 0 : stallRounds + 1;
        if (stallRounds >= STALL_ROUNDS_LIMIT) {
            finish("连续 " + STALL_ROUNDS_LIMIT + " 轮没有任何操作成功，已自动停止（可能是端口/类型一直连错）。"
                + "可以补充说明后继续。");
            return;
        }
        if (roundLimit > 0 && round >= roundLimit) {
            finish("已达设定轮数上限（" + roundLimit + "），先停在这里。可以在设置里调高或改为不限。");
            return;
        }
        sendRequest();
        handled = true;
        } catch (Cancelled c) {
            // 用户主动停止：不是错误，不写错误记录（cancel() 已写过"已请求停止"）
            endStream();
            finish(null);
        } catch (Throwable t) {
            addLog("error", "处理响应时出错: " + t);
            endStream();
            finish("处理响应时出错: " + t);
        } finally {
            if (!handled && running) {
                endStream();
                finish(null);
            }
        }
    }

    private void finish(String errorText) {
        running = false;
        cancelRequested = false;
        status = errorText == null ? "" : errorText;
        // 结算计时：token/s 的分母是"从提交到结束"的整体耗时（含工具执行与网络往返），
        // 这正是用户感知的速度；首字延迟单独给（首包多久开始出现）。
        if (startedAtMs > 0) genMillis = System.currentTimeMillis() - startedAtMs;
        firstTokenMs = firstDeltaAtMs > 0 ? firstDeltaAtMs - startedAtMs : -1;
        if (graphChanged) {
            addLog("info", "图已修改");
        }
        Runnable cb = onFinished;
        if (cb != null) {
            try { cb.run(); } catch (Throwable ignored) {}
        }
    }

    private void addLog(String kind, String text) {
        log.add(new LogEntry(kind, text == null ? "" : text));
        // 日志有界，避免长会话占用过多内存
        while (log.size() > 200) log.remove(0);
    }

    private static String describeCall(DeepSeekClient.ToolCall tc) {
        StringBuilder sb = new StringBuilder(tc.name == null ? "?" : tc.name);
        if (tc.arguments != null && tc.arguments.size() > 0) {
            sb.append('(');
            boolean first = true;
            for (String k : tc.arguments.keySet()) {
                if (!first) sb.append(", ");
                first = false;
                sb.append(k).append('=');
                String v = String.valueOf(tc.arguments.get(k));
                sb.append(v.length() > 60 ? v.substring(0, 60) + "…" : v);
            }
            sb.append(')');
        }
        return sb.toString();
    }

    /** 从工具结果里摘一句摘要（成功取 summary，失败取 error）。 */
    private static String summarize(String resultJson) {
        try {
            JsonObject o = com.google.gson.JsonParser.parseString(resultJson).getAsJsonObject();
            if (o.has("error")) return "✗ " + o.get("error").getAsString();
            if (o.has("summary")) return "✓ " + o.get("summary").getAsString();
            if (o.has("warning")) return "△ " + o.get("warning").getAsString();
            return "✓";
        } catch (Throwable t) {
            return resultJson == null ? "" : (resultJson.length() > 80 ? resultJson.substring(0, 80) + "…" : resultJson);
        }
    }

    private static boolean isOk(String resultJson) {
        try {
            JsonObject o = com.google.gson.JsonParser.parseString(resultJson).getAsJsonObject();
            return !o.has("error") && (!o.has("ok") || o.get("ok").getAsBoolean());
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean looksLikeMutation(String tool) {
        return switch (tool == null ? "" : tool) {
            case "add_node", "remove_node", "connect", "disconnect", "set_props",
                 "clear_graph", "auto_layout" -> true;
            default -> false;
        };
    }
}
