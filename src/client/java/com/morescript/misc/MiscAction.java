package com.morescript.misc;

/**
 * 「杂项操作」菜单里的一条操作。
 *
 * <h2>定位</h2>
 * <p>杂项功能刻意**不接入** MoreScript 现有的工具/窗口/节点体系：一条操作只需要
 * "我是谁（{@link #id()}）"、"我显示成什么（{@link #labelKey()}）"、
 * "点了做什么（{@link #run()}）"三件事。状态自己持有，入口由
 * {@link MiscActions} 统一登记，界面由 {@link MiscMenu} 统一渲染。
 *
 * <p>只有确实需要"按游戏状态灰掉"的操作才覆写 {@link #enabled()}；
 * 默认恒可点，避免每条操作都写一遍 {@code return true}。
 *
 * <p>实现方通常是 {@link MiscActions#of} 造出来的匿名实例，除非该操作需要
 * 动态的可用状态（这时才单独写一个实现类）。
 */
public interface MiscAction {

    /**
     * 稳定 ASCII 标识：只用于日志与重复登记检查，**不进界面、不随语言变化**。
     *
     * <p>取值要求：非空、全局唯一。重复登记会在 {@link MiscActions#register} 处直接抛异常。
     */
    String id();

    /**
     * 菜单标签的 i18n 键。
     *
     * <p>{@code en_us.json} 与 {@code zh_cn.json} 必须同时存在这个键
     * （双语是硬要求）；缺了的话 {@code I18n.get} 会原样返回 key，界面上能一眼看出来。
     */
    String labelKey();

    /**
     * 是否可点。默认 {@code true}。
     *
     * <p>覆写时注意：菜单每帧都会调用它，所以这里只做便宜的判断
     * （读个字段），不要在里面做 IO 或遍历世界。
     */
    default boolean enabled() {
        return true;
    }

    /**
     * 执行体。
     *
     * <p>调用发生在 ImGui 的菜单渲染路径里（菜单项被点的同一帧），
     * 因此**不要**在这里阻塞等待或开长任务；重活请自己甩到线程池。
     * 抛出的异常会被 {@link MiscMenu} 就地捕获并记日志，不会带崩界面。
     */
    void run();
}
