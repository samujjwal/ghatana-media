import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { execFile as execFileCallback } from "node:child_process";
import { constants as fsConstants, createReadStream } from "node:fs";
import { access, readFile, realpath, stat } from "node:fs/promises";
import { createServer } from "node:http";
import { delimiter, dirname, resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { promisify } from "node:util";

const execFile = promisify(execFileCallback);
const SHA256 = /^[a-f0-9]{64}$/u;
const PLAYWRIGHT_VERSION = "1.63.0";
const CHROMIUM_REVISION = "1243";
const CHROMIUM_VERSION = "153.0.8010.12";
const EXPECTED_WIDTH = 640;
const EXPECTED_HEIGHT = 360;
const MIN_ADVANCED_FRAMES = 3;

/** Validate the exact downloaded bytes and browser-observed playback evidence for the J18 profile. */
export function assertJ18PlaybackEvidence(evidence, expectedSha256) {
  assert.match(expectedSha256, SHA256, "expected J18 digest must be a bare lowercase SHA-256");
  assert.equal(evidence.sha256, expectedSha256, "browser input must be the exact downloaded J18 artifact bytes");
  assert.equal(evidence.width, EXPECTED_WIDTH, "J18 playback width must match the fixed profile");
  assert.equal(evidence.height, EXPECTED_HEIGHT, "J18 playback height must match the fixed profile");
  assert.ok(Number.isFinite(evidence.durationSeconds) && evidence.durationSeconds > 0,
    "browser must decode a positive media duration");
  assert.ok(Number.isFinite(evidence.initialTimeSeconds), "initial media time must be finite");
  assert.ok(Number.isFinite(evidence.advancedTimeSeconds)
    && evidence.advancedTimeSeconds > evidence.initialTimeSeconds,
  "HTML video playback must advance its media time");
  assert.ok(evidence.frames?.length >= MIN_ADVANCED_FRAMES,
    `browser must present at least ${MIN_ADVANCED_FRAMES} video frames`);
  let previousMediaTime = -1;
  let previousPresentedFrames = -1;
  for (const [index, frame] of evidence.frames.entries()) {
    assert.ok(Number.isFinite(frame.mediaTime) && frame.mediaTime > previousMediaTime,
      `video frame ${index} must advance presentation time`);
    assert.ok(Number.isSafeInteger(frame.presentedFrames) && frame.presentedFrames > previousPresentedFrames,
      `video frame ${index} must advance the browser's presented-frame counter`);
    assert.ok(frame.mediaTime < evidence.durationSeconds,
      `video frame ${index} must be inside the decoded media duration`);
    previousMediaTime = frame.mediaTime;
    previousPresentedFrames = frame.presentedFrames;
  }
  assert.ok(Number.isSafeInteger(evidence.totalVideoFrames) && evidence.totalVideoFrames >= MIN_ADVANCED_FRAMES,
    "browser playback quality must report decoded video frames");
  return evidence;
}

/** Keep browser identity/version evidence alongside playback results for pinned and system-Chrome runs. */
export function assertJ18PlaybackBrowserEvidence(evidence) {
  assert.equal(evidence.playwrightVersion, PLAYWRIGHT_VERSION,
    "J18 browser check must use the repository's installed Playwright version");
  assert.ok(typeof evidence.executablePath === "string" && evidence.executablePath.length > 0,
    "browser executable path is required as run evidence");
  assert.match(evidence.browserVersion ?? "", /^\d+(?:\.\d+){3}$/u,
    "browser version evidence must be a four-part version");
  if (evidence.kind === "PLAYWRIGHT_PINNED_CHROMIUM") {
    assert.equal(evidence.chromiumRevision, CHROMIUM_REVISION);
    assert.equal(evidence.browserVersion, CHROMIUM_VERSION);
  } else {
    assert.equal(evidence.kind, "SYSTEM_GOOGLE_CHROME", "browser kind must identify the installed executable");
  }
  return evidence;
}

function requiredEnv(name) {
  const value = process.env[name]?.trim();
  if (!value) throw new Error(`${name} is required for the J18 browser playback check`);
  return value;
}

async function selectChromiumExecutable(playwrightModule) {
  const playwrightEntry = await realpath(playwrightModule);
  const playwrightEntryRoot = dirname(playwrightEntry);
  const playwrightEntryPackage = JSON.parse(await readFile(resolve(playwrightEntryRoot, "package.json"), "utf8"));
  assert.equal(playwrightEntryPackage.version, PLAYWRIGHT_VERSION,
    `Playwright runner must be ${PLAYWRIGHT_VERSION}`);
  const playwrightRuntimeRoot = playwrightEntryPackage.name === "@playwright/test"
    ? resolve(playwrightEntryRoot, "node_modules/playwright")
    : playwrightEntryRoot;
  const playwrightRuntime = JSON.parse(await readFile(resolve(playwrightRuntimeRoot, "package.json"), "utf8"));
  const playwrightCoreRoot = resolve(playwrightRuntimeRoot, "../playwright-core");
  const playwrightCore = JSON.parse(await readFile(resolve(playwrightCoreRoot, "package.json"), "utf8"));
  const browserManifest = JSON.parse(await readFile(resolve(playwrightCoreRoot, "browsers.json"), "utf8"));
  const chromiumPin = browserManifest.browsers.find((browser) => browser.name === "chromium");
  assert.equal(playwrightRuntime.version, PLAYWRIGHT_VERSION);
  assert.equal(playwrightCore.version, PLAYWRIGHT_VERSION);
  assert.equal(chromiumPin?.revision, CHROMIUM_REVISION);
  assert.equal(chromiumPin?.browserVersion, CHROMIUM_VERSION);

  const { chromium } = await import(playwrightEntry);
  const chromiumBinary = chromium.executablePath();
  if (await isExecutableFile(chromiumBinary)) {
    assert.ok(chromiumBinary.includes(`chromium-${CHROMIUM_REVISION}/`),
      `Playwright must select its pinned Chromium ${CHROMIUM_REVISION}`);
    const version = await execFile(chromiumBinary, ["--version"]);
    assert.ok(version.stdout.includes(CHROMIUM_VERSION), `pinned Chromium must be ${CHROMIUM_VERSION}`);
    return {
      chromium,
      browserEvidence: assertJ18PlaybackBrowserEvidence({
        kind: "PLAYWRIGHT_PINNED_CHROMIUM",
        executablePath: chromiumBinary,
        browserVersion: CHROMIUM_VERSION,
        playwrightVersion: PLAYWRIGHT_VERSION,
        chromiumRevision: CHROMIUM_REVISION,
      }),
    };
  }

  const systemChrome = await findGoogleChrome();
  assert.ok(systemChrome,
    `pinned Chromium is absent and neither google-chrome nor google-chrome-stable is installed on PATH`);
  const version = await execFile(systemChrome, ["--version"]);
  const versionMatch = /\bGoogle Chrome(?: for Testing)?\s+(\d+(?:\.\d+){3})\b/u.exec(version.stdout);
  assert.ok(versionMatch, `installed Google Chrome did not report a version: ${version.stdout.trim()}`);
  return {
    chromium,
    browserEvidence: assertJ18PlaybackBrowserEvidence({
      kind: "SYSTEM_GOOGLE_CHROME",
      executablePath: systemChrome,
      browserVersion: versionMatch[1],
      playwrightVersion: PLAYWRIGHT_VERSION,
      expectedPinnedChromiumRevision: CHROMIUM_REVISION,
    }),
  };
}

async function isExecutableFile(filePath) {
  try {
    const file = await stat(filePath);
    await access(filePath, fsConstants.X_OK);
    return file.isFile();
  } catch {
    return false;
  }
}

async function findGoogleChrome() {
  for (const executable of ["google-chrome", "google-chrome-stable"]) {
    for (const directory of (process.env.PATH ?? "").split(delimiter).filter(Boolean)) {
      const candidate = resolve(directory, executable);
      if (await isExecutableFile(candidate)) return realpath(candidate);
    }
  }
  return null;
}

function mediaServer(videoPath, contentLength) {
  return createServer((request, response) => {
    if (request.url === "/") {
      response.writeHead(200, { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store" });
      response.end(`<!doctype html><meta charset="utf-8"><title>J18 playback</title>
        <video id="j18-output" src="/j18-output.mp4" muted playsinline preload="auto"></video>`);
      return;
    }
    if (request.url !== "/j18-output.mp4" || !["GET", "HEAD"].includes(request.method ?? "")) {
      response.writeHead(404).end();
      return;
    }

    const range = request.headers.range;
    let start = 0;
    let end = contentLength - 1;
    if (range) {
      const match = /^bytes=(\d+)-(\d*)$/u.exec(range);
      if (!match) {
        response.writeHead(416, { "Content-Range": `bytes */${contentLength}` }).end();
        return;
      }
      start = Number(match[1]);
      end = match[2] ? Number(match[2]) : end;
      if (!Number.isSafeInteger(start) || !Number.isSafeInteger(end) || start > end || start >= contentLength) {
        response.writeHead(416, { "Content-Range": `bytes */${contentLength}` }).end();
        return;
      }
      end = Math.min(end, contentLength - 1);
      response.writeHead(206, {
        "Accept-Ranges": "bytes",
        "Content-Length": String(end - start + 1),
        "Content-Range": `bytes ${start}-${end}/${contentLength}`,
        "Content-Type": "video/mp4",
        "Cache-Control": "no-store",
      });
    } else {
      response.writeHead(200, {
        "Accept-Ranges": "bytes",
        "Content-Length": String(contentLength),
        "Content-Type": "video/mp4",
        "Cache-Control": "no-store",
      });
    }
    if (request.method === "HEAD") {
      response.end();
      return;
    }
    const stream = createReadStream(videoPath, { start, end });
    stream.on("error", () => response.destroy());
    stream.pipe(response);
  });
}

async function waitForServer(server) {
  await new Promise((resolveListen, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", resolveListen);
  });
  const address = server.address();
  assert.ok(address && typeof address === "object", "loopback media server must have a TCP address");
  return `http://127.0.0.1:${address.port}/`;
}

async function observePlayback(page) {
  return page.evaluate(async () => {
    const video = document.querySelector("#j18-output");
    if (!(video instanceof HTMLVideoElement)) throw new Error("J18 HTML video element is missing");
    const fail = (event) => new Error(`browser could not decode J18 MP4 (media error ${event?.target?.error?.code ?? "unknown"})`);
    await new Promise((resolveLoad, rejectLoad) => {
      if (video.readyState >= HTMLMediaElement.HAVE_METADATA) return resolveLoad();
      const timeout = setTimeout(() => rejectLoad(new Error("J18 video metadata did not load")), 15_000);
      video.addEventListener("loadedmetadata", () => { clearTimeout(timeout); resolveLoad(); }, { once: true });
      video.addEventListener("error", (event) => { clearTimeout(timeout); rejectLoad(fail(event)); }, { once: true });
    });

    const initialTimeSeconds = video.currentTime;
    const frames = await new Promise(async (resolveFrames, rejectFrames) => {
      const presented = [];
      const timeout = setTimeout(() => rejectFrames(new Error("J18 video did not advance through three frames")), 15_000);
      const frameCallback = (_now, metadata) => {
        presented.push({ mediaTime: metadata.mediaTime, presentedFrames: metadata.presentedFrames });
        if (presented.length >= 3) {
          clearTimeout(timeout);
          resolveFrames(presented);
          return;
        }
        video.requestVideoFrameCallback(frameCallback);
      };
      if (typeof video.requestVideoFrameCallback !== "function") {
        clearTimeout(timeout);
        rejectFrames(new Error("pinned Chromium does not provide requestVideoFrameCallback"));
        return;
      }
      video.requestVideoFrameCallback(frameCallback);
      try {
        await video.play();
      } catch (failure) {
        clearTimeout(timeout);
        rejectFrames(failure);
      }
    });
    const advancedTimeSeconds = video.currentTime;
    video.pause();
    return {
      width: video.videoWidth,
      height: video.videoHeight,
      durationSeconds: video.duration,
      initialTimeSeconds,
      advancedTimeSeconds,
      frames,
      totalVideoFrames: video.getVideoPlaybackQuality().totalVideoFrames,
    };
  });
}

async function main() {
  const [videoArgument, expectedSha256] = process.argv.slice(2);
  assert.equal(process.argv.length - 2, 2, "usage: node media-dev-j18-playback-browser.mjs <downloaded.mp4> <sha256>");
  assert.match(expectedSha256, SHA256, "expected J18 digest must be a bare lowercase SHA-256");
  const videoPath = await realpath(videoArgument);
  const videoStat = await stat(videoPath);
  assert.ok(videoStat.isFile() && videoStat.size > 0, "downloaded J18 output must be a nonempty regular file");

  const hash = createHash("sha256");
  for await (const chunk of createReadStream(videoPath)) hash.update(chunk);
  const sha256 = hash.digest("hex");
  assert.equal(sha256, expectedSha256, "downloaded J18 bytes must match the published result digest");

  const { chromium, browserEvidence } = await selectChromiumExecutable(
    requiredEnv("MEDIA_DEV_PLAYWRIGHT_MODULE"));
  const server = mediaServer(videoPath, videoStat.size);
  let browser;
  try {
    const baseUrl = await waitForServer(server);
    browser = await chromium.launch({ headless: true, executablePath: browserEvidence.executablePath });
    const page = await browser.newPage();
    await page.goto(baseUrl, { waitUntil: "load" });
    const evidence = assertJ18PlaybackEvidence({ sha256, ...(await observePlayback(page)) }, expectedSha256);
    process.stdout.write(`${JSON.stringify({ outcome: "PLAYED", profile: "J18_CFR25", browser: browserEvidence,
      ...evidence })}\n`);
  } finally {
    await browser?.close();
    await new Promise((resolveClose, rejectClose) => server.close((error) => error ? rejectClose(error) : resolveClose()));
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  await main();
}
