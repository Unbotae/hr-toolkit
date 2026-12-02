import { useEffect, useRef, useState } from "react";
import { AlertCircle, Check, ChevronLeft, ChevronRight, CircleHelp, Database, LoaderCircle, LockKeyhole, PanelLeftOpen, ShieldCheck, Waypoints } from "lucide-react";
import { api, type ApplicationDetection, type DatabaseBackupVerification, type InitializationCompletion, type InitializationModule, type InitializationModuleKey, type InitializationModuleStatus, type InitializationPaths, type InitializationView, type InterfacePackageSettings } from "../api/client";
import "./onboarding.css";
import "./initialization.css";
import { InitializationNavigation } from "./InitializationNavigation";
import { InitializationHelp } from "./InitializationHelp";
import { initializationDescriptions, initializationLabels } from "./initializationContent";
import {browserScope} from "../features/center/scope";
import { InitializationModuleForm as ModuleForm, InitializationChoice as ChoiceField, InitializationInput, type InitializationFormState as FormState } from "./InitializationForms";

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

function suggestedRemoteDirectory(installationDirectory: string) {
  const directory = installationDirectory.trim().replace(/\/+$/, "");
  if (!directory.startsWith("/") || directory.includes("..") || !directory) return "/tmp/hr-toolkit-backups";
  const parent = directory.slice(0, directory.lastIndexOf("/"));
  return `${parent}/hr-toolkit/backups`;
}


function createForm(detection: ApplicationDetection | null, draft: InitializationView | null = null): FormState {
  const db = detection?.databases?.[0];
  const logDirectory = draft?.paths.applicationLogDirectory || detection?.logDirectory || draft?.applicationConfig.logDirectory || "";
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
      ...(browserScope().nodeId ? {sshHostFingerprint:savedBackup?.sshHostFingerprint || "",sshHostKeyType:savedBackup?.sshHostKeyType || ""} : {}),
      host: savedBackup?.host ?? db?.host ?? draft?.applicationConfig.databaseHost ?? "",
      sshPort: savedBackup?.sshPort ?? 22, username: savedBackup?.username ?? "dmdba", password: "",
      installationDirectory: savedBackup?.installationDirectory ?? "", dexpPath: savedBackup?.dexpPath ?? "",
      dimpPath: savedBackup?.dimpPath ?? "", remoteDirectory: savedBackup?.remoteDirectory ?? suggestedRemoteDirectory(savedBackup?.installationDirectory ?? ""),
      localDirectory: savedBackup?.localDirectory ?? savedPaths.backupDirectory ?? emptyPaths.backupDirectory,
    },
  };
}

export function InitializationPage({
  csrfToken,
  mode = "initialization",
  centerManaged = Boolean(browserScope().nodeId),
  onCompleted = () => undefined,
  initialView,
  windowId = "",
  unlockToken = "",
}: {
  csrfToken: string;
  mode?: InitializationPageMode;
  centerManaged?: boolean;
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
  const [showHelp, setShowHelp] = useState(true);
  const [helpTopic, setHelpTopic] = useState("BIND");
  const [menuOpen, setMenuOpen] = useState(false);
  const mainRef = useRef<HTMLDivElement>(null);
  const [host, setHost] = useState<{ hostname?: string; currentUser?: string } | null>(null);
  const bindingGeneration = useRef(0);
  const editGeneration = useRef(0);
  const moduleEdits = useRef(new Map<InitializationModuleKey, number>());
  const remoteDirectoryEdited = useRef(Boolean(initialView?.backup?.remoteDirectory));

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
  const sealed = centerManaged && (current?.key === "FILES" || current?.key === "TERMINAL");
  const backupUnsupported = current?.key === "BACKUP" && view?.project.databaseType !== "DM";
  const candidates = detection?.databases ?? [];
  const needsCandidate = Boolean(detection && candidates.length > 1 && !view?.bindingVerified);
  const unavailable = modules.filter((item) => item.status === "FAILED" || item.status === "SKIPPED");
  const allResolved = modules.every((item) => item.status !== "UNVERIFIED");
  const accessibleModules = new Set([...visited, ...modules.flatMap((module, index) => settingsMode || module.status !== "UNVERIFIED" ? [index] : [])]);
  const securityReady = settingsMode || centerManaged || (completion.secondaryPassword.length >= 8 && completion.secondaryPassword === completion.secondaryPasswordConfirmation && Boolean(completion.securityQuestion.trim()) && completion.securityAnswer.trim().length >= 2);

  useEffect(() => {
    setHelpTopic(isBinding ? "BIND" : isSummary ? "SUMMARY" : current?.key ?? "BIND");
    setMenuOpen(false);
    if (mainRef.current) mainRef.current.scrollTop = 0;
  }, [currentIndex, isBinding, isSummary, current?.key]);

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
      remoteDirectoryEdited.current = Boolean(draft.backup?.remoteDirectory);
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
      remoteDirectoryEdited.current = Boolean(result.view.backup?.remoteDirectory);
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
  const updateBackup = (patch: Partial<DatabaseBackupVerification>) => {
    if (patch.remoteDirectory !== undefined) remoteDirectoryEdited.current = true;
    setForm(previous => ({ ...previous, backup: { ...previous.backup, ...patch,
      ...(patch.installationDirectory !== undefined && !remoteDirectoryEdited.current
        ? { remoteDirectory: suggestedRemoteDirectory(patch.installationDirectory) } : {}),
    } }));
    markDirty();
  };

  const verify = async () => {
    if (!current || backupUnsupported || sealed) return;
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
      if (moduleEdits.current.get(key) === generation) {
        moduleEdits.current.delete(key);
        if (key === "BACKUP" && nextView.modules?.find(module => module.key === key)?.status === "PASSED") remoteDirectoryEdited.current = true;
      }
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
    if (accessibleModules.has(index)) {
      setVisited(previous => new Set(previous).add(index));
      setCurrentIndex(index); setError(null); setMenuOpen(false);
    }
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
    const body = settingsMode || centerManaged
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

  return <Container className={`setup-page initialization-page init-experience${settingsMode ? " initialization-page--embedded" : ""}${menuOpen ? " init-menu-open" : ""}`}>
    <InitializationNavigation modules={modules} currentIndex={currentIndex} isBinding={isBinding} bindingVerified={Boolean(view?.bindingVerified)}
      available={accessibleModules} allResolved={allResolved} busy={loading}
      onOpen={openModule} onBinding={changeBinding} onSummary={() => { setCurrentIndex(modules.length); setError(null); setMenuOpen(false); }} onClose={() => setMenuOpen(false)} />
    {menuOpen && <button type="button" className="init-menu-backdrop" aria-label="关闭模块导航" onClick={() => setMenuOpen(false)} />}
    <section className="setup-content">
      <header className="setup-header"><div className="init-breadcrumb"><button type="button" className="init-icon init-menu-trigger" aria-label="展开模块导航" onClick={() => setMenuOpen(true)}><PanelLeftOpen size={19} /></button><span>{settingsMode ? "设置中心" : "首次配置"}</span><ChevronRight size={14} /><strong>{isBinding ? "绑定应用" : isSummary ? "验证摘要" : current && initializationLabels[current.key]}</strong></div><div className="init-header-actions">{view?.bindingVerified && <button className="secondary-action header-change" type="button" onClick={changeBinding} disabled={loading}>更改绑定</button>}<button type="button" className="init-icon" title={showHelp ? "收起填写说明" : "展开填写说明"} aria-label={showHelp ? "收起填写说明" : "展开填写说明"} onClick={() => setShowHelp(!showHelp)}><CircleHelp size={19} /></button></div></header>
      <div ref={mainRef} className={`setup-main initialization-main ${showHelp ? "" : "init-help-hidden"}`}><div className="init-work-area"><div className="init-editor" onFocusCapture={(event) => {
        const topic = (event.target as HTMLElement).dataset.help;
        setHelpTopic(topic || (isBinding ? "BIND" : isSummary ? "SUMMARY" : current?.key ?? "BIND"));
      }}>
        {isBinding && <BindingPanel path={path} applicationName={applicationName} middleware={bindMiddleware} database={bindDatabase} interfaceEnabled={bindInterfaceEnabled} setPath={(value) => { bindingGeneration.current += 1; setPath(value); setDetection(null); setCandidateId(""); setView((previous) => previous ? { ...previous, bindingVerified: false } : previous); }} setApplicationName={setApplicationName} setMiddleware={setBindMiddleware} setDatabase={setBindDatabase} setInterfaceEnabled={setBindInterfaceEnabled} detection={detection} candidateId={candidateId} setCandidateId={setCandidateId} needsCandidate={needsCandidate} onBind={() => void bind()} onSelect={() => void selectCandidate()} loading={loading} />}
        {!isBinding && <>
          {isSummary ? <SummaryPanel modules={modules} unavailable={unavailable} settingsMode={settingsMode || centerManaged} completion={completion} setCompletion={setCompletion} acceptUnavailable={completion.acceptUnavailable ?? false} setAcceptUnavailable={(value) => setCompletion((previous) => ({ ...previous, acceptUnavailable: value }))} onRetry={(index) => { if (!loading) { setCurrentIndex(index); setError(null); } }} /> : current && <>
            <div className="setup-title module-title"><div><h1>{initializationLabels[current.key]}</h1><p>{initializationDescriptions[current.key]}</p></div><StatusPill status={current.status} /></div>
            <section className="module-panel">
              {sealed ? <div className="field-note">此通用功能已封存，请跳过该模块。</div> : backupUnsupported ? <div className="field-note">当前数据库类型不支持达梦备份</div> : <ModuleForm fingerprintRead={browserScope().nodeId?()=>api.backupFingerprint(settingsMode?"settings":"init",{host:form.backup.host,sshPort:form.backup.sshPort,sshHostKeyType:form.backup.sshHostKeyType},csrfToken,windowId,unlockToken):undefined} module={current} form={form} detection={detection} config={view?.applicationConfig} displayDatabase={displayDatabase} host={host} onPaths={updatePaths} onInterface={updateInterface} onBackup={updateBackup} onMiddleware={(value) => { setForm((previous) => ({ ...previous, middlewareType: value })); markDirty(); }} />}
              {current.status === "FAILED" && <div className="module-result failed" role="alert"><AlertCircle size={17} /><div><strong>验证失败</strong><span>{current.message || current.detail || "后端未通过此项检查"}</span>{current.detail && current.message && current.detail !== current.message && <details className="initialization-technical"><summary>技术详情</summary><pre>{current.detail}</pre></details>}</div></div>}
              {current.status === "PASSED" && <div className="module-result passed" role="status"><Check size={17} /><div><strong>验证成功</strong><span>{current.detail || current.message || "当前模块可用"}</span></div></div>}
            </section>
          </>}
        </>}
        {error && <div className="form-error setup-error" role="alert">{error}</div>}
      </div>{showHelp && <InitializationHelp topic={helpTopic} applicationName={view?.project.applicationName || applicationName} configPath={view?.bindingVerified ? view.applicationConfig.path || "" : ""} />}</div></div>
      <footer className="setup-footer initialization-footer">
        {isBinding ? <span>{loading ? "正在读取配置" : "绑定后逐项验证可用功能"}</span> : <button className="secondary-action" type="button" onClick={() => setCurrentIndex((value) => Math.max(0, value - 1))} disabled={currentIndex <= 0 || loading}> <ChevronLeft size={16} />上一步</button>}
        {!isBinding && !isSummary && <div className="footer-actions">{current?.status === "FAILED" ? <><button className="secondary-action" type="button" onClick={() => void verify()} disabled={loading || backupUnsupported || sealed}>{loading ? <LoaderCircle className="spin" size={16} /> : <ShieldCheck size={16} />}重新验证</button><button className="primary-action" type="button" onClick={() => void skip()} disabled={loading}>跳过该模块，下一步</button></> : <><button className="secondary-action" type="button" onClick={() => void skip()} disabled={loading}>跳过该模块</button><button className="secondary-action" type="button" onClick={() => void verify()} disabled={loading || backupUnsupported || sealed}>{loading ? <LoaderCircle className="spin" size={16} /> : <ShieldCheck size={16} />}开始验证</button><button className="primary-action" type="button" onClick={next} disabled={loading}>下一步<ChevronRight size={16} /></button></>}</div>}
        {!isBinding && isSummary && <div className="footer-actions"><button className="secondary-action" type="button" onClick={() => setCurrentIndex(modules.length - 1)} disabled={loading}>返回最后模块</button><button className="primary-action" type="button" onClick={() => void complete()} disabled={loading || !allResolved}>{loading ? <LoaderCircle className="spin" size={16} /> : <Check size={16} />}{settingsMode ? "保存验证结果" : "完成初始化"}</button></div>}
      </footer>
    </section>
  </Container>;
}

function BindingPanel({ path, applicationName, middleware, database, interfaceEnabled, setPath, setApplicationName, setMiddleware, setDatabase, setInterfaceEnabled, detection, candidateId, setCandidateId, needsCandidate, onBind, onSelect, loading }: { path: string; applicationName: string; middleware: "TOMCAT" | "TONGWEB" | "BES" | "OTHER"; database: "DM" | "MYSQL"; interfaceEnabled: boolean; setPath: (value: string) => void; setApplicationName: (value: string) => void; setMiddleware: (value: "TOMCAT" | "TONGWEB" | "BES" | "OTHER") => void; setDatabase: (value: "DM" | "MYSQL") => void; setInterfaceEnabled: (value: boolean) => void; detection: ApplicationDetection | null; candidateId: string; setCandidateId: (value: string) => void; needsCandidate: boolean; onBind: () => void; onSelect: () => void; loading: boolean }) {
  return <div className="binding-layout"><div className="setup-title"><div><h1>绑定应用</h1><p>指定本项目正在使用的配置文件。</p></div></div>
    <section className="binding-panel">
      <InitializationInput label="系统配置文件application.yml路径" value={path} onChange={setPath} wide placeholder="例：/app/tomcat/config/application.yml" hint="必填，填写服务器上的完整文件路径。" />
      <InitializationInput label="应用名称" value={applicationName} onChange={setApplicationName} placeholder="HR应用" hint="可选，用于区分当前绑定的系统。" wide />
      <ChoiceField label="应用中间件" value={middleware} choices={[["TOMCAT", "Tomcat"], ["TONGWEB", "TongWeb"], ["BES", "BES"], ["OTHER", "其他"]]} onChange={setMiddleware} />
      <ChoiceField label="数据库类型" value={database} choices={[["DM", "达梦"], ["MYSQL", "MySQL"]]} onChange={setDatabase} />
      <label className="toggle-field binding-toggle"><input type="checkbox" checked={interfaceEnabled} onChange={event => setInterfaceEnabled(event.target.checked)} /><span>启用接口包升级</span></label>
      <button className="primary-action bind-button" type="button" onClick={onBind} disabled={!path.trim() || loading}>{loading ? <LoaderCircle className="spin" size={16} /> : <Waypoints size={16} />}绑定应用</button>
    </section>{detection && <DetectionSummary detection={detection} candidateId={candidateId} setCandidateId={setCandidateId} needsCandidate={needsCandidate} onSelect={onSelect} loading={loading} />}</div>;
}

function DetectionSummary({ detection, candidateId, setCandidateId, needsCandidate, onSelect, loading }: { detection: ApplicationDetection; candidateId: string; setCandidateId: (value: string) => void; needsCandidate: boolean; onSelect: () => void; loading: boolean }) {
  return <section className="binding-summary"><div className="summary-heading"><Database size={17} /><strong>检测摘要</strong></div><div className="summary-grid"><div><small>数据库配置</small><strong>{detection.databases.length} 个候选</strong></div><div><small>Redis</small><strong>{detection.redis ? `${detection.redis.host}:${detection.redis.port} / DB ${detection.redis.database}` : "未配置"}</strong></div><div><small>应用日志</small><strong>{detection.logDirectory || "未识别"}</strong></div></div>{needsCandidate && <div className="candidate-list"><div className="candidate-title">选择当前数据库</div>{detection.databases.map((candidate) => <label className="candidate-row" key={candidate.id}><input type="radio" name="database-candidate" checked={candidateId === candidate.id} onChange={() => setCandidateId(candidate.id)} /><span><strong>{candidate.type === "MYSQL" ? "MySQL" : candidate.type}</strong><small>{candidate.host}:{candidate.port} / {candidate.database}</small></span><em>{candidate.username}</em></label>)}<button className="primary-action" type="button" onClick={onSelect} disabled={!candidateId || loading}>绑定当前数据库</button></div>}</section>;
}


function StatusPill({ status }: { status: InitializationModuleStatus }) {
  return <span className={`status-pill status-${status.toLowerCase()}`}><i />{statusLabel(status)}</span>;
}


function SummaryPanel({ modules, unavailable, settingsMode, completion, setCompletion, acceptUnavailable, setAcceptUnavailable, onRetry }: { modules: InitializationModule[]; unavailable: InitializationModule[]; settingsMode: boolean; completion: InitializationCompletion; setCompletion: (value: InitializationCompletion) => void; acceptUnavailable: boolean; setAcceptUnavailable: (value: boolean) => void; onRetry: (index: number) => void }) {
  return <div className="summary-panel">
    <div className="setup-title"><div><h1>验证摘要</h1><p>{settingsMode ? "核对当前配置的可用功能。" : "核对模块验证结果，并设置高级功能的解锁密码。"}</p></div></div>
    <div className="init-summary-counts"><span>{modules.filter(module => module.status === "PASSED").length}项通过</span><span>{modules.filter(module => module.status === "SKIPPED").length}项跳过</span>{modules.some(module => module.status === "FAILED") && <span className="init-state-failed">{modules.filter(module => module.status === "FAILED").length}项未通过</span>}</div>
    <div className="summary-status-list">{modules.map((module, index) => <div className="summary-status-row" key={module.key}><StatusPill status={module.status} /><div><strong>{initializationLabels[module.key]}</strong><span title={module.message || module.detail || undefined}>{module.message || module.detail || statusLabel(module.status)}</span></div><button className="text-action" type="button" onClick={() => onRetry(index)}>{module.status === "FAILED" || module.status === "SKIPPED" ? "重试" : "查看"}</button></div>)}</div>
    {!settingsMode && <div className="security-fields"><div className="security-fields-title"><LockKeyhole size={17} />安全设置</div>
      <p className="init-security-note">二级密码用于解锁高级功能；安全问题用于重置登录密码和二级密码。</p>
      <InitializationInput label="二级密码" value={completion.secondaryPassword} password onChange={value => setCompletion({ ...completion, secondaryPassword: value })} hint="至少8位。"/>
      <InitializationInput label="确认二级密码" value={completion.secondaryPasswordConfirmation} password onChange={value => setCompletion({ ...completion, secondaryPasswordConfirmation: value })}/>
      <InitializationInput label="安全问题" value={completion.securityQuestion} onChange={value => setCompletion({ ...completion, securityQuestion: value })} hint="填写一个自己能记住答案的问题。"/>
      <InitializationInput label="安全问题答案" value={completion.securityAnswer} password onChange={value => setCompletion({ ...completion, securityAnswer: value })} hint="至少2个字符，支持中文。"/>
    </div>}
    {unavailable.length > 0 && <label className="confirm-unavailable"><input type="checkbox" checked={acceptUnavailable} onChange={event => setAcceptUnavailable(event.target.checked)} />我确认未通过或跳过的模块暂不启用，仍然完成保存</label>}
  </div>;
}
