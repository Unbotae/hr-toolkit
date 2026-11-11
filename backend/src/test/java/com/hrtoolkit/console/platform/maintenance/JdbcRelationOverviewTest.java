package com.hrtoolkit.console.platform.maintenance;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcRelationOverviewTest {
    @Test void doesNotStartFetchingRowsWhenMetadataReturnsAfterEligibilityWasLost() {
        AtomicBoolean eligible = new AtomicBoolean(true);
        AtomicInteger fetches = new AtomicInteger();
        AtomicBoolean rowsClosed = new AtomicBoolean();
        AtomicBoolean connectionClosed = new AtomicBoolean();
        ResultSet rows = fixture(ResultSet.class, (proxy, method, args) -> {
            if ("close".equals(method.getName())) { rowsClosed.set(true); return null; }
            if ("next".equals(method.getName())) { fetches.incrementAndGet(); return false; }
            throw new AssertionError(method.getName());
        });
        DatabaseMetaData metadata = fixture(DatabaseMetaData.class, (proxy, method, args) -> {
            if ("getSearchStringEscape".equals(method.getName())) return "\\";
            if ("getSchemas".equals(method.getName())) { eligible.set(false); return rows; }
            throw new AssertionError(method.getName());
        });
        Connection connection = fixture(Connection.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getCatalog": return "FIXTURE";
                case "getMetaData": return metadata;
                case "setReadOnly": return null;
                case "close": connectionClosed.set(true); return null;
                default: throw new AssertionError(method.getName());
            }
        });
        DataSource source = fixture(DataSource.class, (proxy, method, args) -> {
            if ("getConnection".equals(method.getName())) return connection;
            throw new AssertionError(method.getName());
        });
        assertThatThrownBy(() -> new JdbcRelationOverview(source, "FIXTURE", "LOCAL").countTables(eligible::get))
                .isInstanceOf(SQLException.class);
        assertThat(fetches).hasValue(0);
        assertThat(rowsClosed).isTrue();
        assertThat(connectionClosed).isTrue();
    }

    private static <T> T fixture(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, handler));
    }
}
