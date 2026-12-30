package com.theorem.misc.display;

import com.theorem.i18n.I18n;
import com.theorem.ui.ImGuiSafe;
import com.theorem.ui.TheoremWindowScope;
import com.theorem.ui.TheoremWindowState;

import com.moulberry.axiom.ClientEvents;
import com.moulberry.axiom.packets.AxiomServerboundDeleteEntity;
import com.moulberry.axiom.packets.AxiomServerboundManipulateEntity;
import com.moulberry.axiom.packets.AxiomServerboundSpawnEntity;
import com.moulberry.axiom.packets.SupportedProtocol;

import imgui.moulberry92.ImGui;
import imgui.moulberry92.type.ImBoolean;
import imgui.moulberry92.type.ImInt;
import imgui.moulberry92.type.ImString;

import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Display;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 「方块展示体变换测试」窗口。
 *
 * <h2>能做什么</h2>
 * <p>单个 display 只能表达仿射变换 {@code T · L · S · R}（平移/旋转/缩放/剪切/镜像/压平）。
 * 非仿射的变形——扭转、弯曲、波浪——用一个 display 做不到，但可以用 <b>N 个 display 拼近似</b>：
 * 把物体切成 N 段，每段各自一个仿射矩阵，段数够多时视觉上就是连续变形。本窗口把这三种
 * 变成模式：每个实例的矩阵在双精度里算好，再用 SVD 拆成 {@code T·L·S·R}。
 *
 * <h2>实时刷新怎么实现</h2>
 * <p>生成优先走 Axiom 的批量实体包 {@code AxiomServerboundSpawnEntity}（一个包发 N 个、无聊天栏噪音，
 * 且 UUID 由我们生成，后续更新不用猜）；服务端不支持时退回 {@code /summon}（N 条指令）。
 * 拖滑条时按 25 Hz 节流发送 {@code AxiomServerboundManipulateEntity}（一个包更新全部实例，
 * 只 merge {@code transformation}），不重新召唤。
 *
 * <h2>26.3 的 NBT 格式坑</h2>
 * <p>方块状态是 {@code block_state:{id:"minecraft:stone"}}（小写 {@code id}）。
 * 旧版 {@code {Name:"..."}} 会解析失败，实体照样生成、但方块退回空气 → 看不见。
 * 另外实体标签 {@code Tags} 不会同步到客户端，所以客户端只能靠"生成前记下附近已有 UUID"识别新实体。
 */
public final class BlockDisplayTestWindow {

    /**
     * 功能总开关。
     *
     * <p>2026-12-02 暂时隐去：菜单入口（{@code MiscFeatures}）与每帧渲染
     * （{@code EditorUIRenderMixin}）都按它判断，代码与验证全部保留。
     * 后续完善时把这里改回 {@code true} 即可恢复。
     */
    public static final boolean ENABLED = false;

    private static final TheoremWindowState STATE = new TheoremWindowState("misc_display_test");

    /** 多实例的摆放方式。 */
    private enum Mode {
        SINGLE, TWIST, BEND, WAVE;

        String labelKey() {
            return "misc.display.mode." + name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private static Mode mode = Mode.SINGLE;

    private static final ImString BLOCK = new ImString(64);
    private static final ImBoolean PIVOT = new ImBoolean(true);
    private static final ImBoolean LIVE = new ImBoolean(true);

    private static final float[] DIST = {3f};
    private static final float[] TRANSLATION = {0f, 0f, 0f};
    private static final float[] ROTATION = {0f, 0f, 0f};
    private static final float[] SCALE = {1f, 1f, 1f};
    private static final float[] SHEAR = {0f, 0f, 0f};

    private static final ImInt COUNT = new ImInt(16);
    private static final ImBoolean AUTO = new ImBoolean(true);
    private static final float[] TOL = {0.05f};
    private static final float[] SPAN = {4f};
    private static final float[] TWIST = {180f};
    private static final float[] BEND = {90f};
    private static final float[] WAVE_AMP = {0.6f};
    private static final float[] WAVE_FREQ = {1f};

    /** 实时更新的最小间隔（25 Hz）。 */
    private static final long SEND_INTERVAL_NANOS = 40_000_000L;
    /** 生成后等待客户端收到实体的超时。 */
    private static final long CONFIRM_TIMEOUT_NANOS = 2_000_000_000L;
    /** 数量/模式变化时自动重建的去抖。 */
    private static final long RESPAWN_DEBOUNCE_NANOS = 350_000_000L;

    // ---- 预览实体 ----
    private static final List<UUID> tracked = new ArrayList<>();
    private static final Set<UUID> knownBeforeSpawn = new HashSet<>();
    private static boolean waiting;
    private static boolean waitingAxiom;
    private static long waitingDeadline;
    private static int waitingCount;
    private static double anchorX;
    private static double anchorY;
    private static double anchorZ;
    private static String pendingBlockId;
    private static double pendingResidual;
    private static long respawnAt;

    // ---- 实时更新 ----
    private static String lastSignature;
    private static String lastBlockId;
    private static long lastSendNanos;

    // ---- 自检 ----
    private static long verifyAt;
    private static double[] verifyLinear;
    private static double[] verifyTranslation;
    private static boolean verifiedOnce;

    private static String status;

    static {
        BLOCK.set("minecraft:stone");
    }

    private BlockDisplayTestWindow() {}

    public static void open() {
        STATE.open();
    }

    public static boolean isOpen() {
        return STATE.isOpen();
    }

    /** 由 {@code EditorUIRenderMixin} 每帧调用（位于 Theorem 主题作用域内）。 */
    public static void render() {
        TheoremWindowScope.frame(STATE, I18n.get("misc.display.title"), 660f, 700f, BlockDisplayTestWindow::body);
    }

    // ==================================================================
    // UI
    // ==================================================================

    private static void body() {
        ImGuiSafe.textWrapped(I18n.get("misc.display.hint"));
        ImGui.separator();

        ImGui.setNextItemWidth(200f);
        if (ImGui.beginCombo(I18n.get("misc.display.mode") + "##msDispMode", I18n.get(mode.labelKey()))) {
            for (Mode candidate : Mode.values()) {
                if (ImGui.selectable(I18n.get(candidate.labelKey()) + "##msMode" + candidate.name(), candidate == mode)) {
                    mode = candidate;
                }
            }
            ImGui.endCombo();
        }
        ImGui.sameLine();
        ImGui.setNextItemWidth(220f);
        ImGui.inputText(I18n.get("misc.display.block") + "##msDispBlock", BLOCK);

        ImGui.setNextItemWidth(150f);
        ImGui.sliderFloat(I18n.get("misc.display.distance") + "##msDispDist", DIST, 1f, 8f, "%.1f");
        ImGui.sameLine();
        ImGui.checkbox(I18n.get("misc.display.pivot") + "##msDispPivot", PIVOT);
        ImGui.sameLine();
        ImGui.checkbox(I18n.get("misc.display.live") + "##msDispLive", LIVE);

        if (mode != Mode.SINGLE) {
            TheoremWindowScope.section("misc.display.array");
            ImGui.setNextItemWidth(120f);
            ImGui.inputInt(I18n.get("misc.display.array.count") + "##msDispCount", COUNT, 1, 4);
            ImGui.sameLine();
            ImGui.setNextItemWidth(150f);
            ImGui.sliderFloat(I18n.get("misc.display.array.span") + "##msDispSpan", SPAN, 0.5f, 16f, "%.2f");
            ImGui.sameLine();
            ImGui.checkbox(I18n.get("misc.display.array.auto") + "##msDispAuto", AUTO);
            ImGui.setNextItemWidth(150f);
            ImGui.sliderFloat(I18n.get("misc.display.array.tol") + "##msDispTol", TOL, 0.005f, 0.5f, "%.3f");
            switch (mode) {
                case TWIST -> {
                    ImGui.setNextItemWidth(180f);
                    ImGui.sliderFloat(I18n.get("misc.display.array.twist") + "##msDispTwist", TWIST, -720f, 720f, "%.0f");
                }
                case BEND -> {
                    ImGui.setNextItemWidth(180f);
                    ImGui.sliderFloat(I18n.get("misc.display.array.bend") + "##msDispBend", BEND, -180f, 180f, "%.0f");
                }
                case WAVE -> {
                    ImGui.setNextItemWidth(150f);
                    ImGui.sliderFloat(I18n.get("misc.display.array.wave_amp") + "##msDispAmp", WAVE_AMP, 0f, 3f, "%.2f");
                    ImGui.sameLine();
                    ImGui.setNextItemWidth(150f);
                    ImGui.sliderFloat(I18n.get("misc.display.array.wave_freq") + "##msDispFreq", WAVE_FREQ, 0.25f, 4f, "%.2f");
                }
                default -> {
                }
            }
            ImGuiSafe.textDisabled(I18n.get("misc.display.array.segments", segmentCount()));
        }

        // 生成位置随玩家移动/转向实时更新：点「生成」之前就能看到它会落在哪。
        SpawnPos position = spawnPosition();
        if (position == null) {
            ImGuiSafe.textDisabled(I18n.get("misc.display.position.none"));
        } else {
            ImGuiSafe.textDisabled(I18n.get("misc.display.position",
                    position.x(), position.y(), position.z()));
        }

        TheoremWindowScope.section("misc.display.translation");
        triple("##msT", TRANSLATION, -4f, 4f, "%.2f");

        TheoremWindowScope.section("misc.display.rotation");
        triple("##msR", ROTATION, -180f, 180f, "%.1f");

        TheoremWindowScope.section("misc.display.scale");
        triple("##msS", SCALE, -8f, 8f, "%.3f");

        TheoremWindowScope.section("misc.display.shear");
        triple("##msK", SHEAR, -1.5f, 1.5f, "%.3f");

        List<DisplayTransform.Trs> instances;
        try {
            instances = instanceTransforms();
        } catch (RuntimeException e) {
            instances = null;
        }
        if (instances != null && !instances.isEmpty()) {
            DisplayTransform.Trs first = instances.get(0);
            ImGuiSafe.textDisabled(I18n.get("misc.display.readout",
                    first.scale()[0], first.scale()[1], first.scale()[2], first.residual()));
        }

        ImGui.separator();
        if (ImGui.button(I18n.get("misc.display.spawn") + "##msDispSpawn")) {
            spawn();
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("misc.display.clear") + "##msDispClear")) {
            clearTestEntities();
        }

        ImGuiSafe.textDisabled(I18n.get("misc.display.presets"));
        if (ImGui.button(I18n.get("misc.display.preset.shear") + "##msPShear")) {
            SHEAR[0] = 1f;
            SHEAR[1] = 0f;
            SHEAR[2] = 0f;
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("misc.display.preset.mirror") + "##msPMirror")) {
            SCALE[0] = -1f;
            SCALE[1] = 1f;
            SCALE[2] = 1f;
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("misc.display.preset.flatten") + "##msPFlatten")) {
            SCALE[0] = 1f;
            SCALE[1] = 1f;
            SCALE[2] = 0.001f;
        }
        ImGui.sameLine();
        if (ImGui.button(I18n.get("misc.display.preset.reset") + "##msPReset")) {
            for (int i = 0; i < 3; i++) {
                TRANSLATION[i] = 0f;
                ROTATION[i] = 0f;
                SCALE[i] = 1f;
                SHEAR[i] = 0f;
            }
        }

        tickLive();

        if (status != null) {
            ImGui.separator();
            ImGuiSafe.text(status);
        }
    }

    /** 一行三个滑条；标签用 {@code ##id} 隐藏，数值格式里自带轴名。 */
    private static void triple(String id, float[] values, float min, float max, String format) {
        String[] axes = {"X", "Y", "Z"};
        for (int i = 0; i < 3; i++) {
            float[] buffer = {values[i]};
            ImGui.setNextItemWidth(150f);
            if (ImGui.sliderFloat("##" + id + axes[i], buffer, min, max, axes[i] + " " + format)) {
                values[i] = buffer[0];
            }
            if (i < 2) {
                ImGui.sameLine();
            }
        }
    }

    // ==================================================================
    // 每个实例的 T·L·S·R
    // ==================================================================

    /** 全局线性部分：{@code R · Shear · Scale}。 */
    private static double[] linear() {
        return DisplayTransform.mul(
                DisplayTransform.rotationYXZ(ROTATION[0], ROTATION[1], ROTATION[2]),
                DisplayTransform.mul(
                        DisplayTransform.shear(SHEAR[0], SHEAR[1], SHEAR[2]),
                        DisplayTransform.diagonal(SCALE[0], SCALE[1], SCALE[2])));
    }

    /**
     * 段数：自适应时按"最大偏差"反算（曲率越大段越多，平面/零变形直接 1 段），
     * 关掉自适应就用滑条上的数量。
     */
    private static int segmentCount() {
        if (mode == Mode.SINGLE) {
            return 1;
        }
        if (!AUTO.get()) {
            return Math.max(2, Math.min(64, COUNT.get()));
        }
        double tol = Math.max(0.005, Math.min(1.0, TOL[0]));
        int n;
        switch (mode) {
            case TWIST -> {
                // 截面半径 0.5：每段转角让角点偏离不超过 tol
                double deltaMax = 2.0 * Math.asin(Math.min(1.0, tol / 0.5));
                n = (int) Math.ceil(Math.toRadians(Math.abs(TWIST[0])) / Math.max(1.0e-3, deltaMax));
            }
            case BEND -> {
                double theta = Math.toRadians(Math.abs(BEND[0]));
                if (theta < 1.0e-4) {
                    n = 1;
                } else {
                    double radius = span() / theta;
                    double deltaMax = 2.0 * Math.acos(Math.max(-1.0, 1.0 - tol / radius));
                    n = (int) Math.ceil(theta / Math.max(1.0e-3, deltaMax));
                }
            }
            case WAVE -> {
                double amp = Math.abs(WAVE_AMP[0]);
                double freq = WAVE_FREQ[0];
                // 弦高 ≈ (1/8)·|y''|·s²，y'' = -A·(2πf/span)²
                n = amp < 1.0e-6 ? 1 : (int) Math.ceil(2.0 * Math.PI * freq * Math.sqrt(amp / (8.0 * tol)));
            }
            default -> n = 1;
        }
        return Math.max(1, Math.min(64, n));
    }

    private static double span() {
        return Math.max(0.5, Math.min(16.0, SPAN[0]));
    }

    /** 全局变换 + 每个实例的局部摆放，逐个拆成 T·L·S·R。 */
    private static List<DisplayTransform.Trs> instanceTransforms() {
        double[] a = linear();
        double[] t = {TRANSLATION[0], TRANSLATION[1], TRANSLATION[2]};
        double[] center = {0.5, 0.5, 0.5};
        double[] pivot = center.clone();
        if (mode != Mode.SINGLE) {
            if (mode == Mode.WAVE) {
                pivot[0] += span() / 2.0;
            } else {
                pivot[1] += span() / 2.0;
            }
        }
        if (PIVOT.get()) {
            double[] rotated = DisplayTransform.mulVec(a, pivot);
            for (int i = 0; i < 3; i++) {
                t[i] += pivot[i] - rotated[i];
            }
        }
        double[] global = DisplayTransform.affine(a, t[0], t[1], t[2]);

        List<DisplayTransform.Trs> out = new ArrayList<>();
        int n = segmentCount();
        for (int i = 0; i < n; i++) {
            double u0 = i / (double) n;
            double u1 = (i + 1) / (double) n;
            double[] local = mode == Mode.SINGLE ? DisplayTransform.translate4(0, 0, 0) : placement(u0, u1);
            out.add(DisplayTransform.decomposeAffine(DisplayTransform.mul4(global, local)));
        }
        return out;
    }

    /**
     * 第 {@code [u0,u1]} 段的局部摆放：位置取段中点、朝向对齐弦、沿弦方向缩放，
     * 这样段与段首尾相接（不再是一个个方块留缝），同样的段数看起来连续得多。
     */
    private static double[] placement(double u0, double u1) {
        double[] c = {0.5, 0.5, 0.5};
        double s = span();
        double um = 0.5 * (u0 + u1);
        switch (mode) {
            case TWIST -> {
                double h = s * (u1 - u0);
                return piece(c[0], c[1] + s * um, c[2],
                        DisplayTransform.rotationYXZ(TWIST[0] * um, 0, 0), 1.0, h, 1.0, c);
            }
            case BEND -> {
                double theta = Math.toRadians(BEND[0]);
                if (Math.abs(theta) < 1.0e-4) {
                    return piece(c[0], c[1] + s * um, c[2],
                            DisplayTransform.rotationYXZ(0, 0, 0), 1.0, s * (u1 - u0), 1.0, c);
                }
                double radius = s / theta;
                double p0x = radius * (1.0 - Math.cos(theta * u0));
                double p0y = radius * Math.sin(theta * u0);
                double p1x = radius * (1.0 - Math.cos(theta * u1));
                double p1y = radius * Math.sin(theta * u1);
                double dx = p1x - p0x;
                double dy = p1y - p0y;
                double chord = Math.hypot(dx, dy);
                double angle = Math.toDegrees(Math.atan2(-dx, dy));
                return piece(c[0] + 0.5 * (p0x + p1x), c[1] + 0.5 * (p0y + p1y), c[2],
                        DisplayTransform.rotationYXZ(0, 0, angle), 1.0, chord, 1.0, c);
            }
            case WAVE -> {
                double amp = WAVE_AMP[0];
                double freq = WAVE_FREQ[0];
                double x0 = s * u0;
                double y0 = amp * Math.sin(2.0 * Math.PI * freq * u0);
                double x1 = s * u1;
                double y1 = amp * Math.sin(2.0 * Math.PI * freq * u1);
                double dx = x1 - x0;
                double dy = y1 - y0;
                double chord = Math.hypot(dx, dy);
                double angle = Math.toDegrees(Math.atan2(dy, dx));
                return piece(c[0] + 0.5 * (x0 + x1), c[1] + 0.5 * (y0 + y1), c[2],
                        DisplayTransform.rotationYXZ(0, 0, angle), chord, 1.0, 1.0, c);
            }
            default -> {
                return DisplayTransform.translate4(0, 0, 0);
            }
        }
    }

    /** 把方块中心挪到 (cx,cy,cz)，绕自身中心转 {@code rotation} 并缩放 (sx,sy,sz)。 */
    private static double[] piece(double cx, double cy, double cz, double[] rotation,
                                  double sx, double sy, double sz, double[] center) {
        double[] rotatedScale = DisplayTransform.mul(rotation, DisplayTransform.diagonal(sx, sy, sz));
        return DisplayTransform.mul4(
                DisplayTransform.translate4(cx, cy, cz),
                DisplayTransform.mul4(
                        DisplayTransform.affine(rotatedScale, 0, 0, 0),
                        DisplayTransform.translate4(-center[0], -center[1], -center[2])));
    }

    /** 生成点：眼睛 + 水平朝向前方 {@code DIST} 格，Y 取脚底（方块模型从 Y 往上长 1 格）。 */
    private record SpawnPos(double x, double y, double z) {}

    private static SpawnPos spawnPosition() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return null;
        }
        var eye = mc.player.getEyePosition(1.0f);
        var look = mc.player.getViewVector(1.0f);
        double dx = look.x;
        double dz = look.z;
        double length = Math.sqrt(dx * dx + dz * dz);
        if (length < 1e-4) {
            dx = 0.0;
            dz = 1.0;
            length = 1.0;
        }
        return new SpawnPos(
                eye.x + dx / length * DIST[0],
                mc.player.getY(),
                eye.z + dz / length * DIST[0]);
    }

    // ==================================================================
    // 生成 / 清理
    // ==================================================================

    private static void spawn() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            status = I18n.get("misc.display.err.no_player");
            return;
        }
        String blockId = DisplayTestCommand.sanitizeBlockId(BLOCK.get());
        if (blockId == null) {
            status = I18n.get("misc.display.err.block");
            return;
        }
        Identifier identifier = Identifier.tryParse(blockId);
        if (identifier == null || !BuiltInRegistries.BLOCK.containsKey(identifier)) {
            status = I18n.get("misc.display.err.block_unknown", blockId);
            return;
        }
        blockId = identifier.toString();

        SpawnPos position = spawnPosition();
        if (position == null) {
            status = I18n.get("misc.display.err.no_player");
            return;
        }

        List<DisplayTransform.Trs> instances;
        try {
            instances = instanceTransforms();
        } catch (RuntimeException e) {
            status = I18n.get("misc.display.err.bad_matrix");
            return;
        }

        deleteTracked();
        anchorX = position.x();
        anchorY = position.y();
        anchorZ = position.z();
        knownBeforeSpawn.clear();
        for (Display existing : displaysNear(anchorX, anchorY, anchorZ)) {
            knownBeforeSpawn.add(existing.getUUID());
        }
        pendingBlockId = blockId;
        pendingResidual = instances.get(0).residual();
        waitingCount = instances.size();

        boolean axiom = ClientEvents.serverSupportsProtocol(SupportedProtocol.CREATE_ENTITY);
        waitingAxiom = axiom;
        if (axiom) {
            List<AxiomServerboundSpawnEntity.SpawnEntry> entries = new ArrayList<>(instances.size());
            List<UUID> uuids = new ArrayList<>(instances.size());
            for (DisplayTransform.Trs trs : instances) {
                CompoundTag tag;
                try {
                    tag = TagParser.parseCompoundFully(DisplayTestCommand.entityNbt(blockId, trs));
                } catch (Exception e) {
                    status = I18n.get("misc.display.err.bad_matrix");
                    return;
                }
                tag.putString("id", "minecraft:block_display");
                UUID uuid = UUID.randomUUID();
                entries.add(new AxiomServerboundSpawnEntity.SpawnEntry(
                        uuid, new Vec3(anchorX, anchorY, anchorZ), 0.0F, 0.0F, null, tag));
                uuids.add(uuid);
            }
            new AxiomServerboundSpawnEntity(entries).send();
            tracked.addAll(uuids);
        } else {
            if (mc.getConnection() == null) {
                status = I18n.get("misc.display.err.no_connection");
                return;
            }
            mc.getConnection().sendCommand(
                    "execute as @e[type=minecraft:block_display,tag=" + DisplayTestCommand.TAG + "] run kill @s");
            for (DisplayTransform.Trs trs : instances) {
                mc.getConnection().sendCommand(DisplayTestCommand.summon(
                        blockId, anchorX, anchorY, anchorZ, trs));
            }
        }

        waiting = true;
        waitingDeadline = System.nanoTime() + CONFIRM_TIMEOUT_NANOS;
        lastSignature = signature(instances, blockId);
        lastBlockId = blockId;
        lastSendNanos = System.nanoTime();
        verifyAt = 0L;
        verifiedOnce = false;

        status = instances.size() == 1
                ? I18n.get("misc.display.status.spawned", blockId, anchorX, anchorY, anchorZ, instances.get(0).residual())
                : I18n.get("misc.display.status.spawned_n", instances.size(), blockId, anchorX, anchorY, anchorZ);
    }

    private static void clearTestEntities() {
        Minecraft mc = Minecraft.getInstance();
        deleteTracked();
        if (mc.getConnection() != null) {
            mc.getConnection().sendCommand(
                    "execute as @e[type=minecraft:block_display,tag=" + DisplayTestCommand.TAG + "] run kill @s");
        }
        waiting = false;
        status = I18n.get("misc.display.status.cleared");
    }

    private static void deleteTracked() {
        if (!tracked.isEmpty() && ClientEvents.serverSupportsProtocol(SupportedProtocol.DELETE_ENTITY)) {
            new AxiomServerboundDeleteEntity(List.copyOf(tracked)).send();
        }
        tracked.clear();
        respawnAt = 0L;
    }

    // ==================================================================
    // 实时刷新
    // ==================================================================

    private static void tickLive() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            tracked.clear();
            waiting = false;
            return;
        }

        if (waiting) {
            int found = 0;
            for (Display display : displaysNear(anchorX, anchorY, anchorZ)) {
                if (waitingAxiom ? tracked.contains(display.getUUID()) : !knownBeforeSpawn.contains(display.getUUID())) {
                    found++;
                }
            }
            if (found >= waitingCount) {
                if (!waitingAxiom) {
                    tracked.clear();
                    for (Display display : displaysNear(anchorX, anchorY, anchorZ)) {
                        if (!knownBeforeSpawn.contains(display.getUUID()) && tracked.size() < waitingCount) {
                            tracked.add(display.getUUID());
                        }
                    }
                }
                waiting = false;
                status = waitingCount == 1
                        ? I18n.get("misc.display.status.confirmed", pendingBlockId, anchorX, anchorY, anchorZ, pendingResidual)
                        : I18n.get("misc.display.status.confirmed_n", waitingCount, pendingBlockId, anchorX, anchorY, anchorZ);
                return;
            }
            if (System.nanoTime() > waitingDeadline) {
                waiting = false;
                if (waitingAxiom && found == 0 && mc.getConnection() != null) {
                    // Axiom 批量生成一个都没到：退回指令通道（N 条 /summon）
                    List<DisplayTransform.Trs> instances;
                    try {
                        instances = instanceTransforms();
                    } catch (RuntimeException e) {
                        status = I18n.get("misc.display.err.bad_matrix");
                        return;
                    }
                    tracked.clear();
                    for (DisplayTransform.Trs trs : instances) {
                        mc.getConnection().sendCommand(DisplayTestCommand.summon(
                                pendingBlockId, anchorX, anchorY, anchorZ, trs));
                    }
                    waiting = true;
                    waitingAxiom = false;
                    waitingCount = instances.size();
                    waitingDeadline = System.nanoTime() + CONFIRM_TIMEOUT_NANOS;
                    status = I18n.get("misc.display.status.fallback");
                    return;
                }
                status = I18n.get("misc.display.status.unconfirmed");
            }
            return;
        }

        if (tracked.isEmpty() || !LIVE.get()) {
            return;
        }
        if (!ClientEvents.serverSupportsProtocol(SupportedProtocol.MANIPULATE_ENTITY)) {
            if (status == null || !status.equals(I18n.get("misc.display.status.live_off"))) {
                status = I18n.get("misc.display.status.live_off");
            }
            return;
        }

        List<DisplayTransform.Trs> instances;
        try {
            instances = instanceTransforms();
        } catch (RuntimeException e) {
            return;
        }

        long now = System.nanoTime();
        // 数量/模式变了：现有实体数量对不上，去抖后自动重建
        if (instances.size() != tracked.size()) {
            if (respawnAt == 0L) {
                respawnAt = now + RESPAWN_DEBOUNCE_NANOS;
            } else if (now >= respawnAt) {
                respawnAt = 0L;
                spawn();
            }
            return;
        }
        respawnAt = 0L;

        String blockId = DisplayTestCommand.sanitizeBlockId(BLOCK.get());
        if (blockId != null) {
            Identifier identifier = Identifier.tryParse(blockId);
            blockId = identifier != null && BuiltInRegistries.BLOCK.containsKey(identifier)
                    ? identifier.toString() : null;
        }
        boolean blockChanged = blockId != null && !blockId.equals(lastBlockId);
        String signature = signature(instances, blockId != null ? blockId : lastBlockId);
        if (signature.equals(lastSignature)) {
            checkApplied(instances, now);
            return;
        }
        if (now - lastSendNanos < SEND_INTERVAL_NANOS) {
            return;
        }

        List<AxiomServerboundManipulateEntity.ManipulateEntry> entries = new ArrayList<>(instances.size());
        for (int i = 0; i < instances.size() && i < tracked.size(); i++) {
            CompoundTag merge = new CompoundTag();
            try {
                merge.put("transformation", TagParser.parseCompoundFully(
                        DisplayTestCommand.transformationNbt(instances.get(i))));
                if (blockChanged) {
                    merge.put("block_state", TagParser.parseCompoundFully("{id:\"" + blockId + "\"}"));
                }
            } catch (Exception e) {
                return;
            }
            entries.add(new AxiomServerboundManipulateEntity.ManipulateEntry(tracked.get(i), null, merge));
        }
        new AxiomServerboundManipulateEntity(entries).send();

        lastSignature = signature;
        if (blockChanged) {
            lastBlockId = blockId;
        }
        lastSendNanos = now;
        verifyAt = now + 600_000_000L;
        verifyLinear = linearOf(instances.get(0));
        verifyTranslation = new double[]{
                instances.get(0).translation()[0],
                instances.get(0).translation()[1],
                instances.get(0).translation()[2]};
    }

    /** 所有实例的变换拼成一个签名，用来判断"有没有变"。 */
    private static String signature(List<DisplayTransform.Trs> instances, String blockId) {
        StringBuilder builder = new StringBuilder(blockId == null ? "" : blockId);
        for (DisplayTransform.Trs trs : instances) {
            builder.append('|').append(DisplayTestCommand.transformationNbt(trs));
        }
        return builder.toString();
    }

    /** 发过更新 0.6 秒后，用第一个实例对一次客户端渲染矩阵。 */
    private static void checkApplied(List<DisplayTransform.Trs> instances, long now) {
        if (verifyAt == 0L || now < verifyAt || tracked.isEmpty()) {
            return;
        }
        verifyAt = 0L;
        Display display = findByUuid(anchorX, anchorY, anchorZ, tracked.get(0));
        if (display == null) {
            return;
        }
        Display.RenderState renderState = display.renderState();
        if (renderState == null) {
            return;
        }
        Matrix4fc matrix = renderState.transformation().get(1.0f).getMatrix();
        double max = 0.0;
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                max = Math.max(max, Math.abs(matrix.getRowColumn(r, c) - verifyLinear[r * 3 + c]));
            }
            max = Math.max(max, Math.abs(matrix.getRowColumn(r, 3) - verifyTranslation[r]));
        }
        if (max > 1e-3 && !verifiedOnce) {
            verifiedOnce = true;
            status = I18n.get("misc.display.status.live_failed");
        }
    }

    /** {@code L·S·R} 的 3×3 线性部分（自检用）。 */
    private static double[] linearOf(DisplayTransform.Trs trs) {
        return DisplayTransform.mul(
                DisplayTransform.mul(
                        DisplayTransform.matrixFromQuaternion(trs.leftRotation()),
                        DisplayTransform.diagonal(trs.scale()[0], trs.scale()[1], trs.scale()[2])),
                DisplayTransform.matrixFromQuaternion(trs.rightRotation()));
    }

    private static Display findByUuid(double x, double y, double z, UUID uuid) {
        for (Display display : displaysNear(x, y, z)) {
            if (display.getUUID().equals(uuid)) {
                return display;
            }
        }
        return null;
    }

    /** 落点附近 ±3 格内的所有 display。 */
    private static List<Display> displaysNear(double x, double y, double z) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return List.of();
        }
        AABB box = new AABB(x - 3.0, y - 3.0, z - 3.0, x + 3.0, y + 3.0, z + 3.0);
        return List.copyOf(mc.level.getEntitiesOfClass(Display.class, box));
    }
}
