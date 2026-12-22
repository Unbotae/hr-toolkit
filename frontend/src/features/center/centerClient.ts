import { fetchService } from "../../api/transport";
import {
  SESSION_EXPIRED_EVENT,
  type ExecutionRecordPage,
} from "../../api/client";
import { nodePage, serviceUrl } from "./scope";
export type CenterNode = {
  id: string;
  name: string;
  address: string;
  registered: boolean;
  online: boolean;
};
const post = (body: object, csrf?: string): RequestInit => ({
  method: "POST",
  headers: {
    "Content-Type": "application/json",
    ...(csrf ? { "X-CSRF-Token": csrf } : {}),
  },
  body: JSON.stringify(body),
});
async function call(url: string, options?: RequestInit) {
  const response = await fetchService(url, { credentials: "same-origin", ...options });
  if (!response.ok) {
    const body = await response.json().catch(() => null);
    if (response.status === 401 && body?.error?.code === "AUTH_REQUIRED")
      window.dispatchEvent(new Event(SESSION_EXPIRED_EVENT));
    throw new Error(
      body?.error?.message || "请求失败（HTTP " + response.status + "）",
    );
  }
  return response;
}
const center = (path: string) => serviceUrl("api/center/" + path);
export const centerApi = {
  setup: (body: {
    code: string;
    username: string;
    password: string;
    secondaryPassword: string;
  }) => call(center("setup"), post(body)),
  account: (body: Record<string, string>, csrf: string) =>
    call(center("account"), post(body, csrf)),
  nodes: async (): Promise<CenterNode[]> =>
    (await call(center("nodes"))).json(),
  issue: async (
    name: string,
    address: string,
    csrf: string,
  ): Promise<CenterNode> =>
    (await call(center("nodes/issue"), post({ name, address }, csrf))).json(),
  recover: async (id: string, csrf: string): Promise<CenterNode> =>
    (await call(center("nodes/recover"), post({ id }, csrf))).json(),
  installer: async (id: string, csrf: string, onProgress?: (received: number) => void) => {
    const blob = await (
      await call(center("nodes/installer"), post({ id }, csrf))
    ).blob(onProgress);
    const href = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = href;
    link.download = "hr-node-" + id + ".zip";
    link.click();
    window.setTimeout(() => URL.revokeObjectURL(href), 1000);
  },
  records: async (
    id: string,
    query: URLSearchParams,
  ): Promise<ExecutionRecordPage> =>
    (await call(nodePage(id, "api/records?" + query))).json(),
};
