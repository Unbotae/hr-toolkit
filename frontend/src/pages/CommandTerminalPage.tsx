import { CircleStop, Plug, RefreshCw, TerminalSquare } from "lucide-react";
import { useCallback, useEffect, useRef, useState } from "react";
import type { Terminal as XTerm } from "@xterm/xterm";
import type { FitAddon as XTermFitAddon } from "@xterm/addon-fit";
import "@xterm/xterm/css/xterm.css";
import { api, terminalWebSocketUrl } from "../api/client";
import "./command-terminal.css";

const shortcuts = [
  ["系统负载", "uptime"], ["内存使用", "free -h"], ["磁盘使用", "df -h"],
  ["CPU 进程", "ps aux --sort=-%cpu | head"], ["内存进程", "ps aux --sort=-%mem | head"],
  ["当前用户", "whoami"], ["监听端口", "ss -lntp"], ["系统错误", "journalctl -p err -n 100"],
] as const;

type State = "idle" | "connecting" | "connected" | "closed" | "error";
const stateText: Record<State, string> = { idle: "终端未连接", connecting: "正在连接", connected: "已连接",
  closed: "连接已断开", error: "连接失败" };

export function CommandTerminalPage({ csrfToken, unlocked = false, unlockToken = "", windowId = "",
  onRequireUnlock = () => undefined }: {
  csrfToken: string; unlocked?: boolean; unlockToken?: string; windowId?: string; onRequireUnlock?: () => void;
}) {
  const mountRef = useRef<HTMLDivElement>(null);
  const terminalRef = useRef<XTerm | null>(null);
  const fitRef = useRef<XTermFitAddon | null>(null);
  const socketRef = useRef<WebSocket | null>(null);
  const resizeRef = useRef<ResizeObserver | null>(null);
  const manualClose = useRef(false);
  const [state, setState] = useState<State>("idle");
  const [message, setMessage] = useState("使用工作台启动用户打开本机 Shell");

  useEffect(() => {
    if (!mountRef.current || terminalRef.current) return;
    let disposed = false;
    void Promise.all([import("@xterm/xterm"), import("@xterm/addon-fit")]).then(([terminalModule, fitModule]) => {
      if (disposed || !mountRef.current) return;
      const terminal = new terminalModule.Terminal({ cursorBlink: true, convertEol: false, fontFamily: "Consolas, 'Cascadia Mono', monospace",
        fontSize: 13, lineHeight: 1.25, scrollback: 5000, theme: { background: "#182435", foreground: "#e6edf6",
          cursor: "#75a7ff", selectionBackground: "#31527a", black: "#1e2938", blue: "#67a2ff", brightBlue: "#93bbff" } });
      const fit = new fitModule.FitAddon(); terminal.loadAddon(fit); terminal.open(mountRef.current); fit.fit();
      terminal.onData((value) => {
        const socket = socketRef.current;
        if (socket?.readyState === WebSocket.OPEN) socket.send(new TextEncoder().encode(value));
      });
      terminalRef.current = terminal; fitRef.current = fit;
      if (typeof ResizeObserver !== "undefined") {
        resizeRef.current = new ResizeObserver(() => {
          fit.fit(); const socket = socketRef.current;
          if (socket?.readyState === WebSocket.OPEN) socket.send(`resize:${terminal.cols}x${terminal.rows}`);
        });
        resizeRef.current.observe(mountRef.current);
      }
      if (unlocked) void connect();
    });
    return () => { disposed = true; resizeRef.current?.disconnect(); terminalRef.current?.dispose(); terminalRef.current = null; };
  }, []);

  const disconnect = useCallback(() => {
    manualClose.current = true; socketRef.current?.close(1000, "用户断开"); socketRef.current = null;
    setState("closed"); setMessage("Shell 已结束，重新连接将创建新会话");
  }, []);

  const connect = useCallback(async () => {
    if (!unlocked) { onRequireUnlock(); return; }
    if (!terminalRef.current) return;
    socketRef.current?.close(); manualClose.current = false; setState("connecting"); setMessage("正在创建 PTY 会话");
    const terminal = terminalRef.current; terminal.clear();
    try {
      fitRef.current?.fit();
      const ticket = await api.terminalTicket(csrfToken, windowId, unlockToken);
      const socket = new WebSocket(terminalWebSocketUrl(ticket.ticket, terminal.cols, terminal.rows));
      socket.binaryType = "arraybuffer"; socketRef.current = socket;
      socket.onopen = () => { setState("connected"); setMessage("10 分钟无输入或输出将自动结束"); socket.send(`resize:${terminal.cols}x${terminal.rows}`); terminal.focus(); };
      socket.onmessage = (event) => {
        if (event.data instanceof ArrayBuffer) terminal.write(new Uint8Array(event.data));
        else if (typeof event.data === "string") terminal.write(event.data);
      };
      socket.onerror = () => { setState("error"); setMessage("终端连接发生错误"); };
      socket.onclose = () => { socketRef.current = null; setState("closed");
        setMessage(manualClose.current ? "Shell 已结束，重新连接将创建新会话" : "连接已结束，重新连接将创建新 Shell"); };
    } catch (reason) { setState("error"); setMessage(reason instanceof Error ? reason.message : "终端连接失败"); }
  }, [csrfToken, onRequireUnlock, unlockToken, unlocked, windowId]);

  useEffect(() => () => { manualClose.current = true; socketRef.current?.close(); }, []);

  return <div className="terminal-page">
    <header className="page-heading terminal-heading"><div><h1>命令行终端</h1></div>
      <div className={`terminal-state terminal-state--${state}`}><i />{stateText[state]}</div>
    </header>
    <div className="terminal-workspace">
      <section className="terminal-shell">
        <div className="terminal-toolbar"><div><TerminalSquare size={16} /><strong>本机 Shell</strong><span>{message}</span></div>
          <div>{state === "connected" ? <button type="button" onClick={disconnect}><CircleStop size={14} />结束会话</button>
            : <button type="button" aria-label="连接终端" onClick={() => void connect()}><Plug size={14} />连接终端</button>}
            {state !== "connected" && state !== "idle" && <button type="button" aria-label="重新连接" onClick={() => void connect()}><RefreshCw size={14} /></button>}</div>
        </div>
        <div className="terminal-canvas"><div className="terminal-mount" ref={mountRef} aria-label="Shell 终端" /></div>
      </section>
      <aside className="terminal-shortcuts"><header><strong>常用命令</strong><span>点击填入终端</span></header>
        <div>{shortcuts.map(([label, command]) => <button type="button" key={command} aria-label={`填入 ${command}`} disabled={state !== "connected"}
          onClick={() => { terminalRef.current?.paste(command); terminalRef.current?.focus(); }}><span>{label}</span><code>{command}</code></button>)}</div>
      </aside>
    </div>
  </div>;
}
