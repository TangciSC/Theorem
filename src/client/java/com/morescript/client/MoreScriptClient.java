package com.morescript.client;


import com.morescript.bootstrap.LuaBootstrapper;
import com.morescript.ide.LuaOutputSink;
import com.morescript.ide.MoreScriptIDE;
import com.morescript.ide.MoreScriptConfig;
import com.morescript.ide.ScriptFileBrowser;
import com.morescript.i18n.I18n;
import com.morescript.tools.ToolRegistry;
import com.morescript.tools.mimic.OrthoGizmoHud;
import com.morescript.tools.timeline.TimelineWindow;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

public class MoreScriptClient implements ClientModInitializer {

    @Override
    public void onInitializeClient() {

        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                I18n.setLanguage(mc.getLanguageManager().getSelected());
            }
        } catch (Exception ignored) {}

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            try {
                I18n.setLanguage(client.getLanguageManager().getSelected());
            } catch (Exception ignored) {}
            // 场景时间轴：客户端 tick 驱动播放推进（播放时按时间轴自己的 fps 前进）
            try {
                com.morescript.tools.timeline.SimClockDriver.tick();
            } catch (Throwable ignored) {}
        });

        // 每次进入世界:聊天栏提示安装 Sodium 并关闭方块面剔除(仅引导)
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            try {
                if (client.player != null) {
                    client.player.sendSystemMessage(Component.literal(I18n.get("tool.mimicbrush.sodium_chat")));
                }
            } catch (Throwable ignored) {}
        });

        LuaBootstrapper.setOutputSink(new LuaOutputSink() {
            @Override
            public void onOutput(String message) {
                MoreScriptIDE.addOutput(message);
            }
        });
        ScriptFileBrowser.init();

        MoreScriptConfig.loadConfig();

        // 杂项操作：登记「杂项操作」菜单里的功能（必须在菜单渲染前完成）
        com.morescript.misc.MiscFeatures.bootstrap();

        // HUD 层正交 Gizmo：26.2 起 Gui.extractRenderState 不再暴露 GuiGraphicsExtractor，
        // 原 InGameHudGizmoMixin 无法取得绘制上下文，改用 Fabric 官方 HUD 元素 API ——
        // HudElement.extractRenderState(GuiGraphicsExtractor, DeltaTracker) 正是需要的上下文。
        HudElementRegistry.addLast(
            Identifier.fromNamespaceAndPath("morescript", "ortho_gizmo"),
            (context, tickCounter) -> OrthoGizmoHud.render(context, Minecraft.getInstance().font));

        ToolRegistry.registerAll();

        // 场景时间轴：注册帧变化监听（拖动播放头 → 消费者按需重算）。
        // 这里**只装时间轴自己**，它不 import 任何使用方。
        TimelineWindow.attach();

        // 消费者注册（与时间轴解耦：时间轴不知道有谁在听）：
        //   ① 帧变化 → 节点图预览失效重算
        //   ② 通道命名 / 可动画属性枚举 / 建通道初值（NodeAnimBridge 统一注册）
        // 将来的舞台/时序系统在这里追加自己的注册即可，无需改时间轴。
        com.morescript.tools.nodegraph.anim.TimelineHooks.install(
            frame -> com.morescript.tools.nodegraph.NodeEditorWindow.onTimelineFrameChanged());
        com.morescript.tools.nodegraph.NodeAnimBridge.installAll();

    }
}
