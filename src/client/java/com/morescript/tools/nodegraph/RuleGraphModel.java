/*
 * SPDX-FileCopyrightText: 2023 Blender Authors
 * SPDX-License-Identifier: GPL-2.0-or-later
 *
 * 算法与数值移植自 Blender(数学公式/枚举常量不受版权保护);
 * 实现为独立 Java 编写,2026 MoreScript 修改。GPL-2.0-or-later 允许按 GPL-3.0 使用。
 */
package com.morescript.tools.nodegraph;

import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 规则图数据模型(纯 Java, 无 Minecraft/ImGui 依赖 —— 供编辑器与求值器共用, 可独立测试)。
 *
 * 节点注册表: 每个节点类型(NodeTypeDef)自描述全部行为 —— 端口、内嵌属性控件(WidgetSpec)、
 * 求值函数(EvalFn)、预览函数(PreviewFn)、输出端口类型函数(OutputTypeFn)。
 * 新增节点类型只需在 NODE_TYPES 添加一条定义, 编辑器/求值器/控件渲染全部通用化。
 */
public final class RuleGraphModel {

    public enum PortType { BOOL, NODE_DATA, DIRECTION, TRANSFORM, PART, NUMBER, VECTOR }

    /** 端口定义: nameKey 为 i18n 键(UI 层 I18n.get 显示), 不直接存显示文本。 */
    public record PortDef(String nameKey, PortType type) {}

    // ==================================================================
    // 求值值对象(供 EvalFn 与求值器共享)
    // ==================================================================

    public record Value(boolean defined, PortType type, Object data, String reason) {
        public static Value ok(PortType t, Object d) { return new Value(true, t, d, null); }
        public static Value fail(String reason) { return new Value(true, PortType.BOOL, false, reason); }
        public static Value undef() { return new Value(false, null, null, null); }
    }

    /**
     * 字段(Blender GField 简化版): 惰性逐元素求值的值。
     * 常量值不入字段(单值快路径); 字段 = 图节点某输出的引用,
     * 消费端(预览/体素)在元素域逐元素执行整图时重新计算该输出。
     */
    public static final class Field {
        public final int nodeId;
        public final int outputIdx;
        public Field(int nodeId, int outputIdx) { this.nodeId = nodeId; this.outputIdx = outputIdx; }
    }

    // ==================================================================
    // 节点行为描述(注册表核心)
    // ==================================================================

    /**
     * 求值函数: 输入为该节点端口输入值数组(未连接 = undef),
     * 返回按输出端口顺序的值数组(每输出端口一个; 单输出节点返回 1 元素数组)。
     */
    @FunctionalInterface
    public interface EvalFn { Value[] eval(RuleNode n, Value[] ins); }

    /** 预览函数: 输入为端口连接值快照(未连接端口 = NaN, 预览内自行回退默认), 返回 PREVIEW_SIZE² ARGB 像素。 */
    @FunctionalInterface
    public interface PreviewFn { int[] preview(RuleNode n, double[] inputs); }

    /** 输出端口类型函数(端口类型随属性动态变化时提供, 如常量节点)。 */
    @FunctionalInterface
    public interface OutputTypeFn { PortType outputType(RuleNode n, int outputIdx); }

    /** 端口可用性函数(端口随属性动态显隐, 如噪声节点按维度/类型显隐 Vector/W/Offset/Gain)。
     *  null = 全部端口可用。 */
    @FunctionalInterface
    public interface PortAvailableFn { boolean available(RuleNode n, boolean output, int idx); }

    /** 内嵌属性控件种类。
     *  TEXT: 单行文本(表达式等)。props 存 String；不做数值投影，读侧用 strProp。 */
    public enum WidgetKind { INT, FLOAT, FLOAT_SLIDER, BOOL, COMBO, COLOR, RAMP, CURVE, TEXT }

    /**
     * 内嵌属性控件描述(通用渲染器驱动)。
     * portIdx >= 0: 对应输入端口已连接(有值传入)时控件自动隐藏。
     * visibleProp != null: props[visibleProp] 等于 visibleValue 时才显示(常量值控件按类型切换)。
     * aggMode: 绑定输入端口的多连线聚合策略(Blender 语义, 默认 "sum"):
     *   "sum"=求和(数值相加/矢量逐分量) "avg"=平均 "first"=取首个连接值。
     *
     * <p>{@code textDefault}: 仅 {@link WidgetKind#TEXT} 用（数值控件为 null）。
     * 文本控件的最大长度复用 {@code max} 字段（见 {@link #textMaxLength()}）。
     */
    public record WidgetSpec(int row, WidgetKind kind, String propKey, String labelKey,
                             float min, float max, float defaultVal, String format,
                             String[] comboValues, String[] comboLabelKeys,
                             int portIdx, String visibleProp, Object visibleValue,
                             String aggMode, String textDefault) {

        /**
         * 与加 TEXT 之前**完全同签名**的 14 参构造器。
         *
         * <p>保留它是为了不改动既有 40 个节点条目的任何一行 —— 它们全部走这个重载，
         * {@code textDefault} 自动为 null。这样"加一个字段"不会变成"改 40 处调用点"。
         */
        public WidgetSpec(int row, WidgetKind kind, String propKey, String labelKey,
                          float min, float max, float defaultVal, String format,
                          String[] comboValues, String[] comboLabelKeys,
                          int portIdx, String visibleProp, Object visibleValue,
                          String aggMode) {
            this(row, kind, propKey, labelKey, min, max, defaultVal, format,
                comboValues, comboLabelKeys, portIdx, visibleProp, visibleValue, aggMode, null);
        }

        /**
         * TEXT 文本控件：默认文本 + 最大长度。
         *
         * @param maxLength 上限（存在 {@code max} 字段）
         */
        public WidgetSpec(int row, String propKey, String labelKey, String defaultText, int maxLength) {
            this(row, WidgetKind.TEXT, propKey, labelKey, 0f, (float) maxLength, 0f, null,
                null, null, -1, null, null, "sum", defaultText);
        }        /** TEXT 控件的默认文本（非 TEXT 为 null）。 */
        public String textDefault() {
            return textDefault;
        }

        /** TEXT 控件的最大字符数（非 TEXT 无意义）。 */
        public int textMaxLength() {
            return (int) max;
        }

        public WidgetSpec(int row, WidgetKind kind, String propKey, String labelKey, float defaultVal) {
            this(row, kind, propKey, labelKey, 0f, 0f, defaultVal, null, null, null, -1, null, null, "sum");
        }
        public WidgetSpec(int row, WidgetKind kind, String propKey, float defaultVal) {
            this(row, kind, propKey, null, 0f, 0f, defaultVal, null, null, null, -1, null, null, "sum");
        }
        public WidgetSpec(int row, WidgetKind kind, String propKey, float min, float max, float defaultVal, String format) {
            this(row, kind, propKey, null, min, max, defaultVal, format, null, null, -1, null, null, "sum");
        }
        public WidgetSpec(int row, WidgetKind kind, String propKey, String labelKey,
                          float min, float max, float defaultVal, String format) {
            this(row, kind, propKey, labelKey, min, max, defaultVal, format, null, null, -1, null, null, "sum");
        }
        public WidgetSpec(int row, WidgetKind kind, String propKey, String[] comboValues, String[] comboLabelKeys) {
            this(row, kind, propKey, null, 0f, 0f, 0f, null, comboValues, comboLabelKeys, -1, null, null, "sum");
        }
        /**
         * 带默认值的选项型控件（INT / COMBO）。
         *
         * <p>与上面 5 参重载只差一个 defaultVal —— 选项型控件的"默认值"语义由值列表决定
         * （INT 是索引、COMBO 需匹配 comboValues），所以这里仅作记录、不额外参与求值。
         */
        public WidgetSpec(int row, WidgetKind kind, String propKey, String[] comboValues,
                          String[] comboLabelKeys, float defaultVal) {
            this(row, kind, propKey, null, 0f, 0f, defaultVal, null, comboValues, comboLabelKeys, -1, null, null, "sum");
        }
        /** COLOR 控件构造: 默认色 RGB 存 defaultVal/min/max(复用字段, 语义见 COLOR 渲染)。 */
        public WidgetSpec(int row, String propKey, float r, float g, float b) {
            this(row, WidgetKind.COLOR, propKey, null, g, b, r, null, null, null, -1, null, null, "sum");
        }
        /** COLOR 控件默认色(r/g/b 从 defaultVal/min/max 读取)。 */
        public float[] colorDefault() {
            return new float[]{ defaultVal, min, max };
        }
        public WidgetSpec withPort(int p) {
            return new WidgetSpec(row, kind, propKey, labelKey, min, max, defaultVal, format, comboValues, comboLabelKeys, p, visibleProp, visibleValue, aggMode, textDefault);
        }
        public WidgetSpec withVisible(String prop, Object val) {
            return new WidgetSpec(row, kind, propKey, labelKey, min, max, defaultVal, format, comboValues, comboLabelKeys, portIdx, prop, val, aggMode, textDefault);
        }
        public WidgetSpec withAgg(String agg) {
            return new WidgetSpec(row, kind, propKey, labelKey, min, max, defaultVal, format, comboValues, comboLabelKeys, portIdx, visibleProp, visibleValue, agg, textDefault);
        }
    }

    /** 节点类型定义(注册表条目): 端口 + 控件 + 求值 + 预览 + 输出类型 + 端口可用性 + 预览端口。titleKey/categoryKey 为 i18n 键。 */
    public record NodeTypeDef(String id, String titleKey, String categoryKey, int color,
                              List<PortDef> inputs, List<PortDef> outputs,
                              List<WidgetSpec> widgets,
                              EvalFn eval, PreviewFn preview, OutputTypeFn outputType,
                              PortAvailableFn available, int previewPort) {
        /** 无行为构造(未知占位等)。 */
        public NodeTypeDef(String id, String titleKey, String categoryKey, int color,
                           List<PortDef> inputs, List<PortDef> outputs) {
            this(id, titleKey, categoryKey, color, inputs, outputs, List.of(), null, null, null, null, -1);
        }
        /** 兼容构造(无端口可用性函数)。 */
        public NodeTypeDef(String id, String titleKey, String categoryKey, int color,
                           List<PortDef> inputs, List<PortDef> outputs,
                           List<WidgetSpec> widgets,
                           EvalFn eval, PreviewFn preview, OutputTypeFn outputType) {
            this(id, titleKey, categoryKey, color, inputs, outputs, widgets, eval, preview, outputType, null, -1);
        }
        /** 兼容构造(无端口可用性函数, 指定预览端口)。 */
        public NodeTypeDef(String id, String titleKey, String categoryKey, int color,
                           List<PortDef> inputs, List<PortDef> outputs,
                           List<WidgetSpec> widgets,
                           EvalFn eval, PreviewFn preview, OutputTypeFn outputType,
                           int previewPort) {
            this(id, titleKey, categoryKey, color, inputs, outputs, widgets, eval, preview, outputType, null, previewPort);
        }
        /** 兼容构造(含端口可用性函数, 预览端口默认 -1=自动)。 */
        public NodeTypeDef(String id, String titleKey, String categoryKey, int color,
                           List<PortDef> inputs, List<PortDef> outputs,
                           List<WidgetSpec> widgets,
                           EvalFn eval, PreviewFn preview, OutputTypeFn outputType,
                           PortAvailableFn available) {
            this(id, titleKey, categoryKey, color, inputs, outputs, widgets, eval, preview, outputType, available, -1);
        }
        /** 端口区行数。 */
        public int portRows() { return Math.max(inputs.size(), outputs.size()); }
        /** 控件最大行(无控件返回 -1)。 */
        public int maxWidgetRow() {
            int m = -1;
            for (WidgetSpec w : widgets) m = Math.max(m, w.row());
            return m;
        }
        /** 端口是否可用(available == null 时全部可用)。 */
        public boolean portAvailable(RuleNode n, boolean output, int idx) {
            return available == null || available.available(n, output, idx);
        }

        /** 是否有可用输出端口(可预览判定: 颜色节点等无注册表预览函数也显示预览)。 */
        public boolean previewable(RuleNode n) {
            for (int p = 0; p < outputs.size(); p++) {
                if (portAvailable(n, true, p)) return true;
            }
            return false;
        }
        /**
         * 预览端口(Blender get_main_socket + 连接/颜色属性感知语义): 手动指定(previewPort >= 0)优先;
         * 自动 = 第一个**被连接**的 VECTOR(颜色)输出(彩色) → 有 COLOR 颜色属性控件时第一个 VECTOR 输出(彩色,
         * 值来自属性, 默认黑白灰) → 第一个可用 NUMBER(灰度) → 回退第一个可用输出。
         */
        public int previewPortOf(RuleNode n) {
            return previewPortOf(n, null);
        }

        /** 带连线表的预览端口选择(links 为 null 时无连接感知)。 */
        public int previewPortOf(RuleNode n, List<RuleLink> links) {
            if (previewPort >= 0) return previewPort;
            for (int p = 0; p < outputs.size(); p++) {
                if (!portAvailable(n, true, p)) continue;
                if (outputs.get(p).type() != PortType.VECTOR) continue;
                if (linkedFrom(links, n.id, p)) return p;   // 被连接的 VECTOR 输出 → 彩色
            }
            if (hasColorWidget()) {
                for (int p = 0; p < outputs.size(); p++) {
                    if (!portAvailable(n, true, p)) continue;
                    if (outputs.get(p).type() == PortType.VECTOR) return p;   // 颜色属性 → 彩色
                }
            }
            for (int p = 0; p < outputs.size(); p++) {
                if (!portAvailable(n, true, p)) continue;
                if (outputs.get(p).type() != PortType.NUMBER) continue;
                return p;                                    // 灰度(Fac 等)
            }
            for (int p = 0; p < outputs.size(); p++) {
                if (portAvailable(n, true, p)) return p;
            }
            return 0;
        }

        /** 是否含颜色属性控件(COLOR 色块 / RAMP 色带 —— 有颜色设置能力的节点默认彩色预览)。 */
        public boolean hasColorWidget() {
            for (WidgetSpec w : widgets) {
                if (w.kind() == WidgetKind.COLOR || w.kind() == WidgetKind.RAMP) return true;
            }
            return false;
        }

        /** 输出端口是否被下游连接(links 为 null 时 false)。 */
        private static boolean linkedFrom(List<RuleLink> links, int nodeId, int portIdx) {
            if (links == null) return false;
            for (RuleLink l : links) {
                if (l.fromNode == nodeId && l.fromPort == portIdx) return true;
            }
            return false;
        }
    }

    public static class RuleNode {
        public int id;
        public String type;
        public float x, y;
        public Map<String, Object> props = new java.util.HashMap<>();
        public RuleNode() {}
        public RuleNode(int id, String type) { this.id = id; this.type = type; }
    }

    public static class RuleLink {
        public int id;
        public int fromNode, fromPort, toNode, toPort;
        public RuleLink() {}
        public RuleLink(int id, int fromNode, int fromPort, int toNode, int toPort) {
            this.id = id; this.fromNode = fromNode; this.fromPort = fromPort;
            this.toNode = toNode; this.toPort = toPort;
        }
    }

    public static class RuleGraph {
        public String name = "rule";
        /** schema 版本(未来格式演化迁移用; 旧文件无此字段反序列化为 0 = v1)。 */
        public int version = 1;
        public List<RuleNode> nodes = new ArrayList<>();
        public List<RuleLink> links = new ArrayList<>();

        /**
         * 关键帧动画数据（{@code nodeId → propKey → 通道}）。
         *
         * <p>随图一起存进同一个 JSON：关键帧是**图的一部分**（"第 48 帧这个参数是多少"
         * 只在特定图的语境下有意义），拆成 sidecar 文件会出现"图被改名/删除后动画成孤儿"。
         *
         * <p>旧文件无此字段 → Gson 反序列化为 {@code null}。
         * 读取方**必须容忍 null**（见 {@code NodeEditorWindow.installGraph} 的调用点）。
         */
        public java.util.Map<Integer, java.util.Map<String, com.morescript.tools.nodegraph.anim.AnimationChannel>>
            anim;
    }

    /** 节点预览贴片边长(正方形; 预览函数生成 PREVIEW_SIZE² 像素, 显示尺寸由编辑器单独控制)。 */
    public static final int PREVIEW_SIZE = 128;

    // ==================================================================
    // 节点库定义 —— 注册表驱动, 新增节点类型只需在此添加一条 NodeTypeDef
    // ==================================================================

    private static final int CAT_DATA = 0xFF16A34A;   // 数据: 绿

    // ==================================================================
    // 流场节点（flow_field_noise）的定标常量
    //
    // ★ 分工（三次试错后定下来的）：
    //     · FLOW_TEX_FREQ / FLOW_TEX_STEP —— **固定**，保证 LIC 的比例永远健康
    //       （步长落在 1~4 纹素内、核跨度是纹理尺寸的合理比例），
    //       这两个一旦随 scale 变，就会分别退化成"灰"和"白噪声"。
    //     · FLOW_PHASE_SCALE —— 作为**噪声相位的基准**，实际使用时除以 scale：
    //       `licFreq = FLOW_PHASE_SCALE / scale`，于是「缩放」这个参数真正生效
    //       （scale 大 → 流线粗大；scale 小 → 流线细密），而 LIC 比例不受影响。
    //
    // 三次踩的坑（根因都是量纲不一致，已由离线探针逐一定位）：
    //   ① step 随 scale 线性变化 → scale 小时流线几乎不动 → 整图灰
    //   ② 坐标用世界坐标（乘了 scale）而 texFreq=512/scale
    //      → step·texFreq ≫ 1，核内采样落在不相邻纹素 → 白噪声
    //   ③ 修 ①② 时把 scale 完全剔除 → 参数成死参数（用户报"缩放不起作用"）
    // ==================================================================

    /** Rust 批量通道的 kind（须与 node_preview.rs 的 PREVIEW_FLOW_FIELD 一致）。 */
    private static final int FLOW_PREVIEW_KIND = 12;

    /**
     * 流场 LIC 的**纹理映射倍率**（归一化 uv → 纹素）。
     * 512 的 1/8：整个 uv 域 [0,1) 映射到纹理的 1/8。
     */
    private static final double FLOW_TEX_FREQ = 512.0 / 8.0;

    /** 流场 LIC 的**噪声相位尺度**（uv 域上每单位走多少个噪声周期）。 */
    private static final double FLOW_PHASE_SCALE = 4.0;

    /**
     * 流场 LIC 的**纹理步长**（每步走多少纹素）。
     *
     * <p>LIC 效果取决于 {@code step·texFreq}（纹理空间步长）与核跨度
     * {@code 2K·step·texFreq} 相对纹理尺寸的比例。
     * &lt;1 纹素时采样点落在同一纹素 → 退化成常数（灰）；
     * 太大则跨过多个独立噪声特征 → 退化成噪声。
     * 2.0 纹素/步、K=96 时核跨 384（纹理 512 的 75%），是出漩涡流线的最佳区间。
     */
    private static final double FLOW_TEX_STEP = 2.0;

    // ==================================================================
    private static final int CAT_OUTPUT = 0xFF0EA5E9;   // 输出: 青蓝
    private static final int CAT_OPERATIONS = 0xFFF59E0B;   // 运算: 琥珀
    /** 仿真: 紫。单元格算子(有状态、逐格副作用)与纯函数节点在语义上不同类, 用颜色区分。 */
    private static final int CAT_SIMULATION = 0xFFA855F7;

    /** 节点库定义(注册表): 常量 + 坐标输入 + 合并矢量 + 分离矢量 + 噪声系列。 */
    public static final List<NodeTypeDef> NODE_TYPES = List.of(
        // 坐标输入(Blender Position): 输出矢量字段 = 元素域坐标(预览像素/未来体素格点), 可接入噪声 Vector 实现逐元素叠加
        new NodeTypeDef("position", "graph_editor.node.position", "graph_editor.category.data", CAT_DATA,
            List.of(),
            List.of(new PortDef("graph_editor.port.vector", PortType.VECTOR)),
            List.of(),
            (n, ins) -> new Value[]{ Value.ok(PortType.VECTOR, new Field(n.id, 0)) },
            null, null, null),

        // 常量: 类型参数化(浮点/整数/布尔), 输出端口类型随 props.type
        new NodeTypeDef("const_value", "graph_editor.node.const_value", "graph_editor.category.data", CAT_DATA,
            List.of(),
            List.of(new PortDef("graph_editor.port.value", PortType.NUMBER)),
            List.of(
                new WidgetSpec(0, WidgetKind.COMBO, "type",
                    new String[]{ "float", "int", "bool" },
                    new String[]{ "graph_editor.const_type_float", "graph_editor.const_type_int", "graph_editor.const_type_bool" }),
                new WidgetSpec(1, WidgetKind.INT, "int_val", "graph_editor.const_value", 0f).withVisible("type", "int"),
                new WidgetSpec(1, WidgetKind.BOOL, "bool_val", "graph_editor.const_value", 0f).withVisible("type", "bool"),
                new WidgetSpec(1, WidgetKind.FLOAT, "float_val", "graph_editor.const_value", 0f).withVisible("type", "float")
            ),
            (n, ins) -> {
                String t = strProp(n, "type", "float");
                return new Value[]{ switch (t) {
                    case "int" -> Value.ok(PortType.NUMBER, (double) intProp(n, "int_val", 0));
                    case "bool" -> Value.ok(PortType.BOOL, boolProp(n, "bool_val", false));
                    default -> Value.ok(PortType.NUMBER, floatProp(n, "float_val", 0.0));
                } };
            },
            null,
            (n, idx) -> "bool".equals(strProp(n, "type", "float")) ? PortType.BOOL : PortType.NUMBER),

        // 时间输入(场景时间轴): 输出**当前帧**的派生量。全部输出与元素坐标无关(常量),
        // 因此本节点**不是字段节点** —— 标量路径与元素路径得到同一个值, 预览可走平色路径。
        // 求值在 RuleEvaluator.timeValues() 里特判(与 position 节点同构), 不走 eval lambda。
        //   period_val 的单位是**帧**(不是秒): "每 24 帧循环一次" 是动画师的直觉, 且与 fps 解耦。
        //   输出顺序必须与 TimeSignals.Values 及 RuleEvaluator.timeValues() 一致。
        new NodeTypeDef("time", "graph_editor.node.time", "graph_editor.category.operations", CAT_OPERATIONS,
            List.of(),
            List.of(
                new PortDef("graph_editor.port.time_fac", PortType.NUMBER),      // 0 循环相位 [0,1)
                new PortDef("graph_editor.port.time_sin", PortType.NUMBER),      // 1 正弦 0.5+0.5sin
                new PortDef("graph_editor.port.time_cos", PortType.NUMBER),      // 2 余弦 0.5+0.5cos
                new PortDef("graph_editor.port.time_saw", PortType.NUMBER),      // 3 锯齿(=循环相位)
                new PortDef("graph_editor.port.time_tri", PortType.NUMBER),      // 4 三角波
                new PortDef("graph_editor.port.time_tick", PortType.NUMBER),     // 5 周期计数(离散, 做"每N帧跳变")
                new PortDef("graph_editor.port.time_frame", PortType.NUMBER),    // 6 当前浮点帧
                new PortDef("graph_editor.port.time_seconds", PortType.NUMBER)), // 7 当前秒数(帧/fps)
            List.of(
                // animate(动画开关): 只控制**预览**是否随帧刷新。关闭时预览冻结在当前帧,
                //   便于对静态结果做对照/截图。求值路径始终使用时间轴真实帧 —— 否则「预览不动但落笔是动的」
                //   会变成新的语义陷阱(节点图两端不一致)。
                new WidgetSpec(0, WidgetKind.BOOL, "animate", "graph_editor.time_animate", 1f),
                new WidgetSpec(1, WidgetKind.FLOAT_SLIDER, "period_val", "graph_editor.port.time_period",
                    1f, 240f, 24f, "%.0f"),
                new WidgetSpec(2, WidgetKind.FLOAT_SLIDER, "phase_val", "graph_editor.time_phase",
                    0f, 1f, 0f, "%.2f")),
            // 防御性: 求值器会特判 time 节点(见 RuleEvaluator.timeValues)，本 lambda 正常不会被调用。
            // 但仍然实现且**与求值器共用 TimeSignals 同一份计算** —— 若将来有人新增求值入口却漏了特判，
            // 这里会给出正确结果而不是静默出错。animate 不参与(只控制预览刷新)。
            (n, ins) -> {
                TimeSignals.Values v = TimeSignals.computeNow(
                    floatProp(n, "period_val", TimeSignals.DEFAULT_PERIOD),
                    floatProp(n, "phase_val", 0.0));
                return new Value[]{
                    Value.ok(PortType.NUMBER, v.fac()),
                    Value.ok(PortType.NUMBER, v.sin()),
                    Value.ok(PortType.NUMBER, v.cos()),
                    Value.ok(PortType.NUMBER, v.saw()),
                    Value.ok(PortType.NUMBER, v.tri()),
                    Value.ok(PortType.NUMBER, v.tick()),
                    Value.ok(PortType.NUMBER, v.frame()),
                    Value.ok(PortType.NUMBER, v.seconds()),
                };
            },
            null, null, null),

        // 合并矢量: X/Y/Z 三个数值打包为 VECTOR(未连接默认 0)
        new NodeTypeDef("combine_vector", "graph_editor.node.combine_vector", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.x", PortType.NUMBER),
                new PortDef("graph_editor.port.y", PortType.NUMBER),
                new PortDef("graph_editor.port.z", PortType.NUMBER)),
            List.of(new PortDef("graph_editor.port.vector", PortType.VECTOR)),
            List.of(),
            (n, ins) -> new Value[]{ Value.ok(PortType.VECTOR, new double[]{
                numInput(ins, 0, 0.0), numInput(ins, 1, 0.0), numInput(ins, 2, 0.0) }) },
            null,
            null),

        // 分离矢量: VECTOR 拆解为 X/Y/Z 三个数值(未连接 → 0,0,0 容错)
        new NodeTypeDef("split_vector", "graph_editor.node.split_vector", "graph_editor.category.data", CAT_DATA,
            List.of(new PortDef("graph_editor.port.vector", PortType.VECTOR)),
            List.of(
                new PortDef("graph_editor.port.x", PortType.NUMBER),
                new PortDef("graph_editor.port.y", PortType.NUMBER),
                new PortDef("graph_editor.port.z", PortType.NUMBER)),
            List.of(),
            (n, ins) -> {
                double[] v = vecInput(ins, 0);
                return new Value[]{
                    Value.ok(PortType.NUMBER, v != null ? v[0] : 0.0),
                    Value.ok(PortType.NUMBER, v != null ? v[1] : 0.0),
                    Value.ok(PortType.NUMBER, v != null ? v[2] : 0.0)
                };
            },
            null,
            null),

        // 噪声节点(Blender Noise Texture 移植): 坐标×Scale → 分形(5 类型 × 1-4 维) → Fac + Color
        // 端口可用性: 维度驱动(Vector: 维度≥2; W: 维度1或4), 类型驱动(Offset: hybrid/ridged/hetero; Gain: hybrid/ridged)
        new NodeTypeDef("perlin_noise", "graph_editor.node.perlin_noise", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.vector", PortType.VECTOR),        // 0 Vector
                new PortDef("graph_editor.port.w", PortType.NUMBER),             // 1 W
                new PortDef("graph_editor.port.scale", PortType.NUMBER),         // 2 Scale
                new PortDef("graph_editor.port.detail", PortType.NUMBER),        // 3 Detail
                new PortDef("graph_editor.port.roughness", PortType.NUMBER),     // 4 Roughness
                new PortDef("graph_editor.port.lacunarity", PortType.NUMBER),    // 5 Lacunarity
                new PortDef("graph_editor.port.offset", PortType.NUMBER),        // 6 Offset
                new PortDef("graph_editor.port.gain", PortType.NUMBER),          // 7 Gain
                new PortDef("graph_editor.port.distortion", PortType.NUMBER)),   // 8 Distortion
            List.of(
                new PortDef("graph_editor.port.fac", PortType.NUMBER),           // 0 Fac
                new PortDef("graph_editor.port.color", PortType.VECTOR)),        // 1 Color
            List.of(
                // 端口默认值控件(与对应端口同行对齐, 端口 label 已标明行内容 → 省略控件 label;
                // 端口已连接或端口不可用时自动隐藏)
                new WidgetSpec(1, WidgetKind.FLOAT, "w_val", 0f).withPort(1),
                new WidgetSpec(2, WidgetKind.FLOAT_SLIDER, "scale_val", -5f, 5f, 5f, "%.2f").withPort(2),
                new WidgetSpec(3, WidgetKind.FLOAT_SLIDER, "detail_val", 0f, 15f, 2f, "%.1f").withPort(3),
                new WidgetSpec(4, WidgetKind.FLOAT_SLIDER, "roughness_val", 0f, 1f, 0.5f, "%.2f").withPort(4),
                new WidgetSpec(5, WidgetKind.FLOAT_SLIDER, "lacunarity_val", 0f, 10f, 2f, "%.2f").withPort(5),
                new WidgetSpec(6, WidgetKind.FLOAT_SLIDER, "offset_val", -2f, 2f, 0f, "%.2f").withPort(6),
                new WidgetSpec(7, WidgetKind.FLOAT_SLIDER, "gain_val", 0f, 2f, 1f, "%.2f").withPort(7),
                new WidgetSpec(8, WidgetKind.FLOAT_SLIDER, "distortion_val", 0f, 5f, 0f, "%.2f").withPort(8),
                // 属性控件(端口区下方, 无端口对齐 → 保留 label; COMBO 首位 = 默认值, 与 eval/预览默认一致)
                new WidgetSpec(9, WidgetKind.COMBO, "dimensions",
                    new String[]{ "3", "1", "2", "4" },
                    new String[]{ "graph_editor.noise_dim.3d", "graph_editor.noise_dim.1d",
                        "graph_editor.noise_dim.2d", "graph_editor.noise_dim.4d" }),
                new WidgetSpec(10, WidgetKind.COMBO, "type",
                    new String[]{ "fbm", "multifractal", "hybrid", "ridged", "hetero" },
                    new String[]{ "graph_editor.noise_type.fbm", "graph_editor.noise_type.multifractal",
                        "graph_editor.noise_type.hybrid", "graph_editor.noise_type.ridged",
                        "graph_editor.noise_type.hetero" }),
                new WidgetSpec(11, WidgetKind.BOOL, "normalize", "graph_editor.noise_normalize", 1f)
                    .withVisible("type", "fbm"),
                new WidgetSpec(12, WidgetKind.BOOL, "heat", "graph_editor.heat", 0f)
            ),
            (n, ins) -> {
                String type = strProp(n, "type", "fbm");
                int dim = dimOf(n);
                boolean normalize = boolProp(n, "normalize", true);
                double[] vec = vecInput(ins, 0);
                double w = numInput(ins, 1, floatProp(n, "w_val", 0.0));
                double scale = numInput(ins, 2, floatProp(n, "scale_val", 5.0));
                double detail = numInput(ins, 3, floatProp(n, "detail_val", 2.0));
                double roughness = numInput(ins, 4, floatProp(n, "roughness_val", 0.5));
                double lacunarity = numInput(ins, 5, floatProp(n, "lacunarity_val", 2.0));
                double offset = numInput(ins, 6, floatProp(n, "offset_val", 0.0));
                double gain = numInput(ins, 7, floatProp(n, "gain_val", 1.0));
                double distortion = numInput(ins, 8, floatProp(n, "distortion_val", 0.0));
                double[] p = noiseCoord(dim, vec, w);
                for (int i = 0; i < dim; i++) p[i] *= scale;
                double fac = NoiseFunc.perlinFractalDistorted(p, dim, detail, roughness, lacunarity,
                    offset, gain, distortion, type, normalize, 0L);
                double[] color = NoiseFunc.perlinFloat3FractalDistorted(p, dim, detail, roughness, lacunarity,
                    offset, gain, distortion, type, normalize, 0L);
                return new Value[]{
                    Value.ok(PortType.NUMBER, fac),
                    Value.ok(PortType.VECTOR, color)
                };
            },
            // 预览: 固定 Z=0.5 切片(归一化坐标域 [0,1), 材质 Generated 语义), 热力/灰度着色, 按当前类型/参数联动;
            // 快照槽位: [0..2]=矢量, [3]=W, [4]=Scale, [5]=Detail, [6]=Roughness, [7]=Lacunarity, [8]=Offset, [9]=Gain, [10]=Distortion
            (n, inputs) -> {
                String type = strProp(n, "type", "fbm");
                boolean normalize = boolProp(n, "normalize", true);
                double scale = snap(inputs, 4, floatProp(n, "scale_val", 5.0));
                double detail = snap(inputs, 5, floatProp(n, "detail_val", 2.0));
                double roughness = snap(inputs, 6, floatProp(n, "roughness_val", 0.5));
                double lacunarity = snap(inputs, 7, floatProp(n, "lacunarity_val", 2.0));
                double offset = snap(inputs, 8, floatProp(n, "offset_val", 0.0));
                double gain = snap(inputs, 9, floatProp(n, "gain_val", 1.0));
                double distortion = snap(inputs, 10, floatProp(n, "distortion_val", 0.0));
                boolean heat = boolProp(n, "heat", false);
                final double z = 0.5;
                // Vector 端口连接值(快照 [0..2])作为预览坐标偏移(Blender: 偏移随坐标一起乘 Scale; 未连接 = 0)
                double vx = snap(inputs, 0, 0.0);
                double vy = snap(inputs, 1, 0.0);
                double vz = snap(inputs, 2, 0.0);
                int[] px = new int[PREVIEW_SIZE * PREVIEW_SIZE];
                int i = 0;
                for (int py = 0; py < PREVIEW_SIZE; py++) {
                    for (int pxx = 0; pxx < PREVIEW_SIZE; pxx++) {
                        double v = NoiseFunc.perlinFractalDistorted(
                            new double[]{ ((pxx + 0.5) / (double) PREVIEW_SIZE + vx) * scale,
                                          ((py + 0.5) / (double) PREVIEW_SIZE + vy) * scale,
                                          (z + vz) * scale },
                            3, detail, roughness, lacunarity, offset, gain, distortion, type, normalize, 0L);
                        px[i++] = heat ? heatColor(v) : grayColor(v);
                    }
                }
                return px;
            },
            null,
            (n, output, idx) -> {
                if (output) return true;   // Fac/Color 恒可用
                if (idx == 0) return dimOf(n) >= 2;                          // Vector
                if (idx == 1) return dimOf(n) == 1 || dimOf(n) == 4;         // W
                if (idx == 6) {                                             // Offset
                    String t = strProp(n, "type", "fbm");
                    return "hybrid".equals(t) || "ridged".equals(t) || "hetero".equals(t);
                }
                if (idx == 7) {                                             // Gain
                    String t = strProp(n, "type", "fbm");
                    return "hybrid".equals(t) || "ridged".equals(t);
                }
                return true;
            }),

        // 白噪声(Blender White Noise): 坐标哈希 → 逐格随机 Value/Color; 无频率参数
        new NodeTypeDef("white_noise", "graph_editor.node.white_noise", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.vector", PortType.VECTOR),        // 0 Vector
                new PortDef("graph_editor.port.w", PortType.NUMBER)),            // 1 W
            List.of(
                new PortDef("graph_editor.port.value", PortType.NUMBER),         // 0 Value
                new PortDef("graph_editor.port.color", PortType.VECTOR)),        // 1 Color
            List.of(
                new WidgetSpec(1, WidgetKind.FLOAT, "w_val", 0f).withPort(1),
                // 无端口属性控件紧跟端口区(行 2/3), 避免中间大段空白
                new WidgetSpec(2, WidgetKind.COMBO, "dimensions",
                    new String[]{ "3", "1", "2", "4" },
                    new String[]{ "graph_editor.noise_dim.3d", "graph_editor.noise_dim.1d",
                        "graph_editor.noise_dim.2d", "graph_editor.noise_dim.4d" }),
                new WidgetSpec(3, WidgetKind.BOOL, "heat", "graph_editor.heat", 0f)
            ),
            (n, ins) -> {
                int dim = dimOf(n);
                double[] vec = vecInput(ins, 0);
                double w = numInput(ins, 1, floatProp(n, "w_val", 0.0));
                double[] p = noiseCoord(dim, vec, w);
                return new Value[]{
                    Value.ok(PortType.NUMBER, NoiseFunc.whiteNoise(p, dim, 0L)),
                    Value.ok(PortType.VECTOR, NoiseFunc.whiteNoiseColor(p, dim, 0L))
                };
            },
            // 预览: 固定 Z=0.5 切片白噪点(归一化坐标域 [0,1), Blender 材质语义: 无 Scale 参数); 快照槽位: [0..2]=矢量(坐标偏移), [3]=W
            (n, inputs) -> {
                boolean heat = boolProp(n, "heat", false);
                final double z = 0.5;
                double vx = snap(inputs, 0, 0.0);
                double vy = snap(inputs, 1, 0.0);
                double vz = snap(inputs, 2, 0.0);
                int[] px = new int[PREVIEW_SIZE * PREVIEW_SIZE];
                int i = 0;
                for (int py = 0; py < PREVIEW_SIZE; py++) {
                    for (int pxx = 0; pxx < PREVIEW_SIZE; pxx++) {
                        double v = NoiseFunc.whiteNoise(new double[]{ (pxx + 0.5) / (double) PREVIEW_SIZE + vx,
                            (py + 0.5) / (double) PREVIEW_SIZE + vy, z + vz }, 3, 0L);
                        px[i++] = heat ? heatColor(v) : grayColor(v);
                    }
                }
                return px;
            },
            null,
            (n, output, idx) -> {
                if (output) return true;
                if (idx == 0) return dimOf(n) >= 2;                          // Vector
                return dimOf(n) == 1 || dimOf(n) == 4;                       // W
            }),

        // Voronoi 细胞噪声(Blender Voronoi Texture): 5 feature × 4 metric × 1-4D + 分形
        new NodeTypeDef("voronoi_noise", "graph_editor.node.voronoi_noise", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.vector", PortType.VECTOR),        // 0 Vector
                new PortDef("graph_editor.port.w", PortType.NUMBER),             // 1 W
                new PortDef("graph_editor.port.scale", PortType.NUMBER),         // 2 Scale
                new PortDef("graph_editor.port.detail", PortType.NUMBER),        // 3 Detail
                new PortDef("graph_editor.port.roughness", PortType.NUMBER),     // 4 Roughness
                new PortDef("graph_editor.port.lacunarity", PortType.NUMBER),    // 5 Lacunarity
                new PortDef("graph_editor.port.smoothness", PortType.NUMBER),    // 6 Smoothness
                new PortDef("graph_editor.port.exponent", PortType.NUMBER),      // 7 Exponent
                new PortDef("graph_editor.port.randomness", PortType.NUMBER)),   // 8 Randomness
            List.of(
                new PortDef("graph_editor.port.distance", PortType.NUMBER),      // 0 Distance
                new PortDef("graph_editor.port.color", PortType.VECTOR),         // 1 Color
                new PortDef("graph_editor.port.position", PortType.VECTOR),      // 2 Position
                new PortDef("graph_editor.port.radius", PortType.NUMBER)),       // 3 Radius
            List.of(
                // 端口默认值控件(与端口同行对齐, 连接/端口不可用时隐藏)
                new WidgetSpec(2, WidgetKind.FLOAT_SLIDER, "scale_val", -5f, 5f, 5f, "%.2f").withPort(2),
                new WidgetSpec(3, WidgetKind.FLOAT_SLIDER, "detail_val", 0f, 15f, 2f, "%.1f").withPort(3),
                new WidgetSpec(4, WidgetKind.FLOAT_SLIDER, "roughness_val", 0f, 1f, 0.5f, "%.2f").withPort(4),
                new WidgetSpec(5, WidgetKind.FLOAT_SLIDER, "lacunarity_val", 0f, 10f, 2f, "%.2f").withPort(5),
                new WidgetSpec(6, WidgetKind.FLOAT_SLIDER, "smoothness_val", 0f, 2f, 1f, "%.2f").withPort(6),
                new WidgetSpec(7, WidgetKind.FLOAT_SLIDER, "exponent_val", 0f, 10f, 0.5f, "%.2f").withPort(7),
                new WidgetSpec(8, WidgetKind.FLOAT_SLIDER, "randomness_val", 0f, 1f, 1f, "%.2f").withPort(8),
                // 属性控件(端口区下方)
                new WidgetSpec(9, WidgetKind.COMBO, "feature",
                    new String[]{ "f1", "f2", "smooth_f1", "distance_to_edge", "n_sphere_radius" },
                    new String[]{ "graph_editor.voronoi_feature.f1", "graph_editor.voronoi_feature.f2",
                        "graph_editor.voronoi_feature.smooth_f1", "graph_editor.voronoi_feature.distance_to_edge",
                        "graph_editor.voronoi_feature.n_sphere_radius" }),
                new WidgetSpec(10, WidgetKind.COMBO, "metric",
                    new String[]{ "euclidean", "manhattan", "chebychev", "minkowski" },
                    new String[]{ "graph_editor.voronoi_metric.euclidean", "graph_editor.voronoi_metric.manhattan",
                        "graph_editor.voronoi_metric.chebychev", "graph_editor.voronoi_metric.minkowski" }),
                new WidgetSpec(11, WidgetKind.COMBO, "dimensions",
                    new String[]{ "3", "1", "2", "4" },
                    new String[]{ "graph_editor.noise_dim.3d", "graph_editor.noise_dim.1d",
                        "graph_editor.noise_dim.2d", "graph_editor.noise_dim.4d" }),
                new WidgetSpec(12, WidgetKind.BOOL, "normalize", "graph_editor.noise_normalize", 0f),
                new WidgetSpec(13, WidgetKind.BOOL, "heat", "graph_editor.heat", 0f)
            ),
            (n, ins) -> {
                int dim = dimOf(n);
                int feature = voronoiFeature(n);
                int metric = voronoiMetric(n);
                boolean normalize = boolProp(n, "normalize", false);
                double[] vec = vecInput(ins, 0);
                double w = numInput(ins, 1, floatProp(n, "w_val", 0.0));
                double scale = numInput(ins, 2, floatProp(n, "scale_val", 5.0));
                double detail = numInput(ins, 3, floatProp(n, "detail_val", 2.0));
                double roughness = numInput(ins, 4, floatProp(n, "roughness_val", 0.5));
                double lacunarity = numInput(ins, 5, floatProp(n, "lacunarity_val", 2.0));
                double smoothnessIn = numInput(ins, 6, floatProp(n, "smoothness_val", 1.0));
                double exponent = numInput(ins, 7, floatProp(n, "exponent_val", 0.5));
                double randomness = clamp01(numInput(ins, 8, floatProp(n, "randomness_val", 1.0)));
                double smoothness = feature == NoiseFunc.VORONOI_FEATURE_SMOOTH_F1
                    ? clamp(0.0, Math.min(Math.max(smoothnessIn / 2.0, 0.0), 0.5)) : 0.0;
                double[] p = noiseCoord(dim, vec, w);
                for (int i = 0; i < dim; i++) p[i] *= scale;
                Value[] out = new Value[4];
                if (feature == NoiseFunc.VORONOI_FEATURE_DISTANCE_TO_EDGE) {
                    double d = NoiseFunc.fractalVoronoiDistanceToEdge(metric, p, detail, roughness,
                        lacunarity, randomness, exponent, 0.5 + 0.5 * randomness, normalize, 0L);
                    out[0] = Value.ok(PortType.NUMBER, d);
                } else if (feature == NoiseFunc.VORONOI_FEATURE_N_SPHERE_RADIUS) {
                    out[3] = Value.ok(PortType.NUMBER,
                        NoiseFunc.voronoiNSphereRadius(metric, p, randomness, exponent, 0L));
                } else {
                    double maxDist = NoiseFunc.voronoiMaxDistance(metric, dim, randomness,
                        feature == NoiseFunc.VORONOI_FEATURE_F2, exponent);
                    NoiseFunc.VoronoiOutput vo = NoiseFunc.fractalVoronoi(feature, metric, p, detail,
                        roughness, lacunarity, smoothness, randomness, exponent, maxDist, normalize, 0L);
                    out[0] = Value.ok(PortType.NUMBER, vo.distance);
                    out[1] = Value.ok(PortType.VECTOR, vo.color.clone());
                    if (dim >= 2) {
                        // 位置除 scale 恢复原坐标(scale=0 时输出 0, Blender 同款保护)
                        double[] pos = scale != 0.0 ? new double[]{ vo.position[0] / scale,
                            vo.position[1] / scale, vo.position[2] / scale } : new double[]{ 0, 0, 0 };
                        out[2] = Value.ok(PortType.VECTOR, pos);
                    }
                }
                for (int i = 0; i < 4; i++) if (out[i] == null) out[i] = Value.undef();
                return out;
            },
            // 预览: 固定 Y=64 切片, Distance/Radius/Edge 按 feature 输出(热力/灰度);
            // 快照槽位: [0..2]=矢量, [3]=W, [4]=Scale, [5]=Detail, [6]=Roughness, [7]=Lacunarity,
            //           [8]=Smoothness, [9]=Exponent, [10]=Randomness
            (n, inputs) -> {
                int feature = voronoiFeature(n);
                int metric = voronoiMetric(n);
                boolean normalize = boolProp(n, "normalize", false);
                double scale = snap(inputs, 4, floatProp(n, "scale_val", 5.0));
                double detail = snap(inputs, 5, floatProp(n, "detail_val", 2.0));
                double roughness = snap(inputs, 6, floatProp(n, "roughness_val", 0.5));
                double lacunarity = snap(inputs, 7, floatProp(n, "lacunarity_val", 2.0));
                double smoothnessIn = snap(inputs, 8, floatProp(n, "smoothness_val", 1.0));
                double exponent = snap(inputs, 9, floatProp(n, "exponent_val", 0.5));
                double randomness = clamp01(snap(inputs, 10, floatProp(n, "randomness_val", 1.0)));
                double smoothness = feature == NoiseFunc.VORONOI_FEATURE_SMOOTH_F1
                    ? clamp(0.0, Math.min(Math.max(smoothnessIn / 2.0, 0.0), 0.5)) : 0.0;
                boolean heat = boolProp(n, "heat", false);
                final double z = 0.5;
                // Vector 端口连接值(快照 [0..2])作为预览坐标偏移(Blender: 偏移随坐标一起乘 Scale; 未连接 = 0)
                double vx = snap(inputs, 0, 0.0);
                double vy = snap(inputs, 1, 0.0);
                double vz = snap(inputs, 2, 0.0);
                int[] px = new int[PREVIEW_SIZE * PREVIEW_SIZE];
                int i = 0;
                for (int py = 0; py < PREVIEW_SIZE; py++) {
                    for (int pxx = 0; pxx < PREVIEW_SIZE; pxx++) {
                        double v;
                        double[] p = new double[]{ ((pxx + 0.5) / (double) PREVIEW_SIZE + vx) * scale,
                                                   ((py + 0.5) / (double) PREVIEW_SIZE + vy) * scale,
                                                   (z + vz) * scale };
                        if (feature == NoiseFunc.VORONOI_FEATURE_DISTANCE_TO_EDGE) {
                            v = NoiseFunc.fractalVoronoiDistanceToEdge(metric, p, detail, roughness,
                                lacunarity, randomness, exponent, 0.5 + 0.5 * randomness, normalize, 0L);
                        } else if (feature == NoiseFunc.VORONOI_FEATURE_N_SPHERE_RADIUS) {
                            v = NoiseFunc.voronoiNSphereRadius(metric, p, randomness, exponent, 0L);
                        } else {
                            double maxDist = NoiseFunc.voronoiMaxDistance(metric, 3, randomness,
                                feature == NoiseFunc.VORONOI_FEATURE_F2, exponent);
                            v = NoiseFunc.fractalVoronoi(feature, metric, p, detail, roughness,
                                lacunarity, smoothness, randomness, exponent, maxDist, normalize, 0L).distance;
                        }
                        px[i++] = heat ? heatColor(clamp01(v)) : grayColor(clamp01(v));
                    }
                }
                return px;
            },
            null,
            (n, output, idx) -> {
                int feature = voronoiFeature(n);
                int dim = dimOf(n);
                if (!output) {
                    if (idx == 0) return dim >= 2;                                  // Vector
                    if (idx == 1) return dim == 1 || dim == 4;                      // W
                    if (idx == 3 || idx == 4 || idx == 5) {
                        return feature != NoiseFunc.VORONOI_FEATURE_N_SPHERE_RADIUS; // Detail/Roughness/Lacunarity
                    }
                    if (idx == 6) return feature == NoiseFunc.VORONOI_FEATURE_SMOOTH_F1; // Smoothness
                    if (idx == 7) {                                                  // Exponent
                        return voronoiMetric(n) == NoiseFunc.VORONOI_METRIC_MINKOWSKI && dim != 1
                            && feature != NoiseFunc.VORONOI_FEATURE_DISTANCE_TO_EDGE
                            && feature != NoiseFunc.VORONOI_FEATURE_N_SPHERE_RADIUS;
                    }
                    return true;                                                     // Scale/Randomness
                }
                if (idx == 0) return feature != NoiseFunc.VORONOI_FEATURE_N_SPHERE_RADIUS;      // Distance
                if (idx == 1) return feature != NoiseFunc.VORONOI_FEATURE_DISTANCE_TO_EDGE
                    && feature != NoiseFunc.VORONOI_FEATURE_N_SPHERE_RADIUS;                    // Color
                if (idx == 2) return feature != NoiseFunc.VORONOI_FEATURE_DISTANCE_TO_EDGE
                    && feature != NoiseFunc.VORONOI_FEATURE_N_SPHERE_RADIUS && dim != 1;         // Position
                return feature == NoiseFunc.VORONOI_FEATURE_N_SPHERE_RADIUS;                    // Radius
            }),

        // Gabor 噪声(Blender 4.2+ Gabor Texture): 2D/3D × 8 脉冲各向异性 Gabor 核, Value/Phase/Intensity 三输出;
        // 端口可用性: 类型驱动(Orientation2D: 2D 角度; Orientation3D: 3D 方向向量, 索引稳定仅切换可用性)
        new NodeTypeDef("gabor_noise", "graph_editor.node.gabor_noise", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.vector", PortType.VECTOR),        // 0 Vector
                new PortDef("graph_editor.port.scale", PortType.NUMBER),         // 1 Scale
                new PortDef("graph_editor.port.frequency", PortType.NUMBER),     // 2 Frequency
                new PortDef("graph_editor.port.anisotropy", PortType.NUMBER),    // 3 Anisotropy
                new PortDef("graph_editor.port.orientation_2d", PortType.NUMBER),// 4 Orientation 2D(角度)
                new PortDef("graph_editor.port.orientation_3d", PortType.VECTOR)),// 5 Orientation 3D(方向)
            List.of(
                new PortDef("graph_editor.port.value", PortType.NUMBER),         // 0 Value
                new PortDef("graph_editor.port.phase", PortType.NUMBER),         // 1 Phase
                new PortDef("graph_editor.port.intensity", PortType.NUMBER)),    // 2 Intensity
            List.of(
                new WidgetSpec(1, WidgetKind.FLOAT_SLIDER, "scale_val", -5f, 5f, 5f, "%.2f").withPort(1),
                new WidgetSpec(2, WidgetKind.FLOAT_SLIDER, "frequency_val", 0f, 10f, 2f, "%.2f").withPort(2),
                new WidgetSpec(3, WidgetKind.FLOAT_SLIDER, "anisotropy_val", 0f, 1f, 1f, "%.2f").withPort(3),
                new WidgetSpec(4, WidgetKind.FLOAT, "orientation2d_val", 0.785398f).withPort(4),  // π/4
                new WidgetSpec(5, WidgetKind.COMBO, "type",
                    new String[]{ "2D", "3D" },
                    new String[]{ "graph_editor.gabor_type_2d", "graph_editor.gabor_type_3d" }),
                new WidgetSpec(6, WidgetKind.BOOL, "heat", "graph_editor.heat", 0f)
            ),
            (n, ins) -> {
                double scale = numInput(ins, 1, floatProp(n, "scale_val", 5.0));
                double freq = numInput(ins, 2, floatProp(n, "frequency_val", 2.0));
                double aniso = clamp01(numInput(ins, 3, floatProp(n, "anisotropy_val", 1.0)));
                double[] vec = vecInput(ins, 0);
                double[] p = vec != null ? vec : new double[]{ 0, 0, 0 };
                double[] r;
                if ("3D".equals(strProp(n, "type", "2D"))) {
                    double[] ori = vecInput(ins, 5);
                    if (ori == null) ori = new double[]{ Math.sqrt(0.5), Math.sqrt(0.5), 0.0 };
                    r = NoiseFunc.gabor3D(p, scale, freq, aniso, ori);
                } else {
                    double ang = numInput(ins, 4, floatProp(n, "orientation2d_val", Math.PI / 4.0));
                    r = NoiseFunc.gabor2D(new double[]{ p[0], p[1] }, scale, freq, aniso, ang);
                }
                return new Value[]{
                    Value.ok(PortType.NUMBER, r[0]),
                    Value.ok(PortType.NUMBER, r[1]),
                    Value.ok(PortType.NUMBER, r[2])
                };
            },
            // 预览: Value 输出灰度/热力, 归一化坐标域 × Scale; 快照槽位:
            // [0..2]=矢量, [3]=Scale, [4]=Frequency, [5]=Anisotropy, [6]=Orientation2D, [7..9]=Orientation3D
            (n, inputs) -> {
                boolean heat = boolProp(n, "heat", false);
                double scale = snap(inputs, 3, floatProp(n, "scale_val", 5.0));
                double freq = snap(inputs, 4, floatProp(n, "frequency_val", 2.0));
                double aniso = clamp01(snap(inputs, 5, floatProp(n, "anisotropy_val", 1.0)));
                double vx = snap(inputs, 0, 0.0);
                double vy = snap(inputs, 1, 0.0);
                double vz = snap(inputs, 2, 0.0);
                final double z = 0.5;
                double ang = snap(inputs, 6, floatProp(n, "orientation2d_val", Math.PI / 4.0));
                double ox = snap(inputs, 7, Double.NaN), oy = snap(inputs, 8, Double.NaN), oz = snap(inputs, 9, Double.NaN);
                boolean is3d = "3D".equals(strProp(n, "type", "2D"));
                int[] px = new int[PREVIEW_SIZE * PREVIEW_SIZE];
                int i = 0;
                for (int py = 0; py < PREVIEW_SIZE; py++) {
                    for (int pxx = 0; pxx < PREVIEW_SIZE; pxx++) {
                        double v;
                        if (is3d) {
                            double[] ori = Double.isNaN(ox)
                                ? new double[]{ Math.sqrt(0.5), Math.sqrt(0.5), 0.0 }
                                : new double[]{ ox, oy, oz };
                            v = NoiseFunc.gabor3D(new double[]{ ((pxx + 0.5) / (double) PREVIEW_SIZE + vx) * scale,
                                    ((py + 0.5) / (double) PREVIEW_SIZE + vy) * scale, (z + vz) * scale },
                                scale, freq, aniso, ori)[0];
                        } else {
                            v = NoiseFunc.gabor2D(new double[]{ ((pxx + 0.5) / (double) PREVIEW_SIZE + vx) * scale,
                                    ((py + 0.5) / (double) PREVIEW_SIZE + vy) * scale },
                                scale, freq, aniso, ang)[0];
                        }
                        px[i++] = heat ? heatColor(clamp01(v)) : grayColor(clamp01(v));
                    }
                }
                return px;
            },
            null,
            (n, output, idx) -> {
                if (output) return true;   // Value/Phase/Intensity 恒可用
                if (idx == 4) return !"3D".equals(strProp(n, "type", "2D"));   // Orientation 2D
                if (idx == 5) return "3D".equals(strProp(n, "type", "2D"));    // Orientation 3D
                return true;
            }),

        // Wave 波形(Blender Wave Texture): bands/rings × sin/saw/tri × 方向, perlin_fbm 失真
        new NodeTypeDef("wave", "graph_editor.node.wave", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.vector", PortType.VECTOR),        // 0 Vector
                new PortDef("graph_editor.port.scale", PortType.NUMBER),         // 1 Scale
                new PortDef("graph_editor.port.distortion", PortType.NUMBER),    // 2 Distortion
                new PortDef("graph_editor.port.detail", PortType.NUMBER),        // 3 Detail
                new PortDef("graph_editor.port.detail_scale", PortType.NUMBER),  // 4 Detail Scale
                new PortDef("graph_editor.port.detail_roughness", PortType.NUMBER), // 5 Detail Roughness
                new PortDef("graph_editor.port.phase_offset", PortType.NUMBER)), // 6 Phase Offset
            List.of(
                new PortDef("graph_editor.port.color", PortType.VECTOR),         // 0 Color
                new PortDef("graph_editor.port.fac", PortType.NUMBER)),          // 1 Fac
            List.of(
                new WidgetSpec(1, WidgetKind.FLOAT_SLIDER, "scale_val", -5f, 5f, 5f, "%.2f").withPort(1),
                new WidgetSpec(2, WidgetKind.FLOAT_SLIDER, "distortion_val", -5f, 5f, 0f, "%.2f").withPort(2),
                new WidgetSpec(3, WidgetKind.FLOAT_SLIDER, "detail_val", 0f, 15f, 2f, "%.1f").withPort(3),
                new WidgetSpec(4, WidgetKind.FLOAT_SLIDER, "dscale_val", -5f, 5f, 1f, "%.2f").withPort(4),
                new WidgetSpec(5, WidgetKind.FLOAT_SLIDER, "drough_val", 0f, 1f, 0.5f, "%.2f").withPort(5),
                new WidgetSpec(6, WidgetKind.FLOAT_SLIDER, "phase_val", -5f, 5f, 0f, "%.2f").withPort(6),
                new WidgetSpec(7, WidgetKind.COMBO, "type",
                    new String[]{ "bands", "rings" },
                    new String[]{ "graph_editor.wave_type_bands", "graph_editor.wave_type_rings" }),
                new WidgetSpec(8, WidgetKind.COMBO, "profile",
                    new String[]{ "sin", "saw", "tri" },
                    new String[]{ "graph_editor.wave_profile_sin", "graph_editor.wave_profile_saw",
                        "graph_editor.wave_profile_tri" }),
                new WidgetSpec(9, WidgetKind.COMBO, "bands_dir",
                    new String[]{ "x", "y", "z", "diagonal" },
                    new String[]{ "graph_editor.wave_dir_x", "graph_editor.wave_dir_y",
                        "graph_editor.wave_dir_z", "graph_editor.wave_dir_diagonal" })
                    .withVisible("type", "bands"),
                new WidgetSpec(10, WidgetKind.COMBO, "rings_dir",
                    new String[]{ "x", "y", "z", "spherical" },
                    new String[]{ "graph_editor.wave_dir_x", "graph_editor.wave_dir_y",
                        "graph_editor.wave_dir_z", "graph_editor.wave_dir_spherical" })
                    .withVisible("type", "rings"),
                new WidgetSpec(11, WidgetKind.BOOL, "heat", "graph_editor.heat", 0f)
            ),
            (n, ins) -> {
                double scale = numInput(ins, 1, floatProp(n, "scale_val", 5.0));
                double dist = numInput(ins, 2, floatProp(n, "distortion_val", 0.0));
                double detail = numInput(ins, 3, floatProp(n, "detail_val", 2.0));
                double dscale = numInput(ins, 4, floatProp(n, "dscale_val", 1.0));
                double drough = numInput(ins, 5, floatProp(n, "drough_val", 0.5));
                double phase = numInput(ins, 6, floatProp(n, "phase_val", 0.0));
                int type = "rings".equals(strProp(n, "type", "bands"))
                    ? NoiseFunc.WAVE_RINGS : NoiseFunc.WAVE_BANDS;
                String dirS = type == NoiseFunc.WAVE_RINGS
                    ? strProp(n, "rings_dir", "x") : strProp(n, "bands_dir", "x");
                int dir = "y".equals(dirS) ? NoiseFunc.WAVE_DIR_Y
                    : "z".equals(dirS) ? NoiseFunc.WAVE_DIR_Z
                    : "diagonal".equals(dirS) || "spherical".equals(dirS) ? NoiseFunc.WAVE_DIR_DIAGONAL
                    : NoiseFunc.WAVE_DIR_X;
                String prof = strProp(n, "profile", "sin");
                int profile = "saw".equals(prof) ? NoiseFunc.WAVE_PROFILE_SAW
                    : "tri".equals(prof) ? NoiseFunc.WAVE_PROFILE_TRI : NoiseFunc.WAVE_PROFILE_SIN;
                double[] vec = vecInput(ins, 0);
                double[] p = vec != null ? vec : new double[]{ 0, 0, 0 };
                double fac = NoiseFunc.waveFac(p, scale, dist, detail, dscale, drough, phase, type, dir, profile);
                return new Value[]{
                    Value.ok(PortType.VECTOR, new double[]{ fac, fac, fac }),
                    Value.ok(PortType.NUMBER, fac)
                };
            },
            // 预览: Fac 灰度/热力, 归一化坐标域(内部乘 Scale); 快照槽位:
            // [0..2]=矢量, [3]=Scale, [4]=Distortion, [5]=Detail, [6]=DetailScale, [7]=DetailRoughness, [8]=PhaseOffset
            (n, inputs) -> {
                boolean heat = boolProp(n, "heat", false);
                double scale = snap(inputs, 3, floatProp(n, "scale_val", 5.0));
                double dist = snap(inputs, 4, floatProp(n, "distortion_val", 0.0));
                double detail = snap(inputs, 5, floatProp(n, "detail_val", 2.0));
                double dscale = snap(inputs, 6, floatProp(n, "dscale_val", 1.0));
                double drough = snap(inputs, 7, floatProp(n, "drough_val", 0.5));
                double phase = snap(inputs, 8, floatProp(n, "phase_val", 0.0));
                double vx = snap(inputs, 0, 0.0);
                double vy = snap(inputs, 1, 0.0);
                double vz = snap(inputs, 2, 0.0);
                int type = "rings".equals(strProp(n, "type", "bands"))
                    ? NoiseFunc.WAVE_RINGS : NoiseFunc.WAVE_BANDS;
                String dirS = type == NoiseFunc.WAVE_RINGS
                    ? strProp(n, "rings_dir", "x") : strProp(n, "bands_dir", "x");
                int dir = "y".equals(dirS) ? NoiseFunc.WAVE_DIR_Y
                    : "z".equals(dirS) ? NoiseFunc.WAVE_DIR_Z
                    : "diagonal".equals(dirS) || "spherical".equals(dirS) ? NoiseFunc.WAVE_DIR_DIAGONAL
                    : NoiseFunc.WAVE_DIR_X;
                String prof = strProp(n, "profile", "sin");
                int profile = "saw".equals(prof) ? NoiseFunc.WAVE_PROFILE_SAW
                    : "tri".equals(prof) ? NoiseFunc.WAVE_PROFILE_TRI : NoiseFunc.WAVE_PROFILE_SIN;
                final double z = 0.5;
                int[] px = new int[PREVIEW_SIZE * PREVIEW_SIZE];
                int i = 0;
                for (int py = 0; py < PREVIEW_SIZE; py++) {
                    for (int pxx = 0; pxx < PREVIEW_SIZE; pxx++) {
                        double v = NoiseFunc.waveFac(new double[]{ (pxx + 0.5) / (double) PREVIEW_SIZE + vx,
                                (py + 0.5) / (double) PREVIEW_SIZE + vy, z + vz },
                            scale, dist, detail, dscale, drough, phase, type, dir, profile);
                        px[i++] = heat ? heatColor(clamp01(v)) : grayColor(clamp01(v));
                    }
                }
                return px;
            },
            null, null, -1),

        // Checker 棋盘格(Blender Checker Texture): (v·Scale+1e-6)·0.999999 → 奇偶格 Fac/Color;
        // Color1/Color2 为 VECTOR 颜色端口(未连接默认 0.8/0.2 灰)
        new NodeTypeDef("checker", "graph_editor.node.checker", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.vector", PortType.VECTOR),        // 0 Vector
                new PortDef("graph_editor.port.color1", PortType.VECTOR),        // 1 Color1
                new PortDef("graph_editor.port.color2", PortType.VECTOR),        // 2 Color2
                new PortDef("graph_editor.port.scale", PortType.NUMBER)),        // 3 Scale
            List.of(
                new PortDef("graph_editor.port.color", PortType.VECTOR),         // 0 Color
                new PortDef("graph_editor.port.fac", PortType.NUMBER)),          // 1 Fac
            List.of(
                new WidgetSpec(1, "color1", 0.8f, 0.8f, 0.8f).withPort(1),
                new WidgetSpec(2, "color2", 0.2f, 0.2f, 0.2f).withPort(2),
                new WidgetSpec(3, WidgetKind.FLOAT_SLIDER, "scale_val", -5f, 5f, 5f, "%.2f").withPort(3),
                new WidgetSpec(4, WidgetKind.BOOL, "heat", "graph_editor.heat", 0f)
            ),
            (n, ins) -> {
                double scale = numInput(ins, 3, floatProp(n, "scale_val", 5.0));
                double[] vec = vecInput(ins, 0);
                double[] p = vec != null ? vec : new double[]{ 0, 0, 0 };
                double fac = NoiseFunc.checkerFac(p, scale);
                double[] c1 = vecInput(ins, 1);
                double[] c2 = vecInput(ins, 2);
                double[] col = fac > 0.5
                    ? (c1 != null ? c1 : colorProp(n, "color1", new double[]{ 0.8, 0.8, 0.8 }))
                    : (c2 != null ? c2 : colorProp(n, "color2", new double[]{ 0.2, 0.2, 0.2 }));
                return new Value[]{
                    Value.ok(PortType.VECTOR, col),
                    Value.ok(PortType.NUMBER, fac)
                };
            },
            // 预览: Fac 灰度/热力, 归一化坐标域(内部乘 Scale); 快照槽位:
            // [0..2]=矢量, [3..5]=Color1, [6..8]=Color2, [9]=Scale
            (n, inputs) -> {
                boolean heat = boolProp(n, "heat", false);
                double scale = snap(inputs, 9, floatProp(n, "scale_val", 5.0));
                double vx = snap(inputs, 0, 0.0);
                double vy = snap(inputs, 1, 0.0);
                double vz = snap(inputs, 2, 0.0);
                final double z = 0.5;
                int[] px = new int[PREVIEW_SIZE * PREVIEW_SIZE];
                int i = 0;
                for (int py = 0; py < PREVIEW_SIZE; py++) {
                    for (int pxx = 0; pxx < PREVIEW_SIZE; pxx++) {
                        double v = NoiseFunc.checkerFac(new double[]{ (pxx + 0.5) / (double) PREVIEW_SIZE + vx,
                                (py + 0.5) / (double) PREVIEW_SIZE + vy, z + vz }, scale);
                        px[i++] = heat ? heatColor(clamp01(v)) : grayColor(clamp01(v));
                    }
                }
                return px;
            },
            null, null, -1),

        // Gradient 渐变(Blender Gradient Texture): 7 种类型, Fac = 坐标域函数; Color = 灰阶广播
        new NodeTypeDef("gradient", "graph_editor.node.gradient", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.vector", PortType.VECTOR)),       // 0 Vector
            List.of(
                new PortDef("graph_editor.port.color", PortType.VECTOR),         // 0 Color
                new PortDef("graph_editor.port.fac", PortType.NUMBER)),          // 1 Fac
            List.of(
                new WidgetSpec(1, WidgetKind.COMBO, "type",
                    new String[]{ "linear", "quadratic", "easing", "diagonal", "radial",
                        "quadratic_sphere", "spherical" },
                    new String[]{ "graph_editor.gradient_type.linear", "graph_editor.gradient_type.quadratic",
                        "graph_editor.gradient_type.easing", "graph_editor.gradient_type.diagonal",
                        "graph_editor.gradient_type.radial", "graph_editor.gradient_type.quadratic_sphere",
                        "graph_editor.gradient_type.spherical" }),
                new WidgetSpec(2, WidgetKind.BOOL, "heat", "graph_editor.heat", 0f)
            ),
            (n, ins) -> {
                double[] vec = vecInput(ins, 0);
                double[] p = vec != null ? vec : new double[]{ 0, 0, 0 };
                double fac = NoiseFunc.gradientFac(p, gradientType(n));
                return new Value[]{
                    Value.ok(PortType.VECTOR, new double[]{ fac, fac, fac }),
                    Value.ok(PortType.NUMBER, fac)
                };
            },
            // 预览: Fac 灰度/热力; 快照槽位: [0..2]=矢量
            (n, inputs) -> {
                boolean heat = boolProp(n, "heat", false);
                double vx = snap(inputs, 0, 0.0);
                double vy = snap(inputs, 1, 0.0);
                double vz = snap(inputs, 2, 0.0);
                final double z = 0.5;
                int[] px = new int[PREVIEW_SIZE * PREVIEW_SIZE];
                int i = 0;
                for (int py = 0; py < PREVIEW_SIZE; py++) {
                    for (int pxx = 0; pxx < PREVIEW_SIZE; pxx++) {
                        double v = NoiseFunc.gradientFac(new double[]{ (pxx + 0.5) / (double) PREVIEW_SIZE + vx,
                                (py + 0.5) / (double) PREVIEW_SIZE + vy, z + vz }, gradientType(n));
                        px[i++] = heat ? heatColor(clamp01(v)) : grayColor(clamp01(v));
                    }
                }
                return px;
            },
            null, null),

        // Magic 分形噪点(Blender Magic Texture): sin/cos 混沌链(depth 层) × distortion; Color/Fac
        new NodeTypeDef("magic", "graph_editor.node.magic", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.vector", PortType.VECTOR),        // 0 Vector
                new PortDef("graph_editor.port.scale", PortType.NUMBER),         // 1 Scale
                new PortDef("graph_editor.port.distortion", PortType.NUMBER)),   // 2 Distortion
            List.of(
                new PortDef("graph_editor.port.color", PortType.VECTOR),         // 0 Color
                new PortDef("graph_editor.port.fac", PortType.NUMBER)),          // 1 Fac
            List.of(
                new WidgetSpec(1, WidgetKind.FLOAT_SLIDER, "scale_val", -5f, 5f, 5f, "%.2f").withPort(1),
                new WidgetSpec(2, WidgetKind.FLOAT_SLIDER, "distortion_val", -5f, 5f, 1f, "%.2f").withPort(2),
                new WidgetSpec(3, WidgetKind.INT, "depth", "graph_editor.magic_depth", 2f),
                new WidgetSpec(4, WidgetKind.BOOL, "heat", "graph_editor.heat", 0f)
            ),
            (n, ins) -> {
                double scale = numInput(ins, 1, floatProp(n, "scale_val", 5.0));
                double dist = numInput(ins, 2, floatProp(n, "distortion_val", 1.0));
                int depth = intProp(n, "depth", 2);
                double[] vec = vecInput(ins, 0);
                double[] p = vec != null ? vec : new double[]{ 0, 0, 0 };
                double[] col = NoiseFunc.magicColor(p, scale, dist, depth);
                double fac = (col[0] + col[1] + col[2]) / 3.0;
                return new Value[]{
                    Value.ok(PortType.VECTOR, col),
                    Value.ok(PortType.NUMBER, fac)
                };
            },
            // 预览: Fac 灰度/热力, 归一化坐标域(内部乘 Scale); 快照槽位:
            // [0..2]=矢量, [3]=Scale, [4]=Distortion
            (n, inputs) -> {
                boolean heat = boolProp(n, "heat", false);
                double scale = snap(inputs, 3, floatProp(n, "scale_val", 5.0));
                double dist = snap(inputs, 4, floatProp(n, "distortion_val", 1.0));
                int depth = intProp(n, "depth", 2);
                double vx = snap(inputs, 0, 0.0);
                double vy = snap(inputs, 1, 0.0);
                double vz = snap(inputs, 2, 0.0);
                final double z = 0.5;
                int[] px = new int[PREVIEW_SIZE * PREVIEW_SIZE];
                int i = 0;
                for (int py = 0; py < PREVIEW_SIZE; py++) {
                    for (int pxx = 0; pxx < PREVIEW_SIZE; pxx++) {
                        double[] col = NoiseFunc.magicColor(new double[]{ (pxx + 0.5) / (double) PREVIEW_SIZE + vx,
                                (py + 0.5) / (double) PREVIEW_SIZE + vy, z + vz }, scale, dist, depth);
                        double v = (col[0] + col[1] + col[2]) / 3.0;
                        px[i++] = heat ? heatColor(clamp01(v)) : grayColor(clamp01(v));
                    }
                }
                return px;
            },
            null, null, -1),

        // Brick 砖墙(Blender Brick Texture): 行/砖划分 → 双色 tint(砖噪声+bias) → 砂浆距离场;
        // 属性: offset(0.5)/offset_freq(2)/squash(1)/squash_freq(2); 端口 Color1/Color2/Mortar + 尺寸参数
        new NodeTypeDef("brick", "graph_editor.node.brick", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.vector", PortType.VECTOR),          // 0 Vector
                new PortDef("graph_editor.port.color1", PortType.VECTOR),          // 1 Color1
                new PortDef("graph_editor.port.color2", PortType.VECTOR),          // 2 Color2
                new PortDef("graph_editor.port.mortar", PortType.VECTOR),          // 3 Mortar
                new PortDef("graph_editor.port.scale", PortType.NUMBER),           // 4 Scale
                new PortDef("graph_editor.port.mortar_size", PortType.NUMBER),     // 5 Mortar Size
                new PortDef("graph_editor.port.mortar_smooth", PortType.NUMBER),   // 6 Mortar Smooth
                new PortDef("graph_editor.port.bias", PortType.NUMBER),            // 7 Bias
                new PortDef("graph_editor.port.brick_width", PortType.NUMBER),     // 8 Brick Width
                new PortDef("graph_editor.port.row_height", PortType.NUMBER)),     // 9 Row Height
            List.of(
                new PortDef("graph_editor.port.color", PortType.VECTOR),           // 0 Color
                new PortDef("graph_editor.port.fac", PortType.NUMBER)),            // 1 Fac
            List.of(
                new WidgetSpec(1, "color1", 0.8f, 0.8f, 0.8f).withPort(1),
                new WidgetSpec(2, "color2", 0.2f, 0.2f, 0.2f).withPort(2),
                new WidgetSpec(3, "mortar", 0f, 0f, 0f).withPort(3),
                new WidgetSpec(4, WidgetKind.FLOAT_SLIDER, "scale_val", -5f, 5f, 5f, "%.2f").withPort(4),
                new WidgetSpec(5, WidgetKind.FLOAT_SLIDER, "mortar_size_val", 0f, 0.125f, 0.02f, "%.3f").withPort(5),
                new WidgetSpec(6, WidgetKind.FLOAT_SLIDER, "mortar_smooth_val", 0f, 1f, 0.1f, "%.2f").withPort(6),
                new WidgetSpec(7, WidgetKind.FLOAT_SLIDER, "bias_val", -1f, 1f, 0f, "%.2f").withPort(7),
                new WidgetSpec(8, WidgetKind.FLOAT_SLIDER, "brick_width_val", 0.01f, 1f, 0.5f, "%.2f").withPort(8),
                new WidgetSpec(9, WidgetKind.FLOAT_SLIDER, "row_height_val", 0.01f, 1f, 0.25f, "%.2f").withPort(9),
                new WidgetSpec(10, WidgetKind.FLOAT, "offset_val", 0.5f),
                new WidgetSpec(11, WidgetKind.INT, "offset_freq", "graph_editor.brick_offset_frequency", 2f),
                new WidgetSpec(12, WidgetKind.FLOAT, "squash_val", 1f),
                new WidgetSpec(13, WidgetKind.INT, "squash_freq", "graph_editor.brick_squash_frequency", 2f),
                new WidgetSpec(14, WidgetKind.BOOL, "heat", "graph_editor.heat", 0f)
            ),
            (n, ins) -> {
                double scale = numInput(ins, 4, floatProp(n, "scale_val", 5.0));
                double mSize = numInput(ins, 5, floatProp(n, "mortar_size_val", 0.02));
                double mSmooth = numInput(ins, 6, floatProp(n, "mortar_smooth_val", 0.1));
                double bias = numInput(ins, 7, floatProp(n, "bias_val", 0.0));
                double bWidth = numInput(ins, 8, floatProp(n, "brick_width_val", 0.5));
                double rHeight = numInput(ins, 9, floatProp(n, "row_height_val", 0.25));
                double[] vec = vecInput(ins, 0);
                double[] p = vec != null ? vec : new double[]{ 0, 0, 0 };
                // Brick 是**二维图案**（砖墙铺在一个平面上），只用两个坐标。
                // 必须取世界 **X 与 Z** —— 与 Rust 预览侧 preview_brick 完全一致
                // （那边是 `brick_mortar(网格x→世界X, 网格y→世界Z)`）。
                //
                // 曾经这里直接传三维 `p`、让 brick 用 `p[1]` 当"行"方向，而 `p[1]` 是
                // 元素坐标的切片值（预览里恒为 ySlice）→ **行方向在整个网格上是常量** →
                // 全网格落在同一行内偏移；当该偏移恰好为 0 时 `mortar` 恒为 1.0，
                // 颜色被砂浆完全覆盖 → 预览恒为纯黑、10 个端口全部"无效"（真实缺陷 D1）。
                // 顺带：那时求值用 X-Y、预览用 X-Z，两侧图案本来就对不上。
                double[] tm = NoiseFunc.brickTintMortar(new double[]{ p[0], p.length > 2 ? p[2] : 0.0 },
                    scale, mSize, mSmooth, bias, bWidth, rHeight,
                    floatProp(n, "offset_val", 0.5), intProp(n, "offset_freq", 2),
                    floatProp(n, "squash_val", 1.0), intProp(n, "squash_freq", 2));
                double tint = tm[0], mortar = tm[1];
                double[] c1 = vecInput(ins, 1);
                double[] c2 = vecInput(ins, 2);
                double[] mt = vecInput(ins, 3);
                double[] c1v = c1 != null ? c1 : colorProp(n, "color1", new double[]{ 0.8, 0.8, 0.8 });
                double[] c2v = c2 != null ? c2 : colorProp(n, "color2", new double[]{ 0.2, 0.2, 0.2 });
                double[] mv = mt != null ? mt : colorProp(n, "mortar", new double[]{ 0, 0, 0 });
                double[] col = new double[3];
                for (int i = 0; i < 3; i++) {
                    double brickCol = c1v[i] * (1.0 - tint) + c2v[i] * tint;
                    col[i] = brickCol * (1.0 - mortar) + mv[i] * mortar;
                }
                return new Value[]{
                    Value.ok(PortType.VECTOR, col),
                    Value.ok(PortType.NUMBER, mortar)
                };
            },
            // 预览: Fac(砂浆)灰度/热力, 归一化坐标域(内部乘 Scale); 快照槽位:
            // [0..2]=矢量, [3..5]=Color1, [6..8]=Color2, [9..11]=Mortar, [12]=Scale,
            // [13]=MortarSize, [14]=MortarSmooth, [15]=Bias, [16]=BrickWidth, [17]=RowHeight
            (n, inputs) -> {
                boolean heat = boolProp(n, "heat", false);
                double scale = snap(inputs, 12, floatProp(n, "scale_val", 5.0));
                double mSize = snap(inputs, 13, floatProp(n, "mortar_size_val", 0.02));
                double mSmooth = snap(inputs, 14, floatProp(n, "mortar_smooth_val", 0.1));
                double bias = snap(inputs, 15, floatProp(n, "bias_val", 0.0));
                double bWidth = snap(inputs, 16, floatProp(n, "brick_width_val", 0.5));
                double rHeight = snap(inputs, 17, floatProp(n, "row_height_val", 0.25));
                double vx = snap(inputs, 0, 0.0);
                double vy = snap(inputs, 1, 0.0);
                double vz = snap(inputs, 2, 0.0);
                final double z = 0.5;
                int[] px = new int[PREVIEW_SIZE * PREVIEW_SIZE];
                int i = 0;
                for (int py = 0; py < PREVIEW_SIZE; py++) {
                    for (int pxx = 0; pxx < PREVIEW_SIZE; pxx++) {
                        double[] tm = NoiseFunc.brickTintMortar(new double[]{ (pxx + 0.5) / (double) PREVIEW_SIZE + vx,
                                (py + 0.5) / (double) PREVIEW_SIZE + vy, z + vz }, scale, mSize, mSmooth, bias,
                            bWidth, rHeight, floatProp(n, "offset_val", 0.5), intProp(n, "offset_freq", 2),
                            floatProp(n, "squash_val", 1.0), intProp(n, "squash_freq", 2));
                        px[i++] = heat ? heatColor(clamp01(tm[1])) : grayColor(clamp01(tm[1]));
                    }
                }
                return px;
            },
            null, null, -1),

        // ---- 颜色节点系列(Blender Add > Color, 输出均以 VECTOR 承载颜色) ----

        // RGB(颜色输入): 常量颜色, COLOR 控件编辑
        new NodeTypeDef("rgb", "graph_editor.node.rgb", "graph_editor.category.data", CAT_DATA,
            List.of(),
            List.of(new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(
                new WidgetSpec(0, "color", 0.5f, 0.5f, 0.5f)
            ),
            (n, ins) -> new Value[]{ Value.ok(PortType.VECTOR,
                colorProp(n, "color", new double[]{ 0.5, 0.5, 0.5 })) },
            (n, inputs) -> {   // 预览: 常量颜色
                double[] c = colorProp(n, "color", new double[]{ 0.5, 0.5, 0.5 });
                int argb = 0xFF000000
                    | ((int) (clamp01(c[0]) * 255.0 + 0.5) << 16)
                    | ((int) (clamp01(c[1]) * 255.0 + 0.5) << 8)
                    | (int) (clamp01(c[2]) * 255.0 + 0.5);
                int[] px = new int[PREVIEW_SIZE * PREVIEW_SIZE];
                java.util.Arrays.fill(px, argb);
                return px;
            },
            null, null),

        // Blackbody(黑体): 温度 K → 颜色
        new NodeTypeDef("blackbody", "graph_editor.node.blackbody", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.temperature", PortType.NUMBER)),
            List.of(new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(
                new WidgetSpec(0, WidgetKind.FLOAT_SLIDER, "temperature_val", 800f, 12000f, 6500f, "%.0f").withPort(0)
            ),
            (n, ins) -> new Value[]{ Value.ok(PortType.VECTOR,
                ColorFunc.blackbody(numInput(ins, 0, floatProp(n, "temperature_val", 6500.0)))) },
            null, null, null),

        // Wavelength(波长): nm → 颜色
        new NodeTypeDef("wavelength", "graph_editor.node.wavelength", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.wavelength", PortType.NUMBER)),
            List.of(new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(
                new WidgetSpec(0, WidgetKind.FLOAT_SLIDER, "wavelength_val", 380f, 780f, 500f, "%.0f").withPort(0)
            ),
            (n, ins) -> new Value[]{ Value.ok(PortType.VECTOR,
                ColorFunc.wavelength(numInput(ins, 0, floatProp(n, "wavelength_val", 500.0)))) },
            null, null, null),

        // RGB to BW(去色): 颜色 → 灰度值
        new NodeTypeDef("rgb_to_bw", "graph_editor.node.rgb_to_bw", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(new PortDef("graph_editor.port.value", PortType.NUMBER)),
            List.of(),
            (n, ins) -> {
                double[] c = vecInput(ins, 0);
                double[] col = c != null ? c : new double[]{ 0.5, 0.5, 0.5 };
                return new Value[]{ Value.ok(PortType.NUMBER, ColorFunc.rgbToBw(col)) };
            },
            null, null, null),

        // Brightness/Contrast(亮度/对比度)
        new NodeTypeDef("brightness_contrast", "graph_editor.node.brightness_contrast", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.color", PortType.VECTOR),
                new PortDef("graph_editor.port.brightness", PortType.NUMBER),
                new PortDef("graph_editor.port.contrast", PortType.NUMBER)),
            List.of(new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(
                new WidgetSpec(1, WidgetKind.FLOAT_SLIDER, "brightness_val", -100f, 100f, 0f, "%.1f").withPort(1),
                new WidgetSpec(2, WidgetKind.FLOAT_SLIDER, "contrast_val", -100f, 100f, 0f, "%.1f").withPort(2)
            ),
            (n, ins) -> {
                double[] c = vecInput(ins, 0);
                double[] col = c != null ? c : new double[]{ 0.5, 0.5, 0.5 };
                double b = numInput(ins, 1, floatProp(n, "brightness_val", 0.0));
                double ct = numInput(ins, 2, floatProp(n, "contrast_val", 0.0));
                return new Value[]{ Value.ok(PortType.VECTOR, ColorFunc.brightnessContrast(col, b, ct)) };
            },
            null, null, null),

        // Gamma(伽玛)
        new NodeTypeDef("gamma", "graph_editor.node.gamma", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.color", PortType.VECTOR),
                new PortDef("graph_editor.port.gamma", PortType.NUMBER)),
            List.of(new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(
                new WidgetSpec(1, WidgetKind.FLOAT_SLIDER, "gamma_val", 0.001f, 10f, 1f, "%.2f").withPort(1)
            ),
            (n, ins) -> {
                double[] c = vecInput(ins, 0);
                double[] col = c != null ? c : new double[]{ 1.0, 1.0, 1.0 };
                double g = numInput(ins, 1, floatProp(n, "gamma_val", 1.0));
                return new Value[]{ Value.ok(PortType.VECTOR, ColorFunc.gammaCol(col, g)) };
            },
            null, null, null),

        // Invert(反色)
        new NodeTypeDef("invert", "graph_editor.node.invert", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.fac", PortType.NUMBER),
                new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(
                new WidgetSpec(0, WidgetKind.FLOAT_SLIDER, "fac_val", 0f, 1f, 1f, "%.2f").withPort(0),
                new WidgetSpec(1, "color", 0f, 0f, 0f).withPort(1)
            ),
            (n, ins) -> {
                double f = numInput(ins, 0, floatProp(n, "fac_val", 1.0));
                double[] c = vecInput(ins, 1);
                double[] col = c != null ? c : colorProp(n, "color", new double[]{ 0, 0, 0 });
                return new Value[]{ Value.ok(PortType.VECTOR, ColorFunc.invertCol(col, f)) };
            },
            null, null, null),

        // Hue/Saturation/Value(色相/饱和度/明度)
        new NodeTypeDef("hue_sat_val", "graph_editor.node.hue_sat_val", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.hue", PortType.NUMBER),
                new PortDef("graph_editor.port.saturation", PortType.NUMBER),
                new PortDef("graph_editor.port.value", PortType.NUMBER),
                new PortDef("graph_editor.port.fac", PortType.NUMBER),
                new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(
                new WidgetSpec(0, WidgetKind.FLOAT_SLIDER, "hue_val", 0f, 1f, 0.5f, "%.2f").withPort(0),
                new WidgetSpec(1, WidgetKind.FLOAT_SLIDER, "saturation_val", 0f, 2f, 1f, "%.2f").withPort(1),
                new WidgetSpec(2, WidgetKind.FLOAT_SLIDER, "value_val", 0f, 2f, 1f, "%.2f").withPort(2),
                new WidgetSpec(3, WidgetKind.FLOAT_SLIDER, "fac_val", 0f, 1f, 1f, "%.2f").withPort(3),
                new WidgetSpec(4, "color", 0.8f, 0.8f, 0.8f).withPort(4)
            ),
            (n, ins) -> {
                double hue = numInput(ins, 0, floatProp(n, "hue_val", 0.5));
                double sat = numInput(ins, 1, floatProp(n, "saturation_val", 1.0));
                double val = numInput(ins, 2, floatProp(n, "value_val", 1.0));
                double f = numInput(ins, 3, floatProp(n, "fac_val", 1.0));
                double[] c = vecInput(ins, 4);
                double[] col = c != null ? c : colorProp(n, "color", new double[]{ 0.8, 0.8, 0.8 });
                return new Value[]{ Value.ok(PortType.VECTOR, ColorFunc.hueSatVal(col, hue, sat, val, f)) };
            },
            null, null, null),

        // Light Falloff(光线衰减): strength/(smooth+1) 三输出
        new NodeTypeDef("light_falloff", "graph_editor.node.light_falloff", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.strength", PortType.NUMBER),
                new PortDef("graph_editor.port.smooth", PortType.NUMBER)),
            List.of(
                new PortDef("graph_editor.port.quadratic", PortType.NUMBER),
                new PortDef("graph_editor.port.linear", PortType.NUMBER),
                new PortDef("graph_editor.port.constant", PortType.NUMBER)),
            List.of(
                new WidgetSpec(0, WidgetKind.FLOAT, "strength_val", 100f).withPort(0),
                new WidgetSpec(1, WidgetKind.FLOAT_SLIDER, "smooth_val", 0f, 1000f, 0f, "%.1f").withPort(1)
            ),
            (n, ins) -> {
                double s = numInput(ins, 0, floatProp(n, "strength_val", 100.0));
                double sm = numInput(ins, 1, floatProp(n, "smooth_val", 0.0));
                double v = ColorFunc.lightFalloff(s, sm);
                return new Value[]{
                    Value.ok(PortType.NUMBER, v),
                    Value.ok(PortType.NUMBER, v),
                    Value.ok(PortType.NUMBER, v)
                };
            },
            null, null, null),

        // Mix(混合颜色): 19 模式
        new NodeTypeDef("mix", "graph_editor.node.mix", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.fac", PortType.NUMBER),
                new PortDef("graph_editor.port.color1", PortType.VECTOR),
                new PortDef("graph_editor.port.color2", PortType.VECTOR)),
            List.of(new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(
                new WidgetSpec(0, WidgetKind.FLOAT_SLIDER, "fac_val", 0f, 1f, 1f, "%.2f").withPort(0),
                new WidgetSpec(1, "color1", 0.5f, 0.5f, 0.5f).withPort(1),
                new WidgetSpec(2, "color2", 0.5f, 0.5f, 0.5f).withPort(2),
                new WidgetSpec(3, WidgetKind.COMBO, "blend",
                    new String[]{ "mix", "darken", "multiply", "burn", "lighten", "screen", "dodge",
                        "add", "overlay", "soft_light", "linear_light", "difference", "exclusion",
                        "subtract", "divide", "hue", "saturation", "color", "value" },
                    new String[]{ "graph_editor.mix_blend.mix", "graph_editor.mix_blend.darken",
                        "graph_editor.mix_blend.multiply", "graph_editor.mix_blend.burn",
                        "graph_editor.mix_blend.lighten", "graph_editor.mix_blend.screen",
                        "graph_editor.mix_blend.dodge", "graph_editor.mix_blend.add",
                        "graph_editor.mix_blend.overlay", "graph_editor.mix_blend.soft_light",
                        "graph_editor.mix_blend.linear_light", "graph_editor.mix_blend.difference",
                        "graph_editor.mix_blend.exclusion", "graph_editor.mix_blend.subtract",
                        "graph_editor.mix_blend.divide", "graph_editor.mix_blend.hue",
                        "graph_editor.mix_blend.saturation", "graph_editor.mix_blend.color",
                        "graph_editor.mix_blend.value" }),
                new WidgetSpec(4, WidgetKind.BOOL, "clamp", "graph_editor.mix_clamp", 0f)
            ),
            (n, ins) -> {
                double f = numInput(ins, 0, floatProp(n, "fac_val", 1.0));
                double[] c1 = vecInput(ins, 1);
                double[] c2 = vecInput(ins, 2);
                double[] a = c1 != null ? c1 : colorProp(n, "color1", new double[]{ 0.5, 0.5, 0.5 });
                double[] b = c2 != null ? c2 : colorProp(n, "color2", new double[]{ 0.5, 0.5, 0.5 });
                double[] out = ColorFunc.mixColor(f, a, b, mixBlend(n));
                if (boolProp(n, "clamp", false)) {
                    for (int i = 0; i < 3; i++) out[i] = clamp01(out[i]);
                }
                return new Value[]{ Value.ok(PortType.VECTOR, out) };
            },
            null, null, null),

        // Combine Color(合并颜色): RGB/HSV/HSL
        new NodeTypeDef("combine_color", "graph_editor.node.combine_color", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.x", PortType.NUMBER),
                new PortDef("graph_editor.port.y", PortType.NUMBER),
                new PortDef("graph_editor.port.z", PortType.NUMBER)),
            List.of(new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(
                new WidgetSpec(3, WidgetKind.COMBO, "mode",
                    new String[]{ "rgb", "hsv", "hsl" },
                    new String[]{ "graph_editor.combsep_mode.rgb", "graph_editor.combsep_mode.hsv",
                        "graph_editor.combsep_mode.hsl" })
            ),
            (n, ins) -> {
                double x = numInput(ins, 0, 0.0);
                double y = numInput(ins, 1, 0.0);
                double z = numInput(ins, 2, 0.0);
                double[] out = switch (strProp(n, "mode", "rgb")) {
                    case "hsv" -> ColorFunc.hsvToRgb(new double[]{ x, y, z });
                    case "hsl" -> ColorFunc.hslToRgb(new double[]{ x, y, z });
                    default -> new double[]{ x, y, z };
                };
                return new Value[]{ Value.ok(PortType.VECTOR, out) };
            },
            null, null, null),

        // Separate Color(分离颜色): RGB/HSV/HSL
        new NodeTypeDef("separate_color", "graph_editor.node.separate_color", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(
                new PortDef("graph_editor.port.x", PortType.NUMBER),
                new PortDef("graph_editor.port.y", PortType.NUMBER),
                new PortDef("graph_editor.port.z", PortType.NUMBER)),
            List.of(
                new WidgetSpec(1, WidgetKind.COMBO, "mode",
                    new String[]{ "rgb", "hsv", "hsl" },
                    new String[]{ "graph_editor.combsep_mode.rgb", "graph_editor.combsep_mode.hsv",
                        "graph_editor.combsep_mode.hsl" })
            ),
            (n, ins) -> {
                double[] c = vecInput(ins, 0);
                double[] col = c != null ? c : new double[]{ 0.5, 0.5, 0.5 };
                double[] out = switch (strProp(n, "mode", "rgb")) {
                    case "hsv" -> ColorFunc.rgbToHsv(col);
                    case "hsl" -> ColorFunc.rgbToHsl(col);
                    default -> col;
                };
                return new Value[]{
                    Value.ok(PortType.NUMBER, out[0]),
                    Value.ok(PortType.NUMBER, out[1]),
                    Value.ok(PortType.NUMBER, out[2])
                };
            },
            null, null, null),

        // ColorRamp(颜色渐变): Fac → 色带求值 → Color + Alpha; 色标数据存 props(RampStop 列表)
        new NodeTypeDef("color_ramp", "graph_editor.node.color_ramp", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.fac", PortType.NUMBER)),
            List.of(
                new PortDef("graph_editor.port.color", PortType.VECTOR),
                new PortDef("graph_editor.port.alpha", PortType.NUMBER)),
            List.of(
                new WidgetSpec(0, WidgetKind.FLOAT_SLIDER, "fac_val", 0f, 1f, 0.5f, "%.2f").withPort(0),
                new WidgetSpec(1, WidgetKind.RAMP, "ramp", null, 0f),
                new WidgetSpec(3, WidgetKind.RAMP, "ramp_color", null, 0f),
                new WidgetSpec(5, WidgetKind.COMBO, "interp",
                    new String[]{ "linear", "ease", "constant", "bspline", "cardinal" },
                    new String[]{ "graph_editor.ramp_interp.linear", "graph_editor.ramp_interp.ease",
                        "graph_editor.ramp_interp.constant", "graph_editor.ramp_interp.bspline",
                        "graph_editor.ramp_interp.cardinal" }),
                new WidgetSpec(6, WidgetKind.COMBO, "color_mode",
                    new String[]{ "rgb", "hsv", "hsl" },
                    new String[]{ "graph_editor.combsep_mode.rgb", "graph_editor.combsep_mode.hsv",
                        "graph_editor.combsep_mode.hsl" })
            ),
            (n, ins) -> {
                double fac = numInput(ins, 0, floatProp(n, "fac_val", 0.5));
                double[] c = rampEval(n, fac);
                return new Value[]{
                    Value.ok(PortType.VECTOR, new double[]{ c[0], c[1], c[2] }),
                    Value.ok(PortType.NUMBER, c[3])
                };
            },
            // 预览: 色带全貌(Blender 效果) —— 每列 t = x/128, 整列同色, 水平渐变
            (n, inputs) -> {
                java.util.List<ColorFunc.RampStop> stops = rampStops(n);
                String interp = strProp(n, "interp", "linear");
                int ip = switch (interp) {
                    case "ease" -> ColorFunc.RAMP_INTERP_EASE;
                    case "constant" -> ColorFunc.RAMP_INTERP_CONSTANT;
                    case "bspline" -> ColorFunc.RAMP_INTERP_BSPLINE;
                    case "cardinal" -> ColorFunc.RAMP_INTERP_CARDINAL;
                    default -> ColorFunc.RAMP_INTERP_LINEAR;
                };
                String mode = strProp(n, "color_mode", "rgb");
                int cm = "hsv".equals(mode) ? ColorFunc.RAMP_MODE_HSV
                    : "hsl".equals(mode) ? ColorFunc.RAMP_MODE_HSL : ColorFunc.RAMP_MODE_RGB;
                int[] px = new int[PREVIEW_SIZE * PREVIEW_SIZE];
                for (int x = 0; x < PREVIEW_SIZE; x++) {
                    double t = (x + 0.5) / PREVIEW_SIZE;
                    double[] c = ColorFunc.rampEvaluate(stops, t, ip, cm);
                    int argb = 0xFF000000
                        | ((int) (clamp01(c[0]) * 255.0 + 0.5) << 16)
                        | ((int) (clamp01(c[1]) * 255.0 + 0.5) << 8)
                        | (int) (clamp01(c[2]) * 255.0 + 0.5);
                    for (int y = 0; y < PREVIEW_SIZE; y++) px[y * PREVIEW_SIZE + x] = argb;
                }
                return px;
            },
            null, null),

        // RGB Curves(Blender 还原): Fac + Color → 组合曲线(C)先应用, 再逐通道曲线; 4 条曲线(C/R/G/B)
        new NodeTypeDef("rgb_curves", "graph_editor.node.rgb_curves", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.fac", PortType.NUMBER),
                new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(new PortDef("graph_editor.port.color", PortType.VECTOR)),
            List.of(
                new WidgetSpec(0, WidgetKind.FLOAT_SLIDER, "fac_val", 0f, 1f, 1f, "%.2f").withPort(0),
                new WidgetSpec(1, "in_color", 1f, 1f, 1f).withPort(1),
                new WidgetSpec(2, WidgetKind.CURVE, "curve", null, 0f)
            ),
            (n, ins) -> {
                double fac = numInput(ins, 0, floatProp(n, "fac_val", 1.0));
                double[] v = vecInput(ins, 1);
                double[] vec = v != null ? v : colorProp(n, "in_color", new double[]{ 1.0, 1.0, 1.0 });
                double[] out = new double[3];
                for (int ch = 0; ch < 3; ch++) {
                    double t = ColorFunc.curveEvaluate(curvePts(n, 3), vec[ch]);   // C 组合曲线
                    double curved = ColorFunc.curveEvaluate(curvePts(n, ch), t);
                    out[ch] = vec[ch] * (1.0 - fac) + curved * fac;
                }
                return new Value[]{ Value.ok(PortType.VECTOR, out) };
            },
            // 预览: 纯色 —— 端口输入(默认白)经完整节点函数(C 组合 + 逐通道曲线)后的实际输出色,
            // 非渐变带; 接入输入/修改曲线后预览实时反映输出
            (n, inputs) -> {
                double fac = snap(inputs, 0, floatProp(n, "fac_val", 1.0));
                double[] defCol = colorProp(n, "in_color", new double[]{ 1.0, 1.0, 1.0 });
                double[] vec = { snap(inputs, 1, defCol[0]), snap(inputs, 2, defCol[1]), snap(inputs, 3, defCol[2]) };
                double[] out = new double[3];
                for (int ch = 0; ch < 3; ch++) {
                    double t = ColorFunc.curveEvaluate(curvePts(n, 3), vec[ch]);   // C 组合曲线
                    double curved = ColorFunc.curveEvaluate(curvePts(n, ch), t);
                    out[ch] = vec[ch] * (1.0 - fac) + curved * fac;
                }
                int argb = 0xFF000000
                    | ((int) (clamp01(out[0]) * 255.0 + 0.5) << 16)
                    | ((int) (clamp01(out[1]) * 255.0 + 0.5) << 8)
                    | (int) (clamp01(out[2]) * 255.0 + 0.5);
                int[] px = new int[PREVIEW_SIZE * PREVIEW_SIZE];
                java.util.Arrays.fill(px, argb);
                return px;
            },
            null, null),


        // ---- 运算类节点(Blender Converter/Operation 移植) ----

        // 浮点曲线(Float Curve): Factor 混合单通道曲线映射
        new NodeTypeDef("float_curve", "graph_editor.node.float_curve", "graph_editor.category.operations", CAT_OPERATIONS,
            List.of(
                new PortDef("graph_editor.port.fac", PortType.NUMBER),
                new PortDef("graph_editor.port.value", PortType.NUMBER)),
            List.of(new PortDef("graph_editor.port.value", PortType.NUMBER)),
            List.of(
                new WidgetSpec(0, WidgetKind.FLOAT_SLIDER, "fac_val", 0f, 1f, 1f, "%.2f").withPort(0),
                new WidgetSpec(2, WidgetKind.CURVE, "curve", null, 0f)
            ),
            (n, ins) -> {
                double fac = numInput(ins, 0, floatProp(n, "fac_val", 1.0));
                double v = numInput(ins, 1, 1.0);
                double curved = ColorFunc.curveEvaluate(curvePts(n, 0), v);
                return new Value[]{ Value.ok(PortType.NUMBER, v * (1.0 - fac) + curved * fac) };
            },
            null, null),

        // 钳制(Clamp): Min Max / Range
        new NodeTypeDef("clamp", "graph_editor.node.clamp", "graph_editor.category.operations", CAT_OPERATIONS,
            List.of(
                new PortDef("graph_editor.port.value", PortType.NUMBER),
                new PortDef("graph_editor.port.min", PortType.NUMBER),
                new PortDef("graph_editor.port.max", PortType.NUMBER)),
            List.of(new PortDef("graph_editor.port.result", PortType.NUMBER)),
            List.of(
                new WidgetSpec(1, WidgetKind.FLOAT, "min_val", 0f).withPort(1),
                new WidgetSpec(2, WidgetKind.FLOAT, "max_val", 1f).withPort(2),
                new WidgetSpec(3, WidgetKind.COMBO, "clamp_type",
                    new String[]{ "minmax", "range" },
                    new String[]{ "graph_editor.clamp_type.minmax", "graph_editor.clamp_type.range" })
            ),
            (n, ins) -> {
                double v = numInput(ins, 0, 1.0);
                double mn = numInput(ins, 1, floatProp(n, "min_val", 0.0));
                double mx = numInput(ins, 2, floatProp(n, "max_val", 1.0));
                boolean range = "range".equals(strProp(n, "clamp_type", "minmax"));
                double r = range
                    ? (mn < mx ? Math.min(Math.max(v, mn), mx) : Math.min(Math.max(v, mx), mn))
                    : Math.min(Math.max(v, mn), mx);
                return new Value[]{ Value.ok(PortType.NUMBER, r) };
            },
            null, null),

        // 映射范围(Map Range): Float/Vector, 四种插值
        new NodeTypeDef("map_range", "graph_editor.node.map_range", "graph_editor.category.operations", CAT_OPERATIONS,
            List.of(
                new PortDef("graph_editor.port.value", PortType.NUMBER),
                new PortDef("graph_editor.port.from_min", PortType.NUMBER),
                new PortDef("graph_editor.port.from_max", PortType.NUMBER),
                new PortDef("graph_editor.port.to_min", PortType.NUMBER),
                new PortDef("graph_editor.port.to_max", PortType.NUMBER),
                new PortDef("graph_editor.port.steps", PortType.NUMBER),
                new PortDef("graph_editor.port.vector", PortType.VECTOR),
                new PortDef("graph_editor.port.from_min", PortType.VECTOR),
                new PortDef("graph_editor.port.from_max", PortType.VECTOR),
                new PortDef("graph_editor.port.to_min", PortType.VECTOR),
                new PortDef("graph_editor.port.to_max", PortType.VECTOR),
                new PortDef("graph_editor.port.steps", PortType.VECTOR)),
            List.of(
                new PortDef("graph_editor.port.result", PortType.NUMBER),
                new PortDef("graph_editor.port.vector", PortType.VECTOR)),
            List.of(
                new WidgetSpec(12, WidgetKind.COMBO, "data_type",
                    new String[]{ "float", "vector" },
                    new String[]{ "graph_editor.data_type.float", "graph_editor.data_type.vector" }),
                new WidgetSpec(13, WidgetKind.COMBO, "interpolation",
                    new String[]{ "linear", "stepped", "smoothstep", "smootherstep" },
                    new String[]{ "graph_editor.map_range.linear", "graph_editor.map_range.stepped",
                        "graph_editor.map_range.smoothstep", "graph_editor.map_range.smootherstep" }),
                new WidgetSpec(14, WidgetKind.BOOL, "clamp", "graph_editor.map_range_clamp", 1f)
            ),
            (n, ins) -> {
                boolean vector = "vector".equals(strProp(n, "data_type", "float"));
                String interp = strProp(n, "interpolation", "linear");
                boolean clamp = boolProp(n, "clamp", true);
                if (vector) {
                    double[] v = vecInput(ins, 6);
                    double[] fmn = vecInput(ins, 7);
                    double[] fmx = vecInput(ins, 8);
                    double[] tmn = vecInput(ins, 9);
                    double[] tmx = vecInput(ins, 10);
                    double[] st = vecInput(ins, 11);
                    double[] vv = v != null ? v : new double[]{ 0, 0, 0 };
                    double[] a = fmn != null ? fmn : new double[]{ 0, 0, 0 };
                    double[] b = fmx != null ? fmx : new double[]{ 1, 1, 1 };
                    double[] c = tmn != null ? tmn : new double[]{ 0, 0, 0 };
                    double[] d = tmx != null ? tmx : new double[]{ 1, 1, 1 };
                    double[] e = st != null ? st : new double[]{ 4, 4, 4 };
                    return new Value[]{
                        Value.ok(PortType.NUMBER, 0.0),
                        Value.ok(PortType.VECTOR, MathFunc.mapRange(vv, a, b, c, d, e, interp, clamp))
                    };
                }
                double v = numInput(ins, 0, 1.0);
                double fmn = numInput(ins, 1, 0.0);
                double fmx = numInput(ins, 2, 1.0);
                double tmn = numInput(ins, 3, 0.0);
                double tmx = numInput(ins, 4, 1.0);
                double st = numInput(ins, 5, 4.0);
                return new Value[]{
                    Value.ok(PortType.NUMBER, MathFunc.mapRange(v, fmn, fmx, tmn, tmx, st, interp, clamp)),
                    Value.ok(PortType.VECTOR, new double[]{ 0, 0, 0 })
                };
            },
            null,
            (n, idx) -> "vector".equals(strProp(n, "data_type", "float")) && idx == 1 ? PortType.VECTOR : PortType.NUMBER,
            (n, output, idx) -> {
                boolean vector = "vector".equals(strProp(n, "data_type", "float"));
                boolean stepped = "stepped".equals(strProp(n, "interpolation", "linear"));
                if (output) return vector ? idx == 1 : idx == 0;
                if (vector) return idx >= 6 && (idx != 11 || stepped);
                return idx <= 5 && (idx != 5 || stepped);
            }),

        // 混合(Mix Value/Vector/Color): 完整 19 种混合模式
        new NodeTypeDef("mix_value", "graph_editor.node.mix_value", "graph_editor.category.operations", CAT_OPERATIONS,
            List.of(
                new PortDef("graph_editor.port.fac", PortType.NUMBER),
                new PortDef("graph_editor.port.color1", PortType.VECTOR),
                new PortDef("graph_editor.port.color2", PortType.VECTOR),
                new PortDef("graph_editor.port.value1", PortType.NUMBER),
                new PortDef("graph_editor.port.value2", PortType.NUMBER)),
            List.of(new PortDef("graph_editor.port.result", PortType.NUMBER)),
            List.of(
                new WidgetSpec(5, WidgetKind.COMBO, "data_type",
                    new String[]{ "float", "vector", "color" },
                    new String[]{ "graph_editor.data_type.float", "graph_editor.data_type.vector",
                        "graph_editor.data_type.color" }),
                new WidgetSpec(6, WidgetKind.COMBO, "blend",
                    new String[]{ "mix", "darken", "multiply", "burn", "lighten", "screen", "dodge",
                        "add", "overlay", "soft_light", "linear_light", "difference", "exclusion",
                        "subtract", "divide", "hue", "saturation", "color", "value" },
                    new String[]{ "graph_editor.mix_blend.mix", "graph_editor.mix_blend.darken",
                        "graph_editor.mix_blend.multiply", "graph_editor.mix_blend.burn",
                        "graph_editor.mix_blend.lighten", "graph_editor.mix_blend.screen",
                        "graph_editor.mix_blend.dodge", "graph_editor.mix_blend.add",
                        "graph_editor.mix_blend.overlay", "graph_editor.mix_blend.soft_light",
                        "graph_editor.mix_blend.linear_light", "graph_editor.mix_blend.difference",
                        "graph_editor.mix_blend.exclusion", "graph_editor.mix_blend.subtract",
                        "graph_editor.mix_blend.divide", "graph_editor.mix_blend.hue",
                        "graph_editor.mix_blend.saturation", "graph_editor.mix_blend.color",
                        "graph_editor.mix_blend.value" }),
                new WidgetSpec(7, WidgetKind.BOOL, "clamp_factor", "graph_editor.mix_clamp_factor", 1f),
                new WidgetSpec(8, WidgetKind.BOOL, "clamp_result", "graph_editor.mix_clamp", 0f)
            ),
            (n, ins) -> {
                String type = strProp(n, "data_type", "float");
                String blend = strProp(n, "blend", "mix");
                double fac = numInput(ins, 0, floatProp(n, "fac_val", 0.5));
                if (boolProp(n, "clamp_factor", true)) fac = Math.max(0.0, Math.min(1.0, fac));
                boolean clamp = boolProp(n, "clamp_result", false);
                if ("float".equals(type)) {
                    double a = numInput(ins, 3, 0.0);
                    double b = numInput(ins, 4, 1.0);
                    return new Value[]{ Value.ok(PortType.NUMBER, MathFunc.mixScalar(fac, a, b, blend, clamp)) };
                }
                double[] va = vecInput(ins, 1);
                double[] vb = vecInput(ins, 2);
                double[] a = va != null ? va : new double[]{ 0.5, 0.5, 0.5 };
                double[] b = vb != null ? vb : new double[]{ 0.5, 0.5, 0.5 };
                double[] out = ColorFunc.mixColor(fac, a, b, MathFunc.blendMode(blend));
                if (clamp) for (int i = 0; i < 3; i++) out[i] = clamp01(out[i]);
                return new Value[]{ Value.ok(PortType.VECTOR, out) };
            },
            null,
            (n, idx) -> "float".equals(strProp(n, "data_type", "float")) ? PortType.NUMBER : PortType.VECTOR,
            (n, output, idx) -> {
                boolean isFloat = "float".equals(strProp(n, "data_type", "float"));
                if (output) return true;
                return isFloat ? idx >= 3 : idx >= 1 && idx <= 2;
            }),

        // 运算(Math): 完整 Blender 标量运算集
          // ---------------------------------------------------------------
          // 坐标域映射(对标 Blender ShaderNodeMapping)
          //
          // 意义: 一次操纵**整个坐标域**(缩放=纹素密度, 旋转=纹理方向, 平移=错位),
          // 而不是去逐个调各噪声的 scale_val —— 后者无法表达"旋转纹理方向",
          // 也对多个下游节点的统一缩放无能为力(改一处要改一串)。
          //
          // 顺序与 Blender 一致: 先缩放, 再旋转(欧拉 XYZ, 弧度), 最后平移。
          new NodeTypeDef("mapping", "graph_editor.node.mapping", "graph_editor.category.operations", CAT_OPERATIONS,
              List.of(
                  new PortDef("graph_editor.port.vector", PortType.VECTOR),
                  new PortDef("graph_editor.port.location", PortType.VECTOR),
                  new PortDef("graph_editor.port.rotation", PortType.VECTOR),
                  new PortDef("graph_editor.port.scale", PortType.VECTOR)),
              List.of(new PortDef("graph_editor.port.vector", PortType.VECTOR)),
              List.of(
                  new WidgetSpec(1, WidgetKind.FLOAT, "loc_x", null, -10f, 10f, 0f, null),
                  new WidgetSpec(1, WidgetKind.FLOAT, "loc_y", null, -10f, 10f, 0f, null),
                  new WidgetSpec(1, WidgetKind.FLOAT, "loc_z", null, -10f, 10f, 0f, null),
                  new WidgetSpec(2, WidgetKind.FLOAT, "rot_x", null, -6.2832f, 6.2832f, 0f, null),
                  new WidgetSpec(2, WidgetKind.FLOAT, "rot_y", null, -6.2832f, 6.2832f, 0f, null),
                  new WidgetSpec(2, WidgetKind.FLOAT, "rot_z", null, -6.2832f, 6.2832f, 0f, null),
                  new WidgetSpec(3, WidgetKind.FLOAT, "scale_x", null, 0.01f, 20f, 1f, null),
                  new WidgetSpec(3, WidgetKind.FLOAT, "scale_y", null, 0.01f, 20f, 1f, null),
                  new WidgetSpec(3, WidgetKind.FLOAT, "scale_z", null, 0.01f, 20f, 1f, null)),
              RuleGraphModel::evalMapping,
              null, null, null),

          // ---------------------------------------------------------------
          // 矢量运算(对标 Blender ShaderNodeVectorMath)
          //
          // 关键用途: dot/faceforward 判断朝向, length/distance 做距离衰减,
          // normalize 把方向归一, reflect/refract 做镜像与折射, snap/wrap 做格点化。
          // 在"体素建筑"里最常用的其实是 length(距中心衰减)与 dot(朝向因子的替身)。
          new NodeTypeDef("vector_math", "graph_editor.node.vector_math", "graph_editor.category.operations", CAT_OPERATIONS,
              List.of(
                  new PortDef("graph_editor.port.a", PortType.VECTOR),
                  new PortDef("graph_editor.port.b", PortType.VECTOR),
                  new PortDef("graph_editor.port.scale", PortType.NUMBER)),
              List.of(
                  new PortDef("graph_editor.port.result_vector", PortType.VECTOR),
                  new PortDef("graph_editor.port.result_value", PortType.NUMBER)),
              List.of(
                  new WidgetSpec(3, WidgetKind.COMBO, "operation",
                      new String[]{ "add", "subtract", "multiply", "divide", "multiply_add",
                          "cross_product", "project", "reflect", "refract", "faceforward",
                          "dot_product", "distance", "length", "normalize", "scale",
                          "absolute", "power", "sign", "minimum", "maximum", "round", "floor",
                          "ceil", "fraction", "modulo", "wrap", "snap", "sine", "cosine", "tangent" },
                      vecOpLabels())),
              RuleGraphModel::evalVectorMath,
              null, null, null),
          // ---------------------------------------------------------------
          // 噪声扩展：simplex / domain_warp / curl
          //
          // 三个都建立在 NoiseFunc 的 Java 实现上，且与 Rust 侧（预览批处理）
          // **逐位对应** —— 预览与体素放置必须得到同一组数值。
          // 轴向一律 Minecraft 语义（X 东西 / Y 高度 / Z 南北）。
          //
          // 端口与控件约定（对齐 perlin_noise / voronoi_noise / gabor_noise）：
          //   · 端口索引 = 控件行号；port0 = Vector，port1 = W，其后各自参数
          //   · 每个数值端口配一个 .withPort(n) 控件 —— 端口连接后控件自动隐藏
          //   · 属性类控件（dimensions / heat / noise_type）排在端口区之后

          // 单纯形噪声：perlin 的无方向性伪影版本（做石材/地形更自然）
          new NodeTypeDef("simplex_noise", "graph_editor.node.simplex_noise", "graph_editor.category.data", CAT_DATA,
              List.of(
                  new PortDef("graph_editor.port.vector", PortType.VECTOR),        // 0 Vector
                  new PortDef("graph_editor.port.w", PortType.NUMBER),             // 1 W
                  new PortDef("graph_editor.port.scale", PortType.NUMBER),         // 2 Scale
                  new PortDef("graph_editor.port.detail", PortType.NUMBER),        // 3 Detail
                  new PortDef("graph_editor.port.roughness", PortType.NUMBER),     // 4 Roughness
                  new PortDef("graph_editor.port.lacunarity", PortType.NUMBER)),   // 5 Lacunarity
              List.of(
                  new PortDef("graph_editor.port.fac", PortType.NUMBER),
                  new PortDef("graph_editor.port.color", PortType.VECTOR)),
              List.of(
                  // 端口默认值控件（与端口同行对齐，连接/端口不可用时隐藏）
                  new WidgetSpec(1, WidgetKind.FLOAT, "w_val", 0f).withPort(1),
                  new WidgetSpec(2, WidgetKind.FLOAT_SLIDER, "scale_val", -5f, 5f, 5f, "%.2f").withPort(2),
                  new WidgetSpec(3, WidgetKind.FLOAT_SLIDER, "detail_val", 0f, 15f, 4f, "%.1f").withPort(3),
                  new WidgetSpec(4, WidgetKind.FLOAT_SLIDER, "roughness_val", 0f, 1f, 0.5f, "%.2f").withPort(4),
                  new WidgetSpec(5, WidgetKind.FLOAT_SLIDER, "lacunarity_val", 0f, 10f, 2f, "%.2f").withPort(5),
                  // 属性控件（端口区下方）
                  new WidgetSpec(6, WidgetKind.COMBO, "dimensions",
                      new String[]{ "3", "1", "2", "4" },
                      new String[]{ "graph_editor.noise_dim.3d", "graph_editor.noise_dim.1d",
                          "graph_editor.noise_dim.2d", "graph_editor.noise_dim.4d" }, 0f),
                  new WidgetSpec(7, WidgetKind.BOOL, "heat", "graph_editor.heat", 0f)),
              (n, ins) -> {
                  int dim = dimOf(n);
                  double[] vec = vecInput(ins, 0);
                  double w = numInput(ins, 1, floatProp(n, "w_val", 0.0));
                  double scale = numInput(ins, 2, floatProp(n, "scale_val", 5.0));
                  double detail = numInput(ins, 3, floatProp(n, "detail_val", 4.0));
                  double roughness = numInput(ins, 4, floatProp(n, "roughness_val", 0.5));
                  double lacunarity = numInput(ins, 5, floatProp(n, "lacunarity_val", 2.0));
                  double[] p = noiseCoord(dim, vec, w);
                    double c0 = (dim == 1 ? w : (vec != null ? vec[0] : 0.0)) * scale;
                    double c1 = (dim <= 1 || vec == null ? 0.0 : vec[1]) * scale;
                    double c2 = (dim <= 2 || vec == null || vec.length <= 2 ? 0.0 : vec[2]) * scale;
                  for (int i = 0; i < dim; i++) p[i] *= scale;
                  // 分形叠加（与 fbm 同构，只是基础噪声换成 simplex）
                  double sum = 0.0, amp = 1.0, freq = 1.0, maxAmp = 0.0;
                  int oct = (int) Math.max(1, Math.min(12, Math.round(detail)));
                  for (int i = 0; i < oct; i++) {
                      long os = i * 0x9407A33844D96115L;
                      double v = NoiseFunc.simplexNoise(c0 * freq, c1 * freq, c2 * freq, os) * 0.5 + 0.5;
                      sum += v * amp;
                      maxAmp += amp;
                      amp *= roughness;
                      freq *= lacunarity;
                  }
                  double val = maxAmp == 0.0 ? 0.5 : sum / maxAmp;
                  return new Value[]{
                      Value.ok(PortType.NUMBER, val),
                      Value.ok(PortType.VECTOR, new double[]{ val, val, val })};
              },
              null, null, null),

          // 域扭曲：用噪声推扭坐标本身 —— 大理石/木纹/云彩/风化的核心手法
          new NodeTypeDef("warp_noise", "graph_editor.node.warp_noise", "graph_editor.category.data", CAT_DATA,
              List.of(
                  new PortDef("graph_editor.port.vector", PortType.VECTOR),        // 0 Vector
                  new PortDef("graph_editor.port.w", PortType.NUMBER),             // 1 W
                  new PortDef("graph_editor.port.frequency", PortType.NUMBER),     // 2 Frequency
                  new PortDef("graph_editor.port.strength", PortType.NUMBER),      // 3 Strength
                  new PortDef("graph_editor.port.scale", PortType.NUMBER)),        // 4 Scale
              List.of(new PortDef("graph_editor.port.vector", PortType.VECTOR)),
              List.of(
                  new WidgetSpec(1, WidgetKind.FLOAT, "w_val", 0f).withPort(1),
                  new WidgetSpec(2, WidgetKind.FLOAT_SLIDER, "frequency_val", 0.01f, 20f, 2f, "%.2f").withPort(2),
                  new WidgetSpec(3, WidgetKind.FLOAT_SLIDER, "strength_val", 0f, 4f, 0.8f, "%.2f").withPort(3),
                  new WidgetSpec(4, WidgetKind.FLOAT_SLIDER, "scale_val", -5f, 5f, 3f, "%.2f").withPort(4),
                  new WidgetSpec(5, WidgetKind.COMBO, "noise_type",
                      new String[]{ "perlin", "simplex", "white" },
                      new String[]{ "graph_editor.noise_base.perlin", "graph_editor.noise_base.simplex",
                          "graph_editor.noise_base.white" }, 0f),
                  new WidgetSpec(6, WidgetKind.COMBO, "dimensions",
                      new String[]{ "3", "1", "2", "4" },
                      new String[]{ "graph_editor.noise_dim.3d", "graph_editor.noise_dim.1d",
                          "graph_editor.noise_dim.2d", "graph_editor.noise_dim.4d" }, 0f),
                  new WidgetSpec(7, WidgetKind.BOOL, "heat", "graph_editor.heat", 0f)),
              (n, ins) -> {
                  int dim = dimOf(n);
                  double[] vec = vecInput(ins, 0);
                  double w = numInput(ins, 1, floatProp(n, "w_val", 0.0));
                  double freq = numInput(ins, 2, floatProp(n, "frequency_val", 2.0));
                  double strength = numInput(ins, 3, floatProp(n, "strength_val", 0.8));
                  double scale = numInput(ins, 4, floatProp(n, "scale_val", 3.0));
                  int nt = NoiseFunc.baseNoiseIndex(strProp(n, "noise_type", "perlin"));
                  double[] p = noiseCoord(dim, vec, w);
                  for (int i = 0; i < dim; i++) p[i] *= scale;
                  double q1 = dim >= 2 ? p[1] : 0.0;
                  double q2 = dim >= 3 ? p[2] : 0.0;   // 低维保护
                  double v = NoiseFunc.domainWarpNoise(p[0], q1, q2, 0L, nt, freq, strength);
                  return new Value[]{ Value.ok(PortType.VECTOR, new double[]{ v, v, v }) };
              },
              null, null, null),

          // 旋度噪声：归一化方向场 → 旋涡/卷曲/流体感（木纹涡旋、云层翻滚）
          new NodeTypeDef("curl_noise", "graph_editor.node.curl_noise", "graph_editor.category.data", CAT_DATA,
              List.of(
                  new PortDef("graph_editor.port.vector", PortType.VECTOR),        // 0 Vector
                  new PortDef("graph_editor.port.w", PortType.NUMBER),             // 1 W
                  new PortDef("graph_editor.port.frequency", PortType.NUMBER),     // 2 Frequency
                  new PortDef("graph_editor.port.scale", PortType.NUMBER)),        // 3 Scale
              List.of(
                  new PortDef("graph_editor.port.vector", PortType.VECTOR),
                  new PortDef("graph_editor.port.fac", PortType.NUMBER)),
              List.of(
                  new WidgetSpec(1, WidgetKind.FLOAT, "w_val", 0f).withPort(1),
                  new WidgetSpec(2, WidgetKind.FLOAT_SLIDER, "frequency_val", 0.01f, 20f, 2f, "%.2f").withPort(2),
                  new WidgetSpec(3, WidgetKind.FLOAT_SLIDER, "scale_val", -5f, 5f, 5f, "%.2f").withPort(3),
                  new WidgetSpec(4, WidgetKind.COMBO, "noise_type",
                      new String[]{ "perlin", "simplex", "white" },
                      new String[]{ "graph_editor.noise_base.perlin", "graph_editor.noise_base.simplex",
                          "graph_editor.noise_base.white" }, 0f),
                  new WidgetSpec(5, WidgetKind.COMBO, "dimensions",
                      new String[]{ "3", "1", "2", "4" },
                      new String[]{ "graph_editor.noise_dim.3d", "graph_editor.noise_dim.1d",
                          "graph_editor.noise_dim.2d", "graph_editor.noise_dim.4d" }, 0f),
                  new WidgetSpec(6, WidgetKind.BOOL, "heat", "graph_editor.heat", 0f)),
              (n, ins) -> {
                  int dim = dimOf(n);
                  double[] vec = vecInput(ins, 0);
                  double w = numInput(ins, 1, floatProp(n, "w_val", 0.0));
                  double freq = numInput(ins, 2, floatProp(n, "frequency_val", 2.0));
                  double scale = numInput(ins, 3, floatProp(n, "scale_val", 5.0));
                  int nt = NoiseFunc.baseNoiseIndex(strProp(n, "noise_type", "perlin"));
                  double[] p = noiseCoord(dim, vec, w);
                  for (int i = 0; i < dim; i++) p[i] *= scale;
                  double[] out3 = new double[3];
                  double q1 = dim >= 2 ? p[1] : 0.0;
                  double q2 = dim >= 3 ? p[2] : 0.0;   // 低维保护
                  NoiseFunc.curlNoise(p[0], q1, q2, 0L, nt, freq, out3);
                  return new Value[]{
                      Value.ok(PortType.VECTOR, out3),
                      Value.ok(PortType.NUMBER, out3[1] * 0.5 + 0.5)};
              },
              null, null, null),

        // 流场（LIC 流线）：沿 curl 噪声速度场双向积分，在固定白噪声纹理上做
        // Line Integral Convolution → 得到**沿流向的条纹**，即"多条独立流线"的观感。
        //
        // 与 curl_noise 的区别：curl_noise 只给**方向**（单位矢量、幅度恒 1、方向不可控）；
        // 本节点给**流线纹理**（有长度、有密度、有弯曲），是用户要的"流场"效果。
        //
        // 端口/控件约定完全对齐 perlin_noise：port0 = Vector，每个数值端口配 .withPort(n)
        // 控件（端口连接后自动隐藏），属性控件（noise_type/dimensions/seed/heat）排在端口区之后。
        // 端口 i ↔ widget row i：scale@1、frequency@2、strength@3、iterations@4、
        //                        inertia@5、jitter@6（属性从 row 7 起）
        //
        // ⚠️ eval 里的 floatProp 兜底默认必须与 WidgetSpec.defaultVal 逐一相同：
        //    GraphTools.addNode 不写默认值，两者不一致会让 AI 建图与 UI 显示不符。
        // ⚠️ 本节点必须同时出现在 RuleEvaluator.COORD_DEFAULT_TYPES 里，
        //    否则 Vector 不接线时坐标为 undef、整个节点在零向量上空转。
        new NodeTypeDef("flow_field_noise", "graph_editor.node.flow_field_noise", "graph_editor.category.data", CAT_DATA,
            List.of(
                new PortDef("graph_editor.port.vector", PortType.VECTOR),        // 0 坐标
                new PortDef("graph_editor.port.scale", PortType.NUMBER),         // 1 Scale
                new PortDef("graph_editor.port.frequency", PortType.NUMBER),     // 2 Frequency
                new PortDef("graph_editor.port.strength", PortType.NUMBER),      // 3 Strength
                new PortDef("graph_editor.port.iterations", PortType.NUMBER),    // 4 Iterations
                new PortDef("graph_editor.port.inertia", PortType.NUMBER),       // 5 Inertia
                new PortDef("graph_editor.port.jitter", PortType.NUMBER)),       // 6 Jitter
            List.of(
                new PortDef("graph_editor.port.fac", PortType.NUMBER),           // 0 流线强度(灰度预览)
                new PortDef("graph_editor.port.color", PortType.VECTOR)),        // 1 流动方向(remap 0..1)
            List.of(
                new WidgetSpec(1, WidgetKind.FLOAT_SLIDER, "scale_val", -5f, 5f, 5f, "%.2f").withPort(1),
                new WidgetSpec(2, WidgetKind.FLOAT_SLIDER, "frequency_val", 0.01f, 20f, 2f, "%.2f").withPort(2),
                new WidgetSpec(3, WidgetKind.FLOAT_SLIDER, "strength_val", 0f, 4f, 1f, "%.2f").withPort(3),
                new WidgetSpec(4, WidgetKind.FLOAT_SLIDER, "iterations_val", 1f, 128f, 48f, "%.0f").withPort(4),
                new WidgetSpec(5, WidgetKind.FLOAT_SLIDER, "inertia_val", 0f, 1f, 0.5f, "%.2f").withPort(5),
                new WidgetSpec(6, WidgetKind.FLOAT_SLIDER, "jitter_val", 0f, 1f, 0f, "%.2f").withPort(6),
                new WidgetSpec(7, WidgetKind.COMBO, "noise_type",
                    new String[]{ "perlin", "simplex", "white" },
                    new String[]{ "graph_editor.noise_base.perlin", "graph_editor.noise_base.simplex",
                        "graph_editor.noise_base.white" }, 0f),
                new WidgetSpec(8, WidgetKind.COMBO, "dimensions",
                    new String[]{ "3", "1", "2", "4" },
                    new String[]{ "graph_editor.noise_dim.3d", "graph_editor.noise_dim.1d",
                        "graph_editor.noise_dim.2d", "graph_editor.noise_dim.4d" }, 0f),
                new WidgetSpec(9, WidgetKind.INT, "seed_val", 0f),
                new WidgetSpec(10, WidgetKind.BOOL, "heat", "graph_editor.heat", 0f)),
            (n, ins) -> {
                int dim = dimOf(n);
                double[] vec = vecInput(ins, 0);
                double scale = numInput(ins, 1, floatProp(n, "scale_val", 5.0));
                double freq = numInput(ins, 2, floatProp(n, "frequency_val", 2.0));
                double strength = numInput(ins, 3, floatProp(n, "strength_val", 1.0));
                int k = (int) Math.round(numInput(ins, 4, floatProp(n, "iterations_val", 48.0)));
                double inertia = numInput(ins, 5, floatProp(n, "inertia_val", 0.5));
                int nt = NoiseFunc.baseNoiseIndex(strProp(n, "noise_type", "perlin"));
                int seed = intProp(n, "seed_val", 0);

                // ⚠️ 坐标映射必须与**预览**（Rust preview_flow_field）逐字一致，
                //    否则"预览看到的"与"实际放置出来的"不是同一个东西。
                //    约定（Minecraft 语义，切片取水平面）：
                //      元素 x → 世界 X；元素 y → **世界 Z**；高度轴 = 0.5*scale 固定。
                //    （scale 同时用于坐标缩放，故此处等价于把归一化坐标 (v0,v1) 当作 (X,Z)）
                double wx = vec != null && vec.length > 0 ? vec[0] : 0.0;
                double wy = vec != null && vec.length > 1 ? vec[1] : 0.0;
                double wz = vec != null && vec.length > 2 ? vec[2] : 0.0;

                // ★ 定标：让 LIC 的两个关键量都与 scale **解耦**。
                //
                // ★★ 定标：`scale` **只作用于噪声相位尺度**，不碰纹理映射与步长。
                //
                // 送进 flowLic 的坐标保持 uv ∈ [0,1)（不乘 scale）；
                // texFreq / step 固定（保证 LIC 的比例始终正确，不会退化成灰/噪声）；
                // 而噪声频率 = FLOW_PHASE_SCALE / scale：
                //   scale 大 → freq 小 → 噪声特征粗 → 流线**粗大**
                //   scale 小 → freq 大 → 噪声特征细 → 流线**细密**
                // 于是「缩放」是一个真正生效的参数，同时 LIC 永远处在健康比例上。
                //
                // 两次踩过的坑（根因都是量纲不一致，已由离线探针逐一定位）：
                //   ① step 随 scale 线性变化 → scale 小时流线几乎不动 → 整图灰
                //   ② 坐标用世界坐标（乘了 scale）而 texFreq=512/scale
                //      → step·texFreq ≫ 1，核内采样落在不相邻纹素 → 白噪声
                //   ③ （修 ①② 时过度修正）把 scale 完全剔除 → 参数成了死参数，用户报"缩放不起作用"
                double texFreq = FLOW_TEX_FREQ;
                double step = FLOW_TEX_STEP / texFreq;
                double licFreq = FLOW_PHASE_SCALE / Math.max(1e-3, scale);
                double[] dir = new double[3];
                double v = NoiseFunc.flowLic(wx, wy, wz, nt, licFreq, texFreq,
                    Math.max(1, Math.min(128, k)), step, seed, dir);
                return new Value[]{
                    Value.ok(PortType.NUMBER, clamp01(v * strength)),
                    Value.ok(PortType.VECTOR, new double[]{
                        dir[0] * 0.5 + 0.5, dir[1] * 0.5 + 0.5, dir[2] * 0.5 + 0.5})};
            },
            // 预览：优先走 Rust 批量并行通道（LIC 每点 2K+1 次 curlNoise，Java 逐点
            // 128² 要数秒，无法交互）。**preview 必须非 null** ——
            // NodeGraphPreview:375 的 `if (fn != null)` 不成立时 Rust 分支永远进不去，
            // 那正是 simplex/warp/curl 三个节点 Rust 预览沦为死代码的原因。
            (n, inputs) -> {
                double scale = snap(inputs, 1, floatProp(n, "scale_val", 5.0));
                double freq = snap(inputs, 2, floatProp(n, "frequency_val", 2.0));
                double strength = snap(inputs, 3, floatProp(n, "strength_val", 1.0));
                int k = (int) Math.round(snap(inputs, 4, floatProp(n, "iterations_val", 48.0)));
                double inertia = snap(inputs, 5, floatProp(n, "inertia_val", 0.5));
                double jitter = snap(inputs, 6, floatProp(n, "jitter_val", 0.0));
                int nt = NoiseFunc.baseNoiseIndex(strProp(n, "noise_type", "perlin"));
                int seed = intProp(n, "seed_val", 0);
                double vx = snap(inputs, 0, 0.0), vy = snap(inputs, 1, 0.0), vz = snap(inputs, 2, 0.0);
                boolean heat = boolProp(n, "heat", false);
                return flowPreview(scale, freq, strength, k, inertia, jitter, nt, seed,
                    vx, vy, vz, PREVIEW_SIZE, heat);
            },
            null, null),

        new NodeTypeDef("math", "graph_editor.node.math", "graph_editor.category.operations", CAT_OPERATIONS,
            List.of(
                new PortDef("graph_editor.port.a", PortType.NUMBER),
                new PortDef("graph_editor.port.b", PortType.NUMBER),
                new PortDef("graph_editor.port.c", PortType.NUMBER)),
            List.of(new PortDef("graph_editor.port.value", PortType.NUMBER)),
            List.of(
                new WidgetSpec(3, WidgetKind.COMBO, "operation",
                    new String[]{ "add", "subtract", "multiply", "divide", "multiply_add", "power",
                        "logarithm", "sqrt", "inverse_sqrt", "absolute", "exponent", "minimum",
                        "maximum", "less_than", "greater_than", "sign", "compare", "smooth_min",
                        "smooth_max", "round", "floor", "ceil", "trunc", "fraction", "modulo",
                        "floored_modulo", "wrap", "snap", "pingpong", "sine", "cosine", "tangent",
                        "arcsine", "arccosine", "arctangent", "arctan2", "sinh", "cosh", "tanh",
                        "radians", "degrees" },
                    new String[]{ "graph_editor.math_op.add", "graph_editor.math_op.subtract",
                        "graph_editor.math_op.multiply", "graph_editor.math_op.divide",
                        "graph_editor.math_op.multiply_add", "graph_editor.math_op.power",
                        "graph_editor.math_op.logarithm", "graph_editor.math_op.sqrt",
                        "graph_editor.math_op.inverse_sqrt", "graph_editor.math_op.absolute",
                        "graph_editor.math_op.exponent", "graph_editor.math_op.minimum",
                        "graph_editor.math_op.maximum", "graph_editor.math_op.less_than",
                        "graph_editor.math_op.greater_than", "graph_editor.math_op.sign",
                        "graph_editor.math_op.compare", "graph_editor.math_op.smooth_min",
                        "graph_editor.math_op.smooth_max", "graph_editor.math_op.round",
                        "graph_editor.math_op.floor", "graph_editor.math_op.ceil",
                        "graph_editor.math_op.trunc", "graph_editor.math_op.fraction",
                        "graph_editor.math_op.modulo", "graph_editor.math_op.floored_modulo",
                        "graph_editor.math_op.wrap", "graph_editor.math_op.snap",
                        "graph_editor.math_op.pingpong", "graph_editor.math_op.sine",
                        "graph_editor.math_op.cosine", "graph_editor.math_op.tangent",
                        "graph_editor.math_op.arcsine", "graph_editor.math_op.arccosine",
                        "graph_editor.math_op.arctangent", "graph_editor.math_op.arctan2",
                        "graph_editor.math_op.sinh", "graph_editor.math_op.cosh",
                        "graph_editor.math_op.tanh", "graph_editor.math_op.radians",
                        "graph_editor.math_op.degrees" }),
                new WidgetSpec(4, WidgetKind.BOOL, "clamp", "graph_editor.math_clamp", 0f)
            ),
            (n, ins) -> {
                String op = strProp(n, "operation", "add");
                double a = numInput(ins, 0, 0.5);
                double b = numInput(ins, 1, MathFunc.mathBinary(op) && !"add".equals(op) && !"subtract".equals(op) ? 1.0 : 0.5);
                double c = numInput(ins, 2, 0.0);
                double r = MathFunc.math(op, a, b, c);
                if (boolProp(n, "clamp", false)) r = Math.max(0.0, Math.min(1.0, r));
                return new Value[]{ Value.ok(PortType.NUMBER, r) };
            },
            null, null,
            (n, output, idx) -> {
                if (output) return true;
                String op = strProp(n, "operation", "add");
                return idx == 0 || (idx == 1 && !MathFunc.mathUnary(op)) || (idx == 2 && MathFunc.mathTernary(op));
            }),

        // 笔刷输出(终点节点): 值(高度场 [0,1]) + 颜色(着色) → 图中出现该节点时自动注册笔刷工具;
        // 无输出端口(消费端 BrushOutputTool 从输入连线解析上游源, 不在本节点求值)。
        new NodeTypeDef("brush_output", "graph_editor.node.brush_output", "graph_editor.category.output", CAT_OUTPUT,
            List.of(
                new PortDef("graph_editor.port.value", PortType.NUMBER),   // 0 值(高度场)
                new PortDef("graph_editor.port.color", PortType.VECTOR)),  // 1 颜色(着色)
            List.of()),

        // 手持方块输出(终点节点): **只有颜色**，不出形状。与 brush_output 并列、可共存。
        //   用颜色匹配出方块 → 导出成带 NBT 的方块 → 手持右键**单格**放置。
        // 没有 value 端口是**有意为之**：形状不由图决定，所以只消费颜色。
        // 堆叠玻璃的层数与方向来自右键点击面的法向，也不经过本节点。
        new NodeTypeDef("item_output", "graph_editor.node.item_output", "graph_editor.category.output", CAT_OUTPUT,
            List.of(
                new PortDef("graph_editor.port.color", PortType.VECTOR)),  // 0 颜色(着色)
            List.of())
    );

    /** ColorRamp 色标读取(缺失回退默认: 0 黑 → 1 白)。 */
    public static java.util.List<ColorFunc.RampStop> rampStops(RuleNode n) {
        Object o = n.props.get("stops");
        if (o instanceof java.util.List<?> list && !list.isEmpty() && list.get(0) instanceof ColorFunc.RampStop) {
            @SuppressWarnings("unchecked")
            java.util.List<ColorFunc.RampStop> stops = (java.util.List<ColorFunc.RampStop>) list;
            return stops;
        }
        java.util.List<ColorFunc.RampStop> def = new java.util.ArrayList<>();
        def.add(new ColorFunc.RampStop(0.0, 0.0, 0.0, 0.0, 1.0));
        def.add(new ColorFunc.RampStop(1.0, 1.0, 1.0, 1.0, 1.0));
        return def;
    }

    private static double[] rampEval(RuleNode n, double fac) {
        String interp = strProp(n, "interp", "linear");
        int ip = switch (interp) {
            case "ease" -> ColorFunc.RAMP_INTERP_EASE;
            case "constant" -> ColorFunc.RAMP_INTERP_CONSTANT;
            case "bspline" -> ColorFunc.RAMP_INTERP_BSPLINE;
            case "cardinal" -> ColorFunc.RAMP_INTERP_CARDINAL;
            default -> ColorFunc.RAMP_INTERP_LINEAR;
        };
        String mode = strProp(n, "color_mode", "rgb");
        int cm = "hsv".equals(mode) ? ColorFunc.RAMP_MODE_HSV
            : "hsl".equals(mode) ? ColorFunc.RAMP_MODE_HSL : ColorFunc.RAMP_MODE_RGB;
        return ColorFunc.rampEvaluate(rampStops(n), fac, ip, cm);
    }

    /** RGB Curves 通道控制点读取(0-2 = R/G/B, 3 = C 组合; 缺失回退恒等; 旧 2 维/3 通道数据自动迁移)。 */
    public static java.util.List<double[]> curvePts(RuleNode n, int channel) {
        Object o = n.props.get("curves");
        if (o instanceof java.util.List<?> list) {
            @SuppressWarnings("unchecked")
            java.util.List<java.util.List<double[]>> curves = (java.util.List<java.util.List<double[]>>) list;
            while (curves.size() <= channel) curves.add(defaultCurve());
            Object c = curves.get(channel);
            if (c instanceof java.util.List<?> pts && !pts.isEmpty() && pts.get(0) instanceof double[]) {
                @SuppressWarnings("unchecked")
                java.util.List<double[]> raw = (java.util.List<double[]>) pts;
                boolean migrated = false;
                java.util.List<double[]> out = new java.util.ArrayList<>(raw.size());
                for (int i = 0; i < raw.size(); i++) {
                    double[] p = raw.get(i);
                    if (p.length >= 7) {
                        out.add(p);
                    } else if (p.length >= 6) {
                        double[] np = new double[]{ p[0], p[1], p[2], p[3], p[4], p[5], 0.0 };
                        out.add(np);
                        migrated = true;
                    } else {
                        out.add(ColorFunc.autoHandles(raw, i));
                        migrated = true;
                    }
                }
                if (migrated) curves.set(channel, out);
                n.props.put("curves", curves);
                return out;
            }
            curves.set(channel, defaultCurve());
            n.props.put("curves", curves);
            return curves.get(channel);
        }
        java.util.List<java.util.List<double[]>> def = new java.util.ArrayList<>(4);
        for (int c = 0; c < 4; c++) def.add(defaultCurve());
        n.props.put("curves", def);
        return def.get(channel);
    }

    private static java.util.List<double[]> defaultCurve() {
        java.util.List<double[]> def = new java.util.ArrayList<>();
        def.add(new double[]{ 0.0, 0.0, -1.0 / 3.0, -1.0 / 3.0, 1.0 / 3.0, 1.0 / 3.0, 0.0 });
        def.add(new double[]{ 1.0, 1.0, 2.0 / 3.0, 2.0 / 3.0, 4.0 / 3.0, 4.0 / 3.0, 0.0 });
        return def;
    }

    // ==================================================================

    /** 未知节点占位定义(空库/旧图兼容: 渲染不崩溃, 求值失败)。 */
    private static final NodeTypeDef UNKNOWN = new NodeTypeDef(
        "unknown", "graph_editor.node.unknown", "graph_editor.category.data", 0xFF6B7280,
        List.of(), List.of());

    public static NodeTypeDef defOf(String type) {
        for (NodeTypeDef d : NODE_TYPES) if (d.id().equals(type)) return d;
        return UNKNOWN;
    }

    // ==================================================================
    // 通用辅助(求值/预览 lambda 共用, 纯 Java)
    // ==================================================================

    /** NUMBER 输入: 未连接/非数值时返回默认。BOOL 隐式转换(0/1); VECTOR 隐式转换(均值, Blender 语义)。 */
    // ==================================================================
    // 坐标域映射 / 矢量运算（对标 Blender Mapping 与 Vector Math）
    // ==================================================================

    /**
     * 坐标域映射：先缩放、再旋转、最后平移。
     *
     * <p><b>轴向统一为 Minecraft 语义</b>（此前按 Blender 的 Z-up 命名，与 MC 的 Y-up 冲突）：
     * <ul>
     *   <li>{@code loc_x} / {@code rot_x} → 世界 <b>X</b>（东西）</li>
     *   <li>{@code loc_y} / {@code rot_y} → 世界 <b>Y（高度）</b>；{@code rot_y} 就是"水平转个方向"</li>
     *   <li>{@code loc_z} / {@code rot_z} → 世界 <b>Z</b>（南北）</li>
     * </ul>
     *
     * <p>欧拉角按 <b>Y → X → Z</b> 施加（Y 相当于偏航/yaw，先转最直观；
     * 与 Blender 的 X→Y→Z 不同，但轴向语义现在是 MC 的，不会再有"rot_z 才是水平旋转"的困惑）。
     * 旋转单位为弧度。
     *
     * <p><b>两种输入的语义不同，必须区分</b>（这是本节点能否正确的关键）：
     * <ul>
     *   <li>输入是 {@link Value.Field}（标量路径，指向 position 等节点）→ <b>原样透传</b>。
     *       因为 Field 是对"上游输出在元素域的取值"的引用，其真实坐标只在
     *       {@code RuleEvaluator.evaluateForElement} 里被解析；此刻我手上没有坐标，
     *       若强行计算会得到 (0,0,0)，反而把位置信息毁掉。透传后仍保持字段语义。</li>
     *   <li>输入是真实 {@code double[]}（元素域路径）→ 就地变换。
     *       此时上游 position 已被求值器替换成该元素的真实坐标 {@code (X, Y, Z)}。</li>
     * </ul>
     */
    static Value[] evalMapping(RuleNode n, Value[] ins) {
        Value vin = ins.length > 0 ? ins[0] : null;
        if (vin != null && vin.data() instanceof Field) {
            return new Value[]{ vin };   // 字段: 保持引用语义（见上）
        }
        double[] vec = vecInput(ins, 0);
        if (vec == null) vec = new double[]{ 0, 0, 0 };
        // 端口只有 4 个（Vector, Location, Rotation, Scale），与 Blender 一致：
        // 每个变换参数端口连了线就用线的分量，否则用 3 个 props 控件。
        // 注意不能像标量节点那样按 7 个端口去 numInput —— 那会把 Rotation 误当 loc_y。
        double[] loc = new double[]{
            compOr(ins, 1, 0, floatProp(n, "loc_x", 0)),
            compOr(ins, 1, 1, floatProp(n, "loc_y", 0)),
            compOr(ins, 1, 2, floatProp(n, "loc_z", 0)) };
        double[] rot = new double[]{
            compOr(ins, 2, 0, floatProp(n, "rot_x", 0)),
            compOr(ins, 2, 1, floatProp(n, "rot_y", 0)),
            compOr(ins, 2, 2, floatProp(n, "rot_z", 0)) };
        double[] scl = new double[]{
            compOr(ins, 3, 0, floatProp(n, "scale_x", 1)),
            compOr(ins, 3, 1, floatProp(n, "scale_y", 1)),
            compOr(ins, 3, 2, floatProp(n, "scale_z", 1)) };

        // 1) 缩放 → 2) 旋转（Y→X→Z：Y 相当于偏航，先转最直观）→ 3) 平移
        double[] r = new double[]{ vec[0] * scl[0], vec[1] * scl[1], vec[2] * scl[2] };
        if (rot[1] != 0) r = rotateY(r, rot[1]);
        if (rot[0] != 0) r = rotateX(r, rot[0]);
        if (rot[2] != 0) r = rotateZ(r, rot[2]);
        // 3) 平移
        return new Value[]{ Value.ok(PortType.VECTOR,
            new double[]{ r[0] + loc[0], r[1] + loc[1], r[2] + loc[2] }) };
    }


    /**
     * 取某端口向量的第 {@code comp} 个分量；端口未连接（或不可用）时回退到控件值。
     *
     * <p>mapping 的三个变换端口都是 VECTOR（一个端口顶 3 个分量），
     * 所以不能直接用 {@code numInput} —— 它对向量取的是**平均值**，
     * 会把 x/y/z 三个不同的缩放揉成一个数。
     */
    private static double compOr(Value[] ins, int port, int comp, double def) {
        if (port >= ins.length) return def;
        Value v = ins[port];
        if (v == null || !v.defined()) return def;
        if (v.data() instanceof double[] vec) {
            return comp >= 0 && comp < vec.length ? vec[comp] : def;
        }
        if (v.data() instanceof Number num) return num.doubleValue();   // 标量广播
        return def;
    }

    /** 绕 X 轴旋转（右手系，弧度）。 */
    private static double[] rotateX(double[] v, double a) {
        double c = Math.cos(a), s = Math.sin(a);
        return new double[]{ v[0], v[1] * c - v[2] * s, v[1] * s + v[2] * c };
    }

    /** 绕 Y 轴旋转。 */
    private static double[] rotateY(double[] v, double a) {
        double c = Math.cos(a), s = Math.sin(a);
        return new double[]{ v[0] * c + v[2] * s, v[1], -v[0] * s + v[2] * c };
    }

    /** 绕 Z 轴旋转。 */
    private static double[] rotateZ(double[] v, double a) {
        double c = Math.cos(a), s = Math.sin(a);
        return new double[]{ v[0] * c - v[1] * s, v[0] * s + v[1] * c, v[2] };
    }

    /**
     * 矢量 / 标量运算（对标 Blender Vector Math）。
     *
     * <p>输出固定为 (Vector, Value) 两路，与 Blender 一致；
     * 不做运算的那一路给零值 —— 优于让端口"可用性随操作变化"，
     * 因为后者会让模型在连线时反复猜哪个端口可用。
     *
     * <p>{@code Field} 输入同样原样透传（与 mapping 同理）。
     */
    /** 矢量运算的操作名标签（控件上显示为中文；与 evalVectorMath 的 switch 一一对应）。 */
    private static String[] vecOpLabels() {
        String[] ops = { "add", "subtract", "multiply", "divide", "multiply_add",
            "cross_product", "project", "reflect", "refract", "faceforward",
            "dot_product", "distance", "length", "normalize", "scale",
            "absolute", "power", "sign", "minimum", "maximum", "round", "floor",
            "ceil", "fraction", "modulo", "wrap", "snap", "sine", "cosine", "tangent" };
        String[] out = new String[ops.length];
        for (int i = 0; i < ops.length; i++) out[i] = "graph_editor.vec_op." + ops[i];
        return out;
    }
    static Value[] evalVectorMath(RuleNode n, Value[] ins) {
        Value va = ins.length > 0 ? ins[0] : null;
        Value vb = ins.length > 1 ? ins[1] : null;
        if ((va != null && va.data() instanceof Field) || (vb != null && vb.data() instanceof Field)) {
            Value pass = (va != null && va.data() instanceof Field) ? va : vb;
            return new Value[]{ pass, Value.ok(PortType.NUMBER, 0.0) };
        }
        double[] a = vecInput(ins, 0);
        double[] b = vecInput(ins, 1);
        if (a == null) a = new double[]{ 0, 0, 0 };
        if (b == null) b = new double[]{ 0, 0, 0 };
        double s = numInput(ins, 2, 1.0);

        String op = strProp(n, "operation", "add");
        double[] vec = new double[]{ 0, 0, 0 };
        double val = 0;

        switch (op) {
            case "add" -> vec = new double[]{ a[0] + b[0], a[1] + b[1], a[2] + b[2] };
            case "subtract" -> vec = new double[]{ a[0] - b[0], a[1] - b[1], a[2] - b[2] };
            case "multiply" -> vec = new double[]{ a[0] * b[0], a[1] * b[1], a[2] * b[2] };
            case "divide" -> vec = new double[]{ safeDiv(a[0], b[0]), safeDiv(a[1], b[1]), safeDiv(a[2], b[2]) };
            case "multiply_add" -> vec = new double[]{
                a[0] + b[0] * s, a[1] + b[1] * s, a[2] + b[2] * s };
            case "cross_product" -> vec = new double[]{
                a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0] };
            case "dot_product" -> val = a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
            case "distance" -> val = Math.sqrt(sq(a[0] - b[0]) + sq(a[1] - b[1]) + sq(a[2] - b[2]));
            case "length" -> val = Math.sqrt(sq(a[0]) + sq(a[1]) + sq(a[2]));
            case "normalize" -> vec = normalize(a);
            case "scale" -> vec = new double[]{ a[0] * s, a[1] * s, a[2] * s };
            case "project" -> {
                double d = b[0] * b[0] + b[1] * b[1] + b[2] * b[2];
                double k = d == 0 ? 0 : (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) / d;
                vec = new double[]{ b[0] * k, b[1] * k, b[2] * k };
            }
            case "reflect" -> {
                double d = a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
                vec = new double[]{ a[0] - 2 * d * b[0], a[1] - 2 * d * b[1], a[2] - 2 * d * b[2] };
            }
            case "refract" -> {
                // Blender 语义: A 为入射方向、B 为法线、Scale 为折射率比
                double[] nrm = normalize(b);
                double dot = a[0] * nrm[0] + a[1] * nrm[1] + a[2] * nrm[2];
                double eta = s == 0 ? 1 : 1.0 / s;
                double k = 1.0 - eta * eta * (1.0 - dot * dot);
                if (k < 0) {
                    vec = new double[]{ 0, 0, 0 };
                } else {
                    double c = eta * dot + Math.sqrt(k);
                    vec = new double[]{ eta * a[0] - c * nrm[0], eta * a[1] - c * nrm[1], eta * a[2] - c * nrm[2] };
                }
            }
            case "faceforward" -> {
                // 对准参考方向: 以 B 为参考法线、Scale 为入射方向
                double[] in = normalize(new double[]{ s, 0, 0 });
                double dot = in[0] * b[0] + in[1] * b[1] + in[2] * b[2];
                vec = dot < 0 ? new double[]{ a[0], a[1], a[2] } : new double[]{ -a[0], -a[1], -a[2] };
            }
            case "absolute" -> vec = new double[]{ Math.abs(a[0]), Math.abs(a[1]), Math.abs(a[2]) };
            case "power" -> vec = new double[]{
                Math.pow(Math.abs(a[0]), b[0] == 0 ? 1 : b[0]),
                Math.pow(Math.abs(a[1]), b[1] == 0 ? 1 : b[1]),
                Math.pow(Math.abs(a[2]), b[2] == 0 ? 1 : b[2]) };
            case "sign" -> vec = new double[]{ Math.signum(a[0]), Math.signum(a[1]), Math.signum(a[2]) };
            case "minimum" -> vec = new double[]{
                Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.min(a[2], b[2]) };
            case "maximum" -> vec = new double[]{
                Math.max(a[0], b[0]), Math.max(a[1], b[1]), Math.max(a[2], b[2]) };
            case "round" -> vec = new double[]{
                Math.rint(a[0]), Math.rint(a[1]), Math.rint(a[2]) };
            case "floor" -> vec = new double[]{
                Math.floor(a[0]), Math.floor(a[1]), Math.floor(a[2]) };
            case "ceil" -> vec = new double[]{
                Math.ceil(a[0]), Math.ceil(a[1]), Math.ceil(a[2]) };
            case "fraction" -> vec = new double[]{ frac(a[0]), frac(a[1]), frac(a[2]) };
            case "modulo" -> vec = new double[]{
                mod(a[0], b[0]), mod(a[1], b[1]), mod(a[2], b[2]) };
            case "wrap" -> vec = new double[]{
                wrap(a[0], b[0]), wrap(a[1], b[1]), wrap(a[2], b[2]) };
            case "snap" -> vec = new double[]{
                snap(a[0], b[0]), snap(a[1], b[1]), snap(a[2], b[2]) };
            case "sine" -> vec = new double[]{
                Math.sin(a[0]), Math.sin(a[1]), Math.sin(a[2]) };
            case "cosine" -> vec = new double[]{
                Math.cos(a[0]), Math.cos(a[1]), Math.cos(a[2]) };
            case "tangent" -> vec = new double[]{
                Math.tan(a[0]), Math.tan(a[1]), Math.tan(a[2]) };
            default -> vec = new double[]{ a[0], a[1], a[2] };   // 未知操作: 原样通过
        }
        return new Value[]{
            Value.ok(PortType.VECTOR, vec),
            Value.ok(PortType.NUMBER, val) };
    }

    private static double sq(double x) { return x * x; }

    private static double safeDiv(double a, double b) { return b == 0 ? 0 : a / b; }

    /** 小数部分（Blender Fraction: 取 x - floor(x)，负数也落在 [0,1)）。 */
    private static double frac(double x) { return x - Math.floor(x); }

    /** Blender Modulo: 结果符号跟随除数。 */
    private static double mod(double a, double b) { return b == 0 ? 0 : a - b * Math.floor(a / b); }

    /** Blender Wrap: 在 [0, b) 内环绕。 */
    private static double wrap(double a, double b) {
        if (b <= 0) return a;
        double r = a - b * Math.floor(a / b);
        return r < 0 ? r + b : r;
    }

    /** Blender Snap: 就近取 b 的整数倍。 */
    private static double snap(double a, double b) {
        if (b == 0) return a;
        return Math.floor(a / b + 0.5) * b;
    }

    /** 归一化（零向量返回零，不产生 NaN）。 */
    private static double[] normalize(double[] v) {
        double len = Math.sqrt(sq(v[0]) + sq(v[1]) + sq(v[2]));
        if (len == 0) return new double[]{ 0, 0, 0 };
        return new double[]{ v[0] / len, v[1] / len, v[2] / len };
    }

    public static double numInput(Value[] ins, int idx, double def) {
        if (idx >= ins.length) return def;
        Value v = ins[idx];
        if (v != null && v.defined()) {
            if (v.data() instanceof Number num) return num.doubleValue();
            if (v.data() instanceof Boolean b) return b ? 1.0 : 0.0;
            if (v.data() instanceof double[] vec) {
                double s = 0;
                for (double d : vec) s += d;
                return vec.length > 0 ? s / vec.length : 0.0;
            }
        }
        return def;
    }

    /** VECTOR 输入: 未连接/非矢量时返回 null(调用方回退默认); NUMBER 隐式广播(Blender 语义)。 */
    public static double[] vecInput(Value[] ins, int idx) {
        if (idx >= ins.length) return null;
        Value v = ins[idx];
        if (v != null && v.defined()) {
            if (v.data() instanceof double[] vec) return vec;
            if (v.data() instanceof Number num) {
                double d = num.doubleValue();
                return new double[]{ d, d, d };
            }
        }
        return null;
    }

    /**
     * 动画覆写探针：该属性在当前帧是否被关键帧动画接管；未接管返回 {@code null}。
     *
     * <p><b>这是整个关键帧功能的接入点</b>：40 个节点的实现全部通过
     * {@link #intProp} / {@link #floatProp} / {@link #boolProp} 读参数，
     * 因此只要在这三个函数的最前面问一句，所有节点**零改动**就获得了动画能力。
     *
     * <p>为什么不做成"求值前把动画值写进 props"：那样需要保存/恢复原值，
     * 而 {@code evaluateGrid} 是**并行**的 —— 共享的 props 会被并发写坏。
     * 探针方案下求值期全程只读，天然并行安全。
     *
     * <p>开销：{@code AnimationData} 在无任何通道时立即返回 null，
     * 因此不含动画的图与改动前逐位一致；含动画时是一次哈希查询（并按帧缓存快照）。
     */
    private static Double animProp(RuleNode n, String key) {
        return com.morescript.tools.nodegraph.anim.AnimationData.get().sampleAnimated(n.id, key);
    }

    /**
     * 布尔属性读取。
     *
     * <p>动画覆写：布尔在通道里以 0/1 承载，故 {@code != 0} 即为真。
     */
    public static boolean boolProp(RuleNode n, String key, boolean def) {
        Double anim = animProp(n, key);
        if (anim != null) return anim != 0.0;
        Object o = n.props.get(key);
        return o instanceof Boolean b ? b : def;
    }

    /**
     * 整数属性读取。
     *
     * <p><b>null 守卫是性能关键，不是防御式编程</b>：props 缺键是**常态** ——
     * 新建节点（`GraphTools.addNode` / `NodeEditorWindow.addNodeAt`）不写默认值，
     * 控件只在用户真的拖过滑条时才写入。因此每个"没碰过的参数"在**每一次逐元素求值**里
     * 都会走到这里。缺了守卫就会走下面的 `catch`：`String.valueOf(null)` → `"null"`
     * → `parseInt` 抛 `NumberFormatException`（构造+填栈约 600~690ns）。
     * 实测 6 节点图单次 128² 重建抛 393,216 次异常，占总耗时 73%。
     *
     * <p>语义与原来**完全一致**：原实现在 o==null 时 `parseInt("null")` 抛异常 → 返回 def；
     * 现在直接返回 def，结果相同、少了异常开销。
     *
     * <p>动画覆写：整数通道以 double 承载，故四舍五入回整。
     */
    public static int intProp(RuleNode n, String key, int def) {
        Double anim = animProp(n, key);
        if (anim != null) return (int) Math.round(anim);
        Object o = n.props.get(key);
        if (o == null) return def;
        if (o instanceof Number num) return num.intValue();
        try { return Integer.parseInt(String.valueOf(o)); } catch (Exception e) { return def; }
    }

    /**
     * 浮点属性读取。null 守卫的理由同 {@link #intProp}（props 缺键是常态）。
     *
     * <p>实测：缺键读取 566.6ns → 3.0ns（189×）；6 节点图单次 128² 重建
     * 56.5ms → 14.9ms（3.8×，32 核并行）；单次分配 424MB → 59MB。
     *
     * <p>动画覆写：这是**最常用**的通道类型（滑条类参数都是浮点）。
     */
    public static double floatProp(RuleNode n, String key, double def) {
        Double anim = animProp(n, key);
        if (anim != null) return anim;
        Object o = n.props.get(key);
        if (o == null) return def;
        if (o instanceof Number num) return num.doubleValue();
        try { return Double.parseDouble(String.valueOf(o)); } catch (Exception e) { return def; }
    }

    /**
     * 字符串属性读取。**不参与动画**（关键帧承载的是数值；枚举/文本用阶跃切换成本高、
     * 收益低，故明确不支持 —— 见 {@code AnimationData} 的说明）。
     */
    public static String strProp(RuleNode n, String key, String def) {
        Object o = n.props.get(key);
        return o instanceof String s ? s : def;
    }

    /** 颜色属性读取: props 存 double[3](COLOR 控件写入); 缺失/类型不符回退默认。 */
    public static double[] colorProp(RuleNode n, String key, double[] def) {
        Object o = n.props.get(key);
        if (o instanceof double[] arr && arr.length >= 3) {
            return new double[]{ arr[0], arr[1], arr[2] };
        }
        if (o instanceof Number num) {
            double d = num.doubleValue();
            return new double[]{ d, d, d };
        }
        return def;
    }

    /** 噪声节点维度(1-4, 默认 3)。 */
    public static int dimOf(RuleNode n) {
        return switch (strProp(n, "dimensions", "3")) {
            case "1" -> 1;
            case "2" -> 2;
            case "4" -> 4;
            default -> 3;
        };
    }

    /** Voronoi feature 枚举映射(props 字符串 → NoiseFunc 常量)。 */
    public static int voronoiFeature(RuleNode n) {
        return switch (strProp(n, "feature", "f1")) {
            case "f2" -> NoiseFunc.VORONOI_FEATURE_F2;
            case "smooth_f1" -> NoiseFunc.VORONOI_FEATURE_SMOOTH_F1;
            case "distance_to_edge" -> NoiseFunc.VORONOI_FEATURE_DISTANCE_TO_EDGE;
            case "n_sphere_radius" -> NoiseFunc.VORONOI_FEATURE_N_SPHERE_RADIUS;
            default -> NoiseFunc.VORONOI_FEATURE_F1;
        };
    }

    /** Voronoi metric 枚举映射。 */
    public static int voronoiMetric(RuleNode n) {
        return switch (strProp(n, "metric", "euclidean")) {
            case "manhattan" -> NoiseFunc.VORONOI_METRIC_MANHATTAN;
            case "chebychev" -> NoiseFunc.VORONOI_METRIC_CHEBYCHEV;
            case "minkowski" -> NoiseFunc.VORONOI_METRIC_MINKOWSKI;
            default -> NoiseFunc.VORONOI_METRIC_EUCLIDEAN;
        };
    }

    /** Gradient 类型枚举映射(props 字符串 → NoiseFunc 常量)。 */
    public static int gradientType(RuleNode n) {
        return switch (strProp(n, "type", "linear")) {
            case "quadratic" -> NoiseFunc.GRADIENT_QUADRATIC;
            case "easing" -> NoiseFunc.GRADIENT_EASING;
            case "diagonal" -> NoiseFunc.GRADIENT_DIAGONAL;
            case "radial" -> NoiseFunc.GRADIENT_RADIAL;
            case "quadratic_sphere" -> NoiseFunc.GRADIENT_QUADRATIC_SPHERE;
            case "spherical" -> NoiseFunc.GRADIENT_SPHERICAL;
            default -> NoiseFunc.GRADIENT_LINEAR;
        };
    }

    /** Mix 混合模式枚举映射(props blend 字符串 → ColorFunc 常量, MA_RAMP 数值)。 */
    public static int mixBlend(RuleNode n) {
        return switch (strProp(n, "blend", "mix")) {
            case "add" -> ColorFunc.ADD;
            case "multiply" -> ColorFunc.MULT;
            case "subtract" -> ColorFunc.SUB;
            case "screen" -> ColorFunc.SCREEN;
            case "divide" -> ColorFunc.DIV;
            case "difference" -> ColorFunc.DIFF;
            case "darken" -> ColorFunc.DARK;
            case "lighten" -> ColorFunc.LIGHT;
            case "overlay" -> ColorFunc.OVERLAY;
            case "dodge" -> ColorFunc.DODGE;
            case "burn" -> ColorFunc.BURN;
            case "hue" -> ColorFunc.HUE;
            case "saturation" -> ColorFunc.SAT;
            case "value" -> ColorFunc.VAL;
            case "color" -> ColorFunc.COLOR;
            case "soft_light" -> ColorFunc.SOFT;
            case "linear_light" -> ColorFunc.LINEAR;
            case "exclusion" -> ColorFunc.EXCLUSION;
            default -> ColorFunc.BLEND;
        };
    }

    private static double clamp01(double v) {
        return v < 0.0 ? 0.0 : Math.min(v, 1.0);
    }

    private static double clamp(double lo, double v) {
        return v < lo ? lo : v;
    }

    /** 噪声坐标组装: 1D=W, 2D/3D=Vector 分量, 4D=Vector+W(未连接取 0)。 */
    public static double[] noiseCoord(int dim, double[] vec, double w) {
        double[] p = new double[dim];
        switch (dim) {
            case 1 -> p[0] = w;
            case 2 -> { p[0] = vec != null ? vec[0] : 0.0; p[1] = vec != null ? vec[1] : 0.0; }
            case 4 -> { p[0] = vec != null ? vec[0] : 0.0; p[1] = vec != null ? vec[1] : 0.0;
                        p[2] = vec != null ? vec[2] : 0.0; p[3] = w; }
            default -> { p[0] = vec != null ? vec[0] : 0.0; p[1] = vec != null ? vec[1] : 0.0;
                         p[2] = vec != null ? vec[2] : 0.0; }
        }
        return p;
    }

    /** 预览快照取值: 未连接(NaN)/越界回退默认。 */
    public static double snap(double[] inputs, int idx, double def) {
        return inputs == null || idx >= inputs.length || Double.isNaN(inputs[idx]) ? def : inputs[idx];
    }

    /** 热力色: 蓝(低) -> 青 -> 黄 -> 红(高)(HSV 色相旋转)。 */
    public static int heatColor(double t) {
        double h = 240.0 * (1.0 - t);
        double s = 1.0;
        double v = 0.35 + 0.65 * t;
        double c = v * s;
        double x = c * (1.0 - Math.abs((h / 60.0) % 2.0 - 1.0));
        double m = v - c;
        double r = 0, g = 0, b = 0;
        if (h < 60) { r = c; g = x; }
        else if (h < 120) { r = x; g = c; }
        else if (h < 180) { g = c; b = x; }
        else if (h < 240) { g = x; b = c; }
        else if (h < 300) { r = x; b = c; }
        else { r = c; b = x; }
        int ir = (int) Math.round((r + m) * 255), ig = (int) Math.round((g + m) * 255), ib = (int) Math.round((b + m) * 255);
        return 0xFF000000 | (ir << 16) | (ig << 8) | ib;
    }

    /** 灰度色。 */
    public static int grayColor(double t) {
        int v = (int) Math.round(t * 255);
        return 0xFF000000 | (v << 16) | (v << 8) | v;
    }

    // ==================================================================
    // 流场节点（flow_field_noise）的预览
    // ==================================================================

    /**
     * 流场预览：优先 Rust 并行批量，失败回退 Java 逐点。
     *
     * <p>为什么必须优先 Rust：LIC 每点要做 2K+1 次 curlNoise（K 默认 48 → 97 次，
     * 每次 curlNoise 内部又是 6 次噪声采样），Java 单线程跑 128² 要数秒，
     * 参数一拖就卡死。Rust 侧用 rayon 并行。
     *
     * <p>回退路径（Rust 加载失败/返回 null）用**降分辨率 + 降 K**，
     * 宁可糊一点也不要卡住编辑器。
     */
    static int[] flowPreview(double scale, double freq, double strength, int k,
                             double inertia, double jitter, int nt, int seed,
                             double vx, double vy, double vz, int size, boolean heat) {
        // 1) Rust 批量（快）
        try {
            double[] r = com.morescript.jni.NativeNoise.flowFieldBatch(FLOW_PREVIEW_KIND,
                new double[]{ scale, freq, strength, k, inertia, jitter, nt, seed, vx, vy, vz }, size);
            if (r != null && r.length == size * size) {
                int[] argb = new int[r.length];
                for (int i = 0; i < r.length; i++) {
                    double v = clamp01(r[i] * strength);
                    argb[i] = heat ? heatColor(v) : grayColor(v);
                }
                return argb;
            }
        } catch (Throwable ignored) {
            // 落到 Java 回退
        }
        // 2) Java 逐点回退（慢）：降分辨率 + 截断 K
        int fbSize = Math.min(size, 48);
        int fbK = Math.min(k, 16);
        int[] argb = new int[fbSize * fbSize];
        double[] dir = new double[3];
        // ⚠️ 与 Rust/主路径同一套定标：uv 域坐标 + 固定 texFreq/step + freq 随 scale 反比。
        double texFreq = FLOW_TEX_FREQ;
        double step = FLOW_TEX_STEP / texFreq;
        double licFreq = FLOW_PHASE_SCALE / Math.max(1e-3, scale);
        for (int py = 0; py < fbSize; py++) {
            for (int px = 0; px < fbSize; px++) {
                // 与 Rust preview_flow_field 逐字相同的映射（x–z 水平切片 + 归一化域）
                double ux = (px + 0.5) / fbSize + vx;
                double uy = 0.5 + vy;
                double uz = (py + 0.5) / fbSize + vz;
                double v = NoiseFunc.flowLic(ux, uy, uz, nt, licFreq, texFreq,
                    fbK, step, seed, dir);
                double vv = clamp01(v * strength);
                argb[py * fbSize + px] = heat ? heatColor(vv) : grayColor(vv);
            }
        }
        // 放大到请求尺寸（最近邻，够用）
        if (fbSize == size) return argb;
        int[] up = new int[size * size];
        for (int y = 0; y < size; y++) {
            int sy = y * fbSize / size;
            for (int x = 0; x < size; x++) {
                up[y * size + x] = argb[sy * fbSize + (x * fbSize / size)];
            }
        }
        return up;
    }

    private RuleGraphModel() {}
}
