package com.hrtoolkit.console.features.database.relations;

import java.sql.Connection;
import java.util.concurrent.*;

/** A non-cooperative driver can occupy at most one daemon; no queued connection attempts. */
final class RelationConnector implements AutoCloseable {
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(0, 1, 30L, TimeUnit.SECONDS,
            new SynchronousQueue<Runnable>(), runnable -> {
                Thread thread = new Thread(runnable, "database-relations-connect"); thread.setDaemon(true); return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private volatile Attempt active;

    Connection connect(Callable<Connection> open) throws Exception {
        Attempt attempt = new Attempt(); active = attempt;
        Future<Connection> future = null;
        try {
            future = executor.submit(() -> {
                Connection connection = open.call();
                synchronized (attempt) {
                    if (!attempt.abandoned) { attempt.connection = connection; return connection; }
                }
                closeQuietly(connection); return null;
            });
            Connection connection = future.get(5, TimeUnit.SECONDS);
            synchronized (attempt) {
                if (attempt.abandoned || connection == null) throw new CancellationException();
                attempt.connection = null;
                return connection;
            }
        } catch (Exception error) {
            attempt.abandon();
            if (future != null) future.cancel(true);
            throw error;
        } finally { if (active == attempt) active = null; }
    }

    @Override public void close() {
        executor.shutdownNow();
        Attempt attempt = active; if (attempt != null) attempt.abandon();
    }

    private static void closeQuietly(Connection connection) {
        if (connection != null) try { connection.close(); } catch (Exception ignored) { }
    }

    private static final class Attempt {
        Connection connection;
        boolean abandoned;
        void abandon() {
            Connection late;
            synchronized (this) { abandoned = true; late = connection; connection = null; }
            closeQuietly(late);
        }
    }
}
