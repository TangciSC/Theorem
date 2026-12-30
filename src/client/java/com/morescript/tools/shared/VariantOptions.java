package com.morescript.tools.shared;

import net.minecraft.nbt.CompoundTag;

/**
 * 方块变体类别开关的参数对象（位掩码）。
 *
 * <p><b>为什么存在</b>：此前这 7 个类别是 7 个独立的 {@code boolean} 位置参数，
 * 在 {@code VoxelizationHelper} 中出现约 20 次，并按位置跨 JNI 边界传递 ——
 * 顺序错一个就会静默产出错误形状，新增第 8 个类别则要改动每一个签名。
 * 改为位掩码后，<b>新增类别 = 追加一个 bit</b>，调用链上的签名零变更。
 *
 * <p><b>本类现在只是 {@link VariantKind} 的薄包装</b>：位、NBT 键名、界面文案、
 * 槽位映射全部由枚举派生。新增类别只需在 {@link VariantKind} 末尾加一行。
 * （此前这里有 4 张各自维护的表：位常量 / COUNT / NBT_KEYS / 位序注释，
 * 与 {@code BlockPalette} 里的 3 张表靠"顺序一致"维系 —— 编译器检查不到。）
 *
 * <p><b>位序契约</b>：位序 = {@link VariantKind} 的声明顺序，与 Rust 侧
 * {@code variant_core::VARIANT_*} 一一对应。新增类别必须<b>追加在枚举末尾</b>，
 * 并同步 Rust 侧的位与 {@code VARIANT_COUNT}，使两侧漂移能在启动握手时被发现
 * （{@code protocol_signature()}，见 ADR-002 §2.1）。
 *
 * <p><b>NBT 兼容</b>：键名由 {@link VariantKind#nbtKey()} 提供，与旧实现逐字相同
 * （{@code useSlabs} 等），且缺键时默认为 {@code true} —— 与旧
 * {@code loadCommonSettings} 行为一致，旧存档可无缝读取。
 */
public final class VariantOptions {

    // ---- 位常量（保持旧的公开名字，调用点无需改动）----

    public static final int SLABS              = VariantKind.SLABS.bit();
    public static final int STAIRS             = VariantKind.STAIRS.bit();
    public static final int TRAPDOORS          = VariantKind.TRAPDOORS.bit();
    public static final int PISTONS            = VariantKind.PISTONS.bit();
    public static final int WALLS              = VariantKind.WALLS.bit();
    public static final int PANES              = VariantKind.PANES.bit();
    public static final int DAYLIGHT_DETECTORS = VariantKind.DAYLIGHT_DETECTORS.bit();

    /** 当前类别数（派生自枚举）。 */
    public static final int COUNT = VariantKind.COUNT;
    /** 全部类别开启（派生自枚举）。 */
    public static final int ALL = VariantKind.ALL;

    /*
     * 防漂移断言：确认枚举的声明顺序与上面的位常量一致。
     *
     * 这个检查不是多余的 —— 位序是**跨语言契约**（Rust variant_core），
     * 而"顺序一致"是编译器无法检查的性质。枚举被人插到中间、或上面某个
     * 常量手滑写错位，都会在**运行期静默产出错误形状**：
     * 用户勾了"台阶"，实际生成楼梯。宁可在这里立刻抛出。
     */
    static {
        for (VariantKind k : VariantKind.ALL_KINDS) {
            int expected = 1 << k.ordinal();
            int actual = switch (k) {
                case SLABS              -> SLABS;
                case STAIRS             -> STAIRS;
                case TRAPDOORS          -> TRAPDOORS;
                case PISTONS            -> PISTONS;
                case WALLS              -> WALLS;
                case PANES              -> PANES;
                case DAYLIGHT_DETECTORS -> DAYLIGHT_DETECTORS;
            };
            if (expected != actual) {
                throw new IllegalStateException(
                    "变体位序漂移: " + k + " 期望 0x" + Integer.toHexString(expected)
                    + " 实际 0x" + Integer.toHexString(actual)
                    + " —— 位序与 Rust variant_core 是跨语言契约，不可调换顺序");
            }
        }
    }

    private int mask;

    /** 默认全部类别开启（与旧实现的字段初值一致）。 */
    public VariantOptions() {
        this.mask = ALL;
    }

    public VariantOptions(int mask) {
        this.mask = mask & ALL;
    }

    /** 全部开启。 */
    public static VariantOptions all() {
        return new VariantOptions(ALL);
    }

    /** 仅 TYPE_FULL（全部类别关闭）。 */
    public static VariantOptions none() {
        return new VariantOptions(0);
    }

    /** 原始位掩码，用于跨 JNI 传递。 */
    public int mask() {
        return mask;
    }

    public boolean has(int bit) {
        return (mask & bit) != 0;
    }

    public void set(int bit, boolean on) {
        if (on) {
            mask |= bit;
        } else {
            mask &= ~bit;
        }
    }

    // ---- 具名访问器（可读性；内部仍是同一份掩码）----

    public boolean slabs()              { return has(SLABS); }
    public boolean stairs()             { return has(STAIRS); }
    public boolean trapdoors()          { return has(TRAPDOORS); }
    public boolean pistons()            { return has(PISTONS); }
    public boolean walls()              { return has(WALLS); }
    public boolean panes()              { return has(PANES); }
    public boolean daylightDetectors()  { return has(DAYLIGHT_DETECTORS); }

    /** 按枚举类别查询（供统一渲染路径使用，避免调用方自己算位）。 */
    public boolean has(VariantKind kind) {
        return has(kind.bit());
    }

    /** 按枚举类别设置。 */
    public void set(VariantKind kind, boolean on) {
        set(kind.bit(), on);
    }

    // ---- 与 BlockPalette.renderImGui 的 boolean[] 桥接 ----

    /** 导出为 {@code boolean[COUNT]}（下标 = 枚举 ordinal = 位序），供 ImGui 渲染。 */
    public boolean[] toToggleArray() {
        boolean[] t = new boolean[COUNT];
        for (VariantKind k : VariantKind.ALL_KINDS) {
            t[k.ordinal()] = has(k);
        }
        return t;
    }

    /** 从 ImGui 回写的 {@code boolean[]} 读回（长度不足的位保持原值）。 */
    public void fromToggleArray(boolean[] toggles) {
        if (toggles == null) return;
        for (VariantKind k : VariantKind.ALL_KINDS) {
            if (k.ordinal() < toggles.length) set(k, toggles[k.ordinal()]);
        }
    }

    // ---- NBT ----

    /** 写入 NBT（键名 = prefix + 旧键名，prefix 可为空串）。 */
    public void writeNbt(CompoundTag tag, String prefix) {
        for (VariantKind k : VariantKind.ALL_KINDS) {
            tag.putBoolean(prefix + k.nbtKey(), has(k));
        }
    }

    /**
     * 从 NBT 读取，<b>缺键时该位默认为 true</b>。
     *
     * <p>与旧 {@code AbstractVoxelTool.loadCommonSettings} 的
     * {@code tag.contains(k) ? get(k) : true} 逐字等价（该类的旧字段初值为 true）。
     *
     * @see #readNbtPresentOnly 另一套语义，勿混用
     */
    public void readNbt(CompoundTag tag, String prefix) {
        for (VariantKind k : VariantKind.ALL_KINDS) {
            String key = prefix + k.nbtKey();
            set(k, !tag.contains(key) || tag.getBooleanOr(key, false));
        }
    }

    /**
     * 从 NBT 读取，<b>仅在键存在时赋值</b>，缺键则保留当前值。
     *
     * <p>与旧 {@code AetherFlowTool} / {@code MagnetMode} 的
     * {@code if (tag.contains(k)) x = get(k);} 逐字等价。
     *
     * <p><b>为何存在两套语义</b>：这两处的旧字段声明没有初始化器
     * （{@code private boolean useSlabs, ...;} → Java 默认 false），
     * 因此它们的「缺键默认」是 <b>false</b>，而 {@code AbstractVoxelTool} 是 <b>true</b>。
     * 这是重构前即存在的不一致；为保持行为逐字不变而保留两个方法，
     * 未擅自统一（会改变首次使用时的默认变体集合）。
     */
    public void readNbtPresentOnly(CompoundTag tag, String prefix) {
        for (VariantKind k : VariantKind.ALL_KINDS) {
            String key = prefix + k.nbtKey();
            if (tag.contains(key)) set(k, tag.getBooleanOr(key, false));
        }
    }

    public void writeNbt(CompoundTag tag) {
        writeNbt(tag, "");
    }

    public void readNbt(CompoundTag tag) {
        readNbt(tag, "");
    }

    @Override
    public String toString() {
        return "VariantOptions[mask=0x" + Integer.toHexString(mask) + "]";
    }
}
