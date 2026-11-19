package com.hrtoolkit.console.platform.maintenance;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.accounts.AccountFeatureCatalog;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Outcome;
import com.hrtoolkit.console.platform.maintenance.MaintenanceResult.Reason;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BackupTaskContractTest {
    private static final String TASK = "383339ee-71ca-4ea0-b46b-33918507b034";
    private static final String DISPATCH = "495136bb-4113-46d4-bd0d-e2c6944f2d12";

    @Test void oneTimeExportCannotSupplyConnectionConfigurationAndDoesNotReportAcceptanceAsExported() {
        ObjectNode options = object().put("volumeSize", "128M");
        MaintenanceTaskRequest start = new MaintenanceTaskRequest("entry", "plan", 2, "request",
                Operation.BACKUP_EXPORT_START, options);
        assertThat(Operation.BACKUP_EXPORT_START.isMutation()).isTrue();
        assertThat(Operation.BACKUP_EXPORT_STATUS.isMutation()).isFalse();
        assertThat(BackupTaskPayload.mailboxRequest(Operation.BACKUP_EXPORT_START, TASK, java.time.Instant.EPOCH,
                start.getUpdate()).path("operation").asText()).isEqualTo("START_EXPORT");
        assertThatThrownBy(() -> new MaintenanceTaskRequest("entry", "plan", 2, "request",
                Operation.BACKUP_EXPORT_START, options.put("credentialFile", "/elsewhere")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupTaskPayload.success(Operation.BACKUP_EXPORT_START,
                object().put("attemptId", TASK).put("exportState", "EXPORTED"))).isInstanceOf(IllegalArgumentException.class);
        assertThat(BackupTaskPayload.success(Operation.BACKUP_EXPORT_STATUS,
                object().put("attemptId", TASK).put("exportState", "EXPORTED")).path("exportState").asText())
                .isEqualTo("EXPORTED");
    }

    @Test void backupUpdateDigestCoversAllNormalizedFields() {
        ObjectNode first = object().put("time", "02:30").put("zone", "Asia/Shanghai")
                .put("enabled", true).put("expectedRevision", 1);
        ObjectNode reordered = object().put("expectedRevision", 1).put("enabled", true)
                .put("zone", "Asia/Shanghai").put("time", "02:30");
        MaintenanceTaskRequest request = update(first);
        assertThat(request.digest()).containsExactly(update(reordered).digest());
        byte[] original = request.digest();
        first.put("enabled", false);
        assertThat(update(first).digest()).isNotEqualTo(original);
        request.getUpdate().put("time", "08:00");
        assertThat(request.digest()).containsExactly(original);
        assertThatThrownBy(() -> update(first.put("dexpPath", "/tmp/elsewhere")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MaintenanceTaskRequest("entry", "plan", 2, "request", Operation.BACKUP_PLAN_UPDATE))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MaintenanceTaskRequest("entry", "plan", 2, "request", Operation.BACKUP_HISTORY, reordered))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void backupScheduleWireAcceptsRetentionAndBindsItToTheUpdate() {
        ObjectNode update = object().put("expectedRevision", 1).put("enabled", true)
                .put("zone", "UTC").put("time", "02:30");
        byte[] inherited = update(update).digest();
        assertThat(update(update.put("retentionCopies", 0)).digest()).isNotEqualTo(inherited);
        assertThat(BackupTaskPayload.update(update.put("retentionCopies", 365)).path("retentionCopies").intValue())
                .isEqualTo(365);
        assertThatThrownBy(() -> BackupTaskPayload.update(update.put("retentionCopies", 366)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupTaskPayload.update(update.putNull("retentionCopies")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void bindsDamengZipFormatToTheDownloadReceipt() {
        ObjectNode request = object().put("attemptId", TASK).put("artifactToken", String.join("", Collections.nCopies(64, "a")))
                .put("sizeBytes", 20).put("artifactFormat", "ZIP");
        assertThat(BackupTaskPayload.download(request).path("artifactFormat").textValue()).isEqualTo("ZIP");
        ObjectNode result = object().put("attemptId", TASK).put("sizeBytes", 20).put("artifactFormat", "ZIP");
        assertThat(BackupTaskPayload.matchesDownload(request, result)).isTrue();
        result.remove("artifactFormat");
        assertThat(BackupTaskPayload.matchesDownload(request, result)).isFalse();
        assertThatThrownBy(() -> BackupTaskPayload.download(request.deepCopy().put("databaseType", "MYSQL")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupTaskPayload.download(request.deepCopy().put("artifactFormat", "RAW")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void preservesOnlyTypedDamengOptionsInTheScheduleWire() {
        ObjectNode update = object().put("expectedRevision", 3).put("enabled", true).put("zone", "UTC").put("time", "04:30");
        ObjectNode options = update.putObject("dmOptions").put("fileVersion", 9).put("compress", true)
                .put("compressionLevel", 6).put("lowLoad", true);
        assertThat(BackupTaskPayload.update(update).path("dmOptions")).isEqualTo(options);
        assertThatThrownBy(() -> BackupTaskPayload.update(update.deepCopy().set("dmOptions",
                options.deepCopy().put("compress", false)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> BackupTaskPayload.update(update.deepCopy().set("dmOptions",
                options.deepCopy().put("schema", "OTHER")))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void validatesScopedTypedBackupResultsAndPreservesLegacyWire() {
        ObjectNode body = object().set("plan", object().put("revision", 1).put("enabled", true)
                .put("zone", "UTC").put("time", "03:45"));
        MaintenanceResult result = MaintenanceResult.backup(TASK, DISPATCH, Operation.BACKUP_PLAN_UPDATE,
                Outcome.SUCCEEDED, body, null);
        ObjectNode encoded = MaintenanceResultEndpoint.payload(result);
        assertThat(encoded.path("operation").asText()).isEqualTo("BACKUP_PLAN_UPDATE");
        assertThat(MaintenanceResultEndpoint.decode(encoded)).isEqualTo(result);
        assertThat(MaintenanceResultEndpoint.payload(new MaintenanceResult(TASK, DISPATCH, Outcome.SUCCEEDED, 2))
                .has("operation")).isFalse();
        assertThatThrownBy(() -> MaintenanceResultEndpoint.decode(encoded.deepCopy().put("operation", "BACKUP_HISTORY")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MaintenanceResult.backup(TASK, DISPATCH, Operation.BACKUP_PLAN_READ,
                Outcome.FAILED_SAFE, null, Reason.REVISION_CONFLICT)).isInstanceOf(IllegalArgumentException.class);
        MaintenanceResult stale = MaintenanceResult.backup(TASK, DISPATCH, Operation.BACKUP_PLAN_UPDATE,
                Outcome.FAILED_SAFE, null, Reason.REVISION_CONFLICT);
        assertThat(MaintenanceResultEndpoint.decode(MaintenanceResultEndpoint.payload(stale))).isEqualTo(stale);
        assertThatThrownBy(() -> MaintenanceResultEndpoint.decode(encoded.put("tableCount", 7)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void backupWirePreservesZoneIdsWithoutResolvingTheLocalTimezoneDatabase() {
        ObjectNode fields = object().put("expectedRevision", 0).put("enabled", true).put("time", "03:45");
        for (String zone : new String[] {"America/Future_City", "Etc/GMT+4", "UTC", "GMT-04:00",
                "UT+00:00:15", "+08:00", "Z"}) {
            assertThat(update(fields.put("zone", zone)).getUpdate().path("zone").textValue()).isEqualTo(zone);
            ObjectNode plan = fields.deepCopy();
            plan.remove("expectedRevision");
            ObjectNode body = object().set("plan", plan.put("revision", 0L));
            MaintenanceResult read = MaintenanceResult.backup(TASK, DISPATCH, Operation.BACKUP_PLAN_READ,
                    Outcome.SUCCEEDED, body, null);
            assertThat(MaintenanceResultEndpoint.decode(MaintenanceResultEndpoint.payload(read)).getData()).isEqualTo(body);
        }
        for (String invalid : new String[] {"/Europe/Berlin", "Area/../Zone", "UTC+8", "+19:00",
                "UTC-00:00", "America/Future City"}) {
            assertThatThrownBy(() -> update(fields.put("zone", invalid))).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void invalidZoneIsOnlyAcceptedAsASafePlanUpdateRejection() {
        Reason invalid = Reason.valueOf("INVALID_ZONE");
        MaintenanceResult rejection = MaintenanceResult.backup(TASK, DISPATCH, Operation.BACKUP_PLAN_UPDATE,
                Outcome.FAILED_SAFE, null, invalid);
        assertThat(MaintenanceResultEndpoint.decode(MaintenanceResultEndpoint.payload(rejection))).isEqualTo(rejection);
        assertThatThrownBy(() -> MaintenanceResult.backup(TASK, DISPATCH, Operation.BACKUP_PLAN_READ,
                Outcome.FAILED_SAFE, null, invalid)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MaintenanceResult.backup(TASK, DISPATCH, Operation.BACKUP_PLAN_UPDATE,
                Outcome.UNKNOWN, null, invalid)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void historyDoesNotAdmitSourcePathsArbitraryDiagnosticTextOrDuplicateIds() {
        ObjectNode row = object().put("attemptId", TASK).put("state", "ARTIFACT_UNVERIFIED")
                .put("reason", "DEXP_EXIT_ZERO").put("startedAt", "2026-11-11T05:00:00Z")
                .put("finishedAt", "2026-11-11T05:00:10Z").put("sizeBytes", 256L);
        ObjectNode value = object().put("limit", 30);
        value.putArray("attempts").add(row);
        assertThat(BackupTaskPayload.success(Operation.BACKUP_HISTORY, value)).isEqualTo(value);
        ObjectNode extra = value.deepCopy();
        ((ObjectNode) extra.path("attempts").get(0)).put("path", "/var/lib/private/backup.dmp");
        assertThatThrownBy(() -> BackupTaskPayload.success(Operation.BACKUP_HISTORY, extra))
                .isInstanceOf(IllegalArgumentException.class);
        row.put("reason", "could contain credentials");
        assertThatThrownBy(() -> BackupTaskPayload.success(Operation.BACKUP_HISTORY, value))
                .isInstanceOf(IllegalArgumentException.class);
        row.put("reason", "DEXP_EXIT_ZERO");
        value.withArray("attempts").add(row.deepCopy());
        assertThatThrownBy(() -> BackupTaskPayload.success(Operation.BACKUP_HISTORY, value))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void mysqlHistoryAndDownloadKeepTypeAndRejectContradictoryResults() {
        ObjectNode row = object().put("attemptId", TASK).put("state", "ARTIFACT_UNVERIFIED")
                .put("databaseType", "MYSQL").put("reason", "MYSQLDUMP_EXIT_ZERO")
                .put("startedAt", "2026-11-11T05:00:00Z").put("finishedAt", "2026-11-11T05:00:10Z").put("sizeBytes", 256L)
                .put("artifactState", "AVAILABLE").put("artifactToken", String.join("", Collections.nCopies(64, "a")));
        ObjectNode history = object().put("limit", 30);
        history.putArray("attempts").add(row);
        assertThat(BackupTaskPayload.success(Operation.BACKUP_HISTORY, history)).isEqualTo(history);
        row.put("reason", "DEXP_EXIT_ZERO");
        assertThatThrownBy(() -> BackupTaskPayload.success(Operation.BACKUP_HISTORY, history))
                .isInstanceOf(IllegalArgumentException.class);

        ObjectNode request = object().put("attemptId", TASK).put("sizeBytes", 256L)
                .put("databaseType", "MYSQL").put("artifactToken", String.join("", Collections.nCopies(64, "a")));
        ObjectNode result = request.deepCopy();
        result.remove("artifactToken");
        assertThat(BackupTaskPayload.success(Operation.BACKUP_ARTIFACT_DOWNLOAD, result)).isEqualTo(result);
        assertThat(BackupTaskPayload.matchesDownload(request, result)).isTrue();
        result.remove("databaseType");
        assertThat(BackupTaskPayload.matchesDownload(request, result)).isFalse();
    }
    @Test void deletionHasAnIndependentGrantAndBindsTheExactObject() {
        String feature = "db.backup.delete";
        assertThat(RuntimeEdition.REGULAR.allows(feature)).isFalse();
        assertThat(RuntimeEdition.MAINTENANCE.allows(feature)).isTrue();
        assertThatThrownBy(() -> AccountFeatureCatalog.validate(Collections.singleton(feature)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(AccountFeatureCatalog.validate(new HashSet<>(Arrays.asList("db.backup.mode", feature))))
                .contains(feature);

        Operation delete = Operation.valueOf("BACKUP_ARTIFACT_DELETE");
        String token = String.join("", Collections.nCopies(64, "a"));
        ObjectNode requested = object().put("artifactToken", token).put("attemptId", TASK);
        MaintenanceTaskRequest removal = new MaintenanceTaskRequest("entry", "plan", 2, "request", delete, requested);
        assertThat(removal.getUpdate()).isEqualTo(requested);
        assertThat(removal.digest()).containsExactly(new MaintenanceTaskRequest("entry", "plan", 2, "request", delete,
                object().put("attemptId", TASK).put("artifactToken", token)).digest());
        assertThat(removal.digest()).isNotEqualTo(new MaintenanceTaskRequest("entry", "plan", 2, "request", delete,
                requested.deepCopy().put("attemptId", DISPATCH)).digest());
        assertThatThrownBy(() -> new MaintenanceTaskRequest("entry", "plan", 2, "request", delete,
                requested.deepCopy().put("file", "/tmp/backup.dmp"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MaintenanceTaskRequest("entry", "plan", 2, "request", delete,
                requested.deepCopy().put("artifactToken", "other-file"))).isInstanceOf(IllegalArgumentException.class);

        ObjectNode data = object().put("attemptId", TASK).put("removed", true);
        MaintenanceResult deleted = MaintenanceResult.backup(TASK, DISPATCH, delete, Outcome.SUCCEEDED, data, null);
        assertThat(MaintenanceResultEndpoint.decode(MaintenanceResultEndpoint.payload(deleted))).isEqualTo(deleted);
        assertThatThrownBy(() -> MaintenanceResult.backup(TASK, DISPATCH, delete, Outcome.SUCCEEDED,
                data.deepCopy().put("removed", false), null)).isInstanceOf(IllegalArgumentException.class);
        Reason unavailable = Reason.valueOf("ARTIFACT_UNAVAILABLE");
        assertThatThrownBy(() -> MaintenanceResult.backup(TASK, DISPATCH, Operation.BACKUP_HISTORY,
                Outcome.FAILED_SAFE, null, unavailable)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void historyPreservesRemovedRecordsAndKeepsTheirTokenPrivate() {
        ObjectNode row = object().put("attemptId", TASK).put("state", "ARTIFACT_UNVERIFIED")
                .put("reason", "DEXP_EXIT_ZERO").put("startedAt", "2026-11-11T05:00:00Z")
                .put("finishedAt", "2026-11-11T05:00:10Z").put("sizeBytes", 256L)
                .put("artifactState", "AVAILABLE").put("artifactToken", String.join("", Collections.nCopies(64, "b")));
        ObjectNode value = object().put("limit", 30);
        value.putArray("attempts").add(row);
        assertThat(BackupTaskPayload.success(Operation.BACKUP_HISTORY, value)).isEqualTo(value);
        row.put("artifactState", "DELETE_PENDING");
        assertThat(BackupTaskPayload.success(Operation.BACKUP_HISTORY, value)).isEqualTo(value);
        row.put("artifactState", "REMOVED");
        assertThatThrownBy(() -> BackupTaskPayload.success(Operation.BACKUP_HISTORY, value))
                .isInstanceOf(IllegalArgumentException.class);
        row.remove("artifactToken");
        assertThat(BackupTaskPayload.success(Operation.BACKUP_HISTORY, value)).isEqualTo(value);
    }

    private static MaintenanceTaskRequest update(ObjectNode update) {
        return new MaintenanceTaskRequest("entry", "plan", 2, "request", Operation.BACKUP_PLAN_UPDATE, update);
    }

    private static ObjectNode object() { return JsonNodeFactory.instance.objectNode(); }

    @Test void downloadBindsArtifactAndSizeButReportsOnlyTransferMetadata() {
        Operation op = Operation.valueOf("BACKUP_ARTIFACT_DOWNLOAD");
        String attempt = "a2345678-abcd-1234-9876-abcdef123456";
        com.fasterxml.jackson.databind.node.ObjectNode parameters =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                .put("attemptId", attempt).put("artifactToken",
                        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
                .put("sizeBytes", 1024);
        assertThat(op.isBackup()).isTrue();
        assertThat(op.isMutation()).isFalse();
        assertThat(op.hasParameters()).isTrue();
        assertThat(op.getFeature()).isEqualTo("db.backup.download");
        assertThat(MaintenanceTaskRequest.canonicalUpdate(op, parameters).path("sizeBytes").longValue()).isEqualTo(1024);
        assertThatThrownBy(() -> MaintenanceTaskRequest.canonicalUpdate(op, parameters.deepCopy().put("sizeBytes", 0)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MaintenanceTaskRequest.canonicalUpdate(op, parameters.deepCopy().put("path", "/tmp/dmp")))
                .isInstanceOf(IllegalArgumentException.class);
        com.fasterxml.jackson.databind.node.ObjectNode result = BackupTaskPayload.success(op,
                parameters.deepCopy().without("artifactToken"));
        assertThat(BackupTaskPayload.matchesDownload(parameters, result)).isTrue();
        assertThat(BackupTaskPayload.matchesDownload(parameters, result.deepCopy().put("sizeBytes", 1025))).isFalse();
        assertThatThrownBy(() -> BackupTaskPayload.success(op, result.deepCopy().put("body", "bytes")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
