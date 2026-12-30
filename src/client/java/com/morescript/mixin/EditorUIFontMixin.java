package com.morescript.mixin;

import com.morescript.ui.Icons;
import com.moulberry.axiom.editor.EditorUI;

import imgui.moulberry92.ImFontAtlas;
import imgui.moulberry92.ImFontConfig;
import imgui.moulberry92.ImGuiIO;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.sugar.Local;

@Mixin(value = EditorUI.class, remap = false)
public class EditorUIFontMixin {

    @Inject(method = "initFonts", at = @At(value = "INVOKE",
        target = "Limgui/moulberry92/ImFontConfig;setMergeMode(Z)V", ordinal = 1,
        shift = At.Shift.AFTER), remap = false)
    private static void initFonts(String languageCode, CallbackInfo ci,
                                   @Local ImGuiIO io,
                                   @Local(ordinal = 0) int size,
                                   @Local(ordinal = 0) ImFontConfig fontConfig) {
        ImFontAtlas atlas = io.getFonts();
        atlas.setTexMaxWidth(8192);
        atlas.setTexMaxHeight(8192);

        fontConfig.setName(Icons.FONT_NAME);
        byte[] fontData = Icons.loadFont("moreaxiomicons.ttf");
        Icons.font = atlas.addFontFromMemoryTTF(
            fontData, size * 2, fontConfig, Icons.GLYPH_RANGES);
    }
}
