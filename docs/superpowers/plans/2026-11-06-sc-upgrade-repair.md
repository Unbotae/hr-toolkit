# SC 旧版程序包升级故障修复计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task.

**Goal:** 修复用户已确认的前端发布权限和重复 Tomcat 进程故障，并阻止缺少客户皮肤的前端发布。
**Architecture:** 沿 SC 已部署的 2a26eb8 单机版分支修复。复用 PackageUpgradeService 和 LinuxMiddlewareRuntime，增加必要的前端完整性与 systemd 身份验证。
**Tech Stack:** Java 8、现有 Maven/JUnit、Linux 原生接口。现有前端静态资源复用冻结包。

## Global Constraints

- 用户现场已恢复，无权重新执行业务包升级或业务启停进行试验。当前仅代码、隔离验证、修正版离线包，发布工具箱前基于确切现场和空闲状态验证。
- 中控工作区已暂停且存在未提交内容，所有修复只在本隔离旧版分支。不得重置主工作区。
- 前端临时目录可私有，正式发布树须具备 Nginx 读取所需的文件读和目录遍历权限。祖先权限、实际 Nginx 身份和核心登录资源均要检查，失败应明确，不能以root读取成功代替。
- 发布前按照绑定后端实际 GetCustTag 检查对应 CustStyle 客户目录与入口静态资源，防路径逃逸，缺失阻止替换。未知标识或无法验证须清楚拒绝，不能猜通用皮肤。验证 HTTP 内容时识别 HTML 回退。
- Tomcat 管理绑定实际 catalina.base/home，systemd 服务不能根据目录/服务名猜测。已发现 systemd 管理时只由该服务管理，查询/权限/关联含糊则失败，不回退脚本。
- 停止完成必须确认目标实例所有旧进程退出及HTTP/shutdown端口释放，启动后核对唯一实例、监听属 MainPID、正确cgroup、稳定期间 NRestarts 不增加。无 systemd 的真实脚本部署保持支持。
- 不将部署认证或现场配置带入源码/离线包，不写数据库业务数据或监控开关。
- 使用明确失败回归后修复，验证适当单测、真实 Linux 隔离权限/服务夹具，最后复核代码和发布包完整性。不得把夹具当SC真实业务账号登录验收。

## Tasks

- [x] T1. Middleware systemd discovery/control. Read existing runtime and component probe. Reproduce script fallback duplicate-start regression. Add narrowly scoped service/process inspector with bounded commands, exact target identity, MainPID/cgroup/socket ownership and stop/start stability. Test active/inactive services, ambiguity, failed commands, stale/duplicate processes, released ports, restarts and unmanaged fallback.
- [x] T2. Frontend publish permissions and customer-skin preflight. Reproduce 0700/0600 publication under restrictive umask, missing skin/static dependency and misleading HTML-200. Validate staged content before move, apply public static permissions and existing target ownership, verify actual nginx worker identities/ancestors. Preserve old tree until verification. Test rejection leaves old bytes, valid publish readable, rollback path uses same validations.
- [x] T3. Integration/review and offline delivery. Run targeted then appropriate full Java suite, retain red/green evidence. Reuse old bundled web resources. Review the entire diff, fix important issues, build offline JAR and desktop package with checksums and concise release notes. State actual validation boundaries and next deployment scope.
