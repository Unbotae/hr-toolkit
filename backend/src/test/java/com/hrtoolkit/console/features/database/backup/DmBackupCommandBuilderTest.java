package com.hrtoolkit.console.features.database.backup;

import com.hrtoolkit.console.platform.config.ToolkitConfig;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DmBackupCommandBuilderTest {
    @Test
    void schemaLimitsOnlyUseOptionsAdvertisedByTheInstalledClient() {
        java.util.List<String> options = new java.util.ArrayList<>();
        DmBackupCommandBuilder.addSupportedSchemaThreadLimits(options, "SOME_OPTION Example: PARALLEL=4\nPARALLELISM other");
        assertThat(options).isEmpty();
        DmBackupCommandBuilder.addSupportedSchemaThreadLimits(options, "  PARALLEL threads\nPARALLEL threads");
        assertThat(options).containsExactly("PARALLEL=1");
        options.clear();
        DmBackupCommandBuilder.addSupportedSchemaThreadLimits(options, "table_parallel = table workers");
        assertThat(options).containsExactly("TABLE_PARALLEL=1");
    }

    @Test
    void buildsSchemaAndTableCommandsWithoutFullDatabaseExport() {
        ToolkitConfig.Database database = new ToolkitConfig.Database();
        database.setHost("10.0.0.8"); database.setPort(5236); database.setUsername("HR3");
        database.setPassword("p'a ss");
        DmBackupCommandBuilder builder = new DmBackupCommandBuilder();

        String schema = builder.schemaBackup(database, "HR3", "hr3.dmp", "/home/dmdba/bak",
                "hr3.log", "8.1");
        String table = builder.tableRestore(database, "HR3.A01", "a01.dmp", "/home/dmdba/bak", "restore.log");

        assertThat(schema).contains("SCHEMAS='HR3'", "FILE_VERSION='8.1'", "CONFIG_FILE=");
        assertThat(schema).doesNotContain("FULL=Y","p'a ss","USERID=");
        assertThat(table).doesNotContain("USERID=","p'a ss");
        assertThat(table).contains("TABLES='HR3.A01'", "TABLE_EXISTS_ACTION=REPLACE");
    }
}
