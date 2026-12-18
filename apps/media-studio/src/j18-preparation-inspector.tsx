import React from "react";
import { MediaClientError } from "@audio-video/client/http-core";
import type { MediaCanonicalClient } from "@audio-video/client/canonical-operations";
import type { PreparedJ18FinalRenderJob } from "@audio-video/client/recorder-orchestrator";
import type { DevProject, DevProjectRevision } from "@audio-video/client/dev-project-timeline";

const J18_PURPOSE_REF = "studio:j18:read-only-preparation:v1";
const J18_PREPARATION_LIMITS = Object.freeze({
  maximumInputBytes: 268_435_456,
  maximumOutputBytes: 1_073_741_824,
});

type PreparationClient = Pick<MediaCanonicalClient, "prepareJ18FinalRenderJob">;
type PreparationBinding = {
  readonly client: PreparationClient;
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
};

type PreparationState =
  | { readonly kind: "idle" }
  | { readonly kind: "loading"; readonly binding: PreparationBinding }
  | { readonly kind: "ready"; readonly binding: PreparationBinding; readonly value: PreparedJ18FinalRenderJob }
  | { readonly kind: "denied"; readonly binding: PreparationBinding; readonly statusCode: number; readonly code: string }
  | { readonly kind: "unavailable"; readonly binding: PreparationBinding; readonly statusCode?: number; readonly code?: string };
type PreparationFailure =
  | { readonly kind: "denied"; readonly statusCode: number; readonly code: string }
  | { readonly kind: "unavailable"; readonly statusCode?: number; readonly code?: string };

export interface J18PreparationInspectorProps {
  readonly client: PreparationClient;
  readonly accessToken: string | null;
  readonly getAccessToken?: () => string | null | Promise<string | null>;
  readonly tenantId: string | null;
  readonly principalId: string | null;
  readonly project: DevProject;
  readonly revision: DevProjectRevision;
}

function sameBinding(left: PreparationBinding, right: PreparationBinding): boolean {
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

/** Stable, bounded request identity for one exact project revision. */
function requestIdFor(tenantId: string, principalId: string, projectId: string, revisionId: string, generated: boolean): string {
  const input = `${tenantId}\u0000${principalId}\u0000${projectId}\u0000${revisionId}\u0000${generated ? "generated" : "original"}`;
  let first = 0x811c9dc5;
  let second = 0x9e3779b9;
  for (let index = 0; index < input.length; index += 1) {
    const code = input.charCodeAt(index);
    first = Math.imul(first ^ code, 0x01000193);
    second = Math.imul(second ^ (code + index), 0x85ebca6b);
  }
  const digest = `${(first >>> 0).toString(16).padStart(8, "0")}${(second >>> 0).toString(16).padStart(8, "0")}`;
  return `studio-j18-preparation:${digest}`;
}

function bindingFor(props: J18PreparationInspectorProps): PreparationBinding {
  return {
    client: props.client,
    accessToken: props.accessToken,
    getAccessToken: props.getAccessToken,
    tenantId: props.tenantId,
    principalId: props.principalId,
    projectId: props.project.projectId,
    projectTenantId: props.project.tenantId,
    workspaceId: props.project.workspaceId,
    ownerPrincipalId: props.project.ownerPrincipalId,
    headRevisionId: props.project.headRevisionId,
    revisionId: props.revision.revisionId,
  };
}

function safeFailure(error: unknown): PreparationFailure {
  if (error instanceof MediaClientError) {
    const statusCode = error.statusCode;
    const code = error.detail.code;
    if (statusCode === 401 || statusCode === 403) {
      return { kind: "denied", statusCode, code };
    }
    return { kind: "unavailable", ...(statusCode === undefined ? {} : { statusCode }), code };
  }
  return { kind: "unavailable" };
}

function isAbortError(error: unknown): boolean {
  return error instanceof DOMException && error.name === "AbortError";
}

function currentStateFor(state: PreparationState, binding: PreparationBinding): PreparationState {
  return state.kind !== "idle" && sameBinding(state.binding, binding) ? state : { kind: "idle" };
}

/** Read-only view of the existing J18 exact-revision preparation query. */
export function J18PreparationInspector(props: J18PreparationInspectorProps): React.ReactElement {
  const binding = bindingFor(props);
  const currentBinding = React.useRef(binding);
  currentBinding.current = binding;
  const [state, setState] = React.useState<PreparationState>({ kind: "idle" });
  const [generatedCreative, setGeneratedCreative] = React.useState(false);
  const activeRequest = React.useRef<AbortController | null>(null);
  const requestEpoch = React.useRef(0);
  const visibleState = currentStateFor(state, binding);
  const exactCurrentRevision = props.project.headRevisionId === props.revision.revisionId
    && props.project.projectId === props.revision.projectId
    && props.project.tenantId === props.revision.tenantId;
  const accessTokenSourceAvailable = (props.accessToken !== null && props.accessToken.trim().length > 0)
    || props.getAccessToken !== undefined;
  const verifiedCallerAvailable = props.tenantId !== null && props.principalId !== null && accessTokenSourceAvailable
    && props.tenantId === props.project.tenantId;

  React.useEffect(() => {
    requestEpoch.current += 1;
    activeRequest.current?.abort();
    activeRequest.current = null;
    setState({ kind: "idle" });
    setGeneratedCreative(false);
    return () => {
      requestEpoch.current += 1;
      activeRequest.current?.abort();
      activeRequest.current = null;
    };
  }, [props.client, props.accessToken, props.getAccessToken, props.tenantId, props.principalId,
    props.project.projectId, props.project.tenantId, props.project.workspaceId, props.project.ownerPrincipalId,
    props.project.headRevisionId, props.revision.projectId, props.revision.tenantId, props.revision.revisionId]);

  const inspect = async (): Promise<void> => {
    const tenantId = props.tenantId;
    const principalId = props.principalId;
    if (!exactCurrentRevision || tenantId === null || principalId === null || !verifiedCallerAvailable) return;
    activeRequest.current?.abort();
    const controller = new AbortController();
    activeRequest.current = controller;
    const epoch = ++requestEpoch.current;
    const requestedBinding = binding;
    const requestId = requestIdFor(tenantId, principalId, props.project.projectId, props.revision.revisionId, generatedCreative);
    const isCurrent = (): boolean => requestEpoch.current === epoch
      && !controller.signal.aborted
      && sameBinding(currentBinding.current, requestedBinding);
    setState({ kind: "loading", binding: requestedBinding });
    try {
      const value = await props.client.prepareJ18FinalRenderJob(
        props.project.projectId,
        props.revision.revisionId,
        requestId,
        J18_PURPOSE_REF,
        controller.signal,
        { ...J18_PREPARATION_LIMITS, ...(generatedCreative ? { creativeProfile: "generated" as const } : {}) },
      );
      if (!isCurrent()) return;
      if (value.projectRevisionRef.projectId !== requestedBinding.projectId
        || value.projectRevisionRef.revisionId !== requestedBinding.revisionId
        || value.projectRevisionRef.tenantId !== requestedBinding.tenantId
        || value.requestId !== requestId
        || value.purposeRef !== J18_PURPOSE_REF
        || value.authenticatedContext.tenantId !== requestedBinding.tenantId
        || value.authenticatedContext.principalId !== requestedBinding.principalId) {
        setState({ kind: "unavailable", binding: requestedBinding, code: "PREPARATION_SCOPE_MISMATCH" });
        return;
      }
      setState({ kind: "ready", binding: requestedBinding, value });
    } catch (error) {
      if (!isCurrent() || isAbortError(error)) return;
      setState({ ...safeFailure(error), binding: requestedBinding });
    } finally {
      if (activeRequest.current === controller) activeRequest.current = null;
    }
  };

  return <section aria-label="J18 render preparation inspection">
    <h3>J18 preparation inspection</h3>
    <p>Read-only check for the exact selected revision. This does not submit a render.</p>
    <p><strong>DEV_ONLY · NOT_ADMITTED</strong></p>
    <p>Selected revision: <code>{props.revision.revisionId}</code></p>
    <label>Creative source profile
      <select value={generatedCreative ? "generated" : "original"} disabled={visibleState.kind === "loading"}
        onChange={event => { setGeneratedCreative(event.target.value === "generated"); setState({ kind: "idle" }); }}>
        <option value="original">Original J18 profile</option>
        <option value="generated">DEV machine-authored creative pack</option>
      </select>
    </label>
    {generatedCreative && <p>Machine-authored artwork does not satisfy the PXD-299 owner overlay.</p>}
    {!exactCurrentRevision && <p role="status" aria-live="polite"><strong>DEV_ONLY · NOT_ADMITTED</strong> Preparation is unavailable because the selected revision is not the current project head.</p>}
    {!verifiedCallerAvailable && <p role="status" aria-live="polite"><strong>DEV_ONLY · NOT_ADMITTED</strong> Preparation is unavailable until the authenticated caller and access-token provider are configured for the project tenant.</p>}
    <button type="button" onClick={() => void inspect()} disabled={!exactCurrentRevision || !verifiedCallerAvailable || visibleState.kind === "loading"}
      aria-busy={visibleState.kind === "loading"}>
      {visibleState.kind === "loading" ? "Checking exact revision…" : "Inspect exact revision preparation"}
    </button>
    {visibleState.kind === "loading" && <p role="status" aria-live="polite"><strong>DEV_ONLY · NOT_ADMITTED</strong> Checking the exact revision.</p>}
    {visibleState.kind === "ready" && <div role="status" aria-live="polite">
      <p><strong>DEV_ONLY · NOT_ADMITTED</strong> Read-only preparation returned for exact revision <code>{visibleState.value.projectRevisionRef.revisionId}</code>.</p>
      <dl>
        <dt>Plan</dt><dd>{visibleState.value.resolvedPlan.planId}</dd>
        <dt>Source count</dt><dd>{visibleState.value.summary.sourceCount}</dd>
        <dt>Duration frames</dt><dd>{visibleState.value.summary.durationFrames}</dd>
        <dt>Immutable input fingerprint</dt><dd><code>{visibleState.value.immutableInputFingerprint}</code></dd>
      </dl>
    </div>}
    {visibleState.kind === "denied" && <p role="status" aria-live="polite"><strong>DEV_ONLY · NOT_ADMITTED</strong> The Media host denied this preparation request (HTTP {visibleState.statusCode}, {visibleState.code}).</p>}
    {visibleState.kind === "unavailable" && <p role="status" aria-live="polite">
      <strong>DEV_ONLY · NOT_ADMITTED</strong> Preparation is unavailable or could not be confirmed
      {(visibleState.statusCode !== undefined || visibleState.code !== undefined)
        && ` (${[visibleState.statusCode === undefined ? undefined : `HTTP ${visibleState.statusCode}`, visibleState.code].filter(Boolean).join(", ")})`}.
    </p>}
  </section>;
}
