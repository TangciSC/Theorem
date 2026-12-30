package com.theorem.ui;

import imgui.moulberry92.ImGui;
import imgui.moulberry92.type.ImBoolean;

/**
 * 工具窗口的开合状态（Theorem UI 范式的一部分）。
 *
 * <h2>为什么需要它</h2>
 * 原先每个工具窗口都自己写一遍：
 * <pre>
 *   private static final ImBoolean open = new ImBoolean(false);
 *   public static void open()  { open.set(true); }
 *   public static void close() { open.set(false); }
 *   public static boolean isOpen() { return open.get(); }
 *   public static void render() {
 *       if (!isOpen()) return;
 *       ImGui.setNextWindowSize(...);
 *       if (ImGui.begin(title, open)) { ... }
 *       ImGui.end();
 *   }
 * </pre>
 * 这段样板在 6 个窗口里各出现一次，而且**每次都要重新想清楚三件事**：
 * 尺寸约束放哪、`begin` 的标题要不要带 {@code ###id}、以及动画的状态键取什么名字。
 * 前两件事各自出过 bug（ID 冲突导致窗口不显示、标题被当 ID 导致布局记忆丢失）。
 *
 * <h2>用法</h2>
 * <pre>
 *   private static final TheoremWindowState STATE = new TheoremWindowState("assemblage");
 *   public static void open()  { STATE.open(); }
 *   public static void close() { STATE.close(); }
 *   public static boolean isOpen() { return STATE.isOpen(); }
 *
 *   public static void render() {
 *       TheoremWindowScope.frame(STATE, I18n.get("menu.blueprint_setup"), () -> {
 *           // 这里只写窗口内容，不用管 begin/end/动画/尺寸
 *       });
 *   }
 * </pre>
 *
 * <h2>key 的作用</h2>
 * {@code key} 是动画状态的唯一标识（见 {@link TheoremAnim}）。它**必须**满足：
 * <ul>
 *   <li>跨帧稳定 —— 不能用标题（会被本地化改变）或序号；</li>
 *   <li>全局唯一 —— 两个窗口共用一个 key 会让它们的开合动画互相打断。</li>
 * </ul>
 * 所以这里要求调用方显式给一个短的 ASCII 标识（如 {@code "assemblage"}），
 * 并且在构造时做一次重复登记检查，把"撞 key"这种错误在启动时就暴露出来。
 */
public final class TheoremWindowState {

    /** 已登记的 key，用于检测两个窗口误用同一个动画 key。 */
    private static final java.util.Set<String> REGISTERED = new java.util.HashSet<>();

    private final ImBoolean open = new ImBoolean(false);
    private final String key;
    /** 程序化关窗（例如"点了取消"）时用它，避免和 ImGui 的标题栏关闭按钮打架。 */
    private boolean programmaticClose;

    public TheoremWindowState(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("TheoremWindowState 需要非空的动画 key");
        }
        if (!REGISTERED.add(key)) {
            // 撞 key 的后果很隐蔽：两个窗口的开合动画会互相打断，表现为"有个窗口偶尔没动画"。
            // 与其让人对着现象查半天，不如在首次创建时就报出来。
            throw new IllegalStateException("TheoremWindowState key 重复: " + key
                + "（每个窗口必须用不同的 key，否则开合动画会互相打断）");
        }
        this.key = key;
    }

    public void open()  { open.set(true);  programmaticClose = false; }
    public void close() { open.set(false); programmaticClose = true; }
    public boolean isOpen() { return open.get(); }

    /** 动画状态键。 */
    public String key() { return key; }

    /** 供 {@code ImGui.begin(title, ImBoolean)} 使用的引用。 */
    public ImBoolean flag() { return open; }

    /**
     * 窗口是否被"标题栏 X"关闭（而不是被 {@link #close()} 关闭）。
     *
     * <p>用途：有些窗口需要在被 X 关闭时做清理（例如停掉定时器）。
     * {@code ImGui.begin} 会直接把 {@link #flag()} 置 false，所以这里用一个标记区分：
     * 若当前已关闭但我们没调过 {@code close()}，那就是用户点了 X。
     */
    public boolean wasClosedByUser() {
        return !open.get() && !programmaticClose;
    }
}
