package com.morescript.tools.geonodes.core;

import java.util.List;

/**
 * 实例集合（Phase 3 预留）：引用型几何（源几何 + 变换），延迟实体化。
 * <p>MVP 不产生该类型；接口保留以稳定 GeometrySet 结构。
 */
public final class Instances {

    /** 单个实例：源几何引用 + 变换矩阵。 */
    public record Instance(GeometrySet source, Mat4 transform) {
        public Instance {
            if (source == null || transform == null) {
                throw new IllegalArgumentException("Instance.source/transform 不能为 null");
            }
        }
    }

    public static final Instances EMPTY = new Instances(List.of());

    private final List<Instance> entries;

    public Instances(List<Instance> entries) {
        this.entries = entries == null ? List.of() : List.copyOf(entries);
    }

    public List<Instance> entries() {
        return entries;
    }

    public int count() {
        return entries.size();
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    @Override
    public String toString() {
        return "Instances[N=" + count() + "]";
    }
}
