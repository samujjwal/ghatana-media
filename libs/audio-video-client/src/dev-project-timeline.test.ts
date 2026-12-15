import { describe, expect, it, vi } from "vitest";
import {
  MediaDevProjectTimelineClient,
  MediaDevProjectTimelineError,
} from "./dev-project-timeline.js";
import type { SaveDevStoryboardPlanRequest } from "./dev-project-timeline.js";

const context = {
  tenantId: "tenant-dev",
  principalId: "principal-dev",
  selectedAuthorizedWorkspaceId: "dev-workspace.abc123",
  workspaceName: "Private DEV_ONLY workspace",
  authority: "synthetic-local-owner-scope; no Shared membership or production authority",
  capabilities: { artifactUpload: false, artifactRead: false },
  scope: "DEV_ONLY",
};

const artifactUploadPolicy = {
  schemaVersion: "media.dev.artifact-upload-policy.v1",
  scope: "DEV_ONLY",
  maxChunkBytes: 4 * 1024 * 1024,
};

const initialRevision = {
  tenantId: "tenant-dev",
  projectId: "project-1",
  revisionId: "revision-1",
  parentRevisionId: null,
  timelines: [],
};

const project = {
  tenantId: "tenant-dev",
  projectId: "project-1",
  workspaceId: context.selectedAuthorizedWorkspaceId,
  ownerPrincipalId: "principal-dev",
  title: "Local edit",
  headRevisionId: "revision-1",
};

const clip = {
  clipId: "clip-main",
  sceneId: "scene-main",
  trackId: "video-main",
  source: { artifactId: "artifact-main", artifactVersionId: "av1_source_asset_1" },
  sourceIn: { ticks: "9007199254740993", rateNumerator: "30000", rateDenominator: "1001", clock: "SOURCE_PRESENTATION" as const },
  sourceOut: { ticks: "9007199254743993", rateNumerator: "30000", rateDenominator: "1001", clock: "SOURCE_PRESENTATION" as const },
  storyStart: { ticks: "0", rateNumerator: "24", rateDenominator: "1", clock: "STORY" as const },
  storyDuration: { ticks: "240", rateNumerator: "24", rateDenominator: "1", clock: "STORY" as const },
};

function jsonResponse(value: unknown, status = 200): Response {
  return new Response(JSON.stringify(value), { status, headers: { "Content-Type": "application/json" } });
}

async function listQueryFingerprint(workspaceId: string, pageToken?: string): Promise<string> {
  const fields = [String(pageToken === undefined ? 3 : 4), workspaceId,
    ...(pageToken === undefined ? [] : [pageToken]), context.tenantId, context.principalId];
  const canonical = fields.map((field) => `${field.length}:${field}`).join("");
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(canonical)));
  return `sha256:${[...digest].map((byte) => byte.toString(16).padStart(2, "0")).join("")}`;
}

function storyboardRequest(): SaveDevStoryboardPlanRequest {
  const sceneRef = { objectType: "media.domain.scene-graph", identity: {
    tenantId: context.tenantId, projectId: "project-1", sceneGraphId: "graph-1", semanticVersion: "graph-v1",
  } } as const;
  const sourceRef = { objectType: "media.domain.artifact-version", identity: {
    tenantId: context.tenantId, artifactId: "artifact-main", versionId: "owner-version-1",
  } } as const;
  const time = (ticks: string) => ({ clockKind: "story", clockId: "story-main", streamId: "stream-main",
    originRef: "origin-1", ticks, secondsPerTick: { numerator: "1", denominator: "24" } });
  return {
    requestId: "storyboard-request-1",
    expectedParentOrRevision: { objectType: "media.domain.project-revision", identity: {
      tenantId: context.tenantId, projectId: "project-1", revisionId: "revision-1",
    } },
    scenePlanRef: { objectType: "media.domain.scene-plan", identity: {
      tenantId: context.tenantId, projectId: "project-1", scenePlanId: "plan-1", semanticVersion: "v1",
    } },
    sceneRefs: [sceneRef],
    timelineRef: { objectType: "media.domain.timeline", identity: {
      tenantId: context.tenantId, projectId: "project-1", timelineId: "timeline-1", semanticVersionId: "tv1",
    } },
    authoredDraft: {
      projectRevisionRef: { objectType: "media.domain.project-revision", identity: {
        tenantId: context.tenantId, projectId: "project-1", revisionId: "revision-1",
      } },
      storyTimebase: { clockKind: "story", clockId: "story-main", streamId: "stream-main", originRef: "origin-1",
        secondsPerTick: { numerator: "1", denominator: "24" }, originTicks: "0", unit: "tick" },
      brief: { briefId: "brief-1", semanticVersion: "brief-v1", purpose: "storyboard", narrative: "An owner brief.",
        exactReferences: [sourceRef] },
      scenes: [{ sceneId: "scene-1", order: 0, intent: "Open", sourceVersionRefs: [sourceRef],
        interval: { start: time("0"), end: time("24") }, continuity: "needs-review",
        shots: [{ shotId: "shot-1", order: 0, intent: "Establish", sourceVersionRefs: [sourceRef],
          interval: { start: time("0"), end: time("24") } }] }],
      transitionSpecs: [],
    },
  };
}

function canonicalJson(value: unknown): string {
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(",")}]`;
  if (value && typeof value === "object") {
    const entries = Object.entries(value).sort(([left], [right]) => left < right ? -1 : left > right ? 1 : 0);
    return `{${entries.map(([key, nested]) => `${JSON.stringify(key)}:${canonicalJson(nested)}`).join(",")}}`;
  }
  return JSON.stringify(value) ?? "null";
}

async function sha256Text(value: string): Promise<string> {
  const bytes = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value)));
  return `sha256:${[...bytes].map((byte) => byte.toString(16).padStart(2, "0")).join("")}`;
}

async function storyboardAcknowledgement(request: SaveDevStoryboardPlanRequest): Promise<Record<string, unknown>> {
  const targetDigest = await sha256Text(canonicalJson(request.scenePlanRef));
  const storeReceiptRef = "scene-plan-edition-receipt:owner-1";
  const acceptedAt = "2026-12-12T12:00:00Z";
  const receiptDigest = await sha256Text(`${request.requestId}\u0000${targetDigest}\u0000${storeReceiptRef}\u0000${acceptedAt}`);
  const authored = request.authoredDraft;
  return {
    operationRef: "media.operation.action.save-storyboard-revision", actionRef: "media.action.save-storyboard-revision",
    outcome: "ACKNOWLEDGED", requestId: request.requestId, targetRefs: [request.scenePlanRef],
    ownerReceipt: { operationRef: "media.operation.action.save-storyboard-revision",
      actionRef: "media.action.save-storyboard-revision", requestId: request.requestId, targetDigest,
      acceptedAt, receiptDigest, storeReceiptRef },
    persistedEdition: { scenePlanRef: request.scenePlanRef, projectRevisionRef: authored.projectRevisionRef,
      storyTimebase: authored.storyTimebase, brief: authored.brief, scenes: authored.scenes,
      transitionSpecs: authored.transitionSpecs, state: "PERSISTED_DRAFT" },
    boundRefs: { projectRevisionRef: authored.projectRevisionRef, timelineRef: request.timelineRef,
      orderedSceneRefs: request.sceneRefs },
    observedAt: "2026-12-12T12:00:01Z",
  };
}

function storyboardSceneGraphObservation(request: SaveDevStoryboardPlanRequest,
                                         resolution: "RESOLVED_EXACT" | "STALE" | "UNKNOWN" = "RESOLVED_EXACT"): Record<string, unknown> {
  const plan = request.scenePlanRef.identity;
  const revision = request.authoredDraft.projectRevisionRef.identity;
  const timeline = request.timelineRef.identity;
  const base = { resolution, observedAt: "2026-12-12T12:00:02Z", sceneGraphs: [],
    sourceRightsDisposition: "UNKNOWN", reviewDisposition: "UNKNOWN", contentBytesReturned: false,
    renderAdmission: "NOT_ADMITTED" };
  if (resolution !== "RESOLVED_EXACT") return base;
  return {
    ...base,
    scenePlanRef: { tenantId: context.tenantId, projectId: plan.projectId, scenePlanId: plan.scenePlanId, semanticVersion: plan.semanticVersion },
    projectRevisionRef: { tenantId: context.tenantId, projectId: revision.projectId, revisionId: revision.revisionId },
    timelineRef: { tenantId: context.tenantId, projectId: timeline.projectId, timelineId: timeline.timelineId, semanticVersionId: timeline.semanticVersionId },
    sceneGraphs: request.sceneRefs.map((ref) => ({
      sceneGraphRef: { tenantId: context.tenantId, ...ref.identity },
      contentDigest: `sha256:${"c".repeat(64)}`, assetVersionRefs: [],
    })),
  };
}

describe("Media DEV_ONLY project timeline client", () => {
  it("creates an exact confirmed storyboard command and accepts only matching durable readback", async () => {
    const request = storyboardRequest();
    const response = await storyboardAcknowledgement(request);
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse(response));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });

    const saved = await client.saveStoryboardPlan("project-1", request);
    expect(saved).toMatchObject({ outcome: "ACKNOWLEDGED", requestId: request.requestId,
      persistedEdition: { state: "PERSISTED_DRAFT" }, ownerReceipt: { storeReceiptRef: "scene-plan-edition-receipt:owner-1" } });
    const [contextCall, actionCall] = fetcher.mock.calls;
    expect(contextCall?.[0]).toBe("http://127.0.0.1:8093/dev/v1/context");
    expect(actionCall?.[0]).toBe("http://127.0.0.1:8093/dev/v1/projects/project-1/storyboard-plans");
    expect(actionCall?.[1]).toMatchObject({ method: "POST", credentials: "omit", redirect: "error", cache: "no-store" });
    expect(new Headers(actionCall?.[1]?.headers).get("authorization")).toBe("Bearer token");
    const body = JSON.parse(String(actionCall?.[1]?.body)) as Record<string, unknown>;
    const confirmation = body.explicitConfirmation as Record<string, unknown>;
    const effect = { ...body }; delete effect.explicitConfirmation;
    await expect(sha256Text(canonicalJson(effect))).resolves.toBe(confirmation.effectDigest);
    await expect(sha256Text(canonicalJson(request.scenePlanRef))).resolves.toBe(saved.ownerReceipt.targetDigest);
  });

  it("reads exact ordered SceneGraph metadata for the saved edition without upgrading authority", async () => {
    const request = storyboardRequest();
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse(storyboardSceneGraphObservation(request)));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });

    const observed = await client.resolveStoryboardSceneGraphs("project-1", request);
    expect(observed).toMatchObject({ resolution: "RESOLVED_EXACT", sourceRightsDisposition: "UNKNOWN",
      reviewDisposition: "UNKNOWN", contentBytesReturned: false, renderAdmission: "NOT_ADMITTED" });
    expect(observed.sceneGraphs[0]?.sceneGraphRef).toEqual({ tenantId: context.tenantId, ...request.sceneRefs[0]!.identity });
    const [contextCall, resolverCall] = fetcher.mock.calls;
    expect(contextCall?.[0]).toBe("http://127.0.0.1:8093/dev/v1/context");
    expect(resolverCall?.[0]).toBe("http://127.0.0.1:8093/dev/v1/projects/project-1/storyboard-scene-graphs/resolve");
    expect(resolverCall?.[1]).toMatchObject({ method: "POST", credentials: "omit", redirect: "error", cache: "no-store" });
    const body = JSON.parse(String(resolverCall?.[1]?.body)) as Record<string, unknown>;
    expect(body).toEqual({
      scenePlanRef: { projectId: "project-1", scenePlanId: "plan-1", semanticVersion: "v1" },
      projectRevisionRef: { projectId: "project-1", revisionId: "revision-1" },
      timelineRef: { projectId: "project-1", timelineId: "timeline-1", semanticVersionId: "tv1" },
      sceneRefs: [{ projectId: "project-1", sceneGraphId: "graph-1", semanticVersion: "graph-v1" }],
    });
  });

  it.each(["STALE", "UNKNOWN"] as const)("preserves a %s resolver outcome without partial SceneGraph results", async (resolution) => {
    const request = storyboardRequest();
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse(storyboardSceneGraphObservation(request, resolution)));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.resolveStoryboardSceneGraphs("project-1", request)).resolves.toMatchObject({
      resolution, sceneGraphs: [], sourceRightsDisposition: "UNKNOWN", reviewDisposition: "UNKNOWN", renderAdmission: "NOT_ADMITTED",
    });
  });

  it("rejects reordered resolver metadata or any rights/review/render authority upgrade", async () => {
    const request = storyboardRequest();
    const mismatch = storyboardSceneGraphObservation(request);
    const graphRows = mismatch.sceneGraphs as Array<Record<string, unknown>>;
    graphRows[0] = { ...graphRows[0]!, sceneGraphRef: { tenantId: context.tenantId, projectId: "project-1", sceneGraphId: "other-graph", semanticVersion: "v1" } };
    const fetcher = vi.fn<typeof fetch>().mockResolvedValueOnce(jsonResponse(context)).mockResolvedValueOnce(jsonResponse(mismatch));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.resolveStoryboardSceneGraphs("project-1", request)).rejects.toMatchObject({ code: "INVALID_RESPONSE" });

    const upgraded = storyboardSceneGraphObservation(request);
    upgraded.sourceRightsDisposition = "AUTHORIZED";
    const upgradedFetcher = vi.fn<typeof fetch>().mockResolvedValueOnce(jsonResponse(context)).mockResolvedValueOnce(jsonResponse(upgraded));
    const upgradedClient = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: upgradedFetcher });
    await expect(upgradedClient.resolveStoryboardSceneGraphs("project-1", request)).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it("rejects a save whose exact parent differs from its authored ProjectRevision before sending the command", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValueOnce(jsonResponse(context));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    const request = storyboardRequest();
    const invalid = { ...request, expectedParentOrRevision: { ...request.expectedParentOrRevision,
      identity: { ...request.expectedParentOrRevision.identity, revisionId: "revision-other" } } };
    await expect(client.saveStoryboardPlan("project-1", invalid)).rejects.toMatchObject({ code: "INVALID_REQUEST" });
    expect(fetcher).toHaveBeenCalledTimes(1);
  });

  it("rejects persisted readback whose exact ordered SceneGraph bindings changed", async () => {
    const request = storyboardRequest();
    const response = await storyboardAcknowledgement(request);
    const boundRefs = response.boundRefs as Record<string, unknown>;
    response.boundRefs = { ...boundRefs, orderedSceneRefs: [] };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse(response));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.saveStoryboardPlan("project-1", request)).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it("rejects persisted readback without the required durable store receipt", async () => {
    const request = storyboardRequest();
    const response = await storyboardAcknowledgement(request);
    const receipt = response.ownerReceipt as Record<string, unknown>;
    delete receipt.storeReceiptRef;
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse(response));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.saveStoryboardPlan("project-1", request)).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it("rejects persisted STORY timing whose clock identity differs from the authored timebase", async () => {
    const request = storyboardRequest();
    const response = await storyboardAcknowledgement(request);
    const edition = response.persistedEdition as Record<string, unknown>;
    const scenes = edition.scenes as Array<Record<string, unknown>>;
    const scene = scenes[0]!;
    const interval = scene.interval as Record<string, unknown>;
    const start = interval.start as Record<string, unknown>;
    interval.start = { ...start, clockId: "different-clock" };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse(response));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.saveStoryboardPlan("project-1", request)).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it("preserves denial and stale-head errors as failures without converting them to success", async () => {
    const request = storyboardRequest();
    const deniedFetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse({ error: { code: "STORYBOARD_SOURCE_RIGHTS_DENIED", message: "Denied." } }, 403));
    const deniedClient = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: deniedFetcher });
    await expect(deniedClient.saveStoryboardPlan("project-1", request)).rejects.toMatchObject({
      code: "STORYBOARD_SOURCE_RIGHTS_DENIED", status: 403,
    });

    const staleFetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse({ error: { code: "PROJECT_REVISION_STALE", message: "Head moved." } }, 409));
    const staleClient = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: staleFetcher });
    await expect(staleClient.saveStoryboardPlan("project-1", request)).rejects.toMatchObject({
      code: "PROJECT_REVISION_STALE", status: 409,
    });
  });

  it("reports server unavailability and an aborted mutation as unknown with the original request identity", async () => {
    const request = storyboardRequest();
    const unavailableFetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse({ error: { code: "STORYBOARD_AUTHORITY_UNAVAILABLE", message: "Unavailable." } }, 503));
    const unavailableClient = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: unavailableFetcher });
    await expect(unavailableClient.saveStoryboardPlan("project-1", request)).rejects.toMatchObject({
      code: "OUTCOME_UNKNOWN", status: 503, details: { responseCode: "STORYBOARD_AUTHORITY_UNAVAILABLE", requestId: request.requestId },
    });

    const controller = new AbortController();
    let firstRequest = true;
    const cancelledFetcher = vi.fn<typeof fetch>(async (_input, init) => {
      if (firstRequest) { firstRequest = false; controller.abort(); return jsonResponse(context); }
      if (init?.signal?.aborted) throw new DOMException("aborted", "AbortError");
      return jsonResponse(await storyboardAcknowledgement(request));
    });
    const cancelledClient = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: cancelledFetcher });
    await expect(cancelledClient.saveStoryboardPlan("project-1", request, controller.signal)).rejects.toMatchObject({
      code: "OUTCOME_UNKNOWN", status: 0, details: { requestId: request.requestId },
    });
    expect(cancelledFetcher).toHaveBeenCalledTimes(2);
  });

  it("does not send a storyboard command when exact references are locally invalid", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValueOnce(jsonResponse(context));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    const request = storyboardRequest();
    const duplicateSceneRefs = { ...request, sceneRefs: [request.sceneRefs[0]!, request.sceneRefs[0]!] };
    await expect(client.saveStoryboardPlan("project-1", duplicateSceneRefs)).rejects.toMatchObject({ code: "INVALID_REQUEST" });
    expect(fetcher).toHaveBeenCalledTimes(1);
  });

  it.each([
    "https://media.example",
    "http://user:password@127.0.0.1:8093",
    "http://127.0.0.1:8093/api/v1",
    "file:///tmp/media",
  ])("refuses to send the token to non-loopback or ambiguous origin %s", (baseUrl) => {
    const fetcher = vi.fn<typeof fetch>();
    expect(() => new MediaDevProjectTimelineClient({ baseUrl, bearerToken: "secret-token", fetch: fetcher }))
      .toThrowError(MediaDevProjectTimelineError);
    expect(fetcher).not.toHaveBeenCalled();
  });

  it("reads only a DEV_ONLY host context and sends credentials to loopback with safe fetch settings", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse(context));
    const client = new MediaDevProjectTimelineClient({
      baseUrl: "http://127.0.0.1:8093",
      bearerToken: () => "signed-dev-token",
      fetch: fetcher,
    });
    await expect(client.getContext()).resolves.toEqual(context);
    const [url, init] = fetcher.mock.calls[0]!;
    expect(url).toBe("http://127.0.0.1:8093/dev/v1/context");
    expect(init).toMatchObject({ method: "GET", credentials: "omit", redirect: "error", cache: "no-store" });
    expect(new Headers(init?.headers).get("authorization")).toBe("Bearer signed-dev-token");
  });

  it("reads the strict DEV_ONLY artifact upload policy from the exact host route", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse(artifactUploadPolicy));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.getArtifactUploadPolicy()).resolves.toEqual(artifactUploadPolicy);
    expect(fetcher.mock.calls[0]?.[0]).toBe("http://127.0.0.1:8093/dev/v1/artifact-upload-policy");
    expect(fetcher.mock.calls[0]?.[1]).toMatchObject({ method: "GET", credentials: "omit", redirect: "error", cache: "no-store" });
  });

  it("reads an exact principal-owned artifact and preserves its opaque version separately from SHA-256", async () => {
    const digest = "a".repeat(64);
    const artifactVersionId = "owner-issued:source-version-7";
    const readableContext = { ...context, capabilities: { artifactUpload: false, artifactRead: true } };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(readableContext))
      .mockResolvedValueOnce(jsonResponse({
        tenantId: context.tenantId, principalId: context.principalId, artifactId: "artifact-main",
        fileName: "source.mov", contentType: "video/quicktime", artifactVersionId, sha256: digest,
      }));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });

    await expect(client.getOwnedArtifact("artifact-main")).resolves.toMatchObject({
      tenantId: context.tenantId, principalId: context.principalId, artifactId: "artifact-main",
      artifactVersionId,
      sha256: digest,
    });
    expect(fetcher.mock.calls.map(([url]) => url)).toEqual([
      "http://127.0.0.1:8093/dev/v1/context",
      "http://127.0.0.1:8093/api/v1/artifacts/artifact-main",
    ]);
  });

  it("preserves different owner-issued versions that have the same content digest", async () => {
    const digest = "b".repeat(64);
    const versionIds = ["owner-issued:source-version-8", "owner-issued:source-version-9"] as const;
    const readableContext = { ...context, capabilities: { artifactUpload: false, artifactRead: true } };
    const artifactResponse = (artifactVersionId: string) => jsonResponse({
      tenantId: context.tenantId, principalId: context.principalId, artifactId: "artifact-main",
      fileName: "source.mov", contentType: "video/quicktime", artifactVersionId, sha256: digest,
    });
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(readableContext))
      .mockResolvedValueOnce(artifactResponse(versionIds[0]))
      .mockResolvedValueOnce(jsonResponse(readableContext))
      .mockResolvedValueOnce(artifactResponse(versionIds[1]));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });

    const first = await client.getOwnedArtifact("artifact-main");
    const second = await client.getOwnedArtifact("artifact-main");

    expect(first.sha256).toBe(digest);
    expect(second.sha256).toBe(digest);
    expect(first.artifactVersionId).toBe(versionIds[0]);
    expect(second.artifactVersionId).toBe(versionIds[1]);
    expect(first.artifactVersionId).not.toBe(second.artifactVersionId);
  });

  it("reads project-scoped source metadata with opaque version identity separate from SHA-256", async () => {
    const digest = "d".repeat(64);
    const projectId = "project-main:1";
    const artifactVersionId = "owner-issued:source-version-11";
    const readableContext = { ...context, capabilities: { artifactUpload: false, artifactRead: true } };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(readableContext))
      .mockResolvedValueOnce(jsonResponse({
        projectId, artifactId: "artifact-main", artifactVersionId,
        fileName: "source.mov", contentType: "video/quicktime", sizeBytes: 4096,
        sha256: digest, observedAt: "2026-11-29T19:00:00Z", scope: "DEV_ONLY",
      }));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });

    await expect(client.getProjectSourceArtifact(projectId, "artifact-main")).resolves.toMatchObject({
      tenantId: context.tenantId, principalId: context.principalId, projectId,
      artifactId: "artifact-main", artifactVersionId, sha256: digest,
      sizeBytes: 4096, observedAt: "2026-11-29T19:00:00Z", scope: "DEV_ONLY",
    });
    expect(artifactVersionId).not.toBe(`sha256:${digest}`);
    expect(fetcher.mock.calls.map(([url, init]) => [url, init?.method])).toEqual([
      ["http://127.0.0.1:8093/dev/v1/context", "GET"],
      ["http://127.0.0.1:8093/dev/v1/projects/project-main%3A1/source-artifacts/artifact-main/metadata", "GET"],
    ]);
  });

  it("rejects project source metadata that substitutes a digest for the opaque version ID", async () => {
    const digest = "e".repeat(64);
    const readableContext = { ...context, capabilities: { artifactUpload: false, artifactRead: true } };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(readableContext))
      .mockResolvedValueOnce(jsonResponse({
        projectId: "project-1", artifactId: "artifact-main", artifactVersionId: `sha256:${digest}`,
        fileName: "source.mov", contentType: "video/quicktime", sizeBytes: 4096,
        sha256: digest, observedAt: "2026-11-29T19:00:00Z", scope: "DEV_ONLY",
      }));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });

    await expect(client.getProjectSourceArtifact("project-1", "artifact-main"))
      .rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it("does not inspect an artifact when the host denies DEV_ONLY artifact read capability", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse(context));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.getOwnedArtifact("artifact-main")).rejects.toMatchObject({
      code: "ARTIFACT_READ_PERMISSION_REQUIRED", status: 403,
    });
    expect(fetcher).toHaveBeenCalledTimes(1);
    expect(fetcher.mock.calls[0]?.[0]).toBe("http://127.0.0.1:8093/dev/v1/context");
  });

  it("lists metadata from the selected owner workspace with only the exact workspace and cursor query", async () => {
    const queryFingerprint = await listQueryFingerprint(context.selectedAuthorizedWorkspaceId, "cursor.1");
    const observed = {
      operationRef: "media.operation-slice.list-projects",
      outcome: "OBSERVED",
      tenantId: context.tenantId,
      principalId: context.principalId,
      workspaceId: context.selectedAuthorizedWorkspaceId,
      queryFingerprint,
      snapshotRef: "snapshot-1",
      observedAt: "2026-11-25T18:30:00Z",
      records: [{
        projectId: "project-1", workspaceId: context.selectedAuthorizedWorkspaceId,
        title: "Local edit", projectState: "ACTIVE", headRevisionId: "revision-1",
      }],
      nextPageToken: "cursor.2",
    };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse(observed));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });

    await expect(client.listProjects(context.selectedAuthorizedWorkspaceId, "cursor.1")).resolves.toEqual(observed);
    expect(fetcher.mock.calls.map(([url]) => url)).toEqual([
      "http://127.0.0.1:8093/dev/v1/context",
      "http://127.0.0.1:8093/dev/v1/projects?workspaceId=dev-workspace.abc123&pageToken=cursor.1",
    ]);
    expect(fetcher.mock.calls[1]?.[1]).toMatchObject({ method: "GET", credentials: "omit", redirect: "error", cache: "no-store" });
  });

  it("withholds an observed page whose continuation repeats the requested token", async () => {
    const workspaceId = context.selectedAuthorizedWorkspaceId;
    const pageToken = "cursor.1";
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse({
        operationRef: "media.operation-slice.list-projects", outcome: "OBSERVED",
        tenantId: context.tenantId, principalId: context.principalId, workspaceId,
        queryFingerprint: await listQueryFingerprint(workspaceId, pageToken),
        snapshotRef: "snapshot-1", observedAt: "2026-11-25T18:30:00Z",
        records: [], nextPageToken: pageToken,
      }));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.listProjects(workspaceId, pageToken)).rejects.toMatchObject({
      code: "INVALID_RESPONSE", message: expect.stringContaining("repeated the requested page token"),
    });
    expect(fetcher).toHaveBeenCalledTimes(2);
  });

  it("does not list a workspace outside the verified host context", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse(context));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.listProjects("foreign-workspace")).rejects.toMatchObject({ code: "INVALID_REQUEST" });
    expect(fetcher).toHaveBeenCalledTimes(1);
  });

  it("accepts only exact unknown project-list outcomes with no partial rows or continuation", async () => {
    const unknown = {
      operationRef: "media.operation-slice.list-projects",
      outcome: "UNKNOWN_OBSERVATION",
      reason: "PAGE_TOKEN_INVALID",
    };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse(unknown));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.listProjects(context.selectedAuthorizedWorkspaceId, "tampered-token")).resolves.toEqual(unknown);

    const malformed = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse({ ...unknown, records: [] }));
    const malformedClient = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: malformed });
    await expect(malformedClient.listProjects(context.selectedAuthorizedWorkspaceId, "tampered-token"))
      .rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it("rejects project-list rows whose trusted scope differs from the live context", async () => {
    const queryFingerprint = await listQueryFingerprint(context.selectedAuthorizedWorkspaceId);
    const observed = {
      operationRef: "media.operation-slice.list-projects", outcome: "OBSERVED",
      tenantId: "foreign-tenant", principalId: context.principalId,
      workspaceId: context.selectedAuthorizedWorkspaceId,
      queryFingerprint, snapshotRef: "snapshot-1",
      observedAt: "2026-11-25T18:30:00Z", records: [], nextPageToken: null,
    };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse(observed));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.listProjects(context.selectedAuthorizedWorkspaceId)).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it("rejects a project-list fingerprint that does not bind the exact continuation token", async () => {
    const observed = {
      operationRef: "media.operation-slice.list-projects", outcome: "OBSERVED",
      tenantId: context.tenantId, principalId: context.principalId,
      workspaceId: context.selectedAuthorizedWorkspaceId,
      queryFingerprint: `sha256:${"a".repeat(64)}`, snapshotRef: "snapshot-1",
      observedAt: "2026-11-25T18:30:00Z", records: [], nextPageToken: null,
    };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse(context))
      .mockResolvedValueOnce(jsonResponse(observed));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.listProjects(context.selectedAuthorizedWorkspaceId, "cursor.1"))
      .rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it.each([
    { ...artifactUploadPolicy, scope: "PRODUCTION" },
    { ...artifactUploadPolicy, maxChunkBytes: 0 },
    { ...artifactUploadPolicy, maxChunkBytes: 1.5 },
    { ...artifactUploadPolicy, maxChunkBytes: 32 * 1024 * 1024 + 1 },
    { ...artifactUploadPolicy, unexpected: true },
  ])("rejects malformed or out-of-scope upload policies %o", async (policy) => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse(policy));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.getArtifactUploadPolicy()).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it.each([
    [{ artifactUpload: true, artifactRead: true }, { artifactUpload: true, artifactRead: true }],
    [{ artifactUpload: false, artifactRead: true }, { artifactUpload: false, artifactRead: true }],
    [{ artifactUpload: false, artifactRead: false }, { artifactUpload: false, artifactRead: false }],
  ])("validates and returns host-projected artifact capabilities %o", async (capabilities, expected) => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({ ...context, capabilities }));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.getContext()).resolves.toMatchObject({ capabilities: expected });
  });

  it.each([
    undefined,
    {},
    { artifactUpload: true },
    { artifactUpload: "true", artifactRead: false },
  ])("rejects malformed capability projections %o", async (capabilities) => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({ ...context, capabilities }));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.getContext()).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it("creates an empty project using the host-selected DEV_ONLY workspace and stable request id", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({
      project,
      initialRevision,
      createdNow: true,
      scope: "DEV_ONLY",
    }, 201));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://localhost:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.createProject({
      selectedAuthorizedWorkspaceId: context.selectedAuthorizedWorkspaceId,
      title: "Local edit",
      requestId: "create-1",
    })).resolves.toMatchObject({ createdNow: true, initialRevision: { timelines: [] }, scope: "DEV_ONLY" });
    expect(fetcher.mock.calls[0]![1]?.body).toBe(JSON.stringify({
      selectedAuthorizedWorkspaceId: context.selectedAuthorizedWorkspaceId,
      title: "Local edit",
      requestId: "create-1",
    }));
  });

  it("rejects a project create response whose initial revision is not empty", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({
      project,
      initialRevision: {
        ...initialRevision,
        timelines: [{ semanticVersionId: "unexpected", graph: { timelineId: "unexpected", scenes: [], tracks: [], clips: [] } }],
      },
      createdNow: true,
      scope: "DEV_ONLY",
    }, 201));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.createProject({
      selectedAuthorizedWorkspaceId: context.selectedAuthorizedWorkspaceId,
      title: "Local edit",
      requestId: "create-1",
    })).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it("reopens the exact current and historical revisions and creates an empty timeline snapshot", async () => {
    const timelineRevision = {
      tenantId: project.tenantId,
      projectId: project.projectId,
      revisionId: "revision-2",
      parentRevisionId: "revision-1",
      timelines: [{
        semanticVersionId: "timeline-version-1",
        graph: { timelineId: "timeline-main", scenes: [], tracks: [], clips: [] },
      }],
    };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse({ project, currentRevision: initialRevision, scope: "DEV_ONLY" }))
      .mockResolvedValueOnce(jsonResponse({ revision: initialRevision, scope: "DEV_ONLY" }))
      .mockResolvedValueOnce(jsonResponse({ revision: timelineRevision, scope: "DEV_ONLY" }, 201));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });

    await expect(client.getProject("project-1")).resolves.toMatchObject({
      project: { headRevisionId: "revision-1" }, currentRevision: { revisionId: "revision-1" }, scope: "DEV_ONLY",
    });
    await expect(client.getRevision("project-1", "revision-1")).resolves.toMatchObject({
      revision: { timelines: [] }, scope: "DEV_ONLY",
    });
    await expect(client.createTimeline("project-1", {
      expectedHeadRevisionId: "revision-1",
      timelineId: "timeline-main",
      requestId: "timeline-create-1",
    })).resolves.toMatchObject({ revision: { revisionId: "revision-2" }, scope: "DEV_ONLY" });
    expect(fetcher.mock.calls.map(([url]) => url)).toEqual([
      "http://127.0.0.1:8093/dev/v1/projects/project-1",
      "http://127.0.0.1:8093/dev/v1/projects/project-1/revisions/revision-1",
      "http://127.0.0.1:8093/dev/v1/projects/project-1/timelines",
    ]);
  });

  it("reads an exact timeline-create receipt via the read-only route and rejects a different request", async () => {
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse({ scope: "DEV_ONLY", outcome: "APPLIED", requestId: "create-1", revisionId: "revision-2" }, 200))
      .mockResolvedValueOnce(jsonResponse({ scope: "DEV_ONLY", outcome: "OUTCOME_UNKNOWN", requestId: "create-1" }, 200))
      .mockResolvedValueOnce(jsonResponse({ scope: "DEV_ONLY", outcome: "IDEMPOTENCY_CONFLICT", requestId: "create-1" }, 200))
      .mockResolvedValueOnce(jsonResponse({ scope: "DEV_ONLY", outcome: "APPLIED", requestId: "different", revisionId: "revision-2" }, 200));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    const request = { requestId: "create-1", expectedHeadRevisionId: "revision-1", timelineId: "timeline-main" };

    await expect(client.readTimelineCreateReceipt("project-1", request))
      .resolves.toEqual({ outcome: "APPLIED", requestId: "create-1", revisionId: "revision-2" });
    await expect(client.readTimelineCreateReceipt("project-1", request))
      .resolves.toEqual({ outcome: "OUTCOME_UNKNOWN", requestId: "create-1" });
    await expect(client.readTimelineCreateReceipt("project-1", request))
      .resolves.toEqual({ outcome: "IDEMPOTENCY_CONFLICT", requestId: "create-1" });
    await expect(client.readTimelineCreateReceipt("project-1", request))
      .rejects.toMatchObject({ code: "INVALID_RESPONSE" });
    expect(fetcher.mock.calls[0]?.[0]).toBe("http://127.0.0.1:8093/dev/v1/projects/project-1/timelines/receipt");
    expect(fetcher.mock.calls[0]?.[1]?.method).toBe("POST");
    expect(fetcher.mock.calls[0]?.[1]?.body).toBe(JSON.stringify(request));
  });

  it("rejects timeline-create receipts without a distinct successor or exact response shape", async () => {
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse({ scope: "DEV_ONLY", outcome: "APPLIED", requestId: "create-1", revisionId: "revision-1" }, 200))
      .mockResolvedValueOnce(jsonResponse({ scope: "DEV_ONLY", outcome: "OUTCOME_UNKNOWN", requestId: "create-1", extra: true }, 200));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    const request = { requestId: "create-1", expectedHeadRevisionId: "revision-1", timelineId: "timeline-main" };

    await expect(client.readTimelineCreateReceipt("project-1", request))
      .rejects.toMatchObject({ code: "INVALID_RESPONSE" });
    await expect(client.readTimelineCreateReceipt("project-1", request))
      .rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it("reads an exact edit receipt via the read-only route and rejects a different request", async () => {
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse({ scope: "DEV_ONLY", outcome: "APPLIED", requestId: "edit-1", revisionId: "revision-2" }, 200))
      .mockResolvedValueOnce(jsonResponse({ scope: "DEV_ONLY", outcome: "APPLIED", requestId: "different", revisionId: "revision-2" }, 200));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    const request = { requestId: "edit-1", expectedHeadRevisionId: "revision-1", edits: [
      { type: "addScene" as const, sceneId: "scene-main", order: 0 },
    ] };
    await expect(client.readEditReceipt("project-1", "timeline-main", request))
      .resolves.toEqual({ outcome: "APPLIED", requestId: "edit-1", revisionId: "revision-2" });
    await expect(client.readEditReceipt("project-1", "timeline-main", request))
      .rejects.toMatchObject({ code: "INVALID_RESPONSE" });
    expect(fetcher.mock.calls[0]?.[0]).toBe("http://127.0.0.1:8093/dev/v1/projects/project-1/timelines/timeline-main/edits/receipt");
    expect(fetcher.mock.calls[0]?.[1]?.body).toBe(JSON.stringify(request));
  });

  it("commits typed scene and track edits from one exact project head", async () => {
    const editedRevision = {
      tenantId: project.tenantId,
      projectId: project.projectId,
      revisionId: "revision-3",
      parentRevisionId: "revision-2",
      timelines: [{
        semanticVersionId: "timeline-version-2",
        graph: {
          timelineId: "timeline-main",
          scenes: [{ sceneId: "scene-main", order: 0 }],
          tracks: [
            { trackId: "video-main", sceneId: "scene-main", kind: "VIDEO", order: 0 },
            { trackId: "credit-main", sceneId: "scene-main", kind: "OVERLAY", order: 1, semanticRole: "CREDIT" },
            { trackId: "overlay-main", sceneId: "scene-main", kind: "OVERLAY", order: 2 },
          ],
          clips: [],
        },
      }],
    };
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({
      revision: editedRevision,
      scope: "DEV_ONLY",
    }, 201));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    const request = {
      expectedHeadRevisionId: "revision-2",
      requestId: "timeline-edit-1",
      edits: [
        { type: "addScene" as const, sceneId: "scene-main", order: 0 },
        { type: "addTrack" as const, trackId: "video-main", sceneId: "scene-main", trackKind: "VIDEO" as const, order: 0 },
        { type: "addTrack" as const, trackId: "credit-main", sceneId: "scene-main", trackKind: "OVERLAY" as const, order: 1, semanticRole: "CREDIT" as const },
        { type: "addTrack" as const, trackId: "overlay-main", sceneId: "scene-main", trackKind: "OVERLAY" as const, order: 2 },
      ],
    };
    await expect(client.editTimeline("project-1", "timeline-main", request)).resolves.toMatchObject({
      scope: "DEV_ONLY",
      revision: { revisionId: "revision-3", parentRevisionId: "revision-2", timelines: [{ graph: { tracks: [
        { trackId: "video-main", kind: "VIDEO" },
        { trackId: "credit-main", kind: "OVERLAY", semanticRole: "CREDIT" },
        { trackId: "overlay-main", kind: "OVERLAY" },
      ] } }] },
    });
    expect(fetcher).toHaveBeenCalledTimes(1);
    expect(fetcher.mock.calls[0]![0]).toBe("http://127.0.0.1:8093/dev/v1/projects/project-1/timelines/timeline-main/edits");
    expect(fetcher.mock.calls[0]![1]?.body).toBe(JSON.stringify(request));
  });

  it("commits track and scene removals through the same exact-head edit route", async () => {
    const request = {
      expectedHeadRevisionId: "revision-with-graph",
      requestId: "timeline-edit-remove-1",
      edits: [
        { type: "removeTrack" as const, trackId: "video-main" },
        { type: "removeScene" as const, sceneId: "scene-main" },
      ],
    };
    const revision = {
      tenantId: project.tenantId,
      projectId: project.projectId,
      revisionId: "revision-empty",
      parentRevisionId: request.expectedHeadRevisionId,
      timelines: [{
        semanticVersionId: "timeline-version-empty",
        graph: { timelineId: "timeline-main", scenes: [], tracks: [], clips: [] },
      }],
    };
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({
      scope: "DEV_ONLY",
      revision,
    }, 201));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });

    await expect(client.editTimeline("project-1", "timeline-main", request)).resolves.toMatchObject({
      scope: "DEV_ONLY",
      revision: { revisionId: "revision-empty", parentRevisionId: "revision-with-graph" },
    });
    expect(fetcher).toHaveBeenCalledTimes(1);
    expect(fetcher.mock.calls[0]?.[0]).toBe(
      "http://127.0.0.1:8093/dev/v1/projects/project-1/timelines/timeline-main/edits",
    );
    expect(fetcher.mock.calls[0]?.[1]?.body).toBe(JSON.stringify(request));
  });

  it("commits and removes an exact-version clip with lossless rational wire values", async () => {
    const revision = {
      tenantId: project.tenantId,
      projectId: project.projectId,
      revisionId: "revision-clip",
      parentRevisionId: "revision-head",
      timelines: [{
        semanticVersionId: "timeline-version-clip",
        graph: {
          timelineId: "timeline-main",
          scenes: [{ sceneId: "scene-main", order: 0 }],
          tracks: [{ trackId: "video-main", sceneId: "scene-main", kind: "VIDEO", order: 0 }],
          clips: [clip],
        },
      }],
    };
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({ scope: "DEV_ONLY", revision }, 201));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    const request = { expectedHeadRevisionId: "revision-head", requestId: "timeline-edit-clip-1", edits: [{ type: "putClip" as const, clip }] };

    await expect(client.editTimeline("project-1", "timeline-main", request)).resolves.toMatchObject({
      revision: { timelines: [{ graph: { clips: [{ clipId: "clip-main", sourceIn: { ticks: "9007199254740993" } }] } }] },
    });
    expect(fetcher.mock.calls[0]?.[1]?.body).toBe(JSON.stringify(request));
  });

  it("confirms a removeClip edit leaves the stable clip identity absent", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({ scope: "DEV_ONLY", revision: {
      tenantId: project.tenantId, projectId: project.projectId, revisionId: "revision-removed",
      parentRevisionId: "revision-with-clip", timelines: [{ semanticVersionId: "timeline-version-removed", graph: {
        timelineId: "timeline-main", scenes: [{ sceneId: "scene-main", order: 0 }],
        tracks: [{ trackId: "video-main", sceneId: "scene-main", kind: "VIDEO", order: 0 }], clips: [],
      } }],
    } }, 201));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.editTimeline("project-1", "timeline-main", {
      expectedHeadRevisionId: "revision-with-clip", requestId: "timeline-edit-clip-remove-1",
      edits: [{ type: "removeClip", clipId: "clip-main" }],
    })).resolves.toMatchObject({ revision: { revisionId: "revision-removed" } });
  });

  it("keeps valid colon-bearing opaque IDs canonical for the loopback proxy", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({
      scope: "DEV_ONLY",
      revision: {
        tenantId: project.tenantId,
        projectId: "project:local",
        revisionId: "revision-next",
        parentRevisionId: "revision-head",
        timelines: [{
          semanticVersionId: "timeline-version-next",
          graph: { timelineId: "timeline:main", scenes: [], tracks: [], clips: [] },
        }],
      },
    }, 201));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await client.editTimeline("project:local", "timeline:main", {
      expectedHeadRevisionId: "revision-head",
      requestId: "timeline-edit-colon-1",
      edits: [{ type: "addScene", sceneId: "scene-main", order: 0 }],
    });
    expect(fetcher.mock.calls[0]?.[0]).toBe(
      "http://127.0.0.1:8093/dev/v1/projects/project:local/timelines/timeline:main/edits",
    );
  });

  it.each([
    { edits: [] },
    { edits: [{ type: "addScene", sceneId: "scene-1", order: -1 }] },
    { edits: [{ type: "addTrack", trackId: "track-1", sceneId: "scene-1", trackKind: "UNKNOWN", order: 0 }] },
    { edits: [{ type: "addTrack", trackId: "track-1", sceneId: "scene-1", trackKind: "VIDEO", order: 0, semanticRole: "CREDIT" }] },
    { edits: [{ type: "addTrack", trackId: "track-1", sceneId: "scene-1", trackKind: "AUDIO", order: 0, semanticRole: "CREDIT" }] },
    { edits: [{ type: "addTrack", trackId: "track-1", sceneId: "scene-1", trackKind: "CAPTION", order: 0, semanticRole: "CREDIT" }] },
    { edits: [{ type: "addTrack", trackId: "track-1", sceneId: "scene-1", trackKind: "OVERLAY", order: 0, semanticRole: "TITLE" }] },
    { edits: [{ type: "addScene", sceneId: "scene-1", order: 0, arbitrary: true }] },
    { edits: [{ type: "removeTrack", trackId: "track-1", arbitrary: true }] },
    { edits: [{ type: "putClip", clip: { ...clip, extra: true } }] },
    { edits: [{ type: "putClip", clip: { ...clip, source: { ...clip.source, artifactVersionId: `sha256:${"a".repeat(64)}` } } }] },
    { edits: [{ type: "putClip", clip: { ...clip, source: { ...clip.source, artifactVersionId: "a".repeat(64) } } }] },
    { edits: [{ type: "putClip", clip: { ...clip, sourceIn: { ...clip.sourceIn, clock: "STORY" } } }] },
    { edits: [{ type: "removeClip", clipId: "clip-1", arbitrary: true }] },
  ])("rejects malformed timeline edits before dispatch (%j)", async (override) => {
    const fetcher = vi.fn<typeof fetch>();
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.editTimeline("project-1", "timeline-main", {
      expectedHeadRevisionId: "revision-2",
      requestId: "timeline-edit-malformed-1",
      ...override,
    } as never)).rejects.toMatchObject({ code: "INVALID_REQUEST" });
    expect(fetcher).not.toHaveBeenCalled();
  });

  it("rejects a clip response that changes its immutable source version", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({ scope: "DEV_ONLY", revision: {
      tenantId: project.tenantId, projectId: project.projectId, revisionId: "revision-clip",
      parentRevisionId: "revision-head", timelines: [{ semanticVersionId: "timeline-version-clip", graph: {
        timelineId: "timeline-main", scenes: [{ sceneId: "scene-main", order: 0 }],
        tracks: [{ trackId: "video-main", sceneId: "scene-main", kind: "VIDEO", order: 0 }],
        clips: [{ ...clip, source: { ...clip.source, artifactVersionId: "av1_source_asset_2" } }],
      } }],
    } }, 201));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.editTimeline("project-1", "timeline-main", {
      expectedHeadRevisionId: "revision-head", requestId: "timeline-edit-clip-2", edits: [{ type: "putClip", clip }],
    })).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it.each([
    { trackId: "track-1", sceneId: "scene-1", kind: "VIDEO", order: 0, semanticRole: "CREDIT" },
    { trackId: "track-1", sceneId: "scene-1", kind: "OVERLAY", order: 0, semanticRole: "TITLE" },
  ])("rejects a project revision with an invalid track semantic role (%j)", async (track) => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({ scope: "DEV_ONLY", revision: {
      ...initialRevision,
      revisionId: "revision-invalid-track-role",
      timelines: [{ semanticVersionId: "timeline-version-1", graph: {
        timelineId: "timeline-main", scenes: [{ sceneId: "scene-1", order: 0 }], tracks: [track], clips: [],
      } }],
    } }));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.getRevision("project-1", "revision-invalid-track-role"))
      .rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it("does not retry a timeline edit after a revision conflict", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({
      error: { code: "REVISION_CONFLICT", message: "Project head changed", details: { currentHeadRevisionId: "revision-3" } },
    }, 409));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.editTimeline("project-1", "timeline-main", {
      expectedHeadRevisionId: "revision-2",
      requestId: "timeline-edit-conflict-1",
      edits: [{ type: "addScene", sceneId: "scene-main", order: 0 }],
    })).rejects.toMatchObject({ code: "REVISION_CONFLICT", status: 409 });
    expect(fetcher).toHaveBeenCalledTimes(1);
  });

  it.each([
    ["wrong project", { projectId: "another-project" }],
    ["wrong parent head", { parentRevisionId: "revision-older" }],
    ["non-empty graph", { timelines: [{
      semanticVersionId: "timeline-version-1",
      graph: { timelineId: "timeline-main", scenes: [{ id: "scene-1" }], tracks: [], clips: [] },
    }] }],
    ["duplicate requested timeline", { timelines: [
      { semanticVersionId: "timeline-version-1", graph: { timelineId: "timeline-main", scenes: [], tracks: [], clips: [] } },
      { semanticVersionId: "timeline-version-2", graph: { timelineId: "timeline-main", scenes: [], tracks: [], clips: [] } },
    ] }],
  ])("rejects a timeline response with %s", async (_label, override) => {
    const validTimelineRevision = {
      tenantId: project.tenantId,
      projectId: project.projectId,
      revisionId: "revision-2",
      parentRevisionId: "revision-1",
      timelines: [{
        semanticVersionId: "timeline-version-1",
        graph: { timelineId: "timeline-main", scenes: [], tracks: [], clips: [] },
      }],
    };
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({
      scope: "DEV_ONLY",
      revision: { ...validTimelineRevision, ...override },
    }, 201));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.createTimeline("project-1", {
      expectedHeadRevisionId: "revision-1",
      timelineId: "timeline-main",
      requestId: "timeline-create-response-1",
    })).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
  });

  it("preserves server revision conflicts and never retries a mutation", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({
      error: {
        code: "REVISION_CONFLICT",
        message: "Project head changed; re-read before retrying",
        details: { currentHeadRevisionId: "revision-2" },
      },
    }, 409));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.createTimeline("project-1", {
      expectedHeadRevisionId: "revision-1",
      timelineId: "timeline-main",
      requestId: "timeline-create-conflict-1",
    })).rejects.toMatchObject({
      name: "MediaDevProjectTimelineError",
      code: "REVISION_CONFLICT",
      status: 409,
      details: { currentHeadRevisionId: "revision-2" },
    });
    expect(fetcher).toHaveBeenCalledTimes(1);
  });

  it("restores the exact pre-read revision graph while accepting new semantic version identities", async () => {
    const targetRevision = {
      tenantId: project.tenantId,
      projectId: project.projectId,
      revisionId: "revision-target",
      parentRevisionId: "revision-previous",
      timelines: [{
        semanticVersionId: "timeline-version-target",
        graph: {
          timelineId: "timeline-main",
          scenes: [{ sceneId: "scene-main", order: 0 }],
          tracks: [{ trackId: "video-main", sceneId: "scene-main", kind: "VIDEO", order: 0 }],
          clips: [],
        },
      }],
    };
    const restoredRevision = {
      ...targetRevision,
      revisionId: "revision-restored",
      parentRevisionId: "revision-head",
      timelines: targetRevision.timelines.map((snapshot) => ({
        ...snapshot,
        semanticVersionId: "timeline-version-restored",
        graph: {
          clips: [],
          tracks: [{ order: 0, kind: "VIDEO", sceneId: "scene-main", trackId: "video-main" }],
          scenes: [{ order: 0, sceneId: "scene-main" }],
          timelineId: "timeline-main",
        },
      })),
    };
    const request = { expectedHeadRevisionId: "revision-head", targetRevisionId: "revision-target", requestId: "timeline-restore-1" };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse({ revision: targetRevision, scope: "DEV_ONLY" }))
      .mockResolvedValueOnce(jsonResponse({ revision: restoredRevision, scope: "DEV_ONLY" }, 201));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });

    await expect(client.restoreRevision("project-1", request)).resolves.toMatchObject({
      scope: "DEV_ONLY",
      revision: { revisionId: "revision-restored", parentRevisionId: "revision-head", timelines: [{ semanticVersionId: "timeline-version-restored" }] },
    });
    expect(fetcher.mock.calls.map(([url, init]) => [url, init?.method])).toEqual([
      ["http://127.0.0.1:8093/dev/v1/projects/project-1/revisions/revision-target", "GET"],
      ["http://127.0.0.1:8093/dev/v1/projects/project-1/restore", "POST"],
    ]);
    expect(fetcher.mock.calls[1]?.[1]?.body).toBe(JSON.stringify(request));
  });

  it.each([
    ["missing target revision", { expectedHeadRevisionId: "revision-head" }],
    ["unexpected field", { expectedHeadRevisionId: "revision-head", targetRevisionId: "revision-target", extra: true }],
    ["invalid target identity", { expectedHeadRevisionId: "revision-head", targetRevisionId: "bad/id" }],
  ])("rejects a malformed exact restore request before network access (%s)", async (_label, request) => {
    const fetcher = vi.fn<typeof fetch>();
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.restoreRevision("project-1", request as never))
      .rejects.toMatchObject({ code: "INVALID_REQUEST" });
    expect(fetcher).not.toHaveBeenCalled();
  });

  it("rejects a restore response whose graph differs from the exact pre-read target", async () => {
    const targetRevision = {
      tenantId: project.tenantId,
      projectId: project.projectId,
      revisionId: "revision-target",
      parentRevisionId: "revision-previous",
      timelines: [{
        semanticVersionId: "timeline-version-target",
        graph: { timelineId: "timeline-main", scenes: [], tracks: [], clips: [] },
      }],
    };
    const mismatchedRevision = {
      ...targetRevision,
      revisionId: "revision-restored",
      parentRevisionId: "revision-head",
      timelines: [{
        ...targetRevision.timelines[0],
        semanticVersionId: "timeline-version-restored",
        graph: { ...targetRevision.timelines[0].graph, scenes: [{ sceneId: "unexpected", order: 0 }] },
      }],
    };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse({ revision: targetRevision, scope: "DEV_ONLY" }))
      .mockResolvedValueOnce(jsonResponse({ revision: mismatchedRevision, scope: "DEV_ONLY" }, 201));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });

    await expect(client.restoreRevision("project-1", {
      expectedHeadRevisionId: "revision-head",
      targetRevisionId: "revision-target",
      requestId: "timeline-restore-mismatch-1",
    })).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
    expect(fetcher).toHaveBeenCalledTimes(2);
  });

  it("rejects a restore response that reuses the exact target revision identity", async () => {
    const targetRevision = {
      tenantId: project.tenantId,
      projectId: project.projectId,
      revisionId: "revision-target",
      parentRevisionId: "revision-previous",
      timelines: [{
        semanticVersionId: "timeline-version-target",
        graph: { timelineId: "timeline-main", scenes: [], tracks: [], clips: [] },
      }],
    };
    const reusedTargetRevision = {
      ...targetRevision,
      parentRevisionId: "revision-head",
    };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse({ revision: targetRevision, scope: "DEV_ONLY" }))
      .mockResolvedValueOnce(jsonResponse({ revision: reusedTargetRevision, scope: "DEV_ONLY" }, 201));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });

    await expect(client.restoreRevision("project-1", {
      expectedHeadRevisionId: "revision-head",
      targetRevisionId: "revision-target",
      requestId: "timeline-restore-reused-target-1",
    })).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
    expect(fetcher).toHaveBeenCalledTimes(2);
  });

  it("rejects a restore response that changes the exact target tenant", async () => {
    const targetRevision = {
      tenantId: project.tenantId,
      projectId: project.projectId,
      revisionId: "revision-target",
      parentRevisionId: "revision-previous",
      timelines: [],
    };
    const restoredRevision = {
      ...targetRevision,
      tenantId: "another-tenant",
      revisionId: "revision-restored",
      parentRevisionId: "revision-head",
    };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse({ revision: targetRevision, scope: "DEV_ONLY" }))
      .mockResolvedValueOnce(jsonResponse({ revision: restoredRevision, scope: "DEV_ONLY" }, 201));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });

    await expect(client.restoreRevision("project-1", {
      expectedHeadRevisionId: "revision-head",
      targetRevisionId: "revision-target",
      requestId: "timeline-restore-tenant-1",
    })).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
    expect(fetcher).toHaveBeenCalledTimes(2);
  });

  it("preserves a definite restore revision conflict without retrying", async () => {
    const targetRevision = {
      tenantId: project.tenantId,
      projectId: project.projectId,
      revisionId: "revision-target",
      parentRevisionId: null,
      timelines: [],
    };
    const fetcher = vi.fn<typeof fetch>()
      .mockResolvedValueOnce(jsonResponse({ revision: targetRevision, scope: "DEV_ONLY" }))
      .mockResolvedValueOnce(jsonResponse({
        error: { code: "REVISION_CONFLICT", message: "Project head changed", details: { currentHeadRevisionId: "revision-new-head" } },
      }, 409));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });

    await expect(client.restoreRevision("project-1", {
      expectedHeadRevisionId: "revision-head",
      targetRevisionId: "revision-target",
      requestId: "timeline-restore-conflict-1",
    })).rejects.toMatchObject({
      name: "MediaDevProjectTimelineError",
      code: "REVISION_CONFLICT",
      status: 409,
      details: { currentHeadRevisionId: "revision-new-head" },
    });
    expect(fetcher).toHaveBeenCalledTimes(2);
    expect(fetcher.mock.calls[0]?.[1]?.method).toBe("GET");
    expect(fetcher.mock.calls[1]?.[1]?.method).toBe("POST");
  });

  it("classifies a mutation 5xx response as unknown even when its error body is valid JSON", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(jsonResponse({
      error: { code: "HOST_FAILURE", message: "Failure after request handling." },
    }, 503));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.editTimeline("project-1", "timeline-main", {
      expectedHeadRevisionId: "revision-2",
      requestId: "timeline-edit-unknown-1",
      edits: [{ type: "addScene", sceneId: "scene-main", order: 0 }],
    })).rejects.toMatchObject({
      code: "OUTCOME_UNKNOWN",
      status: 503,
      details: { responseCode: "HOST_FAILURE", requestId: "timeline-edit-unknown-1" },
    });
    expect(fetcher).toHaveBeenCalledTimes(1);
  });

  it("classifies an unreadable successful mutation response as unknown", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValue(new Response("{", {
      status: 201,
      headers: { "Content-Type": "application/json" },
    }));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.editTimeline("project-1", "timeline-main", {
      expectedHeadRevisionId: "revision-2",
      requestId: "timeline-edit-unreadable-1",
      edits: [{ type: "addScene", sceneId: "scene-main", order: 0 }],
    })).rejects.toMatchObject({ code: "OUTCOME_UNKNOWN", status: 201 });
    expect(fetcher).toHaveBeenCalledTimes(1);
  });

  it("maps ambiguous mutation transport failure to OUTCOME_UNKNOWN with the original request id", async () => {
    const fetcher = vi.fn<typeof fetch>().mockRejectedValue(new Error("socket closed"));
    const client = new MediaDevProjectTimelineClient({ baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher });
    await expect(client.createProject({
      selectedAuthorizedWorkspaceId: context.selectedAuthorizedWorkspaceId,
      title: "Local edit",
      requestId: "create-1",
    })).rejects.toMatchObject({ code: "OUTCOME_UNKNOWN", details: { requestId: "create-1" } });
    expect(fetcher).toHaveBeenCalledTimes(1);
  });
});

describe("FILE narration on immutable timeline revisions", () => {
  const target = { projectId: project.projectId, revisionId: "revision-file", timelineVersion: "timeline-file",
    clipId: clip.clipId, performanceApprovalRef: "approval+file" };
  const file = { narrationId: "narration-1", approvedScript: { artifactId: "script-1", versionId: "script-v1" },
    locale: "en-US", purposeRef: "purpose-1", contentSha256: "a".repeat(64), timeMapRef: "time-map-1",
    voiceRightsRef: "consent-1", performanceApprovalRef: target.performanceApprovalRef };
  const recording = { ...clip, trackId: "audio-main", fileNarrationSource: file };
  const revision = { scope: "DEV_ONLY", revision: {
    ...initialRevision, revisionId: target.revisionId, parentRevisionId: "revision-1",
    timelines: [{ semanticVersionId: target.timelineVersion, graph: {
      timelineId: "timeline-main", scenes: [{ sceneId: clip.sceneId, order: 0 }],
      tracks: [{ trackId: recording.trackId, sceneId: clip.sceneId, kind: "AUDIO", order: 0 }], clips: [recording],
    } }],
  } };
  const approved = { ...target, workspaceId: project.workspaceId, narrationId: file.narrationId,
    scriptArtifactId: file.approvedScript.artifactId, scriptVersionId: file.approvedScript.versionId,
    scriptSha256: "b".repeat(64), audioArtifactId: recording.source.artifactId,
    audioVersionId: recording.source.artifactVersionId, audioSha256: file.contentSha256,
    purposeRef: file.purposeRef, voiceRightsRef: file.voiceRightsRef, timeMapRef: file.timeMapRef, locale: file.locale,
    approvedByPrincipalId: context.principalId, approvedAt: "2026-12-15T10:00:00Z", expiresAt: "2026-12-18T10:00:00Z",
    approvalRecordStatus: "RECORDED", currentUseAdmitted: true, revocation: null,
    scope: "DEV_ONLY", establishesLegalApproval: false };
  const client = (fetcher: typeof fetch) => new MediaDevProjectTimelineClient({
    baseUrl: "http://127.0.0.1:8093", bearerToken: "token", fetch: fetcher,
  });
  const base = "http://127.0.0.1:8093/dev/v1/recorder/file-narration-approvals";

  it("carries selectors through a clip edit and refuses a changed voice-rights reference", async () => {
    const fetcher = vi.fn<typeof fetch>().mockImplementation(async () => jsonResponse(revision, 201));
    const edit = { expectedHeadRevisionId: "revision-1", requestId: "edit-file",
      edits: [{ type: "putClip" as const, clip: recording }] };
    await expect(client(fetcher).editTimeline(project.projectId, "timeline-main", edit)).resolves.toEqual(revision);
    const wrong = { ...recording, fileNarrationSource: { ...file, voiceRightsRef: "other" } };
    await expect(client(fetcher).editTimeline(project.projectId, "timeline-main",
      { ...edit, edits: [{ type: "putClip", clip: wrong }] })).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
    const forged = { ...file, approved: true };
    await expect(client(fetcher).editTimeline(project.projectId, "timeline-main",
      { ...edit, edits: [{ type: "putClip", clip: { ...recording, fileNarrationSource: forged } }] }))
      .rejects.toMatchObject({ code: "INVALID_REQUEST" });
    expect(fetcher).toHaveBeenCalledTimes(2);
  });

  it("resolves an ambiguous issue by exact readback without repeating the write", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValueOnce(jsonResponse(revision))
      .mockRejectedValueOnce(new Error("lost ACK")).mockResolvedValueOnce(jsonResponse(approved));
    await expect(client(fetcher).approveFileNarration(target, approved.expiresAt)).resolves.toEqual(approved);
    expect(fetcher.mock.calls.map(([url, init]) => [url, init?.method])).toEqual([
      ["http://127.0.0.1:8093/dev/v1/projects/project-1/revisions/revision-file", "GET"],
      [base, "POST"], [base + "/approval%2Bfile", "GET"],
    ]);
    expect(JSON.parse(String(fetcher.mock.calls[1]![1]?.body))).toEqual({
      projectId: target.projectId, revisionId: target.revisionId, timelineVersion: target.timelineVersion,
      clipId: target.clipId, expiresAt: approved.expiresAt,
    });
  });

  it("refuses an incorrect approval selector before mutation and rejects a false current-use report", async () => {
    const fetcher = vi.fn<typeof fetch>().mockResolvedValueOnce(jsonResponse(revision))
      .mockResolvedValueOnce(jsonResponse({ ...approved, approvalRecordStatus: "EXPIRED" }));
    await expect(client(fetcher).approveFileNarration(
      { ...target, performanceApprovalRef: "wrong" }, approved.expiresAt)).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
    await expect(client(fetcher).getFileNarrationApproval(target)).rejects.toMatchObject({ code: "INVALID_RESPONSE" });
    expect(fetcher.mock.calls.every(([, init]) => init?.method === "GET")).toBe(true);
  });

  it("checks the exact revision before revocation and recovers the reason after a lost response", async () => {
    const revoked = { ...approved, approvalRecordStatus: "REVOKED", currentUseAdmitted: false,
      revocation: { revokedByPrincipalId: context.principalId, reason: "withdrawn", revokedAt: "2026-12-15T11:00:00Z" } };
    const fetcher = vi.fn<typeof fetch>().mockResolvedValueOnce(jsonResponse(approved))
      .mockRejectedValueOnce(new Error("lost ACK")).mockResolvedValueOnce(jsonResponse(revoked))
      .mockResolvedValueOnce(jsonResponse(revoked));
    await expect(client(fetcher).revokeFileNarrationApproval(target, "withdrawn")).resolves.toEqual(revoked);
    await expect(client(fetcher).revokeFileNarrationApproval(target, "withdrawn")).resolves.toEqual(revoked);
    expect(fetcher.mock.calls.filter(([, init]) => init?.method === "POST")).toHaveLength(1);
    expect(fetcher.mock.calls[1]?.[0]).toEqual(base + "/approval%2Bfile/revoke");
  });
});
