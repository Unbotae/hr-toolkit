# 前端应用壳实施计划

日期：2026-09-23

## 目标

在 V2 工程中建立可独立运行的 React + TypeScript 前端，落实已确认的清透蓝视觉系统、文字侧栏、轻量顶栏、真实菜单结构、响应式行为和基础交互。当前只使用模拟数据，不接入远端服务器或 Java 后端。

## 技术基线

- React 18 + TypeScript + Vite。
- React Router 负责页面路由。
- Lucide React 提供统一图标。
- Vitest + Testing Library 覆盖导航模型和关键交互。
- CSS 变量集中维护设计令牌；不引入在线字体、CDN 或重型组件库。

## 实施步骤

### 1. 建立前端工程

创建 `frontend/`，包含构建、类型检查、测试和开发服务脚本。安装固定版本依赖并生成锁文件。

验证：空工程可执行测试命令、类型检查和生产构建。

### 2. 先写导航与壳子测试

新增：

- `frontend/src/app/navigation.test.ts`
- `frontend/src/app/App.test.tsx`
- `frontend/src/test/setup.ts`

测试内容：

- 默认进入“资源使用”。
- 菜单包含完整首版分组，能力不可用项保持可见并带原因。
- 侧栏可折叠并更新无障碍状态。
- 提醒抽屉和二级密码对话框可打开、关闭。
- 窄屏菜单通过抽屉访问。

先运行测试并确认因实现缺失而失败，再进入实现。

### 3. 落实统一设计令牌

更新：

- `DESIGN.md`
- `design-system/hr运维工作台/MASTER.md`

新增：

- `frontend/src/styles/tokens.css`
- `frontend/src/styles/global.css`

落实清透蓝配色、字体层级、4px 间距网格、圆角、阴影、焦点、选择文本、滚动条和减少动效规则。以 216px 展开侧栏、64px 折叠侧栏、56px 顶栏为统一尺寸。

### 4. 实现应用壳和路由

新增：

- `frontend/src/main.tsx`
- `frontend/src/app/App.tsx`
- `frontend/src/app/AppShell.tsx`
- `frontend/src/app/navigation.ts`
- `frontend/src/app/app-shell.css`
- `frontend/src/pages/PlaceholderPage.tsx`

实现：

- 文字侧栏与分组菜单。
- 桌面折叠、平板图标栏、移动抽屉。
- 独立轻量顶栏。
- 当前应用摘要、提醒、二级功能状态、设置、退出。
- 真实路由切换与统一占位页。
- 风险能力禁用状态和具体原因提示。

### 5. 实现资源使用示例页

新增：

- `frontend/src/pages/ServerStatusPage.tsx`
- `frontend/src/pages/server-status.css`
- `frontend/src/components/TrendChart.tsx`
- `frontend/src/components/DiskGauge.tsx`

实现：

- 资源使用、主机环境、应用组件页签。
- CPU 与内存趋势图。
- 磁盘环形图和文件系统列表。
- 应用日志目录容量小趋势图。
- 60 秒、1 小时、24 小时切换。
- 模拟刷新和最近采集时间。

图表使用轻量 SVG，只承担壳子视觉验证，不冒充真实采样。

### 6. 实现共用反馈交互

新增：

- `frontend/src/components/SideDrawer.tsx`
- `frontend/src/components/UnlockDialog.tsx`
- `frontend/src/components/ToastRegion.tsx`

实现提醒抽屉、二级密码演示对话框、设置和退出的未接入反馈。对话框具备焦点进入、Escape 关闭和焦点返回。

### 7. 完成测试与构建验证

依次执行：

1. 单元与组件测试。
2. TypeScript 类型检查。
3. 生产构建。

修复所有失败，不以跳过测试作为完成条件。

### 8. 启动页面并做视觉验收

启动本地开发服务，使用浏览器检查：

- 1440x900
- 1280x720
- 1024x768
- 768x1024
- 390x844

按 critique、layout、typeset、polish 顺序集中检查一次，修复重叠、溢出、颜色、层级、静态废话和状态不完整问题，再复核关键尺寸。

### 9. 更新项目记录

更新：

- V2 `README.md` 的本地运行方式。
- `docs/07-development-plan.md` 的当前阶段状态。
- `../HR项目档案/项目总进度与情况.md` 的实际动作、验证和遗留。

## 本阶段完成标准

- 前端可从空环境安装、测试、构建和启动。
- 所有首版菜单可访问或明确禁用，不出现假成功。
- 已确认的视觉方向在全部断点保持一致。
- 关键交互可键盘操作，焦点和状态清晰。
- 已通过真实浏览器截图复核。
- 未连接 Java 后端、远端服务器或真实运维操作。
