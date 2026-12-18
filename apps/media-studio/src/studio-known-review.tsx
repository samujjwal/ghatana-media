import React from "react";
import { DevReviewSection } from "@audio-video/ui/screens";
import { createMediaStudioDevProjectOutputsPort } from "./dev-project-outputs-client";
import { StudioReviewContent } from "./studio-review-content";

interface StudioKnownReviewProps {
  readonly getAccessToken: () => Promise<string>;
  readonly tenantId: string;
  readonly principalId: string;
}

/** An assigned reviewer can read a known case without access to the owner's project. */
export function StudioKnownReview({ getAccessToken, tenantId, principalId }: StudioKnownReviewProps): React.ReactElement {
  const outputs = React.useMemo(() => createMediaStudioDevProjectOutputsPort(
    getAccessToken, tenantId, principalId, fetch, window.location.origin,
  ), [getAccessToken, tenantId, principalId]);
  return <section id="studio-known-review" aria-label="Known review workspace">
    <h2>Review a known case</h2>
    <p>Open the exact case ID shared with you. The Media host verifies your access to the case.</p>
    <DevReviewSection key={JSON.stringify([tenantId, principalId])} outputs={outputs} locked={false}
      newRequestId={() => `studio-review:${crypto.randomUUID()}`}
      projectId={null} headKey={null} subjectChoices={[]} idPrefix="studio-known-review"
      renderSubjectContent={({ reviewCaseId, subjectReference }) => <StudioReviewContent
        key={JSON.stringify([reviewCaseId, subjectReference])} reviewCaseId={reviewCaseId}
        subjectReference={subjectReference} tenantId={tenantId} getAccessToken={getAccessToken} />} />
  </section>;
}
