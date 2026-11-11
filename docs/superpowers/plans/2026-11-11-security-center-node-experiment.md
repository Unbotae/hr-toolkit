# 安全中控节点实验版 Implementation Plan

> 执行方式：按executing-plans逐项实现；用户已授权自主实验，阶段复核不要求用户离开期间逐次确认。任务brief在对应任务开始前补充实际文件/API和红绿用例；不能把未接通的模块视为验收完成。

**Goal:** 完成用户可体验、可审查的独立安全中控节点实验版，满足同日规格和active goal全部要求。

**Architecture:** 复用当前中心账户/注册/TLS/探针基线，分离常规和维护运行模式；添加持久作用域任务协议和独立离线备份执行器。节点是唯一业务执行端。

**Tech Stack:** Java8、Netty、H2、React/TypeScript、现有公司升级运行时及DM原生工具；不增加目标机Node/Python运行依赖。

## Global Constraints

- 规格：`../specs/2026-11-11-security-center-node-experiment.md`；user本轮授权优先旧暂停/仅本地限制。实验分支不合并main。
- 原中控733个源码/资源文件完整快照位于核心工作区maintenance/toolkit-security-experiment-20261111，源工作树保持不变；SC单机树不修改。
- 所有业务目标为重新验证过的111 HR2；EHR只使用新建隔离资源。配置、密码、证书、运行数据、DMP、日志不得入Git。
- 新行为先观察有意义的失败，再实现并做受影响检查。Java构建用Java8并串行，前端build/typecheck依赖顺序执行。
- 独立任务完成后做代码及安全复核；真实流程和所有goal要求验证完成前不标记完成。

## 顺序与验收

- [x] S0 保存tracked/untracked完整基线、验证哈希及原树未变，创建独立实验工作树/分支。
- [x] S1 运行后端全量和前端typecheck/全量基线，完成暂停时R3b的稀疏DTO问题；形成实验规格/威胁模型和运行模式边界测试。实际Java8中心+双节点及三尺寸浏览器取证完成，详见同日technical-validation。
- [x] S2a 启动及中心授权准入：默认REGULAR、分开默认配置/工作目录、拒绝LEGACY/重复选项；中心账号创建/授权更新、会话投影及解锁与本地运行模式相交，前端菜单/授权编辑同步。
- [ ] S2b 节点侧运行模式强制与独立构建：节点本地权限/作用域不能由中心扩大，常规交付物不含维护服务/旧LEGACY入口及三项通用功能依赖；这部分未由S2a测试证明，须随S3/S4及发布构建落实。
  - [x] 常规版独立构建、成品审计、真实 Linux 普通用户双节点、跨节点拒绝及三尺寸页面已验证。证据见 technical-validation/2026-11-11-regular-package.md。
  - [ ] 维护版构建、按需启动和两版运行身份、目录及凭据隔离，随 S4–S8 验收。
- [x] S3 主控与节点状态/日志真实协议及UI：从两个真实节点读取，配置日志范围并验证越界拒绝；不能隐式读中心本机。
  - [x] S3a 节点侧四种只读操作、不可由中心扩大本机日志scope、最小出站元数据；真实111 Linux普通用户、双NodeRuntime TLS和安全文件读取通过。中心HTTP/UI、历史分页和搜索未完成。
  - [x] S3b1 主控metrics/logs固定只读HTTP、独立feature/交付复核、公开schema和前端API/DTO；105项前端定向/类型检查、35项HTTP/schema回归及Windows/111普通用户真实center+双节点子进程完整链路通过。页面接入、指标完整历史/磁盘/日志统计、历史日志分页/搜索仍待完成。
  - [x] S3b2 完整资源视图与常规页面：主控/节点metrics.view、节点私有历史及锚定日志占用；实际节点资源/日志UI、持续字节解码、切换隔离和调度吞吐。前端641项全量、编码修正后107项定向、类型/构建、后端74项回归及111普通用户26项Linux检查通过；真实HTTP双子进程和三尺寸浏览器通过。详见technical-validation/2026-11-11-node-read-pages.md，S3整体仍未完成。
  - [x] S3c 日志来源分页、历史读取、搜索、限定下载和轮转恢复。111 普通用户实际 Linux 及三尺寸浏览器验证已完成。
- [ ] S4 持久作用域任务协议：绑定版本、精确目标、授权快照、资源互斥、幂等准入、结果/outbox、文件对象及取消确认。以实际两节点进程验证失联/撤销/重放。
- [ ] S5 六项维护适配器与现有UI接入：先迁只读SQL调试/关系，再程序包和中间件，数据库升级/备份管理；不得复活通用终端/文件功能。
- [ ] S6 独立备份执行器：原生调度/固定任务配置、本机凭据、状态/日志/文件管理与互斥；维护包关闭后继续实测执行。
- [ ] S7 维护窗口OPEN/DRAINING/CLOSED与用户活动：轮询不续期、最长窗口不可由Web延长、断联不接新任务、执行中安全收尾、监听与进程退出。
- [ ] S8 EHR/111资源基线及隔离部署，最低权限配置，真实HR2发布/升级/备份/限定还原验证，保护对象回查。
- [ ] S9 浏览器三尺寸、故障/安全负向、审查修复、全量受影响回归、离线包和运行/回退文档；实验分支提交推送与远端回读，按完整goal审计交付。

## S1：续接基线

Files: `frontend/src/app/center/OperatorWorkspace.tsx`、`frontend/src/pages/HostEnvironmentPage.tsx`及对应测试；当前task-R3b报告只作暂停证据参考。

1. 全量Java8基线：`tools/test-java-serialized.ps1 -JavaHome <Java8>`，保存本轮新报告与退出码；已有WARN按故障注入逐项辨别。
2. 前端：`node node_modules/typescript/bin/tsc -b --pretty false`，随后`node node_modules/vitest/vitest.mjs run --maxWorkers=2 --minWorkers=1`，保存新结果。
3. 添加真实节点DTO存在合法可空字段/缺少可选集合时的页面用例，确认未修复前失败；在API边界规范化已知可选字段，拒绝关键身份缺失/错误类型，不伪造主机信息，不修饰不可采集项为0或本机值。
4. 扩大HostEnvironment/CenterApp/API测试、typecheck与build；下一步才修改运行模式，避免把旧错误归因新安全控制。

## S2：运行模式准入

Files: 新增`platform/security/RuntimeEdition.java`、`RuntimeEditionTest.java`；修改`bootstrap/RuntimeOptions.java`及测试、`bootstrap/HrToolkitApplication.java`、`platform/center/CenterRuntime.java`、`CenterRoutes.java`及HTTP测试。

接口：`RuntimeEdition.parse(String)`只接受regular/maintenance，提供不可变功能白名单；启动参数`--edition`默认regular，未知值失败，不允许远程改运行模式。先添加解析/禁止终端授权/常规维护请求拒绝的失败测试，再接入中心构造与服务端准入。与账户授权相交，不能用edition替代账号授权；节点也必须本地独立准入。后续S4任务携带可信edition与节点作用域，常规节点永不接收维护任务。

后续任务在开始时按当前已验证代码细化brief；不以文档勾选替代真实可运行交付。

## S2b：常规包独立构建

- 常规包从明确的 Java 源码及资源清单编译，独立输出可运行 JAR。启动入口只接受 REGULAR 以及 CENTER/NODE 角色，两者沿用已验证的配对、租约、读取授权。构建依赖只纳入实际所需的基础库。
- 常规网页从独立的中控入口构建，保留账号初始化、登录、节点管理、主机和日志。终端、通用传输、单机恢复、维护功能的实现与资源不进入常规网页。
- 查验最终 JAR 的源码类、依赖、资源和启动清单。用实际 JAR 验证默认启动、拒绝非 REGULAR 模式、节点配对和权限，并在 Linux 普通用户验证。按需维护及备份组件的运行用户和凭据隔离随相应组件落实。

## S3a：节点只读协议与本机日志范围

本批先完成执行端和TLS通道，不宣称整个S3或独立发布包完成。新增固定只读操作枚举、节点本地日志scope配置、资源采样及限定日志读取；扩展临时读取broker支持不同操作并行排队。持久写任务不进入此队列。

节点只接受host.environment、metrics.current、logs.sources、logs.chunk。参数逐项校验；日志使用节点发出的不透明来源ID及有界字节偏移，不接受主控文件路径。日志目录通过Java8 SecureDirectoryStream逐段NOFOLLOW打开并保持锚定，目录替换不能改变读取目标；不支持安全目录句柄的文件系统明确显示不可用，不使用不安全回退。读取片段最多4096字节，Base64传输，保留真实偏移，供后续页面增量解码。节点只导出公开主机字段，不发送JVM参数、命令参考或原始异常。

审查后补充：JDK目录流API不能保证只读open不被FIFO阻塞，读取阶段使用已打包JNA对锚定目录fd执行openat(NONBLOCK/NOFOLLOW/CLOEXEC)，核对实际打开fd的普通文件类型及fileKey，再pread64，finally关闭。不调用shell、不增加目标机必装工具。仅对已核对flags的Linux amd64/x86_64/aarch64 ABI启用；未知ABI、缺JNA native、目录句柄/Java8 provider不可用时该日志root明确不可用，主机与指标继续工作。native filename保留UnixPath原始字节，不强制把本机文件名重编码为UTF8。ARM64仍未实测，不能因allowlist而宣称验收。来源列表限制48000个UTF8序列化字节并标明truncated；完整历史分页/搜索仍属S3后续。

Files: platform/transport/{NodeReadOperation,NodeReadOperations,NodeReadService,ScopedLogReader,NodeProbeBroker,NodeProbeWorker,MachineControlServer}.java，bootstrap/{NodeRuntime,RuntimeOptions,HrToolkitApplication}.java及对应测试。

先验证公开元数据、非法操作/参数、节点不可扩大日志范围、来源ID替换/轮转、片段上限、跨节点领取/结果重放的失败用例，再实现。Windows验证协议及未知指标；安全日志目录的真实读/越界/符号链接与目录替换另在授权111独立实验目录、非root进程验证。中心HTTP/UI和历史搜索/下载仍列为S3后续，不能以此批代替。

## S3b：主控授权接口与页面数据源

先接GET /api/nodes/{id}/metrics/current、/logs/sources及/logs/{sourceId}/chunk?offset=&limit=到已验证读取队列；默认末尾4096字节，拒绝未知/重复查询参数、GET body及目标覆盖。每项以各自metrics.read/logs.read登录快照及当前账号/节点范围授权，实际交付前再查会话/节点；不额外强加host.read依赖。中心按公开schema投影并校验指标范围、来源归属、片段ID/字节偏移/大小，忽略未知字段，不透传节点原始异常。

Files: CenterHostProbes.java（兼容既有host API、扩展typed reads）、CenterReadTarget.java、NodeReadProjection.java、CenterRoutes.java及CenterNodeRoutesHttpTest/投影测试。先通过新HTTP拒绝/查询用例观察404等预期失败，再接入实现，验证在途注销/禁用/节点撤销、登录快照、错误结果及scope隔离。前端随后按既有ServerStatusPage/LogsPage组件注入节点数据源，保持服务器选择器、范围/加载/错误/空状态与统一视觉；不因本批只有current而删掉最终指标历史、磁盘、历史日志搜索等要求。页面完成后真实双节点及三尺寸浏览器取证。

## S3b2：节点完整资源视图与常规页面

新增只读metrics.view（参数仅range=60s/1h/24h），复用ResourceMetricsService及本机资源/日志占用历史仓库。节点私有工作目录持久采样，历史按已有保留/聚合规则，当前指标、CPU/内存趋势、实际磁盘、限定日志占用与历史均返回既有ResourceMetricsView形状。NodeRuntime主入口传本机work-dir；兼容直接start(config)时按实际nodeId分开私有read-state，不能两个节点写同一份历史。默认worker无工作目录时仍支持既有current，不借机创建中心/业务目录。

日志占用必须经既有ScopedLogReader的锚定目录句柄统计，不沿用无scope的Files.walk。支持去重的配置根并集，统计有文件数/深度/时间预算；有不可用根、预算中断或读取失败时bytes为null且有安全提示，不发布部分总量或0。通过ResourceMetricsService的可选本地logUsage supplier接入，旧单机构造保持行为。节点不读取application.yml/DB/SSH凭据，默认磁盘不可标为已经验证的应用磁盘。未知/不支持项保留原语义。

主控扩展GET /api/nodes/{id}/metrics?range=...，仍按metrics.read与交付复核，公开schema匹配range且数值/集合有界。前端复用ServerStatusPage，通过注入source和有限tab列表连接节点，不从legacy API回退。日志新节点面板连接现有logSources/logChunk，原始文本持续解码，自动/手动读取均防止重复请求；节点/来源切换卸载旧请求状态，晚响应不得污染新目标。默认只显示实际已接通的功能，完整历史分页/搜索仍单独列为未完成任务。

本批先落地节点资源服务和独立日志面板，再做主控/完整资源DTO/外框集成及真实浏览器1440/1280/1024。读取调度需能及时清空同节点的并发只读请求，不能固定每秒只处理一项导致普通小团队相互阻塞；仍保持单执行器、有界队列、空队列轮询及租约/超时取消约束。新调度先补吞吐/无空轮询风暴的失败用例再改。

## S3c：有界历史日志

- [x] S3c1 节点分页扫描：新操作 logs.catalog，参数仅可选规范 UUID cursor，页面最多64个来源及48000 UTF-8字节。返回 roots、sources、truncated（异常遗漏，正常续页不算截断）、nextCursor（UUID或null）。根来自本机既有锚定句柄，逐级 NOFOLLOW，拒绝文件身份变化；中心从未发送路径。分批继续扫描，不为每页重新遍历。续页请求可重复取得最近页面，过期/被替换游标返回固定 LOG_CATALOG_CURSOR_EXPIRED，扫描状态、资源、每批工作量及已签发来源索引均有界。深度超限或目录扫描中断明确提示，不能伪装完整。旧 logs.sources 保留兼容。
- [x] S3c2 中心与前端：GET /api/nodes/{id}/logs/catalog?cursor=... 仍按 logs.read 及交付前复核；仅投影公开字段，拒绝未知和重复查询参数、非法游标和不前进的续页。前端显式加载更多、正确处理游标失效及来源去重；节点和目录状态切换期间丢弃迟到响应。用超过256个来源及深层目录的测试覆盖原截断。目录阶段实测见 technical-validation/2026-11-11-node-log-catalog.md；正文阶段和整体S3c未完成。
- [x] S3c3 正文历史：在已选来源的字节范围内，按页读取与按字面文本向前搜索；跨字节分片保持同一解码器与偏移，不对目录执行无限制全文扫描。普通页读或已授权的限定下载均拒绝文件换代混合，后台不保存日志副本，不提供任意路径读取。出现轮转时用已授权根和来源身份查找新文件，并明确分隔前后代。
  - 通过 logs.history 读取固定版本的片段。请求包含 sourceId、非负 offset、1–32768 字节的 limit，以及首片之后必带的 version。结果包含 sourceId、startOffset、nextOffset、size、eof、dataBase64 和 version。节点对同一打开文件描述符在读取前后检查文件身份、长度及原生修改时间。版本变化返回 LOG_HISTORY_CHANGED。
  - 主控提供 GET /api/nodes/{id}/logs/{sourceId}/history，沿用日志权限和交付复核。浏览器从同一版本继续分页，使用流式解码和字面搜索，下载前检查大小并在完整读取后生成文件。首次实现将单次搜索推进限制在 1 MiB，整文件下载限制在 8 MiB。
  - 实时轮转单独通过 logs.reopen 处理。节点仅根据已经签发的旧来源 ID 查找同一授权根及相对位置，返回当前来源元数据。浏览器确认来源变更后清空旧流的解码状态并提示轮转。
- [x] S3c4 验收：Windows验证入参、公开投影、浏览器授权和迟到响应。实际 Linux Java8 普通用户检查分页、范围、轮转与正文。UI检查1440×900、1280×720、1024×768。证据见 technical-validation/2026-11-11-node-log-history.md。正式包裁剪、EHR跨机和业务维护仍为独立验收。

## S4：持久任务接入顺序

- S4a 先让任务记录、准入事件、账号活动成员关系、目标互斥和待发送消息在中心同一事务写入。复用现有账户事务锁和不可变登录授权。相同账号和目标重试同一请求键时，只在完整操作摘要一致时返回原任务。任务绑定类型、节点、经本地验证的目标及配置版本。
  - 准入存储先接同节点的数据库关系概览类型。相同实际资源在中控使用一个全局互斥键，跨两个应用入口也只能排入一项。目标配置发布前须给同一实际资源分配同一个可信标识。
  - 已实现中控存储层的目标清单发布及 A 到 D 的绑定。准入在同一事务记录入口和执行端的身份、版本和目标。清单发布按节点 ID 顺序持有注册行锁，并在同一事务递增版本、写入目标。凡同时获取账号和注册行锁，沿用账号锁在前。可信发布入口和现场资源标识验证随运行时接入。
  - 独立备份和维护操作须在执行端共用同一资源标识和互斥机制，覆盖中控关闭期间的备份任务。
- S4b 再加维护版专用机器消息。中心把任务绑定到认证节点和本次派发世代。节点核对本地维护模式、有效租约和目标，在首个外部动作前持久登记该任务。领到后失联或重启应保留执行不确定的记录，防止同任务自动执行第二次。
  - 领取以任务准入时保存的 D 绑定为准，核对任务与快照操作类型一致，并核对该绑定仍与 A 和 D 当前发布版本一致。核对配对、节点身份、中心运行世代和有效租约。节点在实际操作前再核对本地维护窗口、目标、版本及资源标识。
  - 中心先提交派发编号、运行世代、状态、出队和审计。写入前与提交前复核租约，响应前再次核对心跳序号。已提交后响应丢失或被拒绝的派发保留资源占用和记录，不因轮询或中控重启再次派发。
  - 节点领取组件已在本地 TLS 测试中绑定本次心跳世代和序号，匹配本机清单，在本地登记前、事务内及提交后复核窗口和租约。运行时接线、首个外部动作前的执行准入、资源互斥、结果同步及不确定派发的留痕处置仍待实现。
  - V3 留存任务没有执行快照，领取查询必须要求任务自己的快照，不能由新清单推断旧任务的执行端。为这类历史排队记录提供留痕处置，再释放相应占用与账号活动成员关系。
  - 由中心部署配置确认同一实际数据库的统一资源标识，节点仅发布该配置范围内经本地核验的目标。浏览器请求不可提供执行节点、命令、路径或资源标识。业务页面按入口权限投影任务状态，保留执行细节在受控审计。
- S4c 执行阶段与结果先在节点落盘，再由受控通道同步到中心。中心按任务、节点和序号去重，拒绝乱序越权更新。取消需要已确认的安全收尾或明确的未确认记录。只有可信终态或人工核验后才释放不确定任务占用的目标锁。
- S4d 大文件仅以专用对象编号、校验值和长度进入任务。先验证权限、来源和对象完整性，再允许任务消费。按已验证的双节点路径做重放、撤销、断联、取消竞争和重启恢复验证，保持常规读取队列与维护协议分离。
