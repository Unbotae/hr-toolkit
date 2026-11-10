package com.hrtoolkit.console.platform.store;

import org.h2.api.Trigger;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Objects;

/** H2 instantiates this class. Accounts are soft-deleted; identity and usernames are never recycled. */
public final class AccountTombstoneTrigger implements Trigger {
    private int id;
    private int username;
    private int role;
    private int state;
    private int deletedAt;

    @Override public void init(Connection connection, String schemaName, String triggerName,
                               String tableName, boolean before, int type) throws SQLException {
        try (PreparedStatement s = connection.prepareStatement("SELECT * FROM accounts WHERE 1 = 0"); ResultSet r = s.executeQuery()) {
            id = r.findColumn("ID") - 1;
            username = r.findColumn("USERNAME") - 1;
            role = r.findColumn("ROLE") - 1;
            state = r.findColumn("ACCOUNT_STATE") - 1;
            deletedAt = r.findColumn("DELETED_AT") - 1;
        }
    }

    @Override public void fire(Connection connection, Object[] oldRow, Object[] newRow) throws SQLException {
        if (newRow == null || !Objects.equals(oldRow[id], newRow[id])
                || !Objects.equals(oldRow[username], newRow[username]) || !Objects.equals(oldRow[role], newRow[role])
                || (oldRow[deletedAt] != null && newRow[deletedAt] == null)
                || ("DELETED".equals(oldRow[state]) && !"DELETED".equals(newRow[state]))) {
            throw new SQLException("Account identity and username tombstones are permanent", "23514");
        }
    }
}
