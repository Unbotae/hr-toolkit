import { Check, Cpu, DatabaseZap, HardDrive, MemoryStick, RefreshCw } from "lucide-react";
import { useEffect, useMemo, useRef, useState } from "react";
import { api, type ResourceMetrics } from "../api/client";
import { DiskGauge } from "../components/DiskGauge";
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

export function ServerStatusPage({ csrfToken }: { csrfToken: string }) {
  const [range, setRange] = useState<ResourceMetrics["range"]>("60s");
  const [data, setData] = useState<ResourceMetrics | null>(null);
  const [selectedDiskId, setSelectedDiskId] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const requestSequence = useRef(0);

  const load = async (requestedRange: ResourceMetrics["range"]) => {
    const sequence = ++requestSequence.current;
    setError(null);
    try {
      const result = await api.resourceMetrics(requestedRange);
      if (sequence !== requestSequence.current) return;
      setData(result);
      setSelectedDiskId((current) => result.disks.some((disk) => disk.id === current)
        ? current : result.selectedDiskId ?? result.disks[0]?.id ?? null);
    } catch (reason) {
      if (sequence === requestSequence.current) setError(reason instanceof Error ? reason.message : "资源数据读取失败");
    } finally {
      if (sequence === requestSequence.current) setLoading(false);
    }
  };

  useEffect(() => {
    setLoading(true);
    void load(range);
  }, [range]);

  const refresh = async () => {
    if (refreshing) return;
    setRefreshing(true);
    setError(null);
    try {
      await api.refreshResourceMetrics(csrfToken);
      await load(range);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "资源刷新失败");
    } finally {
      setRefreshing(false);
    }
  };

  const selectedDisk = data?.disks.find((disk) => disk.id === selectedDiskId) ?? null;
  const selectedDiskStatus = selectedDisk ? diskStatus(selectedDisk.usedPercent) : null;
  const logChart = useMemo(() => {
    const points = data?.logSeries ?? [];
    if (points.length < 2) return null;
    const max = Math.max(...points.map((point) => point.value / 1_000_000_000), 1);
    return {
      points: points.map((point) => ({ timestamp: point.timestamp, value: Number((point.value / 1_000_000_000).toFixed(2)) })),
      startAt: points[0].timestamp,
      endAt: Math.max(points[points.length - 1].timestamp, points[0].timestamp + 86_400_000),
      maxValue: Math.ceil(max * 1.15),
    };
  }, [data]);

  return (
    <div className="resource-page">
      <header className="page-heading">
        <div><h1>资源使用</h1>{data && <span className="sample-time"><Check size={14} />最近采集 {formatSampleTime(data.current.timestamp)}</span>}</div>
        <button className="icon-button refresh-button" type="button" aria-label="刷新资源数据" title="刷新" disabled={refreshing} onClick={() => void refresh()}>
          <RefreshCw size={18} className={refreshing ? "is-spinning" : ""} />
        </button>
      </header>

      <ServerPageTabs />

      <div className="resource-toolbar">
        {error && <span className="resource-error" role="alert">{error}</span>}
        <div className="segmented-control" aria-label="数据范围">
          {ranges.map((item) => <button key={item.value} type="button" aria-label={item.label} aria-pressed={range === item.value} onClick={() => setRange(item.value)}>{item.label.replace("过去 ", "")}</button>)}
        </div>
      </div>

      {loading && !data ? <div className="resource-loading">正在读取资源数据</div> : data && <div className="resource-layout">
        <div className="trend-column">
          <section className="metric-panel">
            <header><div className="metric-title"><Cpu size={18} /><h2>CPU 使用率</h2><span>{data.cpuCores} 核</span></div><strong>{data.current.cpuPercent === null ? "-" : `${data.current.cpuPercent}%`}</strong></header>
            {data.current.cpuError && data.cpuSeries.length === 0
              ? <div className="metric-empty metric-empty--error">{data.current.cpuError}</div>
              : <TrendChart points={data.cpuSeries} startAt={data.startAt} endAt={data.endAt} gapThresholdMillis={data.gapThresholdMillis} range={data.range} color="#2563eb" fill="rgba(37, 99, 235, 0.07)" />}
          </section>
          <section className="metric-panel">
            <header><div className="metric-title"><MemoryStick size={18} /><h2>内存使用率</h2><span>{formatBytes(data.current.memoryUsedBytes)} / {formatBytes(data.current.memoryTotalBytes, 0)}</span></div><strong>{data.current.memoryPercent === null ? "-" : `${data.current.memoryPercent}%`}</strong></header>
            {data.current.memoryError && data.memorySeries.length === 0
              ? <div className="metric-empty metric-empty--error">{data.current.memoryError}</div>
              : <TrendChart points={data.memorySeries} startAt={data.startAt} endAt={data.endAt} gapThresholdMillis={data.gapThresholdMillis} range={data.range} color="#0891b2" fill="rgba(8, 145, 178, 0.08)" />}
          </section>
        </div>

        <aside className="storage-panel">
          <header><div className="metric-title"><HardDrive size={18} /><h2>磁盘空间</h2></div>{selectedDiskStatus && <span className={selectedDiskStatus.className}><span />{selectedDiskStatus.label}</span>}</header>
          {selectedDisk ? <>
            <div className="storage-summary">
              <DiskGauge value={selectedDisk.usedPercent} />
              <div className="storage-numbers"><span>{selectedDisk.device} · {selectedDisk.mountPoint}</span><strong>{formatBytes(selectedDisk.usedBytes)} <small>/ {formatBytes(selectedDisk.totalBytes, 0)}</small></strong><p>可用 {formatBytes(selectedDisk.usableBytes)}</p></div>
            </div>
            <div className="filesystem-list">
              {data.disks.map((disk) => <button key={disk.id} type="button" aria-label={`${disk.device} ${disk.mountPoint} ${disk.usedPercent}%`} aria-current={disk.id === selectedDisk.id} onClick={() => setSelectedDiskId(disk.id)}><span><HardDrive size={15} />{disk.device}<small>{disk.mountPoint}</small></span><b>{disk.usedPercent}%</b></button>)}
            </div>
          </> : <div className="metric-empty metric-empty--disk">{data.diskError ?? "未发现可用磁盘"}</div>}
          <div className="log-growth">
            <div className="log-growth__heading"><span><DatabaseZap size={16} />应用日志</span><strong>{formatBytes(data.logUsage.bytes)}</strong></div>
            {data.logUsage.error ? <div className="metric-empty">{data.logUsage.error}</div> : logChart
              ? <TrendChart points={logChart.points} startAt={logChart.startAt} endAt={logChart.endAt} gapThresholdMillis={129_600_000} range="days" maxValue={logChart.maxValue} color="#059669" fill="rgba(5, 150, 105, 0.07)" unit=" GB" />
              : <div className="log-no-history"><span>当前占用 {formatBytes(data.logUsage.bytes)}</span><small>尚无历史趋势</small></div>}
          </div>
        </aside>
      </div>}
    </div>
  );
}
