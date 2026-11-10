# Account domain integration contract

This package is a Java 8 domain foundation. Center browser sessions now consume its trusted per-login authorization; durable central dispatch remains separate.
Only `AccountView` is a public response. `Account` and repository sessions are trusted
persistence internals and must never be serialized into a route response.

## APIs

- `AccountService.initializeAdministrator`: initialization-only, unique administrator;
  never expose through operator CRUD. Initialization must then perform login change and
  personal secondary setup before management admission.
- `createOperator(actorId, username, initialPassword, nodeIds, features)`: administrator
  management only; explicit nonempty nodes, explicit possibly empty feature selection,
  login password at least 8 characters. No role argument or implicit grants.
  The overload `(actorId, username, displayName, initialPassword, nodeIds, features)`
  preserves the submitted display name (trimmed, at most 300 characters). The old overload
  defaults display name to the canonical username. Display name is not an identity/unique key.
- `replaceGrants`: independent account-wide node scope and feature selection. Permission
  is their intersection; no per-node feature matrix. Real node existence is an adapter concern.
- `listAccounts(actorId)`: administrator-only sorted immutable list of detached `AccountView`
  values, including tombstones. The repository's `listAll` is a trusted persistence API only.
- `authenticate`, `changeLoginPassword`, `setSecondaryPassword`, `verifySecondary`:
  no device eviction or global unlock state. The first login must change the login password
  before personal secondary setup. Secondary setup requires current login proof and is only
  accepted when setup/reset is due. Routes must derive self-service identity from authentication.
- `resetLoginPassword` and `resetSecondaryPassword`: separate flags and hashes; the
  administrator can clear the secondary hash, never select or read its replacement.
- `canManage`, `canUseLinuxReference`, `canPerformBusiness`: administrators cannot run
  any business action; Linux reference is universal to ready operators and is not a grant.
  Business permission is distinct from node capability verification and window-local risk unlock.
- `admitTask`: checks permission and registers a nonterminal task in ONE transaction.
  `canPerformBusiness` followed by external task creation is not an atomic admission.
  Task IDs must be unique and never reused by the trusted dispatcher.
- `completeTask`: trusted callback only after confirmed safe completion; does not mean
  cancellation was successful or the business work rolled back.
- `disable`, `delete`, `reEnable`: pending states reject all new admissions immediately.
  Final disable/delete waits for registered nonterminal work and confirmed terminal cancellation.
  A throwing cancellation hook leaves pending state; retry the management operation.
  Cancellation generation prevents an old callback confirming a later disable cycle.

Every actor ID must come from a trusted authenticated session, not request JSON. `get` is
an internal snapshot lookup, not a permission-checked listing/read route. No changes to the
existing authentication `Role` or `SessionService` are required by this package.

## Per-login features and live account policy

Production composition shares ONE AccountService instance between account routes, session factory,
unlocks and business admission. `CenterSessionService.accountBacked(accounts,idle,clock)` creates
sessions from `accounts.authenticateForSession(username,password)`. That method wraps the immutable
AccountView returned by the SAME credential-proof transaction, with no subsequent get. Its
`AccountService.SessionAuthorization` has a private constructor, immutable features, account ID,
login revision and private issuer binding. It is not a request or public response DTO. A snapshot
issued by another AccountService is rejected, even if both services wrap the same repository.

After validating the cookie/session/idle state (and CSRF for mutation), browser adapters obtain
`Session.getAuthorization()`. Generic session-only compatibility constructors do not issue this
value; that accessor fails closed for their sessions. Never deserialize features, actor IDs or
revisions supplied by the browser. Bootstrap uses this snapshot for account.features, while
nodeIds, state and reset-required flags remain live. Multiple device sessions keep their own
features; signing in on another device does not revoke earlier devices.

- `canPerformBusiness(SessionAuthorization,nodeId,feature)` checks the snapshot's known feature
  and required parents together with CURRENT readiness, role, node scope and login revision.
- `admitTask(SessionAuthorization,nodeId,feature,taskId)` performs those same checks and registers
  nonterminal account task membership in ONE account repository transaction. The dispatcher still
  owns central task/outbox atomicity, durable dispatch and crash recovery. This API alone does not
  implement them. Project-owned plans independent of account lifecycle remain R4/R6 integration.
- String-ID business helpers intentionally use current persisted grants for trusted non-browser
  callers. They are not a browser fallback and do not reproduce a login feature snapshot.
- Feature-only edits apply on that account's next login and neither advance securityRevision nor
  revoke existing personal unlocks. Node scope changes advance securityRevision and affect
  authorization immediately. Every business action still needs its own capability/risk checks.

## Login proof and lifecycle revision

`AccountView.getLoginRevision()` is a durable credential/lifecycle session guard, initially 1.
Successful login password changes/resets and disable/delete transitions increment it atomically.
Re-enable cannot restore an earlier revision, so an old session or in-flight credential proof
cannot revive after disable -> enable even without eager route-cache revocation. Secondary-only
setup/reset and grant edits do not change loginRevision; current reset flags deny business until
setup, while securityRevision permanently invalidates old personal unlocks. Existing nonterminal
tasks drain and terminal cancellation remains immediate on disable/delete.

`changeLoginPasswordAndGetRevision(accountId,currentPassword,newPassword)` returns THAT change's
exact committed revision, never a later read. The trusted session callback
`refreshSessionAuthorization(original,committedRevision)` accepts only its immediate successor
and only while that exact revision is still current; it retains the ORIGINAL feature set.
`CenterSessionService.refreshLoginRevision` updates only the current device, and other sessions
are invalidated. A later reset or intervening lifecycle transition fails closed. Revision overflow
rolls back credential/lifecycle changes, and JDBC rejects decreasing revisions.

Store owns `accounts.login_revision BIGINT DEFAULT 1 NOT NULL CHECK(login_revision >= 1)` and its
migration. No schema, bootstrap reset or existing database recreation is performed here.

## Historical integration evidence (before the 2026-11-02 snapshot policy)

The remaining dated evidence describes earlier implementation boundaries and test runs; the
contracts above supersede earlier current-grant/recovery semantics.

## Personal window unlock

`AccountView.getSecurityRevision()` is a persisted, server-owned monotonic revision, not
an unlock flag or a value the browser may choose. Login change/reset, secondary setup/reset,
grant replacement, disable/delete admission revocation and re-enable increment it atomically
with the corresponding change. Login and secondary hashes remain independent. Overflow
fails the transaction; JDBC rejects a decreasing revision. Task progress does not advance it.

`platform/center/PersonalUnlockService` is the only new center implementation in this scope:

```java
new PersonalUnlockService(accounts, sessions, ttl, maxTrackedSessions, maxGrants, clock);
Grant issue(accountId, sessionToken, windowId, secondarySecret, authorized);
boolean verify(accountId, sessionToken, windowId, grantSecret, authorized);
```

`authorized` is a trusted `Predicate<String>` supplied for the current action, e.g.
`id -> accounts.canPerformBusiness(id, nodeId, feature)`. It may run multiple times and must
be side-effect-free. A grant is NOT an authorization or a substitute for capability checks.
The returned `Grant` contains a fresh 256-bit random `secret` and fixed `expiresAt`; never
log or persist this sensitive response. It belongs only to its requesting browser window.
The bounded cache stores only grant/session fingerprints, account ID, window ID, revision,
and expiry. Reissuing for one context replaces only that context, not another window/device.

Issuance snapshots the revision before secondary proof and rechecks it before/after cache
publication. Every verification checks exact account/session/window binding, the live session,
current action authorization, account readiness, revision and expiry. Reset then setup with
the same secret still invalidates an old grant. No account-wide or session-wide unlock exists.
No account transaction calls `sessions.find`; no session/repository callback runs while the
unlock cache monitor is held. Verification is point-in-time, NOT atomic with later external
task dispatch. The real dispatcher must still perform atomic account admission.

`cleanupExpired` removes expired grants without touching session idle timers. Requests also
clean expired entries. `revokeSession`, `revokeWindow`, and `revokeAccount` support explicit
logout/window/account cleanup. Limits cover sessions represented in THIS cache, not the
separate session service's session count. Full capacity rejects new contexts instead of
evicting another valid context. Actual logout is always checked even without an explicit
cache cleanup call. No changes to CenterRoutes, CenterHttpServer or CenterSessionService.

Store owner added `security_revision` to the pre-release V1 schema under main's approval.
No existing database was reset, recreated or migrated by this work. A database with an older
V1 fingerprint remains fail-closed; upgrading such a database needs separate coordinated work.

Server-owner coordination updated on 2026-11-01: Copernicus completed displayName HTTP
creation/list/bootstrap integration, wiring the six-argument overload/getDisplayName and
preserving clients that omit displayName through the old five-argument overload. This owner
read back his production route and fresh Java 1.8.0_504 reports at 08:29 +08:00:
CenterHttpServerTest 15 + CenterSessionServiceTest 5 passed, zero failures/errors/skips.
The new real H2 + HTTP test is `createPersistsFrontendDisplayNameAcrossCreateListAndBootstrap`.
Reports are `target/surefire-reports/TEST-com.hrtoolkit.console.platform.center.CenterHttpServerTest.xml`
and `target/surefire-reports/TEST-com.hrtoolkit.console.platform.center.CenterSessionServiceTest.xml`.
Copernicus ran these through the shared serialized build wrapper; this owner verified the
result rather than rerunning it. The base-prefix GET/HEAD behavior remains covered in his
HTTP suite. No route/server/session files were changed by this owner.

Subsequent main-authorized PersonalUnlock HTTP integration is now implemented by Copernicus
and read back by this owner. `CenterRoutes` constructs one PersonalUnlockService with a
30-minute TTL, 2000 tracked sessions and 10000 grants; CenterRuntime needs no additional
unlock composition. The cookie-derived actor/session are used for these legacy-shaped APIs:

- POST `/api/security/unlock` with `{windowId,password}` returns `{unlocked,unlockToken}`.
- GET `/api/security/unlock?windowId=...` checks the `X-Unlock-Token` header.
- POST `/api/security/lock` with `{windowId}` revokes only the current window.

Eligibility rejects administrators and read-only/zero-feature operators. It intersects
assigned nodes with the trusted node directory and features with 20 explicit risk keys,
then calls `accounts.canPerformBusiness`. This is proof eligibility only, not authorization
for a later particular business action. Logout/relogin revoke the session's grants;
credential and authorization changes/disable/delete revoke account grants. The durable
security revision remains an independent guard against reset/setup races.

Read-back evidence: Java 1.8.0_504, CenterHttpServerTest 20 + CenterSessionServiceTest 5 +
PersonalUnlockServiceTest 12 = 37 tests, zero failures/errors/skips. Reports under
`target/center-http-verification/surefire-reports` were written at 2026-11-01 08:35:12 and
08:35:52 +08:00. Copernicus ran this isolated-output verification under the same named build
mutex and is separately rerunning the shared helper snapshot; that later result is pending
at this handoff. These overlapping suite counts must not be summed with the 46-test domain
suite as if they were distinct tests. Browser/end-to-end acceptance remains separate.

## Password setup and forgotten passwords

First login changes the login password, then sets the personal secondary password. Ordinary
accounts contact the project manager for separate login/secondary resets. There are no safety
questions, recovery tokens, universal passwords or local-reset bypasses in center mode.
Administrator cannot be targeted by either operator reset API. Normal authenticated self password
change remains available. Lost Administrator credentials require maintenance staff to explicitly
clear the complete center and initialize a new center and node trust; no account API does this.
Bootstrap credentials initialize an absent account database only. A changed or missing bootstrap
file on restart never resets an existing Administrator or database. The controlled HR systems,
business databases and DMP files are outside center reinitialization.

The center LoginPage receives explicit runtimeRole and displays password-help text without
rendering the legacy LoginPasswordRecovery or invoking its APIs. Legacy single-host mode keeps
its existing recovery compatibility until business migration.

## Feature catalog

`AccountFeatureCatalog.operatorFeatures()` is the single grant catalog, using existing
`CapabilityKey.value()` strings except `settings.write`, plus `redis.restart`, `db.debug`,
and `db.relations`. Unknown keys and `linux.reference` are rejected.

- `logs.cleanup.app` requires explicitly selected `logs.read`.
- `logs.cleanup.tomcat` requires explicitly selected `logs.read`.
- `db.restore.table` requires explicitly selected `db.backup.mode`.

No parent is silently added. Zero features is valid. Node capability support is not inferred
from being present in this catalog. Settings remain administrator management.

## Repository contract

`AccountRepository.transact(Function<Session,T>)` must be isolated, atomic, rollback-on-failure,
and cover reads, absent-name checks, unique administrator creation, grants, task membership,
and lifecycle changes together. No nested transactions; sessions/aggregates must not escape.
The in-memory implementation is TEST ONLY and gives no process or durability guarantee.

SQL adapter contract coordinated with platform/store:

- Use `ToolkitDatabase.transaction` and lock singleton `account_registry_lock` row 1 with
  `SELECT ... FOR UPDATE` before every callback. Cooperating adapters share this DB lock;
  arbitrary external SQL writers are outside this protocol.
- Accounts preserve immutable IDs, canonical `trim().toLowerCase(Locale.ROOT)` usernames,
  permanent unique username reservations, unique administrator slot, role/lifecycle,
  independent reset flags, terminal confirmation and revocation generation.
- Store only salted login/secondary hash tuples, never clear passwords. Validate restored
  tuples in the accounts package; keep their fields package-private and out of `AccountView`.
  `AccountCredential` restores the existing hasher's 16-byte salt / 32-byte hash with
  120000..1000000 iterations; unsupported/corrupt tuples fail closed without echoing values.
- `account_node_grants` and `account_feature_grants` are independent per-account sets.
- `account_active_tasks(account_id,task_id)` tracks nonterminal membership, not business
  history. Account deletion is soft, clears credentials, and must not cascade into history.
- No schema creation, migrations, bootstrap edits, routes, or fake scheduler/session wiring
  belongs in this package. Dispatch/outbox atomicity, recovery of unfinished tasks after a
  crash, real terminal transport, per-window unlock and full audit integration remain separate.

`JdbcAccountRepository(ToolkitDatabase)` implements this contract. Node assignment must
reference an existing non-deleted `nodes` row when inserting or changing scope. Retiring
a previously assigned node does not prevent lifecycle updates or completion of existing work.
SQL errors report only a SQLState, not query text, bound credentials, or a JDBC exception
message. Sessions fail after their callback ends; nested account transactions are rejected.

## Verification

Latest account + personal-unlock + display-name verification: 46 tests passed, 0
failures/errors/skips on actual Temurin Java 1.8.0_504. Independent source compilation and
reports: `target/personal-unlock-java8` and
`target/personal-unlock-java8-reports/TEST-junit-jupiter.xml`.
This includes the deterministic concurrent reset-during-proof case, two windows/two sessions,
account mismatch, expiry, bounded cache, logout/disable/re-enable, reset then same-secret
setup, callback-time reset, revision durability and display-name database reopen.

Fresh serialized verification completed 2026-11-01 08:26 +08:00, exit 0, through
`tools/test-java-serialized.ps1` with the five test classes listed below:
AccountServiceTest 19 + AccountFeatureCatalogTest 3 + AccountCredentialTest 1 +
JdbcAccountRepositoryTest 11 + PersonalUnlockServiceTest 12 = 46 tests;
0 failures, 0 errors, 0 skipped, all reports identify Java 1.8.0_504.
Current evidence is in `target/surefire-reports/TEST-com.hrtoolkit.console.platform.accounts.*.xml`
and `target/surefire-reports/TEST-com.hrtoolkit.console.platform.center.PersonalUnlockServiceTest.xml`.
The mutex was released normally. This supersedes the earlier blocked shared-build attempts
as the account/unlock verification result; it is still NOT a whole-project or browser acceptance.
Production accounts/PersonalUnlock sources contain no TODO/FIXME/unsupported-operation stubs.

The serialized wrapper previously passed all 44 tests before the display-name addition.
Its subsequent display-only attempt was blocked during test compilation by unfinished
`NodeConnectorTest`, not counted as a pass. No deadlocked account/Surefire JVM remained;
the 44-test run returned exit 0 and released the mutex. Do not infer a whole-project baseline.

Verified locally on 2026-11-01 using Temurin 1.8.0_504 and independent output directory:
30 tests passed, 0 failures/errors/skips. `JdbcAccountRepository` bytecode major version 52.
Evidence: `target/accounts-final-java8-reports/TEST-junit-jupiter.xml`.
RED evidence observed before fixes: absent domain/adapter APIs; three canonical-feature and
stale-cancellation assertion failures; weak restored tuple and retired-node lifecycle failures;
then the null-feature validation failure. The original 14-test domain baseline also passed
under Maven/Java 8 before later additions.

The last ordinary Maven retry was not an accepted complete baseline: other in-progress
center tests and concurrently changed shared inner classes blocked compilation. No other
agent's tests were removed or changed. Use the serialized wrapper below for the next shared run.

Tests are in the matching `platform/accounts` test package. Use the shared build mutex
wrapper; never run raw Maven or clean shared target directories while agents are working:

```powershell
& ./tools/test-java-serialized.ps1 -Tests 'AccountServiceTest,AccountFeatureCatalogTest,AccountCredentialTest,JdbcAccountRepositoryTest,PersonalUnlockServiceTest' -JavaHome 'E:/hr-toolkit-lab/build-tools/jdk8-tmp/jdk8u504-b01'
```

In a shared worktree, Maven compiles other agents' tests too. If their RED state blocks
compilation, account tests can be compiled separately with Java 8 `javac`, the existing
SecretHasher/CapabilityKey/store sources, and JUnit Platform Console 1.11.3, AssertJ
3.26.3, Jackson 2.17.3, and H2 2.2.224 on the classpath. Such isolated checks prove only
this package's domain/JDBC behavior, not application integration or Linux business execution.

Independent account/unlock command used for final verification (no shared classes cleanup):

```powershell
$jdk = 'E:/hr-toolkit-lab/build-tools/jdk8-tmp/jdk8u504-b01'
$repository = Join-Path $env:USERPROFILE '.m2/repository'
$jars = @(
    "$repository/org/assertj/assertj-core/3.26.3/*.jar",
    "$repository/com/fasterxml/jackson/core/*/2.17.3/*.jar",
    "$repository/org/junit/platform/junit-platform-console-standalone/1.11.3/*.jar",
    "$repository/com/h2database/h2/2.2.224/*.jar"
)
$cp = (Get-ChildItem $jars | ForEach-Object FullName) -join ';'
$sources = @(Get-ChildItem backend/src/main/java/com/hrtoolkit/console/platform/accounts/*.java,
    backend/src/main/java/com/hrtoolkit/console/platform/store/*.java,
    backend/src/test/java/com/hrtoolkit/console/platform/accounts/*.java | ForEach-Object FullName)
$sources += @('backend/src/main/java/com/hrtoolkit/console/features/initialization/SecretHasher.java',
    'backend/src/main/java/com/hrtoolkit/console/platform/capability/CapabilityKey.java',
    'backend/src/main/java/com/hrtoolkit/console/platform/center/CenterSessionService.java',
    'backend/src/main/java/com/hrtoolkit/console/platform/center/PersonalUnlockService.java',
    'backend/src/test/java/com/hrtoolkit/console/platform/center/PersonalUnlockServiceTest.java')
New-Item -ItemType Directory -Force target/personal-unlock-java8 | Out-Null
& "$jdk/bin/javac.exe" -encoding UTF-8 -source 8 -target 8 -cp $cp -d target/personal-unlock-java8 $sources
if ($LASTEXITCODE -ne 0) { throw 'Account compilation failed' }
& "$jdk/bin/java.exe" -cp "target/personal-unlock-java8;$cp" org.junit.platform.console.ConsoleLauncher execute --select-package com.hrtoolkit.console.platform.accounts --select-class com.hrtoolkit.console.platform.center.PersonalUnlockServiceTest --details summary --disable-ansi-colors --reports-dir target/personal-unlock-java8-reports
if ($LASTEXITCODE -ne 0) { throw 'Account tests failed' }
```
