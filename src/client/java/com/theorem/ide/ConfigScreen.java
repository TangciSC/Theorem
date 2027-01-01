package com.theorem.ide;

import com.theorem.api.color.ColorUtil;
import com.theorem.i18n.I18n;
import com.theorem.ui.ImGuiSafe;
import com.theorem.ui.TheoremTheme;
import com.theorem.ui.TheoremWindowScope;
import com.theorem.ui.TheoremWindowState;
import imgui.moulberry92.ImGui;
import imgui.moulberry92.ImGuiKeyData;
import imgui.moulberry92.flag.ImGuiCol;
import imgui.moulberry92.flag.ImGuiCond;
import imgui.moulberry92.flag.ImGuiKey;
import imgui.moulberry92.type.ImBoolean;

/**
 * Theorem 设置窗口 UI:分类侧栏 + 各分类控件。
 * 配置数据与持久化在 TheoremConfig,彩虹色数学在 ColorUtil。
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

    // 窗口开合状态用范式对象：动画 key 与 open 标志收在一处（见 TheoremWindowState）。
    private static final TheoremWindowState STATE = new TheoremWindowState("config");
    private static ConfigCategory activeCategory = ConfigCategory.GENERAL;
    private static int recordingShortcut = -1; // 0=save 1=saveAll 2=find

    public static void open()  { STATE.open(); }
    public static void close() { STATE.close(); }
    public static boolean isOpen() { return STATE.isOpen(); }

    public static void render() {
        // 范式入口：尺寸记忆 + 开窗淡入 + 主题作用域 + Alpha 配对 + 稳定窗口 ID
        // 全由 TheoremWindowScope 负责，这里只写内容。
        TheoremWindowScope.frame(STATE, "Theorem " + I18n.get("menu.config"), 540f, 360f, () -> {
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
        boolean un = TheoremConfig.isUnifiedNormals();
        if (ImGui.checkbox(I18n.get("config.unified_normals"), un)) {
            TheoremConfig.setUnifiedNormals(!un);
            TheoremConfig.saveConfig();
        }

        ImGui.spacing();
        ImGui.separator();
        ImGui.spacing();
        ImGuiSafe.text(I18n.get("config.ui_section"));

        boolean dbg = TheoremConfig.isUiShowDebug();
        if (ImGui.checkbox(I18n.get("config.ui.show_debug"), dbg)) {
            TheoremConfig.setUiShowDebug(!dbg);
            TheoremConfig.saveConfig();
        }
        boolean adv = TheoremConfig.isUiShowAdvanced();
        if (ImGui.checkbox(I18n.get("config.ui.show_advanced"), adv)) {
            TheoremConfig.setUiShowAdvanced(!adv);
            TheoremConfig.saveConfig();
        }
        boolean keep = TheoremConfig.isUiShowKeepOnExecute();
        if (ImGui.checkbox(I18n.get("config.ui.show_keep_on_execute"), keep)) {
            TheoremConfig.setUiShowKeepOnExecute(!keep);
            TheoremConfig.saveConfig();
        }
        boolean var = TheoremConfig.isUiShowVariant();
        if (ImGui.checkbox(I18n.get("config.ui.show_variant"), var)) {
            TheoremConfig.setUiShowVariant(!var);
            TheoremConfig.saveConfig();
        }

        ImGui.spacing();
        ImGui.separator();
        ImGui.spacing();

        // ---- 视觉主题：三选一（热切换，不需重启）----
        ImGuiSafe.text(I18n.get("config.theme_section"));

        int mode = TheoremConfig.getThemeMode();
        int newMode = mode;
        if (ImGui.radioButton(I18n.get("config.theme.scoped"), mode == TheoremConfig.THEME_DCC_SCOPED)) {
            newMode = TheoremConfig.THEME_DCC_SCOPED;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.theme.scoped_hint"));

        if (ImGui.radioButton(I18n.get("config.theme.global"), mode == TheoremConfig.THEME_DCC_GLOBAL)) {
            newMode = TheoremConfig.THEME_DCC_GLOBAL;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.theme.global_hint"));

        if (ImGui.radioButton(I18n.get("config.theme.host"), mode == TheoremConfig.THEME_FOLLOW_HOST)) {
            newMode = TheoremConfig.THEME_FOLLOW_HOST;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.theme.host_hint"));

        if (newMode != mode) {
            TheoremConfig.setThemeMode(newMode);
        }

        // 全局模式的代价必须显式写出来，不能只靠 tooltip —— 用户不会去悬停每一个单选钮。
        if (mode == TheoremConfig.THEME_DCC_GLOBAL) {
            TheoremTheme.pushColor(ImGuiCol.Text, TheoremTheme.WARN);
            ImGuiSafe.textWrapped(I18n.get("config.theme.global_warning"));
            ImGui.popStyleColor();
        }
        // 状态回读：确认样式到底改了没有（"设置没生效"这类问题靠它一眼看出来）
        TheoremTheme.pushColor(ImGuiCol.Text, TheoremTheme.TEXT_DIM);
        ImGuiSafe.text(I18n.get("config.theme.status",
            TheoremTheme.isGlobalApplied() ? "ON" : "off"));
        ImGui.popStyleColor();

        ImGui.spacing();
        ImGui.separator();
        ImGui.spacing();

        // ---- 动画 ----
        ImGuiSafe.text(I18n.get("config.anim_section"));

        boolean animOn = TheoremConfig.isAnimEnabled();
        if (ImGui.checkbox(I18n.get("config.anim.enabled"), animOn)) {
            TheoremConfig.setAnimEnabled(!animOn);
            // 关掉动画时把速度滑块也重置视觉效果：否则滑块停在中值但实际无动画，会让人困惑
            animOn = !animOn;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.anim.enabled_hint"));

        // 速度滑块：拖动中不写盘（会疯狂写文件），松手才落盘。
        // 这与项目里其它滑块的既有做法一致。
        animSpeedBuf[0] = TheoremConfig.getAnimSpeed();
        ImGui.setNextItemWidth(220f);
        if (ImGui.sliderFloat(I18n.get("config.anim.speed"), animSpeedBuf, 0.25f, 4.0f, "%.2fx")) {
            TheoremConfig.setAnimSpeed(animSpeedBuf[0]);
        }
        if (ImGui.isItemDeactivatedAfterEdit()) {
            TheoremConfig.saveConfig();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.anim.speed_hint"));

        TheoremTheme.pushColor(ImGuiCol.Text, TheoremTheme.TEXT_DIM);
        ImGuiSafe.text(I18n.get("config.anim.status",
            String.format("%.2f", TheoremConfig.getAnimSpeed()),
            TheoremConfig.isAnimEnabled() ? "ON" : "off"));
        ImGui.popStyleColor();

        // 三个"预览"按钮：改完速度直接点一下看手感，不用去别的界面找。
        // 前两个是瞬变控件（无动画），第三个是带动画的 —— 对比着看最直观。
        if (TheoremTheme.animatedButton(I18n.get("config.anim.preview") + "##animPrev", "cfg.animPrev")) {
            // 无动作：只为展示悬停过渡
        }
        ImGui.sameLine();
        TheoremTheme.pushColor(ImGuiCol.Text, TheoremTheme.TEXT_FAINT);
        ImGuiSafe.text(I18n.get("config.anim.preview_hint"));
        ImGui.popStyleColor();
    }

    /** 动画速度滑块的可变缓冲（ImGui 的 sliderFloat 需要数组）。 */
    private static final float[] animSpeedBuf = { 1.0f };

    private static void renderIde() {
        boolean v = TheoremConfig.isAutoSaveEnabled();
        if (ImGui.checkbox(I18n.get("config.auto_save"), v)) {
            TheoremConfig.setAutoSaveEnabled(!v);
            TheoremConfig.saveConfig();
        }

        if (TheoremConfig.isAutoSaveEnabled()) {
            int[] iv = {TheoremConfig.getAutoSaveIntervalMinutes()};
            ImGui.sliderInt(I18n.get("config.interval"), iv, 1, 60);
            if (iv[0] != TheoremConfig.getAutoSaveIntervalMinutes()) {
                TheoremConfig.setAutoSaveInterval(iv[0]);
                TheoremConfig.saveConfig();
            }
        } else {
            ImGuiSafe.textDisabled("(" + I18n.get("config.disabled_hint") + ")");
        }

        ImGui.spacing();
        ImGui.separator();
        ImGui.spacing();
        ImGuiSafe.textDisabled(I18n.get("config.auto_save_note"));

        boolean lc = TheoremConfig.isLiveCheckEnabled();
        if (ImGui.checkbox(I18n.get("config.live_check"), lc)) {
            TheoremConfig.setLiveCheckEnabled(!lc);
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

        shortcutRow(I18n.get("config.shortcut.save"), "Ctrl+", () -> TheoremConfig.getKeySave(), 0);
        shortcutRow(I18n.get("config.shortcut.save_all"), "Ctrl+Shift+", () -> TheoremConfig.getKeySaveAll(), 1);
        shortcutRow(I18n.get("config.shortcut.find"), "Ctrl+", () -> TheoremConfig.getKeyFind(), 2);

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
                case 0 -> TheoremConfig.setKeySave(i);
                case 1 -> TheoremConfig.setKeySaveAll(i);
                case 2 -> TheoremConfig.setKeyFind(i);
            }
            recordingShortcut = -1;
            TheoremConfig.saveConfig();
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
        float[] ev = {TheoremConfig.getVoxelEps()};
        ImGui.sliderFloat(I18n.get("config.voxel_eps"), ev, 0.0001f, 0.01f, "%.4f");
        if (ev[0] != TheoremConfig.getVoxelEps()) { TheoremConfig.setVoxelEps(ev[0]); TheoremConfig.saveConfig(); }
        // 薄区域实验：阈值可调（<1 格 = 默认）。滑块只写配置，
        // 真正推给原生侧发生在下一次体素化前（VoxelizationHelper.syncThinThreshold）。
        float[] th = {TheoremConfig.getThinThreshold()};
        ImGui.sliderFloat(I18n.get("config.thin_threshold"), th, 0.0625f, 2.0f, "%.3f");
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.thin_threshold_hint"));
        if (th[0] != TheoremConfig.getThinThreshold()) {
            TheoremConfig.setThinThreshold(th[0]);
            TheoremConfig.saveConfig();
        }
        boolean sm = TheoremConfig.isVoxelSolidMode();
        if (ImGui.checkbox(I18n.get("config.voxel_solid_mode"), sm)) {
            TheoremConfig.setVoxelSolidMode(!sm); TheoremConfig.saveConfig();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_solid_mode_hint"));
        ImGui.spacing();
        ImGuiSafe.text(I18n.get("config.voxel_r64_mode"));
        int drm = TheoremConfig.getDeepRoundMode();
        int newDrm = drm;
        if (ImGui.radioButton(I18n.get("config.voxel_r64_mode.full"), drm == TheoremConfig.DEEP_ROUND_FULL)) {
            newDrm = TheoremConfig.DEEP_ROUND_FULL;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_r64_mode.full_hint"));
        if (ImGui.radioButton(I18n.get("config.voxel_r64_mode.cross_family"), drm == TheoremConfig.DEEP_ROUND_CROSS_FAMILY)) {
            newDrm = TheoremConfig.DEEP_ROUND_CROSS_FAMILY;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_r64_mode.cross_family_hint"));
        if (ImGui.radioButton(I18n.get("config.voxel_r64_mode.no_r64"), drm == TheoremConfig.DEEP_ROUND_NO_R64)) {
            newDrm = TheoremConfig.DEEP_ROUND_NO_R64;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_r64_mode.no_r64_hint"));
        if (ImGui.radioButton(I18n.get("config.voxel_r64_mode.off"), drm == TheoremConfig.DEEP_ROUND_OFF)) {
            newDrm = TheoremConfig.DEEP_ROUND_OFF;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_r64_mode.off_hint"));
        if (newDrm != drm) { TheoremConfig.setDeepRoundMode(newDrm); TheoremConfig.saveConfig(); }
        ImGui.spacing();
        ImGuiSafe.text(I18n.get("config.voxel_gpu_mode"));
        int gm = TheoremConfig.getVoxelGpuMode();
        int newGm = gm;
        if (ImGui.radioButton(I18n.get("config.voxel_gpu_mode.off"), gm == TheoremConfig.GPU_MODE_OFF)) {
            newGm = TheoremConfig.GPU_MODE_OFF;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_gpu_mode.off_hint"));
        if (ImGui.radioButton(I18n.get("config.voxel_gpu_mode.auto"), gm == TheoremConfig.GPU_MODE_AUTO)) {
            newGm = TheoremConfig.GPU_MODE_AUTO;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_gpu_mode.auto_hint"));
        if (ImGui.radioButton(I18n.get("config.voxel_gpu_mode.vulkan"), gm == TheoremConfig.GPU_MODE_VULKAN)) {
            newGm = TheoremConfig.GPU_MODE_VULKAN;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_gpu_mode.vulkan_hint"));
        if (ImGui.radioButton(I18n.get("config.voxel_gpu_mode.dx12"), gm == TheoremConfig.GPU_MODE_DX12)) {
            newGm = TheoremConfig.GPU_MODE_DX12;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_gpu_mode.dx12_hint"));
        if (ImGui.radioButton(I18n.get("config.voxel_gpu_mode.gl"), gm == TheoremConfig.GPU_MODE_GL)) {
            newGm = TheoremConfig.GPU_MODE_GL;
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.voxel_gpu_mode.gl_hint"));
        if (newGm != gm) { TheoremConfig.setVoxelGpuMode(newGm); TheoremConfig.saveConfig(); }


        float[] mt = {TheoremConfig.getMetaballThreshold()};
        ImGui.sliderFloat(I18n.get("config.metaball_threshold"), mt, 0.001f, 1.0f, "%.3f");
        if (mt[0] != TheoremConfig.getMetaballThreshold()) { TheoremConfig.setMetaballThreshold(mt[0]); TheoremConfig.saveConfig(); }

        boolean me = TheoremConfig.isMetaballEnabled();
        if (ImGui.checkbox(I18n.get("config.metaball_enabled"), me)) {
            TheoremConfig.setMetaballEnabled(!me); TheoremConfig.saveConfig();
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
        boolean orc = TheoremConfig.isOrthoRenderEnabled();
        if (ImGui.checkbox(I18n.get("config.ortho_render_enabled"), orc)) {
            TheoremConfig.setOrthoRenderEnabled(!orc);
            TheoremConfig.saveConfig();
        }
        if (ImGui.isItemHovered()) {
            ImGuiSafe.setTooltip(I18n.get("config.ortho_render_enabled_hint"));
        }
    }

    /** 组合装配工具:程序化蓝图窗口布局(长期偏好)。 */
    private static void renderAssemblage() {
        float[] lw = {TheoremConfig.getAssemLeftWidth()};
        ImGui.sliderFloat(I18n.get("config.assem_left_width"), lw, 120f, 600f);
        if (lw[0] != TheoremConfig.getAssemLeftWidth()) { TheoremConfig.setAssemLeftWidth(lw[0]); TheoremConfig.saveLayout(); }

        float[] rw = {TheoremConfig.getAssemRightWidth()};
        ImGui.sliderFloat(I18n.get("config.assem_right_width"), rw, 120f, 600f);
        if (rw[0] != TheoremConfig.getAssemRightWidth()) { TheoremConfig.setAssemRightWidth(rw[0]); TheoremConfig.saveLayout(); }

        float[] sh = {TheoremConfig.getAssemStatusHeight()};
        ImGui.sliderFloat(I18n.get("config.assem_status_height"), sh, 48f, 320f);
        if (sh[0] != TheoremConfig.getAssemStatusHeight()) { TheoremConfig.setAssemStatusHeight(sh[0]); TheoremConfig.saveLayout(); }

        ImGui.separator();
        ImGuiSafe.textDisabled(I18n.get("config.node_graph_layout"));

        float[] nggs = {TheoremConfig.getNodeGraphGridSize()};
        ImGui.sliderFloat(I18n.get("config.node_graph_grid_size"), nggs, 10f, 40f);
        if (nggs[0] != TheoremConfig.getNodeGraphGridSize()) { TheoremConfig.setNodeGraphGridSize(nggs[0]); TheoremConfig.saveConfig(); }

        boolean ngs = TheoremConfig.isNodeGraphSnap();
        if (ImGui.checkbox(I18n.get("config.node_graph_snap"), ngs)) {
            TheoremConfig.setNodeGraphSnap(!ngs);
            TheoremConfig.saveConfig();
        }

        boolean ngp = TheoremConfig.isNodeGraphPreviews();
        if (ImGui.checkbox(I18n.get("config.node_graph_previews"), ngp)) {
            TheoremConfig.setNodeGraphPreviews(!ngp);
            TheoremConfig.saveConfig();
        }
    }

    /** 以太流工具:线预览设置(厚线/颜色/十字线/彩虹)。 */
    private static void renderAetherFlow() {
        boolean cl = TheoremConfig.isAetherflowCrossLines();
        if (ImGui.checkbox(I18n.get("config.wireframe_cross"), cl)) {
            TheoremConfig.setAetherflowCrossLines(!cl);
            TheoremConfig.saveConfig();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.wireframe_cross_hint"));

        ImGui.separator();

        float[] lw = {TheoremConfig.getAetherflowLineWidth()};
        ImGui.sliderFloat(I18n.get("config.wireframe_line_width"), lw, 0.5f, 5.0f, "%.1f");
        if (lw[0] != TheoremConfig.getAetherflowLineWidth()) { TheoremConfig.setAetherflowLineWidth(lw[0]); TheoremConfig.saveConfig(); }

        if (!TheoremConfig.isAetherflowRainbow()) {
            float[] ac = {TheoremConfig.getAetherflowColorR(), TheoremConfig.getAetherflowColorG(), TheoremConfig.getAetherflowColorB()};
            if (ImGui.colorEdit3(I18n.get("config.wireframe_color_active"), ac)) {
                TheoremConfig.setAetherflowColor(ac[0], ac[1], ac[2]); TheoremConfig.saveConfig();
            }
            float[] ic = {TheoremConfig.getAetherflowInactiveR(), TheoremConfig.getAetherflowInactiveG(), TheoremConfig.getAetherflowInactiveB()};
            if (ImGui.colorEdit3(I18n.get("config.wireframe_color_inactive"), ic)) {
                TheoremConfig.setAetherflowInactiveColor(ic[0], ic[1], ic[2]); TheoremConfig.saveConfig();
            }
        } else {
            float[] ac = ColorUtil.rainbowColor(TheoremConfig.getAetherflowRainbowSpeed(), false);
            ImGui.colorEdit3(I18n.get("config.wireframe_color_active"), ac);
            float[] ic = ColorUtil.rainbowColor(TheoremConfig.getAetherflowRainbowSpeed(), true);
            ImGui.colorEdit3(I18n.get("config.wireframe_color_inactive"), ic);
        }

        ImGui.separator();

        boolean rb = TheoremConfig.isAetherflowRainbow();
        if (ImGui.checkbox(I18n.get("config.wireframe_rainbow"), rb)) {
            TheoremConfig.setAetherflowRainbow(!rb);
            TheoremConfig.saveConfig();
        }

        ImGui.sameLine();
        float[] sp = {TheoremConfig.getAetherflowRainbowSpeed()};
        ImGui.sliderFloat("##afRainbowSpeed", sp, 0.1f, 5.0f, "%.1f");
        if (sp[0] != TheoremConfig.getAetherflowRainbowSpeed()) { TheoremConfig.setAetherflowRainbowSpeed(sp[0]); TheoremConfig.saveConfig(); }
        ImGui.sameLine();
        ImGuiSafe.text(I18n.get("config.wireframe_rainbow_speed"));

        if (TheoremConfig.isAetherflowRainbow()) {
            boolean pe = TheoremConfig.isAetherflowRainbowPerEdge();
            if (ImGui.checkbox(I18n.get("config.rainbow_per_edge"), pe)) {
                TheoremConfig.setAetherflowRainbowPerEdge(!pe);
                TheoremConfig.saveConfig();
            }
        }

        ImGui.separator();
        ImGui.spacing();
        ImGuiSafe.textDisabled(I18n.get("config.aetherflow_repel"));
        ImGui.spacing();

        boolean rcl = TheoremConfig.isAetherflowRepelCrossLines();
        if (ImGui.checkbox(I18n.get("config.wireframe_cross") + "##afRepelCross", rcl)) {
            TheoremConfig.setAetherflowRepelCrossLines(!rcl);
            TheoremConfig.saveConfig();
        }

        float[] ac = {TheoremConfig.getAetherflowRepelColorR(), TheoremConfig.getAetherflowRepelColorG(), TheoremConfig.getAetherflowRepelColorB()};
        if (ImGui.colorEdit3(I18n.get("config.wireframe_color_active") + "##afRepelAct", ac)) {
            TheoremConfig.setAetherflowRepelColor(ac[0], ac[1], ac[2]); TheoremConfig.saveConfig();
        }
        float[] ic = {TheoremConfig.getAetherflowRepelInactiveR(), TheoremConfig.getAetherflowRepelInactiveG(), TheoremConfig.getAetherflowRepelInactiveB()};
        if (ImGui.colorEdit3(I18n.get("config.wireframe_color_inactive") + "##afRepelInact", ic)) {
            TheoremConfig.setAetherflowRepelInactiveColor(ic[0], ic[1], ic[2]); TheoremConfig.saveConfig();
        }
        float[] rlw = {TheoremConfig.getAetherflowRepelLineWidth()};
        ImGui.sliderFloat(I18n.get("config.wireframe_line_width") + "##afRepelLineW", rlw, 0.5f, 5.0f, "%.1f");
        if (rlw[0] != TheoremConfig.getAetherflowRepelLineWidth()) { TheoremConfig.setAetherflowRepelLineWidth(rlw[0]); TheoremConfig.saveConfig(); }
    }

    /** 包浆工具:占位(暂无配置)。 */
    private static void renderPatina() {
        ImGuiSafe.textDisabled(I18n.get("tool.common.coming_soon"));
    }

    private static void renderModelling() {
        // 曲面细分模式：常规（均匀网格，默认）或自适应（按曲率；当前用于 Bezier 预览）。
        ImGuiSafe.text(I18n.get("config.modelling_subdiv_section"));
        int subdivMode = TheoremConfig.getModellingSubdivisionMode();
        if (ImGui.radioButton(I18n.get("config.modelling_subdiv_regular"),
                subdivMode == TheoremConfig.MODELLING_SUBDIV_REGULAR)) {
            TheoremConfig.setModellingSubdivisionMode(TheoremConfig.MODELLING_SUBDIV_REGULAR);
            TheoremConfig.saveConfig();
        }
        if (ImGui.radioButton(I18n.get("config.modelling_subdiv_adaptive"),
                subdivMode == TheoremConfig.MODELLING_SUBDIV_ADAPTIVE)) {
            TheoremConfig.setModellingSubdivisionMode(TheoremConfig.MODELLING_SUBDIV_ADAPTIVE);
            TheoremConfig.saveConfig();
        }
        ImGuiSafe.textWrapped(I18n.get("config.modelling_subdiv_hint"));
        ImGui.separator();

        boolean cl = TheoremConfig.isModellingCrossLines();
        if (ImGui.checkbox(I18n.get("config.wireframe_cross"), cl)) {
            TheoremConfig.setModellingCrossLines(!cl);
            TheoremConfig.saveConfig();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.wireframe_cross_hint"));

        ImGui.separator();

        float[] lw = {TheoremConfig.getModellingLineWidth()};
        ImGui.sliderFloat(I18n.get("config.wireframe_line_width"), lw, 0.5f, 5.0f, "%.1f");
        if (lw[0] != TheoremConfig.getModellingLineWidth()) { TheoremConfig.setModellingLineWidth(lw[0]); TheoremConfig.saveConfig(); }

        if (!TheoremConfig.isModellingRainbow()) {
            float[] ac = {TheoremConfig.getModellingColorR(), TheoremConfig.getModellingColorG(), TheoremConfig.getModellingColorB()};
            if (ImGui.colorEdit3(I18n.get("config.wireframe_color_active"), ac)) {
                TheoremConfig.setModellingColor(ac[0], ac[1], ac[2]); TheoremConfig.saveConfig();
            }
            float[] ic = {TheoremConfig.getModellingInactiveR(), TheoremConfig.getModellingInactiveG(), TheoremConfig.getModellingInactiveB()};
            if (ImGui.colorEdit3(I18n.get("config.wireframe_color_inactive"), ic)) {
                TheoremConfig.setModellingInactiveColor(ic[0], ic[1], ic[2]); TheoremConfig.saveConfig();
            }
        } else {
            float[] ac = ColorUtil.rainbowColor(TheoremConfig.getModellingRainbowSpeed(), false);
            ImGui.colorEdit3(I18n.get("config.wireframe_color_active"), ac);
            float[] ic = ColorUtil.rainbowColor(TheoremConfig.getModellingRainbowSpeed(), true);
            ImGui.colorEdit3(I18n.get("config.wireframe_color_inactive"), ic);
        }

        ImGui.separator();

        boolean rb = TheoremConfig.isModellingRainbow();
        if (ImGui.checkbox(I18n.get("config.wireframe_rainbow"), rb)) {
            TheoremConfig.setModellingRainbow(!rb);
            TheoremConfig.saveConfig();
        }

        ImGui.sameLine();
        float[] sp = {TheoremConfig.getModellingRainbowSpeed()};
        ImGui.sliderFloat("##modRainbowSpeed", sp, 0.1f, 5.0f, "%.1f");
        if (sp[0] != TheoremConfig.getModellingRainbowSpeed()) { TheoremConfig.setModellingRainbowSpeed(sp[0]); TheoremConfig.saveConfig(); }
        ImGui.sameLine();
        ImGuiSafe.text(I18n.get("config.wireframe_rainbow_speed"));

        if (TheoremConfig.isModellingRainbow()) {
            boolean pe = TheoremConfig.isModellingRainbowPerEdge();
            if (ImGui.checkbox(I18n.get("config.rainbow_per_edge"), pe)) {
                TheoremConfig.setModellingRainbowPerEdge(!pe);
                TheoremConfig.saveConfig();
            }
        }

        ImGui.separator();
        ImGui.spacing();
        ImGuiSafe.textDisabled(I18n.get("config.rev_axis"));
        ImGui.spacing();

        boolean sa = TheoremConfig.isRevShowAxis();
        if (ImGui.checkbox(I18n.get("config.rev_show_axis"), sa)) {
            TheoremConfig.setRevShowAxis(!sa);
            TheoremConfig.saveConfig();
        }

        if (TheoremConfig.isRevShowAxis()) {
            if (!TheoremConfig.isRevAxisRainbow()) {
                float[] axc = {TheoremConfig.getRevAxisColorR(), TheoremConfig.getRevAxisColorG(), TheoremConfig.getRevAxisColorB()};
                if (ImGui.colorEdit3(I18n.get("config.rev_axis_color"), axc)) {
                    TheoremConfig.setRevAxisColor(axc[0], axc[1], axc[2]); TheoremConfig.saveConfig();
                }
            } else {
                float[] axc = ColorUtil.rainbowColor(TheoremConfig.getRevAxisRainbowSpeed(), false);
                ImGui.colorEdit3(I18n.get("config.rev_axis_color"), axc);
            }

            float[] alw = {TheoremConfig.getRevAxisLineWidth()};
            ImGui.sliderFloat(I18n.get("config.wireframe_line_width") + "##revAxisLineW", alw, 0.5f, 5.0f, "%.1f");
            if (alw[0] != TheoremConfig.getRevAxisLineWidth()) { TheoremConfig.setRevAxisLineWidth(alw[0]); TheoremConfig.saveConfig(); }

            boolean acl = TheoremConfig.isRevAxisCrossLines();
            if (ImGui.checkbox(I18n.get("config.wireframe_cross") + "##revAxisCross", acl)) {
                TheoremConfig.setRevAxisCrossLines(!acl);
                TheoremConfig.saveConfig();
            }

            ImGui.separator();

            boolean arb = TheoremConfig.isRevAxisRainbow();
            if (ImGui.checkbox(I18n.get("config.wireframe_rainbow") + "##revAxisRainbow", arb)) {
                TheoremConfig.setRevAxisRainbow(!arb);
                TheoremConfig.saveConfig();
            }

            ImGui.sameLine();
            float[] asp = {TheoremConfig.getRevAxisRainbowSpeed()};
            ImGui.sliderFloat("##revAxisRainbowSpeed", asp, 0.1f, 5.0f, "%.1f");
            if (asp[0] != TheoremConfig.getRevAxisRainbowSpeed()) { TheoremConfig.setRevAxisRainbowSpeed(asp[0]); TheoremConfig.saveConfig(); }
            ImGui.sameLine();
            ImGuiSafe.text(I18n.get("config.wireframe_rainbow_speed"));
        }

        ImGui.separator();

        if (ImGui.button(I18n.get("config.wireframe_reset_color"))) {
            TheoremConfig.setModellingColor(0, 1.0f, 0);
            TheoremConfig.setModellingInactiveColor(0, 0.5f, 0);
            TheoremConfig.setModellingRainbow(false);
            TheoremConfig.saveConfig();
        }

        ImGui.sameLine();
        if (ImGui.button(I18n.get("config.wireframe_sync_from_shape"))) {
            TheoremConfig.setWireColor(TheoremConfig.getModellingColorR(), TheoremConfig.getModellingColorG(), TheoremConfig.getModellingColorB());
            TheoremConfig.setWireInactiveColor(TheoremConfig.getModellingInactiveR(), TheoremConfig.getModellingInactiveG(), TheoremConfig.getModellingInactiveB());
            TheoremConfig.setWireframeLineWidth(TheoremConfig.getModellingLineWidth());
            TheoremConfig.setWireframeCrossLines(TheoremConfig.isModellingCrossLines());
            TheoremConfig.setWireframeRainbow(TheoremConfig.isModellingRainbow());
            TheoremConfig.setWireframeRainbowPerEdge(TheoremConfig.isModellingRainbowPerEdge());
            TheoremConfig.setWireframeRainbowSpeed(TheoremConfig.getModellingRainbowSpeed());
            TheoremConfig.saveConfig();
        }

    }

    private static void renderShape() {
        boolean sw = TheoremConfig.isSimplifyWireframe();
        if (ImGui.checkbox(I18n.get("config.simplify_wireframe"), sw)) {
            TheoremConfig.setSimplifyWireframe(!sw);
            TheoremConfig.saveConfig();
        }

        boolean cl = TheoremConfig.isWireframeCrossLines();
        if (ImGui.checkbox(I18n.get("config.wireframe_cross"), cl)) {
            TheoremConfig.setWireframeCrossLines(!cl);
            TheoremConfig.saveConfig();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.wireframe_cross_hint"));

        ImGui.separator();

        float[] lw = {TheoremConfig.getWireframeLineWidth()};
        ImGui.sliderFloat(I18n.get("config.wireframe_line_width"), lw, 0.5f, 5.0f, "%.1f");
        if (lw[0] != TheoremConfig.getWireframeLineWidth()) { TheoremConfig.setWireframeLineWidth(lw[0]); TheoremConfig.saveConfig(); }

        int[] pl = {TheoremConfig.getImportPreviewEdgeLimit()};
        ImGui.sliderInt(I18n.get("config.import_preview_edge_limit"), pl, 10_000, 1_000_000);
        if (pl[0] != TheoremConfig.getImportPreviewEdgeLimit()) {
            TheoremConfig.setImportPreviewEdgeLimit(pl[0]);
            TheoremConfig.saveConfig();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("config.import_preview_edge_limit_hint"));

        if (!TheoremConfig.isWireframeRainbow()) {
            float[] ac = {TheoremConfig.getWireColorR(), TheoremConfig.getWireColorG(), TheoremConfig.getWireColorB()};
            if (ImGui.colorEdit3(I18n.get("config.wireframe_color_active"), ac)) {
                TheoremConfig.setWireColor(ac[0], ac[1], ac[2]); TheoremConfig.saveConfig();
            }

            float[] ic = {TheoremConfig.getWireInactiveR(), TheoremConfig.getWireInactiveG(), TheoremConfig.getWireInactiveB()};
            if (ImGui.colorEdit3(I18n.get("config.wireframe_color_inactive"), ic)) {
                TheoremConfig.setWireInactiveColor(ic[0], ic[1], ic[2]); TheoremConfig.saveConfig();
            }
        } else {
            float[] ac = ColorUtil.rainbowColor(TheoremConfig.getWireframeRainbowSpeed(), false);
            ImGui.colorEdit3(I18n.get("config.wireframe_color_active"), ac);

            float[] ic = ColorUtil.rainbowColor(TheoremConfig.getWireframeRainbowSpeed(), true);
            ImGui.colorEdit3(I18n.get("config.wireframe_color_inactive"), ic);
        }

        ImGui.separator();

        boolean rb = TheoremConfig.isWireframeRainbow();
        if (ImGui.checkbox(I18n.get("config.wireframe_rainbow"), rb)) {
            TheoremConfig.setWireframeRainbow(!rb);
            TheoremConfig.saveConfig();
        }

        ImGui.sameLine();
        float[] sp = {TheoremConfig.getWireframeRainbowSpeed()};
        ImGui.sliderFloat("##rainbowSpeed", sp, 0.1f, 5.0f, "%.1f");
        if (sp[0] != TheoremConfig.getWireframeRainbowSpeed()) { TheoremConfig.setWireframeRainbowSpeed(sp[0]); TheoremConfig.saveConfig(); }
        ImGui.sameLine();
        ImGuiSafe.text(I18n.get("config.wireframe_rainbow_speed"));

        if (TheoremConfig.isWireframeRainbow()) {
            boolean pe = TheoremConfig.isWireframeRainbowPerEdge();
            if (ImGui.checkbox(I18n.get("config.rainbow_per_edge"), pe)) {
                TheoremConfig.setWireframeRainbowPerEdge(!pe);
                TheoremConfig.saveConfig();
            }
        }

        if (ImGui.button(I18n.get("config.wireframe_reset_color"))) {
            TheoremConfig.setWireColor(0, 1.0f, 0);
            TheoremConfig.setWireInactiveColor(0, 0.5f, 0);
            TheoremConfig.setWireframeRainbow(false);
            TheoremConfig.saveConfig();
        }

        ImGui.sameLine();
        if (ImGui.button(I18n.get("config.wireframe_sync_from_modelling"))) {
            TheoremConfig.setModellingColor(TheoremConfig.getWireColorR(), TheoremConfig.getWireColorG(), TheoremConfig.getWireColorB());
            TheoremConfig.setModellingInactiveColor(TheoremConfig.getWireInactiveR(), TheoremConfig.getWireInactiveG(), TheoremConfig.getWireInactiveB());
            TheoremConfig.setModellingLineWidth(TheoremConfig.getWireframeLineWidth());
            TheoremConfig.setModellingCrossLines(TheoremConfig.isWireframeCrossLines());
            TheoremConfig.setModellingRainbow(TheoremConfig.isWireframeRainbow());
            TheoremConfig.setModellingRainbowPerEdge(TheoremConfig.isWireframeRainbowPerEdge());
            TheoremConfig.setModellingRainbowSpeed(TheoremConfig.getWireframeRainbowSpeed());
            TheoremConfig.saveConfig();
        }

    }

    private static void renderImport() {
        float[] sw = {TheoremConfig.getShapeWeight()};
        ImGui.sliderFloat(I18n.get("config.shape_weight_label"), sw, 0.0f, 1.0f, "%.2f");
        if (sw[0] != TheoremConfig.getShapeWeight()) {
            TheoremConfig.setShapeWeight(sw[0]);
            TheoremConfig.saveConfig();
        }
        ImGuiSafe.textDisabled(I18n.get("config.shape_weight_hint"));

        ImGui.separator();

        boolean fe = TheoremConfig.isPaletteExcludeFluid();
        if (ImGui.checkbox(I18n.get("config.palette_exclude_fluid"), fe)) {
            TheoremConfig.setPaletteExcludeFluid(!fe);
            TheoremConfig.saveConfig();
        }
        boolean ge = TheoremConfig.isPaletteExcludeGlass();
        if (ImGui.checkbox(I18n.get("config.palette_exclude_glass"), ge)) {
            TheoremConfig.setPaletteExcludeGlass(!ge);
            TheoremConfig.saveConfig();
        }
        boolean le = TheoremConfig.isPaletteExcludeLuminous();
        if (ImGui.checkbox(I18n.get("config.palette_exclude_luminous"), le)) {
            TheoremConfig.setPaletteExcludeLuminous(!le);
            TheoremConfig.saveConfig();
        }

    }

    private ConfigScreen() {}
}
