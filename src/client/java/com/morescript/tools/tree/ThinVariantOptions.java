package com.morescript.tools.tree;

import com.moulberry.axiom.custom_blocks.CustomBlockState;
import com.moulberry.axiom.custom_blocks.CustomBlockStateImplementation;
import com.moulberry.axiom.custom_blocks.ServerCustomBlocks;
import com.moulberry.axiom.editor.EditorUI;
import com.moulberry.axiom.editor.widgets.SelectBlockWidget;
import com.morescript.tools.mimic.MimicShapeEngine;
import com.morescript.tools.shared.BlockPalette;
import com.morescript.tools.shared.VariantColorSwatch;
import com.morescript.tools.shared.VariantFamilyGrid;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * 程序化树枝干 · **细枝 2D 专用的 20 族变体配置**（独立于 3D 变体选择）。
 *
 * <p>MimicBrush / BlockPalette 的经验：每个工具的变体选择是**各自独立**的状态，
 * 不能共享。树工具原先直接借用 MimicBrush 的族配置，导致：
 * 用户没配置 MimicBrush 时细枝全退化成锁链、且无法在树工具里调整细枝材质。
 *
 * <p>这里提供与 MimicBrush 相同的 {@link VariantFamilyGrid} 20 行 UI
 * （方块图标 + 勾选框 + 标签），状态、持久化、候选表全部独立：
 * <ul>
 *   <li>UI/状态：{@link #render()} 与各族 {@code useXxx} 开关；</li>
 *   <li>执行：{@link #ensureDefaults()} → {@link #refreshCandidates()} →
 *       {@link #variantState()} 得到细枝管线用的 80 码族状态；</li>
 *   <li>持久化：{@link #writeNbt}/{@link #readNbt}（写在 Patina 的 tree 子 tag 里）。</li>
 * </ul>
 *
 * <p>默认方块优先从 Axiom 方块列表解析（保证 UI 的 blockStateButton 拿到真实
 * CustomBlockState）；列表未就绪时该族暂不显示，等下一帧再解析。
 */
public final class ThinVariantOptions {

    /** 20 族默认方块 id（顺序 = 族下标 = {@link #grid} 顺序）。与 MimicBrush 保持一致。 */
    private static final String[] FAMILY_DEFAULTS = {
        "minecraft:oak_log",                   //  0 全块（树工具改成原木）
        "minecraft:oak_slab",                  //  1 半砖
        "minecraft:oak_stairs",                //  2 楼梯
        "minecraft:oak_trapdoor",              //  3 活板门
        "minecraft:cobblestone_wall",          //  4 墙
        "minecraft:piston",                    //  5 活塞
        "minecraft:glass_pane",                //  6 玻璃板
        "minecraft:daylight_detector",         //  7 阳光探测器
        "minecraft:iron_chain",                //  8 锁链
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

    /** 20 族本地化 key。 */
    private static final String[] FAMILY_KEYS = {
        "tool.patina.tree.family_full",
        "tool.patina.tree.family_slab",
        "tool.patina.tree.family_stair",
        "tool.patina.tree.family_trapdoor",
        "tool.patina.tree.family_wall",
        "tool.patina.tree.family_piston",
        "tool.patina.tree.family_pane",
        "tool.patina.tree.family_daylight",
        "tool.patina.tree.family_chain",
        "tool.patina.tree.family_lightning_rod",
        "tool.patina.tree.family_end_rod",
        "tool.patina.tree.family_flower_pot",
        "tool.patina.tree.family_wall_skull",
        "tool.patina.tree.family_skull",
        "tool.patina.tree.family_lever",
        "tool.patina.tree.family_button",
        "tool.patina.tree.family_wall_sign",
        "tool.patina.tree.family_pumpkin_stem",
        "tool.patina.tree.family_fence",
        "tool.patina.tree.family_fence_gate",
    };

    /** NBT 字段名（与族下标一一对应）。 */
    private static final String[] NBT_KEYS = {
        "full", "slab", "stair", "trapdoor", "wall", "piston", "pane", "daylight",
        "chain", "lightningRod", "endRod", "flowerPot", "wallSkull", "skull",
        "lever", "button", "wallSign", "pumpkinStem", "fence", "fenceGate",
    };

    // ---- 20 族方块状态（null = 尚未解析到） ----
    private CustomBlockState full, slab, stair, trapdoor, wall, piston, pane, daylight;
    private CustomBlockState chain, lightningRod, endRod, flowerPot, wallSkull, skull;
    private CustomBlockState lever, button, wallSign, pumpkinStem, fence, fenceGate;

    // ---- 19 个候选开关（全块族无开关） ----
    private boolean useSlab = true, useStairs = true, useTrapdoors = true, useWalls = true;
    private boolean usePistons = true, usePanes = true, useDaylightDetectors = true;
    private boolean useChains = true, useLightningRods = true, useEndRods = true;
    private boolean useFlowerPots = true, useWallSkulls = true, useSkulls = true;
    private boolean useLevers = true, useButtons = true, useWallSigns = true;
    private boolean usePumpkinStems = true, useFences = true, useFenceGates = true;

    private final SelectBlockWidget[] pickers = new SelectBlockWidget[20];
    private final VariantFamilyGrid grid;
    /** 色板行：与 MimicBrush / BlockPalette 共用同一个组件与共享色板。 */
    private final BlockPalette variantPalette = new BlockPalette();
    private boolean swatchInited;

    public ThinVariantOptions() {
        for (int i = 0; i < pickers.length; i++) {
            pickers[i] = new SelectBlockWidget(true);
        }
        grid = new VariantFamilyGrid(new VariantFamilyGrid.Family[] {
            VariantFamilyGrid.Family.alwaysOn(FAMILY_KEYS[0], 4300, () -> defaultFor(0), pickers[0],
                VariantFamilyGrid.stater(() -> full, s -> full = s)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[1], 4301, () -> defaultFor(1), pickers[1],
                VariantFamilyGrid.stater(() -> slab, s -> slab = s),
                VariantFamilyGrid.toggler(() -> useSlab, v -> useSlab = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[2], 4302, () -> defaultFor(2), pickers[2],
                VariantFamilyGrid.stater(() -> stair, s -> stair = s),
                VariantFamilyGrid.toggler(() -> useStairs, v -> useStairs = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[3], 4303, () -> defaultFor(3), pickers[3],
                VariantFamilyGrid.stater(() -> trapdoor, s -> trapdoor = s),
                VariantFamilyGrid.toggler(() -> useTrapdoors, v -> useTrapdoors = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[4], 4304, () -> defaultFor(4), pickers[4],
                VariantFamilyGrid.stater(() -> wall, s -> wall = s),
                VariantFamilyGrid.toggler(() -> useWalls, v -> useWalls = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[5], 4305, () -> defaultFor(5), pickers[5],
                VariantFamilyGrid.stater(() -> piston, s -> piston = s),
                VariantFamilyGrid.toggler(() -> usePistons, v -> usePistons = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[6], 4306, () -> defaultFor(6), pickers[6],
                VariantFamilyGrid.stater(() -> pane, s -> pane = s),
                VariantFamilyGrid.toggler(() -> usePanes, v -> usePanes = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[7], 4307, () -> defaultFor(7), pickers[7],
                VariantFamilyGrid.stater(() -> daylight, s -> daylight = s),
                VariantFamilyGrid.toggler(() -> useDaylightDetectors, v -> useDaylightDetectors = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[8], 4308, () -> defaultFor(8), pickers[8],
                VariantFamilyGrid.stater(() -> chain, s -> chain = s),
                VariantFamilyGrid.toggler(() -> useChains, v -> useChains = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[9], 4309, () -> defaultFor(9), pickers[9],
                VariantFamilyGrid.stater(() -> lightningRod, s -> lightningRod = s),
                VariantFamilyGrid.toggler(() -> useLightningRods, v -> useLightningRods = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[10], 4310, () -> defaultFor(10), pickers[10],
                VariantFamilyGrid.stater(() -> endRod, s -> endRod = s),
                VariantFamilyGrid.toggler(() -> useEndRods, v -> useEndRods = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[11], 4311, () -> defaultFor(11), pickers[11],
                VariantFamilyGrid.stater(() -> flowerPot, s -> flowerPot = s),
                VariantFamilyGrid.toggler(() -> useFlowerPots, v -> useFlowerPots = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[12], 4312, () -> defaultFor(12), pickers[12],
                VariantFamilyGrid.stater(() -> wallSkull, s -> wallSkull = s),
                VariantFamilyGrid.toggler(() -> useWallSkulls, v -> useWallSkulls = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[13], 4313, () -> defaultFor(13), pickers[13],
                VariantFamilyGrid.stater(() -> skull, s -> skull = s),
                VariantFamilyGrid.toggler(() -> useSkulls, v -> useSkulls = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[14], 4314, () -> defaultFor(14), pickers[14],
                VariantFamilyGrid.stater(() -> lever, s -> lever = s),
                VariantFamilyGrid.toggler(() -> useLevers, v -> useLevers = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[15], 4315, () -> defaultFor(15), pickers[15],
                VariantFamilyGrid.stater(() -> button, s -> button = s),
                VariantFamilyGrid.toggler(() -> useButtons, v -> useButtons = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[16], 4316, () -> defaultFor(16), pickers[16],
                VariantFamilyGrid.stater(() -> wallSign, s -> wallSign = s),
                VariantFamilyGrid.toggler(() -> useWallSigns, v -> useWallSigns = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[17], 4317, () -> defaultFor(17), pickers[17],
                VariantFamilyGrid.stater(() -> pumpkinStem, s -> pumpkinStem = s),
                VariantFamilyGrid.toggler(() -> usePumpkinStems, v -> usePumpkinStems = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[18], 4318, () -> defaultFor(18), pickers[18],
                VariantFamilyGrid.stater(() -> fence, s -> fence = s),
                VariantFamilyGrid.toggler(() -> useFences, v -> useFences = v)),
            VariantFamilyGrid.Family.of(FAMILY_KEYS[19], 4319, () -> defaultFor(19), pickers[19],
                VariantFamilyGrid.stater(() -> fenceGate, s -> fenceGate = s),
                VariantFamilyGrid.toggler(() -> useFenceGates, v -> useFenceGates = v)),
        });
    }

    /** 渲染 20 族变体选择（一行一族；顶部复用共享色板，可批量给勾选的族换色）。 */
    public void render() {
        if (!swatchInited) {
            swatchInited = true;
            VariantColorSwatch.shared().adoptConfigIfUnset();
        }
        // 色板行：与 MimicBrush 用**同一个** BlockPalette.renderSwatch + 共享色板。
        // 改色 → 只应用到"已勾选"的族（与 MimicBrush 语义一致）。
        final boolean[] toggles = currentToggles();
        variantPalette.renderSwatch("patina_tree_thin",
            () -> applySwatchToFamilies(currentToggles()));
        variantPalette.pullSwatchFromShared();
        grid.render(toggles);
    }

    /** 把当前色板应用到已勾选的 20 族（族下标与 {@link VariantColorSwatch#M_FULL} 等槽位一一对应）。 */
    private void applySwatchToFamilies(boolean[] toggles) {
        VariantColorSwatch sw = VariantColorSwatch.shared();
        for (int i = 0; i < grid.size(); i++) {
            VariantFamilyGrid.Family f = grid.family(i);
            if (f == null || f.stater() == null) continue;
            boolean enabled = f.hasToggle() ? isToggleOn(toggles, i) : true;
            f.stater().set(swatchApply(f.stater().get(), sw, i, enabled));
        }
    }

    /** 读第 {@code familyIndex} 族的开关（下标 = 族下标 - 1，第 0 族全块无开关）。 */
    private boolean isToggleOn(boolean[] toggles, int familyIndex) {
        int t = familyIndex - 1;
        return toggles != null && t >= 0 && t < toggles.length && toggles[t];
    }

    /** 单族换色：开关关着或色板对该类无候选时原样返回（不会把形状改坏）。 */
    private static CustomBlockState swatchApply(CustomBlockState cur, VariantColorSwatch sw,
                                                int slot, boolean enabled) {
        if (!enabled) return cur;
        BlockState state = sw.stateForMimicSlot(slot);
        if (state == null) return cur;
        CustomBlockState cbs = ServerCustomBlocks.getCustomOrVanillaStateFor(state);
        return cbs == null ? cur : cbs;
    }

    /** 补齐未解析的默认族（方块列表就绪后调用；幂等）。 */
    public void ensureDefaults() {
        for (int i = 0; i < 20; i++) {
            if (familyState(i) == null) {
                setFamilyState(i, defaultFor(i));
            }
        }
    }

    /** 用当前 19 个开关刷新 80 码候选表（null 族自动关闭）。 */
    public void refreshCandidates() {
        refreshCandidates(variantState());
    }

    /**
     * 用「19 个开关 × effective 中的非空族」刷新候选表。
     *
     * <p>树工具执行时会把 {@link ThinFamilies#ensure} 补齐后的状态传进来，
     * 这样才能做到：**勾选关掉的族一定不参与匹配**，同时方块列表未就绪也不至于没有候选。
     */
    public void refreshCandidates(MimicShapeEngine.VariantState effective) {
        MimicShapeEngine.VariantState s = effective != null ? effective : variantState();
        MimicShapeEngine.refreshCandidates(
            s.full != null,
            useSlab && s.slab != null,
            useStairs && s.stair != null,
            useTrapdoors && s.trapdoor != null,
            useWalls && s.wall != null,
            usePistons && s.piston != null,
            usePanes && s.pane != null,
            useDaylightDetectors && s.daylight != null,
            useChains && s.chain != null,
            useLightningRods && s.lightningRod != null,
            useEndRods && s.endRod != null,
            useFlowerPots && s.flowerPot != null,
            useWallSkulls && s.wallSkull != null,
            useSkulls && s.skull != null,
            useLevers && s.lever != null,
            useButtons && s.button != null,
            useWallSigns && s.wallSign != null,
            usePumpkinStems && s.pumpkinStem != null,
            useFences && s.fence != null,
            useFenceGates && s.fenceGate != null);
    }

    /** 导出 80 码族状态（给细枝 2D 管线）。 */
    public MimicShapeEngine.VariantState variantState() {
        MimicShapeEngine.VariantState v = new MimicShapeEngine.VariantState();
        v.full = full;
        v.slab = slab;
        v.stair = stair;
        v.trapdoor = trapdoor;
        v.wall = wall;
        v.piston = piston;
        v.pane = pane;
        v.daylight = daylight;
        v.chain = chain;
        v.lightningRod = lightningRod;
        v.endRod = endRod;
        v.flowerPot = flowerPot;
        v.wallSkull = wallSkull;
        v.skull = skull;
        v.lever = lever;
        v.button = button;
        v.wallSign = wallSign;
        v.pumpkinStem = pumpkinStem;
        v.fence = fence;
        v.fenceGate = fenceGate;
        return v;
    }

    /** 至少解析到一族（用于判断 UI/执行是否就绪）。 */
    public boolean isReady() {
        return full != null || chain != null || trapdoor != null || fence != null || wall != null;
    }

    // ==================== NBT ====================

    public void writeNbt(CompoundTag tag) {
        for (int i = 0; i < 20; i++) {
            CustomBlockState s = familyState(i);
            if (s != null) {
                tag.putString("thinFam." + NBT_KEYS[i], idOf(s));
            }
        }
        tag.putBoolean("thinUse.slab", useSlab);
        tag.putBoolean("thinUse.stair", useStairs);
        tag.putBoolean("thinUse.trapdoor", useTrapdoors);
        tag.putBoolean("thinUse.wall", useWalls);
        tag.putBoolean("thinUse.piston", usePistons);
        tag.putBoolean("thinUse.pane", usePanes);
        tag.putBoolean("thinUse.daylight", useDaylightDetectors);
        tag.putBoolean("thinUse.chain", useChains);
        tag.putBoolean("thinUse.lightningRod", useLightningRods);
        tag.putBoolean("thinUse.endRod", useEndRods);
        tag.putBoolean("thinUse.flowerPot", useFlowerPots);
        tag.putBoolean("thinUse.wallSkull", useWallSkulls);
        tag.putBoolean("thinUse.skull", useSkulls);
        tag.putBoolean("thinUse.lever", useLevers);
        tag.putBoolean("thinUse.button", useButtons);
        tag.putBoolean("thinUse.wallSign", useWallSigns);
        tag.putBoolean("thinUse.pumpkinStem", usePumpkinStems);
        tag.putBoolean("thinUse.fence", useFences);
        tag.putBoolean("thinUse.fenceGate", useFenceGates);
    }

    public void readNbt(CompoundTag tag) {
        for (int i = 0; i < 20; i++) {
            String key = "thinFam." + NBT_KEYS[i];
            if (tag.contains(key)) {
                CustomBlockState s = resolveState(tag.getStringOr(key, ""));
                if (s != null) {
                    setFamilyState(i, s);
                }
            }
        }
        useSlab = tag.getBooleanOr("thinUse.slab", useSlab);
        useStairs = tag.getBooleanOr("thinUse.stair", useStairs);
        useTrapdoors = tag.getBooleanOr("thinUse.trapdoor", useTrapdoors);
        useWalls = tag.getBooleanOr("thinUse.wall", useWalls);
        usePistons = tag.getBooleanOr("thinUse.piston", usePistons);
        usePanes = tag.getBooleanOr("thinUse.pane", usePanes);
        useDaylightDetectors = tag.getBooleanOr("thinUse.daylight", useDaylightDetectors);
        useChains = tag.getBooleanOr("thinUse.chain", useChains);
        useLightningRods = tag.getBooleanOr("thinUse.lightningRod", useLightningRods);
        useEndRods = tag.getBooleanOr("thinUse.endRod", useEndRods);
        useFlowerPots = tag.getBooleanOr("thinUse.flowerPot", useFlowerPots);
        useWallSkulls = tag.getBooleanOr("thinUse.wallSkull", useWallSkulls);
        useSkulls = tag.getBooleanOr("thinUse.skull", useSkulls);
        useLevers = tag.getBooleanOr("thinUse.lever", useLevers);
        useButtons = tag.getBooleanOr("thinUse.button", useButtons);
        useWallSigns = tag.getBooleanOr("thinUse.wallSign", useWallSigns);
        usePumpkinStems = tag.getBooleanOr("thinUse.pumpkinStem", usePumpkinStems);
        useFences = tag.getBooleanOr("thinUse.fence", useFences);
        useFenceGates = tag.getBooleanOr("thinUse.fenceGate", useFenceGates);
    }

    // ==================== 内部 ====================

    private boolean[] currentToggles() {
        return new boolean[] {
            useSlab, useStairs, useTrapdoors, useWalls, usePistons, usePanes, useDaylightDetectors,
            useChains, useLightningRods, useEndRods, useFlowerPots, useWallSkulls, useSkulls,
            useLevers, useButtons, useWallSigns, usePumpkinStems, useFences, useFenceGates,
        };
    }

    /** 族下标 → 默认方块（Axiom 方块列表优先；未就绪时按 500ms 节流重试）。 */
    private CustomBlockState defaultFor(int familyIndex) {
        CustomBlockState cur = familyState(familyIndex);
        if (cur != null) return cur;
        CustomBlockState s = resolveFromBlockList(FAMILY_DEFAULTS[familyIndex]);
        if (s == null) {
            s = resolveFromBlockList("minecraft:stone");
        }
        if (s != null) {
            setFamilyState(familyIndex, s);
        }
        return s;
    }

    private CustomBlockState resolveState(String idStr) {
        CustomBlockState s = resolveFromBlockList(idStr);
        if (s != null) return s;
        // 列表未就绪时用原版状态兜底（仅执行期用，不参与 UI 渲染）
        try {
            Identifier id = Identifier.tryParse(idStr);
            if (id == null) return null;
            Block b = BuiltInRegistries.BLOCK.getValue(id);
            if (b == null) return null;
            return new CustomBlockStateImplementation(null, b.defaultBlockState(),
                new Property<?>[0], new Comparable<?>[0]);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static CustomBlockState resolveFromBlockList(String idStr) {
        try {
            Identifier id = Identifier.tryParse(idStr);
            if (id == null) return null;
            var bl = EditorUI.getBlockList();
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

    private static String idOf(CustomBlockState s) {
        try {
            BlockState vanilla = s.getVanillaState();
            return BuiltInRegistries.BLOCK.getKey(vanilla.getBlock()).toString();
        } catch (Throwable t) {
            return "minecraft:stone";
        }
    }

    private CustomBlockState familyState(int i) {
        return switch (i) {
            case 0 -> full;
            case 1 -> slab;
            case 2 -> stair;
            case 3 -> trapdoor;
            case 4 -> wall;
            case 5 -> piston;
            case 6 -> pane;
            case 7 -> daylight;
            case 8 -> chain;
            case 9 -> lightningRod;
            case 10 -> endRod;
            case 11 -> flowerPot;
            case 12 -> wallSkull;
            case 13 -> skull;
            case 14 -> lever;
            case 15 -> button;
            case 16 -> wallSign;
            case 17 -> pumpkinStem;
            case 18 -> fence;
            case 19 -> fenceGate;
            default -> null;
        };
    }

    private void setFamilyState(int i, CustomBlockState s) {
        switch (i) {
            case 0 -> full = s;
            case 1 -> slab = s;
            case 2 -> stair = s;
            case 3 -> trapdoor = s;
            case 4 -> wall = s;
            case 5 -> piston = s;
            case 6 -> pane = s;
            case 7 -> daylight = s;
            case 8 -> chain = s;
            case 9 -> lightningRod = s;
            case 10 -> endRod = s;
            case 11 -> flowerPot = s;
            case 12 -> wallSkull = s;
            case 13 -> skull = s;
            case 14 -> lever = s;
            case 15 -> button = s;
            case 16 -> wallSign = s;
            case 17 -> pumpkinStem = s;
            case 18 -> fence = s;
            case 19 -> fenceGate = s;
            default -> {
            }
        }
    }
}

