# 中断源码恢复后的本地基线

日期：2026-11-02。本文是一次验证证据快照，主项目状态仍以父工作区“HR项目档案/项目总进度与情况.md”为准。

## 范围与环境

- 原专用分支 `feature/center-node-20261101`、HEAD `09b12c6` 上的未提交中断源码，恢复前保存99个修改/新增文件及tracked patch、SHA清单；没有丢弃旧修改、清库、部署到客户或操作现有HR服务器。
- Windows11、本地JDK8u504、现有Maven依赖及前端依赖。Java构建通过 `tools/test-java-serialized.ps1` 串行执行，仅计入该次开始后新写的Surefire报告。
- 目标运行环境仍是Linux+JDK8；Windows通过不等于Linux原生运行、ARM64或业务验收通过。
- 用户确认规则见 `../superpowers/specs/2026-11-02-confirmed-resumption.md`。旧单机原生验收只证明其当时版本，不替代新的中控/节点链路验收。

## R1 缺列修复

原 `JdbcAccountRepository` 已使用 `accounts.login_revision`，正式建表/迁移仅有V1且缺少该列，定向基线116项出现46个SQLState42S22错误。没有用清空数据绕过问题。

保持V1SQL、名称、回调及指纹输入不变，追加V2：

```sql
ALTER TABLE accounts ADD COLUMN IF NOT EXISTS login_revision
BIGINT DEFAULT 1 NOT NULL CHECK(login_revision >= 1)
```

新增真实H2回归：V1-only数据库保存账户/授权/节点后由正式构造器升级；原值、时间戳、V1指纹不变，旧账户默认revision1、非默认BIGINT值重复打开保留；实际V2DDL中断时启动闭锁、显式恢复后不重置revision。迁移引擎未改，未加入删除/重建回退。独立规格和质量复核通过，无Critical/Important/Minor问题。

| 本次验证 | 新鲜结果 | 本地证据 |
|---|---|---|
| 新增V1升级回归，生产修改前 | 1项预期缺列错误 | `.codex-tmp/test-runs/20261102-115621-d52b3091` |
| 同一新增回归，修复后 | 1项通过 | `.codex-tmp/test-runs/20261102-115727-ec7947cc` |
| 存储测试 | 21项通过，无失败/错误/跳过 | `.codex-tmp/test-runs/20261102-115821-98499aa1` |
| 账户/center/node/probe消费者定向 | 118项、12套，无失败/错误/跳过 | `.codex-tmp/test-runs/20261102-120149-39b5de65` |
| 全后端基线 | 734项、82套；0失败、0错误、8跳过，即726项执行通过 | `.codex-tmp/test-runs/20261102-121034-05c19c55` |
| 恢复前端基线 | 35文件、424项通过 | 2026-11-02 11:49开始的Vitest全量运行 |

以上测试集合互相重叠，不能相加当作独立用例总数。命令为同一Java8串行脚本：存储选择 `com.hrtoolkit.console.platform.store.*Test`，消费者选择 `ToolkitDatabaseTest,AccountServiceTest,JdbcAccountRepositoryTest,Center*Test,NodeRuntimeTest,NodeProbe*Test`，全量选择默认 `*`。前端为 `node node_modules/vitest/vitest.mjs run --maxWorkers=1 --minWorkers=1`。

## 跳过和预期故障日志

8个环境条件跳过分别在：ActiveUploadRegistry的2个链接用例、TerminalAvailabilityProbe的真实PTY、LogCenterService的较大轮转文件、RuntimeLayout的POSIX权限、YamlConfigStore的2个POSIX权限用例，以及UsageJournal的目录链接用例。必须在适用Linux环境补验，不能记作通过。

全量运行出现的WARN来自4个明确故障注入用例：

- `FileTransferServiceTest.scheduledPurgeSurvivesAuditFailureAndRetainsRecoveryEvidence`
- `FileTransferServiceTest.scheduledPurgeAlsoSurvivesFailureBeforeSessionIteration`
- `ToolkitHttpServerTest.continuesClosingEveryResourceWhenUploadInterruptionAuditFails`
- `UsageJournalTest.brokenUsageDestinationCannotChangeBusinessResult`

这些用例故意制造写入/时钟/关闭失败，验证保留证据和继续关闭资源。它们不是客户服务器故障，也不等于运行输出毫无警告；原始日志和该次XML保留在本地验证目录。

## 不能据此宣称的内容

上述R1测试不能单独证明账号新规则、真实节点HTTP接线、持久任务和应用关联、全部既有功能迁节点、MySQL备份/单表还原、共享包和批量升级、Linux原生及多尺寸视觉验收。本基线不表示完整中控节点产品可交付，不表示已经发布或取得业务验收。后续阶段的新证据分别记录如下。

## R2 账号规则、独立复核与实际页面

登录证明签发不可由客户端构造、绑定签发服务实例的 `AccountService.SessionAuthorization`，保存同一次密码验证事务得到的不可变功能集。中控bootstrap和解锁读取该快照；业务准入同时校验当前账号、登录修订和服务器范围。功能调整不收回原会话和解锁，下一次登录更新；停用/删除推进会话修订以防重启用复活旧证明。仅重置二级密码时保留登录会话，实际设置状态和安全修订使操作/旧解锁失效。

普通账号由经理分别重置两种密码，无安全问题；Administrator不能作为重置目标，修改或删除引导文件后重新打开同一数据库也不会改掉现有管理员密码。中控登录页采用经理处理/完整重建的帮助流程，旧模式仅用于迁移尚未完成时的明确开发兼容入口。

独立复核发现并修复了重新引导期间会话失效丢失CENTER模式的问题：最后确认的模式独立保存；尚未确认时重新获取匿名运行上下文，不把未知值当旧模式；网络传入LEGACY/OTHER/null也不视为已验证旧模式。实际页面检查另补了帮助标题焦点，返回仍聚焦保留用户名的输入框。最终独立复核无残留问题。

| 验证 | 结果 | 证据 |
|---|---|---|
| 功能即时撤销旧行为，修改前 | 2项预期断言失败 | `20261102-121243-1a127568` |
| 同一回归，修改后 | 2项通过 | `20261102-121405-f8ffcc07` |
| 扩大账户/center/unlock集合 | 111项/12套，无失败、错误、跳过 | `.codex-tmp/test-runs/20261102-122420-adbd28df` |
| 加强后的管理员引导文件重新打开 | 1项新鲜复验通过 | `.codex-tmp/test-runs/20261102-122540-1e5bb6b3` |
| 前端首批修改集合 | 51项通过 | `.superpowers/sdd/task-R2-frontend-green.log` |
| 最终RootApp/LoginPage | 35项/2文件通过，包含模式丢失与键盘焦点回归 | `.superpowers/sdd/task-R2-help-focus-green.log` |
| 类型检查/静态构建 | 通过；已有大于500kB的chunk体积提示保留 | `.superpowers/sdd/task-R2-help-focus-build.log` |
| 机械UI检测 | 3个改变的UI源文件，结果为空数组 | Impeccable detector |

这些集合互相重叠，不能相加。修正时先观察到模式边界5个失败、非法模式3个失败及帮助焦点1个失败；最后代码通过相应回归。Java证据适用于未再改变的后端，前端修正后没有无意义重复Java全套。

实际以本地JDK8启动真实CenterRuntime，使用独立合成账户/节点和控制库；未连接HR服务器，也没有在界面提交授权或密码变更。最终静态构建 `index-6vQdGL_3.js` 经浏览器重新载入。管理员仅见管理导航；授权提示正确；登录、帮助、授权页完成1440x900、1280x720、1024x768三尺寸检查，没有页面横向溢出。浏览器实际焦点进入帮助H1，返回用户名输入框；未捕获控制台错误/警告。9张截图在本接手对话 `outputs/验证截图/R2-*.jpg`，均为合成环境。验证后关闭临时中控/标签，恢复视口。

R2只提供账户侧原子任务登记接口，尚不等于中央任务/资源锁/outbox的一次提交；项目计划独立于创建人也留待R4/R6实际调度实现。后续真实节点业务、MySQL备份、共享包和批量仍需完成。
