package com.hrtoolkit.console.features.database.terminal;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DatabaseObjectSqlTest {
    @Test
    void generatesDatabaseSpecificSafePreviewSql() {
        assertThat(DatabaseObjectSql.preview("dm", "HR3", "A01", 50))
                .isEqualTo("SELECT * FROM \"HR3\".\"A01\" WHERE ROWNUM <= 50");
        assertThat(DatabaseObjectSql.preview("mysql", "java_dhr1", "A01", 50))
                .isEqualTo("SELECT * FROM `java_dhr1`.`A01` LIMIT 50");
    }

    @Test
    void escapesIdentifierDelimitersRatherThanAcceptingRawSql() {
        assertThat(DatabaseObjectSql.qualified("dm", "HR3", "A\"01"))
                .isEqualTo("\"HR3\".\"A\"\"01\"");
        assertThat(DatabaseObjectSql.qualified("mysql", "db", "a`b"))
                .isEqualTo("`db`.`a``b`");
    }

    @Test
    void generatesAnUnboundedObjectExportQuery() {
        assertThat(DatabaseObjectSql.export("dm", "HR3", "A01"))
                .isEqualTo("SELECT * FROM \"HR3\".\"A01\"");
    }
}
