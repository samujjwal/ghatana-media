import type { DevProject, DevProjectRevision } from "@audio-video/client/dev-project-timeline";

/**
 * A small, NON-secret pointer to the last opened project so the page can show its encrypted offline drafts after a
 * reload while the host (and the page's own bearer token) is unreachable. It never contains a token or a draft: only
 * identifiers and the last observed head. Drafts themselves live encrypted in IndexedDB; the key is a non-extractable
 * browser-held WebCrypto key. Replay always needs a fresh token and a fresh host read.
 */
export interface OfflineWorkspacePointer {
  readonly v: 1;
  readonly principalId: string;
  readonly project: DevProject;
  readonly timelineIds: readonly string[];
}

export const OFFLINE_WORKSPACE_KEY = "ghatana-media-dev-offline-workspace-v1";
const ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
const text = (value: unknown): value is string => typeof value === "string" && value.length > 0 && value.length <= 400;
const id = (value: unknown): value is string => typeof value === "string" && ID.test(value);

function workspacePointer(value: Partial<OfflineWorkspacePointer>): OfflineWorkspacePointer | null {
  const { principalId, project, timelineIds } = value;
  if (value.v !== 1 || !text(principalId) || !project || !text(project.tenantId) || !id(project.projectId)
    || !text(project.workspaceId) || !text(project.ownerPrincipalId) || typeof project.title !== "string"
    || !id(project.headRevisionId) || !Array.isArray(timelineIds) || !timelineIds.every(id)
    || new Set(timelineIds).size !== timelineIds.length) return null;
  return {
    v: 1, principalId, timelineIds,
    project: { tenantId: project.tenantId, projectId: project.projectId, workspaceId: project.workspaceId,
      ownerPrincipalId: project.ownerPrincipalId, title: project.title, headRevisionId: project.headRevisionId },
  };
}

export function readOfflineWorkspacePointer(storage: Pick<Storage, "getItem"> | undefined = safeStorage()): OfflineWorkspacePointer | null {
  try {
    const raw = storage?.getItem(OFFLINE_WORKSPACE_KEY);
    if (!raw) return null;
    return workspacePointer(JSON.parse(raw) as Partial<OfflineWorkspacePointer>);
  } catch { return null; }
}

export function writeOfflineWorkspacePointer(pointer: OfflineWorkspacePointer, storage: Pick<Storage, "setItem"> | undefined = safeStorage()): void {
  try {
    const metadata = workspacePointer(pointer);
    if (metadata) storage?.setItem(OFFLINE_WORKSPACE_KEY, JSON.stringify(metadata));
  } catch { /* storage unavailable: the pointer is a convenience */ }
}

/** Remove only the departing identity's restore pointer. Encrypted drafts and keys remain
 * available for a later verified sign-in by that owner. */
export function clearOfflineWorkspacePointer(
  owner: { readonly tenantId: string; readonly principalId: string; readonly workspaceId: string },
  storage: Pick<Storage, "getItem" | "removeItem"> | undefined = safeStorage(),
): void {
  try {
    const pointer = readOfflineWorkspacePointer(storage);
    if (pointer && pointer.principalId === owner.principalId && pointer.project.tenantId === owner.tenantId
      && pointer.project.workspaceId === owner.workspaceId) storage?.removeItem(OFFLINE_WORKSPACE_KEY);
  } catch { /* storage unavailable */ }
}

/** A newly verified session must not leave another identity's offline shortcut behind. */
export function clearForeignOfflineWorkspacePointer(
  owner: { readonly tenantId: string; readonly principalId: string; readonly workspaceId: string },
  storage: Pick<Storage, "getItem" | "removeItem"> | undefined = safeStorage(),
): void {
  const pointer = readOfflineWorkspacePointer(storage);
  if (!pointer) return;
  if (pointer.principalId !== owner.principalId || pointer.project.tenantId !== owner.tenantId
    || pointer.project.workspaceId !== owner.workspaceId) {
    clearOfflineWorkspacePointer({ tenantId: pointer.project.tenantId, principalId: pointer.principalId,
      workspaceId: pointer.project.workspaceId }, storage);
  }
}

/** A mutation receipt can be replayed after the project head has advanced. */
export function observesOfflineHead(project: DevProject, revision: DevProjectRevision, currentRead: boolean): boolean {
  return project.tenantId === revision.tenantId && project.projectId === revision.projectId
    && (currentRead || project.headRevisionId === revision.revisionId
      || project.headRevisionId === revision.parentRevisionId);
}

/** The revision stub the offline panel needs (timeline choices and the base head). Contains no timeline content. */
export function restoredRevision(pointer: OfflineWorkspacePointer): DevProjectRevision {
  return {
    tenantId: pointer.project.tenantId, projectId: pointer.project.projectId, revisionId: pointer.project.headRevisionId,
    parentRevisionId: null,
    timelines: pointer.timelineIds.map((timelineId) => ({ semanticVersionId: "restored", graph: { timelineId, scenes: [], tracks: [], clips: [] } })),
  };
}

function safeStorage(): Storage | undefined { try { return globalThis.localStorage; } catch { return undefined; } }
