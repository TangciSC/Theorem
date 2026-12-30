package com.morescript.tools.nodegraph;

import com.morescript.i18n.I18n;
import com.morescript.tools.nodegraph.anim.AnimationData;

import java.util.ArrayList;
import java.util.List;

/**
 * 节点图 ↔ 时间轴/动画系统的**桥接层**（整个 mod 里唯一同时认识两边的地方之一）。
 *
 * <h2>为什么要有这个类</h2>
 * 时间轴与动画系统要能复用到别的目标（舞台/时序系统：相机、灯光、场景状态），
 * 因此它们**不认识"节点"**。所有与节点相关的知识都收敛到这里，
 * 通过 {@link AnimationData} 上的钩子暴露给时间轴：
 * <ul>
 *   <li>{@link #installAll()} —— 注册通道命名器 + 可动画属性枚举器；</li>
 *   <li>{@link #animateAbleProperties()} —— 时间轴"新建通道"菜单的数据源。</li>
 * </ul>
 *
 * <p>时间轴只需要知道"有个 (targetId, propKey, 显示名)"三元组，
 * 不知道它是节点、灯还是相机。
 */
public final class NodeAnimBridge {

    private NodeAnimBridge() {}

    /** 一条可动画属性（给时间轴的"新建通道"菜单用）。 */
    public record AnimatableProp(int targetId, String propKey, String label) {}

    /** 注册全部钩子。由 {@code MoreScriptClient} 在初始化时调用一次。 */
    public static void installAll() {
        installChannelNamer();
        installAnimatableLister();
        installChannelCreator();
    }

    // ==================================================================
    // ① 通道命名：节点 id → "Perlin 噪声 · scale_val"
    // ==================================================================

    private static void installChannelNamer() {
        AnimationData.setChannelNamer((targetId, propKey) -> {
            RuleGraphModel.RuleNode n = findNode(targetId);
            if (n == null) return null;   // 交给回退规则（显示 #id，标出残留通道）
            return nodeTypeLabel(n.type) + " · " + propKey;
        });
    }

    // ==================================================================
    // ② 可动画属性枚举：给时间轴的"新建通道"菜单
    // ==================================================================

    private static void installAnimatableLister() {
        AnimationData.setAnimatableLister(NodeAnimBridge::animateAbleProperties);
    }

    private static List<AnimationData.Animatable> animateAbleProperties() {
        List<AnimationData.Animatable> out = new ArrayList<>();
        RuleGraphModel.RuleGraph g = NodeEditorWindow.peekGraph();
        if (g == null || g.nodes == null) return out;
        for (RuleGraphModel.RuleNode n : g.nodes) {
            RuleGraphModel.NodeTypeDef d = RuleGraphModel.defOf(n.type);
            if (d == null || d.widgets() == null) continue;
            String nodeLabel = nodeTypeLabel(n.type);
            for (RuleGraphModel.WidgetSpec ws : d.widgets()) {
                if (!isAnimatable(ws.kind())) continue;
                if (ws.propKey() == null || ws.propKey().isEmpty()) continue;
                // 已被动画的属性不再列出（避免重复建通道）
                if (AnimationData.get().channel(n.id, ws.propKey()) != null) continue;
                String propLabel = ws.labelKey() == null ? ws.propKey() : I18n.get(ws.labelKey());
                out.add(new AnimationData.Animatable(n.id, ws.propKey(),
                    nodeLabel + " · " + propLabel));
            }
        }
        return out;
    }

    /**
     * 哪些控件类型可以打关键帧。
     *
     * <p>只有承载数值的控件可以：INT / FLOAT / FLOAT_SLIDER / BOOL（布尔以 0/1 承载）。
     * COMBO / TEXT / COLOR / RAMP / CURVE **不支持** —— 它们不是标量，
     * 需要向量通道或离散切换语义，那是后续的事。
     */
    private static boolean isAnimatable(RuleGraphModel.WidgetKind kind) {
        return kind == RuleGraphModel.WidgetKind.INT
            || kind == RuleGraphModel.WidgetKind.FLOAT
            || kind == RuleGraphModel.WidgetKind.FLOAT_SLIDER
            || kind == RuleGraphModel.WidgetKind.BOOL;
    }

    // ==================================================================
    // ③ 建通道时的初值：从节点属性读当前值
    // ==================================================================

    private static void installChannelCreator() {
        AnimationData.setInitialValueProvider((targetId, propKey) -> {
            RuleGraphModel.RuleNode n = findNode(targetId);
            if (n == null) return null;
            RuleGraphModel.NodeTypeDef d = RuleGraphModel.defOf(n.type);
            if (d == null || d.widgets() == null) return null;
            for (RuleGraphModel.WidgetSpec ws : d.widgets()) {
                if (!propKey.equals(ws.propKey())) continue;
                return switch (ws.kind()) {
                    case BOOL -> RuleGraphModel.boolProp(n, propKey, ws.defaultVal() > 0f) ? 1.0 : 0.0;
                    case INT -> (double) RuleGraphModel.intProp(n, propKey, (int) ws.defaultVal());
                    default -> RuleGraphModel.floatProp(n, propKey, ws.defaultVal());
                };
            }
            return null;
        });
    }

    // ==================================================================
    // 工具
    // ==================================================================

    private static RuleGraphModel.RuleNode findNode(int id) {
        RuleGraphModel.RuleGraph g = NodeEditorWindow.peekGraph();
        if (g == null || g.nodes == null) return null;
        for (RuleGraphModel.RuleNode n : g.nodes) {
            if (n.id == id) return n;
        }
        return null;
    }

    /** 节点类型的显示名（i18n），查不到时回退类型 id。 */
    public static String nodeTypeLabel(String type) {
        if (type == null) return "?";
        for (RuleGraphModel.NodeTypeDef d : RuleGraphModel.NODE_TYPES) {
            if (d.id().equals(type)) {
                String key = d.titleKey();
                String label = key == null ? null : I18n.get(key);
                // i18n 缺键时 I18n.get 通常回退成键名本身，那种情况用类型 id 更可读
                return (label == null || label.isEmpty() || label.equals(key)) ? type : label;
            }
        }
        return type;
    }
}
