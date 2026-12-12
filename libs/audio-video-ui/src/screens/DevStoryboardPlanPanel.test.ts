// @vitest-environment jsdom
import React from "react";
import { fireEvent, render, screen, within } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import type {
  DevProject,
  DevProjectRevision,
  DevStoryboardPlanAcknowledged,
  SaveDevStoryboardPlanRequest,
} from "@audio-video/client/dev-project-timeline";
import { DevStoryboardPlanPanel } from "./DevStoryboardPlanPanel";

const project: DevProject = {
  tenantId: "tenant-owner", projectId: "project-owner", workspaceId: "workspace-owner",
  ownerPrincipalId: "principal-owner", title: "Owner edit", headRevisionId: "revision-7",
};
const revision: DevProjectRevision = {
  tenantId: project.tenantId, projectId: project.projectId, revisionId: "revision-7", parentRevisionId: "revision-6",
  timelines: [{ semanticVersionId: "timeline-v7", graph: { timelineId: "main", scenes: [], tracks: [], clips: [] } }],
};
const planRef = { objectType: "media.domain.scene-plan", identity: {
  tenantId: project.tenantId, projectId: project.projectId, scenePlanId: "plan-main", semanticVersion: "v1",
} } as const;
const projectRevisionRef = { objectType: "media.domain.project-revision", identity: {
  tenantId: project.tenantId, projectId: project.projectId, revisionId: revision.revisionId,
} } as const;
const timelineRef = { objectType: "media.domain.timeline", identity: {
  tenantId: project.tenantId, projectId: project.projectId, timelineId: "main", semanticVersionId: "timeline-v7",
} } as const;
const sceneRef = { objectType: "media.domain.scene-graph", identity: {
  tenantId: project.tenantId, projectId: project.projectId, sceneGraphId: "scene-graph-1", semanticVersion: "v1",
} } as const;
const sourceRef = { objectType: "media.domain.artifact-version", identity: {
  tenantId: project.tenantId, artifactId: "owner-source-1", versionId: "version-source-1",
} } as const;
const time = (ticks: string) => ({ clockKind: "story", clockId: "story-main", streamId: "stream-main",
  originRef: "origin-owner", ticks, secondsPerTick: { numerator: "1", denominator: "24" } });
const interval = { start: time("0"), end: time("24") };
const authored = {
  storyTimebase: { clockKind: "story", clockId: "story-main", streamId: "stream-main", originRef: "origin-owner",
    secondsPerTick: { numerator: "1", denominator: "24" }, originTicks: "0", unit: "tick" },
  brief: { briefId: "brief-1", semanticVersion: "v1", purpose: "storyboard", narrative: "A short owner story.", exactReferences: [sourceRef] },
  scenes: [{ sceneId: "scene-1", order: 0, intent: "Open", sourceVersionRefs: [sourceRef], interval,
    continuity: "needs-review", shots: [{ shotId: "shot-1", order: 0, intent: "Establish", sourceVersionRefs: [sourceRef], interval }] }],
  transitionSpecs: [],
};

function acknowledged(request: SaveDevStoryboardPlanRequest): DevStoryboardPlanAcknowledged {
  return {
    operationRef: "media.operation.action.save-storyboard-revision",
    actionRef: "media.action.save-storyboard-revision", outcome: "ACKNOWLEDGED", requestId: request.requestId,
    targetRefs: [request.scenePlanRef],
    ownerReceipt: { operationRef: "media.operation.action.save-storyboard-revision",
      actionRef: "media.action.save-storyboard-revision", requestId: request.requestId,
      targetDigest: `sha256:${"a".repeat(64)}`, acceptedAt: "2026-12-12T12:00:00Z",
      receiptDigest: `sha256:${"b".repeat(64)}`, storeReceiptRef: "storyboard-edition-receipt-1" },
    persistedEdition: { scenePlanRef: request.scenePlanRef, projectRevisionRef,
      storyTimebase: authored.storyTimebase, brief: authored.brief, scenes: authored.scenes,
      transitionSpecs: [], state: "PERSISTED_DRAFT" },
    boundRefs: { projectRevisionRef, timelineRef, orderedSceneRefs: [sceneRef] },
    observedAt: "2026-12-12T12:00:01Z",
  };
}

function fillForm(): void {
  fireEvent.change(screen.getByLabelText("ScenePlan ID"), { target: { value: "plan-main" } });
  fireEvent.change(screen.getByLabelText("New semantic version"), { target: { value: "v1" } });
  fireEvent.click(screen.getByLabelText("Advanced JSON"));
  fireEvent.change(screen.getByLabelText("Exact ordered SceneGraph references (JSON array)"), {
    target: { value: JSON.stringify([sceneRef]) },
  });
  fireEvent.change(screen.getByLabelText("Versioned brief, scenes, shots, and transitions (JSON)"), {
    target: { value: JSON.stringify(authored) },
  });
  fireEvent.click(screen.getByLabelText(/I confirm this exact ScenePlan target/));
}

function fillSourceGroup(label: string): void {
  const group = within(screen.getByRole("group", { name: label }));
  fireEvent.change(group.getByLabelText("Artifact ID 1"), { target: { value: "owner-source-1" } });
  fireEvent.change(group.getByLabelText("Exact artifact version ID 1"), { target: { value: "version-source-1" } });
}

function fillGuidedForm(): void {
  fireEvent.change(screen.getByLabelText("ScenePlan ID"), { target: { value: "plan-main" } });
  fireEvent.change(screen.getByLabelText("New semantic version"), { target: { value: "v1" } });
  fireEvent.change(screen.getByLabelText("Clock ID"), { target: { value: "story-main" } });
  fireEvent.change(screen.getByLabelText("Stream ID"), { target: { value: "stream-main" } });
  fireEvent.change(screen.getByLabelText("Clock origin reference"), { target: { value: "origin-owner" } });
  fireEvent.change(screen.getByLabelText("Origin ticks"), { target: { value: "0" } });
  fireEvent.change(screen.getByLabelText("Seconds per tick numerator"), { target: { value: "1" } });
  fireEvent.change(screen.getByLabelText("Seconds per tick denominator"), { target: { value: "24" } });
  fireEvent.change(screen.getByLabelText("Brief ID"), { target: { value: "brief-1" } });
  fireEvent.change(screen.getByLabelText("Brief semantic version"), { target: { value: "v1" } });
  fireEvent.change(screen.getByLabelText("Purpose"), { target: { value: "storyboard" } });
  fireEvent.change(screen.getByLabelText("Narrative"), { target: { value: "A short owner story." } });
  fillSourceGroup("Brief exact source versions");
  fireEvent.change(screen.getByLabelText("Exact SceneGraph ID"), { target: { value: "scene-graph-1" } });
  fireEvent.change(screen.getByLabelText("Exact SceneGraph semantic version"), { target: { value: "v1" } });
  fireEvent.change(screen.getByLabelText("Scene ID"), { target: { value: "scene-1" } });
  fireEvent.change(screen.getByLabelText("Scene intent"), { target: { value: "Open" } });
  fireEvent.change(screen.getByLabelText("Scene STORY start tick"), { target: { value: "0" } });
  fireEvent.change(screen.getByLabelText("Scene STORY end tick"), { target: { value: "24" } });
  fillSourceGroup("Scene 1 exact source versions");
  fireEvent.change(screen.getByLabelText("Shot ID"), { target: { value: "shot-1" } });
  fireEvent.change(screen.getByLabelText("Shot intent"), { target: { value: "Establish" } });
  fireEvent.change(screen.getByLabelText("Shot STORY start tick"), { target: { value: "0" } });
  fireEvent.change(screen.getByLabelText("Shot STORY end tick"), { target: { value: "24" } });
  fillSourceGroup("Shot 1 exact source versions");
  fireEvent.click(screen.getByLabelText(/I confirm this exact ScenePlan target/));
}

function mount(saveStoryboardPlan: ReturnType<typeof vi.fn>, newRequestId = () => "storyboard-request-1") {
  return render(React.createElement(DevStoryboardPlanPanel, { client: { saveStoryboardPlan } as never, project, revision,
    locked: false, newRequestId, onRefreshHead: vi.fn(async () => undefined) }));
}

describe("DevStoryboardPlanPanel", () => {
  it("submits an authenticated exact-version storyboard command and reports durable draft readback", async () => {
    const save = vi.fn(async (_projectId: string, request: SaveDevStoryboardPlanRequest) => acknowledged(request));
    mount(save);
    fillForm();
    fireEvent.click(screen.getByRole("button", { name: "Save immutable storyboard draft" }));
    await screen.findByText(/Persisted draft plan-main@v1/);

    expect(save).toHaveBeenCalledTimes(1);
    const [projectId, request] = save.mock.calls[0]!;
    expect(projectId).toBe(project.projectId);
    expect(request).toMatchObject({
      requestId: "storyboard-request-1", scenePlanRef: planRef, expectedParentOrRevision: projectRevisionRef,
      timelineRef, sceneRefs: [sceneRef], authoredDraft: { projectRevisionRef, ...authored },
    });
    expect(screen.getByRole("article", { name: "Persisted storyboard edition" }).getAttribute("data-persisted-state")).toBe("PERSISTED_DRAFT");
    expect(screen.getByText("storyboard-edition-receipt-1")).toBeTruthy();
    expect(screen.getByText(/not reviewed, approved, rendered, or production admitted/)).toBeTruthy();
  });

  it("builds exact source-bound scene and shot wire values from labeled guided fields", async () => {
    const save = vi.fn(async (_projectId: string, request: SaveDevStoryboardPlanRequest) => acknowledged(request));
    mount(save);
    fillGuidedForm();
    fireEvent.click(screen.getByRole("button", { name: "Save immutable storyboard draft" }));
    await screen.findByText(/Persisted draft plan-main@v1/);

    const request = save.mock.calls[0]![1];
    expect(request.sceneRefs).toEqual([sceneRef]);
    expect(request.authoredDraft.storyTimebase).toEqual(authored.storyTimebase);
    expect(request.authoredDraft.brief).toEqual(authored.brief);
    expect(request.authoredDraft.scenes).toEqual(authored.scenes);
  });

  it("retains the exact request identity and authored body across an unknown outcome retry", async () => {
    const save = vi.fn()
      .mockRejectedValueOnce(new Error("connection dropped"))
      .mockImplementationOnce(async (_projectId: string, request: SaveDevStoryboardPlanRequest) => acknowledged(request));
    mount(save);
    fillForm();
    fireEvent.click(screen.getByRole("button", { name: "Save immutable storyboard draft" }));
    await screen.findByRole("button", { name: "Retry exact request to reconcile" });
    fireEvent.click(screen.getByRole("button", { name: "Retry exact request to reconcile" }));
    await screen.findByText(/Persisted draft plan-main@v1/);

    expect(save).toHaveBeenCalledTimes(2);
    expect(save.mock.calls[0]![1]).toBe(save.mock.calls[1]![1]);
    expect(save.mock.calls[0]![1].requestId).toBe("storyboard-request-1");
  });

  it("refuses save until an exact timeline and current project head are available", () => {
    const emptyHead = { ...revision, timelines: [] };
    const save = vi.fn();
    render(React.createElement(DevStoryboardPlanPanel, { client: { saveStoryboardPlan: save } as never,
      project, revision: emptyHead, locked: false, onRefreshHead: vi.fn(async () => undefined) }));
    expect(screen.getByText(/No timeline exists in this project revision/)).toBeTruthy();
    expect(save).not.toHaveBeenCalled();
  });
});
