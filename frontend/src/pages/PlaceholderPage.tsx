import { CircleDashed } from "lucide-react";

export function PlaceholderPage({ title }: { title: string }) {
  return (
    <div className="placeholder-page">
      <header className="page-heading"><div><h1>{title}</h1></div></header>
      <div className="placeholder-state"><CircleDashed size={22} /><strong>页面框架已就绪</strong><span>业务功能将在后续开发阶段接入</span></div>
    </div>
  );
}
