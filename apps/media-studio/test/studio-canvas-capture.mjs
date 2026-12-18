import assert from "node:assert/strict";

/** The reviewed canvas capture includes one white pixel row above the canvas. */
export function studioCanvasClip({ x, y, width, height }, viewport) {
  assert.ok([x, y, width, height].every(Number.isFinite), "canvas bounds must be finite");
  assert.ok(Number.isInteger(width) && Number.isInteger(height) && width > 0 && height > 0,
    "canvas must retain its intrinsic pixel dimensions");
  const clip = { x: Math.round(x), y: Math.round(y) - 1, width, height: height + 1 };
  assert.ok(clip.x >= 0 && clip.y >= 0 && clip.x + clip.width <= viewport.width
    && clip.y + clip.height <= viewport.height, "canvas capture must fit the viewport");
  return clip;
}

export async function captureStudioCanvas(page, canvas) {
  await canvas.evaluate((element) => element.scrollIntoView({ block: "center", inline: "nearest", behavior: "instant" }));
  const geometry = await canvas.evaluate((element) => {
    const rect = element.getBoundingClientRect();
    return { bounds: { x: rect.x, y: rect.y, width: rect.width, height: rect.height },
      intrinsic: { width: element.width, height: element.height },
      viewport: { width: innerWidth, height: innerHeight }, scale: devicePixelRatio };
  });
  assert.equal(geometry.scale, 1, "the reviewed canvas capture uses one device pixel per CSS pixel");
  assert.equal(geometry.bounds.width, geometry.intrinsic.width, "canvas width must match its intrinsic width");
  assert.equal(geometry.bounds.height, geometry.intrinsic.height, "canvas height must match its intrinsic height");
  return page.screenshot({ animations: "disabled", caret: "hide", clip: studioCanvasClip(geometry.bounds, geometry.viewport) });
}
