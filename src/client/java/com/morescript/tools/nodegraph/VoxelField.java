package com.morescript.tools.nodegraph;

import java.util.Arrays;

/**
 * 体素状态沙盒：单元格算子的双缓冲浮点场。
 *
 * <h2>它解决什么</h2>
 * <p>节点图原本只能表达 {@code f(坐标) → 值} 的纯函数。元胞自动机（沙/水/火/扩散/侵蚀）需要
 * {@code state(t+1) = f(state(t), 邻居)} —— 需要「上一帧的状态」与「邻格访问」。本类就是那份状态。
 *
 * <h2>为什么是 float 而不是 double</h2>
 * <p>状态场只承载 0..1 的强度/密度，float 精度足够，而内存与带宽减半：
 * 64³ 双缓冲 double 要 4MB，float 只要 2MB —— 每步都要全量读写的场景下这是决定性的。
 *
 * <h2>为什么需要 active set</h2>
 * <p>32³ = 32768 格、64³ = 262144 格。若每步遍历全部格子，静止区域也在烧 CPU。
 * {@link #active} 记录**上一步发生变化的格子**，宿主只需遍历 active ∪ 其六邻域。
 *
 * <h2>性能约定（实测驱动）</h2>
 * <p>初版用 {@code HashSet<Integer>} 存活跃格，实测 64³ 全活跃时整步 **20.8 ms**，
 * 而同格数纯数组循环只要 **0.375 ms** —— 55× 的差距几乎全在 Integer 装箱与哈希桶跳转上。
 * 因此改用 {@link IntSet}（int[] 开放寻址）。同时提供 {@link #forEachActiveCoord}，
 * 让内核拿到坐标而**不必自己调 decode**（旧写法每格都要传一个 {@code int[]} 再解码）。
 *
 * <h2>确定性</h2>
 * <p>本类不引入任何随机源。双缓冲 + {@link #swap} 语义（{@link #beginStep()} 写 next、
 * {@link #commitStep()} 交换）保证雅可比（Jacobi）语义：所有格同时基于上一帧更新，与遍历顺序无关。
 *
 * <h2>健壮性</h2>
 * <p>所有坐标访问都做边界处理（越界返回 {@link #getBoundaryValue}），
 * 因此算子内核可以无条件读六邻域而不必判边界 —— 这是刻意的：热循环里少一次分支。
 * 尺寸在**构造期**校验，非法尺寸直接抛 {@link IllegalArgumentException}，不留下半可用对象。
 */
public final class VoxelField {

    /** 允许的最大边长（内存与安全的双重上界：128³ × 2 × 4B = 16MB）。 */
    public static final int MAX_SIZE = 128;

    /** 允许的最小边长。 */
    public static final int MIN_SIZE = 4;

    private final int sizeX;
    private final int sizeY;
    private final int sizeZ;
    private final int volume;

    /** 上一帧状态（只读）与下一帧状态（写入），每步交换。 */
    private float[] prev;
    private float[] next;

    /** 越界时返回值（默认 0）。 */
    private float boundaryValue;

    /** 上一步发生变化的格子索引（零装箱）。 */
    private IntSet active = new IntSet();

    /**
     * @param sizeX X 边长，须在 [{@link #MIN_SIZE}, {@link #MAX_SIZE}] 内
     * @param sizeY Y 边长，同上
     * @param sizeZ Z 边长，同上
     * @throws IllegalArgumentException 任一边长越界，或总体积超过 {@link #MAX_SIZE}³
     */
    public VoxelField(int sizeX, int sizeY, int sizeZ) {
        checkSize(sizeX);
        checkSize(sizeY);
        checkSize(sizeZ);
        long vol = (long) sizeX * sizeY * sizeZ;
        if (vol > (long) MAX_SIZE * MAX_SIZE * MAX_SIZE) {
            throw new IllegalArgumentException("VoxelField 体积过大: " + vol);
        }
        this.sizeX = sizeX;
        this.sizeY = sizeY;
        this.sizeZ = sizeZ;
        this.volume = (int) vol;
        this.prev = new float[this.volume];
        this.next = new float[this.volume];
    }

    /** 立方体便捷构造。 */
    public VoxelField(int size) {
        this(size, size, size);
    }

    private static void checkSize(int n) {
        if (n < MIN_SIZE || n > MAX_SIZE) {
            throw new IllegalArgumentException(
                "VoxelField 边长须在 [" + MIN_SIZE + ", " + MAX_SIZE + "] 内, 实际 " + n);
        }
    }

    // ==================================================================
    // 尺寸与索引
    // ==================================================================

    public int sizeX() { return sizeX; }
    public int sizeY() { return sizeY; }
    public int sizeZ() { return sizeZ; }
    public int volume() { return volume; }

    /** 是否与另一次请求的尺寸一致（宿主据此判断是否需要重建）。 */
    public boolean matches(int sx, int sy, int sz) {
        return sizeX == sx && sizeY == sy && sizeZ == sz;
    }

    /** 是否越界（含负数）。 */
    public boolean outOfBounds(int x, int y, int z) {
        return x < 0 || y < 0 || z < 0 || x >= sizeX || y >= sizeY || z >= sizeZ;
    }

    /** 把三维坐标压成线性索引；**不做越界检查**（调用方须先用 {@link #outOfBounds}）。 */
    public int index(int x, int y, int z) {
        return (y * sizeZ + z) * sizeX + x;
    }

    /**
     * 把线性索引还原为坐标，写入 {@code out[0..2]}。
     * 用调用方提供的数组而不是分配新数组 —— 这是热循环里的调用。
     */
    public void decode(int index, int[] out) {
        out[0] = index % sizeX;
        int rest = index / sizeX;
        out[2] = rest % sizeZ;
        out[1] = rest / sizeZ;
    }

    // ==================================================================
    // 读取（prev）
    // ==================================================================

    /**
     * 读上一帧的值；越界返回 {@link #getBoundaryValue()}。
     * 六邻域访问走这里，因此内核无需判边界。
     */
    public float get(int x, int y, int z) {
        if (outOfBounds(x, y, z)) return boundaryValue;
        return prev[index(x, y, z)];
    }

    /** 按线性索引读上一帧的值；索引非法返回 {@link #getBoundaryValue()}。 */
    public float getIndex(int index) {
        if (index < 0 || index >= volume) return boundaryValue;
        return prev[index];
    }

    /**
     * 遍历活跃格，把索引交给回调。**不分配中间集合**。
     *
     * <p>刻意不提供 {@code Stream<Integer>}：那会产生 Integer 装箱，而这是每步都要走的路径。
     */
    public interface IndexConsumer {
        void accept(int index);
    }

    /** 遍历活跃格，把**线性索引**交给回调。 */
    public void forEachActive(IndexConsumer fn) {
        active.forEach(fn::accept);
    }

    /** 命中六邻域的回调：坐标 + 自身值 + 邻居均值 + 活邻居计数。 */
    public interface CellConsumer {
        /**
         * @param x,y,z      当前格坐标
         * @param self       当前格上一帧的值
         * @param neighborAvg 六邻域均值（越界按 {@link #getBoundaryValue()}）
         * @param liveNeighbors 六邻域中值 > 0.5 的个数（0..6），供阈值/生命游戏类规则使用
         */
        void accept(int x, int y, int z, float self, float neighborAvg, int liveNeighbors);
    }

    /**
     * 遍历活跃格并**同时给出坐标与邻域统计** —— 这是单元格算子的主入口。
     *
     * <p>为什么不拆成 {@code forEachActive} + 内核自查坐标：每格调一次 {@link #decode} 要向
     * 调用方传一个 {@code int[]}（每次分配或每次查表），实测这是热路径上的可观开销。
     * 这里在内部一次算出整数坐标与邻域量，内核只做纯数学，没有分配、没有方法链。
     *
     * <p>邻域量在此处算好而不是暴露 {@code get(x±1,...)}：内核若是表达式求值（阶段 2），
     * 每格 6 次带边界判断的取值调用是主要开销；预计算后内核只读 3 个标量。
     */
    public void forEachActiveCell(CellConsumer fn) {
        final int sx = sizeX, sz = sizeZ;
        final float bv = boundaryValue;
        final float[] p = prev;
        active.forEach(i -> {
            // 就地解码，避免每次都调用 decode(int,int[])
            int x = i % sx;
            int rest = i / sx;
            int z = rest % sz;
            int y = rest / sz;

            float self = p[i];
            float n0 = (x - 1 < 0) ? bv : p[i - 1];
            float n1 = (x + 1 >= sx) ? bv : p[i + 1];
            float n2 = (y - 1 < 0) ? bv : p[i - sx * sz];
            float n3 = (y + 1 >= sizeY) ? bv : p[i + sx * sz];
            float n4 = (z - 1 < 0) ? bv : p[i - sx];
            float n5 = (z + 1 >= sz) ? bv : p[i + sx];
            float avg = (n0 + n1 + n2 + n3 + n4 + n5) / 6f;
            int live = (n0 > 0.5f ? 1 : 0) + (n1 > 0.5f ? 1 : 0) + (n2 > 0.5f ? 1 : 0)
                     + (n3 > 0.5f ? 1 : 0) + (n4 > 0.5f ? 1 : 0) + (n5 > 0.5f ? 1 : 0);
            fn.accept(x, y, z, self, avg, live);
        });
    }

    // ==================================================================
    // 写入（next）
    // ==================================================================

    /**
     * 写下一帧的值，并把该格登记为活跃；越界则忽略（不抛异常 —— 内核可能为边界外的邻格写值）。
     *
     * <p><b>为什么写入即登记活跃</b>：若只在显式调用 {@link #markActive} 时登记，
     * 那么"只写值、不登记"的用法（内核最自然的写法）会让 {@link #commitStep()} 的候选集为空、
     * 激活集直接归零 —— 仿真**第一步就静止**。
     * 写入即登记是安全的：{@link #commitStep()} 仍会用"新旧值是否真的不同"复筛，
     * 写回同值只会浪费一次比对，不会让活跃集虚假增长。
     */
    public void set(int x, int y, int z, float value) {
        if (outOfBounds(x, y, z)) return;
        int i = index(x, y, z);
        next[i] = sanitize(value);
        active.add(i);
    }

    /** 按线性索引写 next，并登记活跃；索引非法则忽略。 */
    public void setIndex(int index, float value) {
        if (index < 0 || index >= volume) return;
        next[index] = sanitize(value);
        active.add(index);
    }

    /**
     * 播种：直接设置**当前状态**（prev 与 next 同时写），并把该格登记为活跃。
     *
     * <p><b>与 {@link #set} 的区别（用错会导致"写进去就没了"）</b>：
     * <ul>
     *   <li>{@link #set} 写的是 **next** —— 语义是"内核算出的下一帧值"，
     *       要在 {@link #beginStep()} 之后调用、由 {@link #commitStep()} 交换才可见。
     *       在步进之前调用它，{@code beginStep()} 的清零会把它抹掉。</li>
     *   <li>{@code poke} 写的是**当前状态**，随时可用，不受 beginStep/commitStep 顺序影响。
     *       播种初始条件、笔刷单点修改都该用它。</li>
     * </ul>
     */
    public void poke(int x, int y, int z, float value) {
        if (outOfBounds(x, y, z)) return;
        int i = index(x, y, z);
        float v = sanitize(value);
        prev[i] = v;
        next[i] = v;
        active.add(i);
    }

    /** 非有限值一律按 0 处理：NaN 一旦进入状态场会永久污染（NaN 传染）。 */
    private static float sanitize(float v) {
        return Float.isFinite(v) ? v : 0f;
    }

    // ==================================================================
    // 步进
    // ==================================================================

    /**
     * 准备写入新一帧：把 next **预置为 prev 的副本**，而不是清零。
     *
     * <p><b>为什么不是 {@code Arrays.fill(next, 0)}（这是本类最关键的修正）</b>：
     * 内核只重算**活跃格**。若 next 从零开始，那么未被重算的格子会被"写"成 0，
     * {@link #commitStep()} 一交换，这些格的数值就**静默丢失**（表现为"跑到一半整场消失"）。
     * 预置为 prev 的副本后，未重算格的值原样保留，只有内核真正写过的格子才变化 ——
     * 这也正是"活跃集优化"在语义上成立的前提。
     *
     * <p>代价是每步一次 {@code System.arraycopy}（32³ = 128KB，实测远低于内核开销）。
     */
    public void beginStep() {
        System.arraycopy(prev, 0, next, 0, volume);
    }

    /** 登记一个活跃格（供内核在写值后调用，可省去 commitStep 的全量比对）。 */
    public void markActive(int x, int y, int z) {
        if (outOfBounds(x, y, z)) return;
        active.add(index(x, y, z));
    }

    /**
     * 交换 prev/next，并重算 active = 「值发生变化的格子 ∪ 其六邻域」。
     *
     * <p><b>为什么只遍历旧 active 而不是全量</b>：只有曾经活跃的格子才可能在
     * {@link #beginStep()} 之后的这一步被写过值；非活跃格两边都是 0，比对必然相等。
     * 全量比对会让 active set 的优化失去意义（32³ 每步扫 32768 次）。
     *
     * <p><b>为什么并上六邻域</b>：一个格子刚变化时，它的邻居在**下一帧**也需要重算
     * （邻居的输入变了）。少这一步会导致变化停止传播 —— 表现为仿真"卡住"。
     *
     * <p><b>交换后立即比较</b>：交换之后 {@code prev} 是新帧、{@code next} 是旧帧。
     * 不相等判断与方向无关（对称），且旧帧会在下一次 {@link #beginStep()} 被清零，
     * 因此这里是唯一能看到"新旧差异"的时机。
     */
    public void commitStep() {
        // 先把旧 active 快照出来 —— 之后 active 会被 nextActive 覆盖
        int[] candidates = new int[active.size()];
        int n = active.copyTo(candidates);

        float[] tmp = prev;
        prev = next;
        next = tmp;

        IntSet nextActive = new IntSet(n);
        final int sx = sizeX, sz = sizeZ;
        for (int k = 0; k < n; k++) {
            int i = candidates[k];
            if (prev[i] == next[i]) continue;
            // 就地解码，避免 decode(int,int[]) 的数组传参
            int x = i % sx;
            int rest = i / sx;
            int z = rest % sz;
            int y = rest / sz;
            nextActive.add(i);
            addIfInside(nextActive, x - 1, y, z);
            addIfInside(nextActive, x + 1, y, z);
            addIfInside(nextActive, x, y - 1, z);
            addIfInside(nextActive, x, y + 1, z);
            addIfInside(nextActive, x, y, z - 1);
            addIfInside(nextActive, x, y, z + 1);
        }
        this.active = nextActive;
    }

    private void addIfInside(IntSet set, int x, int y, int z) {
        if (outOfBounds(x, y, z)) return;
        set.add(index(x, y, z));
    }

    /**
     * 当前活跃格索引集合。
     *
     * <p>返回的是内部集合本体（不复制）—— 复制 26 万元素每步都做不起。
     * **调用方只读**：若要边遍历边改，请先用 {@link IntSet#copyTo(int[])} 取快照。
     */
    public IntSet active() {
        return active;
    }

    /** 活跃格数量（0 表示已静止）。 */
    public int activeCount() {
        return active.size();
    }

    /** 已静止（无活跃格）。 */
    public boolean isSettled() {
        return active.isEmpty();
    }

    // ==================================================================
    // 整体操作
    // ==================================================================

    /** 整体清零（prev 与 next 同时清，active 清空）。 */
    public void clear() {
        Arrays.fill(prev, 0f);
        Arrays.fill(next, 0f);
        active.clear();
    }

    /**
     * 把全部格子设为同一值并把它们全部登记为活跃（用于「播种」初始状态）。
     * 会清空原有 active。
     */
    public void fill(float value) {
        float v = sanitize(value);
        Arrays.fill(prev, v);
        Arrays.fill(next, v);
        active.clear();
        for (int i = 0; i < volume; i++) active.add(i);
    }

    /**
     * 把指定区域播种为 1（长方体，坐标自动裁剪到边界内），并把区域及其邻域标为活跃。
     *
     * @return 实际写入的格子数
     */
    public int seedBox(int x0, int y0, int z0, int x1, int y1, int z1, float value) {
        int ax = Math.max(0, Math.min(x0, x1));
        int ay = Math.max(0, Math.min(y0, y1));
        int az = Math.max(0, Math.min(z0, z1));
        int bx = Math.min(sizeX - 1, Math.max(x0, x1));
        int by = Math.min(sizeY - 1, Math.max(y0, y1));
        int bz = Math.min(sizeZ - 1, Math.max(z0, z1));
        if (ax > bx || ay > by || az > bz) return 0;
        float v = sanitize(value);
        int count = 0;
        for (int y = ay; y <= by; y++) {
            for (int z = az; z <= bz; z++) {
                for (int x = ax; x <= bx; x++) {
                    prev[index(x, y, z)] = v;
                    next[index(x, y, z)] = v;
                    count++;
                }
            }
        }
        // 整个区域及其外一圈都要重算
        markActiveBox(ax - 1, ay - 1, az - 1, bx + 1, by + 1, bz + 1);
        return count;
    }

    /** 把长方体（裁剪到边界内）全部登记为活跃。 */
    public void markActiveBox(int x0, int y0, int z0, int x1, int y1, int z1) {
        int ax = Math.max(0, Math.min(x0, x1));
        int ay = Math.max(0, Math.min(y0, y1));
        int az = Math.max(0, Math.min(z0, z1));
        int bx = Math.min(sizeX - 1, Math.max(x0, x1));
        int by = Math.min(sizeY - 1, Math.max(y0, y1));
        int bz = Math.min(sizeZ - 1, Math.max(z0, z1));
        for (int y = ay; y <= by; y++) {
            for (int z = az; z <= bz; z++) {
                for (int x = ax; x <= bx; x++) {
                    active.add(index(x, y, z));
                }
            }
        }
    }

    /** 把全部格子登记为活跃（用于「整场重算一次」）。 */
    public void markAllActive() {
        for (int i = 0; i < volume; i++) active.add(i);
    }

    // ==================================================================
    // 配置
    // ==================================================================

    /** 越界返回值（默认 0）。 */
    public float getBoundaryValue() {
        return boundaryValue;
    }

    /**
     * 设置越界返回值，实现「零边界」与「复制边界」两种语义。
     * 非有限值按 0 处理。
     */
    public void setBoundaryValue(float value) {
        this.boundaryValue = Float.isFinite(value) ? value : 0f;
    }

    // ==================================================================
    // 诊断 / 观测
    // ==================================================================

    /** 最大值（空场返回 0）。 */
    public float maxValue() {
        float m = 0f;
        for (int i = 0; i < volume; i++) {
            if (prev[i] > m) m = prev[i];
        }
        return m;
    }

    /** 总和（用于守恒性检查）。 */
    public double sum() {
        double s = 0;
        for (int i = 0; i < volume; i++) s += prev[i];
        return s;
    }

    /** 非零格数量。 */
    public int nonZeroCount() {
        int c = 0;
        for (int i = 0; i < volume; i++) {
            if (prev[i] != 0f) c++;
        }
        return c;
    }

    /** 供调试输出的一行摘要。 */
    public String describe() {
        return "VoxelField[" + sizeX + "x" + sizeY + "x" + sizeZ
            + " vol=" + volume + " active=" + active.size()
            + " nonZero=" + nonZeroCount()
            + " max=" + String.format(java.util.Locale.ROOT, "%.4f", maxValue()) + "]";
    }
}
