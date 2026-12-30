package com.theorem.tools.nodegraph.ai;

import com.theorem.i18n.I18n;
import com.theorem.tools.nodegraph.RuleGraphModel.RuleGraph;
import com.theorem.ui.ImGuiSafe;
import com.theorem.ui.TheoremWindowScope;
import com.theorem.ui.TheoremWindowState;

import imgui.moulberry92.ImGui;
import imgui.moulberry92.flag.ImGuiCol;
import imgui.moulberry92.flag.ImGuiCond;
import imgui.moulberry92.flag.ImGuiKey;
import imgui.moulberry92.type.ImBoolean;
import imgui.moulberry92.type.ImInt;
import imgui.moulberry92.type.ImString;

/**
 * 节点编辑器的 AI 面板：自然语言 → Agent 自动操作节点图。
 *
 * <p><b>布局</b>（自上而下固定分区，避免"输入框被日志挤走"）：
 * <pre>
 * ┌──────────────────────────────────────────┐
 * │ [Key 状态]              [新对话] [API 设置]│  ← 头部：状态 + 次要操作
 * ├──────────────────────────────────────────┤
 * │ （设置展开时才出现：Key / 地址 / 模型 / 保存）│
 * ├──────────────────────────────────────────┤
 * │                                          │
 * │   对话与工具调用记录（可滚动，占满剩余）      │
 * │                                          │
 * ├──────────────────────────────────────────┤
 * │ [ 输入框                        ] [ 发送 ] │  ← 底部：固定一行
 * └──────────────────────────────────────────┘
 * </pre>
 *
 * <p><b>为什么输入框不按回车发送</b>：ImGui 的 {@code inputText} 在发生"文本提交"时返回 true，
 * 而某些键盘状态下按**空格**也会触发它 —— 用户反馈"一按空格就发送"。
 * 故本面板**完全不依赖返回值提交**，只认「发送」按钮（回车是否发送交给显式判断，
 * 见 {@link #renderInputRow}，且必须同时满足"文本确实变化过"）。
 */
public final class AiPanel {

    /** 与编辑器之间的桥：AI 改图后要通知编辑器做撤销快照/标脏/刷新预览。 */
    public interface UndoBridge {
        /** 改图前拍一张撤销快照（让用户能 Ctrl+Z 撤回 AI 的改动）。 */
        void pushUndo();
        /** 图已被 AI 改动：标脏 + 刷新预览。 */
        void onGraphChanged();
    }

    /** 窗口开合状态（范式）：取代原先并行的 open 布尔 + windowOpen 两个来源。 */
    private static final TheoremWindowState STATE = new TheoremWindowState("ai");
    private static boolean inited;

    private static GraphAgent agent;
    private static RuleGraph graph;
    private static UndoBridge bridge;

    private static final ImString input = new ImString(1024);
    private static final ImString keyBuf = new ImString(256);
    private static final ImString urlBuf = new ImString(256);
    private static boolean showSettings;


    private AiPanel() {}

    public static void setOpen(boolean v) { if (v) STATE.open(); else STATE.close(); }
    public static boolean isOpen() { return STATE.isOpen(); }
    public static void toggle() { setOpen(!STATE.isOpen()); }

    /**
     * 每帧调用（由 {@code NodeEditorWindow.render} 驱动）。
     *
     * @param g 当前图（编辑器持有）
     * @param b 撤销/标脏桥
     */
    public static void render(RuleGraph g, UndoBridge b) {
        graph = g;
        bridge = b;
        if (!inited) {
            inited = true;
            AiConfig.load();
            keyBuf.set(AiConfig.getApiKey());
            urlBuf.set(AiConfig.getBaseUrl());
        }
        if (agent == null) {
            agent = new GraphAgent(g);
            agent.setOnFinished(() -> {
                if (bridge != null && agent.graphChanged()) {
                    bridge.onGraphChanged();
                }
            });
        }
        agent.tick();                 // 推进 agent（工具在主线程执行）

        // 范式入口：开窗淡入 + 主题作用域 + Alpha 配对 + 稳定窗口 ID 全由它负责。
        //
        // ⚠️ 这里原先有**两套并行状态**：`open`（布尔）与 `windowOpen`（ImBoolean），
        // 靠 setOpen() 同时写两处来保持同步，并在 begin 之后又检查一次
        // `if (!windowOpen.get())` 来回写 open —— 三处状态读写必须完全一致才不出错。
        // 现在只有 TheoremWindowState 一个来源，那三次同步与回写全部消失。
        TheoremWindowScope.frame(STATE, I18n.get("graph_editor.ai.title"), 560f, 520f, () -> {
            renderHeader();
            if (showSettings) renderSettings();
            ImGui.separator();
            renderStats();
            renderConversation();
            ImGui.separator();
            renderInputRow();
        });
    }

    // ---------------------------------------------------------------- 头部

    private static void renderHeader() {
        boolean cfg = AiConfig.isConfigured();
        if (cfg) {
            ImGuiSafe.textDisabled(I18n.get("graph_editor.ai.key_set") + ": " + AiConfig.maskedApiKey());
        } else {
            withColor(ImGuiCol.Text, 1f, 0.6f, 0.2f, 1f, () ->
                ImGuiSafe.textWrapped(I18n.get("graph_editor.ai.no_key_short")));
        }
        if (AiConfig.apiKeyFromEnv()) {
            ImGui.sameLine();
            ImGuiSafe.textDisabled("(" + I18n.get("graph_editor.ai.env_short") + ")");
        }

        // 右侧：新对话 + 设置开关（放在头部 → 底部只留"输入 + 发送"，不易误触）
        float btnW = 92f;
        float avail = ImGui.getContentRegionAvailX();
        ImGui.sameLine(Math.max(20f, avail - btnW * 2f - 8f));

        boolean busy = agent.isRunning();
        if (busy) ImGui.beginDisabled();
        if (ImGui.button(I18n.get("graph_editor.ai.reset"), btnW, 0f)) {
            agent.resetConversation();
            input.set("");
        }
        if (busy) ImGui.endDisabled();
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("graph_editor.ai.reset_tip"));

        ImGui.sameLine();
        if (ImGui.button(I18n.get("graph_editor.ai.settings") + (showSettings ? " ▲" : " ▼"), btnW, 0f)) {
            showSettings = !showSettings;
        }
    }

    // ---------------------------------------------------------------- 设置（折叠）

    private static void renderSettings() {
        ImGui.setNextItemWidth(-1f);
        if (ImGui.inputText(I18n.get("graph_editor.ai.api_key"), keyBuf)) {
            AiConfig.setApiKey(keyBuf.get());
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("graph_editor.ai.api_key_tip"));

        ImGui.setNextItemWidth(-1f);
        if (ImGui.inputText(I18n.get("graph_editor.ai.base_url"), urlBuf)) {
            AiConfig.setBaseUrl(urlBuf.get());
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("graph_editor.ai.base_url_tip"));

        String cur = AiConfig.getModel();
        ImGui.setNextItemWidth(200f);
        if (ImGui.beginCombo(I18n.get("graph_editor.ai.model"), cur)) {
            for (String m : new String[]{ "deepseek-flash", "deepseek-v4-pro" }) {
                if (ImGui.selectable(m, m.equals(cur))) AiConfig.setModel(m);
            }
            ImGui.endCombo();
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("graph_editor.ai.save"), 100f, 0f)) {
            if (AiConfig.save()) {
                agent.configure(AiConfig.effectiveApiKey(), AiConfig.getBaseUrl(), AiConfig.getModel());
                agent.setRoundLimit(AiConfig.getMaxRounds());
                ImGuiSafe.text(I18n.get("graph_editor.ai.saved"));
            } else {
                withColor(ImGuiCol.Text, 1f, 0.4f, 0.4f, 1f, () ->
                    ImGuiSafe.text(I18n.get("graph_editor.ai.save_failed")));
            }
        }
        if (ImGui.isItemHovered()) {
            ImGuiSafe.setTooltip(I18n.get("graph_editor.ai.save_path", AiConfig.configPathForDisplay()));
        }

        // 轮数上限：0 = 不限制（默认）。放在最后一行，避免打扰主要配置。
        ImInt rl = new ImInt(AiConfig.getMaxRounds());
        ImGui.setNextItemWidth(120f);
        if (ImGui.inputInt(I18n.get("graph_editor.ai.max_rounds"), rl)) {
            AiConfig.setMaxRounds(rl.get());
            agent.setRoundLimit(AiConfig.getMaxRounds());
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("graph_editor.ai.max_rounds_tip"));
        ImGui.sameLine();
        ImGuiSafe.textDisabled(I18n.get("graph_editor.ai.max_rounds_hint"));
    }

    // ---------------------------------------------------------------- 统计行

    /**
     * 统计行：轮次 / 步数 / token / 缓存命中率 / 生成速度。
     *
     * <p>口径说明（避免误读）：
     * <ul>
     *   <li><b>轮</b>= 一次任务内的模型往返次数（**默认不设上限**，由用户随时点「停止」）；
     *       <b>步</b>= 累计工具调用数。</li>
     *   <li><b>token</b> 显示「输入 / 输出」，是各轮之和；<b>不是</b>当前上下文长度。</li>
     *   <li><b>缓存命中率</b> = 命中 / (命中 + 未命中)。系统提示词里那份约 7KB 的节点库是稳定前缀，
     *       命中率高说明这部分被复用、花费更低。</li>
     *   <li><b>tok/s</b> 用"提交到结束"的整体耗时算，含工具执行与网络往返 —— 是用户感知的速度，
     *       不是纯解码速度。首字延迟单独显示（首包多久开始冒字）。</li>
     * </ul>
     */
    private static void renderStats() {
        GraphAgent.Stats s = agent.stats();
        StringBuilder sb = new StringBuilder();
        sb.append(I18n.get("graph_editor.ai.stats.round")).append(' ').append(s.round);
        if (s.hasRoundLimit()) sb.append('/').append(s.maxRounds);   // 不设上限时不显示 "/N"
        if (s.steps > 0) {
            sb.append("  ·  ").append(I18n.get("graph_editor.ai.stats.steps")).append(' ').append(s.steps);
        }
        if (s.promptTokens > 0 || s.completionTokens > 0) {
            sb.append("  ·  ").append(fmtTokens(s.promptTokens)).append(" / ").append(fmtTokens(s.completionTokens))
              .append(' ').append(I18n.get("graph_editor.ai.stats.tokens"));
        }
        double speed = s.tokensPerSecond();
        if (speed >= 0) {
            sb.append("  ·  ").append(String.format("%.1f", speed)).append(' ')
              .append(I18n.get("graph_editor.ai.stats.tps"));
        }
        if (s.firstTokenMs >= 0) {
            sb.append("  ·  ").append(I18n.get("graph_editor.ai.stats.first")).append(' ')
              .append(fmtMillis(s.firstTokenMs));
        }
        if (s.genMillis > 0 && !agent.isRunning()) {
            sb.append("  ·  ").append(fmtMillis(s.genMillis));
        }
        ImGuiSafe.textDisabled(sb.toString());

        // 缓存命中率单独一行：省钱的关键指标，命中高时用绿色标出来
        double rate = s.cacheHitRate();
        if (rate >= 0) {
            String line = I18n.get("graph_editor.ai.stats.cache") + " "
                + String.format("%.0f%%", rate * 100.0)
                + "  (" + fmtTokens(s.cacheHitTokens) + " / "
                + fmtTokens(s.cacheHitTokens + s.cacheMissTokens) + ")";
            if (rate >= 0.5) {
                withColor(ImGuiCol.Text, 0.55f, 0.85f, 0.55f, 1f, () -> ImGuiSafe.textDisabled(line));
            } else {
                ImGuiSafe.textDisabled(line);
            }
        }
    }

    /** token 数短格式：1234 → 1.2k（指标行要一行放得下）。 */
    private static String fmtTokens(long n) {
        if (n < 1000) return Long.toString(n);
        if (n < 1_000_000) return String.format("%.1fk", n / 1000.0);
        return String.format("%.1fM", n / 1_000_000.0);
    }

    /** 毫秒短格式：<1s 显示 ms，否则秒。 */
    private static String fmtMillis(long ms) {
        if (ms < 1000) return ms + "ms";
        return String.format("%.1fs", ms / 1000.0);
    }

    // ---------------------------------------------------------------- 对话区（占满剩余高度）

    private static void renderConversation() {
        // 预留出底部输入行的高度，剩余全部给对话区 —— 这样长对话不会被挤没
        float reserve = ImGui.getFrameHeightWithSpacing() + ImGui.getTextLineHeight() + 12f;
        float h = Math.max(120f, ImGui.getContentRegionAvailY() - reserve);
        if (ImGui.beginChild("##aiConv", 0f, h, true)) {
            var log = agent.log();
            if (log.isEmpty()) {
                ImGuiSafe.textDisabled(I18n.get("graph_editor.ai.hint"));
            }
            ImGui.pushTextWrapPos(ImGui.getContentRegionAvailX());
            for (GraphAgent.LogEntry e : log) {
                switch (e.kind) {
                    case "user" -> withColor(ImGuiCol.Text, 0.55f, 0.8f, 1f, 1f, () ->
                        ImGuiSafe.textWrapped("▶ " + e.text));
                    case "assistant" -> ImGuiSafe.textWrapped("AI: " + e.text);
                    case "tool" -> withColor(ImGuiCol.Text, 0.72f, 0.72f, 0.72f, 1f, () ->
                        ImGuiSafe.textWrapped("   · " + e.text));
                    case "error" -> withColor(ImGuiCol.Text, 1f, 0.45f, 0.45f, 1f, () ->
                        ImGuiSafe.textWrapped("✗ " + e.text));
                    default -> withColor(ImGuiCol.Text, 0.6f, 0.9f, 0.6f, 1f, () ->
                        ImGuiSafe.textWrapped("· " + e.text));
                }
            }
            // 流式内容：边收边显示
            String live = agent.streamingText();
            if (!live.isEmpty()) {
                withColor(ImGuiCol.Text, 0.85f, 0.85f, 0.85f, 1f, () ->
                    ImGuiSafe.textWrapped("AI: " + live + " ▌"));
            }
            if (agent.isRunning()) {
                String st = agent.isStreamingActive()
                    ? I18n.get("graph_editor.ai.generating")
                    : agent.status();
                withColor(ImGuiCol.Text, 1f, 0.8f, 0.3f, 1f, () ->
                    ImGuiSafe.textWrapped("… " + st));
            }
            ImGui.popTextWrapPos();
            // 有新内容时自动滚到底部（否则长输出要手动拖）
            if (ImGui.getScrollMaxY() > 0f
                && ImGui.getScrollY() >= ImGui.getScrollMaxY() - ImGui.getTextLineHeightWithSpacing() * 2f) {
                ImGui.setScrollHereY(1f);
            }
        }
        ImGui.endChild();
    }

    // ---------------------------------------------------------------- 底部输入行（固定一行）

    private static void renderInputRow() {
        boolean busy = agent.isRunning();
        float sendW = 92f;
        float spacing = 8f;   // 与 ImGui 默认 ItemSpacing.x 一致；仅用于算输入框宽度

        if (busy) ImGui.beginDisabled();
        ImGui.setNextItemWidth(Math.max(120f, ImGui.getContentRegionAvailX() - sendW - spacing));
        // 注意：**不**使用返回值作为提交信号 —— 见类注释（空格会误触发）
        ImGui.inputText("##aiInput", input);
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("graph_editor.ai.input_tip"));
        // 回车提交：必须"输入框刚结束编辑"且"此刻回车被按下"两个条件同时成立。
        // 空格键不满足后者，因此不会被误当成发送。
        boolean enterPressed = !busy && ImGui.isItemDeactivatedAfterEdit()
            && ImGui.isKeyPressed(ImGuiKey.Enter, false);
        if (busy) ImGui.endDisabled();

        ImGui.sameLine();
        // 运行中 → 「停止」；空闲 → 「发送」。
        // 因为轮数默认不设上限，用户必须能随时刹车，否则模型绕圈会一直烧 token。
        if (busy) {
            if (ImGui.button(I18n.get("graph_editor.ai.stop"),
                             I18n.get("graph_editor.ai.stop").length() > 2 ? sendW + 16f : sendW, 0f)) {
                agent.cancel();
            }
            if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("graph_editor.ai.stop_tip"));
        } else {
            boolean sendClicked = ImGui.button(I18n.get("graph_editor.ai.send"), sendW, 0f);
            if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("graph_editor.ai.send_tip"));
            if (sendClicked || enterPressed) doSubmit();
        }
    }

    private static void doSubmit() {
        String text = input.get();
        if (text == null || text.isBlank()) return;
        // 用界面上正在编辑的 key 覆盖（允许未保存就试用）
        AiConfig.applyTo(agent, keyBuf.get(), urlBuf.get(), AiConfig.getModel());
        if (agent.submit(text)) {
            input.set("");
        }
    }

    // ---------------------------------------------------------------- 小工具

    /** 推入一个文本颜色后执行，结束恢复（ImGui 的文本色不是参数，只能压栈）。 */
    private static void withColor(int idx, float r, float g, float b, float a, Runnable body) {
        ImGui.pushStyleColor(idx, r, g, b, a);
        try {
            body.run();
        } finally {
            ImGui.popStyleColor();
        }
    }
}
