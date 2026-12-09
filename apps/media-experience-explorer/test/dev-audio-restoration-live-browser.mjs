import assert from "node:assert/strict";
import { execFile as execFileCallback, spawn } from "node:child_process";
import { dirname, resolve } from "node:path";
import { promisify } from "node:util";
import { createServer } from "node:net";
import { createHash } from "node:crypto";
import { readFile, realpath } from "node:fs/promises";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";

const appRoot = fileURLToPath(new URL("../", import.meta.url));
const execFile = promisify(execFileCallback);
const token = requiredEnv("MEDIA_DEV_AUDIO_OIDC_TEST_ACCESS_TOKEN");
const proxyPort = positivePort(requiredEnv("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT"));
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
const chromiumBinary = chromium.executablePath();
assert.ok(chromiumBinary.includes(`chromium-${expectedChromiumRevision}/`),
  `Playwright must select Chromium revision ${expectedChromiumRevision}; found ${chromiumBinary}`);
const chromiumVersionOutput = await execFile(chromiumBinary, ["--version"]);
assert.ok(chromiumVersionOutput.stdout.includes(expectedChromiumVersion),
  `Chromium binary must be ${expectedChromiumVersion}; found ${chromiumVersionOutput.stdout.trim()}`);

function requiredEnv(name) {
  const value = process.env[name]?.trim();
  if (!value) throw new Error(`${name} is required for the real-host browser integration.`);
  return value;
}

function positivePort(value) {
  const port = Number(value);
  if (!Number.isSafeInteger(port) || port < 1 || port > 65535) {
    throw new Error("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT must be a valid TCP port.");
  }
  return port;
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
    assert.equal(authorization.searchParams.get("client_id"), "media-explorer-audio-browser-test");
    assert.equal(authorization.searchParams.get("code_challenge_method"), "S256");
    expectedCodeChallenge = authorization.searchParams.get("code_challenge") ?? "";
    assert.match(expectedCodeChallenge, /^[A-Za-z0-9_-]{43}$/u);
    assert.ok(authorization.searchParams.get("state"), "authorization request carries state");
    const callback = new URL(authorization.searchParams.get("redirect_uri"));
    assert.equal(callback.origin, new URL(issuer).origin, "mock authorization stays same-origin");
    assert.equal(callback.pathname, "/dev-audio-restoration.html");
    callback.searchParams.set("code", "browser-test-code");
    callback.searchParams.set("state", authorization.searchParams.get("state"));
    return route.fulfill({ status: 302, headers: { location: callback.toString() } });
  });
  await page.route(`${issuer}/token`, (route) => {
    const form = new URLSearchParams(route.request().postData() ?? "");
    const verifier = form.get("code_verifier") ?? "";
    const challenge = createHash("sha256").update(verifier).digest("base64url");
    assert.equal(form.get("grant_type"), "authorization_code");
    assert.equal(form.get("client_id"), "media-explorer-audio-browser-test");
    assert.equal(form.get("code"), "browser-test-code");
    assert.equal(form.get("redirect_uri"), `${new URL(issuer).origin}/dev-audio-restoration.html`);
    assert.match(verifier, /^[A-Za-z0-9_-]{43}$/u);
    assert.equal(challenge, expectedCodeChallenge, "authorization challenge matches token exchange verifier");
    assert.equal(form.has("client_secret"), false, "public client never sends a client secret");
    return route.fulfill({ json: { access_token: accessToken, token_type: "Bearer", expires_in: 300 } });
  });
}

const vitePort = await new Promise((resolvePort, rejectPort) => {
  const probe = createServer();
  probe.once("error", rejectPort);
  probe.listen(0, "127.0.0.1", () => { const { port } = probe.address(); probe.close(() => resolvePort(port)); });
});
const viteEnvironment = { ...process.env, MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT: String(proxyPort) };
const baseUrl = `http://127.0.0.1:${vitePort}`;
const oidcIssuer = `${baseUrl}/mock-idp/audio`;
viteEnvironment.VITE_MEDIA_OIDC_ISSUER = oidcIssuer;
viteEnvironment.VITE_MEDIA_OIDC_CLIENT_ID = "media-explorer-audio-browser-test";
delete viteEnvironment.MEDIA_DEV_AUDIO_OIDC_TEST_ACCESS_TOKEN;
const viteProcess = spawn(process.execPath, [viteBinary, "--config", "vite.config.mjs", "--host", "127.0.0.1", "--port", String(vitePort)], {
  cwd: appRoot,
  env: viteEnvironment,
  stdio: ["ignore", "pipe", "pipe"],
});
let viteOutput = "";
viteProcess.stdout.setEncoding("utf8").on("data", (chunk) => { viteOutput += chunk; });
viteProcess.stderr.setEncoding("utf8").on("data", (chunk) => { viteOutput += chunk; });

const sha256Of = (bytes) => createHash("sha256").update(bytes).digest("hex");
const sourceId = requiredEnv("MEDIA_DEV_AUDIO_SOURCE_ID");
const sourceVersion = requiredEnv("MEDIA_DEV_AUDIO_SOURCE_VERSION");
const referenceId = requiredEnv("MEDIA_DEV_AUDIO_REFERENCE_ID");
const referenceVersion = requiredEnv("MEDIA_DEV_AUDIO_REFERENCE_VERSION");

let browser;
try {
  let ready = false;
  for (let attempt = 0; attempt < 80; attempt += 1) {
    if (viteProcess.exitCode !== null) throw new Error(`Vite exited before ready:\n${viteOutput}`);
    try {
      const response = await fetch(`${baseUrl}/dev-audio-restoration.html`);
      if (response.ok) { ready = true; break; }
    } catch { /* Vite is still starting. */ }
    await delay(250);
  }
  assert.equal(ready, true, `Vite did not serve the actual audio-restoration page:\n${viteOutput}`);

  browser = await chromium.launch({ headless: true, args: ["--autoplay-policy=no-user-gesture-required"] });
  const context = await browser.newContext({ viewport: { width: 1100, height: 1000 } });
  const page = await context.newPage();
  const pageErrors = [];
  const consoleErrors = [];
  const apiRequests = [];
  await installOidcMock(page, oidcIssuer, token);
  page.on("pageerror", (error) => pageErrors.push(error.message));
  // net::ERR_NETWORK_CHANGED is Chromium reacting to host network-interface churn (other containers starting), not the page.
  page.on("console", (message) => { if (message.type() === "error" && !message.text().includes("net::ERR_NETWORK_CHANGED")) consoleErrors.push(message.text()); });
  let contextRequestCount = 0;
  page.on("request", (request) => {
    const path = new URL(request.url()).pathname;
    if (path.startsWith("/dev/v1/")) apiRequests.push({
      method: request.method(), path, body: request.postData(), headers: request.headers(),
      lateContext: path === "/dev/v1/context" && contextRequestCount++ === 0,
    });
  });
  const lateContextToken = token;
  const releaseObsoleteContext = Promise.withResolvers();
  await page.addInitScript((testToken) => {
    const originalFetch = window.fetch.bind(window);
    window.fetch = async (input, init) => {
      if (!String(input).endsWith("/dev/v1/context")
          || new Headers(init?.headers).get("Authorization") !== `Bearer ${testToken}`) {
        return originalFetch(input, init);
      }
      const response = await originalFetch(input, { ...init, signal: undefined });
      const readJson = response.json.bind(response);
      response.json = async () => {
        const result = await readJson();
        setTimeout(() => { document.body.dataset.obsoleteContextConsumed = "true"; }, 0);
        return result;
      };
      return response;
    };
  }, lateContextToken);
  let holdLateContext = true;
  await page.route("**/dev/v1/context", async (route) => {
    if (!holdLateContext || route.request().headers().authorization !== `Bearer ${lateContextToken}`) return route.continue();
    holdLateContext = false;
    await releaseObsoleteContext.promise;
    await route.fulfill({ json: { scope: "DEV_ONLY" } });
  });

  // 1. Connect and read the engine status FROM THE HOST. Vite may re-optimize dependencies on a cold cache and reload the
  // page once; warm it first, then connect (retrying a connect that a late reload interrupted).
  await page.goto(`${baseUrl}/dev-audio-restoration.html`, { waitUntil: "networkidle" });
  await page.reload({ waitUntil: "networkidle" });
  assert.equal(await page.locator("#dev-token").count(), 0, "the restoration page has no pasted-token control");
  const lateContextRequest = page.waitForRequest((request) =>
    new URL(request.url()).pathname === "/dev/v1/context"
      && request.headers().authorization === `Bearer ${lateContextToken}`);
  await page.getByRole("button", { name: "Sign in with identity provider (OIDC)", exact: true }).click();
  await lateContextRequest;
  await page.locator("#disconnect").click();
  releaseObsoleteContext.resolve();
  await page.locator("body[data-obsolete-context-consumed=true]").waitFor();
  let statusResponse;
  for (let attempt = 1; ; attempt += 1) {
    if (attempt > 1) await page.goto(`${baseUrl}/dev-audio-restoration.html`, { waitUntil: "networkidle" });
    const pending = page.waitForResponse((response) => new URL(response.url()).pathname === "/dev/v1/audio/status", { timeout: 45_000 });
    pending.catch(() => {});
    await page.getByRole("button", { name: "Sign in with identity provider (OIDC)", exact: true }).click();
    try { statusResponse = await pending; break; } catch (error) { if (attempt >= 3) throw error; }
  }
  await page.getByRole("heading", { name: "Audio restoration A/B", level: 2 }).waitFor({ timeout: 30_000 });
  const status = await statusResponse.json();
  assert.equal(status.engine.ready, true, "the real FFmpeg engine must be ready on this host");
  await page.locator("[data-audio-engine-status]").getByText(/is ready/u).waitFor({ timeout: 10_000 });
  assert.ok(apiRequests.filter((request) => request.path === "/dev/v1/audio/status")
    .every((request) => request.headers.authorization === `Bearer ${token}`));
  assert.ok((await page.locator("[data-audio-engine-status]").textContent()).includes(status.engine.version), "the engine version shown is the host's");

  // 2. Accessible names and live regions.
  for (const label of ["Source artifact id", "Source opaque version ID", "Reference artifact id", "Reference opaque version ID",
    "Remove mains hum", /^Declip threshold/u, /^Noise reduction in dB/u, /^Target loudness/u]) {
    await page.getByLabel(label).first().waitFor({ timeout: 5_000 });
  }
  assert.ok(await page.locator("[aria-live='polite']").count() >= 3, "live regions announce status");
  assert.equal(await page.getByLabel(/Normalize loudness/u).isChecked(), false, "loudness normalization is off by default");

  // 3. Invalid parameters are refused in the page before any request is made.
  const requestsBefore = apiRequests.filter((entry) => entry.method === "POST").length;
  await page.getByRole("button", { name: "Restore and measure", exact: true }).click();
  const formAlert = page.locator("ul[role='alert']");
  await formAlert.waitFor({ timeout: 5_000 });
  assert.match(await formAlert.textContent(), /source artifact id/u);
  await page.getByLabel("Source artifact id").fill(sourceId);
  await page.getByLabel("Source opaque version ID").fill(sourceVersion);
  await page.getByLabel(/^Noise reduction in dB/u).fill("99");
  await page.getByRole("button", { name: "Restore and measure", exact: true }).click();
  assert.match(await formAlert.textContent(), /Noise reduction must be a number from 1 to 40/u);
  assert.equal(apiRequests.filter((entry) => entry.method === "POST").length, requestsBefore, "no request for an invalid form");
  await page.getByLabel(/^Noise reduction in dB/u).fill("20");
  await page.getByLabel(/^Noise floor in dB/u).fill("-40");

  // 4. Restore and measure synthetic non-speech with the mouse. Keep transcript diff optional and unrequested.
  await page.getByLabel("Reference artifact id").fill(referenceId);
  await page.getByLabel("Reference opaque version ID").fill(referenceVersion);
  await page.getByLabel("Remove mains hum").selectOption("50");
  const transcriptToggle = page.getByLabel(/Also diff the Whisper transcript/u);
  assert.equal(await transcriptToggle.isChecked(), false, "synthetic tones are not sent through speech recognition");
  const restorePost = page.waitForResponse((response) => new URL(response.url()).pathname === "/dev/v1/audio/restorations" && response.request().method() === "POST", { timeout: 120_000 });
  const comparePost = page.waitForResponse((response) => new URL(response.url()).pathname === "/dev/v1/audio/comparisons" && response.request().method() === "POST", { timeout: 300_000 });
  await page.getByRole("button", { name: "Restore and measure", exact: true }).click();
  const restoreResponse = await restorePost;
  assert.equal(restoreResponse.status(), 201);
  const restored = await restoreResponse.json();
  const compareResponse = await comparePost;
  assert.equal(compareResponse.status(), 201);
  const compared = await compareResponse.json();
  assert.equal(Object.hasOwn(compareResponse.request().postDataJSON(), "transcript"), false,
    "synthetic non-speech comparison omits the optional transcript request");
  const result = page.locator("[data-audio-result]");
  await result.waitFor({ timeout: 300_000 });
  await page.locator("[data-audio-measurement]").waitFor({ timeout: 30_000 });
  await page.waitForFunction(() => document.activeElement?.id === "audio-result-title", null, { timeout: 5_000 });

  const comparisonDownload = page.waitForEvent("download", { timeout: 10_000 });
  await result.getByRole("button", { name: "Download JSON", exact: true }).click();
  const comparisonBytes = await readFile(await (await comparisonDownload).path());
  assert.equal(comparisonBytes.length, compared.artifact.sizeBytes);
  assert.equal(sha256Of(comparisonBytes), compared.artifact.sha256);
  assert.deepEqual(JSON.parse(comparisonBytes.toString("utf8")), compared.report);

  // 5. The page shows the HOST's numbers and the HOST's verdict, never its own.
  const metrics = compared.report.metrics;
  const cellText = (metric, cell) => result.locator(`[data-metric='${metric}'] [data-cell='${cell}']`).textContent();
  assert.equal(await cellText("snr", "source"), metrics.source.snrDb.toFixed(2));
  assert.equal(await cellText("snr", "restored"), metrics.restored.snrDb.toFixed(2));
  assert.equal(await cellText("segmental-snr", "restored"), metrics.restored.segmentalSnrDb.toFixed(2));
  assert.equal(await cellText("clipped", "source"), String(metrics.source.clippedSamples));
  assert.equal(await cellText("clipped", "restored"), String(metrics.restored.clippedSamples));
  assert.equal(await cellText("noise-floor", "restored"), metrics.restored.noiseFloor.rmsDbfs.toFixed(2));
  assert.equal(await cellText("flatness", "source"), metrics.source.noiseFloor.spectralFlatness.toFixed(3));
  assert.equal(await result.locator("[data-audio-measurement]").getAttribute("data-verdict"), compared.report.verdict.overall);
  assert.equal(compared.report.verdict.overall, "IMPROVED");
  assert.match(await result.locator("[data-verdict-text]").textContent(), /closer to it than the source/u);
  assert.ok(metrics.restored.snrDb > metrics.source.snrDb, "SNR vs the clean reference rose");
  assert.ok(metrics.restored.clippedSamples < metrics.source.clippedSamples, "clipped samples fell");
  assert.equal(compared.report.transcript.status, "NOT_REQUESTED");
  assert.equal(await result.locator("[data-transcript-status='NOT_REQUESTED']").textContent(), "No transcript diff was requested.");
  assert.ok((await result.locator("[data-filter-graph]").textContent()).includes("afftdn=nr=20.0:nf=-40.0"), "the exact filter graph is shown");
  assert.equal(await result.locator("[data-restored-version]").textContent(), restored.artifact.artifactVersionId);

  // 6. A/B playback: both clips are verified before the player exists; one player switches at the same position.
  const ab = page.locator("[data-audio-ab]");
  assert.equal(await ab.locator("audio").count(), 0, "no player before the bytes are verified");
  const downloadRestored = ab.getByRole("link", { name: "Download verified restored WAV" });
  assert.equal(await downloadRestored.count(), 0, "no download before the bytes are verified");
  await ab.getByRole("button", { name: /^Load both clips/u }).click();
  await ab.getByText(/Both clips verified against their registered versions/u).waitFor({ timeout: 60_000 });
  const abStatus = await ab.locator("[data-ab-status]").textContent();
  assert.equal(restored.lineage.source.artifactVersionId, sourceVersion);
  assert.match(restored.lineage.source.sha256, /^[a-f0-9]{64}$/u);
  assert.ok(abStatus.includes(restored.lineage.source.sha256), "the source content digest is shown separately from its version ID");
  assert.ok(abStatus.includes(restored.artifact.sha256), "the restored SHA-256 is shown");
  const audio = ab.locator("audio");
  await audio.waitFor({ timeout: 10_000 });
  assert.match(await audio.getAttribute("src"), /^blob:/u);
  assert.equal(await audio.getAttribute("data-ab-current"), "A");
  const urlA = await audio.getAttribute("src");
  const metadataReady = () => audio.evaluate((element) => new Promise((resolveLoad, rejectLoad) => {
    if (element.readyState >= 1) return resolveLoad(element.duration);
    element.addEventListener("loadedmetadata", () => resolveLoad(element.duration), { once: true });
    element.addEventListener("error", () => rejectLoad(new Error(`audio error ${element.error?.code}`)), { once: true });
    setTimeout(() => rejectLoad(new Error("audio metadata did not load")), 15_000);
  }));
  const durationA = await metadataReady();
  await audio.evaluate(async (element) => { element.muted = true; element.currentTime = 1.0; await element.play(); });
  await delay(600);
  // Switch with the mouse (toggle button) while playing.
  await ab.getByRole("button", { name: /^Switch to restored/u }).click();
  await page.waitForFunction(() => document.querySelector("audio[data-ab-current='B']") !== null, null, { timeout: 5_000 });
  const urlB = await audio.getAttribute("src");
  assert.notEqual(urlB, urlA, "B is a different verified clip");
  const durationB = await metadataReady();
  await delay(500);
  const afterSwitch = await audio.evaluate((element) => ({ time: element.currentTime, paused: element.paused }));
  assert.ok(Math.abs(durationA - durationB) < 0.05, `A and B have the same length (${durationA} vs ${durationB})`);
  assert.ok(afterSwitch.time >= 1.4 && afterSwitch.time < 3.0, `playback continued at the same position, got ${afterSwitch.time}`);
  assert.equal(afterSwitch.paused, false, "still playing after the switch");
  assert.match(await ab.locator("[data-ab-announce]").textContent(), /Restored \(B\)/u);
  // Switch back with the keyboard only: the radio group.
  await page.getByLabel("Restored (B)", { exact: true }).focus();
  await page.keyboard.press("ArrowUp");
  await page.waitForFunction(() => document.querySelector("audio[data-ab-current='A']") !== null, null, { timeout: 5_000 });
  assert.equal(await page.getByLabel("Source (A)", { exact: true }).isChecked(), true);
  assert.equal(await audio.getAttribute("src"), urlA);
  const playback = await audio.evaluate(async (element) => { await new Promise((r) => setTimeout(r, 500)); return { time: element.currentTime, duration: element.duration }; });
  assert.ok(playback.time > 1.4, `playback advanced, got ${playback.time}`);
  await audio.evaluate((element) => element.pause());
  assert.equal(await downloadRestored.getAttribute("href"), urlB, "download uses the verified restored revision");
  const downloadEvent = page.waitForEvent("download", { timeout: 10_000 });
  await downloadRestored.click();
  const downloaded = await downloadEvent;
  assert.equal(downloaded.suggestedFilename(), "restored.wav");
  const wavBytes = await readFile(await downloaded.path());
  assert.equal(wavBytes.toString("ascii", 0, 4), "RIFF");
  assert.equal(wavBytes.toString("ascii", 8, 12), "WAVE");
  assert.equal(sha256Of(wavBytes), restored.artifact.sha256);

  // 7. Keyboard focus indicator and responsive layout.
  const restoreButton = page.getByRole("button", { name: "Restore and measure", exact: true });
  await restoreButton.focus();
  await page.keyboard.press("Shift+Tab");
  await page.keyboard.press("Tab");
  assert.ok(await restoreButton.evaluate((button) => document.activeElement === button));
  const focusRing = await restoreButton.evaluate((button) => {
    const style = getComputedStyle(button);
    return { style: style.outlineStyle, width: parseFloat(style.outlineWidth) };
  });
  assert.ok(focusRing.style !== "none" && focusRing.width >= 2, `visible focus indicator: ${JSON.stringify(focusRing)}`);
  await page.setViewportSize({ width: 375, height: 812 });
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
  const wide = overflow > 1 ? await page.evaluate(() => [...document.querySelectorAll("body *")]
    .filter((element) => element.getBoundingClientRect().right > window.innerWidth + 1)
    .slice(0, 6).map((element) => `${element.tagName.toLowerCase()}${element.id ? `#${element.id}` : ""}.${element.className} right=${Math.round(element.getBoundingClientRect().right)}`)) : [];
  assert.ok(overflow <= 1, `no horizontal scroll at 375px, overflow ${overflow}: ${JSON.stringify(wide)}`);
  const smallTargets = await page.evaluate(() => [...document.querySelectorAll("button, select, textarea, input:not([type=checkbox]):not([type=radio]), label:has(> input[type=checkbox]), label:has(> input[type=radio])")]
    .filter((element) => { const box = element.getBoundingClientRect(); return box.height > 0 && box.height < 40; })
    .map((element) => element.id || element.textContent?.trim().slice(0, 40)));
  assert.deepEqual(smallTargets, [], "touch targets are at least 40px tall");

  assert.deepEqual(pageErrors, [], `browser page errors: ${JSON.stringify(pageErrors)}`);
  assert.deepEqual(consoleErrors, [], `browser console errors: ${JSON.stringify(consoleErrors)}`);
  const restoreBodies = apiRequests.filter((entry) => entry.method === "POST" && entry.path === "/dev/v1/audio/restorations").map((entry) => JSON.parse(entry.body));
  assert.equal(restoreBodies.length, 1);
  assert.deepEqual(restoreBodies[0].operations, {
    declip: { threshold: 10 }, dehum: { frequencyHz: 50 }, denoise: { reductionDb: 20, noiseFloorDb: -40, trackNoise: true },
  });
  assert.equal(restoreBodies[0].operations.normalize, undefined, "normalization was not requested");
  const obsoleteRequests = apiRequests.filter((entry) => entry.lateContext);
  assert.deepEqual(obsoleteRequests.map(({ path }) => path), ["/dev/v1/context"]);
  assert.ok(apiRequests.every((entry) => entry.headers.authorization === `Bearer ${token}`), "synthetic bearer is sent as a header only");
  assert.ok(apiRequests.every((entry) => !entry.path.includes(token)), "token never appears in a URL");
  const stored = await page.evaluate(() => JSON.stringify({ l: { ...localStorage }, s: { ...sessionStorage }, c: document.cookie }));
  assert.ok(!stored.includes(token), "token must never be persisted");
  const reopenedPage = await context.newPage();
  const reopenedWrites = [];
  reopenedPage.on("request", (request) => {
    if (new URL(request.url()).pathname.startsWith("/dev/v1/audio/") && request.method() !== "GET") {
      reopenedWrites.push(request.url());
    }
  });
  await reopenedPage.goto(`${baseUrl}/dev-audio-restoration.html`, { waitUntil: "networkidle" });
  await installOidcMock(reopenedPage, oidcIssuer, token);
  await reopenedPage.getByRole("button", { name: "Sign in with identity provider (OIDC)", exact: true }).click();
  await reopenedPage.locator("[data-audio-engine-status]").getByText(/is ready/u).waitFor({ timeout: 30_000 });
  await reopenedPage.getByLabel("Comparison artifact ID").fill(compared.outputId);
  await reopenedPage.getByRole("button", { name: "Reopen comparison", exact: true }).click();
  await reopenedPage.getByText("Saved comparison reopened.", { exact: true }).waitFor({ timeout: 20_000 });
  assert.equal(await reopenedPage.locator("[data-restored-version]").textContent(), restored.artifact.artifactVersionId);
  const reopenedAb = reopenedPage.locator("[data-audio-ab]");
  await reopenedAb.getByRole("button", { name: /^Load both clips/u }).click();
  await reopenedAb.getByText(/Both clips verified against their registered versions/u).waitFor({ timeout: 30_000 });
  await reopenedAb.getByRole("button", { name: /^Switch to restored/u }).click();
  const savedPlayer = reopenedAb.locator("audio[data-ab-current=B]");
  await savedPlayer.evaluate(async (element) => { element.muted = true; await element.play(); });
  await reopenedPage.waitForFunction(() => document.querySelector("audio[data-ab-current=B]")?.currentTime > 0.1);
  await reopenedPage.getByLabel("Comparison artifact ID").fill("missing-audio-comparison");
  await reopenedPage.getByRole("button", { name: "Reopen comparison", exact: true }).click();
  await reopenedPage.locator("[data-failure-code=AUDIO_OUTPUT_NOT_FOUND]").waitFor({ timeout: 15_000 });
  assert.equal(await reopenedPage.locator("[data-audio-result]").count(), 0, "a refused read withdraws the previous result");
  assert.deepEqual(reopenedWrites, [], "reopening playback does not restore or compare again");
  await reopenedPage.close();

  process.stdout.write(`${JSON.stringify({
    event: "restored",
    restored: { artifactId: restored.artifact.artifactId, artifactVersionId: restored.artifact.artifactVersionId, sha256: restored.artifact.sha256 },
    comparisonId: compared.outputId,
    comparisonRequest: compareResponse.request().postDataJSON(),
    snrSource: metrics.source.snrDb, snrRestored: metrics.restored.snrDb,
    clippedSource: metrics.source.clippedSamples, clippedRestored: metrics.restored.clippedSamples,
    verdict: compared.report.verdict.overall, playbackSeconds: playback.time, durationSeconds: durationA,
  })}\n`);
} finally {
  if (browser) await browser.close();
  if (viteProcess.exitCode === null) {
    viteProcess.kill("SIGTERM");
    await Promise.race([
      new Promise((resolve) => viteProcess.once("exit", resolve)),
      delay(5_000),
    ]);
    if (viteProcess.exitCode === null) viteProcess.kill("SIGKILL");
  }
}
