# Resource Metrics Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace the resource page's sample data with real Linux CPU, memory, disk, and application-log usage, backed by bounded history and strict 60-second, 1-hour, and 24-hour windows.

**Architecture:** A single scheduled collector reads Linux kernel files and Java file stores without spawning recurring commands. CPU and memory samples append to one UTF-8 JSON-lines file per day; a repository loads only the requested range and removes files older than seven days. Disk state is sampled on demand, while recursive application-log size is collected independently at startup and once daily. An authenticated API returns one partial-failure-tolerant view consumed by timestamp-aware charts.

**Tech Stack:** Java 8, NIO, Jackson, Netty, JUnit 5, React 18, TypeScript, Vitest, SVG.

## Global Constraints

- Runtime support is Linux plus JDK/JRE 1.8 with no required external commands.
- CPU and memory are sampled every five seconds and retained for seven days in daily files.
- A failed metric must not hide successful metrics.
- Requested time axes always cover the complete selected window; missing periods remain empty and are not connected.
- Log-directory traversal never runs every five seconds.

---

### Task 1: Linux metric parsing and point collection

**Files:**
- Create: `backend/src/main/java/com/hrtoolkit/console/features/metrics/LinuxMetricParser.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/features/metrics/ResourceSample.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/features/metrics/LinuxResourceCollector.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/features/metrics/LinuxMetricParserTest.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/features/metrics/LinuxResourceCollectorTest.java`

- [x] Write failing parser tests for aggregate CPU counters, memory values, counter rollover, first-sample CPU absence, and malformed partial input.
- [x] Run the focused tests and confirm missing types fail compilation.
- [x] Implement direct `/proc` readers with independent CPU and memory error fields.
- [x] Run focused tests.

### Task 2: Bounded history and strict range queries

**Files:**
- Create: `backend/src/main/java/com/hrtoolkit/console/features/metrics/MetricHistoryRepository.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/features/metrics/MetricRange.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/features/metrics/MetricHistoryRepositoryTest.java`

- [x] Write failing tests for daily append, restart reload, exact range filtering, aggregation, corrupt-line isolation, and seven-day cleanup.
- [x] Implement JSON-lines persistence using append-only daily files and atomic retention cleanup.
- [x] Run focused tests.

### Task 3: Runtime service and metrics API

**Files:**
- Create: `backend/src/main/java/com/hrtoolkit/console/features/metrics/ResourceMetricsService.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/features/metrics/ResourceMetricsView.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/bootstrap/HrToolkitApplication.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/platform/http/ToolkitHttpServer.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/features/metrics/ResourceMetricsServiceTest.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/platform/http/ToolkitHttpServerTest.java`

- [x] Write failing service/API tests for authentication, supported ranges, partial failures, current disks, selected log mount, and sensitive-data exclusion.
- [x] Implement one daemon scheduler, startup sampling, five-second CPU/memory sampling, startup/daily log-size sampling, and graceful close.
- [x] Expose `GET /api/metrics?range=60s|1h|24h` and protected refresh.
- [x] Run backend tests.

### Task 4: Real resource page and timestamp charts

**Files:**
- Modify: `frontend/src/api/client.ts`
- Modify: `frontend/src/components/TrendChart.tsx`
- Modify: `frontend/src/pages/ServerStatusPage.tsx`
- Modify: `frontend/src/pages/server-status.css`
- Create: `frontend/src/pages/ServerStatusPage.test.tsx`
- Modify: `frontend/src/app/App.test.tsx`

- [x] Write failing page tests for loading, real values, strict range requests, partial metric errors, refresh, disk selection, and no-history log state.
- [x] Rewrite the chart to position points by timestamp, add hover dots, split gaps, and show range-aware axis labels.
- [x] Replace all static page values with API data and concise loading/error/empty states.
- [x] Run frontend tests, typecheck, and production build.

### Task 5: Verification and records

- [x] Run all backend and frontend tests and build the offline JAR.
- [x] Verify class major version 52 and Java 8 startup.
- [x] Inspect actual rendering at 1440x900, 1280x720, and 1024x768 with no horizontal overflow or overlapping controls.
- [x] Record exact test totals, artifact hash, visual findings, and Linux-only items awaiting HR3 verification.
