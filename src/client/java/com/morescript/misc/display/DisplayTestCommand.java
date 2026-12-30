package com.morescript.misc.display;

import java.util.Locale;

/**
 * 生成「方块展示体变换测试」用的指令字符串（纯字符串拼装，不依赖 Minecraft）。
 *
 * <h2>为什么单独拆出来</h2>
 * <p>指令拼装是最容易出错、又最难在游戏里定位的一步：数字格式、NBT 后缀、
 * 引号、选择器语法，任何一处错了都只是聊天栏一句红字。拆成纯函数后可以离线
 * 把生成结果打出来逐条核对（见 {@code OnlySt/_blockdisplay-26.3/verify}）。
 *
 * <h2>格式约定</h2>
 * <ul>
 *   <li>浮点统一 {@code %.6f} + {@code f} 后缀（SNBT 的 FloatTag，匹配 {@code Codec.FLOAT}）。</li>
 *   <li>四元数按 NBT 顺序 {@code [x, y, z, w]} 写出。</li>
 *   <li>所有实体都带 {@link #TAG}，清理时只动这一类。</li>
 * </ul>
 */
public final class DisplayTestCommand {

    /** 测试体标签：清理时只按它匹配。 */
    public static final String TAG = "morescript_disp_test";

    private DisplayTestCommand() {}

    /** 只允许资源位置字符集；空白按默认方块处理；非法字符返回 {@code null}。 */
    public static String sanitizeBlockId(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return "minecraft:stone";
        }
        return value.matches("[a-z0-9_.:/-]+") ? value : null;
    }

    /** 清理所有测试体。selector 为空时 {@code execute as} 不会报错，聊天栏保持干净。 */
    public static String clear() {
        return "execute as @e[type=minecraft:block_display,tag=" + TAG + "] run kill @s";
    }

    /**
     * 只含 {@code transformation} 的复合体内容（不含外层键）。
     *
     * <p>实时刷新时通过 Axiom 的实体操作包只 merge 这一段，避免每次都重发 block_state。
     */
    public static String transformationNbt(DisplayTransform.Trs trs) {
        float[] t = trs.translation();
        float[] l = trs.leftRotation();
        float[] s = trs.scale();
        float[] r = trs.rightRotation();
        return String.format(Locale.ROOT,
                "{translation:[%s,%s,%s],left_rotation:[%s,%s,%s,%s],"
                        + "scale:[%s,%s,%s],right_rotation:[%s,%s,%s,%s]}",
                f(t[0]), f(t[1]), f(t[2]),
                f(l[0]), f(l[1]), f(l[2]), f(l[3]),
                f(s[0]), f(s[1]), f(s[2]),
                f(r[0]), f(r[1]), f(r[2]), f(r[3]));
    }

    /**
     * 实体 NBT（不含 {@code id}）：{@code Tags} + {@code block_state} + {@code transformation}。
     *
     * <p>⚠️ 26.3 的方块状态 NBT 是 {@code {id:"minecraft:stone"}}（小写 {@code id}，
     * 与 {@code NbtUtils.writeBlockState} 一致）；旧版 {@code {Name:"..."}} 会解析失败，
     * 实体照样生成、但方块状态退回空气 → 看不见。
     */
    public static String entityNbt(String blockId, DisplayTransform.Trs trs) {
        return String.format(Locale.ROOT,
                "{Tags:[\"%s\"],block_state:{id:\"%s\"},transformation:%s}",
                TAG, blockId, transformationNbt(trs));
    }

    /** 召唤一个带变换的 block_display（指令通道；Axiom 通道见窗口里的 spawn）。 */
    public static String summon(String blockId, double x, double y, double z, DisplayTransform.Trs trs) {
        return String.format(Locale.ROOT,
                "summon minecraft:block_display %.4f %.4f %.4f %s",
                x, y, z, entityNbt(blockId, trs));
    }

    /** NBT 浮点：固定 6 位小数 + {@code f} 后缀。 */
    static String f(float value) {
        return String.format(Locale.ROOT, "%.6ff", value);
    }
}
