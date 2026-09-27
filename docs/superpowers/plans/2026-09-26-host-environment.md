# Host Environment Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace the host-environment placeholder with a real, compact Linux environment page backed by fresh host inspection.

**Architecture:** A dedicated host-environment service composes independent system, hardware, Java, and collection-command sections so one failed source does not hide the others. Authenticated GET and CSRF-protected refresh endpoints expose the snapshot; the React page shares real navigation tabs with the resource page and clears stale content while a refresh is running.

**Tech Stack:** Java 8, Netty, Jackson, React 18, TypeScript, Vitest, Testing Library, CSS.

## Global Constraints

- Runtime baseline is Linux with JDK 8 or newer; no distribution-specific package dependency.
- Architecture must be reported as Linux-native `x86_64` or `aarch64`, not JVM alias `amd64` or `arm64`.
- Do not display health scores, decorative status labels, explanatory cards, or collection-source filler.
- Keep useful sections visible without nesting cards; preserve partial results when one source fails.
- Refresh is read-only, authenticated, CSRF-protected, and must visibly replace stale data.
- The page must remain usable at 1440x900, 1280x720, and 1024x768 without horizontal overflow.

---

### Task 1: Host environment collection

**Files:**
- Create: `backend/src/main/java/com/hrtoolkit/console/features/host/HostEnvironmentSnapshot.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/features/host/HostEnvironmentService.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/features/host/LinuxSystemParser.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/features/host/HostEnvironmentServiceTest.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/features/host/LinuxSystemParserTest.java`

**Interfaces:**
- Produces: `HostEnvironmentService.collect(): HostEnvironmentSnapshot`.
- Snapshot sections: `collectedAt`, `system`, `hardware`, `java`, `commands`; each factual section includes nullable `error`.

- [x] Write parser and service tests for OS/kernel/architecture/IP/user, CPU model/core count, memory/disks, Java runtime, command list, and partial-source failure.
- [x] Run focused tests and verify the new expectations fail because the types and collection behavior do not exist.
- [x] Implement the smallest Java 8-compatible collector using `/etc/os-release`, `/proc`, Java system properties, network interfaces, and the existing disk probe.
- [x] Run focused tests and the complete backend suite.

### Task 2: Protected host environment API

**Files:**
- Modify: `backend/src/main/java/com/hrtoolkit/console/bootstrap/HrToolkitApplication.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/platform/http/ToolkitHttpServer.java`
- Modify: `backend/src/test/java/com/hrtoolkit/console/platform/http/ToolkitHttpServerTest.java`

**Interfaces:**
- Produces: `GET /api/host/environment` and `POST /api/host/environment/refresh`.
- GET requires login; POST requires login and CSRF. Both return a newly collected `HostEnvironmentSnapshot`.

- [x] Add endpoint tests for unauthenticated GET, authenticated GET, missing-CSRF POST, and successful refresh.
- [x] Run the HTTP test and verify it fails on missing routes.
- [x] Wire the service into application bootstrap and HTTP routing.
- [x] Run the HTTP test and complete backend suite.

### Task 3: Host environment page and shared tabs

**Files:**
- Create: `frontend/src/components/ServerPageTabs.tsx`
- Create: `frontend/src/pages/HostEnvironmentPage.tsx`
- Create: `frontend/src/pages/HostEnvironmentPage.test.tsx`
- Create: `frontend/src/pages/host-environment.css`
- Modify: `frontend/src/pages/ServerStatusPage.tsx`
- Modify: `frontend/src/app/App.tsx`
- Modify: `frontend/src/api/client.ts`
- Modify: `frontend/src/pages/server-status.css`
- Modify: `frontend/src/app/App.test.tsx`

**Interfaces:**
- Consumes: host environment endpoints and existing shell routes.
- Produces: `/server/environment`; shared links for resource, host environment, and application components.

- [x] Add component tests for loading, factual sections, copy summary, partial errors, refresh clearing stale data, and page-tab navigation.
- [x] Run focused frontend tests and verify they fail because the page and API are absent.
- [x] Implement the page with compact two-column information groups, full-height command reference, copy actions, last collection time, and refresh action.
- [x] Run focused tests, all frontend tests, typecheck, and production build.

### Task 4: Packaging, browser inspection, Linux verification, and records

**Files:**
- Create: `docs/implementation/2026-09-26-host-environment-result.md`
- Modify: `docs/07-development-plan.md`
- Modify: `../HR项目档案/项目总进度与情况.md`

- [x] Build the final fat JAR and verify Java 8 class compatibility and checksum.
- [x] Inspect the actual page at 1440x900, 1280x720, and 1024x768; exercise tabs, copy, refresh, loading, and partial-error rendering.
- [x] Run the exact final JAR in the allowed HR3 validation directory, verify real Linux facts, then stop the temporary process without touching HR1/HR2/HR4/HR5 or the DM 5236 instance.
- [x] Record test counts, visual findings, HR3 facts, checksum, boundaries, and any unavailable aarch64 validation.

## Completion Gate

- [x] All backend and frontend tests pass.
- [x] TypeScript typecheck and production build pass.
- [x] Final JAR starts on Java 8 and exposes the protected endpoints.
- [x] Browser inspection finds no overlap or horizontal overflow at required desktop sizes.
- [x] HR3 real Linux collection succeeds and all temporary validation processes are stopped.
- [x] Project documentation contains the exact evidence and remaining environment gaps.
