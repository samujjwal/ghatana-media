// Exercise Chrome's synthetic device through the real permission, getUserMedia, JPEG and PTS paths.
// This checks browser integration only. It cannot qualify hardware, rights or a device clock.
import assert from "node:assert/strict";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { chromium } from "playwright";
import { build } from "vite";

test("camera frames decode independently, advance on the presented timeline and stop on close", async () => {
  const entry = fileURLToPath(new URL("../../../audio-video-client/src/browser-camera-host.ts", import.meta.url));
  const result = await build({
    configFile: false,
    logLevel: "error",
    build: { write: false, lib: { entry, name: "MediaCapture", formats: ["iife"] } },
  });
  const browser = await chromium.launch({
    executablePath: process.env.CHROMIUM_EXECUTABLE_PATH,
    headless: true,
    args: ["--use-fake-device-for-media-stream"],
  });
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
