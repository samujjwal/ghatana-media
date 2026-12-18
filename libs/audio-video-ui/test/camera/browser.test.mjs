// Exercise Chrome's synthetic device through the real permission, getUserMedia, JPEG and PTS paths.
// This checks browser integration only. It cannot qualify hardware, rights or a device clock.
import assert from "node:assert/strict";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { chromium } from "playwright";
import { build } from "vite";

// The standalone headless shell can report camera permission yet reject getUserMedia.
// Use full Chromium in headless mode, retaining any explicitly selected local executable.
function launchCameraBrowser(count) {
  const executablePath = process.env.CHROMIUM_EXECUTABLE_PATH;
  return chromium.launch({
    ...(executablePath ? { executablePath } : { channel: "chromium" }),
    headless: true,
    args: [`--use-fake-device-for-media-stream=device-count=${count}`],
  });
}

test("camera frames decode independently, advance on the presented timeline and stop on close", async () => {
  const entry = fileURLToPath(new URL("../../../audio-video-client/src/browser-camera-host.ts", import.meta.url));
  const result = await build({
    configFile: false,
    logLevel: "error",
    build: { write: false, lib: { entry, name: "MediaCapture", formats: ["iife"] } },
  });
  const browser = await launchCameraBrowser(1);
  try {
    const context = await browser.newContext({ permissions: ["camera"] });
    await context.route("https://camera.test/**", route => route.fulfill({
      contentType: "text/html", body: "<!doctype html>",
    }));
    const page = await context.newPage();
    await page.goto("https://camera.test/");
    await page.addScriptTag({ content: result[0].output[0].code });
    await page.exposeFunction("withdrawCameraPermission", () => context.clearPermissions());
    const { frames, indicator, active, withdrawn, refusal } = await page.evaluate(async () => {
      const device = (await navigator.mediaDevices.enumerateDevices()).find(d => d.kind === "videoinput");
      const request = {
        kind: "CAMERA", sourceIdentity: "camera:" + device.deviceId, purposeRef: "purpose/record/v1",
        exactRightsScope: "rights/device-A/v1", sourceVersionRef: "device-A@rev-4",
        secretsRef: "secrets/session", frameClockRef: "clock/host",
      };
      const host = MediaCapture.createBrowserCameraCaptureHost({
        sourceVersionRef: id => id === device.deviceId ? request.sourceVersionRef : undefined,
        presentationClock: () => ({
          sourceClockRef: "clock@1", sourceOriginRef: "origin@1", sourceStreamRef: "stream@1",
        }),
        frameClock: {
          nowEpochMillis: () => Date.now(), beginEpoch: () => "epoch-1",
          readPtsNanos: () => BigInt(Math.round(performance.now() * 1000000)),
        },
        consent: {
          async checkFresh(r) {
            return {
              ...r, disposition: "GRANTED", allowedSignals: ["VIDEO"], selectedSignals: ["VIDEO"],
              syncPolicyRef: "sync-policy/independent-video:v1", codecProfileRef: "codec-profile/browser-jpeg:v1",
              decisionRef: "decision/v1", checkedAtEpochMillis: Date.now(), expiresAtEpochMillis: Date.now() + 10000,
            };
          },
          subscribe: () => () => {},
        },
      });
      const session = await host.adapter.openSession(request);
      const frames = [];
      try {
        for (let i = 0; i < 3; i++) {
          const frame = await session.nextFrame();
          const decoded = await createImageBitmap(new Blob([frame.bytes], { type: "image/jpeg" }));
          frames.push([decoded.width, decoded.height, frame.sourcePresentationTime.presentationTicks]);
          decoded.close();
        }
      } finally {
        await session.close();
      }
      const indicator = await host.indicator.readIndicator("camera");
      const second = await host.adapter.openSession(request);
      try {
        const active = await host.indicator.readIndicator("camera");
        await window.withdrawCameraPermission();
        const deadline = performance.now() + 3000;
        let withdrawn;
        do {
          withdrawn = await host.indicator.readIndicator("camera");
          if (withdrawn.permission !== "GRANTED" && withdrawn.trackObservation.streamClosed) break;
          await new Promise(resolve => setTimeout(resolve, 20));
        } while (performance.now() < deadline);
        const refusal = await second.nextFrame().then(() => "FRAME_RELEASED", error => error.code);
        return { frames, indicator, active, withdrawn, refusal };
      } finally {
        await second.close();
      }
    });
    assert.equal(frames.length, 3);
    frames.forEach(([width, height, ticks], i) => {
      assert.ok(width > 0 && height > 0);
      assert.ok(i === 0 || BigInt(ticks) > BigInt(frames[i - 1][2]));
    });
    assert.equal(indicator.trackObservation.selectedTrack.readyState, "ended");
    assert.equal(indicator.trackObservation.streamClosed, true);
    assert.equal(active.permission, "GRANTED");
    assert.equal(active.trackObservation.selectedTrack.readyState, "live");
    assert.ok(["DENIED", "UNKNOWN"].includes(withdrawn.permission));
    assert.equal(withdrawn.trackObservation.selectedTrack.readyState, "ended");
    assert.equal(withdrawn.trackObservation.streamClosed, true);
    assert.ok(["PERMISSION_DENIED", "PERMISSION_UNKNOWN"].includes(refusal), refusal);
  } finally {
    await browser.close();
  }
});

test("synthetic browser cameras switch and discard an in-flight frame on Media consent revocation", async () => {
  const entry = fileURLToPath(new URL("../../../audio-video-client/src/browser-camera-host.ts", import.meta.url));
  const result = await build({
    configFile: false, logLevel: "error",
    build: { write: false, lib: { entry, name: "MediaCapture", formats: ["iife"] } },
  });
  const browser = await launchCameraBrowser(2);
  try {
    const context = await browser.newContext({ permissions: ["camera"] });
    await context.route("https://camera.test/**", route => route.fulfill({
      contentType: "text/html", body: "<!doctype html>",
    }));
    const page = await context.newPage();
    await page.goto("https://camera.test/");
    await page.addScriptTag({ content: result[0].output[0].code });
    const observed = await page.evaluate(async () => {
      const devices = (await navigator.mediaDevices.enumerateDevices()).filter(d => d.kind === "videoinput");
      if (devices.length < 2) throw new Error("two synthetic browser cameras are required");
      const versions = new Map(devices.slice(0, 2).map((d, i) => [d.deviceId, `synthetic-camera-${i}@1`]));
      const requests = devices.slice(0, 2).map((d, i) => ({
        kind: "CAMERA", sourceIdentity: `camera:${d.deviceId}`, sourceVersionRef: versions.get(d.deviceId),
        purposeRef: "test/record", exactRightsScope: `test/synthetic-camera-${i}`,
        secretsRef: "test/session", frameClockRef: "test/host-clock",
      }));
      const streams = [];
      const listeners = new Set();
      let disposition = "GRANTED", epoch = 0, gate;
      const armGate = () => {
        let entered, release;
        const reached = new Promise(resolve => { entered = resolve; });
        const resume = new Promise(resolve => { release = resolve; });
        gate = { count: 0, entered, resume };
        return { reached, release };
      };
      const bounded = promise => {
        let timer;
        return Promise.race([promise, new Promise((_, reject) => {
          timer = setTimeout(() => reject(new Error("frame consent checkpoint timed out")), 10000);
        })]).finally(() => clearTimeout(timer));
      };
      const host = MediaCapture.createBrowserCameraCaptureHost({
        // Instrument the real getUserMedia result to verify every opened track is stopped.
        browser: { mediaDevices: { async getUserMedia(constraints) {
          const stream = await navigator.mediaDevices.getUserMedia(constraints);
          streams.push(stream);
          return stream;
        } } },
        sourceVersionRef: id => versions.get(id),
        presentationClock: r => ({ sourceClockRef: `clock/${r.sourceVersionRef}`,
          sourceOriginRef: `origin/${r.sourceVersionRef}`, sourceStreamRef: `stream/${r.sourceVersionRef}` }),
        frameClock: { nowEpochMillis: () => Date.now(), beginEpoch: () => `test-epoch-${++epoch}`,
          readPtsNanos: () => BigInt(Math.round(performance.now() * 1000000)) },
        consent: {
          async checkFresh(r) {
            // The second check is after a real JPEG frame was read, before publication.
            if (gate && ++gate.count === 2) {
              const current = gate; gate = undefined; current.entered(); await current.resume;
            }
            return { ...r, disposition, allowedSignals: ["VIDEO"], selectedSignals: ["VIDEO"],
              syncPolicyRef: "sync-policy/independent-video:v1", codecProfileRef: "codec-profile/browser-jpeg:v1",
              decisionRef: "test/synthetic-consent", checkedAtEpochMillis: Date.now(), expiresAtEpochMillis: Date.now() + 30000 };
          },
          subscribe(_r, listener) { listeners.add(listener); return () => listeners.delete(listener); },
        },
      });
      const outcome = promise => promise.then(() => "FRAME_RELEASED", error => error.code);
      // stop() does not emit an ended event. Lose the actual track between JPEG
      // encoding and publication, then require a fresh session before recovery.
      const lost = await host.adapter.openSession(requests[0]);
      const lossGate = armGate();
      let loss, afterLoss;
      try {
        const pending = outcome(lost.nextFrame());
        await bounded(lossGate.reached);
        streams[0].getVideoTracks()[0].stop();
        lossGate.release();
        loss = await bounded(pending);
        afterLoss = await host.indicator.readIndicator("camera");
      } finally {
        lossGate.release();
        await lost.close();
      }
      const session = await host.adapter.openSession(requests[0]);
      const observeFrame = async () => {
        const frame = await session.nextFrame();
        const image = await createImageBitmap(new Blob([frame.bytes], { type: "image/jpeg" }));
        const value = { width: image.width, height: image.height, source: frame.sourceIdentity,
          epoch: frame.epochRef, ticks: frame.sourcePresentationTime.presentationTicks };
        image.close(); return value;
      };
      try {
        const first = [await observeFrame(), await observeFrame()];
        const switchingGate = armGate();
        const oldRead = outcome(session.nextFrame());
        await bounded(switchingGate.reached);
        await session.switchDevice(requests[1]);
        switchingGate.release();
        const switchedRead = await oldRead;
        const oldTracks = streams[1].getTracks().map(t => t.readyState);
        const second = [await observeFrame(), await observeFrame()];
        const revokeGate = armGate();
        const revokedRead = outcome(session.nextFrame());
        await bounded(revokeGate.reached);
        disposition = "REVOKED";
        for (const listener of [...listeners]) listener("REVOKED");
        revokeGate.release();
        const revoked = await revokedRead;
        await session.close();
        const allTracks = streams.flatMap(stream => stream.getTracks().map(t => t.readyState));
        return { loss, afterLoss, first, second, switchedRead, revoked, oldTracks, allTracks, requests, listeners: listeners.size };
      } finally {
        await session.close();
      }
    });
    for (const [frames, request] of [[observed.first, observed.requests[0]], [observed.second, observed.requests[1]]]) {
      assert.equal(frames.length, 2);
      assert.ok(frames.every(f => f.width > 0 && f.height > 0 && f.source === request.sourceIdentity));
      assert.equal(frames[0].epoch, frames[1].epoch);
      assert.ok(BigInt(frames[1].ticks) > BigInt(frames[0].ticks));
    }
    assert.equal(observed.loss, "DEVICE_UNAVAILABLE");
    assert.equal(observed.afterLoss.trackObservation.streamClosed, true);
    assert.equal(observed.afterLoss.trackObservation.selectedTrack.readyState, "ended");
    assert.notEqual(observed.first[0].epoch, observed.second[0].epoch);
    assert.notEqual(observed.first[0].source, observed.second[0].source);
    assert.equal(observed.switchedRead, "DEVICE_SWITCHED");
    assert.equal(observed.revoked, "CONSENT_REVOKED");
    assert.deepEqual(observed.oldTracks, ["ended"]);
    assert.deepEqual(observed.allTracks, ["ended", "ended", "ended"]);
    assert.equal(observed.listeners, 0);
  } finally {
    await browser.close();
  }
});
