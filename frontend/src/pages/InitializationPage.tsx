import { useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { AlertCircle, Check, ChevronLeft, ChevronRight, CircleHelp, Database, Folder, LoaderCircle, LockKeyhole, Server, ShieldCheck, Waypoints } from "lucide-react";
import { api, type ApplicationDetection, type DatabaseBackupVerification, type InitializationCompletion, type InitializationModule, type InitializationModuleKey, type InitializationModuleStatus, type InitializationPaths, type InitializationView, type InterfacePackageSettings } from "../api/client";
import "./onboarding.css";

export type InitializationPageMode = "initialization" | "settings";

const MODULES: Array<{ key: InitializationModuleKey; label: string }> = [
  { key: "WORKSPACE", label: "工作目录" }, { key: "DATABASE", label: "数据库" }, { key: "REDIS", label: "Redis" },
  { key: "LOGS", label: "应用日志" }, { key: "MIDDLEWARE", label: "中间件" }, { key: "FRONTEND", label: "前端升级" },
  { key: "WAR", label: "WAR升级" }, { key: "INTERFACE", label: "接口升级" }, { key: "INJECTION", label: "WAR注入" },
  { key: "FILES", label: "文件传输" }, { key: "TERMINAL", label: "终端" }, { key: "BACKUP", label: "数据库备份" },
];

const emptyPaths: InitializationPaths = {
  applicationLogDirectory: "", tomcatHome: "", frontendDirectory: "", uploadDirectory: "/work/uploads",
  backupDirectory: "/work/backups", packageDirectory: "/work/packages", injectionDirectory: "/work/packages/war-injected",
};

function emptyModules(): InitializationModule[] {
  return MODULES.map(({ key, label }) => ({ key, label, status: "UNVERIFIED", message: "待验证", detail: null, verifiedAt: null, features: [] }));
}

function emptyView(bindingVerified = false): InitializationView {
  return { state: "UNINITIALIZED", bindingVerified, modules: emptyModules(), paths: { ...emptyPaths }, project: { applicationName: "HR应用", middlewareType: "OTHER", databaseType: "DM", redisEnabled: false, interfaceEnabled: false }, applicationConfig: {} };
}

function normalizeModules(view: InitializationView | null) {
  return view?.modules?.length ? view.modules : emptyModules();
}

function errorMessage(reason: unknown, fallback: string) {
  return reason instanceof Error ? reason.message : fallback;
}

function statusLabel(status: InitializationModuleStatus) {
  return { UNVERIFIED: "未验证", PASSED: "已通过", FAILED: "验证失败", SKIPPED: "已跳过" }[status];
}

type FormState = {
  paths: InitializationPaths;
  middlewareType: "TOMCAT" | "TONGWEB" | "BES" | "OTHER";
  interfacePackage: InterfacePackageSettings;
  backup: DatabaseBackupVerification;
};

function createForm(detection: ApplicationDetection | null, draft: InitializationView | null = null): FormState {
  const db = detection?.databases?.[0];
  const logDirectory = detection?.logDirectory ?? draft?.applicationConfig.logDirectory ?? "";
  const savedPaths: Partial<InitializationPaths> = draft?.paths ?? {};
  const savedInterface = draft?.interfacePackage;
  const savedBackup = draft?.backup;
  return {
    paths: { ...emptyPaths, ...savedPaths, applicationLogDirectory: logDirectory, uploadDirectory: savedPaths.uploadDirectory ?? emptyPaths.uploadDirectory, backupDirectory: savedPaths.backupDirectory ?? emptyPaths.backupDirectory, packageDirectory: savedPaths.packageDirectory ?? emptyPaths.packageDirectory, injectionDirectory: savedPaths.injectionDirectory ?? emptyPaths.injectionDirectory },
    middlewareType: draft?.project?.middlewareType ?? "OTHER",
    interfacePackage: { enabled: draft?.project?.interfaceEnabled ?? false,
      jarPath: savedInterface?.jarPath ?? "", configPath: savedInterface?.configPath ?? "",
      startCommand: savedInterface?.startCommand ?? "java -jar interface.jar", port: savedInterface?.port ?? null,
      healthUrl: savedInterface?.healthUrl ?? "", startupTimeoutSeconds: savedInterface?.startupTimeoutSeconds ?? 600 },
    backup: {
      host: savedBackup?.host ?? db?.host ?? draft?.applicationConfig.databaseHost ?? "",
      sshPort: savedBackup?.sshPort ?? 22, username: savedBackup?.username ?? "dmdba", password: "",
      installationDirectory: savedBackup?.installationDirectory ?? "", dexpPath: savedBackup?.dexpPath ?? "",
      dimpPath: savedBackup?.dimpPath ?? "", remoteDirectory: savedBackup?.remoteDirectory ?? "/tmp/hr-toolkit-backups",
      localDirectory: savedBackup?.localDirectory ?? savedPaths.backupDirectory ?? emptyPaths.backupDirectory,
    },
  };
}

export function InitializationPage({
  csrfToken,
  mode = "initialization",
  onCompleted = () => undefined,
  initialView,
  windowId = "",
  unlockToken = "",
}: {
  csrfToken: string;
  mode?: InitializationPageMode;
  onCompleted?: () => void;
  initialView?: InitializationView;
  windowId?: string;
  unlockToken?: string;
}) {
  const settingsMode = mode === "settings";
  const [view, setView] = useState<InitializationView | null>(() => initialView ?? (settingsMode ? emptyView(true) : null));
  const [detection, setDetection] = useState<ApplicationDetection | null>(null);
  const [path, setPath] = useState("");
  const [applicationName, setApplicationName] = useState("HR应用");
  const [bindMiddleware, setBindMiddleware] = useState<"TOMCAT" | "TONGWEB" | "BES" | "OTHER">("OTHER");
  const [bindDatabase, setBindDatabase] = useState<"DM" | "MYSQL">("DM");
  const [bindInterfaceEnabled, setBindInterfaceEnabled] = useState(false);
  const [candidateId, setCandidateId] = useState("");
  const [currentIndex, setCurrentIndex] = useState(settingsMode ? 0 : -1);
  const [visited, setVisited] = useState<Set<number>>(() => new Set(settingsMode ? [0] : []));
  const [form, setForm] = useState<FormState>(() => createForm(null, initialView ?? null));
  const [completion, setCompletion] = useState<InitializationCompletion>({ secondaryPassword: "", secondaryPasswordConfirmation: "", securityQuestion: "", securityAnswer: "", acceptUnavailable: false });
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [host, setHost] = useState<{ hostname?: string; currentUser?: string } | null>(null);
  const bindingGeneration = useRef(0);
  const editGeneration = useRef(0);
  const moduleEdits = useRef(new Map<InitializationModuleKey, number>());

  const withPendingEdits = (next: InitializationView): InitializationView => ({
    ...next,
    modules: normalizeModules(next).map((module) => moduleEdits.current.has(module.key)
      ? { ...module, status: "UNVERIFIED", message: "已修改，待重新验证", detail: null, verifiedAt: null }
      : module),
  });

  const modules = normalizeModules(view);
  const current = currentIndex >= 0 ? modules[currentIndex] : null;
  const isBinding = !view || !view.bindingVerified || currentIndex < 0;
  const isSummary = currentIndex >= modules.length;
  const backupUnsupported = current?.key === "BACKUP" && view?.project.databaseType !== "DM";
  const candidates = detection?.databases ?? [];
  const needsCandidate = Boolean(detection && candidates.length > 1 && !view?.bindingVerified);
  const unavailable = modules.filter((item) => item.status === "FAILED" || item.status === "SKIPPED");
  const allResolved = modules.every((item) => item.status !== "UNVERIFIED");
  const securityReady = settingsMode || (completion.secondaryPassword.length >= 8 && completion.secondaryPassword === completion.secondaryPasswordConfirmation && Boolean(completion.securityQuestion.trim()) && completion.securityAnswer.trim().length >= 2);

  useEffect(() => {
    if (initialView) {
      setView(withPendingEdits(initialView));
      if (!moduleEdits.current.size) setForm(createForm(null, initialView));
      setApplicationName(initialView.project?.applicationName || "HR应用");
      setPath(initialView.bindingVerified || settingsMode ? (initialView.applicationConfig.path || "") : "");
      setBindMiddleware(initialView.project?.middlewareType ?? "OTHER");
      setBindDatabase(initialView.project?.databaseType ?? "DM");
      setBindInterfaceEnabled(Boolean(initialView.project?.interfaceEnabled));
      if (initialView.bindingVerified) { setCurrentIndex(0); setVisited(new Set([0])); }
      return;
    }
    let active = true;
    setLoading(true);
    void api.initializationDraft().then((draft) => {
      if (!active) return;
      setView(draft);
      setApplicationName(draft.project?.applicationName || "HR应用");
      setPath(draft.applicationConfig.path || "");
      setForm(createForm(null, draft));
      setBindMiddleware(draft.project?.middlewareType ?? "OTHER");
      setBindDatabase(draft.project?.databaseType ?? "DM");
      setBindInterfaceEnabled(Boolean(draft.project?.interfaceEnabled));
      if (draft.bindingVerified) { setCurrentIndex(0); setVisited(new Set([0])); }
      else setCurrentIndex(-1);
    }).catch((reason) => { if (active) setError(errorMessage(reason, "初始化信息读取失败")); }).finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [initialView]);

  useEffect(() => {
    if (current?.key !== "TERMINAL" || host) return;
    let active = true;
    void api.hostSnapshot().then((snapshot) => { if (active) setHost({ hostname: snapshot.hostname }); }).catch(() => undefined);
    return () => { active = false; };
  }, [current?.key, host]);

  const updateView = (next: InitializationView) => {
    setView(withPendingEdits(next));
  };

  const bind = async () => {
    if (!path.trim()) { setError("请输入有效的 application.yml 路径"); return; }
    setLoading(true); setError(null);
    const generation = ++bindingGeneration.current;
    try {
      const result = await api.initializationBind({ path: path.trim(), applicationName: applicationName.trim() || "HR应用", middlewareType: bindMiddleware, databaseType: bindDatabase, interfaceEnabled: bindInterfaceEnabled, ...(candidateId ? { candidateId } : {}) }, csrfToken, settingsMode, windowId, unlockToken);
      if (generation !== bindingGeneration.current) return;
      moduleEdits.current.clear();
      updateView(result.view); setDetection(result.detection); setForm(createForm(result.detection, result.view)); setBindMiddleware(result.view.project?.middlewareType ?? bindMiddleware); setBindDatabase(result.view.project?.databaseType ?? bindDatabase);
      if (result.view.bindingVerified) { setCurrentIndex(0); setVisited(new Set([0])); }
    } catch (reason) { setError(errorMessage(reason, "应用绑定失败")); }
    finally { setLoading(false); }
  };

  const selectCandidate = async () => {
    if (!candidateId) { setError("请选择一个当前数据库配置"); return; }
    setLoading(true); setError(null);
    const generation = bindingGeneration.current;
    try {
      const next = await api.initializationSelect(candidateId, csrfToken, settingsMode, windowId, unlockToken);
      if (generation !== bindingGeneration.current) return;
      updateView({ ...next, bindingVerified: true }); setCurrentIndex(0); setVisited(new Set([0]));
    } catch (reason) { setError(errorMessage(reason, "数据库配置绑定失败")); }
    finally { setLoading(false); }
  };

  const markDirty = () => {
    if (!current) return;
    moduleEdits.current.set(current.key, ++editGeneration.current);
    setView((previous) => previous ? withPendingEdits(previous) : previous);
  };

  const updatePaths = (patch: Partial<InitializationPaths>) => { setForm((previous) => ({ ...previous, paths: { ...previous.paths, ...patch } })); markDirty(); };
  const updateInterface = (patch: Partial<InterfacePackageSettings>) => { setForm((previous) => ({ ...previous, interfacePackage: { ...previous.interfacePackage, ...patch } })); markDirty(); };
  const updateBackup = (patch: Partial<DatabaseBackupVerification>) => { setForm((previous) => ({ ...previous, backup: { ...previous.backup, ...patch } })); markDirty(); };

  const verify = async () => {
    if (!current || backupUnsupported) return;
    const key = current.key, generation = moduleEdits.current.get(key), binding = bindingGeneration.current;
    setLoading(true); setError(null);
    const paths = ["WORKSPACE", "LOGS", "MIDDLEWARE", "FRONTEND", "INJECTION", "FILES", "WAR"].includes(current.key) ? form.paths : undefined;
    const payload = {
      ...(paths ? { paths } : {}),
      ...(current.key === "MIDDLEWARE" ? { middlewareType: form.middlewareType } : {}),
      ...(current.key === "INTERFACE" ? { interfacePackage: form.interfacePackage } : {}),
      ...(current.key === "BACKUP" ? { backup: form.backup } : {}),
    };
    try {
      const nextView = await api.initializationVerify(key, payload, csrfToken, settingsMode, windowId, unlockToken);
      if (binding !== bindingGeneration.current) return;
      // A response only resolves the exact edit submitted for this module.
      if (moduleEdits.current.get(key) === generation) moduleEdits.current.delete(key);
      updateView(nextView);
    }
    catch (reason) { setError(errorMessage(reason, "模块验证请求失败")); }
    finally { setLoading(false); }
  };

  const skip = async () => {
    if (!current) return;
    if (current.status === "FAILED" && !moduleEdits.current.has(current.key) && !backupUnsupported) {
      setVisited((previous) => new Set(previous).add(currentIndex + 1));
      setCurrentIndex((index) => index + 1);
      setError(null);
      return;
    }
    const key = current.key, generation = moduleEdits.current.get(key), binding = bindingGeneration.current;
    setLoading(true); setError(null);
    try {
      const nextView = await api.initializationSkip(key, csrfToken, settingsMode, windowId, unlockToken);
      if (binding !== bindingGeneration.current) return;
      const unchanged = moduleEdits.current.get(key) === generation;
      if (unchanged) moduleEdits.current.delete(key);
      updateView(nextView);
      if (unchanged) {
        setVisited((previous) => new Set(previous).add(currentIndex + 1));
        setCurrentIndex((index) => index === currentIndex ? index + 1 : index);
      }
    }
    catch (reason) { setError(errorMessage(reason, "跳过模块失败")); }
    finally { setLoading(false); }
  };

  const goNext = () => {
    if (currentIndex < 0) return;
    const next = currentIndex + 1;
    setVisited((previous) => new Set(previous).add(next));
    setCurrentIndex(next);
  };

  const next = () => {
    if (!current) return;
    if (current.status === "FAILED") return;
    if (current.status === "UNVERIFIED") { setError("请先验证当前模块；可主动跳过可选模块"); return; }
    goNext();
  };

  const openModule = (index: number) => {
    if (loading && isSummary) return;
    if (settingsMode || visited.has(index)) { setCurrentIndex(index); setError(null); }
  };

  const changeBinding = () => {
    bindingGeneration.current += 1;
    moduleEdits.current.clear();
    setCurrentIndex(-1); setDetection(null); setCandidateId(""); setView(emptyView(false)); setError(null);
  };

  const complete = async () => {
    if (moduleEdits.current.size || !allResolved) { setError("仍有模块未验证，请完成验证或跳过"); return; }
    if (!securityReady) { setError("请填写有效的二级密码和安全问题答案"); return; }
    if (unavailable.length && !completion.acceptUnavailable) { setError("请确认失败或跳过的功能当前不可用"); return; }
    setLoading(true); setError(null);
    const body = settingsMode
      ? { acceptUnavailable: Boolean(unavailable.length) || Boolean(completion.acceptUnavailable) }
      : { ...completion, acceptUnavailable: Boolean(unavailable.length) && Boolean(completion.acceptUnavailable) };
    try {
      const nextView = await api.initializationComplete(body, csrfToken, settingsMode, windowId, unlockToken);
      updateView(nextView);
      if (settingsMode || nextView.state === "READY") onCompleted();
    } catch (reason) { setError(errorMessage(reason, "保存验证结果失败")); }
    finally { setLoading(false); }
  };

  const displayDatabase = detection?.databases.find((item) => item.id === candidateId) ?? detection?.databases[0];
  const Container = settingsMode ? "section" : "main";

  return <Container className={`setup-page initialization-page${settingsMode ? " initialization-page--embedded" : ""}`}>
    {!settingsMode && <aside className="setup-rail">
      <div className="product-sign product-sign-light"><span>HR</span><strong>{settingsMode ? "设置验证" : "工作台初始化"}</strong></div>
    </aside>}
    <section className="setup-content">
      <header className="setup-header"><div><span>{settingsMode ? "设置中心" : "首次配置"}</span><strong>{isBinding ? "绑定应用" : isSummary ? "验证摘要" : current?.label}</strong></div>{view?.bindingVerified && <button className="secondary-action header-change" type="button" onClick={changeBinding} disabled={loading}>更改绑定</button>}</header>
      <div className="setup-main initialization-main">
        {isBinding && <BindingPanel path={path} applicationName={applicationName} middleware={bindMiddleware} database={bindDatabase} interfaceEnabled={bindInterfaceEnabled} setPath={(value) => { bindingGeneration.current += 1; setPath(value); setDetection(null); setCandidateId(""); setView((previous) => previous ? { ...previous, bindingVerified: false } : previous); }} setApplicationName={setApplicationName} setMiddleware={setBindMiddleware} setDatabase={setBindDatabase} setInterfaceEnabled={setBindInterfaceEnabled} detection={detection} candidateId={candidateId} setCandidateId={setCandidateId} needsCandidate={needsCandidate} onBind={() => void bind()} onSelect={() => void selectCandidate()} loading={loading} />}
        {!isBinding && <>
          {detection && <DetectionSummary detection={detection} candidateId={candidateId} setCandidateId={setCandidateId} needsCandidate={false} onSelect={() => undefined} loading={loading} />}
          <ModuleBar modules={modules} currentIndex={currentIndex} visited={settingsMode ? new Set(modules.map((_, index) => index)) : visited} onOpen={openModule} />
          {isSummary ? <SummaryPanel modules={modules} unavailable={unavailable} settingsMode={settingsMode} completion={completion} setCompletion={setCompletion} acceptUnavailable={completion.acceptUnavailable ?? false} setAcceptUnavailable={(value) => setCompletion((previous) => ({ ...previous, acceptUnavailable: value }))} onRetry={(index) => { if (!loading) { setCurrentIndex(index); setError(null); } }} /> : current && <>
            <div className="setup-title module-title"><div><div className="eyebrow">模块 {currentIndex + 1} / {modules.length}</div><h1>{current.label}</h1><p>{current.message || "验证结果会保留在当前模块，成功后不会自动跳转。"}</p></div><StatusPill status={current.status} /></div>
            <section className="module-panel">
              {backupUnsupported ? <div className="field-note">当前数据库类型不支持达梦备份</div> : <ModuleForm module={current} form={form} detection={detection} config={view?.applicationConfig} displayDatabase={displayDatabase} host={host} onPaths={updatePaths} onInterface={updateInterface} onBackup={updateBackup} onMiddleware={(value) => { setForm((previous) => ({ ...previous, middlewareType: value })); markDirty(); }} />}
              {current.status === "FAILED" && <div className="module-result failed" role="alert"><AlertCircle size={17} /><div><strong>验证失败</strong><span>{current.detail || current.message || "后端未通过此项检查"}</span></div></div>}
              {current.status === "PASSED" && <div className="module-result passed" role="status"><Check size={17} /><div><strong>验证成功</strong><span>{current.detail || current.message || "当前模块可用"}</span></div></div>}
            </section>
          </>}
        </>}
        {error && <div className="form-error setup-error" role="alert">{error}</div>}
      </div>
      <footer className="setup-footer initialization-footer">
        {isBinding ? <span>application.yml 是唯一必填项</span> : <button className="secondary-action" type="button" onClick={() => setCurrentIndex((value) => Math.max(0, value - 1))} disabled={currentIndex <= 0 || loading}> <ChevronLeft size={16} />上一步</button>}
        {!isBinding && !isSummary && <div className="footer-actions">{current?.status === "FAILED" ? <><button className="secondary-action" type="button" onClick={() => void verify()} disabled={loading || backupUnsupported}>{loading ? <LoaderCircle className="spin" size={16} /> : <ShieldCheck size={16} />}重新验证</button><button className="primary-action" type="button" onClick={() => void skip()} disabled={loading}>跳过该模块，下一步</button></> : <><button className="secondary-action" type="button" onClick={() => void skip()} disabled={loading}>跳过该模块</button><button className="secondary-action" type="button" onClick={() => void verify()} disabled={loading || backupUnsupported}>{loading ? <LoaderCircle className="spin" size={16} /> : <ShieldCheck size={16} />}开始验证</button><button className="primary-action" type="button" onClick={next} disabled={loading}>下一步<ChevronRight size={16} /></button></>}</div>}
        {!isBinding && isSummary && <div className="footer-actions"><button className="secondary-action" type="button" onClick={() => setCurrentIndex(modules.length - 1)} disabled={loading}>返回最后模块</button><button className="primary-action" type="button" onClick={() => void complete()} disabled={loading || !allResolved}>{loading ? <LoaderCircle className="spin" size={16} /> : <Check size={16} />}{settingsMode ? "保存验证结果" : "完成初始化"}</button></div>}
      </footer>
    </section>
  </Container>;
}

function BindingPanel({ path, applicationName, middleware, database, interfaceEnabled, setPath, setApplicationName, setMiddleware, setDatabase, setInterfaceEnabled, detection, candidateId, setCandidateId, needsCandidate, onBind, onSelect, loading }: { path: string; applicationName: string; middleware: "TOMCAT" | "TONGWEB" | "BES" | "OTHER"; database: "DM" | "MYSQL"; interfaceEnabled: boolean; setPath: (value: string) => void; setApplicationName: (value: string) => void; setMiddleware: (value: "TOMCAT" | "TONGWEB" | "BES" | "OTHER") => void; setDatabase: (value: "DM" | "MYSQL") => void; setInterfaceEnabled: (value: boolean) => void; detection: ApplicationDetection | null; candidateId: string; setCandidateId: (value: string) => void; needsCandidate: boolean; onBind: () => void; onSelect: () => void; loading: boolean }) {
  return <div className="binding-layout"><div className="setup-title"><div><div className="eyebrow">第一步</div><h1>绑定应用</h1></div><LockKeyhole size={24} className="title-icon" /></div><section className="binding-panel"><label className="field full"><span>application.yml 路径 <b>必填</b></span><input aria-label="application.yml 路径" value={path} onChange={(event) => setPath(event.target.value)} placeholder="/app/hr/config/application.yml" /></label><label className="field"><span>应用名称 <em>可选</em></span><input value={applicationName} onChange={(event) => setApplicationName(event.target.value)} placeholder="HR应用" /></label><ChoiceField label="应用中间件" value={middleware} choices={[["TOMCAT", "Tomcat"], ["TONGWEB", "TongWeb"], ["BES", "BES"], ["OTHER", "其他"]]} onChange={setMiddleware} /><ChoiceField label="数据库类型" value={database} choices={[["DM", "达梦"], ["MYSQL", "MySQL"]]} onChange={setDatabase} /><label className="toggle-field binding-toggle"><input type="checkbox" checked={interfaceEnabled} onChange={(event) => setInterfaceEnabled(event.target.checked)} /><span>启用接口包升级</span></label><button className="primary-action bind-button" type="button" onClick={onBind} disabled={!path.trim() || loading}>{loading ? <LoaderCircle className="spin" size={16} /> : <Waypoints size={16} />}绑定应用</button></section>{detection && <DetectionSummary detection={detection} candidateId={candidateId} setCandidateId={setCandidateId} needsCandidate={needsCandidate} onSelect={onSelect} loading={loading} />}</div>;
}

function DetectionSummary({ detection, candidateId, setCandidateId, needsCandidate, onSelect, loading }: { detection: ApplicationDetection; candidateId: string; setCandidateId: (value: string) => void; needsCandidate: boolean; onSelect: () => void; loading: boolean }) {
  return <section className="binding-summary"><div className="summary-heading"><Database size={17} /><strong>检测摘要</strong></div><div className="summary-grid"><div><small>数据库配置</small><strong>{detection.databases.length} 个候选</strong></div><div><small>Redis</small><strong>{detection.redis ? `${detection.redis.host}:${detection.redis.port} / DB ${detection.redis.database}` : "未配置"}</strong></div><div><small>应用日志</small><strong>{detection.logDirectory || "未识别"}</strong></div></div>{needsCandidate && <div className="candidate-list"><div className="candidate-title">选择当前数据库</div>{detection.databases.map((candidate) => <label className="candidate-row" key={candidate.id}><input type="radio" name="database-candidate" checked={candidateId === candidate.id} onChange={() => setCandidateId(candidate.id)} /><span><strong>{candidate.type === "MYSQL" ? "MySQL" : candidate.type}</strong><small>{candidate.host}:{candidate.port} / {candidate.database}</small></span><em>{candidate.username}</em></label>)}<button className="primary-action" type="button" onClick={onSelect} disabled={!candidateId || loading}>绑定当前数据库</button></div>}</section>;
}

function ModuleBar({ modules, currentIndex, visited, onOpen }: { modules: InitializationModule[]; currentIndex: number; visited: Set<number>; onOpen: (index: number) => void }) {
  return <nav className="module-bar" aria-label="初始化模块">{modules.map((module, index) => <button type="button" key={module.key} className={`module-tab status-${module.status.toLowerCase()} ${index === currentIndex ? "is-current" : ""}`} disabled={!visited.has(index)} onClick={() => onOpen(index)}><span>{index + 1}</span><strong>{module.label}</strong><small>{statusLabel(module.status)}</small></button>)}</nav>;
}

function StatusPill({ status }: { status: InitializationModuleStatus }) {
  return <span className={`status-pill status-${status.toLowerCase()}`}><i />{statusLabel(status)}</span>;
}

function ModuleForm({ module, form, detection, config, displayDatabase, host, onPaths, onInterface, onBackup, onMiddleware }: { module: InitializationModule; form: FormState; detection: ApplicationDetection | null; config?: InitializationView["applicationConfig"]; displayDatabase?: ApplicationDetection["databases"][number]; host: { hostname?: string; currentUser?: string } | null; onPaths: (patch: Partial<InitializationPaths>) => void; onInterface: (patch: Partial<InterfacePackageSettings>) => void; onBackup: (patch: Partial<DatabaseBackupVerification>) => void; onMiddleware: (value: FormState["middlewareType"]) => void }) {
  const input = (label: string, value: string | number | null | undefined, onChange: (value: string) => void, extra = "") => <label className="field"><span>{label}</span><input type={label.includes("密码") ? "password" : "text"} className={extra} value={value ?? ""} onChange={(event) => onChange(event.target.value)} /></label>;
  if (module.key === "DATABASE") return <ReadOnlyModule icon={<Database size={18} />} title="当前数据库配置" rows={displayDatabase ? [["类型", displayDatabase.type], ["地址", `${displayDatabase.host}:${displayDatabase.port}`], ["数据库", displayDatabase.database], ["用户", displayDatabase.username]] : config?.databaseHost ? [["类型", config.databaseType || "未知"], ["地址", `${config.databaseHost}:${config.databasePort ?? ""}`], ["数据库", config.databaseName || ""], ["用户", config.databaseUsername || ""]] : [["状态", "绑定后由后端读取"]]} />;
  if (module.key === "REDIS") return <ReadOnlyModule icon={<Waypoints size={18} />} title="Redis 连接" rows={detection?.redis ? [["地址", `${detection.redis.host}:${detection.redis.port}`], ["逻辑库", String(detection.redis.database)], ["密码", detection.redis.passwordConfigured ? "已配置" : "未配置"]] : config?.redisHost ? [["地址", `${config.redisHost}:${config.redisPort ?? ""}`], ["逻辑库", String(config.redisDatabase ?? "")], ["密码", config.redisPasswordConfigured ? "已配置" : "未配置"]] : [["状态", "未配置"]]} />;
  if (module.key === "TERMINAL") return <ReadOnlyModule icon={<Server size={18} />} title="终端环境" rows={[["主机", host?.hostname || "当前主机"], ["当前用户", host?.currentUser || "工作台启动用户"], ["验证方式", "后端终端验证"]]} />;
if (module.key === "MIDDLEWARE") return <div className="form-grid"><ChoiceField label="中间件类型" value={form.middlewareType} choices={[["TOMCAT", "Tomcat"], ["TONGWEB", "TongWeb"], ["BES", "BES"], ["OTHER", "其他"]]} onChange={onMiddleware} />{form.middlewareType === "TOMCAT" && <>{input("Tomcat 安装目录", form.paths.tomcatHome, (value) => onPaths({ tomcatHome: value }))}<label className="field"><span>应用启动等待（秒）</span><input type="number" min={60} max={3600} value={form.paths.tomcatStartupTimeoutSeconds === undefined ? 900 : form.paths.tomcatStartupTimeoutSeconds ?? ""} onChange={(event) => onPaths({ tomcatStartupTimeoutSeconds: event.target.value === "" ? null : Number(event.target.value) })} /></label></>}</div>;
  if (module.key === "FRONTEND") return <div className="form-grid">{input("前端部署目录", form.paths.frontendDirectory, (value) => onPaths({ frontendDirectory: value }))}</div>;
  if (module.key === "WAR") return <ReadOnlyModule icon={<Folder size={18} />} title="WAR 升级前置条件" rows={[["中间件", form.middlewareType], ["Tomcat 目录", form.paths.tomcatHome || "先通过中间件模块验证"], ["状态", form.middlewareType === "TOMCAT" ? "等待中间件验证" : "当前类型不提供 Tomcat 升级"]]} />;
  if (module.key === "INTERFACE") return <div className="form-grid"><label className="toggle-field wide"><input type="checkbox" checked={form.interfacePackage.enabled} onChange={(event) => onInterface({ enabled: event.target.checked })} /><span>启用接口包</span></label>{form.interfacePackage.enabled && <>{input("接口 JAR 路径", form.interfacePackage.jarPath, (value) => onInterface({ jarPath: value, startCommand: form.interfacePackage.startCommand || `java -jar ${value}` }))}{input("接口 application.yml", form.interfacePackage.configPath, (value) => onInterface({ configPath: value }))}{input("启动命令", form.interfacePackage.startCommand, (value) => onInterface({ startCommand: value }), "wide")}{input("端口", form.interfacePackage.port ?? "", (value) => onInterface({ port: value ? Number(value) : null }))}{input("健康检查地址", form.interfacePackage.healthUrl, (value) => onInterface({ healthUrl: value }))}</>}</div>;
  if (module.key === "BACKUP") return <div className="form-grid">{input("数据库服务器", form.backup.host, (value) => onBackup({ host: value }))}{input("SSH 端口", form.backup.sshPort, (value) => onBackup({ sshPort: Number(value) || 22 }))}{input("SSH 用户名", form.backup.username, (value) => onBackup({ username: value }))}{input("SSH 密码", form.backup.password, (value) => onBackup({ password: value }))}{input("DM 安装目录", form.backup.installationDirectory, (value) => onBackup({ installationDirectory: value }), "wide")}{input("远程备份目录", form.backup.remoteDirectory, (value) => onBackup({ remoteDirectory: value }))}{input("本地备份目录", form.backup.localDirectory, (value) => onBackup({ localDirectory: value }))}<div className="field-note wide">dexp / dimp 路径留空时由服务器自动解析。</div></div>;
  if (module.key === "LOGS") return <div className="form-grid">{input("应用日志目录", form.paths.applicationLogDirectory, (value) => onPaths({ applicationLogDirectory: value }))}</div>;
  if (module.key === "FILES") return <div className="form-grid">{input("文件上传目录", form.paths.uploadDirectory, (value) => onPaths({ uploadDirectory: value }))}</div>;
  if (module.key === "INJECTION") return <div className="form-grid">{input("WAR 注入目录", form.paths.injectionDirectory, (value) => onPaths({ injectionDirectory: value }))}</div>;
  return <div className="form-grid">{input("文件上传目录", form.paths.uploadDirectory, (value) => onPaths({ uploadDirectory: value }))}{input("数据库备份目录", form.paths.backupDirectory, (value) => onPaths({ backupDirectory: value }))}{input("升级包目录", form.paths.packageDirectory, (value) => onPaths({ packageDirectory: value }))}{input("WAR 注入目录", form.paths.injectionDirectory, (value) => onPaths({ injectionDirectory: value }))}</div>;
}

function ChoiceField({ label, value, choices, onChange }: { label: string; value: string; choices: Array<[string, string]>; onChange: (value: any) => void }) {
  return <fieldset className="choice-field"><legend>{label}</legend><div className="choice-row">{choices.map(([key, text]) => <button type="button" key={key} aria-pressed={value === key} onClick={() => onChange(key)}>{text}</button>)}</div></fieldset>;
}

function ReadOnlyModule({ icon, title, rows }: { icon: ReactNode; title: string; rows: Array<[string, string]> }) {
  return <div className="readonly-module"><header>{icon}<strong>{title}</strong><span>只读</span></header><dl>{rows.map(([label, value]) => <div key={label}><dt>{label}</dt><dd>{value}</dd></div>)}</dl></div>;
}

function SummaryPanel({ modules, unavailable, settingsMode, completion, setCompletion, acceptUnavailable, setAcceptUnavailable, onRetry }: { modules: InitializationModule[]; unavailable: InitializationModule[]; settingsMode: boolean; completion: InitializationCompletion; setCompletion: (value: InitializationCompletion) => void; acceptUnavailable: boolean; setAcceptUnavailable: (value: boolean) => void; onRetry: (index: number) => void }) {
  return <div className="summary-panel"><div className="setup-title"><div><div className="eyebrow">最后一步</div><h1>验证摘要</h1><p>确认失败或跳过的功能暂不可用后完成。</p></div><CircleHelp size={24} className="title-icon" /></div><div className="summary-status-list">{modules.map((module, index) => <div className="summary-status-row" key={module.key}><StatusPill status={module.status} /><div><strong>{module.label}</strong><span>{module.message || statusLabel(module.status)}</span></div>{(module.status === "FAILED" || module.status === "SKIPPED") && <button className="text-action" type="button" onClick={() => onRetry(index)}>重试</button>}</div>)}</div>{!settingsMode && <div className="security-fields"><div className="security-fields-title"><LockKeyhole size={17} />安全设置</div><label className="field"><span>二级密码</span><input type="password" value={completion.secondaryPassword} onChange={(event) => setCompletion({ ...completion, secondaryPassword: event.target.value })} /></label><label className="field"><span>确认二级密码</span><input type="password" value={completion.secondaryPasswordConfirmation} onChange={(event) => setCompletion({ ...completion, secondaryPasswordConfirmation: event.target.value })} /></label><label className="field"><span>安全问题</span><input value={completion.securityQuestion} onChange={(event) => setCompletion({ ...completion, securityQuestion: event.target.value })} /></label><label className="field"><span>安全问题答案</span><input value={completion.securityAnswer} onChange={(event) => setCompletion({ ...completion, securityAnswer: event.target.value })} /></label></div>}{unavailable.length > 0 && <label className="confirm-unavailable"><input type="checkbox" checked={acceptUnavailable} onChange={(event) => setAcceptUnavailable(event.target.checked)} />我确认上述失败/跳过功能当前不可用，仍然完成保存</label>}</div>;
}
