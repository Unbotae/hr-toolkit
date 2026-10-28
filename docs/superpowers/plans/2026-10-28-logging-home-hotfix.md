# logging.home实机识别补丁

目标：直接识别绑定配置中的logging.home；外置文件通过Tomcat additional-location补充加载时，依据唯一匹配运行进程定位同应用longshine的内置配置，仅补日志配置，数据库与Redis始终以绑定文件为准。保留HR3初始化草稿，安装包交桌面。

- [x] 以现场结构补失败测试：外置补充配置无日志、同一Tomcat内置logging.home、多HR隔离、外置优先、替换式location禁用、歧义拒绝、停止/重启后的来源复用。
- [x] 实现只读日志来源定位和合并，来源关联绑定路径；补初始化与漂移复测，不能扫任意相邻目录或改业务YAML。
- [x] Java8回归、干净包体、同包真实浏览器/现场路径自动填写验证；不执行HR业务启停、日志清理或数据库变更。
- [x] HR3更新及桌面交付已完成，代码提交09468b7已推送GitHub main并回读确认。
- [x] 纠正上一轮“HR3没有日志配置”笼统结论：外置文件无此字段，但运行WAR的内置配置有logging.home，现场是additional-location合并加载。
