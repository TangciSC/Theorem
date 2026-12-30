package com.morescript.ide;

import com.morescript.i18n.I18n;
import com.morescript.ui.ImGuiSafe;
import com.morescript.ui.MsAnim;
import com.morescript.ui.MsTheme;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.ImGuiKeyData;
import imgui.moulberry92.flag.ImGuiKey;
import imgui.moulberry92.flag.ImGuiCol;
import imgui.moulberry92.flag.ImGuiSelectableFlags;
import imgui.moulberry92.flag.ImGuiTreeNodeFlags;
import imgui.moulberry92.type.ImString;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;

public class ScriptFileBrowser {

    private static Path scriptsDir;
    private static Path defaultDir;
    private static Path selectedDir;
    private static final List<Path> cachedFiles = new ArrayList<>();
    private static long lastScanTime;
    private static final long SCAN_INTERVAL_MS = 2000;
    private static boolean collapsed = false;

    // ---- 剪贴板 ----
    private static Path clipboardPath;
    private static boolean clipboardIsCut;

    // ---- 弹窗状态 ----
    private static final ImString newFileNameBuffer = new ImString(256);
    private static boolean showNewFilePopup;
    private static boolean newFileFocus;
    private static final ImString newFolderBuffer = new ImString(256);
    private static boolean showNewFolderPopup;
    private static boolean newFolderFocus;
    private static final ImString renameBuffer = new ImString(256);
    private static Path renameTarget;
    private static boolean showRenamePopup;
    private static boolean renameFocus;
    private static Path deleteTarget;
    private static boolean showDeleteConfirm;
    private static List<String> deletePreview = new ArrayList<>();
    private static int deletePreviewTotal;
    private static Path propsTarget;
    private static boolean showPropsPopup;
    private static long propsDirSize = -1;

    private static final SimpleDateFormat DT_FMT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");

    // ---- 快捷键支持 ----
    private static Path contextTarget;              // 最近右键的文件/目录
    private static float rectX, rectY, rectW, rectH; // 浏览器屏幕矩形

    public static boolean isCollapsed() {
        return collapsed;
    }

    public static void init() {
        scriptsDir = Paths.get("config", "morescript", "scripts").toAbsolutePath();
        defaultDir = scriptsDir.resolve("default");
        try {
            Files.createDirectories(defaultDir);
        } catch (IOException ignored) {
        }
        if (selectedDir == null) selectedDir = scriptsDir;
    }

    public static Path getScriptsDir() {
        return scriptsDir;
    }

    /** 显示用相对路径（相对脚本根目录）；根目录本身返回根名。 */
    private static String relativePath(Path p) {
        try {
            String rel = scriptsDir.relativize(p).toString();
            if (rel.isEmpty()) {
                return p.getFileName() != null ? p.getFileName().toString() : p.toString();
            }
            return rel;
        } catch (Exception e) {
            return p.toString();
        }
    }

    public static void refresh() {
        lastScanTime = 0;
    }

    /** 每 2 秒节流重扫脚本目录（新文件自动出现），手动刷新立即生效。 */
    private static void ensureScanned() {
        long now = System.currentTimeMillis();
        if (now - lastScanTime < SCAN_INTERVAL_MS) return;
        lastScanTime = now;
        cachedFiles.clear();
        scan(scriptsDir);
    }

    private static void scan(Path dir) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path p : stream) {
                if (Files.isDirectory(p)) {
                    cachedFiles.add(p);
                    scan(p);
                } else if (p.toString().endsWith(".lua")) {
                    cachedFiles.add(p);
                }
            }
        } catch (IOException ignored) {
        }
    }

    // ==================== 剪贴板 ====================

    private static void clipboardCopy(Path p) {
        clipboardPath = p;
        clipboardIsCut = false;
        MoreScriptIDE.addOutput(I18n.get("ide.copied", p.getFileName()));
    }

    private static void clipboardCut(Path p) {
        clipboardPath = p;
        clipboardIsCut = true;
        MoreScriptIDE.addOutput(I18n.get("ide.cutted", p.getFileName()));
    }

    private static void clipboardPaste(Path targetDir) {
        if (clipboardPath == null) return;
        Path src = clipboardPath;
        Path dest = targetDir.resolve(src.getFileName());
        try {
            if (Files.exists(dest)) {
                MoreScriptIDE.addOutput(I18n.get("ide.paste_exists", dest.getFileName()));
                return;
            }
            if (clipboardIsCut) {
                Files.move(src, dest, StandardCopyOption.REPLACE_EXISTING);
                clipboardPath = null;
            } else {
                if (Files.isDirectory(src)) {
                    copyRecursively(src, dest);
                } else {
                    Files.copy(src, dest);
                }
            }
            MoreScriptIDE.addOutput(I18n.get("ide.paste_done", dest.getFileName()));
            refresh();
        } catch (IOException e) {
            MoreScriptIDE.addOutput(I18n.get("ide.paste_failed", e.getMessage()));
        }
    }

    private static void copyRecursively(Path src, Path dest) throws IOException {
        Files.createDirectories(dest);
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(src)) {
            for (Path child : stream) {
                Path target = dest.resolve(child.getFileName());
                if (Files.isDirectory(child)) {
                    copyRecursively(child, target);
                } else {
                    Files.copy(child, target);
                }
            }
        }
    }

    /** 递归删除文件/目录（含非空目录）。 */
    private static void deleteRecursively(Path target) throws IOException {
        if (Files.isDirectory(target)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(target)) {
                for (Path child : stream) {
                    deleteRecursively(child);
                }
            }
        }
        Files.delete(target);
    }

    /** 预计算删除影响范围：收集条目数 + 前若干条相对路径（限制列表长度）。 */
    private static void prepareDeletePreview(Path target) {
        deletePreview = new ArrayList<>();
        deletePreviewTotal = collectRecursive(target, deletePreview, 16);
    }

    /** 递归统计条目数，并收集前 limit 条相对路径。返回总条目数（含 target 自身）。 */
    private static int collectRecursive(Path p, List<String> out, int limit) {
        int count = 1;
        if (out.size() < limit) {
            out.add(relativePath(p));
        }
        if (Files.isDirectory(p)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(p)) {
                for (Path child : stream) {
                    count += collectRecursive(child, out, limit);
                }
            } catch (IOException ignored) {
            }
        }
        return count;
    }

    // ==================== 菜单辅助 ====================

    /** 计算一组标签的最大宽度（菜单右对齐快捷键用）。 */
    private static float menuLabelWidth(String... labels) {
        float w = 0;
        for (String l : labels) {
            w = Math.max(w, ImGui.calcTextSize(l).x);
        }
        return w;
    }

    /** 渲染带右对齐快捷键的菜单项，返回是否点击。 */
    private static boolean menuSelect(String label, String hint, float labelW) {
        boolean clicked = ImGui.selectable(label, false);
        ImGui.sameLine(labelW + 24);
        ImGui.textDisabled(hint);
        return clicked;
    }

    /**
     * 开始右键弹窗，并套上"淡入 + 滑入 + 条目错峰"过渡。
     *
     * <p>这是全项目右键菜单的唯一入口（文件行、目录、根空白区三处都走这里），
     * 所以动画只加在这一处即可覆盖所有右键栏。
     *
     * <p><b>键用 {@code ImGui.getID(id)}</b>：右键菜单是匿名弹窗，标签里带路径，
     * 直接用字符串会把每个文件各记成一笔动画账。
     *
     * <p>调用点必须在渲染完菜单项、{@code endPopup()} 之前调用 {@link #endCtx()} 收尾
     * （它负责 pop 掉这里压入的 Alpha）。
     */
    private static boolean beginCtx(String id) {
        String key = "ctx#" + ImGui.getID(id);
        if (!ImGui.beginPopupContextItem(id)) {
            // 没打开 → 清账。不清的话下次打开时 start 还是旧值、进度直接算成 1，
            // 表现为"第二次右键就没有动画了"。
            MsAnim.closed(key);
            return false;
        }
        ctxKey = key;
        ctxProgress = MsAnim.popupOpen(key);
        return true;
    }

    /** 与 {@link #beginCtx} 配对：在 {@code endPopup()} 之前调用。 */
    private static void endCtx() {
        if (ctxKey != null) {
            MsAnim.popupEnd(ctxKey);
            ctxKey = null;
        }
    }

    /** 当前打开的右键菜单动画键；null 表示没有菜单在渲染。 */
    private static String ctxKey;
    /** 当前菜单的动画进度，供条目错峰使用。 */
    private static float ctxProgress = 1f;

    // ==================== 渲染 ====================

    public static void render(float width) {
        render(width, !collapsed, collapsed ? 0f : 1f);
    }

    /**
     * @param width        当前动画宽度（收起过程中是连续值，不是 0/32 两档）
     * @param drawContent  false 表示宽度已放不下内容：只画"展开按钮"这一个附着控件，
     *                     不画文件列表
     * @param expand       展开度 0..1（来自折叠动画）。用于内容与"展开按钮"的**交叉淡入淡出** ——
     *                     少了它，收起/展开时按钮与内容之间会是一次硬切换，
     *                     看起来像界面闪了一下，动画的连续感就断了。
     */
    public static void render(float width, boolean drawContent, float expand) {
        rectX = ImGui.getWindowPosX();
        rectY = ImGui.getWindowPosY();
        rectW = ImGui.getWindowWidth();
        rectH = ImGui.getWindowHeight();

        if (!drawContent) {
            // 折叠态:无边框容器,只保留一个展开按钮附着在侧边
            if (ImGui.beginChild("##CollapsedBrowser", width, 0, false)) {
                // 展开按钮随展开度淡出：展开过程中它与内容交叉过渡，而不是"啪"地消失
                float buttonAlpha = 1f - Math.max(0f, Math.min(1f, expand));
                boolean pushed = buttonAlpha < 0.99f && MsAnim.applyAlpha(Math.max(0.05f, buttonAlpha));
                try {
                    if (ImGui.button("»")) {
                        collapsed = false;
                    }
                    if (ImGui.isItemHovered()) {
                        ImGuiSafe.setTooltip(I18n.get("filebrowser.expand"));
                    }
                } finally {
                    if (pushed) MsAnim.popAlpha();
                }
            }
            ImGui.endChild();
            return;
        }

        // 内容整体随展开度淡入淡出 —— 收起时逐渐变暗，展开时逐渐变亮，
        // 与宽度动画同步。下限 0.2 而不是 0：完全透明的内容仍在占位，
        // 会让动画最后几帧出现"空的一块"，反而更突兀。
        float contentAlpha = 0.2f + 0.8f * Math.max(0f, Math.min(1f, expand));
        boolean alphaPushed = contentAlpha < 0.99f && MsAnim.applyAlpha(contentAlpha);
        try {
        if (ImGui.button("« ")) {
            collapsed = true;
        }
        if (ImGui.isItemHovered()) {
            ImGuiSafe.setTooltip(I18n.get("filebrowser.collapse"));
        }
        ImGui.sameLine();
        ImGuiSafe.text(" ");
        ImGui.sameLine();
        if (ImGui.button(I18n.get("filebrowser.refresh"))) {
            refresh();
        }

        // 原本是"普通文字 + 裸 Separator()"两行；合并成一个带标签的分节标题，
        // 既少一行、又把"文件"读成一个分组（DCC 的信息层级做法）。
        ImGui.separatorText(I18n.get("filebrowser.files"));

        ensureScanned();
        if (ImGui.beginChild("##FileList", 0, 0, false)) {
            renderDir(scriptsDir);
            // 文件列表底部空白区：右键提供根级操作（新建文件/文件夹/粘贴）
            float availW = ImGui.getContentRegionAvailX();
            float availH = ImGui.getContentRegionAvailY();
            ImGui.invisibleButton("##rootArea", Math.max(20, availW), Math.max(20, availH));
            if (beginCtx("##rootCtx")) {
                renderDirMenu(scriptsDir, true);
                endCtx();
                ImGui.endPopup();
            }
        }
        ImGui.endChild();

        renderClipboardBar();
        } finally {
            // 内容淡入淡出用的 Alpha 在这里成对弹掉。
            // finally 保证渲染途中抛异常也不会漏 pop —— 漏了的后果是整个界面永久半透明。
            if (alphaPushed) MsAnim.popAlpha();
        }
    }

    /**
     * 文件浏览器快捷键(鼠标位于浏览器区域内且存在最近右键目标时生效):
     * Ctrl+C/X/V 复制/剪切/粘贴、F2 重命名、Del 删除、Alt+Enter 属性。
     * 处理后吞掉本帧按键,避免编辑器同帧重复处理(Del 删字符、Ctrl+C 复制文本等)。
     */
    public static void handleShortcuts() {
        if (contextTarget == null) return;
        var mp = ImGui.getIO().getMousePos();
        if (mp.x < rectX || mp.x > rectX + rectW || mp.y < rectY || mp.y > rectY + rectH) return;

        boolean handled = false;
        boolean ctrl = ImGui.getIO().getKeyCtrl();
        boolean alt = ImGui.getIO().getKeyAlt();
        if (ctrl && ImGui.isKeyPressed(ImGuiKey.C)) {
            clipboardCopy(contextTarget);
            handled = true;
        } else if (ctrl && ImGui.isKeyPressed(ImGuiKey.X)) {
            clipboardCut(contextTarget);
            handled = true;
        } else if (ctrl && ImGui.isKeyPressed(ImGuiKey.V)) {
            clipboardPaste(shortcutPasteDir());
            handled = true;
        } else if (ImGui.isKeyPressed(ImGuiKey.F2)) {
            renameTarget = contextTarget;
            renameBuffer.set(contextTarget.getFileName().toString());
            showRenamePopup = true;
            handled = true;
        } else if (ImGui.isKeyPressed(ImGuiKey.Delete)) {
            deleteTarget = contextTarget;
            prepareDeletePreview(contextTarget);
            showDeleteConfirm = true;
            handled = true;
        } else if (alt && ImGui.isKeyPressed(ImGuiKey.Enter)) {
            propsTarget = contextTarget;
            propsDirSize = -1;
            showPropsPopup = true;
            handled = true;
        }

        if (handled) {
            suppressKeysThisFrame();
        }
    }

    /** 粘贴目标:目录用自身,文件用其父目录。 */
    private static Path shortcutPasteDir() {
        if (Files.isDirectory(contextTarget)) return contextTarget;
        var parent = contextTarget.getParent();
        return parent != null ? parent : scriptsDir;
    }

    /** 吞掉本帧所有按键(写入 io KeysData),阻止编辑器同帧重复处理。 */
    private static void suppressKeysThisFrame() {
        try {
            ImGuiKeyData[] keys = ImGui.getIO().getKeysData();
            for (int i = 0; i < keys.length; i++) {
                if (keys[i].getDown() && keys[i].getDownDurationPrev() < 0) {
                    keys[i].setDown(false);
                    keys[i].setDownDuration(-1);
                    keys[i].setDownDurationPrev(-1);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 渲染弹窗。必须在主窗口上下文（非 child）调用——
     * 弹窗在 child 内打开会破坏窗口栈导致 endChild 断言。
     */
    public static void renderPopups() {
        renderNewFilePopup();
        renderNewFolderPopup();
        renderRenamePopup();
        renderDeleteConfirm();
        renderPropsPopup();
    }

    private static void renderClipboardBar() {
        if (clipboardPath == null) return;
        ImGui.separator();
        ImGuiSafe.textDisabled(I18n.get("ide.clipboard_bar", clipboardPath.getFileName())
            + (clipboardIsCut ? I18n.get("ide.clipboard_cut_suffix") : ""));
        ImGui.sameLine();
        if (ImGui.smallButton("x##clearClip")) {
            clipboardPath = null;
        }
    }

    /** 递归渲染目录树（基于缓存快照），含文件/目录右键菜单。 */
    private static void renderDir(Path dir) {
        List<Path> subDirs = new ArrayList<>();
        List<Path> luaFiles = new ArrayList<>();
        for (Path p : cachedFiles) {
            Path parent = p.getParent();
            if (parent == null || !parent.equals(dir)) continue;
            if (Files.isDirectory(p)) {
                subDirs.add(p);
            } else if (p.toString().endsWith(".lua")) {
                luaFiles.add(p);
            }
        }
        subDirs.sort(Comparator.comparing(p -> p.getFileName().toString()));
        luaFiles.sort(Comparator.comparing(p -> p.getFileName().toString()));

        for (Path d : subDirs) {
            boolean open = ImGui.treeNodeEx(d.getFileName().toString() + "##d_" + d, ImGuiTreeNodeFlags.DefaultOpen);
            // tooltip / 右键菜单必须紧跟节点提交（子节点渲染前），否则绑定到子树末尾 item
            if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(relativePath(d));
            if (ImGui.isItemClicked()) selectedDir = d;
            if (ImGui.isItemClicked(1)) contextTarget = d;
            if (beginCtx("##dirCtx_" + d)) {
                renderDirMenu(d, false);
                endCtx();
                ImGui.endPopup();
            }
            if (open) {
                renderDir(d);
                ImGui.treePop();
            }
        }

        for (Path f : luaFiles) {
            boolean isSelected = MoreScriptIDE.getCurrentFile() != null
                && MoreScriptIDE.getCurrentFile().toAbsolutePath().equals(f.toAbsolutePath());
            if (ImGui.selectable(f.getFileName().toString() + "##f_" + f, isSelected)) {
                MoreScriptIDE.openFile(f);
                selectedDir = dir;
            }
            // 选中行左侧 2px 橙条：DCC 的通用语言，把"橙色只表达当前"落在信息量最大的位置，
            // 而且橙色面积只有 2px×行高，不会破坏整体灰阶。
            // 必须紧跟 selectable 提交（此时 getItemRect* 才是该行），且要夹到内容区左边缘。
            if (isSelected) {
                float stripeX = Math.max(ImGui.getItemRectMinX(), ImGui.getWindowPosX() + 1f);
                ImGui.getWindowDrawList().addRectFilled(
                    stripeX, ImGui.getItemRectMinY(),
                    stripeX + 2f, ImGui.getItemRectMaxY(),
                    MsTheme.argb(MsTheme.ACCENT));
            }
            if (ImGui.isItemClicked(1)) contextTarget = f;
            if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(relativePath(f));
            if (beginCtx("##fileCtx_" + f)) {
                renderFileMenu(f);
                endCtx();
                ImGui.endPopup();
            }
        }
    }

    /** 目录/根节点右键菜单（Windows 风格：分组 + 快捷键）。 */
    private static void renderDirMenu(Path d, boolean isRoot) {
        float lw = menuLabelWidth(
            I18n.get("ide.new"), I18n.get("ide.paste"), I18n.get("ide.copy"),
            I18n.get("ide.cut"), I18n.get("ide.rename"), I18n.get("ide.delete"),
            I18n.get("ide.properties"));

        if (ImGui.beginMenu(I18n.get("ide.new"))) {
            if (ImGui.menuItem(I18n.get("ide.new_script_file"))) {
                selectedDir = d;
                newFileNameBuffer.set("");
                showNewFilePopup = true;
            }
            if (ImGui.menuItem(I18n.get("ide.new_folder"))) {
                selectedDir = d;
                newFolderBuffer.set("");
                showNewFolderPopup = true;
            }
            ImGui.endMenu();
        }
        ImGui.separator();

        int pasteFlags = clipboardPath == null ? ImGuiSelectableFlags.Disabled : ImGuiSelectableFlags.None;
        if (ImGui.selectable(I18n.get("ide.paste"), false, pasteFlags)) {
            clipboardPaste(d);
            ImGui.closeCurrentPopup();
        }
        ImGui.sameLine(lw + 24);
        ImGui.textDisabled("Ctrl+V");
        if (ImGui.selectable(I18n.get("ide.copy"), false)) {
            clipboardCopy(d);
            ImGui.closeCurrentPopup();
        }
        ImGui.sameLine(lw + 24);
        ImGui.textDisabled("Ctrl+C");
        if (ImGui.selectable(I18n.get("ide.cut"), false)) {
            clipboardCut(d);
            ImGui.closeCurrentPopup();
        }
        ImGui.sameLine(lw + 24);
        ImGui.textDisabled("Ctrl+X");
        ImGui.separator();
        if (ImGui.selectable(I18n.get("ide.rename"), false)) {
            renameTarget = d;
            renameBuffer.set(d.getFileName().toString());
            showRenamePopup = true;
            ImGui.closeCurrentPopup();
        }
        ImGui.sameLine(lw + 24);
        ImGui.textDisabled("F2");
        if (ImGui.selectable(I18n.get("ide.delete"), false)) {
            deleteTarget = d;
            prepareDeletePreview(d);
            showDeleteConfirm = true;
            ImGui.closeCurrentPopup();
        }
        ImGui.sameLine(lw + 24);
        ImGui.textDisabled("Del");
        if (ImGui.selectable(I18n.get("ide.properties"), false)) {
            propsTarget = d;
            propsDirSize = -1;
            showPropsPopup = true;
            ImGui.closeCurrentPopup();
        }
        ImGui.sameLine(lw + 24);
        ImGui.textDisabled("Alt+Enter");
    }

    /** 文件右键菜单（Windows 风格：分组 + 快捷键）。 */
    private static void renderFileMenu(Path f) {
        float lw = menuLabelWidth(
            I18n.get("ide.copy"), I18n.get("ide.cut"),
            I18n.get("ide.rename"), I18n.get("ide.delete"), I18n.get("ide.properties"));

        if (ImGui.selectable(I18n.get("ide.copy"), false)) {
            clipboardCopy(f);
            ImGui.closeCurrentPopup();
        }
        ImGui.sameLine(lw + 24);
        ImGui.textDisabled("Ctrl+C");
        if (ImGui.selectable(I18n.get("ide.cut"), false)) {
            clipboardCut(f);
            ImGui.closeCurrentPopup();
        }
        ImGui.sameLine(lw + 24);
        ImGui.textDisabled("Ctrl+X");
        ImGui.separator();
        if (ImGui.selectable(I18n.get("ide.rename"), false)) {
            renameTarget = f;
            renameBuffer.set(f.getFileName().toString());
            showRenamePopup = true;
            ImGui.closeCurrentPopup();
        }
        ImGui.sameLine(lw + 24);
        ImGui.textDisabled("F2");
        if (ImGui.selectable(I18n.get("ide.delete"), false)) {
            deleteTarget = f;
            prepareDeletePreview(f);
            showDeleteConfirm = true;
            ImGui.closeCurrentPopup();
        }
        ImGui.sameLine(lw + 24);
        ImGui.textDisabled("Del");
        if (ImGui.selectable(I18n.get("ide.properties"), false)) {
            propsTarget = f;
            propsDirSize = -1;
            showPropsPopup = true;
            ImGui.closeCurrentPopup();
        }
        ImGui.sameLine(lw + 24);
        ImGui.textDisabled("Alt+Enter");
    }

    // ==================== 弹窗 ====================

    private static void renderNewFilePopup() {
        if (showNewFilePopup) {
            showNewFilePopup = false;
            newFileFocus = true;
            ImGui.openPopup("##NewScriptPopup");
        }
        if (ImGui.beginPopup("##NewScriptPopup")) {
            ImGuiSafe.text(I18n.get("filebrowser.new_script"));
            if (selectedDir != null) {
                ImGuiSafe.textDisabled(relativePath(selectedDir));
            }
            ImGui.separator();
            ImGuiSafe.text(I18n.get("filebrowser.filename"));
            if (newFileFocus) {
                ImGui.setKeyboardFocusHere();
                newFileFocus = false;
            }
            ImGui.inputText("##NewFileName", newFileNameBuffer);
            if ((ImGui.isKeyPressed(ImGuiKey.Enter) || ImGui.button(I18n.get("filebrowser.create")))) {
                createNewFile();
                ImGui.closeCurrentPopup();
            }
            ImGui.sameLine();
            if (ImGui.button(I18n.get("filebrowser.cancel"))) {
                ImGui.closeCurrentPopup();
            }
            ImGui.endPopup();
        }
    }

    private static void createNewFile() {
        String name = newFileNameBuffer.get().trim();
        if (name.isEmpty()) return;
        if (!name.endsWith(".lua")) {
            name += ".lua";
        }
        Path targetDir = selectedDir != null ? selectedDir : defaultDir;
        try {
            Files.createDirectories(targetDir);
            Path newFile = targetDir.resolve(name);
            if (Files.exists(newFile)) {
                MoreScriptIDE.addOutput(I18n.get("ide.paste_exists", name));
                return;
            }
            Files.writeString(newFile, "");
            MoreScriptIDE.openFile(newFile);
            refresh();
        } catch (IOException e) {
            MoreScriptIDE.addOutput(I18n.get("filebrowser.create_failed", e.getMessage()));
        }
    }

    private static void renderNewFolderPopup() {
        if (showNewFolderPopup) {
            showNewFolderPopup = false;
            newFolderFocus = true;
            ImGui.openPopup("##NewFolderPopup");
        }
        if (ImGui.beginPopup("##NewFolderPopup")) {
            ImGuiSafe.text(I18n.get("ide.new_folder"));
            ImGui.separator();
            ImGuiSafe.text(I18n.get("ide.folder_name"));
            if (newFolderFocus) {
                ImGui.setKeyboardFocusHere();
                newFolderFocus = false;
            }
            ImGui.inputText("##NewFolderName", newFolderBuffer);
            if (ImGui.isKeyPressed(ImGuiKey.Enter) || ImGui.button(I18n.get("ide.confirm"))) {
                String name = newFolderBuffer.get().trim();
                if (!name.isEmpty()) {
                    Path targetDir = selectedDir != null ? selectedDir : scriptsDir;
                    try {
                        Path newDir = targetDir.resolve(name);
                        if (Files.exists(newDir)) {
                            MoreScriptIDE.addOutput(I18n.get("ide.paste_exists", name));
                        } else {
                            Files.createDirectory(newDir);
                            refresh();
                        }
                    } catch (IOException e) {
                        MoreScriptIDE.addOutput(I18n.get("ide.create_dir_failed", e.getMessage()));
                    }
                }
                ImGui.closeCurrentPopup();
            }
            ImGui.sameLine();
            if (ImGui.button(I18n.get("filebrowser.cancel"))) {
                ImGui.closeCurrentPopup();
            }
            ImGui.endPopup();
        }
    }

    private static void renderRenamePopup() {
        if (showRenamePopup) {
            showRenamePopup = false;
            renameFocus = true;
            ImGui.openPopup("##RenamePopup");
        }
        if (ImGui.beginPopup("##RenamePopup")) {
            ImGuiSafe.text(I18n.get("ide.rename"));
            if (renameFocus) {
                ImGui.setKeyboardFocusHere();
                renameFocus = false;
            }
            ImGui.inputText("##RenameInput", renameBuffer);
            if (ImGui.isKeyPressed(ImGuiKey.Enter) || ImGui.button(I18n.get("ide.confirm"))) {
                String newName = renameBuffer.get().trim();
                if (renameTarget != null && !newName.isEmpty()) {
                    try {
                        Path dest = renameTarget.resolveSibling(newName);
                        if (Files.exists(dest)) {
                            MoreScriptIDE.addOutput(I18n.get("ide.rename_failed", newName + " (exists)"));
                        } else {
                            Files.move(renameTarget, dest);
                            renameTarget = null;
                            refresh();
                        }
                    } catch (IOException e) {
                        MoreScriptIDE.addOutput(I18n.get("ide.rename_failed", e.getMessage()));
                    }
                }
                ImGui.closeCurrentPopup();
            }
            ImGui.sameLine();
            if (ImGui.button(I18n.get("filebrowser.cancel"))) {
                renameTarget = null;
                ImGui.closeCurrentPopup();
            }
            ImGui.endPopup();
        }
    }

    private static void renderDeleteConfirm() {
        if (showDeleteConfirm) {
            showDeleteConfirm = false;
            ImGui.openPopup("##DeleteConfirm");
        }
        if (ImGui.beginPopup("##DeleteConfirm")) {
            ImGuiSafe.text(I18n.get("ide.delete_confirm", deleteTarget == null ? "?" : deleteTarget.getFileName().toString()));
            if (deletePreviewTotal > 0) {
                ImGui.separator();
                ImGuiSafe.text(I18n.get("ide.delete_affects", deletePreviewTotal));
                for (String s : deletePreview) {
                    ImGuiSafe.textDisabled("  " + s);
                }
                if (deletePreview.size() < deletePreviewTotal) {
                    ImGuiSafe.textDisabled("... " + I18n.get("ide.delete_more", deletePreviewTotal - deletePreview.size()));
                }
            }
            ImGui.separator();
            ImGui.setItemDefaultFocus();
            if (ImGui.button(I18n.get("filebrowser.cancel"))) {
                deleteTarget = null;
                ImGui.closeCurrentPopup();
            }
            ImGui.sameLine();
            MsTheme.pushDangerButton();
            if (ImGui.button(I18n.get("ide.delete"))) {
                try {
                    deleteRecursively(deleteTarget);
                    refresh();
                } catch (IOException e) {
                    MoreScriptIDE.addOutput(I18n.get("ide.delete_failed", e.getMessage()));
                }
                deleteTarget = null;
                ImGui.closeCurrentPopup();
            }
            MsTheme.popDangerButton();
            ImGui.endPopup();
        }
    }

    private static void renderPropsPopup() {
        if (showPropsPopup) {
            showPropsPopup = false;
            ImGui.openPopup("##PropsPopup");
        }
        if (ImGui.beginPopup("##PropsPopup")) {
            if (propsTarget != null) {
                ImGuiSafe.text(I18n.get("ide.properties") + " - " + propsTarget.getFileName());
                ImGui.separator();
                try {
                    boolean isDir = Files.isDirectory(propsTarget);
                    ImGuiSafe.text(I18n.get("ide.type") + ": " + (isDir
                        ? I18n.get("ide.type_folder") : I18n.get("ide.type_file")));
                    ImGuiSafe.text(I18n.get("ide.path") + ": " + propsTarget);
                    if (isDir) {
                        int count = 0;
                        try (DirectoryStream<Path> stream = Files.newDirectoryStream(propsTarget)) {
                            for (Path ignored : stream) count++;
                        }
                        ImGuiSafe.text(I18n.get("ide.entries") + ": " + count);
                        if (propsDirSize < 0) {
                            if (ImGui.button(I18n.get("ide.calc_size"))) {
                                propsDirSize = dirSize(propsTarget);
                            }
                        } else {
                            ImGuiSafe.text(I18n.get("ide.total_size") + ": " + formatSize(propsDirSize));
                        }
                    } else {
                        ImGuiSafe.text(I18n.get("ide.size") + ": " + formatSize(Files.size(propsTarget)));
                    }
                    ImGuiSafe.text(I18n.get("ide.modified") + ": " + DT_FMT.format(new Date(Files.getLastModifiedTime(propsTarget).toMillis())));
                    ImGuiSafe.text(I18n.get("ide.readonly") + ": " + (Files.isWritable(propsTarget) ? I18n.get("ide.no") : I18n.get("ide.yes")));
                    ImGuiSafe.text(I18n.get("ide.hidden") + ": " + (Files.isHidden(propsTarget) ? I18n.get("ide.yes") : I18n.get("ide.no")));
                } catch (IOException e) {
                    ImGuiSafe.textDisabled(e.getMessage());
                }
            }
            ImGui.separator();
            if (ImGui.button(I18n.get("filebrowser.cancel"))) {
                propsTarget = null;
                ImGui.closeCurrentPopup();
            }
            ImGui.endPopup();
        }
    }

    private static long dirSize(Path dir) {
        long[] total = {0};
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path p : stream) {
                if (Files.isDirectory(p)) {
                    total[0] += dirSize(p);
                } else {
                    total[0] += Files.size(p);
                }
            }
        } catch (IOException ignored) {
        }
        return total[0];
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        return String.format("%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
