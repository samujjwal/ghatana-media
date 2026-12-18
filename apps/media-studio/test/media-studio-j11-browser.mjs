import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { execFile as execFileCallback, spawn } from "node:child_process";
import { createInterface } from "node:readline";
import { setTimeout as delay } from "node:timers/promises";
import { promisify } from "node:util";
import { assertStudioKeyboardAction } from "./studio-keyboard-check.mjs";

const required = name => { const value = process.env[name]?.trim(); assert.ok(value, name + " is required"); return value; };
const issuer = required("VITE_MEDIA_OIDC_ISSUER"), clientId = required("VITE_MEDIA_OIDC_CLIENT_ID");
const port = Number(required("MEDIA_J01_STUDIO_PORT")), projectId = required("MEDIA_J11_STUDIO_PROJECT_ID");
const tenant = required("MEDIA_J01_OWNER_TENANT"), lineageId = required("MEDIA_J11_STUDIO_LINEAGE_ID");
const tracksId = required("MEDIA_J11_STUDIO_TRACKS_ID"), tracksVersion = required("MEDIA_J11_STUDIO_TRACKS_VERSION");
const trackId = required("MEDIA_J11_STUDIO_TRACK_ID"), sourceId = required("MEDIA_J11_STUDIO_SOURCE_ID");
const sourceVersion = required("MEDIA_J11_STUDIO_SOURCE_VERSION"), vite = required("MEDIA_DEV_VITE_BINARY");
let token = required("MEDIA_J11_STUDIO_TEST_ACCESS_TOKEN");
const { chromium } = await import(required("MEDIA_DEV_PLAYWRIGHT_MODULE"));
assert.ok(chromium.executablePath().includes("chromium-1243/"));
assert.match((await promisify(execFileCallback)(chromium.executablePath(), ["--version"])).stdout, /153\.0\.8010\.12/u);
const env = { ...process.env }; delete env.MEDIA_J11_STUDIO_TEST_ACCESS_TOKEN;
const server = spawn(process.execPath, [vite, "--host", "127.0.0.1", "--port", String(port), "--strictPort"],
  { cwd: new URL("../", import.meta.url), env, stdio: ["ignore", "pipe", "pipe"] });
let logs = ""; server.stdout.on("data", chunk => { logs += chunk; }); server.stderr.on("data", chunk => { logs += chunk; });
const emit = event => process.stdout.write(JSON.stringify(event) + "\n");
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
  const page = await browser.newPage(); page.setDefaultTimeout(60000);
  let challenge;
  await page.route(issuer + "/.well-known/openid-configuration", route => route.fulfill({ json: {
    issuer, authorization_endpoint: issuer + "/authorize", token_endpoint: issuer + "/token",
  } }));
  await page.route(issuer + "/authorize**", async route => {
    const url = new URL(route.request().url());
    assert.equal(url.searchParams.get("client_id"), clientId);
    assert.equal(url.searchParams.get("code_challenge_method"), "S256");
    challenge = url.searchParams.get("code_challenge"); assert.ok(challenge);
    const redirect = new URL(url.searchParams.get("redirect_uri"));
    redirect.searchParams.set("code", "studio-j11"); redirect.searchParams.set("state", url.searchParams.get("state"));
    await route.fulfill({ status: 302, headers: { location: redirect.toString() } });
  });
  await page.route(issuer + "/token", async route => {
    const form = new URLSearchParams(route.request().postData() ?? "");
    assert.equal(createHash("sha256").update(form.get("code_verifier") ?? "").digest("base64url"), challenge);
    await route.fulfill({ json: { access_token: token, token_type: "Bearer", expires_in: 600 } });
  });
  const errors = []; page.on("pageerror", error => errors.push(error.message));
  const response = (path, method = "POST", timeout = 180000) => page.waitForResponse(r =>
    new URL(r.url()).pathname === path && r.request().method() === method, { timeout });
  async function connect() {
    await page.goto(origin);
    const context = response("/dev/v1/context", "GET");
    await page.getByRole("button", { name: "Sign in with your organization" }).click();
    const read = await context; assert.equal(read.status(), 200); assert.equal((await read.json()).tenantId, tenant);
    await page.getByRole("button", { name: "Confirm workspace", exact: true }).click();
    await page.getByLabel("Project ID", { exact: true }).fill(projectId);
    const project = response("/dev/v1/projects/" + projectId, "GET");
    await page.getByRole("button", { name: "Open project by ID", exact: true }).click();
    assert.equal((await project).status(), 200);
    await page.getByRole("region", { name: "Tracked region editing" }).waitFor();
  }
  const region = page.getByRole("region", { name: "Tracked region editing" });
  async function open(restore = false) {
    await region.getByLabel("Video clip").selectOption(JSON.stringify(["main", "motion"]));
    await region.getByRole("button", { name: restore ? "Open preceding revision for restoration" : "Open region editor" }).click();
    await region.getByText(/Region edits are available/u).waitFor();
  }
  async function load() {
    await region.getByLabel("Lineage id").fill(lineageId);
    const loading = response(`/dev/v1/region-edits/lineages/${lineageId}`, "GET");
    await region.getByRole("button", { name: "Load lineage" }).click();
    assert.equal((await loading).status(), 200);
    await region.locator("[data-version-table]").waitFor();
  }
  async function restart() {
    const line = await input.next(); assert.ok(!line.done && line.value.startsWith("RESTARTED "));
    token = line.value.slice("RESTARTED ".length);
    await connect();
  }
  await connect(); await open();
  assert.ok((await region.textContent()).includes(sourceId + "@" + sourceVersion));
  await region.getByLabel("Lineage id").fill(lineageId);
  const create = response("/dev/v1/region-edits/lineages");
  await region.getByRole("button", { name: "Create lineage" }).click();
  assert.equal((await create).status(), 201);
  await region.locator("[data-version-table]").waitFor();
  await region.getByLabel("Tracks artifact id (from video tracking)").fill(tracksId);
  await region.getByLabel("Opaque tracks artifact version ID").fill(tracksVersion);
  await region.getByLabel("Track id", { exact: true }).fill(trackId);
  await region.getByLabel("Effect", { exact: true }).selectOption("PIXELATE");
  await region.getByLabel("Encoder", { exact: true }).selectOption("18");
  const edit = response(`/dev/v1/region-edits/lineages/${lineageId}/edits`);
  await assertStudioKeyboardAction(page, region.getByRole("button", { name: "Apply edit", exact: true }), "J11 apply edit");
  await region.getByRole("button", { name: "Apply edit", exact: true }).click();
  const edited = await edit; assert.equal(edited.status(), 201, await edited.text());
  const rendered = await edited.json();
  assert.equal(rendered.versions[0].artifact.artifactId, sourceId);
  assert.equal(rendered.versions[0].artifact.artifactVersionId, sourceVersion);
  const artifact = rendered.version.artifact;
  await region.locator("[data-region-result]").waitFor();
  emit({ event: "rendered", artifact }); await restart();
  await open(); await load();
  await region.getByLabel("Rendered version").selectOption("2");
  const apply = response(`/dev/v1/region-edits/lineages/${lineageId}/project-apply`);
  await region.getByRole("button", { name: "Apply to project" }).click();
  const applied = await apply; assert.equal(applied.status(), 200, await applied.text());
  const receipt = await applied.json();
  await region.getByText(`Applied project revision ${receipt.revisionId}.`).waitFor();
  // The now-current clip is the rendered source. The original lineage cannot be opened against it.
  await open();
  await region.getByLabel("Lineage id").fill(lineageId);
  const wrong = response(`/dev/v1/region-edits/lineages/${lineageId}`, "GET");
  await region.getByRole("button", { name: "Load lineage" }).click();
  assert.equal((await wrong).status(), 200);
  await region.locator("[data-failure-code=REGION_PROJECT_CONFLICT]").waitFor();
  assert.equal(await region.locator("[data-version-table]").count(), 0);
  emit({ event: "applied", receipt }); await restart();
  await open(true); await load();
  await region.getByLabel("Rendered version").selectOption("2");
  const undo = response(`/dev/v1/region-edits/lineages/${lineageId}/project-undo`);
  await region.getByRole("button", { name: "Restore project" }).click();
  const restored = await undo; assert.equal(restored.status(), 200, await restored.text());
  const restoreReceipt = await restored.json();
  await region.getByText(`Restored project revision ${restoreReceipt.revisionId}.`).waitFor();
  assert.deepEqual(errors, []);
  emit({ event: "restored", receipt: restoreReceipt });
} finally {
  if (browser) await browser.close();
  lines.close(); server.kill("SIGTERM");
  await Promise.race([new Promise(resolve => server.once("exit", resolve)), delay(5000)]);
  if (server.exitCode === null) server.kill("SIGKILL");
}
