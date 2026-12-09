import assert from "node:assert/strict";
import { execFile as execFileCallback } from "node:child_process";
import { spawn } from "node:child_process";
import { createServer } from "node:net";
import { createHash } from "node:crypto";
import { createRequire } from "node:module";
import { readFile } from "node:fs/promises";
import { setTimeout as delay } from "node:timers/promises";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";

const appRoot = fileURLToPath(new URL("../", import.meta.url));
const arguments_ = process.argv.slice(2);
if (arguments_.some((argument) => argument !== "--ui-mock") || arguments_.length > 1) {
  throw new Error("Usage: node test/dev-job-recovery-live-browser.mjs [--ui-mock]");
}
const uiMockMode = arguments_.includes("--ui-mock");
const appRequire = createRequire(resolve(appRoot, "package.json"));
const { chromium } = appRequire("playwright");
const playwrightEntry = appRequire.resolve("playwright");
const playwrightPackageRoot = dirname(playwrightEntry);
const playwrightPackage = JSON.parse(await readFile(resolve(playwrightPackageRoot, "package.json"), "utf8"));
assert.equal(playwrightPackage.version, "1.63.0", "browser must use the pinned UI test runtime");
const playwrightCoreRoot = resolve(playwrightPackageRoot, "../playwright-core");
const playwrightCore = JSON.parse(await readFile(resolve(playwrightCoreRoot, "package.json"), "utf8"));
const browserManifest = JSON.parse(await readFile(resolve(playwrightCoreRoot, "browsers.json"), "utf8"));
const pinnedChromium = browserManifest.browsers.find(({ name }) => name === "chromium");
assert.equal(playwrightCore.version, "1.63.0");
assert.equal(pinnedChromium?.revision, "1243");
assert.equal(pinnedChromium?.browserVersion, "153.0.8010.12");
const chromiumBinary = chromium.executablePath();
assert.ok(chromiumBinary.includes("chromium-1243/"), `unexpected pinned Chromium path: ${chromiumBinary}`);
const chromiumVersion = await promisify(execFileCallback)(chromiumBinary, ["--version"]);
assert.ok(chromiumVersion.stdout.includes("153.0.8010.12"), chromiumVersion.stdout);
const uiMock = {
  tokens: { owner: "ui-mock-owner-token", denied: "ui-mock-denied-token", otherOwner: "ui-mock-other-owner-token" },
  tenant: "ui-mock-tenant",
  principals: { owner: "ui-mock-owner", denied: "ui-mock-denied", otherOwner: "ui-mock-other-owner" },
  jobId: "ui-mock-job",
  status: "COMPLETED",
  version: "7",
};
const token = uiMockMode ? uiMock.tokens.owner : required("MEDIA_DEV_JOB_RECOVERY_BROWSER_TOKEN");
const tenant = uiMockMode ? uiMock.tenant : required("MEDIA_DEV_JOB_RECOVERY_BROWSER_TENANT");
const principal = uiMockMode ? uiMock.principals.owner : required("MEDIA_DEV_JOB_RECOVERY_BROWSER_PRINCIPAL");
const jobId = uiMockMode ? uiMock.jobId : required("MEDIA_DEV_JOB_RECOVERY_BROWSER_JOB_ID");
const statusExpected = uiMockMode ? uiMock.status : required("MEDIA_DEV_JOB_RECOVERY_BROWSER_STATUS");
const versionExpected = uiMockMode ? uiMock.version : required("MEDIA_DEV_JOB_RECOVERY_BROWSER_VERSION");
const deniedToken = uiMockMode ? uiMock.tokens.denied : required("MEDIA_DEV_JOB_RECOVERY_BROWSER_DENIED_TOKEN");
const otherOwnerToken = uiMockMode ? uiMock.tokens.otherOwner : required("MEDIA_DEV_JOB_RECOVERY_BROWSER_OTHER_OWNER_TOKEN");
const vitePort = await freePort();
const hostPort = uiMockMode
  ? await freePort(new Set([vitePort]))
  : Number(required("MEDIA_DEV_JOB_RECOVERY_BROWSER_HOST_PORT"));
assert.ok(Number.isSafeInteger(hostPort) && hostPort > 0 && hostPort < 65536);
const viteEntry = resolve(appRoot, "node_modules/vite/bin/vite.js");
const vite = spawn(process.execPath, [viteEntry, "--config", "vite.config.mjs", "--host", "127.0.0.1", "--port", String(vitePort)], {
  cwd: appRoot,
  env: viteEnvironment(hostPort, vitePort),
  stdio: ["ignore", "pipe", "pipe"],
});
let viteLog = "";
vite.stdout.setEncoding("utf8").on("data", (chunk) => { viteLog += chunk; });
vite.stderr.setEncoding("utf8").on("data", (chunk) => { viteLog += chunk; });
let browser;
try {
  const origin = `http://127.0.0.1:${vitePort}`;
  let ready = false;
  for (let attempt = 0; attempt < 80; attempt += 1) {
    try { const response = await fetch(`${origin}/dev-job-recovery.html`); if (response.ok) { ready = true; break; } } catch {}
    await delay(250);
  }
  assert.equal(ready, true, `Vite did not serve job recovery page: ${viteLog}`);
  browser = await chromium.launch({ headless: true });
  const page = await browser.newPage();
  const oidcIssuer = `${origin}/mock-idp/realm`;
  let activeTestAccessToken = token;
  await installOidcMock(page, oidcIssuer, () => activeTestAccessToken);
  const mockHostRequests = uiMockMode ? await installMockHost(page, origin, {
    tenant,
    jobId,
    tokens: uiMock.tokens,
    principals: uiMock.principals,
    status: uiMock.status,
    version: Number(uiMock.version),
  }) : null;
  const errors = [];
  const jobs = [];
  const authorizationObservations = [];
  page.on("pageerror", (error) => errors.push(error.message));
  page.on("console", (message) => {
    if (message.type() === "error" && !/status of 403 \(Forbidden\)|status of 404 \(Not Found\)/u.test(message.text())) errors.push(message.text());
  });
  page.on("request", (request) => {
    if (new URL(request.url()).pathname.startsWith("/api/v1/jobs")) jobs.push({ method: request.method(), url: request.url() });
    void request.allHeaders().then((headers) => authorizationObservations.push({
      origin: new URL(request.url()).origin,
      path: new URL(request.url()).pathname,
      hasAuthorization: Boolean(headers.authorization),
    }));
  });
  await page.setViewportSize({ width: 375, height: 812 });
  await page.goto(`${origin}/dev-job-recovery.html`);
  await page.getByRole("button", { name: "Sign in with identity provider (OIDC)", exact: true }).click();
  await waitForConnection(page, "DEV_ONLY host");
  assert.equal(await page.locator("#dev-token").count(), 0, "the page has no raw bearer-token entry");
  await page.getByLabel("Job ID").fill(jobId);
  await page.getByLabel("Job ID").press("Enter");
  await delay(50);
  assert.equal(jobs.length, 0, "screen mount must not issue a job read before explicit refresh");
  const ownerResponsePromise = page.waitForResponse((response) => {
    const request = response.request();
    return request.method() === "GET" && new URL(response.url()).pathname === `/api/v1/jobs/${jobId}`;
  });
  await page.getByRole("button", { name: "Refresh canonical status" }).focus();
  await page.keyboard.press("Enter");
  const ownerResponse = await ownerResponsePromise;
  assert.equal(ownerResponse.status(), 200, "owner job read returns HTTP 200");
  await page.getByText(new RegExp(`Terminal status observed: ${statusExpected} \\(version ${versionExpected}\\)\\.`)).waitFor();
  assert.equal(jobs.length, 1);
  assert.equal(jobs[0].method, "GET");
  assert.equal(new URL(jobs[0].url).origin, origin);
  assert.equal(new URL(jobs[0].url).pathname, `/api/v1/jobs/${jobId}`);
  assert.equal(new URL(jobs[0].url).search, "");
  assert.equal(await page.evaluate(() => localStorage.length + sessionStorage.length), 0,
    "the in-memory DEV_ONLY credential must not enter browser storage");
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1),
    "the page must not overflow a 375px mobile viewport");

  await page.getByRole("button", { name: "Disconnect and clear local identity" }).click();
  activeTestAccessToken = deniedToken;
  await page.getByRole("button", { name: "Sign in with identity provider (OIDC)", exact: true }).click();
  await waitForConnection(page, "DEV_ONLY host");
  await page.getByLabel("Job ID").fill(jobId);
  await page.getByRole("button", { name: "Show job recovery screen" }).click();
  const deniedResponsePromise = page.waitForResponse((response) => {
    const request = response.request();
    return request.method() === "GET" && new URL(response.url()).pathname === `/api/v1/jobs/${jobId}`;
  });
  await page.getByRole("button", { name: "Refresh canonical status" }).click();
  const deniedResponse = await deniedResponsePromise;
  assert.equal(deniedResponse.status(), 403, "job read without permission returns HTTP 403");
  await page.getByText(/Canonical job status read was denied/u).waitFor();
  assert.equal(jobs.at(-1).method, "GET");
  assert.equal(new URL(jobs.at(-1).url).origin, origin);

  await page.getByRole("button", { name: "Disconnect and clear local identity" }).click();
  activeTestAccessToken = otherOwnerToken;
  await page.getByRole("button", { name: "Sign in with identity provider (OIDC)", exact: true }).click();
  await waitForConnection(page, "DEV_ONLY host");
  await page.getByLabel("Job ID").fill(jobId);
  await page.getByRole("button", { name: "Show job recovery screen" }).click();
  const nonOwnerResponsePromise = page.waitForResponse((response) => {
    const request = response.request();
    return request.method() === "GET" && new URL(response.url()).pathname === `/api/v1/jobs/${jobId}`;
  });
  await page.getByRole("button", { name: "Refresh canonical status" }).click();
  const nonOwnerResponse = await nonOwnerResponsePromise;
  assert.equal(nonOwnerResponse.status(), 404, "the host must hide another owner's job as not found");
  const nonOwnerBodyText = await nonOwnerResponse.text();
  const nonOwnerBody = JSON.parse(nonOwnerBodyText);
  assert.equal(nonOwnerBody.error?.code, "JOB_NOT_FOUND");
  assert.equal(nonOwnerBody.error?.message, "Media job not found");
  const disclosedJobFields = [];
  collectDisclosedJobFields(nonOwnerBody, disclosedJobFields);
  assert.deepEqual(disclosedJobFields, [], "404 body must not contain jobId/status/version/result fields");
  assert.ok(!nonOwnerBodyText.includes(jobId), "404 body must not contain the requested job ID");
  assert.ok(!nonOwnerBodyText.includes(statusExpected), "404 body must not contain the owner's observed status");
  await page.getByText(/Canonical job status is unknown/u).waitFor();
  assert.equal(jobs.at(-1).method, "GET");
  assert.equal(new URL(jobs.at(-1).url).origin, origin);
  assert.equal(jobs.at(-1).url.includes("version="), false);
  const unknownText = await page.locator("body").innerText();
  assert.match(unknownText, /Canonical job status is unknown/u);
  const unknownScreenText = await page.locator("#screen").innerText();
  assert.doesNotMatch(unknownScreenText, new RegExp(`${statusExpected}|version\\s+${versionExpected}`, "u"),
    "a non-owner must not see the job status or version");
  assert.ok(jobs.every(({ method }) => method === "GET"), "page must never call job mutation routes");
  await delay(0);
  assert.ok(authorizationObservations.some(({ origin: requestOrigin, path, hasAuthorization }) =>
    requestOrigin === origin && path === "/dev/v1/context" && hasAuthorization));
  assert.ok(authorizationObservations.some(({ origin: requestOrigin, path, hasAuthorization }) =>
    requestOrigin === origin && path === `/api/v1/jobs/${jobId}` && hasAuthorization));
  assert.ok(authorizationObservations.every(({ origin: requestOrigin, hasAuthorization }) =>
    requestOrigin === origin || !hasAuthorization), "credentials must never be sent to another origin");
  if (mockHostRequests) {
    assert.ok(mockHostRequests.length > 0);
    assert.ok(mockHostRequests.every(({ method }) => method === "GET"),
      "UI-mock mode admits only same-origin context and canonical job GETs; no rights or mutation writes");
    assert.ok(mockHostRequests.every(({ path }) => path === "/dev/v1/context" || path === `/api/v1/jobs/${jobId}`),
      "UI-mock mode intercepts only the context and exact job-read routes");
  }
  assert.deepEqual(errors, []);
  const report = {
    result: "PASS",
    sameOriginGetCount: jobs.length,
    owner: `${tenant}/${principal}`,
    observed: `${statusExpected}@${versionExpected}`,
    denied: true,
    unknown: true,
    mutationRequests: jobs.filter(({ method }) => method !== "GET").length,
  };
  if (uiMockMode) report.mode = "UI_MOCK_VERIFICATION";
  process.stdout.write(JSON.stringify(report) + "\n");
} finally {
  if (browser) await browser.close();
  if (vite.exitCode === null) {
    vite.kill("SIGTERM");
    await Promise.race([new Promise((resolveExit) => vite.once("exit", resolveExit)), delay(5000)]);
    if (vite.exitCode === null) vite.kill("SIGKILL");
  }
}

function required(name) { const value = process.env[name]?.trim(); if (!value) throw new Error(`${name} is required`); return value; }
async function waitForConnection(page, label) {
  await page.waitForFunction((expected) => {
    const value = document.querySelector("#connection-status")?.textContent ?? "";
    return value.includes(expected);
  }, label, { timeout: 30_000 });
  const current = await page.locator("#connection-status").innerText();
  assert.ok(current.includes(label), `connection failed: ${current}`);
}
function collectDisclosedJobFields(value, matches) {
  if (!value || typeof value !== "object") return;
  for (const [key, child] of Object.entries(value)) {
    if (["jobid", "status", "version", "result"].includes(key.toLowerCase())) matches.push(key);
    collectDisclosedJobFields(child, matches);
  }
}
async function installOidcMock(page, issuer, accessToken) {
  let expectedCodeChallenge = "";
  await page.route(`${issuer}/.well-known/openid-configuration`, (route) => route.fulfill({
    contentType: "application/json",
    json: {
      issuer,
      authorization_endpoint: `${issuer}/authorize`,
      token_endpoint: `${issuer}/token`,
    },
  }));
  await page.route(`${issuer}/authorize**`, (route) => {
    const authorization = new URL(route.request().url());
    assert.equal(authorization.searchParams.get("response_type"), "code");
    assert.equal(authorization.searchParams.get("client_id"), "media-job-recovery-browser-test");
    assert.equal(authorization.searchParams.get("code_challenge_method"), "S256");
    expectedCodeChallenge = authorization.searchParams.get("code_challenge") ?? "";
    assert.match(expectedCodeChallenge, /^[A-Za-z0-9_-]{43}$/u);
    const callback = new URL(authorization.searchParams.get("redirect_uri"));
    callback.searchParams.set("code", "browser-test-code");
    callback.searchParams.set("state", authorization.searchParams.get("state"));
    return route.fulfill({ status: 302, headers: { location: callback.toString() } });
  });
  await page.route(`${issuer}/token`, (route) => {
    const form = new URLSearchParams(route.request().postData() ?? "");
    const verifier = form.get("code_verifier") ?? "";
    const expectedChallenge = createHash("sha256").update(verifier).digest("base64url");
    assert.equal(form.get("grant_type"), "authorization_code");
    assert.equal(form.get("client_id"), "media-job-recovery-browser-test");
    assert.equal(form.get("code"), "browser-test-code");
    assert.match(verifier, /^[A-Za-z0-9_-]{43}$/u);
    assert.equal(expectedChallenge, expectedCodeChallenge, "authorization challenge matches the token exchange verifier");
    assert.equal(form.get("redirect_uri"), `${new URL(route.request().url()).origin}/dev-job-recovery.html`);
    return route.fulfill({ json: { access_token: accessToken(), token_type: "Bearer", expires_in: 300 } });
  });
}
async function installMockHost(page, origin, fixture) {
  const principalByToken = new Map([
    [fixture.tokens.owner, fixture.principals.owner],
    [fixture.tokens.denied, fixture.principals.denied],
    [fixture.tokens.otherOwner, fixture.principals.otherOwner],
  ]);
  const requests = [];
  await page.route(`${origin}/dev/v1/**`, (route) => {
    const request = route.request();
    const url = new URL(request.url());
    const authorization = request.headers().authorization ?? "";
    const accessToken = authorization.startsWith("Bearer ") ? authorization.slice("Bearer ".length) : "";
    const principalId = principalByToken.get(accessToken);
    requests.push({ origin: url.origin, method: request.method(), path: url.pathname });
    if (url.pathname === "/dev/v1/context" && url.search === "" && request.method() === "GET" && principalId) {
      return route.fulfill({
        status: 200,
        contentType: "application/json",
        json: { scope: "DEV_ONLY", tenantId: fixture.tenant, principalId },
      });
    }
    return route.fulfill({
      status: accessToken ? 404 : 401,
      contentType: "application/json",
      json: { error: { code: accessToken ? "NOT_FOUND" : "UNAUTHENTICATED", message: "Mock host refused the request." } },
    });
  });
  await page.route(`${origin}/api/v1/**`, (route) => {
    const request = route.request();
    const url = new URL(request.url());
    const authorization = request.headers().authorization ?? "";
    const accessToken = authorization.startsWith("Bearer ") ? authorization.slice("Bearer ".length) : "";
    const principalId = principalByToken.get(accessToken);
    requests.push({ origin: url.origin, method: request.method(), path: url.pathname });
    if (request.method() !== "GET" || url.pathname !== `/api/v1/jobs/${fixture.jobId}` || url.search !== "") {
      return route.fulfill({
        status: 404,
        contentType: "application/json",
        json: { error: { code: "NOT_FOUND", message: "UI-mock mode exposes no other API route." } },
      });
    }
    if (!principalId) {
      return route.fulfill({
        status: 401,
        contentType: "application/json",
        json: { error: { code: "UNAUTHENTICATED", message: "Mock host refused the request." } },
      });
    }
    if (accessToken === fixture.tokens.denied) {
      return route.fulfill({
        status: 403,
        contentType: "application/json",
        json: { error: { code: "FORBIDDEN", message: "Access denied" } },
      });
    }
    if (accessToken === fixture.tokens.otherOwner) {
      return route.fulfill({
        status: 404,
        contentType: "application/json",
        json: { error: { code: "JOB_NOT_FOUND", message: "Media job not found" } },
      });
    }
    return route.fulfill({
      status: 200,
      contentType: "application/json",
      json: {
        jobId: fixture.jobId,
        requestId: "ui-mock-request",
        tenantId: fixture.tenant,
        principalId: principalId,
        artifactId: "ui-mock-artifact",
        jobType: "TRANSCODE",
        providerId: "ui-mock-provider",
        status: fixture.status,
        createdAt: "2026-12-09T12:00:00.000Z",
        startedAt: "2026-12-09T12:00:01.000Z",
        completedAt: "2026-12-09T12:00:02.000Z",
        result: {},
        failureCode: null,
        version: fixture.version,
        expectedArtifactVersion: "",
        requestFingerprint: `sha256:${"a".repeat(64)}`,
      },
    });
  });
  return requests;
}
function viteEnvironment(port, vitePort) {
  const environment = Object.fromEntries(
    ["PATH", "HOME", "TMPDIR", "TEMP", "TMP", "LANG", "LC_ALL", "CI", "MEDIA_DEV_VITE_DISABLE_WATCH"]
      .flatMap((name) => process.env[name] === undefined ? [] : [[name, process.env[name]]]),
  );
  environment.MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT = String(port);
  environment.VITE_MEDIA_OIDC_ISSUER = `http://127.0.0.1:${vitePort}/mock-idp/realm`;
  environment.VITE_MEDIA_OIDC_CLIENT_ID = "media-job-recovery-browser-test";
  return environment;
}
async function freePort(excluded = new Set()) {
  for (let attempt = 0; attempt < 10; attempt += 1) {
    const server = createServer();
    await new Promise((resolveListen, reject) => server.once("error", reject).listen(0, "127.0.0.1", resolveListen));
    const { port } = server.address();
    await new Promise((resolveClose, reject) => server.close((error) => error ? reject(error) : resolveClose()));
    if (!excluded.has(port)) return port;
  }
  throw new Error("could not choose a distinct loopback port");
}
