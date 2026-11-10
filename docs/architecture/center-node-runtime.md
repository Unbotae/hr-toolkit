# 中控与节点运行接线（R3a，本地开发验证）

本说明对应 2026-11-02 接手基线。R3a 只开放节点登记、邀请文件下载、撤销、授权清单和主机环境采集。应用配置验证、数据库、安装包、文件、终端、计划等业务仍由后续任务迁移；登记或心跳不表示应用已验证。

普通启动默认是 CENTER：浏览器监听默认 `127.0.0.1:18080`，独立机器 TLS 监听默认 `0.0.0.0:18081`，工作目录默认 `work/center`。浏览器接口保持回环地址，由现场内网反向代理提供访问。机器地址只供内网节点访问，不提供公网发布或外部回连。也可以明确启动：

```sh
java -jar hr-toolkit-console.jar --role=center --work-dir=/path/to/center-work --host=127.0.0.1 --port=18080 --node-host=192.168.1.10 --node-port=18081 --base-path=/toolkit
```

经理完成首次密码设置后创建节点邀请，配对码固定十分钟有效且只能成功使用一次。下载时明确填写节点可访问的中控内网 HTTPS **机器端口地址**，例如 `https://192.168.1.10:18081/`；不能填写浏览器子路径，也不从转发头推断这个地址。下载文件 `node-enrollment.json` 包含固定中控证书指纹和一次性配对码，应交给该节点的维护人员保存到节点机器上：

```sh
java -jar hr-toolkit-console.jar --role=node --config=/path/to/node-enrollment.json --work-dir=/path/to/node-work
```

节点主动建立固定指纹的 TLS 通道，成功配对后原子替换本地邀请文件，保存机器凭据并移除配对码。不要把文件内容写入日志、URL、工单或源码。节点没有浏览器监听和账号库；主机采集使用生产 `NodeProbeWorker` 与同一 `NodeConnector` 的当前租约。工作线程先于连接器关闭，部分启动失败也清理两者。撤销后不能认证或续租，待回传结果仍重新检查撤销和浏览器会话。

CENTER 分支只建立账号、登记、会话、机器通道、采集代理和浏览器控制面，不实例化旧版本地业务服务。NODE 分支也不进入旧版启动。`--role=legacy` 暂时仅保留显式开发兼容入口；正式发布前的删除或更严格角色门禁、旧启动脚本和打包验收属于 R8，不能据此说明旧版能力已迁入节点。

## 浏览器接口

以下路径相对于 `--base-path`，写请求均要求当前 Cookie、同源校验、`X-CSRF-Token` 和 `application/json`。所有响应 `Cache-Control: no-store`，下载固定附件名。登录权限使用同一 `AccountService` 发出的 `SessionAuthorization`；浏览器不能提交账号、权限快照、执行器或实际主机目标。

| 接口 | 请求与响应 |
|---|---|
| `GET /api/admin/nodes` | 就绪经理；返回 `id,name,lifecycle,lastSeenAt,online,configurationStatus` 数组。保留 PENDING/REVOKED 历史。`configurationStatus` 当前明确为 `UNVERIFIED`，没有伪造的 `initialized` 测量值。 |
| `POST /api/admin/nodes/invitations` | 就绪经理；严格 `{name}`；201 `{nodeId,code,expiresAt,fingerprint}`，配对码只在此响应以及用户显式请求的邀请文件中出现。 |
| `POST /api/admin/nodes/{id}/enrollment` | 就绪经理；严格 `{centerUrl,code}`；200 JSON 附件 `node-enrollment.json`，包含 `centerUrl,centerFingerprint,nodeId,pairingCode`。中心不保存文件正文。生成器校验格式；一次性、过期及撤销校验由真实配对入口执行。 |
| `POST /api/admin/nodes/{id}/revoke` | 就绪经理；严格 `{}`；204，重复撤销仍 204；未知登记 404 `NODE_NOT_FOUND`。 |
| `GET /api/nodes` | 就绪运维账号，包括零功能账号；只返回当前账号范围中已登记的 `id,name,lifecycle,lastSeenAt,online`。不会授予采集权限。 |
| `GET /api/nodes/{id}/host-environment` | 就绪运维账号，登录快照须含 `host.read`，同时检查当前账号、服务器范围和节点在线状态。经理拒绝。只允许无正文、无查询参数的 GET。采集结束及异步送出前再检查。 |

主机响应是 `nodeId,collectedAt,system,hardware,javaRuntime` 的安全投影，移除 JVM 参数、命令速查、凭据和额外字段；磁盘项仅返回固定字段，原始采集异常改为安全提示。功能编辑在下次登录生效，当前节点范围变更立即生效。退出、停用、登录密码重置、会话空闲过期、二级密码待设置或节点撤销会阻止待送出的成功结果。

采集没有中控本机回退。典型错误为 401 `SESSION_EXPIRED`、403 `ACCESS_DENIED`、400 `INVALID_PROBE_INPUT`、503 `NODE_PROBE_UNAVAILABLE`、504 `NODE_PROBE_TIMEOUT`。缺少真实运行服务为 503 `NODE_SERVICE_UNAVAILABLE`；过多并发读取为 503 `NODE_PROBE_BUSY`。机器 broker 最长十秒、最多 256 个节点采集；浏览器最多 256 个待回包请求。等待不占 Netty I/O 或四个浏览器工作线程，没有线程逐请求增长。异步完成复用有界浏览器工作池。

R3b 账号授权选择器必须过滤经理清单的 `REVOKED` 项；后台授权目录也过滤已撤销节点。旧的账号专用测试夹具可以只提供 `id/name` 目录，缺少节点管理/采集服务时新操作明确不可用。

本地 Java 8 测试启动了两个真实节点子 JVM 和同进程真实中控，通过 TLS 调用生产采集器。测试专用 `user.name` 标记只证明请求到达两个不同 JVM，不证明不同物理主机、Linux 原生依赖、x86_64/ARM64 或正式部署验收。R3b 页面验收及 R8 全套、Linux、多机、离线包验收仍须另行完成。
