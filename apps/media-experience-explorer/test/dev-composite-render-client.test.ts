import { describe, expect, it, vi } from "vitest";
import { buildPlacementEdits } from "@audio-video/ui/screens";
import { createDevCompositeRenderClient } from "../src/dev-composite-render-client.js";

const edits = buildPlacementEdits([{
  clipId: "clip-1", trackId: "track-1", trackKind: "VIDEO", artifactId: "asset-1",
  artifactVersionId: "av1_source", sourceInMs: 100, sourceOutMs: 1100, storyStartMs: 500, storyDurationMs: 1000,
}], true);

function acknowledgement(change?: (revision: Record<string, any>) => void): Response {
  const clip = structuredClone(edits[2]!.clip) as Record<string, any>;
  const revision = {
    tenantId: "tenant-1", projectId: "project-1", revisionId: "rev-2", parentRevisionId: "rev-1",
    timelines: [{ semanticVersionId: "timeline-version-2", graph: {
      timelineId: "timeline-1", scenes: [{ sceneId: "scene-main", order: 0 }],
      tracks: [{ trackId: "track-1", sceneId: "scene-main", kind: "VIDEO", order: 0 }], clips: [clip],
    } }],
  };
  change?.(revision);
  return Response.json({ scope: "DEV_ONLY", revision }, { status: 201 });
}

function client(respond: () => Response | Promise<Response>) {
  const fetcher = vi.fn(async (_url: string, _init: RequestInit) => respond());
  const port = createDevCompositeRenderClient({ origin: "http://127.0.0.1:1234", bearerToken: () => "test-token", fetch: fetcher as never });
  return { port, fetcher };
}

describe("composite placement acknowledgement", () => {
  it("accepts the exact project, parent, timeline, source and clock values", async () => {
    const { port, fetcher } = client(() => acknowledgement());
    await expect(port.applyEdits("project-1", "timeline-1", "rev-1", edits, "request-1"))
      .resolves.toMatchObject({ status: 201, body: { revision: { revisionId: "rev-2" } } });
    const [url, init] = fetcher.mock.calls[0]!;
    expect(url).toBe("http://127.0.0.1:1234/dev/v1/projects/project-1/timelines/timeline-1/edits");
    expect(init).toMatchObject({ method: "POST", credentials: "omit", redirect: "error", cache: "no-store", headers: { Authorization: "Bearer test-token" } });
    expect(JSON.parse(init.body as string)).toEqual({ expectedHeadRevisionId: "rev-1", edits, requestId: "request-1" });
  });

  it.each([
    (r: Record<string, any>) => { r.projectId = "other-project"; },
    (r: Record<string, any>) => { r.parentRevisionId = "other-revision"; },
    (r: Record<string, any>) => { r.revisionId = "rev-1"; },
    (r: Record<string, any>) => { r.timelines[0].graph.timelineId = "other-timeline"; },
    (r: Record<string, any>) => { r.timelines[0].graph.clips[0].source.artifactVersionId = "av1_other"; },
    (r: Record<string, any>) => { r.timelines[0].graph.clips[0].storyStart.ticks = "501"; },
    (r: Record<string, any>) => { r.timelines[0].graph.clips = []; },
  ])("keeps an unconfirmed mutation recoverable using the original request identity", async (change) => {
    const { port, fetcher } = client(() => acknowledgement(change));
    await expect(port.applyEdits("project-1", "timeline-1", "rev-1", edits, "request-1"))
      .rejects.toMatchObject({ code: "OUTCOME_UNKNOWN", details: { requestId: "request-1" } });
    expect(fetcher).toHaveBeenCalledTimes(1);
    await expect(port.applyEdits("project-1", "timeline-1", "rev-1", edits, "request-1"))
      .rejects.toMatchObject({ code: "OUTCOME_UNKNOWN" });
    expect(fetcher.mock.calls[1]![1].body).toBe(fetcher.mock.calls[0]![1].body);
  });

  it("preserves typed refusals and never sends invalid edits", async () => {
    const { port, fetcher } = client(() => Response.json({ error: { code: "HEAD_CONFLICT", message: "Head changed", details: { path: "expectedHeadRevisionId" } } }, { status: 409 }));
    await expect(port.applyEdits("project-1", "timeline-1", "rev-1", [], "request-1"))
      .rejects.toMatchObject({ code: "INVALID_REQUEST" });
    expect(fetcher).not.toHaveBeenCalled();
    await expect(port.applyEdits("project-1", "timeline-1", "rev-1", edits, "request-1"))
      .rejects.toMatchObject({ code: "HEAD_CONFLICT", status: 409, details: { path: "expectedHeadRevisionId" } });
  });
});
