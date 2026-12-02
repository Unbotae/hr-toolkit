import {BackupFingerprint} from "../features/center/BackupFingerprint";
import {browserScope} from "../features/center/scope";
import { Activity, AlertCircle, ShieldCheck, Cable, CheckCircle2, FileClock, KeyRound, LoaderCircle, RotateCcw, Save, Settings2 } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import { api, type ConfigurationDriftView, type DatabaseBackupVerification, type DatabaseBackupView,
  type InitializationView, type InterfacePackageSettings, type PlatformSettingsView } from "../api/client";
import { InitializationPage } from "./InitializationPage";
import { SettingsCorePanel } from "./SettingsCorePanel";
import { SettingsRetentionPanel } from "./SettingsRetentionPanel";
import { SettingsThresholdPanel } from "./SettingsThresholdPanel";
import "./settings.css";

const empty: DatabaseBackupVerification = { host: "", sshPort: 22, username: "dmdba", password: "",
  dexpPath: "", dimpPath: "", remoteDirectory: "", localDirectory: "" };

export function SettingsPage({ csrfToken, unlocked, unlockToken, windowId, onRequireUnlock = () => undefined,
  onCapabilitiesChanged = () => undefined }: {
  csrfToken: string; unlocked: boolean; unlockToken: string; windowId: string; onRequireUnlock?: () => void;
  onCapabilitiesChanged?: () => void;
}) {
  const [view, setView] = useState<DatabaseBackupView | null>(null);
  const [section, setSection] = useState<"core" | "drift" | "thresholds" | "retention" | "backup" | "interface">(new URLSearchParams(window.location.search).get("section")==="drift"?"drift":"core");
  const [platform, setPlatform] = useState<PlatformSettingsView | null>(null);
  const [drift, setDrift] = useState<ConfigurationDriftView | null>(null);
  const [initialization, setInitialization] = useState<InitializationView | null>(null);
  const [interfaceForm, setInterfaceForm] = useState<InterfacePackageSettings>({ enabled: false, jarPath: "", configPath: "",
    startCommand: "nohup java -Dfile.encoding=UTF-8 -Dspring.config.location=/path/application.yml -Xms1024M -Xmx4096M -jar /path/longshine-api.jar > nohup.out 2>&1 &",
    port: null, healthUrl: "", startupTimeoutSeconds: 600 });
  const [interfaceVerified, setInterfaceVerified] = useState(false);
  const [form, setForm] = useState<DatabaseBackupVerification>(empty);
  const [loading, setLoading] = useState(true); const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null); const [notice, setNotice] = useState<string | null>(null);
  const readSequence=useRef(0);
  const node=Boolean(browserScope().nodeId);
  const load = async () => { const seq=++readSequence.current;setLoading(true); setError(null); try {
    const [result, packages, platformSettings, configuration, initializationView] = await Promise.all([
      node && (!unlocked || section!=="backup") ? null : api.databaseBackup(), node && (!unlocked || section!=="interface") ? null : api.packageUpgrade(), api.platformSettings(), api.configurationDrift(),
      api.initializationDraft().catch(() => null),
    ]); if(seq!==readSequence.current)return;setView(result); setPlatform(platformSettings); setDrift(configuration); setInitialization(initializationView); if(result)setForm({ host: result.settings.host,
      ...(browserScope().nodeId?{sshHostFingerprint:initializationView?.backup?.sshHostFingerprint || result.settings.sshHostFingerprint || "",sshHostKeyType:initializationView?.backup?.sshHostKeyType || result.settings.sshHostKeyType || "",installationDirectory:initializationView?.backup?.installationDirectory || result.settings.installationDirectory || ""}:{}),
      sshPort: result.settings.sshPort || 22, username: result.settings.username || "dmdba", password: "",
      dexpPath: result.settings.dexpPath, dimpPath: result.settings.dexpPath.replace(/dexp$/, "dimp"),
      remoteDirectory: result.settings.remoteDirectory, localDirectory: result.settings.localDirectory });
    if(packages){setInterfaceForm({ enabled: packages.interfaceSettings.enabled, jarPath: packages.interfaceSettings.jarPath || "",
      configPath: packages.interfaceSettings.configPath || "", startCommand: packages.interfaceSettings.startCommand || "",
      port: packages.interfaceSettings.port, healthUrl: packages.interfaceSettings.healthUrl || "",
      startupTimeoutSeconds: packages.interfaceSettings.startupTimeoutSeconds ?? 600 });
    setInterfaceVerified(packages.interfaceSettings.verified);}
  } catch (reason) { if(seq===readSequence.current)setError(reason instanceof Error ? reason.message : "设置读取失败"); } finally { if(seq===readSequence.current)setLoading(false); } };
  useEffect(() => { void load();return ()=>{++readSequence.current;}; }, [node && unlocked,node ? section : ""]);
  const update = (key: keyof DatabaseBackupVerification, value: string | number) => setForm((current) => ({ ...current, [key]: value }));
  const verify = async () => {
    if (!unlocked) { onRequireUnlock(); return; }
    setSaving(true); setError(null); setNotice(null);
    try { const result = await api.verifyDatabaseBackup(form, csrfToken, windowId, unlockToken); setView(result);
      setForm((current) => ({ ...current, password: "" })); setNotice("数据库备份环境验证通过"); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "数据库备份环境验证失败"); }
    finally { setSaving(false); }
  };
  const saveInterface = async () => { if (!unlocked) { onRequireUnlock(); return; } setSaving(true); setError(null); setNotice(null);
    try { const result = await api.saveInterfacePackageSettings(interfaceForm, csrfToken, windowId, unlockToken);
      setInterfaceVerified(result.interfaceSettings.verified); setNotice(interfaceForm.enabled ? "接口包运行配置已验证并保存" : "接口包功能已关闭"); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "接口包设置保存失败"); } finally { setSaving(false); } };
  const checkedAction = async (action: () => Promise<void>, success: string) => {
    setSaving(true); setError(null); setNotice(null);
    try { await action(); setNotice(success); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "设置操作失败"); }
    finally { setSaving(false); }
  };
  const requireUnlock = (action: () => Promise<void>) => {
    if (!unlocked) { onRequireUnlock(); return; }
    void action();
  };
  const checkConfiguration = () => void checkedAction(async () => {
    setDrift(await api.checkConfigurationDrift(csrfToken));
    window.dispatchEvent(new Event("hr-node-configuration-changed"));
  }, "配置检查完成");
  const revalidateConfiguration = (component?:ConfigurationDriftView["components"][number]["key"]) => requireUnlock(() => checkedAction(async () => {
    setDrift(component ? await api.revalidateConfiguration(csrfToken, windowId, unlockToken, component) : await api.revalidateConfiguration(csrfToken, windowId, unlockToken));
    onCapabilitiesChanged();
    window.dispatchEvent(new Event("hr-node-configuration-changed"));
  }, "核心配置已重新验证"));
  const saveThresholds = () => requireUnlock(() => checkedAction(async () => {
    if (platform) setPlatform(await api.saveResourceThresholds(platform.thresholds, csrfToken, windowId, unlockToken));
  }, "资源阈值已保存"));
  const saveRetention = () => requireUnlock(() => checkedAction(async () => {
    if (platform) setPlatform(await api.saveRetentionSettings(platform.retention, csrfToken, windowId, unlockToken));
  }, "保留设置已保存"));
  return <div className="settings-page">
    <header className="page-heading"><div><h1>设置</h1></div><button className="icon-command" aria-label="重新读取设置" onClick={() => void load()}>
      <RotateCcw size={15} className={loading ? "is-spinning" : undefined} /></button></header>
    <div className="settings-layout">
      <aside>
        <button className={section === "core" ? "is-active" : ""} type="button" onClick={() => setSection("core")}><Settings2 size={16} />核心配置</button>
        {node && <button className={section === "drift" ? "is-active" : ""} type="button" onClick={()=>setSection("drift")}><ShieldCheck size={16}/>配置变更</button>}
        <button className={section === "thresholds" ? "is-active" : ""} type="button" onClick={() => setSection("thresholds")}><Activity size={16} />资源阈值</button>
        <button className={section === "retention" ? "is-active" : ""} type="button" onClick={() => setSection("retention")}><FileClock size={16} />记录保留</button>
        <button className={section === "backup" ? "is-active" : ""} type="button" onClick={() => setSection("backup")}><KeyRound size={16} />数据库备份</button>
        <button className={section === "interface" ? "is-active" : ""} type="button" onClick={() => setSection("interface")}><Cable size={16} />接口包</button>
      </aside>
      <div className="settings-content">
      {error && <div className="settings-message is-error" role="alert"><AlertCircle size={14} />{error}</div>}
      {notice && <div className="settings-message is-success"><CheckCircle2 size={14} />{notice}</div>}
      {node && !unlocked && <button type="button" className="settings-save" onClick={onRequireUnlock}>输入二级密码以修改节点设置</button>}
      {section === "core" && (initialization ? <InitializationPage mode="settings" initialView={initialization}
        csrfToken={csrfToken} windowId={windowId} unlockToken={unlockToken}
        onCompleted={() => { void load(); onCapabilitiesChanged(); }} /> : <SettingsCorePanel view={drift} loading={loading} saving={saving}
        onCheck={checkConfiguration} onRevalidate={revalidateConfiguration} />)}
      {node && drift?.backupStopPending && <div className="settings-message">数据库自动备份计划已停用，等待确认。 <a href={new URL("nodes/"+browserScope().nodeId+"/database/backup?tab=schedule",browserScope().base).href}>处理备份计划</a></div>}
      {section === "drift" && <SettingsCorePanel byComponent view={drift} loading={loading} saving={saving} onCheck={checkConfiguration} onRevalidate={revalidateConfiguration}/>}
      {section === "thresholds" && <SettingsThresholdPanel value={platform?.thresholds ?? null} saving={saving}
        onChange={(thresholds) => setPlatform((current) => current ? { ...current, thresholds } : current)} onSave={saveThresholds} />}
      {section === "retention" && <SettingsRetentionPanel value={platform?.retention ?? null} saving={saving}
        onChange={(retention) => setPlatform((current) => current ? { ...current, retention } : current)} onSave={saveRetention} />}
      {section === "backup" && <section className="settings-panel" aria-label="数据库备份环境设置">
        <header><div><h2>数据库服务器连接</h2><span>用于远端执行 dexp 并将备份传回应用服务器</span></div>
          <span className={`settings-state ${view?.settings.verified ? "is-ok" : ""}`}>
            {view?.settings.verified ? <><CheckCircle2 size={14} />已验证</> : "未验证"}</span></header>
        {loading && !view ? <div className="settings-loading"><LoaderCircle className="is-spinning" size={18} />正在读取</div> : <form onSubmit={(event) => { event.preventDefault(); void verify(); }}>
          <div className="settings-grid settings-grid--server">
            <label><span>服务器地址</span><input value={form.host} onChange={(e) => update("host", e.target.value)} placeholder="192.168.1.20" /></label>
            <label><span>SSH 端口</span><input type="number" min={1} max={65535} value={form.sshPort} onChange={(e) => update("sshPort", Number(e.target.value))} /></label>
            {browserScope().nodeId && <><label>SSH 主机指纹<input value={form.sshHostFingerprint || ""} onChange={e=>update("sshHostFingerprint",e.target.value.trim())} placeholder="SHA256:…"/></label><label>SSH 主机密钥类型<select value={form.sshHostKeyType || ""} onChange={e=>update("sshHostKeyType",e.target.value)}><option value="">自动匹配</option>{["ED25519","ECDSA","RSA"].map(t=><option key={t}>{t}</option>)}</select></label></>}
            {node && <BackupFingerprint key={JSON.stringify([form.host,form.sshPort,form.sshHostKeyType])} host={form.host} port={form.sshPort} read={()=>{if(!unlocked){onRequireUnlock();return Promise.reject(new Error("请先解锁节点设置"));}return api.backupFingerprint("backup",{host:form.host,sshPort:form.sshPort,sshHostKeyType:form.sshHostKeyType},csrfToken,windowId,unlockToken);}} onAccept={value=>setForm(f=>({...f,...value}))}/>}
            <label><span>运行用户</span><input value={form.username} onChange={(e) => update("username", e.target.value)} placeholder="dmdba" /></label>
            <label><span>SSH 密码</span><input aria-label="SSH 密码" type="password" value={form.password} onChange={(e) => update("password", e.target.value)} autoComplete="new-password" /><small>密码仅用于本次验证，不保存</small></label>
          </div>
          <div className="settings-divider" />
          <div className="settings-grid">
            {browserScope().nodeId && <label>数据库服务器 DM 安装目录<input value={form.installationDirectory || ""} onChange={e=>update("installationDirectory",e.target.value)} placeholder="/home/dmdba/dmdbms"/></label>}
            <label><span>dexp 路径</span><input value={form.dexpPath} onChange={(e) => update("dexpPath", e.target.value)} placeholder="/home/dmdba/dmdbms/bin/dexp" /></label>
            <label><span>dimp 路径</span><input value={form.dimpPath} onChange={(e) => update("dimpPath", e.target.value)} placeholder="/home/dmdba/dmdbms/bin/dimp" /></label>
            <label><span>数据库服务器临时目录</span><input value={form.remoteDirectory} onChange={(e) => update("remoteDirectory", e.target.value)} placeholder="/home/dmdba/hr-toolkit-backup" /></label>
            <label><span>应用服务器数据库备份保存路径</span><input value={form.localDirectory} onChange={(e) => update("localDirectory", e.target.value)} placeholder="/home/hr-toolkit/backups" /></label>
          </div>
          <footer><span>{view?.settings.verifiedAt ? `上次验证 ${new Date(view.settings.verifiedAt).toLocaleString()}` : ""}</span>
            <button className="button button--primary" disabled={saving} type="submit">{saving ? <LoaderCircle size={15} className="is-spinning" /> : <Save size={15} />}{saving ? "正在验证" : "验证并保存"}</button></footer>
        </form>}
      </section>}
      {section === "interface" && <section className="settings-panel" aria-label="接口包运行设置">
        <header><div><h2>接口包运行配置</h2><span>用于接口 JAR 的停止、替换、启动和结果校验</span></div>
          <span className={`settings-state ${interfaceVerified ? "is-ok" : ""}`}>{interfaceVerified ? <><CheckCircle2 size={14}/>已验证</> : "未验证"}</span></header>
        <form onSubmit={(event)=>{event.preventDefault();void saveInterface();}}><div className="settings-grid">
          <label className="settings-toggle"><span>启用接口包升级</span><input type="checkbox" checked={interfaceForm.enabled} onChange={(e)=>setInterfaceForm({...interfaceForm,enabled:e.target.checked})}/></label>
          <label><span>接口 JAR 路径</span><input disabled={!interfaceForm.enabled} value={interfaceForm.jarPath} onChange={(e)=>setInterfaceForm({...interfaceForm,jarPath:e.target.value})} placeholder="/home/api/longshine-api.jar"/></label>
          <label><span>接口配置文件</span><input disabled={!interfaceForm.enabled} value={interfaceForm.configPath} onChange={(e)=>setInterfaceForm({...interfaceForm,configPath:e.target.value})} placeholder="/home/api/application.yml"/></label>
          <label><span>运行端口</span><input disabled={!interfaceForm.enabled} type="number" min={1} max={65535} value={interfaceForm.port ?? ""} onChange={(e)=>setInterfaceForm({...interfaceForm,port:e.target.value?Number(e.target.value):null})} placeholder="可留空"/></label>
          <label className="settings-span-2"><span>启动命令</span><textarea disabled={!interfaceForm.enabled} rows={4} value={interfaceForm.startCommand} onChange={(e)=>setInterfaceForm({...interfaceForm,startCommand:e.target.value})}/></label>
          <label className="settings-span-2"><span>健康检查地址</span><input disabled={!interfaceForm.enabled} value={interfaceForm.healthUrl} onChange={(e)=>setInterfaceForm({...interfaceForm,healthUrl:e.target.value})} placeholder="可留空，例如 http://127.0.0.1:19090/health"/></label>
          <label><span>启动等待时间（秒）</span><input type="number" min={30} max={1800} disabled={!interfaceForm.enabled} value={interfaceForm.startupTimeoutSeconds ?? 600} onChange={(e)=>setInterfaceForm({...interfaceForm,startupTimeoutSeconds:Number(e.target.value)})}/></label>
        </div><footer><span></span><button className="button button--primary" disabled={saving} type="submit">{saving?<LoaderCircle size={15} className="is-spinning"/>:<Save size={15}/>}验证并保存</button></footer></form>
      </section>}
      </div>
    </div>
  </div>;
}
