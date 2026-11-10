package com.hrtoolkit.console.platform.accounts;

import java.util.function.Function;
import java.util.List;

/**
 * Trusted persistence port. Each callback must be an isolated, atomic, rollback-on-failure
 * transaction, including admission and task registration. Do not let a Session or Account
 * escape the callback. No nested callbacks. SQL adapters must enforce these semantics using
 * transactions/locking (including absence checks), not a read followed by an unlocked write.
 * Never remove rows or username reservations; never cascade account deletion into history.
 * This interface alone provides no cross-process concurrency guarantee.
 */
public interface AccountRepository {
    <T> T transact(Function<Session, T> work);

    interface Session {
        Account findById(String id);
        Account findByUsername(String normalizedUsername);
        boolean hasAdministrator();
        List<Account> listAll();
        /** Atomically reserves normalized username forever, and enforces one administrator. */
        void insert(Account account);
        void save(Account account);
    }
}
