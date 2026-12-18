import assert from "node:assert/strict";
import { execFile, spawn } from "node:child_process";
import { createInterface } from "node:readline";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import { installTestOidc, testOidcEnvironment } from "../../media-experience-explorer/test/oidc-browser-fixture.mjs";
import { assertStudioKeyboardAction } from "./studio-keyboard-check.mjs";

const env = (name) => {
  const value = process.env[name]?.trim();
  assert.ok(value, `${name} is required`);
  return value;
};
const port = Number(env("MEDIA_J21_STUDIO_PORT"));
const base = `http://127.0.0.1:${port}`;
const projectId = process.env.MEDIA_J21_ARTIFACT_ID ? null : env("MEDIA_J21_PROJECT");
const reviewerId = env("MEDIA_J21_REVIEWER");
const ownerToken = env("MEDIA_J21_OWNER_TOKEN");
const reviewerToken = env("MEDIA_J21_REVIEWER_TOKEN");
const { chromium } = await import(env("MEDIA_DEV_PLAYWRIGHT_MODULE"));
const viteEnv = { ...process.env, ...testOidcEnvironment(port) };
delete viteEnv.MEDIA_J21_OWNER_TOKEN;
delete viteEnv.MEDIA_J21_REVIEWER_TOKEN;
const vite = spawn(process.execPath, [env("MEDIA_DEV_VITE_BINARY"), "--host", "127.0.0.1", "--port", String(port), "--strictPort"], {
  cwd: fileURLToPath(new URL("../", import.meta.url)),
  env: viteEnv,
  stdio: ["ignore", "pipe", "pipe"],
});
let viteLog = "";
vite.stdout.on("data", (chunk) => { viteLog = (viteLog + chunk).slice(-8000); });
vite.stderr.on("data", (chunk) => { viteLog = (viteLog + chunk).slice(-8000); });
const input = createInterface({ input: process.stdin });
const messages = [];
let wake;
input.on("line", (line) => { messages.push(line); wake?.(); });
async function expectLine(expected) {
  while (!messages.length) await new Promise((resolve) => { wake = resolve; });
  wake = undefined;
  assert.equal(messages.shift(), expected);
}
const emit = (event, fields = {}) => process.stdout.write(JSON.stringify({ event, ...fields }) + "\n");
const response = (page, method, path) => page.waitForResponse((r) =>
  r.request().method() === method && new URL(r.url()).pathname === path, { timeout: 30_000 });

let browser;
try {
  let ready = false;
  for (let i = 0; i < 100; i++) {
    try { if ((await fetch(base)).ok) { ready = true; break; } } catch {}
    if (vite.exitCode !== null) break;
    await delay(250);
  }
  assert.ok(ready, `Studio did not start: ${viteLog}`);
  const override = process.env.MEDIA_J21_CHROME?.trim();
  const executablePath = override || chromium.executablePath();
  if (!override) {
    assert.ok(executablePath.includes("chromium-1243/"), "Use the pinned Playwright Chromium revision.");
    assert.match((await promisify(execFile)(executablePath, ["--version"])).stdout, /153\.0\.8010\.12/u);
  }
  browser = await chromium.launch({ headless: true, executablePath });
  async function login(token) {
    const page = await browser.newPage({ viewport: { width: 1280, height: 900 } });
    page.setDefaultTimeout(30_000);
    await installTestOidc(page, port, token);
    const context = response(page, "GET", "/dev/v1/context");
    await page.goto(base);
    await page.getByRole("button", { name: "Sign in with your organization" }).click();
    const verified = await context;
    assert.equal(verified.status(), 200);
    const identity = await verified.json();
    const selected = response(page, "PUT", "/api/v1/workspace-context");
    await page.getByRole("button", { name: "Confirm workspace" }).click();
    assert.equal((await selected).status(), 204);
    return { page, identity };
  }
  const owner = await login(ownerToken);
  const reviewer = await login(reviewerToken);
  assert.equal(reviewer.identity.principalId, reviewerId);
  assert.notEqual(owner.identity.principalId, reviewer.identity.principalId);
  if (process.env.MEDIA_J21_ARTIFACT_ID) {
    const workspace = owner.page.getByRole("region", { name: "Existing artifact delivery" });
    const known = reviewer.page.getByRole("region", { name: "Known review workspace" });
    const openArtifact = async (artifactId, versionId) => {
      await workspace.getByLabel("Artifact ID", { exact: true }).fill(artifactId);
      await workspace.getByLabel("Artifact version ID", { exact: true }).fill(versionId);
      const inspected = response(owner.page, "GET", `/dev/v1/artifacts/${artifactId}/metadata`);
      await workspace.getByRole("button", { name: "Inspect existing version" }).click();
      assert.equal((await inspected).status(), 200);
      await workspace.getByText(`Observed version ${artifactId} / ${versionId}`, { exact: false }).waitFor();
      const opened = response(owner.page, "POST", "/dev/v1/reviews");
      await workspace.getByRole("button", { name: "Open review case", exact: true }).click();
      const result = await opened;
      assert.equal(result.status(), 201);
      const body = await result.json();
      assert.equal(body.subject.reference, `artifact_version:${artifactId}@${versionId}`);
      assert.equal(body.subject.kind, "ARTIFACT_VERSION");
      return body.reviewCaseId;
    };
    const assign = async (caseId) => {
      await workspace.getByLabel("Reviewer principal ID").fill(reviewerId);
      await workspace.getByRole("group", { name: "Reviewer scopes" }).getByLabel("APPROVAL").check();
      const assigned = response(owner.page, "POST", `/dev/v1/reviews/${caseId}/assignments`);
      await assertStudioKeyboardAction(owner.page, workspace.getByRole("button", { name: "Assign reviewer", exact: true }), "J21 assign artifact reviewer");
      await workspace.getByRole("button", { name: "Assign reviewer", exact: true }).click();
      assert.equal((await assigned).status(), 201);
      await workspace.getByRole("button", { name: `Revoke ${reviewerId} assignment` }).waitFor();
    };
    const readCase = async (caseId) => {
      await known.getByLabel("Known review case ID").fill(caseId);
      const read = response(reviewer.page, "GET", `/dev/v1/reviews/${caseId}`);
      await known.getByRole("button", { name: "Reopen known review case" }).click();
      assert.equal((await read).status(), 200);
      await known.locator(`[data-review-case="${caseId}"]`).waitFor();
    };
    const caseId = await openArtifact(env("MEDIA_J21_ARTIFACT_ID"), env("MEDIA_J21_ARTIFACT_VERSION"));
    await assign(caseId);
    await readCase(caseId);
    const contentRead = response(reviewer.page, "GET", `/dev/v1/reviews/${caseId}/content`);
    await known.getByRole("button", { name: "Load verified review subject" }).click();
    assert.equal((await contentRead).status(), 200);
    const subjectImage = known.getByRole("img", { name: "Review subject" });
    await subjectImage.waitFor();
    await subjectImage.evaluate(image => image.decode());
    assert.equal(await subjectImage.evaluate(image => image.naturalWidth), 16);
    assert.equal(await known.getByRole("button", { name: "Record DEV_ONLY decision" }).isDisabled(), true);
    emit("reviewer-opened", { caseId });
    await expectLine("HEAD-ADVANCED");
    const staleRead = response(reviewer.page, "GET", `/dev/v1/reviews/${caseId}`);
    await known.getByRole("button", { name: "Re-read review case" }).click();
    assert.equal((await staleRead).status(), 200);
    await known.locator('[data-currentness="STALE"]').waitFor();
    assert.equal(await known.getByRole("button", { name: "Record DEV_ONLY decision" }).isDisabled(), true);
    emit("review-stale", { caseId });
    await expectLine("TEST-STALE-DENIED");
    const revoked = owner.page.waitForResponse((r) => r.request().method() === "POST"
      && new URL(r.url()).pathname.startsWith(`/dev/v1/reviews/${caseId}/assignments/`)
      && new URL(r.url()).pathname.endsWith("/revoke"));
    await workspace.getByRole("button", { name: `Revoke ${reviewerId} assignment` }).click();
    assert.equal((await revoked).status(), 200);
    const denied = response(reviewer.page, "GET", `/dev/v1/reviews/${caseId}`);
    await known.getByRole("button", { name: "Re-read review case" }).click();
    assert.equal((await denied).status(), 403);
    await subjectImage.waitFor({ state: "detached" });
    emit("review-revoked", { caseId });
    await expectLine("TEST-REVOKED-DENIED");
    const currentCaseId = await openArtifact(env("MEDIA_J21_ARTIFACT_ID_2"), env("MEDIA_J21_ARTIFACT_VERSION_2"));
    assert.notEqual(currentCaseId, caseId);
    await assign(currentCaseId);
    await readCase(currentCaseId);
    await known.locator('[data-currentness="CURRENT"]').waitFor();
    await known.getByLabel("Scope", { exact: true }).selectOption("APPROVAL");
    await known.getByLabel("Reason", { exact: true }).fill("TEST: exact artifact version review only");
    await known.getByLabel(/I confirm this records a DEV_ONLY/u).check();
    const decision = response(reviewer.page, "POST", `/dev/v1/reviews/${currentCaseId}/decisions`);
    await known.getByRole("button", { name: "Record DEV_ONLY decision" }).click();
    assert.equal((await decision).status(), 201);
    await known.getByText(/Recorded DEV_ONLY decision/u).waitFor();
    emit("done", { caseId, currentCaseId });
  } else {
  await owner.page.getByLabel("Project ID", { exact: true }).fill(projectId);
  await owner.page.getByRole("button", { name: "Open project by ID" }).click();
  const outputs = owner.page.locator('[data-outputs="DEV_ONLY"]');
  await outputs.getByRole("button", { name: "Open review case" }).waitFor();
  const opened = response(owner.page, "POST", "/dev/v1/reviews");
  await outputs.getByRole("button", { name: "Open review case" }).click();
  const openResponse = await opened;
  assert.equal(openResponse.status(), 201);
  const caseBody = await openResponse.json();
  const caseId = caseBody.reviewCaseId;
  assert.ok(caseId);
  assert.equal(caseBody.subject.kind, "PROJECT_REVISION");
  await outputs.getByLabel("Reviewer principal ID").fill(reviewerId);
  await outputs.getByRole("group", { name: "Reviewer scopes" }).getByLabel("APPROVAL").check();
  const assigned = response(owner.page, "POST", `/dev/v1/reviews/${caseId}/assignments`);
  await outputs.getByRole("button", { name: "Assign reviewer", exact: true }).click();
  assert.equal((await assigned).status(), 201);
  await outputs.getByRole("button", { name: `Revoke ${reviewerId} assignment` }).waitFor();
  assert.equal(await outputs.getByRole("button", { name: "Record DEV_ONLY decision" }).isDisabled(), true);

  const known = reviewer.page.getByRole("region", { name: "Known review workspace" });
  await known.getByLabel("Known review case ID").fill(caseId);
  const read = response(reviewer.page, "GET", `/dev/v1/reviews/${caseId}`);
  await known.getByRole("button", { name: "Reopen known review case" }).click();
  assert.equal((await read).status(), 200);
  await known.locator(`[data-review-case="${caseId}"]`).waitFor();
  assert.equal(await known.getByRole("button", { name: "Assign reviewer" }).count(), 0);
  assert.equal(await known.getByRole("button", { name: "Record DEV_ONLY decision" }).isEnabled(), false);
  emit("reviewer-opened", { caseId });
  await expectLine("HEAD-ADVANCED");

  const staleRead = response(reviewer.page, "GET", `/dev/v1/reviews/${caseId}`);
  await known.getByRole("button", { name: "Re-read review case" }).click();
  assert.equal((await staleRead).status(), 200);
  await known.locator('[data-currentness="STALE"]').waitFor();
  assert.equal(await known.getByRole("button", { name: "Record DEV_ONLY decision" }).isDisabled(), true);
  emit("review-stale", { caseId });
  await expectLine("TEST-STALE-DENIED");

  // The assignment ID is generated by the host and appears in the revoke request.
  const revokeResponse = owner.page.waitForResponse((r) => r.request().method() === "POST"
    && new URL(r.url()).pathname.startsWith(`/dev/v1/reviews/${caseId}/assignments/`)
    && new URL(r.url()).pathname.endsWith("/revoke"), { timeout: 30_000 });
  await outputs.getByRole("button", { name: `Revoke ${reviewerId} assignment` }).click();
  assert.equal((await revokeResponse).status(), 200);
  await outputs.locator('[data-assignment-status="REVOKED"]').waitFor();
  const denied = response(reviewer.page, "GET", `/dev/v1/reviews/${caseId}`);
  await known.getByRole("button", { name: "Re-read review case" }).click();
  assert.equal((await denied).status(), 403);
  await known.getByRole("alert").waitFor();
  emit("review-revoked", { caseId });
  await expectLine("TEST-REVOKED-DENIED");

  // The new head receives its own case and assignment. This is a synthetic TEST decision.
  const refreshed = response(owner.page, "GET", `/dev/v1/projects/${projectId}`);
  await owner.page.getByRole("button", { name: /Refresh project head for/u }).click();
  const refreshedResponse = await refreshed;
  assert.equal(refreshedResponse.status(), 200);
  const currentRevision = (await refreshedResponse.json()).currentRevision.revisionId;
  await owner.page.getByText(`Read back exact revision: ${currentRevision}`).waitFor();
  const reopened = response(owner.page, "POST", "/dev/v1/reviews");
  await outputs.getByRole("button", { name: "Open review case" }).click();
  const currentCaseResponse = await reopened;
  assert.equal(currentCaseResponse.status(), 201);
  const currentCase = await currentCaseResponse.json();
  const currentCaseId = currentCase.reviewCaseId;
  assert.notEqual(currentCaseId, caseId);
  assert.equal(currentCase.subject.reference, `project_revision:${projectId}@${currentRevision}`);
  await outputs.getByLabel("Reviewer principal ID").fill(reviewerId);
  await outputs.getByRole("group", { name: "Reviewer scopes" }).getByLabel("APPROVAL").check();
  const assignedCurrent = response(owner.page, "POST", `/dev/v1/reviews/${currentCaseId}/assignments`);
  await outputs.getByRole("button", { name: "Assign reviewer", exact: true }).click();
  assert.equal((await assignedCurrent).status(), 201);
  await outputs.getByRole("button", { name: `Revoke ${reviewerId} assignment` }).waitFor();
  await known.getByLabel("Known review case ID").fill(currentCaseId);
  const currentRead = response(reviewer.page, "GET", `/dev/v1/reviews/${currentCaseId}`);
  await known.getByRole("button", { name: "Reopen known review case" }).click();
  assert.equal((await currentRead).status(), 200);
  await known.locator(`[data-review-case="${currentCaseId}"]`).waitFor();
  await known.locator('[data-currentness="CURRENT"]').waitFor();
  await known.getByLabel("Decision", { exact: true }).selectOption("ACCEPT");
  await known.getByLabel("Scope", { exact: true }).selectOption("APPROVAL");
  await known.getByLabel("Reason", { exact: true }).fill("TEST: synthetic assigned reviewer workflow only");
  await known.getByLabel(/I confirm this records a DEV_ONLY/u).check();
  const decision = response(reviewer.page, "POST", `/dev/v1/reviews/${currentCaseId}/decisions`);
  await known.getByRole("button", { name: "Record DEV_ONLY decision" }).click();
  assert.equal((await decision).status(), 201);
  await known.getByText(/Recorded DEV_ONLY decision/u).waitFor();
  await known.locator('[data-recorded-as]').waitFor();
  emit("done", { caseId, currentCaseId, currentRevision });
  }
} finally {
  input.close();
  await browser?.close();
  vite.kill("SIGTERM");
}
