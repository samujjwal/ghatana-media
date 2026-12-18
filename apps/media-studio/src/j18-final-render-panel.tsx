import React from "react";
import type { MediaCanonicalClient, CanonicalFinalRenderJobReadback } from "@audio-video/client/canonical-operations";
import { readFinalRenderJobOutcome, type FinalRenderJobAdmissionReceipt, type PreparedJ18FinalRenderJob } from "@audio-video/client/recorder-orchestrator";
import type { DevProject, DevProjectRevision } from "@audio-video/client/dev-project-timeline";
import { DevReviewSection, DevVerifiedContent, type DevArtifactContentReader, type DevReviewPort } from "@audio-video/ui/screens";
import { J22DeliveryReadback, type DeliveryRead } from "./j22-delivery-readback";
import { J18PublishedExport, type StudioExportClient } from "./j18-published-export";

const PURPOSE = "studio:j18:final-render:v1";
const DIGEST = /^sha256:[a-f0-9]{64}$/u;
const ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
type RenderClient = Pick<MediaCanonicalClient, "prepareJ18FinalRenderJob" | "submitPreparedFinalRenderJob" | "getFinalRenderJobReadback">;

export interface J18FinalRenderPanelProps {
  readonly client: RenderClient;
  readonly accessToken: string | null;
  readonly getAccessToken?: () => string | null | Promise<string | null>;
  readonly tenantId: string | null;
  readonly principalId: string | null;
  readonly project: DevProject;
  readonly revision: DevProjectRevision;
  /** Open the existing caller-scoped job status workspace for an acknowledged job. */
  readonly onInspectJob?: (jobId: string) => void;
  readonly deliveryRead?: DeliveryRead;
  /** Existing DEV_ONLY review authority for the authenticated Studio caller. */
  readonly reviewPort?: DevReviewPort;
  readonly exportClient?: StudioExportClient;
  /** Caller-scoped content reads for inspecting the published master and caption sidecar. */
  readonly contentReader?: DevArtifactContentReader;
}

const newReviewRequestId = (): string => `studio-review:${crypto.randomUUID()}`;

type Binding = ReturnType<typeof bindingFor>;
function bindingFor(p: J18FinalRenderPanelProps) {
  return { client: p.client, reviewPort: p.reviewPort, exportClient: p.exportClient, token: p.accessToken, tokenProvider: p.getAccessToken, tenant: p.tenantId,
    principal: p.principalId, projectTenant: p.project.tenantId, project: p.project.projectId,
    workspace: p.project.workspaceId, owner: p.project.ownerPrincipalId, head: p.project.headRevisionId,
    revisionTenant: p.revision.tenantId, revisionProject: p.revision.projectId, revision: p.revision.revisionId };
}
function same(a: Binding, b: Binding): boolean {
  return (Object.keys(a) as (keyof Binding)[]).every(key => a[key] === b[key]);
}
function storageKey(b: Binding): string {
  return `media-studio:j18-render:v1:${JSON.stringify([b.tenant, b.principal, b.workspace, b.project, b.revision])}`;
}

// A marker suppresses repeat dispatch after navigation or a lost response. It
// carries no credential or authority; every readback still goes to Media.
type Marker = { readonly requestId: string; readonly admission?: FinalRenderJobAdmissionReceipt };
function readMarker(key: string): Marker | null {
  const raw = sessionStorage.getItem(key);
  if (!raw) return null;
  const value: unknown = JSON.parse(raw);
  if (!value || typeof value !== "object") throw new Error("Render marker unavailable");
  const marker = value as Marker;
  if (typeof marker.requestId !== "string" || !ID.test(marker.requestId)) throw new Error("Invalid render marker");
  if (marker.admission && (marker.admission.outcome !== "REQUEST_ACKNOWLEDGED"
    || marker.admission.requestId !== marker.requestId || !ID.test(marker.admission.logicalJobId)
    || !DIGEST.test(marker.admission.requestFingerprint) || !DIGEST.test(marker.admission.sourceSnapshotDigest)
    || typeof marker.admission.renderProfileRef !== "string" || typeof marker.admission.renderProfileVersionRef !== "string")) {
    throw new Error("Invalid render admission marker");
  }
  return marker;
}
function saveMarker(key: string, marker: Marker): void { sessionStorage.setItem(key, JSON.stringify(marker)); }

type State = { readonly kind: "idle" | "preparing" | "submitting" | "rejected" | "unavailable" }
  | { readonly kind: "ready"; readonly preparation: PreparedJ18FinalRenderJob; readonly confirmed: boolean }
  | { readonly kind: "unknown"; readonly requestId: string }
  | { readonly kind: "ack"; readonly admission: FinalRenderJobAdmissionReceipt; readonly readback?: CanonicalFinalRenderJobReadback; readonly reading?: boolean; readonly readFailed?: boolean };

/** Explicit render effects are separate from the read-only preparation inspector. */
export function J18FinalRenderPanel(props: J18FinalRenderPanelProps): React.ReactElement {
  const binding = bindingFor(props);
  // Verified bytes must be discarded when the caller's content authority changes.
  const contentSession = React.useMemo(() => crypto.randomUUID(),
    [props.contentReader, props.accessToken, props.getAccessToken, props.tenantId, props.principalId]);
  const current = React.useRef(binding);
  current.current = binding;
  const epoch = React.useRef(0);
  const active = React.useRef<AbortController | null>(null);
  const busy = React.useRef(false);
  const [entry, setEntry] = React.useState<{ binding: Binding; state: State } | null>(null);
  const [generatedCreative, setGeneratedCreative] = React.useState(false);
  const valid = props.tenantId !== null && props.principalId !== null
    && (Boolean(props.accessToken?.trim()) || props.getAccessToken !== undefined)
    && props.project.tenantId === props.tenantId && props.revision.tenantId === props.tenantId
    && props.project.projectId === props.revision.projectId && props.project.headRevisionId === props.revision.revisionId;
  let state: State = entry && same(entry.binding, binding) ? entry.state : { kind: "idle" };
  if (valid && state.kind === "idle") {
    try {
      const marker = readMarker(storageKey(binding));
      if (marker) state = marker.admission ? { kind: "ack", admission: marker.admission } : { kind: "unknown", requestId: marker.requestId };
    } catch { state = { kind: "unavailable" }; }
  }
  React.useEffect(() => {
    epoch.current += 1;
    active.current?.abort(); active.current = null; busy.current = false;
    setEntry(null);
    // A creative profile choice belongs to the caller and exact revision that selected it.
    setGeneratedCreative(false);
    return () => { epoch.current += 1; active.current?.abort(); active.current = null; busy.current = false; };
  }, [props.client, props.reviewPort, props.exportClient, props.accessToken, props.getAccessToken, props.tenantId, props.principalId,
    props.project.tenantId, props.project.projectId, props.project.workspaceId, props.project.ownerPrincipalId,
    props.project.headRevisionId, props.revision.tenantId, props.revision.projectId, props.revision.revisionId]);

  const begin = () => {
    if (busy.current) return null;
    busy.current = true;
    const controller = new AbortController(); active.current = controller;
    const generation = ++epoch.current;
    return { signal: controller.signal, isCurrent: () => !controller.signal.aborted && epoch.current === generation && same(current.current, binding),
      finish: () => { if (active.current === controller) { active.current = null; busy.current = false; } } };
  };
  const update = (next: State) => setEntry({ binding, state: next });
  const prepare = async () => {
    if (!valid || state.kind !== "idle") return;
    const task = begin(); if (!task) return;
    update({ kind: "preparing" });
    try {
      const requestId = `studio-j18-render:${crypto.randomUUID()}`;
      const value = await props.client.prepareJ18FinalRenderJob(binding.project, binding.revision, requestId, PURPOSE, task.signal,
        { maximumInputBytes: 268_435_456, maximumOutputBytes: 1_073_741_824,
          ...(generatedCreative ? { creativeProfile: "generated" as const } : {}) });
      if (!task.isCurrent()) return;
      if (value.requestId !== requestId || value.purposeRef !== PURPOSE || !DIGEST.test(value.effectDigest)
        || value.projectRevisionRef.tenantId !== binding.tenant || value.projectRevisionRef.projectId !== binding.project
        || value.projectRevisionRef.revisionId !== binding.revision || value.authenticatedContext.tenantId !== binding.tenant
        || value.authenticatedContext.principalId !== binding.principal) throw new Error("Preparation scope mismatch");
      update({ kind: "ready", preparation: value, confirmed: false });
    } catch { if (task.isCurrent()) update({ kind: "unavailable" }); }
    finally { task.finish(); }
  };
  const submit = async () => {
    if (!valid || state.kind !== "ready" || !state.confirmed) return;
    const task = begin(); if (!task) return;
    const preparation = state.preparation;
    const key = storageKey(binding);
    try {
      // Persist before dispatch. An abort or lost response cannot authorize another submit.
      const existing = readMarker(key);
      if (existing) {
        update(existing.admission ? { kind: "ack", admission: existing.admission } : { kind: "unknown", requestId: existing.requestId });
        task.finish(); return;
      }
      saveMarker(key, { requestId: preparation.requestId });
    } catch { update({ kind: "unavailable" }); task.finish(); return; }
    update({ kind: "submitting" });
    try {
      const result = await props.client.submitPreparedFinalRenderJob(preparation,
        { confirmed: true, effectDigest: preparation.effectDigest }, task.signal);
      if (!task.isCurrent()) return;
      if (result.requestId !== preparation.requestId) throw new Error("Submission scope mismatch");
      if (result.outcome === "NOT_ADMITTED") {
        sessionStorage.removeItem(key); update({ kind: "rejected" });
      } else if (result.outcome === "REQUEST_ACKNOWLEDGED") {
        const admission = { ...result, durableAdmissionReceipt: null };
        saveMarker(key, { requestId: result.requestId, admission });
        update({ kind: "ack", admission });
      } else update({ kind: "unknown", requestId: result.requestId });
    } catch { if (task.isCurrent()) update({ kind: "unknown", requestId: preparation.requestId }); }
    finally { task.finish(); }
  };
  const readback = async () => {
    if (!valid || state.kind !== "ack") return;
    const task = begin(); if (!task) return;
    const admission = state.admission;
    update({ ...state, reading: true, readFailed: false });
    try {
      const observed = await readFinalRenderJobOutcome(admission, props.client, task.signal);
      if (!task.isCurrent()) return;
      const result = observed.outcome === "OBSERVED" ? observed.j18MultitrackRenderResult : undefined;
      if (observed.outcome === "OBSERVED" && observed.readObservation.effectFinality === "PUBLISHED"
        && (!result || result.projectRevisionRef.tenantId !== binding.tenant || result.projectRevisionRef.projectId !== binding.project
          || result.projectRevisionRef.revisionId !== binding.revision
          || result.artifactVersionRef.tenantId !== binding.tenant || !ID.test(result.artifactVersionRef.artifactId)
          || !ID.test(result.artifactVersionRef.versionId) || /^(?:sha256:)?[a-f0-9]{64}$/u.test(result.artifactVersionRef.versionId))) {
        throw new Error("Published result scope mismatch");
      }
      update({ kind: "ack", admission, readback: observed });
    } catch { if (task.isCurrent()) update({ kind: "ack", admission, readFailed: true }); }
    finally { task.finish(); }
  };

  return <section className="media-studio-project-tool" aria-label="J18 final render submission">
    <h3>J18 final render</h3>
    <p>DEV_ONLY · Prepare and explicitly confirm the exact render effect for this revision.</p>
    {!valid && <p role="status">A current project revision and authenticated caller are required.</p>}
    {valid && state.kind === "idle" && <>
      <label>Creative source profile
        <select value={generatedCreative ? "generated" : "original"}
          onChange={event => setGeneratedCreative(event.target.value === "generated")}>
          <option value="original">Original J18 profile</option>
          <option value="generated">DEV machine-authored creative pack</option>
        </select>
      </label>
      {generatedCreative && <p>Machine-authored artwork and stock narration do not satisfy the PXD-299 owner overlay.</p>}
      <button type="button" onClick={() => void prepare()}>Prepare final render</button>
    </>}
    {state.kind === "preparing" && <p role="status">Preparing final render…</p>}
    {state.kind === "ready" && <>
      <dl><dt>Revision</dt><dd>{state.preparation.projectRevisionRef.revisionId}</dd>
        <dt>Plan</dt><dd>{state.preparation.resolvedPlan.planId}</dd>
        <dt>Render profile</dt><dd>{state.preparation.profile.profileRef} / {state.preparation.profile.profileVersion}</dd>
        <dt>Purpose</dt><dd>{state.preparation.purposeRef}</dd>
        <dt>Sources</dt><dd>{state.preparation.summary.sourceCount}</dd>
        <dt>Duration frames</dt><dd>{state.preparation.summary.durationFrames}</dd>
        <dt>Source snapshot</dt><dd><code>{state.preparation.summary.sourceSnapshotDigest}</code></dd>
        <dt>Effect digest</dt><dd><code>{state.preparation.effectDigest}</code></dd></dl>
      <label><input type="checkbox" checked={state.confirmed} onChange={event => update({ ...state, confirmed: event.target.checked })} />
        Confirm the displayed effect digest</label>
      <button type="button" disabled={!state.confirmed} onClick={() => void submit()}>Submit confirmed render</button>
    </>}
    {state.kind === "submitting" && <p role="status">Submitting the confirmed render…</p>}
    {state.kind === "rejected" && <div><p role="status">Render was not admitted. Prepare again to review a new request.</p>
      <button type="button" onClick={() => update({ kind: "idle" })}>Prepare another request</button></div>}
    {state.kind === "unavailable" && <div><p role="status">Preparation or local request tracking is unavailable. No new render was submitted.</p>
      <button type="button" onClick={() => update({ kind: "idle" })}>Try preparation again</button></div>}
    {state.kind === "unknown" && <p role="status">Submission outcome unknown for <code>{state.requestId}</code>. Do not resubmit; reconcile this request with the Media host.</p>}
    {state.kind === "ack" && <div>
      <p role="status">Request acknowledged for job <code>{state.admission.logicalJobId}</code>. Acknowledgement does not establish publication.</p>
      {props.onInspectJob && ID.test(state.admission.logicalJobId) &&
        <button type="button" onClick={() => props.onInspectJob?.(state.admission.logicalJobId)}>
          Open job status
        </button>}
      <button type="button" disabled={state.reading} onClick={() => void readback()}>Read render outcome</button>
      {state.readFailed && <p role="status">Render outcome could not be confirmed. Read it again to observe the same job.</p>}
      {state.readback && <p role="status">{state.readback.outcome === "OBSERVED"
        ? state.readback.readObservation.effectFinality === "PUBLISHED" && state.readback.j18MultitrackRenderResult
          ? `Published: ${state.readback.j18MultitrackRenderResult.artifactVersionRef.artifactId} / ${state.readback.j18MultitrackRenderResult.artifactVersionRef.versionId}`
          : `Job ${state.readback.job.status}; effect ${state.readback.readObservation.effectFinality}.`
        : `Render observation: ${state.readback.outcome}. Publication is not confirmed.`}</p>}
      {props.deliveryRead && state.readback?.outcome === "OBSERVED"
        && state.readback.readObservation.effectFinality === "PUBLISHED" && state.readback.j18MultitrackRenderResult
        && <J22DeliveryReadback read={props.deliveryRead}
          artifactId={state.readback.j18MultitrackRenderResult.artifactVersionRef.artifactId}
          versionId={state.readback.j18MultitrackRenderResult.artifactVersionRef.versionId}
          digest={state.readback.j18MultitrackRenderResult.contentDigest} />}
      {valid && props.contentReader && state.readback?.outcome === "OBSERVED"
        && state.readback.readObservation.effectFinality === "PUBLISHED" && state.readback.j18MultitrackRenderResult && (() => {
          const result = state.readback.j18MultitrackRenderResult;
          const { artifactId, versionId } = result.artifactVersionRef;
          return <section aria-label="Published render content">
            <p>Preview reads and verifies the exact published master. Whole-file preview is limited to 8 MiB.</p>
            <DevVerifiedContent key={JSON.stringify([contentSession, artifactId, versionId, result.contentDigest])}
              reader={props.contentReader} kind="mp4" displayName="published master"
              artifact={{ artifactId, artifactVersionId: versionId, contentType: "video/mp4", sizeBytes: null, sha256: result.contentDigest }} />
            {result.companionArtifacts.map((companion) => {
              const ref = companion.artifactVersionRef;
              if (ref.tenantId !== binding.tenant) return null;
              return <DevVerifiedContent key={JSON.stringify([contentSession, ref.artifactId, ref.versionId, companion.contentDigest])}
                reader={props.contentReader} kind="vtt" displayName="published captions"
                artifact={{ artifactId: ref.artifactId, artifactVersionId: ref.versionId, contentType: "text/vtt", sizeBytes: null, sha256: companion.contentDigest }} />;
            })}
          </section>;
        })()}
      {valid && props.exportClient && state.readback?.outcome === "OBSERVED"
        && state.readback.readObservation.effectFinality === "PUBLISHED" && state.readback.j18MultitrackRenderResult && (() => {
          const { artifactVersionRef, contentDigest } = state.readback.j18MultitrackRenderResult;
          return <J18PublishedExport key={JSON.stringify([binding.tenant, binding.principal, binding.project, binding.revision,
            artifactVersionRef.artifactId, artifactVersionRef.versionId, contentDigest])}
            client={props.exportClient!} tenant={binding.tenant!} principal={binding.principal!} project={binding.project}
            revision={binding.revision} artifactId={artifactVersionRef.artifactId} versionId={artifactVersionRef.versionId} digest={contentDigest} />;
        })()}
      {valid && props.reviewPort?.principalId === binding.principal && state.readback?.outcome === "OBSERVED"
        && state.readback.readObservation.effectFinality === "PUBLISHED" && state.readback.j18MultitrackRenderResult && (() => {
          const { artifactId, versionId } = state.readback.j18MultitrackRenderResult.artifactVersionRef;
          const reference = `artifact_version:${artifactId}@${versionId}`;
          return <section aria-label="J18 published artifact review">
            <p>Review the exact published artifact version. DEV_ONLY decisions do not establish human approval or delivery.</p>
            <DevReviewSection key={reference} outputs={props.reviewPort!} locked={false} newRequestId={newReviewRequestId}
              projectId={binding.project} headKey={binding.revision} idPrefix="studio-j18-review" requiredSubjectReference={reference}
              subjectChoices={[{ id: "render", subject: { kind: "ARTIFACT_VERSION", artifactId, artifactVersionId: versionId },
                wantedReference: reference, label: <>Published artifact <code>{versionId}</code></> }]} />
          </section>;
        })()}
      {state.readback?.outcome === "OBSERVED" && state.readback.readObservation.effectFinality === "PUBLISHED"
        && state.readback.j18MultitrackRenderResult && (!props.reviewPort || props.reviewPort.principalId !== binding.principal)
        && <p role="status">Review is unavailable for this caller. Connect the current Studio review authority to open a case.</p>}
    </div>}
  </section>;
}
