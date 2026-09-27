import { useEffect, useMemo, useState } from "react";
import { Check, Database, FolderCheck, KeyRound, LoaderCircle, RefreshCw, Server, ShieldCheck, Waypoints } from "lucide-react";
import { api, type ApplicationDetection, type HostSnapshot, type InitializationCompletion, type InitializationPaths, type InitializationProject, type InitializationView } from "../api/client";
import "./onboarding.css";

const steps = ["项目环境", "应用配置", "目录验证", "安全设置"];
const blankProject: InitializationProject = { applicationName: "", middlewareType: null, databaseType: null, redisEnabled: false, interfaceEnabled: false };

function bytes(value: number) {
  if (!value) return "未识别";
  return `${(value / 1024 / 1024 / 1024).toFixed(value >= 10 * 1024 ** 3 ? 0 : 1)} GB`;
}

function determineStep(draft: InitializationView) {
  if (draft.paths?.workDirectoriesVerified) return 3;
  if (draft.applicationConfig?.selectedDatabaseId) return 2;
  if (draft.project?.applicationName) return 1;
  return 0;
}

const blankCompletion: InitializationCompletion = {
  secondaryPassword: "",
  secondaryPasswordConfirmation: "",
  securityQuestion: "",
  securityAnswer: "",
};

export function InitializationPage({ csrfToken, onCompleted = () => undefined }: { csrfToken: string; onCompleted?: () => void }) {
  const [step, setStep] = useState(0);
  const [draft, setDraft] = useState<InitializationView | null>(null);
  const [snapshot, setSnapshot] = useState<HostSnapshot | null>(null);
  const [project, setProject] = useState<InitializationProject>(blankProject);
  const [configPath, setConfigPath] = useState("");
  const [detection, setDetection] = useState<ApplicationDetection | null>(null);
  const [selectedDatabase, setSelectedDatabase] = useState("");
  const [paths, setPaths] = useState<InitializationPaths | null>(null);
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [completion, setCompletion] = useState<InitializationCompletion>(blankCompletion);

  const load = async () => {
    setLoading(true);
    setError(null);
    try {
      const current = await api.initializationDraft();
      setDraft(current);
      setProject({ ...blankProject, ...current.project });
      setConfigPath(current.applicationConfig?.path ?? "");
      setPaths(current.paths);
      setStep(determineStep(current));
      setSnapshot(await api.hostSnapshot());
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "初始化信息读取失败");
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => { void load(); }, []);

  const matchingDatabases = useMemo(() => detection?.databases.filter((item) => item.type === project.databaseType) ?? [], [detection, project.databaseType]);
  const projectReady = Boolean(project.applicationName?.trim() && project.middlewareType && project.databaseType);
  const configReady = Boolean(detection && selectedDatabase);
  const completionReady = completion.secondaryPassword.length >= 8
    && completion.secondaryPassword === completion.secondaryPasswordConfirmation
    && Boolean(completion.securityQuestion.trim())
    && completion.securityAnswer.trim().length >= 2;

  const saveProject = async () => {
    setSaving(true); setError(null);
    try {
      const next = await api.saveInitializationProject(project, csrfToken);
      setDraft(next); setPaths(next.paths); setStep(1);
    } catch (reason) { setError(reason instanceof Error ? reason.message : "项目环境保存失败"); }
    finally { setSaving(false); }
  };

  const detectConfig = async () => {
    setSaving(true); setError(null);
    try {
      const result = await api.detectApplicationConfig(configPath, csrfToken);
      setDetection(result);
      const matches = result.databases.filter((item) => item.type === project.databaseType);
      setSelectedDatabase(matches.length === 1 ? matches[0].id : "");
    } catch (reason) { setError(reason instanceof Error ? reason.message : "应用配置识别失败"); }
    finally { setSaving(false); }
  };

  const continueFromConfig = async () => {
    if (!detection) return;
    setSaving(true); setError(null);
    try {
      const next = matchingDatabases.length > 1
        ? await api.selectInitializationDatabase(selectedDatabase, csrfToken)
        : await api.initializationDraft();
      setDraft(next); setPaths(next.paths); setStep(2);
    } catch (reason) { setError(reason instanceof Error ? reason.message : "数据库配置保存失败"); }
    finally { setSaving(false); }
  };

  const validatePaths = async () => {
    if (!paths) return;
    setSaving(true); setError(null);
    try {
      const next = await api.saveInitializationPaths(paths, csrfToken);
      setDraft(next); setPaths(next.paths); setStep(3);
    } catch (reason) { setError(reason instanceof Error ? reason.message : "目录验证失败"); }
    finally { setSaving(false); }
  };

  const completeInitialization = async () => {
    setSaving(true); setError(null);
    try {
      const next = await api.completeInitialization(completion, csrfToken);
      setDraft(next);
      if (next.state === "READY") onCompleted();
    } catch (reason) { setError(reason instanceof Error ? reason.message : "初始化验证失败"); }
    finally { setSaving(false); }
  };

  return <main className="setup-page">
    <aside className="setup-rail">
      <div className="product-sign product-sign-light"><span>HR</span><strong>工作台初始化</strong></div>
      <nav aria-label="初始化进度">{steps.map((label, index) => <div key={label} className={`setup-step ${index === step ? "is-active" : ""} ${index < step ? "is-done" : ""}`}><span>{index < step ? <Check size={15} /> : index + 1}</span><div><strong>{label}</strong><small>{index < step ? "已完成" : index === step ? "当前步骤" : "待配置"}</small></div></div>)}</nav>
    </aside>
    <section className="setup-content">
      <header className="setup-header"><span>步骤 {step + 1} / 4</span><strong>{steps[step]}</strong></header>
      <div className="setup-main">
        {loading && <div className="detect-state" role="status"><LoaderCircle className="spin" size={22} />正在读取初始化信息</div>}

        {!loading && step === 0 && <>
          <div className="setup-title"><div><h1>项目环境</h1><p>确认本项目使用的组件。</p></div><button className="secondary-action" type="button" onClick={() => void load()}><RefreshCw size={16} />重新检测</button></div>
          {snapshot && <section className="host-strip"><span className="host-strip-icon"><Server size={18} /></span><div><small>当前主机</small><strong>{snapshot.hostname}</strong></div><dl><div><dt>系统</dt><dd>{snapshot.operatingSystem} {snapshot.operatingSystemVersion}</dd></div><div><dt>架构</dt><dd>{snapshot.architecture}</dd></div><div><dt>资源</dt><dd>{snapshot.cpuCores} 核 / {bytes(snapshot.memoryTotalBytes)}</dd></div></dl><span className="status-ok"><Check size={14} />检测完成</span></section>}
          <section className="setup-form-panel">
            <label className="field full"><span>应用名称</span><input value={project.applicationName ?? ""} onChange={(event) => setProject({ ...project, applicationName: event.target.value })} placeholder="例如 HR3" /></label>
            <ChoiceField legend="应用中间件" value={project.middlewareType} choices={[["TOMCAT", "Tomcat"], ["TONGWEB", "TongWeb"], ["BES", "BES"], ["OTHER", "其他"]]} onChange={(value) => setProject({ ...project, middlewareType: value as InitializationProject["middlewareType"] })} />
            <ChoiceField legend="数据库" value={project.databaseType} choices={[["DM", "达梦"], ["MYSQL", "MySQL"]]} onChange={(value) => setProject({ ...project, databaseType: value as InitializationProject["databaseType"] })} />
            <div className="toggle-row full"><label><input type="checkbox" checked={project.redisEnabled} onChange={(event) => setProject({ ...project, redisEnabled: event.target.checked })} />使用 Redis</label><label><input type="checkbox" checked={project.interfaceEnabled} onChange={(event) => setProject({ ...project, interfaceEnabled: event.target.checked })} />使用接口包</label></div>
          </section>
        </>}

        {!loading && step === 1 && <>
          <div className="setup-title"><div><h1>应用配置</h1><p>读取当前实际生效的配置文件。</p></div></div>
          <section className="setup-form-panel compact-form"><label className="field full"><span>application.yml 路径</span><div className="inline-field"><input value={configPath} onChange={(event) => setConfigPath(event.target.value)} placeholder="/app/hr3/config/application.yml" /><button className="primary-action" type="button" onClick={() => void detectConfig()} disabled={!configPath.trim() || saving}>{saving ? <LoaderCircle className="spin" size={16} /> : <Waypoints size={16} />}识别配置</button></div></label></section>
          {detection && <section className="detection-grid">
            <div className="detection-card detection-wide"><header><Database size={17} /><strong>数据库连接</strong></header>{matchingDatabases.map((item) => <label className="candidate-row" key={item.id}><input type="radio" name="database" checked={selectedDatabase === item.id} onChange={() => setSelectedDatabase(item.id)} /><span><strong>{item.database}</strong><small>{item.host}:{item.port}</small></span><em>{item.username}</em></label>)}</div>
            {project.redisEnabled && detection.redis && <div className="detection-card"><header><Waypoints size={17} /><strong>Redis</strong></header><b>{detection.redis.host}:{detection.redis.port} / DB {detection.redis.database}</b><small>{detection.redis.passwordConfigured ? "密码已配置" : "无密码"}</small></div>}
            <div className="detection-card"><header><FolderCheck size={17} /><strong>应用日志</strong></header><b>{detection.logDirectory || "未识别，下一步填写"}</b></div>
          </section>}
        </>}

        {!loading && step === 2 && paths && <>
          <div className="setup-title"><div><h1>目录验证</h1><p>验证工作台需要读写的实际目录。</p></div></div>
          <section className="setup-form-panel path-form">
            <PathField label="应用日志目录" value={paths.applicationLogDirectory ?? ""} onChange={(value) => setPaths({ ...paths, applicationLogDirectory: value })} full />
            {project.middlewareType === "TOMCAT" && <PathField label="Tomcat 安装目录" value={paths.tomcatHome ?? ""} onChange={(value) => setPaths({ ...paths, tomcatHome: value })} full />}
            <PathField label="前端部署目录（选填）" value={paths.frontendDirectory ?? ""} onChange={(value) => setPaths({ ...paths, frontendDirectory: value })} full />
            <PathField label="文件上传目录" value={paths.uploadDirectory} onChange={(value) => setPaths({ ...paths, uploadDirectory: value })} />
            <PathField label="数据库备份目录" value={paths.backupDirectory} onChange={(value) => setPaths({ ...paths, backupDirectory: value })} />
            <PathField label="升级包目录" value={paths.packageDirectory} onChange={(value) => setPaths({ ...paths, packageDirectory: value })} />
            <PathField label="WAR 注入目录" value={paths.injectionDirectory} onChange={(value) => setPaths({ ...paths, injectionDirectory: value })} />
          </section>
        </>}

        {!loading && step === 3 && draft && <>
          <div className="setup-title"><div><h1>安全设置</h1><p>验证当前连接并设置高级功能密码。</p></div></div>
          <div className="security-layout">
            <section className="verification-panel">
              <header><ShieldCheck size={18} /><strong>启用前校验</strong></header>
              <VerificationRow icon={<Database size={16} />} label="数据库" value={`${draft.applicationConfig.databaseHost}:${draft.applicationConfig.databasePort}`} />
              {project.redisEnabled && <VerificationRow icon={<Waypoints size={16} />} label="Redis" value={`${draft.applicationConfig.redisHost}:${draft.applicationConfig.redisPort} / DB ${draft.applicationConfig.redisDatabase}`} />}
              <VerificationRow icon={<FolderCheck size={16} />} label="应用日志" value={draft.applicationConfig.logDirectory ?? "未识别"} />
              <VerificationRow icon={<FolderCheck size={16} />} label="工作目录" value="已验证读写权限" ready />
            </section>
            <section className="setup-form-panel security-form">
              <div className="security-form-title"><span><KeyRound size={17} /></span><strong>二级密码</strong></div>
              <label className="field"><span>二级密码</span><input type="password" autoComplete="new-password" value={completion.secondaryPassword} onChange={(event) => setCompletion({ ...completion, secondaryPassword: event.target.value })} /></label>
              <label className="field"><span>确认二级密码</span><input type="password" autoComplete="new-password" value={completion.secondaryPasswordConfirmation} onChange={(event) => setCompletion({ ...completion, secondaryPasswordConfirmation: event.target.value })} /></label>
              <label className="field full"><span>安全问题</span><input value={completion.securityQuestion} onChange={(event) => setCompletion({ ...completion, securityQuestion: event.target.value })} /></label>
              <label className="field full"><span>安全问题答案</span><input type="password" value={completion.securityAnswer} onChange={(event) => setCompletion({ ...completion, securityAnswer: event.target.value })} /></label>
            </section>
          </div>
        </>}
        {error && <div className="form-error setup-error" role="alert">{error}</div>}
      </div>
      <footer className="setup-footer">
        <button className="secondary-action" type="button" disabled={step === 0 || saving} onClick={() => setStep((value) => Math.max(0, value - 1))}>上一步</button>
        {step === 0 && <button className="primary-action" type="button" disabled={!projectReady || saving} onClick={() => void saveProject()}>{saving ? "保存中" : "保存并继续"}</button>}
        {step === 1 && <button className="primary-action" type="button" disabled={!configReady || saving} onClick={() => void continueFromConfig()}>下一步</button>}
        {step === 2 && <button className="primary-action" type="button" disabled={saving} onClick={() => void validatePaths()}>{saving ? "验证中" : "验证目录"}</button>}
        {step === 3 && <button className="primary-action" type="button" disabled={!completionReady || saving} onClick={() => void completeInitialization()}>{saving ? <><LoaderCircle className="spin" size={16} />正在验证</> : "验证并启用"}</button>}
      </footer>
    </section>
  </main>;
}

function VerificationRow({ icon, label, value, ready = false }: { icon: React.ReactNode; label: string; value: string; ready?: boolean }) {
  return <div className="verification-row"><span>{icon}</span><div><small>{label}</small><strong>{value}</strong></div><em className={ready ? "is-ready" : ""}>{ready ? "已通过" : "待验证"}</em></div>;
}

function ChoiceField({ legend, value, choices, onChange }: { legend: string; value: string | null; choices: string[][]; onChange: (value: string) => void }) {
  return <fieldset className="field full"><legend>{legend}</legend><div className="choice-row">{choices.map(([key, label]) => <button type="button" key={key} aria-pressed={value === key} onClick={() => onChange(key)}>{label}</button>)}</div></fieldset>;
}

function PathField({ label, value, onChange, full = false }: { label: string; value: string; onChange: (value: string) => void; full?: boolean }) {
  return <label className={`field ${full ? "full" : ""}`}><span>{label}</span><input value={value} onChange={(event) => onChange(event.target.value)} /></label>;
}
