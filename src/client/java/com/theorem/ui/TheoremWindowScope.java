package com.theorem.ui;

import com.theorem.i18n.I18n;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.ImGuiViewport;
import imgui.moulberry92.flag.ImGuiCond;
import imgui.moulberry92.flag.ImGuiWindowFlags;

/**
 * 工具窗口的渲染包装（Theorem UI 范式的核心）。
 *
 * <h2>它替你做了什么</h2>
 * 一次 {@link #frame} 调用完成下面全部事情，而且**每件都踩过坑**：
 * <ol>
 *   <li><b>开窗淡入</b>（{@link TheoremAnim#open} / {@link TheoremAnim#beginWindowFade} /
 *       {@link TheoremAnim#applyAlpha}）：窗口出现不再"啪"地一下。</li>
 *   <li><b>Alpha 的 push/pop 配对放在 finally</b>：渲染途中抛异常也不会漏 pop。
 *       漏了的后果是整个界面永久半透明，且极难定位。</li>
 *   <li><b>尺寸记忆</b>：{@code setNextWindowSize} 用 {@code FirstUseEver}，
 *       用户拖过的尺寸在重开时保留。传 0 表示不设（由内容决定）。
 *       若历史记录超出当前视口（例如 1209×783 被带到 856×519 的窗口），Begin 后由
 *       {@link #clampWindowToViewport()} 只在越界时夹回视口工作区，正常记忆不受影响。</li>
 *   <li><b>标题与 ID 分离</b>：标题是本地化文本，会随语言变化；
 *       若不显式引入 {@code ###id}，ImGui 会用标题当窗口 ID ——
 *       于是**切换语言后窗口的位置/尺寸记忆全部丢失**（表现为"换个语言窗口就跑回中间"）。
 *       这里强制把 {@code ###key} 拼在标题后。</li>
 *   <li><b>主题作用域</b>：先取当前作用域状态；只在**没有人**为它压过时才自己压一层，
 *       结束后严格弹回相同数量，不会重复压栈也不会多弹。</li>
 * </ol>
 *
 * <h2>用法</h2>
 * <pre>
 *   TheoremWindowScope.frame(STATE, I18n.get("menu.blueprint_setup"), 980f, 640f, () -> {
 *       // 只写内容；起作用的是"在标题栏之内"的这段
 *   });
 * </pre>
 *
 * <h2>⚠️ 顶层窗口不得嵌套在别的 begin/end 之内</h2>
 * 这是本项目已踩过的坑：嵌套会层级翻转、整个界面闪烁且控件点不动。
 * 本类只应在上层窗口循环（{@code EditorUIRenderMixin}）里直接调用。
 */
public final class TheoremWindowScope {

    private TheoremWindowScope() {}

    /**
     * 渲染一个带开合动画与主题作用域的顶层窗口。
     *
     * @param state  窗口状态（见 {@link TheoremWindowState}）
     * @param title  已本地化的标题（本方法会自动附加 {@code ###key} 作为稳定 ID）
     * @param body   窗口内容；**只在窗口可见且未被折叠时**执行
     */
    public static void frame(TheoremWindowState state, String title, Runnable body) {
        frame(state, title, 0f, 0f, 0, body);
    }

    /**
     * 同上，并指定首次出现的尺寸。
     *
     * @param w 宽度；{@code <= 0} 表示不设（由内容决定）
     * @param h 高度；{@code <= 0} 表示不设
     */
    public static void frame(TheoremWindowState state, String title, float w, float h, Runnable body) {
        frame(state, title, w, h, 0, body);
    }

    /**
     * 完整形态。
     *
     * @param extraFlags 额外的 {@code ImGuiWindowFlags}；传 0 表示无
     */
    public static void frame(TheoremWindowState state, String title, float w, float h,
                             int extraFlags, Runnable body) {
        if (!state.isOpen()) {
            // 关窗时清掉动画账：不清的话下次打开时"开始时刻"还是很久以前的值，
            // 进度直接算成 1，表现为"第二次打开没有动画"。
            TheoremAnim.closed(state.key());
            return;
        }
        if (w > 0f && h > 0f) {
            ImGui.setNextWindowSize(w, h, ImGuiCond.FirstUseEver);
        }

        // 开窗淡入：①背景必须在 Begin 前设（setNextWindowBgAlpha 只对下一个窗口生效）
        float fade = TheoremAnim.open(state.key(), true);
        TheoremAnim.beginWindowFade(fade);

        // 标题 + 稳定 ID：`###` 之后的内容才是 ImGui 的窗口 ID，
        // 于是本地化标题改变不会让窗口"变成另一个窗口"（位置/尺寸记忆丢失）。
        String label = title + "###ms_" + state.key();

        if (!ImGui.begin(label, state.flag(), extraFlags)) {
            ImGui.end();                 // 折叠态也必须 end，否则窗口栈错乱
            return;
        }
        // 历史 imgui.ini 里的超大尺寸/越界位置在小窗口下不会自动收敛：只在越界时夹取。
        clampWindowToViewport();

        // 主题作用域：没人压过才自己压（幂等最外层），并记录是否由本方法压入。
        // 不能无条件压 —— 若上层已压，重复压会让样式栈多出一层、pop 数量错位。
        boolean pushedTheme = false;
        if (!TheoremTheme.isScoped()) {
            TheoremTheme.pushScoped();
            pushedTheme = true;
        }
        // 内容淡入：影响窗口内提交的一切（内容 + 背景 + 边框）
        boolean alphaPushed = TheoremAnim.applyAlpha(fade);

        try {
            body.run();
        } finally {
            // 顺序必须与压入相反，且都在 finally 里 —— 任一步抛异常都不能漏 pop。
            if (alphaPushed) TheoremAnim.popAlpha();
            if (pushedTheme) TheoremTheme.popScoped();
            ImGui.end();
        }
    }

    /**
     * Begin 成功之后调用：只在窗口尺寸/位置超出当前视口工作区时夹取。
     *
     * <p>背景：Axiom 的 ImGui 用 ini 记忆窗口布局；历史记录（如 1209×783）在 856×519
     * 窗口下不会被 ImGui 自动缩回，导致右侧/底部裁切。这里不覆盖用户的正常尺寸——只有
     * 越界才 SetWindowSize/SetWindowPos；工作区缺失（Work 尺寸无效）时退回 DisplaySize。
     * 保留窗口自身的最小尺寸约束（SetWindowSize 会经过 SizeConstraint），若视口比最小尺寸
     * 还小则物理上无法完全放入，交由滚动处理。
     */
    public static void clampWindowToViewport() {
        ImGuiViewport vp = ImGui.getWindowViewport();
        if (vp == null) return;
        float workX = vp.getWorkPosX();
        float workY = vp.getWorkPosY();
        float workW = vp.getWorkSizeX();
        float workH = vp.getWorkSizeY();
        if (!(workW > 1f && workH > 1f)) {
            workX = 0f;
            workY = 0f;
            workW = ImGui.getIO().getDisplaySizeX();
            workH = ImGui.getIO().getDisplaySizeY();
        }
        if (!(workW > 1f && workH > 1f)) return;
        final float margin = 2f;
        float availW = Math.max(1f, workW - 2f * margin);
        float availH = Math.max(1f, workH - 2f * margin);
        float posX = ImGui.getWindowPosX();
        float posY = ImGui.getWindowPosY();
        float sizeX = ImGui.getWindowSizeX();
        float sizeY = ImGui.getWindowSizeY();
        if (!(sizeX > 0f && sizeY > 0f)) return;

        float w = Math.min(sizeX, availW);
        float h = Math.min(sizeY, availH);
        if (w < sizeX - 0.5f || h < sizeY - 0.5f) {
            ImGui.setWindowSize(w, h);
            sizeX = ImGui.getWindowSizeX(); // 可能被窗口最小尺寸约束放大
            sizeY = ImGui.getWindowSizeY();
        }
        float minX = workX + margin;
        float minY = workY + margin;
        float x = Math.min(Math.max(posX, minX), Math.max(minX, workX + workW - margin - sizeX));
        float y = Math.min(Math.max(posY, minY), Math.max(minY, workY + workH - margin - sizeY));
        if (Math.abs(x - posX) > 0.5f || Math.abs(y - posY) > 0.5f) {
            ImGui.setWindowPos(x, y);
        }
    }

    /**
     * 带开合动画的模态/右键弹窗（{@link TheoremAnim#popupOpen} 的语义化包装）。
     *
     * <p>与 {@link #frame} 的区别：弹窗的位置由 ImGui 自己算（贴鼠标或条目），
     * 所以这里不做尺寸设置，只做"淡入 + 滑入"。
     *
     * <p>用法（注意 key 必须在 {@code Begin} 前后一致）：
     * <pre>
     *   String key = TheoremWindowScope.popupKey(id);
     *   TheoremAnim.beginAnim(key);
     *   if (ImGui.beginPopup(id)) {
     *       TheoremAnim.popupOpen(key);
     *       ... 内容 ...
     *       TheoremAnim.popupEnd(key);
     *       ImGui.endPopup();
     *   } else {
     *       TheoremAnim.closed(key);
     *   }
     * </pre>
     * 之所以不整体包成一个方法：ImGui 的弹窗 API 有
     * {@code beginPopup} / {@code beginPopupContextItem} / {@code beginPopupModal}
     * 多个入口，各自参数不同，包起来反而会比直接写更难读。
     * 这里只提供 {@link #popupKey} 保证 key 的生成方式统一（避免有人用标题当 key）。
     */
    public static String popupKey(String id) {
        return "popup#" + ImGui.getID(id);
    }

    /**
     * 分割线 + 分节标题的统一样式（范式化排版）。
     *
     * <p>为什么值得收进来：{@code separator()} 与 {@code separatorText()} 的粗细
     * 各自受 {@code ImGuiStyleVar.SeparatorSize} / {@code SeparatorTextBorderSize} 控制，
     * 而这两个值只在主题作用域里设过。若某个窗口忘了套作用域，
     * 它的分隔线就会比别的窗口细一半 —— 这种"只有一处不一样"的问题非常难发现。
     */
    public static void section(String i18nKey) {
        ImGui.separatorText(I18n.get(i18nKey));
    }
}
