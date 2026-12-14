import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { createServer } from "node:net";
import { dirname, resolve } from "node:path";
import { readFile, realpath } from "node:fs/promises";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { installTestOidc, signInWithConfiguredOidc, testOidcEnvironment } from "./oidc-browser-fixture.mjs";

const appRoot = fileURLToPath(new URL("../", import.meta.url));
const token = requiredEnv("MEDIA_J17_PLAYBACK_TOKEN");
delete process.env.MEDIA_J17_PLAYBACK_TOKEN;
const mediaPort = positivePort(requiredEnv("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT"));
const expectedMasterId = requiredEnv("MEDIA_J17_PLAYBACK_MASTER_ID");
const expectedWavId = requiredEnv("MEDIA_J17_PLAYBACK_WAV_ID");
const expectedWavVersionId = requiredEnv("MEDIA_J17_PLAYBACK_WAV_VERSION_ID");
const expectedWavSha256 = requiredEnv("MEDIA_J17_PLAYBACK_WAV_SHA256");
const viteBinary = requiredEnv("MEDIA_DEV_VITE_BINARY");
const playwrightModule = requiredEnv("MEDIA_DEV_PLAYWRIGHT_MODULE");
const expectedViteVersion = requiredEnv("MEDIA_DEV_VITE_VERSION");
const expectedPlaywrightVersion = "1.63.0";
const expectedChromiumRevision = "1243";
const expectedChromiumVersion = "153.0.8010.12";

function requiredEnv(name) {
  const value = process.env[name]?.trim();
  if (!value) throw new Error(name + " is required for licensed J-17 browser playback.");
  return value;
}

function positivePort(value) {
  const port = Number(value);
  if (!Number.isSafeInteger(port) || port < 1 || port > 65535) {
    throw new Error("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT must be a valid TCP port.");
  }
  return port;
}

async function freeLoopbackPort() {
  return new Promise((resolvePort, rejectPort) => {
    const server = createServer();
    server.once("error", rejectPort);
    server.listen(0, "127.0.0.1", () => {
      const port = server.address().port;
      server.close((error) => error ? rejectPort(error) : resolvePort(port));
    });
  });
}

async function chooseVitePort() {
  const seed = await freeLoopbackPort();
  for (let offset = 0; offset < 100; offset += 1) {
    const candidate = 5400 + ((seed + offset) % 100);
    const available = await new Promise((resolveFree) => {
      const server = createServer();
      server.once("error", () => resolveFree(false));
      server.listen(candidate, "127.0.0.1", () => server.close(() => resolveFree(true)));
    });
    if (available) return candidate;
  }
  throw new Error("No free Vite port in 5400-5499.");
}

async function waitForProcessExit(child, timeoutMs) {
  if (child.exitCode !== null || child.signalCode !== null) return true;
  return await Promise.race([
    new Promise((resolveExit) => child.once("exit", () => resolveExit(true))),
    delay(timeoutMs).then(() => false),
  ]);
}

const vitePackageRoot = dirname(dirname(await realpath(viteBinary)));
const vitePackage = JSON.parse(await readFile(resolve(vitePackageRoot, "package.json"), "utf8"));
assert.equal(vitePackage.version, expectedViteVersion,
  "Vite version mismatch: expected " + expectedViteVersion + ", found " + vitePackage.version);
const playwrightEntry = await realpath(playwrightModule);
const playwrightEntryRoot = dirname(playwrightEntry);
const playwrightEntryPackage = JSON.parse(await readFile(resolve(playwrightEntryRoot, "package.json"), "utf8"));
assert.equal(playwrightEntryPackage.version, expectedPlaywrightVersion,
  "Playwright runner must be " + expectedPlaywrightVersion + ", found " + playwrightEntryPackage.version);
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
  "Chromium revision mismatch: expected " + expectedChromiumRevision + ", found " + pinnedChromium?.revision);
assert.equal(pinnedChromium?.browserVersion, expectedChromiumVersion,
  "Chromium version mismatch: expected " + expectedChromiumVersion + ", found " + pinnedChromium?.browserVersion);
const { chromium } = await import(playwrightModule);
const chromiumBinary = chromium.executablePath();
assert.ok(chromiumBinary.includes("chromium-" + expectedChromiumRevision + "/"),
  "Playwright must select Chromium revision " + expectedChromiumRevision + "; found " + chromiumBinary);
const chromiumVersionOutput = await (async () => {
  const { execFile } = await import("node:child_process");
  return await new Promise((resolveResult, rejectResult) => {
    execFile(chromiumBinary, ["--version"], (error, stdout, stderr) => {
      if (error) rejectResult(error);
      else resolveResult({ stdout, stderr });
    });
  });
})();
assert.ok(chromiumVersionOutput.stdout.includes(expectedChromiumVersion),
  "Chromium binary must be " + expectedChromiumVersion + "; found " + chromiumVersionOutput.stdout.trim());

const vitePort = await chooseVitePort();
const viteEnvironment = {
  ...process.env,
  MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT: String(mediaPort),
  ...testOidcEnvironment(vitePort),
};
delete viteEnvironment.MEDIA_J17_PLAYBACK_TOKEN;
const viteProcess = spawn(process.execPath,
  [viteBinary, "--config", "vite.config.mjs", "--host", "127.0.0.1", "--port", String(vitePort), "--strictPort"], {
    cwd: appRoot,
    env: viteEnvironment,
    stdio: ["ignore", "pipe", "pipe"],
  });
let viteOutput = "";
viteProcess.stdout.setEncoding("utf8").on("data", (chunk) => { viteOutput += chunk; });
viteProcess.stderr.setEncoding("utf8").on("data", (chunk) => { viteOutput += chunk; });

let browser;
let pageToken = token;
try {
  const baseUrl = "http://127.0.0.1:" + vitePort;
  let ready = false;
  for (let attempt = 0; attempt < 80; attempt += 1) {
    if (viteProcess.exitCode !== null) throw new Error("Vite exited before ready: " + viteOutput.slice(-4000));
    try {
      const response = await fetch(baseUrl + "/dev-masters.html");
      if (response.ok) { ready = true; break; }
    } catch { /* Vite is still starting. */ }
    await delay(250);
  }
  assert.equal(ready, true, "Vite did not serve the existing masters page: " + viteOutput.slice(-4000));

  browser = await chromium.launch({ headless: true, args: ["--autoplay-policy=no-user-gesture-required"] });
  const context = await browser.newContext({ viewport: { width: 1200, height: 900 } });
  const page = await context.newPage();
  await installTestOidc(page, vitePort, () => pageToken);
  const pageErrors = [];
  const masterWrites = [];
  const masterReads = [];
  const contentReads = [];
  const contentResponses = [];
  const expectedMasterPath = "/dev/v1/masters/" + encodeURIComponent(expectedMasterId);
  const expectedWavContentPath = "/dev/v1/artifacts/" + encodeURIComponent(expectedWavId) + "/content";
  page.on("pageerror", (error) => pageErrors.push(error.message));
  page.on("request", (request) => {
    const url = new URL(request.url());
    const authorizationMatchesOwner = request.headers().authorization === "Bearer " + token;
    const mastersResource = url.pathname === "/dev/v1/masters" || url.pathname.startsWith("/dev/v1/masters/");
    if (mastersResource && request.method() !== "GET") {
      masterWrites.push({ method: request.method(), path: url.pathname });
    }
    if (mastersResource && request.method() === "GET") {
      masterReads.push({ path: url.pathname, authorizationMatchesOwner });
    }
    if (request.method() === "GET" && /^\/dev\/v1\/artifacts\/[^/]+\/content$/u.test(url.pathname)) {
      contentReads.push({
        path: url.pathname,
        versionId: url.searchParams.get("versionId"),
        ifMatch: request.headers()["if-match"],
        authorizationMatchesOwner,
      });
    }
  });
  page.on("response", (response) => {
    const url = new URL(response.url());
    if (response.request().method() === "GET" && /^\/dev\/v1\/artifacts\/[^/]+\/content$/u.test(url.pathname)) {
      contentResponses.push({ path: url.pathname, status: response.status() });
    }
  });

  await page.goto(baseUrl + "/dev-masters.html", { waitUntil: "networkidle" });
  await signInWithConfiguredOidc(page);
  await page.getByRole("heading", { name: "Stems, foley and master", level: 2 }).waitFor({ timeout: 30_000 });
  await page.getByLabel("Master report ID").fill(expectedMasterId);
  const reopenResponsePromise = page.waitForResponse((response) =>
    response.request().method() === "GET" && new URL(response.url()).pathname === expectedMasterPath, { timeout: 30_000 });
  await page.getByRole("button", { name: "Reopen master", exact: true }).click();
  const reopenResponse = await reopenResponsePromise;
  assert.equal(reopenResponse.status(), 200, await reopenResponse.text());
  const master = await reopenResponse.json();
  assert.equal(master.masterId, expectedMasterId);
  assert.equal(master.wav.artifactId, expectedWavId);
  assert.equal(master.wav.artifactVersionId, expectedWavVersionId);
  assert.equal(master.wav.sha256, expectedWavSha256);
  assert.equal(master.wav.contentType, "audio/wav");
  assert.equal(master.report.format.sampleRate, 48_000);
  assert.equal(master.report.format.channels, 2);
  assert.equal(master.report.format.bitsPerSample, 16);
  assert.equal(master.report.format.frames, 192_000);
  assert.equal(master.report.format.durationSeconds, 4);

  const result = page.locator("[data-master-result]");
  await result.waitFor({ timeout: 15_000 });
  assert.equal(await result.locator("audio").count(), 0, "no audio exists before exact-version verification");
  await result.getByRole("button", { name: /Load the WAV master/u }).click();
  await result.locator("[data-playback-kind='WAV']")
    .getByText(/Bytes verified against the registered version/u).waitFor({ timeout: 30_000 });
  const playbackStatus = await result.locator("[data-playback-kind='WAV'] [data-playback-status]").textContent();
  assert.ok(playbackStatus.includes(expectedWavSha256), "the verified status carries the exact registered WAV digest");
  const audio = result.locator("audio[data-verified-preview='master-wav']");
  await audio.waitFor({ timeout: 15_000 });
  assert.match(await audio.getAttribute("src"), /^blob:/u);
  await audio.evaluate((element) => new Promise((resolveMetadata, rejectMetadata) => {
    if (element.readyState >= 1) return resolveMetadata();
    element.addEventListener("loadedmetadata", resolveMetadata, { once: true });
    element.addEventListener("error", () => rejectMetadata(new Error(
      "licensed WAV decode failed: " + element.error?.code + " " + element.error?.message)), { once: true });
    setTimeout(() => rejectMetadata(new Error("licensed WAV metadata did not load")), 15_000);
  }));
  const expectedDurationSeconds = master.report.format.frames / 48_000;
  const playback = await audio.evaluate(async (element) => {
    element.muted = true;
    await element.play();
    const startTime = element.currentTime;
    const deadline = performance.now() + 5_000;
    try {
      while (element.currentTime - startTime <= 0.3 && performance.now() < deadline) {
        await new Promise((resolvePlayback) => setTimeout(resolvePlayback, 50));
      }
      return { durationSeconds: element.duration, advancedSeconds: element.currentTime - startTime };
    } finally {
      element.pause();
    }
  });
  assert.ok(Math.abs(playback.durationSeconds - expectedDurationSeconds) < 0.02,
    "browser duration " + playback.durationSeconds + "s matches the report " + expectedDurationSeconds + "s");
  assert.ok(playback.advancedSeconds > 0.3,
    "verified licensed master playback must advance; got " + playback.advancedSeconds + " seconds");
  assert.deepEqual(contentReads, [{
    path: expectedWavContentPath,
    versionId: expectedWavVersionId,
    ifMatch: "sha256:" + expectedWavSha256,
    authorizationMatchesOwner: true,
  }], "the UI reads only the exact registered WAV version and digest");
  assert.deepEqual(contentResponses, [{ path: expectedWavContentPath, status: 200 }],
    "the exact registered WAV content read succeeds");
  const selectedMasterReads = masterReads.filter((read) => read.path === expectedMasterPath);
  const otherMasterReads = masterReads.filter((read) => read.path !== expectedMasterPath);
  assert.deepEqual(selectedMasterReads, [{ path: expectedMasterPath, authorizationMatchesOwner: true }],
    "the selected existing master is reopened exactly once with the same owner bearer");
  assert.deepEqual(otherMasterReads, [{ path: "/dev/v1/masters/status", authorizationMatchesOwner: true }],
    "only the existing panel's authenticated capability-status read accompanies master reopen");
  assert.deepEqual(masterWrites, [], "playback reopens the existing master without remastering");
  assert.deepEqual(pageErrors, [], "browser page errors");
  console.log(JSON.stringify({
    event: "licensed-master-playback-verified",
    masterId: expectedMasterId,
    wavArtifactId: expectedWavId,
    wavArtifactVersionId: expectedWavVersionId,
    wavSha256: expectedWavSha256,
    durationSeconds: playback.durationSeconds,
    advancedSeconds: playback.advancedSeconds,
    masterReadCount: selectedMasterReads.length,
    masterReadAuthorizedAsOwner: selectedMasterReads[0].authorizationMatchesOwner,
    mastersResourceGetCount: masterReads.length,
    exactVersionReadCount: contentReads.length,
    exactContentReadAuthorizedAsOwner: contentReads[0].authorizationMatchesOwner,
    exactContentResponseStatus: contentResponses[0].status,
    masterWriteCount: masterWrites.length,
  }));
  pageToken = "discarded-j17-playback-session";
  await browser.close();
  browser = undefined;
} finally {
  pageToken = "discarded-j17-playback-session";
  if (browser) await browser.close().catch(() => undefined);
  if (viteProcess.pid !== undefined && viteProcess.exitCode === null && viteProcess.signalCode === null) {
    viteProcess.kill("SIGTERM");
    if (!(await waitForProcessExit(viteProcess, 3_000))) {
      if (viteProcess.exitCode === null && viteProcess.signalCode === null) viteProcess.kill("SIGKILL");
      await waitForProcessExit(viteProcess, 3_000);
    }
  }
}
