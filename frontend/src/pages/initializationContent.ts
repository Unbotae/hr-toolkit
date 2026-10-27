import type { InitializationModuleKey } from "../api/client";

export type HelpTopic = { title: string; paragraphs: string[]; example?: string };
export const initializationGroups: Array<{ title: string; keys: InitializationModuleKey[] }> = [
  { title: "基础设置", keys: ["WORKSPACE", "DATABASE", "REDIS", "LOGS"] },
  { title: "应用部署", keys: ["MIDDLEWARE", "FRONTEND", "WAR", "INTERFACE", "INJECTION"] },
  { title: "运维能力", keys: ["FILES", "TERMINAL", "BACKUP"] },
];

export const initializationLabels: Record<InitializationModuleKey, string> = {
  WORKSPACE: "工作台内部目录", DATABASE: "数据库", REDIS: "Redis", LOGS: "应用日志",
  MIDDLEWARE: "应用中间件", FRONTEND: "前端包", WAR: "后端WAR包", INTERFACE: "接口包",
  INJECTION: "配置文件注入WAR包", FILES: "文件传输目录", TERMINAL: "命令行终端", BACKUP: "数据库备份环境",
};

export const initializationDescriptions: Record<InitializationModuleKey, string> = {
  WORKSPACE: "供工作台保存上传文件、升级包和备份，无特殊需求可保持默认。",
  DATABASE: "从系统配置文件读取数据库连接，核对后验证。",
  REDIS: "从系统配置文件读取Redis连接，验证不会清理业务缓存。",
  LOGS: "优先使用配置文件中的日志路径，可修改为应用实际使用的日志目录。",
  MIDDLEWARE: "仅Tomcat需要填写安装目录；TongWeb、BES和其他类型不提供启停控制。",
  FRONTEND: "填写当前HR系统前端文件实际部署的位置。",
  WAR: "使用前面配置的Tomcat目录，无需重复填写。",
  INTERFACE: "仅在项目部署独立接口JAR时配置，没有接口包可跳过。",
  INJECTION: "用绑定的配置文件替换WAR包内配置，供TongWeb或BES部署使用。",
  FILES: "设置文件传输的默认目录，无特殊需求可保持默认。",
  TERMINAL: "终端使用启动工作台的系统用户，无需另填服务器密码。",
  BACKUP: "以下SSH账号、DM安装目录和暂存目录均填写数据库服务器上的信息。",
};

export const initializationHelp: Record<string, HelpTopic> = {
  BIND: { title: "系统配置文件", paragraphs: ["填写当前HR系统正在使用的application.yml完整路径，末尾要包含文件名。", "Tomcat通常使用外置config目录；TongWeb、BES也可能使用展开应用的WEB-INF/classes内的文件。找不到时向部署人员确认。"], example: "/app/tomcat/config/application.yml" },
  WORKSPACE: { title: "工作台保存目录", paragraphs: ["默认位于工作台工作目录下，通常不用修改。", "换目录时填写服务器上的完整路径。验证会创建并删除自己的测试文件，检查目录是否可读写。"] },
  DATABASE: { title: "数据库连接", paragraphs: ["连接信息来自绑定的application.yml，不需要重复输入数据库账号密码。", "有多个连接时，应在绑定时选择本套HR实际使用的连接。选错了可点“更改绑定”。"] },
  REDIS: { title: "Redis连接", paragraphs: ["地址、端口、逻辑库和密码从application.yml读取。", "这里只测试连接，不清空缓存。之后的缓存清理也只针对这里绑定的逻辑库。"] },
  LOGS: { title: "应用日志目录", paragraphs: ["填写保存应用日志的文件夹，一般包含info、error等子目录。不要填写具体.log文件。", "识别到配置文件里的路径时自动带出；无法识别时再手动填写。"], example: "/var/log/hr" },
  MIDDLEWARE: { title: "Tomcat安装目录", paragraphs: ["填写包含bin、conf、webapps文件夹的目录。", "例如startup.sh在/opt/tomcat/bin下，这里填/opt/tomcat。TongWeb、BES和其他类型不需要填写。"], example: "/opt/tomcat" },
  FRONTEND: { title: "前端部署目录", paragraphs: ["填写服务器上当前前端所在的文件夹，通常里面有index.html。不要填ZIP文件路径。", "前端升级会替换这里的内容，请核对是否属于当前HR系统。"], example: "/opt/webapp" },
  WAR: { title: "后端部署目录", paragraphs: ["目录由Tomcat安装位置带出，后端WAR包放入webapps文件夹。", "只有Tomcat提供后端自动升级。升级时会停止并重新启动这个Tomcat；当前验证不会启停服务。"] },
  INTERFACE: { title: "独立接口包", paragraphs: ["对应单独启动的接口JAR，不是Tomcat里的longshine.war。没有独立接口包时可跳过。", "填写接口JAR及它专用的application.yml。接口配置文件与主程序配置文件不是同一个。"] },
  INJECTION: { title: "处理后的WAR包", paragraphs: ["工作台用当前绑定的application.yml替换上传WAR包内的同名文件，处理后的包放在此目录。", "目录可保持默认。之后在TongWeb或BES控制台选择这个WAR包部署；此步骤不会自动部署。"] },
  FILES: { title: "文件传输默认目录", paragraphs: ["这是打开文件传输时的默认位置，也用于保存上传文件，可保持默认。", "进入文件传输后仍可切换目录。能否打开、上传或下载由启动工作台的系统用户权限决定。"] },
  TERMINAL: { title: "终端运行用户", paragraphs: ["例如工作台由appuser启动，终端也只有appuser的操作权限。", "验证会检查终端环境，不需要填写本机系统账号密码，也不会切换成root。"] },
  BACKUP: { title: "数据库服务器信息", paragraphs: ["这里填写数据库所在服务器的SSH地址、端口和系统账号，不是数据库连接账号。", "备份先在数据库服务器暂存，再传回工具箱服务器。不能登录数据库服务器时，可以跳过此模块，不影响数据库查询和升级。"] },
  dmHome: { title: "DM安装目录", paragraphs: ["填写数据库服务器上包含bin文件夹的达梦软件安装目录，工作台从中查找dexp和dimp。", "例如工具在/home/dmdba/dmdbms/bin下，这里填/home/dmdba/dmdbms。不要只填/home/dmdba，也不要带末尾的/bin。"], example: "/home/dmdba/dmdbms" },
  sshUser: { title: "服务器系统账号", paragraphs: ["填写能登录数据库服务器的系统账号，例如dmdba，不是数据库模式账号。", "该用户需要能运行dexp、dimp，并能写入数据库服务器的备份暂存目录。密码只用于本次验证，不以明文保存。"] },
  sshPort: { title: "数据库服务器SSH端口", paragraphs: ["通常为22，填写该服务器实际开放的SSH端口。", "这不是达梦数据库端口5236。只有数据库端口可达、无法SSH登录时，不能使用此备份功能。"] },
  backupRemote: { title: "数据库服务器暂存目录", paragraphs: ["dexp先把导出文件保存到这里，之后再传回工具箱服务器。", "目录属于数据库服务器，所填系统用户必须能写入。已有保存位置不会因默认建议自动改变。"] },
  backupLocal: { title: "工具箱服务器保存目录", paragraphs: ["备份从数据库服务器传回后保存在这里，通常保持默认即可。", "这是运行工具箱的服务器目录，不是你当前电脑的下载目录。"] },
  SUMMARY: { title: "验证摘要与安全设置", paragraphs: ["失败或跳过的模块暂不启用，点击左侧模块或摘要里的重试可重新验证，之后也能在设置中修改。", "二级密码解锁高级功能；同一个安全问题可用于重置登录密码和二级密码。问题和答案都应妥善记住。"] },
};
