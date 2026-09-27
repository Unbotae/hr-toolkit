package com.hrtoolkit.console.features.notifications;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class JsonNotificationRepository {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path file;

    public JsonNotificationRepository(Path file) {
        this.file = file.toAbsolutePath().normalize();
    }

    public synchronized List<NotificationEvent> load() throws IOException {
        if (!Files.exists(file)) return Collections.emptyList();
        return JSON.readValue(file.toFile(), new TypeReference<List<NotificationEvent>>() { });
    }

    public synchronized void save(List<NotificationEvent> events) throws IOException {
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName().toString() + ".tmp");
        JSON.writeValue(temporary.toFile(), new ArrayList<NotificationEvent>(events));
        try {
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
