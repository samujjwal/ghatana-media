import assert from "node:assert/strict";
import test from "node:test";
import { studioCanvasClip } from "./studio-canvas-capture.mjs";

test("the reviewed canvas clip includes exactly one preceding pixel row", () => {
  for (const y of [100, 100.25, 100.5, 100.75]) {
    const clip = studioCanvasClip({ x: 5.2, y, width: 320, height: 180 }, { width: 375, height: 812 });
    assert.deepEqual(clip, { x: 5, y: Math.round(y) - 1, width: 320, height: 181 });
  }
});

test("canvas capture rejects clipped or nonintegral dimensions", () => {
  const viewport = { width: 375, height: 812 };
  for (const bounds of [
    { x: 60, y: 100, width: 320, height: 180 },
    { x: 5, y: 0, width: 320, height: 180 },
    { x: 5, y: 100, width: 320, height: 180.5 },
    { x: NaN, y: 100, width: 320, height: 180 },
  ]) assert.throws(() => studioCanvasClip(bounds, viewport));
});
