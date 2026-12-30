package com.morescript.tools.nodegraph.anim;

/**
 * 时间轴 ↔ 使用方之间的**双向钩子**（唯一的耦合面）。
 *
 * <h2>为什么需要它</h2>
 * 时间轴与动画系统要能独立复用于**别的目标**（舞台/时序系统：相机、灯光、
 * 场景状态、特效序列）。若时间轴直接调用节点编辑器，就永远绑死在一起了。
 *
 * <p>因此两侧的交互收敛到这里，且**方向明确**：
 * <ul>
 *   <li>时间轴 → 使用方：{@link #notifyFrameChanged()}（帧变了，请重算你的预览）；</li>
 *   <li>使用方 → 时间轴：开机时 {@link #install} 注册自己（可选，不注册也能跑）。</li>
 * </ul>
 *
 * <p>本类**不 import 任何节点图类型** —— 这是整个剥离的关键约束。
 * 节点编辑器在初始化时把自己的实现装进来；将来的舞台系统装它自己的；
 * 两者甚至可以同时装（多播），互不影响。
 */
public final class TimelineHooks {

    private TimelineHooks() {}

    /** 帧变化后的回调。 */
    @FunctionalInterface
    public interface FrameListener {
        /** @param frame 新的当前帧 */
        void onFrame(double frame);
    }

    /** 已注册的帧监听器（可有多个：节点图、舞台系统…各自关心自己的重算）。 */
    private static final java.util.List<FrameListener> listeners =
        new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * 注册一个帧监听器。
     *
     * <p>用列表而不是单槽：时间轴要能同时驱动多个消费者。
     * 单槽会让"后注册的覆盖先注册的"，那正是把系统绑死成一个整体才会有的假设。
     */
    public static void install(FrameListener l) {
        if (l != null) listeners.add(l);
    }

    /** 清空监听器（测试/热重载用）。 */
    public static void clear() {
        listeners.clear();
    }

    /** 已注册的监听器数量（诊断用）。 */
    public static int listenerCount() {
        return listeners.size();
    }

    /**
     * 广播帧变化。**逐个 try/catch**：
     * 某一个消费者抛异常不能让其它消费者（以及时间轴自身）失效 ——
     * 这类"一个坏插件拖垮整个系统"的问题在可复用组件里代价很高。
     */
    public static void notifyFrameChanged(double frame) {
        for (FrameListener l : listeners) {
            try {
                l.onFrame(frame);
            } catch (Throwable t) {
                System.err.println("[MoreScript] timeline frame listener failed: " + t.getMessage());
            }
        }
    }
}
