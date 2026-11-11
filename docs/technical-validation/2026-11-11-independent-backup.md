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

通过原生 `CONFIG_FILE` 传连接信息。命令行参数和环境不带数据库密码，临时连接配置属于备份运行账号。手动执行与定时触发都使用数据库服务器上的共享资源锁。手动执行可用 `--database-lock-dir=<绝对路径>` 指定该主机预先配置的同一目录，缺省为 `/var/lib/hr-toolkit/db-locks`。

## 本机定时计划

为每个固定计划在同级预建与计划同属主的 0700 目录。例中是 `plan.json.schedule/`。计划启停、IANA 时区和每日时刻保存在该目录，独立于执行器输出目录。以下命令以备份账号执行。首次查看返回 revision 0，默认停用。更新按读取到的版本提交，过期版本返回退出码 5 和当前版本号。

```bash
/opt/jdk8/bin/java -jar /opt/hr-toolkit-backup.jar --plan=/var/lib/hr-toolkit-backup/plan.json --schedule-show
/opt/jdk8/bin/java -jar /opt/hr-toolkit-backup.jar --plan=/var/lib/hr-toolkit-backup/plan.json --schedule-set <<'JSON'
{"expectedRevision":0,"enabled":true,"zone":"Asia/Shanghai","time":"02:30"}
JSON
```

部署时由服务器管理员为该固定计划安装一个专用的原生定时触发器。systemd 服务示例使用备份账号和预配的共享组。

```ini
[Service]
Type=simple
User=hrtoolkit-backup
Group=hrtoolkit-db-locks
UMask=0077
NoNewPrivileges=yes
SuccessExitStatus=3
ExecStart=/opt/jdk8/bin/java -jar /opt/hr-toolkit-backup.jar --plan=/var/lib/hr-toolkit-backup/plan.json --schedule-tick
```

与服务同名的定时器每分钟调用一次。

```ini
[Timer]
OnCalendar=minutely
AccuracySec=1s
Persistent=true

[Install]
WantedBy=timers.target
```

执行器按计划时区判断，当日到时并取得资源锁后最多领取一次。资源正忙时后续触发可以重试。当日错过配置时间后，当天恢复运行仍可触发，前一天的任务不会补跑。调度领取失败会记录失败原因。停用时用当前版本将 `enabled` 设为 `false`。已经开始的导出会按自己的时限收尾，历史和调度领取记录保留。

定时设置绑定备份任务编号、本机端口、模式和输出根。更改这些字段时使用独立计划路径和独立调度目录，再按需启用。原目录的设置和执行日期继续保留。

## 数据库执行端共享锁

备份和维护节点使用同一个预配的注册目录。目录及祖先由 root 持有，组及其他用户无写权限。达梦本机目标按端口和大写模式名建立子目录，以下以 `dm-5236-HR_DEMO` 为例。

| 路径 | 属主与权限 |
| --- | --- |
| `dm-5236-HR_DEMO/` | root 和专用共享组，0750 |
| `dm-5236-HR_DEMO/operation.lock` | root 和同一共享组，0660，单一硬链接 |
| `dm-5236-HR_DEMO/state/` | 备份运行账号和同一共享组，0750 |

两个非 root 运行账号均有共享组权限。维护账号能锁定 `operation.lock` 和查明是否存在待核查标记，只有备份账号能写入 `state/`。保持稳定锁文件的 inode，运行时由 Java `FileChannel` 获取同一系统锁。维护节点的私有清单中将 `databaseLockDirectory` 指向同一路径。使用共享锁的清单内，达梦地址填写字面量 `127.0.0.1`。从旧清单加入锁目录时递增执行清单版本并重新发布关联，旧版本的范围指纹不会被沿用。

从输出目录内持锁的早期实验包切换时，先停用旧计划和触发器，确认旧执行器及其导出子进程均已结束。逐一检查曾使用的输出目录下的 `locks/*.pending.json`。如仍待核查，先在共享锁保护下将对应信息持久保存到新的 `state/backup.pending.json`。早期记录没有 `attemptDirectory`，可按原输出根下的 `tasks/<taskId>/.attempt-<attemptId>` 核对。新的活动标记确认写入后，将原标记归档为证据，移出原活动路径。已有未确认执行时，先完成核查再开放该数据库目标。恢复时同时确认旧活动路径和新活动路径已经处理，否则对应执行器仍会拒绝运行。

## 结果及异常收尾

| 退出码 | 状态 | 记录 |
| --- | --- | --- |
| 0 | `ARTIFACT_UNVERIFIED` | 原生程序退出为零并产生非空 DMP。产物和状态一并发布到 `tasks/<taskId>/unverified/<attemptId>/`，待核对原生摘要和恢复情况。 |
| 1 | `FAILED` | 原生程序失败、产物缺失或进程已确认终止。记录放在 `tasks/<taskId>/failed/<attemptId>/`。 |
| 2 | 配置或文件系统错误 | 查看私有计划、属主和权限。若已创建待核查标记，先走异常处理。 |
| 3 | `BUSY` | 共享注册目录内同端口与模式有正在执行的任务。 |
| 4 | `RECOVERY_REQUIRED` | 运行中断或状态仍待确认。保留待核查标记，后续调度继续拒绝执行。 |

默认时限 43200 秒，可在计划设为 1 至 86400 秒。超过时限时向本次直接子进程发终止信号，按需再发强制终止信号。确认退出后清理临时连接文件。共享锁覆盖指向同一注册目录的不同输出根和维护端已绑定的达梦关系读取。数据库升级操作尚待接入该锁。

出现 `RECOVERY_REQUIRED` 时，先暂停该计划的调度，并根据 `state/backup.pending.json` 的尝试目录确认对应 `dexp` 进程已经退出。保留诊断和残留数据用于排查，清理本次尝试遗留的临时连接配置后，再移走对应标记。保留 `operation.lock`。原生诊断保留在运行账号的私有目录，目前仅供本机检查。对外展示、下载和删除能力尚未接入。原生诊断内容在对外展示前需要专门的凭据处理。

111 上先验证原生 `dexp` 接受私有 `CONFIG_FILE`。随后用 systemd 临时定时器，以实验账号在维护中控未运行时调用实际 Java 8 包和已安装的 `dexp`。该次定时任务指向占位回环端口，预期报错 `-70028` 并生成私有失败记录。测试结束后移除了定时器和临时计划。

111 非 root UID 978 实测 12 项 Java 8 用例全部执行通过。覆盖超时终止、退出未知后保留待核查标记、重复任务互斥、私有文件和原生安装权限。相同成品的定时器测试确认终态和日志为 0600、诊断未出现本次合成密码、临时文件已移除。对应成品 SHA-256 为 `06e02c2ff872e64db8ed7e05dc488fcd54384b271b8af3941a2cfcafd7784321`。证据见 `111-s6-linux-backup-suite.json`、`111-s6-native-backup-final.json`、`111-s6-backup-probe-cleanup.json`。前后比对的 22 个进程、14 个配置和程序文件及 Nginx 配置一致。

同一成品在本机隔离的 Ubuntu x86_64 虚拟机以 UID 65534 连接新建达梦实验实例，使用模式自己的专用账号导出合成模式 `HTK_SEED`。测试用 `dexp` 的 SHA-256 与 111 原生工具一致。实际导出返回 0，生成 4,473 字节 DMP，原生摘要确认无警告。测试脚本用原生 `dimp` 将同一个 DMP 导入独立模式 `HTK_RESTORE`，回查一张表的两个固定值及总行数。证据见 `local-s6-native-dm-export-restore.json`。首次启动使用默认虚拟 CPU 时原生初始化因非法指令退出。改用完整虚拟 CPU 并延长新数据库首次启动等待后，完成全程。

执行器保持产物待核验语义。上述摘要和恢复由实验脚本核对。111 HR2 业务库导出、原生诊断对外处理、面向现场安装的长期计划和前台管理仍待完成。

共享锁实测先核对 111 的 81 端口、HR2 启动 PID 和 `DMDEMOTEST` 配置。`/app/hr2` 归业务部署账号持有，实验锁放在 `/var/lib` 下的独立临时目录。维护成品以 UID 978 导出带锁范围指纹的清单，缺少共享锁配置的本机达梦清单被拒绝。另一个非 root 身份持锁或放置待核查标记时，维护端在 JDBC 打开前停止。释放后实际成品返回 `DMDEMOTEST` 的 2,424 张可见表。现场只读取元数据，使用既有应用登录经标准输入传入，独立的只读数据库授予待验。证据 `111-s6b-maintenance-guard-probe.json`。

Java 8 五套维护定向测试共 75 项，67 项通过，8 项环境能力检查在 Windows 跳过。共享锁 Linux 专用测试在本机隔离虚拟机完成，适用平台合计覆盖 8 个共享锁用例。常驻包和维护包通过发行检查。本机维护成品的三个浏览器尺寸继续完成原有 H2 关系查询链路，证据 `maintenance-package-browser-k5OGUr/verification.json`。

111 上以 Java 8 和 UID 978 执行最终备份成品的 33 项测试，全数通过。现场临时定时器实际触发两次，已安装的 `dexp` 仅执行一次并在空闲回环测试端口返回预期错误。第二个非 root 身份能持同一把锁，但不能写备份状态。忙碌与待核查均保留当日领取资格。更换输出根无法避开共享锁和标记。替换计划文件无法继承旧的启用设置。停用后保留执行记录，过期版本修改被拒绝。证据 `111-s6b-schedule-lock-final.json`、`111-s6b-backup-suite-final.json`。备份成品 SHA-256 为 `7c62f34ecda1b47e65fec0c0bea7151cf795ff400d53d769d5f9508fde5a6edb`，维护成品 SHA-256 为 `5abf98878c731e9038b01c2a0e5494396a3c93c245f58fc3d6e9eafbc5d1ed57`。

## 本机管理请求和回执

为每个固定计划预建一个本机共享目录，由 root 和专用共享组持有，模式为 0750。祖先目录由 root 持有，组和其他用户无写权限。目录内文件只创建一次，运行账号只能按自己的角色写入文件内容。

| 文件 | 属主与权限 |
| --- | --- |
| `request.slot` | 维护节点账号和共享组，0640 |
| `response.slot` | 备份账号和共享组，0640 |
| `worker.lock` | 备份账号和共享组，0600 |
| `plan.binding` | root 和共享组，0640 |

两个消息文件和工作锁初始为空。绑定文件保存固定标识、资源标识和计划文件路径三个 UTF-8 字段，以 NUL 字节分隔，计算小写 SHA-256 后写入，末尾可带一个 LF。下面用独立示例说明摘要的输入。维护账号可用共享组读取回执。备份凭据、产物和原生诊断保留在备份账号私有目录。

```bash
printf '%s\0%s\0%s' 'hr-toolkit-backup-mailbox-v1' \
  'hr2-backup:5236:HR_DEMO:/var/lib/hr-toolkit-backup/exports' \
  '/var/lib/hr-toolkit-backup/plan.json' | sha256sum
```

备份账号可用单独的原生定时器触发以下入口，即使计划停用或另一个任务正在执行导出，仍能处理管理请求。

```bash
/opt/jdk8/bin/java -jar /opt/hr-toolkit-backup.jar --plan=/var/lib/hr-toolkit-backup/plan.json --management-tick --management-dir=/var/lib/hr-toolkit/backup-management/hr2-backup
```

分别注册管理与导出触发器。导出触发器只调用 `--schedule-tick`，避免管理文件的操作系统等待影响备份。消息文件使用长度、SHA-256 和非阻塞文件锁。半写入、摘要错误或占用中的请求等后续触发处理。带有效期的请求只接受 `READ_PLAN`、`UPDATE_PLAN` 和 `LIST_HISTORY`。更新需要当前版本，最近一次已生效的修改可在丢失回执后用原请求重发。计划修改、最后管理请求和调度领取状态保存在同一版本化私有文件。每个通道一次承载一项请求，发送端按计划串行提交并核对回执的请求编号和摘要。 [Linux 文件租约](https://man7.org/linux/man-pages/man2/F_SETLEASE.2const.html)

历史回执最多包含最近 30 条有效登记，最多检查 4096 个目录项。验证记录归属、终态及产物大小后，只返回尝试编号、状态、固定原因、时间和可用大小。产物依然保留待核验标记。

降级到早期备份 JAR 前先停用两种触发器并确认正在运行的任务已结束。若计划刚通过本机通道修改，使用当前 JAR 的 `--schedule-set` 按当前版本再次写入需要保留的启停及时刻，清除早期版本无法识别的回执编号。此操作保留最近调度领取日期。保留管理文件和原计划记录用于审计。

成品 `hr-toolkit-backup-s6c-d8a0f31b01ac.jar` 在本机隔离 Ubuntu x86_64、Java 8 虚拟机中以两个不同的非 root 身份完成请求和回执。通过实验发起器查看并更新计划，人为破坏回执后重发，原计划只更新一次。过期、附带路径、同编号改内容和使用另一份计划文件都无法写入。历史回执返回已登记原生失败的公开字段。独立导出在管理进程等待维护账号持有的 Linux 文件租约时仍启动真实 `dexp`，测试端口为空闲回环端口，返回预期错误 `-70028`。证据 `s6c-local-backup-mailbox-final.json`。

同一成品 SHA-256 为 `d8a0f31b01ac865d5b5f35c9f788feb7f4762648c115870830337c90d723191d`。Java 8 非 root 备份套件 57 项通过。另行验证本机通道的 Linux 套件 7 项通过，1 项 Windows 专用测试跳过。Windows 构建 65 项中 13 项通过，52 项按环境跳过。常驻和维护包分别通过发布检查。备份回归首轮在自定义私有临时目录中暴露旧权限用例隐式依赖系统临时目录的权限，现已给夹具明确设置组可写权限。

## 从维护工作台管理备份

由部署人员在数据库执行节点 D 的私有目标清单登记每个固定计划。下例展示备份部分，`nodeId` 和 `revision` 使用现有节点登记值。由部署人员生成并私下保存 32 字节随机 `scopeKey`，以 64 位小写十六进制填入。绑定摘要与本机管理目录内的 `plan.binding` 一致。

```yaml
nodeId: database-node
revision: 1
scopeKey: '<64 位小写十六进制>'
targets: []
backupTargets:
  - targetId: hr2-backup
    resourceId: hr2-db-resource
    mailboxDirectory: /var/lib/hr-toolkit/backup-management/hr2-backup
    mailboxBinding: '<plan.binding 的 64 位小写十六进制摘要>'
```

使用维护包原有的 `export-execution` 命令导出节点清单，再用 `publish-execution` 和 `publish-entry` 离线登记。导出清单包含固定操作、目标和范围指纹。浏览器选择应用入口 A 下登记的目标，由中控派发给 D。同一入口别名的备份操作指向同一执行节点、执行清单版本和本地目标。备份任务在同一个规范资源标识上排队。

计划读取和修改使用 `db.backup.schedule`，历史读取使用 `db.backup.mode`。每次提交验证当前浏览器窗口的二级解锁。计划修改只提交启停、时区、每日时间和当前计划版本。执行节点验证已登记范围与租约，将请求交给同机独立备份账号。备份账号按实际 Java 时区库验证时区，按版本修改计划，并在发布前再次确认请求有效。页面显示独立执行器返回的版本及状态。

已接收、尚未交给备份账号的任务遇到启动条件失效时，节点生成安全失败回执并释放占用。已开始的修改如遇失联、进程退出或回执无法确认，节点记录结果未知并保留占用。实施人员可以凭任务编号核对独立计划和审计，再处理占用。中控派发后若节点从未留下接收记录，仍需人工核对；中心保留已派发状态和占用。原生定时器继续按独立配置运行。历史文件的下载和删除仍待接入。

更新维护包之前，结束维护窗口，核对已派发任务并备份中控和节点的私有工作目录。此版本升级中控库至 V10、节点日志库至 V4。旧维护包会拒绝打开更高版本的库。需要回退时，在相关进程退出后将旧 JAR 与对应的升级前工作目录一同恢复，并单独核对这期间在备份账号下已提交的计划版本和独立调度状态。

本阶段 Java 8 定向回归发现 192 项用例，Windows 执行 156 项全部通过，36 项依平台条件跳过。本机隔离 Linux 下，独立备份包非 root 测试 59 项全部通过，另有 7 项测试通过真实文件属主与两个执行身份验证管理通道。Java 8 三种发行包通过内容裁剪检查。常驻发行包没有备份页面、节点管理通道或备份执行器。Edge 用成品维护包和本地 H2 夹具回归数据库关系的三个窗口尺寸。全量前端测试 704 项中 692 项通过，其余 12 项在实验起点 `9888365` 同样失败，涉及旧密码恢复页面和节点邀请文件断言。

成品备份工作台在隔离 Ubuntu x86_64 中以三个不同的非 root 身份尝试端到端联调。浏览器完成登录、入口选择、二级解锁和提交，中心持久记录派发。两次运行均停在「已派发」，执行节点没有持久接收记录，备份请求与回执文件为空。第二次浏览器等待 140 秒，中控仍有一项资源占用及一项账号占用。仅据此能确认中控落盘至节点落盘之间存在失联窗口。尚未确定是回包超时、续租竞态还是其他传输错误。证据为 `s6d-linux-dispatch-gap.log` 和 `s6d-backup-linux-z0scPs/browser-failure.json`。计划保存与关闭维护端后的历史回读没有完成这次端到端验收。

[达梦 dexp 文档](https://eco.dameng.com/document/dm/zh-cn/pm/dexp-logical-export.html)
[systemd 定时器](https://freedesktop.org/software/systemd/man/latest/systemd.timer.html)
