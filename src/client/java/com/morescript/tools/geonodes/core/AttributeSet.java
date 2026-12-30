package com.morescript.tools.geonodes.core;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 几何属性集合：属性名 → {@link Attribute}，顺序稳定（LinkedHashMap）。
 * <p>域元素数量由所属 Mesh 的拓扑决定；构造时传入各域计数用于长度校验。
 * <p>内置属性 position/index 不在此存储（position 映射 Mesh.positions，index 由 FieldContext 计算）。
 */
public final class AttributeSet {

    private final Map<String, Attribute> map = new LinkedHashMap<>();
    private final int[] domainCounts;

    /**
     * @param domainCounts 按 {@link AttributeDomain#ordinal()} 索引的元素数量，
     *                     至少 4 项：POINT/EDGE/FACE/CORNER
     */
    public AttributeSet(int[] domainCounts) {
        if (domainCounts == null || domainCounts.length < 4) {
            throw new IllegalArgumentException("domainCounts 至少 4 项（POINT/EDGE/FACE/CORNER）");
        }
        this.domainCounts = domainCounts.clone();
    }

    public void add(Attribute a) {
        int expected = a.expectedLength(count(a.domain()));
        int actual = switch (a.type()) {
            case INT -> ((int[]) a.data()).length;
            case BOOL -> ((boolean[]) a.data()).length;
            default -> ((float[]) a.data()).length;
        };
        if (actual != expected) {
            throw new IllegalArgumentException("属性长度不符: " + a.name() + " expected=" + expected
                    + " actual=" + actual);
        }
        if (map.put(a.name(), a) != null) {
            throw new IllegalArgumentException("重复属性名: " + a.name());
        }
    }

    public Attribute getOrNull(String name) {
        return map.get(name);
    }

    public Collection<Attribute> all() {
        return map.values();
    }

    public List<String> names() {
        return List.copyOf(map.keySet());
    }

    public int size() {
        return map.size();
    }

    /** 域元素数量（由 Mesh 拓扑决定）。 */
    public int count(AttributeDomain d) {
        int idx = d.ordinal();
        return idx < domainCounts.length ? domainCounts[idx] : 0;
    }

    public int[] domainCounts() {
        return domainCounts.clone();
    }

    /** 深拷贝（属性各自 copy）。 */
    public AttributeSet copy() {
        AttributeSet s = new AttributeSet(domainCounts);
        for (Attribute a : map.values()) s.add(a.copy());
        return s;
    }
}
