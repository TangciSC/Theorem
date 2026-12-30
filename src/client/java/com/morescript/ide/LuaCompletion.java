package com.morescript.ide;

import com.morescript.ui.ImGuiSafe;
import com.morescript.ui.MsTheme;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.ImGuiKeyData;
import imgui.moulberry92.flag.ImGuiKey;
import imgui.moulberry92.flag.ImGuiCol;
import imgui.moulberry92.flag.ImGuiCond;
import imgui.moulberry92.flag.ImGuiWindowFlags;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lua 补全:词表(关键字 + MoreScript API + 全局变量 + 当前文件函数)。
 * 输入时自动弹出(轮询光标词检测),Ctrl+Space 手动触发(空词列全部);
 * ↑↓ 选择 + Enter/Tab 确认 + Esc 关闭。
 *
 * 以 ImGui Popup 模态呈现:弹窗获得键盘焦点期间编辑器(原生 TextEditor)失焦停输入,
 * 弹窗关闭时 ImGui 自动把焦点还给主窗口 —— 根治"补全抢焦点后无法输入"。
 *
 * 按键处理全部集中在 update()(与弹窗渲染解耦,弹窗打开当帧也能立即确认):
 *  - 字符输入经 ImGuiCharCallbackMixin -> forwardCharacter() 直接写入编辑器并实时过滤;
 *  - Backspace 由补全代理删除并重新过滤;
 *  - Enter/Tab 置 pendingConfirm,由 render() 在弹窗渲染时执行插入;
 *  - Delete / 左右方向键 / Ctrl 组合键等关闭弹窗交给编辑器处理;
 *  - 点击弹窗外区域由 ImGui 自动关闭并归还焦点。
 * render() 必须在编辑器(TextEditor)渲染之前调用,保证模态弹窗先于编辑器获得焦点。
 */
public final class LuaCompletion {

    private static final String POPUP_ID = "##MoreScriptCompletion";
    private static final int POPUP_FLAGS = ImGuiWindowFlags.None;

    private static final String[] KEYWORDS = {
        "local", "function", "if", "then", "else", "elseif", "end", "for", "while",
        "do", "repeat", "until", "return", "break", "goto", "nil", "true", "false",
        "and", "or", "not", "in",
    };

    private static final String[] API_FUNCS = {
        "getBlock", "getBlockState", "setBlock", "getHighestBlockYAt", "isSolid",
        "isBlockTagged", "getBlockRGB", "findClosestBlockToRGB", "getBlockProperty",
        "withBlockProperty", "getBlockProperties", "getNeighbors", "inferStairState",
        "listBlockProperties", "withBlockProperties", "getConnectedBlocks",
        "getLightLevel", "getBlockLightLevel", "getSkyLightLevel",
        "rgb", "unpackRGB", "rgbToHSL", "hslToRGB", "rgbToHSV", "hsvToRGB",
        "lerp", "lerp3", "map", "clamp", "degToRad", "radToDeg", "sinDeg", "cosDeg", "atan2Deg",
        "distance", "distanceSquared", "manhattanDistance", "chebyshevDistance",
        "horizontalDistance", "horizontalDistanceSquared",
        "rotateX", "rotateY", "rotateZ", "rotate", "lookVector",
        "closeGaps", "openGaps", "floodFill",
        "getPerlinNoise", "getWhiteNoise", "getFBMNoise", "getTurbulenceNoise",
        "getRidgeNoise", "getDomainWarpNoise", "getCurlNoise",
        "getWorleyNoise", "getVoronoiEdgeJitter",
        "getGaborNoise", "getWaveletNoise", "getBlueNoise", "getLatticeConvolutionNoise",
        "getPhasorNoise", "getPinkNoise",
        "getMetaballNoise", "getSplatterNoise",
        "getSimplexNoise", "getVoronoiEdgeNoise", "isSelected",
        "import", "print",
    };

    private static final String[] GLOBALS = {
        "x", "y", "z", "index",
        "player_x", "player_y", "player_z", "player_yaw", "player_pitch",
        "activeBlockState", "blocks", "gizmo_points", "gizmo_count",
    };

    private static final Pattern FUNC_PATTERN = Pattern.compile("\\bfunction\\s+([A-Za-z_]\\w*)");

    // ---- 状态 ----
    private static boolean open;            // 弹窗当前打开
    private static boolean pendingOpen;     // 本帧打开弹窗
    private static boolean closeRequested;  // 弹窗上下文外请求关闭(渲染帧统一 closeCurrentPopup)
    private static boolean pendingConfirm;  // Enter/Tab 按下待处理
    private static boolean confirmReady;    // 确认待执行(弹窗已开且确认键事件已过,此时插入不会触发编辑器缩进/换行)
    private static boolean suppressUntilInput; // 点击/确认后抑制轮询自动弹出,直到有输入
    private static int selected;
    private static final List<String> items = new ArrayList<>();
    private static final List<Integer> itemTypes = new ArrayList<>(); // 0=函数 1=变量 2=关键字
    private static int insLine, insCol, insEndCol;
    // 上次检测的光标词(词变化检测)
    private static String lastWord = "";
    private static int lastLine = -1;
    private static int lastCol = -1;
    // 弹窗区域(点击区域内不视为外部点击)
    private static float popupX, popupY, popupW, popupH;
    // 本帧是否有字符输入被补全消费(区分打字与 Ctrl 组合等无字符按键)
    private static boolean charConsumedThisFrame;
    // 键盘导航滚动跟随:选中项变化时滚动到可见(不打断鼠标滚轮浏览)
    private static int lastScrollSelected = -1;
    // 编辑区屏幕矩形:弹窗位置钳制在其内,避免遮挡标签栏/文件栏/工具栏/输出栏
    private static float editLeft, editTop, editRight, editBottom;

    private LuaCompletion() {}

    public static boolean isOpen() {
        return open;
    }

    /** 由 MoreScriptIDE 每帧传入编辑区屏幕矩形(弹窗钳制区域)。 */
    public static void setEditArea(float left, float top, float right, float bottom) {
        editLeft = left;
        editTop = top;
        editRight = right;
        editBottom = bottom;
    }

    /** IDE 主窗口关闭时清理状态,避免残留弹窗。 */
    public static void onIdeClosed() {
        open = false;
        pendingOpen = false;
        closeRequested = false;
        pendingConfirm = false;
        confirmReady = false;
        suppressUntilInput = false;
    }

    /**
     * 补全弹窗打开期间,由 ImGuiCharCallbackMixin 从 MC 字符回调转发字符:
     * 直接写入编辑器光标处(替代被模态弹窗吞掉的字符)并实时过滤词表。
     * @return true 表示已消费该字符
     */
    public static boolean forwardCharacter(int codepoint) {
        if (!open) {
            // 弹窗未打开:仅记录"输入活动",解除点击抑制(字符走正常输入路径);
            // 下一帧 update() 会检测到词变化并自动弹出补全。
            suppressUntilInput = false;
            return false;
        }
        if (codepoint < 32) return false;
        var ed = MoreScriptIDE.activeEditor();
        if (ed == null) return false;
        var pos = ed.getCursorPos();
        if (pos.line < 0 || pos.column < 0) return false;
        String insert = new String(Character.toChars(codepoint));
        ed.replaceTextInCurrentCursor(insert);
        ed.setCursor(pos.line, pos.column + insert.length());
        suppressUntilInput = false;
        charConsumedThisFrame = true;
        rebuildAfterEdit(ed);
        return true;
    }

    /**
     * 每帧检测(必须在主窗口上下文内、编辑器渲染前调用):
     * 输入中自动弹出 / 词变化实时过滤 / 词空关闭 / 弹窗激活时的按键处理。
     * @param ed 当前编辑器
     * @param manual Ctrl+Space 或工具栏按钮手动触发
     */
    public static void update(ScriptEditor ed, boolean manual) {
        // 鼠标点击(弹窗区域外):关闭并抑制随后自动弹出,直到再次输入
        if (ImGui.isMouseClicked(0) || ImGui.isMouseClicked(1)) {
            var mp = ImGui.getIO().getMousePos();
            boolean inPopup = open
                && mp.x >= popupX && mp.x <= popupX + popupW
                && mp.y >= popupY && mp.y <= popupY + popupH;
            if (!inPopup) {
                suppressUntilInput = true;
                close();
            }
        }

        var pos = ed.getCursorPos();
        int line = pos.line;
        int col = pos.column;
        String lineText = ed.getLineText(line);

        // 注释行(trim 后以 -- 开头)不触发
        if (lineText != null) {
            String trimmed = lineText.stripLeading();
            if (trimmed.startsWith("--")) {
                close();
                lastWord = "";
                lastLine = line;
                lastCol = col;
                return;
            }
        }

        String word = "";
        int start = col;
        if (lineText != null && col > 0 && col <= lineText.length()) {
            int s = col - 1;
            while (s >= 0 && isIdentChar(lineText.charAt(s))) {
                s--;
            }
            word = lineText.substring(s + 1, col);
            start = s + 1;
        }

        boolean changed = !word.equals(lastWord) || line != lastLine || col != lastCol;
        lastWord = word;
        lastLine = line;
        lastCol = col;

        if (manual) {
            suppressUntilInput = false;
            filterItems(word);
            insLine = line;
            insCol = start;
            insEndCol = col;
            selected = 0;
            pendingOpen = true;
        } else if (word.isEmpty()) {
            close();
            return;
        } else if (changed) {
            filterItems(word);
            insLine = line;
            insCol = start;
            insEndCol = col;
            selected = 0;
            if (!open && !suppressUntilInput) {
                pendingOpen = true;
            }
        }

        handleActiveKeys();
    }

    /** 弹窗激活(打开或本帧将打开)时的按键处理:导航/确认/取消/代理编辑。 */
    private static void handleActiveKeys() {
        if (!open && !pendingOpen) return;
        if (items.isEmpty()) {
            close();
            return;
        }
        // 消费本帧字符输入标志:有打字时跳过"任意键关闭"检测(打字不应关闭补全)
        boolean typedChar = charConsumedThisFrame;
        charConsumedThisFrame = false;

        // 退格:代理删除(模态期间编辑器失焦,不会自行处理)
        if (ImGui.isKeyPressed(ImGuiKey.Backspace, true)) {
            proxyBackspace();
            return;
        }

        if (ImGui.isKeyPressed(ImGuiKey.UpArrow)) {
            selected = (selected - 1 + items.size()) % items.size();
        }
        if (ImGui.isKeyPressed(ImGuiKey.DownArrow)) {
            selected = (selected + 1) % items.size();
        }

        if (ImGui.isKeyPressed(ImGuiKey.Enter) || ImGui.isKeyPressed(ImGuiKey.Tab)) {
            // 仅标记确认;插入延迟到弹窗渲染帧且确认键事件已过之后执行,
            // 避免编辑器同帧处理 Enter/Tab 导致换行/缩进
            pendingConfirm = true;
            suppressUntilInput = true;
            return;
        }
        if (ImGui.isKeyPressed(ImGuiKey.Escape)) {
            close();
            return;
        }

        // 其它编辑键:关闭弹窗,交给编辑器处理
        if (ImGui.isKeyPressed(ImGuiKey.Delete)
            || ImGui.isKeyPressed(ImGuiKey.LeftArrow)
            || ImGui.isKeyPressed(ImGuiKey.RightArrow)
            || ImGui.isKeyPressed(ImGuiKey.Home)
            || ImGui.isKeyPressed(ImGuiKey.End)
            || ImGui.isKeyPressed(ImGuiKey.PageUp)
            || ImGui.isKeyPressed(ImGuiKey.PageDown)) {
            close();
            return;
        }

        // 任意"补全未处理的键"按下(Ctrl/Alt 组合、F 键等)关闭弹窗交给编辑器处理。
        // 基于按下事件判断:按住修饰键不放不会误关;Ctrl+Space(手动触发)除外;
        // 本帧有字符输入(打字)时跳过 —— 字符已由 forwardCharacter 处理,不应关闭补全。
        boolean ctrlSpace = ImGui.getIO().getKeyCtrl() && ImGui.isKeyPressed(ImGuiKey.Space);
        if (!typedChar && !ctrlSpace) {
            ImGuiKeyData[] keys = ImGui.getIO().getKeysData();
            for (int i = 0; i < keys.length; i++) {
                var k = keys[i];
            if (k.getDown() && k.getDownDurationPrev() < 0) {
                if (i == ImGuiKey.UpArrow || i == ImGuiKey.DownArrow
                    || i == ImGuiKey.Enter || i == ImGuiKey.Tab
                    || i == ImGuiKey.Escape || i == ImGuiKey.Backspace
                    || i == ImGuiKey.Space
                    || i == ImGuiKey.LeftCtrl || i == ImGuiKey.RightCtrl
                    || i == ImGuiKey.LeftShift || i == ImGuiKey.RightShift
                    || i == ImGuiKey.LeftAlt || i == ImGuiKey.RightAlt
                    || i == ImGuiKey.LeftSuper || i == ImGuiKey.RightSuper
                    // 锁定/修饰/系统键:按下不关闭补全
                    || i == ImGuiKey.CapsLock || i == ImGuiKey.ScrollLock
                    || i == ImGuiKey.NumLock || i == ImGuiKey.PrintScreen
                    || i == ImGuiKey.Pause || i == ImGuiKey.Insert
                    || i == ImGuiKey.Menu || i == ImGuiKey.AppBack
                    || i == ImGuiKey.AppForward || i == ImGuiKey.Oem102) {
                    continue;
                }
                close();
                return;
            }
            }
        }
    }

    /** 字符/退格代理编辑后重算词并过滤(输入驱动,不受点击抑制)。 */
    private static void rebuildAfterEdit(ScriptEditor ed) {
        var pos = ed.getCursorPos();
        int line = pos.line;
        int col = pos.column;
        String lineText = ed.getLineText(line);
        if (lineText != null && lineText.stripLeading().startsWith("--")) {
            close();
            lastWord = "";
            lastLine = line;
            lastCol = col;
            return;
        }
        String word = "";
        int start = col;
        if (lineText != null && col > 0 && col <= lineText.length()) {
            int s = col - 1;
            while (s >= 0 && isIdentChar(lineText.charAt(s))) {
                s--;
            }
            word = lineText.substring(s + 1, col);
            start = s + 1;
        }
        lastWord = word;
        lastLine = line;
        lastCol = col;
        filterItems(word);
        insLine = line;
        insCol = start;
        insEndCol = col;
        selected = 0;
        if (items.isEmpty()) {
            close();
        } else {
            pendingOpen = true;
        }
    }

    /** 代理退格:删除光标前一字符并重新过滤;行首退格关闭弹窗交给编辑器处理。 */
    private static void proxyBackspace() {
        var ed = MoreScriptIDE.activeEditor();
        if (ed == null) {
            close();
            return;
        }
        var pos = ed.getCursorPos();
        int line = pos.line;
        int col = pos.column;
        if (line < 0 || col < 0 || col <= 0) {
            close();
            return;
        }
        ed.selectRegion(line, col - 1, line, col);
        ed.replaceTextInCurrentCursor("");
        ed.setCursor(line, col - 1);
        suppressUntilInput = false;
        rebuildAfterEdit(ed);
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    private static void close() {
        if (open) {
            closeRequested = true;
        }
        open = false;
        pendingOpen = false;
        pendingConfirm = false;
        confirmReady = false;
    }

    private static void filterItems(String prefix) {
        items.clear();
        itemTypes.clear();
        for (String f : API_FUNCS) {
            if (prefix.isEmpty() || f.startsWith(prefix)) {
                items.add(f);
                itemTypes.add(0);
            }
        }
        for (String g : GLOBALS) {
            if (prefix.isEmpty() || g.startsWith(prefix)) {
                items.add(g);
                itemTypes.add(1);
            }
        }
        for (String k : KEYWORDS) {
            if (prefix.isEmpty() || k.startsWith(prefix)) {
                items.add(k);
                itemTypes.add(2);
            }
        }
        var ed = MoreScriptIDE.activeEditor();
        if (ed != null) {
            collectFileFuncs(ed.getContent(), prefix);
        }
        if (items.isEmpty()) {
            close();
        }
    }

    private static void collectFileFuncs(String content, String prefix) {
        if (content == null) return;
        Matcher m = FUNC_PATTERN.matcher(content);
        while (m.find()) {
            String name = m.group(1);
            if (prefix.isEmpty() || name.startsWith(prefix)) {
                items.add(name);
                itemTypes.add(0);
            }
        }
    }

    /**
     * 渲染补全弹窗(模态)。必须在 IDE 主窗口上下文内、编辑器渲染之前调用:
     * 弹窗先于编辑器获得焦点(模态吞键),且弹窗关闭时焦点还给主窗口。
     */
    public static void render() {
        // 关闭请求可能发生在弹窗上下文之外(update/字符转发),统一在这里关闭残留弹窗
        if (closeRequested) {
            closeRequested = false;
            if (ImGui.beginPopup(POPUP_ID, POPUP_FLAGS)) {
                ImGui.closeCurrentPopup();
                ImGui.endPopup();
            }
        }

        if (pendingOpen) {
            pendingOpen = false;
            if (!open) {
                open = true;
                ImGui.openPopup(POPUP_ID);
            }
        }
        if (!open) return;

        // 弹窗打开期间跟随鼠标:位置钳制在编辑区内(不遮挡标签栏/文件栏/工具栏/输出栏),
        // 大小随列表项数自适应(封顶 240,超出可滚动)
        var mp = ImGui.getIO().getMousePos();
        float w = 220;
        float h = Math.min(240, items.size() * 18 + 8);
        float maxX = Math.max(editLeft + 8, editRight - w - 4);
        float maxY = Math.max(editTop + 8, editBottom - h - 4);
        float px = Math.max(editLeft + 4, Math.min(mp.x + 12, maxX));
        float py = Math.max(editTop + 4, Math.min(mp.y + 12, maxY));
        ImGui.setNextWindowPos(px, py);
        ImGui.setNextWindowSize(w, h, ImGuiCond.Always);

        if (ImGui.beginPopup(POPUP_ID, POPUP_FLAGS)) {
            popupX = ImGui.getWindowPosX();
            popupY = ImGui.getWindowPosY();
            popupW = ImGui.getWindowWidth();
            popupH = ImGui.getWindowHeight();

            // Enter/Tab 确认:先在弹窗保持打开的帧确认"事件已过",
            // 下一帧再执行插入+关闭——编辑器(失焦于模态弹窗)永远不会收到确认键事件,不会缩进/换行
            if (pendingConfirm) {
                pendingConfirm = false;
                confirmReady = true;
                ImGui.endPopup();
                return;
            }
            if (confirmReady) {
                confirmReady = false;
                insertSelected();
                close();
                ImGui.closeCurrentPopup();
                ImGui.endPopup();
                return;
            }

            if (!open || items.isEmpty()) {
                close();
                ImGui.closeCurrentPopup();
                ImGui.endPopup();
                return;
            }

            boolean confirm = false;
            for (int i = 0; i < items.size(); i++) {
                boolean sel = i == selected;
                if (sel) {
                    // 键盘导航时选中项滚动到可见(居中);鼠标滚轮浏览不受影响
                    if (selected != lastScrollSelected) {
                        ImGui.setScrollHereY(0.5f);
                    }
                    // 补全列表的"当前项"用低饱和强调底：与主题的"DCC 橙=当前项"一致，
                    // 但不用纯橙铺底 —— 纯橙配白字对比不足，长列表久看会累。
                    MsTheme.pushColor(ImGuiCol.Header, MsTheme.ACCENT_MUTED);
                }
                if (ImGui.selectable(items.get(i), sel)) {
                    selected = i;
                    confirm = true;
                }
                if (sel) {
                    ImGui.popStyleColor();
                }
                ImGui.sameLine();
                ImGuiSafe.textDisabled(typeLabel(itemTypes.get(i)));
            }
            lastScrollSelected = selected;

            if (confirm) {
                insertSelected();
                close();
                ImGui.closeCurrentPopup();
            }
            ImGui.endPopup();
        } else {
            // 未打开:点击弹窗外区域由 ImGui 自动关闭
            open = false;
            pendingOpen = false;
            pendingConfirm = false;
            confirmReady = false;
        }
    }

    private static String typeLabel(int t) {
        return switch (t) {
            case 0 -> "fn";
            case 1 -> "var";
            default -> "kw";
        };
    }

    private static void insertSelected() {
        if (selected < 0 || selected >= items.size()) return;
        var ed = MoreScriptIDE.activeEditor();
        if (ed == null) return;
        ed.replaceSection(insLine, insCol, insLine, insEndCol, items.get(selected));
        ed.setCursor(insLine, insCol + items.get(selected).length());
        lastWord = items.get(selected);
        lastLine = insLine;
        lastCol = insEndCol;
    }
}
