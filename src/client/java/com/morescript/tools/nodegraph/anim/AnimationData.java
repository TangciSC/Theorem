package com.morescript.tools.nodegraph.anim;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 动画数据中心：把「节点属性」变成可关键帧的通道，并在求值时按当前帧覆写属性值。
 *
 * <h2>为什么要有中心表，而不是每个节点自带曲线</h2>
 * <p>前一版的做法是加一个 {@code time_curve} 节点（曲线内嵌在节点里）。问题是：
 * <ol>
 *   <li>动画师的心智模型是"**第 48 帧、这个属性、这个值**"，而不是"一条归一化曲线"；</li>
 *   <li>无法在一处看到"这个图里有哪些东西被动画了"（也就是 Flashback 左侧那列通道）；</li>
 *   <li>归一化 x 域导致改场景范围会把整段动画**拉伸**，与关键帧工作流冲突。</li>
 * </ol>
 * 因此改为集中表：通道标识 = 「节点 id + 属性键」，帧是**绝对帧**。
 * 这也正是 Blender 的结构（{@code AnimData → FCurve}），只是 Blender 按 ID 分文件管理。
 *
 * <h2>它如何影响求值</h2>
 * <p>{@code RuleGraphModel.floatProp / intProp / boolProp} 会先问本类"这个属性在当前帧被动画了吗"，
 * 是则返回动画值、否则返回原 props 值。因此**节点实现零改动**（40 个节点都不用动），
 * 且关闭/清空动画后行为与改动前逐位一致。
 *
 * <h2>性能：按帧缓存的重写表（关键设计）</h2>
 * <p>属性读取在热路径上：预览 128² 网格会对每个节点调用多次，一次刷新可能查询**数百万次**。
 * 若每次都遍历所有通道并二分查找，代价可观。
 *
 * <p>因此本类维护 {channelKey → 该帧的值} 的**扁平快照**，仅在
 * {@link com.morescript.tools.nodegraph.Timeline} 的帧号变化时重建。
 * 求值期查询于是退化为一次 {@code HashMap.get}，且同一帧内重复查询零成本。
 *
 * <h2>线程安全</h2>
 * <p>快照是不可变 Map 的 volatile 引用：写入者整体替换引用，读取者拿到的一致视图。
 * 因此 {@code RuleEvaluator.evaluateGrid} 的并行元素循环可以安全并发查询。
 */
public final class AnimationData {

    /** 通道类型：一组同一节点同一属性上的关键帧。 */
    public record ChannelKey(int nodeId, String propKey) {
        @Override
        public String toString() {
            return nodeId + ":" + propKey;
        }
    }

    /** 全局单例（与 Timeline 一样：让"唯一数据源"在类型层面可见）。 */
    private static final AnimationData INSTANCE = new AnimationData();

    public static AnimationData get() {
        return INSTANCE;
    }

    // ==================================================================
    // 数据
    // ==================================================================

    /** 全部通道。用 TreeMap 让遍历顺序稳定（通道列表 UI 不会每次刷新都跳动）。 */
    private final Map<Integer, Map<String, AnimationChannel>> channels = new TreeMap<>();

    /** 当前帧的重写快照：channelKey → 值。volatile 整体替换，保证并行读一致。 */
    private volatile Map<ChannelKey, Double> snapshot = Map.of();

    /** 快照对应的量化帧键。 */
    private volatile long snapshotFrameKey = Long.MIN_VALUE;

    /**
     * 当前帧（由时间轴推送）。
     *
     * <p><b>为什么本类自己持有帧，而不是去问 Timeline</b>：
     * ① 属性读取探针在 {@code RuleGraphModel} 里，若它依赖 Timeline 就形成
     * {@code RuleGraphModel → Timeline} 的环，且会让本类无法脱离上层面单测；
     * ② 求值期需要的是"这一帧"这个纯量，让外部推一次比在热路径里反复取更省。
     *
     * <p>写入者是唯一的时间源（{@code Timeline} 的帧变化监听器），故不违反"唯一真实时间源"。
     */
    private volatile double currentFrame = 0.0;

    private AnimationData() {}

    // ==================================================================
    // 名称解析钩子（让动画系统保持"目标无关"）
    // ==================================================================

    /**
     * 通道显示名的解析器。
     *
     * <p>动画系统是**通用**的：它只知道"有个目标被动画了"，不知道目标是什么
     * （节点？相机？灯光？）。因此"把目标标识翻译成人可读名字"这一步做成
     * **外部注册的钩子** —— 节点图注册自己的解析规则，将来的舞台系统注册它自己的。
     * 本类**不 import 任何上层类型**，这是它能被别的系统复用的前提。
     */
    @FunctionalInterface
    public interface ChannelNamer {
        /**
         * @param targetId 目标标识（节点 id / 灯光 id / …）
         * @param propKey  属性键
         * @return 显示名；返回 null 表示"我认不出这个目标"，由回退规则处理
         */
        String name(int targetId, String propKey);
    }

    /** 已注册的名称解析器（null = 用默认回退）。 */
    private static volatile ChannelNamer namer = null;

    /**
     * 一条可动画目标属性（时间轴"新建通道"菜单用）。
     *
     * <p>时间轴只知道"有个 (目标, 属性, 显示名)"，不知道目标是节点还是灯 ——
     * 这是它能复用到舞台系统的前提。
     */
    public record Animatable(int targetId, String propKey, String label) {}

    /** 可动画属性枚举器（由上层注册）。 */
    @FunctionalInterface
    public interface AnimatableLister {
        java.util.List<Animatable> list();
    }

    /** 建通道时的初值提供器（由上层注册）。返回 null 表示无法取值。 */
    @FunctionalInterface
    public interface InitialValueProvider {
        Double valueOf(int targetId, String propKey);
    }

    private static volatile AnimatableLister lister = null;
    private static volatile InitialValueProvider initialValue = null;

    /** 注册可动画属性枚举器。 */
    public static void setAnimatableLister(AnimatableLister l) {
        lister = l;
    }

    /** 注册初值提供器。 */
    public static void setInitialValueProvider(InitialValueProvider p) {
        initialValue = p;
    }

    /**
     * 枚举当前所有可动画的目标属性；没有注册枚举器时返回空列表。
     *
     * <p>逐个 try/catch：枚举器出错不应让时间轴菜单崩掉。
     */
    public static java.util.List<Animatable> animatable() {
        AnimatableLister l = lister;
        if (l == null) return java.util.List.of();
        try {
            java.util.List<Animatable> r = l.list();
            return r == null ? java.util.List.of() : r;
        } catch (Throwable t) {
            System.err.println("[MoreScript] animatable listing failed: " + t.getMessage());
            return java.util.List.of();
        }
    }

    /**
     * 取某目标属性的当前值（建通道时的初值）；无提供器或失败时返回 0。
     *
     * <p>返回 0 而不是抛异常：用户点"新建通道"时应当总能成功，
     * 一个取不到初值的属性不该让操作失败。
     */
    public static double initialValue(int targetId, String propKey) {
        InitialValueProvider p = initialValue;
        if (p == null) return 0.0;
        try {
            Double v = p.valueOf(targetId, propKey);
            return v == null || !Double.isFinite(v) ? 0.0 : v;
        } catch (Throwable t) {
            return 0.0;
        }
    }

    /** 注册名称解析器（通常由节点编辑器在初始化时调用）。 */
    public static void setChannelNamer(ChannelNamer n) {
        namer = n;
    }

    /**
     * 解析通道显示名；无解析器或解析出错时退化为 {@code #id · prop}。
     *
     * <p>回退刻意保留 {@code #id} 前缀：目标已不存在时用户能一眼看出"这是残留通道"，
     * 而不是看到一个像真名字的东西。
     */
    public static String displayName(int targetId, String propKey) {
        ChannelNamer n = namer;
        if (n != null) {
            try {
                String s = n.name(targetId, propKey);
                if (s != null && !s.isEmpty()) return s;
            } catch (Throwable ignored) {
                // 解析器出错不应影响时间轴渲染：退化为默认名
            }
        }
        return "#" + targetId + " · " + propKey;
    }

    // ==================================================================
    // 自动关键帧开关
    // ==================================================================

    /**
     * 自动关键帧：为 true 时，改动**已有动画**的属性会自动写入当前帧的关键帧。
     *
     * <h2>为什么需要这个开关，且默认关闭</h2>
     * 初版把这个行为做成了**强制**：只要属性被打过一个关键帧，之后每次改值都被记成关键帧。
     * 用户的实际反馈是"我数据都还没做好" —— 他想**试值**，结果每次试用都被写进时间轴，
     * 于是必须不停地删关键帧。这是把"方便"做成了"陷阱"。
     *
     * <p>正确模型（也是 Blender 的模型）：**打不打关键帧由用户显式控制**。
     * <ul>
     *   <li>关闭（默认）：改值**不产生关键帧**，行为与"属性没有动画"时一致、可预期；</li>
     *   <li>打开：改值自动写入当前帧 —— 摆姿势时的高效模式，由用户自己选。</li>
     * </ul>
     *
     * <p>静态而非实例字段：这是**编辑器级偏好**，不是某张图的数据。
     */
    private static volatile boolean autoKey = false;

    /** 自动关键帧是否开启。 */
    public static boolean isAutoKey() {
        return autoKey;
    }

    /** 设置自动关键帧。 */
    public static void setAutoKey(boolean value) {
        autoKey = value;
    }

    // ==================================================================
    // 通道管理
    // ==================================================================

    /** 取通道；不存在返回 null（**不自动创建** —— 只读查询不应有副作用）。 */
    public AnimationChannel channel(int nodeId, String propKey) {
        Map<String, AnimationChannel> props = channels.get(nodeId);
        return props == null ? null : props.get(propKey);
    }

    /** 取或创建通道。 */
    public AnimationChannel channelOrCreate(int nodeId, String propKey) {
        if (propKey == null) return null;
        return channels.computeIfAbsent(nodeId, k -> new HashMap<>())
            .computeIfAbsent(propKey, k -> new AnimationChannel());
    }

    /** 移除通道；返回是否确实移除了。空通道也会被丢弃，避免 UI 里出现空行。 */
    public boolean removeChannel(int nodeId, String propKey) {
        Map<String, AnimationChannel> props = channels.get(nodeId);
        if (props == null) return false;
        boolean removed = props.remove(propKey) != null;
        if (props.isEmpty()) channels.remove(nodeId);
        invalidateSnapshot();
        return removed;
    }

    /** 移除某节点的全部通道（节点被删除时调用）。 */
    public int removeChannelsOfNode(int nodeId) {
        Map<String, AnimationChannel> props = channels.remove(nodeId);
        if (props == null) return 0;
        invalidateSnapshot();
        return props.size();
    }

    /**
     * 清理空通道（关键帧被删光的通道不该继续出现在通道列表里）。
     *
     * @return 被清理的通道数
     */
    public int pruneEmptyChannels() {
        List<ChannelKey> empty = new ArrayList<>();
        for (var e : channels.entrySet()) {
            for (var pe : e.getValue().entrySet()) {
                if (pe.getValue().isEmpty()) empty.add(new ChannelKey(e.getKey(), pe.getKey()));
            }
        }
        for (ChannelKey k : empty) removeChannel(k.nodeId(), k.propKey());
        return empty.size();
    }

    public boolean isEmpty() {
        return channels.isEmpty();
    }

    /** 通道总数（诊断/UI）。 */
    public int channelCount() {
        int n = 0;
        for (Map<String, AnimationChannel> p : channels.values()) n += p.size();
        return n;
    }

    /** 全部通道键的快照（供通道列表 UI 遍历；顺序稳定）。 */
    public List<ChannelKey> allChannels() {
        List<ChannelKey> out = new ArrayList<>();
        for (var e : channels.entrySet()) {
            for (String prop : e.getValue().keySet()) {
                out.add(new ChannelKey(e.getKey(), prop));
            }
        }
        return out;
    }

    /** 某节点是否被动画（任一路径）。 */
    public boolean hasAnyChannel(int nodeId) {
        Map<String, AnimationChannel> props = channels.get(nodeId);
        if (props == null) return false;
        for (AnimationChannel c : props.values()) {
            if (!c.isEmpty()) return true;
        }
        return false;
    }

    /** 清空全部动画（供"移除所有动画"操作）。 */
    public void clear() {
        channels.clear();
        invalidateSnapshot();
    }

    // ==================================================================
    // 关键帧操作（便捷入口：内部走 channelOrCreate）
    // ==================================================================

    /**
     * 在指定帧为属性打关键帧。首次打点时会以 {@code currentValue} 作为该帧的值
     * （即"保持当前外观、把此刻钉住"，符合动画师预期）。
     *
     * @return 新插入的关键帧位置描述；属性键非法返回 null
     */
    public AnimationChannel.Key addKey(int nodeId, String propKey, double frame,
                                      double currentValue, double tolerance) {
        AnimationChannel c = channelOrCreate(nodeId, propKey);
        if (c == null) return null;
        boolean inserted = c.setKey(frame, currentValue, tolerance);
        invalidateSnapshot();
        // 返回刚写入的那个关键帧（按帧找回来）
        int idx = c.indexNear(frame, tolerance);
        return idx >= 0 ? c.keys().get(idx) : null;
    }

    /** 在当前帧切换关键帧：已有则删除，没有则添加。返回切换后是否存在关键帧。 */
    public boolean toggleKey(int nodeId, String propKey, double frame,
                             double currentValue, double tolerance) {
        AnimationChannel c = channel(nodeId, propKey);
        if (c != null && c.removeKeyNear(frame, tolerance)) {
            invalidateSnapshot();
            if (c.isEmpty()) removeChannel(nodeId, propKey);
            return false;
        }
        addKey(nodeId, propKey, frame, currentValue, tolerance);
        return true;
    }

    // ==================================================================
    // 求值期查询（热路径）
    // ==================================================================

    /**
     * 取当前帧的重写值；该属性未被动画时返回 {@code null}。
     *
     * <p><b>热路径</b>：无动画时立即返回 null；有动画时是一次 {@code HashMap.get}。
     * 调用方（属性读取探针）应把 null 当作"用原值"。
     */
    public Double sampleAnimated(int nodeId, String propKey) {
        if (channels.isEmpty()) return null;   // 无动画：连快照都不必建
        return ensureSnapshot(quantize(currentFrame)).get(new ChannelKey(nodeId, propKey));
    }

    /** 当前是否处于"有动画"状态（无动画时属性读取可直接跳过查询）。 */
    public boolean hasAnimations() {
        return !channels.isEmpty();
    }

    /** 当前帧（供 UI 显示与缓存键）。 */
    public double currentFrame() {
        return currentFrame;
    }

    /**
     * 由时间轴推送当前帧。
     *
     * <h2>只在播放时推进（用户明确要求）</h2>
     * 用户的原始要求："**只有在播放的时候才同步值，其余时候都不同步时间轴的值**"。
     * 因此：
     * <ul>
     *   <li>{@code fromPlayback == true}（正在播放）→ 更新动画帧，节点值随时间变化；</li>
     *   <li>{@code fromPlayback == false}（暂停 / 拖动播放头 / 跳帧）→
     *       <b>保持动画帧不变</b>，节点值不被时间轴覆盖。</li>
     * </ul>
     *
     * <h2>为什么这个语义是合理的（不只是"用户想要"）</h2>
     * 暂停时让节点值跟随播放头，会导致：拖动播放头的过程把每一步的"半成品"值刷到节点上，
     * 用户想试数据时值一直在变、根本没法调。停止时**冻结**才是可编辑的状态；
     * 想看动画就按播放 —— 两个意图被明确分开。
     *
     * <p>注意时间轴自己的显示（播放头位置、时刻码、曲线上的播放头竖线）**照常跟随帧**，
     * 冻结的只是"动画系统采样用哪一帧"。
     *
     * @param frame        时间轴当前帧
     * @param fromPlayback 这次推送是否来自播放推进
     */
    public void setCurrentFrame(double frame, boolean fromPlayback) {
        if (!Double.isFinite(frame)) return;
        if (!fromPlayback) return;   // 非播放：冻结动画帧
        long k = quantize(frame);
        boolean sameFrame = (k == quantize(this.currentFrame));
        this.currentFrame = frame;
        if (!sameFrame) invalidateSnapshot();
    }

    /**
     * 无条件设置动画帧（**初始化 / 打开图 / 编辑落键后**用），不受"只在播放时推进"的限制）。
     *
     * <p>为什么需要一个单独的入口：{@link #setCurrentFrame} 在非播放时会直接返回，
     * 于是启动时的初始同步会静默失效，动画帧永远停在默认的 0 ——
     * 用户一进游戏就看到"第一个关键帧之前的值"。初始化是有意的写入，必须能落地。
     *
     * <p><b>编辑落键后也必须调用它</b>：否则会出现"写了第 8 帧的键、却在第 7.6 帧采样"
     * 的错位 —— 用户输入 0，显示却是插值出来的别的值（实测："目标是 0，却闪回到 5"）。
     */
    public void resetFrameTo(double frame) {
        if (!Double.isFinite(frame)) return;
        this.currentFrame = frame;
        invalidateSnapshot();
    }

    /** 帧 → 量化键（1/1000 帧精度，足以判定"是否同一帧"）。 */
    private static long quantize(double frame) {
        return Math.round(frame * 1000.0);
    }

    /**
     * 取得当前帧的快照，必要时重建。
     *
     * <p>重建条件只有"帧变化"，因此同一帧内多次调用只付一次采样成本。
     * 关键帧被编辑后由 {@link #invalidateSnapshot()} 强制下次重建。
     */
    private Map<ChannelKey, Double> ensureSnapshot(long frameKey) {
        Map<ChannelKey, Double> snap = snapshot;
        if (frameKey == snapshotFrameKey) return snap;
        return rebuildSnapshot(frameKey);
    }

    private synchronized Map<ChannelKey, Double> rebuildSnapshot(long frameKey) {
        // 双重检查：可能已被其它线程重建
        if (frameKey == snapshotFrameKey && snapshot != null) return snapshot;
        double frame = currentFrame;
        Map<ChannelKey, Double> out = new HashMap<>();
        for (var e : channels.entrySet()) {
            int nodeId = e.getKey();
            for (var pe : e.getValue().entrySet()) {
                AnimationChannel c = pe.getValue();
                if (c.isEmpty()) continue;
                // sample 的 fallback 不会被用到（空通道已跳过），传 0 即可
                out.put(new ChannelKey(nodeId, pe.getKey()), c.sample(frame, 0.0));
            }
        }
        snapshot = out;
        snapshotFrameKey = frameKey;
        return out;
    }

    /** 强制下次查询时重建快照（关键帧被增删改后调用）。 */
    public void invalidateSnapshot() {
        snapshotFrameKey = Long.MIN_VALUE;
    }

    /**
     * 帧键 → 浮点帧。帧键由上层按 {@code frame*1000 + subframe*1000} 生成，
     * 这里只做逆运算，避免本类依赖 Timeline（保持可独立测试）。
     */
    private static double frameKeyToFrames(long frameKey) {
        return frameKey / 1000.0;
    }

    // ==================================================================
    // 复制与替换（编辑器切换图 / 撤销快照）
    // ==================================================================

    /** 深拷贝（撤销快照要用；浅拷贝会让历史记录被后续编辑污染）。 */
    public AnimationData copy() {
        AnimationData d = new AnimationData();
        for (var e : channels.entrySet()) {
            Map<String, AnimationChannel> props = new HashMap<>();
            for (var pe : e.getValue().entrySet()) {
                props.put(pe.getKey(), pe.getValue().copy());
            }
            d.channels.put(e.getKey(), props);
        }
        return d;
    }

    /** 用另一份数据整体替换（打开图 / 撤销恢复）。 */
    public void replaceWith(AnimationData other) {
        channels.clear();
        if (other != null) {
            for (var e : other.channels.entrySet()) {
                Map<String, AnimationChannel> props = new HashMap<>();
                for (var pe : e.getValue().entrySet()) {
                    props.put(pe.getKey(), pe.getValue().copy());
                }
                channels.put(e.getKey(), props);
            }
        }
        invalidateSnapshot();
    }

    /** 供存档的原始结构（Gson 直接序列化）。 */
    public Map<Integer, Map<String, AnimationChannel>> rawChannels() {
        return channels;
    }

    /**
     * 从图对象里反序列化出来的动画数据装载本类（打开图 / 撤销恢复时调用）。
     *
     * <p>数据来自 Gson，其 {@code anim} 可能是 {@code null}（旧文件）或结构退化
     * （{@code Map} 的键被反序列化成 String 等），因此这里**逐项重建成强类型结构**，
     * 而不是直接引用 —— 与 {@code RuleGraphProps.normalizeGraph} 处理 props 退化的思路一致。
     *
     * <p>遇到结构不符的条目**跳过而非抛异常**：一个损坏的通道不该让整张图打不开。
     *
     * @return 实际装载的通道数
     */
    @SuppressWarnings("unchecked")
    public int installFromRaw(Object raw) {
        channels.clear();
        invalidateSnapshot();
        if (!(raw instanceof Map<?, ?> outer)) return 0;
        int count = 0;
        for (var oe : outer.entrySet()) {
            Integer nodeId = asInt(oe.getKey());
            if (nodeId == null) continue;
            if (!(oe.getValue() instanceof Map<?, ?> inner)) continue;
            Map<String, AnimationChannel> props = new HashMap<>();
            for (var ie : inner.entrySet()) {
                String propKey = ie.getKey() == null ? null : String.valueOf(ie.getKey());
                if (propKey == null || propKey.isEmpty()) continue;
                AnimationChannel c = asChannel(ie.getValue());
                if (c == null || c.isEmpty()) continue;
                props.put(propKey, c);
                count++;
            }
            if (!props.isEmpty()) channels.put(nodeId, props);
        }
        invalidateSnapshot();
        return count;
    }

    /** 把 Gson 反序列化出来的任意结构尽量还原成通道；无法还原返回 null。 */
    private static AnimationChannel asChannel(Object raw) {
        AnimationChannel c = new AnimationChannel();
        if (raw instanceof AnimationChannel existing) {
            // Gson 直接命中强类型时走这条：复制一份，避免与图对象共享可变状态
            return existing.copy();
        }
        List<?> keyList = null;
        if (raw instanceof Map<?, ?> m) {
            Object ks = m.get("keys");
            if (ks instanceof List<?> l) keyList = l;
        } else if (raw instanceof List<?> l) {
            keyList = l;
        }
        if (keyList == null) return null;
        for (Object o : keyList) {
            if (!(o instanceof Map<?, ?> km)) continue;
            Double frame = asDouble(km.get("frame"));
            Double value = asDouble(km.get("value"));
            if (frame == null || value == null) continue;
            AnimationChannel.Mode mode = AnimationChannel.Mode.fromId(
                km.get("mode") == null ? null : String.valueOf(km.get("mode")));
            c.setKey(frame, value, 1e-6);
            c.setModeNear(frame, 1e-6, mode);
        }
        return c.isEmpty() ? null : c;
    }

    private static Integer asInt(Object o) {
        if (o instanceof Number n) return n.intValue();
        if (o == null) return null;
        try { return Integer.parseInt(String.valueOf(o).trim()); } catch (Exception e) { return null; }
    }

    private static Double asDouble(Object o) {
        if (o instanceof Number n) return n.doubleValue();
        if (o == null) return null;
        try { return Double.parseDouble(String.valueOf(o).trim()); } catch (Exception e) { return null; }
    }

    /** 供调试的一行摘要。 */
    public String describe() {
        return "AnimationData[channels=" + channelCount() + "]";
    }
}
