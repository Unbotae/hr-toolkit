import { useMemo, useState } from "react";

type TrendPoint = { timestamp: number; value: number };

type TrendChartProps = {
  points: TrendPoint[];
  color: string;
  fill?: string;
  unit?: string;
  startAt: number;
  endAt: number;
  gapThresholdMillis: number;
  range: "60s" | "1h" | "24h" | "days";
  maxValue?: number;
};

const width = 760;
const height = 210;
const plot = { left: 42, right: 16, top: 14, bottom: 32 };

function timeLabel(timestamp: number, range: TrendChartProps["range"]) {
  const date = new Date(timestamp);
  const datePart = `${String(date.getMonth() + 1).padStart(2, "0")}-${String(date.getDate()).padStart(2, "0")}`;
  const timePart = `${String(date.getHours()).padStart(2, "0")}:${String(date.getMinutes()).padStart(2, "0")}:${String(date.getSeconds()).padStart(2, "0")}`;
  if (range === "24h") return `${datePart} ${timePart.slice(0, 5)}`;
  if (range === "days") return datePart;
  return timePart;
}

export function TrendChart({ points, color, fill = "transparent", unit = "%", startAt, endAt,
  gapThresholdMillis, range, maxValue = 100 }: TrendChartProps) {
  const [activeIndex, setActiveIndex] = useState<number | null>(null);
  const safeMax = Math.max(1, maxValue);
  const duration = Math.max(1, endAt - startAt);
  const coords = useMemo(() => points
    .filter((point) => point.timestamp >= startAt && point.timestamp <= endAt)
    .sort((left, right) => left.timestamp - right.timestamp)
    .map((point) => ({
      x: plot.left + ((point.timestamp - startAt) / duration) * (width - plot.left - plot.right),
      y: plot.top + (1 - Math.min(safeMax, Math.max(0, point.value)) / safeMax) * (height - plot.top - plot.bottom),
      ...point,
    })), [duration, endAt, points, safeMax, startAt]);
  const segments = useMemo(() => coords.reduce<typeof coords[]>((result, point) => {
    const last = result[result.length - 1];
    if (!last || point.timestamp - last[last.length - 1].timestamp > gapThresholdMillis) result.push([point]);
    else last.push(point);
    return result;
  }, []), [coords, gapThresholdMillis]);
  const active = activeIndex === null ? null : coords[activeIndex];

  const onMove = (event: React.MouseEvent<SVGSVGElement>) => {
    const box = event.currentTarget.getBoundingClientRect();
    const relativeX = ((event.clientX - box.left) / Math.max(1, box.width)) * width;
    if (!coords.length) return;
    let index = 0;
    for (let current = 1; current < coords.length; current += 1) {
      if (Math.abs(coords[current].x - relativeX) < Math.abs(coords[index].x - relativeX)) index = current;
    }
    setActiveIndex(index);
  };

  return (
    <svg className="trend-chart" viewBox={`0 0 ${width} ${height}`} role="img" aria-label={`趋势图${coords.length ? `，当前 ${coords[coords.length - 1].value}${unit}` : "，暂无数据"}`} onMouseMove={onMove} onMouseLeave={() => setActiveIndex(null)}>
      {[0, .25, .5, .75, 1].map((ratio) => {
        const y = plot.top + (1 - ratio) * (height - plot.top - plot.bottom);
        return <g key={ratio}><line x1={plot.left} x2={width - plot.right} y1={y} y2={y} className="chart-grid" /><text x={0} y={y + 4} className="chart-axis">{Number((safeMax * ratio).toFixed(2))}{unit}</text></g>;
      })}
      {segments.map((segment, index) => {
        const line = segment.map((point) => `${point.x},${point.y}`).join(" ");
        const area = `${segment[0].x},${height - plot.bottom} ${line} ${segment[segment.length - 1].x},${height - plot.bottom}`;
        return <g key={`${segment[0].timestamp}-${index}`} data-trend-segment="true">
          {segment.length > 1 && fill !== "transparent" && <polygon points={area} fill={fill} />}
          {segment.length > 1
            ? <polyline points={line} fill="none" stroke={color} strokeWidth="2.4" strokeLinecap="round" strokeLinejoin="round" />
            : <circle cx={segment[0].x} cy={segment[0].y} r="2.4" fill={color} />}
        </g>;
      })}
      <text x={plot.left} y={height - 8} className="chart-axis">{timeLabel(startAt, range)}</text>
      <text x={width - plot.right} y={height - 8} textAnchor="end" className="chart-axis">{timeLabel(endAt, range)}</text>
      {active && <g>
        <line x1={active.x} x2={active.x} y1={plot.top} y2={height - plot.bottom} className="chart-cursor" />
        <circle data-testid="trend-hover-dot" cx={active.x} cy={active.y} r="5" fill="#ffffff" stroke={color} strokeWidth="3" />
        <g transform={`translate(${Math.min(active.x + 10, width - 122)}, ${Math.max(active.y - 42, 8)})`}>
          <rect width="112" height="38" rx="6" className="chart-tooltip" />
          <text x="9" y="15" className="chart-tooltip-time">{timeLabel(active.timestamp, range)}</text>
          <text x="9" y="30" className="chart-tooltip-value">{active.value}{unit}</text>
        </g>
      </g>}
    </svg>
  );
}
