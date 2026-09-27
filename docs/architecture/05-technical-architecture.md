# 技术架构

## 1. 架构目标

V2 使用模块化单体：部署仍是一个 JAR，但配置、能力、操作引擎和各业务模块有明确边界。选择模块化单体是为了保持现场部署简单，同时避免旧版巨型 Java 路由和巨型前端脚本继续扩张。

## 2. 工程结构

```text
hr-toolkit-console-v2/
├─ backend/
│  ├─ src/main/java/.../bootstrap
│  ├─ src/main/java/.../platform
│  │  ├─ auth
│  │  ├─ config
│  │  ├─ capability
│  │  ├─ operation
│  │  ├─ audit
│  │  ├─ notification
│  │  └─ storage
│  ├─ src/main/java/.../features
│  │  ├─ initialization
│  │  ├─ host
│  │  ├─ metrics
│  │  ├─ logs
│  │  ├─ middleware
│  │  ├─ dbupdate
│  │  ├─ dbterminal
│  │  ├─ dbbackup
│  │  ├─ packageupgrade
│  │  ├─ filetransfer
│  │  └─ terminal
│  └─ src/test/
├─ frontend/
│  ├─ src/app
│  ├─ src/components
│  ├─ src/features
│  ├─ src/design-system
│  └─ tests/
├─ distribution/
├─ docs/
└─ pom.xml
```

后端包内按 `api -> application -> domain -> infrastructure` 依赖方向组织。功能模块不能直接读取其他模块的文件或数据库表，只通过平台服务或显式接口交互。

## 3. 技术基线

### 后端

- Java 源码兼容 Java 8 字节码。
- Maven 构建可重复的 fat JAR，并生成依赖清单和校验值。
- 内嵌 HTTP 容器必须支持 REST、WebSocket、流式上传下载和子路径部署；具体实现先通过 Java 8 兼容与压力技术验证后锁定。
- JSON/YAML 使用正式解析器，不手写逐行解析 application.yml。
- DM/MySQL JDBC 驱动随包提供，按数据库类型隔离加载。
- Redis 使用随包 Java 客户端，不调用 redis-cli。
- SSH/SFTP 使用 Java 库，不调用系统 ssh/scp。
- Excel 使用流式工作簿生成，避免完整结果常驻内存。
- PTY 使用支持 Linux x86_64/aarch64 的随包实现；不满足时只禁用 Shell 能力。

### 前端

- React + TypeScript，构建后作为静态资源打入 JAR。
- 不依赖公网 CDN、远程字体或运行时包管理器。
- 图表使用本地打包的成熟图表库；终端使用 xterm 类组件；SQL 编辑器使用可离线打包的编辑器组件。
- 统一 API 客户端、错误映射、操作订阅和设计令牌，业务页面不能自行处理 Cookie 或拼接接口地址。

### 数据存储

- `hr-toolkit.yml`：人工可维护的配置和已验证快照索引。
- 嵌入式状态库：操作、步骤、通知、执行记录索引、计划和工件元数据。实现需支持 Java 8、x86_64/aarch64 和异常恢复；最终库通过技术验证锁定。
- 文件存储：指标 JSONL/压缩块、操作日志、上传临时文件、备份和升级工件。
- 配置和元数据写入使用事务或原子替换；不得出现半写配置。

## 4. 平台服务

### ConfigService

- 解析和保存工具箱配置。
- 保存 application.yml 解析快照和字段级指纹。
- 提供字段差异与依赖失效事件。

### CapabilityService

- 根据验证结果计算能力。
- 为前端提供状态和原因。
- 为后端风险操作提供统一守卫。

### UnlockService

- 二级密码校验、窗口令牌签发、主动锁定和失效。
- 不允许业务模块自行判断密码字符串。

### OperationEngine

- 创建操作、串行/互斥、步骤推进、日志追加、取消和断线重连。
- 后台任务使用受控线程池；不为每个请求创建无限线程。
- 每个步骤可重入或明确不可恢复；进程重启后统一标记中断。

### AuditService

- 把完成/失败/中断操作固化为执行记录。
- 支持日志游标、下载和保留清理。
- 只读查询不进入审计，风险操作不能绕过。

### NotificationService

- 管理提醒/警告、未读、时间线、恢复和处理。
- 接收资源阈值、自动任务和配置漂移事件。

### ArtifactService

- 统一管理备份、升级包、导出 Excel、上传和临时文件。
- 校验登记路径、大小、哈希、归属操作和保留策略。
- 下载只能通过已登记工件或经过权限复核的文件传输路径。

## 5. 适配器边界

- `HostProbe`：系统、CPU、内存、磁盘、Java。
- `ApplicationConfigParser`：数据库、Redis、日志和多数据源候选。
- `TomcatAdapter`：脚本、进程、端口、日志和应用阶段检测。
- `RedisAdapter`：连接验证、临时键、FLUSHDB。
- `DatabaseAdapter`：DM/MySQL 元数据、SQL、事务、取消和源代码读取。
- `UpdTabAdapter`：Runner 预检、执行和错误归类。
- `DmBackupAdapter`：SSH、dexp/dimp、传输、文件校验。
- `PackageAdapter`：ZIP/WAR/JAR 检查、备份、替换和注入。
- `FileSystemAdapter`：受当前 OS 用户权限约束的浏览、搜索、上传、下载、预览和重命名。
- `PtyAdapter`：Shell 会话、尺寸、输入输出和终止。

适配器返回结构化结果和原始日志，不把命令输出直接当领域对象。

## 6. API 形态

- `/api/auth/*`：登录、退出、二级密码解锁和锁定。
- `/api/init/*`：初始化草稿、检测、验证、完成。
- `/api/config/*`：设置、差异、重新识别和验证。
- `/api/capabilities`：菜单和按钮能力。
- `/api/metrics/*`、`/api/host/*`、`/api/logs/*`。
- `/api/operations/*`：创建、状态、日志、取消和工件。
- `/api/records/*`、`/api/notifications/*`。
- 每个业务模块只暴露领域 API，不复用通用任意命令接口。
- WebSocket：操作状态流、日志 tail、Shell PTY。断线后 REST 获取快照，再从日志游标续接。

所有 API 返回统一错误结构：错误码、用户摘要、字段错误、是否可重试、关联操作 ID。原始异常只在授权详情/日志中出现。

## 7. 关键实现

### 资源采集

- CPU/内存每 5 秒；磁盘每 30 秒；日志目录每天固定时间。
- CPU 读取 `/proc/stat` 两次累计差；内存读取 `/proc/meminfo` 并优先 `MemAvailable`。
- 指标先进入内存缓冲，每 30 秒批量追加；文件按日滚动，启动时恢复最近 7 天。
- 查询层输出 60 秒原始、1 小时 1 分钟聚合、24 小时 5 分钟聚合，并保留缺口。

### 日志读取

- 基于字节偏移增量读取，检测 inode/大小变化处理轮转和截断。
- 大文件历史查看分块读取；搜索流式扫描，支持取消和结果上限。
- 下载流式输出，不先把完整文件放入内存。

### 文件上传

- multipart 流式写入目标目录 `.part` 文件。
- 服务端累计大小超过 1.5GiB 立即终止并清理；不能只依赖浏览器限制。
- 成功后 fsync/关闭并原子改名；跨文件系统不支持伪原子移动时必须在日志中记录降级路径。

### 数据库终端

- 每个浏览器数据库会话独立 JDBC 连接和事务状态。
- SQL 拆分使用数据库方言感知解析，不按分号简单切割存储过程。
- 结果分页优先查询侧限制；完整 Excel 导出使用独立只读执行和流式写入。
- Statement.cancel 是尽力而为，取消结果必须等待驱动返回后确认。

### 程序包操作

- 解压前校验 Zip Slip、文件数、总展开大小和路径层级。
- 替换使用同文件系统临时目录和改名；旧包备份完成并校验后才清运行目录。
- 不自动回滚；失败保留现场和日志，用户从记录发起显式回滚。

### Shell

- 浏览器不直接运行命令；后端 PTY 绑定工作台启动用户。
- 输入输出通过 WebSocket 二进制帧传输。连接断开即释放对应 PTY；用户重新连接时创建新 Shell，不恢复旧交互进程或旧终端缓冲。
- 终端输出审计单独异步写入，达到上限不反压终端。
- PTY 原生库固定释放到已验证、由工作台启动用户拥有的运行目录，不使用不受控的系统临时目录；启动前单独验证该目录可写且允许执行。

## 8. 安全基线

- 会话 Cookie 使用 HttpOnly、SameSite，并在 HTTPS 场景启用 Secure。
- 修改类请求使用 CSRF 防护或同源令牌。
- 子路径部署时所有资源和 API 使用相对 base path。
- 文件路径在操作时重新规范化和权限校验；不信任前端传入的已验证路径。
- ZIP/WAR 条目拒绝 `..`、绝对路径、符号链接逃逸和异常展开比。
- 外部进程参数以数组传递；确需 Shell 的已验证固定模板与用户输入严格分离。
- 二级密码哈希、SSH 私钥权限、配置文件权限和敏感字段回显有自动测试。

## 9. 可观测性

- 工具箱自身日志按大小轮转，含启动、配置、任务和未捕获异常，不记录二级密码和服务器账号密码。
- `/api/health` 只表示工作台进程健康；`/api/readiness` 表示配置可读取和状态库可用，不把外部 DB/Redis 故障当工作台进程死亡。
- 每个操作日志带操作 ID 和步骤 ID，便于前台与文件对应。

## 10. 旧版迁移边界

- 不原地读取旧 runtime-config 作为已验证配置。
- 旧配置只可作为初始化候选，所有字段重新验证。
- UpdTab Runner 可作为独立随包工具迁移，但入口、错误处理和任务状态重新实现。
- 旧资源 JSONL、备份记录和执行日志不自动导入首版 V2；如需迁移另立一次性工具。
