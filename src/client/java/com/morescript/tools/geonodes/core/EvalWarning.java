package com.morescript.tools.geonodes.core;

/**
 * 几何求值期的一条警告/提示（i18n 键 + 参数），不阻断求值。
 */
public record EvalWarning(int nodeId, String key, Object[] args) {

    public EvalWarning {
        if (key == null || key.isEmpty()) throw new IllegalArgumentException("EvalWarning.key 不能为空");
        if (args == null) args = new Object[0];
    }

    public static EvalWarning of(int nodeId, String key, Object... args) {
        return new EvalWarning(nodeId, key, args);
    }

    @Override
    public String toString() {
        return "EvalWarning[node=" + nodeId + ", key=" + key + "]";
    }
}
