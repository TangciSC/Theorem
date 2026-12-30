package com.theorem.misc;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 「杂项操作」登记表。
 *
 * <h2>加一条操作</h2>
 * <pre>
 *   MiscActions.register(MiscActions.of(
 *       "copy_coords",              // 稳定 ASCII id（日志/去重用，不进界面）
 *       "misc.action.copy_coords",  // i18n 键（en_us.json 与 zh_cn.json 都要有）
 *       () -&gt; { ... }));
 * </pre>
 * 登记之后菜单里自动多一项，**不需要**改 {@link MiscMenu} 或 {@code MainMenuBarMixin}。
 *
 * <h2>约定</h2>
 * <ul>
 *   <li><b>登记顺序 = 菜单显示顺序</b>，没有自动排序，想让相关操作挨在一起就挨着登记。</li>
 *   <li><b>id 重复直接抛异常</b>：和 {@code TheoremWindowState} 撞 key 一样，这种错误
 *       越早暴露越好（否则表现为"某条操作莫名其妙执行了两次"）。</li>
 *   <li><b>启动期一次性登记</b>：本表是静态的，不提供注销。功能是编译期固定的，
 *       没有运行时装卸的需求，这样也就没有并发与生命周期问题。</li>
 * </ul>
 */
public final class MiscActions {

    private static final List<MiscAction> REGISTERED = new ArrayList<>();
    private static final Set<String> IDS = new HashSet<>();

    private MiscActions() {}

    /**
     * 登记一条操作（按调用顺序显示）。
     *
     * @throws NullPointerException      {@code action} / {@code id} 为 null
     * @throws IllegalArgumentException  {@code id} 为空白字符串
     * @throws IllegalStateException     {@code id} 已被登记过
     */
    public static synchronized void register(MiscAction action) {
        Objects.requireNonNull(action, "action");
        String id = Objects.requireNonNull(action.id(), "id");
        if (id.isBlank()) {
            throw new IllegalArgumentException("杂项操作的 id 不能为空白");
        }
        if (!IDS.add(id)) {
            throw new IllegalStateException("杂项操作 id 重复: " + id);
        }
        REGISTERED.add(action);
    }

    /** 当前已登记的操作（快照，按登记顺序）。 */
    public static synchronized List<MiscAction> all() {
        return List.copyOf(REGISTERED);
    }

    /**
     * 用一行代码造一条静态可用的操作。
     *
     * <p>{@code labelKey} 缺翻译不会在这里报错 —— {@code I18n.get} 会原样显示 key，
     * 肉眼就能发现；而 id 是日志与去重的依据，必须由调用方想清楚。
     *
     * @param id       稳定 ASCII 标识
     * @param labelKey 菜单标签的 i18n 键
     * @param body     点击后执行的代码
     */
    public static MiscAction of(String id, String labelKey, Runnable body) {
        Objects.requireNonNull(body, "body");
        return new MiscAction() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public String labelKey() {
                return labelKey;
            }

            @Override
            public void run() {
                body.run();
            }

            @Override
            public String toString() {
                return "MiscAction[" + id + "]";
            }
        };
    }
}
