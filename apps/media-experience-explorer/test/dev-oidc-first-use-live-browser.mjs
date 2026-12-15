import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { execFile as execFileCallback, spawn } from "node:child_process";
import { delimiter, dirname, resolve } from "node:path";
import { promisify } from "node:util";
import { createInterface } from "node:readline";
import { constants as fsConstants } from "node:fs";
import { performance } from "node:perf_hooks";
import { access, readFile, realpath } from "node:fs/promises";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { formatDiagnosticError, redactDiagnosticText, registerDiagnosticSecret } from "./dev-oidc-diagnostics.mjs";

let fatalDiagnosticReported = false;
function reportFatalDiagnostic(error) {
  if (fatalDiagnosticReported) return;
  fatalDiagnosticReported = true;
  process.stderr.write(`Media DEV first-use browser journey failed:\n${formatDiagnosticError(error)}\n`);
  process.exitCode = 1;
}

// Install before configuration reads and child-process startup so initialization, Playwright,
// and assertion failures all pass through the same redaction boundary.
process.on("uncaughtException", reportFatalDiagnostic);
process.on("unhandledRejection", reportFatalDiagnostic);

const appRoot = fileURLToPath(new URL("../", import.meta.url));
const execFile = promisify(execFileCallback);
const proxyPort = positivePort(requiredEnv("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT"));
const oidcIssuer = requiredEnv("VITE_MEDIA_OIDC_ISSUER");
const oidcClientId = requiredEnv("VITE_MEDIA_OIDC_CLIENT_ID");
const testPassword = requiredEnv("MEDIA_J01_TEST_PASSWORD");
const pkceSoakDurationSeconds = Number(process.env.MEDIA_J01_PKCE_SOAK_DURATION_SECONDS ?? "0");
const pkceSoakTokenLifetimeSeconds = Number(process.env.MEDIA_J01_PKCE_TOKEN_LIFETIME_SECONDS ?? "3");
const pkceSoakMinExpiredReads = Number(process.env.MEDIA_J01_PKCE_SOAK_MIN_EXPIRED_READS ?? "0");
const pkceSoakOnly = process.env.MEDIA_J01_PKCE_SOAK_ONLY === "true";
const pkceSetupOnly = process.env.MEDIA_J01_PKCE_SETUP_ONLY === "true";
assert.ok(Number.isSafeInteger(pkceSoakDurationSeconds) && pkceSoakDurationSeconds >= 0,
  "MEDIA_J01_PKCE_SOAK_DURATION_SECONDS must be a non-negative integer");
assert.ok(Number.isSafeInteger(pkceSoakTokenLifetimeSeconds) && pkceSoakTokenLifetimeSeconds > 0,
  "MEDIA_J01_PKCE_TOKEN_LIFETIME_SECONDS must be a positive integer");
assert.ok(Number.isSafeInteger(pkceSoakMinExpiredReads) && pkceSoakMinExpiredReads >= 0,
  "MEDIA_J01_PKCE_SOAK_MIN_EXPIRED_READS must be a non-negative integer");
const pkceSoak = pkceSoakDurationSeconds > 0;
if (pkceSoak) assert.ok(pkceSoakMinExpiredReads > 0, "soak selectors need a minimum expiry-read count");
if (pkceSoakOnly) assert.ok(pkceSoak, "soak-only mode requires an opt-in soak selector");
const ownerUser = requiredEnv("MEDIA_J01_OWNER_USER");
const ownerTenant = requiredEnv("MEDIA_J01_OWNER_TENANT");
const otherTenantUser = requiredEnv("MEDIA_J01_OTHER_TENANT_USER");
const otherTenant = requiredEnv("MEDIA_J01_OTHER_TENANT");
const removedUser = requiredEnv("MEDIA_J01_REMOVED_USER");
const viteBinary = requiredEnv("MEDIA_DEV_VITE_BINARY");
const playwrightModule = requiredEnv("MEDIA_DEV_PLAYWRIGHT_MODULE");
const expectedViteVersion = requiredEnv("MEDIA_DEV_VITE_VERSION");
const expectedPlaywrightVersion = "1.63.0";
const expectedChromiumRevision = "1243";
const expectedChromiumVersion = "153.0.8010.12";
const vitePackageRoot = dirname(dirname(await realpath(viteBinary)));
const vitePackage = JSON.parse(await readFile(resolve(vitePackageRoot, "package.json"), "utf8"));
assert.equal(vitePackage.version, expectedViteVersion,
  `Vite version mismatch: expected ${expectedViteVersion}, found ${vitePackage.version}`);
const playwrightEntry = await realpath(playwrightModule);
const playwrightEntryRoot = dirname(playwrightEntry);
const playwrightEntryPackage = JSON.parse(await readFile(resolve(playwrightEntryRoot, "package.json"), "utf8"));
assert.equal(playwrightEntryPackage.version, expectedPlaywrightVersion,
  `Playwright runner must be ${expectedPlaywrightVersion}, found ${playwrightEntryPackage.version}`);
const playwrightRuntimeRoot = playwrightEntryPackage.name === "@playwright/test"
  ? resolve(playwrightEntryRoot, "node_modules/playwright")
  : playwrightEntryRoot;
const playwrightRuntime = JSON.parse(await readFile(resolve(playwrightRuntimeRoot, "package.json"), "utf8"));
const playwrightCoreRoot = resolve(playwrightRuntimeRoot, "../playwright-core");
const playwrightCore = JSON.parse(await readFile(resolve(playwrightCoreRoot, "package.json"), "utf8"));
const browserManifest = JSON.parse(await readFile(resolve(playwrightCoreRoot, "browsers.json"), "utf8"));
const pinnedChromium = browserManifest.browsers.find((browser) => browser.name === "chromium");
assert.equal(playwrightRuntime.version, expectedPlaywrightVersion);
assert.equal(playwrightCore.version, expectedPlaywrightVersion);
assert.equal(pinnedChromium?.revision, expectedChromiumRevision,
  `Chromium revision mismatch: expected ${expectedChromiumRevision}, found ${pinnedChromium?.revision}`);
assert.equal(pinnedChromium?.browserVersion, expectedChromiumVersion,
  `Chromium version mismatch: expected ${expectedChromiumVersion}, found ${pinnedChromium?.browserVersion}`);
const { chromium } = await import(playwrightModule);
const browserEvidence = await selectBrowserExecutable();

async function selectBrowserExecutable() {
  const pinnedPath = chromium.executablePath();
  try {
    await access(pinnedPath, fsConstants.X_OK);
    assert.ok(pinnedPath.includes(`chromium-${expectedChromiumRevision}/`),
      `Playwright must select Chromium revision ${expectedChromiumRevision}; found ${pinnedPath}`);
    const versionOutput = await execFile(pinnedPath, ["--version"]);
    assert.ok(versionOutput.stdout.includes(expectedChromiumVersion),
      `Pinned Chromium must be ${expectedChromiumVersion}; found ${versionOutput.stdout.trim()}`);
    return {
      kind: "PLAYWRIGHT_PINNED_CHROMIUM",
      executablePath: pinnedPath,
      browserVersion: expectedChromiumVersion,
      playwrightVersion: expectedPlaywrightVersion,
      chromiumRevision: expectedChromiumRevision,
    };
  } catch (error) {
    if (error?.code !== "ENOENT" && error?.code !== "ENOTDIR" && error?.code !== "EACCES") throw error;
  }

  for (const directory of (process.env.PATH ?? "").split(delimiter).filter(Boolean)) {
    for (const name of ["google-chrome", "google-chrome-stable"]) {
      const executablePath = resolve(directory, name);
      try {
        await access(executablePath, fsConstants.X_OK);
        const versionOutput = await execFile(executablePath, ["--version"]);
        const match = /\bGoogle Chrome(?: for Testing)?\s+(\d+(?:\.\d+){3})\b/u.exec(versionOutput.stdout);
        if (!match) continue;
        return {
          kind: "SYSTEM_GOOGLE_CHROME",
          executablePath,
          browserVersion: match[1],
          playwrightVersion: expectedPlaywrightVersion,
          expectedPinnedChromiumRevision: expectedChromiumRevision,
        };
      } catch (error) {
        if (error?.code !== "ENOENT" && error?.code !== "ENOTDIR" && error?.code !== "EACCES") throw error;
      }
    }
  }
  assert.fail(`Pinned Chromium ${expectedChromiumRevision} is absent and no installed Google Chrome is available`);
}

function requiredEnv(name) {
  const value = process.env[name]?.trim();
  if (!value) throw new Error(`${name} is required for the real Keycloak browser journey.`);
  return value;
}

function positivePort(value) {
  const port = Number(value);
  if (!Number.isSafeInteger(port) || port < 1 || port > 65535) {
    throw new Error("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT must be a valid TCP port.");
  }
  return port;
}

const jsonFrom = (locator) => locator.textContent().then((value) => JSON.parse(value ?? "null"));
const emit = (event) => process.stdout.write(`${JSON.stringify(event)}\n`);
const STOP_AFTER_SOAK = Symbol("stop after PKCE soak smoke");
const lines = createInterface({ input: process.stdin, crlfDelay: Infinity })[Symbol.asyncIterator]();
async function awaitLine(expected) {
  const { value, done } = await lines.next();
  assert.equal(done, false, `stdin closed while waiting for ${expected}`);
  assert.equal(value, expected);
}

/**
 * Real authorization-code + PKCE sign-in: the Explorer redirects to Keycloak, the test user types the TEST password
 * into Keycloak's own login form, and Keycloak redirects back with a code the Explorer exchanges for a token.
 */
async function signIn(page, baseUrl, username, password) {
  const diagnostics = pageDiagnostics(page);
  // The host's network can flap (Docker bridges coming and going aborts in-flight module loads with
  // ERR_NETWORK_CHANGED); that is infrastructure noise, not product behaviour, so reload the page a few times.
  const signInButton = page.getByRole("button", { name: "Sign in with configured identity provider" });
  let loaded = false;
  for (let attempt = 0; attempt < 4 && !loaded; attempt += 1) {
    await page.goto(`${baseUrl}/dev-project-timeline.html`);
    try { await signInButton.waitFor({ state: "visible", timeout: 10_000 }); loaded = true; } catch { /* reload */ }
  }
  if (!loaded) {
    const status = await page.locator("#status").textContent();
    throw new Error(redactDiagnosticText(`OIDC sign-in button unavailable; status=${status}; `
      + `diagnostics=${JSON.stringify(diagnostics)}`));
  }
  await signInButton.click();
  await page.waitForURL((url) => url.href.startsWith(oidcIssuer), { timeout: 30_000 });
  const authorize = new URL(page.url());
  assert.equal(authorize.searchParams.get("response_type"), "code");
  assert.equal(authorize.searchParams.get("code_challenge_method"), "S256");
  assert.ok((authorize.searchParams.get("code_challenge") ?? "").length >= 43, "PKCE challenge must be present");
  assert.equal(authorize.searchParams.get("client_id"), oidcClientId);
  await page.locator("input#username").fill(username);
  await page.locator("input#password").fill(password);
  await page.locator("#kc-login").click();
}

const diagnosticsByPage = new WeakMap();
function pageDiagnostics(page) {
  if (!diagnosticsByPage.has(page)) {
    const entries = [];
    page.on("console", (message) => entries.push(redactDiagnosticText(`${message.type()}: ${message.text()}`)));
    page.on("pageerror", (error) => entries.push(redactDiagnosticText(`pageerror: ${error.message}`)));
    page.on("requestfailed", (request) => entries.push(redactDiagnosticText(
      `requestfailed: ${request.url()} ${request.failure()?.errorText}`)));
    page.on("framenavigated", (frame) => registerSensitiveOidcUrl(frame.url()));
    diagnosticsByPage.set(page, entries);
  }
  return diagnosticsByPage.get(page);
}

function registerSensitiveOidcUrl(rawUrl) {
  try {
    const url = new URL(rawUrl);
    for (const [name, value] of url.searchParams) {
      if (/^(?:code|state|access_token|refresh_token|id_token|code_verifier|code_challenge)$/iu.test(name)) {
        registerDiagnosticSecret(value);
      }
    }
    for (const [name, value] of new URLSearchParams(url.hash.slice(1))) {
      if (/^(?:code|state|access_token|refresh_token|id_token|code_verifier|code_challenge)$/iu.test(name)) {
        registerDiagnosticSecret(value);
      }
    }
  } catch { /* malformed browser URLs are stripped by the diagnostic sanitizer */ }
}
/** Waits for visible text and, on failure, reports what the page and browser saw. */
async function expectText(page, text, options) {
  try { await page.getByText(text, options).first().waitFor({ timeout: 30_000 }); }
  catch (error) {
    const status = await page.locator("#status").textContent();
    throw new Error(redactDiagnosticText(`Timed out waiting for ${text}; url=${page.url()}; `
      + `status=${status}; diagnostics=${JSON.stringify(pageDiagnostics(page))}`));
  }
}

const vitePort = positivePort(requiredEnv("MEDIA_J01_EXPLORER_PORT"));
const viteEnvironment = {
  ...process.env,
  MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT: String(proxyPort),
  VITE_MEDIA_OIDC_ISSUER: oidcIssuer,
  VITE_MEDIA_OIDC_CLIENT_ID: oidcClientId,
};
delete viteEnvironment.MEDIA_J01_TEST_PASSWORD;
const viteProcess = spawn(process.execPath, [viteBinary, "--config", "vite.config.mjs", "--host", "127.0.0.1", "--port", String(vitePort), "--strictPort"], {
  cwd: appRoot,
  env: viteEnvironment,
  stdio: ["ignore", "pipe", "pipe"],
});
let viteOutput = "";
viteProcess.stdout.setEncoding("utf8").on("data", (chunk) => { viteOutput += chunk; });
viteProcess.stderr.setEncoding("utf8").on("data", (chunk) => { viteOutput += chunk; });

function safeApiPath(rawUrl) {
  return new URL(rawUrl).pathname.replace(
    /\/(projects|revisions|timelines|uploads|jobs|artifacts|workspaces)\/[^/]+(?=\/|$)/gu,
    "/$1/:id",
  );
}

function recentViteDiagnostics() {
  const lines = viteOutput.split(/\r?\n/u)
    .filter((line) => /\b(error|warn|warning|failed|failure|proxy|hmr)\b|\[vite\]|vite v/iu.test(line))
    .slice(-16)
    .map((line) => redactDiagnosticText(line).slice(0, 500));
  return lines.length > 0 ? lines.join("\n") : "(no relevant Vite output captured)";
}

function observe(page) {
  pageDiagnostics(page);
  const seen = { pageErrors: [], apiRequests: [], apiResponses: [], oidcTokenEvents: [] };
  page.on("pageerror", (error) => seen.pageErrors.push(error.message));
  page.on("request", (request) => {
    if (request.url().includes("/dev/v1/")) {
      const authorization = request.headers().authorization ?? "";
      const bearer = authorization.startsWith("Bearer ") ? authorization.slice("Bearer ".length) : "";
      if (bearer) registerDiagnosticSecret(bearer);
      seen.apiRequests.push({ method: request.method(), url: request.url(), body: request.postData(),
        authorizationPresent: Boolean(bearer),
        ...(bearer ? { authorizationTokenDigest: createHash("sha256").update(bearer).digest("hex") } : {}),
        observedAt: Date.now() });
    }
  });
  page.on("response", async (response) => {
    if (new URL(response.url()).pathname.endsWith("/protocol/openid-connect/token")) {
      const requestForm = new URLSearchParams(response.request().postData() ?? "");
      for (const name of ["code", "state", "code_verifier", "refresh_token"]) {
        registerDiagnosticSecret(requestForm.get(name));
      }
      const grantType = requestForm.get("grant_type") ?? "unknown";
      let tokenResponse;
      try { tokenResponse = await response.json(); } catch { tokenResponse = null; }
      if (tokenResponse && typeof tokenResponse.access_token === "string") {
        for (const name of ["access_token", "refresh_token", "id_token"]) {
          registerDiagnosticSecret(tokenResponse[name]);
        }
        seen.oidcTokenEvents.push({
          sequence: seen.oidcTokenEvents.length + 1,
          grantType,
          accessTokenDigest: createHash("sha256").update(tokenResponse.access_token).digest("hex"),
          refreshTokenSentDigest: grantType === "refresh_token"
            ? createHash("sha256").update(new URLSearchParams(response.request().postData() ?? "").get("refresh_token") ?? "").digest("hex")
            : null,
          refreshTokenReturnedDigest: typeof tokenResponse.refresh_token === "string"
            ? createHash("sha256").update(tokenResponse.refresh_token).digest("hex") : null,
          expiresInSeconds: tokenResponse.expires_in,
          observedAt: Date.now(),
        });
      }
    }
    if (response.url().includes("/dev/v1/")) {
      let text = "";
      try { text = await response.text(); } catch { /* body unavailable */ }
      seen.apiResponses.push({ method: response.request().method(), status: response.status(), url: response.url(), text });
    }
  });
  return seen;
}

async function waitForOidcTokenEvent(seen, predicate, description) {
  const deadline = Date.now() + 10_000;
  while (Date.now() < deadline) {
    const match = seen.oidcTokenEvents.find(predicate);
    if (match) return match;
    await delay(20);
  }
  throw new Error(`Timed out waiting for ${description}; token events=${JSON.stringify(seen.oidcTokenEvents)}`);
}

async function assertExpiredPkceTokenWasRenewedForMediaRead(
  page, seen, label, baselineToken = null, { maxLifetimeSeconds = 5 } = {}) {
  const baseline = baselineToken ?? seen.oidcTokenEvents.at(-1);
  assert.ok(baseline, `${label}: the real PKCE token response must be observed`);
  assert.equal(typeof baseline.expiresInSeconds, "number");
  assert.ok(baseline.expiresInSeconds > 0 && baseline.expiresInSeconds <= maxLifetimeSeconds,
    `${label}: the isolated Keycloak PKCE token must be no longer than ${maxLifetimeSeconds} seconds`);
  assert.ok(baseline.refreshTokenReturnedDigest, `${label}: Keycloak must issue a refresh token`);
  const expiredAt = baseline.observedAt + baseline.expiresInSeconds * 1000;
  await delay(Math.max(0, expiredAt - Date.now() + 250));

  let listResponse;
  try {
    const listResponsePromise = page.waitForResponse((response) => {
      const url = new URL(response.url());
      return response.request().method() === "GET" && url.pathname === "/dev/v1/projects";
    }, { timeout: 15_000 });
    const refreshClickPromise = page.getByRole("button", { name: "Refresh project list", exact: true }).click();
    // Attach rejection handlers to both Playwright operations immediately. If the
    // response wait expires while click() is still pending, the catch below must
    // receive it instead of Node treating it as an unhandled rejection.
    [listResponse] = await Promise.all([listResponsePromise, refreshClickPromise]);
  } catch (error) {
    const recentRequests = seen.apiRequests.slice(-10).map((request) => ({
      method: request.method,
      path: safeApiPath(request.url),
      observedAt: request.observedAt,
      authorizationPresent: request.authorizationPresent,
      authorizationTokenDigest: request.authorizationTokenDigest,
    }));
    const recentResponses = seen.apiResponses.slice(-12).map((response) => ({
      method: response.method,
      path: safeApiPath(response.url),
      status: response.status,
    }));
    const diagnosticText = async (selector) => {
      try { return await page.locator(selector).textContent(); } catch { return null; }
    };
    const refreshEnabled = await page.getByRole("button", { name: "Refresh project list", exact: true })
      .isEnabled().catch(() => null);
    const [status, projectListStatus] = await Promise.all([
      diagnosticText("#status"),
      diagnosticText("#project-list-status"),
    ]);
    const pageUrl = new URL(page.url());
    throw new Error(`${label}: no authenticated project-list response after expiry; `
      + `cause=${redactDiagnosticText(error instanceof Error ? `${error.name}: ${error.message}` : String(error))}; `
      + `page=${pageUrl.origin}${pageUrl.pathname}; refreshEnabled=${refreshEnabled}; `
      + `status=${JSON.stringify(redactDiagnosticText(status))}; `
      + `projectListStatus=${JSON.stringify(redactDiagnosticText(projectListStatus))}; `
      + `tokenEvents=${JSON.stringify(seen.oidcTokenEvents.slice(-8))}; `
      + `recentApiRequests=${JSON.stringify(recentRequests)}; `
      + `recentApiResponses=${JSON.stringify(recentResponses)}; `
      + `pageErrors=${JSON.stringify(seen.pageErrors.slice(-12).map(redactDiagnosticText))}; `
      + `pageDiagnostics=${JSON.stringify(pageDiagnostics(page).slice(-12).map(redactDiagnosticText))}; `
      + `viteDiagnostics=${JSON.stringify(recentViteDiagnostics())}`);
  }
  assert.equal(listResponse.status(), 200, `${label}: authenticated project-list read after token expiry`);
  const request = seen.apiRequests.slice().reverse().find((entry) => {
    const url = new URL(entry.url);
    return entry.method === "GET" && url.pathname === "/dev/v1/projects" && entry.observedAt > expiredAt;
  });
  assert.ok(request?.authorizationPresent && /^[0-9a-f]{64}$/u.test(request.authorizationTokenDigest ?? ""),
    `${label}: post-expiry Media read must use a bearer token, retained only as a digest`);
  assert.notEqual(request.authorizationTokenDigest, baseline.accessTokenDigest,
    `${label}: post-expiry Media read must not use the expired access token`);
  const renewed = await waitForOidcTokenEvent(seen, (event) => event.grantType === "refresh_token"
    && event.accessTokenDigest === request.authorizationTokenDigest,
  `${label} real refresh-token grant for the post-expiry Media read`);
  assert.notEqual(renewed.accessTokenDigest, baseline.accessTokenDigest);
  let latestRefreshTokenDigest = baseline.refreshTokenReturnedDigest;
  let refreshGrantCount = 0;
  let targetGrant;
  for (const event of seen.oidcTokenEvents
    .filter((item) => item.sequence > baseline.sequence && item.grantType === "refresh_token")
    .sort((left, right) => left.sequence - right.sequence)) {
    assert.equal(event.refreshTokenSentDigest, latestRefreshTokenDigest,
      `${label}: each refresh grant must use the latest Keycloak-issued refresh token`);
    assert.ok(event.refreshTokenReturnedDigest, `${label}: Keycloak must return a refresh token`);
    assert.notEqual(event.refreshTokenReturnedDigest, event.refreshTokenSentDigest,
      `${label}: Keycloak TEST realm must rotate refresh tokens`);
    latestRefreshTokenDigest = event.refreshTokenReturnedDigest;
    refreshGrantCount += 1;
    if (event.sequence === renewed.sequence) targetGrant = event;
  }
  assert.ok(refreshGrantCount > 0, `${label}: at least one real refresh-token grant must follow the baseline`);
  assert.equal(targetGrant?.accessTokenDigest, request.authorizationTokenDigest,
    `${label}: the post-expiry Media request must use the access token from the observed refresh chain`);
  const priorRefresh = seen.oidcTokenEvents.filter((event) => event.sequence < renewed.sequence).at(-1);
  assert.ok(priorRefresh?.refreshTokenReturnedDigest, `${label}: prior refresh-token digest is available`);
  assert.equal(renewed.refreshTokenSentDigest, priorRefresh.refreshTokenReturnedDigest,
    `${label}: refresh grant must use the previous response's rotated refresh token`);
  assert.ok(renewed.refreshTokenReturnedDigest);
  assert.notEqual(renewed.refreshTokenReturnedDigest, renewed.refreshTokenSentDigest,
    `${label}: Keycloak TEST realm must rotate the single-use refresh token`);

  return {
    label,
    grantType: renewed.grantType,
    expiredBeforeRead: request.observedAt > expiredAt,
    mediaReadStatus: listResponse.status(),
    accessTokenLifetimeSeconds: baseline.expiresInSeconds,
    baselineAccessTokenDigest: baseline.accessTokenDigest,
    renewedAccessTokenDigest: renewed.accessTokenDigest,
    priorRefreshTokenDigest: priorRefresh.refreshTokenReturnedDigest,
    refreshTokenSentDigest: renewed.refreshTokenSentDigest,
    refreshTokenReturnedDigest: renewed.refreshTokenReturnedDigest,
    refreshTokenRotationObserved: refreshGrantCount > 0,
    refreshGrantCount,
  };
}

async function runPkceRenewalSoak(page, seen) {
  const startedAt = performance.now();
  const durationMs = pkceSoakDurationSeconds * 1000 + 5_000;
  const midpointMs = durationMs / 2;
  const deadline = startedAt + durationMs;
  let baseline = seen.oidcTokenEvents.at(-1);
  assert.ok(seen.oidcTokenEvents.some((event) => event.grantType === "authorization_code"),
    "the bounded soak must retain the real browser PKCE session from its authorization-code grant");
  assert.equal(baseline.expiresInSeconds, pkceSoakTokenLifetimeSeconds,
    "the isolated soak client must issue its configured short-lived access token");
  emit({ event: "pkce-soak-start", durationMs: pkceSoakDurationSeconds * 1000 });
  let expiredReadCount = 0;
  let refreshTokenRotationCount = 0;
  let midpointRestartVerified = false;
  let postRestartReadVerified = false;
  let postRestartEvidence = null;

  while (performance.now() < deadline || expiredReadCount < pkceSoakMinExpiredReads
      || !midpointRestartVerified || !postRestartReadVerified) {
    if (expiredReadCount >= pkceSoakMinExpiredReads && midpointRestartVerified && postRestartReadVerified
        && performance.now() < deadline) {
      await delay(deadline - performance.now());
      continue;
    }
    const evidence = await assertExpiredPkceTokenWasRenewedForMediaRead(
      page, seen, `PKCE soak expiry ${expiredReadCount + 1}`, baseline,
      { maxLifetimeSeconds: pkceSoakTokenLifetimeSeconds });
    assert.equal(evidence.accessTokenLifetimeSeconds, pkceSoakTokenLifetimeSeconds,
      "each actual PKCE refresh must retain the configured short access-token lifetime");
    expiredReadCount += 1;
    refreshTokenRotationCount += evidence.refreshGrantCount;
    baseline = seen.oidcTokenEvents.find((event) => event.accessTokenDigest === evidence.renewedAccessTokenDigest);
    assert.ok(baseline, "the next expiry checkpoint must continue from the actual rotated access token");

    const elapsedMs = performance.now() - startedAt;
    if (!midpointRestartVerified && elapsedMs >= midpointMs) {
      emit({ event: "pkce-soak-midpoint", elapsedMs, expiredReadCount, refreshTokenRotationCount });
      await awaitLine("pkce-soak-runtime-restarted");
      midpointRestartVerified = true;
    } else if (midpointRestartVerified && !postRestartReadVerified) {
      postRestartEvidence = evidence;
      emit({ event: "pkce-soak-post-restart", elapsedMs, evidence });
      await awaitLine("pkce-soak-post-restart-verified");
      postRestartReadVerified = true;
    }
  }

  if (performance.now() < deadline) await delay(deadline - performance.now());
  assert.ok(performance.now() - startedAt >= durationMs, "the soak must run for its full monotonic duration");
  assert.ok(expiredReadCount >= pkceSoakMinExpiredReads,
    "the required number of actual access-token expiries needs authenticated Media reads");
  assert.ok(midpointRestartVerified, "the Media launcher must restart at the 12-hour checkpoint");
  assert.ok(postRestartReadVerified && postRestartEvidence,
    "the post-restart session must renew and read after a later access-token expiry");
  assert.ok(refreshTokenRotationCount >= expiredReadCount,
    "each expiry checkpoint must exercise a chained single-use refresh-token rotation");
  return {
    durationMs: performance.now() - startedAt,
    expiredReadCount,
    refreshTokenRotationCount,
    postRestartReadVerified,
    postRestartEvidence,
  };
}

let browser;
try {
  const baseUrl = `http://127.0.0.1:${vitePort}`;
  let ready = false;
  for (let attempt = 0; attempt < 80; attempt += 1) {
    if (viteProcess.exitCode !== null) throw new Error(`Vite exited before ready:\n${viteOutput}`);
    try {
      const response = await fetch(`${baseUrl}/dev-project-timeline.html`);
      if (response.ok) { ready = true; break; }
    } catch { /* Vite is still starting. */ }
    await delay(250);
  }
  assert.equal(ready, true, `Vite did not serve the actual Explorer page:\n${viteOutput}`);

  browser = await chromium.launch({ headless: true, executablePath: browserEvidence.executablePath });

  // ---- A first-time user of tenant A signs in through Keycloak ----
  const ownerContext = await browser.newContext();
  const page = await ownerContext.newPage();
  const seen = observe(page);
  await signIn(page, baseUrl, ownerUser, testPassword);
  await expectText(page, ownerTenant, { exact: true });
  await page.getByText(/^oidc:/u).waitFor();
  const principal = (await page.locator("#context-fields").getByText(/^oidc:/u).textContent()).trim();
  const workspaceId = (await page.locator("#context-fields div").filter({ hasText: "Workspace ID" }).locator("dd").textContent()).trim();
  assert.ok(workspaceId.length > 0);
  assert.equal(new URL(page.url()).search, "", "the authorization response must be removed from the address bar");
  let storedBlob = await page.evaluate(() => JSON.stringify({ ...window.sessionStorage }) + JSON.stringify({ ...window.localStorage }) + document.cookie);
  assert.ok(!/eyJ[A-Za-z0-9_-]{10,}/u.test(storedBlob), "no access token may be written to browser storage");
  assert.ok(seen.apiRequests.length > 0 && seen.apiRequests.every((entry) => entry.authorizationPresent
    && /^[0-9a-f]{64}$/u.test(entry.authorizationTokenDigest ?? "")),
  "every host call must carry a Keycloak-issued bearer token (retained only as SHA-256) ");
  const initialPkceToken = await waitForOidcTokenEvent(seen, (event) => event.grantType === "authorization_code",
    "the actual Keycloak authorization-code token response");
  if (!pkceSoak && !pkceSetupOnly) {
    const firstRenewal = await assertExpiredPkceTokenWasRenewedForMediaRead(
      page, seen, "before Media restart", initialPkceToken);
    emit({ event: "pkce-renewal-before-restart", evidence: firstRenewal });
    await awaitLine("pkce-renewal-verified-before-restart");
  } else {
    assert.equal(initialPkceToken.expiresInSeconds, pkceSoakTokenLifetimeSeconds,
      "the separately selected soak configures its access-token lifetime in the isolated Keycloak realm");
  }

  const title = "First-use project from Keycloak sign-in";
  await page.getByLabel("Project title").fill(title);
  let committedProjectId = null;
  await page.route((value) => {
    const url = new URL(value);
    return url.pathname === "/dev/v1/projects" && url.search === "";
  }, async (route) => {
    assert.equal(route.request().method(), "POST");
    const committedResponse = await route.fetch();
    let committed;
    try { committed = await committedResponse.json(); } catch { committed = null; }
    const responseErrorCode = committed?.error?.code;
    const diagnosticCode = typeof responseErrorCode === "string"
        && /^[A-Z][A-Z0-9_]{0,127}$/u.test(responseErrorCode)
      ? responseErrorCode : "UNCLASSIFIED";
    assert.equal(committedResponse.ok(), true,
      `synthetic host create failed: HTTP ${committedResponse.status()} errorCode=${diagnosticCode}`);
    assert.ok(committed, "synthetic host create response must be JSON");
    assert.equal(committed.createdNow, true, "the first request must commit before its acknowledgment is hidden");
    assert.equal(committed.scope, "DEV_ONLY");
    assert.equal(committed.project.tenantId, ownerTenant);
    assert.equal(committed.project.workspaceId, workspaceId);
    committedProjectId = committed.project.projectId;
    await route.fulfill({
      status: 503,
      contentType: "application/json",
      body: JSON.stringify({ error: { code: "SIMULATED_ACK_LOSS", message: "Committed response deliberately withheld." } }),
    });
  }, { times: 1 });
  const lostCreateResponse = page.waitForResponse((response) =>
    response.request().method() === "POST" && response.url().endsWith("/dev/v1/projects") && response.status() === 503);
  await page.getByRole("button", { name: "Create project", exact: true }).click();
  await lostCreateResponse;
  await page.locator("#status").filter({ hasText: "OUTCOME_UNKNOWN" }).waitFor();
  assert.ok(committedProjectId, "the synthetic host must have committed the first project request");
  const firstCreateAttempt = seen.apiRequests.find(({ method, url }) => method === "POST" && url.endsWith("/dev/v1/projects"));
  assert.ok(firstCreateAttempt?.body, "the first create request must be observed");
  const firstCreateBody = JSON.parse(firstCreateAttempt.body);
  const pendingRecovery = await page.evaluate(() => JSON.parse(
    window.sessionStorage.getItem("media.dev.project-create-recovery.v1") ?? "null"));
  assert.deepEqual(Object.keys(pendingRecovery).sort(), ["principalId", "request", "tenantId", "version"]);
  assert.deepEqual(Object.keys(pendingRecovery.request).sort(), ["requestId", "selectedAuthorizedWorkspaceId", "title"]);
  assert.deepEqual(pendingRecovery.request, firstCreateBody);
  assert.equal(pendingRecovery.tenantId, ownerTenant);
  assert.equal(pendingRecovery.principalId, principal);
  assert.equal(pendingRecovery.request.selectedAuthorizedWorkspaceId, workspaceId);
  assert.equal(await page.getByRole("button", { name: "Create project", exact: true }).isDisabled(), true);
  assert.equal(await page.getByRole("button", { name: "Replay same create request" }).isEnabled(), true);
  storedBlob = await page.evaluate(() => JSON.stringify({ ...window.sessionStorage })
    + JSON.stringify({ ...window.localStorage }) + document.cookie);
  assert.ok(!/eyJ[A-Za-z0-9_-]{10,}/u.test(storedBlob), "the pending request must not persist a bearer token");

  // Reload clears the in-memory bearer. Clearing only this disposable browser context's cookies forces PKCE login again.
  await ownerContext.clearCookies();
  await page.reload();
  await page.getByRole("button", { name: "Sign in with configured identity provider" }).waitFor();
  assert.equal(await page.getByRole("button", { name: "Create project", exact: true }).isDisabled(), true,
    "reload must not restore the in-memory host session");
  storedBlob = await page.evaluate(() => JSON.stringify({ ...window.sessionStorage })
    + JSON.stringify({ ...window.localStorage }) + document.cookie);
  assert.ok(!/eyJ[A-Za-z0-9_-]{10,}/u.test(storedBlob), "reload must not persist a bearer token");
  const verifiedContextResponse = page.waitForResponse((response) =>
    response.request().method() === "GET" && response.url().endsWith("/dev/v1/context") && response.status() === 200);
  await signIn(page, baseUrl, ownerUser, testPassword);
  const verifiedContext = await (await verifiedContextResponse).json();
  await expectText(page, ownerTenant, { exact: true });
  await page.getByText(/^oidc:/u).waitFor();
  const reauthenticatedPrincipal = (await page.locator("#context-fields").getByText(/^oidc:/u).textContent()).trim();
  const reauthenticatedWorkspace = (await page.locator("#context-fields div").filter({ hasText: "Workspace ID" }).locator("dd").textContent()).trim();
  assert.equal(verifiedContext.tenantId, ownerTenant);
  assert.equal(verifiedContext.principalId, principal);
  assert.equal(verifiedContext.selectedAuthorizedWorkspaceId, workspaceId);
  assert.equal(reauthenticatedPrincipal, principal);
  assert.equal(reauthenticatedWorkspace, workspaceId);
  await expectText(page, "An unresolved project create was restored for this verified owner and workspace.");
  const restoredRecovery = await page.evaluate(() => JSON.parse(
    window.sessionStorage.getItem("media.dev.project-create-recovery.v1") ?? "null"));
  assert.deepEqual(restoredRecovery, pendingRecovery);
  storedBlob = await page.evaluate(() => JSON.stringify({ ...window.sessionStorage })
    + JSON.stringify({ ...window.localStorage }) + document.cookie);
  assert.ok(!/eyJ[A-Za-z0-9_-]{10,}/u.test(storedBlob), "reauthentication must not persist the bearer token");
  assert.equal(seen.apiRequests.filter(({ method, url }) => method === "POST" && url.endsWith("/dev/v1/projects")).length, 1,
    "restoring recovery must not automatically replay the create");

  await page.getByRole("button", { name: "Replay same create request" }).click();
  await page.getByText(/Replayed DEV_ONLY project .* exact initial revision .* reopened\./u).waitFor();
  const created = await jsonFrom(page.locator("#project-json"));
  const projectId = created.project.projectId;
  const initialRevisionId = created.initialRevision.revisionId;
  assert.equal(created.createdNow, false, "recovery must reconcile the already committed project");
  assert.equal(projectId, committedProjectId);
  assert.equal(created.project.tenantId, ownerTenant);
  const createAttempts = seen.apiRequests.filter(({ method, url }) => method === "POST" && url.endsWith("/dev/v1/projects"));
  assert.equal(createAttempts.length, 2);
  const createBody = JSON.parse(createAttempts[1].body);
  assert.deepEqual(createBody, firstCreateBody, "replay must send the exact original body and requestId");
  assert.equal(createAttempts[0].authorizationPresent, true);
  assert.equal(createAttempts[1].authorizationPresent, true);
  assert.equal(await page.evaluate(() => window.sessionStorage.getItem("media.dev.project-create-recovery.v1")), null,
    "a reconciled create must clear its pending recovery entry");
  emit({ event: "project-create-replayed", projectId, title, initialRevisionId,
    requestId: createBody.requestId, workspaceId, principal, browser: browserEvidence });
  await awaitLine("project-create-verified");

  const timelineId = `first-use-${crypto.randomUUID()}`;
  await page.getByLabel("Timeline ID").fill(timelineId);
  await page.getByRole("button", { name: "Create timeline", exact: true }).click();
  await page.getByText(new RegExp(`Created empty timeline ${timelineId}; exact revision .* reopened\\.`)).waitFor();
  const timelineRevision = (await jsonFrom(page.locator("#timeline-json"))).revision;
  const sceneId = `scene-${crypto.randomUUID()}`;
  await page.getByLabel("New scene ID").fill(sceneId);
  await page.getByLabel("Scene order").fill("0");
  await page.locator("#scene-form").getByRole("button", { name: "Add scene", exact: true }).click();
  await page.getByText(/Committed and reopened addScene in revision .*\./u).waitFor();
  const headRevision = (await jsonFrom(page.locator("#timeline-json"))).revision;
  assert.equal(headRevision.parentRevisionId, timelineRevision.revisionId);
  assert.deepEqual(headRevision.timelines[0].graph.scenes, [{ sceneId, order: 0 }]);

  emit({ event: "created", principal, workspaceId, projectId, initialRevisionId, title, createBody,
    timelineRevisionId: timelineRevision.revisionId, headRevisionId: headRevision.revisionId, timelineId, sceneId });
  if (pkceSetupOnly) {
    await awaitLine("pkce-setup-stop");
    assert.deepEqual(seen.pageErrors, [], `page errors during the PKCE setup diagnostic: ${JSON.stringify(seen.pageErrors)}`);
    emit({ event: "pkce-setup-done", accessTokenLifetimeSeconds: initialPkceToken.expiresInSeconds });
    throw STOP_AFTER_SOAK;
  }
  await awaitLine("host-restarted");

  if (pkceSoak) {
    const soakSummary = await runPkceRenewalSoak(page, seen);
    emit({ event: "pkce-soak-complete", ...soakSummary });
    if (pkceSoakOnly) {
      await awaitLine("pkce-soak-smoke-stop");
      assert.deepEqual(seen.pageErrors, [], `page errors during the PKCE soak: ${JSON.stringify(seen.pageErrors)}`);
      emit({ event: "pkce-soak-smoke-done" });
      throw STOP_AFTER_SOAK;
    }
  } else {
    const renewalAfterRestart = await assertExpiredPkceTokenWasRenewedForMediaRead(
      page, seen, "after Media restart");
    emit({ event: "pkce-renewal-after-restart", evidence: renewalAfterRestart });
    await awaitLine("pkce-renewal-verified-after-restart");
  }

  // The same in-memory token still verifies against the restarted launcher; the exact head reopens from storage.
  const callsBeforeReopen = seen.apiRequests.length;
  const responsesBeforeReopen = seen.apiResponses.length;
  await page.getByRole("button", { name: "Reopen current project" }).click();
  const reopenedMessage = new RegExp(`Reopened project ${projectId} at head ${headRevision.revisionId}\\.`);
  try {
    await page.getByText(reopenedMessage).waitFor();
  } catch (error) {
    const workspaceStatus = await page.locator("#workspace-status").textContent().catch(() => "<unavailable>");
    const requestSummary = seen.apiRequests.slice(callsBeforeReopen).map((request) => ({
      method: request.method,
      path: new URL(request.url).pathname,
    }));
    const responseSummary = seen.apiResponses.slice(responsesBeforeReopen).map((response) => ({
      method: response.method,
      path: new URL(response.url).pathname,
      status: response.status,
    }));
    const screenshotPath = resolve("/tmp", `media-dev-first-use-reopen-failure-${Date.now()}.png`);
    await page.screenshot({ path: screenshotPath, fullPage: false }).catch(() => undefined);
    throw new Error(redactDiagnosticText(`Reopen did not confirm the exact project head; `
      + `status=${JSON.stringify(workspaceStatus)}; requests=${JSON.stringify(requestSummary)}; `
      + `responses=${JSON.stringify(responseSummary)}; pageErrorCount=${seen.pageErrors.length}; `
      + `pageErrors=${JSON.stringify(seen.pageErrors.slice(-8).map(redactDiagnosticText))}; `
      + `diagnostics=${JSON.stringify(pageDiagnostics(page).slice(-8).map(redactDiagnosticText))}; `
      + `screenshot=${screenshotPath}; cause=${error instanceof Error ? error.name : "Error"}`));
  }
  const reopened = await jsonFrom(page.locator("#readback-json"));
  assert.equal(reopened.currentRevision.revisionId, headRevision.revisionId);
  assert.deepEqual(reopened.currentRevision.timelines[0].graph.scenes, [{ sceneId, order: 0 }]);
  await page.getByLabel("Exact revision ID").fill(initialRevisionId);
  await page.getByRole("button", { name: "Read exact revision" }).click();
  await page.locator("#workspace-status").filter({ hasText: new RegExp(`Read exact revision ${initialRevisionId} from project ${projectId}\\.`) }).waitFor();
  assert.deepEqual((await jsonFrom(page.locator("#readback-json"))).revision.timelines, []);
  assert.ok(!seen.apiRequests.slice(callsBeforeReopen).some(({ method }) => method === "POST"),
    "reopening after the restart must only read");

  // Duplicate create from the UI: the exact saved request replays, it does not make a second project.
  await page.getByRole("button", { name: "Replay same create request" }).click();
  await page.getByText(/Replayed DEV_ONLY project .* exact initial revision .* reopened\./u).waitFor();
  assert.equal((await jsonFrom(page.locator("#project-json"))).createdNow, false);
  assert.equal((await jsonFrom(page.locator("#project-json"))).project.projectId, projectId);

  // Hold a genuine exact owner response until after disconnect to exercise the connection boundary.
  const projectPathSuffix = `/dev/v1/projects/${projectId}`;
  const isExactProjectRead = (url) => {
    let pathname;
    try { pathname = decodeURIComponent(url.pathname); } catch { return false; }
    return pathname.replace(/\/+$/u, "").endsWith(projectPathSuffix);
  };
  const { promise: hostRead, resolve: markHostRead, reject: failHostRead } = Promise.withResolvers();
  const { promise: releaseRead, resolve: releaseHostRead } = Promise.withResolvers();
  await page.route(isExactProjectRead, async (route) => {
    try {
      const response = await route.fetch();
      markHostRead(response.status());
      await releaseRead;
      await route.fulfill({ response });
    } catch (error) { failHostRead(error); }
  }, { times: 1 });
  const finishingRead = page.waitForRequest((request) => isExactProjectRead(new URL(request.url())), { timeout: 10_000 });
  await page.locator("#open-project-id").fill(projectId);
  await page.getByRole("button", { name: "Open existing project" }).click();
  let finishingRequest;
  try { finishingRequest = await finishingRead; }
  catch (error) {
    const observed = seen.apiRequests.filter(({ method, url }) => method === "GET" && url.includes(projectId))
      .map(({ method, url }) => ({ method, path: new URL(url).pathname }));
    throw new Error(`Opening the project by ID did not issue the exact owner read; observed=${JSON.stringify(observed)}; ${error}`);
  }
  const hostReadStatus = await Promise.race([
    hostRead,
    delay(10_000).then(() => { throw new Error("The exact project route did not complete its upstream owner read within 10 seconds."); }),
  ]);
  assert.equal(hostReadStatus, 200, "the old session had a successful, genuine owner read in flight");

  // Sign out drops the token even though the old request delivered to the host.
  const callsBeforeSignOut = seen.apiRequests.length;
  const signOutClickAt = Date.now();
  await page.locator("#forget-token").click();
  await page.getByText(/Disconnected\. The in-memory identity and current project context were cleared\./u).waitFor();
  releaseHostRead();
  const finishingResponse = await finishingRequest.response();
  assert.equal(finishingResponse?.status(), 200, "the already-started exact project read completes after disconnect");
  assert.equal(await finishingResponse.finished(), null);
  await page.waitForTimeout(500);
  assert.match(await page.locator("#status").textContent(), /^Disconnected\./u);
  assert.equal(await page.getByRole("button", { name: "Create project", exact: true }).isDisabled(), true);
  assert.equal(await page.getByRole("button", { name: "Open existing project" }).isDisabled(), true);
  assert.equal(await page.locator("#timeline-workspace-panel").isHidden(), true);
  assert.equal(await page.locator("#context-fields").isHidden(), true);
  assert.equal(await page.locator("#project-result").isHidden(), true);
  assert.equal(await page.locator("#project-json").textContent(), "");
  const callsAfterSignOut = seen.apiRequests.slice(callsBeforeSignOut)
    .map(({ method, url, authorizationPresent, observedAt }) => ({ method, url, authorizationPresent, observedAt,
      afterSignOutClick: observedAt > signOutClickAt }));
  assert.equal(seen.apiRequests.length, callsBeforeSignOut,
    `no host call may follow sign-out; observed=${JSON.stringify(callsAfterSignOut)}`);
  const afterBlob = await page.evaluate(() => JSON.stringify({ ...window.sessionStorage }) + JSON.stringify({ ...window.localStorage }));
  assert.ok(!/eyJ[A-Za-z0-9_-]{10,}/u.test(afterBlob));
  await page.reload();
  assert.equal(await page.getByRole("button", { name: "Create project", exact: true }).isDisabled(), true,
    "a reload must not restore the session from storage");
  assert.deepEqual(seen.pageErrors, [], `page errors: ${JSON.stringify(seen.pageErrors)}`);
  await ownerContext.close();

  // ---- A tenant B user (fresh browser context: no Keycloak SSO cookie) cannot see tenant A's project ----
  const otherContext = await browser.newContext();
  const otherPage = await otherContext.newPage();
  const otherSeen = observe(otherPage);
  await signIn(otherPage, baseUrl, otherTenantUser, testPassword);
  await expectText(otherPage, otherTenant, { exact: true });
  await otherPage.locator("#open-project-id").fill(projectId);
  await otherPage.getByRole("button", { name: "Open existing project" }).click();
  await otherPage.getByText(/PROJECT_NOT_FOUND/u).waitFor();
  const probe = otherSeen.apiResponses.find(({ url }) => url.endsWith(`/dev/v1/projects/${projectId}`));
  assert.equal(probe?.status, 404, "the other tenant must get 404, not 403");
  for (const needle of [title, ownerTenant, initialRevisionId, headRevision.revisionId, timelineId, sceneId]) {
    assert.ok(!probe.text.includes(needle), `404 body must not leak ${needle}`);
    assert.ok(!(await otherPage.locator("body").innerText()).includes(needle), `page must not show ${needle}`);
  }
  assert.equal(await otherPage.locator("#timeline-workspace-panel").isHidden(), true);
  await otherContext.close();
  emit({ event: "tenant-b-done", status: probe.status });
  await awaitLine("user-removed");

  // ---- A user removed from the tenant group signs in at Keycloak but the host refuses the new token ----
  const removedContext = await browser.newContext();
  const removedPage = await removedContext.newPage();
  const removedSeen = observe(removedPage);
  await signIn(removedPage, baseUrl, removedUser, testPassword);
  await removedPage.getByText(/UNAUTHENTICATED|401|Invalid OIDC bearer token/u).first().waitFor({ timeout: 30_000 });
  assert.ok(removedSeen.apiResponses.every(({ status }) => status === 401), "every host answer for the removed user is 401");
  assert.equal(await removedPage.getByRole("button", { name: "Create project", exact: true }).isDisabled(), true);
  await removedContext.close();

  // ---- A wrong password stays at Keycloak: no token reaches the Explorer ----
  const wrongContext = await browser.newContext();
  const wrongPage = await wrongContext.newPage();
  await signIn(wrongPage, baseUrl, ownerUser, `${testPassword}-wrong`);
  await wrongPage.getByText(/Invalid username or password/u).waitFor({ timeout: 30_000 });
  assert.ok(wrongPage.url().startsWith(oidcIssuer), "a wrong password must not leave the identity provider");
  await wrongContext.close();

  emit({ event: "done" });
} catch (error) {
  if (error !== STOP_AFTER_SOAK) reportFatalDiagnostic(error);
} finally {
  process.stdin.destroy();
  if (browser) await browser.close();
  if (viteProcess.exitCode === null) {
    viteProcess.kill("SIGTERM");
    await Promise.race([new Promise((resolve) => viteProcess.once("exit", resolve)), delay(5_000)]);
    if (viteProcess.exitCode === null) viteProcess.kill("SIGKILL");
  }
}
