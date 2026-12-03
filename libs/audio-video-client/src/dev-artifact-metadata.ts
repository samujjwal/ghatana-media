/** DEV_ONLY loopback client for exact-version artifact metadata inspection. */
import { MediaHttpTransport, type MediaTransportConfig } from "./http-core.js";

const ARTIFACT_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const VERSION_ID = /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u;
const DIGEST_VERSION = /^(?:sha256:)?[0-9a-f]{64}$/u;
const MEDIA_TYPE = /^[A-Za-z0-9!#$&^_.+-]+\/[A-Za-z0-9!#$&^_.+-]{1,127}$/u;

export interface MediaArtifactVersionInspection {
  readonly operationRef: "media.operation-slice.inspect-artifact-version";
  readonly outcome: "SUCCEEDED";
  readonly observedAt: string;
  readonly outputs: readonly [
    {
      readonly artifactType: "authorized-artifact-version-summary";
      readonly payload: {
        readonly artifactId: string;
        readonly versionId: string;
        readonly declaredMediaType: string;
        readonly declaredByteLength: number;
      };
    },
    {
      readonly artifactType: "integrity-and-lifecycle-disposition";
      readonly payload: {
        readonly value: {
          readonly integrityDisposition: "UNKNOWN";
          readonly lifecycleDisposition: "UNKNOWN";
        };
      };
    },
  ];
}

function record(value: unknown, label: string): Record<string, unknown> {
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    throw new TypeError(`Canonical Media DEV_ONLY ${label} must be an object.`);
  }
  return value as Record<string, unknown>;
}

function exactKeys(value: Record<string, unknown>, keys: readonly string[], label: string): void {
  if (Object.keys(value).length !== keys.length || keys.some((key) => !Object.hasOwn(value, key))) {
    throw new TypeError(`Canonical Media DEV_ONLY ${label} fields do not match the P1 schema.`);
  }
}

function parseInspection(input: unknown, expected: { artifactId: string; artifactVersionId: string }): MediaArtifactVersionInspection {
  const result = record(input, "artifact-version inspection");
  exactKeys(result, ["operationRef", "outcome", "observedAt", "outputs"], "artifact-version inspection");
  if (result.operationRef !== "media.operation-slice.inspect-artifact-version"
    || result.outcome !== "SUCCEEDED"
    || typeof result.observedAt !== "string"
    || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z$/u.test(result.observedAt)
    || !Number.isFinite(Date.parse(result.observedAt))
    || !Array.isArray(result.outputs) || result.outputs.length !== 2) {
    throw new TypeError("Canonical Media DEV_ONLY artifact-version result is invalid.");
  }
  const summaryOutput = record(result.outputs[0], "artifact-version summary output");
  exactKeys(summaryOutput, ["artifactType", "payload"], "artifact-version summary output");
  if (summaryOutput.artifactType !== "authorized-artifact-version-summary") {
    throw new TypeError("Canonical Media DEV_ONLY artifact-version summary is missing.");
  }
  const summary = record(summaryOutput.payload, "artifact-version summary");
  exactKeys(summary, ["artifactId", "versionId", "declaredMediaType", "declaredByteLength"], "artifact-version summary");
  if (summary.artifactId !== expected.artifactId || summary.versionId !== expected.artifactVersionId
    || typeof summary.declaredMediaType !== "string" || !MEDIA_TYPE.test(summary.declaredMediaType)
    || !Number.isSafeInteger(summary.declaredByteLength) || (summary.declaredByteLength as number) < 0
    || (summary.declaredByteLength as number) > 2_147_483_648) {
    throw new TypeError("Canonical Media DEV_ONLY artifact-version summary does not match the exact request.");
  }
  const dispositionOutput = record(result.outputs[1], "integrity and lifecycle output");
  exactKeys(dispositionOutput, ["artifactType", "payload"], "integrity and lifecycle output");
  if (dispositionOutput.artifactType !== "integrity-and-lifecycle-disposition") {
    throw new TypeError("Canonical Media DEV_ONLY integrity and lifecycle disposition is missing.");
  }
  const dispositionPayload = record(dispositionOutput.payload, "integrity and lifecycle payload");
  exactKeys(dispositionPayload, ["value"], "integrity and lifecycle payload");
  const value = record(dispositionPayload.value, "integrity and lifecycle disposition");
  exactKeys(value, ["integrityDisposition", "lifecycleDisposition"], "integrity and lifecycle disposition");
  if (value.integrityDisposition !== "UNKNOWN" || value.lifecycleDisposition !== "UNKNOWN") {
    throw new TypeError("Canonical Media DEV_ONLY artifact metadata cannot imply an integrity or lifecycle decision.");
  }
  return result as unknown as MediaArtifactVersionInspection;
}

/** Exact-version metadata read with host-owned tenant/principal and no content-byte operation. */
export class MediaDevArtifactMetadataClient {
  private readonly transport: MediaHttpTransport;

  public constructor(config: MediaTransportConfig) {
    this.transport = new MediaHttpTransport(config);
  }

  public inspectArtifactVersion(artifactId: string, artifactVersionId: string, signal?: AbortSignal): Promise<MediaArtifactVersionInspection> {
    if (!ARTIFACT_ID.test(artifactId) || !VERSION_ID.test(artifactVersionId) || DIGEST_VERSION.test(artifactVersionId)) {
      throw new TypeError("Canonical Media DEV_ONLY exact artifact and opaque version IDs are required.");
    }
    return this.transport.request(
      "GET",
      `/dev/v1/artifacts/${encodeURIComponent(artifactId)}/metadata?versionId=${encodeURIComponent(artifactVersionId)}`,
      undefined,
      { parse: (input) => parseInspection(input, { artifactId, artifactVersionId }) }, signal,
    );
  }
}
