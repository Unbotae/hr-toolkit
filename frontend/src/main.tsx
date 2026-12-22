import { DownloadFeedback } from "./components/DownloadButton";
import React from "react";
import ReactDOM from "react-dom/client";
import { BrowserRouter } from "react-router-dom";
import { RootApp } from "./app/RootApp";
import { nodeScope } from "./api/workspace-scope";
import "./styles/global.css";

const runtimeBasePath = new URL(document.baseURI).pathname.replace(/\/$/, "") + nodeScope() || "/";

ReactDOM.createRoot(document.getElementById("root")!).render(
  <React.StrictMode>
    <BrowserRouter basename={runtimeBasePath === "/" ? undefined : runtimeBasePath} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
      <DownloadFeedback><RootApp /></DownloadFeedback>
    </BrowserRouter>
  </React.StrictMode>,
);
