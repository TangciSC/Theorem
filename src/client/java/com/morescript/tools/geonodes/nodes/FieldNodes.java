package com.morescript.tools.geonodes.nodes;

import java.util.List;

import com.morescript.tools.nodegraph.ColorFunc;
import com.morescript.tools.nodegraph.NoiseFunc;
import com.morescript.tools.geonodes.core.ExecContext;
import com.morescript.tools.geonodes.core.Field;
import com.morescript.tools.geonodes.core.FieldContext;
import com.morescript.tools.geonodes.core.FieldDefaults;
import com.morescript.tools.geonodes.core.FieldEvaluator;
import com.morescript.tools.geonodes.core.GeoNode;
import com.morescript.tools.geonodes.core.NodeDef;
import com.morescript.tools.geonodes.core.NodeOptions;
import com.morescript.tools.geonodes.core.PortDef;
import com.morescript.tools.geonodes.core.SocketType;
import com.morescript.tools.geonodes.core.SocketValue;
import com.morescript.tools.geonodes.core.WidgetSpec;

/**
 * 数值/矢量节点（category: field）：全部实现"单值 / 惰性字段"双态。
 *
 * <p><b>双态规则</b>（与架构 §5.3、NodeExec 契约一致）：
 * <ul>
 *   <li>任一输入是 FIELD → 输出也是 FIELD（用匿名 {@link Field} 组合，求值延迟到消费端，
 *       例如 Phase 2 的 Set Position 在顶点域上批量求值）；</li>
 *   <li>全部输入是单值 → 直接算出一个单值输出。</li>
 * </ul>
 * 字段路径下每个输入先用 {@link FieldEvaluator}（标量自动广播成数组）取数组，再逐元素运算，
 * 因此"常量 + 字段"混合输入无需节点自己判断。
 */
public final class FieldNodes {

    private FieldNodes() {}

    /** 分类色（与 GeoNodeRegistry.CATEGORIES 的 field 一致）。 */
    private static final int COLOR_FIELD = 0xFFA855F7;

    /** 迭代2 节点清单：math / vector_math / combine_xyz / separate_xyz / noise_texture / color_ramp。 */
    public static List<NodeDef> defs() {
        return List.of(math(), vectorMath(), combineXyz(), separateXyz(), noiseTexture(), colorRamp());
    }

    // ------------------------------------------------------------------
    // 枚举（持久化值 = 英文常量；显示走 i18n）
    // ------------------------------------------------------------------

    private static final String[] MATH_OPS = {
            "ADD", "SUBTRACT", "MULTIPLY", "DIVIDE", "POWER", "MINIMUM", "MAXIMUM", "MODULO",
            "ABSOLUTE", "NEGATE", "SQRT", "FLOOR", "CEIL", "ROUND", "FRACT", "SINE", "COSINE", "TANGENT"};

    private static final String[] MATH_OP_LABEL_KEYS = {
            "geonodes.enum.math.ADD", "geonodes.enum.math.SUBTRACT", "geonodes.enum.math.MULTIPLY",
            "geonodes.enum.math.DIVIDE", "geonodes.enum.math.POWER", "geonodes.enum.math.MINIMUM",
            "geonodes.enum.math.MAXIMUM", "geonodes.enum.math.MODULO", "geonodes.enum.math.ABSOLUTE",
            "geonodes.enum.math.NEGATE", "geonodes.enum.math.SQRT", "geonodes.enum.math.FLOOR",
            "geonodes.enum.math.CEIL", "geonodes.enum.math.ROUND", "geonodes.enum.math.FRACT",
            "geonodes.enum.math.SINE", "geonodes.enum.math.COSINE", "geonodes.enum.math.TANGENT"};

    private static final String[] VEC_OPS = {
            "ADD", "SUBTRACT", "MULTIPLY", "DIVIDE", "CROSS", "DOT", "DISTANCE", "NORMALIZE", "LENGTH"};

    private static final String[] VEC_OP_LABEL_KEYS = {
            "geonodes.enum.vector_math.ADD", "geonodes.enum.vector_math.SUBTRACT",
            "geonodes.enum.vector_math.MULTIPLY", "geonodes.enum.vector_math.DIVIDE",
            "geonodes.enum.vector_math.CROSS", "geonodes.enum.vector_math.DOT",
            "geonodes.enum.vector_math.DISTANCE", "geonodes.enum.vector_math.NORMALIZE",
            "geonodes.enum.vector_math.LENGTH"};

    private static final String PARAM_OPERATION = "geonodes.param.operation";

    // ------------------------------------------------------------------
    // math
    // ------------------------------------------------------------------

    /**
     * `math`（运算）：标量三输入 + operation 枚举，输出 `value` FLOAT。
     *
     * <p>端口：a / b / c FLOAT（inline dragFloat，默认 0.5，范围 -10..10）→ `value` FLOAT。
     * 未用到的输入（如 unary 运算）保留在端口上（Blender Math 同款），不影响结果。
     * 迭代2 增加节点级 `clamp`：结果钳到 [0,1]（标量与字段双态都生效）。
     */
    public static NodeDef math() {
        return new NodeDef(
                "math",
                "geonodes.node.math",
                "geonodes.category.field",
                COLOR_FIELD,
                List.of(
                        PortDef.fieldInput("a", "geonodes.port.a", SocketType.FLOAT,
                                0.5f, WidgetSpec.floatWidget("a", null, 0.5f, -10f, 10f)),
                        PortDef.fieldInput("b", "geonodes.port.b", SocketType.FLOAT,
                                0.5f, WidgetSpec.floatWidget("b", null, 0.5f, -10f, 10f)),
                        PortDef.fieldInput("c", "geonodes.port.c", SocketType.FLOAT,
                                0.5f, WidgetSpec.floatWidget("c", null, 0.5f, -10f, 10f))),
                List.of(PortDef.fieldOut("value", "geonodes.port.value", SocketType.FLOAT)),
                List.of(
                        WidgetSpec.combo("operation", PARAM_OPERATION, "ADD", MATH_OPS, MATH_OP_LABEL_KEYS),
                        WidgetSpec.boolWidget("clamp", "geonodes.param.clamp", false)),
                FieldNodes::execMath,
                java.util.Set.of(NodeOptions.FIELD_CAPABLE));
    }

    private static SocketValue[] execMath(ExecContext ctx, GeoNode node, SocketValue[] in) {
        String op = NodesSupport.widgetString(ctx, node, "operation");
        boolean clamp = NodesSupport.widgetBool(ctx, node, "clamp");
        if (NodesSupport.anyField(in)) {
            return new SocketValue[]{SocketValue.ofField(SocketType.FLOAT, floatField(op, in, clamp))};
        }
        float a = NodesSupport.inFloat(ctx, node, in, 0);
        float b = NodesSupport.inFloat(ctx, node, in, 1);
        float c = NodesSupport.inFloat(ctx, node, in, 2);
        float r = applyMath(op, a, b, c);
        if (clamp) r = clamp01(r);
        return new SocketValue[]{SocketValue.ofFloat(r)};
    }

    // ------------------------------------------------------------------
    // vector_math
    // ------------------------------------------------------------------

    /**
     * `vector_math`（矢量运算）：三矢量输入 + operation 枚举。
     *
     * <p>输出两路（与 Blender 一致）：`vector` VECTOR（矢量类操作的结果）与 `value` FLOAT
     * （标量类操作 DOT/DISTANCE/LENGTH 的结果）。不做运算的那一路给零值。
     */
    public static NodeDef vectorMath() {
        return new NodeDef(
                "vector_math",
                "geonodes.node.vector_math",
                "geonodes.category.field",
                COLOR_FIELD,
                List.of(
                        PortDef.fieldInput("a", "geonodes.port.a", SocketType.VECTOR,
                                new float[]{0f, 0f, 0f}, NodesSupport.vec3InlineWidget("a", 0f, 0f, 0f, -10f, 10f)),
                        PortDef.fieldInput("b", "geonodes.port.b", SocketType.VECTOR,
                                new float[]{0f, 0f, 0f}, NodesSupport.vec3InlineWidget("b", 0f, 0f, 0f, -10f, 10f)),
                        PortDef.fieldInput("c", "geonodes.port.c", SocketType.VECTOR,
                                new float[]{0f, 0f, 0f}, NodesSupport.vec3InlineWidget("c", 0f, 0f, 0f, -10f, 10f))),
                List.of(
                        PortDef.fieldOut("vector", "geonodes.port.vector", SocketType.VECTOR),
                        PortDef.fieldOut("value", "geonodes.port.value", SocketType.FLOAT)),
                List.of(WidgetSpec.combo("operation", PARAM_OPERATION, "ADD", VEC_OPS, VEC_OP_LABEL_KEYS)),
                FieldNodes::execVectorMath,
                java.util.Set.of(NodeOptions.FIELD_CAPABLE));
    }

    private static SocketValue[] execVectorMath(ExecContext ctx, GeoNode node, SocketValue[] in) {
        String op = NodesSupport.widgetString(ctx, node, "operation");
        if (NodesSupport.anyField(in)) {
            return new SocketValue[]{
                    SocketValue.ofField(SocketType.VECTOR, vectorField(op, in, true)),
                    SocketValue.ofField(SocketType.FLOAT, vectorField(op, in, false))};
        }
        float[] a = NodesSupport.inVec3(ctx, node, in, 0);
        float[] b = NodesSupport.inVec3(ctx, node, in, 1);
        float[] vec = vectorPart(op, a, b);
        float val = scalarPart(op, a, b);
        return new SocketValue[]{SocketValue.ofVec3(vec), SocketValue.ofFloat(val)};
    }

    // ------------------------------------------------------------------
    // combine_xyz
    // ------------------------------------------------------------------

    /** `combine_xyz`（合并 XYZ）：x/y/z FLOAT → `vector` VECTOR。 */
    public static NodeDef combineXyz() {
        return new NodeDef(
                "combine_xyz",
                "geonodes.node.combine_xyz",
                "geonodes.category.field",
                COLOR_FIELD,
                List.of(
                        PortDef.fieldInput("x", "geonodes.port.x", SocketType.FLOAT,
                                0f, WidgetSpec.floatWidget("x", null, 0f, -100f, 100f)),
                        PortDef.fieldInput("y", "geonodes.port.y", SocketType.FLOAT,
                                0f, WidgetSpec.floatWidget("y", null, 0f, -100f, 100f)),
                        PortDef.fieldInput("z", "geonodes.port.z", SocketType.FLOAT,
                                0f, WidgetSpec.floatWidget("z", null, 0f, -100f, 100f))),
                List.of(PortDef.fieldOut("vector", "geonodes.port.vector", SocketType.VECTOR)),
                List.of(),
                (ctx, node, in) -> {
                    if (NodesSupport.anyField(in)) {
                        final SocketValue sx = in[0], sy = in.length > 1 ? in[1] : null,
                                sz = in.length > 2 ? in[2] : null;
                        Field f = new Field() {
                            @Override
                            public SocketType type() {
                                return SocketType.VECTOR;
                            }

                            @Override
                            public Object evaluate(FieldContext fctx) {
                                float[] x = FieldEvaluator.evalFloat(sx, fctx);
                                float[] y = FieldEvaluator.evalFloat(sy, fctx);
                                float[] z = FieldEvaluator.evalFloat(sz, fctx);
                                float[] out = new float[fctx.size() * 3];
                                for (int i = 0; i < fctx.size(); i++) {
                                    out[i * 3] = x[i];
                                    out[i * 3 + 1] = y[i];
                                    out[i * 3 + 2] = z[i];
                                }
                                return out;
                            }
                        };
                        return new SocketValue[]{SocketValue.ofField(SocketType.VECTOR, f)};
                    }
                    float x = NodesSupport.inFloat(ctx, node, in, 0);
                    float y = NodesSupport.inFloat(ctx, node, in, 1);
                    float z = NodesSupport.inFloat(ctx, node, in, 2);
                    return new SocketValue[]{SocketValue.ofVec3(x, y, z)};
                },
                java.util.Set.of(NodeOptions.FIELD_CAPABLE));
    }

    // ------------------------------------------------------------------
    // separate_xyz
    // ------------------------------------------------------------------

    /** `separate_xyz`（分离 XYZ）：`vector` VECTOR → x/y/z FLOAT（三个输出）。 */
    public static NodeDef separateXyz() {
        return new NodeDef(
                "separate_xyz",
                "geonodes.node.separate_xyz",
                "geonodes.category.field",
                COLOR_FIELD,
                List.of(PortDef.fieldInput("vector", "geonodes.port.vector", SocketType.VECTOR,
                        new float[]{0f, 0f, 0f}, NodesSupport.vec3InlineWidget("vector", 0f, 0f, 0f, -100f, 100f))),
                List.of(
                        PortDef.fieldOut("x", "geonodes.port.x", SocketType.FLOAT),
                        PortDef.fieldOut("y", "geonodes.port.y", SocketType.FLOAT),
                        PortDef.fieldOut("z", "geonodes.port.z", SocketType.FLOAT)),
                List.of(),
                (ctx, node, in) -> {
                    if (NodesSupport.anyField(in)) {
                        final SocketValue sv = in.length > 0 ? in[0] : null;
                        return new SocketValue[]{
                                SocketValue.ofField(SocketType.FLOAT, vecComponentField(sv, 0)),
                                SocketValue.ofField(SocketType.FLOAT, vecComponentField(sv, 1)),
                                SocketValue.ofField(SocketType.FLOAT, vecComponentField(sv, 2))};
                    }
                    float[] v = NodesSupport.inVec3(ctx, node, in, 0);
                    return new SocketValue[]{
                            SocketValue.ofFloat(v[0]), SocketValue.ofFloat(v[1]), SocketValue.ofFloat(v[2])};
                },
                java.util.Set.of(NodeOptions.FIELD_CAPABLE));
    }

    /** 取矢量字段的第 comp 个分量（FLOAT 字段）。 */
    private static Field vecComponentField(final SocketValue src, final int comp) {
        return new Field() {
            @Override
            public SocketType type() {
                return SocketType.FLOAT;
            }

            @Override
            public Object evaluate(FieldContext fctx) {
                float[] v = FieldEvaluator.evalVec3(src, fctx);
                float[] out = new float[fctx.size()];
                for (int i = 0; i < out.length; i++) out[i] = v[i * 3 + comp];
                return out;
            }
        };
    }

    // ------------------------------------------------------------------
    // 字段组合（math）
    // ------------------------------------------------------------------

    private static Field floatField(final String op, final SocketValue[] in, final boolean clamp) {
        final SocketValue a = in.length > 0 ? in[0] : null;
        final SocketValue b = in.length > 1 ? in[1] : null;
        final SocketValue c = in.length > 2 ? in[2] : null;
        return new Field() {
            @Override
            public SocketType type() {
                return SocketType.FLOAT;
            }

            @Override
            public Object evaluate(FieldContext fctx) {
                float[] av = FieldEvaluator.evalFloat(a, fctx);
                float[] bv = FieldEvaluator.evalFloat(b, fctx);
                float[] cv = FieldEvaluator.evalFloat(c, fctx);
                float[] out = new float[fctx.size()];
                for (int i = 0; i < out.length; i++) {
                    float r = applyMath(op, av[i], bv[i], cv[i]);
                    out[i] = clamp ? clamp01(r) : r;
                }
                return out;
            }
        };
    }

    // ------------------------------------------------------------------
    // 字段组合（vector_math）
    // ------------------------------------------------------------------

    private static Field vectorField(final String op, final SocketValue[] in, final boolean wantVector) {
        final SocketValue a = in.length > 0 ? in[0] : null;
        final SocketValue b = in.length > 1 ? in[1] : null;
        return new Field() {
            @Override
            public SocketType type() {
                return wantVector ? SocketType.VECTOR : SocketType.FLOAT;
            }

            @Override
            public Object evaluate(FieldContext fctx) {
                float[] av = FieldEvaluator.evalVec3(a, fctx);
                float[] bv = FieldEvaluator.evalVec3(b, fctx);
                int n = fctx.size();
                if (wantVector) {
                    float[] out = new float[n * 3];
                    for (int i = 0; i < n; i++) {
                        float[] va = {av[i * 3], av[i * 3 + 1], av[i * 3 + 2]};
                        float[] vb = {bv[i * 3], bv[i * 3 + 1], bv[i * 3 + 2]};
                        float[] r = vectorPart(op, va, vb);
                        out[i * 3] = r[0];
                        out[i * 3 + 1] = r[1];
                        out[i * 3 + 2] = r[2];
                    }
                    return out;
                }
                float[] out = new float[n];
                for (int i = 0; i < n; i++) {
                    float[] va = {av[i * 3], av[i * 3 + 1], av[i * 3 + 2]};
                    float[] vb = {bv[i * 3], bv[i * 3 + 1], bv[i * 3 + 2]};
                    out[i] = scalarPart(op, va, vb);
                }
                return out;
            }
        };
    }

    // ------------------------------------------------------------------
    // 纯函数运算（标量 / 矢量）
    // ------------------------------------------------------------------

    /** 标量运算（Blender Math 语义子集）。未知 op 原样返回 a。 */
    static float applyMath(String op, float a, float b, float c) {
        if (op == null) return a;
        return switch (op) {
            case "ADD" -> a + b;
            case "SUBTRACT" -> a - b;
            case "MULTIPLY" -> a * b;
            case "DIVIDE" -> b == 0f ? 0f : a / b;
            case "POWER" -> (float) Math.pow(a, b);
            case "MINIMUM" -> Math.min(a, b);
            case "MAXIMUM" -> Math.max(a, b);
            // Blender 的 modulo 结果符号跟随除数（floor 取模），与 Java % 不同
            case "MODULO" -> b == 0f ? 0f : a - b * (float) Math.floor(a / b);
            case "ABSOLUTE" -> Math.abs(a);
            case "NEGATE" -> -a;
            // Blender SQRT 对负数返回 0（不是 NaN）
            case "SQRT" -> a <= 0f ? 0f : (float) Math.sqrt(a);
            case "FLOOR" -> (float) Math.floor(a);
            case "CEIL" -> (float) Math.ceil(a);
            case "ROUND" -> (float) Math.rint(a);
            case "FRACT" -> a - (float) Math.floor(a);
            case "SINE" -> (float) Math.sin(a);
            case "COSINE" -> (float) Math.cos(a);
            case "TANGENT" -> (float) Math.tan(a);
            default -> a;
        };
    }

    /** 矢量类运算的结果（未参与该分支的 op 返回零矢量）。 */
    static float[] vectorPart(String op, float[] a, float[] b) {
        if (op == null) return new float[]{a[0], a[1], a[2]};
        return switch (op) {
            case "ADD" -> new float[]{a[0] + b[0], a[1] + b[1], a[2] + b[2]};
            case "SUBTRACT" -> new float[]{a[0] - b[0], a[1] - b[1], a[2] - b[2]};
            case "MULTIPLY" -> new float[]{a[0] * b[0], a[1] * b[1], a[2] * b[2]};
            case "DIVIDE" -> new float[]{div(a[0], b[0]), div(a[1], b[1]), div(a[2], b[2])};
            case "CROSS" -> new float[]{
                    a[1] * b[2] - a[2] * b[1],
                    a[2] * b[0] - a[0] * b[2],
                    a[0] * b[1] - a[1] * b[0]};
            case "NORMALIZE" -> normalize(a);
            default -> new float[]{0f, 0f, 0f};
        };
    }

    /** 标量类运算的结果（未参与该分支的 op 返回 0）。 */
    static float scalarPart(String op, float[] a, float[] b) {
        if (op == null) return 0f;
        return switch (op) {
            case "DOT" -> a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
            case "DISTANCE" -> {
                float dx = a[0] - b[0], dy = a[1] - b[1], dz = a[2] - b[2];
                yield (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            }
            case "LENGTH" -> (float) Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
            default -> 0f;
        };
    }

    private static float div(float a, float b) {
        return b == 0f ? 0f : a / b;
    }

    private static float[] normalize(float[] v) {
        float len = (float) Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        if (len == 0f) return new float[]{0f, 0f, 0f};
        return new float[]{v[0] / len, v[1] / len, v[2] / len};
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : Math.min(v, 1f);
    }

    private static SocketValue at(SocketValue[] in, int idx) {
        return in != null && idx >= 0 && idx < in.length ? in[idx] : null;
    }

    // ==================================================================
    // noise_texture（噪波纹理）
    //
    // 数值逻辑**复用旧系统的纯函数库** com.morescript.tools.nodegraph.NoiseFunc
    // （与旧 RuleGraph 的 perlin_noise 节点同源，见其 RuleGraphModel.java:525-547）：
    //   fac   = NoiseFunc.perlinFractalDistorted(p, dim, detail, roughness, lacunarity,
    //                                           offset=0, gain=1, distortion, type, normalize, seed)
    //   color = NoiseFunc.perlinFloat3FractalDistorted(...) 的三通道结果
    // 其中 offset/gain 在旧节点里是端口（默认 0/1）；Blender 5.3 Noise Texture 没有这两个端口，
    // 所以这里固定传 0.0 / 1.0（等价于旧节点默认值）。
    // ==================================================================

    private static final String[] DIMENSIONS = {"1D", "2D", "3D", "4D"};
    private static final String[] DIMENSION_LABEL_KEYS = {
            "geonodes.enum.dimensions.1D", "geonodes.enum.dimensions.2D",
            "geonodes.enum.dimensions.3D", "geonodes.enum.dimensions.4D"};

    private static final String[] NOISE_TYPES = {
            "FBM", "MULTIFRACTAL", "HYBRID_MULTIFRACTAL", "RIDGED_MULTIFRACTAL", "HETERO_TERRAIN"};
    private static final String[] NOISE_TYPE_LABEL_KEYS = {
            "geonodes.enum.noise_type.FBM", "geonodes.enum.noise_type.MULTIFRACTAL",
            "geonodes.enum.noise_type.HYBRID_MULTIFRACTAL",
            "geonodes.enum.noise_type.RIDGED_MULTIFRACTAL",
            "geonodes.enum.noise_type.HETERO_TERRAIN"};

    private static final String PARAM_DIMENSIONS = "geonodes.param.dimensions";
    private static final String PARAM_NOISE_TYPE = "geonodes.param.noise_type";
    private static final String PARAM_NORMALIZE = "geonodes.param.normalize";

    /**
     * `noise_texture`（噪波纹理）：Blender 5.3 Noise Texture 的 Java 移植，**恒定输出字段**。
     *
     * <p>端口：`vector` VECTOR（FIELD，未连接时默认 = 位置字段 {@link FieldDefaults#position()}，
     * 即 Generated 坐标语义）、`w`/`scale`/`detail`/`roughness`/`lacunarity`/`distortion` FLOAT(FIELD)
     * → 输出 `fac` FLOAT(FIELD)、`color` COLOR(FIELD)。
     * 节点级控件：`dimensions`（1D/2D/3D/4D）、`noise_type`（5 种分形）、`normalize`（fBM 规格化）。
     *
     * <p>两个输出都是匿名 {@link Field}：只有在消费端（如 Phase 2 的 Set Position）才逐元素求值，
     * 每个 Field 内部先用 {@link FieldEvaluator} 把 7 个输入一次广播/求值成数组，再逐元素调用旧库。
     */
    public static NodeDef noiseTexture() {
        return new NodeDef(
                "noise_texture",
                "geonodes.node.noise_texture",
                "geonodes.category.field",
                COLOR_FIELD,
                List.of(
                        PortDef.implicitFieldIn("vector", "geonodes.port.vector", SocketType.VECTOR,
                                FieldDefaults.position()),
                        NodesSupport.floatFieldPort("w", "geonodes.port.w", 0f, -10f, 10f),
                        NodesSupport.floatFieldPort("scale", "geonodes.port.scale", 5f, -10f, 10f),
                        NodesSupport.floatFieldPort("detail", "geonodes.port.detail", 2f, 0f, 15f),
                        NodesSupport.floatFieldPort("roughness", "geonodes.port.roughness", 0.5f, 0f, 1f),
                        NodesSupport.floatFieldPort("lacunarity", "geonodes.port.lacunarity", 2f, 0f, 10f),
                        NodesSupport.floatFieldPort("distortion", "geonodes.port.distortion", 0f, 0f, 5f)),
                List.of(
                        PortDef.fieldOut("fac", "geonodes.port.fac", SocketType.FLOAT),
                        PortDef.fieldOut("color", "geonodes.port.color", SocketType.COLOR)),
                List.of(
                        WidgetSpec.combo("dimensions", PARAM_DIMENSIONS, "3D", DIMENSIONS, DIMENSION_LABEL_KEYS),
                        WidgetSpec.combo("noise_type", PARAM_NOISE_TYPE, "FBM", NOISE_TYPES, NOISE_TYPE_LABEL_KEYS),
                        WidgetSpec.boolWidget("normalize", PARAM_NORMALIZE, true)),
                FieldNodes::execNoiseTexture,
                java.util.Set.of(NodeOptions.FIELD_CAPABLE));
    }

    private static SocketValue[] execNoiseTexture(ExecContext ctx, GeoNode node, SocketValue[] in) {
        final int dim = dimensionOf(NodesSupport.widgetString(ctx, node, "dimensions"));
        final String noiseType = legacyNoiseType(NodesSupport.widgetString(ctx, node, "noise_type"));
        final boolean normalize = NodesSupport.widgetBool(ctx, node, "normalize");
        final SocketValue[] ins = in;

        Field fac = new Field() {
            @Override
            public SocketType type() {
                return SocketType.FLOAT;
            }

            @Override
            public Object evaluate(FieldContext fctx) {
                float[][] v = evalNoiseInputs(ins, fctx);
                int n = fctx.size();
                float[] out = new float[n];
                for (int i = 0; i < n; i++) {
                    double[] p = noiseCoords(v[0], v[1], i, dim, v[2][i]);
                    out[i] = (float) NoiseFunc.perlinFractalDistorted(p, dim,
                            v[3][i], v[4][i], v[5][i], 0.0, 1.0, v[6][i], noiseType, normalize, 0L);
                }
                return out;
            }
        };
        Field color = new Field() {
            @Override
            public SocketType type() {
                return SocketType.COLOR;
            }

            @Override
            public Object evaluate(FieldContext fctx) {
                float[][] v = evalNoiseInputs(ins, fctx);
                int n = fctx.size();
                float[] out = new float[n * 4];   // COLOR 字段规范 = 每元素 4 分量（alpha 固定 1）
                for (int i = 0; i < n; i++) {
                    double[] p = noiseCoords(v[0], v[1], i, dim, v[2][i]);
                    double[] c = NoiseFunc.perlinFloat3FractalDistorted(p, dim,
                            v[3][i], v[4][i], v[5][i], 0.0, 1.0, v[6][i], noiseType, normalize, 0L);
                    out[i * 4] = (float) c[0];
                    out[i * 4 + 1] = (float) c[1];
                    out[i * 4 + 2] = (float) c[2];
                    out[i * 4 + 3] = 1f;
                }
                return out;
            }
        };
        return new SocketValue[]{
                SocketValue.ofField(SocketType.FLOAT, fac),
                SocketValue.ofField(SocketType.COLOR, color)};
    }

    /** 一次求值 7 个噪波输入 → [vector(3N), w(N), scale, detail, roughness, lacunarity, distortion]。 */
    private static float[][] evalNoiseInputs(SocketValue[] in, FieldContext fctx) {
        return new float[][]{
                FieldEvaluator.evalVec3(at(in, 0), fctx),
                FieldEvaluator.evalFloat(at(in, 1), fctx),
                FieldEvaluator.evalFloat(at(in, 2), fctx),
                FieldEvaluator.evalFloat(at(in, 3), fctx),
                FieldEvaluator.evalFloat(at(in, 4), fctx),
                FieldEvaluator.evalFloat(at(in, 5), fctx),
                FieldEvaluator.evalFloat(at(in, 6), fctx)};
    }

    /** 维度组装（与旧 RuleGraphModel.noiseCoord 同构：1D=W、2D/3D=Vector、4D=Vector+W），并乘 scale。 */
    private static double[] noiseCoords(float[] vec, float[] w, int i, int dim, float scale) {
        double[] p = new double[dim];
        switch (dim) {
            case 1 -> p[0] = w[i];
            case 2 -> {
                p[0] = vec[i * 3];
                p[1] = vec[i * 3 + 1];
            }
            case 4 -> {
                p[0] = vec[i * 3];
                p[1] = vec[i * 3 + 1];
                p[2] = vec[i * 3 + 2];
                p[3] = w[i];
            }
            default -> {
                p[0] = vec[i * 3];
                p[1] = vec[i * 3 + 1];
                p[2] = vec[i * 3 + 2];
            }
        }
        for (int k = 0; k < dim; k++) p[k] *= scale;
        return p;
    }

    private static int dimensionOf(String s) {
        return switch (s == null ? "3D" : s) {
            case "1D" -> 1;
            case "2D" -> 2;
            case "4D" -> 4;
            default -> 3;
        };
    }

    /** 新枚举（英文常量）→ 旧库 NoiseFunc.perlinSelect 的 type 字符串（fbm/multifractal/...）。 */
    private static String legacyNoiseType(String s) {
        return switch (s == null ? "FBM" : s) {
            case "MULTIFRACTAL" -> "multifractal";
            case "HYBRID_MULTIFRACTAL" -> "hybrid";
            case "RIDGED_MULTIFRACTAL" -> "ridged";
            case "HETERO_TERRAIN" -> "hetero";
            default -> "fbm";
        };
    }

    // ==================================================================
    // color_ramp（颜色渐变）
    //
    // 复用旧系统纯函数库 com.morescript.tools.nodegraph.ColorFunc：
    //   props["stops"] = List<ColorFunc.RampStop>（GeoGraphIo 负责反序列化归一，节点侧再容错）
    //   求值 = ColorFunc.rampEvaluate(stops, fac, RAMP_INTERP_*, RAMP_MODE_*) → double[4]（rgb + alpha）
    // 与旧 RuleGraph 的 color_ramp 节点共享同一套色带插值/色彩模式语义。
    // ==================================================================

    private static final String[] INTERPOLATIONS = {"linear", "ease", "constant", "bspline", "cardinal"};
    private static final String[] INTERPOLATION_LABEL_KEYS = {
            "geonodes.enum.interpolation.LINEAR", "geonodes.enum.interpolation.EASE",
            "geonodes.enum.interpolation.CONSTANT", "geonodes.enum.interpolation.BSPLINE",
            "geonodes.enum.interpolation.CARDINAL"};

    private static final String[] COLOR_MODES = {"rgb", "hsv", "hsl"};
    private static final String[] COLOR_MODE_LABEL_KEYS = {
            "geonodes.enum.color_mode.RGB", "geonodes.enum.color_mode.HSV",
            "geonodes.enum.color_mode.HSL"};

    private static final String PARAM_INTERPOLATION = "geonodes.param.interpolation";
    private static final String PARAM_COLOR_MODE = "geonodes.param.color_mode";

    /**
     * `color_ramp`（颜色渐变）：Blender 5.3 Color Ramp 的移植，**恒定输出字段**。
     *
     * <p>端口：`fac` FLOAT(FIELD，inline 默认 0.5) → `color` COLOR(FIELD)、`alpha` FLOAT(FIELD)。
     * 节点级控件：`stops`（RAMP 色带，props["stops"] = List&lt;RampStop&gt;，默认两色标黑→白）、
     * `interpolation`（linear/ease/constant/bspline/cardinal）、`color_mode`（rgb/hsv/hsl）。
     *
     * <p>色带数据在节点创建时由 {@link NodesSupport#initNodeProps} 写入默认两色标；
     * 若 props 缺失/类型不合法（过渡期 List&lt;Map&gt;），{@link NodesSupport#readRampStops} 会
     * 回退默认并写回。
     */
    public static NodeDef colorRamp() {
        return new NodeDef(
                "color_ramp",
                "geonodes.node.color_ramp",
                "geonodes.category.field",
                COLOR_FIELD,
                List.of(PortDef.fieldInput("fac", "geonodes.port.fac", SocketType.FLOAT,
                        0.5f, WidgetSpec.floatWidget("fac", null, 0.5f, 0f, 1f))),
                List.of(
                        PortDef.fieldOut("color", "geonodes.port.color", SocketType.COLOR),
                        PortDef.fieldOut("alpha", "geonodes.port.alpha", SocketType.FLOAT)),
                List.of(
                        WidgetSpec.ramp("stops", "geonodes.param.stops"),
                        WidgetSpec.combo("interpolation", PARAM_INTERPOLATION, "linear",
                                INTERPOLATIONS, INTERPOLATION_LABEL_KEYS),
                        WidgetSpec.combo("color_mode", PARAM_COLOR_MODE, "rgb",
                                COLOR_MODES, COLOR_MODE_LABEL_KEYS)),
                FieldNodes::execColorRamp,
                java.util.Set.of(NodeOptions.FIELD_CAPABLE));
    }

    private static SocketValue[] execColorRamp(ExecContext ctx, GeoNode node, SocketValue[] in) {
        final List<ColorFunc.RampStop> stops = NodesSupport.readRampStops(node, "stops");
        final int interp = rampInterpIndex(NodesSupport.widgetString(ctx, node, "interpolation"));
        final int mode = rampModeIndex(NodesSupport.widgetString(ctx, node, "color_mode"));
        final SocketValue fac = at(in, 0);

        Field color = new Field() {
            @Override
            public SocketType type() {
                return SocketType.COLOR;
            }

            @Override
            public Object evaluate(FieldContext fctx) {
                float[] f = FieldEvaluator.evalFloat(fac, fctx);
                float[] out = new float[fctx.size() * 4];
                for (int i = 0; i < fctx.size(); i++) {
                    double[] c = ColorFunc.rampEvaluate(stops, f[i], interp, mode);
                    out[i * 4] = (float) c[0];
                    out[i * 4 + 1] = (float) c[1];
                    out[i * 4 + 2] = (float) c[2];
                    out[i * 4 + 3] = (float) c[3];
                }
                return out;
            }
        };
        Field alpha = new Field() {
            @Override
            public SocketType type() {
                return SocketType.FLOAT;
            }

            @Override
            public Object evaluate(FieldContext fctx) {
                float[] f = FieldEvaluator.evalFloat(fac, fctx);
                float[] out = new float[fctx.size()];
                for (int i = 0; i < fctx.size(); i++) {
                    out[i] = (float) ColorFunc.rampEvaluate(stops, f[i], interp, mode)[3];
                }
                return out;
            }
        };
        return new SocketValue[]{
                SocketValue.ofField(SocketType.COLOR, color),
                SocketValue.ofField(SocketType.FLOAT, alpha)};
    }

    private static int rampInterpIndex(String s) {
        return switch (s == null ? "linear" : s) {
            case "ease" -> ColorFunc.RAMP_INTERP_EASE;
            case "constant" -> ColorFunc.RAMP_INTERP_CONSTANT;
            case "bspline" -> ColorFunc.RAMP_INTERP_BSPLINE;
            case "cardinal" -> ColorFunc.RAMP_INTERP_CARDINAL;
            default -> ColorFunc.RAMP_INTERP_LINEAR;
        };
    }

    private static int rampModeIndex(String s) {
        return switch (s == null ? "rgb" : s) {
            case "hsv" -> ColorFunc.RAMP_MODE_HSV;
            case "hsl" -> ColorFunc.RAMP_MODE_HSL;
            default -> ColorFunc.RAMP_MODE_RGB;
        };
    }
}
