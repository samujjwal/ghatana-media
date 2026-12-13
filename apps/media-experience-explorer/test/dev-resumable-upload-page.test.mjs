import test from "node:test";
import assert from "node:assert/strict";
import vm from "node:vm";
import { readFile } from "node:fs/promises";
import { resolve } from "node:path";
import ts from "typescript";
import { artifactProxyGuard, isAllowedArtifactProxyRequest, isAllowedDevProjectProxyRequest } from "../artifact-proxy-guard.mjs";

const root = resolve(import.meta.dirname, "..");
const read = (path) => readFile(resolve(root, path), "utf8");
const UPLOAD = "0f8fad5b-d9cb-469f-a165-70867728950e";

test("the resumable upload page reaches only the canonical upload routes and the exact intake routes", () => {
  for (const [method, path] of [
    ["POST", "/api/v1/artifacts/uploads"], ["GET", `/api/v1/artifacts/uploads/${UPLOAD}`],
    ["PUT", `/api/v1/artifacts/uploads/${UPLOAD}/chunks/12`], ["POST", `/api/v1/artifacts/uploads/${UPLOAD}/complete`],
  ]) assert.equal(isAllowedArtifactProxyRequest(method, path), true, `${method} ${path}`);
  for (const [method, path] of [["POST", `/dev/v1/artifacts/uploads/${UPLOAD}/completion`],
    ["GET", `/dev/v1/artifacts/${UPLOAD}/metadata?versionId=av1_example`], ["POST", "/dev/v1/intakes"], ["GET", "/dev/v1/intakes/my-media"], ["GET", "/dev/v1/artifact-upload-policy"]]) {
    assert.equal(isAllowedDevProjectProxyRequest(method, path), true, `${method} ${path}`);
  }
  for (const [method, path] of [
    ["DELETE", "/dev/v1/intakes/my-media"], ["PUT", "/dev/v1/intakes/my-media"], ["GET", "/dev/v1/intakes"], ["POST", "/dev/v1/intakes/my-media"],
    ["GET", "/dev/v1/intakes/a/b"], ["GET", "/dev/v1/intakes/bad%2fid"], ["GET", "/dev/v1/intakes/../projects"], ["POST", "/dev/v1/intakes?x=1"],
    ["GET", `/dev/v1/artifacts/uploads/${UPLOAD}/completion`],
    ["GET", `/dev/v1/artifacts/${UPLOAD}/metadata`],
    ["GET", `/dev/v1/artifacts/${UPLOAD}/metadata?versionId=av1_example&versionId=av1_other`],
    ["POST", `/dev/v1/artifacts/${UPLOAD}/metadata?versionId=av1_example`],
    ["POST", `/dev/v1/artifacts/uploads/${UPLOAD}/completion?versionId=other`],
    ["DELETE", `/api/v1/artifacts/uploads/${UPLOAD}`], ["PUT", `/api/v1/artifacts/uploads/${UPLOAD}/chunks/-1`],
  ]) {
    const allowed = isAllowedDevProjectProxyRequest(method, path) || isAllowedArtifactProxyRequest(method, path);
    assert.equal(allowed, false, `${method} ${path}`);
  }
  const response = { statusCode: 200, headers: {}, setHeader(name, value) { this.headers[name] = value; }, end(body) { this.body = body; } };
  let calledNext = false;
  artifactProxyGuard({ method: "DELETE", url: "/dev/v1/intakes/my-media" }, response, () => { calledNext = true; });
  assert.equal(calledNext, false);
  assert.equal(response.statusCode, 404);
});

test("the page is DEV_ONLY, accessible, PKCE-authenticated, same-origin and sends a digest with every chunk", async () => {
  const [html, source, css] = await Promise.all([
    read("dev-resumable-upload.html"), read("src/dev-resumable-upload.ts"), read("src/dev-resumable-upload.css"),
  ]);
  assert.match(html, /<html lang="en">/u);
  assert.match(html, /Local development only/u);
  assert.match(html, /id="oidc-login" type="button" hidden/u);
  assert.match(html, /id="oidc-help" hidden/u);
  assert.doesNotMatch(html, /id="dev-token"|id="connect-form"|type="password"/u,
    "the page must not ask the user to paste a bearer token");
  assert.match(html, /<progress id="progress"/u);
  assert.match(html, /<label for="progress">/u);
  assert.match(html, /id="progress-text" role="status" aria-live="polite"/u);
  assert.match(html, /id="upload-error" role="alert"/u);
  assert.match(html, /<caption>/u);
  assert.match(html, /scope="col"/u);
  assert.match(html, /class="skip-link"/u);
  assert.match(html, /src="\/src\/dev-resumable-upload\.ts"/u);
  assert.ok(!/<script(?![^>]*\bsrc=)/u.test(html), "no inline script (strict CSP)");
  assert.ok(!/style=/u.test(html), "no inline style attribute (strict CSP)");
  assert.match(css, /:focus-visible/u);
  for (const forbidden of ["indexedDB", "document.cookie"]) {
    assert.ok(!source.includes(forbidden), `${forbidden} must not persist upload or identity state`);
  }
  assert.match(source, /const CHECKPOINT_STORAGE_KEY = "media\.dev\.resumable-upload\.checkpoint\.v1"/u);
  assert.match(source, /interface UploadCheckpoint \{\s*version: 1; identityBinding: string; lineageBinding: string;\s*requestId: string; fileFingerprint: string; uploadId\?: string;/u,
    "the tab checkpoint contains only bounded IDs and hashed identity, lineage and file bindings");
  assert.match(source, /CHECKPOINT_MAX_CHARS = 2048/u);
  assert.match(source, /function parseUploadCheckpoint[\s\S]*?keys\.some\(\(key\) => !\[/u,
    "restored checkpoint fields are strictly allowlisted");
  assert.match(source, /sessionStorage\.setItem\(CHECKPOINT_STORAGE_KEY, serialized\)/u);
  assert.match(source, /function fingerprintFile[\s\S]*?sha256: fileDigest[\s\S]*?sizeBytes: selectedFile\.size/u,
    "the checkpoint fingerprint binds reselected file bytes and size without storing bytes");
  assert.match(source, /checkpoint\.identityBinding !== fingerprintIdentity\(resolvedContext\)/u,
    "resume is restricted to the same host-resolved tenant and principal without storing those IDs");
  assert.match(source, /function fingerprintLineage[\s\S]*?sha256/u,
    "the lineage value is re-entered after reload and only its digest is checkpointed");
  assert.match(source, /checkpoint\.fileFingerprint !== fileFingerprint[\s\S]*?no upload request was sent/u,
    "a changed file is rejected before any upload mutation");
  assert.match(source, /else \{\s*session = await readSession\(uploadId\);\s*sessionWasRead = true;/u,
    "an identified session is re-read before any chunk or completion mutation");
  assert.match(source, /clearUploadCheckpoint\(\);\s*await refreshVersions\(\)/u,
    "the tab checkpoint is cleared after exact intake confirmation");
  assert.doesNotMatch(source, /sessionStorage\.(?:setItem|getItem|removeItem)\([^\n]*(?:token|basis|rights)/u,
    "bearer tokens and rights text never enter the upload checkpoint");
  assert.match(source, /readOidcConfig\(import\.meta\.env, window\.location\)/u);
  assert.match(source, /beginLogin\(oidcConfig, browserDeps\(\)\)/u);
  assert.match(source, /completeLogin\(oidcConfig, search, browserDeps\(\)\)[\s\S]*?\.then\(connectWithSession\)/u);
  assert.match(source, /window\.history\.replaceState\(null, "", window\.location\.pathname\)/u,
    "the one-use authorization code is removed from the address bar");
  assert.doesNotMatch(source, /(?:let|const)\s+token\s*=\s*session\.accessToken/u,
    "the access token is not copied into another long-lived page variable");
  assert.match(source, /async function requireFreshAccessToken\(signal: AbortSignal\): Promise<string>[\s\S]*?sessionRenewal\?\.refreshIfNeeded\(activeSession\)[\s\S]*?isOidcSessionExpired\(activeSession\)/u);
  assert.match(source, /const accessToken = await requireFreshAccessToken\(signal\);\s*const response = await fetch/u,
    "the session renewal and expiry boundary are checked immediately before every host request");
  assert.equal((source.match(/requireFreshAccessToken\(signal\);/gu) ?? []).length, 2,
    "both context validation and subsequent host calls guard bearer expiry");
  assert.match(source, /function expireSession[\s\S]*?forget\(\)[\s\S]*?access token expired/u);
  assert.match(source, /function forget\(\): void \{\s*sessionRenewal\?\.clear\(\)/u);
  assert.match(source, /beforeunload", \(\) => \{ sessionRenewal\?\.clear\(\)/u);
  assert.match(source, /async function connectWithSession[\s\S]*?sessionRenewal\?\.activate\(session/u,
    "a replacement sign-in installs its managed renewal lifecycle");
  assert.match(source, /Connected as \$\{context\.principalId\}\. Scope: DEV_ONLY\./u,
    "the page reports the host-resolved authenticated actor");
  assert.match(source, /principalId: context\.principalId/u,
    "the resumable upload is attributed to the host-resolved actor");
  assert.match(source, /window\.location\.origin/u);
  assert.match(source, /credentials: "omit"/u);
  assert.match(source, /redirect: "error"/u);
  assert.match(source, /X-Chunk-SHA256/u);
  assert.match(source, /nextChunkIndex/u, "continues from the server's offset");
  assert.match(source, /Idempotency-Key/u);
  assert.match(source, /interface CompletedArtifact[\s\S]*artifactVersionId: string/u,
    "upload completion must return an artifact version ID separately from its digest");
  assert.ok(source.includes("const DIGEST_VERSION_ID = /^(?:sha256:)?[0-9a-f]{64}$/u;"),
    "both digest-prefixed and bare digest aliases are rejected as version IDs");
  assert.match(source, /DIGEST_VERSION_ID\.test\(artifact\.versionId\)/u,
    "the completed artifact version must be validated as opaque");
  assert.ok(source.includes("/dev/v1/artifacts/uploads/${session!.uploadId}/completion"));
  assert.ok(!source.includes("/api/v1/artifacts/uploads/${session!.uploadId}/complete"));
  assert.match(source, /summary\.payload\.versionId !== artifact\.artifactVersionId[\s\S]*summary\.payload\.declaredByteLength !== file!/u,
    "inspect the exact version and byte length before intake registration");
  assert.match(source, /registered\.artifactVersionId !== artifact\.artifactVersionId[\s\S]*registered\.sha256 !== fileSha[\s\S]*registered\.sizeBytes !== file!/u,
    "the intake receipt must bind the confirmed version, digest and byte length");
  assert.match(source, /artifactVersionId: artifact\.artifactVersionId/u,
    "intake registration must use the upload host's artifact version ID");
  assert.ok(!source.includes("artifactVersionId: `sha256:${artifact.sha256}`"), "the page must not synthesize a version ID from the digest");
  assert.ok(!/https?:\/\//u.test(source), "the page never names another origin");
  assert.match(source, /byId<HTMLFormElement>\("rights-form"\)\.addEventListener\("submit"[\s\S]*?basis = basisInput\.value\.trim\(\)[\s\S]*?call\("POST", "\/dev\/v1\/rights\/attestations"/u,
    "the signed-in user records an exact-version statement only after an explicit form submit");
});

test("rights success requires the exact attestation record and its admitted PROCESSING readback", async () => {
  const source = await read("src/dev-resumable-upload.ts");
  assert.match(source, /const listingPath = `\/dev\/v1\/rights\/artifacts\/\$\{version\.artifactId\}\/versions\/\$\{version\.artifactVersionId\}\/attestations`/u);
  assert.match(source, /const verifiedStatus = \(attestationId: string\): string =>[\s\S]*Verified statement \$\{attestationId\}[^`]*PROCESSING is ADMITTED[^`]*DEV_ONLY[^`]*does not establish approval/u);
  assert.match(source, /if \(outcome\.kind === "verified"\)[\s\S]*rightsStatus\.textContent = verifiedStatus\(outcome\.attestationId\)/u);
  assert.match(source, /Statement outcome unknown[\s\S]*Processing remains unconfirmed/u,
    "mismatched or unavailable readback never displays a success state");

  const functionSource = source.match(/function verifyExactProcessingAttestationReadback\([\s\S]*?^\}/mu)?.[0];
  assert.ok(functionSource, "the exact readback verifier is present");
  class TestHostError extends Error {
    constructor(code, status, message) { super(message); this.code = code; this.status = status; }
  }
  const compiled = ts.transpileModule(functionSource, { compilerOptions: { target: ts.ScriptTarget.ES2022 } }).outputText;
  const verify = vm.runInNewContext(`${compiled}\nverifyExactProcessingAttestationReadback;`, { HostError: TestHostError });
  const expected = { artifactId: "art-1", artifactVersionId: "av1_exact", sha256: "a".repeat(64),
    principalId: "media-owner", basis: "Original nonhuman PCM; private processing only." };
  const record = (overrides = {}) => ({ attestationId: "att-1", artifactId: expected.artifactId,
    artifactVersionId: expected.artifactVersionId, contentSha256: expected.sha256,
    attestingPrincipalId: expected.principalId, statementKind: "MEDIA_RIGHTS", scopes: ["PROCESSING"],
    basis: expected.basis, status: "NOT_REQUIRED_TO_CONFIRM", requiresSecondPersonConfirmation: false,
    scope: "DEV_ONLY", establishesApproval: false, ...overrides });
  const listing = (recordValue = record(), processing = {}) => ({ artifactId: expected.artifactId,
    artifactVersionId: expected.artifactVersionId, attestations: [recordValue],
    admission: { PROCESSING: { scope: "PROCESSING", verdict: "ADMITTED", attestationIds: ["att-1"], ...processing } },
    scope: "DEV_ONLY", establishesApproval: false });

  assert.equal(verify(record(), listing(), expected), "att-1", "exact post and durable readback show success");
  for (const [name, created, readback] of [
    ["created basis mismatch", record({ basis: "different basis" }), listing()],
    ["wrong authenticated actor", record({ attestingPrincipalId: "someone-else" }), listing()],
    ["wrong content digest", record({ contentSha256: "b".repeat(64) }), listing()],
    ["wrong opaque version", record({ artifactVersionId: "av1_other" }), listing()],
    ["wrong statement kind", record({ statementKind: "IDENTIFIABLE_PERSON_CONSENT" }), listing()],
    ["extra scope", record({ scopes: ["PROCESSING", "EXTERNAL_DELIVERY"] }), listing()],
    ["approval marker", record({ establishesApproval: true }), listing()],
    ["record not present", record(), listing(record({ attestationId: "att-other" }))],
    ["record ID not in admission", record(), listing(record(), { attestationIds: [] })],
    ["processing not admitted", record(), listing(record(), { verdict: "DENIED" })],
    ["wrong listing version", record(), { ...listing(), artifactVersionId: "av1_other" }],
  ]) {
    assert.throws(() => verify(created, readback, expected), (error) => {
      assert.ok(error instanceof TestHostError, name);
      assert.equal(error.code, "RIGHTS_READBACK_MISMATCH", name);
      return true;
    }, name);
  }
});

test("rights submission is serialized across tabs and keeps a shared hash-only ambiguity marker", async () => {
  const source = await read("src/dev-resumable-upload.ts");
  const handler = source.match(/byId<HTMLFormElement>\("rights-form"\)\.addEventListener\("submit", async \(event\) => \{[\s\S]*?^\}\);/mu)?.[0];
  assert.ok(handler, "the rights form handler is present");
  assert.match(handler, /withRightsAttemptLock\(tuple, async \(\) => \{[\s\S]*call\("GET", listingPath\)[\s\S]*hasRightsAttemptMarker\(tuple\)[\s\S]*markRightsAttemptPending\(tuple\)[\s\S]*call\("POST", "\/dev\/v1\/rights\/attestations"[\s\S]*call\("GET", listingPath\)/u,
    "one cross-tab lock spans preflight, marker, POST and durable readback");
  assert.match(handler, /if \(markerExists\)[\s\S]*?return \{ kind: "unknown"/u,
    "a second tab that sees the shared marker never posts after an empty preflight");
  const markerWrite = handler.indexOf("try { markRightsAttemptPending(tuple); }");
  const storageFailureReturn = handler.indexOf('return { kind: "unknown"', markerWrite);
  const postBoundary = handler.indexOf('const receipt = await call("POST", "/dev/v1/rights/attestations"');
  assert.ok(markerWrite >= 0 && storageFailureReturn > markerWrite && postBoundary > storageFailureReturn,
    "marker-storage failure returns before the POST boundary");
  assert.match(source, /navigator\.locks\.request\([\s\S]*?\{ mode: "exclusive" \}/u,
    "identical exact-version tuples use one exclusive browser lock");
  assert.match(source, /function markRightsAttemptPending\([\s\S]*?window\.localStorage\.setItem\(rightsAttemptStorageKey\(key\), "PENDING"\)/u,
    "the pending marker is shared between same-origin tabs");
  assert.match(source, /function rightsAttemptStorageKey\([\s\S]*RIGHTS_ATTEMPT_STORAGE_PREFIX \+ key/u,
    "local storage keys use only the exact tuple hash");
  assert.doesNotMatch(source, /sessionStorage\.(?:getItem|setItem|removeItem)\(RIGHTS_ATTEMPT/u,
    "the retry marker is not confined to per-tab session storage");
  const markerKeySource = source.match(/function attestationAttemptKey\([\s\S]*?^\}/mu)?.[0];
  assert.ok(markerKeySource, "the shared retry marker has an exact binding");
  assert.doesNotMatch(markerKeySource, /basis|token/u, "the marker binding contains no rights text or credentials");
  assert.match(handler, /Statement outcome unknown[\s\S]*No automatic retry was sent/u,
    "ambiguous POST/readback outcomes are clearly unconfirmed and not called failed");
  assert.match(source, /function findExactProcessingAttestationReadback[\s\S]*matching\.length !== 1[\s\S]*verdict !== "ADMITTED"/u,
    "reconciliation accepts exactly one matching statement with admitted PROCESSING scope");

  const functionSource = source.match(/function findExactProcessingAttestationReadback\([\s\S]*?^\}/mu)?.[0];
  assert.ok(functionSource, "the exact-tuple reconciler is present");
  class TestHostError extends Error {
    constructor(code, status, message) { super(message); this.code = code; this.status = status; }
  }
  const compiled = ts.transpileModule(functionSource, { compilerOptions: { target: ts.ScriptTarget.ES2022 } }).outputText;
  const find = vm.runInNewContext(`${compiled}\nfindExactProcessingAttestationReadback;`, { HostError: TestHostError });
  const expected = { artifactId: "art-1", artifactVersionId: "av1_exact", sha256: "a".repeat(64),
    principalId: "media-owner", basis: "Original nonhuman PCM; private processing only." };
  const record = (overrides = {}) => ({ attestationId: "att-1", artifactId: expected.artifactId,
    artifactVersionId: expected.artifactVersionId, contentSha256: expected.sha256,
    attestingPrincipalId: expected.principalId, statementKind: "MEDIA_RIGHTS", scopes: ["PROCESSING"],
    basis: expected.basis, status: "NOT_REQUIRED_TO_CONFIRM", requiresSecondPersonConfirmation: false,
    scope: "DEV_ONLY", establishesApproval: false, ...overrides });
  const listing = (attestations, admission = { scope: "PROCESSING", verdict: "ADMITTED", attestationIds: ["att-1"] }) => ({
    artifactId: expected.artifactId, artifactVersionId: expected.artifactVersionId, attestations,
    admission: { PROCESSING: admission }, scope: "DEV_ONLY", establishesApproval: false,
  });
  assert.equal(find(listing([record()]), expected), "att-1", "one exact admitted statement reconciles as verified");
  assert.equal(find(listing([]), expected), null, "no matching row permits a first POST after preflight");
  assert.throws(() => find(listing([record()], { scope: "PROCESSING", verdict: "DENIED", attestationIds: [] }), expected),
    (error) => error instanceof TestHostError && error.code === "RIGHTS_READBACK_MISMATCH",
    "an existing but unadmitted statement blocks duplicate POST and remains unconfirmed");
  assert.throws(() => find(listing([record(), record({ attestationId: "att-2" })]), expected),
    (error) => error instanceof TestHostError && error.code === "RIGHTS_READBACK_MISMATCH",
    "multiple exact matches are not silently accepted or duplicated");
});

test("same-version rights locks serialize concurrent tabs and missing lock/storage support fails closed", async () => {
  const source = await read("src/dev-resumable-upload.ts");
  const start = source.indexOf("function rightsAttemptStorageKey");
  const end = source.indexOf("function saveUploadCheckpoint", start);
  assert.ok(start >= 0 && end > start, "cross-tab lock and storage helpers are present");
  const helperSource = source.slice(start, end);
  const compiled = ts.transpileModule(helperSource, { compilerOptions: { target: ts.ScriptTarget.ES2022 } }).outputText;
  class TestHostError extends Error {
    constructor(code, status, message) { super(message); this.code = code; this.status = status; }
  }
  const queues = new Map();
  const lockManager = { request(name, options, callback) {
    assert.equal(options.mode, "exclusive");
    const previous = queues.get(name) ?? Promise.resolve();
    const current = previous.then(callback);
    queues.set(name, current.catch(() => {}));
    return current;
  } };
  const storageValues = new Map();
  const sharedStorage = {
    getItem(key) { return storageValues.has(key) ? storageValues.get(key) : null; },
    setItem(key, value) { storageValues.set(key, value); },
    removeItem(key) { storageValues.delete(key); },
  };
  const makeHelpers = (locks, storage) => vm.runInNewContext(
    `${compiled}\n({ withRightsAttemptLock, rightsAttemptStorageKey, hasRightsAttemptMarker, markRightsAttemptPending, clearRightsAttemptPending })`,
    { HostError: TestHostError, RIGHTS_ATTEMPT_STORAGE_PREFIX: "media.dev.rights-attempt.v1.",
      navigator: locks ? { locks } : {}, window: { localStorage: storage } });
  const tabA = makeHelpers(lockManager, sharedStorage);
  const tabB = makeHelpers(lockManager, sharedStorage);
  const tuple = "a".repeat(64);
  let active = 0;
  let peak = 0;
  const section = (helpers) => helpers.withRightsAttemptLock(tuple, async () => {
    active += 1;
    peak = Math.max(peak, active);
    await new Promise((resolve) => setTimeout(resolve, 5));
    active -= 1;
  });
  await Promise.all([section(tabA), section(tabB)]);
  assert.equal(peak, 1, "only one tab enters the same exact-version critical section at a time");

  tabA.markRightsAttemptPending(tuple);
  assert.equal(tabB.hasRightsAttemptMarker(tuple), true, "the second tab reads the first tab's shared marker");
  assert.deepEqual([...storageValues.keys()], [`media.dev.rights-attempt.v1.${tuple}`]);
  assert.deepEqual([...storageValues.values()], ["PENDING"]);
  tabB.clearRightsAttemptPending(tuple);
  assert.equal(tabA.hasRightsAttemptMarker(tuple), false, "exact readback cleanup is visible to the other tab");

  const noLockTab = makeHelpers(undefined, sharedStorage);
  let posted = false;
  await assert.rejects(noLockTab.withRightsAttemptLock(tuple, async () => { posted = true; }),
    (error) => error instanceof TestHostError && error.code === "RIGHTS_ATTEMPT_LOCK_UNAVAILABLE");
  assert.equal(posted, false, "missing cross-tab lock support cannot reach the POST callback");

  const unavailableStorage = {
    getItem() { throw new Error("storage blocked"); },
    setItem() { throw new Error("storage blocked"); },
    removeItem() { throw new Error("storage blocked"); },
  };
  const noStorageTab = makeHelpers(lockManager, unavailableStorage);
  assert.throws(() => noStorageTab.markRightsAttemptPending(tuple),
    (error) => error instanceof TestHostError && error.code === "RIGHTS_ATTEMPT_STATE_UNAVAILABLE");
});
