package com.hrtoolkit.console.platform.accounts;

import com.hrtoolkit.console.platform.capability.CapabilityKey;
import java.util.*;

/** Canonical operator grant keys. Management and Linux reference are never business grants. */
public final class AccountFeatureCatalog {
    private static final Set<String> FEATURES;
    private static final Map<String, Set<String>> PARENTS;
    static {
        Set<String> features = new TreeSet<>();
        for (CapabilityKey key : CapabilityKey.values()) {
            if (key != CapabilityKey.SETTINGS_WRITE) features.add(key.value());
        }
        Collections.addAll(features, "redis.restart", "db.debug", "db.relations", "db.backup.delete", "db.backup.download", "db.backup.export");
        FEATURES = Collections.unmodifiableSet(features);
        Map<String, Set<String>> parents = new HashMap<>();
        parents.put("logs.cleanup.app", Collections.singleton("logs.read"));
        parents.put("logs.cleanup.tomcat", Collections.singleton("logs.read"));
        parents.put("db.restore.table", Collections.singleton("db.backup.mode"));
        parents.put("db.backup.delete", Collections.singleton("db.backup.mode"));
        parents.put("db.backup.export", Collections.singleton("db.backup.mode"));
        parents.put("db.backup.download", Collections.singleton("db.backup.mode"));
        PARENTS = Collections.unmodifiableMap(parents);
    }

    private AccountFeatureCatalog() { }
    public static Set<String> operatorFeatures() { return FEATURES; }
    public static Set<String> requiredParents(String feature) {
        return PARENTS.getOrDefault(feature, Collections.emptySet());
    }

    /** Validates the explicit selection; never silently adds parent permissions. */
    public static Set<String> validate(Set<String> selection) {
        if (selection == null) throw new IllegalArgumentException("Explicit feature selection required");
        Set<String> copy = new HashSet<>(selection);
        for (String feature : copy) {
            if (feature == null || !FEATURES.contains(feature) || !copy.containsAll(requiredParents(feature)))
                throw new IllegalArgumentException("Unknown operator feature or missing explicit parent grant");
        }
        return Collections.unmodifiableSet(copy);
    }
}
