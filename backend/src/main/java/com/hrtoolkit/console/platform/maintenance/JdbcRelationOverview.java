package com.hrtoolkit.console.platform.maintenance;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;

/** Fixed metadata read on a locally provisioned data source and exact schema. */
public final class JdbcRelationOverview {
    private final DataSource source;
    private final String catalog;
    private final String schema;

    public JdbcRelationOverview(DataSource source, String catalog, String schema) {
        this.source = Objects.requireNonNull(source, "source");
        if (schema == null || schema.trim().isEmpty() || schema.length() > 128
                || (catalog != null && (catalog.trim().isEmpty() || catalog.length() > 128))) {
            throw new IllegalArgumentException("Invalid local database metadata scope");
        }
        this.catalog = catalog;
        this.schema = schema;
    }

    public int countTables(BooleanSupplier eligible) throws SQLException {
        requireEligible(eligible);
        try (Connection connection = source.getConnection()) {
            requireEligible(eligible);
            connection.setReadOnly(true);
            requireEligible(eligible);
            if (!Objects.equals(catalog, connection.getCatalog())) {
                throw new SQLException("Configured database catalog does not match the connection");
            }
            requireEligible(eligible);
            DatabaseMetaData metadata = connection.getMetaData();
            requireEligible(eligible);
            String schemaPattern = schemaPattern(metadata);
            verifySchema(metadata, schemaPattern, eligible);
            requireEligible(eligible);
            try (ResultSet tables = metadata.getTables(catalog, schemaPattern, null, null)) {
                int scanned = 0;
                int count = 0;
                while (true) {
                    requireEligible(eligible);
                    if (!tables.next()) break;
                    requireEligible(eligible);
                    if (++scanned > MaintenanceResult.MAX_TABLES) throw new SQLException("Metadata budget exceeded");
                    String type = tables.getString("TABLE_TYPE");
                    if (schema.equals(tables.getString("TABLE_SCHEM"))
                            && Objects.equals(catalog, tables.getString("TABLE_CAT"))
                            && ("TABLE".equals(type) || "BASE TABLE".equals(type))) {
                        count++;
                    }
                }
                requireEligible(eligible);
                return count;
            }
        }
    }

    private void verifySchema(DatabaseMetaData metadata, String pattern, BooleanSupplier eligible) throws SQLException {
        requireEligible(eligible);
        try (ResultSet schemas = metadata.getSchemas(catalog, pattern)) {
            int scanned = 0;
            while (true) {
                requireEligible(eligible);
                if (!schemas.next()) break;
                requireEligible(eligible);
                if (++scanned > MaintenanceResult.MAX_TABLES) throw new SQLException("Metadata budget exceeded");
                if (schema.equals(schemas.getString("TABLE_SCHEM"))
                        && Objects.equals(catalog, schemas.getString("TABLE_CATALOG"))) return;
            }
        }
        throw new SQLException("Configured database schema is not visible");
    }

    private String schemaPattern(DatabaseMetaData metadata) throws SQLException {
        String escape = metadata.getSearchStringEscape();
        if (escape == null || escape.isEmpty()) {
            if (schema.indexOf('_') >= 0 || schema.indexOf('%') >= 0) {
                throw new SQLException("Database does not provide an exact metadata search pattern");
            }
            return schema;
        }
        return schema.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
    }

    private static void requireEligible(BooleanSupplier eligible) throws SQLException {
        if (!eligible.getAsBoolean()) throw new SQLException("Maintenance execution eligibility changed");
    }
}
