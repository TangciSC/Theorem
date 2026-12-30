package com.morescript.tools.shared;

import com.morescript.i18n.I18n;
import com.morescript.ui.ImGuiSafe;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.type.ImBoolean;
import imgui.moulberry92.type.ImString;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtAccounter;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;

public class ToolPresetWidget {
    private final Path presetsDir;
    private int activePreset = 0;
    private String[] presetNames = new String[0];
    private CompoundTag[] presetSettings = new CompoundTag[0];
    private boolean loaded;
    private int lastSavedHash = -1;
    private final ImBoolean showCreatePopup = new ImBoolean(false);
    private final ImString createNameBuf = new ImString(64);

    private final Consumer<CompoundTag> loadFn;
    private final Supplier<CompoundTag> saveFn;

    public ToolPresetWidget(String toolId,
                            Consumer<CompoundTag> loadFn,
                            Supplier<CompoundTag> saveFn) {
        this.loadFn = loadFn;
        this.saveFn = saveFn;
        // 工具预设：config/morescript/presets/<工具id>/
        // （原为 tool_presets/；改名后与 assets/ 并列，作为「用户预设」的统一入口）
        this.presetsDir = FabricLoader.getInstance().getConfigDir()
            .resolve("morescript").resolve("presets").resolve(toolId);
    }

    public void displayImGui() {
        loadIfNeeded();
        checkDirty();
        float totalWidth = ImGui.getContentRegionAvail().x;

        String preview;
        if (activePreset == 0) {
            preview = I18n.get("tool.preset.default");
        } else if (activePreset > 0 && activePreset <= presetNames.length) {
            preview = presetNames[activePreset - 1];
        } else {
            preview = "";
        }

        ImGui.setNextItemWidth(140);
        if (ImGui.beginCombo("##presetCombo", preview)) {
            if (ImGui.selectable(I18n.get("tool.preset.default"), activePreset == 0)) {
                activePreset = 0;
                loadFn.accept(new CompoundTag());
                lastSavedHash = computeCurrentHash();
            }
            for (int i = 0; i < presetNames.length; i++) {
                if (ImGui.selectable(presetNames[i], activePreset == i + 1)) {
                    activePreset = i + 1;
                    loadFn.accept(presetSettings[i]);
                    lastSavedHash = computeCurrentHash();
                }
            }
            ImGui.endCombo();
        }

        ImGui.sameLine();
        if (ImGui.button("+##createPreset")) {
            createNameBuf.set("");
            showCreatePopup.set(true);
        }
        if (ImGui.isItemHovered()) {
            ImGuiSafe.setTooltip(I18n.get("tool.preset.create_new"));
        }

        if (activePreset > 0) {
            ImGui.sameLine();
            if (ImGui.button("x##deletePreset")) {
                deleteCurrent();
            }
            if (ImGui.isItemHovered()) {
                ImGuiSafe.setTooltip(I18n.get("tool.preset.delete"));
            }
        }

        {
            String resetLabel = I18n.get("tool.palette.reset");
            float btnW = ImGui.calcTextSize(resetLabel).x + ImGui.getStyle().getFramePaddingX() * 2;
            ImGui.sameLine(totalWidth - btnW);
            if (ImGui.button(resetLabel)) {
                activePreset = 0;
                loadFn.accept(new CompoundTag());
                lastSavedHash = computeCurrentHash();
            }
        }

        if (showCreatePopup.get()) {
            ImGui.separator();
            ImGuiSafe.text(I18n.get("tool.preset.name") + ":");
            ImGui.sameLine();
            ImGui.setNextItemWidth(160);
            ImGui.inputText("##presetName", createNameBuf);
            ImGui.sameLine();
            if (ImGui.button(I18n.get("tool.preset.save"))) {
                String name = createNameBuf.get().trim();
                if (!name.isEmpty()) {
                    saveCurrent(name);
                    showCreatePopup.set(false);
                }
            }
            ImGui.sameLine();
            if (ImGui.button(I18n.get("tool.preset.cancel"))) {
                showCreatePopup.set(false);
            }
        }
    }

    private void checkDirty() {
        int currentHash = computeCurrentHash();
        if (lastSavedHash == -1) {
            lastSavedHash = currentHash;
        } else if (activePreset >= 0 && currentHash != lastSavedHash) {
            activePreset = -1;
        }
    }

    private int computeCurrentHash() {
        return hashElement(saveFn.get());
    }

    private static int hashElement(net.minecraft.nbt.Tag elem) {
        if (elem instanceof CompoundTag c) {
            var keys = new java.util.TreeSet<>(c.keySet());
            int h = 1;
            for (String key : keys) {
                h = 31 * h + key.hashCode();
                h = 31 * h + hashElement(c.get(key));
            }
            return h;
        }
        return elem.asString().hashCode();
    }

    private void loadIfNeeded() {
        if (loaded) return;
        loaded = true;

        try {
            Files.createDirectories(presetsDir);
        } catch (IOException ignored) {
        }

        File[] files = presetsDir.toFile().listFiles((dir, name) -> name.endsWith(".nbt"));
        if (files == null) return;

        Arrays.sort(files, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));

        List<String> names = new ArrayList<>();
        List<CompoundTag> settings = new ArrayList<>();

        for (File file : files) {
            try {
                CompoundTag tag = NbtIo.readCompressed(file.toPath(), NbtAccounter.unlimitedHeap());
                if (tag.contains("Name") && tag.contains("Settings")) {
                    names.add(tag.getStringOr("Name", ""));
                    settings.add(tag.getCompoundOrEmpty("Settings"));
                }
            } catch (Exception ignored) {
            }
        }

        presetNames = names.toArray(new String[0]);
        presetSettings = settings.toArray(new CompoundTag[0]);

        if (activePreset > presetNames.length) activePreset = -1;
    }

    private void saveCurrent(String name) {
        CompoundTag settings = saveFn.get();
        CompoundTag wrapper = new CompoundTag();
        wrapper.putString("Name", name);
        wrapper.put("Settings", settings);

        String fileName = name.toLowerCase(Locale.ROOT).replace(" ", "_") + ".nbt";
        Path filePath = presetsDir.resolve(fileName);

        try {
            NbtIo.writeCompressed(wrapper, filePath);
        } catch (IOException e) {
            e.printStackTrace();
        }

        loaded = false;
        loadIfNeeded();

        for (int i = 0; i < presetNames.length; i++) {
            if (presetNames[i].equals(name)) {
                activePreset = i + 1;
                lastSavedHash = computeCurrentHash();
                return;
            }
        }
        activePreset = -1;
    }

    private void deleteCurrent() {
        if (activePreset <= 0 || activePreset > presetNames.length) return;
        String fileName = presetNames[activePreset - 1].toLowerCase(Locale.ROOT).replace(" ", "_") + ".nbt";
        try {
            Files.deleteIfExists(presetsDir.resolve(fileName));
        } catch (IOException ignored) {
        }
        activePreset = -1;
        loaded = false;
        loadIfNeeded();
    }
}
