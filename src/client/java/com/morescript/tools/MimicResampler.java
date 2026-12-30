package com.morescript.tools;

import com.morescript.i18n.I18n;
import com.morescript.ide.MoreScriptIDE;
import com.morescript.jni.NativeMimic;

import java.util.Arrays;

/**
 * 无差笔刷重采样核心：绘制画布二值图案 → 体素画布多层方块类型码（1..79）。
 *
 * 语义(与旧 Java 参考实现逐位一致,已用采样探针验证 diff=0):
 * 每格 32×32 子像素最近邻采样 → 逐层对候选 mask 贪心评分
 * （score = 命中剩余覆盖 - 误置图案外）→ 互补扣除 → 相邻相同合并 → mask 面积升序。
 * 评分用 long 位集（每格 16 个 long）替代布尔数组，纯集合运算等价变换。
 *
 * 唯一实现为 Rust(voxel_jni,rayon 按行分块),任意 voxelSize 均走原生路径;
 * 原生不可用(DLL 加载失败)时输出空区域并提示。
 */
public final class MimicResampler {

    public static final int MATCH_SCALE = 32;
    public static final int WORDS = MATCH_SCALE * MATCH_SCALE / Long.SIZE; // 16
    /**
     * Mimic（无差笔刷）类型码总数。
     *
     * <p><b>注意：这是与形状变体协议完全不同的另一套编号。</b>
     * {@code VoxelBlockStates.TYPE_COUNT} 是 <b>70</b> 码（0=full、1-2=slab、
     * 3-26=stair…），本协议是 <b>80</b> 码（1=full、2-3=slab、4-7=stair、
     * 12-26=wall、27-30=piston…，另含 chain/lever/button 等 Mimic 独有类别）。
     *
     * <p>同一个码在两套里含义不同 —— 例如 {@code 27} 在 70 码里是「活板门关闭下半」，
     * 在 80 码里是「活塞」；{@code 12} 分别是「楼梯内左下」与「墙」。
     * 两者都用裸 {@code int}，编译器无法区分，**混用只会静默产出错误方块**。
     * 故此常量刻意不叫 {@code TYPE_COUNT}，以免与 70 码协议混淆。
     *
     * <p>Rust 对侧：{@code voxel_lib::resample} 内的 {@code const TYPES: usize = 80}。
     */
    public static final int MIMIC_TYPE_COUNT = 80;

    private final long[][] maskBits;    // [80][16]
    private final int[] areas;          // [80]
    private final long[] maskBitsFlat;  // JNI 平铺缓存 [80×16]
    private boolean nativeAvailable;
    private static boolean nativeWarned;   // 失败提示一次性(防每次重采样刷屏)
    private final byte[] enabledBytes = new byte[MIMIC_TYPE_COUNT];
    private byte[] subGrid;             // native 子区域缓存（按需扩容）

    public MimicResampler(long[][] maskBits, int[] areas) {
        this.maskBits = maskBits;
        this.areas = areas;
        this.maskBitsFlat = new long[maskBits.length * WORDS];
        for (int t = 1; t < maskBits.length; t++) {
            System.arraycopy(maskBits[t], 0, maskBitsFlat, t * WORDS, WORDS);
        }
        this.nativeAvailable = tryLoadNative();
    }

    /** 布尔 mask → 位集（索引 i → word i/64, bit i%64）。 */
    public static long[][] toBits(boolean[][] masks, int count) {
        long[][] bits = new long[count][WORDS];
        for (int t = 1; t < count; t++) {
            boolean[] mask = masks[t];
            for (int i = 0; i < mask.length; i++) {
                if (mask[i]) bits[t][i >>> 6] |= 1L << (i & 63);
            }
        }
        return bits;
    }

    private static boolean tryLoadNative() {
        try {
            NativeMimic.ensureLoaded();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean nativeAvailable() {
        return nativeAvailable;
    }

    /**
     * 重采样体素格范围 [vx0..vx1]×[vy0..vy1]（含），结果写入 out
     * （平铺 [layer][y][x]，0=空；范围外保持原值，供增量复用）。
     */
    public int[] resample(boolean[][] grid, int drawSize, int voxelSize, int layers,
                          boolean complementary, boolean[] enabled,
                          int vx0, int vy0, int vx1, int vy1, int[] out) {
        if (vx1 < vx0 || vy1 < vy0) return out;
        // 清零 bbox 区域:图案为空的格必须保持 0(增量路径下残留旧值会污染结果)
        int rowLen = layers * voxelSize;
        for (int py = vy0; py <= vy1; py++) {
            int base = py * rowLen;
            for (int l = 0; l < layers; l++) {
                int off = base + l * voxelSize + vx0;
                java.util.Arrays.fill(out, off, off + (vx1 - vx0 + 1), 0);
            }
        }
        if (nativeAvailable) {
            try {
                if (nativeResample(grid, drawSize, voxelSize, layers, complementary, enabled,
                        vx0, vy0, vx1, vy1, out)) {
                    return out;
                }
                // 原生返回 false：计算 panic 或数组读写失败。out 未被回写，
                // 仍是上面清零后的状态。按失败处理（与抛异常同路径）。
                nativeAvailable = false;
                System.err.println("[MoreScript] MimicResampler native returned failure");
                if (!nativeWarned) {
                    nativeWarned = true;
                    MoreScriptIDE.addOutput(I18n.get("tool.mimicbrush.native_failed"));
                }
                return out;
            } catch (Throwable t) {
                nativeAvailable = false;
                System.err.println("[MoreScript] MimicResampler native failed: " + t);
                if (!nativeWarned) {
                    nativeWarned = true;
                    MoreScriptIDE.addOutput(I18n.get("tool.mimicbrush.native_failed"));
                }
            }
        }
        // 原生不可用(DLL 加载失败):输出保持已清零的空区域
        return out;
    }

    // ==================== Rust 并行路径 ====================
    private boolean nativeResample(boolean[][] grid, int drawSize, int voxelSize, int layers,
                                boolean complementary, boolean[] enabled,
                                int vx0, int vy0, int vx1, int vy1, int[] out) {
        // 体素格范围 → drawGrid 覆盖范围（含 1 格 margin，Rust 侧越界读按空处理）
        int dgx0 = Math.max(0, vx0 * drawSize / voxelSize - 1);
        int dgy0 = Math.max(0, vy0 * drawSize / voxelSize - 1);
        int dgx1 = Math.min(drawSize - 1, (vx1 + 1) * drawSize / voxelSize + 1);
        int dgy1 = Math.min(drawSize - 1, (vy1 + 1) * drawSize / voxelSize + 1);
        int gw = dgx1 - dgx0 + 1, gh = dgy1 - dgy0 + 1;

        byte[] sub = subGrid;
        if (sub == null || sub.length < gw * gh) {
            sub = new byte[gw * gh];
            subGrid = sub;
        }
        for (int y = 0; y < gh; y++) {
            boolean[] row = grid[dgy0 + y];
            int base = y * gw;
            for (int x = 0; x < gw; x++) {
                sub[base + x] = row[dgx0 + x] ? (byte) 1 : (byte) 0;
            }
        }
        for (int t = 1; t < MIMIC_TYPE_COUNT; t++) {
            enabledBytes[t] = enabled[t] ? (byte) 1 : (byte) 0;
        }
        return NativeMimic.resample(sub, gw, gh, dgx0, dgy0, drawSize, voxelSize, layers,
            complementary, enabledBytes, maskBitsFlat, areas, vx0, vy0, vx1, vy1, out);
    }
}
