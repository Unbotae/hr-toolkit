import { useEffect, useState } from "react";
import { api, SESSION_EXPIRED_EVENT, type BootstrapState } from "../api/client";
import { clearUnlockToken } from "./unlockSession";
import { LoginPage } from "../pages/LoginPage";
import { InitializationPage } from "../pages/InitializationPage";
import { Credentials } from "../features/center/Credentials";
import { CenterWorkbench } from "../features/center/CenterWorkbench";
import {browserScope} from "../features/center/scope";
import { App } from "./App";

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
        ? { kind: "ready", bootstrap: { ...current.bootstrap, authenticated: false, csrfToken: undefined } }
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
        {browserScope().nodeId && <a href={new URL("#/site/systems",browserScope().base).href}>返回现场工作台</a>}
      </div>
    );
  }

  const b=state.bootstrap;
  const scope=browserScope();
  const loggedOut=()=>{
    clearUnlockToken();
    setState({kind:"ready",bootstrap:{...b,authenticated:false,csrfToken:undefined}});
  };
  if(b.mode==="center" && b.initializationState==="UNINITIALIZED") return <Credentials setup onSaved={()=>void loadBootstrap()}/>;
  if (!state.bootstrap.authenticated) {
    return <LoginPage recoveryEnabled={!b.mode} onAuthenticated={(bootstrap) => scope.nodeId ? void loadBootstrap() : setState({ kind: "ready", bootstrap })} />;
  }

  if(b.mode==="center") return <CenterWorkbench bootstrap={b} onLoggedOut={loggedOut}/>;
  if (state.bootstrap.initializationState !== "READY") {
    return <><NodeReturn enabled={b.mode==="node"} name={b.nodeName}/><InitializationPage centerManaged={b.mode==="node"} csrfToken={state.bootstrap.csrfToken ?? ""} onCompleted={() => void loadBootstrap()} /></>;
  }

  return <App nodeHost={b.nodeHost} username={b.username} nodeName={b.mode==="node"?b.nodeName||"系统工作台":undefined} csrfToken={state.bootstrap.csrfToken ?? ""} onLoggedOut={loggedOut} />;
}

function NodeReturn({enabled,name}:{enabled:boolean;name?:string}){return enabled?<header className="center-top"><a href={new URL("#/site/systems",browserScope().base).href}>返回现场工作台</a><strong>{name}</strong></header>:null;}
