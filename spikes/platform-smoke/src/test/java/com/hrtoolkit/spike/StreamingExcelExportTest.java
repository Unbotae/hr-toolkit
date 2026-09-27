package com.hrtoolkit.spike;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class StreamingExcelExportTest {
    private static final int ROWS = 100000;
    private static final int COLUMNS = 16;

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("hr-toolkit-excel-");
        Path file = directory.resolve("result.xlsx");
        String previousTemp = System.getProperty("java.io.tmpdir");
        System.setProperty("java.io.tmpdir", directory.toString());
        SXSSFWorkbook workbook = new SXSSFWorkbook(100);
        workbook.setCompressTempFiles(true);
        try {
            Sheet sheet = workbook.createSheet("查询结果");
            Row header = sheet.createRow(0);
            for (int column = 0; column < COLUMNS; column++) {
                header.createCell(column).setCellValue("字段" + column);
            }
            for (int rowIndex = 1; rowIndex <= ROWS; rowIndex++) {
                Row row = sheet.createRow(rowIndex);
                for (int column = 0; column < COLUMNS; column++) {
                    Cell cell = row.createCell(column);
                    if (column % 3 == 0) {
                        cell.setCellValue(rowIndex * 1000L + column);
                    } else if (column % 3 == 1) {
                        cell.setCellValue("实施数据-" + rowIndex + "-" + column);
                    } else {
                        cell.setCellValue(rowIndex % 2 == 0);
                    }
                }
            }
            try (OutputStream output = new BufferedOutputStream(Files.newOutputStream(file))) {
                workbook.write(output);
            }
            if (!Files.isRegularFile(file) || Files.size(file) < 1024L * 1024L) {
                throw new AssertionError("streaming workbook was not written correctly");
            }
            long rowTags = countSheetRows(file);
            if (rowTags != ROWS + 1L) {
                throw new AssertionError("expected " + (ROWS + 1L) + " rows but found " + rowTags);
            }
            System.out.println(
                    "PASS StreamingExcelExportTest rows=" + ROWS
                            + " columns=" + COLUMNS
                            + " bytes=" + Files.size(file));
        } finally {
            try {
                workbook.close();
            } finally {
                workbook.dispose();
                if (previousTemp == null) {
                    System.clearProperty("java.io.tmpdir");
                } else {
                    System.setProperty("java.io.tmpdir", previousTemp);
                }
                deleteTree(directory);
            }
        }
    }

    private static long countSheetRows(Path file) throws Exception {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            ZipEntry entry = zip.getEntry("xl/worksheets/sheet1.xml");
            if (entry != null) {
                try (InputStream input = new BufferedInputStream(zip.getInputStream(entry))) {
                    return countPattern(input, "<row ".getBytes("US-ASCII"));
                }
            }
        }
        throw new AssertionError("sheet1.xml missing from workbook");
    }

    private static long countPattern(InputStream input, byte[] pattern) throws Exception {
        long count = 0L;
        int matched = 0;
        int value;
        while ((value = input.read()) >= 0) {
            if ((byte) value == pattern[matched]) {
                matched++;
                if (matched == pattern.length) {
                    count++;
                    matched = 0;
                }
            } else {
                matched = ((byte) value == pattern[0]) ? 1 : 0;
            }
        }
        return count;
    }

    private static void deleteTree(Path directory) throws Exception {
        if (!Files.exists(directory)) {
            return;
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
            for (Path entry : entries) {
                if (Files.isDirectory(entry)) {
                    deleteTree(entry);
                } else {
                    Files.deleteIfExists(entry);
                }
            }
        }
        Files.deleteIfExists(directory);
    }
}
