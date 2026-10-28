# 应用日志目录实际识别校验

> 后续用户已简化为识别error/info等分类目录即可，不再要求特定文件名；见[最新规则](2026-10-28-log-category-validation.md)。本记录的严格失败只代表旧规则不匹配，不再据此认定/app/hr3/log_path是错误目录。

## 目标与边界

原验证仅检查目录可读取，导致空目录/无关目录成为PASSED。用户要求增加实际应用日志识别，只更新111.228的HR3工具箱与桌面安装包，不动其他环境或业务服务。

使用只读校验器检查：绝对路径、目录可读，根目录或直接子目录中至少有一个可读普通日志文件。日志名取生效配置logging.name，无此项时使用公司标准longshine。支持`名称.类型.log`及`名称.类型.日期.分卷.log`，日期必须真实有效；类型不写死error/info。只查两层，不跟随子目录/文件符号链接；最多20000项、256目录，超限明确提示。0字节当前日志可通过，不要求近期更新，不分析日志内容，不创建测试日志。

不能通过的情况：只有目录/子目录、普通文本、其他应用名称、伪日期、日志备份后缀、不可读文件、子链接冒充或深层备份目录。手工路径仍允许，但同样必须识别到匹配日志；失败不替换此前保存路径，模块改为FAILED。文件命名与配置关联是身份依据，不声称能区分两个应用主动共用同名日志的情况。

模块验证、旧路径保存、旧初始化完成和配置重新验证使用同一校验器。被动配置漂移检查仍只比较配置/可访问状态，不自动升级为日志重新验证，也不每分钟全量扫描日志。

## 配置合并修正

读取嵌入日志名称不再以外置目录缺失为前提：外置home优先、内置name补充，停止后可复用关联来源，不从其他应用扫描。DB/Redis仍只使用绑定外置内容。新增点号/嵌套写法profile选择一致处理，避免未激活文档的logging.name被误用；不声称支持完整Spring配置引擎。

## 测试证据

- `.codex-tmp/log-identity-red.log`：新增7用例中6失败，确认可读目录误通过与没有识别证据。
- `.codex-tmp/log-identity-review-red.log`：外置目录遗漏内置name、点号inactive profile两用例先失败；`.codex-tmp/log-identity-review-green.log`针对38测试通过。
- 旧测试夹具改成包含实际名称的0字节日志；没有为通过回归放宽新校验。
- 独立审查提出3项名称误识别边界：外置目录遗漏内置name、点号inactive profile及显式name引用内置属性。均加红测复现后修正，最后一项见`.codex-tmp/log-identity-placeholder-red.log`；复核未发现本轮受支持范围明确的新P1/P2。
- 最终Java8 clean package：408项中400通过、8按环境跳过、无失败/错误，日志`.codex-tmp/log-identity-final-build-03.log`。337自身class均major<=52；15项静态资源（含目录项）与前版一致；包内无运行配置/密钥/DMP。
- 精确JAR+Java8+Edge真实页面测试：空目录FAILED、无关other日志FAILED、2020年的longshine历史分卷PASSED并显示相对文件。证据`.codex-tmp/log-home-prefill-1793147756374/result.json`与三尺寸截图（1440x900/1280x720/1024x768），已视觉检查；JS异常、外部请求及横向溢出为0。首屏自动填写不写配置，随后验证只写隔离夹具配置。
- 精确JAR在111的appuser下独立临时目录执行8项检查（空目录、空分类、文件/目录链接、不读文件、恢复可读、历史分卷、目录数量上限）通过，临时目录清理；没有更改appuser或业务日志权限。以相同校验器只读真实/home/javaweb/logs，识别到sql/longshine.sql.2026-10-23.0.log。证据`maintenance/hr3-log-identity-20261028/linux-probe.json`。

## 发布物

发布JAR：releases/hr-toolkit-console-v2-20261028-log-identity/hr-toolkit-console.jar，35647926字节，SHA256 `280414686f9557e71e681563103634f99c7a9697dac9fb448018ae1a2b97fda8`。

桌面`C:/Users/10793/Desktop/HR实施工具箱_20261028_日志目录校验补丁.zip`，34565784字节，SHA256 `f3b5abc1fbecfd408a37a739f520800b76a092c329b408574d0a3fb2e128f960`。同名文件夹含JAR、单条启动说明、Nginx参考及第三方声明；ZIP CRC、内含JAR与桌面JAR SHA核对一致，不包含用户配置。前一批日志识别补丁保留为历史，不覆盖混名。

本机旧18228预览未操作，ARM及更多客户配置组合待环境复测。本轮仅验收日志识别，不宣称其他业务模块全量现场回归。

## HR3现场

公网82/hr-toolkit，服务hr-toolkit-hr3、目录/app/hr3/hr-toolkit、18082保持。仅替换JAR并重启工具箱，PID1192616→1195127；旧JAR归档version-archive-log-identity-20261028-083654（0700）。部署事务内配置SHA不变、work/logs保留，20其他进程身份和10个受保护配置/文件SHA不变，未重启HR/Tomcat/数据库/Redis/Nginx。

部署前实际用户已手动保存/app/hr3/log_path，旧版标为PASSED/目录可读取，不再是上轮自动建议的/home/javaweb/logs。未擅自恢复路径。部署后公网实际点击重新验证，当前/app/hr3/log_path被正确拒绝，提示未找到可读应用日志，LOGS PASSED→FAILED，其余模块、项目、应用连接/路径、DRAFT不变；未替用户完成初始化或跳过。正确配置目录/home/javaweb/logs经同一精确包只读现场探针识别到实际文件，留待用户自行修改路径再验证。

现场证据maintenance/hr3-log-identity-20261028/{deployment,browser-before,browser-verification,linux-probe}.json及三尺寸截图；前后截图均已实际观察。最终失败是对原手动错误目录的真实判定，不是补丁部署失败。

代码提交17f0472417c2368d6f5c16ab53d45bec9de9eb24已推送私有GitHub main，ls-remote回读一致。运行配置、测试日志、截图、发布二进制及维护脚本未提交；此文档收尾不重新构建已验证JAR。
