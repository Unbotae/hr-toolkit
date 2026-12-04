package com.hrtoolkit.console.features.database.backup;

import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class DmBackupTableLookupTest {
    public static Integer objectId(String qualified, String type) {
        return "DMDEMO.A01".equals(qualified) && "U".equals(type) ? 400 : null;
    }

    @Test void ownSchemaLooksUpOnlyPhysicalTablesWithoutScanningUserStatistics() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:h2:mem:point_lookup");
             Statement sql = db.createStatement()) {
            sql.execute("CREATE ALIAS OBJECT_ID FOR 'com.hrtoolkit.console.features.database.backup.DmBackupTableLookupTest.objectId'");
            DatabaseBackupService.verifyVisibleDmTable(db,"DMDEMO","A01","DMDEMO","DMDEMO.A01");
            assertThatThrownBy(() -> DatabaseBackupService.verifyVisibleDmTable(db,"DMDEMO","SOME_VIEW","DMDEMO","DMDEMO.SOME_VIEW"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未找到表");
        }
    }
}
