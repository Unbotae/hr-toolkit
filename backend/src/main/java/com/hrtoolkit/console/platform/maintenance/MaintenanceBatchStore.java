package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.AccountService.SessionAuthorization;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskStore.Admission;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Durable ordered publication admission. Each submission still needs a live browser grant. */
public final class MaintenanceBatchStore {
    private final AccountService accounts;
    private final JdbcAccountRepository repository;
    private final MaintenancePackageStore packages;

    public MaintenanceBatchStore(AccountService accounts, JdbcAccountRepository repository,
                                 MaintenancePackageStore packages) {
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.packages = Objects.requireNonNull(packages, "packages");
    }

    public static final class Target {
        private final String entry;
        private final long revision;
        private final String target;

        public Target(String entry, long revision, String target) {
            this.entry = MaintenanceTaskRequest.identifier(entry);
            this.target = MaintenanceTaskRequest.identifier(target);
            if (revision < 1) throw new IllegalArgumentException("Invalid publication target revision");
            this.revision = revision;
        }
    }

    public String create(SessionAuthorization login, String batchId, Operation kind, String digest, long size,
                         List<Target> targets, BooleanSupplier windowOpen, long securityRevision,
                         BooleanSupplier unlockCurrent) {
        MaintenanceDispatch.canonicalUuid(batchId, "batch ID");
        if (kind == null || !kind.isPackagePublication()) throw new IllegalArgumentException("Invalid batch package type");
        List<Target> steps = new ArrayList<>(targets);
        if (steps.size() < 2) throw new IllegalArgumentException("A batch requires multiple publication targets");
        ObjectNode source = MaintenanceTaskRequest.canonicalUpdate(kind,
                JsonNodeFactory.instance.objectNode().put("sha256", digest).put("sizeBytes", size));
        ObjectNode plan = source.deepCopy().put("operation", kind.name());
        ArrayNode ordered = plan.putArray("steps");
        Set<String> entries = new LinkedHashSet<>();
        for (Target step : steps) {
            entries.add(step.entry);
            ordered.addObject().put("entry", step.entry).put("revision", step.revision).put("target", step.target);
        }
        String canonical = plan.toString();
        return accounts.withTaskAdmissionForNodes(login, entries, kind.getFeature(), null, securityRevision,
                (session, unused) -> repository.withConnection(session, c -> {
                    MaintenanceTaskStore.requireOpen(windowOpen, unlockCurrent);
                    if (samePlan(c, batchId, login.getAccountId(), canonical)) return batchId;
                    requireSource(digest, size);
                    List<String> resources = new ArrayList<>(steps.size());
                    Set<String> distinct = new HashSet<>();
                    for (int position = 0; position < steps.size(); position++) {
                        String resource = MaintenanceTaskStore.currentResource(c,
                                request(batchId, position, steps.get(position), kind, source));
                        if (!distinct.add(resource)) throw new IllegalStateException("DUPLICATE_BATCH_RESOURCE");
                        resources.add(resource);
                    }
                    insertPlan(c, batchId, login.getAccountId(), kind, digest, size, canonical, steps, resources);
                    MaintenanceTaskStore.requireOpen(windowOpen, unlockCurrent);
                    return batchId;
                }));
    }

    public Admission submit(SessionAuthorization login, String batchId, int position, String entry, Operation kind, String generation,
                            BooleanSupplier windowOpen, long securityRevision, BooleanSupplier unlockCurrent) {
        MaintenanceDispatch.canonicalUuid(batchId, "batch ID");
        MaintenanceDispatch.canonicalUuid(generation, "window generation");
        MaintenanceTaskRequest.identifier(entry);
        if (kind == null || !kind.isPackagePublication()) throw new IllegalArgumentException("Invalid batch package type");
        return accounts.withTaskAdmission(login, entry, kind.getFeature(), securityRevision,
            (session, register) -> repository.withConnection(session, c -> {
                Step step = findStep(c, batchId, login.getAccountId(), position, entry, kind);
                if (step == null) throw new IllegalStateException("BATCH_UNAVAILABLE");
                MaintenanceTaskStore.requireOpen(windowOpen, unlockCurrent);
                if (step.task != null) return new Admission(step.task, false);
                if (step.closed) throw new IllegalStateException("BATCH_PAUSED");
                if (position > 0) requireCompletedPredecessor(c, batchId, position - 1);
                requireSource(step.digest, step.size);
                MaintenanceTaskRequest request = request(batchId, position, step.target, kind,
                        JsonNodeFactory.instance.objectNode().put("sha256", step.digest).put("sizeBytes", step.size));
                Admission admitted = MaintenanceTaskStore.admit(c, login, request, request.digest(), register,
                        windowOpen, unlockCurrent, generation);
                if (!admitted.isNewlyQueued()) throw new IllegalStateException("BATCH_REQUEST_CONFLICT");
                try (PreparedStatement update = c.prepareStatement(
                        "UPDATE maintenance_batch_steps SET task_id=? WHERE batch_id=? AND step_index=? AND task_id IS NULL")) {
                    update.setString(1, admitted.getTaskId());
                    update.setString(2, batchId);
                    update.setInt(3, position);
                    if (update.executeUpdate() != 1) throw new SQLException("Batch step changed during admission");
                }
                MaintenanceTaskStore.requireOpen(windowOpen, unlockCurrent);
                return admitted;
            }));
    }

    public void close(SessionAuthorization login, String batchId, Operation kind, Set<String> entries,
                      BooleanSupplier windowOpen, long securityRevision, BooleanSupplier unlockCurrent) {
        MaintenanceDispatch.canonicalUuid(batchId, "batch ID");
        if (kind == null || !kind.isPackagePublication()) throw new IllegalArgumentException("Invalid batch package type");
        accounts.withTaskAdmissionForNodes(login, entries, kind.getFeature(), null, securityRevision,
                (session, unused) -> repository.withConnection(session, c -> {
                    MaintenanceTaskStore.requireOpen(windowOpen, unlockCurrent);
                    try (PreparedStatement update = c.prepareStatement("UPDATE maintenance_package_batches SET closed=TRUE "
                            + "WHERE id=? AND account_id=? AND operation_id=? AND NOT closed")) {
                        update.setString(1, batchId);
                        update.setString(2, login.getAccountId());
                        update.setString(3, kind.name());
                        if (update.executeUpdate() == 1) auditClosure(c, login.getAccountId(), batchId, kind);
                    }
                    MaintenanceTaskStore.requireOpen(windowOpen, unlockCurrent);
                    return null;
                }));
    }

    private static void auditClosure(Connection c, String actor, String batchId, Operation kind) throws SQLException {
        try (PreparedStatement insert = c.prepareStatement("INSERT INTO audit_events "
                + "(account_id,event_type,details_json) VALUES (?,'MAINTENANCE_BATCH_CLOSED',?)")) {
            insert.setString(1, actor);
            insert.setString(2, JsonNodeFactory.instance.objectNode().put("batchId", batchId)
                    .put("operation", kind.name()).toString());
            insert.executeUpdate();
        }
    }
    private void requireSource(String digest, long size) {
        try {
            if (packages.contains(digest, size)) return;
        } catch (IOException unavailable) {
            throw new IllegalStateException("PACKAGE_UNAVAILABLE", unavailable);
        }
        throw new IllegalStateException("PACKAGE_UNAVAILABLE");
    }

    private static boolean samePlan(Connection c, String id, String owner, String plan) throws SQLException {
        try (PreparedStatement query = c.prepareStatement("SELECT account_id,plan_json FROM maintenance_package_batches WHERE id=?")) {
            query.setString(1, id);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return false;
                if (owner.equals(row.getString(1)) && plan.equals(row.getString(2))) return true;
                throw new IllegalStateException("BATCH_REQUEST_CONFLICT");
            }
        }
    }

    private static void insertPlan(Connection c, String id, String owner, Operation kind, String digest, long size,
                                   String plan, List<Target> steps, List<String> resources) throws SQLException {
        try (PreparedStatement insert = c.prepareStatement("INSERT INTO maintenance_package_batches "
                + "(id,account_id,operation_id,source_sha256,size_bytes,plan_json) VALUES (?,?,?,?,?,?)")) {
            insert.setString(1, id);
            insert.setString(2, owner);
            insert.setString(3, kind.name());
            insert.setString(4, digest);
            insert.setLong(5, size);
            insert.setString(6, plan);
            insert.executeUpdate();
        }
        try (PreparedStatement insert = c.prepareStatement("INSERT INTO maintenance_batch_steps "
                + "(batch_id,step_index,entry_node_id,target_id,settings_revision,resource_id) VALUES (?,?,?,?,?,?)")) {
            for (int position = 0; position < steps.size(); position++) {
                Target target = steps.get(position);
                insert.setString(1, id);
                insert.setInt(2, position);
                insert.setString(3, target.entry);
                insert.setString(4, target.target);
                insert.setLong(5, target.revision);
                insert.setString(6, resources.get(position));
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private static Step findStep(Connection c, String id, String owner, int position, String entry, Operation kind)
            throws SQLException {
        try (PreparedStatement query = c.prepareStatement("SELECT s.target_id,s.settings_revision,s.task_id,b.source_sha256,b.size_bytes,b.closed "
                + "FROM maintenance_package_batches b JOIN maintenance_batch_steps s ON s.batch_id=b.id "
                + "WHERE b.id=? AND b.account_id=? AND b.operation_id=? AND s.step_index=? AND s.entry_node_id=?")) {
            query.setString(1, id);
            query.setString(2, owner);
            query.setString(3, kind.name());
            query.setInt(4, position);
            query.setString(5, entry);
            try (ResultSet row = query.executeQuery()) {
                return row.next() ? new Step(new Target(entry, row.getLong(2), row.getString(1)), row.getString(3),
                        row.getString(4), row.getLong(5), row.getBoolean(6)) : null;
            }
        }
    }

    private static void requireCompletedPredecessor(Connection c, String id, int position) throws SQLException {
        try (PreparedStatement query = c.prepareStatement("SELECT t.task_state,"
                + "EXISTS (SELECT 1 FROM maintenance_resource_locks r WHERE r.task_id=t.id),"
                + "EXISTS (SELECT 1 FROM account_active_tasks a WHERE a.task_id=t.id) "
                + "FROM maintenance_batch_steps s LEFT JOIN tasks t ON t.id=s.task_id WHERE s.batch_id=? AND s.step_index=?")) {
            query.setString(1, id);
            query.setInt(2, position);
            try (ResultSet row = query.executeQuery()) {
                String state = row.next() ? row.getString(1) : null;
                if (state == null || "QUEUED".equals(state) || "DISPATCHED".equals(state)) {
                    throw new IllegalStateException("BATCH_WAITING");
                }
                if (!"SUCCEEDED".equals(state)) throw new IllegalStateException("BATCH_PAUSED");
                if (row.getBoolean(2) || row.getBoolean(3)) throw new IllegalStateException("BATCH_WAITING");
            }
        }
    }

    private static MaintenanceTaskRequest request(String batch, int position, Target target, Operation kind, ObjectNode source) {
        return new MaintenanceTaskRequest(target.entry, target.target, target.revision, "batch-" + batch + "-" + position,
                kind, source);
    }

    private static final class Step {
        final Target target;
        final String task;
        final String digest;
        final long size;
        final boolean closed;

        Step(Target target, String task, String digest, long size, boolean closed) {
            this.target = target;
            this.task = task;
            this.digest = digest;
            this.size = size;
            this.closed = closed;
        }
    }
}
