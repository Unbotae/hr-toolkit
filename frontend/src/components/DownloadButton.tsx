import { createContext, useContext, useEffect, useRef, useState, type ButtonHTMLAttributes, type ReactNode } from "react";
import { Download, LoaderCircle } from "lucide-react";
import "./download-feedback.css";

export const downloadHint = "请等待浏览器开始下载，请勿重复点击";
const Feedback = createContext<(event: "start" | "end" | "sent") => void>(() => {});

// Keep the notice outside scrollable tables, menus and dialogs. A menu may
// unmount as soon as the user selects an export, while its request continues.
export function DownloadFeedback({ children }: { children: ReactNode }) {
  const [pending, setPending] = useState(0);
  const [sent, setSent] = useState(false);
  const timer = useRef<number>();
  useEffect(() => () => window.clearTimeout(timer.current), []);

  function notify(event: "start" | "end" | "sent") {
    if (event === "end") {
      setPending(count => count - 1);
      return;
    }
    window.clearTimeout(timer.current);
    setSent(event === "sent");
    if (event === "start") setPending(count => count + 1);
    else timer.current = window.setTimeout(() => setSent(false), 3000);
  }

  return <Feedback.Provider value={notify}>
    {children}
    {(pending > 0 || sent) && <div className="download-notice" role="status">
      {pending > 0 ? <><LoaderCircle size={16} className="download-spin" aria-hidden="true" />
        <span>正在准备文件，{downloadHint}</span></>
        : <><Download size={16} aria-hidden="true" />已请求下载，请在浏览器下载列表中查看</>}
    </div>}
  </Feedback.Provider>;
}

type DownloadProps = Omit<ButtonHTMLAttributes<HTMLButtonElement>, "onClick"> & {
  onClick: () => Promise<void> | void;
};

export function DownloadButton({ onClick, disabled, children, ...props }: DownloadProps) {
  const notify = useContext(Feedback);
  const [pending, setPending] = useState(false);
  async function start() {
    if (pending || disabled) return;
    const request = onClick();
    if (!request) {
      notify("sent");
      return;
    }
    setPending(true);
    notify("start");
    try {
      await request;
    } finally {
      setPending(false);
      notify("end");
    }
  }

  return <button type="button" {...props} disabled={disabled || pending} aria-busy={pending}
    title={pending ? downloadHint : props.title} onClick={start}>
    {pending && <LoaderCircle size={14} className="download-spin" aria-hidden="true" />}
    {children}
  </button>;
}
