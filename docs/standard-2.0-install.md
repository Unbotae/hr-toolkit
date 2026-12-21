# HR 实施工具箱 2.0 标准版安装与验收

## 1. 启动主控

准备 Linux、Java 8 或兼容版本和 unzip。主控部署账号需要能读写安装目录。先用 `java -version` 确认 Java，若服务器有多个版本，可把 `JAVA_BIN` 设为选定的 java 完整路径。

将发布 ZIP 上传到服务器，在 ZIP 所在目录执行以下命令。请将第一行的文件名改为收到的实际文件名。

```sh
pkg=hr-toolkit-standard-2.0.0-版本号.zip
umask 077
unzip "$pkg"
cd "${pkg%.zip}"
ls -l center.sh hr-toolkit-console.jar
sh center.sh start
```

解压后只有 `center.sh` 和 `hr-toolkit-console.jar`。首次启动自动生成同目录的 `center.conf`，默认端口为 18080。用浏览器打开 `https://服务器域名或IP:18080/hr-toolkit/`。入口只向运维网络开放。使用端口映射时，浏览器地址填实际对外端口。

**需要先改端口时**，在启动前执行 `sh center.sh config`，然后编辑 `center.conf`。重复执行此命令会保留已有配置。保存后执行 `sh center.sh start`。若主控已经运行，先执行 `sh center.sh stop`，再重新启动。

| 配置项 | 默认值 | 填写说明 |
| --- | --- | --- |
| PORT | 18080 | 主控本机监听端口，确认未被占用 |
| PUBLIC_HOST | 留空 | 访问域名或 IP，不带协议、端口和路径。多网卡或公网映射场景建议填写 |
| BASE_PATH | /hr-toolkit | 网页访问路径，访问时末尾补上 / |
| LISTEN_HOST | 0.0.0.0 | 默认监听全部 IPv4 网卡并启用 HTTPS。同机反向代理用 127.0.0.1 |

主控直接对外监听时，默认生成站点证书。若浏览器提示证书不受信任，先核对浏览器证书的 SHA-256 指纹与服务器启动输出是否一致。正式域名可通过 `HR_TOOLKIT_HTTPS_KEYSTORE` 和 `HR_TOOLKIT_HTTPS_PASSWORD_FILE` 同时指定现场证书库和密码文件。

**已有同机 Nginx 时**，把 `LISTEN_HOST` 改为 `127.0.0.1`。保留默认端口和路径时，反代目标是 `http://127.0.0.1:18080/hr-toolkit/`，浏览器走原有 HTTPS 入口。下面的配置放入现有 server 块，修改后先检查 Nginx 配置再重载。

```nginx
location /hr-toolkit/ {
    proxy_pass http://127.0.0.1:18080;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_request_buffering off;
    proxy_buffering off;
    proxy_read_timeout 3600s;
    proxy_send_timeout 3600s;
    client_max_body_size 1536m;
}
```

## 2. 初始化并绑定系统

1. 将主控启动时显示的首次设置码填入网页，设置管理员账号、登录密码和二级密码。保存后登录。
2. 选择添加系统，填写系统备注名和主控可访问的节点地址，例如 `https://10.0.0.12:18443`。同机部署多套应用时，每套使用独立目录和不同端口。节点端口只向主控开放。
3. 下载该系统的专用节点包，上传至对应应用服务器。在独立目录内执行 `umask 077`，解压后进入包含 `node.sh` 的目录，执行 `sh node.sh start`。节点包内含专属身份文件，请勿复用于其他系统。
4. 回到主控，刷新系统状态并连接节点。确认系统名称和地址后选择该应用实际使用的 `application.yml`，逐项核对数据库、Redis、日志和中间件配置。需要数据库备份时，验证备份连接、主机指纹、导出工具及备份目录。
5. 日常可查看服务器状态、已绑定的应用日志和 Tomcat 的 `logs/catalina.out`。执行升级、备份等运维操作前先在对应系统解锁二级密码。

## 3. 验收备份下载

进入数据库备份中的“备份记录”，选择状态为成功且文件可用的记录，点击一次下载。文件准备期间，按钮转圈并禁用，页面显示文件名和已等待时间。文件就绪后浏览器开始下载，大文件传输期间可看到进度和预计剩余时间。

若浏览器拦截自动下载，在页面提示处点击下载。完成后在浏览器下载列表确认文件已经保存，核对文件大小。手动和自动备份各试一条。若文件已移除或运维授权失效，按页面提示刷新记录或重新解锁后再试。

## 4. 停止与升级

在应用节点目录运行 `sh node.sh stop`，在主控目录运行 `sh center.sh stop`。操作前确认备份、程序升级、数据库升级等任务已结束。

已有标准版升级时，先用旧版脚本停止对应实例并备份整个原目录。保留原有的 `center.conf`、`center.vault`、工作目录及配套密钥，再替换主控脚本和 JAR。更新已有节点时保留该节点身份和工作目录，只替换对应节点程序和脚本。需要回退时停止服务，整套恢复原目录后再启动。主控 JAR 和节点 JAR 不能互换。
