package com.morescript.tools.geonodes.nodes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.morescript.tools.nodegraph.ColorFunc;
import com.morescript.tools.geonodes.core.ExecContext;
import com.morescript.tools.geonodes.core.GeoNode;
import com.morescript.tools.geonodes.core.GeoNodeRegistry;
import com.morescript.tools.geonodes.core.GeometrySet;
import com.morescript.tools.geonodes.core.NodeDef;
import com.morescript.tools.geonodes.core.PortDef;
import com.morescript.tools.geonodes.core.SocketType;
import com.morescript.tools.geonodes.core.SocketValue;
import com.morescript.tools.geonodes.core.WidgetKind;
import com.morescript.tools.geonodes.core.WidgetSpec;

/**
 * 节点实现的共享工具：**默认值的唯一来源是注册表**（{@code PortDef.defaultValue} / {@code WidgetSpec.defaultValue}），
 * 节点 lambda 里不重复写一份默认值，避免"UI 显示 1.0、求值却是别的值"的漂移（旧 RuleGraph 的教训）。
 *
 * <p>为什么这里要经 {@link GeoNodeRegistry#defOf(String)} 反查 NodeDef：{@link com.morescript.tools.geonodes.core.NodeExec}
 * 的签名是 {@code exec(ExecContext, GeoNode, SocketValue[])}，没有 NodeDef 参数，而
 * {@link ExecContext#widgetString(GeoNode, NodeDef, String)} 需要 NodeDef。求值只发生在图求值期
 * （注册表早已初始化完毕），因此反查是安全的；若将来把 NodeDef 传进 exec，本类可整体删除。
 *
 * <p>色带（RAMP）的 props 数据直接复用旧系统的纯函数库 {@link ColorFunc.RampStop} 与
 * {@link ColorFunc#rampEvaluate}，与旧 RuleGraph 的 color_ramp 节点共享同一套色带语义
 * （避免两套插值算法漂移）。
 */
public final class NodesSupport {

    private NodesSupport() {}


    // ------------------------------------------------------------------
    // 注册表反查
    // ------------------------------------------------------------------

    /** 当前节点的 NodeDef（未知类型返回 UNKNOWN 占位，永不 null）。 */
    static NodeDef self(GeoNode node) {
        return GeoNodeRegistry.defOf(node == null ? null : node.typeId);
    }

    /** 第 idx 个输入端口的注册表默认值；越界/为 null 时返回 null。 */
    private static Object inputDefault(GeoNode node, int idx) {
        NodeDef d = self(node);
        if (idx < 0 || idx >= d.inputs().size()) return null;
        return d.inputs().get(idx).defaultValue();
    }

    // ------------------------------------------------------------------
    // 输入读取（类型归一化 + Field 防御都交给 ExecContext；默认值来自注册表）
    // ------------------------------------------------------------------

    static float inFloat(ExecContext ctx, GeoNode node, SocketValue[] in, int idx) {
        Object d = inputDefault(node, idx);
        return ctx.inFloat(node, in, idx, d instanceof Number n ? n.floatValue() : 0f);
    }

    static int inInt(ExecContext ctx, GeoNode node, SocketValue[] in, int idx) {
        Object d = inputDefault(node, idx);
        return ctx.inInt(node, in, idx, d instanceof Number n ? n.intValue() : 0);
    }

    static float[] inVec3(ExecContext ctx, GeoNode node, SocketValue[] in, int idx) {
        Object d = inputDefault(node, idx);
        if (d instanceof float[] f && f.length >= 3) {
            return ctx.inVec3(node, in, idx, f[0], f[1], f[2]);
        }
        return ctx.inVec3(node, in, idx, 0f, 0f, 0f);
    }

    static GeometrySet inGeometry(ExecContext ctx, SocketValue[] in, int idx) {
        return ctx.inGeometry(in, idx);
    }

    /** 节点级 COMBO 的当前值（props 优先，回退注册表控件默认值）。 */
    static String widgetString(ExecContext ctx, GeoNode node, String propKey) {
        return ctx.widgetString(node, self(node), propKey);
    }

    /** 节点级 BOOL 的当前值（props 优先，回退注册表控件默认值）。 */
    static boolean widgetBool(ExecContext ctx, GeoNode node, String propKey) {
        return ctx.widgetBool(node, self(node), propKey);
    }

    // ------------------------------------------------------------------
    // 字段判定
    // ------------------------------------------------------------------

    /** 任一输入是惰性字段（该节点走字段组合路径）。 */
    static boolean anyField(SocketValue[] in) {
        if (in == null) return false;
        for (SocketValue v : in) {
            if (v != null && v.isField()) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 输出构造
    // ------------------------------------------------------------------

    static SocketValue[] outs(SocketValue... values) {
        return values;
    }

    static SocketValue[] none() {
        return new SocketValue[0];
    }

    // ------------------------------------------------------------------
    // 端口/控件构造辅助
    // ------------------------------------------------------------------

    /**
     * VECTOR 端口的行内控件。
     *
     * <p><b>契约缺口（已报告 Lead）</b>：{@code WidgetKind} 没有 VECTOR 三分量种类
     * （INT/FLOAT/FLOAT_SLIDER/BOOL/COMBO/COLOR/TEXT），而 spec 又要求"VECTOR inline float[3]（3 分量 drag）"。
     * 这里的折中是：沿用 {@code WidgetKind.FLOAT} 作类型标记，{@code defaultValue} 传 float[3]，
     * 由编辑器 UI 按 {@code PortDef.type() == VECTOR} 决定渲染成 3 个 drag 分量（值仍从同一个
     * WidgetSpec 读 min/max/default，props 键 = 端口 id）。若后续给 WidgetKind 增加 VECTOR，
     * 只需改这一个工厂。
     */
    static WidgetSpec vec3InlineWidget(String portId, float dx, float dy, float dz, float min, float max) {
        return new WidgetSpec(WidgetKind.FLOAT, portId, null, min, max,
                new float[]{dx, dy, dz}, "%.3f", null, null, null, null);
    }

    /** 数值端口（dragFloat）的行内控件。 */
    static WidgetSpec floatInlineWidget(String portId, float def, float min, float max) {
        return WidgetSpec.floatWidget(portId, null, def, min, max);
    }

    /** 整数端口（dragInt）的行内控件。 */
    static WidgetSpec intInlineWidget(String portId, int def, int min, int max) {
        return WidgetSpec.intWidget(portId, null, def, min, max);
    }

    /** 整数滑条端口（sliderInt）的行内控件。 */
    static WidgetSpec intSliderInlineWidget(String portId, int def, int min, int max) {
        return new WidgetSpec(WidgetKind.INT, portId, null, min, max, def, "%d", null, null, null, null);
    }

    /** FLOAT 输入端口（inline dragFloat + 默认值）。 */
    static PortDef floatInlineWidgetPort(String portId, String nameKey, float def, float min, float max) {
        return PortDef.input(portId, nameKey, com.morescript.tools.geonodes.core.SocketType.FLOAT,
                def, floatInlineWidget(portId, def, min, max));
    }

    /** INT 输入端口（inline dragInt + 默认值）。 */
    static PortDef intInlineWidgetPort(String portId, String nameKey, int def, int min, int max) {
        return PortDef.input(portId, nameKey, com.morescript.tools.geonodes.core.SocketType.INT,
                def, intInlineWidget(portId, def, min, max));
    }

    /** INT 输入端口（inline sliderInt + 默认值）。 */
    static PortDef intSliderInlineWidgetPort(String portId, String nameKey, int def, int min, int max) {
        return PortDef.input(portId, nameKey, com.morescript.tools.geonodes.core.SocketType.INT,
                def, intSliderInlineWidget(portId, def, min, max));
    }

    /** 带默认值的 VECTOR 输入端口（inline 控件 + float[3] 默认值）。 */
    static PortDef vec3Port(String portId, String nameKey, float dx, float dy, float dz,
                            float min, float max) {
        return PortDef.input(portId, nameKey, com.morescript.tools.geonodes.core.SocketType.VECTOR,
                new float[]{dx, dy, dz}, vec3InlineWidget(portId, dx, dy, dz, min, max));
    }

    /** BOOL 输入端口（inline checkbox + 默认值），用于字段/单值两态布尔口。 */
    static PortDef boolFieldPort(String portId, String nameKey, boolean def) {
        return PortDef.fieldInput(portId, nameKey, SocketType.BOOL, def,
                WidgetSpec.boolWidget(portId, null, def));
    }

    /** VECTOR 字段/单值两态输入端口（inline 3 分量 + 默认值）。 */
    static PortDef vec3FieldPort(String portId, String nameKey, float dx, float dy, float dz,
                                 float min, float max) {
        return PortDef.fieldInput(portId, nameKey, SocketType.VECTOR,
                new float[]{dx, dy, dz}, vec3InlineWidget(portId, dx, dy, dz, min, max));
    }

    /** FLOAT 字段/单值两态输入端口（inline dragFloat + 默认值）。 */
    static PortDef floatFieldPort(String portId, String nameKey, float def, float min, float max) {
        return PortDef.fieldInput(portId, nameKey, SocketType.FLOAT, def,
                floatInlineWidget(portId, def, min, max));
    }

    // ------------------------------------------------------------------
    // 色带（RAMP）：数据 = node.props[propKey] = List<ColorFunc.RampStop>
    // ------------------------------------------------------------------

    /** 默认两色标：pos0 黑(alpha 1) → pos1 白(alpha 1)。每次返回新列表（RampStop 可变，不共享）。 */
    public static List<ColorFunc.RampStop> defaultRampStops() {
        List<ColorFunc.RampStop> out = new ArrayList<>(2);
        out.add(new ColorFunc.RampStop(0.0, 0.0, 0.0, 0.0, 1.0));
        out.add(new ColorFunc.RampStop(1.0, 1.0, 1.0, 1.0, 1.0));
        return out;
    }

    /**
     * 读取节点的色带数据（props[propKey]），并对"非 RampStop 列表"做**容错 + 写回默认**。
     *
     * <p>过渡期背景：Gson 反序列化后 props 里可能是 {@code List<LinkedTreeMap>}；
     * 正常路径由 {@code GeoGraphIo} 归一成 {@code List<RampStop>}（Lead 负责），但节点侧仍要
     * 独立容错 —— 否则一旦某条加载路径漏归一，color_ramp 会静默输出全黑。
     *
     * @return 按 pos 升序的色标副本（非空；至少两个色标）
     */
    public static List<ColorFunc.RampStop> readRampStops(GeoNode node, String propKey) {
        Object raw = node == null ? null : node.props.get(propKey);
        if (raw instanceof List<?> list && !list.isEmpty()) {
            List<ColorFunc.RampStop> out = new ArrayList<>(list.size());
            boolean ok = true;
            for (Object o : list) {
                if (o instanceof ColorFunc.RampStop s) {
                    out.add(new ColorFunc.RampStop(s.pos, s.r, s.g, s.b, s.a));
                } else {
                    ok = false;
                    break;
                }
            }
            if (ok && !out.isEmpty()) {
                out.sort(Comparator.comparingDouble(s -> s.pos));
                return out;
            }
        }
        List<ColorFunc.RampStop> def = defaultRampStops();
        if (node != null) node.props.put(propKey, def);   // 容错：写回默认，保证 UI 与求值一致
        return def;
    }

    // ------------------------------------------------------------------
    // 节点创建：把注册表默认值写入 props（缺省值唯一来源）
    // ------------------------------------------------------------------

    /**
     * 新节点属性初始化（供编辑器/AI 等创建节点处调用）：把端口默认值、inline 控件默认值、
     * 节点级控件默认值写入 {@code node.props}（**已存在的键不覆盖**）。
     *
     * <p>RAMP 控件没有标量默认值（{@code WidgetSpec.ramp} 的 defaultValue 为 null），
     * 这里补写 {@link #defaultRampStops()} —— 这就是"色带默认两色标在节点创建时写入 props"的入口。
     * 若编辑器自行实现初始化（{@code GeoNodeEditorWindow.initNodeProps}），应同样对 RAMP 调本方法，
     * 否则首帧 exec 会走 {@link #readRampStops} 的容错路径（结果相同，只是晚一步写回）。
     */
    public static void initNodeProps(GeoNode node, NodeDef def) {
        if (node == null || def == null) return;
        for (PortDef p : def.inputs()) {
            Object v = normalizeByType(p.defaultValue(), p.type());
            if (v == null && p.inlineWidget() != null) {
                v = normalizeByType(p.inlineWidget().defaultValue(), p.type());
            }
            if (v != null) node.props.putIfAbsent(p.id(), v);
        }
        for (WidgetSpec ws : def.widgets()) {
            Object v;
            if (ws.kind() == WidgetKind.RAMP) {
                v = defaultRampStops();
            } else {
                v = ws.defaultValue();
                v = v == null ? null : deepCopyScalar(v);
            }
            if (v != null) node.props.putIfAbsent(ws.propKey(), v);
        }
    }

    /** 按 socket 类型归一化默认值（float[3]/float[4] 复制，避免多节点共享数组）。 */
    private static Object normalizeByType(Object v, SocketType type) {
        if (v == null) return null;
        return switch (type) {
            case INT -> v instanceof Number n ? Integer.valueOf(n.intValue()) : null;
            case FLOAT -> v instanceof Number n ? Float.valueOf(n.floatValue()) : null;
            case BOOL -> v instanceof Boolean b ? b : null;
            case VECTOR, COLOR -> v instanceof float[] f ? f.clone() : null;
            case STRING, MENU -> String.valueOf(v);
            case GEOMETRY -> null;   // 隐式字段/几何默认不写入 props
        };
    }

    private static Object deepCopyScalar(Object v) {
        if (v instanceof float[] f) return f.clone();
        if (v instanceof int[] a) return a.clone();
        return v;
    }
}
