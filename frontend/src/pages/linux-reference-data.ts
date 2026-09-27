export type LinuxCommand = {
  scene: string;
  command: string;
  description: string;
  example?: string;
  keywords?: string;
};

export type LinuxCommandCategory = {
  id: string;
  label: string;
  commands: LinuxCommand[];
};

export const linuxCommandCategories: LinuxCommandCategory[] = [
  { id: "identity", label: "系统身份", commands: [
    { scene: "当前用户", command: "whoami", description: "查看当前 shell 使用的账号。" },
    { scene: "用户与用户组", command: "id", description: "查看当前用户 UID、GID 和所属组。" },
    { scene: "登录用户", command: "who", description: "查看当前已登录用户及终端。" },
    { scene: "系统版本", command: "cat /etc/os-release", description: "查看 Linux 发行版和版本。" },
    { scene: "系统架构", command: "uname -m", description: "查看 x86_64、aarch64 等架构。" },
    { scene: "内核版本", command: "uname -r", description: "查看当前 Linux 内核版本。" },
    { scene: "环境变量", command: "env", description: "列出当前 shell 环境变量。" },
  ]},
  { id: "resources", label: "CPU / 内存", commands: [
    { scene: "内存占用", command: "free -h", description: "查看内存、缓存和 swap 使用情况。" },
    { scene: "CPU 信息", command: "lscpu", description: "查看 CPU 架构、核心和型号。" },
    { scene: "CPU 核心", command: "nproc", description: "查看可用 CPU 逻辑核心数。" },
    { scene: "系统负载", command: "uptime", description: "查看运行时间及 1、5、15 分钟负载。" },
    { scene: "资源快照", command: "vmstat 1 5", description: "每秒采样一次，共输出五次 CPU、内存和 IO 状态。" },
    { scene: "内存详情", command: "cat /proc/meminfo", description: "查看内核提供的完整内存指标。" },
  ]},
  { id: "disk", label: "磁盘", commands: [
    { scene: "磁盘容量", command: "df -h", description: "查看已挂载文件系统容量和剩余空间。" },
    { scene: "文件系统类型", command: "df -hT", description: "同时查看挂载点和文件系统类型。" },
    { scene: "块设备", command: "lsblk", description: "查看磁盘、分区和挂载关系。" },
    { scene: "目录大小", command: "du -sh <目录>", description: "统计指定目录总占用。", example: "du -sh /app/hr3/log_path" },
    { scene: "一级目录排行", command: "du -h --max-depth=1 <目录> | sort -h", description: "按大小排列指定目录的一级子目录。", example: "du -h --max-depth=1 /app | sort -h" },
    { scene: "inode 使用", command: "df -ih", description: "查看 inode 使用率，排查大量小文件导致的写入失败。" },
  ]},
  { id: "process", label: "进程", commands: [
    { scene: "进程列表", command: "ps aux", description: "查看当前全部进程。" },
    { scene: "按内存排序", command: "ps aux --sort=-%mem | head", description: "快速定位内存占用较高的进程。" },
    { scene: "按 CPU 排序", command: "ps aux --sort=-%cpu | head", description: "快速定位 CPU 占用较高的进程。" },
    { scene: "查找进程", command: "ps -ef | grep '<关键字>'", description: "按名称或参数查找进程。", example: "ps -ef | grep 'longshine'" },
    { scene: "进程树", command: "pstree -ap", description: "按父子关系查看进程和启动参数。" },
    { scene: "停止进程", command: "kill <PID>", description: "向指定进程发送正常终止信号。", example: "kill 12345" },
    { scene: "强制停止", command: "kill -9 <PID>", description: "强制结束无响应进程，仅在正常停止无效时使用。", example: "kill -9 12345" },
  ]},
  { id: "files", label: "文件与目录", commands: [
    { scene: "详细列表", command: "ls -lah", description: "显示隐藏文件、权限、大小和时间。" },
    { scene: "当前目录", command: "pwd", description: "显示当前工作目录的绝对路径。" },
    { scene: "创建目录", command: "mkdir -p <目录>", description: "递归创建目录。", example: "mkdir -p /home/appuser/backup" },
    { scene: "复制文件", command: "cp -p <源文件> <目标路径>", description: "复制文件并保留时间和权限。", example: "cp -p application.yml application.yml.bak" },
    { scene: "移动文件", command: "mv <源路径> <目标路径>", description: "移动或重命名文件。", example: "mv app.war /home/appuser/backup/app.war" },
    { scene: "文件类型", command: "file <文件>", description: "识别文件内容类型和编码线索。", example: "file longshine.war" },
    { scene: "文件校验", command: "sha256sum <文件>", description: "计算 SHA-256 校验值。", example: "sha256sum longshine.war" },
  ]},
  { id: "text", label: "文本查看", commands: [
    { scene: "完整查看", command: "cat <文件>", description: "输出较小文本文件的全部内容。", example: "cat application.yml" },
    { scene: "分页查看", command: "less <文件>", description: "分页浏览文本，按 q 退出。", example: "less catalina.out" },
    { scene: "末尾内容", command: "tail -n <行数> <文件>", description: "查看文件最后若干行。", example: "tail -n 200 catalina.out" },
    { scene: "实时跟踪", command: "tail -f <文件>", description: "持续显示文件新增内容，按 Ctrl+C 退出。", example: "tail -f catalina.out" },
    { scene: "开头内容", command: "head -n <行数> <文件>", description: "查看文件最前若干行。", example: "head -n 50 application.yml" },
    { scene: "文本搜索", command: "grep -n '<关键字>' <文件>", description: "显示匹配内容及行号。", example: "grep -n 'ERROR' longshine.error.log" },
    { scene: "忽略大小写", command: "grep -ni '<关键字>' <文件>", description: "忽略大小写搜索并显示行号。", example: "grep -ni 'exception' longshine.error.log" },
  ]},
  { id: "find", label: "查找", commands: [
    { scene: "按名称查找", command: "find <目录> -name '<文件名模式>'", description: "在指定目录递归查找名称匹配的文件。", example: "find /app -name 'application.yml'" },
    { scene: "忽略名称大小写", command: "find <目录> -iname '<文件名模式>'", description: "忽略大小写匹配文件名。", example: "find /home -iname '*.war'" },
    { scene: "查找大文件", command: "find <目录> -type f -size +<大小>", description: "查找超过指定大小的普通文件。", example: "find /app -type f -size +1G" },
    { scene: "按时间查找", command: "find <目录> -type f -mtime +<天数>", description: "查找最后修改时间早于指定天数的文件。", example: "find /app/hr3/log_path -type f -mtime +60" },
    { scene: "查找空文件", command: "find <目录> -type f -empty", description: "查找内容为空的普通文件。", example: "find /app/hr3/log_path -type f -empty" },
    { scene: "目录内容检索", command: "grep -Rni '<关键字>' <目录>", description: "递归搜索目录下文本内容。", example: "grep -Rni 'OutOfMemoryError' /app/hr3/log_path" },
  ]},
  { id: "archive", label: "压缩与解压", commands: [
    { scene: "压缩目录", command: "tar -czf <归档文件.tar.gz> <目录>", description: "将目录打包为 gzip 压缩归档。", example: "tar -czf log-backup.tar.gz log_path" },
    { scene: "解压 tar.gz", command: "tar -xzf <归档文件.tar.gz> -C <目标目录>", description: "将 tar.gz 解压到指定目录。", example: "tar -xzf package.tar.gz -C /home/appuser" },
    { scene: "查看归档", command: "tar -tzf <归档文件.tar.gz>", description: "不解压，仅查看归档内容。", example: "tar -tzf package.tar.gz" },
    { scene: "压缩 ZIP", command: "zip -r <归档文件.zip> <目录>", description: "递归创建 ZIP 文件。", example: "zip -r webapp.zip webapp" },
    { scene: "解压 ZIP", command: "unzip <归档文件.zip> -d <目标目录>", description: "将 ZIP 解压到指定目录。", example: "unzip webapp.zip -d /home/javaweb" },
    { scene: "查看 ZIP", command: "unzip -l <归档文件.zip>", description: "不解压，仅查看 ZIP 内部结构。", example: "unzip -l webapp.zip" },
  ]},
  { id: "permissions", label: "权限", commands: [
    { scene: "查看路径权限", command: "namei -l <路径>", description: "逐级查看路径中每层目录的权限。", example: "namei -l /app/hr3/log_path/error" },
    { scene: "更改所有者", command: "chown <用户>:<用户组> <路径>", description: "更改文件或目录所有者。", example: "chown appuser:appuser application.yml" },
    { scene: "递归更改所有者", command: "chown -R <用户>:<用户组> <目录>", description: "递归更改目录内所有对象的所有者。", example: "chown -R appuser:appuser /app/hr3" },
    { scene: "设置权限", command: "chmod <权限> <路径>", description: "设置文件或目录权限。", example: "chmod 640 application.yml" },
    { scene: "增加执行权限", command: "chmod +x <脚本>", description: "为脚本增加执行权限。", example: "chmod +x startup.sh" },
    { scene: "当前掩码", command: "umask", description: "查看新建文件的默认权限掩码。" },
  ]},
  { id: "network", label: "网络", commands: [
    { scene: "网卡地址", command: "ip addr", description: "查看网卡、IPv4 和 IPv6 地址。" },
    { scene: "路由表", command: "ip route", description: "查看默认网关和路由规则。" },
    { scene: "域名解析", command: "getent hosts <域名>", description: "按系统解析规则查询域名地址。", example: "getent hosts database.example.local" },
    { scene: "连通测试", command: "ping -c 4 <主机>", description: "发送四次 ICMP 请求测试连通性。", example: "ping -c 4 10.10.10.20" },
    { scene: "HTTP 探测", command: "curl -I <URL>", description: "只请求响应头，查看 HTTP 状态。", example: "curl -I http://127.0.0.1:8080/longshine/" },
    { scene: "显示响应详情", command: "curl -v <URL>", description: "查看连接、请求和响应过程。", example: "curl -v http://127.0.0.1:8080/longshine/api/" },
  ]},
  { id: "ports", label: "端口", commands: [
    { scene: "监听端口", command: "ss -lntp", description: "查看 TCP 监听端口及关联进程。" },
    { scene: "UDP 端口", command: "ss -lnup", description: "查看 UDP 监听端口及关联进程。" },
    { scene: "指定端口", command: "ss -lntp | grep ':<端口> '", description: "检查指定 TCP 端口是否监听。", example: "ss -lntp | grep ':8080 '" },
    { scene: "连接统计", command: "ss -ant", description: "查看全部 TCP 连接和状态。" },
    { scene: "端口连通", command: "nc -vz <主机> <端口>", description: "测试目标 TCP 端口是否可连接。", example: "nc -vz 10.10.10.20 5236" },
    { scene: "进程占用端口", command: "lsof -i :<端口>", description: "查看占用指定端口的进程。", example: "lsof -i :8080" },
  ]},
  { id: "service", label: "服务", commands: [
    { scene: "服务状态", command: "systemctl status <服务名>", description: "查看 systemd 服务状态和近期日志。", example: "systemctl status redis" },
    { scene: "启动服务", command: "systemctl start <服务名>", description: "启动指定 systemd 服务。", example: "systemctl start redis" },
    { scene: "停止服务", command: "systemctl stop <服务名>", description: "停止指定 systemd 服务。", example: "systemctl stop redis" },
    { scene: "重启服务", command: "systemctl restart <服务名>", description: "停止后重新启动指定服务。", example: "systemctl restart redis" },
    { scene: "重载服务", command: "systemctl reload <服务名>", description: "不停止进程，重新加载支持热更新的配置。", example: "systemctl reload nginx" },
    { scene: "开机状态", command: "systemctl is-enabled <服务名>", description: "检查服务是否设置为开机启动。", example: "systemctl is-enabled redis" },
    { scene: "服务日志", command: "journalctl -u <服务名> -n <行数>", description: "查看指定服务最近若干行日志。", example: "journalctl -u redis -n 100" },
  ]},
  { id: "tomcat", label: "Tomcat", commands: [
    { scene: "启动 Tomcat", command: "<Tomcat目录>/bin/startup.sh", description: "调用 Tomcat 标准启动脚本。", example: "/home/java/apache-tomcat/bin/startup.sh" },
    { scene: "停止 Tomcat", command: "<Tomcat目录>/bin/shutdown.sh", description: "调用 Tomcat 标准停止脚本。", example: "/home/java/apache-tomcat/bin/shutdown.sh" },
    { scene: "启动日志", command: "tail -f <Tomcat目录>/logs/catalina.out", description: "持续观察 Tomcat 和 WAR 启动日志。", example: "tail -f /home/java/apache-tomcat/logs/catalina.out" },
    { scene: "查看连接器", command: "grep -n 'Connector' <Tomcat目录>/conf/server.xml", description: "定位 server.xml 中的 Connector 配置。", example: "grep -n 'Connector' /home/java/apache-tomcat/conf/server.xml" },
    { scene: "查找 Tomcat 进程", command: "ps -ef | grep '[o]rg.apache.catalina.startup.Bootstrap'", description: "查找 Tomcat Java 进程并避免匹配 grep 自身。" },
  ]},
  { id: "redis", label: "Redis", commands: [
    { scene: "连接测试", command: "redis-cli -h <主机> -p <端口> -a '<密码>' PING", description: "使用配置的地址和密码测试 Redis。", example: "redis-cli -h 127.0.0.1 -p 6379 -a 'password' PING" },
    { scene: "当前库键数", command: "redis-cli -h <主机> -p <端口> -a '<密码>' DBSIZE", description: "查看当前 Redis 库的键数量。", example: "redis-cli -h 127.0.0.1 -p 6379 -a 'password' DBSIZE" },
    { scene: "选择数据库", command: "redis-cli -h <主机> -p <端口> -a '<密码>' -n <库号>", description: "连接指定逻辑数据库。", example: "redis-cli -h 127.0.0.1 -p 6379 -a 'password' -n 0" },
    { scene: "清理当前库", command: "redis-cli -h <主机> -p <端口> -a '<密码>' -n <库号> FLUSHDB", description: "清理指定逻辑数据库，不影响其他库。", example: "redis-cli -h 127.0.0.1 -p 6379 -a 'password' -n 0 FLUSHDB" },
    { scene: "运行信息", command: "redis-cli -h <主机> -p <端口> -a '<密码>' INFO", description: "查看 Redis 版本、内存、连接和持久化信息。", example: "redis-cli -h 127.0.0.1 -p 6379 -a 'password' INFO" },
  ]},
  { id: "dm", label: "达梦数据库", commands: [
    { scene: "连接数据库", command: "disql <用户>/<密码>@<主机>:<端口>", description: "使用 disql 连接达梦数据库。", example: "disql DMDEMO/password@127.0.0.1:5236" },
    { scene: "执行脚本", command: "disql <用户>/<密码>@<主机>:<端口> \`<脚本.sql>", description: "连接后执行指定 SQL 脚本。", example: "disql DMDEMO/password@127.0.0.1:5236 \`upgrade.sql" },
    { scene: "模式导出", command: "dexp USERID=<用户>/<密码>@<主机>:<端口> SCHEMAS=<模式> FILE=<文件.dmp> DIRECTORY=<目录> LOG=<日志.log>", description: "使用服务器原生 dexp 导出指定模式。", example: "dexp USERID=DMDEMO/password@127.0.0.1:5236 SCHEMAS=DMDEMO FILE=DMDEMO.dmp DIRECTORY=/home/dmdba/bak LOG=DMDEMO.log" },
    { scene: "查看数据库进程", command: "ps -ef | grep '[d]mserver'", description: "查看本机达梦实例进程和 ini 路径。" },
    { scene: "查看达梦端口", command: "ss -lntp | grep ':<端口> '", description: "确认达梦监听端口。", example: "ss -lntp | grep ':5236 '" },
  ]},
  { id: "mysql", label: "MySQL", commands: [
    { scene: "连接数据库", command: "mysql -h <主机> -P <端口> -u <用户> -p", description: "连接 MySQL，随后交互输入密码。", example: "mysql -h 127.0.0.1 -P 3306 -u hr_app -p" },
    { scene: "执行脚本", command: "mysql -h <主机> -P <端口> -u <用户> -p < <脚本.sql>", description: "连接并执行指定 SQL 文件。", example: "mysql -h 127.0.0.1 -P 3306 -u hr_app -p < upgrade.sql" },
    { scene: "连接测试", command: "mysqladmin -h <主机> -P <端口> -u <用户> -p ping", description: "测试 MySQL 是否可连接。", example: "mysqladmin -h 127.0.0.1 -P 3306 -u hr_app -p ping" },
    { scene: "查看 MySQL 进程", command: "ps -ef | grep '[m]ysqld'", description: "查看本机 MySQL 服务进程。" },
    { scene: "查看 MySQL 端口", command: "ss -lntp | grep ':<端口> '", description: "确认 MySQL 监听端口。", example: "ss -lntp | grep ':3306 '" },
  ]},
  { id: "nginx", label: "Nginx", commands: [
    { scene: "检查配置", command: "<Nginx目录>/sbin/nginx -t", description: "检查 Nginx 配置语法及引用文件。", example: "/usr/local/nginx/sbin/nginx -t" },
    { scene: "启动 Nginx", command: "<Nginx目录>/sbin/nginx", description: "使用指定安装目录启动 Nginx。", example: "/usr/local/nginx/sbin/nginx" },
    { scene: "重载配置", command: "<Nginx目录>/sbin/nginx -s reload", description: "配置检查通过后平滑重载。", example: "/usr/local/nginx/sbin/nginx -s reload" },
    { scene: "停止 Nginx", command: "<Nginx目录>/sbin/nginx -s quit", description: "等待现有请求结束后停止 Nginx。", example: "/usr/local/nginx/sbin/nginx -s quit" },
    { scene: "查看 Nginx 进程", command: "ps -ef | grep '[n]ginx'", description: "查看 master 和 worker 进程。" },
  ]},
  { id: "firewall", label: "防火墙", commands: [
    { scene: "运行状态", command: "firewall-cmd --state", description: "查看 firewalld 是否运行。" },
    { scene: "活动区域", command: "firewall-cmd --get-active-zones", description: "查看网卡当前所属防火墙区域。" },
    { scene: "开放端口", command: "firewall-cmd --list-ports", description: "查看当前区域已开放端口。" },
    { scene: "开放服务", command: "firewall-cmd --list-services", description: "查看当前区域已开放标准服务。" },
    { scene: "永久开放端口", command: "firewall-cmd --add-port=<端口>/tcp --permanent", description: "永久开放指定 TCP 端口。", example: "firewall-cmd --add-port=8080/tcp --permanent" },
    { scene: "永久关闭端口", command: "firewall-cmd --remove-port=<端口>/tcp --permanent", description: "从永久配置移除指定 TCP 端口。", example: "firewall-cmd --remove-port=8080/tcp --permanent" },
    { scene: "重新加载", command: "firewall-cmd --reload", description: "重新加载永久规则使其生效。" },
    { scene: "指定区域详情", command: "firewall-cmd --zone=<区域> --list-all", description: "查看指定区域的完整规则。", example: "firewall-cmd --zone=public --list-all" },
  ]},
];
