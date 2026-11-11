import { useCallback, useEffect, useRef, useState } from "react";
import { fetchBootstrap, SESSION_EXPIRED_EVENT, type BootstrapState } from "../api/client";
import { LoginPage } from "../pages/LoginPage";
import { CenterApp } from "./center/CenterApp";

type State = { kind: "loading" } | { kind: "error"; message: string } | { kind: "ready"; bootstrap: BootstrapState };

function centerBootstrap(bootstrap: BootstrapState, edition: "REGULAR" | "MAINTENANCE"): State {
  if (bootstrap.runtimeRole !== "CENTER" || bootstrap.runtimeEdition !== edition) {
    return { kind: "error", message: edition === "REGULAR" ? "当前实例不是常规中控" : "当前实例不是维护中控" };
  }
  return { kind: "ready", bootstrap };
}

export function RegularRootApp() {
  return <CenterRootApp edition="REGULAR" />;
}

export function CenterRootApp({ edition }: { edition: "REGULAR" | "MAINTENANCE" }) {
  const [state, setState] = useState<State>({ kind: "loading" });
  const generation = useRef(0);

  const loadBootstrap = useCallback(async () => {
    const current = ++generation.current;
    setState({ kind: "loading" });
    try {
      const bootstrap = await fetchBootstrap(false);
      if (current === generation.current) setState(centerBootstrap(bootstrap, edition));
    } catch (error) {
      if (current === generation.current) setState({ kind: "error", message: error instanceof Error ? error.message : "工作台暂时无法连接" });
    }
  }, [edition]);

  useEffect(() => {
    window.addEventListener(SESSION_EXPIRED_EVENT, loadBootstrap);
    void loadBootstrap();
    return () => {
      ++generation.current;
      window.removeEventListener(SESSION_EXPIRED_EVENT, loadBootstrap);
    };
  }, [loadBootstrap]);

  if (state.kind === "loading") {
    return <div className="boot-screen" role="status"><span className="boot-spinner" />正在连接工作台</div>;
  }
  if (state.kind === "error") {
    return <div className="boot-screen boot-error" role="alert">
      <strong>无法连接工作台</strong><span>{state.message}</span>
      <button type="button" onClick={() => void loadBootstrap()}>重新连接</button>
    </div>;
  }
  if (!state.bootstrap.authenticated) {
    return <LoginPage runtimeRole="CENTER" onAuthenticated={bootstrap => { ++generation.current; setState(centerBootstrap(bootstrap, edition)); }} />;
  }
  return <CenterApp bootstrap={state.bootstrap} onRefresh={loadBootstrap} onLoggedOut={loadBootstrap} />;
}
