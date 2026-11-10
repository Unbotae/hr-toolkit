import { useCallback, useEffect, useRef, useState } from "react";
import { api, SESSION_EXPIRED_EVENT, type BootstrapState } from "../api/client";
import { clearUnlockToken } from "./unlockSession";
import { LoginPage } from "../pages/LoginPage";
import { InitializationPage } from "../pages/InitializationPage";
import { App } from "./App";
import { CenterApp } from "./center/CenterApp";

type LoadState =
  | { kind: "loading" }
  | { kind: "error"; message: string }
  | { kind: "ready"; bootstrap: BootstrapState };

type RuntimeContext = {
  mode: "CENTER" | "NODE" | "LEGACY";
  initializationState: string;
};

export function RootApp() {
  const [state, setState] = useState<LoadState>({ kind: "loading" });
  const generation = useRef(0);
  // A loading/error render must not erase the last runtime verified by bootstrap.
  const verifiedRuntime = useRef<RuntimeContext | null>(null);
  const recheckingExpiredRuntime = useRef(false);

  const loadBootstrap = useCallback(async (anonymousOnly = false) => {
    const current = ++generation.current;
    setState({ kind: "loading" });
    try {
      const bootstrap = await api.bootstrap();
      if (current === generation.current) {
        if (bootstrap.runtimeRole !== undefined && bootstrap.runtimeRole !== "CENTER" && bootstrap.runtimeRole !== "NODE") {
          throw new Error("无法确认工作台，请重新连接");
        }
        verifiedRuntime.current = { mode: bootstrap.runtimeRole === undefined ? "LEGACY" : bootstrap.runtimeRole,
          initializationState: bootstrap.initializationState };
        setState({ kind: "ready", bootstrap: anonymousOnly ? { ...bootstrap, authenticated: false } : bootstrap });
      }
    } catch (error) {
      if (current === generation.current) setState({ kind: "error", message: error instanceof Error ? error.message : "工作台暂时无法连接" });
    }
  }, []);

  useEffect(() => {
    const expired = () => {
      clearUnlockToken();
      const context = verifiedRuntime.current;
      if (!context) {
        // Initial/loading expiry has no trusted mode. Re-read it before exposing recovery;
        // repeated expiry from that request must settle as an error, not a request loop.
        if (!recheckingExpiredRuntime.current) {
          recheckingExpiredRuntime.current = true;
          void loadBootstrap(true).finally(() => { recheckingExpiredRuntime.current = false; });
        }
        return;
      }
      ++generation.current;
      setState({ kind: "ready", bootstrap: { authenticated: false,
        initializationState: context.initializationState,
        runtimeRole: context.mode === "LEGACY" ? undefined : context.mode } });
    };
    window.addEventListener(SESSION_EXPIRED_EVENT, expired);
    void loadBootstrap();
    return () => { ++generation.current; window.removeEventListener(SESSION_EXPIRED_EVENT, expired); };
  }, [loadBootstrap]);

  if (state.kind === "loading") {
    return <div className="boot-screen" role="status"><span className="boot-spinner" />正在连接工作台</div>;
  }

  if (state.kind === "error") {
    return (
      <div className="boot-screen boot-error">
        <strong>无法连接工作台</strong>
        <span>{state.message}</span>
        <button type="button" onClick={() => void loadBootstrap()}>重新连接</button>
      </div>
    );
  }

  if (!state.bootstrap.authenticated) {
    return <LoginPage runtimeRole={verifiedRuntime.current?.mode} onAuthenticated={(bootstrap) => setState({ kind: "ready", bootstrap })} />;
  }

  if (state.bootstrap.runtimeRole === "CENTER") {
    return <CenterApp bootstrap={state.bootstrap} onRefresh={loadBootstrap} onLoggedOut={async () => { clearUnlockToken(); await loadBootstrap(); }} />;
  }

  if (state.bootstrap.runtimeRole) {
    return <div className="boot-screen" role="alert">此运行角色不提供业务工作区</div>;
  }

  if (state.bootstrap.initializationState !== "READY") {
    return <InitializationPage csrfToken={state.bootstrap.csrfToken ?? ""} onCompleted={() => void loadBootstrap()} />;
  }

  return <App csrfToken={state.bootstrap.csrfToken ?? ""} onLoggedOut={() => void loadBootstrap()} />;
}
