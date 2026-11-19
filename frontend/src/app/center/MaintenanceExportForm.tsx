import { useState, type FormEvent } from "react";
import type { DamengExportOptions } from "../../api/maintenanceBackup";

const versions = Array.from({ length: 17 }, (_, index) => index + 9);
const volumes = ["128M", "256M", "512M", "1G", "2G"];
const algorithms = ["AES128_CBC", "AES256_CBC"];
const identifier = /^[A-Z_][A-Z0-9_$#]{0,127}$/;
const comparisons = [
  ["EQ", "等于"], ["NE", "不等于"], ["GT", "大于"], ["GE", "大于等于"], ["LT", "小于"], ["LE", "小于等于"],
] as const;

export function MaintenanceExportForm({ busy, awaitingResult, submit }: {
  busy: boolean;
  awaitingResult: boolean;
  submit: (options: DamengExportOptions) => void;
}) {
  const [structureOnly, setStructureOnly] = useState(false);
  const [scope, setScope] = useState("all");
  const [tableNames, setTableNames] = useState("");
  const [filter, setFilter] = useState(false);
  const [column, setColumn] = useState("");
  const [operator, setOperator] = useState("EQ");
  const [type, setType] = useState<"NUMBER" | "TEXT">("NUMBER");
  const [value, setValue] = useState("");
  const [volume, setVolume] = useState("");
  const [algorithm, setAlgorithm] = useState("");
  const [override, setOverride] = useState(false);
  const [version, setVersion] = useState("");
  const [compress, setCompress] = useState(false);
  const [level, setLevel] = useState("");
  const [lowLoad, setLowLoad] = useState(false);
  const [issue, setIssue] = useState("");
  const tables = tableNames.toUpperCase().split(/[,，\s]+/).filter(Boolean);
  const canFilter = scope === "include" && !structureOnly && tables.length === 1;
  const needsValue = operator !== "IS_NULL" && operator !== "NOT_NULL";
  const compressed = !!algorithm || compress;

  function apply(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy || awaitingResult) return;
    if (scope !== "all" && (!tables.length || tables.length > 100 || new Set(tables).size !== tables.length
        || tables.some(table => !identifier.test(table)))) {
      setIssue("请输入 1 至 100 个不重复的表名，使用逗号或空格分隔");
      return;
    }
    const options: DamengExportOptions = {};
    if (structureOnly) options.structureOnly = true;
    if (scope === "include") options.includeTables = tables;
    if (scope === "exclude") options.excludeTables = tables;
    if (canFilter && filter) {
      const name = column.trim().toUpperCase();
      if (!identifier.test(name)) { setIssue("请输入有效字段名"); return; }
      const acceptedValue = type === "NUMBER" ? value.length <= 64 && /^-?[0-9]+(?:\.[0-9]+)?$/.test(value)
        : (operator === "EQ" || operator === "NE") && /^[\p{L}\p{N} _-]{1,128}$/u.test(value);
      if (needsValue && !acceptedValue) { setIssue("请输入符合所选类型的筛选值"); return; }
      options.rowFilter = { column: name, operator, ...(needsValue ? { type, value } : {}) };
    }
    if (volume) options.volumeSize = volume;
    if (algorithm) options.encryptionAlgorithm = algorithm;
    if (override) options.dmOptions = {
      compress: compressed, lowLoad, ...(version ? { fileVersion: Number(version) } : {}),
      ...(compressed && level ? { compressionLevel: Number(level) } : {}),
    };
    if (new TextEncoder().encode(JSON.stringify(options)).length > 7000) {
      setIssue("导出参数过长，请减少表名");
      return;
    }
    setIssue("");
    submit(options);
  }

  return <form className="maintenance-backup-plan" onSubmit={apply}>
    <fieldset className="maintenance-export-fields" disabled={busy || awaitingResult}>
      <div className="maintenance-export-grid">
        <label className="center-node-select">表范围<select value={scope} onChange={event => {
          setScope(event.target.value);
          setFilter(false);
        }}>
          <option value="all">全模式</option>
          <option value="include">只导出指定表</option>
          <option value="exclude">排除指定表</option>
        </select></label>
        <label className="center-node-select">导出内容<select value={structureOnly ? "structure" : "full"} onChange={event => {
          setStructureOnly(event.target.value === "structure");
          setFilter(false);
        }}>
          <option value="full">结构和数据</option><option value="structure">仅结构</option>
        </select></label>
        <label className="center-node-select">分卷大小<select value={volume} onChange={event => setVolume(event.target.value)}>
          <option value="">不分卷</option>{volumes.map(size => <option key={size}>{size}</option>)}
        </select></label>
        <label className="center-node-select">加密<select value={algorithm} onChange={event => setAlgorithm(event.target.value)}>
          <option value="">不加密</option>{algorithms.map(name => <option key={name}>{name}</option>)}
        </select></label>
      </div>
      {algorithm && <p className="maintenance-backup-meta">使用备份节点上配置的加密口令。</p>}
      {scope !== "all" && <label className="center-node-select maintenance-export-table-names">表名
        <input value={tableNames} maxLength={7000} placeholder="多个表用逗号或空格分隔" onChange={event => {
          setTableNames(event.target.value);
          setFilter(false);
        }} /></label>}
      {canFilter && <label className="maintenance-backup-toggle">
        <input type="checkbox" checked={filter} onChange={event => setFilter(event.target.checked)} />按条件筛行
      </label>}
      {canFilter && filter && <div className="maintenance-export-grid">
        <label className="center-node-select">字段名<input value={column} maxLength={128}
          onChange={event => setColumn(event.target.value)} /></label>
        <label className="center-node-select">值类型<select value={type} onChange={event => {
          setType(event.target.value === "TEXT" ? "TEXT" : "NUMBER");
          setOperator("EQ");
        }}><option value="NUMBER">数值</option><option value="TEXT">文本</option></select></label>
        <label className="center-node-select">比较条件<select value={operator} onChange={event => setOperator(event.target.value)}>
          {comparisons.slice(0, type === "TEXT" ? 2 : comparisons.length)
            .map(([id, label]) => <option key={id} value={id}>{label}</option>)}
          <option value="IS_NULL">为空</option><option value="NOT_NULL">不为空</option>
        </select></label>
        {needsValue && <label className="center-node-select">筛选值<input value={value} maxLength={128}
          onChange={event => setValue(event.target.value)} /></label>}
      </div>}
      <label className="maintenance-backup-toggle"><input type="checkbox" checked={override}
        onChange={event => setOverride(event.target.checked)} />为本次导出指定兼容版本、压缩和负载</label>
      {override && <div className="maintenance-export-grid">
        <label className="center-node-select">DMP 兼容版本<select value={version} onChange={event => setVersion(event.target.value)}>
          <option value="">原生默认</option>{versions.map(number => <option key={number}>{number}</option>)}
        </select></label>
        {compressed && <label className="center-node-select">压缩级别<select value={level} onChange={event => setLevel(event.target.value)}>
          <option value="">原生默认</option>{Array.from({ length: 10 }, (_, number) => <option key={number}>{number}</option>)}
        </select></label>}
        <label className="maintenance-backup-toggle"><input type="checkbox" checked={compressed} disabled={!!algorithm}
          onChange={event => setCompress(event.target.checked)} />压缩</label>
        <label className="maintenance-backup-toggle"><input type="checkbox" checked={lowLoad}
          onChange={event => setLowLoad(event.target.checked)} />低负载</label>
      </div>}
      <button className="center-button center-button--primary" type="submit">开始一次性导出</button>
    </fieldset>
    {issue && <p className="center-error" role="alert">{issue}</p>}
  </form>;
}
