# 接手后的中控节点改造实施计划

**执行状态：2026-11-02 用户明确要求暂停，已停止继续开发。** R1、R2、R3a已完成实现及独立复核；R3b保留前端36文件/451项测试通过的源码，最终类型检查、构建、独立复核和实际UI验收未做。恢复须从 `.superpowers/sdd/task-R3b-report.md` 的续接步骤开始，不重做前项、不将现有旧dist视为新界面交付物。用户主动恢复前不继续执行本计划。

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement task-by-task with a separate spec/quality review. The user explicitly paused this work on 2026-11-02; execute nothing further until an explicit resume.

**Goal:** 延续中断源码，交付已确认的单项目中控/节点、账号授权、现有业务迁移、MySQL备份和共享包/批量升级。

**Architecture:** 中控集中持久化、授权快照及调度，节点在有效租约中执行；应用关联授权与直接节点授权分开，真实数据库目标互斥。全部用户操作在中控页面。

**Tech Stack:** Java8, Netty, H2, React/TypeScript, existing native PTY/DM/SQL adapters.

## Global Constraints

- 以2026-11-02-confirmed-resumption.md及用户最新确认优先，旧基线未改部分继续适用。
- 仅本地隔离开发与实验，不操作111/EHR/客户/其他运维台，严格内网交付。
- 专用feature/center-node-20261101分支恢复工作；99个中断文件快照在父工作区work/toolkit-resume-20261102，未经核验不得覆盖或删除。
- 先看到失败，再实现，Java构建统一tools/test-java-serialized.ps1并使用JDK8。前端使用现成依赖，不在服务器引入Node/Python。
- 不因缺列或坏数据自动清库/重建；不加入管理员忘记密码重置。测试数据目录独立，旧业务配置/发布物不覆盖。
- 同一时刻仅一个实现者修改代码；独立复核用具体任务brief、报告和diff，不重复全量构建。

## 任务与顺序

- [x] 读取原历史、确定项目边界，用户逐项确认新规则。
- [x] 快照中断前99个已修改/新增文件，保存Git差异与SHA清单。
- [x] R1：修复控制库迁移断点。保持V1内容/指纹不变，新增login_revision迁移，覆盖全新库、V1已有数据升级、重复打开、无重置和失败闭锁；账户/HTTP/运行时定向复验。独立复核通过，定向118项通过；随后全量734项无失败/错误、8项环境跳过（新鲜快照20261102-121034-05c19c55）。
- [x] R2：落地新账号规则。会话服务端授权快照、普通功能下次登录收回、停用/密码重置及时失效、为后续任务提供可信准入接口；去安全问题，管理员无恢复入口；管理路由与首次登录真实HTTP验证。Java定向111项及管理员重开1项通过；前端相关回归/类型检查/构建通过，独立复核与三尺寸实际UI检查完成。项目计划独立归属及实际调度在R4/R6完成，不能仅凭账号层称已实现。
- [ ] R3：节点登记/配对/撤销、真实心跳和host探针接线。CenterRuntime组合已有管理/probe类，NodeRuntime启worker，中控节点页面使用实际API；两节点独立进程取证且不误读中控本机。
- [ ] R4：持久绑定/能力/关联任务协议。应用A→数据库D作用域、配置版本和实际资源锁；持久任务/事件、30秒失联取消、重连不续跑/补跑。先定义协议与适配接口，再迁业务，禁止字符串任意命令。
- [ ] R5：现有读取、终端与文件迁节点。资源/组件/日志/SQL终端/调试/关系图、PTY及上传下载；保留既有语义/页面，跨页面状态、中控代理文件、断连清理和权限真实端到端验证。
- [ ] R6：数据库维护与计划。Runner升级、DM本机原生备份、MySQL后台备份/单表保护还原适配、真实目标互斥、独立计划/重试/保留；前台同一工作流，真实DM/MySQL隔离实验及数据回读。
- [ ] R7：共享包与维护任务。上传来源历史、同一份保留策略、逐机旧版备份/部署归属、Tomcat/Redis实例控制、程序包历史及手动回退；独立批量入口逐台执行，失败暂停。
- [ ] R8：全量验证与交付。Java8/前端回归、真实中控+至少两节点、故障/权限/大文件、Linux实际升级/备份/还原、浏览器三/四尺寸，冻包/离线部署文档/哈希/审查/已验证源码同步。

后续各任务在开始前形成具体文件/API和红绿验证步骤的任务brief；此文件是统一依赖顺序，不以尚未展开的后续任务冒充已实现。进度与证据仍写父工作区唯一主文档；任务级复核记录放忽略的.superpowers或.codex-tmp资料，不另建产品总进度。

## R1 可执行任务

**Files:** platform/store/StoreSchema.java、store测试及schema说明；账户/center仅作为消费者验证，不在R1扩展功能。

- [x] 运行当前JDK8存储/账户/center测试，保存42S22缺列的失败证据。
- [x] 添加真实V1数据库升级测试：先只执行既有V1迁移并插入不含新列的合法账户，关闭后由正式ToolkitDatabase打开；断言login_revision=1、既有字段/授权/节点不变、schemaVersion递增；再次打开不重置。未实现前应因缺列或版本断言失败。
- [x] 保持既有V1迁移不变，追加V2：`ALTER TABLE accounts ADD COLUMN IF NOT EXISTS login_revision BIGINT DEFAULT 1 NOT NULL CHECK(login_revision >= 1)`；沿用SchemaMigrator日志/指纹和失败闭锁，并验证真实V2中断DDL后的显式恢复。
- [x] 更新对正式schemaVersion的版本断言，保留自定义迁移引擎的旧测试；不可删除断言或把数据错误吞掉。
- [x] 用JDK8运行ToolkitDatabaseTest、JdbcAccountRepositoryTest、AccountServiceTest、Center*Test、NodeRuntimeTest和NodeProbe*Test，保存本次新报告；若其余失败与迁移无关，给出具体证据再处理。
- [x] 形成仅本任务差异与测试报告，独立复核无Important/Critical问题后进入R2。未经凭据检查/实际验证，不推送整个中断WIP。
