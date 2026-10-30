package com.hrtoolkit.console.features.database.debug;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SqlDebugSearchTest {
    @Test void extractsOnlyReadableParameterFragmentsWithoutInventingNumericValues() {
        assertEquals("2222-preview-call",SqlDebugService.readableBindings(new byte[]{2,0,2,0,(byte)255,2,14,0,0,0,0,0,50,50,50,50,45,112,114,101,118,105,101,119,45,99,97,108,108}));
    }
    @Test void searchesSqlWithoutTreatingDigitsAsRegularExpressions() {
        assertTrue(SqlDebugService.matches("call calc('2222')", "2222"));
        assertFalse(SqlDebugService.matches("call calc(?)", "2222"));
        assertTrue(SqlDebugService.matches("SELECT A01", "a01"));
        assertFalse(SqlDebugService.matches("select 2222", "2.*"));
    }
}
