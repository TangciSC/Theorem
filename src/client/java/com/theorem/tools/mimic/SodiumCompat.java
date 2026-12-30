package com.theorem.tools.mimic;

/**
 * Sodium 兼容:
 * <ul>
 *   <li>正交激活时自动关闭「Use Block Face Culling」(OrthoCamera PR #14 模式) 与「Use Fog Occlusion」,
 *       退出时分别恢复用户设置。雾剔除会把 Sodium 的 BFS/渲染列表搜索距离压到雾距离；
 *       正交斜向视图在屏幕下方/两侧看到的是画板后方的几何，其范围可远超按视角计算的雾距，
 *       继续按雾距裁剪就会沿分区边界切成阶梯状并露出天空。</li>
 *   <li>正交切换时调用 {@code SodiumWorldRenderer.scheduleTerrainUpdate()} 使 Sodium 重建可见性图:
 *       遮挡剔除开关由 {@code SodiumRenderSectionManagerMixin}（主线程传参）和
 *       {@code SodiumOcclusionCullerMixin}（异步剔除兜底）按正交状态临时禁用,缓存的分区可见性树
 *       必须重算,否则相机几乎未移动时会继续沿用旧的(遮挡后/按雾距裁剪)结果;
 *       正交时 {@code SodiumRenderSectionManagerMixin} 还强制选用未做射线/遮挡裁剪的 WIDE 树。</li>
 * </ul>
 * 反射实现,失败静默(不崩溃);Sodium 为可选依赖。
 */
public final class SodiumCompat {

    private static boolean savedFaceCulling;
    private static boolean hasSavedFaceCulling;
    private static boolean savedFogOcclusion;
    private static boolean hasSavedFogOcclusion;
    /** Sodium 是否存在的缓存（null=尚未检测）。 */
    private static volatile Boolean available;

    private SodiumCompat() {}

    /** 正交激活时调用:保存用户设置并关闭 face culling / fog occlusion;退出时调用恢复。 */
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

            // 两项设置分别处理：即使某个 Sodium 版本没有其中一项，也不影响另一项与退出恢复。
            try {
                java.lang.reflect.Field fbc = performance.getClass().getField("useBlockFaceCulling");
                boolean value = fbc.getBoolean(performance);
                if (orthoActive) {
                    if (!hasSavedFaceCulling) {
                        savedFaceCulling = value;
                        hasSavedFaceCulling = true;
                    }
                    if (value) {
                        fbc.setBoolean(performance, false);
                    }
                } else if (hasSavedFaceCulling) {
                    fbc.setBoolean(performance, savedFaceCulling);
                    hasSavedFaceCulling = false;
                }
            } catch (Throwable ignored) {
                // 该版本没有 useBlockFaceCulling：跳过，不破坏另一项设置
            }

            try {
                java.lang.reflect.Field fog = performance.getClass().getField("useFogOcclusion");
                boolean value = fog.getBoolean(performance);
                if (orthoActive) {
                    if (!hasSavedFogOcclusion) {
                        savedFogOcclusion = value;
                        hasSavedFogOcclusion = true;
                    }
                    if (value) {
                        fog.setBoolean(performance, false);
                    }
                } else if (hasSavedFogOcclusion) {
                    fog.setBoolean(performance, savedFogOcclusion);
                    hasSavedFogOcclusion = false;
                }
            } catch (Throwable ignored) {
                // 该版本没有 useFogOcclusion：跳过，不破坏另一项设置
            }
        } catch (Throwable ignored) {
            // Sodium 未安装/版本不兼容:静默忽略(大缩放可能有面缺失,由 UI 提示兜底)
        }
        scheduleTerrainUpdate();
    }

    /** 通知 Sodium 重建地形可见性图(可选;未安装 Sodium 时静默跳过)。 */
    private static void scheduleTerrainUpdate() {
        try {
            Class<?> rendererCls = Class.forName("net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer");
            Object renderer = rendererCls.getMethod("instance").invoke(null);
            if (renderer != null) {
                rendererCls.getMethod("scheduleTerrainUpdate").invoke(renderer);
            }
        } catch (Throwable ignored) {
            // Sodium 未安装或 API 不匹配
        }
    }

    /** Sodium（net.caffeinemc 0.6+ 或旧 me.jellysquid 包名）是否已安装。 */
    public static boolean isSodiumAvailable() {
        Boolean cached = available;
        if (cached != null) {
            return cached;
        }
        boolean found;
        try {
            Class.forName("net.caffeinemc.mods.sodium.client.SodiumClientMod");
            found = true;
        } catch (Throwable t) {
            try {
                Class.forName("me.jellysquid.mods.sodium.client.SodiumClientMod");
                found = true;
            } catch (Throwable t2) {
                found = false;
            }
        }
        available = found;
        return found;
    }

    /**
     * 调度 Sodium 重建指定范围的分区（参数为分区坐标，含边界）。
     * 用于正交选区渲染在启用/取消/选区变化时重建边界分区网格；未安装 Sodium 时静默跳过。
     */
    public static void scheduleRebuildSections(int minSX, int minSY, int minSZ, int maxSX, int maxSY, int maxSZ) {
        if (minSX > maxSX || minSY > maxSY || minSZ > maxSZ) {
            return;
        }
        try {
            Class<?> rendererCls = Class.forName("net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer");
            Object renderer = rendererCls.getMethod("instance").invoke(null);
            if (renderer == null) {
                return;
            }
            rendererCls.getMethod("scheduleRebuildForChunks",
                    int.class, int.class, int.class, int.class, int.class, int.class, boolean.class)
                .invoke(renderer, minSX, minSY, minSZ, maxSX, maxSY, maxSZ, true);
        } catch (Throwable ignored) {
            // Sodium 未安装或版本/API 不匹配：静默跳过（选区渲染需要 Sodium，按钮/HUD 另有提示）
        }
    }
}
