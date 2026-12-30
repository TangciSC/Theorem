package com.morescript.tools.geonodes.core;

/**
 * 隐式字段（Blender Generated 坐标语义）：供"未连接时默认使用位置/编号"的字段端口使用。
 * <p>节点定义把 {@link #position()} / {@link #index()} 放进 {@link PortDef#defaultValue()}
 * （结构必须为 FIELD），求值器会在端口未连接时把它们作为默认字段。
 */
public final class FieldDefaults {

    private FieldDefaults() {}

    /** 位置字段：随求值域返回该域的位置数组（POINT/CORNER/EDGE/FACE 支持，INSTANCE 返回空）。 */
    public static Field position() {
        return new Field() {
            @Override
            public SocketType type() {
                return SocketType.VECTOR;
            }

            @Override
            public Object evaluate(FieldContext ctx) {
                float[] pos = ctx.position();
                if (pos != null && pos.length == ctx.size() * 3) return pos;
                return new float[ctx.size() * 3];
            }
        };
    }

    /** 编号字段：0..size-1。 */
    public static Field index() {
        return new Field() {
            @Override
            public SocketType type() {
                return SocketType.INT;
            }

            @Override
            public Object evaluate(FieldContext ctx) {
                return ctx.index().clone();
            }
        };
    }
}
