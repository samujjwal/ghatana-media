import test from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { resolve } from "node:path";
import { artifactProxyGuard, isAllowedDevProjectProxyRequest } from "../artifact-proxy-guard.mjs";
import { appendCapturedSamples, FRAME_SAMPLES, trailingSamplesOmittedMessage } from "../src/dev-live-frameizer.mjs";

const root = resolve(import.meta.dirname, "..");
const read = (path) => readFile(resolve(root, path), "utf8");

test("live frameizer emits only complete frames and reports the exact omitted tail", () => {
  const pending = new Int16Array(FRAME_SAMPLES);
  const first = appendCapturedSamples(pending, 0, new Float32Array(500).fill(0.25));
  assert.equal(first.frames.length, 0);
  assert.equal(first.pendingFill, 500);

  const second = appendCapturedSamples(pending, first.pendingFill, new Float32Array(1433).fill(-0.5));
  assert.equal(second.frames.length, 2);
  assert.deepEqual(second.frames.map((frame) => frame.length), [FRAME_SAMPLES * 2, FRAME_SAMPLES * 2]);
  const firstSamples = new DataView(second.frames[0].buffer, second.frames[0].byteOffset, second.frames[0].byteLength);
  const secondSamples = new DataView(second.frames[1].buffer, second.frames[1].byteOffset, second.frames[1].byteLength);
  assert.equal(firstSamples.getInt16(0, true), 8192);
  assert.equal(firstSamples.getInt16(499 * 2, true), 8192);
  assert.equal(firstSamples.getInt16(500 * 2, true), -16383);
  assert.equal(firstSamples.getInt16(959 * 2, true), -16383);
  assert.equal(secondSamples.getInt16(0, true), -16383);
  assert.equal(secondSamples.getInt16(959 * 2, true), -16383);
  assert.equal(second.pendingFill, 13);
  assert.equal(trailingSamplesOmittedMessage(second.pendingFill), "13 trailing samples omitted (fixed 960-sample frame limit)");
});

test("live frameizer stops at the host frame ceiling without retaining excess samples", () => {
  const pending = new Int16Array(FRAME_SAMPLES);
  const batch = appendCapturedSamples(pending, 0, new Float32Array(FRAME_SAMPLES * 3 + 12).fill(0.25), 2);
  assert.equal(batch.frames.length, 2);
  assert.equal(batch.pendingFill, 0);
  assert.equal(batch.limitReached, true);
});

test("live session routes are allow-listed with exact methods and canonical spellings", () => {
  const allowed = [
    ["GET", "/dev/v1/live-sessions/status"],
    ["POST", "/dev/v1/live-sessions"],
    ["GET", "/dev/v1/live-sessions/ls-0123456789abcdef01234567"],
    ["POST", "/dev/v1/live-sessions/ls-0123456789abcdef01234567/frames"],
    ["POST", "/dev/v1/live-sessions/ls-0123456789abcdef01234567/eos"],
    ["POST", "/dev/v1/live-sessions/ls-0123456789abcdef01234567/abort"],
  ];
  for (const [method, path] of allowed) assert.equal(isAllowedDevProjectProxyRequest(method, path), true, `${method} ${path}`);
  const rejected = [
    ["POST", "/dev/v1/live-sessions/status"],
    ["GET", "/dev/v1/live-sessions"],
    ["PUT", "/dev/v1/live-sessions"],
    ["DELETE", "/dev/v1/live-sessions/ls-1"],
    ["GET", "/dev/v1/live-sessions/ls-1/frames"],
    ["POST", "/dev/v1/live-sessions/ls-1/restart"],
    ["POST", "/dev/v1/live-sessions/ls-1/frames?x=1"],
    ["POST", "/dev/v1/live-sessions/a/b/frames"],
    ["POST", "/dev/v1/live-sessions/bad%2fid/frames"],
    ["POST", "/dev/v1/live-sessions/../projects"],
    ["POST", "/dev/v1/live-sessions/"],
    ["POST", "/dev/v1//live-sessions"],
  ];
  for (const [method, path] of rejected) assert.equal(isAllowedDevProjectProxyRequest(method, path), false, `${method} ${path}`);
  const response = { statusCode: 200, headers: {}, setHeader(name, value) { this.headers[name] = value; }, end(body) { this.body = body; } };
  let calledNext = false;
  artifactProxyGuard({ method: "DELETE", url: "/dev/v1/live-sessions/ls-1" }, response, () => { calledNext = true; });
  assert.equal(calledNext, false);
  assert.equal(response.statusCode, 404);
  artifactProxyGuard({ method: "POST", url: "/dev/v1/live-sessions/ls-1/frames" }, response, () => { calledNext = true; });
  assert.equal(calledNext, true);
});

test("the live page is accessible, strict-CSP clean and uses configured PKCE without a token field", async () => {
  const html = await read("dev-live-session.html");
  const script = await read("src/dev-live-session.ts");
  assert.match(html, /<html lang="en">/u);
  assert.match(html, /<title>[^<]+<\/title>/u);
  assert.match(html, /<h1>Live capture session<\/h1>/u);
  for (const label of ["live-consent-id", "live-consent-version", "live-scope", "live-frequency", "live-lease"]) {
    assert.match(html, new RegExp(`<label for="${label}">`, "u"), `a visible label for ${label}`);
  }
  assert.ok((html.match(/aria-live="polite"/gu) ?? []).length >= 2, "status regions are announced");
  assert.match(html, /role="alert"/u);
  assert.match(html, /oidc-login/u);
  assert.doesNotMatch(html, /dev-token|type="password"/u);
  assert.doesNotMatch(html, /\sstyle=/u, "strict CSP forbids style attributes");
  assert.doesNotMatch(html, /<script(?![^>]*\bsrc=)/u, "no inline script");
  assert.doesNotMatch(script, /localStorage|sessionStorage|indexedDB|document\.cookie/u, "the token stays in page memory");
  assert.match(script, /configureDevOidcConnection/u);
  assert.doesNotMatch(script, /getUserMedia/u, "no microphone is opened by this page");
  assert.match(script, /credentials: "omit"/u);
  assert.match(script, /connection\?\.controller\.abort\(\)/u);
  assert.match(script, /connection = null/u);
  assert.match(script, /limits\?\.maxSessionBytes/u, "capture uses the host's bounded session size");
  assert.match(script, /current\.maxSessionFrames - current\.frames\.length/u, "unacknowledged capture cannot exceed the host frame ceiling");
  assert.match(script, /current\.captureLimitReached/u, "a full capture buffer is surfaced for explicit finalization");
  assert.match(await read("src/dev-live-capture-worklet.js"), /registerProcessor\("live-capture"/u);
});
