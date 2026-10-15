# HR 运维工作台 V2

面向 HR 项目实施人员的离线 Linux 运维工作台。发布物为单个 Java 8 JAR，一套工作台只绑定一套 HR 应用；服务器发行版、路径、端口、CPU 架构和运行用户均不写死。

## 首版功能

- 服务器状态：CPU、内存、真实文件系统、应用日志目录占用和历史趋势。
- 主机与组件：系统、硬件、Java、当前应用数据库、Redis 和中间件信息。
- 日志中心：实时、历史、检索、下载、标记以及应用/Tomcat 日志清理计划。
- 中间件控制：Tomcat 查看/启动/停止/重启与三阶段校验，当前 Redis 逻辑库 `FLUSHDB`。
- 数据库：DM/MySQL 脚本升级、轻量数据库终端、完整结果 Excel 导出。
- DM 备份：SSH 调用数据库服务器原生 dexp/dimp，模式/表备份、计划、下载和保护性表还原。
- 程序包：前端 ZIP、Tomcat WAR、接口 JAR、TongWeb/BES WAR 配置注入及独立回滚。
- 文件传输、浏览器 PTY 终端、执行记录、提醒中心和 Linux 语句速查。

只读功能登录后直接使用。会修改文件、服务、缓存、数据库或计划配置的功能必须同时通过能力校验并在当前浏览器窗口输入二级密码解锁。

## 构建

Windows 开发机：

```powershell
.\tools\build.ps1
```

或直接执行：

```powershell
.\tools\apache-maven-3.9.9\bin\mvn.cmd clean package
```

产物为 `target/hr-toolkit-console.jar`，包含前端、Java 后端、DM/MySQL JDBC 驱动以及 PTY/SSH 运行依赖。
Java 8 专用的 PTY、JNA 和 SSH 构建依赖保存在项目内 `vendor/maven-repository`，不依赖构建机预装这些 JAR。运行时主要第三方组件及许可证见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。

## Linux 启动

推荐目录：

```text
/home/hrtoolkit/
├─ hr-toolkit-console.jar
├─ deploy/
├─ hr-toolkit.yml       # 首次启动后生成
├─ logs/
└─ work/
```

使用当前 Linux 用户启动：

```bash
cd /home/hrtoolkit
sh deploy/start.sh
```

停止：

```bash
cd /home/hrtoolkit
sh deploy/stop.sh
```

脚本默认监听 `127.0.0.1:18080`，基础路径为 `/hr-toolkit`。可通过 `HR_TOOLKIT_HOST`、`HR_TOOLKIT_PORT`、`HR_TOOLKIT_BASE_PATH`、`JAVA_BIN`、`HR_TOOLKIT_CONFIG` 和 `HR_TOOLKIT_WORK_DIR` 覆盖。`deploy/nginx-location.conf` 是 Nginx 子路径示例；`deploy/hr-toolkit.service.example` 是可选 systemd 示例，不要求必须使用 root 或 systemd。该示例使用 `KillMode=process`，避免只重启工作台时连带停止由工作台启动的 Tomcat。

启动验证默认等待120秒，`HR_TOOLKIT_START_TIMEOUT_SECONDS` 可设为1至3600秒。脚本核对自身启动日志和真实Java/JAR进程；有curl时再验证HTTP，无curl仍可启动但明确标注HTTP未验证。停止前核对进程身份，不凭陈旧pidfile终止其他进程。

直接启动也可：

```bash
java -Dfile.encoding=UTF-8 \
  -DHR_TOOLKIT_LOG_DIR=/home/hrtoolkit/logs \
  -Xms128m -Xmx512m \
  -jar /home/hrtoolkit/hr-toolkit-console.jar \
  --host=127.0.0.1 \
  --port=18080 \
  --base-path=/hr-toolkit \
  --config=/home/hrtoolkit/hr-toolkit.yml \
  --work-dir=/home/hrtoolkit/work
```

相对 `--config` 和 `--work-dir` 按 JAR 所在目录解析。正式部署建议使用绝对路径。

## 首次使用

首次启动会生成 `hr-toolkit.yml`、`work/` 和 `logs/`。默认登录账号和密码均为 `admin`，应先在 `hr-toolkit.yml` 修改登录密码，再完成浏览器初始化：

1. 指定唯一生效的应用 `application.yml`，绑定当前 HR 应用，并选择数据库及中间件类型。
2. 逐模块验证工作目录、数据库、Redis、日志、文件、终端和应用维护等能力。不可用模块可以跳过，不影响已通过的模块。
3. 需要 DM 备份时，填写数据库服务器 SSH 信息和 DM 安装目录，实际发现原生工具并验证目录。服务器密码只用于本次验证。
4. 确认模块汇总，设置二级密码和安全问题。后续可以在设置中修改绑定和重新验证，不必重装。

数据库与 Redis 密码允许保存到工具箱配置；Linux/SSH 密码只用于当次验证，不保存。工作台权限不会超过启动它的 Linux 用户。

## 运行数据

- `hr-toolkit.yml`：初始化快照、数据库/Redis 配置、阈值和计划。
- `work/`：指标、执行记录、提醒、上传、备份和程序包工件。
- `logs/hr-toolkit.log`：工作台运行日志；20MB 分卷、保留 30 天、总量上限 1GB。

所有生成文件应放在工作台当前用户有读写权限的目录。文件传输和终端遵循该用户的 Linux 权限，不尝试提权。

## 当前验证边界

本地两个隔离 Ubuntu x86_64 虚拟机已完成 Java 8/appuser、DM/MySQL 终端、跨节点 SSH 原生备份及回传、定时备份故障、PTY、日志、文件传输，以及标准 HR 前端/WAR/接口包升级和各自回滚的实测。详细证据及限制见 [Linux 实测记录](docs/technical-validation/2026-10-15-native-lab-acceptance.md)。

aarch64、WSL2 运行、其他发行版、物理异机和长期浸泡仍未实测；虚拟机测试不替代这些环境。HR 许可响应按测试约定作为应用启动层证据，不声称完成正式许可下的全部业务验收。

## 交付说明

离线发布包只包含运行、部署和第三方依赖说明；产品基线、开发计划、技术架构与设计规范保留在源码项目中，不作为服务器运行依赖。
