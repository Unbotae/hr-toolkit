import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { InitializationPage } from "./InitializationPage";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve(new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  }));
}

const emptyDraft = {
  state: "UNINITIALIZED",
  project: {
    applicationName: null,
    middlewareType: null,
    databaseType: null,
    redisEnabled: false,
    interfaceEnabled: false,
  },
  applicationConfig: {},
  paths: {
    uploadDirectory: "/work/uploads",
    backupDirectory: "/work/backups",
    packageDirectory: "/work/packages",
    injectionDirectory: "/work/packages/war-injected",
    workDirectoriesVerified: false,
    tomcatVerified: false,
  },
};

const host = {
  operatingSystem: "Rocky Linux",
  operatingSystemVersion: "8.10",
  architecture: "x86_64",
  hostname: "hr3",
  cpuCores: 8,
  memoryTotalBytes: 17179869184,
  memoryAvailableBytes: 9663676416,
  disks: [],
};

describe("InitializationPage", () => {
  afterEach(() => vi.restoreAllMocks());

  it("saves the project environment and detects application configuration", async () => {
    const fetchMock = vi.spyOn(window, "fetch")
      .mockReturnValueOnce(jsonResponse(emptyDraft))
      .mockReturnValueOnce(jsonResponse(host))
      .mockReturnValueOnce(jsonResponse({
        ...emptyDraft,
        state: "DRAFT",
        project: {
          applicationName: "HR3",
          middlewareType: "TOMCAT",
          databaseType: "DM",
          redisEnabled: true,
          interfaceEnabled: false,
        },
      }))
      .mockReturnValueOnce(jsonResponse({
        databases: [{
          id: "database-1",
          type: "DM",
          host: "127.0.0.1",
          port: 5236,
          database: "HR3",
          username: "HR3",
          passwordConfigured: true,
          sourcePath: "spring.datasource",
        }],
        redis: {
          host: "127.0.0.1",
          port: 6381,
          database: 2,
          passwordConfigured: true,
          sourcePath: "spring.redis",
        },
        logDirectory: "/app/hr3/log_path",
        logSourcePath: "logging.file.path",
        configFingerprint: "abc",
      }));

    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf-token" />);

    expect(await screen.findByRole("heading", { name: "项目环境" })).toBeInTheDocument();
    expect(await screen.findByText("hr3")).toBeInTheDocument();
    await user.type(screen.getByLabelText("应用名称"), "HR3");
    await user.click(screen.getByRole("button", { name: "Tomcat" }));
    await user.click(screen.getByRole("button", { name: "达梦" }));
    await user.click(screen.getByRole("checkbox", { name: "使用 Redis" }));
    await user.click(screen.getByRole("button", { name: "保存并继续" }));

    expect(await screen.findByRole("heading", { name: "应用配置" })).toBeInTheDocument();
    await user.type(screen.getByLabelText("application.yml 路径"), "/app/hr3/config/application.yml");
    await user.click(screen.getByRole("button", { name: "识别配置" }));

    expect(await screen.findByText("127.0.0.1:5236")).toBeInTheDocument();
    expect(screen.getByText("127.0.0.1:6381 / DB 2")).toBeInTheDocument();
    expect(screen.getByText("/app/hr3/log_path")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(4);
    expect(fetchMock.mock.calls[2][1]).toMatchObject({
      method: "PUT",
      headers: expect.objectContaining({ "X-CSRF-Token": "csrf-token" }),
    });
  });

  it("validates dependencies and completes initialization from the security step", async () => {
    const readyDraft = {
      ...emptyDraft,
      state: "DRAFT",
      project: {
        applicationName: "HR3",
        middlewareType: "OTHER",
        databaseType: "DM",
        redisEnabled: true,
        interfaceEnabled: false,
      },
      applicationConfig: {
        path: "/app/hr3/config/application.yml",
        selectedDatabaseId: "database-1",
        databaseType: "DM",
        databaseHost: "127.0.0.1",
        databasePort: 5236,
        databaseName: "HR3",
        databaseUsername: "HR3",
        redisHost: "127.0.0.1",
        redisPort: 6381,
        redisDatabase: 2,
        logDirectory: "/app/hr3/log_path",
      },
      paths: { ...emptyDraft.paths, workDirectoriesVerified: true },
    };
    const onCompleted = vi.fn();
    const fetchMock = vi.spyOn(window, "fetch")
      .mockReturnValueOnce(jsonResponse(readyDraft))
      .mockReturnValueOnce(jsonResponse(host))
      .mockReturnValueOnce(jsonResponse({ ...readyDraft, state: "READY" }));

    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf-token" onCompleted={onCompleted} />);

    expect(await screen.findByRole("heading", { name: "安全设置" })).toBeInTheDocument();
    expect(screen.getByText("127.0.0.1:5236")).toBeInTheDocument();
    expect(screen.getByText("127.0.0.1:6381 / DB 2")).toBeInTheDocument();
    await user.type(screen.getByLabelText("二级密码"), "secondary-secret");
    await user.type(screen.getByLabelText("确认二级密码"), "secondary-secret");
    await user.type(screen.getByLabelText("安全问题"), "项目名称");
    await user.type(screen.getByLabelText("安全问题答案"), "HR3");
    await user.click(screen.getByRole("button", { name: "验证并启用" }));

    expect(onCompleted).toHaveBeenCalledOnce();
    expect(fetchMock.mock.calls[2][0]).toContain("api/init/complete");
    expect(fetchMock.mock.calls[2][1]).toMatchObject({
      method: "POST",
      headers: expect.objectContaining({ "X-CSRF-Token": "csrf-token" }),
    });
  });

  it("allows the log directory to be supplied when it was not declared in application.yml", async () => {
    vi.spyOn(window, "fetch")
      .mockReturnValueOnce(jsonResponse({
        ...emptyDraft,
        state: "DRAFT",
        project: {
          applicationName: "HR3",
          middlewareType: "OTHER",
          databaseType: "DM",
          redisEnabled: false,
          interfaceEnabled: false,
        },
        applicationConfig: {
          path: "/app/hr3/config/application.yml",
          selectedDatabaseId: "database-1",
          databaseType: "DM",
          databaseHost: "127.0.0.1",
          databasePort: 5236,
          databaseName: "HJDMDEMO",
          databaseUsername: "HJDMDEMO",
          logDirectory: null,
        },
      }))
      .mockReturnValueOnce(jsonResponse(host));

    const user = userEvent.setup();
    render(<InitializationPage csrfToken="csrf-token" />);

    expect(await screen.findByRole("heading", { name: "目录验证" })).toBeInTheDocument();
    const logDirectory = screen.getByLabelText("应用日志目录");
    expect(logDirectory).toHaveValue("");
    await user.type(logDirectory, "/app/hr3/log_path");
    expect(logDirectory).toHaveValue("/app/hr3/log_path");
  });
});
