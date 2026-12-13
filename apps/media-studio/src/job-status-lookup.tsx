import React from "react";
import type {
  CanonicalJobCancellationResponse,
  CanonicalProcessingJob,
  MediaCanonicalClient,
} from "@audio-video/client/canonical-operations";
import { JobRecoveryScreen } from "@audio-video/ui/screens";
import type { MediaActionPort, MediaContextPort, MediaDataPort } from "@audio-video/ui/ports";

const OPAQUE_JOB_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;
type JobActionClient = Pick<MediaCanonicalClient, "getJob" | "cancelJob">;
type CancellationAttempt = {
  readonly jobId: string;
  readonly requestId: string;
  readonly expectedJobVersion: number;
};
type CancellationState =
  | { readonly state: "idle" }
  | { readonly state: "preparing" }
  | { readonly state: "confirm"; readonly attempt: CancellationAttempt; readonly observedStatus: CanonicalProcessingJob["status"] }
  | { readonly state: "submitting"; readonly attempt: CancellationAttempt }
  | { readonly state: "requested"; readonly attempt: CancellationAttempt; readonly response: CanonicalJobCancellationResponse }
  | { readonly state: "already-terminal"; readonly status: CanonicalProcessingJob["status"] }
  | { readonly state: "unknown"; readonly attempt: CancellationAttempt }
  | { readonly state: "denied" }
  | { readonly state: "failed"; readonly message: string };

interface JobStatusLookupProps {
  readonly initialJobId?: string | null;
  readonly readClient: JobActionClient | null;
  readonly tenantId: string | null;
  readonly principalId: string | null;
  readonly data: MediaDataPort;
  readonly context: MediaContextPort;
  readonly actionPort: MediaActionPort;
}

/** Reads one exact job and exposes an explicit, idempotent cancellation request through the authenticated canonical client. */
export function JobStatusLookup({ initialJobId = null, readClient, tenantId, principalId, data, context, actionPort }: JobStatusLookupProps): React.ReactElement {
  const [jobIdDraft, setJobIdDraft] = React.useState("");
  const [selectedJobId, setSelectedJobId] = React.useState<string | null>(null);
  const [cancellation, setCancellation] = React.useState<CancellationState>({ state: "idle" });
  const cancellationAttempt = React.useRef<CancellationAttempt | null>(null);
  const operationEpoch = React.useRef(0);
  const currentCaller = React.useRef({ readClient, tenantId, principalId });
  currentCaller.current = { readClient, tenantId, principalId };
  const activeRequest = React.useRef<AbortController | null>(null);
  const lookupRegionRef = React.useRef<HTMLElement>(null);
  const validJobId = OPAQUE_JOB_ID.test(jobIdDraft);
  const isCurrentCaller = (client: JobActionClient, expectedTenant: string, expectedPrincipal: string): boolean =>
    currentCaller.current.readClient === client
    && currentCaller.current.tenantId?.trim() === expectedTenant.trim()
    && currentCaller.current.principalId?.trim() === expectedPrincipal.trim();

  React.useEffect(() => {
    operationEpoch.current += 1;
    activeRequest.current?.abort();
    activeRequest.current = null;
    cancellationAttempt.current = null;
    setJobIdDraft("");
    setSelectedJobId(null);
    setCancellation({ state: "idle" });
    return () => {
      operationEpoch.current += 1;
      activeRequest.current?.abort();
      activeRequest.current = null;
    };
  }, [readClient, tenantId, principalId]);

  React.useEffect(() => {
    operationEpoch.current += 1;
    activeRequest.current?.abort();
    activeRequest.current = null;
    cancellationAttempt.current = null;
    setCancellation({ state: "idle" });
    if (!initialJobId || !OPAQUE_JOB_ID.test(initialJobId)) {
      setJobIdDraft("");
      setSelectedJobId(null);
      return;
    }
    setJobIdDraft(initialJobId);
    setSelectedJobId(initialJobId);
  }, [initialJobId]);

  React.useEffect(() => {
    if (selectedJobId) lookupRegionRef.current?.focus();
  }, [selectedJobId]);

  const prepareCancellation = async (): Promise<void> => {
    const client = readClient;
    const jobId = selectedJobId;
    const expectedTenant = tenantId?.trim();
    const expectedPrincipal = principalId?.trim();
    if (!client || !jobId || !expectedTenant || !expectedPrincipal
      || cancellation.state === "preparing" || cancellation.state === "submitting") return;
    activeRequest.current?.abort();
    const controller = new AbortController();
    activeRequest.current = controller;
    const epoch = ++operationEpoch.current;
    setCancellation({ state: "preparing" });
    cancellationAttempt.current = null;
    try {
      const observed = await client.getJob(jobId, controller.signal);
      if (controller.signal.aborted || operationEpoch.current !== epoch
        || !isCurrentCaller(client, expectedTenant, expectedPrincipal)) return;
      if (observed.jobId !== jobId || observed.tenantId !== expectedTenant
        || observed.principalId !== expectedPrincipal || !Number.isSafeInteger(observed.version)
        || observed.version < 1) {
        setCancellation({ state: "failed", message: "The exact job owner readback did not match this signed-in context." });
        return;
      }
      if (["COMPLETED", "FAILED", "CANCELLED"].includes(observed.status)) {
        setCancellation({ state: "already-terminal", status: observed.status });
        return;
      }
      const attempt: CancellationAttempt = {
        jobId,
        requestId: `studio-cancel-${crypto.randomUUID()}`,
        expectedJobVersion: observed.version,
      };
      cancellationAttempt.current = attempt;
      setCancellation({ state: "confirm", attempt, observedStatus: observed.status });
    } catch (error) {
      if (controller.signal.aborted || operationEpoch.current !== epoch
        || !isCurrentCaller(client, expectedTenant, expectedPrincipal)) return;
      const statusCode = error && typeof error === "object" && "statusCode" in error
        ? (error as { readonly statusCode?: unknown }).statusCode : undefined;
      setCancellation(statusCode === 401 || statusCode === 403
        ? { state: "denied" }
        : { state: "failed", message: "The exact job status could not be confirmed. No cancellation request was sent." });
    } finally {
      if (activeRequest.current === controller) activeRequest.current = null;
    }
  };

  const submitCancellation = async (attempt: CancellationAttempt): Promise<void> => {
    const client = readClient;
    if (!client || !tenantId || !principalId || !isCurrentCaller(client, tenantId, principalId)
      || cancellationAttempt.current !== attempt
      || cancellation.state === "submitting") return;
    activeRequest.current?.abort();
    const controller = new AbortController();
    activeRequest.current = controller;
    const epoch = ++operationEpoch.current;
    setCancellation({ state: "submitting", attempt });
    try {
      const response = await client.cancelJob(attempt.jobId, {
        requestId: attempt.requestId,
        expectedJobVersion: attempt.expectedJobVersion,
        reason: "USER_REQUEST",
      }, controller.signal);
      if (controller.signal.aborted || operationEpoch.current !== epoch || !isCurrentCaller(client, tenantId, principalId)
        || cancellationAttempt.current !== attempt) return;
      if (response.jobId !== attempt.jobId || response.requestId !== attempt.requestId
        || response.cancellationRequestId !== attempt.requestId
        || response.job.tenantId !== tenantId || response.job.principalId !== principalId) {
        cancellationAttempt.current = attempt;
        setCancellation({ state: "unknown", attempt });
        return;
      }
      if (response.state === "UNKNOWN_OUTCOME") {
        cancellationAttempt.current = attempt;
        setCancellation({ state: "unknown", attempt });
      } else {
        cancellationAttempt.current = null;
        setCancellation({ state: "requested", attempt, response });
      }
    } catch (error) {
      if (controller.signal.aborted || operationEpoch.current !== epoch
        || !isCurrentCaller(client, tenantId, principalId)) return;
      const statusCode = error && typeof error === "object" && "statusCode" in error
        ? (error as { readonly statusCode?: unknown }).statusCode : undefined;
      if (statusCode === 401 || statusCode === 403) {
        cancellationAttempt.current = null;
        setCancellation({ state: "denied" });
      } else if (statusCode === 400 || statusCode === 404 || statusCode === 409) {
        cancellationAttempt.current = null;
        setCancellation({ state: "failed", message: "The owner refused this exact request. Refresh the same job before preparing another cancellation." });
      } else {
        // Transport or server ambiguity retains the exact idempotency key and version.
        cancellationAttempt.current = attempt;
        setCancellation({ state: "unknown", attempt });
      }
    } finally {
      if (activeRequest.current === controller) activeRequest.current = null;
    }
  };

  const selectJob = (event: React.FormEvent<HTMLFormElement>): void => {
    event.preventDefault();
    if (!readClient || !validJobId) return;
    operationEpoch.current += 1;
    activeRequest.current?.abort();
    activeRequest.current = null;
    cancellationAttempt.current = null;
    setCancellation({ state: "idle" });
    setSelectedJobId(jobIdDraft);
  };

  return <section id="studio-job-status" ref={lookupRegionRef} tabIndex={-1} aria-label="Canonical job status lookup">
    <h2>Check job outcome</h2>
    <p>Read the current owner status for one exact job. Cancellation is a separate, confirmed request and never proves that work stopped.</p>
    <form onSubmit={selectJob}>
      <label htmlFor="canonical-job-id">Exact Media job ID</label>
      <input id="canonical-job-id" name="jobId" autoComplete="off" maxLength={128}
        value={jobIdDraft} onChange={(event) => { operationEpoch.current += 1; activeRequest.current?.abort(); activeRequest.current = null; cancellationAttempt.current = null; setCancellation({ state: "idle" }); setJobIdDraft(event.target.value); setSelectedJobId(null); }} />
      <button type="submit" disabled={!readClient || !validJobId}>Load job status</button>
    </form>
    {!readClient && <p role="status">Sign in and load the host-verified identity context before reading a job. No job request was sent.</p>}
    {selectedJobId && <section aria-label="Job cancellation request">
      <h3>Request job cancellation</h3>
      <p>A fresh owner read and explicit confirmation are required. A cancellation request is not terminal cancellation.</p>
      {cancellation.state === "idle" || cancellation.state === "failed" || cancellation.state === "denied" || cancellation.state === "already-terminal"
        ? <button type="button" onClick={() => void prepareCancellation()} disabled={!readClient || !tenantId || !principalId}>
          Prepare cancellation request
        </button>
        : null}
      {cancellation.state === "preparing" && <p role="status" aria-live="polite">Reading the exact current job before any cancellation request…</p>}
      {cancellation.state === "confirm" && <>
        <p role="status">Owner status {cancellation.observedStatus} at version {cancellation.attempt.expectedJobVersion} was observed for job {cancellation.attempt.jobId}.</p>
        <button type="button" onClick={() => void submitCancellation(cancellation.attempt)}>Confirm cancellation request</button>
        <button type="button" onClick={() => { operationEpoch.current += 1; cancellationAttempt.current = null; setCancellation({ state: "idle" }); }}>Keep job running</button>
      </>}
      {cancellation.state === "submitting" && <p role="status" aria-live="polite" aria-busy="true">Sending the confirmed cancellation request…</p>}
      {cancellation.state === "requested" && <p role="status" aria-live="polite" data-state="requested">
        {cancellation.response.state === "CANCEL_REQUESTED"
          ? `Cancellation request ${cancellation.attempt.requestId} was recorded. Job status is ${cancellation.response.currentJobState}; this does not confirm the work stopped. Refresh canonical status to reconcile.`
          : `Job was already terminal (${cancellation.response.currentJobState}); no cancellation was applied.`}
      </p>}
      {cancellation.state === "already-terminal" && <p role="status" data-state="already-terminal">The exact owner read showed terminal job status {cancellation.status}. No cancellation request was sent.</p>}
      {cancellation.state === "unknown" && <>
        <p role="status" aria-live="polite" data-state="unknown">Cancellation outcome is unknown. The same request ID and observed job version are retained; reconcile that request before preparing another.</p>
        <button type="button" onClick={() => void submitCancellation(cancellation.attempt)} disabled={!readClient}>Reconcile same cancellation request</button>
      </>}
      {cancellation.state === "denied" && <p role="status" data-state="denied">Current job-cancellation access was denied. No prior cancellation result is shown.</p>}
      {cancellation.state === "failed" && <p role="status" data-state="failed">{cancellation.message}</p>}
    </section>}
    {selectedJobId && readClient && <JobRecoveryScreen
      data={data}
      context={context}
      actionPort={actionPort}
      actions={[]}
      job={{ jobId: selectedJobId }}
      canonicalJobReadClient={readClient}
      landmark="section"
      landmarkLabel="Canonical job status"
    />}
  </section>;
}
