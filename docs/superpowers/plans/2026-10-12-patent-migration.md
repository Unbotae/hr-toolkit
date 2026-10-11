# EHR Patent HR Migration Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** Migrate the current 111.228 hr1-JS, hr2-GD and hr5-SC into EHR while preserving the originals and proving every import/package/service layer.

**Architecture:** Treat each schema/application pair as an independent migration task. The host-control workbench supplies chunked transfer, protected backup, import orchestration and audit; source packages are captured by hash before transfer. GD is the only overwrite and is always protected first. JS and SC are new schemas with separate app directories, Tomcat ports and Redis instances.

**Tech Stack:** DM8 `dexp/dimp`, SHA-256, existing EHR workbench APIs, systemd/Tomcat/Nginx/Redis, HTTP probes and independent browser validation.

## Global Constraints

- Keep all three 111.228 source systems running and unchanged.
- Keep EHR hr2/FJ, hr3/HN and hr4/CSHB unchanged.
- Never import over EHR GD without a successful, retrievable protection backup.
- Never treat a file hash, process status, port or HTTP 200 as business acceptance by itself.
- No credentials or full registration codes in evidence files.

### Task 1: Source and target preflight

**Files:**
- Create: `HR项目档案/evidence/patent-migration-transfer-manifest-20261012.md`
- Create: `HR项目档案/maintenance/patent-migration-20261012.json`

- [ ] Re-read source package paths and SHA-256 for hr1/JS, hr2/GD and hr5/SC; package hr5's exploded frontend into a deterministic archive without changing its live directory.
- [ ] Read EHR `/api/fleet`, `/api/host/environment`, `/api/packages`, `/api/database/backup` and test that 21207/21208, 8185/8186 and 6385/6386 are free before any write.
- [ ] Record source and target free space, DMP size estimate, target paths and the selected `hr5`/`hr6` names.
- [ ] Stop on any occupied target or insufficient space and preserve the preflight evidence.
- [ ] Commit only the manifest/evidence, not credentials or DMP files.

### Task 2: Backups and transfer validation

**Files:**
- Create: `HR项目档案/evidence/patent-migration-backups-20261012.md`
- Create: `HR项目档案/maintenance/patent-migration-transfer.ps1`

- [ ] Start EHR hr1/GD schema backup through the unlocked workbench; verify status `SUCCEEDED`, file size, log and SHA-256.
- [ ] Export current source JS/GD/SC one at a time with DM version-compatible parameters; retain logs and source hashes.
- [ ] Transfer WAR, frontend archives, external configs and DMPs through chunked tasks; verify each source/transfer/target hash and reject partial files.
- [ ] Record exact source and target paths without copying passwords or cookies.

### Task 3: Schema creation/import and database verification

**Files:**
- Create: `HR项目档案/evidence/patent-migration-database-20261012.md`
- Create: `HR项目档案/maintenance/patent-migration-verify.sql`

- [ ] Create empty JS and SC users/modes with the agreed password policy only after checking they do not exist.
- [ ] Import JS and SC into new modes; import current GD over EHR GD only after protection backup evidence is complete.
- [ ] Capture DIMP logs, warnings and exit statuses; classify index/compatibility warnings separately from failures.
- [ ] Run read-only checks for user status, table counts, key organization/person tables, root-node value, invalid objects and application account connectivity.
- [ ] Stop if any target mode has mismatched key counts or import errors; do not start applications on an unverified mode.

### Task 4: Create and deploy three EHR application slots

**Files:**
- Create: `HR项目档案/evidence/patent-migration-services-20261012.md`
- Create: `HR项目档案/maintenance/ehr-patent-slot-config-20261012/` (redacted templates only)

- [ ] Protect existing EHR hr1 runtime files and configuration, then deploy current source GD WAR/frontend/config to hr1 using atomic staging and rollback copy.
- [ ] Create `hr5` JS and `hr6` SC directories, systemd units, Redis configs and Nginx routes using 21207/21208, 8185/8186 and 6385/6386 only after preflight.
- [ ] Start one slot at a time; verify systemd status, Tomcat port, Redis port, Nginx route, startup logs and DM connection before continuing.
- [ ] Confirm existing EHR four slots and 111.228 three source slots remain healthy.

### Task 5: Layered acceptance and documentation

**Files:**
- Modify: `HR项目档案/项目总进度与情况.md`
- Modify: `HR项目档案/文件版本与证据索引.md`
- Create: `HR项目档案/evidence/patent-migration-acceptance-20261012.md`

- [ ] Probe each new and overwritten entry: static home, GetCustTag, LoginPageInfo, backend error log, database mode and Redis health.
- [ ] Use an independent browser session for login and one read-only business path per migrated system; record this separately from server probes.
- [ ] Verify 111.228 originals and unaffected EHR apps after the migration.
- [ ] Record any remaining license/activation or business-data limits honestly; do not mark the goal complete until the full control channel and all three migrations are verified.
- [ ] Commit documentation and publish the final release only after the completion audit.
