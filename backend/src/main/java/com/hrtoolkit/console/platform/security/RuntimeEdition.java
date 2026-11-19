package com.hrtoolkit.console.platform.security;

import java.util.*;

/** Local startup policy. It only restricts account grants; it never grants a user permission. */
public enum RuntimeEdition {
    REGULAR("host.read", "metrics.read", "logs.read"),
    MAINTENANCE("host.read", "metrics.read", "logs.read", "db.debug", "db.relations", "db.update",
            "package.frontend", "package.war", "package.interface", "package.inject", "db.backup.mode",
            "db.backup.schedule", "db.backup.table", "db.backup.delete", "db.backup.download", "db.backup.export", "db.restore.table", "tomcat.control", "redis.flushdb");

    private final Set<String> features;
    RuntimeEdition(String... features) {
        this.features = Collections.unmodifiableSet(new TreeSet<>(Arrays.asList(features)));
    }
    public Set<String> features() { return features; }
    public boolean allows(String feature) { return feature != null && features.contains(feature); }
    public void requireFeatures(Collection<String> selection) {
        if (selection == null || !features.containsAll(selection))
            throw new IllegalArgumentException("功能不在当前运行模式允许的范围内");
    }
    public Set<String> visibleFeatures(Collection<String> granted) {
        Set<String> visible = new TreeSet<>(Objects.requireNonNull(granted, "granted"));
        visible.retainAll(features);
        return Collections.unmodifiableSet(visible);
    }
    public static RuntimeEdition parse(String value) {
        if (value != null) for (RuntimeEdition edition : values())
            if (edition.name().equalsIgnoreCase(value.trim())) return edition;
        throw new IllegalArgumentException("edition must be regular or maintenance");
    }
}
