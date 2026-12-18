import "./styles.css";
import React from "react";
import { createRoot } from "react-dom/client";
import "@audio-video/ui/styles.css";
import { ArtifactIntakeScreen, FirstUseProjectScreen, type ArtifactUploadCapability, type ArtifactIntakeProjection, type FirstUseProjectProjection } from "@audio-video/ui/screens";
import { MediaDevProjectTimelineClient, MediaDevProjectTimelineError, type DevProject, type DevProjectContext, type DevProjectListRecord, type DevProjectRead, type DevProjectRevision } from "@audio-video/client/dev-project-timeline";
import { MediaDevArtifactMetadataClient, type MediaCompletedArtifactVersionInspection } from "@audio-video/client/dev-artifact-metadata";
import { MediaDevOnlyRenderExportClient } from "@audio-video/client/dev-render-export";
import { ExistingArtifactDelivery } from "./existing-artifact-delivery";
import { createMediaStudioDevProjectOutputsPort } from "./dev-project-outputs-client";
import { StudioKnownReview } from "./studio-known-review";
import { MediaOperationClient, type CanonicalMediaArtifactObservation } from "@audio-video/client/operations";
import { MediaWorkspaceContextClient, MediaWorkspaceSelectionError } from "@audio-video/client/workspace-context";
import { canInspectDevProjectById, canOpenObservedDevProject, isCurrentHostContextClient, matchesProjectHead, readProjectForCurrentClient } from "./project-readback";
import { CurrentHostContextGate } from "./current-host-context-gate";
import { OidcLoginError, OidcSessionRenewal, beginLogin, browserDeps, completeLogin, discardOidcSession, isCallback, isOidcSessionExpired, readOidcConfig, type OidcSession } from "@audio-video/client/oidc-login";
import type { MediaActionPort, MediaDataPort } from "@audio-video/ui/ports";
import type { MediaStudioProjectReadbackBinding } from "./project-workspace";
import { createVerifiedStudioCanonicalClient } from "./verified-canonical-client";
import { JobStatusLookup } from "./job-status-lookup";
import { JobListLookup } from "./job-list-lookup";
import { MediaStudioWorkspaceNavigation } from "./workspace-navigation";

const MediaStudioProjectWorkspace = React.lazy(async () => {
  const module = await import("./project-workspace");
  return { default: module.MediaStudioProjectWorkspace };
});

type Env = { VITE_MEDIA_OIDC_ISSUER?: string; VITE_MEDIA_OIDC_CLIENT_ID?: string; VITE_MEDIA_OIDC_SCOPE?: string; VITE_MEDIA_HOST_URL?: string };
const env = (import.meta as ImportMeta & { env: Env }).env;
let oidc: ReturnType<typeof readOidcConfig> = null;
try { oidc = readOidcConfig(env, window.location); } catch { /* Keep sign-in unavailable when configured endpoints fail secure URL validation. */ }
const sessionRenewal = oidc ? new OidcSessionRenewal(oidc, browserDeps()) : null;
const hostUrl = window.location.origin;
const projectWorkflowData: MediaDataPort = { currentProjection: { title: "Projects", description: "Create and open projects in the selected workspace.", steps: [{ id: "review", title: "Workspace", description: "Use the workspace selected by the authenticated Media host.", state: "current" }], currentStepId: "review" } };
const intakeWorkflowData: MediaDataPort = { currentProjection: { title: "Import media", description: "Upload source media and inspect its exact artifact version.", steps: [{ id: "review", title: "Source intake", description: "Use the selected authorized workspace.", state: "current" }], currentStepId: "review" } };
const jobStatusWorkflowData: MediaDataPort = { currentProjection: { title: "Check job outcome", description: "Read the current owner status for one exact job ID.", steps: [{ id: "observe", title: "Observe status", description: "Read the same job from the authenticated Media host.", state: "current" }], currentStepId: "observe" }, operationObservation: { state: "READY", progress: { kind: "none" } } };
const contextPort = { locale: navigator.language || "en-US" };

type ExactVersionReadState =
  | { readonly state: "idle" }
  | { readonly state: "loading" }
  | { readonly state: "observed"; readonly value: MediaCompletedArtifactVersionInspection }
  | { readonly state: "denied" }
  | { readonly state: "not-visible" }
  | { readonly state: "unknown" };

function safeMessage(error: unknown): string {
  if (error instanceof MediaDevProjectTimelineError && error.status === 403) return "The Media host denied this operation.";
  if (error instanceof MediaDevProjectTimelineError && error.status === 401) return "Your sign-in is no longer accepted. Sign in again.";
  return "The Media host could not confirm this operation. The result is unknown; refresh before retrying.";
}

function App(): React.ReactElement {
  const [token, setToken] = React.useState<string | null>(null);
  const oidcSessionRef = React.useRef<OidcSession | null>(null);
  const getAccessToken = React.useCallback(async (): Promise<string> => {
    const session = oidcSessionRef.current;
    if (!session) return "";
    await sessionRenewal?.refreshIfNeeded(session);
    return oidcSessionRef.current === session && !isOidcSessionExpired(session) ? session.accessToken : "";
  }, []);
  const [authMessage, setAuthMessage] = React.useState("");
  const [access, setAccess] = React.useState<"loading" | "resolved" | "denied" | "unknown">("loading");
  const [context, setContext] = React.useState<DevProjectContext | null>(null);
  const [workspaceCandidate, setWorkspaceCandidate] = React.useState("");
  const [workspaceSelectionPending, setWorkspaceSelectionPending] = React.useState(false);
  const [selectedWorkspaceId, setSelectedWorkspaceId] = React.useState<string | null>(null);
  const [projectIdDraft, setProjectIdDraft] = React.useState("");
  const [projectLookupPending, setProjectLookupPending] = React.useState(false);
  const [projects, setProjects] = React.useState<readonly DevProjectListRecord[] | undefined>();
  const [projectMessage, setProjectMessage] = React.useState("");
  const [draft, setDraft] = React.useState("");
  const [selected, setSelected] = React.useState<DevProjectRead | null>(null);
  const [revision, setRevision] = React.useState<DevProjectRevision | null>(null);
  const [projectReadbackBinding, setProjectReadbackBinding] = React.useState<MediaStudioProjectReadbackBinding | null>(null);
  const selectedProjectRef = React.useRef<DevProject | null>(null);
  selectedProjectRef.current = selected?.project ?? null;
  const [uploadCapability, setUploadCapability] = React.useState<ArtifactUploadCapability | undefined>();
  const [uploadPolicy, setUploadPolicy] = React.useState<number | null>(null);
  const [classification, setClassification] = React.useState<"PUBLIC" | "INTERNAL" | "CONFIDENTIAL" | "RESTRICTED" | "">("");
  const [retention, setRetention] = React.useState("");
  const [uploadMessage, setUploadMessage] = React.useState("");
  const [completedArtifact, setCompletedArtifact] = React.useState<CanonicalMediaArtifactObservation | null>(null);
  const [completedUpload, setCompletedUpload] = React.useState<{ readonly uploadId: string; readonly artifact: CanonicalMediaArtifactObservation } | null>(null);
  const [exactVersionRead, setExactVersionRead] = React.useState<ExactVersionReadState>({ state: "idle" });
  const [jobLookupRequest, setJobLookupRequest] = React.useState<{ readonly jobId: string; readonly sequence: number } | null>(null);
  const jobLookupSequence = React.useRef(0);
  const inspectJob = React.useCallback((jobId: string) => {
    setJobLookupRequest({ jobId, sequence: ++jobLookupSequence.current });
  }, []);
  const [contextClient, setContextClient] = React.useState<MediaDevProjectTimelineClient | null>(null);
  const exactVersionReadController = React.useRef<AbortController | undefined>(undefined);
  const workspaceRequestEpoch = React.useRef(0);
  const projectReadEpoch = React.useRef(0);
  const contextRequestEpoch = React.useRef(0);
  const workspaceCandidateEditEpoch = React.useRef(0);
  const client = React.useMemo(() => token ? new MediaDevProjectTimelineClient({ baseUrl: hostUrl, bearerToken: getAccessToken }) : null, [token, getAccessToken]);
  const currentClientRef = React.useRef(client);
  currentClientRef.current = client;
  const contextMatchesCurrentClient = isCurrentHostContextClient(client, contextClient);
  const operationClient = React.useMemo(() => token && context ? new MediaOperationClient({ baseUrl: hostUrl, tenantId: context.tenantId, getAccessToken, defaultHeaders: { "X-Principal-Id": context.principalId } }) : null, [token, context, getAccessToken]);
  const canonicalClient = React.useMemo(() => token && context
    ? createVerifiedStudioCanonicalClient(hostUrl, getAccessToken, context)
    : null, [token, context, getAccessToken]);
  const artifactMetadataClient = React.useMemo(() => token && context ? new MediaDevArtifactMetadataClient({
    baseUrl: hostUrl, tenantId: context.tenantId, getAccessToken,
  }) : null, [token, context?.tenantId, getAccessToken]);
  const artifactReview = React.useMemo(() => token && context
    ? createMediaStudioDevProjectOutputsPort(getAccessToken, context.tenantId, context.principalId, fetch, hostUrl)
    : null, [token, context, getAccessToken]);
  const deliveryClient = React.useMemo(() => token && context
    && ["localhost", "127.0.0.1", "[::1]"].includes(window.location.hostname.toLowerCase())
    ? new MediaDevOnlyRenderExportClient({ baseUrl: hostUrl, tenantId: context.tenantId, getAccessToken,
      defaultHeaders: { "X-Principal-Id": context.principalId } }) : null, [token, context, getAccessToken]);
  const readDelivery = React.useMemo(() => deliveryClient
    ? (requestId: string, signal?: AbortSignal) => deliveryClient.getExport(requestId, signal) : null, [deliveryClient]);
  const workspaceContextClient = React.useMemo(() => new MediaWorkspaceContextClient(), []);
  React.useEffect(() => () => {
    exactVersionReadController.current?.abort();
    sessionRenewal?.clear();
    oidcSessionRef.current = null;
  }, []);

  const clearExactVersionRead = React.useCallback((): void => {
    exactVersionReadController.current?.abort();
    exactVersionReadController.current = undefined;
    setCompletedUpload(null);
    setExactVersionRead({ state: "idle" });
  }, []);

  const clearSession = React.useCallback((message: string): void => {
    sessionRenewal?.clear();
    oidcSessionRef.current = null;
    workspaceRequestEpoch.current += 1;
    projectReadEpoch.current += 1;
    contextRequestEpoch.current += 1;
    setWorkspaceSelectionPending(false); setProjectLookupPending(false); setProjectIdDraft("");
    clearExactVersionRead();
    setToken(null); setContextClient(null); setContext(null); setProjects(undefined); setSelectedWorkspaceId(null);
    setSelected(null); setRevision(null); setCompletedArtifact(null); setUploadMessage(""); setClassification("");
    setRetention(""); setUploadCapability(undefined); setUploadPolicy(null); setAccess("unknown"); setAuthMessage(message);
  }, [clearExactVersionRead]);

  React.useEffect(() => {
    if (!oidc || !isCallback(window.location.search)) return;
    let active = true;
    void completeLogin(oidc, window.location.search, browserDeps()).then((session) => {
      if (!active) { discardOidcSession(session); return; }
      oidcSessionRef.current = session;
      workspaceRequestEpoch.current += 1;
      projectReadEpoch.current += 1;
      contextRequestEpoch.current += 1;
      sessionRenewal?.activate(session, () => {
        if (oidcSessionRef.current === session) clearSession("Your sign-in expired. Sign in again.");
      });
      setToken(session.accessToken); setAuthMessage("Signed in. Checking host-verified workspace access…");
    }).catch((error: unknown) => { if (active) setAuthMessage(error instanceof OidcLoginError ? error.message : "Sign-in could not be completed."); })
      .finally(() => { window.history.replaceState({}, document.title, window.location.pathname); });
    return () => { active = false; };
  }, []);

  const refreshContext = React.useCallback(async () => {
    if (!client) return;
    const requestEpoch = ++contextRequestEpoch.current;
    const candidateEditEpoch = workspaceCandidateEditEpoch.current;
    workspaceRequestEpoch.current += 1;
    setContextClient(null);
    setWorkspaceSelectionPending(false); setProjectLookupPending(false); setProjectIdDraft("");
    projectReadEpoch.current += 1;
    clearExactVersionRead();
    setAccess("loading"); setProjects(undefined); setSelected(null); setRevision(null); setUploadCapability(undefined); setUploadPolicy(null); setSelectedWorkspaceId(null); setCompletedArtifact(null); setUploadMessage(""); setClassification(""); setRetention("");
    try {
      const observedContext = await client.getContext();
      if (contextRequestEpoch.current !== requestEpoch) return;
      setContextClient(client);
      setContext(observedContext);
      if (workspaceCandidateEditEpoch.current === candidateEditEpoch) setWorkspaceCandidate(observedContext.selectedAuthorizedWorkspaceId);
      setAccess("unknown");
      setProjectMessage("Confirm the selected workspace through the Shared handoff before project data is shown.");
    } catch (error) {
      if (contextRequestEpoch.current !== requestEpoch) return;
      setContextClient(client);
      setContext(null); setProjects(undefined); setUploadCapability(undefined); setUploadPolicy(null);
      setAccess(error instanceof MediaDevProjectTimelineError && error.status === 403 ? "denied" : "unknown");
      setProjectMessage(error instanceof MediaDevProjectTimelineError && error.status === 403 ? "Workspace access was denied. Project data is hidden." : safeMessage(error));
    }
  }, [client]);
  React.useEffect(() => { if (client) void refreshContext(); else { contextRequestEpoch.current += 1; workspaceRequestEpoch.current += 1; projectReadEpoch.current += 1; setContextClient(null); setAccess("unknown"); setContext(null); setProjects(undefined); setSelectedWorkspaceId(null); } }, [client, refreshContext]);

  const loadProjects = React.useCallback(async (workspaceId: string, requestEpoch: number) => {
    if (!contextMatchesCurrentClient || workspaceRequestEpoch.current !== requestEpoch || !canonicalClient || !context || workspaceId !== selectedWorkspaceId) return "stale" as const;
    const projectRequestEpoch = ++projectReadEpoch.current;
    setProjects(undefined); setAccess("loading"); setSelected(null); setRevision(null);
    try {
      const listed = await canonicalClient.listProjects(workspaceId);
      if (!isCurrentHostContextClient(currentClientRef.current, client) || workspaceRequestEpoch.current !== requestEpoch || projectReadEpoch.current !== projectRequestEpoch) return "stale" as const;
      if (listed.outcome !== "OBSERVED" || listed.tenantId !== context.tenantId || listed.principalId !== context.principalId || listed.workspaceId !== workspaceId) {
        setProjects(undefined); setAccess("unknown"); setProjectMessage("The project list is unknown. No cached project rows are shown."); return "unknown" as const;
      }
      setProjects(listed.records); setAccess("resolved"); setProjectMessage("");
      return "observed" as const;
    } catch (error) {
      if (workspaceRequestEpoch.current !== requestEpoch || projectReadEpoch.current !== projectRequestEpoch) return "stale" as const;
      setProjects(undefined); setSelectedWorkspaceId(null);
      const denied = (error as { statusCode?: number })?.statusCode === 403;
      setAccess(denied ? "denied" : "unknown");
      setProjectMessage(denied ? "Workspace access was denied. Project data is hidden." : safeMessage(error));
      return denied ? "denied" as const : "unknown" as const;
    }
  }, [canonicalClient, client, context, contextMatchesCurrentClient, selectedWorkspaceId]);

  async function confirmWorkspaceSelection() {
    if (!contextMatchesCurrentClient || !client || !context || !oidcSessionRef.current) return;
    const requestEpoch = ++workspaceRequestEpoch.current;
    projectReadEpoch.current += 1;
    clearExactVersionRead();
    const workspaceId = workspaceCandidate.trim();
    setWorkspaceSelectionPending(true);
    setAccess("loading"); setProjectMessage("Confirming the workspace and reading its current project list…"); setProjects(undefined); setSelected(null); setRevision(null); setSelectedWorkspaceId(null); setUploadCapability(undefined); setCompletedArtifact(null); setUploadMessage(""); setClassification(""); setRetention("");
    try {
      const accessToken = await getAccessToken();
      if (!isCurrentHostContextClient(currentClientRef.current, client) || workspaceRequestEpoch.current !== requestEpoch) return;
      if (!accessToken) throw new OidcLoginError("OIDC_SESSION_INACTIVE", "The signed-in identity is no longer active.");
      await workspaceContextClient.confirmWorkspaceSelection({ accessToken, verifiedTenantId: context.tenantId, workspaceId });
      if (!isCurrentHostContextClient(currentClientRef.current, client) || workspaceRequestEpoch.current !== requestEpoch) return;
      setSelectedWorkspaceId(workspaceId);
      // listProjects is the canonical PXD-294 observation; a selector alone never grants access.
      let listed: Awaited<ReturnType<NonNullable<typeof canonicalClient>["listProjects"]>>;
      try {
        listed = await canonicalClient!.listProjects(workspaceId);
      } catch {
        if (workspaceRequestEpoch.current === requestEpoch) {
          setProjects(undefined); setAccess("unknown");
          setProjectMessage("The project list is unavailable. Exact-ID reads still require host authorization.");
        }
        return;
      }
      if (!isCurrentHostContextClient(currentClientRef.current, client) || workspaceRequestEpoch.current !== requestEpoch) return;
      if (listed.outcome !== "OBSERVED" || listed.tenantId !== context.tenantId || listed.principalId !== context.principalId || listed.workspaceId !== workspaceId) {
        setProjects(undefined); setAccess("unknown"); setProjectMessage("The project list is unknown. No cached project rows are shown."); return;
      }
      setProjects(listed.records); setAccess("resolved"); setProjectMessage("");
      if (context.capabilities.artifactUpload) {
        const policy = await client.getArtifactUploadPolicy();
        if (workspaceRequestEpoch.current !== requestEpoch) return;
        if (policy.scope === "DEV_ONLY") setUploadPolicy(policy.maxChunkBytes);
      }
    } catch (error) {
      if (workspaceRequestEpoch.current !== requestEpoch) return;
      setSelectedWorkspaceId(null); setProjects(undefined); setUploadCapability(undefined); setUploadPolicy(null);
      setAccess(error instanceof MediaWorkspaceSelectionError && error.outcome === "DENIED" || (error as { statusCode?: number })?.statusCode === 403 ? "denied" : "unknown");
      setProjectMessage(error instanceof MediaWorkspaceSelectionError ? error.message : safeMessage(error));
    } finally {
      if (workspaceRequestEpoch.current === requestEpoch) setWorkspaceSelectionPending(false);
    }
  }
  async function inspectCompletedArtifactVersion(): Promise<void> {
    if (!artifactMetadataClient || !completedUpload || !context
      || !context.capabilities.artifactUpload || !context.capabilities.artifactRead
      || access !== "resolved" || !selectedWorkspaceId
      || selectedWorkspaceId !== context.selectedAuthorizedWorkspaceId) return;
    exactVersionReadController.current?.abort();
    const controller = new AbortController();
    exactVersionReadController.current = controller;
    setExactVersionRead({ state: "loading" });
    try {
      const value = await artifactMetadataClient.inspectCompletedUpload(
        completedUpload.uploadId, completedUpload.artifact.artifactId, controller.signal,
      );
      if (controller.signal.aborted || exactVersionReadController.current !== controller) return;
      setExactVersionRead({ state: "observed", value });
    } catch (error) {
      if (controller.signal.aborted || exactVersionReadController.current !== controller) return;
      const status = error && typeof error === "object" && "statusCode" in error
        ? (error as { readonly statusCode?: unknown }).statusCode : undefined;
      setExactVersionRead(status === 401 || status === 403 ? { state: "denied" }
        : status === 404 ? { state: "not-visible" } : { state: "unknown" });
    } finally {
      if (exactVersionReadController.current === controller) exactVersionReadController.current = undefined;
    }
  }

  const actionPort: MediaActionPort = React.useMemo(() => ({ invoke: async (actionId, payload) => {
    if (actionId !== "media.action.create-project" || !client || !context || !payload || !selectedWorkspaceId || selectedWorkspaceId !== context.selectedAuthorizedWorkspaceId) return { status: "unavailable", reason: "This action is unavailable." };
    const { selectedAuthorizedWorkspaceId, title, requestId } = payload;
    if (selectedAuthorizedWorkspaceId !== selectedWorkspaceId || typeof title !== "string" || typeof requestId !== "string") return { status: "denied", reason: "The request does not match the authenticated workspace." };
    const requestEpoch = workspaceRequestEpoch.current;
    try {
      const created = await client.createProject({ selectedAuthorizedWorkspaceId, title, requestId });
      if (workspaceRequestEpoch.current !== requestEpoch) return { status: "failed", reason: "The project request outcome is unknown; refresh the current workspace before retrying." };
      if (created.scope !== "DEV_ONLY") return { status: "unavailable", reason: "Unexpected operation scope." };
      setProjectIdDraft(created.project.projectId);
      const listOutcome = await loadProjects(selectedWorkspaceId, requestEpoch);
      if (workspaceRequestEpoch.current !== requestEpoch) return { status: "failed", reason: "The project request outcome is unknown; refresh the current workspace before retrying." };
      const exactReadbackHint = `Enter ${created.project.projectId} below to read its exact current revision if the workspace listing is unavailable.`;
      if (listOutcome === "observed") setProjectMessage(`Project created. ${exactReadbackHint}`);
      else if (listOutcome === "unknown") setProjectMessage(`Project created. The project list is unknown. No cached project rows are shown. ${exactReadbackHint}`);
      else if (listOutcome === "denied") setProjectMessage(`Project created. Workspace access to the project list was denied. No cached rows are shown. ${exactReadbackHint}`);
      else setProjectMessage(`Project created. The project-list readback is stale; no cached rows are shown. ${exactReadbackHint}`);
      return { status: "request-acknowledged", requestId };
    } catch (error) {
      if (workspaceRequestEpoch.current !== requestEpoch) return { status: "failed", reason: "The project request outcome is unknown; refresh the current workspace before retrying." };
      return error instanceof MediaDevProjectTimelineError && error.status === 403 ? { status: "denied", reason: "Access denied." } : { status: "failed", reason: "Outcome is unknown; reconcile by refreshing." };
    }
  } }), [client, context, loadProjects, selectedWorkspaceId]);

  const projectProjection: FirstUseProjectProjection = { view: "find-projects", accessState: access, workspaceName: selectedWorkspaceId && selectedWorkspaceId === context?.selectedAuthorizedWorkspaceId ? context.workspaceName : undefined, selectedAuthorizedWorkspaceId: selectedWorkspaceId ?? undefined, projects: access === "resolved" ? projects?.map((project) => ({ id: project.projectId, name: project.title })) : undefined, message: projectMessage, projectNameDraft: draft };
  const requestId = React.useMemo(() => `create-${crypto.randomUUID()}`, [context?.selectedAuthorizedWorkspaceId, draft]);
  const action = context && selectedWorkspaceId === context.selectedAuthorizedWorkspaceId ? { id: "media.action.create-project", label: "Create project", enabled: true, payload: { selectedAuthorizedWorkspaceId: context.selectedAuthorizedWorkspaceId, title: draft, requestId }, subjectRefs: [`workspace:${context.selectedAuthorizedWorkspaceId}`, `project-create:${requestId}`] } : { id: "media.action.create-project", label: "Create project", enabled: false };
  const callbackWorkspaceEpoch = workspaceRequestEpoch.current;
  const callbackProjectReadEpoch = projectReadEpoch.current;
  React.useEffect(() => {
    if (!uploadPolicy || !operationClient || !context?.capabilities.artifactUpload || !selectedWorkspaceId || selectedWorkspaceId !== context.selectedAuthorizedWorkspaceId || access !== "resolved" || !classification || !retention.trim()) { setUploadCapability(undefined); return; }
    setUploadCapability({ runtimeAdmission: "ADMITTED", classification, retention: retention.trim(), maxChunkBytes: uploadPolicy, client: operationClient });
  }, [uploadPolicy, operationClient, context, selectedWorkspaceId, access, classification, retention]);
  const intake: ArtifactIntakeProjection = { view: "import-media", accessState: access, workspaceName: context?.workspaceName, projectName: selected?.project.title, message: uploadMessage };

  async function openProject(projectId: string, requireObservedListRow = true) {
    const workspaceConfirmed = canInspectDevProjectById(
      projectId, selectedWorkspaceId, context?.selectedAuthorizedWorkspaceId, contextMatchesCurrentClient);
    if (!workspaceConfirmed || !client || !context
      || (requireObservedListRow && (access !== "resolved"
        || !canOpenObservedDevProject(projectId, selectedWorkspaceId, context.selectedAuthorizedWorkspaceId, projects)))) return;
    const requestEpoch = ++projectReadEpoch.current;
    const requestWorkspaceEpoch = workspaceRequestEpoch.current;
    const openedWorkspaceId = selectedWorkspaceId;
    const readbackClient = client;
    const readbackToken = token;
    const readbackTenantId = context.tenantId;
    const readbackPrincipalId = context.principalId;
    setProjectLookupPending(true);
    setSelected(null); setRevision(null);
    setProjectMessage(requireObservedListRow ? "Loading the current project head…" : "Checking this exact project in the confirmed workspace…");
    try {
      const currentReadback = await readProjectForCurrentClient(
        readbackClient, () => projectReadEpoch.current === requestEpoch && workspaceRequestEpoch.current === requestWorkspaceEpoch
          ? currentClientRef.current : null, projectId,
        { tenantId: readbackTenantId, workspaceId: context.selectedAuthorizedWorkspaceId },
      );
      if (!currentReadback || projectReadEpoch.current !== requestEpoch || workspaceRequestEpoch.current !== requestWorkspaceEpoch) return;
      const { read, exact } = currentReadback;
      if (!openedWorkspaceId || read.scope !== "DEV_ONLY" || read.project.projectId !== projectId
        || read.project.workspaceId !== openedWorkspaceId || read.project.tenantId !== readbackTenantId
        || exact.scope !== "DEV_ONLY" || exact.revision.projectId !== read.project.projectId
        || exact.revision.tenantId !== readbackTenantId || exact.revision.revisionId !== read.currentRevision.revisionId) {
        throw new Error("Project is outside the confirmed workspace or its exact current revision could not be confirmed.");
      }
      setProjectReadbackBinding({
        client: readbackClient,
        accessToken: readbackToken,
        tenantId: readbackTenantId,
        principalId: readbackPrincipalId,
        projectId: read.project.projectId,
        workspaceId: read.project.workspaceId,
        ownerPrincipalId: read.project.ownerPrincipalId,
      });
      setSelected(read); setRevision(exact.revision);
      setProjectMessage(requireObservedListRow ? "" : "Project and exact revision read back from the confirmed workspace. Project listing remains unavailable.");
    } catch (error) {
      if (projectReadEpoch.current === requestEpoch && workspaceRequestEpoch.current === requestWorkspaceEpoch) {
        setSelected(null); setRevision(null); setProjectMessage(safeMessage(error));
      }
    } finally {
      if (projectReadEpoch.current === requestEpoch && workspaceRequestEpoch.current === requestWorkspaceEpoch) setProjectLookupPending(false);
    }
  }

  const onRevisionObserved = React.useCallback((project: DevProject, observed: DevProjectRevision) => {
    if (workspaceRequestEpoch.current !== callbackWorkspaceEpoch || projectReadEpoch.current !== callbackProjectReadEpoch) return;
    if (project.tenantId !== context?.tenantId || project.workspaceId !== selectedWorkspaceId
      || project.projectId !== selected?.project.projectId || project.ownerPrincipalId !== selected.project.ownerPrincipalId
      || !matchesProjectHead(project, observed)) return;
    setSelected((current) => current?.project.projectId === project.projectId
      ? { ...current, project, currentRevision: observed }
      : current);
    setRevision(observed);
    setProjects((current) => current?.map((row) => row.projectId === project.projectId
      ? { ...row, headRevisionId: observed.revisionId }
      : row));
  }, [callbackProjectReadEpoch, callbackWorkspaceEpoch, context?.tenantId, selectedWorkspaceId, selected?.project.projectId, selected?.project.ownerPrincipalId]);

  const onProjectAccessDenied = React.useCallback((deniedProject: DevProject) => {
    if (workspaceRequestEpoch.current !== callbackWorkspaceEpoch || projectReadEpoch.current !== callbackProjectReadEpoch) return;
    const currentProject = selectedProjectRef.current;
    if (!currentProject || currentProject.projectId !== deniedProject.projectId
      || currentProject.tenantId !== deniedProject.tenantId
      || currentProject.workspaceId !== deniedProject.workspaceId
      || currentProject.ownerPrincipalId !== deniedProject.ownerPrincipalId) return;
    workspaceRequestEpoch.current += 1;
    projectReadEpoch.current += 1;
    clearExactVersionRead();
    setAccess("denied"); setProjects(undefined); setSelectedWorkspaceId(null); setSelected(null); setRevision(null);
    setUploadCapability(undefined); setUploadPolicy(null); setCompletedArtifact(null); setUploadMessage("");
    setClassification(""); setRetention("");
    setProjectMessage("Current project access was denied. Project data is hidden.");
  }, [callbackProjectReadEpoch, callbackWorkspaceEpoch, clearExactVersionRead]);

  function updateWorkspaceCandidate(value: string) {
    workspaceRequestEpoch.current += 1;
    projectReadEpoch.current += 1;
    setWorkspaceSelectionPending(false);
    workspaceCandidateEditEpoch.current += 1;
    clearExactVersionRead();
    setWorkspaceCandidate(value); setSelectedWorkspaceId(null); setProjects(undefined); setSelected(null); setRevision(null); setProjectIdDraft(""); setProjectLookupPending(false); setUploadCapability(undefined); setUploadPolicy(null); setCompletedArtifact(null); setUploadMessage(""); setClassification(""); setRetention(""); setAccess("unknown"); setProjectMessage("Confirm the selected workspace through the Shared handoff before project data is shown.");
  }

  const onUploadStateChange = React.useCallback((state: "pending" | "reconciliation-required" | "idle"): void => {
    if (workspaceRequestEpoch.current !== callbackWorkspaceEpoch) return;
    if (state === "pending") { clearExactVersionRead(); setCompletedArtifact(null); }
    if (state === "reconciliation-required") setUploadMessage("Upload outcome is unknown. Reopen the same transfer to reconcile before retrying.");
  }, [callbackWorkspaceEpoch, clearExactVersionRead]);

  return <main className="media-studio">
    <header><h1>Media Studio</h1><p>OIDC bearer verified by the Media host · host-derived DEV_ONLY context · development operations</p></header>
    {!token ? <section aria-labelledby="sign-in"><h2 id="sign-in">Sign in</h2>{oidc ? <button onClick={() => void beginLogin(oidc, browserDeps()).then((url) => { window.location.assign(url); }).catch(() => setAuthMessage("The identity provider could not start sign-in."))}>Sign in with your organization</button> : <p>Sign-in is unavailable until the OIDC issuer and client ID are configured.</p>}<p role="status">{authMessage}</p></section> : <>
      <button onClick={() => clearSession("Disconnected. In-memory identity cleared.")}>Sign out</button>
      <CurrentHostContextGate currentClient={client} contextClient={contextClient}>
      <MediaStudioWorkspaceNavigation artifactVersionAvailable={completedUpload !== null}
        existingDeliveryAvailable={Boolean(contextMatchesCurrentClient && selectedWorkspaceId
          && selectedWorkspaceId === context?.selectedAuthorizedWorkspaceId && artifactMetadataClient && readDelivery)} />
      <section id="studio-projects" className="media-studio-workspace" aria-label="Projects and timeline" tabIndex={-1}>
      <section aria-label="Workspace selection"><label htmlFor="workspace-selection">Workspace ID</label><input id="workspace-selection" value={workspaceCandidate} onChange={(event) => updateWorkspaceCandidate(event.target.value)} /><button type="button" onClick={() => void confirmWorkspaceSelection()} disabled={!context || !workspaceCandidate.trim() || access === "loading" || workspaceSelectionPending} aria-busy={workspaceSelectionPending}>{workspaceSelectionPending ? "Confirming workspace…" : "Confirm workspace"}</button></section>
      <FirstUseProjectScreen data={projectWorkflowData} context={contextPort} actionPort={actionPort} actions={[action]} project={projectProjection} onProjectNameDraftChange={setDraft}
        landmark="section" landmarkLabel="Project workspace" />
      {access === "resolved" && projects?.map((project) => canOpenObservedDevProject(project.projectId, selectedWorkspaceId, context?.selectedAuthorizedWorkspaceId, projects) ? <button key={project.projectId} onClick={() => void openProject(project.projectId)}>Open {project.title}</button> : null)}
      {contextMatchesCurrentClient && selectedWorkspaceId && selectedWorkspaceId === context?.selectedAuthorizedWorkspaceId && <section aria-label="Open project by ID">
        <label htmlFor="project-id-lookup">Project ID</label>
        <input id="project-id-lookup" autoComplete="off" value={projectIdDraft} onChange={(event) => setProjectIdDraft(event.target.value)} aria-describedby="project-id-lookup-hint" />
        <p id="project-id-lookup-hint">Open only after the Media host reads this exact project and its current revision in the confirmed workspace.</p>
        <button type="button" onClick={() => void openProject(projectIdDraft.trim(), false)}
          disabled={!canInspectDevProjectById(projectIdDraft, selectedWorkspaceId,
            context?.selectedAuthorizedWorkspaceId, contextMatchesCurrentClient)
            || projectLookupPending || workspaceSelectionPending}
          aria-busy={projectLookupPending}>{projectLookupPending ? "Reading project…" : "Open project by ID"}</button>
      </section>}
      {selectedWorkspaceId && selectedWorkspaceId !== context?.selectedAuthorizedWorkspaceId && <p role="status">Project readback is unavailable because the confirmed workspace differs from the DEV context.</p>}
      {projectMessage && <p role="status">{projectMessage}</p>}
      {selected && revision && projectReadbackBinding && client && contextMatchesCurrentClient && selectedWorkspaceId === context?.selectedAuthorizedWorkspaceId && selected.project.workspaceId === selectedWorkspaceId
        && <React.Suspense fallback={<p role="status" aria-live="polite">Loading the selected project timeline…</p>}>
          <MediaStudioProjectWorkspace client={client} accessToken={token} getAccessToken={getAccessToken} tenantId={context?.tenantId ?? null}
            canonicalClient={canonicalClient}
            projectReadbackBinding={projectReadbackBinding}
            principalId={context?.principalId ?? null} project={selected.project} revision={revision}
            onRevisionObserved={onRevisionObserved} onAccessDenied={onProjectAccessDenied} onInspectJob={inspectJob} />
        </React.Suspense>}
      </section>
      {context?.capabilities.artifactUpload && selectedWorkspaceId === context.selectedAuthorizedWorkspaceId && access === "resolved" && <section aria-label="Upload policy selection"><label>Classification <select value={classification} onChange={(event) => setClassification(event.target.value as typeof classification)}><option value="">Select classification</option><option value="PUBLIC">PUBLIC</option><option value="INTERNAL">INTERNAL</option><option value="CONFIDENTIAL">CONFIDENTIAL</option><option value="RESTRICTED">RESTRICTED</option></select></label><label>Retention duration (ISO-8601) <input value={retention} onChange={(event) => setRetention(event.target.value)} placeholder="e.g. PT24H" /></label></section>}
      <section id="studio-artifact-intake" className="media-studio-workspace" aria-label="Import media" tabIndex={-1}>
      <ArtifactIntakeScreen data={intakeWorkflowData} context={contextPort} actionPort={actionPort} intake={intake} uploadCapability={uploadCapability}
        landmark="section" landmarkLabel="Artifact intake"
        onArtifactCompleted={(artifact) => { if (workspaceRequestEpoch.current !== callbackWorkspaceEpoch) return; setCompletedArtifact(artifact); setUploadMessage("Upload completed and artifact identity was read from the owner response."); }}
        onUploadCompleted={(artifact, uploadId) => { if (workspaceRequestEpoch.current !== callbackWorkspaceEpoch) return; clearExactVersionRead(); setCompletedUpload({ artifact, uploadId }); }}
        onUploadStateChange={onUploadStateChange} />
      </section>
      <JobStatusLookup key={jobLookupRequest?.sequence ?? 0} initialJobId={jobLookupRequest?.jobId ?? null}
        readClient={canonicalClient} tenantId={context?.tenantId ?? null}
        principalId={context?.principalId ?? null} data={jobStatusWorkflowData} context={contextPort} actionPort={actionPort} />
      <JobListLookup readClient={canonicalClient} onInspectJob={inspectJob} />
      {completedArtifact && <p>Artifact {completedArtifact.artifactId} · SHA-256 {completedArtifact.sha256}</p>}
      {completedUpload && access === "resolved" && selectedWorkspaceId === context?.selectedAuthorizedWorkspaceId && <section id="studio-exact-artifact-version" tabIndex={-1} aria-label="Exact artifact version inspection">
          <h2>Inspect exact artifact version</h2>
          <p>Metadata is read for the exact owner-issued version of this completed upload. This read does not establish availability, rights, consent, or processing permission.</p>
          {context?.capabilities.artifactUpload && context.capabilities.artifactRead
            ? <button type="button" onClick={() => { void inspectCompletedArtifactVersion(); }} disabled={exactVersionRead.state === "loading"}>
              Inspect exact artifact version
            </button>
            : <p role="status">Exact artifact-version inspection is not admitted by the current verified owner context. No version read was requested.</p>}
          {exactVersionRead.state === "loading" && <p role="status">Inspecting the owner-issued artifact version under the current caller scope…</p>}
          {exactVersionRead.state === "denied" && <p role="status">Current artifact-read authority was denied. No version metadata is shown.</p>}
          {exactVersionRead.state === "not-visible" && <p role="status">No exact artifact-version metadata is visible in this caller scope. This does not establish global absence.</p>}
          {exactVersionRead.state === "unknown" && <p role="status">Exact artifact-version metadata is unavailable or invalid. The result remains unknown.</p>}
          {exactVersionRead.state === "observed" && <>
            <p role="status">Exact artifact-version metadata was observed. Integrity and lifecycle dispositions remain UNKNOWN.</p>
            <dl aria-label="Exact artifact version">
              <div><dt>Artifact ID</dt><dd><code>{exactVersionRead.value.artifactId}</code></dd></div>
              <div><dt>Version ID</dt><dd><code>{exactVersionRead.value.versionId}</code></dd></div>
              <div><dt>Declared media type</dt><dd>{exactVersionRead.value.metadata.outputs[0].payload.declaredMediaType}</dd></div>
              <div><dt>Declared byte length</dt><dd>{exactVersionRead.value.metadata.outputs[0].payload.declaredByteLength}</dd></div>
              <div><dt>Observed at</dt><dd>{exactVersionRead.value.metadata.observedAt}</dd></div>
              <div><dt>Integrity disposition</dt><dd>UNKNOWN</dd></div>
              <div><dt>Lifecycle disposition</dt><dd>UNKNOWN</dd></div>
            </dl>
          </>}
        </section>}
      {contextMatchesCurrentClient && token && context && selectedWorkspaceId === context.selectedAuthorizedWorkspaceId && <>
        <StudioKnownReview key={JSON.stringify([context.tenantId, context.principalId, selectedWorkspaceId])}
          getAccessToken={getAccessToken} tenantId={context.tenantId} principalId={context.principalId} />
        {artifactMetadataClient && readDelivery && artifactReview && operationClient && deliveryClient &&
          <ExistingArtifactDelivery key={JSON.stringify([context.tenantId, context.principalId, selectedWorkspaceId])}
            metadata={artifactMetadataClient} readDelivery={readDelivery} review={artifactReview}
            artifactClient={operationClient} exportClient={deliveryClient} tenant={context.tenantId} principal={context.principalId} />}
      </>}
      </CurrentHostContextGate>
    </>}
  </main>;
}

const root = document.getElementById("root");
if (!root) throw new Error("Media Studio mount is missing.");
createRoot(root).render(<App />);
