interface RigSpatialMetadata {
  readonly frameRef?: string;
  readonly frameVersionRef?: string;
  readonly handedness?: string;
  readonly axisDirections?: readonly string[];
  readonly positionUnitRef?: string;
  readonly orientationUnitRef?: string;
  readonly sourceProjectRevisionRef?: string;
  readonly timeEncoding?: string;
  readonly lossDisposition?: string;
  readonly sourceVersions?: readonly unknown[];
}

export interface RigGlbDocument {
  readonly nodes: readonly { readonly name: string }[];
  readonly animations?: readonly { readonly channels: readonly unknown[] }[];
  readonly extras?: { readonly mediaSpatial?: RigSpatialMetadata };
}

function versionKeys(values: unknown): readonly string[] | undefined {
  if (!Array.isArray(values)) return undefined;
  const keys: string[] = [];
  for (const entry of values) {
    const fields = [entry?.tenantId, entry?.artifactId, entry?.versionId];
    if (!fields.every((field) => typeof field === "string" && field.length > 0)) return undefined;
    keys.push(JSON.stringify(fields));
  }
  if (new Set(keys).size !== keys.length) return undefined;
  return keys.sort();
}

/** Joins the GLB declarations to the exact render manifest before the browser offers the export. */
export function matchesRigGlbExport(glb: RigGlbDocument, manifest: unknown): boolean {
  const spatial = glb.extras?.mediaSpatial;
  const bound = manifest as {
    coordinateFrame?: RigSpatialMetadata & { upAxis?: string };
    glbExport?: RigSpatialMetadata;
  } | null;
  const frame = bound?.coordinateFrame;
  const exportInfo = bound?.glbExport;
  if (!spatial || !frame || !exportInfo || frame.upAxis !== "Y"
    || !Array.isArray(spatial.axisDirections) || !Array.isArray(frame.axisDirections)
    || ![spatial.axisDirections, frame.axisDirections].every((axes) =>
      axes.length === 3 && axes[0] === "POS_X" && axes[1] === "POS_Y" && axes[2] === "POS_Z")
    || spatial.handedness !== "RIGHT_HANDED" || frame.handedness !== spatial.handedness
    || spatial.positionUnitRef !== "urn:media:spatial:unit:metre:v1"
    || spatial.orientationUnitRef !== "urn:media:spatial:orientation:unit-quaternion-xyzw:v1"
    || spatial.timeEncoding !== "FLOAT32_SECONDS" || spatial.lossDisposition !== "FLOAT32_APPROXIMATION") {
    return false;
  }
  for (const key of ["frameRef", "frameVersionRef", "positionUnitRef", "orientationUnitRef"] as const) {
    if (typeof spatial[key] !== "string" || !spatial[key] || spatial[key] !== frame[key]) return false;
  }
  for (const key of ["sourceProjectRevisionRef", "timeEncoding", "lossDisposition"] as const) {
    if (typeof spatial[key] !== "string" || !spatial[key] || spatial[key] !== exportInfo[key]) return false;
  }
  const actualSources = versionKeys(spatial.sourceVersions);
  const expectedSources = versionKeys(exportInfo.sourceVersions);
  return !!actualSources && !!expectedSources && actualSources.length === expectedSources.length
    && actualSources.every((source, index) => source === expectedSources[index]);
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
  if (binaryOffset === view.byteLength && json.buffers === undefined
    && json.animations === undefined && json.accessors === undefined && json.bufferViews === undefined) return json;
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
  const padding = bytes.subarray(binaryOffset + 8 + declaredLength);
  if (padding.some((byte) => byte !== 0)) throw new TypeError("Invalid GLB binary chunk padding");
  return json;
}
