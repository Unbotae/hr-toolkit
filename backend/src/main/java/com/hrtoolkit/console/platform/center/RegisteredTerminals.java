package com.hrtoolkit.console.platform.center;

import com.hrtoolkit.console.platform.accounts.TerminalCancellation;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Owns explicit toolkit PTY closures, never arbitrary processes belonging to an OS user. */
public final class RegisteredTerminals implements TerminalCancellation {
    private final Map<String, Map<String, BooleanSupplier>> accounts = new HashMap<>();

    /** Caller must couple registration to account admission; this registry is not authorization. */
    public synchronized void register(String account, String id, BooleanSupplier closeAndConfirm) {
        Objects.requireNonNull(account, "account");
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(closeAndConfirm, "closeAndConfirm");
        Map<String, BooleanSupplier> sessions = accounts.computeIfAbsent(account, ignored -> new LinkedHashMap<>());
        if (sessions.containsKey(id)) throw new IllegalArgumentException("Terminal already registered");
        sessions.put(id, closeAndConfirm);
    }

    public synchronized void unregister(String account, String id) {
        Map<String, BooleanSupplier> sessions = accounts.get(account);
        if (sessions != null) {
            sessions.remove(id);
            if (sessions.isEmpty()) accounts.remove(account);
        }
    }

    @Override public void cancelForAccount(String account) {
        Map<String, BooleanSupplier> snapshot;
        synchronized (this) {
            Map<String, BooleanSupplier> sessions = accounts.get(account);
            if (sessions == null) return;
            snapshot = new LinkedHashMap<>(sessions);
        }
        boolean unconfirmed = false;
        for (Map.Entry<String, BooleanSupplier> session : snapshot.entrySet()) {
            boolean stopped = false;
            try { stopped = session.getValue().getAsBoolean(); }
            catch (RuntimeException failure) { unconfirmed = true; }
            if (stopped) {
                synchronized (this) {
                    Map<String, BooleanSupplier> current = accounts.get(account);
                    if (current != null && current.get(session.getKey()) == session.getValue())
                        unregister(account, session.getKey());
                }
            } else unconfirmed = true;
        }
        if (unconfirmed) throw new IllegalStateException("Terminal closure has not been confirmed");
    }
}
