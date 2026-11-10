package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.hrtoolkit.console.platform.accounts.*;
import com.hrtoolkit.console.platform.registration.*;
import io.netty.handler.codec.http.*;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.regex.*;
import static com.hrtoolkit.console.platform.center.CenterRoutes.*;

/** Small browser adapter; contains neither a collector nor machine credentials. */
final class CenterNodeRoutes {
    private static final Pattern ACTION = Pattern.compile("/api/admin/nodes/([A-Za-z0-9_-]{1,128})/(enrollment|revoke)");
    private final AccountService accounts;
    private final CenterNodeManagement management;
    private final NodeRegistrationService registration;

    CenterNodeRoutes(AccountService accounts, CenterNodeManagement management, NodeRegistrationService registration) {
        this.accounts = accounts; this.management = management; this.registration = registration;
    }

    boolean isMutation(String path) { return path.equals("/api/admin/nodes/invitations") || ACTION.matcher(path).matches(); }

    FullHttpResponse inventory(CenterSessionService.Session session, boolean manager) {
        requireAvailable();
        try {
            if (manager) return json(200, management.listNodes(session.getAccountId()));
            AccountView account = accounts.get(session.getAccountId());
            if (!accounts.isSessionCurrent(session.getAuthorization()) || account.getRole() != AccountRole.OPERATOR
                    || account.getState() != AccountState.ACTIVE || account.isLoginResetRequired() || account.isSecondaryResetRequired())
                throw failure(403, "ACCESS_DENIED", "请使用已完成密码设置的运维账号");
            List<Map<String,Object>> result = new ArrayList<>();
            for (NodeInventoryEntry node : registration.listInventory()) {
                if (!account.getNodeIds().contains(node.getNodeId())) continue;
                Map<String,Object> item = new LinkedHashMap<>();
                item.put("id", node.getNodeId()); item.put("name", node.getName());
                item.put("lifecycle", node.getLifecycle().name());
                item.put("lastSeenAt", node.getLastSeenAt() == null ? null : node.getLastSeenAt().toString());
                item.put("online", node.isOnline(Instant.now())); result.add(item);
            }
            return json(200, result);
        } catch (SQLException unavailable) { throw unavailable(); }
    }

    FullHttpResponse mutate(String path, CenterSessionService.Session session, JsonNode body) {
        requireAvailable();
        String actor = session.getAccountId();
        try {
            if (path.equals("/api/admin/nodes/invitations")) {
                fields(body, "name");
                return json(201, management.createInvitation(actor, text(body, "name", "服务器名称")));
            }
            Matcher action = ACTION.matcher(path);
            if (!action.matches()) return error(404, "NOT_FOUND", "接口不存在");
            String id = action.group(1);
            if (action.group(2).equals("enrollment")) fields(body, "centerUrl", "code");
            else fields(body);
            boolean known = false;
            for (NodeInventoryEntry node : registration.listInventory()) if (node.getNodeId().equals(id)) known = true;
            if (!known) return error(404, "NODE_NOT_FOUND", "服务器登记不存在");
            if (action.group(2).equals("revoke")) {
                management.revoke(actor, id); return empty(204);
            }
            String content = management.enrollmentFile(actor, text(body, "centerUrl", "节点可访问的中控内网 HTTPS 地址"),
                    id, text(body, "code", "配对码"));
            FullHttpResponse response = json(200, new com.fasterxml.jackson.databind.ObjectMapper().readTree(content));
            response.headers().set(HttpHeaderNames.CONTENT_DISPOSITION, "attachment; filename=\"node-enrollment.json\"");
            return response;
        } catch (SQLException unavailable) { throw unavailable(); }
        catch (java.io.IOException invalid) { throw unavailable(); }
        catch (IllegalArgumentException invalid) { throw failure(400, "INVALID_NODE_INPUT", "节点名称、配对码或内网 HTTPS 地址无效"); }
    }

    private void requireAvailable() { if (management == null || registration == null) throw unavailable(); }
    private static ApiFailure unavailable() { return failure(503, "NODE_SERVICE_UNAVAILABLE", "节点管理暂不可用，请稍后重试"); }
}
