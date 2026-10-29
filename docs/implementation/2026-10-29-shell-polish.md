# 已确认外壳和解锁弹窗发布

## 范围

将独立Demo经用户确认的浅蓝侧栏、原公司Logo＋实施控制台、紧凑解锁提示及动效合入V2。日志中心保留原ScrollText；页签标题“HR控制台”。不引入示例数据、灰色主题切换、Demo假解锁或教程，不改业务功能、Java后端、能力门禁或调度逻辑。保留正式216/64px导航、56px顶栏和现有工作页。

两个解锁窗口共用局部AccessDialog，200ms入场、140ms退出，减少动态效果时关闭动画。支持关闭/取消/遮罩/Esc、Tab循环及焦点恢复，转入找回密码时交接焦点。独立审查发现关闭后迟到错误聚焦退出输入、未完成请求重开焦点、找回加载阶段焦点被抢等三项P2，补红测并修复；退出子树inert，旧请求的错误不污染新窗口。复审无新增可操作缺陷。

## 本地验证

- 先红后绿：品牌/提示/键盘回归和标题/颜色契约；初版读取文件测试URL错误已修正后重新验证真正失败。审查后三条竞态红测及退出inert断言也留有日志。
- 最终前端27文件235项全通过；TypeScript/Vite通过。Java8全量433项，425通过、8项平台条件跳过，失败0；发行包可在实际Java8运行。静态页面测试的旧标题断言同步更新。
- 使用JDK17首次构建虽目标Java8，其class字节与旧包不同；已改用原Temurin8u504重新构建。最终345个自有后端class与上一版逐字节相同；配置/密钥/测试内容发布门禁通过，不把不同编译器产物冒充完全一致。
- 最终JAR＋真实Edge生成56张截图：三种桌面尺寸、390×844、弹窗入退/减少动态效果、折叠/抽屉、九工作页、手动备份四状态和自动页分离等。实际目检资源三尺寸、提示/密码/移动弹窗、程序升级、终端和代表性手动备份状态，无新遮挡或横向溢出；JS错误及业务写请求均为0。元数据与任务使用明确合成夹具，不代表执行了备份或升级。
- 修改前旧JAR也完成截图。首个本地采集因漏传能力夹具未找到风险菜单，补齐夹具后通过，非产品故障。

证据：`.codex-tmp/shell-{polish-red,contract-red,dialog-races-red,dialog-focus-red,polish-final-green,frontend-final,java8-build,final-package,final-browser}.log`；最终截图和结果`.codex-tmp/remediation-ui-1793261933037`，旧包截图`.codex-tmp/remediation-ui-1793255688779`。

## HR3限定发布

- 实时定位111的`82/hr-toolkit/`、`/app/hr3/hr-toolkit`、`hr-toolkit-hr3.service`、回环18082。检查无运行任务、子进程或原生工作进程后，只替换控制台JAR；PID1250015→1434415。未停启HR应用、Tomcat、达梦、Redis、Nginx或其他系统。
- 旧JAR：`/app/hr3/hr-toolkit/version-archive-shell-polish-20261029-162433/hr-toolkit-console.jar`。原初始化、配置、密码、计划、业务记录、work/logs保留；21个保护进程身份和10个文件SHA均不变，发布后无运行任务。
- 公网前后实际Edge登录截图、多尺寸品牌/标题/卷轴/弹窗、减少动态效果和二级密码解锁/锁定通过；无JS异常，无实际业务写操作。实际看过三尺寸资源、桌面/移动提示和程序升级页截图。
- 既有数据库配置漂移：发布前db.update/db.terminal/备份各能力已为CONFIG_DRIFT_DETECTED；本轮保持不变，不重识别、不改绑定、不绕过门禁。远端弹窗检查使用仍可用的程序包模块；未为截图临时启用数据库功能。手动/自动备份布局仍有本地真实JAR＋合成数据覆盖。

部署及核验、前后截图：父目录`maintenance/hr3-shell-polish-20261029`，尤其`deployment.json`、`final-verification.json`、`after/result.json`。

## 安装包

- 发布：`releases/hr-toolkit-console-v2-20261029-shell-polish`。
- 桌面：`C:/Users/10793/Desktop/HR实施工具箱_20261029_浅蓝界面与弹窗版.zip`，34809642字节，旧包保留。
- 内含JAR、部署说明、参考Nginx和许可说明四文件；支持自选目录、一条nohup命令启动。ZIP CRC、条目及包内JAR核对通过，无客户配置/日志/凭据。
- JAR SHA256：`1d9245b3ae378b0dd77693fd8fa5c0eb129340d3148d0b4979f6e3c820620925`。
- ZIP SHA256：`a2035bebeb06ea6f4d669f46e41f31949bbb9165bd009e55b06b9e6efc3a6264`。

本轮未重新验收真实导出、升级、Shell进程、ARM或其他发行版，不能将样式发布视为这些业务场景重测通过。代码提交18d792b已推送私有GitHub main；收尾文档随后单独提交。最终HEAD/远端回读结果见本轮唯一项目进度。
