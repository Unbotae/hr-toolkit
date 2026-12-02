package com.hrtoolkit.console.features.database;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class DatabaseDiagnosticsTest {
    @Test void hidesConnectionValuesWithoutRemovingTheFailingStatement() {
        assertThat(DatabaseDiagnostics.mask("ALTER USER HR IDENTIFIED BY 'two ''secret'' words'; SELECT 1", "other"))
                .isEqualTo("ALTER USER HR IDENTIFIED BY ***; SELECT 1");
        assertThat(DatabaseDiagnostics.assignsCredential("UPDATE C SET PASSWORD = ?")).isTrue();
        assertThat(DatabaseDiagnostics.mask("bad bind: note=field", "field")).isEqualTo("bad bind: note=***");
        assertThat(DatabaseDiagnostics.mask("UPDATE HR SET AMOUNT = 25", "pass")).isEqualTo("UPDATE HR SET AMOUNT = 25");
    }
}
