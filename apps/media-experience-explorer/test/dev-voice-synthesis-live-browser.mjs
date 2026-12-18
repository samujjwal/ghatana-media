import assert from "node:assert/strict";
import { execFile as execFileCallback, spawn } from "node:child_process";
import { dirname, resolve } from "node:path";
import { promisify } from "node:util";
import { createServer } from "node:net";
import { createHash } from "node:crypto";
import { readFile, realpath } from "node:fs/promises";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { createInterface } from "node:readline";
import { installTestOidc, signInWithConfiguredOidc, testOidcEnvironment } from "./oidc-browser-fixture.mjs";

const VERIFIED_BYTES_STATUS = /bytes verified against the registered version/iu;
const DOWNLOADED_BYTES_STATUS = /bytes verified against the registered version.*saved .+\.wav/iu;

async function waitForTimelineTerminalStatus(page) {
  const status = page.locator("[data-timeline-status]");
  await page.waitForFunction(() => {
    const current = document.querySelector("[data-timeline-status]");
    const phase = current?.getAttribute("data-timeline-status");
    return phase === "placed" || phase === "failed";
  }, null, { timeout: 30_000 });
  const phase = await status.getAttribute("data-timeline-status");
  const statusText = (await status.textContent())?.trim() ?? "";
  return { phase, statusText };
}

async function assertTimelineAttachDenied(page, baseUrl, token, exactSourceDenied = false) {
  const editResponsePromise = page.waitForResponse((response) => response.request().method() === "POST"
    && new URL(response.url()).pathname.endsWith("/timelines/timeline-main/edits"), { timeout: 30_000 });
  await page.getByRole("button", { name: "Add to timeline" }).click();
  const editResponse = await editResponsePromise;
  const body = await editResponse.json();
  assert.equal(editResponse.status(), exactSourceDenied ? 404 : 503, JSON.stringify(body));
  assert.equal(body.error?.code, exactSourceDenied ? "SOURCE_VERSION_NOT_FOUND" : "SOURCE_USE_AUTHORITY_UNAVAILABLE");
  const { phase, statusText } = await waitForTimelineTerminalStatus(page);
  assert.equal(phase, "failed", `timeline attachment should fail closed: ${statusText}`);
  assert.match(statusText, exactSourceDenied ? /SOURCE_VERSION_NOT_FOUND/u : /OUTCOME_UNKNOWN/u);

  const projectMatch = /\/dev\/v1\/projects\/([^/]+)\/timelines\/timeline-main\/edits$/u
    .exec(new URL(editResponse.url()).pathname);
  assert.ok(projectMatch, `edit response URL names its project: ${editResponse.url()}`);
  const projectId = decodeURIComponent(projectMatch[1]);
  const projectResponse = await fetch(`${baseUrl}/dev/v1/projects/${encodeURIComponent(projectId)}`, {
    headers: { authorization: `Bearer ${token}` },
  });
  const project = await projectResponse.json();
  assert.equal(projectResponse.status, 200, JSON.stringify(project));
  const timeline = project.currentRevision?.timelines?.find((entry) => entry.graph?.timelineId === "timeline-main");
  assert.ok(timeline, "the idempotent project/timeline setup remains readable");
  assert.deepEqual(timeline.graph.clips, [], "the denied source attachment commits no timeline clip");
  return projectId;
}

const appRoot = fileURLToPath(new URL("../", import.meta.url));
const execFile = promisify(execFileCallback);
const token = requiredEnv("MEDIA_DEV_VOICE_BROWSER_TOKEN");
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

const vitePort = await new Promise((resolvePort, rejectPort) => {
  const probe = createServer();
  probe.once("error", rejectPort);
  probe.listen(0, "127.0.0.1", () => { const { port } = probe.address(); probe.close(() => resolvePort(port)); });
});
const viteEnvironment = { ...process.env, MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT: String(proxyPort), ...testOidcEnvironment(vitePort) };
delete viteEnvironment.MEDIA_DEV_VOICE_BROWSER_TOKEN;
const viteProcess = spawn(process.execPath, [viteBinary, "--config", "vite.config.mjs", "--host", "127.0.0.1", "--port", String(vitePort)], {
  cwd: appRoot,
  env: viteEnvironment,
  stdio: ["ignore", "pipe", "pipe"],
});
let viteOutput = "";
viteProcess.stdout.setEncoding("utf8").on("data", (chunk) => { viteOutput += chunk; });
viteProcess.stderr.setEncoding("utf8").on("data", (chunk) => { viteOutput += chunk; });

const sha256Of = (bytes) => createHash("sha256").update(bytes).digest("hex");
const TEXTS = [
  "The quick brown fox jumps over the lazy dog. A second sentence is previewed separately.",
  "Voice synthesis through the keyboard only.",
];

let browser;
let checkpoint = "browser-start";
try {
  const baseUrl = `http://127.0.0.1:${vitePort}`;
  let ready = false;
  for (let attempt = 0; attempt < 80; attempt += 1) {
    if (viteProcess.exitCode !== null) throw new Error(`Vite exited before ready:\n${viteOutput}`);
    try {
      const response = await fetch(`${baseUrl}/dev-voice-synthesis.html`);
      if (response.ok) { ready = true; break; }
    } catch { /* Vite is still starting. */ }
    await delay(250);
  }
  assert.equal(ready, true, `Vite did not serve the actual voice-synthesis page:\n${viteOutput}`);

  browser = await chromium.launch({ headless: true, args: ["--autoplay-policy=no-user-gesture-required"] });
  const context = await browser.newContext({ viewport: { width: 1100, height: 900 } });
  const page = await context.newPage();
  await installTestOidc(page, vitePort, token);
  const pageErrors = [];
  const consoleErrors = [];
  const apiRequests = [];
  page.on("pageerror", (error) => pageErrors.push(error.message));
  page.on("console", (message) => { if (message.type() === "error") consoleErrors.push(message.text()); });
  page.on("request", (request) => {
    const path = new URL(request.url()).pathname;
    if (path.startsWith("/dev/v1/")) apiRequests.push({ method: request.method(), path, body: request.postData(), headers: request.headers() });
  });

  checkpoint = "capabilities";
  // 1. Connect and read the admitted voices and locales FROM THE HOST (captured from the real response).
  // Vite may re-optimize dependencies on a cold cache and reload the page once; warm it first, then connect (retrying a
  // connect that a late reload interrupted).
  await page.goto(`${baseUrl}/dev-voice-synthesis.html`, { waitUntil: "networkidle" });
  await page.reload({ waitUntil: "networkidle" });
  let capabilitiesResponse;
  for (let attempt = 1; ; attempt += 1) {
    if (attempt > 1) await page.goto(`${baseUrl}/dev-voice-synthesis.html`, { waitUntil: "networkidle" });
    const pending = page.waitForResponse((response) => new URL(response.url()).pathname === "/dev/v1/speech/capabilities", { timeout: 45_000 });
    pending.catch(() => {});
    await signInWithConfiguredOidc(page);
    try {
      capabilitiesResponse = await pending;
      break;
    } catch (error) {
      if (attempt >= 3) throw error;
    }
  }
  await page.getByRole("heading", { name: "Voice synthesis", level: 2 }).waitFor({ timeout: 30_000 });
  const capabilities = (await capabilitiesResponse.json()).textToSpeech;
  assert.equal(capabilities.ready, true, "the real Kokoro model must be verified on this host");
  const optionValues = async (label) => page.getByLabel(label, { exact: true }).locator("option").evaluateAll((options) => options.map((option) => option.value));
  assert.ok(capabilities.verifiedLanguages.includes("en"), "English stays verified");
  assert.ok(capabilities.voiceLanguages && Object.keys(capabilities.voiceLanguages).length === capabilities.voices.length, "the host reports each voice's language");
  const englishVoices = capabilities.voices.filter((name) => capabilities.voiceLanguages[name] === "en");
  assert.deepEqual(await optionValues("Voice"), englishVoices, "the voices offered for locale en are the host's English voices");
  assert.deepEqual(await optionValues("Locale"), capabilities.verifiedLanguages, "locales come from the host");
  const selectedStockVoice = process.env.MEDIA_DEV_VOICE_BROWSER_STOCK_VOICE;
  assert.ok(selectedStockVoice === undefined || selectedStockVoice === "af_heart", "known isolated stock voice");
  const expectedEnglishVoices = selectedStockVoice ? [selectedStockVoice] : ["af_heart", "am_michael"];
  const firstVoice = expectedEnglishVoices.at(-1);
  assert.deepEqual(englishVoices, expectedEnglishVoices, "the configured English stock voices");
  if (capabilities.verifiedLanguages.includes("es")) {
    await page.getByLabel("Locale", { exact: true }).selectOption("es");
    assert.deepEqual(await optionValues("Voice"), capabilities.voices.filter((name) => capabilities.voiceLanguages[name] === "es"), "Spanish locale offers only Spanish voices");
    await page.getByLabel("Locale", { exact: true }).selectOption("en");
    assert.deepEqual(await optionValues("Voice"), englishVoices);
  }
  const licence = page.locator("[data-voice-licence]");
  assert.ok((await licence.textContent()).includes(capabilities.licenseSpdx), "licence is shown");
  assert.equal((await page.locator("[data-attribution-notice]").textContent()).startsWith(capabilities.attribution.notice), true, "the attribution notice is the host's notice");
  assert.ok((await licence.textContent()).includes("not supported"), "voice cloning status is shown");
  const voiceAuthority = page.locator("[data-voice-authority]");
  assert.ok((await voiceAuthority.textContent()).includes("current consent/revocation observation"), "missing person-source consent stays visible");
  assert.ok((await voiceAuthority.textContent()).includes("voice-stem processing are unavailable"), "unsupported stem processing stays unavailable");

  checkpoint = "accessibility";
  // 2. Accessible names, live regions, focus indicator.
  for (const label of ["Voice", "Locale", "Text to speak", "Phrase to preview", /^Speaking rate/u]) {
    await page.getByLabel(label).first().waitFor({ timeout: 5_000 });
  }
  assert.ok(await page.locator("[aria-live='polite']").count() >= 3, "live regions announce status");

  checkpoint = "phrase-synthesis";
  // 3. Preview one selected sentence with the mouse through the real stock-voice synthesis operation.
  await page.getByLabel("Voice", { exact: true }).selectOption(firstVoice);
  await page.getByLabel("Text to speak").fill(TEXTS[0]);
  const phraseSelect = page.getByLabel("Phrase to preview", { exact: true });
  assert.equal(await phraseSelect.locator("option").count(), 2, "sentence boundaries produce two independently previewable phrases");
  await phraseSelect.selectOption("1");
  const synthPost = page.waitForResponse((response) => new URL(response.url()).pathname === "/dev/v1/speech/syntheses" && response.request().method() === "POST", { timeout: 120_000 });
  await page.getByRole("button", { name: "Preview selected phrase", exact: true }).click();
  const firstResponse = await synthPost;
  assert.equal(firstResponse.status(), 201);
  const first = await firstResponse.json();
  const result = page.locator("[data-synthesis-result]");
  await result.waitFor({ timeout: 120_000 });
  assert.equal(await result.locator("[data-result-voice]").textContent(), firstVoice);
  const resultHeading = page.getByRole("heading", { name: "Synthesized phrase preview", exact: true });
  await resultHeading.waitFor({ timeout: 5_000 });
  await page.waitForFunction(() => {
    const active = document.activeElement;
    return active?.tagName === "H3" && active.textContent?.trim() === "Synthesized phrase preview";
  }, null, { timeout: 5_000 });
  const reported = first.lineage.audio.durationMillis;
  assert.ok(reported > 1000, `a sentence is longer than a second, got ${reported}`);

  checkpoint = "verified-playback";
  // 4. Verified playback: the bytes are hashed before the audio element is created; it loads and advances.
  await result.getByRole("button", { name: /^Preview WAV/u }).click();
  await result.getByText(VERIFIED_BYTES_STATUS).waitFor({ timeout: 30_000 });
  assert.ok((await result.textContent()).includes(first.artifact.sha256), "verified message carries the registered sha256");
  const audio = result.locator("audio[data-verified-preview='wav']");
  await audio.waitFor({ timeout: 10_000 });
  assert.match(await audio.getAttribute("src"), /^blob:/u);
  await audio.evaluate((element) => new Promise((resolveLoad, rejectLoad) => {
    if (element.readyState >= 1) return resolveLoad();
    element.addEventListener("loadedmetadata", () => resolveLoad(), { once: true });
    element.addEventListener("error", () => rejectLoad(new Error(`audio error ${element.error?.code}`)), { once: true });
    setTimeout(() => rejectLoad(new Error("audio metadata did not load")), 15_000);
  }));
  // Exercise the host's keyboard controls against the same verified element.
  const play = result.getByRole("button", { name: "Play voice clip", exact: true });
  await play.press("Enter");
  await result.getByRole("button", { name: "Pause voice clip", exact: true }).waitFor();
  await page.waitForFunction(() => document.querySelector("audio[data-verified-preview='wav']")?.currentTime > 0.15);
  await result.getByRole("button", { name: "Pause voice clip", exact: true }).press("Enter");
  await play.waitFor();
  const position = result.getByRole("slider", { name: "Playback position (seconds)" });
  await position.press("Home");
  await position.press("ArrowRight");
  assert.ok(Number(await position.inputValue()) > 0, "keyboard seeking changes the verified clip position");
  assert.ok(await audio.evaluate((element) => element.currentTime > 0), "the slider seeks the same audio element");
  // The optional mix is attached to this verified element, not a substitute clip.
  await result.getByRole("button", { name: "Enable voice mix controls" }).press("Enter");
  const mute = result.getByRole("button", { name: "Mute voice preview" });
  await mute.waitFor();
  await mute.press("Enter");
  assert.equal(await mute.getAttribute("aria-pressed"), "true");
  await mute.press("Enter");
  assert.equal(await mute.getAttribute("aria-pressed"), "false");
  const volume = result.getByRole("slider", { name: "Voice preview volume" });
  await volume.press("Home");
  await volume.press("ArrowRight");
  assert.ok(Number(await volume.inputValue()) > 0 && Number(await volume.inputValue()) < 1);
  await volume.press("Home");
  await volume.press("ArrowRight");
  assert.equal(await result.getByRole("slider", { name: "Voice preview pan" }).count(), 1);
  const playback = await audio.evaluate(async (element) => {
    const duration = element.duration;
    element.muted = true;
    await element.play();
    await new Promise((resolveWait) => setTimeout(resolveWait, 800));
    const advanced = element.currentTime;
    element.pause();
    return { duration, advanced, readyState: element.readyState };
  });
  assert.ok(Math.abs(playback.duration * 1000 - reported) < 60, `decoded duration ${playback.duration}s must match the registered ${reported} ms`);
  assert.ok(playback.advanced > 0.2, `playback must advance, got ${playback.advanced}`);
  // The downloaded file is hashed independently.
  const downloading = page.waitForEvent("download");
  await result.getByRole("button", { name: /^Download WAV/u }).click();
  const download = await downloading;
  const downloadStatus = result.getByText(DOWNLOADED_BYTES_STATUS);
  await downloadStatus.waitFor({ timeout: 30_000 });
  assert.ok((await downloadStatus.textContent()).includes(first.artifact.sha256), "download status carries the registered sha256");
  assert.equal(download.suggestedFilename(), `${first.artifact.artifactId}.wav`);
  assert.equal(sha256Of(await readFile(await download.path())), first.artifact.sha256);

  if (process.env.MEDIA_DEV_VOICE_BROWSER_AUTHORIZED === "true") {
    checkpoint = "placement-before-authority";
    const projectId = await assertTimelineAttachDenied(page, baseUrl, token, true);
    // The test controller provisions only this exact source and project revision, then restarts the host.
    process.stdout.write(`${JSON.stringify({ phase: "placement-needs-authority", projectId,
      artifact: first.artifact, durationMillis: reported, sampleRate: first.lineage.audio.sampleRate })}\n`);
    const channel = createInterface({ input: process.stdin });
    try {
      const [line] = await channel[Symbol.asyncIterator]().next().then(({ value, done }) => {
        assert.equal(done, false, "the placement controller must respond");
        return [value];
      });
      assert.equal(JSON.parse(line).phase, "placement-authorized");
    } finally {
      channel.close();
      process.stdin.destroy();
    }
    checkpoint = "authorized-placement";
    const responsePromise = page.waitForResponse((response) => response.request().method() === "POST"
      && new URL(response.url()).pathname.endsWith("/timelines/timeline-main/edits"), { timeout: 30_000 });
    await page.getByRole("button", { name: "Add to timeline" }).click();
    const response = await responsePromise;
    const body = await response.json();
    assert.equal(response.status(), 201, JSON.stringify(body));
    assert.equal(decodeURIComponent(new URL(response.url()).pathname.split("/")[4]), projectId);
    const placement = await waitForTimelineTerminalStatus(page);
    assert.equal(placement.phase, "placed", placement.statusText);
    const revisionId = body.revision.revisionId;
    assert.ok(placement.statusText.includes(revisionId));
    const read = await fetch(`${baseUrl}/dev/v1/projects/${encodeURIComponent(projectId)}`, {
      headers: { authorization: `Bearer ${token}` },
    });
    assert.equal(read.status, 200);
    const revision = (await read.json()).currentRevision;
    assert.equal(revision.revisionId, revisionId);
    const clips = revision.timelines.find((entry) => entry.graph.timelineId === "timeline-main").graph.clips;
    assert.equal(clips.length, 1);
    assert.equal(clips[0].source.artifactId, first.artifact.artifactId);
    assert.equal(clips[0].source.artifactVersionId, first.artifact.artifactVersionId);
    process.stdout.write(`${JSON.stringify({ phase: "placement-verified", projectId, revisionId })}\n`);
    checkpoint = "verified-voice-mixer-handoff";
    const writesBeforeMixer = apiRequests.filter((request) => request.method === "POST").length;
    await page.getByRole("button", { name: "Open verified clip in mixer" }).press("Enter");
    await page.getByRole("heading", { name: "Stems, foley and master", level: 2 }).waitFor({ timeout: 30_000 });
    const stemPlacement = page.locator('[data-placement-index="0"]');
    assert.equal(await stemPlacement.locator("#master-placement-0-artifact").inputValue(), first.artifact.artifactId);
    assert.equal(await stemPlacement.locator("#master-placement-0-version").inputValue(), first.artifact.artifactVersionId);
    assert.equal(await stemPlacement.getByLabel("Convert mono 24 kHz PCM to 48 kHz before mixing").isChecked(), true);
    const muteStem = stemPlacement.getByLabel("Mute stem 1 in next master");
    await muteStem.press("Space");
    assert.equal(await muteStem.isChecked(), true);
    await muteStem.press("Space");
    assert.equal(await muteStem.isChecked(), false);
    await stemPlacement.getByLabel("Gain (dB, -60 to 12)").fill("-8");
    await stemPlacement.getByLabel("Pan (-1 left to 1 right)").fill("0.25");
    await stemPlacement.getByLabel("Start (samples at 48 kHz)").fill("4800");
    assert.equal(apiRequests.filter((request) => request.method === "POST").length, writesBeforeMixer,
      "opening and editing the verified voice stem does not submit a mix");
    const mixResponse = page.waitForResponse((response) => response.request().method() === "POST"
      && new URL(response.url()).pathname === "/dev/v1/masters", { timeout: 120_000 });
    await page.getByRole("button", { name: "Mix and master", exact: true }).press("Enter");
    const mixed = await mixResponse;
    const master = await mixed.json();
    assert.equal(mixed.status(), 403, JSON.stringify(master));
    assert.equal(master.error?.code, "RIGHTS_NOT_ADMITTED", "timeline permission does not grant mixing rights");
    assert.equal(master.error?.details?.path, "$.stems[0].artifactId");
    await page.locator('[data-failure-code="RIGHTS_NOT_ADMITTED"]').waitFor({ timeout: 15_000 });
    assert.equal(await page.locator("[data-master-result]").count(), 0, "denied mix produces no result");
    await page.getByRole("button", { name: "Close mixer" }).click();
    await page.getByRole("heading", { name: "Stems, foley and master", level: 2 }).waitFor({ state: "detached" });
  } else {
  checkpoint = "timeline-denial";
  // 5. The readiness-only fixture has no exact-version source-use authority: attachment must fail closed.
  const projectId = await assertTimelineAttachDenied(page, baseUrl, token);

  checkpoint = "keyboard-synthesis";
  // 6. Synthesize the full text by KEYBOARD ONLY, navigating the phrase controls as well.
  await page.getByLabel("Voice", { exact: true }).focus();
  await page.keyboard.press("ArrowUp");
  assert.equal(await page.getByLabel("Voice", { exact: true }).inputValue(), "af_heart");
  await page.keyboard.press("Tab");
  const localeSelect = page.getByLabel("Locale", { exact: true });
  assert.equal(await localeSelect.evaluate((element) => element === document.activeElement), true);
  await page.keyboard.press("Tab");
  const textInput = page.getByLabel("Text to speak", { exact: true });
  assert.equal(await textInput.evaluate((element) => element === document.activeElement), true);
  await textInput.fill(TEXTS[1]);
  await page.keyboard.press("Tab");
  const phraseInput = page.getByLabel("Phrase to preview", { exact: true });
  assert.equal(await phraseInput.evaluate((element) => element === document.activeElement), true);
  await page.keyboard.press("Tab");
  assert.equal(await page.evaluate(() => document.activeElement?.textContent?.trim()), "Preview selected phrase");
  await page.keyboard.press("Tab");
  const rateInput = page.getByLabel(/^Speaking rate/u);
  assert.equal(await rateInput.evaluate((element) => element === document.activeElement), true);
  await page.keyboard.press("Tab");
  assert.equal(await page.evaluate(() => document.activeElement?.textContent?.trim()), "Synthesize");
  const focusRing = await page.evaluate(() => { const style = getComputedStyle(document.activeElement); return { style: style.outlineStyle, width: parseFloat(style.outlineWidth) }; });
  assert.ok(focusRing.style !== "none" && focusRing.width >= 2, `visible focus indicator: ${JSON.stringify(focusRing)}`);
  const secondPost = page.waitForResponse((response) => new URL(response.url()).pathname === "/dev/v1/speech/syntheses" && response.request().method() === "POST", { timeout: 120_000 });
  await page.keyboard.press("Enter");
  const secondResponse = await secondPost;
  assert.equal(secondResponse.status(), 201);
  const second = await secondResponse.json();
  assert.equal(second.lineage.voice, "af_heart");
  assert.notEqual(second.artifact.artifactId, first.artifact.artifactId);
  await page.locator("[data-result-voice]", { hasText: "af_heart" }).waitFor({ timeout: 120_000 });
  // Reach the timeline action without opening the mixer or submitting a mix.
  await page.getByRole("button", { name: /^Preview WAV/u }).focus();
  await page.keyboard.press("Tab");
  await page.keyboard.press("Tab");
  assert.equal(await page.evaluate(() => document.activeElement?.textContent?.trim()), "Open verified clip in mixer");
  await page.keyboard.press("Tab");
  assert.equal(await page.evaluate(() => document.activeElement?.textContent?.trim()), "Add to timeline");
  const secondEditResponsePromise = page.waitForResponse((response) => response.request().method() === "POST"
    && new URL(response.url()).pathname.endsWith("/timelines/timeline-main/edits"), { timeout: 30_000 });
  await page.keyboard.press("Enter");
  const secondEditResponse = await secondEditResponsePromise;
  const secondEditBody = await secondEditResponse.json();
  assert.equal(secondEditResponse.status(), 503, JSON.stringify(secondEditBody));
  assert.equal(secondEditBody.error?.code, "SOURCE_USE_AUTHORITY_UNAVAILABLE");
  const secondPlacement = await waitForTimelineTerminalStatus(page);
  assert.equal(secondPlacement.phase, "failed", `keyboard attachment should fail closed: ${secondPlacement.statusText}`);
  assert.match(secondPlacement.statusText, /OUTCOME_UNKNOWN/u, "the retryable 503 is not presented as a confirmed failure");
  const secondProjectMatch = /\/dev\/v1\/projects\/([^/]+)\/timelines\/timeline-main\/edits$/u
    .exec(new URL(secondEditResponse.url()).pathname);
  assert.ok(secondProjectMatch);
  assert.equal(decodeURIComponent(secondProjectMatch[1]), projectId, "retry reuses the same empty project");
  const projectAfterSecondDenialResponse = await fetch(`${baseUrl}/dev/v1/projects/${encodeURIComponent(projectId)}`, {
    headers: { authorization: `Bearer ${token}` },
  });
  const projectAfterSecondDenial = await projectAfterSecondDenialResponse.json();
  assert.equal(projectAfterSecondDenialResponse.status, 200, JSON.stringify(projectAfterSecondDenial));
  const timelineAfterSecondDenial = projectAfterSecondDenial.currentRevision?.timelines?.find(
    (entry) => entry.graph?.timelineId === "timeline-main");
  assert.ok(timelineAfterSecondDenial);
  assert.deepEqual(timelineAfterSecondDenial.graph.clips, [], "keyboard retry also commits no unauthorized clip");

  checkpoint = "spanish-stock-synthesis";
  // Exercise the current DEV stock policy through the hosted locale and voice controls.
  assert.ok(capabilities.verifiedLanguages.includes("es"), "Spanish stock synthesis is installed");
  assert.ok(capabilities.voices.includes("ef_dora"), "the pinned Spanish stock pack is installed");
  await page.getByLabel("Locale", { exact: true }).selectOption("es");
  assert.deepEqual(await optionValues("Voice"), capabilities.voices.filter((name) => capabilities.voiceLanguages[name] === "es"));
  await page.getByLabel("Voice", { exact: true }).selectOption("ef_dora");
  await page.getByLabel("Text to speak", { exact: true }).fill("La lluvia tranquila cae sobre el jardín.");
  const spanishPost = page.waitForResponse((response) => new URL(response.url()).pathname === "/dev/v1/speech/syntheses"
    && response.request().method() === "POST", { timeout: 120_000 });
  await page.getByRole("button", { name: "Synthesize", exact: true }).click();
  const spanishResponse = await spanishPost;
  assert.equal(spanishResponse.status(), 201);
  const spanish = await spanishResponse.json();
  assert.equal(spanish.lineage.voice, "ef_dora");
  assert.equal(spanish.lineage.locale, "es");
  assert.equal(spanish.lineage.audio.voiceCloning, "NOT_SUPPORTED");
  assert.notEqual(spanish.artifact.artifactId, first.artifact.artifactId);
  assert.notEqual(spanish.artifact.artifactId, second.artifact.artifactId);
  await page.locator("[data-result-voice]", { hasText: "ef_dora" }).waitFor({ timeout: 120_000 });
  const spanishResult = page.locator("[data-synthesis-result]");
  await spanishResult.getByRole("button", { name: /^Preview WAV/u }).click();
  await spanishResult.getByText(VERIFIED_BYTES_STATUS).waitFor({ timeout: 30_000 });
  assert.ok((await spanishResult.textContent()).includes(spanish.artifact.sha256));
  const spanishAudio = spanishResult.locator("audio[data-verified-preview='wav']");
  await spanishAudio.waitFor({ timeout: 10_000 });
  const spanishPlayback = await spanishAudio.evaluate(async (element) => {
    if (element.readyState < 1) await new Promise((resolveLoad, rejectLoad) => {
      element.addEventListener("loadedmetadata", resolveLoad, { once: true });
      element.addEventListener("error", () => rejectLoad(new Error("Spanish audio failed to load")), { once: true });
      setTimeout(() => rejectLoad(new Error("Spanish audio metadata did not load")), 15_000);
    });
    await element.play();
    await new Promise((resolveTime) => setTimeout(resolveTime, 500));
    const result = { duration: element.duration, advanced: element.currentTime };
    element.pause();
    return result;
  });
  assert.ok(spanishPlayback.advanced > 0.2, "Spanish verified playback advances");
  assert.ok(Math.abs(spanishPlayback.duration * 1000 - spanish.lineage.audio.durationMillis) < 60,
    "Spanish playback duration matches its registered receipt");

  checkpoint = "responsive-layout";
  // 7. Responsive: a phone viewport has no horizontal scroll and keeps comfortable touch targets.
  await page.setViewportSize({ width: 375, height: 812 });
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
  const phraseLayout = await page.locator(".voice-synthesis fieldset:has(select)").evaluate((fieldset) => {
    const rect = fieldset.getBoundingClientRect();
    const select = fieldset.querySelector("select");
    const selectRect = select?.getBoundingClientRect();
    return {
      fieldsetRight: rect.right, fieldsetWidth: rect.width,
      selectRight: selectRect?.right ?? null, selectWidth: selectRect?.width ?? null,
      fieldsetMinWidth: getComputedStyle(fieldset).minWidth,
      selectMinWidth: select ? getComputedStyle(select).minWidth : null,
    };
  });
  const overflowElements = await page.evaluate(() => [...document.body.querySelectorAll("*")]
    .map((element) => {
      const rect = element.getBoundingClientRect();
      const style = getComputedStyle(element);
      return {
        tag: element.tagName.toLowerCase(), id: element.id, className: typeof element.className === "string" ? element.className : "",
        left: Math.round(rect.left), right: Math.round(rect.right), width: Math.round(rect.width),
        scrollWidth: element.scrollWidth, clientWidth: element.clientWidth,
        minWidth: style.minWidth, text: element.textContent?.trim().slice(0, 100),
      };
    })
    .filter((element) => element.right > window.innerWidth + 1 || element.left < -1)
    .slice(0, 30));
  const hashLayout = await page.locator(".voice-hash").evaluateAll((nodes) => nodes.map((node) => {
    const rect = node.getBoundingClientRect();
    return { text: node.textContent, overflowWrap: getComputedStyle(node).overflowWrap, right: rect.right };
  }));
  assert.ok(hashLayout.length >= 3, "the installed and synthesized model hashes remain visible");
  assert.ok(hashLayout.every((entry) => entry.overflowWrap === "anywhere" && entry.right <= 376),
    `model hashes wrap within the phone viewport: ${JSON.stringify(hashLayout)}`);
  assert.ok(phraseLayout.fieldsetRight <= 376 && phraseLayout.selectRight !== null && phraseLayout.selectRight <= 376,
    `phrase controls fit within the phone viewport: ${JSON.stringify(phraseLayout)}`);
  assert.ok(overflow <= 1, `no horizontal scroll at 375px, overflow ${overflow}; elements=${JSON.stringify(overflowElements)}`);
  const smallTargets = await page.evaluate(() => [...document.querySelectorAll("button, select, input, textarea")]
    .filter((element) => { const box = element.getBoundingClientRect(); return box.height > 0 && box.height < 40; })
    .map((element) => element.id || element.textContent?.trim()));
  assert.deepEqual(smallTargets, [], "touch targets are at least 40px tall");

  assert.deepEqual(pageErrors, [], `browser page errors: ${JSON.stringify(pageErrors)}`);
  const expectedAuthorityErrors = consoleErrors.filter((message) => /503 \(Service Unavailable\)/u.test(message));
  assert.equal(expectedAuthorityErrors.length, 2, "both timeline attempts receive the expected source-authority 503");
  const expectedMixerDenials = consoleErrors.filter((message) => /403 \(Forbidden\)/u.test(message));
  assert.equal(expectedMixerDenials.length, process.env.MEDIA_DEV_VOICE_BROWSER_AUTHORIZED === "true" ? 1 : 0,
    "only the authorized-placement fixture attempts the rights-denied mix");
  assert.deepEqual(consoleErrors.filter((message) => !/503 \(Service Unavailable\)|403 \(Forbidden\)/u.test(message)), [],
    `no unexpected browser console errors: ${JSON.stringify(consoleErrors)}`);
  const synthBodies = apiRequests.filter((entry) => entry.method === "POST" && entry.path === "/dev/v1/speech/syntheses").map((entry) => JSON.parse(entry.body));
  assert.equal(synthBodies.length, 3);
  assert.deepEqual(synthBodies.map((body) => body.locale), ["en", "en", "es"]);
  assert.equal(synthBodies[2].voice, "ef_dora");
  assert.ok(synthBodies.every((body) => typeof body.requestId === "string" && body.voiceReference === undefined));
  assert.equal(synthBodies[0].text, "A second sentence is previewed separately.", "the phrase request contains only the selected sentence");
  assert.ok(apiRequests.every((entry) => entry.headers.authorization === `Bearer ${token}`), "bearer is sent as a header only");
  assert.ok(apiRequests.every((entry) => !entry.path.includes(token)), "token never appears in a URL");
  const stored = await page.evaluate(() => JSON.stringify({ l: { ...localStorage }, s: { ...sessionStorage }, c: document.cookie }));
  assert.ok(!stored.includes(token), "token must never be persisted");
  const reopenedPage = await context.newPage();
  await installTestOidc(reopenedPage, vitePort, token);
  const reopenedWrites = [];
  reopenedPage.on("request", (request) => {
    if (new URL(request.url()).pathname.startsWith("/dev/v1/") && !["GET", "HEAD", "OPTIONS"].includes(request.method())) {
      reopenedWrites.push(request.url());
    }
  });
  await reopenedPage.goto(`${baseUrl}/dev-voice-synthesis.html`, { waitUntil: "networkidle" });
  await signInWithConfiguredOidc(reopenedPage);
  await reopenedPage.getByLabel("Synthesis artifact ID").fill(first.outputId);
  const reopenedResponse = reopenedPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === `/dev/v1/speech/outputs/${first.outputId}`);
  await reopenedPage.getByRole("button", { name: "Reopen synthesis", exact: true }).click();
  const reopened = await (await reopenedResponse).json();
  assert.deepEqual(reopened.artifact, first.artifact);
  const saved = reopenedPage.locator("[data-synthesis-result]");
  await saved.getByText("Reopened the stored clip.", { exact: true }).waitFor({ timeout: 15_000 });
  // A fresh page has no client-side placement history. Recover only the pinned persisted revision.
  const revisionId = projectAfterSecondDenial.currentRevision.revisionId;
  assert.ok(revisionId);
  await reopenedPage.setViewportSize({ width: 320, height: 710 });
  await saved.getByRole("button", { name: "Add to timeline", exact: true }).focus();
  await reopenedPage.keyboard.press("Tab");
  assert.equal(await reopenedPage.evaluate(() => document.activeElement?.textContent?.trim()),
    "Check a saved timeline placement");
  await reopenedPage.keyboard.press("Enter");
  for (const [label, value] of [["Project ID", projectId], ["Revision ID", revisionId]]) {
    await reopenedPage.keyboard.press("Tab");
    const input = saved.getByLabel(label, { exact: true });
    assert.ok(await input.evaluate((element) => element === document.activeElement), `${label} is reachable by keyboard`);
    await reopenedPage.keyboard.type(value);
    assert.equal(await input.inputValue(), value);
  }
  await reopenedPage.keyboard.press("Tab");
  assert.equal(await reopenedPage.evaluate(() => document.activeElement?.textContent?.trim()), "Check saved revision");
  const pinnedPath = `/dev/v1/projects/${encodeURIComponent(projectId)}/revisions/${encodeURIComponent(revisionId)}`;
  const pinnedRead = reopenedPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === pinnedPath, { timeout: 30_000 });
  await reopenedPage.keyboard.press("Enter");
  const pinnedResponse = await pinnedRead;
  assert.equal(pinnedResponse.status(), 200);
  const pinned = await pinnedResponse.json();
  assert.deepEqual(pinned.revision, projectAfterSecondDenial.currentRevision,
    "the immutable revision read returns the original empty timeline");
  const recovery = await waitForTimelineTerminalStatus(reopenedPage);
  assert.equal(recovery.phase, "failed", "a denied clip cannot be recovered as a placement");
  assert.match(recovery.statusText, /REVISION_CONFLICT/u);
  assert.match(recovery.statusText, /No edit was requested/u);
  assert.deepEqual(reopenedWrites, [], "keyboard recovery submits no mutation");
  const afterRecovery = await fetch(`${baseUrl}/dev/v1/projects/${encodeURIComponent(projectId)}`, {
    headers: { authorization: `Bearer ${token}` }, cache: "no-store",
  });
  assert.equal(afterRecovery.status, 200);
  assert.deepEqual((await afterRecovery.json()).currentRevision, pinned.revision,
    "read-only recovery leaves the project head and empty graph unchanged");
  assert.ok(await reopenedPage.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1),
    "the open timeline recovery controls fit a 320px viewport");

  await saved.getByRole("button", { name: /^Preview WAV/u }).click();
  await saved.getByText(VERIFIED_BYTES_STATUS).waitFor({ timeout: 30_000 });
  await saved.locator("audio[data-verified-preview='wav']").evaluate(async (audio) => { audio.muted = true; await audio.play(); });
  await reopenedPage.waitForFunction(() => document.querySelector("audio[data-verified-preview='wav']")?.currentTime > 0.1);
  const previousAudio = await saved.locator("audio[data-verified-preview='wav']").elementHandle();
  await reopenedPage.getByLabel("Synthesis artifact ID").fill("missing-voice-output");
  await reopenedPage.getByRole("button", { name: "Reopen synthesis", exact: true }).click();
  await reopenedPage.locator("[data-failure-code=SPEECH_OUTPUT_NOT_FOUND]").waitFor({ timeout: 15_000 });
  assert.equal(await saved.count(), 0);
  assert.ok(await previousAudio.evaluate((audio) => audio.paused && !audio.hasAttribute("src")),
    "a failed recovery must unload the previous clip, including buffered audio");
  await previousAudio.dispose();
  await reopenedPage.setViewportSize({ width: 320, height: 710 });
  const sourceId = reopenedPage.getByLabel("Artifact ID", { exact: true });
  const sourceVersion = reopenedPage.getByLabel("Artifact version ID", { exact: true });
  await sourceId.fill(first.artifact.artifactId);
  await sourceVersion.fill(first.artifact.artifactVersionId);
  await sourceVersion.press("Tab");
  assert.equal(await reopenedPage.evaluate(() => document.activeElement?.id), "voice-source-inspect");
  const rightsPath = `/dev/v1/rights/artifacts/${encodeURIComponent(first.artifact.artifactId)}`
    + `/versions/${encodeURIComponent(first.artifact.artifactVersionId)}/attestations`;
  const rightsRead = () => reopenedPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === rightsPath, { timeout: 30_000 });
  const verifyMissingConsent = async (response) => {
    assert.equal(response.status(), 200, "the owner can inspect consent on the exact generated version");
    const listing = await response.json();
    assert.equal(listing.scope, "DEV_ONLY");
    assert.equal(listing.establishesApproval, false);
    assert.equal(listing.artifactId, first.artifact.artifactId);
    assert.equal(listing.artifactVersionId, first.artifact.artifactVersionId);
    assert.deepEqual(listing.attestations, [], "stock synthesis does not manufacture a consent statement");
    const use = listing.admission.VOICE_OR_LIKENESS_USE;
    assert.equal(use.scope, "VOICE_OR_LIKENESS_USE");
    assert.equal(use.verdict, "DENIED");
    assert.deepEqual(use.reasons, ["NO_ATTESTATION"]);
    assert.deepEqual(use.attestationIds, []);
    assert.equal(use.requiresSecondPersonConfirmation, true);
    const denied = reopenedPage.locator('#voice-workflow-root [data-scope="VOICE_OR_LIKENESS_USE"][data-verdict="DENIED"]');
    await denied.waitFor({ timeout: 15_000 });
    assert.match(await denied.innerText(), /NO_ATTESTATION/u);
    const notice = reopenedPage.locator('#voice-workflow-root [role="status"][aria-busy="false"]')
      .filter({ hasText: "No rights statement exists for this exact version" });
    await notice.waitFor({ timeout: 15_000 });
    assert.equal(await notice.getAttribute("aria-live"), "polite");
    assert.ok(await reopenedPage.getByRole("button", { name: "Record my statement" }).isDisabled());
    assert.equal(await reopenedPage.getByRole("button", { name: /^(Confirm|Revoke) statement /u }).count(), 0);
  };
  const firstRightsRead = rightsRead();
  await reopenedPage.keyboard.press("Enter");
  const rightsHeading = reopenedPage.getByRole("heading", { name: "Source rights and voice consent" });
  await rightsHeading.waitFor({ timeout: 15_000 });
  await verifyMissingConsent(await firstRightsRead);
  const reread = reopenedPage.getByRole("button", { name: "Re-read statements" });
  const refreshedRights = rightsRead();
  await reread.press("Enter");
  await verifyMissingConsent(await refreshedRights);
  assert.deepEqual(reopenedWrites, [], "consent inspection and recheck make no declaration, grant or voice request");
  assert.ok(await reopenedPage.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth + 1),
    "the rights panel must fit a 320px viewport");
  await sourceVersion.fill("different-version");
  await rightsHeading.waitFor({ state: "detached" });
  assert.equal(await reopenedPage.locator("#voice-workflow-root :is(button, input, select, textarea)").count(), 0,
    "editing a version removes every action bound to the previously inspected source");
  assert.deepEqual(reopenedWrites, [], "saved synthesis reopens without another synthesis request");
  await reopenedPage.close();

  process.stdout.write(`${JSON.stringify({
    event: "synthesized", projectId, timelineAttach: "SOURCE_USE_AUTHORITY_UNAVAILABLE",
    clips: [
      { artifactId: first.artifact.artifactId, artifactVersionId: first.artifact.artifactVersionId, sha256: first.artifact.sha256, voice: firstVoice, durationMillis: reported, requestId: synthBodies[0].requestId },
      { artifactId: second.artifact.artifactId, artifactVersionId: second.artifact.artifactVersionId, sha256: second.artifact.sha256, voice: "af_heart", durationMillis: second.lineage.audio.durationMillis, requestId: synthBodies[1].requestId },
      { artifactId: spanish.artifact.artifactId, artifactVersionId: spanish.artifact.artifactVersionId, sha256: spanish.artifact.sha256, voice: "ef_dora", durationMillis: spanish.lineage.audio.durationMillis, requestId: synthBodies[2].requestId },
    ],
    playbackSeconds: playback.advanced,
  })}\n`);
  }
} catch (error) {
  if (process.env.MEDIA_DEV_VOICE_BROWSER_SAFE_DIAGNOSTICS === "true") {
    const kind = ["AssertionError", "TimeoutError"].includes(error?.name) ? error.name : "Error";
    const line = /dev-voice-synthesis-live-browser\.mjs:(\d+):\d+/u.exec(String(error?.stack))?.[1] ?? "unknown";
    console.error(`VOICE_BROWSER_CHECKPOINT ${checkpoint} ${kind} line=${line}`);
    process.exitCode = 1;
  } else {
    throw error;
  }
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
