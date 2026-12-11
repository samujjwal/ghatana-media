import assert from "node:assert/strict";
import test from "node:test";
import {
  assertJ18PlaybackBrowserEvidence,
  assertJ18PlaybackEvidence,
} from "./media-dev-j18-playback-browser.mjs";

const digest = "a".repeat(64);

function playbackEvidence(overrides = {}) {
  return {
    sha256: digest,
    width: 640,
    height: 360,
    durationSeconds: 8,
    initialTimeSeconds: 0,
    advancedTimeSeconds: 0.12,
    frames: [
      { mediaTime: 0, presentedFrames: 1 },
      { mediaTime: 0.04, presentedFrames: 2 },
      { mediaTime: 0.08, presentedFrames: 3 },
    ],
    totalVideoFrames: 3,
    ...overrides,
  };
}

test("accepts the exact J18 output after browser time and frame advancement", () => {
  const evidence = playbackEvidence();
  assert.equal(assertJ18PlaybackEvidence(evidence, digest), evidence);
});

test("rejects downloaded-byte, profile geometry, or stalled-playback mismatches", () => {
  assert.throws(() => assertJ18PlaybackEvidence(playbackEvidence(), "b".repeat(64)), /exact downloaded J18/u);
  assert.throws(() => assertJ18PlaybackEvidence(playbackEvidence({ width: 1280 }), digest), /width/u);
  assert.throws(() => assertJ18PlaybackEvidence(playbackEvidence({ advancedTimeSeconds: 0 }), digest), /advance its media time/u);
  assert.throws(() => assertJ18PlaybackEvidence(playbackEvidence({ frames: [] }), digest), /present at least 3/u);
});

test("rejects non-advancing or out-of-duration decoded frames", () => {
  const duplicateFrame = playbackEvidence({
    frames: [
      { mediaTime: 0, presentedFrames: 1 },
      { mediaTime: 0, presentedFrames: 2 },
      { mediaTime: 0.08, presentedFrames: 3 },
    ],
  });
  assert.throws(() => assertJ18PlaybackEvidence(duplicateFrame, digest), /advance presentation time/u);

  const outsideDuration = playbackEvidence({
    frames: [
      { mediaTime: 0, presentedFrames: 1 },
      { mediaTime: 0.04, presentedFrames: 2 },
      { mediaTime: 8, presentedFrames: 3 },
    ],
  });
  assert.throws(() => assertJ18PlaybackEvidence(outsideDuration, digest), /inside the decoded media duration/u);
});

test("records explicit identity and version for pinned Chromium or system Google Chrome", () => {
  const systemChrome = {
    kind: "SYSTEM_GOOGLE_CHROME",
    executablePath: "/usr/bin/google-chrome",
    browserVersion: "158.0.8127.107",
    playwrightVersion: "1.63.0",
  };
  assert.equal(assertJ18PlaybackBrowserEvidence(systemChrome), systemChrome);

  const pinnedChromium = {
    kind: "PLAYWRIGHT_PINNED_CHROMIUM",
    executablePath: "/cache/chromium-1243/chrome-linux64/chrome",
    browserVersion: "153.0.8010.12",
    chromiumRevision: "1243",
    playwrightVersion: "1.63.0",
  };
  assert.equal(assertJ18PlaybackBrowserEvidence(pinnedChromium), pinnedChromium);
  assert.throws(() => assertJ18PlaybackBrowserEvidence({ ...systemChrome, browserVersion: "unknown" }),
    /four-part version/u);
  assert.throws(() => assertJ18PlaybackBrowserEvidence({ ...systemChrome, kind: "UNIDENTIFIED_BROWSER" }),
    /browser kind/u);
});
