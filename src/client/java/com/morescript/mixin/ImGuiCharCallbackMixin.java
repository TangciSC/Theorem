package com.morescript.mixin;

import com.moulberry.axiom.editor.CustomImGuiWindowerSdl;
import com.morescript.ide.LuaCompletion;
import org.lwjgl.sdl.SDL_Event;
import org.lwjgl.sdl.SDLEvents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 补全弹窗（模态）打开期间的字符输入转发（26.3：GLFW → SDL3 迁移版）。
 *
 * <p>旧版挂在 Axiom 的 {@code CustomImGuiImplGlfw.charCallback(long,int)}：弹窗打开时编辑器失焦，
 * MC 字符事件若照常进入 ImGui 会被丢弃，故在回调里把字符转给
 * {@link LuaCompletion#forwardCharacter(int)} 直接写入编辑器文本并实时过滤，保证补全打开时打字不丢字。
 *
 * <p>26.3 起该回调不存在，字符输入来自 SDL 的 {@code SDL_EVENT_TEXT_INPUT}，由 Axiom 的
 * {@code CustomImGuiWindowerSdl.processEvent(SDL_Event)} 处理（Axiom 自己用 MixinExtras 包住
 * MC 的 SDL 轮询；processEvent 返回 true = 已消费、跳过 MC 处理）。这里在 HEAD 拦截文本输入事件，
 * 把 UTF-8 文本拆成 codepoint 逐个转发；当**所有** codepoint 都被编辑器消费（弹窗打开）时
 * 返回 true 让事件不再进入 ImGui/MC，等价旧版逐字符 cancel。
 *
 * <p>部分消费（混合状态）时放行整个事件：旧版逐字符回调天然支持部分 cancel，SDL 事件是最小单位
 * 无法分段取消；该混合状态只在弹窗打开瞬间/输入法组合文本时才可能出现，放行不会丢字。
 */
@Mixin(value = CustomImGuiWindowerSdl.class, remap = false)
public class ImGuiCharCallbackMixin {

    @Inject(method = "processEvent", at = @At("HEAD"), cancellable = true)
    private void morescript$forwardCompletionText(SDL_Event event, CallbackInfoReturnable<Boolean> cir) {
        if (event.type() != SDLEvents.SDL_EVENT_TEXT_INPUT) return;
        String text = event.text().textString();
        if (text == null || text.isEmpty()) return;

        int consumed = 0;
        for (int i = 0; i < text.length(); ) {
            int codepoint = text.codePointAt(i);
            i += Character.charCount(codepoint);
            if (LuaCompletion.forwardCharacter(codepoint)) {
                consumed++;
            }
        }
        // 只要有字符被补全弹窗写进编辑器，就必须吞整条事件：
        // 已消费的字符若再进 ImGui 会被重复插入。正常打字 SDL 一次只有一个 codepoint，
        // 与旧版逐字符 cancel 等价；多 codepoint 只会出现在 IME 组合串（编辑器里本来
        // 也由 forwardCharacter 逐字写入，不会丢字）。
        if (consumed > 0) {
            cir.setReturnValue(true);
        }
    }
}
