import assert from "node:assert/strict";
import { mkdtemp, readFile, rm, symlink } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { saveCompletedUploadFailure } from "./media-studio-visual-failure.mjs";

test("retains the exact failing image and same-run geometry only in a private directory", async () => {
  const scratch = await mkdtemp(join(tmpdir(), "studio-visual-test-"));
  const image = Buffer.alloc(24);
  image.writeUInt32BE(279, 16);
  image.writeUInt32BE(2060, 20);
  const region = { evaluate: async () => ({ region: { rect: { x: 4, y: 3, width: 279, height: 2060 } } }) };
  const masks = [
    { evaluateAll: async () => [{ x: 25, y: 100, width: 100, height: 20 }] },
    { evaluateAll: async () => [] },
  ];
  try {
    await saveCompletedUploadFailure(scratch, image, region, masks);
    assert.deepEqual(await readFile(join(scratch, "completed-upload.actual.png")), image);
    const layout = JSON.parse(await readFile(join(scratch, "completed-upload.layout.json"), "utf8"));
    assert.deepEqual(layout.image, { width: 279, height: 2060 });
    assert.deepEqual(layout.masks, [[{ x: 25, y: 100, width: 100, height: 20 }], []]);
    await assert.rejects(saveCompletedUploadFailure(scratch, image, region, masks), { code: "EEXIST" });
    await symlink(scratch, join(scratch, "link"));
    await assert.rejects(saveCompletedUploadFailure(join(scratch, "link"), image, region, masks), /non-symlink/u);
    await assert.rejects(saveCompletedUploadFailure("relative", image, region, masks), /absolute/u);
  } finally {
    await rm(scratch, { recursive: true, force: true });
  }
});

test("preserves the screenshot when DOM geometry cannot be measured", async () => {
  const scratch = await mkdtemp(join(tmpdir(), "studio-visual-test-"));
  const image = Buffer.alloc(24);
  try {
    await assert.rejects(saveCompletedUploadFailure(scratch, image, {
      evaluate: async () => { throw new Error("page closed"); },
    }, []), /page closed/u);
    assert.deepEqual(await readFile(join(scratch, "completed-upload.actual.png")), image);
  } finally {
    await rm(scratch, { recursive: true, force: true });
  }
});
