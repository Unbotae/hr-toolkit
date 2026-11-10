package com.hrtoolkit.console.platform.store;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Objects;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Trusted code only: additive replay-safe DDL first, then DML and history in one transaction. */
final class SchemaMigration {
    final int version;
    final String name;
    final List<String> schemaStatements;
    final DataStep dataStep;
    SchemaMigration(int version, String name, List<String> schemaStatements, DataStep dataStep) {
        this.version = version;
        this.name = Objects.requireNonNull(name, "name");
        this.schemaStatements = Collections.unmodifiableList(new ArrayList<>(schemaStatements));
        this.dataStep = Objects.requireNonNull(dataStep, "dataStep");
    }

    String fingerprint() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(name.getBytes(StandardCharsets.UTF_8));
            for (String sql : schemaStatements) {
                digest.update((byte) 0);
                digest.update(sql.getBytes(StandardCharsets.UTF_8));
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    @FunctionalInterface interface DataStep { void execute(Connection connection) throws SQLException; }
}
