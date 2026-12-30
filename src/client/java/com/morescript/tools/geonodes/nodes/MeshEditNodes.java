package com.morescript.tools.geonodes.nodes;

import java.util.ArrayList;
import java.util.List;

import com.morescript.tools.geonodes.core.ExecContext;
import com.morescript.tools.geonodes.core.GeoNode;
import com.morescript.tools.geonodes.core.GeometrySet;
import com.morescript.tools.geonodes.core.Mat4;
import com.morescript.tools.geonodes.core.Mesh;
import com.morescript.tools.geonodes.core.MeshOps;
import com.morescript.tools.geonodes.core.NodeDef;
import com.morescript.tools.geonodes.core.NodeOptions;
import com.morescript.tools.geonodes.core.PortDef;
import com.morescript.tools.geonodes.core.SocketType;
import com.morescript.tools.geonodes.core.SocketValue;

/**
 * 网格编辑节点（category: mesh_edit）：消费几何、产出新几何。
 *
 * <p>全部标记 GEOMETRY_PROCESSOR + PREVIEWABLE。MVP 的几何载体只有 mesh；
 * 非 mesh 分量（points/instances，Phase 3 才可能出现）按"原样透传 + 警告"处理。
 */
public final class MeshEditNodes {

    private MeshEditNodes() {}

    /** 分类色（与 GeoNodeRegistry.CATEGORIES 的 mesh_edit 一致）。 */
    private static final int COLOR_EDIT = 0xFFF59E0B;

    /** MVP 节点清单：细分 / 变换 / 合并。 */
    public static List<NodeDef> defs() {
        return List.of(subdivideMesh(), transformGeometry(), joinGeometry());
    }

    // ------------------------------------------------------------------
    // subdivide_mesh
    // ------------------------------------------------------------------

    /**
     * `subdivide_mesh`（细分网格）：对网格做 level 次线性细分（每层把每个面拆成 4 份）。
     *
     * <p>端口：`mesh` GEOMETRY → 输出 `mesh` GEOMETRY；`level` INT inline（0..6，默认 1，上限由
     * Mesh 内存规模决定，执行前再 clamp 一次防持久化数据越界）。
     */
    public static NodeDef subdivideMesh() {
        return new NodeDef(
                "subdivide_mesh",
                "geonodes.node.subdivide_mesh",
                "geonodes.category.mesh_edit",
                COLOR_EDIT,
                List.of(
                        PortDef.geometryIn("mesh", "geonodes.port.mesh"),
                        NodesSupport.intSliderInlineWidgetPort("level", "geonodes.port.level", 1, 0, 6)),
                List.of(PortDef.out("mesh", "geonodes.port.mesh", SocketType.GEOMETRY)),
                List.of(),
                (ctx, node, in) -> {
                    GeometrySet g = NodesSupport.inGeometry(ctx, in, 0);
                    if (!g.hasMesh()) {
                        // 空几何透传：不产生警告（空图/未接线是常态，不是错误）
                        return new SocketValue[]{SocketValue.ofGeometry(g)};
                    }
                    int level = NodesSupport.inInt(ctx, node, in, 1);
                    level = level < 0 ? 0 : Math.min(level, 6);
                    Mesh out = MeshOps.subdivide(g.mesh(), level);
                    return new SocketValue[]{SocketValue.ofGeometry(GeometrySet.of(out))};
                },
                java.util.Set.of(NodeOptions.GEOMETRY_PROCESSOR, NodeOptions.PREVIEWABLE));
    }

    // ------------------------------------------------------------------
    // transform_geometry
    // ------------------------------------------------------------------

    /**
     * `transform_geometry`（变换几何体）：平移 → 旋转 → 缩放（与 Blender Object Transform 同序）。
     *
     * <p><b>旋转端口单位是「度」</b>（不是弧度）：编辑器控件给用户看的是角度，
     * 这里用 {@link Mat4#fromEulerDegreesXYZ} 转弧度，旋转顺序固定 XYZ（Blender 默认欧拉序）。
     *
     * <p>端口：`geometry` GEOMETRY、`translation` VECTOR(0,0,0)、`rotation` VECTOR(0,0,0, 度)、
     * `scale` VECTOR(1,1,1) → 输出 `geometry`。
     * 非 mesh 分量（points/instances）不参与变换：原样透传并产生 `geonodes.warn.only_mesh`。
     */
    public static NodeDef transformGeometry() {
        return new NodeDef(
                "transform_geometry",
                "geonodes.node.transform_geometry",
                "geonodes.category.mesh_edit",
                COLOR_EDIT,
                List.of(
                        PortDef.geometryIn("geometry", "geonodes.port.geometry"),
                        NodesSupport.vec3Port("translation", "geonodes.port.translation",
                                0f, 0f, 0f, -1000f, 1000f),
                        NodesSupport.vec3Port("rotation", "geonodes.port.rotation",
                                0f, 0f, 0f, -360f, 360f),
                        NodesSupport.vec3Port("scale", "geonodes.port.scale",
                                1f, 1f, 1f, 0.001f, 1000f)),
                List.of(PortDef.out("geometry", "geonodes.port.geometry", SocketType.GEOMETRY)),
                List.of(),
                MeshEditNodes::execTransform,
                java.util.Set.of(NodeOptions.GEOMETRY_PROCESSOR, NodeOptions.PREVIEWABLE));
    }

    private static SocketValue[] execTransform(ExecContext ctx, GeoNode node, SocketValue[] in) {
        float[] translation = NodesSupport.inVec3(ctx, node, in, 1);
        float[] rotationDeg = NodesSupport.inVec3(ctx, node, in, 2);
        float[] scale = NodesSupport.inVec3(ctx, node, in, 3);

        GeometrySet g = NodesSupport.inGeometry(ctx, in, 0);
        if (g.isEmpty()) {
            return new SocketValue[]{SocketValue.ofGeometry(g)};
        }
        if (!g.hasMesh()) {
            // 只有非 mesh 分量（Phase 3 的 points/instances）：MVP 不改它们
            ctx.warn(node, "geonodes.warn.only_mesh");
            return new SocketValue[]{SocketValue.ofGeometry(g)};
        }
        Mat4 mat = Mat4.compose(
                Mat4.fromTranslation(translation[0], translation[1], translation[2]),
                Mat4.fromEulerDegreesXYZ(rotationDeg[0], rotationDeg[1], rotationDeg[2]),
                Mat4.fromScale(scale[0], scale[1], scale[2]));
        Mesh transformed = MeshOps.transform(g.mesh(), mat);
        if (g.points() != null || g.instances() != null) {
            // mesh 与非 mesh 分量共存时无法用 GeometrySet 的公开工厂重新组合（MVP 不可能出现）
            ctx.warn(node, "geonodes.warn.only_mesh");
        }
        return new SocketValue[]{SocketValue.ofGeometry(GeometrySet.of(transformed))};
    }

    // ------------------------------------------------------------------
    // join_geometry
    // ------------------------------------------------------------------

    /**
     * `join_geometry`（合并几何体）：把多输入端口上所有几何合并成一个网格。
     *
     * <p>端口：`geometry` GEOMETRY **multiInput=true**（StructureType.MULTI，值载体 List&lt;SocketValue&gt;，
     * 由 {@link ExecContext#inGeometryList} 展开）→ 输出 `geometry`。
     * 执行：收集全部非空 mesh → {@code MeshOps.join(meshes)}；空输入返回空几何（不警告）。
     */
    public static NodeDef joinGeometry() {
        return new NodeDef(
                "join_geometry",
                "geonodes.node.join_geometry",
                "geonodes.category.mesh_edit",
                COLOR_EDIT,
                List.of(PortDef.multiGeometryIn("geometry", "geonodes.port.geometry")),
                List.of(PortDef.out("geometry", "geonodes.port.geometry", SocketType.GEOMETRY)),
                List.of(),
                (ctx, node, in) -> {
                    List<GeometrySet> list = ctx.inGeometryList(in, 0);
                    List<Mesh> meshes = new ArrayList<>(list.size());
                    boolean nonMesh = false;
                    for (GeometrySet g : list) {
                        if (g.hasMesh()) meshes.add(g.mesh());
                        if (g.points() != null || g.instances() != null) nonMesh = true;
                    }
                    if (nonMesh) ctx.warn(node, "geonodes.warn.only_mesh");
                    if (meshes.isEmpty()) {
                        return new SocketValue[]{SocketValue.ofGeometry(GeometrySet.empty())};
                    }
                    Mesh joined = meshes.size() == 1 ? meshes.get(0) : MeshOps.join(meshes);
                    return new SocketValue[]{SocketValue.ofGeometry(GeometrySet.of(joined))};
                },
                java.util.Set.of(NodeOptions.GEOMETRY_PROCESSOR, NodeOptions.PREVIEWABLE));
    }
}
