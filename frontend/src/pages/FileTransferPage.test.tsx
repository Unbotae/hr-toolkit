import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { api, type FileDirectory } from "../api/client";
import { FileTransferPage } from "./FileTransferPage";

const directory: FileDirectory = {
  path: "/app/hr3",
  parent: "/app",
  entries: [
    { name: "config", path: "/app/hr3/config", type: "DIRECTORY", sizeBytes: 0,
      modifiedAt: "2026-09-27T08:00:00Z", permissions: "rwxr-x---", readable: true, writable: true },
    { name: "application.yml", path: "/app/hr3/application.yml", type: "FILE", sizeBytes: 1280,
      modifiedAt: "2026-09-27T08:01:00Z", permissions: "rw-r-----", readable: true, writable: true },
  ],
};

describe("FileTransferPage", () => {
  afterEach(() => vi.restoreAllMocks());

  it("browses folders and previews a readable text file", async () => {
    vi.spyOn(api, "browseFiles").mockResolvedValue(directory);
    vi.spyOn(api, "previewFile").mockResolvedValue({ path: "/app/hr3/application.yml",
      fileName: "application.yml", sizeBytes: 1280, encoding: "UTF-8", content: "spring:\n  profiles: prod" });
    const user = userEvent.setup();
    render(<FileTransferPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);

    expect(await screen.findByText("application.yml")).toBeInTheDocument();
    expect(screen.getByDisplayValue("/app/hr3")).toBeInTheDocument();
    await user.dblClick(screen.getByText("application.yml"));
    expect(await screen.findByRole("dialog", { name: "预览 application.yml" })).toHaveTextContent("profiles: prod");
  });

  it("searches recursively and jumps to the containing folder", async () => {
    vi.spyOn(api, "browseFiles").mockResolvedValue(directory);
    vi.spyOn(api, "searchFiles").mockResolvedValue({ root: "/app/hr3", query: "error", recursive: true,
      truncated: false, errors: [], results: [{ name: "longshine.error.log", path: "/app/hr3/log/error/longshine.error.log",
        parent: "/app/hr3/log/error", type: "FILE", sizeBytes: 64, modifiedAt: "2026-09-27T08:02:00Z" }] });
    const user = userEvent.setup();
    render(<FileTransferPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);

    await screen.findByText("application.yml");
    await user.type(screen.getByPlaceholderText("搜索文件或目录"), "error");
    await user.click(screen.getByRole("button", { name: "搜索" }));
    await user.click(await screen.findByText("longshine.error.log"));
    expect(api.browseFiles).toHaveBeenLastCalledWith("/app/hr3/log/error");
  });

  it("renames and uploads one file through ordered chunks", async () => {
    vi.spyOn(api, "browseFiles").mockResolvedValue(directory);
    vi.spyOn(api, "renameFile").mockResolvedValue({ ...directory.entries[1], name: "application.bak",
      path: "/app/hr3/application.bak" });
    vi.spyOn(api, "beginFileUpload").mockResolvedValue({ id: "upload-1", fileName: "note.log", targetPath: "/app/hr3/note.log",
      totalBytes: 5, uploadedBytes: 0, state: "UPLOADING", message: "等待上传" });
    vi.spyOn(api, "appendFileUpload").mockResolvedValue({ id: "upload-1", fileName: "note.log", targetPath: "/app/hr3/note.log",
      totalBytes: 5, uploadedBytes: 5, state: "UPLOADING", message: "上传中" });
    vi.spyOn(api, "completeFileUpload").mockResolvedValue({ id: "upload-1", fileName: "note.log", targetPath: "/app/hr3/note.log",
      totalBytes: 5, uploadedBytes: 5, state: "COMPLETED", message: "上传完成" });
    const user = userEvent.setup();
    render(<FileTransferPage csrfToken="csrf" unlocked unlockToken="unlock" windowId="window-a" />);

    await user.click(await screen.findByText("application.yml"));
    await user.click(screen.getByRole("button", { name: "重命名" }));
    await user.clear(screen.getByLabelText("新名称"));
    await user.type(screen.getByLabelText("新名称"), "application.bak");
    await user.click(screen.getByRole("button", { name: "确认重命名" }));
    await waitFor(() => expect(api.renameFile).toHaveBeenCalled());

    const input = screen.getByLabelText("上传文件");
    await user.upload(input, new File(["hello"], "note.log", { type: "text/plain" }));
    await waitFor(() => expect(api.completeFileUpload).toHaveBeenCalledWith(
      "upload-1", "csrf", "window-a", "unlock"));
    expect(await screen.findByText("上传完成")).toBeInTheDocument();
  });
});
