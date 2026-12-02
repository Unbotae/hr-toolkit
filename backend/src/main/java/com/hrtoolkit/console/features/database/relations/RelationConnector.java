package com.hrtoolkit.console.features.database.relations;

import java.sql.Connection;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/** A non-cooperative driver can occupy at most one daemon; no queued connection attempts. */
final class RelationConnector implements AutoCloseable {
    private volatile boolean closed;
    private Attempt active;

    Connection connect(Callable<Connection> open) throws Exception {
        Attempt attempt = new Attempt();
        synchronized (this) {
            if (closed || active != null) throw new RejectedExecutionException("数据库连接正在建立或服务已关闭");
            attempt.worker = new Thread(() -> establish(attempt,open),"database-relations-connect");
            attempt.worker.setDaemon(true);
            active=attempt;
            attempt.worker.start();
        }
        try {
            Connection result=attempt.result.get(5,TimeUnit.SECONDS);
            synchronized (attempt) {
                if (closed || attempt.abandoned || result==null) throw new CancellationException();
                attempt.connection=null;
                return result;
            }
        } catch (Exception failure) {
            attempt.abandon();
            throw failure;
        }
    }

    private void establish(Attempt attempt,Callable<Connection> open) {
        try {
            Connection connection=open.call();
            synchronized (attempt) {
                if (attempt.abandoned || closed) closeQuietly(connection);
                else attempt.connection=connection;
            }
            // Make the next connection admissible before waking the caller.
            finished(attempt);
            attempt.result.complete(connection);
        } catch (Throwable failure) {
            finished(attempt);
            attempt.result.completeExceptionally(failure);
        }
    }

    private synchronized void finished(Attempt attempt) {
        if (active==attempt) active=null;
    }

    @Override public void close() {
        Attempt attempt;
        synchronized(this) { closed=true; attempt=active; }
        if (attempt!=null) attempt.abandon();
    }

    private static void closeQuietly(Connection connection) {
        if (connection != null) try { connection.close(); } catch (Exception ignored) { }
    }

    private static final class Attempt {
        final CompletableFuture<Connection> result = new CompletableFuture<>();
        Connection connection;
        Thread worker;
        boolean abandoned;
        void abandon() {
            Connection late;
            synchronized (this) { abandoned=true; late=connection; connection=null; }
            worker.interrupt();
            result.cancel(false);
            closeQuietly(late);
        }
    }
}
