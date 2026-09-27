package com.hrtoolkit.console.features.database.terminal;

import java.util.ArrayList;
import java.util.List;

public final class DatabaseTerminalView {
    private final ConnectionInfo connection;
    private final QueryResult result;
    private final String polledAt;
    public DatabaseTerminalView(ConnectionInfo connection, QueryResult result, String polledAt) {
        this.connection = connection; this.result = result; this.polledAt = polledAt;
    }
    public ConnectionInfo getConnection() { return connection; }
    public QueryResult getResult() { return result; }
    public String getPolledAt() { return polledAt; }

    public static final class ConnectionInfo {
        private final boolean connected, configured, autoCommit, transactionDirty, executing;
        private final String type, host, database, mode, connectedAt, error;
        private final int port;
        public ConnectionInfo(boolean connected, boolean configured, boolean autoCommit, boolean transactionDirty,
                              boolean executing, String type, String host, int port, String database, String mode,
                              String connectedAt, String error) {
            this.connected = connected; this.configured = configured; this.autoCommit = autoCommit;
            this.transactionDirty = transactionDirty; this.executing = executing; this.type = type; this.host = host;
            this.port = port; this.database = database; this.mode = mode; this.connectedAt = connectedAt; this.error = error;
        }
        public boolean isConnected() { return connected; }
        public boolean isConfigured() { return configured; }
        public boolean isAutoCommit() { return autoCommit; }
        public boolean isTransactionDirty() { return transactionDirty; }
        public boolean isExecuting() { return executing; }
        public String getType() { return type; }
        public String getHost() { return host; }
        public int getPort() { return port; }
        public String getDatabase() { return database; }
        public String getMode() { return mode; }
        public String getConnectedAt() { return connectedAt; }
        public String getError() { return error; }
    }

    public static final class Column {
        private final String name, type;
        private final int index;
        public Column(int index, String name, String type) { this.index = index; this.name = name; this.type = type; }
        public int getIndex() { return index; }
        public String getName() { return name; }
        public String getType() { return type; }
    }

    public static final class QueryResult {
        private final String id, status, message, sql, errorState, startedAt, finishedAt;
        private final int statementIndex, statementCount, errorCode, updateCount, page, pageSize;
        private final long durationMillis;
        private final boolean hasMore, canceled;
        private final List<Column> columns;
        private final List<List<Object>> rows;
        public QueryResult(String id, String status, String message, String sql, int statementIndex,
                           int statementCount, String errorState, int errorCode, int updateCount, int page, int pageSize,
                           boolean hasMore, boolean canceled, long durationMillis, String startedAt, String finishedAt,
                           List<Column> columns, List<List<Object>> rows) {
            this.id = id; this.status = status; this.message = message; this.sql = sql;
            this.statementIndex = statementIndex; this.statementCount = statementCount; this.errorState = errorState;
            this.errorCode = errorCode; this.updateCount = updateCount; this.page = page; this.pageSize = pageSize;
            this.hasMore = hasMore; this.canceled = canceled; this.durationMillis = durationMillis;
            this.startedAt = startedAt; this.finishedAt = finishedAt;
            this.columns = columns == null ? new ArrayList<Column>() : columns;
            this.rows = rows == null ? new ArrayList<List<Object>>() : rows;
        }
        public String getId() { return id; }
        public String getStatus() { return status; }
        public String getMessage() { return message; }
        public String getSql() { return sql; }
        public int getStatementIndex() { return statementIndex; }
        public int getStatementCount() { return statementCount; }
        public String getErrorState() { return errorState; }
        public int getErrorCode() { return errorCode; }
        public int getUpdateCount() { return updateCount; }
        public int getPage() { return page; }
        public int getPageSize() { return pageSize; }
        public boolean isHasMore() { return hasMore; }
        public boolean isCanceled() { return canceled; }
        public long getDurationMillis() { return durationMillis; }
        public String getStartedAt() { return startedAt; }
        public String getFinishedAt() { return finishedAt; }
        public List<Column> getColumns() { return columns; }
        public List<List<Object>> getRows() { return rows; }
    }
}
