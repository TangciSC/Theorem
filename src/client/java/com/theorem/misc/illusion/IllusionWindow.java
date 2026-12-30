package com.theorem.misc.illusion;

import com.theorem.i18n.I18n;
import com.theorem.ui.ImGuiSafe;
import com.theorem.ui.TheoremWindowScope;
import com.theorem.ui.TheoremWindowState;

import com.moulberry.axiom.clipboard.Selection;
import com.moulberry.axiom.clipboard.SelectionBuffer;
import com.moulberry.axiom.utils.RegionHelper;

import imgui.moulberry92.ImGui;
import imgui.moulberry92.type.ImBoolean;
import imgui.moulberry92.type.ImInt;

import net.fabricmc.loader.api.FabricLoader;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 「视错觉建筑」窗口。
 *
 * <p>流程：站到想当"眼睛"的位置 → 点「用当前位置」→ 用 Axiom 选区框住允许放方块的体积
 * → 选一张 PNG → 点「生成」。从那个位置看过去就是那张图，走开就散。
 */
public final class IllusionWindow {

    /**
     * 功能总开关。
     *
     * <p>当前效果未达预期（方块与像素同尺寸时必然互相压边），先暂时关闭：
     * 不注册菜单、不渲染窗口，代码与离线探针全部保留，改回 {@code true} 即可恢复。
     */
    public static final boolean ENABLED = false;

    private static final TheoremWindowState STATE = new TheoremWindowState("misc_illusion");

    private static final ImInt P_BPP = new ImInt(1);
    private static final ImInt P_DEPTH = new ImInt(60);
    private static final ImBoolean P_COLOR = new ImBoolean(true);

    /** 眼睛位置（默认取玩家眼睛）。 */
    private static double eyeX;
    private static double eyeY;
    private static double eyeZ;
    /** 摄像机朝向（未捕获时为 0 → 退回朝体积中心看）。 */
    private static double dirX;
    private static double dirY;
    private static double dirZ;
    private static boolean hasEye;

    private static Path imageDir;
    private static List<String> images = new ArrayList<>();
    private static String selectedImage;

    private static String statusKey;
    private static Object[] statusArgs = new Object[0];
    private static String errorKey;

    private IllusionWindow() {}

    public static void open() {
        STATE.open();
        refreshImages();
    }

    public static boolean isOpen() {
        return STATE.isOpen();
    }

    public static void render() {
        TheoremWindowScope.frame(STATE, I18n.get("misc.illusion.title"), 560f, 420f, IllusionWindow::body);
    }

    // ==================================================================
    // UI
    // ==================================================================

    private static void body() {
        ImGuiSafe.textWrapped(I18n.get("misc.illusion.hint"));
        ImGui.separator();

        if (!hasEye) {
            captureEye();
        }
        ImGuiSafe.text(I18n.get("misc.illusion.eye", eyeX, eyeY, eyeZ));
        ImGuiSafe.text(I18n.get("misc.illusion.dir", dirX, dirY, dirZ));
        if (ImGui.button(I18n.get("misc.illusion.pick_eye") + "##msIllEye")) {
            captureEye();
            statusKey = null;
            errorKey = null;
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("misc.illusion.refresh") + "##msIllRefresh")) {
            refreshImages();
        }

        if (ImGui.beginCombo(I18n.get("misc.illusion.image") + "##msIllImg",
                selectedImage == null ? I18n.get("misc.illusion.none") : selectedImage)) {
            for (String name : images) {
                if (ImGui.selectable(name + "##msIllPick", name.equals(selectedImage))) {
                    selectedImage = name;
                }
            }
            ImGui.endCombo();
        }

        ImGui.inputInt(I18n.get("misc.illusion.bpp") + "##msIllBpp", P_BPP, 1, 1);
        ImGui.inputInt(I18n.get("misc.illusion.depth") + "##msIllDepth", P_DEPTH, 5, 20);
        ImGui.checkbox(I18n.get("misc.illusion.color") + "##msIllColor", P_COLOR);

        if (ImGui.button(I18n.get("misc.illusion.generate") + "##msIllGen")) {
            generate();
        }
        ImGui.separator();

        if (errorKey != null) {
            ImGuiSafe.text(I18n.get(errorKey));
        }
        if (statusKey != null) {
            ImGuiSafe.text(I18n.get(statusKey, statusArgs));
        }
    }

    // ==================================================================
    // 动作
    // ==================================================================

    private static void captureEye() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        var eye = mc.player.getEyePosition(1.0f);
        eyeX = eye.x;
        eyeY = eye.y;
        eyeZ = eye.z;
        var look = mc.player.getViewVector(1.0f);
        dirX = look.x;
        dirY = look.y;
        dirZ = look.z;
        hasEye = true;
    }

    private static void refreshImages() {
        if (imageDir == null) {
            imageDir = FabricLoader.getInstance().getGameDir().resolve("config/theorem/illusion");
        }
        images = new ArrayList<>();
        try {
            Files.createDirectories(imageDir);
            try (Stream<Path> s = Files.list(imageDir)) {
                s.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".png"))
                        .sorted()
                        .forEach(p -> images.add(p.getFileName().toString()));
            }
        } catch (IOException ignored) {
        }
        if (selectedImage == null || !images.contains(selectedImage)) {
            selectedImage = images.isEmpty() ? null : images.get(0);
        }
    }

    private static void generate() {
        errorKey = null;
        statusKey = null;
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        if (level == null) {
            errorKey = "misc.dougong.err.no_level";
            return;
        }
        SelectionBuffer buf = Selection.getSelectionBuffer();
        if (buf == null || buf.isEmpty()) {
            errorKey = "misc.illusion.err.no_selection";
            return;
        }
        BlockPos mn = buf.min();
        BlockPos mx = buf.max();
        if (mn == null || mx == null) {
            errorKey = "misc.illusion.err.no_selection";
            return;
        }
        if (selectedImage == null) {
            errorKey = "misc.illusion.err.no_image";
            return;
        }
        BufferedImage img;
        try {
            img = ImageIO.read(imageDir.resolve(selectedImage).toFile());
        } catch (IOException | RuntimeException e) {
            img = null;
        }
        if (img == null) {
            errorKey = "misc.illusion.err.load";
            return;
        }

        IllusionBuilder.Params params = new IllusionBuilder.Params(
                eyeX, eyeY, eyeZ, dirX, dirY, dirZ,
                mn.getX(), mn.getY(), mn.getZ(), mx.getX(), mx.getY(), mx.getZ(),
                Math.max(1, P_BPP.get()), P_COLOR.get(), Math.max(0, Math.min(100, P_DEPTH.get())) / 100f);
        IllusionBuilder.Result result;
        try {
            result = IllusionBuilder.build(level, img, params);
        } catch (IllegalArgumentException e) {
            errorKey = e.getMessage();
            return;
        }
        if (result.region().isEmpty()) {
            errorKey = "misc.illusion.err.empty";
            return;
        }
        RegionHelper.pushBlockRegionChange(result.region(), I18n.get("misc.illusion.history"));
        statusKey = "misc.illusion.done";
        statusArgs = new Object[]{result.region().count(), result.skipped()};
    }
}
