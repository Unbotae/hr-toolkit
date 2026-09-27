# UI/UX Pro Max 设计检索记录

## 使用方式

项目内技能位置：`.codex/skills/ui-ux-pro-max`。

主检索语义：

```text
enterprise internal Linux server operations workbench monitoring dashboard
professional utilitarian dense Chinese
```

补充检索覆盖：浅色企业控制台、数据密集布局、资源趋势图、加载/空/错/禁用状态、可访问性和 React 实现规范。

## 采纳内容

- Data-Dense Dashboard 的高信息密度和扫描效率。
- 约 232–240px 左侧导航、56px 顶栏、12–14px 紧凑数据文字。
- 表格约 36–40px 行高、面板 8–16px 内边距。
- 时间趋势使用折线图，磁盘使用环形图，必须有 tooltip 和定位点。
- 统一的 loading、empty、error、disabled、focus 和 retry 状态。
- 清晰网格、稳定尺寸、低装饰、最小阴影。

## 明确舍弃

自动推荐中的深色海军蓝背景、绿色 CTA、营销型 Enterprise Gateway 页面结构、Contact Sales、logo carousel、hero 和大卡片不符合内部运维产品场景，全部舍弃。

Google Fonts 在线导入也被舍弃。产品必须离线运行，因此使用中文系统字体栈；未来如必须统一字体，只能将字体文件随包发布并评估包体。

## 最终裁决

检索结果只作为研究输入。最终的颜色、字号、间距、圆角、阴影、导航、组件状态和响应式规则已固化到：

- `DESIGN.md`
- `design-system/hr运维工作台/MASTER.md`

后续页面不得重新运行检索后直接覆盖主设计系统。只有用户批准的产品级变更才修改主文件。
