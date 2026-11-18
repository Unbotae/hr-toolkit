package com.hrtoolkit.console.platform.accounts;

import com.hrtoolkit.console.features.initialization.SecretHasher;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/** Domain foundation only: callers supply authenticated identities, never browser actor IDs. */
public final class AccountService {
    /** Server-owned login proof. Never deserialize or construct this value from browser input. */
    public static final class SessionAuthorization {
        private final AccountService issuer;
        private final String accountId;
        private final long loginRevision;
        private final Set<String> features;

        private SessionAuthorization(AccountService issuer, String accountId, long loginRevision, Set<String> features) {
            this.issuer = issuer;
            this.accountId = accountId;
            this.loginRevision = loginRevision;
            this.features = Collections.unmodifiableSet(new TreeSet<>(features));
        }
        public String getAccountId() { return accountId; }
        public long getLoginRevision() { return loginRevision; }
        public Set<String> getFeatures() { return features; }
    }

    private final AccountRepository repository;
    private final SecretHasher hasher;
    private final TerminalCancellation terminals;

    public AccountService(AccountRepository repository, SecretHasher hasher, TerminalCancellation terminals) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.hasher = Objects.requireNonNull(hasher, "hasher");
        this.terminals = Objects.requireNonNull(terminals, "terminals");
    }

    /** Initialization-only entry point. Must never be exposed as operator/account CRUD. */
    public AccountView initializeAdministrator(String username, String initialPassword) {
        String name = normalizeUsername(username);
        AccountCredential secret = hashLogin(initialPassword);
        return repository.transact(tx -> {
            if (tx.hasAdministrator()) throw new IllegalArgumentException("Administrator already initialized");
            Account account = new Account(UUID.randomUUID().toString(), name, AccountRole.ADMINISTRATOR,
                    secret, Collections.emptySet(), Collections.emptySet());
            tx.insert(account);
            return new AccountView(account);
        });
    }

    /** There is intentionally no role parameter; this API can only create operators. */
    public AccountView createOperator(String actorId, String username, String initialPassword,
                                      Set<String> nodeIds, Set<String> features) {
        return createOperator(actorId, username, normalizeUsername(username), initialPassword, nodeIds, features);
    }

    public AccountView createOperator(String actorId, String username, String displayName, String initialPassword,
                                      Set<String> nodeIds, Set<String> features) {
        String name = normalizeUsername(username);
        String label = displayName == null || displayName.trim().isEmpty() ? name : displayName.trim();
        if (label.length() > 300) throw new IllegalArgumentException("Display name exceeds 300 characters");
        Set<String> nodes = validateNodes(nodeIds);
        Set<String> grants = validateFeatures(features);
        AccountCredential secret = hashLogin(initialPassword);
        return repository.transact(tx -> {
            requireManager(tx, actorId);
            Account account = new Account(UUID.randomUUID().toString(), name, label, AccountRole.OPERATOR, secret, nodes, grants);
            tx.insert(account);
            return new AccountView(account);
        });
    }

    /** Internal snapshot lookup, not a permission-checked HTTP read endpoint. */
    public AccountView get(String accountId) {
        return repository.transact(tx -> new AccountView(require(tx, accountId)));
    }

    public List<AccountView> listAccounts(String actorId) {
        return repository.transact(tx -> {
            requireManager(tx, actorId);
            List<AccountView> result = new ArrayList<>();
            tx.listAll().stream().sorted(Comparator.comparing(a -> a.username))
                    .forEach(a -> result.add(new AccountView(a)));
            return Collections.unmodifiableList(result);
        });
    }

    public AccountView replaceGrants(String actorId, String accountId, Set<String> nodeIds, Set<String> features) {
        Set<String> nodes = validateNodes(nodeIds);
        Set<String> grants = validateFeatures(features);
        return repository.transact(tx -> {
            requireManager(tx, actorId);
            Account account = managedOperator(tx, accountId);
            requireEditable(account);
            if (!account.nodeIds.equals(nodes)) advanceSecurityRevision(account);
            account.nodeIds = nodes;
            account.features = grants;
            tx.save(account);
            return new AccountView(account);
        });
    }

    /**
     * Returns identity and login revision from the SAME password-proof transaction.
     * Session publishers must use this snapshot, not combine its ID with a later get().
     * Login does not issue/revoke device sessions; multiple callers may authenticate independently.
     */
    public AccountView authenticate(String username, String password) {
        String name = normalizeUsername(username);
        return repository.transact(tx -> {
            Account account = tx.findByUsername(name);
            if (account == null || account.state != AccountState.ACTIVE || !matches(password, account.login))
                throw new SecurityException("Invalid credentials or inactive account");
            return new AccountView(account);
        });
    }

    /** Uses the immutable result of the password-proof transaction, never a later account read. */
    public SessionAuthorization authenticateForSession(String username, String password) {
        AccountView proof = authenticate(username, password);
        return new SessionAuthorization(this, proof.getId(), proof.getLoginRevision(), proof.getFeatures());
    }

    /** Live login/lifecycle check; onboarding sessions remain valid while setup is pending. */
    public boolean isSessionCurrent(SessionAuthorization authorization) {
        if (!issuedHere(authorization)) return false;
        return repository.transact(tx -> current(tx.findById(authorization.accountId), authorization));
    }

    /** Trusted self-change callback only. The committed revision must be this proof's immediate successor. */
    public SessionAuthorization refreshSessionAuthorization(SessionAuthorization original, long committedRevision) {
        if (!issuedHere(original) || original.loginRevision == Long.MAX_VALUE
                || committedRevision != original.loginRevision + 1) throw new SecurityException("Stale session revision");
        return repository.transact(tx -> {
            Account account = tx.findById(original.accountId);
            if (account == null || account.state != AccountState.ACTIVE || account.loginRevision != committedRevision)
                throw new SecurityException("Stale session revision");
            return new SessionAuthorization(this, original.accountId, committedRevision, original.features);
        });
    }

    public void changeLoginPassword(String accountId, String currentPassword, String newPassword) {
        changeLoginPasswordAndGetRevision(accountId, currentPassword, newPassword);
    }

    /** Returns this change's committed revision, never a later re-read that may include another reset. */
    public long changeLoginPasswordAndGetRevision(String accountId, String currentPassword, String newPassword) {
        AccountCredential secret = hashLogin(newPassword);
        return repository.transact(tx -> {
            Account account = requireActive(tx, accountId);
            if (!matches(currentPassword, account.login)) throw new SecurityException("Invalid credentials");
            if (matches(newPassword, account.login)) throw new IllegalArgumentException("Login password must change");
            account.login = secret;
            account.loginResetRequired = false;
            account.loginRevision = Math.addExact(account.loginRevision, 1);
            advanceSecurityRevision(account);
            tx.save(account);
            return account.loginRevision;
        });
    }

    /** Self-service only: proof of current login password, and only when secondary setup is due. */
    public void setSecondaryPassword(String accountId, String loginPassword, String secondaryPassword) {
        if (secondaryPassword == null || secondaryPassword.isEmpty()) throw new IllegalArgumentException("Secondary secret required");
        AccountCredential secret = AccountCredential.from(hasher.hash(secondaryPassword));
        repository.transact(tx -> {
            Account account = requireActive(tx, accountId);
            if (!matches(loginPassword, account.login)) throw new SecurityException("Invalid credentials");
            if (account.loginResetRequired || !account.secondaryResetRequired)
                throw new IllegalStateException("Change login first; secondary setup must be required");
            account.secondary = secret;
            account.secondaryResetRequired = false;
            advanceSecurityRevision(account);
            tx.save(account);
            return null;
        });
    }

    /** Verifies proof only; deliberately creates no global/per-account unlocked flag. */
    public boolean verifySecondary(String accountId, String secret) {
        return repository.transact(tx -> {
            Account account = tx.findById(accountId);
            return ready(account) && matches(secret, account.secondary);
        });
    }

    public void resetLoginPassword(String actorId, String accountId, String temporaryPassword) {
        AccountCredential secret = hashLogin(temporaryPassword);
        repository.transact(tx -> {
            requireManager(tx, actorId);
            Account account = managedOperator(tx, accountId);
            requireEditable(account);
            account.login = secret;
            account.loginResetRequired = true;
            account.loginRevision = Math.addExact(account.loginRevision, 1);
            advanceSecurityRevision(account);
            tx.save(account);
            return null;
        });
    }

    public void resetSecondaryPassword(String actorId, String accountId) {
        repository.transact(tx -> {
            requireManager(tx, actorId);
            Account account = managedOperator(tx, accountId);
            requireEditable(account);
            account.secondary = null;
            account.secondaryResetRequired = true;
            advanceSecurityRevision(account);
            tx.save(account);
            return null;
        });
    }

    public boolean canManage(String accountId) {
        return repository.transact(tx -> {
            Account account = tx.findById(accountId);
            return ready(account) && account.role == AccountRole.ADMINISTRATOR;
        });
    }

    public boolean canUseLinuxReference(String accountId) {
        return repository.transact(tx -> {
            Account account = tx.findById(accountId);
            return ready(account) && account.role == AccountRole.OPERATOR;
        });
    }

    /** Current-state helper for trusted non-browser callers; never a login-snapshot fallback. */
    public boolean canPerformBusiness(String accountId, String nodeId, String feature) {
        return repository.transact(tx -> permitted(tx.findById(accountId), nodeId, feature));
    }

    /** Browser callers must obtain this proof from a currently validated CenterSessionService.Session. */
    public boolean canPerformBusiness(SessionAuthorization authorization, String nodeId, String feature) {
        if (!issuedHere(authorization)) return false;
        return repository.transact(tx -> permitted(tx.findById(authorization.accountId), authorization, nodeId, feature));
    }

    public boolean canManage(SessionAuthorization authorization) {
        if (!issuedHere(authorization)) return false;
        return repository.transact(tx -> {
            Account account = tx.findById(authorization.accountId);
            return current(account, authorization) && ready(account) && account.role == AccountRole.ADMINISTRATOR;
        });
    }

    /**
     * Current-state admission for trusted non-browser callers. Registers a NON-terminal task
     * atomically with current stored grants; browser callers MUST use the typed overload.
     * Scheduler must use atomic admission
     * instead of a canPerformBusiness/read-then-start sequence, and call completeTask only
     * after safe completion. Dispatch/outbox and crash recovery are not implemented here.
     */
    public void admitTask(String accountId, String nodeId, String feature, String taskId) {
        requireIdentifier(taskId);
        repository.transact(tx -> {
            Account account = require(tx, accountId);
            if (!permitted(account, nodeId, feature)) throw new SecurityException("Business action denied");
            registerTask(tx, account, taskId);
            return null;
        });
    }

    /** Atomically authorizes and registers non-terminal task membership for this login. */
    public void admitTask(SessionAuthorization authorization, String nodeId, String feature, String taskId) {
        requireIdentifier(taskId);
        withTaskAdmission(authorization, nodeId, feature, (tx, register) -> {
            register.accept(taskId);
            return null;
        });
    }

    /**
     * Runs trusted admission work after checking the login proof and live account policy.
     * Callers validate session, idle timeout and CSRF first. Registration is optional for
     * idempotent lookups. Use the session and registration only in this callback on this thread.
     */
    public <T> T withTaskAdmission(SessionAuthorization authorization, String nodeId, String feature,
                                   BiFunction<AccountRepository.Session, Consumer<String>, T> work) {
        return withTaskAdmission(authorization, nodeId, feature, null, work);
    }

    /** For proof-gated admission, verifies the proof's account security revision under the account lock. */
    public <T> T withTaskAdmission(SessionAuthorization authorization, String nodeId, String feature,
                                   Long expectedSecurityRevision,
                                   BiFunction<AccountRepository.Session, Consumer<String>, T> work) {
        return withTaskAdmission(authorization, nodeId, feature, null, expectedSecurityRevision, work);
    }

    public <T> T withTaskAdmission(SessionAuthorization authorization, String nodeId, String feature,
                                   String additionalFeature, Long expectedSecurityRevision,
                                   BiFunction<AccountRepository.Session, Consumer<String>, T> work) {
        return withTaskAdmissionForNodes(authorization, Collections.singleton(nodeId), feature, additionalFeature,
                expectedSecurityRevision, work);
    }

    /** Checks all entry-node grants in the same account transaction used to persist the plan. */
    public <T> T withTaskAdmissionForNodes(SessionAuthorization authorization, Collection<String> nodeIds, String feature,
                                           String additionalFeature, Long expectedSecurityRevision,
                                           BiFunction<AccountRepository.Session, Consumer<String>, T> work) {
        Objects.requireNonNull(work, "work");
        List<String> entries = new ArrayList<>(nodeIds);
        if (entries.isEmpty()) throw new IllegalArgumentException("At least one entry node is required");
        return repository.transact(tx -> {
            if (!issuedHere(authorization)) throw new SecurityException("Business action denied");
            Account account = tx.findById(authorization.accountId);
            if (entries.stream().anyMatch(nodeId -> !permitted(account, authorization, nodeId, feature)
                    || (additionalFeature != null && !permitted(account, authorization, nodeId, additionalFeature)))
                    || (expectedSecurityRevision != null && account.securityRevision != expectedSecurityRevision)) {
                throw new SecurityException("Business action denied");
            }

            Thread owner = Thread.currentThread();
            class Registration implements Consumer<String> {
                private boolean open = true;

                @Override public void accept(String taskId) {
                    if (Thread.currentThread() != owner || !open)
                        throw new IllegalStateException("Task admission registration closed");
                    requireIdentifier(taskId);
                    registerTask(tx, account, taskId);
                }
            }
            Registration registration = new Registration();
            try { return work.apply(tx, registration); }
            finally { registration.open = false; }
        });
    }

    private static void registerTask(AccountRepository.Session tx, Account account, String taskId) {
        if (!account.activeTasks.add(taskId)) throw new IllegalArgumentException("Task already registered");
        tx.save(account);
    }

    /** Trusted task-completion callback, not a user command. Duplicate/unknown completions are harmless. */
    public void completeTask(String accountId, String taskId) {
        requireIdentifier(taskId);
        repository.transact(tx -> {
            completeTask(tx, accountId, taskId);
            return null;
        });
    }

    /** Runs trusted completion work with access to settlement in the same account transaction. */
    public <T> T withTaskCompletion(BiFunction<AccountRepository.Session, BiConsumer<String, String>, T> work) {
        Objects.requireNonNull(work, "work");
        return repository.transact(tx -> {
            Thread owner = Thread.currentThread();
            class Completion implements BiConsumer<String, String> {
                private boolean open = true;

                @Override public void accept(String accountId, String taskId) {
                    if (Thread.currentThread() != owner || !open)
                        throw new IllegalStateException("Task completion callback closed");
                    requireIdentifier(taskId);
                    completeTask(tx, accountId, taskId);
                }
            }
            Completion completion = new Completion();
            try { return work.apply(tx, completion); }
            finally { completion.open = false; }
        });
    }

    private static void completeTask(AccountRepository.Session tx, String accountId, String taskId) {
        Account account = require(tx, accountId);
        account.activeTasks.remove(taskId);
        settle(account);
        tx.save(account);
    }

    public AccountView disable(String actorId, String accountId) { return revoke(actorId, accountId, false); }
    public AccountView delete(String actorId, String accountId) { return revoke(actorId, accountId, true); }

    private AccountView revoke(String actorId, String accountId, boolean delete) {
        long generation = repository.transact(tx -> {
            requireManager(tx, actorId);
            Account account = managedOperator(tx, accountId);
            if (account.state == AccountState.DELETED) {
                if (!delete) throw new IllegalStateException("Account deleted");
                return -1L;
            }
            if (!delete && account.state == AccountState.PENDING_DELETE) throw new IllegalStateException("Deletion pending");
            if (!delete && account.state == AccountState.DISABLED) return -1L;
            account.state = delete ? AccountState.PENDING_DELETE : AccountState.PENDING_DISABLE;
            account.terminalsCancelled = false;
            account.revocationGeneration = Math.addExact(account.revocationGeneration, 1);
            // Persisted credential/lifecycle guard: disable -> enable can never revive old proofs.
            account.loginRevision = Math.addExact(account.loginRevision, 1);
            advanceSecurityRevision(account);
            tx.save(account);
            return account.revocationGeneration;
        });
        if (generation >= 0) {
            terminals.cancelForAccount(accountId);
            repository.transact(tx -> {
                Account account = require(tx, accountId);
                if (account.revocationGeneration != generation) return null;
                account.terminalsCancelled = true;
                settle(account);
                tx.save(account);
                return null;
            });
        }
        return get(accountId);
    }

    public AccountView reEnable(String actorId, String accountId) {
        return repository.transact(tx -> {
            requireManager(tx, actorId);
            Account account = managedOperator(tx, accountId);
            if (account.state != AccountState.DISABLED) throw new IllegalStateException("Only disabled accounts can be re-enabled");
            account.state = AccountState.ACTIVE;
            advanceSecurityRevision(account);
            tx.save(account);
            return new AccountView(account);
        });
    }

    private static void settle(Account account) {
        if (!account.terminalsCancelled || !account.activeTasks.isEmpty()) return;
        if (account.state == AccountState.PENDING_DISABLE) account.state = AccountState.DISABLED;
        if (account.state == AccountState.PENDING_DELETE) {
            account.state = AccountState.DELETED;
            account.login = null;
            account.secondary = null;
        }
    }

    private static void advanceSecurityRevision(Account account) {
        account.securityRevision = Math.addExact(account.securityRevision, 1);
    }

    private static boolean ready(Account account) {
        return account != null && account.state == AccountState.ACTIVE
                && !account.loginResetRequired && !account.secondaryResetRequired;
    }

    private static boolean permitted(Account account, String node, String feature) {
        return ready(account) && account.role == AccountRole.OPERATOR && node != null && feature != null
                && AccountFeatureCatalog.operatorFeatures().contains(feature)
                && account.nodeIds.contains(node) && account.features.contains(feature)
                && account.features.containsAll(AccountFeatureCatalog.requiredParents(feature));
    }

    private boolean issuedHere(SessionAuthorization authorization) {
        return authorization != null && authorization.issuer == this;
    }

    private static boolean current(Account account, SessionAuthorization authorization) {
        return account != null && account.state == AccountState.ACTIVE
                && account.loginRevision == authorization.loginRevision;
    }

    private static boolean permitted(Account account, SessionAuthorization authorization, String node, String feature) {
        return current(account, authorization) && ready(account) && account.role == AccountRole.OPERATOR
                && node != null && feature != null && AccountFeatureCatalog.operatorFeatures().contains(feature)
                && account.nodeIds.contains(node) && authorization.features.contains(feature)
                && authorization.features.containsAll(AccountFeatureCatalog.requiredParents(feature));
    }

    public static String normalizeUsername(String username) {
        if (username == null || username.trim().isEmpty()) throw new IllegalArgumentException("Username required");
        return username.trim().toLowerCase(Locale.ROOT);
    }

    private AccountCredential hashLogin(String password) {
        if (password == null || password.length() < 8) throw new IllegalArgumentException("Login password requires at least 8 characters");
        return AccountCredential.from(hasher.hash(password));
    }

    private boolean matches(String value, AccountCredential secret) {
        return secret != null && hasher.matches(value, secret.salt, secret.hash, secret.iterations);
    }

    private static Set<String> validateNodes(Set<String> nodes) {
        Set<String> result = identifiers(nodes);
        if (result.isEmpty()) throw new IllegalArgumentException("At least one node must be assigned");
        return result;
    }

    private static Set<String> validateFeatures(Set<String> features) {
        return AccountFeatureCatalog.validate(features);
    }

    private static Set<String> identifiers(Set<String> values) {
        if (values == null) throw new IllegalArgumentException("Explicit grant selection required");
        Set<String> copy = new HashSet<>(values);
        copy.forEach(AccountService::requireIdentifier);
        return copy;
    }

    private static void requireIdentifier(String value) {
        if (value == null || value.trim().isEmpty() || !value.equals(value.trim())) throw new IllegalArgumentException("Invalid identifier");
    }

    private static Account require(AccountRepository.Session tx, String id) {
        Account account = tx.findById(id);
        if (account == null) throw new IllegalArgumentException("Unknown account");
        return account;
    }

    private static Account requireActive(AccountRepository.Session tx, String id) {
        Account account = require(tx, id);
        if (account.state != AccountState.ACTIVE) throw new SecurityException("Inactive account");
        return account;
    }

    private static void requireManager(AccountRepository.Session tx, String id) {
        Account account = tx.findById(id);
        if (!ready(account) || account.role != AccountRole.ADMINISTRATOR) throw new SecurityException("Management denied");
    }

    private static Account managedOperator(AccountRepository.Session tx, String id) {
        Account account = require(tx, id);
        if (account.role != AccountRole.OPERATOR) throw new IllegalArgumentException("Administrator is not managed by operator API");
        return account;
    }

    private static void requireEditable(Account account) {
        if (account.state != AccountState.ACTIVE && account.state != AccountState.DISABLED)
            throw new IllegalStateException("Account is pending or deleted");
    }
}
