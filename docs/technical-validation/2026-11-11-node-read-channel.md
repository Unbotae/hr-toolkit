# 节点限定读取通道：S3a阶段

这是一项执行端协议检查点，未完成整个S3、六项维护功能或可交付常规包。标准单机工具箱及SC没有部署本批代码。

## 已实现范围

节点接受四个固定操作：`host.environment`、`metrics.current`、`logs.sources`、`logs.chunk`。前三项不接受参数；日志片段仅接受节点返回的UUID来源ID、字节offset（-1表示末尾）及1–4096字节limit。不存在命令字符串、任意路径、自定义来源、删除或写文件操作。结果仍经中心会话、节点凭据、TLS指纹和租约校验。临时读取broker按node/operation/arguments合并相同请求，不同读取独立排队，拒绝跨节点完成及结果重放；不能用于持久维护任务。

节点运行模式来自本机`--edition`，不会从中心请求读取。公开主机DTO在节点发出前即去掉JVM参数、命令参考及原始异常。资源指标使用既有Linux /proc采集器，不加载业务application.yml或数据库/SSH凭据；无法采到的指标保留未知。

日志范围由安装人员通过额外的本机`--scope-config`指定，与中心下发的配对文件分开。省略该参数表示不开放任何日志目录；显式指定但文件缺失或字段错误会拒绝启动，不猜测工作目录。格式如下（示例，不是现场绑定）：

```yaml
logRoots:
  application: /srv/hr/logs
  tomcat: /srv/hr/tomcat/logs
```

文件只接受`logRoots`对象、最多8个安全别名及规范化绝对目录，不接受edition或其他字段。实际安装应由管理员保护scope文件及其父目录，运行身份只读；节点配对文件另存于该身份可写的私有目录，不能把两者放入同一可改写目录来声称本机范围不可扩大。

目录从文件系统根逐段通过SecureDirectoryStream和NOFOLLOW打开，保留最终目录句柄。日志来源是本机扫描得出的不透明ID，不返回绝对路径。扫描最多2048条目录项、256个文件、3层子目录，来源表序列化限制48000 UTF8字节，为机器消息保留余量，省略项明确标记truncated。大目录的完整分页/筛选仍待后续S3完成。

只读文件open与路径属性检查之间仍可能发生轮转，因此读取使用项目已有打包JNA，调用Linux openat(NONBLOCK/NOFOLLOW/CLOEXEC)，通过本进程/proc/self/fd检查实际打开对象的普通文件类型及fileKey，再执行最多4096字节pread64并关闭fd。原始文件名字节直接来自JDK8 UnixPath，不经UTF8重新编码。未知ABI、JNA native或Java provider能力缺失时只使该日志根不可用；主机和指标不因此停用。不假设普通路径回退能提供相同边界。

当前ABI白名单为Linux amd64/x86_64/aarch64；x86_64已实测，ARM64未实测。flags依据Linux v4.19的[通用fcntl头](https://raw.githubusercontent.com/torvalds/linux/v4.19/include/uapi/asm-generic/fcntl.h)、[x86头](https://raw.githubusercontent.com/torvalds/linux/v4.19/arch/x86/include/uapi/asm/fcntl.h)及[ARM64头生成规则](https://raw.githubusercontent.com/torvalds/linux/v4.19/arch/arm64/include/uapi/asm/Kbuild)。这是能力适配，不等于操作系统进程失守后的隔离；OS身份/目录/秘密隔离还须S2b/S8完成。

## 验证证据

证据位于核心工作区`maintenance/toolkit-security-experiment-20261111`，代码用例在本工作树backend/src/test及tools/lab。

- 原API及scope新用例先因缺实现失败；随后41项定向用例0失败0错误，4个Linux条件用例在Windows跳过。后续扩大中心HTTP回归时，一次真实Windows主机采集等待超过原10秒界限，记录于s3a-final-java.log；保持原界限隔离复测通过，没有通过放宽超时隐藏结果。最终完整受影响检查71项、0失败0错误4跳过（67项执行通过），日志s3a-accepted-java.log，报告快照20261111-052132-1d4586ed。单次超时根因尚未捕获，不把复测通过写成已经修复。
- 111新建`/app/hr2/hr-toolkit-security-lab-20261111`及独立系统用户`htklab111`（无交互shell）。只放离线验证组件、自建日志、私有实验H2及配对数据，未替换现有HR2工具箱或业务包。测试使用Java8u492、x86_64；scope文件root持有且普通用户不能改写。它不是已裁剪常规产品发布包。
- 111-s3a-fs.json：5项真实Linux文件系统回归通过，包含符号链接/根目录替换、原始多字节片段、超长来源表、FIFO非阻塞拒绝和实际文件身份检查。111-s3a-fs-green.json在最终native修正后再次通过，包含中文文件名读取。
- 111-s3a-tls.json：16项检查通过；真实MachineControlServer及两个独立NodeRuntime经过邀请、配对、固定TLS指纹与租约，返回真实Linux指标与实际日志字节，拒绝另一节点来源ID；不是模拟HTTP。仅同一Linux主机上的真实组件流程，不能当作EHR↔111跨主机验收。
- 强制禁用JNA加载的真实Linux故障注入先以UnsatisfiedLinkError复现失败（111-s3a-native-red.json），修复后正常返回日志不可用（111-s3a-native-green.json）；模拟未知os.arch同样拒绝启用（111-s3a-abi-unknown.json），不代表实测MIPS硬件。各测试子进程已退出，无实验监听遗留。
- 独立审查提出并修复文件打开竞态、来源表超限、未知ABI和native加载错误降级；最终只读复核无剩余important问题，运行证明仍以以上实际结果为准。
- 保护核对：原733个开发文件、111的14个受保护文件及共享Nginx哈希保持。18个已记录进程保持，HR3预览业务进程发生1615724→1624280变化；只读systemd日志显示多次停止/启动请求、退出143，当前active、NRestarts=0，无匹配OOM，最早请求在本批节点测试前。发起来源未由日志确定；实验脚本没有HR3停启指令，不将此漂移写成所有进程未变，不自动恢复HR3。证据s3a-preservation.json及111-s3a-hr3-process-drift.json。

## 接续范围

中心HTTP尚只开放既有主机读取，新资源指标/日志操作尚未接前台；现有日志入口不能宣称可用。后续补授权前后重查、界面节点切换/旧响应隔离、日志增量解码/历史分页/搜索和三尺寸截图，然后进入持久维护任务。普通用户试验只证明此批范围文件和协议，不证明业务目录写权限、数据库权限或其他配置秘密的OS隔离。维护升级、备份及闲置退出仍按完整goal继续。
