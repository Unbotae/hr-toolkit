import { useEffect, useRef, useState, type FormEvent } from "react";
import { request } from "../../api/client";
import { maintenanceWindowApi, maintenanceWindowSession } from "../../api/maintenanceRelations";
import "./maintenance-relations.css";

type Target = { targetId: string; settingsRevision: number };
const identifier = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;
const sha256 = /^[a-f0-9]{64}$/;

export function MaintenancePackagePage({ nodeId, csrfToken }: { nodeId: string; csrfToken: string }) {
  const base = `api/maintenance/nodes/${encodeURIComponent(nodeId)}/frontend-source`;
  const [targets, setTargets] = useState<Target[]>();
  const [selected, setSelected] = useState("");
  const [retry, setRetry] = useState(0);
  const [targetError, setTargetError] = useState(false);
  const [file, setFile] = useState<File>();
  const [phase, setPhase] = useState<"unlock" | "upload">();
  const [progress, setProgress] = useState(0);
  const [error, setError] = useState("");
  const [receipt, setReceipt] = useState<{ name: string; digest: string }>();
  const input = useRef<HTMLInputElement>(null);
  const pending = useRef<AbortController | null>(null);
  const target = targets?.find(candidate => candidate.targetId === selected) ?? targets?.[0];
  const access = maintenanceWindowSession(csrfToken);

  useEffect(() => () => pending.current?.abort(), []);
  useEffect(() => {
    const controller = new AbortController();
    void request<{ targets: Target[] }>(`${base}-targets`, { signal: controller.signal }).then(result => {
      if (!Array.isArray(result?.targets) || result.targets.some(candidate =>
        typeof candidate?.targetId !== "string" || !identifier.test(candidate.targetId)
          || !Number.isSafeInteger(candidate.settingsRevision) || candidate.settingsRevision < 1)) {
        throw new Error("Invalid targets");
      }
      if (!controller.signal.aborted) setTargets(result.targets);
    }).catch(() => { if (!controller.signal.aborted) setTargetError(true); });
    return () => controller.abort();
  }, [base, retry]);

  async function upload(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!file?.size || !target || pending.current) return;
    const field = event.currentTarget.elements.namedItem("secondary") as HTMLInputElement;
    const password = field.value;
    field.value = "";
    if (!password) return;
    const controller = new AbortController();
    pending.current = controller;
    setPhase("unlock");
    setError("");
    setReceipt(undefined);
    setProgress(0);
    try {
      const proof = await maintenanceWindowApi.unlock(access.windowId, password, csrfToken, controller.signal);
      if (controller.signal.aborted) return;
      setPhase("upload");
      const digest = await sendFile(base, target, file, csrfToken, access.windowId, proof, controller.signal, setProgress);
      if (!controller.signal.aborted) setReceipt({ name: file.name, digest });
    } catch (reason) {
      if (!controller.signal.aborted) setError(reason instanceof Error ? reason.message : "上传失败，请重新选择文件");
    } finally {
      if (pending.current === controller && !controller.signal.aborted) reset();
    }
  }

  function reset() {
    pending.current = null;
    setPhase(undefined);
    setFile(undefined);
    if (input.current) input.current.value = "";
  }

  if (targetError) return <div className="center-error" role="alert">前端目标读取失败
    <button type="button" className="center-button" onClick={() => {
      setTargetError(false);
      setRetry(value => value + 1);
    }}>重试读取目标</button>
  </div>;
  if (!targets) return <p role="status">正在读取前端目标</p>;
  if (!target) return <p className="center-empty" role="status">当前服务器暂无可用的前端发布目标</p>;

  return <section className="maintenance-relations" aria-label="上传前端包">
    <h2>上传前端包</h2>
    <form className="maintenance-relations-challenge" onSubmit={event => void upload(event)}>
      <div className="maintenance-relations-controls">
        <label className="center-node-select">前端目标
          <select value={target.targetId} disabled={!!phase} onChange={event => {
            setSelected(event.target.value); setReceipt(undefined);
          }}>
            {targets.map(candidate => <option key={candidate.targetId}>{candidate.targetId}</option>)}
          </select>
        </label>
        <label>前端包<input ref={input} type="file" required disabled={!!phase} onChange={event => {
          setFile(event.target.files?.[0]); setReceipt(undefined); setError("");
        }} /></label>
      </div>
      <div className="maintenance-relations-controls maintenance-relations-challenge">
        <label>二级密码<input name="secondary" type="password" autoComplete="off" required disabled={!!phase} /></label>
        <button className="center-button center-button--primary" type="submit" disabled={!file?.size || !!phase}>解锁并上传</button>
        {phase && <button className="center-button" type="button" onClick={() => {
          pending.current?.abort(); reset(); setError("已取消，请重新选择文件上传");
        }}>取消上传</button>}
      </div>
    </form>
    {phase === "unlock" && <p role="status">正在验证二级密码</p>}
    {phase === "upload" && <div role="status">
      <p>{progress < 100 ? `正在上传 ${progress}%` : "正在等待主控确认入库"}</p>
      <progress aria-label="前端包上传进度" value={progress} max={100} />
    </div>}
    {error && <p className="center-error" role="alert">{error}</p>}
    {receipt && <div className="maintenance-relations-task" role="status">
      <p>{receipt.name} 已上传到主控。</p>
      <p style={{ overflowWrap: "anywhere" }}>SHA-256 <code>{receipt.digest}</code></p>
    </div>}
  </section>;
}

function sendFile(base: string, target: Target, file: File, csrf: string, windowId: string, proof: string,
  signal: AbortSignal, onProgress: (percent: number) => void): Promise<string> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    const interrupted = () => reject(new Error("上传已中断，请重新选择文件上传"));
    const abort = () => xhr.abort();
    xhr.addEventListener("load", () => {
      const body = xhr.response;
      if (xhr.status === 201 && typeof body?.sha256 === "string" && sha256.test(body.sha256)) resolve(body.sha256);
      else reject(new Error(typeof body?.error?.message === "string" ? body.error.message : "主控未确认上传，请重新选择文件上传"));
    });
    xhr.addEventListener("error", interrupted);
    xhr.addEventListener("abort", interrupted);
    xhr.addEventListener("loadend", () => signal.removeEventListener("abort", abort));
    xhr.upload.addEventListener("progress", event => onProgress(Math.min(100, Math.floor(event.loaded * 100 / file.size))));
    xhr.open("POST", new URL(base, document.baseURI).href);
    xhr.responseType = "json";
    xhr.setRequestHeader("Content-Type", "application/octet-stream");
    xhr.setRequestHeader("X-CSRF-Token", csrf);
    xhr.setRequestHeader("X-Unlock-Token", proof);
    xhr.setRequestHeader("X-Window-Id", windowId);
    xhr.setRequestHeader("X-Target-Id", target.targetId);
    xhr.setRequestHeader("X-Settings-Revision", String(target.settingsRevision));
    signal.addEventListener("abort", abort, { once: true });
    xhr.send(file);
  });
}
