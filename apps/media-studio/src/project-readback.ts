import type {
  DevProject,
  DevProjectRevision,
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

export function matchesProjectHead(project: DevProject, revision: DevProjectRevision): boolean {
  return project.projectId === revision.projectId && project.tenantId === revision.tenantId
    && Boolean(project.headRevisionId.trim()) && project.headRevisionId === revision.revisionId;
}

/** Both reads of an immutable revision must describe the same state. */
export function matchesExactProjectRevision(left: DevProjectRevision, right: DevProjectRevision): boolean {
  const equal = (a: unknown, b: unknown): boolean => {
    if (a === b) return true;
    if (Array.isArray(a) || Array.isArray(b)) {
      return Array.isArray(a) && Array.isArray(b) && a.length === b.length
        && a.every((value, index) => equal(value, b[index]));
    }
    if (!a || !b || typeof a !== "object" || typeof b !== "object") return false;
    const first = a as Record<string, unknown>;
    const second = b as Record<string, unknown>;
    const keys = Object.keys(first);
    return keys.length === Object.keys(second).length
      && keys.every((key) => Object.prototype.hasOwnProperty.call(second, key) && equal(first[key], second[key]));
  };
  return equal(left, right);
}

/** Stops an old caller's project read before a later request or UI update can use it. */
export async function readProjectForCurrentClient(
  client: CurrentProjectReadbackClient,
  getCurrentClient: () => CurrentProjectReadbackClient | null,
  projectId: string,
  expected?: Pick<DevProject, "tenantId" | "workspaceId">,
): Promise<{ readonly read: DevProjectRead; readonly exact: DevRevisionRead } | null> {
  const read = await client.getProject(projectId);
  if (!isCurrentHostContextClient(getCurrentClient(), client)) return null;
  if (read.scope !== "DEV_ONLY" || read.project.projectId !== projectId
    || (expected && (read.project.tenantId !== expected.tenantId || read.project.workspaceId !== expected.workspaceId))
    || !matchesProjectHead(read.project, read.currentRevision)) {
    throw new Error("Project head does not match the requested workspace and revision.");
  }
  const exact = await client.getRevision(projectId, read.currentRevision.revisionId);
  if (!isCurrentHostContextClient(getCurrentClient(), client)) return null;
  if (exact.scope !== "DEV_ONLY" || !matchesProjectHead(read.project, exact.revision)
    || !matchesExactProjectRevision(read.currentRevision, exact.revision)) {
    throw new Error("Exact project revision does not match the observed head.");
  }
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
