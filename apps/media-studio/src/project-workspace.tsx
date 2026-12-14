import React from "react";
import { MediaDevProjectTimelineError } from "@audio-video/client/dev-project-timeline";
import { DevProjectTimelineWorkspaceScreen, type DevProjectTimelineWorkspacePort } from "@audio-video/ui/screens";
import type {
  DevProject,
  DevProjectRevision,
} from "@audio-video/client/dev-project-timeline";
import { createMediaStudioDevProjectOutputsPort } from "./dev-project-outputs-client";

const STUDIO_TIMELINE_SCOPE_NOTICE = "Media verifies the OIDC bearer and resolves current Shared workspace membership for each timeline operation. This editor remains DEV_ONLY and does not establish production authority.";

export interface MediaStudioProjectWorkspaceProps {
  readonly client: DevProjectTimelineWorkspacePort;
  readonly accessToken: string | null;
  readonly getAccessToken?: () => string | null | Promise<string | null>;
  readonly tenantId: string | null;
  readonly principalId: string | null;
  readonly projectReadbackBinding: MediaStudioProjectReadbackBinding;
  readonly project: DevProject;
  readonly revision: DevProjectRevision;
  readonly onRevisionObserved: (project: DevProject, revision: DevProjectRevision) => void;
  readonly onAccessDenied: (project: DevProject) => void;
}

/** Identifies the authenticated caller and exact project whose owner readback populated this workspace. */
export interface MediaStudioProjectReadbackBinding {
  readonly client: DevProjectTimelineWorkspacePort;
  readonly accessToken: string | null;
  readonly tenantId: string | null;
  readonly principalId: string | null;
  readonly projectId: string;
  readonly workspaceId: string;
  readonly ownerPrincipalId: string;
}

/** Composes the authenticated host's exact project readback with the existing DEV_ONLY timeline editor. */
export function MediaStudioProjectWorkspace({ client, accessToken, getAccessToken, tenantId, principalId, projectReadbackBinding, project, revision, onRevisionObserved, onAccessDenied }: MediaStudioProjectWorkspaceProps): React.ReactElement {
  const [refreshing, setRefreshing] = React.useState(false);
  const [refreshMessage, setRefreshMessage] = React.useState("");
  const [accessDenied, setAccessDenied] = React.useState(false);
  // A parent refresh that advances the exact head must reset the timeline's revision-local view/history.
  const [timelineHeadRefreshVersion, setTimelineHeadRefreshVersion] = React.useState(0);
  const refreshGeneration = React.useRef(0);
  const currentHeadRef = React.useRef({
    projectId: project.projectId,
    headRevisionId: project.headRevisionId,
    revisionId: revision.revisionId,
  });
  currentHeadRef.current = {
    projectId: project.projectId,
    headRevisionId: project.headRevisionId,
    revisionId: revision.revisionId,
  };
  const accessTokenProvider = React.useMemo(() => getAccessToken ?? (() => accessToken), [getAccessToken, accessToken]);
  React.useEffect(() => {
    refreshGeneration.current += 1;
    setRefreshing(false);
    setAccessDenied(false);
    setRefreshMessage("");
    return () => {
      refreshGeneration.current += 1;
    };
  }, [client, accessToken, tenantId, principalId, project.projectId, project.tenantId,
    project.workspaceId, project.ownerPrincipalId, project.headRevisionId, revision.revisionId]);
  const outputs = React.useMemo(
    () => createMediaStudioDevProjectOutputsPort(accessTokenProvider, tenantId, principalId, fetch, window.location.origin),
    [accessTokenProvider, tenantId, principalId],
  );
  const hasCurrentProjectReadback = projectReadbackBinding.client === client
    && projectReadbackBinding.accessToken === accessToken
    && projectReadbackBinding.tenantId === tenantId
    && projectReadbackBinding.principalId === principalId
    && projectReadbackBinding.projectId === project.projectId
    && projectReadbackBinding.workspaceId === project.workspaceId
    && projectReadbackBinding.ownerPrincipalId === project.ownerPrincipalId;

  const refreshProjectHead = async (): Promise<void> => {
    if (refreshing) return;
    const generation = ++refreshGeneration.current;
    const requestedHead = currentHeadRef.current;
    const isCurrent = (): boolean => refreshGeneration.current === generation
      && currentHeadRef.current.projectId === requestedHead.projectId
      && currentHeadRef.current.headRevisionId === requestedHead.headRevisionId
      && currentHeadRef.current.revisionId === requestedHead.revisionId;
    setRefreshing(true);
    setRefreshMessage("Refreshing the current project head…");
    try {
      const observed = await client.getProject(project.projectId);
      if (!isCurrent()) return;
      if (observed.scope !== "DEV_ONLY"
        || observed.project.projectId !== project.projectId
        || observed.project.tenantId !== project.tenantId
        || observed.project.workspaceId !== project.workspaceId
        || observed.project.ownerPrincipalId !== project.ownerPrincipalId
        || observed.project.headRevisionId !== observed.currentRevision.revisionId) {
        throw new Error("The current project head did not match this workspace.");
      }
      const exact = await client.getRevision(project.projectId, observed.currentRevision.revisionId);
      if (!isCurrent()) return;
      if (exact.scope !== "DEV_ONLY"
        || exact.revision.projectId !== project.projectId
        || exact.revision.tenantId !== project.tenantId
        || exact.revision.revisionId !== observed.project.headRevisionId) {
        throw new Error("The exact current project revision could not be confirmed.");
      }
      if (project.headRevisionId !== exact.revision.revisionId
        || revision.revisionId !== exact.revision.revisionId) {
        setTimelineHeadRefreshVersion((version) => version + 1);
      }
      onRevisionObserved(observed.project, exact.revision);
      setRefreshMessage(`Current project head refreshed at revision ${exact.revision.revisionId}.`);
    } catch (error) {
      if (!isCurrent()) return;
      if (error instanceof MediaDevProjectTimelineError && (error.status === 401 || error.status === 403)) {
        setAccessDenied(true);
        onAccessDenied(project);
        return;
      }
      setRefreshMessage("The current project head is unknown. Refresh before making further changes.");
    } finally {
      if (isCurrent()) setRefreshing(false);
    }
  };

  return <section aria-label="Selected project workspace">
    {!hasCurrentProjectReadback
      ? <p role="status" aria-live="polite">Project data is hidden until the current caller confirms this project with a fresh owner readback.</p>
      : accessDenied
      ? <p role="status" aria-live="polite">Current project access was denied. Cached project data is hidden.</p>
      : <>
        <header className="media-studio-project-workspace-header">
          <h2>{project.title}</h2>
          <button className="media-studio-project-head-refresh" type="button" onClick={() => void refreshProjectHead()} disabled={refreshing} aria-busy={refreshing}
            aria-label={`${refreshing ? "Refreshing" : "Refresh"} project head for ${project.title}`}>
            {refreshing ? "Refreshing project head…" : "Refresh project head"}
          </button>
        </header>
        <p>Current head: {project.headRevisionId}</p>
        <p>Read back exact revision: <span className="media-studio-project-revision-id" data-testid="readback-revision-id">{revision.revisionId}</span></p>
        {refreshMessage && <p role="status" aria-live="polite">{refreshMessage}</p>}
        <DevProjectTimelineWorkspaceScreen key={timelineHeadRefreshVersion} client={client} outputs={outputs} project={project} revision={revision}
          onRevisionObserved={onRevisionObserved} scopeNotice={STUDIO_TIMELINE_SCOPE_NOTICE} />
      </>}
  </section>;
}
