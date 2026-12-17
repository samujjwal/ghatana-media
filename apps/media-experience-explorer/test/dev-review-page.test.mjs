import test from "node:test";
import assert from "node:assert/strict";
import { stripTypeScriptTypes } from "node:module";
import { readFile } from "node:fs/promises";
import { resolve } from "node:path";
import { artifactProxyGuard, isAllowedDevProjectProxyRequest } from "../artifact-proxy-guard.mjs";

const root = resolve(import.meta.dirname, "..");
const read = (path) => readFile(resolve(root, path), "utf8");

test("versioned review routes are allow-listed with exact methods and canonical spellings", () => {
  const allowed = [
    ["GET", "/dev/v1/reviews"],
    ["POST", "/dev/v1/reviews"],
    ["GET", "/dev/v1/reviews/devreview.0f8fad5b/versions"],
    ["GET", "/dev/v1/reviews/devreview.0f8fad5b/content"],
    ["GET", "/dev/v1/review-lineages/L1-0f8fad5b"],
    ["POST", "/dev/v1/reviews/devreview.0f8fad5b/comments"],
    ["POST", "/dev/v1/reviews/devreview.0f8fad5b/decisions"],
  ];
  for (const [method, path] of allowed) assert.equal(isAllowedDevProjectProxyRequest(method, path), true, `${method} ${path}`);
  const rejected = [
    ["POST", "/dev/v1/reviews/c1/versions"],
    ["POST", "/dev/v1/reviews/c1/content"],
    ["DELETE", "/dev/v1/reviews/c1"],
    ["PUT", "/dev/v1/reviews/c1/content"],
    ["POST", "/dev/v1/review-lineages/L1"],
    ["GET", "/dev/v1/review-lineages"],
    ["GET", "/dev/v1/review-lineages/a/b"],
    ["GET", "/dev/v1/reviews/c1/content?x=1"],
    ["GET", "/dev/v1/reviews/bad%2fid/versions"],
    ["GET", "/dev/v1/reviews/c1/versions/"],
    ["GET", "/dev/v1/reviews/../projects"],
  ];
  for (const [method, path] of rejected) assert.equal(isAllowedDevProjectProxyRequest(method, path), false, `${method} ${path}`);
  const response = { statusCode: 200, headers: {}, setHeader(name, value) { this.headers[name] = value; }, end(body) { this.body = body; } };
  let calledNext = false;
  artifactProxyGuard({ method: "DELETE", url: "/dev/v1/reviews/c1" }, response, () => { calledNext = true; });
  assert.equal(calledNext, false);
  assert.equal(response.statusCode, 404);
});

test("the review page is DEV_ONLY, configured-OIDC only, same-origin and states it is not an approval", async () => {
  const [html, source, adapter, css] = await Promise.all([
    read("dev-review.html"), read("src/dev-review.tsx"), read("src/dev-review-client.ts"), read("src/dev-review.css"),
  ]);
  assert.match(html, /<html lang="en">/u);
  assert.match(html, /Local development only/u);
  assert.match(html, /not a human, legal or production approval/u);
  assert.match(html, /id="oidc-login"[^>]*hidden>Sign in with configured identity provider/u);
  assert.doesNotMatch(html, /dev-token|connect-form|type="password"/iu);
  assert.match(source, /configureDevOidcConnection/u);
  assert.match(source, /auth\.accessTokenFor\(session\)/u);
  assert.match(html, /src="\/src\/dev-review\.tsx"/u);
  assert.ok(!/<script(?![^>]*\bsrc=)/u.test(html), "no inline script (strict CSP)");
  assert.ok(!/style=/u.test(html) && !/style=\{/u.test(source), "no inline style (strict CSP)");
  assert.ok(css.length > 0);
  for (const forbidden of ["localStorage", "sessionStorage", "indexedDB", "document.cookie"]) {
    assert.ok(!source.includes(forbidden) && !adapter.includes(forbidden), `${forbidden} must not persist the token`);
  }
  assert.match(source, /window\.location\.origin/u);
  assert.match(source, /crypto\.subtle\.digest\("SHA-256"/u, "the player verifies the exact version bytes before playing");
  assert.match(adapter, /response\.headers\.get\("ETag"\)/u, "the content client reads the digest ETag separately from the opaque version ID");
  assert.ok(adapter.includes('sha256:([0-9a-f]{64})'), "the content client accepts only a strong SHA-256 ETag");
  assert.match(adapter, /if \(!match\) throw new DevReviewHostError\("INVALID_RESPONSE"/u, "missing or malformed ETags fail closed");
  assert.match(source, /hex !== sha256/u, "the view compares verified bytes with the ETag digest");
  assert.doesNotMatch(source, /subject\.artifactVersionId[^\n]*\.replace\(\/\^sha256:/u, "the view never interprets the opaque ID as a digest");
  assert.match(adapter, /credentials: "omit"/u);
  assert.match(adapter, /redirect: "error"/u);
  assert.match(adapter, /OUTCOME_UNKNOWN/u);
  assert.ok(!/https?:\/\//u.test(adapter), "the adapter never names another origin");
});

test("decision success requires an exact immutable subject, append receipt and durable record", async () => {
  const adapter = stripTypeScriptTypes(await read("src/dev-review-client.ts"), { mode: "transform" });
  const { requireDevReviewDecisionReadback } = await import(`data:text/javascript,${encodeURIComponent(adapter)}`);
  const expected = {
    caseId: "case-one", subjectReference: "artifact_version:artifact-one@av1_one",
    expectedCaseRevision: 2, requestId: "decision-one", principalId: "reviewer",
    decision: "ACCEPT", scope: "APPROVAL", reason: "reviewed exact version",
  };
  const subject = { reference: expected.subjectReference };
  const receipt = { scope: "DEV_ONLY", establishesApproval: false, reviewCaseId: expected.caseId, subject,
    requestId: expected.requestId, appendRecordId: "append-one", caseRevision: 3, replayed: false };
  const record = { kind: "DECISION", appendRecordId: receipt.appendRecordId, requestId: expected.requestId,
    caseRevision: 3, principalId: expected.principalId, decision: expected.decision, scope: expected.scope, reason: expected.reason };
  const observed = { reviewCaseId: expected.caseId, subject, caseRevision: 4, records: [record] };

  requireDevReviewDecisionReadback({ status: 201, body: receipt }, { status: 200, body: observed }, expected);
  requireDevReviewDecisionReadback({ status: 200, body: { ...receipt, replayed: true } }, { status: 200, body: observed }, expected);
  for (const [modifiedReceipt, modifiedReadback] of [
    [{ ...receipt, requestId: "different-request" }, observed],
    [receipt, { ...observed, subject: { reference: "artifact_version:artifact-one@av1_other" } }],
    [receipt, { ...observed, records: [] }],
    [receipt, { ...observed, records: [{ ...record, principalId: "different-reviewer" }] }],
  ]) {
    assert.throws(() => requireDevReviewDecisionReadback(
      { status: 201, body: modifiedReceipt }, { status: 200, body: modifiedReadback }, expected,
    ), { code: "OUTCOME_UNKNOWN" });
  }
  const source = await read("src/dev-review.tsx");
  assert.match(source, /await loadCase\(intent\.caseId, intent\.subjectReference, \(readback\) => \{\s*requireDevReviewDecisionReadback/u);
});

test("review confirmation is scoped to the exact case, subject, revision and decision intent", async () => {
  const adapter = stripTypeScriptTypes(await read("src/dev-review-client.ts"), { mode: "transform" });
  const { devReviewConfirmationKey } = await import(`data:text/javascript,${encodeURIComponent(adapter)}`);
  const intent = { caseId: "case-one", subjectReference: "artifact_version:asset@v1", expectedCaseRevision: 2,
    principalId: "reviewer", currentness: "CURRENT", decision: "ACCEPT", scope: "APPROVAL", reason: "Reviewed" };
  const key = devReviewConfirmationKey(intent);
  assert.equal(devReviewConfirmationKey({ ...intent }), key);
  for (const change of [{ caseId: "case-two" }, { subjectReference: "artifact_version:asset@v2" },
    { expectedCaseRevision: 3 }, { principalId: "other" }, { currentness: "STALE" },
    { decision: "REJECT" }, { scope: "QUALITY" }, { reason: "Changed" }]) {
    assert.notEqual(devReviewConfirmationKey({ ...intent, ...change }), key);
  }
  const source = await read("src/dev-review.tsx");
  assert.match(source, /previous\.revision !== found\.caseRevision[\s\S]*?setConfirmedFor\(null\)/u);
  assert.match(source, /setConfirmedFor\(event\.target\.checked \? confirmationKey : null\)/u);
});

test("revocation requires the same exact assignment in the receipt and durable case readback", async () => {
  const adapter = stripTypeScriptTypes(await read("src/dev-review-client.ts"), { mode: "transform" });
  const { requireDevReviewRevocationReadback, createDevReviewClient } = await import(`data:text/javascript,${encodeURIComponent(adapter)}`);
  const intent = { caseId: "case-one", subjectReference: "artifact_version:asset@v1", assignmentId: "assignment-one", reviewerId: "reviewer" };
  const assignment = { assignmentId: intent.assignmentId, reviewerPrincipalId: intent.reviewerId, status: "REVOKED", assignmentVersion: 2 };
  const receipt = { scope: "DEV_ONLY", establishesApproval: false, reviewCaseId: intent.caseId, assignment };
  const observed = { reviewCaseId: intent.caseId, subject: { reference: intent.subjectReference }, assignments: [assignment] };
  requireDevReviewRevocationReadback({ status: 200, body: receipt }, { status: 200, body: observed }, intent);
  for (const altered of [{ ...observed, subject: { reference: "artifact_version:asset@v2" } },
    { ...observed, assignments: [] }, { ...observed, assignments: [{ ...assignment, status: "ACTIVE" }] },
    { ...observed, assignments: [{ ...assignment, assignmentVersion: 3 }] }]) {
    assert.throws(() => requireDevReviewRevocationReadback({ status: 200, body: receipt },
      { status: 200, body: altered }, intent), { code: "OUTCOME_UNKNOWN" });
  }
  const visits = [];
  const client = createDevReviewClient({ origin: "http://127.0.0.1", bearerToken: () => "fixture-token",
    fetch: async (url, init) => { visits.push([new URL(url).pathname, init.method, init.body]); return Response.json(receipt); } });
  const command = { requestId: "revoke-one", expectedCaseRevision: 3 };
  await client.revoke(intent.caseId, intent.assignmentId, command);
  assert.deepEqual(visits, [["/dev/v1/reviews/case-one/assignments/assignment-one/revoke", "POST", JSON.stringify(command)]]);
});


test("a review mutation receiving a server failure remains ambiguous without an automatic retry", async () => {
  const adapter = stripTypeScriptTypes(await read("src/dev-review-client.ts"), { mode: "transform" });
  const { createDevReviewClient } = await import(`data:text/javascript,${encodeURIComponent(adapter)}`);
  const visits = [];
  let status = 503;
  const client = createDevReviewClient({
    origin: "http://127.0.0.1:8090",
    bearerToken: () => "fixture-token",
    fetch: async (url, init) => {
      visits.push([new URL(url).pathname, init.method, init.body]);
      return Response.json({ error: { code: status === 403 ? "RIGHTS_DENIED" : "UPSTREAM_UNAVAILABLE" } }, { status });
    },
  });
  const command = { requestId: "decision-one", expectedCaseRevision: 2 };
  await assert.rejects(client.decide("case-one", command), { code: "OUTCOME_UNKNOWN", status: 503 });
  assert.deepEqual(visits, [["/dev/v1/reviews/case-one/decisions", "POST", JSON.stringify(command)]]);

  status = 403;
  await assert.rejects(client.decide("case-one", command), { code: "RIGHTS_DENIED", status: 403 });
  status = 503;
  await assert.rejects(client.getCase("case-one"), { code: "UPSTREAM_UNAVAILABLE", status: 503 });
  assert.equal(visits.length, 3);
});
