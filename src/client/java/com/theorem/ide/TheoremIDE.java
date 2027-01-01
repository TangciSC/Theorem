package com.theorem.ide;

import com.theorem.exec.ScriptEngine;
import com.theorem.ui.ImGuiSafe;
import com.theorem.ui.TheoremAnim;
import com.theorem.ui.TheoremTheme;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.flag.ImGuiCol;
import imgui.moulberry92.flag.ImGuiCond;
import imgui.moulberry92.flag.ImGuiKey;
import imgui.moulberry92.flag.ImGuiTabBarFlags;
import imgui.moulberry92.flag.ImGuiTabItemFlags;
import imgui.moulberry92.flag.ImGuiWindowFlags;
import imgui.moulberry92.type.ImBoolean;

import com.theorem.ide.ImportManager.ImportEntry;
import com.theorem.i18n.I18n;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

public class TheoremIDE {

    private static final ImBoolean open = new ImBoolean(false);
    private static boolean firstOpen = true;

    // ---- 多标签 ----
    private static final List<ScriptEditor> openTabs = new ArrayList<>();
    private static final List<Path> openTabFiles = new ArrayList<>();
    private static int activeTabIdx = -1;
    private static int pendingCloseTab = -1;
    private static boolean showCloseConfirm;
    // TabBar 内部选中同步(activeTabIdx 变化时 SetSelected 一次)
    private static int lastTabbarSync = -2;

    // ---- 输出 ----
    private static final List<String> outputMessages = new ArrayList<>();
    private static final List<Long> outputTimes = new ArrayList<>();
    private static final List<Integer> outputLines = new ArrayList<>();
    private static long lastAutoSaveTime = System.currentTimeMillis();

    // ---- 布局状态 ----
    private static boolean outputCollapsed;
    private static int renderedOutputCount;
    private static final SimpleDateFormat TS_FMT = new SimpleDateFormat("HH:mm:ss");

    // ---- 实时语法检查 ----
    private static final long LINT_DELAY_MS = 500;
    private static long lastLintEditTime;
    private static boolean lintPending;
    private static int lintTab = -1;
    private static String lintContent = "";

    public static void open() {
        open.set(true);
        if (firstOpen) {
            ScriptFileBrowser.init();
            restoreSession();
            firstOpen = false;
        }
        ScriptFileBrowser.refresh();
    }

    public static void close() {
        saveSession();
        open.set(false);
        LuaCompletion.onIdeClosed();
    }

    public static boolean isOpen() {
        return open.get();
    }

    static ScriptEditor activeEditor() {
        return (activeTabIdx >= 0 && activeTabIdx < openTabs.size()) ? openTabs.get(activeTabIdx) : null;
    }

    public static Path getCurrentFile() {
        return (activeTabIdx >= 0 && activeTabIdx < openTabFiles.size()) ? openTabFiles.get(activeTabIdx) : null;
    }

    public static String getCurrentScriptContent() {
        var e = activeEditor();
        return e == null ? "" : e.getContent();
    }

    public static void openFile(Path file) {
        Path abs = file.toAbsolutePath();
        // Windows 路径大小写不敏感:同名不同大小写视为同一文件
        String absKey = abs.toString();
        for (int i = 0; i < openTabFiles.size(); i++) {
            if (openTabFiles.get(i).toAbsolutePath().toString().equalsIgnoreCase(absKey)) {
                activeTabIdx = i;
                return;
            }
        }
        try {
            String content = Files.readString(file);
            ScriptEditor ed = new ScriptEditor();
            ed.setContent(content);
            openTabs.add(ed);
            openTabFiles.add(file);
            activeTabIdx = openTabs.size() - 1;
            analyzeImports(content);
            addOutput(I18n.get("ide.opened", file.getFileName()));
        } catch (IOException e) {
            addOutput(I18n.get("ide.open_failed", e.getMessage()));
        }
    }

    /** 关闭标签：dirty 时弹确认，否则直接关闭。 */
    public static void closeTab(int idx) {
        if (idx < 0 || idx >= openTabs.size()) return;
        if (openTabs.get(idx).isDirty()) {
            pendingCloseTab = idx;
            showCloseConfirm = true;
            return;
        }
        removeTab(idx);
    }

    private static void removeTab(int idx) {
        openTabs.remove(idx);
        openTabFiles.remove(idx);
        if (openTabs.isEmpty()) {
            activeTabIdx = -1;
        } else if (activeTabIdx > idx) {
            activeTabIdx--;
        } else if (activeTabIdx == idx) {
            if (activeTabIdx >= openTabs.size()) activeTabIdx = openTabs.size() - 1;
        }
    }

    public static void saveFile() {
        var e = activeEditor();
        Path f = getCurrentFile();
        if (e == null || f == null) return;
        try {
            Files.writeString(f, e.getContent());
            e.markClean();
            addOutput(I18n.get("ide.saved", f.getFileName()));
        } catch (IOException ex) {
            addOutput(I18n.get("ide.save_failed", ex.getMessage()));
        }
    }

    public static void saveAllFiles() {
        List<String> savedNames = new ArrayList<>();
        for (int i = 0; i < openTabs.size(); i++) {
            var e = openTabs.get(i);
            if (!e.isDirty()) continue;
            try {
                Files.writeString(openTabFiles.get(i), e.getContent());
                e.markClean();
                savedNames.add(openTabFiles.get(i).getFileName().toString());
            } catch (IOException ex) {
                addOutput(I18n.get("ide.save_failed", ex.getMessage()));
            }
        }
        if (!savedNames.isEmpty()) {
            addOutput(I18n.get("ide.saved_all", savedNames.size()));
            addOutput(I18n.get("ide.saved", String.join(", ", savedNames)));
        }
    }

    public static void addOutput(String msg) {
        addOutput(msg, -1);
    }

    /**
     * 输出到 <b>IDE 面板 + 游戏聊天栏</b>。
     *
     * <p>{@link #addOutput(String)} 只进内存列表、仅在 IDE 面板可见 —— 玩家在编辑器外
     * 是看不到的。凡是"用户操作失败、需要他知道原因"的提示都应当走这里，
     * 否则表现就是"按了没反应且毫无提示"。
     */
    public static void addOutputChat(String msg) {
        addOutput(msg, -1);
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc.player != null) {
                mc.player.sendSystemMessage(net.minecraft.network.chat.Component.literal(msg));
            }
        } catch (Throwable ignored) {
            // 聊天栏不可用时忽略：IDE 面板那份已经写入
        }
    }

    /** 带行号（错误导航：输出行可点击跳转）。 */
    public static void addOutput(String msg, int line) {
        synchronized (outputMessages) {
            outputMessages.add(msg);
            outputTimes.add(System.currentTimeMillis());
            outputLines.add(line);
            if (outputMessages.size() > 200) {
                outputMessages.remove(0);
                outputTimes.remove(0);
                outputLines.remove(0);
            }
        }
    }

    private static void analyzeImports(String code) {
        List<ImportEntry> entries = ImportManager.parseImports(code);
        List<String> warnings = ImportManager.validateImports(entries);
        if (!entries.isEmpty()) {
            String names = entries.stream().map(ImportEntry::toString).collect(Collectors.joining(", "));
            addOutput(I18n.get("ide.found_imports", names));
        }
        for (String w : warnings) {
            addOutput(w);
        }
    }

    /** 从 Lua 错误消息提取行号（luaj 格式：[string "..."]:N: msg）。 */
    private static int parseErrorLine(String msg) {
        if (msg == null) return -1;
        var m = java.util.regex.Pattern.compile("\\]:(\\d+):").matcher(msg);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1)) - 1;
            } catch (NumberFormatException ignored) {
            }
        }
        m = java.util.regex.Pattern.compile("(?i)line\\s+(\\d+)").matcher(msg);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1)) - 1;
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    /** 语法检查：仅编译当前脚本，不执行；错误时定位到对应行。 */
    private static void checkScript() {
        var ed = activeEditor();
        if (ed == null) {
            addOutput(I18n.get("ide.no_open_file"));
            return;
        }
        String content = ed.getContent();
        if (compileAndMark(ed, content, true)) {
            addOutput("✓ " + I18n.get("ide.toolbar.check_ok"));
        }
    }

    /**
     * 编译脚本并处理错误标记。
     * @param ed 编辑器
     * @param content 脚本内容
     * @param jumpOnError 错误时是否跳转到出错行(手动检查跳转,自动检查不跳转)
     * @return true=编译通过
     */
    private static boolean compileAndMark(ScriptEditor ed, String content, boolean jumpOnError) {
        ed.clearMarkers();
        try {
            new ScriptEngine(TheoremIDE::addOutput).compile(content);
            return true;
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            int line = parseErrorLine(msg);
            addOutput(I18n.get("error.prefix") + ": " + msg, line);
            if (line >= 0) {
                ed.addMarker(line, 0, 1, I18n.get("ide.error_marker"));
                if (jumpOnError) {
                    ed.gotoLine(line);
                }
            }
            return false;
        }
    }

    /** 实时语法检查：停止输入 500ms 后自动编译当前文件,错误加标记(不打断输入)。 */
    private static void checkAutoLint() {
        if (!TheoremConfig.isLiveCheckEnabled()) return;
        var ed = activeEditor();
        if (ed == null) return;
        String content = ed.getContent();
        long now = System.currentTimeMillis();
        if (activeTabIdx != lintTab || !content.equals(lintContent)) {
            lintTab = activeTabIdx;
            lintContent = content;
            lastLintEditTime = now;
            lintPending = true;
        }
        if (lintPending && now - lastLintEditTime >= LINT_DELAY_MS) {
            lintPending = false;
            compileAndMark(ed, content, false);
        }
    }

    /** 恢复上次会话:打开上次的标签页(文件存在才打开)。 */
    private static void restoreSession() {
        for (String rel : TheoremConfig.getOpenScripts()) {
            if (rel == null || rel.isEmpty()) continue;
            Path p = ScriptFileBrowser.getScriptsDir().resolve(rel);
            if (Files.exists(p)) {
                openFile(p);
            }
        }
    }

    /** 保存会话:当前打开的标签写为相对脚本根目录的路径列表。 */
    private static void saveSession() {
        List<String> rels = new ArrayList<>();
        for (Path p : openTabFiles) {
            try {
                rels.add(ScriptFileBrowser.getScriptsDir().relativize(p).toString());
            } catch (Exception ignored) {
            }
        }
        TheoremConfig.setOpenScripts(rels);
    }

    /** 显示用相对路径（相对脚本根目录），供 tooltip 使用。 */
    private static String relativePath(java.nio.file.Path p) {
        try {
            String rel = ScriptFileBrowser.getScriptsDir().relativize(p).toString();
            if (rel.isEmpty()) return p.getFileName() != null ? p.getFileName().toString() : p.toString();
            return rel;
        } catch (Exception e) {
            return p.toString();
        }
    }

    // ==================== 渲染 ====================

    public static void render() {
        if (!isOpen()) return;

        // 视觉作用域**不在这里压**：整个 Theorem 绘制区间由
        // EditorUIRenderMixin 统一 pushScoped()/popScoped() 包住，
        // 本窗口与 ConfigScreen、各工具窗口共享同一层作用域。
        // 这里原先又压了一层 —— 那是重复作用域：白压 28 个栈项，
        // 还会被 TheoremTheme 的"禁止嵌套"守卫直接判为漏配对的 bug。
        //
        // 先推进动画清扫（幂等，每帧调一次即可），再让窗口渲染取用它。
        TheoremAnim.tick();
        renderWindow();
    }

    private static void renderWindow() {
        checkAutoSave();
        checkAutoLint();

        // Ctrl+Shift+Tab 反向 / Ctrl+Tab 循环切换标签
        if (openTabs.size() > 1 && ImGui.getIO().getKeyCtrl() && ImGui.getIO().getKeyShift() && ImGui.isKeyPressed(ImGuiKey.Tab)) {
            activeTabIdx = (activeTabIdx - 1 + openTabs.size()) % openTabs.size();
        } else if (openTabs.size() > 1 && ImGui.getIO().getKeyCtrl() && ImGui.isKeyPressed(ImGuiKey.Tab)) {
            activeTabIdx = (activeTabIdx + 1) % openTabs.size();
        }

        ImGui.setNextWindowSize(1000, 640, ImGuiCond.FirstUseEver);
        ImGui.setNextWindowSizeConstraints(560, 360, Float.MAX_VALUE, Float.MAX_VALUE);
        // 主窗口禁止滚动:布局按可用高度自适应,内容不应超出;滚动条会导致页面无法完整查看
        int ideWinFlags = ImGuiWindowFlags.NoScrollbar | ImGuiWindowFlags.NoScrollWithMouse;

        // 开窗淡入：两段式。
        // ①背景必须在 Begin 前设（setNextWindowBgAlpha 只对"下一个窗口"生效）
        // ②内容与边框在 Begin 后用 pushStyleVar(Alpha) 补
        // 缺任何一段都会"只淡一半"：只做①则内容瞬间出现，只做②则背景瞬间出现。
        //
        // 状态必须传**真实开关**（open.get()）：传常量 true 会让"点 X 关闭再打开"
        // 不重播动画（因为 TheoremAnim 看不到关闭事件，done 记忆不会被清）。
        // 被 X 关闭时 open 会变成 false，此处顺势清账，下次打开重新播。
        float ideFade = TheoremAnim.open("ide", open.get());
        TheoremAnim.beginWindowFade(ideFade);

        if (ImGui.begin(I18n.get("ide.title"), open, ideWinFlags)) {
            // 主 IDE 不走 TheoremWindowScope.frame：同样把越界的历史窗口夹回当前视口。
            com.theorem.ui.TheoremWindowScope.clampWindowToViewport();
            boolean alphaPushed = TheoremAnim.applyAlpha(ideFade);
            try {

            // 全局快捷键(可配置绑定):保存 / 全部保存 / 查找
            boolean ctrl = ImGui.getIO().getKeyCtrl();
            boolean shift = ImGui.getIO().getKeyShift();
            if (ctrl && shift && ImGui.isKeyPressed(TheoremConfig.getKeySaveAll())) {
                saveAllFiles();
            } else if (ctrl && !shift && ImGui.isKeyPressed(TheoremConfig.getKeySave())) {
                saveFile();
            } else if (ctrl && ImGui.isKeyPressed(TheoremConfig.getKeyFind())) {
                var ed = activeEditor();
                if (ed != null) ed.openFindReplace();
            }

            float availX = ImGui.getContentRegionAvailX();
            float statusBarH = 20;
            float toolbarH = 28;
            float tabBarH = 28;

            renderToolbar();
            renderFileTabs(tabBarH);

            // 基于实际剩余高度分配输出面板与编辑区,保证底部状态栏始终可见
            float remainY = ImGui.getContentRegionAvailY() - statusBarH - 8;
            if (remainY < 100) remainY = 100;

            // 输出面板高度做展开/折叠动画。
            // 注意：折叠按钮在 renderOutputPanel() 里提交，所以这里读到的 outputCollapsed
            // 是**上一帧**的状态 —— 高度因此晚一帧反映点击。
            // 这是刻意的取舍：把按钮挪出来"提前一帧"会让它在收起态飘到窗口顶部
            // （实机截图里出现过），一帧的精度不值得用控件位置错误去换。
            // switchAnim 的起点取上一帧真实显示值，所以动画仍从当前位置平滑出发。
            // 展开态应有的高度 —— **与折叠状态无关的稳定锚点**。
            //
            // ⚠️ 这里踩过一个极难看出来的坑：原先插值的锚点取的是"当前目标高度"，
            //   而目标高度在折叠时**立刻变成 22**，于是 (22-22)×expand = 0，
            //   高度恒等于 22 —— 动画值算得再准，也是乘在一个 0 上。
            //   表现就是"expand 在变，面板纹丝不动"（日志实测：expand 1.00→0.22 而 h 恒为 22）。
            //   凡是要拿"动画进度"插值的量，锚点都必须是**不随状态变化**的终值。
            float expandedH = Math.max(80, remainY * TheoremConfig.getIdeOutputRatio());
            if (expandedH > remainY * 0.6f) expandedH = remainY * 0.6f;
            if (expandedH < 22f) expandedH = 22f;

            // 折叠/展开用**一次性缓动**（有明确起终点）而不是指数趋近 ——
            // 趋近模型尾巴长、起点不明确，对"点一下"这种离散事件观感是"慢悠悠爬完"。
            float outputExpand = TheoremAnim.switchAnim("ide.output", !outputCollapsed, false);
            // 在"折叠高 22"与"展开高 expandedH"之间插值：
            // expand=1 → expandedH（完全展开）；expand=0 → 22（完全折叠）；
            // 中间值会真实经过 100、70、40… —— 这才是动画本该有的样子。
            float outputH = 22f + (expandedH - 22f) * outputExpand;
            if (outputH < 22f) outputH = 22f;


            float middleH = remainY - outputH - 4;
            if (middleH < 60) {
                // 编辑区优先:压缩输出面板
                middleH = 60;
                outputH = Math.max(22, remainY - middleH - 4);
            }

            // 主体：文件浏览器 | 垂直分隔条 | 编辑区
            // 文件浏览器宽度做展开/折叠动画：原来 isCollapsed 切换是**瞬变**的
            // （32px ↔ 120~400px），点一下整个界面横向跳一大截。
            // 与输出面板用同一种模型（一次性缓动），两个面板手感才一致。
            //
            // ⚠️ 锚点必须稳定：这里同样踩过"用会跟着状态变的量当锚点"的坑 ——
            // 目标宽度在收起时立刻变 32，(32-32)×expand = 0，宽度恒定 32。
            // 所以插值用"展开态宽度 expandedW"这个与状态无关的量。
            boolean browserCollapsed = ScriptFileBrowser.isCollapsed();
            float expandedW = Math.max(32f, TheoremConfig.getIdeBrowserWidth());
            float browserExpand = TheoremAnim.switchAnim("ide.browser", !browserCollapsed, false);
            float browserW = 32f + (expandedW - 32f) * browserExpand;
            if (browserW < 32f) browserW = 32f;

            // 编辑区屏幕矩形：补全弹窗钳制在此区域内，避免遮挡标签栏/文件栏/工具栏/输出栏
            float winX = ImGui.getWindowPosX();
            float winY = ImGui.getWindowPosY();
            LuaCompletion.setEditArea(
                winX + browserW,
                winY + toolbarH + tabBarH,
                winX + availX,
                winY + toolbarH + tabBarH + middleH);

            // 补全：输入检测 + 弹窗渲染必须在编辑器渲染之前——
            // 模态弹窗先于编辑器获得焦点，吞掉 Enter/Tab 等确认键，避免编辑器双重处理；
            // 弹窗在主窗口上下文内打开，关闭时焦点归还主窗口。
            var actEd = activeEditor();
            boolean ctrlSpace = ImGui.getIO().getKeyCtrl() && ImGui.isKeyPressed(ImGuiKey.Space);
            if (actEd != null) {
                LuaCompletion.update(actEd, ctrlSpace);
            }
            LuaCompletion.render();

            // 折叠时外层容器无边框，只露出展开按钮附着在侧边。
            //
            // 内容渲染门槛：宽度够才画。原先用 boolean `isCollapsed()`，
            // 一收起内容立刻消失、只剩宽度在动 —— 与输出面板同一个毛病（收起看不到动画）。
            // 现在按**当前动画宽度**判断，并且把展开度传给浏览器用于淡入淡出，
            // 于是"收起"与"展开"是同一段动画的镜像：
            //   收起 → 内容随宽度变窄淡出，最后只剩展开按钮
            //   展开 → 内容随宽度变宽淡入
            boolean browserDrawContent = browserW > 48f;
            if (ImGui.beginChild("##FileBrowser", browserW, middleH, browserDrawContent)) {
                ScriptFileBrowser.render(browserW, browserDrawContent, browserExpand);
            }
            ImGui.endChild();
            // 文件浏览器快捷键(鼠标位于浏览器内时生效:F2/Del/Alt+Enter/Ctrl+C/X/V)
            ScriptFileBrowser.handleShortcuts();
            // 弹窗渲染必须在主窗口上下文（child 外），避免窗口栈交错
            ScriptFileBrowser.renderPopups();
            renderCloseConfirm();

            // 折叠时无意义，隐藏垂直分割条
            if (!ScriptFileBrowser.isCollapsed()) {
                ImGui.sameLine();
                float vd = SplitterBar.verticalDrag("##VSplit", middleH);
                if (vd != 0) {
                    float nw = TheoremConfig.getIdeBrowserWidth() + vd;
                    TheoremConfig.setIdeBrowserWidth(Math.max(120, Math.min(400, nw)));
                }
                if (ImGui.isItemDeactivated()) TheoremConfig.saveLayout();
            }
            ImGui.sameLine();

            if (ImGui.beginChild("##EditorArea", 0, middleH, false)) {
                renderEditorPane();
            }
            ImGui.endChild();

            // 水平分隔条
            float hd = SplitterBar.horizontalDrag("##HSplit", availX);
            if (hd != 0) {
                float cur = outputCollapsed ? 0 : Math.max(80, remainY * TheoremConfig.getIdeOutputRatio());
                float nr = (cur - hd) / Math.max(1, remainY);
                TheoremConfig.setIdeOutputRatio(Math.max(0.08f, Math.min(0.6f, nr)));
            }
            if (ImGui.isItemDeactivated()) TheoremConfig.saveLayout();

            // 输出面板：必须画在这里（水平分隔条之后、状态栏之前）。
            //
            // ⚠️ 这一行曾经被我删掉过 —— 上一轮调整渲染顺序时，替换文本里漏写了它，
            // 结果整个输出面板从界面上消失（连折叠按钮都飘到了窗口顶部）。
            // 教训：这段顺序是"工具栏 → 标签栏 → 折叠按钮 → 算高度 → 浏览器/编辑区
            //       → 水平分隔条 → 输出面板 → 状态栏"，**每一步都在布局契约里**，
            //       改动顺序时必须逐行核对，不能靠替换文本。
            renderOutputPanel(outputH);

            renderStatusBar(statusBarH);
            // finally 里 pop Alpha：无论窗口体是否抛异常，样式栈都必须复原。
            // 少 pop 一次的后果是界面永久半透明，且极难定位。
            } finally {
                if (alphaPushed) TheoremAnim.popAlpha();
            }
        }
        ImGui.end();
    }

    private static void renderToolbar() {
        // 工具条按钮走带动画的版本（悬停连续变亮，而不是 ImGui 的瞬变）。
        // 这里**不再**统一 push ButtonActive：animatedButton 自己管三态，
        // 在外面再压一层反而会被它覆盖，属于无效代码。
        if (TheoremTheme.animatedButton(I18n.get("ide.save") + "  ##tbSave", "tb.save")) saveFile();
        ImGui.sameLine();
        if (TheoremTheme.animatedButton(I18n.get("ide.save_all") + "  ##tbSaveAll", "tb.saveAll")) saveAllFiles();
        ImGui.sameLine();
        if (TheoremTheme.animatedButton(I18n.get("ide.toolbar.check") + "##tbCheck", "tb.check")) checkScript();
        ImGui.sameLine();
        if (TheoremTheme.animatedButton(I18n.get("ide.toolbar.find") + "##tbFind", "tb.find")) {
            var ed = activeEditor();
            if (ed != null) ed.openFindReplace();
        }

        // 工具条与标签栏之间保持裸分隔线：空间很紧（工具栏 28 / 标签栏 28），
        // 带标签的分节标题会额外吃掉一个文字行高。分组标题留给文件浏览器与输出区。
        ImGui.separator();
    }

    private static void renderFileTabs(float height) {
        if (ImGui.beginChild("##FileTabs", 0, height, false)) {
            if (openTabs.isEmpty()) {
                ImGuiSafe.textDisabled("(" + I18n.get("ide.no_file") + ")");
            } else {
                int flags = ImGuiTabBarFlags.FittingPolicyScroll
                    | ImGuiTabBarFlags.TabListPopupButton
                    | ImGuiTabBarFlags.DrawSelectedOverline;
                if (ImGui.beginTabBar("##TheoremTabs", flags)) {
                    boolean needsSync = lastTabbarSync != activeTabIdx;
                    for (int i = 0; i < openTabs.size(); i++) {
                        ImBoolean openTab = new ImBoolean(true);
                        String name = openTabFiles.get(i).getFileName().toString();
                        int itemFlags = ImGuiTabItemFlags.None;
                        if (i == activeTabIdx && needsSync) {
                            itemFlags |= ImGuiTabItemFlags.SetSelected;
                        }
                        if (openTabs.get(i).isDirty()) {
                            itemFlags |= ImGuiTabItemFlags.UnsavedDocument;
                        }
                        if (ImGui.beginTabItem(truncateTabName(name) + "##t" + i, openTab, itemFlags)) {
                            ImGui.endTabItem();
                        }
                        // 点击标签切换(不依赖 beginTabItem 返回值,兼容移植版语义)
                        if (ImGui.isItemClicked(0)) {
                            activeTabIdx = i;
                        }
                        if (ImGui.isItemHovered()) {
                            ImGuiSafe.setTooltip(relativePath(openTabFiles.get(i)));
                        }
                        if (!openTab.get()) {
                            // 点击关闭按钮:列表已变,停止本帧循环
                            closeTab(i);
                            break;
                        }
                    }
                    lastTabbarSync = activeTabIdx;
                    ImGui.endTabBar();
                }
            }
        }
        ImGui.endChild();
        ImGui.separator();
    }

    /** 标签名截断:过长时以省略号结尾,避免挤压关闭按钮。 */
    private static String truncateTabName(String name) {
        if (name.length() <= 28) return name;
        return name.substring(0, 25) + "...";
    }

    private static void renderCloseConfirm() {
        if (showCloseConfirm) {
            showCloseConfirm = false;
            ImGui.openPopup("##TabCloseConfirm");
        }
        if (ImGui.beginPopup("##TabCloseConfirm")) {
            if (pendingCloseTab >= 0 && pendingCloseTab < openTabs.size()) {
                ImGuiSafe.text(I18n.get("ide.tab_dirty_close", openTabFiles.get(pendingCloseTab).getFileName()));
            }
            ImGui.separator();
            ImGui.setItemDefaultFocus();
            if (ImGui.button(I18n.get("filebrowser.cancel"))) {
                pendingCloseTab = -1;
                ImGui.closeCurrentPopup();
            }
            ImGui.sameLine();
            if (ImGui.button(I18n.get("ide.confirm"))) {
                if (pendingCloseTab >= 0) {
                    removeTab(pendingCloseTab);
                }
                pendingCloseTab = -1;
                ImGui.closeCurrentPopup();
            }
            ImGui.endPopup();
        }
    }

    private static void renderEditorPane() {
        var ed = activeEditor();
        Path cf = getCurrentFile();
        if (cf != null && ed != null) {
            // 当前文件名用次要文本色：它是"位置提示"而非内容，不该和正文抢对比度
            TheoremTheme.pushColor(ImGuiCol.Text, TheoremTheme.TEXT_DIM);
            ImGuiSafe.text(cf.getFileName().toString());
            ImGui.popStyleColor();
            ImGui.sameLine();
            if (ed.isDirty()) {
                // 未保存圆点保持主题黄（TheoremTheme.UNSAVED），不并入强调橙：
                // 橙在本主题里表示"当前活动/选中"，黄表示"需要处理（未保存）"。
                // 两者同色会让人分不清"这个标签是当前打开的"还是"这个文件还没存"。
                TheoremTheme.pushColor(ImGuiCol.Text, TheoremTheme.UNSAVED);
                ImGuiSafe.text("●");
                ImGui.popStyleColor();
            }
        } else {
            ImGuiSafe.textDisabled("(" + I18n.get("ide.no_file") + ")");
        }

        ImGui.spacing();
        ImGui.separator();
        ImGui.spacing();

        if (ed != null) {
            // 切换文件 / 打开新标签时，编辑区内容做一次短促淡入。
            // 内容身份用"文件绝对路径 + 是否脏"，这样切换标签、外部改动导致脏标记变化
            // 都会触发淡入，而同一文件持续编辑不会（否则会一直半透明地闪）。
            String identity = cf == null ? "-" : cf.toAbsolutePath().toString();
            float edFade = TheoremAnim.fadeIn("ide.editor", identity);
            boolean edAlpha = edFade < 0.99f && TheoremAnim.applyAlpha(edFade);
            try {
                ed.render();
            } finally {
                if (edAlpha) TheoremAnim.popAlpha();
            }
        }
    }

    /**
     * 输出面板标题行的折叠按钮。
     *
     * <p><b>为什么单独抽出来</b>：它必须在"计算输出面板高度"**之前**执行。
     * 原先这个按钮渲染在 {@link #renderOutputPanel(float)} 内部，而高度在更早就算好了，
     * 于是点一下按钮要等下一帧高度才会变 —— 配合展开动画就成了"点一下没反应，然后突然动"。
     * 抽出来后在同一个帧内先切状态、再算高度，动画从点击那一帧就开始。
     *
     * <p>只负责按钮本身；标题文字与清空按钮仍留在 {@code renderOutputPanel} 里，
     * 因为它们与"高度"无关。
     */
    /**
     * 输出面板标题行的折叠按钮。
     *
     * <p><b>它必须画在输出面板自己的标题行里</b>，不能挪到窗口体里"提前"处理。
     * 曾经为了"让高度计算提前一帧拿到新状态"把它抽出去，结果：
     * 收起后面板只剩标题行时，这个按钮仍排在窗口体最前面，看起来像一行孤立的按钮；
     * 而一旦面板因为别的原因没被渲染，它就会孤零零地留在窗口顶部（用户实机截图里那行"折叠"）。
     *
     * <p>代价只是"高度晚一帧反映状态"，而 {@code switchAnim} 的起点取的是
     * **上一帧真实显示的值**，所以动画依然从当前位置平滑出发，观感上察觉不到。
     * 用一帧的精确度换掉一个位置错误的控件，是划算的。
     */
    private static void handleOutputToggle() {
        if (ImGui.smallButton(outputCollapsed ? I18n.get("ide.expand") : I18n.get("ide.collapse"))) {
            outputCollapsed = !outputCollapsed;
        }
    }

    private static void renderOutputPanel(float height) {
        // 输出区底色不再写死：作用域里的 ChildBg 已是"凹陷内容层"，本窗口沿用即可。
        // 布局预算：标题行 TITLE_H + 分节标题线（吃一个文字行高 + padding）。
        // 两处必须一起改，否则折叠状态下会顶出面板高度。
        final float TITLE_H = 20f;

        // 标题行（折叠按钮在这里，与其他标题元素同一行）
        if (ImGui.beginChild("##OutputTitle", 0, TITLE_H, false)) {
            handleOutputToggle();
            ImGui.sameLine();
            ImGuiSafe.text(I18n.get("ide.output"));
            ImGui.sameLine();
            // 清空按钮：小尺寸 + 弱对比，靠右
            String clearLabel = I18n.get("ide.clear_output");
            float clearW = ImGui.calcTextSize(clearLabel).x + ImGui.getStyle().getFramePaddingX() * 2;
            TheoremTheme.pushColor(ImGuiCol.Text, TheoremTheme.TEXT_FAINT);
            ImGui.sameLine(ImGui.getContentRegionAvailX() - clearW);
            if (ImGui.smallButton(clearLabel)) {
                synchronized (outputMessages) {
                    outputMessages.clear();
                    outputTimes.clear();
                }
            }
            ImGui.popStyleColor();
        }
        ImGui.endChild();

        // 分节标题线：把"输出"读作一个分组，而不是一行普通文字 + 一条裸分隔线。
        // 刻意放在标题行 child **之外** —— 它是文字行高 + padding，塞进 22px 高的
        // 标题行会把布局顶歪（下方 OutputScroll 的高度是按 height 减去的预算算的）。
        ImGui.separatorText(I18n.get("ide.output"));

        // 这里**只读**展开度（switchValue 不推进计时、也不开新账），推进由上面布局阶段负责。
        // 原先这里又调了一次 switchAnim —— 那是重复开账：渲染阶段会把"目标变化"
        // 判成新动画并重置起点，等于每帧重启一次，动画根本播不完。
        float expand = TheoremAnim.switchValue("ide.output", !outputCollapsed);

        // 渲染门槛用"还剩多少空间"而不是展开度。
        //
        // **这是"收起时看不到动画"的根因**：原先门槛写成 `expand > 0.05f`，
        // 一折叠 expand 很快掉到 0.05 以下，内容整个消失 —— 只剩高度在动，
        // 观感就是"展开有动画、收起没有"。
        // 正确做法是让内容跟着面板一起缩小并淡出（面板小到装不下才停），
        // 这样收起与展开就是同一段动画的镜像。
        float scrollH = height - (TITLE_H + 2f + ImGui.getTextLineHeightWithSpacing());

        if (scrollH >= 4f && expand > 0.001f) {
            // 内容随展开度淡入/淡出：展开时由暗到亮，收起时由亮到暗。
            // 透明度下限设 0.15 而不是 0：完全透明的内容仍在占位，
            // 会让"收起"最后几帧看起来是空的一块，反而更突兀。
            float contentAlpha = 0.15f + 0.85f * expand;
            boolean alphaPushed = contentAlpha < 0.99f && TheoremAnim.applyAlpha(contentAlpha);
            try {
            if (ImGui.beginChild("##OutputScroll", 0, scrollH, true)) {
                synchronized (outputMessages) {
                    for (int i = 0; i < outputMessages.size(); i++) {
                        String msg = outputMessages.get(i);
                        String ts = TS_FMT.format(new java.util.Date(outputTimes.get(i)));
                        int line = i < outputLines.size() ? outputLines.get(i) : -1;
                        if (msg.startsWith("错误:") || msg.startsWith("Error:")) {
                            TheoremTheme.pushColor(ImGuiCol.Text, TheoremTheme.ERROR);
                        } else if (msg.startsWith("警告:") || msg.startsWith("Warning:")) {
                            TheoremTheme.pushColor(ImGuiCol.Text, TheoremTheme.WARN);
                        } else if (msg.startsWith("✓")) {
                            TheoremTheme.pushColor(ImGuiCol.Text, TheoremTheme.OK);
                        } else {
                            TheoremTheme.pushColor(ImGuiCol.Text, TheoremTheme.TEXT_DIM);
                        }
                        ImGuiSafe.textWrapped("[" + ts + "] " + msg);
                        ImGui.popStyleColor();
                        // 错误行可点击跳转
                        if (line >= 0) {
                            if (ImGui.isItemHovered()) {
                                ImGuiSafe.setTooltip(I18n.get("ide.click_to_jump"));
                                TheoremTheme.pushColor(ImGuiCol.Text, TheoremTheme.LINK);
                                ImGuiSafe.textWrapped("[" + ts + "] " + msg);
                                ImGui.popStyleColor();
                            }
                            if (ImGui.isItemClicked()) {
                                var ed = activeEditor();
                                if (ed != null) {
                                    ed.clearMarkers();
                                    ed.addMarker(line, 0, 1, I18n.get("ide.error_marker"));
                                    ed.gotoLine(line);
                                }
                            }
                        }
                    }
                }
                // 消息数量变化(新增/清空/超上限移除)时自动滚动到底部,跟随最新输出
                if (outputMessages.size() != renderedOutputCount) {
                    ImGui.setScrollY(Float.MAX_VALUE);
                    renderedOutputCount = outputMessages.size();
                }
            }
            ImGui.endChild();
            // 内容淡入用的 Alpha 在这里成对弹掉。
            // finally 保证即使输出消息渲染抛异常也不会漏 pop ——
            // 漏了的后果是整个界面永久带着那一帧的透明度。
            } finally {
                if (alphaPushed) TheoremAnim.popAlpha();
            }
        }
        // 此处原先有一次 popStyleColor()，用于配对 renderOutputPanel 开头压入的 ChildBg。
        // 那个 child 无条件执行（折叠时也渲染标题行），所以成对性原本是对的；
        // 现在底色交给作用域统一管理，这里的 pop 必须一并删除 —— 只删 push 不删 pop
        // 会多弹一次，把外层的 Text 色弹掉，导致状态栏文字颜色串到宿主样式。
    }

    private static void renderStatusBar(float height) {
        var ed = activeEditor();
        Path cf = getCurrentFile();
        StringBuilder sb = new StringBuilder();
        if (cf != null && ed != null) {
            String dirty = ed.isDirty() ? " ●" : "";
            sb.append(String.format("  Ln %d, Col %d  | %s%s",
                ed.getLineCount(), ed.getCol(), cf.getFileName(), dirty));

            int extraDirty = 0;
            for (int i = 0; i < openTabs.size(); i++) {
                if (i == activeTabIdx && ed.isDirty()) continue;
                if (openTabs.get(i).isDirty()) extraDirty++;
            }
            if (extraDirty > 0) {
                sb.append(" | +").append(extraDirty).append(" ").append(I18n.get("ide.dirty_extra"));
            }

            if (TheoremConfig.isAutoSaveEnabled()) {
                sb.append(" [A]");
            }
            sb.append(" | Lua | Theorem API v2");
        } else {
            sb.append(I18n.get("ide.status_no_file"));
        }

        // 状态栏文字用次要文本色（弱对比、不与正文抢注意力）；
        // 底色不再写死 —— 作用域里的 ChildBg 已是凹陷内容层。
        TheoremTheme.pushColor(ImGuiCol.Text, TheoremTheme.TEXT_DIM);
        if (ImGui.beginChild("##StatusBar", 0, height, false)) {
            ImGuiSafe.text(sb.toString());
            if (cf != null && ImGui.isItemHovered()) {
                ImGuiSafe.setTooltip(relativePath(cf));
            }
        }
        ImGui.endChild();
        ImGui.popStyleColor();
    }

    private static void checkAutoSave() {
        if (!TheoremConfig.isAutoSaveEnabled()) {
            lastAutoSaveTime = System.currentTimeMillis();
            return;
        }

        boolean anyDirty = false;
        for (var t : openTabs) {
            if (t.isDirty()) {
                anyDirty = true;
                break;
            }
        }
        if (!anyDirty) {
            lastAutoSaveTime = System.currentTimeMillis();
            return;
        }

        long now = System.currentTimeMillis();
        long intervalMs = TheoremConfig.getAutoSaveIntervalMinutes() * 60L * 1000L;
        if (now - lastAutoSaveTime >= intervalMs) {
            saveAllFiles();
            lastAutoSaveTime = now;
        }
    }

    public static boolean isFileDirty(Path path) {
        for (int i = 0; i < openTabFiles.size(); i++) {
            if (openTabFiles.get(i).toAbsolutePath().equals(path.toAbsolutePath())) {
                return openTabs.get(i).isDirty();
            }
        }
        return false;
    }
}
