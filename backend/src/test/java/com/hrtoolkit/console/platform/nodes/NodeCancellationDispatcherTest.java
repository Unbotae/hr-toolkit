package com.hrtoolkit.console.platform.nodes;

import org.junit.jupiter.api.Test;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NodeCancellationDispatcherTest {
    @Test
    void evenAnInlineInjectedExecutorCannotInvokeAdapterOnSubmittingThread() {
        ThreadPoolExecutor inline = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(1), new ThreadPoolExecutor.AbortPolicy()) {
            @Override
            public void execute(Runnable command) { command.run(); }
        };
        try (NodeCancellationDispatcher dispatcher = new NodeCancellationDispatcher(inline)) {
            AtomicInteger calls = new AtomicInteger();
            assertThatThrownBy(() -> dispatcher.submit(calls::incrementAndGet))
                    .isInstanceOf(RejectedExecutionException.class);
            assertThat(calls).hasValue(0);
        }
    }

    @Test
    void refusesUnboundedQueueOrCallerRunsPolicy() {
        ThreadPoolExecutor unbounded = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<Runnable>(), new ThreadPoolExecutor.AbortPolicy());
        ThreadPoolExecutor callerRuns = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(1), new ThreadPoolExecutor.CallerRunsPolicy());
        try {
            assertThatThrownBy(() -> new NodeCancellationDispatcher(unbounded))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new NodeCancellationDispatcher(callerRuns))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            unbounded.shutdownNow();
            callerRuns.shutdownNow();
        }
    }

    @Test
    void requiresFixedParallelismAndAtLeastTwoWorkers() {
        assertThatThrownBy(() -> new NodeCancellationDispatcher(1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NodeCancellationDispatcher(2, 0))
                .isInstanceOf(IllegalArgumentException.class);
        ThreadPoolExecutor expanding = new ThreadPoolExecutor(2, 3, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(1), new ThreadPoolExecutor.AbortPolicy());
        try {
            assertThatThrownBy(() -> new NodeCancellationDispatcher(expanding))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            expanding.shutdownNow();
        }
    }
}
