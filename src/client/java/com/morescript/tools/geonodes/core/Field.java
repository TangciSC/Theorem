package com.morescript.tools.geonodes.core;

/**
 * 惰性字段（Blender GField 的简化实现）。
 * <p>字段不是数组，而是一个"在给定域上下文上求值"的闭包；只有消费端
 * （几何节点的 Set Position / 存储属性等，或字段预览）才真正求值。
 * <p>求值返回数组布局：
 * <ul>
 *   <li>FLOAT → float[size]</li>
 *   <li>INT → int[size]</li>
 *   <li>BOOL → boolean[size]</li>
 *   <li>VECTOR → float[3*size]</li>
 *   <li>COLOR → float[4*size]</li>
 * </ul>
 */
public interface Field {

    SocketType type();

    /** 在 ctx 指定的几何 + 域上求值。返回数组长度必须与 ctx.size() 及类型分量匹配。 */
    Object evaluate(FieldContext ctx);
}
