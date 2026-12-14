import { describe, expect, it } from "vitest";
import {
  parseExportView,
  parseRenderView,
  readVerifiedContent,
} from "@audio-video/ui/screens";
import { createMediaStudioDevProjectOutputsPort } from "../src/dev-project-outputs-client";

const PROJECT = "project-7";
const REVISION = "revision-12";
function fetchResponse(status: number, body: unknown): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
  } as Response;
}

const DIGEST = "a".repeat(64);
const renderBody = (revisionId = REVISION) => ({
  scope: "DEV_ONLY",
  renderId: "render-artifact-1",
  artifact: {
    artifactId: "render-artifact-1", artifactVersionId: "artifact-version-4", contentType: "image/gif",
    sizeBytes: 3, sha256: DIGEST, artifactPath: "/api/v1/artifacts/render-artifact-1",
  },
  lineage: {
    scope: "DEV_ONLY", projectId: PROJECT, revisionId, timelineId: "timeline-2", timelineSemanticVersionId: "timeline-version-8",
    requestId: "render-request-1", engine: "fixture-renderer", format: "gif", width: 64, height: 64,
    framesPerSecond: 24, frameCount: 1, sourceCount: 1,
    sources: [{ clipId: "clip-1", trackId: "track-1", artifactId: "source-1", artifactVersionId: "source-version-1" }],
  },
  replayed: false,
});

const mp4RenderBody = () => {
  const body = renderBody();
  return {
    ...body,
    artifact: { ...body.artifact, contentType: "video/mp4" },
    lineage: {
      ...body.lineage,
      format: "mp4",
      frameCount: 24,
      encoding: {
        manifestSha256: DIGEST, videoCodec: "h264", audioCodec: "aac", videoFrameCount: 24,
        videoPtsExact: true, expectedDurationSeconds: 1, streamCount: 2,
        ffmpegVersion: "ffmpeg 7.0", ffprobeVersion: "ffprobe 7.0",
      },
    },
  };
};

const exportBody = (artifactVersionId = "artifact-version-4") => ({
  scope: "DEV_ONLY", requestId: "export-request-2", artifactId: "render-artifact-1", artifactVersionId,
  artifactDigest: DIGEST, destinationId: "destination-1", status: "PENDING", acknowledgedBytes: null,
  destinationConfirmed: false, replayed: false,
});

function binaryResponse(bytes: Uint8Array, contentType = "image/gif"): Response {
  return {
    status: 200,
    ok: true,
    headers: new Headers({ "Content-Type": contentType, "Content-Length": String(bytes.byteLength) }),
    body: new ReadableStream<Uint8Array>({ start(controller) { controller.enqueue(bytes); controller.close(); } }),
  } as Response;
}

describe("Media Studio DEV project outputs adapter", () => {
  it("uses exact same-origin render/read and export/read routes with typed status and body", async () => {
    const calls: Array<{ input: RequestInfo | URL; init?: RequestInit }> = [];
    const fetchImpl: typeof fetch = async (input, init) => {
      calls.push({ input, init });
      return String(input).endsWith("/renders")
        ? fetchResponse(201, renderBody())
        : String(input).endsWith("/renders/render-artifact-1")
          ? fetchResponse(200, renderBody())
          : String(input) === "/dev/v1/exports"
            ? fetchResponse(202, exportBody())
            : fetchResponse(200, exportBody());
    };
    const outputs = createMediaStudioDevProjectOutputsPort("host-bearer-token", "tenant-3", "principal-9", fetchImpl);

    const rendered = await outputs.requestRender(PROJECT, {
      requestId: "render-request-1", revisionId: REVISION, timelineId: "timeline-2",
      width: 64, height: 64, framesPerSecond: 24, format: "gif",
    });
    expect(rendered).toEqual({ status: 201, body: renderBody() });
    expect(parseRenderView(rendered.body, { projectId: PROJECT, revisionId: REVISION, format: "gif" }).artifactVersionId)
      .toBe("artifact-version-4");
    expect(calls[0]?.input).toBe(`http://127.0.0.1/dev/v1/projects/${PROJECT}/renders`);
    expect(JSON.parse(String(calls[0]?.init?.body))).toEqual({
      requestId: "render-request-1", revisionId: REVISION, timelineId: "timeline-2",
      width: 64, height: 64, framesPerSecond: 24, format: "gif",
    });

    const reopened = await outputs.getRender(PROJECT, "render-artifact-1");
    expect(reopened.status).toBe(200);
    expect(parseRenderView(reopened.body, { projectId: PROJECT, revisionId: REVISION }).revisionId).toBe(REVISION);
    expect(() => parseRenderView(renderBody("revision-older"), { projectId: PROJECT, revisionId: REVISION }))
      .toThrow(/exact project revision/u);
    expect(calls[1]?.input).toBe(`http://127.0.0.1/dev/v1/projects/${PROJECT}/renders/render-artifact-1`);

    const exportRequest = {
      requestId: "export-request-2", artifactId: "render-artifact-1", artifactVersionId: "artifact-version-4",
      destinationId: "destination-1",
    };
    const exported = await outputs.requestExport(exportRequest);
    expect(exported).toEqual({ status: 202, body: exportBody() });
    expect(parseExportView(exported.body, { ...exportRequest, sha256: DIGEST, sizeBytes: 3 }).destinationConfirmed)
      .toBe(false);
    expect(() => parseExportView(exportBody("newer-version"), { ...exportRequest, sha256: DIGEST, sizeBytes: 3 }))
      .toThrow(/exact artifact version/u);
    expect(calls[2]?.input).toBe("/dev/v1/exports");
    expect(JSON.parse(String(calls[2]?.init?.body))).toEqual(exportRequest);

    const exportRead = await outputs.getExport(exportRequest.requestId);
    expect(exportRead).toEqual({ status: 200, body: exportBody() });
    expect(calls[3]?.input).toBe(`/dev/v1/exports/${exportRequest.requestId}`);
    for (const [index, call] of calls.entries()) {
      const init = call.init;
      expect(init?.credentials).toBe("omit");
      expect(init?.cache).toBe("no-store");
      expect(init?.redirect).toBe("error");
      expect(init?.mode).toBe("same-origin");
      const headers = new Headers(init?.headers);
      expect(headers.get("Authorization")).toBe("Bearer host-bearer-token");
      expect(headers.get("X-Tenant-ID")).toBe("tenant-3");
      expect(headers.get("X-Principal-Id")).toBe(index < 2 ? "principal-9" : null);
    }
  });

  it("preserves verified MP4 encoding metadata through the canonical SDK adapter", async () => {
    const calls: Array<{ input: RequestInfo | URL; init?: RequestInit }> = [];
    const outputs = createMediaStudioDevProjectOutputsPort("token", "tenant-3", "principal-9", async (input, init) => {
      calls.push({ input, init });
      return fetchResponse(201, mp4RenderBody());
    });

    const result = await outputs.requestRender(PROJECT, {
      requestId: "render-request-1", revisionId: REVISION, timelineId: "timeline-2",
      width: 64, height: 64, framesPerSecond: 24, format: "mp4",
    });
    const view = parseRenderView(result.body, { projectId: PROJECT, revisionId: REVISION, format: "mp4" });
    expect(view.encoding).toEqual({
      manifestSha256: DIGEST, videoCodec: "h264", audioCodec: "aac", videoPtsExact: true,
      videoFrameCount: 24, expectedDurationSeconds: 1,
    });
    expect(calls[0]?.input).toBe(`http://127.0.0.1/dev/v1/projects/${PROJECT}/renders`);
  });

  it("preserves the 201 status for a schema-invalid render response", async () => {
    const malformed = {
      ...renderBody(),
      lineage: { ...renderBody().lineage, projectId: "different-project" },
    };
    const outputs = createMediaStudioDevProjectOutputsPort("token", "tenant-3", "principal-9", async () =>
      fetchResponse(201, malformed));

    let failure: unknown;
    try {
      await outputs.requestRender(PROJECT, {
        requestId: "render-request-1", revisionId: REVISION, timelineId: "timeline-2",
        width: 64, height: 64, framesPerSecond: 24, format: "gif",
      });
    } catch (error) {
      failure = error;
    }
    expect(failure).toMatchObject({ name: "DevOutputsHostError", code: "INVALID_RESPONSE", status: 201 });
  });

  it("preserves exact review subject and closed comment fields without forwarding annotation data", async () => {
    const calls: Array<{ input: RequestInfo | URL; init?: RequestInit }> = [];
    const fetchImpl: typeof fetch = async (input, init) => {
      calls.push({ input, init });
      return fetchResponse(201, { scope: "DEV_ONLY" });
    };
    const outputs = createMediaStudioDevProjectOutputsPort("host-bearer-token", "tenant-3", "principal-9", fetchImpl);
    const subject = {
      kind: "ARTIFACT_VERSION" as const,
      artifactId: "render-artifact-1",
      artifactVersionId: "artifact-version-4",
    };
    const comment = {
      requestId: "comment-request-1",
      expectedCaseRevision: 4,
      text: "Keep the exact frame timing.",
      disposition: "OPEN" as const,
    };

    await outputs.openReview(subject);
    await outputs.addReviewComment("review.case-1", comment);

    expect(calls[0]?.input).toBe("/dev/v1/reviews");
    expect(calls[0]?.init?.method).toBe("POST");
    expect(JSON.parse(String(calls[0]?.init?.body))).toEqual({ subject });
    expect(calls[1]?.input).toBe("/dev/v1/reviews/review.case-1/comments");
    expect(calls[1]?.init?.method).toBe("POST");
    expect(JSON.parse(String(calls[1]?.init?.body))).toEqual(comment);
    for (const call of calls) {
      const init = call.init;
      expect(init?.credentials).toBe("omit");
      expect(init?.cache).toBe("no-store");
      expect(init?.redirect).toBe("error");
      expect(init?.mode).toBe("same-origin");
      const headers = new Headers(init?.headers);
      expect(headers.get("Authorization")).toBe("Bearer host-bearer-token");
      expect(headers.get("X-Tenant-ID")).toBe("tenant-3");
      expect(headers.has("X-Principal-Id")).toBe(false);
    }

    const withUnsupportedAnnotation = { ...comment, annotation: { secret: "must not be forwarded" } };
    await expect(outputs.addReviewComment("review.case-1", withUnsupportedAnnotation))
      .rejects.toMatchObject({ name: "DevOutputsHostError", code: "INVALID_REQUEST", status: 400 });
    expect(calls).toHaveLength(2);
  });

  it("preserves the closed review decision body and rejects caller-supplied reviewer identity before fetch", async () => {
    const calls: Array<{ input: RequestInfo | URL; init?: RequestInit }> = [];
    const fetchImpl: typeof fetch = async (input, init) => {
      calls.push({ input, init });
      return fetchResponse(201, { scope: "DEV_ONLY" });
    };
    const outputs = createMediaStudioDevProjectOutputsPort("host-bearer-token", "tenant-3", "principal-9", fetchImpl);
    const decision = {
      requestId: "decision-request-1",
      expectedCaseRevision: 4,
      decision: "REQUEST_CHANGES" as const,
      scope: "QUALITY" as const,
      reason: "Clarify the transition timing.",
      confirmed: true as const,
    };

    await outputs.recordReviewDecision("review.case-1", decision);

    expect(calls[0]?.input).toBe("/dev/v1/reviews/review.case-1/decisions");
    expect(calls[0]?.init?.method).toBe("POST");
    expect(JSON.parse(String(calls[0]?.init?.body))).toEqual(decision);
    const headers = new Headers(calls[0]?.init?.headers);
    expect(headers.get("Authorization")).toBe("Bearer host-bearer-token");
    expect(headers.get("X-Tenant-ID")).toBe("tenant-3");
    expect(headers.has("X-Principal-Id")).toBe(false);

    const withCallerSuppliedReviewer = { ...decision, reviewerPrincipalId: "forged-reviewer" };
    await expect(outputs.recordReviewDecision("review.case-1", withCallerSuppliedReviewer))
      .rejects.toMatchObject({ name: "DevOutputsHostError", code: "INVALID_REQUEST", status: 400 });
    expect(calls).toHaveLength(1);
  });

  it("marks unreadable successful or server-error writes as ambiguous while keeping malformed reads invalid", async () => {
    const calls: Array<{ input: RequestInfo | URL; init?: RequestInit }> = [];
    const unreadable = (status: number) => ({
      ok: status >= 200 && status < 300,
      status,
      json: async () => { throw new SyntaxError("truncated JSON"); },
    } as unknown as Response);
    const outputs = createMediaStudioDevProjectOutputsPort("host-bearer-token", "tenant-3", "principal-9", async (input, init) => {
      calls.push({ input, init });
      return unreadable(init?.method === "GET" ? 200 : calls.length === 1 ? 201 : 500);
    });
    const comment = {
      requestId: "comment-request-ambiguous",
      expectedCaseRevision: 4,
      text: "Keep the exact frame timing.",
      disposition: "OPEN" as const,
    };

    await expect(outputs.addReviewComment("review.case-1", comment))
      .rejects.toMatchObject({ name: "DevOutputsHostError", code: "OUTCOME_UNKNOWN", status: 201 });
    expect(JSON.parse(String(calls[0]?.init?.body))).toEqual(comment);
    await expect(outputs.requestExport({
      requestId: "export-request-ambiguous", artifactId: "render-artifact-1",
      artifactVersionId: "artifact-version-4", destinationId: "destination-1",
    })).rejects.toMatchObject({ name: "DevOutputsHostError", code: "OUTCOME_UNKNOWN", status: 500 });
    await expect(outputs.getReview("review.case-1"))
      .rejects.toMatchObject({ name: "DevOutputsHostError", code: "INVALID_RESPONSE", status: 200 });
    expect(calls).toHaveLength(3);
  });

  it("sends exact assignment and revocation bodies and rejects unsupported actor fields before fetch", async () => {
    const calls: Array<{ input: RequestInfo | URL; init?: RequestInit }> = [];
    const fetchImpl: typeof fetch = async (input, init) => {
      calls.push({ input, init });
      return fetchResponse(201, { scope: "DEV_ONLY" });
    };
    const outputs = createMediaStudioDevProjectOutputsPort("host-bearer-token", "tenant-3", "principal-9", fetchImpl);
    const assignment = {
      requestId: "assignment-request-1",
      expectedCaseRevision: 4,
      reviewerPrincipalId: "reviewer-4",
      scopes: ["QUALITY", "PROVENANCE"] as const,
      expiresAt: new Date(Date.now() + 60_000).toISOString(),
    };
    const revocation = { requestId: "revoke-request-1", expectedCaseRevision: 5 };

    await outputs.assignReviewer("review.case-1", assignment);
    await outputs.revokeReviewAssignment("review.case-1", "assignment-4", revocation);

    expect(calls[0]?.input).toBe("/dev/v1/reviews/review.case-1/assignments");
    expect(JSON.parse(String(calls[0]?.init?.body))).toEqual(assignment);
    expect(calls[1]?.input).toBe("/dev/v1/reviews/review.case-1/assignments/assignment-4/revoke");
    expect(JSON.parse(String(calls[1]?.init?.body))).toEqual(revocation);

    const withCallerActor = { ...assignment, actorPrincipalId: "forged-actor" };
    await expect(outputs.assignReviewer("review.case-1", withCallerActor))
      .rejects.toMatchObject({ name: "DevOutputsHostError", code: "INVALID_REQUEST", status: 400 });
    const withCallerIdentity = { ...revocation, principalId: "forged-principal" };
    await expect(outputs.revokeReviewAssignment("review.case-1", "assignment-4", withCallerIdentity))
      .rejects.toMatchObject({ name: "DevOutputsHostError", code: "INVALID_REQUEST", status: 400 });
    expect(calls).toHaveLength(2);
  });

  it("reads bounded exact artifact bytes with versionId and If-Match, without sending principal identity", async () => {
    const calls: Array<{ input: RequestInfo | URL; init?: RequestInit }> = [];
    const bytes = new Uint8Array([1, 2, 3]);
    const fetchImpl: typeof fetch = async (input, init) => {
      calls.push({ input, init });
      return binaryResponse(bytes);
    };
    const outputs = createMediaStudioDevProjectOutputsPort("host-bearer-token", "tenant-3", "principal-9", fetchImpl);
    const verified = await readVerifiedContent({ readArtifactContent: outputs.readArtifactContent! }, {
      artifactId: "render-artifact-1", artifactVersionId: "artifact-version-4", contentType: "image/gif",
      sizeBytes: bytes.byteLength, sha256: DIGEST,
    }, { digest: async () => DIGEST });

    expect(verified).toEqual({ bytes, contentType: "image/gif", sha256: DIGEST });
    expect(calls[0]?.input).toBe(`/dev/v1/artifacts/render-artifact-1/content?versionId=artifact-version-4`);
    expect(calls[0]?.init?.method).toBe("GET");
    expect(calls[0]?.init?.credentials).toBe("omit");
    expect(calls[0]?.init?.cache).toBe("no-store");
    expect(calls[0]?.init?.redirect).toBe("error");
    expect(calls[0]?.init?.mode).toBe("same-origin");
    const headers = new Headers(calls[0]?.init?.headers);
    expect(headers.get("Authorization")).toBe("Bearer host-bearer-token");
    expect(headers.get("X-Tenant-ID")).toBe("tenant-3");
    expect(headers.get("If-Match")).toBe(`sha256:${DIGEST}`);
    expect(headers.has("X-Principal-Id")).toBe(false);
  });

  it("rejects digest-shaped artifact versions before fetching content", async () => {
    let calls = 0;
    const outputs = createMediaStudioDevProjectOutputsPort("host-bearer-token", "tenant-3", null, async () => {
      calls += 1;
      return binaryResponse(new Uint8Array([1, 2, 3]));
    });

    for (const artifactVersionId of [DIGEST, `sha256:${DIGEST}`]) {
      await expect(outputs.readArtifactContent!({
        artifactId: "render-artifact-1", artifactVersionId, sha256: DIGEST, maxBytes: 3,
      })).rejects.toMatchObject({ name: "DevContentError", code: "INVALID_REQUEST", status: 400 });
    }
    expect(calls).toBe(0);
  });

  it("keeps denied and interrupted output requests typed and rejects oversized content before exposing bytes", async () => {
    const deniedPort = createMediaStudioDevProjectOutputsPort("token", "tenant-3", "principal-9", async () => fetchResponse(403, {
      error: { code: "ARTIFACT_PERMISSION_REQUIRED", message: "Denied", retryable: false },
      meta: { correlationId: "correlation-1" },
    }));
    await expect(deniedPort.requestRender(PROJECT, {
      requestId: "render-request-1", revisionId: REVISION, timelineId: "timeline-2",
      width: 64, height: 64, framesPerSecond: 24, format: "gif",
    })).rejects.toMatchObject({ name: "DevOutputsHostError", code: "ARTIFACT_PERMISSION_REQUIRED", status: 403 });

    const unknownPort = createMediaStudioDevProjectOutputsPort("token", "tenant-3", "principal-9", async () => {
      throw new TypeError("connection failed");
    });
    await expect(unknownPort.requestRender(PROJECT, {
      requestId: "render-request-1", revisionId: REVISION, timelineId: "timeline-2",
      width: 64, height: 64, framesPerSecond: 24, format: "gif",
    })).rejects.toMatchObject({ name: "DevOutputsHostError", code: "OUTCOME_UNKNOWN", status: 0 });
    await expect(unknownPort.getRender(PROJECT, "render-artifact-1"))
      .rejects.toMatchObject({ name: "DevOutputsHostError", code: "OUTCOME_UNKNOWN", status: 0 });
    await expect(unknownPort.readArtifactContent!({
      artifactId: "render-artifact-1", artifactVersionId: "artifact-version-4", sha256: DIGEST, maxBytes: 3,
    })).rejects.toMatchObject({ name: "DevContentError", code: "OUTCOME_UNKNOWN", status: 0 });

    const oversized = createMediaStudioDevProjectOutputsPort("token", "tenant-3", null, async () => binaryResponse(new Uint8Array([1, 2, 3])));
    await expect(oversized.readArtifactContent!({
      artifactId: "render-artifact-1", artifactVersionId: "artifact-version-4", sha256: DIGEST, maxBytes: 2,
    })).rejects.toMatchObject({ name: "DevContentError", code: "CONTENT_TOO_LARGE", status: 200 });
  });
});
