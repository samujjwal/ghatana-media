import { createHash } from "node:crypto";
import { describe, expect, it } from "vitest";
import { MediaDevOnlyProjectRenderClient, MediaDevOnlyRenderResponseError } from "./dev-project-render.js";

const bytes = new Uint8Array([0x47, 0x49, 0x46, 0x38]);
const digest = createHash("sha256").update(bytes).digest("hex");
const sourceDigest = "a".repeat(64);
const digestVersionAliases = [
  ["sha256-prefixed digest", `sha256:${"b".repeat(64)}`],
  ["bare digest", "c".repeat(64)],
] as const;
const outputVersionId = "av1_render_version_1";
const sourceVersionId = "av1_source_version_7";
const renderResponse = {
  renderId: "render-1",
  artifact: {
    artifactId: "render-1", artifactVersionId: outputVersionId, contentType: "image/gif",
    sizeBytes: bytes.length, sha256: digest, artifactPath: "/api/v1/artifacts/render-1",
  },
  lineage: {
    scope: "DEV_ONLY", projectId: "project-1", revisionId: "revision-7", timelineId: "timeline-main",
    timelineSemanticVersionId: "timeline-semantic-4", requestId: "request-1", engine: "AnimationRenderer/3",
    format: "gif", width: 32, height: 24, framesPerSecond: 10, frameCount: 20,
    sources: [{ clipId: "clip-1", trackId: "track-1", artifactId: "source-1",
      artifactVersionId: sourceVersionId, sha256: sourceDigest, startFrame: 0, endFrameExclusive: 20 }],
  },
  replayed: false,
  scope: "DEV_ONLY",
};

function config(fetchImpl: typeof fetch, baseUrl = "http://127.0.0.1:8080") {
  return {
    baseUrl,
    tenantId: "tenant-1",
    defaultHeaders: { "X-Principal-Id": "principal-1" },
    getAccessToken: () => "dev-token",
    fetchImpl,
  };
}

describe("MediaDevOnlyProjectRenderClient", () => {
  it("submits an exact persisted ScenePlan binding and validates its returned shot-to-clip lineage", async () => {
    const storyboardRenderBinding = {
      scenePlanId: "plan-main", semanticVersion: "v1+owner", gapPolicy: "BLACK" as const,
      shotBindings: [{ sceneId: "scene-1", shotId: "shot-1", clipId: "clip-1", layerOrder: 0 }],
    };
    const response = { ...renderResponse, lineage: {
      ...renderResponse.lineage, storyboardPlanId: "plan-main", storyboardPlanSemanticVersion: "v1+owner",
      storyboardGapPolicy: "BLACK",
      storyboardShots: [{ ...storyboardRenderBinding.shotBindings[0], authoredSceneOrder: 0, authoredShotOrder: 0 }],
    } };
    let posted: unknown;
    const client = new MediaDevOnlyProjectRenderClient(config(async (_input, init) => {
      posted = JSON.parse(String(init?.body));
      return new Response(JSON.stringify(response), { status: 201, headers: { "Content-Type": "application/json" } });
    }));
    const rendered = await client.renderProject("project-1", {
      requestId: "request-1", revisionId: "revision-7", timelineId: "timeline-main",
      width: 32, height: 24, framesPerSecond: 10, format: "gif", storyboardRenderBinding,
    });
    expect(posted).toMatchObject({ storyboardRenderBinding });
    expect(rendered.lineage).toMatchObject({ storyboardPlanId: "plan-main", storyboardPlanSemanticVersion: "v1+owner",
      storyboardGapPolicy: "BLACK", storyboardShots: storyboardRenderBinding.shotBindings });

    const substituted = { ...response, lineage: { ...response.lineage, storyboardPlanId: "plan-other" } };
    const mismatchingClient = new MediaDevOnlyProjectRenderClient(config(async () => new Response(
      JSON.stringify(substituted), { status: 201, headers: { "Content-Type": "application/json" } })));
    await expect(mismatchingClient.renderProject("project-1", {
      requestId: "request-1", revisionId: "revision-7", timelineId: "timeline-main",
      width: 32, height: 24, framesPerSecond: 10, format: "gif", storyboardRenderBinding,
    })).rejects.toBeInstanceOf(MediaDevOnlyRenderResponseError);
  });

  it("rejects duplicate storyboard clip bindings before dispatch", async () => {
    let calls = 0;
    const client = new MediaDevOnlyProjectRenderClient(config(async () => {
      calls++;
      return new Response(JSON.stringify(renderResponse), { status: 201, headers: { "Content-Type": "application/json" } });
    }));
    expect(() => client.renderProject("project-1", {
      requestId: "request-1", revisionId: "revision-7", timelineId: "timeline-main",
      width: 32, height: 24, framesPerSecond: 10, format: "gif",
      storyboardRenderBinding: { scenePlanId: "plan-main", semanticVersion: "v1", gapPolicy: "BLACK",
        shotBindings: [
          { sceneId: "scene-1", shotId: "shot-1", clipId: "clip-1", layerOrder: 0 },
          { sceneId: "scene-2", shotId: "shot-2", clipId: "clip-1", layerOrder: 1 },
        ] },
    })).toThrow(/shot bindings must be unique/u);
    expect(calls).toBe(0);
  });

  it("keeps opaque project and source versions and reads bytes with version identity plus digest ETag", async () => {
    const calls: Array<{ url: string; init: RequestInit }> = [];
    const client = new MediaDevOnlyProjectRenderClient(config(async (input, init) => {
      calls.push({ url: String(input), init: init ?? {} });
      if (String(input).endsWith("/renders")) {
        return new Response(JSON.stringify(renderResponse), { status: 201, headers: { "Content-Type": "application/json" } });
      }
      return new Response(bytes, { status: 200, headers: { "Content-Type": "image/gif", "Content-Length": String(bytes.length) } });
    }));

    const render = await client.renderProject("project-1", {
      requestId: "request-1", revisionId: "revision-7", timelineId: "timeline-main",
      width: 32, height: 24, framesPerSecond: 10, format: "gif",
    });
    expect(render).toMatchObject({ scope: "DEV_ONLY", artifact: { artifactPath: "/api/v1/artifacts/render-1" } });
    expect(render.lineage).toMatchObject({ projectId: "project-1", revisionId: "revision-7", sourceCount: 1 });
    expect(render.lineage.sources).toEqual([{
      clipId: "clip-1", trackId: "track-1", artifactId: "source-1",
      artifactVersionId: sourceVersionId, sha256: sourceDigest, startFrame: 0, endFrameExclusive: 20,
    }]);

    const retrieved = await client.readRenderContent(render);
    expect(retrieved).toEqual(bytes);
    expect(calls[0]?.url).toBe("http://127.0.0.1:8080/dev/v1/projects/project-1/renders");
    expect(calls[1]?.url).toBe(`http://127.0.0.1:8080/dev/v1/artifacts/render-1/content?versionId=${outputVersionId}`);
    const readHeaders = new Headers(calls[1]?.init.headers);
    expect(readHeaders.get("If-Match")).toBe(`sha256:${digest}`);
    expect(readHeaders.get("Authorization")).toBe("Bearer dev-token");
    expect(readHeaders.get("X-Principal-Id")).toBe("principal-1");
  });

  it("accepts distinct opaque source and output version IDs for equal digests", async () => {
    const responseFor = (artifactVersionId: string, sourceArtifactVersionId: string) => ({
      ...renderResponse,
      artifact: { ...renderResponse.artifact, artifactVersionId },
      lineage: {
        ...renderResponse.lineage,
        sources: renderResponse.lineage.sources.map((source) => ({
          ...source, artifactVersionId: sourceArtifactVersionId,
        })),
      },
    });
    let body: unknown = responseFor("av1_render_version_alpha", "av1_source_version_alpha");
    const client = new MediaDevOnlyProjectRenderClient(config(async () =>
      new Response(JSON.stringify(body), { status: 200, headers: { "Content-Type": "application/json" } })));
    const first = await client.getRender("project-1", "render-1");

    body = responseFor("av1_render_version_beta", "av1_source_version_beta");
    const second = await client.getRender("project-1", "render-1");

    expect(first.artifact.sha256).toBe(second.artifact.sha256);
    expect(first.artifact.artifactVersionId).not.toBe(second.artifact.artifactVersionId);
    expect(first.lineage.sources[0]?.sha256).toBe(second.lineage.sources[0]?.sha256);
    expect(first.lineage.sources[0]?.artifactVersionId).not.toBe(second.lineage.sources[0]?.artifactVersionId);
  });

  it("retains verified MP4 encoding metadata for exact Studio preview", async () => {
    const encoding = {
      manifestSha256: "b".repeat(64),
      videoCodec: "h264",
      audioCodec: "aac",
      videoFrameCount: 20,
      videoPtsExact: true,
      expectedDurationSeconds: 2,
      streamCount: 2,
      ffmpegVersion: "ffmpeg 8.1.2",
      ffprobeVersion: "ffprobe 8.1.2",
    };
    const body = {
      ...renderResponse,
      artifact: { ...renderResponse.artifact, contentType: "video/mp4" },
      lineage: { ...renderResponse.lineage, format: "mp4", encoding },
    };
    const client = new MediaDevOnlyProjectRenderClient(config(async () =>
      new Response(JSON.stringify(body), { status: 201, headers: { "Content-Type": "application/json" } })));
    const rendered = await client.renderProject("project-1", {
      requestId: "request-1", revisionId: "revision-7", timelineId: "timeline-main",
      width: 32, height: 24, framesPerSecond: 10, format: "mp4",
    });
    expect(rendered.lineage.encoding).toEqual(encoding);

    const missingEncoding = { ...body, lineage: { ...body.lineage, encoding: undefined } };
    await expect(new MediaDevOnlyProjectRenderClient(config(async () =>
      new Response(JSON.stringify(missingEncoding), { status: 200, headers: { "Content-Type": "application/json" } })))
      .getRender("project-1", "render-1")).rejects.toThrow(/render encoding/u);

    const invalidEncodings = [
      { ...encoding, manifestSha256: "not-a-digest" },
      { ...encoding, videoFrameCount: 19 },
      { ...encoding, videoPtsExact: false },
    ];
    for (const invalidEncoding of invalidEncodings) {
      const malformed = { ...body, lineage: { ...body.lineage, encoding: invalidEncoding } };
      await expect(new MediaDevOnlyProjectRenderClient(config(async () =>
        new Response(JSON.stringify(malformed), { status: 200, headers: { "Content-Type": "application/json" } })))
        .getRender("project-1", "render-1")).rejects.toThrow(/render encoding is invalid/u);
    }
  });

  it("retains the successful HTTP status when a render POST body fails schema validation", async () => {
    const malformed = {
      ...renderResponse,
      lineage: { ...renderResponse.lineage, projectId: "different-project" },
    };
    const client = new MediaDevOnlyProjectRenderClient(config(async () =>
      new Response(JSON.stringify(malformed), { status: 201, headers: { "Content-Type": "application/json" } })));

    const failure = await client.renderProject("project-1", {
      requestId: "request-1", revisionId: "revision-7", timelineId: "timeline-main",
      width: 32, height: 24, framesPerSecond: 10, format: "gif",
    }).then(() => { throw new Error("malformed render response was accepted"); }, (error: unknown) => error);
    expect(failure).toBeInstanceOf(MediaDevOnlyRenderResponseError);
    expect(failure).toMatchObject({ statusCode: 201, name: "MediaDevOnlyRenderResponseError" });
  });

  it.each(digestVersionAliases)("rejects %s as an output or source version even when its content SHA differs",
    async (_label, versionId) => {
      const unrelatedSha = "e".repeat(64);
      const invalidOutput = {
        ...renderResponse,
        artifact: { ...renderResponse.artifact, artifactVersionId: versionId, sha256: unrelatedSha },
      };
      await expect(new MediaDevOnlyProjectRenderClient(config(async () =>
        new Response(JSON.stringify(invalidOutput), { status: 200, headers: { "Content-Type": "application/json" } })))
        .getRender("project-1", "render-1")).rejects.toThrow(/render artifact identity is invalid/u);

      const invalidSource = {
        ...renderResponse,
        lineage: {
          ...renderResponse.lineage,
          sources: renderResponse.lineage.sources.map((source) => ({
            ...source, artifactVersionId: versionId, sha256: unrelatedSha,
          })),
        },
      };
      await expect(new MediaDevOnlyProjectRenderClient(config(async () =>
        new Response(JSON.stringify(invalidSource), { status: 200, headers: { "Content-Type": "application/json" } })))
        .getRender("project-1", "render-1")).rejects.toThrow(/render source lacks an exact artifact version/u);
    });

  it("reopens the exact render id and rejects responses without source-version lineage", async () => {
    let body: unknown = renderResponse;
    const client = new MediaDevOnlyProjectRenderClient(config(async () =>
      new Response(JSON.stringify(body), { status: 200, headers: { "Content-Type": "application/json" } })));
    const reopened = await client.getRender("project-1", "render-1");
    expect(reopened.scope).toBe("DEV_ONLY");
    expect(reopened.lineage.revisionId).toBe("revision-7");
    expect(reopened.lineage.sources[0]?.artifactVersionId).toBe(sourceVersionId);

    body = { ...renderResponse, lineage: { ...renderResponse.lineage, sources: [{ clipId: "clip-1", trackId: "track-1", artifactId: "source-1" }] } };
    await expect(client.getRender("project-1", "render-1")).rejects.toThrow(/render source artifact version/u);

    body = { ...renderResponse, artifact: { ...renderResponse.artifact, artifactPath: "/api/v1/artifacts/other" } };
    await expect(client.getRender("project-1", "render-1")).rejects.toThrow(/render artifact identity is invalid/u);
  });

  it("verifies content digest and stops before fetching when the registered output exceeds the read limit", async () => {
    let calls = 0;
    const client = new MediaDevOnlyProjectRenderClient(config(async () => {
      calls++;
      return new Response(new Uint8Array([1, 2, 3, 4]), {
        status: 200, headers: { "Content-Type": "image/gif", "Content-Length": "4" },
      });
    }));
    const mismatched = { ...renderResponse, artifact: { ...renderResponse.artifact, sha256: "f".repeat(64) } };
    const parsed = await new MediaDevOnlyProjectRenderClient(config(async () =>
      new Response(JSON.stringify(mismatched), { status: 200, headers: { "Content-Type": "application/json" } })))
      .getRender("project-1", "render-1");
    await expect(client.readRenderContent(parsed)).rejects.toThrow(/digest does not match/u);

    const oversized = { ...parsed, artifact: { ...parsed.artifact, sizeBytes: 5 } };
    await expect(client.readRenderContent(oversized, 4)).rejects.toThrow(/client limit/u);
    expect(calls).toBe(1);
  });

  it.each([
    { replacement: new Uint8Array([1, 2, 3, 4]), mismatch: /digest does not match/u },
    { replacement: new Uint8Array([1, 2, 3, 4, 5]), mismatch: /registered size/u },
  ])("verifies delayed render content against the same immutable identity used to request it", async ({ replacement, mismatch }) => {
    const replacementDigest = createHash("sha256").update(replacement).digest("hex");
    const render = { ...renderResponse, scope: "DEV_ONLY" as const, artifact: { ...renderResponse.artifact },
      lineage: { ...renderResponse.lineage, scope: "DEV_ONLY" as const, format: "gif" as const, sourceCount: 1 } };
    let signalFetch!: (identity: { url: string; digest: string | null }) => void;
    const fetchStarted = new Promise<{ url: string; digest: string | null }>((resolve) => { signalFetch = resolve; });
    let releaseResponse!: (response: Response) => void;
    const delayed = new Promise<Response>((resolve) => { releaseResponse = resolve; });
    const client = new MediaDevOnlyProjectRenderClient(config(async (input, init) => {
      signalFetch({ url: String(input), digest: new Headers(init?.headers).get("If-Match") });
      return delayed;
    }));
    const reading = client.readRenderContent(render);
    const requested = await fetchStarted;
    render.artifact.artifactVersionId = "av1_replacement";
    render.artifact.sizeBytes = replacement.length;
    render.artifact.sha256 = replacementDigest;
    releaseResponse(new Response(replacement, {
      status: 200, headers: { "Content-Type": "image/gif" },
    }));

    expect(requested).toEqual({
      url: `http://127.0.0.1:8080/dev/v1/artifacts/render-1/content?versionId=${outputVersionId}`,
      digest: `sha256:${digest}`,
    });
    await expect(reading).rejects.toThrow(mismatch);
  });

  it("only accepts loopback endpoints and an authenticated principal", () => {
    expect(() => new MediaDevOnlyProjectRenderClient(config(async () => new Response(), "https://media.example.test")))
      .toThrow(/loopback/u);
    expect(() => new MediaDevOnlyProjectRenderClient({
      baseUrl: "http://localhost:8080", tenantId: "tenant-1", getAccessToken: () => "dev-token",
    })).toThrow(/X-Principal-Id/u);
  });
});
