package com.morescript.tools.geonodes.core;

/**
 * 结构类型（Blender StructureType 的简化）：描述 socket 是单值、字段还是多输入。
 */
public enum StructureType {
    /** 直接值：常量、几何体、字符串等。 */
    SINGLE,
    /** 惰性逐元素场：在消费端的域上批量求值。 */
    FIELD,
    /** 多输入聚合：同一端口可接多条线，值载体为 List&lt;SocketValue&gt;。 */
    MULTI;

    public boolean isField() {
        return this == FIELD;
    }
}
