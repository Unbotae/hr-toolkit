# File Transfer Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a current-user file workbench with browsing, search, single-file upload/download, rename, and bounded text preview.

**Architecture:** A filesystem service performs normalized permission-aware operations without a product sandbox. Uploads use 512KiB HTTP chunks written to a sibling temporary file, server-enforced 1.5GiB limits, ordered offsets, atomic completion, cancellation, and stale-session cleanup.

**Tech Stack:** Java 8 NIO, Netty HTTP, React 18, browser File/Blob APIs, Vitest.

## Global Constraints

- No delete, move, batch selection, directory upload, or directory download.
- Current OS user permissions are authoritative; permission failures remain visible.
- Text preview is limited to 20MiB and supports UTF-8, GB18030, and GBK selection.
- Recursive search does not follow symbolic links and records inaccessible directories without aborting all results.
- Upload is one file at a time, maximum 1.5GiB, and never exposes a partial target name.
- Upload, download, and rename require secondary unlock and write an immutable execution record.

---

### Task 1: Filesystem service

**Files:**
- Create: `backend/src/main/java/com/hrtoolkit/console/features/files/FileTransferService.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/features/files/FileTransferView.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/features/files/FileTransferServiceTest.java`

- [x] Test browse metadata, permission errors, no-follow recursive search, preview size/encoding, rename validation, ordered chunk upload, cancellation cleanup, stale cleanup, and operation records.
- [x] Implement normalized filesystem operations and bounded search/preview responses.
- [x] Implement upload sessions with adjacent `.hr-upload-*` temporary files and atomic final move.

### Task 2: HTTP API and streaming download

**Files:**
- Modify: `backend/src/main/java/com/hrtoolkit/console/platform/http/ToolkitHttpServer.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/bootstrap/HrToolkitApplication.java`
- Modify: `backend/src/test/java/com/hrtoolkit/console/platform/http/ToolkitHttpServerTest.java`

- [x] Test safe reads, risk guards, raw binary chunks, final download headers, and failure cleanup.
- [x] Add browse/search/preview, rename, upload init/chunk/complete/cancel, and download routes.

### Task 3: File workbench UI

**Files:**
- Create: `frontend/src/pages/FileTransferPage.tsx`
- Create: `frontend/src/pages/file-transfer.css`
- Create: `frontend/src/pages/FileTransferPage.test.tsx`
- Modify: `frontend/src/api/client.ts`
- Modify: `frontend/src/app/App.tsx`

- [x] Test directory navigation, path jumps, recursive search, preview, rename, upload progress/cancel, download, and partial component errors.
- [x] Build a compact file table, path toolbar, search drawer, preview drawer, rename dialog, and upload progress strip.
- [x] Verify desktop and narrow-window rendering without horizontal page overflow.
