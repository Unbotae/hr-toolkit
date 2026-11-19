package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceBatchStore;
import com.hrtoolkit.console.platform.maintenance.MaintenanceQueueRetirement;
import com.hrtoolkit.console.platform.maintenance.CenterSqlObservations;
import com.hrtoolkit.console.platform.maintenance.SqlObservationAction;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import com.hrtoolkit.console.platform.maintenance.MaintenancePackageStore;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import java.io.IOException;
import java.util.concurrent.Semaphore;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest.Operation;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskStore;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskViews;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import com.hrtoolkit.console.platform.transport.BackupDownloadBroker;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.hrtoolkit.console.platform.center.CenterRoutes.error;
import static com.hrtoolkit.console.platform.center.CenterRoutes.failure;
import static com.hrtoolkit.console.platform.center.CenterRoutes.fields;
import static com.hrtoolkit.console.platform.center.CenterRoutes.json;
import static com.hrtoolkit.console.platform.center.CenterRoutes.text;

/** The browser surface for typed maintenance tasks on an authorized entry node. */
public final class MaintenanceBrowserRoutes implements CenterRoutes.BrowserExtension {
    private static final String ID = "[A-Za-z0-9][A-Za-z0-9._-]{0,127}";
    private static final Pattern ROUTE = Pattern.compile(
            "/api/maintenance/nodes/(" + ID + ")/(relations|relations-analysis|relations-source|backup-plan-read|backup-plan-update|backup-history"
                    + "|backup-artifact-delete|backup-artifact-download|backup-export-start|backup-export-status|middleware-start|middleware-stop|middleware-restart"
                    + "|frontend-publish|war-publish|interface-publish|database-upgrade"
                    + "|frontend-previous-delete|war-previous-delete|interface-previous-delete"
                    + "|frontend-previous-rollback|war-previous-rollback|interface-previous-rollback)"
                    + "-(targets|jobs(?:/(" + ID + "))?)");

    private static final Pattern OBSERVATION_TARGETS = Pattern.compile(
            "/api/maintenance/nodes/(" + ID + ")/sql-observation-targets");
    private static final Pattern UPLOAD = Pattern.compile(
            "/api/maintenance/nodes/(" + ID + ")/(frontend|war|interface|database-upgrade)-source");
    private static final Pattern PACKAGE_VERSIONS = Pattern.compile(
            "/api/maintenance/nodes/(" + ID + ")/(frontend|war|interface)-source-versions");
    private static final Pattern UPLOAD_TARGETS = Pattern.compile(
            "/api/maintenance/nodes/(" + ID + ")/frontend-source-targets");
    private static final Pattern SOURCE_HISTORY = Pattern.compile(
            "/api/maintenance/nodes/(" + ID + ")/(frontend-publish|war-publish|interface-publish|database-upgrade)-history");
    private static final Pattern PREVIOUS_PACKAGE = Pattern.compile(
            "/api/maintenance/nodes/(" + ID + ")/(frontend-publish|war-publish|interface-publish)-previous(-download)?");
    private static final Pattern OBSERVATION_ACTION = Pattern.compile(
            "/api/maintenance/nodes/(" + ID + ")/sql-observation");
    private static final Pattern BATCH_ROUTE = Pattern.compile(
            "/api/maintenance/package-batches/(frontend|war|interface)(?:/([a-f0-9-]{36})(?:/steps/(0|[1-9][0-9]{0,9})|/(close))?)?");
    private final MaintenanceBatchStore batches;
    private final CenterSqlObservations observations;
    private final MaintenancePackageStore packages;
    private final Semaphore uploadSlots = new Semaphore(2);
    private final AccountService accounts;
    private final MaintenanceTaskStore store;
    private final MaintenanceTaskViews views;
    private final BooleanSupplier windowOpen;
    private final Runnable acceptedActivity;
    private final String generation;
    private final BackupDownloadBroker downloads;
    private final MaintenanceQueueRetirement retirement;

    public MaintenanceBrowserRoutes(ToolkitDatabase database, AccountService accounts, JdbcAccountRepository repository,
                                    BooleanSupplier windowOpen, Runnable acceptedActivity) {
        this(database, accounts, repository, windowOpen, acceptedActivity, null);
    }

    public MaintenanceBrowserRoutes(ToolkitDatabase database, AccountService accounts, JdbcAccountRepository repository,
                                    BooleanSupplier windowOpen, Runnable acceptedActivity, String generation) {
        this(database, accounts, repository, windowOpen, acceptedActivity, generation, null);
    }

    public MaintenanceBrowserRoutes(ToolkitDatabase database, AccountService accounts, JdbcAccountRepository repository,
                                    BooleanSupplier windowOpen, Runnable acceptedActivity, String generation,
                                    BackupDownloadBroker downloads) {
        this(database, accounts, repository, windowOpen, acceptedActivity, generation, downloads, null);
    }

    public MaintenanceBrowserRoutes(ToolkitDatabase database, AccountService accounts, JdbcAccountRepository repository,
                                    BooleanSupplier windowOpen, Runnable acceptedActivity, String generation,
                                    BackupDownloadBroker downloads, MaintenancePackageStore packages) {
        this(database, accounts, repository, windowOpen, acceptedActivity, generation, downloads, packages, null);
    }

    public MaintenanceBrowserRoutes(ToolkitDatabase database, AccountService accounts, JdbcAccountRepository repository,
            BooleanSupplier windowOpen, Runnable acceptedActivity, String generation,
            BackupDownloadBroker downloads, MaintenancePackageStore packages, CenterSqlObservations observations) {
        this.observations = observations;
        this.packages = packages;
        this.batches = packages == null || generation == null ? null : new MaintenanceBatchStore(accounts, repository, packages);
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.downloads = downloads;
        this.retirement = new MaintenanceQueueRetirement(accounts, repository);
        this.store = new MaintenanceTaskStore(accounts, repository);
        this.views = new MaintenanceTaskViews(database);
        this.windowOpen = Objects.requireNonNull(windowOpen, "windowOpen");
        this.acceptedActivity = Objects.requireNonNull(acceptedActivity, "acceptedActivity");
        this.generation = generation;
    }

    @Override public boolean handlesAsync(String path) {
        return observations != null && (OBSERVATION_ACTION.matcher(path).matches()
                || PREVIOUS_PACKAGE.matcher(path).matches());
    }

    @Override public CompletableFuture<FullHttpResponse> handleAsync(String path, FullHttpRequest request,
            CenterSessionService.Session session, JsonNode body, PersonalUnlockService unlocks, Executor completion) {
        Matcher previous = PREVIOUS_PACKAGE.matcher(path);
        if (previous.matches()) {
            return previousPackage(previous.group(1), operation(previous.group(2)), request, session, body, completion,
                    previous.group(3) != null);
        }
        Operation feature = Operation.SQL_OBSERVATION;
        Matcher match = OBSERVATION_ACTION.matcher(path);
        if (!match.matches() || request.uri().contains("?")) {
            return CompletableFuture.completedFuture(error(400, "INVALID_OBSERVATION", "SQL 调试请求无效"));
        }
        String node = match.group(1);
        if (!authorized(session, node, feature)) return CompletableFuture.completedFuture(denied(feature));
        try {
            SqlObservationAction action = SqlObservationAction.valueOf(text(body, "action", "观察动作"));
            boolean start = action == SqlObservationAction.START;
            if (start) fields(body, "action", "targetId", "settingsRevision", "windowId", "arguments");
            else fields(body, "action", "targetId", "settingsRevision", "windowId", "sessionId", "arguments");
            String target = text(body, "targetId", "目标标识");
            String windowId = window(text(body, "windowId", "浏览器窗口标识"));
            JsonNode revision = body.path("settingsRevision");
            if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.longValue() < 1) {
                throw new IllegalArgumentException();
            }
            List<String> tokens = request.headers().getAll("X-Unlock-Token");
            if (tokens.size() != 1) return CompletableFuture.completedFuture(unlockDenied());
            String proof = tokens.get(0);
            BooleanSupplier permitted = () -> windowOpen.getAsBoolean() &&
                    unlocks.verify(session.getAccountId(), session.getToken(), windowId, proof,
                            ignored -> authorized(session, node, feature));
            CenterSqlObservations.Pending pending = observations.request(session.getToken(), session.getAccountId(),
                    windowId, node, target, revision.longValue(), start ? null : text(body, "sessionId", "观察会话"),
                    action, body.get("arguments"), permitted);
            if (start || action == SqlObservationAction.STOP) acceptedActivity.run();
            return pending.result.handleAsync((result, failure) -> {
                try {
                    if (!pending.current.getAsBoolean()) return denied(feature);
                    if (!views.isCurrentTarget(node, feature, target, revision.longValue()))
                        return error(409, "TARGET_UNAVAILABLE", "SQL 调试目标已变化");
                    if (failure != null || !result.isObject() || result.has("error"))
                        return error(503, "OBSERVATION_UNAVAILABLE", "SQL 调试暂不可用");
                    return json(200, ((ObjectNode) result).put("sessionId", pending.sessionId));
                } catch (SQLException | RuntimeException unavailable) {
                    return error(503, "OBSERVATION_UNAVAILABLE", "SQL 调试暂不可用");
                }
            }, completion);
        } catch (CenterRoutes.ApiFailure invalid) {
            return CompletableFuture.completedFuture(error(invalid.status, invalid.code, invalid.getMessage()));
        } catch (IllegalArgumentException invalid) {
            return CompletableFuture.completedFuture(error(400, "INVALID_OBSERVATION", "SQL 调试请求无效"));
        } catch (SecurityException denied) {
            return CompletableFuture.completedFuture(denied(feature));
        } catch (SQLException | IllegalStateException unavailable) {
            return CompletableFuture.completedFuture(error(409, "OBSERVATION_UNAVAILABLE", "SQL 调试目标或节点暂不可用"));
        }
    }

    private CompletableFuture<FullHttpResponse> previousPackage(String entry, Operation operation, FullHttpRequest request,
            CenterSessionService.Session session, JsonNode body, Executor completion, boolean download) {
        if (!authorized(session, entry, operation)) return CompletableFuture.completedFuture(denied(operation));
        try {
            if (request.uri().contains("?")) throw new IllegalArgumentException();
            fields(body, "taskId");
            String task = text(body, "taskId", "发布任务");
            BooleanSupplier current = () -> windowOpen.getAsBoolean() && authorized(session, entry, operation);
            if (download) {
                if (downloads == null) return CompletableFuture.completedFuture(
                        error(503, "PACKAGE_DOWNLOAD_UNAVAILABLE", "旧包下载暂不可用"));
                return observations.preparePreviousPackage(session.getAccountId(), entry, operation, task, current, completion)
                        .handle((prepared, failure) -> {
                            if (!current.getAsBoolean()) return denied(operation);
                            if (failure != null) return error(503, "PACKAGE_DOWNLOAD_UNAVAILABLE", "旧包下载未完成，请重试");
                            if (prepared == null) return error(404, "PACKAGE_MISSING", "原包已不存在");
                            return new MaintenanceDownloadResponse(downloads, prepared, task, operation);
                        });
            }
            return observations.requestPreviousPackage(session.getAccountId(), entry, operation, task, current, completion)
                    .handle((result, failure) -> {
                        if (!current.getAsBoolean()) return denied(operation);
                        if (failure != null) return error(503, "PACKAGE_UNAVAILABLE", "暂时无法核对节点旧包");
                        return json(200, result);
                    });
        } catch (CenterRoutes.ApiFailure invalid) {
            return CompletableFuture.completedFuture(error(invalid.status, invalid.code, invalid.getMessage()));
        } catch (IllegalArgumentException invalid) {
            return CompletableFuture.completedFuture(error(400, "INVALID_PACKAGE_TASK", "发布任务无效"));
        } catch (SecurityException denied) {
            return CompletableFuture.completedFuture(denied(operation));
        } catch (SQLException | IllegalStateException unavailable) {
            return CompletableFuture.completedFuture(error(409, "PACKAGE_UNAVAILABLE", "发布记录或执行节点暂不可用"));
        }
    }

    @Override public boolean streamsRequest(String path) {
        return packages != null && UPLOAD.matcher(path).matches();
    }

    @Override public CenterRoutes.StreamUpload openUpload(String path, HttpRequest request,
            CenterSessionService.Session session, PersonalUnlockService unlocks, BooleanSupplier connected) throws IOException {
        Matcher match = UPLOAD.matcher(path);
        if (!match.matches() || packages == null) throw failure(404, "NOT_FOUND", "接口不存在");
        if (request.headers().contains(HttpHeaderNames.TRANSFER_ENCODING)
                || !"application/octet-stream".equalsIgnoreCase(header(request, HttpHeaderNames.CONTENT_TYPE.toString()))) {
            throw failure(400, "INVALID_UPLOAD", "上传需要固定长度的二进制请求体");
        }
        long length = positiveNumber(header(request, HttpHeaderNames.CONTENT_LENGTH.toString()));
        long revision = positiveNumber(header(request, "X-Settings-Revision"));
        Operation operation = "database-upgrade".equals(match.group(2)) ? Operation.DATABASE_UPGRADE
                : operation(match.group(2) + "-publish");
        BooleanSupplier active = authorizePackageUpload(match.group(1), header(request, "X-Target-Id"), revision,
                session, header(request, "X-Window-Id"), header(request, "X-Unlock-Token"), unlocks,
                operation)
                .orElseThrow(() -> failure(403, "UPLOAD_DENIED", "上传目标或解锁状态不可用"));
        final String name = operation == Operation.DATABASE_UPGRADE ? null : packageName(request);
        if (!uploadSlots.tryAcquire()) throw failure(429, "UPLOAD_BUSY", "上传通道繁忙，请稍后重试");
        final MaintenancePackageStore.Upload receipt;
        try {
            receipt = packages.begin(length, () -> connected.getAsBoolean() && active.getAsBoolean());
        } catch (IOException | RuntimeException failed) {
            uploadSlots.release();
            throw failed;
        }
        return new CenterRoutes.StreamUpload() {
            private boolean closed;
            @Override public void write(byte[] bytes) throws IOException { receipt.write(bytes, 0, bytes.length); }
            @Override public FullHttpResponse finish() throws IOException {
                String digest = receipt.finish();
                if (operation != Operation.DATABASE_UPGRADE) {
                    try {
                        views.recordPackageVersion(operation, digest, length, name == null ? digest : name);
                    } catch (SQLException failed) {
                        throw new IOException("Unable to record source version", failed);
                    }
                }
                acceptedActivity.run();
                return json(201, Collections.singletonMap("sha256", digest));
            }
            @Override public void close() throws IOException {
                if (closed) return;
                closed = true;
                try { receipt.close(); } finally { uploadSlots.release(); }
            }
        };
    }

    private static String packageName(HttpRequest request) {
        List<String> names = request.headers().getAll("X-Package-Name");
        if (names.size() != 1 || names.get(0).length() > 3072) return null;
        try {
            String name = java.net.URLDecoder.decode(names.get(0), java.nio.charset.StandardCharsets.UTF_8.name()).trim();
            return name.isEmpty() || name.length() > 255 || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                    || name.chars().anyMatch(Character::isISOControl) ? null : name;
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String header(HttpRequest request, String name) {
        List<String> values = request.headers().getAll(name);
        if (values.size() != 1) throw failure(400, "INVALID_UPLOAD", "上传请求头缺失或重复");
        return values.get(0);
    }

    private static long positiveNumber(String value) {
        if (!value.matches("[1-9][0-9]{0,18}")) throw failure(400, "INVALID_UPLOAD", "上传长度或目标修订无效");
        try { return Long.parseLong(value); }
        catch (NumberFormatException invalid) { throw failure(400, "INVALID_UPLOAD", "上传长度或目标修订无效"); }
    }

    /** Called on the browser worker after origin, session and CSRF checks. */
    Optional<BooleanSupplier> authorizePackageUpload(String entryNode, String targetId, long revision,
            CenterSessionService.Session session, String windowId, String proof, PersonalUnlockService unlocks) {
        return authorizePackageUpload(entryNode, targetId, revision, session, windowId, proof, unlocks,
                Operation.FRONTEND_PUBLISH);
    }

    private Optional<BooleanSupplier> authorizePackageUpload(String entryNode, String targetId, long revision,
            CenterSessionService.Session session, String windowId, String proof, PersonalUnlockService unlocks,
            Operation operation) {
        if (session == null || revision < 1 || targetId == null || !targetId.matches(ID)
                || windowId == null || windowId.isEmpty() || windowId.length() > 256
                || !windowId.equals(windowId.trim()) || windowId.chars().anyMatch(Character::isISOControl)) {
            return Optional.empty();
        }
        BooleanSupplier active = () -> {
            if (!windowOpen.getAsBoolean()) return false;
            try {
                return views.isCurrentTarget(entryNode, operation, targetId, revision)
                        && unlocks.verify(session.getAccountId(), session.getToken(), windowId, proof,
                                ignored -> authorized(session, entryNode, operation));
            } catch (SQLException | SecurityException | IllegalStateException unavailable) {
                return false;
            }
        };
        return active.getAsBoolean() ? Optional.of(active) : Optional.empty();
    }

    @Override public String allowedMethod(String path) {
        Matcher batch = BATCH_ROUTE.matcher(path);
        if (batches != null && batch.matches()) return batch.group(2) != null && batch.group(3) == null && batch.group(4) == null ? "GET" : "POST";
        if (OBSERVATION_TARGETS.matcher(path).matches()) return "GET";
        if (observations != null && PREVIOUS_PACKAGE.matcher(path).matches()) return "POST";
        if (packages != null && (UPLOAD_TARGETS.matcher(path).matches() || SOURCE_HISTORY.matcher(path).matches()
                || PACKAGE_VERSIONS.matcher(path).matches())) return "GET";
        Matcher match = ROUTE.matcher(path);
        if (!match.matches() || (downloads == null && "backup-artifact-download".equals(match.group(2)))
                || (packages == null && operation(match.group(2)).usesSourcePackage())) return null;
        return "jobs".equals(match.group(3)) ? "POST" : "GET";
    }

    @Override public FullHttpResponse handle(String path, FullHttpRequest request,
                                             CenterSessionService.Session session, JsonNode body,
                                             PersonalUnlockService unlocks) {
        Matcher match = ROUTE.matcher(path);
        if (allowedMethod(path) == null) return error(404, "NOT_FOUND", "接口不存在");
        if (request.uri().indexOf('?') >= 0) return error(400, "INVALID_QUERY", "该接口不接受查询参数");
        Matcher batch = BATCH_ROUTE.matcher(path);
        if (batches != null && batch.matches()) return packageBatch(batch, request, session, body, unlocks);
        Matcher observation = OBSERVATION_TARGETS.matcher(path);
        if (observation.matches()) return observationTargets(observation.group(1), session);
        Matcher versions = PACKAGE_VERSIONS.matcher(path);
        if (versions.matches()) return packageVersions(versions.group(1), operation(versions.group(2) + "-publish"), session);
        Matcher history = SOURCE_HISTORY.matcher(path);
        boolean sourceHistory = history.matches();
        Matcher source = UPLOAD_TARGETS.matcher(path);
        boolean uploadTargets = source.matches();
        boolean sourceRead = sourceHistory || uploadTargets;
        if (!sourceRead && !match.matches()) return error(404, "NOT_FOUND", "接口不存在");
        String entryNode = sourceHistory ? history.group(1) : uploadTargets ? source.group(1) : match.group(1);
        Operation operation = uploadTargets ? Operation.FRONTEND_PUBLISH
                : operation(sourceHistory ? history.group(2) : match.group(2));
        String taskId = sourceRead ? null : match.group(4);
        try {
            if (!authorized(session, entryNode, operation)) return taskId == null ? denied(operation) : missingJob();
            if (sourceHistory) {
                ObjectNode result = views.sourceHistory(entryNode, session.getAccountId(), operation);
                return authorized(session, entryNode, operation) ? json(200, result) : denied(operation);
            }
            if (taskId != null) {
                ObjectNode result = views.findJob(entryNode, session.getAccountId(), taskId, operation);
                return result != null && authorized(session, entryNode, operation) ? json(200, result) : missingJob();
            }
            if (uploadTargets || "targets".equals(match.group(3))) {
                ObjectNode result = views.currentTargets(entryNode, operation);
                return authorized(session, entryNode, operation) ? json(200, result) : denied(operation);
            }
            return submit(entryNode, operation, request, session, body, unlocks);
        } catch (CenterRoutes.ApiFailure rejected) {
            return error(rejected.status, rejected.code, rejected.getMessage());
        } catch (SecurityException denied) {
            return taskId == null ? denied(operation) : missingJob();
        } catch (SQLException | IllegalStateException unavailable) {
            return error(503, "MAINTENANCE_UNAVAILABLE", featureLabel(operation) + "任务暂不可用，请稍后重试");
        }
    }

    private FullHttpResponse packageBatch(Matcher route, FullHttpRequest request,
                                          CenterSessionService.Session session, JsonNode body,
                                          PersonalUnlockService unlocks) {
        Operation kind = operation(route.group(1) + "-publish");
        String batchId = route.group(2);
        String position = route.group(3);
        boolean closing = route.group(4) != null;
        try {
            List<MaintenanceBatchStore.Target> targets = new ArrayList<>();
            Set<String> entries = new LinkedHashSet<>();
            if (batchId != null && position == null) {
                ObjectNode batch = views.packageBatch(batchId, session.getAccountId(), kind);
                if (batch == null) return missingJob();
                for (JsonNode step : batch.path("steps")) entries.add(step.path("entryNodeId").asText());
                if (!entries.stream().allMatch(entry -> authorized(session, entry, kind))) return missingJob();
                if (!closing) return json(200, batch);
                fields(body, "windowId");
            } else if (batchId == null) {
                fields(body, "batchId", "source", "targets", "windowId");
                batchId = text(body, "batchId", "批次编号");
                fields(body.path("source"), "sha256", "sizeBytes");
                if (!body.path("targets").isArray()) throw invalidRequest(kind);
                for (JsonNode target : body.path("targets")) {
                    fields(target, "entryNodeId", "targetId", "settingsRevision");
                    String entry = text(target, "entryNodeId", "应用服务器");
                    entries.add(entry);
                    targets.add(new MaintenanceBatchStore.Target(entry,
                            batchNumber(target.path("settingsRevision"), kind), text(target, "targetId", "发布目标")));
                }
                if (targets.size() < 2) throw invalidRequest(kind);
            } else {
                fields(body, "entryNodeId", "windowId");
                entries.add(text(body, "entryNodeId", "应用服务器"));
            }

            if (!entries.stream().allMatch(entry -> authorized(session, entry, kind))) return denied(kind);
            List<String> tokens = request.headers().getAll("X-Unlock-Token");
            if (tokens.size() != 1) return unlockDenied();
            Optional<PersonalUnlockService.VerifiedGrant> verified = unlocks.verifyGrant(
                    session.getAccountId(), session.getToken(), window(text(body, "windowId", "浏览器窗口标识")),
                    tokens.get(0), ignored -> entries.stream().allMatch(entry -> authorized(session, entry, kind)));
            if (!verified.isPresent()) return unlockDenied();
            PersonalUnlockService.VerifiedGrant grant = verified.get();

            if (closing) {
                batches.close(session.getAuthorization(), batchId, kind, entries, windowOpen,
                        grant.getSecurityRevision(), () -> unlocks.isCurrent(grant));
                return json(200, Collections.singletonMap("batchId", batchId));
            }
            if (position == null) {
                JsonNode source = body.path("source");
                String created = batches.create(session.getAuthorization(), batchId, kind,
                        text(source, "sha256", "安装包摘要"), batchNumber(source.path("sizeBytes"), kind),
                        targets, windowOpen, grant.getSecurityRevision(), () -> unlocks.isCurrent(grant));
                return json(200, Collections.singletonMap("batchId", created));
            }
            MaintenanceTaskStore.Admission admitted = batches.submit(session.getAuthorization(), batchId,
                    Integer.parseInt(position), entries.iterator().next(), kind, generation, windowOpen,
                    grant.getSecurityRevision(), () -> unlocks.isCurrent(grant));
            if (admitted.isNewlyQueued()) acceptedActivity.run();
            return json(admitted.isNewlyQueued() ? 202 : 200, Collections.singletonMap("taskId", admitted.getTaskId()));
        } catch (CenterRoutes.ApiFailure rejected) {
            return error(rejected.status, rejected.code, rejected.getMessage());
        } catch (IllegalArgumentException invalid) {
            return error(400, "INVALID_BATCH", "批量发布请求无效");
        } catch (SecurityException unauthorized) {
            return denied(kind);
        } catch (IllegalStateException conflict) {
            return batchFailure(conflict);
        } catch (SQLException unavailable) {
            return error(503, "MAINTENANCE_UNAVAILABLE", "批量发布暂不可用，请稍后重试");
        }
    }

    private static long batchNumber(JsonNode value, Operation kind) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1) throw invalidRequest(kind);
        return value.longValue();
    }

    private static FullHttpResponse batchFailure(IllegalStateException conflict) {
        String code = String.valueOf(conflict.getMessage());
        switch (code) {
            case "UNLOCK_DENIED": return unlockDenied();
            case "BATCH_UNAVAILABLE": return missingJob();
            case "BATCH_WAITING": return error(409, code, "上一台尚未完成");
            case "BATCH_PAUSED": return error(409, code, "批次已暂停，请核对上一台的任务结果");
            case "BATCH_REQUEST_CONFLICT": return error(409, code, "批次编号已用于其他计划");
            case "DUPLICATE_BATCH_RESOURCE": return error(409, code, "请选择不同的发布目标");
            case "PACKAGE_UNAVAILABLE": return error(409, code, "主控中找不到对应的完整安装包");
            case "MAINTENANCE_WINDOW_CLOSED": return error(409, code, "维护窗口已关闭");
            case "TARGET_UNAVAILABLE":
            case "NODE_UNAVAILABLE": return error(409, "TARGET_UNAVAILABLE", "任务目标已不可用，请刷新目标后重试");
            case "TARGET_BUSY": return error(409, code, "目标已有任务，请稍后重试");
            default: return error(503, "MAINTENANCE_UNAVAILABLE", "批量发布暂不可用，请稍后重试");
        }
    }

    private FullHttpResponse packageVersions(String node, Operation operation, CenterSessionService.Session session) {
        if (!authorized(session, node, operation)) return denied(operation);
        try {
            ObjectNode result;
            if (views.currentTargets(node, operation).path("targets").isEmpty()) {
                result = JsonNodeFactory.instance.objectNode();
                result.putArray("versions");
            } else {
                result = views.packageVersions(operation, packages);
            }
            return authorized(session, node, operation) ? json(200, result) : denied(operation);
        } catch (SQLException | IOException | IllegalStateException unavailable) {
            return error(503, "MAINTENANCE_UNAVAILABLE", "暂时无法读取主控安装包");
        }
    }

    private FullHttpResponse observationTargets(String node, CenterSessionService.Session session) {
        Operation operation = Operation.SQL_OBSERVATION;
        if (!authorized(session, node, operation)) return denied(operation);
        try {
            ObjectNode result = views.currentTargets(node, operation);
            if (observations != null) {
                for (JsonNode target : result.path("targets")) {
                    ((ObjectNode) target).put("ready", observations.isReady(node, target.path("targetId").textValue(),
                            target.path("settingsRevision").longValue()));
                }
            }
            return authorized(session, node, operation) ? json(200, result) : denied(operation);
        } catch (SQLException unavailable) {
            return error(503, "MAINTENANCE_UNAVAILABLE", "暂时无法读取 SQL 调试目标");
        }
    }

    private FullHttpResponse submit(String entryNode, Operation operation, FullHttpRequest request,
                                    CenterSessionService.Session session,
                                    JsonNode body, PersonalUnlockService unlocks) {
        JsonNode parameters = null;
        if (operation.hasParameters()) {
            String parameterField = operation.usesSourcePackage() ? "source"
                    : operation.isPreviousPackageMutation() ? "previous"
                    : operation == Operation.BACKUP_PLAN_UPDATE ? "update"
                    : operation == Operation.BACKUP_EXPORT_START ? "options"
                    : operation == Operation.BACKUP_EXPORT_STATUS ? "export"
                    : operation == Operation.RELATIONS_ANALYSIS ? "query"
                    : operation == Operation.RELATIONS_SOURCE ? "object" : "artifact";
            fields(body, "targetId", "settingsRevision", "requestKey", "windowId", parameterField);
            parameters = body.get(parameterField);
        } else {
            fields(body, "targetId", "settingsRevision", "requestKey", "windowId");
        }
        String targetId = text(body, "targetId", "目标标识");
        String requestKey = text(body, "requestKey", "请求标识");
        String windowId = window(text(body, "windowId", "浏览器窗口标识"));
        JsonNode revision = body.path("settingsRevision");
        if (!revision.isIntegralNumber() || !revision.canConvertToLong()) throw invalidRequest(operation);
        MaintenanceTaskRequest task;
        try {
            task = new MaintenanceTaskRequest(entryNode, targetId, revision.longValue(), requestKey, operation,
                    parameters);
        } catch (IllegalArgumentException invalid) {
            throw invalidRequest(operation);
        }
        List<String> tokens = request.headers().getAll("X-Unlock-Token");
        if (tokens.size() != 1) return unlockDenied();
        Optional<PersonalUnlockService.VerifiedGrant> verified = unlocks.verifyGrant(
                session.getAccountId(), session.getToken(), windowId, tokens.get(0),
                ignored -> authorized(session, entryNode, operation));
        if (!verified.isPresent()) return unlockDenied();
        PersonalUnlockService.VerifiedGrant grant = verified.get();

        if (operation.usesSourcePackage()) {
            if (!windowOpen.getAsBoolean()) return error(409, "MAINTENANCE_WINDOW_CLOSED", "维护窗口已关闭");
            ObjectNode source = task.getUpdate();
            try {
                if (!packages.contains(source.path("sha256").textValue(), source.path("sizeBytes").longValue())) {
                    return error(409, "PACKAGE_UNAVAILABLE", "主控中找不到对应的完整安装包");
                }
            } catch (IOException unavailable) {
                return error(503, "PACKAGE_STORE_UNAVAILABLE", "主控安装包存储暂不可用");
            }
        }

        MaintenanceTaskStore.Admission admission;
        try {
            admission = store.admit(session.getAuthorization(), task, windowOpen, grant.getSecurityRevision(),
                    () -> unlocks.isCurrent(grant), generation);
        } catch (IllegalStateException conflict) {
            switch (String.valueOf(conflict.getMessage())) {
                case "UNLOCK_DENIED":
                    return unlockDenied();
                case "MAINTENANCE_WINDOW_CLOSED":
                    return error(409, "MAINTENANCE_WINDOW_CLOSED", "维护窗口已关闭");
                case "TARGET_UNAVAILABLE":
                case "NODE_UNAVAILABLE":
                    return error(409, "TARGET_UNAVAILABLE", "任务目标已不可用，请刷新目标后重试");
                case "TARGET_BUSY":
                    return error(409, "TARGET_BUSY", "目标已有任务，请稍后重试");
                case "IDEMPOTENCY_CONFLICT":
                    return error(409, "IDEMPOTENCY_CONFLICT", "请求标识已用于其他任务");
                default:
                    throw conflict;
            }
        }
        if (admission.isNewlyQueued()) acceptedActivity.run();
        if (operation == Operation.BACKUP_ARTIFACT_DOWNLOAD) {
            if (!admission.isNewlyQueued()) return error(409, "DOWNLOAD_ALREADY_REQUESTED", "请重新发起下载");
            String taskId = admission.getTaskId();
            return new MaintenanceDownloadResponse(downloads, taskId, parameters.path("attemptId").textValue(),
                    parameters.path("sizeBytes").longValue(), "ZIP".equals(parameters.path("artifactFormat").textValue())
                            ? ".zip" : "MYSQL".equals(parameters.path("databaseType").textValue()) ? ".sql" : ".dmp",
                    () -> windowOpen.getAsBoolean() && unlocks.isCurrent(grant),
                    () -> authorized(session, entryNode, operation)
                            && accounts.get(session.getAccountId()).getSecurityRevision() == grant.getSecurityRevision(),
                    () -> retirement.retireDownload(generation, taskId));
        }
        return json(admission.isNewlyQueued() ? 202 : 200,
                Collections.singletonMap("taskId", admission.getTaskId()));
    }

    private boolean authorized(CenterSessionService.Session session, String nodeId, Operation operation) {
        return accounts.canPerformBusiness(session.getAuthorization(), nodeId, operation.getFeature());
    }

    private static Operation operation(String route) {
        switch (route) {
            case "relations": return Operation.RELATIONS_OVERVIEW;
            case "relations-analysis": return Operation.RELATIONS_ANALYSIS;
            case "relations-source": return Operation.RELATIONS_SOURCE;
            case "backup-plan-read": return Operation.BACKUP_PLAN_READ;
            case "backup-plan-update": return Operation.BACKUP_PLAN_UPDATE;
            case "backup-history": return Operation.BACKUP_HISTORY;
            case "backup-artifact-delete": return Operation.BACKUP_ARTIFACT_DELETE;
            case "backup-artifact-download": return Operation.BACKUP_ARTIFACT_DOWNLOAD;
            case "backup-export-start": return Operation.BACKUP_EXPORT_START;
            case "backup-export-status": return Operation.BACKUP_EXPORT_STATUS;
            case "middleware-start": return Operation.MIDDLEWARE_START;
            case "middleware-stop": return Operation.MIDDLEWARE_STOP;
            case "middleware-restart": return Operation.MIDDLEWARE_RESTART;
            case "frontend-publish": return Operation.FRONTEND_PUBLISH;
            case "war-publish": return Operation.WAR_PUBLISH;
            case "interface-publish": return Operation.INTERFACE_PUBLISH;
            case "database-upgrade": return Operation.DATABASE_UPGRADE;
            case "frontend-previous-delete": return Operation.FRONTEND_PREVIOUS_DELETE;
            case "war-previous-delete": return Operation.WAR_PREVIOUS_DELETE;
            case "interface-previous-delete": return Operation.INTERFACE_PREVIOUS_DELETE;
            case "frontend-previous-rollback": return Operation.FRONTEND_PREVIOUS_ROLLBACK;
            case "war-previous-rollback": return Operation.WAR_PREVIOUS_ROLLBACK;
            case "interface-previous-rollback": return Operation.INTERFACE_PREVIOUS_ROLLBACK;
            default: throw new AssertionError(route);
        }
    }

    private static String featureLabel(Operation operation) {
        if (operation.isPreviousPackageDeletion()) return "历史包删除";
        if (operation.isPreviousPackageRollback()) return "历史包回滚";
        if (operation == Operation.SQL_OBSERVATION) return "SQL 调试";
        if (operation == Operation.FRONTEND_PUBLISH) return "前端包";
        if (operation == Operation.WAR_PUBLISH) return "WAR 包";
        if (operation == Operation.INTERFACE_PUBLISH) return "接口包";
        if (operation == Operation.DATABASE_UPGRADE) return "数据库升级";
        if (operation.isMiddleware()) return "中间件控制";
        return operation.isBackup() ? "数据库备份" : "数据库关系";
    }

    private static String window(String value) {
        if (value.length() > 256 || !value.equals(value.trim()) || value.chars().anyMatch(Character::isISOControl)) {
            throw failure(400, "INVALID_WINDOW", "浏览器窗口标识必须为 1 至 256 个字符且不含首尾空白或控制字符");
        }
        return value;
    }

    private static CenterRoutes.ApiFailure invalidRequest(Operation operation) {
        return failure(400, "INVALID_MAINTENANCE_REQUEST", featureLabel(operation) + "任务参数无效");
    }

    private static FullHttpResponse missingJob() {
        return error(404, "TASK_NOT_FOUND", "任务不存在");
    }

    private static FullHttpResponse unlockDenied() {
        return error(403, "UNLOCK_DENIED", "请在当前窗口完成二级密码解锁");
    }

    private static FullHttpResponse denied(Operation operation) {
        return error(403, "ACCESS_DENIED", featureLabel(operation) + "操作未获授权");
    }
}
