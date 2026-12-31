package com.theorem.mcp;

import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 把 HTTP 线程提交的工具调用排队到 Minecraft 客户端主线程。
 *
 * <p>主线程每 tick 只处理有限数量的任务，避免外部调用卡住渲染。排队有上限；
 * 超时/取消只取消 {@link CompletableFuture}，不会强行中断已经在主线程执行的代码
 * —— 后续需要长耗时的工具必须自行分片或提供可取消的分步执行。
 */
public final class McpMainThreadQueue {

    private static final class Task {
        final Callable<?> work;
        final CompletableFuture<Object> future;

        Task(Callable<?> work, CompletableFuture<Object> future) {
            this.work = work;
            this.future = future;
        }
    }

    private final Queue<Task> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pending = new AtomicInteger();
    private final int maxPending;
    private final Object submitLock = new Object();
    private volatile boolean closed;

    public McpMainThreadQueue(int maxPending) {
        this.maxPending = Math.max(1, maxPending);
    }

    public <T> CompletableFuture<T> submit(Callable<T> work) {
        if (work == null) throw new IllegalArgumentException("work == null");
        synchronized (submitLock) {
            if (closed) {
                return CompletableFuture.failedFuture(new RejectedExecutionException("MCP 主线程调度器已停止"));
            }
            if (pending.incrementAndGet() > maxPending) {
                pending.decrementAndGet();
                return CompletableFuture.failedFuture(new RejectedExecutionException("MCP 调用排队过多"));
            }
            CompletableFuture<T> future = new CompletableFuture<>();
            @SuppressWarnings("unchecked")
            CompletableFuture<Object> erased = (CompletableFuture<Object>) (CompletableFuture<?>) future;
            queue.add(new Task(work, erased));
            return future;
        }
    }

    /** 在客户端主线程调用：最多处理 {@code maxTasks} 个排队任务。 */
    public void drain(int maxTasks) {
        int limit = Math.max(0, maxTasks);
        for (int i = 0; i < limit; i++) {
            Task task = queue.poll();
            if (task == null) return;
            pending.decrementAndGet();
            if (task.future.isCancelled()) continue;
            try {
                task.future.complete(task.work.call());
            } catch (Throwable t) {
                task.future.completeExceptionally(t);
            }
        }
    }

    /** 关闭队列并取消尚未开始的任务；已开始的任务继续执行到返回。 */
    public void close() {
        closed = true;
        Task task;
        while ((task = queue.poll()) != null) {
            pending.decrementAndGet();
            task.future.cancel(false);
        }
    }

    public int pending() {
        return pending.get();
    }
}
