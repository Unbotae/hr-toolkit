# 阶段 0 首轮技术验证

日期：2026-09-22

## 验证边界

- 本轮只验证候选基础技术，不代表 V2 功能已经开发。
- 远端允许目标仅为 `111.228.1.214:/app/hr3`。
- `hr1`、`hr2`、`hr4`、`hr5` 禁止改动。
- 达梦 5236 实例禁止停止或重启。

## 已验证

| 项目 | 环境 | 结果 | 证据 |
| --- | --- | --- | --- |
| Java 8 字节码 | Windows，本机 JRE 1.8.0_202 | 通过 | `PlatformSmoke.class` 为 major version 52 |
| HTTP | Windows，本机 Java 8 | 通过 | Netty 随机端口 `/health` 返回预期内容 |
| WebSocket 基础链路 | Windows，本机 Java 8 | 通过 | `/ws` Upgrade 握手返回 101 |
| SQLite 持久化 | Windows，本机 Java 8 | 通过 | 创建文件、建表、写入和回读通过 |
| SQLite Linux x86_64 | `111.228.1.214:/app/hr3`，OpenJDK 1.8.0_492 | 通过 | 创建、建表、写入、回读和测试清理通过 |
| PTY Java 8 兼容 | 依赖静态检查 | 通过 | `pty4j-0.12.10-jdk8` 主类为 major version 52 |
| PTY 架构包 | 依赖静态检查 | 通过 | JAR 同时包含 Linux x86-64、aarch64 原生库 |
| PTY 基础交互 | Windows，本机 Java 8 | 通过 | 启动交互进程、写入命令、回读标记并正常退出 |
| PTY Linux x86_64 | `111.228.1.214:/app/hr3`，OpenJDK 1.8.0_492 | 通过 | `/bin/sh -i` 启动、输入、回读和退出通过 |
| PTY 终端行为 | `111.228.1.214:/app/hr3`，OpenJDK 1.8.0_492 | 通过 | 尺寸调整、Ctrl+C、UTF-8、vi 写入/保存/退出通过 |
| WebSocket-PTY | `111.228.1.214:/app/hr3`，OpenJDK 1.8.0_492 | 通过 | HTTP Upgrade、掩码帧、二进制输入/输出、尺寸控制和退出通过 |
| 普通用户运行 | hr3 `appuser` + OpenJDK 1.8.0_492 | 通过 | Netty、SQLite、PTY、Ctrl+C、UTF-8、vi 和 WebSocket-PTY 均以 `appuser` 运行通过 |
| PTY 运行目录 | hr3 `appuser`，显式 `pty4j.tmpdir` | 通过 | 原生库只释放到工作台授权目录且属主为 `appuser`；不可写目录明确失败，修正后恢复 |
| 不可写当前目录 | hr3 `appuser`，当前目录 `root:root 755` | 通过 | PTY 使用独立授权运行目录时仍可启动和交互，不要求当前目录可写 |
| 状态临时目录 | hr3 `appuser`，显式 `java.io.tmpdir` | 通过 | 不可写目录明确报 `AccessDeniedException`；恢复授权目录后 SQLite 全链路通过 |
| PTY 会话生命周期 | Windows/远端 hr3 Java 8 | 通过 | 断线后会话计数归零，新连接可用，空闲超时关闭会话 |
| SQLite 异常恢复与并发 | Windows/远端 hr3 `appuser` | 通过 | 未提交事务中强制退出后完整性为 `ok`；已提交数据保留，未提交数据不存在；双写者锁竞争后可恢复；关闭状态备份和恢复通过 |
| HTTP 大文件流式传输 | hr3 `appuser`，Java 8，`-Xmx64m` | 通过 | 精确 1.5GiB 上传和下载成功；超限请求为 413；断连清理 `.part`；测试后空间恢复 |
| HTTP 慢连接隔离 | Windows/远端 hr3 `appuser` | 通过 | 8 个不读取正文的下载连接存在时，健康请求仍可响应；64MiB 测试结束无 `.part` 残留 |
| Java SSH/SFTP | hr3 `appuser`，Java 8 | 通过 | Java 生成 RSA3072 密钥、严格主机密钥、目录读取、32MiB 上传/改名/下载/校验和通过；取消后临时文件清理 |
| 多文档 YAML | hr3 `/app/hr3/config/application.yml` | 通过 | SnakeYAML `loadAll` 解析并去重唯一有效数据库和 Redis 配置；单文档读取方案已排除 |
| JDBC 驱动隔离 | Windows/远端 hr3 Java 8 | 通过 | DM/MySQL 驱动由独立类加载器加载；DM 当前配置连接和 `select 1` 通过；MySQL 仅验证驱动，未连接真实实例 |
| Redis 配置探针 | hr3 `appuser` | 通过 | 从唯一有效配置连接、PING、选择当前逻辑库、临时键写读删通过；未执行 `FLUSHDB` |
| DM 手动事务 | hr3 当前程序数据库用户 | 通过 | 临时测试表内回滚后 0 行、提交后 1 行，测试表随后删除 |
| DM 语句取消 | hr3 当前 DM 驱动/实例 | 受限 | `Statement.cancel()`、3 秒查询超时及 `SP_CANCEL_SESSION_OPERATION` 对 `SLEEP` 均未提前结束，语句约 12/20 秒后自然完成 |
| Tomcat 分层状态 | hr3 Tomcat + Nginx 82 | 通过 | 进程、8082、WAR 部署、HR 应用响应和许可状态可分层；正常启动、错误数据库端口失败及精确恢复均已验证 |
| 流式 Excel | Windows/远端 hr3 `appuser`，Java 8，`-Xmx128m` | 通过 | POI 5.5.1 SXSSF 生成 100000 行 x 16 列 XLSX，约 5.86MB，行数校验和临时目录清理通过 |

可重复测试入口：`spikes/platform-smoke/run.ps1`。

## 已排除

`pty4j-0.13.4` 主类是 major version 55，需要 Java 11，不能进入 Java 8 运行基线。首轮候选改为专门发布的 `0.12.10-jdk8`。Linux 首次执行因缺少 `jtermios/JTermios` 失败，补入其 POM 声明的 `purejavacomm-0.0.11.1` 后通过；该依赖位于 JetBrains 依赖仓库，发布构建必须固定归档，不能指望现场联网下载。

Jetty 9.4 虽能运行在 Java 8，但已结束社区支持，不作为新工程首选。当前 HTTP/WebSocket 候选继续采用 Netty 4.1 分支，并在锁版前补充许可证、上传下载背压和长期运行测试。

## 未验证或受环境阻塞

以下项目仍属于首版开发范围。当前结论只表示缺少对应真实环境，不表示取消、延期或默认禁用；开发时必须保留完整代码路径、运行时探针和复测入口，取得环境后补做真实验收。

- Linux aarch64 上的 PTY 启动、终端行为和 WebSocket 整链路；当前无 aarch64 测试环境，JAR 内含原生库不等于运行验收。
- 真实挂载参数为 `noexec` 的文件系统；当前 hr3 根挂载为 `rw,relatime`，未伪造等价测试。
- SQLite 人为损坏文件后的恢复策略；异常退出、并发锁和关闭状态备份恢复已经通过。
- Nginx 反向代理下的 1.5GiB 上传、长时间稳定性和后台任务断线续接；直连流式传输和慢连接隔离已经通过。共享 Nginx 不在本轮可修改范围内。
- 真实 MySQL 实例连接、事务和取消；当前只具备驱动加载证据。
- 有效注册码下的登录页与登录后业务探针；当前只验证到 HR 应用明确响应“机器码不匹配”，许可可用性作为独立状态保留。
- 24 小时以上持续运行、浏览器 UI 和响应式截图；V2 尚无可启动页面。

## 远端状态

本轮早期的 SSH 22/81 和 HTTP 80 探测曾超时；后续 SSH 22 恢复可达并完成认证。只读核对确认主机为 `lavm-lmy2ii3ngx`、`x86_64`，hr3 Tomcat 使用 OpenJDK `1.8.0_492` 且配置指向 `/app/hr3/config/`。

早期非侵入验证阶段 Tomcat PID 均为 `966881`、Redis PID 均为 `2667474`。后续按用户授权执行 HR3 正常停止和启动，Tomcat 新 PID 为 `2651125`；未停止或重启 Redis 与 5236 数据库实例。数据库测试只连接 HR3 当前模式，创建并删除唯一临时表。远端证据见 `../../../HR项目档案/evidence/remote-hr3-v2-platform-smoke-20260922.md`。

SQLite 首次 Linux 复测在 Java 默认 `/tmp` 生成了一个测试目录，超出本轮文件边界。已安全核对并清理该目录，随后将 `java.io.tmpdir` 固定到 hr3 隔离验证目录，且测试自行清理数据库文件。修正后完整复测通过。

`appuser` 受限目录脚本第一次加入生命周期测试时，因脚本未上传本轮新编译 class，远端报 `ClassNotFoundException`；补齐上传步骤后完整重跑通过。该失败属于验证工具组装错误，不是普通用户兼容失败。

## Tomcat 启动、失败与恢复

重启前，8082 直连和 Nginx 82 的 `GetCustTag` 都返回 `peccbj`。正常停止并启动 HR3 后：

- 约 12 秒时 8082 已监听；
- Tomcat 日志记录 WAR 在 33.139 秒部署完成，Server startup 为 33.212 秒；
- 约 36 秒时直连和 Nginx 82 均为 HTTP 200，正文是“机器码不匹配”的 HR 应用响应；
- 用户确认该现象只代表重启后机器码与注册码不匹配，可视为 HR 应用正常启动，许可状态单独显示；
- 当前配置与测试前备份均为 8075 字节，SHA256 完全一致，文件时间和属主未变化。

随后把 HR3 唯一 DM JDBC URL 的 5236 临时替换为不可用的 59999，并执行完整重启。Tomcat 进程和 8082 监听均出现，但约 24 秒后直连及 Nginx 82 的应用入口为 404，持续 120 秒仍未进入应用已启动状态，正确归类为 `APPLICATION_NOT_READY`。恢复原配置并再次启动后，约 39 秒恢复 HR 应用明确响应；配置 SHA256 复核一致，隔离备份和验证目录已删除。

启动监测据此区分“Tomcat 进程”“连接器监听”“HR 应用响应”“许可可用”。只有 HTTP 200 不足以判定应用启动；必须匹配预期业务值或已知的 HR 应用状态响应。机器码不匹配计入“应用已启动、许可不可用”，不再归类为启动失败。

## 数据库取消边界

达梦官方文档确认 `SLEEP(time)` 的单位为秒；当前环境用它进行低负载取消验证。`Statement.cancel()` 调用本身没有报错，但 20 秒语句完整执行；`setQueryTimeout(3)` 对 12 秒语句也未生效；另一个连接调用 `SP_CANCEL_SESSION_OPERATION` 无报错，但同一 20 秒语句仍完整执行。首版按钮必须显示“取消请求是否真正终止”，不能把调用 API 成功等同于 SQL 已停止。后续可以针对真实长查询继续验证数据库会话级取消，但不能承诺与原生客户端完全一致。

## Excel 候选

候选锁定在 Apache POI 5.5.1 的 SXSSF。POI 5.x 支持 Java 8，SXSSF 通过滑动窗口和临时文件降低内存占用。本轮在 Windows Java 8 与 hr3 Linux Java 8 上均以 128MiB 堆生成 100000 行、16 列的 XLSX，并核对工作表实际行数；测试产生的 XLSX 和临时目录均删除。完整结果导出仍需在生产实现中增加磁盘预检、结果上限、浏览器断开清理和数据库重复执行策略。
