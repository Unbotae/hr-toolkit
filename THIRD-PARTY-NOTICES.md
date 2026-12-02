# 第三方组件说明

HR 运维工作台以单 JAR 离线交付。以下为成品运行时直接使用或随包分发的主要第三方组件。完整版本锁定以 `pom.xml`、`frontend/package-lock.json` 和发布包内 `META-INF` 元数据为准。

| 组件 | 版本 | 用途 | 许可证 |
| --- | --- | --- | --- |
| Netty | 4.1.115.Final | HTTP、WebSocket、文件响应 | Apache-2.0 |
| Jackson Databind / YAML | 2.17.3 | JSON、YAML 配置 | Apache-2.0 |
| H2 MVStore | 2.2.224 | 加密的本地配置数据库 | MPL-2.0 或 EPL-1.0 |
| Bouncy Castle PKIX / Provider | 1.86 | 主控与节点的证书生成 | Bouncy Castle License |
| SnakeYAML | 2.3 | YAML 解析依赖 | Apache-2.0 |
| SLF4J | 2.0.16 | 日志 API | MIT |
| Logback | 1.3.15 | 运行日志 | EPL-1.0 或 LGPL-2.1 |
| pty4j | 0.12.10-jdk8 | 浏览器终端 PTY | EPL-1.0 |
| JNA / JNA Platform | 5.12.1 | PTY 原生调用 | Apache-2.0 或 LGPL-2.1 |
| JSch | 0.2.26 | SSH、SFTP | Revised BSD；部分内含组件为 ISC |
| JetBrains Annotations | 随 pty4j 分发 | Java 注解 | Apache-2.0 |
| React / React DOM | 18.3.1 | 前端运行时 | MIT |
| React Router DOM | 6.28.0 | 前端路由 | MIT |
| xterm.js / addon-fit | 5.5.0 / 0.10.0 | 浏览器终端 | MIT |
| Lucide React | 0.468.0 | 界面图标 | ISC |
| Noto Sans SC | 登录文案字形子集，400/500/600/700字重 | 离线登录页中文排版 | SIL Open Font License 1.1，随字体附OFL.txt |

登录页公司Logo由用户提供，权利属于公司；蓝白材质图为本项目生成素材，来源记录随登录资产保留。字体仅作用于登录页，未完整覆盖的字形使用既有中文字体回退。

## 数据库驱动

- 达梦 JDBC 驱动随离线包分发，权利和使用范围以达梦数据库及项目现场授权为准。
- MySQL Connector/J 随离线包分发，采用 GPLv2 with Universal FOSS Exception；实际使用同时受目标 MySQL 环境授权约束。

本文件不替代各组件原始许可证。需要对外发布或转交第三方前，应由交付方按公司合规流程复核发布包内版本、许可证文本和数据库厂商授权。
