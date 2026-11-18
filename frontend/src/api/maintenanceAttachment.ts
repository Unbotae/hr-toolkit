export const bufferedDownloadLimit = 128 * 1024 * 1024;

type DownloadPicker = (options: { suggestedName: string }) => Promise<{ createWritable(): Promise<WritableStream<Uint8Array>> }>;

export async function chooseBackupDestination(size: number, name: string) {
  if (size <= bufferedDownloadLimit) return undefined;
  const picker = (window as Window & { showSaveFilePicker?: DownloadPicker }).showSaveFilePicker;
  if (!picker) throw new Error("大文件需要使用支持文件保存的浏览器，并通过 HTTPS 或本机地址打开工具箱");
  return picker.call(window, { suggestedName: name });
}

export async function saveMaintenanceAttachment(response: Response, size: number, filename: string,
  signal: AbortSignal, progress: (bytes: number) => void, destination?: Awaited<ReturnType<typeof chooseBackupDestination>>) {
  if (!response.body || response.headers.get("Content-Length") !== String(size)
      || response.headers.get("Content-Type") !== "application/octet-stream") throw new Error("下载响应无效，请重试");
  if (!destination && size > bufferedDownloadLimit) {
    await response.body.cancel().catch(() => {});
    throw Object.assign(new Error("文件较大，请通过 HTTPS 或本机地址打开工具箱后重新下载"), { code: "DOWNLOAD_TOO_LARGE" });
  }
  const reader = response.body.getReader();
  const blocks: ArrayBuffer[] = [];
  let writer: WritableStreamDefaultWriter<Uint8Array> | undefined;
  let bytes = 0;
  try {
    writer = destination ? (await destination.createWritable()).getWriter() : undefined;
    progress(0);
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      bytes += value.byteLength;
      if (bytes > size || signal.aborted) throw new Error("下载响应无效，请重试");
      if (writer) await writer.write(value);
      else blocks.push(value.slice().buffer);
      progress(bytes);
    }
    if (bytes !== size || signal.aborted) throw new Error("下载中断，请重新发起");
    if (writer) {
      await writer.close();
    } else {
      const url = URL.createObjectURL(new Blob(blocks, { type: "application/octet-stream" }));
      const link = document.createElement("a");
      link.href = url;
      link.download = filename;
      document.body.appendChild(link);
      link.click();
      link.remove();
      window.setTimeout(() => URL.revokeObjectURL(url), 30_000);
    }
  } catch (error) {
    await writer?.abort().catch(() => {});
    throw error;
  } finally {
    await reader.cancel().catch(() => {});
    reader.releaseLock();
    writer?.releaseLock();
  }
}
