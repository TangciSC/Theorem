package com.morescript.tools.geonodes.core;

import java.util.ArrayList;
import java.util.List;

/**
 * 节点执行上下文：帧上下文 + 警告收集 + 输入读取助手 + 控件默认值回退。
 * <p>每次图求值创建一个实例；节点实现只通过本类读写求值期信息，不接触求值器内部状态。
 */
public final class ExecContext {

    private final FrameContext frame;
    private final List<EvalWarning> warnings = new ArrayList<>();

    public ExecContext(FrameContext frame) {
        this.frame = frame == null ? FrameContext.of(0, 20) : frame;
    }

    public FrameContext frame() {
        return frame;
    }

    public void warn(GeoNode node, String key, Object... args) {
        warnings.add(EvalWarning.of(node == null ? -1 : node.id, key, args));
    }

    public List<EvalWarning> warnings() {
        return warnings;
    }

    // ------------------------------------------------------------------
    // 输入读取（未连接端口由求值器回填默认值；这里只做类型归一化与 Field 防御）
    // ------------------------------------------------------------------

    /** 读取 float 输入；若误接字段则告警并返回默认值。 */
    public float inFloat(GeoNode node, SocketValue[] in, int idx, float def) {
        SocketValue v = at(in, idx);
        if (v == null) return def;
        if (v.isField()) {
            warn(node, "geonodes.warn.field_to_scalar", idx);
            return def;
        }
        return v.asFloat();
    }

    public int inInt(GeoNode node, SocketValue[] in, int idx, int def) {
        SocketValue v = at(in, idx);
        if (v == null) return def;
        if (v.isField()) {
            warn(node, "geonodes.warn.field_to_scalar", idx);
            return def;
        }
        return v.asInt();
    }

    public boolean inBool(GeoNode node, SocketValue[] in, int idx, boolean def) {
        SocketValue v = at(in, idx);
        if (v == null) return def;
        if (v.isField()) {
            warn(node, "geonodes.warn.field_to_scalar", idx);
            return def;
        }
        return v.asBool();
    }

    /** 读取 vec3 输入：若误接标量按广播处理（Blender 隐式转换）。 */
    public float[] inVec3(GeoNode node, SocketValue[] in, int idx, float dx, float dy, float dz) {
        SocketValue v = at(in, idx);
        if (v == null) return new float[]{dx, dy, dz};
        if (v.isField()) {
            warn(node, "geonodes.warn.field_to_scalar", idx);
            return new float[]{dx, dy, dz};
        }
        return v.asVec3();
    }

    public String inString(SocketValue[] in, int idx, String def) {
        SocketValue v = at(in, idx);
        return v == null ? def : v.asString();
    }

    /** 读取几何输入：未连接/非几何返回空几何；多输入取合并前的第一个分量（调用方应使用 inMultiGeometry）。 */
    public GeometrySet inGeometry(SocketValue[] in, int idx) {
        SocketValue v = at(in, idx);
        if (v == null) return GeometrySet.empty();
        if (v.isMulti()) {
            GeometrySet first = GeometrySet.empty();
            for (SocketValue sv : v.asMulti()) {
                if (sv != null && sv.type() == SocketType.GEOMETRY) return sv.asGeometry();
            }
            return first;
        }
        return v.type() == SocketType.GEOMETRY ? v.asGeometry() : GeometrySet.empty();
    }

    /** 读取多输入几何（合并几何体）：返回全部非空几何，按连线顺序。 */
    public List<GeometrySet> inGeometryList(SocketValue[] in, int idx) {
        SocketValue v = at(in, idx);
        List<GeometrySet> out = new ArrayList<>();
        if (v == null) return out;
        if (v.isMulti()) {
            for (SocketValue sv : v.asMulti()) {
                if (sv != null && sv.type() == SocketType.GEOMETRY) {
                    GeometrySet g = sv.asGeometry();
                    if (!g.isEmpty()) out.add(g);
                }
            }
        } else if (v.type() == SocketType.GEOMETRY) {
            GeometrySet g = v.asGeometry();
            if (!g.isEmpty()) out.add(g);
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 节点级控件读取（props 优先，回退 NodeDef 控件默认值，杜绝两处默认值漂移）
    // ------------------------------------------------------------------

    public String widgetString(GeoNode node, NodeDef def, String propKey) {
        return node.strProp(propKey, String.valueOf(widgetDefault(def, propKey, "")));
    }

    public int widgetInt(GeoNode node, NodeDef def, String propKey) {
        Object d = widgetDefault(def, propKey, 0);
        int defInt = d instanceof Number n ? n.intValue() : 0;
        return node.intProp(propKey, defInt);
    }

    public float widgetFloat(GeoNode node, NodeDef def, String propKey) {
        Object d = widgetDefault(def, propKey, 0f);
        float defFloat = d instanceof Number n ? n.floatValue() : 0f;
        return node.floatProp(propKey, defFloat);
    }

    public boolean widgetBool(GeoNode node, NodeDef def, String propKey) {
        Object d = widgetDefault(def, propKey, false);
        boolean defBool = d instanceof Boolean b && b;
        return node.boolProp(propKey, defBool);
    }

    private static Object widgetDefault(NodeDef def, String propKey, Object fallback) {
        for (WidgetSpec ws : def.widgets()) {
            if (ws.propKey().equals(propKey)) return ws.defaultValue();
        }
        return fallback;
    }

    private static SocketValue at(SocketValue[] in, int idx) {
        if (in == null || idx < 0 || idx >= in.length) return null;
        return in[idx];
    }
}
