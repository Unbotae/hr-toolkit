package com.hrtoolkit.console.platform.accounts;

import java.util.HashSet;
import java.util.Set;

/** Persistence aggregate, not an API response. Only AccountView may cross the API boundary. */
public final class Account {
    final String id;
    final String username;
    final String displayName;
    final AccountRole role;
    AccountState state = AccountState.ACTIVE;
    Set<String> nodeIds;
    Set<String> features;
    AccountCredential login;
    AccountCredential secondary;
    boolean loginResetRequired = true;
    boolean secondaryResetRequired = true;
    boolean terminalsCancelled;
    long revocationGeneration;
    long securityRevision;
    long loginRevision = 1;
    final Set<String> activeTasks = new HashSet<>();

    Account(String id, String username, AccountRole role, AccountCredential login,
            Set<String> nodes, Set<String> features) {
        this(id, username, username, role, login, nodes, features);
    }

    Account(String id, String username, String displayName, AccountRole role, AccountCredential login,
            Set<String> nodes, Set<String> features) {
        this.id = id;
        this.username = username;
        this.displayName = displayName;
        this.role = role;
        this.login = login;
        this.nodeIds = new HashSet<>(nodes);
        this.features = new HashSet<>(features);
    }

    Account copy() {
        Account result = new Account(id, username, displayName, role, login, nodeIds, features);
        result.state = state;
        result.secondary = secondary;
        result.loginResetRequired = loginResetRequired;
        result.secondaryResetRequired = secondaryResetRequired;
        result.terminalsCancelled = terminalsCancelled;
        result.revocationGeneration = revocationGeneration;
        result.securityRevision = securityRevision;
        result.loginRevision = loginRevision;
        result.activeTasks.addAll(activeTasks);
        return result;
    }
}
