// Local hardware smoke only. This does not establish Media consent or source rights.
// Frames and audio are never saved, uploaded or printed.
import assert from "node:assert/strict";
import { test } from "node:test";
import { chromium } from "playwright";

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
