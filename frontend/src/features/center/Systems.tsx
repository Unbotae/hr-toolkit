import { useState, type FormEvent } from "react";
import { downloadHint } from "../../components/DownloadButton";
import { LoaderCircle, Download, ExternalLink, Plus, RefreshCw, Server } from "lucide-react";
import { centerApi, type CenterNode } from "./centerClient";
import { nodePage } from "./scope";
import { RecentUpgrades } from "./RecentUpgrades";
export function Systems({
  nodes,
  csrf,
  busy,
  refresh,
  onIssued,
  recoverErrors,
}: {
  nodes: CenterNode[];
  csrf: string;
  busy: boolean;
  refresh: () => void;
  onIssued: (n: CenterNode) => void;
  recoverErrors: Record<string, string>;
}) {
  const [form, setForm] = useState(false),
    [issuing, setIssuing] = useState(false),
    [downloading, setDownloading] = useState(""),
    [received, setReceived] = useState(0),
    [error, setError] = useState("");
  async function issue(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (issuing) return;
    const fields = new FormData(event.currentTarget);
    setError("");
    setIssuing(true);
    try {
      const n = await centerApi.issue(
        String(fields.get("name")).trim(),
        String(fields.get("address")).trim(),
        csrf,
      );
      onIssued(n);
      setForm(false);
    } catch (e) {
      setError(e instanceof Error ? e.message : "节点创建失败");
    } finally {
      setIssuing(false);
    }
  }
  async function download(n: CenterNode) {
    setError("");
    setReceived(0);
    setDownloading(n.id);
    try {
      await centerApi.installer(n.id, csrf, setReceived);
    } catch (e) {
      setError(e instanceof Error ? e.message : "下载失败");
    } finally {
      setDownloading("");
    }
  }
  return (
    <section className="center-systems">
      <header className="center-heading">
        <h1>HR 系统</h1>
        <div>
          <button disabled={busy} onClick={refresh}>
            <RefreshCw size={16} />
            {busy ? "正在检查" : "刷新连接"}
          </button>
          <button
            onClick={() => {
              setForm(true);
              setError("");
            }}
            className="center-primary"
          >
            <Plus size={16} />
            添加系统
          </button>
        </div>
      </header>
      {form && (
        <form className="center-form" onSubmit={issue}>
          <h2>生成节点安装包</h2>
          <label>
            系统名称
            <input name="name" maxLength={80} required autoFocus />
          </label>
          <label>
            节点连接地址
            <input
              name="address"
              required
              placeholder="例如 10.0.0.12:18443"
            />
          </label>
          <footer>
            <button
              type="button"
              disabled={issuing}
              onClick={() => setForm(false)}
            >
              取消
            </button>
            <button className="center-primary" disabled={issuing}>
              {issuing ? "正在生成" : "生成安装包"}
            </button>
          </footer>
        </form>
      )}
      {error && <p role="alert">{error}</p>}
      <div className="center-system-grid">
        {nodes.map((n) => (
          <article key={n.id}>
            <header>
              <Server size={20} />
              <strong>{n.name}</strong>
              <span className={"center-state" + (n.online ? " is-online" : "")}>
                {n.online ? "在线" : n.registered ? "离线" : "等待节点启动"}
              </span>
            </header>
            <p>连接端点：{n.address}</p>
            {recoverErrors[n.id] && <p>{recoverErrors[n.id]}</p>}
            <footer>
              {!n.registered && (
                <>
                  {downloading === n.id && <span className="installer-wait" role="status">
                    {received > 0 && <span aria-hidden="true">已接收 {(received / 1048576).toFixed(1)} MB · </span>}
                    {downloadHint}
                  </span>}
                  <button disabled={Boolean(downloading)} aria-busy={downloading === n.id}
                    onClick={() => void download(n)}>
                    {downloading === n.id
                      ? <><LoaderCircle size={15} className="download-spin" aria-hidden="true" />准备下载中</>
                      : <><Download size={15} />下载安装包</>}
                  </button>
                </>
              )}
              {n.registered && n.online && (
                <a href={nodePage(n.id, "server/status")}>
                  进入工作台
                  <ExternalLink size={15} />
                </a>
              )}
              {n.registered && !n.online && <button disabled>进入工作台 <ExternalLink size={15} /></button>}
            </footer>
          </article>
        ))}
      </div>
      {!nodes.length && !busy && <p>尚未添加系统</p>}
      <RecentUpgrades refreshing={busy} />
    </section>
  );
}
