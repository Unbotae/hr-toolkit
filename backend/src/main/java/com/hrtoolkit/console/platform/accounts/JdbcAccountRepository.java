package com.hrtoolkit.console.platform.accounts;

import com.hrtoolkit.console.platform.store.ToolkitDatabase;
import java.sql.*;
import java.util.*;
import java.util.function.Function;

/**
 * Durable adapter for the store-owned schema. All cooperating instances lock the same
 * registry row, even for absent-name checks. This serializes account transactions only;
 * external task dispatch and arbitrary SQL writers are not covered by this protocol.
 */
public final class JdbcAccountRepository implements AccountRepository {
    private static final ThreadLocal<Boolean> IN_TRANSACTION = new ThreadLocal<>();
    private final ToolkitDatabase database;

    public JdbcAccountRepository(ToolkitDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    @Override public <T> T transact(Function<Session, T> work) {
        Objects.requireNonNull(work, "work");
        if (Boolean.TRUE.equals(IN_TRANSACTION.get())) throw new IllegalStateException("Nested account transactions unsupported");
        IN_TRANSACTION.set(true);
        try {
            return database.transaction(c -> {
                try (PreparedStatement lock = c.prepareStatement("SELECT id FROM account_registry_lock WHERE id=1 FOR UPDATE");
                     ResultSet row = lock.executeQuery()) {
                    if (!row.next()) throw new IllegalStateException("Account registry lock missing");
                }
                JdbcSession session = new JdbcSession(this, c);
                try { return work.apply(session); }
                finally { session.open = false; }
            });
        } catch (SQLException failure) {
            throw persistenceFailure(failure);
        } finally { IN_TRANSACTION.remove(); }
    }

    /**
     * Runs trusted internal DML on this account transaction's connection. Bind all values.
     * The callback must not retain or close the connection, commit, change auto-commit or execute DDL.
     */
    public <T> T withConnection(AccountRepository.Session session, ToolkitDatabase.SqlWork<T> work) {
        Objects.requireNonNull(work, "work");
        if (!(session instanceof JdbcSession) || ((JdbcSession) session).owner != this)
            throw new IllegalStateException("Foreign account transaction session");
        JdbcSession jdbc = (JdbcSession) session;
        return jdbc.sql(() -> work.execute(jdbc.connection));
    }

    private static IllegalStateException persistenceFailure(SQLException failure) {
        // Do not echo JDBC messages or bound credential values into API errors/logs.
        return new IllegalStateException("Account persistence transaction failed (SQLState " + failure.getSQLState() + ")");
    }

    private static final class JdbcSession implements Session {
        private final JdbcAccountRepository owner;
        private final Connection connection;
        private final Thread thread = Thread.currentThread();
        private boolean open = true;

        JdbcSession(JdbcAccountRepository owner, Connection connection) {
            this.owner = owner;
            this.connection = connection;
        }

        @Override public Account findById(String id) { return find("id", id); }
        @Override public Account findByUsername(String username) { return find("username", username); }

        private Account find(String column, String value) {
            return sql(() -> {
                try (PreparedStatement s = connection.prepareStatement("SELECT * FROM accounts WHERE " + column + "=?")) {
                    s.setString(1, value);
                    try (ResultSet r = s.executeQuery()) { return r.next() ? read(r) : null; }
                }
            });
        }

        @Override public boolean hasAdministrator() {
            return sql(() -> {
                try (PreparedStatement s = connection.prepareStatement("SELECT id FROM accounts WHERE role='ADMINISTRATOR'");
                     ResultSet r = s.executeQuery()) { return r.next(); }
            });
        }

        @Override public List<Account> listAll() {
            return sql(() -> {
                List<Account> result = new ArrayList<>();
                try (PreparedStatement s = connection.prepareStatement("SELECT * FROM accounts ORDER BY username");
                     ResultSet r = s.executeQuery()) { while (r.next()) result.add(read(r)); }
                return result;
            });
        }

        @Override public void insert(Account account) {
            sql(() -> {
                if (findById(account.id) != null || findByUsername(account.username) != null
                        || account.role == AccountRole.ADMINISTRATOR && hasAdministrator())
                    throw new IllegalArgumentException("Account identity permanently reserved");
                validateNodes(account);
                try (PreparedStatement s = connection.prepareStatement("INSERT INTO accounts (id,username,role,display_name,account_state,"
                        + "login_salt,login_password_hash,login_iterations,secondary_salt,secondary_password_hash,secondary_iterations,"
                        + "login_reset_required,secondary_reset_required,terminals_cancelled,revocation_generation,security_revision,login_revision,deleted_at)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
                    s.setString(1, account.id); s.setString(2, account.username); s.setString(3, account.role.name());
                    bindMutable(s, 4, account);
                    s.executeUpdate();
                }
                replaceMembership(account);
                return null;
            });
        }

        @Override public void save(Account account) {
            sql(() -> {
                Account original = findById(account.id);
                if (original == null || !original.username.equals(account.username) || original.role != account.role)
                    throw new IllegalArgumentException("Unknown or changed account identity");
                if (account.securityRevision < original.securityRevision)
                    throw new IllegalArgumentException("Account security revision cannot decrease");
                if (account.loginRevision < original.loginRevision)
                    throw new IllegalArgumentException("Account login revision cannot decrease");
                if (!original.nodeIds.equals(account.nodeIds)) validateNodes(account);
                try (PreparedStatement s = connection.prepareStatement("UPDATE accounts SET display_name=?,account_state=?,"
                        + "login_salt=?,login_password_hash=?,login_iterations=?,secondary_salt=?,secondary_password_hash=?,secondary_iterations=?,"
                        + "login_reset_required=?,secondary_reset_required=?,terminals_cancelled=?,revocation_generation=?,security_revision=?,login_revision=?,"
                        + "deleted_at=COALESCE(deleted_at,?) WHERE id=?")) {
                    int next = bindMutable(s, 1, account);
                    s.setString(next, account.id);
                    if (s.executeUpdate() != 1) throw new IllegalStateException("Account update lost");
                }
                replaceMembership(account);
                return null;
            });
        }

        private Account read(ResultSet r) throws SQLException {
            String id = r.getString("id");
            AccountRole role;
            AccountState state;
            try { role = AccountRole.valueOf(r.getString("role")); state = AccountState.valueOf(r.getString("account_state")); }
            catch (RuntimeException invalid) { throw new IllegalStateException("Invalid stored account state or role"); }
            AccountCredential login = credential(r, "login");
            String username = r.getString("username");
            String displayName = r.getString("display_name");
            Account account = new Account(id, username, displayName == null ? username : displayName, role, login,
                    membership("account_node_grants", "node_id", id), membership("account_feature_grants", "feature_id", id));
            account.state = state;
            account.secondary = credential(r, "secondary");
            account.loginResetRequired = r.getBoolean("login_reset_required");
            account.secondaryResetRequired = r.getBoolean("secondary_reset_required");
            account.terminalsCancelled = r.getBoolean("terminals_cancelled");
            account.revocationGeneration = r.getLong("revocation_generation");
            account.securityRevision = r.getLong("security_revision");
            account.loginRevision = r.getLong("login_revision");
            account.activeTasks.addAll(membership("account_active_tasks", "task_id", id));
            if (!AccountService.normalizeUsername(account.username).equals(account.username)
                    || state != AccountState.DELETED && (login == null || !account.secondaryResetRequired && account.secondary == null)
                    || state == AccountState.DELETED && (login != null || account.secondary != null)
                    || account.revocationGeneration < 0 || account.securityRevision < 0 || account.loginRevision < 1)
                throw new IllegalStateException("Invalid stored account invariants");
            try { AccountFeatureCatalog.validate(account.features); }
            catch (IllegalArgumentException invalid) { throw new IllegalStateException("Invalid stored feature grants"); }
            if (role == AccountRole.OPERATOR && account.nodeIds.isEmpty()
                    || role == AccountRole.ADMINISTRATOR && (!account.nodeIds.isEmpty() || !account.features.isEmpty()))
                throw new IllegalStateException("Invalid stored account grants");
            return account;
        }

        private static AccountCredential credential(ResultSet r, String prefix) throws SQLException {
            int iterations = r.getInt(prefix + "_iterations");
            Integer cost = r.wasNull() ? null : iterations;
            return AccountCredential.restore(r.getString(prefix + "_salt"), r.getString(prefix + "_password_hash"), cost);
        }

        private Set<String> membership(String table, String column, String id) throws SQLException {
            Set<String> values = new HashSet<>();
            try (PreparedStatement s = connection.prepareStatement("SELECT " + column + " FROM " + table + " WHERE account_id=?")) {
                s.setString(1, id);
                try (ResultSet r = s.executeQuery()) { while (r.next()) values.add(r.getString(1)); }
            }
            return values;
        }

        private void validateNodes(Account account) throws SQLException {
            for (String node : account.nodeIds) {
                try (PreparedStatement s = connection.prepareStatement("SELECT id FROM nodes WHERE id=? AND deleted_at IS NULL")) {
                    s.setString(1, node);
                    try (ResultSet r = s.executeQuery()) {
                        if (!r.next()) throw new IllegalArgumentException("Unknown or deleted assigned node");
                    }
                }
            }
        }

        private void replaceMembership(Account account) throws SQLException {
            replaceSet("account_feature_grants", "feature_id", account.id, account.features);
            replaceSet("account_node_grants", "node_id", account.id, account.nodeIds);
            replaceSet("account_active_tasks", "task_id", account.id, account.activeTasks);
        }

        private void replaceSet(String table, String column, String id, Set<String> values) throws SQLException {
            try (PreparedStatement s = connection.prepareStatement("DELETE FROM " + table + " WHERE account_id=?")) {
                s.setString(1, id); s.executeUpdate();
            }
            try (PreparedStatement s = connection.prepareStatement("INSERT INTO " + table + " (account_id," + column + ") VALUES (?,?)")) {
                for (String value : values) { s.setString(1, id); s.setString(2, value); s.addBatch(); }
                s.executeBatch();
            }
        }

        private static int bindMutable(PreparedStatement s, int index, Account account) throws SQLException {
            s.setString(index++, account.displayName);
            s.setString(index++, account.state.name());
            index = bindCredential(s, index, account.login);
            index = bindCredential(s, index, account.secondary);
            s.setBoolean(index++, account.loginResetRequired);
            s.setBoolean(index++, account.secondaryResetRequired);
            s.setBoolean(index++, account.terminalsCancelled);
            s.setLong(index++, account.revocationGeneration);
            s.setLong(index++, account.securityRevision);
            s.setLong(index++, account.loginRevision);
            s.setTimestamp(index++, account.state == AccountState.DELETED ? new Timestamp(System.currentTimeMillis()) : null);
            return index;
        }

        private static int bindCredential(PreparedStatement s, int index, AccountCredential credential) throws SQLException {
            s.setString(index++, credential == null ? null : credential.salt);
            s.setString(index++, credential == null ? null : credential.hash);
            if (credential == null) s.setNull(index++, Types.INTEGER); else s.setInt(index++, credential.iterations);
            return index;
        }

        private <T> T sql(SqlCall<T> work) {
            if (Thread.currentThread() != thread || !open) throw new IllegalStateException("Account transaction session closed");
            try { return work.run(); }
            catch (SQLException failure) { throw persistenceFailure(failure); }
        }
    }

    @FunctionalInterface private interface SqlCall<T> { T run() throws SQLException; }
}
