package com.morescript.tools.geonodes.core;

import java.util.List;

/**
 * 求值期的一个 socket 值：类型 + 结构 + 载体。
 * <p>载体范围：
 * <ul>
 *   <li>SINGLE: Float / Integer / Boolean / float[3] / float[4] / String / GeometrySet</li>
 *   <li>FIELD:  {@link Field}</li>
 *   <li>MULTI:  List&lt;SocketValue&gt;</li>
 * </ul>
 * 不定义 error/fail 值：错误通过 {@link EvalWarning} + 返回空几何/默认值表达。
 */
public final class SocketValue {

    private final SocketType type;
    private final StructureType structure;
    private final Object value;

    private SocketValue(SocketType type, StructureType structure, Object value) {
        this.type = type;
        this.structure = structure;
        this.value = value;
    }

    // ------------------------------------------------------------------
    // 单值工厂
    // ------------------------------------------------------------------

    public static SocketValue ofFloat(float v) {
        return new SocketValue(SocketType.FLOAT, StructureType.SINGLE, v);
    }

    public static SocketValue ofInt(int v) {
        return new SocketValue(SocketType.INT, StructureType.SINGLE, v);
    }

    public static SocketValue ofBool(boolean v) {
        return new SocketValue(SocketType.BOOL, StructureType.SINGLE, v);
    }

    public static SocketValue ofVec3(float x, float y, float z) {
        return new SocketValue(SocketType.VECTOR, StructureType.SINGLE, new float[]{x, y, z});
    }

    public static SocketValue ofVec3(float[] v) {
        if (v == null || v.length != 3) throw new IllegalArgumentException("VECTOR 需要 float[3]");
        return new SocketValue(SocketType.VECTOR, StructureType.SINGLE, v.clone());
    }

    public static SocketValue ofColor(float r, float g, float b, float a) {
        return new SocketValue(SocketType.COLOR, StructureType.SINGLE, new float[]{r, g, b, a});
    }

    public static SocketValue ofGeometry(GeometrySet g) {
        return new SocketValue(SocketType.GEOMETRY, StructureType.SINGLE, g == null ? GeometrySet.empty() : g);
    }

    public static SocketValue ofString(String s) {
        return new SocketValue(SocketType.STRING, StructureType.SINGLE, s == null ? "" : s);
    }

    public static SocketValue ofMenu(String s) {
        return new SocketValue(SocketType.MENU, StructureType.SINGLE, s == null ? "" : s);
    }

    // ------------------------------------------------------------------
    // 字段 / 多输入工厂
    // ------------------------------------------------------------------

    public static SocketValue ofField(SocketType type, Field f) {
        return new SocketValue(type, StructureType.FIELD, f);
    }

    public static SocketValue ofMulti(List<SocketValue> values) {
        return new SocketValue(SocketType.GEOMETRY, StructureType.MULTI,
                values == null ? List.of() : List.copyOf(values));
    }

    /** 由端口默认值构造单值（未知类型回退 undef 语义：用 null value 表示"空"）。 */
    public static SocketValue ofDefault(SocketType type, Object defaultValue) {
        if (defaultValue == null) return ofEmpty(type);
        return switch (type) {
            case FLOAT -> ofFloat(((Number) defaultValue).floatValue());
            case INT -> ofInt(defaultValue instanceof Number n ? n.intValue() : 0);
            case BOOL -> ofBool(defaultValue instanceof Boolean b && b);
            case VECTOR -> ofVec3((float[]) defaultValue);
            case COLOR -> new SocketValue(SocketType.COLOR, StructureType.SINGLE, ((float[]) defaultValue).clone());
            case STRING -> ofString(String.valueOf(defaultValue));
            case MENU -> ofMenu(String.valueOf(defaultValue));
            case GEOMETRY -> ofGeometry((GeometrySet) defaultValue);
        };
    }

    /** 空单值（未连接且无默认值；几何为空几何，数值为默认零值）。 */
    public static SocketValue ofEmpty(SocketType type) {
        return switch (type) {
            case FLOAT -> ofFloat(0f);
            case INT -> ofInt(0);
            case BOOL -> ofBool(false);
            case VECTOR -> ofVec3(0f, 0f, 0f);
            case COLOR -> ofColor(0f, 0f, 0f, 1f);
            case STRING -> ofString("");
            case MENU -> ofMenu("");
            case GEOMETRY -> ofGeometry(GeometrySet.empty());
        };
    }

    // ------------------------------------------------------------------
    // 访问
    // ------------------------------------------------------------------

    public SocketType type() {
        return type;
    }

    public StructureType structure() {
        return structure;
    }

    public Object raw() {
        return value;
    }

    public boolean isField() {
        return structure == StructureType.FIELD;
    }

    public boolean isMulti() {
        return structure == StructureType.MULTI;
    }

    public Field asField() {
        if (structure != StructureType.FIELD) throw new IllegalStateException("不是 FIELD 值: " + structure);
        return (Field) value;
    }

    @SuppressWarnings("unchecked")
    public List<SocketValue> asMulti() {
        if (structure != StructureType.MULTI) throw new IllegalStateException("不是 MULTI 值: " + structure);
        return (List<SocketValue>) value;
    }

    public GeometrySet asGeometry() {
        if (type != SocketType.GEOMETRY) throw new IllegalStateException("不是 GEOMETRY 值: " + type);
        if (structure == StructureType.MULTI) throw new IllegalStateException("MULTI 值不能直接当单一几何");
        return value instanceof GeometrySet g ? g : GeometrySet.empty();
    }

    /** 数值读法：float[3]/float[4] 按 Rec.709 亮度转灰度（Blender Color→Float 隐式转换）。 */
    public float asFloat() {
        if (value instanceof float[] f) return luminance(f);
        return switch (value) {
            case Number n -> n.floatValue();
            case Boolean b -> b ? 1f : 0f;
            case null -> 0f;
            default -> throw new IllegalStateException("不能转为 float: " + value.getClass().getSimpleName());
        };
    }

    public int asInt() {
        if (value instanceof float[] f) return (int) luminance(f);
        return switch (value) {
            case Number n -> n.intValue();
            case Boolean b -> b ? 1 : 0;
            case null -> 0;
            default -> throw new IllegalStateException("不能转为 int: " + value.getClass().getSimpleName());
        };
    }

    public boolean asBool() {
        if (value instanceof float[] f) return luminance(f) != 0f;
        return switch (value) {
            case Boolean b -> b;
            case Number n -> n.floatValue() != 0f;
            case null -> false;
            default -> throw new IllegalStateException("不能转为 bool: " + value.getClass().getSimpleName());
        };
    }

    private static float luminance(float[] f) {
        return 0.2126f * f[0] + 0.7152f * f[1] + 0.0722f * f[2];
    }

    public float[] asVec3() {
        if (value instanceof float[] f) {
            if (f.length == 3) return f.clone();
            if (f.length == 4) return new float[]{f[0], f[1], f[2]}; // COLOR → VECTOR
        }
        if (value instanceof Number n) {
            float v = n.floatValue();
            return new float[]{v, v, v};
        }
        if (value instanceof Boolean b) {
            float v = b ? 1f : 0f;
            return new float[]{v, v, v};
        }
        throw new IllegalStateException("不能转为 VECTOR: " + (value == null ? "null" : value.getClass().getSimpleName()));
    }

    public float[] asColor() {
        if (value instanceof float[] f && f.length == 4) return f.clone();
        if (value instanceof float[] f && f.length == 3) return new float[]{f[0], f[1], f[2], 1f};
        float v = value instanceof Number n ? n.floatValue() : 0f;
        return new float[]{v, v, v, 1f};
    }

    public String asString() {
        return value == null ? "" : String.valueOf(value);
    }

    @Override
    public String toString() {
        return "SocketValue[" + type + "/" + structure + "=" + value + "]";
    }
}
