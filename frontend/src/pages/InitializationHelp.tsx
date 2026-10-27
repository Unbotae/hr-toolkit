import { CircleHelp, FileText } from "lucide-react";
import { initializationHelp } from "./initializationContent";

export function InitializationHelp({ topic, applicationName, configPath }: { topic: string; applicationName: string; configPath: string }) {
  const info = initializationHelp[topic] ?? initializationHelp.BIND;
  return <aside className="init-help" aria-label="填写说明"><div className="init-help-title"><CircleHelp size={16} /><h2>填写说明</h2></div>
    <h3>{info.title}</h3>{info.paragraphs.map(paragraph => <p key={paragraph}>{paragraph}</p>)}
    {info.example && <code className="init-example">例：{info.example}</code>}
    {configPath && <div className="init-bound-info"><span><FileText size={14} />当前绑定</span><strong>{applicationName}</strong><code>{configPath}</code></div>}
  </aside>;
}
