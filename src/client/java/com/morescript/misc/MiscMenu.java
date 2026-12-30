package com.morescript.misc;

import com.morescript.i18n.I18n;

import imgui.moulberry92.ImGui;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * 顶部菜单栏的「杂项操作」入口（紧跟在 MoreScript 菜单右侧）。
 *
 * <h2>它是什么</h2>
 * <p>MoreScript 后续"实用功能"的统一容器。功能本身可以完全独立于 MoreScript 现有体系，
 * 只要在 {@link MiscActions} 里登记一条 {@link MiscAction}，就会出现在这个菜单里；
 * 增加功能**不用改本类**，也不用改 {@code MainMenuBarMixin}。
 *
 * <h2>为什么单开一个顶层菜单</h2>
 * <p>MoreScript 菜单承载的是"框架级"入口（IDE / 配置 / 各编辑器）；
 * 杂项功能是零散的、彼此独立的小工具，塞进 MoreScript 菜单只会把它越撑越长，
 * 以后想整块搬走或下线也麻烦。
 *
 * <h2>空菜单也要说话</h2>
 * <p>一条操作都没登记时显示一行灰字，而不是留空：ImGui 的空菜单只是一个空白弹层，
 * 看起来像"点了没反应"。
 */
public final class MiscMenu {

    private static final Logger LOGGER = LoggerFactory.getLogger("morescript-misc");

    private MiscMenu() {}

    /**
     * 渲染菜单；由 {@code MainMenuBarMixin} 在 Axiom 菜单栏内部调用
     * （必须位于 {@code beginMainMenuBar} 与 {@code endMainMenuBar} 之间）。
     */
    public static void render() {
        if (!ImGui.beginMenu(I18n.get("menu.misc"))) {
            return;
        }
        try {
            List<MiscAction> actions = MiscActions.all();
            if (actions.isEmpty()) {
                ImGui.menuItem(I18n.get("menu.misc.empty"), false);
                return;
            }
            for (MiscAction action : actions) {
                // 标签后缀 `##<id>`：ImGui 的控件 ID 默认取可见标签，两条操作
                // 万一翻成同一个词就会撞 ID（表现为点一条、另一条也响应）。
                // `##` 之后的内容只参与 ID、不显示，用它锚死每条的 ID。
                String label = I18n.get(action.labelKey()) + "##misc_" + action.id();
                if (ImGui.menuItem(label, action.enabled())) {
                    execute(action);
                }
            }
        } finally {
            // 即使中间抛异常也必须 endMenu，否则 ImGui 的菜单栈停在半开状态。
            ImGui.endMenu();
        }
    }

    /**
     * 执行单条操作，异常就地吞掉。
     *
     * <p>这段代码跑在**渲染路径**上：异常一旦冒泡，会把本帧剩下的界面
     * （包括宿主 Axiom 的窗口）一起带崩。所以宁可让这一条失败并在日志里留痕，
     * 也不让它传出去。
     */
    private static void execute(MiscAction action) {
        try {
            action.run();
        } catch (Throwable t) {
            LOGGER.error("杂项操作执行失败: {}", action.id(), t);
        }
    }
}
