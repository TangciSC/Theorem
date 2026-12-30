package com.morescript.tools.geonodes.core;

import java.util.List;
import java.util.Map;

/**
 * 图求值结果（不可变快照）。
 *
 * @param valid         是否成功（无警告级错误/无环/有输出）
 * @param reason        valid=false 时的原因（i18n 键或已格式化文本）
 * @param output        图输出几何（预览器节点输入；无输出节点时取最末几何输出）
 * @param outputNodeId  产生输出的节点 id（-1 表示无）
 * @param nodeOutputs   每个节点的输出快照（编辑器中显示统计用；只读）
 * @param warnings      求值警告
 * @param elapsedNanos  求值耗时（纳秒）
 */
public record EvalResult(
        boolean valid,
        String reason,
        GeometrySet output,
        int outputNodeId,
        Map<Integer, SocketValue[]> nodeOutputs,
        List<EvalWarning> warnings,
        long elapsedNanos) {

    public EvalResult {
        if (output == null) output = GeometrySet.empty();
        if (nodeOutputs == null) nodeOutputs = Map.of();
        if (warnings == null) warnings = List.of();
    }

    public static EvalResult failed(String reason) {
        return new EvalResult(false, reason, GeometrySet.empty(), -1, Map.of(), List.of(), 0L);
    }

    public GeometrySet outputOrEmpty() {
        return output == null ? GeometrySet.empty() : output;
    }
}
