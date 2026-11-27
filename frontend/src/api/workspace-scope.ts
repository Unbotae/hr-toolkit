export function nodeScope(): string {
  const basePath = new URL(document.baseURI).pathname.replace(/\/$/, "");
  const path = window.location.pathname;
  if (!path.startsWith(basePath + "/")) return "";
  return path.slice(basePath.length).match(/^\/nodes\/[0-9a-f-]{36}(?=\/|$)/)?.[0] ?? "";
}

export function centerHomeUrl(): string {
  return new URL(".", document.baseURI).href;
}

export function nodeWorkspaceUrl(id: string): string {
  return new URL(`nodes/${encodeURIComponent(id)}/`, document.baseURI).href;
}
