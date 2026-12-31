package com.theorem.mixin;

import com.moulberry.axiom.editor.EditorUI;
import com.theorem.ide.TheoremConfig;
import com.theorem.ide.TheoremIDE;
import com.theorem.ide.ConfigScreen;
import com.theorem.ide.ThemeTestWindow;
import com.theorem.mcp.McpStatusWindow;
import com.theorem.tools.timeline.TimelineWindow;
import com.theorem.ui.TheoremTheme;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = EditorUI.class, remap = false)
public class EditorUIRenderMixin {

    @Inject(method = "drawOverlayInternal", at = @At(value = "INVOKE", target = "Limgui/moulberry92/ImGui;render()V", ordinal = 1, shift = At.Shift.BEFORE), remap = false)
    private static void beforeSecondImGuiRender(CallbackInfo ci) {
        // Theorem 的视觉作用域：把 DCC 主题的度量与层级色压进 ImGui 样式栈，
        // 只影响下面这些 Theorem 窗口，不动宿主 Axiom 的外观。
        // 必须在 newFrame() 之后、且 push/pop 严格配对 —— 此处位于
        // Axiom 第二次 ImGui.render() 之前，帧上下文成立。
        //
        // 主题模式处理（三级）：
        //   跟随宿主   → 不压作用域，并在切换的那一刻还原 Axiom 主题
        //   DCC 全局   → 一次性把 DCC 样式写进全局（含 Axiom 界面）+ 仍然压作用域
        //   DCC 仅自己 → 只压作用域，不碰 Axiom
        //
        // 必须放在**本帧渲染之前**：ImGui 的颜色是在提交图元那一刻解析并烘焙进顶点的，
        // 所以全局样式改晚了，本帧已提交的窗口不会变（症状是"要等一帧才生效"，
        // 在快速切换时看起来像没生效）。
        if (TheoremConfig.consumeThemeApplyRequest()) {
            if (TheoremConfig.isThemeGlobal()) {
                TheoremTheme.applyGlobal();
            } else {
                // 从全局切走时必须还原，否则 Axiom 界面会一直留着 DCC 配色。
                // 作用域模式不需要还原（它本来就没写过全局样式），但幂等调用无害。
                TheoremTheme.restoreHostTheme();
            }
        }

        // 作用域：全局模式下也保留 —— 它保证 Theorem 窗口的度量在 Axiom
        // 中途改动样式（例如用户打开样式编辑器）时仍然正确。
        boolean themed = TheoremConfig.isUseTheoremTheme();
        if (themed) {
            TheoremTheme.pushScoped();
        }
        try {
            TheoremIDE.render();
            ConfigScreen.render();
            McpStatusWindow.render();
            // 主题测试页：与其它顶层窗口平级（顶层窗口不得嵌套在别的 begin/end 之内）
            ThemeTestWindow.render();
            com.theorem.client.ModContext.INSTANCE.assemblageWindow.render();
            com.theorem.client.ModContext.INSTANCE.nodeEditorWindow.render();
            // 几何节点编辑器（独立新系统，与其它顶层窗口平级；不得嵌套在别的 begin/end 内）
            com.theorem.client.ModContext.INSTANCE.geoNodeEditorWindow.render();
            // 场景时间轴（独立窗口、独立模块 tools.timeline）：帧驱动消费者按需重算
            TimelineWindow.render();
            // 色带生成器：入口暂时隐去（见 ColorBandWindow.ENABLED 的说明）
            if (com.theorem.tools.colorband.ColorBandWindow.ENABLED) {
                com.theorem.tools.colorband.ColorBandWindow.render();
            }
            // 杂项操作：快速铺斗拱 / 视错觉建筑（顶层窗口，不得嵌套在别的 begin/end 内）
            com.theorem.misc.dougong.DougongWindow.render();
            if (com.theorem.misc.illusion.IllusionWindow.ENABLED) {
                com.theorem.misc.illusion.IllusionWindow.render();
            }
            // 杂项操作：方块展示体变换测试（暂时隐去，见 BlockDisplayTestWindow.ENABLED）
            if (com.theorem.misc.display.BlockDisplayTestWindow.ENABLED) {
                com.theorem.misc.display.BlockDisplayTestWindow.render();
            }
        } finally {
            // finally 而非顺序调用：任一窗口渲染抛异常时若漏掉 pop，
            // 样式栈会永久多出 12 项 style var + 16 项颜色 + 一批被直写的度量，
            // 之后宿主界面全部串色，且极难定位。
            // 另外 TheoremTheme 自带"禁止嵌套"守卫：这里漏了 pop，下一帧就会直接抛异常报出来，
            // 而不是安静地把宿主样式弄坏。
            if (themed) {
                TheoremTheme.popScoped();
            }
        }
    }
}
