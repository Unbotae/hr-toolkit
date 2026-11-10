package com.hrtoolkit.console.platform.accounts;

import com.hrtoolkit.console.platform.capability.CapabilityKey;
import org.junit.jupiter.api.Test;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

class AccountFeatureCatalogTest {
    @Test void nullSelectionAndNullFeatureAreRejectedAsInvalidInput() {
        assertThatThrownBy(() -> AccountFeatureCatalog.validate(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AccountFeatureCatalog.validate(new HashSet<>(Arrays.asList((String) null))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void catalogUsesExistingCapabilityKeysButExcludesManagement() {
        Set<String> actual = AccountFeatureCatalog.operatorFeatures();
        for (CapabilityKey key : CapabilityKey.values()) {
            if (!"settings.write".equals(key.value())) assertThat(actual).contains(key.value());
        }
        assertThat(actual).contains("redis.restart", "db.debug", "db.relations")
                .doesNotContain("settings.write", "linux.reference", "db.backup", "db.backup.table.restore");
        assertThatThrownBy(() -> actual.add("other")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test void cleanupAndRestoreDependenciesAreExplicitAndNoGrantIsImplicit() {
        assertThat(AccountFeatureCatalog.requiredParents("logs.cleanup.app")).containsExactly("logs.read");
        assertThat(AccountFeatureCatalog.requiredParents("logs.cleanup.tomcat")).containsExactly("logs.read");
        assertThat(AccountFeatureCatalog.requiredParents("db.restore.table")).containsExactly("db.backup.mode");
        for (String child : Arrays.asList("logs.cleanup.app", "logs.cleanup.tomcat", "db.restore.table")) {
            assertThatThrownBy(() -> AccountFeatureCatalog.validate(new HashSet<>(Arrays.asList(child))))
                    .isInstanceOf(IllegalArgumentException.class);
            Set<String> explicit = new HashSet<>(AccountFeatureCatalog.requiredParents(child));
            explicit.add(child);
            assertThat(AccountFeatureCatalog.validate(explicit)).isEqualTo(explicit);
        }
    }
}
