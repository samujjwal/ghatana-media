import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import test from "node:test";
import { isAllowedDevProjectProxyRequest } from "../artifact-proxy-guard.mjs";

const appRoot = new URL("../", import.meta.url);
const read = (path) => readFile(new URL(path, appRoot), "utf8");

test("DEV_ONLY page exposes the local project/timeline lifecycle and configured OIDC controls", async () => {
  const html = await read("dev-project-timeline.html");
  const source = await read("src/dev-project-timeline.ts");
  const reactMount = await read("src/dev-project-timeline-react.tsx");
  const workspace = await read("../../libs/audio-video-ui/src/screens/DevProjectTimelineWorkspaceScreen.tsx");
  assert.match(html, /id="oidc-login"[^>]*hidden>Sign in with configured identity provider/u);
  assert.doesNotMatch(html, /id="dev-token"|id="connect-form"|type="password"|paste a raw token/iu);
  assert.match(html, /<link rel="stylesheet" href="\/src\/dev-project-timeline\.css"/u);
  assert.doesNotMatch(source, /dev-project-timeline\.css/u,
    "strict-CSP page styles must be loaded as an external stylesheet, not Vite-injected inline CSS");
  assert.match(html, /id="timeline-workspace-root"/u);
  assert.match(reactMount, /MediaProductRenderer/u);
  assert.match(reactMount, /kind:\s*"dev-project-timeline"/u);
  assert.match(source, /media-dev-project-timeline/u);
  const encodedIdPattern = workspace.match(/const ID_PATTERN = ("(?:[^"\\]|\\.)*");/u)?.[1];
  assert.ok(encodedIdPattern, "the timeline ID must retain its owner-defined form constraint");
  const idPattern = JSON.parse(encodedIdPattern);
  let timelineIdPattern;
  assert.doesNotThrow(() => { timelineIdPattern = new RegExp(`^(?:${idPattern})$`, "v"); },
    "the opaque timeline ID alphabet must be valid under the HTML pattern Unicode-sets grammar");
  for (const valid of ["main-cut", "a", "A_1", "namespace:revision.v2"]) {
    assert.equal(timelineIdPattern.test(valid), true, `the owner ID alphabet must accept ${valid}`);
  }
  for (const invalid of ["", "-leading", "contains/slash", "has space", "x".repeat(129)]) {
    assert.equal(timelineIdPattern.test(invalid), false, `the owner ID alphabet must reject ${invalid}`);
  }
  assert.match(workspace, /aria-live="polite"/u);
  for (const action of ["Sign in with configured identity provider", "Create project", "Replay same create request"]) {
    assert.ok(html.includes(action), `missing host action: ${action}`);
  }
  for (const action of ["Create timeline", "Add scene", "Add track", "Remove scene", "Remove track", "Reopen current project", "Read exact revision", "Compare with displayed revision", "Restore as new project head"]) {
    assert.ok(workspace.includes(action), `missing reusable workspace action: ${action}`);
  }
  for (const method of ["getContext", "createProject", "getRevision"]) {
    assert.match(source, new RegExp(`\\.${method}\\(`, "u"), `missing host SDK call: ${method}`);
  }
  for (const method of ["getProject", "createTimeline", "editTimeline", "getRevision", "restoreRevision"]) {
    assert.match(workspace, new RegExp(`\\.${method}\\(`, "u"), `missing workspace SDK call: ${method}`);
  }
  assert.match(source, /selectedAuthorizedWorkspaceId:\s*context\.selectedAuthorizedWorkspaceId/u);
  assert.match(workspace, /expectedHeadRevisionId:\s*pending\.baseRevisionId/u);
  assert.match(source, /function connectWithSession\(session: OidcSession\)/u);
  assert.match(source, /async function accessTokenFor\(session: OidcSession, generation: number\): Promise<string>[\s\S]*?await sessionRenewal\?\.refreshIfNeeded\(session\)[\s\S]*?isOidcSessionExpired\(session\)/u);
  assert.match(source, /const sessionRenewal = oidcConfig \? new OidcSessionRenewal\(oidcConfig, browserDeps\(\)\) : null/u);
  assert.match(source, /sessionRenewal\?\.activate\(session/u);
  assert.match(source, /sessionRenewal\?\.clear\(\)/u);
  assert.match(source, /isOidcSessionExpired\(session\)/u);
  assert.doesNotMatch(source, /id="dev-token"|tokenInput|connectWithToken/u);
  assert.match(source, /const title = projectTitleInput\.value;/u);
  assert.match(source, /\[\.\.\.title\]\.length > 200/u);
  assert.doesNotMatch(html, /id="project-title"[^>]*maxlength=/u);
  assert.match(source, /let createAcknowledged = false;[\s\S]*?createAcknowledged = true;[\s\S]*?unresolvedProjectCreate = reconcilingUnknownCreate \|\| createAcknowledged \|\| \(error instanceof MediaDevProjectTimelineError/u);
  assert.match(source, /Project creation was acknowledged, but its exact initial revision could not be reopened/u);
  assert.match(source, /Replay the exact saved request before starting another create/u);
  assert.match(workspace, /kind:\s*"restore"[\s\S]*?OUTCOME_UNKNOWN/u);
  assert.match(workspace, /Reconcile timeline outcome/u);
  assert.match(workspace, /Scene ID .* still owns tracks[\s\S]*?no mutation was sent/u);
  assert.match(workspace, /Track ID .* still owns clips[\s\S]*?no mutation was sent/u);
  for (const label of ["Scene ID to remove", "Track ID to remove", "Remove scene", "Remove track"]) {
    assert.ok(workspace.includes(label), `missing workspace control label: ${label}`);
  }
  assert.match(workspace, /DEV_ONLY · NOT_ADMITTED/u);
  assert.match(workspace, /readbackRecord\?\.scopeKey === scopeKey/u);
});

test("DEV_ONLY browser transport is fixed to loopback Vite proxy and never persists its token", async () => {
  const vite = await read("vite.config.mjs");
  const source = await read("src/dev-project-timeline.ts");
  assert.match(vite, /host:\s*"127\.0\.0\.1"/u);
  assert.match(vite, /Number\(process\.env\.MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT \?\? "8093"\)/u);
  assert.match(vite, /target:\s*`http:\/\/127\.0\.0\.1:\$\{devProjectTimelineProxyPort\}`/u);
  assert.match(vite, /devProjectTimelineProxyPort < 1 \|\| devProjectTimelineProxyPort > 65535/u);
  assert.match(vite, /proxy\.on\("error"/u);
  assert.match(vite, /request\.method !== "POST" \|\| response\.destroyed \|\| response\.headersSent/u);
  assert.match(vite, /code:\s*"OUTCOME_UNKNOWN"/u);
  assert.doesNotMatch(source, /(?:localStorage|sessionStorage)\.setItem\([^,]+,[^;]*(?:bearerToken|accessToken)/u);
  assert.doesNotMatch(source, /localStorage|indexedDB/u);
  assert.doesNotMatch(source, /fetch\s*\(/u);
  assert.match(source, /baseUrl:\s*origin/u);
});

test("unresolved project-create identity survives same-tab reload or reauthentication without a token", async () => {
  const source = await read("src/dev-project-timeline.ts");
  assert.match(source, /PROJECT_CREATE_RECOVERY_KEY\s*=\s*"media\.dev\.project-create-recovery\.v1"/u);
  assert.match(source, /window\.sessionStorage\.setItem\(PROJECT_CREATE_RECOVERY_KEY, JSON\.stringify\(recovery\)\)/u);
  assert.match(source, /const recovery: ProjectCreateRecovery\s*=\s*\{\s*version: 1,\s*tenantId: context\.tenantId,\s*principalId: context\.principalId,\s*request,/u);
  assert.match(source, /function restoreProjectCreateRecovery\(verifiedContext: DevProjectContext\)[\s\S]*?pending\.tenantId === verifiedContext\.tenantId[\s\S]*?pending\.principalId === verifiedContext\.principalId[\s\S]*?pending\.request\.selectedAuthorizedWorkspaceId === verifiedContext\.selectedAuthorizedWorkspaceId/u);
  assert.match(source, /if \(!hasPendingCreateRecovery\) announce\(`Connected to the local host/u);
  assert.match(source, /if \(!writeProjectCreateRecovery\(recovery\)\)[\s\S]*?No request was sent/u);
  assert.match(source, /if \(unresolvedProjectCreate\) \{[\s\S]*?No new create was sent[\s\S]*?const title = projectTitleInput\.value;/u);
  assert.match(source, /unresolvedProjectCreate = reconcilingUnknownCreate \|\| createAcknowledged \|\| \(error instanceof MediaDevProjectTimelineError/u);
  assert.match(source, /if \(!unresolvedProjectCreate\)\s*\{\s*pendingProjectCreateRecovery = null;\s*clearProjectCreateRecovery\(\);/u);
  assert.match(source, /forgetButton\.addEventListener\("click", \(\) => disconnectProject\("Disconnected\.", true\)\)/u);
  assert.match(source, /function disconnectProject\(message: string, focusLogin: boolean\): void \{[\s\S]*?lastCreateRequest = null;[\s\S]*?pendingProjectCreateRecovery[\s\S]*?retained for same-owner replay\./u);
  assert.doesNotMatch(source, /sessionStorage\.setItem\([^,]+,[^;]*(?:bearerToken|accessToken)/u);
});

test("project source metadata selector is allow-listed only as a project-scoped DEV_ONLY read", async () => {
  const client = await read("../../libs/audio-video-client/src/dev-project-timeline.ts");
  const workspace = await read("../../libs/audio-video-ui/src/screens/DevProjectTimelineWorkspaceScreen.tsx");
  const allowed = "/dev/v1/projects/local-project-1/source-artifacts/00000000-0000-4000-8000-000000000001/metadata";
  assert.equal(isAllowedDevProjectProxyRequest("GET", allowed), true);
  for (const [method, path] of [
    ["POST", allowed],
    ["DELETE", allowed],
    ["GET", `${allowed}?latest=true`],
    ["GET", `${allowed}/`],
    ["GET", "/dev/v1/projects/local-project-1/source-artifacts/foreign%2fowner/metadata"],
  ]) assert.equal(isAllowedDevProjectProxyRequest(method, path), false, `${method} ${path}`);
  assert.match(client, /getProjectSourceArtifact\(projectId: string, artifactId: string/u);
  assert.match(client, /\/dev\/v1\/projects\/\$\{encodeURIComponent\(project\)\}\/source-artifacts/u);
  assert.match(workspace, /client\.getProjectSourceArtifact\(project\.projectId, id\)/u);
});

test("authenticated storyboard authoring reaches the exact save and metadata routes through the DEV proxy", async () => {
  const workspace = await read("../../libs/audio-video-ui/src/screens/DevProjectTimelineWorkspaceScreen.tsx");
  const panel = await read("../../libs/audio-video-ui/src/screens/DevStoryboardPlanPanel.tsx");
  const client = await read("../../libs/audio-video-client/src/dev-project-timeline.ts");
  const plan = "/dev/v1/projects/local-project-1/storyboard-plans";
  const metadata = "/dev/v1/projects/local-project-1/storyboard-scene-graphs/resolve";
  assert.equal(isAllowedDevProjectProxyRequest("POST", plan), true);
  assert.equal(isAllowedDevProjectProxyRequest("POST", metadata), true);
  for (const [method, path] of [
    ["GET", plan], ["DELETE", plan], ["POST", `${plan}?replay=true`],
    ["GET", metadata], ["DELETE", metadata], ["POST", `${metadata}/`],
  ]) assert.equal(isAllowedDevProjectProxyRequest(method, path), false, `${method} ${path}`);
  assert.match(workspace, /client\.saveStoryboardPlan\s*&&\s*client\.resolveStoryboardSceneGraphs/u);
  assert.match(panel, /client\.saveStoryboardPlan\(project\.projectId, request\)/u);
  assert.match(panel, /client\.resolveStoryboardSceneGraphs\(project\.projectId, request\)/u);
  assert.match(panel, /sourceRightsDisposition:.*UNKNOWN|Source-use rights.*UNKNOWN/u);
  assert.match(panel, /renderAdmission:.*NOT_ADMITTED|Render admission.*NOT_ADMITTED/u);
  assert.match(client, /storyboard-scene-graphs\/resolve/u);
});

test("DEV_ONLY page wires exact render and review routes through a loopback, memory-only adapter", async () => {
  const source = await read("src/dev-project-timeline.ts");
  const reactMount = await read("src/dev-project-timeline-react.tsx");
  const adapter = await read("src/dev-project-outputs-client.ts");
  const panel = await read("../../libs/audio-video-ui/src/screens/DevProjectOutputsPanel.tsx")
    + await read("../../libs/audio-video-ui/src/screens/DevReviewSection.tsx");
  assert.match(source, /createDevProjectOutputsClient\(\{\s*origin, bearerToken: \(\) => client === activeClient \? accessTokenFor\(oidcSession!, sessionGeneration\) : "", principalId: activeContext\.principalId,/u);
  assert.match(reactMount, /outputs:\s*detail\.outputs/u);
  for (const route of ["/renders`", "/renders/${seg(renderId)}`", "\"/dev/v1/reviews\"", "/comments`", "/decisions`", "/assignments`", "/revoke`"]) {
    assert.ok(adapter.includes(route), `adapter must call ${route}`);
  }
  assert.match(adapter, /credentials:\s*"omit"/u);
  assert.match(adapter, /redirect:\s*"error"/u);
  assert.match(adapter, /OUTCOME_UNKNOWN/u);
  assert.doesNotMatch(adapter, /localStorage|sessionStorage|indexedDB/u);
  for (const control of ["Render exact revision", "Retry with the same request identity", "Reopen render from the host",
    "Open review case", "Add comment", "Record DEV_ONLY decision", "Re-read review case", "Assign reviewer", "Reopen known review case"]) {
    assert.ok(panel.includes(control), `missing outputs control: ${control}`);
  }
  assert.match(panel, /DEV_ONLY ACCEPT is not human approval/u);
  assert.match(panel, /establishesApproval=false/u);
  assert.match(panel, /id="render-status" role="status" aria-live="polite"/u);
  assert.match(panel, /id="review-status" role="status" aria-live="polite"/u);
  assert.doesNotMatch(panel, /deliver(ed|y) (complete|succeeded)/iu, "this panel must not claim an unreceipted delivery");
});

test("DEV_ONLY page exports a render only through the receipt-gated export lane and can resume a project by id", async () => {
  const html = await read("dev-project-timeline.html");
  const source = await read("src/dev-project-timeline.ts");
  const opener = await read("src/dev-open-project.ts");
  const adapter = await read("src/dev-project-outputs-client.ts");
  const panel = await read("../../libs/audio-video-ui/src/screens/DevProjectOutputsPanel.tsx")
    + await read("../../libs/audio-video-ui/src/screens/DevReviewSection.tsx");
  assert.ok(adapter.includes('"/dev/v1/exports"') && adapter.includes("/dev/v1/exports/${seg(requestId)}"), "adapter must call both export routes");
  for (const control of ["Export render artifact", "Check again", "Retry export with the same request identity", "Reopen known render", "Reopen known review case"]) {
    assert.ok(panel.includes(control), `missing export or reopen control: ${control}`);
  }
  assert.match(panel, /Delivered with destination receipt/u);
  assert.match(panel, /Not confirmed · no receipt/u);
  assert.match(panel, /id="export-status" role="status" aria-live="polite"/u);
  assert.match(html, /id="open-project-form"/u);
  assert.ok(html.includes("Open existing project"));
  assert.match(source, /openProjectFromOwnerScope\(openProjectIdInput\.value\)/u);
  assert.match(source, /openExistingProject\(activeClient, activeContext, projectId\);\s+if \(client !== activeClient\) return;/u);
  assert.match(opener, /\.getProject\(projectId\)/u);
  assert.match(opener, /read\.project\.tenantId !== context\.tenantId/u);
});
