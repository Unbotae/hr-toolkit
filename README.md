# HR 实施工具箱 2.0 标准版

一套主控登录后，按 HR 系统选择应用服务器。每个系统使用主控签发的专用节点包，独立绑定本机应用。节点工作台沿用 1.0 最终版的页面与操作。

## 现场部署

交付 ZIP 仅包含同目录的 `center.sh` 和 `hr-toolkit-console.jar`，节点模板内置于主控 JAR。Linux 下使用 Java 8，执行 `sh center.sh start` 即可启动。需要改端口时先运行 `sh center.sh config` 生成配置。默认对外使用 HTTPS，同机 Nginx 反代 HTTP 时将 `LISTEN_HOST` 设为 `127.0.0.1`。详细步骤见[安装与使用](docs/standard-2.0-install.md)。

## 日常使用

- 在系统清单选择节点，查看服务器、组件、日志和执行记录。日志中心支持实时切换节点和跨节点关键词搜索。
- 在目标节点启用运维包时，输入主控二级密码。手工备份、升级等操作结束后可手动关闭，空闲 30 分钟自动关闭。
- 单台升级在各节点进行。批量升级从主控上传一份前端 ZIP 或后端 WAR，每台升级完成后人工确认下一台。Tomcat 后端检查 HR 应用接口。失败时保留当次状态、日志和回退入口。
- 达梦备份通过 SSH 使用数据库服务器现有的 dexp/dimp。应用节点的计划任务可在运维进程关闭期间执行。共享同一库和模式的节点可查看计划归属与升级结果。
- 登录时校验绑定配置。数据库、Redis 或日志配置变化时，可在设置中查看、重新验证。内部凭据与计划保存在加密数据库中。

## 构建与发布

前端构建需要 Node.js 与 npm，Java 构建使用 Maven。命令在源码仓库执行。

```sh
cd frontend
npm ci
npm test
npm run build
cd ..
mvn -DskipFrontend=true clean package
```

从已提交版本使用 PowerShell 7 打包。脚本为主控和节点写入各自角色，回读并校验压缩包内文件，生成同名 SHA-256 清单。

```powershell
./tools/release-official-2.0.ps1 -Jar target/hr-toolkit-console.jar -OutputDirectory ../release
```

单机基准提交为 `2fadd39`。标准版在 `standard/2.0` 分支维护。
