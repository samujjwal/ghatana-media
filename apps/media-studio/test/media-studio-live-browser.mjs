import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { execFile as execFileCallback, spawn } from "node:child_process";
import { delimiter, dirname, resolve } from "node:path";
import { promisify } from "node:util";
import { createInterface } from "node:readline";
import { constants as fsConstants } from "node:fs";
import { access, mkdir, readFile, realpath, writeFile } from "node:fs/promises";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import {
  prepareRecentJobsTimestampMask,
  RECENT_JOBS_TIMESTAMP_CAPTURE_MASK_SELECTOR,
  restoreRecentJobsTimestampMask,
} from "./media-studio-visual-mask.mjs";
import { comparePngBuffers } from "../../media-experience-explorer/test/png-visual-diff.mjs";
import { saveCompletedUploadFailure } from "./media-studio-visual-failure.mjs";
import { alignCompletedUploadCapture } from "./media-studio-visual-origin.mjs";
import { assertStudioKeyboardAction } from "./studio-keyboard-check.mjs";

const studioRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const repoRoot = resolve(studioRoot, "../..");
const execFile = promisify(execFileCallback);
const proxyPort = positivePort(requiredEnv("MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT"));
const studioPort = positivePort(requiredEnv("MEDIA_J01_STUDIO_PORT"));
const issuer = requiredEnv("VITE_MEDIA_OIDC_ISSUER");
const clientId = requiredEnv("VITE_MEDIA_OIDC_CLIENT_ID");
const username = requiredEnv("MEDIA_J01_OWNER_USER");
const password = requiredEnv("MEDIA_J01_TEST_PASSWORD");
const expectedTenant = requiredEnv("MEDIA_J01_OWNER_TENANT");
const storyboardOnly = process.env.MEDIA_J09_STUDIO_STORYBOARD_ONLY === "true";
const j18Hosted = process.env.MEDIA_J18_STUDIO_HOSTED === "true";
const j22Hosted = process.env.MEDIA_J22_STUDIO_HOSTED === "true";
const j18PreparationOnly = process.env.MEDIA_J18_STUDIO_PREPARATION_ONLY === "true";
assert.ok(!j18PreparationOnly || j18Hosted);
assert.ok([storyboardOnly, j18Hosted, j22Hosted].filter(Boolean).length <= 1);
const browserTestToken = storyboardOnly ? requiredEnv("MEDIA_J09_STUDIO_TEST_ACCESS_TOKEN")
  : j18Hosted ? requiredEnv("MEDIA_J18_STUDIO_TEST_ACCESS_TOKEN")
  : j22Hosted ? requiredEnv("MEDIA_J22_STUDIO_TEST_ACCESS_TOKEN") : null;
const viteBinary = requiredEnv("MEDIA_DEV_VITE_BINARY");
const playwrightModule = requiredEnv("MEDIA_DEV_PLAYWRIGHT_MODULE");
const expectedViteVersion = requiredEnv("MEDIA_DEV_VITE_VERSION");
const expectedPlaywrightVersion = "1.63.0";
const chromiumRevision = "1243";
const chromiumVersion = "153.0.8010.12";

const vitePackageRoot = dirname(dirname(await realpath(viteBinary)));
const vitePackage = JSON.parse(await readFile(resolve(vitePackageRoot, "package.json"), "utf8"));
assert.equal(vitePackage.version, expectedViteVersion);
const playwrightEntry = await realpath(playwrightModule);
const playwrightEntryRoot = dirname(playwrightEntry);
const playwrightPackage = JSON.parse(await readFile(resolve(playwrightEntryRoot, "package.json"), "utf8"));
assert.equal(playwrightPackage.version, expectedPlaywrightVersion);
const playwrightRoot = playwrightPackage.name === "@playwright/test"
  ? resolve(playwrightEntryRoot, "node_modules/playwright") : playwrightEntryRoot;
const runtimePackage = JSON.parse(await readFile(resolve(playwrightRoot, "package.json"), "utf8"));
const coreRoot = resolve(playwrightRoot, "../playwright-core");
const corePackage = JSON.parse(await readFile(resolve(coreRoot, "package.json"), "utf8"));
const manifest = JSON.parse(await readFile(resolve(coreRoot, "browsers.json"), "utf8"));
const chromiumPin = manifest.browsers.find((browser) => browser.name === "chromium");
assert.equal(runtimePackage.version, expectedPlaywrightVersion);
assert.equal(corePackage.version, expectedPlaywrightVersion);
assert.equal(chromiumPin?.revision, chromiumRevision);
assert.equal(chromiumPin?.browserVersion, chromiumVersion);
assert.equal(process.platform, "linux", "Media Studio visual baselines are pinned to the reviewed Linux renderer.");
assert.equal(process.arch, "x64", "Media Studio visual baselines are pinned to the reviewed x64 renderer.");
const { chromium } = await import(playwrightModule);
const browserEvidence = await selectBrowserExecutable();

async function selectBrowserExecutable() {
  const pinnedPath = chromium.executablePath();
  try {
    await access(pinnedPath, fsConstants.X_OK);
    assert.ok(pinnedPath.includes(`chromium-${chromiumRevision}/`),
      `Playwright must select Chromium revision ${chromiumRevision}; found ${pinnedPath}`);
    const versionOutput = await execFile(pinnedPath, ["--version"]);
    assert.ok(versionOutput.stdout.includes(chromiumVersion),
      `Pinned Chromium must be ${chromiumVersion}; found ${versionOutput.stdout.trim()}`);
    return { kind: "PLAYWRIGHT_PINNED_CHROMIUM", executablePath: pinnedPath,
      browserVersion: chromiumVersion, chromiumRevision };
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
        if (match) return { kind: "SYSTEM_GOOGLE_CHROME", executablePath, browserVersion: match[1] };
      } catch (error) {
        if (error?.code !== "ENOENT" && error?.code !== "ENOTDIR" && error?.code !== "EACCES") throw error;
      }
    }
  }
  assert.fail(`Pinned Chromium ${chromiumRevision} is absent and no installed Google Chrome is available`);
}

const visualCandidateDirectory = process.env.MEDIA_STUDIO_VISUAL_CANDIDATE_DIR?.trim()
  ? resolve(process.env.MEDIA_STUDIO_VISUAL_CANDIDATE_DIR.trim()) : null;
const visualMode = process.env.MEDIA_STUDIO_VISUAL_MODE?.trim()
  ?? (visualCandidateDirectory ? "candidate" : "strict");
assert.ok(["strict", "candidate", "off"].includes(visualMode),
  "MEDIA_STUDIO_VISUAL_MODE must be strict, candidate, or off.");
assert.equal(visualMode === "candidate", visualCandidateDirectory !== null,
  "candidate mode requires MEDIA_STUDIO_VISUAL_CANDIDATE_DIR, and other modes must not set it.");
if (visualMode === "strict") {
  assert.equal(browserEvidence.kind, "PLAYWRIGHT_PINNED_CHROMIUM",
    `strict visual verification requires Chromium ${chromiumVersion} revision ${chromiumRevision}; `
      + `found ${browserEvidence.kind} ${browserEvidence.browserVersion}`);
}
if (visualMode === "candidate") {
  assert.equal(browserEvidence.kind, "PLAYWRIGHT_PINNED_CHROMIUM",
    `visual candidates must use Chromium ${chromiumVersion} revision ${chromiumRevision}; `
      + `found ${browserEvidence.kind} ${browserEvidence.browserVersion}; use off mode for functional-only fallback`);
}

const visualBaselineDirectory = resolve(studioRoot, "test/visual-baselines");
const visualBaselineContractPath = resolve(visualBaselineDirectory, "media-studio.json");
const visualBaselineContract = {
  contractVersion: 1,
  playwrightVersion: expectedPlaywrightVersion,
  browser: { name: "Chromium", version: browserEvidence.browserVersion,
    revision: browserEvidence.chromiumRevision ?? "system-google-chrome" },
  runtime: { platform: process.platform, architecture: process.arch },
  render: {
    viewport: { width: 375, height: 812 }, deviceScaleFactor: 1, locale: "en-US", timezoneId: "UTC",
    colorScheme: "light", reducedMotion: "reduce", fullPage: false, animations: "disabled", caret: "hidden",
    maskColor: "#ff00ff",
  },
  snapshots: ["project-upload-setup.png", "completed-upload.png", "exact-artifact-version.png", "unknown-job-status.png",
    "recent-jobs-observed.png"],
  snapshotCapture: {
    "project-upload-setup.png": "project-create-form-region",
    "completed-upload.png": "artifact-intake-region",
    "exact-artifact-version.png": "exact-artifact-version-region",
    "unknown-job-status.png": "canonical-status-read-region",
    "recent-jobs-observed.png": "recent-jobs-observed-region",
  },
};
const updateVisualBaselineSetting = process.env.MEDIA_STUDIO_UPDATE_VISUAL_BASELINE;
const requestedBaselineUpdates = updateVisualBaselineSetting === undefined
  || updateVisualBaselineSetting === "false"
  ? new Set() : new Set(updateVisualBaselineSetting.split(",").map((name) => name.trim()));
const knownSnapshotNames = new Set(visualBaselineContract.snapshots);
assert.ok(updateVisualBaselineSetting === undefined || updateVisualBaselineSetting === "false"
  || (requestedBaselineUpdates.size > 0
    && [...requestedBaselineUpdates].every((name) => knownSnapshotNames.has(name))),
"MEDIA_STUDIO_UPDATE_VISUAL_BASELINE must be unset, false, or a comma-separated list of named snapshots.");
const updatesVisualBaseline = (name) => requestedBaselineUpdates.has(name);

async function readVisualBaselineContract() {
  try {
    return JSON.parse(await readFile(visualBaselineContractPath, "utf8"));
  } catch (error) {
    throw new Error(`Media Studio visual baseline contract is missing or unreadable at ${visualBaselineContractPath}.`,
      { cause: error });
  }
}

if (requestedBaselineUpdates.size > 0) {
  assert.equal(visualMode, "strict", "baseline updates are allowed only in strict visual mode.");
  assert.equal(browserEvidence.kind, "PLAYWRIGHT_PINNED_CHROMIUM",
    "baseline updates require the installed Playwright-pinned Chromium binary.");
  const recordedContract = await readVisualBaselineContract();
  assert.deepEqual(recordedContract, visualBaselineContract,
    "baseline updates must keep the approved browser, platform, viewport, and capture contract unchanged.");
}

async function checkVisualRegionBaseline(page, name, region, masks = [], prepareCaptureMasks = null,
  useStablePageClip = false) {
  if (visualMode === "off") return;
  await region.evaluate(async (element) => {
    await document.fonts.ready;
    if (document.activeElement instanceof HTMLElement) document.activeElement.blur();
    if (element instanceof HTMLElement) element.blur();
    if (element instanceof HTMLElement) element.scrollIntoView({ block: "start", inline: "nearest", behavior: "instant" });
  });
  // The stable page-clip path avoids a second locator auto-scroll after viewport-fixed masks are measured.
  if (prepareCaptureMasks && !useStablePageClip) {
    await region.screenshot({ animations: "disabled", caret: "hide" });
  }
  const captureMasks = prepareCaptureMasks ? await prepareCaptureMasks() : [];
  if (useStablePageClip) {
    for (const mask of captureMasks) {
      if (await mask.getAttribute("data-media-studio-visual-mask") === "recent-jobs-timestamp") {
        await mask.evaluate((element) => {
          const top = Number.parseFloat(element.style.top);
          // Keep the viewport-fixed mask aligned with the locator capture's post-scroll raster origin.
          element.style.top = `${top + 1}px`;
        });
      }
    }
  }
  const viewportWidth = await page.evaluate(() => window.innerWidth);
  await page.mouse.move(viewportWidth - 1, 0);
  const screenshotOptions = { animations: "disabled", caret: "hide",
    mask: [...masks, ...captureMasks], maskColor: "#ff00ff" };
  let image;
  if (useStablePageClip) {
    const bounds = await region.boundingBox();
    assert.ok(bounds, `${name} must have a stable visible capture region`);
    const deviceScaleFactor = await page.evaluate(() => window.devicePixelRatio);
    const left = Math.floor(bounds.x * deviceScaleFactor) / deviceScaleFactor;
    // Match the reviewed locator capture's post-scroll raster origin without scrolling a second time.
    const top = Math.floor(bounds.y * deviceScaleFactor) / deviceScaleFactor + 1 / deviceScaleFactor;
    const right = Math.ceil((bounds.x + bounds.width) * deviceScaleFactor) / deviceScaleFactor;
    const bottom = Math.ceil((bounds.y + bounds.height) * deviceScaleFactor) / deviceScaleFactor
      + 1 / deviceScaleFactor;
    image = await page.screenshot({ ...screenshotOptions,
      clip: { x: left, y: top, width: right - left, height: bottom - top } });
  } else {
    const restoreOrigin = name === "completed-upload.png" ? await alignCompletedUploadCapture(region) : null;
    try {
      image = await region.screenshot(screenshotOptions);
    } finally {
      if (restoreOrigin) await restoreOrigin();
    }
  }
  try {
    await compareVisualBaseline(name, image);
  } catch (error) {
    const directory = process.env.MEDIA_STUDIO_FAILURE_DIAGNOSTIC_DIR?.trim();
    if (visualMode === "strict" && name === "completed-upload.png" && directory) {
      try {
        await saveCompletedUploadFailure(directory, image, region, [...masks, ...captureMasks]);
        process.stderr.write("Saved the failing completed-upload image and geometry to the private diagnostic directory.\n");
      } catch {
        process.stderr.write("Could not save the private completed-upload diagnostic.\n");
      }
    }
    throw error;
  }
}

async function compareVisualBaseline(name, image) {
  if (visualMode === "off") return;
  if (visualMode === "candidate") {
    await mkdir(visualCandidateDirectory, { recursive: true });
    await writeFile(resolve(visualCandidateDirectory, name), image);
    await writeFile(resolve(visualCandidateDirectory, "media-studio.json"), `${JSON.stringify(visualBaselineContract, null, 2)}\n`);
    process.stderr.write(`Captured candidate Media Studio visual ${name} (${image.length} bytes) for review.\n`);
    return;
  }
  const imagePath = resolve(visualBaselineDirectory, name);
  if (updatesVisualBaseline(name)) {
    assert.equal(visualMode, "strict", "baseline updates are allowed only in strict visual mode.");
    const recordedContract = await readVisualBaselineContract();
    assert.deepEqual(recordedContract, visualBaselineContract,
      "baseline updates must keep the approved browser, platform, viewport, and capture contract unchanged.");
    await mkdir(visualBaselineDirectory, { recursive: true });
    await writeFile(imagePath, image);
    await writeFile(visualBaselineContractPath, `${JSON.stringify(visualBaselineContract, null, 2)}\n`);
    process.stderr.write(`Updated Media Studio visual baseline ${name} (${image.length} bytes).\n`);
    return;
  }

  const recordedContract = await readVisualBaselineContract();
  assert.deepEqual(recordedContract, visualBaselineContract,
    "unsupported visual-baseline browser, platform, viewport, or render settings; use the pinned Linux x64 Chromium setup");
  let expected;
  try {
    expected = await readFile(imagePath);
  } catch (error) {
    throw new Error(`Media Studio visual baseline image is missing or unreadable at ${imagePath}; `
      + `run the pinned OIDC selector with MEDIA_STUDIO_UPDATE_VISUAL_BASELINE=${name} to create only this snapshot.`,
    { cause: error });
  }
  if (image.equals(expected)) return;
  // The pinned renderer contract is unchanged. PNG container bytes can differ
  // even when every decoded RGBA pixel is identical. No pixel tolerance or
  // additional masking is allowed; malformed/unsupported images fail closed.
  const pixels = comparePngBuffers(expected, image);
  assert.equal(pixels.differingPixels, 0, `${name} differs from the reviewed pixel baseline `
    + `(${pixels.differingPixels} pixels; bounds=${JSON.stringify(pixels.bounds)}; `
    + `max channel delta=${pixels.maximumChannelDelta}; `
    + `expected sha256=${createHash("sha256").update(expected).digest("hex")}, `
    + `actual sha256=${createHash("sha256").update(image).digest("hex")}); inspect before any baseline change.`);
}

function requiredEnv(name) {
  const value = process.env[name]?.trim();
  if (!value) throw new Error(`${name} is required for the Media Studio browser journey.`);
  return value;
}

function positivePort(value) {
  const port = Number(value);
  if (!Number.isSafeInteger(port) || port < 1 || port > 65535) throw new Error("A valid loopback port is required.");
  return port;
}

const emit = (event) => process.stdout.write(`${JSON.stringify(event)}\n`);
const inputLines = createInterface({ input: process.stdin, crlfDelay: Infinity })[Symbol.asyncIterator]();
async function awaitLine(expected) {
  const { value, done } = await inputLines.next();
  assert.equal(done, false, `stdin closed while waiting for ${expected}`);
  assert.equal(value, expected);
}

function deterministicWave(size) {
  assert.ok(size > 10 * 1024 * 1024);
  const bytes = Buffer.alloc(size);
  bytes.write("RIFF", 0, "ascii");
  bytes.writeUInt32LE(size - 8, 4);
  bytes.write("WAVEfmt ", 8, "ascii");
  bytes.writeUInt32LE(16, 16);
  bytes.writeUInt16LE(1, 20);
  bytes.writeUInt16LE(1, 22);
  bytes.writeUInt32LE(8_000, 24);
  bytes.writeUInt32LE(16_000, 28);
  bytes.writeUInt16LE(2, 32);
  bytes.writeUInt16LE(16, 34);
  bytes.write("data", 36, "ascii");
  bytes.writeUInt32LE(size - 44, 40);
  for (let index = 44; index < bytes.length; index += 1) bytes[index] = (index * 31 + 17) & 0xff;
  return bytes;
}

async function signIn(page, baseUrl, contextResponse, onStage = () => {}) {
  onStage("opening_studio");
  await page.goto(baseUrl);
  await page.getByRole("heading", { name: "Media Studio" }).waitFor();
  onStage("studio_ready");
  await page.getByRole("button", { name: "Sign in with your organization" }).click();
  onStage("sign_in_clicked");
  const issuerOrigin = new URL(issuer).origin;
  const appOrigin = new URL(baseUrl).origin;
  await page.waitForURL((url) => url.origin === issuerOrigin
    || (url.origin === appOrigin && url.searchParams.has("state")
      && (url.searchParams.has("code") || url.searchParams.has("error"))), { timeout: 30_000 });
  onStage(page.url().startsWith(issuer) ? "identity_provider_opened" : "oidc_callback_opened");
  if (page.url().startsWith(issuer)) {
    const loginForm = page.locator("input#username");
    if (await loginForm.isVisible({ timeout: 3_000 }).catch(() => false)) {
      await loginForm.fill(username);
      await page.locator("input#password").fill(password);
      await page.locator("#kc-login").click();
      onStage("identity_provider_submitted");
    }
  }
  await page.waitForURL((url) => url.origin === appOrigin && !url.search, { timeout: 30_000 });
  onStage("app_callback_returned");
  const response = await contextResponse;
  assert.ok(response, "the Media host returned no context response after sign-in");
  onStage("context_response_received");
  assert.equal(response.status(), 200);
  const context = await response.json();
  assert.equal(context.scope, "DEV_ONLY");
  assert.equal(context.tenantId, expectedTenant);
  assert.equal(context.capabilities?.artifactUpload, true, "the verified owner context must admit upload for this test principal");
  assert.ok(context.principalId.startsWith("oidc:"));
  await page.getByLabel("Workspace ID").waitFor();
  assert.equal(await page.getByLabel("Workspace ID").inputValue(), context.selectedAuthorizedWorkspaceId);
  return context;
}

async function installTestOidc(page) {
  const issuerBase = issuer.endsWith("/") ? issuer.slice(0, -1) : issuer;
  let expectedChallenge = null;
  const code = `studio-test-${createHash("sha256").update(browserTestToken).digest("hex").slice(0, 20)}`;
  await page.route(`${issuerBase}/.well-known/openid-configuration`, async (route) => {
    await route.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({
      issuer, authorization_endpoint: `${issuerBase}/authorize`, token_endpoint: `${issuerBase}/token`,
    }) });
  });
  await page.route(`${issuerBase}/authorize**`, async (route) => {
    const request = new URL(route.request().url());
    assert.equal(request.searchParams.get("response_type"), "code");
    assert.equal(request.searchParams.get("client_id"), clientId);
    assert.equal(request.searchParams.get("code_challenge_method"), "S256");
    const state = request.searchParams.get("state");
    assert.ok(state);
    expectedChallenge = request.searchParams.get("code_challenge");
    assert.ok(expectedChallenge);
    const redirect = new URL(request.searchParams.get("redirect_uri"));
    redirect.searchParams.set("code", code);
    redirect.searchParams.set("state", state);
    await route.fulfill({ status: 302, headers: { location: redirect.toString() } });
  });
  await page.route(`${issuerBase}/token`, async (route) => {
    const body = new URLSearchParams(route.request().postData() ?? "");
    assert.equal(body.get("grant_type"), "authorization_code");
    assert.equal(body.get("client_id"), clientId);
    assert.equal(body.get("code"), code);
    assert.ok(body.get("code_verifier"));
    assert.equal(createHash("sha256").update(body.get("code_verifier")).digest("base64url"), expectedChallenge,
      "the browser completed the exact S256 PKCE challenge created for this login");
    await route.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({
      access_token: browserTestToken, token_type: "Bearer", expires_in: 600,
    }) });
  });
}

// Read the existing receiver ledger through Studio without issuing another delivery.
async function runStudioJ22Hosted(page, verifiedContext, observed) {
  const artifactId = requiredEnv("MEDIA_J22_STUDIO_ARTIFACT_ID");
  const versionId = requiredEnv("MEDIA_J22_STUDIO_VERSION_ID");
  const otherArtifactId = requiredEnv("MEDIA_J22_STUDIO_OTHER_ARTIFACT_ID");
  const otherVersionId = requiredEnv("MEDIA_J22_STUDIO_OTHER_VERSION_ID");
  const requestId = requiredEnv("MEDIA_J22_STUDIO_REQUEST_ID");
  const expectedReceipt = requiredEnv("MEDIA_J22_STUDIO_RECEIPT");
  const expectedDigest = requiredEnv("MEDIA_J22_STUDIO_DIGEST");
  assert.equal(verifiedContext.principalId, requiredEnv("MEDIA_J22_STUDIO_PRINCIPAL_ID"));
  const selection = page.waitForResponse((r) => r.request().method() === "PUT"
    && new URL(r.url()).pathname === "/api/v1/workspace-context");
  await page.getByRole("button", { name: "Confirm workspace", exact: true }).click();
  assert.equal((await selection).status(), 204);
  const workspace = page.getByRole("region", { name: "Existing artifact delivery" });
  await workspace.waitFor();
  const writes = [];
  page.on("request", (request) => {
    if (!["GET", "HEAD", "OPTIONS"].includes(request.method())) writes.push(request.url());
  });
  const open = async (id, version) => {
    await workspace.getByLabel("Artifact ID", { exact: true }).fill(id);
    await workspace.getByLabel("Artifact version ID", { exact: true }).fill(version);
    const metadata = page.waitForResponse((r) => r.request().method() === "GET"
      && new URL(r.url()).pathname === `/dev/v1/artifacts/${encodeURIComponent(id)}/metadata`
      && new URL(r.url()).searchParams.get("versionId") === version);
    await workspace.getByRole("button", { name: "Inspect existing version" }).press("Enter");
    assert.equal((await metadata).status(), 200);
    await workspace.getByRole("region", { name: "J22 delivery readback" }).waitFor();
  };
  const read = async (id) => {
    const panel = workspace.getByRole("region", { name: "J22 delivery readback" });
    await panel.getByLabel("Delivery request ID").fill(id);
    const response = page.waitForResponse((r) => r.request().method() === "GET"
      && new URL(r.url()).pathname === `/dev/v1/exports/${encodeURIComponent(id)}`);
    await panel.getByRole("button", { name: "Read delivery acknowledgment" }).press("Enter");
    return { panel, response: await response };
  };
  await open(artifactId, versionId);
  const delivered = await read(requestId);
  assert.equal(delivered.response.status(), 200);
  const receipt = await delivered.response.json();
  assert.equal(receipt.artifactId, artifactId);
  assert.equal(receipt.artifactVersionId, versionId);
  assert.equal(receipt.destinationReceiptRef, expectedReceipt);
  assert.equal(receipt.artifactDigest, expectedDigest);
  await delivered.panel.getByText("Delivered with verified destination receipt.").waitFor();
  assert.ok((await delivered.panel.textContent()).includes(expectedReceipt));
  assert.ok((await delivered.panel.textContent()).includes(expectedDigest));
  await open(otherArtifactId, otherVersionId);
  const mismatch = await read(requestId);
  assert.equal(mismatch.response.status(), 200);
  await mismatch.panel.getByText("Delivery could not be confirmed for this exact version. Check the request ID and read again.").waitFor();
  assert.ok(!(await mismatch.panel.textContent()).includes(expectedReceipt));
  assert.deepEqual(writes, [], "inspection must never resend or mutate the delivery");
  assert.equal(observed.pageErrors.length, 0);
  let newRequestId;
  if (process.env.MEDIA_J22_STUDIO_NEW_ARTIFACT_ID) {
    const nextArtifact = requiredEnv("MEDIA_J22_STUDIO_NEW_ARTIFACT_ID");
    const nextVersion = requiredEnv("MEDIA_J22_STUDIO_NEW_VERSION_ID");
    await open(nextArtifact, nextVersion);
    const panel = workspace.getByRole("region", { name: "Artifact version export" });
    await panel.getByLabel("Destination ID").fill("dev-http-receiver");
    await assertStudioKeyboardAction(page, panel.getByRole("button", { name: "Request export" }), "J22 request export");
    const submitted = page.waitForResponse((r) => r.request().method() === "POST" && new URL(r.url()).pathname === "/dev/v1/exports");
    await panel.getByRole("button", { name: "Request export" }).press("Enter");
    const first = await submitted;
    assert.equal(first.status(), 202);
    const body = await first.json();
    assert.equal(body.artifactId, nextArtifact);
    assert.equal(body.artifactVersionId, nextVersion);
    assert.equal(body.destinationConfirmed, false);
    newRequestId = body.requestId;
    const readback = page.waitForResponse((r) => r.request().method() === "GET" && new URL(r.url()).pathname === `/dev/v1/exports/${encodeURIComponent(newRequestId)}`);
    await panel.getByRole("button", { name: "Read export outcome" }).click();
    assert.equal((await readback).status(), 200);
    const resume = page.waitForResponse((r) => r.request().method() === "POST" && new URL(r.url()).pathname === "/dev/v1/exports");
    await panel.getByRole("button", { name: "Reconcile or resume the same export" }).click();
    const reconciled = await resume;
    assert.equal(reconciled.status(), 200);
    const confirmed = await reconciled.json();
    assert.equal(confirmed.requestId, newRequestId);
    assert.equal(confirmed.destinationConfirmed, true);
    await panel.getByText(/Delivered with destination receipt/u).waitFor();
  }
  emit({ event: "studio-j22-readback", requestId, artifactId, versionId, receipt: expectedReceipt, digest: expectedDigest, newRequestId });
}

// Exercise the real hosted J18 controls against the managed launcher. The parent
// restarts Media after admission and before this page reads the job outcome.
async function runStudioJ18Hosted(page, verifiedContext, observed) {
  const stage = (name) => process.stderr.write(`J18 Studio: ${name}\n`);
  stage("context verified");
  const projectId = requiredEnv("MEDIA_J18_STUDIO_PROJECT_ID");
  const revisionId = requiredEnv("MEDIA_J18_STUDIO_REVISION_ID");
  const principalId = requiredEnv("MEDIA_J18_STUDIO_PRINCIPAL_ID");
  const submits = [];
  page.on("request", (request) => {
    if (request.method() === "POST" && new URL(request.url()).pathname === "/api/v2/jobs") submits.push(request);
  });
  assert.equal(verifiedContext.principalId, principalId);
  const selected = page.waitForResponse((r) => r.request().method() === "PUT"
    && new URL(r.url()).pathname === "/api/v1/workspace-context");
  await page.getByRole("button", { name: "Confirm workspace", exact: true }).click();
  stage("workspace confirmation clicked");
  const selectionResponse = await selected;
  stage(`workspace response ${selectionResponse.status()}`);
  if (selectionResponse.status() !== 204) {
    assert.fail(`Workspace selection returned ${selectionResponse.status()}`);
  }
  stage("workspace selected");
  const projectPath = `/dev/v1/projects/${encodeURIComponent(projectId)}`;
  const projectRead = page.waitForResponse((r) => r.request().method() === "GET"
    && new URL(r.url()).pathname === projectPath);
  await page.getByLabel("Project ID", { exact: true }).fill(projectId);
  await page.getByRole("button", { name: "Open project by ID", exact: true }).click();
  const projectResponse = await projectRead;
  if (projectResponse.status() !== 200) {
    assert.fail(`Project read ${projectResponse.status()}: ${await projectResponse.text()}`);
  }
  stage("project opened");
  const panel = page.getByRole("region", { name: "J18 final render submission" });
  await panel.getByRole("button", { name: "Prepare final render" }).waitFor();
  if (j18PreparationOnly) {
    assert.equal(await page.getByTestId("readback-revision-id").textContent(), revisionId);
    assert.equal(submits.length, 0);
    emit({ event: "studio-j18-project-opened", projectId, revisionId });
    return;
  }
  await panel.getByLabel("Creative source profile").selectOption("original");
  const prepared = page.waitForResponse((r) => r.request().method() === "GET"
    && new URL(r.url()).pathname === `${projectPath}/revisions/${encodeURIComponent(revisionId)}`
    && new URL(r.url()).searchParams.get("prepareRender") === "j18");
  await assertStudioKeyboardAction(page, panel.getByRole("button", { name: "Prepare final render" }), "J18 prepare render");
  await panel.getByRole("button", { name: "Prepare final render" }).click();
  const preparationResponse = await prepared;
  assert.equal(preparationResponse.status(), 200);
  stage("render prepared");
  const preparation = (await preparationResponse.json()).renderPreparation;
  assert.equal(preparation.projectRevisionRef.projectId, projectId);
  assert.equal(preparation.projectRevisionRef.revisionId, revisionId);
  assert.match(preparation.effectDigest, /^sha256:[a-f0-9]{64}$/u);
  const submit = panel.getByRole("button", { name: "Submit confirmed render" });
  assert.equal(await submit.isDisabled(), true);
  await panel.getByLabel("Confirm the displayed effect digest").check();
  const submitted = page.waitForResponse((r) => r.request().method() === "POST"
    && new URL(r.url()).pathname === "/api/v2/jobs");
  await submit.click();
  const response = await submitted;
  assert.equal(response.status(), 202);
  stage("render acknowledged");
  const acknowledgment = await response.json();
  assert.equal(acknowledgment.outcome, "REQUEST_ACKNOWLEDGED");
  assert.equal(acknowledgment.requestId, preparation.requestId);
  await panel.getByRole("button", { name: "Read render outcome" }).waitFor();
  emit({ event: "studio-j18-acknowledged", projectId, revisionId, requestId: acknowledgment.requestId,
    jobId: acknowledgment.logicalJobId });
  const readPublished = async () => {
    const deadline = Date.now() + 120_000;
    while (Date.now() < deadline) {
      const read = page.waitForResponse((r) => r.request().method() === "GET"
        && new URL(r.url()).pathname === `/api/v2/jobs/${encodeURIComponent(acknowledgment.logicalJobId)}`);
      await panel.getByRole("button", { name: "Read render outcome" }).click();
      const response = await read;
      assert.equal(response.status(), 200);
      const result = (await response.json()).job?.result?.j18MultitrackRenderResult;
      if (result) {
        await panel.getByText(/^Published:/u).waitFor();
        return result;
      }
      await delay(500);
    }
    assert.fail("the Studio job did not publish within the observation window");
  };
  const beforeRestart = await readPublished();
  stage("render published");
  emit({ event: "studio-j18-published-before-restart", jobId: acknowledgment.logicalJobId,
    artifactId: beforeRestart.artifactVersionRef.artifactId, digest: beforeRestart.contentDigest });
  await awaitLine("studio-j18-host-restarted");
  stage("host restarted");
  // Reopening unmounts the panel. The saved request marker must recover the
  // same admission and must never offer another submit for this revision.
  const reopened = page.waitForResponse((r) => r.request().method() === "GET"
    && new URL(r.url()).pathname === projectPath);
  await page.getByRole("button", { name: "Open project by ID", exact: true }).click();
  assert.equal((await reopened).status(), 200);
  await panel.getByRole("button", { name: "Read render outcome" }).waitFor();
  const published = await readPublished();
  assert.deepEqual(published, beforeRestart, "published result is unchanged after restart");
  assert.equal(published.projectRevisionRef.projectId, projectId);
  assert.equal(published.projectRevisionRef.revisionId, revisionId);
  assert.equal(await panel.getByRole("button", { name: "Submit confirmed render" }).count(), 0);
  assert.equal(submits.length, 1, "reopening and reading the job must not resubmit it");
  await panel.getByRole("region", { name: "J18 published artifact review" }).waitFor();
  assert.equal(observed.pageErrors.length, 0);
  stage("published result reopened");
  emit({ event: "studio-j18-published", jobId: acknowledgment.logicalJobId,
    artifactId: published.artifactVersionRef.artifactId, versionId: published.artifactVersionRef.versionId,
    digest: published.contentDigest });
}

async function runStudioStoryboardComposition(page, baseUrl, verifiedContext, observed) {
  const projectId = requiredEnv("MEDIA_J09_STUDIO_PROJECT_ID");
  const expectedRevisionId = requiredEnv("MEDIA_J09_STUDIO_REVISION_ID");
  const scenePlanId = requiredEnv("MEDIA_J09_STUDIO_PLAN_ID");
  const semanticVersion = requiredEnv("MEDIA_J09_STUDIO_PLAN_VERSION");
  const expectedClipId = requiredEnv("MEDIA_J09_STUDIO_CLIP_ID");
  const sceneRefs = JSON.parse(requiredEnv("MEDIA_J09_STUDIO_SCENE_REFS"));
  const authoredFields = JSON.parse(requiredEnv("MEDIA_J09_STUDIO_AUTHORED_FIELDS"));
  assert.equal(verifiedContext.tenantId, expectedTenant);
  assert.ok(Array.isArray(sceneRefs) && sceneRefs.length > 0);
  const workspaceId = verifiedContext.selectedAuthorizedWorkspaceId;
  const workspaceSelection = page.waitForResponse((response) => response.request().method() === "PUT"
    && new URL(response.url()).pathname === "/api/v1/workspace-context");
  await page.getByRole("button", { name: "Confirm workspace", exact: true }).click();
  assert.equal((await workspaceSelection).status(), 204);

  const exactProjectRead = page.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === `/dev/v1/projects/${encodeURIComponent(projectId)}`);
  const exactRevisionRead = page.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === `/dev/v1/projects/${encodeURIComponent(projectId)}/revisions/${encodeURIComponent(expectedRevisionId)}`);
  await page.getByLabel("Project ID", { exact: true }).fill(projectId);
  await page.getByRole("button", { name: "Open project by ID", exact: true }).click();
  const exactProjectResponse = await exactProjectRead;
  assert.equal(exactProjectResponse.status(), 200);
  const exactProjectBody = await exactProjectResponse.json();
  assert.equal(exactProjectBody.project?.tenantId, verifiedContext.tenantId);
  assert.equal(exactProjectBody.project?.projectId, projectId);
  assert.equal(exactProjectBody.currentRevision?.tenantId, verifiedContext.tenantId);
  const exactRevisionResponse = await exactRevisionRead;
  assert.equal(exactRevisionResponse.status(), 200);
  const exactRevisionBody = await exactRevisionResponse.json();
  assert.equal(exactRevisionBody.revision?.tenantId, verifiedContext.tenantId);
  assert.equal(exactRevisionBody.revision?.projectId, projectId);
  assert.equal(exactRevisionBody.revision?.revisionId, expectedRevisionId);
  await page.getByRole("heading", { name: "Storyboard and shot plan", exact: true }).waitFor();

  await page.getByLabel("ScenePlan ID", { exact: true }).fill(scenePlanId);
  await page.getByLabel("New semantic version", { exact: true }).fill(semanticVersion);
  await page.getByLabel("Advanced JSON", { exact: true }).click();
  await page.getByLabel("Exact ordered SceneGraph references (JSON array)", { exact: true }).fill(JSON.stringify(sceneRefs));
  await page.getByLabel("Versioned brief, scenes, shots, and transitions (JSON)", { exact: true }).fill(JSON.stringify(authoredFields));
  await page.getByLabel(/I confirm this exact ScenePlan target/u).check();
  const projectPath = `/dev/v1/projects/${encodeURIComponent(projectId)}`;
  const saveResponsePromise = page.waitForResponse((response) => response.request().method() === "POST"
    && new URL(response.url()).pathname === `${projectPath}/storyboard-plans`);
  await page.getByRole("button", { name: "Save immutable storyboard draft", exact: true }).click();
  const saveResponse = await saveResponsePromise;
  assert.equal(saveResponse.status(), 200, await saveResponse.text());
  const saveResponseBody = await saveResponse.json();
  assert.equal(saveResponseBody.outcome, "ACKNOWLEDGED");
  assert.equal(saveResponseBody.persistedEdition?.state, "PERSISTED_DRAFT");
  assert.equal(saveResponseBody.persistedEdition?.scenePlanRef?.identity?.scenePlanId, scenePlanId);
  assert.equal(saveResponseBody.persistedEdition?.scenePlanRef?.identity?.tenantId, verifiedContext.tenantId);
  assert.equal(saveResponseBody.persistedEdition?.scenePlanRef?.identity?.semanticVersion, semanticVersion);
  assert.equal(saveResponseBody.persistedEdition?.projectRevisionRef?.identity?.revisionId, expectedRevisionId);
  assert.equal(saveResponseBody.persistedEdition?.projectRevisionRef?.identity?.tenantId, verifiedContext.tenantId);
  assert.equal(saveResponseBody.boundRefs?.timelineRef?.identity?.tenantId, verifiedContext.tenantId);
  await page.getByText(/Exact SceneGraph metadata: RESOLVED_EXACT/u).waitFor();
  assert.equal(await page.locator('[data-storyboard-rights="UNKNOWN"]').textContent(), "UNKNOWN");
  assert.equal(await page.locator('[data-storyboard-review="UNKNOWN"]').textContent(), "UNKNOWN");
  assert.equal(await page.locator('[data-storyboard-render-admission="NOT_ADMITTED"]').textContent(), "NOT_ADMITTED");
  await page.getByLabel("Width in pixels", { exact: true }).fill("32");
  await page.getByLabel("Height in pixels", { exact: true }).fill("32");
  await page.getByLabel("Frames per second", { exact: true }).fill("25");

  const mapping = page.locator('select[id^="storyboard-shot-clip-"]');
  await mapping.first().waitFor();
  assert.equal(await mapping.count(), 3, "the browser maps every persisted authored shot");
  const shotMappings = [];
  for (let index = 0; index < await mapping.count(); index += 1) {
    const select = mapping.nth(index);
    const label = await page.locator(`label[for="${await select.getAttribute("id")}"]`).textContent();
    const match = /Scene\s+(\S+)\s+·\s+shot\s+(\S+)\s+timeline clip/u.exec(label ?? "");
    assert.ok(match, `shot mapping label is exact: ${label}`);
    const shotId = match[2];
    const clipId = shotId === "planned-red" ? "clip-red"
      : shotId === "planned-blue" ? "clip-blue" : shotId === "planned-after-gap" ? expectedClipId : null;
    assert.ok(clipId, `no unrecognized plan shot ${shotId}`);
    await select.selectOption(clipId);
    shotMappings.push({ sceneId: match[1], shotId, clipId, layerOrder: index });
  }
  await page.getByLabel(/I confirm this exact authored shot-to-clip mapping/u).check();
  assert.equal(await page.locator('[data-storyboard-render="bound"]').count(), 1,
    "the exact saved ScenePlan and every clip mapping produce one bound render action");
  assert.equal(await page.getByRole("button", { name: "Render saved storyboard", exact: true }).isEnabled(), true,
    "the render action is enabled only after the exact plan-to-clip binding is confirmed");
  const saveRequest = observed.requests.find(({ method, path }) => method === "POST" && path === `${projectPath}/storyboard-plans`);
  assert.ok(saveRequest?.body);
  emit({ event: "studio-storyboard-plan-saved", projectId, revisionId: expectedRevisionId,
    workspaceId, scenePlanId, semanticVersion, saveRequestBody: saveRequest.body, saveResponseBody, shotMappings });
  await awaitLine("studio-storyboard-render-armed");

  let interceptedRenderBody = null;
  await page.route(`${baseUrl}${projectPath}/renders`, async (route) => {
    interceptedRenderBody = route.request().postData();
    assert.ok(interceptedRenderBody);
    emit({ event: "studio-storyboard-render-attempt", renderRequestBody: interceptedRenderBody });
    await awaitLine("studio-storyboard-render-authorized");
    await route.continue();
  }, { times: 1 });
  const renderResponsePromise = page.waitForResponse((response) => response.request().method() === "POST"
    && new URL(response.url()).pathname === `${projectPath}/renders`);
  await page.getByRole("button", { name: "Render saved storyboard", exact: true }).click();
  const renderResponse = await renderResponsePromise;
  assert.equal(renderResponse.status(), 201, await renderResponse.text());
  const renderResponseBody = await renderResponse.json();
  emit({ event: "studio-storyboard-render-response", renderResponseStatus: renderResponse.status(), renderResponseBody });
  const renderId = renderResponseBody.renderId;
  assert.ok(renderId);
  assert.equal(renderResponseBody.lineage?.storyboardPlanId, scenePlanId);
  assert.equal(renderResponseBody.lineage?.storyboardPlanSemanticVersion, semanticVersion);
  assert.deepEqual(renderResponseBody.lineage?.storyboardShots?.map(({ sceneId, shotId, clipId, layerOrder }) =>
    ({ sceneId, shotId, clipId, layerOrder })), shotMappings);
  await page.getByRole("heading", { name: "Registered render · created", exact: true }).waitFor();
  const readbackResponsePromise = page.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === `${projectPath}/renders/${encodeURIComponent(renderId)}`);
  await page.getByRole("button", { name: "Reopen render from the host", exact: true }).click();
  const readbackResponse = await readbackResponsePromise;
  assert.equal(readbackResponse.status(), 200);
  const readbackResponseBody = await readbackResponse.json();
  assert.equal(readbackResponseBody.renderId, renderId);
  assert.deepEqual(readbackResponseBody.lineage, renderResponseBody.lineage);

  const artifactId = renderResponseBody.artifact.artifactId;
  const artifactVersionId = renderResponseBody.artifact.artifactVersionId;
  assert.ok(artifactId && artifactVersionId, "the rendered artifact has an exact registered version");
  const outputs = page.locator('[data-outputs="DEV_ONLY"]');
  await outputs.getByRole("radio", { name: /Render artifact version/u }).check();
  const openReviewResponse = page.waitForResponse((response) => response.request().method() === "POST"
    && new URL(response.url()).pathname === "/dev/v1/reviews");
  await outputs.getByRole("button", { name: "Open review case", exact: true }).click();
  const opened = await openReviewResponse;
  assert.equal(opened.status(), 201, await opened.text());
  const openedBody = await opened.json();
  const reviewCaseId = openedBody.reviewCaseId;
  const subjectReference = `artifact_version:${artifactId}@${artifactVersionId}`;
  assert.ok(reviewCaseId);
  assert.equal(openedBody.subject.reference, subjectReference);
  assert.equal(openedBody.reviewState.establishesApproval, false);
  await outputs.locator(`[data-review-case="${reviewCaseId}"]`).waitFor();
  const reviewRead = page.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === `/dev/v1/reviews/${encodeURIComponent(reviewCaseId)}`);
  await outputs.getByRole("button", { name: "Re-read review case", exact: true }).click();
  const reviewResponse = await reviewRead;
  assert.equal(reviewResponse.status(), 200);
  const reviewBody = await reviewResponse.json();
  assert.equal(reviewBody.subject.reference, subjectReference);
  assert.equal(reviewBody.reviewState.establishesApproval, false);
  assert.equal(reviewBody.reviewState.humanReviewApproval, false);
  assert.equal(observed.requests.filter(({ method, path }) => method === "POST" && path.endsWith("/decisions")).length, 0,
    "opening the DEV_ONLY review does not record a human decision");

  emit({ event: "studio-storyboard-review-opened", reviewCaseId });
  await awaitLine("studio-storyboard-delivery-authorized");
  const exportForm = page.locator("#export-form");
  await exportForm.getByLabel("Destination ID").fill("dev-http-receiver");
  await assertStudioKeyboardAction(page, exportForm.getByRole("button", { name: "Export render artifact" }), "J09 export render");
  const exportResponse = () => page.waitForResponse((response) => response.request().method() === "POST"
    && new URL(response.url()).pathname === "/dev/v1/exports");
  const submitted = exportResponse();
  await exportForm.getByRole("button", { name: "Export render artifact" }).click();
  const initial = await submitted;
  assert.equal(initial.status(), 202);
  const pending = await initial.json();
  assert.equal(pending.artifactId, artifactId);
  assert.equal(pending.artifactVersionId, artifactVersionId);
  assert.equal(pending.destinationConfirmed, false);
  const readDelivery = page.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === `/dev/v1/exports/${pending.requestId}`);
  await exportForm.getByRole("button", { name: "Check again" }).click();
  assert.equal((await readDelivery).status(), 200);
  const reconciledResponse = exportResponse();
  await exportForm.getByRole("button", { name: "Export render artifact" }).click();
  const reconciled = await reconciledResponse;
  assert.equal(reconciled.status(), 200);
  const delivered = await reconciled.json();
  assert.equal(delivered.requestId, pending.requestId);
  assert.equal(delivered.destinationConfirmed, true);
  await page.getByRole("article", { name: "Export result" }).getByText("Delivered with destination receipt").waitFor();

  const renderRequest = observed.requests.find(({ method, path }) => method === "POST" && path === `${projectPath}/renders`);
  assert.ok(saveRequest.body && renderRequest?.body);
  assert.equal(renderRequest.body, interceptedRenderBody);
  const renderRequestBody = JSON.parse(renderRequest.body);
  assert.deepEqual(renderRequestBody.storyboardRenderBinding, {
    scenePlanId, semanticVersion, gapPolicy: "BLACK", shotBindings: shotMappings,
  }, "the real Studio render request is bound to the exact saved ScenePlan edition and every chosen clip");
  assert.equal(renderRequest.tenant, verifiedContext.tenantId,
    "the render request carries the host-verified tenant to the Media render client");
  const renderReadbackRequest = observed.requests.find(({ method, path }) => method === "GET"
    && path === `${projectPath}/renders/${encodeURIComponent(renderId)}`);
  assert.ok(renderReadbackRequest, "the Studio reopened the exact registered render from Media");
  assert.equal(renderReadbackRequest.tenant, verifiedContext.tenantId,
    "the render readback carries the host-verified tenant");
  assert.ok(observed.requests.every(({ authorization }) => authorization?.startsWith("Bearer ")),
    "Studio sends the signed test OIDC token only in the authorization header");
  const workspaceSelectionRequests = observed.requests.filter(({ path }) => path === "/api/v1/workspace-context");
  assert.equal(workspaceSelectionRequests.length, 1, "the browser makes one explicit workspace-context selection");
  const workspaceSelectionRequest = workspaceSelectionRequests[0];
  assert.equal(workspaceSelectionRequest.method, "PUT");
  assert.ok(workspaceSelectionRequest.authorization?.startsWith("Bearer "),
    "the workspace-context selection carries the signed test OIDC bearer");
  assert.equal(workspaceSelectionRequest.tenant, verifiedContext.tenantId,
    "workspace selection uses the tenant resolved from the authenticated DEV_ONLY context");
  const firstProjectRequestIndex = observed.requests.findIndex(({ path }) => path === projectPath || path.startsWith(`${projectPath}/`));
  const workspaceSelectionIndex = observed.requests.indexOf(workspaceSelectionRequest);
  assert.ok(workspaceSelectionIndex >= 0 && firstProjectRequestIndex > workspaceSelectionIndex,
    "the sole workspace-context selection precedes all project reads and writes");
  assert.deepEqual(observed.requests.slice(0, firstProjectRequestIndex)
    .filter(({ method, path }) => method !== "GET" && path !== "/api/v1/workspace-context"), [],
  "no other mutating Media operation is sent before the project workspace is selected");
  const projectScopedRequests = observed.requests.filter(({ path }) => path === projectPath || path.startsWith(`${projectPath}/`));
  assert.ok(projectScopedRequests.length >= 5, "Studio performs the exact project read/save/render/readback operations");
  const browserStorage = await page.evaluate(() => JSON.stringify({ ...sessionStorage }) + JSON.stringify({ ...localStorage }));
  assert.ok(!/eyJ[A-Za-z0-9_-]{10,}/u.test(browserStorage), "the access token remains in memory only");
  assert.deepEqual(observed.pageErrors, [], `Studio storyboard browser errors: ${JSON.stringify(observed.pageErrors)}`);
  return { event: "studio-storyboard-rendered", projectId, revisionId: expectedRevisionId,
    workspaceId, scenePlanId, semanticVersion, saveRequestBody: saveRequest.body, saveResponseBody,
    deliveryRequestId: delivered.requestId, renderRequestBody: renderRequest.body, renderResponseStatus: renderResponse.status(),
    renderResponseBody, readbackResponseBody, reviewCaseId, reviewBody };
}

async function assertStudioLandmarks(page) {
  assert.equal(await page.locator("main.media-studio").count(), 1, "the host exposes one main landmark");
  assert.equal(await page.getByRole("region", { name: "Project workspace" }).count(), 1,
    "the project flow is a named region inside the host main landmark");
  assert.equal(await page.getByRole("region", { name: "Artifact intake" }).count(), 1,
    "the upload flow is a named region inside the host main landmark");
  const navigation = page.getByRole("navigation", { name: "Studio workspaces" });
  assert.equal(await navigation.count(), 1, "the authenticated host exposes one labeled workspace navigation");
  assert.deepEqual(await navigation.locator("a").allTextContents(), ["Projects", "Import media", "Job status", "Recent jobs"],
    "navigation covers the currently supported host workspaces");
  const skipLink = page.getByRole("link", { name: "Skip to workspace content" });
  assert.equal(await skipLink.getAttribute("href"), "#studio-projects");
  await page.getByRole("button", { name: "Sign out" }).focus();
  await page.keyboard.press("Tab");
  assert.equal(await skipLink.evaluate((link) => link === document.activeElement), true,
    "keyboard users can skip the workspace navigation from the first host control");
  const skipLinkFocus = await skipLink.evaluate((link) => {
    const style = getComputedStyle(link);
    const bounds = link.getBoundingClientRect();
    return { focusVisible: link.matches(":focus-visible"), outlineStyle: style.outlineStyle,
      outlineWidth: Number.parseFloat(style.outlineWidth), width: bounds.width, height: bounds.height };
  });
  assert.equal(skipLinkFocus.focusVisible, true, "the skip link is exposed by keyboard focus");
  assert.equal(skipLinkFocus.outlineStyle, "solid");
  assert.ok(skipLinkFocus.outlineWidth >= 2 && skipLinkFocus.width > 0 && skipLinkFocus.height > 0,
    `the focused skip link is visible and outlined: ${JSON.stringify(skipLinkFocus)}`);
  await page.keyboard.press("Enter");
  assert.equal(await page.evaluate(() => location.hash), "#studio-projects");
  assert.equal(await page.evaluate(() => document.activeElement?.id), "studio-projects",
    "the skip link moves focus to the workspace content target");
}

async function tabToVisibleButton(page, start, target, label) {
  await start.focus();
  assert.equal(await start.evaluate((element) => element === document.activeElement), true,
    `${label}: keyboard traversal starts from its supplied control`);
  await target.waitFor({ state: "visible" });
  await page.waitForFunction((element) => element instanceof HTMLButtonElement && !element.disabled,
    await target.elementHandle());

  const tabbableControls = page.locator(
    'a[href], summary, button:not([disabled]), input:not([disabled]):not([type="hidden"]), select:not([disabled]), '
      + 'textarea:not([disabled]), [tabindex]:not([tabindex="-1"])',
  );
  const maximumTabs = await tabbableControls.count();
  for (let index = 0; index < maximumTabs; index += 1) {
    await page.keyboard.press("Tab");
    if (!await target.evaluate((element) => element === document.activeElement)) continue;

    const focus = await target.evaluate((element) => {
      const style = getComputedStyle(element);
      const bounds = element.getBoundingClientRect();
      return {
        nativeButton: element instanceof HTMLButtonElement,
        disabled: element instanceof HTMLButtonElement && element.disabled,
        tabIndex: element.tabIndex,
        focusVisible: element.matches(":focus-visible"),
        outlineStyle: style.outlineStyle,
        outlineWidth: Number.parseFloat(style.outlineWidth),
        visible: bounds.width > 0 && bounds.height > 0
          && style.visibility !== "hidden" && style.display !== "none"
          && bounds.bottom > 0 && bounds.top < window.innerHeight,
      };
    });
    assert.equal(focus.nativeButton, true, `${label} is a native button`);
    assert.equal(focus.disabled, false, `${label} is enabled`);
    assert.equal(focus.tabIndex, 0, `${label} participates in sequential keyboard navigation`);
    assert.equal(focus.focusVisible, true, `${label} exposes keyboard focus visibly`);
    assert.equal(focus.outlineStyle, "solid", `${label} has a visible focus outline`);
    assert.ok(focus.outlineWidth >= 2, `${label} focus outline is at least 2px`);
    assert.equal(focus.visible, true, `${label} is visible at the current viewport`);
    return;
  }
  assert.fail(`Tab did not reach ${label} within ${maximumTabs} available stops`);
}

function observeApi(page) {
  const requests = [];
  const responses = [];
  const pageErrors = [];
  const failures = [];
  const requestIds = new WeakMap();
  let nextRequestId = 0;
  const requestId = (request) => {
    let id = requestIds.get(request);
    if (id === undefined) { id = ++nextRequestId; requestIds.set(request, id); }
    return id;
  };
  page.on("request", (request) => {
    let url;
    try { url = new URL(request.url()); } catch { return; }
    if (!url.pathname.startsWith("/dev/v1/") && !url.pathname.startsWith("/api/v1/")) return;
    const id = requestId(request);
    const headers = request.headers();
    requests.push({ id, method: request.method(), url: `${url.origin}${url.pathname}${url.search}`, path: url.pathname,
      body: request.postData(), authorization: headers.authorization, tenant: headers["x-tenant-id"],
      principal: headers["x-principal-id"] });
  });
  page.on("response", (response) => {
    let url;
    try { url = new URL(response.url()); } catch { return; }
    if (url.pathname.startsWith("/dev/v1/") || url.pathname.startsWith("/api/v1/")) {
      responses.push({ id: requestId(response.request()), method: response.request().method(), path: url.pathname, search: url.search, status: response.status() });
    }
  });
  page.on("pageerror", (error) => pageErrors.push(error.message));
  page.on("requestfailed", (request) => {
    let framePath = "<detached>";
    try { framePath = new URL(request.frame().url()).pathname; } catch { /* Detached after a page navigation. */ }
    failures.push({ id: requestId(request), method: request.method(), url: request.url(),
      isNavigation: request.isNavigationRequest(), framePath, error: request.failure()?.errorText ?? "" });
  });
  return { requests, responses, pageErrors, failures };
}

const viteEnvironment = {
  ...process.env,
  MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT: String(proxyPort),
  VITE_MEDIA_OIDC_ISSUER: issuer,
  VITE_MEDIA_OIDC_CLIENT_ID: clientId,
};
delete viteEnvironment.MEDIA_J01_TEST_PASSWORD;
delete viteEnvironment.MEDIA_J09_STUDIO_TEST_ACCESS_TOKEN;
delete viteEnvironment.MEDIA_J18_STUDIO_TEST_ACCESS_TOKEN;
delete viteEnvironment.MEDIA_J22_STUDIO_TEST_ACCESS_TOKEN;
const viteProcess = spawn(process.execPath, [viteBinary, "--host", "127.0.0.1", "--port", String(studioPort), "--strictPort"], {
  cwd: studioRoot,
  env: viteEnvironment,
  stdio: ["ignore", "pipe", "pipe"],
});
let viteOutput = "";
const appendViteOutput = (chunk) => { viteOutput = (viteOutput + chunk).slice(-100_000); };
viteProcess.stdout.setEncoding("utf8").on("data", appendViteOutput);
viteProcess.stderr.setEncoding("utf8").on("data", appendViteOutput);
let browser;
try {
  const baseUrl = `http://127.0.0.1:${studioPort}`;
  let ready = false;
  for (let attempt = 0; attempt < 80; attempt += 1) {
    if (viteProcess.exitCode !== null) throw new Error(`Media Studio Vite exited before ready:\n${viteOutput.slice(-8_000)}`);
    try {
      const response = await fetch(baseUrl);
      if (response.ok) { ready = true; break; }
    } catch { /* Vite is starting. */ }
    await delay(250);
  }
  assert.equal(ready, true, `Media Studio Vite did not become ready:\n${viteOutput.slice(-8_000)}`);

  browser = await chromium.launch({ headless: true, executablePath: browserEvidence.executablePath });
  const contextPage = await browser.newPage({
    viewport: { width: 375, height: 812 }, deviceScaleFactor: 1, locale: "en-US", timezoneId: "UTC",
    colorScheme: "light", reducedMotion: "reduce",
  });
  if (j18Hosted || j22Hosted) {
    contextPage.setDefaultTimeout(30_000);
    contextPage.setDefaultNavigationTimeout(30_000);
  }
  if (storyboardOnly || j18Hosted || j22Hosted) await installTestOidc(contextPage);
  const observed = observeApi(contextPage);
  let contextResponseFailure = "";
  const contextResponse = contextPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === "/dev/v1/context", { timeout: 30_000 }).catch((error) => {
    contextResponseFailure = error instanceof Error ? error.message : String(error);
    return undefined;
  });
  let verifiedContext;
  try {
    verifiedContext = await signIn(contextPage, baseUrl, contextResponse);
  } catch (error) {
    assert.fail(`Media Studio sign-in did not receive its DEV_ONLY context: ${JSON.stringify({
      error: error instanceof Error ? error.message : String(error),
      contextResponseFailure,
      viteOutput: viteOutput.slice(-8_000),
      pagePath: new URL(contextPage.url()).pathname,
      statuses: await contextPage.getByRole("status").allTextContents(),
      pageErrors: observed.pageErrors,
      apiRequests: observed.requests.map(({ method, path }) => `${method} ${path}`),
      failedRequests: observed.failures.map(({ method, url, error: failure }) => `${method} ${new URL(url).pathname}: ${failure}`),
    })}`);
  }
  await assertStudioLandmarks(contextPage);
  if (storyboardOnly) {
    emit(await runStudioStoryboardComposition(contextPage, baseUrl, verifiedContext, observed));
  } else if (j18Hosted) {
    await runStudioJ18Hosted(contextPage, verifiedContext, observed);
  } else if (j22Hosted) {
    await runStudioJ22Hosted(contextPage, verifiedContext, observed);
  } else {
  const workspaceId = verifiedContext.selectedAuthorizedWorkspaceId;
  const workspaceSelectionResponse = contextPage.waitForResponse((response) => response.request().method() === "PUT"
    && new URL(response.url()).pathname === "/api/v1/workspace-context");
  const projectListResponse = contextPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === "/api/v1/projects");
  await contextPage.getByRole("button", { name: "Confirm workspace" }).click();
  assert.equal((await workspaceSelectionResponse).status(), 204);
  const canonicalList = await projectListResponse;
  assert.equal(canonicalList.status(), 200);
  assert.equal(new URL(canonicalList.url()).searchParams.get("workspaceId"), workspaceId);
  await contextPage.getByRole("heading", { name: "Create an empty project" }).waitFor();
  assert.equal(await contextPage.getByLabel("Workspace ID").count(), 1,
    "the workspace selector has a programmatic label");
  await contextPage.getByRole("button", { name: "Confirm workspace", exact: true }).waitFor();
  assert.equal(await contextPage.getByRole("button", { name: "Confirm workspace", exact: true }).count(), 1,
    "the workspace confirmation action has an accessible name");
  await contextPage.setViewportSize({ width: 375, height: 812 });
  const narrowLayout = await contextPage.evaluate(() => ({
    viewportWidth: document.documentElement.clientWidth,
    documentWidth: document.documentElement.scrollWidth,
    bodyWidth: document.body.scrollWidth,
  }));
  assert.equal(narrowLayout.viewportWidth, 375, "the existing Studio screen is evaluated at a narrow viewport");
  assert.ok(narrowLayout.documentWidth <= narrowLayout.viewportWidth && narrowLayout.bodyWidth <= narrowLayout.viewportWidth,
    `the project screen must not overflow horizontally at 375px: ${JSON.stringify(narrowLayout)}`);
  const projectWorkspaceRegion = contextPage.getByRole("region", { name: "Project workspace" });
  await checkVisualRegionBaseline(contextPage, "project-upload-setup.png",
    projectWorkspaceRegion.locator('section[aria-labelledby="create-project-title"]'));

  const title = "Media Studio browser project";
  const projectName = contextPage.getByLabel("Project name");
  await projectName.fill(title);
  await projectName.press("Tab");
  const createProjectButton = contextPage.getByRole("button", { name: "Create project", exact: true });
  assert.equal(await createProjectButton.evaluate((button) => button === document.activeElement), true,
    "keyboard tab order exposes the named create action immediately after its project-name input");
  const focusIndicator = await createProjectButton.evaluate((button) => {
    const style = getComputedStyle(button);
    return { outlineStyle: style.outlineStyle, outlineWidth: Number.parseFloat(style.outlineWidth) };
  });
  assert.equal(focusIndicator.outlineStyle, "solid", "keyboard focus is visibly outlined");
  assert.ok(focusIndicator.outlineWidth >= 2,
    `keyboard focus outline is at least 2px: ${JSON.stringify(focusIndicator)}`);
  const createButtonBox = await createProjectButton.boundingBox();
  assert.ok(createButtonBox && createButtonBox.width > 0 && createButtonBox.height > 0,
    "the keyboard-focused project action is visible at the narrow viewport");
  const createResponse = contextPage.waitForResponse((response) => response.request().method() === "POST"
    && new URL(response.url()).pathname === "/dev/v1/projects");
  const listAfterCreateResponse = contextPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === "/api/v1/projects");
  await contextPage.keyboard.press("Enter");
  await contextPage.waitForTimeout(500);
  const createRequestObserved = observed.requests.some(({ method, path }) => method === "POST" && path === "/dev/v1/projects");
  if (!createRequestObserved) {
    const buttonState = await createProjectButton.evaluate((button) => ({
      disabled: button.disabled,
      ariaDescribedBy: button.getAttribute("aria-describedby"),
      activeElement: document.activeElement === button,
    }));
    assert.fail(`The focused create action emitted no project request: ${JSON.stringify({
      buttonState,
      projectName: await projectName.inputValue(),
      statuses: await contextPage.getByRole("status").allTextContents(),
      pageErrors: observed.pageErrors,
      apiRequests: observed.requests.map(({ method, path }) => `${method} ${path}`),
      failedRequests: observed.failures.map(({ method, url, error }) => `${method} ${new URL(url).pathname}: ${error}`),
    })}`);
  }
  const created = await createResponse;
  assert.equal(created.status(), 201);
  const createdBody = await created.json();
  const projectId = createdBody.project?.projectId;
  const revisionId = createdBody.initialRevision?.revisionId;
  assert.ok(projectId && revisionId);
  assert.equal(createdBody.scope, "DEV_ONLY");
  assert.equal(createdBody.project.workspaceId, workspaceId);
  const listAfterCreate = await listAfterCreateResponse;
  assert.equal(listAfterCreate.status(), 200);
  assert.equal((await listAfterCreate.json()).outcome, "UNKNOWN_OBSERVATION",
    "the newly created project stays hidden until its exact test policy is provisioned");
  await contextPage.getByRole("status").filter({ hasText: "The project list is unknown." }).waitFor();
  const projectIdLookup = contextPage.getByLabel("Project ID", { exact: true });
  await projectIdLookup.waitFor({ state: "visible" });
  assert.equal(await projectIdLookup.inputValue(), projectId,
    "the acknowledged create response keeps its exact project ID available when listing is unknown");
  const exactProjectRead = contextPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === `/dev/v1/projects/${encodeURIComponent(projectId)}`);
  const exactRevisionRead = contextPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === `/dev/v1/projects/${encodeURIComponent(projectId)}/revisions/${encodeURIComponent(revisionId)}`);
  await contextPage.getByRole("button", { name: "Open project by ID", exact: true }).click();
  const exactProjectResponse = await exactProjectRead;
  const exactRevisionResponse = await exactRevisionRead;
  assert.equal(exactProjectResponse.status(), 200,
    "the exact owner-scoped project read is usable when the workspace list is unavailable");
  assert.equal(exactRevisionResponse.status(), 200,
    "opening by ID confirms the exact current revision before rendering project controls");
  const exactProjectBody = await exactProjectResponse.json();
  const exactRevisionBody = await exactRevisionResponse.json();
  assert.equal(exactProjectBody.scope, "DEV_ONLY");
  assert.equal(exactProjectBody.project?.projectId, projectId);
  assert.equal(exactProjectBody.project?.workspaceId, workspaceId);
  assert.equal(exactProjectBody.currentRevision?.revisionId, revisionId);
  assert.equal(exactRevisionBody.scope, "DEV_ONLY");
  assert.equal(exactRevisionBody.revision?.projectId, projectId);
  assert.equal(exactRevisionBody.revision?.revisionId, revisionId);
  await contextPage.getByRole("status").filter({
    hasText: "Project and exact revision read back from the confirmed workspace. Project listing remains unavailable.",
  }).waitFor();
  assert.equal(await contextPage.getByRole("button", { name: `Open ${title}`, exact: true }).count(), 0,
    "exact-ID readback never fabricates project-list rows");
  emit({ event: "studio-project-created", principal: verifiedContext.principalId, workspaceId, projectId, revisionId, title });
  await awaitLine("studio-project-authorized");
  await contextPage.reload();
  const authorizedContextResponse = contextPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === "/dev/v1/context");
  const authorizedContext = await signIn(contextPage, baseUrl, authorizedContextResponse);
  assert.equal(authorizedContext.principalId, verifiedContext.principalId);
  const authorizedSelection = contextPage.waitForResponse((response) => response.request().method() === "PUT"
    && new URL(response.url()).pathname === "/api/v1/workspace-context");
  const authorizedList = contextPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === "/api/v1/projects");
  let releaseAuthorizedList;
  let markAuthorizedListHeld;
  const authorizedListGate = new Promise((resolve) => { releaseAuthorizedList = resolve; });
  let rejectAuthorizedListHeld;
  const authorizedListHeld = new Promise((resolve, reject) => {
    markAuthorizedListHeld = resolve;
    rejectAuthorizedListHeld = reject;
  });
  const holdTimeoutController = new AbortController();
  const holdTimeout = delay(30_000, undefined, { signal: holdTimeoutController.signal }).then(() => {
    throw new Error("The authorized project-list response was not held within 30 seconds.");
  });
  let heldAuthorizedList = false;
  const holdAuthorizedProjectList = async (route) => {
    const request = route.request();
    const url = new URL(request.url());
    if (!heldAuthorizedList && request.method() === "GET" && url.pathname === "/api/v1/projects"
      && url.searchParams.get("workspaceId") === workspaceId) {
      heldAuthorizedList = true;
      try {
        const backendResponse = await route.fetch();
        markAuthorizedListHeld();
        await authorizedListGate;
        await route.fulfill({ response: backendResponse });
      } catch (error) {
        rejectAuthorizedListHeld(error);
        throw error;
      }
      return;
    }
    await route.continue();
  };
  await contextPage.route("**/api/v1/projects**", holdAuthorizedProjectList);
  try {
    await contextPage.getByRole("button", { name: "Confirm workspace" }).click();
    assert.equal((await authorizedSelection).status(), 204);
    await Promise.race([authorizedListHeld, holdTimeout]);
    holdTimeoutController.abort();
    const pendingWorkspaceSelection = contextPage.getByRole("button", { name: "Confirming workspace…", exact: true });
    assert.equal(await pendingWorkspaceSelection.isDisabled(), true,
      "workspace selection cannot be submitted again while its exact project snapshot is pending");
    assert.equal(await pendingWorkspaceSelection.getAttribute("aria-busy"), "true",
      "the pending workspace handoff is exposed to assistive technology");
    await contextPage.getByRole("status").filter({ hasText: "Confirming the workspace and reading its current project list…" }).waitFor();
    await contextPage.getByLabel("Workspace ID").fill(`${workspaceId}-stale`);
    await contextPage.getByText(
      "Confirm the selected workspace through the Shared handoff before project data is shown.",
      { exact: true },
    ).waitFor();
    releaseAuthorizedList();
    const authorizedListResponse = await authorizedList;
    assert.equal(authorizedListResponse.status(), 200);
    const authorizedListBody = await authorizedListResponse.json();
    assert.equal(authorizedListBody.outcome, "OBSERVED");
    assert.ok(authorizedListBody.records.some((project) => project.projectId === projectId),
      "the delayed response contains the actual authorized project");
    await contextPage.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    assert.equal(await contextPage.getByLabel("Workspace ID").inputValue(), `${workspaceId}-stale`);
    assert.equal(await contextPage.getByText(title, { exact: true }).count(), 0,
      "a delayed old-workspace response must not reveal its project after the candidate changes");
    assert.equal(await contextPage.getByRole("button", { name: `Open ${title}`, exact: true }).count(), 0,
      "a delayed old-workspace response must not restore a project action");

    await contextPage.getByLabel("Workspace ID").fill(workspaceId);
    const restoredSelection = contextPage.waitForResponse((response) => response.request().method() === "PUT"
      && new URL(response.url()).pathname === "/api/v1/workspace-context");
    const restoredList = contextPage.waitForResponse((response) => response.request().method() === "GET"
      && new URL(response.url()).pathname === "/api/v1/projects");
    await contextPage.getByRole("button", { name: "Confirm workspace" }).click();
    assert.equal((await restoredSelection).status(), 204);
    const restoredListResponse = await restoredList;
    assert.equal(restoredListResponse.status(), 200);
    assert.equal((await restoredListResponse.json()).outcome, "OBSERVED");
    await contextPage.getByRole("button", { name: `Open ${title}`, exact: true }).waitFor({ timeout: 30_000 });
  } finally {
    holdTimeoutController.abort();
    releaseAuthorizedList();
    await contextPage.unroute("**/api/v1/projects**", holdAuthorizedProjectList);
  }
  await contextPage.getByRole("button", { name: `Open ${title}`, exact: true }).waitFor({ timeout: 30_000 });
  const projectRead = contextPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === `/dev/v1/projects/${projectId}`);
  const exactRead = contextPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname.startsWith(`/dev/v1/projects/${projectId}/revisions/`));
  await contextPage.getByRole("button", { name: `Open ${title}`, exact: true }).click();
  assert.equal((await projectRead).status(), 200);
  assert.equal((await exactRead).status(), 200);
  await contextPage.getByRole("region", { name: "Selected project workspace" })
    .getByText(`Read back exact revision: ${revisionId}`).waitFor();

  // J18 preparation is a read-only exact-revision inspection. The newly created project has no source authority,
  // so the live host must return its typed unavailable result and leave the canonical project head unchanged.
  const j18Region = contextPage.getByRole("region", { name: "J18 render preparation inspection" });
  const inspectPreparation = j18Region.getByRole("button", { name: "Inspect exact revision preparation", exact: true });
  await inspectPreparation.waitFor({ state: "visible" });
  const refreshProjectHead = contextPage.getByRole("button", { name: `Refresh project head for ${title}`, exact: true });
  await tabToVisibleButton(contextPage, refreshProjectHead, inspectPreparation, "J18 preparation action");
  const preparationResponsePromise = contextPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === `/dev/v1/projects/${encodeURIComponent(projectId)}/revisions/${encodeURIComponent(revisionId)}`
    && new URL(response.url()).searchParams.get("prepareRender") === "j18");
  await contextPage.keyboard.press("Enter");
  const preparationResponse = await preparationResponsePromise;
  assert.equal(preparationResponse.status(), 422,
    "the source-free project cannot be prepared for J18 render");
  const preparationBody = await preparationResponse.json();
  assert.equal(preparationBody.error?.code, "SOURCE_UNAVAILABLE");
  await j18Region.getByText(/Preparation is unavailable or could not be confirmed \(HTTP 422, SOURCE_UNAVAILABLE\)/u)
    .waitFor({ timeout: 30_000 });
  assert.ok(await j18Region.getByText("DEV_ONLY · NOT_ADMITTED", { exact: true }).count() >= 1,
    "the unavailable response does not change the route's non-admitted disposition");
  const projectAfterPreparation = contextPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === `/dev/v1/projects/${encodeURIComponent(projectId)}`);
  const revisionAfterPreparation = contextPage.waitForResponse((response) => response.request().method() === "GET"
    && new URL(response.url()).pathname === `/dev/v1/projects/${encodeURIComponent(projectId)}/revisions/${encodeURIComponent(revisionId)}`);
  await refreshProjectHead.click();
  const projectReadAfterPreparation = await projectAfterPreparation;
  const revisionReadAfterPreparation = await revisionAfterPreparation;
  assert.equal(projectReadAfterPreparation.status(), 200);
  assert.equal(revisionReadAfterPreparation.status(), 200);
  assert.equal((await projectReadAfterPreparation.json()).currentRevision?.revisionId, revisionId,
    "read-only preparation denial leaves the exact project head unchanged");
  assert.equal((await revisionReadAfterPreparation.json()).revision?.revisionId, revisionId,
    "the exact revision remains owner-readable after preparation refusal");
  assert.equal(observed.requests.some(({ method, path }) => method === "POST"
    && (path.includes("/renders") || path === "/api/v1/jobs")), false,
  "the J18 inspection never submits a render or canonical job");

  if (process.env.MEDIA_J01_PROJECT_ONLY === "true") {
    const storedState = await contextPage.evaluate(() => JSON.stringify({ ...sessionStorage }) + JSON.stringify({ ...localStorage }));
    assert.ok(!/eyJ[A-Za-z0-9_-]{10,}/u.test(storedState), "OIDC access token must not be stored in browser storage");
    assert.deepEqual(observed.pageErrors, [], `Media Studio browser page errors: ${JSON.stringify(observed.pageErrors)}`);
    assert.ok(observed.requests.every(({ authorization }) => authorization?.startsWith("Bearer ")),
      "every Media API call must carry the verified OIDC bearer");
    const workspaceConfirmations = observed.responses.filter(({ method, path }) =>
      method === "PUT" && path === "/api/v1/workspace-context");
    assert.equal(workspaceConfirmations.length, 3, "initial, delayed, and restored workspace selections must be acknowledged");
    assert.ok(workspaceConfirmations.every(({ status }) => status === 204), "each workspace selection must be acknowledged");
    emit({ event: "studio-project-reopened", principal: verifiedContext.principalId, workspaceId, projectId, revisionId });
    await awaitLine("studio-project-reopened-verified");
    emit({ event: "done" });
  } else {
    assert.equal(verifiedContext.capabilities.artifactRead, true,
      "exact-version inspection requires the verified OIDC host to expose current artifact-read authority");
    const bytes = deterministicWave(10 * 1024 * 1024 + 256);
    const digestBuffer = await crypto.subtle.digest("SHA-256", bytes);
    const digest = Array.from(new Uint8Array(digestBuffer), (byte) => byte.toString(16).padStart(2, "0")).join("");
    await contextPage.getByLabel("Classification").selectOption("INTERNAL");
    await contextPage.getByLabel("Retention duration (ISO-8601)").fill("PT24H");
    await contextPage.getByLabel("Choose source media").setInputFiles({ name: "studio-resumable-source.wav", mimeType: "audio/wav", buffer: bytes });
    let interceptedChunk = false;
    await contextPage.route("**/api/v1/artifacts/uploads/*/chunks/1", async (route) => {
      interceptedChunk = true;
      await route.abort("failed");
    }, { times: 1 });
    await contextPage.getByRole("button", { name: "Upload selected source" }).click();
    await contextPage.getByText(/Upload outcome is unknown\. Inspect the same upload identity/u).waitFor({ timeout: 60_000 });
    assert.equal(interceptedChunk, true, "the second chunk is interrupted after the first chunk is acknowledged");
    const uploadId = await contextPage.locator("p").filter({ hasText: "Upload ID:" }).locator("code").textContent();
    assert.ok(uploadId);
    assert.ok(observed.requests.some(({ method, path }) => method === "PUT" && path.endsWith(`/chunks/0`)));
    assert.ok(observed.requests.some(({ method, path }) => method === "PUT" && path.endsWith(`/chunks/1`)));
    assert.equal(observed.responses.find(({ method, path }) => method === "PUT" && path.endsWith(`/chunks/0`))?.status,
      200, "the first chunk must be committed before interruption");
    assert.equal(observed.responses.some(({ method, path }) => method === "PUT" && path.endsWith(`/chunks/1`)), false,
      "the interrupted second chunk must not receive a server response");
    assert.ok(observed.failures.some(({ url }) => new URL(url).pathname.endsWith(`/chunks/1`)));
    const progressText = await contextPage.locator("p").filter({ hasText: "Server-acknowledged transfer:" }).textContent();
    const acknowledgedBytes = Number(/Server-acknowledged transfer: (\d+) of/u.exec(progressText ?? "")?.[1]);
    assert.ok(acknowledgedBytes > 0 && acknowledgedBytes < bytes.length, `expected a partial acknowledged prefix, got ${progressText}`);
    const apiBearer = observed.requests.find(({ path }) => path === "/api/v1/workspace-context")?.authorization;
    assert.ok(apiBearer?.startsWith("Bearer "));
    const principalId = verifiedContext.principalId;
    const uploadMutation = observed.requests.find(({ method, path }) => method === "POST" && path === "/api/v1/artifacts/uploads");
    assert.equal(uploadMutation?.principal, principalId, "upload scope header comes only from the verified host context");
    assert.ok(observed.requests.every(({ authorization }) => authorization?.startsWith("Bearer ")),
      "every Media API call must carry the verified OIDC bearer");
    const storedState = await contextPage.evaluate(() => JSON.stringify({ ...sessionStorage }) + JSON.stringify({ ...localStorage }));
    assert.ok(!/eyJ[A-Za-z0-9_-]{10,}/u.test(storedState), "OIDC access token must not be stored in browser storage");
    await contextPage.reload();
    assert.equal(await contextPage.getByRole("button", { name: "Sign in with your organization" }).count(), 1,
      "a page reload must require a new sign-in");

    emit({ event: "studio-created", principal: principalId, workspaceId, projectId, revisionId, uploadId,
      acknowledgedBytes, expectedSizeBytes: bytes.length, artifactSha256: digest });
    await awaitLine("studio-host-restarted");

    const reauthDiagnostics = {
      stage: "waiting_for_restart_acknowledgement",
      contextRequestCount: 0,
      contextResponseStatuses: [],
      failedContextRequestCount: 0,
      failedContextRequestErrorCodes: [],
      pageErrorNames: [],
      contextWaitErrorName: null,
    };
    const isReauthContextRequest = (request) => {
      if (request.method() !== "GET") return false;
      try { return new URL(request.url()).pathname === "/dev/v1/context"; } catch { return false; }
    };
    const onReauthRequest = (request) => {
      if (!isReauthContextRequest(request)) return;
      reauthDiagnostics.contextRequestCount += 1;
    };
    const onReauthResponse = (response) => {
      if (isReauthContextRequest(response.request())) {
        reauthDiagnostics.contextResponseStatuses.push(response.status());
      }
    };
    const onReauthRequestFailed = (request) => {
      if (!isReauthContextRequest(request)) return;
      const failureText = request.failure()?.errorText ?? "";
      const errorCode = /\bnet::ERR_[A-Z0-9_]+\b/u.exec(failureText)?.[0] ?? "request-failed";
      reauthDiagnostics.failedContextRequestCount += 1;
      reauthDiagnostics.failedContextRequestErrorCodes.push(errorCode);
    };
    const onReauthPageError = (error) => {
      reauthDiagnostics.pageErrorNames.push(error?.name || "Error");
    };
    contextPage.on("request", onReauthRequest);
    contextPage.on("response", onReauthResponse);
    contextPage.on("requestfailed", onReauthRequestFailed);
    contextPage.on("pageerror", onReauthPageError);
    const reopenedContextResponse = contextPage.waitForResponse((response) => response.request().method() === "GET"
      && new URL(response.url()).pathname === "/dev/v1/context").catch((error) => {
      reauthDiagnostics.contextWaitErrorName = error?.name || "Error";
      return null;
    });
    let reopenedContext;
    try {
      reopenedContext = await signIn(contextPage, baseUrl, reopenedContextResponse,
        (stage) => { reauthDiagnostics.stage = stage; });
    } catch (error) {
      process.stderr.write(`Post-restart Media Studio sign-in diagnostics: ${JSON.stringify(reauthDiagnostics)}\n`);
      throw error;
    } finally {
      contextPage.off("request", onReauthRequest);
      contextPage.off("response", onReauthResponse);
      contextPage.off("requestfailed", onReauthRequestFailed);
      contextPage.off("pageerror", onReauthPageError);
    }
    assert.equal(reopenedContext.principalId, principalId);
    assert.equal(reopenedContext.tenantId, verifiedContext.tenantId,
      "reauthentication must resolve the same host-verified tenant before reading job observations");
    assert.equal(reopenedContext.selectedAuthorizedWorkspaceId, workspaceId);
    const reopenedSelection = contextPage.waitForResponse((response) => response.request().method() === "PUT"
      && new URL(response.url()).pathname === "/api/v1/workspace-context");
    const reopenedList = contextPage.waitForResponse((response) => response.request().method() === "GET"
      && new URL(response.url()).pathname === "/api/v1/projects");
    await contextPage.getByRole("button", { name: "Confirm workspace" }).click();
    assert.equal((await reopenedSelection).status(), 204);
    assert.equal((await reopenedList).status(), 200);
    const reopenedProjectRead = contextPage.waitForResponse((response) => response.request().method() === "GET"
      && new URL(response.url()).pathname === `/dev/v1/projects/${projectId}`);
    const reopenedRevisionRead = contextPage.waitForResponse((response) => response.request().method() === "GET"
      && new URL(response.url()).pathname === `/dev/v1/projects/${projectId}/revisions/${revisionId}`);
    await contextPage.getByRole("button", { name: `Open ${title}`, exact: true }).click();
    assert.equal((await reopenedProjectRead).status(), 200);
    assert.equal((await reopenedRevisionRead).status(), 200);
    await contextPage.getByRole("region", { name: "Selected project workspace" }).getByText(`Read back exact revision: ${revisionId}`).waitFor();

    const workspaceNavigation = contextPage.getByRole("navigation", { name: "Studio workspaces" });
    const workspaceLinks = ["Projects", "Import media", "Job status", "Recent jobs"]
      .map((label) => workspaceNavigation.getByRole("link", { name: label, exact: true }));
    await workspaceLinks[0].focus();
    for (let index = 1; index < workspaceLinks.length; index += 1) {
      await contextPage.keyboard.press("Tab");
      assert.equal(await workspaceLinks[index].evaluate((element) => element === document.activeElement), true,
        `workspace navigation reaches ${["Projects", "Import media", "Job status", "Recent jobs"][index]} in keyboard order`);
      assert.equal(await workspaceLinks[index].evaluate((element) => element.matches(":focus-visible")), true,
        "keyboard focus remains visible on workspace links");
    }
    await contextPage.keyboard.press("Enter");
    await contextPage.waitForFunction(() => window.location.hash === "#studio-recent-jobs");
    assert.equal(await contextPage.evaluate(() => document.activeElement?.id), "studio-recent-jobs",
      "keyboard activation moves to the named recent-jobs region");

    const recentJobsRegion = contextPage.getByRole("region", { name: "Recent job observations" });
    const refreshRecentJobs = recentJobsRegion.getByRole("button", { name: "Refresh recent jobs", exact: true });
    await refreshRecentJobs.waitFor({ state: "visible" });
    assert.equal(observed.requests.filter(({ path }) => path === "/api/v1/jobs").length, 0,
      "the recent-jobs panel does not read before the caller explicitly requests a snapshot");
    const isRecentJobsResponse = (response) => response.request().method() === "GET"
      && new URL(response.url()).pathname === "/api/v1/jobs"
      && new URL(response.url()).search === "?limit=50";
    const recentJobsResponsePromise = contextPage.waitForResponse(isRecentJobsResponse);
    await refreshRecentJobs.click();
    const recentJobsResponse = await recentJobsResponsePromise;
    const recentJobsRequest = observed.requests.filter(({ method, path }) => method === "GET" && path === "/api/v1/jobs");
    assert.equal(recentJobsRequest.length, 1, "the action makes one bounded job-list request");
    assert.equal(new URL(recentJobsRequest[0].url).search, "?limit=50");
    assert.ok(recentJobsRequest[0].authorization?.startsWith("Bearer "), "job listing uses the TEST OIDC bearer");
    assert.equal(recentJobsRequest[0].tenant, reopenedContext.tenantId,
      "job listing is scoped to the host-verified tenant");
    assert.equal(recentJobsRequest[0].principal, reopenedContext.principalId,
      "job listing is scoped to the host-verified principal");
    const expectedListState = recentJobsResponse.status() === 200 ? "observed"
      : recentJobsResponse.status() === 401 || recentJobsResponse.status() === 403 ? "denied"
        : "unknown";
    await recentJobsRegion.locator(`[role="status"][data-state="${expectedListState}"]`).waitFor({ timeout: 30_000 });
    assert.equal(await recentJobsRegion.locator(`[role="status"][data-state="${expectedListState}"]`).count(), 1,
      `HTTP ${recentJobsResponse.status()} is represented as ${expectedListState} in the live panel`);
    if (recentJobsResponse.status() === 200) {
      const recentJobsBody = await recentJobsResponse.json();
      assert.ok(Array.isArray(recentJobsBody.jobs), "the real list route returns a job snapshot");
      assert.equal(typeof recentJobsBody.observedAt, "string");
      assert.ok(recentJobsBody.observedAt.length > 0);
      assert.equal(typeof recentJobsBody.readVersion, "string");
      assert.ok(recentJobsBody.readVersion.length > 0);
      assert.equal(await recentJobsRegion.getByRole("status").filter({
        hasText: `Caller-scoped job snapshot observed at ${recentJobsBody.observedAt}.`,
      }).count(), 1);
      assert.equal(await recentJobsRegion.getByText(recentJobsBody.readVersion, { exact: true }).count(), 1,
        "the opaque snapshot read version is rendered without interpretation");
      assert.deepEqual(await recentJobsRegion.locator("tbody tr td:first-child code").allTextContents(),
        recentJobsBody.jobs.map(({ jobId }) => jobId), "visible job IDs match the observed snapshot");
      if (recentJobsBody.jobs.length === 0) {
        await recentJobsRegion.getByText("No jobs were observed in this snapshot.", { exact: true }).waitFor();
      }
    } else if (recentJobsResponse.status() === 401 || recentJobsResponse.status() === 403) {
      await recentJobsRegion.getByText("Current job-list access was denied. No prior rows are shown.", { exact: true }).waitFor();
    } else {
      await recentJobsRegion.getByText("The job-list observation is unavailable or invalid. No prior rows are shown.",
        { exact: true }).waitFor();
    }
    assert.equal(await recentJobsRegion.getByText(
      "Read a bounded snapshot in the signed-in caller scope. Job status alone does not prove provider or output finality.",
      { exact: true }).count(), 1, "the panel keeps observed job state separate from provider/output finality");
    const recentJobsLayout = await contextPage.evaluate(() => ({
      viewportWidth: document.documentElement.clientWidth,
      documentWidth: document.documentElement.scrollWidth,
      bodyWidth: document.body.scrollWidth,
    }));
    assert.equal(recentJobsLayout.viewportWidth, 375);
    assert.ok(recentJobsLayout.documentWidth <= recentJobsLayout.viewportWidth
      && recentJobsLayout.bodyWidth <= recentJobsLayout.viewportWidth,
    `the authenticated recent-jobs panel must not overflow at 375px: ${JSON.stringify(recentJobsLayout)}`);
    assert.ok([200, 401, 403, 503].includes(recentJobsResponse.status()),
      `job list must render only an observed, denied, or unknown response; got HTTP ${recentJobsResponse.status()}`);
    assert.equal(recentJobsResponse.status(), 200,
      "the owner OIDC fixture's media-dev-workspace composite grants media:job:read, so the live list must be observed");
    assert.equal(observed.requests.filter(({ path }) => path === "/api/v1/jobs").length, 1,
      "the read-only panel makes exactly one job-list request");
    const recentJobsStatus = recentJobsRegion.locator('[role="status"][data-state="observed"]');
    let timestampMasksPrepared = false;
    const timestampMask = contextPage.locator(RECENT_JOBS_TIMESTAMP_CAPTURE_MASK_SELECTOR);
    try {
      await checkVisualRegionBaseline(contextPage, "recent-jobs-observed.png", recentJobsRegion, [
        recentJobsRegion.locator("code"),
        recentJobsRegion.locator("tbody time"),
      ], async () => {
        const originalStatusLineBoxHeight = await recentJobsStatus.evaluate((element) => element.getBoundingClientRect().height);
        timestampMasksPrepared = true;
        const maskCount = await recentJobsStatus.evaluate(prepareRecentJobsTimestampMask);
        assert.ok(maskCount > 0, "the timestamp box and trailing period produce a screenshot mask");
        const maskedStatusLineBoxHeight = await recentJobsStatus.evaluate((element) => element.getBoundingClientRect().height);
        assert.equal(maskedStatusLineBoxHeight, originalStatusLineBoxHeight,
          "timestamp screenshot masks must preserve the recent-jobs status line box");
        return [timestampMask];
      }, true);
    } finally {
      if (timestampMasksPrepared) {
        await recentJobsStatus.evaluate(restoreRecentJobsTimestampMask);
      }
    }

    await contextPage.getByLabel("Classification").selectOption("INTERNAL");
    await contextPage.getByLabel("Retention duration (ISO-8601)").fill("PT24H");
    const recoveryRegion = contextPage.getByRole("region", { name: "Recover an interrupted upload" });
    const recoveryUploadId = recoveryRegion.getByLabel("Existing upload ID to recover");
    await recoveryUploadId.fill(uploadId);
    await recoveryRegion.getByLabel("Choose source file for recovery")
      .setInputFiles({ name: "studio-resumable-source.wav", mimeType: "audio/wav", buffer: bytes });
    const inspectExistingUpload = recoveryRegion.getByRole("button", { name: "Inspect existing upload", exact: true });
    await tabToVisibleButton(contextPage, recoveryUploadId, inspectExistingUpload, "Inspect existing upload");
    await contextPage.keyboard.press("Enter");
    await contextPage.getByText("The same caller-scoped upload, file digest, metadata, retention, unexpired session, and contiguous OPEN position were observed. No bytes have been sent yet.", { exact: true }).waitFor({ timeout: 30_000 });
    const observedPrefix = await recoveryRegion.getByLabel("Observed upload available for recovery").locator("dd").nth(2).textContent();
    assert.equal(Number(observedPrefix), acknowledgedBytes);
    const resumeObservedUpload = recoveryRegion.getByRole("button", { name: "Resume from observed upload", exact: true });
    await tabToVisibleButton(contextPage, inspectExistingUpload, resumeObservedUpload, "Resume from observed upload");
    let releaseResumedChunk;
    let markResumedChunkHeld;
    let rejectResumedChunkHeld;
    const resumedChunkGate = new Promise((resolve) => { releaseResumedChunk = resolve; });
    const resumedChunkHeld = new Promise((resolve, reject) => {
      markResumedChunkHeld = resolve;
      rejectResumedChunkHeld = reject;
    });
    const resumedChunkTimeoutController = new AbortController();
    const resumedChunkTimeout = delay(30_000, undefined, { signal: resumedChunkTimeoutController.signal }).then(async () => {
      const statuses = (await recoveryRegion.getByRole("status").allTextContents()).join(" | ");
      const uploadResponses = observed.responses.filter(({ path }) => path.includes(`/uploads/${uploadId}`));
      throw new Error(`The resumed upload chunk was not held within 30 seconds. Status: ${statuses}; `
        + `responses: ${JSON.stringify(uploadResponses)}`);
    });
    const holdResumedChunk = async (route) => {
      try {
        const backendResponse = await route.fetch();
        markResumedChunkHeld();
        await resumedChunkGate;
        await route.fulfill({ response: backendResponse });
      } catch (error) {
        rejectResumedChunkHeld(error);
        throw error;
      }
    };
    await contextPage.route("**/api/v1/artifacts/uploads/*/chunks/1", holdResumedChunk, { times: 1 });
    try {
      await contextPage.keyboard.press("Enter");
      await Promise.race([resumedChunkHeld, resumedChunkTimeout]);
      resumedChunkTimeoutController.abort();
      const resumedChunkResponse = contextPage.waitForResponse((response) => response.request().method() === "PUT"
        && new URL(response.url()).pathname.endsWith("/chunks/1"));
      const projectReadDuringUpload = contextPage.waitForResponse((response) => response.request().method() === "GET"
        && new URL(response.url()).pathname === `/dev/v1/projects/${projectId}`);
      const revisionReadDuringUpload = contextPage.waitForResponse((response) => response.request().method() === "GET"
        && new URL(response.url()).pathname === `/dev/v1/projects/${projectId}/revisions/${revisionId}`);
      await contextPage.getByRole("button", { name: `Open ${title}`, exact: true }).click();
      assert.equal((await projectReadDuringUpload).status(), 200);
      assert.equal((await revisionReadDuringUpload).status(), 200);
      await contextPage.getByRole("region", { name: "Selected project workspace" })
        .getByText(`Read back exact revision: ${revisionId}`).waitFor();
      releaseResumedChunk();
      assert.equal((await resumedChunkResponse).status(), 200);
      await contextPage.getByText(/Upload completion acknowledged for artifact/u).waitFor({ timeout: 60_000 });
    } finally {
      resumedChunkTimeoutController.abort();
      releaseResumedChunk();
      await contextPage.unroute("**/api/v1/artifacts/uploads/*/chunks/1", holdResumedChunk);
    }
    const artifactText = await contextPage.locator("main").getByText(/Artifact .* · SHA-256 [a-f0-9]{64}/u).textContent();
    const artifactMatch = /Artifact (\S+) · SHA-256 ([a-f0-9]{64})/u.exec(artifactText ?? "");
    assert.ok(artifactMatch);
    assert.equal(artifactMatch[2], digest);
    const exactVersionRegion = contextPage.getByRole("region", { name: "Exact artifact version inspection" });
    assert.equal(await exactVersionRegion.getByRole("heading", { name: "Inspect exact artifact version", level: 2 }).count(), 1,
      "the exact-version action is grouped under a named section heading");
    const inspectVersionButton = exactVersionRegion.getByRole("button", { name: "Inspect exact artifact version", exact: true });
    await inspectVersionButton.click();
    await exactVersionRegion.getByText("Exact artifact-version metadata was observed. Integrity and lifecycle dispositions remain UNKNOWN.", { exact: true }).waitFor({ timeout: 30_000 });
    assert.equal(await exactVersionRegion.getByRole("status")
      .filter({ hasText: "Exact artifact-version metadata was observed." }).count(), 1,
    "the exact-version result is announced through a status region");
    const exactVersionDetails = exactVersionRegion.locator('dl[aria-label="Exact artifact version"]');
    const observedArtifactId = await exactVersionDetails.locator("dd").nth(0).textContent();
    const artifactVersionId = await exactVersionDetails.locator("dd").nth(1).textContent();
    assert.equal(observedArtifactId, artifactMatch[1], "exact inspection remains bound to the completed artifact receipt");
    assert.ok(artifactVersionId && /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u.test(artifactVersionId));
    assert.ok(!/^(?:sha256:)?[a-f0-9]{64}$/u.test(artifactVersionId), "the immutable version is owner-issued and is not derived from the digest");
    assert.equal(await exactVersionDetails.getByText("UNKNOWN", { exact: true }).count(), 2,
      "inspection retains unknown integrity and lifecycle dispositions");
    const uploadLayout = await contextPage.evaluate(() => ({
      viewportWidth: document.documentElement.clientWidth,
      documentWidth: document.documentElement.scrollWidth,
      bodyWidth: document.body.scrollWidth,
    }));
    assert.equal(uploadLayout.viewportWidth, 375);
    assert.ok(uploadLayout.documentWidth <= uploadLayout.viewportWidth && uploadLayout.bodyWidth <= uploadLayout.viewportWidth,
      `the completed-upload and exact-version screen must not overflow at 375px: ${JSON.stringify(uploadLayout)}`);
    const uploadRegion = contextPage.getByRole("region", { name: "Artifact intake" });
    const completedUploadMasks = [
      ["upload-id", uploadRegion.locator("p:has-text('Upload ID:') code")],
      ["request-identity", uploadRegion.locator("p:has-text('Upload request identity:') code")],
      ["recovery-upload-input", uploadRegion.locator("#existing-upload-id")],
      ["completed-artifact-id", uploadRegion.getByTestId("completed-upload-artifact-id")],
      ["recovery-observed-upload-id", uploadRegion.locator('dl[aria-label="Observed upload available for recovery"] dd code')],
    ];
    await checkVisualRegionBaseline(contextPage, "completed-upload.png", uploadRegion, completedUploadMasks.map(([, locator]) => locator));
    const exactVersionRows = exactVersionRegion.locator('dl[aria-label="Exact artifact version"] > div');
    await checkVisualRegionBaseline(contextPage, "exact-artifact-version.png", exactVersionRegion, [
      exactVersionRows.nth(0).locator("dd"),
      exactVersionRows.nth(1).locator("dd"),
      exactVersionRows.nth(4).locator("dd"),
    ]);
    const unknownJobId = `studio-unknown-${crypto.randomUUID()}`;
    const jobIdInput = contextPage.getByLabel("Exact Media job ID");
    const loadJobButton = contextPage.getByRole("button", { name: "Load job status", exact: true });
    await jobIdInput.fill(unknownJobId);
    await tabToVisibleButton(contextPage, jobIdInput, loadJobButton, "Load job status");
    await contextPage.keyboard.press("Enter");
    const canonicalJobRegion = contextPage.getByRole("region", { name: "Canonical job status" });
    const refreshJobButton = canonicalJobRegion.getByRole("button", { name: "Refresh canonical status", exact: true });
    await tabToVisibleButton(contextPage, loadJobButton, refreshJobButton, "Refresh canonical status");
    const unknownJobResponse = contextPage.waitForResponse((response) => response.request().method() === "GET"
      && new URL(response.url()).pathname === `/api/v1/jobs/${unknownJobId}`);
    await contextPage.keyboard.press("Enter");
    const unknownJobRead = await unknownJobResponse;
    assert.equal(unknownJobRead.status(), 404,
      "the authenticated caller-scoped lookup returns its not-visible response for this opaque job ID");
    const canonicalStatusRegion = canonicalJobRegion.getByRole("region", { name: "Canonical status read" });
    const unknownJobStatus = canonicalStatusRegion.getByRole("status");
    await unknownJobStatus.getByText("Canonical job status is unknown. Reconcile the same job before taking another action.",
      { exact: true }).waitFor();
    assert.equal(await unknownJobStatus.getAttribute("aria-live"), "polite");
    assert.equal(await unknownJobStatus.getAttribute("aria-atomic"), "true");
    assert.equal(await unknownJobStatus.getAttribute("data-state"), "unknown");
    assert.equal(await canonicalJobRegion.getByRole("region", { name: "Canonical status read" })
      .getByText(/Terminal status observed:/u).count(), 0,
    "a missing job remains unknown and cannot appear successful");
    const jobReadRequest = observed.requests.find(({ method, path }) => method === "GET" && path === `/api/v1/jobs/${unknownJobId}`);
    assert.ok(jobReadRequest?.authorization?.startsWith("Bearer "), "job read uses the TEST OIDC bearer");
    assert.equal(jobReadRequest?.tenant, verifiedContext.tenantId, "job read is scoped to the host-verified tenant");
    assert.equal(jobReadRequest?.principal, verifiedContext.principalId, "job read is scoped to the host-verified principal");
    assert.equal(observed.requests.filter(({ method, path }) => path === `/api/v1/jobs/${unknownJobId}`).length, 1,
      "the read-only view makes one exact job lookup");
    assert.equal(observed.requests.some(({ method, path }) => method !== "GET" && path.startsWith("/api/v1/jobs")), false,
      "the Studio job-status view exposes no job mutation");
    const jobStatusLayout = await contextPage.evaluate(() => ({
      viewportWidth: document.documentElement.clientWidth,
      documentWidth: document.documentElement.scrollWidth,
      bodyWidth: document.body.scrollWidth,
    }));
    assert.equal(jobStatusLayout.viewportWidth, 375);
    assert.ok(jobStatusLayout.documentWidth <= jobStatusLayout.viewportWidth
      && jobStatusLayout.bodyWidth <= jobStatusLayout.viewportWidth,
    `the authenticated job-status view must not overflow at 375px: ${JSON.stringify(jobStatusLayout)}`);
    await checkVisualRegionBaseline(contextPage, "unknown-job-status.png", canonicalStatusRegion);
    await contextPage.getByRole("region", { name: "Selected project workspace" }).getByText(`Read back exact revision: ${revisionId}`).waitFor();
    assert.deepEqual(observed.pageErrors, [], `Media Studio browser page errors: ${JSON.stringify(observed.pageErrors)}`);
    const workspaceConfirmations = observed.responses.filter(({ method, path }) =>
      method === "PUT" && path === "/api/v1/workspace-context");
    assert.equal(workspaceConfirmations.length, 4, "each explicit workspace confirmation must receive one response");
    assert.ok(workspaceConfirmations.every(({ status }) => status === 204), "each workspace confirmation must be acknowledged");
    const acknowledgedWorkspaceRequestIds = new Set(workspaceConfirmations.map(({ id }) => id));
    const unexplainedFailures = observed.failures.filter((failure) => {
      const path = new URL(failure.url).pathname;
      const interruptedUploadChunk = failure.method === "PUT" && failure.error === "net::ERR_FAILED"
        && path === `/api/v1/artifacts/uploads/${uploadId}/chunks/1`;
      // Chromium can report a completed 204 fetch as aborted after the host page navigates; the
      // exact request ID must also have its awaited 204 response above.
      const completedWorkspaceFetch = failure.method === "PUT" && failure.error === "net::ERR_ABORTED"
        && !failure.isNavigation && path === "/api/v1/workspace-context"
        && acknowledgedWorkspaceRequestIds.has(failure.id);
      return !interruptedUploadChunk && !completedWorkspaceFetch;
    });
    assert.deepEqual(unexplainedFailures, [], `unexpected Media Studio browser network failures: ${JSON.stringify(unexplainedFailures)}`);
    assert.ok(observed.requests.some(({ method, path }) => method === "GET" && path === `/api/v1/artifacts/uploads/${uploadId}`),
      "recovery must inspect the same upload ID after page and launcher restart");
    assert.ok(observed.requests.some(({ method, path }) => method === "POST" && path === `/api/v1/artifacts/uploads/${uploadId}/complete`),
      "recovery must complete the same upload session");
    const ownerCompletionReplays = observed.responses.filter(({ method, path }) =>
      method === "POST" && path === `/dev/v1/artifacts/uploads/${uploadId}/completion`);
    assert.equal(ownerCompletionReplays.length, 1, "exact-version handoff replays the same owner completion once");
    assert.equal(ownerCompletionReplays[0]?.status, 201, "the owner completion returns its exact artifact/version tuple");
    const exactVersionMetadataReads = observed.responses.filter(({ method, path }) =>
      method === "GET" && path === `/dev/v1/artifacts/${artifactMatch[1]}/metadata`);
    assert.equal(exactVersionMetadataReads.length, 1, "the Studio reads exact-version metadata once");
    assert.equal(exactVersionMetadataReads[0]?.search, `?versionId=${encodeURIComponent(artifactVersionId)}`,
      "metadata inspection uses only the owner-issued opaque version ID");
    assert.equal(exactVersionMetadataReads[0]?.status, 200);
    assert.equal(observed.requests.some(({ method, path }) => method === "GET" && path === `/api/v1/artifacts/${artifactMatch[1]}`), false,
      "the J-02 exact-version action does not substitute the weaker artifact-ID-only route");
    const beginResponses = observed.responses.filter(({ method, path }) => method === "POST" && path === "/api/v1/artifacts/uploads");
    assert.equal(beginResponses.length, 1, "the one source file creates one upload session");
    assert.equal(beginResponses[0].status, 201, "Shared-authorized upload begin is acknowledged");
    const inspectionResponses = observed.responses.filter(({ method, path }) =>
      method === "GET" && path === `/api/v1/artifacts/uploads/${uploadId}`);
    assert.equal(inspectionResponses.length, 1, "restart recovery reads the existing upload session once");
    assert.equal(inspectionResponses[0].status, 200, "the same persisted upload is observable after restart");
    const retriedChunkRequests = observed.requests.filter(({ method, path }) =>
      method === "PUT" && path === `/api/v1/artifacts/uploads/${uploadId}/chunks/1`);
    assert.equal(retriedChunkRequests.length, 2, "the interrupted chunk is retried once against the same upload");
    const retriedChunkResponses = observed.responses.filter(({ method, path }) =>
      method === "PUT" && path === `/api/v1/artifacts/uploads/${uploadId}/chunks/1`);
    assert.equal(retriedChunkResponses.length, 1, "the retry receives one server response");
    assert.equal(retriedChunkResponses[0].status, 200, "the resumed chunk is acknowledged");
    const completionResponses = observed.responses.filter(({ method, path }) =>
      method === "POST" && path === `/api/v1/artifacts/uploads/${uploadId}/complete`);
    assert.equal(completionResponses.length, 1, "recovery finalizes the original upload exactly once");
    assert.equal(completionResponses[0].status, 201, "the resumed upload registers one immutable artifact");
    const uploadMutations = observed.requests.filter(({ method, path }) =>
      ["POST", "PUT"].includes(method) && path.startsWith(`/api/v1/artifacts/uploads/${uploadId}`));
    assert.ok(uploadMutations.every(({ principal }) => principal === principalId),
      "each upload mutation stays bound to the principal from the verified OIDC context");
    emit({ event: "studio-done", projectId, revisionId, uploadId, artifactId: artifactMatch[1], artifactVersionId,
      artifactSha256: artifactMatch[2] });
    emit({ event: "done" });
  }
  }
} finally {
  process.stdin.destroy();
  if (browser) await browser.close();
  if (viteProcess.exitCode === null) {
    viteProcess.kill("SIGTERM");
    await Promise.race([new Promise((resolvePromise) => viteProcess.once("exit", resolvePromise)), delay(5_000)]);
    if (viteProcess.exitCode === null) viteProcess.kill("SIGKILL");
  }
}
