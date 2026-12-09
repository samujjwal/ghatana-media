import React from "react";
import { createRoot, type Root } from "react-dom/client";
import { MediaCanonicalClient, type CanonicalProcessingJob } from "@audio-video/client/canonical-operations";
import { JobRecoveryScreen } from "@audio-video/ui/screens";
import type { MediaTaskScreenProps } from "@audio-video/ui/screens";
import { OidcLoginError, beginLogin, browserDeps, completeLogin, isCallback, isOidcSessionExpired, readOidcConfig, type OidcSession } from "./oidc-login";

const origin = window.location.origin;
const byId = <T extends HTMLElement>(id: string): T => {
  const node = document.getElementById(id);
  if (!node) throw new Error(`Missing page element: ${id}`);
  return node as T;
};
const oidcButton = byId<HTMLButtonElement>("oidc-login");
const oidcHelp = byId<HTMLParagraphElement>("oidc-help");
const jobInput = byId<HTMLInputElement>("job-id");
const disconnectButton = byId<HTMLButtonElement>("disconnect");
const showButton = byId<HTMLButtonElement>("show-job");
const status = byId<HTMLParagraphElement>("connection-status");
const root: Root = createRoot(byId<HTMLDivElement>("screen"));
const flow: Omit<MediaTaskScreenProps, "children"> = {
  data: { currentProjection: { title: "Job recovery", description: "Owner scoped canonical job status observation.", steps: [{ id: "job-recovery", title: "Read job", description: "Refresh the canonical status for this job identity.", state: "current" }], currentStepId: "job-recovery" } },
  actionPort: { invoke: async () => ({ status: "unavailable", reason: "This page exposes no job mutation action." }) },
  context: { locale: "en" },
};
let oidcSession: OidcSession | null = null;
let sessionExpiryTimer: number | null = null;
let sessionGeneration = 0;
let contextRead: AbortController | null = null;
let client: MediaCanonicalClient | null = null;
let connectedTenant: string | null = null;
let renderedJobId: string | null = null;
const render = (): void => {
  if (!client || !renderedJobId) { root.render(null); return; }
  root.render(<JobRecoveryScreen {...flow} job={{ jobId: renderedJobId }} canonicalJobReadClient={client} />);
};
const watchToggle = byId<HTMLButtonElement>("watch-toggle");
const watchStatus = byId<HTMLParagraphElement>("watch-status");
const watchDetail = byId<HTMLElement>("watch-detail");
const observations = byId<HTMLOListElement>("observations");
const WATCH_INTERVAL_MS = 1000;
const WATCH_READ_TIMEOUT_MS = 5000;
let watchTimer: number | null = null;
let watchAbort: AbortController | null = null;
let lastObserved: string | null = null;
let lastStatus: CanonicalProcessingJob | null = null;
let hostDown = false;
const setWatchStatus = (state: string, text: string): void => { watchStatus.dataset.state = state; watchStatus.textContent = text; };
const addObservation = (text: string): void => {
  const item = document.createElement("li");
  item.textContent = text;
  observations.append(item);
};
const showDetail = (job: { status: string; version: number; failureCode: string | null; providerId: string | null; result: Readonly<Record<string, unknown>> }): void => {
  const rows: [string, string][] = [["Status", `${job.status} (version ${job.version})`]];
  if (job.providerId) rows.push(["Provider", job.providerId]);
  if (job.failureCode) rows.push(["Failure code", job.failureCode]);
  for (const key of ["providerOutcome", "reconciliation", "outputSha256", "outputContentType"]) {
    const value = job.result[key];
    if (typeof value === "string" && value.length <= 200) rows.push([key, value]);
  }
  watchDetail.replaceChildren(...rows.flatMap(([term, value]) => {
    const dt = document.createElement("dt"); dt.textContent = term;
    const dd = document.createElement("dd"); dd.textContent = value;
    return [dt, dd];
  }));
  watchDetail.hidden = false;
};
const stopWatching = (): void => {
  if (watchTimer !== null) window.clearTimeout(watchTimer);
  watchTimer = null;
  watchAbort?.abort();
  watchAbort = null;
  watchToggle.textContent = "Start watching";
  setWatchStatus("idle", "Not watching.");
};
const MAX_TIMEOUT_MS = 2_147_483_647;
const clearSession = (message: string): void => {
  sessionGeneration += 1;
  if (sessionExpiryTimer !== null) window.clearTimeout(sessionExpiryTimer);
  sessionExpiryTimer = null;
  contextRead?.abort();
  contextRead = null;
  stopWatching();
  oidcSession = null;
  client = null;
  connectedTenant = null;
  renderedJobId = null;
  jobInput.value = "";
  watchToggle.disabled = true;
  watchDetail.replaceChildren();
  watchDetail.hidden = true;
  observations.replaceChildren();
  lastObserved = null;
  lastStatus = null;
  hostDown = false;
  oidcButton.disabled = false;
  disconnectButton.disabled = true;
  showButton.disabled = true;
  status.textContent = message;
  render();
};
const accessTokenFor = (session: OidcSession, generation: number): string => {
  if (sessionGeneration !== generation || oidcSession !== session) {
    throw new Error("The signed-in identity is no longer active.");
  }
  if (isOidcSessionExpired(session)) {
    clearSession("Signed-in access token expired. Sign in again.");
    throw new Error("The signed-in access token expired.");
  }
  return session.accessToken;
};
const scheduleSessionExpiry = (session: OidcSession, generation: number): void => {
  if (sessionExpiryTimer !== null) window.clearTimeout(sessionExpiryTimer);
  sessionExpiryTimer = window.setTimeout(() => {
    sessionExpiryTimer = null;
    if (sessionGeneration !== generation || oidcSession !== session) return;
    if (isOidcSessionExpired(session)) clearSession("Signed-in access token expired. Sign in again.");
    else scheduleSessionExpiry(session, generation);
  }, Math.min(Math.max(0, session.expiresAtMs - Date.now()), MAX_TIMEOUT_MS));
};
const connectWithSession = async (nextSession: OidcSession): Promise<void> => {
  clearSession("Validating signed-in DEV_ONLY identity…");
  const generation = sessionGeneration;
  if (!nextSession.accessToken || isOidcSessionExpired(nextSession)) {
    clearSession("The sign-in expired before the host could be connected. Sign in again.");
    return;
  }
  oidcSession = nextSession;
  scheduleSessionExpiry(nextSession, generation);
  oidcButton.disabled = true;
  disconnectButton.disabled = false;
  status.textContent = "Validating signed-in DEV_ONLY identity…";
  const controller = new AbortController();
  contextRead = controller;
  try {
    const accessToken = accessTokenFor(nextSession, generation);
    const response = await fetch(`${origin}/dev/v1/context`, {
      headers: { Authorization: `Bearer ${accessToken}` }, credentials: "omit", redirect: "error", cache: "no-store",
      signal: controller.signal,
    });
    if (!response.ok) throw new Error(response.status === 401 || response.status === 403
      ? "DEV_ONLY identity was denied." : `Host context failed (${response.status}).`);
    const value: unknown = await response.json();
    if (!value || typeof value !== "object" || (value as { scope?: unknown }).scope !== "DEV_ONLY"
      || typeof (value as { tenantId?: unknown }).tenantId !== "string"
      || !(value as { tenantId: string }).tenantId.trim()
      || typeof (value as { principalId?: unknown }).principalId !== "string"
      || !(value as { principalId: string }).principalId.trim()) {
      throw new TypeError("Host returned an invalid DEV_ONLY context.");
    }
    if (controller.signal.aborted || generation !== sessionGeneration) return;
    accessTokenFor(nextSession, generation);
    const tenantId = (value as { tenantId: string }).tenantId;
    const principalId = (value as { principalId: string }).principalId;
    connectedTenant = tenantId;
    client = new MediaCanonicalClient({ baseUrl: origin, tenantId,
      getAccessToken: () => accessTokenFor(nextSession, generation),
      defaultHeaders: { "X-Principal-Id": principalId } });
    status.textContent = `Connected to local DEV_ONLY host as ${principalId}. Canonical job reads remain subject to host authorization.`;
    showButton.disabled = jobInput.value.trim().length === 0;
    render();
  } catch (error) {
    if (controller.signal.aborted || generation !== sessionGeneration) return;
    clearSession(error instanceof Error ? error.message : "Unable to connect.");
  } finally {
    if (contextRead === controller) contextRead = null;
  }
};
const exactSnapshot = (value: unknown): string => JSON.stringify(value, (_key, child: unknown) =>
  child !== null && typeof child === "object" && !Array.isArray(child)
    ? Object.fromEntries(Object.entries(child).sort(([left], [right]) => left < right ? -1 : left === right ? 0 : 1))
    : child);
const isFinal = (status: CanonicalProcessingJob["status"]): boolean =>
  status === "COMPLETED" || status === "FAILED" || status === "CANCELLED";
const continuesJob = (job: CanonicalProcessingJob, prior: CanonicalProcessingJob): boolean =>
  job.jobId === prior.jobId && job.requestId === prior.requestId && job.requestFingerprint === prior.requestFingerprint
  && job.tenantId === prior.tenantId && job.principalId === prior.principalId
  && job.artifactId === prior.artifactId && job.expectedArtifactVersion === prior.expectedArtifactVersion
  && job.jobType === prior.jobType && job.createdAt === prior.createdAt && job.version >= prior.version
  && (!isFinal(prior.status) || job.status === prior.status)
  && (job.version > prior.version || exactSnapshot(job) === exactSnapshot(prior));
const stopWithUnknown = (state: "unknown" | "denied", message: string): void => {
  stopWatching();
  watchDetail.replaceChildren();
  watchDetail.hidden = true;
  setWatchStatus(state, message);
};
const pollOnce = async (): Promise<void> => {
  const current = client;
  const jobId = renderedJobId;
  if (!current || !jobId) { stopWatching(); return; }
  const controller = new AbortController();
  watchAbort = controller;
  try {
    const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(WATCH_READ_TIMEOUT_MS)]);
    const job = await current.getJob(jobId, signal);
    if (controller.signal.aborted) return;
    if (lastStatus && !continuesJob(job, lastStatus)) {
      stopWithUnknown("unknown", "Canonical job readback changed identity or returned inconsistent progress. Watching stopped.");
      return;
    }
    const key = `${job.status}@${job.version}`;
    if (hostDown) { addObservation("Local host reachable again."); hostDown = false; }
    if (key !== lastObserved) {
      lastObserved = key;
      lastStatus = job;
      addObservation(`${job.status} (version ${job.version})${job.failureCode ? ` ${job.failureCode}` : ""}`);
    }
    showDetail(job);
    if (job.status === "OUTCOME_UNKNOWN") {
      stopWatching();
      setWatchStatus("unknown", `OUTCOME_UNKNOWN (version ${job.version}). Start watching again to read the same job.`);
      return;
    }
    const terminal = isFinal(job.status);
    setWatchStatus(terminal ? "final" : "live", terminal
      ? `Final state observed: ${job.status} (version ${job.version}).`
      : `Job is ${job.status} (version ${job.version}).`);
    if (terminal) { watchTimer = null; watchAbort = null; watchToggle.textContent = "Start watching"; return; }
  } catch (error) {
    if (controller.signal.aborted) return;
    const statusCode = error && typeof error === "object" && "statusCode" in error ? (error as { statusCode?: unknown }).statusCode : undefined;
    if (statusCode === 401 || statusCode === 403) {
      stopWithUnknown("denied", "Job read was denied. Watching stopped.");
      return;
    }
    if (statusCode === 404) {
      stopWithUnknown("unknown", "Canonical job status is unknown. Watching stopped.");
      return;
    }
    if (!hostDown) { hostDown = true; addObservation("Local host unreachable or restarting."); }
    setWatchStatus("host-unavailable", `Local host is unavailable. Last observed state: ${lastStatus ? `${lastStatus.status} (version ${lastStatus.version})` : "none"}. Still watching.`);
  }
  if (watchAbort === controller) watchTimer = window.setTimeout(() => { void pollOnce(); }, WATCH_INTERVAL_MS);
};
const oidcConfig = (() => {
  try { return readOidcConfig(import.meta.env, window.location); }
  catch (error) {
    status.textContent = error instanceof OidcLoginError ? error.message : "OIDC sign-in is not configured safely.";
    return null;
  }
})();
if (oidcConfig) {
  oidcButton.hidden = false;
  oidcHelp.hidden = false;
  oidcButton.addEventListener("click", async () => {
    oidcButton.disabled = true;
    status.textContent = "Redirecting to the identity provider…";
    try { window.location.assign(await beginLogin(oidcConfig, browserDeps())); }
    catch (error) {
      oidcButton.disabled = false;
      status.textContent = error instanceof OidcLoginError ? error.message : "Unable to start OIDC sign-in.";
    }
  });
  if (isCallback(window.location.search)) {
    const search = window.location.search;
    window.history.replaceState(null, "", window.location.pathname);
    completeLogin(oidcConfig, search, browserDeps())
      .then(connectWithSession)
      .catch((error) => {
        status.textContent = error instanceof OidcLoginError ? error.message : "OIDC sign-in could not be completed.";
        oidcButton.disabled = false;
      });
  }
} else {
  if (isCallback(window.location.search)) window.history.replaceState(null, "", window.location.pathname);
  if (status.textContent === "Not connected.") status.textContent = "OIDC sign-in is not configured for this page.";
}
watchToggle.addEventListener("click", () => {
  if (watchTimer !== null || watchAbort) { stopWatching(); return; }
  if (!client || !renderedJobId) return;
  watchToggle.textContent = "Stop watching";
  setWatchStatus("live", "Reading job state…");
  void pollOnce();
});
disconnectButton.addEventListener("click", () => {
  clearSession("Disconnected. In-memory identity cleared.");
});
jobInput.addEventListener("input", () => { showButton.disabled = !client || !jobInput.value.trim(); });
byId<HTMLFormElement>("job-form").addEventListener("submit", (event) => {
  event.preventDefault();
  if (!client) return;
  const jobId = jobInput.value.trim();
  if (!/^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u.test(jobId)) { status.textContent = "Enter a valid job ID."; return; }
  renderedJobId = jobId;
  stopWatching(); observations.replaceChildren(); watchDetail.replaceChildren(); watchDetail.hidden = true; lastObserved = null; lastStatus = null; hostDown = false;
  watchToggle.disabled = false;
  render();
});
window.addEventListener("beforeunload", () => {
  if (sessionExpiryTimer !== null) window.clearTimeout(sessionExpiryTimer);
  sessionExpiryTimer = null;
  contextRead?.abort();
  contextRead = null;
  sessionGeneration += 1;
  oidcSession = null;
  client = null;
  connectedTenant = null;
  stopWatching();
});
