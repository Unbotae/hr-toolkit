package com.hrtoolkit.console.features.initialization;

import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.SftpException;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.sql.SQLException;
import java.sql.SQLInvalidAuthorizationSpecException;

import static org.assertj.core.api.Assertions.assertThat;

class InitializationConnectionDiagnosticsTest {
    @Test
    void mysqlDatabaseAccessDenialDoesNotMisidentifyValidCredentials() {
        assertThat(db(new SQLException("Access denied for user 'u'@'host' to database 'hr'", "42000", 1044)))
                .contains("数据库权限不足", "code=1044").doesNotContain("账号认证失败");
    }
    @Test
    void specificAuthenticationFailureWinsOverGenericConnectionWrapper() {
        assertThat(db(new SQLException("unable to connect", "08001",
                new SQLInvalidAuthorizationSpecException("login rejected", "28000", 1045))))
                .contains("数据库账号认证失败").doesNotContain("数据库网络连接失败");
    }
    @Test
    void distinguishesDatabaseAuthenticationNetworkAndPrivilegeAndKeepsSqlEvidence() {
        assertThat(db(new SQLInvalidAuthorizationSpecException("invalid credentials", "28000", 1045)))
                .contains("数据库账号认证失败", "SQLState=28000", "code=1045", "invalid credentials");
        assertThat(db(new SQLException("connection refused", "08001"))).contains("数据库网络连接失败");
        assertThat(db(new SQLException("insufficient privilege", "42501"))).contains("数据库权限不足");
        assertThat(db(new SQLException("用户名或密码错误", null, -1))).contains("数据库账号认证失败");
    }

    @Test
    void followsSqlNextExceptionsAndWrappedNetworkErrorsWithoutPasswordGuessing() {
        SQLException outer = new SQLException("driver failure");
        outer.setNextException(new SQLException("login rejected", "28000"));
        assertThat(db(outer)).contains("数据库账号认证失败", "login rejected");
        assertThat(db(new SQLException("password option was supplied", new ConnectException("refused"))))
                .contains("数据库网络连接失败").doesNotContain("数据库账号认证失败");
        assertThat(db(new SQLException("unsupported password encoding", "HY000")))
                .contains("数据库连接验证失败").doesNotContain("账号认证失败");
    }

    @Test
    void distinguishesSshAuthenticationNetworkAndRemotePathsWithoutCallingThemDatabasePasswords() {
        assertThat(ssh(new JSchException("Auth fail for methods 'publickey,password'")))
                .contains("SSH 账号认证失败").doesNotContain("数据库账号");
        assertThat(ssh(new JSchException("connect failed", new UnknownHostException("db-host"))))
                .contains("SSH 网络连接失败", "db-host");
        assertThat(ssh(new SocketTimeoutException("timeout"))).contains("SSH 网络连接失败");
        assertThat(ssh(new SftpException(2, "No such file"))).contains("SSH 远端路径不存在");
        assertThat(ssh(new SftpException(3, "Permission denied"))).contains("SSH 远端权限不足");
        assertThat(ssh(new JSchException("password option unsupported"))).doesNotContain("SSH 账号认证失败");
    }

    @Test
    void redactsExactSecretsAssignmentsAndUrlCredentialsWithoutLosingDiagnosticDetail() {
        String detail = combined(InitializationConnectionDiagnostics.database(new SQLException(
                "Access denied for user; password='a b;secret'; jdbc:mysql://user:hidden@host/db?password=other&x=1", "28000"),
                "a b;secret"));
        assertThat(detail).contains("数据库账号认证失败", "Access denied", "SQLState=28000", "host/db")
                .doesNotContain("a b;secret", "hidden", "other");
        assertThat(combined(InitializationConnectionDiagnostics.backup(new JSchException("Auth fail: server-secret"), "server-secret")))
                .contains("SSH 账号认证失败").doesNotContain("server-secret");
    }

    @Test
    void preservesStageContextRatherThanOnlyTheRootCause() {
        assertThat(ssh(new IllegalArgumentException("SSH 远端工具路径验证失败 /dm/bin", new SftpException(2, "No such file"))))
                .contains("SSH 远端路径不存在", "/dm/bin", "No such file");
        assertThat(ssh(new IllegalArgumentException("专用 SSH 密钥复验失败", new JSchException("Auth fail"))))
                .contains("专用 SSH 密钥复验失败", "SSH 账号认证失败");
    }

    @Test
    void exposesChinesePrimaryAndSeparateSanitizedTechnicalDetailWithOriginalCause() {
        SQLException cause = new SQLException("invalid credentials password=secret", "28000", 1045);
        InitializationConnectionDiagnostics.Failure failure = InitializationConnectionDiagnostics.database(cause, "secret");
        assertThat(failure.getMessage()).contains("数据库账号认证失败").doesNotContain("SQLState", "invalid credentials", "secret");
        assertThat(failure.getTechnicalDetail()).contains("SQLState=28000", "code=1045", "invalid credentials")
                .doesNotContain("secret");
        assertThat(failure.getCause()).isSameAs(cause);
    }

    private String combined(InitializationConnectionDiagnostics.Failure failure) {
        return failure.getMessage() + " " + failure.getTechnicalDetail();
    }
    private String db(Throwable failure) { return combined(InitializationConnectionDiagnostics.database(failure)); }
    private String ssh(Throwable failure) { return combined(InitializationConnectionDiagnostics.backup(failure)); }
}
