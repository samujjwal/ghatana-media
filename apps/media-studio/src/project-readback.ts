import type { DevProjectListRecord } from "@audio-video/client/dev-project-timeline";

/** DEV_ONLY reads are enabled only for rows observed in the same confirmed DEV workspace. */
export function canOpenObservedDevProject(
  projectId: string,
  acceptedWorkspaceId: string | null,
  devWorkspaceId: string | undefined,
  observedProjects: readonly DevProjectListRecord[] | undefined,
): boolean {
  return Boolean(acceptedWorkspaceId && acceptedWorkspaceId === devWorkspaceId
    && observedProjects?.some((project) => project.projectId === projectId && project.workspaceId === acceptedWorkspaceId));
}
