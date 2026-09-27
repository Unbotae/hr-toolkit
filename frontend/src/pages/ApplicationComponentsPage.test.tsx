import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router-dom";
import { afterEach, describe, expect, it, vi } from "vitest";
import { api, type ApplicationComponents } from "../api/client";
import { ApplicationComponentsPage } from "./ApplicationComponentsPage";

function snapshot(overrides: Partial<ApplicationComponents> = {}): ApplicationComponents {
  return {
    collectedAt: "2026-09-26T10:00:00Z",
    verifiedAt: "2026-09-26T09:00:00Z",
    application: {
      name: "HR3", configPath: "/app/hr3/config/application.yml",
      frontendDirectory: "/app/hr3/webapp", logDirectory: "/app/hr3/log_path",
    },
    middleware: { type: "TOMCAT", home: "/app/hr3/tomcat", port: 8082, status: "RUNNING", error: null },
    database: {
      type: "DM", host: "127.0.0.1", port: 5236, database: "DM8", schema: "HJDMDEMO", username: "HJDMDEMO",
      status: "AVAILABLE", version: "DM Database Server 64 V8.1.3", error: null,
    },
    redis: { host: "127.0.0.1", port: 6381, database: 0, status: "AVAILABLE", version: "6.2.6", error: null },
    interfacePackage: null,
    nginxReferencePath: "/usr/local/nginx",
    ...overrides,
  };
}

function renderPage() {
  return render(
    <MemoryRouter initialEntries={["/server/components"]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
      <ApplicationComponentsPage csrfToken="csrf" />
    </MemoryRouter>,
  );
}

describe("ApplicationComponentsPage", () => {
  afterEach(() => vi.restoreAllMocks());

  it("shows the bound application and its configured component targets", async () => {
    vi.spyOn(api, "applicationComponents").mockResolvedValue(snapshot());
    renderPage();

    expect(await screen.findByText("HR3")).toBeInTheDocument();
    expect(screen.getByText("HJDMDEMO")).toBeInTheDocument();
    expect(screen.getByText("127.0.0.1:6381")).toBeInTheDocument();
    expect(screen.getByText("Tomcat")).toBeInTheDocument();
    expect(screen.getByText("运行中")).toBeInTheDocument();
    expect(screen.getByRole("tab", { name: "应用组件" })).toHaveAttribute("aria-selected", "true");
  });

  it("keeps available component facts when the database probe fails", async () => {
    vi.spyOn(api, "applicationComponents").mockResolvedValue(snapshot({
      database: { ...snapshot().database, status: "UNREACHABLE", version: null, error: "数据库连接超时" },
    }));
    renderPage();

    expect(await screen.findByText("数据库连接超时")).toBeInTheDocument();
    expect(screen.getByText("127.0.0.1:6381")).toBeInTheDocument();
    expect(screen.getByText("运行中")).toBeInTheDocument();
  });

  it("refreshes live statuses without keeping stale values", async () => {
    vi.spyOn(api, "applicationComponents").mockResolvedValue(snapshot());
    let resolveRefresh: (value: ApplicationComponents) => void = () => undefined;
    vi.spyOn(api, "refreshApplicationComponents").mockImplementation(() => new Promise((resolve) => { resolveRefresh = resolve; }));
    const user = userEvent.setup();
    renderPage();

    expect(await screen.findByText("DM Database Server 64 V8.1.3")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "刷新组件状态" }));
    expect(screen.queryByText("DM Database Server 64 V8.1.3")).not.toBeInTheDocument();
    expect(screen.getByText("正在检查组件状态")).toBeInTheDocument();

    resolveRefresh(snapshot({ database: { ...snapshot().database, version: "DM Database Server 64 V8.4" } }));
    expect(await screen.findByText("DM Database Server 64 V8.4")).toBeInTheDocument();
    await waitFor(() => expect(api.refreshApplicationComponents).toHaveBeenCalledWith("csrf"));
  });
});
