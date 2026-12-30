package com.morescript.tools;

import java.util.EnumSet;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionResult;

import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.custom_blocks.CustomBlockState;
import com.moulberry.axiom.editor.EditorUI;
import com.moulberry.axiom.editor.ImGuiHelper;
import com.moulberry.axiom.editor.widgets.SelectBlockWidget;
import com.moulberry.axiom.i18n.AxiomI18n;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.restrictions.AxiomPermission;
import com.moulberry.axiom.tools.Tool;
import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptConfig;
import com.morescript.ide.MoreScriptIDE;
import com.morescript.tools.mimic.MimicColorCanvas;
import com.morescript.tools.mimic.MimicShapeEngine;
import com.morescript.tools.mimic.MimicWorldCanvas;
import com.morescript.tools.shared.BlockPalette;
import com.morescript.tools.shared.VariantFamilyGrid;
import com.morescript.tools.shared.VariantSelector;
import com.morescript.tools.shared.BlockPalette;
import com.morescript.tools.shared.VariantFamilyGrid;
import com.morescript.tools.shared.ImageImport;
import com.morescript.tools.shared.BlockPalette;
import com.morescript.tools.shared.VariantFamilyGrid;
import com.morescript.tools.shared.VariantColorSwatch;
import com.morescript.ui.ImGuiSafe;
import com.moulberry.axiom.custom_blocks.ServerCustomBlocks;

import imgui.moulberry92.ImGui;
import imgui.moulberry92.flag.ImGuiTreeNodeFlags;
import net.minecraft.nbt.CompoundTag;

/**
 * 绘图浮雕工具:等形状转化 = 世界表面画布(直接在世界方块表面像素绘制,
 * Enter 体素化放置);等色彩转化 = 世界绘制(颜色匹配)。
 * 本类仅承担工具外壳:模式、世界画布状态、方块选择、UI 与设置持久化。
 */
public class MimicBrush implements Tool {

    private final char iconChar;

    public MimicBrush(char iconChar) {
        this.iconChar = iconChar;
    }

    // ==================== 模式(0=等形状转化 1=等色彩转化) ====================

    private int mode = 0;

    /** 等色彩模式判断(等色彩转化选项)。 */
    public boolean isColorModeActive() { return mode == 1; }

    // ==================== 世界画布状态(等形状:核心在 MimicWorldCanvas) ====================

    private final MimicWorldCanvas worldCanvas = new MimicWorldCanvas();

    // ---- 方块选择与开关 ----
    private final SelectBlockWidget blockPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget slabPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget stairPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget trapdoorPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget wallPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget pistonPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget panePicker = new SelectBlockWidget(true);
    private final SelectBlockWidget daylightPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget chainPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget lightningRodPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget endRodPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget flowerPotPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget wallSkullPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget skullPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget leverPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget buttonPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget wallSignPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget pumpkinStemPicker = new SelectBlockWidget(true);
    private final SelectBlockWidget fencePicker = new SelectBlockWidget(true);
    private final SelectBlockWidget fenceGatePicker = new SelectBlockWidget(true);
    private CustomBlockState selectedState;   // 全块方块(默认 stone)
    /** 上次要求 Axiom 重载方块列表的时间戳(毫秒)，用于节流 —— 见 ensureVariantDefaults()。 */
    private long lastBlockListReloadMs = 0L;
    private CustomBlockState slabBaseState;   // 半砖基础方块(默认 stone,生成时取其 slab 变体)
    private CustomBlockState stairBaseState;  // 楼梯基础方块(默认 stone,生成时取其 stairs 变体)
    private CustomBlockState trapdoorBaseState; // 活板门基础方块(默认 iron_trapdoor,生成时取其 trapdoor 变体)
    private CustomBlockState wallBaseState;   // 墙方块(默认 andesite_wall)
    private CustomBlockState pistonBaseState; // 活塞方块(默认 piston)
    private CustomBlockState paneBaseState;   // 玻璃板方块(默认 gray_stained_glass_pane)
    private CustomBlockState daylightBaseState; // 阳光探测器方块(默认 daylight_detector)
    private CustomBlockState chainBaseState;  // 锁链方块(默认 chain)
    private CustomBlockState lightningRodBaseState; // 避雷针方块(默认 lightning_rod)
    private CustomBlockState endRodBaseState; // 末地烛方块(默认 end_rod)
    private CustomBlockState flowerPotBaseState; // 花盆方块(默认 flower_pot)
    private CustomBlockState wallSkullBaseState; // 骷髅墙头颅方块(默认 skeleton_wall_skull)
    private CustomBlockState skullBaseState;  // 骷髅头方块(默认 skeleton_skull)
    private CustomBlockState leverBaseState;  // 拉杆方块(默认 lever)
    private CustomBlockState buttonBaseState;  // 按钮方块(默认 stone_button)
    private CustomBlockState wallSignBaseState; // 墙告示牌(默认 pale_oak_wall_sign)
    private CustomBlockState pumpkinStemBaseState; // 附着南瓜茎(默认 attached_pumpkin_stem)
    private CustomBlockState fenceBaseState;  // 栅栏(默认 pale_oak_fence)
    private CustomBlockState fenceGateBaseState; // 栅栏门(默认 pale_oak_fence_gate)
    private boolean useFull = true;
    private boolean useSlab = true;
    private boolean useStairs = true;
    private boolean useTrapdoors = true;
    private boolean useWalls = true;
    private boolean usePistons = true;
    private boolean usePanes = true;
    private boolean useDaylightDetectors = true;
    private boolean useChains = true;
    private boolean useLightningRods = true;
    private boolean useEndRods = true;
    private boolean useFlowerPots = true;
    private boolean useWallSkulls = true;
    private boolean useSkulls = true;
    private boolean useLevers = true;
    private boolean useButtons = true;
    private boolean useWallSigns = true;
    private boolean usePumpkinStems = true;
    private boolean useFences = true;
    private boolean useFenceGates = true;

    @Override public String name() { return I18n.get("tool.mimicbrush.name"); }
    @Override public char iconChar() { return this.iconChar; }
    @Override public String keybindId() { return null; }
    @Override public int defaultKeybind() { return 0; }
    @Override public EnumSet<AxiomPermission> requiredPermissions() { return EnumSet.of(AxiomPermission.TOOL); }

    @Override
    public void writeSettings(CompoundTag tag) {
        tag.putInt("mode", mode);
        tag.putBoolean("useFull", useFull);
        tag.putBoolean("useSlab", useSlab);
        tag.putBoolean("useStairs", useStairs);
        tag.putBoolean("useTrapdoors", useTrapdoors);
        tag.putBoolean("useWalls", useWalls);
        tag.putBoolean("usePistons", usePistons);
        tag.putBoolean("usePanes", usePanes);
        tag.putBoolean("useDaylightDetectors", useDaylightDetectors);
        tag.putInt("layers", worldCanvas.layers);
        tag.putInt("worldRes", worldCanvas.res);
        tag.putInt("brushSize", worldCanvas.brushSize);
        tag.putBoolean("useChains", useChains);
        tag.putBoolean("useLightningRods", useLightningRods);
        tag.putBoolean("useEndRods", useEndRods);
        tag.putBoolean("useFlowerPots", useFlowerPots);
        tag.putBoolean("useWallSkulls", useWallSkulls);
        tag.putBoolean("useSkulls", useSkulls);
        tag.putBoolean("useLevers", useLevers);
        tag.putBoolean("useButtons", useButtons);
        tag.putBoolean("useWallSigns", useWallSigns);
        tag.putBoolean("usePumpkinStems", usePumpkinStems);
        tag.putBoolean("useFences", useFences);
        tag.putBoolean("useFenceGates", useFenceGates);
        if (selectedState != null) {
            tag.putString("fullBlock", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(selectedState.getVanillaState().getBlock()).toString());
        }
        if (slabBaseState != null) {
            tag.putString("slabBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(slabBaseState.getVanillaState().getBlock()).toString());
        }
        if (stairBaseState != null) {
            tag.putString("stairBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(stairBaseState.getVanillaState().getBlock()).toString());
        }
        if (trapdoorBaseState != null) {
            tag.putString("trapdoorBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(trapdoorBaseState.getVanillaState().getBlock()).toString());
        }
        if (wallBaseState != null) {
            tag.putString("wallBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(wallBaseState.getVanillaState().getBlock()).toString());
        }
        if (pistonBaseState != null) {
            tag.putString("pistonBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(pistonBaseState.getVanillaState().getBlock()).toString());
        }
        if (paneBaseState != null) {
            tag.putString("paneBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(paneBaseState.getVanillaState().getBlock()).toString());
        }
        if (daylightBaseState != null) {
            tag.putString("daylightBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(daylightBaseState.getVanillaState().getBlock()).toString());
        }
        if (chainBaseState != null) {
            tag.putString("chainBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(chainBaseState.getVanillaState().getBlock()).toString());
        }
        if (lightningRodBaseState != null) {
            tag.putString("lightningRodBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(lightningRodBaseState.getVanillaState().getBlock()).toString());
        }
        if (endRodBaseState != null) {
            tag.putString("endRodBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(endRodBaseState.getVanillaState().getBlock()).toString());
        }
        if (flowerPotBaseState != null) {
            tag.putString("flowerPotBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(flowerPotBaseState.getVanillaState().getBlock()).toString());
        }
        if (wallSkullBaseState != null) {
            tag.putString("wallSkullBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(wallSkullBaseState.getVanillaState().getBlock()).toString());
        }
        if (skullBaseState != null) {
            tag.putString("skullBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(skullBaseState.getVanillaState().getBlock()).toString());
        }
        if (leverBaseState != null) {
            tag.putString("leverBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(leverBaseState.getVanillaState().getBlock()).toString());
        }
        if (buttonBaseState != null) {
            tag.putString("buttonBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(buttonBaseState.getVanillaState().getBlock()).toString());
        }
        if (wallSignBaseState != null) {
            tag.putString("wallSignBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(wallSignBaseState.getVanillaState().getBlock()).toString());
        }
        if (pumpkinStemBaseState != null) {
            tag.putString("pumpkinStemBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(pumpkinStemBaseState.getVanillaState().getBlock()).toString());
        }
        if (fenceBaseState != null) {
            tag.putString("fenceBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(fenceBaseState.getVanillaState().getBlock()).toString());
        }
        if (fenceGateBaseState != null) {
            tag.putString("fenceGateBase", net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(fenceGateBaseState.getVanillaState().getBlock()).toString());
        }
    }

    @Override
    public void loadSettings(CompoundTag tag) {
        if (tag.contains("mode")) mode = Math.max(0, Math.min(1, tag.getIntOr("mode", 0)));
        useFull = tag.getBooleanOr("useFull", true);
        useSlab = tag.getBooleanOr("useSlab", true);
        useStairs = tag.getBooleanOr("useStairs", true);
        useTrapdoors = tag.getBooleanOr("useTrapdoors", true);
        useWalls = tag.getBooleanOr("useWalls", true);
        usePistons = tag.getBooleanOr("usePistons", true);
        usePanes = tag.getBooleanOr("usePanes", true);
        useDaylightDetectors = tag.getBooleanOr("useDaylightDetectors", true);
        if (tag.contains("layers")) worldCanvas.layers = Math.max(1, Math.min(6, tag.getIntOr("layers", 0)));
        if (tag.contains("worldRes")) worldCanvas.res = switch (tag.getIntOr("worldRes", 0)) {
            case 8, 16, 32 -> tag.getIntOr("worldRes", 0);
            default -> 16;
        };
        if (tag.contains("brushSize")) worldCanvas.brushSize = Math.max(1, Math.min(16, tag.getIntOr("brushSize", 0)));
        useChains = tag.getBooleanOr("useChains", true);
        useLightningRods = tag.getBooleanOr("useLightningRods", true);
        useEndRods = tag.getBooleanOr("useEndRods", true);
        useFlowerPots = tag.getBooleanOr("useFlowerPots", true);
        useWallSkulls = tag.getBooleanOr("useWallSkulls", true);
        useSkulls = tag.getBooleanOr("useSkulls", true);
        useLevers = tag.getBooleanOr("useLevers", true);
        useButtons = tag.getBooleanOr("useButtons", true);
        useWallSigns = tag.getBooleanOr("useWallSigns", true);
        usePumpkinStems = tag.getBooleanOr("usePumpkinStems", true);
        useFences = tag.getBooleanOr("useFences", true);
        useFenceGates = tag.getBooleanOr("useFenceGates", true);
        String fullId = tag.getStringOr("fullBlock", "");
        if (!fullId.isEmpty()) {
            var s = findBlockState(fullId);
            if (s != null) selectedState = s;
        }
        String slabId = tag.getStringOr("slabBase", "");
        if (!slabId.isEmpty()) {
            var s = findBlockState(slabId);
            if (s != null) slabBaseState = s;
        }
        String stairId = tag.getStringOr("stairBase", "");
        if (!stairId.isEmpty()) {
            var s = findBlockState(stairId);
            if (s != null) stairBaseState = s;
        }
        String trapdoorId = tag.getStringOr("trapdoorBase", "");
        if (!trapdoorId.isEmpty()) {
            var s = findBlockState(trapdoorId);
            if (s != null) trapdoorBaseState = s;
        }
        String wallId = tag.getStringOr("wallBase", "");
        if (!wallId.isEmpty()) {
            var s = findBlockState(wallId);
            if (s != null) wallBaseState = s;
        }
        String pistonId = tag.getStringOr("pistonBase", "");
        if (!pistonId.isEmpty()) {
            var s = findBlockState(pistonId);
            if (s != null) pistonBaseState = s;
        }
        String paneId = tag.getStringOr("paneBase", "");
        if (!paneId.isEmpty()) {
            var s = findBlockState(paneId);
            if (s != null) paneBaseState = s;
        }
        String daylightId = tag.getStringOr("daylightBase", "");
        if (!daylightId.isEmpty()) {
            var s = findBlockState(daylightId);
            if (s != null) daylightBaseState = s;
        }
        String chainId = tag.getStringOr("chainBase", "");
        if (!chainId.isEmpty()) {
            var s = findBlockState(chainId);
            if (s != null) chainBaseState = s;
        }
        String lightningRodId = tag.getStringOr("lightningRodBase", "");
        if (!lightningRodId.isEmpty()) {
            var s = findBlockState(lightningRodId);
            if (s != null) lightningRodBaseState = s;
        }
        String endRodId = tag.getStringOr("endRodBase", "");
        if (!endRodId.isEmpty()) {
            var s = findBlockState(endRodId);
            if (s != null) endRodBaseState = s;
        }
        String flowerPotId = tag.getStringOr("flowerPotBase", "");
        if (!flowerPotId.isEmpty()) {
            var s = findBlockState(flowerPotId);
            if (s != null) flowerPotBaseState = s;
        }
        String wallSkullId = tag.getStringOr("wallSkullBase", "");
        if (!wallSkullId.isEmpty()) {
            var s = findBlockState(wallSkullId);
            if (s != null) wallSkullBaseState = s;
        }
        String skullId = tag.getStringOr("skullBase", "");
        if (!skullId.isEmpty()) {
            var s = findBlockState(skullId);
            if (s != null) skullBaseState = s;
        }
        String leverId = tag.getStringOr("leverBase", "");
        if (!leverId.isEmpty()) {
            var s = findBlockState(leverId);
            if (s != null) leverBaseState = s;
        }
        String buttonId = tag.getStringOr("buttonBase", "");
        if (!buttonId.isEmpty()) {
            var s = findBlockState(buttonId);
            if (s != null) buttonBaseState = s;
        }
        String wallSignId = tag.getStringOr("wallSignBase", "");
        if (!wallSignId.isEmpty()) {
            var s = findBlockState(wallSignId);
            if (s != null) wallSignBaseState = s;
        }
        String pumpkinStemId = tag.getStringOr("pumpkinStemBase", "");
        if (!pumpkinStemId.isEmpty()) {
            var s = findBlockState(pumpkinStemId);
            if (s != null) pumpkinStemBaseState = s;
        }
        String fenceId = tag.getStringOr("fenceBase", "");
        if (!fenceId.isEmpty()) {
            var s = findBlockState(fenceId);
            if (s != null) fenceBaseState = s;
        }
        String fenceGateId = tag.getStringOr("fenceGateBase", "");
        if (!fenceGateId.isEmpty()) {
            var s = findBlockState(fenceGateId);
            if (s != null) fenceGateBaseState = s;
        }
    }

    /** 从方块 ID 字符串在方块列表中查找状态(用于设置持久化)。 */
    private boolean swatchInited;

    /**
     * 20 族各自的默认方块 id（下标 = 族下标 = {@link #familyGrid} 的数组顺序）。
     *
     * <p>半砖 / 楼梯 / 活板门按用户要求分别是 stone_slab / stone_stairs / iron_trapdoor；
     * 其余按各自类别给合理默认 —— 此前多数落到恒为 stone 的 {@code findDefaultState()}，
     * 于是半砖、楼梯都显示成石头方块（用户指出的"视觉上没对齐"）。
     *
     * <p>下标同时充当 {@link VariantColorSwatch} 的 {@code M_*} 色板槽位（两者一一对应）。
     */
    private static final String[] FAMILY_DEFAULTS = {
        "minecraft:stone",                     //  0 全块
        "minecraft:stone_slab",                //  1 半砖
        "minecraft:stone_stairs",              //  2 楼梯
        "minecraft:iron_trapdoor",             //  3 活板门
        "minecraft:andesite_wall",             //  4 墙
        "minecraft:piston",                    //  5 活塞
        "minecraft:gray_stained_glass_pane",   //  6 玻璃板
        "minecraft:daylight_detector",         //  7 阳光探测器
        "minecraft:chain",                     //  8 锁链
        "minecraft:lightning_rod",             //  9 避雷针
        "minecraft:end_rod",                   // 10 末地烛
        "minecraft:flower_pot",                // 11 花盆
        "minecraft:skeleton_wall_skull",       // 12 墙头颅
        "minecraft:skeleton_skull",            // 13 头颅
        "minecraft:lever",                     // 14 拉杆
        "minecraft:stone_button",              // 15 按钮
        "minecraft:pale_oak_wall_sign",        // 16 墙告示牌
        "minecraft:attached_pumpkin_stem",     // 17 南瓜茎
        "minecraft:pale_oak_fence",            // 18 栅栏
        "minecraft:pale_oak_fence_gate",       // 19 栅栏门
    };

    /** 族下标 → 默认方块；查不到时回退 {@code findDefaultState()}。 */
    private CustomBlockState familyDefault(int familyIndex) {
        CustomBlockState s = findBlockState(FAMILY_DEFAULTS[familyIndex]);
        return s != null ? s : findDefaultState();
    }

    /**
     * 各族基础方块为空时补上默认值。
     *
     * <p><b>为什么需要</b>：下面 19 个族的 {@code xxxBaseState} 字段声明时并未初始化，
     * 只有用户**点过变体网格**（{@code VariantFamilyGrid} 的 stater 回调）才会被赋值。
     * 未点过时 {@code MimicShapeEngine.stateFor()} 对这些类型码返回 {@code null}，
     * 而 {@code ChunkedBlockRegion.addBlock(x, y, z, null)} 不会写入任何方块 ——
     * 表现就是"有时放不下去，动一下变体选择里的任意一个方块就好了"。
     *
     * <p>更隐蔽的是它**不会报错也不会提示**：{@code placeBlock()} 无条件返回 1，
     * 所以 count 不为 0，连"没有已绘制的内容"都不会输出，最后只提交了一个空 region。
     *
     * <p>下标与 {@link #familyGrid} 的族顺序一一对应（0 = full，由 selectedState 负责）。
     */
    private void ensureVariantDefaults() {
        // Axiom 的方块列表(EditorUI.getBlockList)是**懒加载**的：未就绪时
        // familyDefault() 的整条兜底链都返回 null，于是下面"补默认值"补的也是 null ——
        // 这正是"必须先在变体匹配里点一次方块才能放置"的根因（点方块选择器会强制构建列表）。
        // 这里先探一次，取不到就让它重载（1 秒节流，避免每帧重建）。
        if (familyDefault(1) == null) {
            long now = System.currentTimeMillis();
            if (now - lastBlockListReloadMs > 1000L) {
                lastBlockListReloadMs = now;
                try {
                    com.moulberry.axiom.editor.EditorUI.getBlockList().markNeedsReload();
                } catch (Throwable ignored) {
                    // 列表尚不可用：下面的赋值保持 null，下次放置再试
                }
            }
        }
        if (selectedState == null) selectedState = familyDefault(0);   // full 族(默认 stone)
        if (slabBaseState == null) slabBaseState = familyDefault(1);
        if (stairBaseState == null) stairBaseState = familyDefault(2);
        if (trapdoorBaseState == null) trapdoorBaseState = familyDefault(3);
        if (wallBaseState == null) wallBaseState = familyDefault(4);
        if (pistonBaseState == null) pistonBaseState = familyDefault(5);
        if (paneBaseState == null) paneBaseState = familyDefault(6);
        if (daylightBaseState == null) daylightBaseState = familyDefault(7);
        if (chainBaseState == null) chainBaseState = familyDefault(8);
        if (lightningRodBaseState == null) lightningRodBaseState = familyDefault(9);
        if (endRodBaseState == null) endRodBaseState = familyDefault(10);
        if (flowerPotBaseState == null) flowerPotBaseState = familyDefault(11);
        if (wallSkullBaseState == null) wallSkullBaseState = familyDefault(12);
        if (skullBaseState == null) skullBaseState = familyDefault(13);
        if (leverBaseState == null) leverBaseState = familyDefault(14);
        if (buttonBaseState == null) buttonBaseState = familyDefault(15);
        if (wallSignBaseState == null) wallSignBaseState = familyDefault(16);
        if (pumpkinStemBaseState == null) pumpkinStemBaseState = familyDefault(17);
        if (fenceBaseState == null) fenceBaseState = familyDefault(18);
        if (fenceGateBaseState == null) fenceGateBaseState = familyDefault(19);
    }

    /**
     * 20 个方块族。
     *
     * <p>走与 {@code BlockPalette}（8 槽位）**同一个** {@link VariantFamilyGrid}：
     * 每族一行 = 方块图标（点击开选择器 / 拖放替换）+ 勾选框 + 标签。
     * 所以本工具的变体选择器与其它 6 个工具**同源**，而不是"长得像"。
     */
    private final VariantFamilyGrid familyGrid = new VariantFamilyGrid(new VariantFamilyGrid.Family[] {
        // 0  full（全块：无开关）
        VariantFamilyGrid.Family.alwaysOn("tool.mimicbrush.full_block", 4100, () -> familyDefault(0), blockPicker,
            VariantFamilyGrid.stater(() -> selectedState, s -> selectedState = s)),
        // 1  slab（useSlab）
        VariantFamilyGrid.Family.of("tool.mimicbrush.slab_block", 4101, () -> familyDefault(1), slabPicker,
            VariantFamilyGrid.stater(() -> slabBaseState, s -> slabBaseState = s),
            VariantFamilyGrid.toggler(() -> useSlab, v -> useSlab = v)),
        // 2  stair（useStairs）
        VariantFamilyGrid.Family.of("tool.mimicbrush.stair_block", 4102, () -> familyDefault(2), stairPicker,
            VariantFamilyGrid.stater(() -> stairBaseState, s -> stairBaseState = s),
            VariantFamilyGrid.toggler(() -> useStairs, v -> useStairs = v)),
        // 3  trapdoor（useTrapdoors）
        VariantFamilyGrid.Family.of("tool.mimicbrush.trapdoor_block", 4103, () -> familyDefault(3), trapdoorPicker,
            VariantFamilyGrid.stater(() -> trapdoorBaseState, s -> trapdoorBaseState = s),
            VariantFamilyGrid.toggler(() -> useTrapdoors, v -> useTrapdoors = v)),
        // 4  wall（useWalls）
        VariantFamilyGrid.Family.of("tool.mimicbrush.wall_block", 4104, () -> familyDefault(4), wallPicker,
            VariantFamilyGrid.stater(() -> wallBaseState, s -> wallBaseState = s),
            VariantFamilyGrid.toggler(() -> useWalls, v -> useWalls = v)),
        // 5  piston（usePistons）
        VariantFamilyGrid.Family.of("tool.mimicbrush.piston_block", 4105, () -> familyDefault(5), pistonPicker,
            VariantFamilyGrid.stater(() -> pistonBaseState, s -> pistonBaseState = s),
            VariantFamilyGrid.toggler(() -> usePistons, v -> usePistons = v)),
        // 6  pane（usePanes）
        VariantFamilyGrid.Family.of("tool.mimicbrush.pane_block", 4106, () -> familyDefault(6), panePicker,
            VariantFamilyGrid.stater(() -> paneBaseState, s -> paneBaseState = s),
            VariantFamilyGrid.toggler(() -> usePanes, v -> usePanes = v)),
        // 7  daylight（useDaylightDetectors）
        VariantFamilyGrid.Family.of("tool.mimicbrush.daylight_block", 4107, () -> familyDefault(7), daylightPicker,
            VariantFamilyGrid.stater(() -> daylightBaseState, s -> daylightBaseState = s),
            VariantFamilyGrid.toggler(() -> useDaylightDetectors, v -> useDaylightDetectors = v)),
        // 8  chain（useChains）
        VariantFamilyGrid.Family.of("tool.mimicbrush.chain_block", 4108, () -> familyDefault(8), chainPicker,
            VariantFamilyGrid.stater(() -> chainBaseState, s -> chainBaseState = s),
            VariantFamilyGrid.toggler(() -> useChains, v -> useChains = v)),
        // 9  lightningRod（useLightningRods）
        VariantFamilyGrid.Family.of("tool.mimicbrush.lightning_rod_block", 4109, () -> familyDefault(9), lightningRodPicker,
            VariantFamilyGrid.stater(() -> lightningRodBaseState, s -> lightningRodBaseState = s),
            VariantFamilyGrid.toggler(() -> useLightningRods, v -> useLightningRods = v)),
        // 10  endRod（useEndRods）
        VariantFamilyGrid.Family.of("tool.mimicbrush.end_rod_block", 4110, () -> familyDefault(10), endRodPicker,
            VariantFamilyGrid.stater(() -> endRodBaseState, s -> endRodBaseState = s),
            VariantFamilyGrid.toggler(() -> useEndRods, v -> useEndRods = v)),
        // 11  flowerPot（useFlowerPots）
        VariantFamilyGrid.Family.of("tool.mimicbrush.flower_pot_block", 4111, () -> familyDefault(11), flowerPotPicker,
            VariantFamilyGrid.stater(() -> flowerPotBaseState, s -> flowerPotBaseState = s),
            VariantFamilyGrid.toggler(() -> useFlowerPots, v -> useFlowerPots = v)),
        // 12  wallSkull（useWallSkulls）
        VariantFamilyGrid.Family.of("tool.mimicbrush.wall_skull_block", 4112, () -> familyDefault(12), wallSkullPicker,
            VariantFamilyGrid.stater(() -> wallSkullBaseState, s -> wallSkullBaseState = s),
            VariantFamilyGrid.toggler(() -> useWallSkulls, v -> useWallSkulls = v)),
        // 13  skull（useSkulls）
        VariantFamilyGrid.Family.of("tool.mimicbrush.skull_block", 4113, () -> familyDefault(13), skullPicker,
            VariantFamilyGrid.stater(() -> skullBaseState, s -> skullBaseState = s),
            VariantFamilyGrid.toggler(() -> useSkulls, v -> useSkulls = v)),
        // 14  lever（useLevers）
        VariantFamilyGrid.Family.of("tool.mimicbrush.lever_block", 4114, () -> familyDefault(14), leverPicker,
            VariantFamilyGrid.stater(() -> leverBaseState, s -> leverBaseState = s),
            VariantFamilyGrid.toggler(() -> useLevers, v -> useLevers = v)),
        // 15  button（useButtons）
        VariantFamilyGrid.Family.of("tool.mimicbrush.button_block", 4115, () -> familyDefault(15), buttonPicker,
            VariantFamilyGrid.stater(() -> buttonBaseState, s -> buttonBaseState = s),
            VariantFamilyGrid.toggler(() -> useButtons, v -> useButtons = v)),
        // 16  wallSign（useWallSigns）
        VariantFamilyGrid.Family.of("tool.mimicbrush.wall_sign_block", 4116, () -> familyDefault(16), wallSignPicker,
            VariantFamilyGrid.stater(() -> wallSignBaseState, s -> wallSignBaseState = s),
            VariantFamilyGrid.toggler(() -> useWallSigns, v -> useWallSigns = v)),
        // 17  pumpkinStem（usePumpkinStems）
        VariantFamilyGrid.Family.of("tool.mimicbrush.pumpkin_stem_block", 4117, () -> familyDefault(17), pumpkinStemPicker,
            VariantFamilyGrid.stater(() -> pumpkinStemBaseState, s -> pumpkinStemBaseState = s),
            VariantFamilyGrid.toggler(() -> usePumpkinStems, v -> usePumpkinStems = v)),
        // 18  fence（useFences）
        VariantFamilyGrid.Family.of("tool.mimicbrush.fence_block", 4118, () -> familyDefault(18), fencePicker,
            VariantFamilyGrid.stater(() -> fenceBaseState, s -> fenceBaseState = s),
            VariantFamilyGrid.toggler(() -> useFences, v -> useFences = v)),
        // 19  fenceGate（useFenceGates）
        VariantFamilyGrid.Family.of("tool.mimicbrush.fence_gate_block", 4119, () -> familyDefault(19), fenceGatePicker,
            VariantFamilyGrid.stater(() -> fenceGateBaseState, s -> fenceGateBaseState = s),
            VariantFamilyGrid.toggler(() -> useFenceGates, v -> useFenceGates = v)),
    });

    /**
     * 仅用于复用 {@code BlockPalette.renderSwatch} **渲染色板行**（与其它工具同一组件）。
     *
     * <p>本工具的 20 族方块选择不走它的 8 槽位体系（那边是固定默认方块、不可自选），
     * 所以只用它的色板行渲染 + {@code onChanged} 回调，由 {@link #applySwatchToPickers()} 负责应用。
     */
    private final BlockPalette variantPalette = new BlockPalette();

    /**
     * 按方块 id 查状态（如 {@code "minecraft:piston"}）。
     *
     * <p><b>必须用 {@code getAllBlocks()} 而不是 {@code getBlocks()}</b>：
     * Axiom 的 {@code BlockList} 里
     * <ul>
     *   <li>{@code getBlocks()} 返回的是 <b>搜索结果</b>（{@code searchedBlocks}）——
     *       它取决于搜索框当前的内容；</li>
     *   <li>{@code getAllBlocks()} 才是<b>全部方块</b>（{@code blocksAll}）。</li>
     * </ul>
     * 此前这里用的是 {@code getBlocks()}，于是几乎所有查询都命中不了、返回 null，
     * 各族全部回退到 {@link #findDefaultState()}（返回 stone）——
     * 表现为「半砖 / 楼梯 / 活板门始终都是石头」（用户实测反馈）。
     */
    private CustomBlockState findBlockState(String idStr) {
        try {
            var id = net.minecraft.resources.Identifier.tryParse(idStr);
            if (id == null) return null;
            var bl = EditorUI.getBlockList();
            // 优先在"全部方块"里找；为空时退到搜索结果（兼容 API 行为差异）
            var all = bl.getAllBlocks();
            if (all != null && !all.isEmpty()) {
                for (var e : all) {
                    if (e.location().equals(id)) return e.state();
                }
            }
            if (bl.getBlocks().isEmpty()) bl.search("");
            for (var e : bl.getBlocks()) {
                if (e.location().equals(id)) return e.state();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ==================== 体素化(Enter / 侧边栏按钮,委托世界画布) ====================

    /** 刷新候选表(20 个方块族开关 → 候选类型码启用表)。 */
    private void refreshCandidates() {
        MimicShapeEngine.refreshCandidates(useFull, useSlab, useStairs, useTrapdoors,
            useWalls, usePistons, usePanes, useDaylightDetectors,
            useChains, useLightningRods, useEndRods, useFlowerPots,
            useWallSkulls, useSkulls, useLevers, useButtons,
            useWallSigns, usePumpkinStems, useFences, useFenceGates);
    }

    /**
     * 供其它工具复用本工具已配置的 **80 码方块族**（如「程序化树枝干」的细枝 2D 管线）。
     *
     * <p>会先补齐默认族（{{@link #ensureVariantDefaults()}}）；Axiom 方块列表尚未就绪、
     * 补不到方块时返回 {@code null}，调用方自行回退。
     */
    public MimicShapeEngine.VariantState buildVariantState() {
        ensureVariantDefaults();
        if (selectedState == null) return null;
        MimicShapeEngine.VariantState v = new MimicShapeEngine.VariantState();
        v.full = selectedState;
        v.slab = slabBaseState;
        v.stair = stairBaseState;
        v.trapdoor = trapdoorBaseState;
        v.wall = wallBaseState;
        v.piston = pistonBaseState;
        v.pane = paneBaseState;
        v.daylight = daylightBaseState;
        v.chain = chainBaseState;
        v.lightningRod = lightningRodBaseState;
        v.endRod = endRodBaseState;
        v.flowerPot = flowerPotBaseState;
        v.wallSkull = wallSkullBaseState;
        v.skull = skullBaseState;
        v.lever = leverBaseState;
        v.button = buttonBaseState;
        v.wallSign = wallSignBaseState;
        v.pumpkinStem = pumpkinStemBaseState;
        v.fence = fenceBaseState;
        v.fenceGate = fenceGateBaseState;
        return v;
    }

    /** 体素化并直接放置到世界(RegionHelper 可撤销;绘制数据保留,可再次执行覆盖式放置)。 */
    private void voxelize() {
        // 必须**先**补默认值再判空：selectedState(全块, family 0) 与那 19 个族一样是
        // 声明时未初始化、只有点过变体网格才会被赋值。以前这里一上来就判空返回，
        // 结果就是"没点过变体匹配 → 直接提示请先选择方块 → 永远放不下去"。
        ensureVariantDefaults();
        if (selectedState == null) {
            // 补齐后仍为 null 才是真的取不到方块（例如 Axiom 方块列表还没就绪）。
            MoreScriptIDE.addOutput(I18n.get("tool.mimicbrush.no_block"));
            return;
        }
        refreshCandidates();
        MimicShapeEngine.VariantState v = new MimicShapeEngine.VariantState();
        v.full = selectedState;
        v.slab = slabBaseState;
        v.stair = stairBaseState;
        v.trapdoor = trapdoorBaseState;
        v.wall = wallBaseState;
        v.piston = pistonBaseState;
        v.pane = paneBaseState;
        v.daylight = daylightBaseState;
        v.chain = chainBaseState;
        v.lightningRod = lightningRodBaseState;
        v.endRod = endRodBaseState;
        v.flowerPot = flowerPotBaseState;
        v.wallSkull = wallSkullBaseState;
        v.skull = skullBaseState;
        v.lever = leverBaseState;
        v.button = buttonBaseState;
        v.wallSign = wallSignBaseState;
        v.pumpkinStem = pumpkinStemBaseState;
        v.fence = fenceBaseState;
        v.fenceGate = fenceGateBaseState;
        worldCanvas.voxelizeAndPlace(v);
    }

    // ==================== Tool 接口 ====================

    @Override
    public void render(AxiomWorldRenderContext ctx) {
        if (mode == 1) {
            // 等色彩模式:世界绘制交互(视角无关,不依赖正交开关)
            MimicColorCanvas.render(ctx);
        } else {
            // 等形状模式:世界表面画布(右键像素绘制 + 反馈渲染)
            worldCanvas.render(ctx);
        }
    }

    @Override
    public UserAction.ActionResult callAction(UserAction action, Object data) {
        // 等形状模式:Enter = 体素化放置;Ctrl+Z/Y = 笔画级撤销/重做
        // (无笔画历史时放行 Axiom 放置撤销/重做)
        if (mode == 0) {
            if (action == UserAction.ENTER) {
                voxelize();
                return UserAction.ActionResult.USED_STOP;
            }
            if (action == UserAction.UNDO && worldCanvas.canUndo()) {
                worldCanvas.undo();
                return UserAction.ActionResult.USED_STOP;
            }
            if (action == UserAction.REDO && worldCanvas.canRedo()) {
                worldCanvas.redo();
                return UserAction.ActionResult.USED_STOP;
            }
        }
        return UserAction.ActionResult.NOT_HANDLED;
    }

    /** 编辑器底部 [Enter] 提示(体素化)。 */
    @Override
    public String listenForEnter() {
        return I18n.get("tool.mimicbrush.enter_hint");
    }

    @Override
    public void reset() {
        // 保留未应用绘制(等色彩 pending / 世界画布数据跨工具切换存活,切回后可继续),
        // 但清掉绘制中状态(避免切回后松键意外应用半笔)
        MimicColorCanvas.resetPainting();
        worldCanvas.resetPainting();
    }

    // ==================== 工具侧边栏(参考 ModellingTool 排版) ====================

    @Override
    public void displayImguiOptions() {
        // 模式下拉:等形状转化 / 等色彩转化(占位,后续实现)
        String modeLabel = mode == 0
            ? I18n.get("tool.mimicbrush.mode_shape")
            : I18n.get("tool.mimicbrush.mode_color");
        if (ImGui.beginCombo("##mimicMode", modeLabel)) {
            if (ImGui.selectable(I18n.get("tool.mimicbrush.mode_shape"), mode == 0)) {
                if (mode != 0) {
                    mode = 0;
                }
            }
            if (ImGui.selectable(I18n.get("tool.mimicbrush.mode_color"), mode == 1)) {
                if (mode != 1) {
                    mode = 1;
                }
            }
            ImGui.endCombo();
        }
        ImGui.separator();

        if (mode == 0) {
            renderShapeOptions();
        } else {
            renderColorOptions();
        }
    }

    /** 等色彩模式侧边栏:绘制控件(始终可用)+ 正交视图(实验性开关门控)。 */
    private void renderColorOptions() {
        // ---- 绘制控件(视角无关,不依赖正交开关) ----
        ImGuiSafe.text(I18n.get("tool.mimicbrush.color_pick"));
        float[] c = MimicColorCanvas.getColour();
        if (ImGui.colorPicker3("##mimicColor", c)) {
            MimicColorCanvas.markColourDirty();
        }
        // 匹配方块实时预览(基础方块;多层时附玻璃层数)
        var matched = MimicColorCanvas.getCurrentMatch();
        if (matched != null) {
            var id = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(matched.base.getBlock());
            String suffix = matched.glasses.isEmpty() ? "" : " +" + matched.glasses.size() + " Glass";
            ImGuiSafe.text(I18n.get("tool.mimicbrush.match_block") + ": " + id + suffix);
        } else {
            ImGuiSafe.textDisabled(I18n.get("tool.mimicbrush.match_none"));
        }
        // 笔刷大小
        int[] bs = {MimicColorCanvas.getBrushSize()};
        if (ImGui.sliderInt(I18n.get("tool.mimicbrush.color_brush_size"), bs, 1, 5)) {
            MimicColorCanvas.setBrushSize(bs[0]);
        }
        // 层数(多层模式:1=纯基础,2~6=基础+玻璃叠层)
        int[] ly = {MimicColorCanvas.getLayers()};
        if (ImGui.sliderInt(I18n.get("tool.mimicbrush.color_layers"), ly, 1, 6)) {
            MimicColorCanvas.setLayers(ly[0]);
        }
        // 不使用玻璃(强制纯基础匹配)
        boolean ng = MimicColorCanvas.isNoGlass();
        if (ImGui.checkbox(I18n.get("tool.mimicbrush.no_glass"), ng)) {
            MimicColorCanvas.setNoGlass(!ng);
        }
        ImGui.separator();
        // 渐变笔刷:起点→终点颜色插值路径
        boolean gm = MimicColorCanvas.isGradientMode();
        if (ImGui.checkbox(I18n.get("tool.mimicbrush.gradient"), gm)) {
            MimicColorCanvas.setGradientMode(!gm);
        }
        if (gm) {
            float[] gs = MimicColorCanvas.getGradStart();
            if (ImGui.colorPicker3(I18n.get("tool.mimicbrush.gradient_start"), gs)) {
                MimicColorCanvas.markColourDirty();
            }
            float[] ge = MimicColorCanvas.getGradEnd();
            if (ImGui.colorPicker3(I18n.get("tool.mimicbrush.gradient_end"), ge)) {
                MimicColorCanvas.markColourDirty();
            }
        }
        ImGui.separator();
        // ---- PNG 导入(图章) ----
        ImGuiSafe.text(I18n.get("tool.mimicbrush.import_png"));
        java.util.List<String> imgs = ImageImport.listImages();
        if (!imgs.equals(MimicColorCanvas.getPngFiles())) {
            MimicColorCanvas.getPngFiles().clear();
            MimicColorCanvas.getPngFiles().addAll(imgs);
        }
        if (MimicColorCanvas.getPngFiles().isEmpty()) {
            ImGuiSafe.textDisabled(I18n.get("tool.mimicbrush.no_images"));
        } else {
            if (MimicColorCanvas.getSelectedPng() < 0) MimicColorCanvas.setSelectedPng(0);
            if (ImGui.beginCombo("##pngFile", MimicColorCanvas.getPngFiles().get(MimicColorCanvas.getSelectedPng()))) {
                for (int i = 0; i < MimicColorCanvas.getPngFiles().size(); i++) {
                    boolean sel = i == MimicColorCanvas.getSelectedPng();
                    if (ImGui.selectable(MimicColorCanvas.getPngFiles().get(i), sel)) {
                        MimicColorCanvas.setSelectedPng(i);
                    }
                    if (sel) ImGui.setItemDefaultFocus();
                }
                ImGui.endCombo();
            }
            if (ImGui.button(I18n.get("tool.mimicbrush.import_apply"))) {
                MimicColorCanvas.importPng(MimicColorCanvas.getPngFiles().get(MimicColorCanvas.getSelectedPng()));
            }
            ImGui.sameLine();
            if (ImGui.button(I18n.get("tool.mimicbrush.import_clear"))) {
                MimicColorCanvas.clearImport();
            }
            // 复制到剪贴板(始终显示;未导入时点击提示)
            if (ImGui.button(I18n.get("tool.mimicbrush.copy_clipboard"))) {
                MimicColorCanvas.copyImageToClipboard();
            }
            // 导入比例(图章尺寸 = 原图 × 比例,默认原图像素)
            float[] isc = {MimicColorCanvas.getImportScale()};
            if (ImGui.sliderFloat(I18n.get("tool.mimicbrush.import_scale"), isc, 0.1f, 10.0f)) {
                MimicColorCanvas.setImportScale(isc[0]);
            }
            if (MimicColorCanvas.isImportMode()) {
                ImGuiSafe.textDisabled(I18n.get("tool.mimicbrush.import_ok_size",
                    MimicColorCanvas.getImgWidth(), MimicColorCanvas.getImgHeight()));
            }
        }
        ImGui.separator();
        ImGuiSafe.textDisabled(I18n.get("tool.mimicbrush.color_hint"));
        ImGui.spacing();
    }

    /** 等形状模式侧边栏:世界绘制说明 + 体素化/清空/撤销 + 图层 + 参数 + PNG 图章 + 变体选择。 */
    private void renderShapeOptions() {
        // 面板渲染时也补一次默认值：让变体行从一开始就显示有效方块（stone 等），
        // 而不是空白 —— 否则用户看到的是"没选方块"，回车才发现放不下去。
        ensureVariantDefaults();
        ImGuiSafe.textDisabled(I18n.get("tool.mimicbrush.world_hint"));
        ImGui.spacing();
        // 已绘制面数(当前图层)+ 体素化按钮(等价 Enter)+ 清空当前图层
        ImGuiSafe.text(I18n.get("tool.mimicbrush.faces_painted", worldCanvas.paintedFaceCount()));
        if (ImGui.button(I18n.get("tool.mimicbrush.voxelize"))) {
            voxelize();
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("tool.mimicbrush.clear_layer"))) {
            worldCanvas.clearActiveLayer();
        }
        // 笔画撤销/重做(快捷键 Ctrl+Z / Ctrl+Y)
        if (ImGui.button(I18n.get("tool.mimicbrush.undo"))) {
            worldCanvas.undo();
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("tool.mimicbrush.redo"))) {
            worldCanvas.redo();
        }
        ImGui.separator();

        // ---- 图层列表:可见 checkbox + 点击切换当前层 + 删除;显示全部叠加开关 ----
        ImGuiSafe.text(I18n.get("tool.mimicbrush.layer"));
        ImGui.sameLine();
        boolean showAll = worldCanvas.isShowAllLayers();
        if (ImGui.checkbox(I18n.get("tool.mimicbrush.show_all"), showAll)) {
            worldCanvas.setShowAllLayers(!showAll);
        }
        if (ImGui.isItemHovered()) {
            ImGuiSafe.setTooltip(I18n.get("tool.mimicbrush.show_all_hint"));
        }
        for (int i = 0; i < worldCanvas.getLayerCount(); i++) {
            // selectable 默认占满整行,会覆盖删除按钮 → 显式限制宽度
            float selW = ImGui.getContentRegionAvailX() - 24f - 24f - 16f;
            if (selW < 40f) selW = 40f;
            boolean vis = worldCanvas.isLayerVisible(i);
            if (ImGui.checkbox("##layerVis" + i, vis)) {
                worldCanvas.toggleLayerVisible(i);
            }
            ImGui.sameLine();
            boolean active = i == worldCanvas.getActiveLayerIndex();
            if (ImGui.selectable(worldCanvas.getLayerName(i) + (active ? "  [x]" : ""), active, 0, selW, 0f)) {
                worldCanvas.setActiveLayer(i);
            }
            ImGui.sameLine();
            if (ImGui.smallButton("X##layerDel" + i)) {
                worldCanvas.deleteLayer(i);
            }
        }
        if (worldCanvas.getLayerCount() < MimicWorldCanvas.MAX_LAYERS) {
            if (ImGui.button(I18n.get("tool.mimicbrush.layer_new"))) {
                worldCanvas.newLayer();
            }
        }
        ImGui.separator();

        // 参数:单方块分辨率(8/16/32)/ 层数(1-6,互补固定开启)/ 笔刷大小(像素)
        if (ImGui.beginCombo(I18n.get("tool.mimicbrush.resolution"), String.valueOf(worldCanvas.res))) {
            for (int v : new int[]{8, 16, 32}) {
                if (ImGui.selectable(String.valueOf(v), worldCanvas.res == v)) {
                    worldCanvas.setRes(v);
                }
            }
            ImGui.endCombo();
        }
        if (ImGui.isItemHovered()) {
            ImGuiSafe.setTooltip(I18n.get("tool.mimicbrush.resolution_hint"));
        }
        int[] ly = {worldCanvas.layers};
        if (ImGui.sliderInt(I18n.get("tool.mimicbrush.layers"), ly, 1, 6)) {
            worldCanvas.layers = ly[0];
        }
        int[] bs = {worldCanvas.brushSize};
        if (ImGui.sliderInt(I18n.get("tool.mimicbrush.brush_size"), bs, 1, 16)) {
            worldCanvas.brushSize = bs[0];
        }
        // 突出:各层沿法线逐层收缩(形态学腐蚀)叠加放置,形成阶梯浮雕
        boolean eb = worldCanvas.emboss;
        if (ImGui.checkbox(I18n.get("tool.mimicbrush.emboss"), eb)) {
            worldCanvas.emboss = !eb;
        }
        if (ImGui.isItemHovered()) {
            ImGuiSafe.setTooltip(I18n.get("tool.mimicbrush.emboss_hint"));
        }
        if (worldCanvas.emboss) {
            int[] es = {worldCanvas.embossShrink};
            if (ImGui.sliderInt(I18n.get("tool.mimicbrush.emboss_shrink"), es, 0, 50)) {
                worldCanvas.embossShrink = es[0];
            }
        }
        ImGui.separator();

        // PNG 图章:文件选择 → 导入 → 右键在世界表面放置(中心对齐,透明跳过)
        ImGuiSafe.text(I18n.get("tool.mimicbrush.import_stamp"));
        java.util.List<String> stamps = ImageImport.listImages();
        if (!stamps.equals(MimicWorldCanvas.getPngFiles())) {
            MimicWorldCanvas.getPngFiles().clear();
            MimicWorldCanvas.getPngFiles().addAll(stamps);
        }
        if (MimicWorldCanvas.getPngFiles().isEmpty()) {
            ImGuiSafe.textDisabled(I18n.get("tool.mimicbrush.no_images"));
        } else {
            if (MimicWorldCanvas.getSelectedPng() < 0) MimicWorldCanvas.setSelectedPng(0);
            if (ImGui.beginCombo("##stampFile", MimicWorldCanvas.getPngFiles().get(MimicWorldCanvas.getSelectedPng()))) {
                for (int i = 0; i < MimicWorldCanvas.getPngFiles().size(); i++) {
                    boolean sel = i == MimicWorldCanvas.getSelectedPng();
                    if (ImGui.selectable(MimicWorldCanvas.getPngFiles().get(i), sel)) {
                        MimicWorldCanvas.setSelectedPng(i);
                    }
                    if (sel) ImGui.setItemDefaultFocus();
                }
                ImGui.endCombo();
            }
            if (ImGui.button(I18n.get("tool.mimicbrush.import_apply"))) {
                worldCanvas.importPng(MimicWorldCanvas.getPngFiles().get(MimicWorldCanvas.getSelectedPng()));
            }
            ImGui.sameLine();
            if (ImGui.button(I18n.get("tool.mimicbrush.stamp_clear"))) {
                worldCanvas.clearImport();
            }
            if (worldCanvas.isImportMode()) {
                ImGuiSafe.textDisabled(I18n.get("tool.mimicbrush.import_ok_size",
                    worldCanvas.getImgWidth(), worldCanvas.getImgHeight()));
                // 图章比例(0.1~10.0,变化自动重新导入)
                float[] isc = {worldCanvas.getImportScale()};
                if (ImGui.sliderFloat(I18n.get("tool.mimicbrush.import_scale"), isc, 0.1f, 10.0f)) {
                    worldCanvas.setImportScale(isc[0]);
                }
                // 二值化:阈值(亮度大于阈值填充)+ 黑白反转
                int[] th = {worldCanvas.getImportThreshold()};
                if (ImGui.sliderInt(I18n.get("tool.mimicbrush.threshold"), th, 0, 255)) {
                    worldCanvas.setImportThreshold(th[0]);
                }
                boolean iv = worldCanvas.isImportInvert();
                if (ImGui.checkbox(I18n.get("tool.mimicbrush.import_invert"), iv)) {
                    worldCanvas.setImportInvert(!iv);
                }
                ImGuiSafe.textDisabled(I18n.get("tool.mimicbrush.stamp_hint"));
            }
        }
        ImGui.separator();

        // 变体选择：外层容器（折叠菜单 + uiShowVariant 开关 + 文案）走统一的 VariantSelector，
        // 与其它 5 个工具完全一致 —— 此前这里带 DefaultOpen，是本项目唯一默认展开的变体选择器。
        // 内部仍是本工具自己的 20 族选择器（那一套的语义与 7 类变体开关不同，未合并）。
        VariantSelector.renderSection("mimic", this::renderBlockPickers);
    }

    /** 20 个方块族选择器(checkbox 开关 + 方块选择器)。 */
    /**
     * 变体选择区：色板 + **20 个方块族**。
     *
     * <p>族的渲染完全交给 {@link VariantFamilyGrid} —— 与 {@code BlockPalette} 的 8 槽位
     * 是**同一个组件**（此前这里是自己手写的 396 行循环，所以风格始终对不齐）。
     * 本方法只负责两件工具特有的事：色板行的托管、以及色板变化后应用到各族。
     */
    private void renderBlockPickers() {
        // 色板：首次使用前把 JSON 里的颜色静默载入共享色板（不触发匹配）。
        // 用 adoptConfigIfUnset 而非无条件覆盖：另一工具可能刚调过色板而配置尚未落盘。
        if (!swatchInited) {
            swatchInited = true;
            VariantColorSwatch.shared().adoptConfigIfUnset();
        }

        // 收集当前开关，仅供"色板应用到已勾选族"这次判断使用。
        //
        // 注意：**不要**在 render 之后把它写回字段 —— 各族绑定的 Toggler 是
        // `() -> useSlab, v -> useSlab = v`，勾选时**直接写字段**，这个数组并不会同步更新；
        // 若拿它回写，就会用旧值把用户刚做的改动覆盖掉 ——
        // 表现为"开关无法正常关闭"（用户实测反馈）。
        final boolean[] toggles = currentToggles();

        // 色板行：与其它工具**同一个组件**（BlockPalette.renderSwatch）。
        // 改颜色 → onChanged → 把颜色应用到已勾选的族。
        // 这里传的 lambda 用 currentToggles() 现取（而不是上面的数组）：
        // 那个数组是渲染前的快照，勾选不会更新它，拿它判断会用到过期的勾选状态。
        variantPalette.renderSwatch("mimic", () -> applySwatchToPickers(currentToggles()));
        // 与共享色板对齐本地显示值（另一工具可能刚改过）
        variantPalette.pullSwatchFromShared();

        // 20 个方块族：一行一族，由共享网格组件绘制（与 BlockPalette 同源）。
        // 勾选框直接写各自的 useXxx 字段（见上面的 Toggler 绑定），无需再写回。
        familyGrid.render(toggles);
    }

    /**
     * 收集 19 个开关（顺序 = {@link #familyGrid} 的族顺序，第 0 族「全块」无开关）。
     *
     * <p><b>只用于读取</b>（判断色板要应用到哪些族）。各族的勾选状态由 Toggler 直接写字段，
     * 不经过这个数组，所以它不会随点击更新 —— 切勿拿它回写字段。
     */
    private boolean[] currentToggles() {
        return new boolean[] {
            useSlab, useStairs, useTrapdoors, useWalls, usePistons, usePanes, useDaylightDetectors,
            useChains, useLightningRods, useEndRods, useFlowerPots, useWallSkulls, useSkulls,
            useLevers, useButtons, useWallSigns, usePumpkinStems, useFences, useFenceGates,
        };
    }

    /**
     * 把当前色板应用到 20 个选择器。
     *
     * <p>只动**已勾选**的选择器(各自的 {@code useXxx} 开关)。
     * 色板对该类别返回 {@code null}(没有可换色的同类方块,例如锁链 / 避雷针 /
     * 末地烛 / 花盆 / 拉杆 / 阳光探测器 / 活塞)时,该选择器保持原样 ——
     * 不会退化成一个形状不对的方块。
     */
    /**
     * 把当前色板应用到 20 族中**已勾选**的族。
     *
     * <p>族下标与 {@link VariantColorSwatch} 的 {@code M_*} 常量**一一对应**
     * （见 {@link #familyGrid} 的数组顺序），所以直接把下标当色板槽位用，无需映射表。
     *
     * <p>色板对某族返回 {@code null}（没有可换色的同类方块，例如锁链 / 避雷针 / 末地烛 /
     * 花盆 / 拉杆 / 阳光探测器 / 活塞）时该族保持原样，不会退化成形状不对的方块。
     *
     * <p>全块族没有开关，按"已勾选"处理（与旧行为一致）。
     */
    private void applySwatchToPickers(boolean[] toggles) {
        VariantColorSwatch sw = VariantColorSwatch.shared();
        for (int i = 0; i < familyGrid.size(); i++) {
            VariantFamilyGrid.Family f = familyGrid.family(i);
            if (f == null || f.stater() == null) continue;
            boolean enabled = f.hasToggle() ? isToggleOn(toggles, i) : true;
            f.stater().set(mimicSwatchApply(f.stater().get(), sw, i, enabled));
        }
    }

    /** 读第 {@code familyIndex} 族的开关（下标 = 族下标 - 1，因为第 0 族是全块）。 */
    private boolean isToggleOn(boolean[] toggles, int familyIndex) {
        int t = familyIndex - 1;
        return toggles != null && t >= 0 && t < toggles.length && toggles[t];
    }

    /**
     * 单个选择器的色板应用:开关关着、或色板对该类别无候选时原样返回。
     *
     * <p>{@code ServerCustomBlocks.getCustomOrVanillaStateFor} 是 Axiom 提供的
     * vanilla → {@link CustomBlockState} 入口(此类字段都是 {@code CustomBlockState},
     * 而色板按 vanilla 方块匹配)。
     */
    private static CustomBlockState mimicSwatchApply(CustomBlockState cur,
            VariantColorSwatch sw, int slot, boolean enabled) {
        if (!enabled) return cur;
        net.minecraft.world.level.block.state.BlockState state = sw.stateForMimicSlot(slot);
        if (state == null) return cur;
        CustomBlockState cbs = ServerCustomBlocks
            .getCustomOrVanillaStateFor(state);
        return cbs == null ? cur : cbs;
    }

    /**
     * 默认方块：优先 stone，取不到则全部方块的第一个。
     *
     * <p>同样必须用 {@code getAllBlocks()}（全部方块）而不是 {@code getBlocks()}（搜索结果），
     * 理由见 {@link #findBlockState(String)}。
     */
    private CustomBlockState findDefaultState() {
        try {
            var bl = EditorUI.getBlockList();
            var all = bl.getAllBlocks();
            if (all == null || all.isEmpty()) return null;
            for (var e : all) {
                if ("stone".equals(e.location().getPath())) return e.state();
            }
            return all.get(0).state();
        } catch (Throwable ignored) {
        }
        return null;
    }

}
