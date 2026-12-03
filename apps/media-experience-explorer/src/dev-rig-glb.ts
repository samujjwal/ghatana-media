interface RigGlbDocument {
  readonly nodes: readonly { readonly name: string }[];
  readonly animations?: readonly { readonly channels: readonly unknown[] }[];
  readonly extras?: { readonly mediaSpatial?: { readonly handedness?: string; readonly axisDirections?: readonly string[] } };
}

/** Reads the bounded rig export container before its verified bytes can be downloaded. */
export function readRigGlbDocument(bytes: Uint8Array): RigGlbDocument {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  if (view.byteLength < 20 || view.getUint32(0, true) !== 0x46546c67
    || view.getUint32(4, true) !== 2 || view.getUint32(8, true) !== view.byteLength
    || view.getUint32(16, true) !== 0x4e4f534a) {
    throw new TypeError("Invalid GLB header");
  }
  const jsonLength = view.getUint32(12, true);
  if (jsonLength < 4 || jsonLength % 4 !== 0 || jsonLength > view.byteLength - 20) {
    throw new TypeError("Invalid GLB JSON chunk length");
  }
  const binaryOffset = 20 + jsonLength;
  const json = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes.subarray(20, binaryOffset)));
  if (json?.asset?.version !== "2.0" || !Array.isArray(json.nodes)) {
    throw new TypeError("Invalid GLB rig document");
  }
  if (binaryOffset === view.byteLength && json.buffers === undefined) return json;
  if (view.byteLength - binaryOffset < 8 || view.getUint32(binaryOffset + 4, true) !== 0x004e4942) {
    throw new TypeError("Invalid GLB binary chunk");
  }
  const binaryLength = view.getUint32(binaryOffset, true);
  const declaredLength = json.buffers?.[0]?.byteLength;
  if (!Array.isArray(json.buffers) || json.buffers.length !== 1 || json.buffers[0]?.uri !== undefined
    || !Number.isSafeInteger(declaredLength) || declaredLength <= 0 || declaredLength > binaryLength
    || binaryLength - declaredLength > 3 || binaryLength % 4 !== 0
    || binaryLength !== view.byteLength - binaryOffset - 8) {
    throw new TypeError("Invalid GLB binary chunk length");
  }
  return json;
}
