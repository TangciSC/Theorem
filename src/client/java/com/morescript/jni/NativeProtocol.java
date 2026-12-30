package com.morescript.jni;

import com.morescript.ffm.binding.ProtocolBinding;

/**
 * 协议握手：读取 Rust 侧的类型码 / 头部 / 变体位布局指纹。
 *
 * <p>Java 与 Rust 两侧各自持有一份协议常量（Java 无法直接共享 Rust 常量），
 * 此前唯一的保障是 {@code VoxelBlockStates.java} 顶部一行
 * {@code // MUST match rust/voxel_lib/src/lib.rs} 注释 ——
 * 改一处漏一处即静默放错方块。本类把该约定变成**启动时可发现的运行时校验**。
 *
 * <p><b>实现已从 JNI 切换为 FFM</b>（{@code java.lang.foreign}）。
 * 本类保留原有包名与方法签名（{@code public static long signature()}），
 * 调用方（{@code VoxelProtocolGuard}）无需改动。
 *
 * <p><b>顺带修复的历史缺陷</b>：JNI 时代 {@code NativeProtocol.signature()}
 * 从未在 Rust 侧实现，调用即 {@code UnsatisfiedLinkError} → 被上层当作
 * 「无法校验，按放行处理」——协议校验实际上一直失效。FFM 版本是它的首个真实实现。
 *
 * <p>算法：13 个协议常量按固定顺序做 FNV-1a 64 位哈希（
 * {@code variant_core::protocol_signature()}），
 * 与 {@code VoxelProtocolGuard.javaSignature()} 必须逐位相等。
 * 指纹的符号位是哈希的一部分，**合法指纹可以为负**，不要用 {@code >= 0} 当成功判据。
 */
public final class NativeProtocol {

    /**
     * Rust 侧协议指纹（FNV-1a over 13 个协议常量）。
     *
     * @return 指纹（可能为负 —— 符号位属于哈希值）
     * @throws IllegalStateException 绑定不可用或 Rust 侧未给出指纹（返回 0）时抛出。
     *         这是**刻意保留**的「无法校验」信号：{@code VoxelProtocolGuard.verify()}
     *         把异常翻译成「放行」（与引入守卫前、以及 JNI 时代
     *         {@code UnsatisfiedLinkError} 的降级路径一致）。
     *         若在这里返回 0，守卫会把它当成「确定不匹配」而阻断原生路径并打印误导性的
     *         「协议不一致」，与守卫文档的 fail-safe 策略相反。
     */
    public static long signature() {
        if (!ProtocolBinding.isAvailable()) {
            throw new IllegalStateException("FFM 协议指纹绑定不可用（ffm_jni 缺失或符号未导出）");
        }
        long sig = ProtocolBinding.signature();
        if (sig == 0L) {
            // 0 是 Rust 侧「计算失败」的保留值，不是合法指纹；同样归入「无法校验」
            throw new IllegalStateException("FFM 协议指纹返回 0（Rust 侧计算失败），视为无法校验");
        }
        return sig;
    }

    static {
        // 与 NativeMesh 同属 ffm_jni；提前触发绑定，让缺库问题在首次校验时就暴露
        ProtocolBinding.isAvailable();
    }

    private NativeProtocol() {}
}
