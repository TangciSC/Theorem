package com.morescript.tools.geonodes.nodes;

import java.util.List;

import com.morescript.tools.geonodes.core.GeoNodeTypeIds;
import com.morescript.tools.geonodes.core.NodeDef;
import com.morescript.tools.geonodes.core.NodeOptions;
import com.morescript.tools.geonodes.core.PortDef;
import com.morescript.tools.geonodes.core.SocketType;
import com.morescript.tools.geonodes.core.WidgetSpec;

/**
 * 输出类节点（category: output）：图求值终点。
 */
public final class OutputNodes {

    private OutputNodes() {}

    /** 分类色（与 GeoNodeRegistry.CATEGORIES 的 output 一致）。 */
    private static final int COLOR_OUTPUT = 0xFF64748B;

    /** output 分类：viewer、group_output、voxelize_world（迭代3）。 */
    public static List<NodeDef> defs() {
        return List.of(viewer(), groupOutput(), voxelizeWorld());
    }

    /**
     * `viewer`（预览器）：把输入的几何作为图的输出。
     *
     * <p>**无 exec**（{@code exec = null}）：求值器按 {@link NodeOptions#OUTPUT} 取该节点几何输入即图输出
     * （见 GeoEvaluator 契约注释第 4 步），因此这里不需要任何执行逻辑。
     * 输入 `geometry` GEOMETRY，无输出端口。
     */
    public static NodeDef viewer() {
        return new NodeDef(
                "viewer",
                "geonodes.node.viewer",
                "geonodes.category.output",
                COLOR_OUTPUT,
                List.of(PortDef.geometryIn("geometry", "geonodes.port.geometry")),
                List.of(),
                List.of(),
                null,
                java.util.Set.of(NodeOptions.OUTPUT, NodeOptions.PREVIEWABLE));
    }

    /**
     * `group_output`（组输出，Blender 5.3 语义）：与 viewer 同语义的第二个图输出终点。
     *
     * <p>无 exec：求值器取第一个 OUTPUT 节点的几何输入即图输出（见 GeoEvaluator 契约）。
     * 与 viewer 的差别只在用途（Blender 里 Group Output 是节点组的正式出口，Viewer 是临时预览）。
     */
    public static NodeDef groupOutput() {
        return new NodeDef(
                "group_output",
                "geonodes.node.group_output",
                "geonodes.category.output",
                COLOR_OUTPUT,
                List.of(PortDef.geometryIn("geometry", "geonodes.port.geometry")),
                List.of(),
                List.of(),
                null,
                java.util.Set.of(NodeOptions.OUTPUT));
    }

    /**
     * `voxelize_world`（体素化到世界，迭代3）：把上游几何体素化后写进世界方块。
     *
     * <p>**节点本身不执行任何写世界逻辑**（{@code exec = null}）：世界写入由编辑器侧的
     * 协调器（ui/GeoVoxelCoordinator）在求值后读取本节点的 5 个控件参数驱动，本节点只提供
     * 「图输出终点 + 参数」两件事。这也是为什么它带 {@link NodeOptions#OUTPUT}：
     * 求值器把它的 GEOMETRY 输入（端口 0 `geometry`）当作图输出，预览面板因此显示要被体素化的几何。
     *
     * <p>端口：`geometry` GEOMETRY（必填，被体素化的几何）、`offset` VECTOR（inline，世界偏移，
     * 默认 (0,0,0)，范围 ±10000 —— 让用户可以把几何整体挪到世界里的目标位置）。
     * 节点级控件（供协调器读取，不参与图求值）：
     * <ul>
     *   <li>`enabled`：总开关（关 = 不写世界）</li>
     *   <li>`live`：动画实时重建（开 = 每帧/按间隔重刷；关 = 只在手动落地时写）</li>
     *   <li>`interval_ms`：重建间隔（50..2000ms，默认 250）</li>
     *   <li>`eps`：世界方块差异容差（0..0.05，默认 0.001 —— 避免浮点抖动导致整批重写）</li>
     *   <li>`clear_on_disable`：停用时是否清除已落地方块</li>
     * </ul>
     */
    public static NodeDef voxelizeWorld() {
        return new NodeDef(
                GeoNodeTypeIds.VOXELIZE_WORLD,
                "geonodes.node.voxelize_world",
                "geonodes.category.output",
                COLOR_OUTPUT,
                List.of(
                        PortDef.geometryIn("geometry", "geonodes.port.geometry"),
                        // 世界偏移：inline VECTOR（NodesSupport.vec3Port 的签名已确认：portId/nameKey/xyz/范围）
                        NodesSupport.vec3Port("offset", "geonodes.port.offset",
                                0f, 0f, 0f, -10000f, 10000f)),
                List.of(),
                List.of(
                        WidgetSpec.boolWidget("enabled", "geonodes.param.enabled", true),
                        WidgetSpec.boolWidget("live", "geonodes.param.live", true),
                        WidgetSpec.intWidget("interval_ms", "geonodes.param.interval_ms", 250, 50, 2000),
                        WidgetSpec.floatWidget("eps", "geonodes.param.eps", 0.001f, 0f, 0.05f),
                        WidgetSpec.boolWidget("clear_on_disable", "geonodes.param.clear_on_disable", true)),
                null,
                java.util.Set.of(NodeOptions.OUTPUT));
    }
}
