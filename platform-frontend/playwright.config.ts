import path from "node:path";
import { fileURLToPath } from "node:url";
import { defineConfig } from "@playwright/test";

const frontendRoot = path.dirname(fileURLToPath(import.meta.url));
const testResults = path.resolve(frontendRoot, "output/playwright/core-flows");

export default defineConfig({
  testDir: path.resolve(frontendRoot, "e2e"),
  testMatch: "core-flows.spec.ts",
  outputDir: testResults,
  fullyParallel: false,
  workers: 1,
  timeout: 60 * 1000,
  expect: {
    timeout: 15 * 1000,
  },
  reporter: process.env.CI
    ? [["dot"], ["json", { outputFile: path.join(testResults, "report.json") }]]
    : [["list"]],
  use: {
    baseURL: "http://127.0.0.1:4173",
    serviceWorkers: "block",
    trace: "retain-on-failure",
  },
  projects: [
    {
      name: "chromium",
      use: {
        browserName: "chromium",
      },
    },
  ],
  webServer: {
    command: "pnpm exec vite preview --host 127.0.0.1 --port 4173",
    url: "http://127.0.0.1:4173/login",
    timeout: 120 * 1000,
    reuseExistingServer: !process.env.CI,
  },
});
