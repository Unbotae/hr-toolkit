import { ACCOUNT_FEATURES, ACCOUNT_FEATURE_GROUPS, type AccountFeature, type AccountGrants, type AccountNode } from "./contracts";

export function grantsError(grants: AccountGrants): string | null {
  if (!grants.nodeIds.length) return "至少选择一个服务器节点";
  if (grants.nodeIds.some(id => !id.trim())) return "服务器节点标识无效，请刷新服务器清单";
  if (import.meta.env.MODE === "regular") return null;
  const issues: string[] = [];
  if (grants.features.some(key => key === "logs.cleanup.app" || key === "logs.cleanup.tomcat") && !grants.features.includes("logs.read")) {
    issues.push("日志清理需要日志查看");
  }
  if (grants.features.includes("db.restore.table") && !grants.features.includes("db.backup.mode")) {
    issues.push("单表还原需要数据库备份");
  }
  if ((import.meta.env.MODE === "maintenance" || import.meta.env.MODE === "test")
      && grants.features.includes("db.backup.delete") && !grants.features.includes("db.backup.mode")) {
    issues.push("删除备份文件需要数据库备份");
  }
  if (grants.features.includes("db.backup.download") && !grants.features.includes("db.backup.mode")) {
    issues.push("下载备份文件需要数据库备份");
  }
  if (grants.features.includes("db.backup.export") && !grants.features.includes("db.backup.mode")) {
    issues.push("一次性导出需要数据库备份");
  }
  return issues.length ? issues.join("；") : null;
}

export function AccountGrantFields({ nodes, value, onChange, availableFeatures }: {
  nodes: AccountNode[]; value: AccountGrants; onChange: (value: AccountGrants) => void;
  availableFeatures?: readonly AccountFeature[];
}) {
  const missingNodes = value.nodeIds.filter(id => !nodes.some(node => node.id === id));
  const allowed = ACCOUNT_FEATURES.filter(feature => !availableFeatures || availableFeatures.includes(feature.id));
  return <>
    <fieldset className="accounts-options">
      <legend>服务器范围（至少一项）</legend>
      {!nodes.length && <p>暂无可授权服务器</p>}
      <div className="accounts-option-grid">
        {[...nodes, ...missingNodes.map(id => ({ id, name: `不可用节点：${id}` }))].map(node =>
          <label key={node.id}><input type="checkbox" checked={value.nodeIds.includes(node.id)}
            onChange={event => onChange({ ...value, nodeIds: event.target.checked
              ? [...value.nodeIds, node.id] : value.nodeIds.filter(id => id !== node.id) })} /><span>{node.name}</span></label>)}
      </div>
    </fieldset>
    <fieldset className="accounts-options">
      <legend>业务功能</legend>
      <p>业务功能调整在该账号下次登录时生效；服务器范围调整立即生效。</p>
      <div className="accounts-module-grid">
        {ACCOUNT_FEATURE_GROUPS.filter(group => allowed.some(feature => group.features.includes(feature.id))).map(group => <fieldset key={group.label} className="accounts-feature-group">
          <legend>{group.label}</legend>
          <div className="accounts-option-grid">
        {allowed.filter(feature => group.features.includes(feature.id)).map(feature => <label key={feature.id}>
          <input type="checkbox" checked={value.features.includes(feature.id)}
            onChange={event => onChange({ ...value, features: event.target.checked
              ? [...value.features, feature.id] : value.features.filter(id => id !== feature.id) })} />
          <span>{feature.label}</span>
        </label>)}
          </div>
        </fieldset>)}
      </div>
    </fieldset>
  </>;
}
