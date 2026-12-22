import { act, render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test, vi } from "vitest";
import { DownloadButton, DownloadFeedback } from "./DownloadButton";

test("keeps a single wait message until all pending downloads settle", async () => {
  const finish: Array<() => void> = [];
  const run = vi.fn(() => new Promise<void>(resolve => finish.push(resolve)));
  render(<DownloadFeedback><DownloadButton onClick={run}>下载日志</DownloadButton>
    <DownloadButton onClick={run}>下载程序包</DownloadButton></DownloadFeedback>);
  const [log, pkg] = screen.getAllByRole("button");
  await userEvent.click(log);
  await userEvent.click(log);
  await userEvent.click(pkg);
  expect(run).toHaveBeenCalledTimes(2);
  expect(screen.getByRole("status")).toHaveTextContent("请等待浏览器开始下载");
  await act(async () => finish[0]());
  expect(log).toBeEnabled();
  expect(pkg).toBeDisabled();
  expect(screen.getByRole("status")).toBeVisible();
  await act(async () => finish[1]());
  expect(screen.queryByRole("status")).toBeNull();
  expect(pkg).toBeEnabled();
});

test("immediate browser exports show a handoff instead of a pending message", async () => {
  render(<DownloadFeedback><DownloadButton onClick={() => {}}>下载日志</DownloadButton></DownloadFeedback>);
  await userEvent.click(screen.getByRole("button"));
  expect(screen.getByRole("status")).toHaveTextContent("请在浏览器下载列表中查看");
});
