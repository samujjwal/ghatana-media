import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { execFile as execFileCallback, spawn } from "node:child_process";
import { createInterface } from "node:readline";
import { promisify } from "node:util";
import { readFile, realpath, writeFile } from "node:fs/promises";
import { dirname, resolve } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { assertStudioKeyboardAction } from "./studio-keyboard-check.mjs";
import { comparePngBuffers } from "../../media-experience-explorer/test/png-visual-diff.mjs";

const required = (name) => {
  const value = process.env[name]?.trim();
  assert.ok(value, name + " is required");
  return value;
};
const issuer = required("VITE_MEDIA_OIDC_ISSUER");
const clientId = required("VITE_MEDIA_OIDC_CLIENT_ID");
const token = required("MEDIA_J12_STUDIO_TEST_ACCESS_TOKEN");
const port = Number(required("MEDIA_J01_STUDIO_PORT"));
const projectId = required("MEDIA_J12_STUDIO_PROJECT_ID");
const tenant = required("MEDIA_J01_OWNER_TENANT");
const proxyPort = required("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT");
const vite = required("MEDIA_DEV_VITE_BINARY");
const { chromium } = await import(required("MEDIA_DEV_PLAYWRIGHT_MODULE"));
assert.equal(process.platform, "linux");
assert.equal(process.arch, "x64");
const visualContract = JSON.parse(await readFile(new URL("./visual-baselines/media-studio-j12.json", import.meta.url), "utf8"));
assert.deepEqual(visualContract.browser, { name: "Chromium", version: "153.0.8010.12", revision: "1243" });
assert.equal(visualContract.playwrightVersion, "1.63.0");
const playwrightPackage = JSON.parse(await readFile(resolve(dirname(await realpath(required("MEDIA_DEV_PLAYWRIGHT_MODULE"))), "package.json"), "utf8"));
assert.equal(playwrightPackage.name, "playwright");
assert.equal(playwrightPackage.version, visualContract.playwrightVersion);
assert.deepEqual(visualContract.runtime, { platform: process.platform, architecture: process.arch });
assert.deepEqual(visualContract.render, { viewport: { width: 375, height: 812 }, deviceScaleFactor: 1,
  locale: "en-US", timezoneId: "UTC", colorScheme: "light", reducedMotion: "reduce", fullPage: false,
  animations: "disabled", caret: "hidden", maskColor: "#ff00ff" });
assert.deepEqual(visualContract.snapshots, ["animation-preview-frame-47.png"]);
assert.equal(visualContract.snapshotCapture["animation-preview-frame-47.png"], "animation-example-canvas-frame-47");
assert.ok(chromium.executablePath().includes("chromium-1243/"));
assert.match((await promisify(execFileCallback)(chromium.executablePath(), ["--version"])).stdout, /153\.0\.8010\.12/u);
assert.ok(Number.isInteger(port) && port > 0 && port <= 65535);
const env = { ...process.env };
delete env.MEDIA_J12_STUDIO_TEST_ACCESS_TOKEN;
const server = spawn(process.execPath, [vite, "--host", "127.0.0.1", "--port", String(port), "--strictPort"],
  { cwd: new URL("../", import.meta.url), env, stdio: ["ignore", "pipe", "pipe"] });
let logs = "";
server.stdout.on("data", (chunk) => { logs += chunk; });
server.stderr.on("data", (chunk) => { logs += chunk; });
const emit = (event) => process.stdout.write(JSON.stringify(event) + "\n");
const lines = createInterface({ input: process.stdin, crlfDelay: Infinity });
const input = lines[Symbol.asyncIterator]();
let browser;
try {
  const origin = `http://127.0.0.1:${port}`;
  for (let attempt = 0; ; attempt++) {
    try { if ((await fetch(origin)).ok) break; } catch { /* Vite is starting. */ }
    assert.ok(attempt < 100 && server.exitCode === null, "Studio failed to start: " + logs.slice(-4000));
    await delay(250);
  }
  browser = await chromium.launch({ headless: true });
  const page = await browser.newPage({ viewport: { width: 375, height: 812 }, deviceScaleFactor: 1,
    locale: "en-US", timezoneId: "UTC", colorScheme: "light", reducedMotion: "reduce" });
  page.setDefaultTimeout(45000);
  let challenge;
  const code = "studio-j12-" + createHash("sha256").update(token).digest("hex").slice(0, 20);
  await page.route(issuer + "/.well-known/openid-configuration", (route) => route.fulfill({ json: {
    issuer, authorization_endpoint: issuer + "/authorize", token_endpoint: issuer + "/token",
  } }));
  await page.route(issuer + "/authorize**", async (route) => {
    const url = new URL(route.request().url());
    assert.equal(url.searchParams.get("client_id"), clientId);
    assert.equal(url.searchParams.get("code_challenge_method"), "S256");
    challenge = url.searchParams.get("code_challenge");
    assert.ok(challenge);
    const redirect = new URL(url.searchParams.get("redirect_uri"));
    redirect.searchParams.set("code", code);
    redirect.searchParams.set("state", url.searchParams.get("state"));
    await route.fulfill({ status: 302, headers: { location: redirect.toString() } });
  });
  await page.route(issuer + "/token", async (route) => {
    const form = new URLSearchParams(route.request().postData() ?? "");
    assert.equal(form.get("code"), code);
    assert.equal(createHash("sha256").update(form.get("code_verifier") ?? "").digest("base64url"), challenge);
    await route.fulfill({ json: { access_token: token, token_type: "Bearer", expires_in: 300 } });
  });
  const errors = [];
  page.on("pageerror", (error) => errors.push(error.message));
  page.on("response", (response) => {
    const path = new URL(response.url()).pathname;
    if (path.startsWith("/dev/v1/animations/") && response.status() >= 400) {
      process.stderr.write(`Studio animation ${path}: HTTP ${response.status()}\n`);
    }
  });
  await page.goto(origin);
  const context = page.waitForResponse((r) => new URL(r.url()).pathname === "/dev/v1/context" && r.request().method() === "GET");
  await page.getByRole("button", { name: "Sign in with your organization" }).click();
  const contextResponse = await context;
  assert.equal(contextResponse.status(), 200);
  const identity = await contextResponse.json();
  assert.equal(identity.tenantId, tenant);
  await page.getByRole("button", { name: "Confirm workspace", exact: true }).click();
  await page.getByLabel("Project ID", { exact: true }).fill(projectId);
  const projectRead = page.waitForResponse((r) => new URL(r.url()).pathname === "/dev/v1/projects/" + projectId && r.request().method() === "GET");
  await page.getByRole("button", { name: "Open project by ID", exact: true }).click();
  assert.equal((await projectRead).status(), 200);
  await page.getByText("2D animation workspace", { exact: true }).click();
  const panel = page.locator("[data-animation-state]");
  await panel.waitFor();
  await page.waitForFunction(() => document.querySelector("[data-animation-state]")?.getAttribute("data-animation-state") !== "loading");
  assert.equal(await panel.getAttribute("data-animation-state"), "loaded", await panel.textContent());
  assert.equal(await panel.getByRole("button", { name: "Render", exact: true }).isEnabled(), true, await panel.textContent());
  await panel.getByRole("button", { name: "Load the example scene" }).click();
  const previewFrame = panel.getByRole("slider", { name: /Preview frame:/u });
  await previewFrame.focus();
  await previewFrame.press("End");
  const canvas = panel.getByRole("img", { name: "Approximate preview of frame 47" });
  await canvas.waitFor();
  await page.evaluate(async () => { await document.fonts.ready; });
  const screenshot = await canvas.screenshot({ animations: "disabled", caret: "hide" });
  const baseline = new URL("./visual-baselines/animation-preview-frame-47.png", import.meta.url);
  if (process.env.MEDIA_STUDIO_UPDATE_J12_VISUAL_BASELINE === "animation-preview-frame-47.png") {
    await writeFile(baseline, screenshot);
  } else {
    assert.ok(!process.env.MEDIA_STUDIO_UPDATE_J12_VISUAL_BASELINE, "Unknown J12 baseline update");
  }
  const expected = await readFile(baseline);
  if (!screenshot.equals(expected)) {
    const pixels = comparePngBuffers(expected, screenshot);
    const diagnosticDirectory = process.env.MEDIA_STUDIO_J12_VISUAL_DIAGNOSTIC_DIR?.trim();
    if (diagnosticDirectory) {
      const geometry = await canvas.evaluate((element) => {
        const rect = element.getBoundingClientRect();
        const style = getComputedStyle(element);
        return { tag: element.tagName, width: rect.width, height: rect.height, x: rect.x, y: rect.y,
          border: style.border, padding: style.padding, outline: style.outline, background: style.backgroundColor,
          children: [...element.children].map(child => child.tagName) };
      });
      await writeFile(resolve(diagnosticDirectory, "actual.png"), screenshot);
      await writeFile(resolve(diagnosticDirectory, "geometry.json"), JSON.stringify(geometry, null, 2));
    }
    assert.equal(pixels.differingPixels, 0, "Animation preview differs from the reviewed pinned pixel baseline "
      + `(${pixels.differingPixels} pixels; bounds=${JSON.stringify(pixels.bounds)}; `
      + `max channel delta=${pixels.maximumChannelDelta}; expected sha256=${createHash("sha256").update(expected).digest("hex")}; `
      + `actual sha256=${createHash("sha256").update(screenshot).digest("hex")})`);
  }
  const renderResponse = page.waitForResponse((r) => new URL(r.url()).pathname === "/dev/v1/animations/renders" && r.request().method() === "POST", { timeout: 120000 });
  renderResponse.catch(() => {});
  await assertStudioKeyboardAction(page, panel.getByRole("button", { name: "Render", exact: true }), "J12 render animation");
  await panel.getByRole("button", { name: "Render", exact: true }).click();
  const response = await renderResponse;
  assert.equal(response.status(), 201, await response.text());
  const rendered = await response.json();
  const renderId = rendered.renderId;
  assert.ok(renderId && rendered.video?.sha256 && rendered.manifestArtifact?.sha256);
  await page.locator("[data-render-result]").waitFor({ timeout: 120000 });
  async function verifyOutputs() {
    for (const [label, selector, expected] of [
      ["Load the video (verify bytes first)", "[data-playback-state=verified]", rendered.video.sha256],
      ["Load the frame manifest (verify bytes first)", "[data-manifest-state=verified]", rendered.manifestArtifact.sha256],
    ]) {
      await panel.getByRole("button", { name: label, exact: true }).click();
      const verified = panel.locator(selector);
      await verified.waitFor({ timeout: 60000 });
      assert.ok((await verified.textContent()).includes(expected));
    }
    const video = panel.locator("video[data-verified-preview=animation-video]");
    await video.waitFor();
    const playback = await video.evaluate(async (element) => {
      await element.play();
      await new Promise((resolve) => setTimeout(resolve, 700));
      element.pause();
      return { time: element.currentTime, width: element.videoWidth };
    });
    assert.ok(playback.time > 0.3);
    assert.equal(playback.width, 320);
  }
  await verifyOutputs();
  emit({ event: "rendered", renderId, video: rendered.video, manifestArtifact: rendered.manifestArtifact,
    frameSetSha256: rendered.manifest.frameSetSha256 });
  const restart = await input.next();
  assert.equal(restart.value, "RESTARTED");
  await panel.getByLabel("Render ID", { exact: true }).fill(renderId);
  const reopened = page.waitForResponse((r) => new URL(r.url()).pathname === "/dev/v1/animations/renders/" + renderId && r.request().method() === "GET");
  await panel.getByRole("button", { name: "Reopen render" }).click();
  const readback = await reopened;
  assert.equal(readback.status(), 200);
  const body = await readback.json();
  assert.deepEqual(body.video, rendered.video);
  assert.deepEqual(body.manifestArtifact, rendered.manifestArtifact);
  await panel.locator("[data-render-result]").waitFor();
  await verifyOutputs();
  assert.deepEqual(errors, []);
  emit({ event: "reopened", renderId });
} finally {
  if (browser) await browser.close();
  lines.close();
  server.kill("SIGTERM");
  await Promise.race([new Promise((resolve) => server.once("exit", resolve)), delay(5000)]);
  if (server.exitCode === null) server.kill("SIGKILL");
}
