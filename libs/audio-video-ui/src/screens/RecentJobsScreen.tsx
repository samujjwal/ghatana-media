import React from "react";
import type { CanonicalJobListResult, MediaCanonicalClient } from "@audio-video/client/canonical-operations";

export type CanonicalJobListReadClient = Pick<MediaCanonicalClient, "listJobs">;

type JobListObservation =
  | { readonly state: "idle" }
  | { readonly state: "loading" }
  | { readonly state: "observed"; readonly value: CanonicalJobListResult }
  | { readonly state: "denied" }
  | { readonly state: "unknown"; readonly statusCode?: number };

type BoundObservation = {
  readonly client: CanonicalJobListReadClient | null;
  readonly value: JobListObservation;
};

export interface RecentJobsScreenProps {
  /** Host-authenticated canonical reader. Missing client means no request can be sent. */
  readonly client: CanonicalJobListReadClient | null;
  /** Optional host focus target and status-lookup action supplied by an authenticated host. */
  readonly sectionId?: string;
  readonly className?: string;
  readonly tableClassName?: string;
  readonly onInspectJob?: (jobId: string) => void;
}

const JOB_LIST_LIMIT = 50;

function statusCode(error: unknown): unknown {
  return error && typeof error === "object" && "statusCode" in error
    ? (error as { readonly statusCode?: unknown }).statusCode : undefined;
}

/** Reads one bounded caller-scoped job snapshot and hides stale rows after denial or uncertainty. */
export function RecentJobsScreen({
  client,
  sectionId,
  className = "media-recent-jobs",
  tableClassName = "media-recent-jobs-table",
  onInspectJob,
}: RecentJobsScreenProps): React.ReactElement {
  const [record, setRecord] = React.useState<BoundObservation>({ client, value: { state: "idle" } });
  const request = React.useRef<AbortController | null>(null);
  const currentClient = React.useRef(client);
  currentClient.current = client;
  const observation = record.client === client ? record.value : { state: "idle" as const };

  React.useEffect(() => {
    request.current?.abort();
    request.current = null;
    setRecord({ client, value: { state: "idle" } });
    return () => {
      request.current?.abort();
      request.current = null;
    };
  }, [client]);

  const refresh = async (): Promise<void> => {
    const caller = client;
    if (!caller) return;
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    setRecord({ client: caller, value: { state: "loading" } });
    try {
      const value = await caller.listJobs({ limit: JOB_LIST_LIMIT, signal: controller.signal });
      if (request.current === controller && currentClient.current === caller && !controller.signal.aborted) {
        setRecord({ client: caller, value: { state: "observed", value } });
      }
    } catch (error) {
      if (request.current !== controller || currentClient.current !== caller || controller.signal.aborted) return;
      const code = statusCode(error);
      const safeStatusCode = typeof code === "number" && Number.isInteger(code) && code >= 100 && code <= 599 ? code : undefined;
      setRecord({ client: caller, value: safeStatusCode === 401 || safeStatusCode === 403
        ? { state: "denied" }
        : { state: "unknown", ...(safeStatusCode === undefined ? {} : { statusCode: safeStatusCode }) } });
    } finally {
      if (request.current === controller) request.current = null;
    }
  };

  const cancel = (): void => {
    const active = request.current;
    if (!active) return;
    active.abort();
    request.current = null;
    setRecord({ client, value: { state: "idle" } });
  };

  return <section id={sectionId} className={className || undefined} tabIndex={sectionId ? -1 : undefined}
    aria-label="Recent job observations" aria-busy={observation.state === "loading"}>
    <h2>Recent jobs</h2>
    <p>Read a bounded snapshot in the signed-in caller scope. Job status alone does not prove provider or output finality.</p>
    <button type="button" onClick={() => { void refresh(); }} disabled={!client || observation.state === "loading"}>
      {observation.state === "loading" ? "Refreshing recent jobs…" : "Refresh recent jobs"}
    </button>
    {observation.state === "loading" && <button type="button" onClick={cancel}>Cancel read</button>}
    {!client && <p role="status">Sign in and load the host-verified identity before reading jobs. No request was sent.</p>}
    {observation.state === "loading" && <p role="status" aria-live="polite">Reading the current caller-scoped job snapshot…</p>}
    {observation.state === "denied" && <p role="status" aria-live="polite" data-state="denied">Current job-list access was denied. No prior rows are shown.</p>}
    {observation.state === "unknown" && <p role="status" aria-live="polite" data-state="unknown">
      The job-list observation is unavailable or invalid{observation.statusCode ? ` (HTTP ${observation.statusCode})` : ""}. No prior rows are shown.
    </p>}
    {observation.state === "observed" && <>
      <p role="status" aria-live="polite" aria-atomic="true" data-state="observed">
        Caller-scoped job snapshot observed at <time className="media-recent-jobs__observed-at"
          dateTime={observation.value.observedAt}>{observation.value.observedAt}</time>.
      </p>
      <p>Snapshot read version: <code>{observation.value.readVersion}</code></p>
      {observation.value.jobs.length === 0
        ? <p>No jobs were observed in this snapshot.</p>
        : <div role="region" aria-label="Observed jobs table" tabIndex={0} className={tableClassName}>
          <table>
            <caption>Jobs in the observed caller-scoped snapshot</caption>
            <thead><tr><th scope="col">Job ID</th><th scope="col">Request ID</th><th scope="col">Status</th><th scope="col">Created</th><th scope="col">Version</th>{onInspectJob && <th scope="col">Action</th>}</tr></thead>
            <tbody>{observation.value.jobs.map((job) => <tr key={`${job.jobId}:${job.requestId}`}>
              <td><code>{job.jobId}</code></td>
              <td><code>{job.requestId}</code></td>
              <td>{job.status}</td>
              <td><time dateTime={job.createdAt}>{job.createdAt}</time></td>
              <td>{job.version}</td>
              {onInspectJob && <td><button type="button" aria-label={`Check status for ${job.jobId}`} onClick={() => onInspectJob(job.jobId)}>Check status</button></td>}
            </tr>)}</tbody>
          </table>
        </div>}
    </>}
  </section>;
}
