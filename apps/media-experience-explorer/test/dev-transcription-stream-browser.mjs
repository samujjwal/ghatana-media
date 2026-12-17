// Hosted DEV_ONLY caption workspace integration. The HTTP fixture proves UI wiring and recovery only.
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { createServer as httpServer } from "node:http";
import { createServer as viteServer } from "vite";
import { chromium } from "playwright";
import { fileURLToPath } from "node:url";
import { installTestOidc, signInWithConfiguredOidc, testOidcEnvironment } from "./oidc-browser-fixture.mjs";

const sha = bytes => createHash("sha256").update(bytes).digest("hex");
const source = { artifactId: "audio-1", artifactVersionId: "av1_audio_1", language: "en" };
const stream = { streamId: "stream-1", connectionToken: "opaque-session-token" };
const transcript = Buffer.from(JSON.stringify({ schema: "media.dev.speech-transcript.v1", language: "en", text: "Hello world" }));
const vtt = Buffer.from("WEBVTT\n\n00:00:00.000 --> 00:00:01.000\nHello world\n");
const wav = Buffer.from("fixture audio bytes");
const caption = {
  scope: "DEV_ONLY", schema: "media.dev.caption-version.v1", captionId: "caption-1",
  artifact: { artifactId: "caption-1", artifactVersionId: "av1_caption_1", sha256: sha(vtt), contentType: "text/vtt", sizeBytes: vtt.length },
  kind: "LOCAL_STT_WEBVTT_UNREVIEWED", cues: [{ startMillis: 0, endMillis: 1000, text: "Hello world" }],
  lineage: { source: { ...source, sha256: sha(wav), contentType: "audio/wav" },
    transcript: { artifactId: "transcript-1", artifactVersionId: "av1_transcript_1", sha256: sha(transcript) },
    transcriptArtifactId: "transcript-1" }, review: { establishesApproval: false },
};
const calls = [];
let attempts = 0;
const json = (response, value, status = 200) => { response.writeHead(status, { "Content-Type": "application/json" }); response.end(JSON.stringify(value)); };
const host = httpServer(async (request, response) => {
  if (request.headers.authorization !== "Bearer browser-test-token") return json(response, { error: { code: "DENIED" } }, 403);
  const url = new URL(request.url, "http://localhost");
  let body = "";
  for await (const chunk of request) body += chunk;
  calls.push({ method: request.method, path: url.pathname, body });
  if (url.pathname === "/dev/v1/context") return json(response, { scope: "DEV_ONLY", principalId: "owner-1" });
  if (url.pathname === "/dev/v1/speech/transcriptions/stream/open") {
    if (JSON.parse(body).artifactId === "audio-unknown") return json(response, { error: { code: "UNAVAILABLE" } }, 503);
    assert.deepEqual(JSON.parse(body), source);
    return json(response, { scope: "DEV_ONLY", ...stream, sourceRef: "artifact:audio-1@av1_audio_1", clockDomainRef: "pcm-16000" }, 201);
  }
  if (url.pathname === "/dev/v1/speech/transcriptions/stream") {
    assert.deepEqual(JSON.parse(body), { ...source, ...stream });
    response.writeHead(200, { "Content-Type": "application/x-ndjson" });
    const events = ++attempts === 1
      ? [{ event: "ack", scope: "DEV_ONLY", sequence: 0 }, { event: "error", code: "STREAM_OUTCOME_UNCONFIRMED", status: 503 }]
      : [{ event: "ack", scope: "DEV_ONLY", sequence: 1 }, { event: "partial", scope: "DEV_ONLY", sequence: 1, text: "Hello" },
        { event: "final", scope: "DEV_ONLY", text: "Hello world", transcriptArtifactId: "transcript-1", transcriptVersionId: "av1_transcript_1",
          captionArtifactId: "caption-1", captionVersionId: "av1_caption_1" }];
    return response.end(events.map(event => JSON.stringify(event) + "\n").join(""));
  }
  if (url.pathname === "/dev/v1/captions/caption-1") return json(response, caption);
  const match = /^\/dev\/v1\/artifacts\/([^/]+)\/content$/u.exec(url.pathname);
  if (match) {
    const entries = { "audio-1": [wav, "audio/wav", "av1_audio_1"], "caption-1": [vtt, "text/vtt", "av1_caption_1"],
      "transcript-1": [transcript, "application/json", "av1_transcript_1"] };
    const entry = entries[match[1]];
    if (!entry || url.searchParams.get("versionId") !== entry[2] || request.headers["if-match"] !== "sha256:" + sha(entry[0]))
      return json(response, { error: { code: "VERSION_MISMATCH" } }, 412);
    response.writeHead(200, { "Content-Type": entry[1], "Content-Length": entry[0].length }); return response.end(entry[0]);
  }
  return json(response, { error: { code: "NOT_FOUND" } }, 404);
});
const listen = server => new Promise((resolve, reject) => server.once("error", reject).listen(0, "127.0.0.1", () => resolve(server.address().port)));
const close = server => new Promise(resolve => server.close(resolve));
const hostPort = await listen(host);
const reservation = httpServer();
const port = await listen(reservation);
await close(reservation);
Object.assign(process.env, { MEDIA_DEV_PROJECT_TIMELINE_PROXY_PORT: String(hostPort), ...testOidcEnvironment(port) });
let vite, browser;
try {
  vite = await viteServer({ configFile: fileURLToPath(new URL("../vite.config.mjs", import.meta.url)),
    server: { host: "127.0.0.1", port, strictPort: true }, logLevel: "silent" });
  await vite.listen();
  browser = await chromium.launch({ headless: true, ...(process.env.MEDIA_DEV_CHROMIUM_EXECUTABLE ? { executablePath: process.env.MEDIA_DEV_CHROMIUM_EXECUTABLE } : {}) });
  const page = await browser.newPage();
  await installTestOidc(page, port, "browser-test-token");
  await page.goto(`http://127.0.0.1:${port}/dev-caption-correction.html`);
  await signInWithConfiguredOidc(page);
  await page.getByLabel("Audio artifact id").fill("audio-unknown");
  await page.getByLabel("Exact audio version id").fill(source.artifactVersionId);
  await page.getByRole("button", { name: "Open and transcribe" }).click();
  await page.getByText(/Stream opening was not confirmed/u).waitFor();
  assert.equal(await page.getByRole("button", { name: "Open and transcribe" }).count(), 0);
  await page.getByRole("button", { name: "Clear local stream reference" }).click();
  await page.getByLabel("Audio artifact id").fill(source.artifactId);
  await page.getByLabel("Exact audio version id").fill(source.artifactVersionId);
  await page.getByRole("button", { name: "Open and transcribe" }).click();
  await page.getByText(/Stream outcome unconfirmed/u).waitFor();
  await page.getByRole("button", { name: "Resume same stream" }).click();
  await page.getByText(/Exact caption caption-1 verified by readback/u).waitFor();
  await page.getByText(/Opened machine caption/u).waitFor();
  assert.equal(calls.filter(call => call.path.endsWith("/stream/open") && JSON.parse(call.body).artifactId === source.artifactId).length, 1);
  assert.equal(calls.filter(call => call.path.endsWith("/stream")).length, 2);
  assert.ok(calls.some(call => call.path.includes("/transcript-1/content")));
  const stored = await page.evaluate(() => JSON.stringify({ ...localStorage, ...sessionStorage }));
  assert.ok(!stored.includes(stream.connectionToken));
  console.log("Hosted transcription stream recovery and exact caption readback passed (fixture host).");
} finally {
  await browser?.close();
  await vite?.close();
  await close(host);
}
