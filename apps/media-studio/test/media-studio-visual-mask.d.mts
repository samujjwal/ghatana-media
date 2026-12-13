export const RECENT_JOBS_TIMESTAMP_CAPTURE_MASK_SELECTOR: string;

export function prepareRecentJobsTimestampMask(statusElement: Element): {
  style: string | null;
  mask: string | null;
};

export function restoreRecentJobsTimestampMask(
  timestamp: HTMLTimeElement,
  originalAttributes: { style: string | null; mask: string | null },
): void;
