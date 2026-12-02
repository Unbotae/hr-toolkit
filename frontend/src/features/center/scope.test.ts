import { describe, it, expect } from "vitest";
import { browserScope, serviceUrl } from "./scope";
const id = "12c904c8-98a6-4ead-8f2f-685233e6de11";
const base = "https://localhost/现场/hr/";
describe("安装路径与节点归属", () => {
  it("刷新深层节点页面后 API 和路由都保留节点，登录和退出归主控", () => {
    const url = new URL(base + "nodes/" + id + "/database/relations");
    const scope = browserScope(base, url.href);
    expect(scope.nodeId).toBe(id);
    expect(scope.routerBase).toBe(new URL(base + "nodes/" + id).pathname);
    expect(serviceUrl("api/metrics", scope)).toBe(
      baseURI("nodes/" + id + "/api/metrics"),
    );
    expect(serviceUrl("api/auth/logout", scope)).toBe(
      baseURI("api/auth/logout"),
    );
  });
  it("中心和单机请求仍经过安装前缀", () => {
    expect(serviceUrl("api/bootstrap", browserScope(base, base))).toBe(
      baseURI("api/bootstrap"),
    );
  });
});
function baseURI(s: string) {
  return new URL(s, base).href;
}
