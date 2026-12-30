package com.morescript.tools.colorband;

import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptIDE;
import com.morescript.tools.mimic.FaceColorIndex;
import com.morescript.tools.nodegraph.ColorFunc;
import com.morescript.ui.ImGuiSafe;
import com.morescript.ui.MsWindowScope;
import com.morescript.ui.MsWindowState;
import com.morescript.ui.RampEditor;
import com.moulberry.axiom.clipboard.Clipboard;
import com.moulberry.axiom.render.regions.ChunkedBlockRegion;
import com.moulberry.axiom.utils.OkLabColourUtils;
import com.moulberry.axiom.world_modification.CompressedBlockEntity;

import imgui.moulberry92.ImDrawList;
import imgui.moulberry92.ImGui;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.state.BlockState;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 色带生成器：编辑一条渐变色带，按「主要观察面加权」逐格匹配 Minecraft 方块，输出到 Axiom 剪贴板。
 *
 * <h2>为什么不是直接用现有的 MimicColorEngine</h2>
 * 现有链路（{@code MimicColorCanvas.drawGradient} → {@code MimicColorEngine.match}）有两个不满足本功能的地方：
 * <ol>
 *   <li>取色<b>不区分面</b>：Axiom {@code BlockColourMap} 把 6 个面合并成一个色值，
 *       原木 / 石英柱 / 草方块这类方块匹配出的颜色与玩家实际看到的那一面不符；</li>
 *   <li>逐格独立取最近方块，<b>量化误差被丢弃</b>，长色带中间必然出现可见台阶。</li>
 * </ol>
 * 本窗口改用 {@link FaceColorIndex}（按 UP/DOWN/NORTH/SOUTH/EAST/WEST 分别建 OKLab 调色板），
 * 让用户指定「主要面」与权重，把"看到的颜色"与"匹配用的颜色"对齐。
 *
 * <h2>UI 复用</h2>
 * 色带条与色标编辑直接复用共享组件 {@link RampEditor}；求值复用
 * {@code ColorFunc.rampEvaluate}（Blender {@code colorband.cc} 移植）。排版参照
 * {@code Patina.renderRampSection()}。
 *
 * <h2>线程约束（硬性）</h2>
 * 本类的 {@link #render()} 只允许在 Axiom 第 2 个 ImGui 帧内被调用 ——
 * 由 {@code EditorUIRenderMixin} 统一发起，与其它顶层窗口平级。
 * <b>顶层窗口不得嵌套在别的窗口 begin/end 之内</b>（项目已踩过的坑：
 * 嵌套会层级翻转、整个界面闪烁且控件点不动）。
 */
public final class ColorBandWindow {

    /**
     * 功能开关。
     *
     * <p><b>当前为 {@code false}</b>：入口已隐去 —— 菜单项与窗口渲染都不再执行，
     * 因为生成效果暂未达到预期。
     *
     * <p>代码、参数与全部配置<b>原样保留</b>：把这里改回 {@code true}，
     * 菜单项与窗口立即恢复，不需要任何其它改动。
     */
    public static final boolean ENABLED = false;

    private static final MsWindowState STATE = new MsWindowState("colorband");

    /** 色标列表。注意：{@code rampEvaluate} 要求 pos 升序，否则会静默输出错色。 */
    private static final List<ColorFunc.RampStop> stops = new ArrayList<>(List.of(
        new ColorFunc.RampStop(0.0, 0.10, 0.12, 0.35, 1.0),
        new ColorFunc.RampStop(0.5, 0.85, 0.35, 0.75, 1.0),
        new ColorFunc.RampStop(1.0, 1.00, 0.93, 0.70, 1.0)));

    private static final RampEditor.State rampState = new RampEditor.State();

    private static int interp = ColorFunc.RAMP_INTERP_LINEAR;
    private static int colorMode = ColorFunc.RAMP_MODE_RGB;

    /** 色带格数（沿 X）。 */
    private static int length = 32;
    /** 主要观察面（决定用方块的哪一个面取色）。 */
    private static FaceColorIndex.Face primaryFace = FaceColorIndex.Face.UP;
    /** 主要面权重：1 = 只看主要面，0 = 六面平均。 */
    private static float faceWeight = 0.75f;
    /** 候选过滤。 */
    private static boolean excludeOres = true;
    private static boolean excludeGlazed = true;
    /**
     * 剔除透明方块（玻璃 / 冰 / 粘液块 / 树叶…）。
     *
     * <p>默认开启。染色玻璃的贴图是「纯色 + 半透明」，平均色极度饱和，会抢走大量目标色；
     * 但它在世界里是透明的，观感与目标色无关 —— 不剔除会让整条色带「颜色对不上」。
     */
    private static boolean excludeTransparent = true;

    /**
     * 明度映射：把整条色带的目标 L 压缩到候选池的密集区间。
     *
     * <p><b>为什么需要</b>：实测候选池 460 个完整立方体里 <b>79% 落在 L∈[0.40, 0.85]</b>，
     * 而 L&gt;0.93 只剩 9 个（全是蛙明灯类）。输入渐变一旦跑到那个稀疏尾部，
     * 最近邻就被迫选到怪异方块 —— 这就是「白块 / 黑块」的来源。
     * 人眼参考色带的实测 L 范围是 0.427~0.825（跨度 0.398）；
     * 压缩到 [0.42, 0.82] 后输出跨度 0.406，与之一致。
     */
    private static boolean lumaMap = true;

    /** 映射后的明度下/上限（0~1；内部按 Axiom 的 0~100 尺度使用）。 */
    private static float lumaLo = 0.42f;
    private static float lumaHi = 0.82f;

    /**
     * 色相偏移（hue shifting）开关与幅度 —— <b>本次调研最重要的修正</b>。
     *
     * <p>工具按定量插值得到的色带是"几何均匀"的：色相恒定、明度线性、彩度恒定。
     * 而人手调色板会做三件插值不做的事：<b>色相沿色带单调偏移</b>（暗端偏冷、亮端偏暖，
     * 约 ±20°）、彩度中段峰值、明度不触达纯黑纯白。缺了第一条，中间色就会"发灰发闷"。
     *
     * <p>这解释了为什么"换插值空间 / 换匹配器"收效有限 —— 问题不在匹配，
     * 而在<b>目标色带的轨迹形状</b>本身。
     *
     * <p>依据：Slynyrd 的像素画教程指出"只变明度与饱和度的直条色带会 lack interest"；
     * PalettePainter 已把 hue-shift / hue-spectrum / desaturate 做成显式参数；
     * 中文教程亦指出"工具按定量插值，中间色很容易发灰发闷"。
     */
    private static boolean hueShiftOn = true;

    /** 色相偏移幅度（度）：暗端 −此值，亮端 +此值。 */
    private static float hueShiftDeg = 20f;

    /**
     * 是否把 NBT 变体（旗帜图案等）并入候选池。
     *
     * <p>主池的颜色来自方块模型 quad 贴图，而旗帜图案的贴图不在方块模型里，
     * 必须由 {@link NbtVariantIndex} 单独合成。默认开启。
     */
    private static boolean nbtVariants = true;

    /**
     * 2×2 超采样：把每个原格拆成沿色带方向的 2 个子格，并在宽度方向铺 2 条。
     *
     * <p><b>为什么有效</b>：色带的色阶精细度受限于候选池的离散程度，一个方块只能给一个色。
     * 拆成 2×2 后，同一格有 4 个方块可共同表达那一小段渐变，<b>有效色阶直接翻倍</b>，
     * 而每个子格的目标仍取自该格覆盖的区间 —— 于是：
     * <ul>
     *   <li>子格中心（{@code i-0.25} 与 {@code i+0.25}）的<b>平均恰好等于原格中心</b>，
     *       所以整体颜色不失真；</li>
     *   <li>每个子格只偏离中心 1/4 格，<b>各自都贴着目标走</b>；</li>
     *   <li>同一格的 4 个方块目标彼此极近，<b>近距离看依然是统一的</b>。</li>
     * </ul>
     */
    private static boolean superSample = true;

    /** 沿色带方向的子格数（2 => 输出长度翻倍）。 */
    private static final int SUB = 2;

    /**
     * 是否对匹配结果做一维误差扩散（dithering）。
     *
     * <p>这是色彩量化流程里决定观感的一步。只做最近邻时每格独立取最优，
     * 相邻格容易撞到同一个方块 → 长平台 + 阶梯感；把上一格的余量加回目标后，
     * 相邻格会自然错开，台阶被打散成纹理。实测人手色带最长同色平台 3.0 格，
     * 纯最近邻是 6.2 格。
     *
     * <p>为什么一维就够：色带沿一条轴推进，误差只需推给下一格。
     */
    private static boolean dither = true;

    /**
     * 误差传递系数：1.0 = 全部推给下一格（完整一维误差扩散）。
     *
     * <p><b>不要用 0.75</b>：{@code 6/8 = 0.75} 正是 <b>Atkinson 抖动</b>的系数，
     * 而文献对它的副作用记载一致 —— "只扩散 3/4 的误差…<b>代价是在近白和近黑区域表现更差</b>"、
     * "连通的暗区或亮区可能被<b>洗白</b>"、"极亮和极暗区域可能出现 <b>blown out</b>"。
     * 色带的末端往往就在近白区，于是会冒出偏色格。
     *
     * <p>要做对比度应当<b>先调对比度、再做完整误差扩散</b>，而不是靠丢误差。
     * 另外注意：这条路径（{@code useDp == false}）才有误差累加器，
     * 走 DP 时不存在"末端堆积"——蓝噪声/DP 是<b>点过程</b>，结构上没有累加器。
     */
    private static float ditherStrength = 1.0f;

    /** 「生成三段式」的中段增强强度：0 = 纯中点，1 = 人手色带的实测平均水平。 */
    private static float highlightStrength = 1.0f;

    /** 上一次生成结果的预览缓存（目标色 / 实际方块色 / 方块名）。 */
    private static final List<PreviewCell> preview = new ArrayList<>();

    private ColorBandWindow() {}

    public static void open() {
        STATE.open();
    }

    public static void close() {
        STATE.close();
    }

    public static boolean isOpen() {
        return STATE.isOpen();
    }

    /** 每帧由 EditorUIRenderMixin 调用（渲染线程，Axiom 第 2 个 ImGui 帧内）。 */
    public static void render() {
        MsWindowScope.frame(STATE, I18n.get("colorband.title"), 560f, 460f, () -> {
            renderRampSection();
            ImGui.separator();
            renderParams();
            ImGui.separator();
            renderPreview();
            ImGui.separator();
            renderActions();
        });
    }

    // ==================== 色带编辑（排版参照 Patina.renderRampSection） ====================

    private static void renderRampSection() {
        float lineH = ImGui.getTextLineHeightWithSpacing();
        float sx = ImGui.getCursorScreenPosX();
        float cy = ImGui.getCursorScreenPosY();
        float cw = ImGui.getContentRegionAvailX();
        float barTop = cy + 8f;   // 选中色标的上三角伸出 6px，上方留白

        RampEditor.renderBar(stops, rampState, sx, barTop, cw, lineH,
            interp, colorMode, ColorBandWindow::onRampDirty, ColorBandWindow::onRampCommit);
        ImGui.setCursorScreenPos(sx, barTop + (lineH * 2f - 14f) + 9f + 6f);

        // 插值模式（复用节点编辑器已有的翻译键）
        ImGui.setNextItemWidth(150f);
        if (ImGui.beginCombo("##cbinterp", I18n.get(INTERP_KEYS[interp]))) {
            for (int i = 0; i < INTERP_KEYS.length; i++) {
                if (ImGui.selectable(I18n.get(INTERP_KEYS[i]), interp == i)) interp = i;
            }
            ImGui.endCombo();
        }
        ImGui.sameLine();
        ImGui.setNextItemWidth(120f);
        if (ImGui.beginCombo("##cbmode", I18n.get(MODE_KEYS[colorMode]))) {
            for (int i = 0; i < MODE_KEYS.length; i++) {
                if (ImGui.selectable(I18n.get(MODE_KEYS[i]), colorMode == i)) colorMode = i;
            }
            ImGui.endCombo();
        }

        float cy2 = ImGui.getCursorScreenPosY();
        RampEditor.renderColorEditor(stops, rampState, sx, cy2, cw, lineH,
            I18n.get("graph_editor.ramp_delete"), ColorBandWindow::onRampDirty, ColorBandWindow::onRampCommit);
        ImGui.setCursorScreenPos(sx, cy2 + lineH * 2f);
    }

    private static final String[] INTERP_KEYS = {
        "graph_editor.ramp_interp.linear", "graph_editor.ramp_interp.ease",
        "graph_editor.ramp_interp.constant", "graph_editor.ramp_interp.bspline",
        "graph_editor.ramp_interp.cardinal"
    };

    private static final String[] MODE_KEYS = {
        "graph_editor.combsep_mode.rgb", "graph_editor.combsep_mode.hsv",
        "graph_editor.combsep_mode.hsl"
    };

    /** 色带改动（拖动中每帧）：只清预览，避免每帧重算匹配。 */
    private static void onRampDirty() {
        preview.clear();
    }

    /** 色带提交（添加/松开/删除/改色）：同上。 */
    private static void onRampCommit() {
        preview.clear();
    }

    // ==================== 参数 ====================

    private static void renderParams() {
        // ---- 三段式：按人手色带的实测规律补出「中段高潮」 ----
        // 实测（4 条人手色带 × 每条 24 格）：中段彩度约为起止平均的 1.5~2.5 倍、峰值位于 0.39~0.62，
        // 明度比线性中点高 +0.08~0.11。只用两个端点做单调插值会把这些结构抹平
        // （逐格 ΔE：绿色城市 0.220、星空神殿 0.143、灰白建筑 0.046、金色教堂 0.045）。
        if (ImGui.button(I18n.get("colorband.make_three"))) {
            applyThreeStop();
        }
        ImGui.sameLine();
        float[] hb = {highlightStrength};
        ImGui.setNextItemWidth(150f);
        if (ImGui.sliderFloat(I18n.get("colorband.highlight"), hb, 0f, 2f, "%.2f")) {
            highlightStrength = hb[0];
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("colorband.highlight_hint"));

        int[] len = {length};
        ImGui.setNextItemWidth(120f);
        if (ImGui.sliderInt(I18n.get("colorband.length"), len, 2, 256)) {
            length = len[0];
            preview.clear();
        }

        // 主要面：决定用方块的哪一个面取色 —— 本功能的重点
        ImGui.sameLine();
        ImGui.setNextItemWidth(140f);
        if (ImGui.beginCombo("##cbface", I18n.get("colorband.face_" + primaryFace.name().toLowerCase()))) {
            for (FaceColorIndex.Face f : FaceColorIndex.Face.values()) {
                if (ImGui.selectable(I18n.get("colorband.face_" + f.name().toLowerCase()), primaryFace == f)) {
                    primaryFace = f;
                    preview.clear();
                }
            }
            ImGui.endCombo();
        }

        float[] w = {faceWeight};
        ImGui.setNextItemWidth(240f);
        if (ImGui.sliderFloat(I18n.get("colorband.face_weight"), w, 0f, 1f, "%.2f")) {
            faceWeight = w[0];
            preview.clear();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("colorband.face_weight_hint"));

        boolean ore = excludeOres;
        if (ImGui.checkbox(I18n.get("colorband.exclude_ores"), ore)) {
            excludeOres = !ore;
            preview.clear();
        }
        ImGui.sameLine();
        boolean glazed = excludeGlazed;
        if (ImGui.checkbox(I18n.get("colorband.exclude_glazed"), glazed)) {
            excludeGlazed = !glazed;
            preview.clear();
        }
        boolean trans = excludeTransparent;
        if (ImGui.checkbox(I18n.get("colorband.exclude_transparent"), trans)) {
            excludeTransparent = !trans;
            preview.clear();
        }
        ImGui.sameLine();
        ImGuiSafe.textDisabled(I18n.get("colorband.fullcube_note"));

        // 明度映射：把目标 L 压到候选池密集区间（默认开；关掉即为「忠实匹配」）
        boolean lm = lumaMap;
        if (ImGui.checkbox(I18n.get("colorband.luma_map"), lm)) {
            lumaMap = !lm;
            preview.clear();
        }
        if (lumaMap) {
            ImGui.sameLine();
            float[] lo = {lumaLo};
            ImGui.setNextItemWidth(110f);
            if (ImGui.sliderFloat(I18n.get("colorband.luma_lo"), lo, 0f, 0.6f, "%.2f")) {
                lumaLo = lo[0];
                preview.clear();
            }
            ImGui.sameLine();
            float[] hi = {lumaHi};
            ImGui.setNextItemWidth(110f);
            if (ImGui.sliderFloat(I18n.get("colorband.luma_hi"), hi, 0.6f, 1f, "%.2f")) {
                lumaHi = hi[0];
                preview.clear();
            }
            if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("colorband.luma_hint"));
        }

        // NBT 变体（旗帜图案等）并入候选池
        boolean nb = nbtVariants;
        if (ImGui.checkbox(I18n.get("colorband.nbt_variants"), nb)) {
            nbtVariants = !nb;
            if (nbtVariants && !NbtVariantIndex.isBuilt()) {
                // 构建要 1~3 秒，放后台线程；未构建完时 all() 返回空表，不阻塞 UI
                Thread t = new Thread(NbtVariantIndex::ensureBuilt, "MoreScript-NbtVariantIndex");
                t.setDaemon(true);
                t.start();
            }
            preview.clear();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("colorband.nbt_hint"));

        // 2×2 超采样：每个原格拆成沿色带方向的 2 个子格 × 宽度方向 2 条
        boolean ss = superSample;
        if (ImGui.checkbox(I18n.get("colorband.supersample"), ss)) {
            superSample = !ss;
            preview.clear();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("colorband.supersample_hint"));
        ImGui.sameLine();

        // 色相偏移（hue shifting）：暗端偏冷、亮端偏暖
        boolean hs = hueShiftOn;
        if (ImGui.checkbox(I18n.get("colorband.hue_shift"), hs)) {
            hueShiftOn = !hs;
            preview.clear();
        }
        if (hueShiftOn) {
            ImGui.sameLine();
            float[] hd = {hueShiftDeg};
            ImGui.setNextItemWidth(110f);
            if (ImGui.sliderFloat(I18n.get("colorband.hue_shift_deg"), hd, 0f, 60f, "%.0f")) {
                hueShiftDeg = hd[0];
                preview.clear();
            }
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("colorband.hue_shift_hint"));
        ImGui.sameLine();

        // 全局优化（Viterbi DP）—— 新路径
        boolean ud = useDp;
        if (ImGui.checkbox(I18n.get("colorband.use_dp"), ud)) {
            useDp = !ud;
            preview.clear();
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("colorband.use_dp_hint"));
        ImGui.sameLine();

        // 误差扩散（仅在关闭 DP 时生效，保留用于对照）
        boolean dt = dither;
        if (ImGui.checkbox(I18n.get("colorband.dither"), dt)) {
            dither = !dt;
            preview.clear();
        }
        if (dither) {
            ImGui.sameLine();
            float[] ds = {ditherStrength};
            ImGui.setNextItemWidth(110f);
            if (ImGui.sliderFloat(I18n.get("colorband.dither_strength"), ds, 0f, 1f, "%.2f")) {
                ditherStrength = ds[0];
                preview.clear();
            }
        }
        if (ImGui.isItemHovered()) ImGuiSafe.setTooltip(I18n.get("colorband.dither_hint"));
    }

    /**
     * 生成三段式：在起止色之间插入一个「中段高潮」，并保证色标升序。
     *
     * <p>为什么需要它：人手取色的参考色带是「起 → 高潮 → 收」的三段式结构，
     * 而「两个端点 + 单调插值」无法表达这种中段凸起 —— 实测逐格 ΔE 达 0.045~0.220。
     * 本方法按实测规律把中段补回来。
     *
     * <p>注意 {@code rampEvaluate} 硬性要求色标按 pos 升序（乱序会静默输出错色），
     * 因此重建后必须 {@link RampEditor#sortStops}。
     */
    private static void applyThreeStop() {
        if (stops.isEmpty()) return;
        ColorFunc.RampStop first = stops.get(0);
        ColorFunc.RampStop last = stops.get(stops.size() - 1);
        double[] mid = makeHighlight(
            new double[]{first.r, first.g, first.b},
            new double[]{last.r, last.g, last.b},
            highlightStrength);

        stops.clear();
        stops.add(new ColorFunc.RampStop(0.0, first.r, first.g, first.b, first.a));
        stops.add(new ColorFunc.RampStop(0.5, mid[0], mid[1], mid[2], 1.0));
        stops.add(new ColorFunc.RampStop(1.0, last.r, last.g, last.b, last.a));
        RampEditor.sortStops(stops);
        rampState.sel = 1;
        preview.clear();
        MoreScriptIDE.addOutput(I18n.get("colorband.three_done"));
    }

    /**
     * 中段高潮色：在 OKLCh 空间取起止中点，再按强度增强彩度与明度。
     *
     * @param strength 0 = 纯中点；1 = 人手实测平均水平（彩度 ×1.9、明度 +0.08）
     */
    private static double[] makeHighlight(double[] c1, double[] c2, double strength) {
        double[] l1 = rgbToLab(c1), l2 = rgbToLab(c2);
        double L1 = l1[0], C1 = Math.hypot(l1[1], l1[2]), h1 = Math.atan2(l1[2], l1[1]);
        double L2 = l2[0], C2 = Math.hypot(l2[1], l2[2]), h2 = Math.atan2(l2[2], l2[1]);
        // 色相走最短路径
        double dh = h2 - h1;
        while (dh > Math.PI) dh -= Math.PI * 2;
        while (dh < -Math.PI) dh += Math.PI * 2;

        // 尺度注意：Axiom 的 OkLabColourUtils 把 L 缩放到 0~100、a/b 缩放到 ±127.5
        // （OkLabColourUtils.rgb2lab: lab[0] *= 100、lab[1..2] *= 127.5）。
        // 因此明度增量必须按 0~100 写：+8.0 才对应标准 OKLab(0~1) 尺度的 +0.08，
        // 即实测人手色带「中段明度比线性中点高 0.08~0.11」。彩度是比例运算，不受尺度影响。
        double L = (L1 + L2) * 0.5 + 8.0 * strength;
        double C = (C1 + C2) * 0.5 * (1.0 + 0.9 * strength);
        double h = h1 + dh * 0.5;

        // L 的有效区间是 0~100 —— 不能用 clamp01（那会把任何 L>1 都压成 1，明度增强直接失效）
        double Lc = Math.max(0.0, Math.min(100.0, L));
        int rgb = OkLabColourUtils.lab2rgb(Lc, C * Math.cos(h), C * Math.sin(h));
        return new double[]{
            ((rgb >> 16) & 0xFF) / 255.0,
            ((rgb >> 8) & 0xFF) / 255.0,
            (rgb & 0xFF) / 255.0,
            1.0};
    }

    /** sRGB(0..1) → OKLab。 */
    private static double[] rgbToLab(double[] c) {
        double[] lab = new double[4];
        OkLabColourUtils.rgb2lab(
            (float) (clamp01(c[0]) * 255.0),
            (float) (clamp01(c[1]) * 255.0),
            (float) (clamp01(c[2]) * 255.0), lab);
        return lab;
    }

    private static int flags() {
        int f = 0;
        if (excludeOres) f |= FaceColorIndex.FLAG_EXCLUDE_ORES;
        if (excludeGlazed) f |= FaceColorIndex.FLAG_EXCLUDE_GLAZED;
        if (excludeTransparent) f |= FaceColorIndex.FLAG_EXCLUDE_TRANSPARENT;
        return f;
    }

    // ==================== 预览（目标色 vs 实际方块色） ====================

    /** 一格预览：目标色、匹配到的方块实际色、方块名。 */
    private record PreviewCell(double[] target, double[] actual, String name) {}

    private static void renderPreview() {
        ImGuiSafe.text(I18n.get("colorband.preview"));
        float lineH = ImGui.getTextLineHeightWithSpacing();
        float sx = ImGui.getCursorScreenPosX();
        float cy = ImGui.getCursorScreenPosY();
        float cw = ImGui.getContentRegionAvailX();
        float rowH = lineH;

        ImDrawList dl = ImGui.getWindowDrawList();
        if (preview.isEmpty()) {
            // 未生成时用色带自身做一行预览
            int segs = Math.max(32, (int) cw);
            for (int i = 0; i <= segs; i++) {
                double t = (double) i / segs;
                double[] c = ColorFunc.rampEvaluate(stops, t, interp, colorMode);
                dl.addRectFilled(sx + (float) (i - 1) * cw / segs, cy,
                    sx + (float) i * cw / segs + 1, cy + rowH, RampEditor.argbOf(c));
            }
            ImGui.setCursorScreenPos(sx, cy + rowH + 4f);
            ImGuiSafe.textDisabled(I18n.get("colorband.preview_hint"));
            return;
        }

        // 上排：目标色（连续渐变）；下排：实际匹配到的方块色 —— 两排的差异就是量化误差
        int n = preview.size();
        float cellW = cw / Math.max(1, n);
        for (int i = 0; i < n; i++) {
            PreviewCell cell = preview.get(i);
            float x0 = sx + i * cellW;
            float x1 = sx + (i + 1) * cellW + 1f;
            dl.addRectFilled(x0, cy, x1, cy + rowH, RampEditor.argbOf(cell.target()));
            dl.addRectFilled(x0, cy + rowH, x1, cy + rowH * 2f, RampEditor.argbOf(cell.actual()));
        }
        // 悬停显示该格方块名
        float mx = ImGui.getMousePosX(), my = ImGui.getMousePosY();
        if (mx >= sx && mx <= sx + cw && my >= cy && my <= cy + rowH * 2f) {
            int idx = Math.min(n - 1, Math.max(0, (int) ((mx - sx) / Math.max(1e-6f, cellW))));
            ImGuiSafe.setTooltip(preview.get(idx).name());
        }
        ImGui.setCursorScreenPos(sx, cy + rowH * 2f + 4f);
        ImGuiSafe.textDisabled(I18n.get("colorband.preview_legend"));
    }

    // ==================== 生成 + 输出 ====================

    /** 色带每格的目标：中心色（预览用）+ 沿色带方向的采样（匹配用）。 */
    private record CellTarget(double[] rgb, double[][] samples) {}

    /**
     * 计算全部格子的目标（含明度映射）。generate() 与 copyToClipboard() 共用，
     * 保证「预览看到的」与「粘到剪贴板的」必然一致。
     *
     * <p>每格除中心色外，还给出沿色带方向的 {@link FaceColorIndex#GRID} 个采样 ——
     * 代表该格覆盖的渐变区间 {@code [i-0.5, i+0.5]} 格。这样匹配时方块的 4×4 小块
     * 能分别对上渐变的不同位置，而不是全部对同一个色；后者会让纯色块系统性占优，
     * 与「渐变陡处该用图案块」的观察正好相反。
     *
     * <p>注意 Axiom 的 {@code OkLabColourUtils} 把 L 缩放到 <b>0~100</b>，
     * 所以映射结果按 100 为尺度写入。
     */
    private static CellTarget[] computeTargets() {
        int n = Math.max(2, length);
        int sub = superSample ? SUB : 1;
        int total = n * sub;
        int s = FaceColorIndex.GRID;

        // 1) 每个子格的中心色，并求 L 的极值（明度映射用）
        double[][] labs = new double[total][];
        double[] ts = new double[total];
        double lMin = Double.MAX_VALUE, lMax = -Double.MAX_VALUE;
        for (int j = 0; j < total; j++) {
            int idx = j / sub, dx = j % sub;
            // 原格 idx 覆盖 [idx-0.5, idx+0.5]；子格 dx 覆盖其中 1/sub 段。
            // sub=1 时退化成 idx/(n-1)，与不超采样完全一致。
            double t = (idx - 0.5 + (dx + 0.5) / (double) sub) / (n - 1);
            t = Math.max(0.0, Math.min(1.0, t));
            ts[j] = t;
            labs[j] = labAt(t);
            applyHueShift(labs[j], t);          // 暗端偏冷、亮端偏暖
            lMin = Math.min(lMin, labs[j][0]);
            lMax = Math.max(lMax, labs[j][0]);
        }
        double srcSpan = Math.max(1e-6, lMax - lMin);
        double dstLo = Math.min(lumaLo, lumaHi) * 100.0;
        double dstHi = Math.max(lumaLo, lumaHi) * 100.0;

        // 2) 每个子格：中心 + 其覆盖区间上的 s 个采样
        CellTarget[] out = new CellTarget[total];
        double half = 0.5 / (n - 1) / sub;
        for (int j = 0; j < total; j++) {
            double t0 = ts[j];
            double[][] samples = new double[s][3];
            for (int k = 0; k < s; k++) {
                double tt = t0 + ((k + 0.5) / s - 0.5) * 2.0 * half;
                tt = Math.max(0.0, Math.min(1.0, tt));
                double[] lab = labAt(tt);
                applyHueShift(lab, tt);
                samples[k][0] = lumaMap ? dstLo + (lab[0] - lMin) / srcSpan * (dstHi - dstLo) : lab[0];
                samples[k][1] = lab[1];
                samples[k][2] = lab[2];
            }
            double[] c = labs[j];
            double cv = lumaMap ? dstLo + (c[0] - lMin) / srcSpan * (dstHi - dstLo) : c[0];
            out[j] = new CellTarget(labToRgb01(new double[]{cv, c[1], c[2], 1.0}), samples);
        }
        return out;
    }

    /** 色带在 t 处的 OKLab（4 元素：L,a,b,alpha）。 */
    private static double[] labAt(double t) {
        double[] rgba = ColorFunc.rampEvaluate(stops, t, interp, colorMode);
        double[] lab = new double[4];
        OkLabColourUtils.rgb2lab(
            (float) (clamp01(rgba[0]) * 255f),
            (float) (clamp01(rgba[1]) * 255f),
            (float) (clamp01(rgba[2]) * 255f), lab);
        return lab;
    }

    /**
     * 沿色带施加色相偏移：暗端 −Δh、亮端 +Δh（线性），近中性色不动。
     *
     * <p>这是"人手调色板"与"工具定量插值"之间最容易被忽略的差别。不施加它，
     * 色带的色相是一条直线，中间段看起来就"闷"；施加后色相沿色带缓缓转动，
     * 暗部偏冷、亮部偏暖，这正是人眼觉得"舒服"的原因。
     *
     * @param lab 就地修改的 OKLab（L 0~100、a/b ±127.5）
     * @param t   归一化位置 0~1
     */
    private static void applyHueShift(double[] lab, double t) {
        if (!hueShiftOn || hueShiftDeg == 0f) return;
        double a = lab[1], b = lab[2];
        double c = Math.hypot(a, b);
        if (c < 0.5) return;                       // 近中性色没有有意义的色相
        double h = Math.atan2(b, a);
        double dh = Math.toRadians(hueShiftDeg) * (2.0 * t - 1.0);
        lab[1] = c * Math.cos(h + dh);
        lab[2] = c * Math.sin(h + dh);
    }

    /** 匹配结果：可能是普通方块，也可能是 NBT 变体。 */
    private record Match(BlockState state, CompoundTag nbt, String label,
                         double l, double a, double b) {}

    // ==================== 全局优化参数 ====================

    /** 每格保留的候选数（即 DP 的状态数）。 */
    private static final int TOP_K = 12;

    /** 是否用 Viterbi DP 做全局优化；关掉则退回「逐格贪婪 + 误差扩散」以便对照。 */
    private static boolean useDp = true;

    /** 近并列容差：平方距离在 min 的这个倍数以内都算"颜色分不出"，可自由换纹理。 */
    private static final double BLUE_DELTA = 0.25;

    /**
     * 误差驱动门控的两个拐点（ΔE00 单位）—— <b>本次最关键的一个修正</b>。
     *
     * <p>来自 BMBrick 的 LEGO 量化流水线（25 个版本迭代、13 图固定测试集）中
     * 「原则 4.7：Error-driven dithering beats edge-based」：
     * 早期用"局部颜色扩散（边缘信号）"判断哪里该抖动，<b>误触发太多</b>；
     * 改用<b>逐格量化距离</b>作为触发 —— 调色板差得远才抖，差得近就不动它。
     *
     * <p>它的实测参数：平坦区强度 ~8%（基本关闭，保持干净色块），
     * 梯度区最高 100%（全力打散 banding）。
     *
     * <p>映射到我们这里：{@code ΔE00 ≤ DITHER_KNEE} 时只用最优候选（不换纹理），
     * 超过 {@code DITHER_FULL} 才允许在近并列池里自由换。固定强度会让平坦区也长出杂纹。
     */
    private static final double DITHER_KNEE = 2.0;
    private static final double DITHER_FULL = 6.0;

    /** 成对平滑项权重（Huber 截断后）。 */
    private static final double DP_LAMBDA_SMOOTH = 0.35;

    /** 序参数（明度单调性）权重：专杀"明度离群块"。 */
    private static final double DP_LAMBDA_ORDER = 0.80;

    /**
     * 反重复惩罚：相邻两格选中<b>同一个方块</b>时的代价。
     *
     * <p>这一项直接对应本任务的性质。Nucleation 把它要的色阶查询叫
     * <b>{@code ramp_ids}</b> —— "Exactly n distinct IDs <b>in monotonic order</b>，
     * a material chart where <b>each step must be different</b>"；
     * 与之相对的 {@code gradient_ids} 才允许重复。
     *
     * <p>症状对照：允许重复时会"相邻多格选中同一/近似方块"→ 观感偏平淡；
     * 而没有单调约束时会出现"偶尔冒出颜色完全不对的格子"→ 离群点。
     *
     * <p>注：这个常量此前被误写成 {@code DP_LAMBDA_REP * 0.0}，等于从未生效。
     */
    private static final double DP_LAMBDA_REP = 0.80;

    /** Huber 截断阈值（ΔE00 单位）：小差异免费，只罚大跳变。 */
    private static final double DP_TAU = 3.0;

    /**
     * 偏离「蓝噪声指定纹理位」的软惩罚。
     *
     * <p>这一项是让「每格花纹不同」落地的机制 —— 蓝噪声掩模为每格指定一个应选的
     * 纹理档位，选别的档位要付代价。量级取 2.0：单格代价 {@code d²} 通常在 1~100，
     * 所以它足以影响近并列候选之间的取舍，又不会盖过颜色本身。
     *
     * <p>注：这个惩罚此前从未生效（{@code unary} 里既没加它，也没用 {@code texPick}）。
     */
    private static final double DP_TEX_PENALTY = 2.0;

    // ==================== 候选与感知色差 ====================

    /** 统一候选：普通方块或 NBT 变体（上层不区分来源）。 */
    private record Cand(BlockState state, CompoundTag nbt, String label,
                        double l, double a, double b, byte[] cells, double tex) {}

    /** 收集全部候选（主池快照 + NBT 变体池）。 */
    private static List<Cand> collectCandidates(int fl) {
        List<Cand> out = new ArrayList<>();
        for (FaceColorIndex.Candidate c : FaceColorIndex.snapshot(primaryFace, fl)) {
            out.add(new Cand(c.state(), null, blockName(c.state()),
                c.l(), c.a(), c.b(), c.cells(), c.tex()));
        }
        if (nbtVariants) {
            for (NbtVariantIndex.Variant v : NbtVariantIndex.all()) {
                out.add(new Cand(v.state(), v.nbt(), v.label(),
                    v.l(), v.a(), v.b(), v.cells(),
                    FaceColorIndex.textureScalar(v.patternSd())));
            }
        }
        return out;
    }

    /** 彩度门控色相增益的峰值与宽度（由 CIEDE2000 反推拟合，仅 2 个参数）。 */
    private static final double HUE_GAIN_MAX = 3.0;
    private static final double HUE_GAIN_W = 0.060;

    /** 彩度平面相对明度的权重（W3C CSS Color 4 §20.4 ΔEOK2 取 2）。 */
    private static final double DE_KC = 2.0;

    /**
     * ΔE_OKR：OKLab 上按 W3C CSS Color 4 §20.4 / §20.5 修正的感知色差。
     *
     * <p><b>为什么不用朴素 OKLab 欧氏</b>：以 CIEDE2000 为真值测「等痛苦边界」，
     * 朴素欧氏在 {@code C=0.02} 处对色相的<b>捕捉率只有 16.2%</b>（欠权约 6.2 倍），
     * 而 {@code C=0.20} 处已到 74.6%。即<b>色相被系统性欠权，且欠权程度是彩度的函数</b>。
     * 这一个缺陷同时解释两个现象：低彩度的「暖白 → 浅黄绿」跑偏，
     * 以及高彩度的紫色被深蓝挤掉（实测 ΔE_OK 之比 1.009，而 ΔE00 之比 1.672）。
     *
     * <p>W3C 自己也承认这一点：§20.4 原文 "ΔEOK under-estimates differences in
     * <b>colorfulness</b>, compared to differences in <b>lightness</b>"，
     * 于是规定把 a、b 各乘 2；§20.5 再加一个明度 toe。
     *
     * <p><b>必须用极坐标形式</b>：恒等式 {@code Δa²+Δb² = ΔC²+ΔH²} 意味着
     * 写成 {@code ΔL²+Δa²+Δb²+(k·ΔH)²} 会把色相<b>双计</b>。
     *
     * <p>输入沿用 Axiom 的尺度（L 0~100、a/b ±127.5）；toe 需要 0~1 的 L，故内部先除 100。
     */
    private static double deOkR(double l1, double a1, double b1,
                                double l2, double a2, double b2) {
        double c1 = Math.hypot(a1, b1);
        double c2 = Math.hypot(a2, b2);
        double cBar = (c1 + c2) * 0.5;

        // 色相差（度，取最短弧）
        double dh = Math.abs(Math.toDegrees(Math.atan2(b2, a2) - Math.atan2(b1, a1))) % 360.0;
        if (dh > 180.0) dh = 360.0 - dh;

        double dl = toe(l2 / 100.0) - toe(l1 / 100.0);
        double dc = c2 - c1;
        double dH = 2.0 * Math.sqrt(Math.max(0.0, c1 * c2)) * Math.sin(Math.toRadians(dh) * 0.5);

        // 色相增益随彩度衰减：低彩度时放大（否则色相被明度项淹没），高彩度时收敛回 k_C
        double g = 1.0 + (HUE_GAIN_MAX - 1.0) * Math.exp(-(cBar / HUE_GAIN_W) * (cBar / HUE_GAIN_W));
        double kh = DE_KC * g;

        double x = dl, y = DE_KC * dc, z = kh * dH;
        return Math.sqrt(x * x + y * y + z * z);
    }

    /**
     * CSS Color 4 §20.5 的明度 toe（把 OKLab 的 L 压成感知更均匀的尺度）。
     * 按规范参考实现逐行照抄；输入为 0~1 的 OKLab L。
     */
    private static double toe(double x) {
        final double k1 = 0.206, k2 = 0.03;
        final double k3 = (1.0 + k1) / (1.0 + k2);
        double t = k3 * x - k1;
        return 0.5 * (t + Math.sqrt(t * t + 4.0 * k2 * k3 * x));
    }

    /**
     * 匹配整条色带。
     *
     * <p>{@code useDp} 打开时走「OKLab 粗筛 top-K → 蓝噪声纹理分布 → Viterbi DP 全局最优」；
     * 关闭则退回「逐格贪婪 + 一维误差扩散」，用于对照。
     *
     * <p><b>为什么要全局优化</b>：贪婪没有成对项，无法阻止"孤块"（明度离群的方块）；
     * 而本问题是<b>一维序列</b>，DP 就能精确求全局最优，代价仅 N×K²（24×144 ≈ 3.5K 次转移）。
     * 依据：Pang et al. "Structure-aware halftoning" (ACM TOG 27(3), 2008) 把 structure metric
     * 与 tone metric 并置于同一目标函数，用户实验中一致最优；Liu/Veksler/Juan
     * "Generating Classic Mosaics with Graph Cuts" (CGF 2010) 用全局目标函数取代启发式。
     */
    private static Match[] matchBand(CellTarget[] targets, int fl, int phase) {
        if (!useDp) return matchBandGreedy(targets, fl);

        int n = targets.length;
        List<Cand> cands = collectCandidates(fl);
        if (cands.isEmpty()) return new Match[n];
        int k = Math.min(TOP_K, cands.size());

        // 1) 每格 OKLab 粗筛 top-K
        int[][] top = new int[n][];
        double[][] topE = new double[n][];
        double[][] centers = new double[n][];
        for (int i = 0; i < n; i++) {
            centers[i] = targetCenter(targets[i].samples());
            top[i] = new int[k];
            topE[i] = new double[k];
            selectTopK(cands, centers[i][0], centers[i][1], centers[i][2], top[i], topE[i]);
        }

        // 2) 每格在近并列池里按蓝噪声掩模挑一个"纹理位"
        int[] texPick = new int[n];
        for (int i = 0; i < n; i++) {
            // phase 让不同"宽度条"在同一目标上选出不同的纹理位，避免两条完全一样
            texPick[i] = pickByBlueNoise(cands, top[i], topE[i], i + phase);
        }

        // 3) Viterbi DP
        return viterbi(cands, centers, top, texPick);
    }

    /** 取样中心（各采样的平均）。 */
    private static double[] targetCenter(double[][] samples) {
        double l = 0, a = 0, b = 0;
        for (double[] s : samples) {
            l += s[0];
            a += s[1];
            b += s[2];
        }
        int n = Math.max(1, samples.length);
        return new double[]{l / n, a / n, b / n};
    }

    /** 按 OKLab 欧氏距离选出 top-K（插入式部分选择，避免整体排序）。 */
    private static void selectTopK(List<Cand> cands, double l, double a, double b,
                                   int[] outIdx, double[] outD) {
        int k = outIdx.length;
        java.util.Arrays.fill(outD, Double.MAX_VALUE);
        for (int ci = 0; ci < cands.size(); ci++) {
            Cand c = cands.get(ci);
            double dl = c.l() - l, da = c.a() - a, db = c.b() - b;
            double d2 = dl * dl + da * da + db * db;
            int worst = 0;
            for (int j = 1; j < k; j++) {
                if (outD[j] > outD[worst]) worst = j;
            }
            if (d2 < outD[worst]) {
                outD[worst] = d2;
                outIdx[worst] = ci;
            }
        }
    }

    /**
     * 蓝噪声纹理分布：在「平方距离 ≤ min×(1+DELTA)」的近并列池里按纹理标量升序排列，
     * 用一维低差异序列挑一个 —— 颜色仍然合格，变的只是纹理。
     *
     * <p><b>为什么不是用抖动补色阶</b>：MC 默认 FOV 70°，一个方块在 4 格远处张角约 14.25°，
     * 2 格周期图案的基频约 0.035 cycles/degree，比人眼 CSF 峰值低一个多数量级 ——
     * 眼睛会直接看清图案，不会把它平均成一种颜色。
     * 所以在方块尺度上抖动的作用是<b>分布花纹</b>，而"每格花纹不同"正是人眼选色的观感来源。
     *
     * <p>用低差异序列（黄金比例 / Kronecker）而非白噪声：它具备蓝噪声"分布均匀、低频弱"
     * 的性质，而一维实现只有一行。
     */
    private static int pickByBlueNoise(List<Cand> cands, int[] idx, double[] d2, int cell) {
        int k = idx.length;
        double min = Double.MAX_VALUE;
        int bestJ = 0;
        for (int j = 0; j < k; j++) {
            if (d2[j] < min) {
                min = d2[j];
                bestJ = j;
            }
        }

        // ── 误差驱动门控（BMBrick 原则 4.7）──
        // 量化误差小 = 平坦区/调色板覆盖好 → 直接用最优候选，不长杂纹；
        // 误差大 = 渐变陡峭/调色板覆盖差 → 才允许在近并列池里按蓝噪声换纹理。
        double minE = Math.sqrt(min);                       // ΔE 近似（平方距离开根）
        double gate = (minE - DITHER_KNEE) / Math.max(1e-6, DITHER_FULL - DITHER_KNEE);
        gate = Math.max(0.0, Math.min(1.0, gate));
        if (gate <= 0.02) return idx[bestJ];

        double limit = min * (1.0 + BLUE_DELTA * gate);

        int count = 0;
        for (int j = 0; j < k; j++) {
            if (d2[j] <= limit) count++;
        }
        if (count <= 1) return idx[bestJ];

        Integer[] pool = new Integer[count];
        int w = 0;
        for (int j = 0; j < k; j++) {
            if (d2[j] <= limit) pool[w++] = idx[j];
        }
        java.util.Arrays.sort(pool, (p, q) -> Double.compare(cands.get(p).tex(), cands.get(q).tex()));
        double m = lowDiscrepancy(cell);
        return pool[Math.min(count - 1, (int) (m * count))];
    }

    /** 一维低差异序列（黄金比例 / Kronecker），落在 [0,1)。 */
    private static double lowDiscrepancy(int i) {
        double v = i * 0.6180339887498949;
        return v - Math.floor(v);
    }

    /**
     * Viterbi：单格代价（ΔE00² + 纹理软惩罚）+ 成对项（Huber 平滑 + 序参数）。
     *
     * <p>三个设计点都是关键：
     * <ul>
     *   <li><b>平滑项必须 Huber 截断</b> {@code min(d, TAU)}：让相邻格的小差异（纹理分布的自然
     *       结果）免费，只罚大跳变。不截断的话平滑项会和纹理分布打架，把结果拉回平色块。</li>
     *   <li><b>序参数项</b> {@code max(0, u_prev − u)}，{@code u} 取明度：专门杀掉"明度离群块"，
     *       也就是色带里突兀冒出的、颜色完全不对的格子。</li>
     *   <li>单格用 ΔE00²、成对用 ΔE00 —— 让颜色在单格代价里占主导，空间项只做约束。</li>
     * </ul>
     */
    private static Match[] viterbi(List<Cand> cands, double[][] centers, int[][] top, int[] texPick) {
        int n = centers.length;
        int k = top[0].length;
        double[][] dp = new double[n][k];
        int[][] back = new int[n][k];

        for (int j = 0; j < k; j++) {
            dp[0][j] = unary(cands, centers[0], top[0][j], texPick[0]);
        }
        for (int i = 1; i < n; i++) {
            for (int j = 0; j < k; j++) {
                double best = Double.MAX_VALUE;
                int arg = 0;
                for (int p = 0; p < k; p++) {
                    double v = dp[i - 1][p] + pairwise(cands, top[i - 1][p], top[i][j]);
                    if (v < best) {
                        best = v;
                        arg = p;
                    }
                }
                dp[i][j] = best + unary(cands, centers[i], top[i][j], texPick[i]);
                back[i][j] = arg;
            }
        }

        int last = 0;
        for (int j = 1; j < k; j++) {
            if (dp[n - 1][j] < dp[n - 1][last]) last = j;
        }
        int[] path = new int[n];
        path[n - 1] = last;
        for (int i = n - 1; i > 0; i--) {
            path[i - 1] = back[i][path[i]];
        }

        int[] sel = new int[n];
        for (int i = 0; i < n; i++) {
            sel[i] = top[i][path[i]];
        }
        despeckle(cands, sel, centers);

        Match[] out = new Match[n];
        for (int i = 0; i < n; i++) {
            Cand c = cands.get(sel[i]);
            out[i] = new Match(c.state(), c.nbt(), c.label(), c.l(), c.a(), c.b());
        }
        return out;
    }

    /** 孤立格判定阈值（ΔE00）：与左右相邻格都超过它才算"孤立"。 */
    private static final double DESPECKLE_THRESH = 4.0;

    /**
     * 孤立格清理（confetti cleanup）—— 十字绣 / 拼豆领域的成熟做法。
     *
     * <p>该领域用 Fragmentation 指标量化它：{@code F = 100·e^(−孤立率×0.15)}
     * （孤立率 5% → F≈47）。经验阈值：<b>&lt;2% 优秀、&lt;5% 好、&gt;10% 明显伤害</b>
     * （两个独立产品收敛到同一组数）。判定用 8 邻域；替换色取邻域最常见色
     * （平局取最大连通域）；**清理后再对自身结果跑一遍**。
     *
     * <p>色带是一维的，所以"孤立"定义为：与左右相邻格的颜色都明显不同。
     * 替换为更接近该格目标的那一侧。跑两趟（照该领域做法）。
     */
    private static void despeckle(List<Cand> cands, int[] sel, double[][] centers) {
        int n = sel.length;
        if (n < 3) return;
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 1; i < n - 1; i++) {
                Cand a = cands.get(sel[i - 1]);
                Cand c = cands.get(sel[i]);
                Cand b = cands.get(sel[i + 1]);
                double da = deOkR(c.l(), c.a(), c.b(), a.l(), a.a(), a.b());
                double db = deOkR(c.l(), c.a(), c.b(), b.l(), b.a(), b.b());
                if (da <= DESPECKLE_THRESH || db <= DESPECKLE_THRESH) continue;

                // 孤立：换成更接近本格目标的那一侧
                double[] t = centers[i];
                double ea = deOkR(t[0], t[1], t[2], a.l(), a.a(), a.b());
                double eb = deOkR(t[0], t[1], t[2], b.l(), b.a(), b.b());
                sel[i] = (ea <= eb) ? sel[i - 1] : sel[i + 1];
            }
        }
    }

    /** 单格代价：ΔE_OKR² + 偏离「蓝噪声指定纹理位」的软惩罚。 */
    private static double unary(List<Cand> cands, double[] center, int ci, int texPick) {
        Cand c = cands.get(ci);
        double d = deOkR(center[0], center[1], center[2], c.l(), c.a(), c.b());
        double cost = d * d;
        // 蓝噪声纹理分布：选中的候选若不是掩模指定的那一个，付一点代价。
        // 必须真的加进来 —— 否则整条蓝噪声通路等于没接（此前即如此）。
        if (DP_TEX_PENALTY > 0.0 && ci != texPick) {
            cost += DP_TEX_PENALTY;
        }
        return cost;
    }

    /**
     * 成对代价：Huber 截断平滑 + 明度单调性 + 反重复（同一方块不得连排）。
     *
     * <p>三项各对应一个已知症状：
     * <ul>
     *   <li><b>Huber 截断平滑</b> {@code min(d, TAU)}：不截断的话会和纹理分布打架，把结果拉回平色块。</li>
     *   <li><b>明度单调</b> {@code max(0, L前 − L后)}：杀掉"明度离群块"（色带里突兀的怪格）。</li>
     *   <li><b>反重复</b>：本任务的色阶查询是 {@code ramp_ids}（Nucleation 术语）——
     *       "each step must be different"；允许重复就会出现"相邻多格同块 → 偏平淡"。</li>
     * </ul>
     */
    private static double pairwise(List<Cand> cands, int prev, int cur) {
        Cand a = cands.get(prev), b = cands.get(cur);
        double d = deOkR(a.l(), a.a(), a.b(), b.l(), b.a(), b.b());
        double smooth = Math.min(d, DP_TAU);
        double order = Math.max(0.0, a.l() - b.l()) / 100.0;
        double rep = (prev == cur) ? 1.0 : 0.0;
        return DP_LAMBDA_SMOOTH * smooth + DP_LAMBDA_ORDER * order + DP_LAMBDA_REP * rep;
    }

    /**
     * 旧路径：逐格贪婪 + 一维误差扩散（保留用于对照）。
     *
     * <p>误差扩散：每格匹配前先把上一格的余量加回目标，匹配后再把新余量留下去。
     * 这一步让相邻格自然错开 —— 只做最近邻时每格独立取最优，相邻格容易撞同一个方块。
     */
    private static Match[] matchBandGreedy(CellTarget[] targets, int fl) {
        Match[] out = new Match[targets.length];
        double[] err = {0.0, 0.0, 0.0};
        for (int i = 0; i < targets.length; i++) {
            double[][] base = targets[i].samples();
            double[][] adj = base;
            if (dither && (err[0] != 0.0 || err[1] != 0.0 || err[2] != 0.0)) {
                adj = new double[base.length][3];
                for (int k = 0; k < base.length; k++) {
                    adj[k][0] = base[k][0] + err[0];
                    adj[k][1] = base[k][1] + err[1];
                    adj[k][2] = base[k][2] + err[2];
                }
            }
            Match m = nearest(adj, fl);
            out[i] = m;
            if (m == null) continue;

            // 余量 = 该格目标（含已加误差）的平均 − 实际拿到的颜色
            double cl = 0, ca = 0, cb = 0;
            for (double[] q : adj) {
                cl += q[0];
                ca += q[1];
                cb += q[2];
            }
            int n = Math.max(1, adj.length);
            cl /= n;
            ca /= n;
            cb /= n;
            double k = dither ? ditherStrength : 0.0;
            err[0] = (cl - m.l()) * k;
            err[1] = (ca - m.a()) * k;
            err[2] = (cb - m.b()) * k;
        }
        return out;
    }

    /**
     * 统一匹配：先在普通方块池里找，再在 NBT 变体池里找，取分更低的。
     * 两池必须用同一个 {@link #score} 算分，否则口径不一致会让比较失真。
     */
    private static Match nearest(double[][] samples, int fl) {
        Match best = null;
        double bestD = Double.MAX_VALUE;

        BlockState st = FaceColorIndex.nearestGradient(samples, primaryFace, faceWeight, fl);
        if (st != null) {
            double[] lab = FaceColorIndex.labOf(st, primaryFace);
            if (lab != null) {
                best = new Match(st, null, blockName(st), lab[0], lab[1], lab[2]);
                bestD = score(samples, lab[0], lab[1], lab[2],
                    FaceColorIndex.cellsOf(st, primaryFace));
            }
        }

        if (nbtVariants) {
            for (NbtVariantIndex.Variant v : NbtVariantIndex.all()) {
                double d = score(samples, v.l(), v.a(), v.b(), v.cells());
                if (d < bestD) {
                    bestD = d;
                    best = new Match(v.state(), v.nbt(), v.label(), v.l(), v.a(), v.b());
                }
            }
        }
        return best;
    }

    /**
     * 与 {@code FaceColorIndex} 同口径的评分：中心色平方距离 + 沿色带方向的逐块平均平方距离。
     *
     * <p>几何对应同 {@code gradientScore}：4×4 的列沿色带推进方向、行是宽度方向。
     * 两池必须用同一个算法，否则「主池按渐变采样、NBT 池按单色」会让比较失真。
     */
    private static double score(double[][] samples, double sl, double sa, double sb, byte[] cells) {
        int s = Math.max(1, samples.length);
        double l = 0, a = 0, b = 0;
        for (double[] q : samples) {
            l += q[0];
            a += q[1];
            b += q[2];
        }
        l /= s;
        a /= s;
        b /= s;

        double dl = l - sl, da = a - sa, db = b - sb;
        double avg = dl * dl + da * da + db * db;
        if (cells == null || cells.length < 3) return avg;

        int grid = FaceColorIndex.GRID;
        double sum = 0;
        int cnt = 0;
        for (int cy = 0; cy < grid; cy++) {
            for (int cx = 0; cx < grid; cx++) {
                int c = cy * grid + cx;
                if (c * 3 + 2 >= cells.length) break;
                int sk = s <= 1 ? 0 : Math.min(s - 1, cx * s / grid);
                double[] tgt = samples[sk];
                double cl = (cells[c * 3] & 0xFF) / 255.0 * 100.0 - tgt[0];
                double ca = (cells[c * 3 + 1] & 0xFF) - 127.5 - tgt[1];
                double cb = (cells[c * 3 + 2] & 0xFF) - 127.5 - tgt[2];
                sum += cl * cl + ca * ca + cb * cb;
                cnt++;
            }
        }
        return avg + FaceColorIndex.CELL_WEIGHT * (cnt > 0 ? sum / cnt : 0.0);
    }

    private static double dist(double l1, double a1, double b1, double l2, double a2, double b2) {
        double dl = l1 - l2, da = a1 - a2, db = b1 - b2;
        return Math.sqrt(dl * dl + da * da + db * db);
    }

    private static String blockName(BlockState st) {
        var id = BuiltInRegistries.BLOCK.getKey(st.getBlock());
        return id == null ? st.getBlock().getName().getString() : id.toString();
    }

    /** 逐格：目标色（含明度映射）→ 按面加权最近方块 → 填预览。 */
    private static void generate() {
        preview.clear();
        FaceColorIndex.ensureBuilt();
        if (!FaceColorIndex.isBuilt()) {
            MoreScriptIDE.addOutput(I18n.get("colorband.index_empty"));
            return;
        }
        int fl = flags();
        CellTarget[] targets = computeTargets();
        int lanes = superSample ? SUB : 1;
        // 预览只用第一条（宽度方向的第 0 条）—— 两条目标相同，视觉信息等价
        Match[] ms = matchBand(targets, fl, 0);
        for (int i = 0; i < targets.length; i++) {
            Match m = ms[i];
            if (m == null) continue;

            double[] actual = labToRgb01(new double[]{m.l(), m.a(), m.b(), 1.0});
            preview.add(new PreviewCell(targets[i].rgb(), actual, m.label()));
        }
        if (preview.isEmpty()) {
            MoreScriptIDE.addOutput(I18n.get("colorband.no_match"));
        }
    }

    private static void copyToClipboard() {
        FaceColorIndex.ensureBuilt();
        if (!FaceColorIndex.isBuilt()) {
            MoreScriptIDE.addOutput(I18n.get("colorband.index_empty"));
            return;
        }
        ChunkedBlockRegion region = new ChunkedBlockRegion();
        Long2ObjectMap<CompressedBlockEntity> blockEntities = new Long2ObjectOpenHashMap<>();
        int fl = flags();
        int count = 0;
        int nbtCount = 0;
        CellTarget[] targets = computeTargets();
        int lanes = superSample ? SUB : 1;
        for (int dz = 0; dz < lanes; dz++) {
            // 每条宽度用不同 phase，使它们在近并列候选里挑到不同的纹理位（避免两条完全雷同）
            Match[] ms = matchBand(targets, fl, dz * 977);
            for (int i = 0; i < targets.length; i++) {
                Match m = ms[i];
                if (m == null) continue;
                region.addBlock(i, 0, dz, m.state());
                count++;
                if (m.nbt() != null) {
                    // 带 NBT 的变体（旗帜图案等）：Axiom 剪贴板的第 2 个参数逐格接收方块实体
                    try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                        blockEntities.put(BlockPos.asLong(i, 0, dz),
                            CompressedBlockEntity.compress(m.nbt(), baos));
                        nbtCount++;
                    } catch (Throwable t) {
                        // 单个变体写失败不影响其余格子
                    }
                }
            }
        }
        if (count == 0) {
            MoreScriptIDE.addOutput(I18n.get("colorband.no_match"));
            return;
        }
        Clipboard.INSTANCE.setClipboard(region, blockEntities,
            Collections.emptyList(), "MoreScript Color Band", 0f, true);
        MoreScriptIDE.addOutput(I18n.get("colorband.copied_nbt", count, nbtCount));
    }

    private static void renderActions() {
        if (ImGui.button(I18n.get("colorband.generate"))) {
            generate();
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("colorband.to_clipboard"))) {
            copyToClipboard();
        }
        ImGui.sameLine();
        ImGuiSafe.textDisabled(I18n.get("colorband.index_info", FaceColorIndex.size()));
    }

    // ==================== 工具 ====================

    private static double clamp01(double v) {
        return v < 0.0 ? 0.0 : Math.min(v, 1.0);
    }

    /** OKLab → sRGB(0..1)。 */
    private static double[] labToRgb01(double[] lab) {
        int rgb = OkLabColourUtils.lab2rgb(lab[0], lab[1], lab[2]);
        return new double[]{
            ((rgb >> 16) & 0xFF) / 255.0,
            ((rgb >> 8) & 0xFF) / 255.0,
            (rgb & 0xFF) / 255.0,
            1.0};
    }
}
