import { Check, Clipboard, Coffee, Copy, Cpu, HardDrive, RefreshCw, Server, TerminalSquare } from "lucide-react";
import { useEffect, useMemo, useRef, useState } from "react";
import { api, type HostEnvironment } from "../api/client";
import { ServerPageTabs } from "../components/ServerPageTabs";
import "./host-environment.css";

function formatBytes(value: number) {
  if (!value) return "-";
  const units = ["B", "KB", "MB", "GB", "TB"];
  let size = value;
  let unit = 0;
  while (size >= 1024 && unit < units.length - 1) {
    size /= 1024;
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
  const copy = async () => {
    await copyText(copyValue ?? value);
    setCopied(true);
    window.setTimeout(() => setCopied(false), 1200);
  };
  return (
    <div className="environment-fact">
      <dt>{label}</dt>
      <dd title={value}>{value}</dd>
      <button type="button" aria-label={`复制${label}`} title={copied ? "已复制" : "复制"} onClick={() => void copy()}>
        {copied ? <Check size={14} /> : <Copy size={14} />}
      </button>
    </div>
  );
}

function SectionError({ message }: { message: string }) {
  return <div className="environment-section-error" role="alert">{message}</div>;
}

export function HostEnvironmentPage({ csrfToken }: { csrfToken: string }) {
  const [data, setData] = useState<HostEnvironment | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [copiedSummary, setCopiedSummary] = useState(false);
  const active = useRef(true);

  useEffect(() => {
    active.current = true;
    void api.hostEnvironment()
      .then((result) => { if (active.current) setData(result); })
      .catch((reason) => { if (active.current) setError(reason instanceof Error ? reason.message : "主机环境读取失败"); })
      .finally(() => { if (active.current) setLoading(false); });
    return () => { active.current = false; };
  }, []);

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
  ].join("\n") : "", [data]);

  const refresh = async () => {
    setData(null);
    setError(null);
    setLoading(true);
    try {
      const result = await api.refreshHostEnvironment(csrfToken);
      if (active.current) setData(result);
    } catch (reason) {
      if (active.current) setError(reason instanceof Error ? reason.message : "重新识别失败");
    } finally {
      if (active.current) setLoading(false);
    }
  };

  const copySummary = async () => {
    await copyText(summary);
    setCopiedSummary(true);
    window.setTimeout(() => setCopiedSummary(false), 1200);
  };

  return (
    <div className="host-environment-page">
      <header className="page-heading"><div><h1>主机环境</h1></div></header>
      <ServerPageTabs />

      {loading && !data ? <div className="environment-loading"><RefreshCw size={18} className="is-spinning" />正在识别主机环境</div>
        : error && !data ? <div className="environment-load-error" role="alert"><span>{error}</span><button type="button" onClick={() => void refresh()}>重试</button></div>
          : data && <div className="environment-layout">
            <div className="environment-facts-panel">
              <section>
                <header><Server size={18} /><h2>系统环境</h2></header>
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
                  <div className="environment-disks">
                    {data.hardware.disks.map((disk) => <div key={`${disk.device}@${disk.mountPoint}`}>
                      <span><HardDrive size={15} />{disk.device}<small>{disk.mountPoint}</small></span>
                      <b>{formatBytes(disk.totalBytes)}</b><em>可用 {formatBytes(disk.usableBytes)}</em>
                    </div>)}
                    {data.hardware.disks.length === 0 && <span className="environment-empty">未发现真实磁盘</span>}
                  </div>
                </>}
              </section>

              <section>
                <header><Coffee size={18} /><h2>Java 环境</h2></header>
                {data.javaRuntime.error ? <SectionError message={data.javaRuntime.error} /> : <dl className="environment-facts-grid">
                  <Fact label="Java 版本" value={valueOrDash(data.javaRuntime.version)} />
                  <Fact label="供应商" value={valueOrDash(data.javaRuntime.vendor)} />
                  <Fact label="Java Home" value={valueOrDash(data.javaRuntime.home)} />
                  <Fact label="JVM" value={valueOrDash(data.javaRuntime.virtualMachine)} />
                  <Fact label="启动参数" value={valueOrDash(data.javaRuntime.inputArguments)} />
                </dl>}
              </section>
            </div>

            <aside className="environment-command-panel">
              <header><TerminalSquare size={18} /><h2>采集命令</h2></header>
              <div className="environment-command-list">
                {data.commands.map((item) => <div key={item.command}><span>{item.comment}</span><code>{item.command}</code></div>)}
              </div>
              <footer>
                <span>上次采集时间 <b>{formatTime(data.collectedAt)}</b></span>
                <div>
                  <button type="button" className="secondary-button" onClick={() => void copySummary()}><Clipboard size={15} />{copiedSummary ? "已复制" : "复制环境摘要"}</button>
                  <button type="button" className="primary-button" aria-label="重新识别主机环境" onClick={() => void refresh()}><RefreshCw size={15} />重新识别</button>
                </div>
              </footer>
            </aside>
          </div>}
    </div>
  );
}
