package com.hrtoolkit.console.platform.nodes;

import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;

/** Fixed resources: never runs rejected adapter code on the submitting thread. */
public final class NodeCancellationDispatcher implements AutoCloseable {
    private static final AtomicInteger THREAD_IDS = new AtomicInteger();
    private final ThreadPoolExecutor executor;

    public NodeCancellationDispatcher(int parallelism, int queueCapacity) {
        this(newExecutor(parallelism, queueCapacity));
    }

    /**
     * Inject a dedicated, owned executor (including a manually driven test executor).
     * execute() must enqueue/dispatch without blocking or invoking work inline.
     * Do not reconfigure it after construction or share it with control transport.
     */
    public NodeCancellationDispatcher(ThreadPoolExecutor executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
        long capacity = (long) executor.getQueue().size() + executor.getQueue().remainingCapacity();
        if (executor.getCorePoolSize() < 2
                || executor.getCorePoolSize() != executor.getMaximumPoolSize()
                || capacity >= Integer.MAX_VALUE
                || executor.getRejectedExecutionHandler().getClass() != ThreadPoolExecutor.AbortPolicy.class) {
            throw new IllegalArgumentException("Fixed >=2 workers, bounded queue and AbortPolicy required");
        }
    }

    private static ThreadPoolExecutor newExecutor(int parallelism, int queueCapacity) {
        if (parallelism < 2 || queueCapacity < 1) {
            throw new IllegalArgumentException("At least two workers and a positive queue capacity required");
        }
        return new ThreadPoolExecutor(parallelism, parallelism, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(queueCapacity), runnable -> {
                    Thread thread = new Thread(runnable, "hr-node-cancel-" + THREAD_IDS.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    FutureTask<Void> submit(Runnable cancellation) {
        Thread submittingThread = Thread.currentThread();
        AtomicBoolean submitting = new AtomicBoolean(true);
        AtomicBoolean inlineRejected = new AtomicBoolean();
        FutureTask<Void> task = new FutureTask<>(() -> {
            if (Thread.currentThread() == submittingThread && submitting.get()) {
                inlineRejected.set(true);
                return;
            }
            cancellation.run();
        }, null);
        try {
            executor.execute(task);
        } finally {
            submitting.set(false);
        }
        if (inlineRejected.get()) {
            throw new RejectedExecutionException("Cancellation must not execute inline");
        }
        return task;
    }

    void abandon(FutureTask<Void> task) {
        if (task != null) {
            task.cancel(true);
            executor.remove(task);
        }
    }

    /** Nonblocking shutdown. Uncooperative adapters cannot be forcibly stopped safely. */
    @Override
    public void close() {
        executor.shutdownNow();
    }
}
