/** DEV_ONLY loopback client for exact-version artifact metadata inspection. */
import { MediaHttpTransport, type MediaTransportConfig } from "./http-core.js";

const ARTIFACT_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const VERSION_ID = /^[A-Za-z0-9][A-Za-z0-9._:+-]{0,127}$/u;
const DIGEST_VERSION = /^(?:sha256:)?[0-9a-f]{64}$/u;
const MEDIA_TYPE = /^[A-Za-z0-9!#$&^_.+-]+\/[A-Za-z0-9!#$&^_.+-]{1,127}$/u;
const UPLOAD_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const LOOPBACK_HOSTS = new Set(["localhost", "127.0.0.1", "[::1]"]);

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

export interface MediaCompletedArtifactVersionInspection {
  readonly artifactId: string;
  readonly versionId: string;
  readonly completionObservedAt: string;
  readonly metadata: MediaArtifactVersionInspection;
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

function validObservedAt(value: unknown): value is string {
  return typeof value === "string"
    && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z$/u.test(value)
    && Number.isFinite(Date.parse(value));
}

function parseCompletion(input: unknown): { readonly artifactId: string; readonly versionId: string; readonly observedAt: string } {
  const result = record(input, "upload completion");
  exactKeys(result, ["operationRef", "outcome", "observedAt", "outputs"], "upload completion");
  if (result.operationRef !== "media.operation-slice.complete-upload"
    || result.outcome !== "SUCCEEDED" || !validObservedAt(result.observedAt)
    || !Array.isArray(result.outputs) || result.outputs.length !== 1) {
    throw new TypeError("Canonical Media DEV_ONLY completion did not return the exact successful P1 result.");
  }
  const output = record(result.outputs[0], "completion output");
  exactKeys(output, ["artifactType", "payload"], "completion output");
  if (output.artifactType !== "artifact-version-reference-only-after-owner-confirmed-registration") {
    throw new TypeError("Canonical Media DEV_ONLY completion did not return an owner-confirmed artifact version.");
  }
  const payload = record(output.payload, "completion artifact version");
  exactKeys(payload, ["artifactId", "versionId"], "completion artifact version");
  const artifactId = payload.artifactId;
  const versionId = payload.versionId;
  if (typeof artifactId !== "string" || !ARTIFACT_ID.test(artifactId)
    || typeof versionId !== "string" || !VERSION_ID.test(versionId) || DIGEST_VERSION.test(versionId)) {
    throw new TypeError("Canonical Media DEV_ONLY completion returned an invalid opaque artifact version.");
  }
  return { artifactId, versionId, observedAt: result.observedAt };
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

  /** Replays one completed loopback upload to obtain its owner-issued version, then reads that exact metadata. */
  public async inspectCompletedUpload(
    uploadId: string,
    expectedArtifactId: string,
    signal?: AbortSignal,
  ): Promise<MediaCompletedArtifactVersionInspection> {
    if (!UPLOAD_ID.test(uploadId) || !ARTIFACT_ID.test(expectedArtifactId)) {
      throw new TypeError("DEV_ONLY completion inspection requires the exact upload and artifact IDs.");
    }
    if (!LOOPBACK_HOSTS.has(new URL(this.transport.baseUrl).hostname.toLowerCase())) {
      throw new Error("DEV_ONLY artifact completion replay requires a loopback Media origin.");
    }
    const completion = await this.transport.request("POST",
      `/dev/v1/artifacts/uploads/${encodeURIComponent(uploadId)}/completion`, undefined,
      { parseWithStatus: (input, status) => {
        if (status !== 201) throw new TypeError("DEV_ONLY upload completion did not return HTTP 201.");
        return parseCompletion(input);
      } }, signal);
    if (completion.artifactId !== expectedArtifactId) {
      throw new TypeError("DEV_ONLY completion replay returned a different artifact identity.");
    }
    const metadata = await this.inspectArtifactVersion(completion.artifactId, completion.versionId, signal);
    return {
      artifactId: completion.artifactId,
      versionId: completion.versionId,
      completionObservedAt: completion.observedAt,
      metadata,
    };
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
