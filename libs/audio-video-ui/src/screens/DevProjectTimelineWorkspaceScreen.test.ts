// @vitest-environment jsdom
import React from "react";
import { fireEvent, render, screen } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { MediaDevProjectTimelineError } from "@audio-video/client/dev-project-timeline";
import type { DevProject, DevProjectRead, DevProjectRevision, DevRevisionRead, DevTimelineClip } from "@audio-video/client/dev-project-timeline";
import { MediaProductRenderer, MEDIA_PRODUCT_RENDERER_ROUTE_DISPOSITIONS } from "./MediaProductRenderer";
import type { DevProjectTimelineWorkspacePort } from "./DevProjectTimelineWorkspaceScreen";

const sourceSha256 = "a".repeat(64);
const sourceArtifact = {
  tenantId: "tenant-dev-1", principalId: "owner-dev-1", projectId: "project-dev-1", artifactId: "artifact-main",
  artifactVersionId: "av1_timeline_source_01", fileName: "source.wav", contentType: "audio/wav", sizeBytes: 4096,
  sha256: sourceSha256, observedAt: "2026-11-29T19:00:00Z", scope: "DEV_ONLY" as const,
};

const project: DevProject = {
  tenantId: "tenant-dev-1", projectId: "project-dev-1", workspaceId: "workspace-dev-1",
  ownerPrincipalId: "owner-dev-1", title: "DEV_ONLY review", headRevisionId: "revision-1",
};
const initial: DevProjectRevision = {
  tenantId: project.tenantId, projectId: project.projectId, revisionId: "revision-1", parentRevisionId: null, timelines: [],
};
const timelineRevision: DevProjectRevision = {
  ...initial, revisionId: "revision-2", parentRevisionId: "revision-1", timelines: [
    { semanticVersionId: "timeline-version-1", graph: { timelineId: "main-cut", scenes: [], tracks: [], clips: [] } },
  ],
};
const restoredRevision: DevProjectRevision = {
  ...initial, revisionId: "revision-3", parentRevisionId: "revision-2", timelines: [],
};
const sceneRevision: DevProjectRevision = {
  ...timelineRevision, revisionId: "revision-3", parentRevisionId: "revision-2", timelines: [
    { ...timelineRevision.timelines[0]!, semanticVersionId: "timeline-version-2", graph: {
      ...timelineRevision.timelines[0]!.graph, scenes: [{ sceneId: "scene-01", order: 0 }],
    } },
  ],
};
const trackedRevision: DevProjectRevision = {
  ...sceneRevision, revisionId: "revision-4", parentRevisionId: "revision-3", timelines: [
    { ...sceneRevision.timelines[0]!, semanticVersionId: "timeline-version-3", graph: {
      ...sceneRevision.timelines[0]!.graph,
      tracks: [{ trackId: "video-01", sceneId: "scene-01", kind: "VIDEO", order: 0 }],
    } },
  ],
};
const exactClip: DevTimelineClip = {
  clipId: "clip-01", sceneId: "scene-01", trackId: "video-01",
  source: { artifactId: sourceArtifact.artifactId, artifactVersionId: sourceArtifact.artifactVersionId },
  sourceIn: { ticks: "0", rateNumerator: "16000", rateDenominator: "1", clock: "SOURCE_PRESENTATION" },
  sourceOut: { ticks: "16000", rateNumerator: "16000", rateDenominator: "1", clock: "SOURCE_PRESENTATION" },
  storyStart: { ticks: "0", rateNumerator: "48000", rateDenominator: "1", clock: "STORY" },
  storyDuration: { ticks: "48000", rateNumerator: "48000", rateDenominator: "1", clock: "STORY" },
};
const clipRevision: DevProjectRevision = {
  ...trackedRevision, revisionId: "revision-5", parentRevisionId: "revision-4", timelines: [
    { ...trackedRevision.timelines[0]!, semanticVersionId: "timeline-version-4", graph: {
      ...trackedRevision.timelines[0]!.graph, clips: [exactClip],
    } },
  ],
};
const clipRemovedRevision: DevProjectRevision = {
  ...clipRevision, revisionId: "revision-6", parentRevisionId: "revision-5", timelines: [
    { ...clipRevision.timelines[0]!, semanticVersionId: "timeline-version-5", graph: {
      ...clipRevision.timelines[0]!.graph, clips: [],
    } },
  ],
};

const timelineCreateRecoveryKey = (): string => `media.dev.timeline-create-recovery.v1:${encodeURIComponent(JSON.stringify([
  project.tenantId, project.workspaceId, project.ownerPrincipalId, project.projectId,
]))}`;

describe("DevProjectTimelineWorkspaceScreen", () => {
  beforeEach(() => window.sessionStorage.clear());

  it("creates an empty timeline, reads its exact persisted revision, then restores it as a successor revision", async () => {
    let head = initial;
    let requestNumber = 0;
    const revisions = new Map([[initial.revisionId, initial], [timelineRevision.revisionId, timelineRevision], [restoredRevision.revisionId, restoredRevision]]);
    const onRevisionObserved = vi.fn();
    const current = (): DevProjectRead => ({ project: { ...project, headRevisionId: head.revisionId }, currentRevision: head, scope: "DEV_ONLY" });
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => current()),
      getRevision: vi.fn(async (_projectId, revisionId) => ({ revision: revisions.get(revisionId)!, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async (_projectId, request) => {
        expect(request).toEqual({ expectedHeadRevisionId: "revision-1", timelineId: "main-cut", requestId: "timeline-command-1" });
        head = timelineRevision;
        return { revision: timelineRevision, scope: "DEV_ONLY" } satisfies DevRevisionRead;
      }),
      editTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async (_projectId, request) => {
        expect(request).toEqual({ expectedHeadRevisionId: "revision-2", targetRevisionId: "revision-1", requestId: "timeline-command-2" });
        head = restoredRevision;
        return { revision: restoredRevision, scope: "DEV_ONLY" } satisfies DevRevisionRead;
      }),
    };
    expect(MEDIA_PRODUCT_RENDERER_ROUTE_DISPOSITIONS["dev-project-timeline"]).toEqual({
      renderer: "DEV_ONLY_DEVELOPMENT_SCREEN", productRoute: "NOT_ADMITTED",
    });
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project, revision: initial,
      principalId: "principal-a",
      newRequestId: () => `timeline-command-${++requestNumber}`,
      onRevisionObserved,
    }));

    expect(screen.getByText("No timelines yet.")).toBeTruthy();
    expect(screen.getByText(/DEV_ONLY · NOT_ADMITTED/)).toBeTruthy();
    expect(screen.getByRole("heading", { name: "Render engine unavailable" })).toBeTruthy();
    expect(screen.getByText(/No render request has been submitted and no output is implied/)).toBeTruthy();
    fireEvent.change(screen.getByLabelText("Timeline ID"), { target: { value: "main-cut" } });
    fireEvent.click(screen.getByRole("button", { name: "Create timeline" }));
    expect(await screen.findByText(/Created empty timeline main-cut; exact revision revision-2 reopened/)).toBeTruthy();
    expect(screen.getByText(/0 scenes, 0 tracks, 0 clips/)).toBeTruthy();
    expect(screen.getByLabelText("Project head revision").textContent).toBe("revision-2");
    expect(screen.getByLabelText("Displayed project revision").textContent).toBe("revision-2");
    expect(onRevisionObserved).toHaveBeenLastCalledWith({ ...project, headRevisionId: "revision-2" }, timelineRevision);
    expect(client.createTimeline).toHaveBeenCalledTimes(1);
    expect(client.getProject).toHaveBeenCalledTimes(1);

    fireEvent.change(screen.getByLabelText("Exact revision ID"), { target: { value: "revision-1" } });
    fireEvent.click(screen.getByRole("button", { name: "Read exact revision" }));
    expect(await screen.findByText("Immutable revision readback")).toBeTruthy();
    expect(screen.getByText("revision-1")).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Restore as new project head" }));
    expect(await screen.findByText(/Restored exact graph state from revision-1 as new head revision-3/)).toBeTruthy();
    expect(client.restoreRevision).toHaveBeenCalledTimes(1);
    expect(screen.getByText("No timelines yet.")).toBeTruthy();
    expect(screen.getByLabelText("Project head revision").textContent).toBe("revision-3");
    expect(screen.getByLabelText("Displayed project revision").textContent).toBe("revision-3");
    expect(onRevisionObserved).toHaveBeenLastCalledWith({ ...project, headRevisionId: "revision-3" }, restoredRevision);
  });

  it("undoes and redoes an exact graph edit through server revisions", async () => {
    let head = timelineRevision;
    let nextRevision = 4;
    let requestNumber = 0;
    const editedRevision: DevProjectRevision = {
      ...sceneRevision, timelines: [{ ...sceneRevision.timelines[0]!, graph: {
        ...sceneRevision.timelines[0]!.graph, scenes: [{ sceneId: "scene-undo", order: 0 }],
      } }],
    };
    const revisions = new Map([[timelineRevision.revisionId, timelineRevision], [editedRevision.revisionId, editedRevision]]);
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({
        project: { ...project, headRevisionId: head.revisionId }, currentRevision: head, scope: "DEV_ONLY" as const,
      })),
      getRevision: vi.fn(async (_projectId, revisionId) => {
        const revision = revisions.get(revisionId);
        if (!revision) throw new MediaDevProjectTimelineError("PROJECT_REVISION_NOT_FOUND", 404, "missing revision");
        return { revision, scope: "DEV_ONLY" as const };
      }),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async (_projectId, _timelineId, request) => {
        expect(request).toEqual({ expectedHeadRevisionId: "revision-2", edits: [{ type: "addScene", sceneId: "scene-undo", order: 0 }], requestId: "timeline-command-1" });
        head = editedRevision;
        return { revision: editedRevision, scope: "DEV_ONLY" as const };
      }),
      restoreRevision: vi.fn(async (_projectId, request) => {
        expect(request.expectedHeadRevisionId).toBe(head.revisionId);
        const target = revisions.get(request.targetRevisionId);
        if (!target) throw new MediaDevProjectTimelineError("PROJECT_REVISION_NOT_FOUND", 404, "missing revision");
        const restored: DevProjectRevision = {
          ...target, revisionId: `revision-${nextRevision++}`, parentRevisionId: head.revisionId,
        };
        head = restored;
        revisions.set(restored.revisionId, restored);
        return { revision: restored, scope: "DEV_ONLY" as const };
      }),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project: { ...project, headRevisionId: timelineRevision.revisionId },
      revision: timelineRevision, newRequestId: () => `timeline-command-${++requestNumber}`,
    }));

    fireEvent.change(screen.getByLabelText("New scene ID"), { target: { value: "scene-undo" } });
    fireEvent.click(screen.getByRole("button", { name: "Add scene" }));
    expect(await screen.findByText(/Committed and reopened addScene in revision revision-3/)).toBeTruthy();
    expect(screen.getByRole("button", { name: "Undo last project revision" }).hasAttribute("disabled")).toBe(false);

    fireEvent.click(screen.getByRole("button", { name: "Undo last project revision" }));
    expect(await screen.findByText(/Undo restored exact project revision revision-2 as new head revision-4/)).toBeTruthy();
    expect(client.getRevision).toHaveBeenCalledWith(project.projectId, "revision-2");
    expect(client.restoreRevision).toHaveBeenLastCalledWith(project.projectId, {
      expectedHeadRevisionId: "revision-3", targetRevisionId: "revision-2", requestId: "timeline-command-2",
    });
    expect(screen.getByLabelText("Project head revision").textContent).toBe("revision-4");
    expect(screen.getByLabelText("Displayed project revision").textContent).toBe("revision-4");
    expect(screen.getByRole("button", { name: "Redo project revision" }).hasAttribute("disabled")).toBe(false);

    fireEvent.click(screen.getByRole("button", { name: "Redo project revision" }));
    expect(await screen.findByText(/Redo restored exact project revision revision-3 as new head revision-5/)).toBeTruthy();
    expect(client.getRevision).toHaveBeenCalledWith(project.projectId, "revision-3");
    expect(client.restoreRevision).toHaveBeenLastCalledWith(project.projectId, {
      expectedHeadRevisionId: "revision-4", targetRevisionId: "revision-3", requestId: "timeline-command-3",
    });
    expect(screen.getByLabelText("Project head revision").textContent).toBe("revision-5");
    expect(screen.getByLabelText("Displayed project revision").textContent).toBe("revision-5");
    expect(document.getElementById("readback-json")?.textContent).toContain('"revisionId": "revision-5"');
    expect(document.getElementById("readback-json")?.textContent).toContain('"sceneId": "scene-undo"');

    head = { ...head, revisionId: "revision-6", parentRevisionId: "revision-5" };
    fireEvent.click(screen.getByRole("button", { name: "Undo last project revision" }));
    expect(await screen.findByText(/REVISION_CONFLICT: Undo was not applied because the owner head changed/)).toBeTruthy();
    expect(client.restoreRevision).toHaveBeenCalledTimes(2);
    expect(screen.getByLabelText("Project head revision").textContent).toBe("revision-6");
  });

  it("does not report a restore successful when the verified successor graph differs from its target", async () => {
    const wrongSuccessor: DevProjectRevision = {
      ...timelineRevision, revisionId: "revision-3", parentRevisionId: "revision-2",
    };
    let head = timelineRevision;
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({
        project: { ...project, headRevisionId: head.revisionId }, currentRevision: head, scope: "DEV_ONLY" as const,
      })),
      getRevision: vi.fn(async (_projectId, revisionId) => ({
        revision: revisionId === initial.revisionId ? initial : timelineRevision, scope: "DEV_ONLY" as const,
      })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => {
        head = wrongSuccessor;
        return { revision: wrongSuccessor, scope: "DEV_ONLY" as const };
      }),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project: { ...project, headRevisionId: timelineRevision.revisionId },
      revision: timelineRevision,
    }));
    fireEvent.change(screen.getByLabelText("Exact revision ID"), { target: { value: initial.revisionId } });
    fireEvent.click(screen.getByRole("button", { name: "Read exact revision" }));
    expect(await screen.findByText("Immutable revision readback")).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Restore as new project head" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: restore is still unresolved for revision-1/)).toBeTruthy();
    expect(screen.queryByText(/Restored exact graph state/)).toBeNull();
    expect(screen.getByLabelText("Project head revision").textContent).toBe("revision-2");
  });

  it("replays the exact unknown undo and accepts only its owner successor readback", async () => {
    let head = timelineRevision;
    let restoreCalls = 0;
    let requestNumber = 0;
    const editedRevision: DevProjectRevision = {
      ...sceneRevision, timelines: [{ ...sceneRevision.timelines[0]!, graph: {
        ...sceneRevision.timelines[0]!.graph, scenes: [{ sceneId: "scene-retry", order: 0 }],
      } }],
    };
    const revisions = new Map([[timelineRevision.revisionId, timelineRevision], [editedRevision.revisionId, editedRevision]]);
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({
        project: { ...project, headRevisionId: head.revisionId }, currentRevision: head, scope: "DEV_ONLY" as const,
      })),
      getRevision: vi.fn(async (_projectId, revisionId) => {
        const revision = revisions.get(revisionId);
        if (!revision) throw new MediaDevProjectTimelineError("PROJECT_REVISION_NOT_FOUND", 404, "missing revision");
        return { revision, scope: "DEV_ONLY" as const };
      }),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async () => {
        head = editedRevision;
        return { revision: editedRevision, scope: "DEV_ONLY" as const };
      }),
      restoreRevision: vi.fn(async (_projectId, request) => {
        restoreCalls += 1;
        if (restoreCalls === 1) throw new MediaDevProjectTimelineError("OUTCOME_UNKNOWN", 0, "lost acknowledgement");
        const target = revisions.get(request.targetRevisionId)!;
        const restored: DevProjectRevision = {
          ...target, revisionId: "revision-4", parentRevisionId: head.revisionId,
        };
        head = restored;
        revisions.set(restored.revisionId, restored);
        return { revision: restored, scope: "DEV_ONLY" as const };
      }),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project: { ...project, headRevisionId: timelineRevision.revisionId },
      revision: timelineRevision, newRequestId: () => `timeline-command-${++requestNumber}`,
    }));
    fireEvent.change(screen.getByLabelText("New scene ID"), { target: { value: "scene-retry" } });
    fireEvent.click(screen.getByRole("button", { name: "Add scene" }));
    expect(await screen.findByText(/Committed and reopened addScene/)).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "Undo last project revision" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: restore is still unresolved/)).toBeTruthy();
    expect(restoreCalls).toBe(1);
    vi.mocked(client.getRevision).mockRejectedValueOnce(new Error("target read temporarily unavailable"));
    fireEvent.click(screen.getByRole("button", { name: "Reconcile by replaying exact restore request" }));
    expect(await screen.findByText(/No retry was sent\. The original restore remains unresolved/)).toBeTruthy();
    expect(screen.getByRole("button", { name: "Undo last project revision" })).toHaveProperty("disabled", true);
    expect(screen.getByRole("button", { name: "Add scene" })).toHaveProperty("disabled", true);
    expect(restoreCalls).toBe(1);
    expect(requestNumber).toBe(2);

    fireEvent.click(screen.getByRole("button", { name: "Reconcile by replaying exact restore request" }));
    expect(await screen.findByText(/Undo restored exact project revision revision-2 as new head revision-4/)).toBeTruthy();
    expect(client.getRevision).toHaveBeenCalledTimes(3);
    expect(client.getRevision).toHaveBeenNthCalledWith(1, project.projectId, "revision-2");
    expect(client.getRevision).toHaveBeenNthCalledWith(2, project.projectId, "revision-2");
    expect(client.getRevision).toHaveBeenNthCalledWith(3, project.projectId, "revision-2");
    expect(client.restoreRevision).toHaveBeenNthCalledWith(1, project.projectId, {
      expectedHeadRevisionId: "revision-3", targetRevisionId: "revision-2", requestId: "timeline-command-2",
    });
    expect(client.restoreRevision).toHaveBeenNthCalledWith(2, project.projectId, {
      expectedHeadRevisionId: "revision-3", targetRevisionId: "revision-2", requestId: "timeline-command-2",
    });
    expect(restoreCalls).toBe(2);
    expect(screen.queryByRole("button", { name: "Retry after absence confirmed" })).toBeNull();
    expect(head.revisionId).toBe("revision-4");
    expect(head.parentRevisionId).toBe("revision-3");
    expect(head.timelines[0]?.graph.scenes).toEqual([]);
  });

  it("does not dispatch undo when the exact target belongs to another project scope", async () => {
    let head = timelineRevision;
    const editedRevision: DevProjectRevision = {
      ...sceneRevision, timelines: [{ ...sceneRevision.timelines[0]!, graph: {
        ...sceneRevision.timelines[0]!.graph, scenes: [{ sceneId: "scene-scope", order: 0 }],
      } }],
    };
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({
        project: { ...project, headRevisionId: head.revisionId }, currentRevision: head, scope: "DEV_ONLY" as const,
      })),
      getRevision: vi.fn(async (_projectId, revisionId) => ({
        revision: { ...timelineRevision, tenantId: "tenant-other", revisionId }, scope: "DEV_ONLY" as const,
      })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async () => {
        head = editedRevision;
        return { revision: editedRevision, scope: "DEV_ONLY" as const };
      }),
      restoreRevision: vi.fn(async () => ({ revision: editedRevision, scope: "DEV_ONLY" as const })),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project: { ...project, headRevisionId: timelineRevision.revisionId },
      revision: timelineRevision,
    }));
    fireEvent.change(screen.getByLabelText("New scene ID"), { target: { value: "scene-scope" } });
    fireEvent.click(screen.getByRole("button", { name: "Add scene" }));
    expect(await screen.findByText(/Committed and reopened addScene/)).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Undo last project revision" }));
    expect(await screen.findByText(/The exact undo revision could not be verified; no restore was sent/)).toBeTruthy();
    expect(client.restoreRevision).not.toHaveBeenCalled();
    expect(screen.getByLabelText("Project head revision").textContent).toBe(editedRevision.revisionId);
  });

  it("preserves an unknown create across same-principal client replacement and never retries without an exact receipt", async () => {
    let requestNumber = 0;
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project, currentRevision: initial, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async (_projectId, request) => {
        expect(request.requestId).toBe("timeline-command-1");
        throw new Error("response lost");
      }),
      editTimeline: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
    };
    const { rerender } = render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project, revision: initial,
      principalId: "principal-a",
      newRequestId: () => `timeline-command-${++requestNumber}`,
    }));
    fireEvent.change(screen.getByLabelText("Timeline ID"), { target: { value: "main-cut" } });
    fireEvent.click(screen.getByRole("button", { name: "Create timeline" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: the owner head could not confirm timeline main-cut/)).toBeTruthy();
    expect(screen.getByRole("button", { name: "Create timeline" }).hasAttribute("disabled")).toBe(true);

    const replacementClient: DevProjectTimelineWorkspacePort = {
      ...client,
      getProject: vi.fn(async () => ({ project, currentRevision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
    };
    rerender(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client: replacementClient, project, revision: initial,
      principalId: "principal-a",
      newRequestId: () => `timeline-command-${++requestNumber}`,
    }));
    fireEvent.click(screen.getByRole("button", { name: "Reconcile timeline outcome" }));
    expect(await screen.findByText(/Outcome remains UNKNOWN; no retry was sent/)).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Retry after absence confirmed" })).toBeNull();
    expect(client.createTimeline).toHaveBeenCalledTimes(1);
    expect(replacementClient.createTimeline).not.toHaveBeenCalled();
    expect(screen.getByRole("button", { name: "Create timeline" }).hasAttribute("disabled")).toBe(true);
  });

  it("reconciles an unknown timeline create only from its exact read-only receipt and successor revision", async () => {
    let requestNumber = 0;
    const readTimelineCreateReceipt = vi.fn(async (_projectId: string, request: {
      expectedHeadRevisionId: string; timelineId: string; requestId: string;
    }) => ({ outcome: "APPLIED" as const, requestId: request.requestId, revisionId: timelineRevision.revisionId }));
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({
        project: { ...project, headRevisionId: timelineRevision.revisionId },
        currentRevision: timelineRevision,
        scope: "DEV_ONLY" as const,
      })),
      getRevision: vi.fn(async (_projectId, revisionId) => ({
        revision: revisionId === timelineRevision.revisionId ? timelineRevision : initial,
        scope: "DEV_ONLY" as const,
      })),
      createTimeline: vi.fn(async () => { throw new Error("create response lost"); }),
      editTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
      readTimelineCreateReceipt,
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project, revision: initial,
      principalId: "principal-a", newRequestId: () => `timeline-command-${++requestNumber}`,
    }));
    fireEvent.change(screen.getByLabelText("Timeline ID"), { target: { value: "main-cut" } });
    fireEvent.click(screen.getByRole("button", { name: "Create timeline" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: the owner head could not confirm timeline main-cut/)).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "Reconcile timeline outcome" }));
    expect(await screen.findByText(/Exact timeline-create receipt confirms request timeline-command-1 applied in revision revision-2/)).toBeTruthy();
    expect(readTimelineCreateReceipt).toHaveBeenCalledWith("project-dev-1", {
      expectedHeadRevisionId: "revision-1", timelineId: "main-cut", requestId: "timeline-command-1",
    });
    expect(client.getRevision).toHaveBeenCalledWith("project-dev-1", "revision-2");
    expect(client.createTimeline).toHaveBeenCalledTimes(1);
    expect(requestNumber).toBe(1);
  });

  it("recovers the exact persisted timeline-create identity after remount and never creates twice", async () => {
    let requestNumber = 0;
    const firstClient: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project, currentRevision: initial, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async (_projectId, request) => {
        const persisted = JSON.parse(window.sessionStorage.getItem(timelineCreateRecoveryKey()) ?? "null") as {
          version: number; scope: { tenantId: string; workspaceId: string; ownerPrincipalId: string; projectId: string; principalId: string };
          request: { expectedHeadRevisionId: string; timelineId: string; requestId: string }; dispatchState: string;
        } | null;
        expect(persisted).toEqual({
          version: 1,
          scope: { tenantId: project.tenantId, workspaceId: project.workspaceId, ownerPrincipalId: project.ownerPrincipalId, projectId: project.projectId, principalId: "principal-a" },
          request: { expectedHeadRevisionId: initial.revisionId, timelineId: "main-cut", requestId: request.requestId },
          dispatchState: "MAY_HAVE_BEEN_SENT",
        });
        throw new Error("response lost after possible dispatch");
      }),
      editTimeline: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
    };
    const firstRender = render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client: firstClient, project, revision: initial,
      principalId: "principal-a", newRequestId: () => `persisted-timeline-${++requestNumber}`,
    }));
    fireEvent.change(screen.getByLabelText("Timeline ID"), { target: { value: "main-cut" } });
    fireEvent.click(screen.getByRole("button", { name: "Create timeline" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: the owner head could not confirm timeline main-cut/)).toBeTruthy();
    expect(firstClient.createTimeline).toHaveBeenCalledTimes(1);
    firstRender.unmount();

    const readTimelineCreateReceipt = vi.fn(async (_projectId: string, request: {
      expectedHeadRevisionId: string; timelineId: string; requestId: string;
    }) => ({ outcome: "APPLIED" as const, requestId: request.requestId, revisionId: timelineRevision.revisionId }));
    const recoveredClient: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project: { ...project, headRevisionId: timelineRevision.revisionId }, currentRevision: timelineRevision, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => { throw new Error("a recovered request must never be resubmitted"); }),
      editTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      readTimelineCreateReceipt,
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client: recoveredClient, project, revision: initial,
      principalId: "principal-a", newRequestId: () => `must-not-generate-${++requestNumber}`,
    }));
    expect((screen.getByLabelText("Timeline ID") as HTMLInputElement).value).toBe("main-cut");
    expect(await screen.findByText(/recovered timeline-create request persisted-timeline-1 for main-cut/)).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "Reconcile timeline outcome" }));
    expect(await screen.findByText(/Exact timeline-create receipt confirms request persisted-timeline-1 applied in revision revision-2/)).toBeTruthy();
    expect(readTimelineCreateReceipt).toHaveBeenCalledWith("project-dev-1", {
      expectedHeadRevisionId: "revision-1", timelineId: "main-cut", requestId: "persisted-timeline-1",
    });
    expect(firstClient.createTimeline).toHaveBeenCalledTimes(1);
    expect(recoveredClient.createTimeline).not.toHaveBeenCalled();
    expect(requestNumber).toBe(1);
    expect(window.sessionStorage.getItem(timelineCreateRecoveryKey())).toBeNull();
  });

  it("keeps a remounted timeline request fenced when its exact receipt remains UNKNOWN", async () => {
    const pendingRecord = {
      version: 1,
      scope: { tenantId: project.tenantId, workspaceId: project.workspaceId, ownerPrincipalId: project.ownerPrincipalId, projectId: project.projectId, principalId: "principal-a" },
      request: { expectedHeadRevisionId: initial.revisionId, timelineId: "main-cut", requestId: "timeline-unknown-after-reload" },
      dispatchState: "MAY_HAVE_BEEN_SENT",
    };
    window.sessionStorage.setItem(timelineCreateRecoveryKey(), JSON.stringify(pendingRecord));
    const readTimelineCreateReceipt = vi.fn(async (_projectId: string, request: {
      expectedHeadRevisionId: string; timelineId: string; requestId: string;
    }) => ({ outcome: "OUTCOME_UNKNOWN" as const, requestId: request.requestId }));
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project, currentRevision: initial, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => { throw new Error("UNKNOWN records must never be replayed"); }),
      editTimeline: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      readTimelineCreateReceipt,
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project, revision: initial, principalId: "principal-a",
      newRequestId: () => "must-not-generate",
    }));
    expect(await screen.findByText(/recovered timeline-create request timeline-unknown-after-reload/)).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Reconcile timeline outcome" }));
    expect(await screen.findByText(/The exact timeline-create receipt is not final. Outcome remains UNKNOWN; no retry was sent/)).toBeTruthy();
    expect(readTimelineCreateReceipt).toHaveBeenCalledWith("project-dev-1", {
      expectedHeadRevisionId: "revision-1", timelineId: "main-cut", requestId: "timeline-unknown-after-reload",
    });
    expect(client.createTimeline).not.toHaveBeenCalled();
    expect(window.sessionStorage.getItem(timelineCreateRecoveryKey())).toBe(JSON.stringify(pendingRecord));
  });

  it("fails closed on malformed or foreign-principal timeline recovery records", async () => {
    window.sessionStorage.setItem(timelineCreateRecoveryKey(), "{");
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project, currentRevision: initial, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      readTimelineCreateReceipt: vi.fn(async () => ({ outcome: "OUTCOME_UNKNOWN" as const, requestId: "anything" })),
    };
    const malformedRender = render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project, revision: initial, principalId: "principal-a",
    }));
    expect(await screen.findByText(/saved timeline-create record is malformed/)).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Reconcile timeline outcome" }));
    expect(await screen.findByText(/preserve this record for its original context/)).toBeTruthy();
    expect(client.readTimelineCreateReceipt).not.toHaveBeenCalled();
    expect(client.createTimeline).not.toHaveBeenCalled();
    expect(screen.getByRole("button", { name: "Create timeline" }).hasAttribute("disabled")).toBe(true);
    expect(window.sessionStorage.getItem(timelineCreateRecoveryKey())).toBe("{");
    malformedRender.unmount();

    window.sessionStorage.setItem(timelineCreateRecoveryKey(), JSON.stringify({
      version: 1,
      scope: { tenantId: project.tenantId, workspaceId: project.workspaceId, ownerPrincipalId: project.ownerPrincipalId, projectId: project.projectId, principalId: "principal-a" },
      request: { expectedHeadRevisionId: initial.revisionId, timelineId: "main-cut", requestId: "foreign-request" },
      dispatchState: "MAY_HAVE_BEEN_SENT",
    }));
    const foreignClient = { ...client, createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })) };
    const foreignRender = render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client: foreignClient, project, revision: initial, principalId: "principal-b",
    }));
    expect(await screen.findByText(/different verified principal or project scope/)).toBeTruthy();
    expect(foreignClient.createTimeline).not.toHaveBeenCalled();
    expect(foreignClient.readTimelineCreateReceipt).not.toHaveBeenCalled();
    expect(screen.getByRole("button", { name: "Create timeline" }).hasAttribute("disabled")).toBe(true);
    foreignRender.unmount();

    window.sessionStorage.setItem(timelineCreateRecoveryKey(), JSON.stringify({
      version: 1,
      scope: { tenantId: project.tenantId, workspaceId: project.workspaceId, ownerPrincipalId: project.ownerPrincipalId, projectId: "project-other", principalId: "principal-a" },
      request: { expectedHeadRevisionId: initial.revisionId, timelineId: "main-cut", requestId: "foreign-project-request" },
      dispatchState: "MAY_HAVE_BEEN_SENT",
    }));
    const projectForeignClient = { ...client, createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })) };
    const projectForeignRender = render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client: projectForeignClient, project, revision: initial, principalId: "principal-a",
    }));
    expect(await screen.findByText(/different verified principal or project scope/)).toBeTruthy();
    expect(projectForeignClient.createTimeline).not.toHaveBeenCalled();
    expect(projectForeignClient.readTimelineCreateReceipt).not.toHaveBeenCalled();
    projectForeignRender.unmount();
  });

  it("clears an unresolved create only after an authoritative pre-dispatch revision conflict", async () => {
    const competingRevision: DevProjectRevision = {
      ...initial, revisionId: "revision-competing", parentRevisionId: "revision-1",
    };
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({
        project: { ...project, headRevisionId: competingRevision.revisionId },
        currentRevision: competingRevision,
        scope: "DEV_ONLY" as const,
      })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => {
        throw new MediaDevProjectTimelineError("REVISION_CONFLICT", 409, "The base head is stale; no create was applied.");
      }),
      editTimeline: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project, revision: initial,
      principalId: "principal-a", newRequestId: () => "conflicted-timeline-request",
    }));
    fireEvent.change(screen.getByLabelText("Timeline ID"), { target: { value: "main-cut" } });
    fireEvent.click(screen.getByRole("button", { name: "Create timeline" }));
    expect(await screen.findByText(/REVISION_CONFLICT: Creating timeline main-cut was not applied/)).toBeTruthy();
    expect(client.createTimeline).toHaveBeenCalledTimes(1);
    expect(window.sessionStorage.getItem(timelineCreateRecoveryKey())).toBeNull();
  });

  it.each(["OUTCOME_UNKNOWN", "IDEMPOTENCY_CONFLICT"] as const)(
    "keeps a timeline create unresolved for an exact %s receipt without retrying", async (outcome) => {
      const readTimelineCreateReceipt = vi.fn(async (_projectId: string, request: {
        expectedHeadRevisionId: string; timelineId: string; requestId: string;
      }) => ({ outcome, requestId: request.requestId }));
      const client: DevProjectTimelineWorkspacePort = {
        getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
        getProject: vi.fn(async () => ({ project, currentRevision: initial, scope: "DEV_ONLY" as const })),
        getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
        createTimeline: vi.fn(async () => { throw new Error("create response lost"); }),
        editTimeline: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
        restoreRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
        readTimelineCreateReceipt,
      };
      render(React.createElement(MediaProductRenderer, {
        kind: "dev-project-timeline", client, project, revision: initial,
        principalId: "principal-a",
        newRequestId: () => "timeline-create-unknown",
      }));
      fireEvent.change(screen.getByLabelText("Timeline ID"), { target: { value: "main-cut" } });
      fireEvent.click(screen.getByRole("button", { name: "Create timeline" }));
      expect(await screen.findByText(/OUTCOME_UNKNOWN: the owner head could not confirm timeline main-cut/)).toBeTruthy();

      fireEvent.click(screen.getByRole("button", { name: "Reconcile timeline outcome" }));
      expect(await screen.findByText(/Outcome remains UNKNOWN; no retry was sent/)).toBeTruthy();
      expect(readTimelineCreateReceipt).toHaveBeenCalledTimes(1);
      expect(client.createTimeline).toHaveBeenCalledTimes(1);
      expect(screen.queryByRole("button", { name: "Retry after absence confirmed" })).toBeNull();
      expect(screen.getByRole("button", { name: "Create timeline" }).hasAttribute("disabled")).toBe(true);
    },
  );

  it("does not accept an APPLIED timeline receipt whose exact successor is non-empty", async () => {
    const nonEmptySuccessor: DevProjectRevision = {
      ...timelineRevision,
      revisionId: "revision-nonempty",
      timelines: [{
        ...timelineRevision.timelines[0]!,
        graph: { ...timelineRevision.timelines[0]!.graph, scenes: [{ sceneId: "unexpected", order: 0 }] },
      }],
    };
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({
        project: { ...project, headRevisionId: nonEmptySuccessor.revisionId },
        currentRevision: nonEmptySuccessor,
        scope: "DEV_ONLY" as const,
      })),
      getRevision: vi.fn(async () => ({ revision: nonEmptySuccessor, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => { throw new Error("create response lost"); }),
      editTimeline: vi.fn(async () => ({ revision: nonEmptySuccessor, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: nonEmptySuccessor, scope: "DEV_ONLY" as const })),
      readTimelineCreateReceipt: vi.fn(async (_projectId: string, request: {
        expectedHeadRevisionId: string; timelineId: string; requestId: string;
      }) => ({ outcome: "APPLIED" as const, requestId: request.requestId, revisionId: nonEmptySuccessor.revisionId })),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project, revision: initial, principalId: "principal-a",
      newRequestId: () => "timeline-create-unknown",
    }));
    fireEvent.change(screen.getByLabelText("Timeline ID"), { target: { value: "main-cut" } });
    fireEvent.click(screen.getByRole("button", { name: "Create timeline" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: the owner head could not confirm timeline main-cut/)).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "Reconcile timeline outcome" }));
    expect(await screen.findByText(/read-only timeline-create receipt could not be verified.*Outcome remains UNKNOWN; no retry was sent/)).toBeTruthy();
    expect(client.createTimeline).toHaveBeenCalledTimes(1);
    expect(screen.queryByRole("button", { name: "Retry after absence confirmed" })).toBeNull();
  });

  it("keeps timeline creation UNKNOWN when the read-only receipt is unavailable", async () => {
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project, currentRevision: initial, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => { throw new Error("create response lost"); }),
      editTimeline: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      readTimelineCreateReceipt: vi.fn(async () => { throw new Error("receipt route unavailable"); }),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project, revision: initial, principalId: "principal-a",
      newRequestId: () => "timeline-create-unknown",
    }));
    fireEvent.change(screen.getByLabelText("Timeline ID"), { target: { value: "main-cut" } });
    fireEvent.click(screen.getByRole("button", { name: "Create timeline" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: the owner head could not confirm timeline main-cut/)).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "Reconcile timeline outcome" }));
    expect(await screen.findByText(/read-only timeline-create receipt could not be verified.*Outcome remains UNKNOWN; no retry was sent/)).toBeTruthy();
    expect(client.createTimeline).toHaveBeenCalledTimes(1);
    expect(screen.queryByRole("button", { name: "Retry after absence confirmed" })).toBeNull();
  });

  it("preserves an unknown edit across same-principal HMR and resolves it with the exact read-only receipt", async () => {
    let requestNumber = 0;
    let head = timelineRevision;
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project: { ...project, headRevisionId: head.revisionId }, currentRevision: head, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async (_projectId, _timelineId, request) => {
        expect(request).toEqual({ expectedHeadRevisionId: timelineRevision.revisionId,
          edits: [{ type: "addScene", sceneId: "scene-01", order: 0 }], requestId: "timeline-command-1" });
        head = sceneRevision;
        throw new Error("response lost after commit");
      }),
      restoreRevision: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
    };
    const { rerender } = render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project: { ...project, headRevisionId: timelineRevision.revisionId },
      revision: timelineRevision, principalId: "principal-a", newRequestId: () => `timeline-command-${++requestNumber}`,
    }));
    fireEvent.change(screen.getByLabelText("New scene ID"), { target: { value: "scene-01" } });
    fireEvent.click(screen.getByRole("button", { name: "Add scene" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: addScene may have committed/)).toBeTruthy();

    const readEditReceipt = vi.fn(async (_projectId: string, _timelineId: string, request: {
      expectedHeadRevisionId: string; edits: readonly unknown[]; requestId: string;
    }) => ({ outcome: "APPLIED" as const, requestId: request.requestId, revisionId: sceneRevision.revisionId }));
    const replacementClient: DevProjectTimelineWorkspacePort = {
      ...client,
      getProject: vi.fn(async () => ({ project: { ...project, headRevisionId: sceneRevision.revisionId }, currentRevision: sceneRevision, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async (_projectId, revisionId) => ({ revision: revisionId === sceneRevision.revisionId ? sceneRevision : timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async () => { throw new Error("exact receipt reconciliation must not resend the edit"); }),
      readEditReceipt,
    };
    rerender(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client: replacementClient,
      project: { ...project, headRevisionId: sceneRevision.revisionId }, revision: sceneRevision,
      principalId: "principal-a", newRequestId: () => `timeline-command-${++requestNumber}`,
    }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: addScene may have committed/)).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Reconcile timeline outcome" }));
    expect(await screen.findByText(/Exact receipt confirms request timeline-command-1 applied in revision revision-3/)).toBeTruthy();
    expect(readEditReceipt).toHaveBeenCalledWith("project-dev-1", "main-cut", {
      expectedHeadRevisionId: "revision-2", edits: [{ type: "addScene", sceneId: "scene-01", order: 0 }], requestId: "timeline-command-1",
    });
    expect(client.editTimeline).toHaveBeenCalledTimes(1);
    expect(replacementClient.editTimeline).not.toHaveBeenCalled();
    expect(requestNumber).toBe(1);
  });

  it("fences an unresolved timeline create across principal changes", async () => {
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project, currentRevision: initial, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => { throw new Error("response lost"); }),
      editTimeline: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
    };
    const { rerender } = render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project, revision: initial, principalId: "principal-a",
      newRequestId: () => "timeline-create-unknown",
    }));
    fireEvent.change(screen.getByLabelText("Timeline ID"), { target: { value: "main-cut" } });
    fireEvent.click(screen.getByRole("button", { name: "Create timeline" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: the owner head could not confirm timeline main-cut/)).toBeTruthy();

    rerender(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client: { ...client }, project, revision: initial, principalId: "principal-b",
    }));
    expect(await screen.findByText(/different verified principal or project scope/)).toBeTruthy();
    expect(screen.getByRole("button", { name: "Reconcile timeline outcome" })).toBeTruthy();
    expect((screen.getByLabelText("Timeline ID") as HTMLInputElement).value).toBe("");
    expect(client.createTimeline).toHaveBeenCalledTimes(1);
  });

  it("refuses mutations when the host-projected revision is not the project head", () => {
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project, currentRevision: initial, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
    };
    render(React.createElement(MediaProductRenderer, { kind: "dev-project-timeline", client, project, revision: timelineRevision }));
    expect(screen.getByText(/Project and revision identities do not match/)).toBeTruthy();
    expect(screen.getByRole("button", { name: "Create timeline" }).hasAttribute("disabled")).toBe(true);
    expect(client.createTimeline).not.toHaveBeenCalled();
  });

  it.each([
    ["tenant", { ...project, tenantId: "tenant-other", headRevisionId: timelineRevision.revisionId }, { ...timelineRevision, tenantId: "tenant-other" }],
    ["project", { ...project, projectId: "project-other", headRevisionId: timelineRevision.revisionId }, { ...timelineRevision, projectId: "project-other" }],
    ["workspace", { ...project, workspaceId: "workspace-other", headRevisionId: timelineRevision.revisionId }, timelineRevision],
    ["owner", { ...project, ownerPrincipalId: "owner-other", headRevisionId: timelineRevision.revisionId }, timelineRevision],
    ["head", { ...project, headRevisionId: "revision-1" }, timelineRevision],
  ] as const)("keeps a mutation outcome unresolved when the readback has a mismatched %s", async (_label, currentProject, currentRevision) => {
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project: currentProject, currentRevision, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
    };
    render(React.createElement(MediaProductRenderer, { kind: "dev-project-timeline", client, project, revision: initial, principalId: "principal-a" }));
    fireEvent.change(screen.getByLabelText("Timeline ID"), { target: { value: "main-cut" } });
    fireEvent.click(screen.getByRole("button", { name: "Create timeline" }));

    expect(await screen.findByText(/OUTCOME_UNKNOWN: the owner head could not confirm timeline main-cut/)).toBeTruthy();
    expect(client.createTimeline).toHaveBeenCalledTimes(1);
    expect(screen.getByRole("button", { name: "Create timeline" }).hasAttribute("disabled")).toBe(true);

    fireEvent.click(screen.getByRole("button", { name: "Reconcile timeline outcome" }));
    expect(await screen.findByText(/current project head is unavailable and no exact timeline-create receipt contract exists/)).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Retry after absence confirmed" })).toBeNull();
    expect(screen.getByRole("button", { name: "Create timeline" }).hasAttribute("disabled")).toBe(true);
    expect(screen.getByLabelText("Project head revision").textContent).toBe("revision-1");
    expect(client.createTimeline).toHaveBeenCalledTimes(1);
  });

  it("clears exact revision observations and drafts when switching project scope", async () => {
    const otherProject: DevProject = { ...project, tenantId: "tenant-other", projectId: "project-other", headRevisionId: "other-revision-1" };
    const otherRevision: DevProjectRevision = { tenantId: otherProject.tenantId, projectId: otherProject.projectId, revisionId: "other-revision-1", parentRevisionId: null, timelines: [] };
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project: otherProject, currentRevision: otherRevision, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async (_projectId, revisionId) => ({ revision: revisionId === initial.revisionId ? initial : otherRevision, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
    };
    const { rerender } = render(React.createElement(MediaProductRenderer, { kind: "dev-project-timeline", client, project, revision: initial }));
    fireEvent.change(screen.getByLabelText("Timeline ID"), { target: { value: "old-draft" } });
    fireEvent.change(screen.getByLabelText("Exact revision ID"), { target: { value: "revision-1" } });
    fireEvent.click(screen.getByRole("button", { name: "Read exact revision" }));
    expect(await screen.findByText("Immutable revision readback")).toBeTruthy();
    rerender(React.createElement(MediaProductRenderer, { kind: "dev-project-timeline", client, project: otherProject, revision: otherRevision }));
    expect(screen.queryByText("Immutable revision readback")).toBeNull();
    expect((screen.getByLabelText("Timeline ID") as HTMLInputElement).value).toBe("");
    expect((screen.getByLabelText("Exact revision ID") as HTMLInputElement).value).toBe("");
    expect(screen.getByRole("button", { name: "Restore as new project head" }).hasAttribute("disabled")).toBe(true);
  });

  it.each(["divergent-content", "missing-effect"] as const)(
    "does not claim an edit when the immutable successor has %s", async (scenario) => {
      const emptySuccessor: DevProjectRevision = { ...sceneRevision, timelines: timelineRevision.timelines };
      const response = scenario === "divergent-content" ? sceneRevision : emptySuccessor;
      const client: DevProjectTimelineWorkspacePort = {
        getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
        getProject: vi.fn(async () => ({ project: { ...project, headRevisionId: sceneRevision.revisionId },
          currentRevision: emptySuccessor, scope: "DEV_ONLY" as const })),
        getRevision: vi.fn(async () => ({ revision: emptySuccessor, scope: "DEV_ONLY" as const })),
        createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
        editTimeline: vi.fn(async () => ({ revision: response, scope: "DEV_ONLY" as const })),
        restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
      };
      render(React.createElement(MediaProductRenderer, { kind: "dev-project-timeline", client,
        project: { ...project, headRevisionId: timelineRevision.revisionId }, revision: timelineRevision }));
      fireEvent.change(screen.getByLabelText("New scene ID"), { target: { value: "scene-01" } });
      fireEvent.click(screen.getByRole("button", { name: "Add scene" }));
      expect(await screen.findByText(/OUTCOME_UNKNOWN: addScene may have committed/)).toBeTruthy();
      expect(screen.queryByText(/Committed and reopened addScene/)).toBeNull();
      expect(client.editTimeline).toHaveBeenCalledTimes(1);
    },
  );

  it("confirms an ambiguous edit by replaying its exact request identity", async () => {
    let head = timelineRevision;
    let attempts = 0;
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project: { ...project, headRevisionId: head.revisionId }, currentRevision: head, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async (_projectId, _timelineId, request) => {
        attempts += 1;
        expect(request).toEqual({ expectedHeadRevisionId: "revision-2", edits: [{ type: "addScene", sceneId: "scene-01", order: 0 }], requestId: "timeline-command-1" });
        if (attempts === 1) {
          head = sceneRevision;
          throw new Error("response lost after commit");
        }
        return { revision: sceneRevision, scope: "DEV_ONLY" as const };
      }),
      restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project: { ...project, headRevisionId: timelineRevision.revisionId },
      revision: timelineRevision, newRequestId: () => "timeline-command-1",
    }));
    fireEvent.change(screen.getByLabelText("New scene ID"), { target: { value: "scene-01" } });
    fireEvent.click(screen.getByRole("button", { name: "Add scene" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: addScene may have committed/)).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "Reconcile timeline outcome" }));
    expect(await screen.findByText(/Graph edit outcome reconciled: addScene is present in owner head revision-3/)).toBeTruthy();
    expect(client.editTimeline).toHaveBeenCalledTimes(2);
    expect(screen.getByLabelText("Project head revision").textContent).toBe("revision-3");
  });

  it("does not attribute the same direct-successor graph effect to another request", async () => {
    let head = timelineRevision;
    let attempts = 0;
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project: { ...project, headRevisionId: head.revisionId }, currentRevision: head, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async (_projectId, _timelineId, request) => {
        attempts += 1;
        expect(request.requestId).toBe("timeline-command-1");
        if (attempts === 1) {
          head = sceneRevision; // Same graph effect, committed under another request identity.
          throw new Error("response lost before this command committed");
        }
        throw new MediaDevProjectTimelineError("REVISION_CONFLICT", 409, "No receipt exists for this request at the advanced head.");
      }),
      restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project: { ...project, headRevisionId: timelineRevision.revisionId },
      revision: timelineRevision, newRequestId: () => "timeline-command-1",
    }));
    fireEvent.change(screen.getByLabelText("New scene ID"), { target: { value: "scene-01" } });
    fireEvent.click(screen.getByRole("button", { name: "Add scene" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: addScene may have committed/)).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "Reconcile timeline outcome" }));
    expect(await screen.findByText(/matching graph effect is visible, but the exact request replay did not confirm it/)).toBeTruthy();
    expect(screen.queryByText(/Graph edit outcome reconciled/)).toBeNull();
    expect(client.editTimeline).toHaveBeenCalledTimes(2);
    expect(screen.queryByRole("button", { name: "Retry after absence confirmed" })).toBeNull();
  });

  it("retries the same graph edit only after a project-head read confirms it is absent", async () => {
    let head = timelineRevision;
    let attempts = 0;
    let requestNumber = 0;
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project: { ...project, headRevisionId: head.revisionId }, currentRevision: head, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async (_projectId, _timelineId, request) => {
        attempts += 1;
        expect(request.expectedHeadRevisionId).toBe("revision-2");
        expect(request.edits).toEqual([{ type: "addScene", sceneId: "scene-01", order: 0 }]);
        expect(request.requestId).toBe("timeline-command-1");
        if (attempts === 1) throw new Error("response lost");
        head = sceneRevision;
        return { revision: sceneRevision, scope: "DEV_ONLY" as const };
      }),
      restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project: { ...project, headRevisionId: "revision-2" }, revision: timelineRevision,
      newRequestId: () => `timeline-command-${++requestNumber}`,
    }));
    fireEvent.change(screen.getByLabelText("New scene ID"), { target: { value: "scene-01" } });
    fireEvent.click(screen.getByRole("button", { name: "Add scene" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: addScene may have committed/)).toBeTruthy();
    expect(screen.getByRole("button", { name: "Add scene" }).hasAttribute("disabled")).toBe(true);
    fireEvent.click(screen.getByRole("button", { name: "Reconcile timeline outcome" }));
    expect(await screen.findByText(/Owner head confirms this graph edit is absent/)).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Retry after absence confirmed" }));
    expect(await screen.findByText(/Committed and reopened addScene in revision revision-3/)).toBeTruthy();
    expect(attempts).toBe(2);
    expect(screen.getAllByText("scene-01").length).toBeGreaterThan(0);
    expect(screen.getByLabelText("Project head revision").textContent).toBe("revision-3");
    expect(screen.getByLabelText("Displayed project revision").textContent).toBe("revision-3");
  });

  it("refreshes a typed revision conflict, shows the exact diff, and waits for a new explicit edit", async () => {
    const conflictHead: DevProjectRevision = {
      ...timelineRevision, revisionId: "revision-3", parentRevisionId: "revision-2", timelines: [
        { ...timelineRevision.timelines[0]!, semanticVersionId: "timeline-version-concurrent", graph: {
          ...timelineRevision.timelines[0]!.graph, scenes: [{ sceneId: "scene-concurrent", order: 1 }],
        } },
      ],
    };
    const committedHead: DevProjectRevision = {
      ...conflictHead, revisionId: "revision-4", parentRevisionId: conflictHead.revisionId, timelines: [
        { ...conflictHead.timelines[0]!, semanticVersionId: "timeline-version-after-review", graph: {
          ...conflictHead.timelines[0]!.graph, scenes: [
            { sceneId: "scene-concurrent", order: 1 }, { sceneId: "scene-01", order: 0 },
          ],
        } },
      ],
    };
    let head = conflictHead;
    let attempts = 0;
    let requestNumber = 0;
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({
        project: { ...project, headRevisionId: head.revisionId }, currentRevision: head, scope: "DEV_ONLY" as const,
      })),
      getRevision: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async (_projectId, _timelineId, request) => {
        attempts += 1;
        if (attempts === 1) {
          expect(request.expectedHeadRevisionId).toBe(timelineRevision.revisionId);
          expect(request.requestId).toBe("timeline-command-1");
          throw new MediaDevProjectTimelineError("REVISION_CONFLICT", 409, "Project head changed.");
        }
        expect(request.expectedHeadRevisionId).toBe(conflictHead.revisionId);
        expect(request.requestId).toBe("timeline-command-2");
        expect(request.edits).toEqual([{ type: "addScene", sceneId: "scene-01", order: 0 }]);
        head = committedHead;
        return { revision: committedHead, scope: "DEV_ONLY" as const };
      }),
      restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project: { ...project, headRevisionId: timelineRevision.revisionId }, revision: timelineRevision,
      newRequestId: () => `timeline-command-${++requestNumber}`,
    }));
    fireEvent.change(screen.getByLabelText("New scene ID"), { target: { value: "scene-01" } });
    fireEvent.click(screen.getByRole("button", { name: "Add scene" }));

    expect(await screen.findByText(/REVISION_CONFLICT: addScene was not applied/)).toBeTruthy();
    expect(screen.getByText(/review the revision changes below before explicitly submitting a new command/)).toBeTruthy();
    expect(screen.getByLabelText("Project head revision").textContent).toBe(conflictHead.revisionId);
    expect(screen.getByLabelText("Displayed project revision").textContent).toBe(conflictHead.revisionId);
    expect(screen.getAllByText("scene-concurrent").length).toBeGreaterThan(0);
    expect(await screen.findByRole("heading", { name: "Exact revision comparison" })).toBeTruthy();
    expect(screen.getByRole("list", { name: "Timeline graph changes" }).textContent).toContain("added scene scene-concurrent");
    expect(client.editTimeline).toHaveBeenCalledTimes(1);
    expect(client.getProject).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole("button", { name: "Add scene" }));
    expect(await screen.findByText(/Committed and reopened addScene in revision revision-4/)).toBeTruthy();
    expect(client.editTimeline).toHaveBeenCalledTimes(2);
    expect(client.getProject).toHaveBeenCalledTimes(2);
    expect(screen.getByLabelText("Project head revision").textContent).toBe(committedHead.revisionId);
  });

  it("does not reconcile an identical old graph as a committed restore without a successor head", async () => {
    let requestNumber = 0;
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project, currentRevision: initial, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => { throw new Error("response lost before project head advanced"); }),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project, revision: initial,
      newRequestId: () => `restore-unchanged-request-${++requestNumber}`,
    }));
    fireEvent.change(screen.getByLabelText("Exact revision ID"), { target: { value: "revision-1" } });
    fireEvent.click(screen.getByRole("button", { name: "Read exact revision" }));
    expect(await screen.findByText("Immutable revision readback")).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Restore as new project head" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: restore is still unresolved/)).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Reconcile by replaying exact restore request" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: restore is still unresolved.*Reconcile by replaying the exact same restore request/)).toBeTruthy();
    expect(client.restoreRevision).toHaveBeenCalledTimes(2);
    expect(client.restoreRevision).toHaveBeenNthCalledWith(1, project.projectId, {
      expectedHeadRevisionId: initial.revisionId,
      targetRevisionId: initial.revisionId,
      requestId: "restore-unchanged-request-1",
    });
    expect(client.restoreRevision).toHaveBeenNthCalledWith(2, project.projectId, {
      expectedHeadRevisionId: initial.revisionId,
      targetRevisionId: initial.revisionId,
      requestId: "restore-unchanged-request-1",
    });
    expect(screen.getByRole("button", { name: "Reconcile by replaying exact restore request" })).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Retry after absence confirmed" })).toBeNull();
    expect(screen.queryByText(/Restore outcome reconciled/)).toBeNull();
  });

  it("does not reconcile a same-graph sibling revision as the pending restore successor", async () => {
    const baseHead: DevProjectRevision = { ...initial, revisionId: "revision-2", parentRevisionId: initial.revisionId };
    const siblingHead: DevProjectRevision = { ...initial, revisionId: "revision-3", parentRevisionId: initial.revisionId };
    const scopedProject: DevProject = { ...project, headRevisionId: baseHead.revisionId };
    let head = baseHead;
    let restoreCalls = 0;
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project: { ...scopedProject, headRevisionId: head.revisionId }, currentRevision: head, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => {
        restoreCalls += 1;
        if (restoreCalls === 1) {
          head = siblingHead;
          throw new MediaDevProjectTimelineError("OUTCOME_UNKNOWN", 0, "restore response lost");
        }
        throw new MediaDevProjectTimelineError("REVISION_CONFLICT", 409, "expected head changed");
      }),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project: scopedProject, revision: baseHead,
      newRequestId: () => "restore-sibling-request-1",
    }));
    fireEvent.change(screen.getByLabelText("Exact revision ID"), { target: { value: initial.revisionId } });
    fireEvent.click(screen.getByRole("button", { name: "Read exact revision" }));
    expect(await screen.findByText("Immutable revision readback")).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Restore as new project head" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: restore is still unresolved/)).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Reconcile by replaying exact restore request" }));
    expect(await screen.findByText(/REVISION_CONFLICT: Restore was not applied\. The current owner head is revision-3/)).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Reconcile by replaying exact restore request" })).toBeNull();
    expect(screen.queryByRole("button", { name: "Retry after absence confirmed" })).toBeNull();
    expect(screen.queryByText(/Restore outcome reconciled/)).toBeNull();
    expect(screen.getByLabelText("Project head revision").textContent).toBe(siblingHead.revisionId);
    expect(restoreCalls).toBe(2);
    expect(client.restoreRevision).toHaveBeenCalledWith(scopedProject.projectId, {
      expectedHeadRevisionId: baseHead.revisionId,
      targetRevisionId: initial.revisionId,
      requestId: "restore-sibling-request-1",
    });
    expect(client.restoreRevision).toHaveBeenNthCalledWith(1, scopedProject.projectId, {
      expectedHeadRevisionId: baseHead.revisionId,
      targetRevisionId: initial.revisionId,
      requestId: "restore-sibling-request-1",
    });
    expect(client.restoreRevision).toHaveBeenNthCalledWith(2, scopedProject.projectId, {
      expectedHeadRevisionId: baseHead.revisionId,
      targetRevisionId: initial.revisionId,
      requestId: "restore-sibling-request-1",
    });
  });

  it("reads an exact owner artifact before putting a clip, rejects removal of its track, then removes the clip", async () => {
    let head = trackedRevision;
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async (projectId, artifactId) => {
        expect(projectId).toBe(project.projectId);
        expect(artifactId).toBe(sourceArtifact.artifactId);
        return sourceArtifact;
      }),
      getProject: vi.fn(async () => ({
        project: { ...project, headRevisionId: head.revisionId }, currentRevision: head, scope: "DEV_ONLY" as const,
      })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async (_projectId, timelineId, request) => {
        expect(timelineId).toBe("main-cut");
        expect(request.expectedHeadRevisionId).toBe(head.revisionId);
        if (request.edits[0]?.type === "putClip") {
          expect(request.edits).toEqual([{ type: "putClip", clip: exactClip }]);
          head = clipRevision;
          return { revision: clipRevision, scope: "DEV_ONLY" as const };
        }
        if (request.edits[0]?.type === "removeClip") {
          expect(request.edits).toEqual([{ type: "removeClip", clipId: exactClip.clipId }]);
          head = clipRemovedRevision;
          return { revision: clipRemovedRevision, scope: "DEV_ONLY" as const };
        }
        throw new Error(`Unexpected timeline edit: ${request.edits[0]?.type}`);
      }),
      restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
    };
    let requestNumber = 0;
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project: { ...project, headRevisionId: trackedRevision.revisionId }, revision: trackedRevision,
      newRequestId: () => `timeline-command-${++requestNumber}`,
    }));

    expect(screen.getByRole("button", { name: "Add or update clip reference" }).hasAttribute("disabled")).toBe(true);
    fireEvent.change(screen.getByLabelText("Source artifact ID to inspect"), { target: { value: sourceArtifact.artifactId } });
    fireEvent.click(screen.getByRole("button", { name: "Read source artifact" }));
    expect(await screen.findByLabelText("Inspected source artifact")).toBeTruthy();
    expect(screen.getByLabelText("Inspected source artifact").textContent).toContain(sourceArtifact.artifactVersionId);
    expect(screen.getByLabelText("Inspected source artifact").textContent).toContain(sourceSha256);
    expect(screen.getByLabelText("Inspected source artifact").textContent).toContain(sourceArtifact.observedAt);
    expect(sourceArtifact.artifactVersionId).not.toBe(`sha256:${sourceArtifact.sha256}`);
    expect(client.getProjectSourceArtifact).toHaveBeenCalledTimes(1);
    expect(client.getProjectSourceArtifact).toHaveBeenCalledWith(project.projectId, sourceArtifact.artifactId);
    expect(client.editTimeline).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText("Clip ID"), { target: { value: exactClip.clipId } });
    fireEvent.change(screen.getByLabelText("Source out ticks"), { target: { value: exactClip.sourceOut.ticks } });
    fireEvent.change(screen.getByLabelText("Source rate numerator"), { target: { value: exactClip.sourceIn.rateNumerator } });
    fireEvent.change(screen.getByLabelText("Story duration ticks"), { target: { value: exactClip.storyDuration.ticks } });
    fireEvent.change(screen.getByLabelText("Story rate numerator"), { target: { value: exactClip.storyStart.rateNumerator } });
    fireEvent.click(screen.getByRole("button", { name: "Add or update clip reference" }));

    expect(await screen.findByText(/Committed and reopened putClip in revision revision-5/)).toBeTruthy();
    expect(client.editTimeline).toHaveBeenCalledTimes(1);
    expect(client.editTimeline).toHaveBeenLastCalledWith(project.projectId, "main-cut", {
      expectedHeadRevisionId: trackedRevision.revisionId,
      edits: [{ type: "putClip", clip: exactClip }],
      requestId: "timeline-command-1",
    });
    expect(screen.getByLabelText("Project head revision").textContent).toBe(clipRevision.revisionId);
    expect(screen.getByLabelText("Displayed project revision").textContent).toBe(clipRevision.revisionId);
    expect(JSON.parse(screen.getByLabelText("Latest timeline revision JSON").textContent ?? "{}").revision.timelines[0].graph.clips).toEqual([exactClip]);

    fireEvent.click(screen.getByRole("button", { name: "Remove track" }));
    expect(screen.getByText("Track ID video-01 still owns clips. Remove its clips before removing the track; no mutation was sent.")).toBeTruthy();
    expect(client.editTimeline).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole("button", { name: "Remove clip" }));
    expect(await screen.findByText(/Committed and reopened removeClip in revision revision-6/)).toBeTruthy();
    expect(client.editTimeline).toHaveBeenCalledTimes(2);
    expect(client.editTimeline).toHaveBeenLastCalledWith(project.projectId, "main-cut", {
      expectedHeadRevisionId: clipRevision.revisionId,
      edits: [{ type: "removeClip", clipId: exactClip.clipId }],
      requestId: "timeline-command-2",
    });
    expect(screen.getByLabelText("Project head revision").textContent).toBe(clipRemovedRevision.revisionId);
    expect(screen.getByLabelText("Displayed project revision").textContent).toBe(clipRemovedRevision.revisionId);
    expect(screen.getByText("No clips in this timeline yet.")).toBeTruthy();
  });

  it("recovers a failed project-head reopen with a read only and never offers a mutation retry", async () => {
    let reads = 0;
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => {
        reads += 1;
        if (reads === 1) throw new Error("head read unavailable");
        return { project, currentRevision: initial, scope: "DEV_ONLY" as const };
      }),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
    };
    render(React.createElement(MediaProductRenderer, { kind: "dev-project-timeline", client, project, revision: initial }));

    fireEvent.click(screen.getByRole("button", { name: "Reopen current project" }));
    expect(await screen.findByText(/Project head is unavailable or has a mismatched identity/)).toBeTruthy();
    expect(screen.getByRole("button", { name: "Read current project head" })).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Retry after absence confirmed" })).toBeNull();

    fireEvent.click(screen.getByRole("button", { name: "Read current project head" }));
    expect(await screen.findByText(`Reopened project ${project.projectId} at head ${initial.revisionId}.`)).toBeTruthy();
    expect(screen.getByLabelText("Project head revision").textContent).toBe(initial.revisionId);
    expect(screen.getByLabelText("Displayed project revision").textContent).toBe(initial.revisionId);
    expect(client.getProject).toHaveBeenCalledTimes(2);
    expect(client.createTimeline).not.toHaveBeenCalled();
    expect(client.editTimeline).not.toHaveBeenCalled();
    expect(client.restoreRevision).not.toHaveBeenCalled();
  });

  it("reconciles an initially mismatched project/revision pair without treating it as a pending timeline create", async () => {
    const mismatchedProject = { ...project, headRevisionId: "stale-head" };
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project, currentRevision: initial, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
    };
    render(React.createElement(MediaProductRenderer, { kind: "dev-project-timeline", client, project: mismatchedProject, revision: initial }));

    expect(screen.getByText(/Project and revision identities do not match/)).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Read current project head" }));
    expect(await screen.findByText(`Reopened project ${project.projectId} at head ${initial.revisionId}.`)).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Retry after absence confirmed" })).toBeNull();
    expect(client.getProject).toHaveBeenCalledTimes(1);
    expect(client.createTimeline).not.toHaveBeenCalled();
    expect(client.editTimeline).not.toHaveBeenCalled();
    expect(client.restoreRevision).not.toHaveBeenCalled();
  });

  it("compares an exact historical revision with the displayed head without issuing a mutation", async () => {
    const currentProject = { ...project, headRevisionId: clipRevision.revisionId };
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project: currentProject, currentRevision: clipRevision, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: sceneRevision, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async () => ({ revision: clipRevision, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project: currentProject, revision: clipRevision,
    }));
    fireEvent.change(screen.getByLabelText("Exact revision ID"), { target: { value: sceneRevision.revisionId } });
    fireEvent.click(screen.getByRole("button", { name: "Read exact revision" }));
    expect(await screen.findByText(/Read exact revision revision-3/)).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Compare with displayed revision" }));
    expect(await screen.findByRole("heading", { name: "Exact revision comparison" })).toBeTruthy();
    expect(screen.getAllByText("revision-3", { selector: "code" }).length).toBeGreaterThan(0);
    expect(screen.getAllByText("revision-5", { selector: "code" }).length).toBeGreaterThan(0);
    const changes = screen.getByRole("list", { name: "Timeline graph changes" }).textContent ?? "";
    expect(changes).toContain("added track");
    expect(changes).toContain("added clip");
    expect(screen.getByText(/does not evaluate source rights, clock mapping, overlap behavior, or rendered output/)).toBeTruthy();
    expect(client.getRevision).toHaveBeenCalledTimes(1);
    expect(client.createTimeline).not.toHaveBeenCalled();
    expect(client.editTimeline).not.toHaveBeenCalled();
    expect(client.restoreRevision).not.toHaveBeenCalled();
  });

  it("refuses to compare an exact revision returned for another project scope", async () => {
    const foreignRevision: DevProjectRevision = { ...sceneRevision, tenantId: "tenant-other" };
    const currentProject = { ...project, headRevisionId: clipRevision.revisionId };
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({ project: currentProject, currentRevision: clipRevision, scope: "DEV_ONLY" as const })),
      getRevision: vi.fn(async () => ({ revision: foreignRevision, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      editTimeline: vi.fn(async () => ({ revision: clipRevision, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project: currentProject, revision: clipRevision,
    }));
    fireEvent.change(screen.getByLabelText("Exact revision ID"), { target: { value: sceneRevision.revisionId } });
    fireEvent.click(screen.getByRole("button", { name: "Read exact revision" }));
    expect(await screen.findByText(/unavailable or could not be verified/)).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Compare with displayed revision" })).toBeNull();
    expect(screen.queryByRole("heading", { name: "Exact revision comparison" })).toBeNull();
  });

  it("keeps a same-effect timeline create UNKNOWN because no exact create receipt exists", async () => {
    const competingRevision: DevProjectRevision = {
      ...timelineRevision, revisionId: "revision-concurrent", parentRevisionId: initial.revisionId,
    };
    let head = initial;
    let attempts = 0;
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(async () => sourceArtifact),
      getProject: vi.fn(async () => ({
        project: { ...project, headRevisionId: head.revisionId },
        currentRevision: head,
        scope: "DEV_ONLY" as const,
      })),
      getRevision: vi.fn(async () => ({ revision: initial, scope: "DEV_ONLY" as const })),
      createTimeline: vi.fn(async (_projectId, request) => {
        attempts += 1;
        expect(request).toEqual({ expectedHeadRevisionId: initial.revisionId, timelineId: "main-cut", requestId: "timeline-command-1" });
        if (attempts === 1) {
          head = competingRevision;
          throw new Error("response lost before this request committed");
        }
        throw new MediaDevProjectTimelineError("REVISION_CONFLICT", 409, "No receipt exists for this request at the advanced head.");
      }),
      editTimeline: vi.fn(async () => ({ revision: timelineRevision, scope: "DEV_ONLY" as const })),
      restoreRevision: vi.fn(async () => ({ revision: restoredRevision, scope: "DEV_ONLY" as const })),
    };
    render(React.createElement(MediaProductRenderer, {
      kind: "dev-project-timeline", client, project, revision: initial, principalId: "principal-a",
      newRequestId: () => "timeline-command-1",
    }));
    fireEvent.change(screen.getByLabelText("Timeline ID"), { target: { value: "main-cut" } });
    fireEvent.click(screen.getByRole("button", { name: "Create timeline" }));
    expect(await screen.findByText(/OUTCOME_UNKNOWN: the owner head could not confirm timeline main-cut/)).toBeTruthy();

    fireEvent.click(screen.getByRole("button", { name: "Reconcile timeline outcome" }));
    expect(await screen.findByText(/Timeline main-cut is visible in owner head revision-concurrent, but this host has no exact timeline-create receipt contract/)).toBeTruthy();
    expect(screen.queryByText(/Timeline outcome reconciled/)).toBeNull();
    expect(client.createTimeline).toHaveBeenCalledTimes(1);
    expect(screen.queryByRole("button", { name: "Retry after absence confirmed" })).toBeNull();
  });
});
