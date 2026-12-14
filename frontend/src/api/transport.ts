export class ConnectionError extends Error {
  constructor() { super("无法连接工作台，请检查网络或主控连接后重试"); }
}

function isAborted(error: unknown) {
  return typeof error === "object" && error !== null && "name" in error && error.name === "AbortError";
}

function httpMessage(status: number, code?: string) {
  if (code === "INVALID_CSRF") return "请求校验失败，请刷新页面后重试";
  if (code === "AUTH_REQUIRED") return "登录已过期，请重新登录";
  if (status === 403) return "当前操作未获授权";
  if (status >= 500) return "服务暂时无法处理请求，请稍后重试";
  return "请求未完成，请检查操作条件后重试";
}

export async function fetchService(url: string, init: RequestInit) {
  let response: Response;
  try {
    response = await fetch(url, init);
  } catch (error) {
    if (isAborted(error)) throw new DOMException("请求已取消", "AbortError");
    throw new ConnectionError();
  }
  return {
    ok: response.ok, status: response.status, headers: response.headers,
    async json(protocolMessages: readonly string[] = []) {
      try {
        const data = await response.json();
        if (!response.ok && data?.error && typeof data.error === "object" &&
            !protocolMessages.includes(data.error.message) &&
            !/[\u3400-\u9fff]/.test(String(data.error.message ?? ""))) {
          data.error.message = httpMessage(response.status, data.error.code);
        }
        return data;
      } catch (error) {
        if (isAborted(error)) throw new DOMException("请求已取消", "AbortError");
        throw new Error("无法读取服务响应，请刷新页面后重试");
      }
    },
    async blob(onProgress?: (received: number, total?: number) => void) {
      try {
        if (!onProgress || !response.body) return await response.blob();
        const length = Number(response.headers.get("Content-Length"));
        const encoding = response.headers.get("Content-Encoding");
        const total = (!encoding || encoding === "identity") && Number.isSafeInteger(length) && length > 0 ? length : undefined;
        let received = 0;
        let lastUpdate = performance.now();
        onProgress(0, total);
        const body = response.body.pipeThrough(new TransformStream<Uint8Array, Uint8Array>({
          transform(chunk, controller) {
            received += chunk.byteLength;
            const now = performance.now();
            if (received === chunk.byteLength || now - lastUpdate >= 250) {
              lastUpdate = now;
              onProgress(received, total);
            }
            controller.enqueue(chunk);
          },
          flush() { onProgress(received, total); },
        }));
        return await new Response(body, { headers: { "Content-Type": response.headers.get("Content-Type") || "application/octet-stream" } }).blob();
      }
      catch (error) {
        if (isAborted(error)) throw new DOMException("请求已取消", "AbortError");
        throw new Error("下载中断，请检查连接后重试");
      }
    },
  };
}
