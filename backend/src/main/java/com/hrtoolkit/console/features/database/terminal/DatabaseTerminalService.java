package com.hrtoolkit.console.features.database.terminal;

import com.hrtoolkit.console.platform.jdbc.JdbcTextReader;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hrtoolkit.console.features.records.ExecutionRecordInput;
import com.hrtoolkit.console.features.records.ExecutionRecordService;
import com.hrtoolkit.console.features.records.ExecutionStep;
import com.hrtoolkit.console.platform.config.ToolkitConfig;

import java.io.IOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Supplier;

public final class DatabaseTerminalService implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_SQL_CHARS = 2 * 1024 * 1024;
    private final ToolkitConfig config;
    private final DatabaseTerminalRuntime runtime;
    private final ExecutionRecordService records;
    private final Supplier<Instant> clock;
    private final DatabaseExcelExporter excel;
    private final Path markerDirectory;
    private final ConcurrentMap<String, Workspace> workspaces = new ConcurrentHashMap<String, Workspace>();

    public DatabaseTerminalService(ToolkitConfig config, DatabaseTerminalRuntime runtime,
                                   ExecutionRecordService records, Supplier<Instant> clock) {
        this(config, runtime, records, clock, new DatabaseExcelExporter(
                Paths.get(System.getProperty("java.io.tmpdir"), "hr-toolkit-database-exports")),
                Paths.get(System.getProperty("java.io.tmpdir"), "hr-toolkit-database-terminal-state"));
    }

    public DatabaseTerminalService(ToolkitConfig config, DatabaseTerminalRuntime runtime,
                                   ExecutionRecordService records, Supplier<Instant> clock, Path workDirectory) {
        this(config, runtime, records, clock, new DatabaseExcelExporter(workDirectory.resolve("exports")), workDirectory);
    }

    public DatabaseTerminalService(ToolkitConfig config, DatabaseTerminalRuntime runtime,
                                   ExecutionRecordService records, Supplier<Instant> clock,
                                   DatabaseExcelExporter excel) {
        this(config, runtime, records, clock, excel,
                Paths.get(System.getProperty("java.io.tmpdir"), "hr-toolkit-database-terminal-state"));
    }

    public DatabaseTerminalService(ToolkitConfig config, DatabaseTerminalRuntime runtime,
                                   ExecutionRecordService records, Supplier<Instant> clock,
                                   DatabaseExcelExporter excel, Path workDirectory) {
        this.config = config; this.runtime = runtime; this.records = records; this.clock = clock; this.excel = excel;
        this.markerDirectory = workDirectory.resolve("active-sql");
        try { Files.createDirectories(markerDirectory); }
        catch (IOException exception) { throw new IllegalStateException("数据库终端状态目录创建失败", exception); }
        recoverInterruptedSql();
    }

    public DatabaseTerminalView status(String sessionId, String windowId) {
        Workspace workspace = workspaces.get(key(sessionId, windowId));
        return view(workspace);
    }

    public DatabaseTerminalView connectDefault(String sessionId, String windowId) {
        ToolkitConfig.Database database = config.getInitialization().getDatabase();
        if (!config.getInitialization().isDatabaseVerified()) throw new IllegalArgumentException("当前应用数据库连接尚未验证");
        return connect(sessionId, windowId, database.getUsername(), database.getPassword(), true);
    }

    public DatabaseTerminalView connectTemporary(String sessionId, String windowId, String username, String password) {
        if (blank(username) || blank(password)) throw new IllegalArgumentException("数据库账号和密码不能为空");
        return connect(sessionId, windowId, username.trim(), password, false);
    }

    private DatabaseTerminalView connect(String sessionId, String windowId, String username, String password, boolean configured) {
        String key = key(sessionId, windowId); Workspace previous = workspaces.remove(key); closeQuietly(previous);
        try {
            ToolkitConfig.Database database = config.getInitialization().getDatabase();
            Connection connection = runtime.connect(database, username, password);
            connection.setAutoCommit(true);
            String schema = type().toLowerCase().contains("mysql") ? text(database.getDatabase()) : username;
            Workspace workspace = new Workspace(connection, username, schema, configured, clock.get());
            workspaces.put(key, workspace); return view(workspace);
        } catch (Exception exception) { throw new IllegalArgumentException("数据库连接失败：" + message(exception), exception); }
    }

    public DatabaseTerminalView disconnect(String sessionId, String windowId) {
        Workspace workspace = workspaces.remove(key(sessionId, windowId)); closeQuietly(workspace); return view(null);
    }

    public DatabaseObjectTreeView objects(String sessionId, String windowId, String rawQuery) {
        Workspace workspace = require(sessionId, windowId); String query = text(rawQuery).trim().toLowerCase();
        String type = type().toLowerCase(); String schema = workspace.schema;
        List<DatabaseObjectTreeView.Group> groups = new ArrayList<DatabaseObjectTreeView.Group>();
        try {
            DatabaseMetaData metadata = workspace.connection.getMetaData();
            String catalog = type.contains("mysql") ? config.getInitialization().getDatabase().getDatabase() : null;
            String schemaPattern = type.contains("mysql") ? null : schema.toUpperCase();
            groups.add(group(metadata.getTables(catalog, schemaPattern, "%", new String[] { "TABLE" }), "TABLE", "表", schema, query));
            groups.add(group(metadata.getTables(catalog, schemaPattern, "%", new String[] { "VIEW" }), "VIEW", "视图", schema, query));
            groups.add(routineGroup(metadata, catalog, schemaPattern, "FUNCTION", "函数", schema, query));
            groups.add(routineGroup(metadata, catalog, schemaPattern, "PROCEDURE", "存储过程", schema, query));
            groups.add(triggerGroup(workspace.connection, type, schema, query));
        } catch (SQLException exception) { throw new IllegalArgumentException("数据库对象读取失败：" + message(exception), exception); }
        return new DatabaseObjectTreeView(schema, groups, clock.get().toString());
    }

    public String definition(String sessionId, String windowId, String kind, String name) {
        Workspace workspace = require(sessionId, windowId); String objectKind = text(kind).trim().toUpperCase();
        String objectName = text(name).trim(); if (objectName.isEmpty()) throw new IllegalArgumentException("数据库对象名称不能为空");
        try {
            if (type().toLowerCase().contains("mysql")) return mysqlDefinition(workspace, objectKind, objectName);
            return dmDefinition(workspace, objectKind, objectName);
        } catch (SQLException exception) { throw new IllegalArgumentException("对象定义读取失败：" + message(exception), exception); }
    }

    public DatabaseTerminalView setAutoCommit(String sessionId, String windowId, boolean autoCommit) {
        Workspace workspace = require(sessionId, windowId);
        synchronized (workspace) {
            if (workspace.transactionDirty && autoCommit) throw new IllegalArgumentException("存在未提交事务，请先提交或回滚");
            try { workspace.connection.setAutoCommit(autoCommit); workspace.autoCommit = autoCommit; }
            catch (SQLException exception) { throw new IllegalArgumentException("事务模式切换失败：" + message(exception), exception); }
        }
        return view(workspace);
    }

    public DatabaseTerminalView commit(String sessionId, String windowId) {
        Workspace workspace = require(sessionId, windowId);
        synchronized (workspace) {
            if (workspace.autoCommit) throw new IllegalArgumentException("当前为自动提交模式");
            try { workspace.connection.commit(); workspace.transactionDirty = false; }
            catch (SQLException exception) { throw new IllegalArgumentException("事务提交失败：" + message(exception), exception); }
        }
        return view(workspace);
    }

    public DatabaseTerminalView rollback(String sessionId, String windowId) {
        Workspace workspace = require(sessionId, windowId);
        synchronized (workspace) {
            if (workspace.autoCommit) throw new IllegalArgumentException("当前为自动提交模式");
            try { workspace.connection.rollback(); workspace.transactionDirty = false; }
            catch (SQLException exception) { throw new IllegalArgumentException("事务回滚失败：" + message(exception), exception); }
        }
        return view(workspace);
    }

    public DatabaseTerminalView cancel(String sessionId, String windowId) {
        Workspace workspace = require(sessionId, windowId); Statement statement = workspace.runningStatement;
        if (statement == null) throw new IllegalArgumentException("当前没有正在执行的 SQL");
        workspace.cancelRequested = true;
        try { statement.cancel(); return view(workspace); }
        catch (SQLException exception) {
            workspace.cancelRequested = false;
            throw new IllegalArgumentException("数据库未能取消当前语句：" + message(exception), exception);
        }
    }

    public DatabaseTerminalView execute(String sessionId, String windowId, String sql, int pageSize, String executor) {
        Workspace workspace = require(sessionId, windowId); String source = sql == null ? "" : sql.trim();
        if (source.isEmpty()) throw new IllegalArgumentException("请输入需要执行的 SQL");
        if (source.length() > MAX_SQL_CHARS) throw new IllegalArgumentException("单次 SQL 内容不能超过 2 MB");
        if (pageSize != 50 && pageSize != 100 && pageSize != 200) throw new IllegalArgumentException("每页条数无效");
        List<String> statements = SqlScriptSplitter.split(source);
        if (statements.isEmpty()) throw new IllegalArgumentException("未识别到可执行 SQL");
        Instant startedAt = clock.get(); DatabaseTerminalView.QueryResult result = null;
        synchronized (workspace.executionLock) {
            if (workspace.executing) throw new IllegalArgumentException("当前连接正在执行 SQL");
            closeCursor(workspace);
            workspace.executing = true; workspace.cancelRequested = false;
        }
        Path marker;
        try { marker = writeActiveMarker(workspace, source, executor, startedAt); }
        catch (IOException exception) {
            workspace.executing = false;
            throw new IllegalStateException("SQL 执行状态保存失败", exception);
        }
        try {
            try {
                for (int index = 0; index < statements.size(); index++)
                    result = executeOne(workspace, statements.get(index), index + 1, statements.size(), pageSize,
                            startedAt, index == statements.size() - 1);
            } catch (SQLException | RuntimeException exception) {
                Instant finished = clock.get();
                SQLException sqlException = exception instanceof SQLException ? (SQLException) exception : null;
                result = new DatabaseTerminalView.QueryResult(UUID.randomUUID().toString(), "FAILED",
                        message(exception), currentSql(workspace, source), workspace.statementIndex, statements.size(),
                        sqlException == null ? null : sqlException.getSQLState(), sqlException == null ? 0 : sqlException.getErrorCode(),
                        -1, 1, pageSize, false, workspace.cancelRequested,
                        Duration.between(startedAt, finished).toMillis(), startedAt.toString(), finished.toString(),
                        Collections.<DatabaseTerminalView.Column>emptyList(), Collections.<List<Object>>emptyList());
            }
            // Audit persistence failure retains the active marker instead of inventing a SQL failure.
            workspace.result = result; record(workspace, result, source, executor, startedAt); clearMarker(marker);
        } finally {
            workspace.runningStatement = null; workspace.executing = false; workspace.currentSql = "";
        }
        return view(workspace);
    }

    public DatabaseTerminalView page(String sessionId, String windowId, String resultId, int page, Integer pageSize) {
        Workspace workspace = require(sessionId, windowId);
        synchronized (workspace.executionLock) {
            if (workspace.executing) throw new IllegalArgumentException("当前连接正在执行 SQL");
            if (page < 1) throw new IllegalArgumentException("结果页码无效");
            QueryCursor cursor = workspace.cursor;
            if (cursor == null || !cursor.id.equals(resultId)) throw new IllegalArgumentException("查询结果已失效，请重新执行 SQL");
            int size = pageSize == null ? workspace.result.getPageSize() : pageSize;
            if (size != 50 && size != 100 && size != 200) throw new IllegalArgumentException("每页条数无效");
            try {
                PageData data = cursor.page(page, size);
                if (data == null) throw new IllegalArgumentException("结果页码超出范围");
                DatabaseTerminalView.QueryResult base = workspace.result;
                workspace.result = new DatabaseTerminalView.QueryResult(base.getId(), base.getStatus(), base.getMessage(),
                        base.getSql(), base.getStatementIndex(), base.getStatementCount(), base.getErrorState(),
                        base.getErrorCode(), base.getUpdateCount(), page, size, data.hasMore,
                        base.isCanceled(), base.getDurationMillis(), base.getStartedAt(), base.getFinishedAt(),
                        base.getColumns(), data.rows);
                return view(workspace);
            } catch (SQLException exception) {
                closeCursor(workspace);
                throw new IllegalArgumentException("结果分页失败：" + message(exception), exception);
            }
        }
    }

    public DatabaseTerminalView page(String sessionId, String windowId, String resultId, int page) {
        return page(sessionId, windowId, resultId, page, null);
    }

    public Path export(String sessionId, String windowId, String sql, String name) {
        Workspace workspace = require(sessionId, windowId); String source = text(sql).trim();
        List<String> statements = SqlScriptSplitter.split(source);
        if (statements.size() != 1) throw new IllegalArgumentException("完整结果导出仅支持一条查询语句");
        synchronized (workspace.executionLock) {
            if (workspace.executing) throw new IllegalArgumentException("当前连接正在执行 SQL");
            try { return excel.export(workspace.connection, statements.get(0), name); }
            catch (Exception exception) { throw new IllegalArgumentException("Excel 导出失败：" + message(exception), exception); }
        }
    }

    private DatabaseTerminalView.QueryResult executeOne(Workspace workspace, String sql, int index, int count,
                                                         int pageSize, Instant startedAt, boolean keepCursor) throws SQLException {
        workspace.statementIndex = index; workspace.currentSql = sql;
        Statement statement = workspace.connection.createStatement(); workspace.runningStatement = statement;
        try {
            statement.setFetchSize(pageSize);
            boolean query = statement.execute(sql); String warnings = statementWarnings(statement); Instant finished = clock.get();
            List<DatabaseTerminalView.Column> columns = new ArrayList<DatabaseTerminalView.Column>();
            List<List<Object>> rows = new ArrayList<List<Object>>(); boolean hasMore = false; int updateCount = -1;
            String resultId = UUID.randomUUID().toString();
            if (query) {
                ResultSet resultSet = statement.getResultSet(); ResultSetMetaData metadata = resultSet.getMetaData();
                for (int column = 1; column <= metadata.getColumnCount(); column++)
                    columns.add(new DatabaseTerminalView.Column(column, metadata.getColumnLabel(column), metadata.getColumnTypeName(column)));
                QueryCursor cursor = new QueryCursor(resultId, statement, resultSet, metadata.getColumnCount());
                PageData first = cursor.page(1, pageSize); rows = first.rows; hasMore = first.hasMore;
                if (keepCursor) workspace.cursor = cursor; else cursor.close();
            } else {
                updateCount = statement.getUpdateCount();
                if (!workspace.autoCommit && updateCount >= 0) workspace.transactionDirty = true;
                statement.close();
            }
            return new DatabaseTerminalView.QueryResult(resultId, "SUCCEEDED",
                    (query ? "查询完成" : "执行完成，影响 " + Math.max(updateCount, 0) + " 行")
                            + (warnings.isEmpty() ? "" : "\n" + warnings), sql, index, count,
                    null, 0, updateCount, 1, pageSize, hasMore, false,
                    Duration.between(startedAt, finished).toMillis(), startedAt.toString(), finished.toString(), columns, rows);
        } catch (SQLException | RuntimeException exception) {
            try { statement.close(); } catch (SQLException | RuntimeException closeFailure) { exception.addSuppressed(closeFailure); }
            throw exception;
        }
    }

    private String statementWarnings(Statement statement) throws SQLException {
        StringBuilder messages = new StringBuilder();
        java.sql.SQLWarning warning = statement.getWarnings();
        for (int count = 0; warning != null && count < 64; count++, warning = warning.getNextWarning()) {
            if (type().toLowerCase(java.util.Locale.ROOT).contains("dm") && warning.getErrorCode() == 125)
                throw new SQLException(warning.getMessage(), warning.getSQLState(), warning.getErrorCode());
            if (messages.length() > 0) messages.append('\n');
            messages.append(warning.getMessage());
        }
        return messages.toString();
    }

    private void record(Workspace workspace, DatabaseTerminalView.QueryResult result, String source, String executor, Instant startedAt) {
        Map<String, String> parameters = new LinkedHashMap<String, String>(); parameters.put("sql", source);
        parameters.put("autoCommit", String.valueOf(workspace.autoCommit));
        parameters.put("previewRows", String.valueOf(result.getRows().size()));
        parameters.put("updateCount", String.valueOf(result.getUpdateCount()));
        parameters.put("statementCount", String.valueOf(result.getStatementCount()));
        parameters.put("errorCode", String.valueOf(result.getErrorCode()));
        Map<String, String> target = new LinkedHashMap<String, String>(); target.put("mode", workspace.schema);
        ToolkitConfig.Database database = config.getInitialization().getDatabase(); target.put("host", text(database.getHost()));
        target.put("port", String.valueOf(database.getPort())); target.put("database", text(database.getDatabase()));
        records.record(new ExecutionRecordInput("DATABASE", "数据库终端", "执行 SQL", workspace.username,
                executor, result.getStatus(), result.getMessage(), "FAILED".equals(result.getStatus()) ? "SQL" : null,
                parameters, target, Collections.emptyList(), result.getMessage(), Collections.emptyList(),
                Collections.emptyList(), startedAt, Instant.parse(result.getFinishedAt())));
    }

    private Path writeActiveMarker(Workspace workspace, String source, String executor, Instant startedAt) throws IOException {
        String id = UUID.randomUUID().toString();
        Map<String, String> marker = new LinkedHashMap<String, String>();
        marker.put("id", id); marker.put("startedAt", startedAt.toString()); marker.put("executor", text(executor));
        marker.put("username", workspace.username); marker.put("schema", workspace.schema);
        marker.put("autoCommit", String.valueOf(workspace.autoCommit)); marker.put("sql", source);
        Path target = markerDirectory.resolve(id + ".json"); Path temporary = markerDirectory.resolve(id + ".json.tmp");
        JSON.writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), marker);
        try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (IOException exception) { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING); }
        return target;
    }

    private void recoverInterruptedSql() {
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(markerDirectory, "*.json")) {
            for (Path markerFile : stream) recoverInterruptedSql(markerFile);
        } catch (IOException exception) { throw new IllegalStateException("数据库终端中断任务读取失败", exception); }
    }

    private void recoverInterruptedSql(Path markerFile) {
        try {
            Map<String, String> marker = JSON.readValue(markerFile.toFile(), new TypeReference<Map<String, String>>() { });
            Instant started = parseInstant(marker.get("startedAt"), clock.get()); Instant finished = clock.get();
            String summary = "工作台进程退出，SQL 未正常返回；数据库实际执行结果未知，请在继续操作前人工核对";
            Map<String, String> parameters = new LinkedHashMap<String, String>();
            parameters.put("sql", text(marker.get("sql"))); parameters.put("autoCommit", text(marker.get("autoCommit")));
            Map<String, String> target = new LinkedHashMap<String, String>(); ToolkitConfig.Database database = config.getInitialization().getDatabase();
            target.put("mode", text(marker.get("schema"))); target.put("host", text(database.getHost()));
            target.put("port", String.valueOf(database.getPort())); target.put("database", text(database.getDatabase()));
            records.record(new ExecutionRecordInput("DATABASE", "数据库终端", "执行 SQL", text(marker.get("username")),
                    text(marker.get("executor")), "INTERRUPTED", summary, "INTERRUPTED", parameters, target,
                    Collections.singletonList(new ExecutionStep("进程恢复检查", "INTERRUPTED", finished.toString(), summary)),
                    summary, Collections.<String>emptyList(), Collections.emptyList(), started, finished));
            Files.deleteIfExists(markerFile);
        } catch (Exception exception) { throw new IllegalStateException("数据库终端中断任务恢复失败", exception); }
    }

    private static Instant parseInstant(String value, Instant fallback) {
        try { return Instant.parse(value); } catch (Exception ignored) { return fallback; }
    }

    private static void clearMarker(Path marker) {
        try { Files.deleteIfExists(marker); }
        catch (IOException exception) { throw new IllegalStateException("SQL 执行状态清理失败", exception); }
    }

    private DatabaseObjectTreeView.Group group(ResultSet resultSet, String kind, String label, String schema, String query) throws SQLException {
        List<DatabaseObjectTreeView.Item> items = new ArrayList<DatabaseObjectTreeView.Item>();
        try { while (resultSet.next()) addObject(items, kind, resultSet.getString("TABLE_NAME"), schema, query); }
        finally { resultSet.close(); }
        return new DatabaseObjectTreeView.Group(kind, label, items, null);
    }
    private DatabaseObjectTreeView.Group routineGroup(DatabaseMetaData metadata, String catalog, String schemaPattern,
                                                       String kind, String label, String schema, String query) {
        List<DatabaseObjectTreeView.Item> items = new ArrayList<DatabaseObjectTreeView.Item>(); String error = null;
        try {
            ResultSet resultSet = "FUNCTION".equals(kind) ? metadata.getFunctions(catalog, schemaPattern, "%")
                    : metadata.getProcedures(catalog, schemaPattern, "%");
            try { while (resultSet.next()) addObject(items, kind,
                    resultSet.getString("FUNCTION".equals(kind) ? "FUNCTION_NAME" : "PROCEDURE_NAME"), schema, query); }
            finally { resultSet.close(); }
        } catch (SQLException exception) { error = message(exception); }
        return new DatabaseObjectTreeView.Group(kind, label, items, error);
    }
    private DatabaseObjectTreeView.Group triggerGroup(Connection connection, String type, String schema, String query) {
        List<DatabaseObjectTreeView.Item> items = new ArrayList<DatabaseObjectTreeView.Item>(); String error = null;
        String sql = type.contains("mysql") ? "SELECT TRIGGER_NAME FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA=? ORDER BY TRIGGER_NAME"
                : "SELECT TRIGGER_NAME FROM ALL_TRIGGERS WHERE OWNER=? ORDER BY TRIGGER_NAME";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema); try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) addObject(items, "TRIGGER", resultSet.getString(1), schema, query);
            }
        } catch (SQLException exception) { error = message(exception); }
        return new DatabaseObjectTreeView.Group("TRIGGER", "触发器", items, error);
    }
    private void addObject(List<DatabaseObjectTreeView.Item> items, String kind, String name, String schema, String query) {
        if (name == null || (!query.isEmpty() && !name.toLowerCase().contains(query))) return;
        String preview = ("TABLE".equals(kind) || "VIEW".equals(kind)) ? DatabaseObjectSql.preview(type(), schema, name, 50) : null;
        String export = ("TABLE".equals(kind) || "VIEW".equals(kind)) ? DatabaseObjectSql.export(type(), schema, name) : null;
        items.add(new DatabaseObjectTreeView.Item(kind, name, preview, export));
    }
    private String mysqlDefinition(Workspace workspace, String kind, String name) throws SQLException {
        String sqlKind = "PROCEDURE".equals(kind) ? "PROCEDURE" : "FUNCTION".equals(kind) ? "FUNCTION"
                : "TRIGGER".equals(kind) ? "TRIGGER" : "VIEW".equals(kind) ? "VIEW" : "TABLE";
        String sql = "SHOW CREATE " + sqlKind + ' ' + DatabaseObjectSql.qualified("mysql", workspace.schema, name);
        try (Statement statement = workspace.connection.createStatement(); ResultSet resultSet = statement.executeQuery(sql)) {
            if (!resultSet.next()) throw new SQLException("数据库未返回对象定义");
            ResultSetMetaData metadata = resultSet.getMetaData();
            String sourceLabel = "TRIGGER".equals(sqlKind) ? "SQL Original Statement" : "Create " + sqlKind;
            for (int column = 1; column <= metadata.getColumnCount(); column++) {
                if (sourceLabel.equalsIgnoreCase(metadata.getColumnLabel(column))) {
                    String source = resultSet.getString(column);
                    if (source != null && !source.trim().isEmpty()) return source;
                    throw new SQLException("当前账号没有读取该对象定义的权限");
                }
            }
            throw new SQLException("数据库未返回可识别的对象定义列：" + sourceLabel);
        }
    }
    private String dmDefinition(Workspace workspace, String kind, String name) throws SQLException {
        if ("VIEW".equals(kind)) {
            try (PreparedStatement statement = workspace.connection.prepareStatement("SELECT TEXT FROM ALL_VIEWS WHERE OWNER=? AND VIEW_NAME=?")) {
                statement.setString(1, workspace.schema.toUpperCase()); statement.setString(2, name.toUpperCase());
                try (ResultSet resultSet = statement.executeQuery()) { if (resultSet.next()) return "CREATE OR REPLACE VIEW "
                        + DatabaseObjectSql.qualified("dm", workspace.schema, name) + " AS\n" + resultSet.getString(1); }
            }
        }
        String sourceType = "TRIGGER".equals(kind) ? "TRIG" : "PROC";
        String compatibleType = "PROCEDURE".equals(kind) ? "PROCEDURE" : "FUNCTION".equals(kind) ? "FUNCTION" : "TRIGGER";
        try (PreparedStatement statement = workspace.connection.prepareStatement(
                "SELECT TEXT FROM ALL_SOURCE WHERE OWNER=? AND NAME=? AND TYPE IN (?,?) ORDER BY LINE")) {
            statement.setString(1, workspace.schema.toUpperCase()); statement.setString(2, name.toUpperCase());
            statement.setString(3, sourceType); statement.setString(4, compatibleType);
            StringBuilder source = new StringBuilder(); try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) source.append(resultSet.getString(1));
            }
            if (source.length() > 0) return source.toString();
        }
        throw new SQLException("数据库未返回对象定义");
    }

    private DatabaseTerminalView view(Workspace workspace) {
        ToolkitConfig.Database database = config.getInitialization().getDatabase(); boolean alive = workspace != null;
        if (alive && !workspace.executing) try { alive = !workspace.connection.isClosed(); } catch (SQLException ignored) { alive = false; }
        DatabaseTerminalView.ConnectionInfo info = new DatabaseTerminalView.ConnectionInfo(alive,
                workspace != null && workspace.configured, workspace == null || workspace.autoCommit,
                workspace != null && workspace.transactionDirty, workspace != null && workspace.executing,
                type(), text(database.getHost()), database.getPort(), text(database.getDatabase()),
                workspace == null ? "" : workspace.schema, workspace == null ? null : workspace.connectedAt.toString(), null);
        return new DatabaseTerminalView(info, workspace == null ? null : workspace.result, clock.get().toString());
    }

    private Workspace require(String sessionId, String windowId) {
        Workspace workspace = workspaces.get(key(sessionId, windowId));
        if (workspace == null) throw new IllegalArgumentException("请先连接数据库");
        try { if (!workspace.executing && workspace.connection.isClosed()) throw new IllegalArgumentException("数据库连接已断开"); }
        catch (SQLException exception) { throw new IllegalArgumentException("数据库连接状态读取失败", exception); }
        return workspace;
    }
    private String type() { String value = text(config.getInitialization().getDatabaseType()); return value.isEmpty() ? text(config.getInitialization().getDatabase().getType()) : value; }
    private static String key(String sessionId, String windowId) { if (blank(sessionId) || blank(windowId)) throw new IllegalArgumentException("浏览器窗口标识无效"); return sessionId + ':' + windowId; }
    private static String currentSql(Workspace workspace, String fallback) { return blank(workspace.currentSql) ? fallback : workspace.currentSql; }
    private static Object displayValue(Object value) { if (value == null) return null; if (value instanceof byte[]) return "[BINARY " + ((byte[]) value).length + " bytes]"; return String.valueOf(value); }
    private static void closeCursor(Workspace workspace) {
        if (workspace == null || workspace.cursor == null) return;
        workspace.cursor.close(); workspace.cursor = null;
    }
    private static void closeQuietly(Workspace workspace) { if (workspace == null) return; closeCursor(workspace); try { workspace.connection.close(); } catch (Exception ignored) { } }
    private static String message(Throwable throwable) { Throwable value = throwable; while (value.getCause() != null) value = value.getCause(); return value.getMessage() == null ? value.getClass().getSimpleName() : value.getMessage(); }
    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
    private static String text(String value) { return value == null ? "" : value; }
    @Override public void close() {
        for (Workspace workspace : workspaces.values()) closeQuietly(workspace); workspaces.clear();
        if (runtime instanceof AutoCloseable) try { ((AutoCloseable) runtime).close(); } catch (Exception ignored) { }
    }

    private static final class Workspace {
        private final Connection connection; private final String username, schema; private final boolean configured;
        private final Instant connectedAt; private final Object executionLock = new Object();
        private volatile boolean autoCommit = true, transactionDirty, executing, cancelRequested;
        private volatile Statement runningStatement; private volatile String currentSql = ""; private volatile int statementIndex;
        private volatile DatabaseTerminalView.QueryResult result;
        private volatile QueryCursor cursor;
        private Workspace(Connection connection, String username, String schema, boolean configured, Instant connectedAt) {
            this.connection = connection; this.username = username; this.schema = schema;
            this.configured = configured; this.connectedAt = connectedAt;
        }
    }

    private static final class QueryCursor {
        private static final int MAX_PREVIEW_CHARACTERS = 4096;
        private static final long MAX_CACHED_CHARACTERS = 4L * 1024L * 1024L;
        private static final int MAX_CACHED_CELLS = 100000;
        private final String id; private final Statement statement; private final ResultSet resultSet;
        private final int columnCount;
        private final List<List<Object>> cachedRows = new ArrayList<List<Object>>();
        private boolean exhausted, closed;
        private long cachedCharacters;
        private int cachedCells;
        private QueryCursor(String id, Statement statement, ResultSet resultSet, int columnCount) {
            this.id = id; this.statement = statement; this.resultSet = resultSet;
            this.columnCount = columnCount;
        }
        private synchronized PageData page(int number, int pageSize) throws SQLException {
            long start = (long) (number - 1) * pageSize, end = (long) number * pageSize;
            if (start >= MAX_CACHED_CELLS / Math.max(1, columnCount))
                throw new IllegalArgumentException("结果页码超出预览缓存上限");
            // Keep one lookahead row; regrouping cached rows never reads or executes SQL again.
            while (cachedRows.size() <= end && !exhausted) {
                if (resultSet.next()) cachedRows.add(readRow());
                else { exhausted = true; close(); }
            }
            if (number > 1 && start >= cachedRows.size()) return null;
            return new PageData(new ArrayList<List<Object>>(cachedRows.subList((int) start,
                    (int) Math.min(end, cachedRows.size()))), cachedRows.size() > end);
        }
        private List<Object> readRow() throws SQLException {
            List<Object> row = new ArrayList<Object>();
            for (int column = 1; column <= columnCount; column++) {
                Object value = resultSet.getObject(column);
                Object display = value instanceof java.sql.Clob
                        ? JdbcTextReader.read((java.sql.Clob) value, MAX_PREVIEW_CHARACTERS) : displayValue(value);
                if (display instanceof String) {
                    String text = (String) display;
                    if (text.length() > MAX_PREVIEW_CHARACTERS) {
                        int end = MAX_PREVIEW_CHARACTERS;
                        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
                        display = text.substring(0, end) + "… [预览截断]";
                    }
                    cachedCharacters += ((String) display).length();
                }
                if (++cachedCells > MAX_CACHED_CELLS || cachedCharacters > MAX_CACHED_CHARACTERS)
                    throw new SQLException("结果预览缓存已达上限，请缩小查询范围或导出完整结果");
                row.add(display);
            }
            return row;
        }
        private synchronized void close() {
            if (closed) return; closed = true;
            try { resultSet.close(); } catch (Exception ignored) { }
            try { statement.close(); } catch (Exception ignored) { }
        }
    }
    private static final class PageData {
        private final List<List<Object>> rows; private final boolean hasMore;
        private PageData(List<List<Object>> rows, boolean hasMore) { this.rows = rows; this.hasMore = hasMore; }
    }
}
