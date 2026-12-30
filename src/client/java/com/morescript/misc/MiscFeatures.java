package com.morescript.misc;

import com.morescript.misc.dougong.DougongWindow;
import com.morescript.misc.display.BlockDisplayTestWindow;
import com.morescript.misc.illusion.IllusionWindow;

/**
 * 杂项功能的登记入口。
 *
 * <p>由 {@code MoreScriptClient.onInitializeClient} 调用一次；重复调用无副作用。
 * 以后每加一个杂项功能，就在这里登记一条 —— 菜单由 {@link MiscMenu} 统一渲染，
 * 不需要改菜单代码。
 */
public final class MiscFeatures {

    private static boolean bootstrapped;

    private MiscFeatures() {}

    public static synchronized void bootstrap() {
        if (bootstrapped) return;
        bootstrapped = true;

        // 快速铺斗拱：识别 + 变换铺设
        MiscActions.register(MiscActions.of(
                "dougong_quick",
                "misc.dougong.action",
                DougongWindow::open));

        // 方块展示体变换测试：暂时隐去（见 BlockDisplayTestWindow.ENABLED），后续完善
        if (BlockDisplayTestWindow.ENABLED) {
            MiscActions.register(MiscActions.of(
                    "block_display_test",
                    "misc.display.action",
                    BlockDisplayTestWindow::open));
        }

        // 视错觉建筑：暂时关闭（效果未达预期，见 IllusionWindow.ENABLED 的说明）
        if (IllusionWindow.ENABLED) {
            MiscActions.register(MiscActions.of(
                    "illusion",
                    "misc.illusion.action",
                    IllusionWindow::open));
        }
    }
}
