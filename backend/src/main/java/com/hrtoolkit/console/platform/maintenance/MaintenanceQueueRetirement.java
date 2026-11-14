package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;

/** Settles queues abandoned before dispatch under the same registry lock as admission and dispatch. */
public final class MaintenanceQueueRetirement {
    private static final int BATCH_SIZE = 64;
    private static final String CANDIDATES =
            "SELECT m.task_id,m.account_id,m.node_id,m.resource_id "
            + "FROM maintenance_task_outbox o "
            + "JOIN maintenance_tasks m ON m.task_id=o.task_id "
            + "JOIN tasks t ON t.id=m.task_id AND t.account_id=m.account_id AND t.node_id=m.node_id "
            + "JOIN account_active_tasks a ON a.task_id=m.task_id AND a.account_id=m.account_id "
            + "JOIN maintenance_resource_locks l ON l.task_id=m.task_id "
            + "AND l.node_id=m.node_id AND l.resource_id=m.resource_id "
            + "LEFT JOIN maintenance_browser_admissions w ON w.task_id=m.task_id "
            + "WHERE t.task_state='QUEUED' "
            + "AND NOT EXISTS (SELECT 1 FROM maintenance_task_dispatches d WHERE d.task_id=m.task_id) "
            + "AND NOT EXISTS (SELECT 1 FROM account_active_tasks extra "
            + "WHERE extra.task_id=m.task_id AND extra.account_id<>m.account_id) ";

    private final AccountService accounts;
    private final JdbcAccountRepository repository;

    public MaintenanceQueueRetirement(AccountService accounts, JdbcAccountRepository repository) {
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.repository = Objects.requireNonNull(repository, "repository");
    }

    public int retirePrior(String activeWindow) {
        return retire(activeWindow, "AND (w.window_id IS NULL OR w.window_id<>?) ", "PRIOR_WINDOW");
    }

    public int retireCurrent(String windowId) {
        return retire(windowId, "AND w.window_id=? ", "WINDOW_CLOSED");
    }

    public int retireExpiredOffers(String activeWindow) {
        return retire(activeWindow, "AND w.window_id=? "
                + "AND EXISTS (SELECT 1 FROM maintenance_task_offers f WHERE f.task_id=m.task_id "
                + "AND f.expires_at<=CURRENT_TIMESTAMP) ", "OFFER_EXPIRED");
    }

    /** Only abandons a still-queued download owned by this runtime window. */
    public void retireDownload(String windowId, String taskId) {
        requireWindowId(windowId);
        MaintenanceDispatch.canonicalUuid(taskId, "task ID");
        accounts.withTaskCompletion((session, complete) -> repository.withConnection(session, c -> {
            try (PreparedStatement s = c.prepareStatement(CANDIDATES
                    + "AND w.window_id=? AND m.task_id=? AND m.operation_id='BACKUP_ARTIFACT_DOWNLOAD'")) {
                s.setString(1, windowId);
                s.setString(2, taskId);
                try (ResultSet r = s.executeQuery()) {
                    if (r.next()) retireCandidate(c, new Candidate(r), "DOWNLOAD_RECEIVER_CLOSED", complete);
                }
            }
            return null;
        }));
    }

    static String requireWindowId(String windowId) {
        if (windowId == null || windowId.length() != 36 || !UUID.fromString(windowId).toString().equals(windowId))
            throw new IllegalArgumentException("Invalid maintenance window identifier");
        return windowId;
    }

    private int retire(String windowId, String scope, String reason) {
        requireWindowId(windowId);
        int retired = 0;
        int count;
        do {
            count = accounts.withTaskCompletion((session, complete) -> repository.withConnection(session,
                    c -> retireBatch(c, windowId, scope, reason, complete)));
            retired = Math.addExact(retired, count);
        } while (count == BATCH_SIZE);
        return retired;
    }

    private static int retireBatch(Connection c, String windowId, String scope, String reason,
                                   BiConsumer<String, String> complete) throws SQLException {
        List<Candidate> candidates = new ArrayList<>(BATCH_SIZE);
        try (PreparedStatement s = c.prepareStatement(CANDIDATES + scope
                + "ORDER BY o.queued_at,o.task_id FETCH FIRST " + BATCH_SIZE + " ROWS ONLY")) {
            s.setString(1, windowId);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) candidates.add(new Candidate(r));
            }
        }
        for (Candidate candidate : candidates) {
            retireCandidate(c, candidate, reason, complete);
        }
        return candidates.size();
    }

    // The caller has matched the offer to the authenticated executor under the registry lock.
    static boolean retireDeclinedOffer(Connection c, String taskId, BiConsumer<String, String> complete)
            throws SQLException {
        Candidate candidate;
        try (PreparedStatement s = c.prepareStatement(CANDIDATES + "AND m.task_id=?")) {
            s.setString(1, taskId);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return false;
                candidate = new Candidate(r);
            }
        }
        retireCandidate(c, candidate, "OFFER_DECLINED", complete);
        return true;
    }

    private static void retireCandidate(Connection c, Candidate candidate, String reason,
                                        BiConsumer<String, String> complete) throws SQLException {
        expire(c, candidate);
        complete.accept(candidate.accountId, candidate.taskId);
        recordEvents(c, candidate, reason);
    }

    private static void expire(Connection c, Candidate candidate) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("UPDATE tasks SET task_state='EXPIRED_BEFORE_DISPATCH', "
                + "updated_at=CURRENT_TIMESTAMP WHERE id=? AND node_id=? AND account_id=? AND task_state='QUEUED' "
                + "AND NOT EXISTS (SELECT 1 FROM maintenance_task_dispatches d WHERE d.task_id=tasks.id)")) {
            s.setString(1, candidate.taskId);
            s.setString(2, candidate.nodeId);
            s.setString(3, candidate.accountId);
            if (s.executeUpdate() != 1) throw new SQLException("Maintenance task changed during retirement");
        }
        try (PreparedStatement s = c.prepareStatement("DELETE FROM maintenance_task_outbox WHERE task_id=?")) {
            s.setString(1, candidate.taskId);
            if (s.executeUpdate() != 1) throw new SQLException("Maintenance outbox changed during retirement");
        }
        try (PreparedStatement s = c.prepareStatement("DELETE FROM maintenance_resource_locks "
                + "WHERE task_id=? AND node_id=? AND resource_id=?")) {
            s.setString(1, candidate.taskId);
            s.setString(2, candidate.nodeId);
            s.setString(3, candidate.resourceId);
            if (s.executeUpdate() != 1) throw new SQLException("Maintenance resource hold changed during retirement");
        }
    }

    private static void recordEvents(Connection c, Candidate candidate, String reason) throws SQLException {
        String details = JsonNodeFactory.instance.objectNode().put("taskId", candidate.taskId).put("reason", reason).toString();
        try (PreparedStatement s = c.prepareStatement("INSERT INTO task_events "
                + "(task_id,event_sequence,event_type,details_json) VALUES (?,"
                + "(SELECT COALESCE(MAX(event_sequence),0)+1 FROM task_events WHERE task_id=?),"
                + "'EXPIRED_BEFORE_DISPATCH',?)")) {
            s.setString(1, candidate.taskId);
            s.setString(2, candidate.taskId);
            s.setString(3, details);
            s.executeUpdate();
        }
        try (PreparedStatement s = c.prepareStatement("INSERT INTO audit_events "
                + "(account_id,node_id,event_type,details_json) VALUES (?,?,'MAINTENANCE_TASK_EXPIRED_BEFORE_DISPATCH',?)")) {
            s.setString(1, candidate.accountId);
            s.setString(2, candidate.nodeId);
            s.setString(3, details);
            s.executeUpdate();
        }
    }

    private static final class Candidate {
        private final String taskId;
        private final String accountId;
        private final String nodeId;
        private final String resourceId;

        private Candidate(ResultSet row) throws SQLException {
            taskId = row.getString(1);
            accountId = row.getString(2);
            nodeId = row.getString(3);
            resourceId = row.getString(4);
        }
    }
}
