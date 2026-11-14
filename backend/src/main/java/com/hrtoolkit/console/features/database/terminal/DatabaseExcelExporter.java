package com.hrtoolkit.console.features.database.terminal;

import com.hrtoolkit.console.platform.jdbc.JdbcTextReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class DatabaseExcelExporter {
    private final Path directory;
    public DatabaseExcelExporter(Path directory) { this.directory = directory; }

    public Path export(Connection connection, String sql, String rawName) throws SQLException, IOException {
        Files.createDirectories(directory);
        Path target = directory.resolve(safeName(rawName) + '-' + UUID.randomUUID().toString().substring(0, 8) + ".xlsx");
        try (PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery();
             ZipOutputStream archive = new ZipOutputStream(Files.newOutputStream(target))) {
            writeFixed(archive, "[Content_Types].xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                    + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                    + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
                    + "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>"
                    + "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>"
                    + "</Types>");
            writeFixed(archive, "_rels/.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>"
                    + "</Relationships>");
            writeFixed(archive, "xl/workbook.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
                    + "<sheets><sheet name=\"查询结果\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
            writeFixed(archive, "xl/_rels/workbook.xml.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                    + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>"
                    + "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>"
                    + "</Relationships>");
            writeFixed(archive, "xl/styles.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                    + "<fonts count=\"2\"><font><sz val=\"10\"/><name val=\"Microsoft YaHei\"/></font><font><b/><sz val=\"10\"/><name val=\"Microsoft YaHei\"/></font></fonts>"
                    + "<fills count=\"2\"><fill><patternFill patternType=\"none\"/></fill><fill><patternFill patternType=\"gray125\"/></fill></fills>"
                    + "<borders count=\"1\"><border/></borders><cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
                    + "<cellXfs count=\"2\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/><xf numFmtId=\"0\" fontId=\"1\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/></cellXfs>"
                    + "</styleSheet>");
            writeSheet(archive, resultSet);
            return target;
        } catch (SQLException | IOException exception) {
            Files.deleteIfExists(target); throw exception;
        }
    }

    private static void writeSheet(ZipOutputStream archive, ResultSet resultSet) throws IOException, SQLException {
        archive.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(archive, StandardCharsets.UTF_8));
        writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?><worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>");
        ResultSetMetaData metadata = resultSet.getMetaData(); int columns = metadata.getColumnCount(); int row = 1;
        writer.write("<row r=\"1\">");
        for (int column = 1; column <= columns; column++) cell(writer, column, row, metadata.getColumnLabel(column), true);
        writer.write("</row>");
        while (resultSet.next()) {
            row++; writer.write("<row r=\""); writer.write(String.valueOf(row)); writer.write("\">");
            for (int column = 1; column <= columns; column++) {
                Object value = resultSet.getObject(column);
                String text = value instanceof java.sql.Clob
                        ? JdbcTextReader.read((java.sql.Clob) value, 32767) : display(value);
                if (text.length() > 32767)
                    throw new SQLException("第 " + (row - 1) + " 行、字段 " + metadata.getColumnLabel(column)
                            + " 超过 Excel 单元格 32767 字符上限，未导出文件；内容未被截断");
                cell(writer, column, row, text, false);
            }
            writer.write("</row>");
        }
        writer.write("</sheetData></worksheet>"); writer.flush(); archive.closeEntry();
    }

    private static void cell(BufferedWriter writer, int column, int row, String value, boolean header) throws IOException {
        writer.write("<c r=\""); writer.write(columnName(column)); writer.write(String.valueOf(row));
        writer.write("\" t=\"inlineStr\""); if (header) writer.write(" s=\"1\""); writer.write("><is><t xml:space=\"preserve\">");
        writer.write(xml(value)); writer.write("</t></is></c>");
    }
    private static void writeFixed(ZipOutputStream archive, String name, String content) throws IOException {
        archive.putNextEntry(new ZipEntry(name)); archive.write(content.getBytes(StandardCharsets.UTF_8)); archive.closeEntry();
    }
    private static String columnName(int index) {
        StringBuilder value = new StringBuilder(); int current = index;
        while (current > 0) { current--; value.insert(0, (char) ('A' + current % 26)); current /= 26; }
        return value.toString();
    }
    private static String display(Object value) {
        if (value == null) return ""; if (value instanceof byte[]) return "[BINARY " + ((byte[]) value).length + " bytes]";
        return String.valueOf(value);
    }
    private static String xml(String value) {
        StringBuilder output = new StringBuilder();
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character == '&') output.append("&amp;"); else if (character == '<') output.append("&lt;");
            else if (character == '>') output.append("&gt;"); else if (character == '\"') output.append("&quot;");
            else if (character == '\'' ) output.append("&apos;");
            else if (character == '\t' || character == '\n' || character == '\r' || character >= 0x20) output.append(character);
        }
        return output.toString();
    }
    private static String safeName(String value) {
        String name = value == null ? "query-result" : value.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        return name.isEmpty() ? "query-result" : name;
    }
}
