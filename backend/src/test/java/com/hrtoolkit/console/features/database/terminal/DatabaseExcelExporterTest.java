package com.hrtoolkit.console.features.database.terminal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatabaseExcelExporterTest {
    @TempDir Path temporaryDirectory;

    @Test
    void exportsClobTextInsteadOfTheDriverIdentity() throws Exception {
        Path file = new DatabaseExcelExporter(temporaryDirectory).export(connection(true), "select clob_text from test", "clob-result");
        try (ZipFile workbook = new ZipFile(file.toFile())) {
            String sheet = read(workbook.getInputStream(workbook.getEntry("xl/worksheets/sheet1.xml")));
            assertThat(sheet).contains("张三", "李四").doesNotContain("SerialClob");
        }
    }

    @Test
    void writesACompleteExcelWorkbookWithoutRetainingDatabasePasswords() throws Exception {
        DatabaseExcelExporter exporter = new DatabaseExcelExporter(temporaryDirectory);

        Path file = exporter.export(connection(), "select name from A01", "A01-result");

        assertThat(file).exists().hasExtension("xlsx");
        try (ZipFile workbook = new ZipFile(file.toFile())) {
            String sheet = read(workbook.getInputStream(workbook.getEntry("xl/worksheets/sheet1.xml")));
            assertThat(sheet).contains("NAME").contains("张三").doesNotContain("secret");
        }
    }

    @Test
    void rejectsAnUnrepresentableExcelCellInsteadOfSilentlyTruncatingOrLeavingAPartialWorkbook() throws Exception {
        char[] large = new char[32768]; java.util.Arrays.fill(large, 'x');
        assertThatThrownBy(() -> new DatabaseExcelExporter(temporaryDirectory)
                .export(connection(true, new String(large)), "select clob_text from test", "large-clob"))
                .hasMessageContaining("32767");
        assertThat(temporaryDirectory).isEmptyDirectory();
    }

    private static String read(InputStream input) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream(); byte[] buffer = new byte[4096]; int read;
        while ((read = input.read(buffer)) >= 0) output.write(buffer, 0, read);
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    private static Connection connection() {
        return connection(false);
    }

    private static Connection connection(boolean clob) {
        return connection(clob, null);
    }

    private static Connection connection(boolean clob, String text) {
        ResultSetMetaData metadata = (ResultSetMetaData) Proxy.newProxyInstance(ResultSetMetaData.class.getClassLoader(),
                new Class<?>[] { ResultSetMetaData.class }, (proxy, method, args) -> {
                    if ("getColumnCount".equals(method.getName())) return 1;
                    if ("getColumnLabel".equals(method.getName())) return "NAME";
                    return primitive(method.getReturnType());
                });
        final int[] row = { -1 }; String[] values = text == null ? new String[] { "张三", "李四" } : new String[] { text };
        ResultSet resultSet = (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                new Class<?>[] { ResultSet.class }, (proxy, method, args) -> {
                    if ("next".equals(method.getName())) { row[0]++; return row[0] < values.length; }
                    if ("getMetaData".equals(method.getName())) return metadata;
                    if ("getObject".equals(method.getName())) return clob
                            ? new javax.sql.rowset.serial.SerialClob(values[row[0]].toCharArray()) : values[row[0]];
                    if ("getString".equals(method.getName())) return values[row[0]];
                    return primitive(method.getReturnType());
                });
        PreparedStatement statement = (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                new Class<?>[] { PreparedStatement.class }, (proxy, method, args) ->
                        "executeQuery".equals(method.getName()) ? resultSet : primitive(method.getReturnType()));
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] { Connection.class },
                (proxy, method, args) -> "prepareStatement".equals(method.getName()) ? statement : primitive(method.getReturnType()));
    }

    private static Object primitive(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false; if (type == int.class) return 0; if (type == long.class) return 0L;
        if (type == short.class) return (short) 0; if (type == byte.class) return (byte) 0;
        if (type == float.class) return 0f; if (type == double.class) return 0d; if (type == char.class) return (char) 0;
        return null;
    }
}
