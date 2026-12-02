import {BackupFingerprint,type Fingerprint} from "../features/center/BackupFingerprint";
import {browserScope} from "../features/center/scope";
import { useId, useState, type ReactNode } from "react";
import { Database, Eye, EyeOff, Folder, Server, Waypoints } from "lucide-react";
import type { ApplicationDetection, DatabaseBackupVerification, InitializationModule, InitializationPaths, InitializationView, InterfacePackageSettings } from "../api/client";

export type InitializationFormState = {
  paths: InitializationPaths;
  middlewareType: "TOMCAT" | "TONGWEB" | "BES" | "OTHER";
  interfacePackage: InterfacePackageSettings;
  backup: DatabaseBackupVerification;
};

export function InitializationInput({ label, value, onChange, wide = false, hint, placeholder, topic, password = false, type = "text", min, max }: {
  label: string; value: string | number | null | undefined; onChange: (value: string) => void;
  wide?: boolean; hint?: string; placeholder?: string; topic?: string; password?: boolean; type?: "text" | "number"; min?: number; max?: number;
}) {
  const id = useId(), [visible, setVisible] = useState(false);
  return <div className={`field ${wide ? "wide" : ""}`}><label htmlFor={id}>{label}</label><div className="init-input-wrap">
    <input id={id} value={value ?? ""} onChange={event => onChange(event.target.value)} data-help={topic}
      type={password ? (visible ? "text" : "password") : type} min={min} max={max} placeholder={placeholder}
      autoComplete={password ? "new-password" : "off"} spellCheck={false} aria-describedby={hint ? `${id}-hint` : undefined} />
    {password && <button type="button" className="init-icon init-password-eye" title={visible ? "隐藏密码" : "显示密码"} aria-label={`${visible ? "隐藏" : "显示"}${label}`} onClick={() => setVisible(!visible)}>{visible ? <EyeOff size={16} /> : <Eye size={16} />}</button>}
  </div>{hint && <small id={`${id}-hint`}>{hint}</small>}</div>;
}

export function InitializationReadOnly({ icon, title, rows }: { icon: ReactNode; title: string; rows: string[][] }) {
  return <div className="readonly-module"><header>{icon}<strong>{title}</strong><span>来自绑定配置</span></header><dl>{rows.map(([key, value]) => <div key={key}><dt>{key}</dt><dd>{value || "未配置"}</dd></div>)}</dl></div>;
}

export function InitializationChoice({ label, value, choices, onChange }: { label: string; value: string; choices: Array<[string, string]>; onChange: (value: any) => void }) {
  return <fieldset className="choice-field"><legend>{label}</legend><div className="choice-row">{choices.map(([key, text]) => <button key={key} type="button" aria-pressed={value === key} onClick={() => onChange(key)}>{text}</button>)}</div></fieldset>;
}

export function InitializationModuleForm({ fingerprintRead,module, form, detection, config, displayDatabase, host, onPaths, onInterface, onBackup, onMiddleware }: {
  fingerprintRead?:()=>Promise<Fingerprint>;
  module: InitializationModule; form: InitializationFormState; detection: ApplicationDetection | null; config?: InitializationView["applicationConfig"];
  displayDatabase?: ApplicationDetection["databases"][number]; host: { hostname?: string; currentUser?: string } | null;
  onPaths: (patch: Partial<InitializationPaths>) => void; onInterface: (patch: Partial<InterfacePackageSettings>) => void;
  onBackup: (patch: Partial<DatabaseBackupVerification>) => void; onMiddleware: (value: InitializationFormState["middlewareType"]) => void;
}) {
  const pathInput = (key: keyof InitializationPaths, label: string, hint?: string, topic?: string, wide = false, placeholder?: string) =>
    <InitializationInput label={label} value={String(form.paths[key] ?? "")} onChange={value => onPaths({ [key]: value })} hint={hint} topic={topic} wide={wide} placeholder={placeholder} />;
  if (module.key === "DATABASE") return <InitializationReadOnly icon={<Database size={17} />} title="当前数据库配置" rows={displayDatabase ? [["类型", displayDatabase.type], ["地址", `${displayDatabase.host}:${displayDatabase.port}`], ["数据库", displayDatabase.database], ["用户", displayDatabase.username]] : config?.databaseHost ? [["类型", config.databaseType || "未知"], ["地址", `${config.databaseHost}:${config.databasePort ?? ""}`], ["数据库", config.databaseName || ""], ["用户", config.databaseUsername || ""]] : [["状态", "尚未绑定数据库连接"]]} />;
  if (module.key === "REDIS") return <InitializationReadOnly icon={<Waypoints size={17} />} title="Redis连接" rows={detection?.redis ? [["地址", `${detection.redis.host}:${detection.redis.port}`], ["逻辑库", String(detection.redis.database)], ["密码", detection.redis.passwordConfigured ? "已配置" : "未配置"]] : config?.redisHost ? [["地址", `${config.redisHost}:${config.redisPort ?? ""}`], ["逻辑库", String(config.redisDatabase ?? "")], ["密码", config.redisPasswordConfigured ? "已配置" : "未配置"]] : [["状态", "未配置"]]} />;
  if (module.key === "TERMINAL") return <InitializationReadOnly icon={<Server size={17} />} title="终端环境" rows={[["主机", host?.hostname || "当前主机"], ["运行用户", host?.currentUser || "启动工作台的系统用户"]]} />;
  if (module.key === "MIDDLEWARE") return <div className="form-grid"><InitializationChoice label="中间件类型" value={form.middlewareType} choices={[["TOMCAT", "Tomcat"], ["TONGWEB", "TongWeb"], ["BES", "BES"], ["OTHER", "其他"]]} onChange={onMiddleware} />{form.middlewareType === "TOMCAT" && <>
    {pathInput("tomcatHome", "Tomcat安装目录", "填写包含bin、conf、webapps的安装目录。", undefined, true, "例：/opt/tomcat")}
    <InitializationInput label="应用启动等待（秒）" type="number" min={60} max={3600} value={form.paths.tomcatStartupTimeoutSeconds === undefined ? 900 : form.paths.tomcatStartupTimeoutSeconds} onChange={value => onPaths({ tomcatStartupTimeoutSeconds: value === "" ? null : Number(value) })} hint="60—3600秒，默认900秒。" />
  </>}</div>;
  if (module.key === "FRONTEND") return <div className="form-grid">{pathInput("frontendDirectory", "前端部署目录", "填写前端文件夹，不是ZIP文件路径。", undefined, true, "例：/opt/webapp")}</div>;
  if (module.key === "WAR") return <InitializationReadOnly icon={<Folder size={17} />} title="后端WAR包部署" rows={[["中间件", form.middlewareType], ["Tomcat目录", form.paths.tomcatHome || "未填写"], ["WAR部署目录", form.middlewareType === "TOMCAT" && form.paths.tomcatHome ? `${form.paths.tomcatHome.replace(/\/$/, "")}/webapps` : "仅Tomcat支持"]]} />;
  if (module.key === "INTERFACE") return <div className="form-grid"><label className="toggle-field wide"><input type="checkbox" checked={form.interfacePackage.enabled} onChange={event => onInterface({ enabled: event.target.checked })} /><span>启用接口包</span></label>{form.interfacePackage.enabled ? <>
    <InitializationInput label="接口JAR路径" value={form.interfacePackage.jarPath} onChange={value => onInterface({ jarPath: value })} placeholder="例：/opt/interface/longshine-api.jar" />
    <InitializationInput label="接口配置文件application.yml路径" value={form.interfacePackage.configPath} onChange={value => onInterface({ configPath: value })} hint="接口包专用配置，不是HR主程序配置。" placeholder="例：/opt/interface/application.yml" />
    <InitializationInput label="启动命令" value={form.interfacePackage.startCommand} onChange={value => onInterface({ startCommand: value })} wide hint="保留接口所需JVM参数，使用明确的JAR和外置配置文件路径。" />
    <InitializationInput label="端口" type="number" min={1} max={65535} value={form.interfacePackage.port} onChange={value => onInterface({ port: value ? Number(value) : null })} />
    <InitializationInput label="健康检查地址" value={form.interfacePackage.healthUrl} onChange={value => onInterface({ healthUrl: value })} placeholder="可选，由实际接口包提供" />
  </> : <p className="field-note wide">没有独立接口JAR时，可跳过此模块。</p>}</div>;
  if (module.key === "BACKUP") return <>
    <h2 className="init-section-title">数据库服务器</h2><div className="form-grid">
      <InitializationInput label="数据库服务器地址" value={form.backup.host} onChange={value => onBackup({ host: value })} />
      <InitializationInput label="数据库服务器SSH端口" value={form.backup.sshPort} type="number" min={1} max={65535} onChange={value => onBackup({ sshPort: Number(value) || 22 })} topic="sshPort" hint="默认22，不是数据库的5236端口。" />
      {browserScope().nodeId && <><InitializationInput label="SSH 主机指纹" value={form.backup.sshHostFingerprint} onChange={value=>onBackup({sshHostFingerprint:value.trim()})} placeholder="SHA256:…" hint="填写数据库服务器的 SSH 主机公钥指纹。"/><label className="field">SSH 主机密钥类型<select value={form.backup.sshHostKeyType || ""} onChange={e=>onBackup({sshHostKeyType:e.target.value})}><option value="">自动匹配</option>{["ED25519","ECDSA","RSA"].map(t=><option key={t}>{t}</option>)}</select></label></>}
      {fingerprintRead && <BackupFingerprint key={JSON.stringify([form.backup.host,form.backup.sshPort,form.backup.sshHostKeyType])} host={form.backup.host} port={form.backup.sshPort} read={fingerprintRead} onAccept={onBackup}/>}
      <InitializationInput label="数据库服务器系统用户名" value={form.backup.username} onChange={value => onBackup({ username: value })} topic="sshUser" hint="如dmdba，不是数据库模式账号。" />
      <InitializationInput label="数据库服务器系统用户密码" value={form.backup.password} onChange={value => onBackup({ password: value })} topic="sshUser" password placeholder="填写该系统账号的登录密码" hint="仅用于本次验证，不以明文保存。" />
      <InitializationInput label="数据库服务器DM安装目录" value={form.backup.installationDirectory} onChange={value => onBackup({ installationDirectory: value })} topic="dmHome" placeholder="例：/home/dmdba/dmdbms" hint="填写包含bin文件夹的安装根目录，自动查找dexp、dimp。" />
      <InitializationInput label="数据库服务器备份暂存目录" value={form.backup.remoteDirectory} onChange={value => onBackup({ remoteDirectory: value })} topic="backupRemote" hint="导出文件先在数据库服务器生成。" />
    </div><div className="init-destination"><h2 className="init-section-title">工具箱服务器</h2><div className="form-grid">
      <InitializationInput label="工具箱服务器数据库备份保存目录" value={form.backup.localDirectory} onChange={value => onBackup({ localDirectory: value })} topic="backupLocal" wide hint="备份传回工具箱服务器后，保存在此目录。" />
    </div></div>
  </>;
  if (module.key === "LOGS") return <div className="form-grid">{pathInput("applicationLogDirectory", "应用日志目录", "从配置文件识别；可修改为应用实际使用的日志目录。", undefined, true, "例：/var/log/hr")}</div>;
  if (module.key === "FILES") return <div className="form-grid">{pathInput("uploadDirectory", "文件传输默认目录", "可保持默认，目录操作权限仍由系统用户决定。", undefined, true)}</div>;
  if (module.key === "INJECTION") return <><div className="init-source"><span>配置来源</span><code>{config?.path || "尚未绑定"}</code></div><div className="form-grid">{pathInput("injectionDirectory", "处理后的WAR包保存目录", "可保持默认，用于保存替换好配置文件的WAR包。", undefined, true)}</div></>;
  return <div className="form-grid">
    {pathInput("uploadDirectory", "文件上传目录")}{pathInput("backupDirectory", "数据库备份保存目录", undefined, "backupLocal")}
    {pathInput("packageDirectory", "升级包保存目录")}{pathInput("injectionDirectory", "处理后的WAR包保存目录")}
  </div>;
}
