# 江苏中心 HR1 更新与初始化

## 授权与定位

用户要求将当前修改影响分析版本挂到 111 的 hr1（江苏中心），并完成初始化；登录保持用户指定默认值，二级密码按其本轮指定值设置。没有第二套名为江苏中心的独立部署，本轮目标就是 `/app/hr1`、JS 模式、入口 `http://111.228.1.214/hr-toolkit/`。

## 实际动作

- 仅替换 `hr-toolkit-hr1.service` 的 `/app/hr1/hr-toolkit-v2/hr-toolkit-console.jar`，同一冻结发布物 SHA256 `40b1eb30b863249a6b98ecdcdebbeca91101b446743c1ff59055b393903b95f3`。旧包留于 `version-archive-change-impact-20261031-152430`。
- 原历史、work/logs 和初始化配置先保留；二级密码仅修改 PBKDF2 盐和哈希，保留原安全问题及答案。操作前配置有 0600 权限备份，不保存新的明文口令。登录配置保持不变。
- 通过当前服务的设置 API 重新绑定 `/app/hr1/config/application.yml`，项目名称改为江苏中心；真实验证数据库 JS/5236、Redis 6379/DB0、日志 `/app/hr1/log_path`、Tomcat、现用前端 `/app/hr1/webapp/webapp`、上传/升级/注入/备份目录、文件及终端环境。
- 备份环境验证本机 SSH、原生 dexp/dimp 工具 `/app/dmdba/dmdbms/bin` 及目标目录；没有执行实际导出，没有开启新的定时计划，没有清缓存或启停业务服务。11 项 PASSED，接口包保持 SKIPPED；确认后 READY。

## 验证

公网真实浏览器登录、二级解锁、A01.A0190 修改影响/对象引用查询、CSV、跨页恢复、模式切换和窄屏证据区均通过；1920×1080、1440×900、1280×720、1024×768 已实拍。JS 模式样例为 31 个对象、81 条关系，不把静态分析当实际业务执行。

最终工具箱 PID 1763094；15 个其他保护进程、10 个保护文件及 work/logs 目录身份回查不变。HR3、其他 HR、共享数据库、业务 Tomcat、Redis、Nginx未更改。证据在运维项目根目录 `maintenance/sql-debug-preview-20261030/hr1-js-change-impact-20261031`。没有对本轮交付物重复做程序开发或宣称新增架构兼容性。
