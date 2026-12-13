import type {
  DevProjectListRecord,
  DevProjectRead,
  DevRevisionRead,
  MediaDevProjectTimelineClient,
} from "@audio-video/client/dev-project-timeline";

export type CurrentProjectReadbackClient = Pick<MediaDevProjectTimelineClient, "getProject" | "getRevision">;

/** A host context is current only for the exact client instance that fetched it. */
export function isCurrentHostContextClient(currentClient: object | null, contextClient: object | null): boolean {
  return currentClient !== null && currentClient === contextClient;
}

/** Stops an old caller's project read before a later request or UI update can use it. */
export async function readProjectForCurrentClient(
  client: CurrentProjectReadbackClient,
  getCurrentClient: () => CurrentProjectReadbackClient | null,
  projectId: string,
): Promise<{ readonly read: DevProjectRead; readonly exact: DevRevisionRead } | null> {
  const read = await client.getProject(projectId);
  if (!isCurrentHostContextClient(getCurrentClient(), client)) return null;
  const exact = await client.getRevision(projectId, read.currentRevision.revisionId);
  if (!isCurrentHostContextClient(getCurrentClient(), client)) return null;
  return { read, exact };
}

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

/** An exact owner-scoped read may be requested when listing is unavailable, but only in the current confirmed DEV workspace. */
export function canInspectDevProjectById(
  projectId: string,
  acceptedWorkspaceId: string | null,
  devWorkspaceId: string | undefined,
  currentHostClient: boolean,
): boolean {
  return Boolean(currentHostClient && projectId.trim() && acceptedWorkspaceId
    && acceptedWorkspaceId === devWorkspaceId);
}
