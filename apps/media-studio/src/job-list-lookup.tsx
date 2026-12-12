import React from "react";
import { RecentJobsScreen } from "@audio-video/ui/screens";
import type { CanonicalJobListReadClient } from "@audio-video/ui/screens";

interface JobListLookupProps {
  readonly readClient: CanonicalJobListReadClient | null;
  readonly onInspectJob: (jobId: string) => void;
}

/** Studio composes the shared caller-scoped job reader with its exact status lookup action. */
export function JobListLookup({ readClient, onInspectJob }: JobListLookupProps): React.ReactElement {
  return <RecentJobsScreen client={readClient} sectionId="studio-recent-jobs" className=""
    tableClassName="media-studio-table-scroll" onInspectJob={onInspectJob} />;
}
