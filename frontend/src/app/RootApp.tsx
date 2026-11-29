import { useEffect, useState } from "react";
import { api, SESSION_EXPIRED_EVENT, type BootstrapState } from "../api/client";
import { clearUnlockToken } from "./unlockSession";
import { LoginPage } from "../pages/LoginPage";
import { InitializationPage } from "../pages/InitializationPage";
import { App } from "./App";
import { CenterWorkspace } from "./CenterWorkspace";
import { centerHomeUrl, nodeScope } from "../api/workspace-scope";

type LoadState =
  | { kind: "loading" }
  | { kind: "error"; message: string }
  | { kind: "ready"; bootstrap: BootstrapState };

export function RootApp() {
  const [state, setState] = useState<LoadState>({ kind: "loading" });

  const loadBootstrap = async () => {
    setState({ kind: "loading" });
    try {
      setState({ kind: "ready", bootstrap: await api.bootstrap() });
    } catch (error) {
      setState({ kind: "error", message: error instanceof Error ? error.message : "工作台暂时无法连接" });
    }
  };

  useEffect(() => {
    const expired = () => {
      clearUnlockToken();
      setState((current) => current.kind === "ready" && current.bootstrap.authenticated
        ? { kind: "ready", bootstrap: { ...current.bootstrap, authenticated: false, username: undefined, csrfToken: undefined } }
        : current);
    };
    window.addEventListener(SESSION_EXPIRED_EVENT, expired);
    void loadBootstrap();
    return () => window.removeEventListener(SESSION_EXPIRED_EVENT, expired);
  }, []);

  if (state.kind === "loading") {
    return <div className="boot-screen" role="status"><span className="boot-spinner" />正在连接工作台</div>;
  }

  if (state.kind === "error") {
    return (
      <div className="boot-screen boot-error">
        <strong>无法连接工作台</strong>
        <span>{state.message}</span>
        <button type="button" onClick={() => void loadBootstrap()}>重新连接</button>
        {nodeScope() && <a href={centerHomeUrl()}>返回服务器清单</a>}
      </div>
    );
  }

  if (!state.bootstrap.authenticated) {
    return <LoginPage allowRecovery={!state.bootstrap.mode}
      onCenterSetup={state.bootstrap.mode === "center" && state.bootstrap.initializationState === "UNINITIALIZED"
        ? () => void loadBootstrap() : undefined}
      onAuthenticated={(bootstrap) => nodeScope() ? void loadBootstrap() : setState({ kind: "ready", bootstrap })} />;
  }

  if (state.bootstrap.mode === "center") {
    return <CenterWorkspace csrfToken={state.bootstrap.csrfToken ?? ""} username={state.bootstrap.username ?? ""}
      onLoggedOut={() => void loadBootstrap()} />;
  }

  if (state.bootstrap.initializationState !== "READY") {
    const node = state.bootstrap.mode === "node" ? state.bootstrap.nodeName : undefined;
    return <InitializationPage csrfToken={state.bootstrap.csrfToken ?? ""} onCompleted={() => void loadBootstrap()}
      node={node ? { name: node, home: centerHomeUrl() } : undefined} />;
  }

  return <App csrfToken={state.bootstrap.csrfToken ?? ""} onLoggedOut={() => void loadBootstrap()}
    node={state.bootstrap.mode === "node" ? {
      name: state.bootstrap.nodeName ?? "", home: centerHomeUrl(), operator: state.bootstrap.username ?? "",
    } : undefined} />;
}
