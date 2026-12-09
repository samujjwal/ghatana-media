export const FRAME_SAMPLES: 960;

export function appendCapturedSamples(
  pending: Int16Array,
  pendingFill: number,
  samples: Float32Array,
  maximumFrames?: number,
): { frames: Uint8Array[]; pendingFill: number; limitReached: boolean };

export function trailingSamplesOmittedMessage(count: number): string;
