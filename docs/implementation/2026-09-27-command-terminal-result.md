# V2 命令行终端实现结果

## 已实现

- pty4j真实PTY、Netty WebSocket和xterm.js终端，Shell固定使用工作台启动用户，不额外索取系统密码。
- 一次性30秒终端票据，避免把登录会话或二级解锁令牌放入WebSocket地址；每个连接创建独立Shell。
- 支持二进制输入输出、终端尺寸同步、交互式程序和会话主动结束；十分钟无输入或输出自动结束，断线后不恢复旧会话。
- 常用命令区只填入终端而不自动执行。会话写入统一执行记录，输出记录上限20MiB并带截断标记。
- PTY、JNA和xterm依赖全部打入离线单JAR，不要求目标Linux另行安装终端桥接服务。

## 验证

- 前端15个测试文件、54项测试全部通过；Java全量测试和`mvn clean package`通过。
- 本地Java 8单JAR真实启动后，浏览器完成登录、二级解锁、PTY连接、`whoami`执行和会话终止；桌面及752x734窄窗口无页面溢出。
- 最终JAR 15,478,369 bytes，SHA-256=`E8E0CF9EF202A36A2F4F51A0C2352F87820DA6E6BB9F7BFF75A82ED02E79665B`。
- Linux x86_64技术验证已覆盖`/bin/sh -i`、Ctrl+C、resize、UTF-8、vi和WebSocket；aarch64暂无环境，保持实现并待复测。
