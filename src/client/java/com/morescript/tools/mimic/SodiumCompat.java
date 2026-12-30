package com.morescript.tools.mimic;

import net.minecraft.world.level.block.Block;

/**
 * Sodium 兼容:正交激活时自动关闭「Use Block Face Culling」(OrthoCamera PR #14 模式),
 * 退出时恢复用户设置。大正交缩放下面缺失的根源;反射实现,失败静默(不崩溃)。
 */
public final class SodiumCompat {

    private static boolean saved;
    private static boolean hasSaved;

    private SodiumCompat() {}

    /** 正交激活时调用:保存用户设置并关闭 face culling;退出时调用恢复。 */
    public static void apply(boolean orthoActive) {
        try {
            // Sodium 0.6+ 包名 net.caffeinemc;旧版 me.jellysquid(兼容)
            Class<?> modCls = null;
            try {
                modCls = Class.forName("net.caffeinemc.mods.sodium.client.SodiumClientMod");
            } catch (Throwable t) {
                modCls = Class.forName("me.jellysquid.mods.sodium.client.SodiumClientMod");
            }
            Object options = modCls.getMethod("options").invoke(null);
            if (options == null) return;
            Object performance = options.getClass().getField("performance").get(options);
            if (performance == null) return;
            java.lang.reflect.Field fbc = performance.getClass().getField("useBlockFaceCulling");
            boolean value = fbc.getBoolean(performance);
            if (orthoActive) {
                if (!hasSaved) {
                    saved = value;
                    hasSaved = true;
                }
                if (value) {
                    fbc.setBoolean(performance, false);
                }
            } else if (hasSaved) {
                fbc.setBoolean(performance, saved);
                hasSaved = false;
            }
        } catch (Throwable ignored) {
            // Sodium 未安装/版本不兼容:静默忽略(大缩放可能有面缺失,由 UI 提示兜底)
        }
    }
}
