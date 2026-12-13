export const RECENT_JOBS_TIMESTAMP_CAPTURE_MASK_SELECTOR =
  '[data-media-studio-visual-mask="recent-jobs-timestamp"]';

export function prepareRecentJobsTimestampMask(statusElement) {
  const timestamps = statusElement.querySelectorAll("time");
  if (timestamps.length !== 1) {
    throw new Error(`Expected one recent-jobs observation timestamp, found ${timestamps.length}.`);
  }

  const timestamp = timestamps[0];
  const trailingPunctuation = timestamp.nextSibling;
  if (trailingPunctuation?.nodeType !== 3 || trailingPunctuation.textContent !== ".") {
    throw new Error("The recent-jobs observation timestamp must be followed by its trailing period text node.");
  }

  const originalHeight = timestamp.getBoundingClientRect().height;
  if (!Number.isFinite(originalHeight) || originalHeight <= 0) {
    throw new Error("The recent-jobs observation timestamp must have a measurable inline height.");
  }
  const lineHeight = Number.parseFloat(getComputedStyle(timestamp).lineHeight);
  const verticalAlignment = Number.isFinite(lineHeight)
    ? -Math.max(0, Math.floor((lineHeight - originalHeight) / 2)) : 0;
  const originalAttributes = {
    style: timestamp.getAttribute("style"),
    mask: timestamp.getAttribute("data-media-studio-visual-mask"),
  };
  timestamp.setAttribute("data-media-studio-visual-mask", "recent-jobs-timestamp");
  // Preserve the pinned baseline's fractional field width so the unmasked period keeps its subpixel position.
  timestamp.style.cssText = `display:inline-block;width:${221.515625}px;`
    + `height:${originalHeight}px;line-height:${originalHeight}px;`
    + `overflow:hidden;white-space:nowrap;vertical-align:${verticalAlignment}px;`;
  return originalAttributes;
}

export function restoreRecentJobsTimestampMask(timestamp, originalAttributes) {
  if (originalAttributes.style === null) timestamp.removeAttribute("style");
  else timestamp.setAttribute("style", originalAttributes.style);
  if (originalAttributes.mask === null) timestamp.removeAttribute("data-media-studio-visual-mask");
  else timestamp.setAttribute("data-media-studio-visual-mask", originalAttributes.mask);
}
