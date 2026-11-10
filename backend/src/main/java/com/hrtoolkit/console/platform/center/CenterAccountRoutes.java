package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.hrtoolkit.console.platform.accounts.*;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import io.netty.handler.codec.http.FullHttpResponse;
import java.util.*;
import java.util.regex.*;
import static com.hrtoolkit.console.platform.center.CenterRoutes.*;

/** Account management adapter. Actor identity always comes from the current browser session. */
final class CenterAccountRoutes {
    private static final String ROOT = "/api/admin/accounts";
    private static final Pattern ACTION = Pattern.compile("/api/admin/accounts/([^/]+)/(grants|reset-login-password|reset-secondary-password|disable|enable|delete)");
    private final AccountService accounts;
    private final CenterSessionService sessions;
    private final CenterNodeDirectory nodes;
    private final PersonalUnlockService unlocks;
    private final RuntimeEdition edition;

    CenterAccountRoutes(AccountService accounts, CenterSessionService sessions, CenterNodeDirectory nodes, PersonalUnlockService unlocks, RuntimeEdition edition) {
        this.accounts=accounts; this.sessions=sessions; this.nodes=nodes; this.unlocks=unlocks; this.edition=Objects.requireNonNull(edition,"edition");
    }
    boolean isMutation(String path) { return path.equals(ROOT) || ACTION.matcher(path).matches(); }

    FullHttpResponse read(String path, String actor) {
        if (path.equals("/api/admin/nodes")) return json(200, nodes.listNodes());
        List<Map<String,Object>> result = new ArrayList<>();
        for (AccountView account : accounts.listAccounts(actor)) result.add(visibleAccount(account));
        return json(200, result);
    }

    FullHttpResponse mutate(String path, String actor, JsonNode body) {
        if (path.equals(ROOT)) {
            fields(body, "username", "displayName", "initialPassword", "nodeIds", "features");
            String username = text(body, "username", "用户名");
            if (username.trim().isEmpty()) throw failure(400, "USERNAME_REQUIRED", "用户名不能为空");
            if (body.has("displayName") && !body.get("displayName").isTextual())
                throw failure(400, "INVALID_DISPLAY_NAME", "显示名称必须为文本");
            Set<String> nodeIds = validNodes(body);
            Set<String> features = strings(body, "features", "功能授权");
            edition.requireFeatures(features);
            String password = loginPassword(body, "initialPassword");
            AccountView created = body.has("displayName")
                    ? accounts.createOperator(actor, username, body.get("displayName").textValue(), password, nodeIds, features)
                    : accounts.createOperator(actor, username, password, nodeIds, features);
            return json(201, visibleAccount(created));
        }
        Matcher match = ACTION.matcher(path);
        if (!match.matches()) return error(404, "NOT_FOUND", "接口不存在");
        String id = match.group(1);
        switch (match.group(2)) {
            case "grants":
                fields(body, "nodeIds", "features");
                edition.requireFeatures(strings(body, "features", "功能授权"));
                accounts.replaceGrants(actor, id, validNodes(body), strings(body, "features", "功能授权"));
                break;
            case "reset-login-password":
                fields(body, "initialPassword");
                accounts.resetLoginPassword(actor, id, loginPassword(body, "initialPassword"));
                unlocks.revokeAccount(id);
                sessions.revokeAccount(id);
                break;
            case "reset-secondary-password":
                fields(body);
                accounts.resetSecondaryPassword(actor, id);
                unlocks.revokeAccount(id);
                break;
            case "disable":
                fields(body); accounts.disable(actor, id); unlocks.revokeAccount(id); sessions.revokeAccount(id);
                break;
            case "enable":
                fields(body); accounts.reEnable(actor, id);
                break;
            case "delete":
                fields(body); accounts.delete(actor, id); unlocks.revokeAccount(id); sessions.revokeAccount(id);
                break;
            default: return error(404, "NOT_FOUND", "接口不存在");
        }
        return empty(204);
    }

    private Set<String> validNodes(JsonNode body) {
        Set<String> requested = strings(body, "nodeIds", "服务器授权");
        if (requested.isEmpty()) throw failure(400, "NODE_REQUIRED", "请至少选择一台已登记的服务器");
        Set<String> known = new HashSet<>();
        for (CenterNodeDirectory.Node node : nodes.listNodes()) known.add(node.getId());
        if (!known.containsAll(requested)) throw failure(400, "UNKNOWN_NODE", "所选服务器不存在或已移除，请刷新服务器清单");
        return requested;
    }

    private static Set<String> strings(JsonNode body, String name, String label) {
        JsonNode values = body.get(name);
        if (values == null || !values.isArray()) throw failure(400, "EXPLICIT_GRANTS_REQUIRED", "请明确提交" + label + "列表");
        Set<String> result = new LinkedHashSet<>();
        for (JsonNode value : values) {
            if (!value.isTextual() || value.textValue().trim().isEmpty() || !value.textValue().equals(value.textValue().trim())
                    || !result.add(value.textValue())) throw failure(400, "INVALID_GRANT", label + "必须为不重复的有效标识列表");
        }
        return result;
    }

    static Map<String,Object> publicAccount(AccountView view) {
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("id", view.getId()); result.put("username", view.getUsername());
        result.put("displayName", view.getDisplayName()); result.put("role", view.getRole().name());
        result.put("state", view.getState().name()); result.put("nodeIds", view.getNodeIds());
        result.put("features", view.getFeatures()); result.put("loginResetRequired", view.isLoginResetRequired());
        result.put("secondaryResetRequired", view.isSecondaryResetRequired());
        return result;
    }

    private Map<String,Object> visibleAccount(AccountView view) {
        Map<String,Object> result=publicAccount(view);
        result.put("features",edition.visibleFeatures(view.getFeatures()));
        return result;
    }
}
