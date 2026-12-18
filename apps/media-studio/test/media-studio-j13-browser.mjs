import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { spawn } from "node:child_process";
import { setTimeout as delay } from "node:timers/promises";

// Run against an already-rendered J13 fixture. This browser performs readback only.
const required = name => {
  const value = process.env[name]?.trim();
  assert.ok(value, `${name} is required`);
  return value;
};
const issuer = required("VITE_MEDIA_OIDC_ISSUER");
const clientId = required("VITE_MEDIA_OIDC_CLIENT_ID");
const token = required("MEDIA_J13_STUDIO_TEST_ACCESS_TOKEN");
const tenant = required("MEDIA_J13_STUDIO_TENANT");
const principal = required("MEDIA_J13_STUDIO_PRINCIPAL");
const workspace = required("MEDIA_J13_STUDIO_WORKSPACE");
const project = required("MEDIA_J13_STUDIO_PROJECT_ID");
const revision = required("MEDIA_J13_STUDIO_REVISION_ID");
const render = required("MEDIA_J13_STUDIO_RENDER_ID");
const expectedGlb = required("MEDIA_J13_STUDIO_GLB_ID");
const expectedVersion = required("MEDIA_J13_STUDIO_GLB_VERSION");
const expectedDigest = required("MEDIA_J13_STUDIO_GLB_SHA256");
const port = Number(required("MEDIA_J01_STUDIO_PORT"));
const vite = required("MEDIA_DEV_VITE_BINARY");
const { chromium } = await import(required("MEDIA_DEV_PLAYWRIGHT_MODULE"));
assert.ok(Number.isInteger(port) && port > 0 && port <= 65535);
assert.match(chromium.executablePath(), /chromium-1243\//u);
const env = { ...process.env };
delete env.MEDIA_J13_STUDIO_TEST_ACCESS_TOKEN;
const server = spawn(process.execPath, [vite, "--host", "127.0.0.1", "--port", String(port), "--strictPort"],
  { cwd: new URL("../", import.meta.url), env, stdio: ["ignore", "pipe", "pipe"] });
let logs = "";
server.stdout.on("data", chunk => { logs += chunk; });
server.stderr.on("data", chunk => { logs += chunk; });
let browser;
try {
  const origin = `http://127.0.0.1:${port}`;
  for (let attempt = 0; ; attempt++) {
    try { if ((await fetch(origin)).ok) break; } catch { /* Vite is starting. */ }
    assert.ok(attempt < 100 && server.exitCode === null, `Studio failed to start: ${logs.slice(-2000)}`);
    await delay(250);
  }
  browser = await chromium.launch({ headless: true,
    args: ["--use-gl=angle", "--use-angle=swiftshader", "--enable-unsafe-swiftshader"] });
  const page = await browser.newPage({ viewport: { width: 1280, height: 900 }, locale: "en-US", timezoneId: "UTC" });
  page.setDefaultTimeout(60000);
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  let challenge;
  await page.route(issuer + "/.well-known/openid-configuration", route => route.fulfill({ json: {
    issuer, authorization_endpoint: issuer + "/authorize", token_endpoint: issuer + "/token",
  } }));
  await page.route(issuer + "/authorize**", async route => {
    const url = new URL(route.request().url());
    assert.equal(url.searchParams.get("client_id"), clientId);
    assert.equal(url.searchParams.get("code_challenge_method"), "S256");
    challenge = url.searchParams.get("code_challenge");
    assert.ok(challenge);
    const redirect = new URL(url.searchParams.get("redirect_uri"));
    redirect.searchParams.set("code", "studio-j13");
    redirect.searchParams.set("state", url.searchParams.get("state"));
    await route.fulfill({ status: 302, headers: { location: redirect.toString() } });
  });
  await page.route(issuer + "/token", async route => {
    const form = new URLSearchParams(route.request().postData() ?? "");
    assert.equal(form.get("code"), "studio-j13");
    assert.equal(createHash("sha256").update(form.get("code_verifier") ?? "").digest("base64url"), challenge);
    await route.fulfill({ json: { access_token: token, token_type: "Bearer", expires_in: 600 } });
  });
  const get = path => page.waitForResponse(response => new URL(response.url()).pathname === path
    && response.request().method() === "GET");
  await page.goto(origin);
  const contextRead = get("/dev/v1/context");
  await page.getByRole("button", { name: "Sign in with your organization" }).click();
  const contextResponse = await contextRead;
  assert.equal(contextResponse.status(), 200);
  const identity = await contextResponse.json();
  assert.equal(identity.tenantId, tenant);
  assert.equal(identity.principalId, principal);
  await page.getByLabel("Workspace ID", { exact: true }).fill(workspace);
  await page.getByRole("button", { name: "Confirm workspace", exact: true }).click();
  await page.getByLabel("Project ID", { exact: true }).fill(project);
  const projectRead = get(`/dev/v1/projects/${project}`);
  await page.getByRole("button", { name: "Open project by ID", exact: true }).click();
  const projectResponse = await projectRead;
  assert.equal(projectResponse.status(), 200);
  const projectBody = await projectResponse.json();
  assert.equal(projectBody.project.workspaceId, workspace);
  assert.equal(projectBody.currentRevision.revisionId, revision);
  await page.getByText("Creative outputs", { exact: true }).click();
  const panel = page.getByRole("region", { name: "Exact-version 3D rig preview" });
  await panel.getByLabel("Rig render ID").fill(render);
  const rigRead = get(`/dev/v1/rigs/renders/${render}`);
  const glbRead = get(`/dev/v1/artifacts/${expectedGlb}/content`);
  await panel.getByRole("button", { name: "Verify and preview rig" }).click();
  const rigResponse = await rigRead;
  assert.equal(rigResponse.status(), 200);
  const rig = await rigResponse.json();
  assert.equal(rig.manifest.projectBinding.projectId, project);
  assert.equal(rig.manifest.projectBinding.revisionId, revision);
  assert.equal(rig.glb.artifactId, expectedGlb);
  assert.equal(rig.glb.artifactVersionId, expectedVersion);
  assert.equal(rig.glb.sha256, expectedDigest);
  const glbResponse = await glbRead;
  assert.equal(glbResponse.status(), 200);
  assert.equal(new URL(glbResponse.url()).searchParams.get("versionId"), expectedVersion);
  assert.equal(createHash("sha256").update(await glbResponse.body()).digest("hex"), expectedDigest);
  const canvas = panel.locator('canvas[data-rig-glb-preview="ready"]');
  await canvas.waitFor();
  assert.ok(await canvas.evaluate(element => {
    const gl = element.getContext("webgl");
    return !!gl && !gl.isContextLost() && gl.getError() === gl.NO_ERROR;
  }));
  const before = await canvas.screenshot();
  const orbit = panel.getByLabel("GLB orbit angle");
  await orbit.focus();
  await orbit.press("End");
  let changed = false;
  for (let attempt = 0; attempt < 20 && !changed; attempt++) {
    changed = !(await canvas.screenshot()).equals(before);
    if (!changed) await delay(100);
  }
  assert.ok(changed, "WebGL orbit must change the rendered skeleton");
  const time = panel.getByLabel("GLB animation time");
  await time.waitFor();
  await time.focus();
  await time.press("End");
  assert.ok(Number(await time.inputValue()) > 0);
  // A host response for another revision must never leave a preview visible.
  const rigRoute = `**/dev/v1/rigs/renders/${render}`;
  await page.route(rigRoute, async route => {
    const response = await route.fetch();
    const body = await response.json();
    body.manifest.projectBinding.revisionId = "different-revision";
    await route.fulfill({ response, json: body });
  });
  await panel.getByRole("button", { name: "Verify and preview rig" }).click();
  await panel.getByText(/could not be verified for this project revision/u).waitFor();
  assert.equal(await panel.locator("canvas[data-rig-glb-preview]").count(), 0);
  assert.deepEqual(errors, []);
  const storage = await page.evaluate(() => JSON.stringify({ local: { ...localStorage }, session: { ...sessionStorage }, cookies: document.cookie }));
  assert.ok(!storage.includes(token), "Bearer must not be persisted");
  console.log(JSON.stringify({ outcome: "VERIFIED_STUDIO_J13_WEBGL", projectId: project, revisionId: revision,
    renderId: render, glbId: expectedGlb, glbVersion: expectedVersion, glbSha256: expectedDigest }));
} finally {
  if (browser) await browser.close();
  server.kill("SIGTERM");
  if (server.exitCode === null) await Promise.race([new Promise(resolve => server.once("exit", resolve)), delay(5000)]);
  if (server.exitCode === null) server.kill("SIGKILL");
}
