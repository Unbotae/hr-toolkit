# 实时工具箱中控节点改造 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use subagent-driven-development or executing-plans to implement task-by-task. Do not pause at phase boundaries.

**Goal:** 基于当前版本交付单项目中控、节点执行、内置数据库和实名授权，同时完成本轮体验整改。

**Architecture:** 中控保有UI/授权/配置/调度，节点在带世代的30秒租约内执行。所有功能通过节点路由，即使本机同驻；不存在中心进程本机执行回退。持久存储采用Java8兼容的嵌入式关系库，节点保留最小可靠任务日志。

**Tech Stack:** Java8, Netty, JDBC embedded H2 candidate, React/TypeScript, existing design tokens, PTY/native DM adapters.

## Global Constraints

- 本轮仅本地；不改111及其他运维台；新实验目录不得覆盖旧配置。
- 规范：[已批准基线](../specs/2026-11-01-center-node-baseline.md)。不做迁移、不显示内部版本字样。
- 测试先失败再实现；每个边界用真实进程/网络验收，不以模拟或HTTP200替代。
- 使用同一浅蓝规范；新页面必须实拍再修正；不做BI新样式。
- Git阶段验证后提交/推送，凭据/配置/日志/DMP/生成物不入库。

## Current Source Map

- bootstrap/HrToolkitApplication.java: 当前直接创建全部本机功能与定时器，必须按角色拆分。
- bootstrap/RuntimeOptions.java: 仅host/port/base-path/config/work-dir，需增加role及节点接入引导参数。
- platform/http/ToolkitHttpServer.java: 当前功能路由、认证和响应，需提取管理/节点边界而非继续膨胀。
- platform/auth/SessionService.java, SecondaryUnlockService.java: 当前单账号和全局安全配置；需仓库接口和个人状态。
- platform/config/YamlConfigStore.java, ToolkitConfig.java: 当前全量配置，逐步替换为事务仓库，保留引导配置。
- features/{initialization,packages,database,logs,terminal,files,middleware,metrics,records}: 业务适配器保留经验证语义，通过节点执行。
- frontend/src/pages + app shell: 现有业务页复用，增加管理员工作区、节点选择和账号权限过滤。

## Execution Tasks

### A. Baseline and foundation
- [x] Read current source/product/design and record approved replacements.
- [x] Write baseline and detailed dependency/acceptance plan before implementation.
- [ ] Establish Java8 and frontend baseline test evidence; isolate local config/work paths.
- [ ] Implement `platform/store/ToolkitDatabase` and migrations with durability, rollback, FK and concurrent open tests. Tables nodes/config revisions/accounts/tombstones/grants/plans/tasks/audit. No startup data reset.
- [ ] Implement `platform/nodes/` lease and cancellation foundation: monotonic time,30s timeout,epoch,replay rejection,idempotent expiry,individual cancel outcomes,registration races.

### B. Accounts and authorization
- [ ] Add parameterized account repositories and password hashing reuse; unique permanent usernames, personal secondary credentials, independent resets and first-login flags.
- [ ] Add server+feature authorization policy and tests for admin/zero rights/subfeature dependencies; pending disable/delete with terminal immediate close.
- [ ] Connect sessions and recovery endpoints to repositories; remove global auth shortcuts; preserve multi-device sessions and per-window unlock.
- [ ] Add admin-only account/node/settings/audit routes, CSRF, redacted responses and endpoint-level negative tests.

### C. Node communication and role bootstrap
- [ ] Add explicit center/node roles with disjoint runtimes and work locks; default center has no functional local executors.
- [ ] Pairing, TLS identity pinning, rotation/revocation, authenticated reverse connection; no token over insecure network and no arbitrary trust default.
- [ ] Implement bounded job protocol with nodeID/jobID/configRevision/generation, deduplication and authorization grants; concurrent control and bounded data frames.
- [ ] Hook lease to all task cancellation adapters and durable event spool; test actual center kill and reconnect, including external processes and JDBC uncertainty.
- [ ] Center-only scheduling with immutable occurrence IDs and missed-run reporting; no detached node plans.

### D. Existing capabilities through nodes
- [ ] Node host/metrics/log collectors and server inventory; center route tests prove target B not center A.
- [ ] Per-node binding+verification+drift and default directory overrides; failed/skip modules independent.
- [ ] Stream files, upload registry, checksums/backpressure/temporary cleanup/cancel races; verify heartbeat during1.5GB boundary transfer.
- [ ] Node PTY bridge, actual login shell/resize/Ctrl+C/vi/idle; user attribution and target scoped authorization.
- [ ] Node JDBC terminal/upgrade/debug/relations with shared resource locks and existing semantics; cancel/read side effects tests.
- [ ] Replace SSH DM backup path with node-local native runtime. DMP remains DB node; preserve manual details and automatic inventory, retention/retries.
- [ ] Node package/middleware runtimes; instance-bound Redis restart verification, no generic kill; preserve Tomcat readiness/rollback boundaries.

### E. Product workflows and UI
- [ ] Read ui-ux-pro-max/frontend/impeccable skills before editing UI; reuse MASTER tokens and existing original logo.
- [ ] Administrator shell: node table/setup/status, account table/editor grants/reset/disable/delete, settings, audit. Operator shell only granted nodes/features.
- [ ] First-login password then secondary setup; no sensitive hashes in client state. Distinguish auth/locked/capability unavailable/offline.
- [ ] Per-node/page state cache keyed by stable node+binding and upload/job IDs; cleanup on logout/account invalidation, not normal navigation. No cross-node stale state.
- [ ] Database upgrade history with actor/time/date-range/results/log/export.
- [ ] Package history subpage, backup only replaced artifact, precise deployed-vs-backed-up attribution, manual rollback.
- [ ] Multi-server overview preserves current graphs; old samples show capture time, not live health.

### F. Acceptance and delivery
- [ ] Full Java8/frontend regressions; actual separate center/two node processes; ordinary user Linux scenarios where available.
- [ ] Security negative matrix and fault injection from baseline, streamed upload/download plus forced center exit.
- [ ] Browser at four viewports; screenshots plus critique/layout/typeset/polish fixes. Verify menus and task continuity with real APIs.
- [ ] Actual DM/Redis/Tomcat/package upgrade/rollback in isolated local lab; missing environments listed honestly.
- [ ] Review implementation/security and repair important findings; update PRODUCT/AGENTS/docs links and global status with verified evidence.
- [ ] Build frozen offline JAR, packaging/launch/Nginx reference, hashes and acceptance report; push verified code, no remote deployment.

## Progress Evidence

Initial implementation begins with independent store and lease packages; integration tasks remain unchecked until actual bootstrap/routes use them. A passing foundation test does not imply center-node product availability. Execution evidence and concrete remaining work are maintained in the sole project status document and test reports.
