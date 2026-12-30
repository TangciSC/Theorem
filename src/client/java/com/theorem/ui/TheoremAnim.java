package com.theorem.ui;

import imgui.moulberry92.ImGui;
import imgui.moulberry92.flag.ImGuiStyleVar;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Theorem 过渡动画基座。
 *
 * <h2>为什么必须自己写</h2>
 * Dear ImGui 是**立即模式**：每帧重新提交全部图元，本身**不保存任何随时间变化的状态**，
 * 也没有内建补间。所以"淡入""滑入""悬停渐变"只能由调用方记住"这个动画是什么时候开始的"，
 * 再按经过时间算插值。本类就是那本账。
 *
 * <h2>两种动画模型（别混用）</h2>
 * <ol>
 *   <li><b>一次性过渡</b>（{@link #popupOpen}/{@link #open}）：有明确起点与终点，
 *       用"开始时刻 + 时长 + 缓动"表达。适合菜单弹出、窗口出现、面板展开。</li>
 *   <li><b>持续趋近</b>（{@link #approach}）：没有终点时刻，每帧朝目标靠近一个比例。
 *       适合悬停高亮、颜色渐变、位置跟随。
 *       <b>用 {@code 1 - exp(-rate * dt)} 而不是固定每帧比例</b> —— 后者速度取决于帧率，
 *       掉帧时会突然变快；指数形式在任意帧率下观感一致（帧率无关）。</li>
 * </ol>
 *
 * <h2>⚠️ 三条 ImGui 侧的硬约束</h2>
 * <ol>
 *   <li>{@code pushStyleVar} 必须与 pop 数量配对，且 {@code ImGuiStyleVar.Alpha} 会影响
 *       **该区间内提交的一切**（内容 + 背景 + 边框一起淡出）—— 这正是本类做整窗淡入的手段，
 *       也是它只能在窗口内使用的原因。</li>
 *   <li>样式栈**不扩容**，越界触发原生断言终止进程（见 {@link TheoremTheme} 的说明）。
 *       本类每次最多压 1 个，不构成压力。</li>
 *   <li>动画状态存在 Java 侧静态表里，**必须有清理路径**，否则长命客户端里键会无限增长。
 *       本类做法：{@link #tick} 每帧惰性清扫超时条目，调用点不必处处记得清账。</li>
 * </ol>
 */
public final class TheoremAnim {

    private TheoremAnim() {}

    // ==================== 常量 ====================

    /** 菜单/弹窗的一次性过渡时长（秒，基准值；实际时长会除以速度倍率）。 */
    public static final float POPUP_DURATION = 0.13f;
    /** 窗口出现时长（秒，基准值）。窗口比菜单"重"，可以稍长。 */
    public static final float WINDOW_DURATION = 0.18f;
    /** 面板展开/折叠时长（秒，基准值）。 */
    public static final float PANEL_DURATION = 0.16f;

    /**
     * 全局速度倍率。1.0 = 基准速度，2.0 = 快一倍，0.5 = 慢一倍。
     *
     * <p><b>为什么用倍率而不是"每种动画各自的时长"</b>：用户说"动画太快/太慢"时，
     * 想要的是整体手感一致地变，而不是逐项去调。一个倍率同时作用于
     * 一次性过渡（除一下）与持续趋近（乘一下），保证"同一套手感"。
     *
     * <p>由 {@code TheoremConfig} 在配置载入/修改时写入，本类不反向依赖配置模块。
     * 下限取 0.25 而不是 0：0 会让所有除法结果变成无穷大/除零，
     * 而"关掉动画"应当用 {@link #setEnabled(boolean)} 表达，语义更清楚。
     */
    private static float speed = 1f;

    /** 动画总开关。关掉后所有过渡立即到达终值（等于回到 ImGui 原生瞬变行为）。 */
    private static boolean enabled = true;

    /** 设置速度倍率，自动夹到 [0.25, 4]。 */
    public static void setSpeed(float multiplier) {
        speed = multiplier < 0.25f ? 0.25f : (multiplier > 4f ? 4f : multiplier);
    }

    public static float getSpeed() {
        return speed;
    }

    /** 动画总开关。 */
    public static void setEnabled(boolean value) {
        enabled = value;
    }

    public static boolean isEnabled() {
        return enabled;
    }

    /** 把基准时长换算成实际时长（考虑速度倍率与总开关）。 */
    public static float scaled(float baseDuration) {
        if (!enabled) return 0f;          // 时长 0 → progress() 直接返回 1，等于瞬变
        return baseDuration / speed;
    }

    /** 把基准速率换算成实际速率（与时长成反比）。 */
    private static float scaledRate(float baseRate) {
        if (!enabled) return 1e9f;        // 极大速率 → 一步到位
        return baseRate * speed;
    }

    /** 弹出时的起始纵向偏移（像素）。正值表示从下方滑入。 */
    private static final float POPUP_SLIDE_PX = 7f;
    /** 菜单起始透明度：**不从 0 开始**，0 会让它"凭空冒出"一下；0.25 更连续。 */
    private static final float POPUP_MIN_ALPHA = 0.25f;
    /** 条目错峰淡入的每项延迟（秒，基准值）。菜单项逐个出现是菜单动画的经典质感。 */
    private static final float ITEM_STAGGER = 0.022f;
    /** 条目自身淡入时长（秒，基准值）。 */
    private static final float ITEM_DURATION = 0.09f;
    /**
     * 弹窗滑入的锚点：{@code key → [x, y]}，**只在弹窗出现的第一帧写入一次**。
     *
     * <p>存它的唯一目的：让位置动画有一个**固定**基准。用"当前鼠标位置"当锚点会让菜单
     * 跟着鼠标跑；用"读回的上帧位置"当锚点会让偏移累积。两者都踩过。
     *
     * <p>必须在 {@link #closed} 里清掉：不清的话下次打开会拿上一次的旧锚点，
     * 菜单就会出现在**上次右键的位置**。
     */
    private static final Map<String, float[]> POPUP_ANCHOR = new HashMap<>();
    /** 一条记录多久没被访问就判定为泄漏并清掉（秒）。 */
    private static final double STALE_SECONDS = 20.0;

    // ==================== 状态 ====================

    /** key → 一次性动画的开始时刻（秒）。 */
    private static final Map<String, Double> starts = new HashMap<>();
    /** key → 最后一次被访问的时刻，用于 {@link #tick} 清扫。 */
    private static final Map<String, Double> touched = new HashMap<>();
    /**
     * 已完成一次性动画、且**仍在显示**的 key。
     *
     * <p><b>这个集合是必需的，不是优化</b>：如果只靠 {@code starts} 判断
     * "没有记账就是刚开始"，那么动画播完删账后的**下一帧**又会被判成新开始，
     * 于是窗口每过一次时长就重启一次淡入 —— 表现为**持续闪烁**。
     * （这是本项目实际踩过的 bug：IDE 窗口一直闪。）
     *
     * <p>所以语义必须是：第一次见到 key → 开始计时；播完 → 移入本集合；
     * 窗口关闭（{@link #closed}）→ 从本集合移除，下次打开才重新计时。
     */
    private static final java.util.Set<String> done = new java.util.HashSet<>();

    private static double lastSweep;

    /**
     * 每帧调用一次（建议在渲染入口、任何动画之前调用）。
     * <p>清扫长时间未访问的键，避免长命客户端里 Map 无限增长。每 5 秒才真扫一遍，摊薄成本。
     */
    public static void tick() {
        double now = ImGui.getTime();
        if (now - lastSweep < 5.0) return;
        lastSweep = now;
        sweep(starts, now);
        sweep(touched, now);
    }

    private static void sweep(Map<String, Double> map, double now) {
        Iterator<Map.Entry<String, Double>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue() > STALE_SECONDS) it.remove();
        }
    }

    // ==================== 一次性淡入（内容切换） ====================

    /** key → 上一次记录的"内容身份"。用于检测内容变了。 */
    private static final Map<String, String> contentIds = new HashMap<>();
    /** key → 淡入开始时刻。 */
    private static final Map<String, Double> fadeStarts = new HashMap<>();

    /** 内容切换淡入时长（基准值）。要短 —— 它是"确认切换发生了"，不是表演。 */
    private static final float FADE_DURATION = 0.14f;
    /**
     * 内容淡入的起始进度。
     *
     * <p><b>刻意不从 0 开始</b>：从全透明开始会让切换的那一帧内容整体消失，
     * 看起来像闪一下（比不做动画还糟）。0.45 起步、快速到 1，
     * 观感是"内容换掉了、并迅速稳下来"，而不是"内容没了又出来"。
     */
    private static final float FADE_MIN = 0.45f;

    /**
     * 内容切换时的淡入进度（0..1）。
     *
     * <p>用途：代码编辑区换了文件、输出面板追加了新消息、状态栏文字变了 ——
     * 这类"内容整体换掉"的地方，ImGui 是**一帧内直接替换**的，看起来像闪一下。
     * 这里给一个新内容短促的淡入，把"突变"变成"切换"。
     *
     * <p><b>只在身份真的变化时重新计时</b>：如果每帧都重新计时，内容会永远处于
     * 淡入过程中的半透明状态（这是立即模式做这类动画最容易踩的坑 ——
     * 用"当前内容"当 key 而不做变化检测，等于永不停歇的脉冲）。
     *
     * @param key       稳定键，通常一个面板一个
     * @param contentId 当前内容的身份标识（例如当前文件名、消息条数）。相同则不重新计时。
     */
    public static float fadeIn(String key, String contentId) {
        if (!enabled) return 1f;
        double now = ImGui.getTime();
        String prev = contentIds.get(key);
        if (prev == null || !prev.equals(contentId)) {
            contentIds.put(key, contentId);
            fadeStarts.put(key, now);
            touched.put(key, now);
            return enabled ? FADE_MIN : 1f;   // 首帧从 FADE_MIN 起步，不从全透明开始
        }
        Double start = fadeStarts.get(key);
        if (start == null) return 1f;
        touched.put(key, now);
        float p = progress(now - start, scaled(FADE_DURATION));
        if (p >= 1f) {
            fadeStarts.remove(key);
            return 1f;
        }
        // 在 FADE_MIN..1 之间插值，而不是 0..1
        return FADE_MIN + (1f - FADE_MIN) * easeOutCubic(p);
    }

    /** 清掉内容淡入的状态（面板关闭时调用）。 */
    public static void fadeClosed(String key) {
        contentIds.remove(key);
        fadeStarts.remove(key);
    }

    // ==================== 一次性开关动画（点击类） ====================

    /** key → 开关动画上次记录的目标状态。 */
    private static final Map<String, Boolean> switchState = new HashMap<>();
    /** key → 开关动画的开始时刻。 */
    private static final Map<String, Double> switchStart = new HashMap<>();
    /** key → 开关动画的起始值（从哪出发）。 */
    private static final Map<String, Float> switchFrom = new HashMap<>();
    /**
     * key → 上一帧**真实显示**的开关值。
     *
     * <p>它是"收起也有动画"的关键：新动画的起点必须取它，而不是取 0 或目标值。
     * 因为动画播完后 {@code switchStart} 会被清掉，此时若拿"0"当起点，
     * 一按收起就会瞬间归零 —— 表现正是"只有展开有动画、收起是瞬变"。
     * 它同时让"连点到一半折返"自然成立（从当前位置往回走）。
     */
    private static final Map<String, Float> lastSwitchValue = new HashMap<>();

    /**
     * 开关类动画的时长（基准值）。
     * <p>比"趋近"模型要长一点也自然：它有明确终点，可以放心用满时长做缓动；
     * 而趋近模型拖尾很长，看着像"慢慢爬到位"。
     */
    public static final float SWITCH_DURATION = 0.18f;

    /**
     * 开关（折叠/展开、显示/隐藏）的 0..1 进度，**有明确起点与终点 + 缓动**。
     *
     * <p><b>为什么不用 {@link #panelExpand} 的趋近模型</b>：趋近是指数衰减，理论上永远
     * 到不了终点、尾巴很长；它适合"目标会随时变"的连续量（拖拽分隔条、悬停高亮），
     * 但对"点一下按钮切换"这种**离散事件**，观感是"动一下就慢悠悠爬完"，
     * 而且起点不明确（从前一帧的值出发，改了速度后手感不一致）。
     * 一次性动画则有确定的起点、终点与缓动曲线，点一下就是一段干净的动作。
     *
     * <p>实现要点：只在**目标状态变化时**才重新计时，并且把"变化那一刻的当前值"记为起点
     * （{@code switchFrom}）—— 这样动画播到一半再点一次，会从当前位置平滑折返，
     * 而不是跳回 0 或 1 重新开始。
     *
     * @param key    稳定唯一键
     * @param on     目标状态
     * @param reset  传 true 强制同步到终值（面板刚创建、或用户正在拖分隔条）
     */
    public static float switchAnim(String key, boolean on, boolean reset) {
        float target = on ? 1f : 0f;
        double now = ImGui.getTime();

        Boolean prevTarget = switchState.get(key);
        boolean changed = prevTarget == null || prevTarget != on;

        if (reset || !enabled) {
            // 强制同步或动画关闭：直接落到终值，不留任何过渡状态
            switchState.put(key, on);
            switchFrom.put(key, target);
            switchStart.remove(key);
            lastSwitchValue.put(key, target);
            touched.put(key, now);
            return target;
        }

        if (!changed) {
            // 目标没变：不在播就返回终值；在播就继续推进
            Double start = switchStart.get(key);
            if (start == null) return target;
            touched.put(key, now);
            float p = progress(now - start, scaled(SWITCH_DURATION));
            float from = switchFrom.getOrDefault(key, target);
            if (p >= 1f) {
                switchStart.remove(key);
                lastSwitchValue.put(key, target);
                return target;
            }
            float v = from + (target - from) * easeOutCubic(p);
            lastSwitchValue.put(key, v);
            return v;
        }

        // 目标变了 → 开一段新动画。
        // **起点取"上一帧真实显示的值"**（lastSwitchValue），不是取目标值也不是取 0。
        // 这一点是"收起没有动画"的关键：动画播完后 start 已被清掉，
        // 若此时起点取"上一次的目标状态"还能对，但取 fallback(target,0) 就会从 0 起
        // —— 于是一按收起就瞬间归零，看起来就是"没有收起动画"。
        // 用上一帧显示值则天然支持"连点到一半折返"。
        float from = lastSwitchValue.getOrDefault(key, target);
        switchFrom.put(key, from);
        switchStart.put(key, now);
        switchState.put(key, on);
        touched.put(key, now);
        // 保留 lastSwitchValue 不动：本帧返回值是 from，而调用方本帧的目标高度
        // **还是旧状态**（折叠按钮同一帧才改状态、高度下一帧才反映），于是
        // 高度 = 22 + (旧目标高 - 22) × from 在 from=0 时**直接塌到 22** ——
        // 表现就是"一按收起就闪回、完全没有动画"。
        // （由 e0 诊断定位：切换帧起点本该 1.00，实际 0.00。）
        return from;                    // 本帧从起点开始，下一帧起缓动
    }

    /**
     * 只读查询某个开关动画的当前值（**不推进计时**）。
     *
     * <p>用于"一处推进、多处读取"：推进只能在布局阶段做一次，
     * 渲染阶段若再推进一次，动画就会跑双倍速。
     *
     * @param key 与 {@link #switchAnim} 相同的键
     * @param on  目标状态（仅用于完全没有记录时兜底）
     */
    public static float switchValue(String key, boolean on) {
        Float last = lastSwitchValue.get(key);
        if (last == null) return on ? 1f : 0f;
        return last;
    }

    // ==================== 面板展开 / 折叠 ====================

    /** key → 面板展开度（0=完全折叠，1=完全展开）。 */
    private static final Map<String, Float> panelState = new HashMap<>();
    /** key → 单值趋近状态。用于按钮悬停、指示点这类"没有终点的连续变化"。 */
    private static final Map<String, Float> valueState = new HashMap<>();

    /**
     * 每个 key 最近一次被推进的帧号，用于实现"**同一帧只推进一次**"。
     *
     * <p><b>这是必需的，不是优化。</b>立即模式里同一个 key 很容易在一帧内被问到两次：
     * 例如面板展开度，布局阶段要算高度、渲染阶段又要取一次。
     * 而 {@link #approach} 每调用一次就按 {@code dt} 推进一次 ——
     * 于是同一帧推进两次 = **动画速度直接翻倍**，而且随"这个 key 一帧被问几次"而变化，
     * 表现是"有的面板展开偏快、有的正常"，很难联想到根因。
     *
     * <p>做法：记住 key 最后被推进的帧号，同一帧再来就直接返回当前值、不再推进。
     * 用 {@code ImGui.getFrameCount()} 而不是 {@code getTime()}：帧号是整数、
     * 比较可靠，不会因为同一帧内时间推进而误判。
     */
    private static final Map<String, Integer> lastAdvanceFrame = new HashMap<>();

    /**
     * 本帧是否已经推进过该 key；返回 true 表示"已推进，别再动"。
     * <p>顺带在换帧时更新记录。
     */
    private static boolean alreadyAdvanced(String key) {
        int frame = ImGui.getFrameCount();
        Integer last = lastAdvanceFrame.get(key);
        if (last != null && last == frame) return true;
        lastAdvanceFrame.put(key, frame);
        return false;
    }

    /** 面板展开度趋近速率（基准值）。面板比菜单"重"，用 12 而不是 20。 */
    private static final float PANEL_RATE = 12f;

    /**
     * 面板展开/折叠的连续展开度（0..1）。
     *
     * <p>与一次性过渡的区别：折叠只是一个 boolean 状态切换，没有"开始时刻"，
     * 所以用**趋近**模型 —— 每帧朝目标靠近一点，得到自然的展开过程。
     * 配合 {@link #approach} 的帧率无关特性，掉帧时也不会忽快忽慢。
     *
     * <p><b>首帧直接落到终值</b>（不做动画）：否则面板会在界面打开的那一瞬间
     * 从折叠态展开一次，看起来像抖了一下。
     *
     * @param key      稳定唯一键
     * @param expanded 目标状态
     * @param reset    传 true 强制重置到终值（面板刚创建、或用户刚拖过分隔条）
     */
    public static float panelExpand(String key, boolean expanded, boolean reset) {
        float target = expanded ? 1f : 0f;
        Float cur = panelState.get(key);
        if (cur == null || reset || !enabled) {
            panelState.put(key, target);
            return target;
        }
        // 同一帧第二次被问到（布局一次、渲染一次）→ 直接返回，不再推进。
        // 少了这一步动画会跑双倍速，见 lastAdvanceFrame 的说明。
        if (alreadyAdvanced(key)) return cur;

        float next = approach(cur, target, PANEL_RATE);
        // 到达终值就吸附，避免永远停在 0.999 而多算一帧
        if (Math.abs(next - target) < 0.002f) next = target;
        panelState.put(key, next);
        return next;
    }

    public static float panelExpand(String key, boolean expanded) {
        return panelExpand(key, expanded, false);
    }

    /** 面板被销毁/关闭时清账。 */
    public static void panelClosed(String key) {
        panelState.remove(key);
    }

    /**
     * 按 key 记录并推进一个浮点值（帧率无关）。
     *
     * <p>典型用法：{@code float h = TheoremAnim.value("some.key", target, 14f);} ——
     * 状态按 key 存在本类里，调用点不必各自加字段。这在立即模式里很关键：
     * 每个动画都要一个变量，散落各处很快就会失控。
     *
     * <p><b>同一帧只推进一次</b>：若某帧内被问多次，后续调用只返回当前值。
     * 这不是优化而是必需 —— 立即模式里同一个 key 很容易一帧被问两次
     * （例如面板展开度：布局阶段算高度一次、渲染阶段取一次），
     * 推进两次就等于动画跑双倍速，而且症状随"被问几次"变化，非常难查。
     *
     * @param key    稳定唯一键（同一帧内不可重复用于不同语义）
     * @param target 目标值
     * @param rate   趋近速率（基准值，会被速度倍率缩放）
     */
    public static float value(String key, float target, float rate) {
        Float cur = valueState.get(key);
        if (cur == null || !enabled) {
            valueState.put(key, target);
            lastAdvanceFrame.put(key, ImGui.getFrameCount());
            return target;
        }
        if (alreadyAdvanced(key)) return cur;

        float next = approach(cur, target, rate);
        if (Math.abs(next - target) < 0.001f) next = target;
        valueState.put(key, next);
        return next;
    }

    /** 帧缓存：key → 本帧算出的悬停度（供 {@link #hoverOf} 用）。 */
    private static final Map<String, Float> hoverCache = new HashMap<>();

    /**
     * 控件悬停度（0..1），**保证同一帧只推进一次**。
     *
     * <p>专为 {@code TheoremTheme.animatedButton} 这类"先取颜色 → 提交控件 → 再按真实悬停推进"
     * 的用法设计：那种用法一帧会问两次同一个 key，两次都推进就会变成双倍速。
     * 这里用帧缓存把第二次变成纯读取。
     *
     * <p>首帧直接返回目标值（不做动画）：否则界面刚出现时所有控件会从"未悬停"亮一下。
     *
     * @param key     稳定唯一键
     * @param hovered 这一帧的真实悬停状态
     * @param rate    趋近速率（基准值）
     */
    public static float hoverOf(String key, boolean hovered, float rate) {
        int frame = ImGui.getFrameCount();
        Float cached = hoverCache.get(key);
        Integer lastFrame = lastAdvanceFrame.get(key);
        if (cached != null && lastFrame != null && lastFrame == frame) {
            return cached;                 // 本帧已算过 → 纯读取
        }
        float target = hovered ? 1f : 0f;
        Float cur = valueState.get(key);
        float next;
        if (cur == null || !enabled) {
            next = target;
        } else {
            next = approach(cur, target, rate);
            if (Math.abs(next - target) < 0.001f) next = target;
        }
        valueState.put(key, next);
        hoverCache.put(key, next);
        lastAdvanceFrame.put(key, frame);
        return next;
    }

    /** 只读地取一个 key 的当前值（不推进）。没有记录时返回 0。 */
    public static float peek(String key) {
        Float v = valueState.get(key);
        return v == null ? 0f : v;
    }

    /** 清掉一个 key 的值状态（控件消失时调用，避免状态表长期膨胀）。 */
    public static void forget(String key) {
        valueState.remove(key);
    }

    // ==================== 通用工具 ====================

    /** 当前时刻（秒）。调用方自己记账时用。 */
    public static double now() {
        return ImGui.getTime();
    }

    /** 把"已过时间 / 时长"夹到 0..1。 */
    public static float progress(double elapsed, float duration) {
        if (duration <= 0f) return 1f;
        float p = (float) (elapsed / duration);
        return p < 0f ? 0f : (p > 1f ? 1f : p);
    }

    /**
     * 帧率无关的指数趋近：把 {@code current} 朝 {@code target} 推进。
     *
     * <p>{@code rate} 的语义是"每秒收敛掉约 (1-e^-rate) 的差距"：
     * rate=12 约 100ms 收敛 70%，适合悬停高亮；rate=25 更快，适合位置跟随。
     *
     * <p><b>为什么不用 {@code current += (target-current) * 0.2f}</b>：
     * 那是"每帧固定比例"，帧率一降（144Hz → 30fps）动画就慢一倍。
     * 这里用 {@code dt} 归一化，任意帧率下观感一致。
     */
    public static float approach(float current, float target, float rate) {
        float dt = ImGui.getIO().getDeltaTime();
        if (dt <= 0f) return current;
        if (dt > 0.1f) dt = 0.1f;          // 卡顿/断点后的 dt 尖峰夹住，避免"瞬间跳到位"
        float k = 1f - (float) Math.exp(-scaledRate(rate) * dt);
        return current + (target - current) * k;
    }

    /** 两个 hex 颜色之间按 t 线性插值。 */
    public static int lerpColor(int hexFrom, int hexTo, float t) {
        int r = Math.round(lerp((hexFrom >> 16) & 0xFF, (hexTo >> 16) & 0xFF, t));
        int g = Math.round(lerp((hexFrom >> 8) & 0xFF, (hexTo >> 8) & 0xFF, t));
        int b = Math.round(lerp(hexFrom & 0xFF, hexTo & 0xFF, t));
        return ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    public static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    // ==================== 缓动 ====================

    /** 起步快、收尾慢。界面上绝大多数一次性过渡都该用它（线性会有"啪"一下停住的感觉）。 */
    public static float easeOutCubic(float t) {
        float u = 1f - t;
        return 1f - u * u * u;
    }

    /** 两端慢、中间快。位移较大时用。 */
    public static float easeInOutCubic(float t) {
        return t < 0.5f ? 4f * t * t * t : 1f - (float) Math.pow(-2f * t + 2f, 3) / 2f;
    }

    /**
     * 轻微过冲的"弹到位"。用于出现类动画（窗口、面板）。
     * <p>刻意把过冲压到约 3%：DCC 工具要"稳"，过冲大了会显得轻浮。
     */
    public static float easeOutBackSoft(float t) {
        final float c1 = 1.20f, c3 = c1 + 1f;
        float u = t - 1f;
        return 1f + c3 * u * u * u + c1 * u * u;
    }

    // ==================== 弹窗 / 菜单 ====================

    /**
     * 菜单/弹窗开启动画：在 {@code Begin()} **之后**、任何控件之前调用。
     *
     * <p>做两件事：
     * <ol>
     *   <li><b>压入 {@code ImGuiStyleVar.Alpha}</b>，让整个窗口（内容 + 背景 + 边框）一起淡入。
     *       这是不碰原生层就能整窗淡出的唯一通道 —— 本绑定没有 {@code setWindowBgAlpha}，
     *       只有 {@code setNextWindowBgAlpha}，而后者对**已打开**的窗口无效。</li>
     *   <li><b>位置滑入</b>：读当前窗口位置、加剩余偏移、写回，每帧重设。
     *       ImGui 自己算菜单位置（贴鼠标/条目），我们不知道那个值，所以用"读—改—写"。</li>
     * </ol>
     *
     * <p><b>必须与 {@link #popupEnd} 配对</b>（它 pop 掉这里压入的 Alpha）。
     *
     * @return 动画进度 0→1，可直接喂给 {@link #itemAlpha} 做条目错峰
     */
    public static float popupOpen(String key) {
        // 已播完（且弹窗仍开着）→ 直接终值，绝不重新计时。
        // 少了这一步，菜单会每 0.13 秒重启一次滑入 = 持续抖动。
        if (done.contains(key)) return 1f;

        double now = ImGui.getTime();
        Double start = starts.get(key);
        if (start == null) {
            start = now;
            starts.put(key, start);
        }
        touched.put(key, now);

        float p = progress(now - start, scaled(POPUP_DURATION));
        if (p >= 1f) {
            starts.remove(key);            // 停止计时
            done.add(key);                 // 但记住"已播完"，避免下一帧重来
            return 1f;
        }
        float eased = easeOutCubic(p);
        float remain = 1f - eased;

        // 位置滑入：**锚点只在弹窗出现的第一帧取样一次**，之后一直用这个固定值。
        //
        // ⚠️ 这里连续踩过两个坑，都记下来：
        //
        // 坑一：原先写成 `setWindowPos(getWindowPosX(), getWindowPosY() + 偏移)` ——
        //   读回的是**上一帧自己设过的位置**，偏移帧帧叠加，菜单一帧比一帧往下跑，
        //   最终远远偏离点击处（实机现象：红色点击点在菜单上方几十像素）。
        //   根因是立即模式里"读回自己写过的值再改写"要求基准稳定，而弹窗位置由 ImGui 算。
        //
        // 坑二：改成锚"当前鼠标位置"后又出现新问题 —— **鼠标一动菜单就跟着跑**。
        //   因为每帧都重新读鼠标，锚点本身在变。
        //
        // 正解：出现的第一帧取样一次（那一刻鼠标还在点击处没动，正好等于 ImGui 的落点），
        // 存进 POPUP_ANCHOR，之后所有帧都用这同一个值。于是：
        //   · 偏移相对固定锚点 → 不会累积；
        //   · 锚点不随鼠标变 → 动画期间菜单不动。
        float[] anchor = POPUP_ANCHOR.get(key);
        if (anchor == null) {
            var mouse = ImGui.getIO().getMousePos();
            anchor = new float[] { mouse.x, mouse.y };
            POPUP_ANCHOR.put(key, anchor);
        }

        float slide = POPUP_SLIDE_PX * remain;
        float px = anchor[0];
        float py = anchor[1] + slide;
        // 夹到视口内：弹出菜单贴边时 ImGui 本来会把它翻到上方，
        // 若我们硬钉在视口外，菜单会被裁掉一半。
        var vp = ImGui.getMainViewport();
        if (vp != null) {
            float vx = vp.getWorkPosX(), vy = vp.getWorkPosY();
            float vw = vp.getWorkSizeX(), vh = vp.getWorkSizeY();
            float w = ImGui.getWindowSizeX(), h = ImGui.getWindowSizeY();
            if (px + w > vx + vw) px = vx + vw - w;
            if (py + h > vy + vh) py = vy + vh - h;
            if (px < vx) px = vx;
            if (py < vy) py = vy;
        }
        ImGui.setWindowPos(px, py);

        ImGui.pushStyleVar(ImGuiStyleVar.Alpha, POPUP_MIN_ALPHA + (1f - POPUP_MIN_ALPHA) * eased);
        return eased;
    }

    /**
     * 与 {@link #popupOpen} 配对收尾：在弹窗内容渲染完、{@code End()} 之前调用。
     *
     * <p>只有动画仍在播放时 {@link #popupOpen} 才压了 Alpha，所以这里必须问**同一笔账**
     * （看的是 {@code starts} 而不是 {@code done}），否则会多 pop 一次、把外层样式弹掉。
     */
    public static void popupEnd(String key) {
        if (starts.containsKey(key)) ImGui.popStyleVar();
    }

    /**
     * 第 {@code index} 个菜单条目的错峰透明度：条目逐个出现。
     *
     * <p>用法：{@code TheoremTheme.pushColor(ImGuiCol.Text, TheoremTheme.TEXT, TheoremAnim.itemAlpha(key, i));}
     * 走文字色而不是整项 alpha，好处是它同时作用于图标与文字，不必各写一遍。
     */
    public static float itemAlpha(String key, int index) {
        Double start = starts.get(key);
        if (start == null) return 1f;
        float elapsed = (float) (ImGui.getTime() - start) - index * scaled(ITEM_STAGGER);
        if (elapsed <= 0f) return 0f;
        return easeOutCubic(progress(elapsed, scaled(ITEM_DURATION)));
    }

    /**
     * 弹窗/窗口已关闭：清账，让下次打开重新播放动画。
     *
     * <p><b>不清账的后果有两个方向，都会出问题</b>：
     * <ul>
     *   <li>不清 {@code starts} 的"关闭"路径 → 下次打开时 {@code start} 还是旧值，
     *       进度直接算成 1，表现为"第二次打开没有动画"。</li>
     *   <li>不清 {@code done}（已完成记忆）→ 关了再开也不会播放动画。
     *       这看起来"无害"，但配合"完成后必须记住已完成"的设计就变成必需 ——
     *       两个集合必须一起清，否则状态自相矛盾。</li>
     * </ul>
     */
    public static void closed(String key) {
        starts.remove(key);
        touched.remove(key);
        done.remove(key);
        // 锚点必须一起清：留着会让下次打开沿用上一次右键的位置。
        POPUP_ANCHOR.remove(key);
    }

    // ==================== 窗口出现 ====================

    /**
     * 窗口开启动画：返回进度 0→1。
     *
     * <p>与弹窗不同，**顶层窗口不该由本类直接改位置** —— 用户可能已经把它拖到某处，
     * 每帧改位置会和拖动打架。所以这里只给进度，由调用方决定用在哪。
     *
     * <p><b>返回值已夹到 0..1</b>：缓动带轻微过冲（{@link #easeOutBackSoft} 峰值约 1.145），
     * 但那只能用于尺寸这类"过冲无副作用"的量。alpha 一旦超过 1 会与
     * {@code setNextWindowBgAlpha} 的内部夹取不一致，动画中段出现跳变，所以这里先夹住。
     *
     * @param key  稳定唯一键，通常用窗口标题
     * @param open 该窗口当前是否打开；传 false 表示已关闭，会清账（下次打开重新播放）
     */
    public static float open(String key, boolean open) {
        if (!open) {
            closed(key);
            return 1f;
        }
        // 已完成过 → 直接返回 1，绝不重新计时（否则窗口会周期性重启淡入 = 闪烁）
        if (done.contains(key)) return 1f;

        double now = ImGui.getTime();
        Double start = starts.get(key);
        if (start == null) {
            start = now;
            starts.put(key, start);
        }
        touched.put(key, now);
        float p = progress(now - start, scaled(WINDOW_DURATION));
        if (p >= 1f) {
            starts.remove(key);
            done.add(key);
            return 1f;
        }
        float eased = easeOutBackSoft(p);
        return eased < 0f ? 0f : (eased > 1f ? 1f : eased);
    }

    /** 是否有某个 key 正在播开启动画。 */
    public static boolean isOpening(String key) {
        return starts.containsKey(key);
    }

    /**
     * 窗口背景淡入：**必须在该窗口的 Begin 之前调用**（走 {@code setNextWindowBgAlpha}，
     * 只对下一个窗口生效），并在 Begin 之后用 {@link #applyAlpha} 补齐内容与边框。
     *
     * <p>为什么窗口要两段式：前者只影响背景矩形且必须在 Begin 前设；后者影响区间内一切图元
     * 但必须在窗口内设。两者合起来才是完整的淡入。
     */
    public static boolean beginWindowFade(float progress) {
        if (progress >= 1f) return false;
        ImGui.setNextWindowBgAlpha(Math.max(0f, Math.min(1f, progress)));
        return true;
    }

    /**
     * 窗口内容淡入：在 {@code Begin()} 之后调用。
     *
     * @return 是否已压入 Alpha（供 finally 里决定是否 pop）
     */
    public static boolean applyAlpha(float progress) {
        if (progress >= 1f) return false;
        ImGui.pushStyleVar(ImGuiStyleVar.Alpha, Math.max(0f, Math.min(1f, progress)));
        return true;
    }

    /**
     * 与 {@link #applyAlpha} 配对：在窗口体结束处（{@code End()} 之前）调用。
     * <p>调用点必须放进 {@code finally} —— 窗口体抛异常时若漏 pop，
     * 界面会永久带着那次动画的透明度，症状诡异且极难定位。
     */
    public static void popAlpha() {
        ImGui.popStyleVar();
    }

    // ==================== 诊断（供主题测试页显示） ====================

    /** 正在记账的键数量。持续增长说明有动画没走清理路径 —— 是泄漏信号。 */
    public static int activeCount() {
        return starts.size();
    }

    /** 内部状态摘要，便于在测试页一眼看出有没有泄漏。 */
    public static String debugSummary() {
        return "anim keys=" + starts.size() + " touched=" + touched.size();
    }
}
