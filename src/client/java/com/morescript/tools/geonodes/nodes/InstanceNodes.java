package com.morescript.tools.geonodes.nodes;

import java.util.ArrayList;
import java.util.List;

import com.morescript.tools.geonodes.core.AttributeDomain;
import com.morescript.tools.geonodes.core.ExecContext;
import com.morescript.tools.geonodes.core.FieldContext;
import com.morescript.tools.geonodes.core.FieldEvaluator;
import com.morescript.tools.geonodes.core.GeoNode;
import com.morescript.tools.geonodes.core.GeometrySet;
import com.morescript.tools.geonodes.core.Instances;
import com.morescript.tools.geonodes.core.Mat4;
import com.morescript.tools.geonodes.core.NodeDef;
import com.morescript.tools.geonodes.core.NodeOptions;
import com.morescript.tools.geonodes.core.PortDef;
import com.morescript.tools.geonodes.core.SocketType;
import com.morescript.tools.geonodes.core.SocketValue;

/**
 * 实例化类节点（category: mesh_edit）：把源几何按点集的每点变换实例化。
 *
 * <p>执行模型（与 Blender Instance on Points 一致）：**一次批量**对所有点求值字段，
 * 不逐点重跑图 —— 位置/选中/旋转/缩放的数组各求值一次，然后线性构造实例列表。
 * 位置来源必须是 points 几何自身的 POINT 域（{@link FieldContext#position()}），
 * 不能错用实例输入几何的位置。
 */
public final class InstanceNodes {

    private InstanceNodes() {}

    /** 分类色（与 GeoNodeRegistry.CATEGORIES 的 mesh_edit 一致）。 */
    private static final int COLOR_EDIT = 0xFFF59E0B;

    /** 追加到 mesh_edit 分类的节点（buildTypes 里紧跟在 MeshEditNodes 之后）。 */
    public static List<NodeDef> defs() {
        return List.of(instanceOnPoints());
    }

    /**
     * `instance_on_points`（实例化于点）。
     *
     * <p>端口顺序（= inputs 下标）：0 points GEOMETRY、1 selection BOOL(FIELD, inline true)、
     * 2 instance GEOMETRY、3 pick_instance BOOL(FIELD, inline false)、
     * 4 rotation VECTOR(FIELD, inline (0,0,0)，**单位度**)、5 scale VECTOR(FIELD, inline (1,1,1))
     * → 输出 `instances` GEOMETRY。
     *
     * <p>MVP 限制：
     * <ul>
     *   <li>点集来源：points 几何只要有 mesh 就用其 **POINT 域**（顶点数 = 实例数）；
     *       只有 PointCloud 分量时退化为"全选中 + 默认变换"（FieldContext 不支持点云域，
     *       无法做字段求值，避免逐点重跑图）；</li>
     *   <li>pick_instance：尚无集合（collection）概念，置 true 时告警并忽略；</li>
     *   <li>实例是 GeometrySet.instances 分量，Phase 3 才由落地出口实体化。</li>
     * </ul>
     */
    public static NodeDef instanceOnPoints() {
        return new NodeDef(
                "instance_on_points",
                "geonodes.node.instance_on_points",
                "geonodes.category.mesh_edit",
                COLOR_EDIT,
                List.of(
                        PortDef.geometryIn("points", "geonodes.port.points"),
                        NodesSupport.boolFieldPort("selection", "geonodes.port.selection", true),
                        PortDef.geometryIn("instance", "geonodes.port.instance"),
                        NodesSupport.boolFieldPort("pick_instance", "geonodes.port.pick_instance", false),
                        NodesSupport.vec3FieldPort("rotation", "geonodes.port.rotation",
                                0f, 0f, 0f, -360f, 360f),
                        NodesSupport.vec3FieldPort("scale", "geonodes.port.scale",
                                1f, 1f, 1f, 0.001f, 1000f)),
                List.of(PortDef.out("instances", "geonodes.port.instances", SocketType.GEOMETRY)),
                List.of(),
                InstanceNodes::exec,
                java.util.Set.of(NodeOptions.GEOMETRY_PROCESSOR));
    }

    private static SocketValue[] exec(ExecContext ctx, GeoNode node, SocketValue[] in) {
        GeometrySet pointsGeom = ctx.inGeometry(in, 0);
        GeometrySet sourceGeom = ctx.inGeometry(in, 2);

        // ---- 1. 点集规模与位置来源 ----
        int n;
        boolean meshPoints = pointsGeom.hasMesh();
        if (meshPoints) {
            n = pointsGeom.mesh().vertexCount();
        } else if (pointsGeom.points() != null && !pointsGeom.points().isEmpty()) {
            n = pointsGeom.points().count();
        } else {
            ctx.warn(node, "geonodes.warn.instance_no_points");
            return new SocketValue[]{SocketValue.ofGeometry(GeometrySet.empty())};
        }

        // ---- 2. 实例源几何（空则只告警，输出空实例集合） ----
        if (sourceGeom.isEmpty()) {
            ctx.warn(node, "geonodes.warn.instance_empty");
            return new SocketValue[]{SocketValue.ofGeometry(GeometrySet.ofInstances(Instances.EMPTY))};
        }

        List<Instances.Instance> list = new ArrayList<>(n);

        if (meshPoints) {
            // FieldContext 只为 mesh 的 POINT 域给出 size；POINT 位置 = 顶点位置
            FieldContext fctx = new FieldContext(pointsGeom, AttributeDomain.POINT);
            float[] positions = fctx.position();
            if (positions == null || positions.length != n * 3) {
                positions = pointsGeom.mesh().positionsRaw();   // 防御：理论上不会走到
            }
            // 批量求值（一次数组求值，禁止逐点重跑图）
            boolean[] selection = FieldEvaluator.evalBool(at(in, 1), fctx);
            boolean[] pick = FieldEvaluator.evalBool(at(in, 3), fctx);
            float[] rotation = FieldEvaluator.evalVec3(at(in, 4), fctx);
            float[] scale = FieldEvaluator.evalVec3(at(in, 5), fctx);

            if (anyTrue(pick, n)) {
                // 无集合概念：pick_instance 只能忽略
                ctx.warn(node, "geonodes.warn.pick_instance_unsupported");
            }
            for (int i = 0; i < n; i++) {
                if (!selection[i]) continue;
                Mat4 mat = Mat4.compose(
                        Mat4.fromTranslation(positions[i * 3], positions[i * 3 + 1], positions[i * 3 + 2]),
                        Mat4.fromEulerDegreesXYZ(rotation[i * 3], rotation[i * 3 + 1], rotation[i * 3 + 2]),
                        Mat4.fromScale(scale[i * 3], scale[i * 3 + 1], scale[i * 3 + 2]));
                list.add(new Instances.Instance(sourceGeom, mat));
            }
        } else {
            // PointCloud 分量：FieldContext(POINT) 的 size 为 0（点云不成域），
            // 字段求值不可用 → 全选中 + 默认旋转/缩放（位置仍取点云自身位置）
            boolean pickSingle = at(in, 3) != null && !at(in, 3).isField() && at(in, 3).asBool();
            if (pickSingle) {
                ctx.warn(node, "geonodes.warn.pick_instance_unsupported");
            }
            float[] positions = pointsGeom.points().positionsRaw();
            for (int i = 0; i < n; i++) {
                Mat4 mat = Mat4.compose(
                        Mat4.fromTranslation(positions[i * 3], positions[i * 3 + 1], positions[i * 3 + 2]),
                        Mat4.fromEulerDegreesXYZ(0f, 0f, 0f),
                        Mat4.fromScale(1f, 1f, 1f));
                list.add(new Instances.Instance(sourceGeom, mat));
            }
        }

        return new SocketValue[]{SocketValue.ofGeometry(GeometrySet.ofInstances(new Instances(list)))};
    }

    private static SocketValue at(SocketValue[] in, int idx) {
        return in != null && idx >= 0 && idx < in.length ? in[idx] : null;
    }

    private static boolean anyTrue(boolean[] arr, int n) {
        for (int i = 0; i < n && i < arr.length; i++) {
            if (arr[i]) return true;
        }
        return false;
    }
}
