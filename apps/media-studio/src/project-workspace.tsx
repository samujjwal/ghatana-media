import React from "react";
import { DevProjectTimelineWorkspaceScreen, type DevProjectTimelineWorkspacePort } from "@audio-video/ui/screens";
import type {
  DevProject,
  DevProjectRevision,
} from "@audio-video/client/dev-project-timeline";
import { createMediaStudioDevProjectOutputsPort } from "./dev-project-outputs-client";

export interface MediaStudioProjectWorkspaceProps {
  readonly client: DevProjectTimelineWorkspacePort;
  readonly accessToken: string | null;
  readonly tenantId: string | null;
  readonly principalId: string | null;
  readonly project: DevProject;
  readonly revision: DevProjectRevision;
  readonly onRevisionObserved: (project: DevProject, revision: DevProjectRevision) => void;
}

/** Composes the authenticated host's exact project readback with the existing DEV_ONLY timeline editor. */
export function MediaStudioProjectWorkspace({ client, accessToken, tenantId, principalId, project, revision, onRevisionObserved }: MediaStudioProjectWorkspaceProps): React.ReactElement {
  const [refreshing, setRefreshing] = React.useState(false);
  const [refreshMessage, setRefreshMessage] = React.useState("");
  const outputs = React.useMemo(
    () => createMediaStudioDevProjectOutputsPort(accessToken, tenantId, principalId, fetch),
    [accessToken, tenantId, principalId],
  );

  const refreshProjectHead = async (): Promise<void> => {
    if (refreshing) return;
    setRefreshing(true);
    setRefreshMessage("Refreshing the current project head…");
    try {
      const observed = await client.getProject(project.projectId);
      if (observed.scope !== "DEV_ONLY"
        || observed.project.projectId !== project.projectId
        || observed.project.tenantId !== project.tenantId
        || observed.project.workspaceId !== project.workspaceId
        || observed.project.ownerPrincipalId !== project.ownerPrincipalId
        || observed.project.headRevisionId !== observed.currentRevision.revisionId) {
        throw new Error("The current project head did not match this workspace.");
      }
      const exact = await client.getRevision(project.projectId, observed.currentRevision.revisionId);
      if (exact.scope !== "DEV_ONLY"
        || exact.revision.projectId !== project.projectId
        || exact.revision.tenantId !== project.tenantId
        || exact.revision.revisionId !== observed.project.headRevisionId) {
        throw new Error("The exact current project revision could not be confirmed.");
      }
      onRevisionObserved(observed.project, exact.revision);
      setRefreshMessage(`Current project head refreshed at revision ${exact.revision.revisionId}.`);
    } catch {
      setRefreshMessage("The current project head is unknown. Refresh before making further changes.");
    } finally {
      setRefreshing(false);
    }
  };

  return <section aria-label="Selected project workspace">
    <header className="media-studio-project-workspace-header">
      <h2>{project.title}</h2>
      <button className="media-studio-project-head-refresh" type="button" onClick={() => void refreshProjectHead()} disabled={refreshing} aria-busy={refreshing}>
        {refreshing ? "Refreshing project head…" : "Refresh project head"}
      </button>
    </header>
    <p>Current head: {project.headRevisionId}</p>
    <p>Read back exact revision: {revision.revisionId}</p>
    {refreshMessage && <p role="status" aria-live="polite">{refreshMessage}</p>}
    <DevProjectTimelineWorkspaceScreen client={client} outputs={outputs} project={project} revision={revision}
      onRevisionObserved={onRevisionObserved} />
  </section>;
}
