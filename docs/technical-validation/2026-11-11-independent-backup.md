# 独立达梦备份执行器实验

执行器在数据库服务器本机运行。以独立非 root 账号执行一次 `java -jar`，由现场原生调度器决定何时运行。执行器只读取自己的计划文件，调用数据库服务器已安装的 `dexp` 导出单一模式。业务数据库地址固定为 `127.0.0.1`，端口和模式由计划指定。

## 构建和配置

在仓库根目录用 Java 8 执行 `./tools/build-independent-backup.ps1 -JavaHome <JDK8路径>`，输出 `target/backup/hr-toolkit-backup.jar`。发行校验检查 Java 8 字节码、固定入口和独立包内容。常驻包与维护包仍各自构建。

备份运行账号需要拥有计划、凭据和输出根目录。计划和凭据文件为 0600，输出根目录为 0700。使用简短的绝对路径。凭据文件和计划分开放置。数据库账号按现场模式权限单独设置。密码放在私有凭据文件的 `password` 字段，登录名使用 `username` 字段。

```json
{
  "version": 1,
  "taskId": "hr2-backup",
  "schema": "HR_DEMO",
  "port": 5236,
  "dexpPath": "/opt/dameng/bin/dexp",
  "dexpOwnerUid": 0,
  "credentialFile": "/var/lib/hr-toolkit-backup/credential.json",
  "backupRoot": "/var/lib/hr-toolkit-backup/exports",
  "maxRuntimeSeconds": 43200
}
```

`dexpOwnerUid` 默认为 0。达梦安装包由独立的数据库软件账号持有时，填写现场核实的 UID。备份账号和软件属主必须不同。执行器检查原生工具、安装路径及动态库属主和写权限。可选的 `fileVersion` 传递达梦逻辑导出版本；设置前先确认数据库版本及恢复需求。当前使用固定单并行参数。

```bash
umask 077
/opt/jdk8/bin/java -jar /opt/hr-toolkit-backup.jar --plan=/var/lib/hr-toolkit-backup/plan.json
```

通过原生 `CONFIG_FILE` 传连接信息。命令行参数和环境不带数据库密码，临时连接配置属于备份运行账号。用现场调度器以同一备份运行账号执行以上命令。实验暂时手工安装计划和调度配置。

## 结果及异常收尾

| 退出码 | 状态 | 记录 |
| --- | --- | --- |
| 0 | `ARTIFACT_UNVERIFIED` | 原生程序退出为零并产生非空 DMP。产物和状态一并发布到 `tasks/<taskId>/unverified/<attemptId>/`，待核对原生摘要和恢复情况。 |
| 1 | `FAILED` | 原生程序失败、产物缺失或进程已确认终止。记录放在 `tasks/<taskId>/failed/<attemptId>/`。 |
| 2 | 配置或文件系统错误 | 查看私有计划、属主和权限。若已创建待核查标记，先走异常处理。 |
| 3 | `BUSY` | 该输出根内同端口与模式有正在执行的任务。 |
| 4 | `RECOVERY_REQUIRED` | 运行中断或状态仍待确认。保留待核查标记，后续调度继续拒绝执行。 |

默认时限 43200 秒，可在计划设为 1 至 86400 秒。超过时限时向本次直接子进程发终止信号，按需再发强制终止信号。确认退出后清理临时连接文件。每次尝试使用同一 `backupRoot` 下的 `locks/dm-<port>-<schema>.lock`。该锁使用 Java `FileChannel` 的操作系统锁。现阶段一个现场实验配置使用固定输出根。两个输出根之间和数据库升级操作之间的互斥仍待接入。

出现 `RECOVERY_REQUIRED` 时，先暂停该计划的调度，按尝试编号和工作目录确认对应的 `dexp` 进程已退出。保留诊断和残留数据用于排查，清理本次尝试遗留的临时连接配置后，再移走对应的 `.pending.json`。保留稳定的 `.lock` 文件。原生诊断保留在运行账号的私有目录，目前仅供本机检查。对外展示、下载和删除能力尚未接入。原生诊断内容在对外展示前需要专门的凭据处理。

111 上先验证原生 `dexp` 接受私有 `CONFIG_FILE`。随后用 systemd 临时定时器，以实验账号在维护中控未运行时调用实际 Java 8 包和已安装的 `dexp`。该次定时任务指向占位回环端口，预期报错 `-70028` 并生成私有失败记录。测试结束后移除了定时器和临时计划。

111 非 root UID 978 实测 12 项 Java 8 用例全部执行通过。覆盖超时终止、退出未知后保留待核查标记、重复任务互斥、私有文件和原生安装权限。相同成品的定时器测试确认终态和日志为 0600、诊断未出现本次合成密码、临时文件已移除。对应成品 SHA-256 为 `06e02c2ff872e64db8ed7e05dc488fcd54384b271b8af3941a2cfcafd7784321`。证据见 `111-s6-linux-backup-suite.json`、`111-s6-native-backup-final.json`、`111-s6-backup-probe-cleanup.json`。前后比对的 22 个进程、14 个配置和程序文件及 Nginx 配置一致。

同一成品在本机隔离的 Ubuntu x86_64 虚拟机以 UID 65534 连接新建达梦实验实例，使用模式自己的专用账号导出合成模式 `HTK_SEED`。测试用 `dexp` 的 SHA-256 与 111 原生工具一致。实际导出返回 0，生成 4,473 字节 DMP，原生摘要确认无警告。测试脚本用原生 `dimp` 将同一个 DMP 导入独立模式 `HTK_RESTORE`，回查一张表的两个固定值及总行数。证据见 `local-s6-native-dm-export-restore.json`。首次启动使用默认虚拟 CPU 时原生初始化因非法指令退出。改用完整虚拟 CPU 并延长新数据库首次启动等待后，完成全程。

执行器保持产物待核验语义。上述摘要和恢复由实验脚本核对。111 HR2 业务库导出、跨包互斥、原生诊断对外处理、固定计划和前台管理仍待完成。

[达梦 dexp 文档](https://eco.dameng.com/document/dm/zh-cn/pm/dexp-logical-export.html)
