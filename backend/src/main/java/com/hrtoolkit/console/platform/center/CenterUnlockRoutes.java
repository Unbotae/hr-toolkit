package com.hrtoolkit.console.platform.center;

import com.fasterxml.jackson.databind.JsonNode;
import com.hrtoolkit.console.platform.accounts.*;
import com.hrtoolkit.console.platform.security.RuntimeEdition;
import io.netty.handler.codec.http.*;
import java.util.*;
import static com.hrtoolkit.console.platform.center.CenterRoutes.*;

/** Personal proof eligibility only. Uses login features with live account/node policy. */
final class CenterUnlockRoutes {
    private static final Set<String> RISK_FEATURES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "tomcat.control", "redis.flushdb",
            "db.update", "db.debug", "db.relations", "db.backup.mode", "db.backup.schedule",
            "db.backup.table", "db.backup.delete", "db.backup.download", "db.backup.export", "db.restore.table", "package.frontend", "package.war", "package.interface",
            "package.inject")));
    private final AccountService accounts;
    private final PersonalUnlockService unlocks;
    private final CenterNodeDirectory nodes;
    private final RuntimeEdition edition;

    CenterUnlockRoutes(AccountService accounts, PersonalUnlockService unlocks, CenterNodeDirectory nodes, RuntimeEdition edition) {
        this.accounts=accounts; this.unlocks=unlocks; this.nodes=nodes; this.edition=Objects.requireNonNull(edition,"edition");
    }

    FullHttpResponse issue(CenterSessionService.Session session, JsonNode body) {
        fields(body, "windowId", "password");
        String window = window(text(body, "windowId", "浏览器窗口标识"));
        String password = text(body, "password", "二级密码");
        PersonalUnlockService.Grant grant;
        try {
            grant = unlocks.issue(session.getAccountId(), session.getToken(), window, password, ignored -> eligible(session));
        } catch (SecurityException denied) {
            throw failure(403, "UNLOCK_DENIED", "二级密码校验失败，或当前账号没有可解锁的风险功能授权");
        } catch (IllegalStateException unavailable) {
            if ("Unlock capacity reached".equals(unavailable.getMessage()))
                throw failure(429, "UNLOCK_CAPACITY_REACHED", "解锁窗口数量已达上限，请锁定不用的窗口后重试");
            throw unavailable;
        }
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("unlocked", true);
        result.put("unlockToken", grant.getSecret());
        return json(200, result);
    }

    FullHttpResponse status(FullHttpRequest request, CenterSessionService.Session session) {
        Map<String,List<String>> query = new QueryStringDecoder(request.uri()).parameters();
        List<String> windows = query.get("windowId");
        if (query.size() != 1 || windows == null || windows.size() != 1)
            throw failure(400, "INVALID_WINDOW", "请提交唯一的浏览器窗口标识");
        boolean unlocked = unlocks.verify(session.getAccountId(), session.getToken(), window(windows.get(0)),
                request.headers().get("X-Unlock-Token"), ignored -> eligible(session));
        return json(200, Collections.singletonMap("unlocked", unlocked));
    }

    FullHttpResponse lock(CenterSessionService.Session session, JsonNode body) {
        fields(body, "windowId");
        unlocks.revokeWindow(session.getAccountId(), session.getToken(), window(text(body, "windowId", "浏览器窗口标识")));
        return empty(204);
    }

    private boolean eligible(CenterSessionService.Session session) {
        AccountView account = accounts.get(session.getAccountId());
        if (account.getRole() != AccountRole.OPERATOR) return false;
        Set<String> knownNodes = new HashSet<>();
        for (CenterNodeDirectory.Node node : nodes.listNodes()) knownNodes.add(node.getId());
        for (String node : account.getNodeIds()) {
            if (!knownNodes.contains(node)) continue;
            for (String feature : session.getAuthorization().getFeatures()) {
                if (edition.allows(feature) && RISK_FEATURES.contains(feature) && accounts.canPerformBusiness(session.getAuthorization(), node, feature)) return true;
            }
        }
        return false;
    }

    private static String window(String value) {
        if (value == null || value.isEmpty() || value.length() > 256 || !value.equals(value.trim()))
            throw failure(400, "INVALID_WINDOW", "浏览器窗口标识必须为 1 至 256 个字符且不能包含首尾空白");
        for (int i = 0; i < value.length(); i++) if (Character.isISOControl(value.charAt(i)))
            throw failure(400, "INVALID_WINDOW", "浏览器窗口标识不能包含控制字符");
        return value;
    }
}
