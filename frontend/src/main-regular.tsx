import React from "react";
import ReactDOM from "react-dom/client";
import { BrowserRouter } from "react-router-dom";
import { RegularRootApp } from "./app/RegularRootApp";
import "./styles/global.css";

const runtimeBasePath = new URL(document.baseURI).pathname.replace(/\/$/, "") || "/";

ReactDOM.createRoot(document.getElementById("root")!).render(
  <React.StrictMode>
    <BrowserRouter basename={runtimeBasePath === "/" ? undefined : runtimeBasePath} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
      <RegularRootApp />
    </BrowserRouter>
  </React.StrictMode>,
);
