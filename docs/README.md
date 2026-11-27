# HR 运维工作台 V2 开发文档

## 正式 2.0 开发

- [2026-11-27 正式 2.0 开发计划](superpowers/plans/2026-11-27-official-2.0.md)

正式开发以用户确认的单机 1.0 最终版复原提交 `2fadd39` 为产品基线。下方历次中控改造和发布记录供历史追溯。

## 旧版线上维护

- [2026-11-08 SC 程序包升级权限与服务管理修复](implementation/2026-11-08-sc-upgrade-repair.md)

SC 单机发布线的维护修复单独验收，中控改造按原计划续接。

## 2026-11-01 中控节点试验

- [2026-11-01 已批准完整开发基线](superpowers/specs/2026-11-01-center-node-baseline.md)
- [2026-11-01 分层开发和验收计划](superpowers/plans/2026-11-01-center-node.md)

旧文档的单机/账号/备份位置规则由上述基线明确替代，未勾选的计划不代表已经实现。本轮仅本地开发，无远端发布授权。

本目录是 V2 正式开发的入口。文档描述已经确认的产品基线和实现边界；标为“待技术验证”的目标能力仍须按首版范围实现，但在取得对应真实环境证据前只能表述为“已实现、待环境复测”，不能表述为已完成兼容验收。

## 阅读顺序

1. [开发基线](01-development-baseline.md)
2. [信息架构与导航](02-information-architecture-and-navigation.md)
3. [页面与功能详细规格](03-page-and-feature-specification.md)
4. [权限、能力、状态与记录模型](04-capability-security-state-and-audit.md)
5. [技术架构](architecture/05-technical-architecture.md)
6. [测试与视觉验收](06-test-and-visual-acceptance.md)
7. [开发计划](07-development-plan.md)
8. [待验证事项](08-open-decisions-and-technical-spikes.md)

## 后台运行说明

- [2026-10-31 江苏中心 HR1 更新与初始化](implementation/2026-10-31-hr1-js-release.md)

- [2026-10-31 字段变更影响链路与大画布验收](implementation/2026-10-31-field-change-impact.md)

- [2026-10-31 数据库关系产品化、查询范围与验证](implementation/2026-10-31-database-relations-product.md)

- [2026-10-31 数据库关系图体验版、只读边界及验收](implementation/2026-10-31-database-relations-demo.md)

- [2026-10-31 SQL调用树、本地实测和hr3发布门禁](implementation/2026-10-31-sql-call-tree.md)

- [2026-10-28 登录页集成、真实密码找回及本地验收](implementation/2026-10-28-login-refresh-and-recovery.md)
- [2026-10-28 Shell与页面体验整改、HR3验证及交付](implementation/2026-10-28-shell-and-experience-remediation.md)
- [2026-10-28 截图反馈微调、新人力页签图标及限定发布](implementation/2026-10-28-ui-followup-and-favicon.md)
- [2026-10-28 手动备份右侧任务详情恢复](implementation/2026-10-28-manual-backup-panel-restoration.md)

- [本地使用日志：范围、字段、保留与人工收集](architecture/local-usage-journal.md)

## 设计文件

- [产品级设计约束](../DESIGN.md)
- [设计系统主文件](../design-system/hr运维工作台/MASTER.md)
- [UI/UX Pro Max 检索取舍](ui/ui-ux-pro-max-research.md)
- [页面布局蓝图](ui/page-layout-blueprints.md)

## 文档状态词

- `已确认`：用户已经明确决定，可进入实现。
- `开发基线`：为满足已确认约束而制定的工程规则，除非实测证明不可行，否则实现必须遵循。
- `待技术验证`：方向和开发范围已确定；当前缺少环境时继续实现并保留验证入口，取得真实环境后补验收。
- `未纳入首版`：不得在首版顺手添加。

## 首版不做

- 独立首页、营销式概览和健康评分。
- 防火墙信息、端口开放监控、Nginx 启停或配置控制。
- AI 日志分析。
- TongWeb/BES 自动启停和自动部署。
- Redis 集群、数据库主备或多应用切换。
- 远程文件管理和远程通用 Shell。
- 完整数据库管理器、数据库用户/权限管理。
- 文件夹上传下载、批量文件传输、断点续传。
- 独立任务中心和人工删除执行记录。
