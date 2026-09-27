import { useMemo, useState } from "react";
import { Check, Copy, Search, X } from "lucide-react";
import { linuxCommandCategories, type LinuxCommand } from "./linux-reference-data";
import "./linux-reference.css";

type VisibleCommand = LinuxCommand & { categoryId: string; categoryLabel: string };

export function LinuxReferencePage() {
  const [categoryId, setCategoryId] = useState(linuxCommandCategories[0].id);
  const [query, setQuery] = useState("");
  const [copied, setCopied] = useState<string | null>(null);
  const normalized = query.trim().toLowerCase();
  const commands = useMemo<VisibleCommand[]>(() => {
    const categories = normalized ? linuxCommandCategories : linuxCommandCategories.filter((category) => category.id === categoryId);
    return categories.flatMap((category) => category.commands
      .filter((command) => !normalized || [category.label, command.scene, command.command, command.description, command.example, command.keywords]
        .filter(Boolean).join(" ").toLowerCase().includes(normalized))
      .map((command) => ({ ...command, categoryId: category.id, categoryLabel: category.label })));
  }, [categoryId, normalized]);
  const activeCategory = linuxCommandCategories.find((category) => category.id === categoryId) ?? linuxCommandCategories[0];
  const copy = async (command: string) => {
    await navigator.clipboard.writeText(command);
    setCopied(command);
    window.setTimeout(() => setCopied((value) => value === command ? null : value), 1400);
  };

  return <section className="linux-reference-page" aria-label="Linux 语句速查">
    <header className="linux-reference-toolbar">
      <div className="linux-reference-search"><Search size={16} /><input type="search" aria-label="搜索 Linux 命令" placeholder="搜索命令、场景或说明" value={query} onChange={(event) => setQuery(event.target.value)} />{query && <button className="icon-button" aria-label="清空搜索" onClick={() => setQuery("")}><X size={15} /></button>}</div>
      <span>{normalized ? `找到 ${commands.length} 条` : `${activeCategory.label} · ${commands.length} 条`}</span>
    </header>
    <div className="linux-reference-body">
      <nav className="linux-reference-nav" aria-label="Linux 命令分类">
        {linuxCommandCategories.map((category) => <button key={category.id} className={!normalized && category.id === categoryId ? "is-active" : ""} aria-label={`${category.label} ${category.commands.length} 条`} onClick={() => { setCategoryId(category.id); setQuery(""); }}><span>{category.label}</span><b>{category.commands.length}</b></button>)}
      </nav>
      <div className="linux-command-panel">
        <div className="linux-command-head" role="row"><span>场景</span><span>命令</span><span>说明</span><span /></div>
        <div className="linux-command-list" role="table" aria-label="Linux 命令列表">
          {commands.length === 0 && <div className="linux-command-empty">未找到匹配命令</div>}
          {commands.map((command) => <div className="linux-command-row" role="row" key={`${command.categoryId}-${command.scene}-${command.command}`}>
            <div><strong>{command.scene}</strong>{normalized && <small>{command.categoryLabel}</small>}</div>
            <div className="linux-command-code"><code>{command.command}</code>{command.example && <div><span>示例</span><code>{command.example}</code></div>}</div>
            <p>{command.description}</p>
            <button className="icon-button" aria-label="复制命令" title="复制命令" onClick={() => void copy(command.command)}>{copied === command.command ? <Check size={15} /> : <Copy size={15} />}</button>
          </div>)}
        </div>
      </div>
    </div>
  </section>;
}
