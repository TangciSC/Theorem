package com.morescript.tools.nodegraph;

import com.morescript.jni.NativeNoise;
import com.morescript.tools.nodegraph.RuleGraphModel.NodeTypeDef;
import com.morescript.tools.nodegraph.RuleGraphModel.PreviewFn;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleGraph;
import com.morescript.tools.nodegraph.RuleGraphModel.RuleNode;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.DynamicTexture;

import java.util.HashMap;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * 节点预览纹理管理(注册表 preview 函数驱动, props 变化自动重生成)。
 * 纹理生成依赖全图求值快照(RuleEvaluator), 结果缓存复用, 图内容变化时失效。
 * perlin/voronoi/white 噪声节点走 Rust 批量通道(rayon 并行), 异常时回退 Java lambda。
 */
public final class NodeGraphPreview {

    private final Map<Integer, DynamicTexture> textures = new HashMap<>();
    private final Map<Integer, Integer> hashes = new HashMap<>();
    private boolean reload = true;   // 下一帧绘制前清理重建(避免帧内 use-after-free)
    private RuleEvaluator.EvalResult evalCache;
    private boolean rustPreviewOk = true;   // Rust 批量预览可用性(异常后回退 Java)
    /** 字段预览整图网格缓存(像素 i → 全节点输出表); 失效时一次并行重建, 全部字段节点复用。 */
    private Map<Integer, RuleGraphModel.Value[]>[] fieldGrid;
    private boolean fieldGridDirty = true;

    NodeGraphPreview() {}

    /** Rust 批量预览(返回 ARGB 像素)或 null(不支持/失败)。 */
    private int[] tryRustPreview(RuleNode n, NodeTypeDef d, double[] inputs) {
        if (!rustPreviewOk) return null;
        try {
            // Vector 端口连接值(快照 [0..2])作为预览坐标偏移(归一化域; Blender: 偏移随坐标一起乘 Scale; 未连接 = 0)
            double vx = RuleGraphModel.snap(inputs, 0, 0.0);
            double vy = RuleGraphModel.snap(inputs, 1, 0.0);
            double vz = RuleGraphModel.snap(inputs, 2, 0.0);
            double[] vals = switch (n.type) {
                case "perlin_noise" -> {
                    String type = RuleGraphModel.strProp(n, "type", "fbm");
                    int typeIdx = switch (type) {
                        case "multifractal" -> 1;
                        case "hybrid" -> 2;
                        case "ridged" -> 3;
                        case "hetero" -> 4;
                        default -> 0;
                    };
                    double scale = RuleGraphModel.snap(inputs, 4, RuleGraphModel.floatProp(n, "scale_val", 5.0));
                    double detail = RuleGraphModel.snap(inputs, 5, RuleGraphModel.floatProp(n, "detail_val", 2.0));
                    double roughness = RuleGraphModel.snap(inputs, 6, RuleGraphModel.floatProp(n, "roughness_val", 0.5));
                    double lacunarity = RuleGraphModel.snap(inputs, 7, RuleGraphModel.floatProp(n, "lacunarity_val", 2.0));
                    double offset = RuleGraphModel.snap(inputs, 8, RuleGraphModel.floatProp(n, "offset_val", 0.0));
                    double gain = RuleGraphModel.snap(inputs, 9, RuleGraphModel.floatProp(n, "gain_val", 1.0));
                    double distortion = RuleGraphModel.snap(inputs, 10, RuleGraphModel.floatProp(n, "distortion_val", 0.0));
                    boolean normalize = RuleGraphModel.boolProp(n, "normalize", true);
                    yield NativeNoise.previewNoiseBatch(0, new double[]{
                        typeIdx, scale, detail, roughness, lacunarity,
                        offset, gain, distortion, normalize ? 1 : 0, vx, vy, vz }, RuleGraphModel.PREVIEW_SIZE);
                }
                case "voronoi_noise" -> {
                    int feature = RuleGraphModel.voronoiFeature(n);
                    int metric = RuleGraphModel.voronoiMetric(n);
                    double scale = RuleGraphModel.snap(inputs, 4, RuleGraphModel.floatProp(n, "scale_val", 5.0));
                    double detail = RuleGraphModel.snap(inputs, 5, RuleGraphModel.floatProp(n, "detail_val", 2.0));
                    double roughness = RuleGraphModel.snap(inputs, 6, RuleGraphModel.floatProp(n, "roughness_val", 0.5));
                    double lacunarity = RuleGraphModel.snap(inputs, 7, RuleGraphModel.floatProp(n, "lacunarity_val", 2.0));
                    double smoothnessIn = RuleGraphModel.snap(inputs, 8, RuleGraphModel.floatProp(n, "smoothness_val", 1.0));
                    double exponent = RuleGraphModel.snap(inputs, 9, RuleGraphModel.floatProp(n, "exponent_val", 0.5));
                    double randomness = clamp01(RuleGraphModel.snap(inputs, 10, RuleGraphModel.floatProp(n, "randomness_val", 1.0)));
                    double smoothness = feature == NoiseFunc.VORONOI_FEATURE_SMOOTH_F1
                        ? Math.max(0.0, Math.min(smoothnessIn / 2.0, 0.5)) : 0.0;
                    boolean normalize = RuleGraphModel.boolProp(n, "normalize", false);
                    yield NativeNoise.previewNoiseBatch(1, new double[]{
                        feature, metric, scale, detail, roughness, lacunarity,
                        smoothness, exponent, randomness, normalize ? 1 : 0, vx, vy, vz }, RuleGraphModel.PREVIEW_SIZE);
                }
                case "white_noise" ->
                    NativeNoise.previewNoiseBatch(2, new double[]{ vx, vy, vz }, RuleGraphModel.PREVIEW_SIZE);
                case "gabor_noise" -> {
                    int gtype = "3D".equals(RuleGraphModel.strProp(n, "type", "2D")) ? 1 : 0;
                    double scale = RuleGraphModel.snap(inputs, 3, RuleGraphModel.floatProp(n, "scale_val", 5.0));
                    double freq = RuleGraphModel.snap(inputs, 4, RuleGraphModel.floatProp(n, "frequency_val", 2.0));
                    double aniso = clamp01(RuleGraphModel.snap(inputs, 5, RuleGraphModel.floatProp(n, "anisotropy_val", 1.0)));
                    double ang = RuleGraphModel.snap(inputs, 6, RuleGraphModel.floatProp(n, "orientation2d_val", Math.PI / 4.0));
                    double ox = RuleGraphModel.snap(inputs, 7, Double.NaN);
                    double oy = RuleGraphModel.snap(inputs, 8, Double.NaN);
                    double oz = RuleGraphModel.snap(inputs, 9, Double.NaN);
                    double o1 = ang, o2 = 0.0, o3 = 0.0;
                    if (gtype == 1) {
                        if (Double.isNaN(ox)) { o1 = Math.sqrt(0.5); o2 = Math.sqrt(0.5); o3 = 0.0; }
                        else { o1 = ox; o2 = oy; o3 = oz; }
                    }
                    yield NativeNoise.previewNoiseBatch(3, new double[]{
                        gtype, scale, freq, aniso, o1, o2, o3, vx, vy, vz }, RuleGraphModel.PREVIEW_SIZE);
                }
                case "wave" -> {
                    int wtype = "rings".equals(RuleGraphModel.strProp(n, "type", "bands"))
                        ? NoiseFunc.WAVE_RINGS : NoiseFunc.WAVE_BANDS;
                    String dirS = wtype == NoiseFunc.WAVE_RINGS
                        ? RuleGraphModel.strProp(n, "rings_dir", "x") : RuleGraphModel.strProp(n, "bands_dir", "x");
                    int dir = "y".equals(dirS) ? NoiseFunc.WAVE_DIR_Y
                        : "z".equals(dirS) ? NoiseFunc.WAVE_DIR_Z
                        : ("diagonal".equals(dirS) || "spherical".equals(dirS)) ? NoiseFunc.WAVE_DIR_DIAGONAL
                        : NoiseFunc.WAVE_DIR_X;
                    String prof = RuleGraphModel.strProp(n, "profile", "sin");
                    int profile = "saw".equals(prof) ? NoiseFunc.WAVE_PROFILE_SAW
                        : "tri".equals(prof) ? NoiseFunc.WAVE_PROFILE_TRI : NoiseFunc.WAVE_PROFILE_SIN;
                    double scale = RuleGraphModel.snap(inputs, 3, RuleGraphModel.floatProp(n, "scale_val", 5.0));
                    double dist = RuleGraphModel.snap(inputs, 4, RuleGraphModel.floatProp(n, "distortion_val", 0.0));
                    double detail = RuleGraphModel.snap(inputs, 5, RuleGraphModel.floatProp(n, "detail_val", 2.0));
                    double dscale = RuleGraphModel.snap(inputs, 6, RuleGraphModel.floatProp(n, "dscale_val", 1.0));
                    double drough = RuleGraphModel.snap(inputs, 7, RuleGraphModel.floatProp(n, "drough_val", 0.5));
                    double phase = RuleGraphModel.snap(inputs, 8, RuleGraphModel.floatProp(n, "phase_val", 0.0));
                    yield NativeNoise.previewNoiseBatch(4, new double[]{
                        wtype, dir, profile, scale, dist, detail, dscale, drough, phase, vx, vy, vz },
                        RuleGraphModel.PREVIEW_SIZE);
                }
                case "checker" -> {
                    double cscale = RuleGraphModel.snap(inputs, 9, RuleGraphModel.floatProp(n, "scale_val", 5.0));
                    yield NativeNoise.previewNoiseBatch(5, new double[]{ cscale, vx, vy, vz },
                        RuleGraphModel.PREVIEW_SIZE);
                }
                case "gradient" -> {
                    int gtype = RuleGraphModel.gradientType(n);
                    yield NativeNoise.previewNoiseBatch(6, new double[]{ gtype, vx, vy, vz },
                        RuleGraphModel.PREVIEW_SIZE);
                }
                case "magic" -> {
                    double mscale = RuleGraphModel.snap(inputs, 3, RuleGraphModel.floatProp(n, "scale_val", 5.0));
                    double mdist = RuleGraphModel.snap(inputs, 4, RuleGraphModel.floatProp(n, "distortion_val", 1.0));
                    int depth = RuleGraphModel.intProp(n, "depth", 2);
                    yield NativeNoise.previewNoiseBatch(7, new double[]{ mscale, mdist, depth, vx, vy, vz },
                        RuleGraphModel.PREVIEW_SIZE);
                }
                case "brick" -> {
                    double bscale = RuleGraphModel.snap(inputs, 12, RuleGraphModel.floatProp(n, "scale_val", 5.0));
                    double mSize = RuleGraphModel.snap(inputs, 13, RuleGraphModel.floatProp(n, "mortar_size_val", 0.02));
                    double mSmooth = RuleGraphModel.snap(inputs, 14, RuleGraphModel.floatProp(n, "mortar_smooth_val", 0.1));
                    double bias = RuleGraphModel.snap(inputs, 15, RuleGraphModel.floatProp(n, "bias_val", 0.0));
                    double bWidth = RuleGraphModel.snap(inputs, 16, RuleGraphModel.floatProp(n, "brick_width_val", 0.5));
                    double rHeight = RuleGraphModel.snap(inputs, 17, RuleGraphModel.floatProp(n, "row_height_val", 0.25));
                    yield NativeNoise.previewNoiseBatch(8, new double[]{
                        RuleGraphModel.floatProp(n, "offset_val", 0.5),
                        RuleGraphModel.intProp(n, "offset_freq", 2),
                        RuleGraphModel.floatProp(n, "squash_val", 1.0),
                        RuleGraphModel.intProp(n, "squash_freq", 2),
                        bscale, mSize, mSmooth, bias, bWidth, rHeight, vx, vy, vz },
                        RuleGraphModel.PREVIEW_SIZE);
                }
                // 噪声扩展：与 Rust preview_simplex / preview_domain_warp / preview_curl 参数顺序一一对应。
                // 快照槽位沿用现有约定：[0..2]=Vector 连接的 (vx,vy,vz)，其后按端口顺序，
                // 未连接的端口用控件值。注意 perlin 把 w_val 放在槽 3，故其 vy 实际是 W 端口值
                // —— 这里保持一致（改槽位会破坏既有图的预览）。
                case "simplex_noise" -> {
                    double sscale = RuleGraphModel.snap(inputs, 3, RuleGraphModel.floatProp(n, "scale_val", 5.0));
                    double sdetail = RuleGraphModel.snap(inputs, 4, RuleGraphModel.floatProp(n, "detail_val", 4.0));
                    double srough = RuleGraphModel.snap(inputs, 5, RuleGraphModel.floatProp(n, "roughness_val", 0.5));
                    double slac = RuleGraphModel.snap(inputs, 6, RuleGraphModel.floatProp(n, "lacunarity_val", 2.0));
                    yield NativeNoise.previewNoiseBatch(9, new double[]{
                        sscale, sdetail, srough, slac, vx, vy, vz },
                        RuleGraphModel.PREVIEW_SIZE);
                }
                case "warp_noise" -> {
                    int dwType = NoiseFunc.baseNoiseIndex(RuleGraphModel.strProp(n, "noise_type", "perlin"));
                    yield NativeNoise.previewNoiseBatch(10, new double[]{
                        dwType,
                        RuleGraphModel.floatProp(n, "freq_val", 2.0),
                        RuleGraphModel.floatProp(n, "strength_val", 0.8),
                        RuleGraphModel.floatProp(n, "scale_val", 3.0),
                        vx, vy, vz },
                        RuleGraphModel.PREVIEW_SIZE);
                }
                case "curl_noise" -> {
                    int clType = NoiseFunc.baseNoiseIndex(RuleGraphModel.strProp(n, "noise_type", "perlin"));
                    yield NativeNoise.previewNoiseBatch(11, new double[]{
                        clType,
                        RuleGraphModel.floatProp(n, "freq_val", 2.0),
                        RuleGraphModel.floatProp(n, "scale_val", 5.0),
                        vx, vy, vz },
                        RuleGraphModel.PREVIEW_SIZE);
                }
                default -> null;
            };
            if (vals == null || vals.length != RuleGraphModel.PREVIEW_SIZE * RuleGraphModel.PREVIEW_SIZE) return null;
            boolean heat = RuleGraphModel.boolProp(n, "heat", false);
            int[] argb = new int[vals.length];
            for (int i = 0; i < vals.length; i++) {
                double v = vals[i] < 0.0 ? 0.0 : (vals[i] > 1.0 ? 1.0 : vals[i]);
                argb[i] = heat ? RuleGraphModel.heatColor(v) : RuleGraphModel.grayColor(v);
            }
            return argb;
        } catch (Throwable t) {
            rustPreviewOk = false;   // 后续回退 Java lambda
            System.err.println("[MoreScript] Rust preview unavailable, fallback to Java: " + t);
            return null;
        }
    }

    private double clamp01(double v) {
        return v < 0.0 ? 0.0 : Math.min(v, 1.0);
    }

    /**
     * 字段语义预览(Blender): 归一化坐标域逐元素执行整图 —— 每像素以 ((x+0.5)/size, (y+0.5)/size, 0.5)
     * 为元素坐标(材质 Generated 语义), position 节点输出该坐标, 字段引用沿图逐元素求值, 目标节点输出 = 该像素值。
     * 整图网格一次重建, 全部字段节点共享(避免每节点重复逐元素求值)。
     */
    private int[] renderFieldPreview(RuleGraph graph, RuleNode n) {
        int size = RuleGraphModel.PREVIEW_SIZE;
        if (fieldGridDirty || fieldGrid == null) {
            double[] xs = new double[size];
            for (int i = 0; i < size; i++) xs[i] = (i + 0.5) / size;
            fieldGrid = RuleEvaluator.evaluateGrid(graph, size, xs, 0.5);   // 0.5 = Y(高度) 切片中点
            fieldGridDirty = false;
        }
        return fieldPreviewFrom(graph, n, fieldGrid);
    }

    /**
     * 从已有网格计算某节点的预览像素（**纯函数，无状态**）。
     *
     * <p>抽出静态版是为了让 AI 侧（可能不在渲染线程）也能生成与编辑器**完全相同**的预览图，
     * 而不必复制一份像素映射逻辑 —— 两份实现迟早会漂移，那样 AI 看到的就不是玩家看到的。
     *
     * @param graph    图
     * @param n        目标节点
     * @param grid     逐元素求值网格（{@code RuleEvaluator.evaluateGrid} 的输出）
     * @return 长度 size² 的 ARGB
     */
    static int[] fieldPreviewFrom(RuleGraph graph, RuleNode n, Map<Integer, RuleGraphModel.Value[]>[] grid) {
        int size = RuleGraphModel.PREVIEW_SIZE;
        int[] argb = new int[size * size];
        boolean heat = RuleGraphModel.boolProp(n, "heat", false);
        // 预览端口(Blender: 被连接的 VECTOR 输出或有颜色属性控件 → 彩色; 否则灰度)
        NodeTypeDef d = RuleGraphModel.defOf(n.type);
        if (d == null) return argb;
        int previewPort = Math.min(d.previewPortOf(n, graph.links), 3);
        // 与编辑器一致：被连接的 VECTOR 输出 **或** 该节点本身有颜色控件 → 彩色预览
        boolean colorPreview = portLinked(d, n, graph, previewPort) || d.hasColorWidget();
        for (int i = 0; i < size * size; i++) {
            RuleGraphModel.Value[] outs = grid[i] == null ? null : grid[i].get(n.id);
            if (outs != null && previewPort < outs.length && outs[previewPort].defined()) {
                Object data = outs[previewPort].data();
                if (data instanceof double[] vec && colorPreview) {
                    // 颜色输出被连接: RGB 分量直接映射(彩色, Blender 同款)
                    argb[i] = argbFromVecStatic(vec);
                } else {
                    double v = 0.5;
                    if (data instanceof Number num) v = clamp01s(num.doubleValue());
                    else if (data instanceof double[] vec) {
                        double s = 0;
                        for (double dd : vec) s += dd;
                        v = clamp01s(vec.length > 0 ? s / vec.length : 0.0);
                    } else if (data instanceof Boolean b) v = b ? 1.0 : 0.0;
                    argb[i] = heat ? RuleGraphModel.heatColor(v) : RuleGraphModel.grayColor(v);
                }
            } else {
                argb[i] = heat ? RuleGraphModel.heatColor(0.5f) : RuleGraphModel.grayColor(0.5f);
            }
        }
        return argb;
    }

    /** VECTOR → 彩色 ARGB（静态版，供 {@link #fieldPreviewFrom} 复用）。 */
    static int argbFromVecStatic(double[] vec) {
        int r = (int) (clamp01s(vec.length > 0 ? vec[0] : 0) * 255.0 + 0.5);
        int g = (int) (clamp01s(vec.length > 1 ? vec[1] : 0) * 255.0 + 0.5);
        int b = (int) (clamp01s(vec.length > 2 ? vec[2] : 0) * 255.0 + 0.5);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    /** 静态版 clamp01（静态方法不能调用实例方法；两处语义必须一致）。 */
    private static double clamp01s(double v) {
        return v < 0.0 ? 0.0 : Math.min(v, 1.0);
    }

    /** 节点是否有注册表预览函数（决定走"字段整图求值"还是"预览 lambda"）。 */
    public static boolean hasRegistryPreview(RuleNode n) {
        NodeTypeDef d = RuleGraphModel.defOf(n.type);
        return d != null && d.preview() != null;
    }

    /** 节点在当前图中是否属于"字段节点"（需要整图逐元素求值才能得到像素）。 */
    public static boolean isFieldNode(RuleGraph graph, RuleNode n) {
        try {
            RuleEvaluator.EvalResult r = RuleEvaluator.evaluate(graph);
            return r != null && r.fieldNodes() != null && r.fieldNodes().contains(n.id);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 生成某节点当前的预览像素（与编辑器同逻辑；供 AI 查看缩略图）。 */
    public static int[] captureArgb(RuleGraph graph, RuleNode n) {
        int size = RuleGraphModel.PREVIEW_SIZE;
        NodeTypeDef d = RuleGraphModel.defOf(n.type);
        if (d == null) return null;
        boolean field = isFieldNode(graph, n) || d.preview() == null;
        if (field) {
            double[] xs = new double[size];
            for (int i = 0; i < size; i++) xs[i] = (i + 0.5) / size;
            return fieldPreviewFrom(graph, n, RuleEvaluator.evaluateGrid(graph, size, xs, 0.5));   // 0.5 = Y 切片
        }
        // 非字段节点：优先用注册表预览函数（纯 CPU）。Rust 批量通道留给编辑器渲染路径，
        // 这里不调用 —— 避免在非渲染线程触碰 native 缓冲。
        try {
            double[] inputs = null;
            try {
                RuleEvaluator.EvalResult r = RuleEvaluator.evaluate(graph);
                if (r != null && r.nodeInputs() != null) inputs = r.nodeInputs().get(n.id);
            } catch (Throwable ignored) {}
            int[] argb = d.preview().preview(n, inputs);
            if (argb != null && argb.length == size * size) return argb;
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 预览端口是否"被连接的 VECTOR 输出"(彩色判定)。 */
    private static boolean portLinked(NodeTypeDef d, RuleNode n, RuleGraph graph, int portIdx) {
        if (graph == null || graph.links == null || portIdx >= d.outputs().size()) return false;
        if (d.outputs().get(portIdx).type() != RuleGraphModel.PortType.VECTOR) return false;
        for (RuleGraphModel.RuleLink l : graph.links) {
            if (l.fromNode == n.id && l.fromPort == portIdx) return true;
        }
        return false;
    }

    /** VECTOR 输出 → 彩色 ARGB(分量 clamp 后 8-bit, Blender 值当颜色渲染)。 */
    private int argbFromVec(double[] vec) {
        int r = (int) (clamp01(vec[0]) * 255.0 + 0.5);
        int g = (int) (clamp01(vec[1]) * 255.0 + 0.5);
        int b = (int) (clamp01(vec[2]) * 255.0 + 0.5);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    /** 检测 props 变化并重生成预览纹理(注册表 preview 函数或求值驱动渲染)。
     *  端口连接值(求值快照, 未连接 = NaN)优先, 预览函数自行回退属性默认。
     *  fn 为 null 的节点(颜色节点等)统一走字段路径渲染(求值驱动的彩色/灰度预览)。 */
    public void update(RuleNode n, RuleGraph graph, PreviewFn fn) {
        NodeTypeDef d = RuleGraphModel.defOf(n.type);
        // 延迟清理: 本帧已加入绘制列表的纹理不能立即 close(帧末提交会绑定已释放纹理)
        if (reload) {
            for (DynamicTexture t : textures.values()) t.close();
            textures.clear();
            hashes.clear();
            reload = false;
        }
        // 帧驱动: 有两类机制会让缩略图随时间变化，两类都要处理：
        //   ① 图里存在启用动画的 time 节点（activeTimes > 0）
        //   ② 图里存在关键帧通道（AnimationData 非空）—— 关键帧可直接动画**任意节点**，
        //      完全不需要 time 节点。初版只看 ①，导致"给 Perlin 的缩放打两个关键帧"
        //      这种最典型用法下缩略图完全不动（拖时间轴看不到任何变化）。
        // 两者都为零时走原有缓存路径，性能与改动前完全一致。
        int activeTimes = countActiveTimeNodes(graph);
        boolean frameDriven = activeTimes > 0
            || com.morescript.tools.nodegraph.anim.AnimationData.get().hasAnimations();

        int hash = previewHash(n, graph, frameDriven);
        Integer cur = hashes.get(n.id);
        if (cur != null && cur.intValue() == hash && textures.containsKey(n.id)) return;
        try {
            // 端口连接值快照(未连接端口 = NaN, 由预览函数回退默认); 全图求值结果缓存复用
            double[] inputs = null;
            try {
                if (evalCache == null) evalCache = RuleEvaluator.evaluate(graph);
                if (evalCache.nodeInputs() != null) inputs = evalCache.nodeInputs().get(n.id);
            } catch (Exception ignored) {}
            int[] argb;
            // 字段语义(Blender): **字段节点** → 整图逐元素求值渲染。
            //
            // 这里刻意**不再**把 `fn == null` 当作字段路径的条件：
            // 38 个节点类型里有 26 个没有注册表预览函数，旧判定让它们全部被迫跑 128² 整图网格，
            // 即使它们根本不含字段（例如 const→math→color_ramp 这类纯常量图，
            // 实测跑网格 39.5~59.2ms/75MB，而标量求值只要 0.003~0.006ms）。
            // 现在：非字段节点若没有注册表预览函数，直接用标量输出生成平色预览。
            boolean isFieldNode = evalCache != null && evalCache.fieldNodes().contains(n.id);
            if (isFieldNode) {
                argb = renderFieldPreview(graph, n);
            } else {
                if (fn != null) {
                    // Rust 批量通道优先(噪声节点), 失败/不支持回退 Java lambda
                    argb = tryRustPreview(n, d, inputs);
                    if (argb == null) argb = fn.preview(n, inputs);
                } else {
                    argb = null;
                }
                // 无注册表预览函数的非字段节点：输出是常量（不依赖元素坐标）→ 平色
                if (argb == null) argb = scalarFlatPreview(n, d, evalCache);
                if (argb == null) argb = renderFieldPreview(graph, n);   // 兜底：仍拿不到就回退网格
            }
            NativeImage img = new NativeImage(RuleGraphModel.PREVIEW_SIZE, RuleGraphModel.PREVIEW_SIZE, true);
            for (int i = 0; i < argb.length; i++) {
                img.setPixel(i % RuleGraphModel.PREVIEW_SIZE, i / RuleGraphModel.PREVIEW_SIZE, argb[i]);
            }
            DynamicTexture old = textures.remove(n.id);
            if (old != null) old.close();
            DynamicTexture tex = new DynamicTexture(() -> "morescript-preview", img);
            tex.upload();
            textures.put(n.id, tex);
            hashes.put(n.id, hash);
        } catch (Exception e) {
            System.err.println("[MoreScript] Node preview failed: " + e.getMessage());
        }
    }

    /**
     * 非字段节点的平色预览（**不跑网格**）。
     *
     * <p>依据：非字段节点的输出**不依赖元素坐标**（字段语义的定义），所以整张预览应当是同一个颜色。
     * 对常量图（const→math→color_ramp 等）而言这是精确结果，不是近似。
     *
     * <p>取值顺序与 {@code fieldPreviewFrom} 保持一致（同一 previewPort、同一 heat 判定），
     * 以保证与旧网格路径渲染出的颜色**一致**。
     *
     * @return 长度 PREVIEW_SIZE² 的 ARGB；拿不到输出时返回 null（由调用方回退网格）
     */
    private int[] scalarFlatPreview(RuleNode n, NodeTypeDef d, RuleEvaluator.EvalResult evalCache) {
        if (d == null || evalCache == null || evalCache.nodeOutputs() == null) return null;
        RuleGraphModel.Value[] outs = evalCache.nodeOutputs().get(n.id);
        if (outs == null || outs.length == 0) return null;

        int previewPort = Math.min(d.previewPortOf(n, null), outs.length - 1);
        if (previewPort < 0 || outs[previewPort] == null || !outs[previewPort].defined()) return null;
        Object data = outs[previewPort].data();
        // 字段引用不应当出现在这里（本方法只服务非字段节点）；保险起见返回 null 让调用方回退
        if (data instanceof RuleGraphModel.Field) return null;

        int[] argb = new int[RuleGraphModel.PREVIEW_SIZE * RuleGraphModel.PREVIEW_SIZE];
        boolean heat = RuleGraphModel.boolProp(n, "heat", false);
        if (data instanceof double[] vec && vec.length >= 3) {
            // 向量输出 = 颜色（与 fieldPreviewFrom 的彩色分支一致）
            int r = clamp255(vec[0]), g = clamp255(vec[1]), b = clamp255(vec[2]);
            int c = 0xFF000000 | (r << 16) | (g << 8) | b;
            java.util.Arrays.fill(argb, c);
        } else if (data instanceof Number num) {
            double v = num.doubleValue();
            v = v < 0.0 ? 0.0 : (v > 1.0 ? 1.0 : v);
            int c = heat ? RuleGraphModel.heatColor(v) : RuleGraphModel.grayColor(v);
            java.util.Arrays.fill(argb, c);
        } else {
            return null;
        }
        return argb;
    }

    /** 0..1 浮点 → 0..255（越界钳制）。 */
    private static int clamp255(double v) {
        int i = (int) Math.round(v * 255.0);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    /**
     * 预览纹理 ID（无纹理返回 -1）。
     *
     * <p><b>26.2 迁移修正</b>：原实现返回 {@code NativeImageBackedTexture.getGlId()}（int GL 纹理名）。
     * 26.2 的纹理后端改为 {@code GpuTexture}/{@code GpuTextureView}，不再有 int GL 名，
     * 当时的临时替代（{@code return 0}）是<b>错误的</b> —— 调用方 {@code NodeEditorWindow}
     * 判断的是 {@code glId >= 0}，返回 0 会让它拿一个假 ID 去 {@code ImDrawList.addImage}，
     * 结果画出未定义纹理（表现为节点缩略图变成噪声乱码）。
     *
     * <p>正确做法：把纹理的 {@code GpuTextureView} 交给 Axiom 的 ImGui 后端注册，
     * 取回它分配的 ID —— 这正是 {@code CustomImGuiRenderer.getTextureId(GpuTextureView)}
     * 的用途（后端内部维护 {@code viewToIndex}/{@code indexToView} 映射）。
     */
    public int glId(int nodeId) {
        DynamicTexture t = textures.get(nodeId);
        if (t == null) return -1;
        return (int) com.moulberry.axiom.editor.EditorUI.imguiRenderer.getTextureId(t.getTextureView());
    }

    /**
     * 预览哈希（决定缩略图何时重算）。
     *
     * <p><b>必须包含该节点的输入连线</b>（缺陷 D2）：
     * 旧实现只取 `n.props.hashCode()` —— 接线后 props 不变、哈希不变，
     * 缩略图不会重算。当前之所以还"能"刷新，是靠 `NodeEditorWindow` 在 `links.add` 前
     * 调 `pushUndo()`（连带 `invalidateAllPreviews`）的**副作用**兜住的；
     * 一旦有路径绕过 `pushUndo` 直接改 `graph.links`（例如 AI 侧改图后只依赖
     * `aiBridge.onGraphChanged`），就会出现"接了线缩略图不刷新"。
     *
     * <p><b>为什么用"排序后的摘要"而不是 `links.hashCode()`</b>：
     * 连线表是有序 List，编辑操作（删除后重建等）会改变**顺序**而不改变**语义**；
     * 直接哈希顺序会让缩略图在无关编辑后全量重建。排序后取摘要则只在"拓扑真的变了"时才变。
     */
    private int previewHash(RuleNode n, RuleGraph graph) {
        return previewHash(n, graph, false);
    }

    /**
     * 预览哈希（决定缩略图何时重算）。
     *
     * <p><b>两种"随时间变化"的机制都必须让缓存失效</b>，缺一不可：
     * <ol>
     *   <li>{@code animated && dependsOnTime(...)}：图里有启用动画的 {@code time} 节点时，
     *       缩略图必须随仿真步重建，否则动画不可见。用 {@link EvalContext#tick()}（步号）
     *       而不是渲染帧号：时间源以 20Hz 推进，按 60fps 帧号做键会一帧内变化两次却算出
     *       同样的像素 —— 白做两次 128² 求值。以步号为键正好把重建频率钉在 20Hz。</li>
     *   <li><b>该节点自身有键帧通道</b>（{@link #dependsOnAnimation}）：关键帧可以动画
     *       **任意节点**的属性，不需要经过 {@code time} 节点。初版只处理了第 1 种，
     *       于是"给 Perlin 的缩放打两个关键帧"这类最典型的用法**缩略图完全不动**。</li>
     * </ol>
     *
     * <p>普通图（无 time 节点、无关键帧）走 {@code animated = false} 且哈希不含帧号，
     * 行为与改动前**逐位一致**。
     */
    private int previewHash(RuleNode n, RuleGraph graph, boolean animated) {
        int h = 31 + n.id * 31 + n.props.hashCode();
        if (animated) {
            // 用帧 + 子帧的量化整数（而非 double）：拖动播放头时缩略图会随帧重算，
            // 且同一逻辑帧的浮点抖动不会引起无意义重建。
            if (dependsOnTime(n, graph) || dependsOnAnimation(n)) {
                h = h * 31 + EvalContext.frameKey();
            }
        }
        if (graph == null) return h;
        int sum = 0, count = 0;
        for (RuleGraphModel.RuleLink l : graph.links) {
            if (l.toNode != n.id) continue;
            sum += (l.fromNode * 31 + l.fromPort) * 7 + l.toPort;
            count++;
        }
        return h * 31 + sum * 31 + count;
    }

    /**
     * 该节点自身是否有键帧通道（任意属性）。
     *
     * <p>与 {@link #dependsOnTime} 不同：这里**不需要向上游搜索** ——
     * 关键帧直接覆写本节点的属性（见 {@code RuleGraphModel.animProp}），
     * 所以只看自己。O(1) 查询，每帧每节点调用一次也不会有压力。
     */
    private static boolean dependsOnAnimation(RuleNode n) {
        return com.morescript.tools.nodegraph.anim.AnimationData.get().hasAnyChannel(n.id);
    }

    /** 上游依赖搜索的最大深度（防止畸形图导致的长链遍历）。 */
    private static final int TIME_DEPTH_LIMIT = 64;

    /**
     * 该节点是否（沿入边向上游、深度受限地）依赖某个启用动画的 {@code time} 节点。
     *
     * <p>用深度上限而不是完整拓扑排序：这里每帧每节点都要调一次，
     * 且真实图深度只有个位数 —— 有界搜索既够用又不会退化成 O(N²)。
     */
    private static boolean dependsOnTime(RuleNode n, RuleGraph graph) {
        if (graph == null) return false;
        java.util.Set<Integer> visited = new java.util.HashSet<>();
        java.util.ArrayDeque<RuleGraphModel.RuleNode> stack = new java.util.ArrayDeque<>();
        stack.push(n);
        visited.add(n.id);
        int depth = 0;
        while (!stack.isEmpty() && depth++ < TIME_DEPTH_LIMIT) {
            RuleGraphModel.RuleNode cur = stack.pop();
            if ("time".equals(cur.type) && RuleGraphModel.boolProp(cur, "animate", true)) return true;
            for (RuleGraphModel.RuleLink l : graph.links) {
                if (l.toNode != cur.id) continue;
                if (!visited.add(l.fromNode)) continue;
                RuleGraphModel.RuleNode up = findNode(graph, l.fromNode);
                if (up != null) stack.push(up);
            }
        }
        return false;
    }

    private static RuleGraphModel.RuleNode findNode(RuleGraph graph, int id) {
        for (RuleGraphModel.RuleNode n : graph.nodes) {
            if (n.id == id) return n;
        }
        return null;
    }

    /**
     * 图中「启用动画的 time 节点」数量。**每次 update 只算一次**（由调用方传入公共图，避免逐节点重复扫描）。
     * 返回 0 表示整图无动画，预览走原有缓存路径（性能与改动前一致）。
     */
    private static int countActiveTimeNodes(RuleGraph graph) {
        if (graph == null) return 0;
        int count = 0;
        for (RuleGraphModel.RuleNode n : graph.nodes) {
            if ("time".equals(n.type) && RuleGraphModel.boolProp(n, "animate", true)) count++;
        }
        return count;
    }

    /** 释放节点预览纹理(节点删除/编辑器关闭)。 */
    public void releaseNodePreview(int nodeId) {
        DynamicTexture t = textures.remove(nodeId);
        if (t != null) t.close();
        hashes.remove(nodeId);
    }

    /** 释放全部预览纹理(延迟到下一帧绘制前, 避免帧内 use-after-free)。 */
    public void releaseAllPreviews() {
        reload = true;
    }

    /**
     * 预览失效(图内容/属性变化后调用): 清空哈希使全部预览按需重建。
     * 保留已有纹理 —— 重建帧期间旧图继续显示, 完成后替换, 避免全局释放导致的闪烁。
     */
    public void invalidateAllPreviews() {
        hashes.clear();
    }

    /** 立即释放全部预览纹理(窗口关闭/无绘制场景)。 */
    public void releaseAllPreviewsNow() {
        for (DynamicTexture t : textures.values()) t.close();
        textures.clear();
        hashes.clear();
        reload = false;
        fieldGrid = null;
        fieldGridDirty = true;
    }

    /** 求值缓存失效(图内容/属性变化后调用, 预览端口驱动值需重算)。 */
    public void invalidateEvalCache() {
        evalCache = null;
        fieldGridDirty = true;
    }
}
