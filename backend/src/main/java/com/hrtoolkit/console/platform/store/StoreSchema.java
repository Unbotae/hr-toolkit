package com.hrtoolkit.console.platform.store;
import java.util.Collections;
import java.util.List;
import java.util.Arrays;

final class StoreSchema {
    private StoreSchema() { }

    static List<SchemaMigration> migrations() {
        return Arrays.asList(new SchemaMigration(1, "embedded store foundation", Arrays.asList(
            "CREATE TABLE IF NOT EXISTS nodes (id VARCHAR(128) PRIMARY KEY, display_name VARCHAR(300) NOT NULL, created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL, deleted_at TIMESTAMP WITH TIME ZONE)",
            "CREATE TABLE IF NOT EXISTS node_enrollments (node_id VARCHAR(128) PRIMARY KEY REFERENCES nodes(id), "
                + "enrollment_state VARCHAR(16) NOT NULL CHECK(enrollment_state IN ('PENDING','PAIRED','REVOKED')), "
                + "invitation_hash BINARY(32), credential_hash BINARY(32), "
                + "created_at TIMESTAMP(9) WITH TIME ZONE NOT NULL, invitation_expires_at TIMESTAMP(9) WITH TIME ZONE NOT NULL, "
                + "paired_at TIMESTAMP(9) WITH TIME ZONE, revoked_at TIMESTAMP(9) WITH TIME ZONE, last_seen_at TIMESTAMP(9) WITH TIME ZONE, "
                + "CHECK(invitation_expires_at > created_at), "
                + "CHECK((enrollment_state = 'PENDING' AND invitation_hash IS NOT NULL AND credential_hash IS NULL AND paired_at IS NULL AND revoked_at IS NULL AND last_seen_at IS NULL) "
                + "OR (enrollment_state = 'PAIRED' AND invitation_hash IS NULL AND credential_hash IS NOT NULL AND paired_at IS NOT NULL AND revoked_at IS NULL) "
                + "OR (enrollment_state = 'REVOKED' AND invitation_hash IS NULL AND credential_hash IS NULL AND revoked_at IS NOT NULL)))",
            "CREATE TABLE IF NOT EXISTS accounts (id VARCHAR(128) PRIMARY KEY, "
                + "username VARCHAR(128) NOT NULL UNIQUE CHECK(username = LOWER(TRIM(username)) AND CHAR_LENGTH(username) > 0), "
                + "display_name VARCHAR(300), role VARCHAR(32) DEFAULT 'OPERATOR' NOT NULL CHECK(role IN ('ADMINISTRATOR','OPERATOR')), "
                + "account_state VARCHAR(32) DEFAULT 'ACTIVE' NOT NULL CHECK(account_state IN ('ACTIVE','PENDING_DISABLE','PENDING_DELETE','DISABLED','DELETED')), "
                + "login_password_hash VARCHAR(1024), login_salt VARCHAR(1024), login_iterations INT, "
                + "secondary_password_hash VARCHAR(1024), secondary_salt VARCHAR(1024), secondary_iterations INT, "
                + "login_reset_required BOOLEAN DEFAULT TRUE NOT NULL, secondary_reset_required BOOLEAN DEFAULT TRUE NOT NULL, "
                + "terminals_cancelled BOOLEAN DEFAULT FALSE NOT NULL, revocation_generation BIGINT DEFAULT 0 NOT NULL CHECK(revocation_generation >= 0), "
                + "security_revision BIGINT DEFAULT 0 NOT NULL CHECK(security_revision >= 0), "
                + "administrator_slot INT GENERATED ALWAYS AS (CASE WHEN role = 'ADMINISTRATOR' THEN 1 ELSE NULL END) UNIQUE, "
                + "created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL, deleted_at TIMESTAMP WITH TIME ZONE, "
                + "CHECK((login_password_hash IS NULL AND login_salt IS NULL AND login_iterations IS NULL) OR "
                + "(login_password_hash IS NOT NULL AND login_salt IS NOT NULL AND login_iterations IS NOT NULL AND login_iterations > 0)), "
                + "CHECK((secondary_password_hash IS NULL AND secondary_salt IS NULL AND secondary_iterations IS NULL) OR "
                + "(secondary_password_hash IS NOT NULL AND secondary_salt IS NOT NULL AND secondary_iterations IS NOT NULL AND secondary_iterations > 0)))",
            "CREATE TRIGGER IF NOT EXISTS accounts_tombstone BEFORE UPDATE, DELETE ON accounts FOR EACH ROW CALL 'com.hrtoolkit.console.platform.store.AccountTombstoneTrigger'",
            "CREATE TABLE IF NOT EXISTS node_settings (node_id VARCHAR(128) NOT NULL REFERENCES nodes(id), revision BIGINT NOT NULL CHECK(revision > 0), settings_json CLOB NOT NULL CHECK(settings_json IS JSON OBJECT WITH UNIQUE KEYS), validated_at TIMESTAMP WITH TIME ZONE NOT NULL, validated_by VARCHAR(128) REFERENCES accounts(id), PRIMARY KEY(node_id, revision))",
            "CREATE TABLE IF NOT EXISTS account_node_grants (account_id VARCHAR(128) NOT NULL REFERENCES accounts(id), node_id VARCHAR(128) NOT NULL REFERENCES nodes(id), PRIMARY KEY(account_id, node_id))",
            "CREATE TABLE IF NOT EXISTS account_feature_grants (account_id VARCHAR(128) NOT NULL REFERENCES accounts(id), feature_id VARCHAR(128) NOT NULL, PRIMARY KEY(account_id, feature_id))",
            "CREATE TABLE IF NOT EXISTS account_active_tasks (account_id VARCHAR(128) NOT NULL REFERENCES accounts(id), task_id VARCHAR(128) NOT NULL, PRIMARY KEY(account_id, task_id))",
            "CREATE TABLE IF NOT EXISTS account_registry_lock (id INT PRIMARY KEY CHECK(id = 1))",
            "CREATE TABLE IF NOT EXISTS tasks (id VARCHAR(128) PRIMARY KEY, node_id VARCHAR(128) NOT NULL REFERENCES nodes(id), account_id VARCHAR(128) REFERENCES accounts(id), feature_id VARCHAR(128) NOT NULL, task_state VARCHAR(40) NOT NULL, created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL, updated_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)",
            "CREATE TABLE IF NOT EXISTS task_events (task_id VARCHAR(128) NOT NULL REFERENCES tasks(id), event_sequence BIGINT NOT NULL CHECK(event_sequence > 0), event_type VARCHAR(128) NOT NULL, details_json CLOB DEFAULT '{}' NOT NULL CHECK(details_json IS JSON OBJECT WITH UNIQUE KEYS), occurred_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL, PRIMARY KEY(task_id, event_sequence))",
            "CREATE TABLE IF NOT EXISTS audit_events (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, account_id VARCHAR(128) REFERENCES accounts(id), node_id VARCHAR(128) REFERENCES nodes(id), event_type VARCHAR(128) NOT NULL, details_json CLOB DEFAULT '{}' NOT NULL CHECK(details_json IS JSON OBJECT WITH UNIQUE KEYS), occurred_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)",
            "CREATE TABLE IF NOT EXISTS scheduled_plans (id VARCHAR(128) PRIMARY KEY, node_id VARCHAR(128) NOT NULL REFERENCES nodes(id), account_id VARCHAR(128) REFERENCES accounts(id), feature_id VARCHAR(128) NOT NULL, schedule_expression VARCHAR(300) NOT NULL, zone_id VARCHAR(100) NOT NULL, enabled BOOLEAN DEFAULT FALSE NOT NULL, revision BIGINT DEFAULT 1 NOT NULL CHECK(revision > 0), settings_json CLOB DEFAULT '{}' NOT NULL CHECK(settings_json IS JSON OBJECT WITH UNIQUE KEYS), next_run_at TIMESTAMP WITH TIME ZONE, created_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP NOT NULL)",
            "CREATE INDEX IF NOT EXISTS idx_tasks_node_created ON tasks(node_id, created_at)",
            "CREATE INDEX IF NOT EXISTS idx_audit_node_occurred ON audit_events(node_id, occurred_at)",
            "CREATE INDEX IF NOT EXISTS idx_plans_due ON scheduled_plans(enabled, next_run_at)"
        ), c -> {
            try (java.sql.PreparedStatement s = c.prepareStatement("INSERT INTO account_registry_lock(id) VALUES (?)")) {
                s.setInt(1, 1);
                s.executeUpdate();
            }
        }), new SchemaMigration(2, "account login revision", Collections.singletonList(
            "ALTER TABLE accounts ADD COLUMN IF NOT EXISTS login_revision BIGINT DEFAULT 1 NOT NULL CHECK(login_revision >= 1)"
        ), c -> { }));
    }
}
