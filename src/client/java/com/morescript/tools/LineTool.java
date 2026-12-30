package com.morescript.tools;

import java.util.*;
import net.minecraft.world.InteractionResult;

import com.github.quickhull3d.Point3d;
import com.moulberry.axiom.UserAction;
import com.moulberry.axiom.render.AxiomWorldRenderContext;
import com.moulberry.axiom.tools.Tool;
import com.moulberry.axiom.world_modification.undo.AdditionalUndoOperation;

import com.morescript.i18n.I18n;
import com.morescript.tools.shared.CurveMath;
import com.morescript.tools.shared.ToolPresetWidget;
import com.morescript.tools.shared.VariantOptions;
import com.morescript.tools.shared.VoxelizationHelper;
import com.morescript.tools.shared.WireframeUtils;
import com.morescript.ui.ImGuiSafe;

import imgui.moulberry92.ImGui;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.phys.Vec3;

public class LineTool extends AbstractVoxelTool {

    enum Mode { BRESENHAM, CATMULL_ROM, BEZIER, CATENARY }

    // ==================== 参数默认值（唯一来源）====================
    // 字段初始化、loadSettings 的缺字段回退、以及"重置参数"按钮共用这一份定义，
    // 避免三处各写一遍导致漂移（改默认值时只需改这里）。
    private static final Mode DEF_MODE = Mode.CATMULL_ROM;
    private static final float DEF_TUBE_RADIUS = 1.0f;
    private static final int DEF_SUBDIV = 3;
    private static final float DEF_SLACK = 1.3f;
    private static final Style DEF_STYLE = Style.TUBE;
    private static final int DEF_PROFILE_SIDES = 6;
    private static final float DEF_STAR_INNER = 0.45f;
    private static final float DEF_COIL_RADIUS = 1.5f;
    private static final float DEF_COIL_PITCH = 2.0f;
    private static final float DEF_CHAIN_WIRE = 0.35f;
    private static final float DEF_CHAIN_SPACING = 1.5f;
    private static final float DEF_CHAIN_ASPECT = 1.8f;
    private static final int DEF_CHAIN_TILT = 90;
    // 树枝造型
    private static final float DEF_BRANCH_SPACING = 3.0f;
    private static final int DEF_BRANCH_DEPTH = 2;
    private static final float DEF_BRANCH_ANGLE = 40f;
    private static final float DEF_BRANCH_LENGTH = 1.0f;
    private static final float DEF_BRANCH_TAPER = 0.6f;
    private static final float DEF_BRANCH_JITTER = 0.35f;
    // 羽毛 / 蕨叶：羽轴 + 同一平面内两侧的羽支，按方块尺度粗化设计
    private static final float DEF_FEATHER_SPACING = 1.2f;
    private static final float DEF_FEATHER_ANGLE = 50f;
    private static final float DEF_FEATHER_LENGTH = 2.2f;
    private static final float DEF_FEATHER_TAPER = 0.7f;
    private static final float DEF_FEATHER_PROFILE = 0.85f;
    // 结节（竹节 / 脊椎）：周期性几何调制
    private static final float DEF_NODED_PITCH = 2.0f;
    private static final float DEF_NODED_STRENGTH = 0.45f;
    private static final float DEF_NODED_BIAS = 0f;
    private static final float DEF_NODED_DUTY = 0.22f;
    private static final float DEF_NODED_OFFSET_ANGLE = 0f;
    private static final float DEF_NODED_TAPER = 0.35f;
    // 鳍管（绕轴调制，T2）
    private static final float DEF_FIN_AMP = 0.45f;
    private static final int DEF_FIN_LOBES = 6;
    private static final int DEF_FIN_WAVE = 1;
    private static final float DEF_FIN_TWIST = 0f;
    // 肋骨
    private static final float DEF_RIB_SPACING = 2.5f;
    private static final float DEF_RIB_RUN = 2.0f;
    private static final float DEF_RIB_DROP = 1.2f;
    private static final float DEF_RIB_RADIUS = 0.18f;
    private static final float DEF_RIB_PROFILE = 0.7f;
    private static final int DEF_RIB_SEG = 8;
    // 树枝的自然因素（默认全部"无影响"，保证不改变既有的树形）
    private static final float DEF_BRANCH_GRAVITY = 0f;
    private static final float DEF_BRANCH_WIND_DIR = 0f;
    private static final float DEF_BRANCH_WIND = 0f;
    private static final float DEF_BRANCH_WIND_GAIN = 0.5f;
    private static final float DEF_BRANCH_LIGHT_AZIM = 0f;
    private static final float DEF_BRANCH_LIGHT_ELEV = 60f;
    private static final float DEF_BRANCH_PHOTO = 0f;
    private static final float DEF_BRANCH_SHADE = 0f;

    private Mode mode = DEF_MODE;
    private float tubeRadius = DEF_TUBE_RADIUS;
    private int subdivLevel = DEF_SUBDIV;

    /**
     * 悬链线的松弛度（绳长 / 两点直线距离）：作用在**每一对相邻控制点之间**。
     *
     * <p>与 BRESENHAM 同样是"逐段"语义 —— 放 3 个点就是两段悬链首尾相接，
     * 而不是一条穿过所有控制点的样条。
     *
     * <p>之所以用松弛度而不是绝对的"下垂格数"：松弛度是**相对量**，任何段长都会产生
     * 肉眼可见的下垂；而固定下垂格数在长段上会被拉平成一条斜线（看着不像悬链，
     * 这正是之前效果不对的原因）。1.0 = 绷直成直线，越大越松垂。
     */
    private float curveSlack = DEF_SLACK;

    // ==================== 路径放样造型 ====================
    //
    // 三类生成器：
    //   截面类(TUBE/SQUARE/POLYGON/STAR) —— 同一条扫掠管线，只换截面点集；
    //   盘绕类(SPRING/TWIST)           —— 母线绕路径轴线螺旋前进(麻花为两条母线)；
    //   环串类(CHAIN)                  —— 沿路径按间距摆放闭合椭圆环，相邻环交错相扣。
    /** 当前造型。默认 TUBE，其代码路径与加入本功能前逐字节一致。 */
    enum Style { TUBE, SQUARE, POLYGON, STAR, SPRING, TWIST, CHAIN, BRANCH, FEATHER, NODED, FINNED, RIBCAGE }

    private Style style = DEF_STYLE;

    // ==================== 逐点参数（参考 Axiom 的 PointConfig）====================
    //
    // 每个控制点持有一份参数，与 gizmo 列表按索引对应。当前只实现"逐点半径"，
    // roll（沿路径额外自转）预留同一结构，将来加字段即可。
    //
    // 同步策略照搬 Axiom：**只补不删** —— gizmo 减少时保留多余项，这样
    // "删一个点 → Ctrl+Z 撤销"之后原来的半径配置还在；若在这里截断就会丢。

    /**
     * 一条"沿路径渐变"的通道：覆盖开关 + 值 + 到下一个覆盖点的缓动。
     *
     * <p>把通道抽成独立结构、而不是给 {@link PointParam} 堆字段，是因为渐变通道会随造型
     * 增多（截面类的管径、盘绕类的股线粗细与盘绕半径……），每加一条只需多一个字段。
     */
    private static final class Channel {
        boolean override;
        float value;
        int easing;
    }

    /** 单个控制点的逐点参数（每条通道各一份）。 */
    private static final class PointParam {
        /** 管半径：截面类 = 管径；盘绕类 = 股线自身粗细。 */
        final Channel radius = new Channel();
        /** 盘绕半径：仅盘绕类（弹簧/麻花）使用，渐变即"锥形弹簧"。 */
        final Channel coil = new Channel();
    }

    /**
     * 缓动函数（对应 Axiom {@code Easings} 的常用子集）。
     *
     * @param type 0=线性 1=缓入(quad) 2=缓出(quad) 3=缓入缓出(quad) 4=缓入(cubic) 5=缓出(cubic)
     */
    private static double ease(int type, double t) {
        t = Math.max(0.0, Math.min(1.0, t));
        return switch (type) {
            case 1 -> t * t;
            case 2 -> 1.0 - (1.0 - t) * (1.0 - t);
            case 3 -> t < 0.5 ? 2.0 * t * t : 1.0 - 2.0 * (1.0 - t) * (1.0 - t);
            case 4 -> t * t * t;
            case 5 -> 1.0 - Math.pow(1.0 - t, 3.0);
            default -> t;
        };
    }

    /** 缓动类型数量（UI 下拉用）。 */
    private static final int EASING_COUNT = 6;

    private final List<PointParam> pointParams = new ArrayList<>();

    /** 逐点半径总开关（默认关：关闭时整条线用全局半径，代码路径与加入本功能前一致）。 */
    private boolean perPointRadius = false;

    /** 沿路径额外自转的圈数（0 = 不自转）。只有非圆截面（方管/多边形/星形）看得出效果。 */
    private float rollTurns = 0f;

    /**
     * 对齐逐点参数与控制点数量：**只补不删**。
     *
     * <p>不做截断的原因：gizmo 被删后 pointParams 保留，撤销删除时配置仍在；
     * 若在这里裁剪，撤销就会丢掉那一段的半径设置。
     */
    private void ensurePointParams() {
        int n = gizmoList.getGizmos().size();
        while (pointParams.size() < n) {
            PointParam p = new PointParam();
            p.radius.value = tubeRadius;    // 默认跟随当前全局半径
            p.coil.value = coilRadius;      // 盘绕半径通道的默认值
            pointParams.add(p);
        }
    }

    /** 把一条通道混进 hash（覆盖状态 + 数值 + 缓动）。 */
    private static int mixChannel(Channel ch) {
        int h = ch.override ? 1 : 0;
        h = 31 * h + Float.floatToIntBits(ch.value);
        h = 31 * h + ch.easing;
        return h;
    }

    /**
     * 渲染一条渐变通道的三个控件：覆盖勾选 + 数值滑块 + 缓动下拉。
     *
     * @param idSuffix 用于 ImGui 控件 ID 去重 —— 同一窗口里两个通道的同名控件会串扰
     *                 （ImGui 按 label 生成 ID），所以必须加后缀，且中文 label 不能直接当 ID 用。
     */
    private void renderChannel(Channel ch, String overrideKey, String valueKey,
                               float min, float max, String idSuffix) {
        boolean ov = ch.override;
        if (ImGui.checkbox(I18n.get(overrideKey) + "##ov" + idSuffix, ov)) {
            ch.override = !ov;              // 传值重载，必须自己取反
            lastGizmoHash = 0;
        }
        float lo = Math.max(0.02f, min);
        if (ch.value < lo) ch.value = lo;                 // 预钳位，防 ImGui 断言中断
        if (ch.value > max) ch.value = max;
        float[] v = {ch.value};
        if (ImGui.sliderFloat(I18n.get(valueKey) + "##vv" + idSuffix, v, lo, max, "%.2f")) {
            ch.value = v[0];
            ch.override = true;             // 拖动滑块即视为启用覆盖
            lastGizmoHash = 0;
        }
        int cur = clampInt(ch.easing, 0, EASING_COUNT - 1);
        if (ImGui.beginCombo(I18n.get("tool.line.radius_easing") + "##ez" + idSuffix, easingName(cur))) {
            for (int k = 0; k < EASING_COUNT; k++) {
                if (ImGui.selectable(easingName(k), cur == k)) {
                    ch.easing = k;
                    lastGizmoHash = 0;
                }
            }
            ImGui.endCombo();
        }
    }

    /** 同步所有逐点通道的默认值，使其跟随当前全局参数（未覆盖的点随之变化）。 */
    private void syncPointParamDefaults() {
        for (PointParam p : pointParams) {
            if (!p.radius.override) p.radius.value = tubeRadius;
            if (!p.coil.override) p.coil.value = coilRadius;
        }
    }

    /** 控制点被改动后同步逐点参数（基类钩子已在 super 里作废网格缓存）。 */
    @Override
    protected void onGizmosChanged() {
        super.onGizmosChanged();
        ensurePointParams();
    }

    /**
     * 把所有**参数**恢复为默认值。
     *
     * <p><b>为什么需要这个按钮</b>：参数在本工具内是**跨执行持续**的 —— 画完一条线接着画
     * 下一条时，造型、半径、逐点半径等设置会保留（这是刻意的设计，省得每次重设）。所以
     * 需要一个显式出口，让用户想"回到初始状态"时一键清干净。
     *
     * <p><b>作用范围</b>：只管造型与参数状态。**不碰控制点**（那是「清空控制点」按钮的
     * 职责，而且它可撤销），也**不碰变体选择与调色板**（那是工具的公共状态）。
     *
     * <p>本操作不入撤销栈：它不修改世界，只改工具参数。
     */
    private void resetState() {
        // 曲线模式与其参数
        mode = DEF_MODE;
        tubeRadius = DEF_TUBE_RADIUS;
        subdivLevel = DEF_SUBDIV;
        curveSlack = DEF_SLACK;

        // 路径放样造型与其参数
        style = DEF_STYLE;
        profileSides = DEF_PROFILE_SIDES;
        starInner = DEF_STAR_INNER;
        coilRadius = DEF_COIL_RADIUS;
        coilPitch = DEF_COIL_PITCH;
        chainWire = DEF_CHAIN_WIRE;
        chainSpacing = DEF_CHAIN_SPACING;
        chainAspect = DEF_CHAIN_ASPECT;
        chainTilt = DEF_CHAIN_TILT;
        branchSpacing = DEF_BRANCH_SPACING;
        branchDepth = DEF_BRANCH_DEPTH;
        branchAngle = DEF_BRANCH_ANGLE;
        branchLength = DEF_BRANCH_LENGTH;
        branchTaper = DEF_BRANCH_TAPER;
        branchJitter = DEF_BRANCH_JITTER;
        featherSpacing = DEF_FEATHER_SPACING;
        featherAngle = DEF_FEATHER_ANGLE;
        featherLength = DEF_FEATHER_LENGTH;
        featherTaper = DEF_FEATHER_TAPER;
        featherProfile = DEF_FEATHER_PROFILE;
        nodedPitch = DEF_NODED_PITCH;
        nodedStrength = DEF_NODED_STRENGTH;
        nodedBias = DEF_NODED_BIAS;
        nodedDuty = DEF_NODED_DUTY;
        nodedOffsetAngle = DEF_NODED_OFFSET_ANGLE;
        nodedTaper = DEF_NODED_TAPER;
        finAmp = DEF_FIN_AMP;
        finLobes = DEF_FIN_LOBES;
        finWave = DEF_FIN_WAVE;
        finTwist = DEF_FIN_TWIST;
        ribSpacing = DEF_RIB_SPACING;
        ribRun = DEF_RIB_RUN;
        ribDrop = DEF_RIB_DROP;
        ribRadius = DEF_RIB_RADIUS;
        ribProfile = DEF_RIB_PROFILE;
        ribSeg = DEF_RIB_SEG;
        branchGravity = DEF_BRANCH_GRAVITY;
        branchWindDir = DEF_BRANCH_WIND_DIR;
        branchWind = DEF_BRANCH_WIND;
        branchWindGain = DEF_BRANCH_WIND_GAIN;
        branchLightAzim = DEF_BRANCH_LIGHT_AZIM;
        branchLightElev = DEF_BRANCH_LIGHT_ELEV;
        branchPhoto = DEF_BRANCH_PHOTO;
        branchShade = DEF_BRANCH_SHADE;

        // 逐点半径与沿路径自转
        rollTurns = 0f;
        perPointRadius = false;
        pointParams.clear();
        chainClampedHint = false;

        lastGizmoHash = 0;   // 参数全变了，网格与线框缓存都要重算
    }

    /**
     * 编码逐点半径为 {@code "覆盖,半径;覆盖,半径;…"}；**没有任何覆盖点时返回 null**（不写字段）。
     *
     * <p>之所以要"没有覆盖就不写"：{@link ToolPresetWidget} 是对 {@code writeSettings} 产出的
     * **整个 CompoundTag 做全字段哈希**来判断"当前参数是否还等于所选预设"的，无条件写新 key
     * 会让用户所有已存预设立刻被判为"已修改"（activePreset 掉到 -1）。默认状态下不写任何
     * 字段，产出的 tag 就与加入本功能前逐字段相同。
     */
    private String encodePointParams() {
        if (!perPointRadius || pointParams.isEmpty()) return null;
        boolean any = false;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pointParams.size(); i++) {
            PointParam p = pointParams.get(i);
            if (i > 0) sb.append(';');
            // 管径通道的三段放在前面，盘绕通道接在后面 —— 这样早期只写了三段的存档
            // 仍能正确解析（缺的后三段退回默认值）。
            sb.append(p.radius.override ? '1' : '0').append(',')
              .append(p.radius.value).append(',')
              .append(p.radius.easing).append(',')
              .append(p.coil.override ? '1' : '0').append(',')
              .append(p.coil.value).append(',')
              .append(p.coil.easing);
            if (p.radius.override || p.coil.override) any = true;
        }
        return any ? sb.toString() : null;
    }

    /** 解析逐点通道；格式非法时静默跳过该项，坏存档不会崩。兼容早期只有三段的格式。 */
    private void decodePointParams(String s) {
        pointParams.clear();
        perPointRadius = false;
        if (s == null || s.isEmpty()) return;
        for (String part : s.split(";")) {
            String[] kv = part.split(",");
            if (kv.length < 3) continue;
            PointParam p = new PointParam();
            try {
                p.radius.override = "1".equals(kv[0].trim());
                p.radius.value = Float.parseFloat(kv[1].trim());
                p.radius.easing = Integer.parseInt(kv[2].trim());
                if (kv.length >= 6) {
                    p.coil.override = "1".equals(kv[3].trim());
                    p.coil.value = Float.parseFloat(kv[4].trim());
                    p.coil.easing = Integer.parseInt(kv[5].trim());
                }
            } catch (NumberFormatException e) {
                continue;
            }
            p.radius.easing = clampInt(p.radius.easing, 0, EASING_COUNT - 1);
            p.coil.easing = clampInt(p.coil.easing, 0, EASING_COUNT - 1);
            pointParams.add(p);
        }
        perPointRadius = pointParams.stream().anyMatch(p -> p.radius.override || p.coil.override);
        syncPointParamDefaults();   // 未覆盖的通道跟随当前全局值
    }

    // ---- 截面类参数 ----
    /** 多边形 / 星形的边(角)数。 */
    private int profileSides = DEF_PROFILE_SIDES;
    /** 星形内径比(0.1~0.9)。 */
    private float starInner = DEF_STAR_INNER;

    // ---- 盘绕类参数(弹簧 / 麻花) ----
    /** 母线绕路径轴线的盘绕半径。 */
    private float coilRadius = DEF_COIL_RADIUS;
    /** 螺距：沿路径前进多少格绕一圈。 */
    private float coilPitch = DEF_COIL_PITCH;

    // ---- 环串类参数(锁链) ----
    /** 环的线径(构成环的那根管的半径)。 */
    private float chainWire = DEF_CHAIN_WIRE;
    /** 相邻环的间距；小于环长即形成穿插相扣。 */
    private float chainSpacing = DEF_CHAIN_SPACING;
    /** 环的长宽比(长轴 / 短轴)。 */
    private float chainAspect = DEF_CHAIN_ASPECT;
    /** 相邻环的交错角(度)。 */
    private int chainTilt = DEF_CHAIN_TILT;

    // ---- 树枝造型参数 ----
    /** 侧枝沿主干的间距。 */
    private float branchSpacing = DEF_BRANCH_SPACING;
    /** 分叉层数(0 = 只有主干)。 */
    private int branchDepth = DEF_BRANCH_DEPTH;
    /** 侧枝相对主干的张开角度(度)。 */
    private float branchAngle = DEF_BRANCH_ANGLE;
    /** 侧枝长度相对间距的倍率。 */
    private float branchLength = DEF_BRANCH_LENGTH;
    /** 每分一层,半径乘以该倍率。 */
    private float branchTaper = DEF_BRANCH_TAPER;
    /** 方向随机漂移强度(0 = 完全规整)。 */
    private float branchJitter = DEF_BRANCH_JITTER;

    // ---- 羽毛 / 蕨叶参数 ----
    /** 羽支沿羽轴的间距。 */
    private float featherSpacing = DEF_FEATHER_SPACING;
    /** 羽支相对羽轴的倾角(度)。 */
    private float featherAngle = DEF_FEATHER_ANGLE;
    /** 羽支长度相对间距的倍率。 */
    private float featherLength = DEF_FEATHER_LENGTH;
    /** 羽支粗细相对羽轴的比例。 */
    private float featherTaper = DEF_FEATHER_TAPER;
    /** 羽片轮廓强度(0 = 两侧等长的梳子, 1 = 两端收尖的羽片)。 */
    private float featherProfile = DEF_FEATHER_PROFILE;

    // ---- 结节参数 ----
    /** 节间距。 */
    private float nodedPitch = DEF_NODED_PITCH;
    /** 节强度(鼓起的幅度)。 */
    private float nodedStrength = DEF_NODED_STRENGTH;
    /** 单侧偏向(0 = 全周鼓起=竹节, 1 = 单侧鼓出=脊椎)。 */
    private float nodedBias = DEF_NODED_BIAS;
    /** 节的宽窄(占空比)。 */
    private float nodedDuty = DEF_NODED_DUTY;
    /** 单侧偏移的方向(绕路径的角度,度)。 */
    private float nodedOffsetAngle = DEF_NODED_OFFSET_ANGLE;
    /** 竹竿锥度(从根部到梢部收细的比例)。 */
    private float nodedTaper = DEF_NODED_TAPER;

    // ---- 鳍管参数 ----
    /** 调制幅度(0 = 普通管)。 */
    private float finAmp = DEF_FIN_AMP;
    /** 瓣/板/齿的数量。 */
    private int finLobes = DEF_FIN_LOBES;
    /** 波形: 0=余弦瓣 1=半波(鳍) 2=方波(齿)。 */
    private int finWave = DEF_FIN_WAVE;
    /** 螺旋度: 每格相位转多少度(0 = 直鳍)。 */
    private float finTwist = DEF_FIN_TWIST;

    // ---- 肋骨参数 ----
    /** 肋骨沿脊柱的间距。 */
    private float ribSpacing = DEF_RIB_SPACING;
    /** 肋骨伸出长度。 */
    private float ribRun = DEF_RIB_RUN;
    /** 肋骨末端下沉高度。 */
    private float ribDrop = DEF_RIB_DROP;
    /** 肋骨粗细。 */
    private float ribRadius = DEF_RIB_RADIUS;
    /** 张开曲线(0 = 各肋等长, 1 = 中段最长两端收短)。 */
    private float ribProfile = DEF_RIB_PROFILE;
    /** 每根肋的采样段数。 */
    private int ribSeg = DEF_RIB_SEG;

    // ---- 树枝的自然因素 ----
    /** 重力强度：正 = 枝条下垂(垂柳)，负 = 向上挺立(白杨)，0 = 无重力。 */
    private float branchGravity = DEF_BRANCH_GRAVITY;
    /** 风向(水平方位角，度)。 */
    private float branchWindDir = DEF_BRANCH_WIND_DIR;
    /** 风力：枝条顺风偏移的强度。 */
    private float branchWind = DEF_BRANCH_WIND;
    /** 风力随高度增强(0 = 各高度均匀，1 = 顶部风力约为根部两倍)。 */
    private float branchWindGain = DEF_BRANCH_WIND_GAIN;
    /** 光源方位角(度)。 */
    private float branchLightAzim = DEF_BRANCH_LIGHT_AZIM;
    /** 光源高度角(度，90 = 正上方)。 */
    private float branchLightElev = DEF_BRANCH_LIGHT_ELEV;
    /** 向光性：枝条朝光源偏转的强度。 */
    private float branchPhoto = DEF_BRANCH_PHOTO;
    /** 背光稀疏：背光侧枝条长度衰减(0 = 不衰减)。 */
    private float branchShade = DEF_BRANCH_SHADE;

    /**
     * 把存储值钳到滑块的显示范围内。
     *
     * <p>必须做：同一个参数字段会被多个造型复用（例如 {@code profileSides} 在 POLYGON 的
     * 范围是 3..16、在 STAR 是 3..12），从 POLYGON 切到 STAR 时存储值可能越界，而 ImGui 的
     * {@code SliderScalar} 对 {@code v < v_min || v > v_max} 会直接 IM_ASSERT 中断。
     */
    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** 该模式是否是"逐段"采样（相邻两点各成一段，不穿过中间控制点）。 */
    private static boolean isSegmentMode(Mode m) {
        return m == Mode.BRESENHAM || m == Mode.CATENARY;
    }

    /** 当前模式所需的最少控制点数。 */
    private int minControlPoints() {
        return isSegmentMode(mode) ? 2 : 3;
    }

    /** 模式的本地化名称（下拉框与调试信息共用）。 */
    private static String modeName(Mode m) {
        return switch (m) {
            case BRESENHAM -> I18n.get("tool.line.mode_bresenham");
            case CATMULL_ROM -> I18n.get("tool.line.mode_catmull_rom");
            case BEZIER -> I18n.get("tool.line.mode_bezier");
            case CATENARY -> I18n.get("tool.line.mode_catenary");
        };
    }

    /** 缓动类型的本地化名称。 */
    private static String easingName(int t) {
        return switch (t) {
            case 1 -> I18n.get("tool.line.ease_in");
            case 2 -> I18n.get("tool.line.ease_out");
            case 3 -> I18n.get("tool.line.ease_in_out");
            case 4 -> I18n.get("tool.line.ease_in_cubic");
            case 5 -> I18n.get("tool.line.ease_out_cubic");
            default -> I18n.get("tool.line.ease_linear");
        };
    }

    /** 鳍管的波形名称（一个下拉换一族造型）。 */
    private static String finWaveName(int w) {
        return switch (w) {
            case 1 -> I18n.get("tool.line.fin_wave_half");
            case 2 -> I18n.get("tool.line.fin_wave_square");
            default -> I18n.get("tool.line.fin_wave_cos");
        };
    }

    /** 造型的本地化名称。 */
    private static String styleName(Style s) {
        return switch (s) {
            case TUBE -> I18n.get("tool.line.style_tube");
            case SQUARE -> I18n.get("tool.line.style_square");
            case POLYGON -> I18n.get("tool.line.style_polygon");
            case STAR -> I18n.get("tool.line.style_star");
            case SPRING -> I18n.get("tool.line.style_spring");
            case TWIST -> I18n.get("tool.line.style_twist");
            case CHAIN -> I18n.get("tool.line.style_chain");
            case BRANCH -> I18n.get("tool.line.style_branch");
            case FEATHER -> I18n.get("tool.line.style_feather");
            case NODED -> I18n.get("tool.line.style_noded");
            case FINNED -> I18n.get("tool.line.style_finned");
            case RIBCAGE -> I18n.get("tool.line.style_ribcage");
        };
    }
    private final ToolPresetWidget presetWidget = new ToolPresetWidget("linetool",
        tag -> { loadSettings(tag); },
        () -> { CompoundTag tag = new CompoundTag(); writeSettings(tag); return tag; });

    public LineTool(char iconChar) {
        super(iconChar);
    }

    @Override public String name() { return I18n.get("tool.line.name"); }

    @Override public void writeSettings(CompoundTag tag) {
        writeCommonSettings(tag);
        tag.putFloat("tubeRadius", tubeRadius);
        tag.putInt("subdivLevel", subdivLevel);
        // 模式与数学曲线参数一并持久化（此前没存 mode，预设/存档切换后总是回到默认模式）。
        // 存 name() 而不是 ordinal()：以后在枚举里插入新模式也不会让旧存档错位。
        tag.putString("mode", mode.name());
        tag.putFloat("curveSlack", curveSlack);
        // 路径放样：造型与全部造型参数（同样用 name() 存造型，避免枚举插入导致错位）
        tag.putString("style", style.name());
        tag.putInt("profileSides", profileSides);
        tag.putFloat("starInner", starInner);
        tag.putFloat("coilRadius", coilRadius);
        tag.putFloat("coilPitch", coilPitch);
        tag.putFloat("chainWire", chainWire);
        tag.putFloat("chainSpacing", chainSpacing);
        tag.putFloat("chainAspect", chainAspect);
        tag.putInt("chainTilt", chainTilt);
        // 树枝造型（追加在末尾，不改动任何既有 key 的名称/类型/顺序）
        tag.putFloat("branchSpacing", branchSpacing);
        tag.putInt("branchDepth", branchDepth);
        tag.putFloat("branchAngle", branchAngle);
        tag.putFloat("branchLength", branchLength);
        tag.putFloat("branchTaper", branchTaper);
        tag.putFloat("branchJitter", branchJitter);
        tag.putFloat("featherSpacing", featherSpacing);
        tag.putFloat("featherAngle", featherAngle);
        tag.putFloat("featherLength", featherLength);
        tag.putFloat("featherTaper", featherTaper);
        tag.putFloat("featherProfile", featherProfile);
        tag.putFloat("nodedPitch", nodedPitch);
        tag.putFloat("nodedStrength", nodedStrength);
        tag.putFloat("nodedBias", nodedBias);
        tag.putFloat("nodedDuty", nodedDuty);
        tag.putFloat("nodedOffsetAngle", nodedOffsetAngle);
        tag.putFloat("nodedTaper", nodedTaper);
        tag.putFloat("finAmp", finAmp);
        tag.putInt("finLobes", finLobes);
        tag.putInt("finWave", finWave);
        tag.putFloat("finTwist", finTwist);
        tag.putFloat("ribSpacing", ribSpacing);
        tag.putFloat("ribRun", ribRun);
        tag.putFloat("ribDrop", ribDrop);
        tag.putFloat("ribRadius", ribRadius);
        tag.putFloat("ribProfile", ribProfile);
        tag.putInt("ribSeg", ribSeg);
        tag.putFloat("branchGravity", branchGravity);
        tag.putFloat("branchWindDir", branchWindDir);
        tag.putFloat("branchWind", branchWind);
        tag.putFloat("branchWindGain", branchWindGain);
        tag.putFloat("branchLightAzim", branchLightAzim);
        tag.putFloat("branchLightElev", branchLightElev);
        tag.putFloat("branchPhoto", branchPhoto);
        tag.putFloat("branchShade", branchShade);
        // 沿路径自转：只在非默认值时写入（理由同 encodePointParams —— 无条件写新 key
        // 会让 ToolPresetWidget 把用户所有已存预设判定为"已修改"）
        if (Math.abs(rollTurns) > 1e-6f) tag.putFloat("rollTurns", rollTurns);
        // 逐点半径（仅在确实存在覆盖点时写入；见 encodePointParams 的说明）
        String ppr = encodePointParams();
        if (ppr != null) tag.putString("ppr", ppr);
    }
    @Override public void loadSettings(CompoundTag tag) {
        loadCommonSettings(tag);
        tubeRadius = tag.getFloatOr("tubeRadius", DEF_TUBE_RADIUS);
        subdivLevel = tag.getIntOr("subdivLevel", DEF_SUBDIV);
        // 按名字解析模式；未知/空值回退默认，坏数据不会崩
        String modeKey = tag.getStringOr("mode", DEF_MODE.name());
        mode = DEF_MODE;
        for (Mode m : Mode.values()) {
            if (m.name().equals(modeKey)) { mode = m; break; }
        }
        curveSlack = tag.getFloatOr("curveSlack", DEF_SLACK);
        // 造型与造型参数（未知造型名回退 TUBE）
        String styleKey = tag.getStringOr("style", DEF_STYLE.name());
        style = DEF_STYLE;
        for (Style s : Style.values()) {
            if (s.name().equals(styleKey)) { style = s; break; }
        }
        profileSides = tag.getIntOr("profileSides", DEF_PROFILE_SIDES);
        starInner = tag.getFloatOr("starInner", DEF_STAR_INNER);
        coilRadius = tag.getFloatOr("coilRadius", DEF_COIL_RADIUS);
        coilPitch = tag.getFloatOr("coilPitch", DEF_COIL_PITCH);
        chainWire = tag.getFloatOr("chainWire", DEF_CHAIN_WIRE);
        chainSpacing = tag.getFloatOr("chainSpacing", DEF_CHAIN_SPACING);
        chainAspect = tag.getFloatOr("chainAspect", DEF_CHAIN_ASPECT);
        chainTilt = tag.getIntOr("chainTilt", DEF_CHAIN_TILT);
        branchSpacing = tag.getFloatOr("branchSpacing", DEF_BRANCH_SPACING);
        branchDepth = tag.getIntOr("branchDepth", DEF_BRANCH_DEPTH);
        branchAngle = tag.getFloatOr("branchAngle", DEF_BRANCH_ANGLE);
        branchLength = tag.getFloatOr("branchLength", DEF_BRANCH_LENGTH);
        branchTaper = tag.getFloatOr("branchTaper", DEF_BRANCH_TAPER);
        branchJitter = tag.getFloatOr("branchJitter", DEF_BRANCH_JITTER);
        featherSpacing = tag.getFloatOr("featherSpacing", DEF_FEATHER_SPACING);
        featherAngle = tag.getFloatOr("featherAngle", DEF_FEATHER_ANGLE);
        featherLength = tag.getFloatOr("featherLength", DEF_FEATHER_LENGTH);
        featherTaper = tag.getFloatOr("featherTaper", DEF_FEATHER_TAPER);
        featherProfile = tag.getFloatOr("featherProfile", DEF_FEATHER_PROFILE);
        nodedPitch = tag.getFloatOr("nodedPitch", DEF_NODED_PITCH);
        nodedStrength = tag.getFloatOr("nodedStrength", DEF_NODED_STRENGTH);
        nodedBias = tag.getFloatOr("nodedBias", DEF_NODED_BIAS);
        nodedDuty = tag.getFloatOr("nodedDuty", DEF_NODED_DUTY);
        nodedOffsetAngle = tag.getFloatOr("nodedOffsetAngle", DEF_NODED_OFFSET_ANGLE);
        nodedTaper = tag.getFloatOr("nodedTaper", DEF_NODED_TAPER);
        finAmp = tag.getFloatOr("finAmp", DEF_FIN_AMP);
        finLobes = tag.getIntOr("finLobes", DEF_FIN_LOBES);
        finWave = tag.getIntOr("finWave", DEF_FIN_WAVE);
        finTwist = tag.getFloatOr("finTwist", DEF_FIN_TWIST);
        ribSpacing = tag.getFloatOr("ribSpacing", DEF_RIB_SPACING);
        ribRun = tag.getFloatOr("ribRun", DEF_RIB_RUN);
        ribDrop = tag.getFloatOr("ribDrop", DEF_RIB_DROP);
        ribRadius = tag.getFloatOr("ribRadius", DEF_RIB_RADIUS);
        ribProfile = tag.getFloatOr("ribProfile", DEF_RIB_PROFILE);
        ribSeg = tag.getIntOr("ribSeg", DEF_RIB_SEG);
        branchGravity = tag.getFloatOr("branchGravity", DEF_BRANCH_GRAVITY);
        branchWindDir = tag.getFloatOr("branchWindDir", DEF_BRANCH_WIND_DIR);
        branchWind = tag.getFloatOr("branchWind", DEF_BRANCH_WIND);
        branchWindGain = tag.getFloatOr("branchWindGain", DEF_BRANCH_WIND_GAIN);
        branchLightAzim = tag.getFloatOr("branchLightAzim", DEF_BRANCH_LIGHT_AZIM);
        branchLightElev = tag.getFloatOr("branchLightElev", DEF_BRANCH_LIGHT_ELEV);
        branchPhoto = tag.getFloatOr("branchPhoto", DEF_BRANCH_PHOTO);
        branchShade = tag.getFloatOr("branchShade", DEF_BRANCH_SHADE);
        rollTurns = tag.getFloatOr("rollTurns", 0f);
        decodePointParams(tag.getStringOr("ppr", ""));
        lastGizmoHash = 0;   // 模式/造型变了，线框缓存必须重算
    }

    @Override
    public void render(AxiomWorldRenderContext ctx) {
        gizmoList.updateGizmos(ctx);
        gizmoList.renderGizmos(ctx);
        drawWireframe(ctx);
        var hit = Tool.raycastBlock();
        if (hit != null) Tool.renderRaycastOverlay(ctx, hit);
    }

    private void drawWireframe(AxiomWorldRenderContext ctx) {
        computeMesh();
        if (cachedFaces == null || cachedVertices == null) return;

        Set<Long> edges = allPairsEdges();
        if (edges == null) return;

        float lw = com.morescript.ide.MoreScriptConfig.getWireframeLineWidth();
        float r = com.morescript.ide.MoreScriptConfig.getWireColorR();
        float g = com.morescript.ide.MoreScriptConfig.getWireColorG();
        float b = com.morescript.ide.MoreScriptConfig.getWireColorB();
        float ir = com.morescript.ide.MoreScriptConfig.getWireInactiveR();
        float ig = com.morescript.ide.MoreScriptConfig.getWireInactiveG();
        float ib = com.morescript.ide.MoreScriptConfig.getWireInactiveB();
        WireframeUtils.renderThickEdges(ctx, cachedVertices, edges, r, g, b, ir, ig, ib, 0.35f, lw,
            com.morescript.ide.MoreScriptConfig.isWireframeCrossLines(),
            com.morescript.ide.MoreScriptConfig.isWireframeRainbow(),
            com.morescript.ide.MoreScriptConfig.isRainbowPerEdge(),
            com.morescript.ide.MoreScriptConfig.getRainbowSpeed());
    }

    private void computeMesh() {
        int hash = hash();
        if (hash == lastGizmoHash && cachedFaces != null) return;
        // 拖动 / gizmo 插值 / 拖参数滑块时 hash 每帧变化：限频重建，避免大网格每帧全量重算
        if (!meshThrottle.allow()) return;
        lastGizmoHash = hash;

        var gizmos = gizmoList.getGizmos();
        int minPts = minControlPoints();
        if (gizmos.size() < minPts) { cachedVertices = null; cachedFaces = null; return; }

        List<Vec3> curve = sampleCurve(gizmos);
        if (curve.size() < 2) { cachedVertices = null; cachedFaces = null; return; }

        switch (style) {
            case SPRING -> buildCoil(curve, 1);
            case TWIST -> buildCoil(curve, 2);
            case CHAIN -> buildChain(curve);
            case BRANCH -> buildBranch(curve);
            case FEATHER -> buildFeather(curve);
            case NODED -> buildNoded(curve);
            case FINNED -> buildFinned(curve);
            case RIBCAGE -> buildRibcage(curve);
            case TUBE, SQUARE, POLYGON, STAR -> buildSwept(curve);
        }

        // 统一后处理：焊接重合顶点 + 剔除退化面，让体素化的射线奇偶判定更可靠。
        // 放在这里而不是各 build* 内部，是为了对全部造型一致生效（含弹簧/麻花在极端
        // 参数下相邻截面几乎重合的情况）。
        if (cachedVertices != null && cachedFaces != null) {
            List<Point3d> vs = new ArrayList<>(java.util.Arrays.asList(cachedVertices));
            List<int[]> fs = new ArrayList<>(java.util.Arrays.asList(cachedFaces));
            weldAndClean(vs, fs);
            cachedVertices = vs.toArray(new Point3d[0]);
            cachedFaces = fs.toArray(new int[0][]);
        }
    }

    /**
     * 截面类造型：沿曲线扫掠一个平面截面（管 / 方管 / 多边形管 / 星形管）。
     *
     * <p>TUBE 时截面为 8 点圆、顶点坐标表达式与加入路径放样之前**逐字相同**，
     * 保证默认造型的网格不发生任何变化。
     */
    private void buildSwept(List<Vec3> curve) {
        double[][] prof = profilePoints();
        List<Point3d> verts = new ArrayList<>();
        List<int[]> faces = new ArrayList<>();
        // 逐点半径：总开关关闭或无覆盖点时 computeRadii 会返回全程全局半径，
        // 数值与旧的"直接传 tubeRadius"逐位相同，所以默认行为不变。
        double[] radii = computeRadii(curve);
        // transport=false：与加入路径放样前的固定参考向量框架逐字一致
        sweepTube(curve, prof.length, radii, prof, false, rollTurns, verts, faces);
        cachedVertices = verts.toArray(new Point3d[0]);
        cachedFaces = faces.toArray(new int[0][]);
    }

    /** 方形截面的半边长：取 √0.5，使方管与同半径圆管的外接尺度一致。 */
    private static final double SQ = Math.sqrt(0.5);

    /**
     * 通用管体扫掠：把一条中心线扫成管，结果**追加**进 verts / faces。
     *
     * <p>三类造型共用：截面类扫掠用户曲线；盘绕类扫掠螺旋中心线；环串类扫掠椭圆环中心线。
     *
     * @param transport {@code true} 用平行传输框架 —— 螺旋线与圆环的切线变化剧烈，
     *                  固定参考向量在切线接近竖直时会跳变；{@code false} 用固定参考向量，
     *                  TUBE 等截面类走这条，保证默认造型的输出与加入本功能前逐字一致。
     */
    /**
     * 由切线取一个垂直于它的单位向量，作为截面框架的起始基准。
     *
     * <p><b>为什么要连续过渡</b>：完全竖直的切线 {@code t×Y ≡ 0} 无法定出框架，只能改用
     * {@code t×Z}；但若在某个阈值处**硬切换**参考向量，两支给出的方向互相垂直
     * （{@code (t×Y)·(t×Z) ≈ 0}），截面朝向会突跳近 90°~175° —— 连接四边形变成蝴蝶结、
     * 管面折叠自交，而体素化的射线奇偶判定在自交区失效，表现就是"接缝/尖锐处被剔掉一块"。
     *
     * <p>做法：参考向量取 {@code ref = (0, 1−w, w)}，w 由 {@code |t.y|} 在极窄过渡带内用
     * smoothstep 从 0 平滑到 1。于是 {@code n = t×ref} 连续变化、长度 ≥ w 不会退化；
     * 而 {@code |t.y|} 低于过渡带下界时 w = 0，结果与旧的"直接用 Y"**逐位相同**。
     *
     * <p>过渡带取 {@code [0.99995, 0.999999]}：下界正对应旧代码的 {@code |t×Y| < 0.01}
     * 阈值，因此除极窄的竖直锥以外，所有既有网格都不受影响。
     */
    private static Vec3 frameSeed(Vec3 t) {
        double ay = Math.abs(t.y);
        double w = 0.0;
        if (ay > 0.99995) {
            double x = Math.min(1.0, (ay - 0.99995) / (0.999999 - 0.99995));
            w = x * x * (3.0 - 2.0 * x);                 // smoothstep
        }
        Vec3 n = t.cross(new Vec3(0, 1.0 - w, w));
        if (n.length() < 1e-5) n = t.cross(new Vec3(0, 0, 1));
        if (n.length() < 1e-5) n = t.cross(new Vec3(1, 0, 0));
        return n.normalize();
    }

    /**
     * 角向调制（T2）：让截面半径**随角度**做周期变化，而不只是整体缩放。
     *
     * <p>这与「结节」的"沿轴"调制是**正交**的两条轴。现在 9 种造型里角向轴只被用来
     * "整体自转"，从来没有用来改变截面形状本身 —— 所以这根轴能解锁一整片空间：
     * 背鳍、散热片、齿轮、螺旋叶片、棱柱、沟槽，都是"从轴线辐射出薄结构"，
     * 纯轴对称调制做不出来。
     *
     * <p>数学形式 {@code r(θ) = R · (1 + amp · g(lobes·θ + drift·s))}。
     * {@code drift} 是相位随弧长的漂移：为 0 时是"直鳍"，不为 0 就成了
     * **麻花鳍 / 螺旋叶片 / 螺旋桨** —— 一项改动换五种造型。
     */
    private static final class RadialMod {
        /** 调制幅度（0 = 不调制，完全退化为普通管）。 */
        double amp = 0.0;
        /** 瓣数 / 板数 / 齿数。 */
        int lobes = 6;
        /** 相位漂移：每单位弧长转多少弧度（0 = 直，非 0 = 螺旋）。 */
        double drift = 0.0;
        /** 波形：0 = 余弦瓣（圆润），1 = 半波（薄板/鳍），2 = 方波（齿/齿轮）。 */
        int wave = 0;
    }

    /** 角向调制的波形取值，返回 0~1 的周期函数。 */
    private static double radialWave(RadialMod m, double angle) {
        double c = Math.cos(m.lobes * angle);
        return switch (m.wave) {
            case 1 -> Math.max(0.0, c);                    // 半波：只在一侧鼓出 → 薄板 / 鳍
            case 2 -> c >= 0.0 ? 1.0 : 0.0;                // 方波：齿 → 齿轮 / 链轮
            default -> 0.5 + 0.5 * c;                      // 余弦：圆润的瓣 → 棱柱 / 沟槽
        };
    }

    /** 恒定半径版本：等价于"逐点半径全相等"，供盘绕类等沿用原有调用方式。 */
    private static void sweepTube(List<Vec3> center, int crossSec, double radius, double[][] prof,
                                  boolean transport, List<Point3d> verts, List<int[]> faces) {
        double[] radii = new double[center.size()];
        java.util.Arrays.fill(radii, radius);
        sweepTube(center, crossSec, radii, prof, transport, 0.0, null, verts, faces);
    }

    /**
     * 逐点半径 + 沿路径自转版本。
     *
     * @param radii     与 {@code center} 等长的逐点半径
     * @param rollTurns 沿整条路径额外自转的圈数（0 = 不自转）
     */
    private static void sweepTube(List<Vec3> center, int crossSec, double[] radii, double[][] prof,
                                  boolean transport, double rollTurns,
                                  List<Point3d> verts, List<int[]> faces) {
        sweepTube(center, crossSec, radii, prof, transport, rollTurns, null, verts, faces);
    }

    /**
     * 完整版本：逐点半径 + 自转 + **角向调制（T2）**。
     *
     * @param radialMod 角向调制；{@code null} 或 {@code amp == 0} 时与不带调制完全等价
     */
    private static void sweepTube(List<Vec3> center, int crossSec, double[] radii, double[][] prof,
                                  boolean transport, double rollTurns, RadialMod radialMod,
                                  List<Point3d> verts, List<int[]> faces) {
        int base = verts.size();
        Vec3 prevN = null;

        // 角向调制的相位漂移需要"当前弧长"，只在真的用到漂移时才预计算
        double[] along = null;
        if (radialMod != null && radialMod.amp > 1e-9 && Math.abs(radialMod.drift) > 1e-12) {
            along = new double[center.size()];
            for (int i = 1; i < center.size(); i++) {
                along[i] = along[i - 1] + center.get(i).distanceTo(center.get(i - 1));
            }
        }

        for (int i = 0; i < center.size(); i++) {
            Vec3 p = center.get(i);
            double radius = radii[Math.min(i, radii.length - 1)];
            Vec3 t = CurveMath.tangent(center, i);
            if (t.length() < 1e-5) t = new Vec3(0, 1, 0);
            t = t.normalize();

            Vec3 n;
            if (!transport || prevN == null) {
                n = frameSeed(t);
            } else {
                n = prevN.subtract(t.scale(prevN.dot(t)));
                if (n.length() < 1e-5) n = frameSeed(t);   // 急转导致传输退化：重启
            }
            n = n.normalize();
            Vec3 bn = t.cross(n).normalize();
            if (transport) prevN = n;

            // 沿路径额外自转：在 {n, bn} 平面内再旋转一个与进度成正比的角。
            // 只有非圆截面（方管/多边形/星形）看得出效果，圆管旋转后与原样重合。
            if (Math.abs(rollTurns) > 1e-9 && center.size() > 1) {
                double ang = 2.0 * Math.PI * rollTurns * i / (center.size() - 1);
                double ca = Math.cos(ang), sa = Math.sin(ang);
                Vec3 nr = n.scale(ca).add(bn.scale(sa));
                bn = n.scale(-sa).add(bn.scale(ca));
                n = nr;
            }

            for (int j = 0; j < crossSec; j++) {
                double cu = prof[j][0], cv = prof[j][1];
                double rj = radius;
                // 角向调制（T2）：按该截面点在截面内的极角做周期调制。
                // amp = 0 时这段完全不执行，与不带调制逐位相同。
                if (radialMod != null && radialMod.amp > 1e-9) {
                    double th = Math.atan2(cv, cu);
                    double phase = th + (along != null ? radialMod.drift * along[i] : 0.0);
                    rj *= 1.0 + radialMod.amp * radialWave(radialMod, phase);
                }
                double ox = p.x + rj * (cu * n.x + cv * bn.x);
                double oy = p.y + rj * (cu * n.y + cv * bn.y);
                double oz = p.z + rj * (cu * n.z + cv * bn.z);
                verts.add(new Point3d(ox, oy, oz));
            }
        }
        for (int i = 0; i < center.size() - 1; i++) {
            for (int j = 0; j < crossSec; j++) {
                int v00 = base + i * crossSec + j;
                int v10 = base + (i + 1) * crossSec + j;
                int v11 = base + (i + 1) * crossSec + (j + 1) % crossSec;
                int v01 = base + i * crossSec + (j + 1) % crossSec;
                faces.add(new int[]{v00, v10, v11});
                faces.add(new int[]{v00, v11, v01});
            }
        }
        // 两端端盖：用**扇形**真正封闭。
        //
        // 原来是 faces.add({a, b, a}) —— 三个下标里两个相同，属零面积三角形，等于根本没有
        // 端盖，而且还会被末尾的 weldAndClean 当作退化面整批剔除。于是管体两端一直是**开口
        // 曲面**：体素化用 56 点采样 + 2-of-3 多数表决，射线若从开口逃逸则该轴投"外"；
        // 当切线在三个轴上都有正分量（例如 45° 斜管）时端部三票全失 ⇒ 判 AIR ⇒ 端部缺块。
        //
        // 扇形封口不需要新增顶点，直接复用首/末环的截面点。
        int first = base, last = base + (center.size() - 1) * crossSec;
        for (int j = 0; j < crossSec; j++) {
            int j2 = (j + 1) % crossSec;
            faces.add(new int[]{first, first + j, first + j2});   // 起点端盖
            faces.add(new int[]{last, last + j2, last + j});      // 终点端盖（反向绕序）
        }
    }

    // ==================== 网格后处理：顶点焊接 + 退化面剔除 ====================

    /** 焊接距离阈值：远小于一个方块，不会误合并本该分开的顶点。 */
    private static final double WELD_EPS = 1e-4;

    /**
     * 链环数量上限。
     *
     * <p>每环 144 顶点 / 288 三角，而线框渲染会把每条边展开成 12 个顶点且每帧重建 ——
     * 环数失控（长路径 + 小间距可达数千环）会把渲染线程拖死。超限时按比例放大环间距。
     */
    private static final int MAX_CHAIN_LINKS = 2000;

    /** 本次链环生成是否因上限而放大了间距（供 UI 提示，避免用户困惑"链子为什么变疏"）。 */
    private boolean chainClampedHint = false;

    /**
     * 顶点焊接 + 退化面剔除（对**全部造型**生效）。
     *
     * <p>把距离小于 {@link #WELD_EPS} 的顶点合并为一个，并丢弃合并后出现重复下标的
     * 三角形 —— 焊接必然制造零面积面，不剔除反而引入新的退化。
     *
     * <p><b>为什么需要</b>：体素化的内点判定是"射线穿越次数的奇偶"。若同一位置存在
     * 多个重合顶点，射线可能在那里被算成穿越两次或零次，奇偶性翻转 → 该处被判成外部
     * → 表现为**空洞 / 残缺**。网格越接近流形，这个判定就越可靠。
     *
     * <p>用栅格哈希分桶做近邻查询，避免 O(n²)（环串造型可有数万顶点）。
     */
    private static void weldAndClean(List<Point3d> verts, List<int[]> faces) {
        if (verts.size() < 3 || faces.isEmpty()) return;
        double eps2 = WELD_EPS * WELD_EPS;
        double inv = 1.0 / WELD_EPS;
        java.util.HashMap<Long, List<Integer>> buckets = new java.util.HashMap<>();
        int[] remap = new int[verts.size()];
        List<Point3d> out = new ArrayList<>(verts.size());

        for (int i = 0; i < verts.size(); i++) {
            Point3d p = verts.get(i);
            long bx = (long) Math.floor(p.x * inv);
            long by = (long) Math.floor(p.y * inv);
            long bz = (long) Math.floor(p.z * inv);
            int found = -1;
            // 检查 27 个邻桶：点靠近桶边界时，真正的近邻可能落在相邻桶里
            search:
            for (long dx = -1; dx <= 1; dx++) {
                for (long dy = -1; dy <= 1; dy++) {
                    for (long dz = -1; dz <= 1; dz++) {
                        List<Integer> b = buckets.get(weldKey(bx + dx, by + dy, bz + dz));
                        if (b == null) continue;
                        for (int idx : b) {
                            Point3d q = out.get(idx);
                            double ex = q.x - p.x, ey = q.y - p.y, ez = q.z - p.z;
                            if (ex * ex + ey * ey + ez * ez <= eps2) { found = idx; break search; }
                        }
                    }
                }
            }
            if (found >= 0) {
                remap[i] = found;
            } else {
                int ni = out.size();
                out.add(new Point3d(p.x, p.y, p.z));
                remap[i] = ni;
                buckets.computeIfAbsent(weldKey(bx, by, bz), k -> new ArrayList<>()).add(ni);
            }
        }

        List<int[]> kept = new ArrayList<>(faces.size());
        for (int[] f : faces) {
            int a = remap[f[0]], b = remap[f[1]], c = remap[f[2]];
            if (a == b || b == c || a == c) continue;   // 焊接后的零面积面
            kept.add(new int[]{a, b, c});
        }
        verts.clear();
        verts.addAll(out);
        faces.clear();
        faces.addAll(kept);
    }

    /** 空间哈希键（异或混合；碰撞只会多比较几个点，不影响正确性）。 */
    private static long weldKey(long x, long y, long z) {
        return (x * 73856093L) ^ (y * 19349663L) ^ (z * 83492791L);
    }

    /**
     * 截面轮廓点集（单位尺度，使用时乘 {@link #tubeRadius}）。
     *
     * <p>TUBE 返回 8 点圆 —— 与加入本功能前的 {@code j * 2π / 8} 完全一致。
     */
    private double[][] profilePoints() {
        return switch (style) {
            case SQUARE -> new double[][]{
                {SQ, SQ}, {-SQ, SQ}, {-SQ, -SQ}, {SQ, -SQ}
            };
            case POLYGON -> regularPolygon(Math.max(3, Math.min(16, profileSides)));
            case STAR -> starPolygon(Math.max(3, Math.min(12, profileSides)),
                                     Math.max(0.1f, Math.min(0.9f, starInner)));
            default -> regularPolygon(8);
        };
    }

    /** 正 n 边形（n=8 时即原来的 8 点圆截面）。 */
    private static double[][] regularPolygon(int n) {
        double[][] p = new double[n][2];
        for (int j = 0; j < n; j++) {
            double angle = j * 2.0 * Math.PI / n;
            p[j][0] = Math.cos(angle);
            p[j][1] = Math.sin(angle);
        }
        return p;
    }

    /**
     * 沿曲线逐点构造**平行传输框架**，返回每点的 {n, bn}（均垂直于该点切线）。
     *
     * <p>盘绕类与环串类需要用它在空间的每个位置定位"盘绕平面 / 环面"。
     * 它与截面类用的固定参考向量互不影响 —— 后者是 {@link #sweepTube} 里
     * {@code transport=false} 的分支，保持原样。
     */
    private static List<Vec3[]> parallelFrames(List<Vec3> curve) {
        List<Vec3[]> out = new ArrayList<>(curve.size());
        Vec3 prevN = null;
        for (int i = 0; i < curve.size(); i++) {
            Vec3 t = CurveMath.tangent(curve, i);
            if (t.length() < 1e-5) t = new Vec3(0, 1, 0);
            t = t.normalize();
            Vec3 n;
            if (prevN == null) {
                n = frameSeed(t);
            } else {
                n = prevN.subtract(t.scale(prevN.dot(t)));
                if (n.length() < 1e-5) n = frameSeed(t);   // 急转导致传输退化：重启
            }
            n = n.normalize();
            out.add(new Vec3[]{n, t.cross(n).normalize()});
            prevN = n;
        }
        return out;
    }

    /** 沿曲线的累积弧长（用于把螺距/环距换算成与采样密度无关的相位）。 */
    private static double[] arcLengths(List<Vec3> curve) {
        double[] arc = new double[curve.size()];
        for (int i = 1; i < curve.size(); i++) {
            arc[i] = arc[i - 1] + curve.get(i).distanceTo(curve.get(i - 1));
        }
        return arc;
    }

    /** 通道选择器：从每个控制点取出要用的那条通道。 */
    private interface ChannelPick {
        Channel pick(PointParam p);
    }

    private static final ChannelPick PICK_RADIUS = p -> p.radius;   // 管径 / 股线粗细
    private static final ChannelPick PICK_COIL = p -> p.coil;       // 盘绕半径

    /** 管半径通道：截面类 = 管径，盘绕类 = 股线自身粗细。 */
    private double[] computeRadii(List<Vec3> curve) {
        return computeChannel(curve, PICK_RADIUS, tubeRadius);
    }

    /**
     * 计算曲线上每个采样点处某条通道的有效值（逐点渐变的统一入口）。
     *
     * <p><b>映射方式</b>：控制点在归一化参数上按索引均分（{@code U_j = j/(n-1)}），
     * 采样点按**累积弧长比例**定位，两者之间插值。这样映射与采样密度无关。
     * 盘绕类传入的是**重采样后的股线**，它本身按等弧长生成，所以同一套比例映射依然成立。
     *
     * <p><b>只以"开启了覆盖"的控制点作为插值节点</b>：未覆盖的点被跳过，而不是回落到全局值
     * —— 否则"相邻点一个覆盖一个不覆盖"会在曲线上造成突变，与渐变的意图相悖。
     * 第一个节点之前与最后一个节点之后，数值平滑过渡回全局值，所以两端不会出现台阶。
     *
     * <p>总开关关闭、或该通道没有任何覆盖点时，全程使用 {@code fallback}（全局值）。
     */
    private double[] computeChannel(List<Vec3> curve, ChannelPick pick, float fallback) {
        int m = curve.size();
        double[] out = new double[Math.max(1, m)];
        if (m == 0) return out;

        List<double[]> nodes = new ArrayList<>();     // 每个元素 {u, value, easing}
        if (perPointRadius && !pointParams.isEmpty()) {
            double denom = Math.max(1, pointParams.size() - 1);
            for (int j = 0; j < pointParams.size(); j++) {
                Channel ch = pick.pick(pointParams.get(j));
                if (ch.override) {
                    nodes.add(new double[]{j / denom, Math.max(0.05, ch.value), ch.easing});
                }
            }
        }
        if (nodes.isEmpty()) {
            java.util.Arrays.fill(out, fallback);
            return out;
        }

        double[] arc = arcLengths(curve);
        double total = Math.max(1e-9, arc[m - 1]);
        for (int i = 0; i < m; i++) {
            out[i] = interpRadiusNodes(nodes, arc[i] / total, fallback);
        }
        return out;
    }

    /** 在插值节点间取值（按节点各自的缓动）；区间之外用"最近节点 ↔ 全局值"平滑过渡。 */
    private static double interpRadiusNodes(List<double[]> nodes, double u, double fallback) {
        int n = nodes.size();
        double u0 = nodes.get(0)[0];
        if (u <= u0) {
            if (u0 <= 1e-9) return nodes.get(0)[1];
            double t = ease((int) nodes.get(0)[2], u / u0);
            return fallback + (nodes.get(0)[1] - fallback) * t;
        }
        for (int i = 0; i + 1 < n; i++) {
            double a = nodes.get(i)[0], b = nodes.get(i + 1)[0];
            if (u <= b) {
                double span = b - a;
                double raw = span > 1e-9 ? (u - a) / span : 1.0;
                // 缓动取自**区间起点**那个节点 —— 语义是"从本点到下一个覆盖点怎么过渡"
                double t = ease((int) nodes.get(i)[2], raw);
                return nodes.get(i)[1] + (nodes.get(i + 1)[1] - nodes.get(i)[1]) * t;
            }
        }
        double uN = nodes.get(n - 1)[0];
        if (uN >= 1.0 - 1e-9) return nodes.get(n - 1)[1];
        double t = ease((int) nodes.get(n - 1)[2], (u - uN) / (1.0 - uN));
        return nodes.get(n - 1)[1] + (fallback - nodes.get(n - 1)[1]) * t;
    }

    /**
     * 盘绕类造型：母线绕路径轴线螺旋前进。
     *
     * @param strands 母线数（弹簧 1 条；麻花绳 2 条，相位相差 180°）
     */
    private void buildCoil(List<Vec3> curve, int strands) {
        if (curve.size() < 2) { cachedVertices = null; cachedFaces = null; return; }

        double[] arc = arcLengths(curve);
        double total = arc[arc.length - 1];
        if (total < 1e-6) { cachedVertices = null; cachedFaces = null; return; }

        // ---- 参数耦合保护 ----
        // 三条几何可行性约束，不满足会产生大体积自交并集 ⇒ 体素化的射线奇偶判定失效 ⇒ 空洞：
        //   ① 相邻圈不互穿：pitch ≥ 2·tubeRadius
        //   ② TWIST 两股不合并：cr ≥ tubeRadius
        //   ③ 螺旋内侧不折叠：局部曲率半径 ρ = (cr² + (pitch/2π)²)/cr ≥ tubeRadius
        double pitch = Math.max(0.2, coilPitch);
        double cr = Math.max(0.05, coilRadius);
        pitch = Math.max(pitch, 2.0 * tubeRadius);
        cr = Math.max(cr, tubeRadius);
        double b = pitch / (2.0 * Math.PI);
        if ((cr * cr + b * b) / cr < tubeRadius) {
            // 解 cr² − tubeRadius·cr + b² = 0，取较大根（保证 ρ ≥ tubeRadius 的最小 cr）
            double disc = Math.max(0.0, tubeRadius * tubeRadius - 4.0 * b * b);
            cr = Math.max(cr, 0.5 * (tubeRadius + Math.sqrt(disc)));
        }

        int wireSeg = 6;                                  // 母线自身的截面
        double[][] prof = regularPolygon(wireSeg);
        List<Point3d> verts = new ArrayList<>();
        List<int[]> faces = new ArrayList<>();
        List<Vec3[]> frames = parallelFrames(curve);

        // ---- 按螺距重采样股线中心线 ----
        // 相位 theta 必须定义在**细化后的弧长**上。原来只在曲线采样点上求 theta，
        // 而采样密度与螺距无关：默认 CATMULL_ROM + subdiv=3、长路径时每圈不足 1 个
        // 采样点，螺旋会退化成随机折线（盘绕半径的标称值也不成立）。
        // 这里沿弧长以 ≤ pitch/12 的步长重采样，位置与框架都线性插值。
        int steps = (int) Math.ceil(total / Math.max(0.05, pitch / 12.0));
        steps = Math.max(2, Math.min(steps, 20000));      // 上限保护，防极端参数爆顶点

        Vec3[] pts = new Vec3[steps + 1];
        Vec3[][] frs = new Vec3[steps + 1][];
        double[] sArc = new double[steps + 1];
        int idx = 0;
        for (int k = 0; k <= steps; k++) {
            double s = total * k / steps;
            while (idx < curve.size() - 2 && arc[idx + 1] < s) idx++;
            double seg = arc[idx + 1] - arc[idx];
            double u = seg > 1e-9 ? (s - arc[idx]) / seg : 0.0;
            pts[k] = curve.get(idx).lerp(curve.get(idx + 1), u);
            Vec3 n = frames.get(idx)[0].lerp(frames.get(idx + 1)[0], u);
            Vec3 bn = frames.get(idx)[1].lerp(frames.get(idx + 1)[1], u);
            // lerp 可能落在零向量上（相邻帧近似反向）——此时退回前一帧，避免整条胶线塌缩
            if (n.length() < 1e-5) n = frames.get(idx)[0];
            if (bn.length() < 1e-5) bn = frames.get(idx)[1];
            frs[k] = new Vec3[]{n.normalize(), bn.normalize()};
            sArc[k] = s;
        }

        // ---- 逐点通道 ----
        // 股线是**等弧长重采样**的，其弧长比例与原始曲线一致，所以直接拿重采样点求通道值
        // 即可，不需要额外的参数映射。
        List<Vec3> resampled = java.util.Arrays.asList(pts);
        double[] wireRadii = computeRadii(resampled);          // 股线自身粗细
        // 盘绕半径的 fallback 要用**耦合保护之后**的 cr，否则保护算出的下限会被全局值覆盖
        double[] coilRadii = computeChannel(resampled, PICK_COIL, (float) cr);

        for (int s = 0; s < strands; s++) {
            double phase = s * 2.0 * Math.PI / strands;
            List<Vec3> strand = new ArrayList<>(steps + 1);
            for (int k = 0; k <= steps; k++) {
                double theta = phase + 2.0 * Math.PI * sArc[k] / pitch;
                Vec3 p = pts[k];
                Vec3[] fr = frs[k];
                double co = Math.cos(theta), si = Math.sin(theta);
                // 逐点的盘绕半径：渐变即"锥形弹簧"。下限钳到股线粗细，避免螺旋自穿。
                double crk = Math.max(coilRadii[k], wireRadii[k]);
                strand.add(new Vec3(
                    p.x + crk * (co * fr[0].x + si * fr[1].x),
                    p.y + crk * (co * fr[0].y + si * fr[1].y),
                    p.z + crk * (co * fr[0].z + si * fr[1].z)));
            }
            // 股线自身的粗细也走逐点通道
            sweepTube(strand, wireSeg, wireRadii, prof, true, 0.0, verts, faces);
        }

        cachedVertices = verts.toArray(new Point3d[0]);
        cachedFaces = faces.toArray(new int[0][]);
    }

    /**
     * 环串类造型（锁链）：沿路径按间距摆放椭圆环，相邻环绕路径切线交错 {@link #chainTilt} 度。
     *
     * <p>每个环是一条**闭合椭圆中心线**，交给 {@link #sweepClosedLoop} 扫成管 ——
     * 所以环的网格质量与普通管体一致，不必另写一套环的网格代码。
     *
     * <p>环面垂直于路径切线（像套在路径上的垫圈），长半轴取 {@code 间距 × 0.75}，
     * 明显大于间距的一半，因此**相邻环必然互相穿插**，配合交错角形成"环环相扣"。
     */
    private void buildChain(List<Vec3> curve) {
        if (curve.size() < 2) { cachedVertices = null; cachedFaces = null; return; }

        double[] arc = arcLengths(curve);
        double total = arc[arc.length - 1];
        if (total < 1e-6) { cachedVertices = null; cachedFaces = null; return; }

        double spacing = Math.max(0.2, chainSpacing);
        double aspect = Math.max(1.0, Math.min(3.0, chainAspect));
        double major = spacing * 0.75;          // 长半轴 > 间距/2 ⇒ 相邻环沿路径必然重叠
        double minor = major / aspect;

        // ---- 线径派生上限（超限时收敛，而不是放任空洞）----
        // ① 环两端的半圆曲率半径 = minor = 0.75·spacing/aspect，线径超过它会在每个环两端
        //    折叠自交 ⇒ wire ≤ 0.75·spacing/aspect。
        // ② 相邻环要真正"扣住"而非互相吞没：居中距 = spacing 时两条环中心线的最近距离约为
        //    0.75·spacing·√(0.0222 + 0.7677/aspect²)，线径超过其一半即表面互穿。
        double wireCap = Math.min(
            0.75 * spacing / aspect,
            0.375 * spacing * Math.sqrt(0.0222 + 0.7677 / (aspect * aspect)));
        double wire = Math.max(0.05, Math.min(chainWire, Math.max(0.05, wireCap)));

        // ---- 环数上限 ----
        // 每环 24×6 = 144 顶点 / 288 三角；线框渲染每条边展开 12 个顶点且每帧重建，
        // 环数失控会把渲染线程拖死。超限时按比例放大间距（链条变疏但依然成链）。
        boolean clamped = false;
        int count = (int) Math.floor(total / spacing + 1e-9);
        if (count + 1 > MAX_CHAIN_LINKS) {
            spacing = total / (MAX_CHAIN_LINKS - 1);
            count = MAX_CHAIN_LINKS - 1;
            clamped = true;
        }

        int loopSeg = 24;                       // 环中心线的采样段数
        int wireSeg = 6;                        // 环自身那根管的截面
        double[][] prof = regularPolygon(wireSeg);

        List<Point3d> verts = new ArrayList<>();
        List<int[]> faces = new ArrayList<>();
        List<Vec3[]> frames = parallelFrames(curve);

        for (int c = 0; c <= count; c++) {
            double target = c * spacing;

            // 弧长 target 处的位置与框架（逐段线性插值）
            int idx = 0;
            while (idx < arc.length - 2 && arc[idx + 1] < target) idx++;
            double seg = arc[idx + 1] - arc[idx];
            double u = seg > 1e-9 ? (target - arc[idx]) / seg : 0.0;
            Vec3 center = curve.get(idx).lerp(curve.get(idx + 1), u);
            Vec3 n = frames.get(idx)[0].lerp(frames.get(idx + 1)[0], u);
            Vec3 bn = frames.get(idx)[1].lerp(frames.get(idx + 1)[1], u);
            // lerp 可能落在零向量上（相邻帧近似反向，即路径急转/折返）：此时 normalize() 会
            // 返回零向量，整个环会塌成一条线段、被 weldAndClean 焊掉 ⇒ 环静默消失。
            if (n.length() < 1e-5) n = frames.get(idx)[0];
            if (bn.length() < 1e-5) bn = frames.get(idx)[1];
            n = n.normalize();
            bn = bn.normalize();

            // 长轴取**路径切线** —— 环面包含路径方向，环才会沿链条走向延伸，
            // 相邻环一个"立着"一个"躺着"才能互相穿过、环环相扣。
            // （若把长轴取在法平面内，环面就垂直于路径、成了套在路径上的"垫圈"，扣不起来。）
            double tilt = Math.toRadians(chainTilt) * c;
            int i1 = Math.min(idx + 1, curve.size() - 1);
            Vec3 axis = CurveMath.tangent(curve, idx).lerp(CurveMath.tangent(curve, i1), u);
            if (axis.length() < 1e-5) axis = new Vec3(0, 1, 0);
            Vec3 e1 = axis.normalize();

            // 短轴：先把 n 投影到垂直于 e1 的平面（**正交化** —— 否则弯曲路径上 e1 与 n 不再
            // 垂直，环会被剪切变形），再绕 e1 按 tilt 旋转。
            Vec3 base = n.subtract(e1.scale(n.dot(e1)));
            if (base.length() < 1e-5) base = bn.subtract(e1.scale(bn.dot(e1)));
            if (base.length() < 1e-5) {
                base = e1.cross(new Vec3(0, 1, 0));
                if (base.length() < 0.01) base = e1.cross(new Vec3(0, 0, 1));
            }
            base = base.normalize();
            Vec3 perp = e1.cross(base).normalize();
            double ct = Math.cos(tilt), st = Math.sin(tilt);
            Vec3 e2 = base.scale(ct).add(perp.scale(st));

            List<Vec3> loop = new ArrayList<>(loopSeg + 1);
            for (int k = 0; k <= loopSeg; k++) {
                // 跑道形环（真实链环形状），按弧长均匀参数化
                loop.add(stadiumPoint((double) k / loopSeg, center, e1, e2, major, minor));
            }
            sweepClosedLoop(loop, wireSeg, wire, prof, verts, faces);
        }

        // 环数被上限裁剪时并入 UI 调试信息，便于排查"为什么链子变疏了"
        if (clamped) {
            chainClampedHint = true;
        }

        cachedVertices = verts.toArray(new Point3d[0]);
        cachedFaces = faces.toArray(new int[0][]);
    }

    // ==================== 树枝造型 ====================

    /** 侧枝总数上限：递归生成在最坏参数下会指数级爆顶点，必须设硬上限。 */
    private static final int MAX_BRANCH_TWIGS = 1500;

    /** 本次树枝生成是否被上限裁剪（供 UI 提示）。 */
    private boolean branchClampedHint = false;

    /**
     * 树枝生长的环境因素（打包传递，避免 growTwig 的参数表继续膨胀）。
     *
     * <p>各向量都**已经乘好强度**，growTwig 里直接相加即可。
     */
    private static final class BranchEnv {
        /** 重力方向 × 强度（正重力指向 -Y ⇒ 枝条下垂）。 */
        Vec3 gravity = new Vec3(0, 0, 0);
        /** 风向 × 风力（水平单位向量 × 强度）。 */
        Vec3 wind = new Vec3(0, 0, 0);
        /** 风力随高度增强的倍率。 */
        double windGain = 0.5;
        /** 光源方向 × 向光强度。 */
        Vec3 light = new Vec3(0, 0, 0);
        /** 背光稀疏强度。 */
        double shade = 0.0;
        /** 树干基部高度，用于换算相对高度。 */
        double baseY = 0.0;
        /** 高度归一化尺度。 */
        double heightScale = 1.0;

        /** 是否存在任何方向性偏置（全为 0 时可跳过计算）。 */
        boolean hasBias() {
            return gravity.lengthSqr() > 1e-12 || wind.lengthSqr() > 1e-12 || light.lengthSqr() > 1e-12;
        }
    }

    /**
     * 树枝造型：主干沿用户路径，侧枝按间距长出并递归分叉。
     *
     * <p><b>确定性随机</b>：随机种子由**控制点坐标**哈希而来，所以同一组控制点永远长出同一
     * 棵树。这一点是必须的 —— {@link #computeMesh} 按 {@link #hash()} 缓存网格，若用真随机，
     * 拖动视角时网格会不断重算、树枝闪变，缓存也失去意义。移动控制点则种子改变、树重新生长。
     *
     * <p>主干直接走 {@link #sweepTube} 并接入逐点半径通道，因此主干天然支持锥度
     * （用已有的「逐点半径」即可做根部粗、梢部细）。
     */
    /** 树枝：与分叉内核共用（buildForked），只是喂不同的参数曲线。 */
    private void buildBranch(List<Vec3> curve) {
        ForkCfg c = new ForkCfg();
        c.spacing = Math.max(0.3, branchSpacing);
        c.taper = Math.max(0.2, Math.min(0.95, branchTaper));
        c.jitter = Math.max(0.0, Math.min(1.0, branchJitter));
        c.angle = Math.toRadians(Math.max(5.0, Math.min(85.0, branchAngle)));
        c.lenMul = Math.max(0.2, branchLength);
        c.depth = Math.max(0, Math.min(3, branchDepth));
        c.branches = 0;                             // 0 ⇒ 随机 1~2 根
        c.firstRadius = 0.6;
        c.seedSalt = 0x4252414E4348L;               // "BRANCH"
        buildForked(curve, c);
    }


    /**
     * 羽毛 / 蕨叶：羽轴 + 两侧羽支，所有羽支落在**同一个平面**内。
     *
     * <p>与树枝的本质差别是"羽片是片状的"：树枝的侧枝绕轴螺旋分布（立体），羽毛的羽支只在
     * 羽片面内左右交替（平面），再配合"两端收尖"的轮廓才成"片"。
     *
     * <p><b>参数为什么这样定</b>：真实羽毛的羽支间距只有 0.05~0.2 格、粗细 0.02~0.05 格，
     * 在方块尺度下会糊成一根实心棍；所以这里按**可体素化**设计 —— 羽支粗细 ≥0.5、间距 ≥1.2 格。
     * 结果更像"蕨叶 / 棕榈叶"，这也是方块世界里唯一能看清结构的形态。
     */
    private void buildFeather(List<Vec3> curve) {
        ForkCfg c = new ForkCfg();
        c.spacing = Math.max(0.3, featherSpacing);
        c.taper = Math.max(0.2, Math.min(0.95, featherTaper));
        c.jitter = 0.05;                                  // 羽毛要整齐，几乎不抖动
        c.angle = Math.toRadians(Math.max(10.0, Math.min(85.0, featherAngle)));
        c.lenMul = Math.max(0.2, featherLength);
        c.depth = 0;                                      // 羽支不再分叉
        c.branches = 2;                                   // 严格左右各一根
        c.firstRadius = 0.75;
        c.seedSalt = 0x46454154484552L;                   // "FEATHER"
        c.azimuthMode = 1;                                // 羽片平面内两侧交替
        c.profile = Math.max(0.0, Math.min(1.0, featherProfile));
        buildForked(curve, c);
    }

    // ==================== 结节（竹节 / 脊椎）====================

    /**
     * 结节：沿路径做**周期性几何调制** —— 一个机制同时覆盖竹节与脊椎。
     *
     * <p>两种形态的几何本质：
     * <ul>
     *   <li><b>竹节</b>：半径周期性起伏（截面全周鼓起）—— 节间细、节处粗</li>
     *   <li><b>脊椎</b>：**中心线沿某一侧周期性偏移**（单侧鼓出）—— 椎骨朝一侧突出</li>
     *   <li>两者按「单侧偏向」混合，就是蠕虫 / 毛毛虫 / 葫芦 / 糖葫芦</li>
     * </ul>
     *
     * <p>关键取巧：**"单侧鼓起"不需要改扫掠内核** —— 圆心沿某方向偏移等价于整根管平移，
     * 所以只需在生成中心线时给每个点加一个周期性偏移量，几何内核一行都不用动。
     */
    private void buildNoded(List<Vec3> curve) {
        if (curve.size() < 2) { cachedVertices = null; cachedFaces = null; return; }

        double[] arc = arcLengths(curve);
        double total = arc[arc.length - 1];
        if (total < 1e-6) { cachedVertices = null; cachedFaces = null; return; }

        double pitch = Math.max(0.2, nodedPitch);
        double strength = Math.max(0.0, Math.min(1.0, nodedStrength));
        double bias = Math.max(0.0, Math.min(1.0, nodedBias));
        double duty = Math.max(0.05, Math.min(0.95, nodedDuty));
        double offAngle = Math.toRadians(nodedOffsetAngle);
        double taper = Math.max(0.0, Math.min(0.8, nodedTaper));

        List<Vec3[]> frames = parallelFrames(curve);
        double[] base = computeRadii(curve);                  // 尊重逐点半径通道

        // ---- 沿弧长重采样 ----
        // 与弹簧那次同一个教训：调制相位必须定义在**细化后的弧长**上。
        // 直接在曲线采样点上求相位时，若节间距小于采样间距，节会被整个跳过或抹平
        // （默认细分下采样间距可达 1 格以上，而节间距往往更小）。
        int steps = (int) Math.ceil(total / Math.max(0.04, pitch / 10.0));
        steps = Math.max(2, Math.min(steps, 20000));

        List<Vec3> axis = new ArrayList<>(steps + 1);
        double[] radii = new double[steps + 1];
        int idx = 0;
        for (int k = 0; k <= steps; k++) {
            double s = total * k / steps;
            while (idx < curve.size() - 2 && arc[idx + 1] < s) idx++;
            double seg = arc[idx + 1] - arc[idx];
            double u = seg > 1e-9 ? (s - arc[idx]) / seg : 0.0;

            Vec3 pos = curve.get(idx).lerp(curve.get(idx + 1), u);
            Vec3 n = frames.get(idx)[0].lerp(frames.get(idx + 1)[0], u);
            Vec3 bn = frames.get(idx)[1].lerp(frames.get(idx + 1)[1], u);
            if (n.length() < 1e-5) n = frames.get(idx)[0];
            if (bn.length() < 1e-5) bn = frames.get(idx)[1];
            n = n.normalize();
            bn = bn.normalize();

            // 基础半径也按同样的 u 插值（此前取段起点整数值，是阶梯函数）
            double r0 = base[Math.min(idx, base.length - 1)];
            double r1 = base[Math.min(idx + 1, base.length - 1)];
            double baseR = r0 + (r1 - r0) * u;

            // 有符号波形：+1 = 节中心，-1 = 节间
            double w = nodeWave(s / pitch, duty);

            // 单侧偏移（脊椎那一侧）：只取正值部分，避免节间把中心线拉回去
            double off = bias * strength * Math.max(0.0, w) * baseR;
            Vec3 dir = n.scale(Math.cos(offAngle)).add(bn.scale(Math.sin(offAngle)));
            axis.add(pos.add(dir.scale(off)));

            // 竹竿的锥度：从根部到梢部逐渐收细（真实竹子都有这个特征，
            // 不靠用户手动设逐点半径）。逐点半径仍然会乘在这之上。
            double taperK = 1.0 - taper * (s / total);

            // 双向半径调制：节处变粗、节间变细 —— 单向只会让整根变粗，像香肠不像竹子
            radii[k] = Math.max(0.05, baseR * taperK * (1.0 + (1.0 - bias) * strength * 0.5 * w));
        }

        List<Point3d> verts = new ArrayList<>();
        List<int[]> faces = new ArrayList<>();
        sweepTube(axis, 8, radii, regularPolygon(8), true, rollTurns, verts, faces);

        cachedVertices = verts.toArray(new Point3d[0]);
        cachedFaces = faces.toArray(new int[0][]);
    }

    /**
     * 结节波形：以一个"节"为单位返回 **-1 ~ +1** 的周期函数。
     *
     * <p>返回**有符号**值而不是 0~1 —— 真实的竹节是"节处略粗 + 节间略细"的**双向**调制，
     * 单向调制只会让整根柱子变粗，看起来像香肠而不是竹子。
     *
     * <p>形状用**余弦窗**而不是 smoothstep：smoothstep 在节的边缘有一阶折角，
     * 体素化后会留下锯齿；余弦窗两端平滑收敛，节的轮廓是饱满的橄榄形。
     *
     * @param phase 以"节"为单位的相位（整数处是节中心）
     * @param duty  节的相对宽度（0.05 = 窄箍，0.95 = 接近连续起伏）
     */
    private static double nodeWave(double phase, double duty) {
        double f = phase - Math.floor(phase);              // 0~1，节中心在 0.5
        double half = Math.max(1e-4, duty * 0.5);
        double d = Math.abs(f - 0.5);                      // 到节中心的距离
        if (d >= half) return -1.0;                        // 节之间：负值 ⇒ 收细
        double t = d / half;                               // 0（节中心）→ 1（节边缘）
        double c = Math.cos(t * Math.PI * 0.5);
        return c * c * 2.0 - 1.0;                          // 节中心 +1，节边缘 -1
    }

    // ==================== 鳍管（绕轴调制）====================

    /**
     * 鳍管：截面半径**随角度**做周期调制（T2 绕轴调制），与「结节」的沿轴调制正交。
     *
     * <p>一个造型覆盖一整族形态 —— 靠「波形」切换：
     * <ul>
     *   <li><b>余弦瓣</b> → 棱柱 / 沟槽柱 / 瓦楞管 / 南瓜</li>
     *   <li><b>半波</b> → 背鳍 / 散热片 / 剑龙背板（只在若干方向鼓出薄板）</li>
     *   <li><b>方波</b> → 齿轮 / 链轮 / 齿条</li>
     * </ul>
     * 再把「螺旋度」开起来，薄板就追随路径螺旋旋转 → **麻花鳍 / 螺旋叶片 / 螺旋桨 / 钻头**。
     */
    private void buildFinned(List<Vec3> curve) {
        if (curve.size() < 2) { cachedVertices = null; cachedFaces = null; return; }

        RadialMod mod = new RadialMod();
        mod.amp = Math.max(0.0, Math.min(1.5, finAmp));
        mod.lobes = Math.max(2, Math.min(24, finLobes));
        mod.wave = clampInt(finWave, 0, 2);
        // 螺旋度按"每格相位转多少度"给出，换算成每单位弧长的弧度
        mod.drift = Math.toRadians(finTwist);

        // 截面点数要够多才表现得出瓣：每个瓣至少 4 个采样点
        int seg = Math.max(16, Math.min(96, mod.lobes * 4));
        double[] radii = computeRadii(curve);
        List<Point3d> verts = new ArrayList<>();
        List<int[]> faces = new ArrayList<>();
        sweepTube(curve, seg, radii, regularPolygon(seg), false, rollTurns, mod, verts, faces);

        cachedVertices = verts.toArray(new Point3d[0]);
        cachedFaces = faces.toArray(new int[0][]);
    }

    // ==================== 肋骨（脊柱 + 成对肋弧）====================

    /** 肋骨对数上限（防长路径 + 小间距爆顶点）。 */
    private static final int MAX_RIBS = 400;

    /** 本次肋骨生成是否被上限裁剪。 */
    private boolean ribClampedHint = false;

    /**
     * 肋骨：脊柱（主干）+ 周期性成对肋弧。
     *
     * <p>注意这**不是**「鳍管」那种"柱面鼓包" —— 肋骨是**从脊柱伸出去、末端自由的独立弧**，
     * 所以它用「周期件」机制（沿脊柱等距取位置与框架）+ 二次贝塞尔弧，而不是半径调制。
     *
     * <p>肋骨的形状照搬开源项目 Veloren 的 {@code RibCageGenerator} 思路：把一根肋拆成
     * "伸出长度"与"下沉高度"两个量，用二次贝塞尔插出"先向外、再向下弯"的弧。
     */
    private void buildRibcage(List<Vec3> curve) {
        if (curve.size() < 2) { cachedVertices = null; cachedFaces = null; return; }

        double[] arc = arcLengths(curve);
        double total = arc[arc.length - 1];
        if (total < 1e-6) { cachedVertices = null; cachedFaces = null; return; }

        double spacing = Math.max(0.4, ribSpacing);
        double run = Math.max(0.2, ribRun);
        double drop = Math.max(0.0, ribDrop);
        double ribR = Math.max(0.05, ribRadius);
        double profile = Math.max(0.0, Math.min(1.0, ribProfile));
        int rseg = Math.max(3, Math.min(24, ribSeg));

        List<Vec3[]> frames = parallelFrames(curve);
        double[] spineRadii = computeRadii(curve);            // 脊柱支持逐点半径
        List<Point3d> verts = new ArrayList<>();
        List<int[]> faces = new ArrayList<>();

        // ---- 脊柱 ----
        sweepTube(curve, 8, spineRadii, regularPolygon(8), false, rollTurns, verts, faces);

        // ---- 肋骨：周期件 ----
        int count = (int) Math.floor(total / spacing);
        ribClampedHint = false;
        if (count + 1 > MAX_RIBS) { count = MAX_RIBS; ribClampedHint = true; }

        double[][] ribProf = regularPolygon(5);
        Vec3 down = new Vec3(0, -1, 0);                       // 肋骨向世界下方弯

        for (int c = 0; c <= count; c++) {
            double s = c * spacing;

            int idx = 0;
            while (idx < arc.length - 2 && arc[idx + 1] < s) idx++;
            double seg = arc[idx + 1] - arc[idx];
            double u = seg > 1e-9 ? (s - arc[idx]) / seg : 0.0;
            Vec3 pos = curve.get(idx).lerp(curve.get(idx + 1), u);
            Vec3 n = frames.get(idx)[0].lerp(frames.get(idx + 1)[0], u);
            Vec3 bn = frames.get(idx)[1].lerp(frames.get(idx + 1)[1], u);
            if (n.length() < 1e-5) n = frames.get(idx)[0];
            if (bn.length() < 1e-5) bn = frames.get(idx)[1];
            n = n.normalize();
            bn = bn.normalize();

            // 张开曲线：中段肋骨最长、两端收短 —— 真实胸廓就是这个轮廓
            double t = total > 1e-9 ? Math.max(0.0, Math.min(1.0, s / total)) : 0.0;
            double bell = Math.sin(Math.PI * t);
            double openK = 1.0 - profile * (1.0 - bell);

            // 左右成对
            for (int side = -1; side <= 1; side += 2) {
                Vec3 sideDir = n.scale(side);
                List<Vec3> rib = ribArc(pos, sideDir, down, run * openK, drop, rseg);
                sweepTube(rib, 5, ribR, ribProf, true, verts, faces);
            }
        }

        cachedVertices = verts.toArray(new Point3d[0]);
        cachedFaces = faces.toArray(new int[0][]);
    }

    /**
     * 一根肋骨的弧形中心线：二次贝塞尔，**先向外伸、再向下弯**。
     *
     * @param base    脊柱上的起点
     * @param sideDir 向外（左或右）的方向
     * @param down    向下方向
     * @param run     伸出长度
     * @param drop    末端下沉高度
     */
    private static List<Vec3> ribArc(Vec3 base, Vec3 sideDir, Vec3 down,
                                     double run, double drop, int seg) {
        Vec3 p1 = base.add(sideDir.scale(run * 0.55)).add(down.scale(drop * 0.08));
        Vec3 p2 = base.add(sideDir.scale(run)).add(down.scale(drop));
        List<Vec3> out = new ArrayList<>(seg + 1);
        for (int i = 0; i <= seg; i++) {
            double t = (double) i / seg;
            double mt = 1.0 - t;
            double w0 = mt * mt, w1 = 2.0 * mt * t, w2 = t * t;
            out.add(new Vec3(
                w0 * base.x + w1 * p1.x + w2 * p2.x,
                w0 * base.y + w1 * p1.y + w2 * p2.y,
                w0 * base.z + w1 * p1.z + w2 * p2.z));
        }
        return out;
    }

    private void buildForked(List<Vec3> curve, ForkCfg cfg) {
        if (curve.size() < 2) { cachedVertices = null; cachedFaces = null; return; }

        double[] arc = arcLengths(curve);
        double total = arc[arc.length - 1];
        if (total < 1e-6) { cachedVertices = null; cachedFaces = null; return; }

        // ---- 确定性种子（不随视角/帧变化，只随控制点变化）----
        long seed = 0x9E3779B97F4A7C15L;
        for (var g : gizmoList.getGizmos()) {
            var v = g.getInterpPosition();
            seed = seed * 31 + Double.doubleToLongBits(v.x);
            seed = seed * 31 + Double.doubleToLongBits(v.y);
            seed = seed * 31 + Double.doubleToLongBits(v.z);
        }
        // 不同造型必须用不同种子，否则树枝与闪电会在同一组控制点上长出同一个形状
        seed = seed * 31 + cfg.seedSalt;
        java.util.Random rnd = new java.util.Random(seed);

        double spacing = cfg.spacing;
        double taper = cfg.taper;
        double jitter = cfg.jitter;
        double angle = cfg.angle;
        double twigLen = spacing * cfg.lenMul;
        int depth = cfg.depth;

        // ---- 环境因素：重力 / 风 / 光 ----
        // 全部默认 0 ⇒ 各偏置向量为零 ⇒ 与"没有环境因素"时逐位相同的树形。
        BranchEnv env = new BranchEnv();
        env.gravity = new Vec3(0, -Math.max(-1.0, Math.min(1.0, branchGravity)), 0);
        double windS = Math.max(0.0, Math.min(1.0, branchWind));
        double windAz = Math.toRadians(branchWindDir);
        Vec3 windUnit = new Vec3(Math.cos(windAz), 0, Math.sin(windAz));
        env.wind = windUnit.scale(windS);
        env.windGain = Math.max(0.0, Math.min(2.0, branchWindGain));
        // 光源方向：高度角 90° = 正上方
        double elev = Math.toRadians(Math.max(-85.0, Math.min(89.0, branchLightElev)));
        double azim = Math.toRadians(branchLightAzim);
        Vec3 lightUnit = new Vec3(Math.cos(elev) * Math.cos(azim),
                                  Math.sin(elev),
                                  Math.cos(elev) * Math.sin(azim));
        if (lightUnit.length() < 1e-5) lightUnit = new Vec3(0, 1, 0);
        lightUnit = lightUnit.normalize();
        env.light = lightUnit.scale(Math.max(0.0, Math.min(1.0, branchPhoto)));
        env.shade = Math.max(0.0, Math.min(1.0, branchShade));
        env.baseY = curve.get(0).y;
        env.heightScale = Math.max(1.0, total);

        List<Point3d> verts = new ArrayList<>();
        List<int[]> faces = new ArrayList<>();
        List<Vec3[]> frames = parallelFrames(curve);

        // ---- 主干（接入逐点半径通道 ⇒ 天然支持锥度）----
        double[] trunkRadii = computeRadii(curve);
        sweepTube(curve, 8, trunkRadii, regularPolygon(8), false, rollTurns, verts, faces);

        // ---- 侧枝 ----
        // 主干**根部半径**作为"相对粗细"基准：relR = 1 表示与根部一样粗。
        // 侧枝的**密度、长度、粗细**全部由这个比值驱动 —— 于是「逐点半径」不再只是改主干外观，
        // 而是真正参与整棵树的形态决策。这就是渐变与树枝的互动。
        double baseR = Math.max(1e-6, trunkRadii[0]);
        // 复用盘绕类的螺距参数作为**侧枝的螺旋螺距**：让侧枝绕主干螺旋长出 ⇒ 缠绕的藤蔓
        double helixPitch = Math.max(0.5, coilPitch);

        int count = (int) Math.floor(total / spacing);
        branchClampedHint = false;
        if (count > MAX_BRANCH_TWIGS) { count = MAX_BRANCH_TWIGS; branchClampedHint = true; }

        int twigs = 0;
        double s = spacing;                                   // 首个生长点的弧长
        // 上限给足：局部变细会让步长变大、生长点变少，但不会失控
        for (int i = 0; i < count * 4 && twigs < MAX_BRANCH_TWIGS; i++) {
            if (s > total) break;
            double target = s;

            // 该弧长处的位置、框架、切线
            int idx = 0;
            while (idx < arc.length - 2 && arc[idx + 1] < target) idx++;
            double seg = arc[idx + 1] - arc[idx];
            double u = seg > 1e-9 ? (target - arc[idx]) / seg : 0.0;
            Vec3 base = curve.get(idx).lerp(curve.get(idx + 1), u);
            Vec3 n = frames.get(idx)[0].lerp(frames.get(idx + 1)[0], u);
            Vec3 bn = frames.get(idx)[1].lerp(frames.get(idx + 1)[1], u);
            if (n.length() < 1e-5) n = frames.get(idx)[0];
            if (bn.length() < 1e-5) bn = frames.get(idx)[1];
            n = n.normalize();
            bn = bn.normalize();
            Vec3 axis = CurveMath.tangent(curve, idx).lerp(
                CurveMath.tangent(curve, Math.min(idx + 1, curve.size() - 1)), u);
            if (axis.length() < 1e-5) axis = new Vec3(0, 1, 0);
            axis = axis.normalize();

            // 主干半径**按 u 插值**（原来是取段起点的整数值 ⇒ 逐点半径开启后是阶梯函数）
            double r0 = trunkRadii[Math.min(idx, trunkRadii.length - 1)];
            double r1 = trunkRadii[Math.min(idx + 1, trunkRadii.length - 1)];
            double trunkR = r0 + (r1 - r0) * u;
            double relR = trunkR / baseR;                      // 相对粗细（1 = 根部）

            // 下一生长点的弧长：**间距按局部粗细缩放** —— 粗处密、细处疏。
            // 这比"等弧长间隔"自然得多：真实树木就是基部枝密、梢部枝疏。
            s += spacing / Math.max(0.35, relR);

            // 该段太细就不长枝。把「逐点半径」设成极小值即可做出"下部光秃的树干"，
            // 这是渐变参与形态决策最直接的一种方式。
            if (relR < 0.18) continue;

            // 侧枝长度也跟随局部粗细：基部枝长、梢部枝短（配合上面的密度形成锥形轮廓）
            double lenR = 0.5 + 0.5 * Math.min(1.5, relR);

            // **轮廓**：羽毛/蕨叶的羽支按"根部短 → 中部最长 → 尖端短"变化。
            // 没有这一条，长出来的是"两侧等长的梳子"；有了它才成"片"。
            if (cfg.profile > 1e-6) {
                double uu = Math.max(0.0, Math.min(1.0, target / total));
                double bell = 4.0 * uu * (1.0 - uu);        // 抛物型：两端 0、中间 1
                lenR *= 1.0 - cfg.profile * (1.0 - bell);
            }

            // 每个生长点分出几根：
            //   cfg.branches <= 0 ⇒ 树枝式"随机 1~2 根"
            //   cfg.branches >  0 ⇒ 固定该数量（羽毛要严格的左右各一根）
            int per = cfg.branches <= 0 ? 1 + rnd.nextInt(2) : cfg.branches;
            for (int k = 0; k < per && twigs < MAX_BRANCH_TWIGS; k++) {
                Vec3 radial;
                if (cfg.azimuthMode == 1) {
                    // 羽毛/蕨叶：所有侧枝落在**同一个平面**内 —— 羽片面由框架的 {axis, n} 张成，
                    // 左右交替伸出。这与树枝"绕轴螺旋"是本质区别，也是羽毛能成"片"的原因。
                    // 依然消耗一次随机数，保证随机序列与方位模式无关。
                    rnd.nextDouble();
                    double side = (k % 2 == 0) ? 1.0 : -1.0;
                    radial = n.scale(side);
                } else {
                    // 树枝/藤蔓：绕主干的螺旋相位（复用螺距参数），再加确定性抖动
                    double helix = 2.0 * Math.PI * target / helixPitch;
                    double phi = helix + k * Math.PI + (rnd.nextDouble() - 0.5) * 0.7;
                    radial = n.scale(Math.cos(phi)).add(bn.scale(Math.sin(phi)));
                }
                // 侧枝初始方向 = 主干切线向外张开 angle
                Vec3 dir = axis.scale(Math.cos(angle)).add(radial.scale(Math.sin(angle)));
                if (dir.length() < 1e-5) continue;

                // 背光稀疏：朝阳的一侧长，背光的一侧短（这就是"一侧茂密一侧稀疏"）
                double lenScale = 1.0;
                if (env.shade > 1e-6) {
                    double lit = lightUnit.dot(radial);            // >0 朝阳，<0 背光
                    lenScale = 1.0 - env.shade * 0.35 * (1.0 - lit);
                    lenScale = Math.max(0.15, lenScale);
                }

                growTwig(base.add(radial.scale(trunkR * 0.5)), dir.normalize(),
                          twigLen * lenScale * lenR,
                          trunkR * cfg.firstRadius, depth, taper, jitter, angle,
                          cfg, env, base.y - env.baseY, rnd, verts, faces);
                twigs++;
            }
        }

        cachedVertices = verts.toArray(new Point3d[0]);
        cachedFaces = faces.toArray(new int[0][]);
    }

    /**
     * 递归生长一根枝条：按方向前进（带随机漂移）→ 扫成管 → 在末端分出 2 根子枝。
     *
     * @param depth 剩余分叉层数（0 = 只长这一根，不再分叉）
     */
    private static void growTwig(Vec3 start, Vec3 dir, double len, double radius,
                                 int depth, double taper, double jitter, double angle,
                                 ForkCfg cfg, BranchEnv env, double relY,
                                 java.util.Random rnd,
                                 List<Point3d> verts, List<int[]> faces) {
        if (radius < 0.03 || len < 0.1) return;
        final int seg = 4;
        List<Vec3> pts = new ArrayList<>(seg + 1);
        Vec3 p = start;
        Vec3 d = dir.normalize();
        Vec3 side = d.cross(new Vec3(0, 1, 0));
        if (side.length() < 0.01) side = d.cross(new Vec3(0, 0, 1));
        if (side.length() < 1e-5) return;
        side = side.normalize();

        // ---- 环境偏置 ----
        // 重力恒定；**风随相对高度增强**（树冠比树干受风大）；向光性朝光源偏转。
        // 偏置按**段长**比例施加，使同一组环境参数在长枝与短枝上产生相同程度的弯曲，
        // 而不是"枝越长弯得越狠"。
        Vec3 bias = null;
        if (env != null && env.hasBias()) {
            double heightT = Math.max(0.0, relY / Math.max(1e-6, env.heightScale));
            bias = env.gravity
                       .add(env.wind.scale(1.0 + env.windGain * heightT))
                       .add(env.light);
        }

        for (int i = 0; i <= seg; i++) {
            pts.add(p);
            if (i == seg) break;
            p = p.add(d.scale(len / seg));
            if (bias != null) {
                Vec3 nd = d.add(bias.scale(len / seg * 0.5));
                if (nd.length() > 1e-5) d = nd.normalize();
            }
            if (jitter > 1e-6) {
                Vec3 up = d.cross(side);
                if (up.length() > 1e-5) {
                    up = up.normalize();
                    double j1 = (rnd.nextDouble() - 0.5) * jitter * 0.6;
                    double j2 = (rnd.nextDouble() - 0.5) * jitter * 0.6;
                    Vec3 nd = d.add(side.scale(j1)).add(up.scale(j2));
                    if (nd.length() > 1e-5) d = nd.normalize();
                }
            }
        }

        // 末端略细
        double[] radii = new double[pts.size()];
        for (int i = 0; i < pts.size(); i++) {
            radii[i] = radius * (1.0 - taper * 0.4 * i / seg);
        }
        sweepTube(pts, 5, radii, regularPolygon(5), true, 0.0, verts, faces);

        if (depth <= 0) return;

        // 分叉：一左一右两根子枝
        Vec3 endDir = pts.get(seg).subtract(pts.get(seg - 1));
        if (endDir.length() < 1e-5) endDir = dir;
        endDir = endDir.normalize();
        Vec3 bendAxis = endDir.cross(side);
        if (bendAxis.length() < 1e-5) bendAxis = endDir.cross(new Vec3(1, 0, 0));
        if (bendAxis.length() < 1e-5) return;
        bendAxis = bendAxis.normalize();

        // 分叉数同样由 cfg 决定：树枝是左右两根，闪电可以分更多
        int forks = cfg.branches <= 0 ? 2 : Math.max(2, Math.min(5, cfg.branches));
        for (int b = 0; b < forks; b++) {
            double sgn = (b % 2 == 0) ? 1.0 : -1.0;
            double a = angle * (0.7 + rnd.nextDouble() * 0.6) * sgn;
            // 两根以上时把多余的子枝绕主轴转开，避免挤在一个平面里
            Vec3 axisB = bendAxis;
            if (forks > 2) {
                double roll = 2.0 * Math.PI * b / forks;
                axisB = rotateAround(bendAxis, endDir, roll);
            }
            growTwig(pts.get(seg), rotateAround(endDir, axisB, a), len * taper * 1.15,
                     radius * taper, depth - 1, taper, jitter, angle,
                     cfg, env, relY + len, rnd, verts, faces);
        }
    }

    /** 树枝/闪电共用的分叉参数 —— 同一套内核，只是喂不同的曲线。 */
    private static final class ForkCfg {
        /** 分叉间距。 */
        double spacing = 3.0;
        /** 粗细保持率（子枝半径 / 母枝半径）。 */
        double taper = 0.6;
        /** 每段随机转折强度。 */
        double jitter = 0.35;
        /** 分叉半角（弧度）。 */
        double angle = Math.toRadians(40.0);
        /** 子枝长度相对间距的倍率。 */
        double lenMul = 1.0;
        /** 分叉层数。 */
        int depth = 2;
        /** 每个生长点/分叉点的子枝数；<= 0 表示"随机 1~2 根"（树枝）。 */
        int branches = 0;
        /** 子枝根部半径相对主干局部半径的比例。 */
        double firstRadius = 0.6;
        /** 种子盐：不同造型必须不同，否则同一组控制点会长出同一形状。 */
        long seedSalt = 1L;

        /**
         * 子枝方位模式：
         * <ul>
         *   <li>{@code 0} = 绕主轴螺旋推进（树枝/藤蔓）—— 侧枝分布在整个圆周上</li>
         *   <li>{@code 1} = **羽片平面内的两侧交替**（羽毛/蕨叶）—— 所有侧枝落在一个平面里</li>
         * </ul>
         */
        int azimuthMode = 0;
        /** 轮廓强度（0 = 各段侧枝等长；1 = 两端收尖的羽片轮廓）。 */
        double profile = 0.0;
    }

    /** 把向量绕单位轴旋转（罗德里格斯公式），返回单位向量。 */
    private static Vec3 rotateAround(Vec3 v, Vec3 axis, double ang) {
        double c = Math.cos(ang), s = Math.sin(ang);
        Vec3 r = v.scale(c)
                  .add(axis.cross(v).scale(s))
                  .add(axis.scale(axis.dot(v) * (1.0 - c)));
        if (r.length() < 1e-9) return v;
        return r.normalize();
    }

    /**
     * 跑道形（stadium）环上的点：两条平行直线段 + 两个半圆端帽。
     *
     * <p>真实链环是这种形状，而不是椭圆 —— 椭圆的短轴端曲率远大于长轴端，
     * 环的线宽在视觉上会在两端变尖细。这里按**弧长**均匀参数化，使采样点在直段与
     * 圆弧上分布一致（若按角度参数化，圆角处采样会明显变疏）。
     *
     * <p>几何：直段沿 e1 方向、单条长 {@code 2*(major−minor)}，两端半圆半径 {@code minor}；
     * 于是环在 e1 方向总长 {@code 2*major}、e2 方向总宽 {@code 2*minor}，与原来椭圆的
     * 长短轴语义一致 —— **参数含义不变，只是换成了更真实的形状**。
     *
     * @param t 0..1 沿环一周的归一化弧长
     */
    private static Vec3 stadiumPoint(double t, Vec3 center, Vec3 e1, Vec3 e2,
                                     double major, double minor) {
        double half = Math.max(1e-6, major - minor);   // 直段的一半
        double straight = 2.0 * half;                  // 单条直段长
        double arcLen = Math.PI * minor;               // 单个半圆长
        double per = 2.0 * straight + 2.0 * arcLen;
        double s = (((t % 1.0) + 1.0) % 1.0) * per;    // 归一化到 [0, per)

        double u, v;                                   // (e1, e2) 平面内坐标
        if (s < straight) {                            // 第一段直线：−half → +half（下侧）
            u = -half + s;
            v = -minor;
        } else if (s < straight + arcLen) {            // +half 端半圆
            double a = (s - straight) / minor;
            u = half + minor * Math.sin(a);
            v = -minor * Math.cos(a);
        } else if (s < 2.0 * straight + arcLen) {      // 第二段直线：+half → −half（上侧）
            u = half - (s - straight - arcLen);
            v = minor;
        } else {                                       // −half 端半圆
            double a = (s - 2.0 * straight - arcLen) / minor;
            u = -half - minor * Math.sin(a);
            v = minor * Math.cos(a);
        }
        return new Vec3(
            center.x + u * e1.x + v * e2.x,
            center.y + u * e1.y + v * e2.y,
            center.z + u * e1.z + v * e2.z);
    }

    /**
     * 闭合中心线的管体扫掠：首尾相连、不封端盖。
     *
     * <p>与 {@link #sweepTube} 的区别有两点：切线用**环绕**的前后点（首尾互接），
     * 侧面在最后一段连回第 0 段；截面框架走 {@link #closedFrames}（带接缝修正）。
     * 环本身是闭合物，封端盖反而会在接缝处留下一堵面。
     *
     * @param loop 首尾点重合的中心线（{@code loop[m-1] == loop[0]}）
     */
    private static void sweepClosedLoop(List<Vec3> loop, int crossSec, double radius, double[][] prof,
                                        List<Point3d> verts, List<int[]> faces) {
        int m = loop.size() - 1;
        if (m < 3) return;
        int base = verts.size();
        List<Vec3[]> frames = closedFrames(loop);

        for (int i = 0; i < m; i++) {
            Vec3 p = loop.get(i);
            Vec3 n = frames.get(i)[0];
            Vec3 bn = frames.get(i)[1];
            for (int j = 0; j < crossSec; j++) {
                double cu = prof[j][0], cv = prof[j][1];
                verts.add(new Point3d(
                    p.x + radius * (cu * n.x + cv * bn.x),
                    p.y + radius * (cu * n.y + cv * bn.y),
                    p.z + radius * (cu * n.z + cv * bn.z)));
            }
        }

        for (int i = 0; i < m; i++) {
            int i2 = (i + 1) % m;
            for (int j = 0; j < crossSec; j++) {
                int j2 = (j + 1) % crossSec;
                int v00 = base + i * crossSec + j;
                int v10 = base + i2 * crossSec + j;
                int v11 = base + i2 * crossSec + j2;
                int v01 = base + i * crossSec + j2;
                faces.add(new int[]{v00, v10, v11});
                faces.add(new int[]{v00, v11, v01});
            }
        }
    }

    /** 闭环在第 i 点的切线（用环绕的前后点做中心差分）。 */
    private static Vec3 loopTangent(List<Vec3> loop, int i, int m) {
        Vec3 prev = loop.get((i - 1 + m) % m);
        Vec3 next = loop.get((i + 1) % m);
        Vec3 t = next.subtract(prev);
        if (t.length() < 1e-5) return new Vec3(0, 1, 0);
        return t.normalize();
    }

    /**
     * 闭环的截面框架（带**接缝修正**）。
     *
     * <p>直接对闭合曲线做平行传输有个问题：从第 0 点走到第 m-1 点、再绕回第 0 点时，
     * 累积法向通常**回不到出发点**（首点是用固定参考向量起手的）。这个错位会让截面在
     * 接缝处扭转甚至翻转，产生重叠顶点与截面交叉 —— 正是"空洞 / 残缺"的来源之一。
     *
     * <p>处理：先常规走一圈测出首尾错位角，再把它**均匀分摊**到整圈（第二遍按 i/m 逐步
     * 反向旋转）。这样接缝两侧自然对齐，整圈的扭转也被抹平。
     */
    private static List<Vec3[]> closedFrames(List<Vec3> loop) {
        int m = loop.size() - 1;
        List<Vec3[]> frames = new ArrayList<>(m);
        Vec3 prevN = null;
        for (int i = 0; i < m; i++) {
            Vec3 t = loopTangent(loop, i, m);
            Vec3 n;
            if (prevN == null) {
                n = frameSeed(t);
            } else {
                n = prevN.subtract(t.scale(prevN.dot(t)));
                if (n.length() < 1e-5) n = frameSeed(t);   // 急转导致传输退化：重启
            }
            n = n.normalize();
            frames.add(new Vec3[]{n, t.cross(n).normalize()});
            prevN = n;
        }

        // 首尾错位角：把末尾法向投影回起点截面，再与起点法向求有符号夹角
        Vec3 t0 = loopTangent(loop, 0, m);
        Vec3 nLast = frames.get(m - 1)[0];
        Vec3 proj = nLast.subtract(t0.scale(nLast.dot(t0)));
        if (proj.length() < 1e-5) return frames;          // 退化：放弃修正
        proj = proj.normalize();
        Vec3 n0 = frames.get(0)[0];
        Vec3 b0 = frames.get(0)[1];
        double total = Math.atan2(proj.dot(b0),
                                  Math.max(-1.0, Math.min(1.0, proj.dot(n0))));
        if (Math.abs(total) < 1e-6) return frames;        // 已经对齐

        List<Vec3[]> fixed = new ArrayList<>(m);
        for (int i = 0; i < m; i++) {
            Vec3 t = loopTangent(loop, i, m);
            Vec3 n = frames.get(i)[0];
            Vec3 b = frames.get(i)[1];
            double ang = -total * i / (double) m;
            double ca = Math.cos(ang), sa = Math.sin(ang);
            Vec3 nn = n.scale(ca).add(b.scale(sa)).normalize();
            fixed.add(new Vec3[]{nn, t.cross(nn).normalize()});
        }
        return fixed;
    }

    /** 星形：外顶点与内顶点交替，共 2n 点。 */
    private static double[][] starPolygon(int points, double inner) {
        int n = points * 2;
        double[][] p = new double[n][2];
        for (int j = 0; j < n; j++) {
            double angle = j * Math.PI / points;
            double r = (j % 2 == 0) ? 1.0 : inner;
            p[j][0] = Math.cos(angle) * r;
            p[j][1] = Math.sin(angle) * r;
        }
        return p;
    }

    private List<Vec3> sampleCurve(List gazmos) {
        if (mode == Mode.BRESENHAM) {
            return sampleBresenham(gazmos);
        }
        int n = gazmos.size();
        Vec3[] pts = new Vec3[n];
        for (int i = 0; i < n; i++) {
            var g = (com.moulberry.axiom.gizmo.Gizmo) gazmos.get(i);
            pts[i] = g.getInterpPosition();
        }
        if (mode == Mode.CATENARY) {
            return sampleCatenary(pts);
        }
        if (mode == Mode.CATMULL_ROM) {
            return sampleCatmullRom(pts);
        }
        return sampleBezier(pts);
    }

    /**
     * 悬链线采样：在**每一对相邻控制点之间**生成一段悬链（与 BRESENHAM 同为逐段语义）。
     *
     * <p>放 3 个点就是两段悬链首尾相接，而不是一条穿过所有控制点的样条。每段只用自己的
     * 两个端点和共同的 {@link #curveSlack} 松弛度，在各自的竖直平面内下垂，段长不同也不会
     * 互相影响。拼接时去掉与上一段重复的首点，避免零长度段让管体网格产生退化三角形。
     */
    private List<Vec3> sampleCatenary(Vec3[] pts) {
        List<Vec3> result = new ArrayList<>();
        for (int i = 0; i < pts.length - 1; i++) {
            Vec3 a = pts[i], bb = pts[i + 1];
            double dist = a.distanceTo(bb);
            // 采样密度按段长给：至少 16 段，越长的段越密（松弛度大时曲线更弯，需要更密）
            int seg = Math.max(16, (int) Math.round(dist * 12));
            List<Vec3> one = CurveMath.catenary(a, bb, curveSlack, seg + 1);
            for (int k = (i == 0 ? 0 : 1); k < one.size(); k++) {
                result.add(one.get(k));
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private List<Vec3> sampleBresenham(List gizmos) {
        List<Vec3> result = new ArrayList<>();
        for (int i = 0; i < gizmos.size() - 1; i++) {
            var g0 = (com.moulberry.axiom.gizmo.Gizmo) gizmos.get(i);
            var g1 = (com.moulberry.axiom.gizmo.Gizmo) gizmos.get(i + 1);
            Vec3 a = g0.getInterpPosition();
            Vec3 b = g1.getInterpPosition();
            double dist = a.distanceTo(b);
            double spacing = Math.max(0.1, tubeRadius * 0.5);
            int steps = Math.max(1, (int)(dist / spacing));
            for (int s = 0; s <= steps; s++) {
                double t = (double)s / steps;
                result.add(new Vec3(
                    a.x + (b.x - a.x) * t,
                    a.y + (b.y - a.y) * t,
                    a.z + (b.z - a.z) * t));
            }
        }
        return result;
    }

    private List<Vec3> sampleCatmullRom(Vec3[] pts) {
        int res = 1 << subdivLevel;
        int samples = (pts.length - 1) * res + 1;
        List<Vec3> result = new ArrayList<>(samples);
        for (int i = 0; i < samples; i++) {
            double t = (double)i / (samples - 1);
            double f = t * (pts.length - 1);
            int seg = (int)f;
            double frac = f - seg;
            if (i == 0) { result.add(pts[0]); }
            else if (i == samples - 1) { result.add(pts[pts.length - 1]); }
            else {
                int p0 = Math.max(0, seg - 1);
                int p1 = seg;
                int p2 = Math.min(pts.length - 1, seg + 1);
                int p3 = Math.min(pts.length - 1, seg + 2);
                result.add(CurveMath.catmullRomUniform(pts[p0], pts[p1], pts[p2], pts[p3], frac));
            }
        }
        return result;
    }

    private List<Vec3> sampleBezier(Vec3[] pts) {
        int n = pts.length;
        int res = 1 << subdivLevel;
        int samples = (n - 1) * res + 1;
        List<Vec3> result = new ArrayList<>(samples);
        for (int i = 0; i < samples; i++) {
            double t = (double)i / (samples - 1);
            result.add(CurveMath.bezierCurve(Arrays.asList(pts), t));
        }
        return result;
    }

    private int hash() {
        int h = mode.ordinal();
        h = 31 * h + Float.floatToIntBits(tubeRadius);
        h = 31 * h + subdivLevel;
        // 路径放样：造型与全部造型参数都要参与，否则改参数不会触发网格重算。
        // curveSlack 也一并纳入（此前靠滑块手动 lastGizmoHash=0 兜着）。
        h = 31 * h + style.ordinal();
        h = 31 * h + profileSides;
        h = 31 * h + Float.floatToIntBits(starInner);
        h = 31 * h + Float.floatToIntBits(coilRadius);
        h = 31 * h + Float.floatToIntBits(coilPitch);
        h = 31 * h + Float.floatToIntBits(chainWire);
        h = 31 * h + Float.floatToIntBits(chainSpacing);
        h = 31 * h + Float.floatToIntBits(chainAspect);
        h = 31 * h + chainTilt;
        h = 31 * h + Float.floatToIntBits(curveSlack);
        // 树枝造型：六个参数都会改变树的形状，必须全部参与
        h = 31 * h + Float.floatToIntBits(branchSpacing);
        h = 31 * h + branchDepth;
        h = 31 * h + Float.floatToIntBits(branchAngle);
        h = 31 * h + Float.floatToIntBits(branchLength);
        h = 31 * h + Float.floatToIntBits(branchTaper);
        h = 31 * h + Float.floatToIntBits(branchJitter);
        h = 31 * h + Float.floatToIntBits(featherSpacing);
        h = 31 * h + Float.floatToIntBits(featherAngle);
        h = 31 * h + Float.floatToIntBits(featherLength);
        h = 31 * h + Float.floatToIntBits(featherTaper);
        h = 31 * h + Float.floatToIntBits(featherProfile);
        h = 31 * h + Float.floatToIntBits(nodedPitch);
        h = 31 * h + Float.floatToIntBits(nodedStrength);
        h = 31 * h + Float.floatToIntBits(nodedBias);
        h = 31 * h + Float.floatToIntBits(nodedDuty);
        h = 31 * h + Float.floatToIntBits(nodedOffsetAngle);
        h = 31 * h + Float.floatToIntBits(nodedTaper);
        h = 31 * h + Float.floatToIntBits(finAmp);
        h = 31 * h + finLobes;
        h = 31 * h + finWave;
        h = 31 * h + Float.floatToIntBits(finTwist);
        h = 31 * h + Float.floatToIntBits(ribSpacing);
        h = 31 * h + Float.floatToIntBits(ribRun);
        h = 31 * h + Float.floatToIntBits(ribDrop);
        h = 31 * h + Float.floatToIntBits(ribRadius);
        h = 31 * h + Float.floatToIntBits(ribProfile);
        h = 31 * h + ribSeg;
        // 自然因素：每一项都会改变树的形状
        h = 31 * h + Float.floatToIntBits(branchGravity);
        h = 31 * h + Float.floatToIntBits(branchWindDir);
        h = 31 * h + Float.floatToIntBits(branchWind);
        h = 31 * h + Float.floatToIntBits(branchWindGain);
        h = 31 * h + Float.floatToIntBits(branchLightAzim);
        h = 31 * h + Float.floatToIntBits(branchLightElev);
        h = 31 * h + Float.floatToIntBits(branchPhoto);
        h = 31 * h + Float.floatToIntBits(branchShade);
        // 逐点渐变：总开关与每条通道的覆盖状态/数值/缓动都要参与，
        // 否则改半径或盘绕半径不会触发网格重算
        h = 31 * h + (perPointRadius ? 1 : 0);
        h = 31 * h + Float.floatToIntBits(rollTurns);
        for (PointParam pp : pointParams) {
            h = 31 * h + mixChannel(pp.radius);
            h = 31 * h + mixChannel(pp.coil);
        }
        for (var g : gizmoList.getGizmos()) {
            var v = g.getInterpPosition();
            h = 31 * h + Float.floatToIntBits((float) v.x);
            h = 31 * h + Float.floatToIntBits((float) v.y);
            h = 31 * h + Float.floatToIntBits((float) v.z);
        }
        return h;
    }

    // 网格缓存作废与「清空控制点 + 丢历史」都已上提到基类，这里不再各写一份：
    //   onGizmosChanged()        —— 控制点被改动后的统一收尾（作废缓存）
    //   clearGizmosAndHistory()  —— 清空控制点并丢弃 gizmo 历史
    //   clearGizmosUndoably()    —— 清空但保留一条可撤销历史（UI 的「清空控制点」按钮）

    /**
     * 体素化并写入世界。
     *
     * @return 是否真的写入了世界；{@code false} 表示控制点不足 / 曲线退化 / 结果为空，
     *         调用方**不应**把它当成一次成功的执行去清空控制点。
     */
    private boolean executeVoxel(AdditionalUndoOperation undoOp) {
        var gizmos = gizmoList.getGizmos();
        int minPts = minControlPoints();
        if (gizmos.size() < minPts) return false;

        List<Vec3> curve = sampleCurve(gizmos);
        if (curve.size() < 2) return false;

        if (com.morescript.ide.MoreScriptConfig.isMetaballEnabled()) {
            double[] sources = new double[curve.size() * 4];
            for (int i = 0; i < curve.size(); i++) {
                Vec3 p = curve.get(i);
                sources[i * 4] = p.x;
                sources[i * 4 + 1] = p.y;
                sources[i * 4 + 2] = p.z;
                sources[i * 4 + 3] = tubeRadius;
            }
            VoxelizationHelper.BlockResolver resolver = (x, y, z, ty, fill) -> palette.resolve(ty);
            return VoxelizationHelper.executeMetaball(
                sources, com.morescript.ide.MoreScriptConfig.getMetaballThreshold(),
                variants,   // 用基类的开关（此前硬编码 all()，UI 改了也不生效）
                debug, resolver, undoOp
            ) != null;
        }

        meshThrottle.reset();   // 执行必须用最新参数生成的网格，不能被节流挡在旧网格上
        computeMesh();
        if (cachedFaces == null || cachedVertices == null) return false;
        return VoxelizationHelper.executeVoxel(
            cachedVertices, cachedFaces, false,
            variants,   // 同上
            debug,
            (x, y, z, ty, fill) -> palette.resolve(ty),
            undoOp
        ) != null;
    }

    @Override
    public void displayImguiOptions() {
        // 模式下拉：改为遍历枚举 —— 新增曲线模式不必再回来加一段重复的 selectable
        if (ImGui.beginCombo("##lineMode", modeName(mode))) {
            for (Mode m : Mode.values()) {
                if (ImGui.selectable(modeName(m), mode == m)) {
                    mode = m;
                    lastGizmoHash = 0;
                }
            }
            ImGui.endCombo();
        }
        ImGui.separator();

        int n = gizmoList.getGizmos().size();
        if (n > 0) {
            if (ImGui.button(I18n.get("tool.common.clear_points"))) {
                // 基类的可撤销清空：一条 (SetGizmos, ClearGizmos) 历史，Ctrl+Z 可整体恢复。
                // 此前用 while(undo) 逐个回退，会留下 N 条 redo 记录并让位置指针停在栈底。
                clearGizmosUndoably();
            }
            ImGui.sameLine();
        }
        ImGuiSafe.text(I18n.get("tool.line.control_points", n));
        if (n == 0) ImGuiSafe.textDisabled(I18n.get("tool.line.hint_empty"));
        else {
            int min = minControlPoints();
            if (n >= min) ImGuiSafe.textDisabled(I18n.get("tool.modelling.live_preview"));
            else ImGuiSafe.textDisabled(I18n.get("tool.modelling.need_points", min - n));
        }

        // 「重置参数」：参数在本工具内是跨执行持续的（画完一条线接着画下一条会沿用设置），
        // 所以需要一个显式出口把造型与全部参数清回默认。放在控制点列表**之外**，
        // 这样没有控制点时也能重置（例如先调好参数才发现方向不对）。
        if (ImGui.button(I18n.get("tool.line.reset_state"))) {
            resetState();
        }
        ImGuiSafe.textDisabled(I18n.get("tool.line.reset_state_hint"));

        ImGui.separator();

        // ---- 路径放样造型 ----
        // metaball 模式下 executeVoxel 走的是"沿曲线生成圆柱团"的分支，造型与全部造型参数
        // 都不参与 —— 给出明确提示，避免"切了造型却没生效"的困惑。
        if (com.morescript.ide.MoreScriptConfig.isMetaballEnabled()) {
            ImGuiSafe.textDisabled(I18n.get("tool.line.style_metaball_hint"));
        }
        if (ImGui.beginCombo("##lineStyle", styleName(style))) {
            for (Style s : Style.values()) {
                if (ImGui.selectable(styleName(s), style == s)) {
                    style = s;
                    lastGizmoHash = 0;
                }
            }
            ImGui.endCombo();
        }

        // 管半径：CHAIN 不使用它（环的粗细由"线径"决定），显示出来只会让人以为调它有用
        // （拖了不生效，还会 trigger 一次整串环网格重算）。
        if (style != Style.CHAIN) {
            float[] rad = {tubeRadius};
            ImGui.sliderFloat(I18n.get("tool.line.tube_radius"), rad, 0.5f, 5.0f, "%.1f");
            if (Math.abs(rad[0] - tubeRadius) > 0.001f) {
                tubeRadius = rad[0];
                // 未开启覆盖的控制点跟随全局值 —— 否则逐点面板会显示过期数字
                syncPointParamDefaults();
                lastGizmoHash = 0;
            }
        }

        // ---- 逐点半径（沿路径的半径渐变）----
        // 总开关默认关闭：关闭时整条曲线使用全局半径，代码路径与加入本功能前一致。
        // 注意：ImGui.checkbox(String, boolean) 是**传值**重载 —— Java 值传递，参数不会被回写，
        // 返回值只表示"是否被点击"。所以必须自己取反；若写成 `perPointRadius = ppr`
        // 就等于把旧值赋回去，复选框永远点不动。
        boolean ppr = perPointRadius;
        if (ImGui.checkbox(I18n.get("tool.line.per_point_radius"), ppr)) {
            perPointRadius = !ppr;
            ensurePointParams();
            lastGizmoHash = 0;
        }
        if (perPointRadius) {
            ensurePointParams();
            int cnt = gizmoList.getGizmos().size();
            int sel = gizmoList.getActiveGizmoIndex();
            if (style == Style.CHAIN) {
                // 锁链的环是一个个独立个体，"逐点渐变"在那里语义不成立，明确告知而不是静默无效
                ImGuiSafe.textDisabled(I18n.get("tool.line.per_point_chain_unsupported"));
            } else if (cnt == 0) {
                ImGuiSafe.textDisabled(I18n.get("tool.line.per_point_radius_no_points"));
            } else if (sel < 0 || sel >= pointParams.size()) {
                ImGuiSafe.textDisabled(I18n.get("tool.line.per_point_radius_pick", cnt));
            } else {
                boolean coilStyle = (style == Style.SPRING || style == Style.TWIST);
                PointParam pp = pointParams.get(sel);
                ImGuiSafe.text(I18n.get("tool.line.per_point_radius_current", sel + 1, cnt));

                // 通道 1：截面类 = 管径；盘绕类 = 股线自身粗细
                renderChannel(pp.radius,
                    coilStyle ? "tool.line.override_wire" : "tool.line.override_radius",
                    coilStyle ? "tool.line.wire_value" : "tool.line.override_radius_value",
                    0.5f, 5.0f, "r");

                // 通道 2：盘绕半径 —— 它的渐变就是"锥形弹簧"，只对盘绕类有意义
                if (coilStyle) {
                    renderChannel(pp.coil,
                        "tool.line.override_coil", "tool.line.coil_value",
                        0.2f, 6.0f, "c");
                }
                ImGuiSafe.textDisabled(I18n.get("tool.line.per_point_radius_hint"));
            }
        }

        // ---- 造型参数（按造型分组，只显示当前造型相关的滑块）----
        //
        // 所有滑块都用 clampInt/clampFloat 预钳位：存储值可能来自另一个造型的更大范围
        // （例如 profileSides 在 POLYGON 可到 16、STAR 只到 12），而 ImGui 的 SliderScalar
        // 对越界输入会 IM_ASSERT 中断。
        switch (style) {
            case POLYGON -> {
                int[] sides = {clampInt(profileSides, 3, 16)};
                ImGui.sliderInt(I18n.get("tool.line.profile_sides"), sides, 3, 16);
                if (sides[0] != profileSides) { profileSides = sides[0]; lastGizmoHash = 0; }
            }
            case STAR -> {
                // STAR 的变量含义是"星角数"（实际顶点数为 2n），与 POLYGON 的"边数"不是一回事，
                // 因此用独立文案；范围也比 POLYGON 窄，显示前必须预钳位。
                int[] pts = {clampInt(profileSides, 3, 12)};
                ImGui.sliderInt(I18n.get("tool.line.star_points"), pts, 3, 12);
                if (pts[0] != profileSides) { profileSides = pts[0]; lastGizmoHash = 0; }
                float[] si = {starInner};
                ImGui.sliderFloat(I18n.get("tool.line.star_inner"), si, 0.1f, 0.9f, "%.2f");
                if (Math.abs(si[0] - starInner) > 0.001f) { starInner = si[0]; lastGizmoHash = 0; }
            }
            case SPRING, TWIST -> {
                float[] cr = {coilRadius};
                ImGui.sliderFloat(I18n.get("tool.line.coil_radius"), cr, 0.2f, 6.0f, "%.1f");
                if (Math.abs(cr[0] - coilRadius) > 0.001f) {
                    coilRadius = cr[0];
                    syncPointParamDefaults();   // 未覆盖的点跟随全局盘绕半径
                    lastGizmoHash = 0;
                }
                float[] cp = {coilPitch};
                ImGui.sliderFloat(I18n.get("tool.line.coil_pitch"), cp, 0.2f, 8.0f, "%.1f");
                if (Math.abs(cp[0] - coilPitch) > 0.001f) { coilPitch = cp[0]; lastGizmoHash = 0; }
            }
            case CHAIN -> {
                float[] cw = {chainWire};
                ImGui.sliderFloat(I18n.get("tool.line.chain_wire"), cw, 0.1f, 1.5f, "%.2f");
                if (Math.abs(cw[0] - chainWire) > 0.001f) { chainWire = cw[0]; lastGizmoHash = 0; }
                float[] cs = {chainSpacing};
                ImGui.sliderFloat(I18n.get("tool.line.chain_spacing"), cs, 0.4f, 6.0f, "%.1f");
                if (Math.abs(cs[0] - chainSpacing) > 0.001f) { chainSpacing = cs[0]; lastGizmoHash = 0; }
                float[] ca = {chainAspect};
                ImGui.sliderFloat(I18n.get("tool.line.chain_aspect"), ca, 1.0f, 3.0f, "%.2f");
                if (Math.abs(ca[0] - chainAspect) > 0.001f) { chainAspect = ca[0]; lastGizmoHash = 0; }
                // 交错角收窄到 0..90：环的点集对 e2→−e2 不变，所以 180 与 0 生成**逐点相同**的
                // 几何，实际生效值只是 chainTilt mod 180（原来 0..180 把每个角度覆盖了两遍）。
                int[] ct = {clampInt(chainTilt, 0, 90)};
                ImGui.sliderInt(I18n.get("tool.line.chain_tilt"), ct, 0, 90);
                if (ct[0] != chainTilt) { chainTilt = ct[0]; lastGizmoHash = 0; }
                if (chainTilt == 0) {
                    ImGuiSafe.textDisabled(I18n.get("tool.line.chain_tilt_flat_hint"));
                }
                if (chainClampedHint) {
                    ImGuiSafe.textDisabled(I18n.get("tool.line.chain_clamped_hint", MAX_CHAIN_LINKS));
                }
            }
            case BRANCH -> {
                float[] bs = {branchSpacing};
                ImGui.sliderFloat(I18n.get("tool.line.branch_spacing"), bs, 0.3f, 8.0f, "%.1f");
                if (Math.abs(bs[0] - branchSpacing) > 0.001f) { branchSpacing = bs[0]; lastGizmoHash = 0; }

                int[] bd = {clampInt(branchDepth, 0, 3)};
                ImGui.sliderInt(I18n.get("tool.line.branch_depth"), bd, 0, 3);
                if (bd[0] != branchDepth) { branchDepth = bd[0]; lastGizmoHash = 0; }

                float[] ba = {branchAngle};
                ImGui.sliderFloat(I18n.get("tool.line.branch_angle"), ba, 5.0f, 85.0f, "%.0f");
                if (Math.abs(ba[0] - branchAngle) > 0.001f) { branchAngle = ba[0]; lastGizmoHash = 0; }

                float[] bl = {branchLength};
                ImGui.sliderFloat(I18n.get("tool.line.branch_length"), bl, 0.2f, 3.0f, "%.2f");
                if (Math.abs(bl[0] - branchLength) > 0.001f) { branchLength = bl[0]; lastGizmoHash = 0; }

                float[] bt = {branchTaper};
                ImGui.sliderFloat(I18n.get("tool.line.branch_taper"), bt, 0.2f, 0.95f, "%.2f");
                if (Math.abs(bt[0] - branchTaper) > 0.001f) { branchTaper = bt[0]; lastGizmoHash = 0; }

                float[] bj = {branchJitter};
                ImGui.sliderFloat(I18n.get("tool.line.branch_jitter"), bj, 0.0f, 1.0f, "%.2f");
                if (Math.abs(bj[0] - branchJitter) > 0.001f) { branchJitter = bj[0]; lastGizmoHash = 0; }

                // 树的形状由控制点位置哈希决定：移动控制点会"重新长一棵"，这是预期行为
                ImGuiSafe.textDisabled(I18n.get("tool.line.branch_seed_hint"));
                if (branchClampedHint) {
                    ImGuiSafe.textDisabled(I18n.get("tool.line.branch_clamped_hint", MAX_BRANCH_TWIGS));
                }

                // ---- 自然因素（可折叠；默认全为 0 ⇒ 不影响树形）----
                if (ImGui.collapsingHeader(I18n.get("tool.line.branch_env"))) {
                    float[] gv = {branchGravity};
                    ImGui.sliderFloat(I18n.get("tool.line.branch_gravity"), gv, -1.0f, 1.0f, "%.2f");
                    if (Math.abs(gv[0] - branchGravity) > 0.001f) { branchGravity = gv[0]; lastGizmoHash = 0; }
                    ImGuiSafe.textDisabled(I18n.get("tool.line.branch_gravity_hint"));

                    float[] wd = {branchWindDir};
                    ImGui.sliderFloat(I18n.get("tool.line.branch_wind_dir"), wd, 0f, 360f, "%.0f");
                    if (Math.abs(wd[0] - branchWindDir) > 0.01f) { branchWindDir = wd[0]; lastGizmoHash = 0; }

                    float[] ws = {branchWind};
                    ImGui.sliderFloat(I18n.get("tool.line.branch_wind"), ws, 0f, 1.0f, "%.2f");
                    if (Math.abs(ws[0] - branchWind) > 0.001f) { branchWind = ws[0]; lastGizmoHash = 0; }

                    float[] wg = {branchWindGain};
                    ImGui.sliderFloat(I18n.get("tool.line.branch_wind_gain"), wg, 0f, 2.0f, "%.2f");
                    if (Math.abs(wg[0] - branchWindGain) > 0.001f) { branchWindGain = wg[0]; lastGizmoHash = 0; }

                    float[] la = {branchLightAzim};
                    ImGui.sliderFloat(I18n.get("tool.line.branch_light_azim"), la, 0f, 360f, "%.0f");
                    if (Math.abs(la[0] - branchLightAzim) > 0.01f) { branchLightAzim = la[0]; lastGizmoHash = 0; }

                    float[] le = {branchLightElev};
                    ImGui.sliderFloat(I18n.get("tool.line.branch_light_elev"), le, 5f, 89f, "%.0f");
                    if (Math.abs(le[0] - branchLightElev) > 0.01f) { branchLightElev = le[0]; lastGizmoHash = 0; }

                    float[] ph = {branchPhoto};
                    ImGui.sliderFloat(I18n.get("tool.line.branch_photo"), ph, 0f, 1.0f, "%.2f");
                    if (Math.abs(ph[0] - branchPhoto) > 0.001f) { branchPhoto = ph[0]; lastGizmoHash = 0; }

                    float[] sh = {branchShade};
                    ImGui.sliderFloat(I18n.get("tool.line.branch_shade"), sh, 0f, 1.0f, "%.2f");
                    if (Math.abs(sh[0] - branchShade) > 0.001f) { branchShade = sh[0]; lastGizmoHash = 0; }
                    ImGuiSafe.textDisabled(I18n.get("tool.line.branch_shade_hint"));
                }
            }
            case FEATHER -> {
                float[] fs = {featherSpacing};
                ImGui.sliderFloat(I18n.get("tool.line.feather_spacing"), fs, 0.4f, 4.0f, "%.2f");
                if (Math.abs(fs[0] - featherSpacing) > 0.001f) { featherSpacing = fs[0]; lastGizmoHash = 0; }

                float[] fa = {featherAngle};
                ImGui.sliderFloat(I18n.get("tool.line.feather_angle"), fa, 10f, 85f, "%.0f");
                if (Math.abs(fa[0] - featherAngle) > 0.001f) { featherAngle = fa[0]; lastGizmoHash = 0; }

                float[] fl = {featherLength};
                ImGui.sliderFloat(I18n.get("tool.line.feather_length"), fl, 0.3f, 6.0f, "%.2f");
                if (Math.abs(fl[0] - featherLength) > 0.001f) { featherLength = fl[0]; lastGizmoHash = 0; }

                float[] ft = {featherTaper};
                ImGui.sliderFloat(I18n.get("tool.line.feather_taper"), ft, 0.2f, 0.95f, "%.2f");
                if (Math.abs(ft[0] - featherTaper) > 0.001f) { featherTaper = ft[0]; lastGizmoHash = 0; }

                float[] fpv = {featherProfile};
                ImGui.sliderFloat(I18n.get("tool.line.feather_profile"), fpv, 0f, 1.0f, "%.2f");
                if (Math.abs(fpv[0] - featherProfile) > 0.001f) { featherProfile = fpv[0]; lastGizmoHash = 0; }

                ImGuiSafe.textDisabled(I18n.get("tool.line.feather_hint"));
            }
            case NODED -> {
                float[] np = {nodedPitch};
                ImGui.sliderFloat(I18n.get("tool.line.noded_pitch"), np, 0.3f, 10.0f, "%.2f");
                if (Math.abs(np[0] - nodedPitch) > 0.001f) { nodedPitch = np[0]; lastGizmoHash = 0; }

                float[] ns = {nodedStrength};
                ImGui.sliderFloat(I18n.get("tool.line.noded_strength"), ns, 0f, 1.0f, "%.2f");
                if (Math.abs(ns[0] - nodedStrength) > 0.001f) { nodedStrength = ns[0]; lastGizmoHash = 0; }

                float[] nb = {nodedBias};
                ImGui.sliderFloat(I18n.get("tool.line.noded_bias"), nb, 0f, 1.0f, "%.2f");
                if (Math.abs(nb[0] - nodedBias) > 0.001f) { nodedBias = nb[0]; lastGizmoHash = 0; }
                // 让用户看懂这个滑块在做什么：0 = 竹节，1 = 脊椎，中间 = 蠕虫
                if (nodedBias < 0.05f) ImGuiSafe.textDisabled(I18n.get("tool.line.noded_bias_bamboo"));
                else if (nodedBias > 0.95f) ImGuiSafe.textDisabled(I18n.get("tool.line.noded_bias_spine"));
                else ImGuiSafe.textDisabled(I18n.get("tool.line.noded_bias_mixed"));

                float[] nd = {nodedDuty};
                ImGui.sliderFloat(I18n.get("tool.line.noded_duty"), nd, 0.05f, 0.95f, "%.2f");
                if (Math.abs(nd[0] - nodedDuty) > 0.001f) { nodedDuty = nd[0]; lastGizmoHash = 0; }

                float[] ntp = {nodedTaper};
                ImGui.sliderFloat(I18n.get("tool.line.noded_taper"), ntp, 0f, 0.8f, "%.2f");
                if (Math.abs(ntp[0] - nodedTaper) > 0.001f) { nodedTaper = ntp[0]; lastGizmoHash = 0; }

                float[] noa = {nodedOffsetAngle};
                ImGui.sliderFloat(I18n.get("tool.line.noded_offset_angle"), noa, 0f, 360f, "%.0f");
                if (Math.abs(noa[0] - nodedOffsetAngle) > 0.01f) { nodedOffsetAngle = noa[0]; lastGizmoHash = 0; }

                ImGuiSafe.textDisabled(I18n.get("tool.line.noded_hint"));
            }
            case FINNED -> {
                int[] fl = {clampInt(finLobes, 2, 24)};
                ImGui.sliderInt(I18n.get("tool.line.fin_lobes"), fl, 2, 24);
                if (fl[0] != finLobes) { finLobes = fl[0]; lastGizmoHash = 0; }

                float[] fa = {finAmp};
                ImGui.sliderFloat(I18n.get("tool.line.fin_amp"), fa, 0f, 1.5f, "%.2f");
                if (Math.abs(fa[0] - finAmp) > 0.001f) { finAmp = fa[0]; lastGizmoHash = 0; }

                // 波形下拉：这是"一个旋钮换一族造型"的入口
                int cw = clampInt(finWave, 0, 2);
                if (ImGui.beginCombo(I18n.get("tool.line.fin_wave") + "##finWave", finWaveName(cw))) {
                    for (int k = 0; k < 3; k++) {
                        if (ImGui.selectable(finWaveName(k), cw == k)) {
                            finWave = k;
                            lastGizmoHash = 0;
                        }
                    }
                    ImGui.endCombo();
                }

                float[] ft = {finTwist};
                ImGui.sliderFloat(I18n.get("tool.line.fin_twist"), ft, -180f, 180f, "%.0f");
                if (Math.abs(ft[0] - finTwist) > 0.01f) { finTwist = ft[0]; lastGizmoHash = 0; }
                if (Math.abs(finTwist) > 0.5f) {
                    ImGuiSafe.textDisabled(I18n.get("tool.line.fin_twist_hint"));
                }

                ImGuiSafe.textDisabled(I18n.get("tool.line.fin_hint"));
            }
            case RIBCAGE -> {
                float[] rs = {ribSpacing};
                ImGui.sliderFloat(I18n.get("tool.line.rib_spacing"), rs, 0.5f, 10.0f, "%.2f");
                if (Math.abs(rs[0] - ribSpacing) > 0.001f) { ribSpacing = rs[0]; lastGizmoHash = 0; }

                float[] rr = {ribRun};
                ImGui.sliderFloat(I18n.get("tool.line.rib_run"), rr, 0.2f, 8.0f, "%.2f");
                if (Math.abs(rr[0] - ribRun) > 0.001f) { ribRun = rr[0]; lastGizmoHash = 0; }

                float[] rd = {ribDrop};
                ImGui.sliderFloat(I18n.get("tool.line.rib_drop"), rd, 0f, 8.0f, "%.2f");
                if (Math.abs(rd[0] - ribDrop) > 0.001f) { ribDrop = rd[0]; lastGizmoHash = 0; }

                float[] rrad = {ribRadius};
                ImGui.sliderFloat(I18n.get("tool.line.rib_radius"), rrad, 0.05f, 1.0f, "%.2f");
                if (Math.abs(rrad[0] - ribRadius) > 0.001f) { ribRadius = rrad[0]; lastGizmoHash = 0; }

                float[] rp = {ribProfile};
                ImGui.sliderFloat(I18n.get("tool.line.rib_profile"), rp, 0f, 1.0f, "%.2f");
                if (Math.abs(rp[0] - ribProfile) > 0.001f) { ribProfile = rp[0]; lastGizmoHash = 0; }

                int[] rsegI = {clampInt(ribSeg, 3, 24)};
                ImGui.sliderInt(I18n.get("tool.line.rib_seg"), rsegI, 3, 24);
                if (rsegI[0] != ribSeg) { ribSeg = rsegI[0]; lastGizmoHash = 0; }

                ImGuiSafe.textDisabled(I18n.get("tool.line.rib_hint"));
                if (ribClampedHint) {
                    ImGuiSafe.textDisabled(I18n.get("tool.line.rib_clamped_hint", MAX_RIBS));
                }
            }
            default -> { }
        }

        // ---- 沿路径自转 ----
        // 只有非圆截面看得出效果（圆管旋转后与原样重合），所以仅在这三种造型下显示。
        if (style == Style.SQUARE || style == Style.POLYGON || style == Style.STAR) {
            float[] rt = {rollTurns};
            if (ImGui.sliderFloat(I18n.get("tool.line.roll_turns"), rt, -4.0f, 4.0f, "%.2f")) {
                rollTurns = rt[0];
                lastGizmoHash = 0;
            }
        }

        // 细分精度只对"过控制点的样条"有意义：BRESENHAM 与悬链线都是逐段采样，
        // 密度由段长决定，所以这里不显示（否则会让人以为调它有用）。
        if (!isSegmentMode(mode)) {
            int[] subdiv = {subdivLevel};
            ImGui.sliderInt(I18n.get("tool.line.subdiv"), subdiv, 1, 5);
            if (subdiv[0] != subdivLevel) { subdivLevel = subdiv[0]; lastGizmoHash = 0; }
        }

        // ---- 悬链线的形状参数 ----
        // 松弛度 = 绳长 / 两点直线距离，是相对量：1.0 绷直，越大越松垂。这样不管段多长
        // 都看得出下垂，不会像固定下垂格数那样在长段上被拉平成斜线。
        if (mode == Mode.CATENARY) {
            float[] sl = {curveSlack};
            ImGui.sliderFloat(I18n.get("tool.line.curve_slack"), sl, 1.0f, 3.0f, "%.2f");
            if (Math.abs(sl[0] - curveSlack) > 0.001f) { curveSlack = sl[0]; lastGizmoHash = 0; }
        }

        ImGui.separator();
        renderKeepOnExecuteCheckbox();
        ImGui.separator();
        // 变体选择：折叠菜单 + 配置开关 + 色板由 VariantSelector 统一处理。
        //
        // 此前这里是一段**失效**的实现：
        //   boolean[] toggles = {false, false, false, false, false, false, false};
        //   palette.renderImGui("linetool", toggles);
        // 两个问题叠加 —— ① 硬编码全 false，勾选框初始全不勾；
        // ② toggles 是临时数组，palette 改完后**没有写回 variants**，
        //    所以用户勾了任何一项都不会保存，变体选择器完全不可用。
        renderVariantToggles("linetool", () -> presetWidget.displayImGui());
        ImGui.separator();
        if (ImGui.collapsingHeader(I18n.get("tool.common.debug"))) {
            renderDebugSection(false);
        }
    }

    @Override
    public UserAction.ActionResult callAction(UserAction action, Object data) {
        switch (action) {
            case LEFT_MOUSE -> { if (gizmoList.leftClick()) return UserAction.ActionResult.USED_STOP; }
            case RIGHT_MOUSE -> {
                var hit = Tool.raycastBlock();
                if (hit != null) { gizmoList.addGizmo(Vec3.atCenterOf(hit.getBlockPos())); onGizmosChanged(); }
                return UserAction.ActionResult.USED_STOP;
            }
            // UNDO/REDO/DELETE 一律「真的改动了才消费事件」：返回 false 时落到方法末尾的
            // NOT_HANDLED，交给 Axiom 撤销世界修改（并触发 LineUndoOp 还原控制点）。
            // 这是 Axiom 官方 ModellingTool 的契约，也是此前"线条撤不掉"的根因 ——
            // 老代码无条件 return USED_STOP，控制点为空时把撤销整个吞掉了。
            case UNDO -> { if (undoGizmos()) return UserAction.ActionResult.USED_STOP; }
            case REDO -> { if (redoGizmos()) return UserAction.ActionResult.USED_STOP; }
            case DELETE -> { if (deleteGizmo()) return UserAction.ActionResult.USED_STOP; }
            case ENTER -> {
                // 控制点不足 / 曲线退化 / 结果为空时什么都不做，控制点原样留着让用户接着补点。
                // 此前不分成功与否都会清空控制点 —— 只放一个点按回车，点就白放了。
                if (executeVoxel(new LineUndoOp())) {
                    if (keepOnExecute) {
                        // 保留控制点供再次执行，但「添加控制点」的历史已经用完了，一并丢掉，
                        // 否则 Ctrl+Z 会先去回退控制点，要按 N+1 次才能撤销这次世界修改。
                        dropGizmoHistory();
                    } else {
                        clearGizmosAndHistory();
                    }
                }
                return UserAction.ActionResult.USED_STOP;
            }
            default -> { return UserAction.ActionResult.NOT_HANDLED; }
        }
        return UserAction.ActionResult.NOT_HANDLED;
    }

    @Override public void reset() {
        onGizmosChanged();
    }

    /**
     * 撤销世界修改时恢复线条的控制点与参数。
     *
     * <p>控制点的快照与重建由基类 {@link GizmoSnapshotUndoOp} 统一处理（顺带修掉了旧实现
     * 「走 ToolManager.getCurrentTool()，切走工具就不还原」和「while(undo) 把历史搅乱」
     * 两个问题），这里只补线条自己的参数状态。
     */
    private class LineUndoOp extends GizmoSnapshotUndoOp {
        private final Mode modeSnap;
        private final float tubeRadiusSnap;
        private final int subdivLevelSnap;
        // 路径放样：造型与全部造型参数一并快照。
        // 目前 executeVoxel 不改这些字段，所以暂时无可观察差异；但一旦参数在构建路径里
        // 被归一化/联动（例如盘绕的 pitch/cr 会被几何约束抬高），撤销就必须能还原原值。
        private final Style styleSnap;
        private final int profileSidesSnap;
        private final float starInnerSnap;
        private final float coilRadiusSnap;
        private final float coilPitchSnap;
        private final float chainWireSnap;
        private final float chainSpacingSnap;
        private final float chainAspectSnap;
        private final int chainTiltSnap;

        LineUndoOp() {
            super();
            this.modeSnap = mode;
            this.tubeRadiusSnap = tubeRadius;
            this.subdivLevelSnap = subdivLevel;
            this.styleSnap = style;
            this.profileSidesSnap = profileSides;
            this.starInnerSnap = starInner;
            this.coilRadiusSnap = coilRadius;
            this.coilPitchSnap = coilPitch;
            this.chainWireSnap = chainWire;
            this.chainSpacingSnap = chainSpacing;
            this.chainAspectSnap = chainAspect;
            this.chainTiltSnap = chainTilt;
        }

        @Override
        protected void restoreToolState() {
            mode = modeSnap;
            tubeRadius = tubeRadiusSnap;
            subdivLevel = subdivLevelSnap;
            style = styleSnap;
            profileSides = profileSidesSnap;
            starInner = starInnerSnap;
            coilRadius = coilRadiusSnap;
            coilPitch = coilPitchSnap;
            chainWire = chainWireSnap;
            chainSpacing = chainSpacingSnap;
            chainAspect = chainAspectSnap;
            chainTilt = chainTiltSnap;
        }
    }
}
