// @vitest-environment jsdom
import React from "react";
import { render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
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
      project={project} revision={revision} onRevisionObserved={vi.fn()} />);

    expect(screen.queryAllByRole("main")).toHaveLength(0);
    expect(screen.getByRole("region", { name: "Selected project workspace" })).toBeTruthy();
    expect(screen.getByText("Read back exact revision: revision-1")).toBeTruthy();
    expect(screen.getByRole("heading", { name: "Project timeline workspace" })).toBeTruthy();
    expect(screen.getByLabelText("Timeline ID")).toBeTruthy();
    expect(screen.getByText(/DEV_ONLY · NOT_ADMITTED/)).toBeTruthy();
    expect(screen.getByRole("heading", { name: "Render and review · DEV_ONLY" })).toBeTruthy();
    expect(screen.getByRole("button", { name: "Open review case" })).toBeTruthy();
  });
});
