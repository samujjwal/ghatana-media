import type { RegisteredArtifact } from "@audio-video/ui/screens";

export interface SpatialExport {
  readonly artifact: RegisteredArtifact;
  readonly width: number;
  readonly height: number;
  readonly yaw: number;
  readonly pitch: number;
}

const SCHEMA = "media.dev.spatial-export.v1";
const ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const SHA = /^[0-9a-f]{64}$/u;
const TIME_BASE = /^[1-9][0-9]*\/[1-9][0-9]*$/u;
const integer = (value: unknown): value is number => typeof value === "number" && Number.isSafeInteger(value);
const timeBase = (value: unknown): boolean => typeof value === "string" && TIME_BASE.test(value);
const record = (value: unknown): Record<string, unknown> | undefined =>
  value && typeof value === "object" && !Array.isArray(value) ? value as Record<string, unknown> : undefined;

/** The DEV owner has verified the embedded MP4 boxes against the declaration and bound them to this SHA-256. */
export function readSpatialExport(value: unknown, expectedId: string): SpatialExport | undefined {
  const response = record(value);
  const lineage = record(response?.lineage);
  const artifact = record(response?.artifact);
  const declaration = record(lineage?.declaration);
  const pose = record(declaration?.initialView);
  const geometry = record(lineage?.geometry);
  const verification = record(lineage?.verification);
  const timeline = record(verification?.timeline);
  const sideData = record(verification?.sideData);
  const frame = record(sideData?.frame);
  if (response?.schema !== SCHEMA || response.scope !== "DEV_ONLY" || response.exportId !== expectedId
    || !artifact || artifact.artifactId !== expectedId || !ID.test(expectedId)
    || typeof artifact.artifactVersionId !== "string" || !ID.test(artifact.artifactVersionId)
    || /^(?:sha256:)?[0-9a-f]{64}$/iu.test(artifact.artifactVersionId)
    || typeof artifact.sha256 !== "string" || !SHA.test(artifact.sha256)
    || artifact.contentType !== "video/mp4" || typeof artifact.sizeBytes !== "number"
    || !Number.isSafeInteger(artifact.sizeBytes) || artifact.sizeBytes <= 0
    || !lineage || lineage.videoSchema !== SCHEMA || lineage.scope !== "DEV_ONLY" || lineage.kind !== "SPATIAL_VIDEO_EXPORT"
    || lineage.resultSha256 !== artifact.sha256 || declaration?.projection !== "EQUIRECTANGULAR"
    || declaration.stereoMode !== "MONO" || sideData?.projection !== "equirectangular"
    || sideData.stereoMode !== "MONO" || sideData.projectionBounds !== "FULL_SPHERE"
    || geometry?.aspect !== "2:1" || typeof geometry.width !== "number" || typeof geometry.height !== "number"
    || !Number.isSafeInteger(geometry.width) || !Number.isSafeInteger(geometry.height)
    || geometry.width !== geometry.height * 2 || geometry.width < 64 || geometry.width > 4096
    || geometry.width !== frame?.width || geometry.height !== frame.height
    || timeline?.ptsEqualInstants !== true || timeline.width !== geometry.width || timeline.height !== geometry.height
    || !integer(timeline.frameCount) || timeline.frameCount <= 0
    || !integer(timeline.firstPtsMicros) || !integer(timeline.lastPtsMicros)
    || timeline.lastPtsMicros < timeline.firstPtsMicros
    || !timeBase(timeline.sourceTimeBase) || !timeBase(timeline.outputTimeBase)
    || pose?.rollDegrees !== 0 || sideData.rollDegrees !== 0 || sideData.rollFixed1616 !== 0) return undefined;

  // A valid declaration just below 180 can quantize to the exact 180-degree seam.
  const yaw = sideData.yawDegrees;
  const pitch = sideData.pitchDegrees;
  if (typeof yaw !== "number" || !Number.isFinite(yaw) || yaw < -180 || yaw > 180
    || typeof pitch !== "number" || !Number.isFinite(pitch) || pitch < -90 || pitch > 90
    || yaw * 65536 !== sideData.yawFixed1616 || pitch * 65536 !== sideData.pitchFixed1616
    || typeof pose.yawDegrees !== "number" || pose.yawDegrees < -180 || pose.yawDegrees >= 180
    || Math.round(pose.yawDegrees * 65536) !== sideData.yawFixed1616
    || typeof pose.pitchDegrees !== "number" || pose.pitchDegrees < -90 || pose.pitchDegrees > 90
    || Math.round(pose.pitchDegrees * 65536) !== sideData.pitchFixed1616) return undefined;

  return { width: geometry.width, height: geometry.height, yaw, pitch,
    artifact: { artifactId: expectedId, artifactVersionId: artifact.artifactVersionId,
      contentType: artifact.contentType, sizeBytes: artifact.sizeBytes, sha256: artifact.sha256 } };
}
