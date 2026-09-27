package com.hrtoolkit.console.features.records;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class JsonExecutionRecordRepository {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path root, index, logs;
    public JsonExecutionRecordRepository(Path root) {
        this.root = root.toAbsolutePath().normalize();
        this.index = this.root.resolve("records.json");
        this.logs = this.root.resolve("logs");
    }
    public synchronized List<ExecutionRecord> load() throws IOException {
        if (!Files.exists(index)) return Collections.emptyList();
        return JSON.readValue(index.toFile(), new TypeReference<List<ExecutionRecord>>() { });
    }
    public synchronized void append(ExecutionRecord record, String log) throws IOException {
        Files.createDirectories(logs);
        if (log != null && !log.isEmpty()) atomicWrite(logs.resolve(record.getId() + ".log"), log.getBytes(StandardCharsets.UTF_8));
        List<ExecutionRecord> records = new ArrayList<ExecutionRecord>(load());
        records.add(record);
        Path temporary = index.resolveSibling(index.getFileName().toString() + ".tmp");
        JSON.writeValue(temporary.toFile(), records);
        move(temporary, index);
    }
    public synchronized void replace(List<ExecutionRecord> records, List<String> removedIds) throws IOException {
        Files.createDirectories(root);
        Path temporary = index.resolveSibling(index.getFileName().toString() + ".tmp");
        JSON.writeValue(temporary.toFile(), new ArrayList<ExecutionRecord>(records));
        move(temporary, index);
        if (removedIds != null) {
            for (String id : removedIds) {
                Path file = logs.resolve(id + ".log").normalize();
                if (file.startsWith(logs)) Files.deleteIfExists(file);
            }
        }
    }
    public synchronized String readLog(String id) throws IOException {
        Path file = logs.resolve(id + ".log").normalize();
        if (!file.startsWith(logs) || !Files.isRegularFile(file)) return "";
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
    public Path logFile(String id) {
        Path file = logs.resolve(id + ".log").normalize();
        if (!file.startsWith(logs) || !Files.isRegularFile(file)) throw new IllegalArgumentException("执行日志不存在");
        return file;
    }
    private static void atomicWrite(Path file, byte[] content) throws IOException {
        Path temporary = file.resolveSibling(file.getFileName().toString() + ".tmp");
        Files.write(temporary, content); move(temporary, file);
    }
    private static void move(Path from, Path to) throws IOException {
        try { Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException exception) { Files.move(from, to, StandardCopyOption.REPLACE_EXISTING); }
    }
}
