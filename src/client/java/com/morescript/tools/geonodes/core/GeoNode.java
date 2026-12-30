package com.morescript.tools.geonodes.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 节点实例（图数据）：稳定 id + 类型 + 画布位置 + 属性表。
 * <p>props 键 = 控件 propKey（端口内嵌控件为端口 id，节点级控件为自定义键）。
 * 属性值可为 Float/Integer/Boolean/String/float[]/double[]（Gson 读取后可能为 List/Number，需经访问器归一化）。
 */
public final class GeoNode {

    public int id;
    public String typeId;
    public float x;
    public float y;
    public final Map<String, Object> props = new LinkedHashMap<>();

    public GeoNode() {}

    public GeoNode(int id, String typeId) {
        this.id = id;
        this.typeId = typeId;
    }

    public GeoNode(int id, String typeId, float x, float y) {
        this(id, typeId);
        this.x = x;
        this.y = y;
    }

    // ------------------------------------------------------------------
    // 属性读取（带默认值回退 + Gson 类型归一化）
    // ------------------------------------------------------------------

    public float floatProp(String key, float def) {
        Object v = props.get(key);
        if (v instanceof Number n) return n.floatValue();
        if (v instanceof Boolean b) return b ? 1f : 0f;
        return def;
    }

    public int intProp(String key, int def) {
        Object v = props.get(key);
        if (v instanceof Number n) return n.intValue();
        if (v instanceof Boolean b) return b ? 1 : 0;
        return def;
    }

    public boolean boolProp(String key, boolean def) {
        Object v = props.get(key);
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.floatValue() != 0f;
        return def;
    }

    public String strProp(String key, String def) {
        Object v = props.get(key);
        return v == null ? def : String.valueOf(v);
    }

    /** 读取 vec3 属性（float[3]）；列表/数组/标量都归一化，数值广播。 */
    public float[] vec3Prop(String key, float dx, float dy, float dz) {
        Object v = props.get(key);
        if (v instanceof float[] f && f.length >= 3) return new float[]{f[0], f[1], f[2]};
        if (v instanceof List<?> list && list.size() >= 3) {
            return new float[]{toFloat(list.get(0)), toFloat(list.get(1)), toFloat(list.get(2))};
        }
        if (v instanceof Number n) {
            float f = n.floatValue();
            return new float[]{f, f, f};
        }
        return new float[]{dx, dy, dz};
    }

    private static float toFloat(Object o) {
        return o instanceof Number n ? n.floatValue() : 0f;
    }

    public GeoNode copy() {
        GeoNode n = new GeoNode(id, typeId, x, y);
        for (Map.Entry<String, Object> e : props.entrySet()) {
            Object v = e.getValue();
            if (v instanceof float[] f) n.props.put(e.getKey(), f.clone());
            else if (v instanceof int[] i) n.props.put(e.getKey(), i.clone());
            else n.props.put(e.getKey(), v);
        }
        return n;
    }

    @Override
    public String toString() {
        return "GeoNode[" + id + ":" + typeId + "]";
    }
}
