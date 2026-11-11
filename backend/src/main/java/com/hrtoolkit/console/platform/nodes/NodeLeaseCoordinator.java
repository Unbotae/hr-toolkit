package com.hrtoolkit.console.platform.nodes;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * In-memory execution gate for one node. The trusted transport supplies a live,
 * local center-session authenticator; never use a caller-provided boolean.
 * The authenticator must be fast and nonblocking. No network or service control
 * is performed here. The host must schedule poll() to detect idle disconnects.
 * poll() also settles cancellation deadlines; no per-job timer threads are used.
 */
public final class NodeLeaseCoordinator {
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_CANCELLATION_TIMEOUT = Duration.ofSeconds(5);
    public static final int DEFAULT_MAX_RETAINED_JOBS = 4096;

    // Legacy constructors share a fixed budget, not a new pool/thread per job or epoch.
    private static final class DefaultDispatcher {
        private static final NodeCancellationDispatcher INSTANCE = new NodeCancellationDispatcher(2, 64);
    }

    public enum JobState { RUNNING, SUCCEEDED, FAILED }
    public enum TerminationStatus { NOT_REQUESTED, CONFIRMED, UNCONFIRMED, FAILURE }

    /**
     * Adapter-owned cancellation of this job's resources only, run on bounded workers.
     * Must latch cancellation even before resource creation/start, preventing a
     * later launch. Return true only after termination is confirmed; false means
     * unconfirmed. Termination never implies rollback of business side effects.
     */
    @FunctionalInterface
    public interface CancellationHandle {
        boolean cancel() throws Exception;
    }

    /** Opaque local capability: generation alone is not sufficient for admission. */
    public static final class Lease {
        private final String centerSessionId;
        private final long generation;

        private Lease(String centerSessionId, long generation) {
            this.centerSessionId = centerSessionId;
            this.generation = generation;
        }

        public String getCenterSessionId() { return centerSessionId; }
        public long getGeneration() { return generation; }
    }

    /** Immutable evidence, retained across reconnects. Contains no adapter exception text. */
    public static final class JobSnapshot {
        private final String jobId;
        private final long generation;
        private final JobState state;
        private final TerminationStatus terminationStatus;
        private final String failureReason;
        private final String terminationFailure;
        private final String terminationReason;
        private final boolean cancellationPending;

        private JobSnapshot(Job job) {
            jobId = job.id;
            generation = job.generation;
            state = job.state;
            terminationStatus = job.terminationStatus;
            failureReason = job.failureReason;
            terminationFailure = job.terminationFailure;
            terminationReason = job.terminationReason;
            cancellationPending = job.cancellationPending;
        }

        public String getJobId() { return jobId; }
        public long getGeneration() { return generation; }
        public JobState getState() { return state; }
        public TerminationStatus getTerminationStatus() { return terminationStatus; }
        public String getFailureReason() { return failureReason; }
        public String getTerminationFailure() { return terminationFailure; }
        public String getTerminationReason() { return terminationReason; }
        public boolean isCancellationPending() { return cancellationPending; }
    }

    private static final class Job {
        private final String id;
        private final long generation;
        private CancellationHandle cancellation;
        private JobState state = JobState.RUNNING;
        private TerminationStatus terminationStatus = TerminationStatus.NOT_REQUESTED;
        private String failureReason;
        private String terminationFailure;
        private String terminationReason;
        private boolean cancellationPending;
        private long cancellationRequestedNanos;
        private FutureTask<Void> cancellationTask;

        private Job(String id, long generation, CancellationHandle cancellation) {
            this.id = id;
            this.generation = generation;
            this.cancellation = cancellation;
        }
    }

    private final Object gate = new Object();
    private final long timeoutNanos;
    private final long cancellationTimeoutNanos;
    private final NodeCancellationDispatcher cancellationDispatcher;
    private final int maxRetainedJobs;
    private final LongSupplier nanoTime;
    private final Predicate<String> authenticatedSession;
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private Lease current;
    private long generation;
    private long lastHeartbeatNanos;
    private long lastSequence;

    public NodeLeaseCoordinator(LongSupplier nanoTime, Predicate<String> authenticatedSession) {
        this(DEFAULT_TIMEOUT, nanoTime, authenticatedSession);
    }

    public NodeLeaseCoordinator(Duration timeout, LongSupplier nanoTime,
                                Predicate<String> authenticatedSession) {
        this(timeout, DEFAULT_CANCELLATION_TIMEOUT, nanoTime, authenticatedSession, DefaultDispatcher.INSTANCE);
    }

    /** The dispatcher owner closes it; this coordinator never waits for adapter code. */
    public NodeLeaseCoordinator(Duration timeout, Duration cancellationTimeout, LongSupplier nanoTime,
                                Predicate<String> authenticatedSession, NodeCancellationDispatcher dispatcher) {
        this(timeout, cancellationTimeout, nanoTime, authenticatedSession, dispatcher, DEFAULT_MAX_RETAINED_JOBS);
    }

    public NodeLeaseCoordinator(Duration timeout, Duration cancellationTimeout, LongSupplier nanoTime,
                                Predicate<String> authenticatedSession, NodeCancellationDispatcher dispatcher,
                                int maxRetainedJobs) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        timeoutNanos = timeout.toNanos();
        Objects.requireNonNull(cancellationTimeout, "cancellationTimeout");
        if (cancellationTimeout.isZero() || cancellationTimeout.isNegative()) {
            throw new IllegalArgumentException("cancellationTimeout must be positive");
        }
        cancellationTimeoutNanos = cancellationTimeout.toNanos();
        cancellationDispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
        if (maxRetainedJobs < 1) {
            throw new IllegalArgumentException("maxRetainedJobs must be positive");
        }
        this.maxRetainedJobs = maxRetainedJobs;
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.authenticatedSession = Objects.requireNonNull(authenticatedSession, "authenticatedSession");
    }

    /** Every authenticated reconnect creates a fresh epoch and fails old running jobs. */
    public Lease connect(String centerSessionId) {
        return checked(pending -> {
            if (centerSessionId == null || centerSessionId.trim().isEmpty()
                    || !isAuthenticated(centerSessionId)) {
                throw new SecurityException("Authenticated center session required");
            }
            invalidate("SESSION_REPLACED", pending);
            current = new Lease(centerSessionId, Math.incrementExact(generation));
            generation = current.generation;
            lastHeartbeatNanos = nanoTime.getAsLong();
            lastSequence = 0;
            return current;
        });
    }

    /** Sequence numbers start at 1 within each epoch. Replays never extend the deadline. */
    public boolean heartbeat(Lease lease, long sequence) {
        return checked(pending -> {
            if (!matches(lease) || sequence <= lastSequence) {
                return false;
            }
            lastSequence = sequence;
            lastHeartbeatNanos = nanoTime.getAsLong();
            return true;
        });
    }

    public boolean isActive(Lease lease) {
        return checked(pending -> matches(lease));
    }

    /**
     * Register before launching work. Adapters must honor cancel-before-start.
     * IDs are unique while retained; pruning permits reuse only in a later epoch.
     * At capacity, admission fails rather than silently discarding audit evidence.
     */
    public JobSnapshot register(Lease lease, String jobId, CancellationHandle cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        if (jobId == null || jobId.trim().isEmpty()) {
            throw new IllegalArgumentException("jobId is required");
        }
        return checked(pending -> {
            if (!matches(lease)) {
                throw new IllegalStateException("Active authenticated lease required");
            }
            if (jobs.containsKey(jobId)) {
                throw new IllegalArgumentException("jobId already registered");
            }
            if (jobs.size() >= maxRetainedJobs) {
                throw new IllegalStateException("Retained job limit reached; export and prune retired jobs");
            }
            Job job = new Job(jobId, lease.generation, cancellation);
            jobs.put(jobId, job);
            return new JobSnapshot(job);
        });
    }

    /** Late completion cannot overwrite lease failure or complete a different epoch's job. */
    public boolean complete(Lease lease, String jobId) {
        return finish(lease, jobId, JobState.SUCCEEDED);
    }

    /** Records that a failed adapter has ended and no cancellation callback is needed. */
    public boolean fail(Lease lease, String jobId) {
        return finish(lease, jobId, JobState.FAILED);
    }

    private boolean finish(Lease lease, String jobId, JobState state) {
        return checked(pending -> {
            Job job = jobs.get(jobId);
            if (!matches(lease) || job == null || job.generation != lease.generation
                    || job.state != JobState.RUNNING) {
                return false;
            }
            job.state = state;
            if (state == JobState.FAILED) job.failureReason = "ADAPTER_FAILED";
            job.cancellation = null;
            return true;
        });
    }

    public Optional<JobSnapshot> findJob(String jobId) {
        return checked(pending -> Optional.ofNullable(jobs.get(jobId)).map(JobSnapshot::new));
    }

    /**
     * Call only after exporting/persisting terminal evidence. Removes settled jobs
     * from retired epochs, including UNCONFIRMED deadlines/rejections, not running
     * or cancellation-pending jobs. Current-epoch IDs cannot be reused: a delayed
     * complete(lease, id) would otherwise be able to complete a different job.
     */
    public int pruneTerminalJobs() {
        return checked(pending -> {
            int removed = 0;
            Iterator<Job> iterator = jobs.values().iterator();
            while (iterator.hasNext()) {
                Job job = iterator.next();
                if (job.state != JobState.RUNNING && !job.cancellationPending
                        && (current == null || job.generation != current.generation)) {
                    iterator.remove();
                    removed++;
                }
            }
            return removed;
        });
    }

    /** Idempotent; callback results are updated after the gate has already closed. */
    public void poll() {
        checked(pending -> null);
    }

    private boolean matches(Lease lease) {
        return current != null && current == lease;
    }

    private boolean isAuthenticated(String session) {
        try {
            return authenticatedSession.test(session);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private interface Operation<T> {
        T apply(List<Job> pending);
    }

    private <T> T checked(Operation<T> operation) {
        List<Job> pending = new ArrayList<>();
        try {
            synchronized (gate) {
                expireCancellations();
                if (current != null) {
                    // Subtraction, not an absolute deadline, tolerates nanoTime wraparound.
                    if (nanoTime.getAsLong() - lastHeartbeatNanos >= timeoutNanos) {
                        invalidate("LEASE_EXPIRED", pending);
                    } else if (!isAuthenticated(current.centerSessionId)) {
                        invalidate("SESSION_REVOKED", pending);
                    }
                }
                return operation.apply(pending);
            }
        } finally {
            dispatchCancellations(pending);
        }
    }

    // Called only under gate: admission and selecting failed jobs are one transition.
    private void invalidate(String reason, List<Job> pending) {
        current = null;
        for (Job job : jobs.values()) {
            if (job.state == JobState.RUNNING) {
                job.state = JobState.FAILED;
                job.failureReason = reason;
                job.terminationStatus = TerminationStatus.UNCONFIRMED;
                job.terminationReason = "CANCELLATION_PENDING";
                job.cancellationPending = true;
                job.cancellationRequestedNanos = nanoTime.getAsLong();
                pending.add(job);
            }
        }
    }

    private void dispatchCancellations(List<Job> pending) {
        for (Job job : pending) {
            synchronized (gate) {
                if (!job.cancellationPending) { continue; }
                CancellationHandle handle = job.cancellation;
                job.cancellation = null;
                try {
                    job.cancellationTask = cancellationDispatcher.submit(() -> cancel(job, handle));
                } catch (RejectedExecutionException saturatedOrClosed) {
                    settleUnconfirmed(job, "CANCELLATION_DISPATCH_REJECTED");
                }
            }
        }
    }

    private void expireCancellations() {
        long now = nanoTime.getAsLong();
        for (Job job : jobs.values()) {
            if (job.cancellationPending && now - job.cancellationRequestedNanos >= cancellationTimeoutNanos) {
                cancellationDispatcher.abandon(job.cancellationTask);
                settleUnconfirmed(job, "CANCELLATION_DEADLINE_EXCEEDED");
            }
        }
    }

    private void settleUnconfirmed(Job job, String reason) {
        job.terminationStatus = TerminationStatus.UNCONFIRMED;
        job.terminationReason = reason;
        job.cancellationPending = false;
        job.cancellation = null;
        job.cancellationTask = null;
    }

    private void cancel(Job job, CancellationHandle handle) {
        synchronized (gate) {
            if (!job.cancellationPending) { return; }
            if (nanoTime.getAsLong() - job.cancellationRequestedNanos >= cancellationTimeoutNanos) {
                settleUnconfirmed(job, "CANCELLATION_DEADLINE_EXCEEDED");
                return;
            }
        }
        TerminationStatus status;
        String failure = null;
        try {
            status = handle.cancel() ? TerminationStatus.CONFIRMED : TerminationStatus.UNCONFIRMED;
        } catch (Throwable cancellationFailure) {
            status = TerminationStatus.FAILURE;
            failure = cancellationFailure.getClass().getName();
        }
        synchronized (gate) {
            // Late callbacks cannot overwrite a deadline or a pruned/reused job ID.
            if (!job.cancellationPending || jobs.get(job.id) != job) { return; }
            if (nanoTime.getAsLong() - job.cancellationRequestedNanos >= cancellationTimeoutNanos) {
                settleUnconfirmed(job, "CANCELLATION_DEADLINE_EXCEEDED");
                return;
            }
            job.terminationStatus = status;
            job.terminationFailure = failure;
            job.terminationReason = status == TerminationStatus.FAILURE ? "CANCELLATION_ADAPTER_FAILURE"
                    : status == TerminationStatus.CONFIRMED ? "TERMINATION_CONFIRMED" : "ADAPTER_UNCONFIRMED";
            job.cancellationPending = false;
            job.cancellationTask = null;
        }
    }
}
