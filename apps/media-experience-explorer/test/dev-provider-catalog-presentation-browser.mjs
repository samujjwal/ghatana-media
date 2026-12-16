import assert from "node:assert/strict";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { chromium } from "playwright";
import { createServer } from "vite";
import { installTestOidc, signInWithConfiguredOidc, testOidcEnvironment } from "./oidc-browser-fixture.mjs";
import { assertProviderCatalogPresentation } from "./provider-catalog-presentation.mjs";

test("catalog presentation follows each snapshot and clears on permission denial", { timeout: 40_000 }, async (t) => {
  const appRoot = fileURLToPath(new URL("../", import.meta.url));
  const server = await createServer({ root: appRoot, server: { host: "127.0.0.1", port: 0, watch: null } });
  t.after(() => server.close());
  await server.listen();
  const { port } = server.httpServer.address();
  Object.assign(server.config.env, testOidcEnvironment(port));
  const browser = await chromium.launch({ headless: true, executablePath: process.env.MEDIA_DEV_CHROMIUM_BINARY || undefined });
  t.after(() => browser.close());
  const page = await browser.newPage();
  page.setDefaultTimeout(10_000);
  await installTestOidc(page, port, "fixture-token");
  await page.route("**/dev/v1/context", (route) => route.fulfill({ json: { scope: "DEV_ONLY" } }));
  let denied = false;
  let available = true;
  await page.route("**/dev/v1/providers/catalog", (route) => {
    if (denied) return route.fulfill({ status: 403, json: { error: "forbidden" } });
    const checkedAt = new Date().toISOString();
    return route.fulfill({ json: {
      schema: "media.dev.provider-catalog.v1", scope: "DEV_ONLY", checkedAt, cacheTtlSeconds: 30,
      providers: [{
        providerId: "kokoro", kind: "SPEECH_SYNTHESIS", state: available ? "READY" : "UNAVAILABLE",
        reason: available ? "OK" : "WORKER_NOT_RUNNING", lastCheckedAt: checkedAt, productionEligible: true,
        ...(available ? { runtime: { artifactAdmission: "DEV_ONLY_ARTIFACT_IDENTITY_AND_LICENSE_ONLY",
          qualityQualification: "NOT_QUALIFIED", modelLoaded: true } } : {}),
      }],
    } });
  });
  await page.goto(`http://127.0.0.1:${port}/dev-provider-status.html`);
  await signInWithConfiguredOidc(page);
  await page.getByRole("table", { name: "Local provider readiness" }).waitFor();
  await page.getByLabel("Live refresh").uncheck();
  const ready = await assertProviderCatalogPresentation(page);
  assert.equal(ready.providers[0].state, "READY");
  available = false;
  const outage = await assertProviderCatalogPresentation(page);
  assert.equal(outage.providers[0].state, "UNAVAILABLE");

  denied = true;
  await page.getByRole("button", { name: "Refresh now" }).click();
  await page.locator("#provider-status[role=alert]").waitFor();
  assert.equal(await page.getByRole("table", { name: "Local provider readiness" }).count(), 0);
  assert.equal(await page.locator("details[data-provider-id]").count(), 0);

  denied = false;
  available = true;
  await page.getByRole("button", { name: "Refresh now" }).click();
  await page.getByRole("table", { name: "Local provider readiness" }).waitFor();
  await assertProviderCatalogPresentation(page);
});
