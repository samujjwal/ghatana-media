import test from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { resolve } from "node:path";

const root = resolve(import.meta.dirname, "..");

test("job recovery page is DEV_ONLY and delegates owner reads to canonical UI/SDK", async () => {
  const [html, source, vite, main, canonicalRoutes, hostRoutes] = await Promise.all([
    readFile(resolve(root, "dev-job-recovery.html"), "utf8"),
    readFile(resolve(root, "src/dev-job-recovery.tsx"), "utf8"),
    readFile(resolve(root, "vite.config.mjs"), "utf8"),
    readFile(resolve(root, "src/main.ts"), "utf8"),
    readFile(resolve(root, "../../libs/audio-video-client/src/canonical-routes.ts"), "utf8"),
    readFile(resolve(root, "../../launcher/src/main/java/com/ghatana/media/launcher/MediaRouteManifest.java"), "utf8"),
  ]);
  assert.match(html, /DEV_ONLY · owner scoped/u);
  assert.match(html, /id="oidc-login" type="button" hidden/u);
  assert.match(html, /id="oidc-help" hidden/u);
  assert.doesNotMatch(html, /id="dev-token"|id="connect-form"|type="password"/u,
    "job recovery must not ask the user to paste a bearer token");
  assert.match(source, /new MediaCanonicalClient/u);
  assert.match(source, /JobRecoveryScreen/u);
  assert.match(source, /beginLogin\(oidcConfig, browserDeps\(\)\)/u);
  assert.match(source, /completeLogin\(oidcConfig, search, browserDeps\(\)\)[\s\S]*?\.then\(connectWithSession\)/u);
  assert.match(source, /getAccessToken: \(\) => accessTokenFor\(nextSession, generation\)/u);
  const tokenGuard = /const accessTokenFor = async \(session: OidcSession, generation: number\): Promise<string> => \{([\s\S]*?)\n\};/u.exec(source)?.[1];
  assert.ok(tokenGuard, "the canonical SDK uses a renewable local bearer provider");
  assert.match(tokenGuard, /await sessionRenewal\?\.refreshIfNeeded\(session\)/u,
    "the provider renews a near-expiry session before returning its bearer");
  assert.match(tokenGuard, /if \(isOidcSessionExpired\(session\)\) \{[\s\S]*?clearSession\([\s\S]*?throw new Error/u,
    "the bearer provider clears expired identity state and rejects the request");
  assert.ok(tokenGuard.indexOf("isOidcSessionExpired(session)") < tokenGuard.indexOf("return session.accessToken"),
    "expiry is checked before the bearer can be returned to the SDK");
  assert.match(source, /current\.getJob\(jobId, signal\)/u);
  assert.match(source, /sessionRenewal\?\.activate\(nextSession/u);
  assert.match(source, /renderedJobId = jobId/u);
  assert.doesNotMatch(source, /\.cancelJob\(|\.createJob\(|\/cancel/u);
  assert.match(canonicalRoutes, /getJob:\s*"\/api\/v1\/jobs\/\{jobId\}"/u);
  assert.ok(hostRoutes.includes('if ("GET".equals(method) && path.matches("^/api/v1/jobs(?:/[^/]+)?$")) return "media:job:read";'),
    "the existing host route owns job-read authorization; the page does not infer or grant it");
  assert.match(vite, /@audio-video\/client\/canonical-operations/u);
  assert.match(vite, /request\.method !== "GET"/u);
  assert.match(vite, /"\/api\/v1\/jobs"/u);
  assert.doesNotMatch(vite, /devJobRecovery:\s*resolve\(appRoot, "dev-job-recovery\.html"\)/u,
    "the DEV_ONLY page must not be part of production build inputs");
  assert.match(main, /import\.meta\.env\.DEV[\s\S]*dev-job-recovery\.html/u,
    "the Explorer navigation link must remain development-only");
});

test("job watch panel only polls the owner-scoped read, keeps the last state while the host is down and never retries or cancels", async () => {
  const [html, source] = await Promise.all([
    readFile(resolve(root, "dev-job-recovery.html"), "utf8"),
    readFile(resolve(root, "src/dev-job-recovery.tsx"), "utf8"),
  ]);
  assert.match(html, /id="watch-toggle"/u);
  assert.match(html, /aria-label="Observed job states, oldest first"/u);
  assert.match(source, /AbortSignal\.any\(\[controller\.signal, AbortSignal\.timeout\(WATCH_READ_TIMEOUT_MS\)\]\)/u);
  assert.match(source, /current\.getJob\(jobId, signal\)/u);
  assert.match(source, /Local host is unavailable\. Last observed state:/u);
  assert.match(source, /statusCode === 404/u, "a not-found read must stop watching and reveal nothing");
  assert.doesNotMatch(source, /method:\s*"(?:POST|PUT|DELETE|PATCH)"|\.cancelJob\(|\.createJob\(|\/cancel|fetch\(`\$\{origin\}\/api/u);
});
