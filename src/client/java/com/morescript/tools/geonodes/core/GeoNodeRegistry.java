package com.morescript.tools.geonodes.core;

import java.util.List;

/**
 * 节点注册表（所有节点类型的唯一定义处）。
 * <p>新增节点 = 在 nodes/ 下写 NodeDef 并登记到本类的 {@link #buildTypes()}；编辑器/求值器/i18n 全部通用化。
 * <p>API 契约（编辑器/求值器依赖）：
 * <ul>
 *   <li>{@link #categories()} 添加菜单分类（顺序即显示顺序）</li>
 *   <li>{@link #defs()} 全部节点类型（顺序即菜单顺序）</li>
 *   <li>{@link #defOf(String)} 永不返回 null；未知类型返回占位定义 UNKNOWN</li>
 * </ul>
 */
public final class GeoNodeRegistry {

    /** 菜单分类。 */
    public record Category(String id, String nameKey, int colorArgb) {}

    /** 未知类型占位（加载旧图/未来版本节点时使用，不静默丢失）。 */
    public static final NodeDef UNKNOWN = new NodeDef(
            "unknown", "geonodes.node.unknown", "geonodes.category.unknown",
            0xFF6B7280, List.of(), List.of(), List.of(), null, java.util.Set.of());

    private static final List<Category> CATEGORIES = List.of(
            new Category("input", "geonodes.category.input", 0xFF0EA5E9),
            new Category("mesh_primitive", "geonodes.category.mesh_primitive", 0xFF16A34A),
            new Category("mesh_edit", "geonodes.category.mesh_edit", 0xFFF59E0B),
            new Category("field", "geonodes.category.field", 0xFFA855F7),
            new Category("output", "geonodes.category.output", 0xFF64748B));

    private static List<NodeDef> types;
    private static java.util.Map<String, NodeDef> byId;

    private GeoNodeRegistry() {}

    private static synchronized void ensureInit() {
        if (types != null) return;
        // TODO(nodes-i18n): 由节点实现汇总（下方 buildTypes 目前为空，待 nodes/*.java 落地后填充）
        java.util.List<NodeDef> built = buildTypes();
        java.util.Map<String, NodeDef> map = new java.util.LinkedHashMap<>();
        for (NodeDef d : built) {
            if (map.put(d.id(), d) != null) {
                throw new IllegalStateException("重复节点类型 id: " + d.id());
            }
        }
        types = List.copyOf(built);
        byId = java.util.Collections.unmodifiableMap(map);
    }

    /**
     * 由 nodes/*.java 提供的节点类型列表（保持顺序：input → mesh_primitive → mesh_edit → field → output）。
     *
     * <p>顺序 = 编辑器添加菜单/分类内的显示顺序（架构 §7 的清单顺序）。
     * 每个分类的实现文件各自提供 {@code defs()}，本方法只做汇总，不内联任何节点定义。
     * 迭代2 追加：instance_on_points（mesh_edit）、noise_texture / color_ramp（field）、group_output（output）。
     * 迭代3 追加：voxelize_world（output，由 {@code OutputNodes.defs()} 提供）。
     */
    private static List<NodeDef> buildTypes() {
        java.util.List<NodeDef> out = new java.util.ArrayList<>(17);
        out.addAll(com.morescript.tools.geonodes.nodes.InputNodes.defs());
        out.addAll(com.morescript.tools.geonodes.nodes.MeshPrimitiveNodes.defs());
        out.addAll(com.morescript.tools.geonodes.nodes.MeshEditNodes.defs());
        out.addAll(com.morescript.tools.geonodes.nodes.InstanceNodes.defs());
        out.addAll(com.morescript.tools.geonodes.nodes.FieldNodes.defs());
        out.addAll(com.morescript.tools.geonodes.nodes.OutputNodes.defs());
        return List.copyOf(out);
    }

    public static List<Category> categories() {
        return CATEGORIES;
    }

    public static List<NodeDef> defs() {
        ensureInit();
        return types;
    }

    /** 永不返回 null。 */
    public static NodeDef defOf(String typeId) {
        ensureInit();
        if (typeId == null) return UNKNOWN;
        NodeDef d = byId.get(typeId);
        return d == null ? UNKNOWN : d;
    }

    public static boolean contains(String typeId) {
        ensureInit();
        return typeId != null && byId.containsKey(typeId);
    }

    public static Category categoryOf(NodeDef def) {
        for (Category c : CATEGORIES) {
            if (c.nameKey().equals(def.categoryKey())) return c;
        }
        return null;
    }
}
