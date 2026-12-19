import assert from "node:assert/strict";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { chromium } from "playwright";
import { createServer } from "vite";

test("virtual browser cameras switch and stop on consent or browser permission revocation", { timeout: 60_000 }, async (t) => {
  const scratch = await mkdtemp(join(tmpdir(), "media-camera-browser-"));
  t.after(() => rm(scratch, { recursive: true, force: true }));
  const root = fileURLToPath(new URL("../", import.meta.url));
  const hostModule = fileURLToPath(new URL("../../../libs/audio-video-client/dist/browser-camera-host.js", import.meta.url));
  const server = await createServer({ root, configFile: false, cacheDir: join(scratch, "vite"),
    optimizeDeps: { noDiscovery: true, include: [] },
    server: { host: "127.0.0.1", port: 0, watch: null },
    plugins: [{ name: "camera-test-page", configureServer(vite) {
      vite.middlewares.use("/camera-test", (_request, response) => {
        response.setHeader("Content-Type", "text/html");
        response.end("<!doctype html><title>Virtual camera integration</title>");
      });
    } }] });
  t.after(() => server.close());
  await server.listen();
  // The headless shell does not implement virtual camera capture on all hosts.
  const browser = await chromium.launch({ channel: "chromium", headless: true,
    executablePath: process.env.MEDIA_DEV_CHROMIUM_BINARY || undefined,
    args: ["--use-fake-device-for-media-stream=device-count=2"] });
  t.after(() => browser.close());
  const origin = `http://127.0.0.1:${server.httpServer.address().port}`;
  const context = await browser.newContext();
  await context.grantPermissions(["camera"], { origin });
  const page = await context.newPage();
  await page.goto(`${origin}/camera-test`);
  const result = await page.evaluate(async (modulePath) => {
    const { createBrowserCameraCaptureHost } = await import(modulePath);
    // Opening the virtual source makes Chromium expose both device IDs.
    const probe = await navigator.mediaDevices.getUserMedia({ video: true });
    const devices = (await navigator.mediaDevices.enumerateDevices()).filter((d) => d.kind === "videoinput");
    probe.getTracks().forEach((track) => track.stop());
    if (devices.length < 2) throw new Error("two virtual cameras are required");
    const versions = new Map(devices.slice(0, 2).map((device, index) => [device.deviceId, `camera-device-${index}@v1`]));
    const requests = devices.slice(0, 2).map((device, index) => ({ kind: "CAMERA", sourceIdentity: `camera:${device.deviceId}`,
      purposeRef: "purpose/record-scene/v3", exactRightsScope: `rights/camera-${index}/v1`,
      sourceVersionRef: versions.get(device.deviceId), secretsRef: "secrets/camera-test", frameClockRef: "clock/camera-test" }));
    let revoked = false, epoch = 0;
    const listeners = new Set();
    // This consent port is scoped to the virtual-device test only.
    const host = createBrowserCameraCaptureHost({
      sourceVersionRef: (id) => versions.get(id),
      presentationClock: (request) => ({ sourceClockRef: `clock/${request.sourceVersionRef}`,
        sourceStreamRef: `stream/${request.sourceVersionRef}`, sourceOriginRef: `origin/${request.sourceVersionRef}` }),
      consent: { async checkFresh(request, now) { return { disposition: revoked ? "REVOKED" : "GRANTED",
        sourceIdentity: request.sourceIdentity, purposeRef: request.purposeRef, exactRightsScope: request.exactRightsScope,
        sourceVersionRef: request.sourceVersionRef, allowedSignals: ["VIDEO"], selectedSignals: ["VIDEO"],
        syncPolicyRef: "sync-policy/independent-video:v1", codecProfileRef: "codec-profile/browser-jpeg:v1",
        decisionRef: "test-consent/v1", checkedAtEpochMillis: now, expiresAtEpochMillis: now + 30_000 }; },
      subscribe(_request, listener) { listeners.add(listener); return () => listeners.delete(listener); } },
      frameClock: { nowEpochMillis: Date.now, beginEpoch: () => `camera-epoch-${++epoch}`,
        readPtsNanos: () => BigInt(Math.floor(performance.now() * 1_000_000)) },
      maxSessionMillis: 30_000,
    });
    const session = await host.adapter.openSession(requests[0]);
    const first = await session.nextFrame();
    const following = await session.nextFrame();
    const image = await createImageBitmap(new Blob([first.bytes], { type: "image/jpeg" }));
    const imageSize = [image.width, image.height];
    image.close();
    const live = await host.indicator.readIndicator("camera");
    await session.switchDevice(requests[1]);
    const second = await session.nextFrame();
    const switched = await host.indicator.readIndicator("camera");
    revoked = true;
    for (const listener of [...listeners]) listener("REVOKED");
    let failure;
    try { await session.nextFrame(); } catch (error) { failure = error.code; }
    await session.close();
    const stopped = await host.indicator.readIndicator("camera");
    revoked = false;
    const permissionSession = await host.adapter.openSession(requests[0]);
    await permissionSession.nextFrame();
    window.__cameraFixture = { host, permissionSession };
    return { firstJpeg: [...first.bytes.slice(0, 3)], secondJpeg: [...second.bytes.slice(0, 3)], imageSize,
      declaredSize: [first.cameraMetadata.width, first.cameraMetadata.height],
      increasingSourcePts: first.sourcePresentationTime.disposition === "KNOWN"
        && following.sourcePresentationTime.disposition === "KNOWN"
        && BigInt(following.sourcePresentationTime.presentationTicks) > BigInt(first.sourcePresentationTime.presentationTicks),
      distinctSources: first.sourceIdentity !== second.sourceIdentity, distinctEpochs: first.epochRef !== second.epochRef,
      live, switched, stopped, failure };
  }, `/@fs${hostModule}`);
  assert.deepEqual(result.firstJpeg, [255, 216, 255]);
  assert.deepEqual(result.secondJpeg, [255, 216, 255]);
  assert.deepEqual(result.imageSize, result.declaredSize);
  assert.ok(result.increasingSourcePts);
  assert.ok(result.distinctSources && result.distinctEpochs);
  assert.equal(result.live.trackObservation.selectedTrack.readyState, "live");
  assert.equal(result.switched.trackObservation.selectedTrack.readyState, "live");
  assert.equal(result.stopped.trackObservation.status, "observed");
  assert.ok(result.stopped.trackObservation.selectedTrack === null
    || result.stopped.trackObservation.selectedTrack.readyState === "ended");
  assert.equal(result.failure, "CONSENT_REVOKED", "revocation must prevent any further frame");
  await context.clearPermissions();
  await page.waitForFunction(async () => {
    const indicator = await window.__cameraFixture.host.indicator.readIndicator("camera");
    return indicator.permission !== "GRANTED" && indicator.trackObservation.status === "observed"
      && (indicator.trackObservation.selectedTrack === null || indicator.trackObservation.selectedTrack.readyState === "ended");
  }, undefined, { timeout: 10_000 });
  const denied = await page.evaluate(async () => {
    const { permissionSession } = window.__cameraFixture;
    try { await permissionSession.nextFrame(); return false; }
    catch { return true; }
    finally { await permissionSession.close(); }
  });
  assert.equal(denied, true, "browser permission removal must prevent further frames");
});
