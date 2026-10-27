# HR3预发布试点

## 范围与版本

按用户明确授权，仅更新111.228.1.214的HR3实施工具箱并恢复未初始化状态，由用户自行初始化。不涉及同名EHR环境或多系统运维台。

- 预发布批次：20261028-1；源码bfc442e3fbb72c7ac99513597320b2f0db8aa684。
- 沿用此前已验证的精确JAR字节，未重新编译；内部版本仍2.0.0-SNAPSHOT。
- JAR 35633489字节，SHA256 aa279ed81e99f26c8e417b6169ade0bc302598709a2323a803a146426d854888。
- ZIP 34547832字节，SHA256 77a452b51b9393c8723401037f83f383f841070c68c3485e94d6014c871d99d2。
- 本地交付：releases/hr-toolkit-console-v2-prerelease-20261028-1.zip，含JAR、部署说明、版本说明和第三方声明；不含运行配置、凭据、日志、数据库备份。

## 部署与重置

- 入口：http://111.228.1.214:82/hr-toolkit/。
- 服务：hr-toolkit-hr3.service；目录/app/hr3/hr-toolkit；回环端口18082。
- 实核服务、JVM参数、配置路径、KillMode=process及无活动任务/子进程后，上传暂存JAR并校验SHA，再仅停启该工具箱服务。
- 旧JAR、hr-toolkit.yml及其备份、work、logs同盘归档至/app/hr3/hr-toolkit/reset-archive-prerelease-20261028-070427，目录0700。保留历史归档，不删除业务内容。
- 工具箱PID402549变为1186493；原服务配置、端口、Nginx配置未改。
- 已回读默认账号登录成功、initializationState=UNINITIALIZED、bindingVerified=false、applicationConfig.path为空。二级密码尚未设置。没有代用户初始化。
- 原20个受保护Java/DM/Redis/Nginx进程的PID、启动身份及可执行文件一致；10份应用/Tomcat/Nginx/工具箱服务文件SHA一致。没有执行应用启停、业务SQL或缓存清理。

## 本轮验证与边界

真实公网Edge浏览器：1440x900、1280x720、1024x768登录截图已亲自观察；无页面JS异常、失败请求、外部CDN请求或页面横向溢出。默认登录后进入绑定页面，接口再次确认未初始化；测试未填写或保存应用配置。

首次浏览器检查在插图下载完成前读取图片状态，产生过早失败；调整为等待每张图片decode，实际资源和后续三尺寸检查通过，未因此修改产品包体。PowerShell压缩首次生成的ZIP中文文件名编码不兼容，已用UTF-8 ZIP重新打包，并验证中文文件名、CRC和内含JAR SHA。

本轮验证部署、登录渲染和重置边界，不再次执行初始化/业务升级/备份/还原，也不代表客户现场或ARM验收。找回密码的完整改密和重启持久化证据仍见同日登录集成记录；本实例尚无安全问题，当前不能找回密码是预期。

工作区证据：maintenance/hr3-toolkit-prerelease-20261028下preflight.json、deployment.json、browser-verification.json、public-login-*和public-uninitialized-binding.png。远端归档含旧配置，须保持受限权限，不复制到仓库。
