# JS / GD / SC 工作台部署与配置解析修补

日期：2026-10-16，Asia/Shanghai。本轮仅更新111.228工作台及其Nginx子路径，不执行HR升级、缓存清理、数据库备份/还原或业务写入。

## 发布物与回归

- 部署JAR SHA256：`49c027847b5e96c00bfc155122c609f58461e49597174195d07a888db41b0062`。
- 在20261015候选基础上，只修正application.yml多文档profile选择。原实现依次合并全部环境块，SC文件后部未启用的vastbase配置覆盖了生效DM配置，最终找不到DM连接。
- 先新增用例并实际得到3项失败，再修正：按照文件声明的active/default/include筛选常规环境名、列表和否定项，兼容旧spring.profiles与新spring.config.activate.on-profile；无条件文档仍参与合并，生效环境内多个不同数据源仍保留供人工选择。
- 复杂profile逻辑表达式、外部环境/命令行覆盖及profile group不据本次证明完整Spring兼容；不支持的选择表达式明确拒绝，不猜测连接。
- Maven package：344测试，337通过、7环境跳过、0失败/错误。发布JAR配置、密钥、测试内容门禁通过。本次未改前端；原生产JS/CSS在三公网入口逐文件SHA与JAR内资源一致。
- 在远端Java8u492调用部署JAR真实解析三份原配置：JS/5236/Redis6379、GD/5236/Redis6380、SC/5236/Redis6383，均只有对应DM候选。SC文件没有可识别日志路径，初始化时须验证实际`/app/hr5_sc/log_path`，不得伪造已识别状态。
- 解析语义参考[Spring Boot多环境YAML文档](https://docs.spring.io/spring-boot/docs/2.3.x/reference/html/spring-boot-features.html#boot-features-external-config-multi-profile-yaml-documents)，本次不是引入整个Spring运行时。

## 部署快照

| 应用 | 入口 | 服务 / 内部端口 | 工作台目录 |
|---|---|---|---|
| JS / hr1 | `http://111.228.1.214/hr-toolkit/` | `hr-toolkit-hr1` / 18080 | `/app/hr1/hr-toolkit-v2` |
| GD / hr2 | `http://111.228.1.214:81/hr-toolkit/` | `hr-toolkit-hr2` / 18081 | `/app/hr2/hr-toolkit-v2` |
| SC / hr5_sc | `http://111.228.1.214:84/hr-toolkit/` | `hr-toolkit-hr5-sc` / 18084 | `/app/hr5_sc/hr-toolkit-v2` |

- 三服务root运行，Java8、`KillMode=process`，只监听127.0.0.1，enabled/active、NRestarts0。未将内部端口额外暴露公网。
- JS原appuser旧控制台仅在核对PID/JAR/启动身份后发送SIGTERM，旧目录和文件原样保留。GD只停止/重启原工作台服务，配置及工作目录原位沿用；登录凭据与完整二级安全配置和部署前副本逐字段相等，未重设密码。
- JS、SC为新V2安装：已预填各自应用名、配置文件及部署路径，仍是UNINITIALIZED，未代替使用者完成校验和二级密码设置。
- GD保留原设置，包括用户先前选择的TONGWEB及缺失Tomcat路径。本次不把安装更新当作修改用户绑定设置的授权；可在设置重新绑定/验证，不重置其密码或记录。
- 远端本轮工件和小型备份目录`/app/hr-toolkit-release-20261016-0157`；GD旧JAR/YAML/服务单元及Nginx配置均保留。无需复制大工作目录或DMP。
- Nginx只编辑80/81/84三个server内的工作台location，补齐WebSocket与流式代理；保留其他业务location、82/83、安装包和fileview路由，nginx -t通过后reload，不重启master。

## 已执行验证与限制

- 三套直连health为UP，公网有/无尾斜杠入口和health均200；三套实际账号登录、读取初始化草稿成功。JS/SC为UNINITIALIZED，GD为READY。
- 五套原HR根入口和GetCustTag POST均200；15个非目标工作台/业务进程的PID、可执行文件、启动身份与部署前相同（含共享DM、MySQL、五套Tomcat及Redis等）；三份HR配置SHA不变。未据此宣称HR全业务回归。
- 部署前根盘仅约959MiB可用，完成后约827MiB；未清理任何业务文件或历史备份。磁盘接近满盘是现场遗留风险，不是本轮已解决事项。
- 浏览器工具两次超时并重置，未取得新远端截图，不声称完成视觉验收；本轮公网HTTP/实际登录、初始化DTO和JS/CSS内容校验已执行。
- 原始脱敏部署探针结果在上级`maintenance/toolkit-three-deploy-20261016`；不提交运行配置、Cookie、密码、DMP或完整业务响应。
- GitHub非交互读取仍因无法取得认证失败；是否推送成功须以后续实际回读为准，不能把本地提交称为远端同步。
