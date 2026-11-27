package com.hrtoolkit.console.platform.auth;

import java.time.Instant;

public final class Session {
    private final String token;
    private final String csrfToken;
    private final String username;
    private volatile Instant lastAccess;

    Session(String token, String csrfToken, String username, Instant lastAccess) {
        this.token = token;
        this.csrfToken = csrfToken;
        this.username = username;
        this.lastAccess = lastAccess;
    }

    public static Session nodeOperator(String username, String delegatedSession) {
        return new Session(delegatedSession, "", username, Instant.now());
    }

    void touch(Instant instant) { this.lastAccess = instant; }
    Instant getLastAccess() { return lastAccess; }
    public String getToken() { return token; }
    public String getCsrfToken() { return csrfToken; }
    public String getUsername() { return username; }
}
