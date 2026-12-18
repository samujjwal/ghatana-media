// Local hardware smoke only. This does not establish Media consent or source rights.
// Frames and audio are never saved, uploaded or printed.
import assert from "node:assert/strict";
import { test } from "node:test";
import { chromium } from "playwright";
import { build } from "vite";
import { fileURLToPath } from "node:url";

test("local browser opens and stops camera and microphone tracks", { timeout: 45000 }, async () => {
  assert.equal(process.env.MEDIA_PHYSICAL_CAPTURE, "1", "explicit local capture authorization is required");
  const executablePath = process.env.CHROMIUM_EXECUTABLE_PATH;
  const browser = await chromium.launch(executablePath
    ? { executablePath, headless: true }
    : { channel: "chromium", headless: true });
  try {
    const context = await browser.newContext({ permissions: ["camera", "microphone"] });
    await context.route("**/*", route => {
      if (route.request().url() === "http://localhost:41789/") {
        return route.fulfill({ contentType: "text/html", body: "<!doctype html><title>Local capture check</title>" });
      }
      return route.abort();
    });
    const page = await context.newPage();
    await page.goto("http://localhost:41789/");
    const result = await page.evaluate(async () => {
      const bounded = promise => {
        let timer;
        return Promise.race([promise, new Promise((_, reject) => {
          timer = setTimeout(() => reject(new Error("capture timed out")), 8000);
        })]).finally(() => clearTimeout(timer));
      };
      let camera, microphone, video;
      try {
        camera = await bounded(navigator.mediaDevices.getUserMedia({ audio: false, video: true }));
        const cameraTrack = camera.getVideoTracks()[0];
        video = document.createElement("video");
        video.muted = true;
        video.srcObject = camera;
        document.body.append(video);
        await bounded(video.play());
        const times = [];
        for (let i = 0; i < 3; i++) {
          times.push(await bounded(new Promise(resolve => {
            video.requestVideoFrameCallback((_now, metadata) => resolve(metadata.mediaTime));
          })));
        }
        cameraTrack.stop();
        microphone = await bounded(navigator.mediaDevices.getUserMedia({ audio: true, video: false }));
        const audioTrack = microphone.getAudioTracks()[0];
        const audioSettings = audioTrack.getSettings();
        const audioLive = audioTrack.readyState === "live";
        audioTrack.stop();
        return {
          width: video.videoWidth, height: video.videoHeight,
          monotonic: times.every((time, i) => i === 0 || time > times[i - 1]),
          cameraStopped: cameraTrack.readyState === "ended",
          audioLive, audioStopped: audioTrack.readyState === "ended",
          sampleRate: audioSettings.sampleRate, channels: audioSettings.channelCount,
        };
      } finally {
        camera?.getTracks().forEach(track => track.stop());
        microphone?.getTracks().forEach(track => track.stop());
        if (video) { video.srcObject = null; video.remove(); }
      }
    });
    assert.ok(result.width > 0 && result.height > 0);
    assert.equal(result.monotonic, true);
    assert.equal(result.cameraStopped, true);
    assert.equal(result.audioLive, true);
    assert.equal(result.audioStopped, true);
    assert.ok(result.sampleRate > 0 && result.channels > 0);
    await context.clearPermissions();
    await context.close();
  } finally {
    await browser.close();
  }
});

// Exercise the real browser adapter and device with an in-memory consent test
// double. No Media grant is issued and this is not consent qualification.
test("physical camera adapter discards an in-flight frame on consent revocation", { timeout: 45000 }, async () => {
  assert.equal(process.env.MEDIA_PHYSICAL_CAPTURE, "1", "explicit local capture authorization is required");
  const entry = fileURLToPath(new URL("../../../audio-video-client/src/browser-camera-host.ts", import.meta.url));
  const bundle = await build({
    configFile: false, logLevel: "error",
    build: { write: false, lib: { entry, name: "MediaCapture", formats: ["iife"] } },
  });
  const executablePath = process.env.CHROMIUM_EXECUTABLE_PATH;
  const browser = await chromium.launch(executablePath
    ? { executablePath, headless: true }
    : { channel: "chromium", headless: true });
  try {
    const context = await browser.newContext({ permissions: ["camera"] });
    await context.route("**/*", route => route.request().url() === "http://localhost:41789/"
      ? route.fulfill({ contentType: "text/html", body: "<!doctype html><title>Local capture check</title>" })
      : route.abort());
    const page = await context.newPage();
    await page.goto("http://localhost:41789/");
    await page.addScriptTag({ content: bundle[0].output[0].code });
    const result = await page.evaluate(async () => {
      const device = (await navigator.mediaDevices.enumerateDevices()).find(d => d.kind === "videoinput");
      if (!device) throw new Error("No local camera available");
      const request = { kind: "CAMERA", sourceIdentity: "camera:" + device.deviceId,
        sourceVersionRef: "local-test-camera@1", purposeRef: "test/capture",
        exactRightsScope: "test/local-camera", secretsRef: "test/session", frameClockRef: "test/clock" };
      const streams = [], listeners = new Set();
      let disposition = "GRANTED", gate;
      const bounded = promise => {
        let timer;
        return Promise.race([promise, new Promise((_, reject) => {
          timer = setTimeout(() => reject(new Error("capture checkpoint timed out")), 8000);
        })]).finally(() => clearTimeout(timer));
      };
      const host = MediaCapture.createBrowserCameraCaptureHost({
        browser: { mediaDevices: { async getUserMedia(constraints) {
          const stream = await navigator.mediaDevices.getUserMedia(constraints);
          streams.push(stream);
          return stream;
        } } },
        sourceVersionRef: id => id === device.deviceId ? request.sourceVersionRef : undefined,
        presentationClock: () => ({ sourceClockRef: "test/clock", sourceOriginRef: "test/origin",
          sourceStreamRef: "test/stream" }),
        frameClock: { nowEpochMillis: () => Date.now(), beginEpoch: () => "test/epoch",
          readPtsNanos: () => BigInt(Math.round(performance.now() * 1000000)) },
        consent: {
          async checkFresh(r) {
            if (gate && ++gate.count === 2) {
              const current = gate; gate = undefined; current.entered(); await current.resume;
            }
            return { ...r, disposition, allowedSignals: ["VIDEO"], selectedSignals: ["VIDEO"],
              syncPolicyRef: "sync-policy/independent-video:v1", codecProfileRef: "codec-profile/browser-jpeg:v1",
              decisionRef: "test/consent",
              checkedAtEpochMillis: Date.now(), expiresAtEpochMillis: Date.now() + 30000 };
          },
          subscribe(_r, listener) { listeners.add(listener); return () => listeners.delete(listener); },
        },
      });
      const session = await host.adapter.openSession(request);
      try {
        const ticks = [];
        for (let i = 0; i < 2; i++) {
          const frame = await bounded(session.nextFrame());
          const image = await createImageBitmap(new Blob([frame.bytes], { type: "image/jpeg" }));
          if (!image.width || !image.height) throw new Error("Invalid camera frame");
          image.close();
          ticks.push(frame.sourcePresentationTime.presentationTicks);
        }
        let entered, release;
        const reached = new Promise(resolve => { entered = resolve; });
        const resume = new Promise(resolve => { release = resolve; });
        gate = { count: 0, entered, resume };
        const pending = session.nextFrame().then(() => "FRAME_RELEASED", error => error.code);
        try {
          await bounded(reached);
          disposition = "REVOKED";
          for (const listener of [...listeners]) listener("REVOKED");
        } finally { release(); }
        const outcome = await bounded(pending);
        await session.close();
        return { increasing: BigInt(ticks[1]) > BigInt(ticks[0]), outcome,
          stopped: streams.length > 0 && streams.every(s => s.getTracks().every(t => t.readyState === "ended")),
          listeners: listeners.size };
      } finally { await session.close(); }
    });
    assert.deepEqual(result, { increasing: true, outcome: "CONSENT_REVOKED", stopped: true, listeners: 0 });
    await context.clearPermissions();
    await context.close();
  } finally {
    await browser.close();
  }
});
