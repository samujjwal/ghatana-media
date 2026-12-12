import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import test from "node:test";
import { artifactProxyGuard, isAllowedArtifactProxyRequest, isAllowedDevProjectProxyRequest } from "../artifact-proxy-guard.mjs";

const appRoot = new URL("../", import.meta.url);
const read = (path) => readFile(new URL(path, appRoot), "utf8");

test("local artifact intake page uses accessible public screens and a persistent DEV_ONLY notice", async () => {
  const html = await read("dev-artifact-intake.html");
  const source = await read("src/dev-artifact-intake.tsx");
  const intakeScreen = await read("../../libs/audio-video-ui/src/screens/ArtifactIntakeScreen.tsx");
  const inspectionScreen = await read("../../libs/audio-video-ui/src/screens/ArtifactInspectionScreen.tsx");
  const css = await read("src/dev-artifact-intake.css");
  assert.match(html, /<link rel="stylesheet" href="\/src\/dev-artifact-intake\.css"/u);
  assert.match(html, /DEV_ONLY · local storage/u);
  assert.match(html, /grant no rights, consent/u);
  assert.match(html, /authorization code with PKCE/u);
  assert.match(html, /id="oidc-login" class="button primary" type="button" hidden/u);
  assert.match(html, /OIDC identity held in memory only/u);
  assert.doesNotMatch(html, /dev-token|type="password"|paste a raw token/iu,
    "the product host never asks owners to handle bearer tokens directly");
  assert.match(html, /Source classification/u);
  assert.match(html, /Storage retention/u);
  assert.match(html, /<option value="" selected disabled>Select a classification<\/option>/u);
  assert.match(html, /<option value="" selected disabled>Select a retention period<\/option>/u);
  assert.match(html, /value="P3650D"/u);
  assert.doesNotMatch(html, /<input id="retention"/u);
  assert.match(html, /id="disconnect-notice"/u);
  assert.match(html, /id="metadata-status"/u);
  assert.match(html, /id="artifact-id"/u);
  assert.match(html, /id="upload-result" role="status" aria-live="polite"/u);
  assert.match(html, /id="inspection-mount"/u);
  assert.match(source, /ArtifactIntakeScreen/u);
  assert.match(source, /ArtifactInspectionScreen/u);
  assert.match(source, /artifact inspection remains NOT_ADMITTED without a reviewed operation binding/u);
  assert.match(intakeScreen, /onArtifactCompleted\?: \(artifact: CanonicalMediaArtifactObservation\)/u);
  assert.match(intakeScreen, /label="Choose source media"/u);
  assert.match(intakeScreen, /Upload selected source/u);
  assert.match(inspectionScreen, /Refresh artifact metadata/u);
  assert.match(source, /onArtifactCompleted=\{handleArtifactCompleted\}/u);
  assert.match(source, /onUploadStateChange=\{handleUploadStateChange\}/u);
  assert.match(source, /currentStepId: "artifact-intake"/u);
  assert.match(source, /steps: \[\{ id: "artifact-intake"/u);
  assert.match(source, /CLASSIFICATIONS\.has\(classification\) && RETENTION_PERIODS\.has\(retention\)/u);
  assert.match(source, /uploadAllowed && metadataSelected/u);
  assert.match(source, /An upload request is pending/u);
  assert.match(source, /next === "reconciliation-required"/u);
  assert.match(source, /window\.addEventListener\("beforeunload"/u);
  assert.match(source, /event\.preventDefault\(\)/u);
  assert.match(intakeScreen, /onUploadStateChange\?: \(state: ArtifactUploadHostState\)/u);
  assert.match(source, /artifactIdInput\.value = artifact\.artifactId/u);
  assert.match(source, /capabilities\.artifactUpload === true/u);
  assert.match(source, /capabilities\.artifactRead === true/u);
  assert.match(source, /await hostClient\.getArtifactUploadPolicy\(\)/u);
  assert.match(source, /maxChunkBytes: verifiedUploadPolicy!\.maxChunkBytes/u);
  assert.match(source, /uploadCapability=\{uploadCapability\}/u);
  assert.match(source, /canonicalArtifactReadClient=\{readClient\}/u);
  assert.match(source, /classification,\s*retention/u);
  assert.doesNotMatch(source, /localStorage|sessionStorage|indexedDB|document\.cookie/u);
  assert.match(source, /baseUrl:\s*origin/u);
  assert.match(source, /readOidcConfig\(import\.meta\.env, window\.location\)/u);
  assert.match(source, /beginLogin\(oidcConfig, browserDeps\(\)\)/u);
  assert.match(source, /completeLogin\(oidcConfig, search, browserDeps\(\)\)/u);
  assert.match(source, /getAccessToken:\s*\(\)\s*=>\s*accessTokenFor\(nextSession, generation\)/u);
  assert.match(source, /credentials:\s*"omit"[\s\S]*redirect:\s*"error"/u);
  assert.match(source, /boundIdentity && \(boundIdentity\.tenantId !== context\.tenantId \|\| boundIdentity\.principalId !== context\.principalId\)/u,
    "reconnect after an ambiguous upload must stay bound to the original authenticated principal");
  assert.match(css, /^@import "@audio-video\/ui\/styles\.css";/u);
});

test("artifact Vite proxy is loopback only and marks POST/PUT transport failure unknown", async () => {
  const vite = await read("vite.config.mjs");
  const packageJson = JSON.parse(await read("package.json"));
  assert.match(vite, /"\/api\/v1\/artifacts"\s*:/u);
  assert.match(vite, /target:\s*`http:\/\/127\.0\.0\.1:\$\{devProjectTimelineProxyPort\}`/u);
  assert.match(vite, /Number\(process\.env\.MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT \?\? "8093"\)/u);
  assert.match(vite, /optimizeDeps:\s*\{\s*include:\s*\["@noble\/hashes\/sha2\.js"\]\s*\}/u,
    "the browser SHA-256 dependency must be optimized before the host begins serving its module graph");
  assert.match(vite, /artifactProxyGuardPlugin\(\)/u);
  assert.match(vite, /server\.middlewares\.use\(artifactProxyGuard\)/u);
  assert.match(vite, /request\.method !== "POST" && request\.method !== "PUT"/u);
  assert.match(vite, /code:\s*"OUTCOME_UNKNOWN"/u);
  assert.match(vite, /changeOrigin:\s*false/u);
  assert.equal(packageJson.dependencies["lucide-react"], "catalog:shared",
    "the Vite alias target must be installed as a direct Explorer dependency");
  assert.match(vite, /"lucide-react": resolve\(appRoot, "node_modules\/lucide-react"\)/u);
});

test("artifact proxy guard admits exact canonical upload operations and artifact metadata reads", () => {
  const id = "d2af7b9b-5038-4b48-9d45-4f7a1c25d43e";
  const allowed = [
    ["POST", "/api/v1/artifacts/uploads"],
    ["GET", `/api/v1/artifacts/${id}`],
    ["GET", `/api/v1/artifacts/uploads/${id}`],
    ["PUT", `/api/v1/artifacts/uploads/${id}/chunks/0`],
    ["PUT", `/api/v1/artifacts/uploads/${id}/chunks/2147483647`],
    ["POST", `/api/v1/artifacts/uploads/${id}/complete`],
  ];
  for (const [method, path] of allowed) assert.equal(isAllowedArtifactProxyRequest(method, path), true, `${method} ${path}`);

  const rejected = [
    ["PATCH", "/api/v1/artifacts/uploads"],
    ["POST", `/api/v1/artifacts/${id}`],
    ["PUT", `/api/v1/artifacts/${id}`],
    ["GET", "/api/v1/artifacts/not-a-uuid"],
    ["GET", `/api/v1/artifacts/${id}%2fmetadata`],
    ["GET", `/api/v1/artifacts/${id}/metadata`],
    ["GET", `/api/v1/artifacts/${id}?include=bytes`],
    ["GET", "/api/v1/artifacts/../uploads"],
    ["GET", "/api/v1/artifacts/uploads"],
    ["POST", `/api/v1/artifacts/uploads/${id}`],
    ["GET", `/api/v1/artifacts/uploads/${id}/complete`],
    ["POST", `/api/v1/artifacts/uploads/${id}/complete/extra`],
    ["PUT", `/api/v1/artifacts/uploads/${id}/chunks/01`],
    ["PUT", `/api/v1/artifacts/uploads/${id}/chunks/2147483648`],
    ["GET", "/api/v1/artifacts/uploads/not-a-uuid"],
    ["GET", `/api/v1/artifacts/uploads/${id}%2fcomplete`],
    ["GET", `/api/v1/artifacts/uploads/${id}%5c..%5csecret`],
    ["GET", `/api/v1/artifacts/uploads/../${id}`],
    ["GET", `/api/v1/artifacts/uploads/${id}?anything=1`],
    ["POST", "/api/v1/artifacts/uploads/"],
  ];
  for (const [method, path] of rejected) assert.equal(isAllowedArtifactProxyRequest(method, path), false, `${method} ${path}`);

  let calledNext = false;
  const rejectedResponse = { statusCode: 200, headers: {}, setHeader(name, value) { this.headers[name] = value; }, end(body) { this.body = body; } };
  artifactProxyGuard({ method: "GET", url: `/api/v1/artifacts/uploads/${id}/complete` }, rejectedResponse, () => { calledNext = true; });
  assert.equal(calledNext, false);
  assert.equal(rejectedResponse.statusCode, 404);
  assert.equal(rejectedResponse.headers["Cache-Control"], "no-store");
  const acceptedResponse = { setHeader() {}, end() {} };
  artifactProxyGuard({ method: "GET", url: `/api/v1/artifacts/uploads/${id}` }, acceptedResponse, () => { calledNext = true; });
  assert.equal(calledNext, true);
});

test("DEV_ONLY project proxy admits only exact context, policy, project, timeline edit, restore, and revision routes", () => {
  const project = "project-1:local";
  const revision = "revision-2";
  const allowed = [
    ["GET", "/dev/v1/context"],
    ["GET", "/dev/v1/artifact-upload-policy"],
    ["POST", "/dev/v1/projects"],
    ["GET", `/dev/v1/projects/${project}`],
    ["POST", `/dev/v1/projects/${project}/timelines`],
    ["POST", `/dev/v1/projects/${project}/timelines/timeline-main/edits`],
    ["POST", "/dev/v1/projects/project:local/timelines/timeline:main/edits"],
    ["POST", `/dev/v1/projects/${project}/restore`],
    ["GET", `/dev/v1/projects/${project}/revisions/${revision}`],
    ["POST", `/dev/v1/projects/${project}/renders`],
    ["GET", `/dev/v1/projects/${project}/renders/render-1`],
    ["POST", "/dev/v1/reviews"],
    ["GET", "/dev/v1/reviews/case-1"],
    ["POST", "/dev/v1/reviews/case-1/comments"],
    ["POST", "/dev/v1/reviews/case-1/decisions"],
    ["POST", "/dev/v1/reviews/case-1/assignments"],
    ["POST", "/dev/v1/reviews/case-1/assignments/asg-1/revoke"],
    ["POST", "/dev/v1/exports"],
    ["GET", "/dev/v1/exports/export-1"],
    ["POST", "/dev/v1/rights/attestations"],
    ["GET", "/dev/v1/rights/attestations/att-1"],
    ["POST", "/dev/v1/rights/attestations/att-1/confirm"],
    ["POST", "/dev/v1/rights/attestations/att-1/revoke"],
    ["GET", `/dev/v1/rights/artifacts/art-render-1/versions/sha256:${"a".repeat(64)}/attestations`],
    ["GET", "/dev/v1/artifacts/art-render-1/content"],
    ["GET", "/dev/v1/artifacts/art-render-1/content?versionId=av1_render_version_1"],
    ["GET", "/dev/v1/artifacts/0f8fad5b-d9cb-469f-a165-70867728950e/content"],
  ];
  for (const [method, path] of allowed) assert.equal(isAllowedDevProjectProxyRequest(method, path), true, `${method} ${path}`);

  const rejected = [
    ["POST", "/dev/v1/context"],
    ["PUT", "/dev/v1/artifact-upload-policy"],
    ["GET", "/dev/v1/artifact-upload-policy/"],
    ["GET", "/dev/v1/other"],
    ["PATCH", `/dev/v1/projects/${project}`],
    ["DELETE", `/dev/v1/projects/${project}`],
    ["GET", `/dev/v1/projects/${project}/timelines`],
    ["POST", `/dev/v1/projects/${project}/revisions/${revision}`],
    ["PUT", `/dev/v1/projects/${project}/timelines/timeline-main/edits`],
    ["POST", `/dev/v1/projects/${project}/timelines/timeline-main/edits/extra`],
    ["PUT", `/dev/v1/projects/${project}/restore`],
    ["POST", `/dev/v1/projects/${project}/restore/extra`],
    ["GET", "/dev/v1/projects/bad%2fpath"],
    ["GET", "/dev/v1/projects/../context"],
    ["GET", "/dev/v1/projects/project-1?include=private"],
    ["GET", "/dev/v1/projects/project-1/revisions/revision-2/extra"],
    ["GET", "/dev/v1/projects/project-1//revisions/revision-2"],
    ["PUT", `/dev/v1/projects/${project}/renders`],
    ["DELETE", `/dev/v1/projects/${project}/renders/render-1`],
    ["GET", `/dev/v1/projects/${project}/renders`],
    ["POST", `/dev/v1/projects/${project}/renders/render-1`],
    ["GET", "/dev/v1/exports"],
    ["PUT", "/dev/v1/exports"],
    ["POST", "/dev/v1/exports/export-1"],
    ["DELETE", "/dev/v1/exports/export-1"],
    ["GET", "/dev/v1/exports/bad%2fexport"],
    ["POST", "/dev/v1/exports?x=1"],
    ["GET", "/dev/v1/exports/export-1/extra"],
    ["GET", "/dev/v1/rights/attestations"],
    ["PUT", "/dev/v1/rights/attestations"],
    ["DELETE", "/dev/v1/rights/attestations/att-1"],
    ["PUT", "/dev/v1/rights/attestations/att-1"],
    ["GET", "/dev/v1/rights/attestations/att-1/confirm"],
    ["POST", "/dev/v1/rights/attestations/att-1"],
    ["POST", "/dev/v1/rights/attestations/att-1/approve"],
    ["POST", "/dev/v1/rights/attestations/att-1/confirm/extra"],
    ["POST", "/dev/v1/rights/attestations?x=1"],
    ["GET", "/dev/v1/rights/attestations/bad%2fid"],
    ["GET", "/dev/v1/rights/artifacts/art-1/attestations"],
    ["GET", "/dev/v1/rights/artifacts/art-1/versions/sha256:abc"],
    ["POST", "/dev/v1/rights/artifacts/art-1/versions/sha256:abc/attestations"],
    ["GET", "/dev/v1/rights/artifacts/art-1/versions/sha256%3Aabc/attestations"],
    ["GET", "/dev/v1/rights/artifacts/art-1/versions/sha256:abc/attestations?x=1"],
    ["POST", "/dev/v1/artifacts/art-1/content"],
    ["PUT", "/dev/v1/artifacts/art-1/content"],
    ["DELETE", "/dev/v1/artifacts/art-1/content"],
    ["HEAD", "/dev/v1/artifacts/art-1/content"],
    ["GET", "/dev/v1/artifacts"],
    ["GET", "/dev/v1/artifacts/"],
    ["GET", "/dev/v1/artifacts/art-1"],
    ["GET", "/dev/v1/artifacts/art-1/"],
    ["GET", "/dev/v1/artifacts/art-1/content/"],
    ["GET", "/dev/v1/artifacts/art-1/content/extra"],
    ["GET", "/dev/v1/artifacts/art-1/other"],
    ["GET", "/dev/v1/artifacts/art-1/content?version=sha256:abc"],
    ["GET", "/dev/v1/artifacts/art-1/content?other=x"],
    ["GET", "/dev/v1/artifacts/art-1/content?versionId=av1_one&versionId=av1_two"],
    ["GET", "/dev/v1/artifacts/art-1/content?versionId=av1_one&other=x"],
    ["GET", `/dev/v1/artifacts/art-1/content?versionId=sha256:${"a".repeat(64)}`],
    ["GET", `/dev/v1/artifacts/art-1/content?versionId=${"b".repeat(64)}`],
    ["GET", "/dev/v1/artifacts/art-1/content?versionId=bad%2fid"],
    ["GET", "/dev/v1/artifacts/bad%2fid/content"],
    ["GET", "/dev/v1/artifacts/../context/content"],
    ["GET", "/dev/v1/artifacts//content"],
    ["GET", "/dev/v1/artifacts/a/b/content"],
    ["GET", "/dev/v1/artifacts/a\\b/content"],
    ["PATCH", "/dev/v1/reviews/case-1"],
    ["GET", "/dev/v1/reviews/case-1/decisions"],
    ["POST", "/dev/v1/reviews/case-1/decisions/extra"],
    ["GET", "/dev/v1/reviews/case-1/assignments"],
    ["DELETE", "/dev/v1/reviews/case-1/assignments/asg-1"],
    ["GET", "/dev/v1/reviews/case-1/assignments/asg-1/revoke"],
    ["POST", "/dev/v1/reviews/case-1/assignments/asg-1"],
    ["POST", "/dev/v1/reviews/case-1/assignments/asg-1/revoke/extra"],
    ["POST", "/dev/v1/reviews/case-1/assignments/bad%2fid/revoke"],
    ["POST", "/dev/v1/reviews/case-1/assignments?x=1"],
    ["GET", "/dev/v1/reviews/bad%2fcase"],
    ["POST", "/dev/v1/reviews/case-1/comments?x=1"],
  ];
  for (const [method, path] of rejected) assert.equal(isAllowedDevProjectProxyRequest(method, path), false, `${method} ${path}`);

  let calledNext = false;
  const rejectedResponse = { statusCode: 200, headers: {}, setHeader(name, value) { this.headers[name] = value; }, end(body) { this.body = body; } };
  artifactProxyGuard({ method: "GET", url: "/dev/v1/unlisted" }, rejectedResponse, () => { calledNext = true; });
  assert.equal(calledNext, false);
  assert.equal(rejectedResponse.statusCode, 404);
  assert.equal(rejectedResponse.headers["Cache-Control"], "no-store");
});
