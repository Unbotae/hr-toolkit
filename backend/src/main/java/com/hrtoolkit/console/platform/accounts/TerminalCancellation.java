package com.hrtoolkit.console.platform.accounts;

/**
 * Called immediately after admissions are revoked, outside the repository transaction.
 * Must be idempotent and return only once this account's terminals are confirmed disconnected.
 * Throw on failure; pending lifecycle is retained and the management request can be retried.
 * This hook is not a claim that any real terminal transport has been integrated.
 */
@FunctionalInterface
public interface TerminalCancellation {
    void cancelForAccount(String accountId);
}
