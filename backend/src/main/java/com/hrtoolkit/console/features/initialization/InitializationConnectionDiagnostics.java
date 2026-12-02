package com.hrtoolkit.console.features.initialization;

import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.SftpException;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.sql.SQLException;
import java.sql.SQLInvalidAuthorizationSpecException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class InitializationConnectionDiagnostics {
    private InitializationConnectionDiagnostics() { }

    public static Failure database(Throwable failure, String... secrets) {
        List<Throwable> chain = chain(failure);
        String summary = "数据库连接验证失败，请核对连接配置及技术详情";
        boolean connectionState = false;
        for (Throwable cause : chain) {
            if (!(cause instanceof SQLException)) continue;
            SQLException sql = (SQLException) cause;
            String state = sql.getSQLState() == null ? "" : sql.getSQLState();
            if (cause instanceof SQLInvalidAuthorizationSpecException || state.startsWith("28")) {
                summary = "数据库账号认证失败，请核对数据库用户名和密码"; break;
            }
            if ("42501".equals(state) || sql.getErrorCode() == 1044) {
                summary = "数据库权限不足，请核对连接及验证查询权限"; break;
            }
            if (state.startsWith("08")) {
                connectionState = true;
            }
        }
        if (summary.startsWith("数据库连接验证失败")) {
            for (Throwable cause : chain) {
                String text = text(cause).toLowerCase(Locale.ROOT);
                if (network(cause, text)) {
                    summary = "数据库网络连接失败，请核对地址、端口及服务连通性"; break;
                }
                if (text.contains("access denied for user") || text.contains("invalid username/password")
                        || text.contains("invalid username or password") || text.contains("用户名或密码错误")
                        || text.contains("用户名/密码错误")) {
                    summary = "数据库账号认证失败，请核对数据库用户名和密码"; break;
                }
                if (cause instanceof AccessDeniedException) {
                    summary = "数据库驱动文件访问权限不足，请检查工作目录权限"; break;
                }
                if (text.contains("insufficient privilege") || text.contains("permission denied") || text.contains("权限不足")) {
                    summary = "数据库权限不足，请核对连接及验证查询权限"; break;
                }
            }
        }
        if (connectionState && summary.startsWith("数据库连接验证失败"))
            summary = "数据库网络连接失败，请核对地址、端口及服务连通性";
        return render(summary, chain, secrets, failure);
    }

    public static Failure backup(Throwable failure, String... secrets) {
        List<Throwable> chain = chain(failure);
        String summary = "数据库备份环境验证失败，请核对技术详情";
        for (Throwable cause : chain) {
            String text = text(cause).toLowerCase(Locale.ROOT);
            if (cause instanceof Failure) {
                summary = cause.getMessage(); break;
            }
            if (cause instanceof SftpException) {
                int id = ((SftpException) cause).id;
                if (id == 2) { summary = "SSH 远端路径不存在，请核对 DM 安装目录和备份目录"; break; }
                if (id == 3) { summary = "SSH 远端权限不足，请核对系统账号的目录访问权限"; break; }
            }
            if (cause instanceof JSchException && (text.contains("reject hostkey") || text.contains("hostkey has been changed"))) {
                summary = "SSH 主机指纹不匹配，请核对数据库服务器的主机身份"; break;
            }
            if (cause instanceof JSchException && (text.contains("auth fail") || text.contains("auth cancel")
                    || text.contains("authentication failed") || text.contains("userauth fail"))) {
                summary = "SSH 账号认证失败，请核对服务器系统账号及密码或专用密钥（不是数据库密码）"; break;
            }
            if (network(cause, text)) {
                summary = "SSH 网络连接失败，请核对服务器地址、SSH 端口及服务连通性"; break;
            }
            if (cause instanceof AccessDeniedException) {
                summary = "应用服务器备份目录或密钥文件权限不足"; break;
            }
        }
        return render(summary, chain, secrets, failure);
    }

    /** Exit codes are emitted only by the toolkit's SSH verification command. */
    public static Failure remoteBackupCheck(int exitCode, String output) {
        String summary;
        switch (exitCode) {
            case 20: summary = "SSH 远端工具路径不存在或不可访问，请核对 DM 安装目录"; break;
            case 21: summary = "SSH 远端权限不足，请核对工具执行和备份目录权限"; break;
            case 22: summary = "DM 备份工具启动失败，请核对运行库和执行环境"; break;
            case 23: summary = "SSH 远端备份目录创建失败，请核对路径和目录权限"; break;
            default: summary = "SSH 远端工具或目录验证失败，请核对技术详情";
        }
        IOException failure = new IOException("exitCode=" + exitCode + "; " + output);
        return render(summary, chain(failure), new String[0], failure);
    }

    private static boolean network(Throwable failure, String text) {
        return failure instanceof ConnectException || failure instanceof SocketTimeoutException
                || failure instanceof UnknownHostException || failure instanceof NoRouteToHostException
                || text.contains("connection refused") || text.contains("connect timed out")
                || text.contains("connection timed out") || text.contains("unknown host") || text.contains("no route to host");
    }

    private static List<Throwable> chain(Throwable failure) {
        List<Throwable> result = new ArrayList<Throwable>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        if (failure != null) result.add(failure);
        for (int i = 0; i < result.size() && i < 32; i++) {
            Throwable current = result.get(i);
            seen.add(current);
            Throwable next = current.getCause();
            if (next != null && seen.add(next)) result.add(next);
            if (current instanceof SQLException) {
                next = ((SQLException) current).getNextException();
                if (next != null && seen.add(next)) result.add(next);
            }
        }
        return result;
    }

    private static Failure render(String summary, List<Throwable> chain, String[] secrets, Throwable failure) {
        StringBuilder detail = new StringBuilder();
        for (Throwable cause : chain) {
            if (detail.length() > 0) detail.append(" -> ");
            detail.append(cause.getClass().getSimpleName()).append(": ").append(text(cause));
            if (cause instanceof Failure) detail.append(" [").append(((Failure) cause).getTechnicalDetail()).append(']');
            if (cause instanceof SQLException) {
                SQLException sql = (SQLException) cause;
                detail.append(" [SQLState=").append(sql.getSQLState()).append(", code=").append(sql.getErrorCode()).append(']');
            }
        }
        String safe = detail.toString();
        for (String secret : secrets) {
            if (secret != null && !secret.isEmpty()) safe = safe.replace(secret, "***");
        }
        safe = safe.replaceAll("(?i)((?:password|passwd|pwd)\\s*[=:]\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\s;&,]+)", "$1***");
        safe = safe.replaceAll("(://[^\\s/:@]+:)[^\\s@]+@", "$1***@");
        safe = safe.replaceAll("[\\r\\n\\p{Cntrl}]", " ");
        return new Failure(summary, safe, failure);
    }

    private static String text(Throwable failure) { return failure.getMessage() == null ? "" : failure.getMessage(); }

    public static final class Failure extends IllegalArgumentException {
        private final String technicalDetail;
        private Failure(String message, String technicalDetail, Throwable cause) {
            super(message, cause);
            this.technicalDetail = technicalDetail;
        }
        public String getTechnicalDetail() { return technicalDetail; }
    }
}
