import test from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { resolve } from "node:path";
import { artifactProxyGuard, isAllowedDevProjectProxyRequest } from "../artifact-proxy-guard.mjs";

const root = resolve(import.meta.dirname, "..");
const read = (path) => readFile(resolve(root, path), "utf8");

test("animation routes are allow-listed with exact methods and canonical spellings", () => {
  const allowed = [
    ["GET", "/dev/v1/animations/status"],
    ["POST", "/dev/v1/animations/renders"],
    ["GET", "/dev/v1/animations/renders/0f8fad5b-d9cb-469f-a165-70867728950e"],
    ["GET", "/dev/v1/artifacts/artifact-1/content"],
  ];
  for (const [method, path] of allowed) assert.equal(isAllowedDevProjectProxyRequest(method, path), true, `${method} ${path}`);
  const rejected = [
    ["POST", "/dev/v1/animations/status"],
    ["GET", "/dev/v1/animations/renders"],
    ["PUT", "/dev/v1/animations/renders"],
    ["DELETE", "/dev/v1/animations/renders/abc"],
    ["POST", "/dev/v1/animations/renders/abc"],
    ["GET", "/dev/v1/animations/renders/a/b"],
    ["GET", "/dev/v1/animations/renders/bad%2fid"],
    ["GET", "/dev/v1/animations/renders/../projects"],
    ["POST", "/dev/v1/animations/renders?x=1"],
    ["POST", "/dev/v1/animations/renders/"],
    ["POST", "/dev/v1//animations/renders"],
    ["GET", "/dev/v1/animations"],
  ];
  for (const [method, path] of rejected) assert.equal(isAllowedDevProjectProxyRequest(method, path), false, `${method} ${path}`);
  const response = { statusCode: 200, headers: {}, setHeader(name, value) { this.headers[name] = value; }, end(body) { this.body = body; } };
  let calledNext = false;
  artifactProxyGuard({ method: "DELETE", url: "/dev/v1/animations/renders/abc" }, response, () => { calledNext = true; });
  assert.equal(calledNext, false);
  assert.equal(response.statusCode, 404);
  calledNext = false;
  artifactProxyGuard({ method: "POST", url: "/dev/v1/animations/renders" }, response, () => { calledNext = true; });
  assert.equal(calledNext, true);
});

test("the animation page is DEV_ONLY, memory-token only and same-origin", async () => {
  const [html, source, adapter, css] = await Promise.all([
    read("dev-animation.html"), read("src/dev-animation.tsx"), read("src/dev-animation-client.ts"), read("src/dev-animation.css"),
  ]);
  assert.match(html, /<html lang="en">/u);
  assert.match(html, /Local development only/u);
  assert.match(html, /No text primitive/u);
  assert.match(html, /id="oidc-login"/u);
  assert.match(html, /Sign in with configured identity provider/u);
  assert.doesNotMatch(html, /dev-token|type="password"/u);
  assert.match(html, /src="\/src\/dev-animation\.tsx"/u);
  assert.ok(!/<script(?![^>]*\bsrc=)/u.test(html), "no inline script (strict CSP)");
  assert.ok(!/style=/u.test(html), "no inline style attribute (strict CSP)");
  assert.ok(css.length > 0);
  for (const forbidden of ["localStorage", "sessionStorage", "indexedDB", "document.cookie"]) {
    assert.ok(!source.includes(forbidden) && !adapter.includes(forbidden), `${forbidden} must not persist the token`);
  }
  assert.match(source, /window\.location\.origin/u);
  assert.match(source, /configureDevOidcConnection/u);
  assert.match(source, /auth\.accessTokenFor\(session\)/u);
  assert.match(source, /auth\.clear\(\)/u);
  assert.match(source, /onExpired:/u);
  assert.match(source, /DevAnimationPanel/u);
  assert.match(adapter, /credentials: "omit"/u);
  assert.match(adapter, /redirect: "error"/u);
  assert.match(adapter, /OUTCOME_UNKNOWN/u);
  assert.match(adapter, /\/dev\/v1\/animations\/status/u);
  assert.match(adapter, /\/dev\/v1\/animations\/renders/u);
  assert.ok(!/https?:\/\//u.test(adapter), "the adapter never names another origin");
});
