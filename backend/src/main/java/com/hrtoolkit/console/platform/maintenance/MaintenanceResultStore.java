package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Reason;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Durable completion for trusted machine callers that have authenticated the executor. */
public final class MaintenanceResultStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RESULT_BINDING =
            "JOIN maintenance_tasks m ON m.task_id=d.task_id "
            + "JOIN maintenance_task_bindings b ON b.task_id=m.task_id AND b.node_id=m.node_id "
            + "AND b.resource_id=m.resource_id AND b.operation_id=m.operation_id "
            + "JOIN tasks t ON t.id=m.task_id AND t.node_id=m.node_id AND t.account_id=m.account_id "
            + "JOIN maintenance_target_bindings p ON p.node_id=m.node_id AND p.settings_revision=m.settings_revision "
            + "AND p.target_id=m.target_id AND p.operation_id=b.operation_id AND p.resource_id=b.resource_id "
            + "AND p.executor_node_id=b.executor_node_id AND p.executor_revision=b.executor_revision "
            + "AND p.executor_target_id=b.executor_target_id ";
    private static final String EXACT_RESULT =
            "WHERE d.task_id=? AND d.dispatch_id=? AND b.executor_node_id=? "
            + "AND b.operation_id=? AND t.feature_id=? ";
    private static final String DISPATCH =
            "SELECT m.account_id,m.node_id,m.resource_id,t.task_state,"
            + "COALESCE(r.outcome,br.outcome,sr.outcome,fr.outcome,ur.outcome,pr.outcome,rr.outcome,os.outcome,pd.outcome,px.outcome),r.table_count,"
            + "COALESCE(r.reason,br.reason,sr.reason,fr.reason,ur.reason,pr.reason,rr.reason,os.reason,pd.reason,px.reason),"
            + "EXISTS (SELECT 1 FROM maintenance_resource_locks l "
            + "WHERE l.task_id=m.task_id AND l.node_id=m.node_id AND l.resource_id=m.resource_id),"
            + "EXISTS (SELECT 1 FROM account_active_tasks a WHERE a.task_id=m.task_id AND a.account_id=m.account_id),"
            + "EXISTS (SELECT 1 FROM maintenance_task_outbox o WHERE o.task_id=m.task_id),m.update_json,COALESCE(br.data_json,rr.data_json,os.data_json,fr.previous_package,pr.previous_package,px.previous_package) "
            + "FROM maintenance_task_dispatches d " + RESULT_BINDING
            + "LEFT JOIN maintenance_task_results r ON r.task_id=m.task_id AND m.operation_id='RELATIONS_OVERVIEW' "
            + "LEFT JOIN maintenance_backup_task_results br ON br.task_id=m.task_id AND br.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_middleware_results sr ON sr.task_id=m.task_id AND sr.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_frontend_results fr ON fr.task_id=m.task_id AND fr.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_database_upgrade_results ur ON ur.task_id=m.task_id AND ur.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_backend_results pr ON pr.task_id=m.task_id AND pr.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_relation_results rr ON rr.task_id=m.task_id AND rr.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_object_source_results os ON os.task_id=m.task_id AND os.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_previous_rollback_results px ON px.task_id=m.task_id AND px.operation_id=m.operation_id "
            + "LEFT JOIN maintenance_previous_delete_results pd ON pd.task_id=m.task_id AND pd.operation_id=m.operation_id "
            + EXACT_RESULT;
    private static final String UNGRANTED_OFFER =
            "SELECT t.task_state FROM maintenance_task_offers d " + RESULT_BINDING + EXACT_RESULT
            + "AND NOT EXISTS (SELECT 1 FROM maintenance_task_dispatches g WHERE g.task_id=m.task_id) "
            + "AND (t.task_state='QUEUED' OR (t.task_state='EXPIRED_BEFORE_DISPATCH' "
            + "AND NOT EXISTS (SELECT 1 FROM maintenance_task_outbox o WHERE o.task_id=m.task_id) "
            + "AND NOT EXISTS (SELECT 1 FROM maintenance_resource_locks l WHERE l.task_id=m.task_id) "
            + "AND NOT EXISTS (SELECT 1 FROM account_active_tasks a WHERE a.task_id=m.task_id)))";

    private final AccountService accounts;
    private final JdbcAccountRepository repository;

    public MaintenanceResultStore(AccountService accounts, JdbcAccountRepository repository) {
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.repository = Objects.requireNonNull(repository, "repository");
    }

    /** Accepts the original result or an exact replay from the currently paired executor. */
    public boolean accept(String authenticatedNodeId, MaintenanceResult result) {
        return accept(authenticatedNodeId, result, () -> true);
    }

    public boolean accept(String authenticatedNodeId, MaintenanceResult result, BooleanSupplier leaseCurrent) {
        MaintenanceTaskRequest.identifier(authenticatedNodeId);
        Objects.requireNonNull(result, "result");
        Objects.requireNonNull(leaseCurrent, "leaseCurrent");
        try {
            return accounts.withTaskCompletion((session, complete) -> repository.withConnection(session,
                    c -> accept(c, authenticatedNodeId, result, complete, leaseCurrent)));
        } catch (LeaseExpired expired) {
            if (expired.getSuppressed().length != 0) throw expired;
            return false;
        }
    }

    /** Releases a held middleware task after a trusted local operator checks the service manager. */
    public boolean reconcileMiddleware(JsonNode review) {
        return reconcileInspection(review, Operation.MIDDLEWARE_START);
    }

    public boolean reconcileFrontend(JsonNode review) {
        return reconcileInspection(review, Operation.FRONTEND_PUBLISH);
    }

    public boolean reconcileDatabaseUpgrade(JsonNode review) {
        return reconcileInspection(review, Operation.DATABASE_UPGRADE);
    }

    public boolean reconcileBackendPublication(JsonNode review) {
        if (review == null) return false;
        String operation = review.path("operation").textValue();
        if (Operation.WAR_PUBLISH.name().equals(operation)) return reconcileInspection(review, Operation.WAR_PUBLISH);
        if (Operation.INTERFACE_PUBLISH.name().equals(operation)) {
            return reconcileInspection(review, Operation.INTERFACE_PUBLISH);
        }
        return false;
    }

    public boolean reconcilePreviousPackageDeletion(JsonNode review) {
        return reconcilePreviousPackage(review, false);
    }

    public boolean reconcilePreviousPackageRollback(JsonNode review) {
        return reconcilePreviousPackage(review, true);
    }

    private boolean reconcilePreviousPackage(JsonNode review, boolean rollback) {
        if (review == null || !review.path("operation").isTextual()) return false;
        try {
            Operation operation = Operation.valueOf(review.path("operation").textValue());
            return (rollback ? operation.isPreviousPackageRollback() : operation.isPreviousPackageDeletion())
                    && reconcileInspection(review, operation);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private boolean reconcileInspection(JsonNode review, Operation kind) {
        boolean upgrade = kind == Operation.DATABASE_UPGRADE;
        boolean frontend = kind == Operation.FRONTEND_PUBLISH;
        boolean backend = kind.isBackendPublication();
        boolean deletion = kind.isPreviousPackageDeletion();
        boolean rollback = kind.isPreviousPackageRollback();
        boolean previous = deletion || rollback;
        if (review == null || !review.isObject() || review.size() != (upgrade ? 10 : previous ? 7 : 5)
                || !review.path("inspectionReference").isTextual()) return false;
        String reference = review.path("inspectionReference").textValue();
        if (!reference.matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,127}")) return false;
        final MaintenanceResult result;
        final String executor;
        final String publicationTaskId;
        final String verifiedOutcome;
        try {
            executor = MaintenanceTaskRequest.identifier(review.path("executorNodeId").textValue());
            publicationTaskId = previous
                    ? MaintenanceDispatch.canonicalUuid(review.path("publicationTaskId").textValue(), "publication task")
                    : null;
            verifiedOutcome = previous ? review.path("verifiedOutcome").textValue() : null;
            if (previous && !("FAILED_SAFE".equals(verifiedOutcome) || "SUCCEEDED".equals(verifiedOutcome))) return false;
            String operation = review.path("operation").textValue();
            if (operation == null) return false;
            Operation typed = Operation.valueOf(operation);
            if (kind.isMiddleware() ? !typed.isMiddleware() : typed != kind) return false;
            String task = review.path("taskId").textValue();
            String dispatch = review.path("dispatchId").textValue();
            result = upgrade ? MaintenanceResult.databaseUpgrade(task, dispatch, Outcome.UNKNOWN, null)
                    : frontend ? MaintenanceResult.frontend(task, dispatch, Outcome.UNKNOWN, null)
                    : backend ? MaintenanceResult.backendPublication(task, dispatch, typed, Outcome.UNKNOWN, null)
                    : deletion ? MaintenanceResult.previousPackageDeletion(task, dispatch, typed, Outcome.UNKNOWN, null)
                    : rollback ? MaintenanceResult.previousPackageRollback(task, dispatch, typed, Outcome.UNKNOWN, null, null)
                    : MaintenanceResult.middleware(task, dispatch, typed, Outcome.UNKNOWN, null);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        String table = upgrade ? "maintenance_database_upgrade_reconciliations"
                : frontend ? "maintenance_frontend_reconciliations"
                : backend ? "maintenance_backend_reconciliations"
                : deletion ? "maintenance_previous_delete_reconciliations"
                : rollback ? "maintenance_previous_rollback_reconciliations" : "maintenance_middleware_reconciliations";
        String event = upgrade ? "DATABASE_UPGRADE_RECONCILED"
                : frontend ? "FRONTEND_RECONCILED" : backend ? "BACKEND_PUBLICATION_RECONCILED"
                : deletion ? "PREVIOUS_PACKAGE_DELETE_RECONCILED"
                : rollback ? "PREVIOUS_PACKAGE_ROLLBACK_RECONCILED" : "MIDDLEWARE_RECONCILED";
        return accounts.withTaskCompletion((session, complete) -> repository.withConnection(session, c -> {
            Dispatch original = dispatch(c, executor, result);
            if (original == null || !"UNKNOWN".equals(original.outcome) || !"UNKNOWN".equals(original.taskState)
                    || original.queued || (upgrade && !matchesRecoveryScope(c, review, result))
                    || (previous && !publicationTaskId.equals(admittedPublicationTaskId(original.updateJson, kind)))) return false;
            try (PreparedStatement s = c.prepareStatement(
                    "SELECT inspection_reference" + (previous ? ",verified_outcome" : "")
                    + " FROM " + table + " WHERE task_id=?")) {
                s.setString(1, result.getTaskId());
                try (ResultSet row = s.executeQuery()) {
                    // A later task can hold the same resource, but this task must no longer own it.
                    if (row.next()) return reference.equals(row.getString(1)) && !original.resourceHeld
                            && !original.accountHeld && (!previous || verifiedOutcome.equals(row.getString(2)));
                }
            }
            if (!original.resourceHeld || !original.accountHeld) return false;
            try (PreparedStatement s = c.prepareStatement(
                    "INSERT INTO " + table + (previous
                            ? " (task_id,inspection_reference,verified_outcome) VALUES (?,?,?)"
                            : " (task_id,inspection_reference) VALUES (?,?)"))) {
                s.setString(1, result.getTaskId());
                s.setString(2, reference);
                if (previous) s.setString(3, verifiedOutcome);
                s.executeUpdate();
            }
            release(c, result.getTaskId(), original);
            complete.accept(original.accountId, result.getTaskId());
            ObjectNode details = JsonNodeFactory.instance.objectNode().put("taskId", result.getTaskId())
                    .put("dispatchId", result.getDispatchId()).put("executorNodeId", executor)
                    .put("operation", result.getOperation().name()).put("inspectionReference", reference)
                    .put("source", "OFFLINE_OPERATOR");
            if (previous) details.put("publicationTaskId", publicationTaskId).put("verifiedOutcome", verifiedOutcome);
            appendEvents(c, original, result.getTaskId(), event, "MAINTENANCE_" + event, details);
            return true;
        }));
    }

    private static String admittedPublicationTaskId(String json, Operation operation) throws SQLException {
        try {
            return json == null ? null : MaintenanceTaskRequest.canonicalUpdate(operation,
                    JSON.readTree(json)).path("publicationTaskId").textValue();
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            throw new SQLException("Invalid stored retained package request", invalid);
        }
    }

    /** Only the stopped center's local maintenance command imports operator-transferred evidence. */
    public boolean recoverBackup(JsonNode rawEvidence) {
        ObjectNode evidence;
        try {
            evidence = BackupRecoveryEvidence.canonical(rawEvidence);
        } catch (IllegalArgumentException | DateTimeException invalid) {
            return false;
        }
        Instant expiry = Instant.parse(evidence.path("requestExpiresAt").textValue());
        if (expiry.isAfter(Instant.now())) return false;
        MaintenanceResult result = BackupRecoveryEvidence.result(evidence);
        return accounts.withTaskCompletion((session, complete) -> repository.withConnection(session,
                c -> recoverBackup(c, evidence, result, expiry, complete)));
    }

    private static boolean recoverBackup(Connection c, ObjectNode evidence, MaintenanceResult result, Instant expiry,
                                         BiConsumer<String, String> complete) throws SQLException {
        String executor = evidence.path("executorNodeId").textValue();
        Dispatch original = dispatch(c, executor, result);
        if (original == null || !"UNKNOWN".equals(original.outcome) || !"UNKNOWN".equals(original.taskState)
                || original.queued || !matchesRecoveryScope(c, evidence, result)) return false;
        ObjectNode parameters;
        try {
            parameters = MaintenanceTaskRequest.canonicalUpdate(result.getOperation(), JSON.readTree(original.updateJson));
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            throw new SQLException("Invalid stored backup reconciliation parameters");
        }
        if (!evidence.path("parametersSha256").textValue().equals(
                BackupRecoveryEvidence.digest(parameters.toString().getBytes(StandardCharsets.UTF_8)))) return false;
        ObjectNode request = BackupTaskPayload.mailboxRequest(result.getOperation(), result.getTaskId(), expiry, parameters);
        if (!evidence.path("requestSha256").textValue().equals(
                BackupRecoveryEvidence.digest(request.toString().getBytes(StandardCharsets.UTF_8)))) return false;
        String attemptId = result.getOperation() == Operation.BACKUP_ARTIFACT_DELETE ? parameters.path("attemptId").textValue() : null;
        if (result.getOperation() == Operation.BACKUP_EXPORT_START) attemptId = result.getTaskId();
        if (attemptId != null) {
            if (!attemptId.equals(result.getData().path("attemptId").textValue())) return false;
        } else if (!matchesAdmittedUpdate(original.updateJson, result.getData().path("plan"))) return false;
        String proof = evidence.toString();
        try (PreparedStatement s = c.prepareStatement("SELECT evidence_json FROM maintenance_backup_reconciliations WHERE task_id=?")) {
            s.setString(1, result.getTaskId());
            try (ResultSet r = s.executeQuery()) {
                if (r.next()) return proof.equals(r.getString(1)) && !original.resourceHeld && !original.accountHeld;
            }
        }
        if (!original.resourceHeld || !original.accountHeld) return false;
        try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_backup_reconciliations "
                + "(task_id,verified_outcome,evidence_json) VALUES (?,?,?)")) {
            s.setString(1, result.getTaskId());
            s.setString(2, result.getOutcome().name());
            s.setString(3, proof);
            s.executeUpdate();
        }
        release(c, result.getTaskId(), original);
        complete.accept(original.accountId, result.getTaskId());
        ObjectNode details = evidence.deepCopy();
        details.remove(java.util.Arrays.asList("data", "parametersSha256", "scopeFingerprint"));
        details.put("source", "OFFLINE_OPERATOR");
        if (attemptId != null) details.put("attemptId", attemptId);
        appendEvents(c, original, result.getTaskId(), "BACKUP_RECONCILED", "MAINTENANCE_BACKUP_RECONCILED", details);
        return true;
    }

    private static boolean matchesRecoveryScope(Connection c, JsonNode evidence, MaintenanceResult result) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT 1 FROM maintenance_task_dispatches d "
                + "JOIN maintenance_task_bindings b ON b.task_id=d.task_id "
                + "JOIN maintenance_execution_targets e ON e.node_id=b.executor_node_id "
                + "AND e.revision=b.executor_revision AND e.target_id=b.executor_target_id "
                + "AND e.operation_id=b.operation_id AND e.resource_id=b.resource_id "
                + "WHERE d.task_id=? AND d.center_epoch=? AND b.executor_revision=? "
                + "AND b.executor_target_id=? AND b.resource_id=? AND e.scope_fingerprint=?")) {
            s.setString(1, result.getTaskId());
            s.setString(2, evidence.path("centerEpoch").textValue());
            s.setLong(3, evidence.path("executorRevision").longValue());
            s.setString(4, evidence.path("executorTargetId").textValue());
            s.setString(5, evidence.path("resourceId").textValue());
            s.setString(6, evidence.path("scopeFingerprint").textValue());
            try (ResultSet r = s.executeQuery()) {
                return r.next();
            }
        }
    }

    private static boolean accept(Connection c, String executor, MaintenanceResult result,
                                  BiConsumer<String, String> complete, BooleanSupplier leaseCurrent)
            throws SQLException {
        // The account registry is already locked. Only the executing node has to remain paired.
        try {
            MaintenanceTargets.requirePaired(c, executor);
        } catch (IllegalStateException unpaired) {
            return false;
        }

        Dispatch dispatch = dispatch(c, executor, result);
        if (dispatch == null) return reconcileDeclinedOffer(c, executor, result, complete, leaseCurrent);
        if (!leaseCurrent.getAsBoolean()) return false;
        String outcome = result.getOutcome().name();
        boolean retainHolds = result.getOutcome() == Outcome.UNKNOWN;
        ObjectNode data = result.getData();
        String dataJson = data == null ? null : data.toString();
        if (result.getOperation() == Operation.BACKUP_PLAN_UPDATE && result.getOutcome() == Outcome.SUCCEEDED
                && !matchesAdmittedUpdate(dispatch.updateJson, data.path("plan"))) return false;
        if (result.getOperation() == Operation.BACKUP_ARTIFACT_DOWNLOAD && result.getOutcome() == Outcome.SUCCEEDED) {
            try {
                if (!BackupTaskPayload.matchesDownload(JSON.readTree(dispatch.updateJson), data)) return false;
            } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException invalid) {
                throw new SQLException("Invalid stored backup download parameters", invalid);
            }
        }
        if (result.getOperation().isBackupExport() && result.getOutcome() == Outcome.SUCCEEDED) {
            try {
                if (!BackupTaskPayload.matchesExport(result.getOperation(), result.getTaskId(), JSON.readTree(dispatch.updateJson), data)) return false;
            } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException invalid) {
                throw new SQLException("Invalid stored export parameters", invalid);
            }
        }
        if (result.getOperation().isRelationDetail() && result.getOutcome() == Outcome.SUCCEEDED) {
            try {
                if (dispatch.updateJson == null
                        || !MaintenanceResult.matchesRelationRequest(result.getOperation(), JSON.readTree(dispatch.updateJson), data)) return false;
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                throw new SQLException("Invalid stored relation parameters", invalid);
            }
        }
        String artifactAttemptId = null;
        if (result.getOperation() == Operation.BACKUP_ARTIFACT_DELETE) {
            artifactAttemptId = admittedArtifactAttemptId(dispatch.updateJson);
            if (artifactAttemptId == null || (result.getOutcome() == Outcome.SUCCEEDED
                    && !artifactAttemptId.equals(data.path("attemptId").textValue()))) return false;
        }
        if (dispatch.outcome != null) {
            return outcome.equals(dispatch.outcome) && Objects.equals(result.getTableCount(), dispatch.tableCount)
                    && result.getReason() == dispatch.reason && Objects.equals(dataJson, dispatch.dataJson);
        }
        if (dispatch.queued || !"DISPATCHED".equals(dispatch.taskState) || !dispatch.resourceHeld || !dispatch.accountHeld) {
            return false;
        }

        recordResult(c, result, dataJson);
        if (!retainHolds) {
            release(c, result.getTaskId(), dispatch);
            complete.accept(dispatch.accountId, result.getTaskId());
        }
        recordEvents(c, executor, result, dispatch, artifactAttemptId);
        if (!leaseCurrent.getAsBoolean()) throw new LeaseExpired();
        return true;
    }

    private static Dispatch dispatch(Connection c, String executor, MaintenanceResult result) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(DISPATCH)) {
            bindResult(s, executor, result);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? new Dispatch(r) : null;
            }
        }
    }

    private static boolean reconcileDeclinedOffer(Connection c, String executor, MaintenanceResult result,
                                                  BiConsumer<String, String> complete, BooleanSupplier leaseCurrent)
            throws SQLException {
        Reason reason = result.getReason();
        if (result.getOutcome() != Outcome.FAILED_SAFE || result.getTableCount() != null || result.getData() != null
                || (reason != null && reason != Reason.SCOPE_MISMATCH)) return false;

        String state;
        try (PreparedStatement s = c.prepareStatement(UNGRANTED_OFFER)) {
            bindResult(s, executor, result);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return false;
                state = r.getString(1);
            }
        }
        if (!leaseCurrent.getAsBoolean()) return false;
        if ("EXPIRED_BEFORE_DISPATCH".equals(state)) return true;
        if (!MaintenanceQueueRetirement.retireDeclinedOffer(c, result.getTaskId(), complete)) return false;
        if (!leaseCurrent.getAsBoolean()) throw new LeaseExpired();
        return true;
    }

    private static void bindResult(PreparedStatement s, String executor, MaintenanceResult result) throws SQLException {
        s.setString(1, result.getTaskId());
        s.setString(2, result.getDispatchId());
        s.setString(3, executor);
        s.setString(4, result.getOperation().name());
        s.setString(5, result.getOperation().getFeature());
    }

    private static boolean matchesAdmittedUpdate(String storedUpdate, JsonNode plan) throws SQLException {
        if (storedUpdate == null) return false;
        try {
            ObjectNode update = BackupTaskPayload.update(JSON.readTree(storedUpdate));
            return plan.path("revision").longValue() == update.path("expectedRevision").longValue() + 1
                    && plan.path("enabled").equals(update.path("enabled"))
                    && plan.path("zone").equals(update.path("zone"))
                    && plan.path("time").equals(update.path("time"));
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            throw new SQLException("Invalid stored backup update");
        }
    }

    private static String admittedArtifactAttemptId(String storedArtifact) throws SQLException {
        if (storedArtifact == null) return null;
        try {
            return BackupTaskPayload.artifact(JSON.readTree(storedArtifact)).path("attemptId").textValue();
        } catch (JsonProcessingException | IllegalArgumentException invalid) {
            throw new SQLException("Invalid stored backup artifact request");
        }
    }

    private static void recordResult(Connection c, MaintenanceResult result, String dataJson) throws SQLException {
        String outcome = result.getOutcome().name();
        String reason = result.getReason() == null ? null : result.getReason().name();
        if (result.getOperation().isBackup() || result.getOperation().isRelationDetail()) {
            String table = result.getOperation().isBackup() ? "maintenance_backup_task_results"
                    : result.getOperation() == Operation.RELATIONS_SOURCE ? "maintenance_object_source_results"
                    : "maintenance_relation_results";
            try (PreparedStatement s = c.prepareStatement("INSERT INTO " + table + " "
                    + "(task_id,operation_id,outcome,data_json,reason) VALUES (?,?,?,?,?)")) {
                s.setString(1, result.getTaskId());
                s.setString(2, result.getOperation().name());
                s.setString(3, outcome);
                s.setString(4, dataJson);
                s.setString(5, reason);
                s.executeUpdate();
            }
        } else if (result.getOperation().isMiddleware() || result.getOperation().usesSourcePackage()
                || result.getOperation().isPreviousPackageMutation()) {
            String table = executionResultTable(result.getOperation());
            boolean publication = result.getOperation().isPackagePublication() || result.getOperation().isPreviousPackageRollback();
            String columns = publication ? "(task_id,operation_id,outcome,reason,previous_package) VALUES (?,?,?,?,?)"
                    : "(task_id,operation_id,outcome,reason) VALUES (?,?,?,?)";
            try (PreparedStatement s = c.prepareStatement("INSERT INTO " + table + columns)) {
                s.setString(1, result.getTaskId());
                s.setString(2, result.getOperation().name());
                s.setString(3, outcome);
                s.setString(4, reason);
                if (publication) s.setString(5, dataJson);
                s.executeUpdate();
            }
        } else {
            try (PreparedStatement s = c.prepareStatement("INSERT INTO maintenance_task_results "
                    + "(task_id,outcome,table_count,reason) VALUES (?,?,?,?)")) {
                s.setString(1, result.getTaskId());
                s.setString(2, outcome);
                if (result.getTableCount() == null) s.setNull(3, Types.INTEGER);
                else s.setInt(3, result.getTableCount());
                s.setString(4, reason);
                s.executeUpdate();
            }
        }
        try (PreparedStatement s = c.prepareStatement("UPDATE tasks SET task_state=?, "
                + "updated_at=CURRENT_TIMESTAMP WHERE id=? AND task_state='DISPATCHED'")) {
            s.setString(1, outcome);
            s.setString(2, result.getTaskId());
            if (s.executeUpdate() != 1) throw new SQLException("Maintenance task state changed during completion");
        }
    }

    private static String executionResultTable(Operation operation) {
        switch (operation) {
            case DATABASE_UPGRADE: return "maintenance_database_upgrade_results";
            case FRONTEND_PUBLISH: return "maintenance_frontend_results";
            case WAR_PUBLISH:
            case INTERFACE_PUBLISH: return "maintenance_backend_results";
            case FRONTEND_PREVIOUS_DELETE:
            case WAR_PREVIOUS_DELETE:
            case INTERFACE_PREVIOUS_DELETE: return "maintenance_previous_delete_results";
            case FRONTEND_PREVIOUS_ROLLBACK:
            case WAR_PREVIOUS_ROLLBACK:
            case INTERFACE_PREVIOUS_ROLLBACK: return "maintenance_previous_rollback_results";
            default: return "maintenance_middleware_results";
        }
    }

    private static void release(Connection c, String taskId, Dispatch dispatch) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("DELETE FROM maintenance_resource_locks "
                + "WHERE task_id=? AND node_id=? AND resource_id=?")) {
            s.setString(1, taskId);
            s.setString(2, dispatch.entry);
            s.setString(3, dispatch.resourceId);
            if (s.executeUpdate() != 1) throw new SQLException("Maintenance resource hold changed during completion");
        }
    }

    private static void recordEvents(Connection c, String executor, MaintenanceResult result, Dispatch dispatch,
                                     String artifactAttemptId) throws SQLException {
        ObjectNode details = JsonNodeFactory.instance.objectNode()
                .put("taskId", result.getTaskId())
                .put("dispatchId", result.getDispatchId())
                .put("executorNodeId", executor)
                .put("outcome", result.getOutcome().name());
        if (result.getOperation() != Operation.RELATIONS_OVERVIEW) details.put("operation", result.getOperation().name());
        if (result.getOperation().usesSourcePackage()) {
            try {
                details.set("source", MaintenanceTaskRequest.canonicalUpdate(result.getOperation(),
                        JSON.readTree(dispatch.updateJson)));
            } catch (JsonProcessingException | IllegalArgumentException invalid) {
                throw new SQLException("Invalid stored maintenance source identity", invalid);
            }
        }
        if (artifactAttemptId != null) details.put("attemptId", artifactAttemptId);
        if (result.getTableCount() != null) details.put("tableCount", result.getTableCount().intValue());
        if (result.getReason() != null) details.put("reason", result.getReason().name());
        appendEvents(c, dispatch, result.getTaskId(), result.getOutcome().name(), "MAINTENANCE_TASK_RESULT_RECORDED", details);
    }

    private static void appendEvents(Connection c, Dispatch dispatch, String taskId, String taskEvent, String auditEvent,
                                     ObjectNode details) throws SQLException {
        String json = details.toString();
        try (PreparedStatement s = c.prepareStatement("INSERT INTO task_events "
                + "(task_id,event_sequence,event_type,details_json) VALUES (?,"
                + "(SELECT COALESCE(MAX(event_sequence),0)+1 FROM task_events WHERE task_id=?),?,?)")) {
            s.setString(1, taskId);
            s.setString(2, taskId);
            s.setString(3, taskEvent);
            s.setString(4, json);
            s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement("INSERT INTO audit_events "
                + "(account_id,node_id,event_type,details_json) VALUES (?,?,?,?)")) {
            s.setString(1, dispatch.accountId);
            s.setString(2, dispatch.entry);
            s.setString(3, auditEvent);
            s.setString(4, json);
            s.executeUpdate();
        }
    }

    private static final class LeaseExpired extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static final class Dispatch {
        private final String accountId;
        private final String entry;
        private final String resourceId;
        private final String taskState;
        private final String outcome;
        private final Integer tableCount;
        private final Reason reason;
        private final boolean resourceHeld;
        private final boolean accountHeld;
        private final boolean queued;
        private final String updateJson;
        private final String dataJson;

        private Dispatch(ResultSet row) throws SQLException {
            accountId = row.getString(1);
            entry = row.getString(2);
            resourceId = row.getString(3);
            taskState = row.getString(4);
            outcome = row.getString(5);
            int count = row.getInt(6);
            tableCount = row.wasNull() ? null : count;
            String recordedReason = row.getString(7);
            reason = recordedReason == null ? null : Reason.valueOf(recordedReason);
            resourceHeld = row.getBoolean(8);
            accountHeld = row.getBoolean(9);
            queued = row.getBoolean(10);
            updateJson = row.getString(11);
            dataJson = row.getString(12);
        }
    }
}
