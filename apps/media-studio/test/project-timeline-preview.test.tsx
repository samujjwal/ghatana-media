// @vitest-environment jsdom
import React from "react";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { DevProject, DevProjectRevision, DevProjectSourceArtifact, DevRationalTime } from "@audio-video/client/dev-project-timeline";
import type { DevProjectOutputsPort, DevProjectTimelineWorkspacePort } from "@audio-video/ui/screens";
import { ProjectTimelinePreview } from "../src/project-timeline-preview";

const project: DevProject = { tenantId: "tenant", projectId: "project", workspaceId: "workspace", ownerPrincipalId: "owner", title: "Cut", headRevisionId: "r1" };
const tick = (ticks: string, clock: DevRationalTime["clock"]): DevRationalTime => ({ ticks, rateNumerator: "25", rateDenominator: "1", clock });
const revision: DevProjectRevision = { tenantId: "tenant", projectId: "project", revisionId: "r1", parentRevisionId: null, timelines: [{ semanticVersionId: "tv1", graph: {
  timelineId: "main", scenes: [{ sceneId: "scene" }], tracks: [{ trackId: "video", sceneId: "scene", kind: "VIDEO", order: 0 }], clips: [{
    clipId: "clip", sceneId: "scene", trackId: "video", source: { artifactId: "artifact", artifactVersionId: "v1" },
    sourceIn: tick("25", "SOURCE_PRESENTATION"), sourceOut: tick("75", "SOURCE_PRESENTATION"),
    storyStart: tick("0", "STORY"), storyDuration: tick("50", "STORY"),
  }],
} }] };
const bytes = new Uint8Array([1, 2, 3]);
const knownDigests: Record<string, string> = {
  "1,2,3": "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81",
  "3,2,1": "b11546c0ad0e7659284b3e575dcaf1bca271a87afe8a5a6fbdf9e398a8af1edf",
};
const artifact: DevProjectSourceArtifact = { tenantId: "tenant", principalId: "caller", projectId: "project", artifactId: "artifact", artifactVersionId: "v1",
  fileName: "source.mp4", contentType: "video/mp4", sizeBytes: bytes.length, sha256: knownDigests["1,2,3"]!, observedAt: "2026-12-16T00:00:00Z", scope: "DEV_ONLY" };
const createUrl = vi.fn(() => "blob:verified");
const revokeUrl = vi.fn();
const OriginalURL = URL;
afterEach(() => { cleanup(); vi.unstubAllGlobals(); vi.clearAllMocks(); });

function setup(metadata = artifact, resultBytes = bytes) {
  vi.stubGlobal("crypto", { subtle: { digest: async (_algorithm: string, input: ArrayBuffer) => {
    const hex = knownDigests[new Uint8Array(input).join(",")];
    if (!hex) throw new Error("Unexpected digest input");
    return Uint8Array.from(hex.match(/../gu)!, (part) => Number.parseInt(part, 16)).buffer;
  } } });
  vi.stubGlobal("URL", Object.assign(class extends OriginalURL {}, { createObjectURL: createUrl, revokeObjectURL: revokeUrl }));
  const getProjectSourceArtifact = vi.fn(async () => metadata);
  const readArtifactContent = vi.fn(async () => ({ status: 200, contentType: "video/mp4", bytes: resultBytes }));
  const client = { getProjectSourceArtifact } as unknown as DevProjectTimelineWorkspacePort;
  const outputs = { readArtifactContent } as unknown as DevProjectOutputsPort;
  const view = render(<ProjectTimelinePreview project={project} revision={revision} client={client} outputs={outputs} tenantId="tenant" principalId="caller" />);
  fireEvent.click(screen.getByRole("button", { name: /clip ·/u }));
  return { ...view, getProjectSourceArtifact, readArtifactContent };
}

describe("project timeline source preview", () => {
  it("reads and displays only the exact verified source, then revokes the local URL", async () => {
    const { getProjectSourceArtifact, readArtifactContent, unmount } = setup();
    expect(screen.getByRole("region", { name: "Track video" })).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Load verified source preview" }));
    await waitFor(() => expect(screen.getByLabelText("Selected source video")).toBeTruthy());
    expect(getProjectSourceArtifact).toHaveBeenCalledWith("project", "artifact");
    expect(readArtifactContent).toHaveBeenCalledWith({ artifactId: "artifact", artifactVersionId: "v1", sha256: artifact.sha256, maxBytes: 8 * 1024 * 1024 });
    const video = screen.getByLabelText("Selected source video") as HTMLVideoElement;
    fireEvent.loadedMetadata(video);
    expect(video.currentTime).toBe(1);
    unmount();
    expect(revokeUrl).toHaveBeenCalledWith("blob:verified");
  });

  it("rejects a different source version before fetching bytes", async () => {
    const { readArtifactContent } = setup({ ...artifact, artifactVersionId: "v2" });
    fireEvent.click(screen.getByRole("button", { name: "Load verified source preview" }));
    await waitFor(() => expect(screen.getByRole("status").textContent).toMatch(/does not match/u));
    expect(readArtifactContent).not.toHaveBeenCalled();
    expect(createUrl).not.toHaveBeenCalled();
  });

  it("withholds content when the registered digest differs", async () => {
    setup(artifact, new Uint8Array([3, 2, 1]));
    fireEvent.click(screen.getByRole("button", { name: "Load verified source preview" }));
    await waitFor(() => expect(screen.getByRole("status").textContent).toMatch(/digest did not match/u));
    expect(screen.queryByLabelText("Selected source video")).toBeNull();
    expect(createUrl).not.toHaveBeenCalled();
  });
});
