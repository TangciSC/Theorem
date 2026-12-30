package com.morescript.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.resources.Identifier;

import java.io.InputStream;
import java.util.MissingResourceException;

/**
 * MoreScript 图标字体与工具图标码集中定义。
 * 图标字体来自 moreaxiomicons.ttf,码位 0xE930-0xE938 对应 9 个工具。
 */
public final class Icons {

    public static final String FONT_NAME = "MoreScript Icons";
    public static final short[] GLYPH_RANGES = { (short)0xE930, (short)0xE939, 0 };

    public static final char RUN = 0xE930;
    public static final char MODELLING = 0xE931;
    public static final char SHAPE = 0xE932;
    public static final char IMPORT = 0xE933;
    public static final char LINE = 0xE934;
    public static final char AETHER_FLOW = 0xE935;
    public static final char MIMIC_BRUSH = 0xE936;
    public static final char ASSEMBLAGE = 0xE937;
    public static final char PATINA = 0xE938;

    /** 图标字体引用(EditorUIFontMixin 加载后可用)。 */
    public static imgui.moulberry92.ImFont font;

    public static boolean isMoreScriptIcon(char c) {
        return c >= 0xE930 && c <= 0xE938;
    }

    public static byte[] loadFont(String fileName) {
        ResourceManager resourceManager = Minecraft.getInstance().getResourceManager();
        Identifier identifier = Identifier.fromNamespaceAndPath("morescript", fileName);
        Resource resource = resourceManager.getResource(identifier)
            .orElseThrow(() -> new MissingResourceException("Font " + fileName + " not found", "Font", ""));
        try (InputStream is = resource.open()) {
            return is.readAllBytes();
        } catch (Exception e) {
            throw new RuntimeException("Failed to load font: " + fileName, e);
        }
    }

    private Icons() {}
}
