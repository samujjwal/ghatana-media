export const FRAME_SAMPLES = 960;

export function appendCapturedSamples(pending, pendingFill, samples, maximumFrames = Number.MAX_SAFE_INTEGER) {
  if (!(pending instanceof Int16Array) || pending.length !== FRAME_SAMPLES
    || !Number.isSafeInteger(pendingFill) || pendingFill < 0 || pendingFill >= FRAME_SAMPLES
    || !Number.isSafeInteger(maximumFrames) || maximumFrames < 0) {
    throw new TypeError("Invalid live audio frame buffer.");
  }

  const frames = [];
  if (maximumFrames === 0) return { frames, pendingFill, limitReached: true };
  for (const sample of samples) {
    pending[pendingFill] = Math.max(-32768, Math.min(32767, Math.round(sample * 32767)));
    pendingFill += 1;
    if (pendingFill === FRAME_SAMPLES) {
      frames.push(new Uint8Array(pending.slice().buffer));
      pendingFill = 0;
      if (frames.length === maximumFrames) return { frames, pendingFill, limitReached: true };
    }
  }
  return { frames, pendingFill, limitReached: false };
}

export function trailingSamplesOmittedMessage(count) {
  if (!Number.isSafeInteger(count) || count < 0 || count >= FRAME_SAMPLES) {
    throw new TypeError("Invalid incomplete live audio frame sample count.");
  }
  return `${count} trailing samples omitted (fixed 960-sample frame limit)`;
}
