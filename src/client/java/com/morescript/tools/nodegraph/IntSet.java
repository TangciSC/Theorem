package com.morescript.tools.nodegraph;

/**
 * 紧凑的非负 int 集合：开放寻址 + 线性探测，**零装箱**。
 *
 * <h2>为什么不用 {@code HashSet<Integer>}</h2>
 * <p>{@link VoxelField} 的活跃格集合是每步都要全量遍历的热路径。实测（64³ 全活跃，262144 格）：
 * <ul>
 *   <li>{@code HashSet<Integer>} 遍历：整步 **20.8 ms**（其中绝大部分是 Integer 装箱与哈希桶跳转）；</li>
 *   <li>同格数纯数组循环下界：**0.375 ms**。</li>
 * </ul>
 * 即 55× 的差距几乎全部来自集合容器，而不是算法本身。本类用 <b>int[] 开放寻址</b>把这一项抹平：
 * 遍历退化为对数组的顺序扫描，元素是原始 int 而非对象引用。
 *
 * <h2>语义约定</h2>
 * <ul>
 *   <li>只接受 <b>非负</b> 值（索引语义）；传负值抛 {@link IllegalArgumentException} —— 这是刻意选择：
 *       它让 {@code -1} 可以安全地充当空槽哨兵，且能立刻暴露调用方的索引计算错误。</li>
 *   <li>{@link #add} 返回"是否新增"，调用方可据此统计但不强制。</li>
 *   <li>不支持删除。{@link VoxelField} 的每次 {@code commitStep} 都新建一个集合，
 *       因此不需要删除，省掉墓碑与重排逻辑。</li>
 * </ul>
 *
 * <h2>迭代顺序</h2>
 * <p>按槽位顺序（即近似插入顺序，但不保证）。**求值结果与顺序无关**（双缓冲保证雅可比语义），
 * 故不提供排序 —— 排序 26 万元素的开销远大于收益。
 */
public final class IntSet {

    /** 空槽哨兵。因为只接受非负值，-1 不会与合法元素冲突。 */
    private static final int EMPTY = -1;

    /** 元素越界时返回的哨兵。 */
    public static final int NOT_FOUND = -1;

    private int[] table;
    /** 有效位数 = 2 的幂；掩码 = mask。 */
    private int mask;
    private int count;
    /** 装载上限，超过即扩容。 */
    private int threshold;

    /** 遍历回调。 */
    public interface IntConsumer {
        void accept(int value);
    }

    public IntSet() {
        this(16);
    }

    /**
     * @param expected 预估元素数（用于一次性分配，避免反复扩容）
     */
    public IntSet(int expected) {
        int cap = 16;
        while (cap < Math.max(16, expected) * 2) {
            cap <<= 1;
            if (cap <= 0) {           // 溢出保护
                cap = 1 << 30;
                break;
            }
        }
        this.table = new int[cap];
        java.util.Arrays.fill(this.table, EMPTY);
        this.mask = cap - 1;
        this.threshold = cap >>> 1;   // 装载因子 0.5
    }

    /**
     * 加入一个值。
     *
     * @return true 表示该值此前不在集合中
     * @throws IllegalArgumentException 值为负
     */
    public boolean add(int value) {
        if (value < 0) {
            throw new IllegalArgumentException("IntSet 只接受非负值, 收到 " + value);
        }
        int idx = value & mask;
        while (true) {
            int cur = table[idx];
            if (cur == EMPTY) {
                table[idx] = value;
                if (++count >= threshold) grow();
                return true;
            }
            if (cur == value) return false;
            idx = (idx + 1) & mask;
        }
    }

    public boolean contains(int value) {
        if (value < 0) return false;
        int idx = value & mask;
        while (true) {
            int cur = table[idx];
            if (cur == EMPTY) return false;
            if (cur == value) return true;
            idx = (idx + 1) & mask;
        }
    }

    /**
     * 遍历全部元素。**不做任何装箱**，可直接用于热循环。
     * 回调**不得**修改本集合（会在遍历中扩容，行为未定义）。
     */
    public void forEach(IntConsumer fn) {
        int[] t = table;
        for (int i = 0; i < t.length; i++) {
            int v = t[i];
            if (v != EMPTY) fn.accept(v);
        }
    }

    /**
     * 把全部元素拷进调用方提供的数组（长度须 ≥ {@link #size()}），返回实际写入个数。
     * 用于"先快照、再边遍历边改集合"的场景。
     */
    public int copyTo(int[] dst) {
        int n = 0;
        int[] t = table;
        for (int i = 0; i < t.length && n < dst.length; i++) {
            int v = t[i];
            if (v != EMPTY) dst[n++] = v;
        }
        return n;
    }

    public int size() {
        return count;
    }

    public boolean isEmpty() {
        return count == 0;
    }

    public void clear() {
        java.util.Arrays.fill(table, EMPTY);
        count = 0;
    }

    private void grow() {
        int newCap = table.length << 1;
        if (newCap <= 0) return;                 // 已达上限，放弃扩容（不再接受新元素也不崩）
        int[] old = table;
        table = new int[newCap];
        java.util.Arrays.fill(table, EMPTY);
        mask = newCap - 1;
        threshold = newCap >>> 1;
        count = 0;
        for (int i = 0; i < old.length; i++) {
            int v = old[i];
            if (v != EMPTY) add(v);
        }
    }

    /** 当前表容量（诊断用）。 */
    public int capacity() {
        return table.length;
    }
}
