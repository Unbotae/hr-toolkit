import { defineConfig } from "vitest/config";
import react from "@vitejs/plugin-react";

export default defineConfig({
  base: "./",
  plugins: [react()],
  build: {
    // Keep the small login illustration in the initial bundle to avoid a late image request.
    assetsInlineLimit: (filePath) => filePath.endsWith("/workbench-square.webp") ? true : undefined,
  },
  test: {
    environment: "jsdom",
    setupFiles: "./src/test/setup.ts",
    css: true,
    testTimeout: 15000,
  },
});
