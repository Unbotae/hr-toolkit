# 登录配图加载优化

日期：2026-11-10。用户反馈每次刷新登录页时左侧配图先空白再加载。

## 原因与实际处理

SC 原图 workbench-square.png 为1254×1254、1424899字节，响应 Cache-Control:no-store。现场首次/刷新均单独传输1425199字节，图片耗时1457/1529ms，登录组件插入后的首个绘制帧中图未就绪。

保持原图尺寸、构图和页面布局，使用浏览器标准WebP编码quality=0.94转换为80156字节，减少约94%。Vite 5.4.11 的assetsInlineLimit回调只对/workbench-square.webp返回true，其他资源返回undefined沿用默认；配图以data:image/webp随直接引用它的前端模块打包。img使用decoding=sync，避免小图解码延后。原始PNG保留，不改API或全站缓存规则。

## 验证与发布

既有登录页13项测试、类型检查和构建通过。正式外框1440×900、1280×720、1024×768，首次/刷新共6次在首帧图片就绪，没有独立配图HTTP请求，未改变登录/找回流程。只读代码审查未发现重要问题，静态检测[]。

SC 冻结前端基线只覆盖LoginPage.tsx、vite.config.ts、新WebP构建，现场原JAR仅叠加新静态资源。7093个原有条目（除web/index.html）逐字节保持，后端及CSS完全保持。原包SHA2484a2638a91cf515b133483b3126e57f71d31917686988530afd87694bda58b；新包SHA b537d10a1890b428bfd5061e8600098f51a28eeb4c2d913c7ae68cef2f2bd86d，40235930字节。

只停启hr-toolkit-hr5-sc.service，PID1519579→1522111，NRestarts0；原JAR保留.previous-toolkit-login-image-20261110-2484a2638a91.jar。工具箱/业务配置、24项历史/包文件、work/logs inode、SC Tomcat/Redis及Nginx进程/配置与业务WAR和前端页面均保持。公网入口、新JS/CSS逐字节和READY通过。SC新页面首次/刷新首帧图片就绪，独立图片请求0、运行错误0；两次整页networkidle耗时1708/1815ms，原为2800/2751ms。该数字为本机本次样本，不承诺所有网络固定耗时。

交付：核心工作区outputs/hr-toolkit-SC-login-image-20261110；证据maintenance/sc-login-image-20261110的public-before.json、public-after.json、local-browser.json、activate.json、public.json及截图。
