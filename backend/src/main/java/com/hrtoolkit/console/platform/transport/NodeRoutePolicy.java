package com.hrtoolkit.console.platform.transport;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

public final class NodeRoutePolicy {
    public static final String OPERATOR_HEADER = "X-HR-Operator";
    public static final String DELEGATED_SESSION_HEADER = "X-HR-Delegated-Session";
    public static final String WINDOW_HEADER = "X-Browser-Window-Id";
    public static final String UNLOCK_HEADER = "X-Unlock-Token";
    public static final String BACKUP_VERIFY = "/api/database/backup/verify";
    public static final String BACKUP_SCHEDULE = "/api/database/backup/schedule";
    public static final String BACKUP_AUTOMATIC_HISTORY = "/api/database/backup/automatic-records";
    public static final String DATABASE_RELATIONS = "/api/database/relations";
    public static final String SQL_DEBUG = "/api/database/debug";
    public static final String DATABASE_UPGRADE = "/api/database/upgrade";
    public static final String PACKAGES = "/api/packages";
    public static final String PACKAGE_BATCH_HEADER = "X-HR-Package-Batch";
    public static final String INTERFACE_PACKAGE_SETTINGS = PACKAGES + "/interface/settings";
    public static final String INJECTED_WAR = PACKAGES + "/injected/download";
    public static final int UPGRADE_CHUNK_BYTES = 512 * 1024;
    public static final String BACKUP_DOWNLOAD_HEADER = "X-Backup-Download";
    public static final String BACKUP_DOWNLOAD_ID = "[a-f0-9]{32}";
    private static final Set<String> MAINTENANCE_GET = paths("/api/security/unlock", "/api/security/recovery-question",
            "/api/middleware", "/api/database/backup", BACKUP_SCHEDULE, BACKUP_AUTOMATIC_HISTORY, DATABASE_RELATIONS, SQL_DEBUG);
    private static final Set<String> MAINTENANCE_POST = paths("/api/security/unlock", "/api/security/lock", "/api/security/reset",
            "/api/settings/initialization/modules/DATABASE/verify",
            "/api/middleware/tomcat/start", "/api/middleware/tomcat/stop", "/api/middleware/tomcat/restart",
            "/api/middleware/redis/flush", SQL_DEBUG);
    private static final Set<String> GET = paths("/api/bootstrap", "/api/capabilities", "/api/metrics",
            "/api/host/environment", "/api/components", "/api/notifications",
            "/api/settings/configuration",
            "/api/packages/history", "/api/init/host", "/api/init/draft", "/api/records", "/api/records/export",
            "/api/logs/sources", "/api/logs/chunk", "/api/logs/recent", "/api/logs/history/files",
            "/api/logs/history/chunk", "/api/logs/history/find", "/api/logs/history/time", "/api/logs/history/download");
    private static final Set<String> POST = paths("/api/metrics/refresh", "/api/host/environment/refresh",
            "/api/components/refresh", "/api/notifications/read-all", "/api/logs/search",
            "/api/settings/configuration/check",
            "/api/init/bind", "/api/init/application/detect", "/api/init/application/select", "/api/init/select",
            "/api/init/modules/complete", "/api/init/complete");
    public static final String LOG_CLEANUP = "/api/logs/cleanup";
    private static final Pattern LOG_PREVIEW = Pattern.compile(LOG_CLEANUP + "/(?:app|tomcat)/preview");
    private static final Pattern LOG_RULE = Pattern.compile(LOG_CLEANUP + "/(?:app|tomcat)/rule");
    private static final Pattern LOG_RUN = Pattern.compile(LOG_CLEANUP + "/(?:app|tomcat)/run");
    private static final String ID = "[A-Za-z0-9_-]{1,160}";
    public static final String SCHEDULED_BACKUP_ID = "[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private static final Pattern PACKAGE_UPLOAD = Pattern.compile(PACKAGES
            + "/upload/" + SCHEDULED_BACKUP_ID + "/(?:chunk|complete|acknowledge|cancel)");
    private static final Pattern PACKAGE_START = Pattern.compile(PACKAGES + "/(?:FRONTEND|WAR|INTERFACE|INJECT)/start");
    private static final Pattern PACKAGE_ROLLBACK = Pattern.compile(PACKAGES + "/records/" + SCHEDULED_BACKUP_ID + "/(?:rollback|recover)");
    private static final Pattern PACKAGE_VERSION = Pattern.compile(PACKAGES + "/records/" + SCHEDULED_BACKUP_ID + "/file");
    public static boolean isPackageVersion(String path) { return PACKAGE_VERSION.matcher(path).matches(); }
    private static final Pattern PACKAGE_LOG = Pattern.compile(PACKAGES + "/records/" + SCHEDULED_BACKUP_ID + "/log");
    private static final Pattern DATABASE_UPGRADE_UPLOAD = Pattern.compile(DATABASE_UPGRADE
            + "/upload/" + SCHEDULED_BACKUP_ID + "/(?:chunk|complete|cancel)");
    private static final Pattern DATABASE_UPGRADE_LOG = Pattern.compile(DATABASE_UPGRADE
            + "/jobs/" + SCHEDULED_BACKUP_ID + "/(?:log|failures)");
    private static final Pattern BACKUP_DOWNLOAD = Pattern.compile("/api/database/backup/records/" + ID + "/(?:dmp|log)");
    private static final Pattern SCHEDULED_BACKUP_DOWNLOAD = Pattern.compile(BACKUP_AUTOMATIC_HISTORY + "/" + SCHEDULED_BACKUP_ID + "/(?:dmp|log)");
    private static final Pattern BACKUP_RECORD_WRITE = Pattern.compile("/api/database/backup/records/" + ID + "(/restore)?");
    private static final Pattern GET_DETAILS = Pattern.compile("/api/(?:records/" + ID + "(?:/log)?|logs/search/" + ID + ")");
    private static final Pattern POST_ACTION = Pattern.compile("/api/(?:notifications/" + ID + "/(?:read|handle)|logs/search/" + ID + "/stop)");
    private static final Pattern INITIALIZE = Pattern.compile(
            "/api/init/modules/(?:WORKSPACE|DATABASE|REDIS|LOGS|MIDDLEWARE|FRONTEND|WAR|INTERFACE|INJECTION|BACKUP)/(?:verify|skip)"
                    + "|/api/init/modules/(?:FILES|TERMINAL)/skip");

    private NodeRoutePolicy() { }

    public static boolean allows(String method, String path) {
        if ("GET".equals(method) && ("/api/database/identity".equals(path) || "/api/settings/platform".equals(path))) return true;
        if (isMaintenance(method, path)) return true;
        if ("GET".equals(method) && LOG_CLEANUP.equals(path)) return true;
        if ("POST".equals(method) && LOG_PREVIEW.matcher(path).matches()) return true;
        switch (method) {
            case "GET": return path.matches(PACKAGES + "/records/" + SCHEDULED_BACKUP_ID + "/catalina") || GET.contains(path) || GET_DETAILS.matcher(path).matches();
            case "POST": return POST.contains(path) || POST_ACTION.matcher(path).matches() || INITIALIZE.matcher(path).matches();
            case "PUT": return "/api/init/project".equals(path) || "/api/init/paths".equals(path);
            default: return false;
        }
    }

    public static boolean isMaintenance(String method, String path) {
        if ("POST".equals(method) && ("/api/init/modules/BACKUP/verify".equals(path)
                || "/api/init/modules/BACKUP/fingerprint".equals(path) || "/api/settings/initialization/modules/BACKUP/fingerprint".equals(path)
                || "/api/database/backup/fingerprint".equals(path))) return true;
        if ("PUT".equals(method) && ("/api/settings/thresholds".equals(path) || "/api/settings/retention".equals(path))) return true;
        if ("POST".equals(method) && ("/api/settings/configuration/revalidate".equals(path)
                || path.matches("/api/settings/initialization/(?:bind|select|application/select|complete|modules/complete)")
                || (path.startsWith("/api/settings/initialization/modules/") && INITIALIZE.matcher("/api/init" + path.substring("/api/settings/initialization".length())).matches()))) return true;
        if ("PUT".equals(method) && LOG_RULE.matcher(path).matches() || "POST".equals(method) && LOG_RUN.matcher(path).matches()) return true;
        return ("GET".equals(method) && (MAINTENANCE_GET.contains(path) || BACKUP_DOWNLOAD.matcher(path).matches()
                || isScheduledBackupDownload(path)))
                || ("POST".equals(method) && MAINTENANCE_POST.contains(path))
                || isScheduledBackupPresence(method, path)
                || ("PUT".equals(method) && INTERFACE_PACKAGE_SETTINGS.equals(path))
                || isUpgrade(method, path)
                || isBackupMutation(method, path);
    }

    public static boolean isUpgrade(String method, String path) {
        return isDatabaseUpgrade(method, path) || isPackageUpgrade(method, path);
    }

    public static boolean isUpgradeChunk(String method, String path) {
        return isDatabaseUpgradeChunk(method, path)
                || "POST".equals(method) && PACKAGE_UPLOAD.matcher(path).matches() && path.endsWith("/chunk");
    }

    public static boolean isPackageUpgrade(String method, String path) {
        if ("GET".equals(method)) return PACKAGES.equals(path) || isPackageArtifact(path);
        return "POST".equals(method) && ((PACKAGES + "/upload/init").equals(path) || PACKAGE_START.matcher(path).matches()
                || PACKAGE_ROLLBACK.matcher(path).matches() || PACKAGE_UPLOAD.matcher(path).matches());
    }

    public static boolean isPackageArtifact(String path) {
        return isPackageVersion(path) || PACKAGE_LOG.matcher(path).matches() || INJECTED_WAR.equals(path);
    }

    public static boolean isDatabaseUpgrade(String method, String path) {
        switch (method) {
            case "GET": return DATABASE_UPGRADE.equals(path) || isDatabaseUpgradeLog(path);
            case "POST": return (DATABASE_UPGRADE + "/start").equals(path)
                    || (DATABASE_UPGRADE + "/upload/init").equals(path) || DATABASE_UPGRADE_UPLOAD.matcher(path).matches();
            case "DELETE": return (DATABASE_UPGRADE + "/file").equals(path);
            default: return false;
        }
    }

    public static boolean isDatabaseUpgradeChunk(String method, String path) {
        return "POST".equals(method) && path.endsWith("/chunk") && DATABASE_UPGRADE_UPLOAD.matcher(path).matches();
    }

    public static boolean isDatabaseUpgradeLog(String path) {
        return DATABASE_UPGRADE_LOG.matcher(path).matches();
    }

    public static boolean isScheduledBackupPresence(String method, String path) {
        return "HEAD".equals(method) && isScheduledBackupDownload(path);
    }

    public static boolean isBackupDmp(String path) {
        return path.endsWith("/dmp") && (BACKUP_DOWNLOAD.matcher(path).matches() || isScheduledBackupDownload(path));
    }

    public static boolean isScheduledBackupDownload(String path) {
        return SCHEDULED_BACKUP_DOWNLOAD.matcher(path).matches();
    }

    public static boolean isBackupMutation(String method, String path) {
        if ("PUT".equals(method) && BACKUP_SCHEDULE.equals(path)) return true;
        if ("POST".equals(method) && ("/api/database/backup/schema".equals(path)
                || "/api/database/backup/table".equals(path) || BACKUP_VERIFY.equals(path))) {
            return true;
        }
        if (!BACKUP_RECORD_WRITE.matcher(path).matches()) return false;
        return path.endsWith("/restore") ? "POST".equals(method) : "DELETE".equals(method);
    }

    private static Set<String> paths(String... paths) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(paths)));
    }
}
