# Live Log Center Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build the first usable log-center slice with dynamic current-log discovery, bounded incremental reads, local markers and search, exact downloads, and a viewport-contained operations UI.

**Architecture:** A focused `features.logs` backend resolves only configured application and Tomcat log sources and reads bounded UTF-8 chunks without loading whole files. Authenticated HTTP endpoints expose discovery, chunk reads, custom-file validation, and recent-line download. A dedicated React page owns polling, pause/follow behavior, local markers, search and browser downloads; later history/search/cleanup work reuses the same page shell without entering this batch.

**Tech Stack:** Java 8, NIO, Netty HTTP, Jackson, React 18, TypeScript, Vitest, Testing Library, CSS.

## Global Constraints

- Keep the existing light, clean blue product system; no nested decorative cards, gradients, oversized headings, or explanatory filler.
- Log viewing is a safe feature and never requires the secondary password.
- Never read a directory, symbolic link, device, or path outside the configured source unless the user explicitly validates an absolute custom-log path.
- Initial and incremental reads are byte-bounded; a large log file must never be loaded fully into server memory.
- File rotation, truncation, deletion, permission loss, and decoding replacement must be represented without clearing already displayed browser content.
- This batch does not implement history-file reading, cross-file search, or automatic cleanup.

---

### Task 1: Bounded log-source backend

**Files:**
- Create: `backend/src/main/java/com/hrtoolkit/console/features/logs/LogSource.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/features/logs/LogChunk.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/features/logs/LogCenterService.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/features/logs/LogCenterServiceTest.java`

**Interfaces:**
- Produces: `List<LogSource> sources()`, `LogSource validateCustom(Path)`, `LogChunk read(String,long)`, `byte[] recentLines(String,int)`.
- Consumes: `ToolkitConfig` for application log root, middleware type and Tomcat home.

- [ ] **Step 1: Write failing tests for dynamic source discovery, symlink rejection, bounded initial/incremental reads, truncation reset, custom validation and exact recent 200 lines.**
- [ ] **Step 2: Run the focused backend test and confirm failures are caused by missing log classes.**
- [ ] **Step 3: Implement source resolution and byte-bounded readers using Java NIO.**
- [ ] **Step 4: Run the focused tests and all backend tests.**

### Task 2: Authenticated log HTTP API

**Files:**
- Modify: `backend/src/main/java/com/hrtoolkit/console/bootstrap/HrToolkitApplication.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/platform/http/ToolkitHttpServer.java`
- Modify: `backend/src/test/java/com/hrtoolkit/console/platform/http/ToolkitHttpServerTest.java`

**Interfaces:**
- Produces: `GET /api/logs/sources`, `GET /api/logs/chunk`, `POST /api/logs/custom/validate`, `GET /api/logs/recent`.
- Consumes: `LogCenterService` from Task 1.

- [ ] **Step 1: Add failing HTTP tests for authentication, validation, bounded chunks, custom paths and text download headers.**
- [ ] **Step 2: Run the HTTP suite and verify the new routes fail as not found.**
- [ ] **Step 3: Wire `LogCenterService`, implement JSON routes and a safe text-download response.**
- [ ] **Step 4: Run focused and complete backend tests.**

### Task 3: Real-time log workbench

**Files:**
- Create: `frontend/src/pages/LogsPage.tsx`
- Create: `frontend/src/pages/logs.css`
- Create: `frontend/src/pages/LogsPage.test.tsx`
- Modify: `frontend/src/api/client.ts`
- Modify: `frontend/src/app/App.tsx`

**Interfaces:**
- Consumes: Task 2 APIs.
- Produces: `/logs` page with four stable tabs and a complete real-time tab.

- [ ] **Step 1: Write failing component tests for source selection, polling, pause/resume, marker navigation, search, custom validation and downloads.**
- [ ] **Step 2: Run the focused frontend test and confirm it fails against the placeholder route.**
- [ ] **Step 3: Implement the API client and viewport-contained log workbench with fixed toolbar and one log scroller.**
- [ ] **Step 4: Run focused tests, all frontend tests, type checking and production build.**

### Task 4: Packaging, browser validation and records

**Files:**
- Create: `docs/implementation/2026-09-26-live-log-center-result.md`
- Modify: `docs/07-development-plan.md`
- Modify: `D:/CODEXworkspace/服务器运维/HR项目档案/项目总进度与情况.md`
- Create: `docs/screenshots/live-logs-1440x900.png`
- Create: `docs/screenshots/live-logs-1280x720.png`
- Create: `docs/screenshots/live-logs-1024x768.png`

- [ ] **Step 1: Build the final single JAR and verify Java 8 bytecode/runtime health.**
- [ ] **Step 2: Start the JAR with controlled sample logs and test source switching, append polling, pause, marker, search, custom file and download.**
- [ ] **Step 3: Inspect 1440x900, 1280x720 and 1024x768 screenshots, overflow and browser console.**
- [ ] **Step 4: Record exact tests, JAR hash, visual evidence and Linux/HR3 boundaries, then run `tools/verify-docs.ps1`.**
