import { fetchService } from "../../api/transport";
import { useEffect, useState } from "react";
import { browserScope, serviceUrl } from "../center/scope";

export default function PackageCatalina({
  recordId,
  nodeId,
}: {
  recordId: string;
  nodeId?: string;
}) {
  const [revision, refresh] = useState(0),
    [log, setLog] = useState("正在读取…");
  useEffect(() => {
    const abort = new AbortController();
    setLog("正在读取…");
    const path =
      "api/packages/records/" + encodeURIComponent(recordId) + "/catalina";
    const url = nodeId
      ? new URL(
          "nodes/" + encodeURIComponent(nodeId) + "/" + path,
          browserScope().base,
        ).href
      : serviceUrl(path);
    void (async () => {
      try {
        const response = await fetchService(url, {
          credentials: "same-origin",
          signal: abort.signal,
        });
        const body = await response.json();
        if (!response.ok)
          throw Error(body.error?.message || "读取启动日志失败");
        if (!abort.signal.aborted)
          setLog(
            body.path +
              "\n" +
              (body.reason ? "任务结果：" + body.reason + "\n" : "") +
              (body.truncated ? "（最近 128 KiB）\n" : "") +
              body.text,
          );
      } catch (e) {
        if (!abort.signal.aborted)
          setLog(e instanceof Error ? e.message : "读取启动日志失败");
      }
    })();
    return () => abort.abort();
  }, [recordId, nodeId, revision]);
  return (
    <section className="package-catalina">
      <header>
        <h3>Tomcat 启动日志</h3>
        <button type="button" onClick={() => refresh((n) => n + 1)}>
          刷新日志
        </button>
      </header>
      <pre>{log}</pre>
    </section>
  );
}
