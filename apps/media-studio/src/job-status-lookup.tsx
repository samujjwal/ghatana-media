import React from "react";
import { JobRecoveryScreen, type CanonicalJobReadClient } from "@audio-video/ui/screens";
import type { MediaActionPort, MediaContextPort, MediaDataPort } from "@audio-video/ui/ports";

const OPAQUE_JOB_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/u;

interface JobStatusLookupProps {
  readonly readClient: CanonicalJobReadClient | null;
  readonly data: MediaDataPort;
  readonly context: MediaContextPort;
  readonly actionPort: MediaActionPort;
}

/** Read one exact job through the authenticated canonical client; this surface has no mutation actions. */
export function JobStatusLookup({ readClient, data, context, actionPort }: JobStatusLookupProps): React.ReactElement {
  const [jobIdDraft, setJobIdDraft] = React.useState("");
  const [selectedJobId, setSelectedJobId] = React.useState<string | null>(null);
  const validJobId = OPAQUE_JOB_ID.test(jobIdDraft);

  const selectJob = (event: React.FormEvent<HTMLFormElement>): void => {
    event.preventDefault();
    if (!readClient || !validJobId) return;
    setSelectedJobId(jobIdDraft);
  };

  return <section aria-label="Canonical job status lookup">
    <h2>Check job outcome</h2>
    <p>Read the current owner status for one exact job. This does not start, cancel, or retry work.</p>
    <form onSubmit={selectJob}>
      <label htmlFor="canonical-job-id">Exact Media job ID</label>
      <input id="canonical-job-id" name="jobId" autoComplete="off" maxLength={128}
        value={jobIdDraft} onChange={(event) => { setJobIdDraft(event.target.value); setSelectedJobId(null); }} />
      <button type="submit" disabled={!readClient || !validJobId}>Load job status</button>
    </form>
    {!readClient && <p role="status">Sign in and load the host-verified identity context before reading a job. No job request was sent.</p>}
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
