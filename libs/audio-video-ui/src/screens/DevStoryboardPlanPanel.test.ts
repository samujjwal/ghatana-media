// @vitest-environment jsdom
import React from "react";
import { act, fireEvent, render, screen, within } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { MediaDevProjectTimelineError } from "@audio-video/client/dev-project-timeline";
import type {
  DevProject,
  DevProjectRevision,
  DevStoryboardPlanAcknowledged,
  DevStoryboardSceneGraphObservation,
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
const revisionWithTimelineSource: DevProjectRevision = {
  ...revision,
  timelines: [{ ...revision.timelines[0]!, graph: { ...revision.timelines[0]!.graph, clips: [{
    clipId: "clip-1", sceneId: "scene-1", trackId: "track-1",
    source: { artifactId: "timeline-source", artifactVersionId: "timeline-version-3" },
    sourceIn: { ticks: "0", rateNumerator: "24", rateDenominator: "1", clock: "SOURCE_PRESENTATION" },
    sourceOut: { ticks: "24", rateNumerator: "24", rateDenominator: "1", clock: "SOURCE_PRESENTATION" },
    storyStart: { ticks: "0", rateNumerator: "24", rateDenominator: "1", clock: "STORY" },
    storyDuration: { ticks: "24", rateNumerator: "24", rateDenominator: "1", clock: "STORY" },
  }] } }],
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

const sceneGraphObservation: DevStoryboardSceneGraphObservation = {
  resolution: "RESOLVED_EXACT", observedAt: "2026-12-12T12:00:02Z",
  scenePlanRef: { tenantId: project.tenantId, projectId: project.projectId, scenePlanId: "plan-main", semanticVersion: "v1" },
  projectRevisionRef: { tenantId: project.tenantId, projectId: project.projectId, revisionId: revision.revisionId },
  timelineRef: { tenantId: project.tenantId, projectId: project.projectId, timelineId: "main", semanticVersionId: "timeline-v7" },
  sceneGraphs: [{ sceneGraphRef: { tenantId: project.tenantId, projectId: project.projectId,
    sceneGraphId: "scene-graph-1", semanticVersion: "v1" }, contentDigest: `sha256:${"c".repeat(64)}`, assetVersionRefs: [] }],
  sourceRightsDisposition: "UNKNOWN", reviewDisposition: "UNKNOWN", contentBytesReturned: false, renderAdmission: "NOT_ADMITTED",
};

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

function addSecondGuidedSceneAndTransition(): void {
  fillGuidedForm();
  fireEvent.click(screen.getByRole("button", { name: "Add scene" }));
  fireEvent.change(screen.getByLabelText("Exact SceneGraph ID", { selector: "#storyboard-scene-1-graph-id" }), { target: { value: "scene-graph-2" } });
  fireEvent.change(screen.getByLabelText("Exact SceneGraph semantic version", { selector: "#storyboard-scene-1-graph-version" }), { target: { value: "v2" } });
  fireEvent.change(screen.getByLabelText("Scene ID", { selector: "#storyboard-scene-1-id" }), { target: { value: "scene-2" } });
  fireEvent.change(screen.getByLabelText("Scene intent", { selector: "#storyboard-scene-1-intent" }), { target: { value: "Close" } });
  fireEvent.change(screen.getByLabelText("Scene STORY start tick", { selector: "#storyboard-scene-1-start" }), { target: { value: "24" } });
  fireEvent.change(screen.getByLabelText("Scene STORY end tick", { selector: "#storyboard-scene-1-end" }), { target: { value: "48" } });
  fireEvent.change(screen.getByLabelText("Artifact ID 1", { selector: "#storyboard-scene-1-source-0-artifact" }), { target: { value: "owner-source-1" } });
  fireEvent.change(screen.getByLabelText("Exact artifact version ID 1", { selector: "#storyboard-scene-1-source-0-version" }), { target: { value: "version-source-1" } });
  fireEvent.change(screen.getByLabelText("Shot ID", { selector: "#storyboard-scene-1-shot-0-id" }), { target: { value: "shot-2" } });
  fireEvent.change(screen.getByLabelText("Shot intent", { selector: "#storyboard-scene-1-shot-0-intent" }), { target: { value: "Resolve" } });
  fireEvent.change(screen.getByLabelText("Shot STORY start tick", { selector: "#storyboard-scene-1-shot-0-start" }), { target: { value: "24" } });
  fireEvent.change(screen.getByLabelText("Shot STORY end tick", { selector: "#storyboard-scene-1-shot-0-end" }), { target: { value: "48" } });
  fireEvent.change(screen.getByLabelText("Artifact ID 1", { selector: "#storyboard-scene-1-shot-0-source-0-artifact" }), { target: { value: "owner-source-1" } });
  fireEvent.change(screen.getByLabelText("Exact artifact version ID 1", { selector: "#storyboard-scene-1-shot-0-source-0-version" }), { target: { value: "version-source-1" } });
  fireEvent.click(screen.getByRole("button", { name: "Add transition" }));
  fireEvent.change(screen.getByLabelText("Transition ID"), { target: { value: "transition-1" } });
  fireEvent.change(screen.getByLabelText("Transition semantic version"), { target: { value: "v1" } });
  fireEvent.change(screen.getByLabelText("Duration in STORY ticks"), { target: { value: "6" } });
}

function mount(saveStoryboardPlan: ReturnType<typeof vi.fn>, resolveStoryboardSceneGraphs = vi.fn(async () => sceneGraphObservation), newRequestId = () => "storyboard-request-1", onPersistedForRender = vi.fn(), selectedRevision = revision) {
  return render(React.createElement(DevStoryboardPlanPanel, { client: { saveStoryboardPlan, resolveStoryboardSceneGraphs } as never, project, revision: selectedRevision,
    locked: false, newRequestId, onRefreshHead: vi.fn(async () => undefined), onPersistedForRender }));
}

describe("DevStoryboardPlanPanel", () => {
  it("exposes the exact persisted plan edition for a separate server-validated render binding", async () => {
    const onPersistedForRender = vi.fn();
    const save = vi.fn(async (_projectId: string, request: SaveDevStoryboardPlanRequest) => acknowledged(request));
    mount(save, vi.fn(async () => sceneGraphObservation), undefined, onPersistedForRender);
    fillGuidedForm();

    fireEvent.click(screen.getByRole("button", { name: "Save immutable storyboard draft" }));
    await screen.findByText(/Exact SceneGraph metadata: RESOLVED_EXACT/);

    expect(onPersistedForRender).toHaveBeenCalledWith({
      scenePlanId: "plan-main", semanticVersion: "v1", projectRevisionId: "revision-7",
      timelineId: "main", timelineSemanticVersionId: "timeline-v7", hasTransitions: false,
      scenes: [{ sceneId: "scene-1", shots: [{ shotId: "shot-1", exactSources: [
        { artifactId: "owner-source-1", artifactVersionId: "version-source-1" },
      ] }] }],
    });
  });

  it("withholds a render plan when the durable edition readback names another ScenePlan", async () => {
    const onPersistedForRender = vi.fn();
    const save = vi.fn(async (_projectId: string, request: SaveDevStoryboardPlanRequest) => {
      const response = acknowledged(request);
      return { ...response, persistedEdition: { ...response.persistedEdition,
        scenePlanRef: { ...planRef, identity: { ...planRef.identity, scenePlanId: "substituted-plan" } } } };
    });
    mount(save, vi.fn(async () => sceneGraphObservation), undefined, onPersistedForRender);
    fillGuidedForm();

    fireEvent.click(screen.getByRole("button", { name: "Save immutable storyboard draft" }));
    await screen.findByText(/Exact SceneGraph metadata: RESOLVED_EXACT/);

    expect(onPersistedForRender).toHaveBeenCalledExactlyOnceWith(null);
  });

  it("submits an authenticated exact-version storyboard command and reports durable draft readback", async () => {
    const save = vi.fn(async (_projectId: string, request: SaveDevStoryboardPlanRequest) => acknowledged(request));
    mount(save);
    fillForm();
    fireEvent.click(screen.getByRole("button", { name: "Save immutable storyboard draft" }));
    await screen.findByText(/Persisted draft plan-main@v1/);
    await screen.findByText(/Exact SceneGraph metadata: RESOLVED_EXACT/);

    expect(save).toHaveBeenCalledTimes(1);
    const [projectId, request] = save.mock.calls[0]!;
    expect(projectId).toBe(project.projectId);
    expect(request).toMatchObject({
      requestId: "storyboard-request-1", scenePlanRef: planRef, expectedParentOrRevision: projectRevisionRef,
      timelineRef, sceneRefs: [sceneRef], authoredDraft: { projectRevisionRef, ...authored },
    });
    expect(screen.getByRole("article", { name: "Persisted storyboard edition" }).getAttribute("data-persisted-state")).toBe("PERSISTED_DRAFT");
    expect(screen.getByText("storyboard-edition-receipt-1")).toBeTruthy();
    expect(screen.getByText(/not been reviewed, approved, rendered, or production admitted/)).toBeTruthy();
    expect(screen.getByText("UNKNOWN", { selector: '[data-storyboard-rights="UNKNOWN"]' })).toBeTruthy();
    expect(screen.getByText("UNKNOWN", { selector: '[data-storyboard-review="UNKNOWN"]' })).toBeTruthy();
    expect(screen.getByText("NOT_ADMITTED", { selector: '[data-storyboard-render-admission="NOT_ADMITTED"]' })).toBeTruthy();
  });

  it("builds exact source-bound scene and shot wire values from labeled guided fields", async () => {
    const save = vi.fn(async (_projectId: string, request: SaveDevStoryboardPlanRequest) => acknowledged(request));
    mount(save);
    fillGuidedForm();
    fireEvent.click(screen.getByRole("button", { name: "Save immutable storyboard draft" }));
    await screen.findByText(/Persisted draft plan-main@v1/);
    await screen.findByText(/Exact SceneGraph metadata: RESOLVED_EXACT/);

    const request = save.mock.calls[0]![1];
    expect(request.sceneRefs).toEqual([sceneRef]);
    expect(request.authoredDraft.storyTimebase).toEqual(authored.storyTimebase);
    expect(request.authoredDraft.brief).toEqual(authored.brief);
    expect(request.authoredDraft.scenes).toEqual(authored.scenes);
  });

  it("copies exact source versions from the selected timeline into brief, scene, and shot references", async () => {
    const save = vi.fn(async (_projectId: string, request: SaveDevStoryboardPlanRequest) => acknowledged(request));
    mount(save, vi.fn(async () => sceneGraphObservation), undefined, undefined, revisionWithTimelineSource);
    fillGuidedForm();

    const sourceSelectors = screen.getAllByLabelText("Copy exact source version from selected timeline");
    expect(sourceSelectors).toHaveLength(3);
    for (const selector of sourceSelectors) {
      fireEvent.change(selector, { target: { value: JSON.stringify(["timeline-source", "timeline-version-3"]) } });
    }
    fireEvent.click(screen.getByLabelText(/I confirm this exact ScenePlan target/));
    fireEvent.click(screen.getByRole("button", { name: "Save immutable storyboard draft" }));
    await screen.findByText(/Exact SceneGraph metadata: RESOLVED_EXACT/);

    const request = save.mock.calls[0]![1];
    const exactReference = { objectType: "media.domain.artifact-version", identity: {
      tenantId: project.tenantId, artifactId: "timeline-source", versionId: "timeline-version-3",
    } };
    const savedScene = request.authoredDraft.scenes[0] as {
      readonly sourceVersionRefs: readonly unknown[];
      readonly shots: readonly { readonly sourceVersionRefs: readonly unknown[] }[];
    };
    expect(request.authoredDraft.brief.exactReferences).toEqual([exactReference]);
    expect(savedScene.sourceVersionRefs).toEqual([exactReference]);
    expect(savedScene.shots[0]?.sourceVersionRefs).toEqual([exactReference]);
    expect(screen.getAllByText(/Selecting one copies its reference into the draft; rights remain UNKNOWN/)).toHaveLength(3);
  });

  it("keeps explicit transition endpoints attached to the same scenes when scenes move", () => {
    mount(vi.fn());
    addSecondGuidedSceneAndTransition();

    fireEvent.click(screen.getAllByRole("button", { name: "Move scene down" })[0]!);

    const from = screen.getByLabelText("From scene") as HTMLSelectElement;
    const to = screen.getByLabelText("To scene") as HTMLSelectElement;
    expect(from.value).toBe("1");
    expect(from.options[from.selectedIndex]?.textContent).toContain("scene-1");
    expect(to.value).toBe("0");
    expect(to.options[to.selectedIndex]?.textContent).toContain("scene-2");
  });

  it("does not remove a scene while an explicit transition references it", () => {
    mount(vi.fn());
    addSecondGuidedSceneAndTransition();

    fireEvent.click(screen.getAllByRole("button", { name: "Remove scene" })[0]!);

    expect(screen.getByRole("status").textContent).toContain("Remove or reassign those transitions before removing the scene");
    expect((screen.getAllByLabelText("Scene ID") as HTMLInputElement[]).map((input) => input.value)).toEqual(["scene-1", "scene-2"]);
    expect((screen.getByLabelText("From scene") as HTMLSelectElement).value).toBe("0");
    expect((screen.getByLabelText("To scene") as HTMLSelectElement).value).toBe("1");
  });

  it("shifts transition indexes when removing an unreferenced earlier scene", () => {
    mount(vi.fn());
    addSecondGuidedSceneAndTransition();
    fireEvent.click(screen.getByRole("button", { name: "Add scene" }));

    fireEvent.change(screen.getByLabelText("From scene"), { target: { value: "1" } });
    fireEvent.change(screen.getByLabelText("To scene"), { target: { value: "2" } });
    fireEvent.click(screen.getAllByRole("button", { name: "Remove scene" })[0]!);

    expect((screen.getByLabelText("From scene") as HTMLSelectElement).value).toBe("0");
    expect((screen.getByLabelText("To scene") as HTMLSelectElement).value).toBe("1");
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
    render(React.createElement(DevStoryboardPlanPanel, { client: { saveStoryboardPlan: save,
      resolveStoryboardSceneGraphs: vi.fn(async () => sceneGraphObservation) } as never,
      project, revision: emptyHead, locked: false, onRefreshHead: vi.fn(async () => undefined) }));
    expect(screen.getByText(/No timeline exists in this project revision/)).toBeTruthy();
    expect(save).not.toHaveBeenCalled();
  });

  it("keeps the exact saved receipt visible when metadata is stale and never upgrades authority", async () => {
    const save = vi.fn(async (_projectId: string, request: SaveDevStoryboardPlanRequest) => acknowledged(request));
    const stale: DevStoryboardSceneGraphObservation = { resolution: "STALE", observedAt: "2026-12-12T12:00:03Z",
      sceneGraphs: [], sourceRightsDisposition: "UNKNOWN", reviewDisposition: "UNKNOWN",
      contentBytesReturned: false, renderAdmission: "NOT_ADMITTED" };
    mount(save, vi.fn(async () => stale));
    fillForm();
    fireEvent.click(screen.getByRole("button", { name: "Save immutable storyboard draft" }));
    await screen.findByText("STALE");
    expect(screen.getByText("storyboard-edition-receipt-1")).toBeTruthy();
    expect(screen.getByText("UNKNOWN", { selector: '[data-storyboard-rights="UNKNOWN"]' })).toBeTruthy();
    expect(screen.getByText("NOT_ADMITTED", { selector: '[data-storyboard-render-admission="NOT_ADMITTED"]' })).toBeTruthy();
  });

  it("preserves the authored draft across an explicit same-project stale-head refresh", async () => {
    const save = vi.fn().mockRejectedValue(new MediaDevProjectTimelineError("PROJECT_REVISION_STALE", 409, "Head moved."));
    const refresh = vi.fn(async () => undefined);
    const props = { client: { saveStoryboardPlan: save, resolveStoryboardSceneGraphs: vi.fn(async () => sceneGraphObservation) } as never,
      project, revision, locked: false, newRequestId: () => "storyboard-request-1", onRefreshHead: refresh };
    const view = render(React.createElement(DevStoryboardPlanPanel, props));
    fillForm();
    fireEvent.click(screen.getByRole("button", { name: "Save immutable storyboard draft" }));
    await screen.findByText(/PROJECT_REVISION_STALE: Head moved/);

    const nextRevision = { ...revision, revisionId: "revision-8", parentRevisionId: revision.revisionId };
    const nextProject = { ...project, headRevisionId: nextRevision.revisionId };
    view.rerender(React.createElement(DevStoryboardPlanPanel, { ...props, project: nextProject, revision: nextRevision }));
    expect((screen.getByLabelText("ScenePlan ID") as HTMLInputElement).value).toBe("plan-main");
    expect((screen.getByLabelText("Versioned brief, scenes, shots, and transitions (JSON)") as HTMLTextAreaElement).value)
      .toContain("A short owner story.");
    expect(screen.getByLabelText(/I confirm this exact ScenePlan target/)).toHaveProperty("checked", false);
    expect(screen.getByText(/authored brief, scenes, shots, intervals, and exact references are retained/)).toBeTruthy();
    expect(save).toHaveBeenCalledTimes(1);
    expect(refresh).toHaveBeenCalledTimes(1);
  });

  it("keeps an unresolved save bound to its original project while the displayed project changes", async () => {
    let finishFirstSave!: () => void;
    const firstSavePending = new Promise<void>((resolve) => { finishFirstSave = resolve; });
    const save = vi.fn()
      .mockImplementationOnce(async (_projectId: string, request: SaveDevStoryboardPlanRequest) => {
        await firstSavePending;
        return acknowledged(request);
      })
      .mockImplementationOnce(async (_projectId: string, request: SaveDevStoryboardPlanRequest) => acknowledged(request));
    const resolveGraphs = vi.fn(async () => sceneGraphObservation);
    const props = { client: { saveStoryboardPlan: save, resolveStoryboardSceneGraphs: resolveGraphs } as never,
      project, revision, locked: false, newRequestId: () => "storyboard-request-1", onRefreshHead: vi.fn(async () => undefined) };
    const view = render(React.createElement(DevStoryboardPlanPanel, props));
    fillForm();
    fireEvent.click(screen.getByRole("button", { name: "Save immutable storyboard draft" }));
    expect(save).toHaveBeenCalledTimes(1);

    const otherProject = { ...project, projectId: "project-other", workspaceId: "workspace-other", headRevisionId: "revision-other" };
    const otherRevision = { ...revision, projectId: otherProject.projectId, revisionId: otherProject.headRevisionId,
      parentRevisionId: "revision-other-parent" };
    view.rerender(React.createElement(DevStoryboardPlanPanel, { ...props, project: otherProject, revision: otherRevision }));
    await screen.findByText(/Return to its original context to reconcile/);

    await act(async () => { finishFirstSave(); await firstSavePending; });
    await screen.findByText(/completed while a different project or revision was displayed/);
    expect(screen.queryByRole("article", { name: "Persisted storyboard edition" })).toBeNull();
    expect(resolveGraphs).not.toHaveBeenCalled();
    const disabledRetry = screen.getByRole("button", { name: "Retry exact request to reconcile" });
    expect(disabledRetry).toHaveProperty("disabled", true);
    fireEvent.click(disabledRetry);
    expect(save).toHaveBeenCalledTimes(1);

    view.rerender(React.createElement(DevStoryboardPlanPanel, props));
    const retry = await screen.findByRole("button", { name: "Retry exact request to reconcile" });
    expect(retry).toHaveProperty("disabled", false);
    const originalRequest = save.mock.calls[0]![1];
    fireEvent.click(retry);
    await screen.findByText(/Persisted draft plan-main@v1/);

    expect(save).toHaveBeenCalledTimes(2);
    expect(save.mock.calls[0]![0]).toBe(project.projectId);
    expect(save.mock.calls[1]![0]).toBe(project.projectId);
    expect(save.mock.calls[1]![1]).toBe(originalRequest);
    expect(resolveGraphs).toHaveBeenCalledWith(project.projectId, originalRequest);
  });

  it.each([
    ["tenant", { project: { tenantId: "tenant-other" }, revision: { tenantId: "tenant-other" } }],
    ["workspace", { project: { workspaceId: "workspace-other" } }],
    ["owner principal", { project: { ownerPrincipalId: "principal-other" } }],
    ["revision", { project: { headRevisionId: "revision-8" }, revision: { revisionId: "revision-8" } }],
  ] as const)("does not reconcile a pending save after only the %s binding changes", async (_binding, change) => {
    let finishSave!: () => void;
    const savePending = new Promise<void>((resolve) => { finishSave = resolve; });
    const save = vi.fn(async (_projectId: string, request: SaveDevStoryboardPlanRequest) => {
      await savePending;
      return acknowledged(request);
    });
    const props = { client: { saveStoryboardPlan: save,
      resolveStoryboardSceneGraphs: vi.fn(async () => sceneGraphObservation) } as never,
      project, revision, locked: false, newRequestId: () => "storyboard-request-1", onRefreshHead: vi.fn(async () => undefined) };
    const view = render(React.createElement(DevStoryboardPlanPanel, props));
    fillForm();
    fireEvent.click(screen.getByRole("button", { name: "Save immutable storyboard draft" }));
    expect(save).toHaveBeenCalledTimes(1);

    const nextProject = { ...project, ...change.project };
    const nextRevision = { ...revision, ...("revision" in change ? change.revision : {}) };
    view.rerender(React.createElement(DevStoryboardPlanPanel, { ...props, project: nextProject, revision: nextRevision }));
    await screen.findByText(/Return to its original context to reconcile/);

    await act(async () => { finishSave(); await savePending; });
    await screen.findByText(/completed while a different project or revision was displayed/);
    expect(screen.queryByRole("article", { name: "Persisted storyboard edition" })).toBeNull();
    expect(screen.getByRole("button", { name: "Retry exact request to reconcile" })).toHaveProperty("disabled", true);
    expect(save).toHaveBeenCalledTimes(1);
  });

  it("does not attach a late exact-metadata response to a newly displayed project", async () => {
    let finishMetadata!: (value: DevStoryboardSceneGraphObservation) => void;
    const metadataPending = new Promise<DevStoryboardSceneGraphObservation>((resolve) => { finishMetadata = resolve; });
    const save = vi.fn(async (_projectId: string, request: SaveDevStoryboardPlanRequest) => acknowledged(request));
    const resolveGraphs = vi.fn(async () => metadataPending);
    const props = { client: { saveStoryboardPlan: save, resolveStoryboardSceneGraphs: resolveGraphs } as never,
      project, revision, locked: false, newRequestId: () => "storyboard-request-1", onRefreshHead: vi.fn(async () => undefined) };
    const view = render(React.createElement(DevStoryboardPlanPanel, props));
    fillForm();
    fireEvent.click(screen.getByRole("button", { name: "Save immutable storyboard draft" }));
    await screen.findByText(/checking exact SceneGraph metadata/);
    expect(screen.getByRole("article", { name: "Persisted storyboard edition" })).toBeTruthy();

    const otherProject = { ...project, projectId: "project-other", workspaceId: "workspace-other", headRevisionId: "revision-other" };
    const otherRevision = { ...revision, projectId: otherProject.projectId, revisionId: otherProject.headRevisionId,
      parentRevisionId: "revision-other-parent" };
    view.rerender(React.createElement(DevStoryboardPlanPanel, { ...props, project: otherProject, revision: otherRevision }));
    await screen.findByText("No storyboard draft saved.");
    expect(screen.queryByRole("article", { name: "Persisted storyboard edition" })).toBeNull();

    await act(async () => { finishMetadata(sceneGraphObservation); await metadataPending; });
    expect(screen.queryByRole("article", { name: "Persisted storyboard edition" })).toBeNull();
    expect(screen.queryByText("RESOLVED_EXACT")).toBeNull();
    expect(screen.getByText("No storyboard draft saved.")).toBeTruthy();
  });
});
