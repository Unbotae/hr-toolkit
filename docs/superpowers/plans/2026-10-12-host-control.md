# EHR Host Control Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** Expose a stable, audited, non-SSH host-control surface under the existing 21222 workbench without exposing an unrestricted public WebShell.

**Architecture:** Add a host-scoped service layer beside the existing HR-scoped services. A `HostControlPolicy` owns normalized path/service allowlists and capability checks; `HostTaskService` owns task state, logs, locks and cleanup; HTTP routes under `/ops/host/` require the existing login plus secondary unlock and a short-lived host ticket. Existing PTY, file, middleware, execution-record and frontend primitives are reused through narrow interfaces rather than widening every HR server.

**Tech Stack:** Java 8, Netty 4.1, Jackson, pty4j 0.12.10-jdk8, JUnit 5/AssertJ, React/TypeScript/Vite, existing design tokens.

## Global Constraints

- Do not assume root, systemd, fixed paths, fixed ports, or a fixed Linux distribution in reusable code.
- Every write action must revalidate session, CSRF, capability, secondary unlock, normalized target and task lock on the backend.
- Reject path traversal, symlink escape, device files and targets outside configured roots.
- Keep `/ops/hrN/` behavior unchanged; host control is a separate context.
- Do not log passwords, cookies, tokens, registration codes or full connection-string secrets.
- Use TDD: each production change follows a failing test, minimal implementation, passing test and focused commit.

### Task 1: Host policy and ticket contracts

**Files:**
- Create: `backend/src/main/java/com/hrtoolkit/console/features/hostcontrol/HostControlPolicy.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/features/hostcontrol/HostTicketService.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/features/hostcontrol/HostControlPolicyTest.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/features/hostcontrol/HostTicketServiceTest.java`

**Interfaces:**
- `HostControlPolicy.normalizePath(String)` returns an absolute normalized path or throws `IllegalArgumentException`.
- `HostControlPolicy.requireFileRoot(Path, HostAction)` validates action-specific roots and symlink safety.
- `HostTicketService.issue(String username, String windowId, Set<HostAction>, Duration)` returns an opaque ticket.
- `HostTicketService.require(String ticket, String username, String windowId, HostAction)` validates expiry, binding and action.

- [ ] Write failing tests for traversal (`../`), symlink escape, disallowed service unit, expired ticket and window/user mismatch.
- [ ] Run `mvn -pl . -DskipFrontend=true -Dtest=HostControlPolicyTest,HostTicketServiceTest test`; verify the tests fail because classes do not exist.
- [ ] Implement immutable roots/actions, `toRealPath` checks for existing targets, and a random 256-bit ticket store with monotonic expiry.
- [ ] Run the two tests and verify all pass.
- [ ] Commit `feat: add host control policy and tickets`.

### Task 2: Host task state, locks and audited file operations

**Files:**
- Create: `backend/src/main/java/com/hrtoolkit/console/features/hostcontrol/HostTaskService.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/features/hostcontrol/HostFileService.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/features/hostcontrol/HostTaskServiceTest.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/features/hostcontrol/HostFileServiceTest.java`

**Interfaces:**
- `HostTaskService.begin(String kind, String target, String actor)` returns a task id and rejects a conflicting target lock.
- `HostTaskService.append(String id, String line)`, `succeed(String id, Map<String,Object>)`, `fail(String id, String reason)`, `view(String id)`.
- `HostFileService.beginUpload(String name, long size, String sha256, Path destinationRoot, String actor)` returns an upload id.
- `HostFileService.writeChunk(String id, long offset, byte[] bytes)` accepts only the next contiguous offset.
- `HostFileService.complete(String id)` verifies exact size/hash and atomically renames the staged file.

- [ ] Write failing tests for task lock conflicts, failed-task cleanup, out-of-order chunks, size mismatch, hash mismatch and successful atomic rename.
- [ ] Run the focused Maven tests and verify expected failures.
- [ ] Implement task JSONL persistence under the configured work directory and upload staging under a task-specific directory; use `Files.move(..., ATOMIC_MOVE)` with a verified fallback only on the same filesystem.
- [ ] Run focused tests and then the existing file-transfer tests.
- [ ] Commit `feat: add audited host tasks and uploads`.

### Task 3: Host HTTP context and controlled PTY/service routes

**Files:**
- Create: `backend/src/main/java/com/hrtoolkit/console/features/hostcontrol/HostControlService.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/platform/http/ToolkitHttpServer.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/bootstrap/HrToolkitApplication.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/platform/capability/CapabilityKey.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/platform/http/HostControlHttpTest.java`

**Interfaces:**
- `GET /api/host-control/environment` read-only host snapshot.
- `POST /api/host-control/ticket` issues a ticket after existing risk guard and `host.control` capability.
- `GET /api/host-control/files?path=...` lists only allowed roots.
- `POST /api/host-control/uploads/init|{id}/chunk|{id}/complete` uses `HostFileService`.
- `POST /api/host-control/service/{status|start|stop|restart}` accepts only configured unit names.
- `POST /api/host-control/terminal/ticket` and existing websocket path accept only host tickets; no arbitrary path or command query parameter.

- [ ] Write failing HTTP tests proving unauthenticated, missing CSRF, missing ticket, wrong action, path escape and unknown unit are rejected; test that HR-scoped `/api/terminal/ticket` remains unchanged.
- [ ] Run `mvn -DskipFrontend=true -Dtest=HostControlHttpTest test` and verify failures.
- [ ] Implement routes in a focused dispatch helper, inject host services into the application/server, and add `HOST_CONTROL` capability with `NOT_IN_SCOPE` until the host policy is configured.
- [ ] Run the focused test plus the complete backend suite.
- [ ] Commit `feat: expose audited host control context`.

### Task 4: Frontend host-control pages

**Files:**
- Create: `frontend/src/pages/HostControlPage.tsx`
- Create: `frontend/src/pages/host-control.css`
- Modify: `frontend/src/api/client.ts`
- Modify: `frontend/src/app/navigation.ts`
- Modify: `frontend/src/app/AppShell.tsx`
- Test: `frontend/src/pages/HostControlPage.test.tsx`

- [ ] Write failing tests for capability-disabled state, ticket expiry, upload progress/hash failure, service confirmation and terminal disconnect.
- [ ] Run `npm test -- --run frontend/src/pages/HostControlPage.test.tsx` and verify failure.
- [ ] Implement the page using existing `UnlockDialog`, `ToastRegion`, `ExecutionRecords` and design tokens; show stage/log/result states without marketing text.
- [ ] Run focused and full frontend tests, build static assets, and inspect screenshots at 1440x900, 1280x720 and 1024x768.
- [ ] Commit `feat: add host control UI`.

### Task 5: Release and Linux acceptance

**Files:**
- Modify: `deploy/部署说明.txt`
- Modify: `deploy/hr-toolkit.service.example`
- Create: `docs/implementation/2026-10-12-host-control-acceptance.md`

- [ ] Build Java 8 JAR with `tools/build.ps1` and verify JAR contents contain host routes and frontend assets.
- [ ] Run local login, secondary unlock, read-only host check, denied traversal and upload round-trip against an isolated work directory.
- [ ] On an authorized Linux x86_64 staging host, verify service restart affects only the workbench, ticket expiry, PTY disconnect cleanup, file hash and audit record; do not touch EHR production until this evidence passes.
- [ ] Record unverified aarch64/long-duration findings and the exact rollback command.
- [ ] Commit `docs: record host control acceptance`.
