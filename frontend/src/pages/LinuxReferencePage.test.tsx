import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { LinuxReferencePage } from "./LinuxReferencePage";
import { linuxCommandCategories } from "./linux-reference-data";

describe("LinuxReferencePage", () => {
  afterEach(() => vi.restoreAllMocks());

  it("shows the operations categories and keeps simple commands free of examples", () => {
    render(<LinuxReferencePage />);

    expect(screen.getByRole("navigation", { name: "Linux 命令分类" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /系统身份/ })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /防火墙/ })).toBeInTheDocument();
    const whoami = screen.getByRole("row", { name: /当前用户 whoami/ });
    expect(within(whoami).queryByText("示例")).not.toBeInTheDocument();
    expect(linuxCommandCategories.flatMap((category) => category.commands).length).toBeGreaterThanOrEqual(80);
  });

  it("filters across categories and only shows a practical parameter example when needed", async () => {
    const user = userEvent.setup();
    render(<LinuxReferencePage />);

    await user.type(screen.getByRole("searchbox", { name: "搜索 Linux 命令" }), "firewall-cmd");

    expect(screen.getByText("firewall-cmd --list-ports")).toBeInTheDocument();
    expect(screen.getByText("firewall-cmd --add-port=<端口>/tcp --permanent")).toBeInTheDocument();
    expect(screen.getByText("firewall-cmd --add-port=8080/tcp --permanent")).toBeInTheDocument();
    expect(screen.queryByText("free -h")).not.toBeInTheDocument();
  });

  it("switches categories and copies the exact command", async () => {
    const user = userEvent.setup();
    render(<LinuxReferencePage />);
    const writeText = vi.spyOn(navigator.clipboard, "writeText").mockResolvedValue(undefined);

    await user.click(screen.getByRole("button", { name: /查找/ }));
    const commandRow = screen.getByRole("row", { name: /按名称查找 find/ });
    await user.click(within(commandRow).getByRole("button", { name: "复制命令" }));

    expect(writeText).toHaveBeenCalledWith("find <目录> -name '<文件名模式>'");
  });
});
