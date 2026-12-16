import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { createServer } from "node:net";
import { readFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import { setTimeout as delay } from "node:timers/promises";
import { installTestOidc, signInWithConfiguredOidc, testOidcEnvironment } from "./oidc-browser-fixture.mjs";

const config = JSON.parse(await readFile(process.env.MEDIA_DEV_SPATIAL_CONFIG, "utf8"));
const { chromium } = await import(process.env.MEDIA_DEV_PLAYWRIGHT_MODULE);
const app = fileURLToPath(new URL("../", import.meta.url));
const port = await new Promise((resolve, reject) => {
  const server = createServer();
  server.once("error", reject);
  server.listen(0, "127.0.0.1", () => { const number = server.address().port; server.close(() => resolve(number)); });
});
const origin = `http://127.0.0.1:${port}`;
const env = { ...process.env, MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT: String(config.hostPort), ...testOidcEnvironment(port) };
delete env.MEDIA_DEV_SPATIAL_CONFIG;
const vite = spawn(process.execPath, ["node_modules/vite/bin/vite.js", "--config", "vite.config.mjs", "--host", "127.0.0.1",
  "--port", String(port), "--strictPort"], { cwd: app, env, stdio: ["ignore", 2, 2] });
const url = `${origin}/dev-spatial-preview.html`;
let browser;
try {
  let ready = false;
  for (let i = 0; i < 80 && vite.exitCode === null; i++) {
    try { if ((await fetch(url)).ok) { ready = true; break; } } catch { /* Wait for Vite to start. */ }
    await delay(250);
  }
  assert.equal(ready, true, "the actual Explorer page is served");
  const chromiumBinary = process.env.MEDIA_DEV_CHROMIUM_BINARY;
  browser = await chromium.launch({ headless: true, args: ["--enable-unsafe-swiftshader"],
    ...(chromiumBinary ? { executablePath: chromiumBinary } : {}) });
  const page = await browser.newPage();
  const errors = [];
  const requests = [];
  page.on("pageerror", (error) => errors.push(error.message));
  page.on("request", (request) => {
    if (new URL(request.url()).pathname.startsWith("/dev/v1/")) requests.push(request);
  });
  await installTestOidc(page, port, () => config.token);
  await page.goto(url);
  await signInWithConfiguredOidc(page);
  const open = async (id) => {
    await page.getByLabel("Known 360 export ID").fill(id);
    await page.getByRole("button", { name: "Open verified 360 export" }).click();
  };
  const canvas = page.locator("#spatial-canvas[data-preview-ready]");
  const exportResponse = page.waitForResponse((response) =>
    new URL(response.url()).pathname === `/dev/v1/spatial/exports/${config.exportId}`);
  await open(config.exportId);
  const exportMetadata = await (await exportResponse).json();
  await canvas.waitFor();
  const source = exportMetadata.lineage.source;
  const timeline = exportMetadata.lineage.verification.timeline;
  assert.equal(await page.locator("#spatial-source").textContent(), `${source.artifactId}@${source.artifactVersionId}`);
  assert.equal(await page.locator("#spatial-source-digest").textContent(), source.sha256);
  assert.equal(await page.locator("#spatial-frame-count").textContent(), String(timeline.frameCount));
  assert.equal(await page.locator("#spatial-time-bases").textContent(), `${timeline.sourceTimeBase} / ${timeline.outputTimeBase}`);
  assert.equal(await page.getByLabel("Yaw", { exact: true }).inputValue(), String(config.expectedYaw));
  assert.equal(await page.getByLabel("Pitch", { exact: true }).inputValue(), "-15.25");

  const center = async () => {
    const png = await canvas.screenshot();
    return page.evaluate(async (encoded) => {
      const image = await createImageBitmap(new Blob([Uint8Array.from(atob(encoded), (c) => c.charCodeAt(0))], { type: "image/png" }));
      const view = new OffscreenCanvas(image.width, image.height).getContext("2d");
      view.drawImage(image, 0, 0);
      const color = Array.from(view.getImageData(image.width >> 1, image.height >> 1, 1, 1).data.slice(0, 3));
      image.close();
      return color;
    }, png.toString("base64"));
  };
  await page.getByLabel("Video time").fill(String(config.frameTime));
  await page.waitForFunction((target) => {
    const video = document.querySelector("#spatial-video");
    return !video.seeking && Math.abs(video.currentTime - target) < 0.01;
  }, config.frameTime);
  for (const marker of config.markers) {
    await page.getByLabel("Yaw", { exact: true }).fill(String(marker.yaw));
    await page.getByLabel("Pitch", { exact: true }).fill(String(marker.pitch));
    const actual = await center();
    assert.ok(actual.every((channel, i) => Math.abs(channel - marker.rgb[i]) < 45), `${marker.name} at center: ${actual}`);
  }
  assert.ok(requests.every((request) => request.method() === "GET"), "preview never writes or rerenders");
  const content = requests.find((request) => new URL(request.url()).pathname === `/dev/v1/artifacts/${config.exportId}/content`);
  assert.equal(new URL(content.url()).searchParams.get("versionId"), config.version);
  assert.equal(content.headers()["if-match"], `sha256:${config.sha256}`);

  // A metadata substitution must clear the previous canvas without fetching media again.
  const route = `**/dev/v1/spatial/exports/${config.exportId}`;
  await page.route(route, async (intercept) => {
    const response = await intercept.fetch();
    const body = await response.json();
    body.lineage.verification.sideData.projection = "cubemap";
    await intercept.fulfill({ response, json: body });
  });
  await open(config.exportId);
  await page.getByText(/did not contain a verified supported 360 projection/u).waitFor();
  assert.equal(await canvas.count(), 0);
  assert.equal(await page.locator("#spatial-source").textContent(), "");
  assert.equal(requests.filter((request) => new URL(request.url()).pathname.endsWith("/content")).length, 1);
  await page.unroute(route);
  // A late response for a discarded page must not restore the video, even if a fetch
  // implementation resolves despite cancellation.
  await page.evaluate(() => {
    const fetchHost = window.fetch.bind(window);
    window.fetch = async (input, options) => {
      const response = await fetchHost(input, { ...options, signal: undefined });
      if (String(input).startsWith("/dev/v1/spatial/exports/")) {
        window.dispatchEvent(new PageTransitionEvent("pagehide"));
      }
      return response;
    };
  });
  const metadata = page.waitForResponse((response) => response.url().endsWith(`/spatial/exports/${config.exportId}`));
  await open(config.exportId);
  assert.equal((await metadata).status(), 200);
  await page.waitForFunction(() => !document.querySelector("#spatial-open button").disabled);
  assert.equal(await canvas.count(), 0);
  assert.equal(requests.filter((request) => new URL(request.url()).pathname.endsWith("/content")).length, 1);

  assert.deepEqual(errors, []);
  process.stdout.write(`${JSON.stringify({ ok: true, orientationMarkers: config.markers.length, exactVersion: config.version,
    browserVersion: browser.version() })}\n`);
} finally {
  await browser?.close();
  vite.kill();
}
