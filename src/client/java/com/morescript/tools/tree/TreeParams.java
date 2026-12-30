package com.morescript.tools.tree;

import net.minecraft.nbt.CompoundTag;

/**
 * 程序化树枝干的全部参数（Patina「程序化树枝干」模式）。
 *
 * <p>本类只存数据与 NBT 读写，不含任何生成逻辑 —— 生成在
 * {@link SpaceColonization}，网格在 {@link TreeMeshBuilder}。
 *
 * <p><b>坐标尺度</b>：全部以「方块」为单位（1 格 ≈ 1 米）。半径类参数是方块单位的小数。
 */
public final class TreeParams {

    // ==================== 生长（空间殖民） ====================

    /** 树冠吸引点数量。越多枝条越密，开销线性增长。 */
    public int attractorCount = 900;
    /** 树冠水平半径（方块）。 */
    public float crownRadiusXZ = 6f;
    /** 树冠垂直半径（方块）。 */
    public float crownRadiusY = 6f;
    /** 树冠形状：0=椭球 1=锥形 2=伞形 3=柱形 4=不规则。 */
    public int crownShape = 0;
    /** 吸引点密度偏置：+1 = 靠外层/枝梢密，-1 = 靠内部密，0 = 均匀。 */
    public float crownDensity = 0f;
    /** 树冠中心相对主干顶端的抬升（方块，可为负）。 */
    public float crownLift = 1f;
    /** 影响半径：吸引点只吸引该距离内的生长节点（方块）。 */
    public float influenceRadius = 3.5f;
    /** 杀死半径：新节点离吸引点小于该值时吸收掉它（方块）。 */
    public float killRadius = 0.9f;
    /** 每次迭代新节点前进的步长（方块）。越小越平滑、节点越多。 */
    public float stepLength = 0.75f;
    /** 最大迭代次数。 */
    public int maxIterations = 400;
    /** 最大节点数（性能/形态上限）。 */
    public int maxNodes = 4000;
    /** 生长方向随机抖动强度（0 = 完全规整）。 */
    public float jitter = 0.15f;

    // ==================== 生成算法 ====================

    /** 生成算法：0 = 空间殖民（Space Colonization），1 = L-system。 */
    public int algorithm = 0;

    // ==================== L-system ====================

    /** 分枝布局：0 = 二叉分叉，1 = 轮生（同一节 n 枝环绕），2 = 互生（左右交替）。 */
    public int lsystemMode = 0;
    /** 递归层数（每层长度/半径衰减一次；越大越茂密）。 */
    public int lsystemDepth = 4;
    /** 每个分叉点长几根子枝（二叉=2，轮生=3~6）。 */
    public int lsystemBranches = 2;
    /** 子枝相对父枝的张开角（度）。 */
    public float lsystemAngle = 35f;
    /** 分叉平面滚转角偏移（度）：二叉/互生模式下绕父枝方向旋转，避免所有分叉共面。 */
    public float lsystemRoll = 45f;
    /** 每根子枝的初始长度（方块，逐层乘 lengthTaper）。 */
    public float lsystemLength = 2.5f;
    /** 每层长度衰减比例（子枝长度 = 父枝长度 × 该值）。 */
    public float lsystemLengthTaper = 0.72f;
    /** 每根枝由几段 F 组成（段间也会受环境偏置，形成自然弯曲）。 */
    public int lsystemSegments = 2;
    /** 主干上发侧枝的间距（方块）。 */
    public float lsystemSpacing = 2.0f;
    /** 侧枝方位角递增（度）：默认 137.5° 黄金角，可让侧枝分布均匀不重叠。 */
    public float lsystemAzimuthStep = 137.5f;
    /** 侧枝相对主干轴的初始外张角（度）。 */
    public float lsystemTilt = 40f;

    // ==================== 主干 ====================

    /** 主干每段样条的采样份数（控制点之间）。 */
    public int trunkSplineSteps = 10;
    /** 主干根部半径（方块）。 */
    public float trunkRadius = 1.4f;
    /** 主干顶部半径相对根部的比例（锥度）。 */
    public float trunkTaper = 0.5f;
    /** 根部膨大：根部额外放大的比例（0 = 不膨大）。 */
    public float rootFlare = 0.6f;
    /** 主干截面边数（4~16）。 */
    public int trunkCrossSection = 8;
    /** 枝条截面边数（4~12）。 */
    public int branchCrossSection = 6;
    /** 主干弧长比例低于该值的部分不发枝（让下部树干光秃）。 */
    public float branchStart = 0.25f;

    // ==================== 枝条 ====================

    /** 管道模型指数：父枝半径^n = Σ 子枝半径^n（越大分叉处越粗）。 */
    public float pipeExponent = 2.2f;
    /** 枝条最小半径（低于它视为末梢）。 */
    public float minRadius = 0.12f;
    /** 枝条半径整体缩放（管道模型结果 × 该值）。 */
    public float branchRadiusScale = 1.0f;
    /** 枝条位置平滑迭代次数（0 = 不平滑）。 */
    public int smoothIterations = 1;

    /**
     * 细枝 2D 投影方式：{@code true} = 按枝条走向做**侧面投影**（法线限制在水平轴，
     * 让枝条方向尽量落在平面内 —— 玩家侧面看到真实长度/粗细轮廓）；
     * {@code false} = 旧行为（各轴位移最小的轴当法线，可能出现俯视）。
     */
    public boolean thinSideProjection = true;

    /**
     * 细枝按方向变化拆分近似直段的阈值（度）。
     * 越小越贴合弯曲枝条（段更多）；越大越少拆（整条一段，可能存在投影偏差）。
     */
    public float thinSplitAngle = 35f;

    /**
     * 细枝 2D **整体投影面**：
     * <ul>
     *   <li>0 = 自动（按枝条走向的侧面投影；关掉侧面投影则回旧最小位移轴）</li>
     *   <li>1 = XY 面（法线 Z，从 Z 方向看；所有细枝压在同一 Z 层）</li>
     *   <li>2 = ZY 面（法线 X，从 X 方向看；所有细枝压在同一 X 层）</li>
     * </ul>
     * 手动指定后整棵树的细枝统一投到该面，效果稳定可控。
     */
    public int thinProjectionPlane = 0;

    // ==================== 环境因素 ====================

    /** 重力：正 = 枝条下垂，负 = 上挺。 */
    public float gravity = 0.1f;
    /** 风力强度（0 = 无风）。 */
    public float wind = 0f;
    /** 风向（水平方位角，度：0=+X，90=+Z）。 */
    public float windDir = 135f;
    /** 风力随高度增强（0 = 均匀，1 = 顶部更明显）。 */
    public float windGain = 0.5f;
    /** 向光性强度（0 = 无）。 */
    public float phototropism = 0.15f;
    /** 光源方位角（度）。 */
    public float lightAzim = 0f;
    /** 光源高度角（度，90 = 正上方）。 */
    public float lightElev = 50f;
    /** 背光稀疏：背光侧吸引点按该强度删减（0 = 不删）。 */
    public float shadeSparse = 0f;

    // ==================== 表示 / 输出 ====================

    /** 粗细分流阈值：半径 ≥ 该值的枝段走 3D 体素化（方块）。 */
    public float splitRadius = 0.65f;
    /**
     * 细枝 3D 回退半径：细枝（半径 &lt; {@link #splitRadius}）当前阶段先按该最小半径
     * 生成 3D 管体，保证树是完整可见的；**节点自身半径更大时取节点半径**，因此细枝
     * 内部仍保留锥度。二期会替换为 2D+偏移细枝管线。
     */
    public float thinFallbackRadius = 0.3f;
    /** 随机种子：0 = 由控制点位置派生（同一组控制点得到同一棵树）。 */
    public int seed = 0;

    // ==================== NBT ====================

    public void writeNbt(CompoundTag tag) {
        tag.putInt("attractorCount", attractorCount);
        tag.putFloat("crownRadiusXZ", crownRadiusXZ);
        tag.putFloat("crownRadiusY", crownRadiusY);
        tag.putInt("crownShape", crownShape);
        tag.putFloat("crownDensity", crownDensity);
        tag.putFloat("crownLift", crownLift);
        tag.putFloat("influenceRadius", influenceRadius);
        tag.putFloat("killRadius", killRadius);
        tag.putFloat("stepLength", stepLength);
        tag.putInt("maxIterations", maxIterations);
        tag.putInt("maxNodes", maxNodes);
        tag.putFloat("jitter", jitter);

        tag.putInt("algorithm", algorithm);
        tag.putInt("lsystemMode", lsystemMode);
        tag.putInt("lsystemDepth", lsystemDepth);
        tag.putInt("lsystemBranches", lsystemBranches);
        tag.putFloat("lsystemAngle", lsystemAngle);
        tag.putFloat("lsystemRoll", lsystemRoll);
        tag.putFloat("lsystemLength", lsystemLength);
        tag.putFloat("lsystemLengthTaper", lsystemLengthTaper);
        tag.putInt("lsystemSegments", lsystemSegments);
        tag.putFloat("lsystemSpacing", lsystemSpacing);
        tag.putFloat("lsystemAzimuthStep", lsystemAzimuthStep);
        tag.putFloat("lsystemTilt", lsystemTilt);

        tag.putInt("trunkSplineSteps", trunkSplineSteps);
        tag.putFloat("trunkRadius", trunkRadius);
        tag.putFloat("trunkTaper", trunkTaper);
        tag.putFloat("rootFlare", rootFlare);
        tag.putInt("trunkCrossSection", trunkCrossSection);
        tag.putInt("branchCrossSection", branchCrossSection);
        tag.putFloat("branchStart", branchStart);

        tag.putFloat("pipeExponent", pipeExponent);
        tag.putFloat("minRadius", minRadius);
        tag.putFloat("branchRadiusScale", branchRadiusScale);
        tag.putInt("smoothIterations", smoothIterations);
        tag.putBoolean("thinSideProjection", thinSideProjection);
        tag.putFloat("thinSplitAngle", thinSplitAngle);
        tag.putInt("thinProjectionPlane", thinProjectionPlane);

        tag.putFloat("gravity", gravity);
        tag.putFloat("wind", wind);
        tag.putFloat("windDir", windDir);
        tag.putFloat("windGain", windGain);
        tag.putFloat("phototropism", phototropism);
        tag.putFloat("lightAzim", lightAzim);
        tag.putFloat("lightElev", lightElev);
        tag.putFloat("shadeSparse", shadeSparse);

        tag.putFloat("splitRadius", splitRadius);
        tag.putFloat("thinFallbackRadius", thinFallbackRadius);
        tag.putInt("seed", seed);
    }

    public void readNbt(CompoundTag tag) {
        attractorCount = tag.getIntOr("attractorCount", attractorCount);
        crownRadiusXZ = tag.getFloatOr("crownRadiusXZ", crownRadiusXZ);
        crownRadiusY = tag.getFloatOr("crownRadiusY", crownRadiusY);
        crownShape = tag.getIntOr("crownShape", crownShape);
        crownDensity = tag.getFloatOr("crownDensity", crownDensity);
        crownLift = tag.getFloatOr("crownLift", crownLift);
        influenceRadius = tag.getFloatOr("influenceRadius", influenceRadius);
        killRadius = tag.getFloatOr("killRadius", killRadius);
        stepLength = tag.getFloatOr("stepLength", stepLength);
        maxIterations = tag.getIntOr("maxIterations", maxIterations);
        maxNodes = tag.getIntOr("maxNodes", maxNodes);
        jitter = tag.getFloatOr("jitter", jitter);

        algorithm = tag.getIntOr("algorithm", algorithm);
        lsystemMode = tag.getIntOr("lsystemMode", lsystemMode);
        lsystemDepth = tag.getIntOr("lsystemDepth", lsystemDepth);
        lsystemBranches = tag.getIntOr("lsystemBranches", lsystemBranches);
        lsystemAngle = tag.getFloatOr("lsystemAngle", lsystemAngle);
        lsystemRoll = tag.getFloatOr("lsystemRoll", lsystemRoll);
        lsystemLength = tag.getFloatOr("lsystemLength", lsystemLength);
        lsystemLengthTaper = tag.getFloatOr("lsystemLengthTaper", lsystemLengthTaper);
        lsystemSegments = tag.getIntOr("lsystemSegments", lsystemSegments);
        lsystemSpacing = tag.getFloatOr("lsystemSpacing", lsystemSpacing);
        lsystemAzimuthStep = tag.getFloatOr("lsystemAzimuthStep", lsystemAzimuthStep);
        lsystemTilt = tag.getFloatOr("lsystemTilt", lsystemTilt);

        trunkSplineSteps = tag.getIntOr("trunkSplineSteps", trunkSplineSteps);
        trunkRadius = tag.getFloatOr("trunkRadius", trunkRadius);
        trunkTaper = tag.getFloatOr("trunkTaper", trunkTaper);
        rootFlare = tag.getFloatOr("rootFlare", rootFlare);
        trunkCrossSection = tag.getIntOr("trunkCrossSection", trunkCrossSection);
        branchCrossSection = tag.getIntOr("branchCrossSection", branchCrossSection);
        branchStart = tag.getFloatOr("branchStart", branchStart);

        pipeExponent = tag.getFloatOr("pipeExponent", pipeExponent);
        minRadius = tag.getFloatOr("minRadius", minRadius);
        branchRadiusScale = tag.getFloatOr("branchRadiusScale", branchRadiusScale);
        smoothIterations = tag.getIntOr("smoothIterations", smoothIterations);
        thinSideProjection = tag.getBooleanOr("thinSideProjection", thinSideProjection);
        thinSplitAngle = tag.getFloatOr("thinSplitAngle", thinSplitAngle);
        thinProjectionPlane = tag.getIntOr("thinProjectionPlane", thinProjectionPlane);

        gravity = tag.getFloatOr("gravity", gravity);
        wind = tag.getFloatOr("wind", wind);
        windDir = tag.getFloatOr("windDir", windDir);
        windGain = tag.getFloatOr("windGain", windGain);
        phototropism = tag.getFloatOr("phototropism", phototropism);
        lightAzim = tag.getFloatOr("lightAzim", lightAzim);
        lightElev = tag.getFloatOr("lightElev", lightElev);
        shadeSparse = tag.getFloatOr("shadeSparse", shadeSparse);

        splitRadius = tag.getFloatOr("splitRadius", splitRadius);
        thinFallbackRadius = tag.getFloatOr("thinFallbackRadius", thinFallbackRadius);
        seed = tag.getIntOr("seed", seed);
    }

    /** 影响树形的全部参数哈希（预览缓存 key 用；不含纯展示参数）。 */
    public long shapeHash() {
        long h = 1469598103934665603L;
        h = mix(h, attractorCount);
        h = mix(h, Float.floatToIntBits(crownRadiusXZ));
        h = mix(h, Float.floatToIntBits(crownRadiusY));
        h = mix(h, crownShape);
        h = mix(h, Float.floatToIntBits(crownDensity));
        h = mix(h, Float.floatToIntBits(crownLift));
        h = mix(h, Float.floatToIntBits(influenceRadius));
        h = mix(h, Float.floatToIntBits(killRadius));
        h = mix(h, Float.floatToIntBits(stepLength));
        h = mix(h, maxIterations);
        h = mix(h, maxNodes);
        h = mix(h, Float.floatToIntBits(jitter));
        h = mix(h, algorithm);
        h = mix(h, lsystemMode);
        h = mix(h, lsystemDepth);
        h = mix(h, lsystemBranches);
        h = mix(h, Float.floatToIntBits(lsystemAngle));
        h = mix(h, Float.floatToIntBits(lsystemRoll));
        h = mix(h, Float.floatToIntBits(lsystemLength));
        h = mix(h, Float.floatToIntBits(lsystemLengthTaper));
        h = mix(h, lsystemSegments);
        h = mix(h, Float.floatToIntBits(lsystemSpacing));
        h = mix(h, Float.floatToIntBits(lsystemAzimuthStep));
        h = mix(h, Float.floatToIntBits(lsystemTilt));
        h = mix(h, trunkSplineSteps);
        h = mix(h, Float.floatToIntBits(trunkRadius));
        h = mix(h, Float.floatToIntBits(trunkTaper));
        h = mix(h, Float.floatToIntBits(rootFlare));
        h = mix(h, trunkCrossSection);
        h = mix(h, branchCrossSection);
        h = mix(h, Float.floatToIntBits(branchStart));
        h = mix(h, Float.floatToIntBits(pipeExponent));
        h = mix(h, Float.floatToIntBits(minRadius));
        h = mix(h, Float.floatToIntBits(branchRadiusScale));
        h = mix(h, smoothIterations);
        h = mix(h, thinSideProjection ? 1 : 0);
        h = mix(h, Float.floatToIntBits(thinSplitAngle));
        h = mix(h, thinProjectionPlane);
        h = mix(h, Float.floatToIntBits(gravity));
        h = mix(h, Float.floatToIntBits(wind));
        h = mix(h, Float.floatToIntBits(windDir));
        h = mix(h, Float.floatToIntBits(windGain));
        h = mix(h, Float.floatToIntBits(phototropism));
        h = mix(h, Float.floatToIntBits(lightAzim));
        h = mix(h, Float.floatToIntBits(lightElev));
        h = mix(h, Float.floatToIntBits(shadeSparse));
        h = mix(h, Float.floatToIntBits(splitRadius));
        h = mix(h, Float.floatToIntBits(thinFallbackRadius));
        h = mix(h, seed);
        return h;
    }

    private static long mix(long h, int v) {
        h ^= (v & 0xFFFFFFFFL);
        return h * 1099511628211L;
    }
}
