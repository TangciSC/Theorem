package com.morescript.ffm;

/**
 * FFM 调用失败。
 *
 * <p>刻意**不继承** {@code RuntimeException} 之外的类型，也不做静默吞异常：
 * JNI 版的失败契约是「返回 null 让调用方回退 Java 实现」，
 * 那些调用点已自带 null 检查；而真正违反 ABI 约定的情况（缓冲不足、指针为空）
 * 属于编程错误，应当显式暴露而不是伪装成「计算失败」。
 */
public class FfmException extends RuntimeException {

    private final String operation;
    private final long status;

    public FfmException(String operation, long status) {
        super(operation + " 失败: " + FfmStatus.describe(status));
        this.operation = operation;
        this.status = status;
    }

    public FfmException(String operation, String message, Throwable cause) {
        super(operation + " 失败: " + message, cause);
        this.operation = operation;
        this.status = Long.MIN_VALUE;
    }

    /** 失败的操作名。 */
    public String operation() {
        return operation;
    }

    /** Rust 侧返回的状态码（非 ABI 失败时为 {@link Long#MIN_VALUE}）。 */
    public long status() {
        return status;
    }
}
