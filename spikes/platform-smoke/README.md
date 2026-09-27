# Platform smoke

阶段 0 的隔离技术验证，不是 V2 生产代码。

当前覆盖：

- Java 8 字节码编译；
- Netty HTTP 健康接口；
- WebSocket Upgrade 握手；
- SQLite 文件创建、写入和回读；
- Pty4J 交互进程输入、输出和退出；
- Linux 窗口尺寸、Ctrl+C、UTF-8 和 vi 交互；
- WebSocket 到 PTY 的二进制输入输出桥接；
- WebSocket 断开清理、新会话重连和可配置空闲超时；
- Linux 普通用户、不可写当前目录、受限临时目录失败与恢复。
- SQLite 异常退出、并发锁和备份恢复；
- 1.5GiB 流式上传下载、断连清理和慢下载连接隔离；
- Java SSH/SFTP 密钥认证、严格主机密钥和取消清理；
- 多文档 YAML、DM/MySQL JDBC 驱动隔离、HR3 DM 与 Redis 连接；
- DM 手动事务及取消能力边界；
- Tomcat 进程、端口、WAR 与业务探针分层状态；
- Java 8 下 SXSSF 流式 Excel 导出。

本机执行：

```powershell
.\run.ps1
```

Linux 验证必须使用同一组源文件和依赖，在 x86_64、aarch64 上分别执行。Windows 通过不等于 Linux PTY 已验收。

hr3 x86_64 远端验证：

```powershell
python .\remote_hr3_pty_validate.py
python .\remote_hr3_appuser_validate.py
python .\remote_hr3_ssh_validate.py
python .\remote_hr3_jdbc_validate.py
python .\remote_hr3_db_session_validate.py
python .\remote_hr3_streaming_validate.py
python .\remote_hr3_excel_validate.py
python .\remote_hr3_state_probe.py
```

脚本只把验证文件放入 `/app/hr3/hr-toolkit-validation`，认证信息通过交互输入，不写入文件。`remote_hr3_appuser_validate.py` 需要以 root 建立权限场景，但实际 Java 测试进程均使用 `appuser`。

`remote_hr3_tomcat_state_validate.py` 会停止和启动 HR3 Tomcat，并在隔离备份后准备故障配置，只能在明确授权的 HR3 测试环境使用。2026-09-22 正常重启后业务许可证探针失败，脚本在写入故障配置前中止；再次执行前必须先恢复有效业务探针。
