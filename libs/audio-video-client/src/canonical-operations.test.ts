import { createHash } from "node:crypto";
import { MediaDevOnlyProjectRenderClient } from "./dev-project-render";
import { describe, expect, it, vi } from "vitest";
import {
  MediaClientError,
  MediaOperationAmbiguousError,
  MediaOperationNotAdmittedError,
} from "./http-core";
import {
  createFinalRenderJobSubmission,
  finalRenderSubmissionInputFromPreparation,
  readFinalRenderJobOutcome,
} from "./recorder-orchestrator";
import {
  createMediaCanonicalClient,
  parseCanonicalProcessingJob,
  parseCanonicalStreamSession,
  parseCanonicalNativeLifecycleFeedRecord,
  type CanonicalProcessingJob,
  type CanonicalStreamSession,
} from "./canonical-operations";
import type {
  MediaLifecycleEventPage,
  MediaLifecycleJobReadback,
} from "@audio-video/types/contracts";

const timestamp = "2026-10-30T12:00:00.000Z";
const connectionToken = "a".repeat(32) + "-one-time";

function jsonResponse(body: unknown, status = 200, headers: HeadersInit = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json", ...headers },
  });
}

function job(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    jobId: "job-1", requestId: "req-1", tenantId: "tenant-1", principalId: "principal-1",
    artifactId: "art-1", jobType: "SPEECH_TO_TEXT", providerId: "whisper-local",
    status: "RUNNING", createdAt: timestamp, startedAt: timestamp, completedAt: null,
    result: {}, failureCode: null, version: 3, expectedArtifactVersion: "",
    requestFingerprint: `sha256:${"b".repeat(64)}`,
    ...overrides,
  };
}

function projectListResult(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    operationRef: "media.operation-slice.list-projects",
    outcome: "OBSERVED",
    tenantId: "tenant-1",
    principalId: "principal-1",
    workspaceId: "workspace-1",
    queryFingerprint: `sha256:${"c".repeat(64)}`,
    snapshotRef: "snapshot-projects-1",
    observedAt: timestamp,
    records: [{
      projectId: "project-1", workspaceId: "workspace-1", title: "First cut",
      projectState: "ACTIVE", headRevisionId: "revision-1",
    }],
    nextPageToken: "cursor-2",
    ...overrides,
  };
}

function artifact(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    tenantId: "tenant-1", principalId: "principal-1", artifactId: "art-1",
    fileName: "clip.mp4", contentType: "video/mp4", sizeBytes: 128,
    sha256: "a".repeat(64), objectReference: "opaque-store-ref",
    classification: "INTERNAL", createdAt: timestamp, expiresAt: "2026-11-30T12:00:00.000Z",
    metadata: { source: "user-upload" }, ...overrides,
  };
}

function session(overrides: Record<string, unknown> = {}): CanonicalStreamSession {
  return {
    tenantId: "tenant-1", sessionId: "sess-1", principalId: "principal-1",
    streamKind: "AUDIO", providerId: "in-process", state: "CONNECTED",
    lastSequence: 0, bufferedBytes: 16, maximumBufferedBytes: 1_048_576,
    reconnectCount: 0, leaseExpiresAt: "2026-10-30T12:30:00.000Z",
    createdAt: timestamp, updatedAt: timestamp, closedAt: null,
    metadata: {}, version: 2, acknowledgementRevision: 4, finality: "NONE",
    ...overrides,
  };
}

function clientWith(fetchImpl: typeof fetch) {
  return createMediaCanonicalClient({
    baseUrl: "https://media.example.test",
    tenantId: "tenant-1",
    defaultHeaders: { "X-Principal-Id": "principal-1" },
    getAccessToken: () => "bearer-secret",
    fetchImpl,
  });
}

function recordedFetch(respond: (url: string, init: RequestInit) => Response | Promise<Response>) {
  const calls: { url: string; init: RequestInit }[] = [];
  const fetchImpl = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    calls.push({ url, init: init ?? {} });
    return respond(url, init ?? {});
  }) as typeof fetch;
  return { fetchImpl, calls };
}

const renderDigest = (digit: string) => `sha256:${digit.repeat(64)}`;
const inspectReadAuthorityRef = ".product-experience/pdp-1-domain-data/authority.yaml#ownerDefinedPdp10AuthorityScopes/jobOwnerInspectRead";

function canonicalInspectJson(value: unknown): string {
  if (value === null || typeof value !== "object") {
    const encoded = JSON.stringify(value);
    if (encoded === undefined) throw new TypeError("Test inspect-job value is not canonical JSON.");
    return encoded;
  }
  if (Array.isArray(value)) return `[${value.map(canonicalInspectJson).join(",")}]`;
  const entries = Object.entries(value as Record<string, unknown>)
    .sort(([left], [right]) => left < right ? -1 : left > right ? 1 : 0);
  return `{${entries.map(([key, nested]) => `${JSON.stringify(key)}:${canonicalInspectJson(nested)}`).join(",")}}`;
}

async function withInspectResultDigest<T extends Record<string, unknown>>(body: T): Promise<T> {
  const observation = body.readObservation as Record<string, unknown>;
  const observationWithoutDigest = { ...observation };
  delete observationWithoutDigest.resultDigest;
  const digestInput = { ...body, readObservation: observationWithoutDigest };
  const bytes = new TextEncoder().encode(canonicalInspectJson(digestInput));
  const digest = await globalThis.crypto.subtle.digest("SHA-256", bytes);
  const resultDigest = `sha256:${[...new Uint8Array(digest)].map((byte) => byte.toString(16).padStart(2, "0")).join("")}`;
  return {
    ...body,
    readObservation: { ...observation, resultDigest },
  } as T;
}

function finalRenderInput(tenantId = "tenant-1", principalId = "principal-1") {
  return {
    requestId: "render-intent:client-test-v1",
    authenticatedContext: { tenantId, principalId },
    resolvedPlan: { planId: "plan-1", fingerprint: renderDigest("a") },
    explicitConfirmation: {
      confirmed: true as const,
      targetRef: {
        objectType: "media.domain.resolved-plan" as const,
        identity: { tenantId, planId: "plan-1" },
      },
      effectDigest: renderDigest("b"),
    },
    sourceSnapshot: {
      snapshotId: "snapshot-1",
      artifactVersionRefs: [{
        objectType: "media.domain.artifact-version" as const,
        identity: { tenantId, artifactId: "artifact-1", versionId: "version-1" },
      }],
      snapshotDigest: renderDigest("c"),
      projectBacked: false,
    },
    profile: {
      profileRef: "media.render-profile.final.v1",
      profileVersion: "1.0.0",
      profileVersionRef: "render-profile-version:1",
      configurationDigest: renderDigest("d"),
    },
    deadline: { maximumDurationMs: 120_000 },
    resourceBudget: {
      maximumInputBytes: 100_000_000,
      maximumOutputBytes: 200_000_000,
      maximumAttempts: 1,
      maximumCostUnits: 0,
    },
    purpose: "recording production",
    purposeRef: "purpose:recording-production-v1",
  };
}

function preparedJ18Response(overrides: Record<string, unknown> = {}) {
  const tenantId = "tenant-1";
  const projectId = "project-j18";
  const revisionId = "revision-j18";
  return {
    scope: "DEV_ONLY",
    renderPreparation: {
      schemaVersion: "media.canonical-render-preparation.j18.v1",
      authenticatedContext: { tenantId, principalId: "principal-1" },
      projectRevisionRef: { tenantId, projectId, revisionId },
      requestId: "render-intent:j18-client-v1",
      resolvedPlan: { planId: "plan-j18", fingerprint: renderDigest("a") },
      sourceSnapshot: {
        snapshotId: "snapshot-j18",
        artifactVersionRefs: [{
          objectType: "media.domain.artifact-version",
          identity: { tenantId, artifactId: "source-j18", versionId: "source-j18-v1" },
        }],
        snapshotDigest: renderDigest("b"),
        projectBacked: true,
        projectRevisionRef: {
          objectType: "media.domain.project-revision",
          identity: { tenantId, projectId, revisionId },
        },
      },
      profile: {
        profileRef: "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25",
        profileVersion: "1",
        profileVersionRef: "media.profile-version:j18-v1",
        configurationDigest: renderDigest("c"),
      },
      deadline: { maximumDurationMs: 60_000 },
      resourceBudget: {
        maximumInputBytes: 268_435_456,
        maximumOutputBytes: 1_073_741_824,
        maximumAttempts: 1,
        maximumCostUnits: 0,
      },
      purpose: "media.recording.render",
      purposeRef: "purpose:render",
      requiredCompanionArtifacts: [],
      immutableInputFingerprint: renderDigest("d"),
      effectDigest: renderDigest("e"),
      summary: {
        timelineRef: { tenantId, projectId, timelineId: "timeline-j18", semanticVersionId: "timeline-v1" },
        sourceSnapshotDigest: renderDigest("b"),
        sourceCount: 1,
        durationFrames: 50,
        frameRateNumerator: 25,
        frameRateDenominator: 1,
        captionCompanionRequired: false,
      },
      ...overrides,
    },
  };
}

function acknowledgedRenderSubmission(submission: ReturnType<typeof createFinalRenderJobSubmission>) {
  const durableAdmissionReceipt = {
    operationRef: "media.operation.job.submit.v1",
    operationVersion: 1,
    outcome: "REQUEST_ACKNOWLEDGED",
    requestId: submission.requestId,
    requestFingerprint: renderDigest("e"),
    jobId: "job-render-1",
    canonicalStatus: "QUEUED",
    observationLocation: {
      operationRef: "media.operation-slice.inspect-job",
      jobId: "job-render-1",
      observedAt: timestamp,
    },
    replayDisposition: "NEW_LOGICAL_REQUEST",
    acceptedAt: timestamp,
  };
  return {
    operationRef: "media.operation.action.submit-render",
    operationVersion: 1,
    outcome: "REQUEST_ACKNOWLEDGED",
    requestId: submission.requestId,
    requestFingerprint: renderDigest("e"),
    logicalJobId: "job-render-1",
    canonicalStatus: "QUEUED",
    sourceSnapshotDigest: submission.directRequestFields.sourceSnapshot.snapshotDigest,
    renderProfileRef: submission.directRequestFields.renderProfileRef,
    renderProfileVersionRef: submission.profile.profileVersionRef,
    durableAdmissionReceipt,
  };
}

describe("MediaCanonicalClient canonical final-render job submit", () => {
  it("selects the generated creative profile only on explicit request and rejects cross-profile responses", async () => {
    const original = preparedJ18Response();
    const generated = preparedJ18Response({
      schemaVersion: "media.canonical-render-preparation.j18-generated.v1",
      profile: { ...original.renderPreparation.profile,
        profileRef: "media.studio.profile.dev-j18-generated-creative-multitrack-master-h264-aac-cfr25" },
    });
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(generated));
    const client = clientWith(fetchImpl);
    const args = ["project-j18", "revision-j18", "render-intent:j18-client-v1", "purpose:render"] as const;
    const preparation = await client.prepareJ18FinalRenderJob(...args, undefined, { creativeProfile: "generated" });
    expect(preparation.schemaVersion).toBe("media.canonical-render-preparation.j18-generated.v1");
    expect(calls[0]?.url).toContain("prepareRender=j18-generated");
    await expect(client.prepareJ18FinalRenderJob(...args)).rejects.toThrow(/schemaVersion/u);
    const submission = finalRenderSubmissionInputFromPreparation(preparation, {
      confirmed: true, effectDigest: preparation.effectDigest,
    });
    expect(submission.profile.profileRef).toBe(generated.renderPreparation.profile.profileRef);
  });

  it("prepares J18 from the authenticated revision owner and submits only after exact digest confirmation", async () => {
    const { fetchImpl, calls } = recordedFetch((url, init) => {
      if (url.includes("/dev/v1/projects/project-j18/revisions/revision-j18?")) {
        return jsonResponse(preparedJ18Response(), 200, { "Cache-Control": "private, no-store" });
      }
      const submitted = JSON.parse(String(init.body)) as ReturnType<typeof createFinalRenderJobSubmission>;
      return jsonResponse(acknowledgedRenderSubmission(submitted), 202);
    });
    const client = clientWith(fetchImpl);
    const preparation = await client.prepareJ18FinalRenderJob(
      "project-j18", "revision-j18", "render-intent:j18-client-v1", "purpose:render",
    );

    expect(preparation.summary).toMatchObject({
      timelineRef: { projectId: "project-j18", timelineId: "timeline-j18" },
      captionCompanionRequired: false,
    });
    expect(Object.hasOwn(preparation, "explicitConfirmation")).toBe(false);
    expect(calls[0]?.url).toBe("https://media.example.test/dev/v1/projects/project-j18/revisions/revision-j18?prepareRender=j18&requestId=render-intent%3Aj18-client-v1&purposeRef=purpose%3Arender");
    expect(new Headers(calls[0]?.init.headers).get("Authorization")).toBe("Bearer bearer-secret");

    const result = await client.submitPreparedFinalRenderJob(preparation, {
      confirmed: true, effectDigest: preparation.effectDigest,
    });

    expect(result.outcome).toBe("REQUEST_ACKNOWLEDGED");
    expect(calls).toHaveLength(2);
    expect(calls[1]?.url).toBe("https://media.example.test/api/v2/jobs");
    const submitted = JSON.parse(String(calls[1]?.init.body)) as ReturnType<typeof createFinalRenderJobSubmission>;
    expect(submitted.requestId).toBe(preparation.requestId);
    expect(submitted.directRequestFields.explicitConfirmation).toMatchObject({
      confirmed: true,
      effectDigest: preparation.effectDigest,
      targetRef: { identity: { tenantId: "tenant-1", planId: "plan-j18" } },
    });
    expect(submitted.directRequestFields.sourceSnapshot).toEqual(preparation.sourceSnapshot);
    expect(submitted.profile).toEqual(preparation.profile);
    expect(submitted).not.toHaveProperty("immutableInputFingerprint");
  });

  it("requires caption companion references to preserve snapshot order and multiplicity", async () => {
    const ref = (id: string) => ({ objectType: "media.domain.artifact-version",
      identity: { tenantId: "tenant-1", artifactId: id, versionId: id + "-v1" } });
    const first = ref("caption-a");
    const second = ref("caption-b");
    const base = preparedJ18Response().renderPreparation;
    const response = (refs: unknown[]) => preparedJ18Response({
      sourceSnapshot: { ...base.sourceSnapshot, artifactVersionRefs: [first, second, first] },
      requiredCompanionArtifacts: [{ kind: "CAPTION_WEBVTT_SIDECAR", expectedOutputSlotRef: "final",
        exactOrderedCaptionSourceVersionRefs: refs, timingBinding: {
          schemaId: "media.recorder.caption-timing-binding.v1", planDigest: renderDigest("d"), comparisonRule: "exact",
        } }],
      summary: { ...base.summary, sourceCount: 3, captionCompanionRequired: true },
    });
    for (const refs of [[first, second, first], [second, first]]) {
      const { fetchImpl } = recordedFetch(() => jsonResponse(response(refs)));
      await expect(clientWith(fetchImpl).prepareJ18FinalRenderJob(
        "project-j18", "revision-j18", "render-intent:j18-client-v1", "purpose:render",
      )).resolves.toMatchObject({ summary: { captionCompanionRequired: true } });
    }
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(response([first, second])));
    const client = clientWith(fetchImpl);
    const preparation = await client.prepareJ18FinalRenderJob(
      "project-j18", "revision-j18", "render-intent:j18-client-v1", "purpose:render",
    );
    const companion = preparation.requiredCompanionArtifacts[0]!;
    expect(() => client.createPreparedFinalRenderJobSubmission({
      ...preparation,
      requiredCompanionArtifacts: [{ ...companion, exactOrderedCaptionSourceVersionRefs: [
        preparation.sourceSnapshot.artifactVersionRefs[1]!, preparation.sourceSnapshot.artifactVersionRefs[0]!,
        preparation.sourceSnapshot.artifactVersionRefs[1]!,
      ] }],
    }, { confirmed: true, effectDigest: preparation.effectDigest })).toThrow(/caption companion sources/u);
    expect(calls).toHaveLength(1);
    for (const refs of [[second, first, second], [first, first, first], [ref("other")]]) {
      const { fetchImpl } = recordedFetch(() => jsonResponse(response(refs)));
      await expect(clientWith(fetchImpl).prepareJ18FinalRenderJob(
        "project-j18", "revision-j18", "render-intent:j18-client-v1", "purpose:render",
      )).rejects.toThrow(/caption companion sources/u);
    }
  });

  it("binds caller-selected J18 ceilings to both the preparation query and returned effect", async () => {
    const { fetchImpl, calls } = recordedFetch((url) => {
      if (url.includes("maximumInputBytes=1")) {
        return jsonResponse(preparedJ18Response({
          requestId: "render-intent:j18-budget-v1",
          resourceBudget: {
          maximumInputBytes: 1,
          maximumOutputBytes: 1024,
          maximumAttempts: 1,
          maximumCostUnits: 0,
          },
        }));
      }
      return jsonResponse(preparedJ18Response());
    });
    const client = clientWith(fetchImpl);
    const preparation = await client.prepareJ18FinalRenderJob(
      "project-j18", "revision-j18", "render-intent:j18-budget-v1", "purpose:render",
      undefined, { maximumInputBytes: 1, maximumOutputBytes: 1024 },
    );

    expect(calls[0]?.url).toBe("https://media.example.test/dev/v1/projects/project-j18/revisions/revision-j18?prepareRender=j18&requestId=render-intent%3Aj18-budget-v1&purposeRef=purpose%3Arender&maximumInputBytes=1&maximumOutputBytes=1024");
    expect(preparation.resourceBudget).toMatchObject({ maximumInputBytes: 1, maximumOutputBytes: 1024 });
    await expect(client.prepareJ18FinalRenderJob(
      "project-j18", "revision-j18", "render-intent:j18-budget-v1", "purpose:render",
      undefined, { maximumInputBytes: 1 },
    )).rejects.toThrow(/does not join/u);
    expect(calls).toHaveLength(2);
  });

  it("rejects J18 caller ceilings outside the DEV host bounds before dispatch", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(preparedJ18Response()));
    const client = clientWith(fetchImpl);

    await expect(client.prepareJ18FinalRenderJob(
      "project-j18", "revision-j18", "render-intent:j18-limit-v1", "purpose:render",
      undefined, { maximumOutputBytes: 1_073_741_825 },
    )).rejects.toThrow(/within the DEV ceiling/u);
    expect(calls).toHaveLength(0);
  });

  it("rejects J18 preparations that change fixed deadline, attempt, or cost fingerprint fields", async () => {
    const mismatchedPreparations = [
      { deadline: { maximumDurationMs: 60_001 } },
      { resourceBudget: {
        maximumInputBytes: 268_435_456,
        maximumOutputBytes: 1_073_741_824,
        maximumAttempts: 2,
        maximumCostUnits: 0,
      } },
      { resourceBudget: {
        maximumInputBytes: 268_435_456,
        maximumOutputBytes: 1_073_741_824,
        maximumAttempts: 1,
        maximumCostUnits: 1,
      } },
    ];

    for (const mismatch of mismatchedPreparations) {
      const { fetchImpl, calls } = recordedFetch(() => jsonResponse(preparedJ18Response(mismatch)));
      const client = clientWith(fetchImpl);
      await expect(client.prepareJ18FinalRenderJob(
        "project-j18", "revision-j18", "render-intent:j18-fixed-fields-v1", "purpose:render",
      )).rejects.toThrow(/does not join/u);
      expect(calls).toHaveLength(1);
    }
  });

  it("does not submit a prepared J18 render without exact user confirmation", async () => {
    const { fetchImpl, calls } = recordedFetch((url) => url.includes("/dev/v1/projects/")
      ? jsonResponse(preparedJ18Response())
      : jsonResponse({ outcome: "invalid" }, 202));
    const client = clientWith(fetchImpl);
    const preparation = await client.prepareJ18FinalRenderJob(
      "project-j18", "revision-j18", "render-intent:j18-client-v1", "purpose:render",
    );

    expect(() => client.submitPreparedFinalRenderJob(preparation, {
      confirmed: true, effectDigest: renderDigest("f"),
    })).toThrow(/explicit confirmation of the exact prepared effect digest/u);
    expect(calls).toHaveLength(1);
  });

  it("sends the exact stable job.submit.v1 body to /api/v2/jobs under configured identity", async () => {
    const expectedSubmission = createFinalRenderJobSubmission(finalRenderInput());
    const { fetchImpl, calls } = recordedFetch(() =>
      jsonResponse(acknowledgedRenderSubmission(expectedSubmission), 202));
    const client = clientWith(fetchImpl);

    const result = await client.submitFinalRenderJob(finalRenderInput());

    expect(result.outcome).toBe("REQUEST_ACKNOWLEDGED");
    expect(calls).toHaveLength(1);
    const [call] = calls;
    expect(call?.url).toBe("https://media.example.test/api/v2/jobs");
    expect(JSON.parse(String(call?.init.body))).toEqual(expectedSubmission);
    const headers = new Headers(call?.init.headers);
    expect(headers.get("Content-Type")).toBe("application/json");
    expect(headers.get("X-Request-ID")).toBe(expectedSubmission.requestId);
    expect(headers.get("X-Tenant-ID")).toBe("tenant-1");
    expect(headers.get("X-Principal-Id")).toBe("principal-1");
    expect(headers.get("Authorization")).toBe("Bearer bearer-secret");
    expect(headers.has("Idempotency-Key")).toBe(false);
    expect(call?.init.redirect).toBe("error");
  });

  it.each([
    ["tenant", finalRenderInput("tenant-other", "principal-1")],
    ["principal", finalRenderInput("tenant-1", "principal-other")],
  ])("rejects a canonical render input with a mismatched configured %s before dispatch", async (_field, input) => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse({ outcome: "invalid" }, 202));
    const result = await clientWith(fetchImpl).submitFinalRenderJob(input);

    expect(result).toMatchObject({
      outcome: "NOT_ADMITTED",
      requestId: input.requestId,
    });
    expect(calls).toHaveLength(0);
  });

  it("passes typed HTTP 422 REJECTED and HTTP 503 UNKNOWN_OUTCOME bodies to the recorder parser", async () => {
    const rejected = (requestId: string) => ({
      operationRef: "media.operation.job.submit.v1",
      operationVersion: 1,
      outcome: "REJECTED",
      requestId,
      requestFingerprint: renderDigest("f"),
      observedAt: timestamp,
      error: { code: "PLAN_NOT_CURRENT", message: "Resolved plan is stale" },
    });
    const unknown = (requestId: string) => ({
      operationRef: "media.operation.job.submit.v1",
      operationVersion: 1,
      outcome: "UNKNOWN_OUTCOME",
      requestId,
      requestFingerprint: renderDigest("f"),
      observedAt: timestamp,
      uncertaintyReason: "Admission could not be confirmed",
    });
    const statuses = [
      { status: 422, body: rejected, expected: "NOT_ADMITTED" },
      { status: 503, body: unknown, expected: "OUTCOME_UNKNOWN" },
    ] as const;

    for (const testCase of statuses) {
      const { fetchImpl } = recordedFetch(() => jsonResponse(testCase.body("render-intent:client-test-v1"), testCase.status));
      const result = await clientWith(fetchImpl).submitFinalRenderJob(finalRenderInput());
      expect(result.outcome).toBe(testCase.expected);
    }
  });

  it.each([
    [403, "RENDER_NOT_AUTHORIZED", "AUTHORIZATION"],
    [409, "IDEMPOTENCY_CONFLICT", "CONFLICT"],
  ] as const)("maps definite HTTP %s rejection to NOT_ADMITTED after dispatch", async (status, code, category) => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse({
      error: { code, message: "Submit was rejected before admission", retryable: false, category },
      meta: { correlationId: `corr-${status}` },
    }, status));
    const result = await clientWith(fetchImpl).submitFinalRenderJob(finalRenderInput());

    expect(result.outcome).toBe("NOT_ADMITTED");
    expect(calls).toHaveLength(1);
  });

  it("keeps a dispatched network failure or malformed 503 acknowledgement OUTCOME_UNKNOWN", async () => {
    const networkFailure = recordedFetch(() => { throw new TypeError("connection reset"); });
    const networkResult = await clientWith(networkFailure.fetchImpl).submitFinalRenderJob(finalRenderInput());
    expect(networkResult.outcome).toBe("OUTCOME_UNKNOWN");
    expect(networkFailure.calls[0]?.url).toBe("https://media.example.test/api/v2/jobs");

    const submission = createFinalRenderJobSubmission(finalRenderInput());
    const wrongStatusOutcome = acknowledgedRenderSubmission(submission);
    const malformed503 = recordedFetch(() => jsonResponse(wrongStatusOutcome, 503));
    const malformedResult = await clientWith(malformed503.fetchImpl).submitFinalRenderJob(finalRenderInput());
    expect(malformedResult.outcome).toBe("OUTCOME_UNKNOWN");
  });
});

describe("MediaCanonicalClient final-render status readback", () => {
  const expectedRequestId = "render-intent:client-test-v1";
  const expectedFingerprint = renderDigest("e");
  const renderJob = (overrides: Record<string, unknown> = {}) => job({
    jobId: "job-render-1",
    requestId: expectedRequestId,
    jobType: "RENDER",
    status: "COMPLETED",
    requestFingerprint: expectedFingerprint,
    ...overrides,
  });

  it("returns only the status after matching v2 job and authenticated scope identities", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(renderJob(), 200));
    const client = clientWith(fetchImpl);

    const status = await client.getFinalRenderJobStatus(
      "job-render-1", expectedRequestId, expectedFingerprint,
    );

    expect(status).toBe("COMPLETED");
    expect(status).not.toBe("PUBLISHED");
    expect(calls).toHaveLength(1);
    expect(calls[0]?.url).toBe("https://media.example.test/api/v2/jobs/job-render-1");
    const headers = new Headers(calls[0]?.init.headers);
    expect(headers.get("X-Tenant-ID")).toBe("tenant-1");
    expect(headers.get("X-Principal-Id")).toBe("principal-1");
    expect(headers.get("Authorization")).toBe("Bearer bearer-secret");
  });

  it.each([
    ["requestId", { requestId: "render-intent:other" }, /requestId does not match/u],
    ["requestFingerprint", { requestFingerprint: renderDigest("f") }, /requestFingerprint does not match/u],
    ["job type", { jobType: "TRANSCODE" }, /must identify a RENDER job/u],
    ["tenant", { tenantId: "tenant-other" }, /outside the caller's tenant and principal scope/u],
  ])("rejects a final-render status readback with mismatched %s", async (_field, override, message) => {
    const { fetchImpl } = recordedFetch(() => jsonResponse(renderJob(override), 200));
    const client = clientWith(fetchImpl);
    await expect(client.getFinalRenderJobStatus(
      "job-render-1", expectedRequestId, expectedFingerprint,
    )).rejects.toThrow(message);
  });
});

describe("MediaCanonicalClient PDP-1 final-render readback", () => {
  const expectedRequestId = "render-intent:client-test-v1";
  const expectedFingerprint = renderDigest("e");
  const sourceRef = { tenantId: "tenant-1", artifactId: "source-1", versionId: "source-version-1" };
  const mappingFor = (status: string, finality: string, isJ18 = false) => {
    if (status === "COMPLETED" && finality === "PUBLISHED") return {
      disposition: "EXACT_CANONICAL_STATE",
      canonicalStateRef: ".product-experience/pdp-1-domain-data/states.yaml#stateMachines/media-job/stateDefinitions/COMPLETED",
      reason: isJ18
        ? "RENDER completion is canonical only when the typed J18 result is joined to the exact request, job revision, successful attempt fence, immutable project revision, timeline, source and plan/profile versions, required output slot, registered artifact digest, decode/probe evidence, current per-source rights decisions, and result authority."
        : "RENDER completion is canonical only when the typed recorder result is joined to the exact request, job revision, successful attempt fence, immutable source and plan/profile versions, required output slot, registered artifact digest, decode/probe evidence, current per-source rights decisions, and result authority.",
    };
    if (status === "COMPLETED") return {
      disposition: "NOT_MAPPED_RUNTIME_ONLY",
      reason: "The stored response does not establish verified outputs are registered and satisfy the accepted result contract required by PDP-1 COMPLETED.",
    };
    if (status === "OUTCOME_UNKNOWN") return {
      disposition: "EXACT_CANONICAL_STATE",
      canonicalStateRef: ".product-experience/pdp-1-domain-data/states.yaml#stateMachines/media-job/stateDefinitions/OUTCOME_UNKNOWN",
      reason: "Both source and PDP-1 explicitly preserve uncertainty that an external effect may have occurred without a known result; this does not establish completion, failure, replay safety, or provider reconciliation.",
    };
    if (status === "RUNNING") return {
      disposition: "NOT_MAPPED_RUNTIME_ONLY",
      reason: "The stored status has no fenced current attempt or admitted-stage evidence; PDP-1 RUNNING requires a current fenced attempt executing an admitted stage.",
    };
    throw new Error(`No P1 fixture mapping for ${status}`);
  };
  const recorderResult = (overrides: Record<string, unknown> = {}) => ({
    schemaVersion: "media.recorder.render-result.v2",
    requestId: expectedRequestId,
    requestFingerprint: "e".repeat(64),
    logicalJobId: "job-render-1",
    jobRevisionRef: { tenantId: "tenant-1", jobId: "job-render-1", revision: 7 },
    sourceSnapshotId: "snapshot-1",
    sourceSnapshotDigest: renderDigest("c"),
    exactSourceVersionRefs: [sourceRef],
    resolvedPlanRef: { tenantId: "tenant-1", planId: "plan-1" },
    resolvedPlanVersionRef: { tenantId: "tenant-1", planId: "plan-1", fingerprint: renderDigest("a") },
    renderProfileRef: "media.render-profile.final.v1",
    renderProfileVersionRef: {
      profileRef: "media.render-profile.final.v1", profileVersion: "1.0.0",
      profileVersionRef: "render-profile-version:1", configurationDigest: renderDigest("d"),
    },
    expectedOutputSlotRef: "recorder-output-slot:final-v1",
    artifactVersionRef: { artifactId: "out-1", versionId: "outv-1" },
    contentDigest: "f".repeat(64),
    registrationReceiptRef: {
      owner: "media_processing_attempt_outputs", tenantId: "tenant-1", jobId: "job-render-1",
      attemptNumber: 2, artifactVersionRef: { artifactId: "out-1", versionId: "outv-1" },
    },
    decoderProbeEvidenceRef: "decoder-probe-evidence:1",
    purposeBinding: { purpose: "recording production", purposeRef: "purpose:recording-production-v1" },
    sourceRightsDecisionRefs: [{
      authorityId: "rights-authority-1", decisionId: "rights-decision-1", exactSourceArtifactVersionRef: sourceRef,
      purpose: "recording production", verifiedAt: timestamp, expiresAt: "2026-11-30T12:00:00.000Z", revocationEpoch: 0,
    }],
    resultAuthorityRef: {
      owner: "media_processing_jobs", tenantId: "tenant-1", jobId: "job-render-1",
      revision: 7, attemptNumber: 2, fencingToken: 9,
    },
    ...overrides,
  });
  const captionCompanion = () => {
    const artifactVersionRef = { tenantId: "tenant-1", artifactId: "caption-output", versionId: "caption-v1" };
    return {
      kind: "CAPTION_WEBVTT_SIDECAR",
      expectedOutputSlotRef: "recorder-output-slot:final-v1",
      tenantId: "tenant-1",
      artifactVersionRef,
      contentDigest: "a".repeat(64),
      exactCaptionSourceVersionRefs: [sourceRef],
      captionCueTimingDigest: renderDigest("b"),
      registrationReceiptRef: {
        owner: "media_processing_attempt_outputs", tenantId: "tenant-1", jobId: "job-render-1",
        attemptNumber: 2, artifactVersionRef,
      },
    };
  };
  const j18CaptionCompanion = () => ({
    ...captionCompanion(),
    expectedOutputSlotRef: "j18-output-slot:1",
  });
  const j18Result = (overrides: Record<string, unknown> = {}) => {
    const base = recorderResult();
    const artifactVersionRef = { tenantId: "tenant-1", artifactId: "j18-out-1", versionId: "j18-outv-1" };
    return {
      ...base,
      schemaVersion: "media.render-result-contract.j18-multitrack-master.v1",
      projectRevisionRef: { tenantId: "tenant-1", projectId: "project-j18", revisionId: "revision-j18" },
      timelineRef: {
        tenantId: "tenant-1", projectId: "project-j18", timelineId: "timeline-j18",
        semanticVersionId: "timeline-semantic-j18",
      },
      renderProfileRef: "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25",
      renderProfileVersionRef: {
        profileRef: "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25",
        profileVersion: "1", profileVersionRef: "media.profile-version.j18:1", configurationDigest: renderDigest("d"),
      },
      purposeBinding: { purpose: "media.recording.render", purposeRef: "purpose-render" },
      sourceRightsDecisionRefs: base.sourceRightsDecisionRefs.map((right) => ({
        ...right, purpose: "media.recording.render",
      })),
      expectedOutputSlotRef: "j18-output-slot:1",
      artifactVersionRef,
      registrationReceiptRef: {
        owner: "media_processing_attempt_outputs", tenantId: "tenant-1", jobId: "job-render-1",
        attemptNumber: 2, artifactVersionRef,
      },
      companionArtifacts: [j18CaptionCompanion()],
      ...overrides,
    };
  };
  const j18InspectResult = (resultOverrides: Record<string, unknown> = {}) => ({
      outputVersionRefs: ["media-artifact-version:v1:ajE4LW91dC0x:ajE4LW91dHYtMQ"],
      j18MultitrackRenderResult: j18Result(resultOverrides),
    });
  const observed = (options: {
    finality?: string;
    status?: string;
    mappingDisposition?: string;
    result?: Record<string, unknown>;
    job?: Record<string, unknown>;
    envelope?: Record<string, unknown>;
    readObservation?: Record<string, unknown>;
  } = {}) => {
    const finality = options.finality ?? "PUBLISHED";
    const status = options.status ?? "COMPLETED";
    const result = options.result ?? {
      outputVersionRefs: ["media-artifact-version:v1:b3V0LTE:b3V0di0x"],
      recorderRenderResult: recorderResult(),
    };
    const mapping = mappingFor(status, finality,
      Object.hasOwn(result, "j18MultitrackRenderResult"));
    return {
      outcome: "OBSERVED",
      operationRef: "media.operation-slice.inspect-job",
      operationVersion: 1,
      tenantId: "tenant-1",
      principalId: "principal-1",
      job: {
        jobId: "job-render-1", requestId: expectedRequestId, tenantId: "tenant-1", principalId: "principal-1",
        artifactId: "", jobType: "RENDER", providerId: null, status,
        createdAt: timestamp, startedAt: timestamp, completedAt: status === "COMPLETED" ? timestamp : null,
        result, failureCode: null, version: 7, requestFingerprint: expectedFingerprint,
        ...options.job,
      },
      readObservation: {
        tenantId: "tenant-1", principalId: "principal-1", readVersion: 7,
        resultDigest: renderDigest("a"), observedAt: timestamp,
        readAuthorityRef: inspectReadAuthorityRef, effectFinality: finality,
        canonicalStateMapping: {
          sourceStatus: status,
          ...mapping,
          ...(options.mappingDisposition ? { disposition: options.mappingDisposition } : {}),
        },
        ...options.readObservation,
      },
      ...options.envelope,
    };
  };

  it("returns typed recorder output only for PUBLISHED with exact result, fence, source, and scope joins", async () => {
    const { fetchImpl, calls } = recordedFetch(async () => jsonResponse(await withInspectResultDigest(observed()), 200));
    const client = clientWith(fetchImpl);
    const readback = await client.getFinalRenderJobReadback("job-render-1", expectedRequestId, expectedFingerprint);

    expect(readback.outcome).toBe("OBSERVED");
    if (readback.outcome !== "OBSERVED" || readback.readObservation.effectFinality !== "PUBLISHED") {
      throw new Error("Expected a PUBLISHED final-render readback.");
    }
    const publishedResult = readback.recorderRenderResult;
    if (!publishedResult) throw new Error("PUBLISHED readback omitted its typed render result.");
    expect(publishedResult.schemaVersion).toBe("media.recorder.render-result.v2");
    expect(publishedResult.resultAuthorityRef.fencingToken).toBe(9);
    expect(publishedResult.artifactVersionRef).toEqual({ artifactId: "out-1", versionId: "outv-1" });
    expect(readback.outcome === "OBSERVED" ? readback.job.artifactId : undefined).toBe("");
    expect(calls).toHaveLength(1);
    expect(calls[0]?.url).toBe("https://media.example.test/api/v2/jobs/job-render-1");
  });

  it("accepts only the exact completed PUBLISHED J-18 profile and joins its project, timeline, output, and rights", async () => {
    const { fetchImpl } = recordedFetch(async () => jsonResponse(await withInspectResultDigest(observed({
      result: j18InspectResult(),
    })), 200));
    const readback = await clientWith(fetchImpl).getFinalRenderJobReadback(
      "job-render-1", expectedRequestId, expectedFingerprint,
    );
    expect(readback).toMatchObject({
      outcome: "OBSERVED",
      readObservation: { effectFinality: "PUBLISHED" },
      j18MultitrackRenderResult: {
        schemaVersion: "media.render-result-contract.j18-multitrack-master.v1",
        renderProfileRef: "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25",
        projectRevisionRef: { tenantId: "tenant-1", projectId: "project-j18", revisionId: "revision-j18" },
        timelineRef: { projectId: "project-j18", timelineId: "timeline-j18" },
        artifactVersionRef: { tenantId: "tenant-1", artifactId: "j18-out-1", versionId: "j18-outv-1" },
      },
    });
    if (readback.outcome !== "OBSERVED" || readback.readObservation.effectFinality !== "PUBLISHED") {
      throw new Error("Expected a PUBLISHED J-18 readback.");
    }
    const result = readback.j18MultitrackRenderResult;
    if (!result) throw new Error("PUBLISHED readback omitted its J-18 render result.");
    expect(result.companionArtifacts).toHaveLength(1);
    expect("recorderRenderResult" in readback).toBe(false);
  });

  it.each([
    ["wrong result schema", { schemaVersion: "media.recorder.render-result.v2" }, /schemaVersion is unsupported/u],
    ["wrong J-18 profile", { renderProfileRef: "media.render-profile.final.v1" }, /J-18 render profile does not match/u],
    ["wrong processing purpose", {
      purposeBinding: { purpose: "recording production", purposeRef: "purpose:other" },
      sourceRightsDecisionRefs: recorderResult().sourceRightsDecisionRefs,
    }, /J-18 processing purpose does not match/u],
    ["wrong processing purpose reference", {
      purposeBinding: { purpose: "media.recording.render", purposeRef: "purpose:other" },
    }, /J-18 processing purpose reference does not match/u],
    ["wrong project tenant", { projectRevisionRef: { tenantId: "tenant-other", projectId: "project-j18", revisionId: "revision-j18" } }, /J-18 project tenant join does not match/u],
    ["wrong timeline project", { timelineRef: { tenantId: "tenant-1", projectId: "project-other", timelineId: "timeline-j18", semanticVersionId: "timeline-semantic-j18" } }, /J-18 timeline project join does not match/u],
    ["wrong attempt fence", { resultAuthorityRef: { owner: "media_processing_jobs", tenantId: "tenant-1", jobId: "job-render-1", revision: 7, attemptNumber: 3, fencingToken: 9 } }, /attempt fence join does not match/u],
  ])("rejects a PUBLISHED J-18 result with %s", async (_label, override, message) => {
    const { fetchImpl } = recordedFetch(async () => jsonResponse(await withInspectResultDigest(observed({
      result: j18InspectResult(override as Record<string, unknown>),
    })), 200));
    await expect(clientWith(fetchImpl).getFinalRenderJobReadback(
      "job-render-1", expectedRequestId, expectedFingerprint,
    )).rejects.toThrow(message);
  });

  it("does not expose a typed J-18 result without PUBLISHED finality", async () => {
    const { fetchImpl } = recordedFetch(async () => jsonResponse(await withInspectResultDigest(observed({
      status: "RUNNING", finality: "EFFECT_MAY_BE_ACTIVE", result: j18InspectResult(),
    })), 200));
    await expect(clientWith(fetchImpl).getFinalRenderJobReadback(
      "job-render-1", expectedRequestId, expectedFingerprint,
    )).rejects.toThrow(/cannot be exposed without PUBLISHED finality/u);
  });

  it.each(["exact", "bad MP4 digest", "bad WebVTT digest"])(
    "reads the J-18 MP4 and required caption companion through the authenticated client (%s)", async (mode) => {
      const video = Uint8Array.of(5, 6, 7, 8);
      const captions = new TextEncoder().encode("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nFixture caption\n");
      const videoDigest = createHash("sha256").update(video).digest("hex");
      const captionDigest = createHash("sha256").update(captions).digest("hex");
      const selectedVideoDigest = mode === "bad MP4 digest" ? "0".repeat(64) : videoDigest;
      const selectedCaptionDigest = mode === "bad WebVTT digest" ? "0".repeat(64) : captionDigest;
      const j18 = j18Result({
        contentDigest: selectedVideoDigest,
        companionArtifacts: [{ ...j18CaptionCompanion(), contentDigest: selectedCaptionDigest }],
      });
      const config = {
        baseUrl: "http://127.0.0.1:8080", tenantId: "tenant-1",
        defaultHeaders: { "X-Principal-Id": "principal-1" }, getAccessToken: () => "bearer-secret",
        fetchImpl: undefined as unknown as typeof fetch,
      };
      const calls: { url: string; init: RequestInit }[] = [];
      config.fetchImpl = (async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input);
        const request = init ?? {};
        calls.push({ url, init: request });
        if (url.endsWith("/api/v2/jobs/job-render-1")) {
          return jsonResponse(await withInspectResultDigest(observed({
            result: j18InspectResult(j18 as Record<string, unknown>),
          })));
        }
        const captionMetadata = url.endsWith("/dev/v1/artifacts/caption-output/metadata?versionId=caption-v1");
        const videoMetadata = url.endsWith("/dev/v1/artifacts/j18-out-1/metadata?versionId=j18-outv-1");
        if (captionMetadata || videoMetadata) return jsonResponse({
          operationRef: "media.operation-slice.inspect-artifact-version", outcome: "SUCCEEDED", observedAt: timestamp,
          outputs: [
            { artifactType: "authorized-artifact-version-summary", payload: {
              artifactId: videoMetadata ? "j18-out-1" : "caption-output",
              versionId: videoMetadata ? "j18-outv-1" : "caption-v1",
              declaredMediaType: videoMetadata ? "video/mp4" : "text/vtt",
              declaredByteLength: videoMetadata ? video.length : captions.length,
            } },
            { artifactType: "integrity-and-lifecycle-disposition", payload: { value: {
              integrityDisposition: "UNKNOWN", lifecycleDisposition: "UNKNOWN",
            } } },
          ],
        });
        const videoContent = url.endsWith("/dev/v1/artifacts/j18-out-1/content?versionId=j18-outv-1");
        const expectedDigest = videoContent ? selectedVideoDigest : selectedCaptionDigest;
        expect(new Headers(request.headers).get("If-Match")).toBe(`sha256:${expectedDigest}`);
        return new Response(videoContent ? video : captions, {
          headers: { "Content-Type": videoContent ? "video/mp4" : "text/vtt" },
        });
      }) as typeof fetch;
      const canonical = createMediaCanonicalClient(config);
      const readback = await canonical.getFinalRenderJobReadback(
        "job-render-1", expectedRequestId, expectedFingerprint,
      );
      const playback = new MediaDevOnlyProjectRenderClient(config).readJ18MultitrackPlaybackBundle(readback);
      if (mode === "exact") await expect(playback).resolves.toEqual({ video, captions });
      else await expect(playback).rejects.toThrow(/digest does not match/u);
      const paths = calls.map(({ url }) => url.slice(config.baseUrl.length));
      expect(paths).toHaveLength(5);
      expect(paths).toEqual(expect.arrayContaining([
        "/api/v2/jobs/job-render-1",
        "/dev/v1/artifacts/j18-out-1/metadata?versionId=j18-outv-1",
        "/dev/v1/artifacts/caption-output/metadata?versionId=caption-v1",
        "/dev/v1/artifacts/j18-out-1/content?versionId=j18-outv-1",
        "/dev/v1/artifacts/caption-output/content?versionId=caption-v1",
      ]));
    },
  );

  it.each(["missing companion", "recorder result instead of J-18"])(
    "refuses J-18 playback when the %s", async (mode) => {
      const { fetchImpl, calls } = recordedFetch(async () => jsonResponse(await withInspectResultDigest(observed({
        result: mode === "missing companion"
          ? j18InspectResult({ companionArtifacts: [] })
          : undefined,
      }))));
      const config = {
        baseUrl: "http://127.0.0.1:8080", tenantId: "tenant-1",
        defaultHeaders: { "X-Principal-Id": "principal-1" }, getAccessToken: () => "bearer-secret", fetchImpl,
      };
      const readback = await createMediaCanonicalClient(config).getFinalRenderJobReadback(
        "job-render-1", expectedRequestId, expectedFingerprint,
      );
      await expect(new MediaDevOnlyProjectRenderClient(config).readJ18MultitrackPlaybackBundle(readback))
        .rejects.toThrow(/J-18 playback requires a PUBLISHED canonical result/u);
      expect(calls).toHaveLength(1);
    },
  );

  it.each([
    ["exact", { companionArtifacts: [captionCompanion()] }, true],
    ["different source snapshot", { sourceSnapshotDigest: renderDigest("9") }, false],
    ["different profile version", {
      renderProfileVersionRef: {
        ...recorderResult().renderProfileVersionRef, profileVersionRef: "render-profile-version:other",
      },
    }, false],
  ])("reads the published recorder output against its durable admission: %s", async (_label, overrides, exact) => {
    const input = finalRenderInput();
    const submission = createFinalRenderJobSubmission(input);
    const { fetchImpl, calls } = recordedFetch(async (_url, init) => {
      if (init.method === "POST") return jsonResponse(acknowledgedRenderSubmission(submission), 202);
      return jsonResponse(await withInspectResultDigest(observed({
        result: {
          outputVersionRefs: ["media-artifact-version:v1:b3V0LTE:b3V0di0x"],
          recorderRenderResult: recorderResult(overrides),
        },
      })));
    });
    const client = clientWith(fetchImpl);
    const admission = await client.submitFinalRenderJob(input);
    if (admission.outcome !== "REQUEST_ACKNOWLEDGED") throw new Error("Expected durable recorder admission.");

    const result = readFinalRenderJobOutcome(admission, client);
    if (exact) {
      await expect(result).resolves.toMatchObject({
        outcome: "OBSERVED",
        readObservation: { effectFinality: "PUBLISHED" },
        recorderRenderResult: {
          artifactVersionRef: { artifactId: "out-1", versionId: "outv-1" },
          companionArtifacts: [captionCompanion()],
        },
      });
    } else {
      await expect(result).rejects.toThrow(/acknowledged source snapshot and profile/u);
    }
    expect(calls.map((call) => [call.init.method, call.url])).toEqual([
      ["POST", "https://media.example.test/api/v2/jobs"],
      ["GET", "https://media.example.test/api/v2/jobs/job-render-1"],
    ]);
  });

  it.each([
    ["exact source snapshot and profile", {}, true],
    ["different source snapshot", { sourceSnapshotDigest: renderDigest("9") }, false],
    ["different profile version reference", {
      renderProfileVersionRef: {
        profileRef: "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25",
        profileVersion: "1", profileVersionRef: "media.profile-version.other:1", configurationDigest: renderDigest("d"),
      },
    }, false],
  ])("joins J-18 readback to the acknowledged %s", async (_label, j18Overrides, exact) => {
    const input = {
      ...finalRenderInput(),
      sourceSnapshot: {
        ...finalRenderInput().sourceSnapshot,
        projectBacked: true,
        projectRevisionRef: {
          objectType: "media.domain.project-revision" as const,
          identity: { tenantId: "tenant-1", projectId: "project-j18", revisionId: "revision-j18" },
        },
      },
      profile: {
        profileRef: "media.studio.profile.dev-j18-multitrack-master-h264-aac-cfr25",
        profileVersion: "1", profileVersionRef: "media.profile-version.j18:1", configurationDigest: renderDigest("d"),
      },
    };
    const submission = createFinalRenderJobSubmission(input);
    const { fetchImpl } = recordedFetch(async (_url, init) => {
      if (init.method === "POST") return jsonResponse(acknowledgedRenderSubmission(submission), 202);
      return jsonResponse(await withInspectResultDigest(observed({
        result: j18InspectResult(j18Overrides as Record<string, unknown>),
      })));
    });
    const client = clientWith(fetchImpl);
    const admission = await client.submitFinalRenderJob(input);
    if (admission.outcome !== "REQUEST_ACKNOWLEDGED") throw new Error("Expected durable J-18 admission.");
    const result = readFinalRenderJobOutcome(admission, client);
    if (exact) {
      await expect(result).resolves.toMatchObject({
        outcome: "OBSERVED", readObservation: { effectFinality: "PUBLISHED" },
        j18MultitrackRenderResult: { renderProfileRef: input.profile.profileRef },
      });
    } else {
      await expect(result).rejects.toThrow(/acknowledged source snapshot and profile/u);
    }
  });

  it.each(["exact", "wrong bytes", "wrong metadata version"])(
    "reads only the published recorder playback artifact (%s)", async (mode) => {
      const input = finalRenderInput();
      const submission = createFinalRenderJobSubmission(input);
      const bytes = Uint8Array.of(1, 2, 3);
      const contentDigest = createHash("sha256").update(bytes).digest("hex");
      const metadataPath = "/dev/v1/artifacts/out-1/metadata?versionId=outv-1";
      const contentPath = "/dev/v1/artifacts/out-1/content?versionId=outv-1";
      const { fetchImpl, calls } = recordedFetch(async (url, init) => {
        if (init.method === "POST") return jsonResponse(acknowledgedRenderSubmission(submission), 202);
        if (url.endsWith("/api/v2/jobs/job-render-1")) {
          return jsonResponse(await withInspectResultDigest(observed({
            result: { outputVersionRefs: ["media-artifact-version:v1:b3V0LTE:b3V0di0x"],
              recorderRenderResult: recorderResult({ contentDigest }) },
          })));
        }
        if (url.endsWith(metadataPath)) return jsonResponse({
          operationRef: "media.operation-slice.inspect-artifact-version", outcome: "SUCCEEDED", observedAt: timestamp,
          outputs: [
            { artifactType: "authorized-artifact-version-summary", payload: { artifactId: "out-1",
              versionId: mode === "wrong metadata version" ? "different-version" : "outv-1",
              declaredMediaType: "video/mp4", declaredByteLength: bytes.length } },
            { artifactType: "integrity-and-lifecycle-disposition", payload: { value: {
              integrityDisposition: "UNKNOWN", lifecycleDisposition: "UNKNOWN",
            } } },
          ],
        });
        expect(url).toBe(`http://127.0.0.1:8080${contentPath}`);
        expect(new Headers(init.headers).get("If-Match")).toBe(`sha256:${contentDigest}`);
        return new Response(mode === "wrong bytes" ? Uint8Array.of(1, 2, 4) : bytes,
          { headers: { "Content-Type": "video/mp4", "Content-Length": String(bytes.length) } });
      });
      const config = { baseUrl: "http://127.0.0.1:8080", tenantId: "tenant-1",
        defaultHeaders: { "X-Principal-Id": "principal-1" }, getAccessToken: () => "bearer-secret", fetchImpl };
      const canonical = createMediaCanonicalClient(config);
      const admission = await canonical.submitFinalRenderJob(input);
      if (admission.outcome !== "REQUEST_ACKNOWLEDGED") throw new Error("Expected durable admission.");
      const readback = await readFinalRenderJobOutcome(admission, canonical);

      const playback = new MediaDevOnlyProjectRenderClient(config).readRecorderPlayback(readback);
      if (mode === "exact") await expect(playback).resolves.toEqual(bytes);
      else await expect(playback).rejects.toThrow(mode === "wrong bytes" ? /digest does not match/u : /exact request/u);
      expect(calls.map(({ url }) => url.replace(config.baseUrl, ""))).toEqual([
        "/api/v2/jobs", "/api/v2/jobs/job-render-1", metadataPath,
        ...(mode === "wrong metadata version" ? [] : [contentPath]),
      ]);
    },
  );

  it.each(["exact", "absent", "wrong MIME", "wrong bytes"])(
    "reads only the published recorder WebVTT companion, including in the paired bundle (%s)", async (mode) => {
      const bytes = new TextEncoder().encode("WEBVTT\n\n");
      const contentDigest = createHash("sha256").update(bytes).digest("hex");
      const registration = { ...captionCompanion(), contentDigest };
      const video = Uint8Array.of(1, 2, 3);
      const videoDigest = createHash("sha256").update(video).digest("hex");
      const { fetchImpl, calls } = recordedFetch(async (url, init) => {
        if (url.endsWith("/api/v2/jobs/job-render-1")) return jsonResponse(await withInspectResultDigest(observed({
          result: { outputVersionRefs: ["media-artifact-version:v1:b3V0LTE:b3V0di0x"],
            recorderRenderResult: recorderResult({ contentDigest: videoDigest, companionArtifacts: mode === "absent" ? [] : [registration] }) },
        })));
        const captionMetadata = url.endsWith("/dev/v1/artifacts/caption-output/metadata?versionId=caption-v1");
        const videoMetadata = url.endsWith("/dev/v1/artifacts/out-1/metadata?versionId=outv-1");
        if (captionMetadata || videoMetadata) return jsonResponse({
          operationRef: "media.operation-slice.inspect-artifact-version", outcome: "SUCCEEDED", observedAt: timestamp,
          outputs: [
            { artifactType: "authorized-artifact-version-summary", payload: {
              artifactId: videoMetadata ? "out-1" : "caption-output",
              versionId: videoMetadata ? "outv-1" : "caption-v1",
              declaredMediaType: videoMetadata ? "video/mp4" : mode === "wrong MIME" ? "text/plain" : "text/vtt",
              declaredByteLength: videoMetadata ? video.length : bytes.length,
            } },
            { artifactType: "integrity-and-lifecycle-disposition", payload: { value: {
              integrityDisposition: "UNKNOWN", lifecycleDisposition: "UNKNOWN",
            } } },
          ],
        });
        if (url.endsWith("/dev/v1/artifacts/out-1/content?versionId=outv-1")) {
          expect(new Headers(init.headers).get("If-Match")).toBe(`sha256:${videoDigest}`);
          return new Response(video, { headers: { "Content-Type": "video/mp4" } });
        }
        expect(url).toBe("http://127.0.0.1:8080/dev/v1/artifacts/caption-output/content?versionId=caption-v1");
        expect(new Headers(init.headers).get("If-Match")).toBe(`sha256:${contentDigest}`);
        const responseBytes = mode === "wrong bytes" ? bytes.map((byte) => byte ^ 1) : bytes;
        return new Response(responseBytes, { headers: { "Content-Type": "text/vtt; charset=utf-8" } });
      });
      const config = { baseUrl: "http://127.0.0.1:8080", tenantId: "tenant-1",
        defaultHeaders: { "X-Principal-Id": "principal-1" }, getAccessToken: () => "bearer-secret", fetchImpl };
      const readback = await createMediaCanonicalClient(config)
        .getFinalRenderJobReadback("job-render-1", expectedRequestId, expectedFingerprint);
      const client = new MediaDevOnlyProjectRenderClient(config);
      const playback = client.readRecorderCaption(readback);
      if (mode === "absent") {
        await expect(playback).resolves.toBeUndefined();
        expect(calls).toHaveLength(1);
      } else if (mode === "wrong MIME") {
        await expect(playback).rejects.toThrow(/published text\/vtt/u);
        expect(calls).toHaveLength(2);
      } else if (mode === "wrong bytes") {
        await expect(playback).rejects.toThrow(/digest does not match/u);
        expect(calls).toHaveLength(3);
      } else {
        await expect(playback).resolves.toEqual(bytes);
        expect(calls).toHaveLength(3);
      }

      const bundle = client.readRecorderPlaybackBundle(readback, { maxVideoBytes: 8, maxCaptionBytes: 16 });
      if (mode === "exact") await expect(bundle).resolves.toEqual({ video, captions: bytes });
      else if (mode === "absent") await expect(bundle).resolves.toEqual({ video });
      else await expect(bundle).rejects.toThrow(mode === "wrong MIME" ? /published text\/vtt/u : /digest does not match/u);
    },
  );

  it("accepts a current published result with an empty companion list", async () => {
    const { fetchImpl } = recordedFetch(async () => jsonResponse(await withInspectResultDigest(observed({
      result: {
        outputVersionRefs: ["media-artifact-version:v1:b3V0LTE:b3V0di0x"],
        recorderRenderResult: recorderResult({ companionArtifacts: [] }),
      },
    }))));
    const readback = await clientWith(fetchImpl).getFinalRenderJobReadback("job-render-1", expectedRequestId, expectedFingerprint);
    expect(readback).toMatchObject({ outcome: "OBSERVED", recorderRenderResult: { companionArtifacts: [] } });
  });

  it.each([
    ["more than one sidecar", [captionCompanion(), captionCompanion()], /at most one/u],
    ["wrong output slot", [{ ...captionCompanion(), expectedOutputSlotRef: "slot:other" }], /companion output slot/u],
    ["wrong tenant", [{ ...captionCompanion(), tenantId: "tenant-other" }], /companion tenant/u],
    ["wrong attempt", [{
      ...captionCompanion(), registrationReceiptRef: { ...captionCompanion().registrationReceiptRef, attemptNumber: 3 },
    }], /companion attempt/u],
    ["wrong receipt version", [{
      ...captionCompanion(), registrationReceiptRef: {
        ...captionCompanion().registrationReceiptRef,
        artifactVersionRef: { ...captionCompanion().artifactVersionRef, versionId: "wrong-version" },
      },
    }], /companion receipt version/u],
    ["unbound exact source", [{
      ...captionCompanion(), exactCaptionSourceVersionRefs: [{ ...sourceRef, versionId: "wrong-version" }],
    }], /source manifest order/u],
    ["invalid timing digest", [{ ...captionCompanion(), captionCueTimingDigest: "invalid" }], /digest fields|length bounds/u],
  ])("rejects a published recorder companion with %s", async (_label, companionArtifacts, error) => {
    const { fetchImpl } = recordedFetch(async () => jsonResponse(await withInspectResultDigest(observed({
      result: {
        outputVersionRefs: ["media-artifact-version:v1:b3V0LTE:b3V0di0x"],
        recorderRenderResult: recorderResult({ companionArtifacts }),
      },
    }))));
    await expect(clientWith(fetchImpl).getFinalRenderJobReadback("job-render-1", expectedRequestId, expectedFingerprint))
      .rejects.toThrow(error);
  });

  it.each([
    ["unknown", { finality: "OUTCOME_UNKNOWN", status: "OUTCOME_UNKNOWN", result: { disposition: "RESULT_NOT_PRESENT" } }],
    ["unverified output", {
      finality: "OUTPUT_REGISTRATION_UNVERIFIED", mappingDisposition: "NOT_MAPPED_RUNTIME_ONLY",
      result: { disposition: "RENDER_RESULT_WITHHELD", reason: "PUBLISHED_FINALITY_NOT_ESTABLISHED" },
    }],
    ["active", { finality: "EFFECT_MAY_BE_ACTIVE", status: "RUNNING", result: { disposition: "RESULT_NOT_PRESENT" } }],
  ])("keeps %s readbacks non-published", async (_label, options) => {
    const { fetchImpl } = recordedFetch(async () => jsonResponse(await withInspectResultDigest(observed({
      ...options,
    })), 200));
    const readback = await clientWith(fetchImpl).getFinalRenderJobReadback(
      "job-render-1", expectedRequestId, expectedFingerprint,
    );
    expect(readback.outcome).toBe("OBSERVED");
    if (readback.outcome !== "OBSERVED") throw new Error("Expected an observed job.");
    expect(readback.readObservation.effectFinality).not.toBe("PUBLISHED");
    expect("recorderRenderResult" in readback).toBe(false);
  });

  it.each([
    ["status/finality", observed({ status: "RUNNING", finality: "NOT_TERMINAL" }), /status\/finality mapping/u],
    ["status/reason", observed({
      status: "RUNNING", finality: "EFFECT_MAY_BE_ACTIVE",
      readObservation: { canonicalStateMapping: {
        sourceStatus: "RUNNING", disposition: "NOT_MAPPED_RUNTIME_ONLY", reason: "generic host mapping",
      } },
    }), /canonical status reason/u],
  ])("rejects a noncanonical PDP-1 %s", async (_label, body, message) => {
    const { fetchImpl } = recordedFetch(async () => jsonResponse(await withInspectResultDigest(body), 200));
    await expect(clientWith(fetchImpl).getFinalRenderJobReadback(
      "job-render-1", expectedRequestId, expectedFingerprint,
    )).rejects.toThrow(message);
  });

  it.each([
    ["tenant scope", observed({ envelope: { tenantId: "tenant-other" } }), /envelope tenant scope does not match/u],
    ["principal scope", observed({ job: { principalId: "principal-other" } }), /job principal scope does not match/u],
    ["request identity", observed({ job: { requestId: "render-intent:other" } }), /request identity does not match/u],
    ["fingerprint", observed({ job: { requestFingerprint: renderDigest("f") } }), /request fingerprint does not match/u],
    ["result attempt", observed({ result: { outputVersionRefs: ["media-artifact-version:v1:b3V0LTE:b3V0di0x"], recorderRenderResult: recorderResult({
      resultAuthorityRef: { owner: "media_processing_jobs", tenantId: "tenant-1", jobId: "job-render-1", revision: 7, attemptNumber: 3, fencingToken: 9 },
    }) } }), /attempt fence join does not match/u],
    ["output ref", observed({ result: { outputVersionRefs: ["media-artifact-version:v1:b3V0LTE:b3V0di0y"], recorderRenderResult: recorderResult() } }), /registered output version join does not match/u],
  ])("rejects a PUBLISHED response with mismatched %s", async (_label, body, message) => {
    const { fetchImpl } = recordedFetch(async () => jsonResponse(await withInspectResultDigest(body), 200));
    await expect(clientWith(fetchImpl).getFinalRenderJobReadback(
      "job-render-1", expectedRequestId, expectedFingerprint,
    )).rejects.toThrow(message);
  });

  it.each([
    ["job observation", observed({ job: { providerId: "tampered-provider" } })],
    ["result content", observed({ result: { outputVersionRefs: ["media-artifact-version:v1:b3V0LTE:b3V0di0x"], recorderRenderResult: recorderResult({ contentDigest: "0".repeat(64) }) } })],
    ["read timestamp", observed({ readObservation: { observedAt: "2026-10-30T12:00:01.000Z" } })],
  ])("rejects changed %s when the canonical result digest is stale", async (_label, body) => {
    const { fetchImpl } = recordedFetch(() => jsonResponse(body, 200));
    await expect(clientWith(fetchImpl).getFinalRenderJobReadback(
      "job-render-1", expectedRequestId, expectedFingerprint,
    )).rejects.toThrow(/result digest does not match/u);
  });

  it("requires the exact inspect-job read authority reference", async () => {
    const body = observed({ readObservation: { readAuthorityRef: "media.authority.job-status-dimension-read.v1" } });
    const { fetchImpl } = recordedFetch(async () => jsonResponse(await withInspectResultDigest(body), 200));
    await expect(clientWith(fetchImpl).getFinalRenderJobReadback(
      "job-render-1", expectedRequestId, expectedFingerprint,
    )).rejects.toThrow(/inspect-job read authority does not match/u);
  });

  it.each([
    ["result not present", { disposition: "RESULT_NOT_PRESENT" }],
    ["result withheld", { disposition: "RENDER_RESULT_WITHHELD", reason: "PUBLISHED_FINALITY_NOT_ESTABLISHED" }],
  ])("rejects PUBLISHED when the recorder result is %s", async (_label, result) => {
    const body = observed({ result });
    const { fetchImpl } = recordedFetch(async () => jsonResponse(await withInspectResultDigest(body), 200));
    await expect(clientWith(fetchImpl).getFinalRenderJobReadback(
      "job-render-1", expectedRequestId, expectedFingerprint,
    )).rejects.toThrow(/PUBLISHED readback requires the exact typed recorder result/u);
  });

  it("rejects a typed recorder result disclosure whenever finality is not PUBLISHED", async () => {
    const body = observed({
      status: "RUNNING",
      finality: "EFFECT_MAY_BE_ACTIVE",
    });
    const { fetchImpl } = recordedFetch(async () => jsonResponse(await withInspectResultDigest(body), 200));
    await expect(clientWith(fetchImpl).getFinalRenderJobReadback(
      "job-render-1", expectedRequestId, expectedFingerprint,
    )).rejects.toThrow(/cannot be exposed without PUBLISHED finality/u);
  });

  it("rejects a nonempty job artifactId for RENDER and a blank artifactId for non-RENDER", async () => {
    const nonemptyRender = observed({ job: { artifactId: "out-1" } });
    const nonemptyRenderClient = clientWith(recordedFetch(
      async () => jsonResponse(await withInspectResultDigest(nonemptyRender), 200),
    ).fetchImpl);
    await expect(nonemptyRenderClient.getFinalRenderJobReadback(
      "job-render-1", expectedRequestId, expectedFingerprint,
    )).rejects.toThrow(/RENDER job artifactId must be empty/u);

    const blankNonRender = observed({ job: { jobType: "TRANSCODE", artifactId: "" } });
    const blankNonRenderClient = clientWith(recordedFetch(
      async () => jsonResponse(await withInspectResultDigest(blankNonRender), 200),
    ).fetchImpl);
    await expect(blankNonRenderClient.getFinalRenderJobReadback(
      "job-render-1", expectedRequestId, expectedFingerprint,
    )).rejects.toThrow(/job artifactId must be a non-empty string/u);
  });

  it("preserves PDP-1 absence and unavailable outcomes without implying publication", async () => {
    const absent = {
      outcome: "NOT_FOUND_IN_CALLER_SCOPE", operationRef: "media.operation-slice.inspect-job", operationVersion: 1,
      tenantId: "tenant-1", principalId: "principal-1", observationDisposition: "ABSENT_OR_INACCESSIBLE_IN_CALLER_SCOPE",
      observedAt: timestamp, effectFinality: "NOT_PROVEN_FROM_ABSENCE", errorCode: "JOB_NOT_FOUND",
    };
    const unavailable = {
      outcome: "OBSERVATION_UNAVAILABLE", operationRef: "media.operation-slice.inspect-job", operationVersion: 1,
      tenantId: "tenant-1", principalId: "principal-1", observationDisposition: "READ_UNAVAILABLE",
      observedAt: timestamp, effectFinality: "UNKNOWN", retryDisposition: "BOUNDED_REOBSERVATION_ONLY",
    };
    const absentClient = clientWith(recordedFetch(() => jsonResponse(absent, 404)).fetchImpl);
    const absentReadback = await absentClient.getFinalRenderJobReadback("job-render-1", expectedRequestId, expectedFingerprint);
    expect(absentReadback).toMatchObject({ outcome: "NOT_FOUND_IN_CALLER_SCOPE", effectFinality: "NOT_PROVEN_FROM_ABSENCE" });
    const unavailableClient = clientWith(recordedFetch(() => jsonResponse(unavailable, 200)).fetchImpl);
    const unavailableReadback = await unavailableClient.getFinalRenderJobReadback("job-render-1", expectedRequestId, expectedFingerprint);
    expect(unavailableReadback).toMatchObject({ outcome: "OBSERVATION_UNAVAILABLE", effectFinality: "UNKNOWN" });
  });

  it("rejects a typed absence envelope sent with an observed HTTP status", async () => {
    const absent = {
      outcome: "NOT_FOUND_IN_CALLER_SCOPE", operationRef: "media.operation-slice.inspect-job", operationVersion: 1,
      tenantId: "tenant-1", principalId: "principal-1", observationDisposition: "ABSENT_OR_INACCESSIBLE_IN_CALLER_SCOPE",
      observedAt: timestamp, effectFinality: "NOT_PROVEN_FROM_ABSENCE",
    };
    const { fetchImpl } = recordedFetch(() => jsonResponse(absent, 200));
    await expect(clientWith(fetchImpl).getFinalRenderJobReadback(
      "job-render-1", expectedRequestId, expectedFingerprint,
    )).rejects.toThrow(/HTTP status does not match/u);
  });
});

describe("MediaCanonicalClient job operations", () => {
  it("submits a job with idempotency key and binds scope + identity", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(job(), 202));
    const client = clientWith(fetchImpl);
    const accepted = await client.submitJob({
      requestId: "req-1", correlationId: "corr-1", artifactId: "art-1",
      jobType: "SPEECH_TO_TEXT", parameters: { languageTag: "en-US" },
      idempotencyKey: "idem-1",
    });
    expect(accepted.jobId).toBe("job-1");
    const [call] = calls;
    expect(call.url).toBe("https://media.example.test/api/v1/jobs");
    const headers = new Headers(call.init.headers);
    expect(headers.get("Idempotency-Key")).toBe("idem-1");
    expect(headers.get("Authorization")).toBe("Bearer bearer-secret");
    expect(headers.get("X-Tenant-ID")).toBe("tenant-1");
    expect(headers.get("X-Principal-Id")).toBe("principal-1");
    expect(call.init.redirect).toBe("error");
    const body = JSON.parse(String(call.init.body));
    expect(body.tenantId).toBe("tenant-1");
    expect(body.principalId).toBe("principal-1");
  });

  it("serializes caller-owned mutation data before asynchronous credential lookup", async () => {
    let releaseToken!: (value: string) => void;
    const token = new Promise<string>((resolve) => { releaseToken = resolve; });
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(job({
      requestId: "req-snapshot", artifactId: "art-1", jobType: "SPEECH_TO_TEXT", status: "ACCEPTED",
    }), 202));
    const client = createMediaCanonicalClient({
      baseUrl: "https://media.example.test",
      tenantId: "tenant-1",
      defaultHeaders: { "X-Principal-Id": "principal-1" },
      getAccessToken: () => token,
      fetchImpl,
    });
    const parameters = { languageTag: "en-US" };
    const pending = client.submitJob({
      requestId: "req-snapshot", correlationId: "corr-snapshot", artifactId: "art-1",
      jobType: "SPEECH_TO_TEXT", parameters, idempotencyKey: "idem-snapshot",
    });
    parameters.languageTag = "hi-IN";
    releaseToken("configured-token");

    await pending;
    expect(JSON.parse(String(calls[0]?.init.body)).parameters).toEqual({ languageTag: "en-US" });
  });

  it("keeps a dispatched submit with a cross-scope acknowledgement OUTCOME_UNKNOWN", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(job({ tenantId: "tenant-2" }), 202));
    const client = clientWith(fetchImpl);
    const failure = await client.submitJob({
      requestId: "req-1", correlationId: "corr-1", artifactId: "art-1",
      jobType: "TRANSCODE", idempotencyKey: "idem-cross-scope",
    }).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
    expect(failure).toMatchObject({ path: "/api/v1/jobs", requestKey: "idem-cross-scope" });
    expect(calls).toHaveLength(1);
  });

  it.each([
    ["request ID", { requestId: "req-other" }],
    ["artifact ID", { artifactId: "art-other" }],
    ["job type", { jobType: "VISION" }],
  ])("keeps a dispatched submit with a mismatched %s acknowledgement OUTCOME_UNKNOWN", async (_label, override) => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(job(override), 202));
    const client = clientWith(fetchImpl);
    const failure = await client.submitJob({
      requestId: "req-1", correlationId: "corr-1", artifactId: "art-1",
      jobType: "SPEECH_TO_TEXT", idempotencyKey: "idem-mismatched-ack",
    }).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
    expect((failure as MediaOperationAmbiguousError).path).toBe("/api/v1/jobs");
    expect(failure).toMatchObject({ requestKey: "idem-mismatched-ack" });
    expect(calls).toHaveLength(1);
  });

  it("preserves the server conflict for a changed payload reused with the same idempotency key", async () => {
    const calls: { init: RequestInit }[] = [];
    const fetchImpl = (async (_input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
      calls.push({ init: init ?? {} });
      if (calls.length === 1) return jsonResponse(job(), 202);
      return jsonResponse({
        error: { code: "IDEMPOTENCY_CONFLICT", message: "Request payload differs", retryable: false },
        meta: { correlationId: "corr-idempotency-conflict" },
      }, 409);
    }) as typeof fetch;
    const client = clientWith(fetchImpl);

    await client.submitJob({
      requestId: "req-1", correlationId: "corr-1", artifactId: "art-1",
      jobType: "SPEECH_TO_TEXT", parameters: { languageTag: "en-US" }, idempotencyKey: "stable-key",
    });
    const failure = await client.submitJob({
      requestId: "req-1", correlationId: "corr-1", artifactId: "art-1",
      jobType: "SPEECH_TO_TEXT", parameters: { languageTag: "hi-IN" }, idempotencyKey: "stable-key",
    }).then(
      () => { throw new Error("changed payload must be rejected by the server idempotency contract"); },
      (error: unknown) => error,
    );

    expect(failure).toBeInstanceOf(MediaClientError);
    expect((failure as MediaClientError).statusCode).toBe(409);
    expect((failure as MediaClientError).detail.category).toBe("CONFLICT");
    expect((failure as MediaClientError).detail.code).toBe("IDEMPOTENCY_CONFLICT");
    expect(calls).toHaveLength(2);
    expect(new Headers(calls[0]!.init.headers).get("Idempotency-Key")).toBe("stable-key");
    expect(new Headers(calls[1]!.init.headers).get("Idempotency-Key")).toBe("stable-key");
    expect(calls[0]!.init.body).not.toBe(calls[1]!.init.body);
  });

  it("rejects a job response outside the caller tenant/principal scope", async () => {
    const { fetchImpl } = recordedFetch(() =>
      jsonResponse(job({ tenantId: "tenant-2" }), 200));
    const client = clientWith(fetchImpl);
    await expect(client.getJob("job-1")).rejects.toThrow(/outside the caller's tenant and principal scope/u);
  });

  it("rejects a getJob response whose identity differs from the request", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(job({ jobId: "job-2" })));
    const client = clientWith(fetchImpl);
    await expect(client.getJob("job-1")).rejects.toThrow(/identity does not match/u);
    expect(calls[0]?.init.redirect).toBe("error");
  });

  it("maps a 404 error envelope into a MediaClientError with status", async () => {
    const { fetchImpl } = recordedFetch(() => jsonResponse({
      error: { code: "JOB_NOT_FOUND", message: "not visible", retryable: false },
      meta: { correlationId: "corr-404" },
    }, 404));
    const client = clientWith(fetchImpl);
    const failure = await client.getJob("job-1").then(
      () => { throw new Error("unreachable"); },
      (error: unknown) => error,
    );
    expect(failure).toBeInstanceOf(MediaClientError);
    expect((failure as MediaClientError).statusCode).toBe(404);
    expect((failure as MediaClientError).detail.code).toBe("JOB_NOT_FOUND");
    expect((failure as MediaClientError).detail.category).toBe("VALIDATION");
  });

  it("maps a 403 into an AUTHORIZATION error", async () => {
    const { fetchImpl } = recordedFetch(() => jsonResponse({
      error: { code: "FORBIDDEN", message: "denied", retryable: false },
      meta: { correlationId: "corr-403" },
    }, 403));
    const client = clientWith(fetchImpl);
    const failure = await client.getJob("job-1").then(
      () => { throw new Error("unreachable"); },
      (error: unknown) => error,
    ) as MediaClientError;
    expect(failure.statusCode).toBe(403);
    expect(failure.detail.category).toBe("AUTHORIZATION");
  });

  it("surfaces a post-dispatch abort on submit as OUTCOME_UNKNOWN, not a clean failure", async () => {
    const fetchImpl = ((_: RequestInfo | URL, init?: RequestInit) =>
      Promise.reject(init?.signal?.reason ?? new DOMException("The operation was aborted.", "AbortError"))
    ) as unknown as typeof fetch;
    const client = clientWith(fetchImpl);
    const failure = await client.submitJob({
      requestId: "r", correlationId: "c", artifactId: "a",
      jobType: "VISION", idempotencyKey: "i",
    }).then(
      () => { throw new Error("unreachable"); },
      (error: unknown) => error,
    );
    expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
    expect((failure as MediaOperationAmbiguousError).path).toBe("/api/v1/jobs");
  });

  it("maps a lost post-dispatch response to OUTCOME_UNKNOWN", async () => {
    const fetchImpl = (async () => { throw new TypeError("connection lost"); }) as typeof fetch;
    const client = clientWith(fetchImpl);
    const failure = await client.submitJob({
      requestId: "req-lost", correlationId: "corr-lost", artifactId: "art-1",
      jobType: "SPEECH_TO_TEXT", idempotencyKey: "idem-lost",
    }).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
    expect((failure as MediaOperationAmbiguousError).path).toBe("/api/v1/jobs");
  });

  it("bounds a stalled acknowledgement body and preserves OUTCOME_UNKNOWN", async () => {
    vi.useFakeTimers();
    let fetchStarted = false;
    let releaseFetchStarted!: () => void;
    const fetchStartedSignal = new Promise<void>((resolve) => { releaseFetchStarted = resolve; });
    const fetchImpl = (async () => {
      fetchStarted = true;
      releaseFetchStarted();
      return {
        ok: true,
        status: 202,
        json: () => new Promise<never>(() => undefined),
      } as unknown as Response;
    }) as typeof fetch;
    try {
      const client = createMediaCanonicalClient({
        baseUrl: "https://media.example.test",
        tenantId: "tenant-1",
        defaultHeaders: { "X-Principal-Id": "principal-1" },
        getAccessToken: () => "bearer-secret",
        requestTimeoutMs: 10,
        fetchImpl,
      });

      const result = client.submitJob({
        requestId: "req-body-timeout", correlationId: "corr-body-timeout", artifactId: "art-1",
        jobType: "SPEECH_TO_TEXT", idempotencyKey: "idem-body-timeout",
      }).then(
        () => undefined,
        (error: unknown) => error,
      );
      // Do not advance the request timer until the fetch boundary is observable.
      await fetchStartedSignal;
      expect(fetchStarted).toBe(true);
      await vi.advanceTimersByTimeAsync(10);
      const failure = await result;

      expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
      expect(failure).toMatchObject({ path: "/api/v1/jobs", requestKey: "idem-body-timeout" });
    } finally {
      vi.clearAllTimers();
      vi.useRealTimers();
    }
  });

  it("maps a retryable 503 envelope after mutation dispatch to OUTCOME_UNKNOWN", async () => {
    const { fetchImpl } = recordedFetch(() => jsonResponse({
      error: { code: "TEMPORARY_FAILURE", message: "try later", retryable: true },
      meta: { correlationId: "corr-503" },
    }, 503));
    const client = clientWith(fetchImpl);
    const failure = await client.submitJob({
      requestId: "req-503", correlationId: "corr-503", artifactId: "art-1",
      jobType: "SPEECH_TO_TEXT", idempotencyKey: "idem-503",
    }).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
    expect((failure as MediaOperationAmbiguousError).cause).toBeInstanceOf(MediaClientError);
    expect((failure as MediaOperationAmbiguousError).requestId).toMatch(/^[0-9a-f-]{36}$/u);
    expect((failure as MediaOperationAmbiguousError).requestKey).toBe("idem-503");
  });

  it.each([408, 409, 422])(
    "maps non-definitive HTTP %i after job dispatch to OUTCOME_UNKNOWN",
    async (status) => {
      const { fetchImpl, calls } = recordedFetch(() => jsonResponse({
        error: { code: `HTTP_${status}_UNKNOWN`, message: "response does not prove no effect", retryable: false },
        meta: { correlationId: `corr-${status}` },
      }, status));
      const client = clientWith(fetchImpl);
      const failure = await client.submitJob({
        requestId: `req-${status}`, correlationId: `corr-${status}`, artifactId: "art-1",
        jobType: "SPEECH_TO_TEXT", idempotencyKey: `idem-${status}`,
      }).catch((error: unknown) => error);
      expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
      expect((failure as MediaOperationAmbiguousError).requestId).toMatch(/^[0-9a-f-]{36}$/u);
      expect((failure as MediaOperationAmbiguousError).requestKey).toBe(`idem-${status}`);
      expect(calls).toHaveLength(1);
    },
  );

  it("preserves a proven pre-dispatch abort as no-effect", async () => {
    let releaseToken!: (token: string) => void;
    const token = new Promise<string>((resolve) => { releaseToken = resolve; });
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(job(), 202));
    const client = createMediaCanonicalClient({
      baseUrl: "https://media.example.test",
      tenantId: "tenant-1",
      defaultHeaders: { "X-Principal-Id": "principal-1" },
      getAccessToken: () => token,
      fetchImpl,
    });
    const controller = new AbortController();
    const pending = client.submitJob({
      requestId: "req-pre-abort", correlationId: "corr-pre-abort", artifactId: "art-1",
      jobType: "SPEECH_TO_TEXT", idempotencyKey: "idem-pre-abort",
    }, controller.signal);

    controller.abort(new DOMException("cancelled before dispatch", "AbortError"));
    releaseToken("token");
    const failure = await pending.catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(DOMException);
    expect(failure).not.toBeInstanceOf(MediaOperationAmbiguousError);
    expect(calls).toHaveLength(0);
  });

  it("submits a request-bound cancellation and parses durable pending state", async () => {
    const cancellation = {
      operationRef: "media.operation-slice.cancel-job",
      requestId: "cancel-1",
      cancellationRequestId: "cancel-1",
      state: "CANCEL_REQUESTED",
      replayed: false,
      observedAt: timestamp,
      jobId: "job-1",
      currentJobState: "RUNNING",
      currentAttemptStates: ["RUNNING"],
      reconcilePath: "/api/v1/jobs/job-1",
      automaticRetryAllowed: false,
      job: job(),
    };
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(cancellation, 202));
    const client = clientWith(fetchImpl);
    await expect(client.cancelJob("job-1", {
      requestId: "cancel-1", expectedJobVersion: 3,
    })).resolves.toMatchObject({ state: "CANCEL_REQUESTED", requestId: "cancel-1", job: { status: "RUNNING" } });
    expect(calls).toHaveLength(1);
    expect(calls[0]!.url).toBe("https://media.example.test/api/v1/jobs/job-1/cancel");
    expect(new Headers(calls[0]!.init.headers).get("Idempotency-Key")).toBe("cancel-1");
    expect(JSON.parse(String(calls[0]!.init.body))).toEqual({
      requestId: "cancel-1", expectedJobVersion: 3, reason: "USER_REQUEST",
    });
  });

  it("keeps a post-dispatch cancellation acknowledgement loss ambiguous and bound to its request", async () => {
    const { fetchImpl, calls } = recordedFetch(async () => { throw new TypeError("connection reset"); });
    const client = clientWith(fetchImpl);
    const failure = await client.cancelJob("job-1", {
      requestId: "cancel-1", expectedJobVersion: 3,
    }).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
    expect(failure).toMatchObject({ requestId: "cancel-1", requestKey: "cancel-1" });
    expect(calls).toHaveLength(1);
  });

  it("listJobs returns the bounded PDP-1 snapshot and projects only its closed job fields", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse({
      jobs: [job({ status: "OUTCOME_UNKNOWN" }), job({ jobId: "job-2", requestId: "req-2" })],
      observedAt: timestamp,
      readVersion: "opaque-store-snapshot-v1",
    }));
    const client = clientWith(fetchImpl);
    const result = await client.listJobs({ limit: 25 });
    expect(result).toEqual({
      jobs: [
        { jobId: "job-1", requestId: "req-1", status: "OUTCOME_UNKNOWN", createdAt: timestamp, version: 3 },
        { jobId: "job-2", requestId: "req-2", status: "RUNNING", createdAt: timestamp, version: 3 },
      ],
      observedAt: timestamp,
      readVersion: "opaque-store-snapshot-v1",
    });
    expect(Object.keys(result.jobs[0]!).sort()).toEqual(["createdAt", "jobId", "requestId", "status", "version"]);
    expect(calls[0]!.url).toBe("https://media.example.test/api/v1/jobs?limit=25");
    await expect(client.listJobs({ limit: 0 })).rejects.toThrow(/limit/u);
    await expect(client.listJobs({ limit: 1001 })).rejects.toThrow(/limit/u);
    expect(calls).toHaveLength(1);
  });

  it("listProjects sends the closed selector query with bearer identity only and parses the exact P1 page", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(projectListResult()));
    const client = clientWith(fetchImpl);
    const result = await client.listProjects("workspace-1", "cursor:2");

    expect(result).toEqual({
      operationRef: "media.operation-slice.list-projects",
      outcome: "OBSERVED",
      tenantId: "tenant-1",
      principalId: "principal-1",
      workspaceId: "workspace-1",
      queryFingerprint: `sha256:${"c".repeat(64)}`,
      snapshotRef: "snapshot-projects-1",
      observedAt: timestamp,
      records: [{
        projectId: "project-1", workspaceId: "workspace-1", title: "First cut",
        projectState: "ACTIVE", headRevisionId: "revision-1",
      }],
      nextPageToken: "cursor-2",
    });
    expect(calls).toHaveLength(1);
    expect(calls[0]!.url).toBe("https://media.example.test/api/v1/projects?workspaceId=workspace-1&pageToken=cursor%3A2");
    expect(calls[0]!.init.method).toBe("GET");
    expect(calls[0]!.init.body).toBeUndefined();
    const headers = new Headers(calls[0]!.init.headers);
    expect(headers.get("Authorization")).toBe("Bearer bearer-secret");
    expect(headers.get("X-Tenant-ID")).toBe("tenant-1");
    expect(headers.get("X-Principal-ID")).toBeNull();
    expect(headers.get("X-API-Key")).toBeNull();
    expect(headers.get("X-Ghatana-Delegation")).toBeNull();
  });

  it("listProjects preserves the source UNKNOWN_OBSERVATION without inventing rows or a cursor", async () => {
    const unknown = {
      operationRef: "media.operation-slice.list-projects",
      outcome: "UNKNOWN_OBSERVATION",
      reason: "AUTHORITY_UNAVAILABLE",
    };
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(unknown));
    const client = clientWith(fetchImpl);
    await expect(client.listProjects("workspace-1")).resolves.toEqual(unknown);
    expect(calls[0]!.url).toBe("https://media.example.test/api/v1/projects?workspaceId=workspace-1");
    expect(calls[0]!.init.body).toBeUndefined();
  });

  it.each([
    ["foreign tenant", projectListResult({ tenantId: "tenant-other" })],
    ["foreign principal", projectListResult({ principalId: "principal-other" })],
    ["foreign workspace", projectListResult({ workspaceId: "workspace-other" })],
    ["foreign row workspace", projectListResult({ records: [{
      projectId: "project-1", workspaceId: "workspace-other", title: "First cut",
      projectState: "ACTIVE", headRevisionId: "revision-1",
    }] })],
    ["extra result field", projectListResult({ totalCount: 1 })],
    ["extra record field", projectListResult({ records: [{
      projectId: "project-1", workspaceId: "workspace-1", title: "First cut",
      projectState: "ACTIVE", headRevisionId: "revision-1", ownerId: "principal-1",
    }] })],
    ["invalid query fingerprint", projectListResult({ queryFingerprint: "not-a-digest" })],
    ["empty continuation cursor", projectListResult({ nextPageToken: "" })],
    ["unknown reason", { operationRef: "media.operation-slice.list-projects", outcome: "UNKNOWN_OBSERVATION", reason: "DENIED" }],
  ] as const)("listProjects rejects %s without returning a partial page", async (_label, body) => {
    const { fetchImpl } = recordedFetch(() => jsonResponse(body));
    const client = clientWith(fetchImpl);
    await expect(client.listProjects("workspace-1")).rejects.toThrow();
  });

  it("listProjects rejects invalid selectors and non-200 observations before returning a page", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(projectListResult(), 201));
    const client = clientWith(fetchImpl);
    await expect(client.listProjects("workspace/other")).rejects.toThrow(/workspaceId/u);
    await expect(client.listProjects("workspace-1", "!bad-token")).rejects.toThrow(/pageToken/u);
    expect(calls).toHaveLength(0);
    await expect(client.listProjects("workspace-1")).rejects.toThrow(/HTTP 200/u);
    expect(calls).toHaveLength(1);
  });

  it("listProjects requires bearer authentication and does not fall back to caller API-key scope", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(projectListResult()));
    const client = createMediaCanonicalClient({
      baseUrl: "https://media.example.test",
      tenantId: "tenant-1",
      defaultHeaders: { "X-Principal-Id": "principal-1", "X-API-Key": "caller-key" },
      fetchImpl,
    });
    await expect(client.listProjects("workspace-1")).rejects.toThrow(/authentication/u);
    expect(calls).toHaveLength(0);
  });

  it.each([
    ["missing observedAt", { jobs: [job()], readVersion: "snapshot-1" }],
    ["missing readVersion", { jobs: [job()], observedAt: timestamp }],
    ["invalid observedAt", { jobs: [job()], observedAt: "not-a-date", readVersion: "snapshot-1" }],
    ["empty readVersion", { jobs: [job()], observedAt: timestamp, readVersion: "" }],
    ["oversized readVersion", { jobs: [job()], observedAt: timestamp, readVersion: "v".repeat(257) }],
    ["oversized requested page", { jobs: [job(), job({ jobId: "job-2" })], observedAt: timestamp, readVersion: "snapshot-1" }],
    ["unknown envelope property", { jobs: [job()], observedAt: timestamp, readVersion: "snapshot-1", cursor: "invented" }],
    ["foreign tenant row", { jobs: [job({ tenantId: "tenant-other" })], observedAt: timestamp, readVersion: "snapshot-1" }],
    ["foreign principal row", { jobs: [job({ principalId: "principal-other" })], observedAt: timestamp, readVersion: "snapshot-1" }],
    ["unsupported raw status", { jobs: [job({ status: "completed" })], observedAt: timestamp, readVersion: "snapshot-1" }],
    ["unsafe version", { jobs: [job({ version: Number.MAX_SAFE_INTEGER + 1 })], observedAt: timestamp, readVersion: "snapshot-1" }],
    ["missing summary field", { jobs: [job({ requestId: undefined })], observedAt: timestamp, readVersion: "snapshot-1" }],
  ])("listJobs rejects %s before returning a partial projection", async (_label, body) => {
    const { fetchImpl } = recordedFetch(() => jsonResponse(body));
    const client = clientWith(fetchImpl);
    await expect(client.listJobs({ limit: 1 })).rejects.toThrow();
  });

  it("does not invent a route for the seven-dimension status read", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse({}));
    const client = clientWith(fetchImpl);
    await expect(client.readJobStatusDimensions("job-1"))
      .rejects.toBeInstanceOf(MediaOperationNotAdmittedError);
    expect(calls).toHaveLength(0);
  });

  it("rejects principal-only scope before dispatch", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(job()));
    const client = createMediaCanonicalClient({
      baseUrl: "https://media.example.test",
      tenantId: "tenant-1",
      defaultHeaders: { "X-Principal-Id": "principal-1" },
      fetchImpl,
    });
    await expect(client.getJob("job-1")).rejects.toThrow(/authentication is required/u);
    expect(calls).toHaveLength(0);
  });

  it("accepts the OpenAPI API-key credential configured in default headers", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(job()));
    const client = createMediaCanonicalClient({
      baseUrl: "https://media.example.test",
      tenantId: "tenant-1",
      defaultHeaders: { "X-Principal-Id": "principal-1", "X-API-Key": "configured-api-key" },
      fetchImpl,
    });
    await expect(client.getJob("job-1")).resolves.toMatchObject({ jobId: "job-1" });
    expect(new Headers(calls[0]!.init.headers).get("X-API-Key")).toBe("configured-api-key");
  });

  it("withholds the receipt from looping, duplicate, or mixed-tenant lifecycle pages", async () => {
    const alias = `r1_${"a".repeat(64)}`;
    const cursor = "requested-cursor";
    const record = {
      recordVersion: 1,
      event: {
        schemaVersion: "1.0.0", eventRef: `r1_${"b".repeat(64)}`, eventType: "media.upload.started",
        tenantRef: `r1_${"c".repeat(64)}`, principalRef: `r1_${"d".repeat(64)}`,
        correlationRef: `r1_${"e".repeat(64)}`, causationRef: "", aggregateType: "upload",
        aggregateRef: alias, aggregateVersion: 1, classification: "INTERNAL", occurredAt: timestamp,
        appendFinality: "NON_FINAL_APPEND", terminalReadbackRequired: false,
      },
      data: { uploadId: alias, expectedByteLength: 12 },
    };
    const fields = { authorityRef: "policy-decision-1", checkpointVersion: 0, deliveryReceipt: "signed-receipt" };
    const distinct = { ...record, event: {
      ...record.event, eventRef: `r1_${"f".repeat(64)}`, principalRef: `r1_${"1".repeat(64)}`,
    } };
    const { fetchImpl } = recordedFetch(() => jsonResponse({
      ...fields, records: [record, distinct], nextCursor: cursor,
    }));
    await expect(clientWith(fetchImpl).listLifecycleEvents({ limit: 2, cursor }))
      .rejects.toThrow(/forward continuation/u);
    const duplicate = recordedFetch(() => jsonResponse({ ...fields, records: [record, record] }));
    await expect(clientWith(duplicate.fetchImpl).listLifecycleEvents({ limit: 2, cursor }))
      .rejects.toThrow(/duplicate event identities/u);
    const foreign = { ...distinct, event: { ...distinct.event, tenantRef: `r1_${"0".repeat(64)}` } };
    const mixedTenant = recordedFetch(() => jsonResponse({
      ...fields, records: [record, foreign], nextCursor: "next-cursor",
    }));
    await expect(clientWith(mixedTenant.fetchImpl).listLifecycleEvents({ limit: 2, cursor }))
      .rejects.toThrow(/different tenants/u);
    const valid = recordedFetch(() => jsonResponse({
      ...fields, records: [record, distinct], nextCursor: "next-cursor",
    }));
    await expect(clientWith(valid.fetchImpl).listLifecycleEvents({ limit: 2, cursor })).resolves.toMatchObject({
      deliveryReceipt: "signed-receipt", nextCursor: "next-cursor",
    });
  });

  it("uses the native lifecycle pull, checkpoint, ACK, and alias readback routes", async () => {
    const alias = `r1_${"a".repeat(64)}`;
    const cursor = "opaque+/=";
    const record = {
      recordVersion: 1,
      event: {
        schemaVersion: "1.0.0", eventRef: `r1_${"b".repeat(64)}`, eventType: "media.upload.started",
        tenantRef: `r1_${"c".repeat(64)}`, principalRef: `r1_${"d".repeat(64)}`,
        correlationRef: `r1_${"e".repeat(64)}`, causationRef: "", aggregateType: "upload",
        aggregateRef: alias, aggregateVersion: 1, classification: "INTERNAL", occurredAt: timestamp,
        appendFinality: "NON_FINAL_APPEND", terminalReadbackRequired: false,
      },
      data: { uploadId: alias, expectedByteLength: 12 },
    };
    const checkpoint = { authorityRef: "policy-decision-1", consumerGroup: "media.lifecycle.v1", version: 0, nativePosition: 0 };
    const { fetchImpl, calls } = recordedFetch((url, init) => {
      if (url.includes("/api/v1/lifecycle-events?") && init.method === "GET") {
        return jsonResponse({ authorityRef: "policy-decision-1", records: [record], checkpointVersion: 0, deliveryReceipt: "signed-receipt" });
      }
      if (url.endsWith("/api/v1/lifecycle-events/checkpoint") && init.method === "GET") return jsonResponse(checkpoint);
      if (url.endsWith("/api/v1/lifecycle-events/checkpoint") && init.method === "PUT") {
        return jsonResponse({ authorityRef: "policy-decision-2", consumerGroup: "media.lifecycle.v1", version: 1,
          nativePosition: 1, cursor: "signed-cursor" });
      }
      if (url.endsWith(`/api/v1/jobs/by-lifecycle-ref/${alias}`)) {
        return jsonResponse({ authorityRef: "policy-decision-3", aggregateRef: alias,
          jobState: "COMPLETED", aggregateVersion: 4, terminal: true,
          transcodeResult: { operationRef: "media.deliver.transcode", artifactType: "DELIVERY_PACKAGE",
            result: { kind: "DELIVERY_PACKAGE", artifactVersionRef: "media-artifact-version:v1:YQ:dg" } } });
      }
      throw new Error(`unexpected request ${init.method} ${url}`);
    });
    const client = clientWith(fetchImpl);
    const page = await client.listLifecycleEvents({ limit: 1, cursor });
    const typedPage: MediaLifecycleEventPage = page;
    expect(page.records).toHaveLength(1);
    const firstRecord = typedPage.records[0]!;
    expect(firstRecord.event.eventType).toBe("media.upload.started");
    if ("uploadId" in firstRecord.data) {
      expect(firstRecord.data.uploadId).toBe(alias);
    }
    expect(page.checkpointVersion).toBe(0);
    expect(await client.getLifecycleCheckpoint()).toMatchObject(checkpoint);
    expect(await client.acknowledgeLifecycleEvents({ expectedVersion: page.checkpointVersion,
      deliveryReceipt: page.deliveryReceipt! })).toMatchObject({ version: 1, nativePosition: 1 });
    const readback: MediaLifecycleJobReadback = await client.getJobByLifecycleRef(alias);
    expect(readback).toMatchObject({ jobState: "COMPLETED", terminal: true,
      transcodeResult: { artifactType: "DELIVERY_PACKAGE",
        result: { artifactVersionRef: "media-artifact-version:v1:YQ:dg" } } });
    expect(calls.map(({ url, init }) => [init.method, url])).toEqual([
      ["GET", `https://media.example.test/api/v1/lifecycle-events?limit=1&cursor=${encodeURIComponent(cursor)}`],
      ["GET", "https://media.example.test/api/v1/lifecycle-events/checkpoint"],
      ["PUT", "https://media.example.test/api/v1/lifecycle-events/checkpoint"],
      ["GET", `https://media.example.test/api/v1/jobs/by-lifecycle-ref/${encodeURIComponent(alias)}`],
    ]);
    expect(calls[0]!.init.body).toBeUndefined();
    expect(calls[1]!.init.body).toBeUndefined();
    expect(calls[3]!.init.body).toBeUndefined();
    expect(JSON.parse(String(calls[2]!.init.body))).toEqual({ expectedVersion: 0, deliveryReceipt: "signed-receipt" });
    for (const { init } of calls) {
      const headers = new Headers(init.headers);
      expect(headers.get("Authorization")).toBe("Bearer bearer-secret");
      expect(headers.get("X-Tenant-ID")).toBe("tenant-1");
      expect(headers.get("X-Principal-Id")).toBe("principal-1");
    }
  });

  it("requires checkpoint ACK readback to advance and permits an exact replay to observe later progress", async () => {
    const { fetchImpl, calls } = recordedFetch(() => {
      const version = [2, 3, 5][calls.length - 1]!;
      return jsonResponse({ authorityRef: "policy-checkpoint-ack", consumerGroup: "media.lifecycle.v1",
        version, nativePosition: version, cursor: "signed-cursor" });
    });
    const client = clientWith(fetchImpl);
    const request = { expectedVersion: 3, deliveryReceipt: "signed-receipt" };

    await expect(client.acknowledgeLifecycleEvents(request)).rejects.toMatchObject({
      name: "MediaOperationAmbiguousError", cause: { message: expect.stringMatching(/did not advance/u) },
    });
    await expect(client.acknowledgeLifecycleEvents(request)).rejects.toMatchObject({
      name: "MediaOperationAmbiguousError", cause: { message: expect.stringMatching(/did not advance/u) },
    });
    await expect(client.acknowledgeLifecycleEvents(request)).resolves.toMatchObject({ version: 5, nativePosition: 5 });
    await expect(client.acknowledgeLifecycleEvents({ ...request, expectedVersion: Number.MAX_SAFE_INTEGER }))
      .rejects.toThrow(/incrementable safe expectedVersion/u);
    expect(calls).toHaveLength(3);
    for (const { init } of calls) expect(JSON.parse(String(init.body))).toEqual(request);
  });

  it("keeps a lost lifecycle ACK ambiguous and an exact replay explicit", async () => {
    const { fetchImpl, calls } = recordedFetch(() => {
      if (calls.length === 1) throw new TypeError("connection lost after dispatch");
      if (calls.length === 2) return jsonResponse({
        error: { code: "FORBIDDEN", message: "current event policy denied", retryable: false },
        meta: { correlationId: "corr-lifecycle-denied" },
      }, 403);
      return jsonResponse({ authorityRef: "policy-ack", consumerGroup: "media.lifecycle.v1",
        version: 4, nativePosition: 8, cursor: "signed-cursor" });
    });
    const client = clientWith(fetchImpl);
    const request = { expectedVersion: 3, deliveryReceipt: "signed-receipt" };

    await expect(client.acknowledgeLifecycleEvents(request)).rejects.toMatchObject({
      name: "MediaOperationAmbiguousError", path: "/api/v1/lifecycle-events/checkpoint",
    });
    expect(calls).toHaveLength(1);
    await expect(client.acknowledgeLifecycleEvents(request)).rejects.toMatchObject({
      name: "MediaClientError", statusCode: 403,
    });
    await expect(client.acknowledgeLifecycleEvents(request)).resolves.toMatchObject({ version: 4, nativePosition: 8 });
    expect(calls).toHaveLength(3);
    for (const { init } of calls) expect(JSON.parse(String(init.body))).toEqual(request);
  });

  it("surfaces lifecycle authorization errors without retrying or acknowledging the page", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse({
      error: { code: "FORBIDDEN", message: "current event policy denied", retryable: false },
      meta: { correlationId: "corr-lifecycle-denied" },
    }, 403));
    const client = clientWith(fetchImpl);

    await expect(client.listLifecycleEvents({ limit: 5 })).rejects.toMatchObject({
      name: "MediaClientError",
      statusCode: 403,
      detail: { code: "FORBIDDEN", category: "AUTHORIZATION" },
    });
    expect(calls).toHaveLength(1);
    expect(calls[0]!.init.method).toBe("GET");
    expect(calls[0]!.url).toBe("https://media.example.test/api/v1/lifecycle-events?limit=5");
  });

  it("rejects invalid lifecycle bounds and raw job IDs before dispatch", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse({}));
    const client = clientWith(fetchImpl);

    await expect(client.listLifecycleEvents({ limit: 101 })).rejects.toThrow(/1\.\.100/u);
    await expect(client.listLifecycleEvents({ cursor: "cursor with spaces" })).rejects.toThrow(/opaque token/u);
    await expect(client.getJobByLifecycleRef("internal-job-id"))
      .rejects.toThrow(/public r1 alias/u);
    expect(calls).toHaveLength(0);
  });
});

describe("MediaCanonicalClient artifact inspection", () => {
  it("reads exact scoped artifact metadata through the canonical route without exposing bytes", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(artifact()));
    const client = clientWith(fetchImpl);
    const observed = await client.getArtifact("art-1");
    expect(observed).toMatchObject({ artifactId: "art-1", sha256: "a".repeat(64), objectReference: "opaque-store-ref" });
    expect(calls[0]?.url).toBe("https://media.example.test/api/v1/artifacts/art-1");
    expect(calls[0]?.init.method).toBe("GET");
    expect(calls[0]?.init.body).toBeUndefined();
  });

  it("preserves historical artifact metadata readback up to 1 TiB without widening upload limits", async () => {
    const { fetchImpl } = recordedFetch(() => jsonResponse(artifact({ sizeBytes: 1_099_511_627_776 })));
    await expect(clientWith(fetchImpl).getArtifact("art-1")).resolves.toMatchObject({
      sizeBytes: 1_099_511_627_776,
    });

    const oversizedFetch = recordedFetch(() => jsonResponse(artifact({ sizeBytes: 1_099_511_627_777 })));
    await expect(clientWith(oversizedFetch.fetchImpl).getArtifact("art-1"))
      .rejects.toThrow(/sizeBytes must be a positive bounded integer/u);

    const unsafeFetch = recordedFetch(() => jsonResponse(artifact({ sizeBytes: Number.MAX_SAFE_INTEGER + 1 })));
    await expect(clientWith(unsafeFetch.fetchImpl).getArtifact("art-1"))
      .rejects.toThrow(/sizeBytes must be a positive bounded integer/u);
  });

  it("rejects a response outside tenant/principal scope or with another artifact identity", async () => {
    for (const body of [artifact({ tenantId: "tenant-other" }), artifact({ principalId: "principal-other" }), artifact({ artifactId: "art-other" })]) {
      const { fetchImpl } = recordedFetch(() => jsonResponse(body));
      await expect(clientWith(fetchImpl).getArtifact("art-1")).rejects.toThrow(/scope|identity/u);
    }
  });

  it("validates opaque reference metadata bounds and digest shape", async () => {
    const { fetchImpl } = recordedFetch(() => jsonResponse(artifact({ sha256: "short" })));
    await expect(clientWith(fetchImpl).getArtifact("art-1")).rejects.toThrow(/sha256/u);

  });
});

describe("MediaCanonicalClient stream operations", () => {
  const initialSession = { state: "OPEN", lastSequence: -1, bufferedBytes: 0, version: 1, acknowledgementRevision: 0 };

  const captureRequest = {
    correlationId: "corr-capture", streamKind: "VIDEO", maximumBufferedBytes: 1_048_576,
    leaseDuration: "PT30S", clockDomainRef: "device-clock:v2",
    governanceContext: {
      purpose: "media.stream.video.capture", residency: "local", allowedRegions: ["local"],
      retentionPolicy: "service-default", externalProcessingAllowed: false, biometricProcessingAllowed: false,
    },
  } as const;

  it("opens, connects and pulls a single server-pinned capture batch with an exact decimal cursor", async () => {
    const result = { disposition: "BACKPRESSURED", acknowledgedFrames: 1, lastSourceCursor: "9007199254740993" };
    const { calls, fetchImpl } = recordedFetch(url => {
      if (url.endsWith("/streams/capture")) return jsonResponse({
        session: session({ ...initialSession, streamKind: "VIDEO" }), connectionToken,
      }, 201);
      if (url.endsWith("/connect")) return jsonResponse(session({ streamKind: "VIDEO", lastSequence: -1 }));
      return jsonResponse(result);
    });
    const client = clientWith(fetchImpl);
    const opened = await client.openCaptureStream(captureRequest);
    const id = opened.session.sessionId;
    await client.connectStream(id, opened.connectionToken);
    await expect(client.captureStreamBatch(id, opened.connectionToken, 0)).resolves.toEqual(result);
    expect(calls).toHaveLength(3);
    expect(JSON.parse(String(calls[0]!.init.body))).toEqual({
      ...captureRequest, tenantId: "tenant-1", principalId: "principal-1", metadata: {},
    });
    expect(calls[2]!.url).toBe("https://media.example.test/api/v1/streams/sess-1/capture/0");
    expect(calls[2]!.init.method).toBe("POST");
    expect(calls[2]!.init.body).toBeUndefined();
    const headers = new Headers(calls[2]!.init.headers);
    expect(headers.get("X-Stream-Token")).toBe(connectionToken);
    expect(headers.has("Content-Type")).toBe(false);
    expect(headers.has("Idempotency-Key")).toBe(false);
  });

  const pinned = {
    leaseExpiresAt: "2099-01-01T00:00:00Z",
    metadata: { "capture.grpc.versionDigest": "a".repeat(64) },
  };
  const recovery = { resumeAfter: session(pinned), attemptedSequence: 1 };
  const advanced = { ...pinned, lastSequence: 3, version: 8, acknowledgementRevision: 7 };

  it("recovers a lost multi-frame response by reading the committed sequence once before a new pull", async () => {
    const result = { disposition: "ACCEPTED", acknowledgedFrames: 1, lastSourceCursor: "9007199254740993" };
    const { calls, fetchImpl } = recordedFetch(url => {
      if (url.endsWith("/capture/1")) throw new Error("response lost");
      if (url.endsWith("/sess-1")) return jsonResponse(session(advanced));
      return jsonResponse(result);
    });
    const client = clientWith(fetchImpl);
    await expect(client.captureStreamBatch("sess-1", connectionToken, 1))
      .rejects.toBeInstanceOf(MediaOperationAmbiguousError);
    expect(calls).toHaveLength(1);
    await expect(client.captureStreamBatch("sess-1", connectionToken, recovery)).resolves.toEqual(result);
    expect(calls.map(({ url, init }) => [init.method, new URL(url).pathname])).toEqual([
      ["POST", "/api/v1/streams/sess-1/capture/1"], ["GET", "/api/v1/streams/sess-1"],
      ["POST", "/api/v1/streams/sess-1/capture/4"],
    ]);
    expect(new Headers(calls[1]!.init.headers).has("X-Stream-Token")).toBe(false);
    expect(new Headers(calls[2]!.init.headers).get("X-Stream-Token")).toBe(connectionToken);
  });

  it.each([
    { ...pinned }, { ...advanced, acknowledgementRevision: 6 }, { ...advanced, version: 2 },
    { ...advanced, principalId: "other" }, { ...advanced, sessionId: "other" },
    { ...advanced, metadata: { "capture.grpc.versionDigest": "b".repeat(64) } },
    { ...advanced, reconnectCount: 1 }, { ...advanced, providerId: "other" },
    { ...advanced, finality: "UNKNOWN" }, { ...advanced, state: "DRAINING" },
    { ...advanced, state: "DEGRADED" }, { ...advanced, bufferedBytes: 1_048_576 },
    { ...advanced, lastSequence: 129, acknowledgementRevision: 133 },
  ])("stops recovery before dispatch on uncertain or changed readback %j", async current => {
    const { calls, fetchImpl } = recordedFetch(() => jsonResponse(session(current)));
    await expect(clientWith(fetchImpl).captureStreamBatch("sess-1", connectionToken, recovery)).rejects.toThrow();
    expect(calls.map(call => call.init.method)).toEqual(["GET"]);
  });

  it("refuses expired leases and never replays a recovery pull after a second lost response", async () => {
    const expired = "2020-01-01T00:00:00Z";
    const { calls, fetchImpl } = recordedFetch((_, init) => {
      if (init.method === "POST") throw new Error("lost response");
      return jsonResponse(session({ ...advanced, ...(calls.length === 1 ? { leaseExpiresAt: expired } : {}) }));
    });
    const client = clientWith(fetchImpl);
    await expect(client.captureStreamBatch("sess-1", connectionToken, {
      ...recovery, resumeAfter: session({ ...pinned, leaseExpiresAt: expired }),
    })).rejects.toThrow(/No batch was sent/);
    await expect(client.captureStreamBatch("sess-1", connectionToken, recovery)).rejects.toMatchObject({
      name: "MediaOperationAmbiguousError", path: "/api/v1/streams/sess-1/capture/4",
    });
    expect(calls.map(call => call.init.method)).toEqual(["GET", "GET", "POST"]);
  });

  it("rejects an unpinned, foreign or mismatched prior checkpoint before recovery", async () => {
    const { calls, fetchImpl } = recordedFetch(() => jsonResponse({}));
    for (const invalid of [{ ...recovery, attemptedSequence: 0 }, { ...recovery, resumeAfter: session() },
      { ...recovery, resumeAfter: session({ ...pinned, tenantId: "other" }) }]) {
      await expect(clientWith(fetchImpl).captureStreamBatch("sess-1", connectionToken, invalid)).rejects.toThrow();
    }
    expect(calls).toHaveLength(0);
  });

  it("rejects invalid camera pins and unsafe Media sequences before dispatch", async () => {
    const { calls, fetchImpl } = recordedFetch(() => jsonResponse({}));
    const client = clientWith(fetchImpl);
    for (const extra of [{ streamKind: "MULTIMODAL" }, { clockDomainRef: "x/y" }, { sourceRef: "from-client" }]) {
      await expect(client.openCaptureStream({ ...captureRequest, ...extra } as never)).rejects.toThrow();
    }
    for (const sequence of [-1, 0.5, Number.MAX_SAFE_INTEGER + 1]) {
      await expect(client.captureStreamBatch("sess-1", connectionToken, sequence)).rejects.toThrow();
    }
    expect(calls).toHaveLength(0);
  });

  it.each(["DENIED", "REVOKED", "GAP", "LEASE_EXPIRED", "UNKNOWN", "NOT_ADMITTED", "OUTCOME_UNKNOWN", "EOS"])(
    "preserves a typed %s batch outcome without retrying", async disposition => {
      const result = { disposition, acknowledgedFrames: 0, lastSourceCursor: "-1" };
      const { calls, fetchImpl } = recordedFetch(() => jsonResponse(result));
      await expect(clientWith(fetchImpl).captureStreamBatch("sess-1", connectionToken, 7)).resolves.toEqual(result);
      expect(calls).toHaveLength(1);
    });

  it.each([{ lastSourceCursor: 42 }, { lastSourceCursor: "01" }, { lastSourceCursor: "9223372036854775808" },
    { lastSourceCursor: "-1" }, { acknowledgedFrames: 0 }, { acknowledgedFrames: 129 }, { unexpected: true },
    { disposition: "SUCCESS" }])("keeps malformed batch acknowledgements ambiguous (%j)", async extra => {
    const { calls, fetchImpl } = recordedFetch(() => jsonResponse({
      disposition: "ACCEPTED", acknowledgedFrames: 1, lastSourceCursor: "17", ...extra,
    }));
    await expect(clientWith(fetchImpl).captureStreamBatch("sess-1", connectionToken, 1))
      .rejects.toBeInstanceOf(MediaOperationAmbiguousError);
    expect(calls).toHaveLength(1);
  });

  it("does not replay capture opens or pulls after a lost response", async () => {
    const { calls, fetchImpl } = recordedFetch(() => { throw new Error("response lost"); });
    const client = clientWith(fetchImpl);
    await expect(client.openCaptureStream(captureRequest)).rejects.toMatchObject({
      name: "MediaOperationAmbiguousError", path: "/api/v1/streams/capture",
    });
    await expect(client.captureStreamBatch("sess-1", connectionToken, 1)).rejects.toMatchObject({
      name: "MediaOperationAmbiguousError", path: "/api/v1/streams/sess-1/capture/1",
    });
    expect(calls).toHaveLength(2);
  });

  it.each([[409, "MEDIA_STATE_CONFLICT"], [404, "STREAM_NOT_FOUND"], [503, "CAPTURE_UNAVAILABLE"]] as const)(
    "preserves an explicit no-effect capture rejection %s", async (status, code) => {
      const { calls, fetchImpl } = recordedFetch(() => jsonResponse({
        error: { code, message: "capture refused", retryable: false }, meta: { correlationId: "corr-1" },
      }, status));
      await expect(clientWith(fetchImpl).captureStreamBatch("sess-1", connectionToken, 1))
        .rejects.toMatchObject({ name: "MediaClientError", statusCode: status, detail: { code } });
      expect(calls).toHaveLength(1);
    });

  it("opens a stream and returns the one-time token with a scoped session", async () => {
    const { fetchImpl, calls } = recordedFetch(() =>
      jsonResponse({ session: session(initialSession), connectionToken }, 201));
    const client = clientWith(fetchImpl);
    const registration = await client.openStream({
      correlationId: "corr-1", streamKind: "AUDIO", maximumBufferedBytes: 1_048_576,
      leaseDuration: "PT30S", metadata: {},
    });
    expect(registration.connectionToken).toBe(connectionToken);
    expect(registration.session.sessionId).toBe("sess-1");
    const headers = new Headers(calls[0]!.init.headers);
    expect(headers.has("Idempotency-Key")).toBe(false);
  });

  it("rejects a caller-supplied stream-open replay key before dispatch", async () => {
    const { fetchImpl, calls } = recordedFetch(() =>
      jsonResponse({ session: session({ state: "OPEN" }), connectionToken }, 201));
    const client = clientWith(fetchImpl);
    await expect(client.openStream({
      correlationId: "corr-1", streamKind: "AUDIO", maximumBufferedBytes: 1_048_576,
      leaseDuration: "PT30S", idempotencyKey: "unsupported-replay-key",
    } as never)).rejects.toThrow(/outside the canonical request/u);
    expect(calls).toHaveLength(0);
  });

  it("keeps a dispatched open with a cross-scope session OUTCOME_UNKNOWN", async () => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse({
      session: session({ tenantId: "tenant-2" }), connectionToken,
    }, 201));
    const client = clientWith(fetchImpl);
    const failure = await client.openStream({
      correlationId: "corr-1", streamKind: "AUDIO", maximumBufferedBytes: 1_048_576,
      leaseDuration: "PT30S",
    }).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
    expect(failure).toMatchObject({ path: "/api/v1/streams", requestId: expect.any(String) });
    expect(failure).toHaveProperty("requestKey", undefined);
    expect(calls).toHaveLength(1);
    expect(new Headers(calls[0]!.init.headers).has("Idempotency-Key")).toBe(false);
  });

  it.each([
    { streamKind: "VIDEO" },
    { maximumBufferedBytes: 1_048_575 },
    { state: "CONNECTED" },
    { lastSequence: 0 },
    { bufferedBytes: 16 },
    { acknowledgementRevision: 1 },
    { finality: "UNKNOWN" },
  ])("keeps an open acknowledgement with a mismatched initial stream checkpoint ambiguous (%j)", async (override) => {
    const { fetchImpl, calls } = recordedFetch(() =>
      jsonResponse({ session: session({ ...initialSession, ...override }), connectionToken }, 201));
    await expect(clientWith(fetchImpl).openStream({
      correlationId: "corr-1", streamKind: "AUDIO", maximumBufferedBytes: 1_048_576, leaseDuration: "PT30S",
    })).rejects.toMatchObject({
      name: "MediaOperationAmbiguousError",
      path: "/api/v1/streams",
      cause: expect.objectContaining({ message: expect.stringMatching(/initial checkpoint/u) }),
    });
    expect(calls).toHaveLength(1);
  });

  it("connect and close carry the stream token, never the bearer credential in the body", async () => {
    const { fetchImpl, calls } = recordedFetch((url) => jsonResponse(
      url.endsWith("/close") ? session({ state: "CLOSED", closedAt: timestamp, finality: "UNKNOWN" }) : session()));
    const client = clientWith(fetchImpl);
    await client.connectStream("sess-1", connectionToken);
    await client.closeStream("sess-1", connectionToken);
    expect(new Headers(calls[0]!.init.headers).get("X-Stream-Token")).toBe(connectionToken);
    expect(calls[0]!.url).toContain("/api/v1/streams/sess-1/connect");
    expect(new Headers(calls[1]!.init.headers).get("X-Stream-Token")).toBe(connectionToken);
    expect(calls[1]!.url).toContain("/api/v1/streams/sess-1/close");
  });

  it("rejects a malformed stream lease on inspection and reconnect without retrying", async () => {
    const { fetchImpl, calls } = recordedFetch(() =>
      jsonResponse(session({ state: "CONNECTED", leaseExpiresAt: "2026-02-30T12:30:00Z" })));
    const client = clientWith(fetchImpl);

    await expect(client.getStream("sess-1")).rejects.toThrow(/stream session leaseExpiresAt must be an RFC 3339 date-time/u);
    await expect(client.connectStream("sess-1", connectionToken)).rejects.toMatchObject({
      name: "MediaOperationAmbiguousError",
      path: "/api/v1/streams/sess-1/connect",
      cause: { message: expect.stringMatching(/leaseExpiresAt must be an RFC 3339 date-time/u) },
    });
    expect(calls.map((call) => call.init.method)).toEqual(["GET", "POST"]);
  });

  it("refuses an over-budget checkpoint on inspection and keeps reconnect ambiguous", async () => {
    const { fetchImpl, calls } = recordedFetch(() =>
      jsonResponse(session({ bufferedBytes: 65, maximumBufferedBytes: 64 })));
    const client = clientWith(fetchImpl);
    await expect(client.getStream("sess-1")).rejects.toThrow(/checkpoint exceeds the session buffer limit/u);
    await expect(client.connectStream("sess-1", connectionToken)).rejects.toMatchObject({
      name: "MediaOperationAmbiguousError",
      path: "/api/v1/streams/sess-1/connect",
      cause: expect.objectContaining({ message: expect.stringMatching(/session buffer limit/u) }),
    });
    expect(calls.map((call) => call.init.method)).toEqual(["GET", "POST"]);
  });

  it("accepts the exact buffer ceiling as a valid connected checkpoint", async () => {
    const { fetchImpl } = recordedFetch(() =>
      jsonResponse(session({ bufferedBytes: 64, maximumBufferedBytes: 64 })));
    await expect(clientWith(fetchImpl).getStream("sess-1"))
      .resolves.toMatchObject({ bufferedBytes: 64, maximumBufferedBytes: 64 });
  });

  it("keeps a dispatched connect with a cross-tenant session acknowledgement OUTCOME_UNKNOWN", async () => {
    const { fetchImpl, calls } = recordedFetch(() =>
      jsonResponse(session({ tenantId: "tenant-2", state: "CONNECTED" })));
    const client = clientWith(fetchImpl);
    const failure = await client.connectStream("sess-1", connectionToken).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
    expect(failure).toMatchObject({ path: "/api/v1/streams/sess-1/connect" });
    expect(calls).toHaveLength(1);
  });

  it.each([
    { state: "OPEN" },
    { state: "DEGRADED" },
    { state: "CLOSED", closedAt: timestamp },
    { finality: "UNKNOWN" },
    { finality: "FINAL_ACKNOWLEDGED" },
    { closedAt: timestamp },
  ])("keeps a reconnect with unusable finality or state ambiguous (%j)", async (override) => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(session(override)));
    await expect(clientWith(fetchImpl).connectStream("sess-1", connectionToken)).rejects.toMatchObject({
      name: "MediaOperationAmbiguousError",
      path: "/api/v1/streams/sess-1/connect",
      cause: expect.objectContaining({ message: expect.stringMatching(/active resumable session/u) }),
    });
    expect(calls).toHaveLength(1);
  });

  it("keeps the acknowledged prefix returned by a successful reconnect", async () => {
    const { fetchImpl } = recordedFetch(() => jsonResponse(session({
      lastSequence: 15, reconnectCount: 2, version: 34, acknowledgementRevision: 18,
    })));
    await expect(clientWith(fetchImpl).connectStream("sess-1", connectionToken))
      .resolves.toMatchObject({ lastSequence: 15, acknowledgementRevision: 18, finality: "NONE" });
  });

  it("keeps a dispatched close with a mismatched session acknowledgement OUTCOME_UNKNOWN", async () => {
    const { fetchImpl, calls } = recordedFetch(() =>
      jsonResponse(session({ sessionId: "sess-2", state: "CLOSED", closedAt: timestamp })));
    const client = clientWith(fetchImpl);
    const failure = await client.closeStream("sess-1", connectionToken).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
    expect(failure).toMatchObject({ path: "/api/v1/streams/sess-1/close" });
    expect(calls).toHaveLength(1);
  });

  it.each([
    { state: "CONNECTED" },
    { state: "DRAINING" },
    { state: "CLOSED", closedAt: null },
  ])("keeps a stream close acknowledgement without a terminal checkpoint ambiguous (%j)", async (override) => {
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse(session(override)));
    await expect(clientWith(fetchImpl).closeStream("sess-1", connectionToken)).rejects.toMatchObject({
      name: "MediaOperationAmbiguousError",
      path: "/api/v1/streams/sess-1/close",
      cause: expect.objectContaining({ message: expect.stringMatching(/terminal session/u) }),
    });
    expect(calls).toHaveLength(1);
  });

  it("preserves terminal FAILED and unknown processing finality from a stream close", async () => {
    const { fetchImpl } = recordedFetch(() =>
      jsonResponse(session({ state: "FAILED", closedAt: timestamp, finality: "UNKNOWN" })));
    await expect(clientWith(fetchImpl).closeStream("sess-1", connectionToken))
      .resolves.toMatchObject({ state: "FAILED", closedAt: timestamp, finality: "UNKNOWN" });
  });

  it("submits a frame with sequence path + octet-stream body and parses the ack", async () => {
    const { fetchImpl, calls } = recordedFetch(() =>
      jsonResponse({ acceptedSequence: 7, bufferedBytes: 8, backpressured: false }, 202));
    const client = clientWith(fetchImpl);
    const ack = await client.submitStreamFrame(
      "sess-1", connectionToken, 7, new Blob([new Uint8Array(8)]));
    expect(ack).toEqual({ acceptedSequence: 7, bufferedBytes: 8, backpressured: false });
    expect(calls[0]!.url).toBe("https://media.example.test/api/v1/streams/sess-1/frames/7");
    const headers = new Headers(calls[0]!.init.headers);
    expect(headers.get("X-Stream-Token")).toBe(connectionToken);
    expect(headers.get("Content-Type")).toBe("application/octet-stream");
  });

  it.each([6, 8])("keeps a frame with acknowledgement for a different sequence %s ambiguous", async (acceptedSequence) => {
    const { fetchImpl, calls } = recordedFetch(() =>
      jsonResponse({ acceptedSequence, bufferedBytes: 8, backpressured: false }, 202));
    const client = clientWith(fetchImpl);
    await expect(client.submitStreamFrame("sess-1", connectionToken, 7, new Blob([new Uint8Array(8)])))
      .rejects.toMatchObject({
        name: "MediaOperationAmbiguousError",
        path: "/api/v1/streams/sess-1/frames/7",
        cause: expect.objectContaining({ message: expect.stringMatching(/submitted sequence/u) }),
      });
    expect(calls).toHaveLength(1);
  });

  it("keeps caller abort linked while reading a dispatched frame acknowledgement", async () => {
    let responseReady!: () => void;
    const ready = new Promise<void>((resolve) => { responseReady = resolve; });
    const fetchImpl = vi.fn(async (_input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
      const requestSignal = init?.signal;
      const body = new ReadableStream<Uint8Array>({
        start(controller) {
          requestSignal?.addEventListener("abort", () => {
            controller.error(requestSignal.reason ?? new DOMException("aborted", "AbortError"));
          }, { once: true });
        },
      });
      responseReady();
      return new Response(body, { status: 202, headers: { "Content-Type": "application/json" } });
    }) as unknown as typeof fetch;
    const client = clientWith(fetchImpl);
    const controller = new AbortController();
    const pending = client.submitStreamFrame(
      "sess-1", connectionToken, 0, new Blob(["f"]), { signal: controller.signal });
    await ready;
    controller.abort(new DOMException("caller stopped waiting", "AbortError"));

    const failure = await pending.catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
    expect(failure).toMatchObject({ path: "/api/v1/streams/sess-1/frames/0" });
    expect(fetchImpl).toHaveBeenCalledTimes(1);
  });

  it("keeps frame credential setup under abort control and avoids dispatch after abort", async () => {
    let releaseToken!: (token: string) => void;
    const token = new Promise<string>((resolve) => { releaseToken = resolve; });
    const { fetchImpl, calls } = recordedFetch(() => jsonResponse({
      acceptedSequence: 0, bufferedBytes: 1, backpressured: false,
    }, 202));
    const client = createMediaCanonicalClient({
      baseUrl: "https://media.example.test", tenantId: "tenant-1",
      defaultHeaders: { "X-Principal-Id": "principal-1" },
      getAccessToken: () => token, fetchImpl,
    });
    const controller = new AbortController();
    const pending = client.submitStreamFrame(
      "sess-1", connectionToken, 0, new Blob(["f"]), { signal: controller.signal });
    controller.abort(new DOMException("cancelled before dispatch", "AbortError"));
    releaseToken("token");
    const failure = await pending.catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(DOMException);
    expect(failure).not.toBeInstanceOf(MediaOperationAmbiguousError);
    expect(calls).toHaveLength(0);
  });

  it("times out frame credential setup before dispatch", async () => {
    vi.useFakeTimers();
    try {
      const fetchImpl = vi.fn() as unknown as typeof fetch;
      const client = createMediaCanonicalClient({
        baseUrl: "https://media.example.test", tenantId: "tenant-1",
        defaultHeaders: { "X-Principal-Id": "principal-1" },
        getAccessToken: () => new Promise<string>(() => undefined), fetchImpl,
        requestTimeoutMs: 5,
      });
      const pending = client.submitStreamFrame("sess-1", connectionToken, 0, new Blob(["f"]));
      const failurePromise = pending.catch((error: unknown) => error);
      await vi.advanceTimersByTimeAsync(6);
      const failure = await failurePromise;
      expect(failure).toBeInstanceOf(DOMException);
      expect((failure as DOMException).name).toBe("TimeoutError");
      expect(fetchImpl).not.toHaveBeenCalled();
    } finally {
      vi.useRealTimers();
    }
  });

  it.each([429, 503])("maps retryable frame HTTP %s to OUTCOME_UNKNOWN", async (status) => {
    const { fetchImpl } = recordedFetch(() => jsonResponse({
      error: { code: "TEMPORARY_FAILURE", message: "try later", retryable: true },
      meta: { correlationId: `corr-${status}` },
    }, status));
    const client = clientWith(fetchImpl);
    const failure = await client.submitStreamFrame(
      "sess-1", connectionToken, 0, new Blob(["f"])).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
    expect((failure as MediaOperationAmbiguousError).cause).toBeInstanceOf(MediaClientError);
  });

  it("rejects frame mutation redirects without following or replaying the frame", async () => {
    const { fetchImpl, calls } = recordedFetch((_url, init) => {
      expect(init.redirect).toBe("error");
      throw new TypeError("redirect mode error");
    });
    const client = clientWith(fetchImpl);
    const failure = await client.submitStreamFrame(
      "sess-1", connectionToken, 0, new Blob(["f"])).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
    expect((failure as MediaOperationAmbiguousError).requestId).toMatch(/^[0-9a-f-]{36}$/u);
    expect(calls).toHaveLength(1);
  });

  it.each([
    new Response("", { status: 202 }),
    jsonResponse({ acceptedSequence: "invalid", bufferedBytes: 1, backpressured: false }, 202),
  ])("maps malformed frame acknowledgement to OUTCOME_UNKNOWN", async (response) => {
    const { fetchImpl } = recordedFetch(() => response);
    const client = clientWith(fetchImpl);
    const failure = await client.submitStreamFrame(
      "sess-1", connectionToken, 0, new Blob(["f"])).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
  });

  it("preserves a definitive frame 403 response", async () => {
    const { fetchImpl } = recordedFetch(() => jsonResponse({
      error: { code: "STREAM_REVOKED", message: "purpose revoked", retryable: false },
      meta: { correlationId: "corr-403" },
    }, 403));
    const client = clientWith(fetchImpl);
    const failure = await client.submitStreamFrame(
      "sess-1", connectionToken, 0, new Blob(["f"])).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaClientError);
    expect((failure as MediaClientError).statusCode).toBe(403);
    expect((failure as MediaClientError).detail.retryable).toBe(false);
  });

  it("a generic 409 on connect is OUTCOME_UNKNOWN after dispatch", async () => {
    const { fetchImpl } = recordedFetch(() => jsonResponse({
      error: { code: "STREAM_LEASE_CONFLICT", message: "lease held", retryable: false },
      meta: { correlationId: "corr-409" },
    }, 409));
    const client = clientWith(fetchImpl);
    const failure = await client.connectStream("sess-1", connectionToken).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaOperationAmbiguousError);
    expect((failure as MediaOperationAmbiguousError).path).toBe("/api/v1/streams/sess-1/connect");
    expect((failure as MediaOperationAmbiguousError).requestId).toMatch(/^[0-9a-f-]{36}$/u);
  });

  it("rejects a short or absent connection token before any dispatch", async () => {
    const fetchImpl = vi.fn() as unknown as typeof fetch;
    const client = clientWith(fetchImpl);
    await expect(client.connectStream("sess-1", "short")).rejects.toThrow(/connectionToken/u);
    await expect(client.closeStream("sess-1", "")).rejects.toThrow(/connectionToken/u);
    expect(fetchImpl).not.toHaveBeenCalled();
  });

  it("watch, check-outcome and cursor pagination are explicit NOT_ADMITTED", async () => {
    const client = clientWith(vi.fn() as unknown as typeof fetch);
    await expect(client.watchStream("sess-1")).rejects.toBeInstanceOf(MediaOperationNotAdmittedError);
    await expect(client.checkOutcome("op-1")).rejects.toBeInstanceOf(MediaOperationNotAdmittedError);
    await expect(client.listJobsPage("cursor-1")).rejects.toBeInstanceOf(MediaOperationNotAdmittedError);
  });
});

describe("canonical parsers", () => {
  it("rejects unknown lifecycle fields, mismatched aliases, and malformed public identifiers", () => {
    const alias = `r1_${"a".repeat(64)}`;
    const event = { schemaVersion: "1.0.0", eventRef: `r1_${"b".repeat(64)}`, eventType: "media.upload.started",
      tenantRef: `r1_${"c".repeat(64)}`, principalRef: `r1_${"d".repeat(64)}`,
      correlationRef: `r1_${"e".repeat(64)}`, causationRef: "", aggregateType: "upload", aggregateRef: alias,
      aggregateVersion: 1, classification: "INTERNAL", occurredAt: timestamp,
      appendFinality: "NON_FINAL_APPEND", terminalReadbackRequired: false };
    const valid = { recordVersion: 1, event, data: { uploadId: alias, expectedByteLength: 12 } };
    const parsed = parseCanonicalNativeLifecycleFeedRecord(valid);
    if (!("uploadId" in parsed.data)) throw new Error("expected upload-started event");
    expect(parsed.data.uploadId).toBe(alias);
    expect(() => parseCanonicalNativeLifecycleFeedRecord({ ...valid, data: { ...valid.data, rawUploadId: "upload-1" } }))
      .toThrow(/strict contract/u);
    expect(() => parseCanonicalNativeLifecycleFeedRecord({ ...valid, data: { uploadId: `r1_${"f".repeat(64)}`, expectedByteLength: 12 } }))
      .toThrow(/aggregate alias/u);
  });

  it("accepts explicitly omitted attempt aliases on pre-attempt terminal events and empty completed outputs", () => {
    const alias = `r1_${"a".repeat(64)}`;
    const terminalRecord = (eventType: string, data: Record<string, unknown>) => ({
      recordVersion: 1,
      event: {
        schemaVersion: "1.0.0", eventRef: `r1_${"b".repeat(64)}`, eventType,
        tenantRef: `r1_${"c".repeat(64)}`, principalRef: `r1_${"d".repeat(64)}`,
        correlationRef: `r1_${"e".repeat(64)}`, causationRef: "", aggregateType: "job", aggregateRef: alias,
        aggregateVersion: 2, classification: "INTERNAL", occurredAt: timestamp,
        appendFinality: "NON_FINAL_APPEND", terminalReadbackRequired: true,
      },
      data,
    });

    expect(parseCanonicalNativeLifecycleFeedRecord(terminalRecord("media.job.cancelled", {
      jobId: alias, cancellationDisposition: "CONFIRMED_CANCELLED",
    })).data).not.toHaveProperty("attemptId");
    expect(parseCanonicalNativeLifecycleFeedRecord(terminalRecord("media.job.failed", {
      jobId: alias, jobState: "FAILED", failureCode: "INPUT_UNAVAILABLE",
    })).data).not.toHaveProperty("attemptId");
    const emptyOutput = parseCanonicalNativeLifecycleFeedRecord(terminalRecord("media.job.completed", {
      jobId: alias, attemptId: alias, jobState: "COMPLETED", outputVersionRefs: [],
    }));
    if (!("outputVersionRefs" in emptyOutput.data)) throw new Error("expected completed event");
    expect(emptyOutput.data.outputVersionRefs).toEqual([]);
    const packageResult = { operationRef: "media.deliver.transcode", artifactType: "DELIVERY_PACKAGE",
      result: { kind: "DELIVERY_PACKAGE", artifactVersionRef: alias } };
    const packageOutput = parseCanonicalNativeLifecycleFeedRecord(terminalRecord("media.job.completed", {
      jobId: alias, attemptId: alias, jobState: "COMPLETED", outputVersionRefs: [alias],
      transcodeResult: packageResult,
    }));
    if (!("transcodeResult" in packageOutput.data)) throw new Error("expected completed event");
    expect(packageOutput.data.transcodeResult).toEqual(packageResult);
    const noPackageRef = `r1_${"f".repeat(64)}`;
    const noPackageResult = { operationRef: "media.deliver.transcode", artifactType: "EXPLICIT_DELIVERY_OUTCOME",
      result: { kind: "EXPLICIT_DELIVERY_OUTCOME", reference: noPackageRef,
        disposition: "NO_RECONSTRUCTION_OR_INFERENCE" } };
    const noPackageOutput = parseCanonicalNativeLifecycleFeedRecord(terminalRecord("media.job.completed", {
      jobId: alias, attemptId: alias, jobState: "COMPLETED", outputVersionRefs: [],
      transcodeResult: noPackageResult,
    }));
    if (!("transcodeResult" in noPackageOutput.data)) throw new Error("expected completed event");
    expect(noPackageOutput.data.transcodeResult).toEqual(noPackageResult);
    expect(() => parseCanonicalNativeLifecycleFeedRecord(terminalRecord("media.job.completed", {
      jobId: alias, attemptId: alias, jobState: "COMPLETED", outputVersionRefs: [],
      transcodeResult: packageResult,
    }))).toThrow(/one public output reference/u);
    expect(() => parseCanonicalNativeLifecycleFeedRecord(terminalRecord("media.job.completed", {
      jobId: alias, attemptId: alias, jobState: "COMPLETED", outputVersionRefs: [alias],
      transcodeResult: noPackageResult,
    }))).toThrow(/empty public artifact manifest/u);
    expect(() => parseCanonicalNativeLifecycleFeedRecord(terminalRecord("media.job.failed", {
      jobId: alias, attemptId: null, jobState: "FAILED", failureCode: "INPUT_UNAVAILABLE",
    }))).toThrow(/r1 alias/u);
  });

  it("accepts the no-frame stream-close sentinel and rejects values below the P1 minimum", () => {
    const alias = `r1_${"a".repeat(64)}`;
    const closedRecord = (lastAcceptedSequence: unknown) => ({
      recordVersion: 1,
      event: {
        schemaVersion: "1.0.0", eventRef: `r1_${"b".repeat(64)}`, eventType: "media.stream.closed",
        tenantRef: `r1_${"c".repeat(64)}`, principalRef: `r1_${"d".repeat(64)}`,
        correlationRef: `r1_${"e".repeat(64)}`, causationRef: "", aggregateType: "stream", aggregateRef: alias,
        aggregateVersion: 2, classification: "INTERNAL", occurredAt: timestamp,
        appendFinality: "NON_FINAL_APPEND", terminalReadbackRequired: false,
      },
      data: { streamSessionId: alias, lastAcceptedSequence, streamState: "CLOSED" },
    });

    expect(parseCanonicalNativeLifecycleFeedRecord(closedRecord(-1)).data)
      .toHaveProperty("lastAcceptedSequence", -1);
    expect(() => parseCanonicalNativeLifecycleFeedRecord(closedRecord(-2)))
      .toThrow(/Invalid stream-closed data/u);
    expect(() => parseCanonicalNativeLifecycleFeedRecord(closedRecord(1.5)))
      .toThrow(/Invalid stream-closed data/u);
  });

  it("ProcessingJob tolerates unknown properties but requires exact enums", () => {
    const parsed: CanonicalProcessingJob = parseCanonicalProcessingJob(
      job({ extraRuntimeField: { nested: true } }));
    expect(parsed.status).toBe("RUNNING");
    expect(() => parseCanonicalProcessingJob(job({ status: "QUEUED" })))
      .toThrow(/outside the runtime enum/u);
    expect(() => parseCanonicalProcessingJob(job({ requestFingerprint: "md5:abc" })))
      .toThrow(/requestFingerprint/u);
    expect(() => parseCanonicalProcessingJob({ ...job(), version: 0 }))
      .toThrow(/bounded safe integer/u);
  });

  it("ProcessingJob validates RFC 3339 instants without normalizing invalid dates", () => {
    const validOffset = "2024-02-29T23:59:59.123456789+05:30";
    const parsed = parseCanonicalProcessingJob(job({ createdAt: validOffset, startedAt: null }));
    expect(parsed.createdAt).toBe(validOffset);
    expect(parsed.startedAt).toBeNull();
    expect(parseCanonicalProcessingJob(job({
      createdAt: "2024-02-29t23:59:59.123456789z",
    })).createdAt).toBe("2024-02-29t23:59:59.123456789z");
    const highPrecisionFraction = "2024-02-29T23:59:59.12345678901234567890Z";
    expect(parseCanonicalProcessingJob(job({ createdAt: highPrecisionFraction })).createdAt)
      .toBe(highPrecisionFraction);
    expect(parseCanonicalProcessingJob(job({
      createdAt: "2016-12-31T23:59:60Z",
    })).createdAt).toBe("2016-12-31T23:59:60Z");
    expect(parseCanonicalProcessingJob(job({
      createdAt: "2017-01-01T00:59:60+01:00",
    })).createdAt).toBe("2017-01-01T00:59:60+01:00");
    for (const invalid of [
      "2026-02-30T12:00:00Z",
      "2026-13-01T12:00:00Z",
      "2026-01-01T25:00:00Z",
      "2026-10-30T12:00:60Z",
      "2016-12-31T22:59:60Z",
      "2026-01-01T12:00:00.Z",
      "not-a-date",
      "2026-01-01T12:00:00",
    ]) {
      expect(() => parseCanonicalProcessingJob(job({ createdAt: invalid })))
        .toThrow(/RFC 3339 date-time/u);
    }
    expect(() => parseCanonicalProcessingJob(job({ completedAt: "2026-04-31T12:00:00Z" })))
      .toThrow(/RFC 3339 date-time/u);
  });

  it("StreamSession is strict — unknown or missing fields reject", () => {
    expect(() => parseCanonicalStreamSession({ ...session(), sneak: 1 }))
      .toThrow(/do not match the runtime DTO/u);
    const { metadata: _drop, ...missingField } = session();
    expect(() => parseCanonicalStreamSession(missingField))
      .toThrow(/do not match the runtime DTO/u);
    expect(() => parseCanonicalStreamSession(session({ state: "ATTACHED" })))
      .toThrow(/outside the runtime enum/u);
    expect(parseCanonicalStreamSession(session()).finality).toBe("NONE");
  });
});
