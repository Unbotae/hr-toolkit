import { ArrowLeft, Download, File, FileSearch, FileText, Folder, FolderOpen, LoaderCircle,
  Pencil, RefreshCw, Search, Upload, X } from "lucide-react";
import { useCallback, useEffect, useRef, useState } from "react";
import { api, type FileDirectory, type FileEntry, type FilePreview, type FileSearch as FileSearchView,
  type FileUpload } from "../api/client";
import "./file-transfer.css";

const MAX_UPLOAD = 1.5 * 1024 * 1024 * 1024;
const CHUNK_SIZE = 512 * 1024;

function sizeText(bytes: number) {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 ** 2) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 ** 3) return `${(bytes / 1024 ** 2).toFixed(1)} MB`;
  return `${(bytes / 1024 ** 3).toFixed(2)} GB`;
}

function dateText(value: string) {
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString("zh-CN", { hour12: false });
}

function fileKind(entry: FileEntry) {
  if (entry.type === "DIRECTORY") return "文件夹";
  const dot = entry.name.lastIndexOf(".");
  return dot > 0 ? entry.name.slice(dot + 1).toUpperCase() : "文件";
}

export function FileTransferPage({ csrfToken, unlocked = false, unlockToken = "", windowId = "",
  onRequireUnlock = () => undefined }: {
  csrfToken: string; unlocked?: boolean; unlockToken?: string; windowId?: string; onRequireUnlock?: () => void;
}) {
  const [directory, setDirectory] = useState<FileDirectory | null>(null);
  const [path, setPath] = useState("");
  const [selected, setSelected] = useState<FileEntry | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [preview, setPreview] = useState<FilePreview | null>(null);
  const [renameOpen, setRenameOpen] = useState(false);
  const [newName, setNewName] = useState("");
  const [searchQuery, setSearchQuery] = useState("");
  const [recursive, setRecursive] = useState(false);
  const [searching, setSearching] = useState(false);
  const [searchView, setSearchView] = useState<FileSearchView | null>(null);
  const [upload, setUpload] = useState<FileUpload | null>(null);
  const [uploadSpeed, setUploadSpeed] = useState(0);
  const [uploading, setUploading] = useState(false);
  const cancelUpload = useRef(false);

  const browse = useCallback(async (target?: string) => {
    setLoading(true); setError(null); setSelected(null);
    try {
      const result = await api.browseFiles(target);
      setDirectory(result); setPath(result.path);
    } catch (reason) { setError(reason instanceof Error ? reason.message : "目录读取失败"); }
    finally { setLoading(false); }
  }, []);

  useEffect(() => { void browse(); }, [browse]);

  const open = async (entry: FileEntry) => {
    if (entry.type === "DIRECTORY") { if (entry.readable) await browse(entry.path); return; }
    if (!entry.readable) return;
    try { setPreview(await api.previewFile(entry.path)); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "文件预览失败"); }
  };

  const search = async () => {
    if (!directory || !searchQuery.trim()) return;
    setSearching(true); setError(null);
    try { setSearchView(await api.searchFiles(directory.path, searchQuery.trim(), recursive)); }
    catch (reason) { setError(reason instanceof Error ? reason.message : "搜索失败"); }
    finally { setSearching(false); }
  };

  const rename = async () => {
    if (!selected || !newName.trim()) return;
    if (!unlocked) { onRequireUnlock(); return; }
    try {
      await api.renameFile(selected.path, newName.trim(), csrfToken, windowId, unlockToken);
      setRenameOpen(false); await browse(directory?.path);
    } catch (reason) { setError(reason instanceof Error ? reason.message : "重命名失败"); }
  };

  const download = async () => {
    if (!selected || selected.type !== "FILE") return;
    if (!unlocked) { onRequireUnlock(); return; }
    try {
      const blob = await api.downloadFile(selected.path, csrfToken, windowId, unlockToken);
      const url = URL.createObjectURL(blob); const anchor = document.createElement("a");
      anchor.href = url; anchor.download = selected.name; anchor.click(); URL.revokeObjectURL(url);
    } catch (reason) { setError(reason instanceof Error ? reason.message : "文件下载失败"); }
  };

  const uploadFile = async (file: globalThis.File) => {
    if (!directory) return;
    if (!unlocked) { onRequireUnlock(); return; }
    if (file.size > MAX_UPLOAD) { setError("单个文件不能超过 1.5 GB"); return; }
    setUploading(true); setError(null); setUploadSpeed(0); cancelUpload.current = false;
    let session: FileUpload | null = null;
    const started = performance.now();
    try {
      session = await api.beginFileUpload(directory.path, file.name, file.size, false,
        csrfToken, windowId, unlockToken);
      setUpload(session);
      let offset = 0;
      while (offset < file.size) {
        if (cancelUpload.current) {
          setUpload(await api.cancelFileUpload(session.id, csrfToken, windowId, unlockToken));
          return;
        }
        const chunk = file.slice(offset, Math.min(offset + CHUNK_SIZE, file.size));
        session = await api.appendFileUpload(session.id, offset, chunk, csrfToken, windowId, unlockToken);
        offset = session.uploadedBytes; setUpload(session);
        setUploadSpeed(offset / Math.max(0.1, (performance.now() - started) / 1000));
      }
      session = await api.completeFileUpload(session.id, csrfToken, windowId, unlockToken);
      setUpload(session); await browse(directory.path);
    } catch (reason) {
      if (session) { try { await api.cancelFileUpload(session.id, csrfToken, windowId, unlockToken); } catch { /* server cleanup remains authoritative */ } }
      setError(reason instanceof Error ? reason.message : "上传失败");
    } finally { setUploading(false); }
  };

  const progress = upload?.totalBytes ? Math.min(100, upload.uploadedBytes / upload.totalBytes * 100) : 0;
  const remaining = upload && uploadSpeed > 0 ? Math.max(0, (upload.totalBytes - upload.uploadedBytes) / uploadSpeed) : null;

  return <div className="file-page">
    <header className="page-heading file-heading"><div><h1>文件传输</h1></div>
      <div className="file-head-actions">
        <label className="file-upload-command"><Upload size={15} />上传文件
          <input aria-label="上传文件" type="file" disabled={uploading} onChange={(event) => {
            const file = event.target.files?.[0]; if (file) void uploadFile(file); event.currentTarget.value = "";
          }} />
        </label>
        <button type="button" className="icon-command" aria-label="刷新目录" onClick={() => void browse(directory?.path)} disabled={loading}>
          <RefreshCw size={16} className={loading ? "is-spinning" : undefined} />
        </button>
      </div>
    </header>

    <div className="file-pathbar">
      <button type="button" aria-label="上级目录" disabled={!directory?.parent || loading} onClick={() => void browse(directory?.parent ?? undefined)}><ArrowLeft size={16} /></button>
      <FolderOpen size={16} />
      <input value={path} aria-label="当前路径" onChange={(event) => setPath(event.target.value)} onKeyDown={(event) => { if (event.key === "Enter") void browse(path); }} />
      <button type="button" onClick={() => void browse(path)}>转到</button>
    </div>

    {error && <div className="file-error" role="alert">{error}<button type="button" aria-label="关闭错误" onClick={() => setError(null)}><X size={14} /></button></div>}
    {upload && <div className={`upload-strip upload-strip--${upload.state.toLowerCase()}`}>
      <div><strong>{upload.fileName}</strong><span>{upload.message}</span></div>
      <div className="upload-track"><i style={{ width: `${progress}%` }} /></div>
      <span>{progress.toFixed(0)}%</span><span>{uploadSpeed > 0 ? `${sizeText(uploadSpeed)}/s` : "-"}</span>
      <span>{remaining === null || upload.state !== "UPLOADING" ? "" : `约 ${Math.ceil(remaining)} 秒`}</span>
      {uploading && <button type="button" onClick={() => { cancelUpload.current = true; }}>取消</button>}
    </div>}

    <div className="file-workspace">
      <section className="file-browser" aria-label="文件列表">
        <div className="file-toolbar">
          <div className="file-searchbox"><Search size={15} /><input placeholder="搜索文件或目录" value={searchQuery}
            onChange={(event) => setSearchQuery(event.target.value)} onKeyDown={(event) => { if (event.key === "Enter") void search(); }} /></div>
          <label><input type="checkbox" checked={recursive} onChange={(event) => setRecursive(event.target.checked)} />包含子目录</label>
          <button type="button" aria-label="搜索" disabled={searching || !searchQuery.trim()} onClick={() => void search()}>{searching ? <LoaderCircle size={14} className="is-spinning" /> : <FileSearch size={14} />}搜索</button>
          <span className="file-selection">{selected ? selected.name : `${directory?.entries.length ?? 0} 项`}</span>
          <button type="button" aria-label="重命名" disabled={!selected} onClick={() => { if (!unlocked) { onRequireUnlock(); return; } setNewName(selected?.name ?? ""); setRenameOpen(true); }}><Pencil size={14} />重命名</button>
          <button type="button" aria-label="下载" disabled={!selected || selected.type !== "FILE"} onClick={() => void download()}><Download size={14} />下载</button>
        </div>
        <div className="file-table-wrap">
          <table className="file-table"><thead><tr><th>名称</th><th>类型</th><th>大小</th><th>修改时间</th><th>权限</th></tr></thead>
            <tbody>{loading ? <tr><td colSpan={5} className="file-empty"><LoaderCircle size={16} className="is-spinning" />正在读取目录</td></tr>
              : directory?.entries.length ? directory.entries.map((entry) => <tr key={entry.path} className={selected?.path === entry.path ? "is-selected" : ""}
                onClick={() => setSelected(entry)} onDoubleClick={() => void open(entry)}>
                <td><span className={`file-name file-name--${entry.type.toLowerCase()}`}>{entry.type === "DIRECTORY" ? <Folder size={16} /> : <File size={16} />}{entry.name}</span></td>
                <td>{fileKind(entry)}</td><td>{entry.type === "DIRECTORY" ? "-" : sizeText(entry.sizeBytes)}</td>
                <td>{dateText(entry.modifiedAt)}</td><td><code>{entry.permissions}</code></td>
              </tr>) : <tr><td colSpan={5} className="file-empty">当前目录为空</td></tr>}</tbody></table>
        </div>
      </section>

      {searchView && <aside className="file-search-results" aria-label="搜索结果"><header><div><strong>搜索结果</strong><span>{searchView.results.length} 项</span></div><button type="button" aria-label="关闭搜索结果" onClick={() => setSearchView(null)}><X size={15} /></button></header>
        <div>{searchView.results.map((item) => <button type="button" key={item.path} onClick={() => { if (item.type === "DIRECTORY") void browse(item.path); else if (item.parent) void browse(item.parent); setSearchView(null); }}>
          {item.type === "DIRECTORY" ? <Folder size={15} /> : <File size={15} />}<span><b>{item.name}</b><small>{item.path}</small></span>
        </button>)}</div>
        {searchView.truncated && <p>结果较多，仅显示前 2000 项。</p>}
      </aside>}
    </div>

    {preview && <div className="file-drawer-backdrop" onMouseDown={() => setPreview(null)}><aside className="file-preview" role="dialog" aria-modal="true" aria-label={`预览 ${preview.fileName}`} onMouseDown={(event) => event.stopPropagation()}>
      <header><div><FileText size={17} /><span><strong>{preview.fileName}</strong><small>{sizeText(preview.sizeBytes)} · {preview.encoding}</small></span></div><button type="button" aria-label="关闭预览" onClick={() => setPreview(null)}><X size={17} /></button></header>
      <pre>{preview.content}</pre>
    </aside></div>}

    {renameOpen && <div className="operation-dialog-backdrop"><div className="operation-dialog" role="dialog" aria-modal="true" aria-label="重命名文件">
      <h2>重命名</h2><label className="rename-field">新名称<input aria-label="新名称" value={newName} onChange={(event) => setNewName(event.target.value)} autoFocus /></label>
      <div><button type="button" onClick={() => setRenameOpen(false)}>取消</button><button type="button" className="primary" onClick={() => void rename()}>确认重命名</button></div>
    </div></div>}
  </div>;
}
