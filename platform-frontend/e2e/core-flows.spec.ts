import { expect, test } from "@playwright/test";

const FUTURE_EXPIRE = new Date(Date.now() + 15 * 60 * 1000).toISOString();

function ok<T>(data: T) {
  return {
    status: 200,
    contentType: "application/json",
    body: JSON.stringify({ code: 200, message: "success", data }),
  };
}

test.describe("Wave E4 Core Flows & Session Security", () => {
  test("login keeps JWT out of localStorage, restores session via silent refresh on reload, and renders files", async ({
    page,
  }) => {
    let refreshCount = 0;

    await page.route("**/record-platform/api/v1/**", async (route) => {
      const url = new URL(route.request().url());
      const path = url.pathname;
      const method = route.request().method();

      if (path.endsWith("/auth/login") && method === "POST") {
        await route.fulfill({
          ...ok({
            username: "alice",
            role: "user",
            scope: "tenant",
            token: "short-lived-access-1",
            expire: FUTURE_EXPIRE,
          }),
          headers: {
            "Set-Cookie":
              "rp_refresh_token=opaque-e4-token-1; HttpOnly; SameSite=Lax; Path=/record-platform/api/v1/auth",
          },
        });
        return;
      }

      if (path.endsWith("/auth/tokens/refresh") && method === "POST") {
        refreshCount += 1;
        await route.fulfill({
          ...ok({
            token: `rotated-access-${refreshCount}`,
            expire: FUTURE_EXPIRE,
          }),
          headers: {
            "Set-Cookie": `rp_refresh_token=opaque-e4-token-${refreshCount + 1}; HttpOnly; SameSite=Lax; Path=/record-platform/api/v1/auth`,
          },
        });
        return;
      }

      if (path.endsWith("/users/info") && method === "GET") {
        await route.fulfill(
          ok({
            id: "100",
            username: "alice",
            nickname: "Alice Operator",
            email: "alice@example.com",
            role: "user",
            scope: "tenant",
            registerTime: "2026-01-01T00:00:00Z",
          }),
        );
        return;
      }

      if (path.endsWith("/files") && method === "GET") {
        await route.fulfill(
          ok({
            records: [
              {
                id: "file-e4-1",
                fileName: "evidence-report-e4.pdf",
                fileHash: "a".repeat(64),
                fileSize: 2048,
                contentType: "application/pdf",
                status: 1,
                createTime: "2026-06-01T10:00:00Z",
              },
            ],
            total: 1,
            size: 10,
            current: 1,
            pages: 1,
          }),
        );
        return;
      }

      if (path.endsWith("/files/stats") || path.endsWith("/files/quota")) {
        await route.fulfill(
          ok({
            totalFiles: 1,
            totalStorage: 2048,
            usedBytes: 2048,
            quotaBytes: 1024 * 1024 * 1024,
            fileCount: 1,
          }),
        );
        return;
      }

      if (path.includes("/unread-count") || path.includes("/pending-count")) {
        await route.fulfill(ok({ count: 0, unreadCount: 0 }));
        return;
      }

      if (
        path.endsWith("/announcements/latest") ||
        path.endsWith("/announcements")
      ) {
        await route.fulfill(
          ok({ records: [], total: 0, size: 10, current: 1, pages: 0 }),
        );
        return;
      }

      if (path.endsWith("/auth/tokens/sse")) {
        await route.fulfill(ok({ sseToken: "sse-mock", expiresIn: 30 }));
        return;
      }

      await route.fulfill(ok({}));
    });

    await page.goto("/login");
    await page.fill("#username", "alice");
    await page.fill("#password", "password123");
    await page.locator('button[type="submit"]').click();

    await page.waitForURL("**/dashboard");

    // XSS verification: access token must NOT be readable from localStorage or sessionStorage
    const storageTokens = await page.evaluate(() => ({
      localToken: localStorage.getItem("auth_token"),
      sessionToken: sessionStorage.getItem("auth_token"),
      scopeHint:
        localStorage.getItem("auth_scope") ??
        sessionStorage.getItem("auth_scope"),
    }));
    expect(storageTokens.localToken).toBeNull();
    expect(storageTokens.sessionToken).toBeNull();
    expect(storageTokens.scopeHint).toBe("tenant");

    // Reload wipes JS memory -> silent cookie refresh restores session seamlessly
    await page.reload();
    await expect.poll(() => refreshCount).toBeGreaterThanOrEqual(1);
    await page.waitForURL("**/dashboard");

    // Navigate to files view (TanStack Query + Paraglide heading)
    await page.goto("/files");
    await expect(page.getByRole("heading", { name: "文件管理" })).toBeVisible();
    await expect(page.getByText("evidence-report-e4.pdf")).toBeVisible();
  });

  test("renders public share route without authentication", async ({
    page,
  }) => {
    await page.route("**/record-platform/api/v1/**", async (route) => {
      const path = new URL(route.request().url()).pathname;
      if (path.endsWith("/shares/E4SHARE01/info")) {
        await route.fulfill(
          ok({
            shareCode: "E4SHARE01",
            shareType: 0,
            sharerName: "alice",
            fileCount: 1,
            expireTime: FUTURE_EXPIRE,
            accessCount: 3,
            status: 1,
          }),
        );
        return;
      }
      if (path.endsWith("/shares/E4SHARE01/files")) {
        await route.fulfill(
          ok([
            {
              id: "shared-1",
              fileName: "public-proof.zip",
              fileHash: "b".repeat(64),
              fileSize: 4096,
              contentType: "application/zip",
              status: 1,
              createTime: "2026-06-01T10:00:00Z",
            },
          ]),
        );
        return;
      }
      await route.fulfill(ok({}));
    });

    await page.goto("/share/E4SHARE01");
    await expect(page.getByText("public-proof.zip")).toBeVisible();
  });

  test("platform control plane login stays isolated on tenant 0 without localStorage JWT", async ({
    page,
  }) => {
    let observedLoginTenant: string | null = null;

    await page.route("**/record-platform/api/v1/**", async (route) => {
      const url = new URL(route.request().url());
      const path = url.pathname;
      const method = route.request().method();

      if (path.endsWith("/auth/login") && method === "POST") {
        observedLoginTenant = route.request().headers()["x-tenant-id"] ?? null;
        await route.fulfill(
          ok({
            username: "root-admin",
            role: "platform_admin",
            scope: "platform",
            token: "platform-short-jwt",
            expire: FUTURE_EXPIRE,
          }),
        );
        return;
      }

      if (path.endsWith("/platform/session")) {
        await route.fulfill(
          ok({
            actorId: "user-platform-admin",
            username: "root-admin",
            scope: "platform",
            systemTenantId: 0,
            capabilities: ["platform:overview:read", "platform:tenant:read"],
          }),
        );
        return;
      }

      if (path.endsWith("/platform/overview")) {
        await route.fulfill(
          ok({
            tenants: 3,
            activeTenants: 3,
            disabledTenants: 0,
            users: 12,
            activeUsers: 11,
            state: "AVAILABLE",
          }),
        );
        return;
      }

      await route.fulfill(ok({ records: [], total: 0 }));
    });

    await page.goto("/login?mode=platform");
    await page.fill("#username", "root-admin");
    await page.fill("#password", "supersecret");
    await page.locator('button[type="submit"]').click();

    await page.waitForURL("**/platform");
    expect(observedLoginTenant).toBe("0");

    const localToken = await page.evaluate(() =>
      localStorage.getItem("auth_token"),
    );
    expect(localToken).toBeNull();
  });
});
