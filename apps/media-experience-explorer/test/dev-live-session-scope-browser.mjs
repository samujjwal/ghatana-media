import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { chromium } from "playwright";
import { createServer } from "vite";

test("live capture ignores stale sessions and reconciles a lost EOS without sending it twice", { timeout: 30_000 }, async (t) => {
  const appRoot = fileURLToPath(new URL("../", import.meta.url));
  const server = await createServer({ root: appRoot, server: { host: "127.0.0.1", port: 0, watch: null } });
  t.after(() => server.close());
  await server.listen();
  const { port } = server.httpServer.address();
  const browser = await chromium.launch({ headless: true });
  t.after(() => browser.close());
  const page = await browser.newPage();
  const pageErrors = [];
  page.on("pageerror", (error) => pageErrors.push(error.message));

  // Let a delivered response reach the app even if its original connection was cancelled.
  await page.addInitScript(() => {
    const originalFetch = window.fetch.bind(window);
    window.fetch = async (input, init) => {
      const endpoint = String(input);
      const marker = endpoint.endsWith("/dev/v1/live-sessions/status") ? "oldStatusConsumed"
        : endpoint.endsWith("/dev/v1/live-sessions") ? "oldOpenConsumed" : null;
      const authorization = new Headers(init?.headers).get("Authorization");
      if (!marker || authorization !== (marker === "oldStatusConsumed" ? "Bearer old-validation" : "Bearer old-session")) {
        return originalFetch(input, init);
      }
      const response = await originalFetch(input, { ...init, signal: undefined });
      const originalJson = response.json.bind(response);
      response.json = async () => {
        const payload = await originalJson();
        setTimeout(() => { document.body.dataset[marker] = "true"; }, 0);
        return payload;
      };
      return response;
    };
  });

  const oldStatusStarted = Promise.withResolvers();
  const releaseOldStatus = Promise.withResolvers();
  const oldOpenStarted = Promise.withResolvers();
  const releaseOldOpen = Promise.withResolvers();
  const oldId = "ls-" + "a".repeat(24);
  const newId = "ls-" + "b".repeat(24);
  const badAckId = "ls-" + "c".repeat(24);
  const sessionById = new Map();
  const requests = [];
  const frames = [];
  const eosRequests = [];
  const content = new Map();
  const digest = (bytes) => createHash("sha256").update(bytes).digest("hex");
  let firstAudioRead = true;
  await page.route("**/dev/v1/**", async (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname;
    const authorization = request.headers().authorization;
    requests.push({ path, authorization });
    if (path === "/dev/v1/live-sessions/status") {
      if (authorization === "Bearer old-validation") {
        oldStatusStarted.resolve();
        await releaseOldStatus.promise;
      }
      const maxLease = authorization === "Bearer old-validation" ? 7 : 300;
      await route.fulfill({ json: { scope: "DEV_ONLY", limits: { samplesPerFrame: [960, 960], leaseSeconds: [1, maxLease] } } });
      return;
    }
    if (path === "/dev/v1/live-sessions") {
      const body = request.postDataJSON();
      const isOld = authorization === "Bearer old-session";
      const sessionId = isOld ? oldId : authorization === "Bearer bad-ack" ? badAckId : newId;
      const session = {
        schema: "media.dev.live-session.v1", scope: "DEV_ONLY", state: "OPEN", sessionId, consent: body.consent,
        format: { ...body.format, startPtsSamples: body.startPtsSamples, leaseSeconds: body.leaseSeconds },
        ackedThroughSequence: -1, nextExpectedSequence: 0, leaseMillisRemaining: body.leaseSeconds * 1000,
        leaseExpiresAt: new Date(Date.now() + body.leaseSeconds * 1000).toISOString(),
        bufferedFrames: 0, duplicateFrames: 0, framesStored: 0, bytesStored: 0,
      };
      sessionById.set(sessionId, session);
      if (isOld) {
        oldOpenStarted.resolve();
        await releaseOldOpen.promise;
      }
      await route.fulfill({ status: 201, json: session });
      return;
    }
    const contentMatch = /^\/dev\/v1\/artifacts\/([^/]+)\/content$/u.exec(path);
    if (contentMatch) {
      const output = content.get(contentMatch[1]);
      assert.ok(output);
      assert.equal(authorization, "Bearer new-session");
      assert.equal(new URL(request.url()).searchParams.get("versionId"), output.artifactVersionId);
      assert.equal(request.headers()["if-match"], `sha256:${output.sha256}`);
      if (contentMatch[1] === "recovered-wav" && firstAudioRead) {
        firstAudioRead = false;
        await route.abort("failed");
      } else {
        await route.fulfill({ contentType: output.contentType, body: output.bytes });
      }
      return;
    }
    const match = /^\/dev\/v1\/live-sessions\/(ls-[a-f0-9]+)(?:\/(frames|eos))?$/u.exec(path);
    const session = match && sessionById.get(match[1]);
    if (session && match[2] === "frames") {
      const batch = request.postDataBuffer();
      if (session.sessionId === badAckId) {
        assert.equal(authorization, "Bearer bad-ack");
        assert.ok(batch.length >= 24 + 960 * 2);
        await route.fulfill({ json: { session: { ...session, ackedThroughSequence: 0,
          nextExpectedSequence: 1, framesStored: 1, bytesStored: 0 } } });
        return;
      }
      for (let offset = 0; offset < batch.length; offset += 24 + 960 * 2) {
        const sequence = Number(batch.readBigUInt64BE(offset));
        assert.equal(sequence, frames.length);
        const samples = batch.subarray(offset + 24, offset + 24 + 960 * 2);
        frames.push({ sequence, ptsSamples: Number(batch.readBigUInt64BE(offset + 8)),
          samples, crc32: batch.readUInt32BE(offset + 20) });
      }
      session.ackedThroughSequence = frames.length - 1;
      session.nextExpectedSequence = frames.length;
      session.framesStored = frames.length;
      session.bytesStored = frames.length * 960 * 2;
      await route.fulfill({ json: { session } });
    } else if (session && match[2] === "eos") {
      const { finalSequence } = request.postDataJSON();
      eosRequests.push({ finalSequence, authorization });
      assert.equal(finalSequence, session.ackedThroughSequence);
      assert.ok(finalSequence >= 0);
      const pcm = Buffer.concat(frames.map((frame) => frame.samples));
      const pcmSha256 = digest(pcm);
      const header = Buffer.from(
        "524946460000000057415645666d7420100000000100010080bb000000770100020010006461746100000000", "hex");
      header.writeUInt32LE(pcm.length + 36, 4);
      header.writeUInt32LE(pcm.length, 40);
      const wav = Buffer.concat([header, pcm]);
      const index = Buffer.from(JSON.stringify({
        schema: "media.dev.live-pts-index.v1", scope: "DEV_ONLY", sessionId: newId,
        pcmSha256, wavSha256: digest(wav), timebase: { numerator: 1, denominator: 48000 },
        frameCount: frames.length, startPtsSamples: 0,
        frames: frames.map(({ sequence, ptsSamples, crc32 }) => ({ sequence, ptsSamples, crc32, samples: 960 })),
      }));
      const outputRef = (artifactId, contentType, bytes) => {
        const ref = { artifactId, artifactVersionId: `${artifactId}-version`, contentType,
          sizeBytes: bytes.length, sha256: digest(bytes) };
        content.set(artifactId, { ...ref, bytes });
        return ref;
      };
      Object.assign(session, { state: "COMPLETED", finalSequence, outputs: {
        wav: outputRef("recovered-wav", "audio/wav", wav),
        ptsIndex: outputRef("recovered-index", "application/json", index),
        pcmSha256, frameCount: frames.length,
      } });
      // The simulated owner committed; the browser never received this EOS response.
      await route.abort("failed");
    } else if (session) {
      await route.fulfill({ json: session });
    } else {
      await route.fulfill({ status: 404, json: {} });
    }
  });

  try {
    await page.goto(`http://127.0.0.1:${port}/dev-live-session.html`);
    const token = page.getByLabel("Short-lived DEV_ONLY bearer token");
    const connect = page.getByRole("button", { name: "Connect", exact: true });
    const status = page.locator("#connection-status");
    const start = page.getByRole("button", { name: "Start live capture", exact: true });
    await token.fill("old-validation");
    await connect.click();
    await oldStatusStarted.promise;
    await page.locator("#disconnect").click();
    await status.filter({ hasText: "Disconnected" }).waitFor();
    assert.equal(await start.isVisible(), false);

    await token.fill("old-session");
    await connect.click();
    await start.waitFor();
    await page.locator("#live-consent-id").fill("old-consent");
    await page.locator("#live-consent-version").fill("old-version");
    await start.click();
    await oldOpenStarted.promise;
    await page.locator("#disconnect").click();
    await status.filter({ hasText: "Disconnected" }).waitFor();

    await token.fill("new-session");
    await connect.click();
    await start.waitFor();
    await page.locator("#live-consent-id").fill("new-consent");
    await page.locator("#live-consent-version").fill("new-version");
    await start.click();
    await page.locator("[data-session-id]").filter({ hasText: newId }).waitFor();
    await page.waitForResponse(`**/dev/v1/live-sessions/${newId}/frames`);
    releaseOldStatus.resolve();
    releaseOldOpen.resolve();
    await page.locator("body[data-old-status-consumed=true][data-old-open-consumed=true]").waitFor();
    await page.waitForResponse(`**/dev/v1/live-sessions/${newId}/frames`);
    assert.equal(await page.locator("[data-session-id]").textContent(), newId);
    assert.match(await status.textContent(), /lease up to 300 s/u);
    assert.ok(requests.some(({ path }) => path.endsWith(`/${newId}/frames`)));
    assert.ok(requests.filter(({ path }) => path.endsWith(`/${newId}/frames`))
      .every(({ authorization }) => authorization === "Bearer new-session"));
    assert.ok(requests.every(({ path }) => !path.includes(oldId)));

    const stop = page.getByRole("button", { name: "Stop and store", exact: true });
    await stop.click();
    await page.locator('#live-failure[data-failure-code="OUTCOME_UNKNOWN"]').waitFor();
    assert.equal(eosRequests.length, 1);
    const reconciliation = page.waitForResponse(`**/dev/v1/live-sessions/${newId}`);
    await stop.click();
    assert.equal((await reconciliation).status(), 200);
    await page.locator('#live-failure[data-failure-code="TRANSPORT_ERROR"]').waitFor();
    assert.equal(await start.isDisabled(), true, "an interrupted output read must not start a new capture");
    assert.equal(eosRequests.length, 1);
    const outputRetry = page.waitForResponse(`**/dev/v1/live-sessions/${newId}`);
    await stop.click();
    assert.equal((await outputRetry).status(), 200);
    await page.locator("#live-status").filter({ hasText: "Stored. The stored audio equals what this page sent." }).waitFor();
    assert.deepEqual(eosRequests, [{ finalSequence: frames.length - 1, authorization: "Bearer new-session" }]);
    assert.equal(requests.filter(({ path }) => path.includes("/artifacts/")).length, 4);
    await page.locator("#disconnect").click();
    await status.filter({ hasText: "Disconnected" }).waitFor();
    await token.fill("bad-ack");
    await connect.click();
    await start.waitFor();
    await page.locator("#live-consent-id").fill("bad-ack-consent");
    await page.locator("#live-consent-version").fill("bad-ack-version");
    await start.click();
    await page.locator('#live-failure[data-failure-code="SESSION_READBACK_MISMATCH"]').waitFor();
    assert.equal(await page.locator("[data-session-id]").textContent(), badAckId);
    assert.equal(await page.locator("[data-acked]").textContent(), "-1");
    assert.equal(await stop.isDisabled(), true);
    assert.equal(requests.filter(({ path }) => path.endsWith(`/${badAckId}/frames`)).length, 1);
    assert.equal(eosRequests.length, 1, "the contradictory ACK never leads to EOS");
    assert.deepEqual(pageErrors, []);
  } finally {
    releaseOldStatus.resolve();
    releaseOldOpen.resolve();
  }
});
