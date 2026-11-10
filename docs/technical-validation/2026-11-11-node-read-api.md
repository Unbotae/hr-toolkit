# 主控节点读取API：S3b1

本批将S3a已验证的节点只读操作接到主控浏览器API，并增加前端API/DTO适配。未接入页面，也不构成整个常规版、S3或完整goal交付。原单机标准版及SC没有更新。

## 固定接口与授权

| GET路径（相对主控base path） | 节点操作 | 业务权限 |
|---|---|---|
| /api/nodes/{id}/host-environment | host.environment | host.read（既有） |
| /api/nodes/{id}/metrics/current | metrics.current | metrics.read |
| /api/nodes/{id}/logs/sources | logs.sources | logs.read |
| /api/nodes/{id}/logs/{sourceId}/chunk?offset=&limit= | logs.chunk | logs.read |

前三项不接受query；片段只接受单一offset、limit，默认-1（文件末尾）、4096字节。拒绝GET body、重复/未知参数、路径或nodeId覆盖、非UUID来源、非法数值及超大limit。目标来自已校验路由，实际日志文件由执行节点的本机scope和不透明来源ID确定，主控不会替用户打开自己的文件。

每项检查它自身的权限，不额外要求host.read。功能沿用已确认的登录快照；账号当前状态、密码修订、首次设置、当前节点范围、节点注册/在线状态仍必须有效。采集后与实际HTTP响应交付前均复核，交付时再检查会话注销/空闲失效。管理员不能以管理角色直接执行业务读取。接口没有新增任意命令、文件路径、维护写任务或legacy fallback。

## 数据边界

中心只投影公开字段，加入经过授权的实际nodeId，去掉未知字段、凭据和原始节点错误。指标允许可选未知项为null，拒绝非数值、越界百分比、超出JS安全整数范围及不合理内存字节；日志目录/文件列表检查root关联、UUID、相对显示名及集合上限。片段必须匹配请求来源、偏移及大小，Base64是规范编码且字节数相符，EOF和truncated与请求/快照大小一致。

前端新增三个必填CenterApi方法与nodeReads投影层，身份不符返回固定NODE_IDENTITY_MISMATCH，格式异常为INVALID_NODE_READ。客户端在发请求前检查片段参数。decodeNodeLogBytes返回Uint8Array，未来页面应以持续TextDecoder和stream:true增量解码，不能把可能跨中文字符的每个片段分别转成字符串。相对显示名仅用于展示，不再作为任何文件读取参数。

独立审查发现前端漏校验truncated与offset/size的关系，已补两条失败回归（普通offset与tail伪造reset）再修正，前后端统一要求truncated === (offset > size)。一个非阻断的一致性项保留：backend检查usedBytes<=totalBytes，frontend目前分别检查数值范围；实际API已有中心硬校验。后续完整指标DTO接入时统一处理。

## 新鲜证据

所有证据位于核心工作区maintenance/toolkit-security-experiment-20261111。

- 新HTTP用例先观察到预期404失败（s3b-http-red.log），实现后4项新定向通过（20261111-053407-0d1ebe28）。
- NodeReadProjectionTest、CenterHostProbesTest、CenterNodeRoutesHttpTest共35项0失败0错误0跳过，包含原host共用路径的注销/禁用/过期/节点撤销/当前范围及延迟交付回归（20261111-053807-0fef282a，s3b-read-http-regression.log）。
- 前端实现子任务运行相关Vitest三文件105项通过、tsc -b通过。审查修复先红2失败/88通过，再绿105通过；主线程回读源码并完成独立复核。报告及源码哈希保存于s3b-validation.json，审查diff为s3b-frontend-api-review-r2.diff。
- Windows上真实CenterRuntime、浏览器HTTP与两个独立NodeRuntime子进程集成通过：正式登录、初始化个人密码、邀请/配对、固定TLS、实际主机/指标及日志不可用状态，无API mock（20261111-054107-7412446c，s3b-real-runtime-local.log）。Windows没有安全目录句柄，明确断言不可用，没有声称日志内容读取成功。
- 同一个集成方法在111既有新lab的htklab111普通用户下离线运行，通过主控HTTP实际读到各自scope内的中文日志字节、真实/proc指标，并拒绝把A来源ID用在B节点。OS身份依据runuser执行；R3A_NODE_0/1只是区分子进程的Java显示标记。111-s3b-http.json中exitCode=0、stderr为空、owned节点退出2、remainingLabProcesses=[]。本批验证组件只在新lab中运行，不是替换HR2工具箱或业务部署，也不是EHR↔111跨主机验收。
- 111本轮前后14个受保护文件、19个记录进程和共享Nginx哈希保持；证据111-s3b-before.json/after.json。没有操作业务Tomcat、Redis、数据库或SC。SSH已关闭。
- 前端API/DTO的spec/quality复核通过；主控HTTP/projection独立复核也通过，无待处理P0/P1/P2。代码审查没有代替测试或真实环境验证。

尚需页面接入、完整资源历史/磁盘和限定日志统计、日志历史分页/搜索/轮转展示、三尺寸浏览器，以及整个维护/独立备份/生命周期/发行物和OS隔离、跨机及真实HR2业务验收。进度以唯一项目主文档为准。
