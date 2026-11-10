package com.hrtoolkit.console.platform.accounts;

import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

/** Immutable detached public snapshot; deliberately contains no credential material. */
public final class AccountView {
    private final String id;
    private final String username;
    private final String displayName;
    private final AccountRole role;
    private final AccountState state;
    private final Set<String> nodeIds;
    private final Set<String> features;
    private final boolean loginResetRequired;
    private final boolean secondaryResetRequired;
    private final long securityRevision;
    private final long loginRevision;

    AccountView(Account account) {
        id = account.id;
        username = account.username;
        displayName = account.displayName;
        role = account.role;
        state = account.state;
        nodeIds = Collections.unmodifiableSet(new TreeSet<>(account.nodeIds));
        features = Collections.unmodifiableSet(new TreeSet<>(account.features));
        loginResetRequired = account.loginResetRequired;
        secondaryResetRequired = account.secondaryResetRequired;
        securityRevision = account.securityRevision;
        loginRevision = account.loginRevision;
    }

    public String getId() { return id; }
    public String getUsername() { return username; }
    public String getDisplayName() { return displayName; }
    public AccountRole getRole() { return role; }
    public AccountState getState() { return state; }
    public Set<String> getNodeIds() { return nodeIds; }
    public Set<String> getFeatures() { return features; }
    public boolean isLoginResetRequired() { return loginResetRequired; }
    public boolean isSecondaryResetRequired() { return secondaryResetRequired; }
    public long getSecurityRevision() { return securityRevision; }
    public long getLoginRevision() { return loginRevision; }
}
