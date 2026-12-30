package com.morescript.tools.geonodes.core;

/**
 * 一条几何属性：名字 + 类型 + 域 + 数据数组。
 * <p>数据数组布局：长度 = 域元素数量 × {@link AttributeType#components()}。
 * FLOAT/VECTOR/COLOR 用 float[]；INT 用 int[]；BOOL 用 boolean[]。
 * <p>属性名规则：字母数字下划线点号，禁止空白；"position" / "index" 为内置名，不允许存储。
 */
public final class Attribute {

    public static final String POSITION = "position";
    public static final String INDEX = "index";

    private final String name;
    private final AttributeType type;
    private final AttributeDomain domain;
    private final Object data;

    public Attribute(String name, AttributeType type, AttributeDomain domain, Object data) {
        if (name == null || name.isEmpty()) throw new IllegalArgumentException("属性名不能为空");
        if (!isValidName(name)) throw new IllegalArgumentException("非法属性名: " + name);
        if (POSITION.equals(name) || INDEX.equals(name)) {
            throw new IllegalArgumentException("内置属性名不可存储: " + name);
        }
        if (type == null || domain == null || data == null) {
            throw new IllegalArgumentException("属性 type/domain/data 不能为空: " + name);
        }
        Class<?> expected = expectedArrayClass(type);
        if (!expected.isInstance(data)) {
            throw new IllegalArgumentException("属性 " + name + " 数据类型应为 " + expected.getSimpleName()
                    + "，实际 " + data.getClass().getSimpleName());
        }
        this.name = name;
        this.type = type;
        this.domain = domain;
        this.data = data;
    }

    public static Class<?> expectedArrayClass(AttributeType type) {
        return type == AttributeType.INT ? int[].class
                : type == AttributeType.BOOL ? boolean[].class
                : float[].class;
    }

    public static boolean isValidName(String name) {
        if (name.isEmpty() || name.length() > 64) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '.';
            if (!ok) return false;
        }
        return true;
    }

    public String name() {
        return name;
    }

    public AttributeType type() {
        return type;
    }

    public AttributeDomain domain() {
        return domain;
    }

    public Object data() {
        return data;
    }

    public float[] floatData() {
        return (float[]) data;
    }

    public int[] intData() {
        return (int[]) data;
    }

    public boolean[] boolData() {
        return (boolean[]) data;
    }

    /** 该属性在给定域元素数量下应有的数组长度。 */
    public int expectedLength(int domainCount) {
        return domainCount * type.components();
    }

    /** 深拷贝属性（连同数据数组）。 */
    public Attribute copy() {
        Object copied = switch (type) {
            case INT -> ((int[]) data).clone();
            case BOOL -> ((boolean[]) data).clone();
            default -> ((float[]) data).clone();
        };
        return new Attribute(name, type, domain, copied);
    }

    @Override
    public String toString() {
        return "Attribute[" + name + ":" + type + "/" + domain + "]";
    }
}
