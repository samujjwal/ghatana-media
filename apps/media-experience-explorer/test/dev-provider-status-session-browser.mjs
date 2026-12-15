import assert from "node:assert/strict";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { chromium } from "playwright";
import { createServer } from "vite";
import { installTestOidc, signInWithConfiguredOidc, testOidcEnvironment } from "./oidc-browser-fixture.mjs";

test("a context response from a disconnected session cannot replace a newer provider panel", { timeout: 30_000 }, async (t) => {
  const appRoot = fileURLToPath(new URL("../", import.meta.url));
  const server = await createServer({ root: appRoot, server: { host: "127.0.0.1", port: 0, watch: null } });
  t.after(() => server.close());
  await server.listen();
  const { port } = server.httpServer.address();
  Object.assign(server.config.env, testOidcEnvironment(port));
  const browser = await chromium.launch({ headless: true });
  t.after(() => browser.close());
  const page = await browser.newPage();
  let token = "old-session";
  await installTestOidc(page, port, () => token);
  page.setDefaultTimeout(10_000);
  const pageErrors = [];
  page.on("pageerror", (error) => pageErrors.push(error.message));

  // Simulate a context response that can still be delivered after cancellation.
  await page.addInitScript(() => {
    const originalFetch = window.fetch.bind(window);
    window.fetch = async (input, init) => {
      if (!String(input).endsWith("/dev/v1/context")
        || new Headers(init?.headers).get("Authorization") !== "Bearer old-session") {
        return originalFetch(input, init);
      }
      const response = await originalFetch(input, { ...init, signal: undefined });
      const originalJson = response.json.bind(response);
      response.json = async () => {
        const result = await originalJson();
        setTimeout(() => { document.body.dataset.oldContextConsumed = "true"; }, 0);
        return result;
      };
      return response;
    };
  });
  const oldContextStarted = Promise.withResolvers();
  const releaseOldContext = Promise.withResolvers();
  const releasePendingCatalog = Promise.withResolvers();
  const catalogAuthorization = [];
  const checkedAt = new Date().toISOString();
  await page.route("**/dev/v1/context", async (route) => {
    if (route.request().headers().authorization === "Bearer old-session") {
      oldContextStarted.resolve();
      await releaseOldContext.promise;
    }
    await route.fulfill({ json: { scope: "DEV_ONLY" } });
  });
  await page.route("**/dev/v1/providers/catalog", async (route) => {
    catalogAuthorization.push(route.request().headers().authorization);
    if (catalogAuthorization.length === 3) {
      await releasePendingCatalog.promise;
      await route.abort("failed").catch(() => undefined);
      return;
    }
    await route.fulfill({ json: { schema: "media.dev.provider-catalog.v1", scope: "DEV_ONLY", checkedAt, cacheTtlSeconds: 30, providers: [{
      providerId: "ffmpeg", kind: "TRANSCODE", state: "DEGRADED", reason: "SIDECAR_HEALTH_TIMEOUT",
      lastCheckedAt: checkedAt, productionEligible: false,
    }] } });
  });

  try {
    await page.goto(`http://127.0.0.1:${port}/dev-provider-status.html`);
    const status = page.locator("#connection-status");
    await signInWithConfiguredOidc(page);
    await oldContextStarted.promise;
    await page.locator("#disconnect").click();
    await status.filter({ hasText: "Disconnected" }).waitFor();
    assert.deepEqual(catalogAuthorization, []);

    // Finish the old request while its document is still alive, before the PKCE redirect.
    releaseOldContext.resolve();
    await page.locator("body[data-old-context-consumed=true]").waitFor();
    assert.match(await status.textContent(), /^Disconnected/u);
    assert.deepEqual(catalogAuthorization, []);

    token = "new-session";
    await signInWithConfiguredOidc(page);
    const readiness = page.getByRole("table", { name: "Local provider readiness" });
    await readiness.getByText("FFmpeg render and encode").waitFor();
    assert.deepEqual(catalogAuthorization, ["Bearer new-session"]);
    await page.getByLabel("Live refresh").uncheck();

    assert.equal(await readiness.getByText("FFmpeg render and encode").count(), 1);
    assert.match(await status.textContent(), /^Connected to local DEV_ONLY host/u);
    const refreshed = page.waitForResponse("**/dev/v1/providers/catalog");
    await page.getByRole("button", { name: "Refresh now" }).click();
    assert.equal((await refreshed).status(), 200);
    assert.deepEqual(catalogAuthorization, ["Bearer new-session", "Bearer new-session"]);

    const refresh = page.getByRole("button", { name: "Refresh now" });
    await refresh.click();
    await page.locator("#provider-status[role=alert]").filter({ hasText: "which is stale" }).waitFor({ timeout: 8_000 });
    assert.equal(await refresh.isEnabled(), true);
    const recovered = page.waitForResponse("**/dev/v1/providers/catalog");
    await refresh.click();
    assert.equal((await recovered).status(), 200);
    await page.locator("#provider-status[role=status]").filter({ hasText: "Observed" }).waitFor();
    assert.deepEqual(catalogAuthorization, Array(4).fill("Bearer new-session"));
    assert.deepEqual(pageErrors, []);
  } finally {
    releaseOldContext.resolve();
    releasePendingCatalog.resolve();
  }
});
