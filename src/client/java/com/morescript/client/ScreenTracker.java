package com.morescript.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

/**
 * 当前打开 Screen 的跟踪器（26.2 迁移用）。
 *
 * <p><b>26.2 事实（反编译核实，路径相对 MC 26.2 clientOnly 反编译产物）</b>
 * <ul>
 *   <li>Screen 的真正持有者是 {@code net.minecraft.client.gui.Gui}：
 *       {@code private Screen screen} 字段（Gui.java:232）+ 公开 getter
 *       {@code Gui.screen()}（Gui.java:231）。</li>
 *   <li>全局唯一的设置入口是 {@code Gui.setScreen(Screen)}（Gui.java:235），
 *       全工程 250+ 处直接调用 {@code minecraft.gui.setScreen(...)}。</li>
 *   <li>{@code Minecraft.setScreenAndShow(Screen)}（Minecraft.java:2285）
 *       只是 {@code Gui.setScreen} 的<b>少数包装调用方之一</b>（约 10 处），
 *       而且<b>从不传 null</b>（调用点全部是 LevelLoadingScreen / GenericMessageScreen
 *       等加载态界面）。</li>
 * </ul>
 *
 * <p><b>旧实现为何永久失效（本次修复的 bug）</b>：原实现由
 * {@code MinecraftScreenTrackerMixin} 注入 {@code Minecraft.setScreenAndShow} 的 HEAD，
 * 维护一份 {@code current} 快照。但那条路径：
 * <ol>
 *   <li>抓不到 250+ 处 {@code gui.setScreen(...)}；</li>
 *   <li>从不以 null 收尾。</li>
 * </ol>
 * 只要进入世界时执行过一次
 * {@code setScreenAndShow(new LevelLoadingScreen(...))}（ClientPacketListener.java:1604），
 * {@code current} 就<b>永久非 null</b> → {@link #isScreenOpen()} 恒为 true →
 * {@code OrthoGizmoHud} 的渲染 / 悬停 / 点击三处门控被永久挡死，
 * 表现为「右上角小坐标轴不渲染、也点不进去」。
 *
 * <p>现改为<b>直接查询真值来源</b> {@code Gui.screen()}：无快照、无时序竞争，
 * 任何设置路径（gui.setScreen / setScreenAndShow）都能被准确反映；
 * 关闭界面时 {@code Gui.setScreen(null)} 会把 {@code screen} 置为 null
 * （Gui.java:264，正常游玩时经 {@code restoreChatScreen()} 得到 null），
 * 语义与旧的 {@code mc.screen} 完全一致。
 */
public final class ScreenTracker {

    private ScreenTracker() {}

    /** 当前 Screen；null 表示没有 GUI 打开（等价于旧的 {@code mc.screen}）。 */
    public static Screen getCurrent() {
        Minecraft mc = Minecraft.getInstance();
        return mc != null && mc.gui != null ? mc.gui.screen() : null;
    }

    /** 是否有 GUI 打开（等价于旧的 {@code mc.screen != null}）。 */
    public static boolean isScreenOpen() {
        return getCurrent() != null;
    }
}
