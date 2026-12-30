package com.morescript.tools.geonodes.core;

/**
 * 节点执行函数：给定输入值数组（按 NodeDef.inputs 顺序），返回输出值数组（按 NodeDef.outputs 顺序）。
 * <p>节点实现约定：
 * <ul>
 *   <li>几何节点一次执行产出几何，不逐元素重跑；</li>
 *   <li>字段型节点：若输入含 FIELD 则输出 FIELD（用 {@link FieldEvaluator} 组合），否则输出单值；</li>
 *   <li>错误/警告通过 {@link ExecContext#warn} 报告，不抛异常（除内部一致性错误）。</li>
 * </ul>
 */
@FunctionalInterface
public interface NodeExec {
    SocketValue[] exec(ExecContext ctx, GeoNode node, SocketValue[] inputs);
}
