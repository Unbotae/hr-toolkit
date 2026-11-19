# 主控与节点实验版离线部署

## 准备安装目录

在内网测试主机使用 Linux 和 JDK 8。把当前试用包解压到安装目录，并在解压目录核对 `SHA256SUMS`。JDK、安装目录、服务账号和预选端口按实际环境配置。界面监听默认放在回环，通过批准的内网访问方式进入。配对单独使用机器 TLS 端口。

```sh
cd /opt/hr-toolkit-experiment
sha256sum -c SHA256SUMS
/opt/jdk8/bin/java -version
```

每个主控和节点使用自己所有的 0700 工作目录。常驻和维护的工作目录、配对凭据及端口分别设置。示例主控地址 `192.0.2.10` 需要换成实际登记的内网地址。示例中的普通账号自有目录由安装人员在对应主机上准备。

## 常驻版

以常驻主控的专用账号在前台启动。若端口尚未配置内网转发，在主控本机打开回环入口。

```sh
umask 077
mkdir -p "$HOME/hr-toolkit/regular-center"
/opt/jdk8/bin/java -jar /opt/hr-toolkit-experiment/hr-toolkit-regular.jar \
  --role=center --work-dir="$HOME/hr-toolkit/regular-center" \
  --host=127.0.0.1 --port=18080 --node-host=192.0.2.10 --node-port=18081 --base-path=/hr-toolkit
```

1. 从主控工作目录的 `bootstrap-admin.txt` 读取首次登录信息，在 `/hr-toolkit/` 完成改密和二级密码设置，再创建节点邀请。向节点移交邀请时填机器地址，例如 `https://192.0.2.10:18081/`。节点运行账号保管邀请文件，权限设为 0600。
2. 若需读取日志，由安装人员在节点写入只读范围配置。日志别名对应允许读取的绝对目录。样例及文件属主见[节点日志范围](2026-11-11-node-read-channel.md)。
3. 以常驻节点账号执行下列命令。同一配对文件会保存配对后的机器凭据，继续使用原文件启动。

```sh
umask 077
mkdir -p "$HOME/hr-toolkit/regular-node"
/opt/jdk8/bin/java -jar /opt/hr-toolkit-experiment/hr-toolkit-regular.jar \
  --role=node --work-dir="$HOME/hr-toolkit/regular-node" \
  --config="$HOME/hr-toolkit/regular-node/node-enrollment.json" \
  --scope-config=/etc/hr-toolkit/regular-log-scope.yml
```

节点上线后，给测试实施账号授予该节点的服务器状态及日志权限。另用未授权账号核对范围；只允许显式许可的日志目录。长期部署用现场已有服务管理方式运行这两条命令，并核对退出和重开。

## 维护版

由维护主控的专用账号在批准窗口内手工启动。示例窗口最长 30 分钟，空闲 10 分钟关闭。

```sh
umask 077
mkdir -p "$HOME/hr-toolkit/maintenance-center"
/opt/jdk8/bin/java -jar /opt/hr-toolkit-experiment/hr-toolkit-maintenance.jar \
  --edition=maintenance --role=center --work-dir="$HOME/hr-toolkit/maintenance-center" \
  --host=127.0.0.1 --port=18180 --node-host=192.0.2.10 --node-port=18181 --base-path=/hr-toolkit \
  --window-seconds=1800 --idle-seconds=600
```

用维护版自己的浏览器入口初始化、邀请和配对。节点本机的私有目标配置最小可用为自己的 `nodeId`、`revision: 1` 和 `targets: []`。准备好该文件以及维护邀请后，再由节点账号启动。

```sh
umask 077
mkdir -p "$HOME/hr-toolkit/maintenance-node"
/opt/jdk8/bin/java -jar /opt/hr-toolkit-experiment/hr-toolkit-maintenance.jar \
  --edition=maintenance --role=node --work-dir="$HOME/hr-toolkit/maintenance-node" \
  --config="$HOME/hr-toolkit/maintenance-node/node-enrollment.json" \
  --targets-config="$HOME/hr-toolkit/maintenance-node/targets.yml"
```

1. 编制目标配置，登记数据库、程序发布和中间件的实际执行位置。目标和凭据由节点运行账号保管。用节点账号导出执行清单，然后停止维护主控，由中控账号先发布执行清单，再发布应用关联清单。配置与命令见[维护执行目标](2026-11-11-maintenance-admission.md#现场目标配置)。
2. 重开主控和节点。用实施账号从应用入口选择目标，完成个人二级解锁，再执行对应维护操作。通过应用入口访问关联数据库和直接操作数据库节点分别授权。
3. 结束窗口前锁定操作并查看在途任务。让维护窗口自动到期，或在终端向维护进程发送 SIGTERM。确认浏览器及机器端口均停止监听。已接收的备份由独立备份进程按本机记录收尾。

### MySQL 关系分析选项

启用 MySQL 关系分析时，主控和节点使用同一批维护 JAR。在节点用下一版清单修订号重新导出执行清单，然后更新主控应用入口的关联清单，使关联指向新的节点修订号。新导出的 MySQL 分析目标携带数据库类型，界面据此将字段影响固定为一层外键，隐藏源码候选选项。旧清单仍可读取，更新关联前沿用原表单。已登记的权限和运行账号继续适用。

## 数据库升级节点

执行数据库升级的节点还需要固定版本的 UpdTab 运行文件。交付目录的 `runtime/updtab/` 提供达梦和 MySQL 公用的运行器及各自的 JDBC 驱动。安装人员将整个目录复制到数据库主机的受保护位置，例如 `/opt/hr-toolkit-experiment/runtime/updtab`。目录及文件由 root 持有，目录权限 0755，文件权限 0644。节点仍以专用非 root 账号运行。节点启动时会校验实际使用的 JAR 摘要。

在节点私有清单根层设置 `databaseUpgradeRuntimeDirectory` 为上述绝对路径，设置 `databaseLockDirectory` 为与独立备份执行器共用的锁根目录。数据库目标应登记 `driver`（`DM` 或 `MYSQL`）、`host: 127.0.0.1`、端口、模式或库名、`credentialFile` 和 `databaseUpgrade: true`。配置文件及凭据文件仅由节点账号读取。以节点账号导出执行清单，确认出现 `DATABASE_UPGRADE` 后，再按上一节发布关联清单。

数据库锁目录用 `dm-<端口>-<大写模式>` 或 `mysql-<端口>-<大写库名>` 标识同一个数据库。MySQL 连接配置仍使用实际库名的大小写。在同一锁目录下，`state/` 属于备份账号，`upgrade-state/` 属于节点账号。两者使用同一个专用组和 0750 权限。组内账号需要能够读写由 root 持有的 0660 `operation.lock`。按[独立备份配置](2026-11-11-independent-backup.md)准备共享路径。数据库升级先用同一测试包试跑，再执行正式升级，通过数据库状态核对结果。

## 独立备份

在数据库主机上以独立非 root 账号准备计划、凭据、产物目录和调度目录。预配数据库共享锁及本机管理邮箱，备份执行器和维护节点引用同一个数据库资源。定时导出与读取管理请求使用不同触发器。两种发行启动示例、文件权限、加密和异常处理见[独立备份配置](2026-11-11-independent-backup.md)。

启用页面下载时，执行节点和处理管理请求的备份进程需在数据库主机的同一 Linux 网络命名空间内运行。下载数据通过本机 Unix 套接字在这两个独立账号之间传递。若服务另设私有网络，先用两端进程的 `/proc/<PID>/ns/net` 核对是否一致。达梦或 MySQL 的已登记回环端口也要在备份进程所在的网络命名空间内可达。

安装后先读取初始计划，再为合成数据库启用定时任务。关闭维护主控和节点，确认定时任务仍能生成备份。重开维护后核对同一条历史的执行编号、文件大小和下载 SHA-256。

## 升级、回退和撤收

- 升级程序前确认现场配对、配置版本及实际服务身份。保存当前 JAR、候选清单、独立工作目录、节点配置与备份调度状态的离线备份。确认没有活动任务后停服，再换成同一候选批次的成品。
- 需要回退时，先停新版本并保留新产生的任务和日志供核查，再用上一个已验证 JAR 和与它匹配的离线工作目录副本启动。数据库迁移后不能直接用旧 JAR 打开新工作目录。备份计划及产物按节点实物独立核对。
- 任务缺少可信终态时，按原编号核对节点进程、文件、数据库及回执。仅在满足对应[维护核查规程](2026-11-11-maintenance-admission.md)后解除占用，保留原任务号和核查记录。
- 撤收试用环境时，先等在途任务收尾，在两套主控内撤销本次试用节点的配对，再停维护和常驻运行进程。独立备份可按现场决定保留。停用备份时分别停止管理触发器和调度触发器，等待原生导出退出。核对浏览器端口、机器端口、活动用户进程和定时器。归档试用目录、清单及仅供授权人员读取的状态副本，凭据与产物按现场约定处置。
