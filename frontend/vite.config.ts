import { defineConfig } from "vitest/config";
import react from "@vitejs/plugin-react";

import { regularBuild } from "./regularBuild";

export default defineConfig(({ mode }) => ({
  base: "./",
  plugins: mode === "regular" || mode === "maintenance" ? [react(), regularBuild(mode)] : [react()],
  build: mode === "regular" || mode === "maintenance" ? { outDir: `dist-${mode}` } : undefined,
  test: {
    environment: "jsdom",
    setupFiles: "./src/test/setup.ts",
    css: true,
    testTimeout: 15000,
  },
}));
