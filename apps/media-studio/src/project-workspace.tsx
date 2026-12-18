import React from "react";
import { MediaDevProjectTimelineError } from "@audio-video/client/dev-project-timeline";
import { DevAnimationPanel, DevProjectTimelineWorkspaceScreen, type DevAnimationPort, type DevProjectTimelineWorkspacePort } from "@audio-video/ui/screens";
import type {
  DevProject,
  DevProjectRevision,
} from "@audio-video/client/dev-project-timeline";
import type { MediaCanonicalClient } from "@audio-video/client/canonical-operations";
import { createMediaStudioDevProjectOutputsPort } from "./dev-project-outputs-client";
import { matchesExactProjectRevision, matchesProjectHead } from "./project-readback";
import { J18PreparationInspector } from "./j18-preparation-inspector";
import { J18FinalRenderPanel } from "./j18-final-render-panel";
import type { StudioExportClient } from "./j18-published-export";
import { MediaDevOnlyRenderExportClient } from "@audio-video/client/dev-render-export";
import type { DeliveryRead } from "./j22-delivery-readback";
import { ProjectTimelinePreview } from "./project-timeline-preview";
import { createStudioAnimationPort } from "./dev-animation-port";
import { StudioTrackedRegionEditor } from "./studio-tracked-region-editor";
import { StudioCreativeOutputs } from "./studio-creative-outputs";
import { StudioRigPreview } from "./studio-rig-preview";

const STUDIO_TIMELINE_SCOPE_NOTICE = "Media verifies the OIDC bearer and resolves current Shared workspace membership for each timeline operation. This editor remains DEV_ONLY and does not establish production authority.";

function StudioAnimationWorkspace({ animation }: { readonly animation: DevAnimationPort }): React.ReactElement {
  const [opened, setOpened] = React.useState(false);
  return <details onToggle={(event) => { if (event.currentTarget.open) setOpened(true); }}>
    <summary>2D animation workspace</summary>
    <p>Animation creates a separate registered artifact. Attach it to a timeline explicitly.</p>
    {opened && <DevAnimationPanel animation={animation} />}
  </details>;
}

export interface MediaStudioProjectWorkspaceProps {
  readonly client: DevProjectTimelineWorkspacePort;
  readonly accessToken: string | null;
  readonly getAccessToken?: () => string | null | Promise<string | null>;
  readonly canonicalClient?: Pick<MediaCanonicalClient, "prepareJ18FinalRenderJob" | "submitPreparedFinalRenderJob" | "getFinalRenderJobReadback"> | null;
  readonly tenantId: string | null;
  readonly principalId: string | null;
  readonly projectReadbackBinding: MediaStudioProjectReadbackBinding;
  readonly project: DevProject;
  readonly revision: DevProjectRevision;
  readonly onRevisionObserved: (project: DevProject, revision: DevProjectRevision) => void;
  readonly onAccessDenied: (project: DevProject) => void;
  readonly onInspectJob?: (jobId: string) => void;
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

interface RefreshAnnouncementBinding {
  readonly client: DevProjectTimelineWorkspacePort;
  readonly accessToken: string | null;
  readonly getAccessToken: (() => string | null | Promise<string | null>) | undefined;
  readonly tenantId: string | null;
  readonly principalId: string | null;
  readonly projectId: string;
  readonly projectTenantId: string;
  readonly workspaceId: string;
  readonly ownerPrincipalId: string;
  readonly headRevisionId: string;
  readonly revisionId: string;
}

function sameRefreshAnnouncementBinding(left: RefreshAnnouncementBinding, right: RefreshAnnouncementBinding): boolean {
  return left.client === right.client
    && left.accessToken === right.accessToken
    && left.getAccessToken === right.getAccessToken
    && left.tenantId === right.tenantId
    && left.principalId === right.principalId
    && left.projectId === right.projectId
    && left.projectTenantId === right.projectTenantId
    && left.workspaceId === right.workspaceId
    && left.ownerPrincipalId === right.ownerPrincipalId
    && left.headRevisionId === right.headRevisionId
    && left.revisionId === right.revisionId;
}

/** Composes the authenticated host's exact project readback with the existing DEV_ONLY timeline editor. */
export function MediaStudioProjectWorkspace({ client, accessToken, getAccessToken, canonicalClient, tenantId, principalId, projectReadbackBinding, project, revision, onRevisionObserved, onAccessDenied, onInspectJob }: MediaStudioProjectWorkspaceProps): React.ReactElement {
  const [refreshing, setRefreshing] = React.useState(false);
  const [refreshMessage, setRefreshMessage] = React.useState("");
  const [unknownHead, setUnknownHead] = React.useState(false);
  const [accessDenied, setAccessDenied] = React.useState(false);
  // A parent refresh that advances the exact head must reset the timeline's revision-local view/history.
  const [timelineHeadRefreshVersion, setTimelineHeadRefreshVersion] = React.useState(0);
  const refreshGeneration = React.useRef(0);
  const preservedRefreshAnnouncement = React.useRef<RefreshAnnouncementBinding | null>(null);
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
  const currentRefreshAnnouncementBinding: RefreshAnnouncementBinding = {
    client, accessToken, getAccessToken, tenantId, principalId,
    projectId: project.projectId, projectTenantId: project.tenantId, workspaceId: project.workspaceId,
    ownerPrincipalId: project.ownerPrincipalId, headRevisionId: project.headRevisionId, revisionId: revision.revisionId,
  };
  React.useEffect(() => {
    refreshGeneration.current += 1;
    setRefreshing(false);
    setAccessDenied(false);
    setUnknownHead(false);
    const previousRefreshAnnouncement = preservedRefreshAnnouncement.current;
    if (previousRefreshAnnouncement && sameRefreshAnnouncementBinding(previousRefreshAnnouncement, currentRefreshAnnouncementBinding)) {
      preservedRefreshAnnouncement.current = null;
    } else {
      setRefreshMessage("");
    }
    return () => {
      refreshGeneration.current += 1;
    };
  }, [client, accessToken, getAccessToken, tenantId, principalId, project.projectId, project.tenantId,
    project.workspaceId, project.ownerPrincipalId, project.headRevisionId, revision.revisionId]);
  const outputs = React.useMemo(
    () => createMediaStudioDevProjectOutputsPort(accessTokenProvider, tenantId, principalId, fetch, window.location.origin),
    [accessTokenProvider, tenantId, principalId],
  );
  const contentReader = React.useMemo(() => outputs.readArtifactContent
    ? { readArtifactContent: outputs.readArtifactContent } : undefined, [outputs]);
  const animation = React.useMemo(() => tenantId && principalId && accessToken && outputs.readArtifactContent
    ? createStudioAnimationPort(accessTokenProvider, tenantId, outputs.readArtifactContent) : null,
  [tenantId, principalId, accessToken, accessTokenProvider, outputs]);
  const exportClient = React.useMemo<StudioExportClient | undefined>(() => {
    if (!tenantId || !principalId || !accessToken
      || !["localhost", "127.0.0.1", "[::1]"].includes(window.location.hostname.toLowerCase())) return undefined;
    const client = new MediaDevOnlyRenderExportClient({
      baseUrl: window.location.origin, tenantId, defaultHeaders: { "X-Principal-Id": principalId },
      getAccessToken: async () => (await accessTokenProvider()) ?? undefined,
    });
    return client;
  }, [tenantId, principalId, accessToken, accessTokenProvider]);
  const deliveryRead = React.useMemo<DeliveryRead | undefined>(() => exportClient
    ? (requestId, signal) => exportClient.getExport(requestId, signal) : undefined, [exportClient]);
  const hasCurrentProjectReadback = projectReadbackBinding.client === client
    && projectReadbackBinding.accessToken === accessToken
    && projectReadbackBinding.tenantId === tenantId
    && projectReadbackBinding.principalId === principalId
    && projectReadbackBinding.projectId === project.projectId
    && projectReadbackBinding.workspaceId === project.workspaceId
    && projectReadbackBinding.ownerPrincipalId === project.ownerPrincipalId
    && (tenantId === null || project.tenantId === tenantId)
    && matchesProjectHead(project, revision);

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
        || !matchesProjectHead(observed.project, observed.currentRevision)) {
        throw new Error("The current project head did not match this workspace.");
      }
      const exact = await client.getRevision(project.projectId, observed.currentRevision.revisionId);
      if (!isCurrent()) return;
      if (exact.scope !== "DEV_ONLY"
        || exact.revision.projectId !== project.projectId
        || exact.revision.tenantId !== project.tenantId
        || exact.revision.revisionId !== observed.project.headRevisionId
        || !matchesExactProjectRevision(observed.currentRevision, exact.revision)) {
        throw new Error("The exact current project revision could not be confirmed.");
      }
      if (project.headRevisionId !== exact.revision.revisionId
        || revision.revisionId !== exact.revision.revisionId) {
        setTimelineHeadRefreshVersion((version) => version + 1);
      }
      preservedRefreshAnnouncement.current = {
        client, accessToken, getAccessToken, tenantId, principalId,
        projectId: observed.project.projectId, projectTenantId: observed.project.tenantId,
        workspaceId: observed.project.workspaceId, ownerPrincipalId: observed.project.ownerPrincipalId,
        headRevisionId: observed.project.headRevisionId, revisionId: exact.revision.revisionId,
      };
      setUnknownHead(false);
      onRevisionObserved(observed.project, exact.revision);
      setRefreshMessage(`Current project head refreshed at revision ${exact.revision.revisionId}.`);
    } catch (error) {
      if (!isCurrent()) return;
      if (error instanceof MediaDevProjectTimelineError && (error.status === 401 || error.status === 403)) {
        setAccessDenied(true);
        onAccessDenied(project);
        return;
      }
      setUnknownHead(true);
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
        {refreshMessage && <p role="status" aria-live="polite">{refreshMessage}</p>}
        {!unknownHead && <>
        <p>Current head: {project.headRevisionId}</p>
        <p>Read back exact revision: <span className="media-studio-project-revision-id" data-testid="readback-revision-id">{revision.revisionId}</span></p>
        {tenantId && principalId && <ProjectTimelinePreview key={JSON.stringify([tenantId, principalId, project.projectId, revision.revisionId])}
          project={project} revision={revision} client={client} outputs={outputs} tenantId={tenantId} principalId={principalId} />}
        {animation && <StudioAnimationWorkspace key={JSON.stringify(["animation", tenantId, principalId])}
          animation={animation} />}
        {tenantId && principalId && accessToken && <StudioTrackedRegionEditor project={project} revision={revision}
          client={client} getAccessToken={accessTokenProvider} tenantId={tenantId} principalId={principalId}
          onRevisionObserved={onRevisionObserved} />}
        {tenantId && principalId && accessToken && <details>
          <summary>Creative outputs</summary>
          <StudioCreativeOutputs tenantId={tenantId} principalId={principalId} workspaceId={project.workspaceId}
            getAccessToken={accessTokenProvider} />
          <StudioRigPreview tenantId={tenantId} principalId={principalId} workspaceId={project.workspaceId}
            projectId={project.projectId} revisionId={revision.revisionId} getAccessToken={accessTokenProvider} />
        </details>}
        {canonicalClient && <J18PreparationInspector client={canonicalClient} accessToken={accessToken}
          getAccessToken={getAccessToken} tenantId={tenantId} principalId={principalId}
          project={project} revision={revision} />}
        {canonicalClient && <J18FinalRenderPanel client={canonicalClient} accessToken={accessToken}
          getAccessToken={getAccessToken} tenantId={tenantId} principalId={principalId}
          project={project} revision={revision} onInspectJob={onInspectJob} deliveryRead={deliveryRead} reviewPort={outputs}
          exportClient={exportClient} {...(contentReader ? { contentReader } : {})} />}
        <DevProjectTimelineWorkspaceScreen key={timelineHeadRefreshVersion} client={client} outputs={outputs} project={project} revision={revision}
          principalId={tenantId && principalId && accessToken ? principalId : undefined}
          onRevisionObserved={onRevisionObserved} scopeNotice={STUDIO_TIMELINE_SCOPE_NOTICE} />
        </>}
      </>}
  </section>;
}
