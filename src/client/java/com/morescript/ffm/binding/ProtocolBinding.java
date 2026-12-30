package com.morescript.ffm.binding;

import com.morescript.ffm.NativeLibraryLoader;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/**
 * 协议握手 FFM 绑定 —— 包装 {@code morescript_protocol_signature}。
 *
 * <h2>顺带修复的历史缺陷</h2>
 * JNI 时代 {@code NativeProtocol.signature()} **从未在 Rust 侧实现**：
 * {@code voxel_jni.dll} 里没有对应符号，运行期抛
 * {@code UnsatisfiedLinkError: 'long com.morescript.jni.NativeProtocol.signature()'}，
 * 被上层以「体素化协议无法校验，按放行处理」优雅降级 —— 也就是说
 * <b>协议握手校验实际上一直是失效的</b>。FFM 版本把它真正接上了。
 *
 * <p>校验的意义：Java 与 Rust 各自持有一份协议常量（类型码、头部布局、变体位布局），
 * 改一处漏一处会<b>静默放错方块</b>。指纹不一致时应当明确报出而不是继续跑。
 */
public final class ProtocolBinding {

    private static final String LIB = "ffm_bridge";

    private static final MethodHandle H_SIGNATURE;

    static {
        H_SIGNATURE = NativeLibraryLoader.tryBind(LIB, "morescript_protocol_signature",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG)).orElse(null);
    }

    private ProtocolBinding() {}

    /** 绑定是否可用。 */
    public static boolean isAvailable() {
        return H_SIGNATURE != null;
    }

    /**
     * Rust 侧协议指纹（FNV-1a over 13 个协议常量）。
     *
     * @return 指纹；绑定不可用或调用失败时返回 {@code 0}（约定 0 表示「无法校验」）
     */
    public static long signature() {
        if (H_SIGNATURE == null) return 0L;
        try {
            return (long) H_SIGNATURE.invokeExact();
        } catch (Throwable t) {
            return 0L;
        }
    }
}
