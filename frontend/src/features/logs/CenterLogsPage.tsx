import { useLogTextSize } from "../../pages/LogTextSize";
import { useCallback, useEffect, useMemo, useState } from "react";
import { LogCleanupPanel } from "../../pages/LogCleanupPanel";
import { UnlockDialog } from "../../components/UnlockDialog";
import { browserWindowId } from "../../app/unlockSession";
import { RefreshCw } from "lucide-react";
import { LogsPage } from "../../pages/LogsPage";
import { HistoryLogsPanel } from "../../pages/HistoryLogsPanel";
import { CrossNodeSearch } from "./CrossNodeSearch";
import {
  getLogNodes,
  logConnectionEndpoint,
  nodeLogs,
  nodeCleanup,
  unlockNode,
  type LogNode,
} from "./centerLogClient";
import "./center-logs.css";

type Props = {
  basePath: string;
  csrfToken: string;
  nodeId?: string;
  nodeUnlockToken?: string;
  onNodeUnlock?: () => void;
  onOpenSettings?: (nodeId: string) => void;
};
type Tab = "realtime" | "history" | "search" | "cleanup";
const labels: Record<Tab, string> = {
  realtime: "实时日志",
  history: "历史日志",
  search: "日志检索",
  cleanup: "日志清理",
};

export function CenterLogsPage({
  basePath,
  csrfToken,
  nodeId,
  nodeUnlockToken,
  onNodeUnlock,
  onOpenSettings,
}: Props) {
  const textSize = useLogTextSize();
  const [list, setList] = useState<LogNode[]>([]);
  const [selected, setSelected] = useState(nodeId ?? "");
  const [revision, setRevision] = useState(0);
  const [pending, setPending] = useState(true);
  const [error, setError] = useState("");
  const [tab, setTab] = useState<Tab>("realtime");
  const [searched, setSearched] = useState(false);
  const [target, setTarget] = useState<{
    fileId: string;
    offset: number;
    line: string;
  } | null>(null);
  useEffect(() => {
    setSelected(nodeId ?? "");
    setTarget(null);
    setTab("realtime");
    setSearched(false);
  }, [basePath, nodeId]);
  useEffect(() => {
    const controller = new AbortController();
    setPending(true);
    setError("");
    getLogNodes(basePath, controller.signal)
      .then((nodes) => {
        if (controller.signal.aborted) return;
        setList(nodes);
        setSelected((old) =>
          nodes.some((n) => n.id === old)
            ? old
            : nodeId ||
              nodes.find((n) => n.available)?.id ||
              nodes[0]?.id ||
              "",
        );
      })
      .catch((e) => {
        if (!controller.signal.aborted) {
          setError(e instanceof Error ? e.message : "系统清单读取失败");
          setList([]);
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setPending(false);
      });
    return () => controller.abort();
  }, [basePath, nodeId, revision]);
  const current = list.find((n) => n.id === selected);
  const client = useCallback(
    (id: string) => nodeLogs(basePath, id),
    [basePath],
  );
  const reader = useMemo(
    () => (current ? client(current.id) : null),
    [client, current?.id],
  );
  const cleanup = useMemo(
    () => (current ? nodeCleanup(basePath, current.id) : null),
    [basePath, current?.id],
  );
  const [unlockId, setUnlockId] = useState("");
  const [tokens, setTokens] = useState<Record<string, string>>({});
  const token = current?.id === nodeId && nodeId ? nodeUnlockToken : current && tokens[current.id];
  const select = (id: string) => {
    setTarget(null);
    setSelected(id);
  };
  return (
    <section className="center-logs" style={textSize.style}>
      <header className="center-log-heading">
        <h1>日志中心</h1>
        <button
          type="button"
          className="icon-button"
          disabled={pending}
          title="刷新节点状态"
          aria-label="刷新节点状态"
          onClick={() => setRevision((i) => i + 1)}
        >
          <RefreshCw size={16} />
        </button>
        {tab !== "cleanup" && textSize.controls}
      </header>
      {error && (
        <div className="log-error" role="alert">
          {error}
        </div>
      )}
      <section className="logs-page">
        <div className="center-log-tabbar">
          <div className="logs-tabs" role="tablist" aria-label="日志功能">
            {(Object.keys(labels) as Tab[]).map((key) => (
              <button
                key={key}
                role="tab"
                aria-selected={tab === key}
                onClick={() => {
                  setTab(key);
                  if (key === "search") setSearched(true);
                }}
              >
                {labels[key]}
              </button>
            ))}
          </div>
          {tab !== "search" && (
            <select
              aria-label="系统或服务器"
              value={selected}
              onChange={(e) => select(e.target.value)}
            >
              {list.map((n) => (
                <option key={n.id} value={n.id}>
                  {n.name} · {logConnectionEndpoint(n.address)}
                </option>
              ))}
            </select>
          )}
        </div>
        {searched && (
          <div hidden={tab !== "search"} className="center-log-body">
            <CrossNodeSearch
              initialScope={nodeId}
              nodes={list}
              client={client}
              csrfToken={csrfToken}
              onOpen={(node, hit) => {
                setSelected(node.id);
                setTarget({
                  fileId: hit.fileId,
                  offset: hit.offset,
                  line: hit.line,
                });
                setTab("history");
              }}
            />
          </div>
        )}
        {tab !== "search" &&
          (current?.available && reader ? (
            tab === "cleanup" && cleanup ? (
              <LogCleanupPanel
                key={"clean-" + current.id}
                client={cleanup}
                csrfToken={csrfToken}
                windowId={browserWindowId()}
                unlockToken={token || ""}
                unlocked={!!token}
                onRequireUnlock={() => {
                  if (current.id === nodeId && onNodeUnlock) {
                    onNodeUnlock();
                    return;
                  }
                  setTokens((v) => ({ ...v, [current.id]: "" }));
                  setUnlockId(current.id);
                }}
              />
            ) : tab === "realtime" ? (
              <LogsPage
                key={"live-" + current.id}
                csrfToken={csrfToken}
                readClient={reader}
                fontSize={textSize.size}
              />
            ) : (
              <HistoryLogsPanel
                key={current.id}
                client={reader}
                target={target}
                onTargetOpened={() => setTarget(null)}
              />
            )
          ) : (
            <div className="log-empty">
              <span>
                {current
                  ? current.name + " · " + current.reason
                  : pending
                    ? "正在读取系统清单"
                    : nodeId
                      ? "节点尚未登记"
                      : "尚未登记系统"}
              </span>
              {current?.canConfigure && onOpenSettings && (
                <button onClick={() => onOpenSettings(current.id)}>
                  前往节点设置
                </button>
              )}
            </div>
          ))}
      </section>
      <UnlockDialog
        open={!!unlockId}
        onClose={() => setUnlockId("")}
        onUnlock={async (password) => {
          const id = unlockId;
          const grant = await unlockNode(
            basePath,
            id,
            browserWindowId(),
            password,
            csrfToken,
          );
          setTokens((old) => ({ ...old, [id]: grant.unlockToken }));
          setUnlockId("");
        }}
      />
    </section>
  );
}
