# logging.home自动带出补丁

## 根因及纠正

用户提供的标准片段logging.home=/home/javaweb/logs可被前版直接解析，缺口不是键名未支持。HR3实际绑定/app/hr3/config/application.yml为外置补充配置，其本身没有日志目录；正在运行的393741号Tomcat通过-Dspring.config.additional-location=file:/app/hr3/config/加载它，日志配置保留在同一Tomcat的webapps/longshine/WEB-INF/classes/application.yml中。

前轮只读检查只看了外置文件，进而笼统认定“HR3没有日志配置，需要人工填”，遗漏了Spring的内置/外置合并场景。本轮纠正这个判断，不修改业务配置，也不把内置配置的数据库、Redis覆盖到工作台绑定结果。

## 实现和边界

- 明确的外置日志配置优先；有明确但无法解析的日志字段时不从别处猜值。
- 仅在未设置外置日志字段时，根据/proc的Tomcat Bootstrap参数严格匹配当前绑定的additional-location文件或单目录；只读该Tomcat固定longshine应用的内置application.yml，不全盘搜索其他HR或备份目录。
- 只合并日志解析所需配置，数据库和Redis始终使用原绑定文件；内置profile依据外置active profile选择，支持外置属性替换内置logging.home默认值。
- 多进程歧义、替换式spring.config.location、额外JVM profile/config-name/import/logging覆盖或不可读来源时不做补充识别，保留人工填写；不声称完整复刻Spring配置引擎。
- 验证来源使用tomcat-additional前缀，关联规范化的绑定文件、内置文件和字段，以URL-safe Base64避免路径分隔歧义；这些是文件定位信息，不是凭据。验证成功后的来源可在Tomcat停止及工具箱重启后复用；同Tomcat改为替换式/不支持加载方式则拒绝旧来源。
- 初始化和漂移检测使用相同识别器及来源。保存的手工日志目标不被建议覆盖；旧DRAFT只有绑定文件指纹不变且没有保存目标时返回只读自动填写值，不自动验证、落盘或解锁能力。

## 验证

新增11项测试。8项初版用例中4项先红；额外JVM覆盖保护也有先红后绿复现。直接标准片段、多HR隔离、外置优先、未知字段不回退、匹配歧义、停止及重建识别器恢复、profile覆盖、旧草稿只读返回、验证持久化和漂移MATCHED→CHANGED均覆盖。

最终真实Java8全量clean package：396项中388通过、8按环境跳过，0失败/错误。发布JAR336项自身class均支持Java8；12项前端文件与上版dist逐字节一致，没有提交/打包运行配置、密钥或DMP。

精确JAR+Java8+Edge隔离测试tools/test-log-home-prefill.cjs使用保存来源和用户给定YAML片段，真实登录并进入日志模块，输入框自动为/home/javaweb/logs，配置文件字节不变，JS异常和外部请求0。证据.codex-tmp/log-home-prefill-1793146353193/result.json和prefilled-1440x900.png，已实际观察。

独立只读审查未发现受支持路径的新P1/P2；提到的JVM额外覆盖风险已采用保守拒绝，而非扩展为完整Spring运行环境解析。ARM和更多客户配置组合待环境复测。

## HR3试点与交付

- 公网http://111.228.1.214:82/hr-toolkit/；服务hr-toolkit-hr3/回环18082/目录/app/hr3/hr-toolkit保持。
- 只替换工具箱JAR并停启该工具箱，PID1190541→1192616，旧JAR归档version-archive-log-home-20261028-081332，0700。
- 原工具箱配置SHA、work、logs保留；20个其他受保护进程身份和10份保护文件SHA保持。未启停HR/Tomcat/DM/Redis/Nginx，没有执行日志验证/清理、缓存清理或业务SQL。
- 公网真实登录，应用日志输入框实际自动填写/home/javaweb/logs。保留用户DRAFT与原LOGS FAILED状态，不自动改为通过；之前“目录不能为空”属于旧验证结果，用户重新点击验证即可。
- 公网证据maintenance/hr3-log-home-hotfix-20261028下deployment.json、browser-verification.json和public-after-patch.png；只读结构调查maintenance/hr3_log_home_probe_20261028.py。

JAR35647116字节，SHA256 d75c3cce924ed2b9ede47c752089e14a5e3767ff7e541fd9b95aebc9e9d3f70b。

桌面目录C:/Users/10793/Desktop/HR实施工具箱_20261028_日志识别补丁，含JAR、单条启动说明、Nginx location参考和第三方声明；同名ZIP34560850字节，SHA256 e27f4ee24bea45bac37ab4c3b7c409f7c6c56d599fb90f5d81993e6e6db76594。ZIP中文文件名/CRC/内含JAR与桌面直接JAR SHA一致。内部版本仍2.0.0-SNAPSHOT，目录名标记补丁批次。
