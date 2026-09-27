# Middleware Control Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a production-oriented middleware control page for Tomcat lifecycle operations and current-application Redis cache clearing.

**Architecture:** A scoped asynchronous operation service owns one active Tomcat operation, exposes durable in-memory progress while the process runs, and writes a final unified execution record. Linux adapters execute verified Tomcat scripts, probe connector/application/frontend stages, tail `catalina.out`, and issue Redis `FLUSHDB` through RESP without an external client.

**Tech Stack:** Java 8, Netty HTTP, Jackson, React 18, TypeScript, Vitest, Testing Library.

## Global Constraints

- Status reads are safe; start, stop, restart, and cache clearing require a valid secondary unlock token and capability.
- Redis may execute only `FLUSHDB` after `AUTH` and `SELECT`; never execute `FLUSHALL`.
- Tomcat controls exist only for verified Tomcat configurations and call scripts below the configured Tomcat home.
- One Tomcat operation may run at a time. Navigation away and back must recover current progress.
- Individual component failure must not make the other component unusable.
- Every operation exposes its log and writes an immutable execution record.

---

### Task 1: Domain state and adapters

**Files:**
- Create: `backend/src/main/java/com/hrtoolkit/console/features/middleware/MiddlewareControlService.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/features/middleware/MiddlewareRuntime.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/features/middleware/MiddlewareControlView.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/features/middleware/MiddlewareControlServiceTest.java`

- [ ] Write tests for independent Tomcat/Redis status, one-operation serialization, stage progress, failure logs, Redis `FLUSHDB`, and execution records.
- [ ] Run the focused test and confirm missing types fail compilation.
- [ ] Implement domain views, operation state, fake-friendly runtime interface, and service orchestration.
- [ ] Implement Linux runtime adapters for script execution, connector probing, application/frontend HTTP probes, `catalina.out` tailing, and RESP cache clearing.
- [ ] Run focused backend tests.

### Task 2: Authenticated HTTP API

**Files:**
- Modify: `backend/src/main/java/com/hrtoolkit/console/bootstrap/HrToolkitApplication.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/platform/http/ToolkitHttpServer.java`
- Modify: `backend/src/test/java/com/hrtoolkit/console/platform/http/ToolkitHttpServerTest.java`

- [ ] Add failing HTTP tests for safe status reads, risk guards, operation start, polling, and cache clearing.
- [ ] Add `/api/middleware`, `/api/middleware/tomcat/{action}`, and `/api/middleware/redis/flush` routes.
- [ ] Wire the service into application startup and close it with the server.
- [ ] Run HTTP and full backend tests.

### Task 3: Middleware workbench UI

**Files:**
- Create: `frontend/src/pages/MiddlewareControlPage.tsx`
- Create: `frontend/src/pages/middleware-control.css`
- Create: `frontend/src/pages/MiddlewareControlPage.test.tsx`
- Modify: `frontend/src/api/client.ts`
- Modify: `frontend/src/app/App.tsx`

- [ ] Add failing component tests for states, action confirmation, polling, progress, logs, disabled reasons, and Redis success.
- [ ] Implement a compact Tomcat workspace above a restrained Redis row, with staged progress and an embedded log panel.
- [ ] Preserve operation state through API polling after route re-entry.
- [ ] Run focused and full frontend tests.

### Task 4: Packaging, browser verification, and records

**Files:**
- Modify: `docs/07-development-plan.md`
- Create: `docs/implementation/2026-09-27-middleware-control-result.md`
- Modify: `D:/CODEXworkspace/服务器运维/HR项目档案/项目总进度与情况.md`

- [ ] Build the frontend and shaded Java 8 JAR.
- [ ] Start the local JAR and verify desktop, compact desktop, and mobile layouts in a real browser.
- [ ] Verify login, unlock, route entry, disabled states, operation progress mock state, and no console/layout errors.
- [ ] Record test counts, package hash, screenshots, limits, and pending Linux/HR3 live verification.
