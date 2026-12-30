package com.morescript.tools.nodegraph.anim;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 一个可动画属性的关键帧通道（对应 Blender 的 F-Curve）。
 *
 * <h2>它在整个动画体系里的位置</h2>
 * <p>通道标识是「节点 id + 属性键」，值是 **double**（布尔用 0/1，整数在写入时取整）。
 * 通道只管"某个帧上这个属性该是多少"，**不负责决定谁去用它** ——
 * 那是 {@link AnimationData}（收集）与 {@code RuleGraphModel} 的属性读取（覆写）的事。
 *
 * <h2>帧是**绝对帧**，不是归一化位置</h2>
 * <p>这与 Blender 的 F-Curve 一致（x 轴就是场景帧）。前一版 {@code time_curve} 节点用的是
 * 归一化 [0,1]，代价是"改场景范围会把整段动画拉伸" —— 对关键帧工作流来说这是错的，
 * 因为动画师说的是"我在第 48 帧打了一个关键帧"。
 *
 * <h2>插值</h2>
 * <p>三档，对应 Blender 的 {@code BEZT_IPO_CONST / LIN / BEZ}（{@code DNA_curve_enums.h:200-204}）：
 * <ul>
 *   <li>{@link Mode#CONSTANT}：阶跃，保持前一关键帧的值到下一个关键帧为止</li>
 *   <li>{@link Mode#LINEAR}：线性</li>
 *   <li>{@link Mode#SMOOTH}：三次平滑（smoothstep），等价于 Blender 的 Bezier 自动手柄的常见观感，
 *       但**不是**真正的 Bezier 手柄求解 —— 见 {@link #SMOOTH} 的说明</li>
 * </ul>
 *
 * <h2>区间外行为</h2>
 * <p>两端**夹取**（第一帧之前保持首值、最后一帧之后保持末值），与 Blender 默认的
 * "extrapolation = constant" 一致。
 *
 * <h2>线程安全</h2>
 * <p>可变类，**非线程安全**。但 {@link #sample} 是只读的，且求值期不修改通道，
 * 因此 {@code RuleEvaluator.evaluateGrid} 的并行元素循环可以安全地并发调用 {@code sample}。
 */
public final class AnimationChannel {

    /** 插值模式。数值刻意与 Blender 的 {@code BEZT_IPO_*} 对齐，便于对照。 */
    public enum Mode {
        /** 阶跃（Blender {@code BEZT_IPO_CONST = 0}）。 */
        CONSTANT(0),
        /** 线性（{@code BEZT_IPO_LIN = 1}）。 */
        LINEAR(1),
        /** 三次平滑（{@code BEZT_IPO_BEZ = 2} 的观感近似，见类文档）。 */
        SMOOTH(2);

        private final int blenderValue;

        Mode(int blenderValue) {
            this.blenderValue = blenderValue;
        }

        /** 对应的 Blender 枚举值（供存档兼容与对照）。 */
        public int blenderValue() {
            return blenderValue;
        }

        /** 由存档值还原；未知值回退 {@link #LINEAR}。 */
        public static Mode fromBlenderValue(int v) {
            for (Mode m : values()) {
                if (m.blenderValue == v) return m;
            }
            return LINEAR;
        }

        /** 稳定的持久化名（**不用 ordinal**，避免枚举顺序变化导致存档错位）。 */
        public String id() {
            return switch (this) {
                case CONSTANT -> "constant";
                case LINEAR -> "linear";
                case SMOOTH -> "smooth";
            };
        }

        public static Mode fromId(String id) {
            if (id == null) return LINEAR;
            return switch (id) {
                case "constant" -> CONSTANT;
                case "smooth" -> SMOOTH;
                default -> LINEAR;
            };
        }
    }

    /** 一个关键帧。 */
    public static final class Key implements Comparable<Key> {
        public double frame;
        public double value;
        /** 该关键帧到**下一个**关键帧之间的插值模式（与 Blender 一致：模式挂在前一个 key 上）。 */
        public Mode mode;

        public Key(double frame, double value, Mode mode) {
            this.frame = frame;
            this.value = value;
            this.mode = mode == null ? Mode.LINEAR : mode;
        }

        @Override
        public int compareTo(Key o) {
            return Double.compare(frame, o.frame);
        }

        @Override
        public String toString() {
            return String.format(java.util.Locale.ROOT, "%s@%.3f=%s", mode.id(), frame, value);
        }
    }

    private final List<Key> keys = new ArrayList<>();

    // ==================================================================
    // 查询
    // ==================================================================

    public boolean isEmpty() {
        return keys.isEmpty();
    }

    public int size() {
        return keys.size();
    }

    /** 只读视图（**不要修改**；需要修改请用本类的方法）。 */
    public List<Key> keys() {
        return Collections.unmodifiableList(keys);
    }

    /** 按下标取关键帧（越界返回 null）。改值请用 {@link Key} 字段，或下面的显式 API。 */
    public Key keyAt(int index) {
        return index >= 0 && index < keys.size() ? keys.get(index) : null;
    }

    public double firstFrame() {
        return keys.isEmpty() ? 0 : keys.get(0).frame;
    }

    public double lastFrame() {
        return keys.isEmpty() ? 0 : keys.get(keys.size() - 1).frame;
    }

    /**
     * 在给定帧采样。
     *
     * <p>空通道返回 {@code fallback}（调用方据此判断"没有动画"）。
     * 帧为 NaN 时也返回 {@code fallback} —— 不让 NaN 传播进节点属性。
     */
    public double sample(double frame, double fallback) {
        int n = keys.size();
        if (n == 0) return fallback;
        if (!Double.isFinite(frame)) return fallback;
        if (n == 1) return keys.get(0).value;

        // 两端夹取（Blender 默认 extrapolation = constant）
        if (frame <= keys.get(0).frame) return keys.get(0).value;
        if (frame >= keys.get(n - 1).frame) return keys.get(n - 1).value;

        // 二分找区间
        int lo = 0, hi = n - 1;
        while (hi - lo > 1) {
            int mid = (lo + hi) >>> 1;
            if (keys.get(mid).frame <= frame) lo = mid;
            else hi = mid;
        }
        Key a = keys.get(lo);
        Key b = keys.get(hi);
        double span = b.frame - a.frame;
        if (span <= 0.0) return b.value;         // 同帧重复：取后者
        double t = (frame - a.frame) / span;
        return switch (a.mode) {
            case CONSTANT -> a.value;
            case LINEAR -> a.value + (b.value - a.value) * t;
            // smoothstep：3t²-2t³。端点导数为 0，故相邻段自然平滑；
            // 这不是真正的 Bezier 手柄求解（那需要解三次方程求 x→t），
            // 但观感接近、且无需求解器与手柄数据，符合"先能用"的取舍。
            case SMOOTH -> a.value + (b.value - a.value) * (t * t * (3.0 - 2.0 * t));
        };
    }

    /** 是否存在与 {@code frame} 相距不超过 {@code tolerance} 的关键帧。 */
    public boolean hasKeyAt(double frame, double tolerance) {
        for (Key k : keys) {
            if (Math.abs(k.frame - frame) <= tolerance) return true;
        }
        return false;
    }

    /** 取最接近 {@code frame} 的关键帧下标；空通道返回 -1。 */
    public int indexNear(double frame, double tolerance) {
        int best = -1;
        double bestDist = Double.MAX_VALUE;
        for (int i = 0; i < keys.size(); i++) {
            double d = Math.abs(keys.get(i).frame - frame);
            if (d <= tolerance && d < bestDist) {
                bestDist = d;
                best = i;
            }
        }
        return best;
    }

    /**
     * 取**距离最近**的关键帧下标，**不设距离上限**；空通道返回 -1。
     *
     * <p>与 {@link #indexNear} 的区别很重要：{@code indexNear} 把 tolerance 当作
     * **最大距离**，因此"播放头落在两个键中间"时会返回 -1。
     * 直接改值需要的是"最近的键，不管多远" —— 否则会出现
     * **调了没反应**（用户视角就是"又锁死了"）。这个区别是实测踩出来的。
     */
    public int nearestIndex(double frame) {
        int best = -1;
        double bestDist = Double.MAX_VALUE;
        for (int i = 0; i < keys.size(); i++) {
            double d = Math.abs(keys.get(i).frame - frame);
            if (d < bestDist) { bestDist = d; best = i; }
        }
        return best;
    }

    /** 值域（供通道列表显示与自动缩放）。空通道返回 {0,0}。 */
    public double[] valueRange() {
        if (keys.isEmpty()) return new double[]{ 0, 0 };
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        for (Key k : keys) {
            if (k.value < lo) lo = k.value;
            if (k.value > hi) hi = k.value;
        }
        return new double[]{ lo, hi };
    }

    // ==================================================================
    // 修改
    // ==================================================================

    /**
     * 在 {@code frame} 处设值：已有同帧关键帧则改其值，否则插入新关键帧。
     *
     * <p>用 {@code tolerance} 判定"同帧"，因为拖动播放头时可能落在 47.999 而不是 48
     * （亚帧精度）。不这样做会插入一堆几乎重合的关键帧。
     *
     * @return 实际插入（true）还是更新已有（false）；帧非法时返回 false 且不修改
     */
    public boolean setKey(double frame, double value, double tolerance) {
        if (!Double.isFinite(frame) || !Double.isFinite(value)) return false;
        int idx = indexNear(frame, tolerance);
        if (idx >= 0) {
            keys.get(idx).value = value;
            return false;
        }
        Mode mode = keys.isEmpty() ? Mode.LINEAR : keys.get(keys.size() - 1).mode;
        keys.add(new Key(frame, value, mode));
        Collections.sort(keys);
        return true;
    }

    /** 删除最接近 {@code frame} 的关键帧。返回是否删除了。 */
    public boolean removeKeyNear(double frame, double tolerance) {
        int idx = indexNear(frame, tolerance);
        if (idx < 0) return false;
        keys.remove(idx);
        return true;
    }

    /**
     * 把最接近 {@code fromFrame} 的关键帧移动到 {@code toFrame}。
     *
     * <h2>拖到另一个关键帧上时的语义（重要）</h2>
     * 若 {@code toFrame} 落在**另一个**关键帧的容差内，则：
     * <ul>
     *   <li>不产生同帧重复（否则采样语义依赖内部顺序）</li>
     *   <li>**保留目标位置原有的值**，被拖动的关键帧被丢弃</li>
     * </ul>
     * 第 2 条是刻意的：用户拖 A 到 B 上，如果让 A 的值覆盖 B，
     * 就等于**静默丢掉 B 的原始值**（数据丢失，且撤销之外无法找回）。
     * 反过来"拖动者被吸收"只丢一个本来就与 B 重合的帧位置，无损。
     *
     * @return 是否移动了（true 也包括"移动到已被占用的帧"这种被吸收的情况）
     */
    public boolean moveKey(double fromFrame, double toFrame, double tolerance) {
        if (!Double.isFinite(toFrame)) return false;
        int idx = indexNear(fromFrame, tolerance);
        if (idx < 0) return false;

        // 目标位置是否已被**另一个**关键帧占用？
        int occupied = indexNear(toFrame, tolerance);
        if (occupied >= 0 && occupied != idx) {
            keys.remove(idx);   // 被吸收：丢弃拖动者，保留目标处的原值
            return true;
        }

        Key moved = keys.get(idx);
        moved.frame = toFrame;
        Collections.sort(keys);
        return true;
    }

    /** 设置最接近 {@code frame} 的关键帧的插值模式。 */
    public boolean setModeNear(double frame, double tolerance, Mode mode) {
        int idx = indexNear(frame, tolerance);
        if (idx < 0 || mode == null) return false;
        keys.get(idx).mode = mode;
        return true;
    }

    public void clear() {
        keys.clear();
    }

    /** 深拷贝（撤销快照要用）。 */
    public AnimationChannel copy() {
        AnimationChannel c = new AnimationChannel();
        for (Key k : keys) c.keys.add(new Key(k.frame, k.value, k.mode));
        return c;
    }

    /** 供存档/调试的一行摘要。 */
    public String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(keys.get(i));
        }
        return sb.append(']').toString();
    }
}
