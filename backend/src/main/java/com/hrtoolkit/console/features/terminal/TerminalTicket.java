package com.hrtoolkit.console.features.terminal;

import java.time.Instant;

public final class TerminalTicket {
    private final String ticket;
    private final Instant expiresAt;
    public TerminalTicket(String ticket, Instant expiresAt) { this.ticket = ticket; this.expiresAt = expiresAt; }
    public String getTicket() { return ticket; }
    public String getExpiresAt() { return expiresAt.toString(); }
}
