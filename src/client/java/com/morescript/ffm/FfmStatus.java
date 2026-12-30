package com.morescript.ffm;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * FFM 调用状态码 —— 与 Rust 侧 {@code ffm_jni/src/lib.rs} 的常量**必须一致**。
 *
 * <p>Rust 侧约定（见该文件顶部文档）：
 * <ul>
 *   <li>{@code >= 0}：成功，值为写入的元素个数</li>
 *   <li>{@link #ERR_NULL}：入参含空指针</li>
 *   <li>{@link #ERR_CAPACITY}：输出缓冲不足，调用方应扩容重试</li>
 *   <li>{@link #ERR_INVALID}：参数非法（越界、长度不匹配等）</li>
 *   <li>{@link #ERR_PANIC}：计算 panic（Rust 侧已 catch，不会跨 FFI unwind）</li>
 * </ul>
 *
 * <p>之所以用「返回码 + 输出缓冲」而非 JNI 那种「Rust 分配数组、JVM 回收」，
 * 是为了让内存所有权完全落在调用方（Java 的 {@code Arena}）——
 * 不存在跨语言的生命周期歧义，出错时也不会有半写入的脏数据回传。
 */
public final class FfmStatus {

    /** 输出缓冲不足。 */
    public static final long ERR_CAPACITY = -2;
    /** 入参含空指针。 */
    public static final long ERR_NULL = -1;
    /** 参数非法。 */
    public static final long ERR_INVALID = -3;
    /** 计算 panic。 */
    public static final long ERR_PANIC = -100;

    private FfmStatus() {}

    /** 是否为成功返回（非负即成功，值为元素个数）。 */
    public static boolean isOk(long status) {
        return status >= 0;
    }

    /** 把状态码翻译成可读描述，用于异常消息与日志。 */
    public static String describe(long status) {
        if (status >= 0) return "OK(" + status + ")";
        return switch ((int) status) {
            case (int) ERR_NULL -> "ERR_NULL(-1) 入参含空指针";
            case (int) ERR_CAPACITY -> "ERR_CAPACITY(-2) 输出缓冲不足";
            case (int) ERR_INVALID -> "ERR_INVALID(-3) 参数非法";
            case (int) ERR_PANIC -> "ERR_PANIC(-100) Rust 侧计算 panic";
            default -> "UNKNOWN(" + status + ")";
        };
    }

    /**
     * 校验状态码，失败时抛 {@link FfmException}。
     *
     * @param op 操作名，用于异常消息定位
     */
    public static long require(long status, String op) {
        if (!isOk(status)) {
            throw new FfmException(op, status);
        }
        return status;
    }

    /** 把 {@code out} 段读回 Java int 数组（长度由 {@code count} 指定）。 */
    public static int[] readInts(MemorySegment out, long count) {
        int[] r = new int[(int) count];
        MemorySegment.copy(out, ValueLayout.JAVA_INT, 0, r, 0, (int) count);
        return r;
    }

    /** 把 {@code out} 段读回 Java float 数组。 */
    public static float[] readFloats(MemorySegment out, long count) {
        float[] r = new float[(int) count];
        MemorySegment.copy(out, ValueLayout.JAVA_FLOAT, 0, r, 0, (int) count);
        return r;
    }

    /** 把 {@code out} 段读回 Java double 数组。 */
    public static double[] readDoubles(MemorySegment out, long count) {
        double[] r = new double[(int) count];
        MemorySegment.copy(out, ValueLayout.JAVA_DOUBLE, 0, r, 0, (int) count);
        return r;
    }

    /** 把 {@code out} 段读回 Java byte 数组。 */
    public static byte[] readBytes(MemorySegment out, long count) {
        byte[] r = new byte[(int) count];
        MemorySegment.copy(out, ValueLayout.JAVA_BYTE, 0, r, 0, (int) count);
        return r;
    }
}
