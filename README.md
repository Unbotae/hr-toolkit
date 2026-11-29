# HR 实施工具箱 2.0

实施人员从浏览器进入客户内网的主控，在服务器清单选择节点，再使用该节点的工作台。每台需要运维的服务器安装一个节点包。主控可以和一个节点部署在同一台服务器。

选中节点后的页面、初始化和保留功能源于已发布的单机 1.0。常驻节点提供服务器状态、日志及执行记录等只读能力。输入该节点的二级密码后，节点启动独立的维护进程，提供数据库升级、程序包升级、达梦备份、中间件控制、SQL 调试及数据库关系。数据库终端、命令行终端和通用文件传输在 2.0 已封存。

## 安装与验收

- [安装与升级](docs/official-2.0-install.md)涵盖启动主控和节点、首次登记、初始化、排查及待核查任务的证据。
- [人工复测](docs/official-2.0-human-acceptance.md)列出从首次登记到只读浏览、运维功能及链路中断的页面检查。
- [正式 2.0 实施计划](docs/superpowers/plans/2026-11-27-official-2.0.md)记录产品基线和实测覆盖。
- [第三方组件说明](THIRD-PARTY-NOTICES.md)列出运行依赖和许可证。

现场运行需要 Linux、Java 8 及中间件和数据库原有的功能前提。部署时使用对应角色的 ZIP 和 SHA-256 文件。

## 从源码构建

开发机准备 JDK 8、Maven、Node.js 和 npm。在仓库根目录执行下列步骤。

```sh
cd frontend
npm ci
npm test
npm run build
cd ..
mvn -B -DskipFrontend=true clean package
```

`frontend` 保存页面源码，`backend` 保存 Java 源码和测试。项目自带专用 Maven 构建依赖、数据库驱动和内置升级运行文件。Maven 使用已经生成的 `frontend/dist`，产物为 `target/hr-toolkit-console.jar`。

在干净的 Git 工作树中，用 PowerShell 生成两个运行包及各自的 SHA-256 文件。

```powershell
./tools/release-official-2.0.ps1 -Jar ./target/hr-toolkit-console.jar -OutputDirectory ./releases/official-2.0
```

源码基线提交 `2fadd39d281ab9bc819afa6733cb8cb326b0577c` 对应已确认的单机 1.0 原版，JAR 的 SHA-256 为 `3fbe9c87aeec781d383c97678d691f8486a69c688e90fc217a0db54600fe0feb`。
