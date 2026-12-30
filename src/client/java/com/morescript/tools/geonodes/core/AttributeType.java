package com.morescript.tools.geonodes.core;

/**
 * 属性数据类型（Attribute / Field 的值类型）。
 * <p>与 Blender 几何节点属性类型对应；字符串等仅作为 Socket 类型存在，不作为几何属性存储。
 */
public enum AttributeType {
    FLOAT(1),
    INT(1),
    BOOL(1),
    VECTOR(3),
    COLOR(4);

    private final int components;

    AttributeType(int components) {
        this.components = components;
    }

    /** 每个元素占用的分量数（FLOAT/INT/BOOL 为 1；VECTOR 3；COLOR 4）。 */
    public int components() {
        return components;
    }

    /** 数据数组元素数量是否为"分量数 × 元素数"（BOOL 用 boolean[]，仍 1）。 */
    public boolean isVectorLike() {
        return components > 1;
    }
}
