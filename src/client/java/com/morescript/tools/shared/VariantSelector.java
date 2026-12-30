package com.morescript.tools.shared;

import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptConfig;
import imgui.moulberry92.ImGui;

/**
 * 方块变体选择器的**统一渲染入口**。
 *
 * <h2>为什么要有这个类</h2>
 * 统一之前，6 个工具各有各的变体 UI，差异五花八门：
 * <table border="1">
 *   <tr><th>工具</th><th>实现</th><th>折叠菜单</th><th>色板</th><th>受配置控制</th><th>文案</th></tr>
 *   <tr><td>ImportTool</td><td>手写 7 个 checkbox</td><td>✗</td><td>✗</td><td>✗</td><td>使用台阶</td></tr>
 *   <tr><td>AetherFlowTool</td><td>手写 7 个 checkbox</td><td>✗</td><td>✗</td><td>✗</td><td>使用台阶</td></tr>
 *   <tr><td>MagnetMode</td><td>手写 7 个 checkbox</td><td>✗</td><td>✗</td><td>✗</td><td>使用台阶</td></tr>
 *   <tr><td>ModellingTool</td><td>renderVariantToggles</td><td>✓</td><td>✓</td><td>✓</td><td>台阶</td></tr>
 *   <tr><td>ShapeTool</td><td>renderVariantToggles</td><td>✓</td><td>✓</td><td>✓</td><td>台阶</td></tr>
 *   <tr><td>MimicBrush</td><td>自写 20 族选择器</td><td>✓(默认展开)</td><td>✓</td><td>✓</td><td>全块/半砖…</td></tr>
 * </table>
 *
 * <p>现在全部走这里。两条路径的区别只有一个：**有没有色板**。
 * <ul>
 *   <li>{@link #render} —— 只切变体开关。给那些"生成变体但不自选方块"的工具
 *       （{@code AetherFlowTool} / {@code MagnetMode}：它们按变体生成，不挑具体方块）。</li>
 *   <li>{@link #renderWithPalette} —— 开关 + 色板。给有方块调色板的工具
 *       （{@code ImportTool} / {@code ModellingTool} / {@code ShapeTool}）。</li>
 * </ul>
 *
 * <p>两条路径共用同一个折叠菜单与配置开关，所以观感、默认状态、文案完全一致。
 *
 * <h2>id 隔离（易错点）</h2>
 * 折叠菜单的展开状态与槽位控件的 ImGui id 由 {@code idSuffix} 区分。
 * <b>每个工具必须传自己唯一的 id</b> —— 传同一个 id 会让所有工具的折叠状态互相联动
 * （在 A 工具展开，切到 B 工具发现它也展开着）。
 */
public final class VariantSelector {

    private VariantSelector() {}


    /**
     * 渲染变体选择区（**带**色板）。
     *
     * <p>色板在开关之上：先用颜色快速把已勾选的槽位换成最接近该颜色的方块，
     * 再逐个槽位勾选/取消。语义见 {@code BlockPalette.renderSwatch}。
     *
     * @param idSuffix 本工具的唯一 id，不可为空
     * @param variants 变体开关状态，就地修改
     * @param palette  本工具的方块调色板（色板 + 槽位方块选择器）
     */
    public static void renderWithPalette(String idSuffix, VariantOptions variants, BlockPalette palette) {
        renderWithPalette(idSuffix, variants, palette, null);
    }

    /**
     * 渲染变体选择区，并允许调用方在**展开区域内部**插入自己的内容。
     *
     * <p>用于 {@code ModellingTool} / {@code ShapeTool}：它们希望在变体区内
     * 额外显示"工具预设"控件。把内容放在展开区内部（而非外面）是有意的 ——
     * 折叠时整块隐藏，与其他工具收起时的观感一致。
     *
     * @param idSuffix  本工具的唯一 id，不可为空
     * @param variants  变体开关状态，就地修改
     * @param palette   本工具的方块调色板
     * @param extraContent 展开时在槽位控件**之前**渲染的内容，可为 {@code null}
     */
    public static void renderWithPalette(String idSuffix, VariantOptions variants,
                                         BlockPalette palette, Runnable extraContent) {
        if (!MoreScriptConfig.isUiShowVariant()) return;
        if (!ImGui.collapsingHeader(I18n.get("tool.common.variant_select") + "##" + idSuffix)) return;
        ImGui.separator();
        if (extraContent != null) {
            extraContent.run();
            ImGui.separator();
        }
        boolean[] toggles = variants.toToggleArray();
        palette.renderImGui(idSuffix, toggles);
        variants.fromToggleArray(toggles);
    }

    /**
     * 渲染变体选择的**外层容器**，内容由调用方提供。
     *
     * <p>用于内容形态与 7 类变体开关不同的工具 —— 目前是 {@code MimicBrush}
     * （它的 20 个方块族选择器是另一套语义，未与变体开关合并），
     * 但折叠菜单、配置开关、文案仍应与其它工具一致。
     *
     * @param idSuffix 本工具的唯一 id，不可为空
     * @param content  展开时渲染的内容
     */
    public static void renderSection(String idSuffix, Runnable content) {
        if (!MoreScriptConfig.isUiShowVariant()) return;
        if (!ImGui.collapsingHeader(I18n.get("tool.common.variant_select") + "##" + idSuffix)) return;
        ImGui.separator();
        content.run();
    }

}
