package com.theorem.ide;
 
import com.moulberry.axiom.editor.EditorUI;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.extension.texteditor.TextEditor;
import imgui.moulberry92.extension.texteditor.TextEditorLanguage;
import imgui.moulberry92.flag.ImGuiCol;

public class ScriptEditor {

    private final TextEditor editor;
    private String lastContent = "";
    private boolean dirty = false;
    private int lineCount = 1;
    private int col = 1;

    public ScriptEditor() {
        this.editor = new TextEditor();
        this.editor.setLanguage(TextEditorLanguage.Lua());
        this.editor.setShowWhitespacesEnabled(false);
        this.editor.setTabSize(4);
        this.editor.setAutoIndentEnabled(true);
        this.editor.setDarkPalette();
        this.editor.setShowLineNumbersEnabled(true);
    }

    public boolean setContent(String content) {
        editor.setText(content != null ? content : "");
        lastContent = content != null ? content : "";
        dirty = false;
        updateCursorInfo();
        return true;
    }

    public String getContent() { return editor.getText(); }
    public boolean isDirty() { return dirty; }
    public void markClean() { dirty = false; }
    public void setDirty(boolean d) { dirty = d; }
    public int getLineCount() { return lineCount; }
    public int getCol() { return col; }

    /** 打开内置查找/替换窗口（TextEditor 能力透传）。 */
    public void openFindReplace() {
        editor.openFindReplaceWindow();
    }

    // ---- 补全 / 错误导航透传 ----

    /** 当前光标位置（line 从 0 开始）。 */
    public imgui.moulberry92.extension.texteditor.TextEditorCursorPosition getCursorPos() {
        var p = new imgui.moulberry92.extension.texteditor.TextEditorCursorPosition();
        editor.getCurrentCursorPosition(p);
        return p;
    }

    public String getLineText(int line) {
        return editor.getLineText(line);
    }

    /** 用文本替换指定区间（补全插入用）。 */
    public void replaceSection(int line1, int col1, int line2, int col2, String text) {
        editor.replaceSectionText(line1, col1, line2, col2, text);
    }

    /** 选中指定区间（配合 replaceTextInCurrentCursor 使用）。 */
    public void selectRegion(int line1, int col1, int line2, int col2) {
        editor.selectRegion(line1, col1, line2, col2);
    }

    /** 在当前光标处插入/替换文本（替换选中区；补全字符代理输入用）。 */
    public void replaceTextInCurrentCursor(String text) {
        editor.replaceTextInCurrentCursor(text);
    }

    /** 设置光标位置（行/列从 0 开始）。 */
    public void setCursor(int line, int col) {
        editor.setCursor(line, col);
    }

    /** 滚动到指定行并选中（错误导航）。 */
    public void gotoLine(int line) {
        editor.scrollToLine(line, 0);
        editor.selectLine(line);
    }

    /** 添加/清除行标记（错误导航）。 */
    public void addMarker(int line, int col, int len, String tooltip) {
        editor.addMarker(line, col, len, tooltip);
    }

    public void clearMarkers() {
        editor.clearMarkers();
    }

    private void updateCursorInfo() {
        String text = editor.getText();
        int lines = 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') lines++;
        }
        lineCount = Math.max(lines, 1);
    }

    public void render() {
        float availW = ImGui.getContentRegionAvailX();
        float availH = Math.max(60, ImGui.getContentRegionAvailY() - 8);

        // 原先这里写死 FrameBg 想把编辑器压暗，但下面 beginChild(..., true) 的背景
        // 由 ImGuiCol.ChildBg 决定，FrameBg 对它**不生效** —— 等于白写。
        // 现在交给 TheoremTheme 作用域：ChildBg 就是"凹陷内容层"，编辑器自然是最暗的一层。
        if (ImGui.beginChild("##EditorPane", 0, availH, true)) {

            if (EditorUI.monospace != null) {
                ImGui.pushFont(EditorUI.monospace, EditorUI.monospace.getLegacySize());
            }

            editor.render("##ScriptEditor");

            if (EditorUI.monospace != null) {
                ImGui.popFont();
            }

        }
        ImGui.endChild();

        String current = editor.getText();
        if (!current.equals(lastContent)) {
            dirty = true;
            lastContent = current;
        }
        updateCursorInfo();
    }
}
