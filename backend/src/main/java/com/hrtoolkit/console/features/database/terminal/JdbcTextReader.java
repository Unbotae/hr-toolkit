package com.hrtoolkit.console.features.database.terminal;

import java.io.IOException;
import java.io.Reader;
import java.sql.Clob;
import java.sql.SQLException;

final class JdbcTextReader {
    private JdbcTextReader() { }

    // Read one extra character to detect truncation without materializing the LOB.
    static String read(Clob value, int limit) throws SQLException {
        try (Reader reader = value.getCharacterStream()) {
            char[] buffer = new char[limit + 1];
            int size = 0;
            while (size < buffer.length) {
                int count = reader.read(buffer, size, buffer.length - size);
                if (count < 0) break;
                size += count;
            }
            return new String(buffer, 0, size);
        } catch (IOException exception) {
            throw new SQLException("数据库文本读取失败", exception);
        } finally {
            try { value.free(); } catch (SQLException ignored) { }
        }
    }
}
