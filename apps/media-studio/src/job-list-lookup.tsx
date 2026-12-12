import React from "react";
import type { CanonicalJobListResult, MediaCanonicalClient } from "@audio-video/client/canonical-operations";

type JobListReadClient = Pick<MediaCanonicalClient, "listJobs">;

type JobListState =
  | { readonly state: "idle" }
  | { readonly state: "loading"; readonly client: JobListReadClient }
  | { readonly state: "observed"; readonly client: JobListReadClient; readonly value: CanonicalJobListResult }
  | { readonly state: "denied"; readonly client: JobListReadClient }
  | { readonly state: "unknown"; readonly client: JobListReadClient };

const JOB_LIST_LIMIT = 50;

interface JobListLookupProps {
  readonly readClient: JobListReadClient | null;
  readonly onInspectJob: (jobId: string) => void;
}

/** Reads one bounded, authenticated tenant/principal job snapshot without projecting finality. */
export function JobListLookup({ readClient, onInspectJob }: JobListLookupProps): React.ReactElement {
  const [observation, setObservation] = React.useState<JobListState>({ state: "idle" });
  const request = React.useRef<{ readonly client: JobListReadClient; readonly controller: AbortController } | null>(null);
  const currentClient = React.useRef(readClient);
  currentClient.current = readClient;

  React.useEffect(() => {
    setObservation({ state: "idle" });
    return () => {
      const active = request.current;
      if (active?.client === readClient) {
        active.controller.abort();
        request.current = null;
      }
    };
  }, [readClient]);

  const refresh = async (): Promise<void> => {
    const caller = readClient;
    if (!caller) return;
    request.current?.controller.abort();
    const controller = new AbortController();
    request.current = { client: caller, controller };
    setObservation({ state: "loading", client: caller });
    try {
      const value = await caller.listJobs({ limit: JOB_LIST_LIMIT, signal: controller.signal });
      if (request.current?.controller === controller && currentClient.current === caller && !controller.signal.aborted) {
        setObservation({ state: "observed", client: caller, value });
      }
    } catch (error) {
      if (request.current?.controller !== controller || currentClient.current !== caller || controller.signal.aborted) return;
      const statusCode = error && typeof error === "object" && "statusCode" in error
        ? (error as { readonly statusCode?: unknown }).statusCode : undefined;
      setObservation(statusCode === 401 || statusCode === 403
        ? { state: "denied", client: caller } : { state: "unknown", client: caller });
    } finally {
      if (request.current?.controller === controller) request.current = null;
    }
  };

  const visibleObservation: JobListState = observation.state === "idle" || observation.client === readClient
    ? observation : { state: "idle" };

  return <section id="studio-recent-jobs" tabIndex={-1} aria-label="Recent job observations">
    <h2>Recent jobs</h2>
    <p>Read a bounded snapshot of jobs in the signed-in caller scope. Job status alone does not prove provider or output finality.</p>
    <button type="button" onClick={() => { void refresh(); }} disabled={!readClient || visibleObservation.state === "loading"}>
      {visibleObservation.state === "loading" ? "Refreshing recent jobs…" : "Refresh recent jobs"}
    </button>
    {!readClient && <p role="status">Sign in and load the host-verified identity before reading jobs. No request was sent.</p>}
    {visibleObservation.state === "loading" && <p role="status" aria-live="polite">Reading the current caller-scoped job snapshot…</p>}
    {visibleObservation.state === "denied" && <p role="status" aria-live="polite" data-state="denied">Current job-list access was denied. No prior rows are shown.</p>}
    {visibleObservation.state === "unknown" && <p role="status" aria-live="polite" data-state="unknown">The job-list observation is unavailable or invalid. No prior rows are shown.</p>}
    {visibleObservation.state === "observed" && <>
      <p role="status" aria-live="polite" aria-atomic="true" data-state="observed">
        Caller-scoped job snapshot observed at <time dateTime={visibleObservation.value.observedAt}>{visibleObservation.value.observedAt}</time>.
      </p>
      <p>Snapshot read version: <code>{visibleObservation.value.readVersion}</code></p>
      {visibleObservation.value.jobs.length === 0
        ? <p>No jobs were observed in this snapshot.</p>
        : <div className="media-studio-table-scroll" role="region" aria-label="Observed jobs table" tabIndex={0}>
        <table>
          <caption>Jobs in the observed caller-scoped snapshot</caption>
          <thead><tr><th scope="col">Job ID</th><th scope="col">Request ID</th><th scope="col">Status</th><th scope="col">Created</th><th scope="col">Version</th><th scope="col">Action</th></tr></thead>
          <tbody>{visibleObservation.value.jobs.map((job) => <tr key={job.jobId}>
            <td><code>{job.jobId}</code></td><td><code>{job.requestId}</code></td>
            <td>{job.status}</td><td><time dateTime={job.createdAt}>{job.createdAt}</time></td><td>{job.version}</td>
            <td><button type="button" aria-label={`Check status for ${job.jobId}`} onClick={() => onInspectJob(job.jobId)}>Check status</button></td>
          </tr>)}</tbody>
        </table>
        </div>}
    </>}
  </section>;
}
