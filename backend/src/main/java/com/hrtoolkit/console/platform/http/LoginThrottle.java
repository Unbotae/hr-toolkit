package com.hrtoolkit.console.platform.http;

import java.net.InetAddress;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Count failures per connecting peer, without trusting browser-supplied forwarding headers. */
final class LoginThrottle {
    private static final long WINDOW = TimeUnit.SECONDS.toNanos(30);
    private final Map<InetAddress, Attempts> attempts = new LinkedHashMap<>();

    synchronized int remaining(InetAddress peer, long now) {
        Attempts history = attempts.get(peer);
        if (history == null) return 0;
        long elapsed = now - history.lastFailure;
        if (elapsed >= WINDOW) {
            attempts.remove(peer);
            return 0;
        }
        if (history.failures < 5) return 0;
        return (int) TimeUnit.NANOSECONDS.toSeconds(WINDOW - elapsed - 1) + 1;
    }

    synchronized void record(InetAddress peer, boolean success, long now) {
        if (success) {
            attempts.remove(peer);
            return;
        }
        if (attempts.size() >= 4096 && !attempts.containsKey(peer)) {
            attempts.remove(attempts.keySet().iterator().next());
        }
        Attempts history = attempts.computeIfAbsent(peer, k -> new Attempts());
        if (now - history.lastFailure >= WINDOW) history.failures = 0;
        history.lastFailure = now;
        history.failures++;
    }

    private static final class Attempts {
        int failures;
        long lastFailure;
    }
}
