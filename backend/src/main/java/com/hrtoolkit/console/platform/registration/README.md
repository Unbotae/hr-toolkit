# Durable Node Registration

Pure Java 8 center-side foundation; no TLS implementation, HTTP routes, discovery, OS-password
configuration, existing-node auto-enrollment, transport lease or task execution is included.
The service borrows `ToolkitDatabase`; its caller owns database lifecycle.

## Security Boundary

**TLS is mandatory.** Nodes must validate and pin the center's server certificate before sending
an invitation code or bearer credential. These are authentication secrets, not encryption; this API
is unsafe over plaintext HTTP. Never log them or place them in URLs, inventory, audit payloads,
configuration fixtures or exception messages. No client-certificate authentication is claimed here.

Only a previously authenticated/authorized center administrator may call `createInvitation`,
`listInventory` or `revoke`. Enforce that in the future HTTP adapter, not from caller-provided actor IDs.
`pair` accepts only a center-created invitation. Unknown IDs never create records. The service does
not accept a node-selected credential, system username/password or an arbitrary existing node.
Pairing endpoints still need transport-level request limits and rate limiting.

Every invitation code and credential contains 32 SecureRandom bytes (256 bits), encoded as 43
unpadded URL-safe Base64 characters. Only SHA-256 digests reach JDBC; digest inputs are separated
by purpose/version and node ID, and comparison uses `MessageDigest.isEqual`. These are high-entropy
random bearer secrets, not human passwords, so password-stretching algorithms are not required.

Authentication checks the committed credential and lifecycle on each call, without a cache. A
successful result is only a point-in-time check, not a lease or continuing authorization. Revocation
rejects subsequent checks and clears both stored hashes. Closing existing connections, cancelling
work and invalidating transport leases remains the responsibility of the future transport adapter.

## Public API

```java
NodeRegistrationService service = new NodeRegistrationService(database);
// Testable/trusted clock: new NodeRegistrationService(database, () -> injectedInstant)
Invitation invitation = service.createInvitation("HR node", Duration.ofMinutes(5));
NodeCredential paired = service.pair(invitation.getNodeId(), invitation.getCode());
boolean accepted = service.authenticate(paired.getNodeId(), paired.getCredential());
List<NodeInventoryEntry> inventory = service.listInventory();
boolean newlyRevoked = service.revoke(paired.getNodeId());
```

- Constructors accept `ToolkitDatabase`, optionally a thread-safe `Supplier<Instant>`; default is
  `Instant::now`. UTC timestamps retain nanoseconds for exact expiry boundaries.
- `createInvitation(String name, Duration ttl)` atomically inserts a new UUID-keyed `nodes` row and
  enrollment. Name is trimmed and must contain 1-300 characters; TTL must be positive and representable.
  Returns `Invitation.getNodeId()`, `getCode()` and `getExpiresAt()` only at creation.
- `pair(String nodeId, String code)` locks the enrollment with `SELECT ... FOR UPDATE`, then checks
  PENDING state, current time strictly before expiry, and the digest. The code is consumed and its
  digest erased in the same transaction that stores the new credential digest and PAIRED state.
  Returns `NodeCredential.getNodeId()` and `getCredential()` **only once**, after commit.
- Wrong, missing, expired, replayed, or revoked invitations raise the same non-secret
  `SecurityException`. Wrong attempts do not consume a valid invitation.
- `authenticate(String nodeId, String token)` returns false for invalid/missing tokens or IDs and
  pending/revoked nodes. It locks the same row, so it serializes with pairing and revocation.
  Authentication deliberately never records a heartbeat: file/status requests cannot extend online state.
- `recordHeartbeat(String nodeId)` is only for the dedicated, trusted heartbeat request handler,
  **after authenticating that same request over verified/pinned TLS**. The ID is not proof of identity;
  calling this method alone is not authentication. It locks and rechecks PAIRED state, returning false
  for unknown/pending/revoked nodes, including revocation between authentication and heartbeat recording.
  Returns true for a still-paired node. It overwrites one nullable `last_seen_at` only if injected time
  is newer; duplicate/backward timestamps are no-op successes. Storage is bounded to one field per node,
  not a heartbeat event log. No polling, background collector, hardware probe or task lease is introduced.
- `revoke(String nodeId)` locks and transitions PENDING/PAIRED to REVOKED, retaining the inventory
  row. Returns true only for a newly applied revocation; unknown/already revoked returns false.
  There is no reactivation method. Repeated revocation preserves the original revocation timestamp.
- `listInventory()` returns a deterministic, immutable list of immutable `NodeInventoryEntry` values:
  `getNodeId()`, `getName()`, `getLifecycle()`, `getCreatedAt()`, `getInvitationExpiresAt()`,
  `getPairedAt()`, `getRevokedAt()`, `getLastSeenAt()`. `NodeLifecycle` is PENDING/PAIRED/REVOKED. No secret or hash fields.
  An expired but unused invitation remains PENDING; its expiry is visible and pairing fails.
  `isOnline(Instant at)` is a pure snapshot projection: PAIRED, non-null lastSeenAt, and
  `0 <= at - lastSeenAt < 30 seconds`. Exactly 30 seconds, future timestamps, pending and revoked all
  return false. Pairing alone is never ONLINE. Revocation preserves the historical lastSeenAt but
  forces the projection offline. The main UI/directory adapter must compute this from a fresh snapshot;
  neither an ONLINE lifecycle value nor a persistent online boolean is stored.
- JDBC errors propagate as `SQLException`; DML is rolled back. Input name/TTL errors raise
  `IllegalArgumentException`. No changes are silently reset or repaired.

If the pairing response is lost **after commit**, retrying the same code fails: the center cannot
retrieve the credential. The administrator must revoke that enrollment and explicitly create a new
invitation/node identity. Do not silently reissue credentials or enroll from a failed authentication.

## Schema

Only one enrollment table is added to the approved pre-release schema V1 (no version increment):

`node_enrollments`: `node_id VARCHAR(128)` PK + restrictive FK to `nodes(id)`;
`enrollment_state VARCHAR(16)`; nullable `invitation_hash BINARY(32)` and `credential_hash BINARY(32)`;
required `created_at`, `invitation_expires_at`; nullable `paired_at`, `revoked_at`, `last_seen_at`.
All enrollment timestamps are `TIMESTAMP(9) WITH TIME ZONE`.

Checks enforce expiry after creation and consistent fields for PENDING/PAIRED/REVOKED. No plaintext
secret column exists. Pairing, authentication and revocation serialize per node in database
transactions, not JVM-only locks. Nodes without an enrollment row cannot pair or authenticate.

Separately authorized account coordination adds
`accounts.security_revision BIGINT DEFAULT 0 NOT NULL CHECK(security_revision >= 0)`.
Account service owns revision increments and per-window unlock semantics.

The pre-release V1 fingerprint changes. Previously initialized files with another V1 fingerprint
remain fail-closed; no existing file is deleted/reset/rebuilt or silently migrated by this change.

## Verification

From the project root, use the shared build mutex; never run raw concurrent Maven/target cleanup:

```powershell
./tools/test-java-serialized.ps1 -Tests 'NodeRegistrationServiceTest,ToolkitDatabaseTest' -JavaHome 'E:/hr-toolkit-lab/build-tools/jdk8-tmp/jdk8u504-b01'
```

Current build coordination requires the serialized wrapper only; do not bypass it with raw Maven,
even though an earlier test-only isolation POM is retained from the original pairing verification.

Heartbeat verification on actual Java 1.8.0_504 via the serialized wrapper: registration 13 tests
plus store 19 tests, 32 total, zero failures/errors/skips. The three new heartbeat tests were first
observed RED against unimplemented methods, then GREEN against persistent field updates and projection.

Tests use only local temporary databases and runtime-generated secrets. Coverage includes wrong,
expired and replayed codes; exact nanosecond TTL; lock-wait expiry; durable invitation/credential
reopen; ten-way pairing across service/database handles; revocation; SQL rollback; durable monotonic
heartbeat, no authentication-driven heartbeat, never-heartbeated paired state, exact 30-second online
boundary, pending/revoked heartbeat rejection; and absence of
plaintext codes/credentials in a full SQL dump and the closed database file. Transport/TLS/HTTP and
business cancellation are deliberately not claimed as tested by this package.
