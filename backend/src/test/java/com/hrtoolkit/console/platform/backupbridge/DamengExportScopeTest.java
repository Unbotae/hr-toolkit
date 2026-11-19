package com.hrtoolkit.console.platform.backupbridge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DamengExportScopeTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void acceptsStructuredScopeAndRejectsHostSettingsAtTheBoundary() throws Exception {
        ObjectNode options = (ObjectNode) JSON.readTree("{\"includeTables\":[\"EMPLOYEE\"],"
                + "\"rowFilter\":{\"column\":\"CARD\",\"operator\":\"EQ\",\"type\":\"TEXT\",\"value\":\"112233\"},"
                + "\"encryptionAlgorithm\":\"AES256_CBC\",\"volumeSize\":\"128M\"}");
        DamengExportScope scope = DamengExportScope.parse(options);
        assertThat(scope.includeTables()).containsExactly("EMPLOYEE");
        assertThat(scope.filterCondition()).isEqualTo("WHERE CARD = '112233'");
        assertThat(scope.encryptionAlgorithm()).isEqualTo("AES256_CBC");
        assertThat(scope.volumeSize()).isEqualTo("128M");
        for (String field : new String[]{"credentialFile", "encryptionPassword", "backupRoot", "schema", "dexpPath", "query"}) {
            assertThatThrownBy(() -> DamengExportScope.parse(options.deepCopy().put(field, "placeholder")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void rejectsAmbiguousAndOutOfScopeOptions() {
        ObjectNode options = JSON.createObjectNode();
        options.putArray("includeTables").add("EMPLOYEE");
        options.putArray("excludeTables").add("DEPARTMENT");
        assertThatThrownBy(() -> DamengExportScope.parse(options)).isInstanceOf(IllegalArgumentException.class);
        options.remove("excludeTables");
        options.putArray("includeTables").add("OTHER_SCHEMA.EMPLOYEE");
        assertThatThrownBy(() -> DamengExportScope.parse(options)).isInstanceOf(IllegalArgumentException.class);
        options.putArray("includeTables").add("EMPLOYEE").add("DEPARTMENT");
        options.putObject("rowFilter").put("column", "ID").put("operator", "IS_NULL");
        assertThatThrownBy(() -> DamengExportScope.parse(options)).isInstanceOf(IllegalArgumentException.class);
        options.putArray("includeTables").add("EMPLOYEE");
        options.with("rowFilter").put("type", "NUMBER");
        assertThatThrownBy(() -> DamengExportScope.parse(options)).isInstanceOf(IllegalArgumentException.class);
    }
}
