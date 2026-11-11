package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hrtoolkit.console.platform.accounts.AccountService;
import com.hrtoolkit.console.platform.accounts.JdbcAccountRepository;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskRequest;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskStore;
import com.hrtoolkit.console.platform.maintenance.MaintenanceTaskViews;
import com.hrtoolkit.console.platform.store.ToolkitDatabase;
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

/** The maintenance browser surface for the fixed database relations operation. */
public final class MaintenanceBrowserRoutes implements CenterRoutes.BrowserExtension {
    private static final String FEATURE = "db.relations";
    private static final String ID = "[A-Za-z0-9][A-Za-z0-9._-]{0,127}";
    private static final Pattern ROUTE = Pattern.compile(
            "/api/maintenance/nodes/(" + ID + ")/(relations-targets|relations-jobs(?:/(" + ID + "))?)");

    private final AccountService accounts;
    private final MaintenanceTaskStore store;
    private final MaintenanceTaskViews views;
    private final BooleanSupplier windowOpen;
    private final Runnable acceptedActivity;
    private final String generation;

    public MaintenanceBrowserRoutes(ToolkitDatabase database, AccountService accounts, JdbcAccountRepository repository,
                                    BooleanSupplier windowOpen, Runnable acceptedActivity) {
        this(database, accounts, repository, windowOpen, acceptedActivity, null);
    }

    public MaintenanceBrowserRoutes(ToolkitDatabase database, AccountService accounts, JdbcAccountRepository repository,
                                    BooleanSupplier windowOpen, Runnable acceptedActivity, String generation) {
        this.accounts = Objects.requireNonNull(accounts, "accounts");
        this.store = new MaintenanceTaskStore(accounts, repository);
        this.views = new MaintenanceTaskViews(database);
        this.windowOpen = Objects.requireNonNull(windowOpen, "windowOpen");
        this.acceptedActivity = Objects.requireNonNull(acceptedActivity, "acceptedActivity");
        this.generation = generation;
    }

    @Override public String allowedMethod(String path) {
        Matcher match = ROUTE.matcher(path);
        if (!match.matches()) return null;
        return "relations-jobs".equals(match.group(2)) ? "POST" : "GET";
    }

    @Override public FullHttpResponse handle(String path, FullHttpRequest request,
                                             CenterSessionService.Session session, JsonNode body,
                                             PersonalUnlockService unlocks) {
        Matcher match = ROUTE.matcher(path);
        if (!match.matches()) return error(404, "NOT_FOUND", "接口不存在");
        if (request.uri().indexOf('?') >= 0) return error(400, "INVALID_QUERY", "该接口不接受查询参数");
        String entryNode = match.group(1);
        String taskId = match.group(3);
        try {
            if (!authorized(session, entryNode)) return taskId == null ? denied() : missingJob();
            if (taskId != null) {
                ObjectNode result = views.findRelationsJob(entryNode, session.getAccountId(), taskId);
                return result != null && authorized(session, entryNode) ? json(200, result) : missingJob();
            }
            if ("relations-targets".equals(match.group(2))) {
                ObjectNode result = views.currentRelationsTargets(entryNode);
                return authorized(session, entryNode) ? json(200, result) : denied();
            }
            return submit(entryNode, request, session, body, unlocks);
        } catch (CenterRoutes.ApiFailure rejected) {
            return error(rejected.status, rejected.code, rejected.getMessage());
        } catch (SecurityException denied) {
            return taskId == null ? denied() : missingJob();
        } catch (SQLException | IllegalStateException unavailable) {
            return error(503, "MAINTENANCE_UNAVAILABLE", "数据库关系任务暂不可用，请稍后重试");
        }
    }

    private FullHttpResponse submit(String entryNode, FullHttpRequest request, CenterSessionService.Session session,
                                    JsonNode body, PersonalUnlockService unlocks) {
        fields(body, "targetId", "settingsRevision", "requestKey", "windowId");
        String targetId = text(body, "targetId", "目标标识");
        String requestKey = text(body, "requestKey", "请求标识");
        String windowId = window(text(body, "windowId", "浏览器窗口标识"));
        JsonNode revision = body.path("settingsRevision");
        if (!revision.isIntegralNumber() || !revision.canConvertToLong()) throw invalidRequest();
        MaintenanceTaskRequest operation;
        try {
            operation = new MaintenanceTaskRequest(entryNode, targetId, revision.longValue(), requestKey,
                    MaintenanceTaskRequest.Operation.RELATIONS_OVERVIEW);
        } catch (IllegalArgumentException invalid) {
            throw invalidRequest();
        }
        List<String> tokens = request.headers().getAll("X-Unlock-Token");
        if (tokens.size() != 1) return unlockDenied();
        Optional<PersonalUnlockService.VerifiedGrant> verified = unlocks.verifyGrant(
                session.getAccountId(), session.getToken(), windowId, tokens.get(0),
                ignored -> authorized(session, entryNode));
        if (!verified.isPresent()) return unlockDenied();
        PersonalUnlockService.VerifiedGrant grant = verified.get();

        MaintenanceTaskStore.Admission admission;
        try {
            admission = store.admit(session.getAuthorization(), operation, windowOpen, grant.getSecurityRevision(),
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
        return json(admission.isNewlyQueued() ? 202 : 200,
                Collections.singletonMap("taskId", admission.getTaskId()));
    }

    private boolean authorized(CenterSessionService.Session session, String nodeId) {
        return accounts.canPerformBusiness(session.getAuthorization(), nodeId, FEATURE);
    }

    private static String window(String value) {
        if (value.length() > 256 || !value.equals(value.trim()) || value.chars().anyMatch(Character::isISOControl)) {
            throw failure(400, "INVALID_WINDOW", "浏览器窗口标识必须为 1 至 256 个字符且不含首尾空白或控制字符");
        }
        return value;
    }

    private static CenterRoutes.ApiFailure invalidRequest() {
        return failure(400, "INVALID_MAINTENANCE_REQUEST", "数据库关系任务参数无效");
    }

    private static FullHttpResponse missingJob() {
        return error(404, "TASK_NOT_FOUND", "任务不存在");
    }

    private static FullHttpResponse unlockDenied() {
        return error(403, "UNLOCK_DENIED", "请在当前窗口完成二级密码解锁");
    }

    private static FullHttpResponse denied() {
        return error(403, "ACCESS_DENIED", "数据库关系操作未获授权");
    }
}
