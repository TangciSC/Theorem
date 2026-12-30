package com.morescript.tools.shared;

import com.morescript.jni.NativeProtocol;

/**
 * 体素化协议的 Java↔Rust 一致性守卫。
 *
 * <h2>为什么需要</h2>
 * 类型码协议（70 码区间）、原生结果头部布局（{@code HEADER_SIZE} /
 * {@code BLOCK_STRIDE}）与变体类别位布局，在 Java 与 Rust 两侧**各存一份常量**。
 * Java 无法直接共享 Rust 常量，此前唯一保障是
 * {@code VoxelBlockStates.java:18} 的一行「MUST match」注释 ——
 * 改一处漏一处不会有任何报错，只会静默放错方块（最难排查的一类故障）。
 *
 * <h2>做法</h2>
 * 两侧用**相同算法**（FNV-1a 64 位，按固定顺序喂入 13 个协议常量的
 * 小端 8 字节）各算一个指纹，首次体素化前比对一次并缓存结果。
 *
 * <h2>失败策略（fail-safe）</h2>
 * <ul>
 *   <li><b>确定不匹配</b> → 阻断原生路径并报错。此时继续执行只会放错方块，
 *       宁可不做。</li>
 *   <li><b>无法校验</b>（原生库缺失 / 符号未导出 / 抛异常）→ <b>放行</b>，
 *       仅打印一次警告。这样旧 dll 或异常环境不会让工具完全失效，
 *       保持与引入本守卫之前一致的行为。</li>
 * </ul>
 *
 * <p>新增变体类别或调整类型码区间后，Rust 侧
 * {@code variant_core::tests::protocol_signature_is_stable} 会先变红提示，
 * 同步更新 Java 常量后本守卫即恢复通过。
 */
public final class VoxelProtocolGuard {

    /** null = 尚未校验；TRUE = 一致或无法校验（放行）；FALSE = 确定不匹配（阻断）。 */
    private static volatile Boolean pass;
    private static volatile String failureDetail;

    private static final long FNV_OFFSET = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    /**
     * Java 侧协议指纹。字段顺序必须与 {@code variant_core::protocol_signature()}
     * 的 {@code FIELDS} 数组逐项一致。
     */
    public static long javaSignature() {
        long[] fields = {
            VoxelBlockStates.TYPE_FULL,
            VoxelBlockStates.SLAB_START,
            VoxelBlockStates.STAIR_START,
            VoxelBlockStates.TRAPDOOR_START,
            VoxelBlockStates.PISTON_START,
            VoxelBlockStates.WALL_START,
            VoxelBlockStates.PANE_START,
            VoxelBlockStates.TYPE_DAYLIGHT_DETECTOR,
            VoxelBlockStates.TYPE_COUNT,
            VoxelizationHelper.HEADER_SIZE,
            VoxelizationHelper.BLOCK_STRIDE,
            VariantOptions.COUNT,
            VariantOptions.ALL,
        };
        long h = FNV_OFFSET;
        for (long v : fields) {
            for (int i = 0; i < 8; i++) {
                h ^= (v >>> (i * 8)) & 0xFFL;   // 小端逐字节
                h *= FNV_PRIME;                  // Java long 自然回绕
            }
        }
        return h;
    }

    /**
     * 校验两侧协议是否一致（结果缓存，仅首次真正调用原生）。
     *
     * @return true 表示可以走原生路径（一致，或无法校验时放行）
     */
    public static boolean verify() {
        Boolean cached = pass;
        if (cached != null) return cached;
        synchronized (VoxelProtocolGuard.class) {
            if (pass != null) return pass;
            boolean result;
            try {
                long rust = NativeProtocol.signature();
                long java = javaSignature();
                result = (rust == java);
                if (!result) {
                    failureDetail = "Rust=0x" + Long.toHexString(rust)
                        + " Java=0x" + Long.toHexString(java);
                    System.err.println(
                        "[MoreScript] 体素化协议不一致，已阻断原生路径以避免放错方块: "
                        + failureDetail
                        + " —— 请同步 VoxelBlockStates/VariantOptions/VoxelizationHelper 的常量"
                        + "与 rust/variant_core 的定义（见 ADR-002 §2.1）");
                }
            } catch (Throwable t) {
                // 无法校验（原生库缺失/符号未导出）→ 放行，保持引入守卫前的行为
                result = true;
                failureDetail = "无法校验: " + t;
                System.err.println("[MoreScript] 体素化协议无法校验，按放行处理: " + t);
            }
            pass = result;
            return result;
        }
    }

    /** 上一次校验的失败详情（一致时为 null）。 */
    public static String failureDetail() {
        return failureDetail;
    }

    private VoxelProtocolGuard() {}
}
