package com.morescript.ide;

import com.morescript.api.color.ColorUtil;
import com.morescript.i18n.I18n;
import com.morescript.ui.ImGuiSafe;
import com.morescript.ui.MsTheme;
import com.morescript.ui.MsWindowScope;
import com.morescript.ui.MsWindowState;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.ImGuiKeyData;
import imgui.moulberry92.flag.ImGuiCol;
import imgui.moulberry92.flag.ImGuiCond;
import imgui.moulberry92.flag.ImGuiKey;
import imgui.moulberry92.type.ImBoolean;

/**
 * MoreScript 设置窗口 UI:分类侧栏 + 各分类控件。
 * 配置数据与持久化在 MoreScriptConfig,彩虹色数学在 ColorUtil。
 */
public final class ConfigScreen {

    private enum ConfigCategory {
        GENERAL("config.cat.general"),
        IDE("config.cat.ide"),
        VOXEL_ENGINE("config.cat.voxel_engine"),
        RUN("tool.run.name"),
        MODELLING("tool.modelling.name"),
        SHAPE("tool.shape.name"),
        IMPORT("tool.import.name"),
        LINE("tool.line.name"),
        MIMIC("tool.mimicbrush.name"),
        ASSEMBLAGE("tool.assemblage.name"),
        AETHER_FLOW("tool.aetherflow.name"),
        PATINA("tool.patina.name");

        final String i18nKey;
        ConfigCategory(String k) { this.i18nKey = k; }
    }

    // 窗口开合状态用范式对象：动画 key 与 open 标志收在一处（见 MsWindowState）。
    private static final MsWindowState STATE = new MsWindowState("config");
    private static ConfigCategory activeCategory = ConfigCategory.GENERAL;
    private static int recordingShortcut = -1; // 0=save 1=saveAll 2=find

    public static void open()  { STATE.open(); }
    public static void close() { STATE.close(); }
    public static boolean isOpen() { return STATE.isOpen(); }

    public static void render() {
        // 范式入口：尺寸记忆 + 开窗淡入 + 主题作用域 + Alpha 配对 + 稳定窗口 ID
        // 全由 MsWindowScope 负责，这里只写内容。
        MsWindowScope.frame(STATE, "MoreScript " + I18n.get("menu.config"), 540f, 360f, () -> {
            renderSidebar();
            ImGui.sameLine();
            ImGui.beginChild("##content", 0, 0, false);
            switch (activeCategory) {
                case GENERAL      -> renderGeneral();
                case IDE          -> renderIde();
                case VOXEL_ENGINE -> renderVoxelEngine();
                case RUN          -> renderRun();
                case MODELLING    -> renderModelling();
                case SHAPE        -> renderShape();
                case IMPORT       -> renderImport();
                case LINE         -> renderLine();
                case MIMIC        -> renderMimic();
                case ASSEMBLAGE   -> renderAssemblage();
                case AETHER_FLOW  -> renderAetherFlow();
                case PATINA       -> renderPatina();
            }
            ImGui.endChild();
        });
    }

    private static void renderSidebar() {
        ImGui.beginChild("##sidebar", 150, 0, true);
        for (var cat : ConfigCategory.values()) {
            if (ImGui.selectable(I18n.get(cat.i18nKey), activeCategory == cat)) {
                activeCategory = cat;
            }
        }
        ImGui.endChild();
    }

    private static void renderGeneral() {
        boolean un = MoreScriptConfig.isUnifiedNormals();
        if (ImGui.checkbox(I18n.get("config.unified_normals"), un)) {
            MoreScriptConfig.setUnifiedNormals(!un);
            MoreScriptConfig.saveConfig();
        }

        ImGui.spacing();
        ImGui.separator();
        ImGui.spacing();
        ImGuiSafe.text(I18n.get("config.ui_section"));

        boolean dbg = MoreScriptConfig.isUiShowDebug();
        if (ImGui.checkbox(I18n.get("config.ui.show_debug"), dbg)) {
            MoreScriptConfig.setUiShowDebug(!dbg);
            MoreScriptConfig.saveConfig();
        }
        boolean adv = MoreScriptConfig.isUiShowAdvanced();
        if (ImGui.checkbox(I18n.get("config.ui.show_advanced"), adv)) {
            MoreScriptConfig.setUiShowAdvanced(!adv);
            MoreScriptConfig.saveConfig();
        }
        boolean keep = MoreScriptConfig.isUiShowKeepOnExecute();
        if (ImGui.checkbox(I18n.get("config.ui.show_keep_on_execute"), keep)) {
            MoreScriptConfig.setUiShowKeepOnExecute(!keep);
            MoreScriptConfig.saveConfig();
        }
        boolean var = MoreScriptConfig.isUiShowVariant();
        if (ImGui.checkbox(I18n.get("config.ui.show_variant"), var)) {
            MoreScriptConfig.setUiShowVariant(!var);
            MoreScriptConfig.saveConfig();
        }

        ImGui.spacing();
        ImGui.separator();
        ImGui.spacing();

        // ---- 视觉主题：三选一（热切换，不需重启）----
        ImGuiSafe.text(I18n.get("config.theme_section"));

        int mode = MoreScriptConfig.getThemeMode();
        int newMode = mode;
        if (ImGui.radioButton(I18n.get("config.theme.scoped"), mode == MoreScriptConfig.THEME_DCC_SCOPED)) {
            newMode = MoreScriptConfig.THEME_DCC_SCOPED;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.theme.scoped_hint"));

        if (ImGui.radioButton(I18n.get("config.theme.global"), mode == MoreScriptConfig.THEME_DCC_GLOBAL)) {
            newMode = MoreScriptConfig.THEME_DCC_GLOBAL;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.theme.global_hint"));

        if (ImGui.radioButton(I18n.get("config.theme.host"), mode == MoreScriptConfig.THEME_FOLLOW_HOST)) {
            newMode = MoreScriptConfig.THEME_FOLLOW_HOST;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.theme.host_hint"));

        if (newMode != mode) {
            MoreScriptConfig.setThemeMode(newMode);
        }

        // 全局模式的代价必须显式写出来，不能只靠 tooltip —— 用户不会去悬停每一个单选钮。
        if (mode == MoreScriptConfig.THEME_DCC_GLOBAL) {
            MsTheme.pushColor(ImGuiCol.Text, MsTheme.WARN);
            ImGuiSafe.textWrapped(I18n.get("config.theme.global_warning"));
            ImGui.popStyleColor();
        }
        // 状态回读：确认样式到底改了没有（"设置没生效"这类问题靠它一眼看出来）
        MsTheme.pushColor(ImGuiCol.Text, MsTheme.TEXT_DIM);
        ImGuiSafe.text(I18n.get("config.theme.status",
            MsTheme.isGlobalApplied() ? "ON" : "off"));
        ImGui.popStyleColor();

        ImGui.spacing();
        ImGui.separator();
        ImGui.spacing();

        // ---- 动画 ----
        ImGuiSafe.text(I18n.get("config.anim_section"));

        boolean animOn = MoreScriptConfig.isAnimEnabled();
        if (ImGui.checkbox(I18n.get("config.anim.enabled"), animOn)) {
            MoreScriptConfig.setAnimEnabled(!animOn);
            // 关掉动画时把速度滑块也重置视觉效果：否则滑块停在中值但实际无动画，会让人困惑
            animOn = !animOn;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.anim.enabled_hint"));

        // 速度滑块：拖动中不写盘（会疯狂写文件），松手才落盘。
        // 这与项目里其它滑块的既有做法一致。
        animSpeedBuf[0] = MoreScriptConfig.getAnimSpeed();
        ImGui.setNextItemWidth(220f);
        if (ImGui.sliderFloat(I18n.get("config.anim.speed"), animSpeedBuf, 0.25f, 4.0f, "%.2fx")) {
            MoreScriptConfig.setAnimSpeed(animSpeedBuf[0]);
        }
        if (ImGui.isItemDeactivatedAfterEdit()) {
            MoreScriptConfig.saveConfig();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.anim.speed_hint"));

        MsTheme.pushColor(ImGuiCol.Text, MsTheme.TEXT_DIM);
        ImGuiSafe.text(I18n.get("config.anim.status",
            String.format("%.2f", MoreScriptConfig.getAnimSpeed()),
            MoreScriptConfig.isAnimEnabled() ? "ON" : "off"));
        ImGui.popStyleColor();

        // 三个"预览"按钮：改完速度直接点一下看手感，不用去别的界面找。
        // 前两个是瞬变控件（无动画），第三个是带动画的 —— 对比着看最直观。
        if (MsTheme.animatedButton(I18n.get("config.anim.preview") + "##animPrev", "cfg.animPrev")) {
            // 无动作：只为展示悬停过渡
        }
        ImGui.sameLine();
        MsTheme.pushColor(ImGuiCol.Text, MsTheme.TEXT_FAINT);
        ImGuiSafe.text(I18n.get("config.anim.preview_hint"));
        ImGui.popStyleColor();
    }

    /** 动画速度滑块的可变缓冲（ImGui 的 sliderFloat 需要数组）。 */
    private static final float[] animSpeedBuf = { 1.0f };

    private static void renderIde() {
        boolean v = MoreScriptConfig.isAutoSaveEnabled();
        if (ImGui.checkbox(I18n.get("config.auto_save"), v)) {
            MoreScriptConfig.setAutoSaveEnabled(!v);
            MoreScriptConfig.saveConfig();
        }

        if (MoreScriptConfig.isAutoSaveEnabled()) {
            int[] iv = {MoreScriptConfig.getAutoSaveIntervalMinutes()};
            ImGui.sliderInt(I18n.get("config.interval"), iv, 1, 60);
            if (iv[0] != MoreScriptConfig.getAutoSaveIntervalMinutes()) {
                MoreScriptConfig.setAutoSaveInterval(iv[0]);
                MoreScriptConfig.saveConfig();
            }
        } else {
            ImGuiSafe.textDisabled("(" + I18n.get("config.disabled_hint") + ")");
        }

        ImGui.spacing();
        ImGui.separator();
        ImGui.spacing();
        ImGuiSafe.textDisabled(I18n.get("config.auto_save_note"));

        boolean lc = MoreScriptConfig.isLiveCheckEnabled();
        if (ImGui.checkbox(I18n.get("config.live_check"), lc)) {
            MoreScriptConfig.setLiveCheckEnabled(!lc);
        }
        if (ImGui.isItemHovered()) {
            ImGuiSafe.setTooltip(I18n.get("config.live_check_note"));
        }

        ImGui.spacing();
        ImGui.separator();
        ImGui.spacing();
        ImGuiSafe.textDisabled(I18n.get("config.ide.shortcuts"));
        ImGui.spacing();

        handleShortcutRecording();

        shortcutRow(I18n.get("config.shortcut.save"), "Ctrl+", () -> MoreScriptConfig.getKeySave(), 0);
        shortcutRow(I18n.get("config.shortcut.save_all"), "Ctrl+Shift+", () -> MoreScriptConfig.getKeySaveAll(), 1);
        shortcutRow(I18n.get("config.shortcut.find"), "Ctrl+", () -> MoreScriptConfig.getKeyFind(), 2);

        ImGui.spacing();
        ImGuiSafe.textDisabled(I18n.get("config.ide.shortcuts_note"));

        ImGui.spacing();
        ImGui.separator();
        ImGui.spacing();
        ImGuiSafe.textDisabled(I18n.get("config.shortcut.tab_switch"));
        ImGuiSafe.textDisabled(I18n.get("config.shortcut.complete"));
        ImGuiSafe.textDisabled(I18n.get("config.shortcut.rename"));
        ImGuiSafe.textDisabled(I18n.get("config.shortcut.delete"));
        ImGuiSafe.textDisabled(I18n.get("config.shortcut.props"));
        ImGuiSafe.textDisabled(I18n.get("config.shortcut.clipboard"));
    }

    /** 快捷键行:动作名 + 当前绑定按钮(点击进入录制)。 */
    private static void shortcutRow(String label, String modPrefix, java.util.function.IntSupplier keyGetter, int id) {
        boolean recording = recordingShortcut == id;
        String display = recording ? I18n.get("config.shortcut.recording") : modPrefix + keyName(keyGetter.getAsInt());
        if (ImGui.button(display + "##sc" + id)) {
            recordingShortcut = id;
        }
        ImGui.sameLine();
        ImGuiSafe.text(label);
    }

    /** 录制状态:等待用户按下新主键(排除修饰键);Esc 取消。 */
    private static void handleShortcutRecording() {
        if (recordingShortcut < 0) return;
        if (ImGui.isKeyPressed(ImGuiKey.Escape)) {
            recordingShortcut = -1;
            return;
        }
        ImGuiKeyData[] keys = ImGui.getIO().getKeysData();
        for (int i = 0; i < keys.length; i++) {
            var k = keys[i];
            if (!k.getDown() || k.getDownDurationPrev() >= 0) continue;
            if (i == ImGuiKey.LeftCtrl || i == ImGuiKey.RightCtrl
                || i == ImGuiKey.LeftShift || i == ImGuiKey.RightShift
                || i == ImGuiKey.LeftAlt || i == ImGuiKey.RightAlt
                || i == ImGuiKey.LeftSuper || i == ImGuiKey.RightSuper) {
                continue;
            }
            switch (recordingShortcut) {
                case 0 -> MoreScriptConfig.setKeySave(i);
                case 1 -> MoreScriptConfig.setKeySaveAll(i);
                case 2 -> MoreScriptConfig.setKeyFind(i);
            }
            recordingShortcut = -1;
            MoreScriptConfig.saveConfig();
            return;
        }
    }

    /** ImGuiKey 码 → 显示名。 */
    private static String keyName(int key) {
        if (key >= ImGuiKey.A && key <= ImGuiKey.Z) {
            return String.valueOf((char) ('A' + key - ImGuiKey.A));
        }
        if (key >= ImGuiKey._0 && key <= ImGuiKey._9) {
            return String.valueOf((char) ('0' + key - ImGuiKey._0));
        }
        if (key >= ImGuiKey.F1 && key <= ImGuiKey.F24) {
            return "F" + (key - ImGuiKey.F1 + 1);
        }
        return switch (key) {
            case ImGuiKey.Tab -> "Tab";
            case ImGuiKey.Space -> "Space";
            case ImGuiKey.Enter -> "Enter";
            case ImGuiKey.Escape -> "Esc";
            case ImGuiKey.Backspace -> "Backspace";
            case ImGuiKey.Delete -> "Del";
            case ImGuiKey.Insert -> "Ins";
            case ImGuiKey.Home -> "Home";
            case ImGuiKey.End -> "End";
            case ImGuiKey.PageUp -> "PgUp";
            case ImGuiKey.PageDown -> "PgDn";
            case ImGuiKey.LeftArrow -> "\u2190";
            case ImGuiKey.RightArrow -> "\u2192";
            case ImGuiKey.UpArrow -> "\u2191";
            case ImGuiKey.DownArrow -> "\u2193";
            case ImGuiKey.Semicolon -> ";";
            case ImGuiKey.Comma -> ",";
            case ImGuiKey.Period -> ".";
            case ImGuiKey.Slash -> "/";
            case ImGuiKey.Minus -> "-";
            case ImGuiKey.Equal -> "=";
            case ImGuiKey.Apostrophe -> "'";
            case ImGuiKey.LeftBracket -> "[";
            case ImGuiKey.RightBracket -> "]";
            case ImGuiKey.Backslash -> "\\";
            case ImGuiKey.GraveAccent -> "`";
            default -> "Key" + key;
        };
    }

    private static void renderVoxelEngine() {
        float[] ev = {MoreScriptConfig.getVoxelEps()};
        ImGui.sliderFloat(I18n.get("config.voxel_eps"), ev, 0.0001f, 0.01f, "%.4f");
        if (ev[0] != MoreScriptConfig.getVoxelEps()) { MoreScriptConfig.setVoxelEps(ev[0]); MoreScriptConfig.saveConfig(); }
        // 薄区域实验：阈值可调（<1 格 = 默认）。滑块只写配置，
        // 真正推给原生侧发生在下一次体素化前（VoxelizationHelper.syncThinThreshold）。
        float[] th = {MoreScriptConfig.getThinThreshold()};
        ImGui.sliderFloat(I18n.get("config.thin_threshold"), th, 0.0625f, 2.0f, "%.3f");
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.thin_threshold_hint"));
        if (th[0] != MoreScriptConfig.getThinThreshold()) {
            MoreScriptConfig.setThinThreshold(th[0]);
            MoreScriptConfig.saveConfig();
        }
        boolean sm = MoreScriptConfig.isVoxelSolidMode();
        if (ImGui.checkbox(I18n.get("config.voxel_solid_mode"), sm)) {
            MoreScriptConfig.setVoxelSolidMode(!sm); MoreScriptConfig.saveConfig();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_solid_mode_hint"));
        ImGui.spacing();
        ImGuiSafe.text(I18n.get("config.voxel_r64_mode"));
        int drm = MoreScriptConfig.getDeepRoundMode();
        int newDrm = drm;
        if (ImGui.radioButton(I18n.get("config.voxel_r64_mode.full"), drm == MoreScriptConfig.DEEP_ROUND_FULL)) {
            newDrm = MoreScriptConfig.DEEP_ROUND_FULL;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_r64_mode.full_hint"));
        if (ImGui.radioButton(I18n.get("config.voxel_r64_mode.cross_family"), drm == MoreScriptConfig.DEEP_ROUND_CROSS_FAMILY)) {
            newDrm = MoreScriptConfig.DEEP_ROUND_CROSS_FAMILY;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_r64_mode.cross_family_hint"));
        if (ImGui.radioButton(I18n.get("config.voxel_r64_mode.no_r64"), drm == MoreScriptConfig.DEEP_ROUND_NO_R64)) {
            newDrm = MoreScriptConfig.DEEP_ROUND_NO_R64;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_r64_mode.no_r64_hint"));
        if (ImGui.radioButton(I18n.get("config.voxel_r64_mode.off"), drm == MoreScriptConfig.DEEP_ROUND_OFF)) {
            newDrm = MoreScriptConfig.DEEP_ROUND_OFF;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_r64_mode.off_hint"));
        if (newDrm != drm) { MoreScriptConfig.setDeepRoundMode(newDrm); MoreScriptConfig.saveConfig(); }
        ImGui.spacing();
        ImGuiSafe.text(I18n.get("config.voxel_gpu_mode"));
        int gm = MoreScriptConfig.getVoxelGpuMode();
        int newGm = gm;
        if (ImGui.radioButton(I18n.get("config.voxel_gpu_mode.off"), gm == MoreScriptConfig.GPU_MODE_OFF)) {
            newGm = MoreScriptConfig.GPU_MODE_OFF;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_gpu_mode.off_hint"));
        if (ImGui.radioButton(I18n.get("config.voxel_gpu_mode.auto"), gm == MoreScriptConfig.GPU_MODE_AUTO)) {
            newGm = MoreScriptConfig.GPU_MODE_AUTO;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_gpu_mode.auto_hint"));
        if (ImGui.radioButton(I18n.get("config.voxel_gpu_mode.vulkan"), gm == MoreScriptConfig.GPU_MODE_VULKAN)) {
            newGm = MoreScriptConfig.GPU_MODE_VULKAN;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_gpu_mode.vulkan_hint"));
        if (ImGui.radioButton(I18n.get("config.voxel_gpu_mode.dx12"), gm == MoreScriptConfig.GPU_MODE_DX12)) {
            newGm = MoreScriptConfig.GPU_MODE_DX12;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_gpu_mode.dx12_hint"));
        if (ImGui.radioButton(I18n.get("config.voxel_gpu_mode.gl"), gm == MoreScriptConfig.GPU_MODE_GL)) {
            newGm = MoreScriptConfig.GPU_MODE_GL;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_gpu_mode.gl_hint"));
        if (newGm != gm) { MoreScriptConfig.setVoxelGpuMode(newGm); MoreScriptConfig.saveConfig(); }


        float[] mt = {MoreScriptConfig.getMetaballThreshold()};
        ImGui.sliderFloat(I18n.get("config.metaball_threshold"), mt, 0.001f, 1.0f, "%.3f");
        if (mt[0] != MoreScriptConfig.getMetaballThreshold()) { MoreScriptConfig.setMetaballThreshold(mt[0]); MoreScriptConfig.saveConfig(); }

        boolean me = MoreScriptConfig.isMetaballEnabled();
        if (ImGui.checkbox(I18n.get("config.metaball_enabled"), me)) {
            MoreScriptConfig.setMetaballEnabled(!me); MoreScriptConfig.saveConfig();
        }
    }

    // ==================== 工具分类 ====================

    /** 脚本执行工具:暂无独立长期配置(运行时参数在工具面板调整)。 */
    private static void renderRun() {
        ImGuiSafe.textDisabled(I18n.get("config.tool.no_config"));
    }

    /** 线条工具:暂无独立长期配置(线框样式见形状生成分类)。 */
    private static void renderLine() {
        ImGuiSafe.textDisabled(I18n.get("config.tool.no_config"));
    }

    /** 无差笔刷工具:正交渲染总开关(长期偏好)。 */
    private static void renderMimic() {
        boolean orc = MoreScriptConfig.isOrthoRenderEnabled();
        if (ImGui.checkbox(I18n.get("config.ortho_render_enabled"), orc)) {
            MoreScriptConfig.setOrthoRenderEnabled(!orc);
            MoreScriptConfig.saveConfig();
        }
        if (ImGui.isItemHovered()) {
            ImGuiSafe.setTooltip(I18n.get("config.ortho_render_enabled_hint"));
        }
    }

    /** 组合装配工具:程序化蓝图窗口布局(长期偏好)。 */
    private static void renderAssemblage() {
        float[] lw = {MoreScriptConfig.getAssemLeftWidth()};
        ImGui.sliderFloat(I18n.get("config.assem_left_width"), lw, 120f, 600f);
        if (lw[0] != MoreScriptConfig.getAssemLeftWidth()) { MoreScriptConfig.setAssemLeftWidth(lw[0]); MoreScriptConfig.saveLayout(); }

        float[] rw = {MoreScriptConfig.getAssemRightWidth()};
        ImGui.sliderFloat(I18n.get("config.assem_right_width"), rw, 120f, 600f);
        if (rw[0] != MoreScriptConfig.getAssemRightWidth()) { MoreScriptConfig.setAssemRightWidth(rw[0]); MoreScriptConfig.saveLayout(); }

        float[] sh = {MoreScriptConfig.getAssemStatusHeight()};
        ImGui.sliderFloat(I18n.get("config.assem_status_height"), sh, 48f, 320f);
        if (sh[0] != MoreScriptConfig.getAssemStatusHeight()) { MoreScriptConfig.setAssemStatusHeight(sh[0]); MoreScriptConfig.saveLayout(); }

        ImGui.separator();
        ImGuiSafe.textDisabled(I18n.get("config.node_graph_layout"));

        float[] nggs = {MoreScriptConfig.getNodeGraphGridSize()};
        ImGui.sliderFloat(I18n.get("config.node_graph_grid_size"), nggs, 10f, 40f);
        if (nggs[0] != MoreScriptConfig.getNodeGraphGridSize()) { MoreScriptConfig.setNodeGraphGridSize(nggs[0]); MoreScriptConfig.saveConfig(); }

        boolean ngs = MoreScriptConfig.isNodeGraphSnap();
        if (ImGui.checkbox(I18n.get("config.node_graph_snap"), ngs)) {
            MoreScriptConfig.setNodeGraphSnap(!ngs);
            MoreScriptConfig.saveConfig();
        }

        boolean ngp = MoreScriptConfig.isNodeGraphPreviews();
        if (ImGui.checkbox(I18n.get("config.node_graph_previews"), ngp)) {
            MoreScriptConfig.setNodeGraphPreviews(!ngp);
            MoreScriptConfig.saveConfig();
        }
    }

    /** 以太流工具:线预览设置(厚线/颜色/十字线/彩虹)。 */
    private static void renderAetherFlow() {
        boolean cl = MoreScriptConfig.isAetherflowCrossLines();
        if (ImGui.checkbox(I18n.get("config.wireframe_cross"), cl)) {
            MoreScriptConfig.setAetherflowCrossLines(!cl);
            MoreScriptConfig.saveConfig();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.wireframe_cross_hint"));

        ImGui.separator();

        float[] lw = {MoreScriptConfig.getAetherflowLineWidth()};
        ImGui.sliderFloat(I18n.get("config.wireframe_line_width"), lw, 0.5f, 5.0f, "%.1f");
        if (lw[0] != MoreScriptConfig.getAetherflowLineWidth()) { MoreScriptConfig.setAetherflowLineWidth(lw[0]); MoreScriptConfig.saveConfig(); }

        if (!MoreScriptConfig.isAetherflowRainbow()) {
            float[] ac = {MoreScriptConfig.getAetherflowColorR(), MoreScriptConfig.getAetherflowColorG(), MoreScriptConfig.getAetherflowColorB()};
            if (ImGui.colorEdit3(I18n.get("config.wireframe_color_active"), ac)) {
                MoreScriptConfig.setAetherflowColor(ac[0], ac[1], ac[2]); MoreScriptConfig.saveConfig();
            }
            float[] ic = {MoreScriptConfig.getAetherflowInactiveR(), MoreScriptConfig.getAetherflowInactiveG(), MoreScriptConfig.getAetherflowInactiveB()};
            if (ImGui.colorEdit3(I18n.get("config.wireframe_color_inactive"), ic)) {
                MoreScriptConfig.setAetherflowInactiveColor(ic[0], ic[1], ic[2]); MoreScriptConfig.saveConfig();
            }
        } else {
            float[] ac = ColorUtil.rainbowColor(MoreScriptConfig.getAetherflowRainbowSpeed(), false);
            ImGui.colorEdit3(I18n.get("config.wireframe_color_active"), ac);
            float[] ic = ColorUtil.rainbowColor(MoreScriptConfig.getAetherflowRainbowSpeed(), true);
            ImGui.colorEdit3(I18n.get("config.wireframe_color_inactive"), ic);
        }

        ImGui.separator();

        boolean rb = MoreScriptConfig.isAetherflowRainbow();
        if (ImGui.checkbox(I18n.get("config.wireframe_rainbow"), rb)) {
            MoreScriptConfig.setAetherflowRainbow(!rb);
            MoreScriptConfig.saveConfig();
        }

        ImGui.sameLine();
        float[] sp = {MoreScriptConfig.getAetherflowRainbowSpeed()};
        ImGui.sliderFloat("##afRainbowSpeed", sp, 0.1f, 5.0f, "%.1f");
        if (sp[0] != MoreScriptConfig.getAetherflowRainbowSpeed()) { MoreScriptConfig.setAetherflowRainbowSpeed(sp[0]); MoreScriptConfig.saveConfig(); }
        ImGui.sameLine();
        ImGuiSafe.text(I18n.get("config.wireframe_rainbow_speed"));

        if (MoreScriptConfig.isAetherflowRainbow()) {
            boolean pe = MoreScriptConfig.isAetherflowRainbowPerEdge();
            if (ImGui.checkbox(I18n.get("config.rainbow_per_edge"), pe)) {
                MoreScriptConfig.setAetherflowRainbowPerEdge(!pe);
                MoreScriptConfig.saveConfig();
            }
        }

        ImGui.separator();
        ImGui.spacing();
        ImGuiSafe.textDisabled(I18n.get("config.aetherflow_repel"));
        ImGui.spacing();

        boolean rcl = MoreScriptConfig.isAetherflowRepelCrossLines();
        if (ImGui.checkbox(I18n.get("config.wireframe_cross") + "##afRepelCross", rcl)) {
            MoreScriptConfig.setAetherflowRepelCrossLines(!rcl);
            MoreScriptConfig.saveConfig();
        }

        float[] ac = {MoreScriptConfig.getAetherflowRepelColorR(), MoreScriptConfig.getAetherflowRepelColorG(), MoreScriptConfig.getAetherflowRepelColorB()};
        if (ImGui.colorEdit3(I18n.get("config.wireframe_color_active") + "##afRepelAct", ac)) {
            MoreScriptConfig.setAetherflowRepelColor(ac[0], ac[1], ac[2]); MoreScriptConfig.saveConfig();
        }
        float[] ic = {MoreScriptConfig.getAetherflowRepelInactiveR(), MoreScriptConfig.getAetherflowRepelInactiveG(), MoreScriptConfig.getAetherflowRepelInactiveB()};
        if (ImGui.colorEdit3(I18n.get("config.wireframe_color_inactive") + "##afRepelInact", ic)) {
            MoreScriptConfig.setAetherflowRepelInactiveColor(ic[0], ic[1], ic[2]); MoreScriptConfig.saveConfig();
        }
        float[] rlw = {MoreScriptConfig.getAetherflowRepelLineWidth()};
        ImGui.sliderFloat(I18n.get("config.wireframe_line_width") + "##afRepelLineW", rlw, 0.5f, 5.0f, "%.1f");
        if (rlw[0] != MoreScriptConfig.getAetherflowRepelLineWidth()) { MoreScriptConfig.setAetherflowRepelLineWidth(rlw[0]); MoreScriptConfig.saveConfig(); }
    }

    /** 包浆工具:占位(暂无配置)。 */
    private static void renderPatina() {
        ImGuiSafe.textDisabled(I18n.get("tool.common.coming_soon"));
    }

    private static void renderModelling() {
        boolean cl = MoreScriptConfig.isModellingCrossLines();
        if (ImGui.checkbox(I18n.get("config.wireframe_cross"), cl)) {
            MoreScriptConfig.setModellingCrossLines(!cl);
            MoreScriptConfig.saveConfig();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.wireframe_cross_hint"));

        ImGui.separator();

        float[] lw = {MoreScriptConfig.getModellingLineWidth()};
        ImGui.sliderFloat(I18n.get("config.wireframe_line_width"), lw, 0.5f, 5.0f, "%.1f");
        if (lw[0] != MoreScriptConfig.getModellingLineWidth()) { MoreScriptConfig.setModellingLineWidth(lw[0]); MoreScriptConfig.saveConfig(); }

        if (!MoreScriptConfig.isModellingRainbow()) {
            float[] ac = {MoreScriptConfig.getModellingColorR(), MoreScriptConfig.getModellingColorG(), MoreScriptConfig.getModellingColorB()};
            if (ImGui.colorEdit3(I18n.get("config.wireframe_color_active"), ac)) {
                MoreScriptConfig.setModellingColor(ac[0], ac[1], ac[2]); MoreScriptConfig.saveConfig();
            }
            float[] ic = {MoreScriptConfig.getModellingInactiveR(), MoreScriptConfig.getModellingInactiveG(), MoreScriptConfig.getModellingInactiveB()};
            if (ImGui.colorEdit3(I18n.get("config.wireframe_color_inactive"), ic)) {
                MoreScriptConfig.setModellingInactiveColor(ic[0], ic[1], ic[2]); MoreScriptConfig.saveConfig();
            }
        } else {
            float[] ac = ColorUtil.rainbowColor(MoreScriptConfig.getModellingRainbowSpeed(), false);
            ImGui.colorEdit3(I18n.get("config.wireframe_color_active"), ac);
            float[] ic = ColorUtil.rainbowColor(MoreScriptConfig.getModellingRainbowSpeed(), true);
            ImGui.colorEdit3(I18n.get("config.wireframe_color_inactive"), ic);
        }

        ImGui.separator();

        boolean rb = MoreScriptConfig.isModellingRainbow();
        if (ImGui.checkbox(I18n.get("config.wireframe_rainbow"), rb)) {
            MoreScriptConfig.setModellingRainbow(!rb);
            MoreScriptConfig.saveConfig();
        }

        ImGui.sameLine();
        float[] sp = {MoreScriptConfig.getModellingRainbowSpeed()};
        ImGui.sliderFloat("##modRainbowSpeed", sp, 0.1f, 5.0f, "%.1f");
        if (sp[0] != MoreScriptConfig.getModellingRainbowSpeed()) { MoreScriptConfig.setModellingRainbowSpeed(sp[0]); MoreScriptConfig.saveConfig(); }
        ImGui.sameLine();
        ImGuiSafe.text(I18n.get("config.wireframe_rainbow_speed"));

        if (MoreScriptConfig.isModellingRainbow()) {
            boolean pe = MoreScriptConfig.isModellingRainbowPerEdge();
            if (ImGui.checkbox(I18n.get("config.rainbow_per_edge"), pe)) {
                MoreScriptConfig.setModellingRainbowPerEdge(!pe);
                MoreScriptConfig.saveConfig();
            }
        }

        ImGui.separator();
        ImGui.spacing();
        ImGuiSafe.textDisabled(I18n.get("config.rev_axis"));
        ImGui.spacing();

        boolean sa = MoreScriptConfig.isRevShowAxis();
        if (ImGui.checkbox(I18n.get("config.rev_show_axis"), sa)) {
            MoreScriptConfig.setRevShowAxis(!sa);
            MoreScriptConfig.saveConfig();
        }

        if (MoreScriptConfig.isRevShowAxis()) {
            if (!MoreScriptConfig.isRevAxisRainbow()) {
                float[] axc = {MoreScriptConfig.getRevAxisColorR(), MoreScriptConfig.getRevAxisColorG(), MoreScriptConfig.getRevAxisColorB()};
                if (ImGui.colorEdit3(I18n.get("config.rev_axis_color"), axc)) {
                    MoreScriptConfig.setRevAxisColor(axc[0], axc[1], axc[2]); MoreScriptConfig.saveConfig();
                }
            } else {
                float[] axc = ColorUtil.rainbowColor(MoreScriptConfig.getRevAxisRainbowSpeed(), false);
                ImGui.colorEdit3(I18n.get("config.rev_axis_color"), axc);
            }

            float[] alw = {MoreScriptConfig.getRevAxisLineWidth()};
            ImGui.sliderFloat(I18n.get("config.wireframe_line_width") + "##revAxisLineW", alw, 0.5f, 5.0f, "%.1f");
            if (alw[0] != MoreScriptConfig.getRevAxisLineWidth()) { MoreScriptConfig.setRevAxisLineWidth(alw[0]); MoreScriptConfig.saveConfig(); }

            boolean acl = MoreScriptConfig.isRevAxisCrossLines();
            if (ImGui.checkbox(I18n.get("config.wireframe_cross") + "##revAxisCross", acl)) {
                MoreScriptConfig.setRevAxisCrossLines(!acl);
                MoreScriptConfig.saveConfig();
            }

            ImGui.separator();

            boolean arb = MoreScriptConfig.isRevAxisRainbow();
            if (ImGui.checkbox(I18n.get("config.wireframe_rainbow") + "##revAxisRainbow", arb)) {
                MoreScriptConfig.setRevAxisRainbow(!arb);
                MoreScriptConfig.saveConfig();
            }

            ImGui.sameLine();
            float[] asp = {MoreScriptConfig.getRevAxisRainbowSpeed()};
            ImGui.sliderFloat("##revAxisRainbowSpeed", asp, 0.1f, 5.0f, "%.1f");
            if (asp[0] != MoreScriptConfig.getRevAxisRainbowSpeed()) { MoreScriptConfig.setRevAxisRainbowSpeed(asp[0]); MoreScriptConfig.saveConfig(); }
            ImGui.sameLine();
            ImGuiSafe.text(I18n.get("config.wireframe_rainbow_speed"));
        }

        ImGui.separator();

        if (ImGui.button(I18n.get("config.wireframe_reset_color"))) {
            MoreScriptConfig.setModellingColor(0, 1.0f, 0);
            MoreScriptConfig.setModellingInactiveColor(0, 0.5f, 0);
            MoreScriptConfig.setModellingRainbow(false);
            MoreScriptConfig.saveConfig();
        }

        ImGui.sameLine();
        if (ImGui.button(I18n.get("config.wireframe_sync_from_shape"))) {
            MoreScriptConfig.setWireColor(MoreScriptConfig.getModellingColorR(), MoreScriptConfig.getModellingColorG(), MoreScriptConfig.getModellingColorB());
            MoreScriptConfig.setWireInactiveColor(MoreScriptConfig.getModellingInactiveR(), MoreScriptConfig.getModellingInactiveG(), MoreScriptConfig.getModellingInactiveB());
            MoreScriptConfig.setWireframeLineWidth(MoreScriptConfig.getModellingLineWidth());
            MoreScriptConfig.setWireframeCrossLines(MoreScriptConfig.isModellingCrossLines());
            MoreScriptConfig.setWireframeRainbow(MoreScriptConfig.isModellingRainbow());
            MoreScriptConfig.setWireframeRainbowPerEdge(MoreScriptConfig.isModellingRainbowPerEdge());
            MoreScriptConfig.setWireframeRainbowSpeed(MoreScriptConfig.getModellingRainbowSpeed());
            MoreScriptConfig.saveConfig();
        }

    }

    private static void renderShape() {
        boolean sw = MoreScriptConfig.isSimplifyWireframe();
        if (ImGui.checkbox(I18n.get("config.simplify_wireframe"), sw)) {
            MoreScriptConfig.setSimplifyWireframe(!sw);
            MoreScriptConfig.saveConfig();
        }

        boolean cl = MoreScriptConfig.isWireframeCrossLines();
        if (ImGui.checkbox(I18n.get("config.wireframe_cross"), cl)) {
            MoreScriptConfig.setWireframeCrossLines(!cl);
            MoreScriptConfig.saveConfig();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.wireframe_cross_hint"));

        ImGui.separator();

        float[] lw = {MoreScriptConfig.getWireframeLineWidth()};
        ImGui.sliderFloat(I18n.get("config.wireframe_line_width"), lw, 0.5f, 5.0f, "%.1f");
        if (lw[0] != MoreScriptConfig.getWireframeLineWidth()) { MoreScriptConfig.setWireframeLineWidth(lw[0]); MoreScriptConfig.saveConfig(); }

        int[] pl = {MoreScriptConfig.getImportPreviewEdgeLimit()};
        ImGui.sliderInt(I18n.get("config.import_preview_edge_limit"), pl, 10_000, 1_000_000);
        if (pl[0] != MoreScriptConfig.getImportPreviewEdgeLimit()) {
            MoreScriptConfig.setImportPreviewEdgeLimit(pl[0]);
            MoreScriptConfig.saveConfig();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.import_preview_edge_limit_hint"));

        if (!MoreScriptConfig.isWireframeRainbow()) {
            float[] ac = {MoreScriptConfig.getWireColorR(), MoreScriptConfig.getWireColorG(), MoreScriptConfig.getWireColorB()};
            if (ImGui.colorEdit3(I18n.get("config.wireframe_color_active"), ac)) {
                MoreScriptConfig.setWireColor(ac[0], ac[1], ac[2]); MoreScriptConfig.saveConfig();
            }

            float[] ic = {MoreScriptConfig.getWireInactiveR(), MoreScriptConfig.getWireInactiveG(), MoreScriptConfig.getWireInactiveB()};
            if (ImGui.colorEdit3(I18n.get("config.wireframe_color_inactive"), ic)) {
                MoreScriptConfig.setWireInactiveColor(ic[0], ic[1], ic[2]); MoreScriptConfig.saveConfig();
            }
        } else {
            float[] ac = ColorUtil.rainbowColor(MoreScriptConfig.getWireframeRainbowSpeed(), false);
            ImGui.colorEdit3(I18n.get("config.wireframe_color_active"), ac);

            float[] ic = ColorUtil.rainbowColor(MoreScriptConfig.getWireframeRainbowSpeed(), true);
            ImGui.colorEdit3(I18n.get("config.wireframe_color_inactive"), ic);
        }

        ImGui.separator();

        boolean rb = MoreScriptConfig.isWireframeRainbow();
        if (ImGui.checkbox(I18n.get("config.wireframe_rainbow"), rb)) {
            MoreScriptConfig.setWireframeRainbow(!rb);
            MoreScriptConfig.saveConfig();
        }

        ImGui.sameLine();
        float[] sp = {MoreScriptConfig.getWireframeRainbowSpeed()};
        ImGui.sliderFloat("##rainbowSpeed", sp, 0.1f, 5.0f, "%.1f");
        if (sp[0] != MoreScriptConfig.getWireframeRainbowSpeed()) { MoreScriptConfig.setWireframeRainbowSpeed(sp[0]); MoreScriptConfig.saveConfig(); }
        ImGui.sameLine();
        ImGuiSafe.text(I18n.get("config.wireframe_rainbow_speed"));

        if (MoreScriptConfig.isWireframeRainbow()) {
            boolean pe = MoreScriptConfig.isWireframeRainbowPerEdge();
            if (ImGui.checkbox(I18n.get("config.rainbow_per_edge"), pe)) {
                MoreScriptConfig.setWireframeRainbowPerEdge(!pe);
                MoreScriptConfig.saveConfig();
            }
        }

        if (ImGui.button(I18n.get("config.wireframe_reset_color"))) {
            MoreScriptConfig.setWireColor(0, 1.0f, 0);
            MoreScriptConfig.setWireInactiveColor(0, 0.5f, 0);
            MoreScriptConfig.setWireframeRainbow(false);
            MoreScriptConfig.saveConfig();
        }

        ImGui.sameLine();
        if (ImGui.button(I18n.get("config.wireframe_sync_from_modelling"))) {
            MoreScriptConfig.setModellingColor(MoreScriptConfig.getWireColorR(), MoreScriptConfig.getWireColorG(), MoreScriptConfig.getWireColorB());
            MoreScriptConfig.setModellingInactiveColor(MoreScriptConfig.getWireInactiveR(), MoreScriptConfig.getWireInactiveG(), MoreScriptConfig.getWireInactiveB());
            MoreScriptConfig.setModellingLineWidth(MoreScriptConfig.getWireframeLineWidth());
            MoreScriptConfig.setModellingCrossLines(MoreScriptConfig.isWireframeCrossLines());
            MoreScriptConfig.setModellingRainbow(MoreScriptConfig.isWireframeRainbow());
            MoreScriptConfig.setModellingRainbowPerEdge(MoreScriptConfig.isWireframeRainbowPerEdge());
            MoreScriptConfig.setModellingRainbowSpeed(MoreScriptConfig.getWireframeRainbowSpeed());
            MoreScriptConfig.saveConfig();
        }

    }

    private static void renderImport() {
        float[] sw = {MoreScriptConfig.getShapeWeight()};
        ImGui.sliderFloat(I18n.get("config.shape_weight_label"), sw, 0.0f, 1.0f, "%.2f");
        if (sw[0] != MoreScriptConfig.getShapeWeight()) {
            MoreScriptConfig.setShapeWeight(sw[0]);
            MoreScriptConfig.saveConfig();
        }
        ImGuiSafe.textDisabled(I18n.get("config.shape_weight_hint"));

        ImGui.separator();

        boolean fe = MoreScriptConfig.isPaletteExcludeFluid();
        if (ImGui.checkbox(I18n.get("config.palette_exclude_fluid"), fe)) {
            MoreScriptConfig.setPaletteExcludeFluid(!fe);
            MoreScriptConfig.saveConfig();
        }
        boolean ge = MoreScriptConfig.isPaletteExcludeGlass();
        if (ImGui.checkbox(I18n.get("config.palette_exclude_glass"), ge)) {
            MoreScriptConfig.setPaletteExcludeGlass(!ge);
            MoreScriptConfig.saveConfig();
        }
        boolean le = MoreScriptConfig.isPaletteExcludeLuminous();
        if (ImGui.checkbox(I18n.get("config.palette_exclude_luminous"), le)) {
            MoreScriptConfig.setPaletteExcludeLuminous(!le);
            MoreScriptConfig.saveConfig();
        }

    }

    private ConfigScreen() {}
}
