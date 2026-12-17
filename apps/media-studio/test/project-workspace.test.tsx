// @vitest-environment jsdom
import React from "react";
import { act, cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { MediaDevProjectTimelineError } from "@audio-video/client/dev-project-timeline";
import type { MediaCanonicalClient } from "@audio-video/client/canonical-operations";
import type { DevProject, DevProjectRevision } from "@audio-video/client/dev-project-timeline";
import type { DevProjectTimelineWorkspacePort } from "@audio-video/ui/screens";
import { MediaStudioProjectWorkspace } from "../src/project-workspace";
import { matchesExactProjectRevision, readProjectForCurrentClient } from "../src/project-readback";

const project: DevProject = {
  tenantId: "tenant-a",
  projectId: "project-a",
  workspaceId: "workspace-a",
  ownerPrincipalId: "principal-a",
  title: "First cut",
  headRevisionId: "revision-1",
};
const revision: DevProjectRevision = {
  tenantId: project.tenantId,
  projectId: project.projectId,
  revisionId: project.headRevisionId,
  parentRevisionId: null,
  timelines: [],
};

afterEach(() => {
  cleanup();
  window.sessionStorage.clear();
});

function bindProjectReadback(
  client: DevProjectTimelineWorkspacePort,
  boundProject: DevProject = project,
  caller: { readonly accessToken: string | null; readonly tenantId: string | null; readonly principalId: string | null } = {
    accessToken: null, tenantId: null, principalId: null,
  },
) {
  return {
    client,
    ...caller,
    projectId: boundProject.projectId,
    workspaceId: boundProject.workspaceId,
    ownerPrincipalId: boundProject.ownerPrincipalId,
  };
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((resolvePromise, rejectPromise) => {
    resolve = resolvePromise;
    reject = rejectPromise;
  });
  return { promise, resolve, reject };
}

describe("Media Studio selected project workspace", () => {
  it("binds timeline creation and recovery to the authenticated Studio principal", async () => {
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(), getProject: vi.fn(), getRevision: vi.fn(),
      createTimeline: vi.fn(async () => { throw new Error("Response lost"); }),
      editTimeline: vi.fn(), restoreRevision: vi.fn(),
    };
    const caller = { accessToken: "test-token", tenantId: project.tenantId, principalId: "principal-a" };
    const { rerender } = render(<MediaStudioProjectWorkspace client={client} accessToken={null}
      tenantId={null} principalId={null} projectReadbackBinding={bindProjectReadback(client)}
      project={project} revision={revision} onRevisionObserved={vi.fn()} onAccessDenied={vi.fn()} />);
    fireEvent.change(screen.getByLabelText("Timeline ID"), { target: { value: "main" } });
    expect((screen.getByRole("button", { name: "Create timeline" }) as HTMLButtonElement).disabled).toBe(true);
    rerender(<MediaStudioProjectWorkspace client={client} {...caller}
      projectReadbackBinding={bindProjectReadback(client, project, caller)}
      project={project} revision={revision} onRevisionObserved={vi.fn()} onAccessDenied={vi.fn()} />);
    fireEvent.change(screen.getByLabelText("Timeline ID"), { target: { value: "main" } });
    const create = screen.getByRole("button", { name: "Create timeline" });
    expect((create as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(create);
    await waitFor(() => expect(client.createTimeline).toHaveBeenCalledWith(project.projectId,
      expect.objectContaining({ expectedHeadRevisionId: revision.revisionId, timelineId: "main", requestId: expect.any(String) })));
    await waitFor(() => expect(screen.getByText(/OUTCOME_UNKNOWN: the owner head could not confirm timeline main/u)).toBeTruthy());
    expect(client.createTimeline).toHaveBeenCalledTimes(1);
  });

  it("rejects divergent immutable revision content even when the revision ID matches", async () => {
    const observed: DevProjectRevision = {
      ...revision,
      timelines: [{ semanticVersionId: "timeline-v1", graph: { timelineId: "main", scenes: [], tracks: [], clips: [] } }],
    };
    const divergent: DevProjectRevision = {
      ...observed,
      timelines: [{ semanticVersionId: "timeline-v2", graph: { timelineId: "main", scenes: [], tracks: [], clips: [] } }],
    };
    const reordered = { timelines: observed.timelines, revisionId: observed.revisionId,
      parentRevisionId: observed.parentRevisionId, projectId: observed.projectId, tenantId: observed.tenantId };
    expect(matchesExactProjectRevision(observed, reordered)).toBe(true);
    expect(matchesExactProjectRevision(observed, divergent)).toBe(false);
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(),
      getProject: vi.fn(async () => ({ scope: "DEV_ONLY" as const, project, currentRevision: observed })),
      getRevision: vi.fn(async () => ({ scope: "DEV_ONLY" as const, revision: divergent })),
      createTimeline: vi.fn(), editTimeline: vi.fn(), restoreRevision: vi.fn(),
    };
    await expect(readProjectForCurrentClient(client, () => client, project.projectId))
      .rejects.toThrow("Exact project revision does not match");
    const onRevisionObserved = vi.fn();
    render(<MediaStudioProjectWorkspace client={client} accessToken={null} tenantId={null} principalId={null}
      projectReadbackBinding={bindProjectReadback(client)} project={project} revision={revision}
      onRevisionObserved={onRevisionObserved} onAccessDenied={vi.fn()} />);
    onRevisionObserved.mockClear();
    fireEvent.click(screen.getByRole("button", { name: "Refresh project head for First cut" }));
    await waitFor(() => expect(screen.getByText(
      "The current project head is unknown. Refresh before making further changes.",
    )).toBeTruthy());
    expect(onRevisionObserved).not.toHaveBeenCalled();
    expect(screen.queryByRole("heading", { name: "Project timeline workspace" })).toBeNull();
  });

  it("connects the host's exact project revision to the existing timeline editor", () => {
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(),
      getProject: vi.fn(),
      getRevision: vi.fn(),
      createTimeline: vi.fn(),
      editTimeline: vi.fn(),
      restoreRevision: vi.fn(),
    };
    const canonicalClient = { prepareJ18FinalRenderJob: vi.fn(), submitPreparedFinalRenderJob: vi.fn(),
      getFinalRenderJobReadback: vi.fn() } as unknown as Pick<MediaCanonicalClient, "prepareJ18FinalRenderJob" | "submitPreparedFinalRenderJob" | "getFinalRenderJobReadback">;

    render(<MediaStudioProjectWorkspace client={client} accessToken={null} tenantId={null} principalId={null}
      canonicalClient={canonicalClient}
      projectReadbackBinding={bindProjectReadback(client)}
      project={project} revision={revision} onRevisionObserved={vi.fn()} onAccessDenied={vi.fn()} />);

    expect(screen.queryAllByRole("main")).toHaveLength(0);
    expect(screen.getByRole("region", { name: "Selected project workspace" })).toBeTruthy();
    expect(screen.getByText("Read back exact revision:")).toBeTruthy();
    expect(screen.getByTestId("readback-revision-id").textContent).toBe("revision-1");
    expect(screen.getByRole("heading", { name: "Project timeline workspace" })).toBeTruthy();
    expect(screen.getByRole("region", { name: "J18 render preparation inspection" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "Inspect exact revision preparation" }).hasAttribute("disabled")).toBe(true);
    expect(screen.getByLabelText("Timeline ID")).toBeTruthy();
    expect(screen.getAllByText(/DEV_ONLY · NOT_ADMITTED/).length).toBeGreaterThan(0);
    expect(screen.getByText("Media verifies the OIDC bearer and resolves current Shared workspace membership for each timeline operation. This editor remains DEV_ONLY and does not establish production authority.")).toBeTruthy();
    expect(screen.getByRole("heading", { name: "Render and review · DEV_ONLY" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "Open review case" })).toBeTruthy();
  });

  it("exposes the accessible storyboard composer on the selected host revision without implying rights or approval", () => {
    const storyboardRevision: DevProjectRevision = {
      ...revision,
      timelines: [{ semanticVersionId: "timeline-version-1", graph: {
        timelineId: "main-cut", scenes: [], tracks: [], clips: [],
      } }],
    };
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(),
      getProject: vi.fn(),
      getRevision: vi.fn(),
      createTimeline: vi.fn(),
      editTimeline: vi.fn(),
      restoreRevision: vi.fn(),
      saveStoryboardPlan: vi.fn(),
      resolveStoryboardSceneGraphs: vi.fn(),
    };

    render(<MediaStudioProjectWorkspace client={client} accessToken="host-token" tenantId={project.tenantId}
      principalId={project.ownerPrincipalId}
      projectReadbackBinding={bindProjectReadback(client, project, {
        accessToken: "host-token", tenantId: project.tenantId, principalId: project.ownerPrincipalId,
      })}
      project={project} revision={storyboardRevision} onRevisionObserved={vi.fn()} onAccessDenied={vi.fn()} />);

    const storyboard = screen.getByRole("region", { name: "Storyboard and shot plan" });
    expect(within(storyboard).getByRole("form", { name: "Save storyboard plan" })).toBeTruthy();
    expect(within(storyboard).getByLabelText("ScenePlan ID")).toBeTruthy();
    expect(within(storyboard).getByLabelText("New semantic version")).toBeTruthy();
    const save = within(storyboard).getByRole("button", { name: "Save immutable storyboard draft" });
    expect(save.hasAttribute("disabled")).toBe(true);
    fireEvent.click(within(storyboard).getByLabelText(/I confirm this exact ScenePlan target/));
    expect(save.hasAttribute("disabled")).toBe(false);
    expect(within(storyboard).getByText("UNKNOWN", { selector: '[data-storyboard-rights="UNKNOWN"]' })).toBeTruthy();
    expect(within(storyboard).getByText("UNKNOWN", { selector: '[data-storyboard-review="UNKNOWN"]' })).toBeTruthy();
    expect(within(storyboard).getByText("NOT_ADMITTED", { selector: '[data-storyboard-render-admission="NOT_ADMITTED"]' })).toBeTruthy();
    expect(client.saveStoryboardPlan).not.toHaveBeenCalled();
    expect(client.resolveStoryboardSceneGraphs).not.toHaveBeenCalled();
  });

  it("refreshes and verifies the exact current project head through a keyboard-focusable action", async () => {
    const nextProject: DevProject = { ...project, headRevisionId: "revision-2" };
    const nextRevision: DevProjectRevision = {
      ...revision,
      revisionId: "revision-2",
      parentRevisionId: revision.revisionId,
    };
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(),
      getProject: vi.fn(async () => ({ scope: "DEV_ONLY" as const, project: nextProject, currentRevision: nextRevision })),
      getRevision: vi.fn(async () => ({ scope: "DEV_ONLY" as const, revision: nextRevision })),
      createTimeline: vi.fn(),
      editTimeline: vi.fn(),
      restoreRevision: vi.fn(),
    };
    const HostBoundWorkspace = (): React.ReactElement => {
      const [currentProject, setCurrentProject] = React.useState(project);
      const [currentRevision, setCurrentRevision] = React.useState(revision);
      const onRevisionObserved = (observedProject: DevProject, observedRevision: DevProjectRevision): void => {
        recordObserved(observedProject, observedRevision);
        setCurrentProject(observedProject);
        setCurrentRevision(observedRevision);
      };
      return <MediaStudioProjectWorkspace client={client} accessToken={null} tenantId={null} principalId={null}
        projectReadbackBinding={bindProjectReadback(client, currentProject)}
        project={currentProject} revision={currentRevision}
        onRevisionObserved={onRevisionObserved} onAccessDenied={vi.fn()} />;
    };
    const recordObserved = vi.fn();

    render(<HostBoundWorkspace />);

    const workspace = screen.getByRole("region", { name: "Selected project workspace" });
    const refresh = within(workspace).getByRole("button", { name: "Refresh project head for First cut" });
    expect(refresh.tagName).toBe("BUTTON");
    expect(refresh.getAttribute("type")).toBe("button");
    refresh.focus();
    expect(document.activeElement).toBe(refresh);
    fireEvent.click(refresh);

    await waitFor(() => expect(recordObserved).toHaveBeenCalledWith(nextProject, nextRevision));
    expect(client.getProject).toHaveBeenCalledWith(project.projectId);
    expect(client.getRevision).toHaveBeenCalledWith(project.projectId, nextRevision.revisionId);
    expect(screen.getByText("Current head: revision-2")).toBeTruthy();
    expect(screen.getByLabelText("Project head revision").textContent).toBe("revision-2");
    expect(screen.getByLabelText("Displayed project revision").textContent).toBe("revision-2");
    const refreshAnnouncement = await screen.findByText("Current project head refreshed at revision revision-2.", { exact: true });
    expect(refreshAnnouncement.closest('[role="status"]')).not.toBeNull();
  });

  it("ignores a late access denial after the selected project and workspace change", async () => {
    const pendingProject = deferred<{ scope: "DEV_ONLY"; project: DevProject; currentRevision: DevProjectRevision }>();
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(),
      getProject: vi.fn(() => pendingProject.promise),
      getRevision: vi.fn(),
      createTimeline: vi.fn(),
      editTimeline: vi.fn(),
      restoreRevision: vi.fn(),
    };
    const onAccessDenied = vi.fn();
    const onRevisionObserved = vi.fn();
    const nextProject: DevProject = {
      ...project,
      projectId: "project-b",
      workspaceId: "workspace-b",
      title: "Second cut",
      headRevisionId: "revision-b",
    };
    const nextRevision: DevProjectRevision = {
      ...revision,
      projectId: nextProject.projectId,
      tenantId: nextProject.tenantId,
      revisionId: nextProject.headRevisionId,
    };
    const { rerender } = render(<MediaStudioProjectWorkspace client={client} accessToken={null}
      tenantId={null} principalId={null} projectReadbackBinding={bindProjectReadback(client)}
      project={project} revision={revision}
      onRevisionObserved={onRevisionObserved} onAccessDenied={onAccessDenied} />);
    onRevisionObserved.mockClear();

    fireEvent.click(screen.getByRole("button", { name: "Refresh project head for First cut" }));
    const pendingRefresh = screen.getByRole("button", { name: "Refreshing project head for First cut" });
    expect(pendingRefresh.textContent).toBe("Refreshing project head…");
    expect(pendingRefresh.getAttribute("aria-busy")).toBe("true");
    expect(pendingRefresh.hasAttribute("disabled")).toBe(true);
    rerender(<MediaStudioProjectWorkspace client={client} accessToken={null}
      tenantId={null} principalId={null} projectReadbackBinding={bindProjectReadback(client, nextProject)}
      project={nextProject} revision={nextRevision}
      onRevisionObserved={onRevisionObserved} onAccessDenied={onAccessDenied} />);
    onRevisionObserved.mockClear();
    await act(async () => {
      pendingProject.reject(new MediaDevProjectTimelineError("ACCESS_DENIED", 403, "denied"));
      await pendingProject.promise.catch(() => undefined);
    });

    expect(onAccessDenied).not.toHaveBeenCalled();
    expect(onRevisionObserved).not.toHaveBeenCalled();
    expect(screen.getByRole("heading", { name: "Second cut" })).toBeTruthy();
    expect(screen.getByText("Current head: revision-b")).toBeTruthy();
    expect(screen.queryByText("Current project access was denied. Cached project data is hidden.")).toBeNull();
    expect(screen.getByRole("button", { name: "Refresh project head for Second cut" }).hasAttribute("disabled")).toBe(false);
  });

  it("ignores a refresh started on an older head after the host observes a newer revision", async () => {
    const pendingProject = deferred<{ scope: "DEV_ONLY"; project: DevProject; currentRevision: DevProjectRevision }>();
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(),
      getProject: vi.fn(() => pendingProject.promise),
      getRevision: vi.fn(),
      createTimeline: vi.fn(),
      editTimeline: vi.fn(),
      restoreRevision: vi.fn(),
    };
    const nextProject: DevProject = { ...project, headRevisionId: "revision-2" };
    const nextRevision: DevProjectRevision = {
      ...revision,
      revisionId: "revision-2",
      parentRevisionId: revision.revisionId,
    };
    const onRevisionObserved = vi.fn();
    const { rerender } = render(<MediaStudioProjectWorkspace client={client} accessToken={null}
      tenantId={null} principalId={null} projectReadbackBinding={bindProjectReadback(client)}
      project={project} revision={revision}
      onRevisionObserved={onRevisionObserved} onAccessDenied={vi.fn()} />);

    fireEvent.click(screen.getByRole("button", { name: "Refresh project head for First cut" }));
    rerender(<MediaStudioProjectWorkspace client={client} accessToken={null}
      tenantId={null} principalId={null} projectReadbackBinding={bindProjectReadback(client, nextProject)}
      project={nextProject} revision={nextRevision}
      onRevisionObserved={onRevisionObserved} onAccessDenied={vi.fn()} />);
    onRevisionObserved.mockClear();

    await act(async () => {
      pendingProject.resolve({ scope: "DEV_ONLY", project, currentRevision: revision });
      await pendingProject.promise;
    });

    expect(client.getRevision).not.toHaveBeenCalled();
    expect(onRevisionObserved).not.toHaveBeenCalled();
    expect(screen.getByText("Current head: revision-2")).toBeTruthy();
    expect(screen.getByTestId("readback-revision-id").textContent).toBe("revision-2");
    expect(screen.getByRole("button", { name: "Refresh project head for First cut" }).hasAttribute("disabled")).toBe(false);
  });

  it("does not publish a pending refresh after the project workspace unmounts", async () => {
    const pendingProject = deferred<{ scope: "DEV_ONLY"; project: DevProject; currentRevision: DevProjectRevision }>();
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(),
      getProject: vi.fn(() => pendingProject.promise),
      getRevision: vi.fn(),
      createTimeline: vi.fn(),
      editTimeline: vi.fn(),
      restoreRevision: vi.fn(),
    };
    const onRevisionObserved = vi.fn();
    const onAccessDenied = vi.fn();
    const { unmount } = render(<MediaStudioProjectWorkspace client={client} accessToken={null}
      tenantId={null} principalId={null} projectReadbackBinding={bindProjectReadback(client)}
      project={project} revision={revision}
      onRevisionObserved={onRevisionObserved} onAccessDenied={onAccessDenied} />);
    onRevisionObserved.mockClear();

    fireEvent.click(screen.getByRole("button", { name: "Refresh project head for First cut" }));
    unmount();
    await act(async () => {
      pendingProject.resolve({ scope: "DEV_ONLY", project, currentRevision: revision });
      await pendingProject.promise;
    });

    expect(client.getRevision).not.toHaveBeenCalled();
    expect(onRevisionObserved).not.toHaveBeenCalled();
    expect(onAccessDenied).not.toHaveBeenCalled();
  });

  it("keeps a mismatched head unknown and does not report it to the host", async () => {
    const nextProject: DevProject = { ...project, headRevisionId: "revision-2" };
    const mismatchedRevision: DevProjectRevision = { ...revision, revisionId: "revision-1" };
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(),
      getProject: vi.fn(async () => ({ scope: "DEV_ONLY" as const, project: nextProject, currentRevision: mismatchedRevision })),
      getRevision: vi.fn(),
      createTimeline: vi.fn(),
      editTimeline: vi.fn(),
      restoreRevision: vi.fn(),
    };
    const onRevisionObserved = vi.fn();

    render(<MediaStudioProjectWorkspace client={client} accessToken={null} tenantId={null} principalId={null}
      projectReadbackBinding={bindProjectReadback(client)}
      project={project} revision={revision} onRevisionObserved={onRevisionObserved} onAccessDenied={vi.fn()} />);
    onRevisionObserved.mockClear();
    const workspace = screen.getByRole("region", { name: "Selected project workspace" });
    fireEvent.click(within(workspace).getByRole("button", { name: "Refresh project head for First cut" }));

    await waitFor(() => expect(within(workspace)
      .getByText("The current project head is unknown. Refresh before making further changes.", { exact: true })
      .closest('[role="status"]')).not.toBeNull());
    expect(onRevisionObserved).not.toHaveBeenCalled();
    expect(client.getRevision).not.toHaveBeenCalled();
    expect(within(workspace).queryByTestId("readback-revision-id")).toBeNull();
    expect(within(workspace).queryByRole("heading", { name: "Project timeline workspace" })).toBeNull();
    expect(within(workspace).getByRole("button", { name: "Refresh project head for First cut" })).toBeTruthy();
  });

  it.each([401, 403])("hides cached project data after HTTP %i during head refresh", async (status) => {
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(),
      getProject: vi.fn(async () => { throw new MediaDevProjectTimelineError("ACCESS_DENIED", status, "denied"); }),
      getRevision: vi.fn(),
      createTimeline: vi.fn(),
      editTimeline: vi.fn(),
      restoreRevision: vi.fn(),
    };
    const onAccessDenied = vi.fn();

    render(<MediaStudioProjectWorkspace client={client} accessToken={null} tenantId={null} principalId={null}
      projectReadbackBinding={bindProjectReadback(client)}
      project={project} revision={revision} onRevisionObserved={vi.fn()} onAccessDenied={onAccessDenied} />);

    const workspace = screen.getByRole("region", { name: "Selected project workspace" });
    fireEvent.click(within(workspace).getByRole("button", { name: "Refresh project head for First cut" }));

    await waitFor(() => expect(onAccessDenied).toHaveBeenCalledOnce());
    expect(onAccessDenied).toHaveBeenCalledWith(project);
    expect(within(workspace).getByRole("status").textContent)
      .toBe("Current project access was denied. Cached project data is hidden.");
    expect(within(workspace).queryByText("Current head: revision-1")).toBeNull();
    expect(within(workspace).queryByText("Read back exact revision:")).toBeNull();
    expect(within(workspace).queryByTestId("readback-revision-id")).toBeNull();
    expect(within(workspace).queryByRole("heading", { name: "Project timeline workspace" })).toBeNull();
  });

  it("hides cached project data and timeline actions after the caller client changes until a fresh readback is bound", () => {
    const originalClient: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(),
      getProject: vi.fn(),
      getRevision: vi.fn(),
      createTimeline: vi.fn(),
      editTimeline: vi.fn(),
      restoreRevision: vi.fn(),
    };
    const nextClient: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(),
      getProject: vi.fn(),
      getRevision: vi.fn(),
      createTimeline: vi.fn(),
      editTimeline: vi.fn(),
      restoreRevision: vi.fn(),
    };
    const oldCaller = { accessToken: "token-a", tenantId: "tenant-a", principalId: "principal-a" };
    const nextCaller = { accessToken: "token-b", tenantId: "tenant-b", principalId: "principal-b" };
    const { rerender } = render(<MediaStudioProjectWorkspace client={originalClient} {...oldCaller}
      projectReadbackBinding={bindProjectReadback(originalClient, project, oldCaller)}
      project={project} revision={revision} onRevisionObserved={vi.fn()} onAccessDenied={vi.fn()} />);

    rerender(<MediaStudioProjectWorkspace client={nextClient} {...nextCaller}
      projectReadbackBinding={bindProjectReadback(originalClient, project, oldCaller)}
      project={project} revision={revision} onRevisionObserved={vi.fn()} onAccessDenied={vi.fn()} />);

    expect(screen.getByRole("status").textContent)
      .toBe("Project data is hidden until the current caller confirms this project with a fresh owner readback.");
    expect(screen.queryByRole("heading", { name: "First cut" })).toBeNull();
    expect(screen.queryByRole("heading", { name: "Project timeline workspace" })).toBeNull();
    expect(nextClient.getProject).not.toHaveBeenCalled();
    expect(nextClient.createTimeline).not.toHaveBeenCalled();
    expect(nextClient.editTimeline).not.toHaveBeenCalled();

    const nextProject: DevProject = {
      ...project,
      tenantId: nextCaller.tenantId,
      workspaceId: "workspace-b",
      ownerPrincipalId: nextCaller.principalId,
      projectId: "project-b",
      title: "Second cut",
      headRevisionId: "revision-b",
    };
    const nextRevision: DevProjectRevision = {
      ...revision,
      tenantId: nextProject.tenantId,
      projectId: nextProject.projectId,
      revisionId: nextProject.headRevisionId,
    };
    rerender(<MediaStudioProjectWorkspace client={nextClient} {...nextCaller}
      projectReadbackBinding={bindProjectReadback(nextClient, nextProject, nextCaller)}
      project={nextProject} revision={nextRevision} onRevisionObserved={vi.fn()} onAccessDenied={vi.fn()} />);

    expect(screen.getByRole("heading", { name: "Second cut" })).toBeTruthy();
    expect(screen.getByRole("heading", { name: "Project timeline workspace" })).toBeTruthy();
  });
});
