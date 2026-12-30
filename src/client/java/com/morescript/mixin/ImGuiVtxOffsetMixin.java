package com.morescript.mixin;

import com.moulberry.axiom.editor.CustomImGuiImplB3D;
import com.morescript.MoreScript;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.flag.ImGuiBackendFlags;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 修复 ImGui「16-bit 顶点索引」断言崩溃。
 *
 * <h2>症状</h2>
 * <pre>
 * Dear ImGui Assertion Failed:
 *   draw_list-&gt;_VtxCurrentIdx &lt; (1 &lt;&lt; 16)
 *   &amp;&amp; "Too many vertices in ImDrawList using 16-bit indices."
 * Assertion Located At: imgui_draw.cpp:2308
 *   at imgui.moulberry92.ImGui.render(ImGui.java:258)
 *   at com.moulberry.axiom.editor.EditorUI.drawOverlayInternal(EditorUI.java:1763)
 * </pre>
 * 当 UI 内容较多（节点图画布、大量窗口）时，单个 {@code ImDrawList} 的顶点数
 * 超过 65535（16-bit 索引上限），ImGui 直接 native 断言崩溃。
 *
 * <h2>根因</h2>
 * Dear ImGui 在 {@code NewFrame()} 里按 backend 能力决定 draw list 是否能突破该上限：
 * <pre>
 * draw_list-&gt;Flags = (io.BackendFlags &amp; ImGuiBackendFlags_RendererHasVtxOffset)
 *                  ? ImDrawListFlags_AllowVtxOffset : 0;
 * </pre>
 * 经字节码核实，Axiom 的两个渲染后端 <b>都完整实现了 32-bit 偏移读取</b>：
 * <pre>
 * CustomImGuiImplGl3: ImDrawData.getCmdListCmdBufferVtxOffset / IdxOffset
 * CustomImGuiImplB3D: ImDrawData.getCmdListCmdBufferVtxOffset / IdxOffset
 * </pre>
 * 但 <b>没有声明 {@code RendererHasVtxOffset}</b>，于是 ImGui 不给 draw list 开
 * {@code AllowVtxOffset}，顶点一超限就断言。
 *
 * <h2>修复</h2>
 * 在 backend 初始化完成后补上该 flag（{@code RendererHasVtxOffset == 8}，
 * 与 {@code ImDrawListFlags.AllowVtxOffset == 8} 对应）。
 * 必须在 {@code ImGui.newFrame()} 之前设置才生效 —— {@code init()} 只在启动时调用一次，
 * 之后每一帧的 {@code NewFrame()} 都会按新 flag 分配 draw list，满足时序要求。
 *
 * <p>因为 backend 本身已在读 VtxOffset，这里只是补齐声明，渲染路径是 Axiom 既有的，
 * 不会引入新的渲染逻辑。26.2 使用 {@link CustomImGuiImplB3D}（基于 blaze3d GpuBuffer）。
 */
@Mixin(value = CustomImGuiImplB3D.class, remap = false)
public abstract class ImGuiVtxOffsetMixin {

    @Inject(method = "init", at = @At("TAIL"), remap = false)
    private void morescript$enableVtxOffset(CallbackInfo ci) {
        ImGui.getIO().addBackendFlags(ImGuiBackendFlags.RendererHasVtxOffset);
        MoreScript.LOGGER.info("[MoreScript] ImGui RendererHasVtxOffset enabled, backendFlags={}",
            ImGui.getIO().getBackendFlags());
    }
}
