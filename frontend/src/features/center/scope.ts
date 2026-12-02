export type BrowserScope = {
  base: URL;
  nodeId: string | null;
  routerBase: string;
};
const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;
export function browserScope(
  baseURI = document.baseURI,
  href = window.location.href,
): BrowserScope {
  const base = new URL(baseURI);
  const current = new URL(href);
  const prefix = base.pathname.replace(/\/$/, "");
  const path = current.pathname.startsWith(prefix + "/")
    ? current.pathname.slice(prefix.length + 1).split("/")
    : [];
  const nodeId =
    current.origin === base.origin && path[0] === "nodes" && uuid.test(path[1])
      ? path[1]
      : null;
  return {
    base,
    nodeId,
    routerBase: nodeId ? prefix + "/nodes/" + nodeId : prefix || "/",
  };
}
export function serviceUrl(path: string, scope = browserScope()) {
  const relative = path.replace(/^\//, "");
  const center =
    relative.startsWith("api/auth/") || relative.startsWith("api/center/");
  return new URL(
    (scope.nodeId && !center ? "nodes/" + scope.nodeId + "/" : "") + relative,
    scope.base,
  ).href;
}
export function nodePage(id: string, path: string) {
  if (!uuid.test(id)) throw new Error("系统节点编号无效");
  return new URL(
    "nodes/" + id + "/" + path.replace(/^\//, ""),
    browserScope().base,
  ).href;
}
