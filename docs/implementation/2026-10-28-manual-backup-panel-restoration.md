# 手动备份右侧任务详情恢复

## 用户纠正与修复范围

此前将自动备份概况共用到手动模式备份页，超出了用户要求。现恢复手动模式备份原有的右侧任务面板：执行步骤、阶段状态、最终结果及默认展开的原生执行日志。进行中、成功、失败均显示，不以`running`作为整块面板的显示条件；没有任务时保留空面板。

自动备份页继续使用近期结果、下次执行和现有文件清单，启停开关及保存语义不变。备份记录详情抽屉、日志与DMP下载、单表功能、调度、执行接口及权限均未改。不改动其他页面样式。

## 验证

- 新回归先红后绿：修复前19项中5失败、14通过；修复后19项全通过。覆盖空闲、运行、成功、失败，以及手动/自动页签切换。
- 最终前端24个文件225项通过，TypeScript、Vite和Java8打包通过；345个自有后端class与上一轮体验整改版逐字节一致，发布物配置/密钥/测试内容门禁通过。
- 实际Java8候选JAR和Edge覆盖四状态×1440×900、1280×720、1024×768；步骤、日志、空面板和自动页概况分离断言通过，并逐项截图检查。九页原有浏览器回归无JS异常或业务写请求。任务数据为明确合成夹具，不代表重新执行真实备份。
- 本地证据：`.codex-tmp/manual-backup-panel-red.log`、`manual-backup-panel-green.log`、`manual-panel-frontend-all.log`及`remediation-ui-1793169670241`。
- HR3修改前后手动/自动页均实际截图三尺寸检查，截图在工程父目录`maintenance/hr3-remediation-20261028/manual-panel-before`和`manual-panel-after`。实际环境当前没有活动任务，显示空进度面板；未为截图发起新备份。
- 前后API的settings、records及activeJob相同；配置SHA、work/logs/config inode、20个受保护进程与10个文件SHA不变，无子进程/任务标记残留。未触发导出、还原、升级或业务服务启停。

## 限定发布

- 仅替换HR3工具箱JAR：PID1247804→1250015，保留初始化、密码、计划、备份、日志和历史。旧JAR归档`/app/hr3/hr-toolkit/version-archive-manual-panel-20261028-144252`；其他HR环境及共享组件未操作。
- 最终JAR SHA256：`db9aea1333fdb97db99c0301c6f2597dfb571eb9c07c6e7d85c4b196b4568680`。
- 桌面：`C:/Users/10793/Desktop/HR实施工具箱_20261028_手动备份详情修正版.zip`，35284866字节。
- ZIP SHA256：`5de916e0055ac7f4714c8dfbe57101bfafae70e61c07749d2809deb153080733`。4个文件、CRC、包内/发布/远端JAR一致；包含上一轮界面调整和新人力favicon。旧包保留，不覆盖旧源码ZIP。
- 发布目录：`releases/hr-toolkit-console-v2-20261028-manual-panel`；部署及最终核验在工程父目录`maintenance/hr3-ui-followup-20261028/manual-panel`，交付清单在同父目录`manual-panel-delivery.json`。
- 本轮只恢复前端，未重新验收真实dexp或ARM/其他发行版兼容。
