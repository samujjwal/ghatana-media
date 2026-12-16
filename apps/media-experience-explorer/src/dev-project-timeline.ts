import "./dev-project-timeline-react";
import { OidcLoginError, OidcSessionRenewal, beginLogin, browserDeps, completeLogin, discardOidcSession, isCallback, isOidcSessionExpired, readOidcConfig, type OidcSession } from "./oidc-login";
import {
  J01_RETURN_TARGET,
  J01ApiError,
  J01FirstUseClient,
  applyJ01ProjectPage,
  consumeJ01ReturnTarget,
  EMPTY_J01_PAGE,
  preserveJ01ReturnTarget,
  readOidcIdentityAssertion,
  type J01AccessSession,
  type J01PageState,
} from "./j01-first-use-client";
import { openCreatedProjectWorkspace, openExistingProject } from "./dev-open-project";
import { createDevProjectOutputsClient } from "./dev-project-outputs-client";
import { MediaCanonicalClient } from "@audio-video/client/canonical-operations";
import type { CanonicalJobListReadClient } from "@audio-video/ui/screens";
import type { DevProjectOutputsPort } from "@audio-video/ui/screens";
import { clearForeignOfflineWorkspacePointer, clearOfflineWorkspacePointer, observesOfflineHead, readOfflineWorkspacePointer, restoredRevision, writeOfflineWorkspacePointer, type OfflineWorkspacePointer } from "./dev-offline-workspace";
import {
  MediaDevProjectTimelineError,
  MediaDevProjectTimelineClient,
  type DevProject,
  type DevProjectListObserved,
  type DevProjectListRecord,
  type DevProjectListResult,
  type DevProjectTimelineClientOptions,
  type DevRevisionRead,
  type CreateDevTimelineRequest,
  type EditDevTimelineRequest,
  type RestoreDevProjectRevisionRequest,
  type DevProjectContext,
  type DevProjectCreated,
  type DevProjectRead,
  type DevProjectRevision,
} from "@audio-video/client/dev-project-timeline";

const byId = <T extends HTMLElement>(id: string): T => {
  const element = document.getElementById(id);
  if (!element) throw new Error(`Missing page element: ${id}`);
  return element as T;
};

/** Reports every head the page observes so offline drafts are always authored against the last known head. */
class ObservingClient extends MediaDevProjectTimelineClient {
  constructor(options: DevProjectTimelineClientOptions, private readonly observe: (revision: DevProjectRevision, currentRead: boolean) => void) { super(options); }
  override async getProject(projectId: string, signal?: AbortSignal): Promise<DevProjectRead> {
    const read = await super.getProject(projectId, signal); this.observe(read.currentRevision, true); return read;
  }
  override async createTimeline(projectId: string, request: CreateDevTimelineRequest, signal?: AbortSignal): Promise<DevRevisionRead> {
    const read = await super.createTimeline(projectId, request, signal); this.observe(read.revision, false); return read;
  }
  override async editTimeline(projectId: string, timelineId: string, request: EditDevTimelineRequest, signal?: AbortSignal): Promise<DevRevisionRead> {
    const read = await super.editTimeline(projectId, timelineId, request, signal); this.observe(read.revision, false); return read;
  }
  override async restoreRevision(projectId: string, request: RestoreDevProjectRevisionRequest, signal?: AbortSignal): Promise<DevRevisionRead> {
    const read = await super.restoreRevision(projectId, request, signal); this.observe(read.revision, false); return read;
  }
}

type ProjectRequest = { selectedAuthorizedWorkspaceId: string; title: string; requestId: string };
type ProjectCreateRecovery = {
  readonly version: 1;
  readonly tenantId: string;
  readonly principalId: string;
  readonly request: ProjectRequest;
};
const PROJECT_CREATE_RECOVERY_KEY = "media.dev.project-create-recovery.v1";
const PROJECT_CREATE_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;

function isProjectRequest(value: unknown): value is ProjectRequest {
  if (!value || typeof value !== "object" || Array.isArray(value)) return false;
  const request = value as Record<string, unknown>;
  const keys = Object.keys(request);
  return keys.length === 3
    && keys.includes("selectedAuthorizedWorkspaceId")
    && keys.includes("title")
    && keys.includes("requestId")
    && typeof request.selectedAuthorizedWorkspaceId === "string"
    && PROJECT_CREATE_ID.test(request.selectedAuthorizedWorkspaceId)
    && typeof request.title === "string"
    && request.title.trim().length > 0
    && [...request.title].length <= 200
    && typeof request.requestId === "string"
    && PROJECT_CREATE_ID.test(request.requestId);
}

function readProjectCreateRecovery(): ProjectCreateRecovery | null {
  try {
    const raw = window.sessionStorage.getItem(PROJECT_CREATE_RECOVERY_KEY);
    if (!raw) return null;
    const value: unknown = JSON.parse(raw);
    if (!value || typeof value !== "object" || Array.isArray(value)) return null;
    const recovery = value as Record<string, unknown>;
    const keys = Object.keys(recovery);
    if (keys.length !== 4 || !keys.includes("version") || !keys.includes("tenantId")
      || !keys.includes("principalId") || !keys.includes("request") || recovery.version !== 1
      || typeof recovery.tenantId !== "string" || recovery.tenantId.trim().length === 0
      || typeof recovery.principalId !== "string" || recovery.principalId.trim().length === 0
      || !isProjectRequest(recovery.request)) {
      window.sessionStorage.removeItem(PROJECT_CREATE_RECOVERY_KEY);
      return null;
    }
    return {
      version: 1,
      tenantId: recovery.tenantId,
      principalId: recovery.principalId,
      request: recovery.request,
    };
  } catch {
    return null;
  }
}

function writeProjectCreateRecovery(recovery: ProjectCreateRecovery): boolean {
  try {
    window.sessionStorage.setItem(PROJECT_CREATE_RECOVERY_KEY, JSON.stringify(recovery));
    return true;
  } catch {
    return false;
  }
}

function clearProjectCreateRecovery(): void {
  try { window.sessionStorage.removeItem(PROJECT_CREATE_RECOVERY_KEY); }
  catch { /* retaining a resolved request only permits safe idempotent replay */ }
}

type WorkspaceDetail = { readonly client: MediaDevProjectTimelineClient; readonly project: DevProjectRead["project"]; readonly revision: DevProjectRevision; readonly outputs: DevProjectOutputsPort; readonly principalId: string; readonly jobsClient: CanonicalJobListReadClient | null };
const origin = window.location.origin;
const hostChip = byId<HTMLSpanElement>("host-origin");
const status = byId<HTMLParagraphElement>("status");
const contextFields = byId<HTMLDListElement>("context-fields");
const forgetButton = byId<HTMLButtonElement>("forget-token");
const oidcButton = byId<HTMLButtonElement>("oidc-login");
const j01OidcButton = byId<HTMLButtonElement>("j01-oidc-login");
const j01WorkspaceForm = byId<HTMLFormElement>("j01-workspace-form");
const j01WorkspaceIdInput = byId<HTMLInputElement>("j01-workspace-id");
const j01ConfirmButton = byId<HTMLButtonElement>("j01-confirm-workspace");
const j01Status = byId<HTMLParagraphElement>("j01-status");
const j01ProjectsPanel = byId<HTMLElement>("j01-projects-panel");
const j01ProjectsStatus = byId<HTMLParagraphElement>("j01-projects-status");
const j01ProjectsList = byId<HTMLUListElement>("j01-projects");
const j01RefreshButton = byId<HTMLButtonElement>("j01-refresh-projects");
const j01LoadMoreButton = byId<HTMLButtonElement>("j01-load-more");
const projectForm = byId<HTMLFormElement>("project-form");
const projectTitleInput = byId<HTMLInputElement>("project-title");
const createProjectButton = byId<HTMLButtonElement>("create-project");
const replayProjectButton = byId<HTMLButtonElement>("replay-project");
const projectResult = byId<HTMLDivElement>("project-result");
const projectJson = byId<HTMLPreElement>("project-json");
const projectSearchInput = byId<HTMLInputElement>("project-search");
const refreshProjectListButton = byId<HTMLButtonElement>("refresh-project-list");
const loadMoreProjectsButton = byId<HTMLButtonElement>("load-more-projects");
const projectListStatus = byId<HTMLParagraphElement>("project-list-status");
const projectList = byId<HTMLUListElement>("project-list");
const openProjectForm = byId<HTMLFormElement>("open-project-form");
const openProjectIdInput = byId<HTMLInputElement>("open-project-id");
const openProjectButton = byId<HTMLButtonElement>("open-project");
const workspacePanel = byId<HTMLElement>("timeline-workspace-panel");
const workspaceRoot = byId<HTMLDivElement>("timeline-workspace-root");
const reviewerPanel = byId<HTMLElement>("reviewer-panel");
const reviewerRoot = byId<HTMLDivElement>("review-workspace-root");
const restorePanel = byId<HTMLElement>("offline-restore-panel");
const restoreRoot = byId<HTMLDivElement>("offline-restore-root");

let oidcSession: OidcSession | null = null;
let sessionGeneration = 0;
let client: MediaDevProjectTimelineClient | null = null;
let context: DevProjectContext | null = null;
let lastCreateRequest: ProjectRequest | null = null;
let unresolvedProjectCreate = false;
let pendingProjectCreateRecovery = readProjectCreateRecovery();
let observedProjects: DevProjectListRecord[] = [];
let projectListSnapshotRef: string | null = null;
let projectListObservedAt: string | null = null;
let projectListNextPageToken: string | null = null;
let projectListBusy = false;
let projectListGeneration = 0;
let j01Session: J01AccessSession | null = null;
let j01OidcSession: OidcSession | null = null;
let j01Client = new J01FirstUseClient(() => j01Session);
let j01WorkspaceId: string | null = null;
let j01PageState: J01PageState = EMPTY_J01_PAGE;
let j01Busy = false;
let j01Generation = 0;

hostChip.textContent = origin;

async function activeAccessToken(): Promise<string> {
  const session = oidcSession;
  if (!session) return "";
  await sessionRenewal?.refreshIfNeeded(session);
  if (oidcSession !== session) return "";
  if (isOidcSessionExpired(session)) {
    disconnectProject("Signed-in access token expired. Sign in again.", false);
    return "";
  }
  return session.accessToken;
}

async function accessTokenFor(session: OidcSession, generation: number): Promise<string> {
  if (sessionGeneration !== generation || oidcSession !== session) {
    throw new Error("The signed-in identity is no longer active.");
  }
  await sessionRenewal?.refreshIfNeeded(session);
  if (sessionGeneration !== generation || oidcSession !== session) {
    throw new Error("The signed-in identity is no longer active.");
  }
  if (isOidcSessionExpired(session)) {
    disconnectProject("Signed-in access token expired. Sign in again.", false);
    throw new Error("The signed-in access token expired.");
  }
  return session.accessToken;
}

// ---- offline drafts: last-opened-project pointer, head observation, offline reload restore ----
let openProject: DevProject | null = null;
let openTimelineIds: readonly string[] = [];
// An offline view must never borrow a later session's bearer or observe its head.
const offlineClient = new ObservingClient({ baseUrl: origin, bearerToken: () => "" }, () => undefined);

function createRecentJobsClient(activeClient: MediaDevProjectTimelineClient, activeContext: DevProjectContext): CanonicalJobListReadClient {
  return new MediaCanonicalClient({
    baseUrl: origin,
    tenantId: activeContext.tenantId,
    getAccessToken: async () => client === activeClient ? (await activeAccessToken()) || undefined : undefined,
    defaultHeaders: { "X-Principal-Id": activeContext.principalId },
  });
}

function scopedPointer(): OfflineWorkspacePointer | null {
  if (!context && (navigator.onLine || isCallback(window.location.search))) return null;
  const pointer = readOfflineWorkspacePointer();
  if (context && pointer && (context.principalId !== pointer.principalId
    || context.tenantId !== pointer.project.tenantId
    || context.selectedAuthorizedWorkspaceId !== pointer.project.workspaceId)) return null;
  return pointer;
}

function observeHead(revision: DevProjectRevision, currentRead: boolean): void {
  const pointer = scopedPointer();
  const project = openProject ?? pointer?.project ?? null;
  if (!project || !observesOfflineHead(project, revision, currentRead)) return;
  openProject = openProject ? { ...openProject, headRevisionId: revision.revisionId } : null;
  const timelineIds = revision.timelines.map((item) => item.graph.timelineId);
  if (openProject) openTimelineIds = timelineIds;
  const principalId = context?.principalId ?? pointer?.principalId;
  if (principalId) {
    writeOfflineWorkspacePointer({ v: 1, principalId, project: { ...project, headRevisionId: revision.revisionId }, timelineIds });
  }
  for (const root of [workspaceRoot, restoreRoot]) {
    root.dispatchEvent(new CustomEvent<DevProjectRevision>("media-dev-head-observed", { detail: revision }));
  }
}

function showRestorePanel(): void {
  const pointer: OfflineWorkspacePointer | null = openProject ? null : scopedPointer();
  restorePanel.hidden = pointer === null;
  restoreRoot.dispatchEvent(new CustomEvent<WorkspaceDetail | null>("media-dev-offline-restore", {
    detail: pointer ? { client: context && client ? client : offlineClient, project: pointer.project, revision: restoredRevision(pointer),
      outputs: null as unknown as DevProjectOutputsPort, principalId: pointer.principalId, jobsClient: null } : null,
  }));
}

function rememberOpenedWorkspace(project: DevProject, revision: DevProjectRevision): void {
  openProject = project;
  openTimelineIds = revision.timelines.map((item) => item.graph.timelineId);
  if (context) {
    writeOfflineWorkspacePointer({ v: 1, principalId: context.principalId, project, timelineIds: openTimelineIds });
  }
  showRestorePanel(); // the live workspace carries its own drafts panel; never mount two
}

// App-shell worker: lets a reload while offline still open this page (and its encrypted drafts). Best effort.
if ("serviceWorker" in navigator) {
  navigator.serviceWorker.register("/dev-offline-sw.js", { scope: "/" }).catch(() => undefined);
}
showRestorePanel();

/** Connects only with the short-lived session issued by the configured OIDC provider. */
async function connectWithSession(session: OidcSession): Promise<void> {
  if (!session.accessToken || isOidcSessionExpired(session)) {
    announce("The identity-provider sign-in expired before the host could be connected. Sign in again.", "error");
    return;
  }
  const generation = ++sessionGeneration;
  oidcSession = session;
  sessionRenewal?.activate(session, () => {
    if (oidcSession === session && sessionGeneration === generation) disconnectProject("Signed-in access token expired. Sign in again.", false);
  });
  let connectedClient: ObservingClient;
  try {
    connectedClient = new ObservingClient({
      baseUrl: origin,
      bearerToken: () => client === connectedClient ? accessTokenFor(session, generation) : "",
    }, (revision, currentRead) => { if (client === connectedClient) observeHead(revision, currentRead); });
  }
  catch (error) { announce(errorMessage(error), "error"); return; }
  client = connectedClient;
  oidcButton.disabled = true;
  forgetButton.disabled = false;
  announce("Reading DEV_ONLY host context…");
  try {
    const verifiedContext = await connectedClient.getContext();
    if (client !== connectedClient) return;
    if (context && (context.tenantId !== verifiedContext.tenantId
      || context.principalId !== verifiedContext.principalId
      || context.selectedAuthorizedWorkspaceId !== verifiedContext.selectedAuthorizedWorkspaceId)) {
      clearObservedProjectList("Verified identity or workspace changed. Starting a new project snapshot.");
    }
    clearForeignOfflineWorkspacePointer({ tenantId: verifiedContext.tenantId, principalId: verifiedContext.principalId,
      workspaceId: verifiedContext.selectedAuthorizedWorkspaceId });
    context = verifiedContext;
    showRestorePanel();
    renderContext(context);
    const hasPendingCreateRecovery = restoreProjectCreateRecovery(verifiedContext);
    setConnected(true);
    reviewerPanel.hidden = false;
    reviewerRoot.dispatchEvent(new CustomEvent<DevProjectOutputsPort | null>("media-dev-reviewer", {
      detail: createDevProjectOutputsClient({
        origin, bearerToken: () => client === connectedClient ? accessTokenFor(session, generation) : "", principalId: context.principalId,
      }),
    }));
    if (!hasPendingCreateRecovery) announce(`Connected to the local host. Scope: ${context.scope}.`, "success");
    void loadProjectPage(true);
    projectTitleInput.focus();
  } catch (error) { if (client === connectedClient) announce(errorMessage(error), "error"); }
}

function restoreProjectCreateRecovery(verifiedContext: DevProjectContext): boolean {
  const pending = pendingProjectCreateRecovery;
  if (!pending) return false;
  unresolvedProjectCreate = true;
  const sameOwnerAndWorkspace = pending.tenantId === verifiedContext.tenantId
    && pending.principalId === verifiedContext.principalId
    && pending.request.selectedAuthorizedWorkspaceId === verifiedContext.selectedAuthorizedWorkspaceId;
  if (!sameOwnerAndWorkspace) {
    lastCreateRequest = null;
    announce("An unresolved project create is bound to another verified owner or workspace. No new create is available in this session.", "error");
    return true;
  }
  lastCreateRequest = pending.request;
  projectTitleInput.value = pending.request.title;
  announce("An unresolved project create was restored for this verified owner and workspace. Replay the same request to reconcile it.");
  return true;
}

// Optional OIDC sign-in, shown only when an issuer and client id are configured at build/dev-server start.
const oidcConfig = (() => {
  try { return readOidcConfig(import.meta.env, window.location); }
  catch (error) { announce(errorMessage(error), "error"); return null; }
})();
const sessionRenewal = oidcConfig ? new OidcSessionRenewal(oidcConfig, browserDeps()) : null;
if (oidcConfig) {
  oidcButton.hidden = false;
  j01OidcButton.hidden = false;
  byId<HTMLParagraphElement>("oidc-help").hidden = false;
  oidcButton.addEventListener("click", async () => {
    oidcButton.disabled = true;
    announce("Redirecting to the identity provider…");
    try { window.location.assign(await beginLogin(oidcConfig, browserDeps())); }
    catch (error) { oidcButton.disabled = false; announce(errorMessage(error), "error"); }
  });
  j01OidcButton.addEventListener("click", async () => {
    j01OidcButton.disabled = true;
    j01Status.textContent = "Saving the allowlisted project-list destination and redirecting to sign-in…";
    try {
      preserveJ01ReturnTarget(browserDeps().storage);
      window.location.assign(await beginLogin(oidcConfig, browserDeps()));
    } catch (error) {
      try { consumeJ01ReturnTarget(browserDeps().storage); } catch { /* discard an invalid return target */ }
      j01OidcButton.disabled = false;
      j01Status.textContent = "UNKNOWN: sign-in could not be started. No workspace was selected.";
      announce(errorMessage(error), "error");
    }
  });
  if (isCallback(window.location.search)) {
    const search = window.location.search;
    // The authorization response is single-use: remove it from the address bar and history immediately.
    window.history.replaceState(null, "", window.location.pathname);
    completeLogin(oidcConfig, search, browserDeps())
      .then((session) => {
        let destination: typeof J01_RETURN_TARGET | null;
        try { destination = consumeJ01ReturnTarget(browserDeps().storage); }
        catch {
          j01Status.textContent = "UNKNOWN: the saved return destination was not allowed. No host request was sent.";
          return;
        }
        if (destination === J01_RETURN_TARGET) {
          startJ01Session(session);
          return;
        }
        return connectWithSession(session);
      })
      .catch((error) => announce(error instanceof OidcLoginError ? error.message : errorMessage(error), "error"));
  }
}

function clearJ01ProjectList(message: string, outcome: "UNKNOWN" | "DENIED" = "UNKNOWN"): void {
  j01Generation += 1;
  j01Busy = false;
  j01PageState = outcome === "DENIED"
    ? { ...EMPTY_J01_PAGE, outcome: "DENIED", reason: "ACCESS_DENIED" }
    : EMPTY_J01_PAGE;
  j01ProjectsList.replaceChildren();
  j01ProjectsStatus.textContent = message;
  updateJ01Controls();
}

function updateJ01Controls(): void {
  const ready = j01Session !== null && j01WorkspaceId !== null;
  j01ConfirmButton.disabled = j01Busy || j01Session === null;
  j01RefreshButton.disabled = j01Busy || !ready;
  j01LoadMoreButton.hidden = j01PageState.nextPageToken === null;
  j01LoadMoreButton.disabled = j01Busy || !ready || j01PageState.nextPageToken === null;
}

function renderJ01ProjectList(): void {
  j01ProjectsList.replaceChildren();
  for (const project of j01PageState.records) {
    const item = document.createElement("li");
    item.textContent = `${project.title} · ${project.projectState} · ${project.projectId} · Head ${project.headRevisionId}`;
    j01ProjectsList.append(item);
  }
}

function startJ01Session(session: OidcSession): void {
  const identity = readOidcIdentityAssertion(session.accessToken);
  if (!identity) {
    discardOidcSession(session);
    j01OidcSession = null;
    j01Session = null;
    j01WorkspaceForm.hidden = true;
    j01OidcButton.hidden = false;
    j01Status.textContent = "UNKNOWN: The signed-in token has no usable tenant and principal assertion. No host request was sent.";
    clearJ01ProjectList("No current project observation.");
    return;
  }
  j01OidcSession = session;
  j01Session = {
    ...identity,
    accessToken: session.accessToken,
    get expiresAtMs() { return session.expiresAtMs; },
    getAccessToken: async () => {
      if (j01OidcSession !== session) throw new Error("The signed-in identity is no longer active.");
      await sessionRenewal?.refreshIfNeeded(session);
      if (j01OidcSession !== session || isOidcSessionExpired(session)) {
        throw new Error("The signed-in identity is no longer active.");
      }
      return session.accessToken;
    },
  };
  sessionRenewal?.activate(session, () => {
    if (j01OidcSession === session) disconnectProject("Signed-in access token expired. Sign in again.", false);
  });
  j01WorkspaceId = null;
  j01PageState = EMPTY_J01_PAGE;
  j01ProjectsPanel.hidden = true;
  j01WorkspaceIdInput.value = "";
  j01WorkspaceForm.hidden = false;
  j01OidcButton.hidden = true;
  forgetButton.disabled = false;
  j01Status.textContent = "Signed in. Select a workspace explicitly; no workspace has been confirmed yet.";
  clearJ01ProjectList("No current project observation.");
  j01WorkspaceIdInput.focus();
}

async function loadJ01Projects(reset: boolean): Promise<void> {
  const activeSession = j01Session;
  const activeWorkspaceId = j01WorkspaceId;
  if (!activeSession || !activeWorkspaceId || j01Busy) return;
  const pageToken = reset ? undefined : j01PageState.nextPageToken ?? undefined;
  if (!reset && !pageToken) return;
  if (reset) {
    j01Generation += 1;
    j01PageState = EMPTY_J01_PAGE;
  }
  const generation = j01Generation;
  // Hide the previous observation while the host re-checks current membership and row policy.
  j01ProjectsList.replaceChildren();
  j01ProjectsStatus.textContent = reset
    ? "Checking current workspace membership and project access…"
    : "Checking the next page against current access…";
  j01Busy = true;
  updateJ01Controls();
  try {
    const page = await j01Client.listProjects(activeWorkspaceId, pageToken);
    if (generation !== j01Generation || j01Session !== activeSession || j01WorkspaceId !== activeWorkspaceId) return;
    j01PageState = applyJ01ProjectPage(j01PageState, page, {
      tenantId: activeSession.tenantId,
      principalId: activeSession.principalId,
      workspaceId: activeWorkspaceId,
    }, reset);
    if (j01PageState.outcome === "DENIED") {
      j01ProjectsStatus.textContent = "DENIED: current access to this project list was refused. No rows or page token are shown.";
    } else if (j01PageState.outcome === "UNKNOWN") {
      j01ProjectsStatus.textContent = `UNKNOWN: a current project-list page could not be confirmed (${j01PageState.reason ?? "QUERY_UNAVAILABLE"}). No rows or page token are shown.`;
    } else {
      renderJ01ProjectList();
      j01ProjectsStatus.textContent = j01PageState.records.length === 0
        ? `Current observation ${j01PageState.snapshotRef} returned no project rows.`
        : `Current observation ${j01PageState.snapshotRef} contains ${j01PageState.records.length} project rows.`;
    }
  } catch {
    if (generation !== j01Generation || j01Session !== activeSession || j01WorkspaceId !== activeWorkspaceId) return;
    clearJ01ProjectList("UNKNOWN: the current project-list page could not be confirmed. No rows or page token are shown.");
  } finally {
    if (generation === j01Generation && j01Session === activeSession && j01WorkspaceId === activeWorkspaceId) {
      j01Busy = false;
      updateJ01Controls();
    }
  }
}

j01WorkspaceForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  const activeSession = j01Session;
  if (!activeSession || j01Busy) return;
  const requestedWorkspaceId = j01WorkspaceIdInput.value;
  j01WorkspaceId = null;
  j01ProjectsPanel.hidden = true;
  clearJ01ProjectList("No current project observation.");
  j01Busy = true;
  j01ConfirmButton.disabled = true;
  j01Status.textContent = "Confirming the explicitly selected workspace with the host…";
  try {
    await j01Client.confirmWorkspaceSelection(requestedWorkspaceId);
    if (j01Session !== activeSession) return;
    j01WorkspaceId = requestedWorkspaceId;
    j01ProjectsPanel.hidden = false;
    j01Status.textContent = "The host confirmed and retained this workspace preference. Current access is checked again on every project-list page.";
    window.location.hash = "find-projects";
    j01Busy = false;
    updateJ01Controls();
    await loadJ01Projects(true);
  } catch (error) {
    if (j01Session !== activeSession) return;
    const outcome = typeof error === "object" && error !== null && "outcome" in error && error.outcome === "DENIED" ? "DENIED" : "UNKNOWN";
    const httpStatus = error instanceof J01ApiError ? error.httpStatus : null;
    j01Status.textContent = outcome === "DENIED"
      ? "DENIED: the host refused this workspace selection. Selection is not confirmed; no project data is shown."
      : `UNKNOWN: the host did not confirm this workspace selection${httpStatus === null ? "" : ` (HTTP ${httpStatus})`}. No navigation or project query was made.`;
    clearJ01ProjectList(outcome === "DENIED"
      ? "DENIED: no current project observation.": "UNKNOWN: no current project observation.", outcome);
  } finally {
    if (j01Session === activeSession) {
      j01Busy = false;
      updateJ01Controls();
    }
  }
});

j01RefreshButton.addEventListener("click", () => { void loadJ01Projects(true); });
j01LoadMoreButton.addEventListener("click", () => { void loadJ01Projects(false); });

forgetButton.addEventListener("click", () => disconnectProject("Disconnected.", true));

function disconnectProject(message: string, focusLogin: boolean): void {
  // An explicit disconnect locks the offline restore shortcut even when the network
  // is down. Token expiry can still leave an offline draft available for review.
  if (focusLogin && context) {
    clearOfflineWorkspacePointer({ tenantId: context.tenantId, principalId: context.principalId,
      workspaceId: context.selectedAuthorizedWorkspaceId });
  }
  sessionRenewal?.clear();
  sessionGeneration += 1;
  oidcSession = null;
  client = null;
  context = null;
  lastCreateRequest = null;
  unresolvedProjectCreate = false;
  j01Session = null;
  j01OidcSession = null;
  j01WorkspaceId = null;
  j01WorkspaceForm.hidden = true;
  j01ProjectsPanel.hidden = true;
  j01OidcButton.hidden = oidcConfig === null;
  j01OidcButton.disabled = false;
  j01Busy = false;
  clearJ01ProjectList("Sign in to select a workspace.");
  j01Status.textContent = "Sign in to select a workspace.";
  if (window.location.hash === "#find-projects") window.history.replaceState(null, "", window.location.pathname);
  clearObservedProjectList("Connect to the local host to observe projects.");
  openProjectIdInput.value = "";
  workspaceRoot.dispatchEvent(new CustomEvent<WorkspaceDetail | null>("media-dev-project-timeline", { detail: null }));
  workspacePanel.hidden = true;
  openProject = null;
  showRestorePanel();
  reviewerPanel.hidden = true;
  reviewerRoot.dispatchEvent(new CustomEvent<DevProjectOutputsPort | null>("media-dev-reviewer", { detail: null }));
  oidcButton.hidden = oidcConfig === null;
  oidcButton.disabled = false;
  forgetButton.disabled = true;
  contextFields.replaceChildren();
  contextFields.hidden = true;
  projectResult.hidden = true;
  projectJson.textContent = "";
  setConnected(false);
  announce(`${message} The in-memory identity and current project context were cleared.${pendingProjectCreateRecovery
    ? " The unresolved project request is retained for same-owner replay."
    : ""}`);
  if (focusLogin && !oidcButton.hidden) oidcButton.focus();
}

projectForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (!client || !context) return;
  if (unresolvedProjectCreate) {
    announce(lastCreateRequest
      ? "Project creation outcome is unknown. Replay the exact saved request before starting another create."
      : "A pending project create belongs to another verified owner or workspace. No new create was sent.", "error");
    return;
  }
  const title = projectTitleInput.value;
  if (!title.trim()) { announce("Project title must contain a non-whitespace character.", "error"); projectTitleInput.focus(); return; }
  if ([...title].length > 200) { announce("Project title must be at most 200 Unicode code points.", "error"); projectTitleInput.focus(); return; }
  const request: ProjectRequest = {
    selectedAuthorizedWorkspaceId: context.selectedAuthorizedWorkspaceId,
    title,
    requestId: createRequestId(),
  };
  const recovery: ProjectCreateRecovery = {
    version: 1,
    tenantId: context.tenantId,
    principalId: context.principalId,
    request,
  };
  if (!writeProjectCreateRecovery(recovery)) {
    announce("Project create identity could not be saved for safe recovery. No request was sent.", "error");
    return;
  }
  pendingProjectCreateRecovery = recovery;
  lastCreateRequest = request;
  await createProject(request, false);
});

projectSearchInput.addEventListener("input", () => renderProjectList());
refreshProjectListButton.addEventListener("click", () => { void loadProjectPage(true); });
loadMoreProjectsButton.addEventListener("click", () => { void loadProjectPage(false); });

replayProjectButton.addEventListener("click", async () => {
  if (lastCreateRequest) await createProject(lastCreateRequest, true);
});

async function createProject(request: ProjectRequest, replay: boolean): Promise<void> {
  const activeClient = client;
  const activeContext = context;
  if (!activeClient || !activeContext) return;
  setBusy(true);
  announce(replay ? "Replaying the same project create request…" : "Creating project…");
  const reconcilingUnknownCreate = replay && unresolvedProjectCreate;
  let createAcknowledged = false;
  let initialRevisionVerified = false;
  try {
    const result: DevProjectCreated = await activeClient.createProject(request);
    if (client !== activeClient) return;
    createAcknowledged = true;
    if (result.scope !== "DEV_ONLY" || result.project.workspaceId !== request.selectedAuthorizedWorkspaceId) throw new Error("Host response did not match the DEV_ONLY workspace request.");
    const exactRevision = await activeClient.getRevision(result.project.projectId, result.initialRevision.revisionId);
    if (client !== activeClient) return;
    if (exactRevision.scope !== "DEV_ONLY" || exactRevision.revision.projectId !== result.project.projectId
      || exactRevision.revision.tenantId !== result.project.tenantId || exactRevision.revision.revisionId !== result.project.headRevisionId
      || exactRevision.revision.revisionId !== result.initialRevision.revisionId || exactRevision.revision.timelines.length !== 0) {
      throw new Error("The exact initial project revision could not be confirmed.");
    }
    initialRevisionVerified = true;
    const workspace = await openCreatedProjectWorkspace(activeClient, activeContext, result, exactRevision.revision);
    if (client !== activeClient) return;
    unresolvedProjectCreate = false;
    pendingProjectCreateRecovery = null;
    clearProjectCreateRecovery();
    renderJson(projectResult, projectJson, result);
    workspacePanel.hidden = false;
    hideReviewerPanel();
    rememberOpenedWorkspace(workspace.project, workspace.currentRevision);
    workspaceRoot.dispatchEvent(new CustomEvent<WorkspaceDetail>("media-dev-project-timeline", {
      detail: {
        client: activeClient, project: workspace.project, revision: workspace.currentRevision,
        outputs: createDevProjectOutputsClient({
          origin, bearerToken: () => client === activeClient ? accessTokenFor(oidcSession!, sessionGeneration) : "", principalId: activeContext.principalId,
        }),
        principalId: activeContext.principalId,
        jobsClient: createRecentJobsClient(activeClient, activeContext),
      },
    }));
    const currentHead = workspace.currentRevision.revisionId;
    const headNote = currentHead === exactRevision.revision.revisionId ? "" : ` Opened current head ${currentHead}.`;
    announce(`${result.createdNow ? "Created" : "Replayed"} DEV_ONLY project ${result.project.projectId}; exact initial revision ${exactRevision.revision.revisionId} reopened.${headNote}`, "success");
    void loadProjectPage(true);
  } catch (error) {
    if (client !== activeClient) return;
    unresolvedProjectCreate = reconcilingUnknownCreate || createAcknowledged || (error instanceof MediaDevProjectTimelineError
      && (error.code === "OUTCOME_UNKNOWN" || error.code === "INVALID_RESPONSE"));
    if (!unresolvedProjectCreate) {
      pendingProjectCreateRecovery = null;
      clearProjectCreateRecovery();
    }
    announce(initialRevisionVerified
      ? "The initial revision was verified, but the current project head could not be opened. Replay the same request to reconcile it."
      : createAcknowledged
        ? "Project creation was acknowledged, but its exact initial revision could not be reopened. Replay the same request to reconcile it."
      : reconcilingUnknownCreate
        ? `The original project creation remains OUTCOME_UNKNOWN. Replay the same request to reconcile it. ${errorMessage(error)}`
        : errorMessage(error), "error");
  } finally { if (client === activeClient) setBusy(false); }
}

openProjectForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (!client || !context) return;
  await openProjectFromOwnerScope(openProjectIdInput.value);
});

async function loadProjectPage(reset: boolean): Promise<void> {
  if (!client || !context || projectListBusy || (!reset && !projectListNextPageToken)) return;
  const pageToken = reset ? undefined : projectListNextPageToken ?? undefined;
  if (reset) {
    projectListGeneration += 1;
    observedProjects = [];
    projectListSnapshotRef = null;
    projectListObservedAt = null;
    projectListNextPageToken = null;
    projectList.replaceChildren();
  }
  const generation = projectListGeneration;
  projectListBusy = true;
  projectListStatus.textContent = reset ? "Observing project metadata in the selected workspace…" : "Loading the next page from the same project snapshot…";
  updateProjectListControls();
  try {
    const page: DevProjectListResult = await client.listProjects(context.selectedAuthorizedWorkspaceId, pageToken);
    if (generation !== projectListGeneration) return;
    if (page.outcome === "UNKNOWN_OBSERVATION") {
      observedProjects = [];
      projectListSnapshotRef = null;
      projectListObservedAt = null;
      projectListNextPageToken = null;
      projectList.replaceChildren();
      projectListStatus.textContent = `Project list outcome is UNKNOWN (${page.reason}). No project rows or continuation token are available.`;
      return;
    }
    if (!reset && (page.snapshotRef !== projectListSnapshotRef || page.observedAt !== projectListObservedAt)) {
      observedProjects = [];
      projectListSnapshotRef = null;
      projectListObservedAt = null;
      projectListNextPageToken = null;
      projectList.replaceChildren();
      projectListStatus.textContent = "The next page did not match the current snapshot. Results were cleared; refresh the project list.";
      return;
    }
    if (reset) {
      projectListSnapshotRef = page.snapshotRef;
      projectListObservedAt = page.observedAt;
    }
    const existingIds = new Set(observedProjects.map((record) => record.projectId));
    if (page.records.some((record) => existingIds.has(record.projectId))) {
      observedProjects = [];
      projectListSnapshotRef = null;
      projectListObservedAt = null;
      projectListNextPageToken = null;
      projectList.replaceChildren();
      projectListStatus.textContent = "The project snapshot repeated a project row across pages. Results were cleared; refresh the project list.";
      return;
    }
    observedProjects = [...observedProjects, ...page.records];
    projectListNextPageToken = page.nextPageToken;
    renderProjectList(page);
  } catch (error) {
    if (generation !== projectListGeneration) return;
    const staleSnapshotLabel = !reset && observedProjects.length > 0 && projectListObservedAt
      ? `Previously observed snapshot from ${projectListObservedAt} remains displayed and is not current. `
      : "";
    projectListStatus.textContent = `${staleSnapshotLabel}${errorMessage(error)}`;
  } finally {
    if (generation === projectListGeneration) {
      projectListBusy = false;
      updateProjectListControls();
    }
  }
}

function clearObservedProjectList(statusMessage: string): void {
  projectListGeneration += 1;
  projectListBusy = false;
  observedProjects = [];
  projectListSnapshotRef = null;
  projectListObservedAt = null;
  projectListNextPageToken = null;
  projectSearchInput.value = "";
  projectList.replaceChildren();
  projectListStatus.textContent = statusMessage;
  updateProjectListControls();
}

function renderProjectList(page?: DevProjectListObserved): void {
  const term = projectSearchInput.value.trim().toLocaleLowerCase();
  const observationLabel = projectListObservedAt
    ? `Snapshot observed at ${projectListObservedAt}; this is not a live currentness guarantee. `
    : "";
  const matches = observedProjects.filter((project) => !term
    || project.title.toLocaleLowerCase().includes(term)
    || project.projectId.toLocaleLowerCase().includes(term));
  projectList.replaceChildren();
  for (const project of matches) {
    const item = document.createElement("li");
    const select = document.createElement("button");
    select.type = "button";
    select.className = "button secondary";
    select.textContent = `${project.title} · ${project.projectState} · ${project.projectId} · Head ${project.headRevisionId}`;
    select.addEventListener("click", () => { void openProjectFromOwnerScope(project.projectId, project.headRevisionId); });
    item.append(select);
    projectList.append(item);
  }
  if (observedProjects.length === 0 && projectListNextPageToken === null) {
    projectListStatus.textContent = `${observationLabel}No projects are visible in this selected workspace in this observed snapshot.`;
  } else if (matches.length === 0 && projectListNextPageToken !== null) {
    projectListStatus.textContent = `${observationLabel}No matches among the ${observedProjects.length} projects observed so far. More pages may contain a match.`;
  } else if (matches.length === 0) {
    projectListStatus.textContent = `${observationLabel}No matches in this observed snapshot (${observedProjects.length} projects).`;
  } else if (projectListNextPageToken !== null) {
    projectListStatus.textContent = `${observationLabel}Showing ${matches.length} matches among ${observedProjects.length} projects observed so far. More pages remain in this snapshot.`;
  } else {
    projectListStatus.textContent = `${observationLabel}Showing ${matches.length} matching projects from this observed snapshot.`;
  }
  if (page && page.records.length === 0 && page.nextPageToken !== null) {
    projectListStatus.textContent = `${observationLabel}This page contained no rows; more pages remain in the same observed snapshot.`;
  }
  updateProjectListControls();
}

function updateProjectListControls(): void {
  const connected = Boolean(client && context);
  projectSearchInput.disabled = !connected || projectListSnapshotRef === null;
  refreshProjectListButton.disabled = !connected || projectListBusy;
  loadMoreProjectsButton.hidden = projectListNextPageToken === null;
  loadMoreProjectsButton.disabled = !connected || projectListBusy || projectListNextPageToken === null;
}

async function openProjectFromOwnerScope(projectId: string, observedHeadRevisionId?: string): Promise<void> {
  const activeClient = client;
  const activeContext = context;
  if (!activeClient || !activeContext) return;
  setBusy(true);
  announce("Reading the selected project from the host before opening it…");
  try {
    const result = await openExistingProject(activeClient, activeContext, projectId);
    if (client !== activeClient) return;
    if (!result.ok) { announce(result.message, "error"); return; }
    const { project, currentRevision } = result.read;
    renderJson(projectResult, projectJson, result.read);
    workspacePanel.hidden = false;
    hideReviewerPanel();
    rememberOpenedWorkspace(project, currentRevision);
    workspaceRoot.dispatchEvent(new CustomEvent<WorkspaceDetail>("media-dev-project-timeline", {
      detail: {
        client: activeClient, project, revision: currentRevision,
        outputs: createDevProjectOutputsClient({
          origin, bearerToken: () => client === activeClient ? accessTokenFor(oidcSession!, sessionGeneration) : "", principalId: activeContext.principalId,
        }),
        principalId: activeContext.principalId,
        jobsClient: createRecentJobsClient(activeClient, activeContext),
      },
    }));
    if (observedHeadRevisionId === undefined) {
      announce(`Opened existing DEV_ONLY project ${project.projectId}; current head revision ${currentRevision.revisionId} read from the host.`, "success");
    } else if (currentRevision.revisionId === observedHeadRevisionId) {
      announce(`Opened existing DEV_ONLY project ${project.projectId}; current head revision ${currentRevision.revisionId} matches the observed snapshot version.`, "success");
    } else {
      announce(`Opened existing DEV_ONLY project ${project.projectId}; current head revision ${currentRevision.revisionId} read from the host. The observed snapshot version ${observedHeadRevisionId} is no longer current.`, "success");
    }
  } catch (error) { if (client === activeClient) announce(errorMessage(error), "error"); }
  finally { if (client === activeClient) setBusy(false); }
}

function renderContext(value: DevProjectContext): void {
  contextFields.replaceChildren();
  for (const [label, field] of [
    ["Scope", value.scope], ["Tenant", value.tenantId], ["Principal", value.principalId],
    ["Selected workspace", value.workspaceName], ["Workspace ID", value.selectedAuthorizedWorkspaceId], ["Authority", value.authority],
  ]) {
    const wrapper = document.createElement("div");
    const term = document.createElement("dt"); term.textContent = label;
    const description = document.createElement("dd"); description.textContent = field;
    wrapper.append(term, description); contextFields.append(wrapper);
  }
  contextFields.hidden = false;
}

function renderJson(container: HTMLElement, output: HTMLPreElement, value: unknown): void {
  output.textContent = JSON.stringify(value, null, 2);
  container.hidden = false;
}

/** The project workspace already carries the review section; never mount two (duplicate ids and controls). */
function hideReviewerPanel(): void {
  reviewerPanel.hidden = true;
  reviewerRoot.dispatchEvent(new CustomEvent<DevProjectOutputsPort | null>("media-dev-reviewer", { detail: null }));
}

function setConnected(connected: boolean): void {
  createProjectButton.disabled = !connected || unresolvedProjectCreate;
  openProjectButton.disabled = !connected;
  replayProjectButton.disabled = !connected || !lastCreateRequest;
  updateProjectListControls();
}

function setBusy(busy: boolean): void {
  oidcButton.disabled = busy || Boolean(context);
  createProjectButton.disabled = busy || !context || unresolvedProjectCreate;
  openProjectButton.disabled = busy || !context;
  replayProjectButton.disabled = busy || !context || !lastCreateRequest;
  updateProjectListControls();
}

function announce(message: string, kind: "error" | "success" | "info" = "info"): void {
  status.textContent = message;
  status.dataset.kind = kind;
}

function errorMessage(error: unknown): string {
  if (error instanceof MediaDevProjectTimelineError) {
    if (error.code === "OUTCOME_UNKNOWN") return `OUTCOME_UNKNOWN: ${error.message}`;
    if (error.code === "INVALID_RESPONSE") return `UNKNOWN: ${error.message}`;
    return `${error.code}: ${error.message}`;
  }
  return error instanceof Error ? error.message : "UNKNOWN: local Media host request failed.";
}

function createRequestId(): string {
  return crypto.randomUUID();
}
