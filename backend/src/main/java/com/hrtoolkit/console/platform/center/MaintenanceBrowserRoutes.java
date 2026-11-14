package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceQueueRetirement;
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
            "/api/maintenance/nodes/(" + ID + ")/(relations|backup-plan-read|backup-plan-update|backup-history"
                    + "|backup-artifact-delete|backup-artifact-download|middleware-start|middleware-stop|middleware-restart)"
                    + "-(targets|jobs(?:/(" + ID + "))?)");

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
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.downloads = downloads;
        this.retirement = new MaintenanceQueueRetirement(accounts, repository);
        this.store = new MaintenanceTaskStore(accounts, repository);
        this.views = new MaintenanceTaskViews(database);
        this.windowOpen = Objects.requireNonNull(windowOpen, "windowOpen");
        this.acceptedActivity = Objects.requireNonNull(acceptedActivity, "acceptedActivity");
        this.generation = generation;
    }

    /** Called on the browser worker after origin, session and CSRF checks. */
    Optional<BooleanSupplier> authorizePackageUpload(String entryNode, String targetId, long revision,
            CenterSessionService.Session session, String windowId, String proof, PersonalUnlockService unlocks) {
        Operation operation = Operation.FRONTEND_PUBLISH;
        if (session == null || revision < 1 || targetId == null || !targetId.matches(ID)
                || windowId == null || windowId.isEmpty() || windowId.length() > 256
                || !windowId.equals(windowId.trim()) || windowId.chars().anyMatch(Character::isISOControl)) {
            return Optional.empty();
        }
        BooleanSupplier active = () -> {
            if (!windowOpen.getAsBoolean()) return false;
            try {
                return currentPackageTarget(entryNode, targetId, revision)
                        && unlocks.verify(session.getAccountId(), session.getToken(), windowId, proof,
                                ignored -> authorized(session, entryNode, operation));
            } catch (SecurityException | IllegalStateException unavailable) {
                return false;
            }
        };
        return active.getAsBoolean() ? Optional.of(active) : Optional.empty();
    }

    private boolean currentPackageTarget(String entryNode, String targetId, long revision) {
        try {
            return views.isCurrentTarget(entryNode, Operation.FRONTEND_PUBLISH, targetId, revision);
        } catch (SQLException unavailable) {
            return false;
        }
    }

    @Override public String allowedMethod(String path) {
        Matcher match = ROUTE.matcher(path);
        if (!match.matches() || (downloads == null && "backup-artifact-download".equals(match.group(2)))) return null;
        return "jobs".equals(match.group(3)) ? "POST" : "GET";
    }

    @Override public FullHttpResponse handle(String path, FullHttpRequest request,
                                             CenterSessionService.Session session, JsonNode body,
                                             PersonalUnlockService unlocks) {
        Matcher match = ROUTE.matcher(path);
        if (allowedMethod(path) == null || !match.matches()) return error(404, "NOT_FOUND", "接口不存在");
        if (request.uri().indexOf('?') >= 0) return error(400, "INVALID_QUERY", "该接口不接受查询参数");
        String entryNode = match.group(1);
        Operation operation = operation(match.group(2));
        String taskId = match.group(4);
        try {
            if (!authorized(session, entryNode, operation)) return taskId == null ? denied(operation) : missingJob();
            if (taskId != null) {
                ObjectNode result = views.findJob(entryNode, session.getAccountId(), taskId, operation);
                return result != null && authorized(session, entryNode, operation) ? json(200, result) : missingJob();
            }
            if ("targets".equals(match.group(3))) {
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

    private FullHttpResponse submit(String entryNode, Operation operation, FullHttpRequest request,
                                    CenterSessionService.Session session,
                                    JsonNode body, PersonalUnlockService unlocks) {
        JsonNode parameters = null;
        if (operation.hasParameters()) {
            String parameterField = operation == Operation.BACKUP_PLAN_UPDATE ? "update" : "artifact";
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
                    parameters.path("sizeBytes").longValue(),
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
            case "backup-plan-read": return Operation.BACKUP_PLAN_READ;
            case "backup-plan-update": return Operation.BACKUP_PLAN_UPDATE;
            case "backup-history": return Operation.BACKUP_HISTORY;
            case "backup-artifact-delete": return Operation.BACKUP_ARTIFACT_DELETE;
            case "backup-artifact-download": return Operation.BACKUP_ARTIFACT_DOWNLOAD;
            case "middleware-start": return Operation.MIDDLEWARE_START;
            case "middleware-stop": return Operation.MIDDLEWARE_STOP;
            case "middleware-restart": return Operation.MIDDLEWARE_RESTART;
            default: throw new AssertionError(route);
        }
    }

    private static String featureLabel(Operation operation) {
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
