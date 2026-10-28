export function packageVersion(value: string | null | undefined, source = "未识别") {
  const raw = value || "-";
  const full = /^(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})?$/.exec(raw);
  const legacy = /^(\d{2})(\d{2})(\d{2})(\d{2})$/.exec(raw);
  const iso = /^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2})(?::(\d{2})(?:\.\d+)?)?(?:Z|[+-]\d{2}:\d{2})?$/.exec(raw);
  const parts = full || iso;
  const year = parts?.[1];
  const month = parts?.[2] ?? legacy?.[1];
  const day = parts?.[3] ?? legacy?.[2];
  const hour = parts?.[4] ?? legacy?.[3];
  const minute = parts?.[5] ?? legacy?.[4];
  const second = parts?.[6];
  const date = new Date(Date.UTC(Number(year ?? 2000), Number(month) - 1, Number(day)));
  if (!month || date.getUTCMonth() + 1 !== Number(month) || date.getUTCDate() !== Number(day)
    || Number(hour) > 23 || Number(minute) > 59 || Number(second ?? 0) > 59) {
    return { label: raw, detail: `${raw} · 来源：${source}` };
  }
  const label = `${month}月${day}日 ${hour}:${minute}`;
  const timestamp = iso ? raw : year ? `${year}-${month}-${day} ${hour}:${minute}${second ? `:${second}` : ""}`
    : `${label}（接口未提供年份与秒）`;
  return { label, detail: `${timestamp} · 来源：${source}` };
}
