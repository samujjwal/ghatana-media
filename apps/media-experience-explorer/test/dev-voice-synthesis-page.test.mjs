import test from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { resolve } from "node:path";
import { artifactProxyGuard, isAllowedDevProjectProxyRequest } from "../artifact-proxy-guard.mjs";

const root = resolve(import.meta.dirname, "..");
const read = (path) => readFile(resolve(root, path), "utf8");

test("speech routes are allow-listed for synthesis only, with exact methods and canonical spellings", () => {
  const allowed = [
    ["GET", "/dev/v1/speech/capabilities"],
    ["POST", "/dev/v1/speech/syntheses"],
    ["POST", "/dev/v1/speech/syntheses/replay"],
    ["GET", "/dev/v1/speech/outputs/artifact-1"],
    ["GET", "/dev/v1/speech/outputs/0f8fad5b-d9cb-469f-a165-70867728950e"],
    ["GET", "/dev/v1/speech/outputs/artifact-1?versionId=av1_test"],
  ];
  for (const [method, path] of allowed) assert.equal(isAllowedDevProjectProxyRequest(method, path), true, `${method} ${path}`);
  const rejected = [
    ["POST", "/dev/v1/speech/capabilities"],
    ["GET", "/dev/v1/speech/syntheses"],
    ["PUT", "/dev/v1/speech/syntheses"],
    ["POST", "/dev/v1/speech/transcriptions"],
    ["POST", "/dev/v1/speech/outputs/artifact-1"],
    ["DELETE", "/dev/v1/speech/outputs/artifact-1"],
    ["GET", "/dev/v1/speech/outputs"],
    ["GET", "/dev/v1/speech/outputs/"],
    ["GET", "/dev/v1/speech/outputs/a/b"],
    ["GET", "/dev/v1/speech/outputs/bad%2fid"],
    ["GET", "/dev/v1/speech/outputs/../projects"],
    ["POST", "/dev/v1/speech/syntheses?x=1"],
    ["POST", "/dev/v1/speech/syntheses/"],
    ["GET", "/dev/v1/speech/syntheses/replay"],
    ["POST", "/dev/v1/speech/syntheses/replay?x=1"],
    ["GET", "/dev/v1/speech/outputs/artifact-1?versionId=av1_test&other=x"],
    ["GET", "/dev/v1/speech/outputs/artifact-1?versionId="],
    ["GET", "/dev/v1/speech/outputs/artifact-1?versionId=bad%2Fid"],
    ["POST", "/dev/v1/speech/syntheses/replay/other"],
    ["POST", "/dev/v1/speech//syntheses"],
  ];
  for (const [method, path] of rejected) assert.equal(isAllowedDevProjectProxyRequest(method, path), false, `${method} ${path}`);
  const response = { statusCode: 200, headers: {}, setHeader(name, value) { this.headers[name] = value; }, end(body) { this.body = body; } };
  let calledNext = false;
  artifactProxyGuard({ method: "POST", url: "/dev/v1/speech/transcriptions" }, response, () => { calledNext = true; });
  assert.equal(calledNext, false);
  assert.equal(response.statusCode, 404);
  calledNext = false;
  artifactProxyGuard({ method: "POST", url: "/dev/v1/speech/syntheses" }, response, () => { calledNext = true; });
  assert.equal(calledNext, true);
});

test("the voice synthesis page is DEV_ONLY, memory-token only and same-origin", async () => {
  const [html, source, adapter, rightsAdapter] = await Promise.all([
    read("dev-voice-synthesis.html"), read("src/dev-voice-synthesis.tsx"), read("src/dev-voice-synthesis-client.ts"),
    read("src/dev-project-outputs-client.ts"),
  ]);
  assert.match(html, /<html lang="en">/u);
  assert.match(html, /Local development only/u);
  assert.match(html, /No voice cloning/u);
  assert.match(html, /id="oidc-login"/u);
  assert.match(html, /Sign in with configured identity provider/u);
  assert.doesNotMatch(html, /dev-token|type="password"/u);
  assert.ok(!/<script(?![^>]*\bsrc=)/u.test(html), "no inline script (strict CSP)");
  assert.ok(!/style=/u.test(html), "no inline style attribute (strict CSP)");
  for (const forbidden of ["localStorage", "sessionStorage", "indexedDB", "document.cookie"]) {
    assert.ok(!source.includes(forbidden) && !adapter.includes(forbidden), `${forbidden} must not persist the token`);
  }
  assert.match(source, /window\.location\.origin/u);
  assert.match(source, /configureDevOidcConnection/u);
  assert.match(source, /auth\.accessTokenFor\(session\)/u);
  assert.match(source, /auth\.clear\(\)/u);
  assert.match(source, /onExpired:/u);
  assert.match(source, /VoiceProductionWorkflow/u);
  assert.match(source, /createDevProjectOutputsClient/u);
  assert.match(source, /tenantId: hostContext\.tenantId, artifactId, versionId/u,
    "the host tenant comes from authenticated context while artifact/version remain the exact user-selected source");
  assert.match(source, /sourceRightsPort=\{rightsClient\}/u);
  assert.match(html, /This DEV_ONLY rights lane is separate from stock synthesis above/u);
  assert.match(html, /This does not authorize synthesis, training, or any other operation/u);
  assert.match(source, /capabilities=\{\{ capture: "ACTIVE" \}\}/u,
    "the hosted voice flow supplies capture readiness only; it does not admit training, synthesis, or export");
  assert.match(source, /sourceRightsPort=\{rightsClient\}[\s\S]*?consent=\{\{ rightsAttested: false \}\}/u,
    "the hosted workflow receives the DEV_ONLY rights port and no caller-asserted consent grant");
  assert.match(rightsAdapter, /listRightsAttestations: \(artifactId, artifactVersionId\)/u);
  assert.match(rightsAdapter, /createRightsAttestation: \(request\)/u);
  assert.match(rightsAdapter, /confirmRightsAttestation: \(attestationId, request\)/u);
  assert.match(rightsAdapter, /revokeRightsAttestation: \(attestationId, request\)/u);
  assert.match(adapter, /credentials: "omit"/u);
  assert.match(adapter, /redirect: "error"/u);
  assert.match(adapter, /OUTCOME_UNKNOWN/u);
  assert.ok(!/https?:\/\//u.test(adapter), "the adapter never names another origin");
});

test("voice timeline mutations preserve bounded request identities across retries", async () => {
  const adapter = await read("src/dev-voice-synthesis-client.ts");
  const addToTimeline = adapter.slice(adapter.indexOf("async function addToTimeline"), adapter.indexOf("\n  return {"));
  assert.match(adapter, /const TIMELINE_CLIP_ID = \/\^\[A-Za-z0-9\]\[A-Za-z0-9\._:-\]\{0,127\}\$\/u/u);
  assert.match(adapter, /const projectCreateRequestId = `voice-project-\$\{randomId\(\)\}`;/u);
  assert.match(adapter, /const timelineCreateRequestId = `voice-timeline-\$\{randomId\(\)\}`;/u);
  assert.match(adapter, /async function timelineEditRequestId\(clipId: string\)/u);
  assert.match(adapter, /crypto\.subtle\.digest\(\s*"SHA-256"/u);
  assert.match(adapter, /media\.dev\.voice\.timeline:edit:\$\{clipId\}/u);
  assert.match(adapter, /return `voice-timeline-edit:\$\{hex\}`;/u);
  assert.match(addToTimeline, /requestId: projectCreateRequestId/u);
  assert.match(addToTimeline, /requestId: timelineCreateRequestId/u);
  assert.equal((addToTimeline.match(/requestId: timelineEditId/gu) ?? []).length, 2);
  assert.doesNotMatch(addToTimeline, /randomId\(/u, "a retry must not mint a fresh project/timeline ID");
});

test("J-04 live browser waits on the accessible byte-verification status", async () => {
  const browser = await read("test/dev-voice-synthesis-live-browser.mjs");
  assert.match(browser, /const VERIFIED_BYTES_STATUS = \/bytes verified against the registered version\/iu;/u);
  assert.match(browser, /const DOWNLOADED_BYTES_STATUS = \/bytes verified against the registered version\.\*saved \.\+\\\.wav\/iu;/u);
  assert.equal((browser.match(/getByText\(VERIFIED_BYTES_STATUS\)\.waitFor/gu) ?? []).length, 3,
    "initial, Spanish and reopened playback wait for the registered-version status");
  assert.match(browser, /const downloadStatus = result\.getByText\(DOWNLOADED_BYTES_STATUS\);\s*await downloadStatus\.waitFor/u,
    "download waits until the accessible status confirms a saved WAV");
});

test("J-04 live browser verifies denied timeline attachment has no effect", async () => {
  const browser = await read("test/dev-voice-synthesis-live-browser.mjs");
  const denial = browser.slice(browser.indexOf("async function assertTimelineAttachDenied"), browser.indexOf("\nconst appRoot"));
  assert.match(browser, /async function waitForTimelineTerminalStatus\(page\)[\s\S]*?return phase === "placed" \|\| phase === "failed";/u,
    "the helper waits for either terminal placement outcome");
  assert.match(denial, /const \{ phase, statusText \} = await waitForTimelineTerminalStatus\(page\);\s*assert\.equal\(phase, "failed", `timeline attachment should fail closed: \$\{statusText\}`\);/u,
    "the denied attach is observed as a terminal failure");
  assert.match(denial, /assert\.equal\(body\.error\?\.code, exactSourceDenied \? "SOURCE_VERSION_NOT_FOUND" : "SOURCE_USE_AUTHORITY_UNAVAILABLE"\);/u,
    "the host distinguishes ungranted exact sources and unavailable authority");
  assert.match(denial, /assert\.match\(statusText, exactSourceDenied \? \/SOURCE_VERSION_NOT_FOUND\/u : \/OUTCOME_UNKNOWN\/u\);/u,
    "the accessible status identifies the observed failure");
  assert.match(denial, /assert\.deepEqual\(timeline\.graph\.clips, \[\], "the denied source attachment commits no timeline clip"\);/u,
    "readback confirms denial left the timeline empty");
  assert.match(browser, /expectedAuthorityErrors\.length, 2, "both timeline attempts receive the expected source-authority 503"/u,
    "only the two expected authority refusals are allowed in browser console output");
  assert.doesNotMatch(browser, /data-timeline-status=['"]placed['"]/u,
    "the browser test must observe terminal status instead of waiting only for success");
});
