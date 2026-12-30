package com.morescript.tools.nodegraph.anim;

/**
 * 把通道的值域映射到轨道的像素纵向区间（曲线编辑器的纵向变换）。
 *
 * <h2>为什么单独成类</h2>
 * <p>这是曲线渲染的正确性核心，且有几个必须处理的退化情形 —— 放在绘制代码里内联就
 * 无法单测（绘制需要 ImGui 上下文）。抽出来后是纯函数，可脱离游戏验证：
 * <ul>
 *   <li><b>常量通道</b>（值域上下界相等）：分母为 0，必须撑开一个可视区间，
 *       否则要么除零、要么曲线被压在一条边上不可见；</li>
 *   <li><b>值域倒退</b>（hi &lt; lo，理论上不该发生但外部数据可能损坏）：自动交换；</li>
 *   <li><b>非有限值</b>：NaN 值不能让整条曲线跑到屏幕外。</li>
 * </ul>
 *
 * <h2>方向约定</h2>
 * <p>ImGui 的 Y 向下增长，而数值**越大应当越靠上**，因此映射是反向的：
 * {@code lo → yBot}、{@code hi → yTop}。
 */
public final class LaneMapping {

    /** 常量通道撑开后保留的最小值域跨度（保证曲线可见且不除零）。 */
    private static final double MIN_SPAN = 0.5;

    private final double lo;
    private final double span;
    private final float yTop;
    private final float yBot;

    /**
     * @param valueLo 值域下界
     * @param valueHi 值域上界
     * @param yTop    轨道顶（对应**最大值**）
     * @param yBot    轨道底（对应**最小值**）
     */
    public LaneMapping(double valueLo, double valueHi, float yTop, float yBot) {
        // 非法输入退化为 [0,1]，避免 NaN 传遍整条绘制链
        if (!Double.isFinite(valueLo)) valueLo = 0.0;
        if (!Double.isFinite(valueHi)) valueHi = 1.0;
        if (valueHi < valueLo) { double t = valueLo; valueLo = valueHi; valueHi = t; }
        double s = valueHi - valueLo;
        if (s < MIN_SPAN) {
            // 常量通道：以中心撑开一个区间，让曲线落在轨道中间
            double mid = (valueLo + valueHi) / 2.0;
            if (!Double.isFinite(mid)) mid = 0.0;
            valueLo = mid - MIN_SPAN / 2.0;
            valueHi = mid + MIN_SPAN / 2.0;
            s = MIN_SPAN;
        }
        this.lo = valueLo;
        this.span = s;
        this.yTop = yTop;
        this.yBot = yBot;
    }

    /** 由通道自动取值域。 */
    public static LaneMapping of(AnimationChannel c, float yTop, float yBot) {
        double[] r = c == null ? new double[]{ 0, 1 } : c.valueRange();
        return new LaneMapping(r[0], r[1], yTop, yBot);
    }

    /**
     * 值 → 屏幕 Y。值超出值域时**夹取**（曲线不会跑出轨道）。
     *
     * <p>三类非有限值分开处理 —— 初版用一句 {@code !isFinite → yBot} 把 {@code +Inf}
     * 和 {@code NaN} 混为一谈，结果 {@code +Inf}（应当是**最大值**）落到了底沿。
     * 由 {@code LaneCheck} 抓到：
     * <ul>
     *   <li>{@code +Inf} → 夹到顶（它是最大值）</li>
     *   <li>{@code -Inf} → 夹到底（它是最小值）</li>
     *   <li>{@code NaN} → 落到底沿（无位置可言；关键是绝不能让 NaN 传进绘制坐标）</li>
     * </ul>
     */
    public float toY(double value) {
        if (Double.isNaN(value)) return yBot;
        if (value == Double.POSITIVE_INFINITY) return yTop;
        if (value == Double.NEGATIVE_INFINITY) return yBot;
        double t = (value - lo) / span;
        if (t < 0.0) t = 0.0;
        if (t > 1.0) t = 1.0;
        return (float) (yBot - t * (yBot - yTop));
    }

    public double lo() { return lo; }
    public double hi() { return lo + span; }
    public float yTop() { return yTop; }
    public float yBot() { return yBot; }
}
