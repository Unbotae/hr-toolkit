import { Check, Clipboard, Coffee, Copy, Cpu, HardDrive, RefreshCw, Server } from "lucide-react";
import { useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { api } from "../api/client";
import { ServerPageTabs } from "../components/ServerPageTabs";
import "./host-environment.css";

function formatBytes(value: number | null) {
  if (value === null || !Number.isFinite(value) || value < 0) return "-";
  const units = ["B", "KB", "MB", "GB", "TB"];
  let size = value;
  let unit = 0;
  while (size >= 1000 && unit < units.length - 1) {
    size /= 1000;
    unit += 1;
  }
  return `${Number(size.toFixed(unit >= 3 ? 1 : 0))} ${units[unit]}`;
}

function formatTime(value: string) {
  return new Date(value).toLocaleString("zh-CN", { hour12: false });
}

function valueOrDash(value: string | null | undefined) {
  return value?.trim() || "-";
}

async function copyText(value: string) {
  if (navigator.clipboard?.writeText) {
    await navigator.clipboard.writeText(value);
    return;
  }
  const field = document.createElement("textarea");
  field.value = value;
  field.setAttribute("readonly", "");
  field.style.position = "fixed";
  field.style.opacity = "0";
  document.body.appendChild(field);
  field.select();
  const copied = document.execCommand("copy");
  field.remove();
  if (!copied) throw new Error("复制失败");
}

function Fact({ label, value, copyValue }: { label: string; value: string; copyValue?: string }) {
  const [copied, setCopied] = useState(false);
  const [copyError, setCopyError] = useState(false);
  const copy = async () => {
    setCopyError(false);
    try {
      await copyText(copyValue ?? value);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1200);
    } catch { setCopyError(true); }
  };
  return (
    <div className="environment-fact">
      <dt>{label}</dt>
      <dd title={value}>{value}</dd>
      <button type="button" aria-label={`复制${label}`} title={copied ? "已复制" : "复制"} onClick={() => void copy()}>
        {copied ? <Check size={14} /> : <Copy size={14} />}
      </button>
      {copyError && <span className="environment-copy-error" role="alert">复制失败，请重试</span>}
    </div>
  );
}

function SectionError({ message }: { message: string }) {
  return <div className="environment-section-error" role="alert">{message}</div>;
}

export type HostEnvironmentView = import("../api/nodeHostEnvironment").HostDisplayEnvironment;
export type HostEnvironmentSource = { load: () => Promise<HostEnvironmentView>; refresh: () => Promise<HostEnvironmentView> };
export function HostEnvironmentPage({ csrfToken, source, showTabs = true, showJvmArguments = true, navigation }: { csrfToken: string; source?: HostEnvironmentSource; showTabs?: boolean; showJvmArguments?: boolean; navigation?: ReactNode }) {
  const [data, setData] = useState<HostEnvironmentView | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [copiedSummary, setCopiedSummary] = useState(false);
  const [copyError, setCopyError] = useState(false);
  const generation = useRef(0);

  useEffect(() => {
    const current = ++generation.current;
    setData(null); setError(null); setLoading(true);
    void (source ? source.load() : (import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance") ? Promise.reject(new Error("未配置节点采集源")) : api.hostEnvironment())
      .then((result) => { if (current === generation.current) setData(result); })
      .catch((reason) => { if (current === generation.current) setError(reason instanceof Error ? reason.message : "主机环境读取失败"); })
      .finally(() => { if (current === generation.current) setLoading(false); });
    return () => { ++generation.current; };
  }, [source]);

  const summary = useMemo(() => data ? [
    `主机名: ${valueOrDash(data.system.hostname)}`,
    `系统: ${valueOrDash(data.system.operatingSystem)} ${valueOrDash(data.system.operatingSystemVersion)}`,
    `内核: ${valueOrDash(data.system.kernelVersion)}`,
    `架构: ${valueOrDash(data.system.architecture)}`,
    `IP: ${data.system.ipAddresses.join(", ") || "-"}`,
    `运行用户: ${valueOrDash(data.system.currentUser)}`,
    `CPU: ${valueOrDash(data.hardware.cpuModel)} / ${data.hardware.cpuCores || "-"} 核`,
    `内存: ${formatBytes(data.hardware.memoryTotalBytes)}`,
    `Java: ${valueOrDash(data.javaRuntime.version)} / ${valueOrDash(data.javaRuntime.vendor)}`,
    `Java Home: ${valueOrDash(data.javaRuntime.home)}`,
    ...data.hardware.disks.map((disk) => `磁盘: ${disk.mountPoint} / ${disk.device} / 总容量 ${formatBytes(disk.totalBytes)} / 剩余 ${formatBytes(disk.usableBytes)}`),
  ].join("\n") : "", [data]);

  const refresh = async () => {
    const current = ++generation.current;
    setData(null);
    setError(null);
    setLoading(true);
    try {
      const result = await (source ? source.refresh() : (import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance") ? Promise.reject(new Error("未配置节点采集源")) : api.refreshHostEnvironment(csrfToken));
      if (current === generation.current) setData(result);
    } catch (reason) {
      if (current === generation.current) setError(reason instanceof Error ? reason.message : "重新识别失败");
    } finally {
      if (current === generation.current) setLoading(false);
    }
  };

  const copySummary = async () => {
    setCopyError(false);
    try {
      await copyText(summary);
      setCopiedSummary(true);
      window.setTimeout(() => setCopiedSummary(false), 1200);
    } catch { setCopyError(true); }
  };

  return (
    <div className="host-environment-page">
      <header className="page-heading"><div><h1>主机环境</h1></div></header>
      {navigation ?? (import.meta.env.MODE !== "regular" && import.meta.env.MODE !== "maintenance" && showTabs && <ServerPageTabs />)}
      <div className="environment-toolbar">
        {data && <span>上次采集时间 <time dateTime={data.collectedAt}>{formatTime(data.collectedAt)}</time></span>}
        {copyError && <span className="environment-copy-error" role="alert">复制失败，请重试</span>}
        <div>
          <button type="button" className="secondary-button" disabled={!data || loading} onClick={() => void copySummary()}><Clipboard size={15} />{copiedSummary ? "已复制" : "复制环境摘要"}</button>
          <button type="button" className="icon-button" aria-label="重新识别主机环境" title="重新识别主机环境" disabled={loading} onClick={() => void refresh()}><RefreshCw size={16} className={loading ? "is-spinning" : ""} /></button>
        </div>
      </div>

      {loading && !data ? <div className="environment-loading"><RefreshCw size={18} className="is-spinning" />正在识别主机环境</div>
        : error && !data ? <div className="environment-load-error" role="alert"><span>{error}</span><button type="button" onClick={() => void refresh()}>重试</button></div>
          : data && <div className="environment-layout">
            <div className="environment-facts-panel">
              <section aria-labelledby="environment-system-title">
                <header><Server size={18} /><h2 id="environment-system-title">系统环境</h2></header>
                {data.system.error ? <SectionError message={data.system.error} /> : <dl className="environment-facts-grid">
                  <Fact label="主机名" value={valueOrDash(data.system.hostname)} />
                  <Fact label="操作系统" value={valueOrDash(data.system.operatingSystem)} />
                  <Fact label="系统版本" value={valueOrDash(data.system.operatingSystemVersion)} />
                  <Fact label="内核版本" value={valueOrDash(data.system.kernelVersion)} />
                  <Fact label="系统架构" value={valueOrDash(data.system.architecture)} />
                  <Fact label="本机 IP" value={data.system.ipAddresses.join(" / ") || "-"} />
                  <Fact label="运行用户" value={valueOrDash(data.system.currentUser)} />
                </dl>}
              </section>

              <section>
                <header><Cpu size={18} /><h2>硬件资源</h2></header>
                {data.hardware.error ? <SectionError message={data.hardware.error} /> : <>
                  <dl className="environment-facts-grid environment-facts-grid--hardware">
                    <Fact label="处理器" value={valueOrDash(data.hardware.cpuModel)} />
                    <Fact label="逻辑核心" value={data.hardware.cpuCores ? `${data.hardware.cpuCores} 核` : "-"} />
                    <Fact label="物理内存" value={formatBytes(data.hardware.memoryTotalBytes)} />
                  </dl>
                </>}
              </section>

              <section>
                <header><HardDrive size={18} /><h2>存储空间</h2></header>
                {data.hardware.error ? <div className="environment-empty">存储信息未采集</div> : <div className="environment-disks">
                  {data.hardware.disks.length ? <table><thead><tr><th scope="col">挂载位置</th><th scope="col">设备</th><th scope="col">总容量</th><th scope="col">剩余空间</th></tr></thead><tbody>
                    {data.hardware.disks.map((disk) => <tr key={`${disk.device}@${disk.mountPoint}`}>
                      <th scope="row">{disk.mountPoint === "/" ? "系统根目录 /" : disk.mountPoint === "/data" ? "数据目录 /data" : `挂载目录 ${disk.mountPoint}`}</th>
                      <td>{disk.device}</td><td>{formatBytes(disk.totalBytes)}</td><td>{formatBytes(disk.usableBytes)}</td>
                    </tr>)}
                  </tbody></table> : <span className="environment-empty">未采集到磁盘信息</span>}
                </div>}
              </section>

              <section>
                <header><Coffee size={18} /><h2>Java 环境</h2></header>
                {data.javaRuntime.error ? <SectionError message={data.javaRuntime.error} /> : <dl className="environment-facts-grid">
                  <Fact label="Java 版本" value={valueOrDash(data.javaRuntime.version)} />
                  <Fact label="供应商" value={valueOrDash(data.javaRuntime.vendor)} />
                  <Fact label="Java Home" value={valueOrDash(data.javaRuntime.home)} />
                  <Fact label="JVM" value={valueOrDash(data.javaRuntime.virtualMachine)} />
                  {import.meta.env.MODE !== "regular" && import.meta.env.MODE !== "maintenance" && showJvmArguments && <Fact label="启动参数" value={valueOrDash(data.javaRuntime.inputArguments)} />}
                </dl>}
              </section>
            </div>

          </div>}
    </div>
  );
}
