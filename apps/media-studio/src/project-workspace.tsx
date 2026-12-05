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
  const outputs = React.useMemo(
    () => createMediaStudioDevProjectOutputsPort(accessToken, tenantId, principalId, fetch),
    [accessToken, tenantId, principalId],
  );
  return <section aria-label="Selected project workspace">
    <h2>{project.title}</h2>
    <p>Current head: {project.headRevisionId}</p>
    <p>Read back exact revision: {revision.revisionId}</p>
    <DevProjectTimelineWorkspaceScreen client={client} outputs={outputs} project={project} revision={revision}
      onRevisionObserved={onRevisionObserved} />
  </section>;
}
