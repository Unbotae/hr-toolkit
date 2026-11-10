package com.hrtoolkit.console.platform.accounts;

import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import java.util.function.Function;

/** Test adapter only: one monitor, copy-on-transaction rollback; no durability or process safety. */
final class InMemoryAccountRepository implements AccountRepository {
    private Map<String, Account> committed = new HashMap<>();
    private boolean transactionOpen;

    @Override public synchronized <T> T transact(Function<Session, T> work) {
        if (transactionOpen) throw new IllegalStateException("Nested transactions unsupported");
        transactionOpen = true;
        Map<String, Account> working = copy(committed);
        try {
            T result = work.apply(new Session() {
                @Override public Account findById(String id) { return working.get(id); }
                @Override public Account findByUsername(String username) {
                    return working.values().stream().filter(a -> a.username.equals(username)).findFirst().orElse(null);
                }
                @Override public boolean hasAdministrator() {
                    return working.values().stream().anyMatch(a -> a.role == AccountRole.ADMINISTRATOR);
                }
                @Override public List<Account> listAll() { return new ArrayList<>(working.values()); }
                @Override public void insert(Account account) {
                    if (working.containsKey(account.id) || findByUsername(account.username) != null
                            || account.role == AccountRole.ADMINISTRATOR && hasAdministrator())
                        throw new IllegalArgumentException("Account identity permanently reserved");
                    working.put(account.id, account.copy());
                }
                @Override public void save(Account account) {
                    Account original = working.get(account.id);
                    if (original == null || !original.username.equals(account.username) || original.role != account.role)
                        throw new IllegalArgumentException("Unknown or changed account identity");
                    working.put(account.id, account.copy());
                }
            });
            committed = copy(working);
            return result;
        } finally { transactionOpen = false; }
    }

    private static Map<String, Account> copy(Map<String, Account> source) {
        Map<String, Account> result = new HashMap<>();
        source.forEach((id, account) -> result.put(id, account.copy()));
        return result;
    }
}
