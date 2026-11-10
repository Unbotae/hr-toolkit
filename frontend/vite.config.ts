import { defineConfig } from "vitest/config";
import react from "@vitejs/plugin-react";

import { regularBuild } from "./regularBuild";

export default defineConfig(({ mode }) => ({
  base: "./",
  plugins: mode === "regular" ? [react(), regularBuild()] : [react()],
  build: mode === "regular" ? { outDir: "dist-regular" } : undefined,
  test: {
    environment: "jsdom",
    setupFiles: "./src/test/setup.ts",
    css: true,
    testTimeout: 15000,
  },
}));
