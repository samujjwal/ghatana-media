// @vitest-environment jsdom
import React from "react";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { MediaDevProjectTimelineError } from "@audio-video/client/dev-project-timeline";
import type { DevProject, DevProjectRevision } from "@audio-video/client/dev-project-timeline";
import type { DevProjectTimelineWorkspacePort } from "@audio-video/ui/screens";
import { MediaStudioProjectWorkspace } from "../src/project-workspace";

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

afterEach(cleanup);

describe("Media Studio selected project workspace", () => {
  it("connects the host's exact project revision to the existing timeline editor", () => {
    const client: DevProjectTimelineWorkspacePort = {
      getProjectSourceArtifact: vi.fn(),
      getProject: vi.fn(),
      getRevision: vi.fn(),
      createTimeline: vi.fn(),
      editTimeline: vi.fn(),
      restoreRevision: vi.fn(),
    };

    render(<MediaStudioProjectWorkspace client={client} accessToken={null} tenantId={null} principalId={null}
      project={project} revision={revision} onRevisionObserved={vi.fn()} onAccessDenied={vi.fn()} />);

    expect(screen.queryAllByRole("main")).toHaveLength(0);
    expect(screen.getByRole("region", { name: "Selected project workspace" })).toBeTruthy();
    expect(screen.getByText("Read back exact revision: revision-1")).toBeTruthy();
    expect(screen.getByRole("heading", { name: "Project timeline workspace" })).toBeTruthy();
    expect(screen.getByLabelText("Timeline ID")).toBeTruthy();
    expect(screen.getByText(/DEV_ONLY · NOT_ADMITTED/)).toBeTruthy();
    expect(screen.getByRole("heading", { name: "Render and review · DEV_ONLY" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "Open review case" })).toBeTruthy();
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
    const onRevisionObserved = vi.fn();

    render(<MediaStudioProjectWorkspace client={client} accessToken={null} tenantId={null} principalId={null}
      project={project} revision={revision} onRevisionObserved={onRevisionObserved} onAccessDenied={vi.fn()} />);

    const workspace = screen.getByRole("region", { name: "Selected project workspace" });
    const refresh = within(workspace).getByRole("button", { name: "Refresh project head" });
    expect(refresh.tagName).toBe("BUTTON");
    expect(refresh.getAttribute("type")).toBe("button");
    refresh.focus();
    expect(document.activeElement).toBe(refresh);
    fireEvent.click(refresh);

    await waitFor(() => expect(onRevisionObserved).toHaveBeenCalledWith(nextProject, nextRevision));
    expect(client.getProject).toHaveBeenCalledWith(project.projectId);
    expect(client.getRevision).toHaveBeenCalledWith(project.projectId, nextRevision.revisionId);
    expect(within(workspace).getByText("Current project head refreshed at revision revision-2.", { exact: true })
      .closest('[role="status"]')).not.toBeNull();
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
      project={project} revision={revision} onRevisionObserved={onRevisionObserved} onAccessDenied={vi.fn()} />);
    onRevisionObserved.mockClear();
    const workspace = screen.getByRole("region", { name: "Selected project workspace" });
    fireEvent.click(within(workspace).getByRole("button", { name: "Refresh project head" }));

    await waitFor(() => expect(within(workspace)
      .getByText("The current project head is unknown. Refresh before making further changes.", { exact: true })
      .closest('[role="status"]')).not.toBeNull());
    expect(onRevisionObserved).not.toHaveBeenCalled();
    expect(client.getRevision).not.toHaveBeenCalled();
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
      project={project} revision={revision} onRevisionObserved={vi.fn()} onAccessDenied={onAccessDenied} />);

    const workspace = screen.getByRole("region", { name: "Selected project workspace" });
    fireEvent.click(within(workspace).getByRole("button", { name: "Refresh project head" }));

    await waitFor(() => expect(onAccessDenied).toHaveBeenCalledOnce());
    expect(onAccessDenied).toHaveBeenCalledWith(project);
    expect(within(workspace).getByRole("status").textContent)
      .toBe("Current project access was denied. Cached project data is hidden.");
    expect(within(workspace).queryByText("Current head: revision-1")).toBeNull();
    expect(within(workspace).queryByText("Read back exact revision: revision-1")).toBeNull();
    expect(within(workspace).queryByRole("heading", { name: "Project timeline workspace" })).toBeNull();
  });
});
