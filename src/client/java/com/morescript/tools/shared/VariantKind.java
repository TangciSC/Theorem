package com.morescript.tools.shared;

/**
 * 方块变体类别的**单一数据源**。
 *
 * <h2>为什么要有这个枚举</h2>
 * 在此之前，"新增一个变体类别"要同时改 **6 处**，且它们之间只有注释维系一致性：
 * <ol>
 *   <li>{@code VariantOptions} 的位常量</li>
 *   <li>{@code VariantOptions.COUNT}</li>
 *   <li>{@code VariantOptions.NBT_KEYS}（顺序必须与位序一致）</li>
 *   <li>{@code BlockPalette.SLOT_*} 槽位常量</li>
 *   <li>{@code BlockPalette.SLOT_I18N_KEYS}（顺序必须与槽位一致）</li>
 *   <li>{@code BlockPalette.VARIANT_BIT_TO_SLOT}（位 → 槽位的映射表）</li>
 * </ol>
 * 漏改任何一处都是**静默失效**：勾选框还在、端口还亮着，但勾的东西落到别的类别上。
 * 这些表全部靠"顺序一致"维系，而顺序一致是编译器无法检查的性质。
 *
 * <p>改成枚举后，<b>新增类别 = 在末尾加一行</b>：
 * <pre>{@code
 * HONEY_BLOCKS("useHoneyBlocks", "tool.palette.slot_honey", SLOT_HONEY_BLOCK),
 * }</pre>
 * 其余所有表（位、NBT 键、i18n key、槽位映射、COUNT）都从枚举派生。
 *
 * <h2>位序契约（不可违反）</h2>
 * <b>枚举的声明顺序就是位序</b>：{@code ordinal()} 即 {@code 1 << ordinal} 的位移量。
 * 这个顺序与 Rust 侧 {@code variant_core::VARIANT_*} 一一对应，两侧漂移由
 * {@code protocol_signature()} 的启动握手负责发现。
 *
 * <p><b>因此新类别只能追加在末尾</b>，不能插在中间、不能调换顺序 ——
 * 那会让所有已保存的 NBT / 预设 / 位掩码错位。
 */
public enum VariantKind {
    /** 台阶。 */
    SLABS("useSlabs", "tool.palette.slot_slab", BlockPalette.SLOT_SLAB),
    /** 楼梯。 */
    STAIRS("useStairs", "tool.palette.slot_stair", BlockPalette.SLOT_STAIR),
    /** 活板门。 */
    TRAPDOORS("useTrapdoors", "tool.palette.slot_trapdoor", BlockPalette.SLOT_TRAPDOOR),
    /** 活塞。 */
    PISTONS("usePistons", "tool.palette.slot_piston", BlockPalette.SLOT_PISTON),
    /** 墙。 */
    WALLS("useWalls", "tool.palette.slot_wall", BlockPalette.SLOT_WALL),
    /** 玻璃板。 */
    PANES("usePanes", "tool.palette.slot_pane", BlockPalette.SLOT_PANE),
    /** 阳光传感器。 */
    DAYLIGHT_DETECTORS("useDaylightDetectors", "tool.palette.slot_daylight_detector",
                       BlockPalette.SLOT_DAYLIGHT_DETECTOR);

    /**
     * NBT 键名（与旧实现逐字相同以保证存档兼容）。
     *
     * <p>注意是**旧键名**，不是枚举名：{@code useSlabs} 而非 {@code SLABS}。
     * 改成枚举名会让所有旧存档的变体开关丢失（缺键时默认 true，表现为"全开"）。
     */
    private final String nbtKey;
    /** 界面文案的 i18n key（短名，如「台阶」）。 */
    private final String i18nKey;
    /** 对应的 {@link BlockPalette.SLOT_*} 槽位下标。 */
    private final int slot;

    VariantKind(String nbtKey, String i18nKey, int slot) {
        this.nbtKey = nbtKey;
        this.i18nKey = i18nKey;
        this.slot = slot;
    }

    /** 该类别在位掩码中的位（{@code 1 << ordinal()}）。 */
    public int bit() {
        return 1 << ordinal();
    }

    /** NBT 键名（不含前缀）。 */
    public String nbtKey() {
        return nbtKey;
    }

    /** 界面文案 i18n key。 */
    public String i18nKey() {
        return i18nKey;
    }

    /** 对应槽位下标（见 {@code BlockPalette.SLOT_*}）。 */
    public int slot() {
        return slot;
    }

    /** 类别数（位序契约的另一半：Rust 侧 {@code VARIANT_COUNT} 必须相等）。 */
    public static final int COUNT = values().length;

    /** 全部类别开启的掩码。 */
    public static final int ALL = (1 << COUNT) - 1;

    /** 全部类别（声明顺序 = 位序），供遍历渲染。 */
    public static final VariantKind[] ALL_KINDS = values();

    /** 按槽位找类别；没有对应类别（如 {@code SLOT_FULL}）返回 {@code null}。 */
    public static VariantKind forSlot(int slot) {
        for (VariantKind k : ALL_KINDS) {
            if (k.slot == slot) return k;
        }
        return null;
    }
}
