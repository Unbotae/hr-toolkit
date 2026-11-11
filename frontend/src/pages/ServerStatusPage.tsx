import { Clock3, Cpu, DatabaseZap, HardDrive, MemoryStick, RefreshCw } from "lucide-react";
import { useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { api, type ResourceMetrics } from "../api/client";
import { TrendChart } from "../components/TrendChart";
import { ServerPageTabs } from "../components/ServerPageTabs";
import "./server-status.css";

const ranges: Array<{ value: ResourceMetrics["range"]; label: string }> = [
  { value: "60s", label: "过去 60 秒" },
  { value: "1h", label: "过去 1 小时" },
  { value: "24h", label: "过去 24 小时" },
];

function formatBytes(value: number | null, digits = 1) {
  if (value === null) return "-";
  const units = ["B", "KB", "MB", "GB", "TB"];
  let size = value;
  let unit = 0;
  while (size >= 1000 && unit < units.length - 1) {
    size /= 1000;
    unit += 1;
  }
  return `${Number(size.toFixed(digits))} ${units[unit]}`;
}

function formatSampleTime(timestamp: number | null) {
  if (timestamp === null) return "尚未采集";
  return new Date(timestamp).toLocaleString("zh-CN", { hour12: false });
}

function diskStatus(usedPercent: number) {
  if (usedPercent >= 90) return { className: "status-chip status-chip--warning", label: "警告" };
  if (usedPercent >= 80) return { className: "status-chip status-chip--reminder", label: "需关注" };
  return { className: "status-chip", label: "正常" };
}

function mountLabel(mountPoint: string) {
  if (mountPoint === "/") return "系统根目录 /";
  if (mountPoint === "/data") return "数据目录 /data";
  return `挂载目录 ${mountPoint}`;
}

export type ResourceMetricsSource = {
  load: (range: ResourceMetrics["range"]) => Promise<ResourceMetrics>;
  refresh?: (range: ResourceMetrics["range"]) => Promise<ResourceMetrics>;
};

export function ServerStatusPage({ csrfToken, source, showTabs = true, navigation,
  diskContextLabel = "应用所在磁盘", logScopeLabel = "应用日志", pollIntervalMs = 0 }: {
  csrfToken: string; source?: ResourceMetricsSource; showTabs?: boolean; navigation?: ReactNode;
  diskContextLabel?: string; logScopeLabel?: string; pollIntervalMs?: number;
}) {
  const [range, setRange] = useState<ResourceMetrics["range"]>("60s");
  const [data, setData] = useState<ResourceMetrics | null>(null);
  const [selectedDiskId, setSelectedDiskId] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const activeRefresh = useRef<(() => Promise<void>) | null>(null);

  useEffect(() => {
    // Each source/range owns its in-flight guard. A new target can load immediately
    // while completion of any retired target is ignored, including after unmount.
    let active = true;
    let busy = false;
    const load = async (manual = false) => {
      if (!active || busy) return;
      busy = true;
      setError(null);
      if (manual) setRefreshing(true);
      try {
        let result: ResourceMetrics;
        if (source) {
          result = await (manual && source.refresh ? source.refresh(range) : source.load(range));
        } else if ((import.meta.env.MODE === "regular" || import.meta.env.MODE === "maintenance")) {
          throw new Error("未配置节点采集源");
        } else {
          if (manual) {
            await api.refreshResourceMetrics(csrfToken);
            if (!active) return;
          }
          result = await api.resourceMetrics(range);
        }
        if (!active) return;
        setData(result);
        setSelectedDiskId(current => result.disks.some(disk => disk.id === current) ? current : null);
      } catch (reason) {
        if (active) setError(reason instanceof Error ? reason.message : manual ? "资源刷新失败" : "资源数据读取失败");
      } finally {
        busy = false;
        if (active) { setLoading(false); setRefreshing(false); }
      }
    };
    const refresh = () => load(true);
    activeRefresh.current = refresh;
    setData(null);
    setSelectedDiskId(null);
    setRefreshing(false);
    setLoading(true);
    void load();
    const timer = pollIntervalMs > 0 ? window.setInterval(() => void load(), pollIntervalMs) : null;
    return () => {
      active = false;
      if (timer !== null) window.clearInterval(timer);
      if (activeRefresh.current === refresh) activeRefresh.current = null;
    };
  }, [range, source, csrfToken, pollIntervalMs]);

  const selectedDisk = data?.disks.find((disk) => disk.id === selectedDiskId)
    ?? data?.disks.find((disk) => disk.id === data.selectedDiskId) ?? data?.disks[0] ?? null;
  const selectedDiskStatus = selectedDisk ? diskStatus(selectedDisk.usedPercent) : null;
  const isPreferredDisk = selectedDisk != null && selectedDisk.id === data?.selectedDiskId;
  const logChart = useMemo(() => {
    const points = [...(data?.logSeries ?? [])].sort((left, right) => left.timestamp - right.timestamp);
    if (points.length < 2) return null;
    const maxBytes = Math.max(...points.map((point) => point.value), 1);
    const units = ["B", "KB", "MB", "GB", "TB"];
    const unitIndex = Math.min(units.length - 1, Math.floor(Math.log(maxBytes) / Math.log(1000)));
    const divisor = 1000 ** unitIndex;
    const max = maxBytes / divisor;
    return {
      points: points.map((point) => ({ timestamp: point.timestamp, value: Number((point.value / divisor).toFixed(2)) })),
      startAt: points[0].timestamp,
      endAt: Math.max(points[points.length - 1].timestamp, points[0].timestamp + 86_400_000),
      maxValue: Math.ceil(max * 1.15),
      unit: ` ${units[unitIndex]}`,
    };
  }, [data]);

  return (
    <div className="resource-page">
      <header className="page-heading">
        <div><h1>资源使用</h1>{data && <span className="sample-time"><Clock3 size={14} />最近采集 {formatSampleTime(data.current.timestamp)}</span>}</div>
        <button className="icon-button refresh-button" type="button" aria-label="刷新资源数据" title="刷新" disabled={loading || refreshing} onClick={() => void activeRefresh.current?.()}>
          <RefreshCw size={18} className={refreshing ? "is-spinning" : ""} />
        </button>
      </header>

      {navigation}
      {import.meta.env.MODE !== "regular" && import.meta.env.MODE !== "maintenance" && showTabs && <ServerPageTabs />}

      <div className="resource-toolbar">
        {error && <span className="resource-error" role="alert">{error}</span>}
        {data?.historyError && <span className="resource-error" role="alert">{data.historyError}</span>}
        <div className="segmented-control" aria-label="数据范围">
          {ranges.map((item) => <button key={item.value} type="button" aria-label={item.label} aria-pressed={range === item.value} onClick={() => setRange(item.value)}>{item.label.replace("过去 ", "")}</button>)}
        </div>
      </div>

      {loading && !data ? <div className="resource-loading">正在读取资源数据</div> : data && <div className="resource-layout">
        <div className="trend-column">
          <section className="metric-panel" aria-label="CPU 使用率">
            <header><div className="metric-title"><Cpu size={18} /><h2>CPU 使用率</h2><span>{data.cpuCores} 核</span></div><strong>{data.current.cpuPercent === null ? "-" : `${data.current.cpuPercent}%`}</strong></header>
            {data.current.cpuError && data.cpuSeries.length === 0
              ? <div className="metric-empty metric-empty--error">{data.current.cpuError}</div>
              : data.cpuSeries.length === 0 ? <div className="metric-empty">尚无 CPU 趋势</div>
                : <TrendChart points={data.cpuSeries} startAt={data.startAt} endAt={data.endAt} gapThresholdMillis={data.gapThresholdMillis} range={data.range} color="var(--chart-cpu, var(--color-primary))" />}
          </section>
          <section className="metric-panel" aria-label="内存使用率">
            <header><div className="metric-title"><MemoryStick size={18} /><h2>内存使用率</h2><span>{formatBytes(data.current.memoryUsedBytes)} / {formatBytes(data.current.memoryTotalBytes, 0)}</span></div><strong>{data.current.memoryPercent === null ? "-" : `${data.current.memoryPercent}%`}</strong></header>
            {data.current.memoryError && data.memorySeries.length === 0
              ? <div className="metric-empty metric-empty--error">{data.current.memoryError}</div>
              : data.memorySeries.length === 0 ? <div className="metric-empty">尚无内存趋势</div>
                : <TrendChart points={data.memorySeries} startAt={data.startAt} endAt={data.endAt} gapThresholdMillis={data.gapThresholdMillis} range={data.range} color="var(--chart-memory, var(--color-cyan))" />}
          </section>
        </div>

        <section className="storage-panel" aria-labelledby="resource-disk-title">
          <header><div className="metric-title"><HardDrive size={18} /><h2 id="resource-disk-title">{isPreferredDisk ? diskContextLabel : "磁盘空间"}</h2></div>{selectedDiskStatus && <span className={selectedDiskStatus.className}><span />{selectedDiskStatus.label}</span>}</header>
          {selectedDisk ? <>
            <div className="disk-selector"><label htmlFor="resource-disk">查看磁盘</label>
              <select id="resource-disk" value={selectedDisk.id} onChange={(event) => setSelectedDiskId(event.target.value)}>
                {data.disks.map((disk) => <option key={disk.id} value={disk.id}>{mountLabel(disk.mountPoint)}{disk.id === data.selectedDiskId ? ` · ${diskContextLabel}` : ""} · {disk.device}</option>)}
              </select>
            </div>
            <div className="storage-summary">
              <div className="storage-remaining"><span>剩余空间</span><strong>{formatBytes(selectedDisk.usableBytes)}</strong></div>
              <div className="disk-capacity-label"><span>已用 {selectedDisk.usedPercent}%</span><span>总容量 {formatBytes(selectedDisk.totalBytes)}</span></div>
              <div className={`disk-capacity${selectedDisk.usedPercent >= 90 ? " disk-capacity--warning" : selectedDisk.usedPercent >= 80 ? " disk-capacity--reminder" : ""}`} role="progressbar" aria-label="磁盘已用容量" aria-valuemin={0} aria-valuemax={100} aria-valuenow={selectedDisk.usedPercent} aria-valuetext={`已用 ${selectedDisk.usedPercent}%，剩余 ${formatBytes(selectedDisk.usableBytes)}`}>
                <span style={{ width: `${Math.min(100, Math.max(0, selectedDisk.usedPercent))}%` }} />
              </div>
              <dl className="disk-facts">
                <div><dt>已用</dt><dd>{formatBytes(selectedDisk.usedBytes)}</dd></div>
                <div><dt>总容量</dt><dd>{formatBytes(selectedDisk.totalBytes)}</dd></div>
              </dl>
            </div>
            <dl className="disk-metadata"><div><dt>位置</dt><dd>{mountLabel(selectedDisk.mountPoint)}</dd></div><div><dt>设备</dt><dd>{selectedDisk.device}</dd></div></dl>
          </> : <div className="metric-empty metric-empty--disk">{data.diskError ?? "未发现可用磁盘"}</div>}
        </section>
        <section className={`log-growth${logChart ? " log-growth--history" : ""}`} aria-label={`${logScopeLabel}占用`}>
          <header className="log-growth__heading"><h2><DatabaseZap size={16} />{logScopeLabel}占用</h2><strong aria-label={`当前占用 ${formatBytes(data.logUsage.bytes)}`} title="当前占用">{formatBytes(data.logUsage.bytes)}</strong></header>
          {data.logUsage.error ? <div className="metric-empty metric-empty--error" role="alert">{data.logUsage.error}</div> : logChart
            ? <TrendChart points={logChart.points} startAt={logChart.startAt} endAt={logChart.endAt} gapThresholdMillis={129_600_000} range="days" maxValue={logChart.maxValue} color="var(--chart-log-size, var(--color-success))" unit={logChart.unit} />
            : <div className="log-no-history">暂无历史数据</div>}
        </section>
      </div>}
    </div>
  );
}
