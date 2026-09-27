# 平台设置与配置治理 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 补齐核心配置漂移、资源阈值和记录保留设置，使运行中的工作台能识别外部配置变化并只停用受影响的高级能力。

**Architecture:** `PlatformSettingsService` 负责持久化用户可修改的平台参数；`ConfigurationDriftService` 独立解析唯一 application.yml、比较数据库/Redis/日志语义配置并维护组件级状态。能力服务只消费漂移状态，不自动覆盖已验证配置；用户在设置页重新验证后才更新快照。提醒与执行记录继续复用现有平台服务。

**Tech Stack:** Java 8、Jackson YAML、Netty HTTP、React 18、TypeScript、Vitest、JUnit 5。

## Global Constraints

- 不假设 root、systemd、固定 Linux 发行版、架构、路径或端口。
- application.yml 密码可以保存在工作台配置，但任何 HTTP 返回和执行记录不得暴露密码。
- 配置变化只停用受影响的高级能力，主机、资源、日志读取等无关能力保持可用。
- 不自动采纳变化；重新验证必须测试数据库、Redis和日志路径后才保存。
- 设置写入需要登录、CSRF、二级密码和 `settings.write` 能力。
- UI 沿用统一设计令牌，减少解释性静态文本，并覆盖加载、错误、禁用和窄窗口状态。

---

### Task 1: 平台设置模型与动态资源阈值

**Files:**
- Modify: `backend/src/main/java/com/hrtoolkit/console/platform/config/ToolkitConfig.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/features/notifications/NotificationService.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/platform/settings/PlatformSettingsService.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/platform/settings/PlatformSettingsServiceTest.java`

- [x] 先编写失败测试，断言默认CPU/内存/磁盘阈值、阈值顺序校验、保存后YAML回读及运行中立即生效。
- [x] 运行 `tools/apache-maven-3.9.9/bin/mvn.cmd -q -DskipFrontend=true -Dtest=PlatformSettingsServiceTest test`，确认因服务缺失失败。
- [x] 增加 `monitoring` 与 `retention` 配置段，实现 `view()`、`saveThresholds()`、`saveRetention()`，并让提醒服务支持线程安全地替换阈值。
- [x] 重跑定向测试并保持现有提醒测试通过。

### Task 2: application.yml 语义漂移检测与重新验证

**Files:**
- Create: `backend/src/main/java/com/hrtoolkit/console/platform/settings/ConfigurationDriftService.java`
- Create: `backend/src/main/java/com/hrtoolkit/console/platform/settings/ConfigurationDriftView.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/features/notifications/NotificationService.java`
- Test: `backend/src/test/java/com/hrtoolkit/console/platform/settings/ConfigurationDriftServiceTest.java`

- [x] 先编写失败测试，覆盖无变化、只改无关字段、数据库变化、Redis变化、日志变化、YAML不可读、多数据源歧义和重新验证后恢复。
- [x] 运行定向测试并确认缺失类型导致失败。
- [x] 实现组件级语义比较、周期检查、提醒发布/恢复和显式 `revalidate()`；重新验证成功后更新配置快照与指纹，失败时不改旧配置。
- [x] 重跑定向测试，确认测试文件和验证标记无残留。

### Task 3: 能力矩阵、HTTP 与执行记录保留

**Files:**
- Modify: `backend/src/main/java/com/hrtoolkit/console/platform/capability/CapabilityService.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/features/records/ExecutionRecordService.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/features/records/JsonExecutionRecordRepository.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/platform/http/ToolkitHttpServer.java`
- Modify: `backend/src/main/java/com/hrtoolkit/console/bootstrap/HrToolkitApplication.java`
- Test: corresponding capability, record and HTTP tests.

- [x] 先编写失败测试，断言数据库漂移只停用数据库相关能力、Redis漂移只停用清缓存、日志漂移只停用日志相关能力。
- [x] 编写失败测试，断言保留清理仅删除超过天数的记录和对应日志，活动数据及边界日期保留。
- [x] 新增设置读取/保存、漂移检查/重新验证接口，并在登录及定时任务触发检查。
- [x] 把保留清理接入启动与每日调度，清理结果写统一执行记录但不提供人工删除接口。
- [x] 运行后端全量测试。

### Task 4: 设置页面

**Files:**
- Modify: `frontend/src/api/client.ts`
- Modify: `frontend/src/pages/SettingsPage.tsx`
- Modify: `frontend/src/pages/settings.css`
- Modify: `frontend/src/pages/SettingsPage.test.tsx`

- [x] 先编写失败测试，覆盖核心配置差异、重新检查、重新验证、六个阈值输入和记录保留输入。
- [x] 运行定向前端测试，确认新入口和操作缺失。
- [x] 将设置页拆为核心配置、资源阈值、记录保留、数据库备份和接口包五个入口；核心配置只展示已保存值与差异，不展示密码。
- [x] 实现保存、重新检查和重新验证状态，所有风险操作沿用二级密码解锁。
- [x] 运行前端定向和全量测试、TypeScript检查及生产构建。

### Task 5: 收口验证与档案

**Files:**
- Create: `docs/implementation/2026-09-27-platform-settings-governance-result.md`
- Modify: `docs/07-development-plan.md`
- Modify: `../HR项目档案/项目总进度与情况.md`

- [x] 运行后端全量测试、前端全量测试、文档检查和 `mvn clean package`。
- [x] 启动单JAR，实测配置检查、阈值保存、保留设置及受影响菜单禁用状态。
- [x] 用实际浏览器检查1440x900、1280x720、1024x768和窄窗口，检查控制台错误及页面溢出。
- [x] 记录已验证证据和HR3/aarch64/长期调度待复测边界，更新唯一状态源。
