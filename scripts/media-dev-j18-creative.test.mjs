import assert from "node:assert/strict";
import { cp, mkdtemp, mkdir, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import test from "node:test";
import { creativeClips, loadCreativeSources, validateOrigin } from "./media-dev-j18-creative.mjs";

test("all seven exact catalog sources resolve and the six canonical clips have bounded clocks", async () => {
  const sources = await loadCreativeSources();
  assert.equal(Object.keys(sources).length, 7);
  assert.equal(sources.overlay.contentType, "image/png");
  assert.equal(sources.narration.contentType, "audio/wav");
  const refs = Object.fromEntries(Object.keys(sources).map((key) => [key, { artifactId: key, versionId: "av1_" + key }]));
  const clips = creativeClips(refs);
  assert.deepEqual(clips.map((clip) => clip.clipId), ["video-a", "video-b", "aud-nar", "aud-mus", "caption-1", "ov-1"]);
  assert.equal(clips[1].storyStart.ticks, "4000");
  assert.equal(clips[2].storyDuration.ticks, "8000");
  assert.equal(clips[5].source.artifactId, "overlay");
  assert.equal(clips[5].storyStart.ticks, "2000");
  assert.throws(() => creativeClips({}), /artifactId/u);
});

test("tampered bytes fail before any registration", async () => {
  const root = await mkdtemp(join(tmpdir(), "media-j18-pack-"));
  try {
    await mkdir(join(root, "examples/media-reference-pack"), { recursive: true });
    await mkdir(join(root, "config/development"), { recursive: true });
    await cp(resolve("examples/media-reference-pack/j18-licensed-v1"), join(root, "examples/media-reference-pack/j18-licensed-v1"), { recursive: true });
    await cp(resolve("examples/media-reference-pack/j18-generated-creative-v1"), join(root, "examples/media-reference-pack/j18-generated-creative-v1"), { recursive: true });
    await cp(resolve("config/development/verified-source-license-catalog.json"), join(root, "config/development/verified-source-license-catalog.json"));
    await writeFile(join(root, "examples/media-reference-pack/j18-generated-creative-v1/generated-credit.png"), "tampered");
    await assert.rejects(loadCreativeSources(root), /Manifest digest mismatch/u);
  } finally {
    await rm(root, { recursive: true, force: true });
  }
});

test("only uncredentialed loopback origins are accepted", () => {
  assert.equal(validateOrigin("http://127.0.0.1:8080"), "http://127.0.0.1:8080");
  for (const origin of ["https://example.com", "http://user@localhost:8080", "http://localhost:8080/path",
    "http://localhost:8080/?token=secret", "file:///tmp/x"]) assert.throws(() => validateOrigin(origin));
});
