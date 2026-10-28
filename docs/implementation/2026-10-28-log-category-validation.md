# 日志分类目录校验简化

用户最新确认：有error、info等应用日志分类目录即可通过，不要求分类中已有特定文件，不严格约束日志文件名。此决定替代同日上一补丁的“必须匹配longshine.类型.log或日期分卷”门槛。

实际只读核对/app/hr3/log_path有druid、sql、error、info、sqlerror、metrics、performance、xxl_job，目录可读。之前把它称为“错误路径/没有应用日志”不成立：当时只能证明不满足旧文件名规则，不能证明不是应用日志目录。现明确纠正。

实现：优先检查直接子目录error、info、api、druid、metrics、performance、sql、sqlerror；任一是可读目录即可，空分类目录也允许，不检查具体文件名或更新时间，不创建日志。成功返回实际找到的分类列表。没有这些分类时保留已有平铺日志兼容，不退回“任何可读空根目录都通过”。子链接仍不跟随，读取失败仍如实提示。该门槛是用户确认的结构检查，不是应用身份排他证明，也不意味着内部所有文件都可读取。

测试：新增/更新分类目录与未知logging.name、longshine.log场景；红测.codex-tmp/log-category-red.log两项失败后实现。Java8 clean package409项中401通过8环境跳过，无失败/错误（.codex-tmp/log-category-final.log）。精确包/Java8/Edge实测空根拒绝、无关平铺文件拒绝、空error和info分类通过，三尺寸截图亲自检查，无JS异常/外部请求/横向溢出；证据.codex-tmp/log-home-prefill-1793149688825。

HR3仅替JAR重启工具箱PID1195127→1198324，旧JAR归档version-archive-log-category-20261028-090830；部署事务保留配置SHA/work/logs，20其他进程身份及10受保护文件SHA一致。没有动业务、共享数据库、Redis或Nginx。公网实际重验原/app/hr3/log_path，成功显示error、info、druid、metrics、performance、sql、sqlerror；未改路径/项目/连接和其他模块，保持DRAFT，未完成初始化。证据maintenance/hr3-log-category-20261028/{deployment,browser-verification}.json及三尺寸截图。

JAR35648287字节，SHA256 9ddb8be8a3c01f55661e48582359bd50a98436ec62f42d809f46bc833f07abdd；337自身class Java8、无配置/密钥/DMP。桌面HR实施工具箱_20261028_日志分类目录补丁文件夹/ZIP含JAR、单条启动说明、Nginx及第三方声明；ZIP34566094字节，SHA256 bd9b26b4e2ec14ff519866f26f5900b06ad0fa534e308f35c5a86d436470d01e。CRC/内含JAR/桌面JAR/远端JAR一致；旧包保留历史，不混名覆盖。本机旧18228预览未动；本轮没有扩展业务/ARM验收。
