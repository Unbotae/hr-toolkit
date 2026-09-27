# Capability Matrix Foundation Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make every feature's availability and disabled reason come from a single backend capability matrix, then combine that result with the current browser-window unlock state in navigation.

**Architecture:** A focused platform capability service derives decisions from the persisted initialization result and lightweight runtime path checks. The HTTP layer exposes an authenticated read endpoint and a reusable risk-operation guard that checks login, CSRF, browser unlock grant, and one capability key. The frontend maps navigation items to capability keys and never invents environment failure reasons.

**Tech Stack:** Java 8, Netty HTTP, Jackson, JUnit 5, React 18, TypeScript, Vitest.

## Global Constraints

- Linux and JDK 1.8 are the only runtime assumptions.
- Safe read functions remain usable when an unrelated component is unavailable.
- Every write operation is rechecked by the backend.
- Unavailable menu items remain visible, disabled, and expose the backend reason.
- No database, Redis, application, or secondary-password secret may appear in capability responses.

---

### Task 1: Backend capability domain

**Files:**
- Create: `backend/src/main/java/com/hrtoolkit/console/platform/capability/CapabilityKey.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/platform/capability/CapabilityDecision.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/platform/capability/CapabilityService.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/platform/capability/CapabilityServiceTest.java`

**Interfaces:**
- Consumes: `ToolkitConfig` and the configured YAML path.
- Produces: `CapabilityService.snapshot()` and `CapabilityService.requireAvailable(CapabilityKey)`.

- [ ] Write tests for READY/DRAFT state, Tomcat-only control, Redis verification, database verification, path-dependent package/log/file abilities, and conservative unavailable backup/shell abilities.
- [ ] Run the focused test and confirm it fails because the capability types do not exist.
- [ ] Implement immutable decisions with `key`, `available`, `reasonCode`, `reason`, `lastVerifiedAt`, and `dependencies`.
- [ ] Run the focused test and the full backend suite.

### Task 2: Authenticated capability API and risk guard

**Files:**
- Modify: `backend/src/main/java/com/hrtoolkit/console/platform/http/ToolkitHttpServer.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/bootstrap/HrToolkitApplication.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/platform/http/ToolkitHttpServerTest.java`

**Interfaces:**
- Consumes: `CapabilityService`.
- Produces: authenticated `GET /api/capabilities` and a reusable guard for future mutation routes.

- [ ] Write an API test proving unauthenticated requests fail, authenticated responses contain stable capability decisions, and responses contain no stored passwords.
- [ ] Write guard tests proving missing unlock, wrong browser window, and unavailable capability are rejected independently.
- [ ] Run the focused tests and confirm the new endpoint/guard expectations fail.
- [ ] Wire the capability service into application startup and HTTP routing.
- [ ] Add the risk guard in the HTTP platform layer without exposing a fake business endpoint.
- [ ] Run the focused test and full backend suite.

### Task 3: Capability-driven navigation

**Files:**
- Modify: `frontend/src/api/client.ts`
- Modify: `frontend/src/app/navigation.ts`
- Modify: `frontend/src/app/navigation.test.ts`
- Modify: `frontend/src/app/App.tsx`
- Modify: `frontend/src/app/App.test.tsx`

**Interfaces:**
- Consumes: `GET api/capabilities` decisions and browser-window unlock state.
- Produces: menu items whose environment reason comes from the backend and whose locked reason is consistently `输入二级密码后可用`.

- [ ] Write tests for backend capability reasons, risk unlock overlay, load failure fallback, and safe-page availability.
- [ ] Run the focused frontend tests and confirm they fail against the current hardcoded navigation.
- [ ] Add typed capability API models and fetch the snapshot after app entry.
- [ ] Replace hardcoded backup capability checks with per-item capability keys.
- [ ] Keep all items visible and use a conservative disabled fallback while capability data is loading or unavailable.
- [ ] Run frontend tests, typecheck, and build.

### Task 4: Package and browser verification

**Files:**
- Update: `docs/implementation/2026-09-24-capability-matrix-foundation-result.md`
- Update: `D:/CODEXworkspace/服务器运维/HR项目档案/项目总进度与情况.md`

- [ ] Run all frontend and backend tests.
- [ ] Build the single offline JAR and verify Java class major version 52.
- [ ] Start the JAR with the local READY fixture and verify health plus the capability endpoint.
- [ ] Inspect the live navigation at 1440x900, 1280x720, and 1024x768, including disabled tooltips before and after unlock.
- [ ] Record exact commands, results, remaining limitations, artifact size, and SHA-256.
