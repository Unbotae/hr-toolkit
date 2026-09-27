type DiskGaugeProps = { value: number };

export function DiskGauge({ value }: DiskGaugeProps) {
  const radius = 53;
  const circumference = 2 * Math.PI * radius;
  const dash = (value / 100) * circumference;
  return (
    <div className="disk-gauge" aria-label={`系统盘使用率 ${value}%`}>
      <svg viewBox="0 0 128 128" role="img">
        <circle cx="64" cy="64" r={radius} className="disk-gauge__track" />
        <circle cx="64" cy="64" r={radius} className="disk-gauge__value" strokeDasharray={`${dash} ${circumference - dash}`} />
      </svg>
      <div><strong>{value}%</strong><span>已使用</span></div>
    </div>
  );
}
