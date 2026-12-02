import { useEffect, useState } from "react";
import { packageRequest } from "../packages/packageRequests";

type RecentUpgrade = {
  id: string;
  nodeId: string;
  nodeName: string;
  packageName?: string;
  kind: string;
  status: string;
  startedAt?: string;
};
const statuses: Record<string,string> = { SUCCEEDED:"成功", SUCCESS:"成功", FAILED:"失败", RUNNING:"执行中", INTERRUPTED:"已中断", PENDING:"待受理", NOT_ADMITTED:"未执行" };

export function RecentUpgrades({ refreshing }: { refreshing: boolean }) {
  const [rows, setRows] = useState<RecentUpgrade[]>([]);
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(true);
  useEffect(() => {
    if (refreshing) return;
    const controller = new AbortController();
    setLoading(true);
    setError("");
    packageRequest<{records: RecentUpgrade[]}>("api/center/packages/history",{signal:controller.signal})
      .then(data => { if (!controller.signal.aborted) setRows(data.records.slice(0,5)); })
      .catch(reason => { if (!controller.signal.aborted) setError(reason instanceof Error ? reason.message : "升级记录读取失败"); })
      .finally(() => { if (!controller.signal.aborted) setLoading(false); });
    return () => controller.abort();
  },[refreshing]);
  return <section className="center-recent-upgrades" aria-label="最近升级">
    <header><h2>最近升级</h2><a href="#/site/upgrades">全部升级记录</a></header>
    {error ? <p role="alert">{error}</p> : loading ? <p>正在读取升级记录</p> : rows.length === 0 ? <p>暂无升级记录</p> :
      <div><table><thead><tr><th>程序包</th><th>目标系统</th><th>结果</th><th>升级时间</th></tr></thead><tbody>
        {rows.map(row => <tr key={row.nodeId + ":" + row.id}><td>{row.packageName || row.kind}</td><td>{row.nodeName || row.nodeId}</td><td>{statuses[row.status] || row.status}</td><td>{row.startedAt ? new Date(row.startedAt).toLocaleString() : "—"}</td></tr>)}
      </tbody></table></div>}
  </section>;
}