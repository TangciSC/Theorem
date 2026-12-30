package com.morescript.tools.geonodes.core;

/**
 * 端口定义（不可变）。端口用**稳定字符串 id** 标识，连线持久化/求值都按 id 查表，
 * 不使用列表下标（修正旧 RuleGraph "下标即端口号" 的错位风险）。
 *
 * @param id            端口稳定标识（同一节点内唯一），如 "mesh"/"size"/"cuts"
 * @param nameKey       i18n 键，如 "geonodes.port.mesh"
 * @param type          socket 类型
 * @param structure     结构类型（SINGLE/FIELD/MULTI）
 * @param defaultValue  未连接时的默认单值（Float/Integer/Boolean/float[3]/float[4]/String）；
 *                      FIELD/MULTI/GEOMETRY 端口为 null
 * @param inlineWidget  未连接时在端口行内嵌显示的可编辑控件；null 表示不可编辑
 * @param multiInput    是否多输入（多条连线聚合为 List&lt;SocketValue&gt;）
 */
public record PortDef(
        String id,
        String nameKey,
        SocketType type,
        StructureType structure,
        Object defaultValue,
        WidgetSpec inlineWidget,
        boolean multiInput) {

    public PortDef {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException("PortDef.id 不能为空");
        }
        if (nameKey == null || nameKey.isEmpty()) {
            throw new IllegalArgumentException("PortDef.nameKey 不能为空: " + id);
        }
        if (type == null) {
            throw new IllegalArgumentException("PortDef.type 不能为空: " + id);
        }
        if (structure == null) {
            structure = StructureType.SINGLE;
        }
    }

    // ------------------------------------------------------------------
    // 常用工厂
    // ------------------------------------------------------------------

    /** 单值输入端口（带默认值 + 内嵌控件）。 */
    public static PortDef input(String id, String nameKey, SocketType type, Object defaultValue, WidgetSpec widget) {
        return new PortDef(id, nameKey, type, StructureType.SINGLE, defaultValue, widget, false);
    }

    /** 字段/单值两态输入端口（inline widget 的默认值同时作为常量默认值）。 */
    public static PortDef fieldInput(String id, String nameKey, SocketType type, Object defaultValue, WidgetSpec widget) {
        return new PortDef(id, nameKey, type, StructureType.FIELD, defaultValue, widget, false);
    }

    /** 几何输入口。 */
    public static PortDef geometryIn(String id, String nameKey) {
        return new PortDef(id, nameKey, SocketType.GEOMETRY, StructureType.SINGLE, null, null, false);
    }

    /** 多输入几何口（合并几何体）。 */
    public static PortDef multiGeometryIn(String id, String nameKey) {
        return new PortDef(id, nameKey, SocketType.GEOMETRY, StructureType.MULTI, null, null, true);
    }

    /** 输出端口（无默认值/控件）。 */
    public static PortDef out(String id, String nameKey, SocketType type) {
        return new PortDef(id, nameKey, type, StructureType.SINGLE, null, null, false);
    }

    /** 字段输出端口。 */
    public static PortDef fieldOut(String id, String nameKey, SocketType type) {
        return new PortDef(id, nameKey, type, StructureType.FIELD, null, null, false);
    }

    /**
     * 未连接时默认使用"隐式字段"的输入端口（Blender Generated 坐标语义）：
     * 如噪波纹理的 Vector 默认 = 位置字段。默认值必须是一个 {@link Field}，
     * 求值器在端口未连接时直接把它当作默认字段（见 GeoEvaluator.defaultInput）。
     */
    public static PortDef implicitFieldIn(String id, String nameKey, SocketType type, Field implicitDefault) {
        if (implicitDefault == null) throw new IllegalArgumentException("隐式字段默认值不能为 null: " + id);
        return new PortDef(id, nameKey, type, StructureType.FIELD, implicitDefault, null, false);
    }
}
