# Embedded Store Contract

Owner boundary: this package and matching tests only; no bootstrap or domain repository integration.
H2 is pinned to 2.2.224 (official version-tagged POM targets Java 8). No native library,
database server, AUTO_SERVER, TCP listener, external process, or system tool is used.

## API

- `new ToolkitDatabase(Path directory)` creates parents and opens `toolkit.mv.db`.
- `Connection openConnection()` returns a caller-owned JDBC connection; close it with try-with-resources.
- `<T> T transaction(SqlWork<T> work)` owns connection, commit and rollback. The callback may throw
  SQLException; SQL exceptions, runtime exceptions and errors roll back DML. Bind all values with
  PreparedStatement. Do not execute DDL, commit, close the connection, change auto-commit, or nest callbacks.
- `int schemaVersion()` returns the last committed version (currently 2).
- `close()` is idempotent. New work is rejected afterwards. Caller-owned connections are not forcibly
  closed; existing transactions may finish. Closing one handle does not shut down other handles.
- `static ToolkitDatabase recover(Path directory)` explicitly retries an incomplete **known** migration.
  This is an operator recovery entry, not something bootstrap should call automatically.

IOException indicates filesystem/initialization lock problems; SQLException indicates engine,
schema or migration problems. Neither path resets, deletes or overwrites an existing database.
Paths containing semicolons or newlines are rejected before creation to prevent JDBC option injection.
Database and initialization-lock symlinks are rejected. The parent directory is canonicalized.
Use an application-owned directory with OS permissions appropriate for sensitive application data;
this foundation does not provide at-rest encryption or defend against a malicious filesystem owner.

Same-JVM concurrent initializers serialize via a sidecar file lock (bounded 10-second wait).
The lock file is retained, not deleted/replaced. H2's native file lock rejects another JVM while the
database is open. This is **not** a multi-process database or a cross-process repository guarantee.
Run upgrades only when no application work is active; application lifecycle exclusion belongs to bootstrap.

## Migration Integrity

`schema_migrations(version PK, name, fingerprint, applied_at)` records committed contiguous versions.
`migration_journal(version PK, name, fingerprint, migration_state, started_at)` records STARTED,
FAILED or APPLIED. Fingerprints cover migration name and ordered DDL, not Java callback bytecode;
all committed migrations, including callbacks, must remain immutable in source control.

H2 persistent DDL **auto-commits**. The migrator durably writes STARTED before replay-safe additive
DDL. It then runs DML, version insertion and APPLIED together in one JDBC transaction. Failure rolls
back that transaction and records FAILED; interruption can leave STARTED. Both block normal startup.
Partially created tables/indexes remain: there is no claim of transactional DDL rollback.

Before recovery, stop application work, back up the closed database and inspect the failure/partial
schema. Recovery replays the exact known idempotent DDL and then the rolled-back DML transaction.
Unknown/newer versions, gaps, changed DDL fingerprints and journal/history inconsistencies are refused,
even by recovery. Never repair by deleting history, dropping existing data, or auto-recreating the file.
Future migrations must separate replay-safe DDL from DML; callbacks must never execute DDL.

## Schema V1

Identifiers and feature/task/account/node keys are VARCHAR(128). Times use TIMESTAMP WITH TIME ZONE.
All references use restrictive foreign keys, never cascading deletion. JSON fields are CLOBs constrained
to JSON objects with unique keys; use `setString` to bind JSON text. Domain validation still belongs to
the consuming service, not JSON syntax checks. JSON, audit and task payloads must never contain plaintext
server/system passwords, tokens or reusable credentials. No system-password field or seeded account exists.

- `nodes`: `id` PK, `display_name` required, `created_at` default now, nullable `deleted_at`.
- `node_settings`: PK `(node_id, revision)`, node FK, positive BIGINT `revision`, `settings_json`,
  required `validated_at`, nullable `validated_by` account FK. Positive unique revisions and JSON shape
  are enforced; revision allocation, semantic validation and stale-write rejection belong to the adapter.
- `accounts`: `id` PK, canonical lowercase trimmed nonempty `username` UNIQUE, optional `display_name`;
  `role` ADMINISTRATOR/OPERATOR (default OPERATOR); `account_state` ACTIVE/PENDING_DISABLE/PENDING_DELETE/
  DISABLED/DELETED (default ACTIVE); `login_password_hash`, `login_salt`, `login_iterations`;
  `secondary_password_hash`, `secondary_salt`, `secondary_iterations`; each hash tuple is either all NULL
  or complete with positive iterations. These are salted password verifiers, not server login credentials.
  `login_reset_required` and `secondary_reset_required` default true; `terminals_cancelled` defaults false;
  nonnegative BIGINT `revocation_generation` defaults 0; generated UNIQUE `administrator_slot` reserves
  the single administrator forever. `created_at` defaults now; `deleted_at` is nullable.
  Trigger forbids physical DELETE, id/username/role changes, clearing a deletion timestamp, or leaving
  DELETED state. Soft-deleted rows permanently reserve usernames. Disable transitions are service-owned.
- `account_node_grants`: PK `(account_id, node_id)`, both FKs.
- `account_feature_grants`: PK `(account_id, feature_id)`, account FK. Features are account-wide;
  node authorization is checked separately. Catalog/dependency validation belongs to account service.
- `account_active_tasks`: PK `(account_id, task_id)`, account FK. Durable aggregate membership; deliberately
  no task FK, so admission can reserve a task before full business metadata exists.
- `account_registry_lock`: singleton `id` PK constrained to 1, seeded row 1. JDBC account adapter must
  `SELECT id FROM account_registry_lock WHERE id = 1 FOR UPDATE` **before every callback**, including
  absence/admission checks, in the same transaction as reads and writes. Never delete the row.
- `tasks`: `id` PK, required node FK, optional account FK, `feature_id`, `task_state`, created/updated times.
- `task_events`: PK `(task_id, event_sequence)`, task FK, positive sequence, `event_type`, `details_json`
  default `{}`, `occurred_at` default now. Sequence allocation/state transitions belong to task service.
- `audit_events`: generated BIGINT `id` PK, optional account/node FKs, `event_type`, `details_json` default
  `{}`, `occurred_at` default now. Do not store secret-bearing raw exception text as audit payloads.
- `scheduled_plans`: `id` PK, required node FK, optional account FK, `feature_id`, `schedule_expression`,
  `zone_id`, `enabled` default false, positive `revision` default 1, `settings_json` default `{}`,
  optional `next_run_at`, `created_at` default now. Schedule syntax/zone validation belongs to scheduler.

Indexes cover node tasks by creation time, node audit by event time, and enabled plans by next run.

## Schema V2

V1's name, SQL and registry-lock initialization callback remain unchanged so existing migration
fingerprints and data remain valid. V2 adds `accounts.login_revision BIGINT DEFAULT 1 NOT NULL`
with `CHECK(login_revision >= 1)`. Existing accounts start at revision 1; subsequent inserts also
default to 1. Login revision changes belong to the account service and JDBC adapter.

The additive `ALTER TABLE ... ADD COLUMN IF NOT EXISTS` is replay-safe for explicit recovery after
H2 commits the DDL but before migration history is recorded. Normal startup still refuses an
incomplete migration. Recovery does not reset an existing revision or recreate accounts, grants,
nodes or the registry-lock row. Reopening a completed V2 store applies no further migration.

## Verification

PowerShell from the project root:

```powershell
./tools/test-java-serialized.ps1 -Tests 'com.hrtoolkit.console.platform.store.*Test' -JavaHome 'E:/hr-toolkit-lab/build-tools/jdk8-tmp/jdk8u504-b01'
```

Tests use only temporary local directories, uncredentialed synthetic accounts, JDBC and a Java subprocess
to check file exclusivity. No online environment, production database, deployment or Git action is used.
The migration regression starts from a real V1-only store, compares every original account/node value
and V1 history/journal value after the production constructor upgrades it, checks grants and revision
constraints, and reopens twice without changing history or resetting an updated BIGINT revision.
An interrupted V2 DDL test verifies refusal on normal startup and explicit recovery without data loss.

When another agent's unfinished tests prevent Maven test compilation, the following isolates store
compilation without changing any other package (dependencies must already exist in the local Maven cache):

```powershell
$jdk = 'E:/hr-toolkit-lab/build-tools/jdk8-tmp/jdk8u504-b01'
$repo = "$HOME/.m2/repository"
$jars = @('org/junit/jupiter/junit-jupiter-api/5.11.3', 'org/assertj/assertj-core/3.26.3', 'org/opentest4j/opentest4j/1.3.0', 'org/apiguardian/apiguardian-api/1.1.2', 'org/junit/platform/junit-platform-commons/1.11.3', 'com/h2database/h2/2.2.224')
$jarFiles = foreach ($jar in $jars) { Get-ChildItem "$repo/$jar/*.jar" | Select-Object -ExpandProperty FullName }
$cp = ($jarFiles -join ';') + ';target/classes'
& "$jdk/bin/javac.exe" -encoding UTF-8 -cp $cp -d target/classes (Get-ChildItem backend/src/main/java/com/hrtoolkit/console/platform/store/*.java | Select-Object -ExpandProperty FullName)
if ($LASTEXITCODE -ne 0) { throw 'Store compilation failed' }
& "$jdk/bin/javac.exe" -encoding UTF-8 -cp $cp -d target/test-classes (Get-ChildItem backend/src/test/java/com/hrtoolkit/console/platform/store/*.java | Select-Object -ExpandProperty FullName)
if ($LASTEXITCODE -ne 0) { throw 'Store test compilation failed' }
$env:JAVA_HOME = $jdk
./tools/apache-maven-3.9.9/bin/mvn.cmd -B '-Dtest=com.hrtoolkit.console.platform.store.*Test' surefire:test
```
