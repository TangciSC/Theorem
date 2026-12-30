package com.morescript.tools.geonodes.core;

import java.util.List;
import java.util.Set;

/**
 * 节点类型定义（注册表条目，不可变）。
 *
 * @param id          节点类型稳定 id（ASCII，进持久化 JSON），如 "mesh_cube"
 * @param titleKey    i18n 显示名键，如 "geonodes.node.mesh_cube"
 * @param categoryKey i18n 分类键，如 "geonodes.category.mesh_primitive"
 * @param colorArgb   标题条颜色（0xAARRGGBB）
 * @param inputs      输入端口（顺序仅影响绘制，不影响连线语义）
 * @param outputs     输出端口
 * @param widgets     节点级控件（非端口属性）
 * @param exec        执行函数；输出/占位节点可为 null
 * @param options     能力标志
 */
public record NodeDef(
        String id,
        String titleKey,
        String categoryKey,
        int colorArgb,
        List<PortDef> inputs,
        List<PortDef> outputs,
        List<WidgetSpec> widgets,
        NodeExec exec,
        Set<NodeOptions> options) {

    public NodeDef {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("NodeDef.id 不能为空");
        }
        if (titleKey == null || titleKey.isEmpty()) {
            throw new IllegalArgumentException("NodeDef.titleKey 不能为空: " + id);
        }
        if (inputs == null) inputs = List.of();
        if (outputs == null) outputs = List.of();
        if (widgets == null) widgets = List.of();
        if (options == null) options = Set.of();
        // 端口 id 唯一性校验（同一节点内）
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (PortDef p : inputs) {
            if (!seen.add("in:" + p.id())) throw new IllegalArgumentException("重复输入端口 id: " + id + "." + p.id());
        }
        for (PortDef p : outputs) {
            if (!seen.add("out:" + p.id())) throw new IllegalArgumentException("重复输出端口 id: " + id + "." + p.id());
        }
    }

    public boolean has(NodeOptions o) {
        return options.contains(o);
    }

    /** 按 id 查输入端口下标；不存在返回 -1。 */
    public int inputIndex(String portId) {
        for (int i = 0; i < inputs.size(); i++) {
            if (inputs.get(i).id().equals(portId)) return i;
        }
        return -1;
    }

    public int outputIndex(String portId) {
        for (int i = 0; i < outputs.size(); i++) {
            if (outputs.get(i).id().equals(portId)) return i;
        }
        return -1;
    }

    public PortDef input(String portId) {
        int i = inputIndex(portId);
        return i < 0 ? null : inputs.get(i);
    }

    public PortDef output(String portId) {
        int i = outputIndex(portId);
        return i < 0 ? null : outputs.get(i);
    }

    /** 端口行数（绘制用）。 */
    public int portRows() {
        return Math.max(inputs.size(), outputs.size());
    }
}
