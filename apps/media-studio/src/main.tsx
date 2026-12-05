import "./styles.css";
import React from "react";
import { createRoot } from "react-dom/client";
import "@audio-video/ui/styles.css";
import { ArtifactIntakeScreen, FirstUseProjectScreen, type ArtifactUploadCapability, type ArtifactIntakeProjection, type FirstUseProjectProjection } from "@audio-video/ui/screens";
import { MediaDevProjectTimelineClient, MediaDevProjectTimelineError, type DevProject, type DevProjectContext, type DevProjectListRecord, type DevProjectRead, type DevProjectRevision } from "@audio-video/client/dev-project-timeline";
import { MediaOperationClient, type CanonicalMediaArtifactObservation } from "@audio-video/client/operations";
import { MediaCanonicalClient } from "@audio-video/client/canonical-operations";
import { MediaWorkspaceContextClient, MediaWorkspaceSelectionError } from "@audio-video/client/workspace-context";
import { canOpenObservedDevProject } from "./project-readback";
import { OidcLoginError, beginLogin, browserDeps, completeLogin, isCallback, readOidcConfig } from "@audio-video/client/oidc-login";
import type { MediaActionPort, MediaDataPort } from "@audio-video/ui/ports";
import { MediaStudioProjectWorkspace } from "./project-workspace";

type Env = { VITE_MEDIA_OIDC_ISSUER?: string; VITE_MEDIA_OIDC_CLIENT_ID?: string; VITE_MEDIA_OIDC_SCOPE?: string; VITE_MEDIA_HOST_URL?: string };
const env = (import.meta as ImportMeta & { env: Env }).env;
let oidc: ReturnType<typeof readOidcConfig> = null;
try { oidc = readOidcConfig(env, window.location); } catch { /* Keep sign-in unavailable when configured endpoints fail secure URL validation. */ }
const hostUrl = window.location.origin;
const workflowData: MediaDataPort = { currentProjection: { title: "Media Studio", description: "Projects, source intake, and exact revision readback.", steps: [{ id: "review", title: "Workspace", description: "Use the workspace selected by the authenticated Media host.", state: "current" }], currentStepId: "review" } };
const contextPort = { locale: navigator.language || "en-US" };

function safeMessage(error: unknown): string {
  if (error instanceof MediaDevProjectTimelineError && error.status === 403) return "The Media host denied this operation.";
  if (error instanceof MediaDevProjectTimelineError && error.status === 401) return "Your sign-in is no longer accepted. Sign in again.";
  return "The Media host could not confirm this operation. The result is unknown; refresh before retrying.";
}

function App(): React.ReactElement {
  const [token, setToken] = React.useState<string | null>(null);
  const [expiresAt, setExpiresAt] = React.useState<number | null>(null);
  const [authMessage, setAuthMessage] = React.useState("");
  const [access, setAccess] = React.useState<"loading" | "resolved" | "denied" | "unknown">("loading");
  const [context, setContext] = React.useState<DevProjectContext | null>(null);
  const [workspaceCandidate, setWorkspaceCandidate] = React.useState("");
  const [selectedWorkspaceId, setSelectedWorkspaceId] = React.useState<string | null>(null);
  const [projects, setProjects] = React.useState<readonly DevProjectListRecord[] | undefined>();
  const [projectMessage, setProjectMessage] = React.useState("");
  const [draft, setDraft] = React.useState("");
  const [selected, setSelected] = React.useState<DevProjectRead | null>(null);
  const [revision, setRevision] = React.useState<DevProjectRevision | null>(null);
  const [uploadCapability, setUploadCapability] = React.useState<ArtifactUploadCapability | undefined>();
  const [uploadPolicy, setUploadPolicy] = React.useState<number | null>(null);
  const [classification, setClassification] = React.useState<"PUBLIC" | "INTERNAL" | "CONFIDENTIAL" | "RESTRICTED" | "">("");
  const [retention, setRetention] = React.useState("");
  const [uploadMessage, setUploadMessage] = React.useState("");
  const [completedArtifact, setCompletedArtifact] = React.useState<CanonicalMediaArtifactObservation | null>(null);
  const client = React.useMemo(() => token ? new MediaDevProjectTimelineClient({ baseUrl: hostUrl, bearerToken: () => token }) : null, [token]);
  const operationClient = React.useMemo(() => token && context ? new MediaOperationClient({ baseUrl: hostUrl, tenantId: context.tenantId, getAccessToken: () => token, defaultHeaders: { "X-Principal-Id": context.principalId } }) : null, [token, context]);
  const canonicalClient = React.useMemo(() => token && context ? new MediaCanonicalClient({ baseUrl: hostUrl, tenantId: context.tenantId, getAccessToken: () => token }) : null, [token, context]);
  const workspaceContextClient = React.useMemo(() => new MediaWorkspaceContextClient(), []);

  React.useEffect(() => {
    if (!oidc || !isCallback(window.location.search)) return;
    let active = true;
    void completeLogin(oidc, window.location.search, browserDeps()).then((session) => {
      if (!active) return;
      setToken(session.accessToken); setExpiresAt(session.expiresAtMs); setAuthMessage("Signed in. Checking host-verified workspace access…");
    }).catch((error: unknown) => { if (active) setAuthMessage(error instanceof OidcLoginError ? error.message : "Sign-in could not be completed."); })
      .finally(() => { window.history.replaceState({}, document.title, window.location.pathname); });
    return () => { active = false; };
  }, []);

  const refreshContext = React.useCallback(async () => {
    if (!client) return;
    setAccess("loading"); setProjects(undefined); setSelected(null); setRevision(null); setUploadCapability(undefined); setUploadPolicy(null); setSelectedWorkspaceId(null); setCompletedArtifact(null); setUploadMessage(""); setClassification(""); setRetention("");
    try {
      const observedContext = await client.getContext();
      setContext(observedContext);
      setWorkspaceCandidate(observedContext.selectedAuthorizedWorkspaceId);
      setAccess("unknown");
      setProjectMessage("Confirm the selected workspace through the Shared handoff before project data is shown.");
    } catch (error) {
      setContext(null); setProjects(undefined); setUploadCapability(undefined); setUploadPolicy(null);
      setAccess(error instanceof MediaDevProjectTimelineError && error.status === 403 ? "denied" : "unknown");
      setProjectMessage(error instanceof MediaDevProjectTimelineError && error.status === 403 ? "Workspace access was denied. Project data is hidden." : safeMessage(error));
    }
  }, [client]);
  React.useEffect(() => { if (client) void refreshContext(); else { setAccess("unknown"); setContext(null); setProjects(undefined); setSelectedWorkspaceId(null); } }, [client, refreshContext]);

  const loadProjects = React.useCallback(async (workspaceId: string) => {
    if (!canonicalClient || !context || workspaceId !== selectedWorkspaceId) return;
    setProjects(undefined); setAccess("loading"); setSelected(null); setRevision(null);
    try {
      const listed = await canonicalClient.listProjects(workspaceId);
      if (listed.outcome !== "OBSERVED" || listed.tenantId !== context.tenantId || listed.principalId !== context.principalId || listed.workspaceId !== workspaceId) {
        setProjects(undefined); setAccess("unknown"); setProjectMessage("The project list is unknown. No cached project rows are shown."); return;
      }
      setProjects(listed.records); setAccess("resolved"); setProjectMessage("");
    } catch (error) {
      setProjects(undefined); setSelectedWorkspaceId(null);
      setAccess((error as { statusCode?: number })?.statusCode === 403 ? "denied" : "unknown");
      setProjectMessage((error as { statusCode?: number })?.statusCode === 403 ? "Workspace access was denied. Project data is hidden." : safeMessage(error));
    }
  }, [canonicalClient, context, selectedWorkspaceId]);

  async function confirmWorkspaceSelection() {
    if (!client || !context || !token) return;
    const workspaceId = workspaceCandidate.trim();
    setAccess("loading"); setProjects(undefined); setSelected(null); setRevision(null); setSelectedWorkspaceId(null); setUploadCapability(undefined); setCompletedArtifact(null); setUploadMessage(""); setClassification(""); setRetention("");
    try {
      await workspaceContextClient.confirmWorkspaceSelection({ accessToken: token, verifiedTenantId: context.tenantId, workspaceId });
      setSelectedWorkspaceId(workspaceId);
      // listProjects is the canonical PXD-294 observation; a selector alone never grants access.
      const listed = await canonicalClient!.listProjects(workspaceId);
      if (listed.outcome !== "OBSERVED" || listed.tenantId !== context.tenantId || listed.principalId !== context.principalId || listed.workspaceId !== workspaceId) {
        setProjects(undefined); setAccess("unknown"); setProjectMessage("The project list is unknown. No cached project rows are shown."); return;
      }
      setProjects(listed.records); setAccess("resolved"); setProjectMessage("");
      if (context.capabilities.artifactUpload) {
        const policy = await client.getArtifactUploadPolicy();
        if (policy.scope === "DEV_ONLY") setUploadPolicy(policy.maxChunkBytes);
      }
    } catch (error) {
      setSelectedWorkspaceId(null); setProjects(undefined); setUploadCapability(undefined); setUploadPolicy(null);
      setAccess(error instanceof MediaWorkspaceSelectionError && error.outcome === "DENIED" || (error as { statusCode?: number })?.statusCode === 403 ? "denied" : "unknown");
      setProjectMessage(error instanceof MediaWorkspaceSelectionError ? error.message : safeMessage(error));
    }
  }
  React.useEffect(() => {
    if (!expiresAt) return;
    const expire = () => { setToken(null); setExpiresAt(null); setContext(null); setProjects(undefined); setSelectedWorkspaceId(null); setSelected(null); setRevision(null); setCompletedArtifact(null); setUploadMessage(""); setClassification(""); setRetention(""); setUploadCapability(undefined); setUploadPolicy(null); setAccess("unknown"); setAuthMessage("Your sign-in expired. Sign in again."); };
    const remaining = expiresAt - Date.now();
    if (remaining <= 0) { expire(); return; }
    const timer = window.setTimeout(expire, remaining);
    return () => window.clearTimeout(timer);
  }, [expiresAt]);

  const actionPort: MediaActionPort = React.useMemo(() => ({ invoke: async (actionId, payload) => {
    if (actionId !== "media.action.create-project" || !client || !context || !payload || !selectedWorkspaceId || selectedWorkspaceId !== context.selectedAuthorizedWorkspaceId) return { status: "unavailable", reason: "This action is unavailable." };
    const { selectedAuthorizedWorkspaceId, title, requestId } = payload;
    if (selectedAuthorizedWorkspaceId !== selectedWorkspaceId || typeof title !== "string" || typeof requestId !== "string") return { status: "denied", reason: "The request does not match the authenticated workspace." };
    try {
      const created = await client.createProject({ selectedAuthorizedWorkspaceId, title, requestId });
      if (created.scope !== "DEV_ONLY") return { status: "unavailable", reason: "Unexpected operation scope." };
      await loadProjects(selectedWorkspaceId);
      return { status: "request-acknowledged", requestId };
    } catch (error) { return error instanceof MediaDevProjectTimelineError && error.status === 403 ? { status: "denied", reason: "Access denied." } : { status: "failed", reason: "Outcome is unknown; reconcile by refreshing." }; }
  } }), [client, context, loadProjects, selectedWorkspaceId]);

  const projectProjection: FirstUseProjectProjection = { view: "find-projects", accessState: access, workspaceName: selectedWorkspaceId && selectedWorkspaceId === context?.selectedAuthorizedWorkspaceId ? context.workspaceName : undefined, selectedAuthorizedWorkspaceId: selectedWorkspaceId ?? undefined, projects: access === "resolved" ? projects?.map((project) => ({ id: project.projectId, name: project.title })) : undefined, message: projectMessage, projectNameDraft: draft };
  const requestId = React.useMemo(() => `create-${crypto.randomUUID()}`, [context?.selectedAuthorizedWorkspaceId, draft]);
  const action = context && selectedWorkspaceId === context.selectedAuthorizedWorkspaceId && access === "resolved" ? { id: "media.action.create-project", label: "Create project", enabled: true, payload: { selectedAuthorizedWorkspaceId: context.selectedAuthorizedWorkspaceId, title: draft, requestId }, subjectRefs: [`workspace:${context.selectedAuthorizedWorkspaceId}`, `project-create:${requestId}`] } : { id: "media.action.create-project", label: "Create project", enabled: false };
  React.useEffect(() => {
    if (!uploadPolicy || !operationClient || !context?.capabilities.artifactUpload || !selectedWorkspaceId || selectedWorkspaceId !== context.selectedAuthorizedWorkspaceId || access !== "resolved" || !classification || !retention.trim()) { setUploadCapability(undefined); return; }
    setUploadCapability({ runtimeAdmission: "ADMITTED", classification, retention: retention.trim(), maxChunkBytes: uploadPolicy, client: operationClient });
  }, [uploadPolicy, operationClient, context, selectedWorkspaceId, access, classification, retention]);
  const intake: ArtifactIntakeProjection = { view: "import-media", accessState: access, workspaceName: context?.workspaceName, projectName: selected?.project.title, message: uploadMessage };

  async function openProject(projectId: string) {
    if (!client || access !== "resolved" || !canOpenObservedDevProject(projectId, selectedWorkspaceId, context?.selectedAuthorizedWorkspaceId, projects)) return;
    setSelected(null); setRevision(null); setProjectMessage("Loading the current project head…");
    try {
      const read = await client.getProject(projectId);
      if (!selectedWorkspaceId || read.project.workspaceId !== selectedWorkspaceId || read.project.tenantId !== context?.tenantId) throw new Error("Project is outside the confirmed workspace.");
      const exact = await client.getRevision(projectId, read.currentRevision.revisionId);
      if (exact.revision.projectId !== read.project.projectId || exact.revision.revisionId !== read.currentRevision.revisionId) throw new Error("Exact revision mismatch");
      setSelected(read); setRevision(exact.revision); setProjectMessage("");
    } catch (error) { setSelected(null); setRevision(null); setProjectMessage(safeMessage(error)); }
  }

  const onRevisionObserved = React.useCallback((project: DevProject, observed: DevProjectRevision) => {
    if (project.tenantId !== context?.tenantId || project.workspaceId !== selectedWorkspaceId
      || project.projectId !== selected?.project.projectId || project.headRevisionId !== observed.revisionId) return;
    setSelected((current) => current?.project.projectId === project.projectId
      ? { ...current, project, currentRevision: observed }
      : current);
    setRevision(observed);
    setProjects((current) => current?.map((row) => row.projectId === project.projectId
      ? { ...row, headRevisionId: observed.revisionId }
      : row));
  }, [context?.tenantId, selectedWorkspaceId, selected?.project.projectId]);

  function updateWorkspaceCandidate(value: string) {
    setWorkspaceCandidate(value); setSelectedWorkspaceId(null); setProjects(undefined); setSelected(null); setRevision(null); setUploadCapability(undefined); setUploadPolicy(null); setCompletedArtifact(null); setUploadMessage(""); setClassification(""); setRetention(""); setAccess("unknown"); setProjectMessage("Confirm the selected workspace through the Shared handoff before project data is shown.");
  }

  return <main className="media-studio">
    <header><h1>Media Studio</h1><p>OIDC bearer verified by the Media host · host-derived DEV_ONLY context · development operations</p></header>
    {!token ? <section aria-labelledby="sign-in"><h2 id="sign-in">Sign in</h2>{oidc ? <button onClick={() => void beginLogin(oidc, browserDeps()).then((url) => { window.location.assign(url); }).catch(() => setAuthMessage("The identity provider could not start sign-in."))}>Sign in with your organization</button> : <p>Sign-in is unavailable until the OIDC issuer and client ID are configured.</p>}<p role="status">{authMessage}</p></section> : <>
      <button onClick={() => { setToken(null); setExpiresAt(null); setContext(null); setProjects(undefined); setSelectedWorkspaceId(null); setSelected(null); setRevision(null); setCompletedArtifact(null); setUploadMessage(""); setClassification(""); setRetention(""); setUploadCapability(undefined); setUploadPolicy(null); }}>Sign out</button>
      <section aria-label="Workspace selection"><label htmlFor="workspace-selection">Workspace ID</label><input id="workspace-selection" value={workspaceCandidate} onChange={(event) => updateWorkspaceCandidate(event.target.value)} /><button onClick={() => void confirmWorkspaceSelection()} disabled={!context || !workspaceCandidate.trim()}>Confirm workspace</button></section>
      <FirstUseProjectScreen data={workflowData} context={contextPort} actionPort={actionPort} actions={[action]} project={projectProjection} onProjectNameDraftChange={setDraft} />
      {access === "resolved" && projects?.map((project) => canOpenObservedDevProject(project.projectId, selectedWorkspaceId, context?.selectedAuthorizedWorkspaceId, projects) ? <button key={project.projectId} onClick={() => void openProject(project.projectId)}>Open {project.title}</button> : null)}
      {selectedWorkspaceId && selectedWorkspaceId !== context?.selectedAuthorizedWorkspaceId && <p role="status">Project readback is unavailable because the confirmed workspace differs from the DEV context.</p>}
      {projectMessage && <p role="status">{projectMessage}</p>}
      {selected && revision && client && access === "resolved" && selectedWorkspaceId === context?.selectedAuthorizedWorkspaceId && selected.project.workspaceId === selectedWorkspaceId
        && <MediaStudioProjectWorkspace client={client} accessToken={token} tenantId={context?.tenantId ?? null}
          principalId={context?.principalId ?? null} project={selected.project} revision={revision} onRevisionObserved={onRevisionObserved} />}
      {context?.capabilities.artifactUpload && selectedWorkspaceId === context.selectedAuthorizedWorkspaceId && access === "resolved" && <section aria-label="Upload policy selection"><label>Classification <select value={classification} onChange={(event) => setClassification(event.target.value as typeof classification)}><option value="">Select classification</option><option value="PUBLIC">PUBLIC</option><option value="INTERNAL">INTERNAL</option><option value="CONFIDENTIAL">CONFIDENTIAL</option><option value="RESTRICTED">RESTRICTED</option></select></label><label>Retention duration (ISO-8601) <input value={retention} onChange={(event) => setRetention(event.target.value)} placeholder="e.g. PT24H" /></label></section>}
      <ArtifactIntakeScreen data={workflowData} context={contextPort} actionPort={actionPort} intake={intake} uploadCapability={uploadCapability} onArtifactCompleted={(artifact) => { setCompletedArtifact(artifact); setUploadMessage("Upload completed and artifact identity was read from the owner response."); }} onUploadStateChange={(state) => { if (state === "reconciliation-required") setUploadMessage("Upload outcome is unknown. Reopen the same transfer to reconcile before retrying."); }} />
      {completedArtifact && <p>Artifact {completedArtifact.artifactId} · SHA-256 {completedArtifact.sha256}</p>}
    </>}
  </main>;
}

const root = document.getElementById("root");
if (!root) throw new Error("Media Studio mount is missing.");
createRoot(root).render(<App />);
