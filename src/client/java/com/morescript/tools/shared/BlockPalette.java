package com.morescript.tools.shared;

import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptConfig;
import com.morescript.ui.ImGuiSafe;
import com.moulberry.axiom.custom_blocks.CustomBlockState;
import com.moulberry.axiom.custom_blocks.ServerCustomBlocks;
import com.moulberry.axiom.editor.EditorUI;
import com.moulberry.axiom.editor.ImGuiHelper;
import com.moulberry.axiom.editor.widgets.BlockStateWidget;
import com.moulberry.axiom.editor.widgets.SelectBlockWidget;
import com.moulberry.axiom.i18n.AxiomI18n;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.state.properties.Property;

import imgui.moulberry92.ImGui;

/**
 * Per-tool block palette: one slot per geometry category produced by the
 * voxelization engine. Users may put any block into any slot; orientation and
 * shape properties from the engine's geometry state are copied best-effort
 * onto the chosen block (same Property instance = copy, otherwise skipped).
 */
public final class BlockPalette {

    public static final int SLOT_FULL = 0;
    public static final int SLOT_SLAB = 1;
    public static final int SLOT_STAIR = 2;
    public static final int SLOT_TRAPDOOR = 3;
    public static final int SLOT_PISTON = 4;
    public static final int SLOT_WALL = 5;
    public static final int SLOT_PANE = 6;
    public static final int SLOT_DAYLIGHT_DETECTOR = 7;
    public static final int SLOT_COUNT = 8;

    private static final Block[] DEFAULT_BLOCKS = {
        Blocks.STONE, Blocks.STONE_SLAB, Blocks.STONE_STAIRS, Blocks.IRON_TRAPDOOR,
        Blocks.PISTON, Blocks.ANDESITE_WALL, Blocks.STAINED_GLASS_PANE.asList().get(net.minecraft.world.item.DyeColor.LIGHT_GRAY.ordinal()),
        Blocks.DAYLIGHT_DETECTOR
    };

    /**
     * 槽位文案 i18n key。
     *
     * <p>{@code SLOT_FULL} 没有对应的变体类别（它是"全块"，永远在），所以单独写；
     * 其余 7 个**从 {@link VariantKind} 派生** —— 此前这里是手写数组，
     * 与 {@code VariantOptions} 的位序靠"顺序一致"维系，改一处漏一处就会让
     * 文案与勾选框错位（勾"台阶"显示"楼梯"标签）。
     */
    private static final String[] SLOT_I18N_KEYS = buildSlotI18nKeys();

    private static String[] buildSlotI18nKeys() {
        String[] keys = new String[SLOT_COUNT];
        keys[SLOT_FULL] = "tool.palette.slot_full";
        for (VariantKind k : VariantKind.ALL_KINDS) {
            keys[k.slot()] = k.i18nKey();
        }
        return keys;
    }

    private static final String NBT_KEY = "morescript_palette";
    /** 色板在 NBT 里的键（进工具预设快照，随预设一起存取）。 */
    private static final String NBT_SWATCH_KEY = "morescript_swatch";

    private final BlockStateWidget[] widgets = new BlockStateWidget[SLOT_COUNT];
    private final SelectBlockWidget[] selectors = new SelectBlockWidget[SLOT_COUNT];

    /**
     * 族网格：**所有变体选择器共用的同一个渲染组件**
     * （{@code MimicBrush} 的 20 族也走它，只是族的数量与标签不同）。
     */
    private VariantFamilyGrid variantGrid;

    /** 色板本地值（0-1）；改动后写回 {@link MoreScriptConfig} 的 JSON 以便跨会话保留。 */
    private final float[] swatchRgb = { 0.5f, 0.5f, 0.5f };
    /** 写盘节流：拖动色板时每帧都序列化整个配置会卡，故等停手后再落盘。 */
    private int swatchSaveFrame = Integer.MIN_VALUE;
    /** 有改动尚未落盘（内存里已是新值，只差写文件）。 */
    private boolean swatchPendingSave;
    /**
     * 上一次写进 NBT 的色板值。
     *
     * <p>用来判断"色板是否被用户改过而 NBT 还是旧的"：
     * 工具切换可能重读工具 NBT，若无条件恢复就会把用户刚调的颜色拉回旧值。
     */
    private int swatchNbtRgb = -1;

    /** 超过这么多帧没有新改动就把色板写进 JSON（约 0.5 秒 @60fps）。 */
    private static final int SWATCH_SAVE_DELAY_FRAMES = 30;

    public BlockPalette() {
        for (int i = 0; i < SLOT_COUNT; i++) {
            widgets[i] = new BlockStateWidget(DEFAULT_BLOCKS[i]);
            selectors[i] = new SelectBlockWidget(true);
        }
        // 族网格：本类的 8 个槽位（全块 + 7 类变体）走与 MimicBrush 20 族**同一个**渲染循环
        VariantFamilyGrid.Family[] fams = new VariantFamilyGrid.Family[SLOT_COUNT];
        for (int i = 0; i < SLOT_COUNT; i++) fams[i] = familyOf(i);
        variantGrid = new VariantFamilyGrid(fams);
        // 初值取 JSON 配置：色板是全局共享的，新建工具实例时直接继承上次的颜色
        syncSwatchFromConfig();
    }

    /**
     * 从 JSON 配置把色板读进本地值（构造时调用）。
     *
     * <p>只改数值、不触发匹配（{@code silentLoad} 会同步变化检测快照），
     * 因此新建工具实例不会覆盖用户手选的方块。
     */
    /**
     * 构造时把色板读进本地值。
     *
     * <p><b>只改数值、不触发匹配</b>（`silentLoad` 会同步变化检测快照），
     * 因此新建工具实例不会覆盖用户手选的方块。
     *
     * <p><b>为何不是无条件读配置</b>：工具实例可能在任何时刻被新建
     * （工具切换、预设加载…）。若每次构造都用 JSON 里的值覆盖，
     * 就会把用户刚调好的颜色**拉回旧值** —— 这正是"颜色无法修改"的成因之一。
     * 故只在共享色板**尚未初始化**时读配置，之后一律以共享值为准。
     */
    private void syncSwatchFromConfig() {
        VariantColorSwatch sw = VariantColorSwatch.shared();
        if (sw.isUninitialised()) {
            sw.silentLoad(VariantColorSwatch.packRgb(
                MoreScriptConfig.getVariantSwatchR(),
                MoreScriptConfig.getVariantSwatchG(),
                MoreScriptConfig.getVariantSwatchB()));
        }
        // 本地数组跟随共享色板（数值一致，不产生"修改"）
        silentLoadSwatch(sw.rgb());
    }

    /**
     * 把本地 RGB 值写进共享色板，**不**触发匹配。
     *
     * <p>用途有二：构造时从配置初始化；NBT（工具预设）读入时同步显示值。
     * 二者都必须"静默"——否则切换预设就会覆盖用户手选的方块，
     * 违反"没动色板就不改方块"的约定。
     */
    public void silentLoadSwatch(int packedRgb) {
        swatchRgb[0] = ((packedRgb >> 16) & 0xFF) / 255f;
        swatchRgb[1] = ((packedRgb >> 8) & 0xFF) / 255f;
        swatchRgb[2] = (packedRgb & 0xFF) / 255f;
        VariantColorSwatch.shared().silentLoad(packedRgb);
    }

    /**
     * 按共享色板的当前值刷新本地 RGB（供"清除 / 重置"按钮使用）。
     *
     * <p>不能回读 {@link MoreScriptConfig}：那里可能还是节流前的旧值。
     */
    /** 与共享色板对齐本地显示值（供复用色板的工具调用）。 */
    public void pullSwatchFromShared() {
        silentLoadSwatch(VariantColorSwatch.shared().rgb());
    }

    public static int slotForType(int ty) {
        if (ty == VoxelBlockStates.TYPE_DAYLIGHT_DETECTOR) return SLOT_DAYLIGHT_DETECTOR;
        if (ty >= VoxelBlockStates.PANE_START) return SLOT_PANE;
        if (ty >= VoxelBlockStates.WALL_START) return SLOT_WALL;
        if (ty >= VoxelBlockStates.PISTON_START) return SLOT_PISTON;
        if (ty >= VoxelBlockStates.TRAPDOOR_START) return SLOT_TRAPDOOR;
        if (ty >= VoxelBlockStates.STAIR_START) return SLOT_STAIR;
        if (ty >= VoxelBlockStates.SLAB_START) return SLOT_SLAB;
        return SLOT_FULL;
    }

    private BlockState slotState(int slot) {
        try {
            CustomBlockState cbs = widgets[slot].getBlockState();
            if (cbs != null) return cbs.getVanillaState();
        } catch (Exception ignored) {}
        return DEFAULT_BLOCKS[slot].defaultBlockState();
    }

    /**
     * Resolve a variant type ID to the final BlockState: take the engine's
     * geometry state, then re-target onto the user's slot block, copying every
     * shared property (facing, half, shape, open, type, ...).
     */
    public BlockState resolve(int ty) {
        BlockState geo = VoxelBlockStates.lookup(ty);
        int slot = slotForType(ty);
        BlockState user = slotState(slot);
        if (user.getBlock() == geo.getBlock()) return geo;
        return copyProperties(geo, user);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static BlockState copyProperties(BlockState from, BlockState to) {
        BlockState result = to;
        for (Property<?> prop : from.getProperties()) {
            if (result.hasProperty(prop)) {
                try {
                    result = result.setValue((Property) prop, (Comparable) from.getValue(prop));
                } catch (Exception ignored) {}
            }
        }
        return result;
    }

    public void renderImGui(String idSuffix, boolean[] toggles) {
        // 色板 + 族网格。族网格（{@link VariantFamilyGrid}）是**所有变体选择器共用的同一个组件**
        // —— MimicBrush 的 20 族也走它，所以两边布局/间距/交互必然一致，而不是"长得像"。
        renderSwatch(idSuffix, () -> applySwatch(toggles));
        variantGrid.render(toggles);
    }

    /**
     * 槽位 → {@link VariantFamilyGrid.Family} 的适配。
     *
     * <p>槽位 0（全块）没有对应变体位 → 用 {@code alwaysOn}（不画勾选框），
     * 与旧实现里的 {@code if (i > 0 && ...)} 判断等价。
     */
    private VariantFamilyGrid.Family familyOf(int slot) {
        String key = SLOT_I18N_KEYS[slot];
        int id = 7000 + slot;
        SelectBlockWidget sel = selectors[slot];
        VariantFamilyGrid.Stater st = new VariantFamilyGrid.Stater() {
            @Override public CustomBlockState get() { return widgets[slot].getBlockState(); }
            @Override public void set(CustomBlockState s) { widgets[slot].setBlockState(s); }
        };
        if (slot == SLOT_FULL) {
            return VariantFamilyGrid.Family.alwaysOn(key, id, () -> defaultStateOf(SLOT_FULL), sel, st);
        }
        final int t = slot - 1;   // 变体位下标
        VariantFamilyGrid.Toggler tg = new VariantFamilyGrid.Toggler() {
            @Override public boolean get(boolean[] toggles, int index) {
                return toggles != null && t < toggles.length && toggles[t];
            }
            @Override public void set(boolean[] toggles, int index, boolean on) {
                if (toggles != null && t < toggles.length) toggles[t] = on;
            }
        };
        return VariantFamilyGrid.Family.of(key, id, () -> defaultStateOf(slot), sel, st, tg);
    }

    /** 每个槽位的默认方块。 */
    private CustomBlockState defaultStateOf(int slot) {
        try {
            return ServerCustomBlocks.getCustomOrVanillaStateFor(DEFAULT_BLOCKS[slot].defaultBlockState());
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * RGB 色板：按颜色**快速**挑选变体方块。
     *
     * <p>交互与语义（与用户约定一致）：
     * <ul>
     *   <li>只在<b>色板真的被修改</b>时才更新方块（拖动 / 输入 / 点色块 / 清除 / 重置）；</li>
     *   <li>只更新<b>已勾选</b>的类别，手选过的未勾选类别不受影响；</li>
     *   <li>手动改方块<b>不会</b>回写色板 —— 单向驱动。</li>
     * </ul>
     *
     * <p>值写回 {@link MoreScriptConfig} 的 JSON（跨会话共享），写盘做了节流：
     * 拖动时每帧序列化整个配置会卡，故停手约 0.5 秒后才落盘。
     *
     * <p><b>供外部复用</b>（{@code MimicBrush} 的 20 族也要色板）：
     * {@code onChanged} 在色板被改动时调用，由调用方决定"把这些颜色应用到哪些方块"。
     * 本类的用法是 {@code applySwatch(toggles)}（只改已勾选的槽位）；
     * MimicBrush 用它自己的 {@code applySwatchToPickers()}。
     */
    public void renderSwatch(String idSuffix, Runnable onChanged) {
        VariantColorSwatch sw = VariantColorSwatch.shared();
        // 渲染前与共享色板对齐：另一工具可能刚改过色板而本实例尚未同步。
        // 必须在"用户这一帧没编辑"的前提下对齐（下面 edited 分支会再处理），
        // 所以这里只在差异存在时静默拉取，不影响拖动中的本地权威值。
        pullSwatchFromShared();

        // 1) 色板本体。**必须先渲染再同步**：
        //    colorEdit3 直接写 swatchRgb[]，而共享色板要等节流落盘时才更新；
        //    若在它之前用共享值覆盖本地值，用户每次拖动都会在下一帧被拉回旧色。
        ImGuiSafe.text(I18n.get("tool.palette.swatch"));
        ImGui.sameLine();
        // 宽度要容得下 ImGui colorEdit3 的**完整**控件：色块 + 三个通道输入框(R/G/B) + 滑块。
        // 实测 120f 时三个数字框会压到右侧的「取色」按钮上（用户报的重叠）。
        // 取 260f 是三个数字框 + 色块 + 留有拖动余量的经验值。
        ImGui.setNextItemWidth(260f);
        boolean edited = ImGui.colorEdit3("##variantSwatch_" + idSuffix, swatchRgb);
        if (ImGui.isItemHovered()) {
            ImGuiSafe.setTooltip(I18n.get("tool.palette.swatch_tip"));
        }

        // 2) 用户这一帧改过 → 本地值就是权威：
        //    推给共享色板（让所有工具看到），再重新匹配已勾选的槽位。
        if (edited) {
            int packed = VariantColorSwatch.packRgb(swatchRgb[0], swatchRgb[1], swatchRgb[2]);
            if (packed != sw.rgb()) {
                sw.silentLoad(packed);
                sw.clearCache();
                onChanged.run();
                MoreScriptConfig.setVariantSwatchRgbMem(swatchRgb[0], swatchRgb[1], swatchRgb[2]);
                swatchPendingSave = true;
            }
            swatchSaveFrame = ImGui.getFrameCount();
        } else {
            // 3) 没编辑的这一帧才允许反向对齐：另一工具可能刚改过色板
            int sharedRgb = sw.rgb();
            if (VariantColorSwatch.packRgb(swatchRgb[0], swatchRgb[1], swatchRgb[2]) != sharedRgb) {
                swatchRgb[0] = ((sharedRgb >> 16) & 0xFF) / 255f;
                swatchRgb[1] = ((sharedRgb >> 8) & 0xFF) / 255f;
                swatchRgb[2] = (sharedRgb & 0xFF) / 255f;
            }
        }

        ImGui.sameLine();
        if (ImGui.button(I18n.get("tool.palette.swatch_clear") + "##swatchClear_" + idSuffix)) {
            sw.clearAndApply();
            pullSwatchFromShared();
            onChanged.run();
            MoreScriptConfig.setVariantSwatchRgbMem(swatchRgb[0], swatchRgb[1], swatchRgb[2]);
            swatchPendingSave = true;
        }
        if (ImGui.isItemHovered()) {
            ImGuiSafe.setTooltip(I18n.get("tool.palette.swatch_clear_tip"));
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("tool.palette.swatch_reset") + "##swatchReset_" + idSuffix)) {
            sw.resetToDefault();
            pullSwatchFromShared();
            onChanged.run();
            MoreScriptConfig.setVariantSwatchRgbMem(swatchRgb[0], swatchRgb[1], swatchRgb[2]);
            swatchPendingSave = true;
        }
        if (ImGui.isItemHovered()) {
            ImGuiSafe.setTooltip(I18n.get("tool.palette.swatch_reset_tip"));
        }

        // 4) 落盘（节流）：拖动时每帧序列化整个配置会卡，停手约 0.5 秒后才写
        if (swatchPendingSave && swatchSaveFrame != Integer.MIN_VALUE
                && ImGui.getFrameCount() - swatchSaveFrame >= SWATCH_SAVE_DELAY_FRAMES) {
            swatchSaveFrame = Integer.MIN_VALUE;
            swatchPendingSave = false;
            MoreScriptConfig.setVariantSwatchRgb(swatchRgb[0], swatchRgb[1], swatchRgb[2]);
        }
    }

    /**
     * 把当前色板应用到各个槽位。
     *
     * <p>只动**已勾选**的槽位（{@code toggles} 来自 {@code VariantOptions}）；
     * 全块槽位没有对应开关，按"已勾选"处理。色板对某槽位找不到同类候选
     * （返回 null）时该槽位同样保持原样。
     */
    private void applySwatch(boolean[] toggles) {
        for (int i = 0; i < SLOT_COUNT; i++) {
            if (!slotSelected(i, toggles)) continue;
            BlockState state = VariantColorSwatch.shared().stateForSlot(i);
            if (state == null) continue;
            CustomBlockState cbs = ServerCustomBlocks.getCustomOrVanillaStateFor(state);
            if (cbs != null) widgets[i].setBlockState(cbs);
        }
    }

    /**
     * 该槽位是否"已勾选"：全块槽位没有开关，视为默认勾选；其余查对应 {@link VariantKind} 的位。
     *
     * <p>{@code toggles} 的下标 = 枚举 ordinal = 位序（见 {@link VariantOptions#toToggleArray()}）。
     */
    private static boolean slotSelected(int slot, boolean[] toggles) {
        if (slot == SLOT_FULL) return true;
        if (toggles == null) return true;
        VariantKind kind = VariantKind.forSlot(slot);
        if (kind == null) return false;
        int idx = kind.ordinal();
        return idx < toggles.length && toggles[idx];
    }

    /** 当前色板的 0xRRGGBB（供 NBT / 预设快照）。本地值由构造与 NBT 读入维护。 */
    public int swatchRgb() {
        return VariantColorSwatch.packRgb(swatchRgb[0], swatchRgb[1], swatchRgb[2]);
    }

    /**
     * 方块预览按钮，尺寸与 Axiom 调色板标准一致（32 * uiScale，而非
     * BlockStateWidget.renderBlockSwitcher 的 52）。复刻其交互：点击打开选择器、拖放替换。
     */
    private void renderSlotButton(int i, String idSuffix) {
        CustomBlockState state = widgets[i].getBlockState();
        if (state == null) return;
        int size = (int) (32.0f * EditorUI.getUiScale());
        int id = ("##palette_" + idSuffix + "_" + i).hashCode();

        boolean clicked = ImGuiHelper.blockStateButton(state, id, size);
        CustomBlockState dragged = ImGuiHelper.blockStateDragDrop(state);
        if (dragged != null) {
            widgets[i].setBlockState(dragged);
        }
        if (clicked) {
            selectors[i].open();
        }
        CustomBlockState result = selectors[i].getResultState();
        if (result != null) {
            widgets[i].setBlockState(result);
        }
        selectors[i].render(AxiomI18n.get("axiom.widget.select_block"), EditorUI.getBlockList());
    }

    public void reset() {
        for (int i = 0; i < SLOT_COUNT; i++) {
            widgets[i] = new BlockStateWidget(DEFAULT_BLOCKS[i]);
        }
    }

    public void writeNbt(CompoundTag tag) {
        CompoundTag palette = new CompoundTag();
        for (int i = 0; i < SLOT_COUNT; i++) {
            try {
                CustomBlockState cbs = widgets[i].getBlockState();
                if (cbs != null) palette.putString("slot" + i, ServerCustomBlocks.serialize(cbs));
            } catch (Exception ignored) {}
        }
        tag.put(NBT_KEY, palette);
        // 色板随预设一起存（工具预设快照 = writeNbt 的输出）
        int packed = swatchRgb();
        tag.putInt(NBT_SWATCH_KEY, packed);
        swatchNbtRgb = packed;
    }

    public void readNbt(CompoundTag tag) {
        for (int i = 0; i < SLOT_COUNT; i++) {
            widgets[i] = new BlockStateWidget(DEFAULT_BLOCKS[i]);
        }

        // 色板：静默载入（不触发匹配），保持"没动色板就不改方块"的约定。
        //
        // 仅在"色板没有被用户改过而 NBT 落后"时才恢复：工具切换可能重读工具 NBT，
        // 此时若无条件用 NBT 里的旧值覆盖，用户刚调好的颜色就会被拉回。
        // 判据：共享色板与"上次写入 NBT 的值"一致 ⇒ 期间没人动过色板，可以安全恢复。
        if (tag.contains(NBT_SWATCH_KEY)) {
            int nbtRgb = tag.getIntOr(NBT_SWATCH_KEY, 0);
            boolean untouchedSinceLastWrite =
                swatchNbtRgb < 0 || VariantColorSwatch.shared().rgb() == swatchNbtRgb;
            if (untouchedSinceLastWrite) {
                silentLoadSwatch(nbtRgb);
            }
        }

        if (!tag.contains(NBT_KEY)) return;

        CompoundTag palette = tag.getCompoundOrEmpty(NBT_KEY);
        for (int i = 0; i < SLOT_COUNT; i++) {
            String s = palette.getStringOr("slot" + i, "");
            if (s.isEmpty()) continue;
            try {
                CustomBlockState cbs = ServerCustomBlocks.deserialize(s);
                if (cbs != null) widgets[i].setBlockState(cbs);
            } catch (Exception ignored) {
            }
        }
    }
}
