import { DownloadFeedback } from "./components/DownloadButton";
import React from "react";
import ReactDOM from "react-dom/client";
import { BrowserRouter } from "react-router-dom";
import { RootApp } from "./app/RootApp";
import "./styles/global.css";
import {browserScope} from "./features/center/scope";

const runtimeBasePath = browserScope().routerBase;

ReactDOM.createRoot(document.getElementById("root")!).render(
  <React.StrictMode>
    <BrowserRouter basename={runtimeBasePath === "/" ? undefined : runtimeBasePath} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
      <DownloadFeedback><RootApp /></DownloadFeedback>
    </BrowserRouter>
  </React.StrictMode>,
);
