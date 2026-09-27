import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";
import { RootApp } from "./RootApp";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve(new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  }));
}

describe("RootApp", () => {
  afterEach(() => vi.restoreAllMocks());

  it("shows login before exposing the console", async () => {
    vi.spyOn(window, "fetch").mockReturnValue(jsonResponse({ authenticated: false, initializationState: "UNINITIALIZED" }));

    render(<MemoryRouter future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><RootApp /></MemoryRouter>);

    expect(await screen.findByRole("heading", { name: "登录工作台" })).toBeInTheDocument();
    expect(screen.queryByText("资源使用情况")).not.toBeInTheDocument();
  });

  it("opens initialization and loads the real host snapshot after login", async () => {
    const fetchMock = vi.spyOn(window, "fetch")
      .mockReturnValueOnce(jsonResponse({ authenticated: false, initializationState: "UNINITIALIZED" }))
      .mockReturnValueOnce(jsonResponse({ authenticated: true, username: "admin", csrfToken: "csrf", initializationState: "UNINITIALIZED" }))
      .mockReturnValueOnce(jsonResponse({
        state: "UNINITIALIZED",
        project: { applicationName: null, middlewareType: null, databaseType: null, redisEnabled: false, interfaceEnabled: false },
        applicationConfig: {},
        paths: {
          uploadDirectory: "/work/uploads",
          backupDirectory: "/work/backups",
          packageDirectory: "/work/packages",
          injectionDirectory: "/work/packages/war-injected",
          workDirectoriesVerified: false,
          tomcatVerified: false,
        },
      }))
      .mockReturnValueOnce(jsonResponse({
        operatingSystem: "Rocky Linux",
        operatingSystemVersion: "8.10",
        architecture: "x86_64",
        hostname: "hr3",
        cpuCores: 8,
        memoryTotalBytes: 17179869184,
        memoryAvailableBytes: 9663676416,
        disks: [{ device: "/dev/vda1", mountPoint: "/", totalBytes: 107374182400, usableBytes: 42949672960 }],
      }));

    const user = userEvent.setup();
    render(<MemoryRouter future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><RootApp /></MemoryRouter>);
    await user.type(await screen.findByLabelText("用户名"), "admin");
    await user.type(screen.getByLabelText("密码"), "secret");
    await user.click(screen.getByRole("button", { name: "登录" }));

    expect(await screen.findByRole("heading", { name: "项目环境" })).toBeInTheDocument();
    expect(await screen.findByText("Rocky Linux 8.10")).toBeInTheDocument();
    expect(screen.getByText("x86_64")).toBeInTheDocument();
    expect(screen.getByText("8 核 / 16 GB")).toBeInTheDocument();
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(4));
  });

  it("enters the application when initialization is complete", async () => {
    vi.spyOn(window, "fetch").mockReturnValue(jsonResponse({
      authenticated: true,
      initializationState: "READY",
      username: "admin",
      csrfToken: "csrf",
    }));

    render(<MemoryRouter initialEntries={["/"]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}><RootApp /></MemoryRouter>);

    expect(await screen.findByRole("heading", { name: "资源使用" })).toBeInTheDocument();
  });
});
