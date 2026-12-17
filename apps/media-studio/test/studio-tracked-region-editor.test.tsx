// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { DevProject, DevProjectRevision, DevTimelineClip } from "@audio-video/client/dev-project-timeline";
import type { DevProjectTimelineWorkspacePort, DevRegionEditPort } from "@audio-video/ui/screens";
import { bindStudioTrackedRegionPort, StudioTrackedRegionEditor } from "../src/studio-tracked-region-editor";

afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

const sha = "a".repeat(64), renderedSha = "b".repeat(64);
const original = { artifactId: "original", artifactVersionId: "v1" };
const rendered = { artifactId: "rendered", artifactVersionId: "v2" };
const project: DevProject = { tenantId: "tenant", projectId: "project", workspaceId: "workspace", ownerPrincipalId: "owner", title: "Cut", headRevisionId: "r1" };
const time = { ticks: "0", rateNumerator: "24", rateDenominator: "1", clock: "SOURCE_PRESENTATION" as const };
const clip: DevTimelineClip = { clipId: "clip", sceneId: "scene", trackId: "video", source: original,
  sourceIn: time, sourceOut: time, storyStart: { ...time, clock: "STORY" }, storyDuration: { ...time, clock: "STORY" } };
const revision = (id: string, parent: string | null, source = original): DevProjectRevision => ({ tenantId: "tenant", projectId: "project",
  revisionId: id, parentRevisionId: parent, timelines: [{ semanticVersionId: "tv", graph: { timelineId: "timeline", scenes: [],
    tracks: [{ trackId: "video", sceneId: "scene", kind: "VIDEO", order: 0 }], clips: [{ ...clip, source }] } }] });
const r1 = revision("r1", null), r2 = revision("r2", "r1", rendered), r3 = revision("r3", "r2");
const versions = [
  { versionNumber: 1, kind: "BASE", requestId: "base", parentVersionNumber: null, restoresVersionNumber: null, artifact: { ...original, sha256: sha } },
  { versionNumber: 2, kind: "EDIT", requestId: "edit", parentVersionNumber: 1, restoresVersionNumber: null, artifact: { ...rendered, sha256: renderedSha } },
];
const lineage = { scope: "DEV_ONLY", lineageId: "lineage", headVersion: 2, undoAvailable: true, versions, headArtifact: versions[1]!.artifact };
const target = { projectId: "project", timelineId: "timeline", clipId: "clip", previousRevisionId: "r1", ...original };
const command = { projectId: "project", timelineId: "timeline", clipId: "clip", previousRevisionId: "r1", version: 2 };

function setup(initial = r1) {
  let head = initial;
  let current = true;
  const getProject = vi.fn(async () => ({ scope: "DEV_ONLY", project: { ...project, headRevisionId: head.revisionId }, currentRevision: head }));
  const getRevision = vi.fn(async () => ({ scope: "DEV_ONLY", revision: r1 }));
  const getProjectSourceArtifact = vi.fn(async () => ({ scope: "DEV_ONLY", tenantId: "tenant", principalId: "caller", projectId: "project",
    ...original, sha256: sha, contentType: "video/mp4" }));
  const projectEdit = vi.fn(async (_id: string, request: typeof command & { applyRevisionId?: string }) => {
    const undo = !!request.applyRevisionId;
    head = undo ? r3 : r2;
    return { status: 200, body: { ...request, lineageId: "lineage", restored: undo,
      applyRevisionId: "r2", revisionId: head.revisionId } };
  });
  const raw = { getLineage: vi.fn(async () => ({ status: 200, body: lineage })), projectEdit,
    createLineage: vi.fn(), edit: vi.fn(), undo: vi.fn(), getStatus: vi.fn() };
  const client = { getProject, getRevision, getProjectSourceArtifact } as unknown as DevProjectTimelineWorkspacePort;
  const onRevisionObserved = vi.fn();
  const port = bindStudioTrackedRegionPort({ port: raw as unknown as DevRegionEditPort, client, project, target,
    tenantId: "tenant", principalId: "caller", onRevisionObserved, isCurrent: () => current });
  return { port, raw, getProjectSourceArtifact, onRevisionObserved, setCurrent: (value: boolean) => { current = value; } };
}

describe("Studio tracked region project binding", () => {
  it("opens the shared editor for the observed video clip with its source fixed", async () => {
    const fetcher = vi.fn(async () => new Response(JSON.stringify({ scope: "DEV_ONLY", ready: true,
      effects: ["PIXELATE"], limits: { maxFrames: 100, maxPaddingPx: 64, maxBlockSize: 64,
        maxBlurRadius: 32, crfRange: [0, 30] } }), { status: 200 }));
    vi.stubGlobal("fetch", fetcher);
    render(<StudioTrackedRegionEditor project={project} revision={r1} client={{} as DevProjectTimelineWorkspacePort}
      getAccessToken={() => "token"} tenantId="tenant" principalId="caller" onRevisionObserved={vi.fn()} />);
    fireEvent.change(screen.getByLabelText("Video clip"), { target: { value: JSON.stringify(["timeline", "clip"]) } });
    fireEvent.click(screen.getByRole("button", { name: "Open region editor" }));
    await waitFor(() => expect(screen.getByText(/Region edits are available/u)).toBeTruthy());
    expect(screen.getByText("original@v1")).toBeTruthy();
    expect(screen.queryByLabelText("Video artifact id")).toBeNull();
    expect(fetcher).toHaveBeenCalledWith("/dev/v1/region-edits/status", expect.objectContaining({ method: "GET" }));
  });

  it("applies and restores the exact rendered version and observes canonical heads", async () => {
    const { port, raw, onRevisionObserved } = setup();
    await port.projectEdit!("lineage", command);
    expect(raw.projectEdit).toHaveBeenCalledWith("lineage", command);
    expect(onRevisionObserved.mock.calls[0]![1].revisionId).toBe("r2");
    await port.projectEdit!("lineage", { ...command, applyRevisionId: "r2" });
    expect(onRevisionObserved.mock.calls[1]![1].revisionId).toBe("r3");
  });

  it("rejects a different clip, stale head or different source digest before dispatch", async () => {
    const stale = setup(revision("other", "unrelated"));
    await expect(stale.port.projectEdit!("lineage", command)).rejects.toThrow(/changed/u);
    expect(stale.raw.projectEdit).not.toHaveBeenCalled();
    const mismatch = setup();
    await expect(mismatch.port.projectEdit!("lineage", { ...command, clipId: "other" })).rejects.toThrow(/changed/u);
    mismatch.getProjectSourceArtifact.mockResolvedValueOnce({ scope: "DEV_ONLY", tenantId: "tenant", principalId: "caller",
      projectId: "project", ...original, sha256: renderedSha, contentType: "video/mp4" });
    await expect(mismatch.port.projectEdit!("lineage", command)).rejects.toThrow(/changed/u);
    expect(mismatch.raw.projectEdit).not.toHaveBeenCalled();
  });

  it("refuses mutations after the authenticated editor is unmounted", async () => {
    const state = setup();
    state.setCurrent(false);
    await expect(state.port.projectEdit!("lineage", command)).rejects.toThrow(/changed/u);
    expect(state.raw.projectEdit).not.toHaveBeenCalled();
  });
});
