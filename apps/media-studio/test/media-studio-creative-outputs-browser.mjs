import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { spawn } from "node:child_process";
import { setTimeout as delay } from "node:timers/promises";

const required = (name) => {
  const value = process.env[name]?.trim();
  assert.ok(value, name + " is required");
  return value;
};
const issuer = required("VITE_MEDIA_OIDC_ISSUER");
const clientId = required("VITE_MEDIA_OIDC_CLIENT_ID");
const token = required("MEDIA_STUDIO_CREATIVE_TEST_TOKEN");
const tenant = required("MEDIA_STUDIO_CREATIVE_TENANT");
const principal = required("MEDIA_STUDIO_CREATIVE_PRINCIPAL");
const workspace = required("MEDIA_STUDIO_CREATIVE_WORKSPACE");
const projectId = required("MEDIA_STUDIO_CREATIVE_PROJECT");
const port = Number(required("MEDIA_J01_STUDIO_PORT"));
const { chromium } = await import(required("MEDIA_DEV_PLAYWRIGHT_MODULE"));
const env = { ...process.env };
delete env.MEDIA_STUDIO_CREATIVE_TEST_TOKEN;
const server = spawn(process.execPath, [required("MEDIA_DEV_VITE_BINARY"), "--host", "127.0.0.1", "--port", String(port), "--strictPort"],
  { cwd: new URL("../", import.meta.url), env, stdio: ["ignore", "pipe", "pipe"] });
let logs = "";
server.stdout.on("data", chunk => { logs += chunk; });
server.stderr.on("data", chunk => { logs += chunk; });
let browser;
try {
  const origin = `http://127.0.0.1:${port}`;
  for (let attempt = 0; ; attempt++) {
    try { if ((await fetch(origin)).ok) break; } catch { /* Vite is starting. */ }
    assert.ok(attempt < 100 && server.exitCode === null, "Studio failed to start: " + logs.slice(-4000));
    await delay(250);
  }
  browser = await chromium.launch({ headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(45000);
  let challenge;
  const code = "creative-" + createHash("sha256").update(token).digest("hex").slice(0, 20);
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
    redirect.searchParams.set("code", code);
    redirect.searchParams.set("state", url.searchParams.get("state"));
    await route.fulfill({ status: 302, headers: { location: redirect.toString() } });
  });
  await page.route(issuer + "/token", async route => {
    const form = new URLSearchParams(route.request().postData() ?? "");
    assert.equal(form.get("code"), code);
    assert.equal(createHash("sha256").update(form.get("code_verifier") ?? "").digest("base64url"), challenge);
    await route.fulfill({ json: { access_token: token, token_type: "Bearer", expires_in: 300 } });
  });
  const errors = [];
  page.on("pageerror", error => errors.push(error.message));
  await page.goto(origin);
  const context = page.waitForResponse(r => new URL(r.url()).pathname === "/dev/v1/context" && r.request().method() === "GET");
  await page.getByRole("button", { name: "Sign in with your organization" }).click();
  const contextResponse = await context;
  assert.equal(contextResponse.status(), 200);
  const identity = await contextResponse.json();
  assert.equal(identity.tenantId, tenant);
  assert.equal(identity.principalId, principal);
  assert.equal(identity.selectedAuthorizedWorkspaceId, workspace);
  await page.getByRole("button", { name: "Confirm workspace", exact: true }).click();
  await page.getByLabel("Project ID", { exact: true }).fill(projectId);
  const projectRead = page.waitForResponse(r => new URL(r.url()).pathname === "/dev/v1/projects/" + projectId && r.request().method() === "GET");
  await page.getByRole("button", { name: "Open project by ID", exact: true }).click();
  assert.equal((await projectRead).status(), 200);
  await page.getByText("Creative outputs", { exact: true }).click();
  const panel = page.getByRole("heading", { name: "Creative outputs · DEV_ONLY" }).locator("..");
  await panel.getByRole("button", { name: /Load worked example/u }).click();
  await panel.locator("#sim-invariant-expected-value").fill("7");
  const rejected = page.waitForResponse(r => new URL(r.url()).pathname === "/dev/v1/creative-outputs/simulations" && r.request().method() === "POST");
  await panel.getByRole("button", { name: "Run simulation" }).click();
  assert.equal((await rejected).status(), 422);
  await panel.locator("#simulation-status").getByText(/SIMULATION_VALIDATION_REJECTED/u).waitFor();
  assert.match(await panel.getByLabel("Validator findings").textContent(), /terminal-position/u);
  assert.equal(await panel.locator("#creative-result").count(), 0);
  await panel.locator("#sim-invariant-expected-value").fill("6");
  const created = page.waitForResponse(r => new URL(r.url()).pathname === "/dev/v1/creative-outputs/simulations" && r.request().method() === "POST");
  await panel.getByRole("button", { name: "Run simulation" }).click();
  const response = await created;
  assert.equal(response.status(), 201, await response.text());
  const output = await response.json();
  assert.equal(output.lineage.kind, "SIMULATED_OUTPUT_NOT_MEASUREMENT");
  assert.equal(output.lineage.validation.disposition, "VALID");
  const result = panel.locator("#creative-result");
  async function verifyTable() {
    const table = panel.getByLabel("Simulated observation series");
    await table.waitFor();
    assert.ok((await result.textContent()).includes("Bytes verified against the registered version before this table was built."));
    assert.ok((await result.textContent()).includes(output.artifact.sha256));
    const rows = await table.locator("tbody tr").evaluateAll(trs => trs.map(tr => [...tr.children].map(td => Number(td.textContent))));
    assert.ok(rows.length >= 2);
    const last = rows.at(-1);
    for (const [i, expected] of [2, 6, 6, 3, 0].entries()) assert.ok(Math.abs(last[i] - expected) < 1e-6, JSON.stringify(last));
  }
  await verifyTable();
  await panel.getByLabel("Output ID", { exact: true }).fill(output.outputId);
  const reopened = page.waitForResponse(r => new URL(r.url()).pathname === "/dev/v1/creative-outputs/" + output.outputId && r.request().method() === "GET");
  await panel.getByRole("button", { name: "Reopen output from the host" }).click();
  const readback = await reopened;
  assert.equal(readback.status(), 200);
  assert.deepEqual((await readback.json()).artifact, output.artifact);
  await panel.locator("#reopen-status").getByText(/Reopened output/u).waitFor();
  await verifyTable();
  assert.deepEqual(errors, []);
  process.stdout.write(JSON.stringify({ outputId: output.outputId, artifact: output.artifact }) + "\n");
} finally {
  if (browser) await browser.close();
  server.kill("SIGTERM");
  await Promise.race([new Promise(resolve => server.once("exit", resolve)), delay(5000)]);
  if (server.exitCode === null) server.kill("SIGKILL");
}
