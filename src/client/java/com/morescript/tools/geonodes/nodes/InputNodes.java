package com.morescript.tools.geonodes.nodes;

import java.util.List;

import com.morescript.tools.geonodes.core.ExecContext;
import com.morescript.tools.geonodes.core.GeoNode;
import com.morescript.tools.geonodes.core.NodeDef;
import com.morescript.tools.geonodes.core.NodeOptions;
import com.morescript.tools.geonodes.core.PortDef;
import com.morescript.tools.geonodes.core.SocketType;
import com.morescript.tools.geonodes.core.SocketValue;

/**
 * 输入类节点（category: input）。
 *
 * <p>时间为唯一来源 {@link ExecContext#frame()}（FrameContext 由 UI 层从 Timeline 只读构造），
 * 节点自身不持有任何时钟/状态 → 同一帧重复求值逐位一致。
 */
public final class InputNodes {

    private InputNodes() {}

    /** 分类色（与 GeoNodeRegistry.CATEGORIES 的 input 一致）。 */
    private static final int COLOR_INPUT = 0xFF0EA5E9;

    /** MVP 节点清单：input 分类只有 scene_time。 */
    public static List<NodeDef> defs() {
        return List.of(sceneTime());
    }

    /**
     * `scene_time`（场景时间）：输出当前帧的秒数与浮点帧。
     *
     * <p>端口顺序 = [seconds, frame]（与架构文档 §7 一致；i18n: geonodes.port.seconds / .frame）。
     * 求值不做任何缓存：直接读 {@link ExecContext#frame()}，因此拖时间轴立刻生效。
     */
    public static NodeDef sceneTime() {
        return new NodeDef(
                "scene_time",
                "geonodes.node.scene_time",
                "geonodes.category.input",
                COLOR_INPUT,
                List.of(),
                List.of(
                        PortDef.out("seconds", "geonodes.port.seconds", SocketType.FLOAT),
                        PortDef.out("frame", "geonodes.port.frame", SocketType.FLOAT)),
                List.of(),
                (ctx, node, in) -> new SocketValue[]{
                        SocketValue.ofFloat((float) ctx.frame().seconds()),
                        SocketValue.ofFloat((float) ctx.frame().frame())},
                java.util.Set.of(NodeOptions.PREVIEWABLE));
    }
}
