package com.morescript.tools.geonodes.nodes;

import java.util.List;

import com.morescript.tools.geonodes.core.AttributeDomain;
import com.morescript.tools.geonodes.core.Field;
import com.morescript.tools.geonodes.core.FieldContext;
import com.morescript.tools.geonodes.core.GeometrySet;
import com.morescript.tools.geonodes.core.Mesh;
import com.morescript.tools.geonodes.core.MeshOps;
import com.morescript.tools.geonodes.core.NodeDef;
import com.morescript.tools.geonodes.core.NodeOptions;
import com.morescript.tools.geonodes.core.PortDef;
import com.morescript.tools.geonodes.core.SocketType;
import com.morescript.tools.geonodes.core.SocketValue;

/**
 * 网格图元节点（category: mesh_primitive）：无几何输入、一次执行产出一个 Mesh。
 *
 * <p>坐标约定：局部坐标、单位 = 方块、Y-up（见 {@link Mesh} 类注释）。
 * 所有图元节点都标记 GENERATOR + PREVIEWABLE。
 */
public final class MeshPrimitiveNodes {

    private MeshPrimitiveNodes() {}

    /** 分类色（与 GeoNodeRegistry.CATEGORIES 的 mesh_primitive 一致）。 */
    private static final int COLOR_PRIMITIVE = 0xFF16A34A;

    /** MVP 节点清单：图元只有 cube / grid / line。 */
    public static List<NodeDef> defs() {
        return List.of(meshCube(), meshGrid(), meshLine());
    }

    // ------------------------------------------------------------------
    // mesh_cube
    // ------------------------------------------------------------------

    /**
     * `mesh_cube`（立方体，Blender 5.3 语义）：以原点为中心的轴对齐立方体。
     *
     * <p>端口：`size` VECTOR（inline 3 分量，默认 (1,1,1)）、`vertices_x/y/z` INT（2..64，默认 2）
     * → 输出 `mesh` GEOMETRY + `uv_map` VECTOR(FIELD)。
     *
     * <p><b>uv_map 是字段输出</b>（Blender Cube 的 UV Map 口）：只在 CORNER 域可取值
     * （每面角的 UV）；其他域返回全 0。mesh-ops 的 cube 若未写入 "uv" 命名属性，则恒为 0
     * （字段实现已就绪，属性一到即生效）。
     */
    public static NodeDef meshCube() {
        return new NodeDef(
                "mesh_cube",
                "geonodes.node.mesh_cube",
                "geonodes.category.mesh_primitive",
                COLOR_PRIMITIVE,
                List.of(
                        NodesSupport.vec3Port("size", "geonodes.port.size", 1f, 1f, 1f, 0.001f, 1000f),
                        NodesSupport.intInlineWidgetPort("vertices_x", "geonodes.port.vertices_x", 2, 2, 64),
                        NodesSupport.intInlineWidgetPort("vertices_y", "geonodes.port.vertices_y", 2, 2, 64),
                        NodesSupport.intInlineWidgetPort("vertices_z", "geonodes.port.vertices_z", 2, 2, 64)),
                List.of(
                        PortDef.out("mesh", "geonodes.port.mesh", SocketType.GEOMETRY),
                        PortDef.fieldOut("uv_map", "geonodes.port.uv_map", SocketType.VECTOR)),
                List.of(),
                (ctx, node, in) -> {
                    float[] size = NodesSupport.inVec3(ctx, node, in, 0);
                    int vx = clamp(NodesSupport.inInt(ctx, node, in, 1), 2, 64);
                    int vy = clamp(NodesSupport.inInt(ctx, node, in, 2), 2, 64);
                    int vz = clamp(NodesSupport.inInt(ctx, node, in, 3), 2, 64);
                    Mesh mesh = MeshOps.cube(size[0], size[1], size[2], vx, vy, vz);
                    // uv_map：CORNER 域的 "uv" 命名属性（Blender Cube 每面角一个 UV）；其余域返回 0
                    Field uvField = new Field() {
                        @Override
                        public SocketType type() {
                            return SocketType.VECTOR;
                        }

                        @Override
                        public Object evaluate(FieldContext fctx) {
                            if (fctx.domain() == AttributeDomain.CORNER) {
                                float[] uv = fctx.namedVec3("uv");
                                if (uv != null && uv.length == fctx.size() * 3) return uv;
                            }
                            return new float[fctx.size() * 3];
                        }
                    };
                    return new SocketValue[]{
                            SocketValue.ofGeometry(GeometrySet.of(mesh)),
                            SocketValue.ofField(SocketType.VECTOR, uvField)};
                },
                java.util.Set.of(NodeOptions.GENERATOR, NodeOptions.PREVIEWABLE));
    }

    // ------------------------------------------------------------------
    // mesh_grid
    // ------------------------------------------------------------------

    /**
     * `mesh_grid`（栅格）：铺在 XZ 水平面上的规则四边形网格（Y=0）。
     *
     * <p>端口顺序（= exec 里 inputs 下标）：0 size_x、1 size_y、2 vertices_x、3 vertices_y。
     * X 方向尺寸/顶点数对应 size_x/vertices_x，Z 方向对应 size_y/vertices_y
     * （Minecraft 语义：Y 是高度轴，网格铺在水平面 —— 与架构 §2.4 一致）。
     */
    public static NodeDef meshGrid() {
        return new NodeDef(
                "mesh_grid",
                "geonodes.node.mesh_grid",
                "geonodes.category.mesh_primitive",
                COLOR_PRIMITIVE,
                List.of(
                        NodesSupport.floatInlineWidgetPort("size_x", "geonodes.port.size_x", 1f, 0.01f, 100f),
                        NodesSupport.floatInlineWidgetPort("size_y", "geonodes.port.size_y", 1f, 0.01f, 100f),
                        NodesSupport.intInlineWidgetPort("vertices_x", "geonodes.port.vertices_x", 3, 2, 256),
                        NodesSupport.intInlineWidgetPort("vertices_y", "geonodes.port.vertices_y", 3, 2, 256)),
                List.of(PortDef.out("mesh", "geonodes.port.mesh", SocketType.GEOMETRY)),
                List.of(),
                (ctx, node, in) -> {
                    float sizeX = NodesSupport.inFloat(ctx, node, in, 0);
                    float sizeY = NodesSupport.inFloat(ctx, node, in, 1);
                    int vertsX = clamp(NodesSupport.inInt(ctx, node, in, 2), 2, 256);
                    int vertsY = clamp(NodesSupport.inInt(ctx, node, in, 3), 2, 256);
                    Mesh mesh = MeshOps.grid(sizeX, sizeY, vertsX, vertsY);
                    return new SocketValue[]{SocketValue.ofGeometry(GeometrySet.of(mesh))};
                },
                java.util.Set.of(NodeOptions.GENERATOR, NodeOptions.PREVIEWABLE));
    }

    // ------------------------------------------------------------------
    // mesh_line
    // ------------------------------------------------------------------

    /**
     * `mesh_line`（网格直线）：count 个顶点沿 offset 方向等距排列的折线/点列。
     *
     * <p>端口：`count` INT(2..4096, 默认 10)、`start_location` VECTOR(默认 0,0,0)、
     * `offset` VECTOR(默认 0,0,1) → 输出 `mesh` GEOMETRY。
     * 执行：{@code MeshOps.line(count, start, offset)}。
     */
    public static NodeDef meshLine() {
        return new NodeDef(
                "mesh_line",
                "geonodes.node.mesh_line",
                "geonodes.category.mesh_primitive",
                COLOR_PRIMITIVE,
                List.of(
                        NodesSupport.intInlineWidgetPort("count", "geonodes.port.count", 10, 2, 4096),
                        NodesSupport.vec3Port("start_location", "geonodes.port.start_location",
                                0f, 0f, 0f, -1000f, 1000f),
                        NodesSupport.vec3Port("offset", "geonodes.port.offset",
                                0f, 0f, 1f, -1000f, 1000f)),
                List.of(PortDef.out("mesh", "geonodes.port.mesh", SocketType.GEOMETRY)),
                List.of(),
                (ctx, node, in) -> {
                    int count = clamp(NodesSupport.inInt(ctx, node, in, 0), 2, 4096);
                    float[] start = NodesSupport.inVec3(ctx, node, in, 1);
                    float[] offset = NodesSupport.inVec3(ctx, node, in, 2);
                    Mesh mesh = MeshOps.line(count, start, offset);
                    return new SocketValue[]{SocketValue.ofGeometry(GeometrySet.of(mesh))};
                },
                java.util.Set.of(NodeOptions.GENERATOR, NodeOptions.PREVIEWABLE));
    }

    // ------------------------------------------------------------------

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
